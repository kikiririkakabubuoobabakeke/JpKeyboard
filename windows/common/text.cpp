#include "text.h"

#include <algorithm>

namespace jpkbd {

std::string to_utf8(const std::wstring &s) {
    std::string out;
    out.reserve(s.size() * 3);
    for (size_t i = 0; i < s.size(); ++i) {
        char32_t cp = static_cast<char32_t>(s[i]);
        // wchar_t が 16 ビット（Windows）なら、サロゲートペアをまとめる
        if (sizeof(wchar_t) == 2 && cp >= 0xD800 && cp <= 0xDBFF && i + 1 < s.size()) {
            const char32_t lo = static_cast<char32_t>(s[i + 1]);
            if (lo >= 0xDC00 && lo <= 0xDFFF) {
                cp = 0x10000 + ((cp - 0xD800) << 10) + (lo - 0xDC00);
                ++i;
            }
        }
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
    return out;
}

std::wstring from_utf8(const std::string &s) {
    std::wstring out;
    out.reserve(s.size());
    size_t i = 0;
    while (i < s.size()) {
        const auto b = static_cast<unsigned char>(s[i]);
        char32_t cp;
        int n;
        if (b < 0x80) { cp = b; n = 1; }
        else if ((b & 0xE0) == 0xC0) { cp = b & 0x1F; n = 2; }
        else if ((b & 0xF0) == 0xE0) { cp = b & 0x0F; n = 3; }
        else { cp = b & 0x07; n = 4; }
        for (int k = 1; k < n && i + k < s.size(); ++k) cp = (cp << 6) | (static_cast<unsigned char>(s[i + k]) & 0x3F);
        i += n;
        if (sizeof(wchar_t) == 2 && cp >= 0x10000) {
            cp -= 0x10000;
            out += static_cast<wchar_t>(0xD800 + (cp >> 10));
            out += static_cast<wchar_t>(0xDC00 + (cp & 0x3FF));
        } else {
            out += static_cast<wchar_t>(cp);
        }
    }
    return out;
}

bool starts_with(const std::wstring &s, const std::wstring &prefix) {
    return s.size() >= prefix.size() && s.compare(0, prefix.size(), prefix) == 0;
}

std::wstring to_katakana(const std::wstring &s) {
    std::wstring out = s;
    for (auto &c : out) if (c >= L'ぁ' && c <= L'ゖ') c = static_cast<wchar_t>(c + 0x60);
    return out;
}

std::wstring to_full_width(const std::wstring &s) {
    std::wstring out = s;
    for (auto &c : out) {
        if (c == L' ') c = L'　';
        else if (c >= L'!' && c <= L'~') c = static_cast<wchar_t>(c + 0xFEE0);
    }
    return out;
}

std::wstring to_half_width(const std::wstring &s) {
    std::wstring out = s;
    for (auto &c : out) {
        if (c == L'　') c = L' ';
        else if (c >= L'！' && c <= L'～') c = static_cast<wchar_t>(c - 0xFEE0);
    }
    return out;
}

bool contains(const std::vector<std::wstring> &list, const std::wstring &s) {
    return std::find(list.begin(), list.end(), s) != list.end();
}

std::vector<std::wstring> distinct(const std::vector<std::wstring> &list) {
    std::vector<std::wstring> out;
    for (const auto &s : list) if (!contains(out, s)) out.push_back(s);
    return out;
}

}  // namespace jpkbd
