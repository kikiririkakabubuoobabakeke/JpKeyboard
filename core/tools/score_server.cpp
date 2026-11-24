// 本文と読みの組を zenz で採点する（読みの候補を選ぶため）。1行に1つ、タブ区切りで「左文脈<TAB>読み<TAB>本文」を読み、
// 読みから本文が出る対数確率（jpconv_score。終端まで含む）を1行に1つ返す。読みはひらがな。
//
//   jpconv_score_server <small.gguf> [threads] [gpu_layers]
//
// 左文脈が同じで読みの頭が同じ行を続けて送ると、プロンプトの計算を使い回すので速い。
#include <cstdio>
#include <cstdlib>
#include <iostream>
#include <string>

#include "jpconv.h"

int main(int argc, char **argv) {
    if (argc < 2) {
        std::fprintf(stderr, "usage: %s <model.gguf> [threads] [gpu_layers]\n", argv[0]);
        return 1;
    }
    const int threads = argc > 2 ? std::atoi(argv[2]) : 4;
    const int gpu = argc > 3 ? std::atoi(argv[3]) : 0;
    jpconv_model_params mp{threads, 16, 512, gpu, 0};
    jpconv_model *m = jpconv_model_load(argv[1], &mp);
    if (!m) {
        std::fprintf(stderr, "failed to load %s\n", argv[1]);
        return 1;
    }
    std::ios::sync_with_stdio(false);
    std::string line;
    while (std::getline(std::cin, line)) {
        const size_t a = line.find('\t');
        const size_t b = a == std::string::npos ? std::string::npos : line.find('\t', a + 1);
        if (b == std::string::npos) {
            std::cout << "nan\n" << std::flush;
            continue;
        }
        const std::string left = line.substr(0, a), reading = line.substr(a + 1, b - a - 1), text = line.substr(b + 1);
        jpconv_conditions cond{"", left.c_str(), "", "", "", ""};
        const char *cands[1] = {text.c_str()};
        float score = 0;
        const int rc = jpconv_score(m, &cond, reading.c_str(), cands, 1, &score);
        if (rc != 0) std::cout << "nan\n";
        else std::cout << score << "\n";
        std::cout << std::flush;
    }
    jpconv_model_free(m);
    return 0;
}
