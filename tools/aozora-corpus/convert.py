"""青空文庫の作品（raw/<作品ID>.zip）から、本文の文とその読みを作る。

    python convert.py data/aozora/batches/batch-0001.txt     組の作品をまとめて
    python convert.py --ids 000773 000127                    作品を指定して
    python convert.py ... --force                            作ってあっても作り直す

結果は out/<作品ID>.jsonl（1行1文）と out/<作品ID>.meta.json（数と状態。台帳の sync が読む）。
あわせて、ルビと注記を外した本文を plain/<作品ID>.txt（1行1段落。使えない文も含めてそのまま）に書く。
1文は {"p": 段落の番号, "s": 段落の中の文の番号, "text": 本文, "reading": 読み（ひらがな）, "ok": 使えるか, "flags": [...]}。
ルビがあれば "ruby": [[始め, 終わり, 読み（ひらがな）, 引き継いだか（0/1）], ...]（本文の中の字の位置）も付ける。

読みの作り方：
- 形態素解析（Sudachi、full 辞書）の読み（読み方の形。「学校」→ がっこう、助詞の「は」→ は）をひらがなにする
- 作品に付いているルビは、その部分の正しい読みとして優先する。ルビの範囲と語の区切りが合わないとき（「五十石」の
  「石」だけにルビ、送り仮名の付いた語の漢字だけにルビ）は、ルビの外の部分だけを別に読んでつなぐ
- ルビはふつう最初に出たところにしか付かないので、漢字2字以上のルビ（人名など）は、同じ作品の中でルビのない同じ表記にも使う。
  使うのは、形態素解析がその表記を1語として知らないもの（人名・造語など。「甚太夫」「蘭袋」）と、人名として知っているもの
  （「朝子《あさこ》」）だけ。漢数字だけの表記（「三十《みそ》」）も使わない。辞書にある語に付いたルビ
  （「自分《うぬ》」「東京《こちら》」）はその場かぎりの当て読みのことが多いので使わない。カタカナのルビ、同じ表記に違うルビが
  付いているものも使わない
- ルビが送り仮名まで含んでいて（「高笑《たかわらい》」）、本文のルビのあとに同じかなが続くとき（引き継いだ先の「高笑い」）は、
  重なったかなを1回だけ読む
- 数字・英字は、打つとおり（半角。大文字は大文字のまま）にする。句読点・記号は本文と同じ
- Sudachi が「言う」「云う」を「ゆう」と読むときは「いう」に直す
- かなのくり返し記号（ことゝ、アヽ、いすゞ）は、解析の前に直前のかな（ゞ・ヾ は濁った字）に置き換える。本文はそのまま
- 「是は」は これは、「過ぐる年」は すぐるとし、ルビのない「身体」は からだ
- くり返しの「々々」（神経々々）は直前の語の読みをくり返す。「何が」「何を」の「何」は なに、「誰」は だれ、「或は」は あるいは
- 漢数字は位どおりに読み（三千 → さんぜん、四五 → しご）、助数詞の音の変化も付ける（二日 → ふつか、三本 → さんぼん。kansuji.py）
- かなだけの語は、表記をそのままひらがなにする（Sudachi は「ジーッと」を「じっと」と読む）
- ルビのない「私」は「わたし」（Sudachi は「わたくし」と読む。今ふつうに打つのは「わたし」）
- 前に漢字のない1〜2字の語を Sudachi が連濁の形で読んだとき（単独の「箱」→ ばこ）は、辞書に同じ品詞の濁らない読み
  （はこ）があればそちらにする

flags（ok が false になるもの）:
  gaiji        外字（JIS にない字）で、字が分からないものを含む
  kunoji       くの字点（／＼）を含む
  oubun        アクセントつきの欧文（〔 〕）を含む
  unread       読みが分からない語（辞書にない漢字の語など）を含む
  nojp         かなも漢字もない（章の番号など）
  kanbun       かなのない、数字以外の漢字が12字以上の文（漢文の白文など。読みが決まらない）
  kanji_digits 十百千のない漢数字の並び（一八三八年、二六〇〇）を含む。字ごとの読みは打つ読みと合わない
  big_kana     促音・拗音を大きい字で書く作品の文（「引取つて」。小さい っゃゅょ が作品に1つもなく、「取つて」の形が5か所以上）
flags（ok のまま。使う側で選ぶためのしるし）:
  ruby         ルビの付いた語を含む（ルビの読みを使った）
  ruby_fix     ルビの読みが形態素解析の読みと違った（ルビで直した）
  ruby_carry   ルビのない表記に、同じ作品のほかの場所のルビを使った
  ruby_split   ルビの範囲と語の区切りが合わず、ルビの外を別に読んだ
  gikun        カタカナのルビ（「洋燈《ランプ》」のような、表記と読みが対応しない当て読み）を含む
  ruby_odd     かな以外のルビ（読みに使わなかった）を含む
  long         200字を超える
"""
import argparse
import datetime
import io
import json
import re
import sys
import unicodedata
import zipfile

from common import OUT, PLAIN, RAW, batch_ids, write_json_atomic
from kansuji import DIGITS as DIGIT_VALUE
from kansuji import NUM_CHARS, number_word, read_number, with_counter

VERSION = 20
LONG_CHARS = 200


def now():
    return datetime.datetime.now().isoformat(timespec="seconds")


# ---- 文字の種類 ----

def is_kanji(c):
    o = ord(c)
    return (0x4E00 <= o <= 0x9FFF or 0x3400 <= o <= 0x4DBF or 0x20000 <= o <= 0x2FFFF or 0xF900 <= o <= 0xFAFF
            or c in "々〆〇ヶ仝〻")


