package dev.jpkeyboard.settings

import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import androidx.preference.Preference
import androidx.preference.PreferenceCategory
import androidx.preference.PreferenceFragmentCompat
import androidx.preference.PreferenceScreen
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import dev.jpkeyboard.BuildConfig
import dev.jpkeyboard.R

class SettingsFragment : PreferenceFragmentCompat(), PreferenceFragmentCompat.OnPreferenceStartScreenCallback {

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
    }

    override fun onViewCreated(view: android.view.View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        // 入力方法の選択ダイアログを閉じたときは onResume が来ないので、画面にフォーカスが戻ったときにも更新する
        view.viewTreeObserver.addOnWindowFocusChangeListener { hasFocus -> if (hasFocus) updateSetupState() }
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
}
