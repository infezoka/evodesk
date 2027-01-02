#!/usr/bin/env bash
# Сборка собственных модулей ядра EvoDeck (usbserial, usb_wwan, option, ppp_async)
# из публичного дерева CodeLinaro msm-5.4 для головы F515 / SA8155
# (5.4.86-qgki-g310fb9b27fcd-dirty).
#
# Вспомогательные данные (native/kmod/):
#   device.config.gz  — /proc/config.gz головы (снимок конфига ядра);
#   oem.symvers       — Module.symvers с CRC символов штатных vendor-модулей
#                       (обязательно содержит module_layout; как получено —
#                       см. native/kmod/extract-symvers.py).
#
# Что делает:
#   1. Клонирует/использует дерево ядра по зафиксированному тегу CLO msm-5.4.
#   2. Кладёт .config из device.config.gz и .scmversion с хвостом uname -r.
#   3. Выполняет olddefconfig + modules_prepare тулчейном clang 11.0.2 + LLD
#      (тот же clang + ThinLTO + CFI, иначе модуль не загрузится/упадёт на CFI).
#   4. Собирает внешние модули (M=...) clang-ом с правильным vermagic.
#   5. Выкладывает evo-usbserial.ko, evo-usb_wwan.ko, evo-option.ko,
#      evo-ppp_async.ko в OUT_DIR (по умолчанию ассеты APK).
#
# Параметры (окружение):
#   REPO_ROOT        корень репозитория EvoDeck (по умолчанию .. от каталога скрипта)
#   OUT_DIR          куда складывать .ko (по умолчанию $REPO_ROOT/client/app/src/main/assets/evodeck)
#   WORK_DIR         рабочий каталог (по умолчанию ${TMPDIR:-/tmp}/evodeck-kmod-build)
#   KDIR             каталог дерева ядра (по умолчанию $WORK_DIR/kernel)
#   KERNEL_URL       URL дерева ядра
#   KERNEL_TAG       тег дерева ядра
#   KERNEL_COMMIT    ожидаемый коммит тега (проверяется)
#   CONFIG_GZ        gzip-конфиг ядра (по умолчанию $SCRIPT_DIR/kmod/device.config.gz)
#   SYMVERS          oem.symvers (по умолчанию $SCRIPT_DIR/kmod/oem.symvers)
#   TOOLCHAIN_BIN    каталог bin тулчейна clang-11 (если уже есть)
#   CLANG_URL        URL архива clang-r383902b (если TOOLCHAIN_BIN не задан и нет загруженного)
#   JOBS             число параллельных заданий make (по умолчанию nproc)
#   LOCALVERSION_TAIL хвост release (по умолчанию -g310fb9b27fcd-dirty)
set -euo pipefail

