# release.ps1 -- build, verify and (optionally) publish release APKs.
# Keep the UTF-8 BOM: PowerShell 5.1 reads a file without it as ANSI, and Cyrillic breaks the quotes.
#
#   .\scripts\release.ps1                      # app + fogbrake, no publish
#   .\scripts\release.ps1 -App app             # only EvoDeck
#   $env:LOG_ADMIN_KEY="..."; .\scripts\release.ps1 -Publish -Notes "1.34"
#   .\scripts\release.ps1 -App app -Channel test -Publish   # EvoDeck -> channel "test"
#
# -Channel (default "release") is the update channel for EvoDeck. FogBrake is
# always published to "fogbrake" unless -App fogbrake is used with an explicit
# -Channel (e.g. -Channel fogbrake-test). Server accepts:
# test | release | fogbrake | fogbrake-test.
#
# Signing: client/keystore.properties (not in git) or EVODECK_KEYSTORE* env vars.
# Without a key the release is unsigned; -AllowDebug signs it with the debug key
# for local install checks (never published).
param(
    [ValidateSet("app", "fogbrake", "all")]
    [string]$App = "all",
    [switch]$Publish,
    [switch]$AllowDebug,
    [string]$Notes = "",
    [ValidateSet("test", "release", "fogbrake", "fogbrake-test")]
    [string]$Channel = "release",
    [string]$AdminKey = $env:LOG_ADMIN_KEY,
    [string]$BaseUrl = $(if ($env:LOG_BASE_URL) { $env:LOG_BASE_URL } else { "https://logs.example.com" })
)

$ErrorActionPreference = "Stop"

$root = Split-Path -Parent $PSScriptRoot
$client = Join-Path $root "client"
$dist = Join-Path $root "dist"
$sdk = if ($env:ANDROID_SDK_ROOT) { $env:ANDROID_SDK_ROOT }
       elseif ($env:ANDROID_HOME) { $env:ANDROID_HOME }
       else { Join-Path $env:LOCALAPPDATA "Android\Sdk" }
$buildTools = Get-ChildItem (Join-Path $sdk "build-tools") -Directory |
    Sort-Object { [int]($_.Name.Split(".")[0]) } -Descending |
    Select-Object -First 1
if (-not $buildTools) { throw "Android build-tools not found under $sdk" }
$apksigner = Join-Path $buildTools.FullName "apksigner.bat"
$aapt2 = Join-Path $buildTools.FullName "aapt2.exe"

$apps = @()
if ($App -in @("app", "all")) { $apps += "app" }
if ($App -in @("fogbrake", "all")) { $apps += "fogbrake" }

# --- build + test -----------------------------------------------------------

# Свежесть нативного dex: правка native/src/*.java без пересборки evo.dex уже
# приводила к установке старого EvoInstallSimple (DeadSystemException на машине).
if ($apps -contains "app") {
    $dexPath = Join-Path $root "client\app\src\main\assets\evodeck\evo.dex"
    $nativeSrc = Join-Path $root "native\src"
    # Сверка по SHA-256 из native/evo.dex.src.sha256: mtime после checkout недостоверен.
    . (Join-Path $root "native\dex-manifest.ps1")
    $stale = Test-EvoDexStale $nativeSrc $dexPath
    if ($stale) {
        Write-Host "evo.dex устарел относительно native/src ($stale) — пересобираю..."
        & (Join-Path $root "native\build-native.ps1")
        if ($LASTEXITCODE -ne 0) { throw "build-native.ps1 failed: $LASTEXITCODE" }
        $stale = Test-EvoDexStale $nativeSrc $dexPath
        if ($stale) { throw "evo.dex после пересборки не сходится с манифестом: $stale" }
    }
}

