#!/system/bin/sh
# evo-car.sh <list|get ...> — чтение свойств машины через CarService (нативно).
# app_process идёт в окне permissive (evo_se_open из evo-common.sh): без exec, со сроком
# (timeout -s KILL), Enforcing возвращается и при обрыве ADB-сессии (ловушки EXIT/HUP/INT/TERM).
# Вывод и код возврата — от EvoCar как раньше; 124/137 — EvoCar убит по сроку.
DIR=$(cd "$(dirname "$0")" && pwd)
EVO_ROOT=/data/local/tmp/evodeck
DEX="$EVO_ROOT/apply/evo.dex"; [ -s "$DEX" ] || DEX="$DIR/evo.dex"
# Без файла процесс упал бы с кодом 134, а окно permissive открылось бы зря.
[ -s "$DEX" ] || { echo "EVOCAR_FAIL evo.dex пуст или не разложен, запуск отменён"; exit 1; }
# Срок EvoCar, с: вызывающий (CarPropClimateTransport) ждёт 6 с, дольше процесс не нужен.
CAR_TIMEOUT=10
TAG=evo-car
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
export CLASSPATH="$DEX"
timeout -s KILL "$CAR_TIMEOUT" app_process /system/bin EvoCar "$@"
RC=$?
evo_se_close
exit "$RC"
