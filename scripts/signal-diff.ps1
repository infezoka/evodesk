param(
    [ValidateSet('guided', 'capture', 'diff')]
    [string]$Action = 'guided',
    [string]$Name = 'snapshot',
    [string]$Before = '',
    [string]$After = '',
    [string]$Serial = '',
    [string]$Adb = "$env:LOCALAPPDATA\Android\Sdk\platform-tools\adb.exe"
)

$ErrorActionPreference = 'Stop'
$dir = Join-Path $PSScriptRoot '..\recon\mode'
New-Item -ItemType Directory -Force -Path $dir | Out-Null

if (-not (Test-Path $Adb)) {
    throw "adb не найден: $Adb. Укажите -Adb <путь>."
}

function Invoke-CarDump([string]$file) {
    $shell = 'CLASSPATH=/data/local/tmp/evodeck/evo.dex app_process /system/bin EvoCar dump'
    if ($Serial) {
        & $Adb -s $Serial shell $shell 2>&1 | Out-File -FilePath $file -Encoding utf8
    } else {
        & $Adb shell $shell 2>&1 | Out-File -FilePath $file -Encoding utf8
    }
    if (-not (Test-Path $file)) { throw "Не удалось создать $file" }
    $count = (Select-String -Path $file -Pattern '^EVOCAR_VALUE ' -ErrorAction SilentlyContinue).Count
    if ($count -eq 0) { throw "В $file нет EVOCAR_VALUE. Проверьте root и evo.dex." }
    Write-Host "Снимок: $file ($count значений)"
}

function Read-Snapshot([string]$file) {
    $map = @{}
    foreach ($line in Get-Content -Path $file -Encoding utf8) {
        if ($line -match 'EVOCAR_VALUE id=(0x[0-9a-fA-F]+) area=(\d+) value=(.*)$') {
            $map["$($Matches[1])/$($Matches[2])"] = $Matches[3]
        }
    }
    return $map
}

function Compare-Snapshots([string]$fileA, [string]$fileB) {
    $a = Read-Snapshot $fileA
    $b = Read-Snapshot $fileB
    $keys = @($a.Keys) + @($b.Keys) | Sort-Object -Unique
    $changes = foreach ($k in $keys) {
        $old = if ($a.ContainsKey($k)) { $a[$k] } else { '<нет>' }
        $new = if ($b.ContainsKey($k)) { $b[$k] } else { '<нет>' }
        if ($old -ne $new) {
            $parts = $k.Split('/')
            [pscustomobject]@{
                Id = $parts[0]
                Area = $parts[1]
                Before = $old
                After = $new
            }
        }
    }
    $changes = @($changes)
    $csv = Join-Path $dir ("diff-{0}-{1}.csv" -f [IO.Path]::GetFileNameWithoutExtension($fileA), [IO.Path]::GetFileNameWithoutExtension($fileB))
    $changes | Export-Csv -Path $csv -NoTypeInformation -Encoding utf8
    Write-Host ("Изменений: {0}. CSV: {1}" -f $changes.Count, $csv)
    $changes | Format-Table -AutoSize
    return $changes
}

switch ($Action) {
    'capture' {
        Invoke-CarDump (Join-Path $dir "$Name.txt")
    }
    'diff' {
        if (-not $Before -or -not $After) { throw 'Укажите -Before и -After (имена снимков).' }
        Compare-Snapshots (Join-Path $dir "$Before.txt") (Join-Path $dir "$After.txt") | Out-Null
    }
    'guided' {
        $stamp = Get-Date -Format 'HHmmss'
        $a = Join-Path $dir "before-$stamp.txt"
        $b = Join-Path $dir "after-$stamp.txt"
        Invoke-CarDump $a
        Write-Host ''
        Write-Host 'Переключите то, что проверяем: режим Eco/Comfort/Sport/Snow/4x4,'
        Write-Host 'запуск ДВС, передачу или зарядку. Дождитесь стабилизации 3-5 секунд.'
        Read-Host 'Затем нажмите Enter'
        Invoke-CarDump $b
        Compare-Snapshots $a $b | Out-Null
    }
}
