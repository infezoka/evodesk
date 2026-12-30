#!/system/bin/sh
# evo-barhide-apply.sh hide [сек] | show | status - скрыть/вернуть полосы SystemUI (TopCarSystemBar,
# BottomCarSystemBar) для «Полного экрана EvoDeck». docs/FULLSCREEN.md.
# hide   - поднять хук (evo-bardim-apply.sh on: он же открывает и закрывает SELinux-окно), записать
#          bar.hide = «1 <срок>» и дождаться подтверждения. Срок — аптайм; не продлили — хук вернёт полосы сам;
# show   - записать «0» и дождаться, что хук вернул окна;
# status - файл, состояние и живость хука, без изменений.
# Успех — только по /dev/evodeck/barhide.state, который пишет сам хук. bar.dim не трогаем.
set -u

DIR=$(cd "$(dirname "$0")" && pwd)
[ -r "$DIR/evo-common.sh" ] || { echo "APPLY_FAIL no evo-common.sh"; exit 1; }
. "$DIR/evo-common.sh"

TAG=evo-barhide
LOG=$LOGS/bardim-apply.log
HIDE=$BASE/bar.hide
STATE=$PIDS/barhide.state
ALIVE=$PIDS/bardim.alive
TARGET=com.android.systemui

CMD=${1:-}
LEASE=${2:-180}
case "$LEASE" in ''|*[!0-9]*) LEASE=180 ;; esac
[ "$LEASE" -lt 30 ] && LEASE=30
[ "$LEASE" -gt 600 ] && LEASE=600

# На месте: хук держит fd открытым, подмена inode оставила бы его со старым значением.
put_hide() {
    { printf '%s\n' "$1" > "$HIDE"; } 2>/dev/null
    chmod 666 "$HIDE" 2>/dev/null
}

# barhide.state -> $S_PID $S_HIDE $S_DONE $S_HIDDEN.
read_state() {
    S_PID=; S_HIDE=; S_DONE=0; S_HIDDEN=0
    evo_read "$STATE"
    for _w in $EVO_VAL; do
        case "$_w" in
            pid=*) S_PID=${_w#pid=} ;;
            hide=*) S_HIDE=${_w#hide=} ;;
            done=*) S_DONE=${_w#done=} ;;
            hidden=*) S_HIDDEN=${_w#hidden=} ;;
        esac
    done
    case "$S_DONE" in ''|*[!0-9]*) S_DONE=0 ;; esac
    case "$S_HIDDEN" in ''|*[!0-9]*) S_HIDDEN=0 ;; esac
}

resident() { grep -qsE 'evo-bardimhook(32|64)\.so' "/proc/$1/maps" 2>/dev/null; }

alive_fresh() {
    evo_read "$ALIVE"
    _hb=$EVO_VAL
    case "$_hb" in ''|*[!0-9]*) return 1 ;; esac
    _evo_uptime
    [ -n "$EVO_VAL" ] && [ $((EVO_VAL - _hb)) -lt 15 ]
}

# Ждать до ~6 с: $1 = hide|show.
confirm() {
    _cn=0
    while [ "$_cn" -lt 12 ]; do
        read_state
        if [ "$S_PID" = "$PID" ]; then
            case "$1:$S_HIDE" in
                hide:1) [ "$S_DONE" -gt 0 ] && [ "$S_HIDDEN" -eq "$S_DONE" ] && return 0 ;;
                show:0) [ "$S_HIDDEN" -eq 0 ] && return 0 ;;
            esac
        fi
        _cn=$((_cn + 1))
        evo_sleep
    done
    return 1
}

fail() {
    evo_log "barhide $CMD: $1"
    echo "APPLY_FAIL $TAG $1"
    exit 1
}

evo_log_init

case "$CMD" in
hide)
    evo_killed
    evo_wait_pid "$TARGET" || fail "нет процесса SystemUI"
    if ! resident "$PID" || ! alive_fresh; then
        _out=$(sh "$DIR/evo-bardim-apply.sh" on 2>&1 | tail -n 1)
        case "$_out" in APPLY_OK*) ;; *) fail "хук не поднялся: $_out" ;; esac
        # Скрипт мог перезапустить SystemUI: pid уже другой.
        evo_wait_pid "$TARGET" || fail "нет процесса SystemUI"
    fi
    # Хук прошлой версии о скрытии не знает и состояния не пишет. SystemUI ради этого не перезапускаем.
    _n=0
    while :; do
        read_state
        [ "$S_PID" = "$PID" ] && break
        _n=$((_n + 1))
        [ "$_n" -ge 6 ] && fail "в SystemUI старый хук, нужна перезагрузка ГУ"
        evo_sleep
    done
    WAS=$S_HIDE
    _evo_uptime
    [ -n "$EVO_VAL" ] || fail "аптайм не прочитан"
    put_hide "1 $((EVO_VAL + LEASE))"
    if confirm hide; then
        [ "$WAS" = 1 ] || evo_log "barhide hide: ok done=$S_DONE lease=$LEASE"
        echo "APPLY_OK $TAG hide done=$S_DONE"
        exit 0
    fi
    # Неподтверждённое не оставляем: полосы могли скрыться наполовину.
    put_hide 0
    fail "не подтверждено (hide=$S_HIDE done=$S_DONE hidden=$S_HIDDEN)"
    ;;
show)
    # Kill-switch возврату полос не мешает. Файл — первым делом, даже если дальше что-то не выйдет.
    [ -f "$HIDE" ] && put_hide 0
    PID=$(pidof "$TARGET" 2>/dev/null)
    PID=${PID%%[!0-9]*}
    read_state
    if [ -z "$PID" ] || ! resident "$PID" || [ "$S_PID" != "$PID" ]; then
        echo "APPLY_OK $TAG show (скрывать было некому)"
        exit 0
    fi
    WAS=$S_HIDE
    confirm show || fail "полосы не вернулись (hide=$S_HIDE hidden=$S_HIDDEN)"
    [ "$WAS" = 0 ] || evo_log "barhide show: ok"
    echo "APPLY_OK $TAG show"
    exit 0
    ;;
status)
    PID=$(pidof "$TARGET" 2>/dev/null)
    PID=${PID%%[!0-9]*}
    evo_read "$HIDE"
    _file=$EVO_VAL
    read_state
    _r=no; [ -n "$PID" ] && resident "$PID" && _r=yes
    _a=no; alive_fresh && _a=yes
    echo "APPLY_OK $TAG status file='$_file' pid=$PID hook=$_r alive=$_a state_pid=$S_PID hide=$S_HIDE done=$S_DONE hidden=$S_HIDDEN"
    exit 0
    ;;
*)
    echo "APPLY_FAIL usage: $0 hide [sec]|show|status"
    exit 2
    ;;
esac
