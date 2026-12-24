#!/system/bin/sh
# evo-logfix-apply.sh on|off|apply|check|clean -- «Фиксы прошивки: логи» (docs/FIRMWARE-LOG-FIXES.md).
# Только runtime Android (свойства logd, сервисы init, логи EvoDeck); QNX/rootfs не трогаем.
# on    -- записать on и применить (идемпотентно):
#          * кольцо logd 2M: persist.logd.size + logcat -b main/system/crash -G 2M;
#          * prune-список logd: ~uid Яндекс Навигатора и Huawei Maps (их записи logd
#            вытесняет первыми), чужие записи списка сохраняются;
#          * заводская отладка: stop systemlogserver (дамп /androidlog) и kill заводского
#            `tcpdump -i any` (пишет pcap в /data/tcpdump1). tcpdump из adb shell не трогаем;
#          * логи /data/local/tmp/evodeck/logs/*: файл больше 1 МБ -> последние 768 КБ.
#          Старые /androidlog и /data/tcpdump1 здесь не трогаем и не считаем: на загрузке это лишний I/O.
#          Исходные значения -- один раз в $RUN/logfix-orig (переживает ребут; для отката).
# off   -- записать off и откатить по $RUN/logfix-orig: размер, буферы, prune-список без
#          ~uid, systemlogserver запустить, если он работал до нас. tcpdump сами не
#          поднимаем (его запускает прошивка на загрузке).
# apply -- по сохранённому статусу (нет файла -> on: функция по умолчанию включена).
# clean -- старые заводские дампы: файлы старше CLEAN_DAYS суток в /androidlog и /data/tcpdump1. Только когда
#          systemlogserver и заводской tcpdump остановлены. Хранитель зовёт раз за загрузку, через 10 минут.
# check -- только чтение: строка LOGFIX_STATE для хранителя (FeatureKeeper).
set -u

DIR=$(cd "$(dirname "$0")" && pwd)
# Проверка до `.`: ошибка спецвстроенной `.` в mksh завершает скрипт раньше `||`.
[ -r "$DIR/evo-common.sh" ] || { echo "APPLY_FAIL no evo-common.sh"; exit 1; }
. "$DIR/evo-common.sh"

TAG=evo-logfix
LOG=$LOGS/logfix-trace.log
STATUS=$DIR/status-firmware_logs
ORIG=$RUN/logfix-orig
OURS=$RUN/logfix-ours
SIZE=2M
BUFS="main system crash"
PKGS="ru.yandex.yandexnavi com.huawei.maps.auto.app"
BASE_PRUNE='~! ~1000/!'
# Скобки: шаблон не совпадает с командной строкой самого pgrep/pkill.
FACTORY_TCPDUMP='[t]cpdump -i any'
LOG_CAP=1048576
LOG_KEEP=786432
CLEAN_DAYS=7
FACTORY_DIRS=${EVO_FACTORY_DIRS:-"/androidlog /data/tcpdump1"}

# _t <сек> cmd... -- команда с жёстким сроком (logd/init могут не ответить).
_t() {
    _ts=$1
    shift
    if command -v timeout >/dev/null 2>&1; then
        timeout -s KILL "$_ts" "$@"
    else
        "$@"
    fi
}

# Размер кольца буфера $1 -> $LF_SZ (256K/2M; пусто -- не прочитан). Формат logcat -g:
# «main: ring buffer is 2 MiB (...)» (новые) или «... is 2Mb (...)» (старые).
lf_buf() {
    LF_SZ=$(_t 5 logcat -b "$1" -g 2>/dev/null |
        sed -n 's/.*ring buffer is \([0-9][0-9]*\) *\([KMG]\).*/\1\2/p' | head -n 1)
}

# Текущий prune-список -> $LF_PRUNE (пробелы схлопнуты).
lf_prune() {
    _pl=$(_t 5 logcat -p 2>/dev/null | head -n 1)
    set -f
    LF_PRUNE=$(echo $_pl)
    set +f
}

# ~uid установленных $PKGS -> $LF_UIDS (нет пакета -- пропуск).
lf_uids() {
    LF_UIDS=
    for _p in $PKGS; do
        _u=$(stat -c %u "/data/data/$_p" 2>/dev/null)
        case "$_u" in ''|*[!0-9]*) continue ;; esac
        LF_UIDS="${LF_UIDS:+$LF_UIDS }~$_u"
    done
}

