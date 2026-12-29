#requires -Version 5.1
<#
Offline smoke test for collector.ps1. It uses a fake collector process and
temporary directories only; no real device credentials, network calls, UI
clients, scheduled tasks or user startup folder changes are made.
#>
[CmdletBinding()]
param(
    [string]$PythonExe = ''
)

$ErrorActionPreference = 'Stop'
if (-not $PythonExe) {
    $candidate = Join-Path $env:LOCALAPPDATA 'PoolGuardCollector\venv\Scripts\python.exe'
    if (Test-Path -LiteralPath $candidate -PathType Leaf) {
        $PythonExe = $candidate
    } else {
        $py = Get-Command py.exe -ErrorAction SilentlyContinue
        if ($py) {
            $value = & $py.Source -3.12 -c 'import sys; print(sys.executable)' 2>$null
            if ($LASTEXITCODE -eq 0 -and $value) {
                $PythonExe = ($value | Select-Object -First 1).ToString().Trim()
            }
        }
    }
}
if (-not $PythonExe -or -not (Test-Path -LiteralPath $PythonExe -PathType Leaf)) {
    throw 'A Python 3.12 executable is required for the fake collector test.'
}
$PythonExe = [System.IO.Path]::GetFullPath($PythonExe)
$Ops = Join-Path $PSScriptRoot 'collector.ps1'
$Root = Join-Path $env:TEMP ('pg-collector-ops-test-' + [guid]::NewGuid().ToString('N'))
$Source = Join-Path $Root 'source'
$Base = Join-Path $Root 'base'
$Startup = Join-Path $Root 'startup'
$Token = 'dummy-token-for-ops-test-0123456789abcdef'
$StartedPid = $null

function Assert-CollectorAcl([string]$Path) {
    $acl = Get-Acl -LiteralPath $Path -ErrorAction Stop
    if (-not $acl.AreAccessRulesProtected) { throw "ACL inheritance remains enabled: $Path" }
    $current = [System.Security.Principal.WindowsIdentity]::GetCurrent().Name
    if (@($acl.Access | Where-Object {
            -not $_.IsInherited -and $_.IdentityReference.Value -eq $current
        }).Count -eq 0) {
        throw "Current-user ACL entry missing: $Path"
    }
}

