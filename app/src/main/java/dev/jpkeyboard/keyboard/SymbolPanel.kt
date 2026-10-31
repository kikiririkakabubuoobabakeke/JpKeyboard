package dev.jpkeyboard.keyboard

import android.annotation.SuppressLint
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Typeface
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
 * 上にタブ（最近・顔・絵…）、真ん中に一覧、下に「あいう」（キーボードに戻る）と削除。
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

    private val d = resources.displayMetrics.density
    private val textColor = context.getColor(R.color.key_text)
    private val hintColor = context.getColor(R.color.key_hint)

    private val tabs = LinearLayout(context).apply { orientation = HORIZONTAL }
    private val tabScroll = HorizontalScrollView(context).apply {
        isHorizontalScrollBarEnabled = false
        addView(tabs)
    }
    private val adapter = Adapter()
    private val grid = RecyclerView(context).apply {
        layoutManager = GridLayoutManager(context, 8)
        adapter = this@SymbolPanel.adapter
        setHasFixedSize(true)
    }
    private val empty = TextView(context).apply {
        text = "まだ使った文字はありません"
        setTextColor(hintColor)
        gravity = Gravity.CENTER
        visibility = View.GONE
    }

    private var categories: List<SymbolCatalog.Category> = emptyList()

    init {
        orientation = VERTICAL
        setBackgroundColor(context.getColor(R.color.keyboard_bg))
        addView(tabScroll, LayoutParams(LayoutParams.MATCH_PARENT, (40 * d).toInt()))
        val body = FrameLayout(context).apply {
            addView(grid, FrameLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
            addView(empty, FrameLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        }
        addView(body, LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f))
        addView(bottomBar(), LayoutParams(LayoutParams.MATCH_PARENT, (44 * d).toInt()))
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        // 1マスが 44dp 前後になるように列数を決める
        (grid.layoutManager as GridLayoutManager).spanCount = (w / (44 * d)).toInt().coerceAtLeast(6)
    }

    /** 開くたびに呼ぶ。最近使った文字があればそのタブから、なければ「顔」から出す */
    fun open() {
        if (categories.isEmpty()) {
            categories = SymbolCatalog.categories()
            buildTabs()
        }
        select(if (recent().isNotEmpty()) 0 else 1)
    }

    private fun buildTabs() {
        tabs.removeAllViews()
        val labels = listOf("最近") + categories.map { it.label }
        labels.forEachIndexed { i, label ->
            tabs.addView(TextView(context).apply {
                text = label
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                gravity = Gravity.CENTER
                val p = (12 * d).toInt()
                setPadding(p, 0, p, 0)
                background = context.getDrawable(R.drawable.candidate_ripple)
                setOnClickListener { select(i) }
            }, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.MATCH_PARENT))
        }
    }

    @SuppressLint("NotifyDataSetChanged")
    private fun select(index: Int) {
        for (i in 0 until tabs.childCount) {
            (tabs.getChildAt(i) as TextView).apply {
                setTextColor(if (i == index) textColor else hintColor)
                typeface = if (i == index) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
            }
        }
        val items = if (index == 0) recent() else categories[index - 1].items
        adapter.items = items
        adapter.notifyDataSetChanged()
        grid.scrollToPosition(0)
        empty.visibility = if (items.isEmpty()) View.VISIBLE else View.GONE
    }

    private fun bottomBar() = LinearLayout(context).apply {
        orientation = HORIZONTAL
        addView(TextView(context).apply {
            text = "あいう"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            setTextColor(textColor)
            gravity = Gravity.CENTER
            background = context.getDrawable(R.drawable.charform_bg)
            setOnClickListener { onClose() }
        }, LayoutParams(0, LayoutParams.MATCH_PARENT, 1f))
        addView(View(context), LayoutParams(0, LayoutParams.MATCH_PARENT, 2f))
        addView(ImageView(context).apply {
            setImageResource(R.drawable.ic_backspace)
            imageTintList = ColorStateList.valueOf(textColor)
            contentDescription = "削除"
            scaleType = ImageView.ScaleType.CENTER
            background = context.getDrawable(R.drawable.charform_bg)
            setOnClickListener { onBackspace() }
        }, LayoutParams(0, LayoutParams.MATCH_PARENT, 1f))
    }

    private inner class Adapter : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
        var items: List<String> = emptyList()

        override fun getItemCount() = items.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            val v = TextView(parent.context).apply {
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 24f)
                setTextColor(textColor)
                gravity = Gravity.CENTER
                background = context.getDrawable(R.drawable.candidate_ripple)
                layoutParams = RecyclerView.LayoutParams(LayoutParams.MATCH_PARENT, (48 * d).toInt())
            }
            return object : RecyclerView.ViewHolder(v) {}
        }

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            val s = items[position]
            (holder.itemView as TextView).apply {
                text = s
                setOnClickListener { onSymbol(s) }
            }
        }
    }
}
