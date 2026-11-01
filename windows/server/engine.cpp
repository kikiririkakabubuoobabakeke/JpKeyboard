#include "engine.h"

#include <algorithm>
#include <cstring>

#include "../common/text.h"
#include "jpconv.h"

namespace jpkbd {

namespace {

// Android 版の ConversionEngine と同じ値
constexpr int kSeqMax = 16;
constexpr int kNCtx = 512;
constexpr int kBranches = 4;
constexpr int kMaxCandidates = 16;
constexpr int kAlternatives = 4;
constexpr int kDictionaryCandidates = 3;   // 確かめ直しに足す、辞書だけで変換した候補の数
constexpr int kDictionaryListed = 24;      // 候補の後ろに並べる辞書の候補の数の上限
constexpr float kDictionaryListedMargin = 8;
constexpr int kClauseCandidates = 12;      // 最初の文節に出す辞書の候補の数
constexpr float kDictionaryWeight = 0.05f;
constexpr float kUserWordBonus = 2;
constexpr float kTypoConfidentMargin = 6;
constexpr float kDropMargin = 10;          // 先頭の候補との対数確率の差がこれより大きい候補は捨てる
constexpr size_t kCacheSize = 64;

std::vector<std::wstring> parse(const std::vector<char> &buf, int n) {
    std::vector<std::wstring> out;
    size_t off = 0;
    for (int i = 0; i < n; ++i) {
        const std::string s(buf.data() + off);
        off += s.size() + 1;
        out.push_back(from_utf8(s));
    }
    return out;
}

std::vector<std::wstring> take(const std::vector<std::wstring> &v, size_t n) {
    return {v.begin(), v.begin() + static_cast<std::ptrdiff_t>(std::min(n, v.size()))};
}

std::vector<std::wstring> drop(const std::vector<std::wstring> &v, size_t n) {
    return {v.begin() + static_cast<std::ptrdiff_t>(std::min(n, v.size())), v.end()};
}

std::vector<std::wstring> concat(std::initializer_list<std::vector<std::wstring>> parts) {
    std::vector<std::wstring> out;
    for (const auto &p : parts) out.insert(out.end(), p.begin(), p.end());
    return out;
}

std::string cache_key(const ConvertRequest &r) {
    ConvertRequest k = r;
    k.id = 0;
    k.immediate = false;
    return encode(k);
}

struct Conditions {
    std::string left, right;
    jpconv_conditions c{};
    Conditions(const ConvertRequest &r) : left(to_utf8(r.left)), right(to_utf8(r.right)) {
        c.profile = "";
        c.left_context = left.c_str();
        c.right_context = right.c_str();
        c.topic = "";
        c.style = "";
        c.preference = "";
    }
};

}  // namespace

Engine::~Engine() {
    if (xsmall_) jpconv_model_free(xsmall_);
    if (small_) jpconv_model_free(small_);
    if (dict_) jpconv_dict_free(dict_);
}

bool Engine::load(const std::string &models_dir, int threads, std::string &error) {
    jpconv_model_params params{threads, kSeqMax, kNCtx, 0, 0};
    const std::string xs = models_dir + "/zenz-v3.2-xsmall-Q5_K_M.gguf";
    const std::string sm = models_dir + "/zenz-v3.2-small-Q5_K_M.gguf";
    xsmall_ = jpconv_model_load(xs.c_str(), &params);
    if (!xsmall_) { error = "failed to load " + xs; return false; }
    small_ = jpconv_model_load(sm.c_str(), &params);
    if (!small_) { error = "failed to load " + sm; return false; }
    // 辞書はなくても変換できる
    dict_ = jpconv_dict_load((models_dir + "/azookey-dict.jpdict").c_str());
    return true;
}

void Engine::cancel() {
    if (xsmall_) jpconv_cancel(xsmall_);
    if (small_) jpconv_cancel(small_);
}

std::vector<std::wstring> Engine::dict_convert(const std::wstring &reading, int max, std::vector<float> *scores) {
    if (!dict_ || reading.empty()) return {};
    std::vector<char> buf(16 * 1024);
    std::vector<float> s(static_cast<size_t>(max));
    const int n = jpconv_dict_convert(dict_, to_utf8(reading).c_str(), buf.data(), static_cast<int>(buf.size()), s.data(), max);
    if (n <= 0) return {};
    if (scores) *scores = std::vector<float>(s.begin(), s.begin() + n);
    return parse(buf, n);
}

ConvertResult Engine::convert(const ConvertRequest &request, const std::function<bool()> &cancelled) {
    ConvertResult result;
    result.id = request.id;
    result.reading = request.reading;
    const std::string key = cache_key(request);
    {
        std::lock_guard<std::mutex> lock(cache_mutex_);
        const auto it = cache_index_.find(key);
        if (it != cache_index_.end()) {
            cache_.splice(cache_.begin(), cache_, it->second);
            ConvertResult cached = it->second->second;
            cached.id = request.id;
            return cached;
        }
    }
    if (request.reading.empty() || !xsmall_ || !small_) return result;
    const std::string reading = to_utf8(request.reading);
    const int max_tokens = std::min(static_cast<int>(request.reading.size()) * 2 + 8, 64);
    Conditions cond(request);

    // 辞書の候補（辞書の点数の高い順）。下書きにも、候補の後ろに並べるのにも使う
    std::vector<float> dict_scores;
    const std::vector<std::wstring> all_from_dict = dict_convert(request.reading, kDictionaryListed, &dict_scores);
    std::vector<std::wstring> listed_dict;
    for (size_t i = 0; i < all_from_dict.size(); ++i) {
        // 辞書の1位から点数が離れたものは、文字の区切りを誤った崩れた候補が多いので出さない
        if (dict_scores[i] >= dict_scores[0] - kDictionaryListedMargin) listed_dict.push_back(all_from_dict[i]);
    }

    // 最初の文節（読み全体より短いときだけ）と、その読みの辞書の候補
    if (!request.clause_of.empty() && dict_) {
        const int end = jpconv_dict_first_clause_end(dict_, to_utf8(request.clause_of).c_str());
        if (end > 0 && static_cast<size_t>(end) < request.clause_of.size()) {
            result.clause_reading = request.clause_of.substr(0, static_cast<size_t>(end));
            result.clause_candidates = dict_convert(result.clause_reading, kClauseCandidates, nullptr);
        }
    }

    // 下書き（xsmall）
    std::vector<char> buf(16 * 1024);
    std::vector<float> scores(kMaxCandidates);
    jpconv_generate_params gp{kBranches, 1, max_tokens};
    const int gn = jpconv_generate(xsmall_, &cond.c, reading.c_str(), &gp, buf.data(), static_cast<int>(buf.size()),
                                   scores.data(), kMaxCandidates);
    if (cancelled()) return result;
    std::vector<std::wstring> drafts_model;
    if (gn > 0) {
        const auto raw = parse(buf, gn);
        const float best = *std::max_element(scores.begin(), scores.begin() + gn);
        // 先頭よりはるかに確率の低い候補（崩れた文字列になりやすい）は出さない
        for (int i = 0; i < gn; ++i) if (scores[i] >= best - kDropMargin) drafts_model.push_back(raw[i]);
    }
    std::vector<std::wstring> cands = !drafts_model.empty() ? drafts_model
                                    : !listed_dict.empty() ? listed_dict
                                    : std::vector<std::wstring>{request.reading};

    // 確かめ直し（small）。辞書の候補は上位だけ、下書きの1位のすぐ後ろに入れる
    const std::vector<std::wstring> from_dict = take(all_from_dict, kDictionaryCandidates);
    const std::vector<std::wstring> drafts = distinct(concat({take(cands, 1), from_dict, drop(cands, 1)}));
    auto refine = [&](const std::string &rd, const std::vector<std::wstring> &ds, std::vector<float> &out_scores) {
        std::vector<std::string> storage;
        for (const auto &d : ds) storage.push_back(to_utf8(d));
        std::vector<const char *> ptrs;
        for (const auto &s : storage) ptrs.push_back(s.c_str());
        jpconv_refine_params rp{max_tokens, 0, kAlternatives, 0, dict_, dict_ ? kDictionaryWeight : 0.0f, kUserWordBonus};
        out_scores.assign(kMaxCandidates, 0);
        const int n = jpconv_refine(xsmall_, small_, &cond.c, rd.c_str(), ptrs.data(), static_cast<int>(ptrs.size()), &rp,
                                    buf.data(), static_cast<int>(buf.size()), out_scores.data(), kMaxCandidates);
        return n > 0 ? parse(buf, n) : std::vector<std::wstring>{};
    };
    std::vector<float> refined_scores;
    const std::vector<std::wstring> refined = refine(reading, drafts, refined_scores);
    if (cancelled()) return result;
    std::vector<std::wstring> kept;
    for (size_t i = 0; i < refined.size(); ++i) {
        if (refined_scores[i] >= refined_scores[0] - kDropMargin) kept.push_back(refined[i]);
    }
    if (kept.empty()) kept = cands;

    // 打ち間違い（濁点・半濁点・小書きの付け忘れ）を直した読みのほうがよければ、その変換も足す
    if (dict_) {
        char fixed[2048];
        float margin = 0;
        if (jpconv_dict_correct_reading(dict_, reading.c_str(), fixed, sizeof(fixed), &margin) == 1) {
            const std::vector<std::wstring> typo_drafts = dict_convert(from_utf8(fixed), kDictionaryCandidates, nullptr);
            std::vector<float> typo_scores;
            const std::vector<std::wstring> corrected = refine(fixed, typo_drafts, typo_scores);
            if (cancelled()) return result;
            if (!corrected.empty()) {
                // 直す根拠が強ければ1位に、弱ければ2番目に入れる
                const std::vector<std::wstring> head = margin >= kTypoConfidentMargin
                                                           ? take(corrected, 1)
                                                           : concat({take(kept, 1), take(corrected, 1)});
                kept = distinct(concat({head, kept, take(drop(corrected, 1), 2)}));
            }
        }
    }
    // 同じ読みの語を選べるよう、辞書の候補の残りを後ろに並べる
    result.candidates = distinct(concat({kept, listed_dict}));

    std::lock_guard<std::mutex> lock(cache_mutex_);
    cache_.emplace_front(key, result);
    cache_index_[key] = cache_.begin();
    if (cache_.size() > kCacheSize) {
        cache_index_.erase(cache_.back().first);
        cache_.pop_back();
    }
    return result;
}

}  // namespace jpkbd
