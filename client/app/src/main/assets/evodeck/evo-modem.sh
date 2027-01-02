#!/system/bin/sh
# evo-modem.sh — сервис USB-модема EvoDeck (оригинальная реализация).
# CLI: daemon | stop | down | up | restart | status | profile | sms-list | sms-send | ussd
set -u

APP_DIR=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
[ -r "$APP_DIR/evo-common.sh" ] || { echo "APPLY_FAIL no evo-common.sh"; exit 1; }
. "$APP_DIR/evo-common.sh"

TAG=evo-modem
LOG_PATH=$LOGS/modem.log
AT_TRACE_PATH=$LOGS/modem-at.log
USB_DIAG_PATH=$LOGS/modem-usb.log
MS_DIAG_PATH=$LOGS/modem-modeswitch.log
PPP_FAIL_PATH=$LOGS/modem-ppp-fail.log
STATE_PATH=/data/local/tmp/evodeck/modem.state
PRIV_DIR=$HOLDS/evomod
mkdir -p "$PRIV_DIR" 2>/dev/null; chmod 700 "$PRIV_DIR" 2>/dev/null || true
LOCK_PATH=$PRIV_DIR/modem-at.lock
PORT_CACHE=$PRIV_DIR/modem.atport
PPP_TRACE=$PRIV_DIR/modem-ppp.log
DNS_RECORD=$PRIV_DIR/modem.dns
GUARD_PATH=/data/local/tmp/evodeck/priv/modem.guard
PPP_OPTS=$PRIV_DIR/modem.ppp.options
MODESWITCH_DIR=$PRIV_DIR/modeswitch.d
CONF_PATH=/data/local/tmp/evodeck/priv/modem.conf
PROFILE_DIR=/data/local/tmp/evodeck/priv/modem-profiles
WAKE_FILE=$RUN/modem.wake
WAKE_HANDLER=$PRIV_DIR/modem-wake.sh
EVENT_PID=
OLD_CONF_PATH=$RUN/modem.conf

PROBE_ADDR=${EVOMOD_PROBE_ADDR:-1.1.1.1}
PROBE_URLS=${EVOMOD_PROBE_URLS:-https://ya.ru https://max.ru http://1.1.1.1}
PING_IPS=${EVOMOD_PING_IPS:-1.1.1.1 8.8.8.8 223.5.5.5}
PROBE_TIMEOUT=${EVOMOD_PROBE_TIMEOUT:-2}
PROBE_BUDGET=${EVOMOD_PROBE_BUDGET:-4}
PING_TIMEOUT=${EVOMOD_PING_TIMEOUT:-2}
CHECK_FAST=${EVOMOD_CHECK_FAST:-3}
CHECK_SLOW=${EVOMOD_CHECK_SLOW:-15}
FAST_WINDOW=${EVOMOD_FAST_WINDOW:-60}
ROUTE_TABLE=${EVOMOD_TABLE:-417}
METRIC_MODEM_MAIN=35
METRIC_MODEM_FALLBACK=55
METRIC_LINK_OK=25
METRIC_LINK_BAD=90
PREF_FROM=4210
PREF_OIF=4211
DNS_CHAIN=EVOMODEM_DNS

CFG_ENABLED=0
CFG_APN_MODE=auto
CFG_APN=internet
CFG_USER=
CFG_PASS=
CFG_DIAL=*99#
CFG_KIND=auto

ST_ENABLED=0
ST_PRESENT=0
ST_STAGE=idle
ST_IFACE=
ST_ADDR=
ST_GW=
ST_DNS=
ST_OPER=
ST_TYPE=
ST_BARS=0
ST_REG=0
ST_SIM=1
ST_MODE=
ST_BAD=
ST_ATPORT=
ZTE_WEB_ERR=

USB_NODE=
USB_VENDOR=
USB_PRODUCT=
USB_SERIAL=
USB_MODEL=
MODEM_KEY=
MODEM_MODEL=
LAST_MODEM_KEY=
USB_MASS=0
USB_IGNORED=0
USB_KNOWN=0
NET_NAME=
WDM_NODE=
TTY_NAME=
ACTIVE_MODE=
ACTIVE_IF=
ACTIVE_IP=
ACTIVE_GW=
ACTIVE_DNS=
ACTIVE_USB_NODE=
QMI_NET=
MOD_FAILS=0
DIAL_RESET_DONE=0

PROFILE_VID=
PROFILE_PID=
PROFILE_FAMILY=
PROFILE_MATCH=
PROFILE_AT_IF=
PROFILE_PPP_IF=
PROFILE_IGNORE_IF=
PROFILE_QUIRKS=
PROFILE_SOURCE=

note() {
    evo_log_enabled || return 0
    [ -d "$LOGS" ] || return 0
    if [ -f "$LOG_PATH" ] && [ "$(wc -c < "$LOG_PATH" 2>/dev/null || echo 0)" -gt 65536 ]; then
        # copytruncate: stdout/stderr демона держат fd на этом же inode.
        _nt_locked=0
        if command -v flock >/dev/null 2>&1 && { exec 6>>"$LOG_PATH.lock"; } 2>/dev/null; then
            if flock -n 6 6>&6; then _nt_locked=1; else { exec 6>&-; } 2>/dev/null || true; fi
        fi
        # Без flock ротацию не делаем: лучше пусть растёт, чем потерять строку при гонке.
        # Размер перепроверяем под локом: второй писатель мог уже ротировать файл.
        if [ "$_nt_locked" = "1" ]; then
            if [ -f "$LOG_PATH" ] && [ "$(wc -c < "$LOG_PATH" 2>/dev/null || echo 0)" -gt 65536 ]; then
                if tail -c 65536 "$LOG_PATH" > "$LOG_PATH.1.tmp.$$" 2>/dev/null &&
                    mv -f "$LOG_PATH.1.tmp.$$" "$LOG_PATH.1" 2>/dev/null; then
                    : > "$LOG_PATH" 2>/dev/null || true
                    chmod 600 "$LOG_PATH.1" 2>/dev/null || true
                else
                    rm -f "$LOG_PATH.1.tmp.$$" 2>/dev/null || true
                fi
            fi
            { exec 6>&-; } 2>/dev/null || true
        fi
    fi
    printf '%s %s\n' "$(date '+%Y-%m-%d %H:%M:%S' 2>/dev/null || echo 0)" "$*" >> "$LOG_PATH" 2>/dev/null || true
    chmod 600 "$LOG_PATH" 2>/dev/null || true
}


# --- диагностика для удалённого разбора (не влияет на логику модема) ---------------------

diag_append() {
    evo_log_enabled || return 1
    _dg_file=$1
    shift
    [ -n "${_dg_file:-}" ] || return 1
    [ -d "$LOGS" ] || mkdir -p "$LOGS" 2>/dev/null || true
    _dg_locked=0
    if command -v flock >/dev/null 2>&1; then
        { exec 6>>"$_dg_file.lock"; } 2>/dev/null || return 1
        if flock -n 6 6>&6; then
            _dg_locked=1
        else
            { exec 6>&-; } 2>/dev/null || true
            return 1
        fi
    else
        _dg_dir="${_dg_file}.lock.d"
        _dg_try=0
        while ! mkdir "$_dg_dir" 2>/dev/null; do
            _dg_owner=$(cat "$_dg_dir/pid" 2>/dev/null || true)
            if [ -n "$_dg_owner" ] && ! kill -0 "$_dg_owner" 2>/dev/null; then
                rm -rf "$_dg_dir" 2>/dev/null || true
                continue
            fi
            _dg_mtime=$(stat -c %Y "$_dg_dir" 2>/dev/null || echo 0)
            _dg_now=$(date +%s 2>/dev/null || echo 0)
            case "$_dg_mtime" in ''|*[!0-9]*) _dg_mtime=0 ;; esac
            case "$_dg_now" in ''|*[!0-9]*) _dg_now=0 ;; esac
            if [ "$_dg_mtime" -gt 0 ] && [ "$_dg_now" -gt 0 ] && [ "$((_dg_now - _dg_mtime))" -ge 10 ]; then
                rm -rf "$_dg_dir" 2>/dev/null || true
                continue
            fi
            _dg_try=$((_dg_try + 1))
            [ "$_dg_try" -ge 5 ] && return 1
            sleep 0.05 2>/dev/null || sleep 1
        done
        printf '%s\n' "$$" > "$_dg_dir/pid" 2>/dev/null || true
        _dg_locked=2
    fi
    {
        printf '%s %s\n' "$(date '+%Y-%m-%d %H:%M:%S' 2>/dev/null || echo 0)" "$*"
    } >> "$_dg_file" 2>/dev/null || {
        [ "$_dg_locked" = "1" ] && { exec 6>&-; } 2>/dev/null || true
        [ "$_dg_locked" = "2" ] && rm -rf "${_dg_file}.lock.d" 2>/dev/null || true
        return 1
    }
    chmod 600 "$_dg_file" 2>/dev/null || true
    _dg_size=$(wc -c < "$_dg_file" 2>/dev/null || echo 0)
    if [ "${_dg_size:-0}" -gt 262144 ]; then
        tail -c 131072 "$_dg_file" 2>/dev/null | sed '1d' > "$_dg_file.tmp.$$" 2>/dev/null &&
            mv -f "$_dg_file.tmp.$$" "$_dg_file" 2>/dev/null ||
            rm -f "$_dg_file.tmp.$$" 2>/dev/null
        chmod 600 "$_dg_file" 2>/dev/null || true
    fi
    [ "$_dg_locked" = "1" ] && { exec 6>&-; } 2>/dev/null || true
    [ "$_dg_locked" = "2" ] && rm -rf "${_dg_file}.lock.d" 2>/dev/null || true
    return 0
}

diag_clean() {
    tr -d '\r' | awk '
        {
            line = $0
            low = tolower(line)
            if (match(low, /(^|[^a-z0-9_])(user|username|pass|password|passwd|ppp_user|ppp_username|ppp_pass|ppp_passwd|login|secret)([ \t]*[=:][ \t]*|[ \t]+)/)) {
                print substr(line, 1, RSTART + RLENGTH - 1) "***"
            } else {
                print line
            }
        }' 2>/dev/null || true
}

diag_at_resp_filter() {
    tr -d '\r' | awk '
        /^(OK|ERROR)([ \t]|$)/ || /^\+(CPIN|CREG|CGREG|CEREG|CSQ|COPS|CGNAPN|CGDCONT|CGCONTRDP):/ {
            print substr($0, 1, 240)
        }' | awk 'NR <= 40'
}

diag_ident_filter() {
    tr -d '\r' | awk '
        { line = $0; up = toupper(line) }
        skip {
            if (up ~ /^(OK|ERROR)([ \t]|$)|^(MANUFACTURER|MODEL|REVISION|HARDWARE|SOFTWARE)[ \t]*:/) {
                skip = 0
            } else {
                next
            }
        }
        up ~ /^(\+CMT:|\+CMTI:|\+CLIP:|\+CUSD:|\+CIEV:|RING|CRING|RDY|NO CARRIER|CONNECT)/ {
            if (up ~ /^\+CMT:/) skip = 1
            next
        }
        up ~ /(IMEI|IMEISV|IMSI|ICCID|MSISDN|MEID|SERIAL|MAC)/ { next }
        {
            gsub(/([0-9A-Fa-f][0-9A-Fa-f]:){5}[0-9A-Fa-f][0-9A-Fa-f]/, "***", line)
            gsub(/[0-9][0-9][0-9][0-9][0-9][0-9][0-9][0-9][0-9][0-9][0-9][0-9][0-9][0-9]+/, "***", line)
            print substr(line, 1, 240)
        }' 2>/dev/null | diag_clean
}

diag_dmesg_usb_filter() {
    tr -d '\r' | awk '
        {
            line = $0; up = toupper(line)
            if (up ~ /(SERIALNUMBER|ISERIAL|SERIAL NUMBER|SERIAL=|SERIAL:|IMEI|IMSI|ICCID)/) next
            gsub(/([0-9A-Fa-f][0-9A-Fa-f]:){5}[0-9A-Fa-f][0-9A-Fa-f]/, "***", line)
            print line
        }' 2>/dev/null | diag_clean
}

em_diag_at_safe() {
    case "${1:-}" in
        AT|'AT+CPIN?'|'AT+CREG?'|'AT+CGREG?'|'AT+CEREG?'|'AT+CSQ'|'AT+COPS?'|'AT+CGNAPN'|'AT+CGDCONT?'|'AT+CGCONTRDP=1'|'AT+CFUN=1,1'|'AT+CFUN=1')
            return 0 ;;
    esac
    return 1
}

em_diag_find_node() {
    _fn_vid=$(printf '%s' "${1:-}" | tr 'A-F' 'a-f')
    _fn_pid=$(printf '%s' "${2:-}" | tr 'A-F' 'a-f')
    [ -n "$_fn_vid" ] && [ -n "$_fn_pid" ] || return 1
    for _fn_d in /sys/bus/usb/devices/*; do
        [ -r "$_fn_d/idVendor" ] || continue
        _fn_v=$(tr -d '\r\n' < "$_fn_d/idVendor" 2>/dev/null | tr 'A-F' 'a-f')
        _fn_p=$(tr -d '\r\n' < "$_fn_d/idProduct" 2>/dev/null | tr 'A-F' 'a-f')
        if [ "$_fn_v" = "$_fn_vid" ] && [ "$_fn_p" = "$_fn_pid" ]; then
            printf '%s' "$_fn_d"
            return 0
        fi
    done
    return 1
}

em_diag_at_ident() {
    _id_state_at=
    _id_vid=
    _id_pid=
    if [ -r "$STATE_PATH" ]; then
        _id_state_at=$(sed -n 's/^at_port=//p' "$STATE_PATH" 2>/dev/null | head -1 | tr -d '\r')
        _id_vid=$(sed -n 's/^vid=//p' "$STATE_PATH" 2>/dev/null | head -1 | tr -d '\r')
        _id_pid=$(sed -n 's/^pid=//p' "$STATE_PATH" 2>/dev/null | head -1 | tr -d '\r')
    fi
    # Без привязки к текущему USB-устройству не трогаем чужие tty.
    _id_node=$(em_diag_find_node "$_id_vid" "$_id_pid" 2>/dev/null || true)
    [ -n "$_id_node" ] || return 0
    USB_NODE=$_id_node
    _id_pif=
    if [ -n "$_id_vid" ] && [ -n "$_id_pid" ]; then
        em_profile_lookup "$_id_vid" "$_id_pid" || true
        _id_pif=$PROFILE_AT_IF
    fi
    _id_ports="$_id_state_at"
    if [ -n "$_id_pif" ]; then
        _id_p=$(em_tty_by_if "$_id_pif" 2>/dev/null || true)
        [ -n "$_id_p" ] && _id_ports="$_id_ports $_id_p"
    fi
    _id_ports="$_id_ports /dev/ttyUSB0 /dev/ttyUSB1 /dev/ttyUSB2 /dev/ttyUSB3 /dev/ttyUSB4 /dev/ttyUSB5 /dev/ttyACM0 /dev/ttyACM1"
    _id_locked=0
    _id_dir_locked=0
    if command -v flock >/dev/null 2>&1; then
        { exec 8>>"$LOCK_PATH"; } 2>/dev/null || return 0
        if ! flock -n 8 8>&8; then
            { exec 8>&-; } 2>/dev/null || true
            return 0
        fi
        _id_locked=1
    else
        _id_ldir="${LOCK_PATH}.d"
        if ! mkdir "$_id_ldir" 2>/dev/null; then
            _id_owner=$(cat "$_id_ldir/pid" 2>/dev/null || true)
            if [ -n "$_id_owner" ] && ! kill -0 "$_id_owner" 2>/dev/null; then
                _id_stale="${_id_ldir}.stale.$$"
                if mv "$_id_ldir" "$_id_stale" 2>/dev/null; then rm -rf "$_id_stale" 2>/dev/null || true; fi
            elif [ -z "$_id_owner" ]; then
                _id_mtime=$(stat -c %Y "$_id_ldir" 2>/dev/null || echo 0)
                _id_now=$(date +%s 2>/dev/null || echo 0)
                case "$_id_mtime" in ''|*[!0-9]*) _id_mtime=0 ;; esac
                case "$_id_now" in ''|*[!0-9]*) _id_now=0 ;; esac
                if [ "$_id_mtime" -gt 0 ] && [ "$_id_now" -gt 0 ] && [ "$((_id_now - _id_mtime))" -ge 10 ]; then
                    _id_stale="${_id_ldir}.stale.$$"
                    if mv "$_id_ldir" "$_id_stale" 2>/dev/null; then rm -rf "$_id_stale" 2>/dev/null || true; fi
                fi
            fi
            if ! mkdir "$_id_ldir" 2>/dev/null; then
                return 0
            fi
        fi
        printf '%s\n' "$$" > "$_id_ldir/pid" 2>/dev/null || true
        _id_dir_locked=1
    fi
    _id_port=
    _id_seen=" "
    _id_try=0
    _id_out=
    for _id_cand in $_id_ports; do
        case "$_id_seen" in *" $_id_cand "*) continue ;; esac
        _id_seen="$_id_seen$_id_cand "
        case "$_id_cand" in /dev/ttyUSB[0-9]*|/dev/ttyACM[0-9]*) ;; *) continue ;; esac
        [ -c "$_id_cand" ] || continue
        em_port_busy "$_id_cand" && continue
        em_dev_belongs_usb "$_id_cand" || continue
        _id_cif=$(em_tty_ifnum "$_id_cand" 2>/dev/null || true)
        em_profile_if_ignored "$_id_cif" && continue
        _id_try=$((_id_try + 1))
        [ "$_id_try" -gt 2 ] && break
        _id_out=$(em_at_run "$_id_cand" 1 'ATI' 'AT+CGMI' 'AT+CGMM' 'AT+CGMR' 2>/dev/null || true)
        case "$_id_out" in
            *OK*|*Manufacturer*|*Model*|*Revision*|*Quectel*|*HUAWEI*|*ZTE*) _id_port=$_id_cand; break ;;
        esac
    done
    if [ "$_id_locked" = "1" ]; then { exec 8>&-; } 2>/dev/null || true; fi
    if [ "$_id_dir_locked" = "1" ]; then
        rm -f "${LOCK_PATH}.d/pid" 2>/dev/null || true
        rmdir "${LOCK_PATH}.d" 2>/dev/null || true
    fi
    [ -n "$_id_port" ] || return 0
    printf 'port=%s\n' "$_id_port"
    printf '%s' "$_id_out" | diag_ident_filter | diag_clean
}

em_diag_usb_snapshot() {
    printf '=== USB snapshot %s ===\n' "$(date '+%Y-%m-%d %H:%M:%S' 2>/dev/null || echo 0)"
    for _dv_d in /sys/bus/usb/devices/*; do
        [ -r "$_dv_d/idVendor" ] || continue
        _dv_vid=$(cat "$_dv_d/idVendor" 2>/dev/null | tr -d '\r\n')
        _dv_pid=$(cat "$_dv_d/idProduct" 2>/dev/null | tr -d '\r\n')
        _dv_serial=$(cat "$_dv_d/serial" 2>/dev/null | tr -d '\r\n')
        _dv_has=0
        _dv_len=0
        if [ -n "$_dv_serial" ]; then _dv_has=1; _dv_len=${#_dv_serial}; fi
        _dv_prod=$(cat "$_dv_d/product" 2>/dev/null | tr -d '\r\n')
        _dv_man=$(cat "$_dv_d/manufacturer" 2>/dev/null | tr -d '\r\n')
        printf 'device=%s vid=%s pid=%s bcd=%s class=%s product=[%s] manufacturer=[%s] serial_present=%s serial_len=%s\n' \
            "${_dv_d##*/}" "$_dv_vid" "$_dv_pid" \
            "$(cat "$_dv_d/bcdDevice" 2>/dev/null | tr -d '\r\n')" \
            "$(cat "$_dv_d/bDeviceClass" 2>/dev/null | tr -d '\r\n')" \
            "$_dv_prod" "$_dv_man" "$_dv_has" "$_dv_len"
        for _dv_i in "$_dv_d":*; do
            [ -r "$_dv_i/bInterfaceNumber" ] || continue
            _dv_drv=-
            if [ -e "$_dv_i/driver" ]; then
                _dv_drv=$(readlink "$_dv_i/driver" 2>/dev/null | sed 's#.*/##')
            fi
            printf '  iface=%s class=%s sub=%s proto=%s driver=%s\n' \
                "$(cat "$_dv_i/bInterfaceNumber" 2>/dev/null | tr -d '\r\n')" \
                "$(cat "$_dv_i/bInterfaceClass" 2>/dev/null | tr -d '\r\n')" \
                "$(cat "$_dv_i/bInterfaceSubClass" 2>/dev/null | tr -d '\r\n')" \
                "$(cat "$_dv_i/bInterfaceProtocol" 2>/dev/null | tr -d '\r\n')" "$_dv_drv"
        done
    done
    printf '%s\n' '--- tty map ---'
    for _dv_t in /sys/class/tty/ttyUSB* /sys/class/tty/ttyACM* /sys/class/tty/cdc-wdm* /sys/class/tty/ttyHS*; do
        [ -e "$_dv_t" ] || continue
        _dv_n=${_dv_t##*/}
        _dv_real=$(readlink -f "/sys/class/tty/$_dv_n/device" 2>/dev/null)
        _dv_if=$(cat "/sys/class/tty/$_dv_n/device/bInterfaceNumber" 2>/dev/null || cat "/sys/class/tty/$_dv_n/device/../bInterfaceNumber" 2>/dev/null)
        printf 'tty=%s if=%s dev=%s\n' "$_dv_n" "$(printf '%s' "$_dv_if" | tr -d '\r\n')" "$_dv_real"
    done
    for _dv_w in /sys/class/usbmisc/cdc-wdm*; do
        [ -e "$_dv_w" ] || continue
        _dv_n=${_dv_w##*/}
        _dv_real=$(readlink -f "$_dv_w/device" 2>/dev/null)
        _dv_if=$(cat "$_dv_w/device/bInterfaceNumber" 2>/dev/null || cat "$_dv_w/device/../bInterfaceNumber" 2>/dev/null)
        printf 'tty=%s if=%s dev=%s\n' "$_dv_n" "$(printf '%s' "$_dv_if" | tr -d '\r\n')" "$_dv_real"
    done
}

cfg_load() {
    CFG_ENABLED=0
    CFG_APN_MODE=auto
    CFG_APN=${EVOMOD_DEFAULT_APN:-internet}
    CFG_USER=
    CFG_PASS=
    CFG_DIAL='*99#'
    CFG_KIND=auto
    mkdir -p /data/local/tmp/evodeck/priv 2>/dev/null; chmod 700 /data/local/tmp/evodeck/priv 2>/dev/null || true
    [ -r "$CONF_PATH" ] || return 0
    while IFS='=' read -r key val || [ -n "${key:-}" ]; do
        key=$(printf '%s' "${key:-}" | tr -d '\r')
        val=$(printf '%s' "${val:-}" | tr -d '\r')
        case "$key" in
            enabled) CFG_ENABLED=$val ;;
        esac
    done < "$CONF_PATH"
    CFG_ENABLED=$(printf '%s' "$CFG_ENABLED" | tr -cd '01')
    [ -n "$CFG_ENABLED" ] || CFG_ENABLED=0
}

