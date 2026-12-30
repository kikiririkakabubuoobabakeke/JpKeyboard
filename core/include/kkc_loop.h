/*
 * kkc_loop: CPU inference engine for the Looped Transformer Japanese KKC model.
 *
 * Pure C ABI matching jpconv.h conventions (UTF-8 strings, opaque handles,
 * thread-safe cancellation) so Android (JNI), Windows (TSF), macOS (Swift),
 * and Linux CLI tools share the exact same runtime.
 *
 * Supported model features:
 *   - Looped Transformer (prelude / recur * T / coda, block or immediate)
 *   - Canon AC (4-tap causal depthwise conv before Attention & FFN)
 *   - StepEmb (loop_step_emb + per-iteration iter_norm1 / iter_norm2 deltas)
 *   - AttnRes (Kimi-style attention-weighted residual pooling)
 *   - 2-layer / 2-region Engram (Hash-only and Exact+Hash hybrid, mmap ng_table)
 *   - Soft keystroke inputs (top-3 alt_ids / alt_w + entropy bucket embedding)
 *   - User dictionary entry slots (<ent> ⟨E1⟩.. <yomi> <sub> <ex> <cls>)
 *   - Prefix/final mode token (<reserved_2> / <reserved_3>) + KV-cache prefix reuse
 *   - Mixed-precision + MatQuant nested 4-bit bit-planes (runtime [4,4,4], [3,2,4], [2,2,2])
 */
#ifndef KKC_LOOP_H
#define KKC_LOOP_H

#include <stddef.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

typedef struct kkc_loop_model kkc_loop_model;
typedef struct kkc_loop_session kkc_loop_session;

/* Return codes */
#define KKC_LOOP_OK            0
#define KKC_LOOP_ERR_INVALID  -1
#define KKC_LOOP_ERR_RUNTIME  -2
#define KKC_LOOP_CANCELLED    -3
#define KKC_LOOP_ERR_BUFFER   -4

/* Segment IDs matching kkcexp/data/examples.py */
#define KKC_SEG_HEAD  0
#define KKC_SEG_LCTX  1
#define KKC_SEG_HYP   2
#define KKC_SEG_IN    3
#define KKC_SEG_OUT   4

typedef struct {
    int n_threads;   /* <= 0 defaults to 4 */
    int use_mmap;    /* 1 = mmap file (default when struct is zero-init via default helper), 0 = read into RAM */
} kkc_loop_model_params;

/* User dictionary entry (<ent> slot surface <yomi> reading [<sub> ...] [<ex> ...] [<cls:...>]) */
typedef struct {
    const char *surface;        /* UTF-8 surface string (required) */
    const char *reading;        /* UTF-8 reading string (required, hiragana/katakana) */
    const char *cls;            /* Optional class name (e.g. "人名", "製品", "その他"), NULL/empty to omit */
    int slot;                   /* 0..15 corresponding to ⟨E1⟩..⟨E16⟩ */
    const char *const *subs;    /* Optional substitute words array */
    int n_subs;                 /* Number of substitute words */
    const char *example;        /* Optional usage example sentence, NULL/empty to omit */
} kkc_loop_entry;

/* Soft keystroke alternative distribution at one character position in `reading` */
typedef struct {
    int char_pos;               /* 0-based Unicode codepoint index inside `reading` */
    const char *chars[3];       /* Up to 3 candidate single characters (UTF-8) */
    float weights[3];           /* Positive weights (will be normalized) */
    int n_cands;                /* 1..3 */
} kkc_loop_soft_char;

