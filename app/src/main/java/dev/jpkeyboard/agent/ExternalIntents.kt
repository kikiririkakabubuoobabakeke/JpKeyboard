package dev.jpkeyboard.agent

import android.app.SearchManager
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.CalendarContract
import dev.jpkeyboard.settings.Prefs
import java.net.URLEncoder
import java.time.LocalDateTime
import java.time.ZoneId

/** 固定アクションを外部アプリのIntentに変換する。文章生成はしない。 */
object ExternalIntents {

    private const val GOOGLE_MAPS_SEARCH = "https://www.google.com/maps/search/?api=1&query="
    private const val GOOGLE_SEARCH = "https://www.google.com/search?q="
    private const val BAIDU_SEARCH = "https://www.baidu.com/s?wd={query}"
    private const val BING_SEARCH = "https://www.bing.com/search?q={query}"

    fun build(context: Context, action: ExternalAction, text: String): Intent? {
        val value = text.trim()
        if (value.isEmpty()) return null
        val settings = ExternalAppPrefs(context).load()
        return when (action) {
            ExternalAction.TRANSLATE -> translate(context, value, settings)
            ExternalAction.MAP -> map(context, value, settings)
            ExternalAction.SEARCH -> search(context, value, settings)
            ExternalAction.DIAL -> ExternalActionDetector.phoneIn(value)?.let { dial(it) }
            ExternalAction.EMAIL -> ExternalActionDetector.emailIn(value)?.let { email(it) }
            ExternalAction.OPEN_URL -> ExternalActionDetector.urlIn(value)?.let { openUrl(it) }
            ExternalAction.SHARE -> share(value)
            ExternalAction.CALENDAR -> null
        }
    }

    fun launch(context: Context, intent: Intent): Boolean = try {
        context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        true
    } catch (e: ActivityNotFoundException) {
        false
    }

    /** 電話・メール・予定は、実行前に確認を出す */
    fun needsConfirmation(action: ExternalAction): Boolean =
        action == ExternalAction.DIAL || action == ExternalAction.EMAIL || action == ExternalAction.CALENDAR

    fun calendar(
        context: Context,
        title: String,
        start: LocalDateTime?,
        end: LocalDateTime? = null,
    ): Intent {
        val begin = (start ?: LocalDateTime.now().plusHours(1))
            .atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
        val finish = (end ?: (start ?: LocalDateTime.now().plusHours(1)).plusHours(1))
            .atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
        return Intent(Intent.ACTION_INSERT)
            .setData(CalendarContract.Events.CONTENT_URI)
            .putExtra(CalendarContract.Events.TITLE, title)
            .putExtra(CalendarContract.EXTRA_EVENT_BEGIN_TIME, begin)
            .putExtra(CalendarContract.EXTRA_EVENT_END_TIME, finish)
    }

    private fun translate(context: Context, text: String, settings: ExternalAppSettings): Intent {
        if (settings.translateMode == ExternalAppSettings.TRANSLATE_CUSTOM) {
            ExternalAppSettings.render(settings.translateUrl, text)?.let { return openUrl(it) }
        }
        val process = Intent(Intent.ACTION_PROCESS_TEXT)
            .setType("text/plain")
            .putExtra(Intent.EXTRA_PROCESS_TEXT, text)
            .putExtra(Intent.EXTRA_PROCESS_TEXT_READONLY, true)
        val packageName = ExternalAppSettings.translatePackage(settings.translateMode)
        if (packageName != null) {
            val target = Intent(process).setPackage(packageName)
            if (hasHandler(context, target)) return target
        }
        if (hasHandler(context, process)) {
            return Intent.createChooser(process, "翻訳")
        }
        val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text)
        if (hasHandler(context, send)) return Intent.createChooser(send, "翻訳")
        return openUrl(Prefs.DEFAULT_EXTERNAL_TRANSLATE_URL.replace("{text}", enc(text)))
    }

    private fun map(context: Context, text: String, settings: ExternalAppSettings): Intent {
        if (settings.mapMode == ExternalAppSettings.MAP_CUSTOM) {
            val custom = ExternalAppSettings.render(settings.mapUri, text)
            if (custom != null) {
                val intent = openUrl(custom)
                if (hasHandler(context, intent)) return intent
            }
        }
        val geo = Intent(Intent.ACTION_VIEW, Uri.parse("geo:0,0?q=" + enc(text)))
        if (hasHandler(context, geo)) return geo
        return openUrl(GOOGLE_MAPS_SEARCH + enc(text))
    }

    private fun search(context: Context, text: String, settings: ExternalAppSettings): Intent {
        val template = when (settings.searchMode) {
            ExternalAppSettings.SEARCH_CUSTOM -> settings.searchUrl
            "baidu" -> BAIDU_SEARCH
            "bing" -> BING_SEARCH
            "google" -> Prefs.DEFAULT_EXTERNAL_SEARCH_URL
            else -> null
        }
        if (template != null) {
            ExternalAppSettings.render(template, text)?.let { return openUrl(it) }
        }
        val web = Intent(Intent.ACTION_WEB_SEARCH).putExtra(SearchManager.QUERY, text)
        if (hasHandler(context, web)) return web
        return openUrl(GOOGLE_SEARCH + enc(text))
    }

    private fun dial(number: String): Intent =
        Intent(Intent.ACTION_DIAL, Uri.parse("tel:" + Uri.encode(number)))

    private fun email(address: String): Intent =
        Intent(Intent.ACTION_SENDTO, Uri.parse("mailto:" + Uri.encode(address)))

    private fun openUrl(url: String): Intent =
        Intent(Intent.ACTION_VIEW, Uri.parse(url))

    private fun share(text: String): Intent =
        Intent.createChooser(
            Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text),
            "共有",
        )

    private fun hasHandler(context: Context, intent: Intent): Boolean =
        context.packageManager.resolveActivity(intent, 0) != null

    private fun enc(value: String): String = URLEncoder.encode(value, "UTF-8")
}
