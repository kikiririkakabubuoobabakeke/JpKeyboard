package dev.jpkeyboard.keyboard

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Shader
import android.graphics.drawable.Drawable
import java.util.Random
import kotlin.math.abs

/**
 * 紙のような細かいざらつき。
 *
 * ノイズの絵は細かい粒と、ゆるいむらの2枚だけをアプリ全体で1回作り、どの面でも繰り返して貼る
 * （打つたびに作り直さない）。粒は白と黒が半々なので、明るい地でも暗い地でも同じ絵を使える。
 * 地の明るさに合わせて濃さだけを変え、文字の読みやすさを損なわない薄さにとどめる。
 */
object Paper {
    private const val GRAIN_TILE = 160
    private const val MOTTLE_TILE = 24

    @Volatile private var grain: Bitmap? = null
    @Volatile private var mottle: Bitmap? = null

    private fun grainTile(): Bitmap = grain ?: synchronized(this) {
        grain ?: noise(GRAIN_TILE, seed = 7, spread = 2.4f).also { grain = it }
    }

    private fun mottleTile(): Bitmap = mottle ?: synchronized(this) {
        mottle ?: noise(MOTTLE_TILE, seed = 11, spread = 1.6f).also { mottle = it }
    }

    /** 白か黒の点を、正規分布の強さで並べた絵。spread が大きいほど濃い点が減る */
    private fun noise(size: Int, seed: Long, spread: Float): Bitmap {
        val rnd = Random(seed)
        val px = IntArray(size * size)
        for (i in px.indices) {
            val g = rnd.nextGaussian().toFloat()
            val a = (minOf(1f, abs(g) / spread) * 255).toInt()
            px[i] = if (g >= 0) Color.argb(a, 255, 255, 255) else Color.argb(a, 0, 0, 0)
        }
        return Bitmap.createBitmap(px, size, size, Bitmap.Config.ARGB_8888)
    }

    /** 地の明るさ（0〜255） */
    private fun luminance(color: Int): Double =
        0.299 * Color.red(color) + 0.587 * Color.green(color) + 0.114 * Color.blue(color)

    /**
     * ノイズを重ねる道具。ビューごとに1つ作って使い回す（Paint とシェーダーを持つだけで、絵は共有）。
     * background はノイズを乗せる地の色。暗い地では白い粒が見えにくいので少し濃くする
     */
    class Layer(context: Context, background: Int) {
        private val density = context.resources.displayMetrics.density
        private val dark = luminance(background) < 128

        private val grainPaint = Paint(Paint.FILTER_BITMAP_FLAG).apply {
            shader = BitmapShader(grainTile(), Shader.TileMode.REPEAT, Shader.TileMode.REPEAT).apply {
                // 1粒がおよそ 0.6dp（高密度の画面で1画素の粒は見えないので、少し大きくしてぼかす）
                val s = maxOf(1f, density * 0.6f)
                setLocalMatrix(Matrix().apply { setScale(s, s) })
            }
            alpha = if (dark) 6 else 5
        }

        private val mottlePaint = Paint(Paint.FILTER_BITMAP_FLAG).apply {
            shader = BitmapShader(mottleTile(), Shader.TileMode.REPEAT, Shader.TileMode.REPEAT).apply {
                // むらは 14dp ほどの大きさで、なめらかに広げる
                val s = density * 14f
                setLocalMatrix(Matrix().apply { setScale(s, s) })
            }
            alpha = if (dark) 2 else 2
        }

        fun draw(canvas: Canvas, left: Float, top: Float, right: Float, bottom: Float) {
            canvas.drawRect(left, top, right, bottom, mottlePaint)
            canvas.drawRect(left, top, right, bottom, grainPaint)
        }
    }

    /** 地の色にノイズを重ねた背景。キーボードまわりの面と設定画面の背景に使う */
    class PaperDrawable(context: Context, private val base: Int) : Drawable() {
        // apply の中では color が Paint 自身の色を指すので、引数は別の名前にする
        private val fill = Paint().apply { color = base }
        private val layer = Layer(context, base)

        override fun draw(canvas: Canvas) {
            val b = bounds
            canvas.drawRect(b, fill)
            layer.draw(canvas, b.left.toFloat(), b.top.toFloat(), b.right.toFloat(), b.bottom.toFloat())
        }

        override fun setAlpha(alpha: Int) {
            fill.alpha = alpha
        }

        override fun setColorFilter(colorFilter: ColorFilter?) {
            fill.colorFilter = colorFilter
        }

        @Deprecated("Deprecated in Java")
        override fun getOpacity(): Int = if (Color.alpha(base) == 255) PixelFormat.OPAQUE else PixelFormat.TRANSLUCENT
    }

    fun drawable(context: Context, color: Int): Drawable = PaperDrawable(context, color)
}