def is_hira(c):
    return "ぁ" <= c <= "ゖ" or c in "ゝゞー"


def is_kata(c):
    return "ァ" <= c <= "ヺ" or c in "ヽヾーㇰㇱㇲㇳㇴㇵㇶㇷㇸㇹㇺㇻㇼㇽㇾㇿ"


def is_kana(c):
    return is_hira(c) or is_kata(c)


def char_class(c):
    if is_kanji(c):
        return "kanji"
    if is_kata(c) and c != "ー":
        return "kata"
    if is_hira(c) and c != "ー":
        return "hira"
    if c.isascii() and c.isalnum() or "Ａ" <= c <= "Ｚ" or "ａ" <= c <= "ｚ" or "０" <= c <= "９":
        return "alnum"
    return "other"


WEEKDAY = {"月": "げつ", "火": "か", "水": "すい", "木": "もく", "金": "きん", "土": "ど", "日": "にち"}

# Sudachi が読みを持たない語（読みが表記のまま返る）
UNREAD_FIX = {"於て": "おいて", "於いて": "おいて", "習": "ならい", "却て": "かえって", "附添": "つきそい", "身寄": "みより"}
# Sudachi が読み違える語（表記 → (違う読み, 正しい読み)）
WORD_FIX = {"奴等": ("やつとう", "やつら"), "時々": ("じじ", "ときどき"), "谷底": ("たにそこ", "たにぞこ")}
# 1字でも、作品の中で読みが1通りならルビを引き継ぐ代名詞と、引き継いでよい読み。
# ここにない読み（「私《ひそ》か」の ひそ、「貴《たっと》い」の たっと、「我《が》を張る」の が、「我《わ》が」の わ）は、
# 代名詞でない語や送り仮名の手前までのルビなので、ほかの箇所には使わない
PRONOUN_READINGS = {
    "私": {"わたし", "わたくし", "わし", "あたし", "あたくし", "あっし", "わっし", "わたい", "あたい", "わて", "あて", "うち",
          "わちき", "わい", "おら", "おれ", "わらわ"},
    "妾": {"わたし", "わらわ", "あたし", "わたくし", "あて", "あたい", "わちき", "わし"},
    "吾": {"われ", "おれ", "わし", "わたし"},
    "我": {"われ", "おれ", "わし", "わたし"},
    "己": {"おれ", "おのれ", "うぬ", "おら"},
    "俺": {"おれ", "おら", "わし", "おいら", "おいどん", "わい", "あっし", "わたし", "おい", "おらあ"},
    "僕": {"ぼく", "やつがれ"},
    "汝": {"なんじ", "おまえ", "うぬ", "なれ", "いまし", "おのれ", "きさま", "そなた", "そち"},
    "貴": {"あなた", "きさま", "おまえ"},
}
PRONOUNS = set(PRONOUN_READINGS)
# 送り仮名が読みと重なる語（亦た → また）
OKURI_OVERLAP = {"亦": "た", "又": "た"}

VOICE = dict(zip("かきくけこさしすせそたちつてとはひふへほカキクケコサシスセソタチツテトハヒフヘホ",
                 "がぎぐげござじずぜぞだぢづでどばびぶべぼガギグゲゴザジズゼゾダヂヅデドバビブベボ"))


def expand_kana_repeat(text):
    """ゝ・ヽ を直前のかなに、ゞ・ヾ をその濁った字に置き換える（へゝゝ → へへへ、いすゞ → いすず）"""
    if not any(c in "ゝゞヽヾ" for c in text):
        return text
    out = []
    for c in text:
        prev = out[-1] if out else ""
        if c in "ゝヽ" and prev and is_kana(prev) and prev != "ー":
            out.append(prev)
        elif c in "ゞヾ" and prev and is_kana(prev) and prev != "ー":
            out.append(VOICE.get(prev, prev))
        else:
            out.append(c)
    return "".join(out)


DEVOICE = dict(zip("がぎぐげござじずぜぞだぢづでどばびぶべぼぱぴぷぺぽ", "かきくけこさしすせそたちつてとはひふへほはひふへほ"))


def to_hira(s):
    return "".join(chr(ord(c) - 0x60) if "ァ" <= c <= "ヶ" else c for c in s)


# ---- 青空文庫の書式 ----

# アクセントつきの欧文（〔Que'bec〕）。和文の補い（〔先〕）は外さない
OUBUN = re.compile(r"〔[^〕]*[A-Za-zÀ-ÿ][^〕]*〕")
# 促音を大きい「つ」で書いた形（「取つて」「言つた」）
OLD_TSU = re.compile(r"[一-龥][りちいつ]?つ[てた]")
# ［＃行右小書き］一五三［＃行右小書き終わり］
SMALL_RANGE = re.compile(r"［＃(?:行[右左])?小書き］.*?［＃(?:行[右左])?小書き終わり］")
# ＊［＃「＊」は行右小書き］（注記の前にある、同じ字の並び）
SMALL_AFTER = re.compile(r"([^［］]+)［＃「\1」は(?:行[右左])?小書き］")
# 返り点・訓点（［＃レ］［＃一］［＃二］［＃（シテ）］）。付いている段落は漢文
KAERITEN = re.compile(r"［＃(?:[一二三四上中下甲乙丙レ]+|（[^）]*）)］")
# 十百千のない漢数字の並び（一八三八、二六〇〇、一〇）。字ごとの読みは、打つ読みと合わない
KANJI_DIGITS = re.compile(r"[〇一二三四五六七八九]*〇[〇一二三四五六七八九]*|[一二三四五六七八九〇]{3,}")
HEADING = re.compile(r"［＃[^］]*(?:見出し|地付き|地から)[^］]*］")
GAIJI = re.compile(r"※［＃([^］]*)］")
NOTE = re.compile(r"［＃[^［］]*］")
JIS_LEVEL = re.compile(r"第[34]水準(\d)-(\d+)-(\d+)")
UCODE = re.compile(r"U\+([0-9A-Fa-f]{4,5})")


