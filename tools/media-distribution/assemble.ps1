#Requires -Version 7.0
[CmdletBinding()]
param(
    [Parameter(Mandatory)] [string]$AppImage,
    [Parameter(Mandatory)] [string]$Sources,
    [Parameter(Mandatory)] [string]$OutputRoot
)

$ErrorActionPreference = 'Stop'
$PSNativeCommandUseErrorActionPreference = $true
if (!$IsWindows -or [Runtime.InteropServices.RuntimeInformation]::OSArchitecture -ne 'X64') {
    throw 'Esta prova de conceito usa binários Windows x64.'
}
$image = (Resolve-Path -LiteralPath $AppImage).Path
$sources = (Resolve-Path -LiteralPath $Sources).Path
$root = [IO.Path]::GetFullPath($OutputRoot)
$repo = (Resolve-Path -LiteralPath (Join-Path $PSScriptRoot '../..')).Path
if ($root.Equals($repo, [StringComparison]::OrdinalIgnoreCase) -or
    $root.StartsWith($repo + '\', [StringComparison]::OrdinalIgnoreCase)) {
    throw 'OutputRoot deve ficar fora do repositório.'
}
if (Test-Path -LiteralPath $root) { throw 'Use um OutputRoot novo.' }
if (!(Test-Path -LiteralPath (Join-Path $image 'CreatorContentHub.exe') -PathType Leaf) -or
    !(Test-Path -LiteralPath (Join-Path $image 'runtime/bin/server/jvm.dll') -PathType Leaf) -or
    (Test-Path -LiteralPath (Join-Path $image 'media-tools'))) {
    throw 'Informe a app-image original, sem os executáveis de mídia.'
}

$expected = [ordered]@{
    'ffmpeg-8.1-full_build.zip' = '587b1c37de29c5003d01cf65da10001bac43a58b88e61af0fc77c61daff04761'
    'yt-dlp.exe' = '3db811b366b2da47337d2fcfdfe5bbd9a258dad3f350c54974f005df115a1545'
    'yt-dlp-LICENSE' = '7e12e5df4bae12cb21581ba157ced20e1986a0508dd10d0e8a4ab9a4cf94e85c'
    'yt-dlp-THIRD_PARTY_LICENSES.txt' = 'b085c65586a953cdb4b13c6390d63ec984d66912e4b6a19e66ba3582f2ed104b'
}
foreach ($name in $expected.Keys) {
    if ((Get-FileHash -LiteralPath (Join-Path $sources $name)).Hash -ne $expected[$name]) {
        throw "SHA-256 inesperado: $name"
    }
}

[IO.Directory]::CreateDirectory($root) | Out-Null
$archiveRoot = Join-Path $root 'ffmpeg-extracted'
Expand-Archive -LiteralPath (Join-Path $sources 'ffmpeg-8.1-full_build.zip') -DestinationPath $archiveRoot
$ffmpeg = Join-Path $archiveRoot 'ffmpeg-8.1-full_build'
$destination = Join-Path $root 'CreatorContentHub'
Copy-Item -LiteralPath $image -Destination $destination -Recurse
$tools = Join-Path $destination 'media-tools'
$bin = Join-Path $tools 'bin'
$legal = Join-Path $tools 'legal'
[IO.Directory]::CreateDirectory($bin) | Out-Null
[IO.Directory]::CreateDirectory($legal) | Out-Null
foreach ($exe in 'ffmpeg.exe', 'ffprobe.exe') {
    Copy-Item -LiteralPath (Join-Path $ffmpeg "bin/$exe") -Destination $bin
}
Copy-Item -LiteralPath (Join-Path $ffmpeg 'LICENSE') -Destination (Join-Path $legal 'ffmpeg-LICENSE')
Copy-Item -LiteralPath (Join-Path $ffmpeg 'README.txt') -Destination (Join-Path $legal 'ffmpeg-README.txt')
Copy-Item -LiteralPath (Join-Path $sources 'yt-dlp.exe') -Destination $bin
foreach ($name in 'yt-dlp-LICENSE', 'yt-dlp-THIRD_PARTY_LICENSES.txt') {
    Copy-Item -LiteralPath (Join-Path $sources $name) -Destination $legal
}
# Prevent developer-specific yt-dlp options from changing the packaged invocation.
'--ignore-config' | Set-Content -LiteralPath (Join-Path $bin 'yt-dlp.conf') -Encoding utf8NoBOM
Copy-Item -LiteralPath (Join-Path $PSScriptRoot 'start-media.ps1') -Destination $destination

$encoders = (& (Join-Path $bin 'ffmpeg.exe') -hide_banner -encoders) -join "`n"
foreach ($codec in 'libx264', 'aac', 'libmp3lame') {
    if ($encoders -notmatch "\b$codec\b") { throw "Encoder ausente: $codec" }
}
$executables = foreach ($name in 'ffmpeg.exe', 'ffprobe.exe', 'yt-dlp.exe') {
    $file = Get-Item -LiteralPath (Join-Path $bin $name)
    [ordered]@{ name = $name; sha256 = (Get-FileHash -LiteralPath $file.FullName).Hash; bytes = $file.Length }
}
$report = [ordered]@{
    sourceChecksums = $expected
    executables = @($executables)
    image = $destination
    imageBytes = (Get-ChildItem -LiteralPath $destination -File -Recurse | Measure-Object Length -Sum).Sum
}
$report | ConvertTo-Json -Depth 4 | Set-Content -LiteralPath (Join-Path $root 'media-build-info.json') -Encoding utf8NoBOM
$report | ConvertTo-Json -Depth 4
