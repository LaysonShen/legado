package io.legado.app

import io.legado.app.model.analyzeRule.AnalyzeRuleCore
import org.junit.Test

class AutoRuleProbeTest {

    private val html = checkNotNull(javaClass.getResource("/auto-rule/sudugu-ch.html"))
        .readText(Charsets.UTF_8)

    private fun probe(label: String, rule: String) {
        val core = AnalyzeRuleCore().setContent(html, "https://www.sudugu.cc/1916/1624985.html")
        val s = core.getString(rule)
        println("PROBE[$label] len=${s?.length ?: -1} head=<${(s ?: "").take(50)}>")
    }

    @Test
    fun probe() {
        // 验证「探测唯一容器」思路: 逐个候选试, 取第一个 >=100 字的
        val candidates = listOf(
            "#content", "#article", "#booktxt", "#chaptercontent", "#BookText",
            "#htmlContent", "#read-content", "#text", "#txt", ".content",
            ".article-content", ".read-content", ".chapter-content", ".novel-content",
            ".showtxt", ".con", ".txt", "article", "main",
        )
        var picked: String? = null
        for (rule in candidates) {
            val len = runCatching {
                AnalyzeRuleCore().setContent(html, "https://x/")
                    .getString("$rule@text")?.trim()?.length ?: 0
            }.getOrDefault(0)
            println("PROBE[cand] $rule len=$len")
            if (picked == null && len >= 100) picked = rule
        }
        println("PROBE[picked] = $picked")
        // 多选会怎样
        probe("comma-all", candidates.joinToString(",") + "@text")
    }
}
