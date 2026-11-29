package com.lagradost.quicknovel.providers

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonProperty
import com.lagradost.quicknovel.*
import com.lagradost.quicknovel.util.AppUtils.parseJson
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import java.net.URLEncoder

object RanobesProvider : MainAPI() {
    override val name = "Ranobes"
    override val mainUrl = "https://ranobes.net"
    override val hasMainPage = true
    override val iconId = R.drawable.icon_ranobes
    override val iconBackgroundId = R.color.white
    override val usesCloudFlareKiller = true
    override val rateLimitTime = 3000L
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
        "Yuri" to "Yuri",
    )

    private val coverUrlRegex = Regex("""url\(\s*['"]?([^'")\s]+)""")
    private val bookIdRegex = Regex("""/novels/(\d+)""")
    private val firstIntRegex = Regex("""\d+""")
    private val windowDataRegex =
        Regex("""window\.__DATA__\s*=\s*(\{.*\})""", RegexOption.DOT_MATCHES_ALL)

    private const val MIN_REQUEST_GAP_MS = 1500L
    private val requestMutex = Mutex()
    private var lastRequestTimeMs = 0L

    private val cacheMutex = Mutex()
    private val chapterPageCache = object : LinkedHashMap<String, List<String>>(24, 0.75f, true) {
        override fun removeEldestEntry(
            eldest: MutableMap.MutableEntry<String, List<String>>?
        ): Boolean = size > 20
    }

    private fun isSecurityCheck(html: String?): Boolean {
        if (html.isNullOrEmpty()) return false
        return html.contains("id=\"vb-challenge-form\"") || html.contains("name=\"vb_challenge\"")
    }

    private suspend fun throttledGet(url: String): Document? {
        val responseText = requestMutex.withLock {
            val now = System.currentTimeMillis()
            val waitMs = MIN_REQUEST_GAP_MS - (now - lastRequestTimeMs)
            if (waitMs > 0) delay(waitMs)
            try {
                app.get(url).text
            } finally {
                lastRequestTimeMs = System.currentTimeMillis()
            }
        }
        if (isSecurityCheck(responseText)) return null
        return Jsoup.parse(responseText, url)
    }

    private suspend fun getChaptersForPage(pageUrl: String): List<String>? {
        return cacheMutex.withLock {
            chapterPageCache[pageUrl]?.let { return@withLock it }
            val document = throttledGet(pageUrl) ?: return@withLock null
            val parsed = getChapter(document)
            if (parsed.isEmpty()) return@withLock null
            chapterPageCache[pageUrl] = parsed
            parsed
        }
    }

    private fun coverFromStyle(style: String?): String? {
        if (style.isNullOrBlank()) return null
        val match = coverUrlRegex.find(style) ?: return null
        return fixUrlNull(match.groupValues[1])
    }

    private fun parseSearchCards(document: Document): List<SearchResponse> {
        val cards = document.select("article.shortstory").ifEmpty {
            document.select("article.block.story").ifEmpty {
                document.select("div.short-cont")
            }
        }
        val seen = HashSet<String>()
        return cards.mapNotNull { card ->
            val link = card.selectFirst("h2.title > a") ?: card.selectFirst(".title a[href]")
                ?: return@mapNotNull null
            val href = fixUrlNull(link.attr("href")) ?: return@mapNotNull null
            if (!href.contains("/novels/") || !seen.add(href)) return@mapNotNull null
            val title = link.text().trim()
            if (title.isBlank()) return@mapNotNull null

            newSearchResponse(name = title, url = href) {
                posterUrl = coverFromStyle(
                    (card.selectFirst("figure.cover")
                        ?: card.selectFirst("div.cont.showcont > div > a > figure"))
                        ?.attr("style")
                )
            }
        }
    }

    override suspend fun loadMainPage(
        page: Int, mainCategory: String?, orderBy: String?, tag: String?
    ): HeadMainPageResponse {
        val url = if (tag.isNullOrBlank()) {
            if (page <= 1) "$mainUrl/novels/" else "$mainUrl/novels/page/$page/"
        } else {
            if (page <= 1) "$mainUrl/tags/genre/$tag/" else "$mainUrl/tags/genre/$tag/page/$page/"
        }

        val document = throttledGet(url) ?: return HeadMainPageResponse(url, emptyList())
        return HeadMainPageResponse(url, parseSearchCards(document))
    }

    private suspend fun getChapters(document: Document, bookUrl: String): List<ChapterData> {
        val bookId = bookIdRegex.find(bookUrl)?.groupValues?.getOrNull(1)
        val rawChapterListUrl = fixUrlNull(document.selectFirst("a.read-continue")?.attr("href"))
            ?: bookId?.let { "$mainUrl/chapters/$it/" }
        val chapterListUrl = rawChapterListUrl?.let { "${it.removeSuffix("/")}/" }

        val firstPageData = chapterListUrl?.let { url ->
            try {
                throttledGet(url)?.let { parseChaptersData(it) }
            } catch (_: Throwable) {
                null
            }
        }

        if (firstPageData != null && chapterListUrl != null) {
            val newestChapters = firstPageData.chapters.reversed().mapIndexedNotNull { index, ch ->
                val link = fixUrlNull(ch.link) ?: return@mapIndexedNotNull null
                val title = ch.title?.trim()?.takeIf { it.isNotBlank() }
                    ?: "Chapter ${index + 1}"
                newChapterData(title, link)
            }
            if (newestChapters.isNotEmpty()) {
                cacheMutex.withLock {
                    chapterPageCache[chapterListUrl] = newestChapters.map { it.url }
                }
            }

            val totalChapters = firstPageData.countAll?.toInt()?.takeIf { it > 0 }
                ?: newestChapters.size
            val limit = firstPageData.limit?.toInt()?.takeIf { it > 0 } ?: 25
            val olderCount = (totalChapters - newestChapters.size).coerceAtLeast(0)

            val olderChapters = (0 until olderCount).map { chapterNumber ->
                val chapterUrl =
                    "$chapterListUrl-------$chapterNumber-------$totalChapters-------$limit"
                newChapterData("Chapter ${chapterNumber + 1}", chapterUrl)
            }
            return olderChapters + newestChapters
        }

        val scrollList = document.select("ul.chapters-scroll-list li").reversed()
            .mapIndexedNotNull { index, li ->
                val name = li.selectFirst("span.title")?.text()?.trim()
                    ?.takeIf { it.isNotBlank() } ?: "Chapter ${index + 1}"
                val url = fixUrlNull(li.selectFirst("a")?.attr("href"))
                    ?: return@mapIndexedNotNull null
                newChapterData(name, url)
            }

        val fallbackTotal = document.selectFirst("li[title*=\"Glossary\"] span")
            ?.text()?.let { firstIntRegex.find(it)?.value?.toIntOrNull() } ?: 0

        if (fallbackTotal > scrollList.size && chapterListUrl != null) {
            val olderCount = (fallbackTotal - scrollList.size).coerceAtLeast(0)
            val olderChapters = (0 until olderCount).map { chapterNumber ->
                val chapterUrl = "$chapterListUrl-------$chapterNumber-------$fallbackTotal"
                newChapterData("Chapter ${chapterNumber + 1}", chapterUrl)
            }
            return olderChapters + scrollList
        }

        return scrollList
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val trimmed = query.trim()
        if (trimmed.isBlank()) return emptyList()
        val encoded = URLEncoder.encode(trimmed, "UTF-8").replace("+", "%20")
        val url = "$mainUrl/f/l.title=$encoded/sort=news_read/order=desc"
        val document = throttledGet(url) ?: return emptyList()
        return parseSearchCards(document)
    }

    override suspend fun load(url: String): LoadResponse? {
        val document = throttledGet(url) ?: return null
        val name = document.selectFirst("h1.title")?.clone()?.apply {
            select(".subtitle, [hidden]").remove()
        }?.text()?.trim()?.takeIf { it.isNotBlank() }
            ?: document.selectFirst("meta[property='og:title']")?.attr("content")?.trim()
                ?.takeIf { it.isNotBlank() }
            ?: return null

        val chapters = getChapters(document, url)
        return newStreamResponse(url = url, name = name, data = chapters) {
            val authorsList = document.select(".r-fullstory-spec li")
                .firstOrNull { it.text().trim().startsWith("Authors:") }
                ?.select("a")?.mapNotNull { it.text().trim().takeIf(String::isNotBlank) }
                ?.joinToString(", ")
            author = authorsList?.takeIf { it.isNotBlank() }
                ?: document.select("h1.title > span").last()?.text()

            tags = document.select("#mc-fs-genre a")
                .mapNotNull { it.text().trim().takeIf(String::isNotBlank) }
                .distinct()

            try {
                val ratingText = (document.selectFirst("#rate_b > div > div > div > span.bold")
                    ?: document.selectFirst(".rate-stat-num .bold"))
                    ?.text()?.substringBefore("/")
                score = Score.from5(ratingText)
                peopleVoted = document.selectFirst("div.rate-stat-num > span.small.grey")?.text()
                    ?.filter { it.isDigit() }?.toIntOrNull()
            } catch (_: Throwable) {
            }

            val descEl = (document.selectFirst(".r-desription .moreless")
                ?: document.selectFirst("div.moreless")
                ?: document.selectFirst(".r-desription .cont-text"))?.clone()
            descEl?.select("span.grey, script, style")?.remove()
            synopsis = descEl?.text()?.trim()

            views =
                document.selectFirst("#fs-info > div.r-fullstory-spec > ul:nth-child(2) > li:nth-child(1) > span")
                    ?.text()?.filter { it.isDigit() }?.toIntOrNull()

            posterUrl = fixUrlNull(document.selectFirst("meta[property='og:image']")?.attr("content"))
                ?: coverFromStyle(document.selectFirst(".r-fullstory-poster figure.cover")?.attr("style"))
                ?: fixUrlNull(document.selectFirst("div.poster > a > img")?.attr("src"))

            val statusHeader =
                document.selectFirst("li[title=Original status in: Chinese, Japanese, English, etc.] > span")
                    ?: document.select(".r-fullstory-spec li")
                        .firstOrNull { it.text().trim().startsWith("Status in COO") }
                        ?.selectFirst("a")
            setStatus(statusHeader?.text())

            related = getRelated(document)
            reviewData = document.selectFirst("input[name=newsid]")?.attr("value")
                ?.takeIf { it.isNotBlank() }
                ?: bookIdRegex.find(url)?.groupValues?.getOrNull(1)
        }
    }

    private fun getRelated(dc: Document): List<SearchResponse> {
        return dc.select("div.tab-content > div.tab-pane > div.story_line").mapNotNull { element ->
            val href = fixUrlNull(element.selectFirst("a")?.attr("href")) ?: return@mapNotNull null
            val title = element.selectFirst("span.title")?.text()?.trim()
                ?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            newSearchResponse(
                name = title,
                url = href
            ) {
                posterUrl = coverFromStyle(element.selectFirst("i.image.cover")?.attr("style"))
            }
        }
    }

    override suspend fun loadReviews(url: String, page: Int, data: String?): List<UserReview> {
        val id = data ?: return emptyList()
        val ajaxUrl =
            "$mainUrl/engine/ajax/controller.php?mod=comments&cstart=$page&news_id=$id&skin=Dark"

        val res = requestMutex.withLock {
            val now = System.currentTimeMillis()
            val waitMs = MIN_REQUEST_GAP_MS - (now - lastRequestTimeMs)
            if (waitMs > 0) delay(waitMs)
            try {
                app.get(ajaxUrl).parsedSafe<RanobesCommentsResponse>()
            } finally {
                lastRequestTimeMs = System.currentTimeMillis()
            }
        }
        val htmlContent = res?.comments ?: return emptyList()
        val document = Jsoup.parse(htmlContent)

        return document.select("div.comment").mapNotNull { item ->
            val info = item.selectFirst("div.com_info")
            val body = item.selectFirst("div.com_content")
            val contentElement = body?.selectFirst("div.cont-text")

            val isSpoiler =
                contentElement?.getElementsByClass("spoiler-cont")?.isNotEmpty() == true

            val reviewTxt = contentElement?.text()?.trim() ?: ""
            if (reviewTxt.isBlank()) return@mapNotNull null

            val scoreRaw = item.selectFirst("span.review-rating-num")?.text()?.toFloatOrNull()
            val overallScore = scoreRaw?.times(200)?.toInt()

            newReview(reviewTxt) {
                username = info?.selectFirst(".name")?.text()
                date = info?.selectFirst("time")?.text()
                avatarUrl = coverFromStyle(info?.selectFirst(".avatar .cover")?.attr("style"))
                rating = overallScore
                containsSpoilers = isSpoiler
            }
        }
    }

    private fun parseChaptersData(document: Document): Root? {
        val chaptersScript = document.selectFirst("script#chapters-data")?.data()?.trim()
        if (!chaptersScript.isNullOrBlank()) {
            try {
                return parseJson<Root>(chaptersScript)
            } catch (_: Throwable) {
            }
        }

        for (scriptEl in document.select("script:containsData(window.__DATA__)")) {
            val match = windowDataRegex.find(scriptEl.data()) ?: continue
            val jsonString = match.groupValues[1].trim()
            try {
                return parseJson<Root>(jsonString)
            } catch (_: Throwable) {
            }
        }
        return null
    }

    private fun getChapter(document: Document): List<String> {
        return parseChaptersData(document)?.chapters?.mapNotNull { fixUrlNull(it.link) }?.reversed()
            ?: emptyList()
    }

    private fun getPaginationPositionAndRelativeIndexDescendant(
        chapterBigIndex: Int,
        totalChapters: Int,
        itemsPerPage: Int
    ): Pair<Int, Int>? {
        if (totalChapters <= 0 || itemsPerPage <= 0 || chapterBigIndex !in 0 until totalChapters) {
            return null
        }
        val totalPages = (totalChapters + itemsPerPage - 1) / itemsPerPage
        val page = (totalChapters - 1 - chapterBigIndex) / itemsPerPage + 1
        val chaptersInLastPage = (totalChapters % itemsPerPage).let {
            if (it == 0) itemsPerPage else it
        }
        val index = if (page == totalPages) {
            chapterBigIndex % itemsPerPage
        } else {
            (chapterBigIndex - chaptersInLastPage) % itemsPerPage
        }
        return page to index
    }

    override suspend fun loadHtml(url: String): String? {
        val chapterData = url.split("-------")
        val targetUrl = if (chapterData.size < 3) {
            url
        } else {
            val baseUrl = chapterData[0].removeSuffix("/")
            val chapterBigIndex = chapterData[1].toIntOrNull() ?: return null
            val totalChapters = chapterData[2].toIntOrNull() ?: return null
            val itemsPerPage = chapterData.getOrNull(3)?.toIntOrNull()?.takeIf { it > 0 } ?: 25

            val (page, index) = getPaginationPositionAndRelativeIndexDescendant(
                chapterBigIndex,
                totalChapters,
                itemsPerPage
            ) ?: return null

            val pageUrl = if (page <= 1) "$baseUrl/" else "$baseUrl/page/$page/"
            val chaptersInPage = getChaptersForPage(pageUrl) ?: return null
            chaptersInPage.getOrNull(index) ?: return null
        }

        val dc = throttledGet(targetUrl) ?: return null
        val titleEl = dc.selectFirst("#dle-content > article > div.block.story.shortstory > h1")
            ?: dc.selectFirst("h1.title")
        val title = titleEl?.clone()?.apply {
            select(".subtitle, [hidden], span.grey").remove()
        }?.outerHtml() ?: ""

        val content = (dc.selectFirst("#arrticle") ?: dc.selectFirst("div.text"))?.clone()
            ?: return null

        content.select("script, style, ins, iframe, .free-support-top, [id^=bg-ssp], .adsbygoogle")
            .remove()

        content.select("img").forEach { img ->
            val src = img.attr("src")
            if (src.isNotBlank()) {
                fixUrlNull(src)?.let { fixed -> img.attr("src", fixed) }
            }
        }

        return title + content.html()
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class Root(
        @JsonProperty("book_title")
        val bookTitle: String? = null,
        @JsonProperty("book_link")
        val bookLink: String? = null,
        @JsonProperty("book_id")
        val bookId: Long? = null,
        @JsonProperty("chapters")
        val chapters: List<Chapter> = emptyList(),
        @JsonProperty("pages_count")
        val pagesCount: Long? = null,
        @JsonProperty("count_all")
        val countAll: Long? = null,
        @JsonProperty("cstart")
        val cstart: Long? = null,
        @JsonProperty("limit")
        val limit: Long? = null,
        @JsonProperty("search")
        val search: String? = null,
        @JsonProperty("default")
        val default: List<Any?>? = null,
        @JsonProperty("search_timeout")
        val searchTimeout: Any? = null,
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class Chapter(
        @JsonProperty("id")
        val id: String? = null,
        @JsonProperty("title")
        val title: String? = null,
        @JsonProperty("date")
        val date: String? = null,
        @JsonProperty("comm_num")
        val commNum: String? = null,
        @JsonProperty("show_date")
        val showDate: String? = null,
        @JsonProperty("link")
        val link: String? = null,
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class RanobesCommentsResponse(
        @JsonProperty("comments") val comments: String? = null
    )
}
