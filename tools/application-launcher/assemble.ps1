#Requires -Version 5.1
[CmdletBinding()]
param([Parameter(Mandatory)][string]$DistributionRoot,
      [Parameter(Mandatory)][string]$OutputRoot,
      [string]$BackendJar)

$ErrorActionPreference = 'Stop'
$source = (Resolve-Path -LiteralPath $DistributionRoot).Path
$repo = (Resolve-Path -LiteralPath (Join-Path $PSScriptRoot '../..')).Path
$output = [IO.Path]::GetFullPath($OutputRoot)
foreach ($parent in $repo, $source) {
    if ($output.Equals($parent, 'OrdinalIgnoreCase') -or $output.StartsWith($parent + '\', 'OrdinalIgnoreCase')) {
        throw 'Escolha uma saida fora do repositorio e da distribuicao de origem.'
    }
}
if (Test-Path -LiteralPath $output) { throw 'Use um diretorio de saida novo.' }
if ($BackendJar) {
    $jar = Get-Item -LiteralPath $BackendJar
    $original = @(Get-ChildItem -LiteralPath (Join-Path $source 'CreatorContentHub/app') -Filter 'creator-content-hub-*.jar' -File)
    if ($original.Count -ne 1 -or $jar.PSIsContainer -or $jar.Name -ne $original[0].Name) {
        throw 'O JAR do backend deve corresponder ao nome e versao usados pela app-image.'
    }
}
$compiler = Join-Path ([Environment]::GetFolderPath('Windows')) 'Microsoft.NET/Framework64/v4.0.30319/csc.exe'
foreach ($component in 'CreatorContentHub', 'pgsql') {
    if (!(Test-Path -LiteralPath (Join-Path $source $component) -PathType Container)) { throw "Ausente: $component" }
}
if (!(Test-Path -LiteralPath (Join-Path $source 'CreatorContentHub/media-tools/bin/node.exe') -PathType Leaf)) {
    throw 'Imagem de midia sem Node.js. Use os insumos atuais de tools/media-distribution.'
}
$support = [IO.Directory]::CreateDirectory((Join-Path $output 'launcher')).FullName
foreach ($component in 'CreatorContentHub', 'pgsql') {
    & "$env:SystemRoot/System32/robocopy.exe" (Join-Path $source $component) (Join-Path $output $component) /E /R:1 /W:1 /NFL /NDL /NJH /NJS /NP
    if ($LASTEXITCODE -ge 8) { throw "Falha ao copiar $component (robocopy $LASTEXITCODE)." }
}
$pgScripts = [IO.Directory]::CreateDirectory((Join-Path $output 'tools/postgres-native')).FullName
if ($BackendJar) { Copy-Item -LiteralPath $jar.FullName -Destination (Join-Path $output "CreatorContentHub/app/$($jar.Name)") -Force }
Copy-Item -LiteralPath (Join-Path $repo 'tools/postgres-native/instance.ps1') -Destination $pgScripts
Copy-Item -LiteralPath (Join-Path $PSScriptRoot 'launch.ps1'), (Join-Path $PSScriptRoot 'runtime.conf') -Destination $support
$exe = Join-Path $output 'CreatorContentHubLauncher.exe'
$icon = Join-Path $repo 'backend/src/main/resources/frontend/favicon.ico'
& $compiler /nologo /target:winexe /platform:x64 /optimize+ /codepage:65001 /reference:System.Windows.Forms.dll /reference:System.Drawing.dll "/win32icon:$icon" "/out:$exe" (Join-Path $PSScriptRoot 'ApplicationLauncher.cs') (Join-Path $PSScriptRoot 'ProcessSession.cs') (Join-Path $PSScriptRoot 'LauncherWindow.cs')
if ($LASTEXITCODE) { throw 'Falha ao compilar o launcher x64.' }
Get-Item -LiteralPath $exe
