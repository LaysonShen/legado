package io.legado.app

import io.legado.app.model.analyzeRule.AnalyzeRuleCore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AutoRuleE2ETest {

    private fun fixture(name: String): String =
        checkNotNull(javaClass.getResource("/auto-rule/$name")) { "Missing test fixture: $name" }
            .readText(Charsets.UTF_8)

    private val detailHtml = fixture("probe-detail.html")
    private val chapterHtml = fixture("sudugu-ch.html")
    private val bqChapterHtml = fixture("bq-chapter.html")
    private val detailBase = "https://www.sudugu.cc/1916/"
    private val chapterBase = "https://www.sudugu.cc/1916/1624985.html"
    private val bqChapterBase = "https://www.biquge.example/1019/815830.html"

    private val nameRules = listOf(
        "meta[property=\"og:novel:book_name\"]@content",
        "meta[property=\"og:title\"]@content",
        "meta[name=\"og:title\"]@content",
        "#info h1 a@text", ".book-title a@text", ".novel-title a@text", "h1 a@text",
        ".itemtxt h1 a@text", "#info h1@text", ".book-title@text", ".novel-title@text", "h1@text",
    )
    private val authorRules = listOf(
        "meta[property=\"og:novel:author\"]@content",
        "meta[name=\"author\"]@content",
        "#info p a@text", ".itemtxt p a@text", ".author a@text",
        "#info p@text", ".author@text", ".book-author@text",
    )
    private val introRules = listOf(
        "meta[property=\"og:novel:book_content\"]@content",
        "meta[property=\"og:description\"]@content",
        "#intro@html", ".intro@html", ".des@html", ".desc@html", ".summary@html",
    )
    private val coverRules = listOf(
        "meta[property=\"og:image\"]@content", "#fmimg img@src", ".item img@src",
        ".cover img@src", "img@src",
    )

    private fun pickBest(doc: AnalyzeRuleCore, rules: List<String>): String? {
        var best: String? = null
        for (rule in rules) {
            val v = runCatching { doc.getString(rule) }.getOrNull()?.trim() ?: continue
            if (v.isEmpty()) continue
            println("E2E[cand] <$rule> len=${v.length} = <${v.take(60)}>")
            if (best == null || v.length < best.length) best = v
        }
        return best
    }

    @Test
    fun probeDetail() {
        val d = AnalyzeRuleCore().setContent(detailHtml, detailBase)
        println("E2E[name-best] = <${pickBest(d, nameRules)}>")
        println("E2E[author-best] = <${pickBest(d, authorRules)}>")
        println("E2E[intro-best] = <${pickBest(d, introRules)?.take(100)}>")
        println("E2E[cover-best] = <${pickBest(d, coverRules)}>")

        val ch = AnalyzeRuleCore().setContent(chapterHtml, chapterBase)
        println("E2E[content] len=${ch.getString(".con@html")?.length}")
    }

    @Test
    fun probeNextPageRule() {
        val ch = AnalyzeRuleCore().setContent(chapterHtml, chapterBase)
        val narrow = ch.getStringList(".prenext a:contains(下一页)@href").orEmpty()
        println("E2E[next-narrow] = <$narrow>")
        assertEquals(listOf("/1916/1624985_2.html"), narrow)
        val generic = ch.getStringList("a:contains(下一页)@href").orEmpty()
        println("E2E[next-generic] = <$generic>")
        assertTrue(generic.contains("/1916/1624985_2.html"))
    }

    @Test
    fun probeNextPageIsAbsoluteWithRedirectUrl() {
        val ch = AnalyzeRuleCore().setContent(chapterHtml, chapterBase)
        ch.setRedirectUrl(chapterBase)
        val urls = ch.getStringList(".prenext a:contains(下一页)@href", isUrl = true).orEmpty()
        println("E2E[next-absolute] = <$urls>")
        assertEquals(listOf("https://www.sudugu.cc/1916/1624985_2.html"), urls)
    }
    @Test
    fun probeBqNextPageRule() {
        val doc = AnalyzeRuleCore().setContent(bqChapterHtml, bqChapterBase)
        val urls = doc.getStringList(".prenext a:contains(下一页)@href").orEmpty()
        println("E2E[bq-next] = <$urls>")
        assertEquals(listOf("/1019/815830-2"), urls)
    }
}
