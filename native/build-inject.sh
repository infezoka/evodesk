#!/usr/bin/env bash
# Сборка ptrace-инжектора и .so-хуков EvoDeck (arm32/arm64) в assets/evodeck.
set -euo pipefail

NATIVE_DIR=$(CDPATH= cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)
. "$NATIVE_DIR/lib.sh"

ndk_bin=$(evo_ndk_bin)
cc32=$(evo_tool "$ndk_bin/armv7a-linux-androideabi29-clang")
cc64=$(evo_tool "$ndk_bin/aarch64-linux-android29-clang")

src="$NATIVE_DIR/inject"
out="$NATIVE_DIR/build/inject"
mkdir -p "$out"

names=(evo-inject32 evo-inject64 evo-dialhook32.so evo-coverhook64.so)
for n in "${names[@]}"; do rm -f "$out/$n"; done

"$cc32" -O2 -s -o "$out/evo-inject32" "$src/EvoInject.c" -ldl
"$cc64" -O2 -s -o "$out/evo-inject64" "$src/EvoInject.c" -ldl
"$cc32" -shared -fPIC -O2 -s -o "$out/evo-dialhook32.so" "$src/EvoDialHook.c" -llog
"$cc64" -shared -fPIC -O2 -s -o "$out/evo-coverhook64.so" "$src/EvoCoverHook.c"

for n in "${names[@]}"; do
    [[ -f "$out/$n" ]] || evo_die "нет $n в $out"
done
for n in "${names[@]}"; do
    evo_install_asset "$out/$n" "$n"
done

echo "OK: $EVO_ASSETS_DIR/evo-inject32, evo-inject64, evo-dialhook32.so, evo-coverhook64.so"
