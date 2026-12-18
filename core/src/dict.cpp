// azooKey の辞書（azooKey_dictionary_storage、Apache-2.0）を読んで、辞書だけでかな漢字変換する。
//
// 辞書の形式（LOUDS のトライ、語のデータ、品詞の連接コスト）と変換の計算は、
// azooKey の AzooKeyKanaKanjiConverter（MIT）の次のファイルを読んで C++ で書き直した。コードは取り込んでいない。
//   DictionaryManagement/DataStructure/LOUDS.swift、extension LOUDS.swift、DicdataStore.swift
//   ConversionAlgorithms/Core/FullInputProcessing.swift、RegisteredNode.swift、Kana2Kanji.swift
// 学習・「にじゅうさん→23」のような数の変換は入れていない（打ち間違いの訂正・ユーザ辞書・語の終わり／文節の切れ目判定には対応している）。
//
// 辞書は tools/pack_dictionary.py で1つのファイルにまとめたものを読む。

#include "jpconv.h"

#include <algorithm>
#include <array>
#include <cmath>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <deque>
#include <limits>
#include <memory>
#include <mutex>
#include <string>
#include <string_view>
#include <unordered_map>
#include <unordered_set>
#include <vector>

#ifndef _WIN32
#include <fcntl.h>
#include <sys/mman.h>
#include <sys/stat.h>
#include <unistd.h>
#endif

#include "dict.h"
#include "prompt.h"

using namespace jpconv;

namespace {

// azooKey の DicdataStore と同じ値
constexpr int kMaxWordChars = 20;       // 1語の読みの最大文字数
constexpr float kValueThreshold = -17;  // これより出にくい語は使わない
constexpr int kCidCount = 1319;
constexpr int kCidSlots = kCidCount + 1;
constexpr int kMidCount = 502;
constexpr int kShardShift = 11;         // 語のデータは、トライのノード番号 2048 個ごとに1ファイル
constexpr float kUnknownConnection = -25;
// 各語について、そこまでのつながり方を上位いくつまで覚えるか。
// 1位だけだと、文節どうしの意味のつながり（最後に足す）で逆転する候補を取りこぼす
constexpr size_t kNBest = 5;
// 登録した語の出やすさ。ふつうの名詞（-8〜-12 程度）より少し出やすくする
constexpr float kUserWordValue = -7;
// 1語の中で直してよい打ち間違いの重みの合計（azooKey の TypoCorrectionGenerator.maxPenalty）
constexpr float kMaxTypoPenalty = 3.5f * 3;

// フリック入力で起きやすい打ち間違い：濁点・半濁点・小書きの付け忘れ（azooKey の directPossibleTypo と同じ表）。
// 「打った文字 → 本当に打ちたかったかもしれない文字と、その重み（大きいほど起きにくい）」
struct TypoOption { char32_t to; float weight; };
const std::unordered_map<char32_t, std::vector<TypoOption>> &typo_table() {
    static const std::unordered_map<char32_t, std::vector<TypoOption>> table = {
        {U'カ', {{U'ガ', 7.0f}}}, {U'キ', {{U'ギ', 3.5f}}}, {U'ク', {{U'グ', 3.5f}}}, {U'ケ', {{U'ゲ', 3.5f}}}, {U'コ', {{U'ゴ', 3.5f}}},
        {U'サ', {{U'ザ', 3.5f}}}, {U'シ', {{U'ジ', 3.5f}}}, {U'ス', {{U'ズ', 3.5f}}}, {U'セ', {{U'ゼ', 3.5f}}}, {U'ソ', {{U'ゾ', 3.5f}}},
        {U'タ', {{U'ダ', 6.0f}}}, {U'チ', {{U'ヂ', 3.5f}}}, {U'ツ', {{U'ッ', 6.0f}, {U'ヅ', 4.5f}}}, {U'テ', {{U'デ', 6.0f}}}, {U'ト', {{U'ド', 4.5f}}},
        {U'ハ', {{U'バ', 4.5f}, {U'パ', 6.0f}}}, {U'ヒ', {{U'ビ', 3.5f}, {U'ピ', 4.5f}}}, {U'フ', {{U'ブ', 3.5f}, {U'プ', 4.5f}}},
        {U'ヘ', {{U'ベ', 3.5f}, {U'ペ', 4.5f}}}, {U'ホ', {{U'ボ', 3.5f}, {U'ポ', 4.5f}}},
        {U'バ', {{U'パ', 3.5f}}}, {U'ビ', {{U'ピ', 3.5f}}}, {U'ブ', {{U'プ', 3.5f}}}, {U'ベ', {{U'ペ', 3.5f}}}, {U'ボ', {{U'ポ', 3.5f}}},
        {U'ヤ', {{U'ャ', 3.5f}}}, {U'ユ', {{U'ュ', 3.5f}}}, {U'ヨ', {{U'ョ', 3.5f}}},
    };
    return table;
}

constexpr int kCidBos = 0;
constexpr int kCidSymbol = 5;
constexpr int kCidProperNoun = 1288;
constexpr int kCidNumber = 1295;
constexpr int kCidEos = 1316;
constexpr int kMidBosEos = 500;
constexpr int kMidGeneral = 501;
constexpr int kMidSmallNumber = 361;

uint16_t read_u16(const unsigned char *p) { return static_cast<uint16_t>(p[0] | (p[1] << 8)); }
uint32_t read_u32(const unsigned char *p) {
    return static_cast<uint32_t>(p[0]) | (static_cast<uint32_t>(p[1]) << 8) |
           (static_cast<uint32_t>(p[2]) << 16) | (static_cast<uint32_t>(p[3]) << 24);
}
uint64_t read_u64(const unsigned char *p) { return read_u32(p) | (static_cast<uint64_t>(read_u32(p + 4)) << 32); }
float read_f32(const unsigned char *p) {
    const uint32_t u = read_u32(p);
    float f;
    std::memcpy(&f, &u, sizeof(f));
    return f;
}

struct Blob {
    const unsigned char *data = nullptr;
    size_t size = 0;
};

struct FileEntry {
    std::string_view name;
    Blob blob;
};

// 1文字目ごとのトライ。ノード番号は 1 が根で、子は連続した番号になる
struct Trie {
    Blob chars;                   // ノード番号 → 文字ID
    // ノード番号 → 最初の子の番号。子は連続しているので、ノード p の子は [first[p], first[p + 1])
    std::vector<uint32_t> first;
    // 語のデータ。ノード番号 2048 個ごとに1つ（shards[node >> kShardShift]）
    std::vector<Blob> shards;

    int child(uint32_t node, uint8_t char_id) const {
        if (static_cast<size_t>(node) + 1 >= first.size()) return -1;
        for (uint32_t c = first[node]; c < first[node + 1]; ++c) {
            if (chars.data[c] == char_id) return static_cast<int>(c);
        }
        return -1;
    }
};

// LOUDS のビット列（上位ビットが先）から、各ノードの子の範囲を作る。
// 1 のビットがノード1つで、その番号は「それより前の 1 の数 + 1」、親の番号は「それより前の 0 の数」。
// 親ごとの子は 0 で区切られて連続して並ぶので、各親の最初の子の番号だけを覚えればよい
Trie build_trie(Blob bits, Blob chars) {
    Trie t;
    t.chars = chars;
    t.first.assign(chars.size + 2, 0);
    t.first[0] = 1;
    uint32_t zeros = 0;
    uint32_t ones = 0;
    bool done = false;
    for (size_t w = 0; w + 8 <= bits.size && !done; w += 8) {
        const uint64_t word = read_u64(bits.data + w);
        for (int b = 63; b >= 0; --b) {
            if ((word >> b) & 1) {
                // 末尾の詰め物
                if (ones + 1 >= chars.size || zeros > chars.size) { done = true; break; }
                ++ones;
            } else {
                if (++zeros > chars.size) { done = true; break; }
                t.first[zeros] = ones + 1;
            }
        }
    }
    // 最後の親の子の終わり。それより後ろの親は子を持たない
    for (size_t p = static_cast<size_t>(zeros) + 1; p < t.first.size(); ++p) t.first[p] = ones + 1;
    return t;
}

struct Word {
    std::string_view text;
    uint16_t lcid, rcid, mid;
    float value;
};

// ある語までのつながり方の1つ
struct Route {
    float total;
    int prev_node;   // 直前の語（文頭なら -1）
    int prev_rank;   // 直前の語の何番目のつながり方か
};

// よい順に kNBest 個までのつながり方。探索では語ごと・位置ごとに大量に作るので、ヒープを使わない
struct Routes {
    Route items[kNBest];
    size_t count = 0;

