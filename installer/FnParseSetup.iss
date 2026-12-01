; FnParse Win64 安装脚本（Inno Setup 6）
#define AppName "FnParse Win64"
#define AppVer "1.3.6"
#define SrcDir "D:\iot\fnparse-win64\dist\FnParse-Win64"
#define IcoFile "D:\iot\fnparse-win64\installer\fnparse.ico"
#define IslFile "D:\iot\fnparse-win64\installer\ChineseSimplified.isl"

[Setup]
AppId={{5D9C2A88-73B4-4C1E-9E52-6F17A2B3C4D5}
AppName={#AppName}
AppVersion={#AppVer}
AppVerName={#AppName} {#AppVer}（Kotlin 解析引擎）
AppPublisher=FnParse
DefaultDirName={autopf}\FnParse
DefaultGroupName=FnParse
DisableProgramGroupPage=yes
OutputDir=D:\iot\fnparse-win64\dist
OutputBaseFilename=FnParse-Win64-{#AppVer}-Setup
SetupIconFile={#IcoFile}
UninstallDisplayIcon={app}\FnParseDash.exe
UninstallDisplayName={#AppName} {#AppVer}
Compression=lzma2/max
SolidCompression=yes
WizardStyle=modern
ArchitecturesAllowed=x64compatible
ArchitecturesInstallIn64BitMode=x64compatible
PrivilegesRequired=lowest
CloseApplications=yes
RestartApplications=no
InfoBeforeFile=D:\iot\fnparse-win64\installer\install-info.txt

[Languages]
Name: "zh"; MessagesFile: "{#IslFile}"

[Tasks]
Name: "desktopicon"; Description: "创建桌面快捷方式"; GroupDescription: "附加任务："; Flags: unchecked

[InstallDelete]
; 升级安装：先清掉旧版引擎主 jar（1.1.8 起主 jar 名固定为 fnparse-engine-kt.jar，这里兜底历史版本）
Type: files; Name: "{app}\engine\lib\fnparse-engine-kt-*.jar"

[Files]
Source: "{#SrcDir}\*"; DestDir: "{app}"; Flags: ignoreversion recursesubdirs createallsubdirs; Excludes: "engine\data\logs\*,engine\data\cache\*,engine\data\sources.json,engine\data\sources.custom.json,engine\data\replace.json,engine\data\subscriptions.json,engine\config\config.json,engine\config\config.json.tmp,cache\*"

[Icons]
Name: "{group}\FnParse 大屏"; Filename: "{app}\FnParseDash.exe"; WorkingDir: "{app}"
Name: "{group}\引擎命令行"; Filename: "{app}\engine\fnparse-engine-kt.bat"; WorkingDir: "{app}\engine"
Name: "{group}\卸载 FnParse"; Filename: "{uninstallexe}"
Name: "{autodesktop}\FnParse 大屏"; Filename: "{app}\FnParseDash.exe"; WorkingDir: "{app}"; Tasks: desktopicon

[Run]
Filename: "{app}\FnParseDash.exe"; Description: "立即启动 FnParse 大屏"; WorkingDir: "{app}"; Flags: nowait postinstall skipifsilent

[UninstallDelete]
Type: filesandordirs; Name: "{app}\engine\data\logs"
Type: filesandordirs; Name: "{app}\engine\data\cache"
Type: filesandordirs; Name: "{app}\cache"

[Code]
function InitializeSetup(): Boolean;
var
  R: Integer;
begin
  { 升级安装前先关掉正在运行的大屏与引擎（java 子进程占用 engine\lib\*.jar 会导致安装失败） }
  Exec('cmd.exe', '/c taskkill /IM FnParseDash.exe /F >nul 2>&1', '', SW_HIDE, ewWaitUntilTerminated, R);
  Exec('powershell.exe', '-NoProfile -ExecutionPolicy Bypass -Command "Get-NetTCPConnection -LocalPort 8790 -ErrorAction SilentlyContinue | Select-Object -ExpandProperty OwningProcess -Unique | ForEach-Object { Stop-Process -Id $_ -Force -ErrorAction SilentlyContinue }"',
       '', SW_HIDE, ewWaitUntilTerminated, R);
  Sleep(1500);
  Result := True;
end;





