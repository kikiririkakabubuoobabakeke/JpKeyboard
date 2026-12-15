// 文字列の変換など、Windows 版のどこでも使う小さな道具。
// 入力まわりは std::wstring（Windows では UTF-16）、変換の中核とのやり取りは UTF-8。
#pragma once

#include <string>
#include <vector>

namespace jpkbd {

std::string to_utf8(const std::wstring &s);
std::wstring from_utf8(const std::string &s);

bool starts_with(const std::wstring &s, const std::wstring &prefix);

// ひらがなをカタカナに
std::wstring to_katakana(const std::wstring &s);
// 半角英数字・記号を全角に
std::wstring to_full_width(const std::wstring &s);
// 全角英数字・記号を半角に
std::wstring to_half_width(const std::wstring &s);

bool contains(const std::vector<std::wstring> &list, const std::wstring &s);
// 重複を除く（最初に出たものを残す）
std::vector<std::wstring> distinct(const std::vector<std::wstring> &list);

}  // namespace jpkbd
