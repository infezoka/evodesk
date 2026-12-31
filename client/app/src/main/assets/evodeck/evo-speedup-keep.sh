#!/system/bin/sh
# evo-speedup-keep.sh check|reap|watch|ensure - совместимость с ускорителем карт после ребута.
#
# Speedup-приложение (su.dsr.f515.ymaps_speedup_native) на загрузке выполняет
# maps-speedup.sh --prepare, который вызывает `settings put ...` из root-ADB.
# На F515 команда `cmd settings` из su-домена под Enforcing зависает/падает
# (Failed transaction 2147483646), поэтому --prepare не доходит до конца:
# speedup_active_boot остаётся от прошлой загрузки, watchdog не стартует,
# RuntimeService/ClusterNaviService не поднимаются и миникарта не выводится.
#
# check  - только смотрит, ничего не меняет.
# reap   - только снимает зависшие команды ускорителя, приложение и prefs не трогает.
# watch  - только его watchdog, пока чинить рано (его автозапуск, открытый экран): приложение не останавливает
#          и prefs не трогает, даже если экран успели закрыть.
# ensure - доделывает то, что не смог их автозапуск: при расхождении
#          speedup_active_boot с boot_count останавливает приложение (и проверяет,
#          что процесс действительно ушёл), ставит текущий boot_count в его
#          device-protected prefs, запускает watchdog и foreground-сервисы через
#          shell-домен, затем перечитывает prefs: приложение не должно было откатить патч.
# Не вмешивается, если speedup выключен (status-speedup != on) или boot_count уже
# верный, а приложение остановлено (его остановил пользователь - не поднимаем).
# Нет записи speedup_active_boot - тоже расхождение (`active=missing`): ensure добавляет её
# (<int>) с текущим boot_count.
# Пока идёт его собственный автозапуск (жив BootService, не дольше BOOT_WAIT с от загрузки),
# приложение не останавливаем и prefs не трогаем: `booting=1`, ensure только поднимает watchdog.
# Кнопка «Выключить» в ускорителе (cluster_suspended_boot = boot_count) - выбор пользователя: SKIP.
# autostart=false сам по себе приложение не останавливает: autostart=true ставится заодно с
# починкой speedup_active_boot (check показывает это как `autostart=0`).
# Исключение: остановили приложение МЫ, а поднять не вышло - тогда поднимаем снова, не больше
# MAX_RAISE раз за загрузку (файл $PENDING, «<boot_count> <попыток>»).
# Перед каждой кнопкой и на загрузке приложение зовёт из su `cmd appops ...`, а maps-speedup.sh --on/--prepare -
# `settings get|put global *_animation_scale`. Под Enforcing ответ в su не приходит: команда висит, приложение ждёт её
# 120 с, и всё это время его кнопки молча не нажимаются. check считает такие команды старше HUNG_S (SPEEDUP_STUCK), reap
# (и ensure, если застал их) снимает только их (SPEEDUP_REAPED): приложение сразу получает код возврата и идёт дальше. Само приложение не трогаем.
# Это не расхождение: починка тут ни при чём.
# Пока идёт его собственная операция (--on/--off/--prepare/--pkg), ничего не чиним и watchdog не поднимаем - иначе
# включили бы обратно то, что он сейчас выключает: `op=1`. --prepare на загрузке - это `booting=1`, как раньше.
# Его команда ещё идёт и не зависла - он тоже занят: перед каждой кнопкой сначала вопросы о правах, скрипт потом. Тоже `op=1`.
# Его экран впереди (`front=1`): приложение не останавливаем, prefs ждут, пока экран закроют. Но watchdog ensure поднимает сразу:
# после снятого `settings` его кнопка «Включить» кончается ошибкой, хотя status-speedup уже on.
#
# `inject=denied|failed` - последняя загрузка его библиотеки в Навигатор не удалась (denied - отказ в правах). Под Enforcing
# untrusted_app не может исполнять файл с меткой shell_data_file. Только сообщаем: метки чужих файлов и SELinux не меняем.
# Отказ прошлой загрузки не считается: ensure смотрит до запуска watchdog, и старая запись выдавалась бы за нынешнюю.
#
# Весь ensure укладывается в BUDGET секунд (меньше срока вызывающего, 100 с).
#
# Итог - последняя строка:
#   SPEEDUP_SKIP ...  вмешательство не нужно                       (exit 0)
#   SPEEDUP_DRIFT ... check: есть что чинить                       (exit 0)
#   SPEEDUP_DRIFT ... booting=1  и для ensure: ждём его автозапуск (exit 0)
#   SPEEDUP_DRIFT ... op=1       идёт операция по его кнопке: ждём (exit 0)
#   SPEEDUP_DRIFT ... deferred=1  ensure: его экран впереди, починка ждёт    (exit 0)
#                 ... deferred=1 focus=0  ensure: система не ответила, чей экран впереди - не рискуем
#   SPEEDUP_STUCK n=N cmd=...    check: зависли его команды        (exit 0)
#   SPEEDUP_REAPED n=N cmd=...   reap/ensure: сняли их, больше ничего; n=0 - уже ответили сами (exit 0)
#                 ... front=1    check: его экран впереди, человек ждёт ответа кнопки
#                 ... pending=1  check: его команда ещё идёт и может зависнуть
#   SPEEDUP_OK ...    ensure: сервисы реально работают             (exit 0)
#   SPEEDUP_FAIL active|prefs|nowatch  исходные данные непригодны: приложение
#                     не остановлено                               (exit 1)
#   SPEEDUP_FAIL stop  процесс не остановился, prefs не тронуты    (exit 1)
#   SPEEDUP_FAIL patch|patch-reverted|watch|services  не вышло уже при починке (exit 1)
#   SPEEDUP_FAIL usage  неизвестный режим                          (exit 2)
set -u

