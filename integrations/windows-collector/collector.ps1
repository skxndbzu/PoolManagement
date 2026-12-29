#requires -Version 5.1
<#
PoolGuard Windows collector operations.

The collector is intentionally not installed as a service. It must run in the
signed-in user's interactive desktop session so Windows UI Automation and
screen capture work for QQ/WeChat. No inbound listener is opened.

Actions:
  install          Copy the runtime and create a private Python 3.12 venv.
  upgrade          Replace runtime files while preserving user data and config.
  configure        Prompt for device credentials and store the token with
                   current-user DPAPI (never in the repository or command line).
  start            Start the collector in this interactive session.
  stop             Stop the running collector process.
  status           Show install, process, credential and startup state.
  install-startup  Explicitly enable per-user logon startup (Startup shortcut).
  remove-startup   Remove the per-user logon startup shortcut.
  uninstall        Stop, remove runtime/venv; data kept unless -PurgeData.

Never put COLLECTOR_TOKEN in a command line, log, answer or tracked file.
#>
[CmdletBinding()]
param(
    [ValidateSet('install','upgrade','configure','start','stop','status',
                 'install-startup','remove-startup','uninstall')]
    [string]$Action = 'status',
    [string]$BaseDir = '',
    [string]$Source = '',
    [string]$ConfigPath = '',
    [string]$PythonPath = '',
    [string]$StartupDir = '',
    [switch]$SkipDependencies,
    [switch]$PurgeData
)

$ErrorActionPreference = 'Stop'
if (-not $BaseDir) { $BaseDir = Join-Path $env:LOCALAPPDATA 'PoolGuardCollector' }
if (-not $Source) { $Source = $PSScriptRoot }
$BaseDir = [System.IO.Path]::GetFullPath($BaseDir)
$Source = [System.IO.Path]::GetFullPath($Source)
if ($BaseDir -eq [System.IO.Path]::GetPathRoot($BaseDir)) {
    throw 'Refusing to use a filesystem root as BaseDir'
}
$AppDir = Join-Path $BaseDir 'collector'
$VenvDir = Join-Path $BaseDir 'collector-venv'
$VenvPython = Join-Path $VenvDir 'Scripts\python.exe'
$ConfigFile = if ($ConfigPath) { [System.IO.Path]::GetFullPath($ConfigPath) } else { Join-Path $BaseDir 'collector.json' }
$SettingsFile = Join-Path $BaseDir 'collector-settings.json'
$TokenFile = Join-Path $BaseDir 'collector-token.dpapi'
$PidFile = Join-Path $BaseDir 'collector.pid'
$LogOut = Join-Path $BaseDir 'collector.log'
$LogErr = Join-Path $BaseDir 'collector.err.log'
$ManifestFile = Join-Path $BaseDir 'collector.install.json'
$InstalledScript = Join-Path $AppDir 'collector.ps1'
$CollectorScript = Join-Path $AppDir 'collector.py'
if (-not $StartupDir) { $StartupDir = [Environment]::GetFolderPath('Startup') }
$StartupDir = [System.IO.Path]::GetFullPath($StartupDir)

$RuntimeFiles = @(
    'collector.py', 'readers.py', 'window_targets.py', 'window_bindings.py',
    'window_bind.py', 'local_protection.py', 'desktop_probe.py', 'requirements.txt',
    'config.example.json', 'README.md'
)

function Assert-Interactive {
    $sid = [System.Diagnostics.Process]::GetCurrentProcess().SessionId
    if ($sid -eq 0 -or -not [Environment]::UserInteractive) {
        throw 'This action requires a signed-in interactive Windows desktop session (not Session 0).'
    }
}

function Assert-Installed {
    if (-not (Test-Path -LiteralPath $CollectorScript -PathType Leaf)) {
        throw "Collector is not installed at $AppDir. Run install first."
    }
}

function Assert-Python312([string]$Exe) {
    if (-not (Test-Path -LiteralPath $Exe -PathType Leaf)) {
        throw "Python executable not found: $Exe"
    }
    & $Exe -c 'import sys; raise SystemExit(0 if sys.version_info[:2] == (3, 12) else 1)'
    if ($LASTEXITCODE -ne 0) {
        throw "Python 3.12 is required: $Exe"
    }
}