/* High-level conversion request */
typedef struct {
    const char *left_context;           /* Optional left context UTF-8 string */
    const char *right_context;          /* Optional right context UTF-8 string (v4 <reserved_4>; omitted when NULL/empty) */
    const char *reading;                /* Input reading UTF-8 string (hiragana/katakana) */
    const char *hyp;                    /* Optional first-pass hypothesis UTF-8 string */
    const kkc_loop_entry *entries;      /* Optional user dictionary entries */
    int n_entries;
    const kkc_loop_soft_char *soft_chars; /* Optional soft keystroke noise map */
    int n_soft_chars;
    int is_prefix;                      /* 1 = incomplete prefix (<reserved_2>), 0 = final (<reserved_3>) */
    int step_bits[8];                   /* MatQuant loop bit schedule per iteration (e.g. {4,4,4}, {3,2,4}, {2,2,2}) */
    int n_step_bits;                    /* 0 = use model default [4,4,...] */
    int reuse_prefix_kv;                /* 1 = reuse cached prompt KV prefix when compatible */
    int reuse_kv_across_bits;           /* 0 = require matching step_bits to reuse KV; 1 = reuse even across bits */
    int allow_unprompted_punct;         /* 0 = suppress 、。！？!? absent from reading (default); 1 = allow */
    int filter_entries_by_reading;      /* 0 = pass all entries verbatim (default); 1 = filter to reading match */
    int omit_empty_lctx;                /* 0 = always emit <lctx> (v3/v4 default); 1 = omit <lctx> when left_context is empty (v5 standalone) */
} kkc_loop_request;

typedef struct {
    int beam_size;      /* 1 = greedy, >1 = beam search (up to 16) */
    int max_tokens;     /* <= 0 defaults to 64 */
    int n_best;         /* <= 0 defaults to beam_size */
} kkc_loop_decode_params;

typedef struct {
    double prefill_ms;
    double decode_ms;
    double total_ms;
    int prompt_tokens;
    int reused_tokens;
    int generated_tokens;
} kkc_loop_timing;

/* Speculative draft-and-verify parameters (mirroring jpconv_refine) */
typedef struct {
    int max_tokens;            /* <= 0 defaults to 64 */
    int max_rounds;            /* <= 0 defaults to 6 */
    int n_alternatives;        /* branch alternatives from ambiguous positions (default 4; 0 = greedy top-1 only) */
    float alt_min_ratio;       /* min prob ratio vs argmax to branch (default 0.25f) */
    int draft_step_bits[8];    /* MatQuant bit schedule for internal drafter (default {2,2,2}) */
    int n_draft_step_bits;     /* 0 = default {2,2,2} if MatQuant else same as verifier */
    int self_draft_when_empty; /* 1 = if no drafts passed, generate draft via drafter_session first */
    int score_extra_drafts;    /* 1 = also score drafts[1..n_drafts-1] with verifier (default 1) */
} kkc_loop_refine_params;

typedef struct {
    double draft_ms;
    double verify_ms;
    double alt_ms;
    double total_ms;
    int prompt_tokens;
    int reused_tokens;
    int verify_rounds;
    int verify_tokens_fed;
    int draft_tokens_accepted;
    int total_output_tokens;
} kkc_loop_refine_timing;

/* Helpers for default params */
kkc_loop_model_params kkc_loop_model_default_params(void);
kkc_loop_decode_params kkc_loop_decode_default_params(void);
kkc_loop_refine_params kkc_loop_refine_default_params(void);

/* Model lifecycle */
kkc_loop_model *kkc_loop_model_load(const char *kkcl_path, const kkc_loop_model_params *params);
/*
 * Load model from an open POSIX file descriptor starting at `offset` (bytes) with length `length` (0 = to EOF).
 * Ideal for Android APK uncompressed assets (AssetFileDescriptor) without extracting to disk.
 * Automatically aligns mmap to sysconf(_SC_PAGESIZE) (4 KB and Android 15+ 16 KB pages).
 * Caller retains ownership of `fd` and may close it after this call returns.
 */
kkc_loop_model *kkc_loop_model_load_fd(int fd, int64_t offset, int64_t length, const kkc_loop_model_params *params);
void kkc_loop_model_free(kkc_loop_model *model);
void kkc_loop_cancel(kkc_loop_model *model);

/* Model inspection */
int kkc_loop_model_vocab_size(const kkc_loop_model *model);
int kkc_loop_model_d_model(const kkc_loop_model *model);
int kkc_loop_model_has_matquant(const kkc_loop_model *model);
int kkc_loop_model_has_exact_ngram(const kkc_loop_model *model);
int kkc_loop_model_loop_T(const kkc_loop_model *model);
const char *kkc_loop_model_quant_mode(const kkc_loop_model *model);

