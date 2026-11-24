"""漢数字の読み。Sudachi は漢数字を字ごとに読み（三千→さんせん、四五→よんご）、数と助数詞の音の変化
（二日→ふつか、三本→さんぼん、一杯→いっぱい）も付けないので、ここで直す。"""

DIGITS = {"〇": 0, "零": 0, "一": 1, "二": 2, "三": 3, "四": 4, "五": 5, "六": 6, "七": 7, "八": 8, "九": 9}
UNITS = "十百千"
BIG = {"万": "まん", "億": "おく", "兆": "ちょう"}
NUM_CHARS = set(DIGITS) | set(UNITS) | set(BIG)
DIGIT_READ = {0: "ぜろ", 1: "いち", 2: "に", 3: "さん", 4: "よん", 5: "ご", 6: "ろく", 7: "なな", 8: "はち", 9: "きゅう"}
# 「四五人」のような、隣り合う2つの数（およその数）
PAIR_READ = {(1, 2): "いちに", (2, 3): "にさん", (3, 4): "さんし", (4, 5): "しご", (5, 6): "ごろく",
             (6, 7): "ろくしち", (7, 8): "しちはち", (8, 9): "はっく"}
# 日にち（二日 → ふつか）。ほかの数は「にち」
DAYS = {"二": "ふつか", "三": "みっか", "四": "よっか", "五": "いつか", "六": "むいか", "七": "なのか", "八": "ようか",
        "九": "ここのか", "十": "とおか", "十四": "じゅうよっか", "二十": "はつか", "二十四": "にじゅうよっか"}


def unit_read(d, u):
    if u == "千":
        return {1: "せん", 3: "さんぜん", 8: "はっせん"}.get(d, DIGIT_READ[d] + "せん")
    if u == "百":
        return {1: "ひゃく", 3: "さんびゃく", 6: "ろっぴゃく", 8: "はっぴゃく"}.get(d, DIGIT_READ[d] + "ひゃく")
    return "じゅう" if d == 1 else DIGIT_READ[d] + "じゅう"


def parts(s):
    """漢数字を、読みの部分 [(読み, 種類)] に分ける。種類は最後の部分の数（1〜9）か位（十・百・千・万…）。読めなければ None"""
    if not s or any(c not in NUM_CHARS for c in s):
        return None
    has_unit = any(c in UNITS or c in BIG for c in s)
    if not has_unit:
        if len(s) == 1:
            d = DIGITS[s]
            return [(DIGIT_READ[d], d)]
        if len(s) == 2 and (DIGITS[s[0]], DIGITS[s[1]]) in PAIR_READ:
            return [(PAIR_READ[(DIGITS[s[0]], DIGITS[s[1]])], DIGITS[s[1]])]
        return None  # 「一九三〇」のような字ごとの数は読み方が決まらない
    out = []
    pending = None
    i = 0
    while i < len(s):
        c = s[i]
        if c in DIGITS:
            if pending is not None:
                # 「十二三」のような、位のあとのおよその数
                if (pending, DIGITS[c]) in PAIR_READ and i == len(s) - 1:
                    out.append((PAIR_READ[(pending, DIGITS[c])], DIGITS[c]))
                    return out
                return None
            pending = DIGITS[c]
        elif c in UNITS:
            if c == "千" and pending == 1:
                out.append(("いっせん", c))  # 「一千万」「一千円」：一を書いたときは いっせん
            else:
                out.append((unit_read(pending if pending is not None else 1, c), c))
            pending = None
        else:  # 万・億・兆
            if pending is not None:
                out.append((DIGIT_READ[pending], pending))
                pending = None
            if c == "兆" and out and out[-1][1] in (1, 8, "十"):
                last, kind = out[-1]
                out[-1] = (last[:-1] + "っ", kind)
            out.append((BIG[c], c))
        i += 1
    if pending is not None:
        out.append((DIGIT_READ[pending], pending))
    return out


def read_number(s):
    p = parts(s)
    return "".join(r for r, _ in p) if p else None


