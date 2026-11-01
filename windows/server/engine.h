// 変換サーバーの中身。Android 版の ConversionEngine と同じ流れで、確かめ直したあとの最終結果だけを返す。
//
// 1. 辞書だけで変換した候補を求める（下書きにも、候補の後ろに並べるのにも使う）
// 2. xsmall が下書きを書く
// 3. small が下書きを確かめて直す（辞書の候補も見せる）。打ち間違いを直した読みでも変換する
// 4. clause_of があれば、最初の文節（辞書で見た切れ目まで）とその辞書の候補も求める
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

    jpconv_model *xsmall_ = nullptr;
    jpconv_model *small_ = nullptr;
    jpconv_dict *dict_ = nullptr;

    // 最近の結果。消して前の読みに戻ったとき、推論せずに返す
    std::mutex cache_mutex_;
    std::list<std::pair<std::string, ConvertResult>> cache_;
    std::unordered_map<std::string, std::list<std::pair<std::string, ConvertResult>>::iterator> cache_index_;
};

}  // namespace jpkbd
