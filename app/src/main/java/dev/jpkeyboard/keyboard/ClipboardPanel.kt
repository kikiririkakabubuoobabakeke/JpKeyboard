package dev.jpkeyboard.keyboard

import android.annotation.SuppressLint
import android.content.Context
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView

/**
 * クリップボードの履歴。ツールバーの「クリップボードの履歴」で開き、キーボードの場所に重ねて出す。
 * 上に見出し、真ん中にこれまでコピーしたもの（新しい順）、下に「あいう」（キーボードに戻る）と削除。
 * 押すとその文字を打ち込み、長押しで履歴から消す。
 */
@SuppressLint("ViewConstructor")
class ClipboardPanel(
    context: Context,
    private val onPick: (String) -> Unit,
    private val onRemove: (String) -> Unit,
    private val onBackspace: () -> Unit,
    private val onClose: () -> Unit,
    /** 履歴（新しい順） */
    private val history: () -> List<String>,
) : LinearLayout(context) {
    private val theme = KeyboardTheme.current(context)
    private val d = resources.displayMetrics.density
    private val adapter = Adapter()
    private val list = RecyclerView(context).apply {
        layoutManager = LinearLayoutManager(context)
        adapter = this@ClipboardPanel.adapter
    }
    private val empty = TextView(context).apply {
        typeface = KeyboardFonts.regular(context)
        text = "まだ履歴はありません。コピーしたものがここに残ります"
        setTextColor(theme.hint)
        gravity = Gravity.CENTER
        val p = (24 * d).toInt()
        setPadding(p, 0, p, 0)
        visibility = View.GONE
    }

    /** 下の段（キーボードのいちばん下の段に合わせる。開くときに [KeyboardPanels.BottomBar.match]） */
    val bottomBar = KeyboardPanels.BottomBar(context, theme, { onClose() }, { onBackspace() })

    init {
        orientation = VERTICAL
        background = theme.paper(context)
        addView(TextView(context).apply {
            typeface = KeyboardFonts.regular(context)
            text = "クリップボードの履歴"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTextColor(theme.hint)
            gravity = Gravity.CENTER_VERTICAL
            setPadding((16 * d).toInt(), 0, (16 * d).toInt(), 0)
        }, LayoutParams(LayoutParams.MATCH_PARENT, (36 * d).toInt()))
        addView(divider(), LayoutParams(LayoutParams.MATCH_PARENT, line()))
        val body = FrameLayout(context).apply {
            addView(list, FrameLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
            addView(empty, FrameLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        }
        addView(body, LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f))
        addView(bottomBar, LayoutParams(LayoutParams.MATCH_PARENT, (44 * d).toInt()))
    }

    /** 開くたびに呼ぶ。いまの履歴を読み直す */
    @SuppressLint("NotifyDataSetChanged")
    fun open() {
        adapter.items = history()
        adapter.notifyDataSetChanged()
        list.scrollToPosition(0)
        empty.visibility = if (adapter.items.isEmpty()) View.VISIBLE else View.GONE
    }

    private fun line() = theme.lineWidth(context).toInt().coerceAtLeast(1)

    private fun divider() = View(context).apply { setBackgroundColor(theme.divider) }

    private inner class Adapter : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
        var items: List<String> = emptyList()

        override fun getItemCount() = items.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            val text = TextView(parent.context).apply {
                typeface = KeyboardFonts.regular(context)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                setTextColor(theme.text)
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
                gravity = Gravity.CENTER_VERTICAL
                val h = (16 * d).toInt()
                val v = (12 * d).toInt()
                setPadding(h, v, h, v)
            }
            // 行と行の境目は細い線（左右は少し空ける）
            val row = LinearLayout(parent.context).apply {
                orientation = VERTICAL
                background = theme.ripple()
                addView(text, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
                addView(divider(), LayoutParams(LayoutParams.MATCH_PARENT, line()).apply {
                    marginStart = (16 * d).toInt()
                    marginEnd = (16 * d).toInt()
                })
                layoutParams = RecyclerView.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)
            }
            return object : RecyclerView.ViewHolder(row) {}
        }

        @SuppressLint("NotifyDataSetChanged")
        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            val s = items[position]
            val row = holder.itemView as LinearLayout
            // 改行は見た目だけ空白にして、1〜2行に収める（打ち込むのは元の文字）
            (row.getChildAt(0) as TextView).text = s.replace('\n', ' ')
            row.setOnClickListener { onPick(s) }
            row.setOnLongClickListener {
                onRemove(s)
                Toast.makeText(context, "履歴から消しました", Toast.LENGTH_SHORT).show()
                open()
                true
            }
        }
    }
}
