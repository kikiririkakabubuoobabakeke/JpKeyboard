// ライブ変換の動きを PC で確かめる。本物の変換（Engine）につないで、キーの並びを流し、入力欄の表示を出す。
//
//   jpkbd_live_test <models_dir> "<キー列>"
//
// キー列：英字・記号はそのまま、{sp} スペース、{en} Enter、{bs} Backspace、{esc} Esc、{up} {dn} 上下、
// {1}〜{9} 候補の番号、{f7} {f10} などファンクションキー、{wait} 指を止める（待たせている結果を反映する）。
// 結果は1キーごとに1行出す。
#include <cstdio>
#include <optional>
#include <string>

#include "../common/live.h"
#include "../common/text.h"
#include "../server/engine.h"

using namespace jpkbd;

int main(int argc, char **argv) {
    if (argc < 3) {
        std::fprintf(stderr, "usage: %s <models_dir> <keys>\n", argv[0]);
        return 1;
    }
    Engine engine;
    std::string error;
    if (!engine.load(argv[1], 8, error)) {
        std::fprintf(stderr, "%s\n", error.c_str());
        return 1;
    }
    // 要求は最後のものだけを、キーを1つ処理したあとに変換する（実際のサーバーと同じく、古い要求は捨てる）
    std::optional<ConvertRequest> pending;
    LiveSession session([&](const ConvertRequest &r) { pending = r; });
    std::wstring committed;

    auto show = [&](const std::string &key) {
        while (pending) {
            const ConvertRequest r = *pending;
            pending.reset();
            session.on_result(engine.convert(r, [] { return false; }));
        }
        const LiveView v = session.take_view();
        committed += v.commit;
        std::string cands;
        if (v.candidates_visible) {
            // 選んでいる候補のあるページ（9個ずつ）を出す
            const size_t page = v.selected > 0 ? static_cast<size_t>(v.selected) / 9 * 9 : 0;
            for (size_t i = page; i < v.candidates.size() && i < page + 9; ++i) {
                cands += (static_cast<int>(i) == v.selected ? " [" : " ") + to_utf8(v.candidates[i]) +
                         (static_cast<int>(i) == v.selected ? "]" : "");
            }
        }
        std::printf("%-6s commit=%s | %s%s%s\n", key.c_str(), to_utf8(committed).c_str(),
                    to_utf8(v.composition.substr(0, v.focus_length)).c_str(), v.focus_length ? "|" : "",
                    to_utf8(v.composition.substr(v.focus_length)).c_str());
        if (!cands.empty()) std::printf("       候補(%zu):%s\n", v.candidates.size(), cands.c_str());
    };

    const std::string keys = argv[2];
    for (size_t i = 0; i < keys.size(); ++i) {
        if (keys[i] == '{') {
            const size_t end = keys.find('}', i);
            const std::string k = keys.substr(i + 1, end - i - 1);
            i = end;
            if (k == "sp") session.space();
            else if (k == "en") session.enter();
            else if (k == "bs") session.backspace();
            else if (k == "esc") session.escape();
            else if (k == "up") session.up();
            else if (k == "dn") session.down();
            else if (k == "wait") session.apply_held();
            else if (k[0] == 'f') session.function_key(std::stoi(k.substr(1)));
            else session.select_number(std::stoi(k));
            show("{" + k + "}");
        } else {
            session.type_char(static_cast<wchar_t>(keys[i]));
            show(std::string(1, keys[i]));
        }
    }
    std::printf("確定した文字: %s\n", to_utf8(committed).c_str());
    return 0;
}
