package dev.jpkeyboard.settings

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.text.Editable
import android.text.InputFilter
import android.text.TextWatcher
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import androidx.fragment.app.Fragment
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import dev.jpkeyboard.R
import dev.jpkeyboard.keyboard.KeyboardPreview
import dev.jpkeyboard.keyboard.KeyboardTheme

/**
 * キーボードの色を選ぶ画面。色は RGB のつまみか「#RRGGBB」で決める。
 * 選んだ色は次にキーボードを出したときに反映される。ほかの設定の画面と同じ部品（[SettingsUi]）で作る
 */
class ThemeFragment : Fragment() {

    private class Slot(val key: String, val title: String, val summary: String, val default: (KeyboardTheme) -> Int)

    private class Preset(
        val name: String,
        val background: Int?,
        val key: Int?,
        val funcKey: Int?,
        val text: Int?,
        val accent: Int?,
        /** 何も選んでいない色を「システム既定」にする */
        val system: Boolean = false,
        val tint: Int? = null,
        val tintPercent: Int = 0,
        val barBackground: Int? = null,
        val barText: Int? = null,
        /** 使う人が作ったもの */
        val user: Boolean = false,
        /** 消せない（既定・システム既定） */
        val fixed: Boolean = false,
    )

    private val slots = listOf(
        Slot(Prefs.THEME_ACCENT, "差し色", "Enter キーや選んでいる候補の枠", { it.accent }),
        Slot(Prefs.THEME_BACKGROUND, "背景", "キーボードの地", { it.background }),
        Slot(Prefs.THEME_KEY, "キー", "文字キーの色", { it.key }),
        Slot(Prefs.THEME_FUNC_KEY, "機能キー", "削除・空白・切り替えなどのキー", { it.funcKey }),
        Slot(Prefs.THEME_TEXT, "文字", "キーや候補の文字。押したときの色や薄い文字もここから作る", { it.text }),
        Slot(Prefs.THEME_TINT, "全体の色合い", "背景とキーに混ぜる色。強さは下で決める", { it.accent }),
        Slot(Prefs.THEME_BAR_BACKGROUND, "候補バーの背景", "", { it.bar.background }),
        Slot(Prefs.THEME_BAR_TEXT, "候補バーの文字", "", { it.bar.text }),
    )

    private val presets = listOf(
        // 既定：モノトーン
        Preset("既定", null, null, null, null, null, fixed = true),
        // システム既定：以前の既定（青い差し色）。端末の表示に合わせる
        Preset("システム既定", null, null, null, null, null, system = true, fixed = true),
        // LiConve：白いキーと灰色の地に、灰青の文字と差し色
        Preset("雲", 0xFFE9EBEE.toInt(), 0xFFFFFFFF.toInt(), 0xFFD9DDE2.toInt(), 0xFF5B6673.toInt(), 0xFF94A0AE.toInt()),
        Preset("夜空", 0xFF121826.toInt(), 0xFF1E2638.toInt(), 0xFF161D2C.toInt(), 0xFFE6EAF2.toInt(), 0xFF7AA2F7.toInt()),
        Preset("墨", 0xFF1A1A1A.toInt(), 0xFF2B2B2B.toInt(), 0xFF222222.toInt(), 0xFFEDEDED.toInt(), 0xFFE0A030.toInt()),
        Preset("桜", 0xFFF6E9EC.toInt(), 0xFFFFFFFF.toInt(), 0xFFEBD5DA.toInt(), 0xFF3A2A2E.toInt(), 0xFFD9668A.toInt()),
        Preset("抹茶", 0xFFE6EDE0.toInt(), 0xFFFBFDF8.toInt(), 0xFFD3DEC9.toInt(), 0xFF26301F.toInt(), 0xFF5E8C4A.toInt()),
    )

