#!/system/bin/sh
# evo-modem.sh — сервис USB-модема EvoDeck (оригинальная реализация).
# CLI: daemon | stop | down | up | restart | status | sms-list | sms-send | ussd
set -u

APP_DIR=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
[ -r "$APP_DIR/evo-common.sh" ] || { echo "APPLY_FAIL no evo-common.sh"; exit 1; }
. "$APP_DIR/evo-common.sh"

TAG=evo-modem
LOG_PATH=$LOGS/modem.log
CONF_PATH=$RUN/modem.conf
STATE_PATH=/data/local/tmp/evodeck/modem.state
LOCK_PATH=$HOLDS/modem-at.lock
PORT_CACHE=/dev/evodeck/modem.atport
PPP_TRACE=/dev/evodeck/modem-ppp.log
DNS_RECORD=/dev/evodeck/modem.dns
GUARD_PATH=$RUN/modem.guard
PPP_OPTS=/dev/evodeck/modem.ppp.options

PROBE_ADDR=${EVOMOD_PROBE_ADDR:-1.1.1.1}
PROBE_URL=${EVOMOD_PROBE_URL:-http://1.1.1.1}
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

USB_NODE=
USB_VENDOR=
USB_PRODUCT=
USB_MASS=0
NET_NAME=
WDM_NODE=
TTY_NAME=
ACTIVE_MODE=
ACTIVE_IF=
ACTIVE_IP=
ACTIVE_GW=
ACTIVE_DNS=
QMI_NET=
MOD_FAILS=0

note() {
    evo_log_enabled || return 0
    [ -d "$LOGS" ] || return 0
    if [ -f "$LOG_PATH" ] && [ "$(wc -c < "$LOG_PATH" 2>/dev/null || echo 0)" -gt 65536 ]; then
        : > "$LOG_PATH" 2>/dev/null || true
    fi
    printf '%s %s\n' "$(date '+%Y-%m-%d %H:%M:%S' 2>/dev/null || echo 0)" "$*" >> "$LOG_PATH" 2>/dev/null || true
}

cfg_load() {
    CFG_ENABLED=0
    CFG_APN_MODE=auto
    CFG_APN=internet
    CFG_USER=
    CFG_PASS=
    CFG_DIAL=*99#
    CFG_KIND=auto
    [ -r "$CONF_PATH" ] || return 0
    while IFS='=' read -r key val; do
        case "$key" in
            enabled) CFG_ENABLED=$val ;;
            apn_mode) CFG_APN_MODE=$val ;;
            apn) [ -n "$val" ] && CFG_APN=$val ;;
            user) CFG_USER=$val ;;
            pass) CFG_PASS=$val ;;
            dial) [ -n "$val" ] && CFG_DIAL=$val ;;
            type) [ -n "$val" ] && CFG_KIND=$val ;;
        esac
    done < "$CONF_PATH"
    [ "$CFG_APN_MODE" = "manual" ] || CFG_APN=${EVOMOD_DEFAULT_APN:-internet}
    [ -n "$CFG_APN" ] || CFG_APN=internet
    [ -n "$CFG_DIAL" ] || CFG_DIAL='*99#'
    CFG_APN=$(printf '%s' "$CFG_APN" | tr -d '"\r\n;')
    CFG_DIAL=$(printf '%s' "$CFG_DIAL" | tr -d '"\r\n;')
    CFG_USER=$(printf '%s' "$CFG_USER" | tr -d '\r\n"')
    CFG_PASS=$(printf '%s' "$CFG_PASS" | tr -d '\r\n"')
}

state_store() {
    mkdir -p /data/local/tmp/evodeck 2>/dev/null || true
    fresh=$(printf 'enabled=%s\npresent=%s\nstage=%s\niface=%s\nip=%s\ngw=%s\ndns=%s\noperator=%s\nnettype=%s\nbars=%s\nregistered=%s\nsim=%s\nmode=%s\nat_port=%s\ncdc=%s\nqmi_net=%s\nerror=%s' \
        "$ST_ENABLED" "$ST_PRESENT" "$ST_STAGE" "$ST_IFACE" "$ST_ADDR" "$ST_GW" "$ST_DNS" \
        "$ST_OPER" "$ST_TYPE" "$ST_BARS" "$ST_REG" "$ST_SIM" "$ST_MODE" "$ST_ATPORT" "$WDM_NODE" "$QMI_NET" "$ST_BAD")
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
            if [ -n "$owner" ] && ! kill -0 "$owner" 2>/dev/null; then
                rm -f "$lock_dir/pid" 2>/dev/null || true
                rmdir "$lock_dir" 2>/dev/null || true
            elif [ -z "$owner" ] && [ "$wait_n" -ge 10 ]; then
                mtime=$(stat -c %Y "$lock_dir" 2>/dev/null || echo 0)
                now_s=$(date +%s 2>/dev/null || echo 0)
                case "$mtime" in ''|*[!0-9]*) mtime=0 ;; esac
                case "$now_s" in ''|*[!0-9]*) now_s=0 ;; esac
                if [ "$mtime" -gt 0 ] && [ "$now_s" -gt 0 ] && [ "$((now_s - mtime))" -ge 10 ]; then
                    rmdir "$lock_dir" 2>/dev/null || true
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
    { exec 7>"$LOCK_PATH"; } 2>/dev/null || return 64
    n=0
    while [ "$n" -lt 60 ]; do
        if flock -n 7 7>&7; then return 0; fi
        sleep 0.2
        n=$((n + 1))
    done
    { exec 7>&-; } 2>/dev/null || true
    return 64
}

em_unlock() {
    if [ "${LOCK_DIR_HELD:-0}" = "1" ]; then
        rm -f "${LOCK_PATH}.d/pid" 2>/dev/null || true
        rmdir "${LOCK_PATH}.d" 2>/dev/null || true
        LOCK_DIR_HELD=0
    fi
    { exec 7>&-; } 2>/dev/null || true
}

# --- AT-транспорт (fd 9, read -t) ------------------------------------------------------

em_tty_config() {
    stty -F "$1" 115200 cs8 -parenb -cstopb -echo -icanon -isig -ixon -ixoff 2>/dev/null
}

