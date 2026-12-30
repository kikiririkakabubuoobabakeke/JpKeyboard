/*
 * jpconv_loop_adapter: Drop-in C adapter bridging JpKeyboard's jpconv-style
 * conversion workflow (incremental typing -> final rerank) to the kkc_loop engine.
 *
 * Keeps a persistent kkc_loop_session so consecutive keystrokes automatically
 * reuse the prompt KV cache up to <in> and switch MatQuant precision on the fly:
 *   - Incremental / typing mode : prefix token (<reserved_2>) + [2,2,2] or [3,2,4]
 *   - Final / commit mode       : final token (<reserved_3>)  + [4,4,4] or [3,2,4]
 */
#ifndef JPCONV_LOOP_ADAPTER_H
#define JPCONV_LOOP_ADAPTER_H

#include "jpconv.h"
#include "kkc_loop.h"

#ifdef __cplusplus
extern "C" {
#endif

typedef struct jpconv_loop_engine jpconv_loop_engine;

typedef struct {
    int n_threads;
    int max_ctx;
    int use_mmap;
    int fp16_kv;        /* 1 = store KV cache in FP16 (halves RAM, default on Android), 0 = FP32 */
    int prefix_bits[8];
    int n_prefix_bits;
    int final_bits[8];
    int n_final_bits;
    int omit_empty_lctx; /* 1 = omit <lctx> when left_context is empty (v5 standalone); 0 = always emit (v3/v4) */
} jpconv_loop_params;

jpconv_loop_params jpconv_loop_default_params(void);

jpconv_loop_engine *jpconv_loop_load(const char *kkcl_path, const jpconv_loop_params *params);
jpconv_loop_engine *jpconv_loop_load_fd(int fd, int64_t offset, int64_t length, const jpconv_loop_params *params);
void jpconv_loop_free(jpconv_loop_engine *engine);
void jpconv_loop_cancel(jpconv_loop_engine *engine);
void jpconv_loop_reset_context(jpconv_loop_engine *engine);

/* Convert using jpconv_conditions + optional <hyp>, user entries & soft keystroke noise */
int jpconv_loop_generate(jpconv_loop_engine *engine,
                         const jpconv_conditions *cond,
                         const char *reading,
                         const char *hyp,
                         const kkc_loop_entry *entries, int n_entries,
                         const kkc_loop_soft_char *soft_chars, int n_soft_chars,
                         int is_prefix,
                         int beam_size,
                         int max_tokens,
                         char *out, int out_size,
                         float *scores, int max_candidates,
                         kkc_loop_timing *timing_out);

/* Score candidate strings using final precision schedule (reuses prompt KV up to <out>) */
int jpconv_loop_score(jpconv_loop_engine *engine,
                      const jpconv_conditions *cond,
                      const char *reading,
                      const char *hyp,
                      const kkc_loop_entry *entries, int n_entries,
                      const char *const *candidates, int n_candidates,
                      float *scores);

/*
 * Zenz-style speculative draft-and-verify conversion (DICT_LITE / PREV_LITE) with v3 <hyp> coordination:
 * Verifies `drafts[0]` in a single batched pass at final (or prefix) precision,
 * directly finishes any tail with the same session (preserving KV cache),
 * extracts & scores ambiguous runner-up branches (`n_alternatives`), and shared-KV scores `drafts[1..]`.
 */
int jpconv_loop_refine(jpconv_loop_engine *engine,
                       const jpconv_conditions *cond,
                       const char *reading,
                       const char *hyp,
                       const kkc_loop_entry *entries, int n_entries,
                       const kkc_loop_soft_char *soft_chars, int n_soft_chars,
                       const char *const *drafts, int n_drafts,
                       int is_prefix,
                       int n_alternatives,
                       int max_tokens,
                       char *out, int out_size,
                       float *scores, int max_candidates,
                       kkc_loop_refine_timing *timing_out);

#ifdef __cplusplus
}
#endif

#endif /* JPCONV_LOOP_ADAPTER_H */
