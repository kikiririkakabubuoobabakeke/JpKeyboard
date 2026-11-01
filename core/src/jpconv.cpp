#include "jpconv.h"

#include <algorithm>
#include <atomic>
#include <cmath>
#include <cstdlib>
#include <cstring>
#include <mutex>
#include <optional>
#include <string>
#include <unordered_set>
#include <vector>

#include "dict.h"
#include "llama.h"
#include "prompt.h"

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

}  // namespace

struct jpconv_model {
    llama_model *model = nullptr;
    llama_context *ctx = nullptr;
    const llama_vocab *vocab = nullptr;
    int n_vocab = 0;
    int n_seq_max = 0;
    int n_ctx = 0;
    int n_batch = 0;
    // 候補の終わりを表すトークン（終端トークンと区切り文字）。zenz は EOS ではなく別の終端トークンを出す
    std::vector<bool> is_terminator;
    std::vector<llama_token> terminators;
    std::vector<std::string> pieces;
    // zenz 用のトークナイザー上書きと終端記号を使うか（LFM3 などでは false）
    bool zenz_tokenizer = true;

    std::mutex mutex;
    // jpconv_cancel のたびに増える。推論中に値が変わったら打ち切る
    std::atomic<uint64_t> generation{0};

    // 系列0に計算結果が残っているプロンプト。次の呼び出しで先頭が同じなら、その部分は流し直さない。
    // 打鍵のたびに変わるのは読みの末尾だけなので、文脈と読みの先頭の分が毎回浮く
    // （azooKey の ZenzContext が直前の入力との共通部分を使い回すのと同じ考え方）
    bool reuse_prompt = true;
    std::vector<llama_token> kept_prompt;
    // 推論が途中で失敗・打ち切りになり、残っている計算結果を信用できない
    bool kept_dirty = false;
};

