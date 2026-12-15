#include "engine.h"

#include <algorithm>
#include <cmath>
#include <cstring>
#include <fstream>
#include <map>
#include <optional>
#include <sstream>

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
// 打ち間違いを直した候補を1位に出すのに必要な、確かめ役の点数（対数確率）の差：直した読みの1位 − 打ったままの読みの1位
// （Android 版の TYPO_MODEL_GAIN と同じ）
constexpr float kTypoModelGain = 0;
constexpr size_t kEnglishSuggestions = 5;  // 英単語の予測の数（Android 版と同じ）
constexpr auto kConfigCheckInterval = std::chrono::seconds(1);

const char kXsmallFile[] = "zenz-v3.2-xsmall-Q5_K_M.gguf";
const char kSmallFile[] = "zenz-v3.2-small-Q5_K_M.gguf";

bool has_ascii_letter(const std::wstring &s) {
    return std::any_of(s.begin(), s.end(), [](wchar_t c) { return c >= L'a' && c <= L'z'; });
}

// 変換の辞書に入れる読みか（ひらがなと「ー」だけ。数字などの読みは、候補の先頭に出すだけ）
bool hiragana_reading(const std::wstring &s) {
    return !s.empty() && std::all_of(s.begin(), s.end(), [](wchar_t c) { return (c >= L'ぁ' && c <= L'ゖ') || c == L'ー'; });
}

std::string read_file(const std::filesystem::path &path) {
    std::ifstream in(path, std::ios::binary);
    if (!in) return {};
    std::ostringstream ss;
    ss << in.rdbuf();
    return ss.str();
}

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

bool Engine::load_model(jpconv_model *&slot, const char *file, std::string &error) {
    jpconv_model_params params{threads_, kSeqMax, kNCtx, 0, 0};
    const std::string path = models_dir_ + "/" + file;
    jpconv_model *model = jpconv_model_load(path.c_str(), &params);
    if (!model) {
        error = "failed to load " + path;
        return false;
    }
    std::lock_guard<std::mutex> lock(models_mutex_);
    slot = model;
    return true;
}

bool Engine::load(const std::string &models_dir, int threads, const std::filesystem::path &config_dir, std::string &error) {
    std::lock_guard<std::mutex> run(run_mutex_);
    models_dir_ = models_dir;
    threads_ = threads;
    config_dir_ = config_dir;
    read_config_files();
    last_config_check_ = std::chrono::steady_clock::now();
    if (!load_model(small_, kSmallFile, error)) return false;
    // メモリ節約の構成では xsmall を読み込まない（small が自分で書き直す）
    if (settings_.preset != EnginePreset::Lite && !load_model(xsmall_, kXsmallFile, error)) return false;
    // 辞書はなくても変換できる
    dict_ = jpconv_dict_load((models_dir + "/azookey-dict.jpdict").c_str());
    apply_user_words();
    // 英単語の一覧もなくてよい（予測を出さないだけ）
    english_.load(std::filesystem::u8path(models_dir) / "en-words.txt");
    return true;
}

void Engine::cancel() {
    std::lock_guard<std::mutex> lock(models_mutex_);
    if (xsmall_) jpconv_cancel(xsmall_);
    if (small_) jpconv_cancel(small_);
}

bool Engine::read_config_files() {
    if (config_dir_.empty()) return false;
    namespace fs = std::filesystem;
    std::error_code ec;
    const fs::path settings_file = config_dir_ / "settings.ini";
    if (!fs::exists(settings_file, ec)) {
        // 初めて動いたときは、既定値の設定ファイルを作っておく（書き換えられるように）
        fs::create_directories(config_dir_, ec);
        std::ofstream(settings_file, std::ios::binary) << default_settings_text();
    }
    std::string stamp;
    for (const char *name : {"settings.ini", "words.txt", "words.json"}) {
        const fs::path file = config_dir_ / name;
        const auto time = fs::last_write_time(file, ec);
        const auto size = ec ? 0 : fs::file_size(file, ec);
        stamp += std::string(name) + ":" + (ec ? std::string("-") : std::to_string(static_cast<long long>(time.time_since_epoch().count())) + "/" +
                                                                       std::to_string(static_cast<unsigned long long>(size))) + ";";
    }
    if (stamp == config_stamp_) return false;
    config_stamp_ = stamp;
    settings_ = parse_settings(read_file(settings_file));
    UserWords words = parse_user_words_text(from_utf8(read_file(config_dir_ / "words.txt")));
    for (auto &w : parse_user_words_json(read_file(config_dir_ / "words.json"))) {
        if (std::find(words.begin(), words.end(), w) == words.end()) words.push_back(std::move(w));
    }
    user_words_ = std::move(words);
    return true;
}

