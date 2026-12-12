#Requires -Version 7.0
param([Parameter(Mandatory)][string]$DistributionRoot, [Parameter(Mandatory)][string]$TestRoot)
$ErrorActionPreference = 'Stop'
$dist = (Resolve-Path -LiteralPath $DistributionRoot).Path
if (Test-Path -LiteralPath $TestRoot) { throw 'Use um diretorio novo.' }
$run = [IO.Directory]::CreateDirectory($TestRoot).FullName
$profileDir = Join-Path $run 'Perfil de teste'
$exe = Join-Path $dist 'CreatorContentHubLauncher.exe'
$marker = Join-Path $profileDir 'session.json'
$helper = Join-Path $dist 'tools/postgres-native/instance.ps1'
$dbRoot = Join-Path $profileDir 'data/postgres'
$pg = @{PgRoot=(Join-Path $dist 'pgsql'); InstanceRoot=$dbRoot}
[void][Reflection.Assembly]::LoadFrom($exe)
function Start-Test($label) {
    $child = Start-Process $exe -ArgumentList @('--profile', ('"{0}"' -f $profileDir)) -WindowStyle Hidden -PassThru `
        -RedirectStandardOutput "$run/$label.out" -RedirectStandardError "$run/$label.err"
    $script:wrapper = [Diagnostics.Process]::GetProcessById($child.Id)
    $null = $wrapper.Handle
}
function Expect-Exit($expected) {
    if (!$wrapper.WaitForExit(60000) -or $wrapper.ExitCode -ne $expected) { throw "Esperado retorno $expected." }
}
function Wait-Ready($label) {
    $until = [DateTime]::UtcNow.AddSeconds(60)
    do {
        if ($wrapper.HasExited) { throw ([IO.File]::ReadAllText("$run/$label.err")) }
        if (Select-String -LiteralPath "$run/$label.out" -Pattern '^http://127\.0\.0\.1:\d+/$' -Quiet) { return }
        Start-Sleep -Milliseconds 200
    } while ([DateTime]::UtcNow -lt $until)
    throw 'Aplicacao indisponivel.'
}
try {
    Start-Test 'bootstrap'
    $until = [DateTime]::UtcNow.AddSeconds(45)
    do {
        $init = Get-Process -Name initdb -ErrorAction SilentlyContinue | Where-Object {
            $_.Path -eq (Join-Path $dist 'pgsql\bin\initdb.exe') -and [ProcessSession]::Contains($_)
        } | Select-Object -First 1
        if ($init -and (Get-ChildItem -LiteralPath $dbRoot -Filter 'bootstrap-*' -ErrorAction SilentlyContinue)) { break }
        Start-Sleep -Milliseconds 50
    } while (!$wrapper.HasExited -and [DateTime]::UtcNow -lt $until)
    if (!$init -or $init.HasExited) { throw 'Janela de initdb nao observada.' }
    $wrapper.Kill()
    $wrapper.WaitForExit()
    if (!$init.WaitForExit(5000) -or (Test-Path "$dbRoot/init.pw") -or (Test-Path "$dbRoot/data")) { throw 'Bootstrap incompleto foi publicado.' }
    Start-Test 'retry'
    Wait-Ready 'retry'
    & $exe --stop --profile $profileDir
    Expect-Exit 0
    $legacy = @{supervisorPid=$PID; httpPort=8080; postgresPort=5432} | ConvertTo-Json
    [IO.File]::WriteAllText($marker, $legacy)
    Start-Test 'legacy-live'
    Expect-Exit 1
    if ([IO.File]::ReadAllText($marker) -ne $legacy) { throw 'Marcador legado alterado.' }
    # Model an old marker across a boot boundary without rebooting the host.
    [IO.File]::SetLastWriteTimeUtc($marker, (Get-CimInstance Win32_OperatingSystem).LastBootUpTime.ToUniversalTime().AddMinutes(-1))
    Start-Test 'legacy-old'
    Wait-Ready 'legacy-old'
    & $exe --stop --profile $profileDir
    Expect-Exit 0
    $connection = & $helper @pg -Action Start
    $external = Get-Process -Id (Get-NetTCPConnection -LocalPort $connection.Port -State Listen).OwningProcess
    Start-Test 'foreign-pg'
    Expect-Exit 1
    $status = & $helper @pg -Action Status
    if ($external.HasExited -or $status.Port -ne $connection.Port) { throw 'PostgreSQL externo afetado.' }
    'PASS interrupted bootstrap, retry, legacy refusal and boot boundary, foreign PostgreSQL'
} finally {
    if ($wrapper -and !$wrapper.HasExited) { $wrapper.Kill(); $wrapper.WaitForExit() }
    if ($connection) { & $helper @pg -Action Stop }
}
