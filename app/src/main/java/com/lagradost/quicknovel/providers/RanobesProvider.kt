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
import org.jsoup.nodes.Element
import org.jsoup.nodes.TextNode
import java.net.URLEncoder

/**
 * Ranobes provider (DLE engine + DLE Filter module), modelled on the ranobes.lua plugin.
 *
 * Site layout:
 *  - /novels/ and /f/<filters>/ : article.shortstory, only 10 novels per site page
 *  - /updates/                  : latest updates, every row links to a CHAPTER
 *  - /chapters/<id>/page/N/     : JSON in <script id="chapters-data">, 25 chapters per page,
 *                                 NEWEST first (page 1 = the 25 newest chapters)
 *  - #arrticle                  : chapter text
 *
 * The chapter list is the concatenation of the real rows of every list page (like the plugin's
 * "Full" mode). The site's counters (`count_all`, `pages_count`) are NOT used: they don't match
 * the rows on every novel (224 shown for 217 real chapters, 124 for 128), so pages are simply
 * followed until the site has no more rows.
 */
object RanobesProvider : MainAPI() {
    override val name = "Ranobes"
    override val mainUrl = "https://ranobes.net"
    override val hasMainPage = true
    override val iconId = R.drawable.icon_ranobes
    override val iconBackgroundId = R.color.white
    override val usesCloudFlareKiller = true

    // Between two chapter downloads (the app applies this itself).
    override val rateLimitTime = 1500L
    override val hasReviews = true

    // ---- tuning ---------------------------------------------------------------------------
    /** Minimum gap between two requests made by this provider. */
    private const val MIN_GAP_MS = 900L

    /** The site only shows 10 novels per page, so every app page fetches a few site pages. */
    private const val SITE_PAGES_PER_APP_PAGE = 3

    /** Search is not paginated by the app, so fetch this many site pages in one go (10 each). */
    private const val SEARCH_SITE_PAGES = 5

    /** Safety cap for /chapters/<id>/page/N/ pages followed while loading a book (25 each). */
    private const val MAX_CHAPTER_LIST_PAGES = 200

    private const val DEFAULT_LIMIT = 25

    // ---- browse options ----------------------------------------------------------------
    private val genres = listOf(
        "Action", "Adult", "Adventure", "Comedy", "Drama", "Ecchi", "Fantasy", "Game",
        "Gender Bender", "Harem", "Josei", "Historical", "Horror", "Martial Arts", "Mature",
        "Mecha", "Mystery", "Psychological", "Romance", "School Life", "Sci-fi", "Seinen",
        "Shoujo", "Shounen", "Slice of Life", "Shounen Ai", "Sports", "Supernatural", "Smut",
        "Tragedy", "Xianxia", "Xuanhuan", "Wuxia", "Yaoi", "Yuri",
    )

    override val tags = genres.map { it to it }

    private const val SORT_UPDATES = "updates"
    override val orderBys = listOf(
        "Latest updates" to SORT_UPDATES,
        "New novels" to "date;desc",
        "Most viewed" to "news_read;desc",
        "Rating" to "rating",
        "Most chapters" to "d.chap-num;desc",
        "Recently modified" to "editdate;desc",
        "Title (A-Z)" to "title;asc",
    )

    // ---- regex ---------------------------------------------------------------------------
    private val coverUrlRegex = Regex("""url\(\s*['"]?([^'")\s]+)""")
    private val novelIdRegex = Regex("""/novels/(\d+)""")
    private val mirrorRegex = Regex("""^https?://(?:www\.)?ranobes\.[a-z]+""", RegexOption.IGNORE_CASE)
    private val chapterNumberRegex = Regex("""/(\d+)\.html""")
    private val chapterUrlRegex = Regex("""/([^/]+)-(\d+)/\d+\.html""")
    private val windowDataRegex =
        Regex("""window\.__DATA__\s*=\s*(\{.*\})""", RegexOption.DOT_MATCHES_ALL)
    private val leadingChapterRegex = Regex("""^\s*Chapter\s+\d+\b.{0,150}$""", RegexOption.IGNORE_CASE)
    private val creditRegex =
        Regex("""^\s*(Translator|Editor|Proofreader)\s*:.{0,70}$""", RegexOption.IGNORE_CASE)
    private val domainRegex = Regex("""ranobes\.[a-z]+""", RegexOption.IGNORE_CASE)

