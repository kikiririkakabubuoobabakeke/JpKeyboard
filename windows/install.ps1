# JpKeyboard（Windows 版）を入れる。管理者の PowerShell で動かす。
#
#   powershell -ExecutionPolicy Bypass -File windows\install.ps1 [-AddToLanguageList]
#
# - C:\Program Files\JpKeyboard に変換サーバー・テキストサービス（64ビットと32ビット）・モデルを置く
#   （ストアアプリやブラウザの中からも読めるよう、Program Files に置く）
# - テキストサービスを登録する（regsvr32）
# - ログオン時に変換サーバーを起動するよう登録する（動いていなければ、テキストサービスが使われたときに起動する）
# - -AddToLanguageList を付けると、日本語のキーボードの一覧に足す（付けなければ、設定画面から足す）
param(
    [string]$Build64 = (Join-Path $PSScriptRoot "..\build64\Release"),
    [string]$Build32 = (Join-Path $PSScriptRoot "..\build32\Release"),
    [string]$Models = (Join-Path $PSScriptRoot "..\build64\Release\models"),
    [switch]$AddToLanguageList
)
$ErrorActionPreference = "Stop"
$dest = Join-Path $env:ProgramFiles "JpKeyboard"
$clsid = "{41AF4A4F-01DF-485E-A089-26CB58BB9085}"
$profileGuid = "{71C2510D-E8E0-4639-8296-39C02FAE1F76}"

New-Item -ItemType Directory -Force $dest, (Join-Path $dest "models") | Out-Null

# 動いている変換サーバーは止める（モデルと exe を置き換えるため）
Get-Process JpKeyboardServer -ErrorAction SilentlyContinue | Stop-Process -Force
Start-Sleep -Milliseconds 500

# 使われている DLL は上書きできないので、名前を変えてよける（アプリを閉じれば消せる）
function Put-File($from, $to) {
    if (Test-Path $to) {
        try { Remove-Item $to -Force }
        catch { Rename-Item $to ("{0}.old-{1}" -f (Split-Path $to -Leaf), (Get-Date -Format yyyyMMddHHmmss)) }
    }
    Copy-Item $from $to
}
Put-File (Join-Path $Build64 "JpKeyboardServer.exe") (Join-Path $dest "JpKeyboardServer.exe")
Put-File (Join-Path $Build64 "JpKeyboardTip.dll") (Join-Path $dest "JpKeyboardTip.dll")
if (Test-Path (Join-Path $Build32 "JpKeyboardTip.dll")) {
    Put-File (Join-Path $Build32 "JpKeyboardTip.dll") (Join-Path $dest "JpKeyboardTip32.dll")
}
foreach ($m in "zenz-v3.2-xsmall-Q5_K_M.gguf", "zenz-v3.2-small-Q5_K_M.gguf", "azookey-dict.jpdict", "en-words.txt") {
    $src = Join-Path $Models $m
    if (Test-Path $src) { Copy-Item $src (Join-Path $dest "models\$m") -Force }
}
Get-ChildItem $dest -Filter "*.old-*" -ErrorAction SilentlyContinue | ForEach-Object {
    try { Remove-Item $_.FullName -Force } catch {}
}

# テキストサービスの登録（64ビットと32ビット）。regsvr32 は画面のあるプログラムなので、終わるのを待って結果を見る
function Register-Tip($regsvr32, $dll) {
    $p = Start-Process -FilePath $regsvr32 -ArgumentList "/s", ('"{0}"' -f $dll) -Wait -PassThru
    if ($p.ExitCode -ne 0) { throw "regsvr32 failed for ${dll}: $($p.ExitCode)" }
}
Register-Tip "$env:SystemRoot\System32\regsvr32.exe" (Join-Path $dest "JpKeyboardTip.dll")
if (Test-Path (Join-Path $dest "JpKeyboardTip32.dll")) {
    Register-Tip "$env:SystemRoot\SysWOW64\regsvr32.exe" (Join-Path $dest "JpKeyboardTip32.dll")
}

# ログオン時に変換サーバーを起動する
Set-ItemProperty -Path "HKCU:\Software\Microsoft\Windows\CurrentVersion\Run" -Name "JpKeyboardServer" -Value ('"{0}"' -f (Join-Path $dest "JpKeyboardServer.exe"))

if ($AddToLanguageList) {
    $tip = "0411:$clsid$profileGuid"
    $list = Get-WinUserLanguageList
    $ja = $list | Where-Object { $_.LanguageTag -eq "ja" }
    if (-not $ja) {
        $list.Add("ja")
        $ja = $list | Where-Object { $_.LanguageTag -eq "ja" }
    }
    if (-not ($ja.InputMethodTips -contains $tip)) { $ja.InputMethodTips.Add($tip) }
    Set-WinUserLanguageList $list -Force
}

Write-Host "installed to $dest"
