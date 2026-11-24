// 登録した語を、読みの前方一致で候補の先頭に出す。Android 版の PinnedWords と同じ。
// 「ななしたろう 名無し太郎」なら「な」と打った時点で出し、「0901111111 0901111111」なら「0」でも「０」でも出す。
// 比べるときは、全角英数字を半角に、カタカナをひらがなに、英字を小文字にそろえる。
#pragma once

#include <string>
#include <utility>
#include <vector>

namespace jpkbd {

using UserWords = std::vector<std::pair<std::wstring, std::wstring>>;  // 読みと語

constexpr size_t kMaxPinned = 5;  // 一度に出す数の上限

std::wstring normalize_for_pinned(const std::wstring &s);

// input で始まる読みの語。読みがちょうど同じものを先に、あとは登録順。同じ語は1回だけ出す
std::vector<std::wstring> pinned_words(const UserWords &words, const std::wstring &input, size_t max = kMaxPinned);

// 登録した語のテキスト（1行に「よみ 語」。空白かタブで区切る）を読む。Android 版の設定の保存の形と同じ
UserWords parse_user_words_text(const std::wstring &text);

}  // namespace jpkbd
