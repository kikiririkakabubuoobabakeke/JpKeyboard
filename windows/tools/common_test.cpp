// 共通部分（ローマ字かな変換・挿入・打ち間違いの直し方・登録した語・やり取りの形式・ライブ変換の状態）と、
// サーバーの設定の読み込みの単体テスト。モデルは使わない（変換の結果は、テストの中で作って渡す）。
//
//   jpkbd_common_test
//
// 失敗したものを出して、1つでも失敗すれば 1 で終わる。
#include <cstdio>
#include <filesystem>
#include <fstream>
#include <optional>
#include <string>

#include "../common/composer.h"
#include "../common/key_typo.h"
#include "../common/live.h"
#include "../common/pinned_words.h"
#include "../common/protocol.h"
#include "../common/text.h"
#include "../server/config.h"
#include "../server/english_words.h"

using namespace jpkbd;

namespace {

int failures = 0;
int checks = 0;

void check(bool ok, const char *what, int line) {
    ++checks;
    if (!ok) {
        ++failures;
        std::printf("FAIL line %d: %s\n", line, what);
    }
}

void check_eq(const std::wstring &got, const std::wstring &want, const char *what, int line) {
    ++checks;
    if (got != want) {
        ++failures;
        std::printf("FAIL line %d: %s\n  got:  %s\n  want: %s\n", line, what, to_utf8(got).c_str(), to_utf8(want).c_str());
    }
}

#define CHECK(x) check((x), #x, __LINE__)
#define CHECK_EQ(a, b) check_eq((a), (b), #a, __LINE__)

void type(Composer &c, const std::wstring &keys) {
    for (wchar_t k : keys) c.type(k);
}

void test_composer_insert() {
    Composer c;
    type(c, L"nihongo");
    CHECK_EQ(c.display(), L"にほんご");
    CHECK(!c.inserting());
    c.begin_insert(2);  // 「にほ|んご」
    CHECK(c.inserting());
    CHECK(c.insert_point() == 2);
    type(c, L"ka");
    CHECK_EQ(c.display(), L"にほかんご");
    CHECK(c.insert_point() == 3);
    type(c, L"k");  // 打ちかけのローマ字も入れる位置にある
    CHECK_EQ(c.display(), L"にほかkんご");
    CHECK(c.insert_point() == 4);
    c.backspace();  // 打ちかけを消す
    c.backspace();  // 「か」を消す
    CHECK_EQ(c.display(), L"にほんご");
    CHECK(c.insert_point() == 2);
    c.end_insert();
    CHECK(!c.inserting());
    type(c, L"wo");
    CHECK_EQ(c.display(), L"にほんごを");
    CHECK_EQ(c.romaji(), L"nihongowo");

    // 打ちかけの「n」がある位置で挿入を始めると、「ん」に決まる
    Composer d;
    type(d, L"kan");
    d.begin_insert(1);
    CHECK_EQ(d.display(), L"かん");
    type(d, L"a");
    CHECK_EQ(d.display(), L"かあん");
    CHECK_EQ(d.reading(), L"かあん");
    // 入れる位置の前を消す。先頭まで消すと、それ以上は消えない
    d.backspace();
    d.backspace();
    CHECK_EQ(d.display(), L"ん");
    CHECK(d.insert_point() == 0);
    d.backspace();
    CHECK_EQ(d.display(), L"ん");
    // 全部消したら、挿入も終わる
    Composer e;
    type(e, L"a");
    e.begin_insert(0);
    e.end_insert();
    e.backspace();
    CHECK(e.empty());
    CHECK(!e.inserting());
}

void test_typo() {
    // 物理キーボードの隣のキー
    const std::wstring o = physical_neighbors(L'o');
    CHECK(o.find(L'p') != std::wstring::npos);
    CHECK(o.find(L'i') != std::wstring::npos);
    CHECK(o.find(L'l') != std::wstring::npos);
    CHECK(o.find(L'k') != std::wstring::npos);
    CHECK(o.find(L'a') == std::wstring::npos);
    const std::wstring a = physical_neighbors(L'a');
    CHECK(a.find(L'q') != std::wstring::npos && a.find(L's') != std::wstring::npos && a.find(L'z') != std::wstring::npos);
    CHECK(physical_neighbors(L'1').empty());

    // 「konnnichiha」の o を p と打った：k・p が英字のまま残る
    Composer c;
    type(c, L"kpnnnichiha");
    const std::wstring reading = c.reading();
    CHECK_EQ(reading, L"kpんにちは");
    const auto typed = c.typed_letters(reading.size());
    CHECK(typed.editable.size() == 2);
    const auto fixes = whole_fixes(typed.letters, typed.editable);
    bool found = false;
    for (const auto &f : fixes) found = found || f.first == L"こんにちは";
    CHECK(found);
    for (const auto &f : fixes) CHECK(f.first.find_first_of(L"abcdefghijklmnopqrstuvwxyz") == std::wstring::npos);
    CHECK(fixes.size() <= 6);

    // 打ち間違いのない読みでは、直す位置がない
    Composer ok;
    type(ok, L"konnnichiha");
    CHECK(ok.typed_letters(ok.reading().size()).editable.empty());
}

void test_pinned() {
    const UserWords words = {
        {L"ななしたろう", L"名無し太郎"}, {L"0901111111", L"0901111111"}, {L"なな", L"七"}, {L"めーる", L"a@example.com"},
    };
    auto got = pinned_words(words, L"な");
    CHECK(got.size() == 2);
    got = pinned_words(words, L"なな");
    CHECK(got.size() == 2 && got[0] == L"七");  // 読みがちょうど同じものが先
    got = pinned_words(words, L"０９");
    CHECK(got.size() == 1 && got[0] == L"0901111111");
    got = pinned_words(words, L"メー");
    CHECK(got.size() == 1);
    CHECK(pinned_words(words, L"").empty());

    const UserWords parsed = parse_user_words_text(L"ななしたろう 名無し太郎\n\n  めーる\ta@example.com  \nひとつだけ\nあ　全角の空白\r\n");
    CHECK(parsed.size() == 3);
    CHECK(parsed[1].first == L"めーる" && parsed[1].second == L"a@example.com");
    CHECK(parsed[2].first == L"あ" && parsed[2].second == L"全角の空白");
}

void test_config() {
    Settings s = parse_settings("\xEF\xBB\xBF# comment\nengine=メモリ節約\ntypo_correction=0\nauto_commit_chars = 30\n"
                                "english_prediction=off\nfull_width_space=1\nfull_width_digits=true\nunknown=1\n");
    CHECK(s.preset == EnginePreset::Lite);
    CHECK(!s.typo_correction);
    CHECK(s.client.auto_commit_chars == 30);
    CHECK(!s.client.english_prediction);
    CHECK(s.client.full_width_space);
    CHECK(s.client.full_width_digits);
    s = parse_settings("engine=fast\nauto_commit_chars=abc\n");
    CHECK(s.preset == EnginePreset::Fast);
    CHECK(s.client.auto_commit_chars == 0 || s.client.auto_commit_chars == 20);
    // 既定値の設定ファイルを読むと、既定値になる
    s = parse_settings(default_settings_text());
    CHECK(s.preset == EnginePreset::Standard && s.typo_correction && s.client.auto_commit_chars == 20 &&
          s.client.english_prediction && !s.client.full_width_space && !s.client.full_width_digits);

    // Android 版で書き出した形
    UserWords w = parse_user_words_json(
        "{\n  \"version\": 1,\n  \"words\": [\n    {\"reading\": \"ななしたろう\", \"word\": \"名無し太郎\"},\n"
        "    {\"reading\": \"えもじ\", \"word\": \"\\ud83d\\ude00\"},\n    {\"reading\": \"\", \"word\": \"x\"},\n"
        "    {\"reading\": \"かぎ\", \"word\": \"\\\"引用\\\"\"}\n  ]\n}\n");
    CHECK(w.size() == 3);
    CHECK(w[0].second == L"名無し太郎");
    CHECK(to_utf8(w[1].second) == "\xF0\x9F\x98\x80");
    CHECK(w[2].second == L"\"引用\"");
    // 配列だけの形・壊れた形
    w = parse_user_words_json("[[\"よみ\", \"語\"], {\"reading\": \"よみ2\", \"word\": \"語2\"}]");
    CHECK(w.size() == 2);
    CHECK(parse_user_words_json("{\"words\": [").empty());
    CHECK(parse_user_words_json("not json").empty());
}

void test_english_words() {
    CHECK_EQ(EnglishWords::fit_case(L"iPhone", L"ip"), L"iPhone");
    CHECK_EQ(EnglishWords::fit_case(L"apple", L"Ap"), L"Apple");
    CHECK_EQ(EnglishWords::fit_case(L"apple", L"AP"), L"APPLE");
    CHECK_EQ(EnglishWords::fit_case(L"apple", L"A"), L"Apple");

    const std::filesystem::path file = std::filesystem::temp_directory_path() / "jpkbd_common_test_words.txt";
    {
        std::ofstream out(file, std::ios::binary);
        out << "Mac\t200\nmachine\t180\nmacro\t120\nmad\t150\nmac\t50\napple\t220\n";
    }
    EnglishWords words;
    CHECK(words.load(file));
    auto got = words.complete(L"Ma", 3);
    CHECK(got.size() == 3);
    CHECK(got.size() == 3 && got[0] == L"Mac" && got[1] == L"Machine" && got[2] == L"Mad");
    got = words.complete(L"Mac", 5);
    // 打った語そのものは含めない
    for (const auto &g : got) CHECK(g != L"Mac");
    CHECK(words.complete(L"zz", 5).empty());
    std::filesystem::remove(file);
}

void test_protocol() {
    ConvertRequest r;
    r.id = 7;
    r.reading = L"kpんにちは";
    r.left = L"左";
    r.right = L"右";
    r.typo_fixes = {{L"こんにちは", 4.0f}, {L"けんにちは", 8.0f}};
    r.complete = L"Ma";
    r.config_version = 3;
    ConvertRequest back;
    CHECK(decode(encode(r), back));
    CHECK(back.id == 7 && back.reading == r.reading && back.right == L"右" && back.complete == L"Ma" && back.config_version == 3);
    CHECK(back.typo_fixes.size() == 2 && back.typo_fixes[1].first == L"けんにちは" && back.typo_fixes[1].second == 8.0f);

    ConvertResult res;
    res.id = 9;
    res.candidates = {L"a", L"b"};
    res.complete = L"Ma";
    res.completions = {L"Mac"};
    res.has_config = true;
    res.config_version = 4;
    res.options.auto_commit_chars = 0;
    res.options.full_width_space = true;
    res.user_words = {{L"よみ", L"語"}};
    ConvertResult rb;
    CHECK(decode(encode(res), rb));
    CHECK(rb.id == 9 && rb.candidates.size() == 2 && rb.completions.size() == 1 && rb.has_config && rb.config_version == 4);
    CHECK(rb.options.auto_commit_chars == 0 && rb.options.full_width_space && rb.options.english_prediction);
    CHECK(rb.user_words.size() == 1 && rb.user_words[0].second == L"語");
    // 古い形（版の違うもの）は読まない
    std::string bad = encode(r);
    bad[3] = '2';
    CHECK(!decode(bad, back));
}

// 変換の結果をテストの中で作って返す、ライブ変換の状態
struct Harness {
    std::optional<ConvertRequest> last;
    LiveSession session{[this](const ConvertRequest &r) { last = r; }};
    std::wstring committed;

