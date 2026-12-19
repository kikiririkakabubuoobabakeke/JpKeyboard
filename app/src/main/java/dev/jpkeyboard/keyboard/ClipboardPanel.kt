package dev.jpkeyboard.keyboard

import android.annotation.SuppressLint
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView

/**
 * クリップボード。ツールバーの「クリップボード」で開き、キーボードの場所に重ねて出す。
 * 上に見出しとゴミ箱、真ん中にこれまでコピーしたもの（新しい順）、下に「あいう」（キーボードに戻る）と削除。
 * 押すとその文字を打ち込み、長押しで確かめてから消す。ゴミ箱を押すと選ぶ状態になり、選んだものをまとめて消せる。
 */
@SuppressLint("ViewConstructor")
class ClipboardPanel(
    context: Context,
    private val onPick: (String) -> Unit,
    /** 消す（確かめたあとに呼ぶ） */
    private val onRemove: (List<String>) -> Unit,
    /** 「消す・キャンセル」の確認を出し、消すなら ok を呼ぶ */
    private val confirm: (title: String, ok: () -> Unit) -> Unit,
    private val onBackspace: () -> Unit,
    private val onClose: () -> Unit,
    /** 履歴（新しい順） */
    private val history: () -> List<String>,
) : LinearLayout(context) {
    private val theme = KeyboardTheme.current(context)
    private val d = resources.displayMetrics.density
    private val selectedBgColor = KeyboardTheme.mix(theme.background, theme.text, 0.10f)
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

    /** 選んで消している途中か。選んだものの集合 */
    private var selecting = false
    private val selected = LinkedHashSet<String>()

    private val title = TextView(context).apply {
        typeface = KeyboardFonts.regular(context)
        text = TITLE
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
        setTextColor(theme.hint)
        gravity = Gravity.CENTER_VERTICAL
        setPadding((16 * d).toInt(), 0, (16 * d).toInt(), 0)
    }

    /** ゴミ箱：選ぶ状態にする */
    private val trash = ImageView(context).apply {
        setImageResource(dev.jpkeyboard.R.drawable.ic_delete)
        imageTintList = ColorStateList.valueOf(theme.text)
        contentDescription = "まとめて削除"
        // 見出しの字（13sp）と同じくらいの大きさにする
        scaleType = ImageView.ScaleType.FIT_CENTER
        val p = (9 * d).toInt()
        setPadding(p, p, p, p)
        background = theme.ripple()
        setOnClickListener { setSelecting(true) }
    }

    private fun textButton(label: String, onClick: () -> Unit) = TextView(context).apply {
        typeface = KeyboardFonts.regular(context)
        text = label
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
        setTextColor(theme.text)
        gravity = Gravity.CENTER
        val p = (14 * d).toInt()
        setPadding(p, 0, p, 0)
        background = theme.ripple()
        setOnClickListener { onClick() }
    }

    private val cancelButton = textButton("キャンセル") { setSelecting(false) }
    private val deleteButton = textButton("削除") { deleteSelected() }

    /** 下の段（キーボードのいちばん下の段に合わせる。開くときに [KeyboardPanels.BottomBar.match]） */
    val bottomBar = KeyboardPanels.BottomBar(context, theme, { onClose() }, { onBackspace() })

    init {
        orientation = VERTICAL
        background = theme.paper(context)
        val header = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(title, LayoutParams(0, LayoutParams.MATCH_PARENT, 1f))
            addView(cancelButton, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.MATCH_PARENT))
            addView(deleteButton, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.MATCH_PARENT))
            addView(trash, LayoutParams((36 * d).toInt(), LayoutParams.MATCH_PARENT).apply { marginEnd = (8 * d).toInt() })
        }
        addView(header, LayoutParams(LayoutParams.MATCH_PARENT, (36 * d).toInt()))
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
        selecting = false
        selected.clear()
        reload()
        list.scrollToPosition(0)
    }

    /** 履歴を読み直して並べ直す */
    @SuppressLint("NotifyDataSetChanged")
    fun reload() {
        adapter.setItems(history())
        selected.retainAll(adapter.items.toSet())
        adapter.notifyDataSetChanged()
        empty.visibility = if (adapter.items.isEmpty()) View.VISIBLE else View.GONE
        updateHeader()
    }

    /** ローカルリストから指定項目を直接削除して差分通知する（履歴全体の再読込を避ける） */
    fun removeItems(removed: Collection<String>) {
        if (removed.isEmpty()) return
        val targets = if (removed is Set<*>) removed else removed.toHashSet()
        selected.removeAll(targets)
        for (i in adapter.items.lastIndex downTo 0) {
            if (adapter.items[i] in targets) {
                adapter.items.removeAt(i)
                adapter.notifyItemRemoved(i)
            }
        }
        empty.visibility = if (adapter.items.isEmpty()) View.VISIBLE else View.GONE
        updateHeader()
    }

    /** 選んでいる途中なら、選ぶのをやめる（戻るで使う）。やめたら true */
    fun cancelSelection(): Boolean {
        if (!selecting) return false
        setSelecting(false)
        return true
    }

    /** 選んで消す状態にする・やめる */
    private fun setSelecting(on: Boolean) {
        if (selecting == on && selected.isEmpty()) return
        selecting = on
        selected.clear()
        if (adapter.items.isNotEmpty()) {
            adapter.notifyItemRangeChanged(0, adapter.items.size)
        }
        updateHeader()
    }

    private fun updateHeader() {
        title.text = if (selecting) "${selected.size}件選択" else TITLE
        trash.visibility = if (!selecting && adapter.items.isNotEmpty()) View.VISIBLE else View.GONE
        cancelButton.visibility = if (selecting) View.VISIBLE else View.GONE
        deleteButton.visibility = if (selecting) View.VISIBLE else View.GONE
        deleteButton.isEnabled = selected.isNotEmpty()
        deleteButton.alpha = if (selected.isNotEmpty()) 1f else 0.4f
    }

    private fun deleteSelected() {
        if (selected.isEmpty()) return
        val items = selected.toList()
        confirm("${items.size}件を消しますか？") {
            onRemove(items)
            selecting = false
            selected.clear()
            removeItems(items)
            if (adapter.items.isNotEmpty()) {
                adapter.notifyItemRangeChanged(0, adapter.items.size)
            }
        }
    }

    private fun line() = theme.lineWidth(context).toInt().coerceAtLeast(1)

    /** 表示に必要な先頭部分だけ切り出してから改行を空白に置換する（最大 5,000 文字全体のコピーを避ける） */
    private fun previewText(s: String): String {
        var limit = minOf(s.length, MAX_PREVIEW_CHARS)
        if (limit < s.length && limit > 0 && Character.isHighSurrogate(s[limit - 1])) limit--
        var hasNewline = false
        for (i in 0 until limit) {
            if (s[i] == '\n') {
                hasNewline = true
                break
            }
        }
        if (!hasNewline) {
            return if (limit == s.length) s else s.substring(0, limit)
        }
        val sb = StringBuilder(limit)
        for (i in 0 until limit) {
            val c = s[i]
            sb.append(if (c == '\n') ' ' else c)
        }
        return sb.toString()
    }

    private companion object {
        const val TITLE = "クリップボード"
        /** 2行表示＋省略記号に十分な先頭文字数 */
        const val MAX_PREVIEW_CHARS = 200
    }

    private fun divider() = View(context).apply { setBackgroundColor(theme.divider) }

    private inner class Holder(
        val row: LinearLayout,
        val text: TextView,
        val normalBg: Drawable,
        val selectedBg: Drawable,
    ) : RecyclerView.ViewHolder(row) {
        var showingSelectedBg = false

        init {
            row.setOnClickListener {
                val pos = bindingAdapterPosition
                if (pos == RecyclerView.NO_POSITION) return@setOnClickListener
                val s = adapter.items[pos]
                if (selecting) {
                    if (!selected.add(s)) selected.remove(s)
                    adapter.notifyItemChanged(pos)
                    updateHeader()
                } else {
                    onPick(s)
                }
            }
            row.setOnLongClickListener {
                if (selecting) return@setOnLongClickListener false
                val pos = bindingAdapterPosition
                if (pos == RecyclerView.NO_POSITION) return@setOnLongClickListener false
                val s = adapter.items[pos]
                val shown = previewText(s)
                confirm("「${shown.take(20)}${if (shown.length > 20) "…" else ""}」を消しますか？") {
                    onRemove(listOf(s))
                    removeItems(listOf(s))
                }
                true
            }
        }
    }

    private inner class Adapter : RecyclerView.Adapter<Holder>() {
        val items = ArrayList<String>()

        fun setItems(newItems: List<String>) {
            items.clear()
            items.addAll(newItems)
        }

        override fun getItemCount() = items.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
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
            val normalBg = theme.ripple()
            val selectedBg = ColorDrawable(selectedBgColor)
            // 行と行の境目は細い線（左右は少し空ける）
            val row = LinearLayout(parent.context).apply {
                orientation = VERTICAL
                background = normalBg
                addView(text, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
                addView(divider(), LayoutParams(LayoutParams.MATCH_PARENT, line()).apply {
                    marginStart = (16 * d).toInt()
                    marginEnd = (16 * d).toInt()
                })
                layoutParams = RecyclerView.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)
            }
            return Holder(row, text, normalBg, selectedBg)
        }

        override fun onBindViewHolder(holder: Holder, position: Int) {
            val s = items[position]
            // 改行は見た目だけ空白にして、1〜2行に収める（打ち込むのは元の文字）
            val shown = previewText(s)
            val on = selecting && s in selected
            // 選んでいる行は先頭に ✓ を付けて、地を少し濃くする
            holder.text.text = if (selecting) (if (on) "✓  " else "○  ") + shown else shown
            if (holder.showingSelectedBg != on) {
                holder.showingSelectedBg = on
                holder.row.background = if (on) holder.selectedBg else holder.normalBg
            }
        }
    }
}