    size_t size() const { return count; }
    const Route &operator[](size_t i) const { return items[i]; }
    // total のつながり方が入るか。よい順に並べて渡せば、入らなくなった時点で残りも入らない
    bool accepts(float total) const { return count < kNBest || total > items[count - 1].total; }
    // 同じ点数なら先に入れたほうを前にする
    void insert(Route r) {
        if (!accepts(r.total)) return;
        size_t pos = 0;
        while (pos < count && !(items[pos].total < r.total)) ++pos;
        // いっぱいなら最後を押し出す
        for (size_t k = count < kNBest ? count : kNBest - 1; k > pos; --k) items[k] = items[k - 1];
        items[pos] = r;
        if (count < kNBest) ++count;
    }
};

struct Node {
    Word word;
    int start, end;   // 読みの文字の位置
    bool user;        // 利用者が登録した語
    std::string_view fixed_reading;  // 打ち間違いを直して引いた語なら、直したあとの読み（カタカナ）。そうでなければ空
    bool kana_filler = false;        // 辞書の語ではなく、かな1文字をそのまま出すために足したもの
};

// 利用者が登録した語
struct UserWord {
    std::vector<char32_t> reading;  // カタカナ
    std::string word;
};

// 読みの各位置から始まる語を並べたもの
struct Lattice {
    std::vector<char32_t> chars;  // 読み（カタカナ）
    std::deque<std::string> made;  // 語が指す文字列の置き場（足しても場所が変わらない）
    std::vector<Node> nodes;
    std::vector<std::vector<int>> starting;
};

std::string utf8(char32_t cp) {
    std::string s;
    append_utf8(s, cp);
    return s;
}

// 文節の切れ目の判定に使う語の種類（azooKey の DicdataStore.wordTypes）：0 前に付く語、1 内容語、2 後ろに付く語、3 文頭・文末
int word_type(int cid) {
    if (cid == kCidBos || cid == kCidEos) return 3;
    if (cid == 1315 || cid == 6 || (cid >= 557 && cid <= 560)) return 0;
    const bool content = (cid >= 561 && cid < 868) || (cid >= 1283 && cid < 1297) || (cid >= 1306 && cid < 1310) ||
                         (cid >= 11 && cid < 53) || (cid >= 555 && cid < 557) || (cid >= 1281 && cid < 1283) ||
                         cid == 1314 || (cid >= 1 && cid <= 5) || cid == 9;
    return content ? 1 : 2;
}

bool is_clause_boundary(int former_rcid, int latter_lcid) {
    const int latter = word_type(latter_lcid);
    if (latter == 3) return false;
    const int former = word_type(former_rcid);
    if (former == 3) return false;
    if (latter == 0 || latter == 1) return former != 0;
    return false;
}

// 最初の文節が「ニューラルネットワークはとても」のように副詞で終わるのを避けるための補助。
// 副詞の直前が助詞なら、その助詞の後ろ（「〜は」）で切る。
bool is_particle_surface(std::string_view w) {
    static const std::string_view particles[] = {"は", "が", "を", "に", "で", "と", "も", "へ", "や", "の"};
    for (auto p : particles) if (w == p) return true;
    return false;
}

bool is_adverb_surface(std::string_view w) {
    static const std::string_view adverbs[] = {
        "とても", "かなり", "すごく", "非常に", "少し", "ちょっと", "もっと", "あまり",
        "全然", "本当に", "めっちゃ", "大変", "すごい", "随分", "ずいぶん",
    };
    for (auto a : adverbs) if (w == a) return true;
    return false;
}

// カタカナ語の複合語（「ニューラルネットワーク」）の途中で切らないための判定
bool starts_with_katakana(std::string_view w) {
    size_t pos = 0;
    char32_t cp = 0;
    if (!next_codepoint(w, pos, cp)) return false;
    return cp >= 0x30A1 && cp <= 0x30F6;
}

int utf8_chars(std::string_view s) {
    int n = 0;
    for (unsigned char c : s) if ((c & 0xC0) != 0x80) ++n;
    return n;
}

// 「はとても」のように助詞と副詞が1語に入っている場合、副詞の文字数。副詞でなければ 0
int particle_adverb_suffix_chars(std::string_view w) {
    static const std::string_view particles[] = {"は", "が", "を", "に", "で", "と", "も", "へ", "や", "の"};
    static const std::string_view adverbs[] = {
        "とても", "かなり", "すごく", "非常に", "少し", "ちょっと", "もっと", "あまり",
        "全然", "本当に", "めっちゃ", "大変", "すごい", "随分", "ずいぶん",
    };
    for (auto p : particles) {
        if (w.size() < p.size() || w.compare(0, p.size(), p) != 0) continue;
        const std::string_view rest = w.substr(p.size());
        for (auto a : adverbs) if (rest == a) return utf8_chars(a);
    }
    return 0;
}

// 文節の意味（mid）を決めるときに、この語を数えるか
bool counts_for_meaning(const Word &w) {
    auto in = [](int v, int lo, int hi) { return v >= lo && v <= hi; };
    if (in(w.lcid, 895, 1280) || in(w.rcid, 895, 1280)) return true;
    if (in(w.lcid, 1297, 1305) || in(w.rcid, 1297, 1305)) return true;
    return word_type(w.lcid) == 1 || word_type(w.rcid) == 1;
}

bool is_digit(char32_t c) { return (c >= U'0' && c <= U'9') || (c >= 0xFF10 && c <= 0xFF19); }

// 直前に使った読みのラティスと探索の結果（下で定義する）
struct CachedLattice;

}  // namespace

struct jpconv_dict {
    // 辞書のファイルの中身。メモリに写像し（mmap）、使った部分だけが読み込まれるようにする。
    // 写像できない環境では、全部を storage に読み込む
    const unsigned char *data = nullptr;
    size_t size = 0;
    std::vector<unsigned char> storage;
    void *mapped = nullptr;
    size_t mapped_size = 0;

    // 名前は mmap / storage 領域を直接参照し、ソート済み配列＋二分探索で引く（ヒープ確保ゼロ）
    std::vector<FileEntry> files;
    // 文字ID：ASCII (0x00..0x7F) とカタカナ・記号域 (0x3080..0x30FF) は配列直引き、それ以外はハッシュ表
    static constexpr int16_t kInvalidCharId = -1;
    std::array<int16_t, 128> char_id_ascii;
    std::array<int16_t, 128> char_id_kana;
    std::unordered_map<char32_t, uint8_t> char_ids_extra;
    Blob mm;
    std::mutex mutex;
    // 使ったものだけ読み込んで持っておく
    std::unordered_map<char32_t, Trie> tries;
    // 品詞の連接コスト。former ごとの1行（latter → 対数）を、使ったものだけ作る。空なら未読み込み
    std::vector<std::vector<float>> connection_lines = std::vector<std::vector<float>>(kCidSlots);
    std::vector<bool> connection_loaded = std::vector<bool>(kCidSlots, false);
    // 利用者が登録した語（読みの辞書順にソート済み。プレフィックス二分探索で引く）
    std::vector<UserWord> user_words;
    // 最近使った読みのラティス（新しい順）。登録した語を入れ替えたら捨てる。mutex を持っているときだけ触る
    std::vector<std::shared_ptr<CachedLattice>> lattices;

    // search() で再利用するスタンプ付きフラット配列（mutex を持っているときだけ使う）
    std::vector<Routes> ending_slots;
    std::vector<uint32_t> ending_stamp;
    uint32_t search_stamp = 0;
    std::vector<int> active_rcids;

    jpconv_dict() {
        char_id_ascii.fill(kInvalidCharId);
        char_id_kana.fill(kInvalidCharId);
    }
    jpconv_dict(const jpconv_dict &) = delete;
    jpconv_dict &operator=(const jpconv_dict &) = delete;
    ~jpconv_dict() {
#ifndef _WIN32
        if (mapped) munmap(mapped, mapped_size);
#endif
    }

    int find_char_id(char32_t cp) const {
        if (cp < 128) return char_id_ascii[cp];
        if (cp >= 0x3080 && cp < 0x3100) return char_id_kana[cp - 0x3080];
        auto it = char_ids_extra.find(cp);
        return it == char_ids_extra.end() ? kInvalidCharId : it->second;
    }

    void set_char_id(char32_t cp, uint8_t id) {
        if (cp < 128) char_id_ascii[cp] = id;
        else if (cp >= 0x3080 && cp < 0x3100) char_id_kana[cp - 0x3080] = id;
        else char_ids_extra.emplace(cp, id);
    }

    // ファイルを読む。写像できればそれを使い、できなければ全部読み込む
    bool open(const char *path) {
#ifndef _WIN32
        const int fd = ::open(path, O_RDONLY | O_CLOEXEC);
        if (fd < 0) return false;
        struct stat st {};
        if (fstat(fd, &st) == 0 && st.st_size > 0) {
            void *p = mmap(nullptr, static_cast<size_t>(st.st_size), PROT_READ, MAP_PRIVATE, fd, 0);
            if (p != MAP_FAILED) {
                mapped = p;
                mapped_size = static_cast<size_t>(st.st_size);
                data = static_cast<const unsigned char *>(p);
                size = mapped_size;
            }
        }
        ::close(fd);
        if (data) return true;
#endif
        FILE *f = std::fopen(path, "rb");
        if (!f) return false;
        std::fseek(f, 0, SEEK_END);
        const long length = std::ftell(f);
        std::fseek(f, 0, SEEK_SET);
        bool ok = length > 0;
        if (ok) {
            storage.resize(static_cast<size_t>(length));
            ok = std::fread(storage.data(), 1, storage.size(), f) == storage.size();
        }
        std::fclose(f);
        if (!ok) return false;
        data = storage.data();
        size = storage.size();
        return true;
    }

