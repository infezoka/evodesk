# deploy.ps1 -- сборка и установка EvoDeck на головное устройство F515.
# Использование:
#   .\scripts\deploy.ps1                 # IP по умолчанию 192.0.2.10
#   .\scripts\deploy.ps1 -Device 192.0.2.10 -SkipBuild
#
# Установка -- через evod: класс EvoInstallSimple из dex на устройстве
# (/data/local/tmp/evo-install.dex) ставит APK через PackageInstaller от root.
# Вендорский запрет `adb install`/`pm install` ("adb install be disabled") его
# не касается, root-шелл AdbShell в system_server не нужен. Если в старом dex на машине EvoInstallSimple нет,
# скрипт пробует класс EvoInstall с тем же CLI <apk> <pkg>.
#
# Старый способ установки через обход системного установщика удалён в 1.54.
# Флаг -UseEvod оставлен для совместимости старых команд и ничего не меняет.
param(
    [string]$Device = "192.0.2.10",
    [switch]$SkipBuild,
    # dex с классом EvoInstallSimple на устройстве.
    [string]$EvoDex = "/data/local/tmp/evo-install.dex",
    # Пакет для EvoInstallSimple (по умолчанию сам EvoDeck).
    [string]$Package = "com.evolute.evodeck",
    # Устарел: evod теперь путь по умолчанию. Оставлен для совместимости.
    [switch]$UseEvod
)

$ErrorActionPreference = "Continue"
$adb = Join-Path $env:LOCALAPPDATA "Android\Sdk\platform-tools\adb.exe"
if (-not (Test-Path $adb)) {
    $cmd = Get-Command adb.exe -ErrorAction SilentlyContinue
    if (-not $cmd) { $cmd = Get-Command adb -ErrorAction SilentlyContinue }
    if ($cmd) { $adb = $cmd.Source }
}
if (-not (Test-Path $adb)) { throw "adb не найден: проверьте Android SDK platform-tools или PATH" }
$root = Split-Path -Parent $PSScriptRoot
$apk = Join-Path $root "client\app\build\outputs\apk\debug\app-debug.apk"
$remote = "/data/local/tmp/evodeck-debug.apk"
$serial = "${Device}:5555"

if (-not $SkipBuild) {
    Push-Location (Join-Path $root "client")
    try { & .\gradlew.bat assembleDebug --no-daemon }
    finally { Pop-Location }
    if ($LASTEXITCODE -ne 0) { throw "Сборка не удалась" }
}

& $adb connect $serial | Out-Null
$ping = (& $adb -s $serial shell "echo EVOD_PING" 2>&1) -join " "
if ($ping -notmatch "EVOD_PING") { throw "Устройство $serial не отвечает по ADB: $ping" }

# evod проверяем до заливки APK: без dex ставить нечем.
$hasDex = ((& $adb -s $serial shell "test -f $EvoDex && echo YES || echo NO") -join "") -match "YES"
if (-not $hasDex) {
    $hint = @(
        "evod не найден на устройстве: $EvoDex"
        "Соберите и залейте dex с ПК (из корня репозитория):"
        "  .\native\build-native.ps1"
        "  `"$adb`" -s $serial push client\app\src\main\assets\evodeck\evo.dex $EvoDex"
        "  `"$adb`" -s $serial shell chmod 644 $EvoDex"
        "Нужен класс EvoInstallSimple (см. docs/INSTALL-UNINSTALL.md)."
    ) -join "`n"
    throw $hint
}

& $adb -s $serial push $apk $remote | Out-Null
if ($LASTEXITCODE -ne 0) { throw "не удалось залить APK на устройство (adb push exit $LASTEXITCODE)" }
& $adb -s $serial shell "chmod 644 $remote"
if ($LASTEXITCODE -ne 0) { throw "не удалось выставить chmod на APK (exit $LASTEXITCODE)" }

Write-Host "Установка через evod: EvoInstallSimple $remote $Package"
$out = & $adb -s $serial shell "CLASSPATH=$EvoDex app_process /system/bin EvoInstallSimple $remote $Package" 2>&1
$out | ForEach-Object { "$_" }

$text = $out -join "`n"
$fallback = $false
if (($text -match "EVOINSTALL_FAIL" -and $text -match "EvoInstallSimple") -or
    ($text -match "ClassNotFoundException|NoClassDefFoundError|ClassNotFound")) {
    # В уже залитом на машину старом evo-install.dex класс называется
    # EvoInstall, а CLI тот же: <apk> <pkg> (см. docs/INSTALL-UNINSTALL.md).
    Write-Host "EvoInstallSimple в dex нет, пробую старый класс EvoInstall <apk> <pkg>..."
    $out = & $adb -s $serial shell "CLASSPATH=$EvoDex app_process /system/bin EvoInstall $remote $Package" 2>&1
    $out | ForEach-Object { "$_" }
    $text = $out -join "`n"
    $fallback = $true
}
$ok = ($text -match "EVOINSTALL_OK") -or ($fallback -and $text -match "Success")
if (-not $ok) {
    throw "evod не подтвердил установку (ожидался EVOINSTALL_OK): $($out -join ' | ')"
}

$ver = & $adb -s $serial shell dumpsys package $Package | Select-String 'versionCode|versionName'
if (-not $ver) { throw "dumpsys package $Package пуст: пакет не установился" }
$ver | ForEach-Object { $_.Line.Trim() }

& $adb -s $serial shell "am force-stop $Package; am start -n $Package/.DashboardActivity" | Out-Null

Write-Host "OK: установлено и запущено через evod (EvoInstallSimple)."
