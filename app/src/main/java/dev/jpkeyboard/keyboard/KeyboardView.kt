package dev.jpkeyboard.keyboard

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.util.SparseArray
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import dev.jpkeyboard.R

/**
 * キーを描いてタッチを受けるだけのビュー。何を入力するかは [listener] 側（IME サービス）が決める。
 * 複数の指を同時に扱い、文字キーは指を離したときに確定する（あとでフリックを足すため）。
 */
@SuppressLint("ViewConstructor")
class KeyboardView(
    context: Context,
    private val listener: (KeyAction) -> Unit,
) : View(context) {

    enum class Mode { KANA, ALPHA }

    // 表示に関わる値は、変わったときだけ描き直す（打つたびに同じ値が入る）
    var mode: Mode = Mode.KANA
        set(value) { if (field != value) { field = value; invalidate() } }
    var shifted: Boolean = false
        set(value) { if (field != value) { field = value; invalidate() } }
    /** Shift の2回押しで大文字を固定 */
    var capsLock: Boolean = false
        set(value) { if (field != value) { field = value; invalidate() } }

    /** 入力中（変換中）なら、空白キーの表示を「変換」にする */
    var converting: Boolean = false
        set(value) { if (field != value) { field = value; invalidate() } }
    var enterLabel: String = "改行"
        set(value) { if (field != value) { field = value; invalidate() } }

    /** 1段の高さ（px）。設定で変えられるようにする。 */
    var rowHeightPx: Int = dp(52f).toInt()
        set(value) { if (field != value) { field = value; requestLayout() } }

    /** フリックの割り当て */
    var flickMap: FlickMap = FlickMap.DEFAULT
        set(value) { if (field !== value) { field = value; invalidate() } }

    /** これ以上指が動いたらフリックとみなす距離（px）。速く打つと意図しないフリックが起きやすいので調整できるようにする */
    var flickThresholdPx: Float = dp(24f)

    /**
     * 触れてからこの時間（ms）が過ぎるまでは、指が動いてもフリックにしない。
     * 速く打ったときの誤フリックは、離す瞬間に少し滑るだけで触れている時間が短いので、これで弾ける
     */
    var flickMinDurationMs: Long = 70

    var vibrate = true
    var sound = false
    var previewEnabled = true
    /** 空白キーをなぞってカーソルを動かす */
    var spaceCursor = true
    /** キーの文字の大きさ（1.0 が標準） */
    var textScale = 1f
        set(value) { if (field != value) { field = value; invalidate() } }

    private val audio = context.getSystemService(AudioManager::class.java)

    /** 指1本ぶんの状態 */
    private class Touch(val key: Key, val x0: Float, val y0: Float, val downAt: Long) {
        var dir: FlickDirection? = null
        /** 空白キーのなぞり・長押しなどで使い切った（離しても文字を入れない） */
        var consumed = false
        /** 空白キーのなぞりで、最後にカーソルを動かした位置 */
        var cursorX = x0
    }

    private val keyRects = ArrayList<Pair<Key, RectF>>()
    private val preview = KeyPreview(this)
    /** 吹き出しを出している指 */
    private var previewPointer = -1
    private val pressed = SparseArray<Touch>() // pointerId -> 押しているキー
    private val handler = Handler(Looper.getMainLooper())

    private val keyPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = context.getColor(R.color.key_bg) }
    private val funcKeyPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = context.getColor(R.color.func_key_bg) }
    private val pressedPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = context.getColor(R.color.key_pressed) }
    private val enterPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = context.getColor(R.color.key_enter) }
    private val keyTextColor = context.getColor(R.color.key_text)
    private val enterTextColor = context.getColor(R.color.key_enter_text)
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = context.getColor(R.color.key_text)
        textAlign = Paint.Align.CENTER
    }
    private val hintPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = context.getColor(R.color.key_hint)
        textAlign = Paint.Align.CENTER
    }
    private val glyphBounds = Rect()
    private val asciiBounds = Rect()
    /** 改行キーの曲がった矢印。送信・検索などのときは文字のまま */
    private val returnIcon = context.getDrawable(R.drawable.ic_keyboard_return)!!.mutate()
    private val keyGap = dp(3f)
    private val keyRadius = dp(6f)

    init {
        setBackgroundColor(context.getColor(R.color.keyboard_bg))
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        val h = rowHeightPx * KeyboardLayout.rows.size + paddingTop + paddingBottom
        setMeasuredDimension(w, h)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        keyRects.clear()
        val usableW = (w - paddingLeft - paddingRight).toFloat()
        var y = paddingTop.toFloat()
        for (row in KeyboardLayout.rows) {
            val total = row.sumOf { it.weight.toDouble() }.toFloat()
            var x = paddingLeft.toFloat()
            for (key in row) {
                val kw = usableW * key.weight / total
                keyRects += key to RectF(x, y, x + kw, y + rowHeightPx)
                x += kw
            }
            y += rowHeightPx
        }
    }

    override fun onDraw(canvas: Canvas) {
        hintPaint.textSize = rowHeightPx * 0.2f
        for ((key, r) in keyRects) {
            val touch = touchOn(key)
            val paint = when {
                touch != null -> pressedPaint
                key.action is KeyAction.Text || key.action == KeyAction.Space -> keyPaint
                key.action == KeyAction.Enter -> enterPaint
                key.action == KeyAction.Shift && (shifted || capsLock) -> pressedPaint
                else -> funcKeyPaint
            }
            canvas.drawRoundRect(
                r.left + keyGap, r.top + keyGap, r.right - keyGap, r.bottom - keyGap,
                keyRadius, keyRadius, paint,
            )
            val label = labelOf(key.action)
            textPaint.color = if (key.action == KeyAction.Enter && touch == null) enterTextColor else keyTextColor
            if (key.action == KeyAction.Enter && label == RETURN_LABEL) {
                // 改行は文字ではなく、よくある曲がった矢印で描く
                val size = (rowHeightPx * textScale * 0.42f).toInt()
                val cx = r.centerX().toInt()
                val cy = r.centerY().toInt()
                returnIcon.setBounds(cx - size / 2, cy - size / 2, cx + size / 2, cy + size / 2)
                returnIcon.setTint(textPaint.color)
                returnIcon.draw(canvas)
                continue
            }
            // キーの幅に収まらない文字（「あ→A」など）は縮めて描く
            val isChar = key.action is KeyAction.Text
            val base = rowHeightPx * textScale * (if (isChar) 0.44f else 0.34f)
            val maxW = r.width() - keyGap * 2 - dp(6f)
            textPaint.textSize = base
            val w = textPaint.measureText(label)
            if (w > maxW) textPaint.textSize = base * maxW / w
            val ascii = ASCII_COUNTERPART[label]
            if (ascii != null) {
                // 「、」「。」は、英字入力の「,」「.」と同じ位置に描く（切り替えたときに記号の位置がずれないように）。
                // 「,」「.」をふつうに描いたときの形の中心に、「、」「。」の形の中心を合わせる
                val baseline = r.centerY() - (textPaint.descent() + textPaint.ascent()) / 2
                textPaint.getTextBounds(ascii, 0, ascii.length, asciiBounds)
                val targetX = r.centerX() + asciiBounds.exactCenterX() - textPaint.measureText(ascii) / 2
                val targetY = baseline + asciiBounds.exactCenterY()
                textPaint.getTextBounds(label, 0, label.length, glyphBounds)
                canvas.drawText(label, targetX - glyphBounds.exactCenterX() + textPaint.measureText(label) / 2,
                    targetY - glyphBounds.exactCenterY(), textPaint)
            } else if (label in GLYPH_CENTERED) {
                // 「・」などはフォントの中で寄っているので、実際に描かれる形の中心をキーの中心に合わせる
                textPaint.getTextBounds(label, 0, label.length, glyphBounds)
                canvas.drawText(label, r.centerX() - glyphBounds.exactCenterX() + textPaint.measureText(label) / 2,
                    r.centerY() - glyphBounds.exactCenterY(), textPaint)
            } else {
                val baseline = r.centerY() - (textPaint.descent() + textPaint.ascent()) / 2
                canvas.drawText(label, r.centerX(), baseline, textPaint)
            }
            drawHints(canvas, key, r)
        }
    }

    /** 割り当てを一画面で見られるよう、上フリックの記号を左上、下を左下、左右を左右の端に小さく出す */
    private fun drawHints(canvas: Canvas, key: Key, r: RectF) {
        val up = flickSymbol(key, FlickDirection.UP)
        val down = flickSymbol(key, FlickDirection.DOWN)
        val x = r.left + keyGap + hintPaint.textSize * 0.8f
        if (up != null) canvas.drawText(up, x, r.top + keyGap - hintPaint.ascent() + dp(1f), hintPaint)
        if (down != null) canvas.drawText(down, x, r.bottom - keyGap - hintPaint.descent() - dp(1f), hintPaint)
        // 左右のフリックは、キーの左右の端の真ん中に出す
        val midY = r.centerY() - (hintPaint.descent() + hintPaint.ascent()) / 2
        flickSymbol(key, FlickDirection.RIGHT)?.let {
            canvas.drawText(it, r.right - keyGap - hintPaint.textSize * 0.7f, midY, hintPaint)
        }
        flickSymbol(key, FlickDirection.LEFT)?.let {
            canvas.drawText(it, r.left + keyGap + hintPaint.textSize * 0.7f, midY, hintPaint)
        }
    }

    private fun flickSymbol(key: Key, dir: FlickDirection): String? =
        (key.action as? KeyAction.Text)?.let { flickMap.get(it.c, dir) }

    /** 文字キーを押している間だけ、キーの上に吹き出しを出す */
    private fun updatePreview() {
        val t = pressed.get(previewPointer)
        val text = t?.key?.action as? KeyAction.Text
        if (t == null || text == null || !previewEnabled) {
            preview.hide()
            return
        }
        val rect = keyRects.firstOrNull { it.first == t.key }?.second ?: return
        val flicks = FlickDirection.entries.mapNotNull { d -> flickSymbol(t.key, d)?.let { d to it } }.toMap()
        val main = t.dir?.let { flicks[it] } ?: labelOf(text)
        preview.show(rect, rowHeightPx, main, flicks, t.dir)
    }

    override fun onDetachedFromWindow() {
        preview.hide()
        super.onDetachedFromWindow()
    }

    private fun touchOn(key: Key): Touch? {
        for (i in 0 until pressed.size()) if (pressed.valueAt(i).key == key) return pressed.valueAt(i)
        return null
    }

    private fun labelOf(a: KeyAction): String = when (a) {
        is KeyAction.Text -> when {
            mode == Mode.KANA && a.c == '-' -> "ー"
            mode == Mode.KANA && a.c == ',' -> "、"
            mode == Mode.KANA && a.c == '.' -> "。"
            (shifted || capsLock) && a.c.isLetter() -> a.c.uppercaseChar().toString()
            else -> a.c.toString()
        }
        is KeyAction.Symbol -> a.text
        KeyAction.Backspace -> "⌫"
        KeyAction.Shift -> if (capsLock) "⇪" else "⇧"
        KeyAction.Space -> when {
            converting -> "変換"
            mode == Mode.KANA -> "空白"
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
        is KeyAction.CursorMove, KeyAction.ImePicker -> ""
    }

    private fun keyAt(x: Float, y: Float): Key? =
        keyRects.firstOrNull { it.second.contains(x, y) }?.first
            // 端のすき間で外れたときは一番近い段・列を使う
            ?: keyRects.minByOrNull { (_, r) ->
                val dx = (x - x.coerceIn(r.left, r.right)); val dy = (y - y.coerceIn(r.top, r.bottom))
                dx * dx + dy * dy
            }?.first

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
                if (id == previewPointer) {
                    previewPointer = -1
                    preview.hide()
                }
                if (t?.key?.action == KeyAction.Space) handler.removeCallbacks(spaceLongPress)
                if (t != null && !t.consumed) {
                    val symbol = flickDirection(t, e.getX(i), e.getY(i), e.eventTime)?.let { flickSymbol(t.key, it) }
                    when {
                        t.key.action == KeyAction.Backspace -> stopRepeat()
                        t.key.action is KeyAction.Arrow -> {
                            stopRepeat()
                            listener(arrowVertical(t, e.getX(i), e.getY(i))?.let { KeyAction.Arrow(it) } ?: t.key.action)
                        }
                        symbol != null -> listener(KeyAction.Symbol(symbol))
                        else -> listener(t.key.action)
                    }
                } else if (t?.key?.action is KeyAction.Arrow) {
                    stopRepeat()
                }
                invalidate()
            }
            MotionEvent.ACTION_CANCEL -> {
                pressed.clear()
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
        // その方向からのずれが 60 度以内なら、動かした距離そのもので測る。それより外れていれば、その方向の成分だけで測る
        val total = kotlin.math.hypot(dx, dy)
        val distance = if (bestAlong >= total * 0.5f) total else bestAlong
        val longEnough = distance >= flickThresholdPx && now - t.downAt >= flickMinDurationMs
        val clearlyLong = distance >= flickThresholdPx * LONG_FLICK_RATIO
        return if (longEnough || clearlyLong) best else null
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
            listener(KeyAction.CursorMove(moved))
            if (vibrate) performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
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
        /** 改行キーの表記が「改行」（送信・検索などではない）なら、矢印で描く */
        private const val RETURN_LABEL = "改行"
        private const val REPEAT_START_MS = 400L
        private const val REPEAT_INTERVAL_MS = 50L
        private const val SPACE_LONG_PRESS_MS = 500L
        /** この倍率以上動かしたら、触れてからの時間に関係なくフリックにする */
        private const val LONG_FLICK_RATIO = 1.5f
        private const val CURSOR_STEP_DP = 12f
    }
}
