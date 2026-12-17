param(
    [string]$EngineJar,
    [string]$Launcher
)

Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'
if (-not $IsWindows) { throw 'LIFE-01 requires Windows' }
$repo = Split-Path -Parent $PSScriptRoot
if (-not $EngineJar) {
    $EngineJar = (Get-ChildItem -LiteralPath "$repo/pc-engine/build/libs" -Filter 'hfx-engine-*.jar' |
        Sort-Object LastWriteTimeUtc -Descending | Select-Object -First 1).FullName
}
if (-not $Launcher) {
    $Launcher = "$repo/HybridFileXferLauncher/bin/Release/net8.0-windows10.0.19041.0/HybridFileXferLauncher.exe"
}
$EngineJar = (Resolve-Path -LiteralPath $EngineJar).Path
$Launcher = (Resolve-Path -LiteralPath $Launcher).Path
$java = (Get-Command java.exe -CommandType Application | Select-Object -First 1).Source
$utf8 = [Text.UTF8Encoding]::new($false)
$root = Join-Path ([IO.Path]::GetTempPath()) ("HFX LIFE01 " + [guid]::NewGuid().ToString('N'))
[void][IO.Directory]::CreateDirectory($root)
$owned = [Collections.Generic.List[Diagnostics.Process]]::new()
$ownedDescendants = [Collections.Generic.List[object]]::new()
$sharedAdb = @(Get-Process -Name adb -ErrorAction SilentlyContinue)
$sentinel = $null

function Start-OwnedProcess([string]$File, [string[]]$Arguments) {
    $info = [Diagnostics.ProcessStartInfo]::new($File)
    $info.UseShellExecute = $false
    $info.CreateNoWindow = $true
    $info.RedirectStandardInput = $true
    $info.RedirectStandardOutput = $true
    $info.RedirectStandardError = $true
    $info.StandardInputEncoding = $utf8
    $info.StandardOutputEncoding = $utf8
    $info.StandardErrorEncoding = $utf8
    foreach ($argument in $Arguments) { $info.ArgumentList.Add($argument) }
    $process = [Diagnostics.Process]::new()
    $process.StartInfo = $info
    if (-not $process.Start()) { throw 'Cannot start owned test process' }
    $owned.Add($process)
    $identity = Get-CimInstance Win32_Process -Filter "ProcessId = $($process.Id)"
    if ($null -ne $identity -and $identity.Name -ne 'adb.exe') {
        $ownedDescendants.Add($identity)
    }
    # Drain stderr without ever printing engine diagnostics, tokens or QR URIs.
    $stderrTask = $process.StandardError.ReadToEndAsync()
    return @{ Process = $process; Stderr = $stderrTask }
}

function Read-LineBefore($Reader, [Diagnostics.Stopwatch]$Timer, [int]$Limit) {
    $remaining = $Limit - [int]$Timer.ElapsedMilliseconds
    if ($remaining -le 0) { throw 'Timed out waiting for safe readiness/RPC evidence' }
    $task = $Reader.ReadLineAsync()
    if (-not $task.Wait($remaining)) { throw 'Timed out waiting for safe readiness/RPC evidence' }
    $line = $task.GetAwaiter().GetResult()
    if ($null -eq $line) { throw 'Unexpected EOF before readiness/RPC evidence' }
    return $line
}

function Invoke-Rpc($Reader, $Writer, [string]$Method, [int]$Id, [string]$Token = '', $Socket = $null,
    [Diagnostics.Stopwatch]$Timer = [Diagnostics.Stopwatch]::StartNew(), [int]$Limit = 15000) {
    $request = @{ jsonrpc = '2.0'; id = $Id; method = $Method; params = @{} }
    if ($Token) { $request.token = $Token }
    $Writer.WriteLine(($request | ConvertTo-Json -Compress -Depth 6))
    $Writer.Flush()
    if ($null -ne $Socket) { $Socket.Shutdown([Net.Sockets.SocketShutdown]::Send) }
    while ($true) {
        $line = Read-LineBefore $Reader $Timer $Limit
        if (-not $line.StartsWith('{')) { continue }
        $response = ConvertFrom-Json -InputObject $line -AsHashtable
        if ($response.ContainsKey('id') -and $response.id -eq $Id) {
            if ($response.ContainsKey('error')) { throw "RPC rejected: $Method" }
            return $response.result
        }
    }
}

