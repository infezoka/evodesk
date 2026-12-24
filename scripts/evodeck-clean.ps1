# evodeck-clean.ps1 -- убрать с ГУ всё, что EvoDeck оставляет ВНЕ sandbox.
#
# Запускать ПОСЛЕ `pm uninstall com.evolute.evodeck` (или перед ним -- тогда приложение,
# если его открыть, разложит всё заново). Полный порядок -- docs/INSTALL-UNINSTALL.md.
#
# Использование:
#   .\scripts\evodeck-clean.ps1 -DryRun              # только показать, что будет сделано
#   .\scripts\evodeck-clean.ps1                      # остановить и удалить
#   .\scripts\evodeck-clean.ps1 -KeepInstaller       # не трогать /data/local/tmp/evo-install.dex, evo.dex
#   .\scripts\evodeck-clean.ps1 -PkgState            # + маркеры .pkg_state агентов (см. документ)
#   .\scripts\evodeck-clean.ps1 -ResetSettings       # + вернуть settings, которые меняли тумблеры
#   .\scripts\evodeck-clean.ps1 -Reboot              # + перезагрузить ГУ в конце
#
# Что делает (root-ADB, sh-скрипт заливается во временный /data/local/tmp/evo-clean.sh):
#   1. Останавливает root-процессы EvoDeck: evo-camrest (штатный `stop`, возвращает EVS и
#      регистратор), затем pkill всего, что запущено из /data/local/tmp/evodeck, и app_process EvoDeck
#      (EvoCar, EvoAdapter), evo-inject.
#   2. Если evs_driver / ais_v4l2_proxy остановлены -- поднимает их (ctl.start).
#   3. Удаляет /data/local/tmp/evodeck, /data/local/tmp/evodeck-keys, /dev/evodeck, /dev/evodeck-hold,
#      /data/local/tmp/evo-*, /data/local/tmp/vxr8n, /data/local/tmp/evodeck-debug.apk.
#   4. Печатает, что осталось до перезагрузки: процессы с загруженным хуком evo-*hook в памяти,
#      состояние job 808, SELinux, settings, persist.adb.tcp.port.
#
# Чего НЕ делает: не трогает данные других приложений (/data/data/*), каталоги
# /data/local/tmp/fogbrake (FogBrake -- отдельное приложение), не меняет persist.adb.tcp.port (иначе пропадёт доступ с ПК),
# не трогает QNX и job 808 (он вернётся сам после перезагрузки).
param(
    [string]$Device = "192.0.2.10",
    [string]$Adb = "$env:LOCALAPPDATA\Android\Sdk\platform-tools\adb.exe",
    [switch]$DryRun,
    [switch]$KeepInstaller,
    [switch]$PkgState,
    [switch]$ResetSettings,
    [switch]$Reboot
)

$ErrorActionPreference = "Stop"
if (-not (Test-Path $Adb)) {
    $cmd = Get-Command adb.exe -ErrorAction SilentlyContinue
    if ($cmd) { $Adb = $cmd.Source } else { throw "adb.exe не найден: $Adb" }
}
$serial = "${Device}:5555"

function b([bool]$v) { if ($v) { "1" } else { "0" } }

# sh-часть: только LF, без BOM. Плейсхолдеры @@X@@ подставляются ниже.
$sh = @'
DRY=@@DRY@@; KEEPINST=@@KEEP@@; PKGSTATE=@@PKG@@; RESET=@@RESET@@
B=/data/local/tmp/evodeck
T=/data/local/tmp
P=/dev/evodeck
MARK=bt-64d863dafd22390b

act() { if [ "$DRY" = 1 ]; then echo "  [dry] $*"; else echo "  + $*"; eval "$@"; fi; }

echo "== root"
if [ "$(id -u)" != 0 ]; then echo "FAIL: нужен root-ADB (id -u = $(id -u))"; exit 3; fi
echo "  ok"

echo "== пакет com.evolute.evodeck"
if pm path com.evolute.evodeck >/dev/null 2>&1; then
    echo "  ВНИМАНИЕ: пакет ещё установлен -- при следующем открытии/загрузке он всё разложит заново"
else
    echo "  удалён"
fi

echo "== остановка root-процессов"
if [ -f "$B/apply/evo-camrest.sh" ]; then
    act "sh $B/apply/evo-camrest.sh stop >/dev/null 2>&1"
else
    _w=$(cat "$P/evo-camrest.pid" 2>/dev/null)
    [ -n "$_w" ] && [ -d "/proc/$_w" ] && act "kill -TERM -- -$_w 2>/dev/null; kill -TERM $_w 2>/dev/null"
fi
# Только процессы EvoDeck: скрипты/evo-inject из $B и app_process с CLASSPATH из $B.
# По имени класса (EvoCar) не бьём: FogBrake запускает тот же EvoCar из /data/local/tmp/fogbrake.
kill_ours() {
    for _p in /proc/[0-9]*; do
        _id=${_p##*/}
        [ "$_id" = "$$" ] && continue
        _c=$(tr '\0' ' ' < "$_p/cmdline" 2>/dev/null)
        case "$_c" in
            *data/local/tmp/evodeck/*) ;;
            *app_process*)
                tr '\0' '\n' < "$_p/environ" 2>/dev/null | grep -q '^CLASSPATH=.*/data/local/tmp/evodeck' || continue ;;
            *) continue ;;
        esac
        act "kill -$1 $_id 2>/dev/null   # $_c"
    done
}
kill_ours TERM
[ "$DRY" = 1 ] || { sleep 1; kill_ours KILL; }

