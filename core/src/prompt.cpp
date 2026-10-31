#include "prompt.h"

#include <vector>

namespace jpconv {

bool next_codepoint(std::string_view s, size_t &pos, char32_t &cp) {
    const auto b0 = static_cast<unsigned char>(s[pos]);
    int len;
    char32_t min;
    if (b0 < 0x80) { cp = b0; pos += 1; return true; }
    if ((b0 & 0xE0) == 0xC0) { len = 2; cp = b0 & 0x1F; min = 0x80; }
    else if ((b0 & 0xF0) == 0xE0) { len = 3; cp = b0 & 0x0F; min = 0x800; }
    else if ((b0 & 0xF8) == 0xF0) { len = 4; cp = b0 & 0x07; min = 0x10000; }
    else return false;
    if (pos + len > s.size()) return false;
    for (int i = 1; i < len; ++i) {
        const auto b = static_cast<unsigned char>(s[pos + i]);
        if ((b & 0xC0) != 0x80) return false;
        cp = (cp << 6) | (b & 0x3F);
    }
    if (cp < min || cp > 0x10FFFF || (cp >= 0xD800 && cp <= 0xDFFF)) return false;
    pos += len;
    return true;
}

void append_utf8(std::string &out, char32_t cp) {
    if (cp < 0x80) {
        out += static_cast<char>(cp);
    } else if (cp < 0x800) {
        out += static_cast<char>(0xC0 | (cp >> 6));
        out += static_cast<char>(0x80 | (cp & 0x3F));
    } else if (cp < 0x10000) {
        out += static_cast<char>(0xE0 | (cp >> 12));
        out += static_cast<char>(0x80 | ((cp >> 6) & 0x3F));
        out += static_cast<char>(0x80 | (cp & 0x3F));
    } else {
        out += static_cast<char>(0xF0 | (cp >> 18));
        out += static_cast<char>(0x80 | ((cp >> 12) & 0x3F));
        out += static_cast<char>(0x80 | ((cp >> 6) & 0x3F));
        out += static_cast<char>(0x80 | (cp & 0x3F));
    }
}

bool is_valid_utf8(std::string_view s) {
    size_t pos = 0;
    char32_t cp;
    while (pos < s.size()) {
        if (!next_codepoint(s, pos, cp)) return false;
    }
    return true;
}

bool contains_tag(std::string_view s) {
    size_t pos = 0;
    char32_t cp;
    while (pos < s.size()) {
        if (!next_codepoint(s, pos, cp)) return false;
        if (cp >= kTagFirst && cp <= kTagLast) return true;
    }
    return false;
}

std::string hiragana_to_katakana(std::string_view s) {
    std::string out;
    out.reserve(s.size());
    size_t pos = 0;
    char32_t cp;
    while (pos < s.size() && next_codepoint(s, pos, cp)) {
        append_utf8(out, (cp >= 0x3041 && cp <= 0x3096) ? cp + 0x60 : cp);
    }
    return out;
}

std::string sanitize_field(std::string_view s) {
    std::string out;
    out.reserve(s.size());
    size_t pos = 0;
    char32_t cp;
    while (pos < s.size() && next_codepoint(s, pos, cp)) {
        if (cp == ' ') { append_utf8(out, 0x3000); continue; }
        if (cp < 0x20 || cp == 0x7F) continue;               // 改行など
        if (cp >= kTagFirst && cp <= kTagLast) continue;     // プロンプトの文法を壊させない
        append_utf8(out, cp);
    }
    return out;
}

std::string build_prompt(const Conditions &cond, std::string_view reading_hiragana) {
    std::string p;
    const std::string profile = sanitize_field(cond.profile);
    const std::string topic = sanitize_field(cond.topic);
    const std::string style = sanitize_field(cond.style);
    const std::string preference = sanitize_field(cond.preference);
    const std::string left = sanitize_field(cond.left_context);
    const std::string right = sanitize_field(cond.right_context);
    if (!profile.empty()) { append_utf8(p, kTagProfile); p += profile; }
    if (!topic.empty()) { append_utf8(p, kTagTopic); p += topic; }
    if (!style.empty()) { append_utf8(p, kTagStyle); p += style; }
    if (!preference.empty()) { append_utf8(p, kTagPreference); p += preference; }
    if (!left.empty()) { append_utf8(p, kTagLeftContext); p += left; }
    if (!right.empty()) { append_utf8(p, kTagRightContext); p += right; }
    append_utf8(p, kTagInput);
    p += hiragana_to_katakana(sanitize_field(reading_hiragana));
    append_utf8(p, kTagOutput);
    return p;
}

std::string tail_chars(std::string_view s, size_t max_chars) {
    if (max_chars == 0) return {};
    std::vector<size_t> starts;
    size_t pos = 0;
    char32_t cp;
    while (pos < s.size()) {
        starts.push_back(pos);
        if (!next_codepoint(s, pos, cp)) break;
    }
    if (starts.size() <= max_chars) return std::string(s);
    return std::string(s.substr(starts[starts.size() - max_chars]));
}

std::string head_chars(std::string_view s, size_t max_chars) {
    size_t pos = 0;
    char32_t cp;
    for (size_t n = 0; n < max_chars && pos < s.size(); ++n) {
        if (!next_codepoint(s, pos, cp)) break;
    }
    return std::string(s.substr(0, pos));
}

}  // namespace jpconv
