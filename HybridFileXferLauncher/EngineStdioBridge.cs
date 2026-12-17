using System.Collections.Concurrent;
using System.Diagnostics;
using System.Text.Json;

namespace HybridFileXferLauncher;

/// <summary>
/// Manages the headless {@code hfx-engine} child JVM process over JSON-RPC 2.0 NDJSON {@code --ipc=stdio}.
/// </summary>
public sealed class EngineStdioBridge : IAsyncDisposable
{
    private readonly Process _process;
    private readonly ChildProcessJobObject _jobObject;
    private readonly StreamWriter _input;
    private readonly StreamReader _output;
    private readonly StreamReader _error;
    private readonly SemaphoreSlim _writeLock = new(1, 1);
    private readonly ConcurrentDictionary<long, TaskCompletionSource<JsonElement>> _pending = new();
    private readonly CancellationTokenSource _cts = new();
    private long _nextId;
    private int _terminated;
    private int _disposed;
    private Task? _stdoutLoop;
    private Task? _stderrLoop;

    public event Action<string, JsonElement>? EventReceived;
    public event Action<string>? StderrReceived;
    public event Action<int>? Exited;

    public bool HasExited
    {
        get
        {
            try
            {
                return _process.HasExited;
            }
            catch
            {
                return true;
            }
        }
    }

    private EngineStdioBridge(Process process, ChildProcessJobObject jobObject,
        StreamWriter input, StreamReader output, StreamReader error)
    {
        _process = process;
        _jobObject = jobObject;
        _input = input;
        _output = output;
        _error = error;
    }

    public static EngineStdioBridge Start(string engineJarPath, IReadOnlyList<string>? extraEngineArgs = null)
    {
        var java = (Environment.GetEnvironmentVariable("PATH") ?? "")
            .Split(Path.PathSeparator)
            .Select(directory => Path.Combine(directory.Trim('"'), "java.exe"))
            .FirstOrDefault(File.Exists)
            ?? throw new FileNotFoundException("java.exe was not found on PATH");
        var arguments = new List<string>
        {
            "-Dfile.encoding=UTF-8", "-Dsun.stdout.encoding=UTF-8", "-Dsun.stderr.encoding=UTF-8",
            "-jar", Path.GetFullPath(engineJarPath), "--ipc=stdio"
        };
        if (extraEngineArgs != null) arguments.AddRange(extraEngineArgs);
        var jobObject = new ChildProcessJobObject();
        var proc = ChildProcessJobObject.StartProcess(java, arguments, jobObject,
            out var input, out var output, out var error, out _);
        var bridge = new EngineStdioBridge(proc, jobObject, input, output, error);
        proc.Exited += (_, _) =>
        {
            var code = 0;
            try { code = proc.ExitCode; } catch { }
            foreach (var kv in bridge._pending)
            {
                kv.Value.TrySetCanceled();
            }
            bridge.Exited?.Invoke(code);
        };

        proc.EnableRaisingEvents = true;
        bridge._stdoutLoop = Task.Run(() => bridge.ReadStdoutAsync(bridge._cts.Token));
        bridge._stderrLoop = Task.Run(() => bridge.ReadStderrAsync(bridge._cts.Token));
        return bridge;
    }

