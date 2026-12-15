// 読みから出す記号（「みぎ」→「→」「⇒」など）。辞書にもモデルにもない記号を、変換候補に混ぜて出す。
#pragma once

#include <string>
#include <vector>

namespace jpkbd {

// reading（ひらがな）で出す記号。なければ空
std::vector<std::wstring> symbols_for(const std::wstring &reading);

// 変換候補に、reading で出す記号を混ぜる。上位の変換候補はそのまま、その後ろに入れる
std::vector<std::wstring> mix_in_symbols(const std::vector<std::wstring> &candidates, const std::wstring &reading);

}  // namespace jpkbd
