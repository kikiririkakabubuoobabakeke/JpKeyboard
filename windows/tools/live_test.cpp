// ライブ変換の動きを PC で確かめる。本物の変換（Engine）につないで、キーの並びを流し、入力欄の表示を出す。
//
//   jpkbd_live_test <models_dir> "<キー列>" [設定のフォルダ]
//
// キー列：英字・記号はそのまま、{sp} スペース、{en} Enter、{bs} Backspace、{esc} Esc、{up} {dn} 上下、
// {lt} {rt} 左右、{tab} {stab} Tab と Shift+Tab、{1}〜{9} 候補の番号、{f7} {f10} などファンクションキー、
// {wait} 指を止める（待たせている結果を反映する）、{ctx:文字} 入力欄のカーソルの前の文字（入力を始める前に置く）、
// {all} 最後の変換結果の、読み全体の候補を出す（確かめ用）。
// 設定のフォルダには settings.ini・words.txt・words.json を置ける（Windows の %APPDATA%\JpKeyboard と同じ）。
// 結果は1キーごとに1行出す。入力中の文字の「^」は挿入の位置。
#include <cstdio>
#include <filesystem>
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
    if (!engine.load(argv[1], 8, argc >= 4 ? std::filesystem::u8path(argv[3]) : std::filesystem::path(), error)) {
        std::fprintf(stderr, "%s\n", error.c_str());
        return 1;
    }
    // 要求は最後のものだけを、キーを1つ処理したあとに変換する（実際のサーバーと同じく、古い要求は捨てる）
    std::optional<ConvertRequest> pending;
    ConvertResult last_result;
    LiveSession session([&](const ConvertRequest &r) { pending = r; });
    std::wstring committed;

    auto show = [&](const std::string &key) {
        while (pending) {
            const ConvertRequest r = *pending;
            pending.reset();
            const ConvertResult result = engine.convert(r, [] { return false; });
            if (!result.ranked && !result.reading.empty()) last_result = result;
            session.on_result(result);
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
        std::wstring shown = v.composition;
        if (v.caret != LiveView::kNoCaret && v.caret <= shown.size()) shown.insert(v.caret, L"^");
        std::printf("%-6s commit=%s | %s%s%s\n", key.c_str(), to_utf8(committed).c_str(),
                    to_utf8(shown.substr(0, v.focus_length)).c_str(), v.focus_length ? "|" : "",
                    to_utf8(shown.substr(v.focus_length)).c_str());
        if (!cands.empty()) std::printf("       候補(%zu):%s\n", v.candidates.size(), cands.c_str());
        if (!v.suggestions.empty()) {
            std::string list;
            for (size_t i = 0; i < v.suggestions.size(); ++i) {
                const bool sel = static_cast<int>(i) == v.suggestion_selected;
                list += (sel ? " [" : " ") + to_utf8(v.suggestions[i]) + (sel ? "]" : "");
            }
            std::printf("       Tab:%s\n", list.c_str());
        }
    };

    const std::string keys = argv[2];
    for (size_t i = 0; i < keys.size(); ++i) {
        if (keys[i] == '{') {
            const size_t end = keys.find('}', i);
            const std::string k = keys.substr(i + 1, end - i - 1);
            i = end;
            if (k == "all") {
                std::string list;
                for (size_t c = 0; c < last_result.candidates.size() && c < 10; ++c) list += " " + to_utf8(last_result.candidates[c]);
                std::printf("       全体(%s):%s\n", to_utf8(last_result.reading).c_str(), list.c_str());
                continue;
            }
            if (k.rfind("ctx:", 0) == 0) {
                session.set_surrounding(from_utf8(k.substr(4)), L"");
                continue;
            }
            if (k == "sp") session.space();
            else if (k == "tab") session.tab(false);
            else if (k == "stab") session.tab(true);
            else if (k == "lt") session.left();
            else if (k == "rt") session.right();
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
