package dev.jpkeyboard.settings

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.util.TypedValue
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.fragment.app.Fragment
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import dev.jpkeyboard.keyboard.FlickDirection
import dev.jpkeyboard.keyboard.FlickMap
import dev.jpkeyboard.keyboard.Key
import dev.jpkeyboard.keyboard.KeyAction
import dev.jpkeyboard.keyboard.KeyboardLayout
import dev.jpkeyboard.keyboard.KeyboardTheme
import dev.jpkeyboard.keyboard.KeyboardView

/**
 * キーボードの割り当て：フリックの割り当てとキーの並びを、US 配列のキーボード図の上で直す画面。
 * - キーを長押しして別のキーの上で指を離すと、その2つのキーが入れ替わる（フリックの割り当ても文字といっしょに動く）
 * - キーボードの任意のキーをタップすると、上下左右の十字エディタが開いてその場で割り当てを変えられる
 * - 「かな表示 / 英字表示」を切り替えて、全角（「」・！・？・〜）と半角（[]・!・?・~）の出力の違いも確認できる
 * - テキスト一括編集や初期値（US配列準拠）へのリセットも備える
 */
class FlickMapFragment : Fragment() {

    private lateinit var prefs: Prefs
    private var currentMap: FlickMap = FlickMap.DEFAULT
    private var selectedKey: Char = '1'
    private var kanaMode: Boolean = true

    /** キーの入れ替え（もとの位置の文字 → そこに置く文字） */
    private var keyMap: Map<Char, Char> = emptyMap()

    /** 長押しで持ち上げているキーの位置（もとの文字）と、いま指の下にある位置 */
    private var dragFrom: Char? = null
    private var dragOver: Char? = null


    private var boardView: InteractiveBoardView? = null
    private var keyTitleView: TextView? = null
    private var keySubView: TextView? = null
    private val dirButtons = mutableMapOf<FlickDirection, TextView>()
    private var modeChipKana: TextView? = null
    private var modeChipAlpha: TextView? = null

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        val ctx = requireContext()
        prefs = Prefs(ctx)
        currentMap = prefs.flickMap
        keyMap = prefs.keyMap