    // ---- http helpers --------------------------------------------------------------------
    private open class RanobesException(message: String) : Exception(message)

    /** The site answered with its "Security check" / 403 / 429 (IP rate limited). */
    private class RanobesBlockedException(message: String) : RanobesException(message)

    /** HTTP 404, e.g. a list page past the last page. */
    private class RanobesNotFoundException(message: String) : RanobesException(message)

    private val throttleMutex = Mutex()
    private var lastRequestAt = 0L

    private suspend fun throttle() {
        throttleMutex.withLock {
            val wait = MIN_GAP_MS - (System.currentTimeMillis() - lastRequestAt)
            if (wait > 0) delay(wait)
            lastRequestAt = System.currentTimeMillis()
        }
    }

    private fun isSecurityCheck(body: String): Boolean =
        body.contains("id=\"vb-challenge-form\"") || body.contains("name=\"vb_challenge\"")

    private fun blocked(url: String) = RanobesBlockedException(
        "Ranobes asked for a security check / blocked this IP temporarily. " +
                "Open $mainUrl in your browser, solve it, wait a few minutes and retry. ($url)"
    )

    /** Downloads [url] with spacing between requests. Throws on block, 404 and other errors. */
    private suspend fun fetchText(url: String): String {
        var lastCode = -1
        for (attempt in 1..2) {
            throttle()
            val res = app.get(url)
            val body = res.text
            if (isSecurityCheck(body)) throw blocked(url)
            lastCode = res.code
            if (lastCode in 200..299) return body
            if (lastCode == 403 || lastCode == 429 || lastCode == 503) throw blocked(url)
            if (lastCode == 404) throw RanobesNotFoundException("Ranobes: 404 for $url")
            delay(500)
        }
        throw RanobesException("Ranobes: HTTP $lastCode for $url")
    }

    private suspend fun fetchDocument(url: String): Document = Jsoup.parse(fetchText(url), url)

    /** Every link is rewritten to [mainUrl] so one book never has two identities (.net / .top). */
    private fun toBase(url: String?): String? {
        if (url.isNullOrBlank()) return null
        val fixed = fixUrl(url.trim())
        return mirrorRegex.replace(fixed, mainUrl)
    }

    private fun enc(value: String): String =
        URLEncoder.encode(value, "UTF-8").replace("+", "%20")

    private fun coverFromStyle(style: String?): String? {
        if (style.isNullOrBlank()) return null
        val match = coverUrlRegex.find(style) ?: return null
        return toBase(match.groupValues[1])
    }

    private fun bookIdOf(url: String): String? = novelIdRegex.find(url)?.groupValues?.get(1)

    // ---- listing pages -------------------------------------------------------------------
    private class ListPage(val items: List<SearchResponse>, val hasNext: Boolean)

    private fun parseArticles(document: Document): List<SearchResponse> {
        val cards = document.select("article.shortstory").ifEmpty {
            document.select("article.block.story").ifEmpty { document.select("div.short-cont") }
        }
        val seen = HashSet<String>()
        return cards.mapNotNull { card ->
            val link = card.selectFirst("h2.title > a") ?: card.selectFirst(".title a[href]")
            ?: return@mapNotNull null
            val href = toBase(link.attr("href")) ?: return@mapNotNull null
            // only novel pages: /novels/<id>-<slug>.html
            if (!novelIdRegex.containsMatchIn(href) || !seen.add(href)) return@mapNotNull null
            val title = link.text().trim()
            if (title.isBlank()) return@mapNotNull null

            newSearchResponse(name = title, url = href) {
                posterUrl = coverFromStyle(
                    (card.selectFirst("figure.cover")
                        ?: card.selectFirst("div.cont.showcont > div > a > figure"))?.attr("style")
                )
            }
        }
    }

    /** /updates/ rows point at a chapter; the novel url is derived from it. */
    private fun parseUpdates(document: Document): List<SearchResponse> {
        val seen = HashSet<String>()
        return document.select("div.block.story_line").mapNotNull { row ->
            val a = row.selectFirst("a[href]") ?: return@mapNotNull null
            val title = row.selectFirst("h3")?.text()?.trim()?.takeIf { it.isNotBlank() }
                ?: return@mapNotNull null
            val chapterUrl = toBase(a.attr("href")) ?: return@mapNotNull null
            val m = chapterUrlRegex.find(chapterUrl) ?: return@mapNotNull null
            val novelUrl = "$mainUrl/novels/${m.groupValues[2]}-${m.groupValues[1]}.html"
            if (!seen.add(novelUrl)) return@mapNotNull null

            newSearchResponse(name = title, url = novelUrl) {
                posterUrl = coverFromStyle(row.selectFirst("i.cover")?.attr("style"))
            }
        }
    }

