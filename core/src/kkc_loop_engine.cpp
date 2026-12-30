#include "kkc_loop.h"
#include "kkc_loop_format.h"
#include "kkc_loop_kernels.h"

#include <algorithm>
#include <atomic>
#include <chrono>
#include <cmath>
#include <cstdio>
#include <cstring>
#include <fstream>
#include <limits>
#include <memory>
#include <mutex>
#include <string>
#include <string_view>
#include <unordered_map>
#include <unordered_set>
#include <vector>

#if !defined(_WIN32)
#include <fcntl.h>
#include <sys/mman.h>
#include <sys/stat.h>
#include <unistd.h>
#endif

namespace kkcloop {

namespace {

constexpr int64_t kMask31 = 0x7FFFFFFFLL;
constexpr int64_t kBosKey = 1;

// ---- UTF-8 helpers (matching core/src/prompt.cpp) ----

bool next_codepoint(std::string_view s, size_t &pos, char32_t &cp) {
    if (pos >= s.size()) return false;
    const auto b0 = static_cast<unsigned char>(s[pos]);
    int len = 1;
    char32_t min_cp = 0;
    if (b0 < 0x80) { cp = b0; pos += 1; return true; }
    if ((b0 & 0xE0) == 0xC0) { len = 2; cp = b0 & 0x1F; min_cp = 0x80; }
    else if ((b0 & 0xF0) == 0xE0) { len = 3; cp = b0 & 0x0F; min_cp = 0x800; }
    else if ((b0 & 0xF8) == 0xF0) { len = 4; cp = b0 & 0x07; min_cp = 0x10000; }
    else { pos += 1; return false; }
    if (pos + static_cast<size_t>(len) > s.size()) { pos = s.size(); return false; }
    for (int i = 1; i < len; ++i) {
        const auto b = static_cast<unsigned char>(s[pos + i]);
        if ((b & 0xC0) != 0x80) { pos += 1; return false; }
        cp = (cp << 6) | (b & 0x3F);
    }
    if (cp < min_cp || cp > 0x10FFFF || (cp >= 0xD800 && cp <= 0xDFFF)) { pos += 1; return false; }
    pos += static_cast<size_t>(len);
    return true;
}

void append_utf8(std::string &out, char32_t cp) {
    if (cp < 0x80) {
        out.push_back(static_cast<char>(cp));
    } else if (cp < 0x800) {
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

std::string hiragana_to_katakana(std::string_view s) {
    std::string out;
    out.reserve(s.size());
    size_t pos = 0;
    char32_t cp = 0;
    while (pos < s.size()) {
        if (!next_codepoint(s, pos, cp)) continue;
        if (cp >= 0x3041 && cp <= 0x3096) cp += 0x60;
        append_utf8(out, cp);
    }
    return out;
}

std::vector<std::string> split_utf8_chars(std::string_view s) {
    std::vector<std::string> out;
    size_t pos = 0;
    char32_t cp = 0;
    while (pos < s.size()) {
        size_t start = pos;
        if (!next_codepoint(s, pos, cp)) continue;
        out.emplace_back(s.substr(start, pos - start));
    }
    return out;
}

double ms_since(std::chrono::steady_clock::time_point t0) {
    return std::chrono::duration<double, std::milli>(std::chrono::steady_clock::now() - t0).count();
}

constexpr float kExpCutoff = -22.0f;

// true when every lead byte is followed by exactly the continuation bytes it announces
bool is_valid_utf8(std::string_view s) {
    for (size_t i = 0; i < s.size();) {
        const unsigned char c = static_cast<unsigned char>(s[i]);
        const size_t n = c < 0x80 ? 1 : (c >= 0xC2 && c < 0xE0) ? 2 : (c & 0xF0) == 0xE0 ? 3 : (c >= 0xF0 && c < 0xF5) ? 4 : 0;
        if (n == 0 || i + n > s.size()) return false;
        for (size_t k = 1; k < n; ++k) {
            if ((static_cast<unsigned char>(s[i + k]) & 0xC0) != 0x80) return false;
        }
        i += n;
    }
    return true;
}

size_t count_utf8_chars(std::string_view s) {
    size_t n = 0;
    for (unsigned char c : s) {
        if ((c & 0xC0u) != 0x80u) ++n;
    }
    return n;
}

float log_sum_exp_with_max(const float *logits, int n, float mx) {
    float s = 0.0f;
    for (int i = 0; i < n; ++i) {
        const float d = logits[i] - mx;
        if (d >= kExpCutoff) s += std::exp(d);
    }
    return mx + std::log(s);
}

struct LogitsStats {
    int32_t argmax;
    float max_val;
    float lse;
};

// Bitmask of tracked sentence-level punctuation characters: 、。！？!?
uint8_t punct_mask_of_str(std::string_view s) {
    uint8_t mask = 0;
    size_t pos = 0;
    char32_t cp = 0;
    while (pos < s.size()) {
        if (!next_codepoint(s, pos, cp)) continue;
        if (cp == U'、') mask |= (1u << 0);
        else if (cp == U'。') mask |= (1u << 1);
        else if (cp == U'！') mask |= (1u << 2);
        else if (cp == U'？') mask |= (1u << 3);
        else if (cp == U'!') mask |= (1u << 4);
        else if (cp == U'?') mask |= (1u << 5);
    }
    return mask;
}

LogitsStats analyze_logits(const float *logits, int n) {
    int best = 0;
    float mx = logits[0];
    for (int i = 1; i < n; ++i) {
        if (logits[i] > mx) { mx = logits[i]; best = i; }
    }
    return {static_cast<int32_t>(best), mx, log_sum_exp_with_max(logits, n, mx)};
}

// Same as analyze_logits, but forbids choosing any token matching `forbid_mask` while preserving exact model LSE
LogitsStats analyze_logits_masked(const float *logits, int n, const uint8_t *tok_punct, uint8_t forbid_mask) {
    if (forbid_mask == 0 || !tok_punct) return analyze_logits(logits, n);
    float raw_mx = logits[0];
    int best = -1;
    float best_val = -std::numeric_limits<float>::infinity();
    for (int i = 0; i < n; ++i) {
        const float v = logits[i];
        if (v > raw_mx) raw_mx = v;
        if ((tok_punct[i] & forbid_mask) == 0 && v > best_val) {
            best_val = v;
            best = i;
        }
    }
    if (best < 0) { best = 0; best_val = logits[0]; }
    return {static_cast<int32_t>(best), best_val, log_sum_exp_with_max(logits, n, raw_mx)};
}

// 2-pass zero-alloc top-k + pruned log-sum-exp (mirroring jpconv.cpp), optionally masking forbidden punct tokens
float analyze_logits_topk_masked(const float *logits, int n, int k, int *top_out, int &top_count,
                                 const uint8_t *tok_punct, uint8_t forbid_mask) {
    k = std::min(k, n);
    top_count = 0;
    if (k <= 0) return -std::numeric_limits<float>::infinity();
    float raw_mx = -std::numeric_limits<float>::infinity();
    float thresh = -std::numeric_limits<float>::infinity();
    for (int i = 0; i < n; ++i) {
        const float v = logits[i];
        if (v > raw_mx) raw_mx = v;
        if (forbid_mask && tok_punct && (tok_punct[i] & forbid_mask) != 0) continue;
        if (top_count == k && !(v > thresh)) continue;
        int pos = top_count;
        while (pos > 0 && logits[top_out[pos - 1]] < v) --pos;
        const int shift_end = top_count < k ? top_count : k - 1;
        for (int j = shift_end; j > pos; --j) top_out[j] = top_out[j - 1];
        top_out[pos] = i;
        if (top_count < k) ++top_count;
        if (top_count == k) thresh = logits[top_out[k - 1]];
    }
    return log_sum_exp_with_max(logits, n, raw_mx);
}

int32_t argmax_masked(const float *logits, int n, const uint8_t *tok_punct, uint8_t forbid_mask) {
    int best = -1;
    float best_val = -std::numeric_limits<float>::infinity();
    for (int i = 0; i < n; ++i) {
        if (forbid_mask && tok_punct && (tok_punct[i] & forbid_mask) != 0) continue;
        if (logits[i] > best_val) { best_val = logits[i]; best = i; }
    }
    return static_cast<int32_t>(best < 0 ? 0 : best);
}

float log_sum_exp(const float *logits, int n) {
    return analyze_logits(logits, n).lse;
}

// ---- Model Config & Tokenizer ----

struct NgramCfg {
    bool enabled = false;
    std::string kind = "engram";
    std::vector<int> orders;
    int heads = 4;
    int dim = 32;
    int regions = 1;
    std::string in_keys = "top1";
    bool conv = true;
    std::vector<int> layers;
    std::string in_loop = "every";
    int exact_heads = 2;
    int64_t exact_count = 0;
    int64_t ng_rows_region = 0;
    int max_order = 4;
};

struct LoopCfg {
    int prelude = 0;
    int recur = 0;
    int coda = 0;
    int T = 1;
    std::string granularity = "block";
    bool kv_share = false;
    bool step_emb = false;
};

struct ModelCfg {
    int vocab_size = 0;
    int d_model = 0;
    int n_layers = 0;
    int n_unique = 0;
    int n_heads = 0;
    int n_kv_heads = 0;
    int head_dim = 0;
    int ffn_dim = 0;
    float rope_theta = 10000.0f;
    float rope_frac = 1.0f;
    int rot_dim = 0;
    float norm_eps = 1e-5f;
    std::vector<std::string> layer_types;
    int window = 64;
    bool gated_attn = false;
    bool qk_norm = false;
    std::string canon;
    bool has_canon_a = false;
    bool has_canon_c = false;
    int entropy_buckets = 8;
    bool prefix_token = false;
    bool attn_res = false;
    bool value_residual = false;
    NgramCfg ngram;
    LoopCfg loop;

    std::vector<int> sched;
    std::vector<int> iters;
    std::vector<bool> is_rec_unique;
    std::vector<int> slot_of_sched;
    int n_kv_slots = 0;
};

struct Tokenizer {
    std::vector<std::string> tokens;
    std::vector<std::string> types;  // special, byte, char, word
    std::vector<uint8_t> tok_punct_mask;  // per-token bitmask of 、。！？!?
    std::unordered_map<std::string, int32_t> char2id;
    std::unordered_map<std::string, int32_t> word2id;
    std::unordered_map<std::string, int32_t> cls2id;
    std::vector<int32_t> slot_ids;
    std::unordered_map<int32_t, int> slot_id_to_idx;
    size_t max_word_bytes = 0;

    int32_t pad = 0, bos = 1, eos = 2, unk = 3, byte0 = 106;
    int32_t sp_ent = -1, sp_yomi = -1, sp_sub = -1, sp_ex = -1, sp_var = -1;
    int32_t sp_lctx = -1, sp_rctx = -1, sp_hyp = -1, sp_in = -1, sp_out = -1;
    int32_t sp_newline = -1, sp_tab = -1, sp_prefix = -1, sp_final = -1;

    void encode_chars(std::string_view s, std::vector<int32_t> &out) const {
        size_t pos = 0;
        char32_t cp = 0;
        while (pos < s.size()) {
            size_t start = pos;
            if (!next_codepoint(s, pos, cp)) continue;
            if (cp == '\n') { out.push_back(sp_newline); continue; }
            if (cp == '\t') { out.push_back(sp_tab); continue; }
            std::string ch(s.substr(start, pos - start));
            auto it = char2id.find(ch);
            if (it != char2id.end()) {
                out.push_back(it->second);
            } else {
                for (unsigned char b : ch) out.push_back(byte0 + static_cast<int32_t>(b));
            }
        }
    }

    void encode_node(std::string_view s, std::vector<int32_t> &out) const {
        if (!word2id.empty()) {
            auto it = word2id.find(std::string(s));
            if (it != word2id.end()) {
                out.push_back(it->second);
                return;
            }
        }
        encode_chars(s, out);
    }

    // Greedy longest-word tokenization for free text (lctx / hyp); identical to char-level when word2id is empty.
    void encode_text(std::string_view s, std::vector<int32_t> &out) const {
        if (word2id.empty()) {
            encode_chars(s, out);
            return;
        }
        auto chars = split_utf8_chars(s);
        size_t i = 0;
        while (i < chars.size()) {
            size_t best_j = 0;
            int32_t best_id = -1;
            std::string acc;
            for (size_t j = i; j < chars.size() && acc.size() + chars[j].size() <= max_word_bytes; ++j) {
                acc += chars[j];
                if (j > i) {
                    auto it = word2id.find(acc);
                    if (it != word2id.end()) { best_j = j; best_id = it->second; }
                }
            }
            if (best_id >= 0) {
                out.push_back(best_id);
                i = best_j + 1;
            } else {
                encode_chars(chars[i], out);
                ++i;
            }
        }
    }

    int32_t cls_token(const std::string &cls) const {
        auto it = cls2id.find(cls);
        if (it != cls2id.end()) return it->second;
        auto ot = cls2id.find("その他");
        return ot != cls2id.end() ? ot->second : unk;
    }

    // Characters that `id` adds to the decoded text. Characters outside the vocabulary (e.g. "・", "『") are written as
    // UTF-8 byte tokens named "<0xE3>": only the lead byte counts, never the length of the token name.
    size_t output_chars(int32_t id, const std::string (&slot_surfaces)[16]) const {
        if (id < 0 || static_cast<size_t>(id) >= tokens.size()) return 0;
        const std::string &ty = types[static_cast<size_t>(id)];
        if (ty == "byte") return ((id - byte0) & 0xC0) == 0x80 ? 0 : 1;
        if (id == sp_newline || id == sp_tab) return 1;
        auto sit = slot_id_to_idx.find(id);
        if (sit != slot_id_to_idx.end() && !slot_surfaces[sit->second].empty()) {
            return count_utf8_chars(slot_surfaces[sit->second]);
        }
        // Other special tokens are not written by decode()
        if (sit == slot_id_to_idx.end() && ty != "char" && ty != "word") return 0;
        return count_utf8_chars(tokens[static_cast<size_t>(id)]);
    }

    std::string decode(const std::vector<int32_t> &ids, const std::string (&slot_surfaces)[16]) const {
        std::string out;
        std::string byte_buf;
        auto flush_bytes = [&] {
            if (!byte_buf.empty()) {
                out += byte_buf;
                byte_buf.clear();
            }
        };
        for (int32_t id : ids) {
            if (id < 0 || static_cast<size_t>(id) >= tokens.size()) continue;
            const std::string &ty = types[static_cast<size_t>(id)];
            if (ty == "byte") {
                byte_buf.push_back(static_cast<char>(id - byte0));
                continue;
            }
            flush_bytes();
            if (ty == "char" || ty == "word") {
                out += tokens[static_cast<size_t>(id)];
            } else if (id == sp_newline) {
                out.push_back('\n');
            } else if (id == sp_tab) {
                out.push_back('\t');
            } else {
                auto sit = slot_id_to_idx.find(id);
                if (sit != slot_id_to_idx.end()) {
                    const std::string &surf = slot_surfaces[sit->second];
                    out += surf.empty() ? tokens[static_cast<size_t>(id)] : surf;
                }
            }
        }
        flush_bytes();
        return out;
    }
};

// ---- Weight bindings for fast direct pointer access ----

struct BlockWeights {
    const float *n1_w = nullptr;
    TensorView qkv_w;
    TensorView o_w;
    TensorView gate_w;
    const float *gate_b = nullptr;
    const float *q_norm_w = nullptr;
    const float *k_norm_w = nullptr;
    const float *n2_w = nullptr;
    TensorView up_w;
    TensorView down_w;
    const float *canonA_w = nullptr;  // [4, d]
    const float *canonC_w = nullptr;  // [4, d]
    bool has_attn = true;
};

struct EngramWeights {
    bool present = false;
    TensorView wk_w;
    TensorView wv_w;
    const float *nq_w = nullptr;
    const float *nk_w = nullptr;
    const float *conv_w = nullptr;  // [4, d]
};

struct AttnResWeights {
    const float *norm_w = nullptr;
    const float *q = nullptr;
    const float *bias = nullptr;
    int bias_len = 0;
};

}  // namespace

}  // namespace kkcloop

// ------------------------------------------------------------------ C struct definitions

struct kkc_loop_model {
    // Backing memory (mmap or heap buffer)
    void *mmap_raw = nullptr;
    size_t mmap_raw_size = 0;
    uint8_t *mapped_base = nullptr;
    size_t mapped_size = 0;
    bool is_mmap = false;
#if !defined(_WIN32)
    int mmap_fd = -1;
#endif
    std::vector<uint8_t> heap_buf;

    kkcloop::ModelCfg cfg;
    kkcloop::Tokenizer tok;
    std::string quant_mode;
    bool has_matquant = false;
    bool has_exact_ngram = false;

    std::unordered_map<std::string, kkcloop::TensorView> tensors;
    // ループ層のビット面を読み込み時に展開したもの（TensorView::unpacked の実体）
    std::vector<std::unique_ptr<uint8_t[]>> unpacked;

    // Fast bound pointers
    kkcloop::TensorView embed_w;
    const float *ent_emb_w = nullptr;  // [entropy_buckets, d]
    const float *final_norm_w = nullptr;
    std::vector<kkcloop::BlockWeights> blocks;
    std::vector<kkcloop::EngramWeights> engrams;  // indexed by unique layer u
    const float *loop_step_emb = nullptr;         // [max_T, d]
    int step_emb_max_T = 0;
    std::vector<const float *> iter_norm1;        // [u] -> [max_T, d]
    std::vector<const float *> iter_norm2;        // [u] -> [max_T, d]
    std::vector<kkcloop::AttnResWeights> attn_res;

    kkcloop::TensorView ng_table;
    const int64_t *ng_meta = nullptr;             // [L, 4]
    int ng_L = 0;
    const int64_t *ng_exact_keys = nullptr;       // [E]
    int64_t ng_exact_E = 0;
    int32_t slot0 = -1;

    std::vector<float> rope_inv_freq;             // [rot_dim / 2]

    std::unique_ptr<kkcloop::ThreadPool> pool;
    std::mutex infer_mutex;
    std::atomic<uint64_t> cancel_gen{0};

