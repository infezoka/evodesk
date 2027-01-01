#!/system/bin/sh
# evo-common.sh — общая часть apply-скриптов EvoDeck: пути, атомарные статусы, журнал,
# kill-switch, лок инжекта по хосту и возврат SELinux Enforcing после permissive-окна.
# Файлы раскладывает AdbShell.stage(): скрипты -> apply/, evo.dex -> agents/, инжекторы -> bin/.
#
# Подключение (после set -u, до переменных скрипта):
#   DIR=$(cd "$(dirname "$0")" && pwd)
#   [ -r "$DIR/evo-common.sh" ] || { echo "APPLY_FAIL no evo-common.sh"; exit 1; }
#   . "$DIR/evo-common.sh"
# Проверка — до `.`: это спецвстроенная команда, в mksh/dash её ошибка завершает скрипт сразу,
# и `. lib || ...` до ветки не доходит (вместо строки APPLY_* — текст ошибки shell).
# Скрипт задаёт после подключения:
#   TAG     — имя в строках APPLY_* (evo-keys, evo-dialplus, ...);
#   LOG     — журнал apply (по умолчанию /dev/null; файл можно задать);
# Итог работы — одна строка APPLY_OK / APPLY_SKIP / APPLY_FAIL (её показывает приложение).

umask 022

BASE=/data/local/tmp/evodeck
AGENTS=$BASE/agents
BIN=$BASE/bin
RUN=$BASE/run
LOGS=$BASE/logs
# tmpfs: ядро чистит его на каждой загрузке, поэтому pid-маркеры и локи здесь не переживают ребут.
PIDS=/dev/evodeck
# Реестр SELinux-hold и локи инжекта (docs/SELINUX-HOLD.md) — отдельно от $PIDS: тот 777 (туда пишут
# heartbeat хуки из чужих uid), и чужой процесс мог бы подложить «живой» hold. Здесь пишет только root.
HOLDS=/dev/evodeck-hold

DIR=${DIR:-$(cd "$(dirname "$0")" && pwd)}
TAG=${TAG:-evo}
LOG=${LOG:-/dev/null}

# Состояние, которое функции отдают через переменные (не через $(...): см. evo_lock).
CMD=
PID=
RC=
OLD=
EVO_VAL=
EVO_LOCK=
_evo_lown=0      # лок взяли МЫ (чужой не снимаем)
_evo_se=0        # мы сняли enforcing и ещё не вернули
_evo_t0=         # эпоха и аптайм первой строки журнала: дальше время без fork на `date`
_evo_u0=
_evo_pm=0        # pid-маркер вне tmpfs: сверяем его загрузку (_evo_mark_check)
_evo_bid=        # boot_id текущей загрузки
_evo_bootf=      # $RUN/<TAG>.mark-boot: в какой загрузке маркер обнуляли/подтверждали мы

# Создаём/правим права только у отсутствующих каталогов: повторный mkdir/chmod на каждом
# запуске скрипта — лишние метаданные флэша.
for _d in "$AGENTS" "$BIN" "$RUN" "$LOGS" "$PIDS" "$HOLDS"; do
    if [ ! -d "$_d" ]; then
        mkdir -p "$_d" 2>/dev/null
        case "$_d" in
            "$RUN"|"$LOGS"|"$PIDS") chmod 777 "$_d" 2>/dev/null ;;
            *) chmod 755 "$_d" 2>/dev/null ;;
        esac
    fi
done
[ -d "$BASE" ] || chmod 755 "$BASE" 2>/dev/null

evo_sleep() { sleep 0.5 2>/dev/null || sleep 1; }

# on|off|apply -> $CMD; иное -- usage и выход 2.
evo_cmd() {
    CMD=${1:-}
    case "$CMD" in
        on|off|apply) ;;
        *) echo "APPLY_FAIL usage: $0 on|off|apply"; exit 2 ;;
    esac
}

# Kill-switch: $DIR/killed -- никаких действий (A5 в docs/COLD-REBOOT-DIAGNOSIS.md).
evo_killed() {
    if [ -f "$DIR/killed" ]; then
        echo "APPLY_SKIP killed"
        exit 0
    fi
}

# Первая строка файла -> $EVO_VAL. read встроенный (без fork), строку без \n тоже читает.
evo_read() {
    EVO_VAL=
    { read -r EVO_VAL < "$1"; } 2>/dev/null
    return 0
}

