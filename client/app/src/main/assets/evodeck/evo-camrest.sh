#!/system/bin/sh
# evo-camrest.sh <start|stop|restart|ensure|status> -- обход холодного старта ГУ на ACC off.
#
# Причина (docs/COLD-REBOOT-DIAGNOSIS.md, «Финальный диагноз 2026-12-09»): при ACC off вендорный
# EVS/AIS (android.hardware.automotive.evs@1.1-ais, init-сервис evs_driver) не замерзает:
#   try_to_freeze_tasks Binder:278_4 ... Freezing of tasks failed after 5.006 seconds
# Три такие попытки + ~6 с подготовки CarService > 21 с окна QNX -> AllReboot.
#
# Что делает watcher (режим run, поднимается из start через setsid):
#   * читает logcat CAR.POWER и ждёт строку
#       onApPowerStateChange state= PowerState state:1, param:2   (SHUTDOWN_PREPARE, ACC off)
#     подтверждает, что экран действительно погас (mWakefulness != Awake, до 3 с) -- старые строки
#     из буфера и ложные срабатывания так отсекаются; затем
#       am force-stop com.seres.dvr / com.seres.avm (только запущенные),
#       setprop ctl.stop ais_v4l2_proxy, setprop ctl.stop evs_driver
#     -- к первой попытке suspend (~6 с) процесса EVS нет, замораживать нечего;
#   * на state:0 (ON) / state:2 (CANCEL_SHUTDOWN) или mWakefulness=Awake -- ctl.start обратно,
#     ждёт EVS, затем поднимает регистратор (BootReceiver DVR -> DvrService) и проверяет, что
#     DvrService реально работает (3 попытки). AVM (persistent) трогает, только если его нет.
# Watcher ничего не опрашивает в обычном режиме: blocking read из logcat замерзает штатно.
#
# Режимы:
#   start    -- поднять watcher (идемпотентно), status=on
#   stop     -- убить watcher, вернуть EVS/прокси и регистратор, status=off
#   restart  -- stop + start
#   ensure   -- страховка (PowerGate на SCREEN_ON): если сервисы не running, висит маркер
#               «мы остановили» или регистратор не работает -- фоновый recover; watcher не трогает
#   recover  -- (внутренний, фон) поднять EVS/AVM/DVR с ожиданием и проверкой
#   status   -- печать состояния
# Журнал: /data/local/tmp/evo-camrest.log (переживает холодный старт).
# Тест без сборки: touch /data/local/tmp/evo-camrest.noclients -- не трогать DVR/AVM.

MODE="${1:-}"
DIR=$(dirname "$0")
SELF="$DIR/evo-camrest.sh"
[ -f "$SELF" ] || SELF="$0"
TMP=/data/local/tmp
LOG="$TMP/evo-camrest.log"
NOCLIENTS="$TMP/evo-camrest.noclients"
PIDS=/dev/evodeck
mkdir -p "$PIDS" 2>/dev/null; chmod 777 "$PIDS" 2>/dev/null
PIDFILE="$PIDS/evo-camrest.pid"
STOPPED="$PIDS/evo-camrest.stopped"   # tmpfs: «EVS остановлен нами», содержимое -- кого гасили
STATUS_FILE="$DIR/status-acc_camrest"

EVS_PROC=android.hardware.automotive.evs@1.1-ais
SVC_EVS=evs_driver
SVC_PROXY=ais_v4l2_proxy
DVR=com.seres.dvr
AVM=com.seres.avm
DVR_SERVICE=com.seres.dvr/.service.DvrService
AVM_SERVICE=com.seres.avm/com.seres.androidavm.service.AvmService
LOGCAT_TAG=CAR.POWER

log() {
    if [ -f "$LOG" ]; then
        _sz=$(wc -c < "$LOG" 2>/dev/null)
        [ "${_sz:-0}" -gt 262144 ] && mv -f "$LOG" "$LOG.1" 2>/dev/null
    fi
    _up=$(cut -d' ' -f1 /proc/uptime 2>/dev/null)
    echo "$(date '+%m-%d %H:%M:%S' 2>/dev/null) up=$_up [$$] $*" >> "$LOG" 2>/dev/null
    chmod 666 "$LOG" 2>/dev/null
}

svc() { getprop "init.svc.$1" 2>/dev/null; }

wakefulness() {
    dumpsys power 2>/dev/null | sed -n 's/^ *mWakefulness=\([A-Za-z]*\).*/\1/p' | head -1
}

