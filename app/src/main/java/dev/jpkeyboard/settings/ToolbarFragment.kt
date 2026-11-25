package dev.jpkeyboard.settings

import android.content.Context
import android.content.res.ColorStateList
import android.os.Bundle
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.fragment.app.Fragment
import com.google.android.material.materialswitch.MaterialSwitch
import dev.jpkeyboard.R
import dev.jpkeyboard.keyboard.ToolbarButton

/**
 * ツールバー：候補バーに出すボタンを選び、並べ替える。出すボタンを上に並び順どおり、出さないボタンをその下に並べる。
 * 右の矢印で上下に動かし、スイッチで出す・出さないを切り替える
 */
class ToolbarFragment : Fragment() {

    private lateinit var prefs: Prefs
    private var shownBox: LinearLayout? = null
    private var hiddenBox: LinearLayout? = null

    /** 選べるボタン（メールのボタンは Gmail を有効にしたときに自動で出すので、ここには出さない） */
    private val selectable = ToolbarButton.entries.filter { it != ToolbarButton.MAIL_CODE }

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        val ctx = requireContext()
        prefs = Prefs(ctx)
        return SettingsUi.pageScroll(ctx) {
            addView(SettingsUi.sectionHeader(ctx, "出すボタン"))
            val shown = SettingsUi.card(ctx) {}
            shownBox = shown.getChildAt(0) as LinearLayout
            addView(shown)
            addView(SettingsUi.sectionHeader(ctx, "出さないボタン"))
            val hidden = SettingsUi.card(ctx) {}
            hiddenBox = hidden.getChildAt(0) as LinearLayout
            addView(hidden)
            addView(
                SettingsUi.card(ctx) {
                    addView(SettingsUi.actionRow(ctx, title = "初期値に戻す") {
                        prefs.toolbarButtons = ToolbarButton.DEFAULT
                        refresh()
                    }.root)
                },
            )
            refresh()
        }
    }

    private fun refresh() {
        val ctx = context ?: return
        val order = prefs.toolbarButtons.filter { it in selectable }
        val rest = selectable.filter { it !in order }
        shownBox?.let { box ->
            box.removeAllViews()
            if (order.isEmpty()) box.addView(emptyRow(ctx))
            order.forEachIndexed { i, b ->
                if (i > 0) box.addView(SettingsUi.divider(ctx))
                box.addView(row(ctx, b, shown = true, canUp = i > 0, canDown = i < order.size - 1, index = i))
            }
        }
        hiddenBox?.let { box ->
            box.removeAllViews()
            if (rest.isEmpty()) box.addView(emptyRow(ctx))
            rest.forEachIndexed { i, b ->
                if (i > 0) box.addView(SettingsUi.divider(ctx))
                box.addView(row(ctx, b, shown = false, canUp = false, canDown = false, index = i))
            }
        }
    }

    private fun emptyRow(ctx: Context) = TextView(ctx).apply {
        text = "なし"
        setTextColor(SettingsUi.colorOnSurfaceVariant(ctx))
        gravity = Gravity.CENTER
        val p = SettingsUi.dp(ctx, 16f)
        setPadding(p, p, p, p)
    }

    private fun row(ctx: Context, button: ToolbarButton, shown: Boolean, canUp: Boolean, canDown: Boolean, index: Int): View {
        val handles = SettingsUi.actionRow(ctx, title = button.label, iconRes = button.icon)
        if (shown) {
            handles.trailingContainer.addView(arrow(ctx, R.drawable.ic_chevron_left, 90f, "上へ", canUp) { move(index, -1) })
            handles.trailingContainer.addView(arrow(ctx, R.drawable.ic_chevron_left, -90f, "下へ", canDown) { move(index, 1) })
        }
        val sw = MaterialSwitch(ctx).apply {
            isChecked = shown
            setOnCheckedChangeListener { _, on ->
                val now = prefs.toolbarButtons.filter { it in selectable }
                prefs.toolbarButtons = if (on) now + button else now - button
                post { refresh() }
            }
        }
        handles.trailingContainer.addView(sw)
        return handles.root
    }

    private fun arrow(ctx: Context, icon: Int, rotation: Float, label: String, enabled: Boolean, onClick: () -> Unit) =
        ImageView(ctx).apply {
            setImageResource(icon)
            this.rotation = rotation
            imageTintList = ColorStateList.valueOf(SettingsUi.colorOnSurfaceVariant(ctx))
            contentDescription = label
            alpha = if (enabled) 1f else 0.25f
            isEnabled = enabled
            val p = SettingsUi.dp(ctx, 8f)
            setPadding(p, p, p, p)
            background = SettingsUi.rippleDrawable(ctx)
            setOnClickListener { onClick() }
            layoutParams = LinearLayout.LayoutParams(SettingsUi.dp(ctx, 40f), SettingsUi.dp(ctx, 40f))
        }

    /** 出すボタンの index 番目を、delta だけ動かす */
    private fun move(index: Int, delta: Int) {
        val list = prefs.toolbarButtons.filter { it in selectable }.toMutableList()
        val to = index + delta
        if (to !in list.indices) return
        list.add(to, list.removeAt(index))
        prefs.toolbarButtons = list
        refresh()
    }
}