    // 最後の要求に、読みのとおりの結果（候補は読みそのもの）を返す
    void answer(const std::vector<std::wstring> &completions = {}, const ConvertResult *config = nullptr) {
        if (!last) return;
        ConvertResult res;
        res.id = last->id;
        res.reading = last->reading;
        if (!last->reading.empty()) res.candidates = {last->reading};
        res.complete = last->complete;
        res.completions = completions;
        if (config) {
            res.has_config = true;
            res.config_version = config->config_version;
            res.options = config->options;
            res.user_words = config->user_words;
        }
        last.reset();
        session.on_result(res);
    }
    LiveView view() {
        LiveView v = session.take_view();
        committed += v.commit;
        return v;
    }
    void keys(const std::wstring &s) {
        for (wchar_t c : s) session.type_char(c);
    }
};

void test_live_session() {
    // 設定と登録した語は、最初の結果で届く
    ConvertResult config;
    config.config_version = 5;
    config.options.full_width_digits = true;
    config.options.full_width_space = true;
    config.user_words = {{L"ななしたろう", L"名無し太郎"}};
    {
        Harness h;
        h.session.set_surrounding(L"これは左の文脈です", L"右");
        h.keys(L"na");
        CHECK(h.last && h.last->left == L"これは左の文脈です" && h.last->right == L"右" && h.last->config_version == 0);
        h.answer({}, &config);
        LiveView v = h.view();
        CHECK(v.suggestions.size() == 1 && v.suggestions[0] == L"名無し太郎" && v.suggestion_selected == -1);
        h.keys(L"na");
        CHECK(h.last && h.last->config_version == 5);
        h.answer();
        // Tab で選んで Enter で、入力中の文字全体をその語にして確定する
        CHECK(h.session.tab(false));
        v = h.view();
        CHECK(v.suggestion_selected == 0);
        CHECK(h.session.enter());
        v = h.view();
        CHECK_EQ(h.committed, L"名無し太郎");
        CHECK(v.composition.empty());
        // 数字は全角、入力中でないときの空白も全角
        CHECK(h.session.takes_idle_space());
        CHECK(h.session.space());
        h.keys(L"12");
        h.answer();
        v = h.view();
        CHECK_EQ(v.composition, L"１２");
        CHECK(h.session.enter());
        h.view();
        CHECK_EQ(h.committed, L"名無し太郎　１２");
    }
    {
        // 挿入：← で位置を決めて打つと途中に入り、かなのまま見せる。スペースで挿入をやめる
        Harness h;
        h.keys(L"nihongo");
        h.answer();
        CHECK(h.session.left());
        CHECK(h.session.left());
        LiveView v = h.view();
        CHECK_EQ(v.composition, L"にほんご");
        CHECK(v.caret == 2);
        h.keys(L"ka");
        h.answer();
        v = h.view();
        CHECK_EQ(v.composition, L"にほかんご");
        CHECK(v.caret == 3);
        CHECK(h.session.backspace());
        v = h.view();
        CHECK_EQ(v.composition, L"にほんご");
        CHECK(v.caret == 2);
        CHECK(h.session.right());
        CHECK(h.session.right());  // 末尾まで来たら挿入をやめる
        v = h.view();
        CHECK(v.caret == LiveView::kNoCaret);
        CHECK(h.session.left());
        CHECK(h.session.space());  // 空白は挿入をやめるだけ
        v = h.view();
        CHECK(v.caret == LiveView::kNoCaret && h.committed.empty());
        CHECK(h.session.escape() || true);
    }
    {
        // 英字の途中の英単語の予測。選ぶと、打っている語を置き換えて、かな入力に戻る
        Harness h;
        h.keys(L"nihonnno");
        h.answer();
        h.keys(L"Ma");
        CHECK(h.last && h.last->complete == L"Ma");
        h.answer({L"Mac", L"Machine"});
        LiveView v = h.view();
        CHECK(v.suggestions.size() == 3 && v.suggestions[0] == L"Ma" && v.suggestions[1] == L"Mac");
        CHECK(h.session.down());  // 英字の途中は ↓ でも選べる
        CHECK(h.session.down());
        v = h.view();
        CHECK(v.suggestion_selected == 1);
        CHECK(h.session.enter());
        v = h.view();
        CHECK(h.committed.empty());
        CHECK_EQ(v.composition, L"にほんのMac");
        h.keys(L"ha");  // かなに戻っている
        h.answer();
        v = h.view();
        CHECK_EQ(v.composition, L"にほんのMacは");
    }
    {
        // 英字だけのときは、予測を選ぶとそのまま確定する。予測を出さない設定なら頼まない
        Harness h;
        h.keys(L"Wi");
        CHECK(h.last && h.last->reading.empty() && h.last->complete == L"Wi");
        h.answer({L"Windows"});
        CHECK(h.session.pick_suggestion(1));
        h.view();
        CHECK_EQ(h.committed, L"Windows");
        ConvertResult off;
        off.config_version = 2;
        off.options.english_prediction = false;
        h.keys(L"a");
        h.answer({}, &off);
        h.session.enter();
        h.view();
        h.keys(L"Wi");
        CHECK(!h.last);
    }
    {
        // 英字が残ったら、直した読みを要求に付ける
        Harness h;
        h.keys(L"kpnnnichiha");
        bool found = false;
        if (h.last) {
            for (const auto &f : h.last->typo_fixes) found = found || f.first == L"こんにちは";
        }
        CHECK(found);
        h.answer();
        h.keys(L"");
    }
    {
        // 全角の空白にしない設定（既定）では、入力中でないときの空白はアプリに任せる
        Harness h;
        CHECK(!h.session.takes_idle_space());
        CHECK(!h.session.space());
    }
}

}  // namespace

int main() {
    test_composer_insert();
    test_typo();
    test_pinned();
    test_config();
    test_english_words();
    test_protocol();
    test_live_session();
    std::printf("%d checks, %d failed\n", checks, failures);
    return failures == 0 ? 0 : 1;
}
