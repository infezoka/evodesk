#!/usr/bin/env bash
# Сборка помощников голосовых подсказок: EvoVoiceMute.java -> evo-voice.dex,
# EvoAvmMute.java -> evo-avm-voice.dex.
set -euo pipefail

NATIVE_DIR=$(CDPATH= cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)
. "$NATIVE_DIR/lib.sh"

sdk=$(evo_resolve_sdk)
android_jar=$(evo_android_jar "$sdk")
build_tools=$(evo_build_tools "$sdk")
d8=$(evo_tool "$build_tools/d8")
javac=$(evo_javac)

for pair in "EvoVoiceMute evo-voice.dex" "EvoAvmMute evo-avm-voice.dex"; do
    read -r name dex <<<"$pair"
    out="$NATIVE_DIR/build/voice/$name"
    rm -rf "$out"
    mkdir -p "$out"
    "$javac" -encoding UTF-8 -source 8 -target 8 -classpath "$android_jar" -d "$out" "$NATIVE_DIR/voice/$name.java"
    "$d8" --min-api 26 --output "$out" "$out"/*.class
    [[ -f "$out/classes.dex" ]] || evo_die "d8 failed for $name"
    evo_install_asset "$out/classes.dex" "$dex"
    target="$EVO_ASSETS_DIR/$dex"
    echo "OK: $dex $(stat -c '%s' "$target" 2>/dev/null || stat -f '%z' "$target") $(evo_sha256 "$target") - обновите docs/ASSETS.lock.json и docs/ASSETS.md"
done
