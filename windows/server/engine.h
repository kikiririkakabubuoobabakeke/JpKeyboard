// 変換サーバーの中身。Android 版の ConversionEngine と同じ流れで、確かめ直したあとの最終結果だけを返す。
//
// 1. 辞書だけで変換した候補を求める（下書きにも、候補の後ろに並べるのにも使う）
// 2. 辞書の候補を下書きにする（辞書がないときだけ、xsmall が下書きを書く）
// 3. small が下書きを確かめ、食い違った位置から xsmall が書き直す
// 4. clause_of があれば、最初の文節とその候補も求める。切れ目は、表示する変換結果（1位）を辞書の語の並びとして
//    読んで決め、候補の先頭は、その変換結果のうち文節に当たる部分にする
// 5. 打ち間違いの直し方（typo_fixes）があれば、辞書で比べて、直した読みでも変換する（Android 版の withTypoCorrection）
//
// 変換の構成（標準・速さ重視・メモリ節約）、打ち間違いの補正、登録した語は、設定ファイル（config.h）から読む。
// ファイルが書き換わったら、次の変換から使う。complete があれば英単語の予測も返す。
//
// 要求に rank が入っていれば、変換はせず、その候補を前後の文脈つきで small に並べ直させる。
//
// Windows に依存しないので、PC（Mac など）でもそのまま試せる。
#pragma once

#include <chrono>
#include <filesystem>
#include <functional>
#include <list>
#include <mutex>
#include <string>
#include <unordered_map>

#include "../common/protocol.h"
#include "config.h"
#include "english_words.h"

struct jpconv_model;
struct jpconv_dict;

namespace jpkbd {

class Engine {
public:
    ~Engine();

    // models_dir に zenz の2つと辞書（と英単語の一覧 en-words.txt）を置いておく。辞書と英単語の一覧はなくても動く。
    // config_dir は設定と登録した語の置き場所（空なら既定値で動く）
    bool load(const std::string &models_dir, int threads, const std::filesystem::path &config_dir, std::string &error);

    // cancelled が true を返したら、途中でやめて空の結果を返す。いくつのスレッドから呼んでもよい（1つずつ行う）
    ConvertResult convert(const ConvertRequest &request, const std::function<bool()> &cancelled);

    // 走っている推論を打ち切る（どのスレッドからでも呼べる）
    void cancel();

    // いまの設定（読み込んだあと）
    const Settings &settings() const { return settings_; }

private:
    ConvertResult convert_inner(const ConvertRequest &request, const std::function<bool()> &cancelled);
    // 設定ファイルと登録した語のファイルを読み直す。変わっていれば true
    bool read_config_files();
    // ファイルが書き換わっていたら読み直して、モデル・登録した語に反映する（変換の前に呼ぶ）
    void refresh_config();
    bool load_model(jpconv_model *&slot, const char *file, std::string &error);
    void apply_user_words();
    // 打ち間違いを直した読みのほうがよければ、直した読みでも変換して候補に足す
    std::vector<std::wstring> with_typo_correction(const ConvertRequest &request, const std::vector<std::wstring> &kept,
                                                   float top_score, jpconv_model *rewriter, int max_tokens,
                                                   const std::function<bool()> &cancelled);
    std::vector<std::wstring> dict_convert(const std::wstring &reading, int max, std::vector<float> *scores);
    // ライブ変換の最初の文節を result に入れる。kept は確かめ直した候補（よい順）
    void live_clause(const ConvertRequest &request, const std::vector<std::wstring> &kept, ConvertResult &result);
    // 候補を、前後の文脈つきで small に並べ直させる
    ConvertResult rank(const ConvertRequest &request, const std::function<bool()> &cancelled);

    jpconv_model *xsmall_ = nullptr;
    jpconv_model *small_ = nullptr;
    jpconv_dict *dict_ = nullptr;
    EnglishWords english_;

    std::string models_dir_;
    int threads_ = 4;
    std::filesystem::path config_dir_;
    Settings settings_;
    UserWords user_words_;
    uint32_t config_version_ = 1;
    std::string config_stamp_;  // 設定と登録した語のファイルの更新時刻と大きさ（変わったかを見る）
    std::chrono::steady_clock::time_point last_config_check_{};

    std::mutex run_mutex_;     // 変換は1つずつ
    std::mutex models_mutex_;  // モデルの読み込み・解放と、打ち切り（別のスレッドから）

    // 最近の結果。消して前の読みに戻ったとき、推論せずに返す
    std::mutex cache_mutex_;
    std::list<std::pair<std::string, ConvertResult>> cache_;
    std::unordered_map<std::string, std::list<std::pair<std::string, ConvertResult>>::iterator> cache_index_;
};

}  // namespace jpkbd