# Значение $1 в файлы $2...: во временный рядом и rename (в одном каталоге он атомарен), чтобы два
# писателя не смешали байты, а агент не прочитал полфайла. 666 -- агенты читают из uid.
evo_put() {
    _ev=$1
    shift
    for _ef in "$@"; do
        evo_read "$_ef"
        [ "$EVO_VAL" = "$_ev" ] && continue
        if ! { printf '%s\n' "$_ev" > "$_ef.new.$$" && chmod 666 "$_ef.new.$$" &&
                mv -f "$_ef.new.$$" "$_ef"; } 2>/dev/null; then
            rm -f "$_ef.new.$$" 2>/dev/null
            { printf '%s\n' "$_ev" > "$_ef"; } 2>/dev/null
            chmod 666 "$_ef" 2>/dev/null
        fi
    done
    return 0
}

# Значение $1 в файлы $2... НА МЕСТЕ (тот же inode, без rename) -- для run/*-status, которые
# агент читает живьём. Хосты агентов -- system_app: под Enforcing open() файла в /data/local/tmp
# им запрещён, поэтому агент держит статус открытым с инжекта, а mv из evo_put подменил бы inode
# и агент так и видел бы старое значение (docs/ARCHITECTURE.md). Запись -- один printf.
evo_put_live() {
    _ev=$1
    shift
    for _ef in "$@"; do
        evo_read "$_ef"
        [ "$EVO_VAL" = "$_ev" ] && continue
        { printf '%s\n' "$_ev" > "$_ef"; } 2>/dev/null
        chmod 666 "$_ef" 2>/dev/null
    done
    return 0
}

# Журнал создаём заранее и открываем на запись: агент дописывает его из процесса хоста, а
# создать файл сам может не суметь.
# Строки evo_log пишутся всегда: по метке запуска и `installed` скрипты узнают, что помощник
# поднялся, а по INJECT_FAIL — причину отказа. Тумблер (script-log.on в run/) включает только
# объёмное: хвосты logcat, вывод инжектора и журналы хуков.
evo_log_enabled() { [ -f "$RUN/script-log.on" ]; }

evo_log_init() {
    [ "$LOG" = /dev/null ] && return 0
    [ -f "$LOG" ] || { : > "$LOG"; } 2>/dev/null
    chmod 666 "$LOG" 2>/dev/null
    return 0
}

# Строка «<эпоха> [apply] текст». `date` -- один раз на запуск, дальше время считаем по
# /proc/uptime встроенным read.
evo_log() {
    [ "$LOG" = /dev/null ] && return 0
    _lu=
    { read -r _lu _lr < /proc/uptime; } 2>/dev/null
    _lu=${_lu%%.*}
    case "$_lu" in ''|*[!0-9]*) _lu=0 ;; esac
    if [ -z "$_evo_t0" ]; then
        _evo_t0=$(date +%s 2>/dev/null)
        case "$_evo_t0" in ''|*[!0-9]*) _evo_t0=0 ;; esac
        _evo_u0=$_lu
    fi
    { printf '%s [apply] %s\n' "$((_evo_t0 + _lu - _evo_u0))" "$*" >> "$LOG"; } 2>/dev/null
    return 0
}

# pid хоста $1 -> $PID (первый из pidof). Хост может ещё стартовать: ждём до ~6 с.
evo_wait_pid() {
    PID=
    _wn=0
    while :; do
        PID=$(pidof "$1" 2>/dev/null)
        PID=${PID%%[!0-9]*}
        [ -n "$PID" ] && return 0
        _wn=$((_wn + 1))
        [ "$_wn" -ge 12 ] && return 1
        evo_sleep
    done
}

