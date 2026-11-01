package dev.jpkeyboard.tagger

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TaggerTagsTest {

    private fun json(topic: String, style: String = "丁寧", confidence: Double = 0.8): String =
        """{"topic":"$topic","style":"$style","preference":"ですます調","confidence":$confidence}"""

    @Test
    fun cleansCopiedSentenceIntoTokens() {
        val tags = TaggerTags.parseModelJson(json("歯が 痛い きょう 電話 に いく"))
        assertEquals("歯 電話", tags?.topic)
        assertEquals("丁寧", tags?.style)
    }

    @Test
    fun keepsCleanTechnicalTopic() {
        val tags = TaggerTags.parseModelJson(json("関数 バグ 直し テスト 追加"))
        assertEquals("関数 バグ 直し テスト", tags?.topic)
    }

    @Test
    fun cleansParticlesFromFormalSentence() {
        val tags = TaggerTags.parseModelJson(json("お世話になっております 明日の会議の資料 送ります"))
        assertEquals("お世話 明日 会議 資料", tags?.topic)
    }

    @Test
    fun rejectsPureHiraganaTopic() {
        assertNull(TaggerTags.parseModelJson(json("はなしたい")))
    }

    @Test
    fun rejectsSingleCharacterTokens() {
        assertNull(TaggerTags.parseModelJson(json("熱 下")))
    }

    @Test
    fun rejectsLowConfidence() {
        assertNull(TaggerTags.parseModelJson(json("会議 資料 確認", confidence = 0.5)))
    }

    @Test
    fun rejectsUnknownStyle() {
        assertNull(TaggerTags.parseModelJson(json("会議 資料 確認", style = "不明")))
    }
}
