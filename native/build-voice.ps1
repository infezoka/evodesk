# Сборка помощников голосовых подсказок: native/voice/EvoVoiceMute.java -> assets/evodeck/evo-voice.dex,
# EvoAvmMute.java -> evo-avm-voice.dex
# (docs/MUTE-VOICE.md). Нужны javac и Android SDK: ANDROID_HOME или sdk.dir в client\local.properties.
$ErrorActionPreference = "Stop"
$sdk = $env:ANDROID_HOME
if (-not $sdk) {
    $lp = Join-Path $PSScriptRoot "..\client\local.properties"
    if (Test-Path $lp) {
        $line = (Get-Content $lp | Where-Object { $_ -match "^sdk.dir=" })
        if ($line) { $sdk = ($line -replace "^sdk.dir=","" -replace "\\:", ":" -replace "\\\\", "\").Trim() }
    }
}
if (-not $sdk) { throw "ANDROID_HOME не задан и sdk.dir не найден в client\local.properties" }
$androidJar = Join-Path $sdk "platforms\android-34\android.jar"
if (-not (Test-Path $androidJar)) { throw "Нет $androidJar (в SDK нужна android-34)" }
$bt = Get-ChildItem (Join-Path $sdk "build-tools") -Directory | Where-Object { $_.Name -match '^\d+(\.\d+)+$' } |
    Sort-Object { [version]$_.Name } -Descending | Select-Object -First 1
if (-not $bt) { throw "Не найдены build-tools в $sdk" }

foreach ($h in @(@("EvoVoiceMute", "evo-voice.dex"), @("EvoAvmMute", "evo-avm-voice.dex"))) {
$name, $dex = $h
$out = Join-Path $PSScriptRoot "build\voice\$name"
New-Item -ItemType Directory -Force -Path $out | Out-Null
Get-ChildItem $out -File | Remove-Item -Force
$ErrorActionPreference = "Continue"
& javac -encoding UTF-8 -source 8 -target 8 -classpath $androidJar -d $out (Join-Path $PSScriptRoot "voice\$name.java") 2>&1 | Out-Host
if ($LASTEXITCODE -ne 0) { throw "javac failed ($LASTEXITCODE)" }
& (Join-Path $bt.FullName "d8.bat") --min-api 26 --output $out (Get-ChildItem $out\*.class | ForEach-Object FullName) 2>&1 | Out-Host
if ($LASTEXITCODE -ne 0) { throw "d8 failed ($LASTEXITCODE)" }
$ErrorActionPreference = "Stop"
$target = Join-Path $PSScriptRoot "..\client\app\src\main\assets\evodeck\$dex"
Copy-Item (Join-Path $out "classes.dex") "$target.tmp" -Force
Move-Item "$target.tmp" $target -Force
$sum = (Get-FileHash $target -Algorithm SHA256).Hash.ToLowerInvariant()
Write-Host "OK: $dex $((Get-Item $target).Length) $sum - обновите docs\ASSETS.lock.json и docs\ASSETS.md"
}