# Лок инжекта по хосту $1: два инжектора в один процесс одновременно роняют его. Путь
# $HOLDS/evo-inject-<хост>.lock, внутри pid держателя. mkdir атомарен. Держатель мёртв —
# лок ничей и снимается сразу; pid за ~5 с так и не записан — тоже. Живой держатель дольше ~45 с
# — код 1 (APPLY_FAIL), чужой лок не отбираем.
# После лока функции не зовём внутри $(...): подоболочка с ловушкой EXIT сняла бы лок раньше.
evo_lock() {
    EVO_LOCK=$HOLDS/evo-inject-$1.lock
    _ln=0
    _lz=0
    while ! mkdir "$EVO_LOCK" 2>/dev/null; do
        _ln=$((_ln + 1))
        [ "$_ln" -gt 90 ] && return 1
        evo_read "$EVO_LOCK/pid"
        if [ -n "$EVO_VAL" ]; then
            _lz=0
            # Не число (битый файл) -- держателя тоже нет. Снимаем, только если в pid всё тот же
            # мертвец: двое ждущих видят его одновременно, и второй иначе снёс бы лок, который
            # первый только что взял.
            case "$EVO_VAL" in *[!0-9]*) _lh= ;; *) _lh=$EVO_VAL ;; esac
            _ld=$EVO_VAL
            if [ -z "$_lh" ] || ! _evo_same_proc "$EVO_LOCK" "$_lh"; then
                evo_read "$EVO_LOCK/pid"
                if [ "$EVO_VAL" = "$_ld" ]; then
                    evo_log "lock $1: holder $_ld dead, removing"
                    rm -rf "$EVO_LOCK" 2>/dev/null
                fi
                continue
            fi
        else
            _lz=$((_lz + 1))
            if [ "$_lz" -gt 10 ]; then
                evo_log "lock $1: no holder pid, removing"
                rm -rf "$EVO_LOCK" 2>/dev/null
                _lz=0
                continue
            fi
        fi
        evo_sleep
    done
    _evo_hold_mark
    _evo_lown=1
    trap '_evo_cleanup' EXIT
    trap 'exit 1' INT TERM HUP
    return 0
}

# Снимаем только лок этого процесса (внутри его pid): безусловный rm -rf снёс бы чужой лок.
evo_unlock() {
    if [ "$_evo_lown" = 1 ]; then
        _evo_lown=0
        evo_read "$EVO_LOCK/pid"
        [ "$EVO_VAL" = "$$" ] && rm -rf "$EVO_LOCK" 2>/dev/null
    fi
    return 0
}

# ---- Метка SELinux heartbeat-файлов хуков ($PIDS/*.alive) ----
# Файл создаёт процесс хоста в /dev, и он получает тип device. Запись в уже открытый fd проходит, а
# ftruncate после каждой записи Enforcing отклоняет: по строке avc в журнал ядра на каждый удар (docs/EXTRA-DIM.md).
# Меняем тип ТОЛЬКО этого файла на app_data_file (данные приложений) с тем же уровнем MLS; политика и режим
# SELinux не меняются. Новая метка заставляет ядро заново проверить и запись, поэтому ждём удар ПОСЛЕ
# смены; не пришёл — возвращаем прежнюю метку. Одна попытка на файл за загрузку.
evo_hb_label() {
    [ -f "$1" ] || return 0
    _hl=$HOLDS/hb-${1##*/}
    [ -e "$_hl" ] && return 0
    _hc=$(ls -Z "$1" 2>/dev/null)
    _hc=${_hc%% *}
    case "$_hc" in u:object_r:device:s*) ;; *) return 0 ;; esac
    { : > "$_hl"; } 2>/dev/null || return 0
    _evo_uptime
    _h0=${EVO_VAL:-0}
    if ! chcon "u:object_r:app_data_file:${_hc#u:object_r:device:}" "$1" 2>/dev/null; then
        evo_log "heartbeat ${1##*/}: chcon refused, label kept"
        return 0
    fi
    _hn=0
    while [ "$_hn" -lt 10 ]; do
        sleep 1
        evo_read "$1"
        case "$EVO_VAL" in
            ''|*[!0-9]*) ;;
            *) if [ "$EVO_VAL" -gt "$_h0" ]; then
                evo_log "heartbeat ${1##*/}: relabelled, alive"
                return 0
            fi ;;
        esac
        _hn=$((_hn + 1))
    done
    chcon "$_hc" "$1" 2>/dev/null
    evo_log "heartbeat ${1##*/}: no beat after relabel, label restored"
    return 0
}