# 助数詞：(ふつうの読み, 半濁音の形, 3・千・万のあとの形, 行)
#   行 h：1・6・8・10・百のあとで促音＋半濁音（いっぽん、ろっぽん）
#   行 k：1・6・8・10・百のあとで促音（いっこ、ろっかい）
#   行 s・t：1・8・10・百のあとで促音（いっさつ、はっとう）
COUNTERS = {
    "本": ("ほん", "ぽん", "ぼん", "h"), "匹": ("ひき", "ぴき", "びき", "h"), "杯": ("はい", "ぱい", "ばい", "h"),
    "分": ("ふん", "ぷん", "ぷん", "h"), "発": ("はつ", "ぱつ", "ぱつ", "h"), "泊": ("はく", "ぱく", "ぱく", "h"),
    "歩": ("ほ", "ぽ", "ぽ", "h"), "遍": ("へん", "ぺん", "べん", "h"), "編": ("へん", "ぺん", "ぺん", "h"),
    "票": ("ひょう", "ぴょう", "びょう", "h"), "俵": ("ひょう", "ぴょう", "びょう", "h"), "品": ("ひん", "ぴん", "びん", "h"),
    "個": ("こ", "", "こ", "k"), "箇": ("こ", "", "こ", "k"), "回": ("かい", "", "かい", "k"), "階": ("かい", "", "がい", "k"),
    "軒": ("けん", "", "げん", "k"), "件": ("けん", "", "けん", "k"), "巻": ("かん", "", "かん", "k"),
    "曲": ("きょく", "", "きょく", "k"), "機": ("き", "", "き", "k"), "缶": ("かん", "", "かん", "k"), "課": ("か", "", "か", "k"),
    "冊": ("さつ", "", "さつ", "s"), "歳": ("さい", "", "さい", "s"), "才": ("さい", "", "さい", "s"),
    "足": ("そく", "", "ぞく", "s"), "隻": ("せき", "", "せき", "s"), "銭": ("せん", "", "せん", "s"),
    "尺": ("しゃく", "", "じゃく", "s"), "寸": ("すん", "", "ずん", "s"), "週": ("しゅう", "", "しゅう", "s"),
    "頭": ("とう", "", "とう", "t"), "通": ("つう", "", "つう", "t"), "着": ("ちゃく", "", "ちゃく", "t"),
    "丁": ("ちょう", "", "ちょう", "t"), "点": ("てん", "", "てん", "t"), "等": ("とう", "", "とう", "t"),
    "町": ("ちょう", "", "ちょう", "t"),
}
# 数のほうの読みが変わるもの（四年 → よねん、四月 → しがつ、九時 → くじ）
DIGIT_BEFORE = {(4, "年"): "よ", (4, "人"): "よ", (4, "時"): "よ", (4, "円"): "よ", (4, "月"): "し", (7, "月"): "しち",
                (9, "月"): "く", (9, "時"): "く", (7, "時"): "しち"}


# 和語の数え方（一つ → ひとつ、二人 → ふたり）
KUMI = {"一": "ひとくみ", "二": "ふたくみ"}
TSU = {"一": "ひとつ", "二": "ふたつ", "三": "みっつ", "四": "よっつ", "五": "いつつ", "六": "むっつ", "七": "ななつ",
       "八": "やっつ", "九": "ここのつ"}
NIN = {"一": "ひとり", "二": "ふたり"}


# カタカナで書いた助数詞（一ツ → ひとつ、一パイ → いっぱい）
COUNTER_ALIAS = {"ツ": "つ", "パイ": "杯", "ハイ": "杯", "ポン": "本", "ホン": "本", "ヒキ": "匹", "ピキ": "匹"}


def with_counter(num, counter):
    """数（漢数字）と、その直後の助数詞の読み。直さないときは None"""
    counter = COUNTER_ALIAS.get(counter, counter)
    if counter == "日" and num in DAYS:
        return DAYS[num]
    if counter == "つ":
        return TSU.get(num)
    if counter == "日間":
        day = with_counter(num, "日")
        return day + "かん" if day else None
    if counter == "人" and num in NIN:
        return NIN[num]
    if counter == "組" and num in KUMI:
        return KUMI[num]
    p = parts(num)
    if not p:
        return None
    head = "".join(r for r, _ in p[:-1])
    last, kind = p[-1]
    if counter == "日":
        return head + last + "にち"
    if (kind, counter) in DIGIT_BEFORE:
        return head + last[:-len(DIGIT_READ[kind])] + DIGIT_BEFORE[(kind, counter)] + counter_base(counter)
    if counter not in COUNTERS:
        return None
    base, pform, form3, row = COUNTERS[counter]
    sokuon = {1: "いっ", 8: "はっ"}
    if row in ("h", "k"):
        sokuon[6] = "ろっ"
    if isinstance(kind, int) and kind in sokuon:
        lead = last[:-len(DIGIT_READ[kind])] + sokuon[kind]
        return head + lead + (pform if row == "h" else base)
    if kind == "十":
        return head + last[:-len("じゅう")] + "じゅっ" + (pform if row == "h" else base)
    if kind == "百":
        return head + last[:-1] + "っ" + (pform if row == "h" else base)
    if kind in (3, "千", "万") or (kind == 4 and counter == "分"):
        return head + last + form3
    return head + last + base


def counter_base(counter):
    return {"年": "ねん", "人": "にん", "時": "じ", "円": "えん", "月": "がつ"}[counter]


# 音の変わらない助数詞（数と1語にまとまった固有名詞の読み直しに使う。「三千人」を Sudachi は人名 ミチト と読む）
REGULAR = {"人": "にん", "年": "ねん", "円": "えん", "時": "じ", "月": "がつ", "度": "ど", "番": "ばん", "枚": "まい",
           "台": "だい", "名": "めい", "里": "り", "両": "りょう", "畳": "じょう", "貫": "かん", "里": "り", "騎": "き"}


def number_word(surface):
    """「三千人」のような、漢数字と助数詞1字だけの語の読み。そうでなければ None"""
    if len(surface) < 2 or surface[-1] in NUM_CHARS or any(c not in NUM_CHARS for c in surface[:-1]):
        return None
    num, counter = surface[:-1], surface[-1]
    r = with_counter(num, counter)
    if r:
        return r
    n = read_number(num)
    return n + REGULAR[counter] if n and counter in REGULAR else None
