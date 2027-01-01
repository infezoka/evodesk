#!/system/bin/sh
# evo-avas-apply.sh on|off|apply|check [источник] — звук AVAS (Acoustic Vehicle Alerting System), docs/AVAS.md.
# on  — заглушить AVAS: вендорный HIDL IAudioControl.setAvasMode(0) через EvoAvas (evo.dex);
# off — вернуть штатный звук: setAvasMode(1);
# apply — по сохранённому статусу apply/status-avas_mute (on/off);
# check — доступен ли HIDL-сервис, режим не меняет.
# Источник (boot, wake, vendor:…) идёт в logs/avas-trace.log. vendor — AVAS включил кто-то другой: пишем, чьи ключи,
# и последние строки logcat об AVAS.
# Работает в Enforcing (root app_process): проверено 20.12.2026.
set -u

DIR=$(cd "$(dirname "$0")" && pwd)
[ -r "$DIR/evo-common.sh" ] || { echo "APPLY_FAIL no evo-common.sh"; exit 1; }
. "$DIR/evo-common.sh"

TAG=evo-avas
LOG=$LOGS/avas-trace.log
STATUS=$DIR/status-avas_mute
TMP_STATUS=$RUN/avas-status

if [ "${1:-}" = check ]; then CMD=check; else evo_cmd "${1:-}"; evo_killed; fi
SRC=${2:-shell}
case "$SRC" in *[!A-Za-z0-9_.:,=-]*) SRC=bad-source ;; esac
evo_log_init

if [ "$CMD" = "apply" ]; then
    evo_read "$STATUS"
    case "$EVO_VAL" in off) CMD=off ;; *) CMD=on ;; esac
fi

DEX="$AGENTS/evo.dex"
[ -s "$DEX" ] || DEX="$DIR/evo.dex"
[ -s "$DEX" ] || { evo_log "$CMD src=$SRC FAIL no evo.dex"; echo "APPLY_FAIL $TAG no evo.dex"; exit 1; }

case "$CMD" in
    off) CALL="set 1" ;;
    on) CALL="set 0" ;;
    check) CALL=get ;;
esac

# Владельца ключей видно, только пока их не перезаписал EvoDeck. Не ответили за 2 с — глушим без этого.
case "$SRC" in
    vendor*)
        WHO=$(timeout -s KILL 2 dumpsys settings 2>/dev/null | grep -E 'name:(setting_sound_avas_mode|android.car.ADAPTER/avas_mode) ' |
            sed 's/.*name:\([^ ]*\) pkg:\([^ ]*\) value:\([^ ]*\).*/\1=\3 by \2/' | tr '\n' ' ')
        evo_log "changed: ${WHO:-owner unknown}"
        ;;
esac

# Срок: зависший HAL/binder не должен держать ADB-сессию. Ждём со строкой в вывод: сессия рвётся после 8 с тишины.
RES=$PIDS/avas-out.$$
CLASSPATH=$DEX timeout -s KILL 20 app_process /system/bin EvoAvas $CALL </dev/null >"$RES" 2>&1 &
AP=$!
_n=0
while [ -d "/proc/$AP" ] && ! grep -qs '^State:.Z' "/proc/$AP/status"; do
    evo_sleep
    _n=$((_n + 1))
    [ $((_n % 4)) = 0 ] && echo "wait"
done
wait "$AP" 2>/dev/null
OUT=$(tr '\n' ' ' < "$RES" 2>/dev/null)
rm -f "$RES" 2>/dev/null
case "$OUT" in
    *AVAS_OK*) ;;
    *)
        evo_log "$CMD src=$SRC FAIL ${OUT:-timeout}"
        echo "APPLY_FAIL $TAG ${OUT:-timeout}"
        exit 1
        ;;
esac

case "$CMD" in
    check)
        evo_read "$STATUS"
        echo "APPLY_OK $TAG hidl: $OUT status=${EVO_VAL:-none}"
        exit 0
        ;;
    off)
        evo_put off "$STATUS" "$TMP_STATUS"
        evo_log "off (AVAS on) src=$SRC $OUT"
        ;;
    on)
        evo_put on "$STATUS" "$TMP_STATUS"
        evo_log "on (AVAS off) src=$SRC $OUT"
        ;;
esac
# Уже заглушили — теперь можно не спеша записать, кто звал HAL (только при включённом логе).
if evo_log_enabled; then
    case "$SRC" in
        vendor*|status*)
            timeout -s KILL 4 logcat -d -v time -b main -b system -t 4000 2>/dev/null | grep -iE 'avas' |
                grep -viE 'javas|EvoAvas|avas-trace|evo-avas' | cut -c1-200 | tail -n 15 | sed 's/^/  | /' >> "$LOG" 2>/dev/null
            ;;
    esac
fi
echo "APPLY_OK $TAG $CMD"
exit 0
