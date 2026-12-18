#include "jpconv.h"

#include <algorithm>
#include <atomic>
#include <cmath>
#include <cstdio>
#include <cstring>
#include <memory>
#include <mutex>
#include <optional>
#include <string>
#include <string_view>
#include <unordered_set>
#include <vector>

#include "dict.h"
#include "llama.h"
#include "prompt.h"

#ifndef _WIN32
#include <unistd.h>
#endif

using namespace jpconv;

namespace {

// 左右の文脈に使う文字数の上限。azooKey（ZenzPromptBuilder）と同じ。左は末尾、右は先頭を残す
constexpr size_t kMaxContextChars = 40;

// zenz は「文脈＋読み＋変換結果」の合計がおよそ240文字を超えると急に崩れる
// （AJIMEE-Bench での実測：200〜239文字で正解率59%、240〜279文字で19%、280文字以上で0%）。
// 読みが長いときは、合計がこの長さに収まるように文脈を削る
constexpr size_t kMaxSequenceChars = 200;

// 辞書の語の並びとして読めない候補は、辞書の点数がいちばんよい候補よりこれだけ低いものとして扱う
constexpr float kUnalignedDictGap = 30.0f;

// 比較用：文の区切りで切らず、文脈を上限いっぱいまで使う（jpconv_set_whole_context）
bool g_whole_context = false;

// 生成の途中で、終端の確率がこれ（対数）より高ければ、そこまでの文字列も候補にする（約3%）
constexpr float kEarlyExitLogprob = -3.5f;

// exp(-22) ≈ 2.8e-10（FP32 の精度下限未満）。log-sum-exp の枝刈りに使う
constexpr float kExpCutoff = -22.0f;

// 複数の推論コンテキスト（jpconv_model_fork）間で共有する不変データ（重み・語彙・トークン表）
struct SharedModel {
    llama_model *model = nullptr;
    const llama_vocab *vocab = nullptr;
    int n_vocab = 0;
    // zenz 用のトークナイザー上書きと終端記号を使うか（LFM3 などでは false）
    bool zenz_tokenizer = true;
    bool offload_kqv = false;
    // 候補の終わりを表すトークン（終端トークンと区切り文字）。zenz は EOS ではなく別の終端トークンを出す
    std::vector<bool> is_terminator;
    std::vector<llama_token> terminators;
    std::vector<std::string> pieces;

    SharedModel() = default;
    SharedModel(const SharedModel &) = delete;
    SharedModel &operator=(const SharedModel &) = delete;
    ~SharedModel() {
        if (model) llama_model_free(model);
    }
};

}  // namespace

struct jpconv_model {
    std::shared_ptr<SharedModel> shared;
    llama_context *ctx = nullptr;
    // 推論に渡すトークンの入れ物（n_batch 個）。呼び出しのたびに作らない。mutex を持っているときだけ使う
    llama_batch batch{};
    int n_seq_max = 0;
    int n_ctx = 0;
    int n_ubatch = 0;
    int n_outputs_max = 0;

    std::mutex mutex;
    // jpconv_cancel のたびに増える。推論中に値が変わったら打ち切る
    std::atomic<uint64_t> generation{0};

    // 系列0に計算結果が残っているプロンプト。次の呼び出しで先頭が同じなら、その部分は流し直さない。
    // 打鍵のたびに変わるのは読みの末尾だけなので、文脈と読みの先頭の分が毎回浮く
    // （azooKey の ZenzContext が直前の入力との共通部分を使い回すのと同じ考え方）
    bool reuse_prompt = true;
    std::vector<llama_token> kept_prompt;
    // LFM3 等の汎用モデル向け：系列1に KV / 再帰状態を保持している固定 system プレフィックス
    std::vector<llama_token> cached_raw_prefix;
    // 推論が途中で失敗し、残っている計算結果を信用できない（打ち切りは含めない。decode を参照）
    bool kept_dirty = false;
};

