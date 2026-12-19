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
import com.google.android.material.slider.LabelFormatter
import com.google.android.material.slider.Slider

/**
 * 設定画面をコードから組み立てるための UI ビルダ。
 * カード（塗った面）は使わず、紙のような地の上に細い線で区切りを引く、平らでモノトーンの見た目にする。
 * 色はテーマ属性（ダークモード対応）から取る。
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
    fun colorOutline(ctx: Context) = attrColor(ctx, com.google.android.material.R.attr.colorOutline, 0x55808080)

    /** 細い線の太さ（0.7dp。1画素より細くはしない） */
    fun hairline(ctx: Context): Int = (0.7f * ctx.resources.displayMetrics.density).toInt().coerceAtLeast(1)

    /** 上と下に細い線を引くだけの背景（項目のまとまりの区切り） */
    private class RuleDrawable(private val color: Int, private val width: Int) : android.graphics.drawable.Drawable() {
        private val paint = android.graphics.Paint().apply { this.color = this@RuleDrawable.color }
        override fun draw(canvas: android.graphics.Canvas) {
            val b = bounds
            canvas.drawRect(b.left.toFloat(), b.top.toFloat(), b.right.toFloat(), (b.top + width).toFloat(), paint)
            canvas.drawRect(b.left.toFloat(), (b.bottom - width).toFloat(), b.right.toFloat(), b.bottom.toFloat(), paint)
        }
        override fun setAlpha(alpha: Int) { paint.alpha = alpha }
        override fun setColorFilter(colorFilter: android.graphics.ColorFilter?) { paint.colorFilter = colorFilter }
        @Deprecated("Deprecated in Java")
        override fun getOpacity() = android.graphics.PixelFormat.TRANSLUCENT
    }

    /** 画面全体のスクロールコンテナ */
    /**
     * 画面全体のスクロールコンテナ。home は最初の画面（まとまりの上に小さな見出しを自分で置く）。
     * ほかの画面は、最初のまとまりが最初の画面の最初のまとまりと同じ高さから始まるよう、上を空ける
     */
    fun pageScroll(ctx: Context, centered: Boolean = false, home: Boolean = false, init: LinearLayout.() -> Unit): ScrollView {
        val content = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            // centered なら、中身が画面より短いときに上下の真ん中に置く（最初の画面）
            if (centered) gravity = Gravity.CENTER_VERTICAL
            val hPad = dp(ctx, 16f)
            // 見出しの帯とのあいだに線は引かないので、上は詰めて、見出しと中身をひとまとまりに見せる
            setPadding(hPad, 0, hPad, dp(ctx, 32f))
            clipToPadding = false
            init()
            // いちばん上が区分の見出しなら、その上の空きも小さくする（題名のすぐ下に来るので）
            (getChildAt(0) as? TextView)?.let { it.setPadding(it.paddingLeft, dp(ctx, 6f), it.paddingRight, it.paddingBottom) }
            // いちばん上がまとまりなら、最初の画面の最初のまとまりより行の半分ほど上から始める
            if (!home && getChildAt(0) is MaterialCardView) {
                (getChildAt(0).layoutParams as LinearLayout.LayoutParams).topMargin = dp(ctx, 12f)
            }
        }
        return ScrollView(ctx).apply {
            isFillViewport = true
            // 開いたときに、下のほうの押せる行が選ばれて、そこまで送られてしまわないようにする
            isFocusableInTouchMode = true
            descendantFocusability = ViewGroup.FOCUS_BEFORE_DESCENDANTS
            overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
            addView(content, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
    }

    /** セクションの見出し。小さく薄い字で、字間を少し空ける */
    fun sectionHeader(ctx: Context, title: String): TextView = TextView(ctx).apply {
        text = title
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        setTextColor(colorOnSurfaceVariant(ctx))
        letterSpacing = 0.08f
        setPadding(0, dp(ctx, 12f), 0, dp(ctx, 4f))
    }

    /** まとまりの角の丸み */
    const val CARD_RADIUS_DP = 24f

    /** 2段目からの画面の、まとまりどうしの間（dp） */
    const val CARD_GAP_DP = 36f

    /**
     * 項目のまとまり（中に複数の行を並べる）。影や線は付けず、地より少し明るい面を角の大きく丸い形で敷く。
     * 枠の色を指定したときは、細い線でも囲む
     */
    fun card(ctx: Context, strokeColor: Int? = null, bgColor: Int? = null, init: LinearLayout.() -> Unit): MaterialCardView {
        val inner = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(ctx, 4f), 0, dp(ctx, 4f))
            init()
        }
        return MaterialCardView(ctx).apply {
            radius = dp(ctx, CARD_RADIUS_DP).toFloat()
            cardElevation = 0f
            setCardBackgroundColor(bgColor ?: colorSurfaceContainer(ctx))
            strokeWidth = if (strokeColor != null) hairline(ctx) else 0
            if (strokeColor != null) setStrokeColor(strokeColor)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply {
                // まとまりどうしの間（上下で合わせて 36dp）。最初の画面の間（見出しを含めて 44dp、行の高さ 56dp）を、
                // こちらの行の高さ（50dp ほど）に合わせて比で縮めた大きさ
                topMargin = dp(ctx, CARD_GAP_DP / 2)
                bottomMargin = dp(ctx, CARD_GAP_DP / 2)
            }
            addView(inner, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
    }

    /** まとまりの中の行の区切り線 */
    fun divider(ctx: Context): View = View(ctx).apply {
        setBackgroundColor(colorOutlineVariant(ctx))
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, hairline(ctx)).apply {
            marginStart = dp(ctx, 16f)
            marginEnd = dp(ctx, 16f)
        }
    }

    /** 行の先頭のアイコン。丸い地は付けず、線の絵だけを薄い色で出す */
    fun iconBadge(ctx: Context, iconRes: Int, tint: Int = colorOnSurface(ctx), sizeDp: Float = 36f): View {
        val size = dp(ctx, sizeDp)
        // 絵は枠の 5/9（36dp の枠なら 20dp）
        val pad = dp(ctx, sizeDp * 2f / 9f)
        return ImageView(ctx).apply {
            setImageResource(iconRes)
            imageTintList = ColorStateList.valueOf(tint)
            setPadding(pad, pad, pad, pad)
            layoutParams = LinearLayout.LayoutParams(size, size).apply {
                marginEnd = dp(ctx, 14f)
            }
        }
    }

    /** ステータスバッジ（「有効」「設定済み」などのラベル）。塗らずに細い線の四角で囲む */
    fun statusBadge(ctx: Context, label: String, active: Boolean): TextView = TextView(ctx).apply {
        text = label
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
        val fg = if (active) colorOnSurface(ctx) else colorOnSurfaceVariant(ctx)
        setTextColor(fg)
        setPadding(dp(ctx, 8f), dp(ctx, 3f), dp(ctx, 8f), dp(ctx, 3f))
        background = GradientDrawable().apply {
            setColor(Color.TRANSPARENT)
            setStroke(hairline(ctx), if (active) fg else colorOutline(ctx))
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
        /** 先頭のアイコンの枠の大きさ（dp） */
        iconSizeDp: Float = 36f,
        onClick: (() -> Unit)? = null,
    ): RowHandles {
        val titleView = TextView(ctx).apply {
            text = title
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            setTextColor(colorOnSurface(ctx))
            // 見出しも太字にせず、全体を薄く軽く見せる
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
            if (iconRes != null) addView(iconBadge(ctx, iconRes, sizeDp = iconSizeDp))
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
        shrinkSwitch(sw)
        centerSwitchOn(sw, if (summary == null) handles.titleView else null)
        fitSwitchRow(ctx, handles.root, summary != null)
        return SwitchRowHandles(handles.root, sw, handles.summaryView)
    }

    /**
     * スイッチのある行の上下の余白。スイッチは押しやすいよう 48dp の高さを取るので、ふつうの余白（上下 14dp）のままだと
     * スイッチのない行より背が高くなる。その分だけ余白を減らして、行の高さをほかの行とそろえる
     * （名前だけの行はおよそ 21dp の文字＋28dp、補足のある行はおよそ 40dp の文字＋28dp）
     */
    /** スイッチを少し小さく見せる（押せる範囲は行全体なので、見た目だけ縮める） */
    fun shrinkSwitch(sw: View) {
        sw.scaleX = SWITCH_SCALE
        sw.scaleY = SWITCH_SCALE
        sw.pivotX = 0f
        (sw as? MaterialSwitch)?.let(::pillTrack)
    }

    /**
     * スイッチの溝を、端が完全な半円の形にする（標準の形は端の丸みが高さの半分より小さく、丸みと直線のつなぎ目が角張って見える）。
     * 色は溝の色合い（trackTintList・trackDecorationTintList）がそのまま付く
     */
    private fun pillTrack(sw: MaterialSwitch) {
        val ctx = sw.context
        fun pill(stroke: Boolean) = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(ctx, 16f).toFloat()
            setSize(dp(ctx, 52f), dp(ctx, 32f))
            if (stroke) {
                setColor(Color.TRANSPARENT)
                setStroke(dp(ctx, 2f), Color.WHITE)
            } else {
                setColor(Color.WHITE)
            }
        }
        sw.trackDrawable = pill(stroke = false)
        sw.trackDecorationDrawable = pill(stroke = true)
    }

    private const val SWITCH_SCALE = 0.8f

    /**
     * スイッチを、縮めた分だけ右に寄せ（ほかの行の右端の › とそろえる）、縦は文字の真ん中に合わせる。
     * フォントの上下の余白で文字の見た目の真ん中が行の真ん中からずれるので、名前だけの行は名前の文字の形の真ん中に合わせる
     */
    fun centerSwitchOn(sw: View, title: TextView?) {
        sw.addOnLayoutChangeListener { v, l, t, r, b, _, _, _, _ ->
            v.pivotX = (r - l).toFloat()
            val tv = title ?: return@addOnLayoutChangeListener
            v.post {
                val a = IntArray(2); val c = IntArray(2)
                tv.getLocationInWindow(a); v.getLocationInWindow(c)
                val bounds = android.graphics.Rect()
                val text = tv.text.toString().ifEmpty { "あ" }
                tv.paint.getTextBounds(text, 0, text.length, bounds)
                val glyphCenter = a[1] + tv.baseline + bounds.exactCenterY()
                // スイッチの絵（つまみの溝）は、スイッチの枠の真ん中に描かれるとは限らないので、溝の実際の真ん中に合わせる
                val track = (v as? com.google.android.material.materialswitch.MaterialSwitch)?.trackDrawable?.bounds
                val trackCenter = if (track != null && !track.isEmpty) track.exactCenterY() else (b - t) / 2f
                val top = c[1] - v.translationY
                val visual = top + v.pivotY + (trackCenter - v.pivotY) * v.scaleY
                v.translationY = glyphCenter - visual
            }
        }
    }

    fun fitSwitchRow(ctx: Context, row: View, hasSummary: Boolean) {
        val v = if (hasSummary) dp(ctx, 11f) else dp(ctx, 2f)
        row.setPadding(row.paddingLeft, v, row.paddingRight, v)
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
        /** true なら、指を離したときだけ onChanged を呼ぶ（動かしている途中は値の表示だけ変える） */
        onlyOnRelease: Boolean = false,
        onChanged: (Int) -> Unit,
    ): SliderRowHandles {
        val titleView = TextView(ctx).apply {
            text = title
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setTextColor(colorOnSurface(ctx))
            // 見出しも太字にせず、全体を薄く軽く見せる
        }
        val valueView = TextView(ctx).apply {
            text = "$value$unit"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTextColor(colorOnSurfaceVariant(ctx))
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
            // 太い帯と刻みの点はやめて、細い線と細い縦棒のつまみにする
            trackHeight = dp(ctx, 2f)
            isTickVisible = false
            thumbWidth = dp(ctx, 3f)
            thumbHeight = dp(ctx, 22f)
            thumbTrackGapSize = dp(ctx, 4f)
            trackActiveTintList = ColorStateList.valueOf(colorOnSurfaceVariant(ctx))
            trackInactiveTintList = ColorStateList.valueOf(colorOutline(ctx))
            thumbTintList = ColorStateList.valueOf(colorOnSurface(ctx))
            haloRadius = 0
            // 値は右上の valueView に常時出しているため、ドラッグ中に浮き出るツールチップは出さない
            labelBehavior = LabelFormatter.LABEL_GONE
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
                if (fromUser && !onlyOnRelease) onChanged(v)
            }
            if (onlyOnRelease) {
                addOnSliderTouchListener(object : Slider.OnSliderTouchListener {
                    override fun onStartTrackingTouch(slider: Slider) = Unit
                    override fun onStopTrackingTouch(slider: Slider) = onChanged(slider.value.toInt())
                })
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
        // 押したときに項目を暗くしない
        return RippleDrawable(ColorStateList.valueOf(Color.TRANSPARENT), null, mask)
    }

    /** page の右下に「＋」ボタンを重ねる（一覧に足す操作）。56dp の四角を地の色で塗り、細い線で囲む */
    fun withAddButton(ctx: Context, page: View, label: String, iconRes: Int? = null, onClick: () -> Unit): View {
        val add: View = if (iconRes != null) {
            ImageView(ctx).apply {
                setImageResource(iconRes)
                imageTintList = ColorStateList.valueOf(colorOnSurface(ctx))
                scaleType = ImageView.ScaleType.CENTER
            }
        } else {
            TextView(ctx).apply {
                text = "+"
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 26f)
                setTextColor(colorOnSurface(ctx))
                gravity = Gravity.CENTER
                includeFontPadding = false
            }
        }
        add.apply {
            contentDescription = label
            // まるい浮いたボタン。まとまりと同じ面に、ごく薄い線で縁を付ける
            background = RippleDrawable(
                ColorStateList.valueOf(colorOutlineVariant(ctx)),
                GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(colorSurfaceContainer(ctx))
                    setStroke(hairline(ctx), colorOutlineVariant(ctx))
                },
                null,
            )
            elevation = dp(ctx, 2f).toFloat()
            outlineProvider = android.view.ViewOutlineProvider.BACKGROUND
            setOnClickListener { onClick() }
        }
        return android.widget.FrameLayout(ctx).apply {
            addView(page, android.widget.FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            val size = dp(ctx, 56f)
            val margin = dp(ctx, 20f)
            addView(add, android.widget.FrameLayout.LayoutParams(size, size, Gravity.BOTTOM or Gravity.END).apply {
                setMargins(margin, margin, margin, margin)
            })
        }
    }
}
