param(
    [Parameter(Mandatory)][string]$Ffmpeg,
    [string]$Output = 'build/av-test/h264-aac-sync.ts'
)

$ErrorActionPreference = 'Stop'
$ffmpegExe = (Resolve-Path -LiteralPath $Ffmpeg).Path
$ffprobeExe = Join-Path (Split-Path $ffmpegExe) 'ffprobe.exe'
$outputFile = $ExecutionContext.SessionState.Path.GetUnresolvedProviderPathFromPSPath($Output)
[IO.Directory]::CreateDirectory((Split-Path $outputFile)) | Out-Null

# White flash and 880 Hz tone start together at the top of each second.
# 700 kbit/s constant TS mux rate allows the loopback caller to pace the file by byte count.
& $ffmpegExe -hide_banner -loglevel error -nostdin -n `
    -f lavfi -i 'testsrc2=s=640x360:r=50' `
    -f lavfi -i 'aevalsrc=0.25*sin(2*PI*880*t)*lt(mod(t\,1)\,0.125):s=44100' `
    -t 315 -vf 'drawbox=x=12:y=12:w=120:h=120:color=white:t=fill:enable=lt(mod(t\,1)\,0.125)' `
    -c:v libx264 -preset ultrafast -tune zerolatency -pix_fmt yuv420p -g 50 `
    -b:v 370k -maxrate 420k -bufsize 420k -c:a aac -b:a 96k -muxrate 700000 -f mpegts $outputFile
if ($LASTEXITCODE -ne 0) { throw 'FFmpeg failed to generate the A/V fixture.' }
& $ffprobeExe -v error -show_entries `
    'stream=index,codec_name,codec_type,width,height,sample_rate,channels:format=duration,size' `
    -of compact $outputFile
if ($LASTEXITCODE -ne 0) { throw 'FFprobe could not verify the A/V fixture.' }
