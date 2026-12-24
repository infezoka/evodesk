# Сборка хука фраз Настроек: native/inject/EvoCarVoiceHook.c -> assets/evodeck/evo-carvoicehook64.so
# Нужен Android NDK (r27c+): -NdkBin или ANDROID_NDK_BIN, как в build-inject.ps1.
param(
    [string]$NdkBin = $env:ANDROID_NDK_BIN
)
$ErrorActionPreference = "Stop"
if (-not $NdkBin) { throw "Укажите -NdkBin или ANDROID_NDK_BIN (bin NDK llvm)" }
$cc64 = Join-Path $NdkBin "aarch64-linux-android29-clang.cmd"
if (-not (Test-Path $cc64)) { throw "Не найден $cc64" }
$out = Join-Path $PSScriptRoot "build\carvoice"
New-Item -ItemType Directory -Force -Path $out | Out-Null
$so = Join-Path $out "evo-carvoicehook64.so"
Remove-Item $so -Force -ErrorAction SilentlyContinue
$ErrorActionPreference = "Continue"
& $cc64 -shared -fPIC -O2 -s -o $so (Join-Path $PSScriptRoot "inject\EvoCarVoiceHook.c") -ldl 2>&1 | Out-Host
if ($LASTEXITCODE -ne 0 -or -not (Test-Path $so)) { throw "evo-carvoicehook64.so failed ($LASTEXITCODE)" }
$ErrorActionPreference = "Stop"
$target = Join-Path $PSScriptRoot "..\client\app\src\main\assets\evodeck\evo-carvoicehook64.so"
Copy-Item $so "$target.tmp" -Force
Move-Item "$target.tmp" $target -Force
$h = (Get-FileHash $target -Algorithm SHA256).Hash.ToLower()
Write-Host "OK: evo-carvoicehook64.so $((Get-Item $target).Length) $h - обновите docs\ASSETS.lock.json и docs\ASSETS.md"
