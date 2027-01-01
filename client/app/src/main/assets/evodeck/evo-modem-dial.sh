#!/system/bin/sh
# evo-modem-dial.sh — pppd connect helper for EvoDeck (stdin/stdout = modem port).
set -u

subscriber_apn="${EVODECK_APN:-internet}"
dial_string="${EVODECK_DIALED:-*99#}"

send_line() {
    printf '%s\r' "$1"
}

# Читает строки ответа до финального кода или исчерпания окна; результат в REPLY.
REPLY=
gather_reply() {
    budget=${1:-8}
    REPLY=
    spent=0
    while [ "$spent" -lt "$budget" ]; do
        if IFS= read -r -t 1 one_line 2>/dev/null; then
            REPLY="$REPLY
$one_line"
            case "$one_line" in
                *OK*|*CONNECT*|*ERROR*|*BUSY*|*"NO CARRIER"*|*"NO DIALTONE"*) return 0 ;;
            esac
        else
            spent=$((spent + 1))
        fi
    done
    return 1
}

# 0 — нужный токен, 1 — отказ модема, 2 — токена нет.
classify_reply() {
    text=$1
    wanted=$2
    norm=$(printf '%s' "$text" | tr 'a-z' 'A-Z')
    case "$norm" in
        *ERROR*|*BUSY*|*"NO CARRIER"*|*"NO DIALTONE"*) return 1 ;;
    esac
    case "$norm" in
        *"$wanted"*) return 0 ;;
    esac
    return 2
}

# Одна команда с ограниченным повтором; ответ разбирается через classify_reply.
dialog_step() {
    at_line=$1
    expect=$2
    budget=${3:-6}
    max_tries=${4:-6}
    attempts=0
    while [ "$attempts" -lt "$max_tries" ]; do
        attempts=$((attempts + 1))
        send_line "$at_line"
        if gather_reply "$budget"; then
            classify_reply "$REPLY" "$expect"
            verdict=$?
            if [ "$verdict" = "0" ]; then return 0; fi
            if [ "$verdict" = "1" ]; then return 1; fi
        elif [ "$expect" = "CONNECT" ]; then
            # Дозвон не повторяем: после таймаута ожидания CONNECT сессия уже может идти.
            return 1
        fi
    done
    return 1
}

dialog_script() {
    while [ "$#" -ge 2 ]; do
        dialog_step "$1" "$2" || return 1
        shift 2
    done
    return 0
}

if ! dialog_step 'AT' 'OK'; then
    sleep 1
    printf '+++'
    sleep 1
    gather_reply 4 || true
    dialog_step 'ATH' 'OK' || true
    dialog_step 'AT' 'OK' || exit 20
fi

dialog_script \
    'ATZ' 'OK' \
    'ATE0' 'OK' \
    "AT+CGDCONT=1,\"IP\",\"$subscriber_apn\"" 'OK' || exit 21
dialog_step "ATD$dial_string" 'CONNECT' 35 1 || exit 22
exit 0
