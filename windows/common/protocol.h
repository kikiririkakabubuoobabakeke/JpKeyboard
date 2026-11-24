// テキストサービス（各アプリに読み込まれる DLL）と変換サーバー（モデルを持つ exe）のやり取り。
// 名前付きパイプのメッセージ1つが、要求1つ・結果1つになる。文字列は UTF-8 で、長さ（u32）を前に付ける。
#pragma once

#include <cstdint>
#include <string>
#include <utility>
#include <vector>

namespace jpkbd {

// テキストサービスの側で使う設定。サーバーが設定ファイルから読んで、結果に付けて渡す
// （テキストサービスは各アプリの中で動くので、ストアアプリなどではファイルを読めない）。既定値は Android 版と同じ
struct ClientOptions {
    // ライブ変換で、入力中の読みがこの文字数を超えたら先頭の文節を自動で確定する。0 なら自動では確定しない
    uint32_t auto_commit_chars = 20;
    bool english_prediction = true;  // Shift で打ち始めた英字の途中に、英単語の予測を出す
    bool full_width_space = false;   // 入力中でないときの空白を全角にする
    bool full_width_digits = false;  // 数字を全角で入れる

    bool operator==(const ClientOptions &o) const {
        return auto_commit_chars == o.auto_commit_chars && english_prediction == o.english_prediction &&
               full_width_space == o.full_width_space && full_width_digits == o.full_width_digits;
    }
};

struct ConvertRequest {
    uint32_t id = 0;
    std::wstring reading;    // 変換する読み（ひらがな）
    std::wstring left;       // 左の文脈（いまの入力欄でこのキーボードが打った文字）
    std::wstring right;      // 右の文脈
    std::wstring clause_of;  // 空でなければ、このかなの最初の文節（ライブ変換で使う）も求める
    bool immediate = false;  // 文字を消したときなど。確かめ直しを待たずに行う（今は常にすぐ行うので、目安）
    // 空でなければ、変換はせず、この候補（reading に対するもの）を前後の文脈つきで確かめ役に並べ直させる
    std::vector<std::wstring> rank;
    // 並べ直すとき、reading を辞書だけで変換した候補も足す（読み全体の候補を選んでいるとき）
    bool rank_add_dictionary = false;
    // 打ち間違いを直した読みの候補と、その起きにくさ（ローマ字にならずに英字が残ったとき。key_typo.h）
    std::vector<std::pair<std::wstring, float>> typo_fixes;
    // 空でなければ、この英字で始まる英単語の予測も求める（Shift で打ち始めた英字の途中）。reading は空でもよい
    std::wstring complete;
    // テキストサービスが持っている設定の版。サーバーの版と違えば、結果に設定と登録した語を付けてもらう
    uint32_t config_version = 0;
};

struct ConvertResult {
    uint32_t id = 0;
    std::wstring reading;
    std::vector<std::wstring> candidates;         // 文全体の候補（よい順）
    std::wstring clause_reading;                  // 最初の文節の読み。切れ目がなければ空
    // 最初の文節の候補。先頭は、仮表示している文全体の変換のうちその文節に当たる部分。後ろに辞書だけで変換した候補
    std::vector<std::wstring> clause_candidates;
    // 仮表示のうち、最初の文節より後ろの部分（表記）と、その読み。分からなければ空
    std::wstring clause_tail;
    std::wstring clause_tail_reading;
    // 並べ直しの結果（要求の rank に対するもの）。candidates が並べ直した順
    bool ranked = false;
    // 英単語の予測（要求の complete に対するもの。complete はその写し）。頻度の高い順で、打った語そのものは含めない
    std::wstring complete;
    std::vector<std::wstring> completions;
    // 設定と登録した語（要求の config_version がサーバーの版と違ったときだけ。has_config が true）
    bool has_config = false;
    uint32_t config_version = 0;
    ClientOptions options;
    std::vector<std::pair<std::wstring, std::wstring>> user_words;  // 読みと語
};

std::string encode(const ConvertRequest &r);
bool decode(const std::string &data, ConvertRequest &out);
std::string encode(const ConvertResult &r);
bool decode(const std::string &data, ConvertResult &out);

// パイプの名前。ログオンしているセッションごとに分ける
std::wstring pipe_name(unsigned long session_id);

}  // namespace jpkbd
