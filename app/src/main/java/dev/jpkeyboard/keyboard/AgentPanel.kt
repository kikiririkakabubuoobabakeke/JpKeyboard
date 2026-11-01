package dev.jpkeyboard.keyboard

import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.text.method.LinkMovementMethod
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import dev.jpkeyboard.R

/**
 * オンデバイス LFM3 のエージェント。キーボードの場所に重ねて出す。
 *
 * 対象の文章（選択範囲、またはカーソル前の文）を渡し、敬語・短く・返信案などの
 * 指示を選ぶと、結果をプレビューして置換・挿入・コピーできる。
 */
@SuppressLint("ViewConstructor")
class AgentPanel(
    context: Context,
    private val onAction: (instruction: String) -> Unit,
    private val onApply: (text: String, replace: Boolean) -> Unit,
    private val onClose: () -> Unit,
) : LinearLayout(context) {

    private val d = resources.displayMetrics.density
    private val textColor = context.getColor(R.color.key_text)
    private val hintColor = context.getColor(R.color.key_hint)
    private val accent = context.getColor(R.color.key_enter)
    private val funcBg = context.getColor(R.color.func_key_bg)

    private val actions = listOf(
        "敬語" to "敬語にしてください。",
        "短く" to "短くしてください。",
        "カジュアル" to "カジュアルな表現にしてください。",
        "返信案" to "返信案を作ってください。",
        "要約" to "要約してください。",
    )

    private var target = ""
    private var hasSelection = false
    private var result: String? = null

    private val targetView = TextView(context).apply {
        setTextColor(hintColor)
        textSize = 12f
        maxLines = 3
        ellipsize = android.text.TextUtils.TruncateAt.END
    }
    private val resultView = TextView(context).apply {
        setTextColor(textColor)
        textSize = 16f
        setTextIsSelectable(true)
        movementMethod = LinkMovementMethod.getInstance()
        setPadding(dp(4), dp(8), dp(4), dp(8))
    }
    private val progress = ProgressBar(context).apply {
        indeterminateTintList = ColorStateList.valueOf(accent)
        visibility = View.GONE
    }
    private val actionRow = LinearLayout(context).apply {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
    }

    private val replaceButton = button("置換", primary = true).apply {
        visibility = View.GONE
        setOnClickListener { applyResult(replace = true) }
    }
    private val insertButton = button("挿入").apply {
        setOnClickListener { applyResult(replace = false) }
    }
    private val copyButton = button("コピー").apply {
        setOnClickListener {
            val text = result ?: return@setOnClickListener
            context.getSystemService(ClipboardManager::class.java)
                .setPrimaryClip(ClipData.newPlainText("エージェント", text))
        }
    }
    private val closeButton = button("閉じる").apply {
        setOnClickListener { onClose() }
    }

    init {
        orientation = VERTICAL
        setBackgroundColor(context.getColor(R.color.keyboard_bg))
        setPadding(dp(16), dp(10), dp(16), dp(10))

        addView(header(), LayoutParams(LayoutParams.MATCH_PARENT, dp(36)))
        addView(actionScroll(), LayoutParams(LayoutParams.MATCH_PARENT, dp(46)))
        addView(targetView, LayoutParams(LayoutParams.MATCH_PARENT, dp(46)))
        addView(resultBody(), LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f))
        addView(footer(), LayoutParams(LayoutParams.MATCH_PARENT, dp(46)))
    }

    /** 開く。対象が空なら、その旨を出す */
    fun open(newTarget: String, newHasSelection: Boolean) {
        target = newTarget
        hasSelection = newHasSelection
        result = null
        targetView.text = if (target.isBlank()) "対象の文章がありません。文章を選択するか、入力してから開いてください。"
        else "対象: " + target.replace('\n', ' ')
        resultView.text = if (target.isBlank()) "" else "動作を選んでください"
        progress.visibility = View.GONE
        setActionsEnabled(target.isNotBlank())
        replaceButton.visibility = View.GONE
        insertButton.visibility = View.GONE
        copyButton.visibility = View.GONE
        visibility = View.VISIBLE
    }

    fun showLoading() {
        result = null
        progress.visibility = View.VISIBLE
        resultView.text = "生成中…"
        setActionsEnabled(false)
        replaceButton.visibility = View.GONE
        insertButton.visibility = View.GONE
        copyButton.visibility = View.GONE
    }

    fun showResult(text: String) {
        result = text
        progress.visibility = View.GONE
        resultView.text = text
        setActionsEnabled(true)
        replaceButton.visibility = if (hasSelection) View.VISIBLE else View.GONE
        insertButton.visibility = View.VISIBLE
        copyButton.visibility = View.VISIBLE
    }

    fun showError(message: String) {
        result = null
        progress.visibility = View.GONE
        resultView.text = message
        setActionsEnabled(true)
        replaceButton.visibility = View.GONE
        insertButton.visibility = View.GONE
        copyButton.visibility = View.GONE
    }

    private fun applyResult(replace: Boolean) {
        val text = result ?: return
        if (text.isBlank()) return
        onApply(text, replace && hasSelection)
    }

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
        addView(
            button("閉じる").apply { setOnClickListener { onClose() } },
            LayoutParams(LayoutParams.WRAP_CONTENT, dp(34)),
        )
    }

    private fun actionScroll(): View = HorizontalScrollView(context).apply {
        isHorizontalScrollBarEnabled = false
        addView(actionRow)
        actions.forEach { (label, instruction) ->
            actionRow.addView(
                chip(label).apply { setOnClickListener { onAction(instruction) } },
                LayoutParams(LayoutParams.WRAP_CONTENT, dp(36)).apply { marginEnd = dp(8) },
            )
        }
    }

    private fun resultBody(): View = FrameLayout(context).apply {
        addView(
            ScrollView(context).apply { addView(resultView) },
            FrameLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT),
        )
        addView(
            progress,
            FrameLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.CENTER),
        )
    }

    private fun footer(): View = LinearLayout(context).apply {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        addView(replaceButton, LayoutParams(0, dp(40), 1f).apply { marginEnd = dp(6) })
        addView(insertButton, LayoutParams(0, dp(40), 1f).apply { marginEnd = dp(6) })
        addView(copyButton, LayoutParams(0, dp(40), 1f).apply { marginEnd = dp(6) })
        addView(closeButton, LayoutParams(0, dp(40), 1f))
    }

    private fun setActionsEnabled(enabled: Boolean) {
        for (i in 0 until actionRow.childCount) actionRow.getChildAt(i).isEnabled = enabled
    }

    private fun chip(label: String): TextView = TextView(context).apply {
        text = label
        setTextColor(textColor)
        textSize = 14f
        gravity = Gravity.CENTER
        setPadding(dp(14), 0, dp(14), 0)
        background = ripple(funcBg, dp(18).toFloat())
    }

    private fun button(label: String, primary: Boolean = false): TextView = TextView(context).apply {
        text = label
        setTextColor(if (primary) context.getColor(R.color.key_enter_text) else textColor)
        textSize = 14f
        gravity = Gravity.CENTER
        background = ripple(if (primary) accent else funcBg, dp(8).toFloat())
        isClickable = true
        isFocusable = true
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
