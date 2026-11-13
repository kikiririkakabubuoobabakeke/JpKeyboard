// 変換サーバーの中身。Android 版の ConversionEngine と同じ流れで、確かめ直したあとの最終結果だけを返す。
//
// 1. 辞書だけで変換した候補を求める（下書きにも、候補の後ろに並べるのにも使う）
// 2. 辞書の候補を下書きにする（辞書がないときだけ、xsmall が下書きを書く）
// 3. small が下書きを確かめ、食い違った位置から xsmall が書き直す
// 4. clause_of があれば、最初の文節とその候補も求める。切れ目は、表示する変換結果（1位）を辞書の語の並びとして
//    読んで決め、候補の先頭は、その変換結果のうち文節に当たる部分にする
//
// 要求に rank が入っていれば、変換はせず、その候補を前後の文脈つきで small に並べ直させる。
//
// Windows に依存しないので、PC（Mac など）でもそのまま試せる。
#pragma once

#include <functional>
#include <list>
#include <mutex>
#include <string>
#include <unordered_map>

#include "../common/protocol.h"

struct jpconv_model;
struct jpconv_dict;

namespace jpkbd {

class Engine {
public:
    ~Engine();

    // models_dir に zenz の2つと辞書を置いておく。辞書はなくても動く
    bool load(const std::string &models_dir, int threads, std::string &error);

    // cancelled が true を返したら、途中でやめて空の結果を返す
    ConvertResult convert(const ConvertRequest &request, const std::function<bool()> &cancelled);

    // 走っている推論を打ち切る（どのスレッドからでも呼べる）
    void cancel();

private:
    std::vector<std::wstring> dict_convert(const std::wstring &reading, int max, std::vector<float> *scores);
    // ライブ変換の最初の文節を result に入れる。kept は確かめ直した候補（よい順）
    void live_clause(const ConvertRequest &request, const std::vector<std::wstring> &kept, ConvertResult &result);
    // 候補を、前後の文脈つきで small に並べ直させる
    ConvertResult rank(const ConvertRequest &request, const std::function<bool()> &cancelled);

    jpconv_model *xsmall_ = nullptr;
    jpconv_model *small_ = nullptr;
    jpconv_dict *dict_ = nullptr;

    // 最近の結果。消して前の読みに戻ったとき、推論せずに返す
    std::mutex cache_mutex_;
    std::list<std::pair<std::string, ConvertResult>> cache_;
    std::unordered_map<std::string, std::list<std::pair<std::string, ConvertResult>>::iterator> cache_index_;
};

}  // namespace jpkbd
