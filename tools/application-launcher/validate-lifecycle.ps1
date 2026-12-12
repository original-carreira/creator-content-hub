#Requires -Version 7.0
[CmdletBinding()]
param([Parameter(Mandatory)][string]$DistributionRoot,
      [Parameter(Mandatory)][string]$Media,
      [Parameter(Mandatory)][string]$TestRoot, [switch]$MediaOnly, [switch]$Operational)

$ErrorActionPreference = 'Stop'
$dist = (Resolve-Path -LiteralPath $DistributionRoot).Path
$inputFile = Get-Item -LiteralPath $Media
if (Test-Path -LiteralPath $TestRoot) { throw 'Use um diretorio de teste novo.' }
$run = [IO.Directory]::CreateDirectory($TestRoot).FullName
$profileDir = Join-Path $run 'Perfil isolado'
$exe = Join-Path $dist 'CreatorContentHubLauncher.exe'
[void][Reflection.Assembly]::LoadFrom($exe)
$backendExe = Join-Path $dist 'CreatorContentHub\CreatorContentHub.exe'
$postgresExe = Join-Path $dist 'pgsql\bin\postgres.exe'
$pgArgs = @{PgRoot=(Join-Path $dist 'pgsql'); InstanceRoot=(Join-Path $profileDir 'data/postgres')}
$iteration = 0

function Record($value) {
    $value | ConvertTo-Json -Compress | Add-Content -LiteralPath "$run/events.jsonl"
}
function Await($description, [int]$seconds, [scriptblock]$check) {
    $deadline = [DateTime]::UtcNow.AddSeconds($seconds)
    do {
        $result = & $check
        if ($result) { return $result }
        Start-Sleep -Milliseconds 250
    } while ([DateTime]::UtcNow -lt $deadline)
    throw "Tempo excedido: $description"
}
function Boot([switch]$Desktop) {
    $script:iteration++
    $out = "$run/$iteration.out"
    $err = "$run/$iteration.err"
    $argsList = @('--profile', ('"{0}"' -f $profileDir))
    $style = 'Hidden'
    if ($Desktop) { $argsList = @('--desktop') + $argsList; $style = 'Normal' }
    $started = Start-Process $exe -ArgumentList $argsList -PassThru -WindowStyle $style -RedirectStandardOutput $out -RedirectStandardError $err
    $script:launcher = [Diagnostics.Process]::GetProcessById($started.Id)
    $null = $launcher.Handle
    $script:base = Await 'partida' 90 {
        if ($launcher.HasExited) { throw ([IO.File]::ReadAllText($err)) }
        Get-Content -LiteralPath $out | Where-Object { $_ -match '^http://127\.0\.0\.1:\d+/$' } | Select-Object -Last 1
    }
    $script:backend = Get-Process -Id (Get-NetTCPConnection -LocalPort ([uri]$base).Port -State Listen).OwningProcess
    $script:connection = & (Join-Path $dist 'tools/postgres-native/instance.ps1') @pgArgs -Action Status
    $script:postgres = Get-Process -Id (Get-NetTCPConnection -LocalPort $connection.Port -State Listen).OwningProcess
    if ($backend.Path -ne $backendExe -or $postgres.Path -ne $postgresExe -or
        ![ProcessSession]::Contains($backend) -or ![ProcessSession]::Contains($postgres) -or [ProcessSession]::Contains($sentinel)) {
        throw 'Identidade dos processos divergente.'
    }
}
function Submit {
    (Invoke-RestMethod ($base + 'ingest/local') -Method Post -Form @{file=$inputFile}).data.jobId
}
function Query([string]$sql) {
    $env:PGPASSWORD = $connection.Credential.GetNetworkCredential().Password
    try {
        $row = & (Join-Path $dist 'pgsql/bin/psql.exe') -X -w -qAt -h 127.0.0.1 -p $connection.Port -U $connection.Credential.UserName -d $connection.Database -c $sql
        if ($LASTEXITCODE) { throw 'Falha na consulta de teste.' }
        return $row
    } finally { Remove-Item Env:PGPASSWORD }
}
function QueueState([guid]$id) {
    Query "SELECT j.status,q.status,q.attempts,count(*) OVER () FROM jobs j JOIN job_queue q USING(job_id) WHERE j.job_id='$id'"
}
function Whisper([guid]$id) {
    Await "Whisper do Job $id" 90 {
        foreach ($child in Get-CimInstance Win32_Process -Filter "ParentProcessId=$($backend.Id) AND Name='whisper.exe'") {
            if ($child.CommandLine -like "*$id*" -and $child.ExecutablePath -eq (Join-Path $dist 'CreatorContentHub\whisper-runtime\whisper.exe')) {
                $proc = Get-Process -Id $child.ProcessId
                if ([ProcessSession]::Contains($proc)) { return $proc }
            }
        }
    }
}
function Stop-Normally {
    & $exe --stop --profile $profileDir
    if ($LASTEXITCODE) { throw 'Falha ao solicitar drenagem.' }
}
function Verify-Done([guid]$id, $attempts) {
    Await "conclusao de $id" 240 {
        (Invoke-RestMethod ($base + "jobs/$id")).data.status -eq 'DONE'
    } | Out-Null
    $state = Await 'fila final' 10 { $row = QueueState $id; if ($row -eq "DONE|COMPLETED|$attempts|1") { $row } }
    $segments = (Invoke-RestMethod ($base + "jobs/$id/transcript")).data.segments
    if (!$segments.Count) { throw 'Transcricao ausente.' }
    Record @{job=$id; sql=$state; segments=$segments.Count}
}
function Verify-Exit($processes) {
    foreach ($proc in $processes) {
        if (!$proc.WaitForExit(120000)) { throw "Processo do ensaio permaneceu ativo: $($proc.Id)" }
    }
    if ($sentinel.HasExited) { throw 'Processo externo encerrado.' }
}

