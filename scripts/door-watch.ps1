<#
  Протокол docs/DOOR-SIGNALS.md: живые изменения кандидатов дверей/багажника/замка.
  ТОЛЬКО ЧТЕНИЕ: EvoCar watch вызывает getCarPropertyValue раз в 0.5 с, в машину не пишет,
  сервисы не трогает. Печатает только изменения, с именем свойства и временем.

  .\scripts\door-watch.ps1 -Serial 192.0.2.10:5555 -Seconds 180
  Затем: открыть одну дверь на ~10 с, закрыть, подождать 10 с; следующая дверь; багажник;
  капот; запереть/отпереть с ключа. Время действий записывать (или говорить вслух на видео).
#>
param(
    [string]$Serial = '',
    [int]$Seconds = 180,
    [string]$Adb = "$env:LOCALAPPDATA\Android\Sdk\platform-tools\adb.exe",
    [string]$Out = ''
)

$ErrorActionPreference = 'Stop'
if (-not (Test-Path $Adb)) { throw "adb не найден: $Adb" }

$names = [ordered]@{
    '0x21400443' = 'BCM_DRIVERDOORSTATUS (FL?)'
    '0x21400442' = 'BCM_PASSENGERDOORSTATUS (FR?)'
    '0x21400441' = 'BCM_LEFTREARDOORSTATUS (RL?)'
    '0x21400444' = 'BCM_RIGHTREARDOORSTATUS (RR?)'
    '0x21400445' = 'BCM_TAILGATESTATUS (багажник?)'
    '0x2140044b' = 'BCM_HOODSTATUS (капот?)'
    '0x2140045a' = 'BCM_DRIVERDOORLOCKSTATUS (замок?)'
    '0x21402868' = 'WARN_A2_CARDOORNOTCLOSED_ID'
    '0x214028ba' = 'WARN_A19_CARDOORNOTCLOSED_FRONT_ID'
    '0x214028bb' = 'WARN_A21_CARDOORNOTCLOSED_REAR_ID'
    '0x2140042f' = 'PEPS_KEYNOTINVEHICLEWARNING'
    '0x2140042a' = 'PEPS_POWERMODE'
    '0x214028c2' = 'скорость'
}
$ids = ($names.Keys -join ' ')
$cmd = "CLASSPATH=/data/local/tmp/evodeck/evo.dex app_process /system/bin EvoCar watchhz $Seconds 500 $ids"
$adbArgs = @()
if ($Serial) { $adbArgs += @('-s', $Serial) }
$adbArgs += @('shell', $cmd)

if (-not $Out) {
    $dir = Join-Path $PSScriptRoot '..\recon\doors'
    New-Item -ItemType Directory -Force -Path $dir | Out-Null
    $Out = Join-Path $dir ("door-watch-{0:yyyyMMdd-HHmmss}.log" -f (Get-Date))
}
Write-Host "Запись $Seconds с в $Out. Действия: по одной двери, багажник, капот, замок."

$prev = @{}
& $Adb @adbArgs 2>&1 | ForEach-Object {
    $line = "$_"
    Add-Content -Path $Out -Value $line -Encoding utf8
    if ($line -notmatch '^EVOCAR_T t=(\d+)') { return }
    $t = [DateTimeOffset]::FromUnixTimeMilliseconds([int64]$Matches[1]).LocalDateTime.ToString('HH:mm:ss.fff')
    foreach ($m in [regex]::Matches($line, '(0x[0-9a-f]+)=(\S+)')) {
        $id = $m.Groups[1].Value; $v = $m.Groups[2].Value
        if ($prev.ContainsKey($id) -and $prev[$id] -ne $v) {
            Write-Host ("{0}  {1}  {2,-40} {3} -> {4}" -f $t, $id, $names[$id], $prev[$id], $v)
        }
        $prev[$id] = $v
    }
}
Write-Host "Готово. Сырой лог: $Out"