_cfg_sanitize() {
    [ "$CFG_APN_MODE" = "manual" ] || CFG_APN_MODE=auto
    [ "$CFG_APN_MODE" = "manual" ] || CFG_APN=${EVOMOD_DEFAULT_APN:-internet}
    [ -n "$CFG_APN" ] || CFG_APN=${EVOMOD_DEFAULT_APN:-internet}
    [ -n "$CFG_DIAL" ] || CFG_DIAL='*99#'
    CFG_APN=$(printf '%s' "$CFG_APN" | tr -d '"\r\n;')
    CFG_DIAL=$(printf '%s' "$CFG_DIAL" | tr -d '"\r\n;')
    CFG_USER=$(printf '%s' "$CFG_USER" | tr -d '\r\n')
    CFG_PASS=$(printf '%s' "$CFG_PASS" | tr -d '\r\n')
    case "$CFG_KIND" in ncm|rndis) CFG_KIND=net ;; esac
}

# Профиль текущего модема: нет файла — «Автоматически», пустые логин/пароль.
em_cfg_profile() {
    [ -d "$PROFILE_DIR" ] || { mkdir -p "$PROFILE_DIR" 2>/dev/null && chmod 700 "$PROFILE_DIR" 2>/dev/null || true; }
    CFG_APN_MODE=auto
    CFG_APN=${EVOMOD_DEFAULT_APN:-internet}
    CFG_USER=
    CFG_PASS=
    CFG_DIAL='*99#'
    CFG_KIND=auto
    [ -n "${MODEM_KEY:-}" ] || { _cfg_sanitize; return 0; }
    _pfile="$PROFILE_DIR/$MODEM_KEY.conf"
    [ -r "$_pfile" ] || { _cfg_sanitize; return 0; }
    while IFS='=' read -r pkey pval || [ -n "${pkey:-}" ]; do
        pkey=$(printf '%s' "${pkey:-}" | tr -d '\r')
        pval=$(printf '%s' "${pval:-}" | tr -d '\r')
        case "$pkey" in
            apn_mode) CFG_APN_MODE=$pval ;;
            apn) [ -n "$pval" ] && CFG_APN=$pval ;;
            user) CFG_USER=$pval ;;
            pass) CFG_PASS=$pval ;;
            dial) [ -n "$pval" ] && CFG_DIAL=$pval ;;
            type) [ -n "$pval" ] && CFG_KIND=$pval ;;
        esac
    done < "$_pfile"
    _cfg_sanitize
}

state_store() {
    mkdir -p /data/local/tmp/evodeck 2>/dev/null || true
    fresh=$(printf 'enabled=%s\npresent=%s\nstage=%s\niface=%s\nip=%s\ngw=%s\ndns=%s\noperator=%s\nnettype=%s\nbars=%s\nregistered=%s\nsim=%s\nmode=%s\nat_port=%s\ncdc=%s\nqmi_net=%s\nmodem_key=%s\nmodem_model=%s\nvid=%s\npid=%s\nerror=%s' \
        "$ST_ENABLED" "$ST_PRESENT" "$ST_STAGE" "$ST_IFACE" "$ST_ADDR" "$ST_GW" "$ST_DNS" \
        "$ST_OPER" "$ST_TYPE" "$ST_BARS" "$ST_REG" "$ST_SIM" "$ST_MODE" "$ST_ATPORT" "$WDM_NODE" "$QMI_NET" "$MODEM_KEY" "$MODEM_MODEL" "$USB_VENDOR" "$USB_PRODUCT" "$ST_BAD")
    current=$(sed '/^updated=/d' "$STATE_PATH" 2>/dev/null)
    [ "$fresh" = "$current" ] && return 0
    tmp=$(mktemp /data/local/tmp/evodeck/.modem.state.XXXXXX 2>/dev/null || true)
    [ -n "$tmp" ] || tmp=/data/local/tmp/evodeck/.modem.state.$$
    {
        printf '%s\n' "$fresh"
        printf 'updated=%s\n' "$(date +%s 2>/dev/null || echo 0)"
    } > "$tmp" 2>/dev/null && chmod 644 "$tmp" 2>/dev/null && mv -f "$tmp" "$STATE_PATH" 2>/dev/null
    rm -f "$tmp" 2>/dev/null || true
}

state_clear() {
    ST_PRESENT=0
    ST_STAGE=idle
    MODEM_KEY=
    MODEM_MODEL=
    USB_VENDOR=
    USB_PRODUCT=
    USB_SERIAL=
    USB_MODEL=
    USB_KNOWN=0
    ACTIVE_USB_NODE=
    NET_NAME=
    WDM_NODE=
    TTY_NAME=
    ST_IFACE=
    ST_ADDR=
    ST_GW=
    ST_DNS=
    ST_OPER=
    ST_TYPE=
    ST_BARS=0
    ST_REG=0
    ST_SIM=1
    ST_MODE=
    ST_BAD=
    ST_ATPORT=
    QMI_NET=
}

# --- блокировка AT-порта ---------------------------------------------------------------

em_lock() {
    mkdir -p "$HOLDS" 2>/dev/null
    chmod 755 "$HOLDS" 2>/dev/null || true
    if ! command -v flock >/dev/null 2>&1; then
        lock_dir="${LOCK_PATH}.d"
        wait_n=0
        while ! mkdir "$lock_dir" 2>/dev/null; do
            owner=$(cat "$lock_dir/pid" 2>/dev/null || true)
            if [ -z "$owner" ]; then
                rec=0
                while [ "$rec" -lt 5 ] && [ -z "$owner" ]; do
                    sleep 0.1 2>/dev/null || sleep 1
                    owner=$(cat "$lock_dir/pid" 2>/dev/null || true)
                    rec=$((rec + 1))
                done
            fi
            if [ -n "$owner" ] && ! kill -0 "$owner" 2>/dev/null; then
                stale_dir="${lock_dir}.stale.$$"
                if mv "$lock_dir" "$stale_dir" 2>/dev/null; then rm -rf "$stale_dir" 2>/dev/null || true; fi
            elif [ -z "$owner" ] && [ "$wait_n" -ge 10 ]; then
                mtime=$(stat -c %Y "$lock_dir" 2>/dev/null || echo 0)
                now_s=$(date +%s 2>/dev/null || echo 0)
                case "$mtime" in ''|*[!0-9]*) mtime=0 ;; esac
                case "$now_s" in ''|*[!0-9]*) now_s=0 ;; esac
                if [ "$mtime" -gt 0 ] && [ "$now_s" -gt 0 ] && [ "$((now_s - mtime))" -ge 10 ]; then
                    stale_dir="${lock_dir}.stale.$$"
                    if mv "$lock_dir" "$stale_dir" 2>/dev/null; then rm -rf "$stale_dir" 2>/dev/null || true; fi
                fi
            fi
            wait_n=$((wait_n + 1))
            [ "$wait_n" -ge 60 ] && return 64
            sleep 0.2
        done
        printf '%s\n' "$$" > "$lock_dir/pid" 2>/dev/null || true
        LOCK_DIR_HELD=1
        return 0
    fi
    [ -d "$PRIV_DIR" ] && [ -w "$PRIV_DIR" ] && [ ! -d "$LOCK_PATH" ] || return 64
    { exec 7>"$LOCK_PATH"; } 2>/dev/null || return 64
    LOCK_FD_OPEN=1
    n=0
    while [ "$n" -lt 60 ]; do
        if flock -n 7 7>&7; then return 0; fi
        sleep 0.2
        n=$((n + 1))
    done
    if [ "${LOCK_FD_OPEN:-0}" = "1" ]; then
        { exec 7>&-; } 2>/dev/null || true
        LOCK_FD_OPEN=0
    fi
    return 64
}

em_unlock() {
    if [ "${LOCK_DIR_HELD:-0}" = "1" ]; then
        rm -f "${LOCK_PATH}.d/pid" 2>/dev/null || true
        rmdir "${LOCK_PATH}.d" 2>/dev/null || true
        LOCK_DIR_HELD=0
    fi
    if [ "${LOCK_FD_OPEN:-0}" = "1" ]; then
        { exec 7>&-; } 2>/dev/null || true
        LOCK_FD_OPEN=0
    fi
}

# --- AT-транспорт (fd 9, read -t) ------------------------------------------------------

em_tty_config() {
    # Для AT-обмена переводим порт в raw без эха. Скорость не выставляем: на
    # USB-порту изменение скорости недействительно и сбрасывает весь вызов;
    # ключ -iuclc оставляет ответы модема в исходном регистре.
    stty -F "$1" raw -echo -iuclc 2>/dev/null
}

em_at_run() {
    # $1 порт, $2 пауза ожидания строки (сек), далее — AT-команды.
    # Команды отправляются одним пакетом, ответы читаются до паузы тишины:
    # это убирает секундные drain-паузы на каждой команде.
    (
        port=$1
        gap=$2
        shift 2
        [ -c "$port" ] || exit 1
        em_tty_config "$port" || exit 1
        exec 9<>"$port" 2>/dev/null || exit 1
        drain=0
        while [ "$drain" -lt 20 ] && IFS= read -r -t 1 stale <&9 2>/dev/null; do drain=$((drain + 1)); done
        _at_log_all=0
        [ -f "$RUN/script-log.on" ] && _at_log_all=1
        _at_log_cmds=
        printf 'ATE0\r' >&9 2>/dev/null || true
        for cmd in "$@"; do
            if [ "$_at_log_all" = "1" ]; then
                if em_diag_at_safe "$cmd"; then
                    _at_log_cmds="$_at_log_cmds; $cmd"
                else
                    _at_log_all=0
                fi
            fi
            printf '%s\r' "$cmd" >&9 2>/dev/null || exit 1
        done
        collected=
        rows=0
        while [ "$rows" -lt 200 ] && IFS= read -r -t "$gap" row <&9 2>/dev/null; do
            collected="$collected$row
"
            rows=$((rows + 1))
        done
        exec 9>&- 2>/dev/null || true
        if [ "$_at_log_all" = "1" ] && [ -n "$_at_log_cmds" ]; then
            _at_resp=$(printf '%s' "$collected" | diag_at_resp_filter | diag_clean)
            diag_append "$AT_TRACE_PATH" "port=$port req=${_at_log_cmds#; } resp=$_at_resp"
        fi
        printf '%s' "$collected" | tr -d '\r'
    )
}

em_at_send_sms() {
    (
        port=$1
        dest=$2
        payload_hex=$3
        case "$dest" in ''|*[!0-9+*#]*) printf 'ERROR invalid-dest'; exit 1 ;; esac
        case "$payload_hex" in ''|*[!0-9A-Fa-f]*) printf 'ERROR invalid-payload'; exit 1 ;; esac
        [ -c "$port" ] || exit 1
        em_tty_config "$port" || exit 1
        exec 9<>"$port" 2>/dev/null || exit 1
        drain=0
        while [ "$drain" -lt 20 ] && IFS= read -r -t 1 stale <&9 2>/dev/null; do drain=$((drain + 1)); done
        printf 'ATE0\r' >&9 2>/dev/null || true
        drain=0
        while [ "$drain" -lt 20 ] && IFS= read -r -t 1 stale <&9 2>/dev/null; do drain=$((drain + 1)); done
        printf 'AT+CMGF=1\r' >&9
        drain=0
        while [ "$drain" -lt 20 ] && IFS= read -r -t 1 r1 <&9 2>/dev/null; do drain=$((drain + 1)); done
        printf 'AT+CSCS="UCS2"\r' >&9
        drain=0
        while [ "$drain" -lt 20 ] && IFS= read -r -t 1 r2 <&9 2>/dev/null; do drain=$((drain + 1)); done
        dest_hex=$(printf '%s' "$dest" | od -An -v -tu1 2>/dev/null | awk '{for (i = 1; i <= NF; i++) printf "00%02X", $i}')
        [ -n "$dest_hex" ] || { printf 'ERROR dest-encode'; exit 1; }
        printf 'AT+CMGS="%s"\r' "$dest_hex" >&9
        prompt=
        wait_n=0
        rows=0
        while [ "$wait_n" -lt 8 ] && [ "$rows" -lt 40 ]; do
            if IFS= read -r -t 1 r3 <&9 2>/dev/null; then
                rows=$((rows + 1))
                prompt="$prompt
$r3"
                case "$r3" in *">"*) break ;; esac
            else
                wait_n=$((wait_n + 1))
            fi
        done
        case "$prompt" in
            *">"*) ;;
            *) printf '%s' "$prompt" | tr -d '\r'; exit 1 ;;
        esac
        printf '%s\032' "$payload_hex" >&9
        out=$prompt
        wait_n=0
        rows=0
        while [ "$wait_n" -lt 15 ] && [ "$rows" -lt 60 ]; do
            if IFS= read -r -t 1 r4 <&9 2>/dev/null; then
                rows=$((rows + 1))
                out="$out
$r4"
                case "$r4" in *OK*|*ERROR*) break ;; esac
            else
                wait_n=$((wait_n + 1))
            fi
        done
        exec 9>&- 2>/dev/null || true
        printf '%s' "$out" | tr -d '\r'
    )
}

em_at_ussd_req() {
    (
        port=$1
        hex_code=$2
        case "$hex_code" in ''|*[!0-9A-Fa-f]*) printf 'ERROR invalid-code'; exit 1 ;; esac
        [ -c "$port" ] || exit 1
        em_tty_config "$port" || exit 1
        exec 9<>"$port" 2>/dev/null || exit 1
        drain=0
        while [ "$drain" -lt 20 ] && IFS= read -r -t 1 stale <&9 2>/dev/null; do drain=$((drain + 1)); done
        printf 'ATE0\r' >&9 2>/dev/null || true
        drain=0
        while [ "$drain" -lt 20 ] && IFS= read -r -t 1 stale <&9 2>/dev/null; do drain=$((drain + 1)); done
        printf 'AT+CSCS="UCS2"\r' >&9
        drain=0
        while [ "$drain" -lt 20 ] && IFS= read -r -t 1 u1 <&9 2>/dev/null; do drain=$((drain + 1)); done
        printf 'AT+CUSD=1,"%s",15\r' "$hex_code" >&9
        out=
        wait_n=0
        rows=0
        while [ "$wait_n" -lt 12 ] && [ "$rows" -lt 60 ]; do
            if IFS= read -r -t 1 u2 <&9 2>/dev/null; then
                rows=$((rows + 1))
                out="$out
$u2"
                case "$u2" in
                    +CUSD:*) break ;;
                    ERROR*|+CME\ ERROR:*|+CMS\ ERROR:*) break ;;
                esac
            else
                wait_n=$((wait_n + 1))
            fi
        done
        exec 9>&- 2>/dev/null || true
        printf '%s' "$out" | tr -d '\r'
    )
}

em_ps_wide_args() {
    # toybox ps может обрезать ARGS по ширине; -w (если поддерживается) шире.
    ps -A -w -o ARGS 2>/dev/null || ps -A -o ARGS 2>/dev/null
}

em_ps_wide_pid_args() {
    ps -A -w -o PID,ARGS 2>/dev/null || ps -A -o PID,ARGS 2>/dev/null
}

em_pppd_alive() {
    # Читаем argv через ps, а не /proc/*/cmdline: чтение cmdline исчезающего
    # процесса на Android может зависнуть и остановить демон.
    em_ps_wide_args | awk -v opts="${PPP_OPTS:-}" -v at="${ST_ATPORT:-}" '
        $1 ~ /(^|\/)pppd$/ {
            if ((opts == "" && at == "") || (opts != "" && index($0, opts) > 0) || (at != "" && index($0, at) > 0)) found=1
        }
        END { exit(found ? 0 : 1) }
    '
}

em_port_busy() {
    _pb_target=$1
    [ -n "$_pb_target" ] || return 1
    em_ps_wide_args | awk -v t="$_pb_target" '
        $1 ~ /(^|\/)pppd$/ {
            if (index($0, t) > 0) found=1
        }
        END { exit(found ? 0 : 1) }
    '
}

em_at_ready() {
    port=$1
    text=$(em_at_run "$port" 1 'AT' 2>/dev/null || true)
    printf '%s' "$text" | tr 'a-z' 'A-Z' | grep -q 'OK'
}

# --- профили из ModemManager (компактная таблица, без его кода и probe) -----------------

em_profile_reset() {
    PROFILE_VID=
    PROFILE_PID=
    PROFILE_FAMILY=
    PROFILE_MATCH=
    PROFILE_AT_IF=
    PROFILE_PPP_IF=
    PROFILE_IGNORE_IF=
    PROFILE_QUIRKS=
    PROFILE_SOURCE=
}

em_profile_lookup() {
    _pl_vid=$(printf '%s' "${1:-}" | tr 'A-F' 'a-f')
    _pl_pid=$(printf '%s' "${2:-}" | tr 'A-F' 'a-f')
    PROFILE_VID=$_pl_vid
    PROFILE_PID=$_pl_pid
    PROFILE_FAMILY=
    PROFILE_MATCH=
    PROFILE_AT_IF=
    PROFILE_PPP_IF=
    PROFILE_IGNORE_IF=
    PROFILE_QUIRKS=
    PROFILE_SOURCE=
    [ -n "$_pl_vid" ] && [ -n "$_pl_pid" ] || return 1
    _pl_file=$APP_DIR/evo-modem-profiles.tsv
    [ -r "$_pl_file" ] || return 1
    _pl_tab=$(printf '\t')
    _pl_matched=0
    while IFS="$_pl_tab" read -r p_vid p_pid p_family p_at p_ppp p_ignore p_quirks p_source; do
        case "$p_vid" in ''|\#*) continue ;; esac
        [ "$p_at" = "-" ] && p_at=
        [ "$p_ppp" = "-" ] && p_ppp=
        [ "$p_ignore" = "-" ] && p_ignore=
        [ "$p_quirks" = "-" ] && p_quirks=
        [ "$p_vid" = "$_pl_vid" ] || continue
        if [ "$p_pid" = "$_pl_pid" ]; then
            PROFILE_FAMILY=$p_family
            PROFILE_MATCH=exact
            PROFILE_AT_IF=$p_at
            PROFILE_PPP_IF=$p_ppp
            PROFILE_IGNORE_IF=$p_ignore
            PROFILE_QUIRKS=$p_quirks
            PROFILE_SOURCE=$p_source
            _pl_matched=1
            break
        fi
        if [ "$p_pid" = "*" ] && [ "$_pl_matched" = "0" ]; then
            PROFILE_FAMILY=$p_family
            PROFILE_MATCH=family
            PROFILE_AT_IF=$p_at
            PROFILE_PPP_IF=$p_ppp
            PROFILE_IGNORE_IF=$p_ignore
            PROFILE_QUIRKS=$p_quirks
            PROFILE_SOURCE=$p_source
            _pl_matched=2
        fi
    done < "$_pl_file"
    [ "$_pl_matched" != "0" ]
}

em_profile_has_quirk() {
    _pq=${1:-}
    [ -n "$_pq" ] || return 1
    case ",${PROFILE_QUIRKS:-}," in
        *",$_pq,"*) return 0 ;;
    esac
    return 1
}

em_profile_device_ignored() {
    em_profile_has_quirk device-ignore
}

em_profile_if_ignored() {
    _pii=$(printf '%s' "${1:-}" | tr 'A-F' 'a-f')
    [ -n "$_pii" ] && [ -n "${PROFILE_IGNORE_IF:-}" ] || return 1
    case ",${PROFILE_IGNORE_IF}," in
        *",$_pii,"*) return 0 ;;
    esac
    return 1
}

