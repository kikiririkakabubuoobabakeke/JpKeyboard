package dev.jpkeyboard.agent

import android.content.Context
import dev.jpkeyboard.settings.Prefs
import java.net.URLEncoder

/**
 * 翻訳・地図・検索を開く外部アプリの設定。
 * テンプレートの {text} / {query} に選択テキストをURLエンコードして入れる。
 */
data class ExternalAppSettings(
    val translateMode: String,
    val translateUrl: String,
    val mapMode: String,
    val mapUri: String,
    val searchMode: String,
    val searchUrl: String,
) {
    companion object {
        const val TRANSLATE_CHOOSER = "chooser"
        const val TRANSLATE_GOOGLE = "google"
        const val TRANSLATE_CUSTOM = "custom"

        const val MAP_SYSTEM = "system"
        const val MAP_CUSTOM = "custom"

        const val SEARCH_SYSTEM = "system"
        const val SEARCH_BAIDU = "baidu"
        const val SEARCH_BING = "bing"
        const val SEARCH_GOOGLE = "google"
        const val SEARCH_CUSTOM = "custom"

        private const val PLACEHOLDER_TEXT = "{text}"
        private const val PLACEHOLDER_QUERY = "{query}"
        private val ALLOWED_SCHEMES = setOf("http", "https", "geo", "mailto", "tel")

        /**
         * [template] の {text} / {query} を [value] で置き換える。
         * 対応するスキーム以外や、プレースホルダの無いテンプレートは null。
         */
        fun render(template: String, value: String): String? {
            val trimmed = template.trim()
            if (trimmed.isEmpty()) return null
            if (!trimmed.contains(PLACEHOLDER_TEXT) && !trimmed.contains(PLACEHOLDER_QUERY)) return null
            if (trimmed.any { it == '\n' || it == '\r' }) return null
            val scheme = trimmed.substringBefore(':', missingDelimiterValue = "").lowercase()
            if (scheme !in ALLOWED_SCHEMES) return null
            val encoded = URLEncoder.encode(value, "UTF-8")
            return trimmed
                .replace(PLACEHOLDER_TEXT, encoded)
                .replace(PLACEHOLDER_QUERY, encoded)
        }

        /** 翻訳に使うパッケージ。Google 翻訳以外は選べないので null */
        fun translatePackage(mode: String): String? = when (mode.trim().lowercase()) {
            TRANSLATE_GOOGLE -> "com.google.android.apps.translate"
            else -> null
        }

        /** 検索プリセットの URL テンプレート。ブラウザに確実に検索語を渡すため、常に URL を使う */
        fun searchTemplate(mode: String, customUrl: String): String? = when (mode.trim().lowercase()) {
            SEARCH_SYSTEM, SEARCH_GOOGLE -> "https://www.google.com/search?q={query}"
            SEARCH_BAIDU -> "https://www.baidu.com/s?wd={query}"
            SEARCH_BING -> "https://www.bing.com/search?q={query}"
            SEARCH_CUSTOM -> customUrl
            else -> null
        }
    }
}

/** [ExternalAppSettings] を [Prefs] と同じ SharedPreferences から読み出す */
class ExternalAppPrefs(context: Context) {
    private val sp = context.getSharedPreferences(Prefs.NAME, Context.MODE_PRIVATE)

    fun load(): ExternalAppSettings = ExternalAppSettings(
        translateMode = sp.getString(Prefs.EXTERNAL_TRANSLATE_MODE, ExternalAppSettings.TRANSLATE_CHOOSER)
            ?: ExternalAppSettings.TRANSLATE_CHOOSER,
        translateUrl = sp.getString(Prefs.EXTERNAL_TRANSLATE_URL, Prefs.DEFAULT_EXTERNAL_TRANSLATE_URL)
            ?: Prefs.DEFAULT_EXTERNAL_TRANSLATE_URL,
        mapMode = sp.getString(Prefs.EXTERNAL_MAP_MODE, ExternalAppSettings.MAP_SYSTEM)
            ?: ExternalAppSettings.MAP_SYSTEM,
        mapUri = sp.getString(Prefs.EXTERNAL_MAP_URI, Prefs.DEFAULT_EXTERNAL_MAP_URI)
            ?: Prefs.DEFAULT_EXTERNAL_MAP_URI,
        searchMode = sp.getString(Prefs.EXTERNAL_SEARCH_MODE, ExternalAppSettings.SEARCH_SYSTEM)
            ?: ExternalAppSettings.SEARCH_SYSTEM,
        searchUrl = sp.getString(Prefs.EXTERNAL_SEARCH_URL, Prefs.DEFAULT_EXTERNAL_SEARCH_URL)
            ?: Prefs.DEFAULT_EXTERNAL_SEARCH_URL,
    )
}
