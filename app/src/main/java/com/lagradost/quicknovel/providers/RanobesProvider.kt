package com.lagradost.quicknovel.providers

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonProperty
import com.lagradost.quicknovel.*
import com.lagradost.quicknovel.util.AppUtils.parseJson
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import java.net.URLEncoder
import java.util.Collections

/**
 * Ranobes provider.
 *
 * Chapters are NOT downloaded up front: [getChapters] returns placeholders ("Chapter N", url =
 * `<chapter list url>-------<index>-------<total>`) and [loadHtml] looks the real chapter up in
 * the site's chapter list page when it is opened. That keeps opening a novel to a single request.
 *
 * Requests go through `app`, which uses the CloudflareKiller interceptor (usesCloudFlareKiller):
 * Cloudflare and Ranobes' own "security check" captcha are solved there, in a WebView. No custom
 * headers are sent here on purpose, so the interceptor's captured browser session stays valid.
 */
object RanobesProvider : MainAPI() {
    override val name = "Ranobes"
    override val mainUrl = "https://ranobes.net"
    override val hasMainPage = true
    override val iconId = R.drawable.icon_ranobes
    override val iconBackgroundId = R.color.white
    override val usesCloudFlareKiller = true
    override val rateLimitTime = 2000L
    override val hasReviews = true

    override val tags = listOf(
        "Action" to "Action",
        "Adult" to "Adult",
        "Adventure" to "Adventure",
        "Comedy" to "Comedy",
        "Drama" to "Drama",
        "Ecchi" to "Ecchi",
        "Fantasy" to "Fantasy",
        "Game" to "Game",
        "Gender Bender" to "Gender%20Bender",
        "Harem" to "Harem",
        "Josei" to "Josei",
        "Historical" to "Historical",
        "Horror" to "Horror",
        "Martial Arts" to "Martial%20Arts",
        "Mature" to "Mature",
        "Mecha" to "Mecha",
        "Mystery" to "Mystery",
        "Psychological" to "Psychological",
        "Romance" to "Romance",
        "School Life" to "School%20Life",
        "Sci-fi" to "Sci-fi",
        "Seinen" to "Seinen",
        "Shoujo" to "Shoujo",
        "Shounen" to "Shounen",
        "Slice of Life" to "Slice%20of%20Life",
        "Shounen Ai" to "Shounen%20Ai",
        "Sports" to "Sports",
        "Supernatural" to "Supernatural",
        "Smut" to "Smut",
        "Tragedy" to "Tragedy",
        "Xianxia" to "Xianxia",
        "Xuanhuan" to "Xuanhuan",
        "Wuxia" to "Wuxia",
        "Yaoi" to "Yaoi",
    )

    /** Chapters per page of the site's chapter list. */
    private const val ITEMS_PER_PAGE = 25

    /** Separates `<chapter list url>`, `<index>` and `<total>` in a placeholder chapter url. */
    private const val SEPARATOR = "-------"

    /** A chapter list page is reused for this long: neighbouring chapters share the same page. */
    private const val LIST_PAGE_TTL_MS = 120_000L

    private val coverUrlRegex = Regex("""url\(\s*['"]?([^'")\s]+)""")
    private val bookIdRegex = Regex("""/novels/(\d+)""")

    /** page url -> (fetched at, chapter links oldest first), most recently used pages only. */
    private val listPageCache: MutableMap<String, Pair<Long, List<String>>> =
        Collections.synchronizedMap(
            object : LinkedHashMap<String, Pair<Long, List<String>>>(8, 0.75f, true) {
                override fun removeEldestEntry(
                    eldest: MutableMap.MutableEntry<String, Pair<Long, List<String>>>?
                ) = size > 4
            }
        )

    // ---- helpers -------------------------------------------------------------------------

    /** Ranobes' custom captcha was not solved (the dialog was cancelled or timed out). */
    private fun requireNoCaptcha(document: Document) {
        if (document.selectFirst("#vb-challenge-form, [name=vb_challenge]") != null) {
            throw ErrorLoadingException("Ranobes security check not solved, try again and solve the captcha")
        }
    }

    /** "background-image: url(...)" style of a cover element -> absolute image url. */
    private fun coverFromStyle(style: String?): String? {
        val match = coverUrlRegex.find(style ?: return null) ?: return null
        return fixUrlNull(match.groupValues[1])
    }

    /** Novel cards of /tags/genre/.. and /f/.. pages (article.shortstory, formerly div.short-cont). */
    private fun parseCards(document: Document): List<SearchResponse> {
        requireNoCaptcha(document)
        return document.select("article.shortstory").ifEmpty { document.select("div.short-cont") }
            .mapNotNull { card ->
                val link = card.selectFirst("h2.title > a") ?: return@mapNotNull null
                val url = fixUrlNull(link.attr("href")) ?: return@mapNotNull null
                newSearchResponse(name = link.text(), url = url) {
                    posterUrl = coverFromStyle(
                        (card.selectFirst("figure.cover")
                            ?: card.selectFirst("div.cont.showcont > div > a > figure"))?.attr("style")
                    )
                }
            }
    }

