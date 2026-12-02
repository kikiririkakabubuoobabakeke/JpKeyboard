package dev.jpkeyboard.keyboard

import android.annotation.SuppressLint
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.graphics.drawable.StateListDrawable
import android.text.Editable
import android.view.Gravity
import android.view.View
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.InputConnection
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import dev.jpkeyboard.R
import dev.jpkeyboard.agent.ExternalAction
import dev.jpkeyboard.agent.ExternalActionDetector

/**
 * キーボードの上に出すエージェントパネル。
 * 入力中の行（または選択テキスト・貼り付けた内容）を対象に、外部アプリ操作を選ぶ。
 * 文章生成はしない。
 *
 * 入力欄はアプリの入力欄とは別に持つ。空のあいだはアプリの入力欄の文字を参照して薄く見せ、
 * 入力欄をタップするとキーボードの入力先がこの欄になり（[connection] に書き込む）、書いた文字が優先される。
 */
@SuppressLint("ViewConstructor")
class AgentPanel(
    context: Context,
    private val onAction: (ExternalAction) -> Unit,
    private val onExecute: () -> Unit,
    private val onPaste: () -> Unit,
    private val onClose: () -> Unit,
    /** 入力欄をタップしたとき（キーボードの入力先をこの欄にする） */
    private val onInputTap: () -> Unit,
    /** 高さ・余白の倍率。候補バーの高さに合わせる（[scalesFor]） */
    private val sizeScale: Float = 1f,
    /** 文字の大きさの倍率。候補の文字の大きさに合わせる（[scalesFor]） */
    private val textScale: Float = 1f,
) : LinearLayout(context), OwnField {
    companion object {
        /** このパネルの大きさを決めたときの候補バーの高さ（dp）。倍率 1 のときの見た目はこの高さの候補バーに合わせてある */
        private const val DESIGN_BAR_DP = 42f

        /**
         * 候補バーの高さ（dp）と候補の文字の大きさの割合（バーの高さから決めた大きさに掛ける割合）から、
         * パネルの (高さの倍率, 文字の倍率) を決める。候補バーと同じ比率で大きくなったり小さくなったりする
         */
        fun scalesFor(barHeightDp: Int, candidateTextScale: Float): Pair<Float, Float> {
            val size = barHeightDp / DESIGN_BAR_DP
            return size to size * candidateTextScale
        }
    }

    // 候補バーまわりの色（設定でキーボードと分けられる）
    private val theme = KeyboardTheme.current(context).bar

    private val d = resources.displayMetrics.density
    private val textColor = theme.text
    private val hintColor = theme.hint
    private val accent = theme.accent

    // キーボード自身の画面の中なので、フォーカスは取らせない（取るとシステムの入力の対象になってしまう）。
    // 文字はキーボードから [connection] で書き込む
    private val inputView = EditText(context).apply {
        typeface = KeyboardFonts.regular(context)
        setTextColor(textColor)
        setHintTextColor(hintColor)
        textSize = 14f * textScale
        maxLines = 2
        isVerticalScrollBarEnabled = false
        gravity = Gravity.CENTER_VERTICAL or Gravity.START
        setPadding(dp(12), 0, dp(12), 0)
        background = rounded(Color.TRANSPARENT, 0f, stroke = true)
        showSoftInputOnFocus = false
        isFocusable = false
        isFocusableInTouchMode = false
        isClickable = true
        isLongClickable = false
        setOnClickListener { onInputTap() }
        addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) = updateHint()
        })
    }

    /** この欄に書き込むための入力の口。キーボードの入力先をこの欄にしているあいだ使う */
    override val connection: InputConnection = object : BaseInputConnection(inputView, true) {
        override fun getEditable(): Editable = inputView.editableText
    }

    /** この欄に書いた文字（入力中の文字も含む）。空なら、アプリの入力欄の文字が対象になる */
    override val ownText: String get() = inputView.text.toString()

    private var target = ""
    private val actionRow = LinearLayout(context).apply {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
    }
    private val actionButtons = ArrayList<TextView>()
    private val actionDivider = View(context).apply {
        setBackgroundColor(theme.pressed)
        visibility = View.GONE
    }
    private var renderedActions: List<ExternalAction> = emptyList()
    private val statusView = TextView(context).apply {
        typeface = KeyboardFonts.regular(context)
        setTextColor(textColor)
        textSize = 15f * textScale
        setTextIsSelectable(true)
        setPadding(dp(4), dp(2), dp(4), dp(2))
    }
    private val progress = ProgressBar(context).apply {
        indeterminateTintList = ColorStateList.valueOf(accent)
        visibility = View.GONE
    }
    private val statusArea = FrameLayout(context).apply {
        visibility = View.GONE
        addView(
            ScrollView(context).apply {
                isFillViewport = true
                addView(statusView)
            },
            FrameLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT),
        )
        addView(
            progress,
            FrameLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.CENTER),
        )
    }
    private val executeButton = button("実行", primary = true, size = 16f).apply {
        setOnClickListener { onExecute() }
    }
    private val closeButton = button("✕", size = 18f).apply {
        contentDescription = "閉じる"
        setOnClickListener { onClose() }
    }
    private var loading = false

    init {
        orientation = VERTICAL
        background = theme.paper(context)
        setPadding(dp(12), dp(8), dp(12), dp(8))
        addView(header(), LayoutParams(LayoutParams.MATCH_PARENT, dp(40)))
        // プレビューは入力欄の上に出す。下に足すと「実行」の位置が動いて押しにくくなる
        addView(statusArea, LayoutParams(LayoutParams.MATCH_PARENT, dp(72)).apply { topMargin = dp(4) })
        addView(inputRow(), LayoutParams(LayoutParams.MATCH_PARENT, dp(44)).apply { topMargin = dp(6) })
        addView(actionBar(), LayoutParams(LayoutParams.MATCH_PARENT, dp(44)).apply { topMargin = dp(4) })
        renderActions(emptyList())
    }

    fun open(target: String) {
        loading = false
        statusArea.visibility = View.GONE
        progress.visibility = View.GONE
        inputView.setText("")
        setEditing(false)
        setTarget(target)
        visibility = View.VISIBLE
        requestLayout()
    }

    /**
     * 操作の対象を知らせる（この欄に書いた文字があればそれ、なければアプリの入力欄の文字）。
     * この欄が空のときは、対象を薄く見せる
     */
    fun setTarget(target: String) {
        val value = target.trim()
        this.target = value
        updateHint()
        val actions = if (value.isEmpty()) emptyList() else ExternalActionDetector.detect(value)
        if (actions != renderedActions) {
            renderedActions = actions
            renderActions(actions)
        }
        updateEnabled()
    }

    /**
     * キーボードの入力先をこの欄にしているか。しているあいだは、欄を明るくして枠を太く濃くする
     * （青は「実行」などの操作の色なので使わない）
     */
    override fun setEditing(on: Boolean) {
        inputView.background = if (on) {
            rounded(Color.TRANSPARENT, 0f, stroke = true, strokeColor = textColor)
        } else {
            rounded(Color.TRANSPARENT, 0f, stroke = true)
        }
    }

    /** この欄の文字を置き換える（貼り付けなど）。カーソルは末尾 */
    fun setOwnText(text: String) {
        inputView.setText(text)
        inputView.setSelection(inputView.length())
    }

    private fun updateHint() {
        inputView.hint = when {
            inputView.length() > 0 -> ""
            target.isNotEmpty() -> target
            else -> "ここに入力"
        }
    }

    fun clearStatus() {
        loading = false
        statusArea.visibility = View.GONE
        progress.visibility = View.GONE
        updateEnabled()
        requestLayout()
    }

    fun showLoading(message: String) {
        loading = true
        statusView.text = message
        statusArea.visibility = View.VISIBLE
        progress.visibility = View.VISIBLE
        updateEnabled()
        requestLayout()
    }

    fun showPreview(message: String) {
        loading = false
        statusView.text = message
        statusArea.visibility = View.VISIBLE
        progress.visibility = View.GONE
        updateEnabled()
        requestLayout()
    }

    fun showStatus(message: String) {
        loading = false
        statusView.text = message
        statusArea.visibility = View.VISIBLE
        progress.visibility = View.GONE
        updateEnabled()
        requestLayout()
    }

    fun showError(message: String) = showStatus(message)

    private fun header(): View = LinearLayout(context).apply {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        addView(
            TextView(context).apply {
                typeface = KeyboardFonts.regular(context)
                text = "エージェント"
                setTextColor(textColor)
                textSize = 16f * textScale
                setTypeface(typeface, Typeface.BOLD)
            },
            LayoutParams(0, LayoutParams.MATCH_PARENT, 1f),
        )
        addView(closeButton, LayoutParams(dp(40), dp(40)))
    }

    private fun inputRow(): View = LinearLayout(context).apply {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        addView(inputView, LayoutParams(0, LayoutParams.MATCH_PARENT, 1f).apply { marginEnd = dp(8) })
        addView(executeButton, LayoutParams(dp(64), LayoutParams.MATCH_PARENT))
    }

    /**
     * 「貼り付け」は左に固定し、そのあとの操作（URLを開く・翻訳など）だけを横にスライドさせる。
     * 「貼り付け」は対象を入れる操作で、ほかの（対象を使う）操作とは別物なので、枠線だけの見た目にして区切る
     */
    private fun actionBar(): View = LinearLayout(context).apply {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        val paste = chip("貼り付け").apply {
            setTextColor(accent)
            background = pressable(Color.TRANSPARENT, accent)
            setOnClickListener { onPaste() }
        }
        actionButtons += paste
        addView(paste, LayoutParams(LayoutParams.WRAP_CONTENT, dp(36)).apply { marginEnd = dp(8) })
        addView(actionDivider, LayoutParams(dp(1), dp(24)).apply { marginEnd = dp(8) })
        addView(HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            isVerticalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            addView(actionRow)
        }, LayoutParams(0, LayoutParams.MATCH_PARENT, 1f))
    }

    private fun renderActions(actions: List<ExternalAction>) {
        actionRow.removeAllViews()
        // 先頭の「貼り付け」は固定なので残す
        while (actionButtons.size > 1) actionButtons.removeAt(actionButtons.lastIndex)
        actionDivider.visibility = if (actions.isEmpty()) View.GONE else View.VISIBLE
        for (action in actions) {
            addActionChip(action.label) { onAction(action) }
        }
        updateEnabled()
    }

    private fun addActionChip(label: String, onClick: () -> Unit) {
        val view = chip(label).apply { setOnClickListener { onClick() } }
        actionRow.addView(view, LayoutParams(LayoutParams.WRAP_CONTENT, dp(36)).apply { marginEnd = dp(8) })
        actionButtons += view
    }

    private fun updateEnabled() {
        for (button in actionButtons) button.isEnabled = !loading
        val canExecute = !loading && target.isNotEmpty()
        executeButton.isEnabled = canExecute
        executeButton.alpha = if (canExecute) 1f else 0.4f
    }

    private fun chip(label: String): TextView = TextView(context).apply {
        typeface = KeyboardFonts.regular(context)
        text = label
        setTextColor(textColor)
        textSize = 14f * textScale
        gravity = Gravity.CENTER
        textAlignment = View.TEXT_ALIGNMENT_CENTER
        includeFontPadding = false
        setPadding(dp(14), 0, dp(14), 0)
        background = pressable(Color.TRANSPARENT, theme.strongLine)
        isClickable = true
        isFocusable = true
    }

    private fun button(label: String, primary: Boolean = false, size: Float = 14f): TextView = TextView(context).apply {
        typeface = KeyboardFonts.regular(context)
        text = label
        setTextColor(if (primary) accent else textColor)
        textSize = size * textScale
        gravity = Gravity.CENTER
        textAlignment = View.TEXT_ALIGNMENT_CENTER
        includeFontPadding = false
        // 塗らずに線で囲む。「実行」だけ差し色の線にする
        background = ripple(if (primary) accent else theme.strongLine)
        isClickable = true
        isFocusable = true
    }

    /** 四角い面。線は細く（入力先にしている欄や押しているボタンなど、文字の色の線は少し太く） */
    private fun rounded(color: Int, radius: Float, stroke: Boolean = false, strokeColor: Int? = null): GradientDrawable =
        GradientDrawable().apply {
            cornerRadius = radius
            setColor(color)
            if (stroke) setStroke(if (strokeColor == textColor) dp(1).coerceAtLeast(2) else line, strokeColor ?: theme.strongLine)
        }

    private val line get() = theme.lineWidth(context).toInt().coerceAtLeast(1)

    /**
     * 操作ボタン（検索・翻訳・貼り付けなど）の背景。押しているあいだは、選んでいる入力欄と同じように
     * 明るくして枠を太く濃くする（枠の色が決まっているボタンは、その色のまま太くする）
     */
    private fun pressable(color: Int, strokeColor: Int?): StateListDrawable {
        val radius = 0f
        return StateListDrawable().apply {
            addState(
                intArrayOf(android.R.attr.state_pressed),
                rounded(theme.pressed, radius, stroke = true, strokeColor = textColor),
            )
            addState(
                intArrayOf(),
                if (strokeColor != null) rounded(color, radius, stroke = true, strokeColor = strokeColor) else rounded(color, radius),
            )
        }
    }

    private fun ripple(strokeColor: Int): RippleDrawable {
        val bg = GradientDrawable().apply {
            setColor(Color.TRANSPARENT)
            setStroke(line, strokeColor)
        }
        return RippleDrawable(ColorStateList.valueOf(theme.pressed), bg, null)
    }

    private fun dp(v: Int): Int = (v * d * sizeScale).toInt()
}