function Set-CollectorAcl {
    param(
        [Parameter(Mandatory = $true)][string]$Path,
        [switch]$Recurse
    )
    if (-not (Test-Path -LiteralPath $Path)) { return }
    $item = Get-Item -LiteralPath $Path -Force -ErrorAction Stop
    $user = [System.Security.Principal.WindowsIdentity]::GetCurrent().Name
    if (-not $item.PSIsContainer) {
        & icacls.exe $item.FullName /inheritance:r /grant:r "${user}:F" `
            '*S-1-5-18:F' '*S-1-5-32-544:F' /Q | Out-Null
        if ($LASTEXITCODE -ne 0) {
            throw "Could not restrict collector file ACL: $($item.FullName)"
        }
        return
    }
    $dirs = @($item.FullName)
    $files = @()
    if ($Recurse) {
        $dirs += @(Get-ChildItem -LiteralPath $item.FullName -Directory -Recurse -Force |
            Select-Object -ExpandProperty FullName)
        $files = @(Get-ChildItem -LiteralPath $item.FullName -File -Recurse -Force |
            Select-Object -ExpandProperty FullName)
    }
    foreach ($dir in $dirs) {
        & icacls.exe $dir /inheritance:r /grant:r "${user}:(OI)(CI)F" `
            '*S-1-5-18:(OI)(CI)F' '*S-1-5-32-544:(OI)(CI)F' /Q | Out-Null
        if ($LASTEXITCODE -ne 0) {
            throw "Could not restrict collector directory ACL: $dir"
        }
    }
    foreach ($file in $files) {
        & icacls.exe $file /inheritance:r /grant:r "${user}:F" `
            '*S-1-5-18:F' '*S-1-5-32-544:F' /Q | Out-Null
        if ($LASTEXITCODE -ne 0) {
            throw "Could not restrict collector file ACL: $file"
        }
    }
}

function Protect-CollectorAcl {
    param([switch]$FilesOnly)
    if (-not (Test-Path -LiteralPath $BaseDir -PathType Container)) { return }
    if (-not $FilesOnly) {
        $defaultBase = [System.IO.Path]::GetFullPath((Join-Path $env:LOCALAPPDATA 'PoolGuardCollector'))
        $isDefault = $BaseDir.TrimEnd([char]'\') -ieq $defaultBase.TrimEnd([char]'\')
        foreach ($name in @('spool', 'bindings')) {
            $dataDir = Join-Path $BaseDir $name
            if ($isDefault) {
                New-Item -ItemType Directory -Force -Path $dataDir | Out-Null
            }
            if (Test-Path -LiteralPath $dataDir -PathType Container) {
                Set-CollectorAcl -Path $dataDir -Recurse
            }
        }
    }
    foreach ($file in @($ConfigFile, $SettingsFile, $TokenFile, $PidFile,
                            $LogOut, $LogErr, $ManifestFile,
                            ($LogOut + '.prev'), ($LogErr + '.prev'))) {
        if ($file -and (Test-Path -LiteralPath $file -PathType Leaf)) {
            Set-CollectorAcl -Path $file
        }
    }
}

function Get-ChildScopeProcesses([string]$ScriptPath) {
    $rows = @()
    try {
        $rows = @(Get-CimInstance Win32_Process -ErrorAction Stop | Where-Object {
            $_.Name -match '^python(w)?\.exe$' -and $_.CommandLine -and
            $_.CommandLine.IndexOf($ScriptPath, [System.StringComparison]::OrdinalIgnoreCase) -ge 0
        })
    } catch {
        if (Test-Path -LiteralPath $PidFile) {
            $pidValue = 0
            if ([int]::TryParse((Get-Content -Raw -LiteralPath $PidFile).Trim(), [ref]$pidValue)) {
                try {
                    $p = Get-Process -Id $pidValue -ErrorAction Stop
                    if ($p) {
                        $cim = Get-CimInstance Win32_Process -Filter "ProcessId=$pidValue" -ErrorAction Stop
                        if ($cim.CommandLine -and $cim.CommandLine.IndexOf($ScriptPath,
                                [System.StringComparison]::OrdinalIgnoreCase) -ge 0) {
                            $rows = @($cim)
                        }
                    }
                } catch { }
            }
        }
    }
    return $rows
}

function Stop-CollectorProcesses {
    $stopped = 0
    $ids = @()
    if (Test-Path -LiteralPath $PidFile) {
        $pidValue = 0
        if ([int]::TryParse((Get-Content -Raw -LiteralPath $PidFile).Trim(), [ref]$pidValue)) {
            try {
                $cim = Get-CimInstance Win32_Process -Filter "ProcessId=$pidValue" -ErrorAction Stop
                if ($cim.CommandLine -and $cim.CommandLine.IndexOf($CollectorScript,
                        [System.StringComparison]::OrdinalIgnoreCase) -ge 0) {
                    $ids += $pidValue
                }
            } catch { }
        }
    }
    foreach ($row in @(Get-ChildScopeProcesses $CollectorScript)) {
        if (-not ($ids -contains [int]$row.ProcessId)) {
            $ids += [int]$row.ProcessId
        }
    }
    foreach ($id in $ids) {
        try {
            $p = Get-Process -Id $id -ErrorAction Stop
            if ($p) {
                Stop-Process -Id $id -Force -ErrorAction Stop
                $stopped += 1
            }
        } catch { }
    }
    Remove-Item -LiteralPath $PidFile -Force -ErrorAction SilentlyContinue
    return $stopped
}

function Get-BasePython {
    $py = Get-Command py.exe -ErrorAction SilentlyContinue
    if ($py) {
        $candidate = & $py.Source -3.12 -c 'import sys; print(sys.executable)' 2>$null
        if ($LASTEXITCODE -eq 0 -and $candidate) {
            $candidate = ($candidate | Select-Object -First 1).ToString().Trim()
            if (Test-Path -LiteralPath $candidate -PathType Leaf) {
                Assert-Python312 $candidate
                return $candidate
            }
        }
    }
    foreach ($name in @('python.exe', 'python3.exe')) {
        $cmd = Get-Command $name -ErrorAction SilentlyContinue
        if ($cmd) {
            try {
                Assert-Python312 $cmd.Source
                return $cmd.Source
            } catch { }
        }
    }
    throw 'Python 3.12 was not found. Install Python 3.12 or pass -PythonPath (developer use).'
}

function Resolve-InstallPython {
    if ($PythonPath) {
        if (-not $SkipDependencies) {
            throw '-PythonPath is a developer/test override and requires -SkipDependencies.'
        }
        $exe = [System.IO.Path]::GetFullPath($PythonPath)
        Assert-Python312 $exe
        return $exe
    }
    if (-not (Test-Path -LiteralPath $VenvDir -PathType Container)) {
        $base = Get-BasePython
        $parent = Split-Path -Parent $VenvDir
        New-Item -ItemType Directory -Force -Path $parent | Out-Null
        & $base -m venv $VenvDir
        if ($LASTEXITCODE -ne 0) { throw 'Creating the Python virtual environment failed.' }
    }
    Assert-Python312 $VenvPython
    if (-not $SkipDependencies) {
        & $VenvPython -m pip install --disable-pip-version-check -r (Join-Path $Source 'requirements.txt')
        if ($LASTEXITCODE -ne 0) { throw 'Installing collector dependencies failed.' }
    }
    return $VenvPython
}

function Write-Manifest([string]$PythonExe) {
    $files = [ordered]@{}
    foreach ($file in (Get-ChildItem -LiteralPath $AppDir -File | Sort-Object Name)) {
        $files[$file.Name] = (Get-FileHash -LiteralPath $file.FullName -Algorithm SHA256).Hash
    }
    $commit = ''
    try {
        $git = Get-Command git.exe -ErrorAction SilentlyContinue
        if ($git) {
            $candidate = & $git.Source -C $Source rev-parse HEAD 2>$null
            if ($LASTEXITCODE -eq 0 -and $candidate) {
                $commit = ($candidate | Select-Object -First 1).ToString().Trim()
            }
        }
    } catch { }
    $manifest = [ordered]@{
        installed_at = (Get-Date).ToString('o')
        base_dir = $BaseDir
        source = $Source
        source_commit = $commit
        python = $PythonExe
        files = $files
    }
    $json = $manifest | ConvertTo-Json -Depth 6
    [System.IO.File]::WriteAllText($ManifestFile, $json, (New-Object System.Text.UTF8Encoding($false)))
}

function Install-Code {
    Assert-Interactive
    if (-not (Test-Path -LiteralPath (Join-Path $Source 'collector.py') -PathType Leaf)) {
        throw "Source directory does not look like the collector: $Source"
    }
    if ($Source.TrimEnd([char]'\') -ieq $AppDir.TrimEnd([char]'\')) {
        throw 'Run upgrade from a new source directory, not from the installed collector directory.'
    }
    foreach ($name in $RuntimeFiles) {
        if (-not (Test-Path -LiteralPath (Join-Path $Source $name) -PathType Leaf)) {
            throw "Missing runtime file in source: $name"
        }
    }
    $wasRunning = @(Get-ChildScopeProcesses $CollectorScript).Count -gt 0
    if ($wasRunning) {
        [void](Stop-CollectorProcesses)
    }
    New-Item -ItemType Directory -Force -Path $BaseDir, $AppDir | Out-Null
    foreach ($name in $RuntimeFiles) {
        Copy-Item -LiteralPath (Join-Path $Source $name) -Destination (Join-Path $AppDir $name) -Force
    }
    $ops = Join-Path $AppDir 'collector.ps1'
    $sourceOps = Join-Path $Source 'collector.ps1'
    if (Test-Path -LiteralPath $sourceOps -PathType Leaf) {
        Copy-Item -LiteralPath $sourceOps -Destination $ops -Force
    } elseif ($PSCommandPath -and ([System.IO.Path]::GetFullPath($PSCommandPath) -ine $ops)) {
        Copy-Item -LiteralPath $PSCommandPath -Destination $ops -Force
    } elseif (-not (Test-Path -LiteralPath $ops -PathType Leaf)) {
        throw 'Collector operations script is not available for installation.'
    }
    # Retired protocol gateways are never part of the installed runtime.
    Remove-Item -LiteralPath (Join-Path $AppDir 'proxy_reader.py') -Force -ErrorAction SilentlyContinue
    if (-not (Test-Path -LiteralPath $ConfigFile)) {
        $configParent = Split-Path -Parent $ConfigFile
        if ($configParent) { New-Item -ItemType Directory -Force -Path $configParent | Out-Null }
        Copy-Item -LiteralPath (Join-Path $Source 'config.example.json') -Destination $ConfigFile -Force
        Write-Host "Created config template: $ConfigFile"
        Write-Host 'Edit it before enabling any real source.'
    }
    $pythonExe = Resolve-InstallPython
    Write-Manifest $pythonExe
    Protect-CollectorAcl
    Write-Host "Installed collector at $AppDir"
    Write-Host "Python: $pythonExe"
    Write-Host "Config: $ConfigFile"
    Write-Host "Manifest: $ManifestFile"
    if (-not $wasRunning) {
        Write-Host 'Collector is stopped. Configure credentials, prepare bindings, then run start.'
    } else {
        Write-Host 'Collector was running; restarting it.'
        Start-Collector
    }
}

function Read-Settings {
    if (-not (Test-Path -LiteralPath $SettingsFile -PathType Leaf)) {
        throw "No collector credentials configured. Run configure first."
    }
    $settings = Get-Content -Raw -LiteralPath $SettingsFile | ConvertFrom-Json
    if (-not $settings.device_id -or -not $settings.endpoint) {
        throw 'Collector settings are incomplete. Run configure again.'
    }
    if ($settings.device_id -eq 'windows-preview' -or
        $settings.device_id -notmatch '^[A-Za-z0-9_-]{1,64}$') {
        throw 'Collector device id is invalid or reserved for preview.'
    }
    return $settings
}

function Read-Token {
    if (-not (Test-Path -LiteralPath $TokenFile -PathType Leaf)) {
        throw 'Collector token is not configured. Run configure first.'
    }
    $protected = ([System.IO.File]::ReadAllText($TokenFile)).Trim()
    if (-not $protected) { throw 'Collector token file is empty.' }
    $secure = ConvertTo-SecureString $protected
    $bstr = [System.Runtime.InteropServices.Marshal]::SecureStringToBSTR($secure)
    try {
        return [System.Runtime.InteropServices.Marshal]::PtrToStringBSTR($bstr)
    } finally {
        [System.Runtime.InteropServices.Marshal]::ZeroFreeBSTR($bstr)
    }
}

function Start-Collector {
    Assert-Interactive
    Assert-Installed
    if (@(Get-ChildScopeProcesses $CollectorScript).Count -gt 0) {
        Write-Host 'Collector is already running; not starting a duplicate.'
        return
    }
    Protect-CollectorAcl
    if (-not (Test-Path -LiteralPath $ConfigFile -PathType Leaf)) {
        throw "Collector config not found: $ConfigFile"
    }
    try {
        $config = Get-Content -Raw -LiteralPath $ConfigFile | ConvertFrom-Json
    } catch {
        throw "Collector config is not valid JSON: $ConfigFile"
    }
    if (-not @($config.sources | Where-Object { $_.enabled -eq $true })) {
        throw 'No source is enabled in the collector config. Edit the config before starting.'
    }
    if ($PythonPath) {
        if (-not $SkipDependencies) {
            throw '-PythonPath is a developer/test override and requires -SkipDependencies.'
        }
        $pythonExe = [System.IO.Path]::GetFullPath($PythonPath)
    } else {
        $pythonExe = $VenvPython
    }
    Assert-Python312 $pythonExe
    $settings = Read-Settings
    $token = Read-Token
    if ($token.Length -lt 32) { throw 'Collector token is too short.' }
    $oldToken = $env:COLLECTOR_TOKEN
    $oldDevice = $env:COLLECTOR_DEVICE_ID
    $oldEndpoint = $env:COLLECTOR_ENDPOINT
    $oldCa = $env:COLLECTOR_CA_FILE
    try {
        if (Test-Path -LiteralPath $LogOut) { Move-Item -LiteralPath $LogOut -Destination ($LogOut + '.prev') -Force }
        if (Test-Path -LiteralPath $LogErr) { Move-Item -LiteralPath $LogErr -Destination ($LogErr + '.prev') -Force }
        $env:COLLECTOR_DEVICE_ID = [string]$settings.device_id
        $env:COLLECTOR_ENDPOINT = [string]$settings.endpoint
        $env:COLLECTOR_TOKEN = $token
        if ($settings.PSObject.Properties.Name -contains 'ca_file' -and $settings.ca_file) {
            $env:COLLECTOR_CA_FILE = [string]$settings.ca_file
        } else {
            Remove-Item Env:COLLECTOR_CA_FILE -ErrorAction SilentlyContinue
        }
        $process = Start-Process -FilePath $pythonExe -ArgumentList @($CollectorScript, '--config', $ConfigFile) `
            -WorkingDirectory $AppDir -WindowStyle Hidden -PassThru `
            -RedirectStandardOutput $LogOut -RedirectStandardError $LogErr
        if (-not $process) { throw 'Collector process could not be started.' }
        Start-Sleep -Seconds 2
        if ($process.HasExited) {
            $tail = ''
            if (Test-Path -LiteralPath $LogErr) {
                $tail = (Get-Content -LiteralPath $LogErr -Tail 8 -ErrorAction SilentlyContinue) -join [Environment]::NewLine
            }
            Remove-Item -LiteralPath $PidFile -Force -ErrorAction SilentlyContinue
            throw "Collector exited immediately (exit code $($process.ExitCode)). $tail"
        }
        [System.IO.File]::WriteAllText($PidFile, [string]$process.Id,
            (New-Object System.Text.UTF8Encoding($false)))
        Write-Host "Collector started. PID $($process.Id), session $([System.Diagnostics.Process]::GetProcessById($process.Id).SessionId)."
        Write-Host "Logs: $LogOut / $LogErr"
    } finally {
        if ($null -eq $oldToken) { Remove-Item Env:COLLECTOR_TOKEN -ErrorAction SilentlyContinue } else { $env:COLLECTOR_TOKEN = $oldToken }
        if ($null -eq $oldDevice) { Remove-Item Env:COLLECTOR_DEVICE_ID -ErrorAction SilentlyContinue } else { $env:COLLECTOR_DEVICE_ID = $oldDevice }
        if ($null -eq $oldEndpoint) { Remove-Item Env:COLLECTOR_ENDPOINT -ErrorAction SilentlyContinue } else { $env:COLLECTOR_ENDPOINT = $oldEndpoint }
        if ($null -eq $oldCa) { Remove-Item Env:COLLECTOR_CA_FILE -ErrorAction SilentlyContinue } else { $env:COLLECTOR_CA_FILE = $oldCa }
        $token = $null
    }
}

function Configure-Credentials {
    Assert-Interactive
    Assert-Installed
    $device = (Read-Host 'COLLECTOR_DEVICE_ID (non-preview device identifier)').Trim()
    if ($device -notmatch '^[A-Za-z0-9_-]{1,64}$' -or $device -eq 'windows-preview') {
        throw 'Device id is invalid or is reserved for the preview device.'
    }
    $endpoint = (Read-Host 'COLLECTOR_ENDPOINT (https://.../huoke/api/groups/ingest)').Trim()
    if ($endpoint -notmatch '^https://') { throw 'Collector endpoint must use HTTPS.' }
    try { $uri = [Uri]$endpoint } catch { throw 'Collector endpoint is not a valid URL.' }
    if ($uri.Scheme -ne 'https' -or -not $uri.Host -or $uri.UserInfo -or $uri.Query -or $uri.Fragment -or
        ($uri.AbsolutePath -notin @('/huoke/api/groups/ingest', '/api/groups/ingest'))) {
        throw 'Collector endpoint must be an HTTPS ingest URL without credentials, query or fragment.'
    }
    $ca = (Read-Host 'COLLECTOR_CA_FILE (optional, Enter to skip)').Trim()
    if ($ca) {
        $ca = [System.IO.Path]::GetFullPath($ca)
        if (-not (Test-Path -LiteralPath $ca -PathType Leaf)) { throw 'CA file does not exist.' }
    }
    $secureToken = Read-Host -AsSecureString 'COLLECTOR_TOKEN (hidden; at least 32 characters)'
    $bstr = [System.Runtime.InteropServices.Marshal]::SecureStringToBSTR($secureToken)
    try {
        $plain = [System.Runtime.InteropServices.Marshal]::PtrToStringBSTR($bstr)
    } finally {
        [System.Runtime.InteropServices.Marshal]::ZeroFreeBSTR($bstr)
    }
    try {
        if (-not $plain -or $plain.Length -lt 32) { throw 'Collector token must be at least 32 characters.' }
        $protected = ConvertFrom-SecureString $secureToken
    } finally {
        $plain = $null
        $secureToken = $null
        $bstr = [IntPtr]::Zero
    }
    New-Item -ItemType Directory -Force -Path $BaseDir | Out-Null
    $settings = [ordered]@{
        version = 1
        device_id = $device
        endpoint = $endpoint
        ca_file = $ca
    }
    $json = $settings | ConvertTo-Json -Depth 4
    [System.IO.File]::WriteAllText($SettingsFile, $json, (New-Object System.Text.UTF8Encoding($false)))
    [System.IO.File]::WriteAllText($TokenFile, $protected, [System.Text.Encoding]::ASCII)
    Protect-CollectorAcl -FilesOnly
    Write-Host "Credentials stored. Settings: $SettingsFile"
    Write-Host 'The token is encrypted with current-user DPAPI; neither file belongs in the repository.'
    Write-Host "Edit $ConfigFile for the allowlist, bind authorized windows, then run start."
}

function Install-Startup {
    Assert-Interactive
    Assert-Installed
    if (-not (Test-Path -LiteralPath $InstalledScript -PathType Leaf)) {
        throw 'Installed operations script is missing. Run install again.'
    }
    if (-not (Test-Path -LiteralPath $ConfigFile -PathType Leaf) -or
        -not (Test-Path -LiteralPath $SettingsFile -PathType Leaf) -or
        -not (Test-Path -LiteralPath $TokenFile -PathType Leaf)) {
        throw 'Configure credentials and config before enabling logon startup.'
    }
    New-Item -ItemType Directory -Force -Path $StartupDir | Out-Null
    $link = Join-Path $StartupDir 'PoolGuardCollector.lnk'
    $cmd = Join-Path $StartupDir 'PoolGuardCollector.cmd'
    if (Test-Path -LiteralPath $cmd) { Remove-Item -LiteralPath $cmd -Force }
    $shell = New-Object -ComObject WScript.Shell
    $shortcut = $shell.CreateShortcut($link)
    $shortcut.TargetPath = Join-Path $env:SystemRoot 'System32\WindowsPowerShell\v1.0\powershell.exe'
    $shortcut.Arguments = "-NoProfile -WindowStyle Hidden -ExecutionPolicy Bypass -File `"$InstalledScript`" start -BaseDir `"$BaseDir`""
    $shortcut.WorkingDirectory = $AppDir
    $shortcut.WindowStyle = 7
    $shortcut.Description = 'PoolGuard QQ/WeChat collector (interactive user session)'
    $shortcut.Save()
    Write-Host "Logon startup enabled: $link"
    Write-Host 'It runs only in the signed-in user desktop session. Use remove-startup or uninstall to disable.'
}

function Remove-Startup {
    foreach ($name in @('PoolGuardCollector.lnk', 'PoolGuardCollector.cmd')) {
        $path = Join-Path $StartupDir $name
        if (Test-Path -LiteralPath $path) { Remove-Item -LiteralPath $path -Force }
    }
    Write-Host "Logon startup disabled (if present): $StartupDir"
}

function Show-Status {
    $installed = Test-Path -LiteralPath $CollectorScript -PathType Leaf
    $processes = @(Get-ChildScopeProcesses $CollectorScript)
    Write-Host "Base: $BaseDir"
    Write-Host "Installed: $installed"
    if (Test-Path -LiteralPath $ManifestFile) { Write-Host "Install manifest: $ManifestFile" }
    Write-Host "Config: $ConfigFile ($(if (Test-Path -LiteralPath $ConfigFile) { 'present' } else { 'missing' }))"
    Write-Host "Settings: $SettingsFile ($(if (Test-Path -LiteralPath $SettingsFile) { 'present' } else { 'missing' }))"
    Write-Host "Token (DPAPI): $TokenFile ($(if (Test-Path -LiteralPath $TokenFile) { 'present' } else { 'missing' }))"
    $startup = Join-Path $StartupDir 'PoolGuardCollector.lnk'
    Write-Host "Logon startup: $(if (Test-Path -LiteralPath $startup) { 'enabled' } else { 'disabled' })"
    if ($processes.Count -eq 0) {
        Write-Host 'Running: no'
    } else {
        Write-Host 'Running: yes'
        foreach ($p in $processes) { Write-Host "  PID $($p.ProcessId), session $($p.SessionId)" }
    }
    foreach ($log in @($LogOut, $LogErr)) {
        if (Test-Path -LiteralPath $log) {
            $tail = @(Get-Content -LiteralPath $log -Tail 8 -ErrorAction SilentlyContinue)
            if ($tail.Count -gt 0) {
                Write-Host "--- $log (tail) ---"
                $tail | ForEach-Object { Write-Host $_ }
            }
        }
    }
}

function Remove-InstalledRuntime {
    Stop-CollectorProcesses | Out-Null
    Set-Location -LiteralPath ([System.IO.Path]::GetTempPath())
    foreach ($dir in @($AppDir, $VenvDir)) {
        if (Test-Path -LiteralPath $dir) {
            Remove-Item -LiteralPath $dir -Recurse -Force -ErrorAction Stop
        }
    }
    Remove-Item -LiteralPath $ManifestFile -Force -ErrorAction SilentlyContinue
    Remove-Item -LiteralPath $PidFile -Force -ErrorAction SilentlyContinue
}

try {
    switch ($Action) {
        'install' {
            Install-Code
        }
        'upgrade' {
            if (-not (Test-Path -LiteralPath $CollectorScript -PathType Leaf)) {
                throw 'Collector is not installed; use install.'
            }
            Install-Code
        }
        'configure' {
            Configure-Credentials
        }
        'start' {
            Start-Collector
        }
        'stop' {
            $n = Stop-CollectorProcesses
            Write-Host "Stopped $n collector process(es)."
            if (Test-Path -LiteralPath (Join-Path $StartupDir 'PoolGuardCollector.lnk')) {
                Write-Host 'Logon startup remains enabled; run remove-startup to disable it for future logons.'
            }
        }
        'status' {
            Show-Status
        }
        'install-startup' {
            Install-Startup
        }
        'remove-startup' {
            Remove-Startup
        }
        'uninstall' {
            if ($PurgeData -eq $false -and -not (Test-Path -LiteralPath $AppDir)) {
                Write-Host 'No installed collector runtime found.'
            }
            Remove-Startup
            Remove-InstalledRuntime
            if ($PurgeData) {
                if (Test-Path -LiteralPath $BaseDir) {
                    Remove-Item -LiteralPath $BaseDir -Recurse -Force -ErrorAction Stop
                }
                Write-Host "Uninstalled and purged $BaseDir"
            } else {
                Write-Host "Uninstalled runtime. Kept config, credentials, spool and bindings in $BaseDir"
            }
        }
    }
    exit 0
} catch {
    Write-Error $_.Exception.Message
    exit 1
}