    // 開いてあるファイルの offset バイト目から length バイトを写像する（APK の中の辞書を直接使う）。
    // 写像の始まりはページの境目でなければならないので、手前の境目から写像して、ずれのぶんだけ先を指す
    bool open_fd(int fd, int64_t offset, int64_t length) {
#ifndef _WIN32
        if (fd < 0 || offset < 0 || length <= 0) return false;
        const int64_t page = sysconf(_SC_PAGESIZE);
        const int64_t start = offset - offset % page;
        const size_t skip = static_cast<size_t>(offset - start);
        void *p = mmap(nullptr, static_cast<size_t>(length) + skip, PROT_READ, MAP_PRIVATE, fd, static_cast<off_t>(start));
        if (p == MAP_FAILED) return false;
        mapped = p;
        mapped_size = static_cast<size_t>(length) + skip;
        data = static_cast<const unsigned char *>(p) + skip;
        size = static_cast<size_t>(length);
        return true;
#else
        (void)fd; (void)offset; (void)length;
        return false;
#endif
    }

    Blob file(std::string_view name) const {
        auto it = std::lower_bound(files.begin(), files.end(), name,
                                   [](const FileEntry &e, std::string_view key) { return e.name < key; });
        return (it != files.end() && it->name == name) ? it->blob : Blob{};
    }

    // 1文字目から辞書のファイル名を作る（azooKey の DictionaryBuilder.escapedIdentifier）
    static std::string identifier(char32_t first) {
        char buf[32];
        if (first <= 0xFFFF) {
            std::snprintf(buf, sizeof(buf), "[%04X]", static_cast<unsigned>(first));
        } else {
            const char32_t v = first - 0x10000;
            std::snprintf(buf, sizeof(buf), "[%04X_%04X]", static_cast<unsigned>(0xD800 + (v >> 10)),
                          static_cast<unsigned>(0xDC00 + (v & 0x3FF)));
        }
        return buf;
    }

    const Trie *trie(char32_t first) {
        auto it = tries.find(first);
        if (it != tries.end()) return it->second.chars.size ? &it->second : nullptr;
        const std::string id = identifier(first);
        const Blob bits = file("louds/" + id + ".louds");
        const Blob chars = file("louds/" + id + ".loudschars2");
        Trie t;
        if (bits.size && chars.size) t = build_trie(bits, chars);
        if (t.chars.size) {
            // 語のデータの置き場は、ノードを引くたびに名前から探さずに済むよう、ここでまとめて引いておく
            const size_t n_shards = (t.chars.size >> kShardShift) + 1;
            t.shards.reserve(n_shards);
            for (size_t s = 0; s < n_shards; ++s) t.shards.push_back(file("louds/" + id + std::to_string(s) + ".loudstxt3"));
        }
        const Trie &stored = tries.emplace(first, std::move(t)).first->second;
        return stored.chars.size ? &stored : nullptr;
    }

    // トライのノードに付いている語を取り出す
    static void words_at(const Trie &trie, uint32_t node, std::vector<Word> &out) {
        const size_t shard_index = node >> kShardShift;
        if (shard_index >= trie.shards.size()) return;
        const Blob shard = trie.shards[shard_index];
        if (shard.size < 2) return;
        const uint32_t count = read_u16(shard.data);
        const uint32_t local = node & ((1u << kShardShift) - 1);
        if (local >= count || 2 + static_cast<size_t>(count) * 4 > shard.size) return;
        const size_t begin = read_u32(shard.data + 2 + local * 4);
        const size_t end = local + 1 == count ? shard.size : read_u32(shard.data + 2 + (local + 1) * 4);
        if (begin + 2 > end || end > shard.size) return;
        const unsigned char *p = shard.data + begin;
        const uint32_t n = read_u16(p);
        size_t text = 2 + static_cast<size_t>(n) * 10;
        const size_t size = end - begin;
        if (text > size) return;
        // 文字列の部分はタブ区切りで、最初が読み、続いて語が n 個。空の語は読みと同じ
        auto next_field = [&]() {
            const size_t from = text;
            while (text < size && p[text] != '\t') ++text;
            std::string_view field(reinterpret_cast<const char *>(p + from), text - from);
            if (text < size) ++text;
            return field;
        };
        const std::string_view ruby = next_field();
        for (uint32_t i = 0; i < n; ++i) {
            const unsigned char *e = p + 2 + i * 10;
            const std::string_view word = next_field();
            out.push_back({word.empty() ? ruby : word, read_u16(e), read_u16(e + 2), read_u16(e + 4), read_f32(e + 6)});
        }
    }

    // 品詞の連接コスト（対数）。former ごとに1ファイルで、最初の値が既定値、残りが例外
    float connection(int former, int latter) { return connection_at(connection_line(former), latter); }

    static float connection_at(const std::vector<float> *line, int latter) {
        return line && static_cast<size_t>(latter) < line->size() ? (*line)[latter] : kUnknownConnection;
    }

    // former の行（latter → 連接コスト）。ファイルがなければ空の行、former が範囲外なら nullptr
    const std::vector<float> *connection_line(int former) {
        if (former < 0 || static_cast<size_t>(former) >= connection_lines.size()) return nullptr;
        std::vector<float> &line = connection_lines[former];
        if (!connection_loaded[former]) {
            connection_loaded[former] = true;
            const Blob b = file("cb/" + std::to_string(former) + ".binary");
            if (b.size >= 8) {
                line.assign(kCidSlots, read_f32(b.data + 4));
                for (size_t off = 8; off + 8 <= b.size; off += 8) {
                    const uint32_t key = read_u32(b.data + off);
                    if (key < line.size()) line[key] = read_f32(b.data + off + 4);
                }
            }
        }
        return &line;
    }

    // 文節どうしの意味のつながり（対数）
    float meaning(int former, int latter) const {
        if (former == kMidBosEos || latter == kMidBosEos) return 0;
        const size_t i = static_cast<size_t>(former) * kMidCount + latter;
        return (i + 1) * 4 <= mm.size ? read_f32(mm.data + i * 4) : 0;
    }
};