em_tty_ifnum() {
    _ti_name=${1##*/}
    _ti_dir=$(readlink -f "/sys/class/tty/$_ti_name/device" 2>/dev/null || true)
    [ -n "$_ti_dir" ] || return 1
    for _ti_base in "$_ti_dir" "$_ti_dir/.."; do
        [ -r "$_ti_base/bInterfaceNumber" ] || continue
        _ti_if=$(tr -d '\r\n' < "$_ti_base/bInterfaceNumber" 2>/dev/null | tr 'A-F' 'a-f')
        [ -n "$_ti_if" ] || continue
        printf '%s' "$_ti_if"
        return 0
    done
    return 1
}

em_tty_by_if() {
    _tb_if=$(printf '%s' "${1:-}" | tr 'A-F' 'a-f')
    [ -n "$_tb_if" ] || return 1
    for _tb_dev in /dev/ttyUSB* /dev/ttyACM*; do
        [ -c "$_tb_dev" ] || continue
        em_dev_belongs_usb "$_tb_dev" || continue
        _tb_got=$(em_tty_ifnum "$_tb_dev" 2>/dev/null || true)
        [ "$_tb_got" = "$_tb_if" ] || continue
        printf '%s\n' "$_tb_dev"
        return 0
    done
    return 1
}

em_at_try() {
    _at_try_port=${1:-}
    [ -n "$_at_try_port" ] || return 1
    [ -n "${USB_NODE:-}" ] && em_dev_belongs_usb "$_at_try_port" || return 1
    [ -c "$_at_try_port" ] || return 1
    em_port_busy "$_at_try_port" && return 1
    em_at_ready "$_at_try_port" || return 1
    AT_PORT=$_at_try_port
    mkdir -p /dev/evodeck 2>/dev/null
    printf '%s\n' "$_at_try_port" > "$PORT_CACHE" 2>/dev/null || true
    return 0
}

em_locate_at() {
    _la_mode=${1:-}
    AT_PORT=
    if [ -z "${USB_VENDOR:-}" ] || [ -z "${USB_PRODUCT:-}" ]; then
        em_scan_usb >/dev/null 2>&1 || true
    fi
    [ "${USB_IGNORED:-0}" = "1" ] && return 1
    em_profile_lookup "${USB_VENDOR:-}" "${USB_PRODUCT:-}" || true
    _la_pref=
    _la_strict=0
    PPP_PORT=
    if [ "$_la_mode" = "ppp" ]; then
        _la_pref=$PROFILE_AT_IF
        [ -n "$_la_pref" ] || _la_pref=$PROFILE_PPP_IF
        if [ -n "$PROFILE_PPP_IF" ]; then
            PPP_PORT=$(em_tty_by_if "$PROFILE_PPP_IF" 2>/dev/null || true)
        fi
    else
        _la_pref=$PROFILE_AT_IF
        [ -n "$_la_pref" ] || _la_pref=$PROFILE_PPP_IF
    fi
    if [ -r "$PORT_CACHE" ]; then
        cached=$(cat "$PORT_CACHE" 2>/dev/null)
        _la_cif=$(em_tty_ifnum "$cached" 2>/dev/null || true)
        if [ -c "$cached" ] && [ -n "${USB_NODE:-}" ] && ! em_profile_if_ignored "$_la_cif" &&
            em_dev_belongs_usb "$cached"; then
            if [ -z "$_la_pref" ] || [ "$_la_cif" = "$_la_pref" ]; then
                if ! em_port_busy "$cached" && em_at_ready "$cached"; then
                    AT_PORT=$cached
                    return 0
                fi
            fi
        fi
    fi
    if [ -n "$_la_pref" ]; then
        _la_cand=$(em_tty_by_if "$_la_pref" 2>/dev/null || true)
        em_at_try "$_la_cand" && return 0
    fi
    if [ -n "$_la_pref" ] && em_profile_has_quirk strict-at-if &&
        [ "$_la_mode" = "ppp" ]; then
        # E1550: рабочий PPP-порт if #0 мог залипнуть в data-режиме. Не уходим
        # на чужой AT-порт (PPP там не поднимается) и не трогаем живое
        # соединение; один раз мягко сбрасываем модем через другой AT-порт.
        if em_pppd_alive || [ -n "$(em_ip_of ppp0)" ]; then
            return 1
        fi
        if [ "${DIAL_RESET_DONE:-0}" = "0" ]; then
            _la_alt_found=0
            for _la_alt in /dev/ttyUSB0 /dev/ttyUSB1 /dev/ttyUSB2 /dev/ttyUSB3 \
                /dev/ttyUSB4 /dev/ttyUSB5 /dev/ttyACM0 /dev/ttyACM1 /dev/ttyACM2 /dev/ttyACM3; do
                [ -c "$_la_alt" ] || continue
                em_dev_belongs_usb "$_la_alt" || continue
                em_port_busy "$_la_alt" && continue
                _la_aif=$(em_tty_ifnum "$_la_alt" 2>/dev/null || true)
                [ "$_la_aif" = "$_la_pref" ] && continue
                em_profile_if_ignored "$_la_aif" && continue
                em_at_ready "$_la_alt" || continue
                note "AT-порт $_la_pref не готов — мягкий сброс через $_la_alt"
                _la_rst=$(em_at_run "$_la_alt" 2 'AT+CFUN=1,1' 2>/dev/null || true)
                _la_rst_up=$(printf '%s' "$_la_rst" | tr 'a-z' 'A-Z')
                case "$_la_rst_up" in
                    *OK*) _la_alt_found=1; sleep 2 ;;
                esac
                break
            done
            [ "$_la_alt_found" = "1" ] && DIAL_RESET_DONE=1
        fi
        return 1
    fi
    if [ "$_la_strict" = "1" ]; then
        return 1
    fi
    if [ "$_la_mode" = "ppp" ]; then
        _la_other=$PROFILE_AT_IF
    else
        _la_other=$PROFILE_PPP_IF
    fi
    if [ -n "$_la_other" ] && [ "$_la_other" != "$_la_pref" ]; then
        _la_cand=$(em_tty_by_if "$_la_other" 2>/dev/null || true)
        em_at_try "$_la_cand" && return 0
    fi
    for candidate in /dev/ttyUSB0 /dev/ttyUSB1 /dev/ttyUSB2 /dev/ttyUSB3 /dev/ttyUSB4 /dev/ttyUSB5 \
        /dev/ttyACM0 /dev/ttyACM1 /dev/ttyACM2 /dev/ttyACM3; do
        [ -c "$candidate" ] || continue
        _la_cif=$(em_tty_ifnum "$candidate" 2>/dev/null || true)
        em_profile_if_ignored "$_la_cif" && continue
        em_at_try "$candidate" && return 0
    done
    return 1
}

# --- обнаружение модема ----------------------------------------------------------------

em_compute_modem_key() {
    _mk_vid=$(printf '%s' "${USB_VENDOR:-}" | tr 'A-F' 'a-f')
    _mk_pid=$(printf '%s' "${USB_PRODUCT:-}" | tr 'A-F' 'a-f')
    _mk_serial=$(printf '%s' "${USB_SERIAL:-}" | tr -d ' \t\r\n')
    _mk_serial_uc=$(printf '%s' "$_mk_serial" | tr 'a-z' 'A-Z')
    case "$_mk_serial_uc" in
        ''|000000000000000|00000000000000|0123456789ABCDEF|0123456789ABCDEF0123456789ABCDEF) _mk_serial= ;;
    esac
    _mk_hash=
    if [ -n "$_mk_serial" ]; then
        _mk_hash=$(printf '%s' "$_mk_serial" | sha256sum 2>/dev/null | awk '{print substr($1,1,8)}')
    fi
    if [ -z "$_mk_hash" ]; then
        _mk_hash=$(printf '%s' "${USB_MODEL:-}" | tr 'A-Z' 'a-z' | tr -cd 'a-z0-9' | cut -c1-16)
    fi
    if [ -n "$_mk_hash" ]; then
        MODEM_KEY="${_mk_vid}_${_mk_pid}_${_mk_hash}"
    else
        MODEM_KEY="${_mk_vid}_${_mk_pid}"
    fi
    MODEM_MODEL=${USB_MODEL:-}
}

em_diag_usb_maybe() {
    evo_log_enabled || return 0
    _um_key=${MODEM_KEY:-}
    [ -n "$_um_key" ] || return 0
    _um_file=$PRIV_DIR/modem.usbsnap-key
    _um_last=$(cat "$_um_file" 2>/dev/null | tr -d '\r\n')
    [ "$_um_last" = "$_um_key" ] && return 0
    _um_snap=$(em_diag_usb_snapshot 2>/dev/null || true)
    [ -n "$_um_snap" ] || return 0
    if diag_append "$USB_DIAG_PATH" "$_um_snap"; then
        printf '%s\n' "$_um_key" > "$_um_file" 2>/dev/null || true
        chmod 600 "$_um_file" 2>/dev/null || true
    fi
}

em_usb_phone_vid() {
    # Телефоны и устройства Android Auto не должны становиться модемом.
    case "${1:-}" in
        05ac|18d1|04e8|2717|2a70|22b8|0bb4|1004|0fce|2d95|22d9|2a45) return 0 ;;
    esac
    return 1
}

em_at_signature_port() {
    # Подтверждение «это модем» по AT-ответу одного из tty выбранного USB-узла.
    _sg_node=$1
    _sg_ok=1
    _sg_node_real=$(readlink -f "$_sg_node" 2>/dev/null || printf '%s' "$_sg_node")
    for _sg_dev in /dev/ttyUSB* /dev/ttyACM*; do
        [ -c "$_sg_dev" ] || continue
        _sg_real=$(readlink -f "/sys/class/tty/${_sg_dev##*/}/device" 2>/dev/null || true)
        [ -n "$_sg_real" ] || _sg_real=$(readlink -f "$_sg_dev" 2>/dev/null || true)
        case "$_sg_real" in "$_sg_node_real"|"$_sg_node_real"/*) ;; *) continue ;; esac
        em_port_busy "$_sg_dev" && continue
        _sg_out=$(em_at_run "$_sg_dev" 1 'ATI' 'AT+CGMI' 'AT+CGMM' 2>/dev/null || true)
        case "$_sg_out" in *OK*|*Manufacturer*|*Model*|*Revision*) ;; *) continue ;; esac
        if printf '%s' "$_sg_out" | tr 'a-z' 'A-Z' | grep -Eq 'HUAWEI|QUALCOMM|QUECTEL|ZTE|SIERRA|TELIT|SIMCOM|FIBOCOM|UBLOX|LONGCHEER|BROADMOBI|LINKTOP|MEIG|AIRPRIME|GOSUNCN|THALES|NEOWAY'; then
            _sg_ok=0
            break
        fi
    done
    return $_sg_ok
}

em_usb_set_selected() {
    _us_node=$1
    _us_mass=$2
    USB_NODE=$_us_node
    USB_VENDOR=$(cat "$_us_node/idVendor" 2>/dev/null || true)
    USB_PRODUCT=$(cat "$_us_node/idProduct" 2>/dev/null || true)
    USB_SERIAL=$(cat "$_us_node/serial" 2>/dev/null | tr -d '\r\n' | head -c 128 || true)
    USB_MODEL=$(cat "$_us_node/product" 2>/dev/null | tr -d '\r\n' | head -c 80 || true)
    [ -n "$USB_MODEL" ] || USB_MODEL=$(cat "$_us_node/manufacturer" 2>/dev/null | tr -d '\r\n' | head -c 80 || true)
    USB_MASS=$_us_mass
    USB_IGNORED=0
    em_profile_reset
    em_profile_lookup "$USB_VENDOR" "$USB_PRODUCT" || true
    em_compute_modem_key
    if [ -z "${LAST_MODEM_KEY:-}" ]; then
        LAST_MODEM_KEY=$MODEM_KEY
        em_diag_usb_maybe
    elif [ "$MODEM_KEY" != "$LAST_MODEM_KEY" ]; then
        LAST_MODEM_KEY=$MODEM_KEY
        DIAL_RESET_DONE=0
        em_diag_usb_maybe
    fi
}

em_scan_usb() {
    _usb_only=${1:-}
    USB_NODE=
    USB_VENDOR=
    USB_PRODUCT=
    USB_SERIAL=
    USB_MODEL=
    MODEM_KEY=
    MODEM_MODEL=
    USB_MASS=0
    USB_IGNORED=0
    USB_KNOWN=0
    em_profile_reset
    _known_node=
    _known_mass=0
    _hint_nodes=
    for node in /sys/bus/usb/devices/*; do
        [ -n "$_usb_only" ] && [ "$node" != "$_usb_only" ] && continue
        [ -r "$node/idVendor" ] || continue
        vid=$(cat "$node/idVendor" 2>/dev/null)
        pid=$(cat "$node/idProduct" 2>/dev/null)
        case "$vid" in 1d6b|0000|'') continue ;; esac
        em_usb_phone_vid "$vid" && continue
        dclass=$(cat "$node/bDeviceClass" 2>/dev/null || true)
        [ "$dclass" = "09" ] && continue
        mass=0
        hint=0
        cdc=0
        for intf in "$node":*; do
            [ -r "$intf/bInterfaceClass" ] || continue
            iclass=$(cat "$intf/bInterfaceClass" 2>/dev/null)
            case "$iclass" in
                08) mass=1 ;;
                02|0a) hint=1; cdc=1 ;;
                ff) hint=1 ;;
            esac
        done
        labels=$(cat "$node/product" "$node/manufacturer" 2>/dev/null | tr 'A-Z' 'a-z')
        case "$labels" in
            *android*|*iphone*|*smartphone*|*"cell phone"*|*phone*|*galaxy*|*pixel*|*redmi*|*poco*|*vivo*|*oppo*|*realme*|*oneplus*) continue ;;
        esac
        strong_hint=0
        mid_hint=0
        case "$labels" in
            *modem*|*wwan*|*lte*|*4g*|*3g*|*hilink*|*broadband*|*boardband*|*wcdma*|*gprs*|*umts*|*hsdpa*)
                hint=1; strong_hint=1 ;;
        esac
        case "$labels" in
            *mobile*|*connect*)
                hint=1; mid_hint=1 ;;
        esac
        case "$labels" in
            *huawei*|*qualcomm*|*quectel*|*fibocom*|*sierra*|*telit*|*simcom*|*zte*)
                hint=1 ;;
        esac
        em_profile_lookup "$vid" "$pid"
        _prof_rc=$?
        if [ "$_prof_rc" = "0" ]; then
            if em_profile_has_quirk qualcomm-firehose || em_profile_has_quirk qualcomm-sahara; then
                # Загрузчик (EDL) с тем же PID не должен приниматься за модем:
                # оставляем только если устройство реально предъявляет AT/PPP-интерфейс профиля.
                _ql_ok=0
                for intf in "$node":*; do
                    [ -r "$intf/bInterfaceNumber" ] || continue
                    _ql_if=$(cat "$intf/bInterfaceNumber" 2>/dev/null || true)
                    if [ -n "$_ql_if" ] && { [ "$_ql_if" = "${PROFILE_AT_IF:-}" ] || [ "$_ql_if" = "${PROFILE_PPP_IF:-}" ]; }; then
                        _ql_ok=1
                        break
                    fi
                done
                if [ "$_ql_ok" = "0" ]; then
                    em_profile_reset
                    continue
                fi
            fi
            if em_profile_device_ignored; then
                USB_IGNORED=1
                em_profile_reset
                continue
            fi
        fi
        known=0
        if [ "$_prof_rc" = "0" ]; then
            if [ "${PROFILE_MATCH:-}" = "exact" ]; then
                known=1
            elif [ "$strong_hint" = "1" ] || { [ "$mid_hint" = "1" ] && [ "$cdc" = "1" ]; }; then
                # Семейный wildcard (например, 19d2 * / 12d1 *) достаточен только
                # при явной модемной метке (modem/broadband/wwan/...), а для общих
                # слов mobile/connect — ещё и при CDC-интерфейсе: телефоны того же
                # вендора с ADB/MTP так модемом не становятся; остальные
                # подтверждаются AT-сигнатурой.
                known=1
            fi
        fi
        if [ "$known" = "0" ] && [ "$mass" = "1" ]; then
            _mskey=$(printf '%s:%s' "$vid" "$pid" | tr 'A-F' 'a-f')
            if em_modeswitch_data_dir >/dev/null 2>&1 && [ -r "$MODESWITCH_DIR/$_mskey" ]; then
                known=1
                hint=1
            fi
        fi
        em_profile_reset
        if [ "$known" = "1" ]; then
            if [ -z "$_known_node" ]; then
                _known_node=$node
                _known_mass=$mass
            fi
            continue
        fi
        if [ "$hint" = "1" ] || [ "$mass" = "1" ]; then
            _hint_nodes="$_hint_nodes $node:$mass"
        fi
    done
    if [ -n "$_known_node" ]; then
        USB_KNOWN=1
        em_usb_set_selected "$_known_node" "$_known_mass"
        return 0
    fi
    for _h_entry in $_hint_nodes; do
        _h_node=${_h_entry%:*}
        _h_mass=${_h_entry##*:}
        if em_at_signature_port "$_h_node"; then
            USB_KNOWN=1
            em_usb_set_selected "$_h_node" "$_h_mass"
            return 0
        fi
    done
    LAST_MODEM_KEY=
    USB_KNOWN=0
    rm -f "$PRIV_DIR/modem.usbsnap-key" 2>/dev/null || true
    em_profile_reset
    return 1
}

em_scan_net() {
    NET_NAME=
    [ "${USB_IGNORED:-0}" = "1" ] && return 1
    em_profile_has_quirk ignore-net && return 1
    # Только сетевые интерфейсы выбранного USB-устройства (USB_NODE из em_scan_usb);
    # без выбранного модема чужие интерфейсы не берём.
    [ -n "${USB_NODE:-}" ] || return 1
    for netdir in "$USB_NODE"/net/* "$USB_NODE"/*/net/*; do
        [ -d "$netdir" ] || continue
        iface=${netdir##*/}
        case "$iface" in lo|wlan*|vlan*|sit*|dummy*|tun*|p2p*|ifb*) continue ;; esac
        NET_NAME=$iface
        return 0
    done
    return 1
}

