#!/bin/sh
# qnx-power-log.sh - QNX-side logger of the power-off context (ACC off -> sleep or power cut).
#
# Writes ONLY to /var/log/evo-power (survives reboot, verified 2026-12-08 by bmetrics rotation).
# rootfs is never touched, nothing is started at boot, no PPS is written.
# Uses only: sh (ksh), cat, ls, mv, rm, mkdir, sleep, date, kill, pidin, slog2info;
# grep / sync / nohup only when `whence` finds them. No tr/head/od (absent on this QNX).
#
#   sh /var/log/evo-power/qpl.sh run      # start (background it, see scripts/qnx-power-log.ps1)
#   sh /var/log/evo-power/qpl.sh status   # alive? sizes, last heartbeat
#   sh /var/log/evo-power/qpl.sh dump     # cat all logs (current + previous sessions)
#   sh /var/log/evo-power/qpl.sh stop     # stop logger and slog follower
#
# Reading the result after ACC on:
#   - logger still alive and `pidin info` BootTime unchanged  -> the unit SLEPT (gap in HB = sleep)
#   - logger dead, new BootTime -> unit REBOOTED; last "HB"/"PPS" lines in s1/ = last moment alive,
#     compare with ACC-off time: seconds -> power cut; minutes -> timeout/policy.
# Load: one tick per 5 s (cat of <=24 small PPS objects, written only on change),
# heartbeat line per 60 s, slog2 follower filtered in-shell. Files capped at 256 KB (x2).

D=/var/log/evo-power
MAXB=262144
TICK=5
HB=60
MAXPPS=24

have() { whence "$1" >/dev/null 2>&1; }
now() { date 2>/dev/null; }
fsize() { set -- $(ls -l "$1" 2>/dev/null); echo "${5:-0}"; }

rotate_if_big() {
    s=$(fsize "$1")
    if [ "$s" -gt "$MAXB" ]; then mv -f "$1" "$1.old" 2>/dev/null; fi
}

alive() {
    [ -f "$D/pid" ] || return 1
    p=$(cat "$D/pid" 2>/dev/null)
    [ -n "$p" ] && kill -0 "$p" 2>/dev/null
}

# Keep three previous sessions: s1 = the session that ended with the last power-off.
rotate_sessions() {
    rm -rf "$D/s3" 2>/dev/null
    [ -d "$D/s2" ] && mv "$D/s2" "$D/s3"
    [ -d "$D/s1" ] && mv "$D/s1" "$D/s2"
    mkdir -p "$D/s1"
    for f in main.log main.log.old slog.log slog.log.old pps.list; do
        [ -f "$D/$f" ] && mv -f "$D/$f" "$D/s1/$f"
    done
}

discover_pps() {
    n=0
    : > "$D/pps.list"
    for f in /pps/* /pps/*/* /pps/*/*/* /pps/*/*/*/*; do
        [ -f "$f" ] || continue
        case "$f" in
        *ower*|*POWER*|*acc*|*ACC*|*Acc*|*gnit*|*IGN*|*olt*|*VOLT*|*attery*|*BATT*|*startup*|*hutdown*|*leep*|*SLEEP*|*uspend*|*wake*|*Wake*|*WAKE*|*ifecycle*|*vm*state*|*guest*)
            n=$((n + 1))
            [ "$n" -gt "$MAXPPS" ] && break
            echo "$f" >> "$D/pps.list"
            ;;
        esac
    done
}

header() {
    {
        echo "=== START $(now)"
        echo "--- pidin info"
        pidin info 2>/dev/null
        echo "--- bmetrics"
        ls -l /var/log/bmetrics* 2>/dev/null
        echo "--- power processes"
        if have grep; then
            pidin ar 2>/dev/null | grep -i -E 'power|qvm|vmm|slm|mcu' 2>/dev/null
        fi
        echo "--- pps list"
        cat "$D/pps.list" 2>/dev/null
        echo "--- pps initial"
        while read -r f; do
            echo "## $f"
            cat "$f" 2>/dev/null
        done < "$D/pps.list"
        echo "=== HEADER END"
    } >> "$D/main.log" 2>&1
}

slog_follow() {
    # One long-lived slog2info -w; only power-related lines are kept.
    n=0
    slog2info -w 2>/dev/null | while read -r l; do
        case "$l" in
        *ower*|*POWER*|*hutdown*|*SHUTDOWN*|*uspend*|*SUSPEND*|*esume*|*RESUME*|*leep*|*SLEEP*|*akeup*|*AKEUP*|*ACC*|*acc_*|*gnition*|*IGN*|*olt*|*attery*|*BATT*|*eboot*|*REBOOT*|*qvm*|*guest*|*mcu*|*MCU*|*atchdog*|*wdt*|*WDT*|*ifecycle*)
            echo "$l" >> "$D/slog.log"
            n=$((n + 1))
            if [ "$n" -ge 50 ]; then n=0; rotate_if_big "$D/slog.log"; fi
            ;;
        esac
    done
}

qpl_run() {
    trap '' HUP
    mkdir -p "$D" || exit 1
    if alive; then echo "QPL already running pid=$(cat "$D/pid")"; exit 0; fi
    rotate_sessions
    echo $$ > "$D/pid"
    discover_pps
    header

    slog_follow &
    echo $! > "$D/slog.pid"

    i=0
    t=0
    last=0
    while :; do
        i=0
        while read -r f; do
            i=$((i + 1))
            c=$(cat "$f" 2>/dev/null)
            eval "p=\"\$prev_$i\""
            if [ "$c" != "$p" ]; then
                { echo "PPS $(now) $f"; echo "$c"; } >> "$D/main.log"
                eval "prev_$i=\"\$c\""
            fi
        done < "$D/pps.list"
        t=$((t + TICK))
        if [ "$t" -ge "$HB" ]; then
            t=0
            echo "HB $(now)" >> "$D/main.log"
            rotate_if_big "$D/main.log"
        fi
        # Flush to flash only when something was written (power cut may follow any moment).
        cur=$(( $(fsize "$D/main.log") + $(fsize "$D/slog.log") ))
        if [ "$cur" != "$last" ]; then
            last=$cur
            have sync && sync
        fi
        [ -f "$D/stop" ] && break
        sleep $TICK
    done
    rm -f "$D/stop" "$D/pid"
    echo "=== STOP $(now)" >> "$D/main.log"
}

qpl_status() {
    if alive; then echo "QPL alive pid=$(cat "$D/pid")"; else echo "QPL not running"; fi
    ls -l "$D" "$D/s1" 2>/dev/null
    pidin info 2>/dev/null
}

qpl_dump() {
    for s in "" s1/ s2/; do
        for f in main.log.old main.log slog.log.old slog.log; do
            [ -f "$D/$s$f" ] || continue
            echo "##### $s$f"
            cat "$D/$s$f"
        done
    done
}

qpl_stop() {
    : > "$D/stop"
    # Only our own follower; never slay slog2info by name (other sessions may use it).
    # slog2info -w itself exits on SIGPIPE at its next line once the reader is gone.
    [ -f "$D/slog.pid" ] && kill "$(cat "$D/slog.pid")" 2>/dev/null
    if alive; then kill "$(cat "$D/pid")" 2>/dev/null; fi
    rm -f "$D/pid" "$D/slog.pid" "$D/stop"
    echo "QPL stopped"
}

case "$1" in
run) qpl_run ;;
status) qpl_status ;;
dump) qpl_dump ;;
stop) qpl_stop ;;
*) echo "usage: $0 run|status|dump|stop"; exit 2 ;;
esac
