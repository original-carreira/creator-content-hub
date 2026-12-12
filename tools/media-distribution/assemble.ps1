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
    'yt-dlp.exe' = 'ac8abef21e2c2a6a341cff7969b05497aad40390b22beb5ab1bd1cdcf8792df5'
    'yt-dlp-LICENSE' = '7e12e5df4bae12cb21581ba157ced20e1986a0508dd10d0e8a4ab9a4cf94e85c'
    'yt-dlp-THIRD_PARTY_LICENSES.txt' = '510233b06ab5222b087d3384ac82ee3f369fde9991fb71e08175d88b72383584'
    'node.exe' = '3331e1ffe19874215472217c5e94f5a0c6d8e18c4ac7111d3937aa0ad5e9b4a5'
    'node-LICENSE' = '4573185d56580da2b890ba34a85a409257640f1c5632eade4300137266194d18'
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
foreach ($name in 'yt-dlp.exe', 'node.exe') {
    Copy-Item -LiteralPath (Join-Path $sources $name) -Destination $bin
}
foreach ($name in 'yt-dlp-LICENSE', 'yt-dlp-THIRD_PARTY_LICENSES.txt', 'node-LICENSE') {
    Copy-Item -LiteralPath (Join-Path $sources $name) -Destination $legal
}
# Prevent developer-specific yt-dlp options from changing the packaged invocation.
'--ignore-config' | Set-Content -LiteralPath (Join-Path $bin 'yt-dlp.conf') -Encoding utf8NoBOM
Copy-Item -LiteralPath (Join-Path $PSScriptRoot 'start-media.ps1') -Destination $destination

$encoders = (& (Join-Path $bin 'ffmpeg.exe') -hide_banner -encoders) -join "`n"
foreach ($codec in 'libx264', 'aac', 'libmp3lame') {
    if ($encoders -notmatch "\b$codec\b") { throw "Encoder ausente: $codec" }
}
$executables = foreach ($name in 'ffmpeg.exe', 'ffprobe.exe', 'yt-dlp.exe', 'node.exe') {
    $file = Get-Item -LiteralPath (Join-Path $bin $name)
    [ordered]@{ name = $name; sha256 = (Get-FileHash -LiteralPath $file.FullName).Hash; bytes = $file.Length }
}
$report = [ordered]@{
    versions = [ordered]@{ ytDlp = '2026.12.06'; node = '24.15.0'; ffmpeg = '8.1' }
    sourceChecksums = $expected
    executables = @($executables)
    image = $destination
    imageBytes = (Get-ChildItem -LiteralPath $destination -File -Recurse | Measure-Object Length -Sum).Sum
}
$report | ConvertTo-Json -Depth 4 | Set-Content -LiteralPath (Join-Path $root 'media-build-info.json') -Encoding utf8NoBOM
$report | ConvertTo-Json -Depth 4
