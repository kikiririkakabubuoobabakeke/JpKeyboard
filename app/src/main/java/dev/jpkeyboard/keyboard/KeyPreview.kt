package dev.jpkeyboard.keyboard

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.view.Gravity
import android.view.View
import android.widget.PopupWindow

/**
 * 押しているキーの上に浮き出る吹き出し。真ん中に入る文字、上下左右にフリックで入る記号を出し、
 * フリック中は選んでいる方向を強調して、真ん中をその記号に変える。
 *
 * キーボードの上端より上（候補バーやアプリの画面）にもはみ出せるよう、PopupWindow で出す。
 */
@SuppressLint("ViewConstructor")
internal class KeyPreview(private val anchor: View) {

    private val content = BalloonView(anchor.context)
    private val popup = PopupWindow(content).apply {
        isTouchable = false
        isFocusable = false
        isClippingEnabled = false
        setBackgroundDrawable(null)
        // 影は付けず、細い線の枠だけで浮かせる
        elevation = 0f
        animationStyle = 0
    }
    private val loc = IntArray(2)

    /** keyRect はキーボードのビュー内の座標 */
    fun show(keyRect: RectF, rowHeight: Int, main: String, flicks: Map<FlickDirection, String>, selected: FlickDirection?) {
        val d = anchor.resources.displayMetrics.density
        // 横（左右）に記号があるときだけ幅を、縦（上下）に記号があるときだけ高さを広げる
        val side = FlickDirection.LEFT in flicks || FlickDirection.RIGHT in flicks
        val vertical = FlickDirection.UP in flicks || FlickDirection.DOWN in flicks
        val w = if (side) maxOf(keyRect.width() * 1.8f, 72 * d).toInt()
        else maxOf(keyRect.width() * 1.1f, 44 * d).toInt()
        val h = (rowHeight * if (vertical) 2.1f else 1.5f).toInt()
        content.set(main, flicks, selected, rowHeight)

        anchor.getLocationInWindow(loc)
        val x = (loc[0] + keyRect.centerX() - w / 2f).toInt()
        // 吹き出しの下端がキーの上側 1/4 あたりに重なる位置に出す
        val y = (loc[1] + keyRect.top + keyRect.height() * 0.25f - h).toInt()
        if (popup.isShowing) {
            popup.update(x, y, w, h)
        } else {
            popup.width = w
            popup.height = h
            popup.showAtLocation(anchor, Gravity.NO_GRAVITY, x, y)
        }
    }

    fun hide() {
        if (popup.isShowing) popup.dismiss()
    }

    private class BalloonView(context: Context) : View(context) {
        private val theme = KeyboardTheme.current(context)
        private var main = ""
        private var flicks: Map<FlickDirection, String> = emptyMap()
        private var selected: FlickDirection? = null
        private var rowHeight = 0

        private val bg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = theme.balloon }
        private val selectedBg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = theme.balloonSelected }
        private val frame = Paint().apply {
            style = Paint.Style.STROKE
            color = theme.strongLine
            strokeWidth = theme.lineWidth(context)
        }
        private val paper = Paper.Layer(context, theme.balloon)
        private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = KeyboardFonts.regular(context)
            color = theme.text
            textAlign = Paint.Align.CENTER
        }
        private val sub = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = KeyboardFonts.regular(context)
            color = theme.hint
            textAlign = Paint.Align.CENTER
        }
        private val bounds = Rect()
        private val rect = RectF()

        fun set(main: String, flicks: Map<FlickDirection, String>, selected: FlickDirection?, rowHeight: Int) {
            this.main = main
            this.flicks = flicks
            this.selected = selected
            this.rowHeight = rowHeight
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            val w = width.toFloat()
            val h = height.toFloat()
            rect.set(0f, 0f, w, h)
            canvas.drawRect(rect, bg)
            paper.draw(canvas, 0f, 0f, w, h)
            val half = frame.strokeWidth / 2
            canvas.drawRect(half, half, w - half, h - half, frame)

            val cx = w / 2
            val cy = h / 2
            // 選んでいる方向は、その記号のまわりを塗る
            selected?.let { dir ->
                val (sx, sy) = position(dir, w, h)
                val r = rowHeight * 0.32f
                canvas.drawRect(sx - r, sy - r, sx + r, sy + r, selectedBg)
            }

            text.textSize = rowHeight * if (flicks.isEmpty()) 0.7f else 0.6f
            drawCentered(canvas, main, cx, cy, text)

            sub.textSize = rowHeight * 0.32f
            for ((dir, s) in flicks) {
                val (sx, sy) = position(dir, w, h)
                val p = if (dir == selected) text else sub
                val old = p.textSize
                p.textSize = rowHeight * 0.36f
                drawCentered(canvas, s, sx, sy, p)
                p.textSize = old
            }
        }

        private fun position(dir: FlickDirection, w: Float, h: Float): Pair<Float, Float> {
            val mx = w * 0.18f
            val my = h * 0.17f
            return when (dir) {
                FlickDirection.UP -> w / 2 to my
                FlickDirection.DOWN -> w / 2 to h - my
                FlickDirection.LEFT -> mx to h / 2
                FlickDirection.RIGHT -> w - mx to h / 2
            }
        }

        /** 文字の実際の形の中心を (x, y) に合わせて描く（「、」などが片寄らないように） */
        private fun drawCentered(canvas: Canvas, s: String, x: Float, y: Float, p: Paint) {
            p.getTextBounds(s, 0, s.length, bounds)
            canvas.drawText(s, x - bounds.exactCenterX() + p.measureText(s) / 2, y - bounds.exactCenterY(), p)
        }
    }
}