em_at_run() {
    # $1 порт, $2 пауза ожидания строки (сек), далее — AT-команды
    port=$1
    gap=$2
    shift 2
    [ -c "$port" ] || return 1
    em_tty_config "$port" || return 1
    exec 9<>"$port" 2>/dev/null || return 1
    while IFS= read -r -t 1 stale <&9 2>/dev/null; do :; done
    printf 'ATE0\r' >&9 2>/dev/null || true
    while IFS= read -r -t 1 stale <&9 2>/dev/null; do :; done
    collected=
    for cmd in "$@"; do
        printf '%s\r' "$cmd" >&9 2>/dev/null || { { exec 9>&-; } 2>/dev/null; return 1; }
        part=
        while IFS= read -r -t "$gap" row <&9 2>/dev/null; do
            part="$part$row
"
        done
        collected="$collected$part"
    done
    { exec 9>&-; } 2>/dev/null || true
    printf '%s' "$collected" | tr -d '\r'
}

em_at_send_sms() {
    port=$1
    dest=$2
    payload_hex=$3
    [ -c "$port" ] || return 1
    em_tty_config "$port" || return 1
    exec 9<>"$port" 2>/dev/null || return 1
    while IFS= read -r -t 1 stale <&9 2>/dev/null; do :; done
    printf 'ATE0\r' >&9 2>/dev/null || true
    while IFS= read -r -t 1 stale <&9 2>/dev/null; do :; done
    printf 'AT+CMGF=1\r' >&9
    while IFS= read -r -t 1 r1 <&9 2>/dev/null; do :; done
    printf 'AT+CSCS="UCS2"\r' >&9
    while IFS= read -r -t 1 r2 <&9 2>/dev/null; do :; done
    printf 'AT+CMGS="%s"\r' "$dest" >&9
    prompt=
    wait_n=0
    while [ "$wait_n" -lt 8 ]; do
        if IFS= read -r -t 1 r3 <&9 2>/dev/null; then
            prompt="$prompt
$r3"
            case "$r3" in *">"*) break ;; esac
        else
            wait_n=$((wait_n + 1))
        fi
    done
    printf '%s\032' "$payload_hex" >&9
    out=$prompt
    wait_n=0
    while [ "$wait_n" -lt 15 ]; do
        if IFS= read -r -t 1 r4 <&9 2>/dev/null; then
            out="$out
$r4"
            case "$r4" in *OK*|*ERROR*) break ;; esac
        else
            wait_n=$((wait_n + 1))
        fi
    done
    { exec 9>&-; } 2>/dev/null || true
    printf '%s' "$out" | tr -d '\r'
}

em_at_ussd_req() {
    port=$1
    hex_code=$2
    [ -c "$port" ] || return 1
    em_tty_config "$port" || return 1
    exec 9<>"$port" 2>/dev/null || return 1
    while IFS= read -r -t 1 stale <&9 2>/dev/null; do :; done
    printf 'ATE0\r' >&9 2>/dev/null || true
    while IFS= read -r -t 1 stale <&9 2>/dev/null; do :; done
    printf 'AT+CSCS="UCS2"\r' >&9
    while IFS= read -r -t 1 u1 <&9 2>/dev/null; do :; done
    printf 'AT+CUSD=1,"%s",15\r' "$hex_code" >&9
    out=
    wait_n=0
    while [ "$wait_n" -lt 12 ]; do
        if IFS= read -r -t 1 u2 <&9 2>/dev/null; then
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
    { exec 9>&-; } 2>/dev/null || true
    printf '%s' "$out" | tr -d '\r'
}

em_pppd_alive() {
    pidof pppd >/dev/null 2>&1
}

em_port_busy() {
    pidof pppd >/dev/null 2>&1 || return 1
    target=$1
    for proc in /proc/[0-9]*; do
        [ -r "$proc/cmdline" ] || continue
        cli=$(tr '\000' ' ' < "$proc/cmdline" 2>/dev/null)
        case "$cli" in *pppd*"$target"*) return 0 ;; esac
    done
    return 1
}

em_at_ready() {
    port=$1
    text=$(em_at_run "$port" 1 'AT' 2>/dev/null || true)
    printf '%s' "$text" | tr 'a-z' 'A-Z' | grep -q 'OK'
}

em_locate_at() {
    AT_PORT=
    if [ -r "$PORT_CACHE" ]; then
        cached=$(cat "$PORT_CACHE" 2>/dev/null)
        if [ -c "$cached" ] && ! em_port_busy "$cached" && em_at_ready "$cached"; then
            AT_PORT=$cached
            return 0
        fi
    fi
    for candidate in /dev/ttyUSB0 /dev/ttyUSB1 /dev/ttyUSB2 /dev/ttyUSB3 /dev/ttyUSB4 /dev/ttyUSB5; do
        [ -c "$candidate" ] || continue
        em_port_busy "$candidate" && continue
        if em_at_ready "$candidate"; then
            AT_PORT=$candidate
            mkdir -p /dev/evodeck 2>/dev/null
            printf '%s\n' "$candidate" > "$PORT_CACHE" 2>/dev/null || true
            return 0
        fi
    done
    return 1
}

# --- обнаружение модема ----------------------------------------------------------------