# --- preflight: ассет evo.dex не пустой и это настоящий dex -------------------
# Пустой/битый evo.dex в APK ломает EvoCar, evod и OTA (1.135: EVOD_LOST).
if ($apps -contains "app") {
    $dexPath = Join-Path $root "client\app\src\main\assets\evodeck\evo.dex"
    if (-not (Test-Path $dexPath)) { throw "preflight: нет $dexPath" }
    $fi = Get-Item $dexPath
    if ($fi.Length -lt 1024) { throw "preflight: evo.dex слишком мал ($($fi.Length) Б)" }
    $head = [System.IO.File]::ReadAllBytes($dexPath)
    if ($head.Length -lt 4 -or $head[0] -ne 0x64 -or $head[1] -ne 0x65 -or $head[2] -ne 0x78 -or $head[3] -ne 0x0A) {
        throw "preflight: evo.dex не начинается с dex\\n"
    }
}

Push-Location $client
try {
    $testTasks = @()
    $buildTasks = @()
    foreach ($a in $apps) {
        # --rerun: Gradle не видит evo.dex, скрипты и этот файл среди входов теста и мог бы взять прошлый результат.
        $testTasks += ":${a}:testReleaseUnitTest", "--rerun"
        $buildTasks += ":${a}:assembleRelease"
    }
    if ($AllowDebug) { $env:EVODECK_ALLOW_DEBUG_RELEASE = "1" }
    try {
        # Сначала тесты, отдельным запуском: сборка не начнётся, пока тесты не зелёные.
        Write-Host "Testing: $($testTasks -join ' ')"
        & .\gradlew.bat @testTasks --console=plain
        if ($LASTEXITCODE -ne 0) { throw "Gradle tests failed: $LASTEXITCODE" }
        Write-Host "Building: $($buildTasks -join ' ')"
        & .\gradlew.bat @buildTasks --console=plain
        if ($LASTEXITCODE -ne 0) { throw "Gradle failed: $LASTEXITCODE" }
    } finally {
        if ($AllowDebug) { Remove-Item Env:\EVODECK_ALLOW_DEBUG_RELEASE -ErrorAction SilentlyContinue }
    }
} finally { Pop-Location }

# --- verify + stage ---------------------------------------------------------

New-Item -ItemType Directory -Force -Path $dist | Out-Null
$results = @()

