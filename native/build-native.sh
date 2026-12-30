#!/usr/bin/env bash
# Сборка нативных хелперов EvoDeck (EvoCar, EvoAdapter и др.) в evo.dex.
set -euo pipefail

NATIVE_DIR=$(CDPATH= cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)
. "$NATIVE_DIR/lib.sh"

sdk=$(evo_resolve_sdk)
android_jar=$(evo_android_jar "$sdk")
build_tools=$(evo_build_tools "$sdk")
d8=$(evo_tool "$build_tools/d8")
javac=$(evo_javac)

src="$NATIVE_DIR/src"
out="$NATIVE_DIR/build"
assets="$EVO_ASSETS_DIR"

mkdir -p "$out"
find "$out" -maxdepth 1 -type f -name '*.class' -delete
rm -f "$out/classes.dex"

echo "javac..."
"$javac" -encoding UTF-8 -source 17 -target 17 -classpath "$android_jar" -d "$out" "$src"/*.java

echo "d8 -> evo.dex..."
"$d8" --min-api 26 --output "$out" "$out"/*.class

dex="$out/classes.dex"
[[ -f "$dex" ]] || evo_die "d8 produced no classes.dex"
evo_install_asset "$dex" "evo.dex"
evo_write_dex_manifest "$src" "$assets/evo.dex"
echo "OK: $assets/evo.dex"