snap_evs() {
    _p=$(pidof "$EVS_PROC" 2>/dev/null); _p=${_p%% *}
    [ -n "$_p" ] || { log "  evs: нет процесса"; return 0; }
    for _t in /proc/"$_p"/task/*; do
        [ -d "$_t" ] || continue
        _st=$(cut -d' ' -f3 "$_t/stat" 2>/dev/null)
        log "  evs pid=$_p tid=${_t##*/} $(cat "$_t/comm" 2>/dev/null) st=$_st wchan=$(cat "$_t/wchan" 2>/dev/null)"
    done
}

watcher_pid() {
    _w=$(cat "$PIDFILE" 2>/dev/null)
    [ -n "$_w" ] && [ -d "/proc/$_w" ] && grep -qs 'evo-camrest' "/proc/$_w/cmdline" && echo "$_w"
}

# ---- сон: снять клиентов и EVS --------------------------------------------------------------
do_prepare() {
    log "PREPARE (ACC off): $1"
    if [ -f "$DIR/sysrq-on" ] || [ -f "$DIR/../sysrq-on" ]; then
        # диагностика: дамп заблокированных задач в kmsg на 2/6/10/14/18-й секунде
        # (freeze начинается примерно на 9-й секунде после state:1)
        echo 1 > /proc/sys/kernel/sysrq 2>/dev/null
        ( sleep 2; echo w > /proc/sysrq-trigger 2>/dev/null
          sleep 4; echo w > /proc/sysrq-trigger 2>/dev/null
          sleep 4; echo w > /proc/sysrq-trigger 2>/dev/null
          sleep 4; echo w > /proc/sysrq-trigger 2>/dev/null
          sleep 4; echo w > /proc/sysrq-trigger 2>/dev/null ) &
    fi
    if [ -f "$DIR/early-suspend" ] || [ -f "$DIR/../early-suspend" ]; then
        # эксперимент: усыпить гостя сразу, до гашения общих бэкендов QNX
        log "  EARLY SUSPEND: echo mem"
        ( echo mem > /sys/power/state 2>/dev/null ) &
        return 0
    fi
    snap_evs
    _who=""
    if [ -f "$NOCLIENTS" ]; then
        log "  клиенты не трогаем ($NOCLIENTS)"
    else
        for _pkg in "$DVR" "$AVM"; do
            if [ -n "$(pidof "$_pkg" 2>/dev/null)" ]; then
                am force-stop "$_pkg" 2>/dev/null
                _who="$_who $_pkg"
                log "  force-stop $_pkg"
            fi
        done
    fi
    echo "$_who" > "$STOPPED" 2>/dev/null
    setprop ctl.stop "$SVC_PROXY"
    setprop ctl.stop "$SVC_EVS"
    _n=0
    while [ "$_n" -lt 30 ]; do
        [ "$(svc $SVC_EVS)" = stopped ] && [ -z "$(pidof "$EVS_PROC" 2>/dev/null)" ] && break
        sleep 0.1; _n=$((_n+1))
    done
    log "  $SVC_EVS=$(svc $SVC_EVS) $SVC_PROXY=$(svc $SVC_PROXY) (ждали ${_n}×0.1 с)"
    [ -n "$(pidof "$EVS_PROC" 2>/dev/null)" ] && { log "  EVS НЕ ЗАВЕРШИЛСЯ:"; snap_evs; }
    return 0
}

# ---- пробуждение / откат: вернуть всё --------------------------------------------------------
# Проверено 2026-12-20 (жалоба «регистратор не запустился после магазина», docs/SLEEP-FIX.md §camrest):
#   * com.seres.avm -- persistent (uid 1000): am force-stop его НЕ убивает (pid прожил 2 ч 51 мин
#     через сон). Старый do_wake слал ему am start-foreground-service, а AvmService не foreground ->
#     через 10 с RemoteServiceException, краш + ANR AVM (Dropbox system_app_crash 20:10:07).
#   * do_wake стартовал DvrService в ту же секунду, что ctl.start evs_driver, не дожидаясь EVS,
#     и не проверял результат (am возвращает 0 и на «Error: ... not found»).
# Теперь: ждём EVS, AVM трогаем только если процесса нет (обычный startservice), DVR поднимаем
# штатным путём загрузки (BootReceiver -> DvrService) и проверяем, что сервис реально жив.
am_ok() {
    # am почти всегда возвращает 0: ошибку видно только по тексту.
    _o=$(timeout -s KILL 10 am "$@" 2>&1)
    case "$_o" in *Error*|*error:*|*Exception*|*"not found"*) log "  am $*: $_o"; return 1 ;; esac
    return 0
}