/* Session (holds KV cache, Canon/Engram causal histories, and prefix cache) */
kkc_loop_session *kkc_loop_session_create(kkc_loop_model *model, int max_ctx);
/* Create session with explicit KV cache dtype: fp16_kv != 0 halves KV RAM & attention memory bandwidth (ideal for mobile). */
kkc_loop_session *kkc_loop_session_create_ex(kkc_loop_model *model, int max_ctx, int fp16_kv);
void kkc_loop_session_free(kkc_loop_session *session);
void kkc_loop_session_reset(kkc_loop_session *session);
int kkc_loop_session_len(const kkc_loop_session *session);
int kkc_loop_session_truncate(kkc_loop_session *session, int new_len);

/*
 * Low-level incremental forward step (matches KKCModel.forward_step + logits).
 *   alt_ids : [M * 3] int32 token IDs (row-major: m*3 + j)
 *   alt_w   : [M * 3] float weights   (row-major: m*3 + j)
 *   seg     : [M]     int8  segment IDs (KKC_SEG_*)
 *   M       : number of new tokens (>= 1)
 *   step_bits / n_step_bits: optional MatQuant schedule (NULL/0 -> all 4-bit)
 *   logits_out:
 *     - if all_logits == 0: [vocab_size] float32 logits for the LAST token (m = M-1)
 *     - if all_logits != 0: [M * vocab_size] float32 logits for all M tokens
 */
int kkc_loop_forward_step(kkc_loop_session *session,
                          const int32_t *alt_ids,
                          const float *alt_w,
                          const int8_t *seg,
                          int M,
                          const int *step_bits,
                          int n_step_bits,
                          float *logits_out,
                          int all_logits);

/*
 * High-level Japanese Kana-Kanji conversion.
 * Writes NUL-separated UTF-8 candidate strings into `out_buf` ("cand1\0cand2\0..."),
 * corresponding log-probabilities into `scores_out` (optional), and timing into `timing_out` (optional).
 * Returns number of candidates (>= 0) or negative KKC_LOOP_ERR_* code.
 */
int kkc_loop_convert(kkc_loop_session *session,
                     const kkc_loop_request *req,
                     const kkc_loop_decode_params *dec_params,
                     char *out_buf, int out_buf_size,
                     float *scores_out, int max_cands,
                     kkc_loop_timing *timing_out);

/*
 * Score candidate surface strings for a given conversion request (same prompt/prefix cache).
 * Writes total log-probability (including EOS) for each candidate into `scores_out`.
 */
int kkc_loop_score(kkc_loop_session *session,
                   const kkc_loop_request *req,
                   const char *const *candidates, int n_candidates,
                   float *scores_out);

/*
 * Zenz-style speculative draft-and-verify conversion:
 *   1. Uses `drafts[0]` (e.g. dictionary candidate or previous-keystroke output) or internal fast
 *      MatQuant self-drafting (`drafter_session` at [2,2,2]) to propose a full candidate.
 *   2. Verifies all draft tokens in ONE batched forward pass on `verifier_session` (e.g. [4,4,4]),
 *      replacing the first mismatch and rewriting any remaining suffix with the fast drafter.
 *   3. Extracts ambiguous runner-up branches (`alt_min_ratio`, default 0.25) from the verifier pass,
 *      completes them with the fast drafter, and prefix-reuses verifier KV to score them + extra drafts.
 *   4. Returns candidates sorted by exact verifier log-probability (top-1 + rich N-best).
 * `drafter_session` may be NULL (falls back to verifier for tail rewrites/completions).
 */
int kkc_loop_refine(kkc_loop_session *verifier_session,
                    kkc_loop_session *drafter_session,
                    const kkc_loop_request *req,
                    const char *const *drafts, int n_drafts,
                    const kkc_loop_refine_params *params,
                    char *out_buf, int out_buf_size,
                    float *scores_out, int max_cands,
                    kkc_loop_refine_timing *timing_out);

#ifdef __cplusplus
}
#endif

#endif /* KKC_LOOP_H */
