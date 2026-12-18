package dev.jpkeyboard.keyboard

import android.content.Context
import android.content.SharedPreferences
import android.graphics.Typeface
import android.graphics.fonts.Font
import android.graphics.fonts.FontFamily
import android.graphics.fonts.FontStyle
import dev.jpkeyboard.R
import dev.jpkeyboard.settings.Prefs

/** キーボードの字の種類。英字と日本語で別々に選ぶ（設定の「英字の字」「日本語の字」） */
enum class KeyboardFont(val label: String) {
    /** M+ 1 Code（英字は等幅） */
    A("タイプA"),
    /** M+ 3（英字は字ごとの幅） */
    B("タイプB"),
    ;

    companion object {
        /** 何も選んでいないときの字。英字は M+ 1 Code、日本語は M+ 3 */
        val DEFAULT_LATIN = A
        val DEFAULT_JAPANESE = B
        fun of(name: String?, default: KeyboardFont): KeyboardFont = entries.firstOrNull { it.name == name } ?: default
    }
}

/**
 * キーボードで使う字。英字の字 → 日本語の字 → 端末の字（絵文字・矢印など）の順に、その字を持つものを使う。
 * 英字用のフォントは英字しか持たないように作ってある（tools/fonts/latin_only.py）ので、かな・漢字は日本語の字になる。
 * M+ FONTS は SIL Open Font License 1.1。組み合わせと太さごとに一度だけ作り、キーボードのどのビューでも使い回す
 */
object KeyboardFonts {
    private val cache = HashMap<Triple<KeyboardFont, KeyboardFont, Int>, Typeface>()

    @Volatile private var initialized = false
    @Volatile private var currentLatin: KeyboardFont = KeyboardFont.DEFAULT_LATIN
    @Volatile private var currentJapanese: KeyboardFont = KeyboardFont.DEFAULT_JAPANESE
    @Volatile private var cachedRegular: Typeface? = null
    @Volatile private var cachedBold: Typeface? = null

    /** フォント設定が変わるたびに増える世代番号（設定画面のフォント適用済み判定に使う） */
    @Volatile var generation: Int = 0
        private set

    // SharedPreferences はリスナーを WeakHashMap で保持するため、強参照で握っておく
    private var prefsListener: SharedPreferences.OnSharedPreferenceChangeListener? = null
    private var watchedPrefs: SharedPreferences? = null

    private fun ensureInitialized(context: Context) {
        if (initialized) return
        synchronized(this) {
            if (initialized) return
            val appCtx = context.applicationContext ?: context
            val sp = appCtx.getSharedPreferences(Prefs.NAME, Context.MODE_PRIVATE)
            currentLatin = KeyboardFont.of(sp.getString(Prefs.KEYBOARD_FONT_LATIN, null), KeyboardFont.DEFAULT_LATIN)
            currentJapanese = KeyboardFont.of(sp.getString(Prefs.KEYBOARD_FONT_JAPANESE, null), KeyboardFont.DEFAULT_JAPANESE)
            val listener = SharedPreferences.OnSharedPreferenceChangeListener { shared, key ->
                if (key == null || key == Prefs.KEYBOARD_FONT_LATIN || key == Prefs.KEYBOARD_FONT_JAPANESE) {
                    val nextLatin = KeyboardFont.of(shared.getString(Prefs.KEYBOARD_FONT_LATIN, null), KeyboardFont.DEFAULT_LATIN)
                    val nextJapanese = KeyboardFont.of(shared.getString(Prefs.KEYBOARD_FONT_JAPANESE, null), KeyboardFont.DEFAULT_JAPANESE)
                    if (nextLatin != currentLatin || nextJapanese != currentJapanese) {
                        currentLatin = nextLatin
                        currentJapanese = nextJapanese
                        cachedRegular = null
                        cachedBold = null
                        generation++
                    }
                }
            }
            prefsListener = listener
            watchedPrefs = sp
            sp.registerOnSharedPreferenceChangeListener(listener)
            initialized = true
        }
    }

    /** いま設定で選んでいる字 */
    fun regular(context: Context): Typeface {
        cachedRegular?.let { return it }
        ensureInitialized(context)
        val gen = generation
        val tf = get(context, currentLatin, currentJapanese, FontStyle.FONT_WEIGHT_NORMAL)
        if (generation == gen) cachedRegular = tf
        return tf
    }

    /** 太字。太字の字は入れていないので、端末が太らせて描く */
    fun bold(context: Context): Typeface {
        cachedBold?.let { return it }
        ensureInitialized(context)
        val gen = generation
        val tf = get(context, currentLatin, currentJapanese, FontStyle.FONT_WEIGHT_BOLD)
        if (generation == gen) cachedBold = tf
        return tf
    }

    fun get(context: Context, latin: KeyboardFont, japanese: KeyboardFont, weight: Int): Typeface = synchronized(cache) {
        val appCtx = context.applicationContext ?: context
        cache.getOrPut(Triple(latin, japanese, weight)) { build(appCtx, latin, japanese, weight) }
    }

    private fun build(context: Context, latin: KeyboardFont, japanese: KeyboardFont, weight: Int): Typeface = runCatching {
        val res = context.resources
        fun family(id: Int) = FontFamily.Builder(Font.Builder(res, id).build()).build()
        val latinFamily = family(if (latin == KeyboardFont.A) R.font.mplus1code_latin else R.font.mplus3_latin)
        val builder = Typeface.CustomFallbackBuilder(latinFamily)
        when (japanese) {
            // M+ 1 Code にない漢字は M+ 3 で出す
            KeyboardFont.A -> builder.addCustomFallback(family(R.font.mplus1code_regular)).addCustomFallback(family(R.font.mplus3_regular))
            KeyboardFont.B -> builder.addCustomFallback(family(R.font.mplus3_regular))
        }
        builder.setSystemFallback("sans-serif")
            .setStyle(FontStyle(weight, FontStyle.FONT_SLANT_UPRIGHT))
            .build()
    }.getOrElse { if (weight >= FontStyle.FONT_WEIGHT_BOLD) Typeface.DEFAULT_BOLD else Typeface.DEFAULT }
}