dvr_alive() {
    [ -n "$(pidof "$DVR" 2>/dev/null)" ] || return 1
    timeout -s KILL 8 dumpsys activity services "$DVR" 2>/dev/null | grep -q 'DvrService'
}

wait_evs() {
    _n=0
    while [ "$_n" -lt 50 ]; do
        [ "$(svc $SVC_EVS)" = running ] && [ "$(svc $SVC_PROXY)" = running ] \
            && [ -n "$(pidof "$EVS_PROC" 2>/dev/null)" ] && break
        sleep 0.2; _n=$((_n+1))
    done
    # HAL поднялся -- даём ему открыть камеры до клиентов.
    sleep 2
}

# Регистратор: штатный путь загрузки (BOOT_COMPLETED -> BootReceiver -> DvrService), затем
# прямой старт сервиса. root может слать защищённый broadcast явному компоненту.
ensure_dvr() {
    dvr_alive && { log "  dvr: уже работает ($1)"; return 0; }
    for _try in 1 2 3; do
        if [ "$_try" = 1 ]; then
            am_ok broadcast -a android.intent.action.BOOT_COMPLETED -n "$DVR/.receiver.BootReceiver" \
                -f 0x10000020 >/dev/null   # RECEIVER_FOREGROUND | INCLUDE_STOPPED_PACKAGES
        else
            am_ok start-foreground-service -n "$DVR_SERVICE" >/dev/null \
                || am_ok startservice -n "$DVR_SERVICE" >/dev/null
        fi
        _n=0
        while [ "$_n" -lt 8 ]; do
            sleep 1; _n=$((_n+1))
            dvr_alive && { log "  dvr: поднят попытка=$_try за ${_n} с ($1)"; return 0; }
        done
    done
    log "  dvr: НЕ ПОДНЯЛСЯ после 3 попыток ($1)"
    return 1
}

ensure_avm() {
    # persistent: AMS поднимает его сам; вмешиваемся, только если процесса нет вовсе.
    [ -n "$(pidof "$AVM" 2>/dev/null)" ] && return 0
    am_ok startservice -n "$AVM_SERVICE" >/dev/null
    log "  avm: процесса не было -> startservice ($1)"
}

RECOVER_LOCK="$PIDS/evo-camrest.recover"
# Фоновый `recover` (отвязан от вызывающего root-shell); второй параллельный не запускаем.
spawn_recover() {
    _l=$(cat "$RECOVER_LOCK" 2>/dev/null)
    if [ -n "$_l" ] && [ -d "/proc/$_l" ] && grep -qs 'evo-camrest' "/proc/$_l/cmdline"; then
        log "recover уже идёт (pid $_l): $1"; return 0
    fi
    if command -v setsid >/dev/null 2>&1; then
        setsid sh "$SELF" recover "$1" </dev/null >/dev/null 2>&1 &
    else
        nohup sh "$SELF" recover "$1" </dev/null >/dev/null 2>&1 &
    fi
}

do_wake() {
    # Тот же замок, что у recover: страховка ensure не стартует DVR параллельно с watcher.
    echo $$ > "$RECOVER_LOCK" 2>/dev/null; chmod 666 "$RECOVER_LOCK" 2>/dev/null
    _who=$(cat "$STOPPED" 2>/dev/null)
    _had=0; [ -f "$STOPPED" ] && _had=1
    for _s in "$SVC_PROXY" "$SVC_EVS"; do
        [ "$(svc "$_s")" = running ] || setprop ctl.start "$_s"
    done
    rm -f "$STOPPED" 2>/dev/null
    log "WAKE: $1 marker=$_had stopped='$_who'"
    wait_evs
    log "  $SVC_EVS=$(svc $SVC_EVS) $SVC_PROXY=$(svc $SVC_PROXY) evs_pid=$(pidof "$EVS_PROC" 2>/dev/null)"
    if [ ! -f "$NOCLIENTS" ]; then
        ensure_avm "wake"
        # DVR поднимаем всегда (не только если гасили мы): после сна он должен работать.
        ensure_dvr "wake"
    fi
    rm -f "$RECOVER_LOCK" 2>/dev/null
    return 0
}