namespace {

// 読みを辞書検索・キャッシュキー用に正規化する（カタカナ統一・制御文字除去）
std::string normalize_reading(const char *reading) {
    return hiragana_to_katakana(sanitize_field(reading));
}

// 正規化済みカタカナ文字列から読みの各位置で始まる語を集める。
// typo が true なら、打ち間違いを直した読みでも辞書を引く。
// extra は位置ごとの打ち間違いの候補（キーボードで隣のキーを押した場合など）。typo が true のときだけ使う。
// kana_table が false なら、濁点などの付け忘れの表（フリック入力で起きる打ち間違い）は使わず、extra だけで直す
void build_lattice_katakana(jpconv_dict *d, std::string_view katakana, Lattice &L, bool typo = false,
                            const std::vector<std::vector<TypoOption>> *extra = nullptr, bool kana_table = true) {
    std::vector<char32_t> &chars = L.chars;
    {
        size_t pos = 0;
        char32_t cp;
        while (pos < katakana.size() && next_codepoint(katakana, pos, cp)) chars.push_back(cp);
    }
    const int n = static_cast<int>(chars.size());

    std::deque<std::string> &made = L.made;
    std::vector<Node> &nodes = L.nodes;
    std::vector<std::vector<int>> &starting = L.starting;
    starting.assign(n, {});
    std::vector<Word> words;
    std::u32string read_buf;
    if (typo) read_buf.reserve(kMaxWordChars);

    for (int i = 0; i < n; ++i) {
        const int limit = std::min(n, i + kMaxWordChars);
        // penalty は直した打ち間違いの重みの合計、fixed_sv は同一ノードの複数語で使い回す直した読みのキャッシュ
        auto add = [&](Word w, int end, bool user, float penalty, std::string_view &fixed_sv) {
            // 読みの文字数。azooKey の shouldBeRemoved は「読み」の長さで基準を決める（wordCount: data.ruby.count）。
            const size_t length = static_cast<size_t>(std::max(1, end - i));
            if (penalty > 0) {
                // word_chars の UTF-8 文字数カウントは penalty > 0 のときだけ実行する
                size_t word_chars = 0;
                for (unsigned char c : w.text) if ((c & 0xC0) != 0x80) ++word_chars;
                word_chars = std::max<size_t>(1, word_chars);
                // 直した分だけ出にくくする。助詞・助動詞は直すと別の語になりやすいので強めに（azooKey の penaltyRatio）
                const float ratio = (w.lcid >= 147 && w.lcid <= 554) ? 2.5f : 1.0f;
                w.value -= penalty * ratio / static_cast<float>(word_chars);
            }
            // 出にくすぎる語は使わない。読みの短い語ほど厳しくする（azooKey の shouldBeRemoved）
            const float d_value = w.value - kValueThreshold;
            if (d_value < 0 || 2.0f / static_cast<float>(length) > d_value) return;
            std::string_view fixed_reading;
            if (penalty > 0) {
                if (fixed_sv.empty()) {
                    std::string r;
                    r.reserve(read_buf.size() * 3);
                    for (char32_t cp : read_buf) append_utf8(r, cp);
                    made.push_back(std::move(r));
                    fixed_sv = made.back();
                }
                fixed_reading = fixed_sv;
            }
            starting[i].push_back(static_cast<int>(nodes.size()));
            nodes.push_back({w, i, end, user, fixed_reading});
        };
        auto add_plain = [&](Word w, int end, bool user = false) {
            std::string_view empty_sv;
            add(w, end, user, 0, empty_sv);
        };

        // トライをたどる
        if (!typo) {
            // 通常変換（分岐なし）：スタックも文字列複製も使わず直線的にたどる
            const Trie *trie = d->trie(chars[i]);
            if (trie) {
                uint32_t node = 1;
                for (int j = i; j < limit; ++j) {
                    const int id = d->find_char_id(chars[j]);
                    if (id < 0) break;
                    const int child = trie->child(node, static_cast<uint8_t>(id));
                    if (child < 0) break;
                    node = static_cast<uint32_t>(child);
                    words.clear();
                    jpconv_dict::words_at(*trie, node, words);
                    for (const Word &w : words) add_plain(w, j + 1);
                }
            }
        } else {
            // 打ち間違い訂正：単一の read_buf を使い回す再帰 DFS（深さは最大 kMaxWordChars=20）
            auto dfs = [&](auto &&self, const Trie *trie, uint32_t node, int j, float cur_penalty) -> void {
                if (j >= limit) return;
                auto try_char = [&](char32_t c, float weight) {
                    const float penalty = cur_penalty + weight;
                    if (penalty > kMaxTypoPenalty) return;
                    const Trie *t = (j == i) ? d->trie(c) : trie;
                    if (!t) return;
                    const int id = d->find_char_id(c);
                    if (id < 0) return;
                    const int child = t->child(node, static_cast<uint8_t>(id));
                    if (child < 0) return;
                    read_buf.push_back(c);
                    words.clear();
                    jpconv_dict::words_at(*t, static_cast<uint32_t>(child), words);
                    std::string_view fixed_sv;
                    for (const Word &w : words) add(w, j + 1, false, penalty, fixed_sv);
                    self(self, t, static_cast<uint32_t>(child), j + 1, penalty);
                    read_buf.pop_back();
                };
                try_char(chars[j], 0);
                // kana_table と extra の選択肢を重複排除し、重み <= 0 をスキップして試す
                TypoOption opts[32];
                int n_opts = 0;
                auto push_opt = [&](char32_t to, float w) {
                    if (to == chars[j] || !std::isfinite(w) || w <= 0.0f) return;
                    for (int k = 0; k < n_opts; ++k) {
                        if (opts[k].to == to) {
                            if (w < opts[k].weight) opts[k].weight = w;
                            return;
                        }
                    }
                    if (n_opts < 32) opts[n_opts++] = {to, w};
                };
                if (kana_table) {
                    auto options = typo_table().find(chars[j]);
                    if (options != typo_table().end()) {
                        for (const TypoOption &o : options->second) push_opt(o.to, o.weight);
                    }
                }
                if (extra && j < static_cast<int>(extra->size())) {
                    for (const TypoOption &o : (*extra)[j]) push_opt(o.to, o.weight);
                }
                for (int k = 0; k < n_opts; ++k) try_char(opts[k].to, opts[k].weight);
            };
            read_buf.clear();
            dfs(dfs, nullptr, 1, i, 0.0f);
        }

        // 登録した語（ソート済み配列上で 1 文字ずつ範囲を絞るプレフィックス二分探索）
        if (!d->user_words.empty()) {
            auto lo = d->user_words.begin();
            auto hi = d->user_words.end();
            for (int len = 1; i + len <= n && lo < hi; ++len) {
                const char32_t ch = chars[i + len - 1];
                lo = std::lower_bound(lo, hi, ch, [len](const UserWord &u, char32_t c) {
                    return static_cast<int>(u.reading.size()) < len || u.reading[len - 1] < c;
                });
                hi = std::upper_bound(lo, hi, ch, [len](char32_t c, const UserWord &u) {
                    return c < u.reading[len - 1];
                });
                while (lo < hi && static_cast<int>(lo->reading.size()) == len) {
                    add_plain({lo->word, kCidProperNoun, kCidProperNoun, kMidGeneral, kUserWordValue}, i + len, true);
                    ++lo;
                }
            }
        }
        // 1文字はそのままでも出せるようにする（かなは ひらがな・カタカナ、それ以外はその文字）
        const char32_t c = chars[i];
        if (c >= 0x30A1 && c <= 0x30F6) {
            const size_t before = nodes.size();
            made.push_back(utf8(c - 0x60));
            add_plain({made.back(), kCidProperNoun, kCidProperNoun, kMidGeneral, -13}, i + 1);
            made.push_back(utf8(c));
            add_plain({made.back(), kCidProperNoun, kCidProperNoun, kMidGeneral, -14}, i + 1);
            for (size_t k = before; k < nodes.size(); ++k) nodes[k].kana_filler = true;
        } else {
            made.push_back(utf8(c));
            const uint16_t cid = (c < 0x3040 && !is_digit(c)) ? kCidSymbol : kCidProperNoun;
            add_plain({made.back(), cid, cid, kMidGeneral, -14}, i + 1);
        }
        // 数字の並びは1語として扱う
        if (is_digit(c) && (i == 0 || !is_digit(chars[i - 1]))) {
            int j = i;
            std::string digits;
            while (j < n && is_digit(chars[j])) append_utf8(digits, chars[j++]);
            if (j - i > 1) {
                made.push_back(std::move(digits));
                add_plain({made.back(), kCidNumber, kCidNumber, kMidSmallNumber, -14}, j);
            }
        }
    }
}

void build_lattice(jpconv_dict *d, const char *reading, Lattice &L, bool typo = false,
                   const std::vector<std::vector<TypoOption>> *extra = nullptr, bool kana_table = true) {
    const std::string katakana = normalize_reading(reading);
    build_lattice_katakana(d, katakana, L, typo, extra, kana_table);
}

}  // namespace