MODE=${1:-ensure}
case "$MODE" in
    check|reap|watch|ensure) ;;
    *) echo "SPEEDUP_FAIL usage: check|reap|watch|ensure"; exit 2 ;;
esac
PKG=su.dsr.f515.ymaps_speedup_native
BASE=/data/local/tmp/f515maps-native
STATE=$BASE/state
APPDIR=/data/user_de/0/$PKG
PREFS=$APPDIR/shared_prefs/maps_speedup.xml
GLOBAL=/data/system/users/0/settings_global.xml
LOGS=/data/local/tmp/evodeck/logs
RUN=/data/local/tmp/evodeck/run
LOG=$LOGS/speedup-keep.log
LOG_MAX=65536
# Рядом с prefs: rename атомарен только внутри одной ФС.
NEW=$PREFS.evodeck
# Бюджет ensure, с: вызывающий ждёт не дольше 100 с.
BUDGET=80
# Сколько ждём его собственный автозапуск, с от загрузки. На F515 он занимает до ~5 мин: команды
# settings/appops из su висят. Дольше не ждём - без RuntimeService нет миникарты.
BOOT_WAIT=360
# Переживает ребут, но годен только для своего boot_count.
PENDING=/data/local/tmp/evodeck/run/speedup-keep.pending
MAX_RAISE=3
# Живая команда отвечает за доли секунды; 6 с — чтобы не ждать минутами, пока зависшая команда ускорителя
# держит его экран «Проверяю состояние ускорения…».
HUNG_S=6
# Дольше его операция не идёт (--on ждёт до 100 с): значит, это уже не она.
OP_MAX_S=300
PROC=/proc

uptime_s() {
    _u=
    { read -r _u _r < /proc/uptime; } 2>/dev/null
    _u=${_u%%.*}
    case "$_u" in ''|*[!0-9]*) _u=0 ;; esac
    echo "$_u"
}
START=$(uptime_s)
# Осталось ли время; без /proc/uptime (0) срок не считаем - выручают лимиты циклов.
in_budget() { [ "$START" = 0 ] || [ $(( $(uptime_s) - START )) -lt "$BUDGET" ]; }