        return SettingsUi.pageScroll(ctx) {
            // モード切替バー（かな出力 / 英字出力の確認）
            addView(buildModeHeader(ctx))

            // インタラクティブなキーボードビュー
            val board = InteractiveBoardView(ctx).apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    SettingsUi.dp(ctx, 215f),
                ).apply {
                    topMargin = SettingsUi.dp(ctx, 8f)
                    bottomMargin = SettingsUi.dp(ctx, 8f)
                }
            }
            boardView = board
            addView(
                SettingsUi.card(ctx) {
                    val pad = SettingsUi.dp(ctx, 8f)
                    setPadding(pad, pad, pad, pad)
                    addView(board)
                },
            )

            // 選択中のキーの十字フリックエディタカード
            addView(buildCrossEditorCard(ctx))

            // アクションボタン群（テキスト一括編集 / US配列初期値に戻す）
            addView(
                SettingsUi.card(ctx) {
                    addView(
                        SettingsUi.actionRow(ctx, title = "キーの並びを初期値に戻す") {
                            keyMap = emptyMap()
                            prefs.keyMap = keyMap
                            refreshAll()
                        }.root,
                    )
                },
            )
            addView(
                SettingsUi.card(ctx) {
                    addView(
                        SettingsUi.actionRow(
                            ctx,
                            title = "テキストで編集",
                            showChevron = true,
                        ) { showRawTextDialog() }.root,
                    )
                    addView(SettingsUi.divider(ctx))
                    addView(
                        SettingsUi.actionRow(
                            ctx,
                            title = "初期値に戻す",
                        ) { confirmReset() }.root,
                    )
                },
            )
        }.also {
            refreshAll()
        }
    }

    private fun buildModeHeader(ctx: Context): View {
        // かな・EN の切り替えは右に寄せる
        val label = View(ctx)
        val kanaChip = buildChip(ctx, "かな") {
            kanaMode = true
            refreshAll()
        }
        val alphaChip = buildChip(ctx, "EN") {
            kanaMode = false
            refreshAll()
        }
        modeChipKana = kanaChip
        modeChipAlpha = alphaChip

        val toggleBox = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            background = GradientDrawable().apply {
                cornerRadius = 0f
                setColor(android.graphics.Color.TRANSPARENT)
                setStroke(SettingsUi.hairline(ctx), SettingsUi.colorOutline(ctx))
            }
            val p = SettingsUi.dp(ctx, 2f)
            setPadding(p, p, p, p)
            addView(kanaChip)
            addView(alphaChip)
        }

        return LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(SettingsUi.dp(ctx, 4f), SettingsUi.dp(ctx, 6f), SettingsUi.dp(ctx, 4f), SettingsUi.dp(ctx, 2f))
            addView(label, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(toggleBox)
        }
    }

    private fun buildChip(ctx: Context, text: String, onClick: () -> Unit): TextView = TextView(ctx).apply {
        this.text = text
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        setTypeface(typeface, Typeface.BOLD)
        setPadding(SettingsUi.dp(ctx, 12f), SettingsUi.dp(ctx, 6f), SettingsUi.dp(ctx, 12f), SettingsUi.dp(ctx, 6f))
        setOnClickListener { onClick() }
    }

    private fun buildCrossEditorCard(ctx: Context): View = SettingsUi.card(ctx) {
        val pad = SettingsUi.dp(ctx, 16f)
        setPadding(pad, pad, pad, pad)

        val header = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val keyTitle = TextView(ctx).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(SettingsUi.colorOnSurface(ctx))
        }
        val keySub = TextView(ctx).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTextColor(SettingsUi.colorOnSurfaceVariant(ctx))
            setPadding(SettingsUi.dp(ctx, 12f), 0, 0, 0)
        }
        val clearBtn = MaterialButton(ctx, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
            text = "このキーを空にする"
            textSize = 12f
            setOnClickListener {
                saveMap(currentMap.withKey(selectedKey, emptyMap()))
            }
        }
        keyTitleView = keyTitle
        keySubView = keySub
        header.addView(keyTitle)
        header.addView(keySub, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        header.addView(clearBtn)
        addView(header)

        // 十字レイアウト（上 / 左・中央・右 / 下）
        val cross = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(0, SettingsUi.dp(ctx, 14f), 0, SettingsUi.dp(ctx, 4f))
        }

        val upBtn = buildDirSlot(ctx, FlickDirection.UP)
        val leftBtn = buildDirSlot(ctx, FlickDirection.LEFT)
        val rightBtn = buildDirSlot(ctx, FlickDirection.RIGHT)
        val downBtn = buildDirSlot(ctx, FlickDirection.DOWN)
        val centerBox = TextView(ctx).apply {
            gravity = Gravity.CENTER
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(SettingsUi.colorOnPrimaryContainer(ctx))
            background = GradientDrawable().apply {
                cornerRadius = 0f
                setColor(SettingsUi.colorPrimaryContainer(ctx))
            }
        }
        // 中央キー表示も更新できるようタグ付け
        centerBox.tag = "center_key"

        val slotW = SettingsUi.dp(ctx, 88f)
        val slotH = SettingsUi.dp(ctx, 52f)
        val gap = SettingsUi.dp(ctx, 8f)

        cross.addView(upBtn, LinearLayout.LayoutParams(slotW, slotH))
        val midRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, gap, 0, gap)
            addView(leftBtn, LinearLayout.LayoutParams(slotW, slotH))
            addView(
                centerBox,
                LinearLayout.LayoutParams(slotW, slotH).apply {
                    marginStart = gap
                    marginEnd = gap
                },
            )
            addView(rightBtn, LinearLayout.LayoutParams(slotW, slotH))
        }
        cross.addView(midRow)
        cross.addView(downBtn, LinearLayout.LayoutParams(slotW, slotH))
        addView(cross)
    }

    private fun buildDirSlot(ctx: Context, dir: FlickDirection): TextView {
        val label = when (dir) {
            FlickDirection.UP -> "↑ 上"
            FlickDirection.DOWN -> "↓ 下"
            FlickDirection.LEFT -> "← 左"
            FlickDirection.RIGHT -> "→ 右"
        }
        return TextView(ctx).apply {
            gravity = Gravity.CENTER
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTypeface(typeface, Typeface.BOLD)
            background = GradientDrawable().apply {
                cornerRadius = 0f
                setColor(android.graphics.Color.TRANSPARENT)
                setStroke(SettingsUi.hairline(ctx), SettingsUi.colorOutline(ctx))
            }
            setOnClickListener { editSingleDirection(dir, label) }
            dirButtons[dir] = this
        }
    }

    /** 位置 a と位置 b（どちらももとの文字）に置く文字を入れ替える */
    private fun swapKeys(a: Char, b: Char) {
        if (a == b) return
        val m = keyMap.toMutableMap()
        val ca = m[a] ?: a
        val cb = m[b] ?: b
        m[a] = cb
        m[b] = ca
        keyMap = m.filter { (k, v) -> k != v }
        prefs.keyMap = keyMap
    }

    private fun refreshAll() {
        val ctx = context ?: return
        boardView?.invalidate()

        val activeBg = GradientDrawable().apply {
            cornerRadius = 0f
            setColor(SettingsUi.colorPrimary(ctx))
        }
        modeChipKana?.apply {
            background = if (kanaMode) activeBg else null
            setTextColor(if (kanaMode) SettingsUi.colorOnPrimary(ctx) else SettingsUi.colorOnSurfaceVariant(ctx))
        }
        modeChipAlpha?.apply {
            background = if (!kanaMode) activeBg else null
            setTextColor(if (!kanaMode) SettingsUi.colorOnPrimary(ctx) else SettingsUi.colorOnSurfaceVariant(ctx))
        }

        val displayKey = when {
            kanaMode && selectedKey == '-' -> "ー"
            kanaMode && selectedKey == ',' -> "、"
            kanaMode && selectedKey == '.' -> "。"
            else -> selectedKey.uppercaseChar().toString()
        }
        keyTitleView?.text = "キー「$displayKey」"
        val dirs = currentMap.directions(selectedKey)
        val shiftRaw = FlickMap.shiftSymbol(selectedKey)
        keySubView?.text = shiftRaw?.let { "Shift：${FlickMap.resolveSymbol(it, kanaMode)}" }.orEmpty()

        view?.findViewWithTag<TextView>("center_key")?.text = when {
            kanaMode && selectedKey == '-' -> "ー"
            kanaMode && selectedKey == ',' -> "、"
            kanaMode && selectedKey == '.' -> "。"
            else -> selectedKey.toString()
        }

        for (dir in FlickDirection.entries) {
            val btn = dirButtons[dir] ?: continue
            val raw = dirs[dir]
            if (raw != null) {
                val resolved = FlickMap.resolveSymbol(raw, kanaMode)
                val diffNote = if (resolved != raw) " ← $raw" else ""
                btn.text = "${dir.arrow}  $resolved$diffNote"
                btn.setTextColor(SettingsUi.colorOnSurface(ctx))
            } else {
                btn.text = "${dir.arrow} なし"
                btn.setTextColor(SettingsUi.colorOnSurfaceVariant(ctx))
            }
        }
    }

    private fun editSingleDirection(dir: FlickDirection, dirLabel: String) {
        val ctx = requireContext()
        val dirs = currentMap.directions(selectedKey).toMutableMap()
        val current = dirs[dir].orEmpty()
        val pad = SettingsUi.dp(ctx, 20f)
        val input = EditText(ctx).apply {
            setSingleLine()
            setText(current)
            hint = "空欄にすると割り当てなし"
            setSelection(text.length)
        }
        val box = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, SettingsUi.dp(ctx, 8f), pad, 0)
            addView(input)
        }
        AppDialogBuilder(ctx)
            .setTitle("「${selectedKey}」の $dirLabel フリック")
            .setView(box)
            .setPositiveButton("保存") { _, _ ->
                val v = input.text.toString().trim()
                if (v.isEmpty()) dirs.remove(dir) else dirs[dir] = v
                saveMap(currentMap.withKey(selectedKey, dirs))
            }
            .setNeutralButton("消去") { _, _ ->
                dirs.remove(dir)
                saveMap(currentMap.withKey(selectedKey, dirs))
            }
            .setNegativeButton("キャンセル", null)
            .show()
    }

    private fun showRawTextDialog() {
        val ctx = requireContext()
        val pad = SettingsUi.dp(ctx, 20f)
        val editor = EditText(ctx).apply {
            setText(currentMap.serialize())
            minLines = 10
            gravity = Gravity.TOP or Gravity.START
            typeface = Typeface.MONOSPACE
            inputType = android.text.InputType.TYPE_CLASS_TEXT or
                android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE or
                android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        }
        val box = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, SettingsUi.dp(ctx, 8f), pad, 0)
            addView(editor)
        }
        AppDialogBuilder(ctx)
            .setTitle("テキストで一括編集")
            .setView(box)
            .setPositiveButton("保存") { _, _ ->
                saveMap(FlickMap.parse(editor.text.toString()))
                Toast.makeText(ctx, "フリック割り当てを保存しました", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("キャンセル", null)
            .show()
    }

    private fun confirmReset() {
        val ctx = requireContext()
        AppDialogBuilder(ctx)
            .setTitle("US配列の初期値に戻す")
            .setMessage("フリックの割り当てを初期値に戻しますか？")
            .setPositiveButton("戻す") { _, _ ->
                prefs.flickMapText = FlickMap.DEFAULT_TEXT
                currentMap = FlickMap.DEFAULT
                refreshAll()
                Toast.makeText(ctx, "初期値に戻しました", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("キャンセル", null)
            .show()
    }

    private fun saveMap(next: FlickMap) {
        currentMap = next
        prefs.flickMapText = next.serialize()
        refreshAll()
    }

    private class KeyCell(
        val key: Key,
        val ch: Char?,
        val slot: Char?,
        val fullRect: RectF,
        val innerRect: RectF,
        val rowStart: Boolean,
        val rowEnd: Boolean,
        val inset: Float,
    )

    /** タップで編集対象のキーを選べるキーボード図 */
    @SuppressLint("ViewConstructor")
    private inner class InteractiveBoardView(context: Context) : View(context) {
        private val d = resources.displayMetrics.density
        private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
        private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
        private val line = Paint()
        private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER }

        private var cachedTheme: KeyboardTheme = KeyboardTheme.load(context, prefs)
        private var cachedLineWidth: Float = cachedTheme.lineWidth(context)
        private var selectedKeyColor: Int = KeyboardTheme.mix(cachedTheme.key, cachedTheme.accent, 0.18f)
        private val keyCells = ArrayList<KeyCell>()
        private var cachedKeyMap: Map<Char, Char>? = null
        private var cachedRowH: Float = 0f
        private var layoutDirty = true

        init {
            line.color = cachedTheme.divider
            line.strokeWidth = cachedLineWidth
        }

        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
            super.onSizeChanged(w, h, oldw, oldh)
            layoutDirty = true
        }

        private fun ensureLayout() {
            if (!layoutDirty && cachedKeyMap === keyMap) return
            keyCells.clear()
            cachedKeyMap = keyMap
            layoutDirty = false
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 0f || h <= 0f) return
            // 位置（もとの文字）と、そこに置いている文字の両方を覚える
            val baseRows = KeyboardLayout.rows
            val rows = KeyboardLayout.rows(keyMap)
            val rowH = h / rows.size
            cachedRowH = rowH
            val gap = 2 * d
            for (r in rows.indices) {
                val row = rows[r]
                val baseRow = baseRows[r]
                val inset = w * KeyboardLayout.horizontalInsetRatio(r)
                val rowW = w - inset * 2
                var totalWeight = 0f
                for (k in row) totalWeight += k.weight
                val unit = rowW / totalWeight
                var x = inset
                val top = rowH * r
                for (ki in row.indices) {
                    val k = row[ki]
                    val kw = unit * k.weight
                    val ch = (k.action as? KeyAction.Text)?.c
                    val slot = (baseRow[ki].action as? KeyAction.Text)?.c
                    keyCells += KeyCell(
                        key = k,
                        ch = ch,
                        slot = slot,
                        fullRect = RectF(x, top, x + kw, top + rowH),
                        innerRect = RectF(x + gap, top + gap, x + kw - gap, top + rowH - gap),
                        rowStart = ki == 0,
                        rowEnd = ki == row.lastIndex,
                        inset = inset,
                    )
                    x += kw
                }
            }
        }

        private fun slotAt(x: Float, y: Float): Char? {
            for (i in 0 until keyCells.size) {
                val c = keyCells[i]
                if (c.slot != null && c.innerRect.contains(x, y)) return c.slot
            }
            return null
        }

        private fun charAt(x: Float, y: Float): Char? {
            for (i in 0 until keyCells.size) {
                val c = keyCells[i]
                if (c.ch != null && c.innerRect.contains(x, y)) return c.ch
            }
            return null
        }

        override fun onDraw(canvas: Canvas) {
            ensureLayout()
            val theme = cachedTheme
            canvas.drawColor(theme.background)
            val w = width.toFloat()
            val rowH = cachedRowH
            if (rowH <= 0f) return

            for (i in 0 until keyCells.size) {
                val cell = keyCells[i]
                val k = cell.key
                val full = cell.fullRect
                val rect = cell.innerRect
                val ch = cell.ch
                val slot = cell.slot
                val isSelected = if (dragFrom != null) {
                    slot != null && (slot == dragFrom || slot == dragOver)
                } else {
                    ch != null && ch == selectedKey
                }

                // キーは札にせず平らに塗り、境目は線で示す（キーボードと同じ見た目）
                fill.color = when {
                    isSelected -> selectedKeyColor
                    ch != null || k.action == KeyAction.Space -> theme.key
                    else -> theme.funcKey
                }
                canvas.drawRect(full, fill)
                if (!cell.rowStart || cell.inset > 0f) canvas.drawLine(full.left, full.top + rowH * 0.2f, full.left, full.top + rowH * 0.8f, line)
                if (cell.rowEnd && cell.inset > 0f) canvas.drawLine(full.right, full.top + rowH * 0.2f, full.right, full.top + rowH * 0.8f, line)
                if (cell.rowStart) canvas.drawLine(0f, full.top, w, full.top, line)
                if (isSelected) {
                    stroke.color = theme.accent
                    stroke.strokeWidth = 1.5f * d
                    val half = stroke.strokeWidth / 2
                    canvas.drawRect(full.left + half, full.top + half, full.right - half, full.bottom - half, stroke)
                }

                val label = keyLabel(k, kanaMode)
                text.color = if (k.action == KeyAction.Enter) theme.accent else theme.text
                text.textSize = rowH * if (label.length > 1) 0.28f else 0.42f
                canvas.drawText(label, rect.centerX(), rect.centerY() - (text.ascent() + text.descent()) / 2, text)

                if (ch != null) {
                    text.color = theme.hint
                    text.textSize = rowH * 0.20f
                    val hx = rect.left + text.textSize * 0.68f
                    currentMap.get(ch, FlickDirection.UP)?.let {
                        canvas.drawText(FlickMap.resolveSymbol(it, kanaMode), hx, rect.top - text.ascent() + d, text)
                    }
                    currentMap.get(ch, FlickDirection.DOWN)?.let {
                        canvas.drawText(FlickMap.resolveSymbol(it, kanaMode), hx, rect.bottom - text.descent() - d, text)
                    }
                    val midY = rect.centerY() - (text.descent() + text.ascent()) / 2
                    currentMap.get(ch, FlickDirection.RIGHT)?.let {
                        canvas.drawText(FlickMap.resolveSymbol(it, kanaMode), rect.right - text.textSize * 0.62f, midY, text)
                    }
                    currentMap.get(ch, FlickDirection.LEFT)?.let {
                        canvas.drawText(FlickMap.resolveSymbol(it, kanaMode), rect.left + text.textSize * 0.62f, midY, text)
                    }
                }
            }
            drawDragged(canvas, theme)
        }

        /** 長押しで持ち上げたキーの位置（もとの文字）と、いま指の下にある位置 */
        private var downX = 0f
        private var downY = 0f
        private var dragX = 0f
        private var dragY = 0f
        private val longPress = Runnable {
            val slot = slotAt(downX, downY) ?: return@Runnable
            dragFrom = slot
            dragOver = slot
            parent?.requestDisallowInterceptTouchEvent(true)
            performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS)
            invalidate()
        }

        private fun drawDragged(canvas: Canvas, theme: KeyboardTheme) {
            // 持ち上げているキーの文字を指の上に出す
            val from = dragFrom ?: return
            val ch = keyMap[from] ?: from
            val r = 22 * d
            fill.color = theme.balloon
            canvas.drawRect(dragX - r, dragY - r * 2.4f, dragX + r, dragY - r * 0.4f, fill)
            stroke.color = theme.strongLine
            stroke.strokeWidth = cachedLineWidth
            canvas.drawRect(dragX - r, dragY - r * 2.4f, dragX + r, dragY - r * 0.4f, stroke)
            text.color = theme.text
            text.textSize = r * 1.1f
            canvas.drawText(ch.toString(), dragX, dragY - r * 1.4f - (text.ascent() + text.descent()) / 2, text)
        }

        @SuppressLint("ClickableViewAccessibility")
        override fun onTouchEvent(event: MotionEvent): Boolean {
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = event.x; downY = event.y
                    dragX = event.x; dragY = event.y
                    postDelayed(longPress, android.view.ViewConfiguration.getLongPressTimeout().toLong())
                }
                MotionEvent.ACTION_MOVE -> {
                    if (dragFrom != null) {
                        dragX = event.x; dragY = event.y
                        dragOver = slotAt(event.x, event.y)
                        invalidate()
                    } else if (kotlin.math.hypot(event.x - downX, event.y - downY) > 12 * d) {
                        removeCallbacks(longPress)
                    }
                }
                MotionEvent.ACTION_UP -> {
                    removeCallbacks(longPress)
                    val from = dragFrom
                    if (from != null) {
                        val to = slotAt(event.x, event.y)
                        if (to != null && to != from) swapKeys(from, to)
                        dragFrom = null
                        dragOver = null
                        refreshAll()
                    } else {
                        val hit = charAt(event.x, event.y)
                        if (hit != null) {
                            selectedKey = hit
                            refreshAll()
                        }
                    }
                }
                MotionEvent.ACTION_CANCEL -> {
                    removeCallbacks(longPress)
                    dragFrom = null
                    dragOver = null
                    invalidate()
                }
            }
            return true
        }

        private fun keyLabel(k: Key, kana: Boolean): String = when (val a = k.action) {
            is KeyAction.Text -> when {
                kana && a.c == '-' -> "ー"
                kana && a.c == ',' -> "、"
                kana && a.c == '.' -> "。"
                else -> a.c.toString()
            }
            KeyAction.Shift -> "⇧"
            KeyAction.Backspace -> "⌫"
            KeyAction.ToggleMode -> if (kana) "あ→A" else "A→あ"
            KeyAction.Space -> if (kana) "空白" else "space"
            KeyAction.Enter -> "↵"
            is KeyAction.Arrow -> if (a.dir == FlickDirection.LEFT) "◀" else "▶"
            else -> ""
        }
    }
}
