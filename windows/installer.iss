; PhoneCam for Windows installer (Inno Setup 6).
; Installs the app, registers the "PhoneCam" DirectShow webcam (UnityCapture filter, 32+64-bit so
; both kinds of apps see it) and opens the firewall for phone discovery.

#define AppName "PhoneCam"
#define AppVersion "1.0.0"

[Setup]
AppId={{6B0E9C1E-3F7A-4C55-9D7B-2E5A1C0F4B21}
AppName={#AppName}
AppVersion={#AppVersion}
AppPublisher=PhoneCam
DefaultDirName={autopf}\{#AppName}
DefaultGroupName={#AppName}
DisableProgramGroupPage=yes
OutputDir=build\installer
OutputBaseFilename=PhoneCam-Setup
SetupIconFile=phonecam\icon.ico
UninstallDisplayIcon={app}\PhoneCam.exe
ArchitecturesAllowed=x64compatible
ArchitecturesInstallIn64BitMode=x64compatible
PrivilegesRequired=admin
Compression=lzma2
SolidCompression=yes
WizardStyle=modern
CloseApplications=yes

[Tasks]
Name: "desktopicon"; Description: "Create a desktop shortcut"; GroupDescription: "Shortcuts:"
Name: "autostart"; Description: "Start PhoneCam when I sign in to Windows"; GroupDescription: "Startup:"; Flags: unchecked

[Files]
Source: "build\dist\PhoneCam\*"; DestDir: "{app}"; Flags: recursesubdirs ignoreversion
Source: "driver\UnityCaptureFilter64.dll"; DestDir: "{app}\driver"; Flags: ignoreversion
Source: "driver\UnityCaptureFilter32.dll"; DestDir: "{app}\driver"; Flags: ignoreversion
Source: "driver\UnityCapture-LICENSE.txt"; DestDir: "{app}\driver"

[Icons]
Name: "{group}\{#AppName}"; Filename: "{app}\PhoneCam.exe"
Name: "{group}\Uninstall {#AppName}"; Filename: "{uninstallexe}"
Name: "{autodesktop}\{#AppName}"; Filename: "{app}\PhoneCam.exe"; Tasks: desktopicon
Name: "{userstartup}\{#AppName}"; Filename: "{app}\PhoneCam.exe"; Tasks: autostart

[Run]
Filename: "{sys}\regsvr32.exe"; Parameters: "/s ""{app}\driver\UnityCaptureFilter64.dll"" ""/i:UnityCaptureName=PhoneCam"""; Flags: runhidden waituntilterminated; StatusMsg: "Installing the PhoneCam webcam (64-bit apps)..."
Filename: "{syswow64}\regsvr32.exe"; Parameters: "/s ""{app}\driver\UnityCaptureFilter32.dll"" ""/i:UnityCaptureName=PhoneCam"""; Flags: runhidden waituntilterminated; StatusMsg: "Installing the PhoneCam webcam (32-bit apps)..."
Filename: "{sys}\netsh.exe"; Parameters: "advfirewall firewall delete rule name=""PhoneCam"""; Flags: runhidden waituntilterminated
Filename: "{sys}\netsh.exe"; Parameters: "advfirewall firewall add rule name=""PhoneCam"" dir=in action=allow program=""{app}\PhoneCam.exe"" enable=yes profile=any"; Flags: runhidden waituntilterminated; StatusMsg: "Allowing phone discovery through the firewall..."
Filename: "{app}\PhoneCam.exe"; Description: "Launch PhoneCam"; Flags: nowait postinstall skipifsilent

[UninstallRun]
Filename: "{sys}\regsvr32.exe"; Parameters: "/u /s ""{app}\driver\UnityCaptureFilter64.dll"""; Flags: runhidden waituntilterminated; RunOnceId: "UnregX64"
Filename: "{syswow64}\regsvr32.exe"; Parameters: "/u /s ""{app}\driver\UnityCaptureFilter32.dll"""; Flags: runhidden waituntilterminated; RunOnceId: "UnregX86"
Filename: "{sys}\netsh.exe"; Parameters: "advfirewall firewall delete rule name=""PhoneCam"""; Flags: runhidden waituntilterminated; RunOnceId: "DelFw"