log() {
    [ -f "$RUN/script-log.on" ] || return 0
    if [ ! -d "$LOGS" ]; then mkdir -p "$LOGS" 2>/dev/null; chmod 777 "$LOGS" 2>/dev/null; fi
    _sz=$(wc -c < "$LOG" 2>/dev/null)
    case "$_sz" in ''|*[!0-9]*) _sz=0 ;; esac
    [ "$_sz" -gt "$LOG_MAX" ] && mv -f "$LOG" "$LOG.1" 2>/dev/null
    { printf '%s [keep] %s\n' "$(uptime_s)" "$*" >> "$LOG"; } 2>/dev/null
}
# Что сейчас происходит на его экране - только для check: вызывающий решает по этому, когда смотреть снова.
NOW=
skip() { echo "SPEEDUP_SKIP $*$NOW"; exit 0; }
drift() { echo "SPEEDUP_DRIFT boot=$BOOT active=$ACTIVE watch=$WATCH app=$APP$*$NOW"; exit 0; }
fail() { log "fail $*"; echo "SPEEDUP_FAIL $*"; exit 1; }

# Пока есть .bak, SharedPreferences считает основной файл недописанным и при загрузке
# возвращает содержимое .bak - значит, и читать, и править надо его.
pick_src() { SRC=$PREFS; [ -f "$PREFS.bak" ] && SRC=$PREFS.bak; }

# ACTIVE: число; missing - записи нет; пусто - запись есть, но не число.
read_active() {
    pick_src
    ACTIVE=missing
    grep -q 'name="speedup_active_boot"' "$SRC" 2>/dev/null || return 0
    ACTIVE=$(sed -n 's/.*name="speedup_active_boot" value="\([^"]*\)".*/\1/p' "$SRC" 2>/dev/null | head -n 1)
    case "${ACTIVE#-}" in
        ''|*[!0-9]*) ACTIVE= ;;
    esac
}

# Готовит $NEW: копия prefs с текущим boot_count (если PATCH_BOOT=1) и/или
# autostart=true (если AUTO_TARGET=true), с теми же владельцем, правами и меткой
# SELinux (без категорий MLS приложение не смогло бы писать в свой файл).
# Отсутствующие записи autostart (boolean) и speedup_active_boot (int) добавляются перед </map>,
# только если он на отдельной строке: иначе вставка попала бы мимо <map> (тогда - отказ).
make_patch() {
    pick_src
    rm -f "$NEW" 2>/dev/null
    awk -v boot="$BOOT" -v do_boot="${PATCH_BOOT:-0}" -v auto="${AUTO_TARGET:-}" '
        BEGIN { auto_seen = 0; boot_seen = 0 }
        {
            if (do_boot == 1 && /name="speedup_active_boot"/) {
                sub(/name="speedup_active_boot" value="-?[0-9]+"/, "name=\"speedup_active_boot\" value=\"" boot "\"")
                boot_seen = 1
            }
            if (auto != "" && $0 ~ /name="autostart"/) {
                sub(/name="autostart" value="[^"]*"/, "name=\"autostart\" value=\"" auto "\"")
                auto_seen = 1
            }
            if (auto != "" && auto_seen == 0 && $0 ~ /^[ \t]*<\/map>/) {
                print "    <boolean name=\"autostart\" value=\"" auto "\" />"
                auto_seen = 1
            }
            if (do_boot == 1 && boot_seen == 0 && $0 ~ /^[ \t]*<\/map>/) {
                print "    <int name=\"speedup_active_boot\" value=\"" boot "\" />"
                boot_seen = 1
            }
            print
        }
    ' "$SRC" > "$NEW" 2>/dev/null || return 1
    if [ "${PATCH_BOOT:-0}" = 1 ]; then
        grep -q "name=\"speedup_active_boot\" value=\"$BOOT\"" "$NEW" 2>/dev/null || return 1
    fi
    if [ -n "${AUTO_TARGET:-}" ]; then
        grep -q "name=\"autostart\" value=\"$AUTO_TARGET\"" "$NEW" 2>/dev/null || return 1
    fi
    grep -q '</map>' "$NEW" 2>/dev/null || return 1
    _own=$(stat -c '%u:%g' "$SRC" 2>/dev/null)
    case "$_own" in [0-9]*:[0-9]*) ;; *) return 1 ;; esac
    chown "$_own" "$NEW" 2>/dev/null || return 1
    chmod 660 "$NEW" 2>/dev/null || return 1
    # Без метки SELinux файл остался бы с контекстом /data/local/tmp-копии: не рискуем.
    _ctx=$(ls -Zd "$SRC" 2>/dev/null | awk '{print $1}')
    case "$_ctx" in
        u:*:*:*) chcon "$_ctx" "$NEW" 2>/dev/null || return 1 ;;
        *) return 1 ;;
    esac
    return 0
}

