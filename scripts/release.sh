#!/usr/bin/env bash
# release.sh -- сборка, проверка и (опционально) публикация release APK на Linux.
# Аналог scripts/release.ps1.
#
#   ./scripts/release.sh                      # app + fogbrake, без публикации
#   ./scripts/release.sh --app app            # только EvoDeck
#   LOG_ADMIN_KEY="..." ./scripts/release.sh --publish --notes "1.34"
#   ./scripts/release.sh --app app --channel test --publish
#   ./scripts/release.sh --allow-debug        # локальная проверка с debug-подписью
#
# Каналы: test | release | fogbrake | fogbrake-test.
# Требования: JDK 17 в JAVA_HOME, Android SDK (ANDROID_HOME), Android build-tools.
# Подпись: client/keystore.properties или переменные EVODECK_KEYSTORE*.
set -euo pipefail

ROOT=$(CDPATH= cd -- "$(dirname -- "${BASH_SOURCE[0]}")/.." && pwd)
CLIENT="$ROOT/client"
DIST="$ROOT/dist"
. "$ROOT/native/lib.sh"

APP="all"
PUBLISH=0
ALLOW_DEBUG=0
NOTES=""
CHANNEL="release"
CHANNEL_EXPLICIT=0
ADMIN_KEY="${LOG_ADMIN_KEY:-}"
BASE_URL="${LOG_BASE_URL:-https://logs.example.com}"

while [[ $# -gt 0 ]]; do
    case "$1" in
        --app) APP="$2"; shift 2 ;;
        --publish) PUBLISH=1; shift ;;
        --allow-debug) ALLOW_DEBUG=1; shift ;;
        --notes) NOTES="$2"; shift 2 ;;
        --channel) CHANNEL="$2"; CHANNEL_EXPLICIT=1; shift 2 ;;
        --admin-key) ADMIN_KEY="$2"; shift 2 ;;
        --base-url) BASE_URL="$2"; shift 2 ;;
        -h|--help) sed -n '1,20p' "$0"; exit 0 ;;
        *) echo "Неизвестный аргумент: $1" >&2; exit 2 ;;
    esac
done

case "$APP" in app|fogbrake|all) ;; *) echo "Неверный --app: $APP" >&2; exit 2 ;; esac
case "$CHANNEL" in test|release|fogbrake|fogbrake-test) ;; *) echo "Неверный --channel: $CHANNEL" >&2; exit 2 ;; esac