em_scan_usb() {
    USB_NODE=
    USB_VENDOR=
    USB_PRODUCT=
    USB_MASS=0
    for node in /sys/bus/usb/devices/*; do
        [ -r "$node/idVendor" ] || continue
        vid=$(cat "$node/idVendor" 2>/dev/null)
        pid=$(cat "$node/idProduct" 2>/dev/null)
        case "$vid" in 1d6b|0000|'') continue ;; esac
        dclass=$(cat "$node/bDeviceClass" 2>/dev/null || true)
        [ "$dclass" = "09" ] && continue
        mass=0
        hint=0
        for intf in "$node":*; do
            [ -r "$intf/bInterfaceClass" ] || continue
            iclass=$(cat "$intf/bInterfaceClass" 2>/dev/null)
            case "$iclass" in
                08) mass=1 ;;
                02|0a|ff) hint=1 ;;
            esac
        done
        labels=$(cat "$node/product" "$node/manufacturer" 2>/dev/null | tr 'A-Z' 'a-z')
        case "$labels" in
            *modem*|*wwan*|*lte*|*4g*|*3g*|*hilink*|*huawei*|*qualcomm*|*quectel*|*fibocom*|*sierra*|*telit*|*simcom*|*zte*|*mobile*|*connect*)
                hint=1 ;;
        esac
        [ "$mass" = "1" ] && [ "$hint" = "0" ] && continue
        if [ "$hint" = "1" ] || [ "$mass" = "1" ]; then
            USB_NODE=$node
            USB_VENDOR=$vid
            USB_PRODUCT=$pid
            USB_MASS=$mass
            return 0
        fi
    done
    return 1
}

em_scan_net() {
    NET_NAME=
    # Сетевые интерфейсы выбранного USB-устройства (USB_NODE из em_scan_usb).
    if [ -n "${USB_NODE:-}" ]; then
        for netdir in "$USB_NODE"/net/* "$USB_NODE"/*/net/*; do
            [ -d "$netdir" ] || continue
            iface=${netdir##*/}
            case "$iface" in lo|wlan*|vlan*|sit*|dummy*|tun*|rmnet*|p2p*|ifb*) continue ;; esac
            NET_NAME=$iface
            return 0
        done
    fi
    # Резервный путь только без выбранного USB-устройства.
    [ -z "${USB_NODE:-}" ] || return 1
    for entry in /sys/class/net/*; do
        [ -e "$entry" ] || continue
        iface=${entry##*/}
        case "$iface" in lo|wlan*|vlan*|sit*|dummy*|tun*|rmnet*|p2p*|ifb*) continue ;; esac
        [ -r "$entry/device/uevent" ] || continue
        drv=$(awk -F= '/^DRIVER=/{print $2; exit}' "$entry/device/uevent" 2>/dev/null)
        case "$drv" in
            rndis_host|cdc_ether|cdc_ncm|huawei_cdc_ncm|f515_rndis|usbnet|cdc_mbim|qmi_wwan)
                NET_NAME=$iface
                return 0 ;;
        esac
    done
    return 1
}

em_scan_wdm() {
    WDM_NODE=
    for dev in /dev/cdc-wdm*; do
        if [ -c "$dev" ]; then WDM_NODE=$dev; return 0; fi
    done
    return 1
}

em_scan_tty() {
    TTY_NAME=
    for dev in /dev/ttyUSB*; do
        if [ -c "$dev" ]; then TTY_NAME=$dev; return 0; fi
    done
    return 1
}

em_modem_poll() {
    em_scan_usb
    em_scan_net
    em_scan_wdm
    em_scan_tty
    if [ -z "$NET_NAME" ] && [ -z "$WDM_NODE" ] && [ -z "$TTY_NAME" ] && [ "$USB_MASS" != "1" ]; then
        ST_PRESENT=0
        return 1
    fi
    ST_PRESENT=1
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
    {
        printf 'trips=%s\n' "$g_trips"
        printf 'pending=%s\n' "$g_pending"
        printf 'blocked=%s\n' "$g_blocked"
    } > "$GUARD_PATH" 2>/dev/null || true
    sync 2>/dev/null || true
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

em_insmod() {
    modname=$1
    altname=$(printf '%s' "$modname" | tr '-' '_')
    if lsmod 2>/dev/null | grep -q "^$modname " || lsmod 2>/dev/null | grep -q "^$altname "; then
        return 0
    fi
    image=
    for folder in "${EVOMOD_KMOD_DIR:-$BASE/kmod}" /vendor/lib/modules /system/lib/modules /data/local/tmp/evodeck/kmod; do
        if [ -f "$folder/$modname.ko" ]; then image=$folder/$modname.ko; break; fi
    done
    [ -n "$image" ] || return 2
    case "$image" in *.gz|*.xz|*.zst) note "сжатый модуль $image не поддерживается"; return 1 ;; esac
    vmagic=$(tr -c '[:print:]' '\n' < "$image" 2>/dev/null | grep '^vermagic=' | head -1 | cut -d= -f2-)
    release=$(uname -r 2>/dev/null)
    machine=$(uname -m 2>/dev/null || echo aarch64)
    if [ -n "$vmagic" ]; then
        case "$vmagic" in "$release"*) ;; *) note "модуль $modname: несовпадение vermagic"; return 1 ;; esac
        case "$vmagic" in *"$machine"*) ;; *) note "модуль $modname: чужая архитектура"; return 1 ;; esac
    fi
    guard_admit || return 1
    guard_pending "$modname"
    msg=$(insmod "$image" 2>&1)
    rc=$?
    if [ "$rc" = "0" ]; then
        guard_clear
        MOD_FAILS=0
        note "модуль $modname загружен"
        return 0
    fi
    guard_drop_pending
    MOD_FAILS=$((MOD_FAILS + 1))
    note "insmod $modname: $msg"
    if [ "$MOD_FAILS" -ge 4 ]; then
        guard_write "$(guard_get trips)" "" "ошибки загрузки модуля $modname"
    fi
    return 1
}

em_load_stack() {
    loaded=0
    for name in cdc-wdm cdc_ncm huawei_cdc_ncm f515_rndis usbserialmerged2 ppp_async; do
        em_insmod "$name"
        [ "$?" = "0" ] && loaded=1
    done
    [ "$loaded" = "1" ]
}

em_modeswitch_data_dir() {
    ms_dir=/dev/evodeck/modeswitch.d
    if [ -d "$ms_dir" ]; then return 0; fi
    archive=$APP_DIR/evo-modeswitch-config.bin
    [ -r "$archive" ] || return 1
    mkdir -p "$ms_dir" 2>/dev/null || return 1
    if command -v gzip >/dev/null 2>&1 && command -v tar >/dev/null 2>&1; then
        tar_tmp=/dev/evodeck/modeswitch.tar
        if gzip -dc "$archive" > "$tar_tmp" 2>/dev/null; then
            ( cd "$ms_dir" && tar -xf "$tar_tmp" ) >/dev/null 2>&1 || true
        fi
        rm -f "$tar_tmp" 2>/dev/null || true
    elif command -v tar >/dev/null 2>&1; then
        ( cd "$ms_dir" && tar -xzf "$archive" ) >/dev/null 2>&1 || true
    fi
    [ -d "$ms_dir" ]
}