# Атомарная замена. Если источник - .bak, сначала подменяем сам .bak (rename), затем
# переносим его на место основного файла (rename): в любой момент на диске либо старые,
# либо новые целые prefs, а недописанный основной файл не становится источником правды.
install_patch() {
    if [ -f "$PREFS.bak" ]; then
        mv -f "$NEW" "$PREFS.bak" 2>/dev/null || return 1
        mv -f "$PREFS.bak" "$PREFS" 2>/dev/null || return 1
    else
        mv -f "$NEW" "$PREFS" 2>/dev/null || return 1
    fi
    [ ! -e "$PREFS.bak" ]
}

# Возраст процесса $1, с; пусто - не прочитан. Поле 22 stat считаем после последней ')': в имени бывают пробелы.
age_of() {
    _st=$(cat "$PROC/$1/stat" 2>/dev/null) || return 0
    _t=$(echo "${_st##*) }" | awk '{print $20}')
    case "$_t" in ''|*[!0-9]*) return 0 ;; esac
    [ "$START" -gt 0 ] && echo $((START - _t / 100))
}
older() { _a=$(age_of "$1"); [ -n "$_a" ] && [ "$_a" -ge "$2" ]; }

# Команды ускорителя: только `cmd` из домена su и только те строки, что зовут он сам и его maps-speedup.sh.
# Свои команды EvoDeck шлёт через runcon из домена shell - сюда они не попадут. `am start -W` не берём: он ждёт по делу.
# HUNG - pid старше HUNG_S, KINDS - какие это команды; FRESH=1 - есть и помоложе, они ещё могут ответить.
find_cmds() {
    HUNG= KINDS= FRESH=0
    for _p in $(pidof cmd 2>/dev/null); do
        case "$_p" in ''|*[!0-9]*) continue ;; esac
        case "$(tr -d '\000' < "$PROC/$_p/attr/current" 2>/dev/null)" in u:r:su:*) ;; *) continue ;; esac
        _c=$(tr '\000' ' ' < "$PROC/$_p/cmdline" 2>/dev/null)
        case "$_c" in
            "cmd appops "[gs]"et --user "*" $PKG "*|"cmd appops set $PKG "*) _k=appops ;;
            "cmd appops "[gs]"et --user "*" ru.yandex.yandexnavi "*|"cmd appops "[gs]"et --user "*" ru.yandex.yandexmaps "*) _k=appops ;;
            "cmd package grant --user "*" $PKG "*|"cmd package grant --user "*" ru.yandex.yandexnavi "*|"cmd package grant --user "*" ru.yandex.yandexmaps "*) _k=grant ;;
            "cmd package resolve-activity --brief "*"ru.yandex.yandexnavi "|"cmd package resolve-activity --brief "*"ru.yandex.yandexmaps ") _k=resolve ;;
            "cmd settings "[gp][eu]"t global "*_animation_scale*|"cmd settings "[gp][eu]"t global animator_duration_scale"*) _k=settings ;;
            "cmd settings delete global "*_animation_scale" "|"cmd settings delete global animator_duration_scale ") _k=settings ;;
            "cmd activity force-stop ru.yandex.yandexnavi "|"cmd activity force-stop ru.yandex.yandexmaps ") _k=force-stop ;;
            *) continue ;;
        esac
        _a=$(age_of "$_p")
        [ -n "$_a" ] || continue
        if [ "$_a" -ge "$HUNG_S" ]; then
            HUNG="$HUNG $_p"
            case ",$KINDS," in *",$_k,"*) ;; *) KINDS=${KINDS:+$KINDS,}$_k ;; esac
        else
            FRESH=1
        fi
    done
}
# Идёт операция: maps-speedup.sh --on/--off/--prepare/--pkg. Watchdog (--apply, --mount) не считаем.
# OP: пусто - нет; prepare - только подготовка (её зовёт и загрузка); button - включение или выключение; cmd - скрипта нет, но
# идёт команда самого приложения (FRESH из find_cmds).
operating() {
    OP=
    for _p in $(pidof sh 2>/dev/null); do
        case "$_p" in ''|*[!0-9]*) continue ;; esac
        _c=$(tr '\000' ' ' < "$PROC/$_p/cmdline" 2>/dev/null)
        case "$_c" in
            *"$BASE/"*"maps-speedup.sh --"on*|*"$BASE/"*"maps-speedup.sh --"off*) _o=button ;;
            *"$BASE/"*"maps-speedup.sh --p"*) _o=prepare ;;
            *) continue ;;
        esac
        older "$_p" "$OP_MAX_S" && continue
        OP=$_o
        [ "$OP" = button ] && return 0
    done
    if [ -z "$OP" ] && [ "$FRESH" = 1 ]; then OP=cmd; fi
}
app_pids() { pidof "$PKG" 2>/dev/null; }
app_pid() { app_pids | awk '{print $1}'; }
# Экран ускорителя впереди: 0 - да, 1 - нет, 2 - система не ответила.
in_front() {
    _f=$(timeout -s KILL 4 dumpsys window displays 2>/dev/null | grep 'mCurrentFocus=')
    case "$_f" in
        '') return 2 ;;
        *" $PKG/"*) return 0 ;;
    esac
    return 1
}

