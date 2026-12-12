#Requires -Version 5.1
[CmdletBinding()]
param([Parameter(Mandatory)][string]$FirstDistribution,
      [Parameter(Mandatory)][string]$SecondDistribution,
      [Parameter(Mandatory)][string]$TestRoot)

$ErrorActionPreference = 'Stop'
$first = (Resolve-Path -LiteralPath $FirstDistribution).Path
$second = (Resolve-Path -LiteralPath $SecondDistribution).Path
if ($first -eq $second -or (Test-Path -LiteralPath $TestRoot)) { throw 'Use duas montagens e um diretorio de ensaio novo.' }
$run = [IO.Directory]::CreateDirectory($TestRoot).FullName
$profileDir = Join-Path $run 'Perfil de teste'
$settings = Join-Path $profileDir 'config/launcher.json'
$state = Join-Path $profileDir 'data/postgres/instance.json'
$jobId = 'launcher-' + [Guid]::NewGuid().ToString('N')

function Start-TestLauncher($dist, $label, $profilePath) {
    $exe = Join-Path $dist 'CreatorContentHubLauncher.exe'
    Start-Process -FilePath $exe -ArgumentList @('--profile', ('"{0}"' -f $profilePath)) -WorkingDirectory $run `
        -WindowStyle Hidden -PassThru -RedirectStandardOutput "$run/$label.stdout" -RedirectStandardError "$run/$label.stderr"
}
function Start-Checked($dist, $label) {
    $wrapper = Start-TestLauncher $dist $label $profileDir
    $until = [DateTime]::UtcNow.AddSeconds(90)
    while ([DateTime]::UtcNow -lt $until -and !$wrapper.HasExited) {
        $url = Get-Content -LiteralPath "$run/$label.stdout" | Where-Object { $_ -match '^http://127\.0\.0\.1:\d+/$' } | Select-Object -Last 1
        if ($url) {
            $port = ([uri]$url).Port
            $dbPort = ([IO.File]::ReadAllText($state) | ConvertFrom-Json).port
            $listener = Get-NetTCPConnection -LocalPort $port -State Listen
            $postgres = Get-NetTCPConnection -LocalPort $dbPort -State Listen
            $backend = Get-Process -Id $listener.OwningProcess
            if ($listener.LocalAddress -ne '127.0.0.1' -or $postgres.LocalAddress -ne '127.0.0.1' -or
                $backend.Path -ne (Join-Path $dist 'CreatorContentHub\CreatorContentHub.exe') -or
                (Get-Process -Id $postgres.OwningProcess).Path -ne (Join-Path $dist 'pgsql\bin\postgres.exe')) { throw 'Listener inesperado.' }
            if ((Invoke-RestMethod ($url + 'health/db')).status -ne 'UP' -or
                (Invoke-WebRequest $url -UseBasicParsing).StatusCode -ne 200) { throw 'API ou Home indisponivel.' }
            return @{Wrapper=$wrapper; Backend=$backend; Url=$url; Http=$port; Pg=$dbPort}
        }
        Start-Sleep -Milliseconds 250
    }
    throw "Partida falhou. Consulte $run/$label.stderr"
}
function End-IdleTest($active) {
    # Only the verified idle fixture backend is terminated to model application exit.
    if (!$active.Backend.HasExited) { $active.Backend.Kill(); $active.Backend.WaitForExit() }
    if (!$active.Wrapper.WaitForExit(30000) -or (Test-Path "$profileDir/session.json") -or
        (Test-Path "$profileDir/data/postgres/data/postmaster.pid")) { throw 'Sessao de teste ainda em uso.' }
}
function Occupy-Port {
    $socket = [Net.Sockets.TcpListener]::new([Net.IPAddress]::Loopback, 0)
    $socket.ExclusiveAddressUse = $true
    $socket.Start()
    return $socket
}

# The test is intended to run in its own PowerShell process.
$env:Path = "$env:SystemRoot\System32;$env:SystemRoot"
$env:JAVA_HOME = $env:PYTHONHOME = 'Z:\inexistente'
$env:JAVA_TOOL_OPTIONS = '-XX:Invalid05ATestOption'
$env:DB_URL = 'jdbc:postgresql://127.0.0.1:1/invalid'
$env:KTOR_HOST = '0.0.0.0'
$active = $null
$http = $pg = $null
try {
    $active = Start-Checked $first 'first'
    $other = Join-Path $run 'Outro perfil'
    $dupInfo = [Diagnostics.ProcessStartInfo]::new((Join-Path $second 'CreatorContentHubLauncher.exe'), ('--profile "{0}"' -f $other))
    $dupInfo.UseShellExecute = $false
    $dupInfo.CreateNoWindow = $true
    $dup = [Diagnostics.Process]::Start($dupInfo)
    if (!$dup.WaitForExit(8000) -or $dup.ExitCode -ne 3 -or (Test-Path $other)) { throw 'Instancia duplicada.' }
    $before = [IO.File]::ReadAllText($state) | ConvertFrom-Json
    $connection = & (Join-Path $first 'tools/postgres-native/instance.ps1') -Action Status -PgRoot (Join-Path $first 'pgsql') -InstanceRoot "$profileDir/data/postgres"
    $env:PGPASSWORD = $connection.Credential.GetNetworkCredential().Password
    try {
        $sql = "INSERT INTO jobs(job_id,status,stage,created_at,started_at,title) VALUES ('$jobId','DONE','DONE',1,1,'Launcher 05-A');"
        & (Join-Path $first 'pgsql/bin/psql.exe') -X -q -w -v ON_ERROR_STOP=1 -h 127.0.0.1 -p $active.Pg -U $connection.Credential.UserName -d $connection.Database -c $sql
        if ($LASTEXITCODE) { throw 'Falha ao criar o registro descartavel.' }
    } finally { Remove-Item Env:PGPASSWORD -ErrorAction SilentlyContinue }
    End-IdleTest $active
    $active = $null
    foreach ($file in @(Get-Item $settings,$state) + @(Get-ChildItem "$profileDir/logs" -File)) {
        if ([IO.File]::ReadAllText($file.FullName).Contains($connection.Credential.GetNetworkCredential().Password)) {
            throw 'Credencial exposta em arquivo.'
        }
    }
    $http = Occupy-Port
    $pg = Occupy-Port
    $preferredHttp = $http.LocalEndpoint.Port
    $preferredPg = $pg.LocalEndpoint.Port
    [IO.File]::WriteAllText($settings, (@{version=1; httpPort=$preferredHttp; postgresPort=$preferredPg} | ConvertTo-Json))
    $expectedHash = (Get-FileHash -LiteralPath $settings).Hash
    foreach ($cycle in 'busy', 'free') {
        if ($cycle -eq 'free') { $http.Stop(); $pg.Stop() }
        $active = Start-Checked $second $cycle
        if (($active.Http -eq $preferredHttp) -ne ($cycle -eq 'free') -or
            ($active.Pg -eq $preferredPg) -ne ($cycle -eq 'free')) { throw 'Politica de portas divergente.' }
        $jobs = Invoke-RestMethod ($active.Url + 'jobs?limit=10')
        if (!(($jobs | ConvertTo-Json -Depth 10).Contains($jobId))) { throw 'Job persistido ausente na API.' }
        $after = [IO.File]::ReadAllText($state) | ConvertFrom-Json
        if ($after.app -ne $before.app -or $after.admin -ne $before.admin -or
            (Get-FileHash -LiteralPath $settings).Hash -ne $expectedHash) { throw 'Perfil alterado.' }
        "$cycle HTTP=$($active.Http) PostgreSQL=$($active.Pg) Job=$jobId"
        End-IdleTest $active
        $active = $null
    }
} finally {
    if ($active) { End-IdleTest $active }
    if ($http) { $http.Stop() }
    if ($pg) { $pg.Stop() }
}