em_switch_mode() {
    tool=
    for path in "$BIN/evo-modeswitch" "$BIN/huawei-modeswitch" "$BASE/bin/huawei-modeswitch"; do
        [ -x "$path" ] && { tool=$path; break; }
    done
    [ -n "$tool" ] || tool=$(command -v usb_modeswitch 2>/dev/null || true)
    [ -n "$tool" ] || { note "modeswitch: инструмент не найден"; return 1; }
    em_modeswitch_data_dir || true
    key=$(printf '%s:%s' "${USB_VENDOR:-}" "${USB_PRODUCT:-}" | tr 'A-F' 'a-f')
    cfg="/dev/evodeck/modeswitch.d/$key"
    note "переключение режима: $tool ($key)"
    (
        evo_se_open 2>/dev/null || true
        if [ -r "$cfg" ]; then
            cfg_text=$(cat "$cfg" 2>/dev/null)
            "$tool" -v "$USB_VENDOR" -p "$USB_PRODUCT" -f "$cfg_text"
            rc=$?
        else
            "$tool" -v "$USB_VENDOR" -p "$USB_PRODUCT" -K
            rc=$?
        fi
        evo_se_close 2>/dev/null || true
        exit "$rc"
    ) >/dev/null 2>&1 || true
    ticks=0
    while [ "$ticks" -lt 16 ]; do
        em_scan_usb || break
        [ "$USB_MASS" = "0" ] && return 0
        sleep 1
        ticks=$((ticks + 1))
    done
    em_scan_usb || return 1
    [ "$USB_MASS" = "0" ]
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

em_http_alive() {
    iface=$1
    command -v curl >/dev/null 2>&1 || return 1
    code=$(curl -s -o /dev/null --max-time 3 --interface "$iface" -w '%{http_code}' "$PROBE_URL" 2>/dev/null || true)
    case "$code" in 200|204|301|302|307|308|401|403) return 0 ;; esac
    return 1
}

em_internet_ok() {
    iface=$1
    [ -n "$iface" ] || return 1
    ping -c 1 -W 2 -I "$iface" "$PROBE_ADDR" >/dev/null 2>&1 && return 0
    em_http_alive "$iface"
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

em_nat_ensure() {
    ipt -t nat -C "$@" 2>/dev/null && return 0
    ipt -t nat -A "$@" 2>/dev/null || true
}

em_dns_chain_ok() {
    dns=$1
    [ "$(cat "$DNS_RECORD" 2>/dev/null)" = "$dns" ] || return 1
    ipt -t nat -C OUTPUT -p udp --dport 53 -j "$DNS_CHAIN" 2>/dev/null || return 1
    ipt -t nat -C OUTPUT -p tcp --dport 53 -j "$DNS_CHAIN" 2>/dev/null || return 1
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
    em_nat_ensure OUTPUT -p udp --dport 53 -j "$DNS_CHAIN"
    em_nat_ensure OUTPUT -p tcp --dport 53 -j "$DNS_CHAIN"
    printf '%s\n' "$dns" > "$DNS_RECORD" 2>/dev/null || true
}

em_dns_chain_down() {
    rm -f "$DNS_RECORD" 2>/dev/null || true
    command -v iptables >/dev/null 2>&1 || return 0
    ipt -t nat -D OUTPUT -p udp --dport 53 -j "$DNS_CHAIN" 2>/dev/null || true
    ipt -t nat -D OUTPUT -p tcp --dport 53 -j "$DNS_CHAIN" 2>/dev/null || true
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
    for entry in /sys/class/net/wlan* /sys/class/net/eth*; do
        [ -d "$entry" ] || continue
        cand=${entry##*/}
        [ "$cand" = "${ACTIVE_IF:-}" ] && continue
        case "$cand" in lo|vlan*|sit*|dummy*|tun*|rmnet*|p2p*|ifb*) continue ;; esac
        addr=$(em_ip_of "$cand")
        [ -n "$addr" ] || continue
        if em_internet_ok "$cand"; then return 0; fi
    done
    return 1
}

em_apply_priority() {
    if em_wifi_working; then
        # Wi-Fi/Ethernet с интернетом приоритетнее: не подменяем main-default и DNS.
        # NAT/firewall на модемном интерфейсе оставляем: он не меняет приоритет,
        # но проверка доступности модема идёт через него независимо от Wi-Fi.
        [ -n "${ACTIVE_IF:-}" ] && em_drop_dev_defaults "$ACTIVE_IF"
        em_dns_chain_down
        [ -n "${ACTIVE_IF:-}" ] && em_nat_up "$ACTIVE_IF"
    else
        if [ -n "${ACTIVE_IF:-}" ] && [ -n "${ACTIVE_IP:-}" ]; then
            em_route_install "$ACTIVE_IF" "$ACTIVE_GW" main "$METRIC_MODEM_MAIN"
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
    em_route_install "$dev" "$gw" "$ROUTE_TABLE" 15
    # Убираем прежние default этого интерфейса из main (например от DHCP-клиента).
    em_drop_dev_defaults "$dev"
    ip rule del pref "$PREF_FROM" 2>/dev/null || true
    ip rule del pref "$PREF_OIF" 2>/dev/null || true
    ip rule add pref "$PREF_FROM" from "$addr" table "$ROUTE_TABLE" 2>/dev/null || true
    ip rule add pref "$PREF_OIF" oif "$dev" table "$ROUTE_TABLE" 2>/dev/null || true
    ACTIVE_IF=$dev
    ACTIVE_IP=$addr
    ACTIVE_GW=$gw
    em_apply_priority
}

em_ppp_await_ip() {
    wait_limit=${EVOMOD_PPP_WAIT:-80}
    waited=0
    ACTIVE_IP=
    while :; do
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
    if [ -n "${ST_ATPORT:-}" ]; then
        for proc in /proc/[0-9]*; do
            [ -r "$proc/cmdline" ] || continue
            cli=$(tr '\000' ' ' < "$proc/cmdline" 2>/dev/null)
            case "$cli" in *pppd*"$ST_ATPORT"*) kill "${proc##*/}" 2>/dev/null || true ;; esac
        done
    elif em_pppd_alive; then
        kill $(pidof pppd 2>/dev/null) 2>/dev/null || true
    fi
}

em_net_down() {
    em_stop_pppd
    sleep 1
    if em_pppd_alive; then
        kill -9 $(pidof pppd 2>/dev/null) 2>/dev/null || true
    fi
    if [ -n "${WDM_NODE:-}" ] && command -v mbimcli >/dev/null 2>&1; then
        mbimcli -d "$WDM_NODE" --disconnect >/dev/null 2>&1 || true
    fi
    ip rule del pref "$PREF_FROM" 2>/dev/null || true
    ip rule del pref "$PREF_OIF" 2>/dev/null || true
    ip route flush table "$ROUTE_TABLE" 2>/dev/null || true
    if [ -n "${ACTIVE_IF:-}" ]; then
        em_drop_dev_defaults "$ACTIVE_IF"
        ip addr flush dev "$ACTIVE_IF" 2>/dev/null || true
    fi
    rm -f "$PPP_OPTS" 2>/dev/null || true
    if [ -n "${WDM_NODE:-}" ] && [ -n "${QMI_NET:-}" ] && command -v qmicli >/dev/null 2>&1; then
        qmicli -d "$WDM_NODE" --wds-stop-network="$QMI_NET" >/dev/null 2>&1 || true
    fi
    QMI_NET=
    em_dns_chain_down
    [ -n "${ACTIVE_IF:-}" ] && em_nat_down "$ACTIVE_IF"
    setprop net.dns1 "" 2>/dev/null || true
    setprop net.dns2 "" 2>/dev/null || true
}

