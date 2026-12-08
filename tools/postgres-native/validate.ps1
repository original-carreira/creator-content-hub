#Requires -Version 7.0
[CmdletBinding()]
param(
    [Parameter(Mandatory)] [string]$PgRoot,
    [Parameter(Mandatory)] [string]$InstanceRoot,
    [Parameter(Mandatory)] [string]$JavaHome,
    [Parameter(Mandatory)] [string]$Gradle
)

$ErrorActionPreference = 'Stop'
$PSNativeCommandUseErrorActionPreference = $true
$repo = (Resolve-Path (Join-Path $PSScriptRoot '../..')).Path
$root = [IO.Path]::GetFullPath($InstanceRoot)
if (Test-Path -LiteralPath $root) { throw 'Use um InstanceRoot novo para validar migrations em banco vazio.' }
$java = (Resolve-Path -LiteralPath (Join-Path $JavaHome 'bin/java.exe')).Path
$Gradle = (Resolve-Path -LiteralPath $Gradle).Path
$PgRoot = (Resolve-Path -LiteralPath $PgRoot).Path
$instance = Join-Path $PSScriptRoot 'instance.ps1'
$variables = 'JAVA_HOME', 'DB_URL', 'DB_USER', 'DB_PASSWORD', 'OUTPUT_DIR', 'KTOR_HOST',
    'CCH_TEST_DATABASE_URL', 'CCH_TEST_DATABASE_USER', 'CCH_TEST_DATABASE_PASSWORD', 'PGPASSWORD'
$saved = @{}
foreach ($variable in $variables) { $saved[$variable] = [Environment]::GetEnvironmentVariable($variable, 'Process') }