namespace {

// 予測変換で語の候補を複数出すときに、1文字目で枝分かれさせる数
constexpr int kWordBranches = 4;

struct AbortState {
    const jpconv_model *m;
    uint64_t started_at;
};

bool abort_cb(void *data) {
    auto *s = static_cast<AbortState *>(data);
    return s->m->generation.load(std::memory_order_relaxed) != s->started_at;
}

bool cancelled(const AbortState &s) { return abort_cb(const_cast<AbortState *>(&s)); }

std::vector<llama_token> tokenize(const jpconv_model *m, const std::string &text) {
    int n = -llama_tokenize(m->vocab, text.data(), static_cast<int32_t>(text.size()), nullptr, 0, false, true);
    std::vector<llama_token> out(std::max(n, 0));
    if (n > 0) {
        llama_tokenize(m->vocab, text.data(), static_cast<int32_t>(text.size()), out.data(), n, false, true);
    }
    return out;
}

// logits を対数確率に（その場で書き換えずに、必要な値だけ取り出せるよう log-sum-exp を返す）
float log_sum_exp(const float *logits, int n) {
    float mx = *std::max_element(logits, logits + n);
    double sum = 0;
    for (int i = 0; i < n; ++i) sum += std::exp(static_cast<double>(logits[i] - mx));
    return mx + static_cast<float>(std::log(sum));
}

std::vector<int> top_k(const float *logits, int n, int k) {
    std::vector<int> idx(n);
    for (int i = 0; i < n; ++i) idx[i] = i;
    k = std::min(k, n);
    std::partial_sort(idx.begin(), idx.begin() + k, idx.end(),
                      [&](int a, int b) { return logits[a] > logits[b]; });
    idx.resize(k);
    return idx;
}

// 文字数（UTF-8 のコードポイント数）
size_t count_chars(std::string_view s) {
    size_t n = 0;
    for (unsigned char c : s) if ((c & 0xC0) != 0x80) ++n;
    return n;
}

// どれかの終端トークンが出る確率（対数）
float terminator_logprob(const jpconv_model *m, const float *lg, float lse) {
    double sum = 0;
    for (llama_token t : m->terminators) sum += std::exp(static_cast<double>(lg[t] - lse));
    return static_cast<float>(std::log(std::max(sum, 1e-30)));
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
    m->kept_dirty = false;
}

// 推論の前後で、打ち切りのコールバックを付け外しし、KV キャッシュを「使い回せるプロンプトだけ」の状態に戻す
class Session {
public:
    Session(jpconv_model *m, uint64_t started_at) : m_(m), abort_{m, started_at} {
        if (!m->reuse_prompt || m->kept_dirty) forget_prompt(m);
        llama_set_abort_callback(m->ctx, abort_cb, &abort_);
    }
    ~Session() {
        llama_set_abort_callback(m_->ctx, nullptr, nullptr);
        if (!m_->reuse_prompt || m_->kept_dirty) {
            forget_prompt(m_);
        } else {
            trim_to_prompt(m_, m_->kept_prompt.size());
        }
    }
    const AbortState &abort_state() const { return abort_; }

private:
    jpconv_model *m_;
    AbortState abort_;
};

int decode(jpconv_model *m, llama_batch &b, const AbortState &abort) {
    const int rc = llama_decode(m->ctx, b);
    if (rc == 0) return JPCONV_OK;
    m->kept_dirty = true;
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
    float logprob = 0;
    bool done = false;
    int batch_index = -1;     // 直前のバッチで logits を取る位置
    // 終端が出ないまま打ち切ったときに使う、「ここで終わる確率が一番高かった地点」
    std::string best_stop_text;
    float best_stop_logprob = -INFINITY;
};

// 系列0がプロンプトだけを持っている状態から、候補をまとめて採点する。
// first は「プロンプトの直後」を予測する logits。scores[i] は終端まで含めた対数確率の和
int score_from_prompt(jpconv_model *m, size_t n_prompt, const std::vector<float> &first,
                      const std::vector<std::vector<llama_token>> &cands,
                      llama_batch &batch, const AbortState &abort, float *scores) {
    const float first_lse = log_sum_exp(first.data(), m->n_vocab);
    for (size_t i = 1; i < cands.size(); ++i) {
        llama_memory_seq_cp(llama_get_memory(m->ctx), 0, static_cast<llama_seq_id>(i), -1, -1);
    }
    // 全候補のトークンを1つのバッチで流す
    batch.n_tokens = 0;
    std::vector<int> start(cands.size());
    for (size_t i = 0; i < cands.size(); ++i) {
        start[i] = batch.n_tokens;
        for (size_t j = 0; j < cands[i].size(); ++j) {
            batch_add(batch, cands[i][j], static_cast<llama_pos>(n_prompt + j), static_cast<llama_seq_id>(i), true);
        }
    }
    if (int rc = decode(m, batch, abort); rc != JPCONV_OK) return rc;

    for (size_t i = 0; i < cands.size(); ++i) {
        const auto &c = cands[i];
        float lp = first[c[0]] - first_lse;
        for (size_t j = 0; j < c.size(); ++j) {
            const float *lg = llama_get_logits_ith(m->ctx, start[i] + static_cast<int>(j));
            const float lse = log_sum_exp(lg, m->n_vocab);
            if (j + 1 < c.size()) {
                lp += lg[c[j + 1]] - lse;
            } else {
                lp += terminator_logprob(m, lg, lse);
            }
        }
        scores[i] = lp;
    }
    return JPCONV_OK;
}

llama_token argmax(const float *logits, int n) {
    return static_cast<llama_token>(std::max_element(logits, logits + n) - logits);
}

std::string to_text(const jpconv_model *m, const std::vector<llama_token> &tokens) {
    std::string out;
    for (llama_token t : tokens) out += m->pieces[t];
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
            // プロンプトの最後の1つを流し直して、その位置の logits を取る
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
    // on_step(logits, 選んだトークン) は、書き足す前の各位置で呼ぶ
    template <class F>
    int extend(std::vector<llama_token> &tokens, size_t max_tokens, size_t max_chars, bool &ended, F on_step) {
        ended = false;
        if (int rc = feed(tokens, tokens.size()); rc != JPCONV_OK) return rc;
        size_t chars = count_chars(to_text(m_, tokens));
        const float *lg = logits_for(tokens.size());
        while (true) {
            const llama_token t = argmax(lg, m_->n_vocab);
            on_step(lg, t);
            if (m_->is_terminator[t]) {
                ended = true;
                break;
            }
            tokens.push_back(t);
            chars += count_chars(m_->pieces[t]);
            if (tokens.size() >= max_tokens || chars > max_chars) break;
            batch_.n_tokens = 0;
            batch_add(batch_, t, static_cast<llama_pos>(prompt_.size() + tokens.size() - 1), 0, true);
            if (int rc = decode(m_, batch_, abort_); rc != JPCONV_OK) return rc;
            fed_.push_back(t);
            lg = llama_get_logits_ith(m_->ctx, 0);
        }
        return JPCONV_OK;
    }

    // 系列0をプロンプトだけにし、ほかの系列を空にする
    int rewind_to_prompt() {
        llama_memory_t mem = llama_get_memory(m_->ctx);
        for (int s = 1; s < m_->n_seq_max; ++s) llama_memory_seq_rm(mem, s, -1, -1);
        return feed({}, 0);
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
    float logprob;   // ここまでの対数確率（並べる目安）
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
            const llama_token t = argmax(llama_get_logits_ith(m->ctx, s.row), m->n_vocab);
            if (m->is_terminator[t]) continue;
            s.alt->tokens.push_back(t);
            s.chars += count_chars(m->pieces[t]);
            if (s.alt->tokens.size() >= max_tokens || s.chars > max_chars) continue;
            s.row = batch.n_tokens;
            batch_add(batch, t, static_cast<llama_pos>(n_prompt + s.alt->tokens.size() - 1), s.seq, true);
            next.push_back(s);
        }
        live.swap(next);
    }
    return JPCONV_OK;
}

}  // namespace

