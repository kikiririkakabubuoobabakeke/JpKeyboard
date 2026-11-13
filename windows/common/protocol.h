// テキストサービス（各アプリに読み込まれる DLL）と変換サーバー（モデルを持つ exe）のやり取り。
// 名前付きパイプのメッセージ1つが、要求1つ・結果1つになる。文字列は UTF-8 で、長さ（u32）を前に付ける。
#pragma once

#include <cstdint>
#include <string>
#include <vector>

namespace jpkbd {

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
};

std::string encode(const ConvertRequest &r);
bool decode(const std::string &data, ConvertRequest &out);
std::string encode(const ConvertResult &r);
bool decode(const std::string &data, ConvertResult &out);

// パイプの名前。ログオンしているセッションごとに分ける
std::wstring pipe_name(unsigned long session_id);

}  // namespace jpkbd