em_dhcp_fetch() {
    iface=$1
    raw=
    if command -v busybox >/dev/null 2>&1 && busybox --list 2>/dev/null | grep -qx udhcpc; then
        raw=$(timeout 20 busybox udhcpc -i "$iface" -q -n -f -t 3 -T 2 2>&1) || true
    elif command -v udhcpc >/dev/null 2>&1; then
        raw=$(timeout 20 udhcpc -i "$iface" -q -n -f -t 3 -T 2 2>&1) || true
    elif command -v dhclient >/dev/null 2>&1; then
        raw=$(timeout 20 dhclient -1 "$iface" 2>&1) || true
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

em_web_signal() {
    gw=$1
    bars=$ST_BARS
    kind=$ST_TYPE
    if [ -n "$gw" ] && command -v curl >/dev/null 2>&1; then
        body=$(curl -s --max-time 3 "http://$gw/api/device/signal" 2>/dev/null || true)
        if [ -n "$body" ]; then
            rssi=$(em_int_value "$(em_xml_value "$body" rssi)")
            rsrp=$(em_int_value "$(em_xml_value "$body" rsrp)")
            mode=$(em_xml_value "$body" mode)
            level=
            case "$rsrp" in ''|*[!0-9-]*) ;; *) level=$rsrp ;; esac
            case "$rssi" in ''|*[!0-9-]*) ;; *) [ -n "$level" ] || level=$rssi ;; esac
            if [ -n "$level" ]; then
                if [ "$level" -ge -65 ] 2>/dev/null; then bars=5
                elif [ "$level" -ge -75 ] 2>/dev/null; then bars=4
                elif [ "$level" -ge -85 ] 2>/dev/null; then bars=3
                elif [ "$level" -ge -95 ] 2>/dev/null; then bars=2
                elif [ "$level" -ge -105 ] 2>/dev/null; then bars=1
                else bars=0
                fi
            fi
            case "$mode" in
                *LTE*|*4G*|*FDD*|*TDD*) kind=LTE ;;
                *NR*|*5G*) kind=5G ;;
                *UMTS*|*3G*|*WCDMA*|*HSDPA*) kind=3G ;;
                *GSM*|*2G*|*GPRS*|*EDGE*) kind=2G ;;
            esac
        fi
    fi
    ST_BARS=$bars
    ST_TYPE=$kind
}

