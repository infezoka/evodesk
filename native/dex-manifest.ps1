# dex-manifest.ps1 -- ties evo.dex to the native/src/*.java it was built from (dot-source it).
#
# native/evo.dex.src.sha256:
#   src=<sha256>   SHA-256 of all native/src/*.java: for each file, ordinal name order,
#                  "<name>\n" + text without BOM and with LF line endings
#   dex=<sha256>   SHA-256 of client/app/src/main/assets/evodeck/evo.dex
# File times are useless after a checkout; line endings depend on autocrlf, hence the normalization.
# Same algorithm: EvoDexManifestTest.kt. Keep this file ASCII-only (PowerShell 5.1 reads it as ANSI).

$EvoDexManifest = Join-Path $PSScriptRoot "evo.dex.src.sha256"

function Get-EvoSrcHash([string]$SrcDir) {
    $utf8 = New-Object System.Text.UTF8Encoding($false)
    $names = [string[]](Get-ChildItem $SrcDir -Filter *.java -File | ForEach-Object { $_.Name })
    [Array]::Sort($names, [StringComparer]::Ordinal)
    $ms = New-Object System.IO.MemoryStream
    foreach ($n in $names) {
        # ReadAllText drops the BOM.
        $text = [System.IO.File]::ReadAllText((Join-Path $SrcDir $n), $utf8).Replace("`r`n", "`n")
        $bytes = $utf8.GetBytes("$n`n" + $text)
        $ms.Write($bytes, 0, $bytes.Length)
    }
    $sha = [System.Security.Cryptography.SHA256]::Create()
    try { return (($sha.ComputeHash($ms.ToArray()) | ForEach-Object { $_.ToString("x2") }) -join "") }
    finally { $sha.Dispose(); $ms.Dispose() }
}

function Write-EvoDexManifest([string]$SrcDir, [string]$Dex) {
    $d = (Get-FileHash $Dex -Algorithm SHA256).Hash.ToLowerInvariant()
    [System.IO.File]::WriteAllText($EvoDexManifest, "src=$(Get-EvoSrcHash $SrcDir)`ndex=$d`n")
}

# Empty string: evo.dex matches the sources; otherwise the reason to rebuild.
function Test-EvoDexStale([string]$SrcDir, [string]$Dex) {
    if (-not (Test-Path $Dex)) { return "evo.dex is missing" }
    if (-not (Test-Path $EvoDexManifest)) { return "manifest is missing" }
    $m = @{}
    foreach ($l in [System.IO.File]::ReadAllLines($EvoDexManifest)) {
        $k, $v = $l.Split("=", 2)
        if ($v) { $m[$k.Trim()] = $v.Trim() }
    }
    if ($m["src"] -ne (Get-EvoSrcHash $SrcDir)) { return "native/src changed since the last build" }
    if ($m["dex"] -ne (Get-FileHash $Dex -Algorithm SHA256).Hash.ToLowerInvariant()) { return "evo.dex is not the recorded build" }
    return ""
}