# ---- watcher ----------------------------------------------------------------------------------
run_watcher() {
    trap 'log "watcher TERM"; exit 0' TERM INT HUP
    log "watcher start (pid $$)"
    while :; do
        logcat -b all -v brief -T 1 -s "$LOGCAT_TAG" 2>/dev/null | {
            asleep=0
            while :; do
                if [ "$asleep" = 1 ]; then
                    # EVS остановлен: ждём ON/CANCEL, раз в 10 с сверяемся с экраном
                    # (в настоящем suspend процесс заморожен и не тикает).
                    if ! read -t 10 -r line; then
                        # Код возврата read одинаков для таймаута и EOF (mksh) -- EOF узнаём по
                        # тому, что СВОЕГО logcat больше нет: он ребёнок этого shell ($$ в
                        # подоболочке конвейера -- pid watcher'а); чужой logcat CAR.POWER не в счёт.
                        pgrep -P "$$" -f "$LOGCAT_TAG" >/dev/null 2>&1 || break
                        if [ "$(wakefulness)" = Awake ]; then
                            do_wake "mWakefulness=Awake"; asleep=0
                        fi
                        # Если это был EOF, а logcat ещё не успел исчезнуть, read вернётся сразу:
                        # пауза не даёт циклу крутиться вхолостую.
                        sleep 1
                        continue
                    fi
                else
                    read -r line || break
                fi
                case "$line" in
                    *onApPowerStateChange*) ;;
                    *) continue ;;
                esac
                case "$line" in
                    *" state:1,"*)
                        [ "$asleep" = 1 ] && continue
                        _n=0; _wf=""
                        while [ "$_n" -lt 12 ]; do
                            _wf=$(wakefulness)
                            [ -n "$_wf" ] && [ "$_wf" != Awake ] && break
                            sleep 0.25; _n=$((_n+1))
                        done
                        if [ "$_wf" = Awake ]; then
                            log "state:1, но экран Awake -- пропуск (старая строка?): $line"
                        else
                            do_prepare "$line (wakefulness=$_wf)"; asleep=1
                        fi
                        ;;
                    *" state:0,"*|*" state:2,"*)
                        if [ "$asleep" = 1 ] || [ -f "$STOPPED" ]; then
                            do_wake "$line"; asleep=0
                        fi
                        ;;
                esac
            done
        }
        log "logcat завершился -- перезапуск через 1 с"
        sleep 1
    done
}

START_LOCK="$PIDS/evo-camrest.start.lock"
# Лок на запуск watcher'а: два одновременных start (тумблер + хранитель) иначе подняли бы два
# watcher'а. mkdir атомарен; держатель мёртв или не записал pid за ~2 с -- лок снимается.
start_lock() {
    _n=0
    while ! mkdir "$START_LOCK" 2>/dev/null; do
        _h=$(cat "$START_LOCK/pid" 2>/dev/null)
        case "$_h" in
            ''|*[!0-9]*) [ "$_n" -ge 20 ] && rm -rf "$START_LOCK" 2>/dev/null ;;
            *) [ -d "/proc/$_h" ] || rm -rf "$START_LOCK" 2>/dev/null ;;
        esac
        _n=$((_n+1))
        [ "$_n" -gt 50 ] && return 1
        sleep 0.1
    done
    echo $$ > "$START_LOCK/pid" 2>/dev/null
    return 0
}
start_unlock() {
    [ "$(cat "$START_LOCK/pid" 2>/dev/null)" = "$$" ] && rm -rf "$START_LOCK" 2>/dev/null
    return 0
}

start_watcher() {
    _w=$(watcher_pid)
    if [ -n "$_w" ]; then
        echo "already running pid=$_w"
        return 0
    fi
    start_lock || { log "START: лок запуска занят"; return 1; }
    # Под локом заново: параллельный start мог уже поднять watcher.
    _w=$(watcher_pid)
    if [ -n "$_w" ]; then
        start_unlock
        echo "already running pid=$_w"
        return 0
    fi
    if command -v setsid >/dev/null 2>&1; then
        setsid sh "$SELF" run </dev/null >/dev/null 2>&1 &
    else
        nohup sh "$SELF" run </dev/null >/dev/null 2>&1 &
    fi
    _n=0
    while [ "$_n" -lt 20 ]; do
        _w=$(watcher_pid); [ -n "$_w" ] && break
        sleep 0.1; _n=$((_n+1))
    done
    start_unlock
    [ -n "$_w" ]
}

stop_watcher() {
    _w=$(watcher_pid)
    if [ -n "$_w" ]; then
        # setsid -> watcher лидер группы: гасим группу целиком (logcat, read, sleep).
        kill -TERM -- "-$_w" 2>/dev/null || kill -TERM "$_w" 2>/dev/null
        pkill -TERM -P "$_w" 2>/dev/null
        _n=0
        while [ -d "/proc/$_w" ] && [ "$_n" -lt 10 ]; do sleep 0.2; _n=$((_n+1)); done
        [ -d "/proc/$_w" ] && { kill -KILL -- "-$_w" 2>/dev/null; kill -KILL "$_w" 2>/dev/null; }
    fi
    rm -f "$PIDFILE" 2>/dev/null
}

