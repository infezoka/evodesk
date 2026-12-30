# publish-fogbrake.ps1 -- публикация FogBrake на сервер обновлений.
#
#   $env:LOG_ADMIN_KEY = "..."   # админ-ключ logsrv
#   .\scripts\publish-fogbrake.ps1 -Apk .\dist\fogbrake-1.1.apk -VersionCode 2 -VersionName 1.1
#
# Обычно канал публикации fogbrake-test. Для боевого: -Channel fogbrake.
param(
    [string]$Apk = ".\dist\fogbrake-1.1.apk",
    [int]$VersionCode = 2,
    [string]$VersionName = "1.1",
    [string]$Channel = "fogbrake-test",
    [string]$Notes = "",
    [string]$BaseUrl = "https://logs.example.com",
    [string]$AdminKey = $env:LOG_ADMIN_KEY
)

$ErrorActionPreference = "Stop"
if (-not (Test-Path $Apk)) { throw "APK не найден: $Apk" }
if ([string]::IsNullOrWhiteSpace($AdminKey)) { throw "Задайте LOG_ADMIN_KEY или -AdminKey" }

Write-Host "Публикую $Apk -> $BaseUrl, канал $Channel, code $VersionCode..."
# Ключ не светим в argv curl: заголовок через временный конфиг (-K).
$curlConfig = New-TemporaryFile
try {
    Set-Content -Path $curlConfig -Encoding ASCII -Value ('header = "X-Admin-Key: ' + $AdminKey + '"')
    $resp = & curl.exe -sS --fail-with-body -K $curlConfig -X POST "$BaseUrl/v1/app/publish" `
        -F "file=@$Apk" `
        --form-string "versionCode=$VersionCode" `
        --form-string "versionName=$VersionName" `
        --form-string "notes=$Notes" `
        --form-string "channel=$Channel"
    if ($LASTEXITCODE -ne 0) { throw "curl завершился с ошибкой $LASTEXITCODE" }
    Write-Host $resp
} finally {
    Remove-Item $curlConfig -Force -ErrorAction SilentlyContinue
}
