package io.legado.app.model.webBook

import io.legado.app.constant.BookType
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookChapter
import io.legado.app.data.entities.BookSource
import io.legado.app.data.entities.rule.BookInfoRule
import io.legado.app.data.entities.rule.ContentRule
import io.legado.app.data.entities.rule.TocRule
import io.legado.app.exception.NoStackTraceException
import io.legado.app.help.http.BackstageWebViewProviders
import io.legado.app.help.http.OkHttpClientProviders
import io.legado.app.help.http.newCallStrResponse
import io.legado.app.model.analyzeRule.AnalyzeRuleCore
import io.legado.app.utils.KS_JSON
import io.legado.app.utils.NetworkUtils
import io.legado.app.utils.isJson
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/**
 * 「粘网址自动反推书源」探测器。
 *
 * 背景: Legado 原有添加网址流程要求先有书源认领 ([WebBook.matchBookSourceByUrl] 按
 * `bookUrlPattern` 匹配), 没命中就报「未找到匹配书源」。本模块在认领失败时兜底:
 *
 * 1. 抓详情页 HTML;
 * 2. 用通用规则 (og: meta + 常见 class/id) 提取书名/作者/封面/简介;
 * 3. 抓目录页 (详情页里的章节链接聚合), 用启发式提取章节列表;
 * 4. 构造一个临时 [BookSource] (规则为通用选择器), 交给 [WebBook.getBookInfoAwait] /
 *    [WebBook.getChapterListAwait] 走既有链路, 让用户立刻看到书与目录;
 * 5. 同时把探测结果以 `auto:<host>` 为名写入书源表 (enabled=true), 之后同站点可直接命中,
 *    无需重复探测。
 *
 * 设计取舍:
 * - 不主动执行远程 JS: 首选 OkHttp + CSS 选择器; 仅在 Cloudflare 挑战或 JS 渲染/加密页面
 *   时退回宿主隐藏 WebView 取渲染后的 DOM, 由系统浏览器沙箱承担隔离。
 * - 规则用通用选择器而非机器学习: 覆盖笔趣阁系/夸克系/大多数小说站, 失败时明确报错,
 *   不静默降级成错误数据。
 * - 临时书源 `bookSourceUrl` 用 `auto:<host>`, 与真实书源隔离, 用户可在书源管理里删除。
 */
object AutoSourceDetector {

    /** 自动反推生成的书源分组名, 便于用户在书源管理里识别与批量删除。 */
    const val AUTO_GROUP = "自动识别"

    /** 自动反推书源的 URL 前缀。 */
    private const val AUTO_PREFIX = "auto:"

    /**
     * 通用详情页规则: 先 og: meta, 再常见 class/id。
     *
     * 注意 `h1` 这类选择器在部分站点会命中 `<i>万字</i><a>书名</a>` 结构, `text` 会拼成
     * 「万字大奉打更人」; 所以把 `h1 a` / `.itemtxt h1 a` 这类**链接文本**候选放在前面,
     * 并在探测时按「文本最短且非空」挑最优。
     */
    private val DETAIL_NAME_RULES = listOf(
        "meta[property=\"og:novel:book_name\"]@content",
        "meta[property=\"og:title\"]@content",
        "meta[name=\"og:title\"]@content",
        "#info h1 a@text",
        ".book-title a@text",
        ".novel-title a@text",
        "h1 a@text",
        ".itemtxt h1 a@text",
        "#info h1@text",
        ".book-title@text",
        ".novel-title@text",
        "h1@text",
    )

    private val DETAIL_AUTHOR_RULES = listOf(
        "meta[property=\"og:novel:author\"]@content",
        "meta[name=\"author\"]@content",
        "#info p a@text",
        ".itemtxt p a@text",
        ".author a@text",
        "#info p@text",
        ".author@text",
        ".book-author@text",
    )

    private val DETAIL_INTRO_RULES = listOf(
        "meta[property=\"og:novel:book_content\"]@content",
        "meta[property=\"og:description\"]@content",
        "#intro@html",
        ".intro@html",
        ".des@html",
        ".desc@html",
        ".summary@html",
    )

