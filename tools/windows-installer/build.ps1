#Requires -Version 7.2
[CmdletBinding()]
param(
    [Parameter(Mandatory)][string]$DistributionRoot,
    [Parameter(Mandatory)][string]$OutputRoot,
    [Parameter(Mandatory,ParameterSetName='From06A')][string]$VcMinimumCab,
    [Parameter(Mandatory,ParameterSetName='From06B')][switch]$Reuse06B,
    [string]$Iscc = (Join-Path ([Environment]::GetFolderPath('ProgramFilesX86')) 'Inno Setup 6/ISCC.exe')
)

$ErrorActionPreference = 'Stop'
$repo = (Resolve-Path "$PSScriptRoot/../..").Path
$source = (Resolve-Path -LiteralPath $DistributionRoot).Path.TrimEnd('\')
$output = [IO.Path]::GetFullPath($OutputRoot).TrimEnd('\')
$guide = Join-Path $PSScriptRoot 'LEIA-ME.txt'
$frontend = "$repo/backend/src/main/resources/frontend"
$icon = (Resolve-Path "$frontend/favicon.ico").Path
$launcher = (Resolve-Path "$repo/tools/application-launcher").Path
$compiler = "$env:SystemRoot/Microsoft.NET/Framework64/v4.0.30319/csc.exe"
$payload = Join-Path $output 'payload'
$info = Join-Path $payload 'distribution-info'
$baseline = 'b8332458c910a657bba4fe5dfbd9a538a40158f1'
$inputRevision = if ($Reuse06B) { '06B' } else { '06A' }
$inventory = if ($Reuse06B) {
    '4b3781b0a238c7ce9713b124e2244eb7d83b707a660195c8d1b791f0053492ad'
} else {
    '957d950e034b31b8c9631314ea1dc7f2eab673ce57ad54dff79dabf6dba204a0'
}
$cabHash = '99fda37db1ad396ca1049cf83e3ea5cb60c7aae315f4b94efc599c26bd54839b'

function Get-Digest([string]$Path) {
    $stream = [IO.File]::OpenRead($Path)
    try { [Convert]::ToHexString([Security.Cryptography.SHA256]::HashData($stream)).ToLowerInvariant() }
    finally { $stream.Dispose() }
}

if (!$IsWindows -or ![Environment]::Is64BitProcess) { throw 'Use PowerShell x64 no Windows.' }
foreach ($parent in $source, $repo) {
    if ($output.StartsWith($parent + '\', 'OrdinalIgnoreCase')) { throw 'Escolha uma saída externa.' }
}
if (Test-Path -LiteralPath $output) { throw 'Escolha uma saída nova.' }
foreach ($file in $Iscc, $guide, $icon, "$PSScriptRoot/CreatorContentHub.iss") {
    if (!(Test-Path -LiteralPath $file -PathType Leaf)) { throw "Ausente: $file" }
}
if ($Reuse06B) {
    if ((Get-Digest $icon) -ne '0c58e6d098c2e0ca4b0543e31bd419cacb948e6e095a33591ed507106e405883') { throw 'Ícone divergente.' }
} else {
    $VcMinimumCab = (Resolve-Path -LiteralPath $VcMinimumCab).Path
    if (!(Test-Path -LiteralPath $compiler) -or (Get-Digest $VcMinimumCab) -ne $cabHash) { throw 'Verifique o compilador e o pacote Visual C++.' }
}
if ((Get-Digest "$source/distribution-info/SHA256SUMS.txt") -ne $inventory) { throw "Inventário $inputRevision divergente." }
[void][IO.Directory]::CreateDirectory($output)
$PSNativeCommandUseErrorActionPreference = $false
& "$env:SystemRoot/System32/robocopy.exe" $source $payload /E /R:1 /W:1 /XJ /NFL /NDL /NJH /NJS /NP
if ($LASTEXITCODE -ge 8) { throw 'Falha na cópia da distribuição.' }
$files = [Collections.Generic.SortedDictionary[string,string]]::new([StringComparer]::Ordinal)
foreach ($line in [IO.File]::ReadLines("$info/SHA256SUMS.txt")) {
    $files.Add($line.Substring(66), $line.Substring(0,64))
}
$files.Add('distribution-info/SHA256SUMS.txt', $inventory)
function Confirm-Payload {
    $count = 0
    foreach ($file in [IO.Directory]::EnumerateFiles($payload, '*', 'AllDirectories')) {
        $key = [IO.Path]::GetRelativePath($payload,$file).Replace('\','/')
        if (!$files.ContainsKey($key) -or $files[$key] -ne (Get-Digest $file)) { throw "Arquivo divergente: $key" }
        $count++
    }
    if ($count -ne $files.Count) { throw "Arquivos encontrados: $count de $($files.Count)" }
    Write-Host "$count arquivos conferidos."
}
Confirm-Payload
$manifest = Get-Content -LiteralPath "$info/manifest.json" -Raw | ConvertFrom-Json -AsHashtable
if ($manifest.commit -ne $baseline) { throw 'Baseline divergente.' }
[void][IO.Directory]::CreateDirectory("$info/$inputRevision")
foreach ($name in 'SHA256SUMS.txt','manifest.json') {
    Copy-Item -LiteralPath "$info/$name" -Destination "$info/$inputRevision"
    $files.Add("distribution-info/$inputRevision/$name", $files["distribution-info/$name"])
}

$link = '    <link rel="icon" type="image/x-icon" href="/favicon.ico">'
if (!$Reuse06B) {
    $exe = Join-Path $payload $manifest.entry
    $sources = foreach ($name in 'ApplicationLauncher.cs','ProcessSession.cs','LauncherWindow.cs') {
        (Get-Item -LiteralPath (Join-Path $launcher $name)).FullName
    }
    & $compiler /nologo /target:winexe /platform:x64 /optimize+ /codepage:65001 /reference:System.Windows.Forms.dll /reference:System.Drawing.dll "/win32icon:$icon" "/out:$exe" @sources
    if ($LASTEXITCODE) { throw 'Falha no launcher.' }

    # The Home page is updated together with the guide for both inputs below.
    $jar = Join-Path $payload $manifest.jar
    $zip = [IO.Compression.ZipFile]::Open($jar, 'Update')
    try {
        foreach ($page in 'media.html','job.html') {
            $entry = $zip.GetEntry("frontend/$page")
            $reader = [IO.StreamReader]::new($entry.Open())
            try { $content = $reader.ReadToEnd() } finally { $reader.Dispose() }
            $new = $content.Replace('<head>', "<head>"+$(if ($content.Contains("`r`n")) { "`r`n" } else { "`n" })+$link)
            $checked = [IO.File]::ReadAllText("$frontend/$page")
            if ($new -eq $content -or $new.Replace("`r`n","`n") -cne $checked.Replace("`r`n","`n")) { throw "HTML divergente: $page" }
            $stream = $entry.Open()
            try {
                $stream.SetLength(0)
                $stream.Position = 0
                $bytes = [Text.Encoding]::UTF8.GetBytes($new)
                $stream.Write($bytes, 0, $bytes.Length)
            } finally { $stream.Dispose() }
        }
        [void][IO.Compression.ZipFileExtensions]::CreateEntryFromFile($zip,$icon,'frontend/favicon.ico')
    } finally { $zip.Dispose() }

    # App-local deployment only. Never replace a DLL from the approved image.
    $vc = [IO.Directory]::CreateDirectory("$output/vc").FullName
    $vcFiles = @()
    foreach ($dll in 'msvcp140.dll','vcomp140.dll','vcruntime140.dll','vcruntime140_1.dll') {
        & "$env:SystemRoot/System32/expand.exe" $VcMinimumCab "-F:$($dll)_amd64" $vc | Out-Null
        $path = "$vc/$($dll)_amd64"
        if ($LASTEXITCODE -or !(Test-Path -LiteralPath $path)) { throw "Falha ao extrair $dll" }
        $targets = switch ($dll) {
            'msvcp140.dll' { 'pgsql/bin'; 'CreatorContentHub/whisper-runtime' }
            'vcomp140.dll' { 'CreatorContentHub/whisper-runtime' }
            default { 'pgsql/bin' }
        }
        foreach ($dir in $targets) {
            $key = "$dir/$dll"
            [IO.File]::Copy($path,"$payload/$key",$false)
            $files.Add($key, (Get-Digest $path))
            $vcFiles += $key
        }
    }
    $manifest.launcherSha256 = Get-Digest $exe
    $files[$manifest.entry] = $manifest.launcherSha256
    $manifest.resources = [int]$manifest.resources + 1
    $manifest.identity = @{ iconSha256=(Get-Digest $icon); sizes=@(16,24,32,48,64,128,256) }
    $manifest.vcMinimum = @{ version='14.51.36231'; source='Microsoft Visual C++ x64 vcRuntimeMinimum_amd64/cab1.cab'; sha256=$cabHash; files=$vcFiles }
    $manifest.build += ' + 06-B (launcher icon, favicon, local VC++ DLLs, Inno Setup)'
}

# Both approved JARs predate the guide. Only accept the expected Home changes.
$jar = Join-Path $payload $manifest.jar
$zip = [IO.Compression.ZipFile]::Open($jar, 'Update')
try {
    $home = $zip.GetEntry('frontend/index.html')
    $reader = [IO.StreamReader]::new($home.Open())
    try { $original = $reader.ReadToEnd() } finally { $reader.Dispose() }
    $expected = [IO.File]::ReadAllText("$frontend/index.html") -creplace '(?m)^ +<a href="guia\.html" [^>]*>Guia do usuário</a>\r?\n', ''
    if (!$Reuse06B) {
        $expected = $expected.Replace($link + "`r`n", '').Replace($link + "`n", '')
    }
    if ($original.Replace("`r`n","`n") -cne $expected.Replace("`r`n","`n")) { throw 'HTML divergente: index.html' }
    $home.Delete()
    [void][IO.Compression.ZipFileExtensions]::CreateEntryFromFile($zip,"$frontend/index.html",'frontend/index.html')
    [void][IO.Compression.ZipFileExtensions]::CreateEntryFromFile($zip,"$frontend/guia.html",'frontend/guia.html')
    [void][IO.Compression.ZipFileExtensions]::CreateEntryFromFile($zip,$guide,'frontend/LEIA-ME.txt')
} finally { $zip.Dispose() }
$manifest.jarSha256 = Get-Digest $jar
$files[$manifest.jar] = $manifest.jarSha256
$manifest.resources = [int]$manifest.resources + 2
Copy-Item -LiteralPath $guide -Destination $payload
$files.Add('LEIA-ME.txt', (Get-Digest $guide))
$manifest.originalInventory = "$inputRevision/SHA256SUMS.txt"
$manifest.guide = @{ file='LEIA-ME.txt'; sha256=$files['LEIA-ME.txt']; language='pt-BR' }
$manifest.build += ' + 06-C (local web guide, user guide and Start menu shortcut)'
$manifest.scope = '06-C installer payload. External redistribution clearance pending.'
$manifest | ConvertTo-Json -Depth 20 | Set-Content -LiteralPath "$info/manifest.json" -Encoding utf8NoBOM
$files['distribution-info/manifest.json'] = Get-Digest "$info/manifest.json"
[void]$files.Remove('distribution-info/SHA256SUMS.txt')
$files.GetEnumerator() | ForEach-Object { "$($_.Value)  $($_.Key)" } | Set-Content -LiteralPath "$info/SHA256SUMS.txt" -Encoding utf8NoBOM
$files.Add('distribution-info/SHA256SUMS.txt', (Get-Digest "$info/SHA256SUMS.txt"))
Confirm-Payload

$release = [IO.Directory]::CreateDirectory("$output/release").FullName
Write-Host 'Compilando o instalador único...'
& $Iscc /Q "/DDistribution=$payload" "/O$release" (Join-Path $PSScriptRoot 'CreatorContentHub.iss')
if ($LASTEXITCODE) { throw 'Falha do compilador Inno Setup.' }
$setup = Get-Item -LiteralPath "$release/CreatorContentHub-Setup-v1.57.0-x64.exe"
if ([IO.Directory]::GetFiles($release).Length -ne 1) { throw 'Saída do Inno Setup não é um arquivo único.' }
$hash = Get-Digest $setup.FullName
"$hash  $($setup.Name)" | Set-Content -LiteralPath "$output/installer.sha256" -Encoding ascii
[pscustomobject]@{Path=$setup.FullName; Bytes=$setup.Length; SHA256=$hash}
