# One-trip ACC-off capture on the Android side (pairs with scripts/qnx-power-log.ps1 on QNX).
#   .\scripts\sleep-capture.ps1 -Action start      # push sleep-capture.sh, start detached logcat + /dev/kmsg + sampler
#   .\scripts\sleep-capture.ps1 -Action status
#   .\scripts\sleep-capture.ps1 -Action quiesce    # cycle-1 experiment: stop ALL our runtime (apps disabled, root loops killed)
#   .\scripts\sleep-capture.ps1 -Action collect [-WithQnx]   # pull every session + summary.txt (+ QNX logger dump)
#   .\scripts\sleep-capture.ps1 -Action restore    # pm enable our apps (after the experiment)
#   .\scripts\sleep-capture.ps1 -Action stop       # kill helpers of the current session (same boot only)
#   .\scripts\sleep-capture.ps1 -Action clean      # rm -rf /data/local/tmp/evo-sleep (after collect)
# Device writes: only /data/local/tmp/evo-sleep (+ runtime /sys/power/pm_print_times, pm_debug_messages = 1;
# reset by reboot or -Action stop). ADB on this unit is root. Plan and reading rules:
# docs/COLD-REBOOT-DIAGNOSIS.md, section "23:32: не хватило 3 секунд".
param(
    [ValidateSet('start', 'status', 'quiesce', 'restore', 'collect', 'stop', 'clean')][string]$Action = 'status',
    [string]$Device = '192.0.2.10:5555',
    [string]$Adb = "$env:LOCALAPPDATA\Android\Sdk\platform-tools\adb.exe",
    [string]$Out = '',
    [switch]$WithQnx
)
$ErrorActionPreference = 'Stop'
if (-not (Test-Path $Adb)) { Write-Error "adb not found: $Adb"; exit 1 }
$Root = Split-Path $PSScriptRoot -Parent
$B = '/data/local/tmp/evo-sleep'
$Ours = @('com.evolute.evodeck', 'com.evolute.fogbrake')

function Sh([string]$cmd) { & $Adb -s $Device shell $cmd 2>&1 }

& $Adb connect $Device | Out-Null
$dev = (& $Adb devices) -join "`n"
if ($dev -notmatch [regex]::Escape($Device)) { Write-Error "device not connected: $Device"; exit 2 }

