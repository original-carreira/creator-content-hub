#Requires -Version 7.0
[CmdletBinding()]
param([string[]]$KtorArguments = @())

$ErrorActionPreference = 'Stop'
$PSNativeCommandUseErrorActionPreference = $true
$bin = Join-Path $PSScriptRoot 'media-tools/bin'
$launcher = Join-Path $PSScriptRoot 'CreatorContentHub.exe'
$ytDlp = Join-Path $bin 'yt-dlp.exe'
foreach ($file in $launcher, $ytDlp, (Join-Path $bin 'node.exe'), (Join-Path $bin 'ffmpeg.exe'), (Join-Path $bin 'ffprobe.exe')) {
    if (!(Test-Path -LiteralPath $file -PathType Leaf)) { throw "Arquivo da distribuição ausente: $file" }
}

$previousPath = $env:Path
$previousYtDlp = $env:YTDLP_PATH
Push-Location -LiteralPath $PSScriptRoot
try {
    $env:Path = "$bin;$env:SystemRoot\System32;$env:SystemRoot"
    $env:YTDLP_PATH = $ytDlp
    & $launcher @KtorArguments
} finally {
    $env:Path = $previousPath
    if ($null -eq $previousYtDlp) {
        Remove-Item Env:YTDLP_PATH -ErrorAction SilentlyContinue
    } else {
        $env:YTDLP_PATH = $previousYtDlp
    }
    Pop-Location
}