namespace {

struct AbortState {
    const jpconv_model *m;
    uint64_t started_at;
};

bool abort_cb(void *data) {
    auto *s = static_cast<AbortState *>(data);
    return s->m->generation.load(std::memory_order_relaxed) != s->started_at;
}

bool cancelled(const AbortState &s) { return abort_cb(const_cast<AbortState *>(&s)); }

std::vector<llama_token> tokenize(const jpconv_model *m, std::string_view text) {
    int n = -llama_tokenize(m->shared->vocab, text.data(), static_cast<int32_t>(text.size()), nullptr, 0, false, true);
    std::vector<llama_token> out(std::max(n, 0));
    if (n > 0) {
        llama_tokenize(m->shared->vocab, text.data(), static_cast<int32_t>(text.size()), out.data(), n, false, true);
    }
    return out;
}

float log_sum_exp_with_max(const float *logits, int n, float mx) {
    float sum = 0.0f;
    for (int i = 0; i < n; ++i) {
        const float d = logits[i] - mx;
        if (d >= kExpCutoff) sum += std::exp(d);
    }
    return mx + std::log(sum);
}

struct LogitsStats {
    llama_token argmax;
    float lse;
};

// argmax と log-sum-exp を 2 パス・float 演算・枝刈りで求める
LogitsStats analyze_logits(const float *logits, int n) {
    int best = 0;
    float mx = logits[0];
    for (int i = 1; i < n; ++i) {
        if (logits[i] > mx) {
            mx = logits[i];
            best = i;
        }
    }
    return {static_cast<llama_token>(best), log_sum_exp_with_max(logits, n, mx)};
}

// logits の大きい順に k 個の番号（同じ値なら番号の小さい順）と log-sum-exp を 2 パス・ヒープ確保ゼロで求める
float analyze_logits_topk(const float *logits, int n, int k, int *top_out, int &top_count) {
    k = std::min(k, n);
    top_count = 0;
    if (k <= 0) return -INFINITY;
    float thresh = -INFINITY;
    for (int i = 0; i < n; ++i) {
        const float v = logits[i];
        if (top_count == k && !(v > thresh)) continue;
        int pos = top_count;
        while (pos > 0 && logits[top_out[pos - 1]] < v) --pos;
        const int shift_end = top_count < k ? top_count : k - 1;
        for (int j = shift_end; j > pos; --j) top_out[j] = top_out[j - 1];
        top_out[pos] = i;
        if (top_count < k) ++top_count;
        if (top_count == k) thresh = logits[top_out[k - 1]];
    }
    return log_sum_exp_with_max(logits, n, logits[top_out[0]]);
}

// 文字数（UTF-8 のコードポイント数）
size_t count_chars(std::string_view s) {
    size_t n = 0;
    for (unsigned char c : s) if ((c & 0xC0) != 0x80) ++n;
    return n;
}

// 末尾の不完全な UTF-8 バイト列を切り落とす（max_tokens 到達時にマルチバイト文字の途中で切れないようにする）
size_t trim_incomplete_utf8(const char *s, size_t len) {
    if (len == 0) return 0;
    size_t i = len;
    while (i > 0 && (static_cast<unsigned char>(s[i - 1]) & 0xC0) == 0x80) --i;
    if (i == 0) return 0;
    const size_t lead_pos = i - 1;
    const unsigned char lead = static_cast<unsigned char>(s[lead_pos]);
    size_t expected = 0;
    if (lead < 0x80) expected = 1;
    else if ((lead & 0xE0) == 0xC0) expected = 2;
    else if ((lead & 0xF0) == 0xE0) expected = 3;
    else if ((lead & 0xF8) == 0xF0) expected = 4;
    else return lead_pos;
    if (len - lead_pos < expected) return lead_pos;
    if (len - lead_pos > expected) return lead_pos + expected;
    return len;
}

// どれかの終端トークンが出る確率（対数）
float terminator_logprob(const jpconv_model *m, const float *lg, float lse) {
    float sum = 0.0f;
    for (llama_token t : m->shared->terminators) {
        const float d = lg[t] - lse;
        if (d >= kExpCutoff) sum += std::exp(d);
    }
    return std::log(std::max(sum, 1e-30f));
}

// 文の終わり（句点・感嘆符・疑問符・改行）か
bool is_sentence_end(char32_t c) {
    return c == U'。' || c == U'！' || c == U'？' || c == U'!' || c == U'?' || c == U'\n' || c == U'\r';
}

// 左文脈のうち、いま書いている文の部分（最後の文の終わりより後ろ）だけを残す。
// 前の文や相手の発言まで渡しても変換は良くならず（対話500問で正解数が同じ）、長くなる分だけ遅くなる
std::string_view current_sentence_tail(std::string_view s) {
    size_t pos = 0, start = 0;
    char32_t cp;
    while (pos < s.size() && next_codepoint(s, pos, cp)) {
        if (is_sentence_end(cp)) start = pos;
    }
    return s.substr(start);
}

// 右文脈のうち、いま書いている文の部分（最初の文の終わりまで）だけを残す
std::string_view current_sentence_head(std::string_view s) {
    size_t pos = 0;
    char32_t cp;
    while (pos < s.size() && next_codepoint(s, pos, cp)) {
        if (is_sentence_end(cp)) return s.substr(0, pos);
    }
    return s.substr(0, pos);
}

// 文脈は、候補を出すときも採点するときも同じ長さに切る（読みと条件だけで決まる）
Conditions to_conditions(const jpconv_conditions *c, std::string_view reading) {
    Conditions out;
    if (!c) return out;
    // 条件タグは短く保つ（zenz のプロンプト全体を圧迫しないため）
    constexpr size_t kMaxTagChars = 25;
    if (c->profile) out.profile = head_chars(sanitize_field(c->profile), kMaxTagChars);
    if (c->topic) out.topic = head_chars(sanitize_field(c->topic), kMaxTagChars);
    if (c->style) out.style = head_chars(sanitize_field(c->style), kMaxTagChars);
    if (c->preference) out.preference = head_chars(sanitize_field(c->preference), kMaxTagChars);
    // 変換結果は読みと同じくらいの長さになる
    const size_t used = count_chars(reading) * 2 + count_chars(out.profile) + count_chars(out.topic) +
                        count_chars(out.style) + count_chars(out.preference);
    size_t room = used < kMaxSequenceChars ? kMaxSequenceChars - used : 0;
    if (c->left_context) {
        out.left_context = tail_chars(sanitize_field(g_whole_context ? std::string_view(c->left_context)
                                                                      : current_sentence_tail(c->left_context)),
                                      std::min(kMaxContextChars, room));
        room -= count_chars(out.left_context);
    }
    if (c->right_context) {
        out.right_context = head_chars(sanitize_field(g_whole_context ? std::string_view(c->right_context)
                                                                       : current_sentence_head(c->right_context)),
                                       std::min(kMaxContextChars, room));
    }
    return out;
}

// バッチに1トークン足す
void batch_add(llama_batch &b, llama_token t, llama_pos pos, llama_seq_id seq, bool logits) {
    const int i = b.n_tokens++;
    b.token[i] = t;
    b.pos[i] = pos;
    b.n_seq_id[i] = 1;
    b.seq_id[i][0] = seq;
    b.logits[i] = logits;
}

// 系列0をプロンプトの先頭 keep 個だけにし、ほかの系列を空にする
void trim_to_prompt(jpconv_model *m, size_t keep) {
    llama_memory_t mem = llama_get_memory(m->ctx);
    for (int s = 1; s < m->n_seq_max; ++s) llama_memory_seq_rm(mem, s, -1, -1);
    llama_memory_seq_rm(mem, 0, static_cast<llama_pos>(keep), -1);
}

void forget_prompt(jpconv_model *m) {
    llama_memory_clear(llama_get_memory(m->ctx), true);
    m->kept_prompt.clear();
    m->cached_raw_prefix.clear();
    m->kept_dirty = false;
}

// 推論の前後で、打ち切りのコールバックを付け外しし、KV キャッシュを「使い回せるプロンプトだけ」の状態に戻す。
// !zenz_tokenizer（LFM3 など）で n_seq_max >= 2 の場合は、系列1に保存した system プレフィックスを保持し系列0だけ消す
class Session {
public:
    Session(jpconv_model *m, uint64_t started_at) : m_(m), abort_{m, started_at} {
        if (m->kept_dirty || !m->reuse_prompt) {
            forget_prompt(m);
        } else if (!m->shared->zenz_tokenizer && m->n_seq_max >= 2) {
            llama_memory_seq_rm(llama_get_memory(m->ctx), 0, -1, -1);
        }
        llama_set_abort_callback(m->ctx, abort_cb, &abort_);
    }
    ~Session() {
        llama_set_abort_callback(m_->ctx, nullptr, nullptr);
        if (m_->kept_dirty || !m_->reuse_prompt) {
            forget_prompt(m_);
        } else if (!m_->shared->zenz_tokenizer) {
            if (m_->n_seq_max >= 2) {
                llama_memory_t mem = llama_get_memory(m_->ctx);
                llama_memory_seq_rm(mem, 0, -1, -1);
                for (int s = 2; s < m_->n_seq_max; ++s) llama_memory_seq_rm(mem, s, -1, -1);
            } else {
                forget_prompt(m_);
            }
        } else {
            trim_to_prompt(m_, m_->kept_prompt.size());
        }
    }
    const AbortState &abort_state() const { return abort_; }

private:
    jpconv_model *m_;
    AbortState abort_;
};

// llama_decode の戻り値のうち、打ち切りのコールバックで止まったことを表すもの
constexpr int kDecodeAborted = 2;

// バッチを流す。呼ぶ前に、kept_prompt を「このバッチが流れなかったときに系列0に残っているプロンプト」にしておくこと
// （系列0のプロンプトの位置を流し直すときは、先に kept_prompt を縮める）。
//
// 打鍵のたびに前の推論を打ち切るので、打ち切りはふつうに打っていても頻繁に起きる（確かめ直しは打鍵の少しあとに始まって
// 数十ms走るので、次の打鍵に重なりやすい）。打ち切りのたびに計算結果を全部捨てると、次の呼び出しで文脈と読みを
// 毎回流し直すことになり、使い回しがいちばん効くはずの場面で効かない。
// llama.cpp は、打ち切られたとき、流しかけたぶん（その ubatch の各系列の位置から後ろ）を自分で取り除いてから返す。
// バッチが1つの ubatch に収まっていれば、KV キャッシュは呼ぶ前の状態に戻っているので、kept_prompt はそのまま使える。
// 複数の ubatch に分かれたバッチは前半が残るので信用しない。打ち切り以外の失敗も信用しない
int decode(jpconv_model *m, llama_batch &b, const AbortState &abort) {
    const int rc = llama_decode(m->ctx, b);
    if (rc == 0) return JPCONV_OK;
    const bool rolled_back = rc == kDecodeAborted && b.n_tokens <= m->n_ubatch;
    if (!rolled_back) m->kept_dirty = true;
    return cancelled(abort) ? JPCONV_CANCELLED : JPCONV_ERR_DECODE;
}

// 系列0に残っている計算結果のうち、prompt の先頭と同じ部分を残す。戻り値は残した数（ここから先を流せばよい）。
// need_last_logits のときは、プロンプトの最後の位置の logits を取れるよう、最後の1つは必ず流し直す
size_t reuse_kept_prompt(jpconv_model *m, const std::vector<llama_token> &prompt, bool need_last_logits) {
    size_t keep = 0;
    while (keep < m->kept_prompt.size() && keep < prompt.size() && m->kept_prompt[keep] == prompt[keep]) ++keep;
    if (need_last_logits && keep == prompt.size()) --keep;
    trim_to_prompt(m, keep);
    // 流し終えるまでは、残っているのはここまで
    m->kept_prompt.resize(keep);
    return keep;
}

struct Beam {
    llama_seq_id seq;
    llama_pos pos;            // 次に置くトークンの位置
    std::string text;
    size_t chars = 0;
    float logprob = 0;
    bool done = false;
    int batch_index = -1;     // 直前のバッチで logits を取る位置
    // 終端が出ないまま打ち切ったときに使う、「ここで終わる確率が一番高かった地点」（text の先頭からのバイト長）
    size_t best_stop_bytes = 0;
    float best_stop_logprob = -INFINITY;
};

// 系列0がプロンプトだけを持っている状態から、候補をまとめて採点する。
// first は「プロンプトの直後」を予測する logits。scores[i] は終端まで含めた対数確率の和。
// 1 回の decode で logits=true にするトークン数が n_outputs_max（および KV 残り容量・系列数）を
// 超える場合は、自動的に複数バッチに分割して安全に実行する。
int score_from_prompt(jpconv_model *m, size_t n_prompt, const std::vector<float> &first,
                      const std::vector<std::vector<llama_token>> &cands,
                      llama_batch &batch, const AbortState &abort, float *scores) {
    const int n_vocab = m->shared->n_vocab;
    const float first_lse = analyze_logits(first.data(), n_vocab).lse;
    const size_t max_out = static_cast<size_t>(std::max(1, m->n_outputs_max));
    const size_t max_ctx_room = n_prompt < static_cast<size_t>(m->n_ctx) ? static_cast<size_t>(m->n_ctx) - n_prompt : 0;
    const size_t max_seqs = static_cast<size_t>(std::max(1, m->n_seq_max));
    llama_memory_t mem = llama_get_memory(m->ctx);

    std::vector<int> start;
    size_t idx = 0;
    bool first_chunk = true;
    while (idx < cands.size()) {
        if (cancelled(abort)) return JPCONV_CANCELLED;
        if (!first_chunk) trim_to_prompt(m, n_prompt);
        first_chunk = false;

        if (cands[idx].size() > max_ctx_room) return JPCONV_ERR_INVALID;

        // 単一候補だけで n_outputs_max を超える場合は、系列 0 で max_out ずつ分割して採点する
        if (cands[idx].size() > max_out) {
            const auto &c = cands[idx];
            float lp = first[c[0]] - first_lse;
            for (size_t off = 0; off < c.size(); off += max_out) {
                const size_t len = std::min(c.size() - off, max_out);
                batch.n_tokens = 0;
                for (size_t j = 0; j < len; ++j) {
                    batch_add(batch, c[off + j], static_cast<llama_pos>(n_prompt + off + j), 0, true);
                }
                if (int rc = decode(m, batch, abort); rc != JPCONV_OK) return rc;
                for (size_t j = 0; j < len; ++j) {
                    const float *lg = llama_get_logits_ith(m->ctx, static_cast<int>(j));
                    const float lse = analyze_logits(lg, n_vocab).lse;
                    if (off + j + 1 < c.size()) {
                        lp += lg[c[off + j + 1]] - lse;
                    } else {
                        lp += terminator_logprob(m, lg, lse);
                    }
                }
            }
            scores[idx] = lp;
            ++idx;
            continue;
        }

        size_t end = idx;
        size_t chunk_tokens = 0;
        while (end < cands.size() && (end - idx) < max_seqs) {
            const size_t sz = cands[end].size();
            if (sz > max_out || chunk_tokens + sz > max_out || chunk_tokens + sz > max_ctx_room) break;
            chunk_tokens += sz;
            ++end;
        }
        const size_t chunk_n = end - idx;
        for (size_t k = 1; k < chunk_n; ++k) {
            llama_memory_seq_cp(mem, 0, static_cast<llama_seq_id>(k), -1, -1);
        }
        batch.n_tokens = 0;
        start.resize(chunk_n);
        for (size_t k = 0; k < chunk_n; ++k) {
            const auto &c = cands[idx + k];
            start[k] = batch.n_tokens;
            for (size_t j = 0; j < c.size(); ++j) {
                batch_add(batch, c[j], static_cast<llama_pos>(n_prompt + j), static_cast<llama_seq_id>(k), true);
            }
        }
        if (int rc = decode(m, batch, abort); rc != JPCONV_OK) return rc;

        for (size_t k = 0; k < chunk_n; ++k) {
            const auto &c = cands[idx + k];
            float lp = first[c[0]] - first_lse;
            for (size_t j = 0; j < c.size(); ++j) {
                const float *lg = llama_get_logits_ith(m->ctx, start[k] + static_cast<int>(j));
                const float lse = analyze_logits(lg, n_vocab).lse;
                if (j + 1 < c.size()) {
                    lp += lg[c[j + 1]] - lse;
                } else {
                    lp += terminator_logprob(m, lg, lse);
                }
            }
            scores[idx + k] = lp;
        }
        idx = end;
    }
    return JPCONV_OK;
}

llama_token argmax(const float *logits, int n) {
    int best = 0;
    float mx = logits[0];
    for (int i = 1; i < n; ++i) {
        if (logits[i] > mx) {
            mx = logits[i];
            best = i;
        }
    }
    return static_cast<llama_token>(best);
}

std::string to_text(const jpconv_model *m, const std::vector<llama_token> &tokens) {
    std::string out;
    for (llama_token t : tokens) out += m->shared->pieces[t];
    return out;
}

// 系列0の上で「プロンプト＋候補の先頭」の計算結果を持ち回す。
// 前回と同じ部分は流し直さない（azooKey の ZenzContext.getLogits と同じ考え方）
class Track {
public:
    Track(jpconv_model *m, const AbortState &abort, const std::vector<llama_token> &prompt, llama_batch &batch)
        : m_(m), abort_(abort), prompt_(prompt), batch_(batch) {}

