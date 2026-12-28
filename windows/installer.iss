; Inno Setup 6 installer script for Telegram Media Uploader (Windows x64)
; PrivilegesRequired=lowest installs per-user into %LOCALAPPDATA%\Programs so future updates never hit admin Permission Denied.

#ifndef AppVersion
  #define AppVersion "1.7.4"
#endif
#ifndef AppBuild
  #define AppBuild "11"
#endif
#ifndef SourceDir
  #define SourceDir "dist\TelegramUploader"
#endif
#ifndef OutputDir
  #define OutputDir "dist_release"
#endif

[Setup]
AppId={{8E9F6A4C-52B1-4E12-B347-9D5E1D8B7A01}
AppName=Telegram Media Uploader
AppVersion={#AppVersion} (Build {#AppBuild})
AppVerName=Telegram Media Uploader v{#AppVersion} (Build {#AppBuild})
AppPublisher=amolvbharambe
DefaultDirName={localappdata}\Programs\Telegram Uploader
DefaultGroupName=Telegram Media Uploader
DisableProgramGroupPage=yes
PrivilegesRequired=lowest
ArchitecturesAllowed=x64compatible
ArchitecturesInstallIn64BitMode=x64compatible
OutputDir={#OutputDir}
OutputBaseFilename=TelegramUploader_v{#AppVersion}_Build{#AppBuild}_Windows_x64_Setup
SetupIconFile=AppIcon.ico
UninstallDisplayIcon={app}\TelegramUploader.exe
Compression=lzma2/max
SolidCompression=yes
WizardStyle=modern

[Languages]
Name: "english"; MessagesFile: "compiler:Default.isl"

[Tasks]
Name: "desktopicon"; Description: "{cm:CreateDesktopIcon}"; GroupDescription: "{cm:AdditionalIcons}"

[Files]
Source: "{#SourceDir}\*"; DestDir: "{app}"; Flags: ignoreversion recursesubdirs createallsubdirs

[Icons]
Name: "{group}\Telegram Media Uploader"; Filename: "{app}\TelegramUploader.exe"
Name: "{group}\Open Data Folder"; Filename: "{app}\TelegramUploader.exe"; Parameters: "--open-data"
Name: "{group}\{cm:UninstallProgram,Telegram Media Uploader}"; Filename: "{uninstallexe}"
Name: "{autodesktop}\Telegram Media Uploader"; Filename: "{app}\TelegramUploader.exe"; Tasks: desktopicon

[Run]
Filename: "{app}\TelegramUploader.exe"; Description: "Launch Telegram Media Uploader"; Flags: nowait postinstall skipifsilent
