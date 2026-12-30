#!/system/bin/sh
# evo-adapter.sh set <KEY> <VALUE> | get <KEY> | setmany K=V ...
# Чтение/запись настроек через SeresPlatformAdapter (нативно).
# app_process идёт в окне permissive (evo_se_open из evo-common.sh) со сроком ADAPTER_TIMEOUT;
# Enforcing возвращается сразу после команды и при обрыве сессии (ловушки EXIT/HUP/INT/TERM).
DIR=$(cd "$(dirname "$0")" && pwd)
ADAPTER_TIMEOUT=60
EVO_ROOT=/data/local/tmp/evodeck
DEX="$EVO_ROOT/apply/evo.dex"; [ -s "$DEX" ] || DEX="$DIR/evo.dex"
# Без файла процесс упал бы с кодом 134, а окно permissive открылось бы зря.
[ -s "$DEX" ] || { echo "EVOADAPTER_FAIL evo.dex пуст или не разложен, запуск отменён"; exit 1; }
CP="$DEX"
# Классы SeresPlatformAdapter разбросаны по apk системных приложений. Раньше путь брали
# через `pm path` — на F515 PackageManager отвечает десятки секунд/висит (проверено
# 20.12.2026), поэтому берём codePath из /data/system/packages.xml и apk из каталога.
for PKG in com.seres.publicadapter com.seres.hvac com.seres.settings com.seres.desktop com.seres.launcher com.android.car.carlauncher com.seres.media.listen; do
    P=$(grep -o "<package name=\"$PKG\"[^>]*codePath=\"[^\"]*\"" /data/system/packages.xml 2>/dev/null | sed -n 's/.*codePath="\([^"]*\)".*/\1/p' | head -1)
    [ -n "$P" ] || continue
    for A in "$P"/*.apk; do
        [ -f "$A" ] && CP="$CP:$A"
    done
done
export CLASSPATH="$CP"

# На время app_process SELinux permissive (как раньше), затем обязательно возвращаем Enforcing.
TAG=evo-adapter
if [ -r "$DIR/evo-common.sh" ]; then
    . "$DIR/evo-common.sh"
    evo_se_open
else
    # Без evo-common.sh (старая раскладка): своё окно с той же гарантией возврата.
    OLD=$(getenforce 2>/dev/null)
    evo_se_close() { [ "$OLD" = Enforcing ] && setenforce 1 2>/dev/null; OLD=; return 0; }
    trap 'evo_se_close' EXIT
    trap 'exit 1' INT TERM HUP
    setenforce 0 2>/dev/null
fi

# Код 124/137 — EvoAdapter убит по сроку.
OUT=$(timeout -s KILL "$ADAPTER_TIMEOUT" app_process /system/bin EvoAdapter "$@" 2>&1); RC=$?
evo_se_close

if [ "$1" = "set" ]; then
    APPLY="$EVO_ROOT/apply"; mkdir -p "$APPLY" 2>/dev/null
    if [ "$RC" = "0" ] && printf '%s' "$OUT" | grep -q 'EVOADAPTER_SET'; then
        # EvoAdapter returns actual=... after readback. Persist the REAL value,
        # not the requested one: a mismatch must show as "off" in the UI.
        ACT=$(printf '%s' "$OUT" | sed -n 's/.*actual=\([^ ]*\).*/\1/p' | head -1)
        case "$ACT" in ""|unknown|null) ACT="unknown" ;; esac
        case "$2" in
            ID_VCH_POWER_MODE) printf '%s' "$ACT" > "$APPLY/status-power_mode" 2>/dev/null ;;
            ID_SETTING_DRIVE_MODE) printf '%s' "$ACT" > "$APPLY/status-drive_mode" 2>/dev/null ;;
        esac
        chmod 666 "$APPLY/status-power_mode" "$APPLY/status-drive_mode" 2>/dev/null
    elif printf '%s' "$OUT" | grep -q 'EVOADAPTER_UNSUPPORTED'; then
        case "$2" in
            ID_VCH_POWER_MODE) rm -f "$APPLY/status-power_mode" 2>/dev/null ;;
            ID_SETTING_DRIVE_MODE) rm -f "$APPLY/status-drive_mode" 2>/dev/null ;;
        esac
    fi
    echo "$OUT"
    exit "$RC"
fi
printf '%s\n' "$OUT"
exit "$RC"