em_dev_belongs_usb() {
    _dev=$1
    _node=${USB_NODE:-}
    [ -n "$_node" ] || return 1
    _node=$(readlink -f "$_node" 2>/dev/null || printf '%s' "$_node")
    _name=${_dev##*/}
    _real=$(readlink -f "/sys/class/tty/$_name/device" 2>/dev/null || true)
    [ -n "$_real" ] || _real=$(readlink -f "/sys/class/usbmisc/$_name/device" 2>/dev/null || true)
    [ -n "$_real" ] || _real=$(readlink -f "$_dev" 2>/dev/null || true)
    case "$_real" in "$_node"|"$_node"/*) return 0 ;; esac
    return 1
}

em_scan_wdm() {
    WDM_NODE=
    [ "${USB_IGNORED:-0}" = "1" ] && return 1
    em_profile_has_quirk ignore-cdc-wdm && return 1
    for dev in /dev/cdc-wdm*; do
        [ -c "$dev" ] || continue
        em_dev_belongs_usb "$dev" || continue
        WDM_NODE=$dev
        return 0
    done
    return 1
}

em_scan_tty() {
    TTY_NAME=
    [ "${USB_IGNORED:-0}" = "1" ] && return 1
    for _st_if in "$PROFILE_AT_IF" "$PROFILE_PPP_IF"; do
        [ -n "$_st_if" ] || continue
        _st_dev=$(em_tty_by_if "$_st_if" 2>/dev/null || true)
        if [ -n "$_st_dev" ]; then
            TTY_NAME=$_st_dev
            return 0
        fi
    done
    for dev in /dev/ttyUSB* /dev/ttyACM*; do
        [ -c "$dev" ] || continue
        em_dev_belongs_usb "$dev" || continue
        _st_if=$(em_tty_ifnum "$dev" 2>/dev/null || true)
        em_profile_if_ignored "$_st_if" && continue
        TTY_NAME=$dev
        return 0
    done
    return 1
}

em_modem_poll() {
    em_scan_usb
    if [ "${USB_IGNORED:-0}" = "1" ]; then
        em_profile_reset
        NET_NAME=
        WDM_NODE=
        TTY_NAME=
        ST_PRESENT=0
        return 1
    fi
    em_cfg_profile
    em_scan_net
    em_scan_wdm
    em_scan_tty
    if [ -z "$NET_NAME" ] && [ -z "$WDM_NODE" ] && [ -z "$TTY_NAME" ] && [ "$USB_MASS" != "1" ]; then
        if [ -n "${USB_NODE:-}" ]; then
            ST_PRESENT=1
            ACTIVE_MODE=modules
            ST_MODE=modules
            return 0
        fi
        ST_PRESENT=0
        return 1
    fi
    ST_PRESENT=1
    if [ "$USB_MASS" = "1" ] && [ -z "$NET_NAME" ] && [ -z "$WDM_NODE" ]; then
        if [ "$CFG_KIND" != "ppp" ] || [ -z "$TTY_NAME" ]; then
            ACTIVE_MODE=mass
            ST_MODE=mass
            return 0
        fi
    fi
    case "$CFG_KIND" in
        auto)
            if [ -n "$WDM_NODE" ] && command -v mbimcli >/dev/null 2>&1; then ACTIVE_MODE=mbim
            elif [ -n "$WDM_NODE" ] && command -v qmicli >/dev/null 2>&1; then ACTIVE_MODE=qmi
            elif [ -n "$NET_NAME" ]; then ACTIVE_MODE=net
            elif [ -n "$WDM_NODE" ]; then ACTIVE_MODE=qmi
            elif [ -n "$TTY_NAME" ]; then ACTIVE_MODE=ppp
            elif [ "$USB_MASS" = "1" ]; then ACTIVE_MODE=mass
            else ACTIVE_MODE=unknown
            fi ;;
        ncm|rndis) ACTIVE_MODE=net ;;
        *) ACTIVE_MODE=$CFG_KIND ;;
    esac
    ST_MODE=$ACTIVE_MODE
    return 0
}

# --- защита от bootloop (один файл-протокол) -------------------------------------------

guard_get() {
    # $1 — ключ; печатает значение из guard-файла
    [ -r "$GUARD_PATH" ] || return 0
    while IFS='=' read -r gk gv; do
        [ "$gk" = "$1" ] && { printf '%s' "$gv"; return 0; }
    done < "$GUARD_PATH"
    return 0
}

guard_write() {
    g_trips=$1
    g_pending=$2
    g_blocked=$3
    mkdir -p /data/local/tmp/evodeck/priv 2>/dev/null || true
    chmod 700 /data/local/tmp/evodeck/priv 2>/dev/null || true
    _gtmp=$(mktemp /data/local/tmp/evodeck/priv/.modem.guard.XXXXXX 2>/dev/null || true)
    [ -n "$_gtmp" ] || _gtmp="${GUARD_PATH}.tmp.$$"
    if {
        printf 'trips=%s\n' "$g_trips"
        printf 'pending=%s\n' "$g_pending"
        printf 'blocked=%s\n' "$g_blocked"
    } > "$_gtmp" 2>/dev/null; then
        sync 2>/dev/null || true
        mv -f "$_gtmp" "$GUARD_PATH" 2>/dev/null || rm -f "$_gtmp" 2>/dev/null || true
        sync 2>/dev/null || true
    else
        rm -f "$_gtmp" 2>/dev/null || true
    fi
}

guard_admit() {
    pending=$(guard_get pending)
    trips=$(guard_get trips)
    blocked=$(guard_get blocked)
    case "$trips" in ''|*[!0-9]*) trips=0 ;; esac
    if [ -n "$blocked" ]; then
        ST_BAD="автозагрузка модулей заблокирована: $blocked"
        return 1
    fi
    if [ -n "$pending" ]; then
        trips=$((trips + 1))
        if [ "$trips" -ge 4 ]; then
            guard_write "$trips" "" "сбой при загрузке $pending"
            ST_BAD="автозагрузка модулей заблокирована после $trips сбоев"
            return 1
        fi
        guard_write "$trips" "" ""
    fi
    return 0
}

guard_clear() {
    rm -f "$GUARD_PATH" 2>/dev/null || true
}

guard_pending() {
    trips=$(guard_get trips)
    case "$trips" in ''|*[!0-9]*) trips=0 ;; esac
    guard_write "$trips" "$1" ""
}

guard_drop_pending() {
    trips=$(guard_get trips)
    case "$trips" in ''|*[!0-9]*) trips=0 ;; esac
    guard_write "$trips" "" ""
}

# --- модули ядра -----------------------------------------------------------------------

em_se_run() {
    EVO_SE_COMMON="$APP_DIR/evo-common.sh" EVO_SE_TAG="$TAG" \
        sh -c 'common=$EVO_SE_COMMON; tag=$EVO_SE_TAG; set -- "$@"; . "$common"; TAG=$tag; evo_se_open >/dev/null 2>&1 || true; "$@"; rc=$?; evo_se_close >/dev/null 2>&1 || true; exit $rc' _ "$@"
}

em_insmod() {
    modname=$1
    altname=$(printf '%s' "$modname" | tr '-' '_')
    if [ -d "/sys/module/$altname" ] || [ -d "/sys/module/$modname" ] || \
       lsmod 2>/dev/null | grep -q "^$modname " || lsmod 2>/dev/null | grep -q "^$altname "; then
        return 0
    fi
    image=
    for folder in "${EVOMOD_KMOD_DIR:-$BASE/kmod}" /vendor/lib/modules /system/lib/modules /data/local/tmp/evodeck/kmod; do
        if [ -f "$folder/$modname.ko" ]; then image=$folder/$modname.ko; break; fi
    done
    [ -n "$image" ] || return 2
    case "$image" in *.gz|*.xz|*.zst) note "сжатый модуль $image не поддерживается"; return 1 ;; esac
    vmagic=$(grep -ao 'vermagic=[ -~]*' "$image" 2>/dev/null | head -1 | cut -d= -f2-)
    release=$(uname -r 2>/dev/null)
    machine=$(uname -m 2>/dev/null || echo aarch64)
    if [ -z "$vmagic" ]; then
        note "модуль $modname: vermagic не найден"
        return 1
    fi
    case "$vmagic" in "$release"*) ;; *) note "модуль $modname: несовпадение vermagic"; return 1 ;; esac
    case "$vmagic" in *"$machine"*) ;; *) note "модуль $modname: чужая архитектура"; return 1 ;; esac
    guard_admit || return 1
    guard_pending "$modname"
    msg=$(em_se_run insmod "$image" 2>&1)
    rc=$?
    if [ "$rc" = "0" ]; then
        guard_drop_pending
        MOD_FAILS=0
        note "модуль $modname загружен"
        return 0
    fi
    guard_drop_pending
    MOD_FAILS=$((MOD_FAILS + 1))
    note "insmod $modname: $msg"
    return 1
}

em_load_stack() {
    [ "${USB_KNOWN:-0}" = "1" ] || return 1
    loaded=0
    for name in cdc-wdm cdc_ncm huawei_cdc_ncm usbserial usb_wwan option ppp_async; do
        em_insmod "$name"
        [ "$?" = "0" ] && loaded=1
    done
    [ "$loaded" = "1" ]
}

em_wait_tty_ports() {
    _limit=${1:-10}
    _i=0
    while [ "$_i" -lt "$_limit" ]; do
        em_scan_usb >/dev/null 2>&1
        [ "${USB_IGNORED:-0}" = "1" ] && return 1
        em_scan_tty && return 0
        sleep 1
        _i=$((_i + 1))
    done
    return 1
}

em_bind_serial_driver() {
    [ "${USB_KNOWN:-0}" = "1" ] || return 1
    em_usb_phone_vid "${USB_VENDOR:-}" && return 1
    [ -n "${USB_VENDOR:-}" ] && [ -n "${USB_PRODUCT:-}" ] || return 1
    em_wait_tty_ports 3 && return 0
    _pair="$USB_VENDOR $USB_PRODUCT"
    for _p in /sys/bus/usb-serial/drivers/option1/new_id /sys/bus/usb/drivers/option/new_id; do
        [ -e "$_p" ] || continue
        note "привязка option: $_pair -> $_p"
        printf '%s\n' "$_pair" > "$_p" 2>/dev/null || true
    done
    em_wait_tty_ports 12
}

em_modeswitch_data_dir() {
    ms_dir=$MODESWITCH_DIR
    if [ -d "$ms_dir" ] && [ -f "$ms_dir/.ready" ]; then return 0; fi
    archive=$APP_DIR/evo-modeswitch-config.bin
    [ -r "$archive" ] || return 1
    ms_tmp="${ms_dir}.tmp.$$"
    rm -rf "$ms_tmp" 2>/dev/null || true
    mkdir -p "$ms_tmp" 2>/dev/null || return 1
    ok=0
    if command -v gzip >/dev/null 2>&1 && command -v tar >/dev/null 2>&1; then
        tar_tmp="${PRIV_DIR}/modeswitch.tar.$$"
        if gzip -dc "$archive" > "$tar_tmp" 2>/dev/null; then
            if ( cd "$ms_tmp" && tar -xf "$tar_tmp" ) >/dev/null 2>&1; then ok=1; fi
        fi
        rm -f "$tar_tmp" 2>/dev/null || true
    elif command -v tar >/dev/null 2>&1; then
        if ( cd "$ms_tmp" && tar -xzf "$archive" ) >/dev/null 2>&1; then ok=1; fi
    fi
    if [ "$ok" = "1" ]; then
        : > "$ms_tmp/.ready" 2>/dev/null || true
        rm -rf "$ms_dir" 2>/dev/null || true
        mv "$ms_tmp" "$ms_dir" 2>/dev/null || { rm -rf "$ms_tmp"; return 1; }
        return 0
    fi
    rm -rf "$ms_tmp" 2>/dev/null || true
    return 1
}

em_refresh_usb_interfaces() {
    _rf_node=${1:-}
    NET_NAME=
    WDM_NODE=
    TTY_NAME=
    if [ -n "$_rf_node" ]; then
        em_scan_usb "$_rf_node" || return 1
    else
        em_scan_usb || return 1
    fi
    em_scan_net || true
    em_scan_wdm || true
    em_scan_tty || true
    return 0
}

em_wait_modem_boot() {
    _limit=${EVOMOD_BOOT_WAIT:-4}
    _ticks=$((_limit * 2))
    _i=0
    while [ "$_i" -lt "$_ticks" ]; do
        [ "${stop_flag:-0}" = "1" ] && return 1
        if em_modem_poll; then
            case "$ST_MODE" in
                mass|modules|unknown) ;;
                *) return 0 ;;
            esac
        fi
        if [ -f "$WAKE_FILE" ]; then
            rm -f "$WAKE_FILE" 2>/dev/null || true
            sleep 0.2 2>/dev/null || sleep 1
            _i=$((_i + 1))
            continue
        fi
        sleep 0.5 2>/dev/null || sleep 1
        _i=$((_i + 1))
    done
    em_modem_poll || return 1
    case "$ST_MODE" in
        mass|modules|unknown) return 1 ;;
    esac
    return 0
}

em_switch_target_ready() {
    if ! em_refresh_usb_interfaces "${_sw_node:-}"; then
        em_refresh_usb_interfaces || return 1
    fi
    if [ -n "$NET_NAME" ] || [ -n "$WDM_NODE" ]; then return 0; fi
    if [ "$USB_MASS" = "0" ] && [ "${USB_VENDOR:-}:${USB_PRODUCT:-}" != "${_sw_vid:-}:${_sw_pid:-}" ]; then
        for _sw_intf in "$USB_NODE":*; do
            [ -e "$_sw_intf" ] && return 0
        done
    fi
    return 1
}

em_switch_mode() {
    _sw_key=$(printf '%s:%s' "${USB_VENDOR:-}" "${USB_PRODUCT:-}" | tr 'A-F' 'a-f')
    tool=
    for path in "$BIN/evo-modeswitch"; do
        [ -x "$path" ] && { tool=$path; break; }
    done
    [ -n "$tool" ] || tool=$(command -v usb_modeswitch 2>/dev/null || true)
    [ -n "$tool" ] || {
        diag_append "$MS_DIAG_PATH" "key=$_sw_key reason=no-tool"
        [ "${transient_fails:-0}" = "0" ] && note "modeswitch: инструмент не найден"
        return 1
    }
    _sw_node=${USB_NODE:-}
    _sw_vid=${USB_VENDOR:-}
    _sw_pid=${USB_PRODUCT:-}
    em_modeswitch_data_dir || true
    key=$_sw_key
    cfg="$MODESWITCH_DIR/$key"
    if [ ! -r "$cfg" ]; then
        case "$key" in
            12d1:*) : ;;
            *)
                diag_append "$MS_DIAG_PATH" "key=$key reason=no-config"
                [ "${transient_fails:-0}" = "0" ] && note "modeswitch: нет конфигурации для $key"
                return 1 ;;
        esac
    fi
    [ "${transient_fails:-0}" = "0" ] && note "переключение режима: $tool ($key)"
    _sw_cfg_used=-
    if [ -r "$cfg" ]; then
        _sw_cfg_used=$key
        _sw_out=$(em_se_run "$tool" -v "$USB_VENDOR" -p "$USB_PRODUCT" -c "$cfg" 2>&1)
        rc=$?
    else
        _sw_out=$(em_se_run "$tool" -v "$USB_VENDOR" -p "$USB_PRODUCT" -K 2>&1)
        rc=$?
    fi
    diag_append "$MS_DIAG_PATH" "key=$key tool=${tool##*/} cfg=$_sw_cfg_used rc=$rc out=$(printf '%s' "${_sw_out:-}" | diag_clean | tr '\n' '|' | cut -c1-800)"
    if [ "$rc" != "0" ] && [ "${transient_fails:-0}" = "0" ]; then note "modeswitch вернул код $rc"; fi
    ticks=0
    while [ "$ticks" -lt 20 ]; do
        [ "${stop_flag:-0}" = "1" ] && return 1
        em_switch_target_ready && return 0
        sleep 1
        ticks=$((ticks + 1))
    done
    em_switch_target_ready
}

# --- сеть ------------------------------------------------------------------------------

em_ip_of() {
    ip -4 addr show dev "$1" 2>/dev/null | awk '/inet / {sub(/\/.*/, "", $2); print $2; exit}'
}

em_route_install() {
    dev=$1
    via=$2
    table=$3
    metric=$4
    if [ -n "$via" ]; then
        ip route replace default via "$via" dev "$dev" metric "$metric" table "$table" 2>/dev/null
    else
        ip route replace default dev "$dev" metric "$metric" table "$table" 2>/dev/null
    fi
}

em_http_host_of() {
    _hu=${1:-}
    _hu=${_hu#*://}
    _hu=${_hu%%/*}
    _hu=${_hu%%\?*}
    _hu=${_hu%%#*}
    _hu=${_hu##*@}
    case "$_hu" in
        \[*\]:*) _hu=${_hu%\]:*}; _hu=${_hu#\[} ;;
        \[*\]) _hu=${_hu#\[}; _hu=${_hu%\]} ;;
        *:*) _hu=${_hu%:*} ;;
    esac
    printf '%s' "$_hu" | tr 'A-Z' 'a-z'
}

em_http_redirect_local() {
    _rurl=$1
    case "$_rurl" in
        ''|/*) return 0 ;;
    esac
    _rhost=$(em_http_host_of "$_rurl")
    [ -n "$_rhost" ] || return 0
    case "$_rhost" in
        localhost|*.localhost|*.local|*.lan) return 0 ;;
        ::1|::|fe80:*|fc*:*|fd*:*) return 0 ;;
        ::ffff:*)
            _rv4=${_rhost#::ffff:}
            case "$_rv4" in
                0.*|10.*|127.*|169.254.*|192.168.*) return 0 ;;
                172.1[6-9].*|172.2[0-9].*|172.3[01].*) return 0 ;;
            esac
            return 1 ;;
    esac
    case "$_rhost" in
        *[!0-9A-Fa-f:.]*) return 1 ;;
        *:*|*[A-Fa-f]*) return 1 ;;
    esac
    case "$_rhost" in
        0.*|10.*|127.*|169.254.*|192.168.*) return 0 ;;
        172.1[6-9].*|172.2[0-9].*|172.3[01].*) return 0 ;;
    esac
    return 1
}

em_http_redirect_trusted() {
    _rhost=$(em_http_host_of "$1")
    [ -n "$_rhost" ] || return 1
    case "$_rhost" in
        1.1.1.1|one.one.one.one|cloudflare-dns.com) return 0 ;;
    esac
    for _tu in $PROBE_URLS; do
        _tuh=$(em_http_host_of "$_tu")
        [ -n "$_tuh" ] || continue
        [ "$_rhost" = "$_tuh" ] && return 0
        [ "$_rhost" = "www.$_tuh" ] && return 0
    done
    return 1
}

em_http_target_ok() {
    _ht_if=$1
    _ht_url=$2
    _ht_to=${3:-$PROBE_TIMEOUT}
    [ "${stop_flag:-0}" = "1" ] && return 1
    command -v curl >/dev/null 2>&1 || return 1
    _ht_line=$(curl -sS -I -o /dev/null --max-time "$_ht_to" --interface "$_ht_if" \
        -w '%{http_code} %{redirect_url}' "$_ht_url" 2>/dev/null | tail -n 1 || true)
    code=${_ht_line%% *}
    redir=${_ht_line#* }
    case "$code" in
        200|204|401|403)
            # Для http-цели открытый 200 легко отдаёт captive portal; принимаем
            # только https (TLS) либо перенаправление на доверенный https-хост.
            case "$_ht_url" in https://*) return 0 ;; esac
            return 1 ;;
        300|301|302|303|307|308)
            [ -n "$redir" ] || return 1
            if em_http_redirect_local "$redir"; then return 1; fi
            if em_http_redirect_trusted "$redir"; then return 0; fi
            return 1 ;;
    esac
    return 1
}

em_internet_ok() {
    iface=$1
    [ -n "$iface" ] || return 1
    [ "${stop_flag:-0}" = "1" ] && return 1
    if command -v curl >/dev/null 2>&1; then
        _io_start=$(date +%s 2>/dev/null || echo 0)
        for _io_url in $PROBE_URLS; do
            [ "${stop_flag:-0}" = "1" ] && return 1
            if [ -n "${ST_IFACE:-}" ] && ! em_active_present; then return 1; fi
            _io_rem=$PROBE_TIMEOUT
            if [ "$_io_start" -gt 0 ]; then
                _io_now=$(date +%s 2>/dev/null || echo 0)
                if [ "$_io_now" -gt 0 ]; then
                    _io_left=$(( PROBE_BUDGET - (_io_now - _io_start) ))
                    [ "$_io_left" -le 0 ] && break
                    [ "$_io_left" -lt "$_io_rem" ] && _io_rem=$_io_left
                fi
            fi
            [ "$_io_rem" -lt 1 ] && _io_rem=1
            if em_http_target_ok "$iface" "$_io_url" "$_io_rem"; then return 0; fi
        done
        return 1
    fi
    for _io_ip in $PING_IPS; do
        [ "${stop_flag:-0}" = "1" ] && return 1
        if [ -n "${ST_IFACE:-}" ] && ! em_active_present; then return 1; fi
        if ping -c 1 -W "$PING_TIMEOUT" -I "$iface" "$_io_ip" >/dev/null 2>&1; then
            return 0
        fi
    done
    return 1
}

em_internet_retry() {
    _if=$1
    _tries=${2:-3}
    _n=0
    while [ "$_n" -lt "$_tries" ]; do
        [ "${stop_flag:-0}" = "1" ] && return 1
        em_internet_ok "$_if" && return 0
        _n=$((_n + 1))
        [ "$_n" -lt "$_tries" ] && sleep 2
    done
    return 1
}

ipt() {
    iptables -w 5 "$@"
}

em_nat_rule_add() {
    iface=$1
    ipt -t nat -C POSTROUTING -o "$iface" -j MASQUERADE 2>/dev/null || \
        ipt -t nat -A POSTROUTING -o "$iface" -j MASQUERADE 2>/dev/null || true
}

em_nat_rule_del() {
    iface=$1
    count=0
    while [ "$count" -lt 6 ]; do
        ipt -t nat -D POSTROUTING -o "$iface" -j MASQUERADE 2>/dev/null || break
        count=$((count + 1))
    done
}

em_fw_rule_add() {
    iface=$1
    ipt -C OUTPUT -o "$iface" -j ACCEPT 2>/dev/null || \
        ipt -I OUTPUT 1 -o "$iface" -j ACCEPT 2>/dev/null || true
    ipt -C INPUT -i "$iface" -j ACCEPT 2>/dev/null || \
        ipt -I INPUT 1 -i "$iface" -j ACCEPT 2>/dev/null || true
}

em_fw_rule_del() {
    iface=$1
    count=0
    while [ "$count" -lt 6 ]; do
        ipt -D OUTPUT -o "$iface" -j ACCEPT 2>/dev/null || break
        count=$((count + 1))
    done
    count=0
    while [ "$count" -lt 6 ]; do
        ipt -D INPUT -i "$iface" -j ACCEPT 2>/dev/null || break
        count=$((count + 1))
    done
}

em_nat_up() {
    iface=$1
    [ -n "$iface" ] || return 0
    command -v iptables >/dev/null 2>&1 || return 0
    em_nat_rule_add "$iface"
    em_fw_rule_add "$iface"
}

em_nat_down() {
    iface=$1
    [ -n "$iface" ] || return 0
    command -v iptables >/dev/null 2>&1 || return 0
    em_nat_rule_del "$iface"
    em_fw_rule_del "$iface"
}

em_dns_jump_add() {
    l4=$1
    ipt -t nat -C OUTPUT -p "$l4" ! -d 127.0.0.0/8 --dport 53 -j "$DNS_CHAIN" 2>/dev/null && return 0
    ipt -t nat -I OUTPUT 1 -p "$l4" ! -d 127.0.0.0/8 --dport 53 -j "$DNS_CHAIN" 2>/dev/null || true
}

em_dns_jump_del() {
    l4=$1
    count=0
    while [ "$count" -lt 8 ]; do
        ipt -t nat -D OUTPUT -p "$l4" ! -d 127.0.0.0/8 --dport 53 -j "$DNS_CHAIN" 2>/dev/null || break
        count=$((count + 1))
    done
    count=0
    while [ "$count" -lt 8 ]; do
        ipt -t nat -D OUTPUT -p "$l4" --dport 53 -j "$DNS_CHAIN" 2>/dev/null || break
        count=$((count + 1))
    done
}

em_dns_chain_ok() {
    dns=$1
    [ "$(cat "$DNS_RECORD" 2>/dev/null)" = "$dns" ] || return 1
    ipt -t nat -C OUTPUT -p udp ! -d 127.0.0.0/8 --dport 53 -j "$DNS_CHAIN" 2>/dev/null || return 1
    ipt -t nat -C OUTPUT -p tcp ! -d 127.0.0.0/8 --dport 53 -j "$DNS_CHAIN" 2>/dev/null || return 1
    ipt -t nat -C "$DNS_CHAIN" -p udp --dport 53 -j DNAT --to-destination "$dns" 2>/dev/null || return 1
    ipt -t nat -C "$DNS_CHAIN" -p tcp --dport 53 -j DNAT --to-destination "$dns" 2>/dev/null || return 1
    return 0
}

em_dns_chain_up() {
    dns=$1
    [ -n "$dns" ] || return 0
    command -v iptables >/dev/null 2>&1 || return 0
    em_dns_chain_ok "$dns" && return 0
    ipt -t nat -N "$DNS_CHAIN" 2>/dev/null || true
    ipt -t nat -F "$DNS_CHAIN" 2>/dev/null || true
    ipt -t nat -A "$DNS_CHAIN" -p udp --dport 53 -j DNAT --to-destination "$dns" 2>/dev/null || true
    ipt -t nat -A "$DNS_CHAIN" -p tcp --dport 53 -j DNAT --to-destination "$dns" 2>/dev/null || true
    em_dns_jump_add udp
    em_dns_jump_add tcp
    printf '%s\n' "$dns" > "$DNS_RECORD" 2>/dev/null || true
}

em_dns_chain_down() {
    rm -f "$DNS_RECORD" 2>/dev/null || true
    command -v iptables >/dev/null 2>&1 || return 0
    em_dns_jump_del udp
    em_dns_jump_del tcp
    ipt -t nat -F "$DNS_CHAIN" 2>/dev/null || true
    ipt -t nat -X "$DNS_CHAIN" 2>/dev/null || true
    rm -f "$DNS_RECORD" 2>/dev/null || true
}

em_drop_dev_defaults() {
    dev=$1
    count=0
    while [ "$count" -lt 6 ]; do
        if ip route show default dev "$dev" table main 2>/dev/null | grep -q .; then
            ip route del default dev "$dev" table main 2>/dev/null || break
            count=$((count + 1))
        else
            break
        fi
    done
}

em_link_route_drop() {
    ldev=$1
    em_drop_dev_defaults "$ldev"
    ip route del default dev "$ldev" metric "$METRIC_LINK_OK" table main 2>/dev/null || true
    ip route del default dev "$ldev" metric "$METRIC_LINK_BAD" table main 2>/dev/null || true
}

em_wifi_working() {
    _ww_start=$(date +%s 2>/dev/null || echo 0)
    _ww_urls=$PROBE_URLS
    _ww_to=$PROBE_TIMEOUT
    set -- $PROBE_URLS
    PROBE_URLS=${1:-$EVOMOD_PROBE_ADDR}
    PROBE_TIMEOUT=1
    for entry in /sys/class/net/wlan* /sys/class/net/eth*; do
        if [ "$_ww_start" -gt 0 ]; then
            _ww_now=$(date +%s 2>/dev/null || echo 0)
            if [ "$_ww_now" -gt 0 ] && [ $((_ww_now - _ww_start)) -ge 2 ]; then break; fi
        fi
        [ -d "$entry" ] || continue
        cand=${entry##*/}
        [ "$cand" = "${ACTIVE_IF:-}" ] && continue
        case "$cand" in lo|vlan*|sit*|dummy*|tun*|rmnet*|p2p*|ifb*) continue ;; esac
        addr=$(em_ip_of "$cand")
        [ -n "$addr" ] || continue
        if em_internet_ok "$cand"; then
            PROBE_URLS=$_ww_urls
            PROBE_TIMEOUT=$_ww_to
            return 0
        fi
    done
    PROBE_URLS=$_ww_urls
    PROBE_TIMEOUT=$_ww_to
    return 1
}