    ~kkc_loop_model() {
#if !defined(_WIN32)
        if (is_mmap && mmap_raw) {
            munmap(mmap_raw, mmap_raw_size);
        }
        if (mmap_fd >= 0) {
            close(mmap_fd);
        }
#endif
    }
};

struct kkc_loop_session {
    kkc_loop_model *model = nullptr;
    int max_ctx = 512;
    int len = 0;
    bool fp16_kv = false;

    // KV caches: either FP32 (k_cache/v_cache) or FP16 (k_cache_f16/v_cache_f16)
    std::vector<std::vector<float>> k_cache;
    std::vector<std::vector<float>> v_cache;
    std::vector<std::vector<uint16_t>> k_cache_f16;
    std::vector<std::vector<uint16_t>> v_cache_f16;

    // Per-scheduled-layer causal conv histories: [n_sched][max_ctx * d_model] (empty if unused)
    std::vector<std::vector<float>> hist_canon_a;
    std::vector<std::vector<float>> hist_canon_c;
    std::vector<std::vector<float>> hist_engram;

    std::vector<int8_t> seg_hist;
    std::vector<int32_t> key_hist;

    // Prefix cache tracking for automatic O(1) prefix KV reuse
    std::vector<int32_t> cached_alt_ids;  // [len * 3]
    std::vector<float> cached_alt_w;      // [len * 3]
    std::vector<int8_t> cached_seg;       // [len]
    std::vector<int> cached_step_bits;

    // Precomputed RoPE tables for [0 .. max_ctx)
    std::vector<float> rope_cos_table;
    std::vector<float> rope_sin_table;

