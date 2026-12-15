# 日本語のキーボードの一覧に JpKeyboard を足す・外す（インストーラーから呼ぶ）。
#   keyboard_list.ps1 -Add | -Remove
param([switch]$Add, [switch]$Remove)
$tip = "0411:{41AF4A4F-01DF-485E-A089-26CB58BB9085}{71C2510D-E8E0-4639-8296-39C02FAE1F76}"
$list = Get-WinUserLanguageList
if ($Add) {
    $ja = $list | Where-Object { $_.LanguageTag -like "ja*" } | Select-Object -First 1
    if (-not $ja) {
        $list.Add("ja")
        $ja = $list | Where-Object { $_.LanguageTag -like "ja*" } | Select-Object -First 1
    }
    if (-not ($ja.InputMethodTips -contains $tip)) { $ja.InputMethodTips.Add($tip) }
}
if ($Remove) {
    foreach ($lang in $list) {
        if ($lang.InputMethodTips -contains $tip) { [void]$lang.InputMethodTips.Remove($tip) }
    }
}
Set-WinUserLanguageList $list -Force