em_apply_priority() {
    if em_wifi_working; then
        # Wi-Fi/Ethernet с интернетом приоритетнее: не подменяем main-default и DNS.
        # NAT/firewall на модемном интерфейсе оставляем: он не меняет приоритет,
        # но проверка доступности модема идёт через него независимо от Wi-Fi.
        [ -n "${ACTIVE_IF:-}" ] && em_drop_dev_defaults "$ACTIVE_IF"
        em_dns_chain_down
        setprop net.dns1 "" 2>/dev/null || true
        setprop net.dns2 "" 2>/dev/null || true
        [ -n "${ACTIVE_IF:-}" ] && em_nat_up "$ACTIVE_IF"
    else
        if [ -n "${ACTIVE_IF:-}" ] && [ -n "${ACTIVE_IP:-}" ]; then
            if ! em_route_install "$ACTIVE_IF" "$ACTIVE_GW" main "$METRIC_MODEM_MAIN"; then
                note "не удалось добавить default через $ACTIVE_IF"
                ST_BAD="не удалось добавить маршрут"
                return 1
            fi
        fi
        [ -n "${ACTIVE_IF:-}" ] && em_nat_up "$ACTIVE_IF"
        [ -n "${ST_DNS:-}" ] && em_dns_chain_up "$ST_DNS"
    fi
}

em_routes_apply() {
    dev=$1
    addr=$2
    gw=$3
    [ -n "$dev" ] && [ -n "$addr" ] || return 1
    if ! em_route_install "$dev" "$gw" "$ROUTE_TABLE" 15; then
        ST_BAD="не удалось добавить маршрут"
        return 1
    fi
    # Убираем прежние default этого интерфейса из main (например от DHCP-клиента).
    em_drop_dev_defaults "$dev"
    ip rule del pref "$PREF_FROM" 2>/dev/null || true
    ip rule del pref "$PREF_OIF" 2>/dev/null || true
    ACTIVE_IF=$dev
    ACTIVE_IP=$addr
    ACTIVE_GW=$gw
    if ! ip rule add pref "$PREF_FROM" from "$addr" table "$ROUTE_TABLE" 2>/dev/null; then
        note "ip rule from $addr не добавлено"
        ST_BAD="не удалось добавить правило маршрутизации"
        return 1
    fi
    if ! ip rule add pref "$PREF_OIF" oif "$dev" table "$ROUTE_TABLE" 2>/dev/null; then
        ip rule del pref "$PREF_FROM" 2>/dev/null || true
        note "ip rule oif $dev не добавлено"
        ST_BAD="не удалось добавить правило маршрутизации"
        return 1
    fi
    em_apply_priority
}

em_ppp_await_ip() {
    wait_limit=${EVOMOD_PPP_WAIT:-80}
    waited=0
    ACTIVE_IP=
    while :; do
        [ "${stop_flag:-0}" = "1" ] && return 1
        ppp_addr=$(em_ip_of ppp0)
        if [ -n "$ppp_addr" ]; then
            ACTIVE_IP=$ppp_addr
            return 0
        fi
        em_pppd_alive || return 1
        [ "$waited" -ge "$wait_limit" ] && return 1
        sleep 1
        waited=$((waited + 1))
    done
}

em_stop_pppd() {
    _pids=$(em_ps_wide_pid_args | awk -v opts="${PPP_OPTS:-}" -v at="${ST_ATPORT:-}" '
        $2 ~ /(^|\/)pppd$/ {
            if ((opts == "" && at == "") || (opts != "" && index($0, opts) > 0) || (at != "" && index($0, at) > 0)) print $1
        }')
    [ -n "$_pids" ] || return 0
    for _p in $_pids; do kill "$_p" 2>/dev/null || true; done
    _tries=0
    while [ "$_tries" -lt 10 ]; do
        _alive=
        for _p in $_pids; do [ -d "/proc/$_p" ] && _alive="$_alive $_p"; done
        [ -z "$_alive" ] && break
        sleep 0.2 2>/dev/null || sleep 1
        _tries=$((_tries + 1))
    done
    for _p in $_pids; do [ -d "/proc/$_p" ] && kill -9 "$_p" 2>/dev/null || true; done
}

em_net_down() {
    em_stop_pppd
    if [ -n "${WDM_NODE:-}" ] && command -v mbimcli >/dev/null 2>&1; then
        timeout 5 mbimcli -d "$WDM_NODE" --disconnect >/dev/null 2>&1 || true
    fi
    ip rule del pref "$PREF_FROM" 2>/dev/null || true
    ip rule del pref "$PREF_OIF" 2>/dev/null || true
    ip route flush table "$ROUTE_TABLE" 2>/dev/null || true
    if [ -n "${ACTIVE_IF:-}" ]; then
        em_drop_dev_defaults "$ACTIVE_IF"
        if [ -n "${ACTIVE_GW:-}" ]; then
            ip route del "$ACTIVE_GW/32" dev "$ACTIVE_IF" 2>/dev/null || true
        fi
        ip addr flush dev "$ACTIVE_IF" 2>/dev/null || true
    fi
    rm -f "$PPP_OPTS" 2>/dev/null || true
    if [ -n "${WDM_NODE:-}" ] && [ -n "${QMI_NET:-}" ] && command -v qmicli >/dev/null 2>&1; then
        timeout 5 qmicli -d "$WDM_NODE" --wds-stop-network="$QMI_NET" >/dev/null 2>&1 || true
    fi
    QMI_NET=
    em_dns_chain_down
    [ -n "${ACTIVE_IF:-}" ] && em_nat_down "$ACTIVE_IF"
    setprop net.dns1 "" 2>/dev/null || true
    setprop net.dns2 "" 2>/dev/null || true
    ACTIVE_IF=
    ACTIVE_IP=
    ACTIVE_GW=
    ACTIVE_DNS=
}

em_dhcp_fetch() {
    iface=$1
    raw=
    if command -v busybox >/dev/null 2>&1 && busybox --list 2>/dev/null | grep -qx udhcpc; then
        raw=$(timeout 12 busybox udhcpc -i "$iface" -q -n -f -t 3 -T 2 2>&1) || true
    elif command -v udhcpc >/dev/null 2>&1; then
        raw=$(timeout 12 udhcpc -i "$iface" -q -n -f -t 3 -T 2 2>&1) || true
    elif command -v dhclient >/dev/null 2>&1; then
        raw=$(timeout 12 dhclient -1 "$iface" 2>&1) || true
    fi
    addr=$(printf '%s\n' "$raw" | awk '/obtained from/ {for (i=1;i<=NF;i++) if ($i=="of" && $(i+1) ~ /^[0-9.]+$/) {print $(i+1); exit}}')
    [ -n "$addr" ] || addr=$(printf '%s\n' "$raw" | awk '/DHCPACK of/ {for (i=1;i<=NF;i++) if ($i=="of" && $(i+1) ~ /^[0-9.]+$/) {print $(i+1); exit}}')
    [ -n "$addr" ] || addr=$(em_ip_of "$iface")
    gw=$(printf '%s\n' "$raw" | awk '/obtained from/ {for (i=1;i<=NF;i++) if ($i=="from") {v=$(i+1); gsub(/[^0-9.]/, "", v); if (v != "") {print v; exit}}}')
    [ -n "$gw" ] || gw=$(printf '%s\n' "$raw" | awk '/DHCPACK of/ {for (i=1;i<=NF;i++) if ($i=="from") {v=$(i+1); gsub(/[^0-9.]/, "", v); if (v != "") {print v; exit}}}')
    [ -n "$gw" ] || gw=$(ip route show default dev "$iface" 2>/dev/null | awk '{for (i=1;i<=NF;i++) if ($i=="via") {print $(i+1); exit}}')
    if [ -n "$addr" ]; then
        printf '%s %s\n' "$addr" "$gw"
        return 0
    fi
    return 1
}

em_wait_carrier() {
    dev=$1
    limit=$2
    k=0
    while [ "$k" -lt "$limit" ]; do
        [ "${stop_flag:-0}" = "1" ] && return 1
        if [ -r "/sys/class/net/$dev/carrier" ] && [ "$(cat "/sys/class/net/$dev/carrier" 2>/dev/null)" = "1" ]; then
            return 0
        fi
        sleep 1
        k=$((k + 1))
    done
    return 1
}

em_xml_value() {
    xml_text=$1
    xml_tag=$2
    printf '%s' "$xml_text" | sed 's/></>\n</g' | awk -F'[<>]' -v tag="$xml_tag" '$2 == tag {print $3; exit}'
}

em_int_value() {
    printf '%s' "$1" | awk '{
        found=0;
        for (i=1; i<=NF; i++) {
            t=$i; gsub(/[()]/, "", t);
            if (t ~ /^-?[0-9]+(dBm|dB)$/) { sub(/[^0-9-].*/, "", t); print t; found=1; exit; }
            if (t ~ /^-?[0-9]+$/ && (i < NF) && ($(i+1) == "dBm" || $(i+1) == "dB")) { print t; found=1; exit; }
        }
        if (!found) {
            for (i=1; i<=NF; i++) {
                t=$i; gsub(/[()]/, "", t);
                if (t ~ /^-?[0-9]+$/) { print t; exit; }
            }
        }
    }'
}

em_rsrp_bars() {
    case "${1:-}" in ''|*[!0-9-]*) return 1 ;; esac
    awk -v v="$1" 'BEGIN {
        if (v !~ /^-?[0-9]+$/) exit 1
        v += 0
        if (v > 0 || v < -160) exit 1
        if (v >= -80) print 5; else if (v >= -90) print 4; else if (v >= -100) print 3;
        else if (v >= -110) print 2; else if (v >= -120) print 1; else print 0
    }' || return 1
}

em_rssi_bars() {
    case "${1:-}" in ''|*[!0-9-]*) return 1 ;; esac
    awk -v v="$1" 'BEGIN {
        if (v !~ /^-?[0-9]+$/) exit 1
        v += 0
        if (v > 0 || v < -120) exit 1
        if (v >= -65) print 5; else if (v >= -75) print 4; else if (v >= -85) print 3;
        else if (v >= -95) print 2; else if (v >= -105) print 1; else print 0
    }' || return 1
}

em_zte_web_signal() {
    _zs_gw=$1
    [ -n "$_zs_gw" ] || return 0
    [ "${USB_VENDOR:-}" = "19d2" ] || [ "${PROFILE_FAMILY:-}" = "zte" ] || return 0
    _zs_if=${ACTIVE_IF:-${ST_IFACE:-}}
    [ -n "$_zs_if" ] || return 0
    _zs=
    for _zs_try in 1 2; do
        _zs=$(em_zte_web_get "$_zs_if" "$_zs_gw" "signalbar,network_type,network_provider,lte_rsrp,rssi" 2 2>/dev/null || true)
        case "$_zs" in *'"signalbar"'*|*'"network_type"'*|*'"lte_rsrp"'*|*'"rssi"'*) break ;; esac
        [ "$_zs_try" = "1" ] || continue
        em_active_present || break
        sleep 0.3 2>/dev/null || true
    done
    case "$_zs" in *'"signalbar"'*|*'"network_type"'*|*'"lte_rsrp"'*|*'"rssi"'*) ;; *) return 0 ;; esac
    _zs_bars=$(em_json_str "$_zs" signalbar)
    _zs_nt=$(em_json_str "$_zs" network_type)
    _zs_op=$(em_json_str "$_zs" network_provider)
    case "$_zs_bars" in
        0|1|2|3|4|5) ST_BARS=$_zs_bars ;;
        *)
            _zs_rsrp=$(em_json_str "$_zs" lte_rsrp)
            _zs_rssi=$(em_json_str "$_zs" rssi)
            _zs_map=
            _zs_map=$(em_rsrp_bars "$_zs_rsrp" 2>/dev/null || true)
            [ -n "$_zs_map" ] || _zs_map=$(em_rssi_bars "$_zs_rssi" 2>/dev/null || true)
            [ -n "$_zs_map" ] && ST_BARS=$_zs_map ;;
    esac
    _zs_ntu=$(printf '%s' "$_zs_nt" | tr 'a-z' 'A-Z')
    case "$_zs_ntu" in
        '') ;;
        *"NO SERVICE"*) ST_REG=0; ST_TYPE=; ST_OPER=; ST_BARS=0 ;;
        *5G*|*NR*) ST_TYPE=5G; ST_REG=1 ;;
        *LTE*|*4G*) ST_TYPE=LTE; ST_REG=1 ;;
        *3G*|*UMTS*|*WCDMA*|*HSDPA*|*HSPA*) ST_TYPE=3G; ST_REG=1 ;;
        *2G*|*GSM*|*GPRS*|*EDGE*) ST_TYPE=2G; ST_REG=1 ;;
        *) ST_TYPE=$_zs_nt; ST_REG=1 ;;
    esac
    case "$_zs_op" in
        ''|*"no service"*|*"NO SERVICE"*) ;;
        *) ST_OPER=$_zs_op ;;
    esac
}

em_web_signal() {
    gw=$1
    bars=$ST_BARS
    kind=$ST_TYPE
    _ws_hilink=0
    case "${USB_VENDOR:-}" in 12d1) _ws_hilink=1 ;; esac
    [ "${PROFILE_FAMILY:-}" = "huawei" ] && _ws_hilink=1
    if [ "$_ws_hilink" = "1" ] && [ -n "$gw" ] && command -v curl >/dev/null 2>&1; then
        body=$(curl -sS --max-time 2 "http://$gw/api/device/signal" 2>/dev/null || true)
        case "$body" in
            *'<rssi>'*|*'<rsrp>'*|*'<mode>'*)
                rssi=$(em_int_value "$(em_xml_value "$body" rssi)")
                rsrp=$(em_int_value "$(em_xml_value "$body" rsrp)")
                mode=$(em_xml_value "$body" mode)
                mapped=
                mapped=$(em_rsrp_bars "$rsrp" 2>/dev/null || true)
                [ -n "$mapped" ] || mapped=$(em_rssi_bars "$rssi" 2>/dev/null || true)
                [ -n "$mapped" ] && bars=$mapped
                case "$mode" in
                    *LTE*|*4G*|*FDD*|*TDD*) kind=LTE ;;
                    *NR*|*5G*) kind=5G ;;
                    *UMTS*|*3G*|*WCDMA*|*HSDPA*) kind=3G ;;
                    *GSM*|*2G*|*GPRS*|*EDGE*) kind=2G ;;
                esac ;;
        esac
    fi
    ST_BARS=$bars
    ST_TYPE=$kind
    em_zte_web_signal "$gw"
}

em_web_hilink_info() {
    gw=$1
    _wh_hilink=0
    case "${USB_VENDOR:-}" in 12d1) _wh_hilink=1 ;; esac
    [ "${PROFILE_FAMILY:-}" = "huawei" ] && _wh_hilink=1
    [ "$_wh_hilink" = "1" ] || return 0
    command -v curl >/dev/null 2>&1 || return 0
    xml=$(curl -s --max-time 3 "http://$gw/api/device/information" 2>/dev/null || true)
    [ -n "$xml" ] || return 0
    sim=$(em_xml_value "$xml" SimStatus)
    case "$sim" in 1) ST_SIM=1 ;; 2|0) ST_SIM=0 ;; esac
    ntype=$(em_xml_value "$xml" CurrentNetworkType)
    case "$ntype" in
        19|9|101|29) ST_TYPE=LTE; ST_REG=1 ;;
        91|4|2) ST_TYPE=3G; ST_REG=1 ;;
        1|3|5|6|7|8|12) ST_TYPE=2G; ST_REG=1 ;;
        0) ST_REG=0 ;;
    esac
}

em_ipv4_ok() {
    _ipv=$1
    case "$_ipv" in ''|0.0.0.0|*[!0-9.]*|.*|*.) return 1 ;; esac
    _old_ifs=$IFS
    IFS=.
    set -- $_ipv
    IFS=$_old_ifs
    [ "$#" -eq 4 ] || return 1
    for _oct in "$@"; do
        case "$_oct" in ''|*[!0-9]*) return 1 ;; esac
        [ "${#_oct}" -le 3 ] || return 1
        [ "$_oct" -le 255 ] || return 1
    done
    return 0
}

em_json_str() {
    _js=$1
    _jk=$2
    printf '%s' "$_js" | sed -n 's/.*"'"$_jk"'":"\([^"]*\)".*/\1/p' | head -n 1
}

em_urlencode() {
    printf '%s' "$1" | LC_ALL=C awk '
        BEGIN {
            for (i = 0; i < 256; i++) {
                c = sprintf("%c", i)
                code[c] = i
                if (c ~ /[A-Za-z0-9_.~-]/) safe[c] = 1
            }
        }
        {
            s = $0
            for (i = 1; i <= length(s); i++) {
                c = substr(s, i, 1)
                if (safe[c]) printf "%s", c
                else printf "%%%02X", code[c]
            }
        }'
}

em_zte_web_get() {
    _zw_if=$1
    _zw_gw=$2
    _zw_cmd=$3
    _zw_timeout=${4:-5}
    command -v curl >/dev/null 2>&1 || return 1
    curl -fsS --max-time "$_zw_timeout" --interface "$_zw_if" \
        -H "Host: $_zw_gw" -H "Referer: http://$_zw_gw/" \
        -H "X-Requested-With: XMLHttpRequest" \
        "http://$_zw_gw/goform/goform_get_cmd_process?isTest=false&cmd=$_zw_cmd&multi_data=1" 2>/dev/null
}

em_zte_web_post() {
    _zw_if=$1
    _zw_gw=$2
    _zw_file=$3
    command -v curl >/dev/null 2>&1 || return 1
    curl -fsS --max-time 8 --interface "$_zw_if" \
        -H "Host: $_zw_gw" -H "Referer: http://$_zw_gw/" \
        -H "X-Requested-With: XMLHttpRequest" \
        -H "Content-Type: application/x-www-form-urlencoded" \
        --data-binary "@$_zw_file" \
        "http://$_zw_gw/goform/goform_set_cmd_process" 2>/dev/null
}

em_zte_web_post_form() {
    _zf_if=$1
    _zf_gw=$2
    _zf_form=$3
    _zf_file=$(mktemp "$PRIV_DIR/.zte-web.XXXXXX" 2>/dev/null || true)
    [ -n "$_zf_file" ] || return 1
    ( umask 077; printf '%s' "$_zf_form" > "$_zf_file" ) || { rm -f "$_zf_file"; return 1; }
    em_zte_web_post "$_zf_if" "$_zf_gw" "$_zf_file"
    _zf_rc=$?
    rm -f "$_zf_file" 2>/dev/null || true
    return "$_zf_rc"
}

em_zte_web_apn_body() {
    _zb_out=$1
    _zb_action=$2
    _zb_idx=$3
    _zb_profile=$4
    _zb_apn=$5
    _zb_user=$6
    _zb_pass=$7
    _zb_auth=$8
    _zb_dial=$9
    _zb_setdef=${10:-0}
    {
        printf 'isTest=false&goformId=APN_PROC&apn_action=%s' "$(em_urlencode "$_zb_action")"
        printf '&apn_mode=manual&index=%s' "$(em_urlencode "$_zb_idx")"
        printf '&profile_name=%s' "$(em_urlencode "$_zb_profile")"
        printf '&wan_apn=%s' "$(em_urlencode "$_zb_apn")"
        printf '&dns_mode=auto&prefer_dns_manual=&w_standby_dns_manual='
        printf '&ppp_auth_mode=%s' "$(em_urlencode "$_zb_auth")"
        printf '&ppp_username=%s' "$(em_urlencode "$_zb_user")"
        printf '&ppp_passwd=%s' "$(em_urlencode "$_zb_pass")"
        printf '&wan_dial=%s' "$(em_urlencode "$_zb_dial")"
        printf '&apn_select=manual&pdp_type=PPP&pdp_select=auto&pdp_addr='
        [ "$_zb_setdef" = "1" ] && printf '&set_default_flag=1'
    } > "$_zb_out"
}

em_zte_web_apn_body_ex() {
    _ze_out=$1
    _ze_action=$2
    _ze_idx=$3
    _ze_profile=$4
    _ze_apn=$5
    _ze_user=$6
    _ze_pass=$7
    _ze_auth=$8
    _ze_dial=$9
    _ze_pdp=${10:-IP}
    if [ "$_ze_action" = "set_default" ]; then
        printf 'isTest=false&goformId=APN_PROC_EX&apn_action=set_default&set_default_flag=1&pdp_type=%s&index=%s&apn_mode=manual' \
            "$(em_urlencode "$_ze_pdp")" "$(em_urlencode "$_ze_idx")" > "$_ze_out"
        return 0
    fi
    {
        printf 'isTest=false&goformId=APN_PROC_EX&apn_action=save&apn_mode=manual'
        printf '&profile_name=%s' "$(em_urlencode "$_ze_profile")"
        printf '&wan_dial=%s' "$(em_urlencode "$_ze_dial")"
        printf '&apn_select=manual&pdp_type=%s&pdp_select=auto&pdp_addr=' "$(em_urlencode "$_ze_pdp")"
        printf '&index=%s' "$(em_urlencode "$_ze_idx")"
        printf '&wan_apn=%s' "$(em_urlencode "$_ze_apn")"
        printf '&ppp_auth_mode=%s' "$(em_urlencode "$_ze_auth")"
        printf '&ppp_username=%s' "$(em_urlencode "$_ze_user")"
        printf '&ppp_passwd=%s' "$(em_urlencode "$_ze_pass")"
        printf '&dns_mode=auto&prefer_dns_manual=&standby_dns_manual='
    } > "$_ze_out"
}