    // Scratch buffers reused across forward calls (avoid allocations per token!)
    std::vector<float> buf_x;
    std::vector<float> buf_h;
    std::vector<float> buf_h2;
    std::vector<float> buf_tmp_emb;
    std::vector<float> buf_qkv;
    std::vector<float> buf_attn_out;
    std::vector<float> buf_gate;
    std::vector<float> buf_ffn_up;
    std::vector<float> buf_ffn_mid;
    std::vector<float> buf_ffn_out;
    std::vector<float> buf_mem;
    std::vector<float> buf_mem2;
    std::vector<float> buf_ek;
    std::vector<float> buf_ev;
    std::vector<float> buf_eu;
    std::vector<float> buf_cos;
    std::vector<float> buf_sin;
    std::vector<float> buf_scores;
    std::vector<float> buf_logits;
    std::vector<std::vector<float>> buf_states;
};

namespace kkcloop {

namespace {

const float *require_f32(const kkc_loop_model *m, const std::string &name) {
    auto it = m->tensors.find(name);
    if (it == m->tensors.end() || it->second.dtype != KKCL_DTYPE_F32) return nullptr;
    return reinterpret_cast<const float *>(it->second.data);
}

TensorView get_tensor(const kkc_loop_model *m, const std::string &name) {
    auto it = m->tensors.find(name);
    return it == m->tensors.end() ? TensorView{} : it->second;
}

void build_schedule(ModelCfg &cfg) {
    const auto &lp = cfg.loop;
    cfg.sched.clear();
    cfg.iters.clear();
    if (lp.recur <= 0) {
        if (lp.granularity == "immediate" && lp.T > 1) {
            for (int i = 0; i < cfg.n_layers; ++i)
                for (int t = 0; t < lp.T; ++t) cfg.sched.push_back(i);
        } else {
            for (int i = 0; i < cfg.n_layers; ++i) cfg.sched.push_back(i);
        }
    } else {
        for (int i = 0; i < lp.prelude; ++i) cfg.sched.push_back(i);
        if (lp.granularity == "immediate") {
            for (int i = lp.prelude; i < lp.prelude + lp.recur; ++i)
                for (int t = 0; t < lp.T; ++t) cfg.sched.push_back(i);
        } else {
            for (int t = 0; t < lp.T; ++t)
                for (int i = lp.prelude; i < lp.prelude + lp.recur; ++i) cfg.sched.push_back(i);
        }
        for (int i = lp.prelude + lp.recur; i < lp.prelude + lp.recur + lp.coda; ++i) cfg.sched.push_back(i);
    }

    std::vector<int> counts(static_cast<size_t>(cfg.n_unique), 0);
    for (int u : cfg.sched) {
        cfg.iters.push_back(counts[static_cast<size_t>(u)]++);
    }

    cfg.is_rec_unique.assign(static_cast<size_t>(cfg.n_unique), false);
    if (lp.recur > 0) {
        for (int u = lp.prelude; u < lp.prelude + lp.recur; ++u) cfg.is_rec_unique[static_cast<size_t>(u)] = true;
    } else if (lp.granularity == "immediate" && lp.T > 1) {
        for (int u = 0; u < cfg.n_unique; ++u) cfg.is_rec_unique[static_cast<size_t>(u)] = true;
    }

    cfg.slot_of_sched.resize(cfg.sched.size());
    std::unordered_map<int, int> seen_rec;
    int next_slot = 0;
    for (size_t si = 0; si < cfg.sched.size(); ++si) {
        int u = cfg.sched[si];
        if (lp.kv_share && cfg.is_rec_unique[static_cast<size_t>(u)]) {
            auto it = seen_rec.find(u);
            if (it == seen_rec.end()) {
                seen_rec[u] = next_slot;
                cfg.slot_of_sched[si] = next_slot++;
            } else {
                cfg.slot_of_sched[si] = it->second;
            }
        } else {
            cfg.slot_of_sched[si] = next_slot++;
        }
    }
    cfg.n_kv_slots = next_slot;
}

bool parse_header(const JsonValue &root, kkc_loop_model *m) {
    if (!root.is_obj()) return false;
    m->quant_mode = root["quant_mode"].as_str();

    const JsonValue &jc = root["config"];
    if (!jc.is_obj()) return false;
    ModelCfg &c = m->cfg;
    c.vocab_size = jc["vocab_size"].as_int();
    c.d_model = jc["d_model"].as_int();
    c.n_layers = jc["n_layers"].as_int();
    c.n_heads = jc["n_heads"].as_int();
    c.n_kv_heads = jc["n_kv_heads"].as_int(c.n_heads);
    c.head_dim = jc["head_dim"].as_int();
    c.ffn_dim = jc["ffn_dim"].as_int();
    if (c.ffn_dim <= 0) {
        double fm = jc["ffn_mult"].as_double(8.0 / 3.0);
        c.ffn_dim = static_cast<int>(std::llround(fm * c.d_model / 64.0)) * 64;
    }
    c.rope_theta = static_cast<float>(jc["rope_theta"].as_double(10000.0));
    c.rope_frac = static_cast<float>(jc["rope_frac"].as_double(1.0));
    c.rot_dim = (static_cast<int>(c.head_dim * c.rope_frac) / 2) * 2;
    c.norm_eps = static_cast<float>(jc["norm_eps"].as_double(1e-5));
    c.window = jc["window"].as_int(64);
    c.gated_attn = jc["gated_attn"].as_bool(false);
    c.qk_norm = jc["qk_norm"].as_bool(false);
    c.canon = jc["canon"].as_str();
    c.has_canon_a = c.canon.find('A') != std::string::npos;
    c.has_canon_c = c.canon.find('C') != std::string::npos;
    c.entropy_buckets = jc["entropy_buckets"].as_int(8);
    c.prefix_token = jc["prefix_token"].as_bool(false);
    c.attn_res = jc["attn_res"].as_bool(false);
    c.value_residual = jc["value_residual"].as_bool(false);

    const JsonValue &jl = jc["loop"];
    c.loop.prelude = jl["prelude"].as_int(0);
    c.loop.recur = jl["recur"].as_int(0);
    c.loop.coda = jl["coda"].as_int(0);
    c.loop.T = jl["T"].as_int(1);
    c.loop.granularity = jl["granularity"].is_str() ? jl["granularity"].as_str() : "block";
    c.loop.kv_share = jl["kv_share"].as_bool(false);
    c.loop.step_emb = jl["step_emb"].as_bool(false);

    c.n_unique = jc["n_unique"].as_int(c.loop.recur > 0 ? (c.loop.prelude + c.loop.recur + c.loop.coda) : c.n_layers);
    if (jc["layer_types"].is_arr() && !jc["layer_types"].as_arr().empty()) {
        for (const auto &v : jc["layer_types"].as_arr()) c.layer_types.push_back(v.as_str());
    } else {
        c.layer_types.assign(static_cast<size_t>(c.n_unique), "global");
    }

    const JsonValue &jng = jc["ngram"];
    c.ngram.enabled = jng["enabled"].as_bool(false);
    c.ngram.kind = jng["kind"].is_str() ? jng["kind"].as_str() : "engram";
    if (jng["orders"].is_arr()) {
        for (const auto &v : jng["orders"].as_arr()) c.ngram.orders.push_back(v.as_int());
    }
    c.ngram.max_order = 1;
    for (int o : c.ngram.orders) if (o > c.ngram.max_order) c.ngram.max_order = o;
    c.ngram.heads = jng["heads"].as_int(4);
    c.ngram.dim = jng["dim"].as_int(32);
    c.ngram.regions = jng["regions"].as_int(1);
    c.ngram.in_keys = jng["in_keys"].is_str() ? jng["in_keys"].as_str() : "top1";
    c.ngram.conv = jng["conv"].as_bool(true);
    if (jng["layers"].is_arr()) {
        for (const auto &v : jng["layers"].as_arr()) c.ngram.layers.push_back(v.as_int());
    }
    c.ngram.in_loop = jng["in_loop"].is_str() ? jng["in_loop"].as_str() : "every";
    c.ngram.exact_heads = jng["exact_heads"].as_int(2);
    c.ngram.exact_count = jng["exact_count"].as_i64(0);
    c.ngram.ng_rows_region = jng["ng_rows_region"].as_i64(0);

    build_schedule(c);

    // Tokenizer
    const JsonValue &jt = root["tokenizer"];
    if (!jt.is_obj()) return false;
    Tokenizer &tk = m->tok;
    const auto &jtoks = jt["tokens"].as_arr();
    const auto &jtypes = jt["types"].as_arr();
    if (jtoks.size() != jtypes.size() || jtoks.empty()) return false;
    tk.tokens.reserve(jtoks.size());
    tk.types.reserve(jtypes.size());
    for (size_t i = 0; i < jtoks.size(); ++i) {
        tk.tokens.push_back(jtoks[i].as_str());
        tk.types.push_back(jtypes[i].as_str());
        const auto &ty = tk.types.back();
        const auto &tstr = tk.tokens.back();
        if (ty == "char") {
            tk.char2id[tstr] = static_cast<int32_t>(i);
        } else if (ty == "word") {
            tk.word2id[tstr] = static_cast<int32_t>(i);
            if (tstr.size() > tk.max_word_bytes) tk.max_word_bytes = tstr.size();
        }
    }
    for (size_t k = 0; k < jt["slot_ids"].as_arr().size(); ++k) {
        int32_t sid = jt["slot_ids"].as_arr()[k].as_int();
        tk.slot_ids.push_back(sid);
        tk.slot_id_to_idx[sid] = static_cast<int>(k);
    }
    m->slot0 = tk.slot_ids.empty() ? -1 : tk.slot_ids[0];

    const JsonValue &jsp = jt["special_ids"];
    tk.pad = jsp["pad"].as_int(0);
    tk.bos = jsp["bos"].as_int(1);
    tk.eos = jsp["eos"].as_int(2);
    tk.unk = jsp["unk"].as_int(3);
    tk.byte0 = jsp["byte0"].as_int(106);
    tk.sp_ent = jsp["ent"].as_int(-1);
    tk.sp_yomi = jsp["yomi"].as_int(-1);
    tk.sp_sub = jsp["sub"].as_int(-1);
    tk.sp_ex = jsp["ex"].as_int(-1);
    tk.sp_var = jsp["var"].as_int(-1);
    tk.sp_lctx = jsp["lctx"].as_int(-1);
    tk.sp_rctx = jsp["rctx"].as_int(-1);
    if (tk.sp_rctx < 0) {
        for (size_t i = 0; i < tk.tokens.size(); ++i) {
            if (tk.tokens[i] == "<reserved_4>") { tk.sp_rctx = static_cast<int32_t>(i); break; }
        }
    }
    tk.sp_hyp = jsp["hyp"].as_int(-1);
    tk.sp_in = jsp["in"].as_int(-1);
    tk.sp_out = jsp["out"].as_int(-1);
    tk.sp_newline = jsp["newline"].as_int(-1);
    tk.sp_tab = jsp["tab"].as_int(-1);
    tk.sp_prefix = jsp["prefix_mode"].as_int(-1);
    tk.sp_final = jsp["final_mode"].as_int(-1);

    for (const auto &kv : jt["cls_ids"].as_obj()) {
        tk.cls2id[kv.first] = kv.second.as_int();
    }

    // Precompute per-token punctuation bitmask (、。！？!?) for unprompted punctuation suppression
    tk.tok_punct_mask.assign(static_cast<size_t>(std::max<int>(c.vocab_size, static_cast<int>(tk.tokens.size()))), 0);
    for (size_t i = 0; i < tk.tokens.size(); ++i) {
        if (tk.types[i] != "special" && tk.types[i] != "byte") {
            tk.tok_punct_mask[i] = punct_mask_of_str(tk.tokens[i]);
        }
    }
    if (tk.byte0 >= 0) {
        if (static_cast<size_t>(tk.byte0 + 0x21) < tk.tok_punct_mask.size()) {
            tk.tok_punct_mask[static_cast<size_t>(tk.byte0 + 0x21)] |= (1u << 4);  // '!'
        }
        if (static_cast<size_t>(tk.byte0 + 0x3F) < tk.tok_punct_mask.size()) {
            tk.tok_punct_mask[static_cast<size_t>(tk.byte0 + 0x3F)] |= (1u << 5);  // '?'
        }
    }

    // RoPE inverse frequencies
    const int half = c.rot_dim / 2;
    m->rope_inv_freq.resize(static_cast<size_t>(half));
    for (int i = 0; i < half; ++i) {
        m->rope_inv_freq[static_cast<size_t>(i)] =
            1.0f / std::pow(c.rope_theta, static_cast<float>(2 * i) / static_cast<float>(c.rot_dim));
    }
    return true;
}

bool bind_weights(kkc_loop_model *m) {
    const ModelCfg &c = m->cfg;
    m->embed_w = get_tensor(m, "embed.weight");
    m->ent_emb_w = require_f32(m, "ent_emb.weight");
    m->final_norm_w = require_f32(m, "norm.weight");
    if (!m->embed_w.valid() || !m->ent_emb_w || !m->final_norm_w) return false;

    m->blocks.resize(static_cast<size_t>(c.n_unique));
    for (int u = 0; u < c.n_unique; ++u) {
        BlockWeights &bw = m->blocks[static_cast<size_t>(u)];
        std::string p = "blocks." + std::to_string(u) + ".";
        bw.has_attn = (c.layer_types[static_cast<size_t>(u)] != "none");
        if (bw.has_attn) {
            bw.n1_w = require_f32(m, p + "n1.weight");
            bw.qkv_w = get_tensor(m, p + "attn.qkv.weight");
            bw.o_w = get_tensor(m, p + "attn.o.weight");
            if (!bw.n1_w || !bw.qkv_w.valid() || !bw.o_w.valid()) return false;
            if (c.gated_attn) {
                bw.gate_w = get_tensor(m, p + "attn.gate.weight");
                bw.gate_b = require_f32(m, p + "attn.gate.bias");
            }
            if (c.qk_norm) {
                bw.q_norm_w = require_f32(m, p + "attn.q_norm.weight");
                bw.k_norm_w = require_f32(m, p + "attn.k_norm.weight");
            }
            if (c.has_canon_a) {
                bw.canonA_w = require_f32(m, p + "canonA.w");
                if (!bw.canonA_w) return false;
            }
        }
        bw.n2_w = require_f32(m, p + "n2.weight");
        bw.up_w = get_tensor(m, p + "up.weight");
        bw.down_w = get_tensor(m, p + "down.weight");
        if (!bw.n2_w || !bw.up_w.valid() || !bw.down_w.valid()) return false;
        if (c.has_canon_c) {
            bw.canonC_w = require_f32(m, p + "canonC.w");
            if (!bw.canonC_w) return false;
        }
    }

    // Engram
    m->engrams.resize(static_cast<size_t>(c.n_unique));
    if (c.ngram.enabled) {
        m->ng_table = get_tensor(m, "ng_table");
        auto mt = get_tensor(m, "ng_meta");
        if (!m->ng_table.valid() || !mt.valid() || mt.dtype != KKCL_DTYPE_I64) return false;
        m->ng_meta = reinterpret_cast<const int64_t *>(mt.data);
        m->ng_L = static_cast<int>(mt.rows());

        auto ex = get_tensor(m, "ng_exact_keys");
        if (ex.valid() && ex.dtype == KKCL_DTYPE_I64 && ex.rows() > 0) {
            m->ng_exact_keys = reinterpret_cast<const int64_t *>(ex.data);
            m->ng_exact_E = static_cast<int64_t>(ex.rows());
            m->has_exact_ngram = true;
        }
        for (int u : c.ngram.layers) {
            if (u < 0 || u >= c.n_unique) return false;
            EngramWeights &ew = m->engrams[static_cast<size_t>(u)];
            std::string p = "engram." + std::to_string(u) + ".";
            ew.present = true;
            ew.wv_w = get_tensor(m, p + "wv.weight");
            if (!ew.wv_w.valid()) return false;
            if (c.ngram.kind == "engram") {
                ew.wk_w = get_tensor(m, p + "wk.weight");
                ew.nq_w = require_f32(m, p + "nq.weight");
                ew.nk_w = require_f32(m, p + "nk.weight");
                if (!ew.wk_w.valid() || !ew.nq_w || !ew.nk_w) return false;
                if (c.ngram.conv) {
                    ew.conv_w = require_f32(m, p + "conv.w");
                    if (!ew.conv_w) return false;
                }
            }
        }
    }

    // StepEmb + iter_norm
    m->iter_norm1.assign(static_cast<size_t>(c.n_unique), nullptr);
    m->iter_norm2.assign(static_cast<size_t>(c.n_unique), nullptr);
    if (c.loop.step_emb) {
        auto se = get_tensor(m, "loop_step_emb");
        if (se.valid() && se.dtype == KKCL_DTYPE_F32) {
            m->loop_step_emb = reinterpret_cast<const float *>(se.data);
            m->step_emb_max_T = static_cast<int>(se.rows());
            for (int u = 0; u < c.n_unique; ++u) {
                if (!c.is_rec_unique[static_cast<size_t>(u)]) continue;
                m->iter_norm1[static_cast<size_t>(u)] = require_f32(m, "iter_norm1." + std::to_string(u));
                m->iter_norm2[static_cast<size_t>(u)] = require_f32(m, "iter_norm2." + std::to_string(u));
            }
        }
    }

    // AttnRes pools
    if (c.attn_res) {
        for (size_t idx = 0;; ++idx) {
            std::string p = "attn_res_pools." + std::to_string(idx) + ".";
            auto qv = get_tensor(m, p + "q");
            if (!qv.valid()) break;
            auto bv = get_tensor(m, p + "bias");
            const float *nw = require_f32(m, p + "norm.weight");
            if (!bv.valid() || !nw) return false;
            AttnResWeights ar;
            ar.norm_w = nw;
            ar.q = reinterpret_cast<const float *>(qv.data);
            ar.bias = reinterpret_cast<const float *>(bv.data);
            ar.bias_len = static_cast<int>(bv.rows());
            m->attn_res.push_back(ar);
        }
        if (m->attn_res.empty()) return false;
    }

    return true;
}

// ---- Forward primitives ----

void apply_rope_vec(float *vec, const float *cos_p, const float *sin_p, int rot_dim) {
    const int half = rot_dim / 2;
    for (int i = 0; i < half; ++i) {
        float a = vec[i];
        float b = vec[i + half];
        float c = cos_p[i];
        float s = sin_p[i];
        vec[i] = a * c - b * s;
        vec[i + half] = b * c + a * s;
    }
}

// トークンごとに独立した計算を手分けする
template <typename Fn>
void for_tokens(ThreadPool &pool, int M, Fn &&fn) {
    pool.parallel_for(static_cast<size_t>(M), 4, [&](int, size_t a, size_t b) {
        for (size_t t = a; t < b; ++t) fn(static_cast<int>(t));
    });
}

// 枝分かれした続きを1回の forward にまとめるときの、各トークンの位置と祖先。
// 文の中での位置 j の祖先は、j < shared[t] ならセッションの j 番目、それ以降は chain に並べた番地にある。
struct TreeLayout {
    const int *pos;     // [M] 文の中での位置
    const int *shared;  // [M] セッションの先頭からそのまま続いている長さ
    const int *chain;   // [M * stride] 位置 shared[t] から pos[t] まで（自分を含む）の番地
    int stride;
};

// M 個の新しいトークンの t 番目から見た祖先の番地。tree がなければ一直線に並んでいる
struct Ancestry {
    int pos;
    int shared;
    const int *chain;
    Ancestry(const TreeLayout *tree, int cur_len, int t)
        : pos(tree ? tree->pos[t] : cur_len + t),
          shared(tree ? tree->shared[t] : cur_len + t + 1),
          chain(tree ? tree->chain + static_cast<size_t>(t) * tree->stride : nullptr) {}
    int at(int j) const { return j < shared ? j : chain[j - shared]; }
};

void causal_taps_step(ThreadPool &pool, const float *x, int M, int d, int cur_len, int max_ctx,
                      const float *w, int taps, int dil, bool act_silu,
                      std::vector<float> &hist, float *out_residual, const TreeLayout *tree) {
    // 1. Write new inputs into causal history buffer first
    for_tokens(pool, M, [&](int m) {
        int p = std::min(cur_len + m, max_ctx - 1);
        std::memcpy(hist.data() + static_cast<size_t>(p) * d, x + static_cast<size_t>(m) * d, static_cast<size_t>(d) * sizeof(float));
    });
    // 2. Compute depthwise causal conv + residual add: out = x + (silu(conv) or conv)
    for_tokens(pool, M, [&](int m) {
        float conv_stack[1024];
        std::vector<float> conv_heap;
        float *conv = conv_stack;
        if (d > 1024) {
            conv_heap.resize(static_cast<size_t>(d));
            conv = conv_heap.data();
        }
        const Ancestry anc(tree, cur_len, m);
        const int p = anc.pos;
        float *yo = out_residual + static_cast<size_t>(m) * d;
        const float *xm = x + static_cast<size_t>(m) * d;
        const float *w0 = w;
        const float *h0 = hist.data() + static_cast<size_t>(std::min(anc.at(p), max_ctx - 1)) * d;
        for (int i = 0; i < d; ++i) conv[i] = h0[i] * w0[i];
        for (int j = 1; j < taps; ++j) {
            int sp = p - j * dil;
            if (sp < 0) break;
            const float *wj = w + static_cast<size_t>(j) * d;
            const float *hj = hist.data() + static_cast<size_t>(std::min(anc.at(sp), max_ctx - 1)) * d;
            for (int i = 0; i < d; ++i) conv[i] += hj[i] * wj[i];
        }
        if (act_silu) {
            for (int i = 0; i < d; ++i) {
                float v = conv[i];
                yo[i] = xm[i] + v / (1.0f + std::exp(-v));
            }
        } else {
            for (int i = 0; i < d; ++i) {
                yo[i] = xm[i] + conv[i];
            }
        }
    });
}

void gather_ngram_step(const kkc_loop_model *m,
                       const std::vector<int32_t> &key_hist,
                       int cur_len, int M,
                       const int8_t *seg,
                       const int32_t *cur_keys_override,
                       float *mem_out, const TreeLayout *tree) {
    const NgramCfg &g = m->cfg.ngram;
    const int L = m->ng_L;
    const int D = g.dim;
    const int mem_dim = L * D;
    const int maxn = g.max_order;
    const int64_t E = m->ng_exact_E;
    const int64_t exact_total_rows = E * static_cast<int64_t>(g.exact_heads);
    const int n_ord = static_cast<int>(g.orders.size());

    int64_t prev_stack[16];
    int64_t idx_stack[64];
    std::vector<int64_t> prev_heap, idx_heap;
    int64_t *prev = prev_stack;
    int64_t *idx = idx_stack;
    if (maxn > 16) { prev_heap.resize(static_cast<size_t>(maxn)); prev = prev_heap.data(); }
    if (L > 64) { idx_heap.resize(static_cast<size_t>(L)); idx = idx_heap.data(); }

    for (int t = 0; t < M; ++t) {
        const Ancestry anc(tree, cur_len, t);
        const int p = anc.pos;
        const int64_t reg = (g.regions == 2 && seg[t] == KKC_SEG_IN) ? 1LL : 0LL;

        for (int j = 0; j < maxn; ++j) {
            if (p >= j) {
                if (j == 0 && cur_keys_override != nullptr) {
                    prev[0] = static_cast<int64_t>(cur_keys_override[t]);
                } else {
                    prev[static_cast<size_t>(j)] = static_cast<int64_t>(key_hist[static_cast<size_t>(anc.at(p - j))]);
                }
            } else {
                prev[static_cast<size_t>(j)] = kBosKey;
            }
        }

        // Hash indices for all L = n_ord * heads lookups
        for (int l = 0; l < L; ++l) {
            const int64_t n = m->ng_meta[l * 4 + 0];
            const int64_t mult = m->ng_meta[l * 4 + 1];
            const int64_t size = m->ng_meta[l * 4 + 2];
            const int64_t off = m->ng_meta[l * 4 + 3];
            int64_t h = mult;
            for (int j = 0; j < n; ++j) {
                h = ((h ^ (prev[static_cast<size_t>(j)] + 1)) * mult) & kMask31;
            }
            idx[static_cast<size_t>(l)] = (h % size) + off + reg * g.ng_rows_region + exact_total_rows;
        }

        // Exact + Hash hybrid override via O(log E) binary search on sorted ng_exact_keys
        if (E > 0 && g.exact_heads > 0) {
            const int64_t reg_bits = reg << 56;
            for (int oi = 0; oi < n_ord; ++oi) {
                const int o = g.orders[static_cast<size_t>(oi)];
                int64_t q = (static_cast<int64_t>(o) << 57) | reg_bits | prev[0];
                for (int j = 1; j < o; ++j) {
                    q |= (prev[static_cast<size_t>(j)] << (14 * j));
                }
                const int64_t *it = std::lower_bound(m->ng_exact_keys, m->ng_exact_keys + E, q);
                if (it != m->ng_exact_keys + E && *it == q) {
                    const int64_t sp = static_cast<int64_t>(it - m->ng_exact_keys);
                    const int64_t base = sp * static_cast<int64_t>(g.exact_heads);
                    for (int hh = 0; hh < g.exact_heads; ++hh) {
                        idx[static_cast<size_t>(oi * g.heads + hh)] = base + hh;
                    }
                }
            }
        }

        float *out_row = mem_out + static_cast<size_t>(t) * mem_dim;
        for (int l = 0; l < L; ++l) {
            dequant_row(m->ng_table, static_cast<size_t>(idx[static_cast<size_t>(l)]), out_row + l * D);
        }
    }
}

bool is_cancelled(const kkc_loop_model *m, uint64_t start_gen) {
    return m->cancel_gen.load(std::memory_order_relaxed) != start_gen;
}

// Core incremental forward pass (assumes caller holds model->infer_mutex)
int run_forward_step_locked(kkc_loop_session *s,
                            const int32_t *alt_ids,
                            const float *alt_w,
                            const int8_t *seg,
                            int M,
                            const int *step_bits,
                            int n_step_bits,
                            float *logits_out,
                            int all_logits,
                            uint64_t start_gen,
                            int logits_from = -1,
                            const TreeLayout *tree = nullptr) {
    kkc_loop_model *m = s->model;
    const ModelCfg &c = m->cfg;
    if (M <= 0 || s->len + M > s->max_ctx) return KKC_LOOP_ERR_INVALID;
    if (is_cancelled(m, start_gen)) return KKC_LOOP_CANCELLED;

    const int cur_len = s->len;
    const int d = c.d_model;
    const int H = c.n_heads;
    const int Hk = c.n_kv_heads;
    const int hd = c.head_dim;
    const int qkv_dim = (H + 2 * Hk) * hd;
    const int ffn_dim = c.ffn_dim;
    const size_t Md = static_cast<size_t>(M) * d;

    // Ensure scratch buffers
    s->buf_x.resize(Md);
    s->buf_h.resize(Md);
    s->buf_h2.resize(Md);
    s->buf_qkv.resize(static_cast<size_t>(M) * qkv_dim);
    s->buf_attn_out.resize(static_cast<size_t>(M) * H * hd);
    s->buf_ffn_up.resize(static_cast<size_t>(M) * 2 * ffn_dim);
    s->buf_ffn_mid.resize(static_cast<size_t>(M) * ffn_dim);
    s->buf_ffn_out.resize(Md);

    // 1. Soft keystroke input embedding + entropy bucket embedding (embed_in)
    s->buf_tmp_emb.resize(static_cast<size_t>(d));
    const float inv_log3 = 1.0f / std::log(3.0f);
    for (int t = 0; t < M; ++t) {
        float *x0 = s->buf_x.data() + static_cast<size_t>(t) * d;
        std::memset(x0, 0, static_cast<size_t>(d) * sizeof(float));
        float ent = 0.0f;
        for (int j = 0; j < 3; ++j) {
            const float wj = alt_w[t * 3 + j];
            const float wc = std::max(wj, 1e-9f);
            ent -= wj * std::log(wc);
            if (wj != 0.0f) {
                int32_t tid = std::max(0, std::min(c.vocab_size - 1, alt_ids[t * 3 + j]));
                dequant_row(m->embed_w, static_cast<size_t>(tid), s->buf_tmp_emb.data());
                axpy_f32(x0, s->buf_tmp_emb.data(), wj, d);
            }
        }
        int bucket = 0;
        if (ent > 1e-6f && c.entropy_buckets > 2) {
            int b = static_cast<int>(ent * inv_log3 * static_cast<float>(c.entropy_buckets - 2));
            bucket = 1 + std::max(0, std::min(c.entropy_buckets - 2, b));
        }
        const float *eb = m->ent_emb_w + static_cast<size_t>(bucket) * d;
        axpy_f32(x0, eb, 1.0f, d);

        // Save segment history
        s->seg_hist[static_cast<size_t>(cur_len + t)] = seg[t];
    }

    // 2. N-gram / Engram memory gather
    bool has_mem = false;
    if (c.ngram.enabled) {
        has_mem = true;
        const int mem_dim = m->ng_L * c.ngram.dim;
        s->buf_mem.resize(static_cast<size_t>(M) * mem_dim);
        for (int t = 0; t < M; ++t) {
            int32_t k = alt_ids[t * 3 + 0];
            if (m->slot0 >= 0 && m->tok.slot_id_to_idx.count(k)) k = m->slot0;
            s->key_hist[static_cast<size_t>(cur_len + t)] = k;
        }
        gather_ngram_step(m, s->key_hist, cur_len, M, seg, nullptr, s->buf_mem.data(), tree);
        if (c.ngram.in_keys == "top2") {
            bool any_w2 = false;
            for (int t = 0; t < M; ++t) if (alt_w[t * 3 + 1] > 0.0f) { any_w2 = true; break; }
            if (any_w2) {
                std::vector<int32_t> cur2(static_cast<size_t>(M));
                for (int t = 0; t < M; ++t) {
                    int32_t k2 = (alt_w[t * 3 + 1] > 0.0f) ? alt_ids[t * 3 + 1] : s->key_hist[static_cast<size_t>(cur_len + t)];
                    if (m->slot0 >= 0 && m->tok.slot_id_to_idx.count(k2)) k2 = m->slot0;
                    cur2[static_cast<size_t>(t)] = k2;
                }
                s->buf_mem2.resize(static_cast<size_t>(M) * mem_dim);
                gather_ngram_step(m, s->key_hist, cur_len, M, seg, cur2.data(), s->buf_mem2.data(), tree);
                for (int t = 0; t < M; ++t) {
                    float w2 = alt_w[t * 3 + 1];
                    if (w2 > 0.0f) {
                        float w1 = alt_w[t * 3 + 0];
                        float denom = std::max(w1 + w2, 1e-6f);
                        float a = w1 / denom, b = w2 / denom;
                        float *m1 = s->buf_mem.data() + static_cast<size_t>(t) * mem_dim;
                        const float *m2 = s->buf_mem2.data() + static_cast<size_t>(t) * mem_dim;
                        for (int i = 0; i < mem_dim; ++i) m1[i] = a * m1[i] + b * m2[i];
                    }
                }
            }
        } else if (c.ngram.in_keys == "off") {
            for (int t = 0; t < M; ++t) {
                if (seg[t] == KKC_SEG_IN) {
                    std::memset(s->buf_mem.data() + static_cast<size_t>(t) * mem_dim, 0, static_cast<size_t>(mem_dim) * sizeof(float));
                }
            }
        }
    }

    // 3. Precomputed RoPE cos / sin tables are indexed by logical position below
    const int half = c.rot_dim / 2;

    // 4. AttnRes state history
    const size_t n_sched = c.sched.size();
    if (c.attn_res) {
        if (s->buf_states.size() < n_sched + 1) s->buf_states.resize(n_sched + 1);
        s->buf_states[0].assign(s->buf_x.begin(), s->buf_x.end());
    }

    auto apply_attn_res = [&](size_t pool_idx, size_t n_states) {
        const AttnResWeights &ar = m->attn_res[std::min(pool_idx, m->attn_res.size() - 1)];
        const float inv_sqrt_d = 1.0f / std::sqrt(static_cast<float>(d));
        const int K = static_cast<int>(n_states);
        for_tokens(*m->pool, M, [&](int t) {
            static thread_local std::vector<float> kn, scores;
            kn.resize(static_cast<size_t>(d));
            scores.resize(n_states);
            float mx = -std::numeric_limits<float>::infinity();
            for (int k = 0; k < K; ++k) {
                const float *sk = s->buf_states[static_cast<size_t>(k)].data() + static_cast<size_t>(t) * d;
                rms_norm_vec(sk, ar.norm_w, nullptr, c.norm_eps, d, kn.data());
                float sc = dot_f32(kn.data(), ar.q, d) * inv_sqrt_d;
                if (K <= ar.bias_len) {
                    sc += ar.bias[ar.bias_len - K + k];
                } else {
                    int pad = K - ar.bias_len;
                    if (k >= pad) sc += ar.bias[k - pad];
                }
                scores[k] = sc;
                if (sc > mx) mx = sc;
            }
            float sum = 0.0f;
            for (int k = 0; k < K; ++k) {
                scores[k] = std::exp(scores[k] - mx);
                sum += scores[k];
            }
            float inv = 1.0f / sum;
            float *xt = s->buf_x.data() + static_cast<size_t>(t) * d;
            std::memset(xt, 0, static_cast<size_t>(d) * sizeof(float));
            for (int k = 0; k < K; ++k) {
                axpy_f32(xt, s->buf_states[static_cast<size_t>(k)].data() + static_cast<size_t>(t) * d,
                         scores[k] * inv, d);
            }
        });
    };

    const float inv_sqrt_hd = 1.0f / std::sqrt(static_cast<float>(hd));
    const float inv_sqrt_d = 1.0f / std::sqrt(static_cast<float>(d));
    const int gqa_rep = H / Hk;
    s->buf_scores.resize(static_cast<size_t>(cur_len + M));

    // 5. Scheduled layer loop
    for (size_t si = 0; si < n_sched; ++si) {
        if (is_cancelled(m, start_gen)) return KKC_LOOP_CANCELLED;
        const int u = c.sched[si];
        const int it = c.iters[si];
        const bool is_rec = c.is_rec_unique[static_cast<size_t>(u)];

        // Determine MatQuant active bits for this iteration
        int active_bits = 4;
        if (is_rec && step_bits && n_step_bits > 0) {
            int bi = std::max(0, std::min(n_step_bits - 1, it));
            active_bits = std::max(2, std::min(4, step_bits[bi]));
        }

        // AttnRes before layer si > 0
        if (c.attn_res && si > 0) {
            apply_attn_res(si - 1, si + 1);
        }

        // StepEmb at loop entry
        if (m->loop_step_emb && is_rec) {
            bool apply_sb = !(c.loop.recur > 0 && c.loop.granularity == "block" && u != c.loop.prelude);
            if (apply_sb) {
                int it_c = std::min(it, m->step_emb_max_T - 1);
                const float *sb = m->loop_step_emb + static_cast<size_t>(it_c) * d;
                for (int t = 0; t < M; ++t) {
                    axpy_f32(s->buf_x.data() + static_cast<size_t>(t) * d, sb, 1.0f, d);
                }
            }
        }

        // Engram fusion
        if (has_mem && m->engrams[static_cast<size_t>(u)].present &&
            (it == 0 || c.ngram.in_loop == "every")) {
            const EngramWeights &ew = m->engrams[static_cast<size_t>(u)];
            s->buf_ev.resize(Md);
            linear_forward(*m->pool, ew.wv_w, s->buf_mem.data(), M, s->buf_ev.data());
            if (c.ngram.kind == "engram") {
                s->buf_ek.resize(Md);
                s->buf_eu.resize(Md);
                linear_forward(*m->pool, ew.wk_w, s->buf_mem.data(), M, s->buf_ek.data());
                for_tokens(*m->pool, M, [&](int t) {
                    static thread_local std::vector<float> qn, kn;
                    qn.resize(static_cast<size_t>(d));
                    kn.resize(static_cast<size_t>(d));
                    const float *xt = s->buf_x.data() + static_cast<size_t>(t) * d;
                    const float *kt = s->buf_ek.data() + static_cast<size_t>(t) * d;
                    const float *vt = s->buf_ev.data() + static_cast<size_t>(t) * d;
                    float *ut = s->buf_eu.data() + static_cast<size_t>(t) * d;
                    // Engram nq/nk use RMSNorm(d) default eps=1e-5
                    rms_norm_vec(xt, ew.nq_w, nullptr, 1e-5f, d, qn.data());
                    rms_norm_vec(kt, ew.nk_w, nullptr, 1e-5f, d, kn.data());
                    float g_logit = dot_f32(qn.data(), kn.data(), d) * inv_sqrt_d;
                    float gate = 1.0f / (1.0f + std::exp(-g_logit));
                    for (int i = 0; i < d; ++i) ut[i] = gate * vt[i];
                });
                if (ew.conv_w) {
                    // u = u + silu(conv(u))
                    causal_taps_step(*m->pool, s->buf_eu.data(), M, d, cur_len, s->max_ctx,
                                     ew.conv_w, 4, c.ngram.max_order, true,
                                     s->hist_engram[si], s->buf_h2.data(), tree);
                    for (size_t i = 0; i < Md; ++i) s->buf_x[i] += s->buf_h2[i];
                } else {
                    for (size_t i = 0; i < Md; ++i) s->buf_x[i] += s->buf_eu[i];
                }
            } else {
                for (size_t i = 0; i < Md; ++i) s->buf_x[i] += s->buf_ev[i];
            }
        }

        // Block u
        const BlockWeights &bw = m->blocks[static_cast<size_t>(u)];
        const float *dn1 = nullptr;
        const float *dn2 = nullptr;
        if (m->loop_step_emb && is_rec) {
            int it_c = std::min(it, m->step_emb_max_T - 1);
            if (m->iter_norm1[static_cast<size_t>(u)]) {
                dn1 = m->iter_norm1[static_cast<size_t>(u)] + static_cast<size_t>(it_c) * d;
            }
            if (m->iter_norm2[static_cast<size_t>(u)]) {
                dn2 = m->iter_norm2[static_cast<size_t>(u)] + static_cast<size_t>(it_c) * d;
            }
        }

        // ---- Attention sub-layer ----
        if (bw.has_attn) {
            for_tokens(*m->pool, M, [&](int t) {
                rms_norm_vec(s->buf_x.data() + static_cast<size_t>(t) * d, bw.n1_w, dn1, c.norm_eps, d,
                             s->buf_h.data() + static_cast<size_t>(t) * d);
            });
            const float *attn_in = s->buf_h.data();
            if (bw.canonA_w) {
                causal_taps_step(*m->pool, s->buf_h.data(), M, d, cur_len, s->max_ctx,
                                 bw.canonA_w, 4, 1, false,
                                 s->hist_canon_a[si], s->buf_h2.data(), tree);
                attn_in = s->buf_h2.data();
            }

            linear_forward(*m->pool, bw.qkv_w, attn_in, M, s->buf_qkv.data(), active_bits);

            const int slot = c.slot_of_sched[si];
            float *ck = s->fp16_kv ? nullptr : s->k_cache[static_cast<size_t>(slot)].data();
            float *cv = s->fp16_kv ? nullptr : s->v_cache[static_cast<size_t>(slot)].data();
            uint16_t *ck16 = s->fp16_kv ? s->k_cache_f16[static_cast<size_t>(slot)].data() : nullptr;
            uint16_t *cv16 = s->fp16_kv ? s->v_cache_f16[static_cast<size_t>(slot)].data() : nullptr;
            const size_t kv_stride = static_cast<size_t>(Hk) * hd;

            // Optional QK-norm, RoPE, and KV cache write
            for_tokens(*m->pool, M, [&](int t) {
                float *q_base = s->buf_qkv.data() + static_cast<size_t>(t) * qkv_dim;
                float *k_base = q_base + H * hd;
                float *v_base = k_base + Hk * hd;
                const size_t rope_off = static_cast<size_t>(Ancestry(tree, cur_len, t).pos) * half;
                const float *cp = s->rope_cos_table.data() + rope_off;
                const float *sp = s->rope_sin_table.data() + rope_off;

                for (int h = 0; h < H; ++h) {
                    float *qh = q_base + h * hd;
                    if (bw.q_norm_w) rms_norm_vec(qh, bw.q_norm_w, nullptr, c.norm_eps, hd, qh);
                    if (c.rot_dim > 0) apply_rope_vec(qh, cp, sp, c.rot_dim);
                }
                const size_t wpos = static_cast<size_t>(std::min(cur_len + t, s->max_ctx - 1));
                for (int kh = 0; kh < Hk; ++kh) {
                    float *k_vec = k_base + kh * hd;
                    if (bw.k_norm_w) rms_norm_vec(k_vec, bw.k_norm_w, nullptr, c.norm_eps, hd, k_vec);
                    if (c.rot_dim > 0) apply_rope_vec(k_vec, cp, sp, c.rot_dim);
                    if (s->fp16_kv) {
                        fp32_to_fp16_vec(k_vec, ck16 + wpos * kv_stride + kh * hd, hd);
                        fp32_to_fp16_vec(v_base + kh * hd, cv16 + wpos * kv_stride + kh * hd, hd);
                    } else {
                        std::memcpy(ck + wpos * kv_stride + kh * hd, k_vec, static_cast<size_t>(hd) * sizeof(float));
                        std::memcpy(cv + wpos * kv_stride + kh * hd, v_base + kh * hd, static_cast<size_t>(hd) * sizeof(float));
                    }
                }
            });

            // Scaled dot-product attention (global / local / segment)
            const std::string &ltype = c.layer_types[static_cast<size_t>(u)];
            const bool is_local = (ltype == "local");
            const bool is_segment = (ltype == "segment");

            auto run_head = [&](int t, int h) {
                const Ancestry anc(tree, cur_len, t);
                const int p = anc.pos;
                const int kh = h / gqa_rep;
                const float *qh = s->buf_qkv.data() + static_cast<size_t>(t) * qkv_dim + h * hd;
                float *oh = s->buf_attn_out.data() + static_cast<size_t>(t) * H * hd + h * hd;
                std::memset(oh, 0, static_cast<size_t>(hd) * sizeof(float));

                const int t_start = is_local ? std::max(0, p - c.window + 1) : 0;
                float sc_stack[512];
                std::vector<float> sc_heap;
                float *sc_local = sc_stack;
                if (p + 1 > 512) { sc_heap.resize(static_cast<size_t>(p + 1)); sc_local = sc_heap.data(); }
                float mx = -std::numeric_limits<float>::infinity();
                for (int kv = t_start; kv <= p; ++kv) {
                    if (is_segment) {
                        int8_t ks = s->seg_hist[static_cast<size_t>(anc.at(kv))];
                        bool full = (ks == 0 || ks == 2 || ks == 3);
                        if (!full && (p - kv >= c.window)) {
                            sc_local[kv] = -std::numeric_limits<float>::infinity();
                            continue;
                        }
                    }
                    float sc = s->fp16_kv
                        ? dot_f32_f16(qh, ck16 + static_cast<size_t>(anc.at(kv)) * kv_stride + kh * hd, hd) * inv_sqrt_hd
                        : dot_f32(qh, ck + static_cast<size_t>(anc.at(kv)) * kv_stride + kh * hd, hd) * inv_sqrt_hd;
                    sc_local[kv] = sc;
                    if (sc > mx) mx = sc;
                }
                float sum = 0.0f;
                for (int kv = t_start; kv <= p; ++kv) {
                    float sc = sc_local[kv];
                    if (sc > -1e30f) {
                        float w = std::exp(sc - mx);
                        sc_local[kv] = w;
                        sum += w;
                    } else {
                        sc_local[kv] = 0.0f;
                    }
                }
                float inv = 1.0f / std::max(sum, 1e-30f);
                for (int kv = t_start; kv <= p; ++kv) {
                    float w = sc_local[kv] * inv;
                    if (w != 0.0f) {
                        if (s->fp16_kv) {
                            axpy_f32_f16(oh, cv16 + static_cast<size_t>(anc.at(kv)) * kv_stride + kh * hd, w, hd);
                        } else {
                            axpy_f32(oh, cv + static_cast<size_t>(anc.at(kv)) * kv_stride + kh * hd, w, hd);
                        }
                    }
                }
            };

            const size_t total_heads = static_cast<size_t>(M) * static_cast<size_t>(H);
            if (total_heads >= 16 && (cur_len + M) >= 32) {
                m->pool->parallel_for(total_heads, 4, [&](int, size_t a, size_t b) {
                    for (size_t idx = a; idx < b; ++idx) {
                        run_head(static_cast<int>(idx / H), static_cast<int>(idx % H));
                    }
                });
            } else {
                for (int t = 0; t < M; ++t)
                    for (int h = 0; h < H; ++h) run_head(t, h);
            }

            // Optional sigmoid head output gate
            if (bw.gate_w.valid()) {
                s->buf_gate.resize(static_cast<size_t>(M) * H);
                linear_forward(*m->pool, bw.gate_w, attn_in, M, s->buf_gate.data(), active_bits);
                for (int t = 0; t < M; ++t) {
                    for (int h = 0; h < H; ++h) {
                        float gl = s->buf_gate[static_cast<size_t>(t) * H + h] + (bw.gate_b ? bw.gate_b[h] : 0.0f);
                        float gval = 1.0f / (1.0f + std::exp(-gl));
                        float *oh = s->buf_attn_out.data() + static_cast<size_t>(t) * H * hd + h * hd;
                        for (int i = 0; i < hd; ++i) oh[i] *= gval;
                    }
                }
            }

            // O projection + residual
            linear_forward(*m->pool, bw.o_w, s->buf_attn_out.data(), M, s->buf_h.data(), active_bits);
            for_tokens(*m->pool, M, [&](int t) {
                const size_t o = static_cast<size_t>(t) * d;
                for (int i = 0; i < d; ++i) s->buf_x[o + i] += s->buf_h[o + i];
            });
        }

        // ---- FFN sub-layer (SwiGLU) ----
        for_tokens(*m->pool, M, [&](int t) {
            rms_norm_vec(s->buf_x.data() + static_cast<size_t>(t) * d, bw.n2_w, dn2, c.norm_eps, d,
                         s->buf_h.data() + static_cast<size_t>(t) * d);
        });
        const float *ffn_in = s->buf_h.data();
        if (bw.canonC_w) {
            causal_taps_step(*m->pool, s->buf_h.data(), M, d, cur_len, s->max_ctx,
                             bw.canonC_w, 4, 1, false,
                             s->hist_canon_c[si], s->buf_h2.data(), tree);
            ffn_in = s->buf_h2.data();
        }
        linear_forward(*m->pool, bw.up_w, ffn_in, M, s->buf_ffn_up.data(), active_bits);
        for_tokens(*m->pool, M, [&](int t) {
            const float *up_t = s->buf_ffn_up.data() + static_cast<size_t>(t) * 2 * ffn_dim;
            swiglu_vec(up_t, up_t + ffn_dim, ffn_dim, s->buf_ffn_mid.data() + static_cast<size_t>(t) * ffn_dim);
        });
        linear_forward(*m->pool, bw.down_w, s->buf_ffn_mid.data(), M, s->buf_ffn_out.data(), active_bits);
        if (c.attn_res) s->buf_states[si + 1].resize(s->buf_x.size());
        for_tokens(*m->pool, M, [&](int t) {
            const size_t o = static_cast<size_t>(t) * d;
            for (int i = 0; i < d; ++i) s->buf_x[o + i] += s->buf_ffn_out[o + i];
            if (c.attn_res) std::memcpy(s->buf_states[si + 1].data() + o, s->buf_x.data() + o, static_cast<size_t>(d) * sizeof(float));
        });
    }

    // Final AttnRes pool before final RMSNorm
    if (c.attn_res && n_sched > 0) {
        apply_attn_res(m->attn_res.size() - 1, n_sched + 1);
    }

    // Advance session length & record cached token metadata
    s->cached_alt_ids.resize(static_cast<size_t>(cur_len + M) * 3);
    s->cached_alt_w.resize(static_cast<size_t>(cur_len + M) * 3);
    s->cached_seg.resize(static_cast<size_t>(cur_len + M));
    std::memcpy(s->cached_alt_ids.data() + static_cast<size_t>(cur_len) * 3, alt_ids, static_cast<size_t>(M) * 3 * sizeof(int32_t));
    std::memcpy(s->cached_alt_w.data() + static_cast<size_t>(cur_len) * 3, alt_w, static_cast<size_t>(M) * 3 * sizeof(float));
    std::memcpy(s->cached_seg.data() + cur_len, seg, static_cast<size_t>(M) * sizeof(int8_t));
    s->len = cur_len + M;

    // Final RMSNorm + tied LM head logits (only for requested suffix [lfrom .. M))
    if (logits_out) {
        const int lfrom = (logits_from >= 0) ? std::min(logits_from, M - 1) : (all_logits ? 0 : (M - 1));
        const int lcount = M - lfrom;
        for (int t = 0; t < lcount; ++t) {
            rms_norm_vec(s->buf_x.data() + static_cast<size_t>(lfrom + t) * d, m->final_norm_w, nullptr, c.norm_eps, d,
                         s->buf_h.data() + static_cast<size_t>(t) * d);
        }
        linear_forward(*m->pool, m->embed_w, s->buf_h.data(), lcount, logits_out);
    }
    return KKC_LOOP_OK;
}

// ---- Prompt encoding from kkc_loop_request ----

struct EncodedPrompt {
    std::vector<int32_t> alt_ids;   // [L * 3]
    std::vector<float> alt_w;       // [L * 3]
    std::vector<int8_t> seg;        // [L]
    std::string slot_surfaces[16];
    int len = 0;
};

EncodedPrompt encode_request(const kkc_loop_model *m, const kkc_loop_request *req) {
    EncodedPrompt p;
    const Tokenizer &tk = m->tok;

    auto push_tok = [&](int32_t id, int8_t seg) {
        p.alt_ids.push_back(id); p.alt_ids.push_back(0); p.alt_ids.push_back(0);
        p.alt_w.push_back(1.0f); p.alt_w.push_back(0.0f); p.alt_w.push_back(0.0f);
        p.seg.push_back(seg);
        p.len++;
    };
    auto push_vec = [&](const std::vector<int32_t> &ids, int8_t seg) {
        for (int32_t id : ids) push_tok(id, seg);
    };

    // <s>
    push_tok(tk.bos, KKC_SEG_HEAD);

    const std::string reading_kata = req->reading ? hiragana_to_katakana(req->reading) : "";
    const auto rchars = split_utf8_chars(reading_kata);

    auto entry_matches_reading = [&](const std::string &yomi_kata) -> bool {
        if (yomi_kata.empty() || reading_kata.empty()) return false;
        if (reading_kata.find(yomi_kata) != std::string::npos) return true;
        if (req->is_prefix) {
            // While composing, match if a >=2-char suffix of reading is a prefix of entry's reading
            const auto ychars = split_utf8_chars(yomi_kata);
            if (ychars.size() >= 2 && rchars.size() >= 2) {
                const size_t max_len = std::min(rchars.size(), ychars.size() - 1);
                for (size_t len = max_len; len >= 2; --len) {
                    bool ok = true;
                    for (size_t i = 0; i < len; ++i) {
                        if (rchars[rchars.size() - len + i] != ychars[i]) { ok = false; break; }
                    }
                    if (ok) return true;
                }
            }
        }
        return false;
    };

    // Entries: <ent> <Ek> surface <yomi> reading [<sub> s1 、 s2] [<ex> ex] [<cls:...>]
    if (req->entries && req->n_entries > 0) {
        for (int ei = 0; ei < req->n_entries; ++ei) {
            const kkc_loop_entry &e = req->entries[ei];
            if (!e.surface || !e.reading || e.slot < 0 || e.slot >= 16) continue;
            const std::string yomi_kata = hiragana_to_katakana(e.reading);
            if (req->filter_entries_by_reading && !entry_matches_reading(yomi_kata)) continue;
            p.slot_surfaces[e.slot] = e.surface;
            std::vector<int32_t> tmp;
            tmp.push_back(tk.sp_ent);
            tmp.push_back(tk.slot_ids[static_cast<size_t>(e.slot)]);
            tk.encode_chars(e.surface, tmp);
            tmp.push_back(tk.sp_yomi);
            tk.encode_chars(yomi_kata, tmp);
            if (e.subs && e.n_subs > 0) {
                tmp.push_back(tk.sp_sub);
                for (int j = 0; j < e.n_subs; ++j) {
                    if (!e.subs[j] || !*e.subs[j]) continue;
                    if (j > 0) tk.encode_chars("、", tmp);
                    tk.encode_node(e.subs[j], tmp);
                }
            }
            if (e.example && *e.example) {
                tmp.push_back(tk.sp_ex);
                tk.encode_chars(e.example, tmp);
            }
            if (e.cls && *e.cls) {
                tmp.push_back(tk.cls_token(e.cls));
            }
            push_vec(tmp, KKC_SEG_HEAD);
        }
    }

    // <lctx> ... (optionally omitted when empty for v5 standalone / corpus_v2 SFT models)
    const bool has_lctx = (req->left_context && *req->left_context);
    if (has_lctx || !req->omit_empty_lctx) {
        push_tok(tk.sp_lctx, KKC_SEG_LCTX);
        if (has_lctx) {
            std::vector<int32_t> tmp;
            tk.encode_text(req->left_context, tmp);
            push_vec(tmp, KKC_SEG_LCTX);
        }
    }

    // Optional <reserved_4> (v4 <rctx>) right context in KKC_SEG_LCTX (up to 48 tokens; 0 tokens when empty)
    if (req->right_context && *req->right_context && tk.sp_rctx >= 0) {
        std::vector<int32_t> tmp;
        tk.encode_text(req->right_context, tmp);
        if (tmp.size() > 48) tmp.resize(48);
        if (!tmp.empty()) {
            push_tok(tk.sp_rctx, KKC_SEG_LCTX);
            push_vec(tmp, KKC_SEG_LCTX);
        }
    }

    // Optional <hyp> ...
    if (req->hyp && *req->hyp) {
        push_tok(tk.sp_hyp, KKC_SEG_HYP);
        std::vector<int32_t> tmp;
        tk.encode_text(req->hyp, tmp);
        push_vec(tmp, KKC_SEG_HYP);
    }

    // <in> reading (converted to katakana, char-by-char with optional soft keystroke alternatives)
    push_tok(tk.sp_in, KKC_SEG_IN);
    std::unordered_map<int, const kkc_loop_soft_char *> soft_map;
    if (req->soft_chars && req->n_soft_chars > 0) {
        for (int i = 0; i < req->n_soft_chars; ++i) {
            soft_map[req->soft_chars[i].char_pos] = &req->soft_chars[i];
        }
    }
    for (size_t k = 0; k < rchars.size(); ++k) {
        std::vector<int32_t> cids;
        tk.encode_chars(rchars[k], cids);
        int32_t base_id = cids.empty() ? tk.unk : cids[0];
        auto sit = soft_map.find(static_cast<int>(k));
        if (sit != soft_map.end() && sit->second->n_cands > 0) {
            const kkc_loop_soft_char *sc = sit->second;
            int32_t tids[3] = {0, 0, 0};
            float tw[3] = {0.0f, 0.0f, 0.0f};
            int nc = 0;
            float wsum = 0.0f;
            for (int j = 0; j < std::min(3, sc->n_cands); ++j) {
                if (!sc->chars[j] || !*sc->chars[j]) continue;
                std::vector<int32_t> a_ids;
                tk.encode_chars(hiragana_to_katakana(sc->chars[j]), a_ids);
                if (a_ids.size() == 1 && sc->weights[j] > 0.0f) {
                    tids[nc] = a_ids[0];
                    tw[nc] = sc->weights[j];
                    wsum += tw[nc];
                    ++nc;
                }
            }
            if (nc > 0 && wsum > 0.0f) {
                for (int j = 0; j < nc; ++j) tw[j] /= wsum;
                for (int j = 0; j < 3; ++j) { p.alt_ids.push_back(tids[j]); p.alt_w.push_back(tw[j]); }
                p.seg.push_back(KKC_SEG_IN);
                p.len++;
                continue;
            }
        }
        push_tok(base_id, KKC_SEG_IN);
    }

    // Optional <reserved_2> (prefix) or <reserved_3> (final)
    if (m->cfg.prefix_token) {
        push_tok(req->is_prefix ? tk.sp_prefix : tk.sp_final, KKC_SEG_HEAD);
    }

    // <out>
    push_tok(tk.sp_out, KKC_SEG_OUT);
    return p;
}

int compute_lcp(const kkc_loop_session *s, const EncodedPrompt &p, const std::vector<int> &bits, bool reuse_across_bits) {
    if (!reuse_across_bits && s->cached_step_bits != bits) return 0;
    const int lim = std::min(s->len, p.len);
    int lcp = 0;
    for (; lcp < lim; ++lcp) {
        if (s->cached_seg[static_cast<size_t>(lcp)] != p.seg[static_cast<size_t>(lcp)]) break;
        bool same = true;
        for (int j = 0; j < 3; ++j) {
            if (s->cached_alt_ids[static_cast<size_t>(lcp) * 3 + j] != p.alt_ids[static_cast<size_t>(lcp) * 3 + j] ||
                std::fabs(s->cached_alt_w[static_cast<size_t>(lcp) * 3 + j] - p.alt_w[static_cast<size_t>(lcp) * 3 + j]) > 1e-6f) {
                same = false;
                break;
            }
        }
        if (!same) break;
    }
    // Always feed at least 1 token so we obtain the prompt-end logits!
    if (lcp >= p.len) lcp = std::max(0, p.len - 1);
    return lcp;
}

// Compact snapshot of a beam's suffix state [prompt_len .. cur_len)
struct BeamSnapshot {
    int len = 0;
    std::vector<std::vector<float>> k_suf;
    std::vector<std::vector<float>> v_suf;
    std::vector<std::vector<uint16_t>> k16_suf;
    std::vector<std::vector<uint16_t>> v16_suf;
    std::vector<std::vector<float>> ca_suf;
    std::vector<std::vector<float>> cc_suf;
    std::vector<std::vector<float>> eg_suf;
    std::vector<int8_t> seg_suf;
    std::vector<int32_t> key_suf;
};

void save_suffix(const kkc_loop_session *s, int prompt_len, BeamSnapshot &snap) {
    const ModelCfg &c = s->model->cfg;
    const int suf_len = std::max(0, s->len - prompt_len);
    snap.len = s->len;
    const size_t kv_step = static_cast<size_t>(c.n_kv_heads) * c.head_dim;
    const size_t d = static_cast<size_t>(c.d_model);

    if (s->fp16_kv) {
        snap.k16_suf.resize(s->k_cache_f16.size());
        snap.v16_suf.resize(s->v_cache_f16.size());
        for (size_t sl = 0; sl < s->k_cache_f16.size(); ++sl) {
            snap.k16_suf[sl].assign(s->k_cache_f16[sl].begin() + static_cast<ptrdiff_t>(prompt_len * kv_step),
                                    s->k_cache_f16[sl].begin() + static_cast<ptrdiff_t>(s->len * kv_step));
            snap.v16_suf[sl].assign(s->v_cache_f16[sl].begin() + static_cast<ptrdiff_t>(prompt_len * kv_step),
                                    s->v_cache_f16[sl].begin() + static_cast<ptrdiff_t>(s->len * kv_step));
        }
    } else {
        snap.k_suf.resize(s->k_cache.size());
        snap.v_suf.resize(s->v_cache.size());
        for (size_t sl = 0; sl < s->k_cache.size(); ++sl) {
            snap.k_suf[sl].assign(s->k_cache[sl].begin() + static_cast<ptrdiff_t>(prompt_len * kv_step),
                                  s->k_cache[sl].begin() + static_cast<ptrdiff_t>(s->len * kv_step));
            snap.v_suf[sl].assign(s->v_cache[sl].begin() + static_cast<ptrdiff_t>(prompt_len * kv_step),
                                  s->v_cache[sl].begin() + static_cast<ptrdiff_t>(s->len * kv_step));
        }
    }
    auto copy_hist = [&](const std::vector<std::vector<float>> &src, std::vector<std::vector<float>> &dst) {
        dst.resize(src.size());
        for (size_t i = 0; i < src.size(); ++i) {
            if (!src[i].empty()) {
                dst[i].assign(src[i].begin() + static_cast<ptrdiff_t>(prompt_len * d),
                              src[i].begin() + static_cast<ptrdiff_t>(s->len * d));
            }
        }
    };
    copy_hist(s->hist_canon_a, snap.ca_suf);
    copy_hist(s->hist_canon_c, snap.cc_suf);
    copy_hist(s->hist_engram, snap.eg_suf);
    snap.seg_suf.assign(s->seg_hist.begin() + prompt_len, s->seg_hist.begin() + prompt_len + suf_len);
    snap.key_suf.assign(s->key_hist.begin() + prompt_len, s->key_hist.begin() + prompt_len + suf_len);
}

void restore_suffix(kkc_loop_session *s, int prompt_len, const BeamSnapshot &snap) {
    const ModelCfg &c = s->model->cfg;
    const size_t kv_step = static_cast<size_t>(c.n_kv_heads) * c.head_dim;
    const size_t d = static_cast<size_t>(c.d_model);
    s->len = snap.len;
    if (s->fp16_kv) {
        for (size_t sl = 0; sl < snap.k16_suf.size(); ++sl) {
            if (!snap.k16_suf[sl].empty()) {
                std::memcpy(s->k_cache_f16[sl].data() + prompt_len * kv_step, snap.k16_suf[sl].data(), snap.k16_suf[sl].size() * sizeof(uint16_t));
                std::memcpy(s->v_cache_f16[sl].data() + prompt_len * kv_step, snap.v16_suf[sl].data(), snap.v16_suf[sl].size() * sizeof(uint16_t));
            }
        }
    } else {
        for (size_t sl = 0; sl < snap.k_suf.size(); ++sl) {
            if (!snap.k_suf[sl].empty()) {
                std::memcpy(s->k_cache[sl].data() + prompt_len * kv_step, snap.k_suf[sl].data(), snap.k_suf[sl].size() * sizeof(float));
                std::memcpy(s->v_cache[sl].data() + prompt_len * kv_step, snap.v_suf[sl].data(), snap.v_suf[sl].size() * sizeof(float));
            }
        }
    }
    auto put_hist = [&](const std::vector<std::vector<float>> &src, std::vector<std::vector<float>> &dst) {
        for (size_t i = 0; i < src.size(); ++i) {
            if (!src[i].empty()) {
                std::memcpy(dst[i].data() + prompt_len * d, src[i].data(), src[i].size() * sizeof(float));
            }
        }
    };
    put_hist(snap.ca_suf, s->hist_canon_a);
    put_hist(snap.cc_suf, s->hist_canon_c);
    put_hist(snap.eg_suf, s->hist_engram);
    if (!snap.seg_suf.empty()) {
        std::memcpy(s->seg_hist.data() + prompt_len, snap.seg_suf.data(), snap.seg_suf.size());
        std::memcpy(s->key_hist.data() + prompt_len, snap.key_suf.data(), snap.key_suf.size() * sizeof(int32_t));
    }
}

}  // namespace

}  // namespace kkcloop

// ------------------------------------------------------------------ C API

namespace {

// Helper to encode an external draft surface string into model token IDs (handling <Ek> slots if present)
void encode_draft_tokens(const kkc_loop_model *m, const kkcloop::EncodedPrompt &prompt,
                         const char *text, std::vector<int32_t> &out) {
    out.clear();
    if (!text || !*text) return;
    std::string_view sv(text);
    bool has_slots = false;
    for (int s = 0; s < 16; ++s) {
        if (!prompt.slot_surfaces[s].empty()) { has_slots = true; break; }
    }
    if (!has_slots) {
        m->tok.encode_text(sv, out);
        return;
    }
    size_t pos = 0;
    while (pos < sv.size()) {
        int matched_slot = -1;
        size_t matched_len = 0;
        for (int s = 0; s < 16; ++s) {
            const std::string &sf = prompt.slot_surfaces[s];
            if (!sf.empty() && sf.size() > matched_len && sv.substr(pos, sf.size()) == sf) {
                matched_slot = s;
                matched_len = sf.size();
            }
        }
        if (matched_slot >= 0) {
            out.push_back(m->tok.slot_ids[static_cast<size_t>(matched_slot)]);
            pos += matched_len;
        } else {
            // Find next potential slot match or advance by 1 UTF-8 char
            size_t next_pos = pos;
            char32_t cp = 0;
            if (!kkcloop::next_codepoint(sv, next_pos, cp)) { ++pos; continue; }
            std::vector<int32_t> tmp;
            m->tok.encode_text(sv.substr(pos, next_pos - pos), tmp);
            out.insert(out.end(), tmp.begin(), tmp.end());
            pos = next_pos;
        }
    }
}

}  // namespace

extern "C" {

kkc_loop_model_params kkc_loop_model_default_params(void) {
    kkc_loop_model_params p;
    p.n_threads = 4;
    p.use_mmap = 1;
    return p;
}

kkc_loop_decode_params kkc_loop_decode_default_params(void) {
    kkc_loop_decode_params p;
    p.beam_size = 1;
    p.max_tokens = 64;
    p.n_best = 1;
    return p;
}

kkc_loop_refine_params kkc_loop_refine_default_params(void) {
    kkc_loop_refine_params p;
    std::memset(&p, 0, sizeof(p));
    p.max_tokens = 64;
    p.max_rounds = 6;
    p.n_alternatives = 4;
    p.alt_min_ratio = 0.25f;
    p.draft_step_bits[0] = 2;
    p.draft_step_bits[1] = 2;
    p.draft_step_bits[2] = 2;
    p.n_draft_step_bits = 3;
    p.self_draft_when_empty = 1;
    p.score_extra_drafts = 1;
    return p;
}

static kkc_loop_model *finish_model_init(std::unique_ptr<kkc_loop_model> m, int n_threads) {
    kkcloop::KkclFileHeader hdr {};
    std::memcpy(&hdr, m->mapped_base, sizeof(hdr));
    if (std::memcmp(hdr.magic, kkcloop::kKkclMagic, 8) != 0 || hdr.version != kkcloop::kKkclVersion) {
        return nullptr;
    }
    if (hdr.header_json_off + hdr.header_json_len > m->mapped_size ||
        hdr.toc_off + static_cast<uint64_t>(hdr.toc_count) * sizeof(kkcloop::KkclTensorEntry) > m->mapped_size) {
        return nullptr;
    }

    m->has_matquant = (hdr.flags & kkcloop::KKCL_FLAG_HAS_MATQUANT) != 0;
    m->has_exact_ngram = (hdr.flags & kkcloop::KKCL_FLAG_HAS_EXACT_NGRAM) != 0;

    kkcloop::JsonValue root;
    kkcloop::JsonParser parser(reinterpret_cast<const char *>(m->mapped_base + hdr.header_json_off),
                               static_cast<size_t>(hdr.header_json_len));
    if (!parser.parse(root) || !kkcloop::parse_header(root, m.get())) {
        return nullptr;
    }

    const auto *toc = reinterpret_cast<const kkcloop::KkclTensorEntry *>(m->mapped_base + hdr.toc_off);
    for (uint32_t i = 0; i < hdr.toc_count; ++i) {
        const kkcloop::KkclTensorEntry &e = toc[i];
        if (e.data_off + e.data_bytes > m->mapped_size) return nullptr;
        kkcloop::TensorView tv;
        tv.data = m->mapped_base + e.data_off;
        tv.data_bytes = static_cast<size_t>(e.data_bytes);
        tv.dtype = static_cast<kkcloop::KkclDtype>(e.dtype);
        tv.ndim = e.ndim;
        for (int k = 0; k < 4; ++k) tv.shape[k] = e.shape[k];
        tv.group_size = e.group_size;
        std::string name(e.name, strnlen(e.name, sizeof(e.name)));
        m->tensors.emplace(std::move(name), tv);
    }

    // ループ層は同じ重みを何度も使うので、ビット面の組み立てを読み込み時の1回で済ませる
    if (kkcloop::matquant_prefers_unpacked()) {
        for (auto &kv : m->tensors) {
            const size_t n = kkcloop::matquant_unpacked_size(kv.second);
            if (n == 0) continue;
            std::unique_ptr<uint8_t[]> buf(new uint8_t[n]);
            kkcloop::unpack_matquant_bp4(kv.second, buf.get());
            kv.second.unpacked = buf.get();
            m->unpacked.push_back(std::move(buf));
        }
    }

    if (!kkcloop::bind_weights(m.get())) return nullptr;
    m->pool = std::make_unique<kkcloop::ThreadPool>(n_threads);
    return m.release();
}

kkc_loop_model *kkc_loop_model_load(const char *kkcl_path, const kkc_loop_model_params *params) {
    if (!kkcl_path || !*kkcl_path) return nullptr;
    kkcloop::init_kernels();

    const int n_threads = (params && params->n_threads > 0) ? params->n_threads : 4;
    const bool want_mmap = params ? (params->use_mmap != 0) : true;

    auto m = std::make_unique<kkc_loop_model>();

#if !defined(_WIN32)
    if (want_mmap) {
        int fd = open(kkcl_path, O_RDONLY);
        if (fd < 0) return nullptr;
        struct stat st {};
        if (fstat(fd, &st) != 0 || st.st_size < static_cast<off_t>(sizeof(kkcloop::KkclFileHeader))) {
            close(fd);
            return nullptr;
        }
        void *ptr = mmap(nullptr, static_cast<size_t>(st.st_size), PROT_READ, MAP_PRIVATE, fd, 0);
        if (ptr == MAP_FAILED) {
            close(fd);
            return nullptr;
        }
        madvise(ptr, static_cast<size_t>(st.st_size), MADV_WILLNEED);
        m->mmap_fd = fd;
        m->mmap_raw = ptr;
        m->mmap_raw_size = static_cast<size_t>(st.st_size);
        m->mapped_base = static_cast<uint8_t *>(ptr);
        m->mapped_size = static_cast<size_t>(st.st_size);
        m->is_mmap = true;
    } else
#endif
    {
        std::ifstream f(kkcl_path, std::ios::binary | std::ios::ate);
        if (!f) return nullptr;
        const auto sz = f.tellg();
        if (sz < static_cast<std::streamoff>(sizeof(kkcloop::KkclFileHeader))) return nullptr;
        m->heap_buf.resize(static_cast<size_t>(sz));
        f.seekg(0, std::ios::beg);
        if (!f.read(reinterpret_cast<char *>(m->heap_buf.data()), sz)) return nullptr;
        m->mapped_base = m->heap_buf.data();
        m->mapped_size = m->heap_buf.size();
        m->is_mmap = false;
    }
    return finish_model_init(std::move(m), n_threads);
}

kkc_loop_model *kkc_loop_model_load_fd(int fd, int64_t offset, int64_t length, const kkc_loop_model_params *params) {
#if defined(_WIN32)
    (void)fd; (void)offset; (void)length; (void)params;
    return nullptr;
#else
    if (fd < 0 || offset < 0 || length < 0) return nullptr;
    kkcloop::init_kernels();

    struct stat st {};
    if (fstat(fd, &st) != 0) return nullptr;
    const int64_t file_size = static_cast<int64_t>(st.st_size);
    if (offset >= file_size) return nullptr;
    const int64_t avail = file_size - offset;
    const int64_t use_len = (length > 0 && length <= avail) ? length : avail;
    if (use_len < static_cast<int64_t>(sizeof(kkcloop::KkclFileHeader))) return nullptr;

    const int n_threads = (params && params->n_threads > 0) ? params->n_threads : 4;
    const bool want_mmap = params ? (params->use_mmap != 0) : true;

    auto m = std::make_unique<kkc_loop_model>();
    if (want_mmap) {
        const long ps = sysconf(_SC_PAGESIZE);
        const int64_t page_sz = (ps > 0) ? static_cast<int64_t>(ps) : 4096;
        const int64_t map_off = (offset / page_sz) * page_sz;
        const size_t delta = static_cast<size_t>(offset - map_off);
        const size_t map_len = delta + static_cast<size_t>(use_len);
        void *raw = mmap(nullptr, map_len, PROT_READ, MAP_PRIVATE, fd, static_cast<off_t>(map_off));
        if (raw == MAP_FAILED) return nullptr;
        madvise(raw, map_len, MADV_WILLNEED);
        // Caller owns fd; mmap remains valid even after caller closes fd
        m->mmap_fd = -1;
        m->mmap_raw = raw;
        m->mmap_raw_size = map_len;
        m->mapped_base = static_cast<uint8_t *>(raw) + delta;
        m->mapped_size = static_cast<size_t>(use_len);
        m->is_mmap = true;
    } else {
        m->heap_buf.resize(static_cast<size_t>(use_len));
        size_t done = 0;
        while (done < static_cast<size_t>(use_len)) {
            ssize_t r = pread(fd, m->heap_buf.data() + done, static_cast<size_t>(use_len) - done,
                              static_cast<off_t>(offset) + static_cast<off_t>(done));
            if (r <= 0) return nullptr;
            done += static_cast<size_t>(r);
        }
        m->mapped_base = m->heap_buf.data();
        m->mapped_size = m->heap_buf.size();
        m->is_mmap = false;
    }
    return finish_model_init(std::move(m), n_threads);
#endif
}

void kkc_loop_model_free(kkc_loop_model *model) {
    if (!model) return;
    kkc_loop_cancel(model);
    {
        std::lock_guard<std::mutex> lk(model->infer_mutex);
    }
    delete model;
}

void kkc_loop_cancel(kkc_loop_model *model) {
    if (model) model->cancel_gen.fetch_add(1, std::memory_order_relaxed);
}

int kkc_loop_model_vocab_size(const kkc_loop_model *model) { return model ? model->cfg.vocab_size : 0; }
int kkc_loop_model_d_model(const kkc_loop_model *model) { return model ? model->cfg.d_model : 0; }
int kkc_loop_model_has_matquant(const kkc_loop_model *model) { return model && model->has_matquant ? 1 : 0; }
int kkc_loop_model_has_exact_ngram(const kkc_loop_model *model) { return model && model->has_exact_ngram ? 1 : 0; }
int kkc_loop_model_loop_T(const kkc_loop_model *model) { return model ? model->cfg.loop.T : 0; }
const char *kkc_loop_model_quant_mode(const kkc_loop_model *model) { return model ? model->quant_mode.c_str() : ""; }

kkc_loop_session *kkc_loop_session_create(kkc_loop_model *model, int max_ctx) {
    return kkc_loop_session_create_ex(model, max_ctx, 0);
}

kkc_loop_session *kkc_loop_session_create_ex(kkc_loop_model *model, int max_ctx, int fp16_kv) {
    if (!model) return nullptr;
    if (max_ctx <= 0) max_ctx = 512;
    auto s = std::make_unique<kkc_loop_session>();
    s->model = model;
    s->max_ctx = max_ctx;
    s->len = 0;
    s->fp16_kv = (fp16_kv != 0);

    const kkcloop::ModelCfg &c = model->cfg;
    const size_t kv_sz = static_cast<size_t>(max_ctx) * c.n_kv_heads * c.head_dim;
    if (s->fp16_kv) {
        s->k_cache_f16.resize(static_cast<size_t>(c.n_kv_slots));
        s->v_cache_f16.resize(static_cast<size_t>(c.n_kv_slots));
        for (int sl = 0; sl < c.n_kv_slots; ++sl) {
            s->k_cache_f16[static_cast<size_t>(sl)].assign(kv_sz, 0);
            s->v_cache_f16[static_cast<size_t>(sl)].assign(kv_sz, 0);
        }
    } else {
        s->k_cache.resize(static_cast<size_t>(c.n_kv_slots));
        s->v_cache.resize(static_cast<size_t>(c.n_kv_slots));
        for (int sl = 0; sl < c.n_kv_slots; ++sl) {
            s->k_cache[static_cast<size_t>(sl)].assign(kv_sz, 0.0f);
            s->v_cache[static_cast<size_t>(sl)].assign(kv_sz, 0.0f);
        }
    }

    const size_t n_sched = c.sched.size();
    const size_t hd_sz = static_cast<size_t>(max_ctx) * c.d_model;
    s->hist_canon_a.resize(n_sched);
    s->hist_canon_c.resize(n_sched);
    s->hist_engram.resize(n_sched);
    for (size_t si = 0; si < n_sched; ++si) {
        int u = c.sched[si];
        int it = c.iters[si];
        if (model->blocks[static_cast<size_t>(u)].canonA_w) s->hist_canon_a[si].assign(hd_sz, 0.0f);
        if (model->blocks[static_cast<size_t>(u)].canonC_w) s->hist_canon_c[si].assign(hd_sz, 0.0f);
        if (c.ngram.enabled && model->engrams[static_cast<size_t>(u)].present &&
            model->engrams[static_cast<size_t>(u)].conv_w &&
            (it == 0 || c.ngram.in_loop == "every")) {
            s->hist_engram[si].assign(hd_sz, 0.0f);
        }
    }

    s->seg_hist.assign(static_cast<size_t>(max_ctx), -1);
    s->key_hist.assign(static_cast<size_t>(max_ctx), 0);
    s->buf_logits.resize(static_cast<size_t>(c.vocab_size));

    // Precompute RoPE cos/sin table once for all positions [0 .. max_ctx)
    const int half = c.rot_dim / 2;
    s->rope_cos_table.resize(static_cast<size_t>(max_ctx) * half);
    s->rope_sin_table.resize(static_cast<size_t>(max_ctx) * half);
    for (int p = 0; p < max_ctx; ++p) {
        const float pf = static_cast<float>(p);
        float *cp = s->rope_cos_table.data() + static_cast<size_t>(p) * half;
        float *sp = s->rope_sin_table.data() + static_cast<size_t>(p) * half;
        for (int i = 0; i < half; ++i) {
            const float ang = pf * model->rope_inv_freq[static_cast<size_t>(i)];
            cp[i] = std::cos(ang);
            sp[i] = std::sin(ang);
        }
    }
    return s.release();
}

void kkc_loop_session_free(kkc_loop_session *session) { delete session; }

void kkc_loop_session_reset(kkc_loop_session *session) {
    if (!session) return;
    session->len = 0;
    session->cached_alt_ids.clear();
    session->cached_alt_w.clear();
    session->cached_seg.clear();
    session->cached_step_bits.clear();
}

int kkc_loop_session_len(const kkc_loop_session *session) { return session ? session->len : 0; }

int kkc_loop_session_truncate(kkc_loop_session *session, int new_len) {
    if (!session || new_len < 0 || new_len > session->len) return KKC_LOOP_ERR_INVALID;
    session->len = new_len;
    session->cached_alt_ids.resize(static_cast<size_t>(new_len) * 3);
    session->cached_alt_w.resize(static_cast<size_t>(new_len) * 3);
    session->cached_seg.resize(static_cast<size_t>(new_len));
    return KKC_LOOP_OK;
}

int kkc_loop_forward_step(kkc_loop_session *session,
                          const int32_t *alt_ids,
                          const float *alt_w,
                          const int8_t *seg,
                          int M,
                          const int *step_bits,
                          int n_step_bits,
                          float *logits_out,
                          int all_logits) {
    if (!session || !alt_ids || !alt_w || !seg || M <= 0) return KKC_LOOP_ERR_INVALID;
    kkc_loop_model *m = session->model;
    const uint64_t start_gen = m->cancel_gen.load(std::memory_order_relaxed);
    std::lock_guard<std::mutex> lk(m->infer_mutex);
    return kkcloop::run_forward_step_locked(session, alt_ids, alt_w, seg, M,
                                            step_bits, n_step_bits, logits_out, all_logits, start_gen);
}

int kkc_loop_convert(kkc_loop_session *session,
                     const kkc_loop_request *req,
                     const kkc_loop_decode_params *dec_params,
                     char *out_buf, int out_buf_size,
                     float *scores_out, int max_cands,
                     kkc_loop_timing *timing_out) {
    if (!session || !req || !out_buf || out_buf_size <= 0 || max_cands <= 0) return KKC_LOOP_ERR_INVALID;
    kkc_loop_model *m = session->model;
    const uint64_t start_gen = m->cancel_gen.load(std::memory_order_relaxed);
    std::lock_guard<std::mutex> lk(m->infer_mutex);

    const auto t_total0 = std::chrono::steady_clock::now();
    const int beam_size = std::max(1, std::min(16, dec_params && dec_params->beam_size > 0 ? dec_params->beam_size : 1));
    const int max_tokens = (dec_params && dec_params->max_tokens > 0) ? dec_params->max_tokens : 64;
    const int n_best = std::max(1, std::min(max_cands, dec_params && dec_params->n_best > 0 ? dec_params->n_best : beam_size));

    std::vector<int> bits;
    if (req->n_step_bits > 0) {
        bits.assign(req->step_bits, req->step_bits + std::min(8, req->n_step_bits));
    } else {
        bits.assign(static_cast<size_t>(std::max(1, m->cfg.loop.T)), 4);
    }

    auto prompt = kkcloop::encode_request(m, req);
    if (prompt.len <= 0 || prompt.len + max_tokens > session->max_ctx) return KKC_LOOP_ERR_INVALID;

    int lcp = 0;
    if (req->reuse_prefix_kv) {
        lcp = kkcloop::compute_lcp(session, prompt, bits, req->reuse_kv_across_bits != 0);
    }
    kkc_loop_session_truncate(session, lcp);
    session->cached_step_bits = bits;

    // 1. Prefill new suffix of prompt [lcp .. prompt.len)
    const auto t_pre0 = std::chrono::steady_clock::now();
    const int feed_n = prompt.len - lcp;
    const int V = m->cfg.vocab_size;
    std::vector<float> first_logits(static_cast<size_t>(V));
    int rc = kkcloop::run_forward_step_locked(
        session,
        prompt.alt_ids.data() + static_cast<size_t>(lcp) * 3,
        prompt.alt_w.data() + static_cast<size_t>(lcp) * 3,
        prompt.seg.data() + lcp,
        feed_n,
        bits.data(), static_cast<int>(bits.size()),
        first_logits.data(), 0, start_gen);
    if (rc != KKC_LOOP_OK) return rc;
    const double prefill_ms = kkcloop::ms_since(t_pre0);

    const int prompt_len = session->len;
    const int32_t eos = m->tok.eos;
    const uint8_t forbid_punct = req->allow_unprompted_punct
        ? 0u
        : static_cast<uint8_t>(0x3Fu & ~kkcloop::punct_mask_of_str(req->reading ? req->reading : ""));
    const uint8_t *tok_punct = m->tok.tok_punct_mask.data();
    const auto t_dec0 = std::chrono::steady_clock::now();
    int total_gen_steps = 0;

    struct FinishedCand {
        std::vector<int32_t> toks;
        float score;
    };
    std::vector<FinishedCand> finished;

    if (beam_size == 1) {
        // Fast greedy path (zero snapshot copying)
        std::vector<int32_t> toks;
        float score = 0.0f;
        const float *cur_lg = first_logits.data();
        for (int step = 0; step < max_tokens; ++step) {
            const kkcloop::LogitsStats st = kkcloop::analyze_logits_masked(cur_lg, V, tok_punct, forbid_punct);
            score += (st.max_val - st.lse);
            if (st.argmax == eos) break;
            toks.push_back(st.argmax);
            ++total_gen_steps;
            if (step + 1 == max_tokens) break;
            int32_t a_id[3] = {st.argmax, 0, 0};
            float a_w[3] = {1.0f, 0.0f, 0.0f};
            int8_t sg = KKC_SEG_OUT;
            rc = kkcloop::run_forward_step_locked(session, a_id, a_w, &sg, 1,
                                                  bits.data(), static_cast<int>(bits.size()),
                                                  session->buf_logits.data(), 0, start_gen);
            if (rc != KKC_LOOP_OK) {
                kkc_loop_session_truncate(session, prompt_len);
                return rc;
            }
            cur_lg = session->buf_logits.data();
        }
        finished.push_back({std::move(toks), score});
    } else {
        // Beam search with shared prompt KV cache & suffix-only snapshots
        struct Beam {
            std::vector<int32_t> toks;
            float score = 0.0f;
            std::vector<float> logits;
            kkcloop::BeamSnapshot snap;
        };
        std::vector<Beam> beams(1);
        beams[0].logits = std::move(first_logits);
        kkcloop::save_suffix(session, prompt_len, beams[0].snap);

        for (int step = 0; step < max_tokens && !beams.empty(); ++step) {
            struct Cand {
                int parent;
                int32_t tok;
                float score;
            };
            std::vector<Cand> cands;
            const int topk_per_beam = std::min(V, beam_size * 2);
            int top_stack[32];
            std::vector<int> top_heap;
            int *top_ptr = top_stack;
            if (topk_per_beam > 32) {
                top_heap.resize(static_cast<size_t>(topk_per_beam));
                top_ptr = top_heap.data();
            }

            for (size_t b = 0; b < beams.size(); ++b) {
                const float *lg = beams[b].logits.data();
                int top_count = 0;
                const float lse = kkcloop::analyze_logits_topk_masked(
                    lg, V, topk_per_beam, top_ptr, top_count, tok_punct, forbid_punct);
                for (int k = 0; k < top_count; ++k) {
                    int t = top_ptr[k];
                    cands.push_back({static_cast<int>(b), t, beams[b].score + (lg[t] - lse)});
                }
            }
            std::sort(cands.begin(), cands.end(), [](const Cand &a, const Cand &b) { return a.score > b.score; });

            std::vector<Beam> next_beams;
            next_beams.reserve(static_cast<size_t>(beam_size));
            for (const Cand &cd : cands) {
                if (cd.tok == eos) {
                    finished.push_back({beams[static_cast<size_t>(cd.parent)].toks, cd.score});
                    continue;
                }
                if (static_cast<int>(next_beams.size()) >= beam_size) continue;
                Beam nb;
                nb.toks = beams[static_cast<size_t>(cd.parent)].toks;
                nb.toks.push_back(cd.tok);
                nb.score = cd.score;
                if (step + 1 < max_tokens) {
                    kkcloop::restore_suffix(session, prompt_len, beams[static_cast<size_t>(cd.parent)].snap);
                    int32_t a_id[3] = {cd.tok, 0, 0};
                    float a_w[3] = {1.0f, 0.0f, 0.0f};
                    int8_t sg = KKC_SEG_OUT;
                    nb.logits.resize(static_cast<size_t>(V));
                    rc = kkcloop::run_forward_step_locked(session, a_id, a_w, &sg, 1,
                                                          bits.data(), static_cast<int>(bits.size()),
                                                          nb.logits.data(), 0, start_gen);
                    if (rc != KKC_LOOP_OK) {
                        kkc_loop_session_truncate(session, prompt_len);
                        return rc;
                    }
                    kkcloop::save_suffix(session, prompt_len, nb.snap);
                    ++total_gen_steps;
                }
                next_beams.push_back(std::move(nb));
                if (static_cast<int>(next_beams.size()) >= beam_size && static_cast<int>(finished.size()) >= n_best) {
                    // Check if best finished beats best active
                    float best_fin = -std::numeric_limits<float>::infinity();
                    for (const auto &f : finished) if (f.score > best_fin) best_fin = f.score;
                    if (best_fin >= next_beams.front().score) break;
                }
            }
            beams = std::move(next_beams);
            if (!finished.empty() && static_cast<int>(finished.size()) >= n_best && !beams.empty()) {
                std::sort(finished.begin(), finished.end(), [](const FinishedCand &a, const FinishedCand &b) { return a.score > b.score; });
                if (finished[static_cast<size_t>(n_best - 1)].score >= beams.front().score) break;
            }
        }
        // Include unfinished beams if fewer than n_best finished
        for (auto &b : beams) {
            finished.push_back({std::move(b.toks), b.score});
        }
    }

    const double decode_ms = kkcloop::ms_since(t_dec0);
    // Preserve prompt KV prefix cleanly for subsequent incremental keystrokes!
    kkc_loop_session_truncate(session, prompt_len);

    std::sort(finished.begin(), finished.end(),
              [](const FinishedCand &a, const FinishedCand &b) { return a.score > b.score; });

    std::unordered_set<std::string> seen;
    int count = 0;
    int written = 0;
    for (const auto &fc : finished) {
        if (count >= n_best) break;
        std::string text = m->tok.decode(fc.toks, prompt.slot_surfaces);
        if (!seen.insert(text).second) continue;
        const int need = static_cast<int>(text.size()) + 1;
        if (written + need > out_buf_size) return KKC_LOOP_ERR_BUFFER;
        std::memcpy(out_buf + written, text.c_str(), static_cast<size_t>(need));
        written += need;
        if (scores_out) scores_out[count] = fc.score;
        ++count;
    }

    if (timing_out) {
        timing_out->prefill_ms = prefill_ms;
        timing_out->decode_ms = decode_ms;
        timing_out->total_ms = kkcloop::ms_since(t_total0);
        timing_out->prompt_tokens = prompt.len;
        timing_out->reused_tokens = lcp;
        timing_out->generated_tokens = total_gen_steps;
    }
    return count;
}

int kkc_loop_score(kkc_loop_session *session,
                   const kkc_loop_request *req,
                   const char *const *candidates, int n_candidates,
                   float *scores_out) {
    if (!session || !req || !candidates || !scores_out || n_candidates <= 0) return KKC_LOOP_ERR_INVALID;
    kkc_loop_model *m = session->model;
    const uint64_t start_gen = m->cancel_gen.load(std::memory_order_relaxed);
    std::lock_guard<std::mutex> lk(m->infer_mutex);

    std::vector<int> bits;
    if (req->n_step_bits > 0) {
        bits.assign(req->step_bits, req->step_bits + std::min(8, req->n_step_bits));
    } else {
        bits.assign(static_cast<size_t>(std::max(1, m->cfg.loop.T)), 4);
    }

    auto prompt = kkcloop::encode_request(m, req);
    if (prompt.len <= 0 || prompt.len >= session->max_ctx) return KKC_LOOP_ERR_INVALID;

    int lcp = req->reuse_prefix_kv ? kkcloop::compute_lcp(session, prompt, bits, req->reuse_kv_across_bits != 0) : 0;
    kkc_loop_session_truncate(session, lcp);
    session->cached_step_bits = bits;

    const int V = m->cfg.vocab_size;
    std::vector<float> first_logits(static_cast<size_t>(V));
    int rc = kkcloop::run_forward_step_locked(
        session,
        prompt.alt_ids.data() + static_cast<size_t>(lcp) * 3,
        prompt.alt_w.data() + static_cast<size_t>(lcp) * 3,
        prompt.seg.data() + lcp,
        prompt.len - lcp,
        bits.data(), static_cast<int>(bits.size()),
        first_logits.data(), 0, start_gen);
    if (rc != KKC_LOOP_OK) return rc;

    const int prompt_len = session->len;
    const float first_lse = kkcloop::log_sum_exp(first_logits.data(), V);
    const int32_t eos = m->tok.eos;

    for (int ci = 0; ci < n_candidates; ++ci) {
        kkc_loop_session_truncate(session, prompt_len);
        if (!candidates[ci] || !*candidates[ci]) {
            scores_out[ci] = -1e30f;
            continue;
        }
        std::vector<int32_t> cids;
        // Registered words must be scored as their <Ek> slot, the way the model writes them
        encode_draft_tokens(m, prompt, candidates[ci], cids);
        if (cids.empty() || prompt_len + static_cast<int>(cids.size()) > session->max_ctx) {
            scores_out[ci] = -1e30f;
            continue;
        }
        const int M = static_cast<int>(cids.size());
        std::vector<int32_t> aids(static_cast<size_t>(M) * 3, 0);
        std::vector<float> aw(static_cast<size_t>(M) * 3, 0.0f);
        std::vector<int8_t> sg(static_cast<size_t>(M), KKC_SEG_OUT);
        for (int t = 0; t < M; ++t) { aids[static_cast<size_t>(t) * 3] = cids[static_cast<size_t>(t)]; aw[static_cast<size_t>(t) * 3] = 1.0f; }
        std::vector<float> all_lg(static_cast<size_t>(M) * V);
        rc = kkcloop::run_forward_step_locked(session, aids.data(), aw.data(), sg.data(), M,
                                              bits.data(), static_cast<int>(bits.size()),
                                              all_lg.data(), 1, start_gen);
        if (rc != KKC_LOOP_OK) {
            kkc_loop_session_truncate(session, prompt_len);
            return rc;
        }
        float lp = first_logits[static_cast<size_t>(cids[0])] - first_lse;
        for (int t = 0; t < M; ++t) {
            const float *lg = all_lg.data() + static_cast<size_t>(t) * V;
            float lse = kkcloop::log_sum_exp(lg, V);
            int32_t nxt = (t + 1 < M) ? cids[static_cast<size_t>(t + 1)] : eos;
            lp += lg[static_cast<size_t>(nxt)] - lse;
        }
        scores_out[ci] = lp;
    }

    kkc_loop_session_truncate(session, prompt_len);
    return KKC_LOOP_OK;
}

}  // extern "C"

namespace {

// Incremental KV-preserving track for prompt + output tokens (mirroring jpconv.cpp Track)
class RefineTrack {
public:
    RefineTrack(kkc_loop_session *s, const kkcloop::EncodedPrompt &prompt,
                const std::vector<int> &bits, bool reuse_prefix, bool reuse_across_bits, uint64_t start_gen)
        : s_(s), prompt_(prompt), bits_(bits),
          reuse_prefix_(reuse_prefix), reuse_across_bits_(reuse_across_bits), start_gen_(start_gen) {}