    // ---- browse and search ---------------------------------------------------------------

    override suspend fun loadMainPage(
        page: Int, mainCategory: String?, orderBy: String?, tag: String?
    ): HeadMainPageResponse {
        val base = if (tag.isNullOrBlank()) "$mainUrl/novels/" else "$mainUrl/tags/genre/$tag/"
        val url = if (page <= 1) base else "${base}page/$page/"
        return HeadMainPageResponse(url, parseCards(app.get(url).document))
    }

    override suspend fun search(query: String): List<SearchResponse> {
        // The site's own search page is filled by JavaScript, so use the catalogue title filter.
        val title = URLEncoder.encode(query.trim(), "UTF-8").replace("+", "%20")
        val url = "$mainUrl/f/l.title=$title/sort=news_read/order=desc/"
        return parseCards(app.get(url).document)
    }

    // ---- novel page ----------------------------------------------------------------------

    private fun getChapters(document: Document, bookUrl: String): List<ChapterData> {
        // a.read-continue exists twice: "Continue" (a chapter) and "Chapters list" (rel=index)
        val chapterListUrl = fixUrlNull(
            (document.selectFirst("a.read-continue[rel=index]")
                ?: document.selectFirst("a.read-continue[href*=/chapters/]"))?.attr("href")
        ) ?: bookIdRegex.find(bookUrl)?.groupValues?.get(1)?.let { "$mainUrl/chapters/$it/" }

        val totalChapters = document.selectFirst("li[title^=Glossary] span")?.text()
            ?.filter { it.isDigit() }?.toIntOrNull() ?: 0

        if (chapterListUrl != null && totalChapters > ITEMS_PER_PAGE) {
            return (0..<totalChapters).map { index ->
                newChapterData(
                    "Chapter ${index + 1}",
                    "$chapterListUrl$SEPARATOR$index$SEPARATOR$totalChapters"
                )
            }
        }

        // Short novels: the newest ITEMS_PER_PAGE chapters are on the novel page itself.
        return document.select("ul.chapters-scroll-list li").reversed()
            .mapIndexedNotNull { index, li ->
                val url = fixUrlNull(li.selectFirst("a")?.attr("href")) ?: return@mapIndexedNotNull null
                newChapterData(li.selectFirst("span.title")?.text() ?: "Chapter ${index + 1}", url)
            }
    }

    override suspend fun load(url: String): LoadResponse? {
        val document = app.get(url).document
        requireNoCaptcha(document)
        val name = document.selectFirst("h1.title")?.ownText()?.trim() ?: return null
        val chapters = getChapters(document, url)
        return newStreamResponse(url = url, name = name, data = chapters) {
            // h1.title > span is the original-language title, the authors are in the spec list
            author = document.select(".r-fullstory-spec li")
                .firstOrNull { it.text().trim().startsWith("Authors:") }
                ?.select("a")?.joinToString(", ") { it.text() }?.takeIf { it.isNotBlank() }
                ?: document.select("h1.title > span").last()?.text()
            tags = document.select("#mc-fs-genre a").map { it.text() }
            try {
                score = Score.from5(
                    document.selectFirst("#rate_b > div > div > div > span.bold")?.text()
                        ?.substringBefore("/")
                )

                peopleVoted = document.selectFirst("div.rate-stat-num > span.small.grey")?.text()!!
                    .filter { it.isDigit() }.toInt()
            } catch (_: Throwable) {
            }
            synopsis = document.selectFirst("div.moreless")?.text()
            views =
                document.selectFirst("#fs-info > div.r-fullstory-spec > ul:nth-child(2) > li:nth-child(1) > span")
                    ?.text()?.filter { it.isDigit() }?.toIntOrNull()
            posterUrl = fixUrlNull(document.selectFirst("div.poster > a > img")?.attr("src"))
            val statusHeader =
                document.selectFirst("li[title=Original status in: Chinese, Japanese, English, etc.] > span")
            setStatus(statusHeader?.text())
            related = getRelated(document)
            reviewData = document.selectFirst("input[name=newsid]")?.attr("value")?.takeIf { it.isNotBlank() }
                ?: bookIdRegex.find(url)?.groupValues?.get(1)
        }
    }

    private fun getRelated(dc: Document): List<SearchResponse> {
        return dc.select("div.tab-content > div.tab-pane > div.story_line").mapNotNull { element ->
            val href = element.selectFirst("a")?.attr("href") ?: return@mapNotNull null
            val title = element.selectFirst("span.title")?.text() ?: return@mapNotNull null
            newSearchResponse(
                name = title,
                url = href
            ) {
                posterUrl =
                    element.selectFirst("i.image.cover")?.attr("style")?.substringAfter(":url(")
                        ?.substringBefore(")")
            }
        }
    }