    private fun hasNextLink(document: Document) = document.selectFirst(".page_next a[href]") != null

    private suspend fun fetchList(
        url: String,
        parser: (Document) -> List<SearchResponse>
    ): ListPage {
        val document = try {
            fetchDocument(url)
        } catch (e: RanobesNotFoundException) {
            // out-of-range page (404) = end of list
            return ListPage(emptyList(), false)
        }
        val items = parser(document)
        return ListPage(items, items.isNotEmpty() && hasNextLink(document))
    }

    private fun pagePath(base: String, page: Int) = if (page > 1) "${base}page/$page/" else base

    /**
     * DLE Filter url, format copied from the site:
     * /f/n.genre=Action/l.title=foo/sort=date/order=desc/page/2/
     * Keys are in alphabetical order like the site does. [sort] is "key;direction".
     */
    private fun buildFilterUrl(specs: List<Pair<String, String>>, sort: String, page: Int): String {
        val segs = specs.filter { it.second.isNotBlank() }.map { "${it.first}=${it.second}" }.toMutableList()
        if (segs.isEmpty() && sort == "date;desc") {
            return pagePath("$mainUrl/novels/", page)
        }
        val sortKey = sort.substringBefore(';')
        val sortDir = sort.substringAfter(';', "")
        if (sortKey.isNotBlank()) segs.add("sort=${enc(sortKey)}")
        if (sortDir.isNotBlank()) segs.add("order=${enc(sortDir)}")
        val url = "$mainUrl/f/${segs.joinToString("/")}/"
        return if (page > 1) "${url}page/$page/" else url
    }

    private fun listUrl(page: Int, genre: String?, sort: String?): String {
        val sortValue = sort?.takeIf { it.isNotBlank() } ?: SORT_UPDATES
        if (sortValue == SORT_UPDATES && genre.isNullOrBlank()) {
            return pagePath("$mainUrl/updates/", page)
        }
        val effectiveSort = if (sortValue == SORT_UPDATES) "editdate;desc" else sortValue
        val specs = listOf("n.genre" to (genre?.takeIf { it.isNotBlank() }?.let { enc(it) } ?: ""))
        return buildFilterUrl(specs, effectiveSort, page)
    }

    override suspend fun loadMainPage(
        page: Int, mainCategory: String?, orderBy: String?, tag: String?
    ): HeadMainPageResponse {
        val isUpdates = (orderBy ?: SORT_UPDATES) == SORT_UPDATES && tag.isNullOrBlank()
        val first = (page - 1) * SITE_PAGES_PER_APP_PAGE + 1
        val last = first + SITE_PAGES_PER_APP_PAGE - 1

        val all = ArrayList<SearchResponse>()
        val seen = HashSet<String>()
        var firstUrl: String? = null
        for (sitePage in first..last) {
            val url = listUrl(sitePage, tag, orderBy)
            if (firstUrl == null) firstUrl = url
            val result = try {
                fetchList(url) { if (isUpdates) parseUpdates(it) else parseArticles(it) }
            } catch (e: RanobesException) {
                // keep what we already have, only fail when nothing at all could be loaded
                if (all.isEmpty()) throw ErrorLoadingException(e.message)
                break
            }
            all.addAll(result.items.filter { seen.add(it.url) })
            if (!result.hasNext) break
        }
        return HeadMainPageResponse(firstUrl ?: mainUrl, all)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val q = query.trim()
        if (q.isBlank()) return emptyList()
        // The site's own /search/ is filled by JavaScript (empty HTML), so use the title filter.
        val all = ArrayList<SearchResponse>()
        val seen = HashSet<String>()
        for (sitePage in 1..SEARCH_SITE_PAGES) {
            val url = buildFilterUrl(listOf("l.title" to enc(q)), "news_read;desc", sitePage)
            val result = try {
                fetchList(url) { parseArticles(it) }
            } catch (e: RanobesException) {
                if (all.isEmpty()) throw ErrorLoadingException(e.message)
                break
            }
            all.addAll(result.items.filter { seen.add(it.url) })
            if (!result.hasNext) break
        }
        return all
    }

