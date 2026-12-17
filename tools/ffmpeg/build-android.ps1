param([string]$Sdk = $env:ANDROID_HOME, [string]$PosixBin, [int]$Jobs = 6, [switch]$Live, [switch]$Audio)

$ErrorActionPreference = 'Stop'
if (!$Sdk) { $Sdk = $env:ANDROID_SDK_ROOT }
if (!$Sdk) { throw 'Supply -Sdk or set ANDROID_HOME to your Android SDK root.' }
$project = (Resolve-Path (Join-Path $PSScriptRoot '../..')).Path
$work = Join-Path $project $(if ($Audio) { 'build/ffmpeg-android-arm64-av' } elseif ($Live) { 'build/ffmpeg-android-arm64-live' } else { 'build/ffmpeg-android-arm64' })
$archive = Join-Path $project 'third_party/ffmpeg/ffmpeg-8.1.3.tar.xz'
$source = Join-Path $work 'ffmpeg-8.1.3'
$sourceSha256 = '7138d28c96d9d3e3af4ee3d8cad72741f8ffb40da90c1112235dea3ecd3178a3'
$ndk = Join-Path $Sdk 'ndk/30.0.16248370'
$llvm = (Join-Path $ndk 'toolchains/llvm/prebuilt/windows-x86_64/bin').Replace('\', '/')
$make = Join-Path $ndk 'prebuilt/windows-x86_64/bin/make.exe'
$cmake = Join-Path $Sdk 'cmake/3.22.1/bin/cmake.exe'
$ninja = Join-Path $Sdk 'cmake/3.22.1/bin/ninja.exe'
if (!$PosixBin) {
    $git = (Get-Command git.exe).Source
    $PosixBin = Join-Path (Split-Path (Split-Path $git)) 'usr/bin'
}
$sh = Join-Path $PosixBin 'sh.exe'

if ((Get-FileHash -LiteralPath $archive -Algorithm SHA256).Hash -ne $sourceSha256) {
    throw 'FFmpeg 8.1.3 source archive SHA-256 does not match the recorded download'
}
[IO.Directory]::CreateDirectory($work) | Out-Null
if (!(Test-Path -LiteralPath (Join-Path $source 'configure'))) {
    & "$env:SystemRoot\System32\tar.exe" xf $archive -C $work
    if ($LASTEXITCODE -ne 0) { throw 'FFmpeg source extraction failed' }
}
$env:PATH = "$PosixBin;$env:PATH"
$env:TMPDIR = '.'
$demuxers = if ($Live -or $Audio) { 'h264,mov,mpegts,mpegps,flv,matroska' } else { 'h264,mov' }
$audioOptions = if ($Audio) {
    @('--enable-swresample', '--enable-decoder=aac', '--enable-parser=aac')
} else { @('--disable-swresample') }
$configure = @(
    '--target-os=android', '--arch=aarch64', '--enable-cross-compile',
    "--cc=$llvm/clang.exe", "--as=$llvm/clang.exe", "--ld=$llvm/clang.exe",
    "--ar=$llvm/llvm-ar.exe", "--nm=$llvm/llvm-nm.exe", "--ranlib=$llvm/llvm-ranlib.exe",
    "--strip=$llvm/llvm-strip.exe",
    '--extra-cflags=--target=aarch64-linux-android24',
    '--extra-ldflags=--target=aarch64-linux-android24',
    '--enable-static', '--disable-shared', '--enable-pic', '--disable-debug',
    '--disable-autodetect', '--disable-everything', '--disable-programs', '--disable-doc',
    '--disable-network', '--disable-avdevice', '--disable-avfilter',
    '--disable-hwaccels', '--disable-mediacodec',
    '--enable-avformat', '--enable-avcodec', '--enable-avutil', '--enable-swscale',
    '--enable-decoder=h264', '--enable-parser=h264', "--enable-demuxer=$demuxers"
) + $audioOptions
Push-Location $source
try {
    if (!(Test-Path -LiteralPath 'ffbuild/config.mak')) {
        & $sh './configure' @configure
        if ($LASTEXITCODE -ne 0) { throw 'FFmpeg configure failed. See ffbuild/config.log.' }
    }
    & $make 'SHELL=sh.exe' "-j$Jobs"
    if ($LASTEXITCODE -ne 0) { throw 'FFmpeg build failed' }
} finally {
    Pop-Location
}

if ($Live -or $Audio) { return }
$probe = Join-Path $work 'probe'
$cmakeArgs = @(
    '-S', $PSScriptRoot, '-B', $probe, '-G', 'Ninja',
    "-DCMAKE_MAKE_PROGRAM=$ninja", "-DCMAKE_TOOLCHAIN_FILE=$ndk/build/cmake/android.toolchain.cmake",
    '-DANDROID_ABI=arm64-v8a', '-DANDROID_PLATFORM=android-24', '-DCMAKE_BUILD_TYPE=Release',
    "-DFFMPEG_BUILD=$source"
)
& $cmake @cmakeArgs
if ($LASTEXITCODE -ne 0) { throw 'Decode probe configuration failed' }
& $cmake --build $probe
if ($LASTEXITCODE -ne 0) { throw 'Decode probe build failed' }
