# Сборка нативных хелперов EvoDeck (EvoCar, EvoAdapter) в один evo.dex (нативные хелперы, без внешних инжекторов).
$ErrorActionPreference = "Stop"
$sdk = $env:ANDROID_HOME
if (-not $sdk) {
    $lp = Join-Path $PSScriptRoot "..\client\local.properties"
    if (Test-Path $lp) {
        $line = (Get-Content $lp | Where-Object { $_ -match "^sdk.dir=" })
        if ($line) {
            $sdk = $line -replace "^sdk.dir=",""
            $sdk = $sdk -replace "\\:", ":"
            $sdk = $sdk -replace "\\\\", "\"
            $sdk = $sdk.Trim()
        }
    }
}
if (-not $sdk) { throw "ANDROID_HOME не задан и sdk.dir не найден в client\local.properties" }

$androidJar = Join-Path $sdk "platforms\android-34\android.jar"
if (-not (Test-Path $androidJar)) { throw "Нет $androidJar (в SDK нужна android-34)" }
# Новейшие build-tools по номеру версии ("9.0.0" < "34.0.0"; строковая сортировка ошибалась),
# rc/preview-каталоги (не чистая версия) пропускаем.
$bt = Get-ChildItem (Join-Path $sdk "build-tools") -Directory |
    Where-Object { $_.Name -match '^\d+(\.\d+)+$' } |
    Sort-Object { [version]$_.Name } -Descending | Select-Object -First 1
if (-not $bt) { throw "Не найдены build-tools в $sdk" }
$d8 = Join-Path $bt.FullName "d8.bat"
if (-not (Test-Path $d8)) { throw "Нет $d8" }

$src = Join-Path $PSScriptRoot "src"
$out = Join-Path $PSScriptRoot "build"
$assets = Join-Path $PSScriptRoot "..\client\app\src\main\assets\evodeck"
New-Item -ItemType Directory -Force -Path $out | Out-Null
# Stale .class (deleted/renamed classes) and an old classes.dex must not end up in evo.dex.
Get-ChildItem $out -Filter *.class -File -ErrorAction SilentlyContinue | Remove-Item -Force
Remove-Item (Join-Path $out "classes.dex") -Force -ErrorAction SilentlyContinue

Write-Host "javac..."
$ErrorActionPreference = "Continue"
& javac -encoding UTF-8 -source 17 -target 17 -classpath $androidJar -d $out (Get-ChildItem $src\*.java | ForEach-Object FullName) 2>&1 | Out-Host
if ($LASTEXITCODE -ne 0) { throw "javac failed ($LASTEXITCODE)" }

Write-Host "d8 -> evo.dex..."
$classes = Get-ChildItem $out\*.class | ForEach-Object FullName
& $d8 --min-api 26 --output $out $classes 2>&1 | Out-Host
if ($LASTEXITCODE -ne 0) { throw "d8 failed ($LASTEXITCODE)" }
$ErrorActionPreference = "Stop"
$dex = Join-Path $out "classes.dex"
if (-not (Test-Path $dex)) { throw "d8 produced no classes.dex" }
# Через временный файл рядом и rename: прерванное копирование не оставит в ассетах полфайла.
$target = Join-Path $assets "evo.dex"
$tmp = "$target.tmp"
Copy-Item $dex $tmp -Force
Move-Item $tmp $target -Force
# Из каких исходников собран dex: mtime после checkout недостоверен (release.ps1, EvoDexManifestTest).
. (Join-Path $PSScriptRoot "dex-manifest.ps1")
Write-EvoDexManifest $src $target
Write-Host "OK: $assets\evo.dex"