# ---- Общий реестр SELinux-hold (docs/SELINUX-HOLD.md) ----
# Владелец permissive = каталог $HOLDS/evo-inject-*.lock с pid внутри (локи инжекта по хосту и окна
# evo-inject-se-<TAG>-<pid>.lock; так же их создают EvoInstall/EvoHvacDaemon/SelinuxWindow).
# Маркеры в каталоге: owed — владелец сам снял Enforcing (умер — долг переходит к выжившим);
# done — permissive ему больше не нужен (лок инжекта ещё держится как мьютекс).
# $HOLDS/evo-enforce-deferred — долг «вернуть Enforcing», его гасит последний живой владелец; стирается
# только после подтверждённого Enforcing.
# meta — «<uptime взятия, с> <starttime процесса>»: возраст считаем по /proc/uptime (настенные часы ГУ
# прыгают), starttime отличает владельца от чужого процесса с тем же pid.
# Hold протух: pid мёртв или переиспользован, pid не записан дольше 10 с, возраст больше EVO_HOLD_MAX_S.
EVO_HOLD_MAX_S=300
EVO_DEBT=$HOLDS/evo-enforce-deferred
# Долги прошлых версий (до 1.103 реестр лежал в $PIDS).
EVO_DEBT_OLD=$PIDS/evo-enforce-deferred
EVO_OWED_OLD=$PIDS/evo-enforce-owed
# Наследие (EvoInstall до 1.102): pid-файл; живой — ждём его, долг — в его deferred.
EVO_HOLD_LEGACY=$RUN/selinux-install.hold
EVO_HOLD_LEGACY_DEF=$RUN/selinux-install.deferred

# Аптайм, целые секунды -> $EVO_VAL ('' — не прочитан).
_evo_uptime() {
    EVO_VAL=
    { read -r EVO_VAL _eur < /proc/uptime; } 2>/dev/null
    EVO_VAL=${EVO_VAL%%.*}
    case "$EVO_VAL" in *[!0-9]*) EVO_VAL= ;; esac
    return 0
}

# starttime процесса $1 (поле 22 /proc/<pid>/stat) -> $EVO_VAL. Имя процесса в скобках может содержать
# пробелы и скобки, поэтому считаем поля после последней «) ».
_evo_starttime() {
    evo_read "/proc/$1/stat"
    [ -n "$EVO_VAL" ] || return 0
    set -- ${EVO_VAL##*) }
    EVO_VAL=${20:-}
    case "$EVO_VAL" in *[!0-9]*) EVO_VAL= ;; esac
    return 0
}

# Подписать свой hold $EVO_LOCK: сначала meta, затем pid — кто видит pid, видит и meta.
_evo_hold_mark() {
    _evo_uptime
    _mu=$EVO_VAL
    _evo_starttime $$
    { echo "${_mu:--} ${EVO_VAL:--}" > "$EVO_LOCK/meta"; echo $$ > "$EVO_LOCK/pid"; } 2>/dev/null
    return 0
}

# meta hold'а $1 -> $_hu (uptime взятия), $_hs (starttime); '' — нет.
_evo_hold_meta() {
    _hu=
    _hs=
    { read -r _hu _hs < "$1/meta"; } 2>/dev/null
    case "$_hu" in *[!0-9]*) _hu= ;; esac
    case "$_hs" in *[!0-9]*) _hs= ;; esac
    return 0
}

# 0 — процесс $2 жив и это тот самый владелец hold'а $1. starttime неизвестен — верим pid.
_evo_same_proc() {
    [ -d "/proc/$2" ] || return 1
    _evo_hold_meta "$1"
    [ -n "$_hs" ] || return 0
    _evo_starttime "$2"
    [ -z "$EVO_VAL" ] || [ "$EVO_VAL" = "$_hs" ]
}

_evo_debt() { [ -f "$EVO_DEBT" ] || [ -f "$EVO_DEBT_OLD" ] || [ -f "$EVO_OWED_OLD" ]; }

# 0 — hold-каталог $1 живой.
_evo_hold_live() {
    evo_read "$1/pid"
    # mkdir уже сделан, pid пишется: ждём чуть-чуть, а не верим часам.
    [ -n "$EVO_VAL" ] || { evo_sleep; evo_read "$1/pid"; }
    _hp=$EVO_VAL
    case "$_hp" in
        ''|*[!0-9]*) _evo_mtime_age "$1"; [ "$_ha" -ge 0 ] && [ "$_ha" -le 10 ] && return 0; return 1 ;;
    esac
    _evo_same_proc "$1" "$_hp" || return 1
    [ -n "$_hu" ] || return 0
    _evo_uptime
    [ -n "$EVO_VAL" ] && [ $((EVO_VAL - _hu)) -gt "$EVO_HOLD_MAX_S" ] && return 1
    return 0
}

