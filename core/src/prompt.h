// zenz-v3 のプロンプト組み立て。
// 書式は Sumire の zenz_bridge.cpp（MIT, KazumaProject/JapaneseKeyboard）と azooKey の Zenzai を参考にした。
#pragma once

#include <cstdint>
#include <string>
#include <string_view>

namespace jpconv {

// zenz が区切りに使う私用領域の文字
constexpr char32_t kTagInput = 0xEE00;
constexpr char32_t kTagOutput = 0xEE01;
constexpr char32_t kTagLeftContext = 0xEE02;
constexpr char32_t kTagProfile = 0xEE03;
constexpr char32_t kTagTopic = 0xEE04;
constexpr char32_t kTagStyle = 0xEE05;
constexpr char32_t kTagPreference = 0xEE06;
constexpr char32_t kTagRightContext = 0xEE07;
constexpr char32_t kTagFirst = 0xEE00;
constexpr char32_t kTagLast = 0xEE0F;

struct Conditions {
    std::string profile;
    std::string topic;
    std::string style;
    std::string preference;
    std::string left_context;
    std::string right_context;
};

// UTF-8 を1文字ずつ読む。不正な並びなら false
bool next_codepoint(std::string_view s, size_t &pos, char32_t &cp);
void append_utf8(std::string &out, char32_t cp);
bool is_valid_utf8(std::string_view s);
bool contains_tag(std::string_view s);

// ひらがなをカタカナに（zenz は読みをカタカナで受け取る）
std::string hiragana_to_katakana(std::string_view s);

// 利用者が入れた文字列をプロンプトに載せられる形にする。
// 区切り文字・制御文字を取り除き、半角スペースは全角に、改行は消す。不正な UTF-8 はそこで打ち切る
std::string sanitize_field(std::string_view s);

// 条件 → 左文脈 → 右文脈 → 入力 → 出力の順に並べる
std::string build_prompt(const Conditions &cond, std::string_view reading_hiragana);

// 文脈の末尾だけ・先頭だけを残す（文字数で）
std::string tail_chars(std::string_view s, size_t max_chars);
std::string head_chars(std::string_view s, size_t max_chars);

}  // namespace jpconv
