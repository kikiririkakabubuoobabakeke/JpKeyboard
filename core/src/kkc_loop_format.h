#pragma once

#include <cstdint>
#include <cstdlib>
#include <cstring>
#include <map>
#include <string>
#include <variant>
#include <vector>

namespace kkcloop {

static constexpr char kKkclMagic[8] = {'K', 'K', 'C', 'L', '0', '0', '0', '1'};
static constexpr uint32_t kKkclVersion = 1;
static constexpr size_t kKkclAlign = 64;

enum KkclDtype : uint32_t {
    KKCL_DTYPE_F32 = 0,
    KKCL_DTYPE_F16 = 1,
    KKCL_DTYPE_I64 = 2,
    KKCL_DTYPE_QASYM_4 = 10,
    KKCL_DTYPE_QASYM_5 = 11,
    KKCL_DTYPE_QASYM_6 = 12,
    KKCL_DTYPE_QASYM_8 = 13,
    KKCL_DTYPE_MATQUANT_BP4 = 20,
};

enum KkclFlags : uint32_t {
    KKCL_FLAG_HAS_MATQUANT = 1u << 0,
    KKCL_FLAG_HAS_EXACT_NGRAM = 1u << 1,
};

#pragma pack(push, 1)
struct KkclFileHeader {
    char magic[8];
    uint32_t version;
    uint32_t flags;
    uint64_t header_json_off;
    uint64_t header_json_len;
    uint64_t toc_off;
    uint32_t toc_count;
    uint32_t reserved[5];
};
static_assert(sizeof(KkclFileHeader) == 64, "KkclFileHeader must be 64 bytes");

struct KkclTensorEntry {
    char name[64];
    uint32_t dtype;
    uint32_t ndim;
    uint64_t shape[4];
    uint32_t group_size;
    uint32_t reserved;
    uint64_t data_off;
    uint64_t data_bytes;
};
static_assert(sizeof(KkclTensorEntry) == 128, "KkclTensorEntry must be 128 bytes");
#pragma pack(pop)

// Minimal self-contained JSON DOM parser for .kkcl header metadata (zero external dependencies)
struct JsonValue {
    using Object = std::map<std::string, JsonValue>;
    using Array = std::vector<JsonValue>;
    std::variant<std::nullptr_t, bool, double, std::string, Array, Object> v;

    bool is_null() const { return std::holds_alternative<std::nullptr_t>(v); }
    bool is_bool() const { return std::holds_alternative<bool>(v); }
    bool is_num() const { return std::holds_alternative<double>(v); }
    bool is_str() const { return std::holds_alternative<std::string>(v); }
    bool is_arr() const { return std::holds_alternative<Array>(v); }
    bool is_obj() const { return std::holds_alternative<Object>(v); }

    bool as_bool(bool def = false) const { return is_bool() ? std::get<bool>(v) : def; }
    double as_double(double def = 0.0) const { return is_num() ? std::get<double>(v) : def; }
    int64_t as_i64(int64_t def = 0) const { return is_num() ? static_cast<int64_t>(std::get<double>(v)) : def; }
    int as_int(int def = 0) const { return static_cast<int>(as_i64(def)); }
    const std::string &as_str() const {
        static const std::string kEmpty;
        return is_str() ? std::get<std::string>(v) : kEmpty;
    }
    const Array &as_arr() const {
        static const Array kEmpty;
        return is_arr() ? std::get<Array>(v) : kEmpty;
    }
    const Object &as_obj() const {
        static const Object kEmpty;
        return is_obj() ? std::get<Object>(v) : kEmpty;
    }

    bool has(const std::string &k) const {
        return is_obj() && std::get<Object>(v).count(k) > 0;
    }
    const JsonValue &operator[](const std::string &k) const {
        static const JsonValue kNull{nullptr};
        if (!is_obj()) return kNull;
        const auto &m = std::get<Object>(v);
        auto it = m.find(k);
        return it == m.end() ? kNull : it->second;
    }
};

class JsonParser {
public:
    JsonParser(const char *s, size_t n) : s_(s), n_(n), p_(0) {}

    bool parse(JsonValue &out) {
        skip_ws();
        if (!parse_val(out)) return false;
        skip_ws();
        return p_ == n_;
    }

private:
    const char *s_;
    size_t n_;
    size_t p_;

    void skip_ws() {
        while (p_ < n_ && (s_[p_] == ' ' || s_[p_] == '\t' || s_[p_] == '\r' || s_[p_] == '\n')) ++p_;
    }

    bool consume(char c) {
        skip_ws();
        if (p_ < n_ && s_[p_] == c) { ++p_; return true; }
        return false;
    }

