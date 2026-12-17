<#
.SYNOPSIS
    HFX-Revived 本地一键格式校验与工程治理审计脚本（与 GitHub Actions CI 对齐）
.DESCRIPTION
    依次执行：
      1) Python 跨平台格式、YAML、XML、Release 模板契约与模块解耦审计 (.github/scripts/check_format_and_governance.py)
      2) PowerShell AST 语法校验 (scripts/*.ps1 与 .github/scripts/*.ps1)
      3) .NET 8 C# 代码风格与分析器格式校验 (dotnet format style / analyzers --severity warn)
      4) 若本机已安装 actionlint / yamllint / markdownlint-cli2，则自动执行本地镜像扫描
#>
param(
    [string]$PrBase = ''
)

Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'
[Console]::OutputEncoding = [System.Text.UTF8Encoding]::new($false)

$RepoRoot = (Resolve-Path (Join-Path $PSScriptRoot '..\..')).Path
$Failed = $false

function Invoke-Step {
    param([string]$Title, [scriptblock]$Body)
    Write-Host "`n==> $Title" -ForegroundColor Cyan
    try {
        & $Body
        if ($LASTEXITCODE -and $LASTEXITCODE -ne 0) {
            throw "Exited with code $LASTEXITCODE"
        }
        Write-Host "[OK] $Title" -ForegroundColor Green
    } catch {
        Write-Host "[FAIL] $Title : $_" -ForegroundColor Red
        $script:Failed = $true
    }
}

Push-Location $RepoRoot
try {
    Invoke-Step '1. Unified Format, YAML, XML, Template & Decoupling Audit (Python)' {
        $pyArgs = @('.github/scripts/check_format_and_governance.py')
        if ($PrBase) {
            $pyArgs += @('--pr-base', $PrBase)
        }
        & python @pyArgs
    }

    Invoke-Step '2. PowerShell Script AST Syntax Check (scripts/*.ps1 & .github/scripts/*.ps1)' {
        $psFiles = @(
            Get-ChildItem -Path (Join-Path $RepoRoot 'scripts') -Filter '*.ps1' -File -ErrorAction SilentlyContinue
            Get-ChildItem -Path (Join-Path $RepoRoot '.github\scripts') -Filter '*.ps1' -File -ErrorAction SilentlyContinue
        )
        foreach ($f in $psFiles) {
            $tokens = $null
            $parseErrors = $null
            [void][System.Management.Automation.Language.Parser]::ParseFile($f.FullName, [ref]$tokens, [ref]$parseErrors)
            if ($parseErrors.Count -gt 0) {
                $parseErrors | ForEach-Object { Write-Error "$($f.Name): $($_.Message)" }
                throw "PowerShell syntax error in $($f.Name)"
            }
            $relPath = [System.IO.Path]::GetRelativePath($RepoRoot, $f.FullName)
            Write-Host "  [PASS] AST valid: $relPath"
        }
    }

    Invoke-Step '3. .NET 8 C# Style & Analyzer Format Check (HybridFileXferLauncher)' {
        $csproj = Join-Path $RepoRoot 'HybridFileXferLauncher\HybridFileXferLauncher.csproj'
        dotnet format style $csproj --verify-no-changes --no-restore --severity warn --verbosity minimal
        if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
        dotnet format analyzers $csproj --verify-no-changes --no-restore --severity warn --verbosity minimal
        if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
    }

    Write-Host "`n==> 4. Optional Local CLI Linters (Mirrored Automatically in GitHub Actions CI)" -ForegroundColor Cyan

    if (Get-Command actionlint -ErrorAction SilentlyContinue) {
        Invoke-Step '4a. actionlint (.github/workflows/*.yml)' { actionlint -color }
    } else {
        Write-Host "  [SKIP] actionlint not installed locally (install: winget install rhysd.actionlint)" -ForegroundColor Yellow
    }

    if (Get-Command yamllint -ErrorAction SilentlyContinue) {
        Invoke-Step '4b. yamllint (.github/ + root YAML)' { yamllint -c .yamllint.yml .github .yamllint.yml .markdownlint-cli2.yaml }
    } else {
        Write-Host "  [SKIP] yamllint not installed locally (install: pip install yamllint)" -ForegroundColor Yellow
    }

    if (Get-Command markdownlint-cli2 -ErrorAction SilentlyContinue) {
        Invoke-Step '4c. markdownlint-cli2 (**/*.md)' { markdownlint-cli2 '**/*.md' }
    } else {
        Write-Host "  [SKIP] markdownlint-cli2 not installed locally (install: npm i -g markdownlint-cli2)" -ForegroundColor Yellow
    }
} finally {
    Pop-Location
}

if ($Failed) {
    Write-Host "`n[RESULT] Format & governance checks FAILED." -ForegroundColor Red
    exit 1
}

Write-Host "`n[RESULT] All local format & governance checks PASSED." -ForegroundColor Green
exit 0