    override suspend fun loadReviews(url: String, page: Int, data: String?): List<UserReview> {
        val id = data ?: return emptyList()
        val ajaxUrl =
            "$mainUrl/engine/ajax/controller.php?mod=comments&cstart=$page&news_id=$id&skin=Dark"

        val res = app.get(ajaxUrl).parsedSafe<RanobesCommentsResponse>()
        val htmlContent = res?.comments ?: return emptyList()
        val document = Jsoup.parse(htmlContent)

        return document.select("div.comment").mapNotNull { item ->
            val info = item.selectFirst("div.com_info")
            val body = item.selectFirst("div.com_content")

            val contentElement = body?.selectFirst("div.cont-text")

            val isSpoiler =
                contentElement?.getElementsByClass("spoiler-cont")?.isNotEmpty() == true

            val reviewTxt = contentElement?.text() ?: ""
            if (reviewTxt.isBlank()) return@mapNotNull null

            val scoreRaw = item.selectFirst("span.review-rating-num")?.text()?.toFloatOrNull()
            val overallScore = scoreRaw?.times(200)?.toInt()

            newReview(reviewTxt) {
                username = info?.selectFirst(".name")?.text()
                date = info?.selectFirst("time")?.text()
                avatarUrl = info?.selectFirst(".avatar .cover")?.attr("style")
                    ?.substringAfter("url(")
                    ?.substringBefore(")")
                    ?.replace("'", "")

                rating = overallScore
                containsSpoilers = isSpoiler
            }
        }
    }

    // ---- chapters ------------------------------------------------------------------------

    /** Chapter links of one chapter list page, oldest first. */
    private fun parseChapterLinks(document: Document): List<String> {
        // Current site: <script id="chapters-data">{json}</script>
        val json = document.selectFirst("script#chapters-data")?.data()?.trim()?.takeIf { it.isNotBlank() }
            // Old site: window.__DATA__ = {json}
            ?: document.selectFirst("script:containsData(window.__DATA__)")?.data()
                ?.substringAfter("window.__DATA__ =")?.substringBeforeLast("}")?.trim()?.plus("}")
            ?: return emptyList()
        return try {
            parseJson<Root>(json).chapters.mapNotNull { it.link }.reversed()
        } catch (_: Throwable) {
            emptyList()
        }
    }

    /** Chapter links of list page [page] (1 = newest chapters). Neighbouring chapters share pages. */
    private suspend fun getChapterLinks(listUrl: String, page: Int): List<String> {
        val pageUrl = if (page <= 1) "$listUrl/" else "$listUrl/page/$page/"
        val now = System.currentTimeMillis()
        listPageCache[pageUrl]?.takeIf { now - it.first < LIST_PAGE_TTL_MS }?.let { return it.second }

        val document = app.get(pageUrl).document
        requireNoCaptcha(document)
        return parseChapterLinks(document).also { links ->
            if (links.isNotEmpty()) listPageCache[pageUrl] = now to links
        }
    }

    /**
     * Where chapter [index] (0 = oldest) of [total] is on the site's chapter list: the list page
     * (1 = the newest [ITEMS_PER_PAGE] chapters) and its position in that page counted oldest first.
     */
    private fun locateChapter(index: Int, total: Int): Pair<Int, Int> {
        val fromNewest = total - 1 - index
        val page = fromNewest / ITEMS_PER_PAGE + 1
        val totalPages = (total + ITEMS_PER_PAGE - 1) / ITEMS_PER_PAGE
        val rowsInPage =
            if (page == totalPages) total - (totalPages - 1) * ITEMS_PER_PAGE else ITEMS_PER_PAGE
        return page to rowsInPage - 1 - fromNewest % ITEMS_PER_PAGE
    }

    /** The h1 also holds a link to the novel now, so only its own text is the chapter title. */
    private fun chapterHtml(document: Document): String? {
        requireNoCaptcha(document)
        val title = (document.selectFirst("#dle-content article h1") ?: document.selectFirst("h1"))
            ?.ownText()?.trim().orEmpty()
        val content = document.selectFirst("#arrticle") ?: return null

        content.select("img").forEach { img ->
            val src = img.attr("src")
            if (src.isNotBlank()) {
                fixUrlNull(src)?.let { fixed -> img.attr("src", fixed) }
            }
        }

        return title + content.html()
    }

    override suspend fun loadHtml(url: String): String? {
        val parts = url.split(SEPARATOR)
        if (parts.size < 3) {
            return chapterHtml(app.get(url).document)
        }

        val index = parts[1].toIntOrNull() ?: return null
        val total = parts[2].toIntOrNull() ?: return null
        val (page, position) = locateChapter(index, total)

        val chapterUrl = getChapterLinks(parts[0].removeSuffix("/"), page).getOrNull(position)
            ?: return null
        return chapterHtml(app.get(chapterUrl).document)
    }

    // ---- json ----------------------------------------------------------------------------

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class Root(
        @JsonProperty("chapters")
        val chapters: List<Chapter> = emptyList(),
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class Chapter(
        @JsonProperty("link")
        val link: String? = null,
    )

    data class RanobesCommentsResponse(
        @JsonProperty("comments") val comments: String? = null
    )
}
