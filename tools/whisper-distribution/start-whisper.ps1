#Requires -Version 7.0
[CmdletBinding()]
param([string[]]$KtorArguments = @())

$ErrorActionPreference = 'Stop'
$whisper = Join-Path $PSScriptRoot 'whisper-runtime/whisper.exe'
$media = Join-Path $PSScriptRoot 'start-media.ps1'
foreach ($path in $whisper, $media) {
    if (!(Test-Path -LiteralPath $path -PathType Leaf)) { throw "Arquivo da imagem ausente: $path" }
}
$previous = $env:WHISPER_PATH
try {
    $env:WHISPER_PATH = $whisper
    & $media -KtorArguments $KtorArguments
} finally {
    if ($null -eq $previous) {
        Remove-Item Env:WHISPER_PATH -ErrorAction SilentlyContinue
    } else {
        $env:WHISPER_PATH = $previous
    }
}