    private val DETAIL_COVER_RULES = listOf(
        "meta[property=\"og:image\"]@content",
        "#fmimg img@src",
        ".item img@src",
        ".cover img@src",
        "img@src",
    )

    /** 目录容器候选: 按优先级。 */
    private val TOC_CONTAINER_RULES = listOf(
        "#list",
        ".listmain",
        "#catalog",
        ".catalog",
        ".chapter-list",
        "#chapters",
        "dl",
    )

    /** 正文容器候选。 */
    /**
     * 正文容器候选 (按优先级)。
     *
     * 前一段是**具体**容器 (id 或语义 class), 命中准确; 后一段 [GENERIC_CONTENT_RULES]
     * 是泛标签 (`article`/`main`/`#text`), 容易把导航/侧边栏一起抓进来, 只在探测失败时兜底。
     */
    private val CONTENT_CONTAINER_RULES = listOf(
        "#content",
        "#article",
        "#booktxt",
        "#chaptercontent",
        "#BookText",
        "#htmlContent",
        "#read-content",
        "#txt",
        ".content",
        ".article-content",
        ".read-content",
        ".chapter-content",
        ".novel-content",
        ".showtxt",
        ".con",
        ".word_read",
        ".txt",
    )

    /** 兜底用的泛容器: 命中多、噪声高, 仅在探测失败时参与。 */
    private val GENERIC_CONTENT_RULES = listOf("#text", "article", "main")

    /**
     * 章节分页「下一页」候选规则 (按优先级)。
     *
     * 站点常把一章拆成 `_2.html` / `-2` 等子页, 只抓首屏会漏正文。这里优先窄容器 +
     * 文本包含, 再退回常见 id/class; 不取 `.next`/`a.next`, 因为那类链接在多数站点指
     * 「下一章」而非本章下一页, 误收会把整章内容拼串。
     */
    private val NEXT_CONTENT_URL_RULES = listOf(
        ".prenext a:contains(下一页)",
        ".prenext a:contains(下一頁)",
        ".prenext a:contains(下页)",
        ".chapter-nav a:contains(下一页)",
        ".chapter-nav a:contains(下一頁)",
        "#nextpage",
        "#next_page",
        "#next-url",
        "#nextPage",
        ".nextpage",
        ".next-page",
        "a:contains(下一页)",
        "a:contains(下一頁)",
        "a:contains(下页)",
        // 部分站点把本章子页标成「下一章」且用 `.next`; 仅当目标与当前章同名加后缀才接受
        "a.next@href",
    )

    /** 正文里要剔除的噪声选择器。 */
    private val CONTENT_REMOVE_RULES = listOf(
        "script", "style", "noscript", "iframe", "ins",
        ".adsbygoogle", "[class*=\"advert\"]", "[class*=\"ad-\"]", "[id*=\"advert\"]",
        "[class*=\"recommend\"]", "[class*=\"comment\"]", "[class*=\"share\"]",
        "[class*=\"qrcode\"]", "[class*=\"banner\"]", ".read-tip", ".chapter-nav",
        ".prev-next", "[class*=\"bottom\"]", ".bottem", "#bottom", ".contentadv",
    )

    /**
     * 探测结果。
     *
     * @param bookSource 自动生成的书源 (规则为通用选择器)。
     * @param book 探到的书籍详情 (未写库)。
     * @param chapters 探到的目录 (未写库)。
     */
    data class Result(
        val bookSource: BookSource,
        val book: Book,
        val chapters: List<BookChapter>,
    )

    /** 判断某 URL 是否已被自动反推书源覆盖。 */
    fun isAutoSource(source: BookSource): Boolean =
        source.bookSourceUrl.startsWith(AUTO_PREFIX)

    /**
     * 多候选规则用**逗号**连接 (jsoup 原生多选, 如 `.con,.content`), 一次查询返回所有命中节点。
     *
     * 不要用 `||`: legado 的 `RuleAnalyzer.splitRule` 把 `||` 当并列分支, 实测
     * `.con||.nope@html` 会返回空 (第一个分支解析失败即污染整条规则), 而
     * `.nope||.con@html` 又能成功 —— 行为依赖顺序且不可靠。逗号多选则稳定返回全部命中,
     * 由 `AnalyzeByJSoup.getResultLast` 逐个取文本, 天然实现「任一容器命中即可」。
     */
    private fun joinOr(rules: List<String>): String = rules.joinToString(",")

