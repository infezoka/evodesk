#!/system/bin/sh
# evo-install.sh on|off — разрешить установку любых приложений штатными
# настройками Android (нативно): снимаем верификатор пакетов и ограничение
# "неизвестные источники". Устаревший путь (вручную/legacy, см. docs/SCRIPTS.md).
# ⚠️ Если на ГУ стоит ВЕНДОРНЫЙ allowlist установщика (а не только AOSP-
#    верификатор) — этого не хватит, тогда нужен evod/PackageInstaller
#    (обход системного установщика через AdbShell удалён 2026-12-18).
# settings/pm из su-домена идут в окне permissive (evo_se_open из evo-common.sh): каждая команда
# со сроком, Enforcing возвращается сразу после и при обрыве сессии (EXIT/HUP/INT/TERM).
DIR=$(cd "$(dirname "$0")" && pwd)
APPLY=/data/local/tmp/evodeck/apply
mkdir -p "$APPLY" 2>/dev/null
case "${1:-}" in
    on|off) ;;
    *) echo "EVOINSTALL_USAGE on|off"; exit 2 ;;
esac
TAG=evo-install
if [ -r "$DIR/evo-common.sh" ]; then
    . "$DIR/evo-common.sh"
    evo_se_open
else
    OLD=$(getenforce 2>/dev/null)
    evo_se_close() { [ "$OLD" = Enforcing ] && setenforce 1 2>/dev/null; OLD=; return 0; }
    trap 'evo_se_close' EXIT
    trap 'exit 1' INT TERM HUP
    setenforce 0 2>/dev/null
fi
# На F515 settings/pm из su могут висеть десятки секунд: не больше 10 с на команду.
st() { timeout -s KILL 10 settings "$@" 2>/dev/null; }
case "$1" in
    on)
        st put global package_verifier_enable 0
        st put global verifier_verify_adb_installs 0
        st put global package_verifier_user_consent -1
        st put global upload_apk_enable 0
        st put global install_non_market_apps 1
        st put secure install_non_market_apps 1
        timeout -s KILL 10 pm set-install-location 0 2>/dev/null
        V=$(st get global package_verifier_enable)
        U=$(st get secure install_non_market_apps)
        evo_se_close
        echo on > "$APPLY/status-install_allow_all"
        echo "EVOINSTALL_ON verifier=$V unknown=$U"
        ;;
    off)
        st put global package_verifier_enable 1
        st put global verifier_verify_adb_installs 1
        st put global upload_apk_enable 1
        st put secure install_non_market_apps 0
        evo_se_close
        echo off > "$APPLY/status-install_allow_all"
        echo "EVOINSTALL_OFF"
        ;;
esac
