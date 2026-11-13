package dev.jpkeyboard.keyboard

import dev.jpkeyboard.input.CharForms
import dev.jpkeyboard.input.RomajiTable

enum class FlickDirection(val arrow: Char) { UP('↑'), DOWN('↓'), LEFT('←'), RIGHT('→') }

/**
 * QWERTY の各キーにフリックで割り当てる記号。設定から書き換えられる。
 *
 * 書式は1行1キー：`q ↑! ↓?`（キー、続けて「矢印＋入れる文字」をスペース区切りで並べる）。
 * 割り当てのない方向は書かない。`#` で始まる行は無視する。
 */
class FlickMap(private val map: Map<Char, Map<FlickDirection, String>>) {

    fun get(key: Char, dir: FlickDirection): String? = map[key.lowercaseChar()]?.get(dir)

    /** キーのすべての方向のフリック割り当てを返す */
    fun directions(key: Char): Map<FlickDirection, String> = map[key.lowercaseChar()].orEmpty()

    /** 別の割り当てに置き換えた新しい FlickMap を作る */
    fun withKey(key: Char, dirs: Map<FlickDirection, String>): FlickMap {
        val next = LinkedHashMap(map)
        val clean = LinkedHashMap<FlickDirection, String>()
        for (d in FlickDirection.entries) {
            val s = dirs[d]?.trim().orEmpty()
            if (s.isNotEmpty()) clean[d] = s
        }
        if (clean.isEmpty()) next.remove(key.lowercaseChar()) else next[key.lowercaseChar()] = clean
        return FlickMap(next)
    }

    fun serialize(): String = map.entries.joinToString("\n") { (key, dirs) ->
        key + FlickDirection.entries.mapNotNull { d -> dirs[d]?.let { " ${d.arrow}$it" } }.joinToString("")
    }

