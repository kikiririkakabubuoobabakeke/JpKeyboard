package dev.jpkeyboard.settings

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.content.ContextCompat
import com.google.android.material.card.MaterialCardView
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.slider.Slider

/**
 * モダンな Material 3 カード型の設定画面をコードから組み立てるための UI ビルダ。
 * テーマ属性（Dynamic Colors / ダークモード対応）から色を解決し、統一感のあるカード・行・スイッチ・スライダーを提供する。
 */
internal object SettingsUi {

    fun dp(ctx: Context, v: Float): Int = (v * ctx.resources.displayMetrics.density).toInt()

    fun attrColor(ctx: Context, attr: Int, fallback: Int = Color.GRAY): Int {
        val tv = TypedValue()
        return if (ctx.theme.resolveAttribute(attr, tv, true)) {
            if (tv.resourceId != 0) ContextCompat.getColor(ctx, tv.resourceId) else tv.data
        } else fallback
    }

    fun colorPrimary(ctx: Context) = attrColor(ctx, androidx.appcompat.R.attr.colorPrimary, 0xFF2F6FE0.toInt())
    fun colorOnPrimary(ctx: Context) = attrColor(ctx, com.google.android.material.R.attr.colorOnPrimary, Color.WHITE)
    fun colorPrimaryContainer(ctx: Context) = attrColor(ctx, com.google.android.material.R.attr.colorPrimaryContainer, 0xFFD8E2FF.toInt())
    fun colorOnPrimaryContainer(ctx: Context) = attrColor(ctx, com.google.android.material.R.attr.colorOnPrimaryContainer, 0xFF001A41.toInt())
    fun colorSurface(ctx: Context) = attrColor(ctx, com.google.android.material.R.attr.colorSurface, Color.WHITE)
    fun colorSurfaceContainer(ctx: Context) = attrColor(ctx, com.google.android.material.R.attr.colorSurfaceContainerLow, colorSurfaceVariant(ctx))
    fun colorSurfaceVariant(ctx: Context) = attrColor(ctx, com.google.android.material.R.attr.colorSurfaceVariant, 0xFFE1E2EC.toInt())
    fun colorOnSurface(ctx: Context) = attrColor(ctx, com.google.android.material.R.attr.colorOnSurface, 0xFF1B1C1E.toInt())
    fun colorOnSurfaceVariant(ctx: Context) = attrColor(ctx, com.google.android.material.R.attr.colorOnSurfaceVariant, 0xFF44474F.toInt())
    fun colorOutlineVariant(ctx: Context) = attrColor(ctx, com.google.android.material.R.attr.colorOutlineVariant, 0x22808080)

    /** 画面全体のスクロールコンテナ */
    fun pageScroll(ctx: Context, init: LinearLayout.() -> Unit): ScrollView {
        val content = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            val hPad = dp(ctx, 16f)
            setPadding(hPad, dp(ctx, 8f), hPad, dp(ctx, 32f))
            clipToPadding = false
            init()
        }
        return ScrollView(ctx).apply {
            isFillViewport = true
            overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
            addView(content, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
    }

    /** セクションの見出し */
    fun sectionHeader(ctx: Context, title: String): TextView = TextView(ctx).apply {
        text = title
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
        setTextColor(colorPrimary(ctx))
        setTypeface(typeface, Typeface.BOLD)
        setPadding(dp(ctx, 8f), dp(ctx, 18f), dp(ctx, 8f), dp(ctx, 6f))
    }

    /** 角丸カード（中に複数の行を並べる） */
    fun card(ctx: Context, strokeColor: Int? = null, bgColor: Int? = null, init: LinearLayout.() -> Unit): MaterialCardView {
        val inner = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            init()
        }
        return MaterialCardView(ctx).apply {
            // 大きめの角丸で、枠線なしの柔らかい面にする（LiConve の雰囲気）。枠の色を指定したときだけ線を引く
            radius = dp(ctx, 28f).toFloat()
            cardElevation = 0f
            setCardBackgroundColor(bgColor ?: colorSurfaceContainer(ctx))
            strokeWidth = if (strokeColor != null) dp(ctx, 1f) else 0
            if (strokeColor != null) setStrokeColor(strokeColor)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply {
                topMargin = dp(ctx, 6f)
                bottomMargin = dp(ctx, 6f)
            }
            addView(inner, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
    }

    /** カード内の区切り線 */
    fun divider(ctx: Context): View = View(ctx).apply {
        setBackgroundColor(colorOutlineVariant(ctx))
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(ctx, 1f)).apply {
            marginStart = dp(ctx, 16f)
            marginEnd = dp(ctx, 16f)
        }
    }

    /** アイコン付きの丸背景 */
    fun iconBadge(ctx: Context, iconRes: Int, tint: Int = colorPrimary(ctx), bg: Int = colorPrimaryContainer(ctx)): View {
        val size = dp(ctx, 42f)
        val pad = dp(ctx, 10f)
        return ImageView(ctx).apply {
            setImageResource(iconRes)
            imageTintList = ColorStateList.valueOf(tint)
            setPadding(pad, pad, pad, pad)
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(bg)
            }
            layoutParams = LinearLayout.LayoutParams(size, size).apply {
                marginEnd = dp(ctx, 14f)
            }
        }
    }