echo "== EVS (evo-camrest мог оставить остановленным)"
for _s in ais_v4l2_proxy evs_driver; do
    _st=$(getprop init.svc.$_s)
    echo "  $_s=${_st:-нет}"
    [ "$_st" = stopped ] && act "setprop ctl.start $_s"
done

echo "== удаление файлов"
for _d in "$B" "$T/evodeck-keys" "$P" "$P-hold"; do
    [ -e "$_d" ] && act "rm -rf '$_d'"
done
for _f in "$T"/evo-* "$T/vxr8n" "$T/evodeck-debug.apk"; do
    [ -e "$_f" ] || continue
    case "$_f" in
        "$T/evo-clean.sh") continue ;;
        "$T/evo-install.dex"|"$T/evo.dex") [ "$KEEPINST" = 1 ] && { echo "  оставлен $_f (-KeepInstaller)"; continue; } ;;
    esac
    act "rm -rf '$_f'"
done
if [ -f "$T/.pkg_state" ] && grep -qs "$MARK" "$T/.pkg_state"; then
    act "rm -f '$T/.pkg_state'"
fi

echo "== маркеры .pkg_state в каталогах приложений-хостов агентов"
for _f in /data/data/*/files/.pkg_state; do
    [ -f "$_f" ] || continue
    grep -qs "$MARK" "$_f" || continue
    if [ "$PKGSTATE" = 1 ]; then act "rm -f '$_f'"; else echo "  есть $_f (удалить: -PkgState)"; fi
done

echo "== settings, которые меняли тумблеры EvoDeck"
for _k in captive_portal_https_url captive_portal_http_url captive_portal_use_https \
          policy_control wifi_scan_throttle_enabled \
          window_animation_scale transition_animation_scale animator_duration_scale \
          package_verifier_enable verifier_verify_adb_installs install_non_market_apps; do
    echo "  global $_k=$(settings get global $_k 2>/dev/null)"
done
if [ "$RESET" = 1 ]; then
    case "$(settings get global captive_portal_http_url)" in *ok.ru*)
        act "settings delete global captive_portal_https_url; settings delete global captive_portal_http_url; settings delete global captive_portal_use_https" ;;
    esac
    case "$(settings get global policy_control)" in immersive.full=*)
        act "settings delete global policy_control" ;;
    esac
    [ "$(settings get global wifi_scan_throttle_enabled)" = 0 ] && act "settings delete global wifi_scan_throttle_enabled"
    for _k in window_animation_scale transition_animation_scale animator_duration_scale; do
        case "$(settings get global $_k)" in 0|0.0) act "settings put global $_k 1.0" ;; esac
    done
    [ "$(settings get global package_verifier_enable)" = 0 ] && act "settings put global package_verifier_enable 1"
    [ "$(settings get global verifier_verify_adb_installs)" = 0 ] && act "settings put global verifier_verify_adb_installs 1"
fi

echo "== что остаётся до перезагрузки"
_n=0
for _p in /proc/[0-9]*; do
    grep -qsE 'evo-(dial|cover)hook' "$_p/maps" || continue
    echo "  хук в памяти: pid ${_p##*/} $(tr '\0' ' ' < "$_p/cmdline" 2>/dev/null)"
    _n=$((_n+1))
done
[ "$_n" = 0 ] && echo "  хуков в памяти нет"
echo "  SELinux: $(getenforce 2>/dev/null)  (Permissive = setenforce 0 от EvoDeck, до ребута)"
echo "  job 808: $(cmd jobscheduler get-job-state android 808 2>&1 | tr '\n' ' ')"
echo "  last-fstrim: $(stat -c %y /data/system/last-fstrim 2>/dev/null)"
echo "  persist.adb.tcp.port=$(getprop persist.adb.tcp.port)  (не трогаем; см. документ)"
echo "__CLEAN_DONE__"
'@

$sh = $sh.Replace("@@DRY@@", (b $DryRun)).Replace("@@KEEP@@", (b $KeepInstaller))
$sh = $sh.Replace("@@PKG@@", (b $PkgState)).Replace("@@RESET@@", (b $ResetSettings))
$sh = $sh -replace "`r`n", "`n"

$tmp = Join-Path ([IO.Path]::GetTempPath()) "evo-clean-$PID.sh"
[IO.File]::WriteAllText($tmp, $sh, (New-Object Text.UTF8Encoding($false)))
$remote = "/data/local/tmp/evo-clean.sh"

try {
    & $Adb connect $serial | Out-Null
    & $Adb -s $serial push $tmp $remote | Out-Null
    if ($LASTEXITCODE -ne 0) { throw "adb push не удался ($serial)" }
    $out = & $Adb -s $serial shell "sh $remote; rm -f $remote" 2>&1
    $out | ForEach-Object { Write-Host $_ }
    if (-not (($out -join "`n") -match "__CLEAN_DONE__")) { throw "очистка не завершилась (нет __CLEAN_DONE__)" }
} finally {
    Remove-Item -Force $tmp -ErrorAction SilentlyContinue
}

if ($DryRun) {
    Write-Host "DryRun: ничего не менялось."
} elseif ($Reboot) {
    Write-Host "Перезагрузка ГУ (вернёт job 808, SELinux, выгрузит хуки из памяти, iptables, модули)..."
    & $Adb -s $serial reboot
} else {
    Write-Host "Готово. Для полного возврата в штатное состояние перезагрузите ГУ (adb reboot или ACC off/on)."
}