em_web_hilink_info() {
    gw=$1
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

em_up_net() {
    ACTIVE_IF=$NET_NAME
    [ -n "$ACTIVE_IF" ] || return 1
    ST_STAGE=dhcp
    ip link set "$ACTIVE_IF" up 2>/dev/null || true
    em_wait_carrier "$ACTIVE_IF" 18 || true
    lease=$(em_dhcp_fetch "$ACTIVE_IF")
    ACTIVE_IP=$(printf '%s\n' "$lease" | awk '{print $1; exit}')
    ACTIVE_GW=$(printf '%s\n' "$lease" | awk '{print $2; exit}')
    dhcp_addr=$(em_ip_of "$ACTIVE_IF")
    if [ -z "$ACTIVE_IP" ]; then
        # Заводская подсеть HiLink; переопределяется переменными окружения.
        ACTIVE_IP=${EVOMOD_FALLBACK_IP:-192.168.8.100}
        ACTIVE_GW=${EVOMOD_FALLBACK_GW:-192.168.8.1}
        note "DHCP не ответил на $ACTIVE_IF, применён адрес по умолчанию"
    fi
    [ -n "$ACTIVE_GW" ] || ACTIVE_GW=${EVOMOD_FALLBACK_GW:-192.168.8.1}
    if [ "$dhcp_addr" != "$ACTIVE_IP" ]; then
        ip addr flush dev "$ACTIVE_IF" 2>/dev/null || true
        ip addr add "$ACTIVE_IP/24" dev "$ACTIVE_IF" 2>/dev/null || true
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
    em_routes_apply "$ACTIVE_IF" "$ACTIVE_IP" "$ACTIVE_GW"
    setprop net.dns1 "$ACTIVE_DNS" 2>/dev/null || true
    if em_internet_ok "$ACTIVE_IF"; then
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
    ST_BAD="проверка интернета не прошла"
    return 1
}

em_csq_bars() {
    value=$1
    case "$value" in ''|*[!0-9]*) printf '0'; return ;; 99) printf '0'; return ;; esac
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
    if ! em_locate_at; then em_unlock; ST_STAGE=at-port; ST_BAD="AT-порт не отвечает"; return 1; fi
    ST_ATPORT=$AT_PORT
    ST_STAGE=sim
    pin_reply=$(em_at_run "$AT_PORT" 1 'AT+CPIN?' 2>/dev/null || true)
    pin_upper=$(printf '%s' "$pin_reply" | tr 'a-z' 'A-Z')
    case "$pin_upper" in
        *READY*) ST_SIM=1 ;;
        *"SIM PIN"*) em_unlock; ST_SIM=0; ST_REG=0; ST_BAD="модем запросил PIN-код SIM"; return 1 ;;
        *) em_unlock; ST_SIM=0; ST_REG=0; ST_BAD="SIM-карта не готова"; return 1 ;;
    esac
    ST_STAGE=registration
    reg_ok=0
    for reg_cmd in 'AT+CREG?' 'AT+CGREG?' 'AT+CEREG?'; do
        reg_reply=$(em_at_run "$AT_PORT" 1 "$reg_cmd" 2>/dev/null || true)
        if printf '%s\n' "$reg_reply" | grep -Eq '^\+C(E|G)?REG: *([0-9]+ *, *)?(1|5)'; then
            reg_ok=1
        fi
    done
    ST_REG=$reg_ok
    csq_reply=$(em_at_run "$AT_PORT" 1 'AT+CSQ' 2>/dev/null || true)
    csq_val=$(printf '%s\n' "$csq_reply" | awk -F'[:,]' '/^\+CSQ:/ {gsub(/ /, "", $2); print $2; exit}')
    ST_BARS=$(em_csq_bars "$csq_val")
    cops_reply=$(em_at_run "$AT_PORT" 1 'AT+COPS?' 2>/dev/null || true)
    ST_OPER=$(printf '%s\n' "$cops_reply" | awk -F'"' '/^\+COPS:/ {print $2; exit}')
    act_val=$(printf '%s\n' "$cops_reply" | awk -F',' '/^\+COPS:/ {v=$4; gsub(/[^0-9]/, "", v); print v; exit}')
    ST_TYPE=$(em_net_kind_act "$act_val")
    if [ "$ST_REG" != "1" ]; then
        em_unlock
        ST_STAGE=registration
        ST_BAD="нет регистрации в сети"
        return 1
    fi
    ST_BAD=
    ST_STAGE=dial
    if ! command -v pppd >/dev/null 2>&1; then
        em_unlock
        ST_STAGE=ppp
        ST_BAD="pppd отсутствует"
        return 1
    fi
    dns_hint=$(em_at_run "$AT_PORT" 1 'AT+CGCONTRDP=1' 2>/dev/null || true)
    if [ "$CFG_APN_MODE" = "auto" ]; then
        apn_hint=$(em_at_run "$AT_PORT" 1 'AT+CGNAPN' 2>/dev/null || true)
        auto_apn=$(printf '%s\n' "$apn_hint" | awk -F'"' '/^\+CGNAPN:/ {print $2; exit}')
        [ -n "$auto_apn" ] || auto_apn=$(printf '%s\n' "$dns_hint" | awk -F'"' '/^\+CGCONTRDP:/ {print $2; exit}')
        if [ -z "$auto_apn" ]; then
            cgd_reply=$(em_at_run "$AT_PORT" 1 'AT+CGDCONT?' 2>/dev/null || true)
            auto_apn=$(printf '%s\n' "$cgd_reply" | awk -F'"' '/^\+CGDCONT:/ {print $4; exit}')
        fi
        [ -n "$auto_apn" ] && CFG_APN=$auto_apn
    fi
    em_unlock
    if ! pidof pppd >/dev/null 2>&1; then
        (
            umask 077
            printf 'connect %s\n' "$APP_DIR/evo-modem-dial.sh"
            printf 'nodefaultroute\nnoauth\nnoipdefault\nlocal\n'
            printf 'novj\nnovjccomp\nipcp-accept-local\nipcp-accept-remote\n'
            printf 'mtu 1420\nmru 1420\nlcp-echo-interval 20\nlcp-echo-failure 5\n'
            printf 'logfile %s\n' "$PPP_TRACE"
            if [ -n "$CFG_USER" ] || [ -n "$CFG_PASS" ]; then
                printf 'user "%s"\npassword "%s"\n' "$CFG_USER" "$CFG_PASS"
            fi
        ) > "$PPP_OPTS" 2>/dev/null || true
        EVODECK_APN="$CFG_APN" EVODECK_DIALED="$CFG_DIAL" \
            setsid pppd file "$PPP_OPTS" "$AT_PORT" 115200 </dev/null >/dev/null 2>&1 &
        note "pppd запущен на $AT_PORT"
    fi
    if ! em_ppp_await_ip; then
        em_stop_pppd
        rm -f "$PPP_OPTS" 2>/dev/null || true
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
    em_routes_apply ppp0 "$ACTIVE_IP" ""
    setprop net.dns1 "$ACTIVE_DNS" 2>/dev/null || true
    if em_internet_ok ppp0; then
        ST_STAGE=connected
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
    [ -n "$WDM_NODE" ] || { ST_BAD="нет устройства cdc-wdm"; return 1; }
    command -v mbimcli >/dev/null 2>&1 || { ST_BAD="mbimcli не установлен"; return 1; }
    ST_STAGE=mbim
    connect_out=$(mbimcli -d "$WDM_NODE" --connect="$CFG_APN" 2>&1) || { ST_BAD=$(printf '%s' "$connect_out" | tail -1); return 1; }
    cfg_out=$(mbimcli -d "$WDM_NODE" --query-ip-configuration 2>&1 || true)
    addr=$(printf '%s\n' "$cfg_out" | awk -F: '/IP address/ {gsub(/ /, "", $2); print $2; exit}')
    gw=$(printf '%s\n' "$cfg_out" | awk -F: '/Gateway/ {gsub(/ /, "", $2); print $2; exit}')
    dns=$(printf '%s\n' "$cfg_out" | awk -F: '/DNS server/ {gsub(/ /, "", $2); print $2; exit}')
    if [ -z "$addr" ]; then
        mbimcli -d "$WDM_NODE" --disconnect >/dev/null 2>&1 || true
        ST_BAD="MBIM не выдал IP"
        return 1
    fi
    ACTIVE_IF=${NET_NAME:-wwan0}
    ip link set "$ACTIVE_IF" up 2>/dev/null || true
    ip addr replace "$addr/32" dev "$ACTIVE_IF" 2>/dev/null || true
    [ -n "$gw" ] && ip route replace "$gw/32" dev "$ACTIVE_IF" 2>/dev/null || true
    ACTIVE_IP=$addr
    ACTIVE_GW=$gw
    ACTIVE_DNS=${dns:-$gw}
    ST_IFACE=$ACTIVE_IF
    ST_ADDR=$ACTIVE_IP
    ST_GW=$ACTIVE_GW
    ST_DNS=$ACTIVE_DNS
    ST_REG=1
    ST_SIM=1
    ST_STAGE=check
    ST_BAD=
    em_routes_apply "$ACTIVE_IF" "$ACTIVE_IP" "$ACTIVE_GW"
    setprop net.dns1 "$ACTIVE_DNS" 2>/dev/null || true
    if em_internet_ok "$ACTIVE_IF"; then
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
    [ -n "$WDM_NODE" ] || { ST_BAD="нет устройства cdc-wdm"; return 1; }
    command -v qmicli >/dev/null 2>&1 || { ST_BAD="qmicli не установлен"; return 1; }
    ST_STAGE=qmi
    start_out=$(qmicli -d "$WDM_NODE" --wds-start-network="apn=$CFG_APN" --client-no-release-cid 2>&1) || { ST_BAD=$(printf '%s' "$start_out" | tail -1); return 1; }
    QMI_NET=$(printf '%s' "$start_out" | awk -F: '/CID/ {print $2; exit}' | tr -cd '0-9')
    cfg_out=$(qmicli -d "$WDM_NODE" --wds-get-current-settings 2>&1 || true)
    addr=$(printf '%s\n' "$cfg_out" | awk -F: '/IPv4 address/ {gsub(/ /, "", $2); print $2; exit}')
    gw=$(printf '%s\n' "$cfg_out" | awk -F: '/IPv4 gateway/ {gsub(/ /, "", $2); print $2; exit}')
    dns=$(printf '%s\n' "$cfg_out" | awk -F: '/IPv4 DNS/ {gsub(/ /, "", $2); print $2; exit}')
    if [ -z "$addr" ]; then
        if [ -n "$QMI_NET" ]; then
            qmicli -d "$WDM_NODE" --wds-stop-network="$QMI_NET" >/dev/null 2>&1 || true
        fi
        QMI_NET=
        ST_BAD="QMI не выдал IP"
        return 1
    fi
    ACTIVE_IF=${NET_NAME:-wwan0}
    ip link set "$ACTIVE_IF" up 2>/dev/null || true
    ip addr replace "$addr/32" dev "$ACTIVE_IF" 2>/dev/null || true
    [ -n "$gw" ] && ip route replace "$gw/32" dev "$ACTIVE_IF" 2>/dev/null || true
    ACTIVE_IP=$addr
    ACTIVE_GW=$gw
    ACTIVE_DNS=${dns:-$gw}
    ST_IFACE=$ACTIVE_IF
    ST_ADDR=$ACTIVE_IP
    ST_GW=$ACTIVE_GW
    ST_DNS=$ACTIVE_DNS
    ST_REG=1
    ST_SIM=1
    ST_STAGE=check
    ST_BAD=
    em_routes_apply "$ACTIVE_IF" "$ACTIVE_IP" "$ACTIVE_GW"
    setprop net.dns1 "$ACTIVE_DNS" 2>/dev/null || true
    if em_internet_ok "$ACTIVE_IF"; then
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

