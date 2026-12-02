package dev.jpkeyboard.keyboard

import android.content.Context
import android.graphics.Paint

/**
 * 絵文字・記号の一覧。Unicode の範囲から作り、この端末のフォントで表示できる文字だけを残す
 * （表示できない文字は □ になるので出さない）。初めて開いたときに一度だけ作る。
 * 顔文字は assets/kaomoji.tsv（Mozc の顔文字の一覧から作ったもの）から読む。
 */
object SymbolCatalog {

    data class Category(val label: String, val items: List<String>)

    private class Spec(val label: String, val ranges: List<IntRange>, val extra: String = "")

    /** 記号の分類を先に、顔文字・絵文字をあとに並べる（顔文字は [KAOMOJI_AFTER] のあとに入れる） */
    private val SPECS = listOf(
        Spec("記号", listOf(0x2600..0x26FF, 0x2700..0x27BF)),
        Spec("矢印", listOf(0x2190..0x21FF, 0x27F0..0x27FF, 0x2900..0x297F, 0x2B00..0x2B2F)),
        Spec("数学", listOf(0x2200..0x22FF), extra = "±×÷°′″‰"),
        Spec(
            "日本語の記号",
            listOf(0x3000..0x303F, 0xFF01..0xFF5E, 0x2010..0x2027, 0x2030..0x205E, 0x2460..0x24FF, 0x3200..0x32FF, 0x3300..0x33FF),
            extra = "・ー〜※",
        ),
        Spec("図形", listOf(0x25A0..0x25FF, 0x2500..0x257F, 0x2580..0x259F)),
        Spec("文字", listOf(0x2100..0x214F, 0x0391..0x03C9, 0x0410..0x044F, 0x2150..0x218B, 0x20A0..0x20C0)),
        Spec("顔", listOf(0x1F600..0x1F64F, 0x1F910..0x1F92F, 0x1F970..0x1F97A, 0x1FAE0..0x1FAE8)),
        Spec("絵", listOf(0x1F300..0x1F5FF)),
        Spec("乗り物", listOf(0x1F680..0x1F6FF)),
        Spec("その他", listOf(0x1F930..0x1F96F, 0x1F97B..0x1F9FF, 0x1FA70..0x1FADF, 0x1FAF0..0x1FAFF)),
    )

    /** 顔文字の分類の名前（登録した顔文字もここに出す） */
    const val KAOMOJI = "顔文字"
    private const val KAOMOJI_AFTER = "文字"

    @Volatile private var cache: List<Category>? = null
    @Volatile private var tagCache: Map<String, List<String>>? = null

    fun categories(context: Context): List<Category> = cache ?: build(context).also { cache = it }

    private val SKIP_TYPES = setOf(
        Character.CONTROL, Character.FORMAT, Character.SPACE_SEPARATOR,
        Character.NON_SPACING_MARK, Character.ENCLOSING_MARK, Character.PRIVATE_USE,
        Character.UNASSIGNED,
    ).map { it.toInt() }.toSet()

    private fun build(context: Context): List<Category> {
        val paint = Paint()
        val unicode = SPECS.map { spec ->
            val seen = LinkedHashSet<String>()
            for (c in spec.extra) seen += c.toString()
            for (range in spec.ranges) {
                for (cp in range) {
                    if (Character.getType(cp) in SKIP_TYPES) continue
                    // 肌の色の修飾子は単独では使わない
                    if (cp in 0x1F3FB..0x1F3FF) continue
                    val s = String(Character.toChars(cp))
                    if (paint.hasGlyph(s)) seen += s
                }
            }
            Category(spec.label, seen.toList())
        }
        // 顔文字は記号の分類のあと、絵文字の前
        val at = unicode.indexOfFirst { it.label == KAOMOJI_AFTER } + 1
        return unicode.take(at) + kaomoji(context, paint) + unicode.drop(at)
    }

    /**
     * もとから付いているタグ（文字 → タグ）。顔文字は Mozc の読み（assets/kaomoji.tsv の3列目）、絵文字・記号は
     * Mozc の読みと説明（assets/symbol_tags.tsv）。異体字セレクタ（U+FE0F）は外した形で引く
     */
    fun tags(context: Context): Map<String, List<String>> = tagCache ?: loadTags(context).also { tagCache = it }

    private fun loadTags(context: Context): Map<String, List<String>> {
        val map = HashMap<String, List<String>>()
        fun read(name: String, keyCol: Int, tagCol: Int) = runCatching {
            context.assets.open(name).bufferedReader().useLines { lines ->
                for (line in lines) {
                    if (line.startsWith("#")) continue
                    val c = line.split('\t')
                    val key = c.getOrNull(keyCol)?.takeIf(String::isNotBlank) ?: continue
                    val tags = c.getOrNull(tagCol)?.split(' ')?.filter(String::isNotBlank).orEmpty()
                    if (tags.isNotEmpty()) map[key] = (map[key].orEmpty() + tags).distinct()
                }
            }
        }
        read("kaomoji.tsv", 1, 2)
        read("symbol_tags.tsv", 0, 1)
        return map
    }

    /** 文字のもとからのタグ。1字なら Unicode の英語の名前（小文字）も足す */
    fun defaultTags(context: Context, s: String): List<String> {
        val key = s.replace("\uFE0F", "")
        val base = tags(context)[key].orEmpty()
        val cp = key.codePointAt(0)
        val name = if (key.isNotEmpty() && Character.charCount(cp) == key.length) Character.getName(cp)?.lowercase() else null
        return if (name != null) base + name else base
    }

    /** 顔文字。気持ちの分類（笑い・驚き・汗・悲しみ・怒り・その他）の順に並べる。字が欠ける顔文字は出さない */
    private fun kaomoji(context: Context, paint: Paint): Category {
        val items = runCatching {
            context.assets.open("kaomoji.tsv").bufferedReader().useLines { lines ->
                lines.filter { !it.startsWith("#") }
                    .mapNotNull { it.split('\t').getOrNull(1)?.takeIf(String::isNotBlank) }
                    .filter { drawable(it, paint) }
                    .toList()
            }
        }.getOrDefault(emptyList())
        return Category(KAOMOJI, items)
    }

    /** 1字ずつ、この端末のフォントにあるか（重ねて付ける記号は、単独では字がないことがあるので見ない） */
    private fun drawable(s: String, paint: Paint): Boolean {
        var i = 0
        while (i < s.length) {
            val cp = s.codePointAt(i)
            i += Character.charCount(cp)
            val type = Character.getType(cp)
            if (type == Character.NON_SPACING_MARK.toInt() || type == Character.ENCLOSING_MARK.toInt() ||
                type == Character.SPACE_SEPARATOR.toInt() || type == Character.FORMAT.toInt()
            ) continue
            if (!paint.hasGlyph(String(Character.toChars(cp)))) return false
        }
        return true
    }
}
