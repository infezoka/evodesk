# Read-only: who keeps Android awake (wakelocks, mic capture, wakeup sources).
#   .\scripts\sleep-blockers.ps1 [-Device 192.0.2.10:5555] [-Out .\dist\sleep-blockers-<time>]
# Run with ACC on, screen on, ~1 min before ACC off (and again with the screen off if possible).
# Writes nothing to the device. ADB on this unit already runs as root.
# Context: docs/COLD-REBOOT-DIAGNOSIS.md, section "Причина: always-on микрофон Huawei voice".
param(
    [string]$Device = '192.0.2.10:5555',
    [string]$Adb = "$env:LOCALAPPDATA\Android\Sdk\platform-tools\adb.exe",
    [string]$Out = ''
)
$ErrorActionPreference = 'Continue'
if (-not (Test-Path $Adb)) { Write-Error "adb not found: $Adb"; exit 1 }
if (-not $Out) { $Out = Join-Path (Split-Path $PSScriptRoot -Parent) ('dist\sleep-blockers-' + (Get-Date -Format 'yyyyMMdd-HHmmss')) }
New-Item -ItemType Directory -Force $Out | Out-Null

function Run([string]$name, [string]$cmd) {
    $f = Join-Path $Out ($name + '.txt')
    "### $name`n### $cmd`n" | Set-Content $f -Encoding utf8
    & $Adb -s $Device shell $cmd 2>&1 | Out-File -Append $f -Encoding utf8
    Write-Host ("  {0,-20} {1}" -f $name, (Get-Item $f).Length + ' B')
}

& $Adb connect $Device | Out-Null
$dev = (& $Adb devices) -join "`n"
if ($dev -notmatch [regex]::Escape($Device)) { Write-Error "device not connected: $Device"; exit 2 }

Write-Host "collecting into $Out"
Run 'identity'   'cat /proc/sys/kernel/random/boot_id; cat /proc/uptime; date; dumpsys power | grep -E "mWakefulness=|mHalAutoSuspendModeEnabled|mHoldingWakeLockSuspendBlocker|mHoldingDisplaySuspendBlocker"'
# PARTIAL wakelocks: the line "AudioIn_xx" / "AudioIn" with WorkSource{uid} = someone is capturing the mic
Run 'wakelocks'  'dumpsys power | sed -n "/Wake Locks:/,/^$/p"; dumpsys power | sed -n "/Suspend Blockers:/,/^$/p"'
# active recordings: package, source (VOICE_RECOGNITION=6, HOTWORD=1999), session
Run 'recording'  'dumpsys audio | sed -n "/Audio recording/,/^$/p"; dumpsys audio | grep -iE "rec|capture" | head -40'
Run 'flinger-in' 'dumpsys media.audio_flinger | sed -n "/Input thread/,/Output thread/p" | head -120'
Run 'policy-in'  'dumpsys media.audio_policy | sed -n "/Record clients/,/^$/p" | head -60'
Run 'kernel-ws'  'cat /d/wakeup_sources 2>/dev/null || cat /sys/kernel/debug/wakeup_sources 2>/dev/null | head -1; for f in /d/wakeup_sources /sys/kernel/debug/wakeup_sources; do [ -r $f ] && awk "NR==1 || \$6>0" $f && break; done'
Run 'kernel-wl'  'cat /sys/power/wake_lock 2>/dev/null; echo; cat /sys/power/wakeup_count 2>/dev/null'
Run 'voice-pkg'  'pm list packages -d | grep -i voice; dumpsys package com.huawei.voice.car | grep -E "versionName|enabled=|User 0:"; pidof com.huawei.voice.car; pidof com.huawei.voice.car:aibs; settings get secure enabled_accessibility_services; settings get secure voice_interaction_service'
Run 'appops-mic' 'cmd appops get com.huawei.voice.car RECORD_AUDIO; cmd appops get com.huawei.voice.car WAKE_LOCK'
Run 'our-power'  'tail -5 /data/data/com.evolute.evodeck/files/power.log; tail -5 /data/data/com.evolute.fogbrake/files/power.log; ps -A | grep -c "[E]voCar"'

# short verdict
$wl = Get-Content (Join-Path $Out 'wakelocks.txt') -Raw
$rc = Get-Content (Join-Path $Out 'recording.txt') -Raw
Write-Host ''
if ($wl -match 'AudioIn') { Write-Host 'BLOCKER: AudioIn wakelock held (mic capture) - see wakelocks.txt / recording.txt' -ForegroundColor Yellow }
else { Write-Host 'no AudioIn wakelock' -ForegroundColor Green }
if ($rc -match 'huawei\.voice') { Write-Host 'com.huawei.voice.car is recording' -ForegroundColor Yellow }
Write-Host 'done. nothing was written to the device.'
