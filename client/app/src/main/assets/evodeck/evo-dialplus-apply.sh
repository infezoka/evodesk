#!/system/bin/sh
# evo-dialplus-apply.sh on|off|apply - «Плюс в номерах» (docs/DIAL-PLUS.md).
# on    - инжектит evo-dialhook32.so в com.seres.dialer (arm32) под коротким
#         permissive-окном, затем возвращает Enforcing; включает флаг run/dialplus.on;
# off   - выключает флаг (хук остаётся в процессе до перезапуска dialer, но не меняет номера);
# apply - повторяет последнее состояние из apply/status-dial_plus.
set -u

DIR=$(cd "$(dirname "$0")" && pwd)
[ -r "$DIR/evo-common.sh" ] || { echo "APPLY_FAIL no evo-common.sh"; exit 1; }
. "$DIR/evo-common.sh"

TAG=evo-dialplus
LOG=$LOGS/dialplus.log
STATUS=$DIR/status-dial_plus
TMP_STATUS=$RUN/dialplus-status
FLAG=$RUN/dialplus.on
HOOK=$BIN/evo-dialhook32.so
INJ=$BIN/evo-inject32

evo_cmd "${1:-}"
evo_killed
evo_log_init

if [ "$CMD" = "apply" ]; then
    evo_read "$STATUS"
    case "$EVO_VAL" in off) CMD=off ;; *) CMD=on ;; esac
fi

[ -f "$LOG" ] || : > "$LOG"
chmod 666 "$LOG" 2>/dev/null
[ -f "$FLAG" ] || : > "$FLAG"
chmod 666 "$FLAG" 2>/dev/null

flag_put() {
    { printf '%s\n' "$1" > "$FLAG"; } 2>/dev/null
    chmod 666 "$FLAG" 2>/dev/null
}

# Хук читает флаг по открытому fd на каждом номере; `>` сначала обнуляет файл, и номер в
# этот момент ушёл бы без «+». Поэтому пишем только при смене значения (сторож зовёт раз в 60 с).
flag_set() {
    evo_read "$FLAG"
    [ "$EVO_VAL" = "$1" ] || flag_put "$1"
}

# Сколько номеров хук исправил (dialhook.log) — по журналу видно, какой звонок ушёл без «+».
fixed_count() {
    FIXED=$(grep -c 'dial number fixed' "$LOGS/dialhook.log" 2>/dev/null)
    case "$FIXED" in ''|*[!0-9]*) FIXED=0 ;; esac
}

if [ "$CMD" = "off" ]; then
    flag_set 0
    evo_put off "$STATUS" "$TMP_STATUS"
    evo_log "off"
    echo "APPLY_OK $TAG off"
    exit 0
fi

[ -x "$INJ" ] || { echo "APPLY_FAIL $TAG no injector $INJ"; exit 1; }
[ -f "$HOOK" ] || { echo "APPLY_FAIL $TAG no hook $HOOK"; exit 1; }

if ! evo_wait_pid com.seres.dialer; then
    evo_log "no com.seres.dialer pid"
    echo "APPLY_FAIL $TAG no dialer pid"
    exit 2
fi

if grep -qs 'evo-dialhook32.so' "/proc/$PID/maps" 2>/dev/null; then
    flag_set 1
    evo_read "$STATUS"
    [ "$EVO_VAL" = on ] || evo_put on "$STATUS" "$TMP_STATUS"
    fixed_count
    evo_log "already resident pid=$PID fixed=$FIXED"
    echo "APPLY_OK $TAG already resident pid=$PID fixed=$FIXED"
    exit 0
fi

if ! evo_lock dialer; then
    evo_log "inject lock busy"
    echo "APPLY_FAIL $TAG inject lock busy"
    exit 1
fi

flag_set 1
: > "$LOG" 2>/dev/null
chmod 666 "$LOG" 2>/dev/null

OLD=$(getenforce 2>/dev/null || echo Enforcing)
[ "$OLD" = Enforcing ] && evo_se_owe
setenforce 0 2>/dev/null
evo_log "inject pid=$PID via ${INJ##*/}"
if command -v timeout >/dev/null 2>&1; then
    timeout -s KILL 15 "$INJ" "$PID" "$HOOK" </dev/null >>"$LOG" 2>&1
else
    "$INJ" "$PID" "$HOOK" </dev/null >>"$LOG" 2>&1
fi
RC=$?
evo_enforce_restore

if grep -qs 'evo-dialhook32.so' "/proc/$PID/maps" 2>/dev/null; then
    evo_put on "$STATUS" "$TMP_STATUS"
    evo_log "ok pid=$PID rc=$RC"
    echo "APPLY_OK $TAG on pid=$PID"
    exit 0
fi
flag_put 0
evo_log "fail pid=$PID rc=$RC"
echo "APPLY_FAIL $TAG inject rc=$RC"
exit 1