    /** 由 host 拼自动书源 URL。 */
    fun autoSourceUrl(host: String): String = AUTO_PREFIX + host

    /**
     * 主入口: 抓详情页 + 目录页, 生成自动书源与书籍/章节。
     *
     * @throws NoStackTraceException 抓取失败或探不到书名时, 交调用方 toast。
     */
    suspend fun detect(bookUrl: String): Result = withContext(Dispatchers.IO) {
        val baseUrl = NetworkUtils.getBaseUrl(bookUrl)
            ?: throw NoStackTraceException("书籍地址格式不对")
        val host = urlHost(bookUrl) ?: NetworkUtils.getSubDomainOrNull(bookUrl) ?: baseUrl

        val html = fetchHtml(bookUrl)
            ?: throw NoStackTraceException("抓取详情页失败（可能需要人机验证、连接被重置或网址已失效）: $bookUrl")

        val doc = AnalyzeRuleCore().setContent(html, bookUrl)
        val name = pickBest(doc, DETAIL_NAME_RULES)
            ?: throw NoStackTraceException("未能识别书名, 该站点暂不支持自动识别")
        val author = firstNonBlank(doc, DETAIL_AUTHOR_RULES).orEmpty()
        val intro = firstNonBlank(doc, DETAIL_INTRO_RULES).orEmpty()
        val cover = firstNonBlank(doc, DETAIL_COVER_RULES)
            ?.let { NetworkUtils.getAbsoluteURL(bookUrl, it) }
            .orEmpty()

        val book = Book(
            bookUrl = bookUrl,
            name = name,
            author = author,
            intro = intro,
            coverUrl = cover,
            origin = autoSourceUrl(host),
            originName = "$host（自动识别）",
            type = BookType.text,
        )
        // 原始 HTML 缓存给后续详情解析复用, 避免再次请求被 Cloudflare/JS 渲染页挡住。
        book.infoHtml = html

        // 目录: 详情页里若已有章节链接就直接用, 否则找「目录页」链接再抓一次。
        val tocUrl = findTocUrl(doc, bookUrl, html)
        val tocHtml = if (tocUrl != null && tocUrl != bookUrl) {
            (fetchHtml(tocUrl) ?: html)
        } else {
            html
        }
        val chapters = extractChapters(tocHtml, tocUrl ?: bookUrl, bookUrl)

        // tocUrl 写回 book: 后续 getChapterListAwait 会按 book.tocUrl 抓目录页,
        // 与本次探测保持同一地址, 避免二次猜测走偏。
        book.tocUrl = tocUrl ?: bookUrl
        // tocHtml 对应 tocUrl，而不是只对应详情页；即使目录在独立页面，也要把
        // 已经抓到的目录 HTML 带进 Book，避免后续 getChapterListAwait 再请求一次时
        // 被 Cloudflare 挑战页替换成空目录。
        book.tocHtml = tocHtml
        if (chapters.isEmpty()) {
            throw NoStackTraceException("未能识别目录, 该站点暂不支持自动识别")
        }

        val source = buildAutoSource(host, bookUrl, tocUrl, chapters.take(3).map { it.url })
        Result(source, book, chapters)
    }

    /** 样章探测结果: 正文容器 + 本章「下一页」链接规则。 */
    private data class SampleProbe(
        val contentSelector: String?,
        val nextContentRule: String?,
    )