void Engine::refresh_config() {
    const auto now = std::chrono::steady_clock::now();
    if (now - last_config_check_ < kConfigCheckInterval) return;
    last_config_check_ = now;
    if (!read_config_files()) return;
    // 構成が変わったら、xsmall を読み込む・外す
    std::string error;
    if (settings_.preset != EnginePreset::Lite && !xsmall_) {
        load_model(xsmall_, kXsmallFile, error);
    } else if (settings_.preset == EnginePreset::Lite && xsmall_) {
        std::lock_guard<std::mutex> lock(models_mutex_);
        jpconv_model_free(xsmall_);
        xsmall_ = nullptr;
    }
    apply_user_words();
    {
        // 設定や登録した語が変わると、同じ要求でも結果が変わる
        std::lock_guard<std::mutex> lock(cache_mutex_);
        cache_.clear();
        cache_index_.clear();
    }
    ++config_version_;
}

void Engine::apply_user_words() {
    if (!dict_) return;
    // 変換の辞書には、ひらがなの読みのものだけを渡す（数字などの読みは先頭に出すだけ）
    std::vector<std::string> readings, words;
    for (const auto &[reading, word] : user_words_) {
        if (!hiragana_reading(reading)) continue;
        readings.push_back(to_utf8(reading));
        words.push_back(to_utf8(word));
    }
    std::vector<const char *> rp, wp;
    for (size_t i = 0; i < readings.size(); ++i) {
        rp.push_back(readings[i].c_str());
        wp.push_back(words[i].c_str());
    }
    jpconv_dict_set_user_words(dict_, rp.data(), wp.data(), static_cast<int>(rp.size()));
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

// 辞書で見て、打ち間違いを直した読みのほうがよければ、直した読みでもう一度変換して候補に足す（Android 版と同じ）。
// 直した読みの変換を1位に出すのは、確かめ役（モデル）から見ても、打ったままの読みの1位より確からしいときだけ。
// 届かなければ2番目に出す
std::vector<std::wstring> Engine::with_typo_correction(const ConvertRequest &request, const std::vector<std::wstring> &kept,
                                                       float top_score, jpconv_model *rewriter, int max_tokens,
                                                       const std::function<bool()> &cancelled) {
    std::optional<std::wstring> best;
    float best_score = -INFINITY;
    for (const auto &[fix, cost] : request.typo_fixes) {
        std::vector<float> score;
        if (dict_convert(fix, 1, &score).empty() || score.empty()) continue;
        if (score[0] - cost > best_score) {
            best_score = score[0] - cost;
            best = fix;
        }
    }
    if (!best || cancelled()) return kept;
    const std::vector<std::wstring> drafts = dict_convert(*best, kDictionaryCandidates, nullptr);
    std::vector<std::string> storage;
    for (const auto &d : drafts) storage.push_back(to_utf8(d));
    std::vector<const char *> ptrs;
    for (const auto &d : storage) ptrs.push_back(d.c_str());
    Conditions cond(request);
    const std::string fixed = to_utf8(*best);
    jpconv_refine_params rp{max_tokens, 0, kAlternatives, 0, dict_, kDictionaryWeight, kUserWordBonus};
    std::vector<char> buf(16 * 1024);
    std::vector<float> scores(kMaxCandidates, 0);
    const int n = jpconv_refine(rewriter, small_, &cond.c, fixed.c_str(), ptrs.empty() ? nullptr : ptrs.data(),
                                static_cast<int>(ptrs.size()), &rp, buf.data(), static_cast<int>(buf.size()), scores.data(),
                                kMaxCandidates);
    if (n <= 0 || cancelled()) return kept;
    const std::vector<std::wstring> corrected = parse(buf, n);
    // 英字が残った読みの直し方は、辞書で見た根拠は強いものとして扱う（Android 版の kTypoConfidentMargin を満たす）ので、
    // 1位に出すかは確かめ役の点数だけで決める
    const bool first = scores[0] - top_score >= kTypoModelGain;
    std::vector<std::wstring> out;
    if (first) {
        out.push_back(corrected[0]);
    } else {
        out.push_back(kept[0]);
        out.push_back(corrected[0]);
    }
    out.insert(out.end(), kept.begin(), kept.end());
    for (size_t i = 1; i < corrected.size() && i <= 2; ++i) out.push_back(corrected[i]);
    return distinct(out);
}

ConvertResult Engine::convert(const ConvertRequest &request, const std::function<bool()> &cancelled) {
    std::lock_guard<std::mutex> run(run_mutex_);
    refresh_config();
    // 変換の結果は、英単語の予測と設定の版には左右されない（覚えておく結果を分けない）
    ConvertRequest inner = request;
    inner.complete.clear();
    inner.config_version = 0;
    ConvertResult result = convert_inner(inner, cancelled);
    result.id = request.id;
    if (!request.complete.empty()) {
        result.complete = request.complete;
        if (settings_.client.english_prediction) result.completions = english_.complete(request.complete, kEnglishSuggestions);
    }
    if (request.config_version != config_version_) {
        result.has_config = true;
        result.config_version = config_version_;
        result.options = settings_.client;
        result.user_words = user_words_;
    }
    return result;
}

ConvertResult Engine::convert_inner(const ConvertRequest &request, const std::function<bool()> &cancelled) {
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
    if (request.reading.empty() || !small_) return result;
    // 書き直す役：メモリ節約なら small が自分で書き直す。下書きを書く役：標準なら xsmall（辞書がないときだけ使う）
    jpconv_model *rewriter = settings_.preset == EnginePreset::Lite || !xsmall_ ? small_ : xsmall_;
    jpconv_model *drafter = settings_.preset == EnginePreset::Standard ? xsmall_ : nullptr;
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
    if (!draft_from_dict && drafter) {
        std::vector<float> scores(kMaxCandidates);
        jpconv_generate_params gp{kBranches, 1, max_tokens};
        const int gn = jpconv_generate(drafter, &cond.c, reading.c_str(), &gp, buf.data(), static_cast<int>(buf.size()),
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
    const int rn = jpconv_refine(rewriter, small_, &cond.c, reading.c_str(), ptrs.empty() ? nullptr : ptrs.data(),
                                 static_cast<int>(ptrs.size()), &rp, buf.data(), static_cast<int>(buf.size()),
                                 refined_scores.data(), kMaxCandidates);
    if (cancelled()) return result;
    const std::vector<std::wstring> refined = rn > 0 ? parse(buf, rn) : std::vector<std::wstring>{};
    std::vector<std::wstring> kept;
    for (size_t i = 0; i < refined.size(); ++i) {
        if (refined_scores[i] >= refined_scores[0] - kDropMargin) kept.push_back(refined[i]);
    }
    // 打ち間違いを直した読みでも変換する。直し方はテキストサービスが、ローマ字にならずに英字が残ったときに、
    // 物理キーボードの隣のキーから作って渡す（key_typo.h）。濁点などの付け忘れの表（jpconv_dict_correct_reading）は、
    // かなを直接打つ入力で起きる打ち間違いのためのもので、ローマ字入力では起きず、打ち間違いのない入力の正解を
    // 減らすだけだった（AJIMEE-Bench で 174 → 170問）ので使わない（Android 版と同じ）
    if (!kept.empty() && settings_.typo_correction && dict_ && !request.typo_fixes.empty() && has_ascii_letter(request.reading)) {
        kept = with_typo_correction(request, kept, refined_scores[0], rewriter, max_tokens, cancelled);
        if (cancelled()) return result;
    }
    if (kept.empty()) kept = cands;

    // 同じ読みの語を選べるよう、辞書の候補の残りを後ろに並べる
    result.candidates = distinct(concat({kept, listed_dict}));
    // 最初の文節の切れ目と候補は、確かめ直した候補（確率の高い順）から決める
    live_clause(request, kept, result);
    remember(result);
    return result;
}

}  // namespace jpkbd