function Invoke-TcpRpc($Endpoint, [string]$Method, [int]$Id,
    [Diagnostics.Stopwatch]$Timer = [Diagnostics.Stopwatch]::StartNew(), [int]$Limit = 15000) {
    $uri = [uri]$Endpoint.endpoint
    $client = [Net.Sockets.TcpClient]::new()
    try {
        $client.Connect('127.0.0.1', $uri.Port)
        $stream = $client.GetStream()
        $reader = [IO.StreamReader]::new($stream, $utf8, $false, 4096, $true)
        $writer = [IO.StreamWriter]::new($stream, $utf8, 4096, $true)
        try {
            # Half-close before receiving the response so the client owns TCP TIME_WAIT.
            return Invoke-Rpc $reader $writer $Method $Id $Endpoint.ipcToken $client.Client $Timer $Limit
        } finally {
            $reader.Dispose()
            $writer.Dispose()
        }
    } finally { $client.Dispose() }
}

function Assert-JarHeld([string]$Jar) {
    $handle = $null
    try { $handle = [IO.File]::Open($Jar, 'Open', 'ReadWrite', 'None') }
    catch [IO.IOException] { return }
    finally { if ($null -ne $handle) { $handle.Dispose() } }
    throw 'Readiness did not leave the temporary JAR locked by the JVM'
}

function Assert-PortFree([int]$Port, [Diagnostics.Stopwatch]$Timer) {
    $lastException = $null
    while ($Timer.ElapsedMilliseconds -lt 5000) {
        $listener = [Net.Sockets.TcpListener]::new([Net.IPAddress]::Any, $Port)
        $listener.ExclusiveAddressUse = $true
        try { $listener.Start(); return }
        catch [Net.Sockets.SocketException] { $lastException = $_.Exception }
        finally { $listener.Stop() }
        $remaining = 5000 - $Timer.ElapsedMilliseconds
        if ($remaining -gt 0) { Start-Sleep -Milliseconds ([Math]::Min(25, $remaining)) }
    }
    throw "Port $Port rebind exceeded 5000ms total budget at $($Timer.ElapsedMilliseconds)ms; last exception: $lastException"
}

function Get-OwnedTree([int]$RootId) {
    $ids = [Collections.Generic.HashSet[int]]::new()
    [void]$ids.Add($RootId)
    $all = @(Get-CimInstance Win32_Process)
    do {
        $added = $false
        foreach ($item in $all) {
            if ($ids.Contains([int]$item.ParentProcessId) -and $ids.Add([int]$item.ProcessId)) { $added = $true }
        }
    } while ($added)
    foreach ($item in $all) {
        if ($ids.Contains([int]$item.ProcessId) -and $item.Name -ne 'adb.exe') {
            $ownedDescendants.Add($item)
        }
    }
    return ,$ids
}

function Assert-Survivors {
    foreach ($process in $sharedAdb) {
        if ($process.HasExited) { throw 'A pre-existing shared adb.exe process died' }
    }
    if ($null -ne $sentinel -and $sentinel.HasExited) { throw 'External sentinel process died' }
}

function Assert-Released($Process, $Tree, [int[]]$Ports, [string]$Jar,
    [Diagnostics.Stopwatch]$Timer, [bool]$Normal) {
    $remaining = 5000 - [int]$Timer.ElapsedMilliseconds
    if ($remaining -le 0 -or -not $Process.WaitForExit($remaining)) { throw 'Process exceeded 5000ms exit budget' }
    if ($Normal -and $Process.ExitCode -ne 0) { throw 'Normal engine exit code was nonzero' }
    # Check the complete captured tree, including grandchildren, after root exit.
    do {
        $live = @(Get-Process -Id @($Tree) -ErrorAction SilentlyContinue)
        if ($live.Count -eq 0) { break }
        if ($Timer.ElapsedMilliseconds -ge 5000) { throw 'Residual process tree exceeded 5000ms' }
        Start-Sleep -Milliseconds 10
    } while ($true)
    foreach ($port in $Ports) { Assert-PortFree $port $Timer }
    $lastException = $null
    $unlocked = $false
    while ($Timer.ElapsedMilliseconds -lt 5000) {
        $handle = $null
        try {
            $handle = [IO.File]::Open($Jar, 'Open', 'ReadWrite', 'None')
            $unlocked = $true
            break
        } catch [IO.IOException] { $lastException = $_.Exception }
        finally { if ($null -ne $handle) { $handle.Dispose() } }
        $remaining = 5000 - $Timer.ElapsedMilliseconds
        if ($remaining -gt 0) { Start-Sleep -Milliseconds ([Math]::Min(25, $remaining)) }
    }
    if (-not $unlocked -or $Timer.ElapsedMilliseconds -ge 5000) {
        throw "JAR '$Jar' unlock exceeded 5000ms total budget at $($Timer.ElapsedMilliseconds)ms; last exception: $lastException"
    }
    $renamed = "$Jar.released"
    [IO.File]::Move($Jar, $renamed)
    [IO.File]::Delete($renamed)
    Assert-Survivors
    if ($Timer.ElapsedMilliseconds -gt 5000) {
        throw "Resource release for ports [$($Ports -join ', ')] / JAR '$Jar' exceeded 5000ms total budget at $($Timer.ElapsedMilliseconds)ms; last exception: $lastException"
    }
    Write-Host "[PASS] zero residual / exclusive port rebind / JAR unlock-rename-delete: $($Timer.ElapsedMilliseconds)ms"
}

