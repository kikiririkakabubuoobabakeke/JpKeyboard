package dev.jpkeyboard.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ExternalAppSettingsTest {

    @Test
    fun renderEncodesJapaneseIntoTextPlaceholder() {
        assertEquals(
            "https://translate.google.com/?text=%E6%9D%B1%E4%BA%AC",
            ExternalAppSettings.render("https://translate.google.com/?text={text}", "東京"),
        )
    }

    @Test
    fun renderEncodesJapaneseIntoQueryPlaceholder() {
        assertEquals(
            "geo:0,0?q=%E6%9D%B1%E4%BA%AC",
            ExternalAppSettings.render("geo:0,0?q={query}", "東京"),
        )
    }

    @Test
    fun renderReplacesEveryPlaceholder() {
        assertEquals(
            "https://example.com/?q=%E6%9D%B1%E4%BA%AC&text=%E6%9D%B1%E4%BA%AC",
            ExternalAppSettings.render("https://example.com/?q={query}&text={text}", "東京"),
        )
    }

    @Test
    fun renderAllowsGeoMailtoTelAndHttp() {
        assertEquals("mailto:?body=%E6%9D%B1%E4%BA%AC", ExternalAppSettings.render("mailto:?body={text}", "東京"))
        assertEquals("tel:%E6%9D%B1%E4%BA%AC", ExternalAppSettings.render("tel:{text}", "東京"))
        assertEquals("http://example.com/?q=x", ExternalAppSettings.render("http://example.com/?q={query}", "x"))
    }

    @Test
    fun renderRejectsFileAndJavascriptSchemes() {
        assertNull(ExternalAppSettings.render("file:///tmp/{text}", "x"))
        assertNull(ExternalAppSettings.render("javascript:alert({text})", "x"))
        assertNull(ExternalAppSettings.render("FILE:///tmp/{text}", "x"))
    }

    @Test
    fun renderRejectsTemplateWithoutPlaceholder() {
        assertNull(ExternalAppSettings.render("https://example.com/", "x"))
        assertNull(ExternalAppSettings.render("", "x"))
        assertNull(ExternalAppSettings.render("example.com/?q={query}", "x"))
    }

    @Test
    fun searchPresetsMapToTemplates() {
        assertEquals(
            "https://www.baidu.com/s?wd={query}",
            ExternalAppSettings.searchTemplate(ExternalAppSettings.SEARCH_BAIDU, ""),
        )
        assertEquals(
            "https://www.bing.com/search?q={query}",
            ExternalAppSettings.searchTemplate(ExternalAppSettings.SEARCH_BING, ""),
        )
        assertEquals(
            "https://www.google.com/search?q={query}",
            ExternalAppSettings.searchTemplate(ExternalAppSettings.SEARCH_GOOGLE, ""),
        )
        assertEquals(
            "https://example.com/?q={query}",
            ExternalAppSettings.searchTemplate(ExternalAppSettings.SEARCH_CUSTOM, "https://example.com/?q={query}"),
        )
    }

    @Test
    fun systemSearchUsesGoogleTemplate() {
        assertEquals(
            "https://www.google.com/search?q={query}",
            ExternalAppSettings.searchTemplate(ExternalAppSettings.SEARCH_SYSTEM, "https://example.com/?q={query}"),
        )
    }

    @Test
    fun translatePackageMapsGoogleOnly() {
        assertEquals(
            "com.google.android.apps.translate",
            ExternalAppSettings.translatePackage(ExternalAppSettings.TRANSLATE_GOOGLE),
        )
        assertNull(ExternalAppSettings.translatePackage(ExternalAppSettings.TRANSLATE_CHOOSER))
        assertNull(ExternalAppSettings.translatePackage(ExternalAppSettings.TRANSLATE_CUSTOM))
    }
}
