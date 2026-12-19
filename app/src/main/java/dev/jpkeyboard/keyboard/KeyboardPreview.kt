package dev.jpkeyboard.keyboard

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.view.View
import dev.jpkeyboard.settings.Prefs

/**
 * 色の設定画面などに出す、キーボードの見本。本物のキーボードと同じ並び（US配列準拠の11列上段＋9列中段）を小さく描き、
 * 候補の選択枠・押しているキーと吹き出し・改行キー・全方向のフリック記号のヒントも見えるようにする。
 */
@SuppressLint("ViewConstructor")
class KeyboardPreview(
    context: Context,
    theme: KeyboardTheme,
    flickMap: FlickMap = FlickMap.DEFAULT,
) : View(context) {

    var theme: KeyboardTheme = theme
        set(value) {
            if (field == value) return
            field = value
            updateThemeCache()
            invalidate()
        }

    var flickMap: FlickMap = flickMap
        set(value) {
            if (field === value) return
            field = value
            invalidate()
        }

    var mode: KeyboardView.Mode = KeyboardView.Mode.KANA
        set(value) {
            if (field == value) return
            field = value
            invalidate()
        }

    /** 押している見本にするキー */
    private val pressedKeyChar = 'i'
    private val candidates = listOf("変換", "返還", "変化", "辺幹")

    private val prefs = Prefs(context)
    private val d = resources.displayMetrics.density
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val line = Paint()
    /** 紙のざらつき。地の明暗が変わったときだけ作り直す（RGB スライダー移動での毎フレーム再生成を避ける） */
    private var paper: Paper.Layer? = null
    private var paperDark: Boolean? = null
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply { typeface = KeyboardFonts.regular(context); textAlign = Paint.Align.CENTER }
    private val rect = RectF()
    private val pressedRect = RectF()

    private var cachedRows: List<List<Key>> = KeyboardLayout.rows
    private var rowWeights = FloatArray(0)
    private var cachedKeyScale: Float = Prefs.TEXT_SCALE_BASE
    private var cachedCandidateScale: Float = Prefs.TEXT_SCALE_BASE
    private var cachedLineWidth: Float = 1f

    init {
        refreshPrefs()
        updateThemeCache()
    }

    /** 設定（キー配列・文字倍率）を読み直してキャッシュを更新する */
    fun refreshPrefs() {
        cachedRows = KeyboardLayout.rows(prefs.keyMap)
        rowWeights = FloatArray(cachedRows.size) { r ->
            var sum = 0f
            for (k in cachedRows[r]) sum += k.weight
            sum
        }
        cachedKeyScale = prefs.keyTextScalePercent / 100f * Prefs.TEXT_SCALE_BASE
        cachedCandidateScale = prefs.candidateTextScalePercent / 100f * Prefs.TEXT_SCALE_BASE
    }

    private fun updateThemeCache() {
        val t = theme
        cachedLineWidth = t.lineWidth(context)
        line.color = t.divider
        line.strokeWidth = cachedLineWidth
        stroke.color = t.strongLine
        stroke.strokeWidth = cachedLineWidth
        val dark = isDark(t.background)
        if (paper == null || paperDark != dark) {
            paper = Paper.Layer(context, t.background)
            paperDark = dark
        }
    }

    private fun isDark(color: Int): Boolean =
        0.299 * Color.red(color) + 0.587 * Color.green(color) + 0.114 * Color.blue(color) < 128

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        refreshPrefs()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        // 本物より低く：候補バー 1 段とキー 5 段
        setMeasuredDimension(w, resolveSize((w * 0.62f).toInt().coerceAtMost((260 * d).toInt()), heightMeasureSpec))
    }

    override fun onDraw(canvas: Canvas) {
        val t = theme
        val kana = mode == KeyboardView.Mode.KANA
        canvas.drawColor(t.background)
        val w = width.toFloat()
        val barH = height * 0.16f
        val rows = cachedRows
        val rowH = (height - barH) / rows.size
        val gap = 2 * d
        val keyScale = cachedKeyScale
        val candidateScale = cachedCandidateScale

        // 候補バー：候補バーまわりの色で描く。1 つ目を選んでいる（差し色の下線）
        fill.color = t.bar.background
        canvas.drawRect(0f, 0f, w, barH, fill)
        text.textSize = barH * 0.42f * candidateScale
        text.color = t.bar.text
        val cellW = w / candidates.size
        for (i in candidates.indices) {
            val c = candidates[i]
            val cx = cellW * i + cellW / 2
            if (i == 0) {
                // 選んでいる候補は、文字の下の差し色の線で示す
                fill.color = t.accent
                canvas.drawRect(cellW * i + 10 * d, barH - 6 * d - 1.5f * d, cellW * (i + 1) - 10 * d, barH - 6 * d, fill)
            } else {
                fill.color = t.bar.divider
                canvas.drawRect(cellW * i, barH * 0.3f, cellW * i + maxOf(1f, d * 0.7f), barH * 0.7f, fill)
            }
            canvas.drawText(c, cx, barH / 2 - (text.ascent() + text.descent()) / 2, text)
        }

        var hasPressed = false
        for (r in rows.indices) {
            val row = rows[r]
            val inset = w * KeyboardLayout.horizontalInsetRatio(r)
            val rowW = w - inset * 2
            val unit = rowW / rowWeights[r]
            var x = inset
            val top = barH + rowH * r
            for (ki in row.indices) {
                val key = row[ki]
                val kw = unit * key.weight
                rect.set(x, top, x + kw, top + rowH)
                val charAction = key.action as? KeyAction.Text
                val pressed = charAction?.c == pressedKeyChar
                // 札にせず、キーの範囲をそのまま平らに塗る（文字キーは地と同じ色）
                fill.color = when {
                    pressed -> t.pressed
                    key.action is KeyAction.Text || key.action == KeyAction.Space -> t.key
                    else -> t.funcKey
                }
                if (fill.color != t.background) canvas.drawRect(rect, fill)
                if (pressed) {
                    pressedRect.set(rect)
                    hasPressed = true
                }
                x += kw
            }
        }
        paper?.draw(canvas, 0f, barH, w, height.toFloat())

        // キーの境目の線：段の境目は端から端まで、キーの境目は上下を少し短く
        for (r in rows.indices) {
            val row = rows[r]
            val inset = w * KeyboardLayout.horizontalInsetRatio(r)
            val unit = (w - inset * 2) / rowWeights[r]
            val top = barH + rowH * r
            canvas.drawLine(0f, top, w, top, line)
            var x = inset
            for (i in row.indices) {
                val key = row[i]
                if (i > 0 || inset > 0f) canvas.drawLine(x, top + rowH * 0.2f, x, top + rowH * 0.8f, line)
                x += unit * key.weight
            }
            if (inset > 0f) canvas.drawLine(x, top + rowH * 0.2f, x, top + rowH * 0.8f, line)
        }

        for (r in rows.indices) {
            val row = rows[r]
            val inset = w * KeyboardLayout.horizontalInsetRatio(r)
            val rowW = w - inset * 2
            val unit = rowW / rowWeights[r]
            var x = inset
            val top = barH + rowH * r
            for (ki in row.indices) {
                val key = row[ki]
                val kw = unit * key.weight
                rect.set(x + gap, top + gap, x + kw - gap, top + rowH - gap)
                val charAction = key.action as? KeyAction.Text
                val label = labelOf(key.action, kana)
                text.color = if (key.action == KeyAction.Enter) t.accent else t.text
                text.textSize = rowH * keyScale * if (label.length > 1) 0.28f else 0.42f
                canvas.drawText(label, rect.centerX(), rect.centerY() - (text.ascent() + text.descent()) / 2, text)

                if (charAction != null) {
                    text.color = t.hint
                    text.textSize = rowH * keyScale * 0.19f
                    val hx = rect.left + text.textSize * 0.68f
                    flickMap.get(charAction.c, FlickDirection.UP)?.let { raw ->
                        val sym = FlickMap.resolveSymbol(raw, kana)
                        canvas.drawText(sym, hx, rect.top - text.ascent() + d, text)
                    }
                    flickMap.get(charAction.c, FlickDirection.DOWN)?.let { raw ->
                        val sym = FlickMap.resolveSymbol(raw, kana)
                        canvas.drawText(sym, hx, rect.bottom - text.descent() - d, text)
                    }
                    val midY = rect.centerY() - (text.descent() + text.ascent()) / 2
                    flickMap.get(charAction.c, FlickDirection.RIGHT)?.let { raw ->
                        val sym = FlickMap.resolveSymbol(raw, kana)
                        canvas.drawText(sym, rect.right - text.textSize * 0.6f, midY, text)
                    }
                    flickMap.get(charAction.c, FlickDirection.LEFT)?.let { raw ->
                        val sym = FlickMap.resolveSymbol(raw, kana)
                        canvas.drawText(sym, rect.left + text.textSize * 0.6f, midY, text)
                    }
                }
                x += kw
            }
        }

        // 押しているキーの吹き出し（フリック記号付き）
        if (hasPressed) {
            val k = pressedRect
            val bw = k.width() * 1.6f
            val bh = rowH * 1.25f
            rect.set(k.centerX() - bw / 2, k.top - bh - gap, k.centerX() + bw / 2, k.top - gap)
            fill.color = t.balloon
            canvas.drawRect(rect, fill)
            canvas.drawRect(rect, stroke)
            text.color = t.text
            text.textSize = bh * 0.46f
            canvas.drawText(pressedKeyChar.toString(), rect.centerX(), rect.centerY() - (text.ascent() + text.descent()) / 2, text)
            text.color = t.hint
            text.textSize = bh * 0.22f
            flickMap.get(pressedKeyChar, FlickDirection.UP)?.let {
                canvas.drawText(FlickMap.resolveSymbol(it, kana), rect.centerX(), rect.top - text.ascent() + 2 * d, text)
            }
            flickMap.get(pressedKeyChar, FlickDirection.DOWN)?.let {
                canvas.drawText(FlickMap.resolveSymbol(it, kana), rect.centerX(), rect.bottom - text.descent() - 2 * d, text)
            }
        }
    }

    private fun labelOf(a: KeyAction, kana: Boolean): String = when (a) {
        is KeyAction.Text -> when {
            kana && a.c == '-' -> "ー"
            kana && a.c == ',' -> "、"
            kana && a.c == '.' -> "。"
            else -> a.c.toString()
        }
        is KeyAction.Symbol -> a.text
        KeyAction.Backspace -> "⌫"
        KeyAction.Shift -> "⇧"
        KeyAction.Space -> if (kana) "空白" else "space"
        KeyAction.Enter -> "↵"
        KeyAction.ToggleMode -> if (kana) "あ→A" else "A→あ"
        is KeyAction.Arrow -> if (a.dir == FlickDirection.LEFT) "◀" else "▶"
        KeyAction.Emoji -> "☺"
        is KeyAction.CursorMove, KeyAction.ImePicker -> ""
    }
}