def gaiji_char(note):
    """外字の注記から字を求める。分からなければ〓"""
    m = UCODE.search(note)
    if m:
        return chr(int(m.group(1), 16))
    m = JIS_LEVEL.search(note)
    if m:
        plane, ku, ten = (int(x) for x in m.groups())
        b = bytes([0xA0 + ku, 0xA0 + ten])
        if plane == 2:
            b = b"\x8f" + b
        try:
            return b.decode("euc_jis_2004")
        except UnicodeDecodeError:
            return "〓"
    return "〓"


def body_lines(text):
    """ヘッダ（題名・著者・記号の説明）とフッタ（底本：…）を除いた本文の行"""
    lines = text.replace("\r\n", "\n").replace("\r", "\n").split("\n")
    rule = [i for i, l in enumerate(lines[:80]) if re.fullmatch(r"-{10,}", l.strip())]
    if len(rule) >= 2:
        start = rule[1] + 1
    else:
        # 記号の説明がない作品：最初の空行（題名・著者のあと）まで飛ばす
        start = next((i + 1 for i, l in enumerate(lines[:15]) if not l.strip()), 0)
    end = len(lines)
    for i in range(start, len(lines)):
        if re.match(r"^\s*底本[：:]", lines[i]):
            end = i
            break
    return lines[start:end]


def parse_line(line):
    """1行（段落）から、注記を除いた本文と、ルビの範囲 [(始め, 終わり, ルビ)] を求める"""
    line = GAIJI.sub(lambda m: gaiji_char(m.group(1)), line)
    # 小書きの注（注番号「一五三」・注の印「＊」）は本文ではないので、中身ごと外す
    line = SMALL_RANGE.sub("", line)
    line = SMALL_AFTER.sub("", line)
    prev = None
    while prev != line:  # 入れ子の注記も消す
        prev = line
        line = NOTE.sub("", line)
    out = []
    rubies = []
    mark = None  # ｜の位置
    i = 0
    while i < len(line):
        c = line[i]
        if c == "｜":
            mark = len(out)
            i += 1
            continue
        if c == "《":
            j = line.find("》", i)
            if j < 0:
                break
            ruby = line[i + 1:j]
            if mark is not None:
                start = mark
            else:
                # ｜がなければ、直前の同じ種類の文字の並び（ふつうは漢字）がルビの対象。直前のルビの範囲には入らない
                # （「草枕《くさまくら》旅《たび》」の「たび」は「旅」だけ）
                floor = rubies[-1][1] if rubies else 0
                start = len(out)
                cls = char_class(out[-1]) if out else None
                while start > floor and char_class(out[start - 1]) == cls and cls != "other":
                    start -= 1
            if start < len(out) and ruby:
                rubies.append((start, len(out), ruby))
            mark = None
            i = j + 1
            continue
        out.append(c)
        i += 1
    text = "".join(out)
    # 段落の頭の字下げ
    stripped = text.lstrip("　 ")
    shift = len(text) - len(stripped)
    text = stripped.rstrip("　 ")
    rubies = [(s - shift, e - shift, r) for s, e, r in rubies if s - shift >= 0 and e - shift <= len(text)]
    return text, rubies


OPEN = "「『（(〔［【〈"
CLOSE = "」』）)〕］】〉"
ENDS = "。！？!?"


def split_sentences(text):
    """括弧の外の句点で文に分ける。[(始め, 終わり)]"""
    spans = []
    depth = 0
    start = 0
    i = 0
    n = len(text)
    while i < n:
        c = text[i]
        if c in OPEN:
            depth += 1
        elif c in CLOSE:
            depth = max(0, depth - 1)
            # 括弧が閉じて文が終わる（「…。」のあとに次の文が続く）
            if depth == 0 and i > start and text[i - 1] in ENDS and i + 1 < n and text[i + 1] not in "とっ、。":
                spans.append((start, i + 1))
                start = i + 1
        elif c in ENDS and depth == 0:
            j = i + 1
            while j < n and (text[j] in ENDS or text[j] in "」』）"):
                j += 1
            spans.append((start, j))
            start = j
            i = j
            continue
        i += 1
    if start < n:
        spans.append((start, n))
    return [(s, e) for s, e in spans if text[s:e].strip("　 ")]


# ---- 読み ----