    /** ステータスバッジ（「有効」「設定済み」などのピル型ラベル） */
    fun statusBadge(ctx: Context, label: String, active: Boolean): TextView = TextView(ctx).apply {
        text = label
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
        setTypeface(typeface, Typeface.BOLD)
        val fg = if (active) colorOnPrimaryContainer(ctx) else colorOnSurfaceVariant(ctx)
        val bg = if (active) colorPrimaryContainer(ctx) else colorSurfaceVariant(ctx)
        setTextColor(fg)
        setPadding(dp(ctx, 10f), dp(ctx, 4f), dp(ctx, 10f), dp(ctx, 4f))
        background = GradientDrawable().apply {
            cornerRadius = dp(ctx, 99f).toFloat()
            setColor(bg)
        }
    }

    /** タップ可能な基本行（アイコン任意・タイトル・サマリー・末尾ウィジェット） */
    class RowHandles(val root: LinearLayout, val titleView: TextView, val summaryView: TextView, val trailingContainer: LinearLayout)

    fun actionRow(
        ctx: Context,
        title: String,
        summary: String? = null,
        iconRes: Int? = null,
        showChevron: Boolean = false,
        onClick: (() -> Unit)? = null,
    ): RowHandles {
        val titleView = TextView(ctx).apply {
            text = title
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            setTextColor(colorOnSurface(ctx))
            setTypeface(typeface, Typeface.BOLD)
        }
        val summaryView = TextView(ctx).apply {
            text = summary.orEmpty()
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTextColor(colorOnSurfaceVariant(ctx))
            // null なら説明の行を出さない。空文字なら、あとで状態（許可済みなど）を入れる行として出しておく
            visibility = if (summary == null) View.GONE else View.VISIBLE
            setPadding(0, dp(ctx, 2f), 0, 0)
        }
        val textCol = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            addView(titleView)
            addView(summaryView)
        }
        val trailing = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        if (showChevron) {
            trailing.addView(ImageView(ctx).apply {
                setImageResource(dev.jpkeyboard.R.drawable.ic_chevron_right)
                imageTintList = ColorStateList.valueOf(colorOnSurfaceVariant(ctx))
                layoutParams = LinearLayout.LayoutParams(dp(ctx, 20f), dp(ctx, 20f)).apply {
                    marginStart = dp(ctx, 6f)
                }
            })
        }
        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            val h = dp(ctx, 16f)
            val v = dp(ctx, 14f)
            setPadding(h, v, h, v)
            if (iconRes != null) addView(iconBadge(ctx, iconRes))
            addView(textCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(trailing, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginStart = dp(ctx, 8f)
            })
            if (onClick != null) {
                isClickable = true
                isFocusable = true
                background = rippleDrawable(ctx)
                setOnClickListener { onClick() }
            }
        }
        return RowHandles(root, titleView, summaryView, trailing)
    }

    /** スイッチ付きの行 */
    class SwitchRowHandles(val root: LinearLayout, val switch: MaterialSwitch, val summaryView: TextView) {
        fun setEnabledState(enabled: Boolean) {
            root.isEnabled = enabled
            switch.isEnabled = enabled
            root.alpha = if (enabled) 1f else 0.45f
        }
    }

    fun switchRow(
        ctx: Context,
        title: String,
        summary: String? = null,
        checked: Boolean,
        onChanged: (Boolean) -> Unit,
    ): SwitchRowHandles {
        val sw = MaterialSwitch(ctx).apply {
            isChecked = checked
            isClickable = false
            isFocusable = false
        }
        val handles = actionRow(ctx, title, summary) {
            if (!sw.isEnabled) return@actionRow
            val next = !sw.isChecked
            sw.isChecked = next
            onChanged(next)
        }
        handles.trailingContainer.addView(sw)
        return SwitchRowHandles(handles.root, sw, handles.summaryView)
    }

    /** スライダー付きの行（現在値のバッジ表示付き） */
    class SliderRowHandles(val root: LinearLayout, val slider: Slider, val valueView: TextView) {
        fun setValue(v: Int, unit: String) {
            slider.value = snap(v.toFloat(), slider.valueFrom, slider.valueTo, slider.stepSize)
            valueView.text = "$v$unit"
        }
    }

    /** Slider に入れられる値（valueFrom から stepSize の倍数で、範囲内）にする */
    private fun snap(v: Float, from: Float, to: Float, step: Float): Float {
        val maxSteps = ((to - from) / step).toInt()
        val steps = Math.round((v.coerceIn(from, to) - from) / step).coerceIn(0, maxSteps)
        return from + steps * step
    }

    fun sliderRow(
        ctx: Context,
        title: String,
        summary: String? = null,
        value: Int,
        min: Int,
        max: Int,
        step: Int = 1,
        unit: String = "",
        onChanged: (Int) -> Unit,
    ): SliderRowHandles {
        val titleView = TextView(ctx).apply {
            text = title
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setTextColor(colorOnSurface(ctx))
            setTypeface(typeface, Typeface.BOLD)
        }
        val valueView = TextView(ctx).apply {
            text = "$value$unit"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(colorPrimary(ctx))
            setPadding(dp(ctx, 10f), dp(ctx, 3f), dp(ctx, 10f), dp(ctx, 3f))
            background = GradientDrawable().apply {
                cornerRadius = dp(ctx, 99f).toFloat()
                setColor(colorPrimaryContainer(ctx))
            }
        }
        val header = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(titleView, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(valueView)
        }
        val summaryView = TextView(ctx).apply {
            text = summary.orEmpty()
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            setTextColor(colorOnSurfaceVariant(ctx))
            visibility = if (summary.isNullOrEmpty()) View.GONE else View.VISIBLE
            setPadding(0, dp(ctx, 2f), 0, 0)
        }
        val slider = Slider(ctx).apply {
            valueFrom = min.toFloat()
            valueTo = max.toFloat()
            stepSize = if (step > 1) step.toFloat() else 1f
            // 前の設定画面（SeekBar）で保存した値は刻みに合っていないことがある（文字の大きさ 103% など）。
            // Slider は刻みに合わない値を入れると落ちるので、いちばん近い刻みに合わせる
            this.value = snap(value.toFloat(), valueFrom, valueTo, stepSize)
            valueView.text = "${this.value.toInt()}$unit"
            addOnChangeListener { _, fl, fromUser ->
                val v = fl.toInt()
                valueView.text = "$v$unit"
                if (fromUser) onChanged(v)
            }
        }
        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            val h = dp(ctx, 16f)
            setPadding(h, dp(ctx, 14f), h, dp(ctx, 8f))
            addView(header)
            addView(summaryView)
            addView(slider, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        return SliderRowHandles(root, slider, valueView)
    }

    fun rippleDrawable(ctx: Context, cornerDp: Float = 0f): RippleDrawable {
        val mask = GradientDrawable().apply {
            setColor(Color.WHITE)
            if (cornerDp > 0f) cornerRadius = dp(ctx, cornerDp).toFloat()
        }
        return RippleDrawable(ColorStateList.valueOf(colorOutlineVariant(ctx)), null, mask)
    }
}
