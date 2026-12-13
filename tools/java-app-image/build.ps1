#Requires -Version 7.0
[CmdletBinding()]
param(
    [Parameter(Mandatory)] [string]$JavaHome,
    [Parameter(Mandatory)] [string]$Gradle,
    [Parameter(Mandatory)] [string]$OutputRoot
)

$ErrorActionPreference = 'Stop'
$PSNativeCommandUseErrorActionPreference = $true
if (!$IsWindows -or [Runtime.InteropServices.RuntimeInformation]::OSArchitecture -ne 'X64') {
    throw 'Esta prova de conceito gera app-image no Windows x64.'
}

$repo = (Resolve-Path -LiteralPath (Join-Path $PSScriptRoot '../..')).Path
$root = [IO.Path]::GetFullPath($OutputRoot)
$comparison = [StringComparison]::OrdinalIgnoreCase
if ($root.Equals($repo, $comparison) -or $root.StartsWith($repo + '\', $comparison)) {
    throw 'OutputRoot deve ficar fora do repositório.'
}
if (Test-Path -LiteralPath $root) { throw 'Use um OutputRoot novo.' }

$jdk = (Resolve-Path -LiteralPath $JavaHome).Path
$Gradle = (Resolve-Path -LiteralPath $Gradle).Path
$release = Get-Content -LiteralPath (Join-Path $jdk 'release')
if (!($release -match '^JAVA_VERSION="21(?:\.|")') -or !($release -match '^OS_ARCH="(?:x86_64|amd64)"$')) {
    throw 'Use um JDK 21 Windows x64.'
}

$jlink = (Resolve-Path -LiteralPath (Join-Path $jdk 'bin/jlink.exe')).Path
$jpackage = (Resolve-Path -LiteralPath (Join-Path $jdk 'bin/jpackage.exe')).Path
$jmods = (Resolve-Path -LiteralPath (Join-Path $jdk 'jmods')).Path
$previousJava = $env:JAVA_HOME
try {
    $env:JAVA_HOME = $jdk
    [IO.Directory]::CreateDirectory($root) | Out-Null
    $revision = & git -C $repo rev-parse HEAD
    $snapshot = Join-Path $root 'snapshot'
    $archive = Join-Path $root 'snapshot.zip'
    & git -C $repo archive --format=zip -o $archive $revision backend tools/windows-installer/LEIA-ME.txt
    Expand-Archive -LiteralPath $archive -DestinationPath $snapshot

    $backend = Join-Path $snapshot 'backend'
    & $Gradle -p $backend installDist --offline --console=plain --no-daemon
    $lib = Join-Path $backend 'build/install/creator-content-hub/lib'
    $mainJar = @(Get-ChildItem -LiteralPath $lib -Filter 'creator-content-hub-*.jar')
    if ($mainJar.Count -ne 1) { throw 'Esperado um único JAR principal no installDist.' }
    $version = $mainJar[0].BaseName.Substring('creator-content-hub-'.Length)

    # The existing classpath application loads providers and drivers at runtime.
    $modules = 'java.se,jdk.charsets,jdk.crypto.ec,jdk.localedata,jdk.management,jdk.unsupported'
    $runtime = Join-Path $root 'linked-runtime'
    & $jlink --module-path $jmods --add-modules $modules --strip-debug --no-header-files --no-man-pages `
        --compress=2 --output $runtime

    $destination = Join-Path $root 'app-image'
    & $jpackage --type app-image --dest $destination --name CreatorContentHub --app-version $version `
        --input $lib --main-jar $mainJar[0].Name --main-class com.creatorcontenthub.ApplicationKt `
        --runtime-image $runtime --win-console
    $image = Join-Path $destination 'CreatorContentHub'
    $launcher = Join-Path $image 'CreatorContentHub.exe'
    if (!(Test-Path -LiteralPath $launcher -PathType Leaf) -or
        !(Test-Path -LiteralPath (Join-Path $image 'runtime/bin/server/jvm.dll') -PathType Leaf)) {
        throw 'App-image incompleta.'
    }

    $bytes = (Get-ChildItem -LiteralPath $image -Recurse -File | Measure-Object Length -Sum).Sum
    [ordered]@{
        Revision = $revision
        Java = @($release -match '^(JAVA_VERSION|IMPLEMENTOR|OS_ARCH)=')
        Image = $image
        Launcher = $launcher
        Bytes = $bytes
    } | ConvertTo-Json | Set-Content -LiteralPath (Join-Path $root 'build-info.json') -Encoding utf8NoBOM
    Get-Content -LiteralPath (Join-Path $root 'build-info.json')
} finally { $env:JAVA_HOME = $previousJava }
