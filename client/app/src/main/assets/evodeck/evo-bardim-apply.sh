#!/system/bin/sh
# evo-bardim-apply.sh on|off|apply - затемнение верхней/нижней системных полос SystemUI.
# on    - поднять нативный хук evo-bardimhook*.so в com.android.systemui (инъекция
#         evo-inject* на время permissive, затем SELinux возвращается в Enforcing);
# off   - записать bar.dim=off (хук вернёт полосам alpha 1.0);
# apply - применить сохранённое состояние apply/status-bardim.
# Файл bar.dim пишется на месте (printf > file), хук держит его fd открытым.
# Тот же хук умеет скрывать полосы (bar.hide) — этим управляет evo-barhide-apply.sh.
set -u

DIR=$(cd "$(dirname "$0")" && pwd)
[ -r "$DIR/evo-common.sh" ] || { echo "APPLY_FAIL no evo-common.sh"; exit 1; }
. "$DIR/evo-common.sh"

TAG=evo-bardim
LOG=$LOGS/bardim-apply.log
HOOKLOG=$LOGS/bardim-hook.log
STATUS=$DIR/status-bardim
TMP_STATUS=$RUN/bardim-status
DIM=$BASE/bar.dim
ALIVE=$PIDS/bardim.alive
TARGET=com.android.systemui

evo_cmd "${1:-}"
evo_killed
evo_log_init

if [ "$CMD" = "apply" ]; then
    evo_read "$STATUS"
    case "$EVO_VAL" in off) CMD=off ;; *) CMD=on ;; esac
fi

if [ "$CMD" = "off" ]; then
    if [ ! -f "$DIM" ]; then : > "$DIM" 2>/dev/null; chmod 666 "$DIM" 2>/dev/null; fi
    evo_read "$DIM"
    if [ "$EVO_VAL" != "off" ]; then { printf '%s' 'off' > "$DIM"; } 2>/dev/null; fi
    evo_put off "$STATUS" "$TMP_STATUS"
    evo_log "off"
    echo "APPLY_OK $TAG off"
    exit 0
fi

if ! evo_wait_pid "$TARGET"; then
    evo_log "no $TARGET pid"
    echo "APPLY_FAIL $TAG no host pid"
    exit 2
fi

case "$(readlink "/proc/$PID/exe" 2>/dev/null)" in
    *app_process64*)
        HOOK=$BIN/evo-bardimhook64.so
        INJ=$BIN/evo-inject64
        HNAME=evo-bardimhook64.so
        ;;
    *)
        HOOK=$BIN/evo-bardimhook32.so
        INJ=$BIN/evo-inject32
        HNAME=evo-bardimhook32.so
        ;;
esac

[ -x "$INJ" ] || { echo "APPLY_FAIL $TAG no injector $INJ"; exit 1; }
[ -f "$HOOK" ] || { echo "APPLY_FAIL $TAG no hook $HOOK"; exit 1; }

# Heartbeat хука в /dev/evodeck/bardim.alive - uptime (сек), обновляется ~2 раза в секунду.
# Не число (обрыв записи, мусор) — протух: под set -u арифметика с ним уронила бы скрипт.
alive_fresh() {
    [ -f "$ALIVE" ] || return 1
    _hb=$(cat "$ALIVE" 2>/dev/null)
    case "$_hb" in ''|*[!0-9]*) return 1 ;; esac
    _up=$(awk '{print int($1)}' /proc/uptime 2>/dev/null)
    case "$_up" in ''|*[!0-9]*) return 1 ;; esac
    [ $((_up - _hb)) -lt 60 ]
}
STALE_COUNT=$RUN/bardim-stale-count
KILL_AT=$RUN/bardim-kill-at

