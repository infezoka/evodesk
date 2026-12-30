#!/system/bin/sh
# Android-side sleep capture for ACC off. Pushed and started by scripts/sleep-capture.ps1.
#   sh cap.sh run      # foreground loop; start it detached: setsid nohup sh cap.sh run &
#   sh cap.sh status   # alive? session dir, sizes
#   sh cap.sh stop     # kill helpers, restore pm_print_times / pm_debug_messages
# Writes only under /data/local/tmp/evo-sleep. Survives cold reboot (files stay on /data).
# Runtime-only kernel knobs (reset by reboot): /sys/power/pm_print_times, pm_debug_messages.
# Details: docs/COLD-REBOOT-DIAGNOSIS.md, section "23:32: не хватило 3 секунд".
B=/data/local/tmp/evo-sleep
MAXSEC=${MAXSEC:-2700}   # sampler lifetime, wall-clock seconds
HOTSEC=${HOTSEC:-150}    # dense sampling after screen goes off

now_s() { date +%s; }
stamp() { echo "$(date +%T) up=$(cut -d' ' -f1 /proc/uptime)"; }

ws_file() {
    for f in /sys/kernel/debug/wakeup_sources /d/wakeup_sources; do
        [ -r "$f" ] && { echo "$f"; return; }
    done
}

susp_stats() {
    if [ -d /sys/power/suspend_stats ]; then
        for f in success fail failed_freeze failed_prepare failed_suspend failed_suspend_late \
                 failed_suspend_noirq failed_resume last_failed_dev last_failed_errno last_failed_step; do
            [ -r /sys/power/suspend_stats/$f ] && printf '%s=%s ' "$f" "$(tr '\n' ',' < /sys/power/suspend_stats/$f)"
        done
        echo
    elif [ -r /sys/kernel/debug/suspend_stats ]; then
        tr '\n' ' ' < /sys/kernel/debug/suspend_stats; echo
    else
        echo "suspend_stats: n/a"
    fi
}

wakefulness() {
    timeout 3 dumpsys power 2>/dev/null | grep -m1 -o 'mWakefulness=[A-Za-z]*'
}

meta() {
    echo "### meta $(stamp)"
    echo "boot_id=$(cat /proc/sys/kernel/random/boot_id)"
    getprop ro.build.fingerprint
    getprop sys.boot.reason; getprop sys.boot.reason.last; getprop persist.sys.boot.reason.history
    echo "--- /sys/power"
    for f in state mem_sleep wakeup_count pm_freeze_timeout pm_async pm_print_times pm_debug_messages pm_test autosleep; do
        [ -r /sys/power/$f ] && echo "$f: $(cat /sys/power/$f 2>&1 | tr '\n' ' ')"
    done
    echo "stats: $(susp_stats)"
    echo "--- wakeup_sources: $(ws_file)"
    WS=$(ws_file); [ -n "$WS" ] && cat "$WS"
    echo "--- /sys/class/wakeup count: $(ls /sys/class/wakeup 2>/dev/null | wc -l)"
    echo "--- dumpsys power"
    timeout 10 dumpsys power 2>&1 | sed -n '/^POWER MANAGER/,/^Display Power/p' | head -150
    echo "--- car power"
    timeout 10 dumpsys car_service --services CarPowerManagementService 2>&1 | head -60
    timeout 10 dumpsys car_service --services GarageModeService 2>&1 | head -20
    echo "--- cmd car_service help (power/garage)"
    timeout 10 cmd car_service -h 2>&1 | grep -iE 'garage|power|suspend|shutdown' | head -30
    echo "--- AP_POWER_STATE_REQ 0x11410A00 (root read)"
    timeout 5 cmd car_service get-property-value 0x11410A00 2>&1 | head -5
    echo "--- jobs (garage/idle)"
    timeout 10 dumpsys jobscheduler 2>&1 | grep -E 'Pending queue|Active jobs|^  JOB #|Running' | head -40
    echo "--- recently installed / updated apps (/data/app mtime)"
    ls -lt /data/app 2>/dev/null | head -25
    ls -ltd /data/app/*/* 2>/dev/null | head -40
    echo "--- disabled packages"
    pm list packages -d 2>&1
    echo "--- vpn / network / usb"
    ip -br link 2>/dev/null || ip link
    ip -br addr 2>/dev/null
    pm list packages 2>/dev/null | grep -iE 'vpn|wireguard'
    ls /sys/bus/usb/devices 2>/dev/null; cat /sys/bus/usb/devices/*/product 2>/dev/null
    sm list-volumes all 2>&1
    echo "--- our processes"
    ps -A -o PID,PPID,STAT,NAME,ARGS 2>/dev/null | grep -E 'EvoCar|watcher|housekeeping|evodeck|fogbrake|qnxcmd|telnet|app_process' | grep -v grep
    tail -5 /data/data/com.evolute.evodeck/files/power.log 2>/dev/null
    tail -5 /data/data/com.evolute.fogbrake/files/power.log 2>/dev/null
}