    // Ensure session holds prompt + tokens, computing logits predicting tokens[from .. tokens.size()]
    int feed(const std::vector<int32_t> &tokens, size_t from) {
        const int plen = prompt_.len;
        const int V = s_->model->cfg.vocab_size;
        const size_t n_tok = tokens.size();
        if (from > n_tok) return KKC_LOOP_ERR_INVALID;
        if (plen + static_cast<int>(n_tok) > s_->max_ctx) return KKC_LOOP_ERR_INVALID;

        int lfrom = 0;
        int M = 0;
        if (!prompt_fed_) {
            int lcp = 0;
            if (reuse_prefix_) {
                if (from == 0) {
                    lcp = kkcloop::compute_lcp(s_, prompt_, bits_, reuse_across_bits_);
                } else {
                    // Can reuse full prompt if exact match since we don't need prompt[plen-1] logits
                    if (reuse_across_bits_ || s_->cached_step_bits == bits_) {
                        const int lim = std::min(s_->len, plen);
                        for (; lcp < lim; ++lcp) {
                            if (s_->cached_seg[static_cast<size_t>(lcp)] != prompt_.seg[static_cast<size_t>(lcp)]) break;
                            bool same = true;
                            for (int j = 0; j < 3; ++j) {
                                if (s_->cached_alt_ids[static_cast<size_t>(lcp) * 3 + j] != prompt_.alt_ids[static_cast<size_t>(lcp) * 3 + j] ||
                                    std::fabs(s_->cached_alt_w[static_cast<size_t>(lcp) * 3 + j] - prompt_.alt_w[static_cast<size_t>(lcp) * 3 + j]) > 1e-6f) {
                                    same = false;
                                    break;
                                }
                            }
                            if (!same) break;
                        }
                    }
                }
            }
            reused_tokens_ = lcp;
            kkc_loop_session_truncate(s_, lcp);
            s_->cached_step_bits = bits_;

            const int p_new = plen - lcp;
            M = p_new + static_cast<int>(n_tok);
            lfrom = p_new + static_cast<int>(from) - 1;
            aids_.resize(static_cast<size_t>(M) * 3);
            aw_.resize(static_cast<size_t>(M) * 3);
            seg_.resize(static_cast<size_t>(M));
            if (p_new > 0) {
                std::memcpy(aids_.data(), prompt_.alt_ids.data() + static_cast<size_t>(lcp) * 3, static_cast<size_t>(p_new) * 3 * sizeof(int32_t));
                std::memcpy(aw_.data(), prompt_.alt_w.data() + static_cast<size_t>(lcp) * 3, static_cast<size_t>(p_new) * 3 * sizeof(float));
                std::memcpy(seg_.data(), prompt_.seg.data() + lcp, static_cast<size_t>(p_new));
            }
            for (size_t i = 0; i < n_tok; ++i) {
                const size_t o = static_cast<size_t>(p_new) + i;
                aids_[o * 3 + 0] = tokens[i]; aids_[o * 3 + 1] = 0; aids_[o * 3 + 2] = 0;
                aw_[o * 3 + 0] = 1.0f; aw_[o * 3 + 1] = 0.0f; aw_[o * 3 + 2] = 0.0f;
                seg_[o] = KKC_SEG_OUT;
            }
        } else if (from == 0) {
            kkc_loop_session_truncate(s_, plen - 1);
            M = 1 + static_cast<int>(n_tok);
            lfrom = 0;
            aids_.resize(static_cast<size_t>(M) * 3);
            aw_.resize(static_cast<size_t>(M) * 3);
            seg_.resize(static_cast<size_t>(M));
            for (int j = 0; j < 3; ++j) {
                aids_[j] = prompt_.alt_ids[static_cast<size_t>(plen - 1) * 3 + j];
                aw_[j] = prompt_.alt_w[static_cast<size_t>(plen - 1) * 3 + j];
            }
            seg_[0] = prompt_.seg[static_cast<size_t>(plen - 1)];
            for (size_t i = 0; i < n_tok; ++i) {
                const size_t o = 1 + i;
                aids_[o * 3 + 0] = tokens[i]; aids_[o * 3 + 1] = 0; aids_[o * 3 + 2] = 0;
                aw_[o * 3 + 0] = 1.0f; aw_[o * 3 + 1] = 0.0f; aw_[o * 3 + 2] = 0.0f;
                seg_[o] = KKC_SEG_OUT;
            }
        } else {
            size_t keep = 0;
            while (keep < fed_.size() && keep < n_tok && fed_[keep] == tokens[keep]) ++keep;
            const size_t start = std::min(keep, from - 1);
            kkc_loop_session_truncate(s_, plen + static_cast<int>(start));
            M = static_cast<int>(n_tok - start);
            lfrom = static_cast<int>((from - 1) - start);
            aids_.resize(static_cast<size_t>(M) * 3);
            aw_.resize(static_cast<size_t>(M) * 3);
            seg_.resize(static_cast<size_t>(M));
            for (int i = 0; i < M; ++i) {
                aids_[static_cast<size_t>(i) * 3 + 0] = tokens[start + static_cast<size_t>(i)];
                aids_[static_cast<size_t>(i) * 3 + 1] = 0;
                aids_[static_cast<size_t>(i) * 3 + 2] = 0;
                aw_[static_cast<size_t>(i) * 3 + 0] = 1.0f;
                aw_[static_cast<size_t>(i) * 3 + 1] = 0.0f;
                aw_[static_cast<size_t>(i) * 3 + 2] = 0.0f;
                seg_[static_cast<size_t>(i)] = KKC_SEG_OUT;
            }
        }

        const int n_out = M - lfrom;
        logits_buf_.resize(static_cast<size_t>(n_out) * V);
        int rc = kkcloop::run_forward_step_locked(
            s_, aids_.data(), aw_.data(), seg_.data(), M,
            bits_.data(), static_cast<int>(bits_.size()),
            logits_buf_.data(), 1, start_gen_, lfrom);
        if (rc != KKC_LOOP_OK) {
            prompt_fed_ = false;
            fed_.clear();
            return rc;
        }
        prompt_fed_ = true;
        fed_ = tokens;
        logits_from_tok_ = from;
        total_fed_ += M;
        return KKC_LOOP_OK;
    }

