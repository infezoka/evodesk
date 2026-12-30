#!/system/bin/sh
# evo-avmvoice-apply.sh on|off|check|events — голос автопарковки com.seres.avm (docs/MUTE-VOICE.md, «Автопарковка»).
# on     — запустить EvoAvmMute (evo-avm-voice.dex): ставит громкость 0 плееру каждой фразы;
# off    — остановить и вернуть громкость; check — жив ли; events — последние подавленные фразы.
# В процесс камеры ничего не загружаем. Enforcing не трогаем: runcon u:r:shell:s0, как evo-voice-apply.sh.
set -u

DIR=$(cd "$(dirname "$0")" && pwd)
[ -r "$DIR/evo-common.sh" ] || { echo "APPLY_FAIL no evo-common.sh"; exit 1; }
. "$DIR/evo-common.sh"

TAG=evo-avmvoice
LOG=$LOGS/avm-voice.log
FLAG=$RUN/avm-voice.on
OUT=$RUN/avm-voice.out
DEX=$AGENTS/evo-avm-voice.dex
LOCK=$HOLDS/evo-avmvoice.lock
# Должно совпадать с EvoAvmMute.VERSION (native/voice/EvoAvmMute.java).
VERSION=v1

CMD=${1:-}
case "$CMD" in
    on|off|check|events) ;;
    *) echo "APPLY_FAIL usage: $0 on|off|check|events"; exit 2 ;;
esac

# pid живых помощников -> $ALL (сам `sh -c`, который их запускает, не считается); $OLDV=1 — есть другой версии.
voice_scan() {
    ALL=
    OLDV=0
    for p in $(pgrep -f '[E]voAvmMute run' 2>/dev/null); do
        LINE=
        { LINE=$(tr '\000' ' ' < "/proc/$p/cmdline"); } 2>/dev/null
        case "$LINE" in *CLASSPATH=*) ;; *'EvoAvmMute run'*)
            ALL="$ALL $p"
            case "$LINE" in *" $VERSION "|*" $VERSION") ;; *) OLDV=1 ;; esac ;;
        esac
    done
    ALL=${ALL# }
    return 0
}

flag_put() {
    { printf '%s\n' "$1" > "$FLAG"; } 2>/dev/null
    chmod 666 "$FLAG" 2>/dev/null
}

voice_unlock() {
    evo_read "$LOCK/pid"
    [ "$EVO_VAL" = "$$" ] && rm -rf "$LOCK" 2>/dev/null
    return 0
}

if [ "$CMD" = check ]; then
    voice_scan
    evo_read "$FLAG"
    if [ -n "$ALL" ] && [ "$OLDV" = 0 ] && [ "$EVO_VAL" = on ]; then echo "APPLY_OK $TAG alive pid=$ALL"; else echo "APPLY_FAIL $TAG not running"; fi
    exit 0
fi

if [ "$CMD" = events ]; then
    grep -aE ' (MUTE|MISS|RESTORE) ' "$LOG" 2>/dev/null | tail -n 20 | sed 's/^/AVM /'
    exit 0
fi

# Выключить можно всегда; включать при аварийном выключателе — нет.
[ "$CMD" = on ] && evo_killed

# Ждём со строкой в вывод: ADB-сессия приложения рвётся после 8 с молчания.
voice_wait() { echo "wait"; evo_sleep; }

_n=0
while ! mkdir "$LOCK" 2>/dev/null; do
    _n=$((_n + 1))
    evo_read "$LOCK/pid"
    if [ -n "$EVO_VAL" ] && [ ! -d "/proc/$EVO_VAL" ] || { [ -z "$EVO_VAL" ] && [ $_n -gt 6 ]; }; then rm -rf "$LOCK" 2>/dev/null; continue; fi
    [ $_n -gt 20 ] && { echo "APPLY_FAIL $TAG busy"; exit 1; }
    voice_wait
done
echo $$ > "$LOCK/pid"
trap 'voice_unlock' EXIT
trap 'exit 1' INT TERM HUP
evo_log_init

if [ "$CMD" = off ]; then
    flag_put off
    voice_scan
    [ -n "$ALL" ] || { echo "APPLY_OK $TAG off"; exit 0; }
    # Наблюдатель проверяет флаг раз в 2 с.
    _n=0
    while [ -n "$ALL" ] && [ $_n -lt 16 ]; do voice_wait; _n=$((_n + 1)); voice_scan; done
    if [ -n "$ALL" ]; then
        kill -9 $ALL 2>/dev/null
        evo_log "off: no clean exit, killed $ALL"
        voice_wait
        voice_scan
        [ -n "$ALL" ] && { echo "APPLY_FAIL $TAG off: still alive pid=$ALL"; exit 1; }
        echo "APPLY_OK $TAG off: killed"
        exit 0
    fi
    evo_log "off"
    echo "APPLY_OK $TAG off"
    exit 0
fi

[ -s "$DEX" ] || { echo "APPLY_FAIL $TAG no evo-avm-voice.dex"; exit 1; }
evo_read "$FLAG"
voice_scan
if [ -n "$ALL" ] && [ "$OLDV" = 0 ] && [ "$EVO_VAL" = on ]; then
    echo "APPLY_OK $TAG already running pid=$ALL"
    exit 0
fi
# Помощник другой версии или ещё выходит после off: дождаться, иначе новый флаг оставил бы двоих.
[ "$OLDV" = 1 ] && flag_put off
_n=0
while [ -n "$ALL" ] && [ $_n -lt 12 ]; do voice_wait; _n=$((_n + 1)); voice_scan; done
[ -n "$ALL" ] && kill -9 $ALL 2>/dev/null

flag_put on
: > "$OUT"
chmod 666 "$OUT" 2>/dev/null
evo_log "on: launch by=$$"
runcon u:r:shell:s0 /system/bin/sh -c \
    "CLASSPATH='$DEX' setsid app_process /system/bin EvoAvmMute run '$FLAG' '$LOG' $VERSION </dev/null >'$OUT' 2>&1 &" 2>>"$OUT"
RC=$?
_n=0
while [ "$RC" = 0 ] && [ $_n -lt 18 ]; do
    voice_wait
    _n=$((_n + 1))
    voice_scan
    if [ -n "$ALL" ] && sed -n "/launch by=$$\$/,\$p" "$LOG" 2>/dev/null | grep -q ' installed '; then
        echo "APPLY_OK $TAG on pid=$ALL"
        exit 0
    fi
    [ -z "$ALL" ] && [ $_n -ge 6 ] && break
done
if [ "$RC" = 0 ] && [ -n "$ALL" ]; then
    # На загрузке ГУ JVM стартует долго: помощник жив — не гасим.
    echo "APPLY_OK $TAG on pid=$ALL pending"
    exit 0
fi
flag_put off
WHY=$(tail -n 2 "$OUT" 2>/dev/null | tr '\n' ' ')
evo_log "on: rc=$RC ${WHY:-no output}"
echo "APPLY_FAIL $TAG rc=$RC ${WHY:-no output}"
exit 1