    /**
     * 探样章: 逐个抓前几章, 同时确定正文容器与「下一页」规则。
     *
     * 站点常把一章拆成多个子页, 只靠正文容器会漏掉后续页; 这里把 `下一页` 链接
     * 写进 [ContentRule.nextContentUrl], 由 BookContent 沿链接逐页抓取并合并。
     *
     * 最多看前 3 章: 有的站第一章很短不分页, 但后面的长章会分页; 只要某一章探到
     * 下一页规则就写死, 避免整本漏抓。两项都探到即提前停止。
     */
    private suspend fun probeSampleChapters(sampleUrls: List<String>): SampleProbe {
        var contentSelector: String? = null
        var nextContentRule: String? = null
        for (sampleUrl in sampleUrls.distinct().take(3)) {
            if (sampleUrl.isBlank()) continue
            val html = fetchHtml(sampleUrl) ?: continue
            var doc = AnalyzeRuleCore().setContent(html, sampleUrl)
            if (contentSelector == null) {
                contentSelector = probeContentSelector(doc)
            }
            if (nextContentRule == null) {
                nextContentRule = detectNextContentRule(doc, sampleUrl)
            }
            // JS 渲染/加密站点: OkHttp 只能拿到 document.writeln(...) 脚本, 正文选择器必然为空;
            // 用隐藏 WebView 执行 JS 后重探一次。
            if (contentSelector == null) {
                val webHtml = fetchHtmlByWebView(sampleUrl) ?: continue
                doc = AnalyzeRuleCore().setContent(webHtml, sampleUrl)
                contentSelector = probeContentSelector(doc)
                if (nextContentRule == null) {
                    nextContentRule = detectNextContentRule(doc, sampleUrl)
                }
            }
            if (contentSelector != null && nextContentRule != null) break
        }
        return SampleProbe(contentSelector, nextContentRule)
    }

    /** 探正文容器: 返回第一个能取到 100 字以上纯文本的选择器。 */
    private fun probeContentSelector(doc: AnalyzeRuleCore): String? {
        for (rule in CONTENT_CONTAINER_RULES + GENERIC_CONTENT_RULES) {
            val text = runCatching { doc.getString("$rule@text") }.getOrNull()
            if (!text.isNullOrBlank() && text.trim().length >= 100) {
                return rule
            }
        }
        return null
    }

    /**
     * 探「下一页」链接: 只接受能返回**唯一** URL 的候选, 避免把目录/上一章一起抓进来。
     * 候选命中多个或解析失败就跳过; 全都不成立时退回无分页 (只读第一页)。
     */
    private fun detectNextContentRule(doc: AnalyzeRuleCore, currentUrl: String): String? {
        val currentAbs = NetworkUtils.getAbsoluteURL(currentUrl, currentUrl).orEmpty()
        for (selector in NEXT_CONTENT_URL_RULES) {
            val urls = runCatching {
                doc.getStringList("$selector@href", isUrl = true).orEmpty()
            }.getOrNull()
                ?.map { it.trim() }
                ?.filter { it.isNotEmpty() }
                ?.distinct()
                .orEmpty()
            if (urls.size != 1) continue
            val abs = NetworkUtils.getAbsoluteURL(currentUrl, urls[0]).orEmpty()
            if (abs.isBlank() || abs == currentAbs || abs.startsWith("#")) continue
            // `.next` 在多数站点指「下一章」; 只有目标 URL 是当前章的子页时才当分页
            if (selector == "a.next@href" && !isSubPageUrl(currentAbs, abs)) continue
            return "$selector@href"
        }
        return null
    }

    /** 取 host (含端口)。NetworkUtils 无 getHost, 用 URI 解析。 */
    private fun urlHost(url: String): String? = runCatching {
        val u = java.net.URI(url)
        if (u.host.isNullOrBlank()) null
        else if (u.port > 0) "${u.host}:${u.port}" else u.host
    }.getOrNull()

    /**
     * 自动书源刷新时复用同一套抓取链：OkHttp 优先，Cloudflare/JS 页面退回 WebView。
     * 公开给 WebBook，用于旧书源在重启后重新抓目录/详情。
     */
    suspend fun fetchHtmlForAutoSource(url: String): String? = fetchHtml(url)

    /** 抓 HTML: 先走 OkHttp; 挑战页/空响应时退回隐藏 WebView 执行 JS 后取 DOM。 */
    private suspend fun fetchHtml(url: String): String? {
        val plain = fetchHtmlByOkHttp(url)
        if (!plain.isNullOrBlank() && !looksBlocked(plain)) return plain
        // 站点若用 JS 渲染/加密正文或启用 Cloudflare, OkHttp 拿到的只是挑战页/空壳;
        // 退回隐藏 WebView 执行 JS 后再取 DOM。失败返回 null, 由调用方报错。
        val web = fetchHtmlByWebView(url)
        if (!web.isNullOrBlank() && !looksBlocked(web)) return web
        return null
    }