# Строка его журнала $1 («ГГГГ-ММ-ДД ЧЧ:ММ:СС ...») старше этой загрузки. Не разобрали время - считаем, что нет.
before_boot() {
    [ "$START" -gt 0 ] || return 1
    case "$1" in [0-9][0-9][0-9][0-9]-[0-9][0-9]-[0-9][0-9]" "[0-9][0-9]:[0-9][0-9]:[0-9][0-9]*) ;; *) return 1 ;; esac
    _bt=$(date -d "@$(( $(date +%s) - START ))" '+%Y-%m-%d %H:%M:%S' 2>/dev/null)
    [ -n "$_bt" ] || return 1
    echo "$1" | awk -v b="$_bt" '{ exit !(substr($0, 1, 19) < b) }'
}
# Последняя попытка его watchdog загрузить библиотеку в Навигатор: пусто - удалась или в эту загрузку её не было.
inject_state() {
    INJECT=
    _l=$(tail -n 60 "$STATE/speedup.log" 2>/dev/null | grep -E 'native (loader failed|runtime active)' | tail -n 1)
    case "$_l" in *'loader failed'*) ;; *) return 0 ;; esac
    before_boot "$_l" && return 0
    INJECT=" inject=failed"
    tail -n 20 "$STATE/inject.log" 2>/dev/null | grep -qi 'permission denied' && INJECT=" inject=denied"
}

# Причина пропуска видна в files/speedup-keep.log: по ней разбираем чужие машины.
[ -d "$APPDIR" ] || skip "no app"
# До остальных проверок: висеть может любая его кнопка, и «Выключить» тоже. И до prefs: при первом открытии их ещё нет,
# а о правах он уже спрашивает.
find_cmds
if [ "$MODE" = check ]; then
    [ -n "$(app_pid)" ] && in_front && NOW=" front=1"
    [ "$FRESH" = 1 ] && NOW="$NOW pending=1"
fi
if [ -n "$HUNG" ]; then
    set -- $HUNG
    if [ "$MODE" = check ]; then echo "SPEEDUP_STUCK n=$# cmd=$KINDS$NOW"; exit 0; fi
    # Считаем только снятые: команда могла ответить, пока мы до неё шли.
    _n=0
    for _p in "$@"; do
        _c=$(tr '\000' ' ' < "$PROC/$_p/cmdline" 2>/dev/null)
        case "$_c" in "cmd "*) ;; *) continue ;; esac
        kill -9 "$_p" 2>/dev/null || continue
        _n=$((_n + 1))
        log "reap pid=$_p $_c"
    done
    [ "$_n" -gt 0 ] || { echo "SPEEDUP_REAPED n=0"; exit 0; }
    echo "SPEEDUP_REAPED n=$_n cmd=$KINDS"
    exit 0
