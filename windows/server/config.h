// サーバーの設定ファイルと、登録した語のファイル。置き場所は %APPDATA%\JpKeyboard（Windows に依存しないので PC でも試せる）。
//
// - settings.ini：1行に「名前=値」。なければ既定値（Android 版と同じ）で作る
// - words.txt：1行に「よみ 語」（Android 版の単語の登録を、テキストで編集するときと同じ形）
// - words.json：Android 版の単語の登録画面で書き出したファイル（{"words": [{"reading": "よみ", "word": "語"}, …]}）
#pragma once

#include <string>

#include "../common/pinned_words.h"
#include "../common/protocol.h"

namespace jpkbd {

// 変換の構成。Android 版の「変換の構成」と同じ選択肢
enum class EnginePreset {
    Standard,  // 標準：xsmall が下書きを書き、small が確かめ直し、食い違ったら xsmall が書き直す
    Fast,      // 速さ重視：辞書が下書き。食い違ったら xsmall が書き直し、small が確かめ直す
    Lite,      // メモリ節約：辞書が下書き。small が確かめ直して自分で書き直す（xsmall を読み込まない）
};

struct Settings {
    EnginePreset preset = EnginePreset::Standard;
    bool typo_correction = true;  // 打ち間違いを直した候補も出す
    ClientOptions client;
};

Settings parse_settings(const std::string &utf8);

// 既定値の設定ファイルの中身（説明つき）
std::string default_settings_text();

// words.json の中身を読む。形が違えば空
UserWords parse_user_words_json(const std::string &utf8);

}  // namespace jpkbd
