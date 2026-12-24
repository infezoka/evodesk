# Сборка ptrace-инжектора и .so-хуков EvoDeck (arm32/arm64) в assets/evodeck.
# Нужен Android NDK (r27c+): передайте -NdkBin или задайте ANDROID_NDK_BIN,
# например C:\...\android-ndk-r27c\toolchains\llvm\prebuilt\windows-x86_64\bin.
param(
    [string]$NdkBin = $env:ANDROID_NDK_BIN
)
$ErrorActionPreference = "Stop"
if (-not $NdkBin) { throw "Укажите -NdkBin или ANDROID_NDK_BIN (bin NDK llvm)" }
$cc32 = Join-Path $NdkBin "armv7a-linux-androideabi29-clang.cmd"
$cc64 = Join-Path $NdkBin "aarch64-linux-android29-clang.cmd"
if (-not (Test-Path $cc32) -or -not (Test-Path $cc64)) { throw "Не найдены clang NDK в $NdkBin" }

$src = Join-Path $PSScriptRoot "inject"
$assets = Join-Path $PSScriptRoot "..\client\app\src\main\assets\evodeck"
# Сначала всё в build\inject; в ассеты — только когда собрались все четыре файла,
# иначе при ошибке в assets остался бы смешанный набор старых и новых бинарников.
$out = Join-Path $PSScriptRoot "build\inject"
New-Item -ItemType Directory -Force -Path $out | Out-Null
$names = @("evo-inject32", "evo-inject64", "evo-dialhook32.so", "evo-coverhook64.so")
foreach ($n in $names) { Remove-Item (Join-Path $out $n) -Force -ErrorAction SilentlyContinue }
$ErrorActionPreference = "Continue"
& $cc32 -O2 -s -o (Join-Path $out "evo-inject32") (Join-Path $src "EvoInject.c") -ldl 2>&1 | Out-Host
if ($LASTEXITCODE -ne 0) { throw "evo-inject32 failed ($LASTEXITCODE)" }
& $cc64 -O2 -s -o (Join-Path $out "evo-inject64") (Join-Path $src "EvoInject.c") -ldl 2>&1 | Out-Host
if ($LASTEXITCODE -ne 0) { throw "evo-inject64 failed ($LASTEXITCODE)" }
& $cc32 -shared -fPIC -O2 -s -o (Join-Path $out "evo-dialhook32.so") (Join-Path $src "EvoDialHook.c") -llog 2>&1 | Out-Host
if ($LASTEXITCODE -ne 0) { throw "evo-dialhook32.so failed ($LASTEXITCODE)" }
& $cc64 -shared -fPIC -O2 -s -o (Join-Path $out "evo-coverhook64.so") (Join-Path $src "EvoCoverHook.c") 2>&1 | Out-Host
if ($LASTEXITCODE -ne 0) { throw "evo-coverhook64.so failed ($LASTEXITCODE)" }
$ErrorActionPreference = "Stop"
foreach ($n in $names) {
    if (-not (Test-Path (Join-Path $out $n))) { throw "нет $n в $out" }
}
foreach ($n in $names) {
    $target = Join-Path $assets $n
    Copy-Item (Join-Path $out $n) "$target.tmp" -Force
    Move-Item "$target.tmp" $target -Force
}
Write-Host "OK: $assets\evo-inject32, evo-inject64, evo-dialhook32.so, evo-coverhook64.so"
