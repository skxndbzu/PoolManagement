# Local preview only. No external endpoints, scheduled tasks or live clients.
param([ValidateSet('start','stop','demo','check','copy-admin','copy-owner')]
      [string]$Action='start')
$ErrorActionPreference='Stop'
$base=Join-Path $env:LOCALAPPDATA 'PoolGuardCollector'
$server=Join-Path $PSScriptRoot 'huoke-local.py'
if ($Action -eq 'stop') {
    $jar=Join-Path (Split-Path $PSScriptRoot) 'backend\target\poolguard-control-plane-0.1.0-SNAPSHOT.jar'
    foreach ($name in 'web','ingest','java') {
        $path=Join-Path $base "preview\$name.pid"
        if (!(Test-Path -LiteralPath $path)) {continue}
        $number=[int](Get-Content -LiteralPath $path)
        $parent=Get-CimInstance Win32_Process -Filter "ProcessId=$number"
        if (!$parent) {continue}
        if ($name -eq 'java') {
            if ($parent.Name -ne 'java.exe' -or !$parent.CommandLine.Contains($jar) -or
                !$parent.CommandLine.Contains('--spring.profiles.active=demo') -or
                !$parent.CommandLine.Contains('--server.port=18090')) {throw 'Unexpected preview Java process'}
            Stop-Process -Id $number
        } else {
            if ($parent.Name -ne 'python.exe' -or !$parent.CommandLine.Contains($server) -or
                !$parent.CommandLine.TrimEnd().EndsWith(" $name")) {throw 'Unexpected preview Python process'}
            foreach ($child in Get-CimInstance Win32_Process -Filter "ParentProcessId=$number") {
                if ($child.Name -eq 'python.exe' -and $child.CommandLine.Contains($server) -and
                    $child.CommandLine.TrimEnd().EndsWith(" $name")) {Stop-Process -Id $child.ProcessId}
            }
            Stop-Process -Id $number -ErrorAction SilentlyContinue
        }
    }
    return
}
& (Join-Path $base 'venv\Scripts\python.exe') $server $Action
if ($LASTEXITCODE) {throw 'Local preview command failed'}
