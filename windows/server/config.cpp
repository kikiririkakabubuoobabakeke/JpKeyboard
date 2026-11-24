#include "config.h"

#include <cstdlib>
#include <map>
#include <memory>

#include "../common/text.h"

namespace jpkbd {

namespace {

std::string trim(const std::string &s) {
    size_t b = 0, e = s.size();
    while (b < e && (s[b] == ' ' || s[b] == '\t' || s[b] == '\r')) ++b;
    while (e > b && (s[e - 1] == ' ' || s[e - 1] == '\t' || s[e - 1] == '\r')) --e;
    return s.substr(b, e - b);
}

bool parse_bool(const std::string &v, bool fallback) {
    if (v == "1" || v == "true" || v == "on" || v == "yes") return true;
    if (v == "0" || v == "false" || v == "off" || v == "no") return false;
    return fallback;
}

// JSON を読む（words.json に要る分だけ：オブジェクト・配列・文字列。数・真偽・null は読み飛ばす）
struct Json {
    enum class Type { Null, String, Array, Object, Other } type = Type::Null;
    std::wstring text;
    std::vector<Json> items;
    std::vector<std::pair<std::wstring, Json>> members;

    const Json *get(const std::wstring &key) const {
        for (const auto &m : members) {
            if (m.first == key) return &m.second;
        }
        return nullptr;
    }
};

class JsonReader {
public:
    explicit JsonReader(const std::string &s) : s_(s) {}

    bool parse(Json &out) {
        if (!value(out, 0)) return false;
        space();
        return pos_ == s_.size();
    }

private:
    void space() {
        while (pos_ < s_.size() && (s_[pos_] == ' ' || s_[pos_] == '\t' || s_[pos_] == '\r' || s_[pos_] == '\n')) ++pos_;
    }

    bool value(Json &out, int depth) {
        if (depth > 32) return false;
        space();
        if (pos_ >= s_.size()) return false;
        const char c = s_[pos_];
        if (c == '"') {
            out.type = Json::Type::String;
            return string(out.text);
        }
        if (c == '[') {
            out.type = Json::Type::Array;
            ++pos_;
            space();
            if (pos_ < s_.size() && s_[pos_] == ']') { ++pos_; return true; }
            while (true) {
                Json item;
                if (!value(item, depth + 1)) return false;
                out.items.push_back(std::move(item));
                space();
                if (pos_ < s_.size() && s_[pos_] == ',') { ++pos_; continue; }
                if (pos_ < s_.size() && s_[pos_] == ']') { ++pos_; return true; }
                return false;
            }
        }
        if (c == '{') {
            out.type = Json::Type::Object;
            ++pos_;
            space();
            if (pos_ < s_.size() && s_[pos_] == '}') { ++pos_; return true; }
            while (true) {
                space();
                std::wstring key;
                if (pos_ >= s_.size() || s_[pos_] != '"' || !string(key)) return false;
                space();
                if (pos_ >= s_.size() || s_[pos_] != ':') return false;
                ++pos_;
                Json v;
                if (!value(v, depth + 1)) return false;
                out.members.emplace_back(std::move(key), std::move(v));
                space();
                if (pos_ < s_.size() && s_[pos_] == ',') { ++pos_; continue; }
                if (pos_ < s_.size() && s_[pos_] == '}') { ++pos_; return true; }
                return false;
            }
        }
        // 数・true・false・null
        out.type = Json::Type::Other;
        const size_t start = pos_;
        while (pos_ < s_.size() && std::string(",]} \t\r\n").find(s_[pos_]) == std::string::npos) ++pos_;
        return pos_ > start;
    }

    static int hex(char c) {
        if (c >= '0' && c <= '9') return c - '0';
        if (c >= 'a' && c <= 'f') return c - 'a' + 10;
        if (c >= 'A' && c <= 'F') return c - 'A' + 10;
        return -1;
    }

    bool u16(uint32_t &out) {
        if (pos_ + 4 > s_.size()) return false;
        out = 0;
        for (int i = 0; i < 4; ++i) {
            const int h = hex(s_[pos_ + i]);
            if (h < 0) return false;
            out = out * 16 + static_cast<uint32_t>(h);
        }
        pos_ += 4;
        return true;
    }

