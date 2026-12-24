#!/system/bin/sh
# evo-keys-apply.sh on|off|apply [источник] — кнопки руля нативно (docs/WHEEL-KEYS.md §10).
# on    — (пере)запустить помощник EvoKeys (evo.dex): app_process uid 1000 в домене shell,
#         колбэки вендорского input_policy (сцены 507 монитор, 525 забор 85/87/88);
# off   — помощник снимает колбэки и выходит (enabled=off), кнопки штатно; если Sera была снята с кнопки 231
#         (токен nosera), перезапускаем её процесс: сцену 517 она регистрирует только при старте (§12);
# apply — по сохранённому статусу apply/status-evo_keys.
# Работает в Enforcing: runcon u:r:shell:s0 из root (su). Без сторожей: перезапуск после
# ребута/смерти делает EvoDeck (WheelAgentSync.guard).
# Одновременно работает один экземпляр (лок $LOCK): на загрузке on зовут и BootReceiver, и guard, а второй
# запуск гасил помощника, которого только что поднял первый. Причина отказа -- в APPLY_FAIL и agent.log.
set -u

DIR=$(cd "$(dirname "$0")" && pwd)
[ -r "$DIR/evo-common.sh" ] || { echo "APPLY_FAIL no evo-common.sh"; exit 1; }
. "$DIR/evo-common.sh"

TAG=evo-keys
KEYS=${EVO_KEYS_DIR:-/data/local/tmp/evodeck-keys}
LOG=$KEYS/agent.log
STATUS=$DIR/status-evo_keys
TMP_STATUS=$RUN/evo_keys-status
OUT=$RUN/evo-keys.out

evo_cmd "${1:-}"
# Кто звал: пишется в agent.log как from=. Без этого 23.12 было не понять, чей второй on и чей off.
CALLER=$(printf '%s' "${2:-}" | tr -cd 'A-Za-z0-9._-')
CALLER=${CALLER:-unknown}
evo_killed

mkdir -p "$KEYS" 2>/dev/null
chmod 777 "$KEYS" 2>/dev/null
[ -f "$LOG" ] || : > "$LOG"
chown 1000:1000 "$LOG" 2>/dev/null
chmod 644 "$LOG" 2>/dev/null
for f in enabled active agent.pid agent.version voice; do
    [ -f "$KEYS/$f" ] || : > "$KEYS/$f"
    chmod 666 "$KEYS/$f" 2>/dev/null
done

if [ "$CMD" = "apply" ]; then
    evo_read "$STATUS"
    case "$EVO_VAL" in on) CMD=on ;; *) CMD=off ;; esac
fi

DEX=${EVO_KEYS_DEX:-$AGENTS/evo.dex}
[ -f "$DEX" ] || DEX="$DIR/evo.dex"
# Должно совпадать с EvoKeys.VERSION (native/src/EvoKeys.java) и WheelAgentSync.AGENT_VERSION.
WANT_VERSION=EVO_KEYS_AGENT_VERSION=j6

# Командная строка процесса $1 -> $LINE. Процесс может исчезнуть в любой момент; `2>/dev/null` снаружи скобок,
# иначе ошибку открытия печатает сам shell, а приложение показывает последнюю строку -- и терялась причина.
keys_line() {
    LINE=
    { LINE=$(tr '\000' ' ' < "/proc/$1/cmdline"); } 2>/dev/null
    return 0
}

# 0 -- процесс $1 и есть помощник (а не sh -c, который его запускает).
keys_is() {
    case "$1" in ''|*[!0-9]*) return 1 ;; esac
    keys_line "$1"
    case "$LINE" in *CLASSPATH=*) return 1 ;; *'EvoKeys run'*) return 0 ;; esac
    return 1
}

# pid живого EvoKeys из agent.pid -> $PID (пусто, если нет).
keys_pid() {
    PID=
    evo_read "$KEYS/agent.pid"
    keys_is "$EVO_VAL" && PID=$EVO_VAL
    return 0
}

# Все живые помощники -> $ALL, последний -> $FOUND: виден сразу после exec, ещё до записи agent.pid.
keys_scan() {
    ALL=
    FOUND=
    for p in $(pgrep -f '[E]voKeys run' 2>/dev/null); do
        keys_is "$p" || continue
        ALL="$ALL $p"
        FOUND=$p
    done
    # pgrep не ответил -- верим хотя бы agent.pid.
    if [ -z "$FOUND" ]; then
        keys_pid
        FOUND=$PID
        ALL=$PID
    fi
    return 0
}