    // prompt + tokens を流し、tokens[from] 以降と「末尾の次」を予測する logits を取れるようにする
    int feed(const std::vector<llama_token> &tokens, size_t from) {
        const size_t n = prompt_.size();
        llama_memory_t mem = llama_get_memory(m_->ctx);
        batch_.n_tokens = 0;
        size_t start = 0;  // tokens のうち、ここから先を流す
        if (!prompt_fed_) {
            // 前回の呼び出しと同じ先頭部分は流し直さない
            const size_t kept = reuse_kept_prompt(m_, prompt_, from == 0);
            for (size_t i = kept; i < n; ++i) {
                batch_add(batch_, prompt_[i], static_cast<llama_pos>(i), 0, from == 0 && i + 1 == n);
            }
            base_ = static_cast<int>(n - kept + from) - 1;
        } else if (from == 0) {
            // プロンプトの最後の1つを流し直して、その位置の logits を取る。
            // 流し終えるまでは、残っているプロンプトは最後の1つの手前まで（打ち切られたらそこまでしか残らない）
            if (m_->kept_prompt.size() > n - 1) m_->kept_prompt.resize(n - 1);
            llama_memory_seq_rm(mem, 0, static_cast<llama_pos>(n - 1), -1);
            batch_add(batch_, prompt_[n - 1], static_cast<llama_pos>(n - 1), 0, true);
            base_ = 0;
        } else {
            size_t keep = 0;
            while (keep < fed_.size() && keep < tokens.size() && fed_[keep] == tokens[keep]) ++keep;
            start = std::min(keep, from - 1);
            llama_memory_seq_rm(mem, 0, static_cast<llama_pos>(n + start), -1);
            base_ = static_cast<int>(from - 1 - start);
        }
        for (size_t i = start; i < tokens.size(); ++i) {
            batch_add(batch_, tokens[i], static_cast<llama_pos>(n + i), 0, i + 1 >= from);
        }
        from_ = from;
        fed_.clear();
        prompt_fed_ = false;
        if (int rc = decode(m_, batch_, abort_); rc != JPCONV_OK) return rc;
        fed_ = tokens;
        prompt_fed_ = true;
        m_->kept_prompt = prompt_;
        return JPCONV_OK;
    }

    // feed のあとで使う。tokens[i]（i が末尾なら「末尾の次」）を予測する logits
    const float *logits_for(size_t i) const {
        return llama_get_logits_ith(m_->ctx, base_ + static_cast<int>(i - from_));
    }

    // tokens の後ろを、終端が出るか上限に届くまで1文字ずつ書き足す。
    // pick_step(logits) は各位置で選んだトークンを返す（同時に別候補記録・対数確率集計を行える）
    template <class F>
    int extend(std::vector<llama_token> &tokens, size_t max_tokens, size_t max_chars, bool &ended, F pick_step) {
        ended = false;
        if (int rc = feed(tokens, tokens.size()); rc != JPCONV_OK) return rc;
        size_t chars = count_chars(to_text(m_, tokens));
        const float *lg = logits_for(tokens.size());
        while (true) {
            const llama_token t = pick_step(lg);
            if (m_->shared->is_terminator[t]) {
                ended = true;
                break;
            }
            tokens.push_back(t);
            chars += count_chars(m_->shared->pieces[t]);
            if (tokens.size() >= max_tokens || chars > max_chars) break;
            batch_.n_tokens = 0;
            batch_add(batch_, t, static_cast<llama_pos>(prompt_.size() + tokens.size() - 1), 0, true);
            if (int rc = decode(m_, batch_, abort_); rc != JPCONV_OK) return rc;
            fed_.push_back(t);
            lg = llama_get_logits_ith(m_->ctx, 0);
        }
        return JPCONV_OK;
    }

    // 系列0をプロンプトだけにし、ほかの系列を空にする。
    // 呼び出し元（score_from_prompt / complete_alternatives）はこの直後の logits を使わないため、
    // プロンプトがすでに KV キャッシュに載っていれば llama_decode を呼ばずに巻き戻すだけでよい
    int rewind_to_prompt() {
        llama_memory_t mem = llama_get_memory(m_->ctx);
        for (int s = 1; s < m_->n_seq_max; ++s) llama_memory_seq_rm(mem, s, -1, -1);
        const size_t n = prompt_.size();
        if (prompt_fed_) {
            llama_memory_seq_rm(mem, 0, static_cast<llama_pos>(n), -1);
            fed_.clear();
            return JPCONV_OK;
        }
        const size_t kept = reuse_kept_prompt(m_, prompt_, false);
        if (kept < n) {
            batch_.n_tokens = 0;
            for (size_t i = kept; i < n; ++i) {
                batch_add(batch_, prompt_[i], static_cast<llama_pos>(i), 0, false);
            }
            if (int rc = decode(m_, batch_, abort_); rc != JPCONV_OK) return rc;
        }
        fed_.clear();
        prompt_fed_ = true;
        m_->kept_prompt = prompt_;
        return JPCONV_OK;
    }

