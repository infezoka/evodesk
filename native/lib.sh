#!/usr/bin/env bash
# Общие функции для Linux-скриптов сборки (аналоги native/*.ps1).
set -euo pipefail

EVO_NATIVE_DIR=$(CDPATH= cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)
EVO_ROOT_DIR=$(CDPATH= cd -- "$EVO_NATIVE_DIR/.." && pwd)
EVO_ASSETS_DIR="$EVO_ROOT_DIR/client/app/src/main/assets/evodeck"

evo_die() {
    echo "Ошибка: $*" >&2
    exit 1
}

evo_sha256() {
    if command -v sha256sum >/dev/null 2>&1; then
        sha256sum "$1" | awk '{print $1}'
    elif command -v shasum >/dev/null 2>&1; then
        shasum -a 256 "$1" | awk '{print $1}'
    else
        evo_die "нужен sha256sum или shasum"
    fi
}

evo_resolve_sdk() {
    local sdk="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}"
    if [[ -z "$sdk" ]]; then
        local lp="$EVO_ROOT_DIR/client/local.properties"
        if [[ -f "$lp" ]]; then
            sdk=$(sed -n 's/^sdk.dir=//p' "$lp" | head -n1 | tr -d '\r' | sed 's/\\:/:/g')
        fi
    fi
    [[ -n "$sdk" ]] || evo_die "ANDROID_HOME не задан и sdk.dir не найден в client/local.properties"
    printf '%s\n' "$sdk"
}

evo_build_tools() {
    local sdk="$1"
    local dir name latest=""
    for dir in "$sdk"/build-tools/*; do
        [[ -d "$dir" ]] || continue
        name=$(basename "$dir")
        [[ "$name" =~ ^[0-9]+(\.[0-9]+)+$ ]] || continue
        if [[ -z "$latest" ]] || [[ "$(printf '%s\n%s\n' "$name" "$latest" | sort -V | tail -n1)" == "$name" ]]; then
            latest="$name"
        fi
    done
    [[ -n "$latest" ]] || evo_die "Не найдены build-tools в $sdk"
    printf '%s\n' "$sdk/build-tools/$latest"
}

evo_tool() {
    local path="$1"
    [[ -x "$path" ]] || evo_die "Нет исполняемого файла $path"
    printf '%s\n' "$path"
}

evo_javac() {
    if [[ -n "${JAVA_HOME:-}" && -x "$JAVA_HOME/bin/javac" ]]; then
        printf '%s\n' "$JAVA_HOME/bin/javac"
    elif command -v javac >/dev/null 2>&1; then
        command -v javac
    else
        evo_die "javac не найден (нужен JDK 17)"
    fi
}

evo_ndk_bin() {
    local bin="${ANDROID_NDK_BIN:-}"
    if [[ -z "$bin" ]]; then
        local sdk ndk root prebuilt latest="" dir
        sdk=$(evo_resolve_sdk)
        case "$(uname -s)" in
            Linux) prebuilt="linux-x86_64" ;;
            Darwin) prebuilt="darwin-x86_64" ;;
            *) evo_die "неизвестная ОС для NDK: $(uname -s)" ;;
        esac
        for root in "${ANDROID_NDK_HOME:-}" "${ANDROID_NDK_ROOT:-}"; do
            [[ -n "$root" && -d "$root" ]] || continue
            latest="$root"
            break
        done
        if [[ -z "$latest" ]]; then
            for ndk in "$sdk"/ndk/*; do
                [[ -d "$ndk" ]] || continue
                dir="$ndk/toolchains/llvm/prebuilt/$prebuilt/bin"
                [[ -d "$dir" ]] || continue
                if [[ -z "$latest" ]] || [[ "$(printf '%s\n%s\n' "$(basename "$ndk")" "$(basename "$latest")" | sort -V | tail -n1)" == "$(basename "$ndk")" ]]; then
                    latest="$ndk"
                fi
            done
        fi
        [[ -n "$latest" ]] || evo_die "Android NDK не найден: задайте ANDROID_NDK_BIN или ANDROID_NDK_HOME"
        bin="$latest/toolchains/llvm/prebuilt/$prebuilt/bin"
    fi
    [[ -d "$bin" ]] || evo_die "Нет каталога NDK bin: $bin"
    printf '%s\n' "$bin"
}

evo_src_hash() {
    local src="$1"
    (
        cd "$src"
        while IFS= read -r name; do
            printf '%s\n' "$name"
            sed '1s/^\xEF\xBB\xBF//; s/\r$//' "$name"
        done < <(LC_ALL=C find . -maxdepth 1 -type f -name '*.java' -printf '%f\n' | LC_ALL=C sort)
    ) | evo_sha256_stdin
}

evo_sha256_stdin() {
    if command -v sha256sum >/dev/null 2>&1; then
        sha256sum | awk '{print $1}'
    elif command -v shasum >/dev/null 2>&1; then
        shasum -a 256 | awk '{print $1}'
    else
        evo_die "нужен sha256sum или shasum"
    fi
}

evo_write_dex_manifest() {
    local src="$1" dex="$2"
    local manifest="$EVO_NATIVE_DIR/evo.dex.src.sha256"
    local src_hash dex_hash
    src_hash=$(evo_src_hash "$src")
    dex_hash=$(evo_sha256 "$dex")
    printf 'src=%s\ndex=%s\n' "$src_hash" "$dex_hash" > "$manifest"
}

evo_install_asset() {
    local src="$1" name="$2"
    local target="$EVO_ASSETS_DIR/$name"
    cp -f "$src" "$target.tmp"
    mv -f "$target.tmp" "$target"
}

evo_android_jar() {
    local sdk="$1"
    local jar="$sdk/platforms/android-34/android.jar"
    [[ -f "$jar" ]] || evo_die "Нет $jar (в SDK нужна android-34)"
    printf '%s\n' "$jar"
}