    public async Task<JsonElement> CallAsync(string method, object? parameters = null, CancellationToken ct = default)
    {
        var id = Interlocked.Increment(ref _nextId);
        var tcs = new TaskCompletionSource<JsonElement>(TaskCreationOptions.RunContinuationsAsynchronously);
        _pending[id] = tcs;

        using var reg = ct.Register(() => tcs.TrySetCanceled(ct));
        try
        {
            var payload = new Dictionary<string, object?>
            {
                ["jsonrpc"] = "2.0",
                ["id"] = id,
                ["method"] = method
            };
            if (parameters != null)
            {
                payload["params"] = parameters;
            }
            var line = JsonSerializer.Serialize(payload);
            await _writeLock.WaitAsync(ct).ConfigureAwait(false);
            try
            {
                await _input.WriteLineAsync(line.AsMemory(), ct).ConfigureAwait(false);
                await _input.FlushAsync(ct).ConfigureAwait(false);
            }
            finally
            {
                _writeLock.Release();
            }

            var response = await tcs.Task.ConfigureAwait(false);
            if (response.TryGetProperty("error", out var errObj) && errObj.ValueKind == JsonValueKind.Object)
            {
                var errMsg = errObj.TryGetProperty("message", out var msgEl) ? msgEl.GetString() : "IPC error";
                var errCode = errObj.TryGetProperty("code", out var codeEl) ? codeEl.GetInt32() : -1;
                throw new InvalidOperationException($"IPC error ({errCode}): {errMsg}");
            }
            return response.TryGetProperty("result", out var resultEl) ? resultEl.Clone() : default;
        }
        finally
        {
            _pending.TryRemove(id, out _);
        }
    }

    public Task WaitForExitAsync(CancellationToken ct = default) => _process.WaitForExitAsync(ct);

    private async Task ReadStdoutAsync(CancellationToken ct)
    {
        try
        {
            while (!ct.IsCancellationRequested)
            {
                var line = await _output.ReadLineAsync(ct).ConfigureAwait(false);
                if (line == null)
                {
                    break;
                }
                var trimmed = line.Trim();
                if (trimmed.Length == 0 || trimmed[0] != '{')
                {
                    continue;
                }
                try
                {
                    using var doc = JsonDocument.Parse(trimmed);
                    var root = doc.RootElement;
                    if (root.TryGetProperty("id", out var idEl) && idEl.ValueKind == JsonValueKind.Number)
                    {
                        var id = idEl.GetInt64();
                        if (_pending.TryRemove(id, out var tcs))
                        {
                            tcs.TrySetResult(root.Clone());
                        }
                    }
                    else if (root.TryGetProperty("method", out var methodEl) && methodEl.ValueKind == JsonValueKind.String)
                    {
                        var eventName = methodEl.GetString()!;
                        var payload = root.TryGetProperty("params", out var paramsEl)
                            ? paramsEl.Clone()
                            : default;
                        EventReceived?.Invoke(eventName, payload);
                    }
                }
                catch
                {
                    // Ignore non-JSON noise
                }
            }
        }
        catch (OperationCanceledException)
        {
        }
    }

    private async Task ReadStderrAsync(CancellationToken ct)
    {
        try
        {
            while (!ct.IsCancellationRequested)
            {
                var line = await _error.ReadLineAsync(ct).ConfigureAwait(false);
                if (line == null)
                {
                    break;
                }
                StderrReceived?.Invoke(line);
            }
        }
        catch (OperationCanceledException)
        {
        }
    }

    /// <summary>
    /// Synchronous shutdown helper invoked from Win32 {@code SetConsoleCtrlHandler}
    /// ({@code CTRL_CLOSE_EVENT} / {@code CTRL_LOGOFF_EVENT} / {@code CTRL_SHUTDOWN_EVENT})
    /// and {@code AppDomain.ProcessExit}. Sends a best-effort {@code engine.shutdown} + stdin EOF,
    /// waits briefly for clean exit, then force-kills the process tree and closes the Job Object.
    /// </summary>
    public void ShutdownSyncAndKill(TimeSpan gracefulTimeout)
    {
        if (Interlocked.Exchange(ref _terminated, 1) != 0)
        {
            return;
        }

        try
        {
            if (!HasExited)
            {
                TrySendBestEffortShutdownAndCloseStdin();
                var waitMs = (int)Math.Clamp(gracefulTimeout.TotalMilliseconds, 100, 2400);
                try
                {
                    _process.WaitForExit(waitMs);
                }
                catch
                {
                }
            }
        }
        finally
        {
            ForceKillAndReleaseJob();
        }
    }

