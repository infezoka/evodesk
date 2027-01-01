#!/system/bin/sh
# evo-cover-apply.sh on|off|apply - обложка/трек локального плеера на штатной
# карточке com.seres.media.listen (source 90) через нативный хук evo-coverhook64.so.
set -u

DIR=$(cd "$(dirname "$0")" && pwd)
[ -r "$DIR/evo-common.sh" ] || { echo "APPLY_FAIL no evo-common.sh"; exit 1; }
. "$DIR/evo-common.sh"

TAG=evo-cover
LOG=$LOGS/cover-apply.log
HOOKLOG=$LOGS/coverhook.log
STATUS=$DIR/status-cluster_cover
TMP_STATUS=$RUN/cover-status
FLAG=$RUN/cover.on
FLAG_HIDE=$RUN/cover.hide
HOOK=$BIN/evo-coverhook64.so
INJ=$BIN/evo-inject64

CMD=${1:-}
ARG=${2:-}
case "$CMD" in
    on|off|apply) evo_cmd "$CMD" ;;
    stock|evodeck|hidden) ;;
    *) echo "APPLY_FAIL $TAG bad-command"; exit 1 ;;
esac
evo_killed
evo_log_init

flag_set() {
    _ff=$1; _fv=$2
    evo_read "$_ff"
    [ "$EVO_VAL" = "$_fv" ] && return 0
    { printf '%s\n' "$_fv" > "$_ff"; } 2>/dev/null
    chmod 666 "$_ff" 2>/dev/null
}
flag_put() { flag_set "$FLAG" "$1"; }

MODE=
case "$CMD" in
    stock|evodeck|hidden) MODE=$CMD ;;
    on) MODE=evodeck ;;
    off) MODE=stock ;;
    apply)
        if [ -n "$ARG" ]; then
            MODE=$ARG
        else
            evo_read "$STATUS"
            case "$EVO_VAL" in
                stock|evodeck|hidden) MODE=$EVO_VAL ;;
                on) MODE=evodeck ;;
                off) MODE=stock ;;
                *)
                    evo_read "$FLAG_HIDE"
                    if [ "$EVO_VAL" = 1 ]; then MODE=hidden; else
                        evo_read "$FLAG"
                        if [ "$EVO_VAL" = 1 ]; then MODE=evodeck; else MODE=stock; fi
                    fi ;;
            esac
        fi ;;
    *) echo "APPLY_FAIL $TAG bad-command"; exit 1 ;;
esac
case "$MODE" in stock|evodeck|hidden) ;; *) echo "APPLY_FAIL $TAG bad-mode"; exit 1 ;; esac

if [ "$MODE" = stock ]; then
    flag_set "$FLAG" 0
    flag_set "$FLAG_HIDE" 0
    evo_put stock "$STATUS" "$TMP_STATUS"
    evo_log "stock"
    echo "APPLY_OK $TAG stock"
    exit 0
fi
set_mode_flags() {
    if [ "$MODE" = hidden ]; then
        flag_set "$FLAG_HIDE" 1
        flag_set "$FLAG" 0
    else
        flag_set "$FLAG" 1
        flag_set "$FLAG_HIDE" 0
    fi
}

# Хук жив: heartbeat в /dev/evodeck/cover.alive — uptime (сек), пишется потоком раз в ~1 с.
# Сравниваем с текущим /proc/uptime; date/mtime не используем (разъезжаются после NTP-синка).
ALIVE=$PIDS/cover.alive
HOOK_SHA=$(sha256sum "$HOOK" 2>/dev/null | awk '{print $1}')
HASH_FILE=$RUN/cover.hook.sha
# Не число (обрыв записи, мусор) — считаем протухшим: под set -u арифметика с ним уронила бы
# скрипт без строки APPLY_*.
alive_fresh() {
    [ -f "$ALIVE" ] || return 1
    _hb=$(cat "$ALIVE" 2>/dev/null)
    case "$_hb" in ''|*[!0-9]*) return 1 ;; esac
    _up=$(awk '{print int($1)}' /proc/uptime 2>/dev/null)
    case "$_up" in ''|*[!0-9]*) return 1 ;; esac
    [ $((_up - _hb)) -lt 60 ]
}
STALE_COUNT=$RUN/cover-stale-count
KILL_AT=$RUN/cover-kill-at
# Не перезапускаем media.listen чаще раза в KILL_COOLDOWN с (как у bardim).
KILL_COOLDOWN=1800
LOCKED=0