# 0 — жив pid-файл $1 старого EvoInstall. Аптайма в нём нет — возраст по mtime. $RUN открыт на запись
# всем: файл не от root не признаём.
_evo_legacy_live() {
    [ "$(stat -c %u "$1" 2>/dev/null || echo 0)" = 0 ] || return 1
    evo_read "$1"
    _hp=$EVO_VAL
    case "$_hp" in ''|*[!0-9]*) return 1 ;; esac
    [ -d "/proc/$_hp" ] || return 1
    _evo_mtime_age "$1"
    [ "$_ha" -gt "$EVO_HOLD_MAX_S" ] && return 1
    return 0
}

# Возраст mtime $1 по настенным часам -> $_ha (-1 — не прочитан).
_evo_mtime_age() {
    _ha=-1
    _hn=$(date +%s 2>/dev/null)
    _hm=$(stat -c %Y "$1" 2>/dev/null)
    case "$_hn" in ''|*[!0-9]*) ;; *) case "$_hm" in ''|*[!0-9]*) ;; *) _ha=$((_hn - _hm)) ;; esac ;; esac
    return 0
}

# Есть ли живой чужой hold (permissive нужен кому-то ещё). Протухшие с owed передают долг
# (evo-enforce-deferred); протухшие окна evo-inject-se-* удаляются (имя уникально по pid),
# протухшие локи инжекта снимает только evo_lock. _evo_legacy=1 — жив hold старого EvoInstall.
_evo_other_inject() {
    _evo_live=1
    _evo_legacy=0
    for _ol in "$HOLDS"/evo-inject-*.lock; do
        [ -d "$_ol" ] || continue
        [ "$_ol" = "$EVO_LOCK" ] && continue
        [ -f "$_ol/done" ] && continue
        if _evo_hold_live "$_ol"; then
            _evo_live=0
            continue
        fi
        if [ -f "$_ol/owed" ]; then
            { : > "$EVO_DEBT"; } 2>/dev/null
            rm -f "$_ol/owed" 2>/dev/null
            evo_log "stale hold ${_ol##*/} owed enforcing, debt taken over"
        fi
        case "${_ol##*/}" in evo-inject-se-*) rm -rf "$_ol" 2>/dev/null ;; esac
    done
    if [ -f "$EVO_HOLD_LEGACY" ] && _evo_legacy_live "$EVO_HOLD_LEGACY"; then
        _evo_live=0
        _evo_legacy=1
    fi
    return "$_evo_live"
}

# Свой hold помечен owed: мы сняли Enforcing (вызывать сразу перед setenforce 0, после лока).
evo_se_owe() {
    _evo_se=1
    [ "$_evo_lown" = 1 ] && { : > "$EVO_LOCK/owed"; } 2>/dev/null
    return 0
}

# Вернуть enforcing, если его сняли мы (или есть долг evo-enforce-deferred). Порядок закрывает гонку
# двух последних владельцев: долг пишем ДО снятия своего hold (метка done), потом смотрим чужие.
# Пока жив чужой hold — не возвращаем (ему откажет ptrace/binder), долг остаётся последнему.
evo_enforce_restore() {
    _ro=$_evo_se
    _evo_debt && _ro=1
    _evo_se=0
    [ "$_ro" = 1 ] && { : > "$EVO_DEBT"; } 2>/dev/null
    if [ "$_evo_lown" = 1 ]; then
        { : > "$EVO_LOCK/done"; } 2>/dev/null
        rm -f "$EVO_LOCK/owed" 2>/dev/null
    fi
    if _evo_other_inject; then
        [ "$_evo_legacy" = 1 ] && _evo_debt && { : > "$EVO_HOLD_LEGACY_DEF"; } 2>/dev/null
        _evo_debt && evo_log "enforcing not restored yet: another holder is running"
        return 0
    fi
    # Долг мог прийти от протухшего hold в _evo_other_inject или от владельца, закрывшегося между
    # первой проверкой и нашей меткой done.
    _evo_debt && _ro=1
    [ "$_ro" = 1 ] || return 0
    setenforce 1 2>/dev/null
    if [ "$(getenforce 2>/dev/null)" != Enforcing ]; then
        evo_sleep
        setenforce 1 2>/dev/null
    fi
    # Долг стираем только по факту: иначе сбой setenforce оставил бы Permissive, о котором никто не знает.
    if [ "$(getenforce 2>/dev/null)" = Enforcing ]; then
        rm -f "$EVO_DEBT" "$EVO_DEBT_OLD" "$EVO_OWED_OLD" 2>/dev/null
    else
        { : > "$EVO_DEBT"; } 2>/dev/null
        evo_log "setenforce 1 not confirmed, debt kept"
    fi
    return 0
}