# lf_merge <текущий> <прошлые ~uid> <~uid> -> $LF_LIST.
# Из текущего убираем только прошлые записи (uid мог смениться после переустановки),
# чужие сохраняем; пусто -- база '~! ~1000/!'; затем добавляем недостающие .
# Та же логика -- LogFixPlan.mergePrune (тесты).
lf_merge() {
    set -f
    LF_LIST=
    for _x in $1; do
        case " $2 " in *" $_x "*) continue ;; esac
        case " $LF_LIST " in *" $_x "*) continue ;; esac
        LF_LIST="${LF_LIST:+$LF_LIST }$_x"
    done
    [ -n "$LF_LIST" ] || LF_LIST=$BASE_PRUNE
    for _x in $3; do
        case " $LF_LIST " in *" $_x "*) ;; *) LF_LIST="$LF_LIST $_x" ;; esac
    done
    set +f
}

# Процесс $1 запущен из adb shell (среди предков adbd) -- это пользователь, не трогаем.
lf_user_proc() {
    _q=$1
    _d=0
    while [ "$_d" -lt 8 ]; do
        _pp=
        { while read -r _k _v _r; do
              [ "$_k" = "PPid:" ] && { _pp=$_v; break; }
          done < "/proc/$_q/status"; } 2>/dev/null
        case "$_pp" in ''|0|1|*[!0-9]*) return 1 ;; esac
        evo_read "/proc/$_pp/comm"
        [ "$EVO_VAL" = adbd ] && return 0
        _q=$_pp
        _d=$((_d + 1))
    done
    return 1
}

# pid заводского tcpdump -> $LF_FPIDS ($LF_FN штук).
lf_factory() {
    LF_FPIDS=
    LF_FN=0
    for _fp in $(_t 5 pgrep -f "$FACTORY_TCPDUMP" 2>/dev/null); do
        case "$_fp" in ''|*[!0-9]*) continue ;; esac
        lf_user_proc "$_fp" && continue
        LF_FPIDS="${LF_FPIDS:+$LF_FPIDS }$_fp"
        LF_FN=$((LF_FN + 1))
    done
}

lf_sls() { LF_SLS=$(getprop init.svc.systemlogserver 2>/dev/null); }

# Значение ключа $1 из $ORIG -> $LF_V (код 1 -- нет файла/ключа).
lf_orig() {
    LF_V=
    [ -f "$ORIG" ] || return 1
    while IFS= read -r _l; do
        case "$_l" in "$1="*) LF_V=${_l#*=}; return 0 ;; esac
    done < "$ORIG" 2>/dev/null
    return 1
}

# Исходное состояние -- один раз (до первого изменения); off его удаляет.
lf_save_orig() {
    [ -s "$ORIG" ] && return 0
    lf_prune
    lf_sls
    {
        echo "size=$(getprop persist.logd.size 2>/dev/null)"
        echo "filter=$(getprop persist.logd.filter 2>/dev/null)"
        echo "ro=$(getprop ro.logd.size 2>/dev/null)"
        echo "prune=$LF_PRUNE"
        for _b in $BUFS; do
            lf_buf "$_b"
            echo "$_b=$LF_SZ"
        done
        echo "sls=$LF_SLS"
    } > "$ORIG.new.$$" 2>/dev/null && mv -f "$ORIG.new.$$" "$ORIG" 2>/dev/null
    rm -f "$ORIG.new.$$" 2>/dev/null
    evo_log "orig saved: $(tr '\n' ' ' < "$ORIG" 2>/dev/null)"
    return 0
}

