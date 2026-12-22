# Installs the daemon for the current Windows user and starts it at every sign-in.
#   powershell -ExecutionPolicy Bypass -File install.ps1
#   powershell -ExecutionPolicy Bypass -File install.ps1 -Uninstall
param([switch]$Uninstall)
$ErrorActionPreference = 'Stop'

$script = Join-Path $PSScriptRoot 'wrist_trackpad.py'
$home_ = Join-Path $env:LOCALAPPDATA 'wrist-trackpad'
$venv = Join-Path $home_ 'venv'
$shortcut = Join-Path ([Environment]::GetFolderPath('Startup')) 'Wrist Trackpad.lnk'
$rule = 'Wrist Trackpad'

function Stop-Daemon {
    Get-CimInstance Win32_Process -Filter "Name = 'pythonw.exe'" |
        Where-Object { $_.CommandLine -like '*wrist_trackpad.py*serve*' } |
        ForEach-Object { Stop-Process -Id $_.ProcessId -Force -ErrorAction SilentlyContinue }
}

# Windows shows its administrator prompt for this one step.
function Invoke-Admin([string]$command) {
    $encoded = [Convert]::ToBase64String([Text.Encoding]::Unicode.GetBytes($command))
    try {
        $p = Start-Process powershell -Verb RunAs -Wait -PassThru -WindowStyle Hidden `
            -ArgumentList '-NoProfile', '-EncodedCommand', $encoded
        return $p.ExitCode -eq 0
    } catch { return $false }
}

if ($Uninstall) {
    Stop-Daemon
    Remove-Item $shortcut -ErrorAction SilentlyContinue
    if (Test-Path $venv) { Remove-Item $venv -Recurse -Force }
    if (Get-NetFirewallRule -Group $rule -ErrorAction SilentlyContinue) {
        [void](Invoke-Admin "Remove-NetFirewallRule -Group '$rule'")
    }
    Write-Host "Removed. Paired watches are still in $env:APPDATA\wrist-trackpad; delete it to forget them."
    exit 0
}

$python = $null
foreach ($try in @(@('py', '-3'), @('python'))) {
    $rest = @($try | Select-Object -Skip 1)
    try {
        & $try[0] @rest -c 'import sys; sys.exit(sys.version_info < (3, 9))' 2>$null
        if ($LASTEXITCODE -eq 0) { $python = $try; break }
    } catch { }
}
if (-not $python) { throw 'Python 3.9 or later is needed. Get it from https://www.python.org/downloads/ and run this again.' }

Stop-Daemon
$rest = @($python | Select-Object -Skip 1)
& $python[0] @rest -m venv $venv
if ($LASTEXITCODE) { throw 'Could not create the Python environment.' }
& "$venv\Scripts\python.exe" -m pip install --quiet --disable-pip-version-check --only-binary cryptography cryptography
if ($LASTEXITCODE) { throw 'Could not install the cryptography package.' }

$add = @"
`$ErrorActionPreference = 'Stop'
Get-NetFirewallRule -Group '$rule' -ErrorAction SilentlyContinue | Remove-NetFirewallRule
`$common = @{ Group = '$rule'; Direction = 'Inbound'; Action = 'Allow'; Profile = 'Private,Domain'; RemoteAddress = 'LocalSubnet' }
New-NetFirewallRule @common -DisplayName '$rule (UDP)' -Protocol UDP -LocalPort 47800
New-NetFirewallRule @common -DisplayName '$rule (TCP)' -Protocol TCP -LocalPort 47800,47801
"@
if (-not (Invoke-Admin $add)) {
    Write-Warning 'The firewall was not changed, so the watch may not get through. Run this again to retry.'
}
if (Get-NetConnectionProfile | Where-Object NetworkCategory -eq 'Public') {
    Write-Warning "Windows treats a network you are on as Public, where the watch is blocked. If it is your home network, set it to Private in Settings > Network & internet."
}

$link = (New-Object -ComObject WScript.Shell).CreateShortcut($shortcut)
$link.TargetPath = "$venv\Scripts\pythonw.exe"
$link.Arguments = "`"$script`" serve"
$link.WorkingDirectory = $PSScriptRoot
$link.Save()
Start-Process $link.TargetPath -ArgumentList $link.Arguments -WorkingDirectory $PSScriptRoot

Start-Sleep 3
if (-not (Get-NetUDPEndpoint -LocalPort 47800 -ErrorAction SilentlyContinue)) {
    throw "The daemon did not start. To see why, run: & '$venv\Scripts\python.exe' '$script' serve"
}
Write-Host "Running, and it will start when you sign in. To pair a watch:`n"
Write-Host "  & '$venv\Scripts\python.exe' '$script' pair`n"
