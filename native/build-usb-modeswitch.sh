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

fetch() {
    local url="$1" dst="$2"
    if [[ -s "$dst" ]]; then return 0; fi
    echo "download: $url"
    curl -fsSL --max-time 60 -o "$dst" "$url"
}

fetch "$UMS_URL" "usb-modeswitch-${UMS_VER}.tar.bz2"
fetch "$LIBUSB_URL" "libusb-${LIBUSB_VER}.tar.bz2"
fetch "$DATA_URL" "usb-modeswitch-data-${DATA_VER}.tar.bz2"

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
"$cc" -O2 -Wall -Wno-deprecated-declarations \
    -I "$libdir/libusb" \
    "usb-modeswitch-${UMS_VER}/usb_modeswitch.c" \
    "$objdir/libusb.a" -o "$asset_dir/evo-modeswitch" -llog -pthread
chmod 755 "$asset_dir/evo-modeswitch"

cfgdir="$WORK/config-root"
rm -rf "$cfgdir"
mkdir -p "$cfgdir"
cp -a "usb-modeswitch-data-${DATA_VER}/usb_modeswitch.d/." "$cfgdir/"
(cd "$cfgdir" && tar -czf "$asset_dir/evo-modeswitch-config.bin" .)

echo "built: $asset_dir/evo-modeswitch"
echo "packed: $asset_dir/evo-modeswitch-config.bin (usb-modeswitch-data ${DATA_VER})"