class Reader:
    def __init__(self):
        import sudachipy
        from sudachipy import dictionary
        self.dic = dictionary.Dictionary(dict="full")
        self.tok = self.dic.create(sudachipy.SplitMode.C)
        self.plain_cache = {}

    def token_reading(self, m):
        surface = m.surface()
        pos = m.part_of_speech()[0]
        if pos in ("補助記号", "空白"):
            # 「いやァ」の「ァ」は記号として切られる。かなならひらがなにする
            return to_hira(surface) if all(is_kana(c) for c in surface) else surface
        if all(char_class(c) == "alnum" for c in surface):
            # 数字・英字は打つとおり（半角。大文字は大文字のまま）
            return unicodedata.normalize("NFKC", surface)
        if all(is_kana(c) or c in "、。・！？" for c in surface) and not any(c in "ゝゞヽヾヵヶ" for c in surface):
            # かなだけの語は表記どおり（Sudachi は「ジーッと」を1語として「じっと」と読む）
            return to_hira(surface)
        r = m.reading_form()
        if not r:
            return surface
        r = to_hira(r)
        if any(is_kanji(c) for c in r):
            n = number_word(surface)
            if n:
                return n
        if surface == "私" and r == "わたくし":
            return "わたし"  # ルビがあればルビのほうを使う
        if m.part_of_speech()[1] == "固有名詞":
            n = number_word(surface)
            if n:
                return n  # 「三千人」を人名（ミチト）と読まない
        if surface == "誰" and r == "たれ":
            return "だれ"
        # 助詞の「は」「へ」で終わる語（或は、或いは）を、発音どおり「わ」「え」で読むことがある。打つのは「は」「へ」
        if surface[-1:] in "はへ" and r[-1:] == {"は": "わ", "へ": "え"}[surface[-1]] and len(surface) >= 2:
            r = r[:-1] + surface[-1]
        # Sudachi は「言う」「云う」を、話し言葉の発音の「ゆう」で読むことがある（「何と言うか」）。打つ読みは「いう」
        if m.normalized_form() == "言う" and r.startswith("ゆ"):
            r = "い" + r[1:]
        return r

    def fix_rendaku(self, text, ms, reads):
        """前に漢字のない語が連濁の形で読まれていたら（単独の「箱」→ ばこ）、辞書の濁らない読みにする"""
        for k, m in enumerate(ms):
            r = reads[k]
            surface = m.surface()
            if not r or r[0] not in DEVOICE or not (1 <= len(surface) <= 2) or not all(is_kanji(c) for c in surface):
                continue
            if m.begin() > 0 and is_kanji(text[m.begin() - 1]):
                continue  # 「本箱」のように漢字に続くなら連濁でよい
            # 前が語（「あなた方」「書入れ日」）なら連濁でよい。直すのは、文の頭・助詞・記号のあとだけ
            if k > 0 and ms[k - 1].part_of_speech()[0] not in ("助詞", "助動詞", "補助記号", "空白", "接続詞"):
                continue
            pos = tuple(m.part_of_speech()[:2])
            key = (surface, pos)
            if key not in self.plain_cache:
                # 同じ品詞の読みを辞書の順に。連濁の形（バコ）は、ふつうの形（ハコ）より後ろに載っている
                self.plain_cache[key] = [to_hira(e.reading_form()) for e in self.dic.lookup(surface)
                                         if tuple(e.part_of_speech()[:2]) == pos]
            order = self.plain_cache[key]
            plain = DEVOICE[r[0]] + r[1:]
            # 濁らない読みのほうが先に載っているときだけ（「誰」は だれ が先なので たれ にしない）
            if plain in order and r in order and order.index(plain) < order.index(r):
                reads[k] = plain

    def fix_numbers(self, ms, reads, ruby_ranges=()):
        """漢数字の語を位どおりに読み、直後の助数詞の音の変化も付ける（kansuji.py）。
        Sudachi が1つの数を語に分けたとき（「四億」「万」）は、続いた漢数字をまとめて読む"""
        def in_ruby(m):
            return any(a < m.end() and b > m.begin() for a, b in ruby_ranges)

        def is_num(m):
            # 「三十四」を Sudachi は人名（ミトシ）と読むことがあるので、漢数字だけの固有名詞も数として扱う
            return (m.part_of_speech()[1] in ("数詞", "固有名詞") and all(c in NUM_CHARS for c in m.surface())
                    and not in_ruby(m))
        k = 0
        while k < len(ms):
            if not is_num(ms[k]):
                k += 1
                continue
            j = k + 1
            while j < len(ms) and is_num(ms[j]) and ms[j].begin() == ms[j - 1].end():
                j += 1
            surface = "".join(m.surface() for m in ms[k:j])
            # 「二、三日」：読点をはさんだおよその数。あとの数は日にちの読み（みっか）にしない
            approx = (k >= 2 and ms[k - 1].surface() in ("、", "，") and is_num(ms[k - 2]) and len(surface) == 1
                      and len(ms[k - 2].surface()) == 1 and surface in DIGIT_VALUE and ms[k - 2].surface() in DIGIT_VALUE
                      and DIGIT_VALUE[surface] == DIGIT_VALUE[ms[k - 2].surface()] + 1)
            if approx and j < len(ms) and ms[j].surface() == "日" and not in_ruby(ms[j]):
                reads[k] = read_number(surface) + "にち"
                reads[j] = ""
                k = j + 1
                continue
            if j < len(ms) and not in_ruby(ms[j]) and ms[j].begin() == ms[j - 1].end():
                # 「二三度」を Sudachi は「二」「三度（みたび）」に分ける：数の続きと助数詞が次の語になっている
                r = number_word(surface + ms[j].surface())
                if r:
                    reads[k] = r
                    for x in range(k + 1, j + 1):
                        reads[x] = ""
                    k = j + 1
                    continue
                r = with_counter(surface, ms[j].surface())
                if r:
                    reads[k] = r
                    for x in range(k + 1, j + 1):
                        reads[x] = ""
                    k = j + 1
                    continue
            r = read_number(surface)
            if r:
                reads[k] = r
                for x in range(k + 1, j):
                    reads[x] = ""
            k = j

    def fix_context(self, ms, reads, ruby_ranges=()):
        """前後の語で決まる読み：くり返しの「々」「々々」、「何が」の「何」"""
        k = 0
        while k < len(ms):
            surface = ms[k].surface()
            if surface and set(surface) == {"々"} and k > 0:
                # 「神経々々」：続いた「々」の字数が直前の語と同じなら、その語の読みをくり返す
                j = k
                while j < len(ms) and ms[j].surface() and set(ms[j].surface()) == {"々"} and ms[j].begin() == ms[j - 1].end():
                    j += 1
                n = sum(len(ms[x].surface()) for x in range(k, j))
                prev = ms[k - 1].surface()
                if len(prev) == n and all(is_kanji(c) for c in prev) and reads[k - 1]:
                    reads[k] = reads[k - 1]
                    for x in range(k + 1, j):
                        reads[x] = ""
                k = j
                continue
            m = ms[k]
            if surface == "家" and reads[k] in ("や", "か", "いえ") and k > 0:
                # 人名・ルビの付いた名のあとの「家」は け（千頭《せんどう》家、田中家）
                prev = ms[k - 1]
                named = prev.part_of_speech()[1] == "固有名詞" or any(a < prev.end() <= b for a, b in ruby_ranges)
                if named and prev.end() == m.begin():
                    reads[k] = "け"
            if surface == "於" and reads[k] == "於":
                # 「に於て」「に於ける」：Sudachi が読みを持たない
                reads[k] = "おい" if k + 1 < len(ms) and reads[k + 1][:1] == "て" else "お"
            elif surface in UNREAD_FIX and reads[k] == surface:
                reads[k] = UNREAD_FIX[surface]
            if surface == "是" and reads[k] == "ぜ":
                reads[k] = "これ"  # 1語の「是」（ぜ は「是非」「是正」などの中だけ）
            if surface in WORD_FIX and reads[k] == WORD_FIX[surface][0]:
                reads[k] = WORD_FIX[surface][1]
            if surface in OKURI_OVERLAP and k + 1 < len(ms) and ms[k + 1].surface().startswith(OKURI_OVERLAP[surface]) \
                    and reads[k].endswith(OKURI_OVERLAP[surface]):
                reads[k] = reads[k][:-len(OKURI_OVERLAP[surface])]
            if surface == "等" and reads[k] == "とう" and k > 0 and ms[k - 1].surface() in ("奴", "此奴", "其奴", "彼奴", "彼", "汝", "吾", "我", "己", "俺", "僕", "私", "子供"):
                reads[k] = "ら"  # 「奴等」「彼等」
            if surface == "女" and reads[k] == "おんな" and k > 0 and ms[k - 1].surface() in ("かの", "彼の"):
                reads[k] = "じょ"  # 「かの女」（彼女）
            if surface == "他" and reads[k] == "た" and k + 1 < len(ms) and reads[k + 1].startswith("なら"):
                reads[k] = "ほか"  # 他ならぬ
            if surface == "人" and reads[k] == "にん" and k > 0:
                prev = ms[k - 1].surface()
                # 「ヨーロッパ人」「火星人」：外国・土地の名のあとは じん
                if all(is_kata(c) for c in prev) or prev in ("火星", "金星", "宇宙") or ms[k - 1].part_of_speech()[2] == "地名":
                    reads[k] = "じん"
            if surface in ("度", "度い", "度く") and reads[k].startswith("たび") and k > 0 \
                    and ms[k - 1].part_of_speech()[0] == "動詞" and k + 1 < len(ms) and reads[k + 1][:1] in ("い", "く", "か", "け", "き"):
                reads[k] = "た" + reads[k][2:]  # 願望の「聞き度い」「縋り付き度く」
            if surface in "月火水木金土日" and len(surface) == 1 and 0 < k < len(ms) - 1 \
                    and ms[k - 1].surface() in ("（", "(") and ms[k + 1].surface() in ("）", ")"):
                reads[k] = WEEKDAY[surface]  # 日付のあとの曜日「（月）」
            if surface == "何" and k + 1 < len(ms) and ms[k + 1].surface() in ("日間", "日"):
                reads[k] = "なん"
                reads[k + 1] = "にちかん" if ms[k + 1].surface() == "日間" else "にち"
                k += 2
                continue
            if surface == "過" and reads[k] == "か" and k + 1 < len(ms) and ms[k + 1].surface().startswith("ぐ"):
                reads[k] = "す"  # 「過ぐる」（Sudachi は 過・ぐる に分けて か と読む）
                if k + 2 < len(ms) and ms[k + 2].surface() == "年" and reads[k + 2] == "ねん":
                    reads[k + 2] = "とし"
            if surface == "身体" and reads[k] == "しんたい":
                reads[k] = "からだ"  # 小説では からだ がほとんど（ルビがあればルビを使う）
            if surface == "何" and reads[k] == "なん" and k + 1 < len(ms) and ms[k + 1].surface()[:1] == "ん":
                reads[k] = "な"  # 「何んだ」：送り仮名の「ん」と読みの「ん」が重なる
            elif surface == "何" and reads[k] == "なん" and k + 1 < len(ms):
                nxt = reads[k + 1]
                if (nxt[:1] in ("が", "を", "も", "へ", "に", "く", "、") or nxt[:2] in ("から", "まで", "より", "かを", "かが", "ひと")
                        or nxt == "か"):
                    reads[k] = "なに"
            k += 1

    def units(self, text, ms, reads, k0, k1):
        """語 k0〜k1 の読みを、表記の字の並びに割り当てる。[(始め, 終わり, 読み)]。
        語の中のかなを手がかりに、漢字の並びごとの読みを求める（「打ち込む」うちこむ → 打:う ち:ち 込:こ む:む）。
        割り当てられない語は、語全体を1つにする"""
        out = []
        for k in range(k0, k1 + 1):
            m = ms[k]
            surface, r, b = m.surface(), reads[k], m.begin()
            runs = []  # (始め, 終わり, かなか)
            for i, c in enumerate(surface):
                kana = is_kana(c)
                if runs and runs[-1][2] == kana:
                    runs[-1] = (runs[-1][0], i + 1, kana)
                else:
                    runs.append((i, i + 1, kana))
            pattern = "".join(re.escape(to_hira(surface[a:e])) if kana else "(.+?)" for a, e, kana in runs)
            mt = re.fullmatch(pattern, r) if len(runs) > 1 and r else None
            if not mt:
                out.append((b, b + len(surface), r))
                continue
            g = 0
            for a, e, kana in runs:
                if kana:
                    out.append((b + a, b + e, to_hira(surface[a:e])))
                else:
                    g += 1
                    out.append((b + a, b + e, mt.group(g)))
        return out

    def piece_reading(self, text, a, b, units, flags, before=None, after=None):
        """ルビの外の部分 [a, b) の読み。字の割り当て（units）の境目に合えばそれを使う。
        合わなければ、隣のルビの付いた部分と一緒に読み、ルビの読みと合う部分を除いて切り出す（「九条《くじょう》家」→ け）。
        それもできなければ単独で読む"""
        if a >= b:
            return ""
        inside = [u for u in units if u[0] >= a and u[1] <= b]
        if inside and inside[0][0] == a and inside[-1][1] == b and all(x[1] == y[0] for x, y in zip(inside, inside[1:])):
            return "".join(u[2] for u in inside)
        piece = text[a:b]
        if all(is_kana(c) for c in piece):
            return to_hira(piece)
        flags.add("ruby_split")
        if before and before[1] == a:
            full = self.read_alone(text[before[0]:b])
            if full.startswith(before[2]) and len(full) > len(before[2]):
                return full[len(before[2]):]
        if after and after[0] == b:
            full = self.read_alone(text[a:after[1]])
            if full.endswith(after[2]) and len(full) > len(after[2]):
                return full[:-len(after[2])]
        return self.read_alone(piece)

    def read_alone(self, piece):
        """ルビの外の部分の読み。かなだけならそのまま、ほかは単独で形態素解析する"""
        if all(is_kana(c) for c in piece):
            return to_hira(piece)
        return "".join(self.token_reading(m) for m in self.tok.tokenize(piece))

    def read(self, text, rubies, spans=False):
        """本文と、文の中のルビの範囲 [(始め, 終わり, ルビ, 引き継いだか)] から、読みと flags を求める。
        spans なら、語ごとの読み [(始め, 終わり, 読み, 決め方)] も返す（決め方：sudachi＝Sudachi の読みのまま、
        rule＝規則で直した、num＝漢数字の規則で読んだ、ruby＝ルビで決めた）。ほかの解析器と読みを比べるのに使う"""
        flags = set()
        # かなのくり返し記号（ことゝ、立てゝ、アヽ）は、解析の前に直前のかなに置き換える（字数は変わらないので位置はそのまま）
        text = expand_kana_repeat(text)
        ms = list(self.tok.tokenize(text))
        reads = [self.token_reading(m) for m in ms]
        raw_reads = [to_hira(m.reading_form()) if m.reading_form() else m.surface() for m in ms]
        self.fix_rendaku(text, ms, reads)
        ruby_ranges = [(x[0], x[1]) for x in rubies]
        before_num = list(reads)
        self.fix_numbers(ms, reads, ruby_ranges)
        num_tokens = {k for k in range(len(ms)) if reads[k] != before_num[k]}
        self.fix_context(ms, reads, ruby_ranges)
        begins = [m.begin() for m in ms]
        ends = [m.end() for m in ms]
        usable = []
        for rs, re_, ruby, carried in rubies:
            r = ruby.replace("・", "").replace("〔", "").replace("〕", "")
            if not r or not all(is_kana(c) for c in r):
                flags.add("ruby_odd")
                continue
            # ルビの中のくり返し記号（罹《かゝ》る）も置き換える
            usable.append((rs, re_, expand_kana_repeat(to_hira(r)), carried, ruby))
        # ルビの範囲にかかる語をまとめる。範囲の重なるまとまりは1つにする
        clusters = []  # [始めの語, 終わりの語, [ルビ…]]
        for rb in sorted(usable):
            rs, re_ = rb[0], rb[1]
            idx = [k for k in range(len(ms)) if begins[k] < re_ and ends[k] > rs]
            if not idx:
                continue
            if clusters and idx[0] <= clusters[-1][1]:
                clusters[-1][1] = max(clusters[-1][1], idx[-1])
                clusters[-1][2].append(rb)
            else:
                clusters.append([idx[0], idx[-1], [rb]])
        for k0, k1, rbs in clusters:
            seg_s, seg_e = begins[k0], ends[k1]
            units = self.units(text, ms, reads, k0, k1)
            pos = seg_s
            new = ""
            for rs, re_, r, carried, raw in rbs:
                if rs < pos:  # 重なったルビ（ふつうはない）は飛ばす
                    continue
                new += self.piece_reading(text, pos, rs, units, flags, after=(rs, re_, r))
                # ルビが送り仮名まで含んでいて（「高笑《たかわらい》」）、本文のルビのあとに同じかなが続くとき（引き継いだ先の
                # 「高笑い」）は、重なったかなを1回だけ読む。重なりとみるのは、ルビのあとのかなまで含めた表記を Sudachi が
                # ルビと同じに読むときだけ（「低《ひく》く」は ひくく、「若者《わかもの》の」は わかものの なので重なりではない）
                after = to_hira(text[re_:re_ + len(r)])
                k = min(len(r) - 1, len(after))
                while k > 0 and not (all(is_kana(c) for c in after[:k]) and r.endswith(after[:k])
                                     and self.read_alone(text[rs:re_ + k]) == r):
                    k -= 1
                new += r[:-k] if k > 0 else r  # 重なったかなは、本文のほうで読む
                pos = re_
                flags.add("ruby_carry" if carried else "ruby")
                if all(is_kata(c) for c in raw if c != "・") and any(is_kanji(c) for c in text[rs:re_]):
                    flags.add("gikun")
            last = [x for x in rbs if x[1] <= seg_e]
            new += self.piece_reading(text, pos, seg_e, units, flags, before=(last[-1][0], last[-1][1], last[-1][2]) if last else None)
            if new != "".join(reads[k0:k1 + 1]):
                flags.add("ruby_fix")
            reads[k0] = new
            for k in range(k0 + 1, k1 + 1):
                reads[k] = ""
        reading = "".join(reads)
        if any(is_kanji(c) or ("ァ" <= c <= "ヺ") for c in reading):
            flags.add("unread")
        if not spans:
            return reading, flags
        ruby_tokens = set()
        for k0, k1, _ in clusters:
            ruby_tokens.update(range(k0, k1 + 1))
        out = []
        for k, m in enumerate(ms):
            if out and reads[k] == "" and k not in ruby_tokens:
                a_, b_, r_, how = out[-1]
                tag = "num" if k in num_tokens else ("rule" if how == "sudachi" else how)
                out[-1] = (a_, m.end(), r_, tag if how != "ruby" else how)  # 数をまとめた・重なりを除いた
                continue
            if out and reads[k] == "" and k in ruby_tokens:
                a_, b_, r_, how = out[-1]
                out[-1] = (a_, m.end(), r_, "ruby")
                continue
            if k in ruby_tokens:
                how = "ruby"
            elif k in num_tokens:
                how = "num"
            else:
                how = "sudachi" if reads[k] in (raw_reads[k], to_hira(m.surface())) else "rule"
            out.append((m.begin(), m.end(), reads[k], how))
        return reading, flags, out