namespace {

// 最後の文字がひらがなか（「背景に」のように助詞まで含んだ語）
bool ends_with_hiragana(std::string_view t) {
    size_t pos = 0;
    char32_t cp = 0;
    while (pos < t.size()) {
        if (!next_codepoint(t, pos, cp)) return false;
    }
    return cp >= 0x3041 && cp <= 0x3096;
}

// 活用の途中（連用形・未然形）でよく終わる文字で終わっているか（「連絡さ」「変更し」「食べ」）。
// 「て」「た」「い」などで終わる語は、それで言い切れることが多いので含めない
bool ends_mid_inflection(std::string_view t) {
    size_t pos = 0;
    char32_t cp = 0;
    while (pos < t.size()) {
        if (!next_codepoint(t, pos, cp)) return false;
    }
    static const std::u32string stems = U"さしせきぎちにびみりえけげねべめれ";
    return stems.find(cp) != std::u32string::npos;
}

inline bool matches_at(std::string_view text, size_t off, std::string_view w) {
    if (w.empty()) return off <= text.size();
    return off + w.size() <= text.size() && std::memcmp(text.data() + off, w.data(), w.size()) == 0;
}

// 読みの最後まで届いたつながり方1つ。候補の文字列は、使うものだけ取り出す
struct Ranked {
    Route last;
    float score;  // つながり方の点数に、文節どうしの意味のつながりを足したもの
    int typos;    // 打ち間違いを直して引いた語の数
};

struct SearchResult {
    std::vector<Routes> routes;  // 語ごとの「そこまでのよいつながり方」
    std::vector<Ranked> ranked;  // 点数の高い順
};

// last までの語の並び（先頭から）
void route_path(const SearchResult &s, Route last, std::vector<int> &path) {
    path.clear();
    for (Route r = last; r.prev_node >= 0; r = s.routes[r.prev_node][r.prev_rank]) path.push_back(r.prev_node);
    std::reverse(path.begin(), path.end());
}

// 並べた語から、読み全体をつなぐ候補を点数の高い順に出す。
// starting は読みの各位置から始まる語（区切りを決めて探し直すときは、その区切りをまたぐ語を除いたもの）
SearchResult search(jpconv_dict *d, const Lattice &L, const std::vector<std::vector<int>> &starting) {
    const std::vector<Node> &nodes = L.nodes;
    const int n = static_cast<int>(L.chars.size());
    SearchResult s;
    s.routes.resize(nodes.size());
    if (n == 0) return s;

    // 終了位置ごとのノード一覧（CSR 形式のフラット配列で構築し、位置ごとのハッシュ確保を避ける）
    std::vector<int> end_counts(static_cast<size_t>(n) + 1, 0);
    size_t total_active = 0;
    for (int i = 0; i < n; ++i) {
        for (int index : starting[i]) {
            const int e = nodes[index].end;
            if (e > 0 && e <= n) {
                ++end_counts[e];
                ++total_active;
            }
        }
    }
    std::vector<int> end_offsets(static_cast<size_t>(n) + 2, 0);
    for (int e = 0; e <= n; ++e) end_offsets[e + 1] = end_offsets[e] + end_counts[e];
    std::vector<int> end_nodes(total_active);
    std::vector<int> cursor(end_offsets.begin(), end_offsets.begin() + static_cast<ptrdiff_t>(n) + 1);
    for (int i = 0; i < n; ++i) {
        for (int index : starting[i]) {
            const int e = nodes[index].end;
            if (e > 0 && e <= n) end_nodes[cursor[e]++] = index;
        }
    }

    // 前から順に、各語について「そこまでのよいつながり方」を kNBest 個ずつ決める。
    // 同じ位置で終わる語の品詞ごとの集約にはスタンプ付きフラット配列（rcid ∈ [0, kCidSlots)）を再利用する
    if (d->ending_slots.size() < kCidSlots) {
        d->ending_slots.resize(kCidSlots);
        d->ending_stamp.assign(kCidSlots, 0);
        d->search_stamp = 0;
    }
    auto &slots = d->ending_slots;
    auto &stamps = d->ending_stamp;
    auto &active = d->active_rcids;

    auto next_stamp = [&]() -> uint32_t {
        if (++d->search_stamp == 0) {
            std::fill(stamps.begin(), stamps.end(), 0);
            d->search_stamp = 1;
        }
        return d->search_stamp;
    };

    auto gather_ending = [&](int pos) {
        const uint32_t st = next_stamp();
        active.clear();
        if (pos == 0) {
            stamps[kCidBos] = st;
            slots[kCidBos].count = 0;
            slots[kCidBos].insert({0, -1, 0});
            active.push_back(kCidBos);
            return;
        }
        for (int p = end_offsets[pos]; p < end_offsets[pos + 1]; ++p) {
            const int index = end_nodes[p];
            const Routes &mine = s.routes[index];
            if (mine.size() == 0) continue;
            const int rcid = nodes[index].word.rcid;
            if (rcid < 0 || rcid >= kCidSlots) continue;
            if (stamps[rcid] != st) {
                stamps[rcid] = st;
                slots[rcid].count = 0;
                active.push_back(rcid);
            }
            Routes &out_routes = slots[rcid];
            for (size_t rank = 0; rank < mine.size(); ++rank) {
                if (!out_routes.accepts(mine[rank].total)) break;
                out_routes.insert({mine[rank].total, index, static_cast<int>(rank)});
            }
        }
    };

    // この位置で終わるつながり方を、品詞の連接コストの行と組にして並べたもの（語ごとに引き直さない）
    struct Group { const std::vector<float> *line; const Routes *routes; };
    std::vector<Group> groups;
    for (int i = 0; i < n; ++i) {
        gather_ending(i);
        if (active.empty()) continue;
        groups.clear();
        for (int rcid : active) groups.push_back({d->connection_line(rcid), &slots[rcid]});
        for (int index : starting[i]) {
            const Node &node = nodes[index];
            Routes &mine = s.routes[index];
            for (const Group &g : groups) {
                const Routes &routes = *g.routes;
                const float step = jpconv_dict::connection_at(g.line, node.word.lcid) + node.word.value;
                for (size_t k = 0; k < routes.size(); ++k) {
                    const Route &r = routes[k];
                    // よい順に並んでいるので、これが入らなければ残りも入らない
                    if (!mine.accepts(r.total + step)) break;
                    mine.insert({r.total + step, r.prev_node, r.prev_rank});
                }
            }
        }
    }

    // 最後まで届いたつながり方ごとに1候補。文節どうしの意味のつながりを足して並べる（azooKey の processClauseCandidate）
    gather_ending(n);
    std::vector<int> path;
    for (int rcid : active) {
        const Routes &finals = slots[rcid];
        for (size_t k = 0; k < finals.size(); ++k) {
            const Route &last = finals[k];
            route_path(s, last, path);
            int typos = 0;
            float meaning = 0;
            int last_mid = kMidBosEos;   // 直前までの文節の意味
            int clause_mid = kMidBosEos; // いまの文節の意味
            bool clause_empty = true;
            int prev_rcid = kCidBos;
            for (int index : path) {
                const Word &w = nodes[index].word;
                if (!nodes[index].fixed_reading.empty()) ++typos;
                if (clause_empty || !is_clause_boundary(prev_rcid, w.lcid)) {
                    if ((clause_mid == kMidBosEos && w.mid != kMidBosEos) || counts_for_meaning(w)) clause_mid = w.mid;
                } else {
                    meaning += d->meaning(last_mid, clause_mid);
                    last_mid = clause_mid;
                    clause_mid = counts_for_meaning(w) ? w.mid : kMidBosEos;
                }
                clause_empty = false;
                prev_rcid = w.rcid;
            }
            meaning += d->meaning(last_mid, clause_mid);
            s.ranked.push_back({last, last.total + meaning, typos});
        }
    }
    std::stable_sort(s.ranked.begin(), s.ranked.end(), [](const Ranked &a, const Ranked &b) { return a.score > b.score; });
    return s;
}

SearchResult search(jpconv_dict *d, const Lattice &L) { return search(d, L, L.starting); }

// 直前に使った読みのラティスと、読み全体をつないだ探索の結果。
// 1回の打鍵のうちに、同じ読みを何度も引く（辞書の候補、確かめ直しの採点、文節の切れ目、表記の対応付け）。
// そのたびにトライをたどって語を集め直さないよう、最近の読みのぶんを覚えておく。
// 打ち間違いを直す引き方（位置ごとの候補が毎回違う）は覚えない
struct CachedLattice {
    std::string reading;  // 正規化済み（カタカナ統一・制御文字除去）
    Lattice L;
    bool searched = false;
    SearchResult s;
};

// 覚えておく読みの数。withTypoCorrection（最大 6 候補）で元読みが追い出されないよう 8 とする
constexpr size_t kLatticeCache = 8;

// reading のラティス。mutex を持って呼ぶ。返したものは、次にこの関数を呼んでも（押し出されても）使える
std::shared_ptr<CachedLattice> cached_lattice(jpconv_dict *d, const char *reading) {
    const std::string key = normalize_reading(reading);
    auto &cache = d->lattices;
    for (size_t i = 0; i < cache.size(); ++i) {
        if (cache[i]->reading != key) continue;
        if (i > 0) std::rotate(cache.begin(), cache.begin() + i, cache.begin() + i + 1);
        return cache.front();
    }
    auto c = std::make_shared<CachedLattice>();
    c->reading = key;
    build_lattice_katakana(d, c->reading, c->L);
    if (cache.size() >= kLatticeCache) cache.pop_back();
    cache.insert(cache.begin(), c);
    return c;
}

// 読み全体をつないだ探索の結果（必要になったときに1回だけ求める）
const SearchResult &cached_search(jpconv_dict *d, CachedLattice &c) {
    if (!c.searched) {
        c.s = search(d, c.L);
        c.searched = true;
    }
    return c.s;
}

// 候補の表記だけ
std::string candidate_text(const Lattice &L, const SearchResult &s, const Ranked &r, std::vector<int> &path) {
    route_path(s, r.last, path);
    std::string text;
    for (int index : path) text.append(L.nodes[index].word.text);
    return text;
}

// 候補の読みだけ（打ち間違い訂正の結果を取り出すときに不要な表記や品詞配列を作らない）
std::string candidate_reading(const Lattice &L, const SearchResult &s, const Ranked &r) {
    std::vector<int> path;
    route_path(s, r.last, path);
    std::string reading;
    reading.reserve(L.chars.size() * 3);
    for (int index : path) {
        const Node &node = L.nodes[index];
        if (node.fixed_reading.empty()) {
            for (int k = node.start; k < node.end; ++k) append_utf8(reading, L.chars[k]);
        } else {
            reading.append(node.fixed_reading);
        }
    }
    return reading;
}

// 語の並びの、最初の文節の終わり（読みの文字数）。切れ目がなければ 0。
// glue_fillers：辞書にないかなを1文字ずつ並べた部分の前後では切らない。変換結果を語の並びとして読んだときは、
// 辞書にないかなの語（「もふもふ」など）が1文字ずつの並びになるので、その途中を文節の切れ目にしないために使う
int first_clause_end_of(const Lattice &L, const std::vector<int> &path, bool glue_fillers) {
    for (size_t k = 0; k + 1 < path.size(); ++k) {
        const Node &cur = L.nodes[path[k]];
        const Node &nxt = L.nodes[path[k + 1]];
        if (!is_clause_boundary(cur.word.rcid, nxt.word.lcid)) continue;
        if (glue_fillers && (cur.kana_filler || nxt.kana_filler)) continue;
        // 「ニューらる|ネット」のように、1文字の語尾のあとにカタカナ語が続く場合は
        // まだ複合語の途中なので、最初の文節として切らない
        if (utf8_chars(cur.word.text) == 1 && starts_with_katakana(nxt.word.text)) continue;
        // 「〜はとても」の「とても」は次の述語側なので、助詞の後ろで切る
        if (k > 0 && is_adverb_surface(cur.word.text) && is_particle_surface(L.nodes[path[k - 1]].word.text)) {
            return L.nodes[path[k - 1]].end;
        }
        // 辞書が「はとても」を1語にしている場合は、副詞の文字数ぶん戻す
        if (const int cut = particle_adverb_suffix_chars(cur.word.text); cut > 0) {
            return cur.end - cut;
        }
        return cur.end;
    }
    return 0;
}

}  // namespace

