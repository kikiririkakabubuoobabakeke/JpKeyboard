package dev.jpkeyboard.settings

import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.fragment.app.Fragment
import com.google.android.material.materialswitch.MaterialSwitch
import dev.jpkeyboard.context.BrowserPackages

/**
 * 変換の文脈を使わないアプリを選ぶカード型画面。
 * ブラウザは初めはオン（文脈を使わない）で、ほかのアプリと同じくスイッチで切り替えられる。
 */
class ExcludedAppsFragment : Fragment() {

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        val ctx = requireContext()
        val prefs = Prefs(ctx)
        val pm = ctx.packageManager
        val browsers = BrowserPackages.query(ctx)
        val launcher = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val apps = pm.queryIntentActivities(launcher, PackageManager.ResolveInfoFlags.of(0))
            .map { it.activityInfo.applicationInfo }
            .distinctBy { it.packageName }
            .filter { it.packageName != ctx.packageName }
            .map { it to pm.getApplicationLabel(it).toString() }
            .sortedBy { it.second }

        val browserApps = apps.filter { it.first.packageName in browsers }
        val otherApps = apps.filter { it.first.packageName !in browsers }

        return SettingsUi.pageScroll(ctx) {
            if (browserApps.isNotEmpty()) {
                addView(SettingsUi.sectionHeader(ctx, "ブラウザ"))
                addView(
                    SettingsUi.card(ctx) {
                        browserApps.forEachIndexed { idx, (info, label) ->
                            if (idx > 0) addView(SettingsUi.divider(ctx))
                            // オンが「文脈を使わない」。ブラウザは初めはオンで、オフにしたものだけ文脈を使う
                            val checked = info.packageName !in prefs.contextAllowedBrowsers
                            addView(
                                appRow(ctx, pm, info, label, checked = checked, enabled = true) { next ->
                                    val set = prefs.contextAllowedBrowsers.toMutableSet()
                                    if (next) set -= info.packageName else set += info.packageName
                                    prefs.contextAllowedBrowsers = set
                                },
                            )
                        }
                    },
                )
            }

            addView(SettingsUi.sectionHeader(ctx, "そのほかのアプリ"))
            addView(
                SettingsUi.card(ctx) {
                    otherApps.forEachIndexed { idx, (info, label) ->
                        if (idx > 0) addView(SettingsUi.divider(ctx))
                        val checked = info.packageName in prefs.extraContextExcludedPackages
                        addView(
                            appRow(ctx, pm, info, label, checked = checked, enabled = true) { next ->
                                val set = prefs.extraContextExcludedPackages.toMutableSet()
                                if (next) set += info.packageName else set -= info.packageName
                                prefs.extraContextExcludedPackages = set
                            },
                        )
                    }
                },
            )
        }
    }

    private fun appRow(
        ctx: android.content.Context,
        pm: PackageManager,
        info: android.content.pm.ApplicationInfo,
        label: String,
        checked: Boolean,
        enabled: Boolean,
        onToggle: (Boolean) -> Unit,
    ): View {
        val iconView = ImageView(ctx).apply {
            setImageDrawable(pm.getApplicationIcon(info))
            val s = SettingsUi.dp(ctx, 38f)
            layoutParams = LinearLayout.LayoutParams(s, s).apply {
                marginEnd = SettingsUi.dp(ctx, 14f)
            }
        }
        val titleView = TextView(ctx).apply {
            text = label
            textSize = 15f
            setTextColor(SettingsUi.colorOnSurface(ctx))
            setTypeface(typeface, android.graphics.Typeface.BOLD)
        }
        val pkgView = TextView(ctx).apply {
            text = info.packageName
            textSize = 12f
            setTextColor(SettingsUi.colorOnSurfaceVariant(ctx))
        }
        val textCol = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            addView(titleView)
            addView(pkgView)
        }
        val sw = MaterialSwitch(ctx).apply {
            isChecked = checked
            isEnabled = enabled
            isClickable = false
            isFocusable = false
        }
        return LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            val h = SettingsUi.dp(ctx, 16f)
            val v = SettingsUi.dp(ctx, 12f)
            setPadding(h, v, h, v)
            alpha = if (enabled) 1f else 0.65f
            addView(iconView)
            addView(textCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(sw)
            if (enabled) {
                isClickable = true
                isFocusable = true
                background = SettingsUi.rippleDrawable(ctx)
                setOnClickListener {
                    val next = !sw.isChecked
                    sw.isChecked = next
                    onToggle(next)
                }
            }
        }
    }
}