em_zte_mf833_web_apn() {
    _za_if=$1
    _za_gw=${2:-}
    ZTE_WEB_ERR=
    [ -n "$_za_if" ] && [ -n "$_za_gw" ] || return 0
    [ "${USB_VENDOR:-}" = "19d2" ] && [ "${USB_PRODUCT:-}" = "1405" ] || return 0
    [ "$_za_gw" = "192.168.0.1" ] || return 0
    command -v curl >/dev/null 2>&1 || return 0
    if [ "$CFG_APN_MODE" != "manual" ]; then
        note "ZTE web APN: APN не задан вручную, пропуск"
        return 0
    fi
    if [ -z "$CFG_APN" ]; then
        ZTE_WEB_ERR="APN не задан"
        note "ZTE web APN: $ZTE_WEB_ERR"
        return 1
    fi
    rm -f "$PRIV_DIR"/.zte-apn.* "$PRIV_DIR"/.zte-web.* 2>/dev/null || true
    _za_json=$(em_zte_web_get "$_za_if" "$_za_gw" "model_name,wan_apn,apn_mode,pdp_type,ipv6_pdp_type,m_profile_name,profile_name,index,Current_index,ppp_status,wan_ipaddr,ppp_auth_mode,ppp_username") || _za_json=
    if [ -z "$_za_json" ]; then
        ZTE_WEB_ERR="web-интерфейс недоступен"
        note "ZTE web APN: $ZTE_WEB_ERR"
        return 1
    fi
    _za_model=$(em_json_str "$_za_json" model_name)
    if [ -z "$_za_model" ]; then
        ZTE_WEB_ERR="не удалось определить модель модема"
        note "ZTE web APN: $ZTE_WEB_ERR"
        return 1
    fi
    case "$_za_model" in
        *MF833*) ;;
        *) return 0 ;;
    esac
    if printf '%s' "$_za_json" | grep -q '"ipv6_pdp_type"'; then
        _za_use_ex=1
    else
        _za_use_ex=0
    fi
    _za_wan_apn=$(em_json_str "$_za_json" wan_apn)
    _za_apn_mode=$(em_json_str "$_za_json" apn_mode)
    _za_profile=$(em_json_str "$_za_json" m_profile_name)
    [ -n "$_za_profile" ] || _za_profile=$(em_json_str "$_za_json" profile_name)
    [ -n "$_za_profile" ] || _za_profile=Default
    _za_idx=$(em_json_str "$_za_json" Current_index)
    case "$_za_idx" in ''|*[!0-9]*) _za_idx=$(em_json_str "$_za_json" index) ;; esac
    case "$_za_idx" in ''|*[!0-9]*) _za_idx=0 ;; esac
    _za_status=$(em_json_str "$_za_json" ppp_status)
    _za_ip=$(em_json_str "$_za_json" wan_ipaddr)
    _za_cur_auth=$(em_json_str "$_za_json" ppp_auth_mode)
    _za_cur_user=$(em_json_str "$_za_json" ppp_username)
    _za_pdp=$(em_json_str "$_za_json" pdp_type)
    case "$_za_pdp" in IP) ;; *) _za_pdp=IP ;; esac
    _za_auth=none
    if [ -n "$CFG_USER" ] || [ -n "$CFG_PASS" ]; then _za_auth=pap; fi
    _za_sig=$(printf '%s\n' "$CFG_APN" "$CFG_USER" "$CFG_PASS" "$_za_auth" "$CFG_DIAL" "$_za_profile" "$_za_idx" "$_za_use_ex" "$_za_pdp" | sha256sum 2>/dev/null | awk '{print $1}')
    _za_sig_old=$(cat "$PRIV_DIR/zte-web-apn.sig" 2>/dev/null || true)
    _za_need_save=0
    [ "$_za_wan_apn" = "$CFG_APN" ] || _za_need_save=1
    [ "$_za_apn_mode" = "manual" ] || _za_need_save=1
    [ "$_za_cur_auth" = "$_za_auth" ] || _za_need_save=1
    [ "$_za_cur_user" = "$CFG_USER" ] || _za_need_save=1
    if [ -n "$_za_sig" ] && [ "$_za_sig" != "$_za_sig_old" ]; then _za_need_save=1; fi
    if [ "$_za_status" = "ppp_connected" ] && em_ipv4_ok "$_za_ip" && [ "$_za_need_save" = "0" ]; then
        return 0
    fi
    if [ "$_za_need_save" = "1" ]; then
        if [ "$_za_status" = "ppp_connected" ]; then
            em_zte_web_post_form "$_za_if" "$_za_gw" "isTest=false&notCallback=true&goformId=DISCONNECT_NETWORK" >/dev/null 2>&1 || true
            _za_disc=0
            _za_w=0
            while [ "$_za_w" -lt 6 ]; do
                [ "${stop_flag:-0}" = "1" ] && return 1
                _za_sj=$(em_zte_web_get "$_za_if" "$_za_gw" "ppp_status" 2>/dev/null || true)
                if [ "$(em_json_str "$_za_sj" ppp_status)" = "ppp_disconnected" ]; then
                    _za_disc=1
                    break
                fi
                sleep 1
                _za_w=$((_za_w + 1))
            done
            if [ "$_za_disc" != "1" ]; then
                ZTE_WEB_ERR="не удалось отключить PPP перед сменой APN"
                note "ZTE web APN: $ZTE_WEB_ERR"
                return 1
            fi
        fi
        _za_body=$(mktemp "$PRIV_DIR/.zte-apn.XXXXXX" 2>/dev/null || true)
        if [ -z "$_za_body" ]; then
            ZTE_WEB_ERR="нет временного файла"
            note "ZTE web APN: $ZTE_WEB_ERR"
            return 1
        fi
        if [ "$_za_use_ex" = "1" ]; then
            ( umask 077; em_zte_web_apn_body_ex "$_za_body" "save" "$_za_idx" "$_za_profile" "$CFG_APN" "$CFG_USER" "$CFG_PASS" "$_za_auth" "$CFG_DIAL" "$_za_pdp" )
        else
            ( umask 077; em_zte_web_apn_body "$_za_body" "save" "$_za_idx" "$_za_profile" "$CFG_APN" "$CFG_USER" "$CFG_PASS" "$_za_auth" "$CFG_DIAL" 0 )
        fi
        _za_resp=$(em_zte_web_post "$_za_if" "$_za_gw" "$_za_body" 2>/dev/null || true)
        if ! printf '%s' "$_za_resp" | grep -q '"result":"success"'; then
            rm -f "$_za_body" 2>/dev/null || true
            ZTE_WEB_ERR="не удалось сохранить APN"
            note "ZTE web APN: $ZTE_WEB_ERR"
            return 1
        fi
        if [ "$_za_use_ex" = "1" ]; then
            ( umask 077; em_zte_web_apn_body_ex "$_za_body" "set_default" "$_za_idx" "$_za_profile" "$CFG_APN" "$CFG_USER" "$CFG_PASS" "$_za_auth" "$CFG_DIAL" "$_za_pdp" )
        else
            ( umask 077; em_zte_web_apn_body "$_za_body" "set_default" "$_za_idx" "$_za_profile" "$CFG_APN" "$CFG_USER" "$CFG_PASS" "$_za_auth" "$CFG_DIAL" 1 )
        fi
        _za_resp=$(em_zte_web_post "$_za_if" "$_za_gw" "$_za_body" 2>/dev/null || true)
        rm -f "$_za_body" 2>/dev/null || true
        if ! printf '%s' "$_za_resp" | grep -q '"result":"success"'; then
            ZTE_WEB_ERR="не удалось применить APN"
            note "ZTE web APN: $ZTE_WEB_ERR"
            return 1
        fi
        if [ -n "$_za_sig" ]; then
            ( umask 077; printf '%s\n' "$_za_sig" > "$PRIV_DIR/zte-web-apn.sig" ) 2>/dev/null || true
        fi
        note "ZTE web APN: применён"
    fi
    em_zte_web_post_form "$_za_if" "$_za_gw" "isTest=false&goformId=SET_CONNECTION_MODE&ConnectionMode=auto_dial" >/dev/null 2>&1 || true
    em_zte_web_post_form "$_za_if" "$_za_gw" "isTest=false&notCallback=true&goformId=CONNECT_NETWORK" >/dev/null 2>&1 || true
    _za_w=0
    while [ "$_za_w" -lt 20 ]; do
        [ "${stop_flag:-0}" = "1" ] && return 1
        _za_sj=$(em_zte_web_get "$_za_if" "$_za_gw" "ppp_status,wan_ipaddr" 2>/dev/null || true)
        _za_ps=$(em_json_str "$_za_sj" ppp_status)
        _za_pip=$(em_json_str "$_za_sj" wan_ipaddr)
        if [ "$_za_ps" = "ppp_connected" ] && em_ipv4_ok "$_za_pip"; then
            note "ZTE web APN: PPP поднят ($_za_pip)"
            return 0
        fi
        sleep 1
        _za_w=$((_za_w + 1))
    done
    ZTE_WEB_ERR="PPP не поднялся после настройки APN"
    note "ZTE web APN: $ZTE_WEB_ERR"
    return 1
}

em_up_net() {
    ACTIVE_IF=$NET_NAME
    [ -n "$ACTIVE_IF" ] || return 1
    ST_STAGE=dhcp
    ip link set "$ACTIVE_IF" up 2>/dev/null || true
    lease=
    if em_wait_carrier "$ACTIVE_IF" 18; then
        [ "${stop_flag:-0}" = "1" ] && return 1
        lease=$(em_dhcp_fetch "$ACTIVE_IF")
        [ "${stop_flag:-0}" = "1" ] && return 1
    else
        [ "${stop_flag:-0}" = "1" ] && return 1
        note "нет carrier на $ACTIVE_IF"
    fi
    ACTIVE_IP=$(printf '%s\n' "$lease" | awk '{print $1; exit}')
    ACTIVE_GW=$(printf '%s\n' "$lease" | awk '{print $2; exit}')
    dhcp_addr=$(em_ip_of "$ACTIVE_IF")
    cidr=$(ip -o -4 addr show dev "$ACTIVE_IF" 2>/dev/null | awk '{print $4; exit}')
    prefix=${cidr#*/}
    case "$prefix" in ''|*[!0-9]*) prefix=24 ;; esac
    fallback_used=0
    _fb_ip=${EVOMOD_FALLBACK_IP:-}
    _fb_gw=${EVOMOD_FALLBACK_GW:-}
    case "${USB_VENDOR:-}:${USB_PRODUCT:-}" in
        19d2:1405) _fb_def_ip=192.168.0.100; _fb_def_gw=192.168.0.1 ;;
        *) _fb_def_ip=192.168.8.100; _fb_def_gw=192.168.8.1 ;;
    esac
    _fb_ip=${_fb_ip:-$_fb_def_ip}
    _fb_gw=${_fb_gw:-$_fb_def_gw}
    if [ -z "$ACTIVE_IP" ]; then
        ACTIVE_IP=$_fb_ip
        ACTIVE_GW=$_fb_gw
        prefix=24
        fallback_used=1
        note "DHCP не ответил на $ACTIVE_IF, применён адрес по умолчанию"
    fi
    if [ -z "$ACTIVE_GW" ]; then
        if [ "$fallback_used" = "1" ]; then
            ACTIVE_GW=$_fb_gw
        else
            em_drop_dev_defaults "$ACTIVE_IF"
            ip addr flush dev "$ACTIVE_IF" 2>/dev/null || true
            ACTIVE_IP=
            ACTIVE_GW=
            ACTIVE_DNS=
            ST_STAGE=dhcp
            ST_BAD="DHCP не выдал шлюз"
            ACTIVE_IF=
            return 1
        fi
    fi
    if [ "$dhcp_addr" != "$ACTIVE_IP" ]; then
        ip addr flush dev "$ACTIVE_IF" 2>/dev/null || true
        ip addr add "$ACTIVE_IP/$prefix" dev "$ACTIVE_IF" 2>/dev/null || true
    fi
    ip link set dev "$ACTIVE_IF" mtu "${EVOMOD_MTU:-1400}" 2>/dev/null || true
    ACTIVE_DNS=$ACTIVE_GW
    ST_IFACE=$ACTIVE_IF
    ST_ADDR=$ACTIVE_IP
    ST_GW=$ACTIVE_GW
    ST_DNS=$ACTIVE_DNS
    ST_REG=1
    ST_SIM=1
    ST_STAGE=check
    ST_BAD=
    em_web_signal "$ACTIVE_GW"
    em_web_hilink_info "$ACTIVE_GW"
    if ! em_routes_apply "$ACTIVE_IF" "$ACTIVE_IP" "$ACTIVE_GW"; then
        em_net_down
        ST_IFACE=
        ST_ADDR=
        ST_GW=
        ST_DNS=
        ST_STAGE=check
        ST_BAD="ошибка маршрутизации"
        return 1
    fi
    setprop net.dns1 "$ACTIVE_DNS" 2>/dev/null || true
    ZTE_WEB_ERR=
    em_zte_mf833_web_apn "$ACTIVE_IF" "$ACTIVE_GW" || true
    state_store
    if em_internet_retry "$ACTIVE_IF" 3; then
        ST_STAGE=connected
        note "сеть поднята: $ACTIVE_IF $ACTIVE_IP"
        return 0
    fi
    em_net_down
    ACTIVE_IF=
    ST_IFACE=
    ST_ADDR=
    ST_GW=
    ST_DNS=
    ST_STAGE=check
    if [ -n "$ZTE_WEB_ERR" ]; then
        ST_BAD="проверка интернета не прошла: $ZTE_WEB_ERR"
    else
        ST_BAD="проверка интернета не прошла"
    fi
    return 1
}

em_csq_bars() {
    value=$1
    case "$value" in ''|*[!0-9]*) printf '0'; return ;; esac
    # 99 — «неизвестно»; ZXIC/часть прошивок отдают вне диапазона 0..31
    # (например +CSQ: 148,99,...) — трактуем как неизвестный уровень, не 5 полос.
    if [ "$value" -eq 99 ] || [ "$value" -gt 31 ]; then printf '0'; return; fi
    if [ "$value" -le 1 ]; then printf '0'
    elif [ "$value" -le 9 ]; then printf '1'
    elif [ "$value" -le 14 ]; then printf '2'
    elif [ "$value" -le 19 ]; then printf '3'
    elif [ "$value" -le 24 ]; then printf '4'
    else printf '5'
    fi
}

em_net_kind_act() {
    act=$1
    case "$act" in
        0|1) printf '2G' ;;
        2|3|4|5|6) printf '3G' ;;
        7|8|9|10|11|12) printf 'LTE' ;;
        13|14|15) printf '5G' ;;
        *) printf '' ;;
    esac
}

em_up_ppp() {
    if ! em_lock; then ST_STAGE=at-port; ST_BAD="AT-порт занят"; return 1; fi
    if ! em_locate_at ppp; then em_unlock; ST_STAGE=at-port; ST_BAD="AT-порт не отвечает"; return 1; fi
    ST_ATPORT=$AT_PORT
    ST_STAGE=sim
    state_store
    main_reply=$(em_at_run "$AT_PORT" 1 'AT+CPIN?' 'AT+CREG?' 'AT+CGREG?' 'AT+CEREG?' 'AT+CSQ' 'AT+COPS?' 2>/dev/null || true)
    pin_upper=$(printf '%s' "$main_reply" | tr 'a-z' 'A-Z')
    case "$pin_upper" in
        *READY*) ST_SIM=1 ;;
        *"SIM PIN"*) em_unlock; ST_SIM=0; ST_REG=0; ST_BAD="модем запросил PIN-код SIM"; state_store; return 1 ;;
        *) em_unlock; ST_SIM=0; ST_REG=0; ST_BAD="SIM-карта не готова"; state_store; return 1 ;;
    esac
    ST_STAGE=registration
    reg_ok=0
    if printf '%s\n' "$main_reply" | grep -Eiq '^\+C(E|G)?REG: *([0-9]+ *, *)?(1|5)'; then
        reg_ok=1
    fi
    ST_REG=$reg_ok
    csq_val=$(printf '%s\n' "$main_reply" | awk -F'[:,]' '/^\+CSQ:/ {gsub(/ /, "", $2); print $2; exit}')
    ST_BARS=$(em_csq_bars "$csq_val")
    ST_OPER=$(printf '%s\n' "$main_reply" | awk -F'"' '/^\+COPS:/ {print $2; exit}')
    act_val=$(printf '%s\n' "$main_reply" | awk -F',' '/^\+COPS:/ {v=$4; gsub(/[^0-9]/, "", v); print v; exit}')
    ST_TYPE=$(em_net_kind_act "$act_val")
    state_store
    if [ "$ST_REG" != "1" ]; then
        em_unlock
        ST_STAGE=registration
        ST_BAD="нет регистрации в сети"
        return 1
    fi
    ST_BAD=
    ST_STAGE=dial
    state_store
    if ! command -v pppd >/dev/null 2>&1; then
        em_unlock
        ST_STAGE=ppp
        ST_BAD="pppd отсутствует"
        return 1
    fi
    if [ "$CFG_APN_MODE" = "auto" ]; then
        ctx_reply=$(em_at_run "$AT_PORT" 1 'AT+CGCONTRDP=1' 'AT+CGNAPN' 'AT+CGDCONT?' 2>/dev/null || true)
        auto_apn=$(printf '%s\n' "$ctx_reply" | awk -F'"' '/^\+CGNAPN:/ {print $2; exit}')
        [ -n "$auto_apn" ] || auto_apn=$(printf '%s\n' "$ctx_reply" | awk -F'"' '/^\+CGCONTRDP:/ {print $2; exit}')
        [ -n "$auto_apn" ] || auto_apn=$(printf '%s\n' "$ctx_reply" | awk -F'"' '/^\+CGDCONT:/ {print $4; exit}')
        [ -n "$auto_apn" ] && CFG_APN=$auto_apn
    else
        ctx_reply=$(em_at_run "$AT_PORT" 1 'AT+CGCONTRDP=1' 2>/dev/null || true)
    fi
    dns_hint=$ctx_reply
    em_unlock
    _ppp_dev=${PPP_PORT:-$AT_PORT}
    if em_port_busy "$_ppp_dev"; then
        em_stop_pppd
        sleep 1
    fi
    : > "$PPP_TRACE" 2>/dev/null || true
    (
        umask 077
        {
            printf 'connect %s\n' "$APP_DIR/evo-modem-dial.sh"
            printf 'nodetach\nnodefaultroute\nnoauth\nnoipdefault\nlocal\n'
            printf 'novj\nnovjccomp\nipcp-accept-local\nipcp-accept-remote\n'
            printf 'mtu 1420\nmru 1420\nlcp-echo-interval 20\nlcp-echo-failure 5\n'
            printf 'logfile %s\n' "$PPP_TRACE"
            if [ -n "$CFG_USER" ] || [ -n "$CFG_PASS" ]; then
                _eu=$(printf '%s' "$CFG_USER" | sed 's/\\/\\\\/g; s/"/\\"/g')
                _ep=$(printf '%s' "$CFG_PASS" | sed 's/\\/\\\\/g; s/"/\\"/g')
                printf 'user "%s"\npassword "%s"\n' "$_eu" "$_ep"
            fi
        } > "$PPP_OPTS" 2>/dev/null || true
        chmod 600 "$PPP_OPTS" 2>/dev/null || true
    )
    EVODECK_APN="$CFG_APN" EVODECK_DIALED="$CFG_DIAL" \
        setsid pppd file "$PPP_OPTS" "$_ppp_dev" 115200 </dev/null >/dev/null 2>&1 &
    note "pppd запущен на $_ppp_dev"
    if ! em_ppp_await_ip; then
        em_stop_pppd
        rm -f "$PPP_OPTS" 2>/dev/null || true
        if [ -r "$PPP_TRACE" ]; then
            _pf_tail=$(tail -n 80 "$PPP_TRACE" 2>/dev/null | diag_clean | cut -c1-300 | tr '\n' '|')
            diag_append "$PPP_FAIL_PATH" "vid=${USB_VENDOR:-} pid=${USB_PRODUCT:-} model=${MODEM_MODEL:-} at_port=$AT_PORT apn_mode=${CFG_APN_MODE:-} kind=${CFG_KIND:-} trace=$_pf_tail"
        fi
        if [ "${DIAL_RESET_DONE:-0}" = "0" ] && em_profile_has_quirk soft-reset-on-dial-fail &&
            grep -q 'status = 0x16' "$PPP_TRACE" 2>/dev/null; then
            # E1550 после обрыва/неудачных дозвонов отвечает NO CARRIER на ATD до
            # мягкого сброса; один раз пробуем CFUN=1,1 и даём USB перечислиться.
            _sr_out=$(em_at_run "$AT_PORT" 2 'AT+CFUN=1,1' 2>/dev/null || true)
            _sr_up=$(printf '%s' "$_sr_out" | tr 'a-z' 'A-Z')
            case "$_sr_up" in
                *OK*)
                    DIAL_RESET_DONE=1
                    note "дозвон без CONNECT — мягкий сброс модема"
                    rm -f "$PORT_CACHE" 2>/dev/null || true
                    sleep 2 ;;
            esac
        fi
        ST_STAGE=dial
        ST_BAD="интерфейс ppp0 не появился"
        return 1
    fi
    ACTIVE_IF=ppp0
    ACTIVE_GW=
    ACTIVE_DNS=$(printf '%s\n' "$dns_hint" | awk -F',' '/^\+CGCONTRDP:/ {v=$6; gsub(/["\r ]/, "", v); print v; exit}')
    case "$ACTIVE_DNS" in *[!0-9.]*|'') ACTIVE_DNS=$PROBE_ADDR ;; esac
    ST_IFACE=ppp0
    ST_ADDR=$ACTIVE_IP
    ST_GW=
    ST_DNS=$ACTIVE_DNS
    ST_STAGE=check
    ST_BAD=
    if ! em_routes_apply ppp0 "$ACTIVE_IP" ""; then
        em_net_down
        ST_IFACE=
        ST_ADDR=
        ST_GW=
        ST_DNS=
        ST_STAGE=dial
        ST_BAD="ошибка маршрутизации"
        return 1
    fi
    setprop net.dns1 "$ACTIVE_DNS" 2>/dev/null || true
    state_store
    if em_internet_retry ppp0 3; then
        ST_STAGE=connected
        DIAL_RESET_DONE=0
        note "ppp0 поднят: $ACTIVE_IP"
        return 0
    fi
    em_net_down
    ST_IFACE=
    ST_ADDR=
    ST_GW=
    ST_DNS=
    ST_STAGE=dial
    ST_BAD="нет выхода в интернет через ppp0"
    return 1
}

