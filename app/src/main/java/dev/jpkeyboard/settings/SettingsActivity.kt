package dev.jpkeyboard.settings

import android.annotation.SuppressLint
import android.content.SharedPreferences
import android.graphics.Color
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.fragment.app.Fragment
import androidx.fragment.app.FragmentManager
import androidx.preference.Preference
import androidx.preference.PreferenceFragmentCompat
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.color.ColorResourcesOverride
import dev.jpkeyboard.R
import dev.jpkeyboard.keyboard.KeyboardTheme

/**
 * 設定画面。各項目の画面は同じアクティビティの中で Fragment を切り替えて出す。
 * 色はいま選んでいるキーボードの色にそろえる（地・文字・線・差し色）。キーボードの色を変えたら作り直す
 */
class SettingsActivity : AppCompatActivity(), PreferenceFragmentCompat.OnPreferenceStartFragmentCallback {

    private val handler = Handler(Looper.getMainLooper())
    private val recolor = Runnable { recreate() }

    /** キーボードの色や字が変わったら、少し待ってから（続けて変わる分をまとめて）作り直す */
    private val themeListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key in Prefs.THEME_COLOR_KEYS || key == Prefs.THEME_TINT_PERCENT || key == Prefs.THEME_SYSTEM_BASE ||
            key == Prefs.KEYBOARD_FONT_LATIN || key == Prefs.KEYBOARD_FONT_JAPANESE
        ) {
            handler.removeCallbacks(recolor)
            handler.postDelayed(recolor, RECOLOR_DELAY_MS)
        }
    }
    override fun onCreate(savedInstanceState: Bundle?) {
        // 壁紙の色（Dynamic Colors）は使わず、キーボードの色にそろえる
        val keyboard = KeyboardTheme.load(this, Prefs(this))
        applyKeyboardColors(keyboard)
        super.onCreate(savedInstanceState)
        // 実機で CPU と GPU の速さを比べる（adb から --ez bench true を付けて開いたときだけ）
        runBenchmarkIfRequested(intent)
        setContentView(R.layout.activity_settings)
        // 字はキーボードで選んでいる字と同じにする（画面遷移時は初回の計測前に同期適用してちらつきを防ぐ）
        AppFonts.watch(window)
        supportFragmentManager.registerFragmentLifecycleCallbacks(
            object : FragmentManager.FragmentLifecycleCallbacks() {
                override fun onFragmentViewCreated(
                    fm: FragmentManager,
                    f: Fragment,
                    v: View,
                    savedInstanceState: Bundle?,
                ) {
                    AppFonts.apply(v)
                }
            },
            true,
        )
        // 地は紙のようなざらつきを重ねた薄い灰色（ノイズの絵はキーボードと共有）
        findViewById<android.view.View>(R.id.root).background =
            dev.jpkeyboard.keyboard.Paper.drawable(this, SettingsUi.colorSurface(this))
        val toolbar = findViewById<MaterialToolbar>(R.id.toolbar)
        setSupportActionBar(toolbar)
        // 見出しの文字と戻るの矢印、上のステータスバーのアイコンも、キーボードの地と文字の色に合わせる
        toolbar.setTitleTextColor(keyboard.text)
        // 題名は真ん中に。戻るは、まとまりと同じ面のまるいボタン
        toolbar.isTitleCentered = true
        WindowCompat.getInsetsController(window, window.decorView).isAppearanceLightStatusBars = !isDark(keyboard.background)
        if (savedInstanceState == null) {
            supportFragmentManager.beginTransaction().replace(R.id.container, SettingsFragment()).commit()
            openSymbolTagsIfRequested(intent)
        }
        supportFragmentManager.addOnBackStackChangedListener { updateTitle() }
        toolbar.setNavigationOnClickListener { onBackPressedDispatcher.onBackPressed() }
        updateTitle()
        getSharedPreferences(Prefs.NAME, MODE_PRIVATE).registerOnSharedPreferenceChangeListener(themeListener)
    }

    override fun onDestroy() {
        getSharedPreferences(Prefs.NAME, MODE_PRIVATE).unregisterOnSharedPreferenceChangeListener(themeListener)
        handler.removeCallbacks(recolor)
        super.onDestroy()
    }

    /**
     * 画面の配色（テーマの色の資源）を、キーボードの色から作った色で置き換える。地・文字・線・差し色のほか、
     * 端末の文字の色（項目の一覧などが使う）も置き換えるので、端末の明るい・暗いの表示によらずキーボードの色になる
     */
    @SuppressLint("RestrictedApi")
    private fun applyKeyboardColors(t: KeyboardTheme) {
        val bg = t.background
        val fg = t.text
        val mix = KeyboardTheme::mix
        val colors = mapOf(
            R.color.sync_background to bg,
            // まとまり（角の丸い面）とダイアログの地。地より少し明るくして浮かせる
            R.color.sync_surface_container to cardColor(t),
            R.color.sync_surface_variant to mix(bg, fg, 0.06f),
            R.color.sync_on_surface to fg,
            R.color.sync_on_surface_variant to t.hint,
            R.color.sync_outline to t.strongLine,
            R.color.sync_outline_variant to mix(bg, fg, 0.12f),
            R.color.sync_selection to mix(bg, fg, 0.22f),
            R.color.sync_primary to t.accent,
            R.color.sync_on_primary to t.accentText,
            R.color.sync_primary_container to mix(bg, t.accent, 0.18f),
            R.color.sync_on_primary_container to fg,
        )
        // 置き換えるのは暗い側の無い sync_* の色。テーマの色をそれに向け直す
        if (ColorResourcesOverride.getInstance()?.applyIfPossible(this, colors) == true) {
            theme.applyStyle(R.style.ThemeOverlay_LiConve_KeyboardColors, true)
        }
    }

    /** まとまりの面の色。明るい地なら白に寄せ、暗い地なら文字の色に少し寄せて、地から浮いて見せる */
    private fun cardColor(t: KeyboardTheme): Int =
        if (isDark(t.background)) KeyboardTheme.mix(t.background, t.text, 0.08f) else KeyboardTheme.mix(t.background, Color.WHITE, 0.85f)

    private fun isDark(color: Int) = 0.299 * Color.red(color) + 0.587 * Color.green(color) + 0.114 * Color.blue(color) < 128

    override fun onNewIntent(intent: android.content.Intent) {
        super.onNewIntent(intent)
        runBenchmarkIfRequested(intent)
        openSymbolTagsIfRequested(intent)
    }

    /** キーボードの絵文字の一覧で長押しして開いたとき、その文字のタグを直す画面を出す */
    private fun openSymbolTagsIfRequested(intent: android.content.Intent) {
        val symbol = intent.getStringExtra(EXTRA_SYMBOL_TAGS)?.takeIf { it.isNotEmpty() } ?: return
        intent.removeExtra(EXTRA_SYMBOL_TAGS)
        supportFragmentManager.beginTransaction()
            .replace(R.id.container, SymbolTagsFragment.create(SymbolTagsFragment.MODE_TAGS, symbol))
            .addToBackStack("タグ")
            .commit()
    }

    private fun runBenchmarkIfRequested(intent: android.content.Intent) {
        // デバッグの版だけ：Gmail の IMAP にログインせずにつながるかを確かめる（adb から --ez imap_probe true）
        if (dev.jpkeyboard.BuildConfig.DEBUG && intent.getBooleanExtra("imap_probe", false)) {
            Thread { dev.jpkeyboard.otp.GmailImap.probe() }.start()
        }
        if (intent.getBooleanExtra("bench", false)) {
            dev.jpkeyboard.engine.Benchmark.run(
                applicationContext, intent.getStringExtra("bench_env"), intent.getBooleanExtra("bench_gpu_only", false),
                intent.getStringExtra("bench_threads")?.split(',')?.mapNotNull { it.trim().toIntOrNull() } ?: listOf(4),
            )
        }
    }

    private fun updateTitle() {
        val sub = supportFragmentManager.backStackEntryCount > 0
        supportActionBar?.setDisplayHomeAsUpEnabled(sub)
        if (sub) toolbar().navigationIcon = backButton
        // まるい戻るボタンは、まとまりの左の端（画面の端から 16dp）にそろえる（ボタンの枠は丸より 4dp 広い）
        val pad = if (sub) (12 * resources.displayMetrics.density).toInt() else 0
        // 戻るボタンは帯の真ん中より少し下（上を 8dp 空ける）
        val top = if (sub) (8 * resources.displayMetrics.density).toInt() else 0
        toolbar().setPadding(pad, top, pad, 0)
        // 2段目からの画面には題名を出さない（戻るボタンだけ）
        supportActionBar?.title = ""
        // 見出しの帯はどの画面でも同じ高さで出しておく（出し入れすると、画面を移る途中で中身が上下に跳ねるので）。
        // 最初の画面では、題名の代わりにロゴを、ほかの画面の題名と同じ位置に出す
        logoView.visibility = if (sub) View.GONE else View.VISIBLE
    }

    private fun toolbar() = findViewById<MaterialToolbar>(R.id.toolbar)

    /** 最初の画面の見出しのロゴ。もとの絵（高さ 36dp）より少し大きく 44dp にして、帯の真ん中より少し下に置く */
    private val logoView by lazy {
        val d = resources.displayMetrics.density
        android.widget.ImageView(this).apply {
            setImageDrawable(getDrawable(R.drawable.ic_title_logo)!!.mutate().apply {
                setTint(KeyboardTheme.load(this@SettingsActivity, Prefs(this@SettingsActivity)).text)
            })
            adjustViewBounds = true
            contentDescription = getString(R.string.app_name)
            toolbar().addView(this, androidx.appcompat.widget.Toolbar.LayoutParams(
                android.view.ViewGroup.LayoutParams.WRAP_CONTENT, (44 * d).toInt(), android.view.Gravity.CENTER,
            ).apply { topMargin = (6 * d).toInt() })
        }
    }

    /** 戻るのボタンの絵。まとまりと同じ面のまるい形に、文字の色の「＜」を重ねる */
    private val backButton by lazy {
        val t = KeyboardTheme.load(this, Prefs(this))
        val size = (48 * resources.displayMetrics.density).toInt()
        val circle = android.graphics.drawable.GradientDrawable().apply {
            shape = android.graphics.drawable.GradientDrawable.OVAL
            setColor(cardColor(t))
            setStroke((0.7f * resources.displayMetrics.density).toInt().coerceAtLeast(1), KeyboardTheme.mix(t.background, t.text, 0.12f))
            setSize(size, size)
        }
        val arrow = getDrawable(R.drawable.ic_chevron_left)!!.mutate().apply { setTint(t.text) }
        val inset = (12 * resources.displayMetrics.density).toInt()
        android.graphics.drawable.LayerDrawable(arrayOf(circle, arrow)).apply { setLayerInset(1, inset, inset, inset, inset) }
    }

    override fun onPreferenceStartFragment(caller: PreferenceFragmentCompat, pref: Preference): Boolean {
        val fragment = supportFragmentManager.fragmentFactory.instantiate(classLoader, pref.fragment!!)
        supportFragmentManager.beginTransaction()
            .replace(R.id.container, fragment)
            .addToBackStack(pref.title?.toString())
            .commit()
        return true
    }

    companion object {
        private const val RECOLOR_DELAY_MS = 250L

        /** この文字のタグを直す画面を開く（キーボードの絵文字の一覧の長押しから） */
        const val EXTRA_SYMBOL_TAGS = "symbol_tags"
    }
}