    jpconv_model *model() const { return m_; }
    llama_batch &batch() { return batch_; }
    const AbortState &abort_state() const { return abort_; }

private:
    jpconv_model *m_;
    const AbortState &abort_;
    const std::vector<llama_token> &prompt_;
    llama_batch &batch_;
    std::vector<llama_token> fed_;  // プロンプトの後ろに流してあるトークン
    bool prompt_fed_ = false;
    int base_ = 0;
    size_t from_ = 0;
};

// 検証役が迷った位置から作る別候補
struct Alternative {
    std::vector<llama_token> tokens;
    float logprob;   // ここまでの対数確率（complete == true なら終端込みの完全対数確率）
    bool complete;   // これで終わり（続きを書かなくてよい）
};

// 途中まで決まっている候補の続きを、複数の系列で同時に書く（jpconv_generate と同じ進め方）
int complete_alternatives(Track &writer, size_t n_prompt, std::vector<Alternative> &alts,
                          size_t max_tokens, size_t max_chars) {
    jpconv_model *m = writer.model();
    llama_batch &batch = writer.batch();
    if (int rc = writer.rewind_to_prompt(); rc != JPCONV_OK) return rc;

    struct Seq { Alternative *alt; llama_seq_id seq; int row; size_t chars; };
    std::vector<Seq> live;
    batch.n_tokens = 0;
    for (Alternative &a : alts) {
        if (a.complete) continue;
        const auto seq = static_cast<llama_seq_id>(live.size() + 1);
        llama_memory_seq_cp(llama_get_memory(m->ctx), 0, seq, -1, -1);
        for (size_t j = 0; j < a.tokens.size(); ++j) {
            batch_add(batch, a.tokens[j], static_cast<llama_pos>(n_prompt + j), seq, j + 1 == a.tokens.size());
        }
        live.push_back({&a, seq, batch.n_tokens - 1, count_chars(to_text(m, a.tokens))});
    }
    while (!live.empty()) {
        if (int rc = decode(m, batch, writer.abort_state()); rc != JPCONV_OK) return rc;
        batch.n_tokens = 0;
        std::vector<Seq> next;
        for (Seq &s : live) {
            const llama_token t = argmax(llama_get_logits_ith(m->ctx, s.row), m->shared->n_vocab);
            if (m->shared->is_terminator[t]) continue;
            s.alt->tokens.push_back(t);
            s.chars += count_chars(m->shared->pieces[t]);
            if (s.alt->tokens.size() >= max_tokens || s.chars > max_chars) continue;
            s.row = batch.n_tokens;
            batch_add(batch, t, static_cast<llama_pos>(n_prompt + s.alt->tokens.size() - 1), s.seq, true);
            next.push_back(s);
        }
        live.swap(next);
    }
    return JPCONV_OK;
}

// ChatML のシステムブロック終端（`<|im_end|>\n` の終わり、または `<|im_start|>user\n` の直前）を検出する
size_t find_raw_prefix_end(std::string_view prompt) {
    constexpr std::string_view kImEndNl = "<|im_end|>\n";
    const size_t pos = prompt.find(kImEndNl);
    if (pos != std::string_view::npos) {
        const size_t end = pos + kImEndNl.size();
        if (end < prompt.size()) return end;
    }
    constexpr std::string_view kUserStart = "<|im_start|>user\n";
    const size_t upos = prompt.find(kUserStart);
    if (upos != std::string_view::npos && upos > 0) return upos;
    return 0;
}

}  // namespace

namespace {

jpconv_model *create_context_for_shared(std::shared_ptr<SharedModel> shared, const jpconv_model_params *params) {
    const int n_threads = params && params->n_threads > 0 ? params->n_threads : 4;
    const int n_seq_max = params && params->n_seq_max > 0 ? params->n_seq_max : 16;
    const int n_ctx = params && params->n_ctx > 0 ? params->n_ctx : 1024;
    const int n_ubatch = std::min(n_ctx, 512);
    int n_outputs_max = params && params->n_outputs_max > 0
                            ? params->n_outputs_max
                            : (!shared->zenz_tokenizer ? 1 : std::min(n_ctx, 512));
    // llama_context::output_reserve は n_outputs_max >= n_seq_max を要求するため下限をそろえる
    n_outputs_max = std::min(n_outputs_max, n_ctx);
    n_outputs_max = std::max(n_outputs_max, std::min(n_seq_max, n_ctx));

    llama_context_params cp = llama_context_default_params();
    cp.n_ctx = n_ctx;
    cp.n_batch = n_ctx;
    cp.n_ubatch = n_ubatch;
    cp.n_seq_max = n_seq_max;
    cp.n_outputs_max = static_cast<uint32_t>(n_outputs_max);
    // 推論のスレッドは llama.cpp に任せる（推論のたびに作って捨てる）。作ったものを使い回す形（ggml_threadpool）も試したが、
    // Galaxy S25 Edge では速くならず、ばらつきが大きくなった（候補出しと確かめ直しの合計の中央値 72〜78ms → 65〜122ms）
    cp.n_threads = n_threads;
    cp.n_threads_batch = n_threads;
    // 系列どうしでプロンプトを共有するので、KV キャッシュは1つにまとめる
    cp.kv_unified = true;
    cp.no_perf = true;
    if (!shared->offload_kqv) cp.offload_kqv = false;

    llama_context *ctx = nullptr;
    if (params && params->kv_q8 != 0) {
        llama_context_params cp_q8 = cp;
        cp_q8.type_k = GGML_TYPE_Q8_0;
        cp_q8.type_v = GGML_TYPE_Q8_0;
        ctx = llama_init_from_model(shared->model, cp_q8);
    }
    if (!ctx) {
        ctx = llama_init_from_model(shared->model, cp);
    }
    if (!ctx) return nullptr;

    auto *m = new jpconv_model();
    m->shared = std::move(shared);
    m->ctx = ctx;
    m->batch = llama_batch_init(n_ctx, 0, 1);
    m->n_seq_max = n_seq_max;
    m->n_ctx = n_ctx;
    m->n_ubatch = static_cast<int>(llama_n_ubatch(ctx));
    m->n_outputs_max = n_outputs_max;
    return m;
}

// gguf_path のモデルを読む。file を渡したら、そのファイルのいまの位置から始まるモデルを読む（gguf_path は使わない）
jpconv_model *load_model(const char *gguf_path, FILE *file, const jpconv_model_params *params) {
    static std::once_flag backend_once;
    std::call_once(backend_once, [] { llama_backend_init(); });

    const bool zenz_tokenizer = !params || params->disable_zenz_tokenizer == 0;
    // zenz の GGUF は前処理の種類を "gpt2-small-japanese-char" と名乗るが、本家 llama.cpp はこの名前を知らない。
    // 中身は GPT-2 と同じ（azooKey 版 llama.cpp も GPT-2 と同じ扱いにしている）なので、読み込み時に名前だけ差し替える
    llama_model_kv_override overrides[2] = {};
    if (zenz_tokenizer) {
        std::strncpy(overrides[0].key, "tokenizer.ggml.pre", sizeof(overrides[0].key) - 1);
        overrides[0].tag = LLAMA_KV_OVERRIDE_TYPE_STR;
        std::strncpy(overrides[0].val_str, "gpt-2", sizeof(overrides[0].val_str) - 1);
        // overrides[1] は key が空の終端
    }

    llama_model_params mp = llama_model_default_params();
    mp.n_gpu_layers = params && params->n_gpu_layers > 0 ? params->n_gpu_layers : 0;
    mp.kv_overrides = zenz_tokenizer ? overrides : nullptr;
    // 重みはファイルを写像せずに読み込む。CPU では llama.cpp が重みを速く計算できる形に並べ替えて別に持つ（CPU_REPACK）ので、
    // 写像したファイルは読み込み後に使われないまま常駐し続ける（zenz の2つで約75MB、LFM3 で約1GB）。結果は変わらない
    mp.load_mode = LLAMA_LOAD_MODE_NONE;
    // CPU だけで動かすときは GPU を一切使わせない（層を載せなくても、既定では GPU の初期化が走る）
    ggml_backend_dev_t no_devices[1] = {nullptr};
    if (mp.n_gpu_layers == 0) mp.devices = no_devices;
    llama_model *model = file ? llama_model_load_from_file_ptr(file, mp) : llama_model_load_from_file(gguf_path, mp);
    if (!model) return nullptr;

    auto shared = std::make_shared<SharedModel>();
    shared->model = model;
    shared->vocab = llama_model_get_vocab(model);
    shared->n_vocab = llama_vocab_n_tokens(shared->vocab);
    shared->zenz_tokenizer = zenz_tokenizer;
    shared->offload_kqv = mp.n_gpu_layers > 0;
    shared->is_terminator.resize(shared->n_vocab);
    shared->pieces.resize(shared->n_vocab);
    char buf[64];
    std::vector<char> large_buf;
    for (int t = 0; t < shared->n_vocab; ++t) {
        int n = llama_token_to_piece(shared->vocab, t, buf, sizeof(buf), 0, false);
        if (n > 0) {
            shared->pieces[t].assign(buf, static_cast<size_t>(n));
        } else if (n < 0) {
            const int need = -n;
            if (static_cast<int>(large_buf.size()) < need) large_buf.resize(static_cast<size_t>(need));
            n = llama_token_to_piece(shared->vocab, t, large_buf.data(), need, 0, false);
            if (n > 0) shared->pieces[t].assign(large_buf.data(), static_cast<size_t>(n));
        }
        if (llama_vocab_is_eog(shared->vocab, t) || (zenz_tokenizer && contains_tag(shared->pieces[t]))) {
            shared->is_terminator[t] = true;
            shared->terminators.push_back(t);
        }
    }
    return create_context_for_shared(std::move(shared), params);
}

}  // namespace

