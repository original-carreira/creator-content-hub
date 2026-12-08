#Requires -Version 7.0
[CmdletBinding()]
param(
    [Parameter(Mandatory)]
    [ValidateSet('Start', 'Status', 'Stop')]
    [string]$Action,

    [Parameter(Mandatory)]
    [string]$PgRoot,

    [Parameter(Mandatory)]
    [string]$InstanceRoot
)

$ErrorActionPreference = 'Stop'
$PSNativeCommandUseErrorActionPreference = $false
if (!$IsWindows) { throw 'Esta prova de conceito requer Windows.' }

$pg = (Resolve-Path -LiteralPath $PgRoot).Path
$root = [IO.Path]::GetFullPath($InstanceRoot)
$repo = [IO.Path]::GetFullPath((Join-Path $PSScriptRoot '../..'))
$comparison = [StringComparison]::OrdinalIgnoreCase
if ($root.Equals($repo, $comparison) -or $root.StartsWith($repo + '\', $comparison)) {
    throw 'InstanceRoot deve ficar fora do repositório.'
}

$data = Join-Path $root 'data'
$statePath = Join-Path $root 'instance.json'
$pgVersion = Join-Path $data 'PG_VERSION'
$postgres = Join-Path $pg 'bin/postgres.exe'
$ctl = Join-Path $pg 'bin/pg_ctl.exe'
$initDb = Join-Path $pg 'bin/initdb.exe'
$psql = Join-Path $pg 'bin/psql.exe'
foreach ($program in $postgres, $ctl, $initDb, $psql) {
    if (!(Test-Path -LiteralPath $program -PathType Leaf)) { throw "Binário ausente: $program" }
}
$version = & $postgres --version
if ($LASTEXITCODE -ne 0 -or $version -notmatch 'PostgreSQL\) 15\.') {
    throw 'Use uma distribuição nativa PostgreSQL 15.'
}

$admin = 'cch_poc_admin'
$user = 'cch_poc_app'
$database = 'cch_native_poc'

function New-Secret {
    $bytes = [Security.Cryptography.RandomNumberGenerator]::GetBytes(32)
    ConvertTo-SecureString ([Convert]::ToHexString($bytes)) -AsPlainText -Force
}

function Write-State {
    $temp = "$statePath.new"
    $state | ConvertTo-Json | Set-Content -LiteralPath $temp -Encoding utf8NoBOM
    [IO.File]::Move($temp, $statePath, $true)
}

function Test-Running {
    & $ctl status -D $data *> $null
    return $LASTEXITCODE -eq 0
}

function Get-FreePort {
    $socket = [Net.Sockets.TcpListener]::new([Net.IPAddress]::Loopback, 0)
    try {
        $socket.Start()
        return ([Net.IPEndPoint]$socket.LocalEndpoint).Port
    } finally { $socket.Stop() }
}

function Start-Postgres {
    # A detached Windows postgres.exe can retain the caller's output pipe.
    $process = Start-Process -FilePath $ctl -WindowStyle Hidden -PassThru `
        -ArgumentList @('start', '-D', ('"{0}"' -f $data), '-l', ('"{0}"' -f (Join-Path $root 'postgres.log')),
            '-o', ('"-h 127.0.0.1 -p {0}"' -f $state.port), '-w', '-t', '15') `
        -RedirectStandardOutput (Join-Path $root 'pg_ctl.stdout.log') `
        -RedirectStandardError (Join-Path $root 'pg_ctl.stderr.log')
    $process.WaitForExit()
    return $process.ExitCode
}

function Invoke-Query {
    param([string]$Username, [string]$DatabaseName, [securestring]$Password, [string]$Sql)
    $previousPassword = $env:PGPASSWORD
    $credential = [pscredential]::new($Username, $Password)
    try {
        $env:PGPASSWORD = $credential.GetNetworkCredential().Password
        $result = $Sql | & $psql -X -qAt -w -h 127.0.0.1 -p $state.port -U $Username -d $DatabaseName -v ON_ERROR_STOP=1
        if ($LASTEXITCODE -ne 0) { throw "Consulta da instância de teste falhou (exit $LASTEXITCODE)." }
        return $result
    } finally { $env:PGPASSWORD = $previousPassword }
}

function Get-Connection {
    [pscustomobject]@{
        Version = $version
        Hostname = '127.0.0.1'
        Port = $state.port
        Database = $database
        JdbcUrl = "jdbc:postgresql://127.0.0.1:$($state.port)/$database"
        Credential = [pscredential]::new($user, $appPassword)
        DataDirectory = $data
    }
}

function Assert-Healthy {
    $health = Invoke-Query $user $database $appPassword @'
SELECT current_database() || '|' || current_user || '|' || host(inet_server_addr()) || '|' || inet_server_port();
'@
    if ($health -ne "$database|$user|127.0.0.1|$($state.port)") { throw 'Health check retornou outra instância.' }
}

if (!(Test-Path -LiteralPath $root)) {
    if ($Action -ne 'Start') { throw 'Instância ainda não inicializada.' }
    [IO.Directory]::CreateDirectory($root) | Out-Null
}

if ((Get-Item -LiteralPath $root -Force).Attributes -band [IO.FileAttributes]::ReparsePoint) {
    throw 'InstanceRoot não pode ser um ponto de reanálise.'
}
if (!(Test-Path -LiteralPath $statePath)) {
    if ($Action -ne 'Start') { throw 'Instância ainda não inicializada.' }
    if (Get-ChildItem -LiteralPath $root -Force | Where-Object Name -ne 'instance.lock') {
        throw 'Use um diretório novo para iniciar uma instância.'
    }
}
$lock = [IO.File]::Open((Join-Path $root 'instance.lock'), 'OpenOrCreate', 'ReadWrite', 'None')
try {
    if (Test-Path -LiteralPath $statePath) {
        $state = Get-Content -Raw -LiteralPath $statePath | ConvertFrom-Json -AsHashtable
        if ($state.format -ne 'cch-native-pg15-v1' -or !$root.Equals($state.root, $comparison) -or
            !$pg.Equals($state.pgRoot, $comparison)) {
            throw 'Diretório ou binários não correspondem à instância inicializada.'
        }
    } else {
        if ($Action -ne 'Start') { throw 'Instância ainda não inicializada.' }
        if (Get-ChildItem -LiteralPath $root -Force | Where-Object Name -ne 'instance.lock') {
            throw 'Use um diretório novo para iniciar uma instância.'
        }
        $sid = [Security.Principal.WindowsIdentity]::GetCurrent().User
        $acl = Get-Acl -LiteralPath $root
        $acl.SetAccessRuleProtection($true, $false)
        foreach ($entry in $acl.Access) { $acl.RemoveAccessRuleSpecific($entry) }
        $rule = [Security.AccessControl.FileSystemAccessRule]::new(
            $sid, 'FullControl', 'ContainerInherit,ObjectInherit', 'None', 'Allow'
        )
        $acl.AddAccessRule($rule)
        Set-Acl -LiteralPath $root -AclObject $acl
        $state = @{
            format = 'cch-native-pg15-v1'; root = $root; pgRoot = $pg; port = 0
            admin = (New-Secret | ConvertFrom-SecureString)
            app = (New-Secret | ConvertFrom-SecureString)
        }
        Write-State
    }

    if ($Action -eq 'Stop') {
        if ((Test-Path -LiteralPath $pgVersion) -and (Test-Running)) {
            & $ctl stop -D $data -m fast -w -t 30 | Out-Host
            if ($LASTEXITCODE -ne 0 -or (Test-Running)) { throw 'O PostgreSQL não encerrou normalmente.' }
        }
        return
    }

    $appPassword = ConvertTo-SecureString $state.app
    if ($Action -eq 'Status') {
        if (!(Test-Path -LiteralPath $pgVersion) -or !(Test-Running)) { throw 'O PostgreSQL está parado.' }
        Assert-Healthy
        return Get-Connection
    }

    $adminPassword = ConvertTo-SecureString $state.admin
    if (!(Test-Path -LiteralPath $pgVersion)) {
        $passwordFile = Join-Path $root 'init.pw'
        try {
            $adminCredential = [pscredential]::new($admin, $adminPassword)
            [IO.File]::WriteAllText($passwordFile, $adminCredential.GetNetworkCredential().Password + "`n")
            & $initDb -D $data -U $admin "--pwfile=$passwordFile" --auth=scram-sha-256 --encoding=UTF8 --no-locale | Out-Host
            if ($LASTEXITCODE -ne 0) { throw 'initdb falhou.' }
        } finally {
            if (Test-Path -LiteralPath $passwordFile) { Remove-Item -LiteralPath $passwordFile -Force }
        }
    }

    $startedHere = $false
    try {
        if (!(Test-Running)) {
            for ($attempt = 0; $attempt -lt 3; $attempt++) {
                $state.port = Get-FreePort
                Write-State
                $startExit = Start-Postgres
                if (Test-Running) { $startedHere = $true; break }
                if ($startExit -eq 0) { throw 'pg_ctl retornou sucesso, mas o PostgreSQL está parado.' }
            }
            if (!$startedHere) { throw 'O PostgreSQL não iniciou. Consulte postgres.log na instância.' }
        }

        $previousRolePassword = $env:CCH_POC_ROLE_PASSWORD
        try {
            $role = [pscredential]::new($user, $appPassword)
            $env:CCH_POC_ROLE_PASSWORD = $role.GetNetworkCredential().Password
            Invoke-Query $admin 'postgres' $adminPassword @'
\getenv role_password CCH_POC_ROLE_PASSWORD
SELECT format('CREATE ROLE cch_poc_app LOGIN PASSWORD %L', :'role_password')
WHERE NOT EXISTS (SELECT FROM pg_roles WHERE rolname = 'cch_poc_app') \gexec
SELECT 'CREATE DATABASE cch_native_poc OWNER cch_poc_app'
WHERE NOT EXISTS (SELECT FROM pg_database WHERE datname = 'cch_native_poc') \gexec
'@ | Out-Null
        } finally { $env:CCH_POC_ROLE_PASSWORD = $previousRolePassword }

        Assert-Healthy
        Get-Connection
    } catch {
        if ($startedHere) { & $ctl stop -D $data -m fast -w -t 30 | Out-Host }
        throw
    }
} finally { $lock.Dispose() }
