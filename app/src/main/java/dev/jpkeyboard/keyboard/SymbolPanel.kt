package dev.jpkeyboard.keyboard

import android.annotation.SuppressLint
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import android.icu.text.BreakIterator
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.RippleDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import dev.jpkeyboard.R

/**
 * 絵文字・記号の一覧。ツールバーの「絵文字・記号」で開き、キーボードの場所に重ねて出す。
 * 上にタブ（最近・顔・顔文字・絵…）、真ん中に一覧、下に「あいう」（キーボードに戻る）と削除。
 */
@SuppressLint("ViewConstructor")
class SymbolPanel(
    context: Context,
    private val onSymbol: (String) -> Unit,
    private val onBackspace: () -> Unit,
    private val onClose: () -> Unit,
    /** 最近使った文字（新しい順） */
    private val recent: () -> List<String>,
) : LinearLayout(context) {
    private val theme = KeyboardTheme.current(context)

    private val d = resources.displayMetrics.density
    private val textColor = theme.text
    private val hintColor = theme.hint

    private val tabs = LinearLayout(context).apply { orientation = HORIZONTAL }
    private val tabScroll = HorizontalScrollView(context).apply {
        isHorizontalScrollBarEnabled = false
        addView(tabs)
    }
    private val adapter = Adapter()
    private val gridLayout = GridLayoutManager(context, 8).apply {
        // 顔文字など横に長いものは、入る分だけマスを使う
        spanSizeLookup = object : GridLayoutManager.SpanSizeLookup() {
            override fun getSpanSize(position: Int): Int = adapter.spanOf(position, spanCount)
        }
    }
    private val grid = RecyclerView(context).apply {
        layoutManager = gridLayout
        adapter = this@SymbolPanel.adapter
        setHasFixedSize(true)
    }
    private val empty = TextView(context).apply {
        typeface = KeyboardFonts.regular(context)
        text = "まだ使った文字はありません"
        setTextColor(hintColor)
        gravity = Gravity.CENTER
        visibility = View.GONE
    }

    private var categories: List<SymbolCatalog.Category> = emptyList()

    /** 1マスの幅（px） */
    private var cellWidth = 44 * d

    /** 下の段（キーボードのいちばん下の段に合わせる。開くときに [KeyboardPanels.BottomBar.match]） */
    val bottomBar = KeyboardPanels.BottomBar(context, theme, { onClose() }, { onBackspace() })

    init {
        orientation = VERTICAL
        background = theme.paper(context)
        addView(tabScroll, LayoutParams(LayoutParams.MATCH_PARENT, (40 * d).toInt()))
        // 分類のタブと一覧の境目は線で示す
        addView(View(context).apply { setBackgroundColor(theme.divider) },
            LayoutParams(LayoutParams.MATCH_PARENT, theme.lineWidth(context).toInt().coerceAtLeast(1)))
        val body = FrameLayout(context).apply {
            addView(grid, FrameLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
            addView(empty, FrameLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        }
        addView(body, LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f))
        addView(bottomBar, LayoutParams(LayoutParams.MATCH_PARENT, (44 * d).toInt()))
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        // 1マスが 44dp 前後になるように列数を決める
        gridLayout.spanCount = (w / (44 * d)).toInt().coerceAtLeast(6)
        cellWidth = w.toFloat() / gridLayout.spanCount
    }

    /** 開くたびに呼ぶ。最近使った文字があればそのタブから、なければ「顔」から出す */
    fun open() {
        if (categories.isEmpty()) {
            categories = SymbolCatalog.categories(context)
            buildTabs()
        }
        select(if (recent().isNotEmpty()) 0 else 1)
    }

    private fun buildTabs() {
        tabs.removeAllViews()
        val labels = listOf("最近") + categories.map { it.label }
        labels.forEachIndexed { i, label ->
            tabs.addView(TextView(context).apply {
                typeface = KeyboardFonts.regular(context)
                text = label
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                gravity = Gravity.CENTER
                val p = (12 * d).toInt()
                setPadding(p, 0, p, 0)
                background = theme.ripple()
                setOnClickListener { select(i) }
            }, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.MATCH_PARENT))
        }
    }

    @SuppressLint("NotifyDataSetChanged")
    private fun select(index: Int) {
        for (i in 0 until tabs.childCount) {
            (tabs.getChildAt(i) as TextView).apply {
                setTextColor(if (i == index) textColor else hintColor)
                typeface = if (i == index) KeyboardFonts.bold(context) else KeyboardFonts.regular(context)
            }
        }
        val items = if (index == 0) recent() else categories[index - 1].items
        adapter.items = items
        gridLayout.spanSizeLookup.invalidateSpanIndexCache()
        adapter.notifyDataSetChanged()
        grid.scrollToPosition(0)
        empty.visibility = if (items.isEmpty()) View.VISIBLE else View.GONE
    }

    /** 1字（絵文字なども1字と数える）だけか。顔文字などは小さめの字で、横に長ければ何マスも使う */
    private fun single(s: String): Boolean {
        val it = BreakIterator.getCharacterInstance()
        it.setText(s)
        it.first()
        return it.next() == s.length || s.length <= 1
    }

    private inner class Adapter : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
        var items: List<String> = emptyList()
        private val measure = Paint().apply { typeface = KeyboardFonts.regular(context); textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, LONG_SP, resources.displayMetrics) }

        fun spanOf(position: Int, spanCount: Int): Int {
            val s = items.getOrNull(position) ?: return 1
            if (single(s)) return 1
            val need = measure.measureText(s) + 16 * d
            return kotlin.math.ceil(need / cellWidth).toInt().coerceIn(1, spanCount)
        }

        override fun getItemCount() = items.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            val v = TextView(parent.context).apply {
                typeface = KeyboardFonts.regular(parent.context)
                setTextColor(textColor)
                gravity = Gravity.CENTER
                maxLines = 1
                background = theme.ripple()
                layoutParams = RecyclerView.LayoutParams(LayoutParams.MATCH_PARENT, (48 * d).toInt())
            }
            return object : RecyclerView.ViewHolder(v) {}
        }

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            val s = items[position]
            (holder.itemView as TextView).apply {
                text = s
                setTextSize(TypedValue.COMPLEX_UNIT_SP, if (single(s)) 24f else LONG_SP)
                setOnClickListener { onSymbol(s) }
            }
        }
    }

    private companion object {
        /** 顔文字など、2字以上のものの字の大きさ（sp） */
        const val LONG_SP = 16f
    }
}
