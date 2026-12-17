param(
    [Parameter(Mandatory)][string]$Bench,
    [Parameter(Mandatory)][string]$PhoneIp,
    [Parameter(Mandatory)][string]$Sample,
    [Parameter(Mandatory)][string]$OutputDir,
    [ValidateRange(1,12)][int]$Viewers = 3,
    [ValidateRange(1,65535)][int]$InputPort = 8890,
    [ValidateRange(1,65535)][int]$OutputPort = 8891,
    [ValidateRange(16384,2097152)][int]$BytesPerSecond = 262144,
    [string]$Adb,
    [string]$Serial
)
$ErrorActionPreference = 'Stop'
$tool = (Resolve-Path -LiteralPath $Bench).Path
$fixture = Get-Item -LiteralPath $Sample
$destination = [IO.Directory]::CreateDirectory($OutputDir).FullName
$fixtureHash = (Get-FileHash -LiteralPath $fixture.FullName).Hash
$ip = [ipaddress]::Parse($PhoneIp)
if ($ip.AddressFamily -ne [Net.Sockets.AddressFamily]::InterNetwork -or
    $ip.Equals([ipaddress]::Any) -or $InputPort -eq $OutputPort -or $fixture.Length -eq 0) {
    throw 'Provide the phone IPv4, distinct ports, and a nonempty MPEG-TS sample.'
}
$processes = [Collections.Generic.List[Diagnostics.Process]]::new()
function Launch-Bench($name, [string[]]$arguments) {
    $info = [Diagnostics.ProcessStartInfo]::new($tool)
    $info.UseShellExecute = $false
    $info.CreateNoWindow = $true
    $info.RedirectStandardOutput = $true
    $info.RedirectStandardError = $true
    foreach ($argument in $arguments) { $info.ArgumentList.Add($argument) }
    $process = [Diagnostics.Process]::Start($info)
    $processes.Add($process)
    [pscustomobject]@{ Name = $name; Process = $process; Errors = $process.StandardError.ReadToEndAsync() }
}
function Finish-Bench($run, $stdout) {
    $waitMs = [int][Math]::Min([int]::MaxValue, ($fixture.Length / $BytesPerSecond + 30) * 1000)
    if (!$run.Process.WaitForExit($waitMs)) { throw "$($run.Name) did not complete." }
    $stdout.GetAwaiter().GetResult() | Set-Content -LiteralPath (Join-Path $destination "$($run.Name).txt") -Encoding utf8
    if ($run.Process.ExitCode -ne 0) { throw "$($run.Name) failed: $($run.Errors.GetAwaiter().GetResult())" }
}
function Read-PhoneMetrics($when) {
    if (!$Adb) { return }
    $adbPrefix = if ($Serial) { @('-s', $Serial) } else { @() }
    & $Adb @adbPrefix shell dumpsys meminfo com.example.videoanalyzer |
        Set-Content -LiteralPath (Join-Path $destination "android-$when-memory.txt") -Encoding utf8
    & $Adb @adbPrefix shell dumpsys cpuinfo | Select-String 'com.example.videoanalyzer' |
        Set-Content -LiteralPath (Join-Path $destination "android-$when-cpu.txt") -Encoding utf8
}
try {
    $receivers = @(foreach ($number in 1..$Viewers) {
        $capture = Join-Path $destination "viewer-$number.ts"
        if (Test-Path -LiteralPath $capture) { throw "Capture already exists: $capture" }
        $run = Launch-Bench "viewer-$number" @('receive', $PhoneIp, "$OutputPort", $capture, "$($fixture.Length)")
        $first = $run.Process.StandardOutput.ReadLineAsync()
        if (!$first.Wait(8000) -or $first.Result -ne 'connected') { throw "Viewer $number could not connect." }
        [pscustomobject]@{ Run = $run; Capture = $capture; Output = $run.Process.StandardOutput.ReadToEndAsync() }
    })
    $watch = [Diagnostics.Stopwatch]::StartNew()
    $sender = Launch-Bench 'upstream' @('send', $PhoneIp, "$InputPort", $fixture.FullName, "$BytesPerSecond")
    $senderOutput = $sender.Process.StandardOutput.ReadToEndAsync()
    Start-Sleep -Milliseconds 750
    Read-PhoneMetrics 'active'
    Finish-Bench $sender $senderOutput
    $summary = foreach ($item in $receivers) {
        Finish-Bench $item.Run $item.Output
        $hash = (Get-FileHash -LiteralPath $item.Capture).Hash
        if ($hash -ne $fixtureHash) { throw "$($item.Run.Name) output SHA-256 does not match the input." }
        [pscustomobject]@{ Viewer = $item.Run.Name; Bytes = $fixture.Length; SHA256 = $hash }
    }
    $seconds = $watch.Elapsed.TotalSeconds
    $summary | Export-Csv -LiteralPath (Join-Path $destination 'byte-verification.csv') -NoTypeInformation -Encoding utf8
    $summary | Format-Table -AutoSize
    "Elapsed $seconds s. Input Mbps $($fixture.Length * 8 / $seconds / 1e6); delivered Mbps $($fixture.Length * 8 * $Viewers / $seconds / 1e6)."
    Read-PhoneMetrics 'completed'
} finally {
    foreach ($process in $processes) {
        if (!$process.HasExited) { $process.Kill() }
        $process.Dispose()
    }
}
