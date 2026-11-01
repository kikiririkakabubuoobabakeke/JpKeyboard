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
};

struct ConvertResult {
    uint32_t id = 0;
    std::wstring reading;
    std::vector<std::wstring> candidates;         // 文全体の候補（よい順）
    std::wstring clause_reading;                  // 最初の文節の読み。切れ目がなければ空
    std::vector<std::wstring> clause_candidates;  // その読みを辞書だけで変換した候補
};

std::string encode(const ConvertRequest &r);
bool decode(const std::string &data, ConvertRequest &out);
std::string encode(const ConvertResult &r);
bool decode(const std::string &data, ConvertResult &out);

// パイプの名前。ログオンしているセッションごとに分ける
std::wstring pipe_name(unsigned long session_id);

}  // namespace jpkbd