# Остановить помощника: enabled=off, ждать штатного выхода (снятие колбэков) до ~4 с, затем kill.
keys_stop() {
    printf 'off\n' > "$KEYS/enabled" 2>/dev/null
    keys_pid
    [ -n "$PID" ] || [ -z "$EVO_VAL" ] || evo_log "agent.pid=$EVO_VAL is stale, ignored"
    keys_scan
    _n=0
    while [ -n "$ALL" ] && [ $_n -lt 8 ]; do evo_sleep; _n=$((_n + 1)); keys_scan; done
    for p in $ALL; do
        kill -9 "$p" 2>/dev/null
        evo_log "kill -9 $p (no clean exit)"
    done
    return 0
}

# ---- Sera на кнопке 231 ----
SERA=com.huawei.voice.car

# on|off|absent|unknown -> $SERA_ST: стоит ли сцена 517 в маршруте 231 (как EvoKeys.parseSera).
keys_sera() {
    SERA_ST=$(timeout -s KILL 4 dumpsys activity service com.core.system.service/.CoreSystemServer </dev/null 2>/dev/null | awk '
        /mKeycodeMap\.keycode:/ { cur = ($NF == "231"); if (cur) seen = 1; next }
        /mKeycodeMap index:/ { if (cur && /sceneType: 517,/) on = 1; next }
        /mCallbackList index:/ { if (/sceneType: 517[^0-9]*$/) reg = 1 }
        { cur = 0 }
        END { print (!seen ? "unknown" : on ? "on" : reg ? "off" : "absent") }')
    [ -n "$SERA_ST" ] || SERA_ST=unknown
    return 0
}

# Вернуть Sera на кнопку. am force-stop нельзя: снимает её службы доступности. Ждём в фоне: вызвавший ждёт до 8 с.
keys_sera_back() {
    SERA_MSG=
    keys_sera
    if [ "$SERA_ST" != off ]; then
        evo_read "$KEYS/voice"
        # Маршрут не прочитался, а помощник Sera снимал: сами не трогаем, ребут вернёт точно.
        case "$SERA_ST:$EVO_VAL" in
            unknown:sera=off*)
                evo_log "sera: route unknown, last [$EVO_VAL] -- reboot restores the voice key"
                SERA_MSG="; кнопка голоса вернётся к Sera после перезагрузки ГУ" ;;
            *) : > "$KEYS/voice" ;;
        esac
        return 0
    fi
    _sp=$(pidof "$SERA" 2>/dev/null)
    _sp=${_sp%%[!0-9]*}
    evo_log "sera: scene 517 is off the voice key, restarting pid=${_sp:-none}"
    [ -n "$_sp" ] && kill -9 "$_sp" 2>/dev/null
    SERA_MSG="; Sera перезапущена, кнопка голоса снова её"
    (
        trap - EXIT
        trap '' HUP
        _si=0
        while [ $_si -lt 12 ]; do
            sleep 2
            _si=$((_si + 1))
            # Сама не поднялась -- её же служба без интерфейса.
            if [ $_si = 3 ] && [ -z "$(pidof "$SERA" 2>/dev/null)" ]; then
                runcon u:r:shell:s0 timeout -s KILL 6 cmd activity startservice \
                    -n "$SERA/com.huawei.vassistant.carui.service.HiVoiceKeepAliveService" >/dev/null 2>&1
            fi
            keys_sera
            [ "$SERA_ST" = on ] && break
        done
        evo_log "sera: voice key state=$SERA_ST after ~$((_si * 2))s"
        [ "$SERA_ST" = on ] && : > "$KEYS/voice"
    ) </dev/null >/dev/null 2>&1 &
    return 0
}

# ---- Лок этого скрипта. Имя не evo-inject-*: иначе он считался бы SELinux-hold и задерживал возврат Enforcing. ----
LOCK=$HOLDS/evo-keys.lock
keys_unlock() {
    evo_read "$LOCK/pid"
    [ "$EVO_VAL" = "$$" ] && rm -rf "$LOCK" 2>/dev/null
    return 0
}

# Код 1 -- другой экземпляр занят дольше ~45 с. $WAITED=1 -- ждали.
keys_lock() {
    WAITED=0
    _kn=0
    while ! mkdir "$LOCK" 2>/dev/null; do
        WAITED=1
        _kn=$((_kn + 1))
        [ "$_kn" -gt 90 ] && return 1
        evo_read "$LOCK/pid"
        _kp=$EVO_VAL
        # Держатель умер (или за ~5 с не записал pid) -- лок ничей.
        if { [ -n "$_kp" ] && ! _evo_same_proc "$LOCK" "$_kp"; } || { [ -z "$_kp" ] && [ "$_kn" -gt 10 ]; }; then
            evo_read "$LOCK/pid"
            [ "$EVO_VAL" = "$_kp" ] && rm -rf "$LOCK" 2>/dev/null
            continue
        fi
        evo_sleep
    done
    _evo_uptime
    _ku=$EVO_VAL
    _evo_starttime $$
    { echo "${_ku:--} ${EVO_VAL:--}" > "$LOCK/meta"; echo $$ > "$LOCK/pid"; } 2>/dev/null
    trap 'keys_unlock' EXIT
    trap 'exit 1' INT TERM HUP
    return 0
}

