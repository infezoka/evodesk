#!/usr/bin/env bash
# Сборка хука фраз Настроек: native/inject/EvoCarVoiceHook.c -> evo-carvoicehook64.so.
set -euo pipefail

NATIVE_DIR=$(CDPATH= cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)
. "$NATIVE_DIR/lib.sh"

ndk_bin=$(evo_ndk_bin)
cc64=$(evo_tool "$ndk_bin/aarch64-linux-android29-clang")

out="$NATIVE_DIR/build/carvoice"
mkdir -p "$out"
so="$out/evo-carvoicehook64.so"
rm -f "$so"
"$cc64" -shared -fPIC -O2 -s -o "$so" "$NATIVE_DIR/inject/EvoCarVoiceHook.c" -ldl
[[ -f "$so" ]] || evo_die "evo-carvoicehook64.so не собран"
evo_install_asset "$so" "evo-carvoicehook64.so"

target="$EVO_ASSETS_DIR/evo-carvoicehook64.so"
echo "OK: evo-carvoicehook64.so $(stat -c '%s' "$target" 2>/dev/null || stat -f '%z' "$target") $(evo_sha256 "$target") - обновите docs/ASSETS.lock.json и docs/ASSETS.md"
