# JpKeyboard（Windows 版）を外す。管理者の PowerShell で動かす。
#
#   powershell -ExecutionPolicy Bypass -File windows\uninstall.ps1
$ErrorActionPreference = "Continue"
$dest = Join-Path $env:ProgramFiles "JpKeyboard"
$tip = "0411:{41AF4A4F-01DF-485E-A089-26CB58BB9085}{71C2510D-E8E0-4639-8296-39C02FAE1F76}"

# 日本語のキーボードの一覧から外す
$list = Get-WinUserLanguageList
foreach ($lang in $list) {
    if ($lang.InputMethodTips -contains $tip) { [void]$lang.InputMethodTips.Remove($tip) }
}
Set-WinUserLanguageList $list -Force

if (Test-Path (Join-Path $dest "JpKeyboardTip.dll")) {
    & "$env:SystemRoot\System32\regsvr32.exe" /s /u (Join-Path $dest "JpKeyboardTip.dll")
}
if (Test-Path (Join-Path $dest "JpKeyboardTip32.dll")) {
    & "$env:SystemRoot\SysWOW64\regsvr32.exe" /s /u (Join-Path $dest "JpKeyboardTip32.dll")
}
Remove-ItemProperty -Path "HKCU:\Software\Microsoft\Windows\CurrentVersion\Run" -Name "JpKeyboardServer" -ErrorAction SilentlyContinue
Get-Process JpKeyboardServer -ErrorAction SilentlyContinue | Stop-Process -Force

# アプリに読み込まれている DLL は消せないので、残ったものはサインアウトのあとに消す
Remove-Item $dest -Recurse -Force -ErrorAction SilentlyContinue
if (Test-Path $dest) { Write-Host "some files are in use; remove $dest after signing out" }
Write-Host "uninstalled"
