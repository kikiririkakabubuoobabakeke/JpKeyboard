package dev.jpkeyboard.keyboard

import android.annotation.SuppressLint
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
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

/**
 * 選択テキストを外部アプリへ渡すパネル。
 * 翻訳・地図・検索・電話・共有などの固定操作と、LFM3 が自然文を解釈する「コマンド」を出す。
 * 文章生成はしない。
 */
@SuppressLint("ViewConstructor")
class AgentPanel(
    context: Context,
    private val onAction: (ExternalAction) -> Unit,
    private val onCommand: () -> Unit,
    private val onExecute: () -> Unit,
    private val onClose: () -> Unit,
) : LinearLayout(context) {

    private val d = resources.displayMetrics.density
    private val textColor = context.getColor(R.color.key_text)
    private val hintColor = context.getColor(R.color.key_hint)
    private val accent = context.getColor(R.color.key_enter)
    private val funcBg = context.getColor(R.color.func_key_bg)

    private val targetView = TextView(context).apply {
        setTextColor(hintColor)
        textSize = 12f
        maxLines = 3
        ellipsize = android.text.TextUtils.TruncateAt.END
    }
    private val actionRow = LinearLayout(context).apply {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
    }
    private val statusView = TextView(context).apply {
        setTextColor(textColor)
        textSize = 16f
        setTextIsSelectable(true)
        setPadding(dp(4), dp(4), dp(4), dp(4))
    }
    private val progress = ProgressBar(context).apply {
        indeterminateTintList = ColorStateList.valueOf(accent)
        visibility = View.GONE
    }
    private val executeButton = button("実行", primary = true).apply {
        visibility = View.GONE
        setOnClickListener { onExecute() }
    }
    private val commandButton = button("コマンド").apply {
        setOnClickListener { onCommand() }
    }
    private val closeButton = button("閉じる").apply {
        setOnClickListener { onClose() }
    }

    init {
        orientation = VERTICAL
        setBackgroundColor(context.getColor(R.color.keyboard_bg))
        setPadding(dp(16), dp(10), dp(16), dp(10))
        addView(header(), LayoutParams(LayoutParams.MATCH_PARENT, dp(36)))
        addView(targetView, LayoutParams(LayoutParams.MATCH_PARENT, dp(44)))
        addView(actionScroll(), LayoutParams(LayoutParams.MATCH_PARENT, dp(46)))
        addView(body(), LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f))
        addView(footer(), LayoutParams(LayoutParams.MATCH_PARENT, dp(46)))
    }

    fun open(target: String, actions: List<ExternalAction>) {
        targetView.text = if (target.isBlank()) "対象の文章がありません" else "対象: " + target.replace('\n', ' ')
        actionRow.removeAllViews()
        for (action in actions) {
            actionRow.addView(
                chip(action.label).apply { setOnClickListener { onAction(action) } },
                LayoutParams(LayoutParams.WRAP_CONTENT, dp(36)).apply { marginEnd = dp(8) },
            )
        }
        statusView.text = if (actions.isEmpty()) {
            "文章を選択するか、入力してから開いてください"
        } else {
            "操作を選ぶか、自然文でコマンドを実行してください"
        }
        progress.visibility = View.GONE
        executeButton.visibility = View.GONE
        setActionsEnabled(true)
        visibility = View.VISIBLE
    }

    fun showLoading(message: String) {
        statusView.text = message
        progress.visibility = View.VISIBLE
        executeButton.visibility = View.GONE
        setActionsEnabled(false)
    }

    fun showPreview(message: String) {
        statusView.text = message
        progress.visibility = View.GONE
        executeButton.visibility = View.VISIBLE
        setActionsEnabled(true)
    }

    fun showStatus(message: String) {
        statusView.text = message
        progress.visibility = View.GONE
        executeButton.visibility = View.GONE
        setActionsEnabled(true)
    }

    fun showError(message: String) = showStatus(message)

    private fun header(): View = LinearLayout(context).apply {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        addView(
            TextView(context).apply {
                text = "外部アプリ"
                setTextColor(textColor)
                textSize = 16f
                setTypeface(typeface, Typeface.BOLD)
            },
            LayoutParams(0, LayoutParams.MATCH_PARENT, 1f),
        )
        addView(commandButton, LayoutParams(LayoutParams.WRAP_CONTENT, dp(34)).apply { marginEnd = dp(8) })
        addView(button("閉じる").apply { setOnClickListener { onClose() } }, LayoutParams(LayoutParams.WRAP_CONTENT, dp(34)))
    }

    private fun actionScroll(): View = HorizontalScrollView(context).apply {
        isHorizontalScrollBarEnabled = false
        addView(actionRow)
    }

    private fun body(): View = FrameLayout(context).apply {
        addView(
            ScrollView(context).apply { addView(statusView) },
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
        addView(executeButton, LayoutParams(0, dp(40), 1f).apply { marginEnd = dp(6) })
        addView(closeButton, LayoutParams(0, dp(40), 1f))
    }

    private fun setActionsEnabled(enabled: Boolean) {
        commandButton.isEnabled = enabled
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