uptime_sec() {
    _us=$(awk '{print int($1)}' /proc/uptime 2>/dev/null)
    case "$_us" in ''|*[!0-9]*) _us=0 ;; esac
    printf '%s\n' "$_us"
}

# 0 — пауза после последнего kill ещё действует. Метка из прошлой загрузки (uptime меньше)
# паузой не считается.
kill_pause_active() {
    _last=$(cat "$KILL_AT" 2>/dev/null)
    case "$_last" in ''|*[!0-9]*) return 1 ;; esac
    [ "$_last" -gt 0 ] || return 1
    _last_now=$(uptime_sec)
    [ "$_last" -le "$_last_now" ] || return 1
    [ $((_last_now - _last)) -lt "$KILL_COOLDOWN" ]
}

# Метка kill пишется и читается обратно до kill: без неё следующий вызов снова убил бы хост.
mark_kill() {
    _mk_now=$(uptime_sec)
    { printf '%s\n' "$_mk_now" > "$KILL_AT"; } 2>/dev/null || return 1
    _mk_back=$(cat "$KILL_AT" 2>/dev/null)
    [ "$_mk_back" = "$_mk_now" ]
}

# Пустой хеш — «неизвестно», а не «версия изменилась»: живой хук без хеша не убиваем.
hook_hash_matches() {
    [ -z "$HOOK_SHA" ] && return 0
    [ "$(cat "$HASH_FILE" 2>/dev/null)" = "$HOOK_SHA" ]
}

ensure_inject_lock() {
    [ "$LOCKED" = 1 ] && return 0
    if ! evo_lock media_listen; then
        evo_log "inject lock busy"
        echo "APPLY_FAIL $TAG inject lock busy"
        exit 1
    fi
    LOCKED=1
    return 0
}

already_resident() {
    rm -f "$STALE_COUNT" 2>/dev/null
    set_mode_flags
    evo_put "$MODE" "$STATUS" "$TMP_STATUS"
    evo_hb_label "$ALIVE"
    echo "APPLY_OK $TAG already resident pid=$PID mode=$MODE"
    exit 0
}

retry_pause() {
    rm -f "$STALE_COUNT" 2>/dev/null
    set_mode_flags
    evo_put "$MODE" "$STATUS" "$TMP_STATUS"
    evo_log "$1"
    echo "APPLY_RETRY $TAG $2"
    exit 0
}

[ -x "$INJ" ] || { echo "APPLY_FAIL $TAG no injector $INJ"; exit 1; }
[ -f "$HOOK" ] || { echo "APPLY_FAIL $TAG no hook $HOOK"; exit 1; }
# Файлы флагов должны существовать до загрузки .so: хук открывает их в конструкторе один раз.
[ -f "$FLAG" ] || flag_set "$FLAG" 0
[ -f "$FLAG_HIDE" ] || flag_set "$FLAG_HIDE" 0

if ! evo_wait_pid com.seres.media.listen; then
    evo_log "no com.seres.media.listen pid"
    echo "APPLY_FAIL $TAG no host pid"
    exit 2
fi

