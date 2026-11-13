#include "engine.h"

#include <algorithm>
#include <cstring>
#include <map>
#include <optional>

#include "../common/live_text.h"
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
constexpr int kDictionaryListed = 32;      // 候補の後ろに並べる辞書の候補の数の上限
constexpr float kDictionaryListedMargin = 8;
// 最初の文節に出す辞書の候補の数。選び始めたときに small が文脈つきで並べ直すので、多くても上に合わない語は並ばない
constexpr int kClauseCandidates = 24;
constexpr int kClauseModelCandidates = 6;  // 文節に当たる部分を求める、文全体の候補の数（上位から）
constexpr float kDictionaryWeight = 0.05f;
constexpr float kUserWordBonus = 2;
constexpr float kDropMargin = 10;          // 先頭の候補との対数確率の差がこれより大きい候補は捨てる
// 並べ直しで辞書から足す候補に許す、いちばんよい候補との点数（対数確率）の差。これより低いものは崩れた候補が多い
constexpr float kRankAddMargin = 6;
constexpr size_t kRankMax = 3 * kSeqMax;   // 並べ直しで採点する候補の数の上限（推論3回ぶん）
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

void Engine::live_clause(const ConvertRequest &request, const std::vector<std::wstring> &kept, ConvertResult &result) {
    if (request.clause_of.empty() || !dict_) return;
    const std::string reading = to_utf8(request.reading);
    const bool same = request.clause_of == request.reading;
    // 切れ目は、仮表示のもとになる候補を辞書の語の並びとして読んで決める。辞書だけで変換したときの切れ目を使うと、
    // 表示している語の途中で切れることがある（表示が「今日歯医者に行く」なのに切れ目が「きょうは」）。
    // 語の並びとして読めないとき（辞書にない語を含む）だけ、辞書だけの切れ目を使う
    const std::optional<std::wstring> shown = same ? shown_candidate(kept, request.reading) : std::nullopt;
    int end = -1;
    if (shown) {
        int aligned = 0;
        const int e = jpconv_dict_first_clause_end_of(dict_, reading.c_str(), to_utf8(*shown).c_str(), &aligned);
        if (aligned && e >= 0) end = e;
    }
    if (end < 0) end = jpconv_dict_first_clause_end(dict_, to_utf8(request.clause_of).c_str());
    // 読み全体より短いときだけ
    if (end <= 0 || static_cast<size_t>(end) >= request.clause_of.size()) return;
    result.clause_reading = request.clause_of.substr(0, static_cast<size_t>(end));
    const std::vector<std::wstring> from_dict = dict_convert(result.clause_reading, kClauseCandidates, nullptr);
    result.clause_candidates = from_dict;
    // 文節の切れ目を求めた読みと変換した読みが違うときは、位置が合わないので辞書の候補だけにする
    if (!same || kept.empty()) return;

    // 文全体の候補の上位について、最初の文節に当たる部分を辞書で対応付ける。仮表示のもとになる候補は必ず含める
    std::vector<std::wstring> top = kept;
    if (shown) top.insert(top.begin(), *shown);
    top = take(distinct(top), kClauseModelCandidates);
    std::vector<std::string> storage;
    for (const auto &t : top) storage.push_back(to_utf8(t));
    std::vector<const char *> ptrs;
    for (const auto &t : storage) ptrs.push_back(t.c_str());
    std::vector<int> offsets(top.size(), -1);
    if (jpconv_dict_align_prefix(dict_, reading.c_str(), end, ptrs.data(), static_cast<int>(ptrs.size()), offsets.data()) < 0) {
        return;
    }
    std::map<std::wstring, std::wstring> surfaces;
    for (size_t i = 0; i < top.size(); ++i) {
        if (offsets[i] <= 0 || static_cast<size_t>(offsets[i]) > storage[i].size()) continue;
        surfaces[top[i]] = from_utf8(storage[i].substr(0, static_cast<size_t>(offsets[i])));
    }
    if (surfaces.empty()) return;
    result.clause_candidates = clause_candidates_of(result.candidates, request.reading, surfaces, from_dict);
    if (const auto tail = tail_after_clause(result.candidates, request.reading, surfaces, result.clause_reading)) {
        result.clause_tail = tail->first;
        result.clause_tail_reading = tail->second;
    }
}

