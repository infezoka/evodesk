#!/usr/bin/env bash
# Сборка хука затемнения полос SystemUI:
#   native/bardim/EvoBarDimTask.java -> dex -> EvoBarDimDex.h
#   native/inject/EvoBarDimHook.c -> evo-bardimhook32.so / evo-bardimhook64.so
set -euo pipefail

NATIVE_DIR=$(CDPATH= cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)
. "$NATIVE_DIR/lib.sh"

sdk=$(evo_resolve_sdk)
android_jar=$(evo_android_jar "$sdk")
build_tools=$(evo_build_tools "$sdk")
d8=$(evo_tool "$build_tools/d8")
javac=$(evo_javac)

ndk_bin=$(evo_ndk_bin)
cc32=$(evo_tool "$ndk_bin/armv7a-linux-androideabi29-clang")
cc64=$(evo_tool "$ndk_bin/aarch64-linux-android29-clang")

src="$NATIVE_DIR/bardim"
inject="$NATIVE_DIR/inject"
out="$NATIVE_DIR/build/bardim"
mkdir -p "$out"
find "$out" -maxdepth 1 -type f -name '*.class' -delete
rm -f "$out/classes.dex"

echo "javac..."
"$javac" -encoding UTF-8 -source 17 -target 17 -classpath "$android_jar" -d "$out" "$src"/*.java

echo "d8..."
mapfile -t classes < <(find "$out" -maxdepth 1 -type f \( -name 'EvoBarDim*.class' -o -name 'EvoModemBar*.class' \) | sort)
[[ ${#classes[@]} -gt 0 ]] || evo_die "javac не создал EvoBarDim*.class"
"$d8" --min-api 26 --output "$out" "${classes[@]}"
dex="$out/classes.dex"
[[ -f "$dex" ]] || evo_die "d8 produced no classes.dex"

echo "header..."
header="$out/EvoBarDimDex.h"
{
    printf '#ifndef EVO_BARDIM_DEX_H\n'
    printf '#define EVO_BARDIM_DEX_H\n'
    printf 'static const unsigned char g_dex[] = {\n'
    od -An -v -tu1 "$dex" | awk '
        BEGIN { n = 0 }
        {
            for (i = 1; i <= NF; i++) {
                printf "%s0x%02x,", (n % 16 ? "" : "  "), $i
                n++
                if (n % 16 == 0) printf "\n"
            }
        }
        END {
            if (n % 16 != 0) printf "\n"
            printf "};\nstatic const unsigned int g_dex_len = %d;\n", n
        }'
    printf '#endif\n'
} > "$header"

echo "compile hook..."
so64="$out/evo-bardimhook64.so"
so32="$out/evo-bardimhook32.so"
rm -f "$so64" "$so32"
"$cc64" -shared -fPIC -O2 -s -I "$out" -o "$so64" "$inject/EvoBarDimHook.c"
"$cc32" -shared -fPIC -O2 -s -I "$out" -o "$so32" "$inject/EvoBarDimHook.c"
[[ -f "$so64" && -f "$so32" ]] || evo_die "не собраны .so"

evo_install_asset "$so64" "evo-bardimhook64.so"
evo_install_asset "$so32" "evo-bardimhook32.so"

dex_size=$(stat -c '%s' "$dex" 2>/dev/null || stat -f '%z' "$dex")
echo "OK: $EVO_ASSETS_DIR/evo-bardimhook32.so, evo-bardimhook64.so (dex $dex_size Б)"