    // ---- chapter list --------------------------------------------------------------------
    private fun parseChaptersData(document: Document): Root? {
        val script = document.selectFirst("script#chapters-data")?.data()?.trim()
        if (!script.isNullOrBlank()) {
            try {
                return parseJson<Root>(script)
            } catch (_: Throwable) {
            }
        }
        for (el in document.select("script:containsData(window.__DATA__)")) {
            val json = windowDataRegex.find(el.data())?.groupValues?.get(1)?.trim() ?: continue
            try {
                return parseJson<Root>(json)
            } catch (_: Throwable) {
            }
        }
        return null
    }

    private fun chaptersUrl(id: String, sitePage: Int) =
        if (sitePage <= 1) "$mainUrl/chapters/$id/" else "$mainUrl/chapters/$id/page/$sitePage/"

    /** One page of the site's chapter list (newest first). Null when the page has no rows. */
    private suspend fun fetchChapterPage(id: String, sitePage: Int): Root? {
        val root = try {
            parseChaptersData(fetchDocument(chaptersUrl(id, sitePage)))
        } catch (e: RanobesNotFoundException) {
            null
        } catch (e: RanobesException) {
            throw ErrorLoadingException(e.message)
        }
        return root?.takeIf { it.chapters.isNotEmpty() }
    }

    private fun chapterFromRow(ch: Chapter): ChapterData? {
        val link = toBase(ch.link) ?: return null
        val title = ch.title?.trim()?.takeIf { it.isNotBlank() }
            ?: chapterNumberRegex.find(link)?.groupValues?.get(1)?.let { "Chapter $it" }
            ?: link
        return newChapterData(title, link, fix = false)
    }

    /** The "Last chapters" tab of the novel page, oldest first. Fresher than /chapters/. */
    private fun scrollListChapters(document: Document): List<ChapterData> =
        document.select("ul.chapters-scroll-list li").reversed().mapNotNull { li ->
            val href = toBase(li.selectFirst("a")?.attr("href")) ?: return@mapNotNull null
            val name = li.selectFirst("span.title")?.text()?.trim()?.takeIf { it.isNotBlank() }
                ?: href
            newChapterData(name, href, fix = false)
        }

    /**
     * The /chapters/<id>/ JSON can lag a few chapters behind the novel page. Anything the novel
     * page lists after the newest chapter we already know is appended.
     */
    private fun appendFreshChapters(chapters: MutableList<ChapterData>, document: Document) {
        val fresh = scrollListChapters(document)
        val known = chapters.mapTo(HashSet()) { it.url }
        val lastKnown = fresh.indexOfLast { it.url in known }
        if (lastKnown < 0) return // no overlap: can't tell what is new, leave the list alone
        chapters.addAll(fresh.drop(lastKnown + 1).filter { known.add(it.url) })
    }

    /** Whole chapter list, oldest first, built from the real rows of every list page. */
    private suspend fun getChapters(document: Document, bookUrl: String): List<ChapterData> {
        val id = bookIdOf(bookUrl) ?: return scrollListChapters(document)
        val first = fetchChapterPage(id, 1) ?: return scrollListChapters(document)
        val limit = first.limit?.toInt()?.takeIf { it > 0 } ?: DEFAULT_LIMIT

        val seen = HashSet<String>()
        val newestFirst = ArrayList<ChapterData>()
        fun addRows(root: Root): Int {
            var added = 0
            for (row in root.chapters) {
                val chapter = chapterFromRow(row) ?: continue
                if (seen.add(chapter.url)) {
                    newestFirst.add(chapter)
                    added++
                }
            }
            return added
        }

        // Follow the pages until the site runs out of rows: a short page is the last one, and a
        // page that adds nothing new (the site repeating an earlier page) ends the walk too.
        var page = 1
        var data: Root = first
        while (addRows(data) > 0 && data.chapters.size >= limit && page < MAX_CHAPTER_LIST_PAGES) {
            page++
            data = fetchChapterPage(id, page) ?: break
        }

        val chapters = newestFirst.reversed().toMutableList()
        appendFreshChapters(chapters, document)
        return chapters
    }

