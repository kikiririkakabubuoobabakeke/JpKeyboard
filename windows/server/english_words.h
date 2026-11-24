// 英単語の予測（打ちかけの語の続き）。Android 版の EnglishWords と同じ一覧（en-words.txt。1行に「語<TAB>頻度」）と
// 同じ出し方：打ちかけの語で前方一致する語を、頻度の高い順に出す。大文字・小文字は区別せずに引き、表記は打ち方に合わせる
#pragma once

#include <cstdint>
#include <filesystem>
#include <string>
#include <vector>

namespace jpkbd {

class EnglishWords {
public:
    // 読めなければ false（英単語の予測は出さない）
    bool load(const std::filesystem::path &file);
    size_t size() const { return entries_.size(); }

    // prefix で始まる語を、頻度の高い順に最大 max 個。打った語そのもの（大文字・小文字も同じ）は含めない
    std::vector<std::wstring> complete(const std::wstring &prefix, size_t max) const;

    // 表記を打ち方に合わせる。全部大文字で2文字以上打っていれば全部大文字、先頭だけ大文字なら先頭を大文字、
    // 小文字なら辞書の表記のまま（固有名詞の大文字は残す）
    static std::wstring fit_case(const std::wstring &word, const std::wstring &typed);

private:
    struct Entry {
        std::string key;   // 小文字にした語（UTF-8）
        std::string word;  // 辞書の表記
        uint8_t freq;
    };
    std::vector<Entry> entries_;  // key の順
};

}  // namespace jpkbd
