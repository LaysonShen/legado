package io.legado.app.model.webBook

import io.legado.app.model.analyzeRule.AnalyzeRuleCore
import org.junit.Assert.assertEquals
import org.junit.Test

class AutoSourceNextPageTest {

    private val html = """
        <html><body>
        <div class="con">正文第一章第一页</div>
        <div class="prenext">
          <span><a href="/book/1_1.html">上一页</a></span>
          <a href="/book/">目录</a>
          <span><a href="/book/1_2.html">下一页</a></span>
        </div>
        </body></html>
    """.trimIndent()

    @Test
    fun `next page anchor selected by text`() {
        val doc = AnalyzeRuleCore().setContent(html, "https://example.com/book/1.html")
        val urls = doc.getStringList(".prenext a:contains(下一页)@href").orEmpty()
        assertEquals(listOf("/book/1_2.html"), urls)
    }

    @Test
    fun `next page rule returns absolute url via NetworkUtils not needed`() {
        val doc = AnalyzeRuleCore().setContent(html, "https://example.com/book/1.html")
        val urls = doc.getStringList("a:contains(下一页)@href").orEmpty()
        assertEquals(listOf("/book/1_2.html"), urls)
    }

    @Test
    fun `bqquge relative next page resolves against current chapter url`() {
        val bqHtml = """
            <html><body>
            <div class="con">正文第一页</div>
            <div class="prenext"><span><a href="/1689/1282434-2">下一页</a></span></div>
            </body></html>
        """.trimIndent()
        val chapterUrl = "https://www.bqquge.org/1689/1282434"
        val doc = AnalyzeRuleCore().setContent(bqHtml, chapterUrl)
        doc.setRedirectUrl(chapterUrl)
        val urls = doc.getStringList(".prenext a:contains(下一页)@href", isUrl = true).orEmpty()
        assertEquals(listOf("https://www.bqquge.org/1689/1282434-2"), urls)
    }
}
