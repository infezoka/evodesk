#!/system/bin/sh
# evo-modem-apply.sh on|off|apply|restart - управление обвязкой USB-модема.
set -u

DIR=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
[ -r "$DIR/evo-common.sh" ] || { echo "APPLY_FAIL no evo-common.sh"; exit 1; }
. "$DIR/evo-common.sh"

TAG=evo-modem
LOG=$LOGS/modem-apply.log
STATUS=$DIR/status-modem
TMP_STATUS=$RUN/modem-status
CONF=$RUN/modem.conf
DAEMON=$DIR/evo-modem.sh
STATE=/data/local/tmp/evodeck/modem.state

CMD=${1:-apply}
ORIG=$CMD
case "$CMD" in
    on|off|apply|restart) ;;
    *) echo "APPLY_FAIL usage: $0 on|off|apply|restart"; exit 2 ;;
esac
evo_killed
evo_log_init

conf_enabled() {
    _e=0
    if [ -f "$CONF" ]; then
        while IFS='=' read -r k v; do
            [ "$k" = "enabled" ] && _e=$v
        done < "$CONF"
    fi
    printf '%s' "$_e"
}

if [ "$CMD" = "apply" ]; then
    if [ "$(conf_enabled)" = "1" ]; then CMD=on; else CMD=off; fi
fi
if [ "$CMD" = "restart" ] && [ "$(conf_enabled)" != "1" ]; then
    CMD=off
fi

daemon_pid() {
    [ -r /dev/evodeck/modem.pid ] || return 1
    p=$(cat /dev/evodeck/modem.pid 2>/dev/null)
    case "$p" in ''|*[!0-9]*) return 1 ;; esac
    [ -r "/proc/$p/cmdline" ] || return 1
    c=$(tr '\000' ' ' < "/proc/$p/cmdline" 2>/dev/null)
    case "$c" in
        *evo-modem.sh\ daemon*) printf '%s' "$p"; return 0 ;;
    esac
    return 1
}

# Демон прошлой версии мог не писать pid-файл: один раз ищем по /proc и
# запоминаем pid, чтобы off/restart гарантированно остановил старый процесс.
daemon_pid_scan() {
    p=$(daemon_pid 2>/dev/null) && { printf '%s' "$p"; return 0; }
    for proc in /proc/[0-9]*; do
        [ -r "$proc/cmdline" ] || continue
        c=$(tr '\000' ' ' < "$proc/cmdline" 2>/dev/null)
        case "$c" in
            *evo-modem.sh\ daemon*)
                p=${proc##*/}
                printf '%s\n' "$p" > /dev/evodeck/modem.pid 2>/dev/null || true
                printf '%s' "$p"
                return 0 ;;
        esac
    done
    return 1
}

write_disabled_state() {
    mkdir -p /data/local/tmp/evodeck 2>/dev/null
    _t=$(mktemp /data/local/tmp/evodeck/.modem.state.XXXXXX 2>/dev/null || true)
    [ -n "$_t" ] || _t=/data/local/tmp/evodeck/.modem.state.$$
    {
        printf '%s\n' 'enabled=0'
        printf '%s\n' 'present=0'
        printf '%s\n' 'stage=disabled'
        printf '%s\n' 'iface='
        printf '%s\n' 'ip='
        printf '%s\n' 'gw='
        printf '%s\n' 'dns='
        printf '%s\n' 'operator='
        printf '%s\n' 'nettype='
        printf '%s\n' 'bars=0'
        printf '%s\n' 'registered=0'
        printf '%s\n' 'sim=1'
        printf '%s\n' 'mode='
        printf '%s\n' 'error='
        printf 'updated=%s\n' "$(date +%s 2>/dev/null || echo 0)"
    } > "$_t" 2>/dev/null && chmod 644 "$_t" 2>/dev/null && mv -f "$_t" "$STATE" 2>/dev/null
    rm -f "$_t" 2>/dev/null
}

