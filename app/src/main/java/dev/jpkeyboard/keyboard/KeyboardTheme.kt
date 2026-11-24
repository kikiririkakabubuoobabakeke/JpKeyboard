package dev.jpkeyboard.keyboard

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.InsetDrawable
import android.graphics.drawable.LayerDrawable
import android.graphics.drawable.RippleDrawable
import android.view.Gravity
import dev.jpkeyboard.R
import dev.jpkeyboard.settings.Prefs

/**
 * キーボードの色。初期値は res/values（夜は values-night）の色で、設定の「色」で変えた色があればそれを使う。
 *
 * 利用者が選べるのは、背景・キー・機能キー・文字・差し色の5つと、全体に混ぜる色（色合い）。
 * 押したときの色や吹き出し、薄い文字などは、選んだ色から作る（選んでいなければ初期値のまま）。
 */
data class KeyboardTheme(
    val background: Int,
    val key: Int,
    val funcKey: Int,
    val pressed: Int,
    val text: Int,
    val hint: Int,
    val accent: Int,
    val accentText: Int,
    val balloon: Int,
    val balloonSelected: Int,
    val divider: Int,
    /** 候補バーまわり（変換候補・ボタン・変換一覧・エージェントパネル）の色。null ならキーボードと同じ */
    private val barTheme: KeyboardTheme? = null,
) {
    /** 候補バーまわりで使う色 */
    val bar: KeyboardTheme get() = barTheme ?: this

    /** 押したときに広がる波紋だけの背景（候補など） */
    fun ripple(): Drawable = RippleDrawable(ColorStateList.valueOf(pressed), null, ColorDrawable(Color.WHITE))

    /** 線の太さ。高密度の画面でも細く見えるよう、0.7dp（1画素より細くはしない） */
    fun lineWidth(context: Context): Float = (0.7f * context.resources.displayMetrics.density).coerceAtLeast(1f)

    /** 地の色にノイズを重ねた、紙のような背景 */
    fun paper(context: Context): Drawable = Paper.drawable(context, background)

    /** スペースで選んでいる候補：塗らずに、文字の下に差し色の線を引いて示す */
    fun selectedCell(context: Context): Drawable {
        val d = context.resources.displayMetrics.density
        val line = GradientDrawable().apply { setColor(accent) }
        // 下線は文字の幅に合わせ、下から少し上げる
        val layers = LayerDrawable(arrayOf(line)).apply {
            setLayerGravity(0, Gravity.BOTTOM or Gravity.FILL_HORIZONTAL)
            setLayerHeight(0, (1.5f * d).toInt().coerceAtLeast(2))
            setLayerInset(0, (10 * d).toInt(), 0, (10 * d).toInt(), (7 * d).toInt())
        }
        return RippleDrawable(ColorStateList.valueOf(pressed), layers, ColorDrawable(Color.WHITE))
    }

    /** 文字種ボタンなど：候補と見分けがつくよう、塗らずに細い線の四角で囲む */
    fun formButton(context: Context): Drawable {
        val d = context.resources.displayMetrics.density
        val frame = GradientDrawable().apply {
            setColor(Color.TRANSPARENT)
            setStroke(lineWidth(context).toInt().coerceAtLeast(1), strongLine)
        }
        return RippleDrawable(
            ColorStateList.valueOf(pressed),
            InsetDrawable(frame, (4 * d).toInt(), (7 * d).toInt(), (4 * d).toInt(), (7 * d).toInt()),
            null,
        )
    }

    /** 枠に使う、区切り線より少しだけ濃い線の色 */
    val strongLine: Int get() = mix(background, text, 0.28f)

    companion object {
        /** いまの色。キーボードの各ビューは作るときにこれを読む。色を変えたらビューを作り直す */
        @Volatile private var current: KeyboardTheme? = null

        fun current(context: Context): KeyboardTheme = current ?: load(context, Prefs(context)).also { current = it }

        /** 色を設定から読み直す。前と変わっていれば true（ビューを作り直す） */
        fun reload(context: Context, prefs: Prefs): Boolean {
            val next = load(context, prefs)
            if (next == current) return false
            current = next
            return true
        }

        /**
         * 何も選んでいないときの色。
         * system が false なら「デフォルト」（白に近い地のモノトーン。端末が暗い表示でも白のまま）、
         * true なら「システム既定」（青い差し色の、以前のデフォルト。端末の明るい・暗いの表示に合わせて変わる）
         */
        fun defaults(context: Context, system: Boolean = false): KeyboardTheme = if (system) systemDefaults(context) else KeyboardTheme(
            background = context.getColor(R.color.mono_keyboard_bg),
            key = context.getColor(R.color.mono_key_bg),
            funcKey = context.getColor(R.color.mono_func_key_bg),
            pressed = context.getColor(R.color.mono_key_pressed),
            text = context.getColor(R.color.mono_key_text),
            hint = context.getColor(R.color.mono_key_hint),
            accent = context.getColor(R.color.mono_key_enter),
            accentText = context.getColor(R.color.mono_key_enter_text),
            balloon = context.getColor(R.color.mono_balloon_bg),
            balloonSelected = context.getColor(R.color.mono_balloon_selected),
            divider = context.getColor(R.color.mono_candidate_divider),
        )

        private fun systemDefaults(context: Context): KeyboardTheme = KeyboardTheme(
            background = context.getColor(R.color.keyboard_bg),
            key = context.getColor(R.color.key_bg),
            funcKey = context.getColor(R.color.func_key_bg),
            pressed = context.getColor(R.color.key_pressed),
            text = context.getColor(R.color.key_text),
            hint = context.getColor(R.color.key_hint),
            accent = context.getColor(R.color.key_enter),
            accentText = context.getColor(R.color.key_enter_text),
            balloon = context.getColor(R.color.balloon_bg),
            balloonSelected = context.getColor(R.color.balloon_selected),
            divider = context.getColor(R.color.candidate_divider),
        )

        fun load(context: Context, prefs: Prefs): KeyboardTheme = load(context, prefs.themeColors, prefs.themeTintPercent)

        /** 色を指定して作る。設定画面の見本で、保存する前の色を試すのにも使う */
        fun load(context: Context, custom: Prefs.ThemeColors, tintPercent: Int): KeyboardTheme {
            var t = defaults(context, custom.systemBase)
            custom.background?.let { t = t.copy(background = it) }
            custom.key?.let { t = t.copy(key = it) }
            custom.funcKey?.let { t = t.copy(funcKey = it) }
            custom.text?.let { t = t.copy(text = it, divider = withAlpha(it, 0x33)) }
            custom.accent?.let { t = t.copy(accent = it, accentText = readableOn(it)) }
            // 背景・キー・文字のどれかを変えたら、押したときの色・薄い文字・吹き出しも合わせて作り直す
            if (custom.key != null || custom.text != null) {
                t = t.copy(
                    pressed = mix(t.key, t.text, 0.3f),
                    hint = mix(t.text, t.key, 0.45f),
                    balloon = mix(t.key, t.text, 0.08f),
                )
            }
            if (custom.accent != null || custom.key != null || custom.text != null) {
                t = t.copy(balloonSelected = mix(t.balloon, t.accent, 0.35f))
            }
            // 全体の色合い：地の色（背景・キー・機能キー・押したとき・吹き出し）に、選んだ色を混ぜる
            val tint = custom.tint
            val strength = tintPercent / 100f
            if (tint != null && strength > 0f) {
                t = t.copy(
                    background = mix(t.background, tint, strength),
                    key = mix(t.key, tint, strength),
                    funcKey = mix(t.funcKey, tint, strength),
                    pressed = mix(t.pressed, tint, strength),
                    balloon = mix(t.balloon, tint, strength),
                )
            }
            // 候補バーまわりの色。どちらかを選んでいれば、ボタンの地・押したとき・薄い文字・区切り線もそこから作る
            if (custom.barBackground != null || custom.barText != null) {
                val bg = custom.barBackground ?: t.background
                val fg = custom.barText ?: t.text
                t = t.copy(
                    barTheme = t.copy(
                        background = bg,
                        key = mix(bg, fg, 0.08f),
                        funcKey = mix(bg, fg, 0.12f),
                        pressed = mix(bg, fg, 0.25f),
                        text = fg,
                        hint = mix(fg, bg, 0.45f),
                        divider = withAlpha(fg, 0x33),
                    ),
                )
            }
            return t
        }

        /** a と b を ratio（0 なら a、1 なら b）で混ぜる */
        fun mix(a: Int, b: Int, ratio: Float): Int {
            val r = ratio.coerceIn(0f, 1f)
            fun ch(shift: Int) = (((a shr shift) and 0xFF) * (1 - r) + ((b shr shift) and 0xFF) * r).toInt() and 0xFF
            return (ch(24) shl 24) or (ch(16) shl 16) or (ch(8) shl 8) or ch(0)
        }

        private fun withAlpha(color: Int, alpha: Int) = (color and 0x00FFFFFF) or (alpha shl 24)

        /** 地の色の上で読みやすい文字の色（白か黒） */
        fun readableOn(color: Int): Int {
            val luminance = 0.299 * Color.red(color) + 0.587 * Color.green(color) + 0.114 * Color.blue(color)
            return if (luminance > 160) 0xFF1B1C1E.toInt() else Color.WHITE
        }
    }
}
