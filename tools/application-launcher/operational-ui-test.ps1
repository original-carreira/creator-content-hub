# Loaded by validate-lifecycle.ps1 -Operational in an interactive Windows session.
function Test-OperationalInterface {
    Add-Type -AssemblyName UIAutomationClient, UIAutomationTypes
    Add-Type -TypeDefinition @'
using System;
using System.Runtime.InteropServices;
public static class LauncherUiTest {
    [DllImport("user32.dll", SetLastError=true)]
    public static extern bool PostMessage(IntPtr hwnd, uint msg, IntPtr w, IntPtr l);
}
'@
    function Find-LauncherControl($property, $value) {
        $pidCondition = [Windows.Automation.PropertyCondition]::new([Windows.Automation.AutomationElement]::ProcessIdProperty, $launcher.Id)
        $match = [Windows.Automation.PropertyCondition]::new($property, $value)
        $windows = [Windows.Automation.AutomationElement]::RootElement.FindAll('Children', $pidCondition)
        foreach ($window in $windows) {
            $control = $window.FindFirst('Descendants', $match)
            if ($control) { return $control }
        }
    }
    function Click-Control($property, $value) {
        $control = Await "controle $value" 5 { Find-LauncherControl $property $value }
        $hwnd = [IntPtr]$control.Current.NativeWindowHandle
        if (!$control.Current.IsEnabled -or $control.Current.ProcessId -ne $launcher.Id -or $hwnd -eq [IntPtr]::Zero) {
            throw "Controle inacessivel: $value"
        }
        # Native BM_CLICK, posted only to a button of this test's launcher.
        if (![LauncherUiTest]::PostMessage($hwnd, 0x00F5, [IntPtr]::Zero, [IntPtr]::Zero)) { throw "Clique falhou: $value" }
    }
    $name = [Windows.Automation.AutomationElement]::NameProperty
    $automationId = [Windows.Automation.AutomationElement]::AutomationIdProperty
    $null = Await 'janela pronta' 8 { Find-LauncherControl $name "Em execução em $base" }
    $browser = Await 'conexao HTTP do navegador padrao' 12 {
        foreach ($socket in @(Get-NetTCPConnection -State Established -RemotePort ([uri]$base).Port -ErrorAction SilentlyContinue)) {
            $client = Get-Process -Id $socket.OwningProcess -ErrorAction SilentlyContinue
            if ($client.ProcessName -in 'msedge','chrome','firefox','brave','opera','vivaldi') { return $client }
        }
    }
    Record @{action='desktop-ready'; url=$base; browser=$browser.ProcessName; pid=$browser.Id}
    $launcher.Refresh()
    if (![LauncherUiTest]::PostMessage($launcher.MainWindowHandle, 0x0010, [IntPtr]::Zero, [IntPtr]::Zero)) { throw 'Falha ao recolher janela.' }
    $null = Await 'janela recolhida' 4 { $launcher.Refresh(); $launcher.MainWindowHandle -eq [IntPtr]::Zero }
    if ($launcher.WaitForExit(500)) { throw 'Recolher a janela encerrou a sessao.' }
    $reopen = Start-Process $exe -ArgumentList @('--desktop','--profile',('"{0}"' -f $profileDir)) -PassThru -WindowStyle Normal
    if (!$reopen.WaitForExit(8000)) { throw 'Segunda instancia nao retornou.' }
    $null = Await 'controles restaurados' 5 { Find-LauncherControl $name "Em execução em $base" }
    $id = Submit
    $mediaProcess = Whisper $id
    if ((QueueState $id) -ne 'PROCESSING|PROCESSING|1|1') { throw 'Job de ensaio inesperado.' }
    Click-Control $name 'Aguardar e encerrar'
    $null = Await 'estado de drenagem' 5 { Find-LauncherControl $name 'Aguardando a conclusão da tentativa em curso para encerrar.' }
    Click-Control $name 'Encerrar agora…'
    Click-Control $automationId '7' # IDNO
    if ($mediaProcess.HasExited) { throw 'Whisper encerrou antes da confirmacao.' }
    Click-Control $name 'Encerrar agora…'
    Click-Control $automationId '6' # IDYES
    Verify-Exit @($launcher,$backend,$postgres,$mediaProcess)
    if ($launcher.ExitCode -ne 4) { throw "Saida imediata inesperada: $($launcher.ExitCode)" }
    Record @{action='immediate-confirmed'; job=$id; originalWhisper=$mediaProcess.Id; exit=4}
    Boot
    Verify-Done $id 2
    Stop-Normally
    Verify-Exit @($launcher,$backend,$postgres)
    if ($launcher.ExitCode -ne 0 -or (Test-Path "$profileDir/session.json")) { throw 'Falha ao encerrar depois da recuperacao.' }
    $invalid = Join-Path $run 'Perfil com configuracao invalida'
    [void][IO.Directory]::CreateDirectory("$invalid/config")
    [IO.File]::WriteAllText("$invalid/config/launcher.json", '{"version":1,"httpPort":70000,"postgresPort":0}')
    # Exercise the same Open verb as Explorer, without a mode flag or redirected handles.
    $failed = Start-Process $exe -Verb Open -ArgumentList @('--profile',('"{0}"' -f $invalid)) -WindowStyle Normal -PassThru
    $script:launcher = [Diagnostics.Process]::GetProcessById($failed.Id)
    $null = $launcher.Handle
    $null = Await 'falha de inicializacao visivel' 12 { Find-LauncherControl $name 'Falha na execução.' }
    Click-Control $name 'OK'
    Verify-Exit @($launcher)
    if ($launcher.ExitCode -ne 1) { throw 'Falha nao sinalizada.' }
    'PASS desktop readiness, browser, controls, immediate stop, recovery and startup failure'
}
