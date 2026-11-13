package dev.jpkeyboard.keyboard

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.view.View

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

    private val d = resources.displayMetrics.density
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val shadow = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x22000000 }
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER }
    private val rect = RectF()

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
        val rows = KeyboardLayout.rows
        val rowH = (height - barH) / rows.size
        val gap = 2 * d
        val radius = 5.5f * d

        // 候補バー：候補バーまわりの色で描く。1 つ目を選んでいる（差し色の枠）
        fill.color = t.bar.background
        canvas.drawRect(0f, 0f, w, barH, fill)
        text.textSize = barH * 0.42f
        text.color = t.bar.text
        val cellW = w / candidates.size
        candidates.forEachIndexed { i, c ->
            val cx = cellW * i + cellW / 2
            if (i == 0) {
                stroke.color = t.accent
                stroke.strokeWidth = maxOf(1f, d)
                rect.set(cellW * i + 4 * d, 5 * d, cellW * (i + 1) - 4 * d, barH - 5 * d)
                canvas.drawRoundRect(rect, 6 * d, 6 * d, stroke)
            } else {
                fill.color = t.bar.divider
                canvas.drawRect(cellW * i, barH * 0.3f, cellW * i + maxOf(1f, d * 0.7f), barH * 0.7f, fill)
            }
            canvas.drawText(c, cx, barH / 2 - (text.ascent() + text.descent()) / 2, text)
        }

        var pressedRect: RectF? = null
        rows.forEachIndexed { r, row ->
            val inset = w * KeyboardLayout.horizontalInsetRatio(r)
            val rowW = w - inset * 2
            val unit = rowW / row.sumOf { it.weight.toDouble() }.toFloat()
            var x = inset
            val top = barH + rowH * r
            for (key in row) {
                val kw = unit * key.weight
                rect.set(x + gap, top + gap, x + kw - gap, top + rowH - gap)
                val charAction = key.action as? KeyAction.Text
                val pressed = charAction?.c == pressedKeyChar
                if (!pressed) {
                    canvas.drawRoundRect(rect.left, rect.top + d * 0.7f, rect.right, rect.bottom + d * 0.7f, radius, radius, shadow)
                }
                fill.color = when {
                    pressed -> t.pressed
                    key.action == KeyAction.Enter -> t.accent
                    key.action is KeyAction.Text || key.action == KeyAction.Space -> t.key
                    else -> t.funcKey
                }
                canvas.drawRoundRect(rect, radius, radius, fill)
                if (pressed) pressedRect = RectF(rect)
                val label = labelOf(key.action, kana)
                text.color = if (key.action == KeyAction.Enter) t.accentText else t.text
                text.textSize = rowH * if (label.length > 1) 0.28f else 0.42f
                canvas.drawText(label, rect.centerX(), rect.centerY() - (text.ascent() + text.descent()) / 2, text)

                if (charAction != null) {
                    text.color = t.hint
                    text.textSize = rowH * 0.19f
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
        pressedRect?.let { k ->
            val bw = k.width() * 1.6f
            val bh = rowH * 1.25f
            rect.set(k.centerX() - bw / 2, k.top - bh - gap, k.centerX() + bw / 2, k.top - gap)
            fill.color = t.balloon
            canvas.drawRoundRect(rect, radius * 1.5f, radius * 1.5f, fill)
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