    private suspend fun fetchHtmlByOkHttp(url: String): String? {
        repeat(2) {
            try {
                val res = OkHttpClientProviders.get().okHttpClient.newCallStrResponse {
                    url(url)
                    get()
                }
                val body = res.body.orEmpty()
                if (body.isBlank()) return@repeat
                val finalHost = urlHost(res.url())
                val requestHost = urlHost(url)
                if (requestHost != null && finalHost != null &&
                    !finalHost.equals(requestHost, ignoreCase = true)
                ) {
                    throw NoStackTraceException("网址已跳转到其他站点: $finalHost")
                }
                return body
            } catch (e: NoStackTraceException) {
                throw e
            } catch (_: Exception) {
                // 连接被重置/超时等: 重试一次, 仍失败则由调用方提示
            }
        }
        return null
    }

    private suspend fun fetchHtmlByWebView(url: String): String? {
        repeat(2) { attempt ->
            val body = runCatching {
                val handle = BackstageWebViewProviders.get().create(
                    url = url,
                    delayTime = 3500L,
                )
                val res = handle.getStrResponse()
                val finalHost = urlHost(res.url())
                val requestHost = urlHost(url)
                if (requestHost != null && finalHost != null &&
                    !finalHost.equals(requestHost, ignoreCase = true)
                ) {
                    return@runCatching null
                }
                res.body.orEmpty()
            }.getOrNull()
            if (!body.isNullOrBlank() && !looksBlocked(body)) return body
            // Cloudflare 的挑战页可能在第一次 DOM 抓取后仍在切换；再给一轮 WebView
            // 会话，避免把挑战页误判为“没有目录”。
            if (attempt == 0) delay(2000L)
        }
        return null
    }

    /** 挑战页/拦截页特征: 这类 HTML 即使 HTTP 200 也不能当正文解析。 */
    private fun looksBlocked(html: String): Boolean {
        if (html.isBlank()) return true
        val low = html.lowercase()
        return low.contains("just a moment...") ||
            low.contains("challenge-platform") ||
            low.contains("cf-chl") ||
            low.contains("attention required! | cloudflare") ||
            low.contains("enable javascript and cookies to")
    }

    /** 判断 target 是否为 current 的同章子页 (`xxx.html` -> `xxx_1.html` / `xxx-2.html`)。 */
    private fun isSubPageUrl(current: String, target: String): Boolean {
        val curName = current.substringBefore('?').substringAfterLast('/')
        val tgtName = target.substringBefore('?').substringAfterLast('/')
        val curStem = curName.substringBeforeLast('.', "")
        val tgtStem = tgtName.substringBeforeLast('.', "")
        return tgtStem.startsWith(curStem) && tgtStem.length > curStem.length
    }

    /** 按候选规则取第一个非空值。 */
    private fun firstNonBlank(doc: AnalyzeRuleCore, rules: List<String>): String? {
        for (rule in rules) {
            val v = runCatching { doc.getString(rule) }.getOrNull()
            if (!v.isNullOrBlank()) return v.trim()
        }
        return null
    }

    /**
     * 书名专用: 逐个候选取值, 挑**最短**的非空结果。
     *
     * 原因: 书名常出现在 `h1` 里, 而 `h1` 可能含 `<i>万字</i>` 之类前缀或站点后缀,
     * 而 `h1 a` 只含纯书名。最短者通常就是最干净的书名。
     */
    private fun pickBest(doc: AnalyzeRuleCore, rules: List<String>): String? {
        var best: String? = null
        for (rule in rules) {
            val v = runCatching { doc.getString(rule) }.getOrNull()?.trim() ?: continue
            if (v.isEmpty()) continue
            if (best == null || v.length < best.length) best = v
        }
        return best
    }

