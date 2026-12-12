#Requires -Version 5.1
[CmdletBinding()]
param(
    [Parameter(Mandatory)]
    [ValidateSet('Start', 'Status', 'Stop')]
    [string]$Action,

    [Parameter(Mandatory)]
    [string]$PgRoot,

    [Parameter(Mandatory)]
    [string]$InstanceRoot,
    [string]$LogDirectory,
    [ValidateRange(0,65535)][int]$PreferredPort = 0,
    [switch]$AllowStoppedBinaryRelocation,
    [switch]$RequireStopped
)

$ErrorActionPreference = 'Stop'
$PSNativeCommandUseErrorActionPreference = $false
if ([Environment]::OSVersion.Platform -ne 'Win32NT') { throw 'Esta prova de conceito requer Windows.' }

$pg = (Resolve-Path -LiteralPath $PgRoot).Path
$root = [IO.Path]::GetFullPath($InstanceRoot)
$repo = [IO.Path]::GetFullPath((Join-Path $PSScriptRoot '../..'))
$comparison = [StringComparison]::OrdinalIgnoreCase
if ($root.Equals($repo, $comparison) -or $root.StartsWith($repo + '\', $comparison)) {
    throw 'InstanceRoot deve ficar fora do repositório.'
}

$data = Join-Path $root 'data'
if (!$LogDirectory) { $LogDirectory = $root }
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
    $bytes = New-Object byte[] 32
    $rng = [Security.Cryptography.RandomNumberGenerator]::Create()
    try { $rng.GetBytes($bytes) } finally { $rng.Dispose() }
    ConvertTo-SecureString ([BitConverter]::ToString($bytes).Replace('-', '')) -AsPlainText -Force
}

function Write-State {
    $temp = "$statePath.new"
    [IO.File]::WriteAllText($temp, ($state | ConvertTo-Json))
    if ([IO.File]::Exists($statePath)) {
        [IO.File]::Replace($temp, $statePath, [System.Management.Automation.Language.NullString]::Value)
    } else { [IO.File]::Move($temp, $statePath) }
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

# Managed bootstrap runs under Windows PowerShell 5.1. Publish the cluster only after
# initdb succeeds; a terminated bootstrap never becomes the profile's active data.
function Initialize-ManagedCluster([securestring]$secret) {
    $id = [guid]::NewGuid().ToString('N')
    $staging = Join-Path $root "bootstrap-$id"
    $pipeName = "CreatorContentHub-init-$id"
    if ($PSVersionTable.PSEdition -eq 'Core') {
        $pipe = [IO.Pipes.NamedPipeServerStream]::new($pipeName, 'Out', 1, 'Byte', 'Asynchronous,CurrentUserOnly')
    } else {
        $security = [IO.Pipes.PipeSecurity]::new()
        $security.AddAccessRule([IO.Pipes.PipeAccessRule]::new([Security.Principal.WindowsIdentity]::GetCurrent().User, 'FullControl', 'Allow'))
        $pipe = [IO.Pipes.NamedPipeServerStream]::new($pipeName, 'Out', 1, 'Byte', 'Asynchronous', 0, 4096, $security)
    }
    try {
        $waiting = $pipe.BeginWaitForConnection($null, $null)
        [IO.Directory]::CreateDirectory($LogDirectory) | Out-Null
        $started = Start-Process $initDb -ArgumentList @('-D', ('"{0}"' -f $staging), '-U', $admin,
            "--pwfile=\\.\pipe\$pipeName", '--auth=scram-sha-256', '--encoding=UTF8', '--no-locale') `
            -PassThru -WindowStyle Hidden -RedirectStandardOutput (Join-Path $LogDirectory 'initdb.out.log') `
            -RedirectStandardError (Join-Path $LogDirectory 'initdb.err.log')
        $init = [Diagnostics.Process]::GetProcessById($started.Id)
        $null = $init.Handle
        $until = [DateTime]::UtcNow.AddSeconds(30)
        while (!$waiting.AsyncWaitHandle.WaitOne(100)) {
            if ($init.HasExited -or [DateTime]::UtcNow -ge $until) { throw 'initdb nao abriu o canal privado.' }
        }
        $pipe.EndWaitForConnection($waiting)
        $writer = [IO.StreamWriter]::new($pipe, [Text.UTF8Encoding]::new($false))
        try { $writer.WriteLine(([pscredential]::new($admin, $secret)).GetNetworkCredential().Password) }
        finally { $writer.Dispose() }
        $init.WaitForExit()
        if ($init.ExitCode -ne 0) { throw 'Falha no bootstrap gerenciado. Consulte initdb.err.log.' }
        [IO.Directory]::Move($staging, $data)
    } finally { $pipe.Dispose() }
}

function Start-Postgres {
    # A detached Windows postgres.exe can retain the caller's output pipe.
    $process = Start-Process -FilePath $ctl -WindowStyle Hidden -PassThru `
        -ArgumentList @('start', '-D', ('"{0}"' -f $data), '-l', ('"{0}"' -f (Join-Path $LogDirectory 'postgres.log')),
            '-o', ('"-h 127.0.0.1 -p {0}"' -f $state.port), '-w', '-t', '15') `
        -RedirectStandardOutput (Join-Path $LogDirectory 'pg_ctl.stdout.log') `
        -RedirectStandardError (Join-Path $LogDirectory 'pg_ctl.stderr.log')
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
        $state = Get-Content -Raw -Encoding UTF8 -LiteralPath $statePath | ConvertFrom-Json
        if ($state.format -ne 'cch-native-pg15-v1' -or !$root.Equals($state.root, $comparison)) {
            throw 'Diretório ou binários não correspondem à instância inicializada.'
        }
        if (!$pg.Equals($state.pgRoot, $comparison)) {
            if (!$AllowStoppedBinaryRelocation -or $Action -ne 'Start' -or (Test-Running)) {
                throw 'O caminho dos binarios PostgreSQL mudou.'
            }
            $state.pgRoot = $pg
            Write-State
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
    if ($RequireStopped -and (Test-Path -LiteralPath $pgVersion) -and (Test-Running)) {
        throw 'O perfil ja possui um servidor PostgreSQL ativo. Inicio recusado.'
    }
    if ($RequireStopped -and !(Test-Path -LiteralPath $data)) {
        Initialize-ManagedCluster $adminPassword
    } elseif ($RequireStopped -and !(Test-Path -LiteralPath $pgVersion)) {
        throw 'Diretorio de dados existente sem PG_VERSION. Conteudo preservado.'
    } elseif (!(Test-Path -LiteralPath $pgVersion)) {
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
            [IO.Directory]::CreateDirectory($LogDirectory) | Out-Null
            for ($attempt = 0; $attempt -lt 3; $attempt++) {
                $state.port = if ($attempt -eq 0 -and $PreferredPort) { $PreferredPort } else { Get-FreePort }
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