em_signal_refresh() {
    case "$ACTIVE_MODE" in
        net) em_web_signal "$ST_GW" ;;
        mbim)
            if [ -n "$WDM_NODE" ] && command -v mbimcli >/dev/null 2>&1; then
                out=$(mbimcli -d "$WDM_NODE" --signal-query 2>&1 || true)
                rssi=$(em_int_value "$(printf '%s\n' "$out" | awk -F: '/RSSI/ {print $2; exit}')")
                case "$rssi" in
                    ''|*[!0-9-]*) ;;
                    *) ST_BARS=$((rssi >= -65 ? 5 : rssi >= -75 ? 4 : rssi >= -85 ? 3 : rssi >= -95 ? 2 : rssi >= -105 ? 1 : 0)) ;;
                esac
            fi ;;
        qmi)
            if [ -n "$WDM_NODE" ] && command -v qmicli >/dev/null 2>&1; then
                out=$(qmicli -d "$WDM_NODE" --nas-get-signal-info 2>&1 || true)
                rssi=$(em_int_value "$(printf '%s\n' "$out" | awk -F: '/RSSI/ {print $2; exit}')")
                case "$rssi" in
                    ''|*[!0-9-]*) ;;
                    *) ST_BARS=$((rssi >= -65 ? 5 : rssi >= -75 ? 4 : rssi >= -85 ? 3 : rssi >= -95 ? 2 : rssi >= -105 ? 1 : 0)) ;;
                esac
            fi ;;
        ppp)
            if em_pppd_alive; then
                if em_lock; then
                    for candidate in /dev/ttyUSB0 /dev/ttyUSB1 /dev/ttyUSB2 /dev/ttyUSB3; do
                        [ -c "$candidate" ] || continue
                        [ "$candidate" = "${ST_ATPORT:-}" ] && continue
                        if em_at_ready "$candidate"; then
                            csq=$(em_at_run "$candidate" 1 'AT+CSQ' 2>/dev/null || true)
                            val=$(printf '%s\n' "$csq" | awk -F'[:,]' '/^\+CSQ:/ {gsub(/ /, "", $2); print $2; exit}')
                            ST_BARS=$(em_csq_bars "$val")
                            break
                        fi
                    done
                    em_unlock
                fi
            fi ;;
    esac
}

# --- SMS/USSD --------------------------------------------------------------------------

em_web_gateway() {
    if [ -n "${ACTIVE_GW:-}" ]; then printf '%s' "$ACTIVE_GW"; return 0; fi
    ip route show table "$ROUTE_TABLE" 2>/dev/null | awk '/^default/ {for(i=1;i<=NF;i++) if($i=="via") {print $(i+1); exit}}'
}

em_web_login() {
    gw=$1
    mkdir -p "$PIDS" 2>/dev/null
    ck="$PIDS/web.cookie"
    hd="$PIDS/web.header"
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
    ck="$PIDS/web.cookie"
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
    while [ -z "$answer" ] && [ "$poll_n" -lt 4 ]; do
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
        printf '%s\n' "$reply"
        resp=$(em_xml_value "$reply" response)
        [ "$resp" = "OK" ] || return 1
    fi
}

em_sms_read() {
    if ! em_lock; then echo "MODEM_ERR at-busy"; return 1; fi
    if ! em_locate_at; then em_unlock; echo "MODEM_ERR no-at-port"; return 1; fi
    output=$(em_at_run "$AT_PORT" 2 'AT+CMGF=1' 'AT+CSCS="UCS2"' 'AT+CMGL="ALL"' 2>/dev/null || true)
    em_unlock
    printf '%s\n' "$output"
    case "$output" in *ERROR*) return 1 ;; esac
    return 0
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
    return 0
}

em_ussd_send() {
    hexcode=$1
    if ! em_lock; then echo "MODEM_ERR at-busy"; return 1; fi
    if ! em_locate_at; then em_unlock; echo "MODEM_ERR no-at-port"; return 1; fi
    output=$(em_at_ussd_req "$AT_PORT" "$hexcode" 2>/dev/null || true)
    em_unlock
    printf '%s\n' "$output"
    case "$output" in *ERROR*|'') return 1 ;; esac
    return 0
}

# --- управление подключением -----------------------------------------------------------

