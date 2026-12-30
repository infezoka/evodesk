#!/system/bin/sh
# evo-carvoice-apply.sh on <пункты>|off|check <пункты>|events — выбранные голосовые фразы Настроек
# (docs/MUTE-VOICE.md, «Фразы Настроек»). Пункты через пробел: комфорт — 4106 4107 4108 4113 4114 light phone;
# всё остальное (4100…4116, other) — предупреждения безопасности, их берём только с приставкой: safety:4110.
# Без неё — отказ всей команды: забытая проверка в EvoDeck не должна лишить водителя предупреждения.
# on     — загрузить evo-carvoicehook64.so в com.seres.settings (если ещё не там) и убрать ровно эти фразы;
# off    — вернуть все фразы (хук остаётся в процессе и ничего не меняет);
# check  — применён ли именно этот набор, ничего не меняет; events — строки Настроек о фразах из logcat.
# Настройки не перезапускаем никогда: их процесс управляет режимами машины. Не вышло — фразы звучат.
set -u

DIR=$(cd "$(dirname "$0")" && pwd)
[ -r "$DIR/evo-common.sh" ] || { echo "APPLY_FAIL no evo-common.sh"; exit 1; }
. "$DIR/evo-common.sh"

TAG=evo-carvoice
HOST=com.seres.settings
SO=evo-carvoicehook64.so
HOOK=$BIN/$SO
INJ=$BIN/evo-inject64
LOG=$LOGS/car-voice.log
FLAG=$RUN/car-voice.on
ALIVE=$PIDS/carvoice.alive
# «pid starttime i<загрузчик> причина»: вторая попытка в тот же процесс — только риск. Загрузчик в ключе, чтобы
# исправленный (новая сборка EvoDeck) получил одну свою попытку без перезагрузки ГУ.
TRIED=$HOLDS/carvoice.tried
INJ_VER=2
# Моложе — Настройки ещё запускаются.
MIN_AGE=30
# Совпадает с HOOK_VER в EvoCarVoiceHook.c.
VERSION=3

CMD=${1:-}
case "$CMD" in
    events)
        timeout -s KILL 6 logcat -d -v time -b main -s Settings-AdasTts:W Settings-GlobalAdasTts:D Settings-EnergyGlobalUi:W \
            2>/dev/null | grep -E 'doDispatch: action = ADS_SPEAK|try speak = |playNightLightOpenAudio|can not play' | tail -n 80
        # Телефон в logcat не виден: слушателя события нет. Пишет сам хук.
        grep -a 'SUPPRESSED' "$LOG" 2>/dev/null | tail -n 10 | sed 's/^/HOOK /'
        # Отметка «сейчас»: у самых свежих строк продолжения ещё могло не быть (CarVoicePlan.parseEvents).
        date '+%m-%d %H:%M:%S.000 I/Settings-Now( 0): now' 2>/dev/null
        exit 0 ;;
    on|off|check) ;;
    *) echo "APPLY_FAIL usage: $0 on|check <items> | off | events"; exit 2 ;;
esac
shift
WANT=
if [ "$CMD" != off ]; then
    for _a in "$@"; do
        case "$_a" in
            4106|4107|4108|4113|4114|light|phone) WANT="$WANT $_a" ;;
            safety:4106|safety:4107|safety:4108|safety:4113|safety:4114) echo "APPLY_FAIL $TAG not a safety item: $_a"; exit 2 ;;
            safety:41[01][0-9]|safety:other) WANT="$WANT ${_a#safety:}" ;;
            41[01][0-9]|other) echo "APPLY_FAIL $TAG safety item without confirmation: $_a"; exit 2 ;;
            *) echo "APPLY_FAIL $TAG unknown item"; exit 2 ;;
        esac
    done
    [ -n "$WANT" ] || { echo "APPLY_FAIL $TAG no items"; exit 2; }
    WANT="1$WANT"
fi

# На месте: хук держит этот файл открытым.
flag_put() {
    { printf '%s\n' "$1" > "$FLAG"; } 2>/dev/null
    chmod 644 "$FLAG" 2>/dev/null
}

loaded() { grep -qs "$SO" "/proc/$PID/maps" 2>/dev/null; }

# Строка хука «<uptime> ver= voices= bad= miss= set=…» -> $V $BAD $MISS $SET (пусто — молчит дольше 10 с).
state() {
    V=
    BAD=
    MISS=
    SET=
    evo_read "$ALIVE"
    _s=$EVO_VAL
    _t=${_s%% *}
    case "$_t" in ''|*[!0-9]*) return 1 ;; esac
    _evo_uptime
    [ -n "$EVO_VAL" ] && [ $((EVO_VAL - _t)) -le 10 ] || return 1
    for _w in ${_s%% set=*}; do
        case "$_w" in ver=*) V=${_w#ver=} ;; bad=*) BAD=${_w#bad=} ;; miss=*) MISS=${_w#miss=} ;; esac
    done
    case "$_s" in *" set="*) SET=${_s#* set=} ;; esac
    return 0
}

# Хук прежней версии понимает только «дверь и фары» и убрал бы их, даже если они не выбраны.
old_hook() { [ -n "$V" ] && [ "$V" != "$VERSION" ]; }
old_fail() { echo "APPLY_FAIL $TAG old hook ver=$V: restart head unit"; }