try {
    New-Item -ItemType Directory -Force -Path $Source, $Base, $Startup, (Join-Path $Base 'spool') | Out-Null
    Set-Content -LiteralPath (Join-Path $Base 'spool\sentinel.json') -Value '{"fixture":true}' -Encoding ASCII
    $dummy = @'
import argparse, json, os, time
parser = argparse.ArgumentParser()
parser.add_argument("--config", required=True)
args = parser.parse_args()
marker = os.path.join(os.path.dirname(os.path.abspath(args.config)), "child-env.json")
with open(marker, "w", encoding="utf-8") as handle:
    json.dump({"device": os.environ.get("COLLECTOR_DEVICE_ID", ""),
               "endpoint": os.environ.get("COLLECTOR_ENDPOINT", ""),
               "token_length": len(os.environ.get("COLLECTOR_TOKEN", ""))}, handle)
while True:
    time.sleep(1)
'@
    Set-Content -LiteralPath (Join-Path $Source 'collector.py') -Value $dummy -Encoding ASCII
    foreach ($name in 'readers.py','window_targets.py','window_bindings.py','window_bind.py','local_protection.py','desktop_probe.py') {
        Set-Content -LiteralPath (Join-Path $Source $name) -Value '# test placeholder' -Encoding ASCII
    }
    Set-Content -LiteralPath (Join-Path $Source 'requirements.txt') -Value '# test' -Encoding ASCII
    Set-Content -LiteralPath (Join-Path $Source 'README.md') -Value 'test' -Encoding ASCII
    Set-Content -LiteralPath (Join-Path $Source 'proxy_reader.py') -Value '# retired test' -Encoding ASCII
    Set-Content -LiteralPath (Join-Path $Source 'config.example.json') `
        -Value '{"sources":[{"platform":"qq","enabled":true,"account":"ops-test","executable":"C:\\\\none.exe","groups":[{"id":"g1","name":"group"}]}]}' `
        -Encoding ASCII

    & $Ops install -Source $Source -BaseDir $Base -PythonPath $PythonExe -SkipDependencies -StartupDir $Startup
    if ($LASTEXITCODE -ne 0) { throw 'install failed' }
    if (-not (Test-Path -LiteralPath (Join-Path $Base 'collector\collector.py'))) { throw 'collector file missing' }
    if (-not (Test-Path -LiteralPath (Join-Path $Base 'collector\collector.ps1'))) { throw 'ops copy missing' }
    if (Test-Path -LiteralPath (Join-Path $Base 'collector\proxy_reader.py')) { throw 'retired proxy_reader copied' }
    if (-not (Test-Path -LiteralPath (Join-Path $Base 'collector.json'))) { throw 'config template missing' }
    if (-not (Test-Path -LiteralPath (Join-Path $Base 'collector.install.json'))) { throw 'manifest missing' }
    Assert-CollectorAcl (Join-Path $Base 'collector.json')
    Assert-CollectorAcl (Join-Path $Base 'collector.install.json')
    Assert-CollectorAcl (Join-Path $Base 'spool\sentinel.json')

    function global:Read-Host {
        param([Parameter(Position=0)][string]$Prompt, [switch]$AsSecureString)
        if ($AsSecureString) { return (ConvertTo-SecureString $Token -AsPlainText -Force) }
        if ($Prompt -like 'COLLECTOR_DEVICE_ID*') { return 'ops-test-device' }
        if ($Prompt -like 'COLLECTOR_ENDPOINT*') { return 'https://example.invalid/huoke/api/groups/ingest' }
        if ($Prompt -like 'COLLECTOR_CA_FILE*') { return '' }
        return ''
    }
    & $Ops configure -BaseDir $Base -StartupDir $Startup
    if ($LASTEXITCODE -ne 0) { throw 'configure failed' }
    if ((Get-Content -Raw -LiteralPath (Join-Path $Base 'collector-token.dpapi')).Contains($Token)) {
        throw 'test token was stored in plaintext'
    }
    Assert-CollectorAcl (Join-Path $Base 'collector-token.dpapi')
    Assert-CollectorAcl (Join-Path $Base 'collector-settings.json')
    $settings = Get-Content -Raw -LiteralPath (Join-Path $Base 'collector-settings.json') | ConvertFrom-Json
    if ($settings.device_id -ne 'ops-test-device' -or
        $settings.endpoint -ne 'https://example.invalid/huoke/api/groups/ingest') {
        throw 'settings were not persisted'
    }

    & $Ops start -BaseDir $Base -PythonPath $PythonExe -SkipDependencies -StartupDir $Startup
    if ($LASTEXITCODE -ne 0) { throw 'start failed' }
    if (-not (Test-Path -LiteralPath (Join-Path $Base 'collector.pid'))) { throw 'pid file missing' }
    $StartedPid = [int](Get-Content -Raw -LiteralPath (Join-Path $Base 'collector.pid')).Trim()
    if (-not (Get-Process -Id $StartedPid -ErrorAction SilentlyContinue)) { throw 'collector did not start' }
    $marker = Join-Path $Base 'child-env.json'
    $deadline = (Get-Date).AddSeconds(5)
    while (-not (Test-Path -LiteralPath $marker) -and (Get-Date) -lt $deadline) { Start-Sleep -Milliseconds 200 }
    if (-not (Test-Path -LiteralPath $marker)) { throw 'collector did not receive environment' }
    $childEnv = Get-Content -Raw -LiteralPath $marker | ConvertFrom-Json
    if ($childEnv.device -ne 'ops-test-device' -or
        $childEnv.endpoint -ne 'https://example.invalid/huoke/api/groups/ingest' -or
        [int]$childEnv.token_length -ne $Token.Length) {
        throw 'collector child environment is incorrect'
    }
    if ((Get-Content -Raw -LiteralPath $marker).Contains($Token)) { throw 'child marker leaked token' }
    $statusText = (& $Ops status -BaseDir $Base -StartupDir $Startup | Out-String)
    if ($statusText.Contains($Token)) { throw 'status leaked collector token' }

    & $Ops start -BaseDir $Base -PythonPath $PythonExe -SkipDependencies -StartupDir $Startup
    if ($LASTEXITCODE -ne 0) { throw 'duplicate-start check failed' }
    $again = [int](Get-Content -Raw -LiteralPath (Join-Path $Base 'collector.pid')).Trim()
    if ($again -ne $StartedPid) { throw 'duplicate start changed pid' }

    Set-Content -LiteralPath (Join-Path $Source 'README.md') -Value 'test-upgraded' -Encoding ASCII
    $configBefore = (Get-FileHash -LiteralPath (Join-Path $Base 'collector.json') -Algorithm SHA256).Hash
    & $Ops upgrade -Source $Source -BaseDir $Base -PythonPath $PythonExe -SkipDependencies -StartupDir $Startup
    if ($LASTEXITCODE -ne 0) { throw 'upgrade failed' }
    if ((Get-Content -Raw -LiteralPath (Join-Path $Base 'collector\README.md')).Trim() -ne 'test-upgraded') {
        throw 'upgrade did not replace runtime files'
    }
    if ((Get-FileHash -LiteralPath (Join-Path $Base 'collector.json') -Algorithm SHA256).Hash -ne $configBefore) {
        throw 'upgrade changed config'
    }
    $StartedPid = [int](Get-Content -Raw -LiteralPath (Join-Path $Base 'collector.pid')).Trim()
    if (-not (Get-Process -Id $StartedPid -ErrorAction SilentlyContinue)) { throw 'upgrade did not restart collector' }

    & $Ops install-startup -BaseDir $Base -StartupDir $Startup
    if ($LASTEXITCODE -ne 0) { throw 'install-startup failed' }
    $link = Join-Path $Startup 'PoolGuardCollector.lnk'
    if (-not (Test-Path -LiteralPath $link)) { throw 'startup shortcut missing' }
    & $Ops install-startup -BaseDir $Base -StartupDir $Startup
    if ($LASTEXITCODE -ne 0) { throw 'second install-startup failed' }
    if (@(Get-ChildItem -LiteralPath $Startup -Filter 'PoolGuardCollector*').Count -ne 1) {
        throw 'duplicate startup entries'
    }
    $shell = New-Object -ComObject WScript.Shell
    $shortcut = $shell.CreateShortcut($link)
    if ($shortcut.Arguments -notlike "*$Base*" -or $shortcut.Arguments -notlike '* start*') {
        throw 'startup shortcut arguments are wrong'
    }
    & $Ops remove-startup -BaseDir $Base -StartupDir $Startup
    if ($LASTEXITCODE -ne 0) { throw 'remove-startup failed' }
    if (Test-Path -LiteralPath $link) { throw 'startup shortcut not removed' }

    & $Ops stop -BaseDir $Base -StartupDir $Startup
    if ($LASTEXITCODE -ne 0) { throw 'stop failed' }
    Start-Sleep -Seconds 1
    $remaining = @(Get-CimInstance Win32_Process | Where-Object {
        $_.Name -match '^python(w)?\.exe$' -and $_.CommandLine -and
        $_.CommandLine.IndexOf((Join-Path $Base 'collector\collector.py'),
            [System.StringComparison]::OrdinalIgnoreCase) -ge 0
    })
    if ($remaining.Count -ne 0) { throw 'collector process remains after stop' }

    $installedOps = Join-Path $Base 'collector\collector.ps1'
    & $installedOps -Action uninstall -BaseDir $Base -StartupDir $Startup
    if ($LASTEXITCODE -ne 0) { throw 'uninstall failed' }
    if (Test-Path -LiteralPath (Join-Path $Base 'collector\collector.py')) { throw 'runtime not removed' }
    if (-not (Test-Path -LiteralPath (Join-Path $Base 'collector.json'))) { throw 'config unexpectedly removed' }
    $StartedPid = $null
    Write-Host 'COLLECTOR_OPS_TEST_OK'
    exit 0
} finally {
    if ($StartedPid) {
        try { Stop-Process -Id $StartedPid -Force -ErrorAction SilentlyContinue } catch { }
    }
    try { Get-ChildItem -LiteralPath $Root -ErrorAction SilentlyContinue | Out-Null } catch { }
    if (Test-Path -LiteralPath $Root) {
        Remove-Item -LiteralPath $Root -Recurse -Force -ErrorAction SilentlyContinue
    }
}
