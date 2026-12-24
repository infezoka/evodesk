# QNX power-off logger: upload / start / collect / stop via QnxCmd (one telnet session per call).
#   .\scripts\qnx-power-log.ps1 -Action arm       # upload qnx-power-log.sh to /var/log/evo-power and start it
#   .\scripts\qnx-power-log.ps1 -Action status    # alive? BootTime, files
#   .\scripts\qnx-power-log.ps1 -Action collect   # save all logs to dist\qnx-power-<ts>.txt
#   .\scripts\qnx-power-log.ps1 -Action stop
# Writes on QNX only under /var/log/evo-power. rootfs is not touched (no mount -uw).
# Each call = 1-2 QnxCmd sessions; inetd bans >40 sessions/min, so never loop this.
# Details and reading rules: docs/COLD-REBOOT-DIAGNOSIS.md, section "QNX logger".
param(
    [ValidateSet('arm', 'status', 'collect', 'stop')][string]$Action = 'status',
    [string]$Device = '192.0.2.10:5555',
    [string]$Adb = "$env:LOCALAPPDATA\Android\Sdk\platform-tools\adb.exe",
    [string]$Out = ''
)
$ErrorActionPreference = 'Stop'
if (-not (Test-Path $Adb)) { Write-Error "adb not found: $Adb"; exit 1 }
$Root = Split-Path $PSScriptRoot -Parent
$D = '/var/log/evo-power'

function Q([string]$script, [int]$timeout = 60000) {
    ($script + "`necho __END__`n") |
        & $Adb -s $Device shell "CLASSPATH=/data/local/tmp/evodeck/agents/evo.dex app_process /system/bin QnxCmd '' '' $timeout" 2>&1
}

& $Adb connect $Device | Out-Null

switch ($Action) {
    'arm' {
        $src = Join-Path $PSScriptRoot 'qnx-power-log.sh'
        $text = [IO.File]::ReadAllText($src) -replace "`r`n", "`n"
        $bytes = [Text.UTF8Encoding]::new($false).GetBytes($text)
        $sha = ([Security.Cryptography.SHA256]::Create().ComputeHash($bytes) | ForEach-Object { $_.ToString('x2') }) -join ''
        $b64 = [Convert]::ToBase64String($bytes)
        $lines = @("mkdir -p $D", "rm -f $D/qpl.b64")
        for ($i = 0; $i -lt $b64.Length; $i += 800) {
            $chunk = $b64.Substring($i, [Math]::Min(800, $b64.Length - $i))
            # `print` is a ksh builtin (QNX /bin/sh), no dependency on /usr/bin/printf.
            $lines += "print -rn -- '$chunk' >> $D/qpl.b64"
        }
        $lines += "openssl base64 -d -A -in $D/qpl.b64 -out $D/qpl.sh"
        $lines += "rm -f $D/qpl.b64"
        $lines += "openssl dgst -sha256 $D/qpl.sh"
        Write-Host "upload qpl.sh ($($bytes.Length) B, sha256 $sha)"
        $r = Q ($lines -join "`n")
        $r | Write-Host
        if (-not (($r -join "`n") -match $sha)) { Write-Error 'sha256 mismatch on QNX, not starting'; exit 3 }
        $start = @"
if [ -x /bin/on ]; then on -d /bin/sh $D/qpl.sh run
else sh $D/qpl.sh run </dev/null >/dev/null 2>&1 &
fi
sleep 3
sh $D/qpl.sh status
"@
        Q $start | Write-Host
        Write-Host 'Check survival of the telnet session end: run -Action status once more in ~10 s.'
    }
    'status' { Q "sh $D/qpl.sh status" | Write-Host }
    'stop' { Q "sh $D/qpl.sh stop" | Write-Host }
    'collect' {
        if (-not $Out) { $Out = Join-Path $Root ('dist\qnx-power-' + (Get-Date -Format 'yyyyMMdd-HHmmss') + '.txt') }
        New-Item -ItemType Directory -Force (Split-Path $Out) | Out-Null
        Q "pidin info; ls -l /var/log/bmetrics*; sh $D/qpl.sh status; sh $D/qpl.sh dump" 120000 |
            Out-File $Out -Encoding utf8
        Write-Host "saved $Out ($((Get-Item $Out).Length) B)"
    }
}