    static void append_utf8(std::string &out, uint32_t cp) {
        if (cp < 0x80) out.push_back(static_cast<char>(cp));
        else if (cp < 0x800) {
            out.push_back(static_cast<char>(0xC0 | (cp >> 6)));
            out.push_back(static_cast<char>(0x80 | (cp & 0x3F)));
        } else if (cp < 0x10000) {
            out.push_back(static_cast<char>(0xE0 | (cp >> 12)));
            out.push_back(static_cast<char>(0x80 | ((cp >> 6) & 0x3F)));
            out.push_back(static_cast<char>(0x80 | (cp & 0x3F)));
        } else {
            out.push_back(static_cast<char>(0xF0 | (cp >> 18)));
            out.push_back(static_cast<char>(0x80 | ((cp >> 12) & 0x3F)));
            out.push_back(static_cast<char>(0x80 | ((cp >> 6) & 0x3F)));
            out.push_back(static_cast<char>(0x80 | (cp & 0x3F)));
        }
    }

    bool parse_hex4(uint32_t &out) {
        if (p_ + 4 > n_) return false;
        uint32_t val = 0;
        for (int i = 0; i < 4; ++i) {
            char c = s_[p_++];
            val <<= 4;
            if (c >= '0' && c <= '9') val |= (c - '0');
            else if (c >= 'a' && c <= 'f') val |= (c - 'a' + 10);
            else if (c >= 'A' && c <= 'F') val |= (c - 'A' + 10);
            else return false;
        }
        out = val;
        return true;
    }

    bool parse_str(std::string &out) {
        if (!consume('"')) return false;
        out.clear();
        while (p_ < n_) {
            char c = s_[p_++];
            if (c == '"') return true;
            if (c == '\\') {
                if (p_ >= n_) return false;
                char e = s_[p_++];
                switch (e) {
                    case '"': out.push_back('"'); break;
                    case '\\': out.push_back('\\'); break;
                    case '/': out.push_back('/'); break;
                    case 'b': out.push_back('\b'); break;
                    case 'f': out.push_back('\f'); break;
                    case 'n': out.push_back('\n'); break;
                    case 'r': out.push_back('\r'); break;
                    case 't': out.push_back('\t'); break;
                    case 'u': {
                        uint32_t cp = 0;
                        if (!parse_hex4(cp)) return false;
                        if (cp >= 0xD800 && cp <= 0xDBFF && p_ + 2 <= n_ && s_[p_] == '\\' && s_[p_ + 1] == 'u') {
                            p_ += 2;
                            uint32_t lo = 0;
                            if (!parse_hex4(lo)) return false;
                            cp = 0x10000 + ((cp - 0xD800) << 10) + (lo - 0xDC00);
                        }
                        append_utf8(out, cp);
                        break;
                    }
                    default: return false;
                }
            } else {
                out.push_back(c);
            }
        }
        return false;
    }

    bool parse_num(double &out) {
        skip_ws();
        if (p_ >= n_) return false;
        const char *start = s_ + p_;
        char *end = nullptr;
        out = std::strtod(start, &end);
        if (end == start) return false;
        p_ = static_cast<size_t>(end - s_);
        return true;
    }

    bool parse_val(JsonValue &out) {
        skip_ws();
        if (p_ >= n_) return false;
        char c = s_[p_];
        if (c == '"') {
            std::string str;
            if (!parse_str(str)) return false;
            out.v = std::move(str);
            return true;
        }
        if (c == '[') {
            ++p_;
            JsonValue::Array arr;
            if (consume(']')) { out.v = std::move(arr); return true; }
            for (;;) {
                JsonValue elem;
                if (!parse_val(elem)) return false;
                arr.push_back(std::move(elem));
                if (consume(']')) break;
                if (!consume(',')) return false;
            }
            out.v = std::move(arr);
            return true;
        }
        if (c == '{') {
            ++p_;
            JsonValue::Object obj;
            if (consume('}')) { out.v = std::move(obj); return true; }
            for (;;) {
                std::string key;
                if (!parse_str(key)) return false;
                if (!consume(':')) return false;
                JsonValue val;
                if (!parse_val(val)) return false;
                obj.emplace(std::move(key), std::move(val));
                if (consume('}')) break;
                if (!consume(',')) return false;
            }
            out.v = std::move(obj);
            return true;
        }
        if (c == 't' && p_ + 4 <= n_ && std::memcmp(s_ + p_, "true", 4) == 0) {
            p_ += 4; out.v = true; return true;
        }
        if (c == 'f' && p_ + 5 <= n_ && std::memcmp(s_ + p_, "false", 5) == 0) {
            p_ += 5; out.v = false; return true;
        }
        if (c == 'n' && p_ + 4 <= n_ && std::memcmp(s_ + p_, "null", 4) == 0) {
            p_ += 4; out.v = nullptr; return true;
        }
        double num = 0.0;
        if (!parse_num(num)) return false;
        out.v = num;
        return true;
    }
};

}  // namespace kkcloop
