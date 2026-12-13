#ifndef Distribution
  #error Use build.ps1 para preparar a distribuicao.
#endif
#define Product "Creator Content Hub"
#define Launcher "CreatorContentHubLauncher.exe"
#define InstallRoot "{localappdata}\Programs\CreatorContentHub"

[Setup]
AppId={{9650D317-49CE-4D06-85CD-C05AC04528DA}
AppName={#Product}
AppVersion=1.57.0
VersionInfoVersion=1.57.0.0
VersionInfoProductName={#Product}
DefaultDirName={#InstallRoot}
PrivilegesRequired=lowest
ArchitecturesAllowed=x64os
ArchitecturesInstallIn64BitMode=x64os
MinVersion=10.0.14393
DisableDirPage=yes
DisableProgramGroupPage=yes
UsePreviousAppDir=no
UsePreviousTasks=yes
WizardStyle=modern
SetupIconFile=..\..\backend\src\main\resources\frontend\favicon.ico
UninstallDisplayIcon={app}\{#Launcher}
OutputBaseFilename=CreatorContentHub-Setup-v1.57.0-x64
Compression=lzma2/fast
SolidCompression=yes
DiskSpanning=no
CloseApplications=no
RestartApplications=no
AllowCancelDuringInstall=no

[Languages]
Name: "brazilianportuguese"; MessagesFile: "compiler:Languages\BrazilianPortuguese.isl"

[Tasks]
Name: "desktopicon"; Description: "{cm:CreateDesktopIcon}"; GroupDescription: "{cm:AdditionalIcons}"; Flags: unchecked

[Files]
Source: "{#Distribution}\*"; DestDir: "{app}"; Flags: ignoreversion recursesubdirs createallsubdirs

[Icons]
Name: "{userprograms}\{#Product}"; Filename: "{app}\{#Launcher}"; WorkingDir: "{app}"
Name: "{userprograms}\{#Product} — Guia do usuário"; Filename: "{sys}\notepad.exe"; Parameters: """{app}\LEIA-ME.txt"""; WorkingDir: "{app}"; IconFilename: "{app}\{#Launcher}"; AppUserModelID: "CreatorContentHub.UserGuide"
Name: "{userdesktop}\{#Product}"; Filename: "{app}\{#Launcher}"; WorkingDir: "{app}"; Tasks: desktopicon

[Code]
var
  SessionHandle: Cardinal;

function CreateSession(Attributes: Cardinal; Name: String): Cardinal;
  external 'CreateJobObjectW@kernel32.dll stdcall';
function ReleaseSession(Handle: Cardinal): Integer;
  external 'CloseHandle@kernel32.dll stdcall';

function ReserveSession(Installing: Boolean): String;
var
  Cmd, Sid: String;
  Output: TExecOutput;
  Code, LastError: Integer;
  H, Framework: Cardinal;
begin
  Result := '';
  if SessionHandle <> 0 then Exit;
  Result := 'Não foi possível verificar a sessão do usuário com o Windows PowerShell.';
  Cmd := '-NoLogo -NoProfile -NonInteractive -Command "';
  if Installing then begin
    Result := 'O Windows precisa do .NET Framework 4.6 ou superior e do Windows PowerShell 5.1 x64 com NetTCPIP e CimCmdlets. Verifique os componentes e as políticas do Windows.';
    if not RegQueryDWordValue(HKLM64, 'SOFTWARE\Microsoft\NET Framework Setup\NDP\v4\Full', 'Release', Framework) then Exit;
    if Framework < 393295 then Exit;
    Cmd := Cmd + 'if (-not [Environment]::Is64BitProcess -or $PSVersionTable.PSVersion -lt [version]''5.1'') {exit 1}; ' +
      '$env:PSModulePath = $PSHOME + ''\Modules''; Import-Module NetTCPIP,CimCmdlets -ErrorAction Stop; ';
  end;
  Cmd := Cmd + '[Security.Principal.WindowsIdentity]::GetCurrent().User.Value"';
  if not ExecAndCaptureOutput(ExpandConstant('{sys}\WindowsPowerShell\v1.0\powershell.exe'),
    Cmd, ExpandConstant('{sys}'), SW_HIDE, ewWaitUntilTerminated, Code, Output) then Exit;
  if (Code <> 0) or Output.Error or (GetArrayLength(Output.StdOut) <> 1) then Exit;
  Sid := Trim(Output.StdOut[0]);
  if Pos('S-1-', Sid) <> 1 then Exit;

  { Same name as ProcessSession.Enter. Keep the reservation until exit. }
  H := CreateSession(0, 'Global\CreatorContentHub.Processes.' + Sid);
  LastError := DLLGetLastError;
  if H = 0 then begin
    Result := 'Não foi possível reservar a sessão do Creator Content Hub. ' + SysErrorMessage(LastError);
    Exit;
  end;
  if LastError = 183 then begin
    ReleaseSession(H);
    Result := 'O Creator Content Hub está em execução. Abra os controles na área de notificação e escolha “Aguardar e encerrar” ou “Encerrar agora”. Aguarde o encerramento completo e tente novamente.';
    Exit;
  end;
  SessionHandle := H;
  Result := '';
end;

function PrepareToInstall(var NeedsRestart: Boolean): String;
begin
  if CompareText(ExpandConstant('{app}'), ExpandConstant('{#InstallRoot}')) <> 0 then
    Result := 'Use o diretório padrão do usuário para manter os dados separados da instalação.'
  else
    Result := ReserveSession(True);
end;

function InitializeUninstall: Boolean;
var
  Reason: String;
begin
  Reason := ReserveSession(False);
  Result := Reason = '';
  if not Result then SuppressibleMsgBox(Reason, mbError, MB_OK, IDOK);
end;

procedure DeinitializeSetup;
begin
  if SessionHandle <> 0 then ReleaseSession(SessionHandle);
end;

procedure DeinitializeUninstall;
begin
  if SessionHandle <> 0 then ReleaseSession(SessionHandle);
end;
