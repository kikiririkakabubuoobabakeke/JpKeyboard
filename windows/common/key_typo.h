// 物理キーボードでの打ち間違い（隣のキーを押した）の直し方。Android 版の KeyTypos.wholeFixes と同じ考え方。
//
// Android 版は、画面のキーボードで指が落ちた位置から「隣のキーだったかもしれない」度合いを決める。物理キーボードでは
// 押した位置が分からないので、隣のキーはどれも同じ起きにくさにする。そのため、かなの文字数が変わらない間違い
// （「ko」を「mo」）は直さない：正しく打った語まで置き換わる（Android 版で位置を見ないと、正しく打った文の 4.4% で
// 1位が別の読みに変わった）。直すのは、ローマ字にならずに英字が残ったとき（「kpnnichiha」）だけ
#pragma once

#include <string>
#include <utility>
#include <vector>

namespace jpkbd {

// 隣のキー1つぶんの起きにくさ。Android 版の重みと同じ尺度で、指がキーの境目寄りに落ちたときの値（上限 5 の内側）
constexpr float kPhysicalKeyCost = 4.0f;

// QWERTY の配列で、c の隣のキー（英小文字）。英小文字でなければ空
std::wstring physical_neighbors(wchar_t c);

// 読み全体の直し方。letters は打った英字（ローマ字）、editable はそのうち直してよい位置（ローマ字にならずに残った英字）。
// 2文字まで隣のキーに置き換えて打ち直し、英字が残らない読みを、起きやすい順に6つまで返す（読みと起きにくさ）
std::vector<std::pair<std::wstring, float>> whole_fixes(const std::wstring &letters, const std::vector<size_t> &editable);

}  // namespace jpkbd
