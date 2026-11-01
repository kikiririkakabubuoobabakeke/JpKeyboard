// 変換サーバーに1回だけ変換を頼み、結果を出す（動作確認用）。読みはローマ字で渡す（コンソールで日本語を渡さずに済むよう）。
//   jpkbd_convert kyouhaiitenki
#include <windows.h>

#include <cstdio>

#include "../common/composer.h"
#include "../common/text.h"
#include "../tip/converter_client.h"

using namespace jpkbd;

int wmain(int argc, wchar_t **argv) {
    SetConsoleOutputCP(CP_UTF8);
    if (argc < 2) {
        std::fprintf(stderr, "usage: jpkbd_convert <romaji>\n");
        return 1;
    }
    ConvertRequest r;
    r.id = 1;
    Composer composer;
    for (const wchar_t *p = argv[1]; *p; ++p) composer.type(*p);
    r.reading = composer.reading();
    r.clause_of = composer.kana();
    const DWORD t0 = GetTickCount();
    const auto result = ConverterClient::convert_once(r, 30000);
    if (!result) {
        std::fprintf(stderr, "no response (server not running?)\n");
        return 1;
    }
    std::printf("%lums\n", GetTickCount() - t0);
    for (const auto &c : result->candidates) std::printf("  %s\n", to_utf8(c).c_str());
    std::printf("clause: %s ->", to_utf8(result->clause_reading).c_str());
    for (const auto &c : result->clause_candidates) std::printf(" %s", to_utf8(c).c_str());
    std::printf("\n");
    return 0;
}