fi
if [ "$MODE" = reap ]; then echo "SPEEDUP_REAPED n=0"; exit 0; fi
pick_src
[ -f "$SRC" ] || skip "no prefs"
[ "$(cat "$STATE/status-speedup" 2>/dev/null)" = "on" ] || skip "status off"
# autostart=false у ускорителя не повод стоять в стороне: явного тумблера в EvoDeck
# нет, ensure ставит autostart=true, когда всё равно чинит speedup_active_boot.
AUTO_OFF=0
grep -q 'name="autostart" value="true"' "$SRC" 2>/dev/null || AUTO_OFF=1

BOOT=$(grep -o 'name="boot_count" value="[0-9]*"' "$GLOBAL" 2>/dev/null | head -n 1 | grep -o '[0-9][0-9]*' | tail -n 1)
case "$BOOT" in
    # Файл не в том формате или ещё не записан: спрашиваем систему из shell-домена (из su зависает).
    ''|*[!0-9]*) BOOT=$(runcon u:r:shell:s0 timeout -s KILL 6 cmd settings get global boot_count </dev/null 2>/dev/null | head -n 1) ;;
esac
case "$BOOT" in ''|*[!0-9]*) skip "no boot_count" ;; esac
# «Выключить» в ускорителе: до «Включить» или ребута его службы должны стоять. Сама кнопка при этом
# удаляет speedup_active_boot, и без этой проверки мы включили бы их обратно.
SUSPENDED=$(sed -n 's/.*name="cluster_suspended_boot" value="\(-\{0,1\}[0-9][0-9]*\)".*/\1/p' "$SRC" 2>/dev/null | head -n 1)
case "$SUSPENDED" in
    '') ;;
    -*|"$BOOT") skip "user off boot=$BOOT" ;;
esac
CLUSTER=0
grep -q 'name="cluster_enabled" value="true"' "$SRC" 2>/dev/null && CLUSTER=1

watch_alive() {
    _w=$(cat "$STATE/watch.pid" 2>/dev/null)
    case "$_w" in ''|*[!0-9]*) return 1 ;; esac
    [ -d "/proc/$_w" ] && grep -qs 'maps-watch.sh' "/proc/$_w/cmdline" 2>/dev/null
}
start_watch() {
    # Без срока зависший --start держал бы ADB-сессию EvoDeck.
    timeout -s KILL 15 sh "$BASE/maps-watch.sh" --start </dev/null >/dev/null 2>&1 || watch_alive
}
start_service() {
    in_budget || return 1
    if [ -n "${2:-}" ]; then
        runcon u:r:shell:s0 timeout -s KILL 6 cmd activity start-foreground-service \
            -n "$PKG/$1" -a "$2" >/dev/null 2>&1
    else
        runcon u:r:shell:s0 timeout -s KILL 6 cmd activity start-foreground-service \
            -n "$PKG/$1" >/dev/null 2>&1
    fi
}
start_services() {
    start_service ".WifiWakeService"
    start_service ".MusicAccountsService"
    start_service ".RuntimeService"
    if [ "$CLUSTER" = 1 ]; then
        start_service ".BootService" "su.dsr.f515.ymaps_speedup_native.START_CLUSTER"
    fi
}
service_alive() {
    [ -n "$(app_pid)" ] || return 1
    timeout -s KILL 6 dumpsys activity services "$PKG" 2>/dev/null |
        grep 'ServiceRecord{' | grep -q "$1"
}
# Главный признак - живой RuntimeService: остальные могут завершиться сами.
services_up() { service_alive RuntimeService; }
# Приложение ещё выполняет свой bootStart. Аптайм не прочитан (0) - не ждём. Система под нагрузкой не ответила (dumpsys всегда
# печатает хотя бы заголовок) - считаем, что выполняет: BOOT_WAIT всё равно кончится.
booting() {
    [ "$START" -gt 0 ] && [ "$START" -lt "$BOOT_WAIT" ] && [ -n "$(app_pid)" ] || return 1
    _s=$(timeout -s KILL 6 dumpsys activity services "$PKG" 2>/dev/null)
    [ -n "$_s" ] || return 0
    printf '%s\n' "$_s" | grep 'ServiceRecord{' | grep -q '\.BootService'
}
# Процесс точно остановлен: force-stop, ожидание, затем kill -9 и снова ожидание.
stop_app() {
    runcon u:r:shell:s0 timeout -s KILL 8 cmd activity force-stop --user 0 "$PKG" >/dev/null 2>&1
    _i=0
    while [ -n "$(app_pid)" ] && [ "$_i" -lt 5 ]; do sleep 1; _i=$((_i + 1)); done
    [ -z "$(app_pid)" ] && return 0
    for _p in $(app_pids); do
        case "$_p" in ''|*[!0-9]*) ;; *) kill -9 "$_p" 2>/dev/null ;; esac
    done
    _i=0
    while [ -n "$(app_pid)" ] && [ "$_i" -lt 3 ]; do sleep 1; _i=$((_i + 1)); done
    [ -z "$(app_pid)" ]
}