em_try_bring() {
    cfg_load
    [ "$CFG_ENABLED" = "1" ] || return 1
    ST_ENABLED=1
    ST_BAD=
    guard_admit || return 1
    em_modem_poll || { state_clear; ST_STAGE=search; ST_BAD="модем не найден"; return 1; }
    if [ "$ST_MODE" = "mass" ]; then
        ST_STAGE=modeswitch
        em_switch_mode || { ST_BAD="переключение из storage-режима не удалось"; return 1; }
        em_modem_poll || { ST_BAD="модем не определился"; return 1; }
    fi
    if [ -z "$NET_NAME" ] && [ -z "$TTY_NAME" ] && [ -z "$WDM_NODE" ]; then
        ST_STAGE=modules
        em_load_stack || true
        em_modem_poll || { ST_BAD="устройство не распознано"; return 1; }
    fi
    case "$ST_MODE" in
        net) em_up_net ;;
        ppp) em_up_ppp ;;
        mbim) em_mbim_up ;;
        qmi) em_qmi_up ;;
        *)
            if [ -n "$NET_NAME" ]; then em_up_net
            elif [ -n "$TTY_NAME" ]; then ST_MODE=ppp; em_up_ppp
            elif [ -n "$WDM_NODE" ]; then em_mbim_up || em_qmi_up
            else ST_BAD="неизвестный класс устройства"; return 1
            fi ;;
    esac || return 1
    guard_clear
    return 0
}

em_daemon() {
    stop_flag=0
    mkdir -p /dev/evodeck 2>/dev/null
    _dlock=/dev/evodeck/modem.daemon.lock
    if ! mkdir "$_dlock" 2>/dev/null; then
        _owner=$(cat "$_dlock/pid" 2>/dev/null || true)
        if [ -n "$_owner" ] && kill -0 "$_owner" 2>/dev/null; then
            exit 0
        fi
        rm -rf "$_dlock" 2>/dev/null || true
        mkdir "$_dlock" 2>/dev/null || exit 0
    fi
    printf '%s\n' "$$" > "$_dlock/pid" 2>/dev/null || true
    printf '%s\n' "$$" > /dev/evodeck/modem.pid 2>/dev/null || true
    trap 'rm -f /dev/evodeck/modem.pid 2>/dev/null; rm -rf /dev/evodeck/modem.daemon.lock 2>/dev/null' 0
    trap 'stop_flag=1' TERM INT HUP
    note "демон запущен"
    cfg_load
    if [ "$CFG_ENABLED" != "1" ]; then
        ST_ENABLED=0
        state_store
        exit 0
    fi
    ST_ENABLED=1
    if ! guard_admit; then
        state_store
        exit 0
    fi
    fails=0
    pause_until=0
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
            state_store
            if em_modem_poll; then
                pause_until=0
                continue
            fi
            sleep 5
            continue
        fi
        if [ -n "$ST_IFACE" ] && [ -n "$ST_ADDR" ]; then
            iface_gone=0
            if [ ! -d "/sys/class/net/$ST_IFACE" ]; then
                iface_gone=1
            else
                carrier=$(cat "/sys/class/net/$ST_IFACE/carrier" 2>/dev/null || true)
                [ "$carrier" = "0" ] && iface_gone=1
            fi
            if [ "$iface_gone" = "1" ]; then
                note "интерфейс пропал: $ST_IFACE"
                em_net_down
                state_clear
                fails=0
                em_try_bring || true
            else
                em_signal_refresh
                if em_internet_ok "$ST_IFACE"; then
                    fails=0
                    em_apply_priority
                else
                    fails=$((fails + 1))
                    if [ "$fails" -ge 4 ]; then
                        note "связь потеряна на $ST_IFACE"
                        em_net_down
                        state_clear
                        fails=0
                    fi
                fi
            fi
        else
            if em_try_bring; then
                fails=0
                last_problem=
                note "подключено: $ST_IFACE $ST_ADDR"
            else
                fails=$((fails + 1))
                problem="$ST_STAGE|$ST_BAD"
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
                    fails=0
                    note "пауза перед повтором 240с"
                fi
            fi
        fi
        state_store
        if [ -n "$ST_IFACE" ] && [ -n "$ST_ADDR" ]; then
            sleep 5
        else
            sleep 12
        fi
    done
    em_net_down
    note "демон завершён по сигналу"
}

em_stop_cli() {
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
                    case "$val" in /dev/ttyUSB[0-9]*) ST_ATPORT=$val ;; esac ;;
                cdc)
                    case "$val" in /dev/cdc-wdm[0-9]*) WDM_NODE=$val ;; esac ;;
                qmi_net) QMI_NET=$(printf '%s' "$val" | tr -cd '0-9') ;;
            esac
        done < "$STATE_PATH"
    fi
    em_net_down
    CFG_ENABLED=0
    ST_ENABLED=0
    state_clear
    state_store
    note "остановлено вручную"
}

CMD=${1:-status}
case "$CMD" in
    daemon)
        em_daemon ;;
    stop|down)
        em_stop_cli
        echo "MODEM_STOP_OK" ;;
    up|restart)
        cfg_load
        [ "$CFG_ENABLED" = "1" ] && ST_ENABLED=1
        if em_try_bring; then
            state_store
            echo "MODEM_UP_OK iface=$ST_IFACE ip=$ST_ADDR"
            exit 0
        fi
        state_store
        echo "MODEM_UP_FAIL stage=$ST_STAGE error=$ST_BAD" >&2
        exit 1 ;;
    status)
        cat "$STATE_PATH" 2>/dev/null || true ;;
    sms-list)
        cfg_load
        [ "$CFG_ENABLED" = "1" ] || { echo "MODEM_ERR disabled"; exit 1; }
        em_modem_poll || { echo "MODEM_ERR no-modem"; exit 1; }
        if [ "$ST_MODE" = "net" ] || [ "$CFG_KIND" = "net" ] || [ "$CFG_KIND" = "ncm" ] || [ "$CFG_KIND" = "rndis" ]; then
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
        if [ "$ST_MODE" = "net" ] || [ "$CFG_KIND" = "net" ] || [ "$CFG_KIND" = "ncm" ] || [ "$CFG_KIND" = "rndis" ]; then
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
        if [ "$ST_MODE" = "net" ] || [ "$CFG_KIND" = "net" ] || [ "$CFG_KIND" = "ncm" ] || [ "$CFG_KIND" = "rndis" ]; then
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
        echo "usage: $0 daemon|stop|up|restart|status|sms-list|sms-send|ussd" >&2
        exit 2 ;;
esac
exit 0
