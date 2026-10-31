// 辞書の、変換の中核の中だけで使う呼び口。
#pragma once

#include <string>
#include <vector>

#include "jpconv.h"

namespace jpconv {

struct DictScore {
    bool aligned;    // 辞書の語の並びとして読めたか
    float score;     // いちばんよい読み方の点数（語の出やすさと品詞のつながりやすさの対数の和）
    int user_words;  // そのとき使った、利用者が登録した語の数
};

// 候補の文字列それぞれについて、読みに合う辞書の語の並びとして読めるかを調べる
std::vector<DictScore> dict_score(jpconv_dict *dict, const char *reading, const std::vector<std::string> &texts);

}  // namespace jpconv
