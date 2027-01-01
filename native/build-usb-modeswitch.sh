#!/usr/bin/env bash
# build-usb-modeswitch.sh — сборка официального usb_modeswitch (GPL-2.0+) и libusb (LGPL-2.1+)
# под Android arm64-v8a (NDK) с упаковкой официальной базы конфигураций.
#
# Результат:
#   client/app/src/main/assets/evodeck/evo-modeswitch
#   client/app/src/main/assets/evodeck/evo-modeswitch-config.bin
#
# Требуется Android NDK (ANDROID_NDK_HOME/ANDROID_NDK_ROOT или стандартный путь SDK).
set -euo pipefail

ROOT=$(CDPATH= cd -- "$(dirname -- "${BASH_SOURCE[0]}")/.." && pwd)
. "$ROOT/native/lib.sh"

UMS_VER="2.6.2"
LIBUSB_VER="1.0.27"
DATA_VER="20191128"
UMS_URL="https://www.draisberghof.de/usb_modeswitch/usb-modeswitch-${UMS_VER}.tar.bz2"
LIBUSB_URL="https://github.com/libusb/libusb/releases/download/v${LIBUSB_VER}/libusb-${LIBUSB_VER}.tar.bz2"
DATA_URL="https://www.draisberghof.de/usb_modeswitch/usb-modeswitch-data-${DATA_VER}.tar.bz2"

WORK="${EVO_UMS_BUILD_DIR:-/tmp/evo-usb-modeswitch-build}"
mkdir -p "$WORK"
cd "$WORK"

verify_sha() {
    local file="$1" want="$2"
    local line="$want  $file"
    if command -v sha256sum >/dev/null 2>&1; then
        echo "$line" | sha256sum -c --status
    elif command -v shasum >/dev/null 2>&1; then
        echo "$line" | shasum -a 256 -c --status
    else
        echo "no sha256 tool (sha256sum/shasum)" >&2
        return 1
    fi
}

fetch() {
    local url="$1" dst="$2" want="$3"
    if [[ -s "$dst" ]]; then
        if verify_sha "$dst" "$want"; then return 0; fi
        echo "bad cached sha256: $dst; re-download"
        rm -f "$dst"
    fi
    echo "download: $url"
    local part="${dst}.part"
    rm -f "$part"
    curl -fsSL --max-time 120 -o "$part" "$url"
    if ! verify_sha "$part" "$want"; then
        rm -f "$part"
        echo "sha256 mismatch: $url" >&2
        return 1
    fi
    mv -f "$part" "$dst"
}

fetch "$UMS_URL" "usb-modeswitch-${UMS_VER}.tar.bz2" "f7abd337784a9d1bd39cb8a587518aff6f2a43d916145eafd80b1b8b7146db66"
fetch "$LIBUSB_URL" "libusb-${LIBUSB_VER}.tar.bz2" "ffaa41d741a8a3bee244ac8e54a72ea05bf2879663c098c82fc5757853441575"
fetch "$DATA_URL" "usb-modeswitch-data-${DATA_VER}.tar.bz2" "3f039b60791c21c7cb15c7986cac89650f076dc274798fa242231b910785eaf9"

rm -rf "usb-modeswitch-${UMS_VER}" "libusb-${LIBUSB_VER}" "usb-modeswitch-data-${DATA_VER}"
tar xjf "usb-modeswitch-${UMS_VER}.tar.bz2"
tar xjf "libusb-${LIBUSB_VER}.tar.bz2"
tar xjf "usb-modeswitch-data-${DATA_VER}.tar.bz2"

ndk_bin=$(evo_ndk_bin)
cc=$(evo_tool "$ndk_bin/aarch64-linux-android29-clang")
ar=$(evo_tool "$ndk_bin/llvm-ar")

libdir="libusb-${LIBUSB_VER}"
objdir="$WORK/obj-libusb"
rm -rf "$objdir"
mkdir -p "$objdir"
inc="-I$libdir/android -I$libdir -I$libdir/libusb -I$libdir/libusb/os"
srcs=(
    libusb/core.c
    libusb/descriptor.c
    libusb/hotplug.c
    libusb/io.c
    libusb/sync.c
    libusb/strerror.c
    libusb/os/linux_usbfs.c
    libusb/os/events_posix.c
    libusb/os/threads_posix.c
    libusb/os/linux_netlink.c
)
for f in "${srcs[@]}"; do
    o="$objdir/$(basename "$f" .c).o"
    "$cc" -O2 -fvisibility=hidden -pthread $inc -c "$libdir/$f" -o "$o"
done
"$ar" rcs "$objdir/libusb.a" "$objdir"/*.o

asset_dir="$ROOT/client/app/src/main/assets/evodeck"
mkdir -p "$asset_dir"
tmp_bin="$WORK/evo-modeswitch.tmp.$$"
trap 'rm -f "$tmp_bin"' EXIT
"$cc" -O2 -Wall -Wno-deprecated-declarations \
    -I "$libdir/libusb" \
    "usb-modeswitch-${UMS_VER}/usb_modeswitch.c" \
    "$objdir/libusb.a" -o "$tmp_bin" -llog -pthread
chmod 755 "$tmp_bin"
mv -f "$tmp_bin" "$asset_dir/evo-modeswitch"
trap - EXIT

cfgdir="$WORK/config-root"
rm -rf "$cfgdir"
mkdir -p "$cfgdir"
cp -a "usb-modeswitch-data-${DATA_VER}/usb_modeswitch.d/." "$cfgdir/"
tmp_cfg="$WORK/evo-modeswitch-config.bin.$$"
(cd "$cfgdir" && tar -czf "$tmp_cfg" .)
mv -f "$tmp_cfg" "$asset_dir/evo-modeswitch-config.bin"

echo "built: $asset_dir/evo-modeswitch"
echo "packed: $asset_dir/evo-modeswitch-config.bin (usb-modeswitch-data ${DATA_VER})"