em_mbim_up() {
    ST_STAGE=mbim
    [ -n "$WDM_NODE" ] || { ST_BAD="нет устройства cdc-wdm"; return 1; }
    if [ -n "$CFG_USER" ] || [ -n "$CFG_PASS" ]; then
        ST_BAD="MBIM: логин/пароль APN не поддерживаются этим способом"
        return 1
    fi
    command -v mbimcli >/dev/null 2>&1 || { ST_BAD="mbimcli не установлен"; return 1; }
    ST_STAGE=mbim
    connect_out=$(timeout 15 mbimcli -d "$WDM_NODE" --connect="$CFG_APN" 2>&1) || { ST_BAD=$(printf '%s' "$connect_out" | tail -1); return 1; }
    cfg_out=$(timeout 15 mbimcli -d "$WDM_NODE" --query-ip-configuration 2>&1 || true)
    addr=$(printf '%s\n' "$cfg_out" | awk -F: '/IP address/ {gsub(/ /, "", $2); print $2; exit}')
    gw=$(printf '%s\n' "$cfg_out" | awk -F: '/Gateway/ {gsub(/ /, "", $2); print $2; exit}')
    dns=$(printf '%s\n' "$cfg_out" | awk -F: '/DNS server/ {gsub(/ /, "", $2); print $2; exit}')
    mask=$(printf '%s\n' "$cfg_out" | awk -F: '/Subnet mask/ {gsub(/ /, "", $2); print $2; exit}')
    prefix=32
    case "$mask" in
        *.*.*.*)
            bits=0
            for octet in $(printf '%s' "$mask" | tr '.' ' '); do
                case "$octet" in
                    255) bits=$((bits + 8)) ;;
                    254) bits=$((bits + 7)) ;;
                    252) bits=$((bits + 6)) ;;
                    248) bits=$((bits + 5)) ;;
                    240) bits=$((bits + 4)) ;;
                    224) bits=$((bits + 3)) ;;
                    192) bits=$((bits + 2)) ;;
                    128) bits=$((bits + 1)) ;;
                esac
            done
            [ "$bits" -gt 0 ] && prefix=$bits ;;
    esac
    if [ -z "$addr" ]; then
        timeout 5 mbimcli -d "$WDM_NODE" --disconnect >/dev/null 2>&1 || true
        ST_BAD="MBIM не выдал IP"
        return 1
    fi
    ACTIVE_IF=${NET_NAME:-wwan0}
    ip link set "$ACTIVE_IF" up 2>/dev/null || true
    ip addr replace "$addr/$prefix" dev "$ACTIVE_IF" 2>/dev/null || true
    [ -n "$gw" ] && ip route replace "$gw/32" dev "$ACTIVE_IF" 2>/dev/null || true
    ip link set dev "$ACTIVE_IF" mtu "${EVOMOD_MTU:-1400}" 2>/dev/null || true
    ACTIVE_IP=$addr
    ACTIVE_GW=$gw
    ACTIVE_DNS=${dns:-${gw:-$PROBE_ADDR}}
    ST_IFACE=$ACTIVE_IF
    ST_ADDR=$ACTIVE_IP
    ST_GW=$ACTIVE_GW
    ST_DNS=$ACTIVE_DNS
    ST_REG=1
    ST_SIM=1
    ST_STAGE=check
    ST_BAD=
    em_wait_carrier "$ACTIVE_IF" 5 || true
    if [ "${stop_flag:-0}" = "1" ]; then
        em_net_down
        ACTIVE_IF=; ACTIVE_IP=; ACTIVE_GW=; ACTIVE_DNS=
        ST_IFACE=; ST_ADDR=; ST_GW=; ST_DNS=; ST_STAGE=search
        return 1
    fi
    if ! em_routes_apply "$ACTIVE_IF" "$ACTIVE_IP" "$ACTIVE_GW"; then
        em_net_down
        ST_IFACE=
        ST_ADDR=
        ST_GW=
        ST_DNS=
        ST_STAGE=mbim
        ST_BAD="ошибка маршрутизации"
        return 1
    fi
    setprop net.dns1 "$ACTIVE_DNS" 2>/dev/null || true
    state_store
    if em_internet_retry "$ACTIVE_IF" 3; then
        ST_STAGE=connected
        note "MBIM поднят: $ACTIVE_IP"
        return 0
    fi
    em_net_down
    ST_IFACE=
    ST_ADDR=
    ST_GW=
    ST_DNS=
    ST_STAGE=mbim
    ST_BAD="MBIM: интернет недоступен"
    return 1
}

em_qmi_up() {
    ST_STAGE=qmi
    [ -n "$WDM_NODE" ] || { ST_BAD="нет устройства cdc-wdm"; return 1; }
    if [ -n "$CFG_USER" ] || [ -n "$CFG_PASS" ]; then
        ST_BAD="QMI: логин/пароль APN не поддерживаются этим способом"
        return 1
    fi
    command -v qmicli >/dev/null 2>&1 || { ST_BAD="qmicli не установлен"; return 1; }
    ST_STAGE=qmi
    start_out=$(timeout 15 qmicli -d "$WDM_NODE" --wds-start-network="apn=$CFG_APN" --client-no-release-cid 2>&1) || { ST_BAD=$(printf '%s' "$start_out" | tail -1); return 1; }
    QMI_NET=$(printf '%s' "$start_out" | awk -F: '/CID/ {print $2; exit}' | tr -cd '0-9')
    state_store
    cfg_out=$(timeout 15 qmicli -d "$WDM_NODE" --wds-get-current-settings 2>&1 || true)
    addr=$(printf '%s\n' "$cfg_out" | awk -F: '/IPv4 address/ {gsub(/ /, "", $2); print $2; exit}')
    gw=$(printf '%s\n' "$cfg_out" | awk -F: '/IPv4 gateway/ {gsub(/ /, "", $2); print $2; exit}')
    dns=$(printf '%s\n' "$cfg_out" | awk -F: '/IPv4 DNS/ {gsub(/ /, "", $2); print $2; exit}')
    if [ -z "$addr" ]; then
        if [ -n "$QMI_NET" ]; then
            timeout 5 qmicli -d "$WDM_NODE" --wds-stop-network="$QMI_NET" >/dev/null 2>&1 || true
        fi
        QMI_NET=
        ST_BAD="QMI не выдал IP"
        return 1
    fi
    ACTIVE_IF=${NET_NAME:-wwan0}
    ip link set "$ACTIVE_IF" up 2>/dev/null || true
    ip addr replace "$addr/32" dev "$ACTIVE_IF" 2>/dev/null || true
    [ -n "$gw" ] && ip route replace "$gw/32" dev "$ACTIVE_IF" 2>/dev/null || true
    ip link set dev "$ACTIVE_IF" mtu "${EVOMOD_MTU:-1400}" 2>/dev/null || true
    ACTIVE_IP=$addr
    ACTIVE_GW=$gw
    ACTIVE_DNS=${dns:-${gw:-$PROBE_ADDR}}
    ST_IFACE=$ACTIVE_IF
    ST_ADDR=$ACTIVE_IP
    ST_GW=$ACTIVE_GW
    ST_DNS=$ACTIVE_DNS
    ST_REG=1
    ST_SIM=1
    ST_STAGE=check
    ST_BAD=
    em_wait_carrier "$ACTIVE_IF" 5 || true
    if [ "${stop_flag:-0}" = "1" ]; then
        em_net_down
        ACTIVE_IF=; ACTIVE_IP=; ACTIVE_GW=; ACTIVE_DNS=
        ST_IFACE=; ST_ADDR=; ST_GW=; ST_DNS=; ST_STAGE=search
        return 1
    fi
    if ! em_routes_apply "$ACTIVE_IF" "$ACTIVE_IP" "$ACTIVE_GW"; then
        em_net_down
        ST_IFACE=
        ST_ADDR=
        ST_GW=
        ST_DNS=
        ST_STAGE=qmi
        ST_BAD="ошибка маршрутизации"
        return 1
    fi
    setprop net.dns1 "$ACTIVE_DNS" 2>/dev/null || true
    state_store
    if em_internet_retry "$ACTIVE_IF" 3; then
        ST_STAGE=connected
        note "QMI поднят: $ACTIVE_IP"
        return 0
    fi
    em_net_down
    ST_IFACE=
    ST_ADDR=
    ST_GW=
    ST_DNS=
    ST_STAGE=qmi
    ST_BAD="QMI: интернет недоступен"
    return 1
}

em_at_signal_probe() {
    _as_skip=${1:-}
    _as_done=1
    if em_lock; then
        _as_try=0
        for _as_cand in "${ST_ATPORT:-}" ${EVOMOD_AT_CANDIDATES:-/dev/ttyUSB0 /dev/ttyUSB1 /dev/ttyUSB2 /dev/ttyUSB3 /dev/ttyUSB4 /dev/ttyUSB5 /dev/ttyACM0 /dev/ttyACM1 /dev/ttyACM2 /dev/ttyACM3}; do
            [ -n "$_as_cand" ] || continue
            [ -e "$_as_cand" ] || continue
            [ "$_as_cand" = "$_as_skip" ] && continue
            [ "${stop_flag:-0}" = "1" ] && break
            em_active_present || break
            em_dev_belongs_usb "$_as_cand" || continue
            em_port_busy "$_as_cand" && continue
            _as_try=$((_as_try + 1))
            [ "$_as_try" -gt 2 ] && break
            em_at_ready "$_as_cand" || continue
            _as_out=$(em_at_run "$_as_cand" 1 'AT+CSQ' 'AT+COPS?' 2>/dev/null || true)
            _as_val=$(printf '%s\n' "$_as_out" | awk -F'[:,]' '/^\+CSQ:/ {gsub(/ /, "", $2); print $2; exit}')
            case "$_as_val" in
                ''|*[!0-9]*) ;;
                *)
                    if [ "$_as_val" -le 31 ] 2>/dev/null; then ST_BARS=$(em_csq_bars "$_as_val"); fi ;;
            esac
            _as_act=$(printf '%s\n' "$_as_out" | awk -F',' '/^\+COPS:/ {v=$4; gsub(/[^0-9]/, "", v); print v; exit}')
            _as_type=$(em_net_kind_act "$_as_act")
            [ -n "$_as_type" ] && ST_TYPE=$_as_type
            _as_op=$(printf '%s\n' "$_as_out" | awk -F'"' '/^\+COPS:/ {print $2; exit}')
            [ -n "$_as_op" ] && ST_OPER=$_as_op
            _as_done=0
            break
        done
        em_unlock
    fi
    return $_as_done
}

em_signal_refresh() {
    case "$ACTIVE_MODE" in
        net)
            em_web_signal "$ST_GW"
            if [ "${ST_BARS:-0}" = "0" ] || [ -z "${ST_TYPE:-}" ]; then
                em_at_signal_probe "" || true
            fi ;;
        mbim)
            if [ -n "$WDM_NODE" ] && command -v mbimcli >/dev/null 2>&1; then
                out=$(timeout 3 mbimcli -d "$WDM_NODE" --signal-query 2>&1 || true)
                rssi=$(em_int_value "$(printf '%s\n' "$out" | awk -F: '/RSSI/ {print $2; exit}')")
                case "$rssi" in
                    ''|*[!0-9-]*) ;;
                    *) ST_BARS=$((rssi >= -65 ? 5 : rssi >= -75 ? 4 : rssi >= -85 ? 3 : rssi >= -95 ? 2 : rssi >= -105 ? 1 : 0)) ;;
                esac
            fi ;;
        qmi)
            if [ -n "$WDM_NODE" ] && command -v qmicli >/dev/null 2>&1; then
                out=$(timeout 3 qmicli -d "$WDM_NODE" --nas-get-signal-info 2>&1 || true)
                rssi=$(em_int_value "$(printf '%s\n' "$out" | awk -F: '/RSSI/ {print $2; exit}')")
                case "$rssi" in
                    ''|*[!0-9-]*) ;;
                    *) ST_BARS=$((rssi >= -65 ? 5 : rssi >= -75 ? 4 : rssi >= -85 ? 3 : rssi >= -95 ? 2 : rssi >= -105 ? 1 : 0)) ;;
                esac
            fi ;;
        ppp)
            if em_pppd_alive; then
                em_at_signal_probe "${PPP_PORT:-${ST_ATPORT:-}}" || true
            fi ;;
    esac
}

# --- SMS/USSD --------------------------------------------------------------------------

em_use_hilink_web() {
    # Huawei HiLink web API (SesTokInfo, /api/sms, /api/ussd) только для Huawei:
    # у ZTE и прочих net-модемов его нет, там остаётся AT-путь.
    case "${ST_MODE:-}" in net) ;; *) return 1 ;; esac
    case "${USB_VENDOR:-}" in 12d1) return 0 ;; esac
    [ "${PROFILE_FAMILY:-}" = "huawei" ] && return 0
    return 1
}

em_web_gateway() {
    if [ -n "${ACTIVE_GW:-}" ]; then printf '%s' "$ACTIVE_GW"; return 0; fi
    ip route show table "$ROUTE_TABLE" 2>/dev/null | awk '/^default/ {for(i=1;i<=NF;i++) if($i=="via") {print $(i+1); exit}}'
}

em_web_login() {
    gw=$1
    mkdir -p "$PIDS" 2>/dev/null
    ck="$PRIV_DIR/web.cookie"
    hd="$PRIV_DIR/web.header"
    (umask 077; curl -s --max-time 5 -c "$ck" -D "$hd" "http://$gw/api/webserver/SesTokInfo" >/dev/null 2>&1) || return 1
    body=$(curl -s --max-time 5 -b "$ck" "http://$gw/api/webserver/SesTokInfo" 2>/dev/null || true)
    ses=$(em_xml_value "$body" SesInfo)
    [ -n "$ses" ] || ses=$(em_xml_value "$(cat "$hd" 2>/dev/null)" SesInfo)
    tok=$(em_xml_value "$body" TokInfo)
    [ -n "$tok" ] || return 1
    printf '%s\n%s\n' "$ses" "$tok"
}

em_web_call() {
    gw=$1
    path=$2
    body=$3
    ck="$PRIV_DIR/web.cookie"
    if [ -n "${WEB_CREDS:-}" ]; then
        creds=$WEB_CREDS
    else
        creds=$(em_web_login "$gw") || return 1
    fi
    ses=$(printf '%s\n' "$creds" | sed -n '1p')
    tok=$(printf '%s\n' "$creds" | sed -n '2p')
    curl -s --max-time 6 -b "$ck" -H "Cookie: $ses" -H "__RequestVerificationToken: $tok" \
        -H "Content-Type: application/xml" -X POST --data "$body" "http://$gw$path" 2>/dev/null
}

em_xml_escape() {
    printf '%s' "$1" | sed 's/&/\&amp;/g; s/</\&lt;/g; s/>/\&gt;/g; s/"/\&quot;/g; s/'"'"'/\&apos;/g'
}

em_web_sms_inbox() {
    command -v curl >/dev/null 2>&1 || { echo "MODEM_ERR no curl"; return 1; }
    gw=$(em_web_gateway)
    [ -n "$gw" ] || { echo "MODEM_ERR no gateway"; return 1; }
    page=${EVOMOD_SMS_PAGE:-1}
    xml='<?xml version="1.0" encoding="UTF-8"?>'
    xml="$xml<request><PageIndex>$page</PageIndex><ReadCount>50</ReadCount><BoxType>1</BoxType><SortType>0</SortType><Ascending>0</Ascending><UnreadPreferred>0</UnreadPreferred></request>"
    # XML-схема — публичный интерфейс HiLink; поля обязательны в этом порядке.
    reply=$(em_web_call "$gw" /api/sms/sms-list "$xml") || { echo "MODEM_ERR sms request failed"; return 1; }
    [ -n "$reply" ] || return 1
    printf '%s\n' "$reply"
}

em_web_sms_outbox() {
    command -v curl >/dev/null 2>&1 || { echo "MODEM_ERR no curl"; return 1; }
    gw=$(em_web_gateway)
    [ -n "$gw" ] || { echo "MODEM_ERR no gateway"; return 1; }
    dest=$(em_xml_escape "$1")
    text=$2
    length=$(printf '%s' "$text" | wc -m 2>/dev/null | tr -d ' ')
    [ -n "$length" ] || length=$(printf '%s' "$text" | wc -c | tr -d ' ')
    body='<?xml version="1.0" encoding="UTF-8"?>'
    body="$body<request><Index>-1</Index><Phones><Phone>$dest</Phone></Phones><Sca></Sca><Content>$(em_xml_escape "$text")</Content><Length>$length</Length><Reserved>1</Reserved><Date></Date></request>"
    reply=$(em_web_call "$gw" /api/sms/send-sms "$body") || { echo "MODEM_ERR sms post failed"; return 1; }
    printf '%s\n' "$reply"
    resp=$(em_xml_value "$reply" response)
    [ "$resp" = "OK" ]
}

em_web_ussd_send() {
    command -v curl >/dev/null 2>&1 || { echo "MODEM_ERR no curl"; return 1; }
    gw=$(em_web_gateway)
    [ -n "$gw" ] || { echo "MODEM_ERR no gateway"; return 1; }
    body='<?xml version="1.0" encoding="UTF-8"?>'
    body="$body<request><content>$(em_xml_escape "$1")</content><codeType>CodeType</codeType></request>"
    WEB_CREDS=$(em_web_login "$gw") || { echo "MODEM_ERR ussd login failed"; return 1; }
    reply=$(em_web_call "$gw" /api/ussd/send "$body") || { WEB_CREDS=; echo "MODEM_ERR ussd post failed"; return 1; }
    answer=$(em_xml_value "$reply" content)
    poll_n=0
    while [ -z "$answer" ] && [ "$poll_n" -lt 20 ]; do
        sleep 1
        poll_n=$((poll_n + 1))
        reply=$(em_web_call "$gw" /api/ussd/get '<?xml version="1.0" encoding="UTF-8"?><request></request>' 2>/dev/null || true)
        answer=$(em_xml_value "$reply" content)
    done
    WEB_CREDS=
    if [ -n "$answer" ]; then
        answer=$(printf '%s' "$answer" | sed 's/&quot;/"/g; s/&apos;/'"'"'/g; s/&lt;/</g; s/&gt;/>/g; s/&amp;/\&/g')
        if command -v base64 >/dev/null 2>&1; then
            printf 'MODEM_USSD_B64:%s\n' "$(printf '%s' "$answer" | base64 | tr -d '\n')"
        else
            printf '+CUSD: 0,"%s"\n' "$(printf '%s' "$answer" | tr -d '"')"
        fi
    else
        resp=$(em_xml_value "$reply" response)
        if [ "$resp" != "OK" ]; then
            printf 'MODEM_ERR ussd-failed\n'
            return 1
        fi
        printf 'MODEM_ERR ussd-empty\n'
        return 1
    fi
}

em_sms_read() {
    if ! em_lock; then echo "MODEM_ERR at-busy"; return 1; fi
    if ! em_locate_at; then em_unlock; echo "MODEM_ERR no-at-port"; return 1; fi
    output=$(em_at_run "$AT_PORT" 2 'AT+CMGF=1' 'AT+CSCS="UCS2"' 'AT+CMGL="ALL"' 2>/dev/null || true)
    em_unlock
    printf '%s\n' "$output"
    case "$output" in *ERROR*|'') return 1 ;; esac
    case "$output" in *+CMGL:*|*OK*) return 0 ;; esac
    return 1
}

em_sms_write() {
    dest=$1
    hexbody=$2
    if ! em_lock; then echo "MODEM_ERR at-busy"; return 1; fi
    if ! em_locate_at; then em_unlock; echo "MODEM_ERR no-at-port"; return 1; fi
    output=$(em_at_send_sms "$AT_PORT" "$dest" "$hexbody" 2>/dev/null || true)
    em_unlock
    printf '%s\n' "$output"
    case "$output" in *ERROR*|'') return 1 ;; esac
    case "$output" in *OK*) return 0 ;; esac
    return 1
}

em_ussd_send() {
    hexcode=$1
    if ! em_lock; then echo "MODEM_ERR at-busy"; return 1; fi
    if ! em_locate_at; then em_unlock; echo "MODEM_ERR no-at-port"; return 1; fi
    output=$(em_at_ussd_req "$AT_PORT" "$hexcode" 2>/dev/null || true)
    em_unlock
    printf '%s\n' "$output"
    case "$output" in *ERROR*|'') return 1 ;; esac
    case "$output" in *+CUSD:*) return 0 ;; esac
    return 1
}

# --- управление подключением -----------------------------------------------------------

em_try_bring() {
    [ "${stop_flag:-0}" = "1" ] && return 1
    cfg_load
    [ "$CFG_ENABLED" = "1" ] || return 1
    ST_ENABLED=1
    ST_BAD=
    guard_admit || return 1
    em_modem_poll || { state_clear; ST_STAGE=search; ST_BAD=; return 1; }
    case "$ST_MODE" in
        mass|modules|unknown)
            ST_STAGE=modeswitch
            ST_BAD=
            if ! em_wait_modem_boot; then
                [ "${stop_flag:-0}" = "1" ] && return 1
                if ! em_modem_poll; then state_clear; ST_STAGE=search; ST_BAD=; return 1; fi
            fi ;;
    esac
    [ "${stop_flag:-0}" = "1" ] && return 1
    if [ "$ST_MODE" = "mass" ]; then
        ST_STAGE=modeswitch
        ST_BAD=
        if ! em_switch_mode; then
            [ "${stop_flag:-0}" = "1" ] && return 1
            return 1
        fi
        [ "${stop_flag:-0}" = "1" ] && return 1
        if ! em_modem_poll; then state_clear; ST_STAGE=search; ST_BAD=; return 1; fi
    fi
    if [ -z "$NET_NAME" ] && [ -z "$TTY_NAME" ] && [ -z "$WDM_NODE" ] && [ "${USB_KNOWN:-0}" = "1" ]; then
        ST_STAGE=modules
        em_load_stack || true
        em_bind_serial_driver || true
        em_modem_poll || { ST_BAD=; return 1; }
    fi
    case "$ST_MODE" in
        net) em_up_net ;;
        ppp) em_up_ppp ;;
        mbim) em_mbim_up || { ACTIVE_MODE=qmi; ST_MODE=qmi; em_qmi_up; } ;;
        qmi) em_qmi_up || { ACTIVE_MODE=mbim; ST_MODE=mbim; em_mbim_up; } ;;
        *)
            if [ -n "$NET_NAME" ]; then em_up_net
            elif [ -n "$TTY_NAME" ]; then ST_MODE=ppp; em_up_ppp
            elif [ -n "$WDM_NODE" ]; then em_mbim_up || em_qmi_up
            else ST_BAD="неизвестный класс устройства"; return 1
            fi ;;
    esac || return 1
    guard_clear
    ACTIVE_USB_NODE=$USB_NODE
    return 0
}

em_events_start() {
    EVENT_PID=
    command -v inotifyd >/dev/null 2>&1 || return 0
    mkdir -p "$RUN" 2>/dev/null || true
    printf '#!/system/bin/sh\ncase "${2##*/} ${3##*/}" in *ttyUSB*|*ttyACM*|*cdc-wdm*|*sr*|*sd*) : > "%s" 2>/dev/null || true ;; esac\n' "$WAKE_FILE" > "$WAKE_HANDLER" 2>/dev/null || return 0
    chmod 700 "$WAKE_HANDLER" 2>/dev/null || true
    inotifyd "$WAKE_HANDLER" /dev:mndy >/dev/null 2>&1 &
    EVENT_PID=$!
}

em_events_stop() {
    [ -n "${EVENT_PID:-}" ] && kill "$EVENT_PID" 2>/dev/null || true
    EVENT_PID=
    rm -f "$WAKE_HANDLER" "$WAKE_FILE" 2>/dev/null || true
}