    const float *logits_for(size_t i) const {
        const int V = s_->model->cfg.vocab_size;
        return logits_buf_.data() + (i - logits_from_tok_) * static_cast<size_t>(V);
    }

    template <typename PickFn>
    int extend(std::vector<int32_t> &tokens, size_t max_tokens, size_t max_chars, bool &ended, PickFn &&pick) {
        ended = false;
        if (int rc = feed(tokens, tokens.size()); rc != KKC_LOOP_OK) return rc;
        const kkcloop::Tokenizer &tk = s_->model->tok;
        const int32_t eos = tk.eos;
        size_t chars = kkcloop::count_utf8_chars(tk.decode(tokens, prompt_.slot_surfaces));
        const float *lg = logits_for(tokens.size());
        while (true) {
            const int32_t t = pick(lg);
            if (t == eos) {
                ended = true;
                break;
            }
            tokens.push_back(t);
            chars += tk.output_chars(t, prompt_.slot_surfaces);
            if (tokens.size() >= max_tokens || chars > max_chars) break;
            int32_t a_id[3] = {t, 0, 0};
            float a_w[3] = {1.0f, 0.0f, 0.0f};
            int8_t sg = KKC_SEG_OUT;
            int rc = kkcloop::run_forward_step_locked(
                s_, a_id, a_w, &sg, 1,
                bits_.data(), static_cast<int>(bits_.size()),
                s_->buf_logits.data(), 0, start_gen_, 0);
            if (rc != KKC_LOOP_OK) return rc;
            fed_.push_back(t);
            total_fed_ += 1;
            lg = s_->buf_logits.data();
        }
        return KKC_LOOP_OK;
    }

