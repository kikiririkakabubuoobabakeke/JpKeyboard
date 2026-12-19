package dev.jpkeyboard.keyboard

import android.content.Context
import android.graphics.Paint
import android.os.Handler
import android.os.Looper
import java.util.concurrent.ConcurrentHashMap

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

    private val buildLock = Any()
    private val tagLock = Any()
    private val preloadLock = Any()
    private val tagsPreloadLock = Any()
    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }

    @Volatile private var cache: List<Category>? = null
    @Volatile private var tagCache: Map<String, List<String>>? = null
    @Volatile private var normalizedTagCache: Map<String, List<String>>? = null
    /** タグ辞書に載っていない単一コードポイントの正規化済み Unicode 名キャッシュ */
    private val unicodeNameCache = ConcurrentHashMap<Int, List<String>>()

    private var preloading = false
    private val pendingReadyCallbacks = ArrayList<() -> Unit>()
    private var preloadingTags = false
    private val pendingTagsCallbacks = ArrayList<() -> Unit>()

    /** カテゴリ・タグ・正規化済みタグ索引がすべて構築済みなら true */
    fun isReady(): Boolean = cache != null && tagCache != null && normalizedTagCache != null

    /** タグ辞書が読み込み済みなら true */
    fun isTagsReady(): Boolean = tagCache != null

    /**
     * カテゴリ一覧・タグ辞書・正規化済みタグ索引をバックグラウンドスレッドで事前構築する。
     * 既に構築済みなら即座に [onReady] を呼ぶ。構築完了時はメインスレッドで [onReady] を呼ぶ。
     */
    fun preloadAsync(context: Context, onReady: (() -> Unit)? = null) {
        if (isReady()) {
            onReady?.invoke()
            return
        }
        val appCtx = context.applicationContext ?: context
        val startThread: Boolean
        synchronized(preloadLock) {
            if (isReady()) {
                startThread = false
            } else {
                if (onReady != null) pendingReadyCallbacks += onReady
                if (preloading) return
                preloading = true
                startThread = true
            }
        }
        if (!startThread) {
            onReady?.invoke()
            return
        }
        Thread({
            try {
                val cats = categories(appCtx)
                val norm = normalizedTagIndex(appCtx)
                // タグ辞書に載っていない1文字記号の Unicode 名も事前に正規化してキャッシュする
                for (cat in cats) {
                    for (item in cat.items) {
                        val key = stripVariationSelector(item)
                        if (key.isEmpty() || norm.containsKey(key)) continue
                        val cp = key.codePointAt(0)
                        if (Character.charCount(cp) == key.length) {
                            unicodeNameTag(cp)
                        }
                    }
                }
            } finally {
                val callbacks: List<() -> Unit>
                synchronized(preloadLock) {
                    preloading = false
                    callbacks = pendingReadyCallbacks.toList()
                    pendingReadyCallbacks.clear()
                }
                if (callbacks.isNotEmpty()) {
                    mainHandler.post { callbacks.forEach { it() } }
                }
            }
        }, "SymbolCatalog-preload").start()
    }

    /** タグ辞書のみバックグラウンドで事前ロードする（設定画面など、グリフ一覧が不要な箇所向け） */
    fun preloadTagsAsync(context: Context, onReady: (() -> Unit)? = null) {
        if (isTagsReady()) {
            onReady?.invoke()
            return
        }
        val appCtx = context.applicationContext ?: context
        val startThread: Boolean
        synchronized(tagsPreloadLock) {
            if (isTagsReady()) {
                startThread = false
            } else {
                if (onReady != null) pendingTagsCallbacks += onReady
                if (preloadingTags) return
                preloadingTags = true
                startThread = true
            }
        }
        if (!startThread) {
            onReady?.invoke()
            return
        }
        Thread({
            try {
                tags(appCtx)
            } finally {
                val callbacks: List<() -> Unit>
                synchronized(tagsPreloadLock) {
                    preloadingTags = false
                    callbacks = pendingTagsCallbacks.toList()
                    pendingTagsCallbacks.clear()
                }
                if (callbacks.isNotEmpty()) {
                    mainHandler.post { callbacks.forEach { it() } }
                }
            }
        }, "SymbolCatalog-tags").start()
    }

    fun categories(context: Context): List<Category> = cache ?: synchronized(buildLock) {
        cache ?: build(context.applicationContext ?: context).also { cache = it }
    }

    private val SKIP_TYPES = setOf(
        Character.CONTROL, Character.FORMAT, Character.SPACE_SEPARATOR,
        Character.NON_SPACING_MARK, Character.ENCLOSING_MARK, Character.PRIVATE_USE,
        Character.UNASSIGNED,
    ).map { it.toInt() }.toSet()

    private fun build(context: Context): List<Category> {
        val paint = Paint()
        // コードポイント単位で hasGlyph 結果をキャッシュし、重複 JNI 呼び出し（特に顔文字の頻出文字）を排除する
        val glyphCache = HashMap<Int, Boolean>(1024)
        val unicode = SPECS.map { spec ->
            val seen = LinkedHashSet<String>()
            for (c in spec.extra) seen += c.toString()
            for (range in spec.ranges) {
                for (cp in range) {
                    if (Character.getType(cp) in SKIP_TYPES) continue
                    // 肌の色の修飾子は単独では使わない
                    if (cp in 0x1F3FB..0x1F3FF) continue
                    val cached = glyphCache[cp]
                    if (cached == false) continue
                    val s = String(Character.toChars(cp))
                    val ok = cached ?: paint.hasGlyph(s).also { glyphCache[cp] = it }
                    if (ok) seen += s
                }
            }
            Category(spec.label, seen.toList())
        }
        // 顔文字は記号の分類のあと、絵文字の前
        val at = unicode.indexOfFirst { it.label == KAOMOJI_AFTER } + 1
        return unicode.take(at) + kaomoji(context, paint, glyphCache) + unicode.drop(at)
    }

    /**
     * もとから付いているタグ（文字 → タグ）。顔文字は Mozc の読み（assets/kaomoji.tsv の3列目）、絵文字・記号は
     * Mozc の読みと説明（assets/symbol_tags.tsv）。異体字セレクタ（U+FE0F）は外した形で引く
     */
    fun tags(context: Context): Map<String, List<String>> = tagCache ?: synchronized(tagLock) {
        tagCache ?: loadTags(context.applicationContext ?: context).also { tagCache = it }
    }

    /**
     * 検索用に事前正規化したデフォルトタグ索引（文字 → 正規化済みタグ＋Unicode 名の並び）。
     * 一度構築してキャッシュし、検索ごとの大量 StringBuilder / Character.getName() 呼び出しを排除する
     */
    fun normalizedTagIndex(context: Context): Map<String, List<String>> = normalizedTagCache ?: synchronized(tagLock) {
        normalizedTagCache ?: buildNormalizedTagIndex(tags(context)).also { normalizedTagCache = it }
    }

    /** 文字のもとからのタグを事前正規化済みリストで返す（[SymbolSearch] 向け） */
    fun normalizedDefaultTags(context: Context, s: String): List<String> =
        normalizedDefaultTagsFromIndex(normalizedTagIndex(context), s)

    internal fun normalizedDefaultTagsFromIndex(index: Map<String, List<String>>, s: String): List<String> {
        val key = stripVariationSelector(s)
        if (key.isEmpty()) return emptyList()
        index[key]?.let { return it }
        val cp = key.codePointAt(0)
        return if (Character.charCount(cp) == key.length) unicodeNameTag(cp) else emptyList()
    }

    private fun unicodeNameTag(cp: Int): List<String> {
        unicodeNameCache[cp]?.let { return it }
        val norm = Character.getName(cp)?.let { SymbolSearch.normalize(it) }?.takeIf { it.isNotEmpty() }
        val list = if (norm != null) listOf(norm) else emptyList()
        unicodeNameCache[cp] = list
        return list
    }

    private fun buildNormalizedTagIndex(rawTags: Map<String, List<String>>): Map<String, List<String>> {
        val out = HashMap<String, List<String>>(rawTags.size * 2)
        val seen = LinkedHashSet<String>()
        for ((key, tags) in rawTags) {
            seen.clear()
            for (t in tags) {
                val n = SymbolSearch.normalize(t)
                if (n.isNotEmpty()) seen.add(n)
            }
            if (key.isNotEmpty()) {
                val cp = key.codePointAt(0)
                if (Character.charCount(cp) == key.length) {
                    val name = Character.getName(cp)?.let { SymbolSearch.normalize(it) }
                    if (!name.isNullOrEmpty()) seen.add(name)
                }
            }
            if (seen.isNotEmpty()) {
                out[key] = ArrayList(seen)
            }
        }
        return out
    }

    private fun loadTags(context: Context): Map<String, List<String>> {
        val map = HashMap<String, List<String>>()
        fun read(name: String, keyCol: Int, tagCol: Int) = runCatching {
            context.assets.open(name).bufferedReader().useLines { lines ->
                for (line in lines) {
                    if (line.startsWith("#")) continue
                    val c = line.split('\t')
                    val key = c.getOrNull(keyCol)?.takeIf(String::isNotBlank) ?: continue
                    val tags = c.getOrNull(tagCol)?.split(' ')?.filter(String::isNotBlank).orEmpty()
                    if (tags.isNotEmpty()) {
                        val prev = map[key]
                        map[key] = if (prev == null) tags.distinct() else (prev + tags).distinct()
                    }
                }
            }
        }
        read("kaomoji.tsv", 1, 2)
        read("symbol_tags.tsv", 0, 1)
        return map
    }

    /** 文字のもとからのタグ。1字なら Unicode の英語の名前（小文字）も足す */
    fun defaultTags(context: Context, s: String): List<String> {
        val key = stripVariationSelector(s)
        if (key.isEmpty()) return emptyList()
        val base = tags(context)[key].orEmpty()
        val cp = key.codePointAt(0)
        val name = if (Character.charCount(cp) == key.length) Character.getName(cp)?.lowercase() else null
        return if (name != null) base + name else base
    }

    private fun stripVariationSelector(s: String): String =
        if (s.indexOf('\uFE0F') >= 0) s.replace("\uFE0F", "") else s

    /** 顔文字。気持ちの分類（笑い・驚き・汗・悲しみ・怒り・その他）の順に並べる。字が欠ける顔文字は出さない */
    private fun kaomoji(context: Context, paint: Paint, glyphCache: HashMap<Int, Boolean>): Category {
        val items = runCatching {
            context.assets.open("kaomoji.tsv").bufferedReader().useLines { lines ->
                lines.filter { !it.startsWith("#") }
                    .mapNotNull { it.split('\t').getOrNull(1)?.takeIf(String::isNotBlank) }
                    .filter { drawable(it, paint, glyphCache) }
                    .toList()
            }
        }.getOrDefault(emptyList())
        return Category(KAOMOJI, items)
    }

    /** 1字ずつ、この端末のフォントにあるか（重ねて付ける記号は、単独では字がないことがあるので見ない） */
    private fun drawable(s: String, paint: Paint, glyphCache: HashMap<Int, Boolean>): Boolean {
        var i = 0
        while (i < s.length) {
            val cp = s.codePointAt(i)
            i += Character.charCount(cp)
            val type = Character.getType(cp)
            if (type == Character.NON_SPACING_MARK.toInt() || type == Character.ENCLOSING_MARK.toInt() ||
                type == Character.SPACE_SEPARATOR.toInt() || type == Character.FORMAT.toInt()
            ) continue
            val ok = glyphCache[cp] ?: paint.hasGlyph(String(Character.toChars(cp))).also { glyphCache[cp] = it }
            if (!ok) return false
        }
        return true
    }
}
