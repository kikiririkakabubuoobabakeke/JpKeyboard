package dev.jpkeyboard.keyboard

import android.annotation.SuppressLint
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import android.icu.text.BreakIterator
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.text.Editable
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.InputConnection
import android.widget.EditText
import android.widget.ProgressBar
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
 * 上にタブ（最近・記号…・顔文字・顔・絵…）、真ん中に一覧、その下に検索欄、いちばん下に「あいう」（キーボードに戻る）と削除。
 * 長押しすると、その文字のタグを直す設定の画面を開く。
 * 検索欄をタップすると、キーボードの入力先がこの欄になり（[searchField]）、一覧ごとキーボードの上に移る（[setSearchMode]）。
 * 改行で探して、結果を「検索」のタブに出す（[showResults]）
 */
@SuppressLint("ViewConstructor")
class SymbolPanel(
    context: Context,
    private val onSymbol: (String) -> Unit,
    private val onBackspace: () -> Unit,
    private val onClose: () -> Unit,
    /** 最近使った文字（新しい順） */
    private val recent: () -> List<String>,
    /** 登録した顔文字（「顔文字」の先頭に出す） */
    private val userKaomoji: () -> List<String>,
    /** 長押し（その文字のタグを直す） */
    private val onLongPress: (String) -> Unit,
    /** 検索欄をタップした（キーボードの入力先を検索欄にする） */
    private val onSearchTap: () -> Unit,
    /** 検索欄に打っているあいだに、一覧の何もないところやタブをタップした（戻ると同じく一覧に戻る） */
    private val onBlankTap: () -> Unit = {},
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
            init {
                isSpanIndexCacheEnabled = true
            }

            override fun getSpanSize(position: Int): Int = adapter.spanOf(position, spanCount)
        }
    }
    private val grid = RecyclerView(context).apply {
        layoutManager = gridLayout
        adapter = this@SymbolPanel.adapter
        setHasFixedSize(true)
    }

    /** 検索欄に打っているあいだか（[setSearchMode]） */
    private var searchMode = false

    /** 一覧の何もないところのタップを拾う（検索欄に打っているあいだだけ使う） */
    private val blankTaps = android.view.GestureDetector(context, object : android.view.GestureDetector.SimpleOnGestureListener() {
        override fun onSingleTapUp(e: android.view.MotionEvent): Boolean {
            if (searchMode && grid.findChildViewUnder(e.x, e.y) == null) onBlankTap()
            return false
        }
    })
    private val empty = TextView(context).apply {
        typeface = KeyboardFonts.regular(context)
        text = "まだ使った文字はありません"
        setTextColor(hintColor)
        gravity = Gravity.CENTER
        visibility = View.GONE
    }

    private var categories: List<SymbolCatalog.Category> = emptyList()
    private var loadingCatalog = false
    private var openSerial = 0

    /** 検索の結果。探したことがなければ null（「検索」のタブを出さない） */
    private var results: List<String>? = null
    private var selected = 0

    private val searchInput = EditText(context).apply {
        typeface = KeyboardFonts.regular(context)
        setTextColor(textColor)
        setHintTextColor(hintColor)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
        hint = "検索"
        isSingleLine = true
        gravity = Gravity.CENTER_VERTICAL or Gravity.START
        setPadding((12 * d).toInt(), 0, (12 * d).toInt(), 0)
        // キーボード自身の画面の中なので、フォーカスは取らせない。文字はキーボードから [searchField] で書き込む
        showSoftInputOnFocus = false
        isFocusable = false
        isFocusableInTouchMode = false
        isClickable = true
        isLongClickable = false
        background = fieldBackground(false)
        setOnClickListener { onSearchTap() }
    }
    private val searchProgress = ProgressBar(context).apply {
        indeterminateTintList = ColorStateList.valueOf(hintColor)
        visibility = View.GONE
    }

    /** 検索欄の段。打っているあいだはキーボードの上に移す */
    val searchRow: FrameLayout = FrameLayout(context).apply {
        background = theme.paper(context)
        val p = (6 * d).toInt()
        setPadding((8 * d).toInt(), p, (8 * d).toInt(), p)
        addView(searchInput, FrameLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        val size = (20 * d).toInt()
        addView(searchProgress, FrameLayout.LayoutParams(size, size, Gravity.END or Gravity.CENTER_VERTICAL).apply {
            marginEnd = (12 * d).toInt()
        })
    }

    /** 検索欄の高さ（px） */
    val searchRowHeight = (48 * d).toInt()

    /** 検索欄に打っているあいだの、一覧全体の高さ（px）。タブ・2段ほどの一覧・検索欄 */
    val searchModeHeight = (40 * d).toInt() + ((48 * 2 + 8) * d).toInt() + searchRowHeight

    /** 検索欄。キーボードの入力先をここにしているあいだ使う */
    val searchField = object : OwnField {
        override val connection: InputConnection = object : BaseInputConnection(searchInput, true) {
            override fun getEditable(): Editable = searchInput.editableText
        }
        override val ownText: String get() = searchInput.text.toString()
        override fun setEditing(on: Boolean) {
            searchInput.background = fieldBackground(on)
        }
    }

    private fun fieldBackground(editing: Boolean) = GradientDrawable().apply {
        cornerRadius = 0f
        setColor(Color.TRANSPARENT)
        val line = theme.lineWidth(context).toInt().coerceAtLeast(1)
        if (editing) setStroke((1 * d).toInt().coerceAtLeast(2), textColor) else setStroke(line, theme.strongLine)
    }

    /** 1マスの幅（px） */
    private var cellWidth = 44 * d

    /** 1字判定用の BreakIterator（毎回生成せず UI スレッド上で使い回す） */
    private val charIterator: BreakIterator = BreakIterator.getCharacterInstance()

    /** 下の段（キーボードのいちばん下の段に合わせる。開くときに [KeyboardPanels.BottomBar.match]） */
    val bottomBar = KeyboardPanels.BottomBar(context, theme, { onClose() }, { onBackspace() })

    init {
        grid.addOnItemTouchListener(object : RecyclerView.SimpleOnItemTouchListener() {
            override fun onInterceptTouchEvent(rv: RecyclerView, e: android.view.MotionEvent): Boolean {
                blankTaps.onTouchEvent(e)
                return false
            }
        })
        // 「まだ使った文字はありません」などを出しているときも、そこは何もないところ
        empty.setOnClickListener { if (searchMode) onBlankTap() }
        empty.isClickable = false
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
        addView(searchRow, LayoutParams(LayoutParams.MATCH_PARENT, searchRowHeight))
        addView(bottomBar, LayoutParams(LayoutParams.MATCH_PARENT, (44 * d).toInt()))
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        // 1マスが 44dp 前後になるように列数を決める
        val newSpanCount = (w / (44 * d)).toInt().coerceAtLeast(6)
        val newCellWidth = w.toFloat() / newSpanCount
        val changed = newSpanCount != gridLayout.spanCount || newCellWidth != cellWidth
        gridLayout.spanCount = newSpanCount
        cellWidth = newCellWidth
        if (changed) {
            adapter.invalidateSpanCache()
            gridLayout.spanSizeLookup.invalidateSpanIndexCache()
        }
    }

    /** 開くたびに呼ぶ。最近使った文字があればそのタブから、なければ「記号」から出す。検索の結果は開き直すと消す */
    fun open() {
        val serial = ++openSerial
        results = null
        searchInput.setText("")
        setSearching(false)
        if (categories.isEmpty()) {
            if (SymbolCatalog.isReady()) {
                categories = SymbolCatalog.categories(context)
                loadingCatalog = false
            } else {
                // 未構築なら UI スレッドを止めずにバックグラウンド構築して完了後に反映する
                loadingCatalog = true
                buildTabs()
                select(0)
                SymbolCatalog.preloadAsync(context) {
                    categories = SymbolCatalog.categories(context)
                    loadingCatalog = false
                    if (serial != openSerial) return@preloadAsync
                    buildTabs()
                    val target = when {
                        results != null && selected == SEARCH_TAB -> SEARCH_TAB
                        recent().isNotEmpty() -> 0
                        categories.isNotEmpty() -> 1
                        else -> 0
                    }
                    select(target)
                }
                return
            }
        }
        buildTabs()
        select(if (recent().isNotEmpty() || categories.isEmpty()) 0 else 1)
    }

    /**
     * 検索欄に打っているあいだの形。一覧はキーボードの上に置くので、下の段（「あいう」・削除）は出さない
     * （キーボードにあるので）
     */
    fun setSearchMode(on: Boolean) {
        searchMode = on
        empty.isClickable = on
        bottomBar.visibility = if (on) View.GONE else View.VISIBLE
    }

    /** LFM3 が言葉を考えているあいだ、検索欄の右に回るしるしを出す */
    fun setSearching(on: Boolean) {
        searchProgress.visibility = if (on) View.VISIBLE else View.GONE
    }

    /** 検索の結果を「検索」のタブに出す（なければ足して選ぶ） */
    fun showResults(items: List<String>) {
        val first = results == null
        results = items
        if (first) buildTabs()
        if (first || selected == SEARCH_TAB) select(SEARCH_TAB)
    }

    /** 探す対象（すべての分類の文字と登録した顔文字） */
    fun allItems(): List<String> {
        if (categories.isEmpty()) categories = SymbolCatalog.categories(context)
        return (userKaomoji() + categories.flatMap { it.items }).distinct()
    }

    /** タブの並び。最近、（探したら）検索、分類 */
    private fun labels(): List<String> =
        listOf("最近") + (if (results != null) listOf("検索") else emptyList()) + categories.map { it.label }

    private fun itemsOf(index: Int): List<String> {
        if (index == 0) return recent()
        val r = results
        if (r != null && index == SEARCH_TAB) return r
        val catIdx = index - if (r != null) 2 else 1
        val c = categories.getOrNull(catIdx) ?: return emptyList()
        return if (c.label == SymbolCatalog.KAOMOJI) (userKaomoji() + c.items).distinct() else c.items
    }

    private fun buildTabs() {
        tabs.removeAllViews()
        val regularFont = KeyboardFonts.regular(context)
        val p = (12 * d).toInt()
        labels().forEachIndexed { i, label ->
            tabs.addView(TextView(context).apply {
                typeface = regularFont
                text = label
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                gravity = Gravity.CENTER
                setPadding(p, 0, p, 0)
                background = theme.ripple()
                setOnClickListener {
                    // 検索欄に打っているあいだにタブを選んだら、一覧に戻ってそのタブを出す
                    if (searchMode) onBlankTap()
                    select(i)
                }
            }, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.MATCH_PARENT))
        }
    }

    @SuppressLint("NotifyDataSetChanged")
    private fun select(index: Int) {
        selected = index
        val boldFont = KeyboardFonts.bold(context)
        val regularFont = KeyboardFonts.regular(context)
        for (i in 0 until tabs.childCount) {
            (tabs.getChildAt(i) as TextView).apply {
                setTextColor(if (i == index) textColor else hintColor)
                typeface = if (i == index) boldFont else regularFont
            }
        }
        val items = itemsOf(index)
        adapter.items = items
        gridLayout.spanSizeLookup.invalidateSpanIndexCache()
        adapter.notifyDataSetChanged()
        grid.scrollToPosition(0)
        empty.text = when {
            loadingCatalog && items.isEmpty() -> "読み込み中…"
            index == 0 -> "まだ使った文字はありません"
            else -> "見つかりませんでした"
        }
        empty.visibility = if (items.isEmpty()) View.VISIBLE else View.GONE
        // 選んだタブが見えるように横に送る
        tabs.getChildAt(index)?.let { tab -> tabScroll.post { tabScroll.smoothScrollTo((tab.left - 24 * d).toInt().coerceAtLeast(0), 0) } }
    }

    /** 1字（絵文字なども1字と数える）だけか。顔文字などは小さめの字で、横に長ければ何マスも使う */
    private fun single(s: String): Boolean {
        val len = s.length
        if (len <= 1) return true
        if (len == 2 && Character.isHighSurrogate(s[0]) && Character.isLowSurrogate(s[1])) return true
        charIterator.setText(s)
        charIterator.first()
        return charIterator.next() == len
    }

    private inner class Holder(val label: TextView) : RecyclerView.ViewHolder(label) {
        var symbol: String = ""
        var isSingleSize: Boolean? = null

        init {
            label.setOnClickListener {
                val s = symbol
                if (s.isNotEmpty()) onSymbol(s)
            }
            label.setOnLongClickListener {
                val s = symbol
                if (s.isNotEmpty()) onLongPress(s)
                true
            }
        }
    }

    private inner class Adapter : RecyclerView.Adapter<Holder>() {
        var items: List<String> = emptyList()
            set(value) {
                field = value
                val n = value.size
                if (spanCache.size < n) {
                    spanCache = IntArray(n)
                    singleCache = ByteArray(n)
                } else {
                    spanCache.fill(0, 0, n)
                    singleCache.fill(0, 0, n)
                }
            }
        private var spanCache = IntArray(0)
        private var singleCache = ByteArray(0)
        private var cachedSpanCount = 0
        private var cachedCellWidth = 0f
        private val measure = Paint().apply {
            typeface = KeyboardFonts.regular(context)
            textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, LONG_SP, resources.displayMetrics)
        }

        fun invalidateSpanCache() {
            if (items.isNotEmpty()) spanCache.fill(0, 0, items.size)
        }

        private fun isSingleAt(position: Int, s: String): Boolean {
            if (position in 0 until singleCache.size) {
                val cached = singleCache[position].toInt()
                if (cached != 0) return cached == 1
                val res = single(s)
                singleCache[position] = if (res) 1 else 2
                return res
            }
            return single(s)
        }

        fun spanOf(position: Int, spanCount: Int): Int {
            val s = items.getOrNull(position) ?: return 1
            if (cachedSpanCount != spanCount || cachedCellWidth != cellWidth) {
                cachedSpanCount = spanCount
                cachedCellWidth = cellWidth
                invalidateSpanCache()
            }
            if (position in 0 until spanCache.size) {
                val cached = spanCache[position]
                if (cached > 0) return cached
            }
            val span = if (isSingleAt(position, s)) {
                1
            } else {
                val need = measure.measureText(s) + 16 * d
                kotlin.math.ceil(need / cellWidth).toInt().coerceIn(1, spanCount)
            }
            if (position in 0 until spanCache.size) spanCache[position] = span
            return span
        }

        override fun getItemCount() = items.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
            val v = TextView(parent.context).apply {
                typeface = KeyboardFonts.regular(parent.context)
                setTextColor(textColor)
                gravity = Gravity.CENTER
                maxLines = 1
                background = theme.ripple()
                layoutParams = RecyclerView.LayoutParams(LayoutParams.MATCH_PARENT, (48 * d).toInt())
            }
            return Holder(v)
        }

        override fun onBindViewHolder(holder: Holder, position: Int) {
            val s = items[position]
            holder.symbol = s
            holder.label.text = s
            val isSingle = isSingleAt(position, s)
            if (holder.isSingleSize != isSingle) {
                holder.isSingleSize = isSingle
                holder.label.setTextSize(TypedValue.COMPLEX_UNIT_SP, if (isSingle) 24f else LONG_SP)
            }
        }
    }

    private companion object {
        /** 顔文字など、2字以上のものの字の大きさ（sp） */
        const val LONG_SP = 16f

        /** 「検索」のタブの位置（「最近」の次） */
        const val SEARCH_TAB = 1
    }
}