    bool string(std::wstring &out) {
        ++pos_;  // "
        std::string utf8;
        while (pos_ < s_.size()) {
            const char c = s_[pos_++];
            if (c == '"') {
                out = from_utf8(utf8);
                return true;
            }
            if (c != '\\') {
                utf8 += c;
                continue;
            }
            if (pos_ >= s_.size()) return false;
            const char e = s_[pos_++];
            switch (e) {
                case 'n': utf8 += '\n'; break;
                case 't': utf8 += '\t'; break;
                case 'r': utf8 += '\r'; break;
                case 'b': utf8 += '\b'; break;
                case 'f': utf8 += '\f'; break;
                case 'u': {
                    uint32_t cp = 0;
                    if (!u16(cp)) return false;
                    // サロゲートの組
                    if (cp >= 0xD800 && cp <= 0xDBFF && pos_ + 6 <= s_.size() && s_[pos_] == '\\' && s_[pos_ + 1] == 'u') {
                        pos_ += 2;
                        uint32_t low = 0;
                        if (!u16(low)) return false;
                        cp = 0x10000 + ((cp - 0xD800) << 10) + (low - 0xDC00);
                    }
                    std::wstring w;
                    if (cp >= 0x10000 && sizeof(wchar_t) == 2) {
                        w += static_cast<wchar_t>(0xD800 + ((cp - 0x10000) >> 10));
                        w += static_cast<wchar_t>(0xDC00 + ((cp - 0x10000) & 0x3FF));
                    } else {
                        w += static_cast<wchar_t>(cp);
                    }
                    utf8 += to_utf8(w);
                    break;
                }
                default: utf8 += e; break;  // \" \\ \/
            }
        }
        return false;
    }

    const std::string &s_;
    size_t pos_ = 0;
};

std::wstring trim_w(const std::wstring &s) {
    size_t b = 0, e = s.size();
    auto sp = [](wchar_t c) { return c == L' ' || c == L'\t' || c == L'\r' || c == L'\n' || c == L'　'; };
    while (b < e && sp(s[b])) ++b;
    while (e > b && sp(s[e - 1])) --e;
    return s.substr(b, e - b);
}

}  // namespace

Settings parse_settings(const std::string &utf8) {
    Settings out;
    std::string text = utf8;
    if (text.compare(0, 3, "\xEF\xBB\xBF") == 0) text.erase(0, 3);
    size_t start = 0;
    while (start < text.size()) {
        size_t end = text.find('\n', start);
        if (end == std::string::npos) end = text.size();
        const std::string line = trim(text.substr(start, end - start));
        start = end + 1;
        if (line.empty() || line[0] == '#' || line[0] == ';') continue;
        const size_t eq = line.find('=');
        if (eq == std::string::npos) continue;
        const std::string key = trim(line.substr(0, eq));
        const std::string value = trim(line.substr(eq + 1));
        if (key == "engine") {
            if (value == "標準" || value == "standard") out.preset = EnginePreset::Standard;
            else if (value == "速さ重視" || value == "fast") out.preset = EnginePreset::Fast;
            else if (value == "メモリ節約" || value == "lite") out.preset = EnginePreset::Lite;
        } else if (key == "typo_correction") {
            out.typo_correction = parse_bool(value, out.typo_correction);
        } else if (key == "auto_commit_chars") {
            const long n = std::strtol(value.c_str(), nullptr, 10);
            if (n >= 0 && n <= 200) out.client.auto_commit_chars = static_cast<uint32_t>(n);
        } else if (key == "english_prediction") {
            out.client.english_prediction = parse_bool(value, out.client.english_prediction);
        } else if (key == "full_width_space") {
            out.client.full_width_space = parse_bool(value, out.client.full_width_space);
        } else if (key == "full_width_digits") {
            out.client.full_width_digits = parse_bool(value, out.client.full_width_digits);
        }
    }
    return out;
}

std::string default_settings_text() {
    return "# JpKeyboard の設定。書き換えると、次に変換するときから使われる\n"
           "\n"
           "# 変換の構成：標準 / 速さ重視 / メモリ節約\n"
           "engine=標準\n"
           "\n"
           "# 打ち間違いの補正：1 で使う、0 で使わない\n"
           "typo_correction=1\n"
           "\n"
           "# 入力中の読みがこの文字数を超えたら、先頭の文節を確定する。0 で確定しない\n"
           "auto_commit_chars=20\n"
           "\n"
           "# Shift で打ち始めた英字の途中に、英単語の予測を出す\n"
           "english_prediction=1\n"
           "\n"
           "# 入力中でないときの空白を全角にする\n"
           "full_width_space=0\n"
           "\n"
           "# 数字を全角で入れる\n"
           "full_width_digits=0\n"
           "\n"
           "# 登録した単語は、同じフォルダの words.txt（1行に「よみ 語」）か、\n"
           "# Android 版で書き出した words.json に置く\n";
}

UserWords parse_user_words_json(const std::string &utf8) {
    std::string text = utf8;
    if (text.compare(0, 3, "\xEF\xBB\xBF") == 0) text.erase(0, 3);
    Json root;
    if (!JsonReader(text).parse(root)) return {};
    const Json *array = root.type == Json::Type::Array ? &root : root.get(L"words");
    if (!array || array->type != Json::Type::Array) return {};
    UserWords out;
    for (const Json &e : array->items) {
        std::wstring reading, word;
        if (e.type == Json::Type::Object) {
            if (const Json *r = e.get(L"reading")) reading = r->text;
            if (const Json *w = e.get(L"word")) word = w->text;
        } else if (e.type == Json::Type::Array && e.items.size() >= 2) {
            reading = e.items[0].text;
            word = e.items[1].text;
        }
        reading = trim_w(reading);
        word = trim_w(word);
        if (!reading.empty() && !word.empty()) out.emplace_back(reading, word);
    }
    return out;
}

}  // namespace jpkbd