# Ловушка EXIT (сигнал посреди инжекта): enforcing, затем лок. Не только когда его сняли мы: пока мы
# держали лок, другой владелец мог закрыться и оставить долг нам. Без долга вызов ничего не меняет.
_evo_cleanup() {
    [ "$_evo_se" = 1 ] || [ "$_evo_lown" = 1 ] && evo_enforce_restore
    evo_unlock
}

# Окно permissive БЕЗ инжекта (evo-car, evo-adapter, evo-install: app_process/settings из
# su-домена под Enforcing падают). Окно оформлено как живой лок $HOLDS/evo-inject-se-<TAG>-<pid>.lock
# (имя уникально, с локами по хосту не пересекается): инжекторы видят его в _evo_other_inject и не
# возвращают Enforcing посреди нашего окна, а мы при закрытии не возвращаем его посреди их окна
# (файл evo-enforce-deferred — вернёт тот, кто закончит последним). Ловушки EXIT/HUP/INT/TERM
# закрывают окно и при обрыве ADB-сессии. Вызывать в основном shell, не внутри $(...).
evo_se_open() {
    OLD=$(getenforce 2>/dev/null)
    EVO_LOCK=$HOLDS/evo-inject-se-$TAG-$$.lock
    # tmpfs и уникальный pid: остаться мог только лок мёртвого процесса с тем же pid.
    rm -rf "$EVO_LOCK" 2>/dev/null
    if mkdir "$EVO_LOCK" 2>/dev/null; then
        _evo_hold_mark
        _evo_lown=1
    fi
    trap '_evo_se_cleanup' EXIT
    trap 'exit 1' INT TERM HUP
    [ "$OLD" = Permissive ] || evo_se_owe
    setenforce 0 2>/dev/null
    return 0
}

# Закрыть окно: Enforcing (если сняли мы или нам его поручили), затем свой лок. Повторный вызов безвреден.
evo_se_close() {
    evo_enforce_restore
    evo_unlock
    return 0
}

_evo_se_cleanup() {
    evo_se_close
}

# pid-маркер вне tmpfs ($PIDS) — у evo-keys он на /data — переживает ребут, а бут ГУ
# детерминирован: хост встаёт с тем же pid. В $RUN/<TAG>.mark-boot держим boot_id загрузки,
# в которой маркер последний раз обнуляли или подтверждали мы: другой boot_id — маркер прошлой
# загрузки, стираем (часам не верим: на ГУ они прыгают). Отметки нет — mtime против btime;
# маркер этой загрузки не трогаем.
_evo_mark_check() {
    _evo_bootf=$RUN/$TAG.mark-boot
    evo_read /proc/sys/kernel/random/boot_id
    _evo_bid=$EVO_VAL
    [ -f "$MARK" ] || return 0
    evo_read "$_evo_bootf"
    if [ -n "$_evo_bid" ] && [ -n "$EVO_VAL" ]; then
        [ "$EVO_VAL" = "$_evo_bid" ] && return 0
        evo_log "marker ${MARK##*/} is from boot $EVO_VAL, removing"
        rm -f "$MARK" 2>/dev/null
        return 0
    fi
    _mt=$(stat -c %Y "$MARK" 2>/dev/null)
    _bt=
    { while read -r _bk _bv _br; do
          [ "$_bk" = btime ] && { _bt=$_bv; break; }
      done < /proc/stat; } 2>/dev/null
    case "$_mt" in ''|*[!0-9]*) return 0 ;; esac
    case "$_bt" in ''|*[!0-9]*) return 0 ;; esac
    if [ "$_mt" -lt "$_bt" ]; then
        evo_log "marker ${MARK##*/}: mtime $_mt < boot $_bt, removing"
        rm -f "$MARK" 2>/dev/null
    elif [ -n "$_evo_bid" ]; then
        evo_put "$_evo_bid" "$_evo_bootf"
    fi
    return 0
}
