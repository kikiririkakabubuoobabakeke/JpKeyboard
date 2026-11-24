; JpKeyboard（Windows 版）のインストーラー。Inno Setup 6 で作る。
;   ISCC.exe windows\installer\JpKeyboard.iss
; 先に build64（64ビット一式）と build32（32ビットのテキストサービス）をビルドし、build64\Release\models にモデルを置く。

#define AppVersion "0.1.0"

[Setup]
AppId={{D585BC13-7EB3-427F-B96F-1A4097FC9FAE}
AppName=JpKeyboard
AppVersion={#AppVersion}
AppPublisher=JpKeyboard
DefaultDirName={autopf}\JpKeyboard
DisableProgramGroupPage=yes
DisableDirPage=yes
ArchitecturesAllowed=x64compatible
ArchitecturesInstallIn64BitMode=x64compatible
PrivilegesRequired=admin
OutputDir=..\..\dist
OutputBaseFilename=JpKeyboard-Setup-{#AppVersion}
Compression=lzma2/ultra64
SolidCompression=yes
WizardStyle=modern
UninstallDisplayName=JpKeyboard
; 使われている DLL は再起動のあとに置き換える
RestartIfNeededByRun=no

[Languages]
Name: "japanese"; MessagesFile: "compiler:Languages\Japanese.isl"

[Files]
Source: "..\..\build64\Release\JpKeyboardServer.exe"; DestDir: "{app}"; Flags: ignoreversion restartreplace uninsrestartdelete
Source: "..\..\build64\Release\JpKeyboardTip.dll"; DestDir: "{app}"; Flags: ignoreversion regserver restartreplace uninsrestartdelete
Source: "..\..\build32\Release\JpKeyboardTip.dll"; DestDir: "{app}"; DestName: "JpKeyboardTip32.dll"; Flags: ignoreversion regserver 32bit restartreplace uninsrestartdelete
Source: "..\..\build64\Release\models\zenz-v3.2-xsmall-Q5_K_M.gguf"; DestDir: "{app}\models"; Flags: ignoreversion
Source: "..\..\build64\Release\models\zenz-v3.2-small-Q5_K_M.gguf"; DestDir: "{app}\models"; Flags: ignoreversion
Source: "..\..\build64\Release\models\azookey-dict.jpdict"; DestDir: "{app}\models"; Flags: ignoreversion
; 英単語の予測の一覧（なければ予測を出さないだけ）
Source: "..\..\build64\Release\models\en-words.txt"; DestDir: "{app}\models"; Flags: ignoreversion skipifsourcedoesntexist
Source: "keyboard_list.ps1"; DestDir: "{app}"; Flags: ignoreversion
Source: "THIRD_PARTY_NOTICES.txt"; DestDir: "{app}"; Flags: ignoreversion

[Registry]
; ログオン時に変換サーバーを起動する（動いていなければ、テキストサービスが使われたときにも起動する）
Root: HKA; Subkey: "Software\Microsoft\Windows\CurrentVersion\Run"; ValueType: string; ValueName: "JpKeyboardServer"; ValueData: """{app}\JpKeyboardServer.exe"""; Flags: uninsdeletevalue

[Run]
Filename: "powershell.exe"; Parameters: "-NoProfile -ExecutionPolicy Bypass -File ""{app}\keyboard_list.ps1"" -Add"; Flags: runhidden runasoriginaluser; StatusMsg: "キーボードの一覧に追加しています..."
Filename: "{app}\JpKeyboardServer.exe"; Flags: nowait runasoriginaluser

[UninstallRun]
Filename: "powershell.exe"; Parameters: "-NoProfile -ExecutionPolicy Bypass -File ""{app}\keyboard_list.ps1"" -Remove"; Flags: runhidden; RunOnceId: "RemoveKeyboard"
Filename: "{sys}\taskkill.exe"; Parameters: "/f /im JpKeyboardServer.exe"; Flags: runhidden; RunOnceId: "StopServer"

[Code]
// 置き換える前に、動いている変換サーバーを止める（exe とモデルを使っているため）
function PrepareToInstall(var NeedsRestart: Boolean): String;
var
  ResultCode: Integer;
begin
  Exec(ExpandConstant('{sys}\taskkill.exe'), '/f /im JpKeyboardServer.exe', '', SW_HIDE, ewWaitUntilTerminated, ResultCode);
  Result := '';
end;
