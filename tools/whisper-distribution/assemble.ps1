#Requires -Version 7.0
[CmdletBinding()]
param(
    [Parameter(Mandatory)] [string]$MediaImage,
    [Parameter(Mandatory)] [string]$Sources,
    [Parameter(Mandatory)] [string]$OutputRoot
)

$ErrorActionPreference = 'Stop'
$PSNativeCommandUseErrorActionPreference = $true
if (!$IsWindows -or [Runtime.InteropServices.RuntimeInformation]::OSArchitecture -ne 'X64') {
    throw 'Esta prova de conceito usa CPython Windows x64.'
}
$image = (Resolve-Path -LiteralPath $MediaImage).Path
$sources = (Resolve-Path -LiteralPath $Sources).Path
$root = [IO.Path]::GetFullPath($OutputRoot)
$repo = (Resolve-Path -LiteralPath (Join-Path $PSScriptRoot '../..')).Path
$comparison = [StringComparison]::OrdinalIgnoreCase
if ($root.Equals($repo, $comparison) -or $root.StartsWith($repo + '\', $comparison)) {
    throw 'OutputRoot deve ficar fora do repositório.'
}
if (Test-Path -LiteralPath $root) { throw 'Use um OutputRoot novo.' }
foreach ($required in 'CreatorContentHub.exe', 'start-media.ps1', 'media-tools/bin/ffmpeg.exe') {
    if (!(Test-Path -LiteralPath (Join-Path $image $required) -PathType Leaf)) {
        throw "App-image do 04-A incompleta: $required"
    }
}

$compiler = (Resolve-Path -LiteralPath "$env:SystemRoot/Microsoft.NET/Framework64/v4.0.30319/csc.exe").Path
$lockPath = Join-Path $PSScriptRoot 'sources.lock.json'
$assets = Get-Content -LiteralPath $lockPath -Raw | ConvertFrom-Json
foreach ($asset in $assets) {
    if ((Get-FileHash -LiteralPath (Join-Path $sources $asset.file)).Hash -ne $asset.sha256) {
        throw "SHA-256 inesperado: $($asset.file)"
    }
}

$destination = Join-Path $root 'CreatorContentHub'
if ($root.StartsWith($image + '\', $comparison)) { throw 'Use um destino fora da imagem de origem.' }
[IO.Directory]::CreateDirectory($destination) | Out-Null
Get-ChildItem -LiteralPath $image -Force | Where-Object Name -ne 'whisper-runtime' |
    Copy-Item -Destination $destination -Recurse
$runtime = Join-Path $destination 'whisper-runtime'
$python = $assets | Where-Object kind -eq 'python'
[IO.Directory]::CreateDirectory($runtime) | Out-Null
$tar = "$env:SystemRoot/System32/tar.exe"
& $tar -xzf (Join-Path $sources $python.file) -C $runtime --strip-components 1 `
    --exclude 'python/Lib/site-packages' --exclude 'python/Scripts'
$site = Join-Path $runtime 'Lib/site-packages'
$models = Join-Path $runtime 'models'
$legal = Join-Path $runtime 'legal'
foreach ($path in $site, $models, $legal) { [IO.Directory]::CreateDirectory($path) | Out-Null }
$notices = $assets | Where-Object kind -eq 'python-notices'
& $tar -xf (Join-Path $sources $notices.file) -C $legal --strip-components 1 python/PYTHON.json python/licenses
@('.', 'Lib', 'DLLs', 'Lib/site-packages', 'import site') |
    Set-Content -LiteralPath (Join-Path $runtime 'python311._pth') -Encoding ascii

foreach ($wheel in ($assets | Where-Object kind -eq 'wheel')) {
    [IO.Compression.ZipFile]::ExtractToDirectory((Join-Path $sources $wheel.file), $site, $true)
}
$whisper = $assets | Where-Object kind -eq 'whisper-sdist'
$sourceRoot = Join-Path $root 'whisper-sdist'
[IO.Directory]::CreateDirectory($sourceRoot) | Out-Null
& "$env:SystemRoot/System32/tar.exe" -xzf (Join-Path $sources $whisper.file) -C $sourceRoot
$project = (Get-ChildItem -LiteralPath $sourceRoot -Directory | Select-Object -First 1).FullName
Copy-Item -LiteralPath (Join-Path $project 'whisper') -Destination $site -Recurse
Copy-Item -LiteralPath (Join-Path $project 'LICENSE') -Destination (Join-Path $legal 'openai-whisper-MIT')
$model = $assets | Where-Object kind -eq 'model'
Copy-Item -LiteralPath (Join-Path $sources $model.file) -Destination $models
Copy-Item -LiteralPath $lockPath -Destination $legal
Copy-Item -LiteralPath (Join-Path $PSScriptRoot 'whisper-entry.py') -Destination $runtime
Copy-Item -LiteralPath (Join-Path $PSScriptRoot 'start-whisper.ps1') -Destination $destination
$existingLauncher = Join-Path $image 'whisper-runtime/whisper.exe'
if (Test-Path -LiteralPath $existingLauncher -PathType Leaf) {
    Copy-Item -LiteralPath $existingLauncher -Destination $runtime
} else {
    & $compiler /nologo /target:exe /platform:x64 /optimize+ "/out:$runtime/whisper.exe" (Join-Path $PSScriptRoot 'WhisperLauncher.cs')
}

$version = & (Join-Path $runtime 'python.exe') -I -B -c 'import sys, torch, whisper; print(sys.version.split()[0], whisper.__version__, torch.__version__, torch.version.cuda)'
if ($version -ne '3.11.18 20250625 2.11.0+cpu None') { throw "Runtime montado difere do homologado: $version" }
$report = [ordered]@{
    image = $destination
    runtime = $version
    whisperRuntimeBytes = (Get-ChildItem -LiteralPath $runtime -File -Recurse | Measure-Object Length -Sum).Sum
    imageBytes = (Get-ChildItem -LiteralPath $destination -File -Recurse | Measure-Object Length -Sum).Sum
}
$report | ConvertTo-Json | Set-Content -LiteralPath (Join-Path $root 'whisper-build-info.json') -Encoding utf8NoBOM
$report | ConvertTo-Json