    // ---- book details --------------------------------------------------------------------
    override suspend fun load(url: String): LoadResponse? {
        val bookUrl = toBase(url) ?: return null
        val document = fetchDocument(bookUrl)

        val name = document.selectFirst("h1.title")?.clone()?.apply {
            select(".subtitle, [hidden]").remove()
        }?.text()?.trim()?.takeIf { it.isNotBlank() }
            ?: document.selectFirst("meta[property='og:title']")?.attr("content")?.trim()
                ?.takeIf { it.isNotBlank() }
            ?: return null

        val chapters = getChapters(document, bookUrl)

        return newStreamResponse(url = bookUrl, name = name, data = chapters) {
            val specs = document.select(".r-fullstory-spec li")
            author = specs.firstOrNull { it.text().trim().startsWith("Authors:") }
                ?.select("a")?.mapNotNull { it.text().trim().takeIf(String::isNotBlank) }
                ?.joinToString(", ")?.takeIf { it.isNotBlank() }
                ?: document.select("h1.title > span").lastOrNull()?.text()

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

            views = document.selectFirst("#fs-info > div.r-fullstory-spec > ul:nth-child(2) > li:nth-child(1) > span")
                ?.text()?.filter { it.isDigit() }?.toIntOrNull()

            posterUrl = toBase(document.selectFirst("meta[property='og:image']")?.attr("content"))
                ?: coverFromStyle(document.selectFirst(".r-fullstory-poster figure.cover")?.attr("style"))
                ?: toBase(document.selectFirst("div.poster > a > img")?.attr("src"))

            val statusEl = specs.firstOrNull { it.text().trim().startsWith("Status in COO") }
                ?.selectFirst("a")
                ?: document.selectFirst("li[title=Original status in: Chinese, Japanese, English, etc.] > span")
            setStatus(statusEl?.text())

            related = getRelated(document)
            reviewData = document.selectFirst("input[name=newsid]")?.attr("value")
                ?.takeIf { it.isNotBlank() } ?: bookIdOf(bookUrl)
        }
    }

    private fun getRelated(dc: Document): List<SearchResponse> {
        return dc.select("div.tab-content > div.tab-pane > div.story_line").mapNotNull { element ->
            val href = toBase(element.selectFirst("a")?.attr("href")) ?: return@mapNotNull null
            val title = element.selectFirst("span.title")?.text()?.trim()
                ?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            newSearchResponse(name = title, url = href) {
                posterUrl = coverFromStyle(element.selectFirst("i.image.cover")?.attr("style"))
            }
        }
    }

    // ---- chapter text --------------------------------------------------------------------
    override suspend fun loadHtml(url: String): String? {
        val document = fetchDocument(url)
        val content = (document.selectFirst("#arrticle") ?: document.selectFirst("div.text"))
            ?.clone() ?: return null

        content.select("script, style, ins, iframe, .free-support-top, [id^=bg-ssp], .adsbygoogle")
            .remove()
        cleanContent(content)

        content.select("img").forEach { img ->
            val src = img.attr("src")
            if (src.isNotBlank()) toBase(src)?.let { img.attr("src", it) }
        }

        // The app already writes the chapter name above the text, so no title is added here.
        return content.html().takeIf { it.isNotBlank() }
    }

    /** Wraps loose text lines in <p> (left behind where an ad was removed) and drops junk lines. */
    private fun cleanContent(content: Element) {
        content.textNodes().filter { !it.isBlank }.forEach { node: TextNode -> node.wrap("<p></p>") }

        content.select("p").forEach { p ->
            val text = p.text().trim()
            if (text.isEmpty() && p.select("img").isEmpty()) {
                p.remove()
            } else if (text.length < 200 && domainRegex.containsMatchIn(text)) {
                p.remove()
            } else if (creditRegex.matches(text)) {
                p.remove()
            }
        }

        // the chapter title is printed by the app, drop duplicated heading lines at the very top
        repeat(2) {
            val firstEl = content.children().firstOrNull() ?: return
            val t = firstEl.text().trim()
            if ((firstEl.tagName().startsWith("h") || firstEl.tagName() == "p") &&
                leadingChapterRegex.matches(t)
            ) firstEl.remove() else return
        }
    }

    // ---- reviews -------------------------------------------------------------------------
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

    // ---- json models ---------------------------------------------------------------------
    @JsonIgnoreProperties(ignoreUnknown = true)
    data class Root(
        @JsonProperty("chapters") val chapters: List<Chapter> = emptyList(),
        @JsonProperty("limit") val limit: Long? = null,
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class Chapter(
        @JsonProperty("title") val title: String? = null,
        @JsonProperty("link") val link: String? = null,
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class RanobesCommentsResponse(
        @JsonProperty("comments") val comments: String? = null
    )
}
