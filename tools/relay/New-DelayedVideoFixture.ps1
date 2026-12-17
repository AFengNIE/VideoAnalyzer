param(
    [Parameter(Mandatory)][string]$Sample,
    [Parameter(Mandatory)][string]$Output,
    [ValidateRange(600,10000)][int]$PrefixPackets = 1600
)

$ErrorActionPreference = 'Stop'
$source = [IO.File]::ReadAllBytes((Resolve-Path -LiteralPath $Sample).Path)
$inspection = & node (Join-Path $PSScriptRoot 'Inspect-Ts.mjs') $Sample | ConvertFrom-Json
if ($LASTEXITCODE -ne 0) { throw 'TS inspection failed' }
$info = $inspection.captures[0]
if ($info.firstSync -ne 0 -or $info.syncErrors -ne 0 -or !$info.h264Pids -or !$info.pmtPids) {
    throw 'Use an aligned 188-byte MPEG-TS sample with PAT, PMT and H.264 video.'
}

# Retain audio and packet boundaries, but replace program tables and H.264 with null packets in the prefix.
$suppress = @(0) + $info.pmtPids + $info.h264Pids
$prefix = [byte[]]::new(188 * $PrefixPackets)
if ($source.Length -lt $prefix.Length) { throw 'The source must cover the requested prefix.' }
for ($offset = 0; $offset -lt $prefix.Length; $offset += 188) {
    $packetId = (($source[$offset + 1] -band 31) * 256) + $source[$offset + 2]
    [Array]::Copy($source, $offset, $prefix, $offset, 188)
    if ($packetId -in $suppress) {
        $prefix[$offset + 1] = 31
        $prefix[$offset + 2] = 255
        $prefix[$offset + 3] = 16
    }
}

$target = $ExecutionContext.SessionState.Path.GetUnresolvedProviderPathFromPSPath($Output)
$file = [IO.File]::Open($target, [IO.FileMode]::CreateNew)
try {
    $file.Write($prefix)
    $file.Write($source)
} finally {
    $file.Dispose()
}