try {
    foreach ($flag in @('--verify-toast-xml', '--verify-job-object')) {
        & $Launcher $flag
        if ($LASTEXITCODE -ne 0) { throw "Launcher self-check failed: $flag" }
    }
    $sentinel = (Start-OwnedProcess "$env:SystemRoot/System32/ping.exe" @('-n', '180', '127.0.0.1')).Process
    foreach ($mode in @('stdio', 'tcp')) {
        foreach ($exitPath in @('rpc', 'eof')) {
            $case = Join-Path $root "$mode-$exitPath"
            [void][IO.Directory]::CreateDirectory($case)
            $jar = Join-Path $case 'engine with spaces.jar'
            [IO.File]::Copy($EngineJar, $jar)
            $ipc = if ($mode -eq 'stdio') { 'stdio' } else { 'tcp://127.0.0.1:0' }
            $infoPath = Join-Path $case 'engine.ipc.json'
            # Scheme B mDNS remains ON; never pass --no-mdns or disable auto binding.
            $engine = (Start-OwnedProcess $java @('-Dfile.encoding=UTF-8', '-jar', $jar, "--ipc=$ipc",
                    "--ipc-info=$infoPath", "--trusted-peers=$case/peers.json", "--qr-dir=$case/qr")).Process
            $endpoint = $null
            $ports = @()
            if ($mode -eq 'stdio') {
                $pair = Invoke-Rpc $engine.StandardOutput $engine.StandardInput 'pair.start_qr' 1
            } else {
                $ready = [Diagnostics.Stopwatch]::StartNew()
                while (-not [IO.File]::Exists($infoPath)) {
                    if ($engine.HasExited -or $ready.ElapsedMilliseconds -gt 15000) { throw 'TCP endpoint not ready' }
                    Start-Sleep -Milliseconds 20
                }
                $endpoint = ConvertFrom-Json -InputObject ([IO.File]::ReadAllText($infoPath)) -AsHashtable
                if ([int]$endpoint.pid -ne $engine.Id) { throw 'TCP endpoint PID mismatch' }
                $ports += ([uri]$endpoint.endpoint).Port
                $pair = Invoke-TcpRpc $endpoint 'pair.start_qr' 1
            }
            $ports += [int]$pair.port
            if ($pair.port -le 0 -or -not [IO.File]::Exists($pair.qrPngPath)) { throw 'Real QR pairing was not ready' }
            Assert-JarHeld $jar
            $tree = Get-OwnedTree $engine.Id
            $timer = [Diagnostics.Stopwatch]::StartNew()
            if ($exitPath -eq 'rpc') {
                if ($mode -eq 'stdio') {
                    $null = Invoke-Rpc $engine.StandardOutput $engine.StandardInput 'engine.shutdown' 2 '' $null $timer 5000
                } else {
                    $null = Invoke-TcpRpc $endpoint 'engine.shutdown' 2 $timer 5000
                }
            } else {
                $engine.StandardInput.Close()
            }
            Assert-Released $engine $tree $ports $jar $timer $true
            Write-Host "[PASS] normal $mode / $exitPath (mDNS ON, exit 0)"
        }
    }

    $case = Join-Path $root 'forced host'
    [void][IO.Directory]::CreateDirectory($case)
    $jar = Join-Path $case 'engine with spaces.jar'
    [IO.File]::Copy($EngineJar, $jar)
    $hostProcess = (Start-OwnedProcess $Launcher @('--pair', '--no-toast', "--engine-jar=$jar",
            "--trusted-peers=$case/peers.json", "--qr-dir=$case/qr")).Process
    $timer = [Diagnostics.Stopwatch]::StartNew()
    $pairPort = 0
    do {
        $line = Read-LineBefore $hostProcess.StandardOutput $timer 20000
        if ($line -match '^\[HybridFileXfer\] Pairing TCP port: (\d+)$') { $pairPort = [int]$Matches[1] }
    } until ($line.StartsWith('[HybridFileXfer] QR PNG ready:'))
    if ($pairPort -le 0) { throw 'Launcher did not report bound pairing port' }
    $children = @(Get-CimInstance Win32_Process -Filter "ParentProcessId = $($hostProcess.Id)" |
        Where-Object { $_.Name -eq 'java.exe' -and $_.CommandLine.Contains($jar) })
    if ($children.Count -ne 1) { throw 'Launcher must own exactly one matching real Java child' }
    $javaId = [int]$children[0].ProcessId
    # Query the bound port directly: some Windows providers misreport the State enum.
    # A remote port of zero identifies an unconnected listening TCP socket.
    $listeners = @(Get-NetTCPConnection -LocalPort $pairPort -ErrorAction SilentlyContinue |
        Where-Object { $_.OwningProcess -eq $javaId -and $_.RemotePort -eq 0 })
    if ($listeners.Count -eq 0) { throw 'Real Java child does not own pairing TCP listener' }
    Assert-JarHeld $jar
    $tree = Get-OwnedTree $hostProcess.Id
    Assert-Survivors
    $timer.Restart()
    Stop-Process -Id $hostProcess.Id -Force
    Assert-Released $hostProcess $tree @($pairPort) $jar $timer $false
    Write-Host "[PASS] forced Launcher death; Java PID $javaId gone; $($sharedAdb.Count) shared adb.exe and external sentinel survived"
} finally {
    # Capture descendants before terminating any remaining parent processes.
    foreach ($process in $owned) {
        try { if (-not $process.HasExited) { $null = Get-OwnedTree $process.Id } }
        catch { Write-Warning 'Could not capture an owned process tree during cleanup' -WarningAction Continue }
    }
    foreach ($process in $owned) {
        try { if (-not $process.HasExited) { $process.Kill(); [void]$process.WaitForExit(1000) } }
        catch { Write-Warning 'Could not stop an owned process during cleanup' -WarningAction Continue }
        finally {
            try { $process.Dispose() }
            catch { Write-Warning 'Could not dispose an owned process handle' -WarningAction Continue }
        }
    }
    foreach ($identity in $ownedDescendants) {
        $descendant = $null
        try {
            $descendant = Get-Process -Id $identity.ProcessId -ErrorAction SilentlyContinue
            if ($null -eq $descendant) { continue }
            # Pin the process handle before checking CIM identity to guard against PID reuse.
            $null = $descendant.Handle
            $current = Get-CimInstance Win32_Process -Filter "ProcessId = $($identity.ProcessId)"
            if ($null -ne $current -and $current.CreationDate -eq $identity.CreationDate -and
                $current.Name -ne 'adb.exe') {
                $descendant.Kill()
                [void]$descendant.WaitForExit(1000)
            }
        } catch { Write-Warning 'Could not stop an owned descendant during cleanup' -WarningAction Continue }
        finally {
            try { if ($null -ne $descendant) { $descendant.Dispose() } }
            catch { Write-Warning 'Could not dispose an owned descendant handle' -WarningAction Continue }
        }
    }
    foreach ($process in $sharedAdb) {
        try { $process.Dispose() }
        catch { Write-Warning 'Could not dispose a shared adb process handle' -WarningAction Continue }
    }
    try {
        $fullRoot = [IO.Path]::GetFullPath($root)
        $tempParent = [IO.Path]::GetFullPath([IO.Path]::GetTempPath()).TrimEnd('\')
        if ([IO.Path]::GetDirectoryName($fullRoot) -ne $tempParent -or
            -not [IO.Path]::GetFileName($fullRoot).StartsWith('HFX LIFE01 ')) { throw 'Unsafe temporary cleanup path' }
        Remove-Item -LiteralPath $fullRoot -Recurse -Force
    } catch {
        Write-Warning 'Temporary directory cleanup failed; preserving the original test result' -WarningAction Continue
    }
}
