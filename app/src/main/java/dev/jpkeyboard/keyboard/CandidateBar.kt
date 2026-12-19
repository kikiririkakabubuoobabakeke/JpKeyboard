package dev.jpkeyboard.keyboard

import android.animation.ObjectAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.content.res.ColorStateList
import android.os.SystemClock
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.View.MeasureSpec
import android.view.animation.DecelerateInterpolator
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import dev.jpkeyboard.R

/**
 * 候補バー。左に変換候補（横スクロール）、右端に文字種ボタンを常設する。
 * 文字種ボタンはどの入力でも同じ位置・同じ操作で出せることを合格条件にしているので、候補の数に関係なく位置を固定する。
 * 入力中でないときは、候補の代わりにツールバーのボタンを出す。
 */
@SuppressLint("ViewConstructor")
class CandidateBar(
    context: Context,
    private val onCandidate: (String) -> Unit,
    /** 英単語の予測を押したとき */
    private val onSuggestion: (String) -> Unit,
    private val onCharForm: (CharForm) -> Unit,
    private val onToolbar: (ToolbarButton) -> Unit,
    private val onExpand: () -> Unit,
    /** 認証コードを押したとき true、閉じたとき false */
    private val onCode: (use: Boolean) -> Unit = {},
    /** 登録した語（先頭に出す）を押したとき。入力中の文字全体をこの語で確定する */
    private val onPinned: (String) -> Unit = {},
    /** 候補を長押ししたとき。消せた（覚えた英単語だった）なら true */
    private val onForget: (String) -> Boolean = { false },
) : LinearLayout(context) {
    // 候補バーまわりの色（設定でキーボードと分けられる）
    private val theme = KeyboardTheme.current(context).bar

    /** 文字種ボタン。種類と並びは未決事項なので、まずは2つ。 */
    enum class CharForm(val label: String) { KATAKANA("カナ"), ALPHANUMERIC("EN") }

    private val d = resources.displayMetrics.density
    private val textColor = theme.text
    private val dividerColor = theme.divider
    /** 左端に残す余白。選択中の枠線が画面端に張り付かないようにする */
    private val leftGutter = (8 * d).toInt()
    /** 候補の文字の左右に取る余白。枠線と文字が近づかないようにする */
    private val cellPad = (10 * d).toInt()

    /** 設定された候補バーの高さ。文字の大きさをこれに合わせる */
    var barHeightPx: Int = (42 * d).toInt()
        set(value) {
            field = value
            // 文字種ボタンの文字も合わせ直す
            for (i in 0 until formButtons.childCount) (formButtons.getChildAt(i) as? TextView)?.setTextSize(TypedValue.COMPLEX_UNIT_PX, textSizePx())
        }

    /** 候補の文字の大きさ（バーの高さから決めた大きさに掛ける割合。設定の「候補の文字の大きさ」） */
    var textScale: Float = DEFAULT_TEXT_SCALE
        set(value) {
            if (field == value) return
            field = value
            for (i in 0 until formButtons.childCount) (formButtons.getChildAt(i) as? TextView)?.setTextSize(TypedValue.COMPLEX_UNIT_PX, textSizePx())
        }

    private fun layoutParamsHeight() = barHeightPx
    private fun textSizePx() = (barHeightPx * 0.42f * textScale).coerceIn(10 * d, 28 * d)

    private val list = LinearLayout(context).apply {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(leftGutter, 0, 0, 0)
    }
    private val scroll = HorizontalScrollView(context).apply {
        isHorizontalScrollBarEnabled = false
        isFillViewport = true
        addView(list, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.MATCH_PARENT))
    }
    private val toolbar = LinearLayout(context).apply {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
    }
    private val formButtons = LinearLayout(context).apply { orientation = HORIZONTAL }

    /** 届いた認証コード。入力中でないときに、ツールバーの代わりに出す */
    private var code: String? = null
    private val codeText = TextView(context).apply {
        typeface = KeyboardFonts.regular(context)
        setTextColor(textColor)
        gravity = Gravity.CENTER_VERTICAL
        background = theme.selectedCell(context)
        setPadding((14 * d).toInt(), 0, (14 * d).toInt(), 0)
        setOnClickListener { onCode(true) }
    }
    private val codeRow = LinearLayout(context).apply {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(leftGutter, 0, 0, 0)
        addView(codeText, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.MATCH_PARENT))
        addView(TextView(context).apply {
            typeface = KeyboardFonts.regular(context)
            text = "✕"
            setTextColor(theme.hint)
            gravity = Gravity.CENTER
            contentDescription = "認証コードを閉じる"
            background = theme.ripple()
            setOnClickListener { onCode(false) }
        }, LayoutParams((44 * d).toInt(), LayoutParams.MATCH_PARENT))
        visibility = View.GONE
    }

    /**
     * ツールバーのボタン（と変換一覧のボタン）の絵の大きさ。もとの絵（24dp）に掛ける割合
     * （設定の「ツールバーのボタンの大きさ」。100% はもとの 7 割）
     */
    var iconScale: Float = DEFAULT_ICON_SCALE
        set(value) {
            if (field == value) return
            field = value
            setToolbarButtons(toolbarButtons)
            expandButton.setImageDrawable(icon(R.drawable.ic_expand_more))
        }

    private var toolbarButtons: List<ToolbarButton> = emptyList()
    private var appliedToolbarButtons: List<ToolbarButton>? = null
    private var appliedToolbarIconSize: Int = -1

    /** 絵を iconScale の大きさで描くようにしたもの（ImageView は絵のもとの大きさのまま真ん中に置く） */
    private fun icon(res: Int): android.graphics.drawable.Drawable {
        val size = (24 * d * iconScale).toInt().coerceAtLeast(1)
        val src = context.getDrawable(res)!!.mutate()
        return android.graphics.drawable.LayerDrawable(arrayOf(src)).apply { setLayerSize(0, size, size) }
    }

    /** 変換一覧を開く・閉じるボタン。入力中だけ出す */
    private val expandButton = ImageView(context).apply {
        setImageDrawable(icon(R.drawable.ic_expand_more))
        imageTintList = ColorStateList.valueOf(textColor)
        contentDescription = "変換一覧"
        scaleType = ImageView.ScaleType.CENTER
        background = theme.ripple()
        setOnClickListener { onExpand() }
    }

    /** 表示してから並べ直しで入れ替えてよくなるまでの時間 */
    var holdMs: Long = 300

    /**
     * 出している中身。english なら、入力中でないときの英単語の予測（押すと onSuggestion）。
     */
    private data class Shown(
        val candidates: List<String>,
        val english: Boolean = false,
        val selected: Int = 0,
        /** 文節候補がまだないときに出す読み。候補ではないので枠を付けない */
        val hint: String? = null,
        /** 登録した語。候補の前に出す。選択の番号（selected）には数えない */
        val pinned: List<String> = emptyList(),
    )

    /** 候補セル（[cellPool]）の状態。リスナーはセル生成時に1回だけ登録し、この状態を参照する */
    private class CandidateCellState(
        var selected: Boolean? = null,
        var candidate: String = "",
        var english: Boolean = false,
        var textSizePx: Float = -1f,
    )

    /** 登録語セル（[pinnedPool]）の状態 */
    private class PinnedCellState(
        var word: String = "",
        var textSizePx: Float = -1f,
    )

    private var composing = false
    /** 英単語の予測。入力中でないときに、ツールバーの代わりに出す */
    private var suggestions: List<String> = emptyList()
    private var shown = Shown(emptyList())
    /** 変換候補のセル。選択中の候補を左端までスクロールするのに使う */
    private val candidateViews = ArrayList<View>()
    /** 候補のセルと区切り線。打つたびに候補が入れ替わるので、作り直さずに使い回す */
    private val cellPool = ArrayList<TextView>()
    private val dividerPool = ArrayList<View>()
    private val pinnedPool = ArrayList<TextView>()
    /** 登録した語。入力中の読みで前方一致したもの */
    private var pinned: List<String> = emptyList()
    private var hintView: TextView? = null
    private var hintTextSizePx: Float = -1f
    private var scrollAnimator: ObjectAnimator? = null
    private var shownAt = 0L
    private var touching = false
    private var pendingRerank: Shown? = null
    private val applyPending = Runnable { pendingRerank?.let { applyRerank(it) } }

    /** 変換候補の1位（予測変換は含めない）。空白キーで確定するのはこれ */
    val first: String? get() = if (shown.english) null else shown.candidates.firstOrNull()

    init {
        orientation = HORIZONTAL
        background = theme.paper(context)
        addView(scroll, LayoutParams(0, LayoutParams.MATCH_PARENT, 1f))
        addView(toolbar, LayoutParams(0, LayoutParams.MATCH_PARENT, 1f))
        addView(codeRow, LayoutParams(0, LayoutParams.MATCH_PARENT, 1f))
        addView(expandButton, LayoutParams((44 * d).toInt(), LayoutParams.MATCH_PARENT))
        addView(formButtons, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.MATCH_PARENT))
        for (form in CharForm.entries) {
            formButtons.addView(formDivider(), LayoutParams((1 * d).toInt().coerceAtLeast(1), LayoutParams.MATCH_PARENT))
            formButtons.addView(formCell(form.label) { onCharForm(form) })
        }
        setToolbarButtons(ToolbarButton.DEFAULT)
        setComposing(false)
    }

    fun setToolbarButtons(buttons: List<ToolbarButton>) {
        val iconSize = (24 * d * iconScale).toInt().coerceAtLeast(1)
        if (appliedToolbarButtons == buttons && appliedToolbarIconSize == iconSize && toolbar.childCount == buttons.size) {
            return
        }
        toolbarButtons = buttons
        appliedToolbarButtons = buttons.toList()
        appliedToolbarIconSize = iconSize
        toolbar.removeAllViews()
        for (b in buttons) {
            toolbar.addView(ImageView(context).apply {
                setImageDrawable(icon(b.icon))
                imageTintList = ColorStateList.valueOf(textColor)
                contentDescription = b.label
                scaleType = ImageView.ScaleType.CENTER
                background = theme.ripple()
                setOnClickListener { onToolbar(b) }
            }, LayoutParams(0, LayoutParams.MATCH_PARENT, 1f))
        }
    }

    /** 新しい候補（打鍵ごとの下書き）。すぐに出す */
    fun setCandidates(
        candidates: List<String>,
        english: Boolean = false,
        selected: Int = 0,
        hint: String? = null,
    ) {
        removeCallbacks(applyPending)
        pendingRerank = null
        show(Shown(candidates, english, selected, hint, pinned = if (english) emptyList() else pinned))
    }

    /** 候補の前に出す登録した語。候補とは別に持つので、候補を出し直しても消えない */
    fun setPinned(words: List<String>) {
        if (words == pinned) return
        pinned = words
        pendingRerank = pendingRerank?.copy(pinned = words)
        if (!shown.english) show(shown.copy(pinned = words))
    }

    /**
     * 並べ直した候補。押そうとした候補が動かないよう、指が触れている間と、表示から [holdMs] の間は入れ替えない。
     */
    fun setReranked(
        candidates: List<String>,
        selected: Int = 0,
        hint: String? = null,
    ) {
        val next = Shown(candidates, selected = selected, hint = hint, pinned = pinned)
        if (next == shown) return
        pendingRerank = next
        applyRerank(next)
    }

    /** スペース/矢印で候補を切り替えたとき、選択中の候補を左端までスライドさせる */
    fun setSelected(index: Int) {
        if (shown.candidates.isEmpty()) return
        val next = index.coerceIn(0, shown.candidates.lastIndex)
        if (next == shown.selected) {
            scrollToSelected(animate = true)
            return
        }
        val previous = shown.selected
        shown = shown.copy(selected = next)
        shownAt = SystemClock.uptimeMillis()
        // 候補を作り直すと一瞬消えて横幅も変わるので、選択の枠だけを付け替える
        updateSelectedCells(previous, next)
        scrollToSelected(animate = true)
    }

    /** 前の候補と新しい候補の枠だけを付け替える。並べ直しをしないので、スクロールが引っかからない */
    private fun updateSelectedCells(previous: Int, current: Int) {
        candidateViews.getOrNull(previous)?.let { setCellSelected(it as TextView, false) }
        candidateViews.getOrNull(current)?.let { setCellSelected(it as TextView, true) }
    }

    private fun setCellSelected(cell: TextView, selected: Boolean) {
        // 背景は選択の有無が変わったときだけ作り直す（使い回しのセルは前の状態を覚えている）
        val state = cell.tag as CandidateCellState
        if (state.selected == selected) return
        state.selected = selected
        cell.background = if (selected) theme.selectedCell(context) else theme.ripple()
        // 背景の drawable が持つ余白で文字の左右が詰まらないよう、必要なときだけ付け直す
        if (cell.paddingLeft != cellPad || cell.paddingRight != cellPad) {
            cell.setPadding(cellPad, 0, cellPad, 0)
        }
    }

    /**
     * 英単語の予測（入力中でないとき）。空ならツールバーに戻す。入力中は変換候補を出しているので、覚えておくだけ
     */
    fun setSuggestions(words: List<String>) {
        if (words == suggestions) return
        suggestions = words
        if (composing) return
        updateVisibility()
        if (words.isNotEmpty()) setCandidates(words, english = true)
    }

    /** 届いた認証コード。null なら出さない */
    fun setOneTimeCode(code: String?) {
        if (code == this.code) return
        this.code = code
        if (code != null) {
            codeText.text = android.text.SpannableStringBuilder("認証コード  ").apply {
                val start = length
                append(code)
                setSpan(android.text.style.StyleSpan(android.graphics.Typeface.BOLD), start, length, 0)
                setSpan(android.text.style.RelativeSizeSpan(1.15f), start, length, 0)
            }
            codeText.setTextSize(TypedValue.COMPLEX_UNIT_PX, textSizePx() * 0.85f)
        }
        updateVisibility()
    }

    private fun updateVisibility() {
        val showCode = !composing && code != null
        // 入力中は、候補がまだ届いていなくてもツールバーは出さない（打った直後にツールバーが一瞬見えてから消えないように）
        val list = if (composing) true else suggestions.isNotEmpty() && !showCode
        scroll.visibility = if (list) View.VISIBLE else View.GONE
        codeRow.visibility = if (showCode) View.VISIBLE else View.GONE
        toolbar.visibility = if (list || showCode) View.GONE else View.VISIBLE
    }

    /** 入力中かどうか。入力中でなければツールバーを出し、文字種ボタンは押せなくする（位置は変えない） */
    fun setComposing(composing: Boolean) {
        this.composing = composing
        updateVisibility()
        if (!composing && suggestions.isNotEmpty()) setCandidates(suggestions, english = true)
        expandButton.visibility = if (composing) View.VISIBLE else View.GONE
        if (!composing) setExpanded(false)
        for (i in 0 until formButtons.childCount) {
            (formButtons.getChildAt(i) as? TextView)?.apply {
                isEnabled = composing
                alpha = if (composing) 1f else 0.3f
            }
        }
    }

    /** 変換一覧を開いている間は、ボタンを上向きにする */
    fun setExpanded(expanded: Boolean) {
        expandButton.rotation = if (expanded) 180f else 0f
        expandButton.contentDescription = if (expanded) "変換一覧を閉じる" else "変換一覧"
    }

    private fun applyRerank(candidates: Shown) {
        removeCallbacks(applyPending)
        val wait = holdMs - (SystemClock.uptimeMillis() - shownAt)
        when {
            touching -> Unit // 指を離したときに入れ替える
            wait > 0 -> postDelayed(applyPending, wait)
            else -> {
                pendingRerank = null
                show(candidates)
            }
        }
    }

    private fun show(next: Shown) {
        if (next == shown) return
        shown = next
        shownAt = SystemClock.uptimeMillis()
        list.removeAllViews()
        candidateViews.clear()
        val sizePx = textSizePx()
        var dividers = 0
        next.pinned.forEachIndexed { i, word ->
            if (i > 0) list.addView(dividerAt(dividers++))
            val cell = pinnedCell(i, sizePx)
            val state = cell.tag as PinnedCellState
            state.word = word
            cell.text = word
            list.addView(cell)
        }
        next.candidates.forEachIndexed { i, c ->
            if (i > 0 || next.pinned.isNotEmpty()) list.addView(dividerAt(dividers++))
            val cell = candidateCell(i, sizePx)
            val state = cell.tag as CandidateCellState
            state.candidate = c
            state.english = next.english
            cell.text = c
            setCellSelected(cell, !next.english && i == next.selected)
            list.addView(cell)
            candidateViews += cell
        }
        if (next.candidates.isEmpty() && next.hint != null) {
            if (next.pinned.isNotEmpty()) list.addView(dividerAt(dividers++))
            list.addView(hintCell(next.hint, sizePx))
        }
        updateVisibility()
        updateTrailingPadding()
        // 候補が入れ替わったときは、動かさずに選択中の候補の位置へ合わせる
        scrollToSelected(animate = false)
    }

    /**
     * 末尾の候補でも左端まで寄せられるよう、候補列の右側に余白を足す。
     * 候補ごとに幅が違っても、選択を変えるたびに余白を作り直さない（レイアウトのやり直しを減らす）。
     */
    private fun updateTrailingPadding() {
        val viewport = scroll.width
        if (viewport <= 0) return
        val last = candidateViews.lastOrNull() ?: run {
            list.setPadding(leftGutter, 0, 0, 0)
            return
        }
        val width = if (last.width > 0) {
            last.width
        } else {
            last.measure(
                MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED),
                MeasureSpec.makeMeasureSpec(barHeightPx, MeasureSpec.EXACTLY),
            )
            last.measuredWidth
        }
        list.setPadding(leftGutter, 0, (viewport - width).coerceAtLeast(0), 0)
    }

    /** 選択中の候補が左端に来るように、候補列を横にスライドさせる */
    private fun scrollToSelected(animate: Boolean = false) {
        val child = candidateViews.getOrNull(shown.selected) ?: run {
            scrollAnimator?.cancel()
            list.setPadding(leftGutter, 0, 0, 0)
            scroll.scrollTo(0, 0)
            return
        }
        scroll.post {
            if (child.parent !== list) return@post
            // 連打で選択が進んだとき、古い位置へ動くアニメーションを挟まない
            if (child !== candidateViews.getOrNull(shown.selected)) return@post
            val target = (child.left - leftGutter).coerceAtLeast(0)
            if (animate && scroll.scrollX != target) {
                scrollAnimator?.cancel()
                scrollAnimator = ObjectAnimator.ofInt(scroll, "scrollX", scroll.scrollX, target).apply {
                    duration = 150L
                    interpolator = DecelerateInterpolator()
                    start()
                }
            } else {
                scrollAnimator?.cancel()
                scroll.scrollTo(target, 0)
            }
        }
    }

    // 指が触れているかは dispatchTouchEvent で見る。onInterceptTouchEvent だと、候補を横にスクロールしたとき
    // （スクロール部分が指の動きを引き取ると）指を離したことが届かず、「触れている」のまま入れ替え（確かめ直しの結果と
    // 予測変換）がずっと保留になっていた
    override fun dispatchTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> touching = true
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> releaseTouch()
        }
        return super.dispatchTouchEvent(e)
    }

    // 指が触れたままキーボードが隠れたときも、離したことにする
    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        if (visibility != View.VISIBLE && touching) releaseTouch()
    }

    private fun releaseTouch() {
        touching = false
        // タップの処理（onClick）が終わってから入れ替える
        post { pendingRerank?.let { applyRerank(it) } }
    }

    companion object {
        /** どの候補も選んでいない（枠を出さない） */
        const val NO_SELECTION = -1

        /** ツールバーの絵の大きさの既定（設定の 100%。もとの絵の 7 割） */
        const val DEFAULT_ICON_SCALE = 0.7f

        /** 候補の文字の大きさの既定（設定の 100%。バーの高さから決めた大きさの 7 割） */
        const val DEFAULT_TEXT_SCALE = 0.7f
    }

    /** 文字種ボタン */
    private fun formCell(text: String, onClick: () -> Unit): View = TextView(context).apply {
        typeface = KeyboardFonts.regular(context)
        this.text = text
        setTextSize(TypedValue.COMPLEX_UNIT_PX, textSizePx())
        setTextColor(textColor)
        gravity = Gravity.CENTER
        minWidth = (44 * d).toInt()
        // 候補と同じく、枠で囲まずに平らに置き、候補との境目は短い縦の線で示す（[formDivider]）
        background = theme.ripple()
        setPadding(cellPad, 0, cellPad, 0)
        setOnClickListener { onClick() }
        layoutParams = LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.MATCH_PARENT)
    }

    /** 文字種ボタンの前の区切り線。候補の区切り線（[dividerAt]）と同じく、バーの高さの 45% の長さで真ん中に引く */
    private fun formDivider(): View = object : View(context) {
        private val paint = android.graphics.Paint().apply { color = dividerColor }

        override fun onDraw(canvas: android.graphics.Canvas) {
            val inset = height * 0.275f
            canvas.drawRect(0f, inset, width.toFloat(), height - inset, paint)
        }
    }

    /** index 番目の候補のセル。なければ作る。文字の大きさは変わったときだけ合わせ直す */
    private fun candidateCell(index: Int, sizePx: Float): TextView {
        while (cellPool.size <= index) {
            val state = CandidateCellState()
            cellPool += TextView(context).apply {
                typeface = KeyboardFonts.regular(context)
                setTextColor(textColor)
                gravity = Gravity.CENTER
                minWidth = (44 * d).toInt()
                layoutParams = LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.MATCH_PARENT)
                tag = state
                setOnClickListener {
                    if (state.english) onSuggestion(state.candidate) else onCandidate(state.candidate)
                }
                setOnLongClickListener { v ->
                    if (!onForget(state.candidate)) return@setOnLongClickListener false
                    v.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS)
                    true
                }
            }
        }
        val cell = cellPool[index]
        val state = cell.tag as CandidateCellState
        if (state.textSizePx != sizePx) {
            state.textSizePx = sizePx
            cell.setTextSize(TypedValue.COMPLEX_UNIT_PX, sizePx)
        }
        return cell
    }

    /** index 番目の登録した語のセル。候補と見分けられるよう、アクセントの色で出す */
    private fun pinnedCell(index: Int, sizePx: Float): TextView {
        while (pinnedPool.size <= index) {
            val state = PinnedCellState()
            pinnedPool += TextView(context).apply {
                typeface = KeyboardFonts.regular(context)
                setTextColor(theme.accent)
                gravity = Gravity.CENTER
                minWidth = (44 * d).toInt()
                isSingleLine = true
                background = theme.ripple()
                setPadding(cellPad, 0, cellPad, 0)
                layoutParams = LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.MATCH_PARENT)
                tag = state
                setOnClickListener { onPinned(state.word) }
            }
        }
        val cell = pinnedPool[index]
        val state = cell.tag as PinnedCellState
        if (state.textSizePx != sizePx) {
            state.textSizePx = sizePx
            cell.setTextSize(TypedValue.COMPLEX_UNIT_PX, sizePx)
        }
        return cell
    }

    /** 文節候補がまだないときの読み。候補と区別するため、枠もタップも付けない */
    private fun hintCell(text: String, sizePx: Float): View {
        val view = hintView ?: TextView(context).apply {
            typeface = KeyboardFonts.regular(context)
            setTextColor(theme.hint)
            gravity = Gravity.CENTER
            setPadding(cellPad, 0, cellPad, 0)
            isSingleLine = true
            layoutParams = LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.MATCH_PARENT)
        }.also { hintView = it }
        view.text = text
        if (hintTextSizePx != sizePx) {
            hintTextSizePx = sizePx
            view.setTextSize(TypedValue.COMPLEX_UNIT_PX, sizePx)
        }
        return view
    }

    /** index 番目の区切り線。なければ作る。高さは候補バーの高さに合わせ直す */
    private fun dividerAt(index: Int): View {
        while (dividerPool.size <= index) {
            dividerPool += View(context).apply {
                setBackgroundColor(dividerColor)
                layoutParams = LayoutParams((1 * d).toInt().coerceAtLeast(1), 0)
            }
        }
        val view = dividerPool[index]
        val height = (layoutParamsHeight() * 0.45f).toInt()
        if (view.layoutParams.height != height) view.layoutParams = view.layoutParams.apply { this.height = height }
        return view
    }

}