case "$MODE" in
    run)
        # Второй watcher не нужен: живой уже читает logcat.
        _o=$(watcher_pid)
        if [ -n "$_o" ] && [ "$_o" != "$$" ]; then
            log "watcher уже есть (pid $_o) -- выход"
            exit 0
        fi
        echo $$ > "$PIDFILE" 2>/dev/null; chmod 666 "$PIDFILE" 2>/dev/null
        run_watcher
        ;;
    recover)
        # Фоновый подъём (spawn_recover): EVS + AVM + DVR с ожиданием и проверкой.
        echo $$ > "$RECOVER_LOCK" 2>/dev/null; chmod 666 "$RECOVER_LOCK" 2>/dev/null
        if [ -f "$STOPPED" ] || [ "$(svc $SVC_EVS)" != running ] || [ "$(svc $SVC_PROXY)" != running ]; then
            do_wake "${2:-recover}"
        elif [ ! -f "$NOCLIENTS" ]; then
            ensure_avm "${2:-recover}"
            ensure_dvr "${2:-recover}"
        fi
        rm -f "$RECOVER_LOCK" 2>/dev/null
        ;;
    start)
        [ -f "$DIR/killed" ] && { echo "APPLY_SKIP killed"; exit 0; }
        # Остался маркер (watcher убили посреди сна) -- сначала вернуть EVS (в фоне).
        [ -f "$STOPPED" ] && spawn_recover "start: найден маркер остановки"
        if start_watcher; then
            echo on > "$STATUS_FILE" 2>/dev/null; chmod 666 "$STATUS_FILE" 2>/dev/null
            log "START watcher pid=$(watcher_pid)"
            echo "APPLY_OK acc_camrest on"
        else
            log "START FAIL: watcher не поднялся"
            echo "APPLY_FAIL acc_camrest watcher not started"
            exit 1
        fi
        ;;
    stop)
        stop_watcher
        # EVS -- сразу (быстро), клиенты -- в фоне, чтобы не держать вызов тумблера.
        for _s in "$SVC_PROXY" "$SVC_EVS"; do
            [ "$(svc "$_s")" = running ] || setprop ctl.start "$_s"
        done
        spawn_recover "stop"
        echo off > "$STATUS_FILE" 2>/dev/null; chmod 666 "$STATUS_FILE" 2>/dev/null
        log "STOP: watcher снят, $SVC_EVS=$(svc $SVC_EVS) $SVC_PROXY=$(svc $SVC_PROXY)"
        echo "APPLY_OK acc_camrest off"
        ;;
    restart)
        sh "$SELF" stop >/dev/null 2>&1
        exec sh "$SELF" start
        ;;
    ensure)
        # Страховка SCREEN_ON: EVS не running / висит маркер / регистратор не работает -> фоновый
        # подъём (до ~30 с, дольше таймаута root-вызова приложения).
        _dvr=up
        [ -f "$NOCLIENTS" ] || dvr_alive || _dvr=DOWN
        if [ -f "$STOPPED" ] || [ "$(svc $SVC_EVS)" != running ] || [ "$(svc $SVC_PROXY)" != running ] \
            || [ "$_dvr" = DOWN ]; then
            spawn_recover "ensure (страховка SCREEN_ON) dvr=$_dvr"
            echo "APPLY_OK acc_camrest ensure recovering $SVC_EVS=$(svc $SVC_EVS) $SVC_PROXY=$(svc $SVC_PROXY) dvr=$_dvr"
        else
            echo "APPLY_OK acc_camrest ensure $SVC_EVS=$(svc $SVC_EVS) $SVC_PROXY=$(svc $SVC_PROXY) dvr=$_dvr"
        fi
        ;;
    status)
        echo "watcher=$(watcher_pid) $SVC_EVS=$(svc $SVC_EVS) $SVC_PROXY=$(svc $SVC_PROXY) stopped_marker=$([ -f "$STOPPED" ] && echo yes || echo no) dvr=$(dvr_alive && echo up || echo DOWN) avm=$(pidof $AVM) status=$(cat "$STATUS_FILE" 2>/dev/null)"
        ;;
    *)
        echo "APPLY_FAIL unknown mode: $MODE (start|stop|restart|ensure|recover|status)"
        exit 1
        ;;
esac
exit 0