apps=()
[[ "$APP" == "app" || "$APP" == "all" ]] && apps+=(app)
[[ "$APP" == "fogbrake" || "$APP" == "all" ]] && apps+=(fogbrake)
[[ ${#apps[@]} -gt 0 ]] || { echo "Нет приложений для сборки" >&2; exit 2; }

sdk=$(evo_resolve_sdk)
export ANDROID_HOME="$sdk"
build_tools=$(evo_build_tools "$sdk")
apksigner=$(evo_tool "$build_tools/apksigner")
aapt2=$(evo_tool "$build_tools/aapt2")

dex_path="$ROOT/client/app/src/main/assets/evodeck/evo.dex"

if [[ " ${apps[*]} " == *" app "* ]]; then
    manifest="$ROOT/native/evo.dex.src.sha256"
    src_dir="$ROOT/native/src"
    stale=""
    if [[ ! -f "$dex_path" ]]; then
        stale="evo.dex отсутствует"
    elif [[ ! -f "$manifest" ]]; then
        stale="нет native/evo.dex.src.sha256"
    else
        want_src=$(sed -n 's/^src=//p' "$manifest" | head -n1)
        want_dex=$(sed -n 's/^dex=//p' "$manifest" | head -n1)
        got_src=$(evo_src_hash "$src_dir")
        got_dex=$(evo_sha256 "$dex_path")
        if [[ "$want_src" != "$got_src" ]]; then
            stale="native/src изменился после сборки"
        elif [[ "$want_dex" != "$got_dex" ]]; then
            stale="evo.dex не совпадает с записанной сборкой"
        fi
    fi
    if [[ -n "$stale" ]]; then
        echo "evo.dex устарел ($stale) — пересобираю..."
        "$ROOT/native/build-native.sh"
    fi
    [[ -f "$dex_path" ]] || { echo "preflight: нет $dex_path" >&2; exit 1; }
    dex_size=$(wc -c < "$dex_path")
    (( dex_size >= 1024 )) || { echo "preflight: evo.dex слишком мал ($dex_size Б)" >&2; exit 1; }
    magic=$(od -An -tx1 -N4 "$dex_path" | tr -d ' \n')
    [[ "$magic" == "6465780a" ]] || { echo "preflight: evo.dex не начинается с dex\\n" >&2; exit 1; }
fi

test_tasks=()
build_tasks=()
for a in "${apps[@]}"; do
    test_tasks+=(":$a:testReleaseUnitTest")
    build_tasks+=(":$a:assembleRelease")
done

if [[ "$ALLOW_DEBUG" == "1" ]]; then
    export EVODECK_ALLOW_DEBUG_RELEASE=1
fi

echo "Testing: ${test_tasks[*]} --rerun"
(cd "$CLIENT" && ./gradlew "${test_tasks[@]}" --rerun --console=plain)
echo "Building: ${build_tasks[*]}"
(cd "$CLIENT" && ./gradlew "${build_tasks[@]}" --console=plain)

mkdir -p "$DIST"
declare -a result_apks=() result_pkgs=() result_codes=() result_names=() result_debug=()

zip_entry_sha256() {
    local apk="$1" entry="$2"
    if command -v unzip >/dev/null 2>&1; then
        unzip -p "$apk" "$entry" | evo_sha256_stdin
    else
        python3 - "$apk" "$entry" <<'PY'
import hashlib, sys, zipfile
with zipfile.ZipFile(sys.argv[1]) as z:
    print(hashlib.sha256(z.read(sys.argv[2])).hexdigest())
PY
    fi
}

for a in "${apps[@]}"; do
    apk="$CLIENT/$a/build/outputs/apk/release/$a-release.apk"
    if [[ ! -f "$apk" ]]; then
        unsigned="$CLIENT/$a/build/outputs/apk/release/$a-release-unsigned.apk"
        if [[ -f "$unsigned" ]]; then
            echo "Release не подписан: $unsigned" >&2
            echo "Добавьте client/keystore.properties (или EVODECK_KEYSTORE*) либо --allow-debug." >&2
        else
            echo "APK не найден: $apk" >&2
        fi
        exit 1
    fi

    if [[ "$a" == "app" ]]; then
        want=$(evo_sha256 "$dex_path")
        got=$(zip_entry_sha256 "$apk" "assets/evodeck/evo.dex") || { echo "в APK нет assets/evodeck/evo.dex" >&2; exit 1; }
        [[ "$got" == "$want" ]] || { echo "evo.dex в APK не совпадает с исходным ($got, нужен $want)" >&2; exit 1; }
    fi

    badging=$("$aapt2" dump badging "$apk")
    pkg=$(printf '%s\n' "$badging" | sed -n "s/^package: name='\([^']*\)'.*/\1/p" | head -n1)
    code=$(printf '%s\n' "$badging" | sed -n "s/.*versionCode='\([0-9]*\)'.*/\1/p" | head -n1)
    name=$(printf '%s\n' "$badging" | sed -n "s/.*versionName='\([^']*\)'.*/\1/p" | head -n1)
    [[ -n "$pkg" && -n "$code" ]] || { echo "Не удалось прочитать badging: $apk" >&2; exit 1; }

    if ! verify_out=$("$apksigner" verify --print-certs "$apk" 2>&1); then
        echo "apksigner verify failed for $apk" >&2
        printf '%s\n' "$verify_out" >&2
        exit 1
    fi
    cert_line=$(printf '%s\n' "$verify_out" | grep -m1 'SHA-256 digest' || true)
    [[ -n "$cert_line" ]] || { echo "apksigner не вывел SHA-256 digest для $apk" >&2; exit 1; }
    digest=$(printf '%s' "$cert_line" | grep -oE '[0-9a-fA-F]{64}' | head -n1 | tr 'A-F' 'a-f')
    debug_signed=0
    if printf '%s\n' "$verify_out" | grep -q 'CN=Android Debug'; then
        debug_signed=1
    fi
    expected="${EVODECK_CERT_SHA256:-}"
    if [[ -n "$expected" ]]; then
        expected_norm=$(printf '%s' "$expected" | tr -d ': ' | tr 'A-F' 'a-f')
        [[ "$digest" == "$expected_norm" ]] || { echo "Certificate mismatch: APK $digest, expected $expected" >&2; exit 1; }
    fi

    dst="$DIST/${pkg}-${code}.apk"
    cp -f "$apk" "$dst"
    sha=$(evo_sha256 "$dst")
    bytes=$(wc -c < "$dst")
    size=$(awk -v b="$bytes" 'BEGIN { printf "%.2f", b / 1048576 }')

    echo ""
    echo "$pkg $name ($code) -> $dst"
    echo "  size: $size MB, sha256: $sha"
    echo "  $cert_line"
    [[ "$debug_signed" == "0" ]] || echo "  WARNING: debug certificate -- do not publish."

    result_apks+=("$dst")
    result_pkgs+=("$pkg")
    result_codes+=("$code")
    result_names+=("$name")
    result_debug+=("$debug_signed")
done

if [[ "$PUBLISH" != "1" ]]; then
    echo ""
    echo "Not publishing (use --publish)."
    exit 0
fi
[[ -n "$ADMIN_KEY" ]] || { echo "Set LOG_ADMIN_KEY or --admin-key" >&2; exit 1; }

cfg=$(mktemp)
trap 'rm -f "$cfg"' EXIT
chmod 600 "$cfg"
printf 'header = "X-Admin-Key: %s"\n' "$ADMIN_KEY" > "$cfg"

for i in "${!result_apks[@]}"; do
    apk="${result_apks[$i]}"
    pkg="${result_pkgs[$i]}"
    code="${result_codes[$i]}"
    name="${result_names[$i]}"
    if [[ "${result_debug[$i]}" == "1" ]]; then
        echo "Отказ публиковать $apk: debug-подпись. Добавьте client/keystore.properties." >&2
        exit 1
    fi
    if [[ "$pkg" == "com.evolute.fogbrake" ]]; then
        if [[ "$APP" == "fogbrake" && "$CHANNEL_EXPLICIT" == "1" ]]; then
            ch="$CHANNEL"
        else
            ch="fogbrake"
        fi
    else
        ch="$CHANNEL"
    fi
    notes="${NOTES:-release $name}"
    echo "Publishing $pkg $name ($code) -> channel $ch"
    resp=$(curl -sS --fail-with-body -K "$cfg" -X POST "$BASE_URL/v1/app/publish" \
        -F "file=@$apk" \
        --form-string "versionCode=$code" \
        --form-string "versionName=$name" \
        --form-string "notes=$notes" \
        --form-string "channel=$ch")
    echo "  $resp"
done
