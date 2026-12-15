// ライブ変換の表示・候補選びのうち、状態を持たない判定。
// Android 版の LiveText.kt・TrailingMarks.kt・LatinRun.kt と同じ動き。
#pragma once

#include <map>
#include <optional>
#include <string>
#include <utility>
#include <vector>

namespace jpkbd {

// 入力していない末尾の句読点を候補から外す（「こんにちは」→「こんにちは。」の「。」）。
// 自分で「こんにちは。」と打っていれば、その「。」は残す
std::wstring strip_unrequested_punctuation(const std::wstring &candidate, const std::wstring &reading);

// ライブ変換の仮表示のもとにする候補。入力していない句読点が付いていない候補を優先し、
// 全部付いていれば先頭の候補（表示するときに句読点を外す）
std::optional<std::wstring> shown_candidate(const std::vector<std::wstring> &candidates, const std::wstring &reading);

// 仮表示に使う文字列（shown_candidate から、入力していない句読点を外したもの）
std::optional<std::wstring> provisional_of(const std::vector<std::wstring> &candidates, const std::wstring &reading);

// 変換済みの読み（converted）の表記のあとに続けて見せる、まだ変換していない部分。
// converted がいまの読みの先頭でなければ nullopt（その変換結果はもう使えない）。
//
// 打ちかけが「n」1文字だけのとき、ライブ変換はそれを「ん」として変換の対象にしている（「nihon」→「にほん」）。
// - converted が「ん」まで含んでいれば、残りはない
// - 含んでいなければ、残りのかなと打ちかけ。打っている間は「n」のまま見せ、確定するとき（finalize）は「ん」にする
std::optional<std::wstring> unconverted_tail(const std::wstring &converted, const std::wstring &kana,
                                             const std::wstring &pending, bool finalize);

// 最初の文節の候補。先頭は「いま仮表示している文全体の変換のうち、この文節に当たる部分」にする
// （スペースで選び始めたときに、表示していた表記が辞書だけの1位に入れ替わらないように）。
// 続けて、文全体のほかの候補の同じ部分（よい順）、辞書の候補を並べる。
// surfaces は、文全体の候補から、その候補のうちこの文節に当たる部分への対応（対応が付かなかった候補は入っていない）
std::vector<std::wstring> clause_candidates_of(const std::vector<std::wstring> &candidates, const std::wstring &reading,
                                               const std::map<std::wstring, std::wstring> &surfaces,
                                               const std::vector<std::wstring> &dict_candidates);

// 文全体の仮表示のうち、最初の文節より後ろの部分。表記と、その読みの組で返す。
// 文節を選んでいる間と、文節だけを確定した直後に、残りをかなに戻さずに見せ続けるのに使う
std::optional<std::pair<std::wstring, std::wstring>> tail_after_clause(
    const std::vector<std::wstring> &candidates, const std::wstring &reading,
    const std::map<std::wstring, std::wstring> &surfaces, const std::wstring &clause_reading);

// すでに出している文節（live_reading）の候補を残すか。新しい結果の文節（prefix_reading）のほうが短いときだけ残す
// （一度出した文節より短い文節には戻さない）。新しい結果に文節の切れ目がない（空）ときと、同じ文節のときは残さない。
// kana は、いまのかな全体
bool should_keep_previous(const std::wstring &live_reading, const std::wstring &kana,
                          const std::wstring &prefix_reading, bool has_live_candidates);

// 文脈つきで並べ直した順（ranked）を保ったまま、新しく届いた候補（candidates）を反映する。
// 先頭は必ず新しい候補の先頭（いま表示している表記）。並べ直しのときに足した候補は残し、新しく増えた候補は後ろに足す
std::vector<std::wstring> merge_ranked(const std::vector<std::wstring> &candidates,
                                       const std::vector<std::wstring> &ranked);

// 読みをそのままカタカナにしたものを、候補になければ最後に足す（辞書にもモデルの結果にもないカタカナ語でも
// 必ず選べるように）。読みにひらがながなければ足さない
std::vector<std::wstring> with_katakana(std::vector<std::wstring> candidates, const std::wstring &reading);

// 全角（かな）入力の途中で、Shift を使って打ち始めた英字の続き。
// 大文字を打ったら、確定するまで英字のまま入れる（「Mac」と打ちたいのが「Mあc」にならないように）。
// 打ち始めの大文字まで消したら、かな入力に戻す（間違えて Shift を押したときに、消せば元どおり打てるように）
class LatinRun {
public:
    bool active() const { return active_; }
    // 英字の続きが始まる位置（入力中の文字の先頭から数えた文字数）。英字の続きでなければ意味はない
    size_t start() const { return start_; }
    // 大文字を打つ直前に呼ぶ。display_length は、大文字を足す前の入力中の文字の長さ
    void begin(size_t display_length) {
        if (active_) return;
        active_ = true;
        start_ = display_length;
    }
    // 入力中の文字を1文字消したあとに呼ぶ。index は消した文字の位置、display_length は消したあとの長さ
    void on_deleted(size_t index, size_t display_length) {
        if (!active_) return;
        if (index < start_) --start_;
        if (display_length <= start_) active_ = false;
    }
    void end() { active_ = false; }

private:
    bool active_ = false;
    size_t start_ = 0;  // 打ち始めの大文字の位置
};

}  // namespace jpkbd
