# Safe EvoDeck sync with origin. Never force-pushes.
# Stops when a rebase is in progress so a conflict is resolved by a human/agent.
[CmdletBinding()]
param(
    [string]$Message,
    [string]$Remote = "origin",
    [string]$Branch = "main"
)

$ErrorActionPreference = "Stop"

function Quote-Arg([string]$Value) {
    if ($Value -match '[\s"]') {
        return '"' + ($Value -replace '"', '\"') + '"'
    }
    return $Value
}

function Invoke-Git {
    param([Parameter(ValueFromRemainingArguments = $true)][string[]]$GitArgs)
    # Start git without a shell and capture both streams. This avoids Windows
    # PowerShell turning git's progress output on stderr into NativeCommandError
    # records and a wrong exit code for the script.
    $psi = New-Object System.Diagnostics.ProcessStartInfo
    $psi.FileName = "git"
    $psi.Arguments = ($GitArgs | ForEach-Object { Quote-Arg $_ }) -join ' '
    $psi.WorkingDirectory = (Get-Location).Path
    $psi.UseShellExecute = $false
    $psi.RedirectStandardOutput = $true
    $psi.RedirectStandardError = $true
    $psi.StandardOutputEncoding = [System.Text.Encoding]::UTF8
    $psi.StandardErrorEncoding = [System.Text.Encoding]::UTF8
    $proc = [System.Diagnostics.Process]::Start($psi)
    # Сначала запускаем асинхронное чтение stderr: иначе >4 КБ предупреждений git
    # (LF/CRLF) заполняют pipe и процесс виснет навсегда.
    $errTask = $proc.StandardError.ReadToEndAsync()
    $out = $proc.StandardOutput.ReadToEnd()
    $proc.WaitForExit()
    $err = $errTask.GetAwaiter().GetResult()
    if ($out) { Write-Host $out.TrimEnd() }
    if ($err) { Write-Host $err.TrimEnd() }
    return $proc.ExitCode
}

$root = (& git -C $PSScriptRoot rev-parse --show-toplevel 2>$null)
if ($LASTEXITCODE -ne 0 -or -not $root) { throw "Cannot find the git repository root" }
Set-Location $root

$gitDir = (& git rev-parse --git-dir 2>$null)
if ($LASTEXITCODE -ne 0) { throw "Cannot find .git" }
if ((Test-Path (Join-Path $gitDir "rebase-merge")) -or (Test-Path (Join-Path $gitDir "rebase-apply"))) {
    throw "Rebase in progress. Resolve the conflict, run 'git rebase --continue', then rerun this script."
}

Write-Host "-> git fetch $Remote"
if ((Invoke-Git fetch $Remote) -ne 0) { throw "git fetch failed" }

Write-Host "-> git pull --rebase --autostash $Remote $Branch"
if ((Invoke-Git pull --rebase --autostash $Remote $Branch) -ne 0) {
    throw "git pull --rebase failed. Resolve the conflict, run 'git rebase --continue', then rerun this script."
}

if ($Message) {
    if ((Invoke-Git add -A) -ne 0) { throw "git add failed" }
    & git diff --cached --quiet
    if ($LASTEXITCODE -eq 0) {
        Write-Host "No changes to commit."
    } else {
        Write-Host "-> git commit -m `"$Message`""
        if ((Invoke-Git commit -m $Message) -ne 0) { throw "git commit failed" }
    }
}

Write-Host "-> git push $Remote HEAD:$Branch"
if ((Invoke-Git push $Remote "HEAD:$Branch") -ne 0) {
    throw "git push rejected. Run 'git pull --rebase --autostash $Remote $Branch', resolve the conflict, then rerun this script."
}

Write-Host ""
& git status --short --branch
& git log --oneline -1
Write-Host "Done: local branch and $Remote/$Branch are in sync."
exit 0
