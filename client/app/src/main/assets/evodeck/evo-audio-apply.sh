#!/system/bin/sh
# evo-audio-apply.sh chime get|0|1|2 | notify get|0..100 | media get|up|down|mute|0..100
#   | list | alarm|ring|system|safety|vehicle get|0..100 | touch|lock|unlock get|0|1
#   | usage N get|0..100 | group ID get|0..100 (диагностика)
# Громкость штатных предупреждений (поворотники/радар, Chime Volume), уведомлений
# (группа USAGE_NOTIFICATION) и музыки (группа USAGE_MEDIA) через ICarAudio.
# list — только чтение: какие группы и регуляторы есть в прошивке (docs/VOLUME.md).
# Вызов идёт через EvoAudio в домене shell: из su домена car_service недоступен.
set -u

DIR=$(cd "$(dirname "$0")" && pwd)
[ -r "$DIR/evo-common.sh" ] || { echo "APPLY_FAIL no evo-common.sh"; exit 1; }
. "$DIR/evo-common.sh"

TAG=evo-audio
DEX="$AGENTS/evo.dex"
[ -f "$DEX" ] || DEX="$DIR/evo.dex"
[ -f "$DEX" ] || { echo "APPLY_FAIL no evo.dex"; exit 1; }

CMD=${1:-get}
ARG=${2:-}
RUN=
case "$CMD" in
    chime)
        case "$ARG" in
            get|0|1|2) RUN="chime $ARG" ;;
        esac
        ;;
    list) RUN="list" ;;
    usage|group)
        # Номер usage/группы — до 4 цифр; настоящие пределы громкости проверяет EvoAudio.
        VAL=${3:-}
        case "$ARG" in
            ''|*[!0-9]*|?????*) ;;
            *)
                case "$VAL" in
                    get) RUN="$CMD $ARG get" ;;
                    ''|*[!0-9]*|????*) ;;
                    *)
                        if [ "$VAL" -le 100 ]; then RUN="$CMD $ARG $VAL"; fi
                        ;;
                esac
                ;;
        esac
        ;;
    touch|lock|unlock)
        case "$ARG" in
            get|0|1) RUN="$CMD $ARG" ;;
        esac
        ;;
    notify|alarm|ring|system|safety|vehicle)
        case "$ARG" in
            get) RUN="$CMD get" ;;
            ''|*[!0-9]*) ;;
            *)
                if [ "$ARG" -ge 0 ] && [ "$ARG" -le 100 ]; then RUN="$CMD $ARG"; fi
                ;;
        esac
        ;;
    media)
        case "$ARG" in
            get|up|down|mute) RUN="media $ARG" ;;
            step)
                S2=${3:-}
                case "$S2" in
                    ''|*[!0-9-]*|?*-*) ;;
                    *) RUN="media step $S2" ;;
                esac
                ;;
            ''|*[!0-9]*) ;;
            *)
                if [ "$ARG" -ge 0 ] && [ "$ARG" -le 100 ]; then RUN="media $ARG"; fi
                ;;
        esac
        ;;
esac
[ -n "$RUN" ] || { echo "APPLY_FAIL $TAG usage: chime get|0|1|2 | notify get|0..100 | media get|up|down|mute|0..100 | list | alarm|ring|system|safety|vehicle get|0..100 | touch|lock|unlock get|0|1 | usage N get|0..100 | group ID get|0..100"; exit 2; }

# Срок: зависший AudioService не должен держать ADB-сессию (вывод без AUDIO_OK -> APPLY_FAIL).
OUT=$(runcon u:r:shell:s0 timeout -s KILL 15 sh -c "CLASSPATH='$DEX' app_process /system/bin EvoAudio $RUN" 2>&1)
case "$OUT" in
    *AUDIO_OK*) echo "$OUT"; exit 0 ;;
    *) echo "APPLY_FAIL $TAG $OUT"; exit 1 ;;
esac