# Набор применён, и хоть один пункт в этой сборке Настроек есть.
verdict() {
    if [ "$SET" = "$WANT" ] && [ "$BAD" = 0 ]; then
        for _w in ${WANT#1 }; do
            case ",$MISS," in *",$_w,"*) continue ;; esac
            echo "APPLY_OK $TAG on pid=$PID miss=$MISS"
            return 0
        done
    fi
    # Строка от другого набора о выбранных пунктах ничего не говорит.
    [ "$SET" = "$WANT" ] || MISS=
    echo "APPLY_FAIL $TAG phrases not muted pid=$PID bad=${BAD:-?} miss=${MISS:-?}"
    return 1
}

# Итог загрузчика из этого запуска («stage=… …») -> $WHY; в журнале ниже могут быть прежние.
why() {
    WHY=$(tail -n 300 "$LOG" 2>/dev/null | sed -n -e '/ inject pid=/h' -e '/^INJECT_FAIL /{s/^INJECT_FAIL //;h;}' -e '${x;p;}')
    case "$WHY" in stage=*) return 0 ;; esac
    case "$1" in
        0) WHY="stage=check" ;;
        137) WHY="stage=timeout" ;;
        *) WHY="stage=unknown" ;;
    esac
}

PID=$(pidof "$HOST" 2>/dev/null)
PID=${PID%%[!0-9]*}

if [ "$CMD" = check ]; then
    [ -n "$PID" ] || { echo "APPLY_FAIL $TAG no host pid"; exit 1; }
    loaded || { echo "APPLY_FAIL $TAG hook not loaded pid=$PID"; exit 1; }
    state || { echo "APPLY_FAIL $TAG hook silent pid=$PID"; exit 1; }
    old_hook && { old_fail; exit 1; }
    verdict
    exit $?
fi

if [ "$CMD" = off ]; then
    flag_put 0
    if [ -z "$PID" ] || ! loaded; then echo "APPLY_OK $TAG off"; exit 0; fi
    _n=0
    while [ "$_n" -lt 6 ]; do
        # Свой «0» хук пишет уже после возврата; у прежней версии это want=0.
        if state && { [ "$SET" = 0 ] && [ "$BAD" = 0 ] || case "$_s" in *" want=0 "*) true ;; *) false ;; esac; }; then
            echo "APPLY_OK $TAG off pid=$PID"
            exit 0
        fi
        echo "wait"
        sleep 1
        _n=$((_n + 1))
    done
    echo "APPLY_FAIL $TAG off: hook silent pid=$PID"
    exit 1
fi

evo_killed
evo_log_init
[ -x "$INJ" ] || { echo "APPLY_FAIL $TAG no injector"; exit 1; }
[ -f "$HOOK" ] || { echo "APPLY_FAIL $TAG no hook"; exit 1; }
[ -n "$PID" ] || { echo "APPLY_FAIL $TAG no host pid"; exit 1; }

if ! loaded; then
    _evo_starttime "$PID"
    _st=$EVO_VAL
    _evo_uptime
    if [ -z "$_st" ] || [ -z "$EVO_VAL" ] || [ $((EVO_VAL - _st / 100)) -lt "$MIN_AGE" ]; then
        echo "APPLY_FAIL $TAG host is starting pid=$PID"
        exit 1
    fi
    evo_lock seres_settings || { echo "APPLY_FAIL $TAG inject lock busy"; exit 1; }
    # Пока ждали лок, хук мог загрузить другой запуск.
    if ! loaded; then
        evo_read "$TRIED"
        _key="$PID $_st i$INJ_VER"
        case "$EVO_VAL " in "$_key "*)
            echo "APPLY_FAIL $TAG already tried pid=$PID${EVO_VAL#"$_key"}"
            exit 1 ;;
        esac
        { echo "$_key" > "$TRIED"; } 2>/dev/null
        rm -f "$ALIVE" 2>/dev/null
        flag_put "$WANT"
        OLD=$(getenforce 2>/dev/null || echo Enforcing)
        [ "$OLD" = Enforcing ] && evo_se_owe
        setenforce 0 2>/dev/null
        evo_log "inject pid=$PID"
        # ADB закрывает сессию после 8 с тишины, поэтому ждём с выводом.
        timeout -s KILL 20 "$INJ" "$PID" "$HOOK" </dev/null >>"$LOG" 2>&1 &
        IP=$!
        while [ -d "/proc/$IP" ] && ! grep -qs '^State:.Z' "/proc/$IP/status"; do echo "wait"; sleep 1; done
        wait "$IP"
        RC=$?
        evo_enforce_restore
        if ! loaded; then
            flag_put 0
            why "$RC"
            { echo "$_key rc=$RC $WHY" > "$TRIED"; } 2>/dev/null
            evo_log "inject failed rc=$RC $WHY"
            echo "APPLY_FAIL $TAG inject rc=$RC pid=$PID $WHY"
            exit 1
        fi
    fi
    evo_unlock
fi

state
if old_hook; then
    flag_put 0
    old_fail
    exit 1
fi
flag_put "$WANT"
_n=0
while [ "$_n" -lt 12 ]; do
    if state && [ "$SET" = "$WANT" ]; then verdict; exit $?; fi
    echo "wait"
    sleep 1
    _n=$((_n + 1))
done
state
verdict
exit $?