    /**
     * 找目录页地址: 优先详情页里指向目录的链接 (「目录」/「章节」/「开始阅读」/「返回书页」),
     * 否则若详情页已含足够章节链接则返回 null (直接用详情页)。
     */
    private fun findTocUrl(doc: AnalyzeRuleCore, bookUrl: String, html: String): String? {
        // 详情页直接含大量章节链接时不再二次抓取
        val inline = extractChapters(html, bookUrl, bookUrl)
        if (inline.size >= 3) return null

        val keywords = listOf("目录", "章节", "开始阅读", "返回书页", "返回目录", "书页", "回目录", "查看全部")
        val links = runCatching { doc.getElements("a") }.getOrNull().orEmpty()
        for (el in links) {
            val text = runCatching { doc.getString("text", el) }.getOrNull().orEmpty()
            val href = runCatching { doc.getString("@href", el) }.getOrNull().orEmpty()
            if (href.isBlank() || href.startsWith("javascript:")) continue
            if (keywords.any { text.contains(it) }) {
                val abs = NetworkUtils.getAbsoluteURL(bookUrl, href)
                if (abs != bookUrl) return abs
            }
        }
        return null
    }

    /**
     * 启发式提取章节列表: 找链接密度高且章节名命中率高的容器。
     *
     * 复用 [WebBook] 体系里的 [BookChapter] 结构, 但不走书源规则, 直接按 DOM 特征打分。
     */
    private fun extractChapters(html: String, baseUrl: String, bookUrl: String): List<BookChapter> {
        val doc = AnalyzeRuleCore().setContent(html, baseUrl)
        val candidates = mutableListOf<Pair<Int, List<BookChapter>>>()

        // 1) 按候选容器规则: 先取容器节点, 再在该节点上取 a
        for (rule in TOC_CONTAINER_RULES) {
            val nodes = runCatching { doc.getElements(rule) }.getOrNull().orEmpty()
            for (node in nodes) {
                val sub = AnalyzeRuleCore().setContent(node, baseUrl)
                val list = chaptersFromContainer(sub, baseUrl, bookUrl)
                if (list.size >= 2) candidates += list.size to list
            }
        }

        // 2) 全文兜底: 所有 a 里挑章节名命中的
        val list = chaptersFromContainer(doc, baseUrl, bookUrl)
        if (list.size >= 2) candidates += list.size to list

        // 取章节数最多且不太离谱的 (防止把整站导航当目录)
        val best = candidates
            .filter { it.first in 2..20000 }
            .maxByOrNull { it.first }
            ?.second
            .orEmpty()

        // 去重 (同 url 只留第一条) 并保证顺序
        return best.distinctBy { it.url }
    }

    /** 从给定文档 (容器节点或整页) 提取章节链接。 */
    private fun chaptersFromContainer(
        doc: AnalyzeRuleCore,
        baseUrl: String,
        bookUrl: String,
    ): List<BookChapter> {
        val links = runCatching { doc.getElements("a") }.getOrNull().orEmpty()

        val result = mutableListOf<BookChapter>()
        for (el in links) {
            val href = runCatching { doc.getString("@href", el) }.getOrNull().orEmpty()
            if (href.isBlank() || href.startsWith("javascript:") || href.startsWith("#")) continue
            val title = runCatching { doc.getString("text", el) }.getOrNull().orEmpty().trim()
            if (title.isBlank()) continue
            if (!looksLikeChapterTitle(title)) continue
            val abs = NetworkUtils.getAbsoluteURL(baseUrl, href)
            result += BookChapter(
                bookUrl = bookUrl,
                title = title,
                url = abs,
            )
        }
        return result
    }

    /** 章节名特征: 含「第…章/节/回/卷」或纯数字标题, 且长度合理。 */
    private val chapterNameRegex = Regex(
        "^(第\\s*[0-9零一二三四五六七八九十百千万两]+\\s*[章节回卷集部篇]|正文\\s*[0-9零一二三四五六七八九十]*|" +
            "[0-9零一二三四五六七八九十百千万两]+)\\s*.*$"
    )

    private val navNoiseRegex = Regex(
        "^(首页|返回书页|返回目录|书页|回目录|加入书签|推荐本书|上一章|下一章|上一页|下一页|目录|章节列表|" +
            "展开全部|收起|更多|下载|手机阅读|书友网|排行榜|分类|登录|注册).*$"
    )

