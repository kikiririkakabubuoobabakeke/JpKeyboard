// 入力中（未確定）の文字列。Android 版の Composer（app/src/main/java/dev/jpkeyboard/input/Composer.kt）と同じ動き。
//
// ローマ字を1文字ずつ受け取り、確定したかなは chunks に、まだ決まらないローマ字は pending に置く。
// 各チャンクは元のローマ字も覚えておき、F10 などで打ったとおりの英字に戻せるようにする。
#pragma once

#include <string>
#include <vector>

namespace jpkbd {

class Composer {
public:
    bool empty() const { return chunks_.empty() && pending_.empty(); }
    // ローマ字の途中（「k」だけ打った状態など）なら true
    bool has_pending() const { return !pending_.empty(); }

    // 表示用：変換済みのかな＋未確定のローマ字
    std::wstring display() const { return kana() + pending_; }
    // 確定したかなだけ（ローマ字の途中は含まない）
    std::wstring kana() const;
    const std::wstring &pending() const { return pending_; }
    // 確定時の読み：末尾の「n」は「ん」として扱う
    std::wstring reading() const { return kana() + finalize_pending(pending_); }
    // 打ちかけが「n」1文字だけか。続きを打たなければ「ん」になる（「nihon」の最後の n）
    bool pending_is_final_n() const { return pending_ == L"n"; }
    // ライブ変換の対象にするかな。打ちかけが「n」だけのときは「ん」として数える（「にほn」→「にほん」）。
    // ほかの打ちかけ（「k」など）は、まだかなにならないので含めない
    std::wstring kana_with_final_n() const { return pending_is_final_n() ? kana() + L"ん" : kana(); }
    // 打ったとおりのローマ字
    std::wstring romaji() const;
    size_t kana_length() const { return kana().size(); }

    // 先頭から n 文字を取り除く（その部分だけ確定したとき）
    void drop_prefix(size_t n);

    void clear() {
        chunks_.clear();
        pending_.clear();
    }

    // ローマ字や記号を1文字入れる
    void type(wchar_t c);
    // かな変換を通さずにそのまま入れる（数字・英字など）
    void type_literal(const std::wstring &text);
    // 1文字消す。未確定のローマ字があればそれを、なければ最後のかなを1文字
    void backspace();

private:
    struct Chunk {
        std::wstring kana;
        std::wstring romaji;
        // 次に打った文字が合わなかったせいで決まった単位（「ml」の m、「nl」の ん、「tt」の っ）
        bool tentative = false;
    };

    size_t split_at(size_t n);
    void restore_tentative(bool letters_only = false);
    void drain();
    void emit(const std::wstring &kana, const std::wstring &romaji_used, bool tentative = false);
    void flush_pending();
    static std::wstring finalize_pending(const std::wstring &p) { return p == L"n" ? L"ん" : p; }

    std::vector<Chunk> chunks_;
    std::wstring pending_;
};

}  // namespace jpkbd
