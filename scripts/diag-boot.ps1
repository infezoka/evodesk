# Read-only boot diagnostics for the F515 head unit.
#   .\scripts\diag-boot.ps1 [-Device 192.0.2.10:5555] [-Out .\dist\diag-boot]
# ADB on this unit already runs as root; there is no `su` binary.
# Writes nothing to the device.
param(
    [string]$Device = '192.0.2.10:5555',
    [string]$Adb = "$env:LOCALAPPDATA\Android\Sdk\platform-tools\adb.exe",
    [string]$Out = ''
)
$ErrorActionPreference = 'Continue'
if (-not (Test-Path $Adb)) { Write-Error "adb not found: $Adb"; exit 1 }
if (-not $Out) { $Out = Join-Path (Split-Path $PSScriptRoot -Parent) ('dist\diag-boot-' + (Get-Date -Format 'yyyyMMdd-HHmmss')) }
New-Item -ItemType Directory -Force $Out | Out-Null

function Run([string]$name, [string]$cmd) {
    $f = Join-Path $Out ($name + '.txt')
    "### $name`n### $cmd`n" | Set-Content $f -Encoding utf8
    & $Adb -s $Device shell $cmd 2>&1 | Out-File -Append $f -Encoding utf8
    Write-Host ("  {0,-28} {1}" -f $name, (Get-Item $f).Length + ' B')
}

& $Adb connect $Device | Out-Null
$dev = (& $Adb devices) -join "`n"
Set-Content (Join-Path $Out 'devices.txt') $dev -Encoding utf8
if ($dev -notmatch [regex]::Escape($Device)) { Write-Error "device not connected: $Device"; exit 2 }

Write-Host "collecting into $Out"
Run 'identity'    'cat /proc/sys/kernel/random/boot_id; cat /proc/uptime; getprop sys.boot_completed; getprop ro.boot.bootreason; getprop ro.build.fingerprint; date'
Run 'packages'    'dumpsys package com.evolute.evodeck | grep version; dumpsys package com.evolute.fogbrake | grep version'
Run 'times'       'dumpsys package com.evolute.evodeck | grep -E firstInstallTime; dumpsys package com.evolute.fogbrake | grep -E lastUpdateTime'
Run 'boots-log'   'cat /data/data/com.evolute.evodeck/files/boots.log | tail -40'
Run 'pstore'      'ls -l /sys/fs/pstore/'
Run 'dropbox'     'dumpsys dropbox --print SYSTEM_BOOT | tail -60'
Run 'processes'   'ps -A -o PID,PPID,NAME | grep -E evodeck; ps -A -o PID,PPID,NAME | grep -E fogbrake; ps -A -o PID,PPID,NAME | grep -E EvoInject'
Run 'services'    'dumpsys activity services com.evolute.evodeck | head -60'
Run 'settings'    'settings get secure enabled_accessibility_services; settings get system screen_off_timeout; dumpsys deviceidle enabled'
Run 'staged'      'ls -l /data/local/tmp/evodeck/apply/ ; cat /data/local/tmp/evodeck/apply/status-dial_plus'
Run 'crash'       'logcat -b crash -d | tail -100'

# QNX side: BootTime tells whether the whole unit rebooted (same time as Android)
# or only the Android VM did (QNX up for hours/days).
$qnx = @'
pidin info
echo __END__
'@
$qnxFile = Join-Path $Out 'qnx-uptime.txt'
$qnx | & $Adb -s $Device shell "CLASSPATH=/data/local/tmp/evodeck/agents/evo.dex app_process /system/bin QnxCmd '' '' 25000" 2>&1 |
    Select-String -Pattern 'BootTime|QNX_' | Out-File $qnxFile -Encoding utf8
Write-Host ("  {0,-28} {1}" -f 'qnx-uptime', (Get-Item $qnxFile).Length + ' B')
Write-Host 'done. nothing was written to the device.'