// 文節の候補は辞書だけで作るので、辞書の順（語の出やすさ）のままだと、文脈に合う語が下のほうに埋もれる
// （「隣の客はよく｜かき｜食う客だ」で「柿」は辞書の14番目。並べ直すと4番目）。
// add_dictionary のときは辞書の候補も足して並べる：確かめ直しでは辞書の上位3件しか small に見せておらず、残りは
// 辞書の1位から点数が近いものだけを後ろに並べているので、辞書の点数は低いが文脈には合う語
// （「隣の客はよく」のあとの「かき」→「柿」）が候補に入らない
ConvertResult Engine::rank(const ConvertRequest &request, const std::function<bool()> &cancelled) {
    ConvertResult result;
    result.id = request.id;
    result.reading = request.reading;
    result.ranked = true;
    if (!small_ || request.reading.empty() || request.rank.empty()) return result;
    const std::vector<std::wstring> &candidates = request.rank;
    std::vector<std::wstring> pool = candidates;
    if (request.rank_add_dictionary) {
        for (const auto &c : dict_convert(request.reading, kDictionaryListed, nullptr)) {
            if (!contains(pool, c)) pool.push_back(c);
        }
    }
    pool = take(pool, kRankMax);
    const std::string reading = to_utf8(request.reading);
    Conditions cond(request);
    std::vector<float> scores(pool.size(), 0);
    // 1回の推論でまとめて採点できるのは kSeqMax 個まで。何回かに分けて採点する
    for (size_t start = 0; start < pool.size(); start += kSeqMax) {
        const size_t n = std::min(static_cast<size_t>(kSeqMax), pool.size() - start);
        std::vector<std::string> storage;
        for (size_t i = 0; i < n; ++i) storage.push_back(to_utf8(pool[start + i]));
        std::vector<const char *> ptrs;
        for (const auto &t : storage) ptrs.push_back(t.c_str());
        if (jpconv_score(small_, &cond.c, reading.c_str(), ptrs.data(), static_cast<int>(n), scores.data() + start) != 0 ||
            cancelled()) {
            return result;
        }
    }
    const float best = *std::max_element(scores.begin(), scores.end());
    std::vector<size_t> order;
    for (size_t i = 0; i < pool.size(); ++i) {
        // 足した候補のうち、いちばんよい候補から点数が離れたもの（崩れた候補）は出さない
        if (i < candidates.size() || scores[i] >= best - kRankAddMargin) order.push_back(i);
    }
    std::stable_sort(order.begin(), order.end(), [&](size_t a, size_t b) { return scores[a] > scores[b]; });
    for (const size_t i : order) result.candidates.push_back(pool[i]);
    for (size_t i = kRankMax; i < candidates.size(); ++i) result.candidates.push_back(candidates[i]);
    return result;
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
    auto remember = [&](const ConvertResult &r) {
        std::lock_guard<std::mutex> lock(cache_mutex_);
        cache_.emplace_front(key, r);
        cache_index_[key] = cache_.begin();
        if (cache_.size() > kCacheSize) {
            cache_index_.erase(cache_.back().first);
            cache_.pop_back();
        }
    };
    if (!request.rank.empty()) {
        result = rank(request, cancelled);
        if (!result.candidates.empty()) remember(result);
        return result;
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

    // 下書き。返すのは確かめ直したあとの結果だけなので、辞書があればモデルでは書かず、辞書の候補を下書きにする。
    // 下書きは確かめ直しを速くするためのもので、1位は確かめ役が決めるので、ほとんど変わらない
    // （Mac で xsmall の下書きと比べて、1位の正解は AJIMEE-Bench 172 → 172 / 200、1回の変換は 112 → 72ms）
    std::vector<char> buf(16 * 1024);
    const bool draft_from_dict = !all_from_dict.empty();
    std::vector<std::wstring> drafts_model;
    if (!draft_from_dict) {
        std::vector<float> scores(kMaxCandidates);
        jpconv_generate_params gp{kBranches, 1, max_tokens};
        const int gn = jpconv_generate(xsmall_, &cond.c, reading.c_str(), &gp, buf.data(), static_cast<int>(buf.size()),
                                       scores.data(), kMaxCandidates);
        if (cancelled()) return result;
        if (gn > 0) {
            const auto raw = parse(buf, gn);
            const float best = *std::max_element(scores.begin(), scores.begin() + gn);
            // 先頭よりはるかに確率の低い候補（崩れた文字列になりやすい）は出さない
            for (int i = 0; i < gn; ++i) if (scores[i] >= best - kDropMargin) drafts_model.push_back(raw[i]);
        }
    }
    const std::vector<std::wstring> cands = !drafts_model.empty() ? drafts_model
                                          : !listed_dict.empty() ? listed_dict
                                          : std::vector<std::wstring>{request.reading};

    // 確かめ直し（small）。辞書の候補は上位だけを見せる
    const std::vector<std::wstring> from_dict = take(all_from_dict, kDictionaryCandidates);
    const std::vector<std::wstring> drafts = draft_from_dict ? from_dict : drafts_model;
    std::vector<std::string> storage;
    for (const auto &d : drafts) storage.push_back(to_utf8(d));
    std::vector<const char *> ptrs;
    for (const auto &d : storage) ptrs.push_back(d.c_str());
    jpconv_refine_params rp{max_tokens, 0, kAlternatives, 0, from_dict.empty() ? nullptr : dict_,
                            dict_ ? kDictionaryWeight : 0.0f, kUserWordBonus};
    std::vector<float> refined_scores(kMaxCandidates, 0);
    // 下書きが0件でも確かめ直す（1文字の助詞などは xsmall が終端を出さず、候補が出ないことがある）
    const int rn = jpconv_refine(xsmall_, small_, &cond.c, reading.c_str(), ptrs.empty() ? nullptr : ptrs.data(),
                                 static_cast<int>(ptrs.size()), &rp, buf.data(), static_cast<int>(buf.size()),
                                 refined_scores.data(), kMaxCandidates);
    if (cancelled()) return result;
    const std::vector<std::wstring> refined = rn > 0 ? parse(buf, rn) : std::vector<std::wstring>{};
    std::vector<std::wstring> kept;
    for (size_t i = 0; i < refined.size(); ++i) {
        if (refined_scores[i] >= refined_scores[0] - kDropMargin) kept.push_back(refined[i]);
    }
    if (kept.empty()) kept = cands;

    // 打ち間違いは直さない。Android 版が直すのは、画面のキーボードで隣のキーを押したもの（押した位置から決める）だけ。
    // 濁点などの付け忘れの表（jpconv_dict_correct_reading）は、かなを直接打つ入力で起きる打ち間違いのためのもので、
    // ローマ字入力では起きず、打ち間違いのない入力の正解を減らすだけだった（AJIMEE-Bench で 174 → 170問）

    // 同じ読みの語を選べるよう、辞書の候補の残りを後ろに並べる
    result.candidates = distinct(concat({kept, listed_dict}));
    // 最初の文節の切れ目と候補は、確かめ直した候補（確率の高い順）から決める
    live_clause(request, kept, result);
    remember(result);
    return result;
}

}  // namespace jpkbd