function Query {
    param([string]$Sql)
    $previous = $env:PGPASSWORD
    try {
        $env:PGPASSWORD = $connection.Credential.GetNetworkCredential().Password
        $Sql | & (Join-Path $PgRoot 'bin/psql.exe') -X -qAt -w -h 127.0.0.1 -p $connection.Port `
            -U $connection.Credential.UserName -d $connection.Database -v ON_ERROR_STOP=1
    } finally { $env:PGPASSWORD = $previous }
}

function Set-ConnectionEnvironment {
    $env:DB_URL = $connection.JdbcUrl
    $env:DB_USER = $connection.Credential.UserName
    $env:DB_PASSWORD = $connection.Credential.GetNetworkCredential().Password
    $env:CCH_TEST_DATABASE_URL = $env:DB_URL
    $env:CCH_TEST_DATABASE_USER = $env:DB_USER
    $env:CCH_TEST_DATABASE_PASSWORD = $env:DB_PASSWORD
}

function Get-HttpPort {
    $socket = [Net.Sockets.TcpListener]::new([Net.IPAddress]::Loopback, 0)
    try {
        $socket.Start()
        ([Net.IPEndPoint]$socket.LocalEndpoint).Port
    } finally { $socket.Stop() }
}

function Start-Backend {
    param([string]$LogName)
    $port = Get-HttpPort
    $stderr = Join-Path $root "$LogName.stderr.log"
    $process = Start-Process -FilePath $java -WorkingDirectory $snapshot -WindowStyle Hidden -PassThru `
        -ArgumentList @('-cp', ('"{0}"' -f $classpath), 'com.creatorcontenthub.ApplicationKt',
            ('-config="{0}"' -f $config), "-port=$port") `
        -RedirectStandardOutput (Join-Path $root "$LogName.stdout.log") -RedirectStandardError $stderr
    $healthy = $false
    try {
        for ($attempt = 0; $attempt -lt 45; $attempt++) {
            if ($process.HasExited) { break }
            try {
                $response = Invoke-RestMethod "http://127.0.0.1:$port/jobs?limit=1" -TimeoutSec 2
                if ($response.success -eq $true) { $healthy = $true; return $process }
            } catch { Start-Sleep -Milliseconds 500 }
        }
        throw "Backend de teste não respondeu. Consulte $stderr."
    } finally {
        if (!$healthy -and !$process.HasExited) { Stop-Process -Id $process.Id }
    }
}

function Stop-Backend {
    if ($backendProcess -and !$backendProcess.HasExited) {
        Stop-Process -Id $backendProcess.Id
        $backendProcess.WaitForExit()
    }
}

$backendProcess = $null
try {
    $connection = & $instance -Action Start -PgRoot $PgRoot -InstanceRoot $root
    $connection = & $instance -Action Status -PgRoot $PgRoot -InstanceRoot $root
    $firstPort = $connection.Port
    if ((Query 'SHOW listen_addresses;') -ne '127.0.0.1') { throw 'PostgreSQL fora do loopback.' }
    if ((Query "SELECT count(*) FROM pg_class WHERE relname = 'flyway_schema_history';") -ne '0') {
        throw 'O banco de teste já possui histórico de migrations.'
    }
    $env:JAVA_HOME = $JavaHome
    $env:KTOR_HOST = '127.0.0.1'
    $env:OUTPUT_DIR = Join-Path $root 'media-output'
    Set-ConnectionEnvironment

    $snapshot = Join-Path $root 'snapshot'
    $zip = Join-Path $root 'snapshot.zip'
    & git -C $repo archive --format=zip -o $zip HEAD backend
    Expand-Archive -LiteralPath $zip -DestinationPath $snapshot
    $backend = Join-Path $snapshot 'backend'
    & $Gradle -p $backend installDist --offline --console=plain --no-daemon
    $classpath = Join-Path $backend 'build/install/creator-content-hub/lib/*'
    $config = Join-Path $root 'application-poc.conf'
    $originalConfig = Get-Content -Raw (Join-Path $backend 'src/main/resources/application.conf')
    ($originalConfig + @'

database.user = ${DB_USER}
database.password = ${DB_PASSWORD}
'@) | Set-Content -LiteralPath $config -Encoding utf8NoBOM

    $backendProcess = Start-Backend 'backend-first'
    $migrations = @(Query 'SELECT version FROM flyway_schema_history WHERE success ORDER BY installed_rank;')
    if (($migrations -join ',') -ne ((1..10) -join ',')) { throw "Histórico inesperado: $migrations" }
    Query @'
INSERT INTO jobs (job_id, status, stage, created_at, started_at, finished_at, title)
VALUES ('native-poc-persistence', 'CANCELED', 'CREATED', 1, 1, 1, 'Persistência nativa');
'@ | Out-Null

    Stop-Backend
    & $instance -Action Stop -PgRoot $PgRoot -InstanceRoot $root
    $connection = & $instance -Action Start -PgRoot $PgRoot -InstanceRoot $root
    Set-ConnectionEnvironment
    if ((Query "SELECT count(*) FROM jobs WHERE job_id = 'native-poc-persistence';") -ne '1') {
        throw 'O registro de teste não persistiu após o restart.'
    }
    $backendProcess = Start-Backend 'backend-restart'
    if ((@(Query 'SELECT version FROM flyway_schema_history WHERE success ORDER BY installed_rank;') -join ',') -ne ($migrations -join ',')) {
        throw 'O histórico das migrations mudou após o restart.'
    }
    Stop-Backend

    & $Gradle -p $backend test --offline --console=plain --no-daemon
    $reports = Get-ChildItem (Join-Path $backend 'build/test-results/test') -Filter 'TEST-*.xml' |
        ForEach-Object { ([xml](Get-Content -Raw $_.FullName)).testsuite }
    $totals = @{}
    foreach ($key in 'tests', 'failures', 'errors', 'skipped') {
        $totals[$key] = ($reports | ForEach-Object {[int]$_.$key} | Measure-Object -Sum).Sum
    }
    if ($totals.tests -ne 18 -or $totals.failures -or $totals.errors -or $totals.skipped) {
        throw "Totais Gradle inesperados: $($totals | ConvertTo-Json -Compress)"
    }
    $tap = & node --test --test-reporter=tap (Join-Path $backend 'src/test/js/frontendSecurity.test.cjs')
    $tap | Write-Output
    foreach ($expected in '# tests 5', '# pass 5', '# fail 0', '# cancelled 0', '# skipped 0', '# todo 0') {
        if ($tap -notcontains $expected) { throw "Totais Node inesperados: $expected" }
    }
    [pscustomobject]@{
        PostgreSQL = $connection.Version
        FirstPort = $firstPort
        RestartPort = $connection.Port
        FlywayVersions = $migrations -join ','
        RestoredTestRow = $true
        BackendHealthChecks = 2
        GradlePassed = 18
        NodePassed = 5
    } | Format-List
} finally {
    try {
        Stop-Backend
        if (Test-Path -LiteralPath (Join-Path $root 'instance.json')) {
            & $instance -Action Stop -PgRoot $PgRoot -InstanceRoot $root
        }
    } finally {
        foreach ($variable in $variables) {
            [Environment]::SetEnvironmentVariable($variable, $saved[$variable], 'Process')
        }
    }
}