if ! keys_lock; then
    evo_log "$CMD: another evo-keys-apply.sh is still running from=$CALLER by=$$"
    echo "APPLY_FAIL $TAG busy: другой запуск не закончился за 45 с"
    exit 1
fi

if [ "$CMD" = "off" ]; then
    keys_stop
    keys_sera_back
    evo_put off "$STATUS" "$TMP_STATUS"
    evo_log "off from=$CALLER by=$$"
    echo "APPLY_OK $TAG off$SERA_MSG"
    exit 0
fi

[ -f "$DEX" ] || { echo "APPLY_FAIL $TAG no evo.dex"; exit 1; }

# Уже запущен актуальный агент с enabled=on — не перезапускаем: BootReceiver/CapabilityExecutor
# и guard могут звать on повторно, а keys_stop удаляет agent.pid и мог спровоцировать
# watchdog/rollback off.
keys_scan
keys_pid
# Помощник один и жив, а маркера нет (не записался, стёрт) -- вернуть маркер, а не перезапускать.
if [ -z "$PID" ] && [ -n "$FOUND" ] && [ "$ALL" = " $FOUND" ]; then PID=$FOUND; fi
_ke=$(tr -d '\r\n' < "$KEYS/enabled" 2>/dev/null)
_kv=$(head -n 1 "$KEYS/agent.version" 2>/dev/null | tr -d '\r\n')
if [ -n "$PID" ] && [ "$_ke" = "on" ] && [ "$_kv" = "$WANT_VERSION" ]; then
    evo_read "$KEYS/agent.pid"
    if [ "$EVO_VAL" != "$PID" ]; then
        printf '%s\n' "$PID" > "$KEYS/agent.pid"
        chmod 666 "$KEYS/agent.pid" 2>/dev/null
        evo_log "on: marker restored pid=$PID (was ${EVO_VAL:-empty})"
    fi
    evo_put on "$STATUS" "$TMP_STATUS"
    evo_log "on: already running pid=$PID ($_kv) from=$CALLER by=$$"
    echo "APPLY_OK $TAG on pid=$PID уже запущен"
    exit 0
fi

# Пока ждали, помощника поднял другой экземпляр: второй перезапуск только снял бы перехват на несколько секунд.
if [ "$WAITED" = 1 ]; then
    keys_pid
    evo_read "$KEYS/enabled"
    if [ -n "$PID" ] && [ "$EVO_VAL" = on ]; then
        evo_put on "$STATUS" "$TMP_STATUS"
        evo_log "on: already started by another run, pid=$PID from=$CALLER by=$$"
        echo "APPLY_OK $TAG on pid=$PID уже запущен другим вызовом"
        exit 0
    fi
fi

keys_stop

# Не запускаем EvoKeys внутри короткого чужого Permissive-окна (EvoCar/климат):
# после возврата Enforcing агент может потерять доступ к своим файлам и выйти.
# Ждём только реальное чужое окно: getenforce=Permissive И есть живой hold evo-inject-*.lock без done.
# Пустой getenforce/Enforcing или нет живых hold (Permissive выставлен вручную/навсегда) -- не ждём.
# Только чтение: протухшие hold не трогаем (это дело evo_hold_release/evo_lock).
keys_live_hold() {
    for _kl in "$HOLDS"/evo-inject-*.lock; do
        [ -d "$_kl" ] || continue
        [ -f "$_kl/done" ] && continue
        _evo_hold_live "$_kl" && return 0
    done
    return 1
}

keys_wait_enforcing() {
    _wi=0
    _we=$(getenforce 2>/dev/null)
    while [ "$_we" = "Permissive" ] && [ $_wi -lt 12 ] && keys_live_hold; do
        evo_sleep
        _wi=$((_wi + 1))
        _we=$(getenforce 2>/dev/null)
    done
    [ "$_wi" -gt 0 ] && [ "$_we" != "Enforcing" ] && \
        evo_log "on: SELinux=${_we:-?} after ${_wi} waits for foreign hold, launching anyway"
    return 0
}