function Test-MediaFailure {
    $id = Submit
    $mediaProcess = Whisper $id
    $lockCount = Query 'SELECT count(*) FROM pg_locks WHERE locktype=''advisory'' AND granted AND classid=(734921806214::bigint >> 32)::oid AND objid=(734921806214::bigint & 4294967295)::oid'
    if ($lockCount -ne '1') { throw 'Lock global ausente ou duplicado.' }
    $mediaProcess.Kill()
    Verify-Exit @($mediaProcess)
    Verify-Done $id 2
    Record @{failure='whisper'; job=$id; lockOwners=$lockCount; backend=$backend.Id}
    $id = Submit
    $mediaProcess = Whisper $id
    $canceled = (Invoke-RestMethod ($base + "jobs/$id/cancel") -Method Post).data
    if ($canceled.status -ne 'CANCELED') { throw 'Cancelamento nao confirmado.' }
    Verify-Exit @($mediaProcess)
    Await 'persistencia do cancelamento' 15 { (QueueState $id) -eq 'CANCELED|COMPLETED|1|1' } | Out-Null
    Stop-Normally
    Verify-Exit @($launcher,$backend,$postgres)
    Boot
    if ((QueueState $id) -ne 'CANCELED|COMPLETED|1|1') { throw 'Cancelamento perdido no reinicio.' }
    $resumed = (Invoke-RestMethod ($base + "jobs/$id/resume") -Method Post).data
    if (!$resumed.resumed) { throw 'Retomada explicita recusada.' }
    Verify-Done $id 1
    Record @{action='cancel-restart-explicit-resume'; job=$id}
}

# An unrelated FFmpeg from the same distribution remains alive throughout fault injection.
$sentinel = Start-Process (Join-Path $dist 'CreatorContentHub/media-tools/bin/ffmpeg.exe') -ArgumentList '-nostdin -hide_banner -loglevel error -re -f lavfi -i anullsrc -f null NUL' -WindowStyle Hidden -PassThru
try {
    Boot -Desktop:$Operational
    if ($Operational) {
        . (Join-Path $PSScriptRoot 'operational-ui-test.ps1')
        Test-OperationalInterface
        return
    }
    if ($MediaOnly) {
        Test-MediaFailure
        Stop-Normally
        Verify-Exit @($launcher,$backend,$postgres)
        if ($launcher.ExitCode -ne 0) { throw 'Parada final falhou.' }
        'PASS Whisper failure, global lock, cancel/restart/resume, external FFmpeg'
        return
    }
    $id = Submit
    $mediaProcess = Whisper $id
    $pending = Submit
    Stop-Normally
    Verify-Exit @($launcher,$backend,$postgres,$mediaProcess)
    if ($launcher.ExitCode -ne 0) { throw 'Falha na parada normal.' }
    Boot
    Verify-Done $id 1
    # The second job was left for this boot. Its first attempt is now executing.
    $id = $pending
    foreach ($failure in 'backend','postgres','launcher','supervisor') {
        $mediaProcess = Whisper $id
        $row = QueueState $id
        if ($row -ne 'PROCESSING|PROCESSING|1|1') { throw "Fila inicial inesperada: $row" }
        $supervisorId = (Get-Content -Raw -LiteralPath "$profileDir/session.json" | ConvertFrom-Json).supervisorPid
        $supervisor = Get-Process -Id $supervisorId
        if (![ProcessSession]::Contains($supervisor)) { throw 'Supervisor nao pertence ao ensaio.' }
        $target = @{backend=$backend; postgres=$postgres; launcher=$launcher; supervisor=$supervisor}[$failure]
        Record @{failure=$failure; target=$target.Id; whisper=$mediaProcess.Id; job=$id; before=$row}
        $target.Kill()
        Verify-Exit @($launcher,$supervisor,$backend,$postgres,$mediaProcess)
        Boot
        Verify-Done $id 2
        if ($failure -ne 'supervisor') { $id = Submit }
    }
    Stop-Normally
    Verify-Exit @($launcher,$backend,$postgres)
    if ($launcher.ExitCode -ne 0 -or (Test-Path -LiteralPath "$profileDir/session.json")) { throw 'Sessao nao encerrada.' }
    'PASS drain, backend, postgres, launcher, supervisor; unrelated FFmpeg survived'
} finally {
    if ($launcher -and !$launcher.HasExited) { $launcher.Kill(); $launcher.WaitForExit() }
    if (!$sentinel.HasExited) { $sentinel.Kill(); $sentinel.WaitForExit() }
}