switch ($Action) {
    'start' {
        $src = Join-Path $PSScriptRoot 'sleep-capture.sh'
        $text = [IO.File]::ReadAllText($src) -replace "`r`n", "`n"
        $tmp = Join-Path ([IO.Path]::GetTempPath()) 'evo-sleep-cap.sh'
        [IO.File]::WriteAllText($tmp, $text, [Text.UTF8Encoding]::new($false))
        Sh "mkdir -p $B" | Out-Null
        & $Adb -s $Device push $tmp "$B/cap.sh" | Write-Host
        Remove-Item $tmp
        $old = Sh "cat $B/current 2>/dev/null"
        if ($old) {
            $alive = Sh "sh $B/cap.sh status | grep 'main .* alive'"
            if ($alive) { Write-Host "already running: $old (use -Action stop first)"; Sh "sh $B/cap.sh status" | Write-Host; exit 0 }
        }
        # setsid: own session, survives adb disconnect; stdin/out detached.
        Sh "cd $B && setsid nohup sh $B/cap.sh run </dev/null >/dev/null 2>&1 &" | Out-Null
        Start-Sleep -Seconds 6
        Sh "sh $B/cap.sh status" | Write-Host
        Write-Host ''
        Write-Host 'Next: (optional) -Action quiesce; adb disconnect; ACC off, 3 min; ACC on; -Action collect -WithQnx'
    }
    'status' { Sh "sh $B/cap.sh status" | Write-Host }
    'stop' { Sh "sh $B/cap.sh stop" | Write-Host }
    'quiesce' {
        # Cycle-1 experiment "our runtime is gone at ACC off". Reversible with -Action restore.
        # Injected hooks (.so) stay in system processes until the next reboot.
        foreach ($p in $Ours) { Sh "am force-stop $p; pm disable-user --user 0 $p" | Write-Host }
        # [x] in patterns: pkill -f must not match the adb `sh -c` line that carries the pattern itself.
        Sh "pkill -f 'Evo[C]ar'; pkill -f 'watcher[.]sh'; pkill -f 'dvr-housekeepin[g]'; pkill -f 'Qnx[C]md'; true" | Out-Null
        Start-Sleep -Seconds 2
        Write-Host '--- left (should be empty except system processes):'
        Sh "ps -A -o PID,NAME,ARGS | grep -E 'EvoCar|watcher|housekeeping|qnxcmd' | grep -v grep; pm list packages -d | grep -E 'evolute|voice|vk.store'" | Write-Host
        Sh "S=`$(cat $B/current); echo `$(date +%T) QUIESCE evodeck+fogbrake disabled, root loops killed >> `$S/events.txt" | Out-Null
    }
    'restore' {
        foreach ($p in $Ours) { Sh "pm enable $p" | Write-Host }
        Write-Host 'Our apps enabled. FogBrake: open once (master ON) if it does not come up by itself.'
    }
    'collect' {
        if (-not $Out) { $Out = Join-Path $Root ('dist\sleep-capture-' + (Get-Date -Format 'yyyyMMdd-HHmmss')) }
        New-Item -ItemType Directory -Force $Out | Out-Null
        $nowBoot = (Sh 'cat /proc/sys/kernel/random/boot_id' | Out-String).Trim()
        "boot_id_now=$nowBoot" | Set-Content (Join-Path $Out 'now.txt') -Encoding utf8
        Sh 'cat /proc/uptime; date; tail -3 /data/data/com.evolute.evodeck/files/boots.log 2>/dev/null; tail -20 /data/data/com.evolute.evodeck/files/power.log; tail -20 /data/data/com.evolute.fogbrake/files/power.log' |
            Out-File -Append (Join-Path $Out 'now.txt') -Encoding utf8
        & $Adb -s $Device pull $B $Out | Write-Host
        # verdict + filtered timeline per session
        $sum = Join-Path $Out 'summary.txt'
        "now boot_id: $nowBoot" | Set-Content $sum -Encoding utf8
        foreach ($s in Get-ChildItem (Join-Path $Out 'evo-sleep') -Directory -Filter 's-*' | Sort-Object Name) {
            $bid = (Get-Content (Join-Path $s.FullName 'boot_id') -ErrorAction SilentlyContinue | Out-String).Trim()
            $verdict = if ($bid -eq $nowBoot) { 'SAME BOOT (slept or never powered off)' } else { 'BOOT CHANGED (cold start)' }
            Add-Content $sum "`n===== $($s.Name)  boot_id=$bid  -> $verdict" -Encoding utf8
            $ev = Join-Path $s.FullName 'events.txt'
            if (Test-Path $ev) { Get-Content $ev | Add-Content $sum -Encoding utf8 }
            Add-Content $sum "`n--- logcat: CarPower / suspend / our apps" -Encoding utf8
            Get-ChildItem $s.FullName -Filter 'logcat.txt*' | Sort-Object Name -Descending | ForEach-Object {
                Select-String -Path $_.FullName -Pattern 'CAR\.POWER|Failed to Suspend|SystemSuspend|suspend_|PowerManagerService: (Going|Waking|Sleep)|Sleep timeout|GarageMode|ShutdownProcessing|onApPowerStateChange|EvoCar|evodeck|fogbrake' |
                    ForEach-Object { $_.Line }
            } | Select-Object -Last 400 | Add-Content $sum -Encoding utf8
            Add-Content $sum "`n--- kmsg: PM core (failed devices, freezer, wakeup aborts)" -Encoding utf8
            $km = Join-Path $s.FullName 'kmsg.txt'
            if (Test-Path $km) {
                Select-String -Path $km -Pattern 'PM: |Freezing|freez|failed to suspend|error -|Some devices|wakeup|Wakeup|aborting|suspend entry|suspend exit|Restarting tasks|Disabling non-boot|returned -|after [0-9]{6,} usecs' |
                    ForEach-Object { $_.Line } | Select-Object -Last 400 | Add-Content $sum -Encoding utf8
            }
            Add-Content $sum "`n--- hot.txt: active wakeup sources, suspend_stats, D-state" -Encoding utf8
            $hot = Join-Path $s.FullName 'hot.txt'
            if (Test-Path $hot) {
                Select-String -Path $hot -Pattern '^--- |^stats:|WS-ACTIVE|D-STATE|PARTIAL' | ForEach-Object { $_.Line } |
                    Select-Object -Last 300 | Add-Content $sum -Encoding utf8
            }
        }
        Write-Host "saved $Out"
        Write-Host "summary: $sum"
        if ($WithQnx) { & (Join-Path $PSScriptRoot 'qnx-power-log.ps1') -Action collect -Device $Device -Adb $Adb }
    }
    'clean' { Sh "sh $B/cap.sh stop >/dev/null 2>&1; rm -rf $B; echo removed" | Write-Host }
}
