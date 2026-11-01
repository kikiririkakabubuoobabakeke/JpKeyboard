// LFM3 などの汎用モデルに生のプロンプトを渡して、生成結果を表示する。
// タガー/エージェントのプロンプトを PC で試すための小さな道具。
//
//   jpconv_raw <model.gguf> <prompt> [max_tokens]
#include <cstdio>
#include <cstdlib>
#include <string>
#include <vector>

#include "jpconv.h"

int main(int argc, char **argv) {
    if (argc < 3) {
        std::fprintf(stderr, "usage: %s <model.gguf> <prompt> [max_tokens]\n", argv[0]);
        return 2;
    }
    const int max_tokens = argc >= 4 ? std::atoi(argv[3]) : 80;
    jpconv_model_params params{};
    params.n_threads = 6;
    params.n_seq_max = 1;
    params.n_ctx = 1024;
    params.n_gpu_layers = 0;
    params.disable_zenz_tokenizer = 1;
    jpconv_model *model = jpconv_model_load(argv[1], &params);
    if (!model) {
        std::fprintf(stderr, "failed to load model\n");
        return 1;
    }
    std::vector<char> out(64 * 1024);
    const int n = jpconv_generate_raw(model, argv[2], max_tokens, out.data(), static_cast<int>(out.size()));
    if (n < 0) {
        std::fprintf(stderr, "generation failed: %d\n", n);
        jpconv_model_free(model);
        return 1;
    }
    std::printf("%s\n", out.data());
    jpconv_model_free(model);
    return 0;
}