def carried_rubies(paras, reader):
    """作品の中で、ほかの場所にも使うルビ（表記 → 読み）。
    漢字2字以上の表記で、ひらがなのルビが1通りだけ付いていて、形態素解析がその表記を1語として知らないもの（人名・造語など）。
    辞書にある1語に付いたルビは、その場かぎりの当て読み（「自分《うぬ》」）のことが多いので使わない"""
    seen = {}
    for text, rubies in paras:
        for rs, re_, ruby in rubies:
            base = text[rs:re_]
            r = ruby.replace("・", "")
            if not r or not all(is_hira(c) for c in r) or any(c in "ゐゑを" for c in r):
                continue  # 旧仮名のルビ（小野《をぬ》）は引き継がない
            if base in PRONOUNS or (len(base) >= 2 and all(is_kanji(c) for c in base) and not any(c in NUM_CHARS for c in base)):
                seen.setdefault(base, set()).add(r)
    out = {}
    for base, rs in seen.items():
        if len(rs) != 1:
            continue
        if base in PRONOUNS:
            # 「妾《わたし》」：1字でも、作品の中で同じ読みなら引き継ぐ（代名詞の読みのときだけ）
            r = next(iter(rs))
            if r in PRONOUN_READINGS[base]:
                out[base] = r
            continue
        ms = list(reader.tok.tokenize(base))
        # 辞書にある1語は引き継がない。ただし人名（「朝子《あさこ》」）は、作品の中で読みが変わらないので引き継ぐ
        if len(ms) == 1 and not ms[0].is_oov() and ms[0].part_of_speech()[2] != "人名":
            continue
        out[base] = next(iter(rs))
    return out


