package dev.jpkeyboard.settings

import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import androidx.preference.PreferenceCategory
import androidx.preference.PreferenceFragmentCompat
import androidx.preference.SwitchPreferenceCompat
import dev.jpkeyboard.context.BrowserPackages

/**
 * 変換の文脈を使わないアプリを選ぶ画面。ブラウザは常に対象外なので、オンのまま変えられないようにする。
 * ここで選んだアプリでは、打った文字を文脈として残さない。
 */
class ExcludedAppsFragment : PreferenceFragmentCompat() {

    override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
        preferenceManager.sharedPreferencesName = Prefs.NAME
        val ctx = requireContext()
        val prefs = Prefs(ctx)
        val screen = preferenceManager.createPreferenceScreen(ctx)
        preferenceScreen = screen

        val pm = ctx.packageManager
        val browsers = BrowserPackages.query(ctx)
        val launcher = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val apps = pm.queryIntentActivities(launcher, PackageManager.ResolveInfoFlags.of(0))
            .map { it.activityInfo.applicationInfo }
            .distinctBy { it.packageName }
            .filter { it.packageName != ctx.packageName }
            .map { it to pm.getApplicationLabel(it).toString() }
            .sortedBy { it.second }

        val browserCat = PreferenceCategory(ctx).apply { title = "ブラウザ（常に対象外）" }
        val otherCat = PreferenceCategory(ctx).apply { title = "そのほかのアプリ" }
        screen.addPreference(browserCat)
        screen.addPreference(otherCat)

        for ((info, label) in apps) {
            val isBrowser = info.packageName in browsers
            val sw = SwitchPreferenceCompat(ctx).apply {
                // 値は1つの集合で持つので、個々のスイッチは保存しない
                isPersistent = false
                title = label
                summary = info.packageName
                icon = pm.getApplicationIcon(info)
                isChecked = isBrowser || info.packageName in prefs.extraContextExcludedPackages
                isEnabled = !isBrowser
                setOnPreferenceChangeListener { _, value ->
                    val set = prefs.extraContextExcludedPackages.toMutableSet()
                    if (value as Boolean) set += info.packageName else set -= info.packageName
                    prefs.extraContextExcludedPackages = set
                    true
                }
            }
            (if (isBrowser) browserCat else otherCat).addPreference(sw)
        }
    }
}
