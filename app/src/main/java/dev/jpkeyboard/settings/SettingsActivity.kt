package dev.jpkeyboard.settings

import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity
import androidx.preference.Preference
import androidx.preference.PreferenceFragmentCompat
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.color.DynamicColors
import dev.jpkeyboard.R

/** 設定画面。各項目の画面は同じアクティビティの中で Fragment を切り替えて出す */
class SettingsActivity : AppCompatActivity(), PreferenceFragmentCompat.OnPreferenceStartFragmentCallback {

    override fun onCreate(savedInstanceState: Bundle?) {
        DynamicColors.applyToActivityIfAvailable(this)
        super.onCreate(savedInstanceState)
        // 実機で CPU と GPU の速さを比べる（adb から --ez bench true を付けて開いたときだけ）
        runBenchmarkIfRequested(intent)
        setContentView(R.layout.activity_settings)
        val toolbar = findViewById<MaterialToolbar>(R.id.toolbar)
        setSupportActionBar(toolbar)
        if (savedInstanceState == null) {
            supportFragmentManager.beginTransaction().replace(R.id.container, SettingsFragment()).commit()
        }
        supportFragmentManager.addOnBackStackChangedListener { updateTitle() }
        toolbar.setNavigationOnClickListener { onBackPressedDispatcher.onBackPressed() }
        updateTitle()
    }

    override fun onNewIntent(intent: android.content.Intent) {
        super.onNewIntent(intent)
        runBenchmarkIfRequested(intent)
    }

    private fun runBenchmarkIfRequested(intent: android.content.Intent) {
        // 予測変換のモデルの速さを比べる（--es bench_predict_model <アプリの files に置いた GGUF の名前>）
        intent.getStringExtra("bench_predict_model")?.let { name ->
            dev.jpkeyboard.engine.Benchmark.runPredict(
                applicationContext, java.io.File(filesDir, name),
                intent.getStringExtra("bench_threads")?.trim()?.toIntOrNull() ?: 6,
            )
            return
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
        supportActionBar?.title = if (sub) supportFragmentManager.getBackStackEntryAt(
            supportFragmentManager.backStackEntryCount - 1,
        ).name else getString(R.string.app_name)
    }

    override fun onPreferenceStartFragment(caller: PreferenceFragmentCompat, pref: Preference): Boolean {
        val fragment = supportFragmentManager.fragmentFactory.instantiate(classLoader, pref.fragment!!)
        supportFragmentManager.beginTransaction()
            .replace(R.id.container, fragment)
            .addToBackStack(pref.title?.toString())
            .commit()
        return true
    }
}