em_pause() {
    _wait=${1:-1}
    _ticks=$((_wait * 5))
    while [ "$_ticks" -gt 0 ] && [ "${stop_flag:-0}" = "0" ]; do
        if [ -f "$WAKE_FILE" ]; then
            rm -f "$WAKE_FILE" 2>/dev/null || true
            return 0
        fi
        sleep 0.2 2>/dev/null || sleep 1
        _ticks=$((_ticks - 1))
    done
}

em_active_present() {
    _ap_node=${ACTIVE_USB_NODE:-${USB_NODE:-}}
    if [ -n "$_ap_node" ] && [ ! -d "$_ap_node" ]; then return 1; fi
    case "${ACTIVE_MODE:-${ST_MODE:-}}" in
        net)
            [ -n "${ST_IFACE:-}" ] || return 1
            [ -d "/sys/class/net/$ST_IFACE" ] || return 1
            _ap_carrier=$(cat "/sys/class/net/$ST_IFACE/carrier" 2>/dev/null || true)
            [ "$_ap_carrier" = "0" ] && return 1 ;;
        ppp)
            [ -n "${ST_IFACE:-}" ] || return 1
            [ -d "/sys/class/net/$ST_IFACE" ] || return 1
            if [ -n "${ST_ATPORT:-}" ] && [ ! -e "$ST_ATPORT" ]; then return 1; fi ;;
        mbim|qmi)
            [ -n "${WDM_NODE:-}" ] || return 1
            [ -e "$WDM_NODE" ] || return 1 ;;
    esac
    return 0
}

em_pause_watch() {
    # Ожидание с быстрой проверкой присутствия активного модема (без ручного
    # переподключения пропажа ловится в пределах ~0.4 с).
    _pw_wait=${1:-3}
    _pw_ticks=$((_pw_wait * 5))
    _pw_i=0
    while [ "$_pw_i" -lt "$_pw_ticks" ] && [ "${stop_flag:-0}" = "0" ]; do
        if [ -f "$WAKE_FILE" ]; then
            rm -f "$WAKE_FILE" 2>/dev/null || true
            return 0
        fi
        sleep 0.2 2>/dev/null || sleep 1
        _pw_i=$((_pw_i + 1))
        if [ $((_pw_i % 2)) -eq 0 ] && ! em_active_present; then
            return 0
        fi
    done
}

em_connected_wait() {
    _cw_now=$(date +%s 2>/dev/null || echo 0)
    if [ "${fails:-0}" -gt 0 ] || [ "$_cw_now" -lt "${fast_until:-0}" ]; then
        printf '%s' "$CHECK_FAST"
    else
        printf '%s' "$CHECK_SLOW"
    fi
}

em_drop_active_state() {
    # Сначала публикуем «поиск», затем чистим сеть (долгие вызовы не держат
    # в состоянии устаревшее «подключено»).
    _da_wdm=${WDM_NODE:-}
    _da_qmi=${QMI_NET:-}
    state_clear
    ST_STAGE=search
    ST_BAD=
    state_store
    WDM_NODE=$_da_wdm
    QMI_NET=$_da_qmi
    em_net_down
    state_clear
    ST_STAGE=search
}

em_daemon() {
    stop_flag=0
    mkdir -p /dev/evodeck 2>/dev/null
    _dlock=/dev/evodeck/modem.daemon.lock
    if ! mkdir "$_dlock" 2>/dev/null; then
        _owner=
        _try=0
        while [ "$_try" -lt 6 ] && [ -z "$_owner" ]; do
            _owner=$(cat "$_dlock/pid" 2>/dev/null || true)
            [ -n "$_owner" ] && break
            sleep 0.2 2>/dev/null || sleep 1
            _try=$((_try + 1))
        done
        if [ -n "$_owner" ] && kill -0 "$_owner" 2>/dev/null; then
            exit 0
        fi
        if [ -z "$_owner" ]; then
            sleep 1
            _owner=$(cat "$_dlock/pid" 2>/dev/null || true)
            if [ -n "$_owner" ] && kill -0 "$_owner" 2>/dev/null; then exit 0; fi
        fi
        rm -rf "$_dlock" 2>/dev/null || true
        mkdir "$_dlock" 2>/dev/null || exit 0
    fi
    printf '%s\n' "$$" > "$_dlock/pid" 2>/dev/null || true
    printf '%s\n' "$$" > /dev/evodeck/modem.pid 2>/dev/null || true
    trap 'em_events_stop 2>/dev/null || true; if [ "$(cat /dev/evodeck/modem.pid 2>/dev/null)" = "$$" ]; then rm -f /dev/evodeck/modem.pid 2>/dev/null; fi; if [ "$(cat /dev/evodeck/modem.daemon.lock/pid 2>/dev/null)" = "$$" ]; then rm -rf /dev/evodeck/modem.daemon.lock 2>/dev/null; fi' 0
    trap 'stop_flag=1' TERM INT HUP
    note "демон запущен"
    cfg_load
    if [ "$CFG_ENABLED" != "1" ]; then
        ST_ENABLED=0
        state_store
        exit 0
    fi
    ST_ENABLED=1
    ST_STAGE=search
    state_store
    if ! guard_admit; then
        state_store
        exit 0
    fi
    rm -f "$WAKE_FILE" 2>/dev/null || true
    em_events_start
    fails=0
    transient_fails=0
    pause_until=0
    pause_wait_plug=0
    fast_until=0
    last_problem=
    while [ "$stop_flag" = "0" ]; do
        cfg_load
        if [ "$CFG_ENABLED" != "1" ]; then
            em_net_down
            ST_ENABLED=0
            state_clear
            state_store
            note "демон остановлен: выключено"
            return 0
        fi
        ST_ENABLED=1
        now=$(date +%s 2>/dev/null || echo 0)
        if [ "$pause_until" -gt "$now" ]; then
            if [ -n "${ST_IFACE:-}" ]; then
                if ! em_active_present; then
                    em_drop_active_state
                    fails=0
                    fast_until=0
                    pause_until=0
                    pause_wait_plug=0
                    state_store
                    continue
                fi
            elif em_modem_poll; then
                if [ "${pause_wait_plug:-0}" = "1" ]; then
                    pause_until=0
                    pause_wait_plug=0
                    continue
                fi
            else
                if [ "${ST_PRESENT:-0}" != "0" ] || [ "${ST_STAGE:-}" != "search" ]; then
                    state_clear
                    ST_STAGE=search
                fi
                pause_wait_plug=1
            fi
            state_store
            em_pause 1
            continue
        fi
        if [ -n "$ST_IFACE" ] && [ -n "$ST_ADDR" ]; then
            if ! em_active_present; then
                note "интерфейс пропал: $ST_IFACE"
                LAST_MODEM_KEY=
                rm -f "$PRIV_DIR/modem.usbsnap-key" 2>/dev/null || true
                em_drop_active_state
                fails=0
                fast_until=0
                if em_try_bring; then
                    fast_until=$(( $(date +%s 2>/dev/null || echo 0) + FAST_WINDOW ))
                fi
            else
                em_signal_refresh
                if ! em_active_present; then
                    note "интерфейс пропал: $ST_IFACE"
                    LAST_MODEM_KEY=
                    rm -f "$PRIV_DIR/modem.usbsnap-key" 2>/dev/null || true
                    em_drop_active_state
                    fails=0
                    fast_until=0
                    if em_try_bring; then
                        fast_until=$(( $(date +%s 2>/dev/null || echo 0) + FAST_WINDOW ))
                    fi
                elif em_internet_ok "$ST_IFACE"; then
                    fails=0
                    em_apply_priority
                else
                    fails=$((fails + 1))
                    fast_until=$(( $(date +%s 2>/dev/null || echo 0) + FAST_WINDOW ))
                    if [ "$fails" -ge 4 ]; then
                        note "связь потеряна на $ST_IFACE"
                        LAST_MODEM_KEY=
                        rm -f "$PRIV_DIR/modem.usbsnap-key" 2>/dev/null || true
                        em_drop_active_state
                        ST_STAGE=search
                        state_store
                        fails=0
                        fast_until=0
                    fi
                fi
            fi
        else
            if em_try_bring; then
                fails=0
                transient_fails=0
                last_problem=
                DIAL_RESET_DONE=0
                fast_until=$(( $(date +%s 2>/dev/null || echo 0) + FAST_WINDOW ))
                note "подключено: $ST_IFACE $ST_ADDR"
            else
                problem="$ST_STAGE|$ST_BAD"
                case "$ST_STAGE" in
                    search|boot)
                        fails=0
                        transient_fails=0
                        if [ "$problem" != "$last_problem" ]; then
                            last_problem=$problem
                            [ "$ST_STAGE" = "search" ] || note "ожидание: $ST_STAGE${ST_BAD:+ $ST_BAD}"
                        fi
                        ;;
                    modules|modeswitch)
                        fails=0
                        transient_fails=$((transient_fails + 1))
                        if [ "$transient_fails" -le 5 ]; then
                            if [ "$problem" != "$last_problem" ]; then
                                last_problem=$problem
                                note "ожидание: $ST_STAGE${ST_BAD:+ $ST_BAD}"
                            fi
                        else
                            [ -z "$ST_BAD" ] && ST_BAD="модем не переключился в рабочий режим"
                            problem="$ST_STAGE|$ST_BAD"
                            if [ "$problem" != "$last_problem" ]; then
                                last_problem=$problem
                                note "ошибка подъёма: $ST_STAGE $ST_BAD"
                            fi
                            fails=$((fails + 1))
                            if [ "$fails" -ge 5 ]; then
                                now=$(date +%s 2>/dev/null || echo 0)
                                pause_until=$((now + 240))
                                pause_wait_plug=0
                                if ! em_modem_poll; then pause_wait_plug=1; fi
                                fails=0
                                note "пауза перед повтором 240с"
                            fi
                        fi
                        ;;
                    *)
                        fails=$((fails + 1))
                        transient_fails=0
                        if [ "$problem" != "$last_problem" ]; then
                            last_problem=$problem
                            note "ошибка подъёма ($fails): $ST_STAGE $ST_BAD"
                        fi
                        if [ -n "$(guard_get blocked)" ]; then
                            state_store
                            return 0
                        fi
                        if [ "$fails" -ge 5 ]; then
                            now=$(date +%s 2>/dev/null || echo 0)
                            pause_until=$((now + 240))
                            pause_wait_plug=0
                            if ! em_modem_poll; then pause_wait_plug=1; fi
                            fails=0
                            note "пауза перед повтором 240с"
                        fi
                        ;;
                esac
            fi
        fi
        state_store
        if [ -n "$ST_IFACE" ] && [ -n "$ST_ADDR" ]; then
            em_pause_watch "$(em_connected_wait)"
        else
            em_pause 2
        fi
    done
    em_net_down
    em_events_stop
    note "демон завершён по сигналу"
}

em_daemon_pids() {
    # Не считаем дочерние subshell’ы демона (у них та же командная строка).
    ps -A -o PID,PPID,ARGS 2>/dev/null | awk '
        $1 ~ /^[0-9]+$/ && $3 ~ /(^|\/)sh$/ && $4 ~ /(^|\/)evo-modem\.sh$/ && $5 == "daemon" {
            n++; pid[n] = $1; ppid[$1] = $2; cand[$1] = 1
        }
        END {
            for (i = 1; i <= n; i++) if (!(ppid[pid[i]] in cand)) print pid[i]
        }'
}

em_kill_daemons() {
    _dpids=$(em_daemon_pids)
    [ -n "$_dpids" ] || return 0
    for _p in $_dpids; do kill -TERM -- "-$_p" 2>/dev/null || kill "$_p" 2>/dev/null || true; done
    _tries=0
    while [ "$_tries" -lt 30 ]; do
        _alive=
        for _p in $_dpids; do [ -d "/proc/$_p" ] && _alive="$_alive $_p"; done
        [ -z "$_alive" ] && break
        sleep 0.2 2>/dev/null || sleep 1
        _tries=$((_tries + 1))
    done
    for _p in $_dpids; do
        [ -d "/proc/$_p" ] && { kill -9 -- "-$_p" 2>/dev/null || kill -9 "$_p" 2>/dev/null || true; }
    done
    rm -rf /dev/evodeck/modem.daemon.lock /dev/evodeck/modem.pid 2>/dev/null || true
}

em_stop_cli() {
    em_kill_daemons
    cfg_load
    if [ -r "$STATE_PATH" ]; then
        while IFS='=' read -r key val; do
            case "$key" in
                iface)
                    case "$val" in
                        ppp[0-9]*|usb[0-9]*|wwan[0-9]*|rndis[0-9]*) ACTIVE_IF=$val ;;
                        eth[0-9]*|enx*)
                            usbdev=$(readlink -f "/sys/class/net/$val/device" 2>/dev/null)
                            case "$usbdev" in */usb*) ACTIVE_IF=$val ;; esac ;;
                    esac ;;
                gw) ACTIVE_GW=$val ;;
                dns) ST_DNS=$val ;;
                at_port)
                    case "$val" in /dev/ttyUSB[0-9]*|/dev/ttyACM[0-9]*) ST_ATPORT=$val ;; esac ;;
                cdc)
                    case "$val" in /dev/cdc-wdm[0-9]*) WDM_NODE=$val ;; esac ;;
                qmi_net) QMI_NET=$(printf '%s' "$val" | tr -cd '0-9') ;;
            esac
        done < "$STATE_PATH"
    fi
    em_net_down
    if [ "${EVOMOD_STOP_QUIET:-0}" = "1" ]; then
        ST_ENABLED=1
        state_clear
        ST_STAGE=search
        state_store
        note "остановлено (тихо)"
        return 0
    fi
    CFG_ENABLED=0
    ST_ENABLED=0
    state_clear
    state_store
    note "остановлено вручную"
}

# Только объявления функций (для shell-тестов): не запускать CLI.
[ "${EVOMOD_SOURCE_ONLY:-0}" = "1" ] && return 0 2>/dev/null || true

CMD=${1:-status}
case "$CMD" in
    daemon)
        em_daemon ;;
    stop|down)
        em_stop_cli
        echo "MODEM_STOP_OK" ;;
    up|restart)
        cfg_load
        if [ "$CFG_ENABLED" = "1" ] && [ -r "$APP_DIR/evo-modem-apply.sh" ]; then
            _apply_out=$(sh "$APP_DIR/evo-modem-apply.sh" restart 2>&1)
            case "$_apply_out" in
                *APPLY_OK*)
                    _w=0
                    while [ "$_w" -lt 240 ]; do
                        _st=$(sed -n 's/^stage=//p' "$STATE_PATH" 2>/dev/null | head -1)
                        _ip=$(sed -n 's/^ip=//p' "$STATE_PATH" 2>/dev/null | head -1)
                        if [ "$_st" = "connected" ] && [ -n "$_ip" ]; then
                            echo "MODEM_UP_OK iface=$(sed -n 's/^iface=//p' "$STATE_PATH" | head -1) ip=$_ip"
                            exit 0
                        fi
                        sleep 0.5
                        _w=$((_w + 1))
                    done
                    _st=$(sed -n 's/^stage=//p' "$STATE_PATH" 2>/dev/null | head -1)
                    _er=$(sed -n 's/^error=//p' "$STATE_PATH" 2>/dev/null | head -1)
                    echo "MODEM_UP_FAIL stage=$(printf '%s' "$_st" | tr -d '\r') error=$(printf '%s' "$_er" | tr -d '\r')" >&2
                    exit 1 ;;
                *) echo "$_apply_out" >&2; exit 1 ;;
            esac
        fi
        em_kill_daemons
        em_net_down
        [ "$CFG_ENABLED" = "1" ] && ST_ENABLED=1
        if em_try_bring; then
            state_store
            echo "MODEM_UP_OK iface=$ST_IFACE ip=$ST_ADDR"
            exit 0
        fi
        state_store
        echo "MODEM_UP_FAIL stage=$ST_STAGE error=$ST_BAD" >&2
        exit 1 ;;
    diag)
        echo "=== EvoDeck modem diagnostics ==="
        echo "time=$(date '+%Y-%m-%d %H:%M:%S %Z' 2>/dev/null || echo 0)"
        echo "version=evo-modem-script"
        echo "=== state ==="
        [ -r "$STATE_PATH" ] && sed 's/^modem_key=.*/modem_key=***/' "$STATE_PATH" 2>/dev/null || true
        echo "=== config ==="
        if [ -r "$CONF_PATH" ]; then diag_clean < "$CONF_PATH" 2>/dev/null || true; fi
        echo "=== profiles ==="
        for _dg_p in "$PROFILE_DIR"/*.conf; do
            [ -r "$_dg_p" ] || continue
            _dg_name=${_dg_p##*/}
            case "$_dg_name" in
                *_*_*.conf) _dg_name=$(printf '%s' "$_dg_name" | sed 's/^\([0-9a-fA-F]*_[0-9a-fA-F]*\)_.*\.conf$/\1_***.conf/') ;;
            esac
            echo "-- $_dg_name"
            diag_clean < "$_dg_p" 2>/dev/null || true
        done
        echo "=== modem.log ==="
        tail -c 65536 "$LOG_PATH" 2>/dev/null | diag_clean || true
        if [ -r "$LOG_PATH.1" ]; then
            echo "=== modem.log.1 ==="
            tail -c 32768 "$LOG_PATH.1" 2>/dev/null | diag_clean || true
        fi
        echo "=== modem-apply.log ==="
        tail -c 32768 "$LOGS/modem-apply.log" 2>/dev/null | diag_clean || true
        echo "=== modem-at.log ==="
        tail -c 65536 "$AT_TRACE_PATH" 2>/dev/null | diag_clean || true
        echo "=== modem-usb.log ==="
        tail -c 32768 "$USB_DIAG_PATH" 2>/dev/null | diag_clean || true
        echo "=== modem-modeswitch.log ==="
        tail -c 32768 "$MS_DIAG_PATH" 2>/dev/null | diag_clean || true
        echo "=== modem-ppp.log ==="
        tail -c 65536 "$PPP_TRACE" 2>/dev/null | diag_clean || true
        echo "=== modem-ppp-fail.log ==="
        tail -c 32768 "$PPP_FAIL_PATH" 2>/dev/null | diag_clean || true
        echo "=== usb snapshot (live) ==="
        em_diag_usb_snapshot 2>/dev/null || true
        echo "=== AT ident (live, safe) ==="
        em_diag_at_ident 2>/dev/null || true
        echo "=== modules ==="
        grep -E 'usb|option|cdc|ppp|qmi|mbim|rndis|usbnet' /proc/modules 2>/dev/null | head -n 40 || true
        echo "=== dmesg usb ==="
        dmesg 2>/dev/null | grep -iE 'usb|tty|option|cdc|ppp|modeswitch' | diag_dmesg_usb_filter | tail -n 80 || true
        echo "=== end ==="
        exit 0 ;;
    _key)
        USB_VENDOR=${2:-}
        USB_PRODUCT=${3:-}
        USB_SERIAL=${4:-}
        USB_MODEL=${5:-}
        em_compute_modem_key
        printf 'KEY_OK key=%s model=%s\n' "$MODEM_KEY" "$MODEM_MODEL"
        exit 0 ;;
    _cfgprofile)
        MODEM_KEY=${2:-}
        em_cfg_profile
        printf 'CFG_OK mode=%s apn=%s user=%s pass_len=%s dial=%s type=%s\n' \
            "$CFG_APN_MODE" "$CFG_APN" "$CFG_USER" "${#CFG_PASS}" "$CFG_DIAL" "$CFG_KIND"
        exit 0 ;;
    profile)
        if em_profile_lookup "${2:-}" "${3:-}"; then
            printf 'PROFILE_OK vid=%s pid=%s family=%s at_if=%s ppp_if=%s ignore_if=%s quirks=%s source=%s\n' \
                "$PROFILE_VID" "$PROFILE_PID" "$PROFILE_FAMILY" "$PROFILE_AT_IF" "$PROFILE_PPP_IF" \
                "$PROFILE_IGNORE_IF" "$PROFILE_QUIRKS" "$PROFILE_SOURCE"
            exit 0
        fi
        echo "PROFILE_NONE vid=${2:-} pid=${3:-}"
        exit 1 ;;
    status)
        cat "$STATE_PATH" 2>/dev/null || true ;;
    sms-list)
        cfg_load
        [ "$CFG_ENABLED" = "1" ] || { echo "MODEM_ERR disabled"; exit 1; }
        em_modem_poll || { echo "MODEM_ERR no-modem"; exit 1; }
        if em_use_hilink_web; then
            em_web_sms_inbox || { echo "MODEM_ERR inbox-failed"; exit 1; }
        else
            em_sms_read || { echo "MODEM_ERR inbox-failed"; exit 1; }
        fi ;;
    sms-send)
        dest=${2:-}
        hexbody=${3:-}
        packed=${4:-}
        [ -n "$dest" ] && [ -n "$hexbody" ] || { echo "usage: sms-send <number> <ucs2hex> [b64]" >&2; exit 2; }
        cfg_load
        [ "$CFG_ENABLED" = "1" ] || { echo "MODEM_ERR disabled"; exit 1; }
        em_modem_poll || { echo "MODEM_ERR no-modem"; exit 1; }
        if em_use_hilink_web; then
            if [ -n "$packed" ] && command -v base64 >/dev/null 2>&1; then
                text=$(printf '%s' "$packed" | base64 -d 2>/dev/null || true)
            else
                text=$hexbody
            fi
            em_web_sms_outbox "$dest" "$text" || { echo "MODEM_ERR send-failed"; exit 1; }
        else
            em_sms_write "$dest" "$hexbody" || { echo "MODEM_ERR send-failed"; exit 1; }
        fi ;;
    ussd)
        codehex=${2:-}
        packed=${3:-}
        [ -n "$codehex" ] || { echo "usage: ussd <ucs2hex> [b64]" >&2; exit 2; }
        cfg_load
        [ "$CFG_ENABLED" = "1" ] || { echo "MODEM_ERR disabled"; exit 1; }
        em_modem_poll || { echo "MODEM_ERR no-modem"; exit 1; }
        if em_use_hilink_web; then
            if [ -n "$packed" ] && command -v base64 >/dev/null 2>&1; then
                text=$(printf '%s' "$packed" | base64 -d 2>/dev/null || true)
            else
                text=$codehex
            fi
            em_web_ussd_send "$text" || { echo "MODEM_ERR ussd-failed"; exit 1; }
        else
            em_ussd_send "$codehex" || { echo "MODEM_ERR ussd-failed"; exit 1; }
        fi ;;
    *)
        echo "usage: $0 daemon|stop|up|restart|status|profile|diag|sms-list|sms-send|ussd" >&2
        exit 2 ;;
esac
exit 0
