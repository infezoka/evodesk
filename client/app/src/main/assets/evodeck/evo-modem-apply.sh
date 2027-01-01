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
PRIV_DIR=$HOLDS/evomod
mkdir -p "$PRIV_DIR" 2>/dev/null; chmod 700 "$PRIV_DIR" 2>/dev/null || true
CONF=/data/local/tmp/evodeck/priv/modem.conf
OLD_CONF=$RUN/modem.conf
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
mkdir -p /data/local/tmp/evodeck/priv 2>/dev/null; chmod 700 /data/local/tmp/evodeck/priv 2>/dev/null || true
if [ ! -r "$CONF" ] && [ -r "$OLD_CONF" ]; then
    _ctmp="${CONF}.migrate.$$"
    if cp "$OLD_CONF" "$_ctmp" 2>/dev/null && chmod 600 "$_ctmp" 2>/dev/null; then
        mv -f "$_ctmp" "$CONF" 2>/dev/null && rm -f "$OLD_CONF" 2>/dev/null || true
    fi
    rm -f "$_ctmp" 2>/dev/null || true
fi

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

daemon_pids() {
    # Дочерние subshell’ы наследуют ту же командную строку, что и демон;
    # оставляем только корневые процессы, иначе они выглядят как дубликаты.
    ps -A -o PID,PPID,ARGS 2>/dev/null | awk '
        $1 ~ /^[0-9]+$/ && $3 ~ /(^|\/)sh$/ && $4 ~ /(^|\/)evo-modem\.sh$/ && $5 == "daemon" {
            n++; pid[n] = $1; ppid[$1] = $2; cand[$1] = 1
        }
        END {
            for (i = 1; i <= n; i++) if (!(ppid[pid[i]] in cand)) print pid[i]
        }'
}
daemon_pid() {
    _pids=$(daemon_pids)
    for _p in $_pids; do
        printf '%s\n' "$_p" > /dev/evodeck/modem.pid 2>/dev/null || true
        printf '%s' "$_p"
        return 0
    done
    return 1
}

# На устройстве могли остаться демоны прежних версий без pid-файла или
# несколько экземпляров после сбоев: останавливаем все, иначе они пишут
# разное состояние и UI мигает «модем не найден» / «подключено».
daemon_stop_all() {
    _pids=$(daemon_pids)
    if [ -n "$_pids" ]; then
        for _p in $_pids; do kill -TERM -- "-$_p" 2>/dev/null || kill "$_p" 2>/dev/null || true; done
        _tries=0
        while [ "$_tries" -lt 50 ]; do
            _alive=
            for _p in $_pids; do [ -d "/proc/$_p" ] && _alive="$_alive $_p"; done
            [ -z "$_alive" ] && break
            sleep 0.2 2>/dev/null || sleep 1
            _tries=$((_tries + 1))
        done
        for _p in $_pids; do
            [ -d "/proc/$_p" ] && { kill -9 -- "-$_p" 2>/dev/null || kill -9 "$_p" 2>/dev/null || true; }
        done
    fi
    rm -f /dev/evodeck/modem.pid 2>/dev/null || true
    rm -rf /dev/evodeck/modem.daemon.lock 2>/dev/null || true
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
        printf '%s\n' 'at_port='
        printf '%s\n' 'cdc='
        printf '%s\n' 'qmi_net='
        printf '%s\n' 'modem_key='
        printf '%s\n' 'modem_model='
        printf '%s\n' 'vid='
        printf '%s\n' 'pid='
        printf '%s\n' 'error='
        printf 'updated=%s\n' "$(date +%s 2>/dev/null || echo 0)"
    } > "$_t" 2>/dev/null && chmod 644 "$_t" 2>/dev/null && mv -f "$_t" "$STATE" 2>/dev/null
    rm -f "$_t" 2>/dev/null
}

if [ "$CMD" != "off" ] && { [ "$ORIG" = "on" ] || [ "$ORIG" = "restart" ]; }; then
    # Явное действие пользователя (не автоматический apply хранителя) сбрасывает
    # защитный протокол аварийных загрузок модулей.
    rm -f /data/local/tmp/evodeck/priv/modem.guard "$RUN/modem.guard" 2>/dev/null || true
fi

if [ "$CMD" = "off" ]; then
    daemon_stop_all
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
    daemon_stop_all
    if [ -f "$DAEMON" ]; then
        EVOMOD_STOP_QUIET=1 sh "$DAEMON" stop >/dev/null 2>&1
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

PIDS=$(daemon_pids)
COUNT=0
P=
for _p in $PIDS; do
    COUNT=$((COUNT + 1))
    [ -z "$P" ] && P=$_p
done
if [ "$COUNT" -gt 1 ]; then
    evo_log "duplicate daemons:$PIDS; restart"
    daemon_stop_all
    P=
elif [ "$COUNT" -eq 1 ]; then
    printf '%s\n' "$P" > /dev/evodeck/modem.pid 2>/dev/null || true
fi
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
    write_disabled_state
    evo_put off "$STATUS" "$TMP_STATUS"
    evo_log "daemon start failed"
    echo "APPLY_FAIL $TAG daemon"
    exit 1
fi
evo_put on "$STATUS" "$TMP_STATUS"
evo_log "on pid=$P cmd=$CMD"
echo "APPLY_OK $TAG on pid=$P"
exit 0