# Запуск. Домен shell обязателен: из su колбэки system_server не доходят (avc denied binder call).
keys_launch() {
    keys_wait_enforcing
    : > "$KEYS/agent.pid"
    # EvoKeys запускается как uid 1000 (system) и пишет agent.pid сам: после удаления
    # старого файла : > создаёт root:root 644, и агент получал EACCES — watchdog
    # решал, что агент не поднялся, и откатывал on -> off.
    chmod 666 "$KEYS/agent.pid" 2>/dev/null
    printf 'on\n' > "$KEYS/enabled"
    chmod 666 "$KEYS/enabled" 2>/dev/null
    # Метка в журнале: `installed pid=N` ищем только после неё -- после ребута pid часто тот же, что в прошлый раз.
    MARKLINE="on: launch try=$1 by=$$ from=$CALLER up=$(cut -d' ' -f1 /proc/uptime 2>/dev/null)"
    evo_log "$MARKLINE"
    runcon u:r:shell:s0 /system/bin/sh -c \
        "CLASSPATH='$DEX' setsid app_process /system/bin EvoKeys run </dev/null >'$OUT' 2>&1 &" 2>>"$OUT"
    RC=$?
}

# Строка `installed pid=$1` этого запуска -> $INST.
keys_installed() {
    INST=$(sed -n "/by=$$ /,\$p" "$LOG" 2>/dev/null | grep "installed pid=$1 " | tail -n 1 | cut -d' ' -f3-)
}

# Последнее, что сказал помощник (или загрузчик), -> $WHY.
keys_why() {
    WHY=$(tail -n 2 "$OUT" 2>/dev/null | tr '\n' ' ')
    [ -n "$WHY" ] || WHY="вывода нет"
}

_try=1
keys_launch 1
_n=0
_gone=0
SEEN=
# До ~25 с: на загрузке ГУ JVM помощника стартует дольше прежних 8 с. Скрипт тогда писал enabled=off, и помощник,
# едва поднявшись, читал off и выходил.
while [ "$RC" = 0 ] && [ $_n -lt 50 ]; do
    evo_sleep
    _n=$((_n + 1))
    keys_scan
    if [ -n "$FOUND" ]; then
        SEEN=$FOUND
        _gone=0
        keys_installed "$FOUND"
        keys_pid
        if [ -n "$INST" ]; then
            # Если EvoKeys не смог записать agent.pid (EACCES/другой uid), маркер
            # ставит скрипт root'ом — иначе watchdog/guard решат, что агент не поднялся.
            if [ "$PID" != "$FOUND" ]; then
                printf '%s\n' "$FOUND" > "$KEYS/agent.pid"
                chmod 666 "$KEYS/agent.pid" 2>/dev/null
            fi
            evo_put on "$STATUS" "$TMP_STATUS"
            evo_log "on pid=$FOUND ready in ~$((_n / 2))s try=$_try"
            echo "APPLY_OK $TAG on pid=$FOUND $INST"
            exit 0
        fi
        # Работает, но input_policy ещё не готов: подключится сам, держать вызвавшего незачем.
        [ -n "$PID" ] && [ $_n -ge 16 ] && break
        continue
    fi
    _gone=$((_gone + 1))
    # Был и пропал (два раза подряд) либо не появился за ~5 с -- одна повторная попытка.
    if { [ -n "$SEEN" ] && [ $_gone -ge 2 ]; } || [ $_gone -ge 10 ]; then
        keys_why
        _st="process never appeared"
        [ -n "$SEEN" ] && _st="pid=$SEEN exited"
        evo_log "on: try=$_try $_st: $WHY"
        [ $_try -ge 2 ] && break
        _try=2
        SEEN=
        _gone=0
        sleep 1
        keys_launch 2
    fi
done

if [ "$RC" != 0 ]; then
    printf 'off\n' > "$KEYS/enabled"
    keys_why
    evo_log "on: runcon rc=$RC: $WHY"
    echo "APPLY_FAIL $TAG runcon rc=$RC $WHY"
    exit 1
fi
keys_scan
if [ -n "$FOUND" ]; then
    # Жив: не гасим. Маркер ставим сами, если помощник ещё не успел: по нему EvoDeck видит процесс.
    keys_pid
    if [ "$PID" != "$FOUND" ]; then
        printf '%s\n' "$FOUND" > "$KEYS/agent.pid"
        chmod 666 "$KEYS/agent.pid" 2>/dev/null
    fi
    evo_put on "$STATUS" "$TMP_STATUS"
    TAILL=$(tail -n 1 "$LOG" 2>/dev/null)
    evo_log "on pid=$FOUND pending after ~$((_n / 2))s try=$_try"
    echo "APPLY_OK $TAG on pid=$FOUND pending: $TAILL"
    exit 0
fi
printf 'off\n' > "$KEYS/enabled"
keys_why
evo_log "on: FAILED after $_try tries: $WHY"
echo "APPLY_FAIL $TAG not started after $_try tries: ${SEEN:+pid=$SEEN вышел; }$WHY"
exit 1