extern "C" {

jpconv_model *jpconv_model_load(const char *gguf_path, const jpconv_model_params *params) {
    static std::once_flag backend_once;
    std::call_once(backend_once, [] { llama_backend_init(); });

    const int n_threads = params && params->n_threads > 0 ? params->n_threads : 4;
    const int n_seq_max = params && params->n_seq_max > 0 ? params->n_seq_max : 16;
    const int n_ctx = params && params->n_ctx > 0 ? params->n_ctx : 1024;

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
    // CPU だけで動かすときは GPU を一切使わせない（層を載せなくても、既定では GPU の初期化が走る）
    ggml_backend_dev_t no_devices[1] = {nullptr};
    if (mp.n_gpu_layers == 0) mp.devices = no_devices;
    llama_model *model = llama_model_load_from_file(gguf_path, mp);
    if (!model) return nullptr;

    llama_context_params cp = llama_context_default_params();
    cp.n_ctx = n_ctx;
    cp.n_batch = n_ctx;
    cp.n_ubatch = 512;
    cp.n_seq_max = n_seq_max;
    cp.n_threads = n_threads;
    cp.n_threads_batch = n_threads;
    // 系列どうしでプロンプトを共有するので、KV キャッシュは1つにまとめる
    cp.kv_unified = true;
    cp.no_perf = true;
    if (mp.n_gpu_layers == 0) cp.offload_kqv = false;
    // JPCONV_KV_F32=1 で、KV キャッシュを f32 にして flash attention を切る。zenz-v2.5-medium は2層目の K が大きく（最大400ほど）、
    // f16 の KV キャッシュだと Q と掛けたときに f16 の範囲を超えて NaN になる（どの入力でも同じ出力になる）。
    // 読み込むときに見るので、モデルごとに切り替えられる
    if (const char *kv = std::getenv("JPCONV_KV_F32"); kv && std::strcmp(kv, "1") == 0) {
        cp.type_k = GGML_TYPE_F32;
        cp.type_v = GGML_TYPE_F32;
        cp.flash_attn_type = LLAMA_FLASH_ATTN_TYPE_DISABLED;
    }
    llama_context *ctx = llama_init_from_model(model, cp);
    if (!ctx) {
        llama_model_free(model);
        return nullptr;
    }

    auto *m = new jpconv_model();
    m->model = model;
    m->ctx = ctx;
    m->vocab = llama_model_get_vocab(model);
    m->n_vocab = llama_vocab_n_tokens(m->vocab);
    m->n_seq_max = n_seq_max;
    m->n_ctx = n_ctx;
    m->n_batch = n_ctx;
    m->zenz_tokenizer = zenz_tokenizer;
    // 汎用モデルの生プロンプトは毎回変わるので、zenz 用のプロンプト再利用はしない
    if (!zenz_tokenizer) m->reuse_prompt = false;
    m->is_terminator.resize(m->n_vocab);
    m->pieces.resize(m->n_vocab);
    char buf[64];
    for (int t = 0; t < m->n_vocab; ++t) {
        const int n = llama_token_to_piece(m->vocab, t, buf, sizeof(buf), 0, false);
        if (n > 0) m->pieces[t].assign(buf, n);
        if (llama_vocab_is_eog(m->vocab, t) || (zenz_tokenizer && contains_tag(m->pieces[t]))) {
            m->is_terminator[t] = true;
            m->terminators.push_back(t);
        }
    }
    return m;
}

void jpconv_model_free(jpconv_model *m) {
    if (!m) return;
    jpconv_cancel(m);
    std::lock_guard<std::mutex> lock(m->mutex);
    llama_free(m->ctx);
    llama_model_free(m->model);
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
    const bool has_context = !sanitize_field(cond.left_context).empty();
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

    llama_batch batch = llama_batch_init(m->n_batch, 0, 1);
    struct BatchGuard { llama_batch &b; ~BatchGuard() { llama_batch_free(b); } } guard{batch};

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
        const float lse = log_sum_exp(lg, m->n_vocab);
        const auto top = top_k(lg, m->n_vocab, n_branches);
        llama_seq_id next_seq = static_cast<llama_seq_id>(prompts.size());
        for (size_t r = 0; r < top.size(); ++r) {
            Beam b;
            b.seq = r == 0 ? 0 : next_seq++;
            b.pos = static_cast<llama_pos>(prompts[0].size());
            if (r > 0) llama_memory_seq_cp(llama_get_memory(m->ctx), 0, b.seq, -1, -1);
            b.text.clear();
            b.logprob = lg[top[r]] - lse;
            b.batch_index = top[r];  // ここでは「選んだトークン」を一時的に入れておく
            beams.push_back(b);
        }
        if (with_no_context) {
            const float *lg1 = llama_get_logits_ith(m->ctx, last_index[1]);
            const float lse1 = log_sum_exp(lg1, m->n_vocab);
            const int t = top_k(lg1, m->n_vocab, 1)[0];
            Beam b;
            b.seq = 1;
            b.pos = static_cast<llama_pos>(prompts[1].size());
            b.logprob = lg1[t] - lse1;
            b.batch_index = t;
            beams.insert(beams.begin() + 1, b);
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
            if (m->is_terminator[t]) {
                b.done = true;
                if (!b.text.empty()) finished.push_back({b.text, b.logprob, b.seq == 0});
                continue;
            }
            b.text += m->pieces[t];
            if (step + 1 == max_tokens || count_chars(b.text) > max_chars) {
                // 終端が出ないまま長くなりすぎた。捨てずに、終わる確率が一番高かった地点までを候補にする
                b.done = true;
                if (!b.best_stop_text.empty()) finished.push_back({b.best_stop_text, b.best_stop_logprob, b.seq == 0});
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
            const float lse = log_sum_exp(lg, m->n_vocab);
            const float term_lp = terminator_logprob(m, lg, lse);
            const int t = top_k(lg, m->n_vocab, 1)[0];
            if (b.logprob + term_lp > b.best_stop_logprob) {
                b.best_stop_logprob = b.logprob + term_lp;
                b.best_stop_text = b.text;
            }
            if (m->is_terminator[t]) {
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

    const std::vector<llama_token> prompt_tokens = tokenize(m, prompt);
    if (prompt_tokens.empty() || prompt_tokens.size() >= static_cast<size_t>(m->n_ctx)) return JPCONV_ERR_INVALID;
    // 文脈長に収まる範囲で生成する
    const int room = m->n_ctx - static_cast<int>(prompt_tokens.size());
    max_tokens = std::min(max_tokens, room);
    if (max_tokens <= 0) return JPCONV_ERR_INVALID;

    llama_batch batch = llama_batch_init(static_cast<int>(prompt_tokens.size()), 0, 1);
    // タガーのように同じ system プロンプトを繰り返すとき、前回と同じ先頭部分は流し直さない
    const size_t kept = reuse_kept_prompt(m, prompt_tokens, true);
    for (size_t i = kept; i < prompt_tokens.size(); ++i) {
        batch_add(batch, prompt_tokens[i], static_cast<llama_pos>(i), 0, i + 1 == prompt_tokens.size());
    }
    int rc = decode(m, batch, abort);
    if (rc != JPCONV_OK) {
        llama_batch_free(batch);
        return rc;
    }
    m->kept_prompt = prompt_tokens;

    size_t written = 0;
    for (int i = 0; i < max_tokens; ++i) {
        const llama_token t = argmax(llama_get_logits_ith(m->ctx, batch.n_tokens - 1), m->n_vocab);
        if (m->is_terminator[t]) break;
        const std::string &piece = m->pieces[t];
        if (written + piece.size() + 1 > static_cast<size_t>(out_size)) {
            llama_batch_free(batch);
            return JPCONV_ERR_BUFFER;
        }
        std::memcpy(out + written, piece.data(), piece.size());
        written += piece.size();
        batch.n_tokens = 0;
        batch_add(batch, t, static_cast<llama_pos>(prompt_tokens.size() + i), 0, true);
        if (i + 1 < max_tokens) {
            rc = decode(m, batch, abort);
            if (rc != JPCONV_OK) {
                llama_batch_free(batch);
                return rc;
            }
        }
    }
    out[written] = '\0';
    llama_batch_free(batch);
    return static_cast<int>(written);
}

int jpconv_score(jpconv_model *m,
                 const jpconv_conditions *cond_in,
                 const char *reading,
                 const char *const *candidates, int n_candidates,
                 float *scores) {
    if (!m || !reading || !candidates || !scores || n_candidates <= 0) return JPCONV_ERR_INVALID;
    if (n_candidates > m->n_seq_max) return JPCONV_ERR_INVALID;
    const uint64_t started_at = m->generation.load();
    std::lock_guard<std::mutex> lock(m->mutex);
    Session session(m, started_at);
    const AbortState &abort = session.abort_state();

    const auto prompt = tokenize(m, build_prompt(to_conditions(cond_in, reading), reading));
    if (prompt.empty()) return JPCONV_ERR_INVALID;
    std::vector<std::vector<llama_token>> cands(n_candidates);
    size_t total = prompt.size();
    for (int i = 0; i < n_candidates; ++i) {
        if (!candidates[i] || !*candidates[i]) return JPCONV_ERR_INVALID;
        cands[i] = tokenize(m, candidates[i]);
        if (cands[i].empty()) return JPCONV_ERR_INVALID;
        total += cands[i].size();
    }
    if (total > static_cast<size_t>(m->n_ctx)) return JPCONV_ERR_INVALID;

    llama_batch batch = llama_batch_init(m->n_batch, 0, 1);
    struct BatchGuard { llama_batch &b; ~BatchGuard() { llama_batch_free(b); } } guard{batch};

    // プロンプトを1回だけ流し、全候補の系列にコピーする
    batch.n_tokens = 0;
    for (size_t i = reuse_kept_prompt(m, prompt, true); i < prompt.size(); ++i) {
        batch_add(batch, prompt[i], static_cast<llama_pos>(i), 0, i + 1 == prompt.size());
    }
    if (int rc = decode(m, batch, abort); rc != JPCONV_OK) return rc;
    m->kept_prompt = prompt;
    std::vector<float> first(m->n_vocab);
    std::memcpy(first.data(), llama_get_logits_ith(m->ctx, batch.n_tokens - 1), sizeof(float) * m->n_vocab);
    if (int rc = score_from_prompt(m, prompt.size(), first, cands, batch, abort, scores); rc != JPCONV_OK) return rc;
    return JPCONV_OK;
}

int jpconv_predict_reading(jpconv_model *m,
                           const jpconv_conditions *cond_in,
                           const char *reading,
                           int max_chars,
                           char *out, int out_size) {
    return jpconv_predict_reading_from(m, cond_in, reading, nullptr, 0, max_chars, out, out_size, nullptr);
}

int jpconv_predict_reading_from(jpconv_model *m,
                                const jpconv_conditions *cond_in,
                                const char *reading,
                                const char *const *first_options, int n_options,
                                int max_chars,
                                char *out, int out_size,
                                float *confidence) {
    if (!m || !reading || !*reading || !out || out_size <= 0 || max_chars <= 0) return JPCONV_ERR_INVALID;
    if (n_options < 0 || (n_options > 0 && !first_options)) return JPCONV_ERR_INVALID;
    const uint64_t started_at = m->generation.load();
    std::lock_guard<std::mutex> lock(m->mutex);
    Session session(m, started_at);
    const AbortState &abort = session.abort_state();

    // 変換のプロンプトから最後の「出力」タグを除いたもの。zenz は読みの続きも覚えているので、続きを読みとして書かせる
    std::string text = build_prompt(to_conditions(cond_in, reading), reading);
    std::string tag;
    append_utf8(tag, kTagOutput);
    if (text.size() < tag.size() || text.compare(text.size() - tag.size(), tag.size(), tag) != 0) return JPCONV_ERR_INVALID;
    text.resize(text.size() - tag.size());
    const auto prompt = tokenize(m, text);
    if (prompt.empty() || prompt.size() + max_chars > static_cast<size_t>(m->n_ctx)) return JPCONV_ERR_INVALID;

    llama_batch batch = llama_batch_init(m->n_batch, 0, 1);
    struct BatchGuard { llama_batch &b; ~BatchGuard() { llama_batch_free(b); } } guard{batch};
    batch.n_tokens = 0;
    for (size_t i = reuse_kept_prompt(m, prompt, true); i < prompt.size(); ++i) {
        batch_add(batch, prompt[i], static_cast<llama_pos>(i), 0, i + 1 == prompt.size());
    }
    if (int rc = decode(m, batch, abort); rc != JPCONV_OK) return rc;
    m->kept_prompt = prompt;

    // 続きの書き出しの候補（打ちかけのローマ字から入りうるかな）。トークンの並びにしておき、
    // 書いた並びが候補の途中（「キ」のあと「キャ」「キュ」…のどれか）の間は、候補に沿う文字の中から選ぶ
    std::vector<std::vector<llama_token>> options;
    for (int i = 0; i < n_options; ++i) {
        if (!first_options[i] || !*first_options[i]) continue;
        auto tokens = tokenize(m, hiragana_to_katakana(sanitize_field(first_options[i])));
        if (!tokens.empty()) options.push_back(std::move(tokens));
    }
    std::vector<llama_token> written;
    auto allowed_next = [&](std::vector<llama_token> &allowed) {
        allowed.clear();
        for (const auto &o : options) {
            if (o.size() < written.size() || !std::equal(written.begin(), written.end(), o.begin())) continue;
            if (o.size() == written.size()) return false;  // 候補の1つを書き終えた。ここからは自由に書く
            allowed.push_back(o[written.size()]);
        }
        return !allowed.empty();
    };
    std::vector<llama_token> allowed;

    std::string more;
    llama_pos pos = static_cast<llama_pos>(prompt.size());
    for (int step = 0; step < max_chars; ++step) {
        const float *lg = llama_get_logits_ith(m->ctx, batch.n_tokens - 1);
        const float lse = log_sum_exp(lg, m->n_vocab);
        llama_token t;
        if (!options.empty() && allowed_next(allowed)) {
            t = allowed[0];
            for (llama_token a : allowed) if (lg[a] > lg[t]) t = a;
        } else {
            t = argmax(lg, m->n_vocab);
        }
        written.push_back(t);
        // カタカナ1文字（と長音）のトークンだけを続きとして受け取る。句読点・タグ・終端が来たらそこまで
        const std::string &piece = m->pieces[t];
        size_t p = 0;
        char32_t cp = 0;
        if (m->is_terminator[t] || !next_codepoint(piece, p, cp) || p != piece.size() ||
            !((cp >= 0x30A1 && cp <= 0x30F6) || cp == 0x30FC)) break;
        more += piece;
        // その文字をどれだけ確信して選んだか。語の中では高く、語の切れ目のあと（次に何が来るか決まらない所）で下がる
        if (confidence) confidence[step] = std::exp(lg[t] - lse);
        if (step + 1 == max_chars) break;
        batch.n_tokens = 0;
        batch_add(batch, t, pos++, 0, true);
        if (int rc = decode(m, batch, abort); rc != JPCONV_OK) return rc;
        // 予想した読みの計算結果も残す。続けて「読み＋予想した読み」を変換するとき、ここまでを流し直さずに済む
        m->kept_prompt.push_back(t);
    }
    if (static_cast<int>(more.size()) + 1 > out_size) return JPCONV_ERR_BUFFER;
    std::memcpy(out, more.c_str(), more.size() + 1);
    return static_cast<int>(count_chars(more));
}

int jpconv_predict_words(jpconv_model *m,
                         const jpconv_conditions *cond_in,
                         const char *reading,
                         const char *const *first_options, int n_options,
                         int n_words, int max_chars,
                         char *out, int out_size,
                         float *scores, float *end_prob) {
    if (!m || !reading || !*reading || !out || out_size <= 0 || max_chars <= 0 || n_words <= 0) return JPCONV_ERR_INVALID;
    if (n_options < 0 || (n_options > 0 && !first_options)) return JPCONV_ERR_INVALID;
    const uint64_t started_at = m->generation.load();
    std::lock_guard<std::mutex> lock(m->mutex);
    Session session(m, started_at);
    const AbortState &abort = session.abort_state();

    // 変換のプロンプトから最後の「出力」タグを除いたもの（jpconv_predict_reading_from と同じ）
    std::string text = build_prompt(to_conditions(cond_in, reading), reading);
    std::string tag;
    append_utf8(tag, kTagOutput);
    if (text.size() < tag.size() || text.compare(text.size() - tag.size(), tag.size(), tag) != 0) return JPCONV_ERR_INVALID;
    text.resize(text.size() - tag.size());
    const auto prompt = tokenize(m, text);
    const int n_branch = std::min({kWordBranches, m->n_seq_max - 1});
    if (prompt.empty() || n_branch <= 0 || prompt.size() + max_chars > static_cast<size_t>(m->n_ctx)) return JPCONV_ERR_INVALID;

    llama_batch batch = llama_batch_init(std::max<int>(m->n_batch, n_branch), 0, 1);
    struct BatchGuard { llama_batch &b; ~BatchGuard() { llama_batch_free(b); } } guard{batch};
    batch.n_tokens = 0;
    for (size_t i = reuse_kept_prompt(m, prompt, true); i < prompt.size(); ++i) {
        batch_add(batch, prompt[i], static_cast<llama_pos>(i), 0, i + 1 == prompt.size());
    }
    if (int rc = decode(m, batch, abort); rc != JPCONV_OK) return rc;
    m->kept_prompt = prompt;

    // 書き出しの候補（打ちかけのローマ字から入りうるかな）。トークンの並びにしておく
    std::vector<std::vector<llama_token>> options;
    for (int i = 0; i < n_options; ++i) {
        if (!first_options[i] || !*first_options[i]) continue;
        auto tokens = tokenize(m, hiragana_to_katakana(sanitize_field(first_options[i])));
        if (!tokens.empty()) options.push_back(std::move(tokens));
    }
    // written のあとに書いてよいトークン。候補の途中なら候補に沿うものだけ（空なら制限なし）
    auto allowed_after = [&](const std::vector<llama_token> &written, std::vector<llama_token> &allowed) {
        allowed.clear();
        for (const auto &o : options) {
            if (o.size() < written.size() || !std::equal(written.begin(), written.end(), o.begin())) continue;
            if (o.size() == written.size()) { allowed.clear(); return false; }
            allowed.push_back(o[written.size()]);
        }
        return !allowed.empty();
    };
    auto is_kana = [&](llama_token t) {
        const std::string &piece = m->pieces[t];
        size_t p = 0;
        char32_t cp = 0;
        return !m->is_terminator[t] && next_codepoint(piece, p, cp) && p == piece.size() &&
               ((cp >= 0x30A1 && cp <= 0x30F6) || cp == 0x30FC);
    };

    // 1文字目：確率の高い順に、枝分かれさせる文字を選ぶ。「ここで終わり」の確率も返す（打った読みで語が完結している度合い）
    struct Branch { std::vector<llama_token> tokens; float logprob; bool done; };
    std::vector<Branch> branches;
    {
        const float *lg = llama_get_logits_ith(m->ctx, batch.n_tokens - 1);
        const float lse = log_sum_exp(lg, m->n_vocab);
        if (end_prob) *end_prob = std::exp(terminator_logprob(m, lg, lse));
        std::vector<llama_token> allowed;
        std::vector<int> order;
        if (!options.empty() && allowed_after({}, allowed)) {
            order.assign(allowed.begin(), allowed.end());
            std::sort(order.begin(), order.end());
            order.erase(std::unique(order.begin(), order.end()), order.end());
            std::sort(order.begin(), order.end(), [&](int a, int b) { return lg[a] > lg[b]; });
        } else {
            order = top_k(lg, m->n_vocab, n_branch * 4);
        }
        for (int t : order) {
            if (static_cast<int>(branches.size()) >= n_branch) break;
            if (!is_kana(t)) continue;
            branches.push_back({{static_cast<llama_token>(t)}, lg[t] - lse, false});
        }
    }
    if (branches.empty()) {
        out[0] = '\0';
        return 0;
    }
    // 枝ごとに系列を分け、1文字ずつまとめて書き進める。語の終わり（終端）が来たら止める
    llama_memory_t mem = llama_get_memory(m->ctx);
    for (size_t b = 0; b < branches.size(); ++b) llama_memory_seq_cp(mem, 0, static_cast<llama_seq_id>(b + 1), -1, -1);
    std::vector<int> row(branches.size(), -1);
    for (int step = 1; step <= max_chars; ++step) {
        if (cancelled(abort)) return JPCONV_CANCELLED;
        batch.n_tokens = 0;
        for (size_t b = 0; b < branches.size(); ++b) {
            row[b] = -1;
            if (branches[b].done) continue;
            if (static_cast<int>(branches[b].tokens.size()) >= max_chars) { branches[b].done = true; continue; }
            row[b] = batch.n_tokens;
            batch_add(batch, branches[b].tokens.back(), static_cast<llama_pos>(prompt.size() + branches[b].tokens.size() - 1),
                      static_cast<llama_seq_id>(b + 1), true);
        }
        if (batch.n_tokens == 0) break;
        if (int rc = decode(m, batch, abort); rc != JPCONV_OK) return rc;
        std::vector<llama_token> allowed;
        for (size_t b = 0; b < branches.size(); ++b) {
            if (row[b] < 0) continue;
            const float *lg = llama_get_logits_ith(m->ctx, row[b]);
            const float lse = log_sum_exp(lg, m->n_vocab);
            Branch &br = branches[b];
            if (!options.empty() && allowed_after(br.tokens, allowed)) {
                llama_token t = allowed[0];
                for (llama_token a : allowed) if (lg[a] > lg[t]) t = a;
                br.tokens.push_back(t);
                br.logprob += lg[t] - lse;
                continue;
            }
            const llama_token t = argmax(lg, m->n_vocab);
            if (!is_kana(t)) {
                br.logprob += terminator_logprob(m, lg, lse);
                br.done = true;
                continue;
            }
            br.tokens.push_back(t);
            br.logprob += lg[t] - lse;
        }
    }
    std::stable_sort(branches.begin(), branches.end(), [](const Branch &a, const Branch &b) { return a.logprob > b.logprob; });

    std::unordered_set<std::string> seen;
    int count = 0;
    int written_bytes = 0;
    for (const Branch &br : branches) {
        if (count >= n_words) break;
        const std::string word = to_text(m, br.tokens);
        if (word.empty() || !seen.insert(word).second) continue;
        const int need = static_cast<int>(word.size()) + 1;
        if (written_bytes + need > out_size) return JPCONV_ERR_BUFFER;
        std::memcpy(out + written_bytes, word.c_str(), need);
        written_bytes += need;
        if (scores) scores[count] = br.logprob;
        ++count;
    }
    return count;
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
    if (drafter && drafter->n_vocab != v->n_vocab) return JPCONV_ERR_INVALID;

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

    const auto prompt = tokenize(v, build_prompt(to_conditions(cond_in, reading), reading));
    const size_t n = prompt.size();
    const size_t n_ctx = static_cast<size_t>(drafter ? std::min(v->n_ctx, drafter->n_ctx) : v->n_ctx);
    if (n == 0 || n + 1 >= n_ctx) return JPCONV_ERR_INVALID;
    const size_t max_tokens = std::min<size_t>(std::max(1, params->max_tokens), n_ctx - n);
    const int max_rounds = params->max_rounds > 0 ? params->max_rounds : 8;
    const float alt_min_logratio = std::log(params->alt_min_ratio > 0 ? params->alt_min_ratio : 0.25f);
    // かな漢字変換の結果はふつう読みより短いので、少しの余裕だけ持たせる（jpconv_generate と同じ）
    const size_t max_chars = count_chars(sanitize_field(reading)) + 3;

    llama_batch v_batch = llama_batch_init(v->n_batch, 0, 1);
    struct BatchGuard { llama_batch &b; ~BatchGuard() { llama_batch_free(b); } } v_guard{v_batch};
    llama_batch d_batch = llama_batch_init(drafter ? drafter->n_batch : 1, 0, 1);
    BatchGuard d_guard{d_batch};
    Track v_track(v, v_abort, prompt, v_batch);
    std::optional<Track> d_track;
    if (drafter) d_track.emplace(drafter, d_session->abort_state(), prompt, d_batch);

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

    // 検証役が accepted の次に g を選んだときに呼ぶ。迷った文字を別候補として覚え、対数確率を足す
    auto observe = [&](const float *lg, llama_token g) {
        if (accepted.empty() && first.empty()) first.assign(lg, lg + v->n_vocab);
        const float lse = log_sum_exp(lg, v->n_vocab);
        const float term_lp = terminator_logprob(v, lg, lse);
        const float lp_g = v->is_terminator[g] ? term_lp : lg[g] - lse;
        if (params->n_alternatives > 0) {
            for (int t : top_k(lg, v->n_vocab, 4)) {
                if (t == g || v->is_terminator[t]) continue;
                const float lp_t = lg[t] - lse;
                if (lp_t - lp_g < alt_min_logratio) continue;
                Alternative a{accepted, logprob + lp_t, false};
                a.tokens.push_back(t);
                alts.push_back(std::move(a));
            }
            if (!v->is_terminator[g] && !accepted.empty() && term_lp - lp_g >= alt_min_logratio) {
                alts.push_back({accepted, logprob + term_lp, true});
            }
        }
        if (!v->is_terminator[g] && !accepted.empty() && logprob + term_lp > best_stop_logprob) {
            best_stop_len = accepted.size();
            best_stop_logprob = logprob + term_lp;
        }
        logprob += lp_g;
    };
    auto within_limits = [&] { return accepted.size() < max_tokens && accepted_chars <= max_chars; };

    std::vector<llama_token> draft;
    if (n_drafts > 0 && drafts[0] && *drafts[0]) {
        draft = tokenize(v, drafts[0]);
        if (draft.size() > max_tokens) draft.resize(max_tokens);
    }
    for (int round = 0; !finished && within_limits(); ++round) {
        if (is_cancelled()) return JPCONV_CANCELLED;
        if (draft.empty()) {
            // 書き直しが続くなら、残りは検証役が自分で書いたほうが速い
            if (!drafter || round >= max_rounds) break;
            draft = accepted;
            bool ended;
            if (int rc = d_track->extend(draft, max_tokens, max_chars, ended, [](const float *, llama_token) {});
                rc != JPCONV_OK) return rc;
        }
        // 下書きの残りを1回の推論でまとめて確かめ、最初に食い違った位置で検証役の文字に置き換える
        if (int rc = v_track.feed(draft, accepted.size()); rc != JPCONV_OK) return rc;
        for (size_t i = accepted.size(); i <= draft.size() && within_limits(); ++i) {
            const float *lg = v_track.logits_for(i);
            const llama_token g = argmax(lg, v->n_vocab);
            observe(lg, g);
            if (v->is_terminator[g]) {
                finished = true;
                break;
            }
            accepted.push_back(g);
            accepted_chars += count_chars(v->pieces[g]);
            if (i == draft.size() || g != draft[i]) break;
        }
        draft.clear();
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
    for (int i = 0; i < n_drafts && !params->drafts_as_hint_only; ++i) {
        if (drafts[i] && *drafts[i]) add_other(tokenize(v, drafts[i]));
    }
    // 採点に使える系列の数と文脈長に収める。drafts が多くても、迷った位置から作る候補の枠は残す
    const size_t max_others = static_cast<size_t>(v->n_seq_max);
    const size_t alt_room = std::min<size_t>(std::max(0, params->n_alternatives), max_others / 2);
    if (others.size() > max_others - alt_room) others.resize(max_others - alt_room);
    if (params->n_alternatives > 0 && !alts.empty() && others.size() < max_others && !first.empty()) {
        std::stable_sort(alts.begin(), alts.end(),
                         [](const Alternative &a, const Alternative &b) { return a.logprob > b.logprob; });
        Track &writer = drafter ? *d_track : v_track;
        size_t room = std::min<size_t>(params->n_alternatives, max_others - others.size());
        room = std::min<size_t>(room, static_cast<size_t>(writer.model()->n_seq_max) - 1);
        room = std::min<size_t>(room, (n_ctx - n) / max_tokens);
        if (alts.size() > room) alts.resize(room);
        if (!alts.empty()) {
            if (int rc = complete_alternatives(writer, n, alts, max_tokens, max_chars); rc != JPCONV_OK) return rc;
            for (Alternative &a : alts) add_other(std::move(a.tokens));
        }
    }
    if (!others.empty() && !first.empty()) {
        size_t total = n;
        size_t fit = 0;
        while (fit < others.size() && total + others[fit].size() <= n_ctx) total += others[fit++].size();
        others.resize(fit);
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
        std::vector<std::string> texts;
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
