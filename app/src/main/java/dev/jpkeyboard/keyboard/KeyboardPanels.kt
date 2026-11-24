package dev.jpkeyboard.keyboard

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
internal object KeyboardPanels {

    /**
     * 下の段。キーボードのいちばん下の段と同じ見た目にする：上に端から端までの線、機能キーの色で平らに塗ったボタン、
     * ボタンと間の境目には上下を少し短くした縦の線（枠で囲まない）。左は「あいう」（キーボードに戻る）、右は削除
     */
    fun bottomBar(context: Context, theme: KeyboardTheme, onClose: () -> Unit, onBackspace: () -> Unit): View =
        LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            val line = theme.lineWidth(context).toInt().coerceAtLeast(1)
            addView(View(context).apply { setBackgroundColor(theme.divider) }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, line))
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                addView(TextView(context).apply {
                    typeface = KeyboardFonts.regular(context)
                    text = "あいう"
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
                    setTextColor(theme.text)
                    gravity = Gravity.CENTER
                    background = funcKeyBackground(theme)
                    contentDescription = "キーボードに戻る"
                    setOnClickListener { onClose() }
                }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1.5f))
                addView(verticalLine(context, theme), LinearLayout.LayoutParams(line, LinearLayout.LayoutParams.MATCH_PARENT))
                addView(View(context), LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 7f))
                addView(verticalLine(context, theme), LinearLayout.LayoutParams(line, LinearLayout.LayoutParams.MATCH_PARENT))
                addView(ImageView(context).apply {
                    setImageResource(R.drawable.ic_backspace)
                    imageTintList = ColorStateList.valueOf(theme.text)
                    contentDescription = "削除"
                    scaleType = ImageView.ScaleType.CENTER
                    background = funcKeyBackground(theme)
                    setOnClickListener { onBackspace() }
                }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1.5f))
            }
            addView(row, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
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