namespace jpconv {

std::vector<DictScore> dict_score(jpconv_dict *d, const char *reading, const std::vector<std::string> &texts) {
    std::vector<DictScore> out(texts.size(), DictScore{false, 0, 0});
    if (!d || !reading) return out;
    std::lock_guard<std::mutex> lock(d->mutex);
    const auto cached = cached_lattice(d, reading);
    const Lattice &L = cached->L;
    const int n = static_cast<int>(L.chars.size());
    if (n == 0) return out;

    // 「読みの i 文字目まで・候補の off バイト目まで・最後の語の品詞」ごとに、いちばんよい点数を持つ
    struct State { float total; int user_words; };
    struct AtEntry { size_t off; int rcid; State state; };
    auto key = [](size_t off, int rcid) { return (static_cast<uint64_t>(off) << 16) | static_cast<uint64_t>(rcid); };

    std::vector<AtEntry> entries;
    std::vector<int> matched;
    for (size_t t = 0; t < texts.size(); ++t) {
        const std::string_view text = texts[t];
        std::vector<std::unordered_map<uint64_t, State>> at(n + 1);
        at[0][key(0, kCidBos)] = {0, 0};
        for (int i = 0; i < n; ++i) {
            if (at[i].empty()) continue;
            // off ごとにグルーピングし、文字列照合（L.starting[i] 全走査）を off につき 1 回だけ行う
            entries.clear();
            entries.reserve(at[i].size());
            for (const auto &[k, state] : at[i]) {
                entries.push_back({static_cast<size_t>(k >> 16), static_cast<int>(k & 0xFFFF), state});
            }
            std::sort(entries.begin(), entries.end(),
                      [](const AtEntry &a, const AtEntry &b) { return a.off < b.off; });
            for (size_t g = 0; g < entries.size();) {
                const size_t off = entries[g].off;
                size_t g_end = g + 1;
                while (g_end < entries.size() && entries[g_end].off == off) ++g_end;

                matched.clear();
                for (int index : L.starting[i]) {
                    const std::string_view w = L.nodes[index].word.text;
                    if (matches_at(text, off, w)) matched.push_back(index);
                }
                if (!matched.empty()) {
                    for (size_t e = g; e < g_end; ++e) {
                        const auto *line = d->connection_line(entries[e].rcid);
                        const State &st = entries[e].state;
                        for (int index : matched) {
                            const Node &node = L.nodes[index];
                            const State next{st.total + jpconv_dict::connection_at(line, node.word.lcid) + node.word.value,
                                             st.user_words + (node.user ? 1 : 0)};
                            auto [it, inserted] = at[node.end].try_emplace(key(off + node.word.text.size(), node.word.rcid), next);
                            if (!inserted && next.total > it->second.total) it->second = next;
                        }
                    }
                }
                g = g_end;
            }
        }
        for (const auto &[k, state] : at[n]) {
            if (static_cast<size_t>(k >> 16) != text.size()) continue;
            if (!out[t].aligned || state.total > out[t].score) out[t] = {true, state.total, state.user_words};
        }
    }
    return out;
}

}  // namespace jpconv

namespace {

// 開いた辞書の中身（d->data）を読んで使えるようにする。opened は開けたかどうか。読めなければ d を捨てて nullptr
jpconv_dict *finish_load(jpconv_dict *d, bool opened) {
    bool ok = opened && d->size > 16;
    // 形式：「JPDICT1\0」、ファイル数(u32)、[名前の長さ(u16)、名前、位置(u64)、大きさ(u64)]…、中身
    const unsigned char *p = d->data;
    ok = ok && std::memcmp(p, "JPDICT1", 8) == 0;
    if (ok) {
        const uint32_t n = read_u32(p + 8);
        d->files.reserve(n);
        size_t off = 12;
        for (uint32_t i = 0; i < n && ok; ++i) {
            if (off + 2 > d->size) { ok = false; break; }
            const size_t len = read_u16(p + off);
            off += 2;
            if (off + len + 16 > d->size) { ok = false; break; }
            std::string_view name(reinterpret_cast<const char *>(p + off), len);
            off += len;
            const uint64_t pos = read_u64(p + off);
            const uint64_t sz = read_u64(p + off + 8);
            off += 16;
            if (pos + sz > d->size) { ok = false; break; }
            d->files.push_back({name, Blob{p + pos, static_cast<size_t>(sz)}});
        }
        if (ok) {
            std::sort(d->files.begin(), d->files.end(),
                      [](const FileEntry &a, const FileEntry &b) { return a.name < b.name; });
        }
    }
    const Blob chid = ok ? d->file("louds/charID.chid") : Blob{};
    d->mm = ok ? d->file("mm.binary") : Blob{};
    if (!chid.size || !d->mm.size) {
        delete d;
        return nullptr;
    }
    // 文字ID：このファイルの何文字目か
    std::string_view s(reinterpret_cast<const char *>(chid.data), chid.size);
    size_t pos = 0;
    char32_t cp;
    for (int id = 0; pos < s.size() && id < 256 && next_codepoint(s, pos, cp); ++id) {
        d->set_char_id(cp, static_cast<uint8_t>(id));
    }
    return d;
}

}  // namespace

