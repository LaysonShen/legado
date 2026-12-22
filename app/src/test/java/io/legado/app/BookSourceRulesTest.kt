package io.legado.app

import io.legado.app.data.entities.BookSource
import io.legado.app.model.analyzeRule.AnalyzeRuleCore
import io.legado.app.utils.KS_JSON
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BookSourceRulesTest {

    private fun fixture(name: String): String =
        checkNotNull(javaClass.getResource("/book-source-rules/$name")) {
            "Missing test fixture: $name"
        }.readText(Charsets.UTF_8)

    private fun source(name: String): BookSource =
        KS_JSON.decodeFromString(BookSource.serializer(), fixture(name))

    @Test
    fun kbiqugeDetailAndTocRules() {
        val source = source("kbiquge.json")
        val baseUrl = "https://www.kbiquge.cc/3_3443/"
        val doc = AnalyzeRuleCore().setContent(fixture("kbiquge-detail.html"), baseUrl)
        assertEquals("剑来", doc.getString(source.bookInfoRule.name!!))
        assertEquals("烽火戏诸侯", doc.getString(source.bookInfoRule.author!!))
        assertTrue(doc.getString(source.bookInfoRule.intro!!).contains("大千世界"))
        assertEquals("https://www.kbiquge.cc/files/article/image/3/3443/3443s.jpg", doc.getString(source.bookInfoRule.coverUrl!!))
        assertTrue(doc.getElements(source.tocRule.chapterList!!).size > 1000)
    }

    @Test
    fun kbiqugeChapterRules() {
        val source = source("kbiquge.json")
        val doc = AnalyzeRuleCore().setContent(
            fixture("kbiquge-chapter.html"),
            "https://www.kbiquge.cc/3_3443/2203668.html"
        )
        assertEquals("第一章 惊蛰", doc.getString(source.contentRule.title!!).trim())
        assertTrue(doc.getString(source.contentRule.content!!).length > 1000)
    }

    @Test
    fun piqugeDetailAndTocRules() {
        val source = source("piquge.json")
        val detail = AnalyzeRuleCore().setContent(
            fixture("piquge-detail.html"),
            "https://m.piquge.com/52/52403/"
        )
        assertEquals("逆剑狂神", detail.getString(source.bookInfoRule.name!!))
        assertEquals("一剑清新", detail.getString(source.bookInfoRule.author!!))
        assertEquals("/52/52403/1/", detail.getString(source.bookInfoRule.tocUrl!!))

        val toc = AnalyzeRuleCore().setContent(
            fixture("piquge-toc.html"),
            "https://m.piquge.com/52/52403/1/"
        )
        assertEquals(100, toc.getElements(source.tocRule.chapterList!!).size)
        assertTrue(toc.getStringList(source.tocRule.nextTocUrl!!).orEmpty().size > 100)
    }

    @Test
    fun piqugeChapterRules() {
        val source = source("piquge.json")
        val page1 = AnalyzeRuleCore().setContent(
            fixture("piquge-chapter-1.html"),
            "https://m.piquge.com/52/52403/1.html"
        )
        assertTrue(page1.getString(source.contentRule.content!!).length > 1000)

        val page3 = AnalyzeRuleCore().setContent(
            fixture("piquge-chapter-3.html"),
            "https://m.piquge.com/52/52403/1_3.html"
        )
        assertTrue(page3.getString("#next_url@onclick").contains("/52/52403/2.html"))
        assertTrue(page1.getString("#next_url@onclick").contains("/52/52403/1_2.html"))
    }

    @Test
    fun biqugeMomJsonRules() {
        val source = source("biquge-mom.json")
        val doc = AnalyzeRuleCore().setContent(
            fixture("biquge-mom-book-325.json"),
            "https://www.biquge.mom/novel?id=325"
        )
        assertEquals("开天录", doc.getString(source.bookInfoRule.name!!))
        assertEquals("血红", doc.getString(source.bookInfoRule.author!!))
        assertTrue(doc.getString(source.bookInfoRule.intro!!).contains("我族"))
    }
}
