# fogbrake-setup.ps1 -- установка FogBrake и выдача ему root-ADB.
#
#   .\scripts\fogbrake-setup.ps1
#   .\scripts\fogbrake-setup.ps1 -Device 192.0.2.10 -SkipBuild
#
# Скрипт:
#   1. собирает client/fogbrake и ставит его через evod;
#   2. копирует авторизованный ADB-ключ EvoDeck в приватную папку FogBrake;
#   3. если EvoDeck нет — генерирует новый ключ и добавляет его в adb_keys;
#   4. перезапускает FogBrake.
#
# Установка APK -- через evod: класс EvoInstallSimple из dex на устройстве
# (/data/local/tmp/evo-install.dex) ставит APK через PackageInstaller от root,
# без `pm install` и нативно. Если в старом dex на машине EvoInstallSimple нет, скрипт пробует
# класс EvoInstall с тем же CLI <apk> <pkg>.
#
# Старый обход системного установщика удалён в 1.54. Флаг -UseEvod оставлен
# для совместимости старых команд и ничего не меняет.
param(
    [string]$Device = "192.0.2.10",
    [switch]$SkipBuild,
    # dex с классом EvoInstallSimple на устройстве.
    [string]$EvoDex = "/data/local/tmp/evo-install.dex",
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
$client = Join-Path $root "client"
$apk = Join-Path $client "fogbrake\build\outputs\apk\debug\fogbrake-debug.apk"
$remote = "/data/local/tmp/fogbrake-debug.apk"
$serial = "${Device}:5555"

if (-not $SkipBuild) {
    Push-Location $client
    try { & .\gradlew.bat :fogbrake:assembleDebug --no-daemon }
    finally { Pop-Location }
    if ($LASTEXITCODE -ne 0) { throw "Сборка FogBrake не удалась" }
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
if ($LASTEXITCODE -ne 0) { throw "не удалось залить APK FogBrake на устройство (adb push exit $LASTEXITCODE)" }
& $adb -s $serial shell "chmod 644 $remote"
if ($LASTEXITCODE -ne 0) { throw "не удалось выставить chmod на APK FogBrake (exit $LASTEXITCODE)" }

Write-Host "Установка FogBrake через evod: EvoInstallSimple $remote com.evolute.fogbrake"
$out = & $adb -s $serial shell "CLASSPATH=$EvoDex app_process /system/bin EvoInstallSimple $remote com.evolute.fogbrake" 2>&1
$out | ForEach-Object { "$_" }

$text = $out -join "`n"
$fallback = $false
if (($text -match "EVOINSTALL_FAIL" -and $text -match "EvoInstallSimple") -or
    ($text -match "ClassNotFoundException|NoClassDefFoundError|ClassNotFound")) {
    # В уже залитом на машину старом evo-install.dex класс называется
    # EvoInstall, а CLI тот же: <apk> <pkg> (см. docs/INSTALL-UNINSTALL.md).
    Write-Host "EvoInstallSimple в dex нет, пробую старый класс EvoInstall <apk> <pkg>..."
    $out = & $adb -s $serial shell "CLASSPATH=$EvoDex app_process /system/bin EvoInstall $remote com.evolute.fogbrake" 2>&1
    $out | ForEach-Object { "$_" }
    $text = $out -join "`n"
    $fallback = $true
}
$ok = ($text -match "EVOINSTALL_OK") -or ($fallback -and $text -match "Success")
if (-not $ok) {
    throw "evod не подтвердил установку FogBrake (ожидался EVOINSTALL_OK): $($out -join ' | ')"
}

$uid = (& $adb -s $serial shell "stat -c %u /data/data/com.evolute.fogbrake 2>/dev/null").Trim()
if (-not $uid) {
    $line = (& $adb -s $serial shell "dumpsys package com.evolute.fogbrake | grep -o 'userId=[0-9]*' | head -1").Trim()
    if ($line -match "userId=(\d+)") { $uid = $Matches[1] }
}
if (-not $uid) { throw "Не удалось определить UID FogBrake" }

$hasEvo = (& $adb -s $serial shell "test -f /data/data/com.evolute.evodeck/files/adb-keys/adbkey && echo YES || echo NO").Contains("YES")

if ($hasEvo) {
    Write-Host "Копирую авторизованный ADB-ключ EvoDeck в FogBrake..."
    & $adb -s $serial shell "mkdir -p /data/data/com.evolute.fogbrake/files/adb-keys"
    & $adb -s $serial shell "cp /data/data/com.evolute.evodeck/files/adb-keys/adbkey /data/data/com.evolute.fogbrake/files/adb-keys/adbkey"
    & $adb -s $serial shell "cp /data/data/com.evolute.evodeck/files/adb-keys/adbkey.pub /data/data/com.evolute.fogbrake/files/adb-keys/adbkey.pub"
    & $adb -s $serial shell "chown -R ${uid}:${uid} /data/data/com.evolute.fogbrake/files/adb-keys"
    & $adb -s $serial shell "chmod 700 /data/data/com.evolute.fogbrake/files/adb-keys; chmod 600 /data/data/com.evolute.fogbrake/files/adb-keys/adbkey; chmod 644 /data/data/com.evolute.fogbrake/files/adb-keys/adbkey.pub"
    & $adb -s $serial shell "restorecon -R /data/data/com.evolute.fogbrake/files 2>/dev/null"
} else {
    Write-Host "EvoDeck не найден. Генерирую новый ADB-ключ для FogBrake..."
    $tmp = Join-Path $env:TEMP "fogbrake_adbkey"
    Remove-Item $tmp, "$tmp.pub" -ErrorAction SilentlyContinue
    & $adb keygen $tmp | Out-Null
    & $adb -s $serial shell "mkdir -p /data/local/tmp/fogbrake /data/data/com.evolute.fogbrake/files/adb-keys"
    & $adb -s $serial push $tmp /data/local/tmp/fogbrake/adbkey | Out-Null
    & $adb -s $serial push "$tmp.pub" /data/local/tmp/fogbrake/adbkey.pub | Out-Null
    & $adb -s $serial shell "cp /data/local/tmp/fogbrake/adbkey /data/data/com.evolute.fogbrake/files/adb-keys/adbkey"
    & $adb -s $serial shell "cp /data/local/tmp/fogbrake/adbkey.pub /data/data/com.evolute.fogbrake/files/adb-keys/adbkey.pub"
    & $adb -s $serial shell "chown -R ${uid}:${uid} /data/data/com.evolute.fogbrake/files/adb-keys"
    & $adb -s $serial shell "chmod 700 /data/data/com.evolute.fogbrake/files/adb-keys; chmod 600 /data/data/com.evolute.fogbrake/files/adb-keys/adbkey; chmod 644 /data/data/com.evolute.fogbrake/files/adb-keys/adbkey.pub"
    & $adb -s $serial shell "restorecon -R /data/data/com.evolute.fogbrake/files 2>/dev/null"
    & $adb -s $serial shell 'grep -qF -f /data/local/tmp/fogbrake/adbkey.pub /data/misc/adb/adb_keys; if [ $? -ne 0 ]; then cat /data/local/tmp/fogbrake/adbkey.pub >> /data/misc/adb/adb_keys; fi'
    & $adb -s $serial shell "setprop ctl.restart adbd" | Out-Null
    Start-Sleep -Seconds 3
    & $adb connect $serial | Out-Null
}

& $adb -s $serial shell "am force-stop com.evolute.fogbrake; am start -n com.evolute.fogbrake/.MainActivity" | Out-Null
Write-Host "OK: FogBrake установлен через evod (EvoInstallSimple) и получил ADB-ключ. Откройте приложение и примите риски."
