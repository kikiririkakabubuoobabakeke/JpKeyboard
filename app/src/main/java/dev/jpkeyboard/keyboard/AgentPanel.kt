package dev.jpkeyboard.keyboard

import android.annotation.SuppressLint
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.View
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
 */
@SuppressLint("ViewConstructor")
class AgentPanel(
    context: Context,
    private val onAction: (ExternalAction) -> Unit,
    private val onExecute: () -> Unit,
    private val onPaste: () -> Unit,
    private val onClose: () -> Unit,
) : LinearLayout(context) {

    private val d = resources.displayMetrics.density
    private val textColor = context.getColor(R.color.key_text)
    private val hintColor = context.getColor(R.color.key_hint)
    private val accent = context.getColor(R.color.key_enter)
    private val funcBg = context.getColor(R.color.func_key_bg)

    private val inputView = TextView(context).apply {
        setTextColor(textColor)
        setHintTextColor(hintColor)
        textSize = 14f
        maxLines = 2
        ellipsize = TextUtils.TruncateAt.END
        gravity = Gravity.CENTER_VERTICAL or Gravity.START
        setPadding(dp(12), 0, dp(12), 0)
        background = rounded(funcBg, dp(12).toFloat(), stroke = true)
        isFocusable = false
        isClickable = false
    }
    private val actionRow = LinearLayout(context).apply {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
    }
    private val actionButtons = ArrayList<TextView>()
    private var renderedActions: List<ExternalAction> = emptyList()
    private val statusView = TextView(context).apply {
        setTextColor(textColor)
        textSize = 15f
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
        setBackgroundColor(context.getColor(R.color.keyboard_bg))
        setPadding(dp(12), dp(8), dp(12), dp(8))
        addView(header(), LayoutParams(LayoutParams.MATCH_PARENT, dp(40)))
        // プレビューは入力欄の上に出す。下に足すと「実行」の位置が動いて押しにくくなる
        addView(statusArea, LayoutParams(LayoutParams.MATCH_PARENT, dp(72)).apply { topMargin = dp(4) })
        addView(inputRow(), LayoutParams(LayoutParams.MATCH_PARENT, dp(44)).apply { topMargin = dp(6) })
        addView(actionScroll(), LayoutParams(LayoutParams.MATCH_PARENT, dp(44)).apply { topMargin = dp(4) })
        renderActions(emptyList())
    }

    fun open(target: String) {
        loading = false
        statusArea.visibility = View.GONE
        progress.visibility = View.GONE
        setTarget(target)
        visibility = View.VISIBLE
        requestLayout()
    }

    fun setTarget(target: String) {
        val value = target.trim()
        inputView.text = value
        inputView.hint = if (value.isEmpty()) "キーボードで入力、または「貼り付け」" else ""
        val actions = if (value.isEmpty()) emptyList() else ExternalActionDetector.detect(value)
        if (actions != renderedActions) {
            renderedActions = actions
            renderActions(actions)
        }
        updateEnabled()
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
                text = "エージェント"
                setTextColor(textColor)
                textSize = 16f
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

    private fun actionScroll(): View = HorizontalScrollView(context).apply {
        isHorizontalScrollBarEnabled = false
        isVerticalScrollBarEnabled = false
        overScrollMode = View.OVER_SCROLL_NEVER
        addView(actionRow)
    }

    private fun renderActions(actions: List<ExternalAction>) {
        actionRow.removeAllViews()
        actionButtons.clear()
        addActionChip("貼り付け") { onPaste() }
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
        val canExecute = !loading && inputView.text.isNotEmpty()
        executeButton.isEnabled = canExecute
        executeButton.alpha = if (canExecute) 1f else 0.4f
    }

    private fun chip(label: String): TextView = TextView(context).apply {
        text = label
        setTextColor(textColor)
        textSize = 14f
        gravity = Gravity.CENTER
        textAlignment = View.TEXT_ALIGNMENT_CENTER
        includeFontPadding = false
        setPadding(dp(14), 0, dp(14), 0)
        background = ripple(funcBg, dp(18).toFloat())
        isClickable = true
        isFocusable = true
    }

    private fun button(label: String, primary: Boolean = false, size: Float = 14f): TextView = TextView(context).apply {
        text = label
        setTextColor(if (primary) context.getColor(R.color.key_enter_text) else textColor)
        textSize = size
        gravity = Gravity.CENTER
        textAlignment = View.TEXT_ALIGNMENT_CENTER
        includeFontPadding = false
        background = ripple(if (primary) accent else funcBg, dp(18).toFloat())
        isClickable = true
        isFocusable = true
    }

    private fun rounded(color: Int, radius: Float, stroke: Boolean = false): GradientDrawable =
        GradientDrawable().apply {
            cornerRadius = radius
            setColor(color)
            if (stroke) setStroke(dp(1), context.getColor(R.color.key_pressed))
        }

    private fun ripple(color: Int, radius: Float): RippleDrawable {
        val bg = GradientDrawable().apply {
            cornerRadius = radius
            setColor(color)
        }
        return RippleDrawable(ColorStateList.valueOf(context.getColor(R.color.key_pressed)), bg, null)
    }

    private fun dp(v: Int): Int = (v * d).toInt()
}