def convert_text(text, reader):
    paras = []
    kanbun_paras = set()  # 返り点の付いていた段落
    for line in body_lines(text):
        if not line.strip():
            continue
        # 見出しの注記（［＃窓小見出し］…［＃窓小見出し終わり］、［＃「…」は中見出し］）と、地付き・地上げの注記
        # （［＃地付き］3250 のような行番号）のところで段落を分ける。分けないと、見出しや行番号が本文と1文につながる
        for piece in HEADING.split(line):
            if not piece.strip():
                continue
            para, rubies = parse_line(piece)
            if para:
                paras.append((para, rubies))
                if KAERITEN.search(piece):
                    kanbun_paras.add(len(paras) - 1)
    # 促音・拗音を大きい字で書く作品（「引取つて」「きよう」）。新字新仮名に分類されていても、読みが今の書き方と合わない
    whole = "".join(p for p, _ in paras)
    big_kana = not any(c in whole for c in "っゃゅょ") and len(OLD_TSU.findall(whole)) >= 5
    carry = carried_rubies(paras, reader)
    carry_re = re.compile("|".join(re.escape(b) for b in sorted(carry, key=len, reverse=True))) if carry else None
    sentences = []
    ruby_spans = 0
    for p, (para, rubies) in enumerate(paras):
        for s, (a, b) in enumerate(split_sentences(para)):
            sent = para[a:b]
            lead = len(sent) - len(sent.lstrip("　 "))
            sent = sent.strip("　 ")
            # 脚本の話し手の1字の略記（「奉「……」」）は本文ではないので外す
            if len(sent) > 2 and is_kanji(sent[0]) and sent[1] == "「":
                sent = sent[1:]
                lead += 1
            off = a + lead
            rs = [(x - off, y - off, r, False) for x, y, r in rubies if x >= off and y <= off + len(sent)]
            ruby_spans += len(rs)
            if carry_re:
                pron_at = None  # Sudachi が1字の代名詞として切り出した位置（必要になったら調べる）
                for m in carry_re.finditer(sent):
                    before = sent[m.start() - 1] if m.start() > 0 else ""
                    after = sent[m.end()] if m.end() < len(sent) else ""
                    if (before in NUM_CHARS and m.group(0)[0] in NUM_CHARS) or (after in NUM_CHARS and m.group(0)[-1] in NUM_CHARS):
                        continue
                    if m.group(0) in PRONOUNS:
                        # 1字の代名詞のルビは、その字だけで1語になっている箇所にだけ使う
                        # （「公私」「我慢」「貴い」「我が」「私かに」の字には使わない）。
                        # Sudachi は「妾」を名詞（めかけ）とするので、代名詞だけでなく名詞の1字も認める
                        if pron_at is None:
                            pron_at = {mo.begin() for mo in reader.tok.tokenize(sent)
                                       if mo.end() - mo.begin() == 1 and mo.part_of_speech()[0] in ("代名詞", "名詞")}
                        if m.start() not in pron_at:
                            continue
                    if not any(x < m.end() and y > m.start() for x, y, _, _ in rs):
                        rs.append((m.start(), m.end(), carry[m.group(0)], True))
            reading, flags = reader.read(sent, rs)
            if "〓" in sent or "※" in sent:
                flags.add("gaiji")
            if "／＼" in sent or "／″＼" in sent:
                flags.add("kunoji")
            if big_kana:
                flags.add("big_kana")
            if OUBUN.search(sent):
                flags.add("oubun")
            if not any(is_kana(c) or is_kanji(c) for c in sent):
                flags.add("nojp")
            elif not any(is_kana(c) for c in sent) and sum(is_kanji(c) and c not in NUM_CHARS for c in sent) >= 12:
                flags.add("kanbun")
            if p in kanbun_paras:
                flags.add("kanbun")
            if any(len(m.group(0)) >= 2 for m in KANJI_DIGITS.finditer(sent)):
                flags.add("kanji_digits")
            if len(sent) > LONG_CHARS:
                flags.add("long")
            ok = not (flags & {"gaiji", "kunoji", "oubun", "unread", "nojp", "kanbun", "big_kana", "kanji_digits"}) and bool(reading)
            x = {"p": p, "s": s, "text": sent, "reading": reading, "ok": ok, "flags": sorted(flags)}
            if rs:
                x["ruby"] = [[a_, b_, to_hira(r_), int(c_)] for a_, b_, r_, c_ in sorted(rs)]
            sentences.append(x)
    return sentences, ruby_spans, [p for p, _ in paras]