    companion object {
        /**
         * かな入力（全角モード）で、US配列の半角記号が日本語の記号になるもの。Google 日本語入力や MS-IME の
         * ローマ字入力と同じにする（「/」は「・」、引用符は「”」「’」）。[RomajiTable] の記号とも合わせてある。
         * ここにない記号は全角にする（「@」→「＠」）。キーのヒントや吹き出しの表示にも使う
         */
        val KANA_SYMBOL_MAP: Map<String, String> = mapOf(
            "-" to "ー",
            "," to "、",
            "." to "。",
            "[" to "「",
            "]" to "」",
            "/" to "・",
            "~" to "〜",
            "\"" to "”",
            "'" to "’",
        )

        /** モードに応じて実際に入力・表示される記号を返す。かな入力では日本語の記号か全角にする */
        fun resolveSymbol(raw: String, kanaMode: Boolean): String {
            // 日本語の環境では「\」は円記号（半角は「¥」、全角は「￥」）。それに合わせる
            if (raw == "\\") return if (kanaMode) "￥" else "¥"
            if (!kanaMode) return raw
            KANA_SYMBOL_MAP[raw]?.let { return it }
            // 自分で割り当てた語（英字・数字を含むもの）はそのまま。記号だけを全角にする
            if (raw.isEmpty() || raw.any { it !in '!'..'~' || it.isLetterOrDigit() }) return raw
            return CharForms.toFullWidthAlnum(raw)
        }

        /**
         * 初期の割り当て：US 配列の記号キーを、近い文字キーに重ねる。
         * 1つのキーに2つ載せるときは、Shift なしで出るほう（`[` `;` `'` `\` `=`）を上、Shift で出るほう（`{` `:` `"` `|` `_`）を下にする。
         * ただし `?` は使うことが多いので上（`m`: ↑`?` ↓`/`）。
         * - 最上段は `1`〜`0`。`-` キー（`- _ = +` を1つにまとめたキー）は中段の `l` の隣
         *   - `1`: ↑`!` ↓`` ` `` →`~`（US配列の左端 `` ` ~ `` と `1 !` を統合）
         *   - `2`〜`0`: ↑ に US 配列の Shift + 数字（`@ # $ % ^ & * ( )`）
         *   - `-`: タップで `-`（かな入力では `ー`）、↑`=` ↓`_` ←`+`（画面右端なので横は内側＝左へ）
         * - QWERTY 段: `i`（↑`[` ↓`{`）、`o`（↑`]` ↓`}`）、`p`（↑`\` ↓`|`）。かな入力では `[` `]` は「 」
         * - ASDF 段: `k`（↑`;` ↓`:`）、`l`（↑`'` ↓`"`）
         * - ZXCV 段: `m`（↑`?` ↓`/`）
         * - `b`（↑`,` ↓`<`）、`n`（↑`.` ↓`>`）：US 配列で `/ ?` の左にある `, <` `. >` を、`/ ?` を載せた `m` の左に並べる。
         *   かな入力では ↑ は `、` `。`
         * - Shift を押しても `-` は `-`（かな入力では `ー`）のまま
         *
         * Shift を押しても数字は数字のまま。記号はフリックで打つ（[shiftSymbol]）
         */
        val DEFAULT_TEXT = """
            1 ↑! ↓` →~
            2 ↑@
            3 ↑#
            4 ↑$
            5 ↑%
            6 ↑^
            7 ↑&
            8 ↑*
            9 ↑(
            0 ↑)
            - ↑= ↓_ ←+
            i ↑[ ↓{
            o ↑] ↓}
            p ↑\ ↓|
            k ↑; ↓:
            l ↑' ↓"
            b ↑, ↓<
            n ↑. ↓>
            m ↑? ↓/
        """.trimIndent()

        /**
         * US 配列で Shift を押しながら記号のキーを打ったときの文字。
         * 数字のキーは Shift を押しても数字のまま（記号はフリックで打つ）
         */
        private val US_SHIFT: Map<Char, String> = mapOf(',' to "<", '.' to ">")

        /** Shift を押してからこのキーを押したときに入る記号（半角）。英字のキーや対応のないキーは null */
        fun shiftSymbol(key: Char): String? = US_SHIFT[key]

        /** 空白キーの隣に「？」キーがあったときの初期値 */
        internal val US_V7_DEFAULT_TEXT = """
            1 ↑! ↓` →~
            2 ↑@
            3 ↑#
            4 ↑$
            5 ↑%
            6 ↑^
            7 ↑&
            8 ↑*
            9 ↑(
            0 ↑)
            - ↑= ↓_ ←+
            i ↑[ ↓{
            o ↑] ↓}
            p ↑\ ↓|
            k ↑; ↓:
            l ↑' ↓"
            b ↑, ↓<
            n ↑. ↓>
            m ↑? ↓/
            ? ↑!
        """.trimIndent()

        /** 「,」「.」を m の隣のキーにしていたときの初期値 */
        internal val US_V6_DEFAULT_TEXT = """
            1 ↑! ↓` →~
            2 ↑@
            3 ↑#
            4 ↑$
            5 ↑%
            6 ↑^
            7 ↑&
            8 ↑*
            9 ↑(
            0 ↑)
            - ↑= ↓_ ←+
            i ↑[ ↓{
            o ↑] ↓}
            p ↑\ ↓|
            k ↑; ↓:
            l ↑' ↓"
            m ↑? ↓/
            , ↑<
            . ↑>
            ? ↑!
        """.trimIndent()

        /** 「？」キーを足す前の初期値 */
        internal val US_V5_DEFAULT_TEXT = """
            1 ↑! ↓` →~
            2 ↑@
            3 ↑#
            4 ↑$
            5 ↑%
            6 ↑^
            7 ↑&
            8 ↑*
            9 ↑(
            0 ↑)
            - ↑= ↓_ ←+
            i ↑[ ↓{
            o ↑] ↓}
            p ↑\ ↓|
            k ↑; ↓:
            l ↑' ↓"
            m ↑? ↓/
            , ↑<
            . ↑>
        """.trimIndent()

        /** Shift なしで出る記号を下、Shift で出る記号を上にしていた前の初期値 */
        internal val US_V4_DEFAULT_TEXT = """
            1 ↑! ↓` →~
            2 ↑@
            3 ↑#
            4 ↑$
            5 ↑%
            6 ↑^
            7 ↑&
            8 ↑*
            9 ↑(
            0 ↑)
            - ↑_ ↓= ←+
            i ↑{ ↓[
            o ↑} ↓]
            p ↑| ↓\
            k ↑: ↓;
            l ↑" ↓'
            m ↑? ↓/
            , ↑<
            . ↑>
        """.trimIndent()

        /** `-` キーを中段右端に置き、9・0 に `- _ = +` を入れていた前の初期値 */
        internal val US_V3_DEFAULT_TEXT = """
            1 ↑! ↓` →~
            2 ↑@
            3 ↑#
            4 ↑$
            5 ↑%
            6 ↑^
            7 ↑&
            8 ↑*
            9 ↑( ↓- ←_
            0 ↑) ↓= ←+
            i ↑{ ↓[
            o ↑} ↓]
            p ↑| ↓\
            k ↑: ↓;
            l ↑" ↓'
            m ↑? ↓/
            , ↑<
            . ↑>
        """.trimIndent()

        /** 9・0 の Shift 側を右フリックにしていた前の初期値（画面の右端で指を動かせず、出せなかった） */
        internal val US_V2_DEFAULT_TEXT = """
            1 ↑! ↓` →~
            2 ↑@
            3 ↑#
            4 ↑$
            5 ↑%
            6 ↑^
            7 ↑&
            8 ↑*
            9 ↑( ↓- →_
            0 ↑) ↓= →+
            i ↑{ ↓[
            o ↑} ↓]
            p ↑| ↓\
            k ↑: ↓;
            l ↑" ↓'
            m ↑? ↓/
            , ↑<
            . ↑>
        """.trimIndent()

        /** 端のキーに左詰めしていた前の初期値 */
        internal val US_V1_DEFAULT_TEXT = """
            1 ↑!
            2 ↑@
            3 ↑#
            4 ↑$
            5 ↑%
            6 ↑^
            7 ↑&
            8 ↑*
            9 ↑(
            0 ↑)
            q ↑~ ↓`
            y ↑_ ↓-
            u ↑+ ↓=
            i ↑{ ↓[
            o ↑} ↓]
            p ↑| ↓\
            l ↑: ↓;
            - ↑" ↓'
            m ↑? ↓/
            , ↑<
            . ↑>
        """.trimIndent()

        /** 右下に寄せていた前の初期値 */
        internal val PREVIOUS_DEFAULT_TEXT = """
            m ↑! ↓~
            - ↑? ↓_
            l ↑: ↓;
            k ↑@ ↓#
            n ↑/ ↓\
            o ↑( ↓[
            p ↑) ↓]
            j ↑' ↓"
            i ↑& ↓|
            b ↑* ↓+
            u ↑= ↓%
            h ↑$ ↓^
            v ↑< ↓>
            y ↑{ ↓}
            g ↑`
        """.trimIndent()

        /** 以前の初期値。保存されている割り当てがこれと同じなら、新しい初期値に置き換える */
        internal val OLD_DEFAULT_TEXT = """
            q ↑! ↓？
            w ↑" ↓＾
            e ↑# ↓＝
            r ↑$ ↓￥
            t ↑% ↓…
            y ↑& ↓・
            u ↑' ↓「
            i ↑( ↓」
            o ↑) ↓『
            p ↑= ↓』
            a ↑@ ↓←
            s ↑* ↓↓
            d ↑+ ↓↑
            f ↑- ↓→
            g ↑_ ↓〜
            h ↑/ ↓※
            j ↑: ↓：
            k ↑; ↓；
            l ↑| ↓！
            - ↑~ ↓＿
            z ↑< ↓【
            x ↑> ↓】
            c ↑[ ↓（
            v ↑] ↓）
            b ↑{ ↓〈
            n ↑} ↓〉
            m ↑\ ↓♪
        """.trimIndent()

        /** 保存されている割り当てを読む。以前の初期値のままなら、新しい初期値にする */
        fun load(saved: String?): FlickMap {
            if (saved == null) return DEFAULT
            val map = parse(saved)
            val olds = listOf(OLD_DEFAULT_TEXT, PREVIOUS_DEFAULT_TEXT, US_V1_DEFAULT_TEXT, US_V2_DEFAULT_TEXT, US_V3_DEFAULT_TEXT, US_V4_DEFAULT_TEXT, US_V5_DEFAULT_TEXT, US_V6_DEFAULT_TEXT, US_V7_DEFAULT_TEXT).map { parse(it).serialize() }
            return if (map.serialize() in olds) DEFAULT else map
        }

        val DEFAULT: FlickMap = parse(DEFAULT_TEXT)

        fun parse(text: String): FlickMap {
            val out = LinkedHashMap<Char, Map<FlickDirection, String>>()
            for (raw in text.lines()) {
                val line = raw.trim()
                if (line.isEmpty() || line.startsWith("#")) continue
                val tokens = line.split(Regex("\\s+"))
                val key = tokens[0].singleOrNull() ?: continue
                val dirs = LinkedHashMap<FlickDirection, String>()
                for (t in tokens.drop(1)) {
                    val dir = FlickDirection.entries.firstOrNull { it.arrow == t.firstOrNull() } ?: continue
                    val sym = t.drop(1)
                    if (sym.isNotEmpty()) dirs[dir] = sym
                }
                out[key.lowercaseChar()] = dirs
            }
            return FlickMap(out)
        }
    }
}
