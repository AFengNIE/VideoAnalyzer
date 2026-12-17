param([switch]$FetchMissing)

$ErrorActionPreference = 'Stop'
foreach ($component in @('ffmpeg', 'libsrt')) {
    $dir = Join-Path $PSScriptRoot "../third_party/$component"
    $manifest = Get-Content (Join-Path $dir 'source.json') -Raw | ConvertFrom-Json
    $file = Join-Path $dir $manifest.archive
    if (!(Test-Path -LiteralPath $file -PathType Leaf)) {
        if (!$FetchMissing) { throw "Missing $component. Run with -FetchMissing to download it." }
        $url = if ($component -eq 'ffmpeg') { $manifest.url } else { $manifest.archiveUrl }
        $temp = Join-Path $dir ([IO.Path]::GetRandomFileName() + '.part')
        Invoke-WebRequest -Uri $url -OutFile $temp -UseBasicParsing
        if ((Get-FileHash -LiteralPath $temp -Algorithm SHA256).Hash -ne $manifest.sha256) {
            throw "Rejected $component download. Inspect $temp and the upstream release before retrying."
        }
        Move-Item -LiteralPath $temp -Destination $file
    }
    if ((Get-FileHash -LiteralPath $file -Algorithm SHA256).Hash -ne $manifest.sha256) {
        throw "SHA-256 mismatch for $component. Existing file left intact."
    }
    Write-Output "$component verified ($($manifest.sha256))"
}
