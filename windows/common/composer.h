// 入力中（未確定）の文字列。Android 版の Composer（app/src/main/java/dev/jpkeyboard/input/Composer.kt）と同じ動き。
// 途中への挿入（beginInsert / endInsert）も同じ。Windows では、入力中に ← → を押すと挿入になる。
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

    // 途中に文字を入れているか（挿入。すべて消して空になったら、挿入も終わり）
    bool inserting() const { return cursor_ != kNoCursor && !empty(); }
    // 文字を入れる位置（表示の先頭から何文字目か）。挿入中でなければ末尾
    size_t insert_point() const { return join_kana(0, insert_index()).size() + pending_.size(); }
    // 先頭から at 文字のところに、これから打つ文字を入れるようにする
    void begin_insert(size_t at);
    // 挿入をやめて、末尾に足す状態に戻す。打ちかけのローマ字はその位置で決める
    void end_insert();

    // 表示用：変換済みのかな＋未確定のローマ字（挿入中は、打ちかけのローマ字は入れる位置にある）
    std::wstring display() const { return head_kana() + pending_ + tail_kana(); }
    // 確定したかなだけ（ローマ字の途中は含まない）
    std::wstring kana() const;
    const std::wstring &pending() const { return pending_; }
    // 確定時の読み：末尾の「n」は「ん」として扱う
    std::wstring reading() const { return head_kana() + finalize_pending(pending_) + tail_kana(); }
    // 打ちかけが「n」1文字だけか。続きを打たなければ「ん」になる（「nihon」の最後の n）
    bool pending_is_final_n() const { return pending_ == L"n"; }
    // ライブ変換の対象にするかな。打ちかけが「n」だけのときは「ん」として数える（「にほn」→「にほん」）。
    // ほかの打ちかけ（「k」など）は、まだかなにならないので含めない
    std::wstring kana_with_final_n() const {
        return head_kana() + (pending_is_final_n() ? L"ん" : L"") + tail_kana();
    }
    // 打ったとおりのローマ字
    std::wstring romaji() const;
    size_t kana_length() const { return kana().size(); }

    // 先頭から n 文字を取り除く（その部分だけ確定したとき）
    void drop_prefix(size_t n);

    void clear() {
        chunks_.clear();
        pending_.clear();
        cursor_ = kNoCursor;
    }

    // 打ち間違いの補正に使う、読みの先頭 length 文字ぶんの打った英字。editable は、ローマ字にならずに残った英字
    // （「kpnnichiha」の k・p）の位置。挿入中にローマ字の打ちかけがあるときは位置が合わないので空
    struct TypedLetters {
        std::wstring letters;
        std::vector<size_t> editable;
    };
    TypedLetters typed_letters(size_t length) const;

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

    static constexpr size_t kNoCursor = static_cast<size_t>(-1);
    size_t insert_index() const { return cursor_ == kNoCursor ? chunks_.size() : cursor_; }
    std::wstring join_kana(size_t from, size_t to) const;
    std::wstring head_kana() const { return join_kana(0, insert_index()); }
    std::wstring tail_kana() const { return join_kana(insert_index(), chunks_.size()); }
    void add_chunk(const Chunk &chunk);
    size_t split_at(size_t n);
    void restore_tentative(bool letters_only = false);
    void drain();
    void emit(const std::wstring &kana, const std::wstring &romaji_used, bool tentative = false);
    void flush_pending();
    static std::wstring finalize_pending(const std::wstring &p) { return p == L"n" ? L"ん" : p; }

    std::vector<Chunk> chunks_;
    std::wstring pending_;
    // 途中に文字を入れているとき（挿入）の、入れる位置（chunks_ の何番目の前か）。末尾に足しているときは kNoCursor。
    // 挿入中は、打ちかけのローマ字（pending_）もこの位置にある
    size_t cursor_ = kNoCursor;
};

}  // namespace jpkbd
