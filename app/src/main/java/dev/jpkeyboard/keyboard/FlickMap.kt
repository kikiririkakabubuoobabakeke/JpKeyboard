package dev.jpkeyboard.keyboard

enum class FlickDirection(val arrow: Char) { UP('↑'), DOWN('↓'), LEFT('←'), RIGHT('→') }

/**
 * QWERTY の各キーにフリックで割り当てる記号。設定から書き換えられる。
 *
 * 書式は1行1キー：`q ↑! ↓?`（キー、続けて「矢印＋入れる文字」をスペース区切りで並べる）。
 * 割り当てのない方向は書かない。`#` で始まる行は無視する。
 */
class FlickMap(private val map: Map<Char, Map<FlickDirection, String>>) {

    fun get(key: Char, dir: FlickDirection): String? = map[key]?.get(dir)

    fun serialize(): String = map.entries.joinToString("\n") { (key, dirs) ->
        key + FlickDirection.entries.mapNotNull { d -> dirs[d]?.let { " ${d.arrow}$it" } }.joinToString("")
    }

    companion object {
        /**
         * 初期の割り当て：US 配列に合わせる。
         * - 数字キーの上フリックは、US 配列で Shift を押しながら数字を打ったときの記号
         * - US 配列で各段の端からはみ出す記号キーは、その段の端にそろえて置く（p が一番右なら p に「\ |」）。
         *   英字キーは上が Shift 側、下がそのままの記号。数字キーは上がふさがっているので、下がそのまま、横が Shift 側。
         *   横は画面の内側へ動かす（右端の 9・0 は左、左端の 1 は右）。外側へは指を動かす余地がない
         * - 中段右端の「ー」キーは記号を持たない（日本語入力では全角の「ー」、英字では半角の「-」）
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
            val olds = listOf(OLD_DEFAULT_TEXT, PREVIOUS_DEFAULT_TEXT, US_V1_DEFAULT_TEXT, US_V2_DEFAULT_TEXT).map { parse(it).serialize() }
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
