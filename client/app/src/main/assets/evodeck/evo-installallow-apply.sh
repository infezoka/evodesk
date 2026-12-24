#!/system/bin/sh
# evo-installallow-apply.sh on|off|apply|status
# Разрешить установку APK сторонним GUI-установщикам нативно:
# bind-mount копии /vendor/etc/data/install_config.json с installEnabled=true,
# adbEnabled=true и перезапуск com.android.packageinstaller, чтобы он перечитал конфиг.
set -u

DIR=$(cd "$(dirname "$0")" && pwd)
EVO_ROOT=/data/local/tmp/evodeck
APPLY="$EVO_ROOT/apply"
RUN="$EVO_ROOT/run"
LOG="$EVO_ROOT/logs/installallow-trace.log"
STATUS="$APPLY/status-install_allow"
TARGET=/vendor/etc/data/install_config.json
ALT=/vendor/etc/data/ts_install_config.json
SRC="$EVO_ROOT/install_config.json"

mkdir -p "$APPLY" "$RUN" "$EVO_ROOT/logs" 2>/dev/null

log() {
    printf '%s [evo-installallow] %s\n' "$(date +%s)" "$*" >> "$LOG" 2>/dev/null
}

write_status() {
    printf '%s' "$1" > "$STATUS" 2>/dev/null
    chmod 666 "$STATUS" 2>/dev/null
}

is_mounted() {
    grep -qs " $TARGET " /proc/mounts
}

kill_installer() {
    for p in $(pidof com.android.packageinstaller 2>/dev/null); do
        kill -9 "$p" 2>/dev/null
    done
}

# Неизвестная/пустая команда -- usage, а не молчаливое on.
CMD="${1:-}"
case "$CMD" in
    on|off|apply|status) ;;
    *) echo "APPLY_FAIL usage: $0 on|off|apply|status"; exit 2 ;;
esac
if [ "$CMD" = "apply" ]; then
    val=$(cat "$STATUS" 2>/dev/null)
    if [ "$val" = "off" ]; then CMD=off; else CMD=on; fi
fi

if [ "$CMD" = "status" ]; then
    if is_mounted; then echo on; else echo off; fi
    exit 0
fi

if [ "$CMD" = "off" ]; then
    changed=0
    # bind мог лечь несколько раз (повторные on): снимаем, пока смонтировано; занят -- lazy.
    _n=0
    while is_mounted && [ "$_n" -lt 4 ]; do
        umount "$TARGET" 2>/dev/null || umount -l "$TARGET" 2>/dev/null
        changed=1
        _n=$((_n + 1))
    done
    if is_mounted; then
        # Конфиг всё ещё подменён: функция фактически включена, off не удался.
        write_status on
        log "off failed: still mounted"
        echo "APPLY_FAIL evo-installallow off: still mounted"
        exit 1
    fi
    [ "$changed" = "1" ] && kill_installer
    write_status off
    log "off mounted=0 changed=$changed"
    echo "APPLY_OK evo-installallow off"
    exit 0
fi

# on
BASE="$TARGET"
[ -f "$BASE" ] || BASE="$ALT"
if [ ! -f "$BASE" ]; then
    echo "APPLY_FAIL evo-installallow no config"
    exit 1
fi
if is_mounted; then
    write_status on
    log "on already mounted"
    echo "APPLY_OK evo-installallow on (mounted)"
    exit 0
fi

sed -e 's/"installEnabled"[[:space:]]*:[[:space:]]*false/"installEnabled": true/' \
    -e 's/"adbEnabled"[[:space:]]*:[[:space:]]*false/"adbEnabled": true/' \
    "$BASE" > "$SRC.tmp" 2>/dev/null || {
    echo "APPLY_FAIL evo-installallow sed"
    exit 1
}
mv -f "$SRC.tmp" "$SRC"
chmod 644 "$SRC" 2>/dev/null

if [ -r "$DIR/evo-common.sh" ]; then
    # Окно через общий реестр SELinux-hold (docs/SELINUX-HOLD.md): не вернёт Enforcing посреди
    # чужого окна. evo-common переопределяет CMD/BASE — сохраняем свои.
    _ia_cmd=$CMD
    _ia_base=$BASE
    TAG=evo-installallow
    . "$DIR/evo-common.sh"
    CMD=$_ia_cmd
    BASE=$_ia_base
    LOG="$EVO_ROOT/logs/installallow-trace.log"
    restore() { evo_se_close; }
    evo_se_open
else
    ENF=$(getenforce 2>/dev/null)
    restore() {
        [ "$ENF" = "Enforcing" ] && setenforce 1 2>/dev/null
    }
    # Обрыв ADB-сессии (HUP) или kill посреди окна: ловушка EXIT вернёт Enforcing.
    trap restore EXIT
    trap 'exit 1' HUP INT TERM
    setenforce 0 2>/dev/null
fi
chcon u:object_r:vendor_configs_file:s0 "$SRC" 2>/dev/null
timeout -s KILL 10 mount -o bind "$SRC" "$TARGET" 2>/dev/null
rc=$?
restore
trap - EXIT HUP INT TERM

if [ "$rc" != "0" ] || ! is_mounted; then
    write_status off
    log "mount failed rc=$rc"
    echo "APPLY_FAIL evo-installallow mount rc=$rc"
    exit 1
fi
kill_installer
write_status on
log "on mounted src=$SRC base=$BASE"
echo "APPLY_OK evo-installallow on"
exit 0
