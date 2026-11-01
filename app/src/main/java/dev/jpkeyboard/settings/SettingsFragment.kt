package dev.jpkeyboard.settings

import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.preference.Preference
import androidx.preference.PreferenceCategory
import androidx.preference.PreferenceFragmentCompat
import androidx.preference.PreferenceScreen
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import dev.jpkeyboard.BuildConfig
import dev.jpkeyboard.R
import dev.jpkeyboard.agent.ExternalAppSettings
import dev.jpkeyboard.tagger.Lfm3Model
import java.util.concurrent.CancellationException

class SettingsFragment : PreferenceFragmentCompat(), PreferenceFragmentCompat.OnPreferenceStartScreenCallback {

    private val mainHandler = Handler(Looper.getMainLooper())
    private var downloader: Lfm3Model.Downloader? = null
    private var progressDialog: AlertDialog? = null
    private var progressBar: ProgressBar? = null
    private var progressText: TextView? = null
    private var lastProgressAt = 0L
    private val externalAppPairs = listOf(
        Prefs.EXTERNAL_TRANSLATE_MODE to Prefs.EXTERNAL_TRANSLATE_URL,
        Prefs.EXTERNAL_MAP_MODE to Prefs.EXTERNAL_MAP_URI,
        Prefs.EXTERNAL_SEARCH_MODE to Prefs.EXTERNAL_SEARCH_URL,
    )

    override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
        preferenceManager.sharedPreferencesName = Prefs.NAME
        setPreferencesFromResource(R.xml.preferences, rootKey)