if grep -qs "$HNAME" "/proc/$PID/maps" 2>/dev/null; then
    if alive_fresh; then
        rm -f "$STALE_COUNT" 2>/dev/null
        evo_read "$STATUS"; [ "$EVO_VAL" = on ] || evo_put on "$STATUS" "$TMP_STATUS"
        [ -f "$DIM" ] || { : > "$DIM" 2>/dev/null; chmod 666 "$DIM" 2>/dev/null; }
        evo_hb_label "$ALIVE"
        echo "APPLY_OK $TAG already resident pid=$PID"
        exit 0
    fi
    _now=$(awk '{print int($1)}' /proc/uptime 2>/dev/null)
    case "$_now" in ''|*[!0-9]*) _now=0 ;; esac
    _sc=$(awk '{print $1}' "$STALE_COUNT" 2>/dev/null)
    _st=$(awk '{print $2}' "$STALE_COUNT" 2>/dev/null)
    case "$_sc" in ''|*[!0-9]*) _sc=0 ;; esac
    case "$_st" in ''|*[!0-9]*) _st=0 ;; esac
    # Старый счётчик не должен копить «долг» на kill через часы.
    if [ "$_st" -gt 0 ] && [ $((_now - _st)) -gt 600 ]; then _sc=0; fi
    _sc=$((_sc + 1))
    { printf '%s %s\n' "$_sc" "$_now" > "$STALE_COUNT"; } 2>/dev/null
    if [ "$_sc" -lt 2 ]; then
        evo_log "stale hook pid=$PID (count=$_sc, ждём)"
        echo "APPLY_RETRY $TAG stale count=$_sc"
        exit 0
    fi
    # Не перезапускаем SystemUI чаще раза в 30 минут: если хук не инициализируется
    # (другая сборка/нет поля), это не должно превращаться в цикл kill.
    _last=$(cat "$KILL_AT" 2>/dev/null)
    case "$_last" in ''|*[!0-9]*) _last=0 ;; esac
    if [ "$_last" -gt 0 ] && [ $((_now - _last)) -lt 1800 ]; then
        rm -f "$STALE_COUNT" 2>/dev/null
        evo_log "stale hook pid=$PID - kill cooldown (last=$_last now=$_now)"
        echo "APPLY_RETRY $TAG stale cooldown"
        exit 0
    fi
    rm -f "$STALE_COUNT" 2>/dev/null
    { printf '%s\n' "$_now" > "$KILL_AT"; } 2>/dev/null
    evo_log "stale hook pid=$PID - restarting host (count=$_sc)"
    kill "$PID" 2>/dev/null
    sleep 2
    if ! evo_wait_pid "$TARGET"; then
        evo_log "no host after restart"
        echo "APPLY_FAIL $TAG no host after restart"
        exit 2
    fi
    if grep -qs "$HNAME" "/proc/$PID/maps" 2>/dev/null; then
        evo_log "hook still resident after restart pid=$PID"
        echo "APPLY_FAIL $TAG hook still resident"
        exit 1
    fi
fi

if [ ! -f "$DIM" ]; then : > "$DIM" 2>/dev/null; chmod 666 "$DIM" 2>/dev/null; fi
if ! evo_lock bardim; then
    evo_log "inject lock busy"
    echo "APPLY_FAIL $TAG inject lock busy"
    exit 1
fi

# Хук открывает bar.hide при инъекции. Новый экземпляр начинает с «не скрывать»: иначе срок, оставшийся
# от прошлого процесса или загрузки, спрятал бы полосы без ведома EvoDeck.
{ printf '0\n' > "$BASE/bar.hide"; } 2>/dev/null
chmod 666 "$BASE/bar.hide" 2>/dev/null

if evo_log_enabled; then
    { : > "$HOOKLOG"; } 2>/dev/null
    chmod 666 "$HOOKLOG" 2>/dev/null
fi

OLD=$(getenforce 2>/dev/null || echo Enforcing)
[ "$OLD" = Enforcing ] && evo_se_owe
setenforce 0 2>/dev/null
evo_log "inject pid=$PID via ${INJ##*/}"
_out=/dev/null
if evo_log_enabled; then _out=$LOG; fi
if command -v timeout >/dev/null 2>&1; then
    timeout -s KILL 20 "$INJ" "$PID" "$HOOK" </dev/null >>"$_out" 2>&1
else
    "$INJ" "$PID" "$HOOK" </dev/null >>"$_out" 2>&1
fi
RC=$?
evo_enforce_restore

if grep -qs "$HNAME" "/proc/$PID/maps" 2>/dev/null; then
    evo_put on "$STATUS" "$TMP_STATUS"
    evo_log "ok pid=$PID rc=$RC"
    echo "APPLY_OK $TAG on pid=$PID"
    exit 0
fi
evo_put off "$STATUS" "$TMP_STATUS"
evo_log "fail pid=$PID rc=$RC"
echo "APPLY_FAIL $TAG inject rc=$RC"
exit 1
