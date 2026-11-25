package dev.jpkeyboard.keyboard

import android.annotation.SuppressLint
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.RippleDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import dev.jpkeyboard.R

/** キーボードの場所に重ねて出す一覧（絵文字・記号、クリップボードの履歴）で共通の部品 */
object KeyboardPanels {

    /**
     * 下の段。キーボードのいちばん下の段と同じ位置・大きさにする：上に端から端までの線、
     * 左の「あいう」（英字から開いたなら「ABC」）は「あ→A」のキー、右の削除は改行キーと同じ幅・高さ・文字の大きさ。
     * 機能キーの色で平らに塗り、間の空きとの境目は上下を少し短くした縦の線（枠で囲まない）
     */
    @SuppressLint("ViewConstructor")
    class BottomBar(context: Context, private val theme: KeyboardTheme, onClose: () -> Unit, onBackspace: () -> Unit) :
        LinearLayout(context) {
        private val d = resources.displayMetrics.density
        private val line = theme.lineWidth(context).toInt().coerceAtLeast(1)
        private val label = TextView(context).apply {
            typeface = KeyboardFonts.regular(context)
            text = "あいう"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            setTextColor(theme.text)
            gravity = Gravity.CENTER
            maxLines = 1
            includeFontPadding = false
            background = funcKeyBackground(theme)
            contentDescription = "キーボードに戻る"
            setOnClickListener { onClose() }
        }
        private val delete = ImageView(context).apply {
            setImageResource(R.drawable.ic_backspace)
            imageTintList = ColorStateList.valueOf(theme.text)
            contentDescription = "削除"
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            background = funcKeyBackground(theme)
            setOnClickListener { onBackspace() }
        }
        private val row = LinearLayout(context).apply { orientation = HORIZONTAL }

        init {
            orientation = VERTICAL
            addView(View(context).apply { setBackgroundColor(theme.divider) }, LayoutParams(LayoutParams.MATCH_PARENT, line))
            val bottom = KeyboardLayout.rows.last()
            val left = bottom.first().weight
            val right = bottom.last().weight
            val middle = bottom.sumOf { it.weight.toDouble() }.toFloat() - left - right
            row.addView(label, LayoutParams(0, LayoutParams.MATCH_PARENT, left))
            row.addView(verticalLine(context, theme), LayoutParams(line, LayoutParams.MATCH_PARENT))
            row.addView(View(context), LayoutParams(0, LayoutParams.MATCH_PARENT, middle))
            row.addView(verticalLine(context, theme), LayoutParams(line, LayoutParams.MATCH_PARENT))
            row.addView(delete, LayoutParams(0, LayoutParams.MATCH_PARENT, right))
            addView(row, LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f))
        }

        /**
         * キーボードに合わせる。rowHeightPx・textScale はキーボードの段の高さと文字の倍率、keyWidthPx は「あ→A」のキーの幅。
         * 文字はキーボードの機能キーと同じ大きさ（段の高さ×倍率×0.34。幅に収まらなければ縮める）、削除の絵は改行の絵と同じ大きさ
         */
        fun match(english: Boolean, rowHeightPx: Int, textScale: Float, keyWidthPx: Float) {
            label.text = if (english) "ABC" else "あいう"
            label.contentDescription = if (english) "キーボードに戻る（ABC）" else "キーボードに戻る"
            var size = rowHeightPx * textScale * 0.34f
            val paint = Paint().apply { typeface = label.typeface; textSize = size }
            val maxW = keyWidthPx - 2.5f * d * 2 - 6 * d
            val w = paint.measureText(label.text.toString())
            if (w > maxW && w > 0) size *= maxW / w
            label.setTextSize(TypedValue.COMPLEX_UNIT_PX, size)
            val icon = (rowHeightPx * textScale * 0.42f).toInt()
            val pad = ((rowHeightPx - icon) / 2).coerceAtLeast(0)
            delete.setPadding(0, pad, 0, pad)
            val lp = layoutParams
            if (lp != null && lp.height != rowHeightPx + line) {
                lp.height = rowHeightPx + line
                layoutParams = lp
            }
        }
    }

    /** キーボードの機能キーと同じ、平らな塗り（押すと波紋） */
    private fun funcKeyBackground(theme: KeyboardTheme) =
        RippleDrawable(ColorStateList.valueOf(theme.pressed), ColorDrawable(theme.funcKey), null)

    /** キーの境目と同じ、上下を 2 割ずつ短くした縦の線 */
    private fun verticalLine(context: Context, theme: KeyboardTheme) = object : View(context) {
        private val paint = Paint().apply { color = theme.divider }

        override fun onDraw(canvas: Canvas) {
            val inset = height * 0.2f
            canvas.drawRect(0f, inset, width.toFloat(), height - inset, paint)
        }
    }
}