        findPreference<Preference>("setup_enable")?.setOnPreferenceClickListener {
            startActivity(Intent(Settings.ACTION_INPUT_METHOD_SETTINGS))
            true
        }
        findPreference<Preference>("setup_select")?.setOnPreferenceClickListener {
            requireContext().getSystemService(InputMethodManager::class.java).showInputMethodPicker()
            true
        }
        findPreference<Preference>("try_typing")?.setOnPreferenceClickListener {
            showTryTyping()
            true
        }
        // 単語の登録は複数行で書けるようにする
        findPreference<androidx.preference.EditTextPreference>(Prefs.USER_WORDS)?.setOnBindEditTextListener { edit ->
            edit.inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE
            edit.minLines = 6
            edit.gravity = android.view.Gravity.TOP or android.view.Gravity.START
        }
        findPreference<Preference>("version")?.summary = BuildConfig.VERSION_NAME
        findPreference<Preference>("agent_model")?.setOnPreferenceClickListener {
            when {
                downloader != null -> Toast.makeText(context, "ダウンロード中です", Toast.LENGTH_SHORT).show()
                context?.let { Lfm3Model.isDownloaded(it) } == true -> confirmDeleteModel()
                else -> startModelDownload()
            }
            true
        }
        findPreference<Preference>("reset_settings")?.setOnPreferenceClickListener {
            confirmResetSettings()
            true
        }
        // 前の版の値を置き換えてから画面に出す
        Prefs(requireContext()).engineConfig
        findPreference<androidx.preference.ListPreference>(Prefs.ENGINE_CONFIG)?.let { list ->
            updateEngineDetails(list.value)
            list.setOnPreferenceChangeListener { _, value ->
                updateEngineDetails(value as String)
                true
            }
        }
        findPreference<androidx.preference.ListPreference>(Prefs.ENGINE_VERIFIER)?.setOnPreferenceChangeListener { _, value ->
            findPreference<Preference>(Prefs.ENGINE_REWRITER)?.isEnabled = value != Prefs.NONE
            true
        }
        setupExternalApps()
    }

    /** 個別の選択は「自分で選ぶ」のときだけ出す。確かめ直さないなら書き直しは使わない */
    private fun updateEngineDetails(preset: String?) {
        val custom = preset == dev.jpkeyboard.engine.EngineConfig.Preset.CUSTOM.name
        for (key in listOf(Prefs.ENGINE_DRAFTER, Prefs.ENGINE_VERIFIER, Prefs.ENGINE_REWRITER)) {
            findPreference<Preference>(key)?.isVisible = custom
        }
        val verifier = findPreference<androidx.preference.ListPreference>(Prefs.ENGINE_VERIFIER)?.value
        findPreference<Preference>(Prefs.ENGINE_REWRITER)?.isEnabled = verifier != Prefs.NONE
    }

    /** 外部アプリ連携。カスタムURL・URIは「カスタム」を選んだときだけ出す */
    private fun setupExternalApps() {
        // 旧「Google」は「Google（標準）」と同じなので、保存値を移行する
        findPreference<androidx.preference.ListPreference>(Prefs.EXTERNAL_SEARCH_MODE)?.let { search ->
            if (search.value == ExternalAppSettings.SEARCH_GOOGLE) {
                search.value = ExternalAppSettings.SEARCH_SYSTEM
            }
        }
        for ((modeKey, valueKey) in externalAppPairs) {
            val mode = findPreference<androidx.preference.ListPreference>(modeKey) ?: continue
            val value = findPreference<androidx.preference.EditTextPreference>(valueKey) ?: continue
            mode.setOnPreferenceChangeListener { _, newValue ->
                value.isVisible = newValue == CUSTOM_MODE
                true
            }
            value.setOnPreferenceChangeListener { pref, newValue ->
                pref.summary = externalSummary(newValue)
                true
            }
        }
        updateExternalAppFields()
    }

    /** 画面に戻ったときも、選択中のモードと現在のURLを合わせる */
    private fun updateExternalAppFields() {
        for ((modeKey, valueKey) in externalAppPairs) {
            val mode = findPreference<androidx.preference.ListPreference>(modeKey) ?: continue
            val value = findPreference<androidx.preference.EditTextPreference>(valueKey) ?: continue
            value.isVisible = mode.value == CUSTOM_MODE
            value.summary = externalSummary(value.text)
        }
    }

    private fun externalSummary(value: Any?): String =
        (value as? String)?.takeIf { it.isNotBlank() } ?: "未設定"

    /** 入れ子の設定画面（「詳細」）を開く */
    override fun onPreferenceStartScreen(caller: PreferenceFragmentCompat, pref: PreferenceScreen): Boolean {
        val fragment = SettingsFragment().apply {
            arguments = Bundle().apply {
                putString(PreferenceFragmentCompat.ARG_PREFERENCE_ROOT, pref.key)
            }
        }
        parentFragmentManager.beginTransaction()
            .replace(R.id.container, fragment)
            .addToBackStack(pref.title?.toString())
            .commit()
        return true
    }

    override fun onResume() {
        super.onResume()
        updateSetupState()
        updateAgentModelSummary()
        updateExternalAppFields()
    }

    override fun onViewCreated(view: android.view.View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        // 入力方法の選択ダイアログを閉じたときは onResume が来ないので、画面にフォーカスが戻ったときにも更新する
        view.viewTreeObserver.addOnWindowFocusChangeListener { hasFocus -> if (hasFocus) updateSetupState() }
    }

    override fun onDestroyView() {
        dismissProgressDialog()
        super.onDestroyView()
    }

    override fun onDestroy() {
        // 画面が閉じたら通信を止める。途中の .part は残るので次回は続きから再開できる
        downloader?.cancel()
        downloader = null
        super.onDestroy()
    }

    /** 有効化と選択の状態を表示する。両方済んでいれば「はじめに」は隠す */
    private fun updateSetupState() {
        val ctx = context ?: return
        val imm = ctx.getSystemService(InputMethodManager::class.java)
        val enabled = imm.enabledInputMethodList.any { it.packageName == ctx.packageName }
        val selected = Settings.Secure.getString(ctx.contentResolver, Settings.Secure.DEFAULT_INPUT_METHOD)
            ?.startsWith(ctx.packageName + "/") == true
        findPreference<Preference>("setup_enable")?.summary =
            if (enabled) "有効になっています" else "設定のキーボード一覧で「JpKeyboard 日本語」をオンにしてください"
        findPreference<Preference>("setup_select")?.apply {
            isEnabled = enabled
            summary = if (selected) "使用中です" else "入力方法の選択で JpKeyboard を選んでください"
        }
        findPreference<PreferenceCategory>("setup")?.isVisible = !(enabled && selected)
    }

    /** モデルの有無を表示する */
    private fun updateAgentModelSummary() {
        val pref = findPreference<Preference>("agent_model") ?: return
        val ctx = context ?: return
        val file = Lfm3Model.find(ctx)
        pref.summary = when {
            downloader != null -> "ダウンロード中…"
            file != null -> "ダウンロード済み（${file.length() / (1024 * 1024)} MB）。タップすると削除"
            else -> "未ダウンロード（約1.1GB）。タップしてダウンロード"
        }
    }

    private fun confirmDeleteModel() {
        val ctx = context ?: return
        MaterialAlertDialogBuilder(ctx)
            .setTitle("LFM3 モデルを削除")
            .setMessage("端末内のモデル（約1.1GB）を削除します。")
            .setPositiveButton("削除") { _, _ ->
                val c = context ?: return@setPositiveButton
                Lfm3Model.delete(c)
                Toast.makeText(c.applicationContext, "LFM3 モデルを削除しました", Toast.LENGTH_SHORT).show()
                updateAgentModelSummary()
            }
            .setNegativeButton("キャンセル", null)
            .show()
    }

    private fun confirmResetSettings() {
        val ctx = context ?: return
        MaterialAlertDialogBuilder(ctx)
            .setTitle("設定を初期化")
            .setMessage("入力・表示・キーボード・変換の設定を初期値に戻します。登録した単語と最近使った記号は残ります。")
            .setPositiveButton("初期化") { _, _ ->
                Prefs(ctx).resetSettings()
                Toast.makeText(ctx.applicationContext, "設定を初期化しました", Toast.LENGTH_SHORT).show()
                activity?.recreate()
            }
            .setNegativeButton("キャンセル", null)
            .show()
    }

    private fun startModelDownload() {
        val ctx = context ?: return
        if (downloader != null) return

        val pad = (20 * resources.displayMetrics.density).toInt()
        val bar = ProgressBar(ctx, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = PROGRESS_MAX
            progress = 0
        }
        val label = TextView(ctx).apply {
            text = "0%"
            setPadding(0, pad / 2, 0, 0)
        }
        val content = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad / 2, pad, 0)
            addView(bar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            addView(label, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }

        val model = Lfm3Model.Downloader(ctx.applicationContext)
        val dialog = MaterialAlertDialogBuilder(ctx)
            .setTitle("LFM3 モデルをダウンロード")
            .setView(content)
            .setNegativeButton("キャンセル") { _, _ ->
                if (downloader === model) {
                    downloader = null
                    model.cancel()
                    Toast.makeText(ctx.applicationContext, "ダウンロードを中止しました。次回は続きから再開します", Toast.LENGTH_LONG).show()
                    updateAgentModelSummary()
                }
            }
            .setCancelable(false)
            .create()
        dialog.setOnDismissListener {
            if (progressDialog === dialog) {
                progressDialog = null
                progressBar = null
                progressText = null
            }
        }

        downloader = model
        progressDialog = dialog
        progressBar = bar
        progressText = label
        lastProgressAt = 0L
        dialog.show()
        updateAgentModelSummary()

        Thread({
            try {
                model.download { received, total -> reportProgress(model, bar, label, received, total) }
                mainHandler.post { finishDownload(model, null) }
            } catch (e: CancellationException) {
                mainHandler.post { finishDownload(model, e) }
            } catch (e: Exception) {
                mainHandler.post { finishDownload(model, e) }
            }
        }, "JpKbd.Lfm3Download").start()
    }

    /** 進捗は 200ms おきに間引いて画面へ送る */
    private fun reportProgress(
        model: Lfm3Model.Downloader,
        bar: ProgressBar,
        label: TextView,
        received: Long,
        total: Long,
    ) {
        val percent = if (total > 0) ((received * PROGRESS_MAX) / total).toInt().coerceIn(0, PROGRESS_MAX) else 0
        val now = SystemClock.elapsedRealtime()
        if (percent < PROGRESS_MAX && now - lastProgressAt < PROGRESS_INTERVAL_MS) return
        lastProgressAt = now
        mainHandler.post {
            if (downloader !== model || progressBar !== bar || progressText !== label) return@post
            bar.progress = percent
            val mb = 1024L * 1024L
            label.text = "${percent / 10}%（${received / mb} / ${total / mb} MB）"
        }
    }

    private fun finishDownload(model: Lfm3Model.Downloader, error: Throwable?) {
        if (downloader !== model) return
        downloader = null
        dismissProgressDialog()
        val ctx = context ?: return
        val message = when {
            error is CancellationException -> return
            error != null -> "ダウンロードに失敗しました。通信環境を確認してください"
            else -> "LFM3 モデルを保存しました"
        }
        Toast.makeText(ctx.applicationContext, message, Toast.LENGTH_LONG).show()
        updateAgentModelSummary()
    }

    private fun dismissProgressDialog() {
        val dialog = progressDialog
        progressDialog = null
        progressBar = null
        progressText = null
        if (dialog != null && dialog.isShowing) runCatching { dialog.dismiss() }
    }

    private fun showTryTyping() {
        val ctx = requireContext()
        val pad = (20 * resources.displayMetrics.density).toInt()
        val edit = EditText(ctx).apply {
            hint = "ここに入力"
            minLines = 3
            imeOptions = EditorInfo.IME_FLAG_NO_ENTER_ACTION
        }
        val frame = FrameLayout(ctx).apply {
            setPadding(pad, pad / 2, pad, 0)
            addView(edit)
        }
        val dialog = MaterialAlertDialogBuilder(ctx)
            .setTitle("試し打ち")
            .setView(frame)
            .setPositiveButton("閉じる", null)
            .create()
        dialog.window?.setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE)
        dialog.show()
        edit.requestFocus()
    }

    private companion object {
        const val PROGRESS_MAX = 1000
        const val PROGRESS_INTERVAL_MS = 200L
        const val CUSTOM_MODE = "custom"
    }
}