# RAISED - сколько раз в эту загрузку уже поднимали остановленное нами приложение; '' - не наш случай.
read_pending() {
    RAISED=
    _pb= _pn=
    { read -r _pb _pn < "$PENDING"; } 2>/dev/null
    [ "$_pb" = "$BOOT" ] || return 0
    case "$_pn" in ''|*[!0-9]*) _pn=0 ;; esac
    RAISED=$_pn
}
put_pending() { mkdir -p "${PENDING%/*}" 2>/dev/null; { echo "$BOOT $1" > "$PENDING"; } 2>/dev/null; }

read_active
[ -n "$ACTIVE" ] || fail "active not a number"
[ -f "$BASE/maps-watch.sh" ] || fail "nowatch"
OLD_ACTIVE=$ACTIVE

REPAIR_BOOT=0
[ "$ACTIVE" = "$BOOT" ] || REPAIR_BOOT=1
# Ради одного autostart работающее приложение не останавливаем: выставим при следующей починке.
NEED_FORCE=0
[ "$REPAIR_BOOT" = 1 ] && NEED_FORCE=$AUTO_OFF
REPAIR=$REPAIR_BOOT
WATCH=1
watch_alive || WATCH=0
APP=1
[ -n "$(app_pid)" ] || APP=0

inject_state
[ "$REPAIR$WATCH$APP" = 011 ] && skip "ok boot=$BOOT$INJECT"
# boot_count уже верный, а приложения нет: его остановил пользователь (или оно само
# завершилось после штатного старта) - не поднимаем ни сервисы, ни watchdog.
read_pending
if [ "$REPAIR$APP" = 00 ]; then
    [ -n "$RAISED" ] || skip "app stopped boot=$BOOT"
    [ "$RAISED" -lt "$MAX_RAISE" ] || skip "not raised boot=$BOOT tries=$RAISED"
fi
operating
# Кнопка важнее загрузки: во время --off поднятый нами watchdog включил бы ускорение обратно.
if [ "$OP" != button ] && [ "$REPAIR" = 1 ] && booting; then
    if [ "$MODE" != check ] && [ "$WATCH" = 0 ]; then
        # Их же команда, повторный --start из bootStart ничего не сломает: ускорение Навигатора
        # работает, не дожидаясь конца автозапуска.
        log "booting boot=$BOOT active=$ACTIVE: watch only"
        start_watch
        watch_alive && WATCH=1
    fi
    drift " booting=1"
fi
[ -z "$OP" ] || drift " op=1"
AUTO_NOTE=
[ "$NEED_FORCE" = 1 ] && AUTO_NOTE=" autostart=0"
[ "$MODE" != check ] || drift "$AUTO_NOTE"