SCRIPT_DIR=$(CDPATH= cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)
REPO_ROOT=${REPO_ROOT:-$(CDPATH= cd -- "$SCRIPT_DIR/.." && pwd)}
OUT_DIR=${OUT_DIR:-$REPO_ROOT/client/app/src/main/assets/evodeck}
WORK_DIR=${WORK_DIR:-${TMPDIR:-/tmp}/evodeck-kmod-build}
KDIR=${KDIR:-$WORK_DIR/kernel}
KERNEL_URL=${KERNEL_URL:-https://git.codelinaro.org/clo/la/kernel/msm-5.4.git}
KERNEL_TAG=${KERNEL_TAG:-LA.AU.1.3.2.r2-03600-sa8155_gvmq.0}
KERNEL_COMMIT=${KERNEL_COMMIT:-8d398faabff811cc7e9a4b6fa93f2defe265dcb8}
LOCALVERSION_TAIL=${LOCALVERSION_TAIL:--g310fb9b27fcd-dirty}
CONFIG_GZ=${CONFIG_GZ:-$SCRIPT_DIR/kmod/device.config.gz}
SYMVERS=${SYMVERS:-$SCRIPT_DIR/kmod/oem.symvers}
CLANG_URL=${CLANG_URL:-https://android.googlesource.com/platform/prebuilts/clang/host/linux-x86/+archive/refs/heads/android11-release/clang-r383902b.tar.gz}
JOBS=${JOBS:-$(nproc)}

EXPECTED_RELEASE="5.4.86-qgki-g310fb9b27fcd-dirty"
EXPECTED_VERMAGIC="$EXPECTED_RELEASE SMP preempt mod_unload modversions aarch64"

log() { printf '[build-kmods] %s\n' "$*"; }
die() { printf '[build-kmods] ОШИБКА: %s\n' "$*" >&2; exit 1; }

[ -f "$CONFIG_GZ" ] || die "нет конфига ядра: $CONFIG_GZ"
[ -f "$SYMVERS" ] || die "нет Module.symvers (oem.symvers): $SYMVERS"

# --- тулчейн: clang 11.0.2 r383902b (Android prebuilt, как у ядра) ---
if [ -z "${TOOLCHAIN_BIN:-}" ]; then
	if [ -x "$WORK_DIR/clang/bin/clang" ]; then
		TOOLCHAIN_BIN="$WORK_DIR/clang/bin"
	else
		log "скачивание clang-r383902b: $CLANG_URL"
		mkdir -p "$WORK_DIR/clang" "$WORK_DIR/dl"
		tar_gz="$WORK_DIR/dl/clang-r383902b.tar.gz"
		if [ ! -s "$tar_gz" ]; then
			part="$tar_gz.part"
			rm -f "$part"
			curl -fsSL --retry 3 -o "$part" "$CLANG_URL" || { rm -f "$part"; die "не удалось скачать clang"; }
			[ -s "$part" ] || { rm -f "$part"; die "пустой архив clang"; }
			mv -f "$part" "$tar_gz"
		fi
		rm -rf "$WORK_DIR/clang" && mkdir -p "$WORK_DIR/clang"
		tar -xzf "$tar_gz" -C "$WORK_DIR/clang" || { rm -f "$tar_gz"; die "не удалось распаковать clang"; }
		TOOLCHAIN_BIN="$WORK_DIR/clang/bin"
	fi
fi
[ -x "$TOOLCHAIN_BIN/clang" ] || die "нет $TOOLCHAIN_BIN/clang"
[ -x "$TOOLCHAIN_BIN/llvm-strip" ] || die "нет $TOOLCHAIN_BIN/llvm-strip"
export PATH="$TOOLCHAIN_BIN:$PATH"
log "тулчейн: $("$TOOLCHAIN_BIN/clang" --version | head -n1)"

# --- дерево ядра ---
if [ ! -d "$KDIR/.git" ]; then
	log "клонирование $KERNEL_URL ($KERNEL_TAG) -> $KDIR"
	mkdir -p "$(dirname "$KDIR")"
	git clone --depth 1 --branch "$KERNEL_TAG" "$KERNEL_URL" "$KDIR"
fi
got_tag=$(git -C "$KDIR" describe --tags --exact-match 2>/dev/null || true)
[ "$got_tag" = "$KERNEL_TAG" ] || die "KDIR=$KDIR не на теге $KERNEL_TAG (сейчас: ${got_tag:-нет тега})"
got_commit=$(git -C "$KDIR" rev-parse HEAD 2>/dev/null || true)
[ "$got_commit" = "$KERNEL_COMMIT" ] || die "KDIR=$KDIR на коммите ${got_commit:-нет}, ожидался $KERNEL_COMMIT"
log "ядро: $KERNEL_TAG ($got_commit)"

# --- конфиг + локальная версия ---
gzip -dc "$CONFIG_GZ" > "$KDIR/.config"
printf '%s' "$LOCALVERSION_TAIL" > "$KDIR/.scmversion"

MAKE_VARS=(
	ARCH=arm64
	CROSS_COMPILE=aarch64-linux-gnu-
	LLVM_IAS=1
	CC=clang
	LD=ld.lld
	AR=llvm-ar
	NM=llvm-nm
	OBJCOPY=llvm-objcopy
	OBJDUMP=llvm-objdump
	READELF=llvm-readelf
	STRIP=llvm-strip
	HOSTCC=gcc
	HOSTCXX=g++
)

log "olddefconfig"
make -C "$KDIR" "${MAKE_VARS[@]}" olddefconfig
release=$(make -s -C "$KDIR" "${MAKE_VARS[@]}" kernelrelease)
[ "$release" = "$EXPECTED_RELEASE" ] || die "kernelrelease=$release, ожидалось $EXPECTED_RELEASE"

log "modules_prepare"
make -C "$KDIR" "${MAKE_VARS[@]}" -j"$JOBS" modules_prepare

# --- внешние модули ---
BLD="$WORK_DIR/kmods-build"
rm -rf "$BLD"
mkdir -p "$BLD"
for f in \
	drivers/usb/serial/usb-serial.c \
	drivers/usb/serial/generic.c \
	drivers/usb/serial/bus.c \
	drivers/usb/serial/option.c \
	drivers/usb/serial/usb_wwan.c \
	drivers/usb/serial/usb-wwan.h \
	drivers/net/ppp/ppp_async.c
do
	cp "$KDIR/$f" "$BLD/"
done

cat > "$BLD/Makefile" <<'EOF'
obj-m += usbserial.o
usbserial-y := usb-serial.o generic.o bus.o

obj-m += usb_wwan.o
obj-m += option.o
obj-m += ppp_async.o
EOF

# Module.symvers нужен для CRC: module_layout кодирует раскладку struct module
# (включая поле CFI_CLANG); остальные отсутствующие в дампе символы ядро
# разрешает при загрузке и лишь один раз предупреждает "no symbol version for".
cp "$SYMVERS" "$KDIR/Module.symvers"

log "сборка внешних модулей (M=$BLD)"
# Пути сборки не должны попадать в .rodata модулей (__FILE__ и т.п.).
PREFIX_MAP="-fmacro-prefix-map=$BLD=/build/kmods -fdebug-prefix-map=$BLD=/build/kmods"
PREFIX_MAP="$PREFIX_MAP -fmacro-prefix-map=$KDIR=/build/kernel -fdebug-prefix-map=$KDIR=/build/kernel"
make -C "$KDIR" "${MAKE_VARS[@]}" -j"$JOBS" KBUILD_MODPOST_WARN=1 KCFLAGS="$PREFIX_MAP" M="$BLD" modules

# --- проверка и установка ---
strip_debug() { "$TOOLCHAIN_BIN/llvm-strip" --strip-debug "$1"; }
install_ko() {
	local src=$1 dst_name=$2 dst
	dst="$OUT_DIR/$dst_name"
	strip_debug "$src"
	grep -aq "vermagic=$EXPECTED_VERMAGIC" "$src" || die "$src: неверный vermagic"
	if grep -aqE '/home/[A-Za-z0-9._-]+/' "$src"; then die "$src: найден посторонний путь сборки"; fi
	install -D -m 644 "$src" "$dst"
	log "готово: $dst"
}
mkdir -p "$OUT_DIR"
install_ko "$BLD/usbserial.ko"  evo-usbserial.ko
install_ko "$BLD/usb_wwan.ko"   evo-usb_wwan.ko
install_ko "$BLD/option.ko"     evo-option.ko
install_ko "$BLD/ppp_async.ko"  evo-ppp_async.ko

log "порядок insmod на устройстве: usbserial -> usb_wwan -> option -> ppp_async"
log "готово. Выходные файлы в $OUT_DIR"