    private fun looksLikeChapterTitle(title: String): Boolean {
        if (title.length > 60) return false
        if (navNoiseRegex.containsMatchIn(title)) return false
        return chapterNameRegex.containsMatchIn(title) || title.matches(Regex("^[0-9]+$"))
    }

    /**
     * 构造自动书源。
     *
     * 关键约束 (都是实测踩出来的):
     * 1. 规则串末尾**必须**显式以 `@text` / `@html` 结尾。没有后缀时 legado 会把最后一个
     *    选择器片段当属性名去 `element.attr(lastRule)`, 取到空串后整条规则返回空,
     *    表现为「获取正文失败: 内容为空」。
     * 2. **不要**用 `||` 拼多候选: `RuleAnalyzer.splitRule` 把 `||` 当并列分支, 实测
     *    `.con||.nope@html` 返回空 (首个分支解析失败即污染整条), 行为依赖顺序不可靠。
     * 3. 正文容器优先用 [detectContentSelector] 探出的**唯一选择器**, 探不到才退回逗号多选。
     */
    private suspend fun buildAutoSource(
        host: String,
        bookUrl: String,
        tocUrl: String?,
        sampleChapterUrls: List<String>,
    ): BookSource {
        val probe = probeSampleChapters(sampleChapterUrls)
        val contentSelector = probe.contentSelector
        val infoRule = BookInfoRule(
            name = joinOr(DETAIL_NAME_RULES) + "@text",
            author = joinOr(DETAIL_AUTHOR_RULES) + "@text",
            intro = joinOr(DETAIL_INTRO_RULES) + "@html",
            coverUrl = joinOr(DETAIL_COVER_RULES),
        )
        val tocRule = TocRule(
            chapterList = joinOr(TOC_CONTAINER_RULES.map { "$it a" }),
            chapterName = "text",
            chapterUrl = "href",
        )
        val contentRule = ContentRule(
            content = (contentSelector?.let { "$it@html" }
                // 探测失败才用多选; 泛标签放最后, 避免只命中泛标签时抓进导航
                ?: (joinOr(CONTENT_CONTAINER_RULES + GENERIC_CONTENT_RULES) + "@html")),
            nextContentUrl = probe.nextContentRule,
        )
        return BookSource(
            bookSourceUrl = autoSourceUrl(host),
            bookSourceName = "$host（自动识别）",
            bookSourceGroup = AUTO_GROUP,
            bookSourceType = 0,
            bookUrlPattern = bookUrlPatternOf(bookUrl),
            enabled = true,
            enabledExplore = false,
            enabledReview = false,
            enabledCookieJar = true,
            enableDangerousApi = false,
            ruleBookInfo = encodeRule(infoRule),
            ruleToc = encodeRule(tocRule),
            ruleContent = encodeRule(contentRule),
        )
    }

    /** 由书籍地址反推 `bookUrlPattern`: 取 host + 路径前两级, 尽量宽松。 */
    private fun bookUrlPatternOf(bookUrl: String): String {
        val url = runCatching { java.net.URI(bookUrl) }.getOrNull() ?: return bookUrl
        val host = url.host ?: return bookUrl
        val path = url.path.orEmpty().trimEnd('/')
        val segments = path.split('/').filter { it.isNotBlank() }
        val prefix = if (segments.isEmpty()) "/"
        else "/" + segments.take(2).joinToString("/") + "/*"
        return "https?://$host$prefix"
    }

    /** 规则编码: 用 kotlinx 序列化, 失败返回空串。 */
    private fun encodeRule(rule: BookInfoRule): String =
        runCatching { KS_JSON.encodeToString(BookInfoRule.serializer(), rule) }.getOrElse { "" }

    private fun encodeRule(rule: TocRule): String =
        runCatching { KS_JSON.encodeToString(TocRule.serializer(), rule) }.getOrElse { "" }

    private fun encodeRule(rule: ContentRule): String =
        runCatching { KS_JSON.encodeToString(ContentRule.serializer(), rule) }.getOrElse { "" }
}



