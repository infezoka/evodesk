# Сборка нативного хука затемнения полос SystemUI:
#   native/bardim/EvoBarDimTask.java -> dex -> встроенный массив в EvoBarDimDex.h
#   native/inject/EvoBarDimHook.c -> assets/evodeck/evo-bardimhook32.so / 64.so
# Нужны Android SDK (javac/d8) и NDK: -NdkBin или ANDROID_NDK_BIN
# (например, C:\...\android-ndk-r27c\toolchains\llvm\prebuilt\windows-x86_64\bin).
param(
    [string]$NdkBin = $env:ANDROID_NDK_BIN
)
$ErrorActionPreference = "Stop"
if (-not $NdkBin) { throw "Укажите -NdkBin или ANDROID_NDK_BIN (bin NDK llvm)" }
$cc32 = Join-Path $NdkBin "armv7a-linux-androideabi29-clang.cmd"
$cc64 = Join-Path $NdkBin "aarch64-linux-android29-clang.cmd"
if (-not (Test-Path $cc32) -or -not (Test-Path $cc64)) { throw "Не найдены clang NDK в $NdkBin" }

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
if (-not (Test-Path $androidJar)) {
    # Запасной вариант — новейшая android-N по номеру (строкой "android-9" > "android-34").
    $plat = Get-ChildItem (Join-Path $sdk "platforms") -Directory |
        Where-Object { $_.Name -match '^android-\d+$' } |
        Sort-Object { [int]($_.Name -replace '^android-', '') } -Descending | Select-Object -First 1
    if ($plat) { $androidJar = Join-Path $plat.FullName "android.jar" }
}
if (-not (Test-Path $androidJar)) { throw "Нет android.jar в $sdk\platforms (нужна android-34)" }
# Новейшие build-tools по номеру версии (строковая сортировка ставила "9.0.0" выше "34.0.0").
$bt = Get-ChildItem (Join-Path $sdk "build-tools") -Directory |
    Where-Object { $_.Name -match '^\d+(\.\d+)+$' } |
    Sort-Object { [version]$_.Name } -Descending | Select-Object -First 1
if (-not $bt) { throw "Не найдены build-tools в $sdk" }
$d8 = Join-Path $bt.FullName "d8.bat"
if (-not (Test-Path $d8)) { throw "Нет $d8" }

$src = Join-Path $PSScriptRoot "bardim"
$inject = Join-Path $PSScriptRoot "inject"
$out = Join-Path $PSScriptRoot "build\bardim"
$assets = Join-Path $PSScriptRoot "..\client\app\src\main\assets\evodeck"
New-Item -ItemType Directory -Force -Path $out | Out-Null
Get-ChildItem $out -Filter *.class -File -ErrorAction SilentlyContinue | Remove-Item -Force
Remove-Item (Join-Path $out "classes.dex") -Force -ErrorAction SilentlyContinue

Write-Host "javac..."
$ErrorActionPreference = "Continue"
& javac -encoding UTF-8 -source 17 -target 17 -classpath $androidJar -d $out (Get-ChildItem $src -Filter *.java | ForEach-Object { $_.FullName }) 2>&1 | Out-Host
if ($LASTEXITCODE -ne 0) { throw "javac failed ($LASTEXITCODE)" }

Write-Host "d8..."
# В исходнике несколько классов: в dex идут все.
$classes = @(Get-ChildItem $out -Filter "Evo*.class" -File | ForEach-Object { $_.FullName })
& $d8 --min-api 26 --output $out @classes 2>&1 | Out-Host
if ($LASTEXITCODE -ne 0) { throw "d8 failed ($LASTEXITCODE)" }
$dex = Join-Path $out "classes.dex"
if (-not (Test-Path $dex)) { throw "d8 produced no classes.dex" }

Write-Host "header..."
$bytes = [IO.File]::ReadAllBytes($dex)
$sb = New-Object System.Text.StringBuilder
[void]$sb.AppendLine("#ifndef EVO_BARDIM_DEX_H")
[void]$sb.AppendLine("#define EVO_BARDIM_DEX_H")
[void]$sb.AppendLine("static const unsigned char g_dex[] = {")
for ($i = 0; $i -lt $bytes.Length; $i += 16) {
    $end = [Math]::Min($i + 16, $bytes.Length)
    $line = New-Object System.Collections.Generic.List[string]
    for ($j = $i; $j -lt $end; $j++) { $line.Add(("0x{0:x2}" -f $bytes[$j])) }
    [void]$sb.AppendLine("  " + ($line -join ",") + ",")
}
[void]$sb.AppendLine("};")
[void]$sb.AppendLine("static const unsigned int g_dex_len = $($bytes.Length);")
[void]$sb.AppendLine("#endif")
$header = Join-Path $out "EvoBarDimDex.h"
[IO.File]::WriteAllText($header, $sb.ToString(), [Text.Encoding]::ASCII)

Write-Host "compile hook..."
$ErrorActionPreference = "Continue"
# Сначала обе .so в build\bardim, в ассеты — только если собрались обе: иначе в assets остался бы
# смешанный набор (новая 64 + старая 32).
$so64 = Join-Path $out "evo-bardimhook64.so"
$so32 = Join-Path $out "evo-bardimhook32.so"
Remove-Item $so64, $so32 -Force -ErrorAction SilentlyContinue
& $cc64 -shared -fPIC -O2 -s -I $out -o $so64 (Join-Path $inject "EvoBarDimHook.c") 2>&1 | Out-Host
if ($LASTEXITCODE -ne 0) { throw "evo-bardimhook64.so failed ($LASTEXITCODE)" }
& $cc32 -shared -fPIC -O2 -s -I $out -o $so32 (Join-Path $inject "EvoBarDimHook.c") 2>&1 | Out-Host
if ($LASTEXITCODE -ne 0) { throw "evo-bardimhook32.so failed ($LASTEXITCODE)" }
$ErrorActionPreference = "Stop"
foreach ($f in @($so64, $so32)) {
    if (-not (Test-Path $f)) { throw "нет $f" }
}
foreach ($f in @($so64, $so32)) {
    $target = Join-Path $assets (Split-Path $f -Leaf)
    Copy-Item $f "$target.tmp" -Force
    Move-Item "$target.tmp" $target -Force
}
Write-Host "OK: $assets\evo-bardimhook32.so, evo-bardimhook64.so (dex $($bytes.Length) Б)"