# Экран ускорителя открыт: не закрываем его починкой из-под рук, prefs поправим, когда человек выйдет. Watchdog - это его же
# `--start`, приложение он не трогает: ускорение заработает, не дожидаясь закрытия экрана.
if [ "$REPAIR" = 1 ]; then
    DEFER=
    if [ "$MODE" = watch ]; then
        DEFER=" deferred=1"
    elif [ -n "$(app_pid)" ]; then
        in_front
        case $? in
            0) DEFER=" deferred=1" ;;
            2) DEFER=" deferred=1 focus=0" ;;
        esac
    fi
    # Ответа системы ждали секунды: за это время могли нажать кнопку.
    find_cmds
    operating
    [ -z "$OP$HUNG" ] || drift " op=1"
    if [ -n "$DEFER" ]; then
        log "repair deferred:$DEFER boot=$BOOT active=$ACTIVE watch=$WATCH"
        # Кто впереди, не знаем - не запускаем ничего.
        if [ "$WATCH" = 0 ] && [ "$DEFER" = " deferred=1" ]; then
            start_watch
            watch_alive && WATCH=1
        fi
        drift "$AUTO_NOTE$DEFER"
    fi
fi

PATCH=ok
if [ "$REPAIR" = 1 ]; then
    PATCH_BOOT=$REPAIR_BOOT
    AUTO_TARGET=
    [ "$NEED_FORCE" = 1 ] && AUTO_TARGET=true
    # Пробный патч до остановки приложения: не получается - не трогаем вовсе.
    if ! make_patch; then
        rm -f "$NEW" 2>/dev/null
        fail "prefs"
    fi
    rm -f "$NEW" 2>/dev/null
    if [ "$NEED_FORCE" = 1 ]; then
        log "repair boot=$BOOT active=$ACTIVE autostart=on"
    else
        log "repair boot=$BOOT active=$ACTIVE"
    fi
    [ "$REPAIR_BOOT" = 1 ] && put_pending 0
    # Останавливаем процесс, чтобы Android не перезаписал prefs старым кэшем
    # SharedPreferences и не продолжил прерванный bootStart. Живой процесс - prefs не трогаем.
    stop_app || { rm -f "$PENDING" 2>/dev/null; fail "stop"; }
    # Заново с диска: до остановки приложение могло изменить prefs.
    if make_patch && [ -z "$(app_pid)" ] && install_patch; then
        :
    else
        rm -f "$NEW" 2>/dev/null
        PATCH=fail
    fi
    if [ "$PATCH" = ok ] && [ "$NEED_FORCE" = 1 ]; then
        grep -q 'name="autostart" value="true"' "$PREFS" 2>/dev/null || PATCH=fail
    fi
fi

# Повторный подъём после нашей же остановки: попытку считаем до запуска.
[ "$REPAIR$APP" = 00 ] && put_pending $((RAISED + 1))

# Приложение уже могло быть остановлено нами: сервисы поднимаем при любом исходе.
[ "$WATCH" = 1 ] || start_watch || WATCH=fail
if [ "$REPAIR" = 1 ] || ! services_up; then
    start_services
fi
i=0
UP=0
while [ "$i" -lt 8 ]; do
    if services_up; then UP=1; break; fi
    in_budget || break
    sleep 1
    i=$((i + 1))
    # Первый запуск мог прийтись на ещё не поднявшийся процесс.
    [ "$i" = 4 ] && start_service ".RuntimeService"
done

[ "$PATCH" = ok ] || fail "patch services=$UP"
# Приложение на старте могло переписать prefs старым значением: тогда починка не держится.
read_active
[ "$ACTIVE" = "$BOOT" ] || fail "patch-reverted active=${ACTIVE:-?} services=$UP"
if [ "$NEED_FORCE" = 1 ]; then
    grep -q 'name="autostart" value="true"' "$PREFS" 2>/dev/null ||
        fail "patch-reverted autostart services=$UP"
fi
[ "$WATCH" != fail ] || fail "watch services=$UP"
[ "$UP" = 1 ] || fail "services"
rm -f "$PENDING" 2>/dev/null
log "ok boot=$BOOT active=$OLD_ACTIVE"
echo "SPEEDUP_OK boot=$BOOT active=$OLD_ACTIVE$INJECT"
exit 0