if [ "$CMD" != "off" ] && { [ "$ORIG" = "on" ] || [ "$ORIG" = "restart" ]; }; then
    # Явное действие пользователя (не автоматический apply хранителя) сбрасывает
    # защитный протокол аварийных загрузок модулей.
    rm -f "$RUN/modem.guard" 2>/dev/null
fi

wait_daemon_gone() {
    tries=0
    while [ "$tries" -lt 50 ]; do
        P=$(daemon_pid 2>/dev/null)
        [ -z "${P:-}" ] && return 0
        sleep 0.2 2>/dev/null || sleep 1
        tries=$((tries + 1))
    done
    P=$(daemon_pid 2>/dev/null)
    [ -n "${P:-}" ] && kill -9 "$P" 2>/dev/null
    sleep 0.3 2>/dev/null || sleep 1
    return 0
}

if [ "$CMD" = "off" ]; then
    P=$(daemon_pid_scan 2>/dev/null)
    if [ -n "${P:-}" ]; then
        kill "$P" 2>/dev/null
        wait_daemon_gone
    fi
    if [ -f "$DAEMON" ]; then
        sh "$DAEMON" stop >/dev/null 2>&1
    fi
    write_disabled_state
    evo_put off "$STATUS" "$TMP_STATUS"
    evo_log "off"
    echo "APPLY_OK $TAG off"
    exit 0
fi

if [ "$CMD" = "restart" ]; then
    P=$(daemon_pid_scan 2>/dev/null)
    if [ -n "${P:-}" ]; then
        kill "$P" 2>/dev/null
        wait_daemon_gone
    fi
    if [ -f "$DAEMON" ]; then
        sh "$DAEMON" stop >/dev/null 2>&1
    fi
fi

mkdir -p /data/local/tmp/evodeck 2>/dev/null
if [ -L "$STATE" ]; then rm -f "$STATE" 2>/dev/null; fi
if [ ! -f "$STATE" ]; then
    : > "$STATE" 2>/dev/null
    chmod 644 "$STATE" 2>/dev/null
fi

# Хук SystemUI для индикатора: тот же evo-bardimhook*.so, умеет рисовать значок модема.
# Инъекция может занимать несколько секунд — запускаем в фоне, чтобы не задерживать
# возврат apply-скрипта и не рвать ADB-сессию UI по таймауту.
if [ -f "$DIR/evo-bardim-apply.sh" ]; then
    ( setsid sh "$DIR/evo-bardim-apply.sh" on </dev/null >/dev/null 2>&1 & ) >/dev/null 2>&1 || evo_log "bardim hook not ready"
fi

P=$(daemon_pid 2>/dev/null)
if [ -z "${P:-}" ]; then
    if [ -f "$DAEMON" ]; then
        if evo_log_enabled; then
            setsid sh "$DAEMON" daemon </dev/null >>"$LOGS/modem.log" 2>&1 &
        else
            setsid sh "$DAEMON" daemon </dev/null >/dev/null 2>&1 &
        fi
        try=0
        while [ "$try" -lt 25 ]; do
            P=$(daemon_pid 2>/dev/null)
            [ -n "${P:-}" ] && break
            sleep 0.2 2>/dev/null || sleep 1
            try=$((try + 1))
        done
        if [ -n "${P:-}" ]; then
            sleep 0.2 2>/dev/null || sleep 1
            P=$(daemon_pid 2>/dev/null)
        fi
    fi
fi
if [ -z "${P:-}" ]; then
    evo_put off "$STATUS" "$TMP_STATUS"
    evo_log "daemon start failed"
    echo "APPLY_FAIL $TAG daemon"
    exit 1
fi
evo_put on "$STATUS" "$TMP_STATUS"
evo_log "on pid=$P cmd=$CMD"
echo "APPLY_OK $TAG on pid=$P"
exit 0
