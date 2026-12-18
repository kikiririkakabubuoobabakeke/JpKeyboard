package dev.jpkeyboard.keyboard

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.os.IBinder
import android.view.Gravity
import android.view.View
import android.widget.PopupWindow

/**
 * 押しているキーの上に浮き出る吹き出し。真ん中に入る文字、上下左右にフリックで入る記号を出し、
 * フリック中は選んでいる方向を強調して、真ん中をその記号に変える。
 *
 * キーボードの上端より上（候補バーやアプリの画面）にもはみ出せるよう、PopupWindow で出す。
 * 打鍵ごとの WMS ウィンドウ生成・破棄 IPC を避けるため、一度表示した PopupWindow は
 * [hide] では [View.INVISIBLE] にして保持し、ウィンドウ終了（[detach]）時のみ dismiss する。
 */
@SuppressLint("ViewConstructor")
internal class KeyPreview(private val anchor: View) {

    private val content = BalloonView(anchor.context).apply {
        visibility = View.INVISIBLE
    }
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
    private var shownWindowToken: IBinder? = null
    private var lastX = Int.MIN_VALUE
    private var lastY = Int.MIN_VALUE
    private var lastW = -1
    private var lastH = -1

    init {
        anchor.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) = Unit
            override fun onViewDetachedFromWindow(v: View) {
                detach()
            }
        })
    }

    /** keyRect はキーボードのビュー内の座標 */
    fun show(keyRect: RectF, rowHeight: Int, main: String, flicks: Map<FlickDirection, String>, selected: FlickDirection?) {
        val token = anchor.windowToken ?: return
        if (!anchor.isAttachedToWindow) return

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

        // アンカーのウィンドウトークンが変わった場合のみ破棄して出し直す
        if (popup.isShowing && shownWindowToken !== token) {
            popup.dismiss()
            shownWindowToken = null
        }

        if (content.visibility != View.VISIBLE) content.visibility = View.VISIBLE

        if (popup.isShowing) {
            if (x != lastX || y != lastY || w != lastW || h != lastH) {
                popup.update(x, y, w, h)
                lastX = x
                lastY = y
                lastW = w
                lastH = h
            }
        } else {
            popup.width = w
            popup.height = h
            popup.showAtLocation(anchor, Gravity.NO_GRAVITY, x, y)
            shownWindowToken = token
            lastX = x
            lastY = y
            lastW = w
            lastH = h
        }
    }

    /** 吹き出しを隠す。PopupWindow 自体は閉じず不可視にして再利用する */
    fun hide() {
        if (content.visibility != View.INVISIBLE) {
            content.visibility = View.INVISIBLE
        }
    }

    /** ビューがウィンドウから切り離されるときに PopupWindow を完全に閉じる */
    fun detach() {
        content.visibility = View.INVISIBLE
        if (popup.isShowing) popup.dismiss()
        shownWindowToken = null
        lastX = Int.MIN_VALUE
        lastY = Int.MIN_VALUE
        lastW = -1
        lastH = -1
    }

    private class BalloonView(context: Context) : View(context) {
        private val theme = KeyboardTheme.current(context)
        private var main = ""
        private val flickSlots = arrayOfNulls<String>(FlickDirection.entries.size)
        private var hasFlicks = false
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
            var any = false
            for (dir in FlickDirection.entries) {
                val sym = flicks[dir]
                flickSlots[dir.ordinal] = sym
                if (sym != null) any = true
            }
            this.hasFlicks = any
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
                val sx = posX(dir, w)
                val sy = posY(dir, h)
                val r = rowHeight * 0.32f
                canvas.drawRect(sx - r, sy - r, sx + r, sy + r, selectedBg)
            }

            text.textSize = rowHeight * if (!hasFlicks) 0.7f else 0.6f
            drawCentered(canvas, main, cx, cy, text)

            if (hasFlicks) {
                val subSize = rowHeight * 0.36f
                val oldTextSize = text.textSize
                text.textSize = subSize
                sub.textSize = subSize
                for (dir in FlickDirection.entries) {
                    val s = flickSlots[dir.ordinal] ?: continue
                    val sx = posX(dir, w)
                    val sy = posY(dir, h)
                    drawCentered(canvas, s, sx, sy, if (dir == selected) text else sub)
                }
                text.textSize = oldTextSize
            }
        }

        private fun posX(dir: FlickDirection, w: Float): Float = when (dir) {
            FlickDirection.UP, FlickDirection.DOWN -> w * 0.5f
            FlickDirection.LEFT -> w * 0.18f
            FlickDirection.RIGHT -> w * 0.82f
        }

        private fun posY(dir: FlickDirection, h: Float): Float = when (dir) {
            FlickDirection.UP -> h * 0.17f
            FlickDirection.DOWN -> h * 0.83f
            FlickDirection.LEFT, FlickDirection.RIGHT -> h * 0.5f
        }

        /** 文字の実際の形の中心を (x, y) に合わせて描く（「、」などが片寄らないように） */
        private fun drawCentered(canvas: Canvas, s: String, x: Float, y: Float, p: Paint) {
            p.getTextBounds(s, 0, s.length, bounds)
            canvas.drawText(s, x - bounds.exactCenterX() + p.measureText(s) / 2, y - bounds.exactCenterY(), p)
        }
    }
}