extern "C" {

jpconv_dict *jpconv_dict_load(const char *path) {
    // パスがなければ空の辞書（登録した語だけを使う）
    if (!path || !*path) return new jpconv_dict();
    auto *d = new jpconv_dict();
    return finish_load(d, d->open(path));
}

jpconv_dict *jpconv_dict_load_fd(int fd, int64_t offset, int64_t length) {
    auto *d = new jpconv_dict();
    return finish_load(d, d->open_fd(fd, offset, length));
}

void jpconv_dict_free(jpconv_dict *d) { delete d; }

int jpconv_dict_set_user_words(jpconv_dict *d, const char *const *readings, const char *const *words, int n) {
    if (!d || n < 0 || (n > 0 && (!readings || !words))) return JPCONV_ERR_INVALID;
    std::lock_guard<std::mutex> lock(d->mutex);
    // 登録した語を指しているラティスは使えなくなる
    d->lattices.clear();
    d->user_words.clear();
    d->user_words.reserve(static_cast<size_t>(n));
    for (int i = 0; i < n; ++i) {
        if (!readings[i] || !words[i]) continue;
        UserWord u;
        u.word = sanitize_field(words[i]);
        const std::string katakana = normalize_reading(readings[i]);
        size_t pos = 0;
        char32_t cp;
        while (pos < katakana.size() && next_codepoint(katakana, pos, cp)) u.reading.push_back(cp);
        if (u.word.empty() || u.reading.empty()) continue;
        d->user_words.push_back(std::move(u));
    }
    std::sort(d->user_words.begin(), d->user_words.end(),
              [](const UserWord &a, const UserWord &b) { return a.reading < b.reading; });
    return static_cast<int>(d->user_words.size());
}

int jpconv_dict_correct_reading(jpconv_dict *d, const char *reading, char *out, int out_size, float *margin) {
    return jpconv_dict_correct_reading_ex(d, reading, nullptr, nullptr, nullptr, 0, 1, out, out_size, margin);
}

int jpconv_dict_correct_reading_ex(jpconv_dict *d, const char *reading,
                                   const int *positions, const uint32_t *chars, const float *weights, int n_options,
                                   int use_kana_table,
                                   char *out, int out_size, float *margin) {
    if (!d || !reading || !out || out_size <= 0) return JPCONV_ERR_INVALID;
    if (n_options < 0 || (n_options > 0 && (!positions || !chars || !weights))) return JPCONV_ERR_INVALID;
    std::vector<std::vector<TypoOption>> extra;
    for (int k = 0; k < n_options; ++k) {
        if (positions[k] < 0 || positions[k] > 4096) continue;
        // 0 以下の重みや NaN/Inf は探索爆発を防ぐため無視する
        if (!std::isfinite(weights[k]) || weights[k] <= 0.0f) continue;
        if (static_cast<size_t>(positions[k]) >= extra.size()) extra.resize(positions[k] + 1);
        char32_t c = chars[k];
        // 辞書の読みはカタカナ
        if (c >= 0x3041 && c <= 0x3096) c += 0x60;
        auto &slot = extra[positions[k]];
        bool merged = false;
        for (TypoOption &o : slot) {
            if (o.to == c) {
                if (weights[k] < o.weight) o.weight = weights[k];
                merged = true;
                break;
            }
        }
        if (!merged) slot.push_back({c, weights[k]});
    }
    std::lock_guard<std::mutex> lock(d->mutex);
    Lattice L;
    // 直し方が1つもなければ、辞書を引くまでもない
    if (extra.empty() && !use_kana_table) return 0;
    build_lattice(d, reading, L, true, extra.empty() ? nullptr : &extra, use_kana_table != 0);
    if (L.chars.empty()) return 0;
    const SearchResult s = search(d, L);
    if (s.ranked.empty() || s.ranked[0].typos == 0) return 0;
    // 直さない読み方のうち一番よいものとの点数の差が、直す根拠の強さ。
    // 直さない読み方が上位に1つも残っていなければ、十分に強いものとして扱う
    if (margin) {
        *margin = 100;
        for (const Ranked &r : s.ranked) {
            if (r.typos > 0) continue;
            *margin = s.ranked[0].score - r.score;
            break;
        }
    }
    const std::string fixed = candidate_reading(L, s, s.ranked[0]);
    if (static_cast<int>(fixed.size()) + 1 > out_size) return JPCONV_ERR_BUFFER;
    std::memcpy(out, fixed.c_str(), fixed.size() + 1);
    return 1;
}

int jpconv_dict_convert(jpconv_dict *d, const char *reading,
                        char *out, int out_size, float *scores, int max_candidates) {
    if (!d || !reading || !out || out_size <= 0 || max_candidates <= 0) return JPCONV_ERR_INVALID;
    std::lock_guard<std::mutex> lock(d->mutex);

    const auto cached = cached_lattice(d, reading);
    const Lattice &L = cached->L;
    if (L.chars.empty()) return 0;
    const SearchResult &s = cached_search(d, *cached);

    std::unordered_set<std::string> seen;
    std::vector<int> path;
    int count = 0;
    int written = 0;
    for (const Ranked &r : s.ranked) {
        if (count >= max_candidates) break;
        std::string text = candidate_text(L, s, r, path);
        if (text.empty() || seen.count(text)) continue;
        const int need = static_cast<int>(text.size()) + 1;
        if (written + need > out_size) return JPCONV_ERR_BUFFER;
        std::memcpy(out + written, text.c_str(), need);
        written += need;
        if (scores) scores[count] = r.score;
        ++count;
        seen.insert(std::move(text));
    }
    return count;
}

// 予測を語の途中の切れ目で区切るときに許す、辞書の点数の悪化（その切れ目で区切ると決めて探し直したときの差）。
// 「天気｜です」で約4、「背景｜には」で約6。「金曜｜日」は約9、「小｜学生」の類はもっと大きいので区切らない
constexpr float kWordEndMaxLoss = 8.0f;
// zenz が次の文字をほとんど決めかねている（確率がこれ未満）位置では、辞書の点数の悪化をここまで許す
constexpr float kSureCutConfidence = 0.2f;
constexpr float kSureCutMaxLoss = 15.0f;

int jpconv_dict_word_end(jpconv_dict *d, const char *reading, int from) {
    return jpconv_dict_word_end_at(d, reading, from, nullptr, nullptr, 0);
}

int jpconv_dict_word_end_at(jpconv_dict *d, const char *reading, int from,
                            const int *cuts, const float *cut_confidence, int n_cuts) {
    if (!d || !reading || from < 0 || n_cuts < 0 || (n_cuts > 0 && (!cuts || !cut_confidence))) return JPCONV_ERR_INVALID;
    std::lock_guard<std::mutex> lock(d->mutex);
    const auto cached = cached_lattice(d, reading);
    const Lattice &L = cached->L;
    const int n = static_cast<int>(L.chars.size());
    if (n == 0 || from >= n) return n;
    const SearchResult &best = cached_search(d, *cached);
    if (best.ranked.empty()) return n;
    std::vector<int> path;
    route_path(best, best.ranked[0].last, path);
    const float best_score = best.ranked[0].score;
    size_t i = 0;
    while (i < path.size() && L.nodes[path[i]].end <= from) ++i;
    if (i == path.size()) return n;
    // from がちょうど語の切れ目なら、打った読みで語はもう完結している。語までの予測は出さない
    if (i == 0 ? from == 0 : L.nodes[path[i - 1]].end == from) return from;

    // 辞書には「天気です」「背景には」「ありがとうございます」のようなまとまりも1語で入っている。
    // そこで、語の始まりから見て from 以降の位置のうち、漢字などの内容語で終わり（ひらがなで終わる「背景に」は除く）、
    // 直後に助詞・助動詞などの後ろに付く語が続き、そこで区切っても辞書の点数がほとんど悪くならない最も手前を終わりにする。
    // それが from なら、打った読みで語が完結している（「てんき｜が」）
    const int start = i == 0 ? 0 : L.nodes[path[i - 1]].end;
    const int orig_end = L.nodes[path[i]].end;
    int end = orig_end;
    auto has_kanji = [](std::string_view t) {
        size_t pos = 0;
        char32_t cp;
        while (pos < t.size() && next_codepoint(t, pos, cp)) {
            if ((cp >= 0x4E00 && cp <= 0x9FFF) || cp == U'々') return true;
        }
        return false;
    };
    auto followed_by_function_word = [&](int e) {
        for (int index : L.starting[e]) {
            if (word_type(L.nodes[index].word.lcid) == 2) return true;
        }
        return false;
    };
    // e で区切ることにしたときの、読み全体の最もよい点数（e をまたぐ語を除いて探し直す）
    auto best_with_boundary = [&](int e) {
        std::vector<std::vector<int>> starting(L.starting.size());
        for (size_t k = 0; k < L.starting.size(); ++k) {
            for (int index : L.starting[k]) {
                const Node &node = L.nodes[index];
                if (!(node.start < e && e < node.end)) starting[k].push_back(index);
            }
        }
        const SearchResult cs = search(d, L, starting);
        return cs.ranked.empty() ? -INFINITY : cs.ranked[0].score;
    };
    std::vector<int> shorter;
    for (int index : L.starting[start]) {
        const Node &node = L.nodes[index];
        if (node.end < from || node.end >= end) continue;
        if (word_type(node.word.lcid) != 1 || !has_kanji(node.word.text) || ends_with_hiragana(node.word.text)) continue;
        if (followed_by_function_word(node.end)) shorter.push_back(node.end);
    }
    std::sort(shorter.begin(), shorter.end());
    shorter.erase(std::unique(shorter.begin(), shorter.end()), shorter.end());
    for (int e : shorter) {
        const float loss = best_score - best_with_boundary(e);
        if (loss <= kWordEndMaxLoss) {
            end = e;
            break;
        }
    }
    if (end == from) return from;
    // 語の切れ目らしい位置（cuts。zenz が次の文字を決めかねた位置）が、ここまでで決めた終わりより手前にあり、
    // 辞書で見ても区切って不自然でなければ、そこで止める（「りょうり｜にん」：zenz は「料理」の次を決めかねていて
    // （0.10）、辞書だけだと「料理人」まで伸びる）。zenz がほとんど決めかねている位置ほど、辞書の点数の悪化を広く許す
    // （「料理｜人」の悪化は約11、「小｜学生」は約10 で、辞書だけでは分けられない。zenz の確信は 0.10 と 0.36 で分かれる）
    if (n_cuts > 0) {
        std::vector<std::pair<int, float>> cs;
        cs.reserve(static_cast<size_t>(n_cuts));
        for (int k = 0; k < n_cuts; ++k) cs.push_back({cuts[k], cut_confidence[k]});
        std::sort(cs.begin(), cs.end());
        for (const auto &[cut, confidence] : cs) {
            if (cut < from || cut >= end || cut <= start || L.chars[cut - 1] == U'ッ') continue;
            const float max_loss = confidence < kSureCutConfidence ? kSureCutMaxLoss : kWordEndMaxLoss;
            if (best_score - best_with_boundary(cut) <= max_loss) {
                end = cut;
                break;
            }
        }
        if (end == from) return from;
    }
    // 活用の途中で終わる語は、すぐ後ろの短い助詞・助動詞（「変更し｜たい」）や、読みの「て・で・た・だ」まで
    // （「ご連絡さ｜せていただきます」→「ご連絡させて」）を含める
    if (end == orig_end && ends_mid_inflection(L.nodes[path[i]].word.text) && i + 1 < path.size() &&
        word_type(L.nodes[path[i + 1]].word.lcid) == 2) {
        const int next_end = L.nodes[path[i + 1]].end;
        if (next_end - end <= 2) {
            end = next_end;
        } else {
            // 後ろの語が長い（「せていただきます」）ときは、読みの「て・で・た・だ」までを含める
            for (int k = end; k < std::min(end + 3, next_end); ++k) {
                const char32_t ch = L.chars[k];
                if (ch == U'テ' || ch == U'デ' || ch == U'タ' || ch == U'ダ') { end = k + 1; break; }
            }
        }
    }
    // 促音で終わる位置では切らない
    while (end < n && L.chars[end - 1] == U'ッ') {
        int next = n;
        for (int index : L.starting[end]) next = std::min(next, L.nodes[index].end);
        end = next;
    }
    return end;
}

namespace {

// text を読みの語の並びとして読んだとき、読みの先頭 prefix 文字ぶんに当たる表記の長さ（バイト）。対応が付かなければ -1。
// prefix の位置をまたぐ語は使わない（その位置で表記を分けられる読み方だけを見る）。
// 読み全体が対応付く読み方を優先する。付かないとき（読みにない句読点が末尾に付いている、後ろに辞書にない語がある）は、
// 先頭 prefix 文字ぶんだけが対応付く読み方のうち、いちばんよいものを使う
int align_prefix(jpconv_dict *d, const Lattice &L, std::string_view text, int prefix) {
    const int n = static_cast<int>(L.chars.size());
    if (prefix <= 0 || prefix >= n) return -1;
    // 「読みの i 文字目まで・表記の off バイト目まで・最後の語の品詞」ごとに、いちばんよい点数と、prefix での表記の位置
    struct State { float total; int cut; };
    struct AtEntry { size_t off; int rcid; State state; };
    auto key = [](size_t off, int rcid) { return (static_cast<uint64_t>(off) << 16) | static_cast<uint64_t>(rcid); };
    std::vector<std::unordered_map<uint64_t, State>> at(n + 1);
    at[0][key(0, kCidBos)] = {0, -1};
    std::vector<AtEntry> entries;
    std::vector<int> matched;
    for (int i = 0; i < n; ++i) {
        // prefix をまたぐ語は禁止しているため、at[prefix] が空なら先頭 prefix 文字の対応自体が不可能
        if (i == prefix && at[prefix].empty()) return -1;
        if (at[i].empty()) continue;
        entries.clear();
        entries.reserve(at[i].size());
        for (const auto &[k, state] : at[i]) {
            entries.push_back({static_cast<size_t>(k >> 16), static_cast<int>(k & 0xFFFF), state});
        }
        std::sort(entries.begin(), entries.end(),
                  [](const AtEntry &a, const AtEntry &b) { return a.off < b.off; });
        for (size_t g = 0; g < entries.size();) {
            const size_t off = entries[g].off;
            size_t g_end = g + 1;
            while (g_end < entries.size() && entries[g_end].off == off) ++g_end;

            matched.clear();
            for (int index : L.starting[i]) {
                const Node &node = L.nodes[index];
                if (node.start < prefix && prefix < node.end) continue;
                const std::string_view w = node.word.text;
                if (!w.empty() && matches_at(text, off, w)) matched.push_back(index);
            }
            if (!matched.empty()) {
                for (size_t e = g; e < g_end; ++e) {
                    const auto *line = d->connection_line(entries[e].rcid);
                    const State &st = entries[e].state;
                    for (int index : matched) {
                        const Node &node = L.nodes[index];
                        const size_t next_off = off + node.word.text.size();
                        const State next{st.total + jpconv_dict::connection_at(line, node.word.lcid) + node.word.value,
                                         node.end == prefix ? static_cast<int>(next_off) : st.cut};
                        auto [it, inserted] = at[node.end].try_emplace(key(next_off, node.word.rcid), next);
                        if (!inserted && next.total > it->second.total) it->second = next;
                    }
                }
            }
            g = g_end;
        }
    }
    int cut = -1;
    float best = -INFINITY;
    for (const auto &[k, state] : at[n]) {
        if (static_cast<size_t>(k >> 16) != text.size() || state.total <= best) continue;
        best = state.total;
        cut = state.cut;
    }
    if (cut >= 0) return cut;
    for (const auto &[k, state] : at[prefix]) {
        if (state.total <= best) continue;
        best = state.total;
        cut = state.cut;
    }
    return cut;
}

}  // namespace

int jpconv_dict_align_prefix(jpconv_dict *d, const char *reading, int prefix_chars,
                             const char *const *texts, int n_texts, int *offsets) {
    if (!d || !reading || prefix_chars < 0 || n_texts < 0 || (n_texts > 0 && (!texts || !offsets))) return JPCONV_ERR_INVALID;
    std::lock_guard<std::mutex> lock(d->mutex);
    const auto cached = cached_lattice(d, reading);
    const Lattice &L = cached->L;
    int aligned = 0;
    for (int i = 0; i < n_texts; ++i) {
        offsets[i] = texts[i] ? align_prefix(d, L, texts[i], prefix_chars) : -1;
        if (offsets[i] > 0) ++aligned; else offsets[i] = -1;
    }
    return aligned;
}

int jpconv_dict_first_clause_end(jpconv_dict *d, const char *reading) {
    if (!d || !reading) return JPCONV_ERR_INVALID;
    std::lock_guard<std::mutex> lock(d->mutex);
    const auto cached = cached_lattice(d, reading);
    const Lattice &L = cached->L;
    const int n = static_cast<int>(L.chars.size());
    if (n == 0) return 0;
    const SearchResult &s = cached_search(d, *cached);
    if (s.ranked.empty()) return 0;
    std::vector<int> path;
    route_path(s, s.ranked[0].last, path);
    return first_clause_end_of(L, path, false);
}

namespace {

// 読みにない句読点だけか（zenz は入力していない句読点を末尾に足すことがある）
bool only_marks(std::string_view s) {
    static const std::u32string marks = U"。、！？!?.,";
    size_t pos = 0;
    char32_t cp;
    while (pos < s.size()) {
        if (!next_codepoint(s, pos, cp) || marks.find(cp) == std::u32string::npos) return false;
    }
    return true;
}

// text を読み全体の語の並びとして読む。いちばんよい読み方の語の並びを path に入れる。読めなければ false。
// text の末尾に読みにない句読点が付いていても読めたことにする
bool align_path(jpconv_dict *d, const Lattice &L, std::string_view text, std::vector<int> &path) {
    const int n = static_cast<int>(L.chars.size());
    path.clear();
    if (n == 0) return false;
    // 「読みの i 文字目まで・表記の off バイト目まで・最後の語の品詞」ごとに、いちばんよい点数と、そこへ来た語
    struct State { float total; int node; uint64_t prev; };
    struct AtEntry { size_t off; int rcid; uint64_t raw_key; State state; };
    auto key = [](size_t off, int rcid) { return (static_cast<uint64_t>(off) << 16) | static_cast<uint64_t>(rcid); };
    std::vector<std::unordered_map<uint64_t, State>> at(n + 1);
    at[0][key(0, kCidBos)] = {0, -1, 0};
    std::vector<AtEntry> entries;
    std::vector<int> matched;
    for (int i = 0; i < n; ++i) {
        if (at[i].empty()) continue;
        entries.clear();
        entries.reserve(at[i].size());
        for (const auto &[k, state] : at[i]) {
            entries.push_back({static_cast<size_t>(k >> 16), static_cast<int>(k & 0xFFFF), k, state});
        }
        std::sort(entries.begin(), entries.end(),
                  [](const AtEntry &a, const AtEntry &b) { return a.off < b.off; });
        for (size_t g = 0; g < entries.size();) {
            const size_t off = entries[g].off;
            size_t g_end = g + 1;
            while (g_end < entries.size() && entries[g_end].off == off) ++g_end;

            matched.clear();
            for (int index : L.starting[i]) {
                const std::string_view w = L.nodes[index].word.text;
                if (!w.empty() && matches_at(text, off, w)) matched.push_back(index);
            }
            if (!matched.empty()) {
                for (size_t e = g; e < g_end; ++e) {
                    const auto *line = d->connection_line(entries[e].rcid);
                    const State &st = entries[e].state;
                    const uint64_t prev_key = entries[e].raw_key;
                    for (int index : matched) {
                        const Node &node = L.nodes[index];
                        const State next{st.total + jpconv_dict::connection_at(line, node.word.lcid) + node.word.value,
                                         index, prev_key};
                        auto [it, inserted] = at[node.end].try_emplace(key(off + node.word.text.size(), node.word.rcid), next);
                        if (!inserted && next.total > it->second.total) it->second = next;
                    }
                }
            }
            g = g_end;
        }
    }
    const State *best = nullptr;
    for (const auto &[k, state] : at[n]) {
        if (!only_marks(text.substr(static_cast<size_t>(k >> 16)))) continue;
        if (!best || state.total > best->total) best = &state;
    }
    if (!best) return false;
    for (const State *s = best; s->node >= 0; s = &at[L.nodes[s->node].start].at(s->prev)) path.push_back(s->node);
    std::reverse(path.begin(), path.end());
    return true;
}

}  // namespace

int jpconv_dict_first_clause_end_of(jpconv_dict *d, const char *reading, const char *text, int *aligned) {
    if (!d || !reading || !text || !aligned) return JPCONV_ERR_INVALID;
    *aligned = 0;
    std::lock_guard<std::mutex> lock(d->mutex);
    const auto cached = cached_lattice(d, reading);
    const Lattice &L = cached->L;
    std::vector<int> path;
    if (!align_path(d, L, text, path)) return 0;
    *aligned = 1;
    return first_clause_end_of(L, path, true);
}

}  // extern "C"
