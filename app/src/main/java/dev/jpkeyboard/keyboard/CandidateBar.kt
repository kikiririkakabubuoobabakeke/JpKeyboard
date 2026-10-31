package dev.jpkeyboard.keyboard

import android.animation.ObjectAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Typeface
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
) : LinearLayout(context) {

    /** 文字種ボタン。種類と並びは未決事項なので、まずは2つ。 */
    enum class CharForm(val label: String) { KATAKANA("カナ"), ALPHANUMERIC("英数") }

    private val d = resources.displayMetrics.density
    private val textColor = context.getColor(R.color.key_text)
    private val dividerColor = context.getColor(R.color.candidate_divider)
    private val predictionColor = context.getColor(R.color.candidate_prediction)
    /** 左端に残す余白。選択中の枠線が画面端に張り付かないようにする */
    private val leftGutter = (8 * d).toInt()
    /** 候補の文字の左右に取る余白。枠線と文字が近づかないようにする */
    private val cellPad = (10 * d).toInt()

    /** 設定された候補バーの高さ。文字の大きさをこれに合わせる */
    var barHeightPx: Int = (42 * d).toInt()
        set(value) {
            field = value
            // 文字種ボタンの文字も合わせ直す
            for (i in 0 until formButtons.childCount) (formButtons.getChildAt(i) as TextView).setTextSize(TypedValue.COMPLEX_UNIT_PX, textSizePx())
        }

    private fun layoutParamsHeight() = barHeightPx
    private fun textSizePx() = (barHeightPx * 0.42f).coerceIn(14 * d, 24 * d)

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

    /** 変換一覧を開く・閉じるボタン。入力中だけ出す */
    private val expandButton = ImageView(context).apply {
        setImageResource(R.drawable.ic_expand_more)
        imageTintList = ColorStateList.valueOf(textColor)
        contentDescription = "変換一覧"
        scaleType = ImageView.ScaleType.CENTER
        background = context.getDrawable(R.drawable.candidate_ripple)
        setOnClickListener { onExpand() }
    }

    /** 表示してから並べ直しで入れ替えてよくなるまでの時間 */
    var holdMs: Long = 300

    /**
     * 出している中身。予測変換（predictions）は変換候補（candidates）の前に色を変えて並べる。
     * english なら、入力中でないときの英単語の予測（押すと onSuggestion）
     */
    private data class Shown(
        val predictions: List<String>,
        val candidates: List<String>,
        val english: Boolean = false,
        val selected: Int = 0,
        /** 文節候補がまだないときに出す読み。候補ではないので枠を付けない */
        val hint: String? = null,
    )

    private var composing = false
    /** 英単語の予測。入力中でないときに、ツールバーの代わりに出す */
    private var suggestions: List<String> = emptyList()
    private var shown = Shown(emptyList(), emptyList())
    /** 変換候補のセル。選択中の候補を左端までスクロールするのに使う */
    private val candidateViews = ArrayList<View>()
    private var scrollAnimator: ObjectAnimator? = null
    private var shownAt = 0L
    private var touching = false
    private var pendingRerank: Shown? = null
    private val applyPending = Runnable { pendingRerank?.let { applyRerank(it) } }

    /** 変換候補の1位（予測変換は含めない）。空白キーで確定するのはこれ */
    val first: String? get() = if (shown.english) null else shown.candidates.firstOrNull()

    init {
        orientation = HORIZONTAL
        setBackgroundColor(context.getColor(R.color.keyboard_bg))
        addView(scroll, LayoutParams(0, LayoutParams.MATCH_PARENT, 1f))
        addView(toolbar, LayoutParams(0, LayoutParams.MATCH_PARENT, 1f))
        addView(expandButton, LayoutParams((44 * d).toInt(), LayoutParams.MATCH_PARENT))
        addView(formButtons, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.MATCH_PARENT))
        for (form in CharForm.entries) {
            formButtons.addView(textCell(form.label, bold = false, func = true) { onCharForm(form) })
        }
        setToolbarButtons(ToolbarButton.DEFAULT)
        setComposing(false)
    }

    fun setToolbarButtons(buttons: List<ToolbarButton>) {
        toolbar.removeAllViews()
        for (b in buttons) {
            toolbar.addView(ImageView(context).apply {
                setImageResource(b.icon)
                imageTintList = ColorStateList.valueOf(textColor)
                contentDescription = b.label
                scaleType = ImageView.ScaleType.CENTER
                background = context.getDrawable(R.drawable.candidate_ripple)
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
        show(Shown(emptyList(), candidates, english, selected, hint))
    }

    /**
     * 並べ直した候補。押そうとした候補が動かないよう、指が触れている間と、表示から [holdMs] の間は入れ替えない。
     */
    fun setReranked(
        candidates: List<String>,
        predictions: List<String> = emptyList(),
        selected: Int = 0,
        hint: String? = null,
    ) {
        val next = Shown(predictions, candidates, selected = selected, hint = hint)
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
        cell.background = context.getDrawable(
            if (selected) R.drawable.candidate_selected_bg else R.drawable.candidate_ripple,
        )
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

    private fun updateVisibility() {
        val hasCandidates = shown.candidates.isNotEmpty() || shown.predictions.isNotEmpty() || shown.hint != null
        val list = if (composing) hasCandidates else suggestions.isNotEmpty()
        scroll.visibility = if (list) View.VISIBLE else View.GONE
        toolbar.visibility = if (list) View.GONE else View.VISIBLE
    }

    /** 入力中かどうか。入力中でなければツールバーを出し、文字種ボタンは押せなくする（位置は変えない） */
    fun setComposing(composing: Boolean) {
        this.composing = composing
        updateVisibility()
        if (!composing && suggestions.isNotEmpty()) setCandidates(suggestions, english = true)
        expandButton.visibility = if (composing) View.VISIBLE else View.GONE
        if (!composing) setExpanded(false)
        for (i in 0 until formButtons.childCount) {
            formButtons.getChildAt(i).apply {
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
        for (p in next.predictions) {
            if (list.childCount > 0) list.addView(divider())
            // 予測が長くても変換候補の1位（空白キーで確定するもの）が見えるよう、予測の幅は抑える。
            // 収まらない予測は省略せず、欄の中で文字を横に流して全体を読めるようにする
            list.addView(textCell(p, bold = false, func = false, color = predictionColor) { onCandidate(p) }.apply {
                (this as TextView).apply {
                    isSingleLine = true
                    ellipsize = android.text.TextUtils.TruncateAt.MARQUEE
                    marqueeRepeatLimit = -1
                    setHorizontallyScrolling(true)
                    // 流れるのは選ばれている（selected の）ときだけ。押せることに変わりはない
                    isSelected = true
                    // 予測全体で候補欄の6割まで（2つなら3割ずつ、1つなら6割）
                    maxWidth = (scroll.width.takeIf { it > 0 } ?: resources.displayMetrics.widthPixels / 2) * 6 / 10 /
                        next.predictions.size
                }
            })
        }
        next.candidates.forEachIndexed { i, c ->
            if (list.childCount > 0) list.addView(divider())
            val cell = if (next.english) {
                textCell(c, bold = false, func = false) { onSuggestion(c) }
            } else {
                textCell(
                    c,
                    bold = false,
                    func = false,
                    selected = i == next.selected,
                ) { onCandidate(c) }
            }
            list.addView(cell)
            candidateViews += cell
        }
        if (next.candidates.isEmpty() && next.predictions.isEmpty() && next.hint != null) {
            list.addView(hintCell(next.hint))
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

    private fun textCell(
        text: String,
        bold: Boolean,
        func: Boolean,
        color: Int = textColor,
        selected: Boolean = false,
        onClick: () -> Unit,
    ): View = TextView(context).apply {
        this.text = text
        setTextSize(TypedValue.COMPLEX_UNIT_PX, textSizePx())
        setTextColor(color)
        if (bold) typeface = Typeface.DEFAULT_BOLD
        gravity = Gravity.CENTER
        minWidth = (44 * d).toInt()
        background = context.getDrawable(
            when {
                selected -> R.drawable.candidate_selected_bg
                func -> R.drawable.charform_bg
                else -> R.drawable.candidate_ripple
            },
        )
        // 背景を先に付ける。drawable の余白に上書きされないよう、padding は最後に設定する
        val pad = if (func) (5 * d).toInt() else cellPad
        setPadding(pad, 0, pad, 0)
        setOnClickListener { onClick() }
        layoutParams = LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.MATCH_PARENT)
    }

    /** 文節候補がまだないときの読み。候補と区別するため、枠もタップも付けない */
    private fun hintCell(text: String): View = TextView(context).apply {
        this.text = text
        setTextSize(TypedValue.COMPLEX_UNIT_PX, textSizePx())
        setTextColor(context.getColor(R.color.key_hint))
        gravity = Gravity.CENTER
        setPadding(cellPad, 0, cellPad, 0)
        isSingleLine = true
        layoutParams = LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.MATCH_PARENT)
    }

    private fun divider() = View(context).apply {
        setBackgroundColor(dividerColor)
        layoutParams = LayoutParams((1 * d).toInt().coerceAtLeast(1), (layoutParamsHeight() * 0.45f).toInt())
    }

}