foreach ($a in $apps) {
    $apk = Join-Path $client "$a\build\outputs\apk\release\$a-release.apk"
    if (-not (Test-Path $apk)) {
        $unsigned = Join-Path $client "$a\build\outputs\apk\release\$a-release-unsigned.apk"
        if (Test-Path $unsigned) {
            throw ("Release is unsigned: {0}`n" +
                "Add client/keystore.properties (or EVODECK_KEYSTORE*), " +
                "or pass -AllowDebug for a local debug-signed build.") -f $unsigned
        }
        throw "APK not found: $apk"
    }

    # То, что попало в APK, а не только исходный файл: с пустым evo.dex не работают EvoCar и обновления.
    if ($a -eq "app") {
        $want = (Get-FileHash $dexPath -Algorithm SHA256).Hash
        Add-Type -AssemblyName System.IO.Compression.FileSystem
        $zip = [System.IO.Compression.ZipFile]::OpenRead((Resolve-Path $apk).Path)
        try {
            $entry = $zip.GetEntry("assets/evodeck/evo.dex")
            if (-not $entry) { throw "в APK нет assets/evodeck/evo.dex" }
            $stream = $entry.Open()
            try { $got = (Get-FileHash -InputStream $stream -Algorithm SHA256).Hash } finally { $stream.Dispose() }
        } finally { $zip.Dispose() }
        if ($got -ne $want) { throw "evo.dex в APK не совпадает с исходным ($got, нужен $want)" }
    }

    $badging = & $aapt2 dump badging $apk
    $pkgLine = $badging | Select-String "^package:" | Select-Object -First 1
    if (-not $pkgLine) { throw "Cannot read badging: $apk" }
    $pkg = [regex]::Match($pkgLine.Line, "name='([^']+)'").Groups[1].Value
    $code = [int][regex]::Match($pkgLine.Line, "versionCode='(\d+)'").Groups[1].Value
    $name = [regex]::Match($pkgLine.Line, "versionName='([^']+)'").Groups[1].Value

    $verifyText = (& $apksigner verify --print-certs $apk 2>&1 | Out-String)
    if ($LASTEXITCODE -ne 0) { throw "apksigner verify failed for $apk`n$verifyText" }
    $cert = ($verifyText -split "`r?`n" | Where-Object { $_ -match "SHA-256 digest" } |
        Select-Object -First 1)
    if (-not $cert) { throw "apksigner printed no SHA-256 digest for $apk" }
    # DN is on a separate line from the digest; search the whole output.
    $debugSigned = $verifyText -match "CN=Android Debug"
    $digest = [regex]::Match($cert, "([0-9a-f]{64})", "IgnoreCase").Groups[1].Value.ToLowerInvariant()
    $expected = $env:EVODECK_CERT_SHA256
    if (-not [string]::IsNullOrWhiteSpace($expected) -and
        $digest -ne $expected.Replace(":", "").ToLowerInvariant()) {
        throw "Certificate mismatch: APK $digest, expected $expected"
    }

    $dst = Join-Path $dist ("{0}-{1}.apk" -f $pkg, $code)
    Copy-Item $apk $dst -Force
    $sha = (Get-FileHash $dst -Algorithm SHA256).Hash.ToLowerInvariant()
    $size = [math]::Round((Get-Item $dst).Length / 1MB, 2)

    Write-Host ""
    Write-Host ("{0} {1} ({2}) -> {3}" -f $pkg, $name, $code, $dst)
    Write-Host ("  size: {0} MB, sha256: {1}" -f $size, $sha)
    Write-Host ("  {0}" -f $cert)
    if ($debugSigned) {
        Write-Host "  WARNING: debug certificate -- do not publish." -ForegroundColor Yellow
    }

    $results += [pscustomobject]@{
        Apk = $dst; Pkg = $pkg; Code = $code; Name = $name
        Sha256 = $sha; DebugSigned = $debugSigned
    }
}

# --- publish ----------------------------------------------------------------

if (-not $Publish) {
    Write-Host ""
    Write-Host "Not publishing (use -Publish)."
    return
}
if ([string]::IsNullOrWhiteSpace($AdminKey)) { throw "Set LOG_ADMIN_KEY or -AdminKey" }

# Ключ не передаём в argv (виден в списке процессов): только через curl-конфиг.
$curlConfig = New-TemporaryFile
try {
    Set-Content -Path $curlConfig -Encoding ASCII -Value ('header = "X-Admin-Key: ' + $AdminKey + '"')
    foreach ($r in $results) {
        if ($r.DebugSigned) {
            throw "Refusing to publish $($r.Apk): debug signature. Add client/keystore.properties."
        }
        $channel = if ($r.Pkg -eq "com.evolute.fogbrake") {
            if ($App -eq "fogbrake" -and $PSBoundParameters.ContainsKey("Channel")) { $Channel } else { "fogbrake" }
        } else { $Channel }
        $notes = if ($Notes) { $Notes } else { "release $($r.Name)" }
        Write-Host "Publishing $($r.Pkg) $($r.Name) ($($r.Code)) -> channel $channel"
        # --form-string: значение не трактуется как @file/<file.
        $resp = & curl.exe -sS --fail-with-body -K $curlConfig -X POST "$BaseUrl/v1/app/publish" `
            -F "file=@$($r.Apk)" `
            --form-string "versionCode=$($r.Code)" `
            --form-string "versionName=$($r.Name)" `
            --form-string "notes=$notes" `
            --form-string "channel=$channel"
        if ($LASTEXITCODE -ne 0) { throw "curl failed: $LASTEXITCODE" }
        Write-Host "  $resp"
    }
} finally {
    Remove-Item $curlConfig -Force -ErrorAction SilentlyContinue
}