if grep -qs 'evo-coverhook64.so' "/proc/$PID/maps" 2>/dev/null; then
    if alive_fresh && hook_hash_matches; then
        already_resident
    fi
    if alive_fresh; then
        # Живой хук, непустой HOOK_SHA не совпал с записанным (или файла хеша нет):
        # перезапускаем media.listen с той же паузой и замком, что и stale-ветка.
        if kill_pause_active; then
            retry_pause "hook version changed — kill cooldown" "version cooldown"
        fi
        ensure_inject_lock
        if ! evo_wait_pid com.seres.media.listen; then
            evo_log "no host after version restart"
            echo "APPLY_FAIL $TAG no host after version restart"
            exit 2
        fi
        if grep -qs 'evo-coverhook64.so' "/proc/$PID/maps" 2>/dev/null; then
            if alive_fresh && hook_hash_matches; then
                already_resident
            fi
            if kill_pause_active; then
                retry_pause "hook version changed — kill cooldown" "version cooldown"
            fi
            if ! mark_kill; then
                evo_log "kill marker not written — host paused"
                echo "APPLY_FAIL $TAG kill marker"
                exit 1
            fi
            rm -f "$STALE_COUNT" 2>/dev/null
            evo_log "hook version changed — restart host"
            kill "$PID" 2>/dev/null
            sleep 2
            if ! evo_wait_pid com.seres.media.listen; then
                evo_log "no host after version restart"
                echo "APPLY_FAIL $TAG no host after version restart"
                exit 2
            fi
            if grep -qs 'evo-coverhook64.so' "/proc/$PID/maps" 2>/dev/null; then
                evo_log "old hook still resident after restart"
                echo "APPLY_FAIL $TAG old hook still resident"
                exit 1
            fi
        fi
    else
    # Два подряд stale-срабатывания (не дальше 10 мин друг от друга) — только тогда убиваем хост.
    # Счётчик: «<число> <uptime>»; не число (битый файл) — с нуля.
    _now=$(uptime_sec)
    _sc=$(awk '{print $1}' "$STALE_COUNT" 2>/dev/null)
    _st=$(awk '{print $2}' "$STALE_COUNT" 2>/dev/null)
    case "$_sc" in ''|*[!0-9]*) _sc=0 ;; esac
    case "$_st" in ''|*[!0-9]*) _st=0 ;; esac
    if [ "$_st" -gt 0 ] && { [ "$_st" -gt "$_now" ] || [ $((_now - _st)) -gt 600 ]; }; then _sc=0; fi
    _sc=$((_sc + 1))
    { printf '%s %s\n' "$_sc" "$_now" > "$STALE_COUNT"; } 2>/dev/null
    if [ "$_sc" -lt 2 ]; then
        set_mode_flags
        evo_put "$MODE" "$STATUS" "$TMP_STATUS"
        evo_log "stale hook pid=$PID (count=$_sc, ожидание)"
        echo "APPLY_RETRY $TAG stale count=$_sc"
        exit 0
    fi
    # Хук не инициализируется (другая сборка плеера) — это не должно стать циклом kill.
    if kill_pause_active; then
        retry_pause "stale hook pid=$PID — kill cooldown" "stale cooldown"
    fi
    ensure_inject_lock
    if ! evo_wait_pid com.seres.media.listen; then
        evo_log "no host after restart"
        echo "APPLY_FAIL $TAG no host after restart"
        exit 2
    fi
    if grep -qs 'evo-coverhook64.so' "/proc/$PID/maps" 2>/dev/null; then
        if alive_fresh && hook_hash_matches; then
            already_resident
        fi
        if kill_pause_active; then
            retry_pause "stale hook pid=$PID — kill cooldown" "stale cooldown"
        fi
        if ! mark_kill; then
            evo_log "kill marker not written — host paused"
            echo "APPLY_FAIL $TAG kill marker"
            exit 1
        fi
        rm -f "$STALE_COUNT" 2>/dev/null
        evo_log "stale hook pid=$PID — restarting host (count=$_sc)"
        kill "$PID" 2>/dev/null
        sleep 2
        if ! evo_wait_pid com.seres.media.listen; then
            evo_log "no host after restart"
            echo "APPLY_FAIL $TAG no host after restart"
            exit 2
        fi
        if grep -qs 'evo-coverhook64.so' "/proc/$PID/maps" 2>/dev/null; then
            evo_log "hook still resident after restart pid=$PID"
            echo "APPLY_FAIL $TAG hook still resident"
            exit 1
        fi
    else
        rm -f "$STALE_COUNT" 2>/dev/null
    fi
    fi
fi

ensure_inject_lock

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

if grep -qs 'evo-coverhook64.so' "/proc/$PID/maps" 2>/dev/null; then
    if [ -n "$HOOK_SHA" ]; then evo_put_live "$HOOK_SHA" "$HASH_FILE"; fi
    set_mode_flags
    evo_put "$MODE" "$STATUS" "$TMP_STATUS"
    evo_hb_label "$ALIVE"
    evo_log "ok pid=$PID rc=$RC mode=$MODE"
    echo "APPLY_OK $TAG $MODE pid=$PID"
    exit 0
fi
evo_log "fail pid=$PID rc=$RC"
echo "APPLY_FAIL $TAG inject rc=$RC"
exit 1