# логи больше LOG_CAP -> последние LOG_KEEP байт (тот же inode: агенты пишут в O_APPEND).
lf_trim_logs() {
    LF_TRIMMED=0
    for _f in "$LOGS"/*; do
        [ -f "$_f" ] || continue
        case "$_f" in *.lftail) continue ;; esac
        _s=$(stat -c %s "$_f" 2>/dev/null)
        case "$_s" in ''|*[!0-9]*) continue ;; esac
        [ "$_s" -gt "$LOG_CAP" ] || continue
        if tail -c "$LOG_KEEP" "$_f" > "$_f.lftail" 2>/dev/null && cat "$_f.lftail" > "$_f" 2>/dev/null; then
            LF_TRIMMED=$((LF_TRIMMED + 1))
        fi
        rm -f "$_f.lftail" 2>/dev/null
    done
}

# Размер каталога $1 в МБ -> $LF_MB ('?' -- не прочитан). du по 1+ ГБ -- с жёстким сроком.
lf_du() {
    LF_MB=$(_t 8 du -sk "$1" 2>/dev/null | awk '{print int($1/1024); exit}')
    [ -n "$LF_MB" ] || LF_MB='?'
}

# ---------------------------------------------------------------- check (только чтение)
if [ "${1:-}" = check ]; then
    lf_prune
    lf_uids
    _miss=
    set -f
    for _x in $LF_UIDS; do
        case " $LF_PRUNE " in *" $_x "*) ;; *) _miss="${_miss:+$_miss,}$_x" ;; esac
    done
    set +f
    lf_buf main
    lf_sls
    lf_factory
    evo_read "$STATUS"
    echo "LOGFIX_STATE status=${EVO_VAL:-none} size=$(getprop persist.logd.size 2>/dev/null) main=${LF_SZ} miss=${_miss:--} sls=${LF_SLS:--} tcpdump=$LF_FN"
    exit 0
fi

# ---------------------------------------------------------------- clean: старые заводские дампы
if [ "${1:-}" = clean ]; then
    evo_read "$STATUS"
    [ "$EVO_VAL" = off ] && { echo "APPLY_SKIP $TAG clean: фиксы выключены"; exit 0; }
    lf_sls
    lf_factory
    if [ "$LF_SLS" = running ] || [ "$LF_FN" -gt 0 ]; then
        echo "APPLY_SKIP $TAG clean: заводская отладка ещё пишет"
        exit 0
    fi
    _res=
    for _dir in $FACTORY_DIRS; do
        [ -d "$_dir" ] && [ ! -L "$_dir" ] || continue
        lf_du "$_dir"
        _was=$LF_MB
        # Только обычные файлы, без перехода на другие разделы; каталоги остаются.
        _t 60 find "$_dir" -xdev -type f -mtime +$CLEAN_DAYS -exec rm -f {} + 2>/dev/null
        lf_du "$_dir"
        _res="$_res $_dir=${_was}M->${LF_MB}M"
    done
    evo_log "clean:$_res"
    echo "APPLY_OK $TAG clean старше ${CLEAN_DAYS} сут:${_res:- нет каталогов}"
    exit 0
fi

evo_cmd "${1:-}"
evo_killed
evo_log_init

if [ "$CMD" = "apply" ]; then
    evo_read "$STATUS"
    case "$EVO_VAL" in
        off) CMD=off ;;
        *) CMD=on ;;
    esac
fi

# ---------------------------------------------------------------- off: откат
if [ "$CMD" = "off" ]; then
    evo_put off "$STATUS"
    if [ ! -f "$ORIG" ]; then
        evo_log "off: no orig, nothing to restore"
        echo "APPLY_OK $TAG off (не применялось)"
        exit 0
    fi
    _done=
    if lf_orig size; then
        _cur=$(getprop persist.logd.size 2>/dev/null)
        if [ "$_cur" != "$LF_V" ]; then
            setprop persist.logd.size "$LF_V" 2>/dev/null
            _done="$_done size=${LF_V:-default}"
        fi
    fi
    for _b in $BUFS; do
        lf_orig "$_b" || continue
        [ -n "$LF_V" ] || continue
        lf_buf "$_b"
        [ "$LF_SZ" = "$LF_V" ] && continue
        _t 5 logcat -b "$_b" -G "$LF_V" >/dev/null 2>&1 && _done="$_done $_b=$LF_V"
    done
    evo_read "$OURS"
    _ours=$EVO_VAL
    lf_prune
    # logcat -p не ответил: список не знаем -- не трогаем ни его, ни persist.logd.filter
    # (иначе затёрли бы чужие записи базовым '~! ~1000/!'); $ORIG/$OURS оставляем для
    # повторного off (apply по статусу off доделает откат).
    _unread=0
    [ -n "$LF_PRUNE" ] || _unread=1
    if [ "$_unread" = 1 ]; then
        _done="$_done prune=unread"
    else
        lf_merge "$LF_PRUNE" "$_ours" ""
        if [ "$LF_LIST" != "$LF_PRUNE" ]; then
            _t 5 logcat -P "$LF_LIST" >/dev/null 2>&1
            _done="$_done prune"
        fi
        lf_orig filter
        if [ -z "$LF_V" ]; then
            [ -z "$(getprop persist.logd.filter 2>/dev/null)" ] || setprop persist.logd.filter "" 2>/dev/null
        elif [ "$(getprop persist.logd.filter 2>/dev/null)" != "$LF_LIST" ]; then
            setprop persist.logd.filter "$LF_LIST" 2>/dev/null
        fi
    fi
    lf_orig sls
    if [ "$LF_V" = running ]; then
        lf_sls
        if [ "$LF_SLS" != running ]; then
            _t 10 start systemlogserver >/dev/null 2>&1
            _done="$_done systemlogserver=start"
        fi
    fi
    [ "$_unread" = 1 ] || rm -f "$ORIG" "$OURS" 2>/dev/null
    evo_log "off:$_done"
    echo "APPLY_OK $TAG off${_done:- (без изменений)}"
    exit 0
fi

# ---------------------------------------------------------------- on: применить
evo_put on "$STATUS"
lf_save_orig
ok=
bad=
warn=

# 1. Кольцо logd.
_cur=$(getprop persist.logd.size 2>/dev/null)
[ "$_cur" = "$SIZE" ] || setprop persist.logd.size "$SIZE" 2>/dev/null
_bufok=1
for _b in $BUFS; do
    lf_buf "$_b"
    [ -z "$LF_SZ" ] && [ "$_b" = crash ] && continue    # crash-буфера может не быть
    [ "$LF_SZ" = "$SIZE" ] && continue
    _t 5 logcat -b "$_b" -G "$SIZE" >/dev/null 2>&1
    lf_buf "$_b"
    [ "$LF_SZ" = "$SIZE" ] || { _bufok=0; bad="$bad $_b=${LF_SZ:-?}"; }
done
if [ "$(getprop persist.logd.size 2>/dev/null)" = "$SIZE" ] && [ "$_bufok" = 1 ]; then
    ok="$ok ring=$SIZE"
else
    bad="$bad ring(was=${_cur:-empty})"
fi

# 2. prune-список.
evo_read "$OURS"
_prev=$EVO_VAL
lf_uids
lf_prune
if [ -z "$LF_PRUNE" ]; then
    # logcat -p не ответил: текущий список неизвестен -- ни -P, ни setprop, ни $OURS
    # (базовый список затёр бы чужие записи). Повторит хранитель.
    bad="$bad prune=unread"
else
    lf_merge "$LF_PRUNE" "$_prev" "$LF_UIDS"
    if [ "$LF_LIST" != "$LF_PRUNE" ]; then
        _t 5 logcat -P "$LF_LIST" >/dev/null 2>&1
    fi
    [ "$(getprop persist.logd.filter 2>/dev/null)" = "$LF_LIST" ] || setprop persist.logd.filter "$LF_LIST" 2>/dev/null
    evo_put "$LF_UIDS" "$OURS"
    lf_prune
    if [ "$LF_PRUNE" = "$LF_LIST" ]; then
        ok="$ok prune=[${LF_LIST}]"
    else
        bad="$bad prune=[${LF_PRUNE}]"
    fi
fi

# 3. Заводская отладка: systemlogserver.
lf_sls
if [ "$LF_SLS" = running ]; then
    _t 10 stop systemlogserver >/dev/null 2>&1
    sleep 1
    lf_sls
fi
case "$LF_SLS" in
    running) warn="$warn systemlogserver=running" ;;
    *) ok="$ok systemlogserver=${LF_SLS:-none}" ;;
esac

# 4. Заводской tcpdump (не из adb shell).
lf_factory
if [ "$LF_FN" -gt 0 ]; then
    evo_log "tcpdump kill: $LF_FPIDS"
    kill $LF_FPIDS 2>/dev/null
    sleep 1
    lf_factory
    if [ "$LF_FN" -gt 0 ]; then
        kill -9 $LF_FPIDS 2>/dev/null
        sleep 1
        lf_factory
    fi
fi
if [ "$LF_FN" = 0 ]; then ok="$ok tcpdump=0"; else warn="$warn tcpdump=$LF_FN"; fi

# 5. логи.
lf_trim_logs
[ "$LF_TRIMMED" -gt 0 ] && ok="$ok trimmed=$LF_TRIMMED"

evo_log "on: ok:$ok bad:$bad warn:$warn"
# Кольцо и prune-список -- суть функции: их сбой -- APPLY_FAIL (тумблер откатится).
# Заводская отладка, не снятая до конца, -- предупреждение (не блокирует применение).
if [ -z "$bad" ]; then
    echo "APPLY_OK $TAG on$ok${warn:+ partial:$warn}"
    exit 0
fi
echo "APPLY_FAIL $TAG on: не вышло:$bad${warn:+$warn}; ok:$ok"
exit 1