extern "C" {

jpconv_model *jpconv_model_load(const char *gguf_path, const jpconv_model_params *params) {
    return gguf_path ? load_model(gguf_path, nullptr, params) : nullptr;
}

jpconv_model *jpconv_model_load_fd(int fd, int64_t offset, const jpconv_model_params *params) {
#ifdef _WIN32
    (void)fd; (void)offset; (void)params;
    return nullptr;
#else
    if (fd < 0 || offset < 0) return nullptr;
    // 読む位置を動かすので、呼び出し側の fd とは別に開き直す（dup は位置を共有するので使わない）
    char link[64];
    std::snprintf(link, sizeof(link), "/proc/self/fd/%d", fd);
    FILE *file = std::fopen(link, "rb");
    if (!file) {
        // /proc がない環境（macOS など）では複製を使う。呼び出し側の読む位置も動くことになる
        const int copy = dup(fd);
        if (copy < 0) return nullptr;
        file = fdopen(copy, "rb");
        if (!file) {
            close(copy);
            return nullptr;
        }
    }
    jpconv_model *m = nullptr;
    if (fseeko(file, static_cast<off_t>(offset), SEEK_SET) == 0) m = load_model(nullptr, file, params);
    // 重みはメモリに読み込んである（写像しない読み込み方）ので、ファイルは閉じてよい
    std::fclose(file);
    return m;
#endif
}

jpconv_model *jpconv_model_fork(jpconv_model *src, const jpconv_model_params *params) {
    if (!src || !src->shared) return nullptr;
    return create_context_for_shared(src->shared, params);
}

void jpconv_model_free(jpconv_model *m) {
    if (!m) return;
    jpconv_cancel(m);
    {
        std::lock_guard<std::mutex> lock(m->mutex);
        llama_batch_free(m->batch);
        llama_free(m->ctx);
        m->ctx = nullptr;
        m->shared.reset();
    }
    delete m;
}

void jpconv_set_whole_context(int enabled) { g_whole_context = enabled != 0; }

void jpconv_model_set_reuse(jpconv_model *m, int enabled) {
    if (!m) return;
    std::lock_guard<std::mutex> lock(m->mutex);
    m->reuse_prompt = enabled != 0;
}

void jpconv_cancel(jpconv_model *m) {
    if (m) m->generation.fetch_add(1, std::memory_order_relaxed);
}

int jpconv_generate(jpconv_model *m,
                    const jpconv_conditions *cond_in,
                    const char *reading,
                    const jpconv_generate_params *params,
                    char *out, int out_size,
                    float *scores, int max_candidates) {
    if (!m || !reading || !params || !out || out_size <= 0 || max_candidates <= 0) return JPCONV_ERR_INVALID;
    const uint64_t started_at = m->generation.load();
    std::lock_guard<std::mutex> lock(m->mutex);
    Session session(m, started_at);
    const AbortState &abort = session.abort_state();
    if (cancelled(abort)) return JPCONV_CANCELLED;

    const Conditions cond = to_conditions(cond_in, reading);
    const bool has_context = !cond.left_context.empty();
    const bool with_no_context = has_context && params->include_no_context;
    int n_branches = std::max(1, std::min(params->n_branches, m->n_seq_max - (with_no_context ? 1 : 0)));
    const int max_tokens = std::max(1, params->max_tokens);

    // 系列0：文脈あり（文脈がなければ単に入力全体）。系列1：文脈なし
    std::vector<std::vector<llama_token>> prompts;
    prompts.push_back(tokenize(m, build_prompt(cond, reading)));
    if (with_no_context) {
        Conditions bare;
        bare.profile = cond.profile;
        bare.topic = cond.topic;
        bare.style = cond.style;
        bare.preference = cond.preference;
        prompts.push_back(tokenize(m, build_prompt(bare, reading)));
    }
    size_t prompt_total = 0;
    for (auto &p : prompts) {
        if (p.empty()) return JPCONV_ERR_INVALID;
        prompt_total += p.size();
    }
    // 枝分かれが多すぎて文脈長に収まらないときは、収まる数まで減らす
    if (prompt_total >= static_cast<size_t>(m->n_ctx)) return JPCONV_ERR_INVALID;
    const int fits = static_cast<int>((m->n_ctx - prompt_total) / max_tokens) - static_cast<int>(prompts.size()) + 1;
    n_branches = std::min(n_branches, fits);
    if (n_branches < 1) return JPCONV_ERR_INVALID;

    llama_batch &batch = m->batch;
    const int n_vocab = m->shared->n_vocab;

    // プロンプトを流す（各系列の最後の位置だけ logits を取る）。系列0は、前回と同じ先頭部分を流し直さない
    std::vector<int> last_index(prompts.size());
    batch.n_tokens = 0;
    const size_t kept = reuse_kept_prompt(m, prompts[0], true);
    for (size_t s = 0; s < prompts.size(); ++s) {
        for (size_t i = s == 0 ? kept : 0; i < prompts[s].size(); ++i) {
            const bool last = i + 1 == prompts[s].size();
            if (last) last_index[s] = batch.n_tokens;
            batch_add(batch, prompts[s][i], static_cast<llama_pos>(i), static_cast<llama_seq_id>(s), last);
        }
    }
    if (int rc = decode(m, batch, abort); rc != JPCONV_OK) return rc;
    m->kept_prompt = prompts[0];

    // 最初の1文字で枝分かれさせる。系列0は1位、追加の系列は2位以下を選ぶ
    std::vector<Beam> beams;
    {
        const float *lg = llama_get_logits_ith(m->ctx, last_index[0]);
        int top_stack[64];
        std::vector<int> top_heap;
        int *top_ptr = top_stack;
        if (n_branches > 64) {
            top_heap.resize(static_cast<size_t>(n_branches));
            top_ptr = top_heap.data();
        }
        int top_count = 0;
        const float lse = analyze_logits_topk(lg, n_vocab, n_branches, top_ptr, top_count);
        llama_seq_id next_seq = static_cast<llama_seq_id>(prompts.size());
        for (int r = 0; r < top_count; ++r) {
            Beam b;
            b.seq = r == 0 ? 0 : next_seq++;
            b.pos = static_cast<llama_pos>(prompts[0].size());
            if (r > 0) llama_memory_seq_cp(llama_get_memory(m->ctx), 0, b.seq, -1, -1);
            b.text.clear();
            b.logprob = lg[top_ptr[r]] - lse;
            b.batch_index = top_ptr[r];  // ここでは「選んだトークン」を一時的に入れておく
            beams.push_back(std::move(b));
        }
        if (with_no_context) {
            const float *lg1 = llama_get_logits_ith(m->ctx, last_index[1]);
            const LogitsStats st1 = analyze_logits(lg1, n_vocab);
            Beam b;
            b.seq = 1;
            b.pos = static_cast<llama_pos>(prompts[1].size());
            b.logprob = lg1[st1.argmax] - st1.lse;
            b.batch_index = st1.argmax;
            beams.insert(beams.begin() + 1, std::move(b));
        }
    }

    // 選んだトークンを足して、各系列を貪欲に伸ばす。全系列を1つのバッチで同時に進める。
    //
    // xsmall は正しい変換（「自動」）を出したあとも終端を出さずに続けてしまう（「自動制御キット…」）ことがある。
    // そこで、途中で終端の確率が十分高くなった地点の文字列も候補として拾う。
    // また、読みに対して明らかに長すぎる系列はそこで打ち切る。
    struct Finished {
        std::string text;
        float logprob;
        bool main;  // 系列0（文脈ありで入力全体を変換した系列）から出たもの
    };
    std::vector<Finished> finished;
    const size_t reading_chars = count_chars(sanitize_field(reading));
    // かな漢字変換の結果はふつう読みより短い（カタカナで同じ、英語で少し長い）ので、少しの余裕だけ持たせる
    const size_t max_chars = reading_chars + 3;

    std::vector<llama_token> chosen(beams.size());
    for (size_t i = 0; i < beams.size(); ++i) chosen[i] = beams[i].batch_index;
    for (int step = 0; step < max_tokens; ++step) {
        batch.n_tokens = 0;
        for (size_t i = 0; i < beams.size(); ++i) {
            Beam &b = beams[i];
            if (b.done) continue;
            const llama_token t = chosen[i];
            if (m->shared->is_terminator[t]) {
                b.done = true;
                if (!b.text.empty()) finished.push_back({b.text, b.logprob, b.seq == 0});
                continue;
            }
            const std::string &piece = m->shared->pieces[t];
            b.text += piece;
            b.chars += count_chars(piece);
            if (step + 1 == max_tokens || b.chars > max_chars) {
                // 終端が出ないまま長くなりすぎた。捨てずに、終わる確率が一番高かった地点までを候補にする
                b.done = true;
                if (b.best_stop_bytes > 0) {
                    finished.push_back({b.text.substr(0, b.best_stop_bytes), b.best_stop_logprob, b.seq == 0});
                }
                continue;
            }
            b.batch_index = batch.n_tokens;
            batch_add(batch, t, b.pos++, b.seq, true);
        }
        if (batch.n_tokens == 0) break;
        if (int rc = decode(m, batch, abort); rc != JPCONV_OK) return rc;
        for (size_t i = 0; i < beams.size(); ++i) {
            Beam &b = beams[i];
            if (b.done) continue;
            const float *lg = llama_get_logits_ith(m->ctx, b.batch_index);
            const LogitsStats st = analyze_logits(lg, n_vocab);
            const float lse = st.lse;
            const float term_lp = terminator_logprob(m, lg, lse);
            const llama_token t = st.argmax;
            if (b.logprob + term_lp > b.best_stop_logprob) {
                b.best_stop_logprob = b.logprob + term_lp;
                b.best_stop_bytes = b.text.size();
            }
            if (m->shared->is_terminator[t]) {
                // ここで終わるのが一番ありそう。終端はどれか1つが出ればよいので、終端全体の確率で数える
                b.logprob += term_lp;
            } else {
                // 続けるほうがありそうでも、ここで終わる見込みが十分あれば、ここまでも候補にする
                if (term_lp > kEarlyExitLogprob) finished.push_back({b.text, b.logprob + term_lp, b.seq == 0});
                b.logprob += lg[t] - lse;
            }
            chosen[i] = t;
        }
    }

    // 先頭は系列0から出た中で一番確率の高いもの、残りは確率順。空・不正・重複は落とす
    std::vector<const Finished *> order;
    for (const Finished &f : finished) {
        if (!f.text.empty() && is_valid_utf8(f.text)) order.push_back(&f);
    }
    std::stable_sort(order.begin(), order.end(),
                     [](const Finished *a, const Finished *b) { return a->logprob > b->logprob; });
    auto main_it = std::find_if(order.begin(), order.end(), [](const Finished *f) { return f->main; });
    if (main_it != order.end()) std::rotate(order.begin(), main_it, main_it + 1);

    std::unordered_set<std::string> seen;
    int count = 0;
    int written = 0;
    for (const Finished *f : order) {
        if (count >= max_candidates) break;
        if (!seen.insert(f->text).second) continue;
        const int need = static_cast<int>(f->text.size()) + 1;
        if (written + need > out_size) return JPCONV_ERR_BUFFER;
        std::memcpy(out + written, f->text.c_str(), need);
        written += need;
        if (scores) scores[count] = f->logprob;
        ++count;
    }
    return count;
}

int jpconv_generate_raw(jpconv_model *m, const char *prompt, int max_tokens, char *out, int out_size) {
    if (!m || !prompt || !out || out_size <= 0 || max_tokens <= 0) return JPCONV_ERR_INVALID;
    const uint64_t started_at = m->generation.load();
    std::lock_guard<std::mutex> lock(m->mutex);
    Session session(m, started_at);
    const AbortState &abort = session.abort_state();
    if (cancelled(abort)) return JPCONV_CANCELLED;

    const std::string_view prompt_sv(prompt);
    const std::vector<llama_token> prompt_tokens = tokenize(m, prompt_sv);
    if (prompt_tokens.empty() || prompt_tokens.size() >= static_cast<size_t>(m->n_ctx)) return JPCONV_ERR_INVALID;
    // 文脈長に収まる範囲で生成する
    const int room = m->n_ctx - static_cast<int>(prompt_tokens.size());
    max_tokens = std::min(max_tokens, room);
    if (max_tokens <= 0) return JPCONV_ERR_INVALID;

    llama_batch &batch = m->batch;
    llama_memory_t mem = llama_get_memory(m->ctx);
    int rc = JPCONV_OK;

    // LFM3 のようなハイブリッド再帰モデルでは系列0の部分ロールバック（seq_rm(0, keep, -1)）が効かない。
    // 代わりに n_seq_max >= 2 のとき、固定 system プレフィックスを系列1へキャッシュし、
    // 毎回の呼び出しでは seq_rm(0, -1, -1) → seq_cp(1, 0, -1, -1) で Attention KV と再帰状態の両方を複製して
    // ユーザー部以降だけを流す。
    size_t prefix_len = 0;
    if (m->reuse_prompt && m->n_seq_max >= 2) {
        const size_t prefix_bytes = find_raw_prefix_end(prompt_sv);
        if (prefix_bytes > 0) {
            const std::vector<llama_token> prefix_tokens = tokenize(m, prompt_sv.substr(0, prefix_bytes));
            if (!prefix_tokens.empty() && prefix_tokens.size() < prompt_tokens.size() &&
                std::equal(prefix_tokens.begin(), prefix_tokens.end(), prompt_tokens.begin())) {
                prefix_len = prefix_tokens.size();
            }
        }
    }

    if (prefix_len > 0) {
        const bool prefix_hit = m->cached_raw_prefix.size() == prefix_len &&
                                std::equal(m->cached_raw_prefix.begin(), m->cached_raw_prefix.end(), prompt_tokens.begin());
        if (!prefix_hit) {
            llama_memory_seq_rm(mem, 1, -1, -1);
            m->cached_raw_prefix.clear();
            batch.n_tokens = 0;
            for (size_t i = 0; i < prefix_len; ++i) {
                batch_add(batch, prompt_tokens[i], static_cast<llama_pos>(i), 1, false);
            }
            rc = decode(m, batch, abort);
            if (rc != JPCONV_OK) {
                llama_memory_seq_rm(mem, 1, -1, -1);
                return rc;
            }
            m->cached_raw_prefix.assign(prompt_tokens.begin(), prompt_tokens.begin() + static_cast<ptrdiff_t>(prefix_len));
        }
        llama_memory_seq_rm(mem, 0, -1, -1);
        llama_memory_seq_cp(mem, 1, 0, -1, -1);
        batch.n_tokens = 0;
        for (size_t i = prefix_len; i < prompt_tokens.size(); ++i) {
            batch_add(batch, prompt_tokens[i], static_cast<llama_pos>(i), 0, i + 1 == prompt_tokens.size());
        }
        rc = decode(m, batch, abort);
        if (rc != JPCONV_OK) return rc;
    } else if (m->shared->zenz_tokenizer && m->reuse_prompt) {
        batch.n_tokens = 0;
        const size_t kept = reuse_kept_prompt(m, prompt_tokens, true);
        for (size_t i = kept; i < prompt_tokens.size(); ++i) {
            batch_add(batch, prompt_tokens[i], static_cast<llama_pos>(i), 0, i + 1 == prompt_tokens.size());
        }
        rc = decode(m, batch, abort);
        if (rc != JPCONV_OK) return rc;
        m->kept_prompt = prompt_tokens;
    } else {
        llama_memory_seq_rm(mem, 0, -1, -1);
        batch.n_tokens = 0;
        for (size_t i = 0; i < prompt_tokens.size(); ++i) {
            batch_add(batch, prompt_tokens[i], static_cast<llama_pos>(i), 0, i + 1 == prompt_tokens.size());
        }
        rc = decode(m, batch, abort);
        if (rc != JPCONV_OK) return rc;
    }

    size_t written = 0;
    const int n_vocab = m->shared->n_vocab;
    for (int i = 0; i < max_tokens; ++i) {
        const llama_token t = argmax(llama_get_logits_ith(m->ctx, batch.n_tokens - 1), n_vocab);
        if (m->shared->is_terminator[t]) break;
        const std::string &piece = m->shared->pieces[t];
        if (written + piece.size() + 1 > static_cast<size_t>(out_size)) return JPCONV_ERR_BUFFER;
        std::memcpy(out + written, piece.data(), piece.size());
        written += piece.size();
        batch.n_tokens = 0;
        batch_add(batch, t, static_cast<llama_pos>(prompt_tokens.size() + i), 0, true);
        if (i + 1 < max_tokens) {
            rc = decode(m, batch, abort);
            if (rc != JPCONV_OK) return rc;
        }
    }
    // max_tokens 到達等でマルチバイト UTF-8 文字の途中で切れた場合、末尾の不完全バイト列を落とす
    written = trim_incomplete_utf8(out, written);
    out[written] = '\0';
    return static_cast<int>(written);
}

int jpconv_score(jpconv_model *m,
                 const jpconv_conditions *cond_in,
                 const char *reading,
                 const char *const *candidates, int n_candidates,
                 float *scores) {
    if (!m || !reading || !candidates || !scores || n_candidates <= 0) return JPCONV_ERR_INVALID;
    const uint64_t started_at = m->generation.load();
    std::lock_guard<std::mutex> lock(m->mutex);
    Session session(m, started_at);
    const AbortState &abort = session.abort_state();
    if (cancelled(abort)) return JPCONV_CANCELLED;

    const auto prompt = tokenize(m, build_prompt(to_conditions(cond_in, reading), reading));
    if (prompt.empty() || prompt.size() >= static_cast<size_t>(m->n_ctx)) return JPCONV_ERR_INVALID;
    std::vector<std::vector<llama_token>> cands(n_candidates);
    for (int i = 0; i < n_candidates; ++i) {
        if (cancelled(abort)) return JPCONV_CANCELLED;
        if (!candidates[i] || !*candidates[i]) return JPCONV_ERR_INVALID;
        cands[i] = tokenize(m, candidates[i]);
        if (cands[i].empty()) return JPCONV_ERR_INVALID;
        if (prompt.size() + cands[i].size() > static_cast<size_t>(m->n_ctx)) return JPCONV_ERR_INVALID;
    }

    llama_batch &batch = m->batch;

    // プロンプトを1回だけ流し、候補群は n_outputs_max・n_ctx・n_seq_max に収まる範囲でバッチ分割して採点する
    batch.n_tokens = 0;
    for (size_t i = reuse_kept_prompt(m, prompt, true); i < prompt.size(); ++i) {
        batch_add(batch, prompt[i], static_cast<llama_pos>(i), 0, i + 1 == prompt.size());
    }
    if (int rc = decode(m, batch, abort); rc != JPCONV_OK) return rc;
    m->kept_prompt = prompt;
    std::vector<float> first(m->shared->n_vocab);
    std::memcpy(first.data(), llama_get_logits_ith(m->ctx, batch.n_tokens - 1), sizeof(float) * m->shared->n_vocab);
    if (int rc = score_from_prompt(m, prompt.size(), first, cands, batch, abort, scores); rc != JPCONV_OK) return rc;
    return JPCONV_OK;
}

// 下書きを検証役でまとめて確かめ、最初に食い違った位置で検証役の文字に置き換えて、続きを書き直す。
// 流れは azooKey の Zenzai（AzooKeyKanaKanjiConverter、MIT。zenzai.swift と ZenzCandidateEvaluator.swift）を参考にした。
// コードは取り込んでいない。Zenzai は辞書の変換結果を下書きにするが、ここでは小さいモデルが下書きを書く。
// 迷った位置から別候補を作るところは、Zenzai の requestRichCandidates（1位との確率比 0.25 以上）にならった
int jpconv_refine(jpconv_model *drafter, jpconv_model *v,
                  const jpconv_conditions *cond_in,
                  const char *reading,
                  const char *const *drafts, int n_drafts,
                  const jpconv_refine_params *params,
                  char *out, int out_size,
                  float *scores, int max_candidates) {
    if (!v || !reading || !params || !out || out_size <= 0 || max_candidates <= 0) return JPCONV_ERR_INVALID;
    if (n_drafts < 0 || (n_drafts > 0 && !drafts)) return JPCONV_ERR_INVALID;
    if (drafter == v) drafter = nullptr;
    // 下書き役と検証役は同じ語彙でなければならない（zenz の xsmall と small は同じ）
    if (drafter && drafter->shared->n_vocab != v->shared->n_vocab) return JPCONV_ERR_INVALID;

    const uint64_t v_started = v->generation.load();
    const uint64_t d_started = drafter ? drafter->generation.load() : 0;
    std::unique_lock<std::mutex> v_lock(v->mutex, std::defer_lock);
    std::unique_lock<std::mutex> d_lock;
    if (drafter) {
        d_lock = std::unique_lock<std::mutex>(drafter->mutex, std::defer_lock);
        std::lock(v_lock, d_lock);
    } else {
        v_lock.lock();
    }
    Session v_session(v, v_started);
    std::optional<Session> d_session;
    if (drafter) d_session.emplace(drafter, d_started);
    const AbortState &v_abort = v_session.abort_state();
    auto is_cancelled = [&] { return cancelled(v_abort) || (drafter && cancelled(d_session->abort_state())); };
    if (is_cancelled()) return JPCONV_CANCELLED;

    const int n_vocab = v->shared->n_vocab;
    const auto prompt = tokenize(v, build_prompt(to_conditions(cond_in, reading), reading));
    const size_t n = prompt.size();
    const size_t n_ctx = static_cast<size_t>(drafter ? std::min(v->n_ctx, drafter->n_ctx) : v->n_ctx);
    if (n == 0 || n + 1 >= n_ctx) return JPCONV_ERR_INVALID;
    const size_t max_tokens = std::min<size_t>(std::max(1, params->max_tokens), n_ctx - n);
    const int max_rounds = params->max_rounds > 0 ? params->max_rounds : 8;
    const float alt_min_logratio = std::log(params->alt_min_ratio > 0 ? params->alt_min_ratio : 0.25f);
    // かな漢字変換の結果はふつう読みより短いので、少しの余裕だけ持たせる（jpconv_generate と同じ）
    const size_t max_chars = count_chars(sanitize_field(reading)) + 3;

    llama_batch &v_batch = v->batch;
    Track v_track(v, v_abort, prompt, v_batch);
    std::optional<Track> d_track;
    if (drafter) d_track.emplace(drafter, d_session->abort_state(), prompt, drafter->batch);

    // 検証役が1文字ずつ選んだ結果。下書きと合っている間は、まとめて確かめるだけで伸びる
    std::vector<llama_token> accepted;
    size_t accepted_chars = 0;
    float logprob = 0;
    bool finished = false;
    std::vector<float> first;  // プロンプトの直後を予測する logits（あとの採点で使う）
    std::vector<Alternative> alts;
    // 終端が出ないまま上限に届いたときに使う、「ここで終わる確率が一番高かった地点」（jpconv_generate と同じ）
    size_t best_stop_len = 0;
    float best_stop_logprob = -INFINITY;

    // 検証役の logits から argmax・log-sum-exp・上位4候補を 2 パス（ヒープ確保ゼロ）で求め、
    // 迷った文字を別候補として覚え、対数確率を足して選んだトークンを返す
    auto observe = [&](const float *lg) -> llama_token {
        if (accepted.empty() && first.empty()) first.assign(lg, lg + n_vocab);
        llama_token g;
        float lse;
        int top4[4];
        int top_count = 0;
        if (params->n_alternatives > 0) {
            lse = analyze_logits_topk(lg, n_vocab, 4, top4, top_count);
            g = static_cast<llama_token>(top4[0]);
        } else {
            const LogitsStats st = analyze_logits(lg, n_vocab);
            g = st.argmax;
            lse = st.lse;
        }
        const float term_lp = terminator_logprob(v, lg, lse);
        const float lp_g = v->shared->is_terminator[g] ? term_lp : lg[g] - lse;
        if (params->n_alternatives > 0) {
            for (int k = 0; k < top_count; ++k) {
                const int t = top4[k];
                if (t == g || v->shared->is_terminator[t]) continue;
                const float lp_t = lg[t] - lse;
                if (lp_t - lp_g < alt_min_logratio) continue;
                Alternative a{accepted, logprob + lp_t, false};
                a.tokens.push_back(t);
                alts.push_back(std::move(a));
            }
            if (!v->shared->is_terminator[g] && !accepted.empty() && term_lp - lp_g >= alt_min_logratio) {
                alts.push_back({accepted, logprob + term_lp, true});
            }
        }
        if (!v->shared->is_terminator[g] && !accepted.empty() && logprob + term_lp > best_stop_logprob) {
            best_stop_len = accepted.size();
            best_stop_logprob = logprob + term_lp;
        }
        logprob += lp_g;
        return g;
    };
    auto within_limits = [&] { return accepted.size() < max_tokens && accepted_chars <= max_chars; };

    // drafts[0] のトークン化結果を保持して後の others 構築でも再利用する（二重 tokenize を排除）
    std::vector<llama_token> first_draft_tokens;
    std::vector<llama_token> draft;
    if (n_drafts > 0 && drafts[0] && *drafts[0]) {
        first_draft_tokens = tokenize(v, drafts[0]);
        draft = first_draft_tokens;
        if (draft.size() > max_tokens) draft.resize(max_tokens);
    }
    const size_t max_verify_outputs = static_cast<size_t>(std::max(1, v->n_outputs_max));
    std::vector<llama_token> draft_slice;
    for (int round = 0; !finished && within_limits();) {
        if (is_cancelled()) return JPCONV_CANCELLED;
        if (draft.empty()) {
            // 書き直しが続くなら、残りは検証役が自分で書いたほうが速い
            if (!drafter || round >= max_rounds) break;
            draft = accepted;
            bool ended;
            if (int rc = d_track->extend(draft, max_tokens, max_chars, ended,
                                         [n_vocab](const float *lg) { return argmax(lg, n_vocab); });
                rc != JPCONV_OK) {
                return rc;
            }
        }
        // 1 回の decode で logits=true が v->n_outputs_max を超えないように検証範囲を区切る
        const size_t verify_end = std::min(draft.size(), accepted.size() + max_verify_outputs - 1);
        const std::vector<llama_token> *feed_vec = &draft;
        if (verify_end < draft.size()) {
            draft_slice.assign(draft.begin(), draft.begin() + static_cast<ptrdiff_t>(verify_end));
            feed_vec = &draft_slice;
        }
        // 下書きの残りを1回の推論でまとめて確かめ、最初に食い違った位置で検証役の文字に置き換える
        if (int rc = v_track.feed(*feed_vec, accepted.size()); rc != JPCONV_OK) return rc;
        bool matched_all_slice = true;
        for (size_t i = accepted.size(); i <= verify_end && within_limits(); ++i) {
            const float *lg = v_track.logits_for(i);
            const llama_token g = observe(lg);
            if (v->shared->is_terminator[g]) {
                finished = true;
                matched_all_slice = false;
                break;
            }
            accepted.push_back(g);
            accepted_chars += count_chars(v->shared->pieces[g]);
            if (i == draft.size() || g != draft[i]) {
                matched_all_slice = false;
                break;
            }
        }
        if (!matched_all_slice || verify_end == draft.size()) {
            draft.clear();
            ++round;
        }
    }
    if (!finished && within_limits()) {
        if (int rc = v_track.extend(accepted, max_tokens, max_chars, finished, observe); rc != JPCONV_OK) return rc;
    }
    if (is_cancelled()) return JPCONV_CANCELLED;
    if (!finished && best_stop_len > 0) {
        accepted.resize(best_stop_len);
        logprob = best_stop_logprob;
    }

    struct Entry { std::string text; float score; };
    std::vector<Entry> entries;
    if (!accepted.empty()) entries.push_back({to_text(v, accepted), logprob});

    // 別候補：すでにある候補（drafts）と、検証役が迷った位置から作る候補。検証役でまとめて採点する
    std::vector<std::vector<llama_token>> others;
    auto add_other = [&](std::vector<llama_token> tokens) {
        if (tokens.empty() || tokens == accepted) return;
        if (tokens.size() > max_tokens) return;
        if (std::find(others.begin(), others.end(), tokens) != others.end()) return;
        others.push_back(std::move(tokens));
    };
    if (is_cancelled()) return JPCONV_CANCELLED;
    for (int i = 0; i < n_drafts; ++i) {
        if (is_cancelled()) return JPCONV_CANCELLED;
        if (i == 0) {
            if (!first_draft_tokens.empty()) add_other(std::move(first_draft_tokens));
        } else if (drafts[i] && *drafts[i]) {
            add_other(tokenize(v, drafts[i]));
        }
    }
    // 採点に使える系列の数に収める。drafts が多くても、迷った位置から作る候補の枠は残す
    const size_t max_others = static_cast<size_t>(v->n_seq_max);
    const size_t alt_room = std::min<size_t>(std::max(0, params->n_alternatives), max_others / 2);
    if (others.size() > max_others - alt_room) others.resize(max_others - alt_room);
    if (params->n_alternatives > 0 && !alts.empty() && !first.empty()) {
        std::stable_sort(alts.begin(), alts.end(),
                         [](const Alternative &a, const Alternative &b) { return a.logprob > b.logprob; });
        Track &writer = drafter ? *d_track : v_track;
        const size_t max_incomplete = std::min<size_t>(
            std::min<size_t>(params->n_alternatives, others.size() < max_others ? max_others - others.size() : 0),
            std::min<size_t>(static_cast<size_t>(std::max(1, writer.model()->n_seq_max) - 1),
                             (n_ctx - n) / max_tokens));
        std::vector<Alternative> incomplete;
        std::vector<std::vector<llama_token>> prescored;
        size_t taken = 0;
        for (Alternative &a : alts) {
            if (taken >= static_cast<size_t>(params->n_alternatives)) break;
            if (a.complete) {
                // 既に検証役が終端込みの完全対数確率を計算済みなので、再推論せず直接反映する
                if (a.tokens.empty() || a.tokens == accepted) continue;
                if (std::find(prescored.begin(), prescored.end(), a.tokens) != prescored.end()) continue;
                entries.push_back({to_text(v, a.tokens), a.logprob});
                // drafts 側に同一トークン列が入っていれば再採点対象から除く
                others.erase(std::remove(others.begin(), others.end(), a.tokens), others.end());
                prescored.push_back(std::move(a.tokens));
                ++taken;
            } else if (incomplete.size() < max_incomplete) {
                incomplete.push_back(std::move(a));
                ++taken;
            }
        }
        if (!incomplete.empty()) {
            if (int rc = complete_alternatives(writer, n, incomplete, max_tokens, max_chars); rc != JPCONV_OK) return rc;
            for (Alternative &a : incomplete) {
                if (std::find(prescored.begin(), prescored.end(), a.tokens) != prescored.end()) continue;
                add_other(std::move(a.tokens));
            }
        }
    }
    if (!others.empty() && !first.empty()) {
        if (int rc = v_track.rewind_to_prompt(); rc != JPCONV_OK) return rc;
        std::vector<float> other_scores(others.size());
        if (int rc = score_from_prompt(v, n, first, others, v_batch, v_abort, other_scores.data()); rc != JPCONV_OK) return rc;
        for (size_t i = 0; i < others.size(); ++i) entries.push_back({to_text(v, others[i]), other_scores[i]});
    }
    // 辞書の点数を足す（azooKey の Zenzai で試したスコア融合と同じ考え方）。
    // 検証役の確率が僅差のときに、辞書で見て自然な語の並びのほうを上にする。登録した語を含む候補はさらに上げる
    if (params->dict && (params->dict_weight > 0 || params->user_word_bonus > 0) && !entries.empty()) {
        if (is_cancelled()) return JPCONV_CANCELLED;
        std::vector<std::string> texts;
        texts.reserve(entries.size());
        for (const Entry &e : entries) texts.push_back(e.text);
        const std::vector<DictScore> ds = dict_score(params->dict, reading, texts);
        float best = -INFINITY;
        for (const DictScore &d : ds) if (d.aligned) best = std::max(best, d.score);
        for (size_t i = 0; i < entries.size(); ++i) {
            const float gap = ds[i].aligned ? best - ds[i].score : kUnalignedDictGap;
            entries[i].score -= std::max(0.0f, params->dict_weight) * gap;
            if (ds[i].user_words > 0) entries[i].score += params->user_word_bonus;
        }
    }
    // 検証役が1文字ずつ選んだ候補より、別候補のほうが全体の確率が高いことがある。全体の確率の高い順に並べる
    std::stable_sort(entries.begin(), entries.end(), [](const Entry &a, const Entry &b) { return a.score > b.score; });

    std::unordered_set<std::string> seen;
    int count = 0;
    int written = 0;
    for (const Entry &e : entries) {
        if (count >= max_candidates) break;
        if (e.text.empty() || !is_valid_utf8(e.text) || !seen.insert(e.text).second) continue;
        const int need = static_cast<int>(e.text.size()) + 1;
        if (written + need > out_size) return JPCONV_ERR_BUFFER;
        std::memcpy(out + written, e.text.c_str(), need);
        written += need;
        if (scores) scores[count] = e.score;
        ++count;
    }
    return count;
}

}  // extern "C"