sampler() {
    S=$1
    WS=$(ws_file)
    start=$(now_s); hot_until=0; prev=""; i=0
    while :; do
        t=$(now_s)
        [ $((t - start)) -gt $MAXSEC ] && { echo "$(stamp) sampler: MAXSEC reached" >> $S/events.txt; break; }
        wf=$(wakefulness)
        if [ "$wf" != "$prev" ]; then
            echo "$(stamp) WAKEFULNESS ${prev:-?} -> ${wf:-?}" >> $S/events.txt
            case "$wf" in
                *Awake*) ;;
                *) hot_until=$((t + HOTSEC))
                   { echo "### $(stamp) full at screen-off"; [ -n "$WS" ] && cat "$WS"; } >> $S/ws-full.txt ;;
            esac
            prev=$wf
        fi
        if [ $t -le $hot_until ]; then
            i=$((i + 1))
            {
                echo "--- $(stamp) $wf"
                echo "stats: $(susp_stats)"
                echo "wakeup_count: $(cat /sys/power/wakeup_count 2>/dev/null)"
                # active kernel wakeup sources: column 6 = active_since (ms) > 0
                [ -n "$WS" ] && awk 'NR > 1 && $6 > 0 { print "WS-ACTIVE " $0 }' "$WS"
                if [ $((i % 2)) -eq 1 ]; then
                    timeout 3 dumpsys power 2>/dev/null | sed -n '/^Wake Locks:/,/^$/p;/^Suspend Blockers:/,/^$/p'
                fi
                ps -A -o STAT,PID,NAME 2>/dev/null | grep '^D' | head -20 | while read _st _pid _nm; do
                    echo "D-STATE $_st $_pid $_nm"
                    echo "  CMD $(tr '\0' ' ' < /proc/$_pid/cmdline 2>/dev/null)"
                    echo "  WCHAN $(cat /proc/$_pid/wchan 2>/dev/null)"
                    ls -l /proc/$_pid/fd 2>/dev/null | grep -E 'logger|\.csv|/storage/' | sed 's/^/  FD /'
                done
            } >> $S/hot.txt
            if [ $((i % 10)) -eq 0 ] && [ -n "$WS" ]; then
                { echo "### $(stamp) full"; cat "$WS"; } >> $S/ws-full.txt
            fi
            sync
            sleep 1
        else
            echo "$(stamp) ${wf:-?}" >> $S/cold.txt
            sleep 2
        fi
    done
}

case "$1" in
run)
    mkdir -p $B
    S=$B/s-$(date +%m%d-%H%M%S)
    mkdir -p $S
    echo "$S" > $B/current
    cat /proc/sys/kernel/random/boot_id > $S/boot_id
    for f in pm_print_times pm_debug_messages; do
        if [ -w /sys/power/$f ]; then
            cat /sys/power/$f > $S/orig.$f
            echo 1 > /sys/power/$f
        fi
    done
    meta > $S/meta.txt 2>&1
    logcat -b all -v threadtime -v uid -f $S/logcat.txt -r 4096 -n 8 &
    echo $! > $S/pid.logcat
    cat /dev/kmsg > $S/kmsg.txt &
    echo $! > $S/pid.kmsg
    renice -n -10 -p "$(cat $S/pid.logcat)" "$(cat $S/pid.kmsg)" >/dev/null 2>&1
    echo $$ > $S/pid.main
    echo "$(stamp) started session $S" >> $S/events.txt
    sync
    sampler $S
    echo "$(stamp) sampler exit" >> $S/events.txt
    kill "$(cat $S/pid.logcat)" "$(cat $S/pid.kmsg)" 2>/dev/null
    sync
    ;;
status)
    S=$(cat $B/current 2>/dev/null)
    [ -z "$S" ] && { echo "no session"; exit 0; }
    echo "session $S"
    echo "boot_id now $(cat /proc/sys/kernel/random/boot_id) / session $(cat $S/boot_id)"
    for p in main logcat kmsg; do
        pid=$(cat $S/pid.$p 2>/dev/null)
        if [ -n "$pid" ] && [ -d /proc/$pid ]; then echo "$p $pid alive"; else echo "$p ${pid:-?} dead"; fi
    done
    ls -l $S
    tail -3 $S/events.txt
    ;;
stop)
    S=$(cat $B/current 2>/dev/null)
    [ -z "$S" ] && { echo "no session"; exit 0; }
    for p in main logcat kmsg; do
        pid=$(cat $S/pid.$p 2>/dev/null)
        [ -n "$pid" ] && kill "$pid" 2>/dev/null
    done
    # restore only within the same boot (after a reboot the knobs are already default)
    if [ "$(cat /proc/sys/kernel/random/boot_id)" = "$(cat $S/boot_id)" ]; then
        for f in pm_print_times pm_debug_messages; do
            [ -r $S/orig.$f ] && cat $S/orig.$f > /sys/power/$f
        done
    fi
    echo "$(stamp) stopped" >> $S/events.txt
    sync
    echo "stopped $S"
    ;;
*)
    echo "usage: $0 run|status|stop"; exit 1 ;;
esac