    private lateinit var prefs: Prefs
    /** 色ごとの行（丸の見本と値を [refresh] で入れる） */
    private val colorRows = mutableMapOf<String, Pair<View, SettingsUi.RowHandles>>()
    private var tintSlider: SettingsUi.SliderRowHandles? = null
    /** 画面の上に固定して出すキーボードの見本 */
    private var preview: KeyboardPreview? = null
    private val prefsListener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, _ -> updatePreview() }

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        val ctx = requireContext()
        prefs = Prefs(ctx)
        val sample = KeyboardPreview(ctx, KeyboardTheme.load(ctx, prefs))
        preview = sample
        colorRows.clear()
        val list = SettingsUi.pageScroll(ctx) {
            addView(
                SettingsUi.card(ctx) {
                    addView(SettingsUi.actionRow(ctx, title = "色の組み合わせ", showChevron = true) { choosePreset() }.root)
                },
            )
            addView(
                SettingsUi.card(ctx) {
                    for (slot in slots) {
                        val row = SettingsUi.actionRow(ctx, title = slot.title, summary = "") { editColor(slot) }
                        // 先頭に、いまの色の丸を出す（ほかの画面のアイコンと同じ大きさ・間隔）
                        val dot = View(ctx).apply {
                            layoutParams = LinearLayout.LayoutParams(SettingsUi.dp(ctx, 36f), SettingsUi.dp(ctx, 36f)).apply {
                                marginEnd = SettingsUi.dp(ctx, 14f)
                            }
                        }
                        row.root.addView(dot, 0)
                        colorRows[slot.key] = dot to row
                        addView(row.root)
                        addView(SettingsUi.divider(ctx))
                    }
                    val tint = SettingsUi.sliderRow(
                        ctx, title = "色合いの強さ", value = prefs.themeTintPercent, min = 0, max = 60, step = 5, unit = "%",
                    ) { prefs.setTintPercent(it) }
                    tintSlider = tint
                    addView(tint.root)
                    addView(SettingsUi.divider(ctx))
                    addView(
                        SettingsUi.actionRow(ctx, title = "すべて既定に戻す") {
                            Prefs.THEME_COLOR_KEYS.forEach { prefs.setColor(it, null) }
                            prefs.setTintPercent(0)
                            prefs.themeSystemBase = false
                            tintSlider?.setValue(0, "%")
                            refresh()
                        }.root,
                    )
                },
            )
            // 右下の保存のボタンに一覧の終わりが隠れないよう、下に余白を足す
            addView(View(ctx), LinearLayout.LayoutParams(1, SettingsUi.dp(ctx, 72f)))
        }
        refresh()
        val page = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            addView(sample, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
            addView(list, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        }
        // 今の色を組み合わせに保存するのは、右下の浮いたボタンから
        return SettingsUi.withAddButton(ctx, page, "今の色を保存", R.drawable.ic_save) { saveAsPreset() }
    }

    override fun onResume() {
        super.onResume()
        requireContext().getSharedPreferences(Prefs.NAME, Context.MODE_PRIVATE).registerOnSharedPreferenceChangeListener(prefsListener)
        updatePreview()
    }

    override fun onPause() {
        requireContext().getSharedPreferences(Prefs.NAME, Context.MODE_PRIVATE).unregisterOnSharedPreferenceChangeListener(prefsListener)
        super.onPause()
    }

    override fun onDestroyView() {
        preview = null
        tintSlider = null
        colorRows.clear()
        super.onDestroyView()
    }

    private fun updatePreview() {
        val ctx = context ?: return
        preview?.theme = KeyboardTheme.load(ctx, prefs)
    }

    /** slot の色だけを color に変えたときの色 */
    private fun themeWith(slot: Slot, color: Int): KeyboardTheme {
        val c = prefs.themeColors
        val colors = when (slot.key) {
            Prefs.THEME_BACKGROUND -> c.copy(background = color)
            Prefs.THEME_KEY -> c.copy(key = color)
            Prefs.THEME_FUNC_KEY -> c.copy(funcKey = color)
            Prefs.THEME_TEXT -> c.copy(text = color)
            Prefs.THEME_ACCENT -> c.copy(accent = color)
            Prefs.THEME_BAR_BACKGROUND -> c.copy(barBackground = color)
            Prefs.THEME_BAR_TEXT -> c.copy(barText = color)
            else -> c.copy(tint = color)
        }
        // 色合いを試すときに強さが 0 だと見本が変わらないので、決定したときと同じ 20% で見せる
        val tint = if (slot.key == Prefs.THEME_TINT && prefs.themeTintPercent == 0) 20 else prefs.themeTintPercent
        return KeyboardTheme.load(requireContext(), colors, tint)
    }

    /** 各色の行に、いまの色の丸と値を出す */
    private fun refresh() {
        val ctx = context ?: return
        // 選んでいない色は、実際に使われている色（選んだ色から作った色を含む）を出す
        val defaults = KeyboardTheme.load(ctx, prefs)
        val custom = customColors()
        for (slot in slots) {
            val (dot, row) = colorRows[slot.key] ?: continue
            val chosen = custom[slot.key]
            val shown = chosen ?: slot.default(defaults)
            dot.background = swatch(ctx, shown)
            row.summaryView.text = if (chosen != null) {
                Prefs.formatColor(chosen)
            } else {
                if (slot.key == Prefs.THEME_TINT) "なし" else "既定 ${Prefs.formatColor(shown)}"
            }
        }
    }

    private fun customColors(): Map<String, Int?> {
        val c = prefs.themeColors
        return mapOf(
            Prefs.THEME_BACKGROUND to c.background,
            Prefs.THEME_KEY to c.key,
            Prefs.THEME_FUNC_KEY to c.funcKey,
            Prefs.THEME_TEXT to c.text,
            Prefs.THEME_ACCENT to c.accent,
            Prefs.THEME_TINT to c.tint,
            Prefs.THEME_BAR_BACKGROUND to c.barBackground,
            Prefs.THEME_BAR_TEXT to c.barText,
        )
    }

    /** 選べる組み合わせ：もとからあるもの（消したものを除く）と、使う人が作ったもの */
    private fun allPresets(): List<Preset> {
        val hidden = prefs.hiddenThemePresets
        val user = prefs.userThemePresets.map { o ->
            fun c(k: String) = if (o.has(k) && !o.isNull(k)) o.getInt(k) else null
            Preset(
                o.optString("name"), c("background"), c("key"), c("funcKey"), c("text"), c("accent"),
                tint = c("tint"), tintPercent = o.optInt("tintPercent", 0),
                barBackground = c("barBackground"), barText = c("barText"), user = true,
            )
        }
        return presets.filter { it.fixed || it.name !in hidden } + user
    }

    /** 組み合わせを選ぶ。長押しすると消す（既定とシステム既定は消せない） */
    private fun choosePreset() {
        val list = allPresets()
        val dialog = AppDialogBuilder(requireContext())
            .setTitle("色の組み合わせ")
            .setItems(list.map { it.name }.toTypedArray()) { _, which ->
                val p = list[which]
                prefs.setColor(Prefs.THEME_BACKGROUND, p.background)
                prefs.setColor(Prefs.THEME_KEY, p.key)
                prefs.setColor(Prefs.THEME_FUNC_KEY, p.funcKey)
                prefs.setColor(Prefs.THEME_TEXT, p.text)
                prefs.setColor(Prefs.THEME_ACCENT, p.accent)
                prefs.themeSystemBase = p.system
                prefs.setColor(Prefs.THEME_TINT, p.tint)
                prefs.setTintPercent(p.tintPercent)
                tintSlider?.setValue(p.tintPercent, "%")
                // 候補バーの色は、作った組み合わせなら保存した色、もとからあるものなら組み合わせに合わせる
                prefs.setColor(Prefs.THEME_BAR_BACKGROUND, p.barBackground)
                prefs.setColor(Prefs.THEME_BAR_TEXT, p.barText)
                refresh()
            }
            .setNegativeButton("キャンセル", null)
            .show()
        dialog.listView?.setOnItemLongClickListener { _, _, which, _ ->
            val p = list.getOrNull(which) ?: return@setOnItemLongClickListener false
            if (p.fixed) {
                android.widget.Toast.makeText(requireContext(), "この組み合わせは消せません", android.widget.Toast.LENGTH_SHORT).show()
            } else {
                confirmDeletePreset(p) {
                    dialog.dismiss()
                    choosePreset()
                }
            }
            true
        }
    }

    /** 組み合わせを1つ消す。消す前に確かめる */
    private fun confirmDeletePreset(p: Preset, onDeleted: () -> Unit) {
        AppDialogBuilder(requireContext())
            .setTitle("「${p.name}」を消しますか？")
            .setPositiveButton("消す") { _, _ ->
                prefs.userThemePresets = prefs.userThemePresets.filter { it.optString("name") != p.name }
                if (presets.any { it.name == p.name }) prefs.hiddenThemePresets = prefs.hiddenThemePresets + p.name
                onDeleted()
            }
            .setNegativeButton("キャンセル", null)
            .show()
    }

    /** 今の色を、名前を付けて組み合わせとして残す（同じ名前があれば上書き） */
    private fun saveAsPreset() {
        val ctx = requireContext()
        val field = android.widget.EditText(ctx).apply {
            hint = "名前"
            isSingleLine = true
        }
        val box = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            val pad = (20 * resources.displayMetrics.density).toInt()
            setPadding(pad, pad / 2, pad, 0)
            addView(field)
        }
        val dialog = AppDialogBuilder(ctx)
            .setTitle("今の色を組み合わせに保存")
            .setView(box)
            .setNegativeButton("キャンセル", null)
            .setPositiveButton("保存", null)
            .show()
        dialog.getButton(androidx.appcompat.app.AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val name = field.text.toString().trim()
            if (name.isEmpty()) return@setOnClickListener
            if (presets.any { it.fixed && it.name == name }) {
                android.widget.Toast.makeText(ctx, "この名前は使えません", android.widget.Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val c = prefs.themeColors
            val o = org.json.JSONObject().put("name", name)
            fun put(k: String, v: Int?) { if (v != null) o.put(k, v) }
            put("background", c.background); put("key", c.key); put("funcKey", c.funcKey); put("text", c.text)
            put("accent", c.accent); put("tint", c.tint); put("barBackground", c.barBackground); put("barText", c.barText)
            o.put("tintPercent", prefs.themeTintPercent)
            prefs.userThemePresets = prefs.userThemePresets.filter { it.optString("name") != name } + o
            // 同じ名前のもとからある組み合わせは、作ったもので置き換える
            if (presets.any { it.name == name }) prefs.hiddenThemePresets = prefs.hiddenThemePresets + name
            android.widget.Toast.makeText(ctx, "「$name」を保存しました", android.widget.Toast.LENGTH_SHORT).show()
            dialog.dismiss()
        }
    }

    /** RGB のつまみと「#RRGGBB」の欄で色を決めるダイアログ */
    private fun editColor(slot: Slot) {
        val ctx = requireContext()
        val d = ctx.resources.displayMetrics.density
        // 開いたときの色。「元に戻す」でここに戻す
        val original = customColors()[slot.key] ?: slot.default(KeyboardTheme.load(ctx, prefs))
        var color = original
        var updating = false

        // 決定する前の色で描いたキーボードの見本と、選んでいる色そのものの丸
        val sample = KeyboardPreview(ctx, themeWith(slot, color))
        val preview = View(ctx)
        val hex = EditText(ctx).apply {
            setSingleLine()
            filters = arrayOf(InputFilter.LengthFilter(7))
            gravity = Gravity.CENTER
        }
        val bars = arrayOfNulls<SeekBar>(3)
        val values = arrayOfNulls<TextView>(3)

        fun show(fromHex: Boolean) {
            updating = true
            preview.background = swatch(ctx, color)
            sample.theme = themeWith(slot, color)
            val channels = intArrayOf(Color.red(color), Color.green(color), Color.blue(color))
            for (i in 0..2) {
                bars[i]?.progress = channels[i]
                values[i]?.text = channels[i].toString()
            }
            if (!fromHex) hex.setText(Prefs.formatColor(color))
            updating = false
        }

        val content = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            val pad = (20 * d).toInt()
            setPadding(pad, (12 * d).toInt(), pad, 0)
            addView(sample, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
            addView(
                LinearLayout(ctx).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    addView(preview, LinearLayout.LayoutParams((28 * d).toInt(), (28 * d).toInt()))
                    addView(hex, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
                },
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
                    .apply { topMargin = (8 * d).toInt() },
            )
            for ((i, name) in listOf("R", "G", "B").withIndex()) {
                val row = LinearLayout(ctx).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                }
                row.addView(TextView(ctx).apply { text = name }, LinearLayout.LayoutParams((20 * d).toInt(), LinearLayout.LayoutParams.WRAP_CONTENT))
                val bar = SeekBar(ctx).apply {
                    max = 255
                    // つまみと線は、選んでいる色によらず見えるよう、文字の色と線の色で塗る
                    progressTintList = android.content.res.ColorStateList.valueOf(SettingsUi.colorOnSurface(ctx))
                    thumbTintList = android.content.res.ColorStateList.valueOf(SettingsUi.colorOnSurface(ctx))
                    progressBackgroundTintList = android.content.res.ColorStateList.valueOf(SettingsUi.colorOutline(ctx))
                    setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                        override fun onProgressChanged(sb: SeekBar, progress: Int, fromUser: Boolean) {
                            if (updating || !fromUser) return
                            val shift = 16 - 8 * i
                            color = (color and (0xFF shl shift).inv()) or (progress shl shift) or 0xFF000000.toInt()
                            show(fromHex = false)
                        }

                        override fun onStartTrackingTouch(sb: SeekBar) {}
                        override fun onStopTrackingTouch(sb: SeekBar) {}
                    })
                }
                bars[i] = bar
                row.addView(bar, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
                val value = TextView(ctx).apply { gravity = Gravity.END }
                values[i] = value
                row.addView(value, LinearLayout.LayoutParams((36 * d).toInt(), LinearLayout.LayoutParams.WRAP_CONTENT))
                addView(row, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, (44 * d).toInt()))
            }
        }
        hex.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                if (updating) return
                val parsed = Prefs.parseColor(s?.toString()) ?: return
                color = parsed
                show(fromHex = true)
            }
        })
        show(fromHex = false)

        // 「元に戻す」「キャンセル」「決定」を横一列のアイコンのボタンにする（文字だと狭い画面で折り返す）。
        // 元に戻すは、閉じずに開いたときの色に戻す
        var dialog: androidx.appcompat.app.AlertDialog? = null
        fun button(label: String, icon: Int, filled: Boolean, onClick: () -> Unit) = MaterialButton(
            ctx, null, if (filled) com.google.android.material.R.attr.materialButtonStyle else com.google.android.material.R.attr.materialButtonOutlinedStyle,
        ).apply {
            text = ""
            setIconResource(icon)
            iconGravity = MaterialButton.ICON_GRAVITY_TEXT_START
            iconPadding = 0
            // アイコンだけなので、文字のボタンの最小幅は使わず小さくする
            minWidth = 0
            minimumWidth = 0
            minHeight = 0
            minimumHeight = 0
            insetTop = 0
            insetBottom = 0
            setPadding(0, 0, 0, 0)
            iconSize = (18 * d).toInt()
            contentDescription = label
            tooltipText = label
            setOnClickListener { onClick() }
        }
        content.addView(
            LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                // ボタンは右に寄せる
                gravity = Gravity.END
                val gap = (6 * d).toInt()
                fun add(v: View, last: Boolean = false) = addView(
                    v,
                    LinearLayout.LayoutParams((41 * d).toInt(), (33 * d).toInt())
                        .apply { if (!last) marginEnd = gap },
                )
                add(button("元に戻す", R.drawable.ic_undo, false) {
                    color = original
                    show(fromHex = false)
                })
                add(button("キャンセル", R.drawable.ic_close, false) { dialog?.dismiss() })
                add(button("決定", R.drawable.ic_check, true) {
                    prefs.setColor(slot.key, color)
                    // 色合いを選んだのに強さが 0 のままだと何も変わらないので、ほどほどの強さにする
                    if (slot.key == Prefs.THEME_TINT && prefs.themeTintPercent == 0) {
                        prefs.setTintPercent(20)
                        tintSlider?.setValue(20, "%")
                    }
                    refresh()
                    dialog?.dismiss()
                }, last = true)
            },
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                topMargin = (12 * d).toInt()
                bottomMargin = (16 * d).toInt()
            },
        )
        dialog = AppDialogBuilder(ctx)
            .setTitle(slot.title)
            .setView(content)
            .show()
    }

    /** 色の丸。行の先頭のアイコン（36dp の枠に 20dp の絵）と同じ大きさに見えるよう、枠の中に小さめに描く */
    private fun swatch(context: Context, color: Int) = android.graphics.drawable.InsetDrawable(dot(context, color), SettingsUi.dp(context, 6f))

    private fun dot(context: Context, color: Int) = GradientDrawable().apply {
        val size = (24 * context.resources.displayMetrics.density).toInt()
        shape = GradientDrawable.OVAL
        setColor(color)
        setStroke((1 * context.resources.displayMetrics.density).toInt().coerceAtLeast(1), 0x55808080)
        setSize(size, size)
    }
}