    void finish_prompt_only() {
        if (prompt_fed_ && s_->len >= prompt_.len) {
            kkc_loop_session_truncate(s_, prompt_.len);
        } else if (s_->len > prompt_.len) {
            kkc_loop_session_truncate(s_, prompt_.len);
        }
    }

    int reused_tokens() const { return reused_tokens_; }
    int total_fed() const { return total_fed_; }
    const std::vector<int32_t> &fed() const { return fed_; }

private:
    kkc_loop_session *s_;
    const kkcloop::EncodedPrompt &prompt_;
    std::vector<int> bits_;
    bool reuse_prefix_;
    bool reuse_across_bits_;
    uint64_t start_gen_;
    bool prompt_fed_ = false;
    std::vector<int32_t> fed_;
    std::vector<float> logits_buf_;
    size_t logits_from_tok_ = 0;
    int reused_tokens_ = 0;
    int total_fed_ = 0;
    std::vector<int32_t> aids_;
    std::vector<float> aw_;
    std::vector<int8_t> seg_;
};

// プロンプトの後ろに続く複数の候補を木として持ち、足りない節だけを1回の forward でまとめて計算する。
// 節ごとに「その次のトークン」の logits を残すので、同じ書き出しの候補どうしは計算を共有する。
class TreeVerifier {
public:
    TreeVerifier(kkc_loop_session *s, const kkcloop::EncodedPrompt &prompt, const std::vector<int> &bits,
                 bool reuse_prefix, bool reuse_across_bits, uint64_t start_gen, uint8_t forbid_punct)
        : s_(s), prompt_(prompt), bits_(bits), reuse_prefix_(reuse_prefix),
          reuse_across_bits_(reuse_across_bits), start_gen_(start_gen), forbid_punct_(forbid_punct) {}

