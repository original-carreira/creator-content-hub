#Requires -Version 5.1
$ErrorActionPreference = 'Stop'
# No service starts before kernel containment. EOF also covers loss of the owner during startup.
if ([Console]::ReadLine() -ne 'CCH-START') { exit 1 }
$bundle = Split-Path -Parent $PSScriptRoot
$image = Join-Path $bundle 'CreatorContentHub'
$profileRoot = [IO.Path]::GetFullPath($env:CCH_LAUNCHER_PROFILE).TrimEnd('\')
$pgScript = Join-Path $bundle 'tools/postgres-native/instance.ps1'
$app = Join-Path $image 'CreatorContentHub.exe'
$bin = Join-Path $image 'media-tools/bin'
$env:YTDLP_PATH = Join-Path $bin 'yt-dlp.exe'
$env:WHISPER_PATH = Join-Path $image 'whisper-runtime/whisper.exe'
$ktor = Join-Path $PSScriptRoot 'runtime.conf'
$settingsPath = Join-Path $profileRoot 'config/launcher.json'
$session = Join-Path $profileRoot 'session.json'
$logs = Join-Path $profileRoot 'logs'
$sid = [Security.Principal.WindowsIdentity]::GetCurrent().User
$generation = [guid]::NewGuid().ToString('D')
$drain = Join-Path $profileRoot ("temp\drain-" + $generation)

function Write-NewJson($path, $value) {
    $temp = "$path.$PID.tmp"
    try {
        [IO.File]::WriteAllText($temp, ($value | ConvertTo-Json))
        [IO.File]::Move($temp, $path)
    } finally { if ([IO.File]::Exists($temp)) { [IO.File]::Delete($temp) } }
}

function Select-HttpPort([int]$preferred) {
    foreach ($port in @($preferred, 0)) {
        $socket = [Net.Sockets.TcpListener]::new([Net.IPAddress]::Loopback, $port)
        try {
            $socket.ExclusiveAddressUse = $true
            $socket.Start()
            return $socket.LocalEndpoint.Port
        } catch [Net.Sockets.SocketException] {
            if (!$port) { throw }
        } finally { $socket.Stop() }
    }
}

function Assert-PortSetting($value) {
    if (($value -isnot [int] -and $value -isnot [long]) -or $value -lt 0 -or $value -gt 65535) {
        throw 'Porta invalida no launcher.json (intervalo 0..65535).'
    }
}

function Wait-Ready($process, $port) {
    $deadline = [DateTime]::UtcNow.AddSeconds(60)
    while ([DateTime]::UtcNow -lt $deadline) {
        if ($process.HasExited) { throw "Backend encerrou durante a partida ($($process.ExitCode)). Consulte $logs" }
        $request = [Net.HttpWebRequest]::Create("http://127.0.0.1:$port/health/db")
        $request.Proxy = $null
        $request.Timeout = 1000
        $response = $null
        try { $response = $request.GetResponse() }
        catch [Net.WebException] { Start-Sleep -Milliseconds 250; continue }
        try {
            $reader = [IO.StreamReader]::new($response.GetResponseStream())
            try { $health = $reader.ReadToEnd() | ConvertFrom-Json } finally { $reader.Dispose() }
        } finally { $response.Dispose() }
        $listener = @(Get-NetTCPConnection -LocalPort $port -State Listen -ErrorAction SilentlyContinue)
        if ($health.status -eq 'UP' -and $listener.Count -eq 1 -and $listener[0].LocalAddress -eq '127.0.0.1') {
            $ownerId = $listener[0].OwningProcess
            if ($ownerId -eq $process.Id) { return $process }
            # The Windows jpackage stub can relaunch its own executable to host the JVM.
            $child = Get-CimInstance Win32_Process -Filter "ProcessId=$ownerId"
            if ($child.ParentProcessId -eq $process.Id -and $child.ExecutablePath -eq $app -and !$process.HasExited) {
                return [Diagnostics.Process]::GetProcessById($ownerId)
            }
        }
        throw 'A resposta HTTP ou o processo que atende a porta nao corresponde ao backend iniciado.'
    }
    throw "Tempo de inicializacao excedido. Consulte $logs"
}

$mutex = [Threading.Mutex]::new($false, "Global\CreatorContentHub.Launcher.$($sid.Value)")
$owned = $false
$profileLock = $null
$server = $null
$db = $null
$marked = $false
$ready = $false
try {
    try { $owned = $mutex.WaitOne(0) } catch [Threading.AbandonedMutexException] { $owned = $true }
    if (!$owned) { [Console]::Error.WriteLine('Launcher ja ativo para este usuario.'); exit 3 }
    if ($profileRoot.Length -le 3 -or $profileRoot.Equals($bundle, 'OrdinalIgnoreCase') -or
        $profileRoot.StartsWith($bundle + '\', 'OrdinalIgnoreCase') -or $bundle.StartsWith($profileRoot + '\', 'OrdinalIgnoreCase')) {
        throw 'O perfil deve ficar fora da distribuicao em diretorio dedicado.'
    }
    foreach ($path in $app, $ktor, $pgScript, $env:YTDLP_PATH, $env:WHISPER_PATH, (Join-Path $bin 'node.exe'),
        (Join-Path $bin 'ffmpeg.exe'), (Join-Path $bin 'ffprobe.exe'), (Join-Path $image 'runtime/bin/server/jvm.dll'),
        (Join-Path $image 'whisper-runtime/python311.dll'), (Join-Path $image 'whisper-runtime/whisper-entry.py'),
        (Join-Path $image 'whisper-runtime/models/large-v3-turbo.pt')) {
        if (![IO.File]::Exists($path)) { throw "Componente ausente: $path" }
    }
    $dir = [IO.Directory]::CreateDirectory($profileRoot)
    if ($dir.Attributes -band [IO.FileAttributes]::ReparsePoint) { throw 'O perfil nao pode ser um link.' }
    if (!(Test-Path -LiteralPath $settingsPath)) {
        if (Get-ChildItem -LiteralPath $profileRoot -Force) { throw 'Use um perfil novo ou um perfil ja inicializado.' }
        $acl = Get-Acl -LiteralPath $profileRoot
        $acl.SetAccessRuleProtection($true, $false)
        foreach ($entry in $acl.Access) { $acl.RemoveAccessRuleSpecific($entry) }
        $acl.AddAccessRule([Security.AccessControl.FileSystemAccessRule]::new($sid, 'FullControl','ContainerInherit,ObjectInherit','None','Allow'))
        Set-Acl -LiteralPath $profileRoot -AclObject $acl
        [IO.Directory]::CreateDirectory((Split-Path -Parent $settingsPath)) | Out-Null
        Write-NewJson $settingsPath ([ordered]@{version=1; httpPort=8080; postgresPort=0})
    }
    $profileLock = [IO.File]::Open((Join-Path $profileRoot 'launcher.lock'), 'OpenOrCreate', 'ReadWrite', 'None')
    [void][Reflection.Assembly]::LoadFrom((Join-Path $bundle 'CreatorContentHubLauncher.exe'))
    if (![ProcessSession]::Contains([Diagnostics.Process]::GetCurrentProcess())) { throw 'Supervisor fora do Job Object.' }
    $stopEvent = [Threading.EventWaitHandle]::OpenExisting($env:CCH_STOP_EVENT)
    if (Test-Path -LiteralPath $session) {
        $old = [IO.File]::ReadAllText($session) | ConvertFrom-Json
        $oldId = [guid]::Empty
        $legacy = (@($old.PSObject.Properties.Name | Sort-Object) -join ',') -eq 'httpPort,postgresPort,supervisorPid'
        if ($legacy) {
            # 05-A did not have kernel containment. A reboot is a provable boundary for its descendants.
            $boot = (Get-CimInstance Win32_OperatingSystem).LastBootUpTime.ToUniversalTime()
            if ([IO.File]::GetLastWriteTimeUtc($session) -ge $boot) {
                throw "Sessao 05-A desta inicializacao do Windows. Preserve o perfil e reinicie o Windows antes de reutiliza-lo."
            }
        } elseif ($old.version -ne 2 -or $old.sid -ne $sid.Value -or $old.profile -ne $profileRoot -or
            ![guid]::TryParseExact([string]$old.generation, 'D', [ref]$oldId)) {
            throw "Sessao anterior sem identidade verificavel: $session"
        }
        # The outer executable already owns the per-user job name and we hold the profile lock.
        if (!$legacy) {
            $oldDrain = Join-Path $profileRoot ("temp\drain-" + $oldId.ToString('D'))
            [IO.File]::Delete($oldDrain)
            [IO.File]::Delete("$oldDrain.ready")
        }
        [IO.File]::Delete($session)
        [Console]::Error.WriteLine("Sessao residual identificada: $oldId")
    }
    $settings = [IO.File]::ReadAllText($settingsPath) | ConvertFrom-Json
    if ($settings.version -ne 1) { throw 'Versao desconhecida do launcher.json.' }
    Assert-PortSetting $settings.httpPort
    Assert-PortSetting $settings.postgresPort
    $env:OUTPUT_DIR = Join-Path $profileRoot 'data/media'
    $env:TEMP = $env:TMP = Join-Path $profileRoot 'temp'
    foreach ($path in $logs, $env:OUTPUT_DIR, $env:TEMP) { [IO.Directory]::CreateDirectory($path) | Out-Null }
    $pg = @{PgRoot=(Join-Path $bundle 'pgsql'); InstanceRoot=(Join-Path $profileRoot 'data/postgres'); LogDirectory=$logs}
    $db = & $pgScript @pg -Action Start -PreferredPort $settings.postgresPort -AllowStoppedBinaryRelocation -RequireStopped
    $postmasterId = [int](Get-Content -LiteralPath (Join-Path $db.DataDirectory 'postmaster.pid') -TotalCount 1)
    $postmaster = [Diagnostics.Process]::GetProcessById($postmasterId)
    if (![ProcessSession]::Contains($postmaster) -or $postmaster.Path -ne (Join-Path $bundle 'pgsql\bin\postgres.exe')) {
        throw 'PostgreSQL fora da sessao.'
    }
    $port = Select-HttpPort $settings.httpPort
    $env:DB_URL = $db.JdbcUrl
    $env:DB_USER = $db.Credential.UserName
    $env:KTOR_HOST = '127.0.0.1'
    $env:Path = "$bin;$env:Path"
    $logBase = Join-Path $logs ([DateTime]::UtcNow.ToString('yyyyMMdd-HHmmssfff') + "-$PID")
    $env:CCH_LAUNCHER_DRAIN = $drain
    Write-NewJson $session ([ordered]@{version=2; generation=$generation; sid=$sid.Value; profile=$profileRoot; supervisorPid=$PID; httpPort=$port; postgresPort=$db.Port})
    $marked = $true
    try {
        $env:DB_PASSWORD = $db.Credential.GetNetworkCredential().Password
        $server = Start-Process -FilePath $app -ArgumentList @("""-config=$ktor""", "-port=$port") -WorkingDirectory $profileRoot `
            -WindowStyle Hidden -PassThru -RedirectStandardOutput "$logBase.out.log" -RedirectStandardError "$logBase.err.log"
    } finally { Remove-Item Env:DB_PASSWORD -ErrorAction SilentlyContinue }
    $backend = Wait-Ready $server $port
    if (![ProcessSession]::Contains($backend) -or ![IO.File]::Exists("$drain.ready")) {
        throw 'Backend sem suporte ao encerramento coordenado ou fora da sessao.'
    }
    $ready = $true
    [Console]::WriteLine("http://127.0.0.1:$port/")
    $nextProbe = [DateTime]::UtcNow.AddSeconds(5)
    $misses = 0
    $stopping = $false
    while (!$backend.WaitForExit(250)) {
        if ($server.HasExited -or $postmaster.HasExited) { throw 'Processo supervisionado encerrou inesperadamente.' }
        if (!$stopping -and $stopEvent.WaitOne(0)) {
            [IO.File]::WriteAllText($drain, '')
            $stopping = $true
            [Console]::Error.WriteLine('Encerramento solicitado. Aguardando o Job em curso.')
        }
        if ([DateTime]::UtcNow -ge $nextProbe) {
            $probe = [Net.HttpWebRequest]::Create("http://127.0.0.1:$port/health/db")
            $probe.Proxy = $null
            $probe.Timeout = 5000
            try {
                $response = $probe.GetResponse()
                $response.Dispose()
                $misses = 0
            } catch [Net.WebException] {
                if ($_.Exception.Response) { $_.Exception.Response.Dispose() }
                $misses++
                if ($misses -ge 3) { throw 'Tres falhas consecutivas de saude do backend/banco.' }
            }
            $nextProbe = [DateTime]::UtcNow.AddSeconds(5)
        }
    }
    if (!$server.WaitForExit(5000)) { throw 'Stub jpackage nao encerrou.' }
    if (!$stopping -or $backend.ExitCode -ne 0) { throw 'Backend encerrou sem concluir o protocolo de parada.' }
    exit 0
} catch {
    [Console]::Error.WriteLine($_.Exception.Message)
    exit 1
} finally {
    try {
        if ($server -and !$ready -and !$server.HasExited) { $server.Kill(); $server.WaitForExit() }
        if ((!$server -or $server.HasExited) -and $postmaster -and !$postmaster.HasExited -and [ProcessSession]::Contains($postmaster)) {
            & $pgScript @pg -Action Stop
            if ($marked) {
                [IO.File]::Delete($session)
                [IO.File]::Delete($drain)
                [IO.File]::Delete("$drain.ready")
            }
        }
    } finally {
        if ($profileLock) { $profileLock.Dispose() }
        if ($owned) { $mutex.ReleaseMutex() }
        $mutex.Dispose()
    }
}