def read_zip(path):
    with zipfile.ZipFile(path) as z:
        names = [n for n in z.namelist() if n.lower().endswith(".txt")]
        if not names:
            raise ValueError("zip にテキストがない")
        data = z.read(names[0])
    return data.decode("cp932", errors="replace")


def convert_work(wid, reader, force=False):
    meta_path = OUT / f"{wid}.meta.json"
    if meta_path.exists() and not force:
        m = json.load(open(meta_path, encoding="utf-8"))
        if m.get("status") == "done" and m.get("version") == VERSION:
            return m
    raw = RAW / f"{wid}.zip"
    meta = {"work_id": wid, "version": VERSION, "converted_at": now()}
    if not raw.exists():
        return None  # まだ取っていない
    try:
        sentences, ruby_spans, plain = convert_text(read_zip(raw), reader)
        PLAIN.mkdir(parents=True, exist_ok=True)
        (PLAIN / f".{wid}.txt.tmp").write_text("".join(p + "\n" for p in plain), encoding="utf-8")
        (PLAIN / f".{wid}.txt.tmp").replace(PLAIN / f"{wid}.txt")
        with open(OUT / f".{wid}.jsonl.tmp", "w", encoding="utf-8") as f:
            for x in sentences:
                f.write(json.dumps(x, ensure_ascii=False) + "\n")
        (OUT / f".{wid}.jsonl.tmp").replace(OUT / f"{wid}.jsonl")
        flag_counts = {}
        for x in sentences:
            for fl in x["flags"]:
                flag_counts[fl] = flag_counts.get(fl, 0) + 1
        meta.update({
            "status": "done", "sentences": len(sentences), "ok_sentences": sum(x["ok"] for x in sentences),
            "chars": sum(len(x["text"]) for x in sentences), "ruby_spans": ruby_spans,
            "ruby_fix": flag_counts.get("ruby_fix", 0), "flags": flag_counts,
        })
        if not sentences:
            meta.update({"status": "failed", "error": "本文が見つからない"})
    except Exception as e:  # noqa: BLE001  作品ごとに理由を残して次へ
        meta.update({"status": "failed", "error": f"{type(e).__name__}: {e}"[:300]})
    write_json_atomic(meta_path, meta)
    return meta


def main():
    p = argparse.ArgumentParser()
    p.add_argument("batch", nargs="?")
    p.add_argument("--ids", nargs="*")
    p.add_argument("--force", action="store_true")
    a = p.parse_args()
    ids = a.ids or batch_ids(a.batch)
    OUT.mkdir(parents=True, exist_ok=True)
    reader = Reader()
    done = failed = missing = 0
    sent = ok = 0
    for wid in ids:
        m = convert_work(wid, reader, a.force)
        if m is None:
            missing += 1
        elif m["status"] == "done":
            done += 1
            sent += m["sentences"]
            ok += m["ok_sentences"]
        else:
            failed += 1
            print(f"failed {wid}: {m.get('error')}", flush=True)
    print(f"done={done} failed={failed} not_downloaded={missing} sentences={sent} ok={ok}", flush=True)


if __name__ == "__main__":
    sys.exit(main())