    // paths の前から入るだけを計算し、n_done に入った数を返す。入りきらなければ古い節を捨ててやり直す
    int ensure(const std::vector<const std::vector<int32_t> *> &paths, size_t &n_done) {
        n_done = 0;
        int rc = add(paths, n_done);
        if (rc == KKC_LOOP_OK && n_done == 0 && !paths.empty()) {
            drop_nodes();
            rc = add(paths, n_done);
            if (rc == KKC_LOOP_OK && n_done == 0) rc = KKC_LOOP_ERR_INVALID;
        }
        return rc;
    }

    // tokens の先頭 n 個まで進んだところの logits。まだ計算していなければ nullptr
    const float *logits_after(const std::vector<int32_t> &tokens, size_t n, kkcloop::LogitsStats *stats = nullptr) const {
        if (!prompt_fed_) return nullptr;
        int node = kRoot;
        for (size_t i = 0; i < n; ++i) {
            node = child(node, tokens[i]);
            if (node < 0) return nullptr;
        }
        if (stats) *stats = node == kRoot ? root_stats_ : nodes_[static_cast<size_t>(node)].stats;
        return node == kRoot ? root_logits_.data() : nodes_[static_cast<size_t>(node)].logits;
    }

    // 次の打鍵で使い回せるよう、プロンプトの分だけを残す
    void finish_prompt_only() {
        if (s_->len > prompt_.len) kkc_loop_session_truncate(s_, prompt_.len);
        nodes_.clear();
        blocks_.clear();
        prompt_fed_ = false;
    }

    int reused_tokens() const { return reused_tokens_; }
    int total_fed() const { return total_fed_; }

private:
    static constexpr int kRoot = -1;
    static constexpr int kMissing = -2;

    struct Node {
        int32_t token;
        int parent;
        int depth;  // プロンプトの直後が 0
        const float *logits;
        kkcloop::LogitsStats stats;  // 句読点の抑制込みの argmax と、全体の log-sum-exp
    };

    int child(int parent, int32_t token) const {
        for (size_t i = 0; i < nodes_.size(); ++i) {
            if (nodes_[i].parent == parent && nodes_[i].token == token) return static_cast<int>(i);
        }
        return kMissing;
    }

    void drop_nodes() {
        nodes_.clear();
        blocks_.clear();
        if (prompt_fed_) kkc_loop_session_truncate(s_, prompt_.len);
    }

    int add(const std::vector<const std::vector<int32_t> *> &paths, size_t &n_done) {
        const int plen = prompt_.len;
        const int V = s_->model->cfg.vocab_size;
        const size_t old_nodes = nodes_.size();
        const size_t room = static_cast<size_t>(std::max(0, s_->max_ctx - plen));

        // 節 i はセッションの plen + i 番目に置く
        for (const auto *path : paths) {
            const size_t mark = nodes_.size();
            int node = kRoot;
            for (int32_t tok : *path) {
                int next = child(node, tok);
                if (next < 0) {
                    next = static_cast<int>(nodes_.size());
                    nodes_.push_back({tok, node, node == kRoot ? 0 : nodes_[static_cast<size_t>(node)].depth + 1, nullptr, {}});
                }
                node = next;
            }
            if (nodes_.size() > room) {
                nodes_.resize(mark);
                break;
            }
            ++n_done;
        }
        if (n_done == 0) return KKC_LOOP_OK;

        int lcp = plen;
        if (!prompt_fed_) {
            lcp = reuse_prefix_ ? kkcloop::compute_lcp(s_, prompt_, bits_, reuse_across_bits_) : 0;
            kkc_loop_session_truncate(s_, lcp);
            s_->cached_step_bits = bits_;
            reused_tokens_ = lcp;
        }
        const int p_new = plen - lcp;
        const int n_new = static_cast<int>(nodes_.size() - old_nodes);
        const int M = p_new + n_new;
        if (M == 0) return KKC_LOOP_OK;

        int stride = 1;
        for (size_t i = old_nodes; i < nodes_.size(); ++i) stride = std::max(stride, nodes_[i].depth + 1);
        std::vector<int32_t> aids(static_cast<size_t>(M) * 3, 0);
        std::vector<float> aw(static_cast<size_t>(M) * 3, 0.0f);
        std::vector<int8_t> seg(static_cast<size_t>(M), KKC_SEG_OUT);
        std::vector<int> pos(static_cast<size_t>(M)), shared(static_cast<size_t>(M));
        std::vector<int> chain(static_cast<size_t>(M) * stride, 0);
        for (int t = 0; t < p_new; ++t) {
            const size_t src = static_cast<size_t>(lcp + t);
            for (size_t j = 0; j < 3; ++j) {
                aids[static_cast<size_t>(t) * 3 + j] = prompt_.alt_ids[src * 3 + j];
                aw[static_cast<size_t>(t) * 3 + j] = prompt_.alt_w[src * 3 + j];
            }
            seg[static_cast<size_t>(t)] = prompt_.seg[src];
            pos[static_cast<size_t>(t)] = lcp + t;
            shared[static_cast<size_t>(t)] = lcp + t + 1;
        }
        for (int i = 0; i < n_new; ++i) {
            const size_t t = static_cast<size_t>(p_new + i);
            int node = static_cast<int>(old_nodes) + i;
            const Node &nd = nodes_[static_cast<size_t>(node)];
            aids[t * 3] = nd.token;
            aw[t * 3] = 1.0f;
            pos[t] = plen + nd.depth;
            shared[t] = plen;
            for (int dep = nd.depth; dep >= 0; --dep) {
                chain[t * static_cast<size_t>(stride) + static_cast<size_t>(dep)] = plen + node;
                node = nodes_[static_cast<size_t>(node)].parent;
            }
        }

        const kkcloop::TreeLayout layout{pos.data(), shared.data(), chain.data(), stride};
        const int lfrom = p_new > 0 ? p_new - 1 : 0;
        std::unique_ptr<float[]> out(new float[static_cast<size_t>(M - lfrom) * V]);
        const int rc = kkcloop::run_forward_step_locked(
            s_, aids.data(), aw.data(), seg.data(), M, bits_.data(), static_cast<int>(bits_.size()),
            out.get(), 1, start_gen_, lfrom, &layout);
        if (rc != KKC_LOOP_OK) {
            nodes_.resize(old_nodes);
            return rc;
        }
        const int n_rows = M - lfrom;
        std::vector<kkcloop::LogitsStats> stats(static_cast<size_t>(n_rows));
        kkcloop::for_tokens(*s_->model->pool, n_rows, [&](int r) {
            stats[static_cast<size_t>(r)] = kkcloop::analyze_logits_masked(
                out.get() + static_cast<size_t>(r) * V, V, s_->model->tok.tok_punct_mask.data(), forbid_punct_);
        });
        size_t row = 0;
        if (p_new > 0) {
            root_logits_.assign(out.get(), out.get() + V);
            root_stats_ = stats[row++];
            prompt_fed_ = true;
        }
        for (size_t i = old_nodes; i < nodes_.size(); ++i, ++row) {
            nodes_[i].logits = out.get() + row * static_cast<size_t>(V);
            nodes_[i].stats = stats[row];
        }
        blocks_.push_back(std::move(out));
        total_fed_ += M;
        return KKC_LOOP_OK;
    }

