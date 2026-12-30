#include "jpconv_loop_adapter.h"

#include <algorithm>
#include <cstring>
#include <mutex>

struct jpconv_loop_engine {
    kkc_loop_model *model = nullptr;
    // Dedicated sessions for final ([4,4,4]) and prefix ([2,2,2]) so neither evicts the other's prompt KV cache!
    kkc_loop_session *session = nullptr;
    kkc_loop_session *prefix_session = nullptr;
    jpconv_loop_params params{};
    std::mutex mu;
};

extern "C" {

jpconv_loop_params jpconv_loop_default_params(void) {
    jpconv_loop_params p{};
    p.n_threads = 4;
    p.max_ctx = 512;
    p.use_mmap = 1;
    p.fp16_kv = 1;
    // Ultra-fast 2-bit loop for incremental prefix typing; full 4-bit for final conversion
    p.prefix_bits[0] = 2; p.prefix_bits[1] = 2; p.prefix_bits[2] = 2;
    p.n_prefix_bits = 3;
    p.final_bits[0] = 4; p.final_bits[1] = 4; p.final_bits[2] = 4;
    p.n_final_bits = 3;
    p.omit_empty_lctx = 0;
    return p;
}

static jpconv_loop_engine *wrap_loaded_model(kkc_loop_model *m, const jpconv_loop_params &cfg) {
    if (!m) return nullptr;
    const int ctx = cfg.max_ctx > 0 ? cfg.max_ctx : 512;
    kkc_loop_session *s = kkc_loop_session_create_ex(m, ctx, cfg.fp16_kv);
    kkc_loop_session *ps = kkc_loop_session_create_ex(m, ctx, cfg.fp16_kv);
    if (!s || !ps) {
        kkc_loop_session_free(s);
        kkc_loop_session_free(ps);
        kkc_loop_model_free(m);
        return nullptr;
    }
    auto *eng = new jpconv_loop_engine();
    eng->model = m;
    eng->session = s;
    eng->prefix_session = ps;
    eng->params = cfg;
    return eng;
}

jpconv_loop_engine *jpconv_loop_load(const char *kkcl_path, const jpconv_loop_params *params) {
    jpconv_loop_params cfg = params ? *params : jpconv_loop_default_params();
    kkc_loop_model_params mp = kkc_loop_model_default_params();
    mp.n_threads = cfg.n_threads > 0 ? cfg.n_threads : 4;
    mp.use_mmap = cfg.use_mmap;
    return wrap_loaded_model(kkc_loop_model_load(kkcl_path, &mp), cfg);
}

jpconv_loop_engine *jpconv_loop_load_fd(int fd, int64_t offset, int64_t length, const jpconv_loop_params *params) {
    jpconv_loop_params cfg = params ? *params : jpconv_loop_default_params();
    kkc_loop_model_params mp = kkc_loop_model_default_params();
    mp.n_threads = cfg.n_threads > 0 ? cfg.n_threads : 4;
    mp.use_mmap = cfg.use_mmap;
    return wrap_loaded_model(kkc_loop_model_load_fd(fd, offset, length, &mp), cfg);
}

void jpconv_loop_free(jpconv_loop_engine *engine) {
    if (!engine) return;
    kkc_loop_cancel(engine->model);
    {
        std::lock_guard<std::mutex> lk(engine->mu);
        kkc_loop_session_free(engine->prefix_session);
        kkc_loop_session_free(engine->session);
        kkc_loop_model_free(engine->model);
    }
    delete engine;
}

void jpconv_loop_cancel(jpconv_loop_engine *engine) {
    if (engine && engine->model) kkc_loop_cancel(engine->model);
}

void jpconv_loop_reset_context(jpconv_loop_engine *engine) {
    if (!engine) return;
    std::lock_guard<std::mutex> lk(engine->mu);
    kkc_loop_session_reset(engine->session);
    kkc_loop_session_reset(engine->prefix_session);
}

static void fill_request_bits(const jpconv_loop_engine *engine, int is_prefix, kkc_loop_request &req) {
    if (is_prefix && engine->params.n_prefix_bits > 0) {
        req.n_step_bits = std::min(8, engine->params.n_prefix_bits);
        std::memcpy(req.step_bits, engine->params.prefix_bits, static_cast<size_t>(req.n_step_bits) * sizeof(int));
    } else if (!is_prefix && engine->params.n_final_bits > 0) {
        req.n_step_bits = std::min(8, engine->params.n_final_bits);
        std::memcpy(req.step_bits, engine->params.final_bits, static_cast<size_t>(req.n_step_bits) * sizeof(int));
    }
}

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
                         kkc_loop_timing *timing_out) {
    if (!engine || !reading) return KKC_LOOP_ERR_INVALID;
    std::lock_guard<std::mutex> lk(engine->mu);

    kkc_loop_request req{};
    req.left_context = (cond && cond->left_context) ? cond->left_context : "";
    req.right_context = (cond && cond->right_context && *cond->right_context) ? cond->right_context : nullptr;
    req.reading = reading;
    req.hyp = (hyp && *hyp) ? hyp : nullptr;
    req.entries = entries;
    req.n_entries = n_entries;
    req.soft_chars = soft_chars;
    req.n_soft_chars = n_soft_chars;
    req.is_prefix = is_prefix ? 1 : 0;
    req.reuse_prefix_kv = 1;
    req.reuse_kv_across_bits = 0;
    req.allow_unprompted_punct = 0;
    req.filter_entries_by_reading = 1;
    req.omit_empty_lctx = engine->params.omit_empty_lctx ? 1 : 0;
    fill_request_bits(engine, is_prefix, req);

    kkc_loop_decode_params dp = kkc_loop_decode_default_params();
    dp.beam_size = beam_size > 0 ? beam_size : 1;
    dp.max_tokens = max_tokens > 0 ? max_tokens : 64;
    dp.n_best = max_candidates > 0 ? max_candidates : 1;

    kkc_loop_session *sess = is_prefix ? engine->prefix_session : engine->session;
    return kkc_loop_convert(sess, &req, &dp, out, out_size, scores, max_candidates, timing_out);
}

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
                       kkc_loop_refine_timing *timing_out) {
    if (!engine || !reading) return KKC_LOOP_ERR_INVALID;
    std::lock_guard<std::mutex> lk(engine->mu);

    kkc_loop_request req{};
    req.left_context = (cond && cond->left_context) ? cond->left_context : "";
    req.right_context = (cond && cond->right_context && *cond->right_context) ? cond->right_context : nullptr;
    req.reading = reading;
    req.hyp = (hyp && *hyp) ? hyp : nullptr;
    req.entries = entries;
    req.n_entries = n_entries;
    req.soft_chars = soft_chars;
    req.n_soft_chars = n_soft_chars;
    req.is_prefix = is_prefix ? 1 : 0;
    req.reuse_prefix_kv = 1;
    req.reuse_kv_across_bits = 0;
    req.allow_unprompted_punct = 0;
    req.filter_entries_by_reading = 1;
    req.omit_empty_lctx = engine->params.omit_empty_lctx ? 1 : 0;
    fill_request_bits(engine, is_prefix, req);

    kkc_loop_refine_params rp = kkc_loop_refine_default_params();
    rp.max_tokens = max_tokens > 0 ? max_tokens : 64;
    rp.n_alternatives = std::max(0, n_alternatives);
    rp.self_draft_when_empty = 0;
    rp.score_extra_drafts = 1;

    // Single-session direct verify (DICT_LITE / PREV_LITE): fastest and keeps KV caches isolated!
    kkc_loop_session *sess = is_prefix ? engine->prefix_session : engine->session;
    return kkc_loop_refine(sess, nullptr, &req, drafts, n_drafts, &rp,
                           out, out_size, scores, max_candidates, timing_out);
}

int jpconv_loop_score(jpconv_loop_engine *engine,
                      const jpconv_conditions *cond,
                      const char *reading,
                      const char *hyp,
                      const kkc_loop_entry *entries, int n_entries,
                      const char *const *candidates, int n_candidates,
                      float *scores) {
    if (!engine || !reading) return KKC_LOOP_ERR_INVALID;
    std::lock_guard<std::mutex> lk(engine->mu);

    kkc_loop_request req{};
    req.left_context = (cond && cond->left_context) ? cond->left_context : "";
    req.right_context = (cond && cond->right_context && *cond->right_context) ? cond->right_context : nullptr;
    req.reading = reading;
    req.hyp = (hyp && *hyp) ? hyp : nullptr;
    req.entries = entries;
    req.n_entries = n_entries;
    req.is_prefix = 0;
    req.reuse_prefix_kv = 1;
    req.filter_entries_by_reading = 1;
    req.omit_empty_lctx = engine->params.omit_empty_lctx ? 1 : 0;
    fill_request_bits(engine, 0, req);
    return kkc_loop_score(engine->session, &req, candidates, n_candidates, scores);
}

}  // extern "C"
