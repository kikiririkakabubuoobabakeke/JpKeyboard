package dev.jpkeyboard.keyboard

import dev.jpkeyboard.input.KeyAlt

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.media.AudioManager
import android.os.Handler
import android.os.SystemClock
import android.os.Looper
import android.util.SparseArray
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import dev.jpkeyboard.R
import java.util.EnumMap

/**
 * キーを描いてタッチを受けるだけのビュー。何を入力するかは [listener] 側（IME サービス）が決める。
 * 複数の指を同時に扱い、文字キーは指を離したときに確定する（あとでフリックを足すため）。
 */
@SuppressLint("ViewConstructor")
class KeyboardView(
    context: Context,
    private val listener: (KeyAction) -> Unit,
) : View(context) {
    private val theme = KeyboardTheme.current(context)

    enum class Mode { KANA, ALPHA }

    // 表示に関わる値は、変わったときだけ静的面キャッシュを無効化して描き直す（打つたびに同じ値が入る）
    var mode: Mode = Mode.KANA
        set(value) { if (field != value) { field = value; invalidateStaticCache(); invalidate() } }
    var shifted: Boolean = false
        set(value) { if (field != value) { field = value; invalidateStaticCache(); invalidate() } }
    /** Shift の2回押しで大文字を固定 */
    var capsLock: Boolean = false
        set(value) { if (field != value) { field = value; invalidateStaticCache(); invalidate() } }
    /**
     * 空白キーをなぞったときに、その向きへ本当に動けるか（文字があるか）。動けないときは振動させない。
     * 引数は動かす向き（負なら左）
     */
    var canMoveCursor: (delta: Int, first: Boolean) -> Boolean = { _, _ -> true }

    /** Shift が文頭の自動大文字で入ったもの（利用者が押したのではない） */
    var autoShifted: Boolean = false
        set(value) { if (field != value) { field = value; invalidateStaticCache(); invalidate() } }

    /**
     * 数字・記号のキーで上フリックの記号を入れる Shift。利用者が押した1回だけの Shift に限る。
     * 文頭の自動大文字や大文字の固定では、数字・記号はそのまま入れる（文頭の「1」が「!」にならないように）
     */
    private val symbolShift: Boolean get() = shifted && !capsLock && !autoShifted

    /**
     * かな入力で Shift から英字を打ち始め、確定（Enter）するまでの間。記号も英字入力と同じ半角にする
     */
    var halfWidthRun: Boolean = false
        set(value) { if (field != value) { field = value; invalidateStaticCache(); invalidate() } }

    /** 入力中（変換中）なら、空白キーの表示を「変換」にする */
    var converting: Boolean = false
        set(value) { if (field != value) { field = value; invalidateStaticCache(); invalidate() } }
    /** 入力中の文字の途中に文字を入れている（挿入）。空白キーは挿入をやめるキーになる */
    var inserting: Boolean = false
        set(value) { if (field != value) { field = value; invalidateStaticCache(); invalidate() } }
    var enterLabel: String = "改行"
        set(value) { if (field != value) { field = value; invalidateStaticCache(); invalidate() } }

    /** 1段の高さ（px）。設定で変えられるようにする。 */
    var rowHeightPx: Int = dp(52f).toInt()
        set(value) { if (field != value) { field = value; invalidateStaticCache(); requestLayout() } }

    /** フリックの割り当て */
    var flickMap: FlickMap = FlickMap.DEFAULT
        set(value) { if (field !== value) { field = value; invalidateStaticCache(); invalidate() } }

    /** これ以上指が動いたらフリックとみなす距離（px）。速く打つと意図しないフリックが起きやすいので調整できるようにする */
    var flickThresholdPx: Float = dp(24f)

    /**
     * 触れてからこの時間（ms）が過ぎるまでは、指が動いてもフリックにしない。
     * 速く打ったときの誤フリックは、離す瞬間に少し滑るだけで触れている時間が短いので、これで弾ける
     */
    var flickMinDurationMs: Long = 70

    /**
     * 記号が割り当ててある向きに指を動かしたとき、これ以上動かしたらフリックではなく、指の下のキーへの打ち直しにする距離（px）。
     * 短いと、フリックのつもりで隣のキーの文字が入りやすい。長いと、押し間違いに気づいて指を滑らせても記号が入りやすい。
     * フリックの距離より短くはしない（短いと、隣のキーまで届くフリックがすべて打ち直しになる）
     */
    var retargetDistancePx: Float = dp(60f)

    var vibrate = true
    var sound = false
    var previewEnabled = true
    /** 空白キーをなぞってカーソルを動かす */
    var spaceCursor = true

    /** キーの入れ替え（設定の「キーボードの割り当て」）。変わったら並べ直す */
    var keyMap: Map<Char, Char> = emptyMap()
        set(value) {
            if (field == value) return
            field = value
            rows = KeyboardLayout.rows(value)
            invalidateStaticCache()
            requestLayout()
            onSizeChanged(width, height, width, height)
            invalidate()
        }
    private var rows: List<List<Key>> = KeyboardLayout.rows
    /** キーの文字の大きさ（1.0 が標準） */
    var textScale = 1f
        set(value) { if (field != value) { field = value; invalidateStaticCache(); invalidate() } }

    private val audio = context.getSystemService(AudioManager::class.java)

    /** 指1本ぶんの状態 */
    private class Touch(var key: Key, var x0: Float, var y0: Float, var downAt: Long) {
        var dir: FlickDirection? = null
        /** 指を滑らせて別のキーに打ち直している。離すと指の下の文字キー（[key]）が入り、記号は出さない */
        var retargeting = false
        /** 指が [RETARGET_SLOP_DP] より動き始めた時刻。まだなら 0 */
        var movedAt = 0L
        /** 打ち直しの途中で指を止めて、そのキーから記号をフリックできるようにした（止めて待つ判定はもう使わない） */
        var anchored = false
        /** 打ち直しの途中で、指を最後に止めた位置 */
        var restX = x0
        var restY = y0
        /** 空白キーのなぞり・長押しなどで使い切った（離しても文字を入れない） */
        var consumed = false
        /** 空白キーのなぞりで、最後にカーソルを動かした位置 */
        var cursorX = x0
        /** 空白キーのなぞりで、もうカーソルを動かした */
        var cursorMoved = false
    }

    /** キーごとの配置と事前計算済みラベル・ヒント描画情報 */
    private class KeySlot(
        val key: Key,
        val rect: RectF,
        val rowStart: Boolean,
        val rowEnd: Boolean,
    ) {
        var label: String = ""
        var labelSize: Float = 0f
        var labelX: Float = 0f
        var labelY: Float = 0f
        var iconSize: Int = 0
        val hintText = arrayOfNulls<String>(4)
        val hintX = FloatArray(4)
        val hintY = FloatArray(4)
        val hintAccent = BooleanArray(4)
    }

    private val keySlots = ArrayList<KeySlot>()

    /** 静的キー面のオフスクリーンキャッシュ。サイズや表示状態が変わったときだけ再描画する */
    private var staticCache: Bitmap? = null
    private var staticCanvas: Canvas? = null
    private var staticCacheDirty = true
    private var keyVisualsDirty = true
    private var cachedFontGen = -1

    /** 吹き出しに渡すフリック記号マップ（押下ごとの Map 生成を避けるため再利用する） */
    private val previewFlicks = EnumMap<FlickDirection, String>(FlickDirection::class.java)

    /**
     * 直前に英字キーをタップしたときの、隣のキーを押したかもしれない候補（打ち間違いの補正に使う）。
     * listener を呼ぶ直前に入れる。英字のタップ以外（フリック・打ち直し・記号）では空
     */
    var lastTapAlternatives: List<KeyAlt> = emptyList()
        private set
    private val preview = KeyPreview(this)
    /** 吹き出しを出している指 */
    private var previewPointer = -1
    private val pressed = SparseArray<Touch>() // pointerId -> 押しているキー
    private val handler = Handler(Looper.getMainLooper())

    private val keyPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = theme.key }
    private val funcKeyPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = theme.funcKey }
    private val pressedPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = theme.pressed }
    private val shiftActivePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = KeyboardTheme.mix(theme.funcKey, theme.accent, 0.35f) }
    private val keyTextColor = theme.text
    /** 改行キーは塗らず、矢印だけを差し色で描く */
    private val enterIconColor = theme.accent
    /** キーの境目の線。キーは塗り分けず、この線だけで区切る */
    private val linePaint = Paint().apply {
        color = theme.divider
        strokeWidth = theme.lineWidth(context)
    }
    /** 紙のざらつき。地とキーの色の上に重ねる */
    private val paper = Paper.Layer(context, theme.background)
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = KeyboardFonts.regular(context)
        color = theme.text
        textAlign = Paint.Align.CENTER
    }
    private val hintPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = KeyboardFonts.regular(context)
        color = theme.hint
        textAlign = Paint.Align.CENTER
    }
    private val hintAccentPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = KeyboardFonts.regular(context)
        color = KeyboardTheme.mix(theme.text, theme.accent, 0.55f)
        textAlign = Paint.Align.CENTER
    }
    private val glyphBounds = Rect()
    private val hintBounds = Rect()
    private val asciiBounds = Rect()
    /** 改行キーの曲がった矢印。送信・検索などのときは文字のまま */
    private val returnIcon = context.getDrawable(R.drawable.ic_keyboard_return)!!.mutate()
    /** 絵文字キーの顔のアイコン（ツールバーの絵文字ボタンと同じ） */
    private val emojiIcon = context.getDrawable(R.drawable.ic_emoji)!!.mutate()
    private val keyGap = dp(2.5f)
    /** 縦の線を、段の上下からこれだけ短くする（線を控えめにして、横の線で段を区切る） */
    private val verticalLineInset = 0.2f

    init {
        setBackgroundColor(theme.background)
        cachedFontGen = KeyboardFonts.generation
    }

    private fun invalidateStaticCache() {
        keyVisualsDirty = true
        staticCacheDirty = true
    }

    private fun releaseStaticCache() {
        staticCache?.recycle()
        staticCache = null
        staticCanvas = null
        staticCacheDirty = true
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        val h = rowHeightPx * rows.size + paddingTop + paddingBottom
        setMeasuredDimension(w, h)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        keySlots.clear()
        val usableW = (w - paddingLeft - paddingRight).toFloat()
        var y = paddingTop.toFloat()
        rows.forEachIndexed { rowIndex, row ->
            val inset = usableW * KeyboardLayout.horizontalInsetRatio(rowIndex)
            val rowW = usableW - inset * 2
            val total = row.sumOf { it.weight.toDouble() }.toFloat()
            var x = paddingLeft.toFloat() + inset
            for (ki in row.indices) {
                val key = row[ki]
                val kw = rowW * key.weight / total
                keySlots += KeySlot(
                    key = key,
                    rect = RectF(x, y, x + kw, y + rowHeightPx),
                    rowStart = ki == 0,
                    rowEnd = ki == row.lastIndex,
                )
                x += kw
            }
            y += rowHeightPx
        }
        invalidateStaticCache()
    }

    /** 各キーのラベル文字列・位置・フリックヒントを事前計算して [KeySlot] に保存する */
    private fun computeKeyVisuals() {
        val hintSize = rowHeightPx * textScale * 0.21f
        hintPaint.textSize = hintSize
        hintAccentPaint.textSize = hintSize
        val edge = dp(HINT_EDGE_DP)
        val sideEdge = dp(SIDE_HINT_EDGE_DP)
        val iconSize = (rowHeightPx * textScale * 0.42f).toInt()
        val labelPad = keyGap * 2 + dp(6f)
        val isSymbolShift = symbolShift
        val isKanaSymbols = kanaSymbols

        for (i in 0 until keySlots.size) {
            val slot = keySlots[i]
            val key = slot.key
            val r = slot.rect
            val label = labelOf(key.action)
            slot.label = label
            slot.iconSize = iconSize

            if (key.action == KeyAction.Emoji || key.action == KeyAction.Enter) {
                slot.hintText.fill(null)
                continue
            }

            // キーの幅に収まらない文字（「あ→A」など）は縮めて描く
            val isChar = key.action is KeyAction.Text
            val base = rowHeightPx * textScale * (if (isChar) 0.44f else 0.34f)
            val cx = r.centerX()
            val maxW = r.width() - labelPad
            textPaint.textSize = base
            // 「ー」は横に長いので、ほかのキー（「0」）と同じ横幅に縮めて描く
            if (label == "ー") textPaint.textSize = base * textPaint.measureText("0") / textPaint.measureText("ー")
            val w = textPaint.measureText(label)
            if (w > maxW) textPaint.textSize = textPaint.textSize * maxW / w
            slot.labelSize = textPaint.textSize

            val ascii = ASCII_COUNTERPART[label]
            if (ascii != null) {
                // 「、」「。」は、英字入力の「,」「.」と同じ位置に描く（切り替えたときに記号の位置がずれないように）。
                // 「,」「.」をふつうに描いたときの形の中心に、「、」「。」の形の中心を合わせる
                val baseline = r.centerY() - (textPaint.descent() + textPaint.ascent()) / 2
                textPaint.getTextBounds(ascii, 0, ascii.length, asciiBounds)
                val targetX = cx + asciiBounds.exactCenterX() - textPaint.measureText(ascii) / 2
                val targetY = baseline + asciiBounds.exactCenterY()
                textPaint.getTextBounds(label, 0, label.length, glyphBounds)
                slot.labelX = targetX - glyphBounds.exactCenterX() + textPaint.measureText(label) / 2
                slot.labelY = targetY - glyphBounds.exactCenterY()
            } else if (label in GLYPH_CENTERED) {
                // 「・」などはフォントの中で寄っているので、実際に描かれる形の中心をキーの中心に合わせる
                textPaint.getTextBounds(label, 0, label.length, glyphBounds)
                slot.labelX = cx - glyphBounds.exactCenterX() + textPaint.measureText(label) / 2
                slot.labelY = r.centerY() - glyphBounds.exactCenterY()
            } else {
                slot.labelX = cx
                slot.labelY = r.centerY() - (textPaint.descent() + textPaint.ascent()) / 2
            }

            // フリックヒントの事前計算
            val textAction = key.action as? KeyAction.Text
            if (textAction == null) {
                slot.hintText.fill(null)
                continue
            }
            val left = r.left + keyGap
            val right = r.right - keyGap
            val top = r.top + keyGap
            val bottom = r.bottom - keyGap
            // Shift を押しているときは、タップで入る記号（US 配列の Shift の記号）を強調する
            val shiftMark = if (isSymbolShift && !textAction.c.isLetter()) {
                FlickMap.shiftSymbol(textAction.c)?.let { FlickMap.resolveSymbol(it, isKanaSymbols) }
            } else {
                null
            }
            for (dir in FlickDirection.entries) {
                val idx = dir.ordinal
                val sym = flickSymbol(key, dir)
                slot.hintText[idx] = sym
                if (sym == null) continue
                val accent = sym == shiftMark
                slot.hintAccent[idx] = accent
                val p = if (accent) hintAccentPaint else hintPaint
                val isSide = dir == FlickDirection.LEFT || dir == FlickDirection.RIGHT
                val scale = if (isSide) SIDE_HINT_SCALE else 1f
                p.textSize = hintSize * scale
                p.getTextBounds(sym, 0, sym.length, hintBounds)
                val half = p.measureText(sym) / 2
                slot.hintX[idx] = when (dir) {
                    FlickDirection.UP, FlickDirection.DOWN -> left + edge - hintBounds.left + half
                    FlickDirection.LEFT -> left + sideEdge - hintBounds.left + half
                    FlickDirection.RIGHT -> right - sideEdge - hintBounds.right + half
                }
                slot.hintY[idx] = when (dir) {
                    FlickDirection.UP -> top + edge - hintBounds.top
                    FlickDirection.DOWN -> bottom - edge - hintBounds.bottom
                    FlickDirection.LEFT, FlickDirection.RIGHT -> r.centerY() - (hintBounds.top + hintBounds.bottom) / 2f
                }
                p.textSize = hintSize
            }
        }
        keyVisualsDirty = false
    }

    private fun ensureStaticCache(): Bitmap? {
        val w = width
        val h = height
        if (w <= 0 || h <= 0) return null

        val fontGen = KeyboardFonts.generation
        if (fontGen != cachedFontGen) {
            cachedFontGen = fontGen
            val tf = KeyboardFonts.regular(context)
            textPaint.typeface = tf
            hintPaint.typeface = tf
            hintAccentPaint.typeface = tf
            invalidateStaticCache()
        }

        if (keyVisualsDirty) computeKeyVisuals()

        var bmp = staticCache
        if (bmp != null && (bmp.width != w || bmp.height != h)) {
            bmp.recycle()
            bmp = null
            staticCache = null
            staticCanvas = null
            staticCacheDirty = true
        }
        if (bmp == null) {
            bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            staticCache = bmp
            staticCanvas = Canvas(bmp)
            staticCacheDirty = true
        }
        if (staticCacheDirty) {
            val c = staticCanvas ?: Canvas(bmp).also { staticCanvas = it }
            val hintSize = rowHeightPx * textScale * 0.21f
            hintPaint.textSize = hintSize
            hintAccentPaint.textSize = hintSize
            c.drawColor(theme.background)
            for (i in 0 until keySlots.size) {
                val slot = keySlots[i]
                val paint = when {
                    slot.key.action is KeyAction.Text || slot.key.action == KeyAction.Space -> keyPaint
                    slot.key.action == KeyAction.Shift && (shifted || capsLock) -> shiftActivePaint
                    else -> funcKeyPaint
                }
                // 角丸の札ではなく、キーの範囲をそのまま平らに塗る（文字キーは地と同じ色なので、見た目は線だけになる）
                if (paint.color != theme.background) c.drawRect(slot.rect, paint)
            }
            paper.draw(c, 0f, 0f, w.toFloat(), h.toFloat())
            drawGrid(c)
            for (i in 0 until keySlots.size) {
                drawKeyForeground(c, keySlots[i], hintSize)
            }
            staticCacheDirty = false
        }
        return bmp
    }

    override fun onDraw(canvas: Canvas) {
        val cache = ensureStaticCache() ?: return
        canvas.drawBitmap(cache, 0f, 0f, null)

        val pressedCount = pressed.size()
        if (pressedCount == 0) return

        val hintSize = rowHeightPx * textScale * 0.21f
        hintPaint.textSize = hintSize
        hintAccentPaint.textSize = hintSize
        for (p in 0 until pressedCount) {
            val key = pressed.valueAt(p).key
            // 複数指が同じキーを押している場合の重複描画を避ける
            var duplicate = false
            for (q in 0 until p) {
                if (pressed.valueAt(q).key == key) {
                    duplicate = true
                    break
                }
            }
            if (duplicate) continue
            val slot = slotOf(key) ?: continue
            val r = slot.rect
            canvas.drawRect(r, pressedPaint)
            paper.draw(canvas, r.left, r.top, r.right, r.bottom)
            drawPressedKeyGrid(canvas, slot)
            drawKeyForeground(canvas, slot, hintSize)
        }
    }

    /** 事前計算済みの [KeySlot] を使って1キー分のアイコン・文字・ヒントを描く */
    private fun drawKeyForeground(canvas: Canvas, slot: KeySlot, hintSize: Float) {
        val action = slot.key.action
        val r = slot.rect
        textPaint.color = if (action == KeyAction.Enter) enterIconColor else keyTextColor
        if (action == KeyAction.Emoji) {
            val size = slot.iconSize
            val cx = r.centerX().toInt()
            val cy = r.centerY().toInt()
            emojiIcon.setBounds(cx - size / 2, cy - size / 2, cx + size / 2, cy + size / 2)
            emojiIcon.setTint(textPaint.color)
            emojiIcon.draw(canvas)
            return
        }
        if (action == KeyAction.Enter) {
            // 改行キーは、送信・移動などの欄でも文字ではなく、よくある左下に曲がる矢印で描く
            val size = slot.iconSize
            val cx = r.centerX().toInt()
            val cy = r.centerY().toInt()
            returnIcon.setBounds(cx - size / 2, cy - size / 2, cx + size / 2, cy + size / 2)
            returnIcon.setTint(textPaint.color)
            returnIcon.draw(canvas)
            return
        }
        textPaint.textSize = slot.labelSize
        canvas.drawText(slot.label, slot.labelX, slot.labelY, textPaint)

        // フリックヒント（事前計算済みの座標にそのまま描く）
        for (d in 0 until 4) {
            val sym = slot.hintText[d] ?: continue
            val p = if (slot.hintAccent[d]) hintAccentPaint else hintPaint
            if (d == FlickDirection.LEFT.ordinal || d == FlickDirection.RIGHT.ordinal) {
                p.textSize = hintSize * SIDE_HINT_SCALE
                canvas.drawText(sym, slot.hintX[d], slot.hintY[d], p)
                p.textSize = hintSize
            } else {
                canvas.drawText(sym, slot.hintX[d], slot.hintY[d], p)
            }
        }
    }

    /**
     * キーの境目の線。段の境目には端から端まで横の線を引き（いちばん上は候補バーとの境目）、
     * 段の中のキーの境目には、上下を少し短くした縦の線を引く。左右に余白のある段は、その段の両端にも引く
     */
    private fun drawGrid(canvas: Canvas) {
        val w = width.toFloat()
        val half = linePaint.strokeWidth / 2
        val leftLimit = paddingLeft + 0.5f
        val rightLimit = w - paddingRight - 0.5f
        for (i in 0 until keySlots.size) {
            val slot = keySlots[i]
            val r = slot.rect
            val inset = r.height() * verticalLineInset
            if (slot.rowStart) canvas.drawLine(0f, r.top + half, w, r.top + half, linePaint)
            // 左の線：段の途中のキーと、左に余白がある段の先頭のキー
            if (!slot.rowStart || r.left > leftLimit) canvas.drawLine(r.left, r.top + inset, r.left, r.bottom - inset, linePaint)
            // 右に余白がある段の最後のキーは、右にも線
            if (slot.rowEnd && r.right < rightLimit) canvas.drawLine(r.right, r.top + inset, r.right, r.bottom - inset, linePaint)
        }
    }

    /** 押下中キーのハイライト矩形の上に、そのキーに接する罫線だけを重ね描きする */
    private fun drawPressedKeyGrid(canvas: Canvas, slot: KeySlot) {
        val r = slot.rect
        val half = linePaint.strokeWidth / 2
        val leftLimit = paddingLeft + 0.5f
        val rightLimit = width.toFloat() - paddingRight - 0.5f
        val inset = r.height() * verticalLineInset
        canvas.drawLine(r.left, r.top + half, r.right, r.top + half, linePaint)
        if (!slot.rowStart || r.left > leftLimit) canvas.drawLine(r.left, r.top + inset, r.left, r.bottom - inset, linePaint)
        if (!slot.rowEnd || r.right < rightLimit) canvas.drawLine(r.right, r.top + inset, r.right, r.bottom - inset, linePaint)
    }

    /** 最後に句読点（、。,.?!）を打った時刻。ほかを打ったら 0 */
    private var punctuatedAt = 0L

    private fun isPunctuation(s: String) = s in PUNCTUATION

    /**
     * モード（かな＝全角記号、英字＝半角記号）に合わせて表示・入力するフリック記号。
     * Shift を押しているあいだは、かな入力でも英字入力と同じ記号（半角）にする
     */
    private fun flickSymbol(key: Key, dir: FlickDirection): String? {
        val raw = (key.action as? KeyAction.Text)?.let { flickMap.get(it.c, dir) } ?: return null
        return FlickMap.resolveSymbol(raw, kanaSymbols)
    }

    /** 記号をかな入力の形（全角・日本語の記号）にするか。Shift・CapsLock・英字続きのあいだは半角にする */
    private val kanaSymbols: Boolean get() = mode == Mode.KANA && !symbolShift && !capsLock && !halfWidthRun

    /** 文字キーを押している間だけ、キーの上に吹き出しを出す */
    private fun updatePreview() {
        val t = pressed.get(previewPointer)
        val text = t?.key?.action as? KeyAction.Text
        if (t == null || text == null || !previewEnabled) {
            preview.hide()
            return
        }
        if (keyVisualsDirty && keySlots.isNotEmpty()) computeKeyVisuals()
        val slot = slotOf(t.key) ?: return
        previewFlicks.clear()
        if (!t.retargeting) {
            for (dir in FlickDirection.entries) {
                val sym = slot.hintText[dir.ordinal]
                if (sym != null) previewFlicks[dir] = sym
            }
        }
        val main = t.dir?.let { previewFlicks[it] } ?: slot.label
        preview.show(slot.rect, rowHeightPx, main, previewFlicks, t.dir)
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        if (visibility != VISIBLE) preview.hide()
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        if (visibility != VISIBLE) preview.detach()
    }

    override fun onDetachedFromWindow() {
        preview.detach()
        releaseStaticCache()
        super.onDetachedFromWindow()
    }

    private fun slotOf(key: Key): KeySlot? {
        for (i in 0 until keySlots.size) {
            val s = keySlots[i]
            if (s.key == key) return s
        }
        return null
    }

    private fun labelOf(a: KeyAction): String = when (a) {
        is KeyAction.Text -> when {
            symbolShift && !a.c.isLetter() ->
                FlickMap.resolveSymbol(FlickMap.shiftSymbol(a.c) ?: a.c.toString(), kanaSymbols)
            kanaSymbols && a.c == '-' -> "ー"
            kanaSymbols && a.c == ',' -> "、"
            kanaSymbols && a.c == '.' -> "。"
            (shifted || capsLock) && a.c.isLetter() -> a.c.uppercaseChar().toString()
            else -> a.c.toString()
        }
        is KeyAction.Symbol -> a.text
        KeyAction.Backspace -> "⌫"
        KeyAction.Shift -> if (capsLock) "⇪" else "⇧"
        KeyAction.Space -> when {
            inserting -> "挿入終了"
            converting -> "変換"
            mode == Mode.KANA && !shifted && !capsLock && !halfWidthRun -> "空白"
            else -> "space"
        }
        KeyAction.Enter -> enterLabel
        KeyAction.ToggleMode -> if (mode == Mode.KANA) "あ→A" else "A→あ"
        is KeyAction.Arrow -> when (a.dir) {
            FlickDirection.LEFT -> "◀"
            FlickDirection.RIGHT -> "▶"
            FlickDirection.UP -> "▲"
            FlickDirection.DOWN -> "▼"
        }
        is KeyAction.CursorMove, KeyAction.ImePicker, KeyAction.Emoji -> ""
    }

    private fun keyAt(x: Float, y: Float): Key? {
        for (i in 0 until keySlots.size) {
            val s = keySlots[i]
            if (s.rect.contains(x, y)) return s.key
        }
        // 端のすき間で外れたときは一番近い段・列を使う
        var best: Key? = null
        var bestDist = Float.MAX_VALUE
        for (i in 0 until keySlots.size) {
            val s = keySlots[i]
            val r = s.rect
            val dx = x - x.coerceIn(r.left, r.right)
            val dy = y - y.coerceIn(r.top, r.bottom)
            val d2 = dx * dx + dy * dy
            if (d2 < bestDist) {
                bestDist = d2
                best = s.key
            }
        }
        return best
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        val i = e.actionIndex
        val id = e.getPointerId(i)
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                val key = keyAt(e.getX(i), e.getY(i)) ?: return true
                pressed.put(id, Touch(key, e.getX(i), e.getY(i), e.eventTime))
                previewPointer = id
                updatePreview()
                feedback(key)
                if (key.action == KeyAction.Backspace) startRepeat(key.action)
                // 矢印キーは離したときに動かす（上下フリックを見分けるため）。長押しすると連続して動く
                if (key.action is KeyAction.Arrow) {
                    repeatPointer = id
                    repeatAction = key.action
                    handler.postDelayed(repeatRunnable, REPEAT_START_MS)
                }
                if (key.action == KeyAction.Space) {
                    handler.removeCallbacks(spaceLongPress)
                    spaceLongPressPointer = id
                    handler.postDelayed(spaceLongPress, SPACE_LONG_PRESS_MS)
                }
                invalidate()
            }
            MotionEvent.ACTION_MOVE -> {
                var changed = false
                for (p in 0 until e.pointerCount) {
                    val t = pressed.get(e.getPointerId(p)) ?: continue
                    if (t.key.action == KeyAction.Space) {
                        moveCursorBySpace(t, e.getX(p), e.getY(p))
                        continue
                    }
                    if (t.key.action is KeyAction.Arrow) {
                        // 上下に動かしたら連続移動はやめ、離したときに上下へ動かす
                        if (arrowVertical(t, e.getX(p), e.getY(p)) != null && !t.consumed) stopRepeat()
                        continue
                    }
                    if (updateRetarget(t, e.getX(p), e.getY(p), e.eventTime)) {
                        watchRest(e.getPointerId(p), t, e.getX(p), e.getY(p))
                        changed = true
                        continue
                    }
                    if (t.retargeting) {
                        watchRest(e.getPointerId(p), t, e.getX(p), e.getY(p))
                        continue
                    }
                    val dir = flickDirection(t, e.getX(p), e.getY(p), e.eventTime)
                    if (dir != t.dir) {
                        t.dir = dir
                        changed = true
                    }
                }
                if (changed) {
                    updatePreview()
                    invalidate()
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP -> {
                val t = pressed.get(id)
                pressed.remove(id)
                if (id == anchorPointer) {
                    handler.removeCallbacks(anchorRunnable)
                    anchorPointer = -1
                }
                if (id == previewPointer) {
                    previewPointer = -1
                    preview.hide()
                }
                if (t?.key?.action == KeyAction.Space) handler.removeCallbacks(spaceLongPress)
                if (t != null && !t.consumed) {
                    val symbol = if (t.retargeting) null else flickDirection(t, e.getX(i), e.getY(i), e.eventTime)?.let { flickSymbol(t.key, it) }
                    val shiftedSymbol = if (symbol == null && symbolShift) {
                        (t.key.action as? KeyAction.Text)?.takeIf { !it.c.isLetter() }
                            ?.let { FlickMap.shiftSymbol(it.c) }?.let { FlickMap.resolveSymbol(it, kanaSymbols) }
                    } else null
                    lastTapAlternatives = if (!t.retargeting && symbol == null && shiftedSymbol == null) {
                        neighborAlternatives(t.key, t.x0, t.y0)
                    } else {
                        emptyList()
                    }
                    when {
                        t.key.action == KeyAction.Backspace -> stopRepeat()
                        t.key.action is KeyAction.Arrow -> {
                            stopRepeat()
                            listener(arrowVertical(t, e.getX(i), e.getY(i))?.let { KeyAction.Arrow(it) } ?: t.key.action)
                        }
                        symbol != null -> listener(KeyAction.Symbol(symbol))
                        shiftedSymbol != null -> listener(KeyAction.Symbol(shiftedSymbol))
                        else -> listener(t.key.action)
                    }
                    // 句読点（、。,.?!）を打ったら、しばらくは次の句読点を短いフリックで打てるようにする。ほかを打ったらやめる
                    val typed = symbol ?: shiftedSymbol ?: (t.key.action as? KeyAction.Text)?.c?.toString()
                    punctuatedAt = if (typed != null && isPunctuation(typed)) e.eventTime else 0L
                } else if (t?.key?.action is KeyAction.Arrow) {
                    stopRepeat()
                }
                invalidate()
            }
            MotionEvent.ACTION_CANCEL -> {
                pressed.clear()
                handler.removeCallbacks(anchorRunnable)
                anchorPointer = -1
                previewPointer = -1
                preview.hide()
                stopRepeat()
                handler.removeCallbacks(spaceLongPress)
                invalidate()
            }
        }
        return true
    }

    /**
     * フリックの判定。そのキーに記号が割り当てられている方向だけを候補にし、指の動きに一番近い方向を選ぶ
     * （斜めにずれても、割り当てのない方向として捨てない）。
     *
     * - 距離が [flickThresholdPx] 以上で、触れてから [flickMinDurationMs] 以上たっていればフリック
     * - はっきり長く動かしたとき（距離が [LONG_FLICK_RATIO] 倍以上）は、素早くてもフリック
     * 速く打ったときに離す瞬間に少し滑るだけの動きは、距離が短く時間も短いので、ここで弾かれる
     */
    private fun flickDirection(t: Touch, x: Float, y: Float, now: Long): FlickDirection? {
        val dx = x - t.x0
        val dy = y - t.y0
        var best: FlickDirection? = null
        var bestAlong = 0f
        for (dir in FlickDirection.entries) {
            if (flickSymbol(t.key, dir) == null) continue
            val along = when (dir) {
                FlickDirection.UP -> -dy
                FlickDirection.DOWN -> dy
                FlickDirection.LEFT -> -dx
                FlickDirection.RIGHT -> dx
            }
            if (along > bestAlong) {
                bestAlong = along
                best = dir
            }
        }
        if (best == null) return null
        // 句読点を打った直後（[PUNCTUATION_GRACE_MS] 以内）に句読点へのフリックなら、短く動かしただけでも句読点にする
        val quick = punctuatedAt != 0L && now - punctuatedAt < PUNCTUATION_GRACE_MS &&
            flickSymbol(t.key, best)?.let(::isPunctuation) == true
        val threshold = if (quick) flickThresholdPx * PUNCTUATION_FLICK_RATIO else flickThresholdPx
        // その方向からのずれが 60 度以内なら、動かした距離そのもので測る。それより外れていれば、その方向の成分だけで測る
        val total = kotlin.math.hypot(dx, dy)
        val distance = if (bestAlong >= total * 0.5f) total else bestAlong
        val longEnough = distance >= threshold && (quick || now - t.downAt >= flickMinDurationMs)
        val clearlyLong = distance >= flickThresholdPx * LONG_FLICK_RATIO
        return if (longEnough || clearlyLong) best else null
    }

    /** 打ち直しの途中で指を止めている指 */
    private var anchorPointer = -1
    private val anchorRunnable = Runnable {
        val t = pressed.get(anchorPointer) ?: return@Runnable
        if (!t.retargeting) return@Runnable
        // 記号のないキーでは、止めても何も変わらない
        if (FlickDirection.entries.none { flickSymbol(t.key, it) != null }) return@Runnable
        // 止めた位置を、そのキーを押し始めた位置にする。ここから動かせばそのキーのフリック
        t.retargeting = false
        t.anchored = true
        t.x0 = t.restX
        t.y0 = t.restY
        t.downAt = SystemClock.uptimeMillis()
        t.movedAt = 0L
        t.dir = null
        if (vibrate) performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
        updatePreview()
        invalidate()
    }

    /** 打ち直しの途中で指が止まったかを見る。動いたら止めた位置を取り直し、待ち直す */
    private fun watchRest(id: Int, t: Touch, x: Float, y: Float) {
        if (!t.retargeting) return
        if (anchorPointer == id && kotlin.math.hypot(x - t.restX, y - t.restY) < dp(ANCHOR_SLOP_DP)) return
        t.restX = x
        t.restY = y
        anchorPointer = id
        handler.removeCallbacks(anchorRunnable)
        handler.postDelayed(anchorRunnable, ANCHOR_MS)
    }

    /**
     * 英字キーをタップした位置から、周り8方向の英字キーを押したかもしれない候補を作る。
     * 距離はキーの幅・高さで割って測る。押した位置が押したキーの中心に近いほど、隣のキーの重みを大きく（起きにくく）する。
     * 境目を押したときは 3 前後、真ん中を押したときの上下左右は 7 前後（辞書の濁点の付け忘れと同じ尺度）
     */
    private fun neighborAlternatives(key: Key, x: Float, y: Float): List<KeyAlt> {
        val c = (key.action as? KeyAction.Text)?.c ?: return emptyList()
        if (c !in 'a'..'z') return emptyList()
        val rect = slotOf(key)?.rect ?: return emptyList()
        val w = rect.width().coerceAtLeast(1f)
        val h = rect.height().coerceAtLeast(1f)
        fun dist2(r: RectF): Float {
            val dx = (x - r.centerX()) / w
            val dy = (y - r.centerY()) / h
            return dx * dx + dy * dy
        }
        val own = dist2(rect)
        val out = ArrayList<KeyAlt>()
        for (i in 0 until keySlots.size) {
            val slot = keySlots[i]
            val other = (slot.key.action as? KeyAction.Text)?.c ?: continue
            if (other !in 'a'..'z' || other == c) continue
            val r = slot.rect
            // 周り8方向：中心どうしが横に1.6キー、縦に1.2段の範囲
            if (kotlin.math.abs(r.centerX() - rect.centerX()) > w * 1.6f) continue
            if (kotlin.math.abs(r.centerY() - rect.centerY()) > h * 1.2f) continue
            val cost = (NEIGHBOR_BASE_COST + NEIGHBOR_DISTANCE_COST * (dist2(r) - own))
                .coerceIn(NEIGHBOR_MIN_COST, NEIGHBOR_MAX_COST)
            out += KeyAlt(other, cost)
        }
        return out
    }

    /**
     * 指を滑らせての打ち直し。文字キー（英字・数字・そのまま打てる記号）どうしでだけ働く。
     * 指が別の文字キーの上にあり、次のどれかなら、そのキーに打ち直す（離すとそのキーの文字が入る）:
     * - 動かした向きに、押したキーの記号が割り当てられていない
     * - 指を止めてから動かした（触れてから [RETARGET_DWELL_MS] 以上たって動き始めた）。押し間違いは吹き出しを見て気づくため
     * - 記号のある向きでも、[retargetDistancePx] 以上動かした（設定で変えられる）
     * 一度打ち直しになったら、離すまで指の下の文字キーを追いかける。キーが変わったことを振動で知らせる。
     * 表示を変えたら true
     */
    private fun updateRetarget(t: Touch, x: Float, y: Float, now: Long): Boolean {
        if (t.key.action !is KeyAction.Text) return false
        val dx = x - t.x0
        val dy = y - t.y0
        val distance = kotlin.math.hypot(dx, dy)
        if (t.movedAt == 0L) {
            if (distance < dp(RETARGET_SLOP_DP)) return false
            t.movedAt = now
        }
        val under = keyAt(x, y)?.takeIf { it.action is KeyAction.Text } ?: return false
        if (under == t.key) return false
        if (!t.retargeting) {
            // 動かした向き。記号のある向きから [DIAGONAL_TOLERANCE_DEG] 度以内なら、その向きとみなす
            // （上下の記号を斜めぎみにフリックして横にずれても、隣のキーに打ち直さない）
            fun along(d: FlickDirection) = when (d) {
                FlickDirection.UP -> -dy
                FlickDirection.DOWN -> dy
                FlickDirection.LEFT -> -dx
                FlickDirection.RIGHT -> dx
            }
            val assigned = FlickDirection.entries.filter { flickSymbol(t.key, it) != null }.maxByOrNull { along(it) }
                ?.takeIf { along(it) >= distance * DIAGONAL_COS }
            val dir = assigned ?: if (kotlin.math.abs(dx) >= kotlin.math.abs(dy)) {
                if (dx < 0) FlickDirection.LEFT else FlickDirection.RIGHT
            } else {
                if (dy < 0) FlickDirection.UP else FlickDirection.DOWN
            }
            // 打ち直しの途中で止めたキーからは、止めて待つ判定を使わない（待ってからフリックしても記号になる）
            val allowed = flickSymbol(t.key, dir) == null ||
                (!t.anchored && t.movedAt - t.downAt >= RETARGET_DWELL_MS) ||
                distance >= maxOf(retargetDistancePx, flickThresholdPx)
            if (!allowed) return false
            t.retargeting = true
            t.dir = null
        }
        t.key = under
        feedback(under)
        return true
    }

    /** 空白キーを左右になぞると、一定距離ごとにカーソルを1文字動かす。少しでも動いたら空白は入れない */
    private fun moveCursorBySpace(t: Touch, x: Float, y: Float) {
        if (!spaceCursor) return
        if (!t.consumed && kotlin.math.abs(x - t.x0) < flickThresholdPx) return
        if (!t.consumed) {
            t.consumed = true
            handler.removeCallbacks(spaceLongPress)
            t.cursorX = t.x0
        }
        val step = dp(CURSOR_STEP_DP)
        var moved = 0
        while (x - t.cursorX >= step) { t.cursorX += step; moved++ }
        while (t.cursorX - x >= step) { t.cursorX -= step; moved-- }
        if (moved != 0) {
            // 動かす前に確かめる（動かしたあとでは、端にいたのかが分からない）
            val first = !t.cursorMoved
            t.cursorMoved = true
            val canMove = canMoveCursor(moved, first)
            listener(KeyAction.CursorMove(moved, first))
            if (vibrate && canMove) performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
        }
    }

    private var spaceLongPressPointer = -1
    private val spaceLongPress = Runnable {
        val t = pressed.get(spaceLongPressPointer) ?: return@Runnable
        if (t.consumed) return@Runnable
        t.consumed = true
        if (vibrate) performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        listener(KeyAction.ImePicker)
    }

    private fun feedback(key: Key) {
        if (vibrate) performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
        if (sound) {
            val fx = when (key.action) {
                KeyAction.Backspace -> AudioManager.FX_KEYPRESS_DELETE
                KeyAction.Space -> AudioManager.FX_KEYPRESS_SPACEBAR
                KeyAction.Enter -> AudioManager.FX_KEYPRESS_RETURN
                else -> AudioManager.FX_KEYPRESS_STANDARD
            }
            audio?.playSoundEffect(fx, -1f)
        }
    }

    /** 矢印キーを上下にフリックしたか。上下でなければ null */
    private fun arrowVertical(t: Touch, x: Float, y: Float): FlickDirection? {
        val dx = x - t.x0
        val dy = y - t.y0
        if (kotlin.math.abs(dy) < flickThresholdPx || kotlin.math.abs(dy) < kotlin.math.abs(dx)) return null
        return if (dy < 0) FlickDirection.UP else FlickDirection.DOWN
    }

    private var repeatAction: KeyAction = KeyAction.Backspace
    private var repeatPointer = -1
    private val repeatRunnable = object : Runnable {
        override fun run() {
            // 矢印キーで連続移動したら、離したときにはもう動かさない
            pressed.get(repeatPointer)?.takeIf { repeatAction is KeyAction.Arrow }?.consumed = true
            listener(repeatAction)
            handler.postDelayed(this, REPEAT_INTERVAL_MS)
        }
    }

    private fun startRepeat(action: KeyAction) {
        repeatAction = action
        listener(action) // 押した瞬間に1回
        handler.postDelayed(repeatRunnable, REPEAT_START_MS)
    }

    private fun stopRepeat() {
        handler.removeCallbacks(repeatRunnable)
    }

    private fun dp(v: Float) = v * resources.displayMetrics.density

    companion object {
        private val GLYPH_CENTERED = setOf("、", "。", "，", "．", "・")
        /** 英字入力で同じキーに出る記号。かな入力ではこの記号と同じ位置に描く */
        private val ASCII_COUNTERPART = mapOf("、" to ",", "，" to ",", "。" to ".", "．" to ".")
        private const val REPEAT_START_MS = 400L
        private const val REPEAT_INTERVAL_MS = 50L
        private const val SPACE_LONG_PRESS_MS = 500L
        /** この倍率以上動かしたら、触れてからの時間に関係なくフリックにする */
        /** 句読点を打ってから、次の句読点を短いフリックで打てる時間 */
        private const val PUNCTUATION_GRACE_MS = 3000L
        /** そのあいだの、句読点へのフリックの距離（ふだんの距離に掛ける割合） */
        private const val PUNCTUATION_FLICK_RATIO = 0.4f
        private val PUNCTUATION = setOf("、", "。", ",", ".", "，", "．", "?", "？", "!", "！")
        /** 記号の向きとみなす、記号のある向きからのずれ（度）。上下の記号を斜めにフリックしたときに、隣のキーに打ち直さない範囲 */
        private const val DIAGONAL_TOLERANCE_DEG = 55.0
        private val DIAGONAL_COS = kotlin.math.cos(Math.toRadians(DIAGONAL_TOLERANCE_DEG)).toFloat()
        private const val LONG_FLICK_RATIO = 1.5f
        /** これより小さい指の動きでは打ち直しにしない（キーの境目を押したときの揺れ） */
        private const val RETARGET_SLOP_DP = 10f
        /** 隣のキーの打ち間違いの重み（[neighborAlternatives]） */
        private const val NEIGHBOR_BASE_COST = 3f
        private const val NEIGHBOR_DISTANCE_COST = 4f
        private const val NEIGHBOR_MIN_COST = 2.5f
        private const val NEIGHBOR_MAX_COST = 9f
        /** 触れてからこれ以上止めてから動かしたら、記号のある向きでも打ち直し */
        private const val RETARGET_DWELL_MS = 250L
        /** 打ち直しの途中で、この時間指を止めたら、そのキーの記号をフリックで打てるようにする */
        private const val ANCHOR_MS = 350L
        /** 指を止めたとみなす揺れの範囲 */
        private const val ANCHOR_SLOP_DP = 6f
        private const val CURSOR_STEP_DP = 12f
        /** 左右のフリックの記号の大きさ（上下の記号に対する倍率） */
        private const val SIDE_HINT_SCALE = 0.72f
        /** 上下のフリックの記号の形の端と、キーの左端・上端・下端との距離（dp） */
        private const val HINT_EDGE_DP = 3.5f
        /** 左右のフリックの記号の形の端と、キーの左右の端との距離（dp） */
        private const val SIDE_HINT_EDGE_DP = 1.5f
    }
}