    kkc_loop_session *s_;
    const kkcloop::EncodedPrompt &prompt_;
    std::vector<int> bits_;
    bool reuse_prefix_;
    bool reuse_across_bits_;
    uint64_t start_gen_;
    bool prompt_fed_ = false;
    std::vector<Node> nodes_;
    std::vector<std::unique_ptr<float[]>> blocks_;  // 節の logits の実体
    std::vector<float> root_logits_;
    kkcloop::LogitsStats root_stats_{};
    uint8_t forbid_punct_;
    int reused_tokens_ = 0;
    int total_fed_ = 0;
};

// 途中まで決まった文の続きを、よく似た文 ref から見当をつける
struct TailGuess {
    const std::vector<int32_t> *ref;
    size_t next;  // ref のうち、次に来そうなトークンの位置

    // t が決まったので位置を進める。見当と違えば、少し先に同じものがあればそこへ、なければ1つ置き換わったとみなす
    void advance(int32_t t) {
        for (size_t k = next; k < std::min(ref->size(), next + 4); ++k) {
            if ((*ref)[k] == t) {
                next = k + 1;
                return;
            }
        }
        next = std::min(ref->size(), next + 1);
    }
    void append_to(std::vector<int32_t> &path, size_t max_tokens) const {
        for (size_t k = next; k < ref->size() && path.size() < max_tokens; ++k) path.push_back((*ref)[k]);
    }
};

}  // namespace

extern "C" {

int kkc_loop_refine(kkc_loop_session *verifier_session,
                    kkc_loop_session *drafter_session,
                    const kkc_loop_request *req,
                    const char *const *drafts, int n_drafts,
                    const kkc_loop_refine_params *params_in,
                    char *out_buf, int out_buf_size,
                    float *scores_out, int max_cands,
                    kkc_loop_refine_timing *timing_out) {
    if (!verifier_session || !req || !out_buf || out_buf_size <= 0 || max_cands <= 0) return KKC_LOOP_ERR_INVALID;
    if (n_drafts < 0 || (n_drafts > 0 && !drafts)) return KKC_LOOP_ERR_INVALID;
    kkc_loop_model *m = verifier_session->model;
    if (drafter_session && drafter_session->model != m) return KKC_LOOP_ERR_INVALID;
    if (drafter_session == verifier_session) drafter_session = nullptr;

    const kkc_loop_refine_params params = params_in ? *params_in : kkc_loop_refine_default_params();
    const uint64_t start_gen = m->cancel_gen.load(std::memory_order_relaxed);
    std::lock_guard<std::mutex> lk(m->infer_mutex);

    const auto t_total0 = std::chrono::steady_clock::now();
    double draft_ms = 0.0;
    double verify_ms = 0.0;
    double alt_ms = 0.0;

    const int V = m->cfg.vocab_size;
    const int32_t eos = m->tok.eos;
    const int T = std::max(1, m->cfg.loop.T);

    std::vector<int> v_bits;
    if (req->n_step_bits > 0) {
        v_bits.assign(req->step_bits, req->step_bits + std::min(8, req->n_step_bits));
    } else {
        v_bits.assign(static_cast<size_t>(T), 4);
    }

    std::vector<int> d_bits;
    if (params.n_draft_step_bits > 0) {
        d_bits.assign(params.draft_step_bits, params.draft_step_bits + std::min(8, params.n_draft_step_bits));
    } else if (m->has_matquant) {
        d_bits.assign(static_cast<size_t>(T), 2);
    } else {
        d_bits = v_bits;
    }

    auto prompt = kkcloop::encode_request(m, req);
    const int min_ctx = drafter_session ? std::min(verifier_session->max_ctx, drafter_session->max_ctx) : verifier_session->max_ctx;
    if (prompt.len <= 0 || prompt.len + 2 >= min_ctx) return KKC_LOOP_ERR_INVALID;

    const size_t max_tokens = std::min<size_t>(
        static_cast<size_t>(params.max_tokens > 0 ? params.max_tokens : 64),
        static_cast<size_t>(min_ctx - prompt.len));
    const int max_rounds = params.max_rounds > 0 ? params.max_rounds : 6;
    const int n_alts = std::max(0, params.n_alternatives);
    const float alt_min_logratio = std::log(params.alt_min_ratio > 0.0f ? params.alt_min_ratio : 0.25f);
    const size_t reading_chars = req->reading ? kkcloop::count_utf8_chars(req->reading) : 0;
    const size_t max_chars = reading_chars > 0 ? (reading_chars + 3) : 64;

    const uint8_t forbid_punct = req->allow_unprompted_punct
        ? 0u
        : static_cast<uint8_t>(0x3Fu & ~kkcloop::punct_mask_of_str(req->reading ? req->reading : ""));
    const uint8_t *tok_punct = m->tok.tok_punct_mask.data();
    TreeVerifier v_track(verifier_session, prompt, v_bits, req->reuse_prefix_kv != 0, req->reuse_kv_across_bits != 0, start_gen, forbid_punct);
    std::unique_ptr<RefineTrack> d_track;
    if (drafter_session) {
        d_track = std::make_unique<RefineTrack>(drafter_session, prompt, d_bits, req->reuse_prefix_kv != 0, req->reuse_kv_across_bits != 0, start_gen);
    }

    struct AltBranch {
        std::vector<int32_t> tokens;
        float logprob;  // sum of logprobs of tokens (+ EOS if complete)
        bool complete;
    };

    std::vector<int32_t> accepted;
    size_t accepted_chars = 0;
    float logprob = 0.0f;
    bool finished = false;
    std::vector<AltBranch> alts;
    size_t best_stop_len = 0;
    float best_stop_logprob = -std::numeric_limits<float>::infinity();

    auto token_chars = [&](int32_t t) -> size_t { return m->tok.output_chars(t, prompt.slot_surfaces); };


    auto observe = [&](const float *lg) -> int32_t {
        int32_t g = 0;
        float lse = 0.0f;
        int top4[4];
        int top_count = 0;
        if (n_alts > 0) {
            lse = kkcloop::analyze_logits_topk_masked(lg, V, 4, top4, top_count, tok_punct, forbid_punct);
            g = top_count > 0 ? static_cast<int32_t>(top4[0]) : eos;
        } else {
            const kkcloop::LogitsStats st = kkcloop::analyze_logits_masked(lg, V, tok_punct, forbid_punct);
            g = st.argmax;
            lse = st.lse;
        }
        const float lp_g = lg[g] - lse;
        const float lp_eos = lg[eos] - lse;
        if (n_alts > 0) {
            for (int k = 0; k < top_count; ++k) {
                const int32_t t = static_cast<int32_t>(top4[k]);
                if (t == g || t == eos) continue;
                const float lp_t = lg[t] - lse;
                if (lp_t - lp_g < alt_min_logratio) continue;
                AltBranch a;
                a.tokens = accepted;
                a.tokens.push_back(t);
                a.logprob = logprob + lp_t;
                a.complete = false;
                alts.push_back(std::move(a));
            }
            if (g != eos && !accepted.empty() && (lp_eos - lp_g) >= alt_min_logratio) {
                alts.push_back({accepted, logprob + lp_eos, true});
            }
        }
        if (g != eos && !accepted.empty() && (logprob + lp_eos) > best_stop_logprob) {
            best_stop_len = accepted.size();
            best_stop_logprob = logprob + lp_eos;
        }
        logprob += lp_g;
        return g;
    };

    auto within_limits = [&] { return accepted.size() < max_tokens && accepted_chars <= max_chars; };

    // 途中で失敗・中止したとき、プロンプトの KV だけを残して抜ける
    auto bail = [&](int rc) {
        v_track.finish_prompt_only();
        if (d_track) d_track->finish_prompt_only();
        return rc;
    };

    // Encode external drafts. drafts[0] leads verification; the others are only scored,
    // but they ride along in the same forward and may also lead the greedy path after a mismatch.
    std::vector<int32_t> draft;
    std::vector<std::vector<int32_t>> extras;
    for (int i = 0; i < n_drafts; ++i) {
        if (!drafts[i] || !*drafts[i]) continue;
        std::vector<int32_t> dt;
        encode_draft_tokens(m, prompt, drafts[i], dt);
        if (i == 0) {
            draft = dt;
            if (draft.size() > max_tokens) draft.resize(max_tokens);
        }
        if (!params.score_extra_drafts || dt.empty() || dt.size() > max_tokens) continue;
        if (forbid_punct && (kkcloop::punct_mask_of_str(drafts[i]) & forbid_punct) != 0) continue;
        if (std::find(extras.begin(), extras.end(), dt) == extras.end()) extras.push_back(std::move(dt));
    }

    int verify_rounds = 0;
    int draft_tokens_accepted = 0;

    // Greedy decode: walk the computed tree as far as it goes, then extend it with the next guess
    TailGuess guess{&draft, 0};
    while (!finished && within_limits()) {
        if (kkcloop::is_cancelled(m, start_gen)) return bail(KKC_LOOP_CANCELLED);
        std::vector<int32_t> path = accepted;
        guess.append_to(path, max_tokens);
        if (d_track && path.size() == accepted.size() && verify_rounds < max_rounds &&
            (verify_rounds > 0 || params.self_draft_when_empty)) {
            const auto td0 = std::chrono::steady_clock::now();
            bool d_ended = false;
            int rc = d_track->extend(path, max_tokens, max_chars, d_ended, [V, tok_punct, forbid_punct](const float *lg) -> int32_t {
                return kkcloop::argmax_masked(lg, V, tok_punct, forbid_punct);
            });
            draft_ms += kkcloop::ms_since(td0);
            if (rc != KKC_LOOP_OK) return bail(rc);
        }

        std::vector<const std::vector<int32_t> *> paths{&path};
        if (verify_rounds == 0) for (const auto &e : extras) paths.push_back(&e);
        const auto tv0 = std::chrono::steady_clock::now();
        size_t n_done = 0;
        const int rc = v_track.ensure(paths, n_done);
        verify_ms += kkcloop::ms_since(tv0);
        if (rc != KKC_LOOP_OK) return bail(rc);
        ++verify_rounds;

        while (within_limits()) {
            const float *lg = v_track.logits_after(accepted, accepted.size());
            if (!lg) break;
            const int32_t g = observe(lg);
            if (g == eos) {
                finished = true;
                break;
            }
            if (accepted.size() < path.size() && path[accepted.size()] == g) ++draft_tokens_accepted;
            accepted.push_back(g);
            accepted_chars += token_chars(g);
            guess.advance(g);
        }
    }
    if (!finished && best_stop_len > 0) {
        accepted.resize(best_stop_len);
        logprob = best_stop_logprob;
    }

    struct ScoredEntry {
        std::string text;
        float score;
    };
    std::vector<ScoredEntry> entries;
    if (!accepted.empty()) {
        entries.push_back({m->tok.decode(accepted, prompt.slot_surfaces), logprob});
    }

    // Complete branch alternatives + score extra drafts, all advancing together one forward at a time
    const auto ta0 = std::chrono::steady_clock::now();
    struct Pending {
        std::vector<int32_t> tokens;
        size_t scored;  // logprob covers tokens[0 .. scored)
        float logprob;
        bool open;      // true: keep writing greedily after tokens, false: only EOS is left
        size_t chars;
        TailGuess guess;
        bool done;
    };
    std::vector<Pending> pending;
    if (n_alts > 0) {
        std::stable_sort(alts.begin(), alts.end(),
                         [](const AltBranch &a, const AltBranch &b) { return a.logprob > b.logprob; });
        int taken = 0;
        for (AltBranch &a : alts) {
            if (taken >= n_alts) break;
            if (a.complete) {
                if (a.tokens == accepted) continue;
                entries.push_back({m->tok.decode(a.tokens, prompt.slot_surfaces), a.logprob});
            } else {
                const size_t n = a.tokens.size();
                const size_t chars = kkcloop::count_utf8_chars(m->tok.decode(a.tokens, prompt.slot_surfaces));
                TailGuess tail{&accepted, std::min(n - 1, accepted.size())};
                tail.advance(a.tokens.back());
                pending.push_back({std::move(a.tokens), n, a.logprob, true, chars, tail, false});
            }
            ++taken;
        }
    }
    for (auto &e : extras) {
        if (e == accepted) continue;
        pending.push_back({std::move(e), 0, 0.0f, false, 0, TailGuess{&accepted, accepted.size()}, false});
    }

    // 計算済みの logits で進めるだけ進める
    auto advance_pending = [&](Pending &p) {
        kkcloop::LogitsStats st{};
        while (const float *lg = v_track.logits_after(p.tokens, p.scored, &st)) {
            if (p.scored < p.tokens.size()) {
                p.logprob += lg[p.tokens[p.scored++]] - st.lse;
                continue;
            }
            if (!p.open || st.argmax == eos) {
                p.logprob += lg[eos] - st.lse;
                p.done = true;
                return;
            }
            p.logprob += st.max_val - st.lse;
            p.tokens.push_back(st.argmax);
            ++p.scored;
            p.chars += token_chars(st.argmax);
            p.guess.advance(st.argmax);
            if (p.tokens.size() >= max_tokens || p.chars > max_chars) p.open = false;
            if (p.tokens.size() > max_tokens) {  // 長すぎるものは候補に出さない
                p.done = true;
                return;
            }
        }
    };
    while (true) {
        std::vector<std::vector<int32_t>> want;
        for (Pending &p : pending) {
            if (!p.done) advance_pending(p);
            if (p.done) continue;
            want.push_back(p.tokens);
            if (p.open) p.guess.append_to(want.back(), max_tokens);
        }
        if (want.empty()) break;
        if (kkcloop::is_cancelled(m, start_gen)) return bail(KKC_LOOP_CANCELLED);
        std::vector<const std::vector<int32_t> *> paths;
        for (const auto &w : want) paths.push_back(&w);
        size_t n_done = 0;
        const int rc = v_track.ensure(paths, n_done);
        if (rc != KKC_LOOP_OK) return bail(rc);
    }
    for (const Pending &p : pending) {
        if (p.tokens.size() > max_tokens) continue;
        entries.push_back({m->tok.decode(p.tokens, prompt.slot_surfaces), p.logprob});
    }
    alt_ms = kkcloop::ms_since(ta0);

    // Preserve prompt KV prefix cleanly for subsequent incremental keystrokes!
    v_track.finish_prompt_only();
    if (d_track) d_track->finish_prompt_only();

    // A byte-token character may be left unfinished (e.g. "錠前<0xE3><0x83>鍵"). Never show such broken text
    entries.erase(std::remove_if(entries.begin(), entries.end(),
                                 [](const ScoredEntry &e) { return !kkcloop::is_valid_utf8(e.text); }),
                  entries.end());

    std::stable_sort(entries.begin(), entries.end(),
                     [](const ScoredEntry &a, const ScoredEntry &b) { return a.score > b.score; });

    std::unordered_set<std::string> seen;
    int count = 0;
    int written = 0;
    for (const auto &e : entries) {
        if (count >= max_cands) break;
        if (e.text.empty() || !seen.insert(e.text).second) continue;
        const int need = static_cast<int>(e.text.size()) + 1;
        if (written + need > out_buf_size) return KKC_LOOP_ERR_BUFFER;
        std::memcpy(out_buf + written, e.text.c_str(), static_cast<size_t>(need));
        written += need;
        if (scores_out) scores_out[count] = e.score;
        ++count;
    }

    if (timing_out) {
        timing_out->draft_ms = draft_ms;
        timing_out->verify_ms = verify_ms;
        timing_out->alt_ms = alt_ms;
        timing_out->total_ms = kkcloop::ms_since(t_total0);
        timing_out->prompt_tokens = prompt.len;
        timing_out->reused_tokens = v_track.reused_tokens();
        timing_out->verify_rounds = verify_rounds;
        timing_out->verify_tokens_fed = v_track.total_fed();
        timing_out->draft_tokens_accepted = draft_tokens_accepted;
        timing_out->total_output_tokens = static_cast<int>(accepted.size());
    }
    return count;
}

}  // extern "C"