    private void TrySendBestEffortShutdownAndCloseStdin()
    {
        try
        {
            using var timeout = new CancellationTokenSource(TimeSpan.FromMilliseconds(150));
            var token = timeout.Token;
            var shutdown = Task.Run(async () =>
            {
                try { await CallAsync("engine.shutdown", null, token).ConfigureAwait(false); }
                catch { }
            });
            shutdown.Wait(150);
        }
        catch
        {
        }
        finally
        {
            try { _input.BaseStream.Close(); } catch { }
        }
    }

    private void ForceKillAndReleaseJob()
    {
        // Closing our job terminates only its members, including descendants of the JVM.
        _jobObject.Dispose();
        try
        {
            if (!HasExited) _process.WaitForExit(800);
        }
        catch (InvalidOperationException)
        {
        }
    }

    public async ValueTask DisposeAsync()
    {
        if (Interlocked.Exchange(ref _disposed, 1) != 0)
        {
            return;
        }

        try
        {
            if (Interlocked.Exchange(ref _terminated, 1) == 0 && !HasExited)
            {
                using var shutdownCts = new CancellationTokenSource(TimeSpan.FromMilliseconds(1000));
                var shutdownToken = shutdownCts.Token;
                try
                {
                    await Task.Run(() => CallAsync("engine.shutdown", null, shutdownToken))
                        .WaitAsync(shutdownToken).ConfigureAwait(false);
                }
                catch
                {
                }

                try
                {
                    // Discard buffered data: EOF must never block flushing a full pipe.
                    _input.BaseStream.Close();
                }
                catch
                {
                }

                try
                {
                    using var exitWaitCts = new CancellationTokenSource(TimeSpan.FromMilliseconds(1000));
                    await _process.WaitForExitAsync(exitWaitCts.Token).ConfigureAwait(false);
                }
                catch
                {
                }
            }
        }
        finally
        {
            _cts.Cancel();
            ForceKillAndReleaseJob();
            try
            {
                _process.Dispose();
            }
            catch
            {
            }
            // Pipe operations may still be unwinding cancellation. Do not dispose their
            // synchronization objects underneath a pending writer/reader.
            _input.BaseStream.Dispose();
            _output.Dispose();
            _error.Dispose();
        }
    }

    internal static void VerifyShutdownSelfTest()
    {
        // A live child that never reads stdin exercises a full pipe and a stalled RPC.
        using var job = new ChildProcessJobObject();
        var process = ChildProcessJobObject.StartProcess(Path.Combine(Environment.SystemDirectory, "ping.exe"),
            ["-n", "60", "127.0.0.1"], job, out var input, out var output, out var error, out _);
        var bridge = new EngineStdioBridge(process, job, input, output, error);
        var blockedWrite = Task.Run(() => bridge.CallAsync("blocked", new { data = new string('x', 1024 * 1024) }));
        if (!SpinWait.SpinUntil(() => bridge._writeLock.CurrentCount == 0, 1000))
        {
            bridge.DisposeAsync().AsTask().GetAwaiter().GetResult();
            throw new InvalidOperationException("Backpressure self-test did not fill stdin");
        }
        var timer = Stopwatch.StartNew();
        bridge.DisposeAsync().AsTask().GetAwaiter().GetResult();
        if (timer.ElapsedMilliseconds >= 3500 || job.IsActive)
        {
            throw new InvalidOperationException("Backpressure shutdown exceeded the bounded lifecycle budget");
        }
        try
        {
            blockedWrite.WaitAsync(TimeSpan.FromMilliseconds(500)).GetAwaiter().GetResult();
        }
        catch (Exception ex) when (ex is IOException or ObjectDisposedException)
        {
        }
        Console.WriteLine($"[PASS] Stalled RPC + stdin backpressure DisposeAsync: {timer.ElapsedMilliseconds}ms (<3500ms)");
    }
}
