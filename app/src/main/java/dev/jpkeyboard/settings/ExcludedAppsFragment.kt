package dev.jpkeyboard.settings

import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.drawable.Drawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.LruCache
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.fragment.app.Fragment
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.materialswitch.MaterialSwitch
import dev.jpkeyboard.context.BrowserPackages
import java.util.concurrent.Executors

/**
 * 変換の文脈を使わないアプリを選ぶ画面。ブラウザは初めはオン（文脈を使わない）で、ほかのアプリと同じくスイッチで切り替えられる。
 *
 * アプリの一覧（名前の取得）は別のスレッドで作り、画面はすぐに出す。行は見えている分だけ作り、アイコンも見えたときに読む
 */
class ExcludedAppsFragment : Fragment() {

    private class App(val info: ApplicationInfo, val label: String, val browser: Boolean)

    /** 一覧の1行：見出しかアプリ */
    private sealed class Item {
        class Header(val title: String) : Item()
        class Row(val app: App) : Item()
    }

    private lateinit var prefs: Prefs
    private lateinit var pm: PackageManager
    private val items = ArrayList<Item>()
    private val adapter = Adapter()
    private val main = Handler(Looper.getMainLooper())
    /** 一覧とアイコンを読むスレッド。画面を作るたびに作り直す */
    private var worker = Executors.newSingleThreadExecutor()
    private val icons = LruCache<String, Drawable>(64)

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        val ctx = requireContext()
        prefs = Prefs(ctx)
        pm = ctx.packageManager
        if (worker.isShutdown) worker = Executors.newSingleThreadExecutor()
        val list = RecyclerView(ctx).apply {
            layoutManager = LinearLayoutManager(ctx)
            adapter = this@ExcludedAppsFragment.adapter
            clipToPadding = false
            val h = SettingsUi.dp(ctx, 16f)
            setPadding(h, 0, h, SettingsUi.dp(ctx, 32f))
        }
        loadApps()
        return FrameLayout(ctx).apply { addView(list, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)) }
    }

    override fun onDestroyView() {
        worker.shutdownNow()
        super.onDestroyView()
    }

    @SuppressLint("NotifyDataSetChanged")
    private fun loadApps() {
        val ctx = requireContext().applicationContext
        worker.execute {
            val browsers = BrowserPackages.query(ctx)
            val launcher = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            val apps = pm.queryIntentActivities(launcher, PackageManager.ResolveInfoFlags.of(0))
                .map { it.activityInfo.applicationInfo }
                .distinctBy { it.packageName }
                .filter { it.packageName != ctx.packageName }
                .map { App(it, pm.getApplicationLabel(it).toString(), it.packageName in browsers) }
                .sortedBy { it.label }
            val next = ArrayList<Item>()
            val browserApps = apps.filter { it.browser }
            if (browserApps.isNotEmpty()) {
                next += Item.Header("ブラウザ")
                browserApps.forEach { next += Item.Row(it) }
            }
            next += Item.Header("そのほかのアプリ")
            apps.filter { !it.browser }.forEach { next += Item.Row(it) }
            main.post {
                if (!isAdded) return@post
                items.clear()
                items.addAll(next)
                adapter.notifyDataSetChanged()
            }
        }
    }

    /** オンが「文脈を使わない」。ブラウザは初めはオンで、オフにしたものだけ文脈を使う */
    private fun isExcluded(app: App): Boolean =
        if (app.browser) app.info.packageName !in prefs.contextAllowedBrowsers
        else app.info.packageName in prefs.extraContextExcludedPackages

    private fun setExcluded(app: App, on: Boolean) {
        val pkg = app.info.packageName
        if (app.browser) {
            prefs.contextAllowedBrowsers = prefs.contextAllowedBrowsers.toMutableSet().apply { if (on) remove(pkg) else add(pkg) }
        } else {
            prefs.extraContextExcludedPackages = prefs.extraContextExcludedPackages.toMutableSet().apply { if (on) add(pkg) else remove(pkg) }
        }
    }

    /** まとまりの面。first なら上の角を、last なら下の角を丸める */
    private fun groupFace(v: View, first: Boolean, last: Boolean): Drawable {
        val ctx = v.context
        val r = SettingsUi.dp(ctx, SettingsUi.CARD_RADIUS_DP).toFloat()
        val top = if (first) r else 0f
        val bottom = if (last) r else 0f
        v.clipToOutline = true
        return android.graphics.drawable.GradientDrawable().apply {
            setColor(SettingsUi.colorSurfaceContainer(ctx))
            cornerRadii = floatArrayOf(top, top, top, top, bottom, bottom, bottom, bottom)
        }
    }

    private class RowHolder(view: View, val icon: ImageView, val title: TextView, val pkg: TextView, val sw: MaterialSwitch, val line: View) :
        RecyclerView.ViewHolder(view)

    private inner class Adapter : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
        override fun getItemCount() = items.size

        override fun getItemViewType(position: Int) = if (items[position] is Item.Header) 0 else 1

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            val ctx = parent.context
            if (viewType == 0) {
                return object : RecyclerView.ViewHolder(SettingsUi.sectionHeader(ctx, "").apply {
                    layoutParams = RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                }) {}
            }
            val icon = ImageView(ctx).apply {
                val s = SettingsUi.dp(ctx, 38f)
                layoutParams = LinearLayout.LayoutParams(s, s).apply { marginEnd = SettingsUi.dp(ctx, 14f) }
            }
            val title = TextView(ctx).apply {
                textSize = 15f
                setTextColor(SettingsUi.colorOnSurface(ctx))
            }
            val pkg = TextView(ctx).apply {
                textSize = 12f
                setTextColor(SettingsUi.colorOnSurfaceVariant(ctx))
            }
            val textCol = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                addView(title)
                addView(pkg)
            }
            val sw = MaterialSwitch(ctx).apply {
                isClickable = false
                isFocusable = false
            }
            val row = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                val h = SettingsUi.dp(ctx, 16f)
                val v = SettingsUi.dp(ctx, 12f)
                setPadding(h, v, h, v)
                isClickable = true
                isFocusable = true
                background = SettingsUi.rippleDrawable(ctx)
                addView(icon)
                addView(textCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                addView(sw)
                SettingsUi.shrinkSwitch(sw)
                sw.addOnLayoutChangeListener { v, l, _, r, _, _, _, _, _ -> v.pivotX = (r - l).toFloat() }
            }
            val line = SettingsUi.divider(ctx)
            val box = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                addView(line)
                addView(row)
                layoutParams = RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            }
            return RowHolder(box, icon, title, pkg, sw, line)
        }

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            when (val item = items[position]) {
                is Item.Header -> (holder.itemView as TextView).text = item.title
                is Item.Row -> {
                    val h = holder as RowHolder
                    val app = item.app
                    h.title.text = app.label
                    h.pkg.text = app.info.packageName
                    h.sw.isChecked = isExcluded(app)
                    // 見出しのすぐ下の行には区切り線を引かない
                    val first = position == 0 || items[position - 1] !is Item.Row
                    val last = position == items.size - 1 || items[position + 1] !is Item.Row
                    h.line.visibility = if (first) View.GONE else View.VISIBLE
                    // ほかの画面のまとまりと同じく、見出しの下の行をひとつの角の丸い面に見せる（最初の行の上と最後の行の下だけ丸める）
                    h.itemView.background = groupFace(h.itemView, first, last)
                    val pad = SettingsUi.dp(h.itemView.context, 4f)
                    h.itemView.setPadding(0, if (first) pad else 0, 0, if (last) pad else 0)
                    (h.sw.parent as View).setOnClickListener {
                        val next = !h.sw.isChecked
                        h.sw.isChecked = next
                        setExcluded(app, next)
                    }
                    // アイコンは見えたときに別のスレッドで読む
                    val pkg = app.info.packageName
                    h.icon.tag = pkg
                    val cached = icons.get(pkg)
                    if (cached != null) {
                        h.icon.setImageDrawable(cached)
                    } else {
                        h.icon.setImageDrawable(null)
                        worker.execute {
                            val d = runCatching { pm.getApplicationIcon(app.info) }.getOrNull() ?: return@execute
                            icons.put(pkg, d)
                            main.post { if (h.icon.tag == pkg) h.icon.setImageDrawable(d) }
                        }
                    }
                }
            }
        }
    }
}
