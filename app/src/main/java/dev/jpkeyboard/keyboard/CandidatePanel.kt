package dev.jpkeyboard.keyboard

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import android.text.SpannableString
import android.text.style.ForegroundColorSpan
import android.text.style.RelativeSizeSpan
import android.util.TypedValue
import android.view.Gravity
import android.view.ViewGroup
import android.widget.ScrollView
import android.widget.TextView

/**
 * 変換一覧。候補バーの「▾」で開き、キーボードの場所に重ねて出す。
 * 候補を行に詰めて並べ、各行は横幅いっぱいに広げて細い線で区切る（よくある格子状の一覧）。
 * 最後に文字種（カタカナ・ひらがな・英数）の候補を、小さな添え書き付きで並べる。
 */
@SuppressLint("ViewConstructor")
class CandidatePanel(
    context: Context,
    private val onCandidate: (String) -> Unit,
) : ScrollView(context) {
    // 候補バーまわりの色（設定でキーボードと分けられる）
    private val theme = KeyboardTheme.current(context).bar

    /** 一覧に並べる1件。kind が null でなければ文字種の候補 */
    data class Item(val text: String, val kind: String? = null)

    private val d = resources.displayMetrics.density
    private val grid = GridFlow(context, theme.divider)

    init {
        background = theme.paper(context)
        addView(grid, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
    }

    /** 候補の文字の大きさの割合（候補バーと同じ設定） */
    var textScale: Float = CandidateBar.DEFAULT_TEXT_SCALE

    fun setItems(items: List<Item>) {
        grid.removeAllViews()
        val firstPlain = items.indexOfFirst { it.kind == null }
        val regularFont = KeyboardFonts.regular(context)
        val boldFont = if (firstPlain >= 0) KeyboardFonts.bold(context) else regularFont
        val sizeSp = 18f * textScale
        val padH = (16 * d).toInt()
        val minW = (64 * d).toInt()
        items.forEachIndexed { i, item ->
            grid.addView(TextView(context).apply {
                typeface = if (i == firstPlain) boldFont else regularFont
                text = item.kind?.let { kind ->
                    // 添え書き（「カタカナ」など）は小さく薄く
                    SpannableString("${item.text} $kind").apply {
                        val start = item.text.length
                        setSpan(RelativeSizeSpan(0.6f), start, length, 0)
                        setSpan(ForegroundColorSpan(theme.hint), start, length, 0)
                    }
                } ?: item.text
                setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp)
                setTextColor(theme.text)
                gravity = Gravity.CENTER
                maxLines = 1
                setPadding(padH, 0, padH, 0)
                minWidth = minW
                background = theme.ripple()
                setOnClickListener { onCandidate(item.text) }
            })
        }
        scrollTo(0, 0)
    }

    /**
     * 子を左から詰めて並べ、入らなくなったら次の行へ。各行の余りは子に均等に配って横幅いっぱいにする。
     * 行の下と子の間に細い線を引く。
     */
    private class GridFlow(context: Context, dividerColor: Int) : ViewGroup(context) {
        private val rowHeight = (52 * resources.displayMetrics.density).toInt()
        private val line = Paint().apply {
            color = dividerColor
            strokeWidth = resources.displayMetrics.density.coerceAtLeast(1f)
        }
        /** 各行に入る子の範囲 [start, end) */
        private val rows = ArrayList<IntRange>()

        init {
            setWillNotDraw(false)
        }

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val width = MeasureSpec.getSize(widthMeasureSpec)
            val unspecified = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
            val exactH = MeasureSpec.makeMeasureSpec(rowHeight, MeasureSpec.EXACTLY)
            rows.clear()
            var start = 0
            var used = 0
            for (i in 0 until childCount) {
                val c = getChildAt(i)
                c.measure(unspecified, exactH)
                val w = c.measuredWidth.coerceAtMost(width)
                if (i > start && used + w > width) {
                    rows += start until i
                    start = i
                    used = 0
                }
                used += w
            }
            if (start < childCount) rows += start until childCount

            // 行の余りを均等に配り、行を横幅いっぱいにする
            for (row in rows) {
                val natural = row.sumOf { getChildAt(it).measuredWidth.coerceAtMost(width) }
                val extra = (width - natural).coerceAtLeast(0) / row.count()
                for (i in row) {
                    val c = getChildAt(i)
                    val w = c.measuredWidth.coerceAtMost(width) + extra
                    c.measure(MeasureSpec.makeMeasureSpec(w, MeasureSpec.EXACTLY), exactH)
                }
            }
            setMeasuredDimension(width, rows.size * rowHeight)
        }

        override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
            rows.forEachIndexed { ri, row ->
                var x = 0
                val y = ri * rowHeight
                for (i in row) {
                    val c = getChildAt(i)
                    // 最後の子は端数ぶんも埋める
                    val right = if (i == row.last) r - l else x + c.measuredWidth
                    c.layout(x, y, right, y + rowHeight)
                    x = right
                }
            }
        }

        override fun dispatchDraw(canvas: Canvas) {
            super.dispatchDraw(canvas)
            val w = width.toFloat()
            rows.forEachIndexed { ri, row ->
                val bottom = (ri + 1) * rowHeight.toFloat()
                canvas.drawLine(0f, bottom, w, bottom, line)
                for (i in row) {
                    if (i == row.last) continue
                    val x = getChildAt(i).right.toFloat()
                    val inset = rowHeight * 0.22f
                    canvas.drawLine(x, bottom - rowHeight + inset, x, bottom - inset, line)
                }
            }
        }
    }
}
