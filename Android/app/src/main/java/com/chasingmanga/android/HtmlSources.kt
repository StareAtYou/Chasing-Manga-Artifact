package com.chasingmanga.android

import com.chasingmanga.android.SourceParsing.objects
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element

internal class HtmlSources(private val engine: SourceEngine) {
    private data class DirectoryKey(val source: MangaSource, val work: String)

    private data class VerifiedDirectory(val chapters: List<MangaChapter>, val expires: Long)

    private class DirectoryEntry {
        val mutex = Mutex()
        @Volatile var verified: VerifiedDirectory? = null
    }

    private val directories = LinkedHashMap<DirectoryKey, DirectoryEntry>(32, 0.75f, true)

    private fun directoryEntry(source: MangaSource, work: MangaWork): DirectoryEntry =
        synchronized(directories) {
            val entry = directories.getOrPut(DirectoryKey(source, work.key)) { DirectoryEntry() }
            while (directories.size > 32) directories.remove(directories.keys.first())
            entry
        }

    private suspend fun mccmsDirectory(
        source: MangaSource,
        work: MangaWork,
        chapter: MangaChapter,
    ): List<MangaChapter> {
        val entry = directoryEntry(source, work)
        return entry.mutex.withLock {
            val cached = entry.verified
            if (
                cached != null &&
                    cached.expires > System.nanoTime() &&
                    cached.chapters.any { it.url == chapter.url }
            )
                cached.chapters
            else chapters(source, work)
        }
    }

    private suspend fun doc(
        source: MangaSource,
        url: String,
        form: Map<String, String>? = null,
    ): Document {
        try {
            return SourceParsing.document(engine.text(source, url, form = form), url)
        } catch (error: IllegalStateException) {
            val guaziReader =
                source.kind == "guazi-html" &&
                    path(url) == "/chapter.php" &&
                    error.message.orEmpty().contains("403")
            val verifiedCmsSearch =
                source.kind in setOf("duokan-cms", "fengche-cms") &&
                    path(url) == "/search" &&
                    error.message.orEmpty().contains("浏览器验证")
            if (!guaziReader && !verifiedCmsSearch) throw error
            return SourceParsing.document(engine.renderedReader(source, url), url)
        }
    }

    private fun path(url: String) = url.toHttpUrl().encodedPath

    private fun local(source: MangaSource, url: String) = SourceParsing.scope(url, source.baseUrl)

    private fun isWork(source: MangaSource, url: String): Boolean {
        if (!local(source, url)) return false
        val p = path(url)
        val u = url.toHttpUrl()
        return when (source.kind) {
            "manhuazhan-reader" -> Regex("^/comic/\\d+/?$").matches(p)
            "guazi-html" -> p == "/comic.php" && u.queryParameter("id")?.toLongOrNull() != null
            "dm5-reader" -> p.startsWith("/manhua-") && p.trim('/').count { it == '/' } == 0
            "mangabz-reader" -> Regex("^/\\d+bz/?$").matches(p)
            "baozimh-org-reader" -> Regex("^/manga/[^/]+/?$").matches(p)
            "duokan-cms" ->
                Regex("^/manhua/[A-Za-z0-9_-]+/?$").matches(p) &&
                    u.query == null &&
                    u.fragment == null
            "fengche-cms" ->
                Regex("^/comic/[A-Za-z0-9_-]+/?$").matches(p) &&
                    u.query == null &&
                    u.fragment == null
            "77-mccms",
            "haokan-mccms" ->
                Regex("^/comic${separator(source)}[A-Za-z0-9_-]+\\.html$").matches(p) &&
                    u.query == null &&
                    u.fragment == null
            "comicfury-reader" -> profileSlug(url) != null
            "html-declared-v1" -> true
            else -> false
        }
    }

    private fun separator(s: MangaSource) = if (s.kind == "77-mccms") "-" else "_"

    private fun profileSlug(url: String): String? {
        val u = url.toHttpUrl()
        val value = u.queryParameter("url") ?: return null
        return value.takeIf {
            u.encodedPath == "/comicprofile.php" &&
                u.querySize == 1 &&
                u.fragment == null &&
                Regex("^[A-Za-z0-9_-]+$").matches(it)
        }
    }

    suspend fun browse(source: MangaSource): List<MangaWork> =
        if (source.kind == "qwantz-reader") listOf(details(source, source.baseUrl))
        else
            listing(
                source,
                if (source.kind == "comicfury-reader") engine.endpoint(source.baseUrl, "search.php")
                else source.baseUrl,
            )

    suspend fun search(source: MangaSource, query: String): List<MangaWork> {
        if (source.kind == "qwantz-reader") {
            val q = query.lowercase()
            return if (
                listOf("dinosaur comics", "恐龙漫画", "qwantz", "ryan north").any {
                    it.contains(q) || q.contains(it)
                }
            )
                browse(source)
            else emptyList()
        }
        val (path, key) =
            when (source.kind) {
                "guazi-html" -> "category.php" to "keyword"
                "dm5-reader",
                "mangabz-reader" -> "search/" to "title"
                "baozimh-org-reader" -> "s" to "q"
                "duokan-cms" -> "search" to "q"
                "comicfury-reader" -> "search.php" to "combinedquery"
                "html-declared-v1" -> error("此声明式来源未配置搜索接口")
                else -> "search" to "key"
            }
        val url =
            engine.endpoint(
                source.baseUrl,
                path,
                listOf(key to query) +
                    (if (source.kind == "dm5-reader") listOf("language" to "1")
                    else if (source.kind == "comicfury-reader") listOf("vr" to "1")
                    else emptyList()),
            )
        return if (source.kind == "manhuazhan-reader")
            listingDoc(
                source,
                engine.endpoint(source.baseUrl, "search"),
                doc(source, engine.endpoint(source.baseUrl, "search"), mapOf("key" to query)),
            )
        else listing(source, url)
    }

    suspend fun listing(source: MangaSource, url: String): List<MangaWork> =
        listingResult(source, url).works

    suspend fun listingResult(source: MangaSource, url: String): CatalogPageResult {
        val document = doc(source, url)
        return CatalogPageResult(
            listingDoc(source, url, document),
            SourceParsing.catalogNext(document, url, source),
        )
    }

    private fun listingDoc(source: MangaSource, url: String, document: Document): List<MangaWork> {
        if (source.kind == "comicfury-reader")
            require(document.selectFirst(".webcomic-results") != null) { "ComicFury 搜索结构不匹配" }
        val selector =
            when (source.kind) {
                "html-declared-v1" -> "a[data-work-id]"
                "comicfury-reader" -> ".webcomic-result-title a[href]"
                else -> "a[href]"
            }
        val seen = mutableSetOf<String>()
        val result = mutableListOf<MangaWork>()
        for (link in document.select(selector)) {
            var target = SourceParsing.resolve(link.attr("href"), url) ?: continue
            if (!isWork(source, target)) continue
            if (
                source.kind == "dm5-reader" &&
                    link.attr("title").isBlank() &&
                    link.selectFirst("img") == null &&
                    link.parents().none {
                        it.hasClass("mh-item") || it.hasClass("banner_detail_form")
                    }
            )
                continue
            if (source.kind == "mangabz-reader")
                target =
                    target
                        .toHttpUrl()
                        .newBuilder()
                        .encodedPath(path(target).trimEnd('/') + "/")
                        .query(null)
                        .fragment(null)
                        .build()
                        .toString()
            val title = SourceParsing.title(link)
            if (title.isBlank() || !seen.add(target)) continue
            var cover = ""
            var container: Element? = link
            for (i in 0..4) {
                val c = container ?: break
                cover =
                    SourceParsing.image(c.selectFirst("img,.comic-cover,.img-wrapper"), url)
                        .ifEmpty { SourceParsing.resolve(c.attr("data-background"), url).orEmpty() }
                if (cover.isEmpty()) {
                    val style = c.selectFirst(".mh-cover")?.attr("style").orEmpty()
                    cover =
                        SourceParsing.match("url\\(\\s*['\"]?([^'\")]+)", style)
                            ?.let { SourceParsing.resolve(it, url) }
                            .orEmpty()
                }
                if (cover.isNotEmpty() || c.tagName() in listOf("body", "html")) break
                container = c.parent()
            }
            result += MangaWork(source.id, target, title, secureCover(source, cover))
        }
        if (source.kind == "77-mccms" && result.isEmpty()) {
            require(
                document.selectFirst(
                    ".comic-list,.comic-item,.comic-meta-info,.search-result,.search-empty"
                ) != null
            ) {
                "77漫画页面与漫画站结构不匹配，原域名可能已变更"
            }
        }
        return result
    }

    private fun secureCover(source: MangaSource, url: String): String {
        if (url.isEmpty()) return url
        val p = url.toHttpUrl()
        return if (p.scheme == "http" && p.host == source.baseUrl.toHttpUrl().host)
            p.newBuilder().scheme("https").build().toString()
        else url
    }

    suspend fun details(source: MangaSource, url: String): MangaWork {
        if (source.kind == "qwantz-reader") return qwantzDetails(source, url)
        require(isWork(source, url)) { "无效作品地址" }
        val d = doc(source, url)
        val titleSelector =
            when (source.kind) {
                "manhuazhan-reader" -> "h1"
                "guazi-html" -> "#cinema-title,.mobile-comic-title"
                "dm5-reader" -> ".banner_detail_form .info > .title"
                "mangabz-reader" -> ".detail-info-title"
                "baozimh-org-reader" -> "h1"
                "duokan-cms" -> ".comic-detail h1.title > span:not(.score)"
                "fengche-cms" -> ".vod-info .info h1 a"
                "77-mccms",
                "haokan-mccms" -> ".comic-meta-info h1"
                "comicfury-reader" -> ".profileinfobox .username-and-title .authorname"
                else -> "[data-manga-title],.manga-title"
            }
        val element = d.selectFirst(titleSelector) ?: error("缺少作品标题，来源结构可能已变化")
        val title =
            (if (source.kind in listOf("dm5-reader", "baozimh-org-reader")) element.ownText()
                else element.text())
                .trim()
                .removeSurrounding("《", "》")
        require(title.isNotEmpty()) { "作品标题为空" }
        when (source.kind) {
            "mangabz-reader" ->
                require(d.selectFirst("#chapterlistload") != null) { "MangaBZ 详情结构不匹配" }
            "baozimh-org-reader" ->
                require(d.selectFirst("#mangachapters[data-mid]") != null) { "包子漫画详情结构不匹配" }
            "comicfury-reader" -> {
                val slug = profileSlug(url)!!
                require(
                    d.select(".profileinfobox a[href]").any {
                        SourceParsing.resolve(it.attr("href"), url)?.let { target ->
                            local(source, target) &&
                                path(target) == "/read/$slug/archive" &&
                                target.toHttpUrl().query == null
                        } == true
                    }
                ) {
                    "ComicFury 作品资料不匹配"
                }
            }
        }
        val coverSelector =
            when (source.kind) {
                "manhuazhan-reader" -> ".d-vod-pic img"
                "guazi-html" -> ".mobile-comic-cover,.cinema-cover"
                "dm5-reader" -> ".banner_detail_form .cover img"
                "mangabz-reader" -> ".detail-info-cover"
                "baozimh-org-reader" -> "meta[property=og:image]"
                "duokan-cms" -> ".comic-cover-box .comic-cover,.comic-cover-box img"
                "fengche-cms" -> ".vod-info .img-wrapper,.vod-info img"
                "77-mccms",
                "haokan-mccms" -> ".comic-cover-large img"
                "comicfury-reader" -> ".profileinfobox .profile-avatar img"
                else -> "[data-manga-cover]"
            }
        val authorSelector =
            when (source.kind) {
                "manhuazhan-reader" -> ".d-vod-type p:contains(作者)"
                "guazi-html" -> ".cinema-strip a[href*=author.php]"
                "mangabz-reader" -> ".detail-info-tip a[href*='f=2']"
                "baozimh-org-reader" -> "a[href^='/manga-author/']"
                "duokan-cms",
                "fengche-cms" -> "p span:matches(^作者[：:]),.data:matches(^作者[：:])"
                "77-mccms",
                "haokan-mccms" -> ".comic-stats span:matches(^作者[：:])"
                "comicfury-reader" -> ".profilecategory a.authorname"
                else -> "[data-manga-author]"
            }
        val summarySelector =
            when (source.kind) {
                "manhuazhan-reader" -> ".d-des"
                "guazi-html" -> ".mobile-comic-desc"
                "mangabz-reader" -> ".detail-info-content"
                "baozimh-org-reader" -> "meta[name=description]"
                "duokan-cms",
                "fengche-cms" -> ".desc"
                "77-mccms",
                "haokan-mccms" -> ".comic-description p"
                "comicfury-reader" ->
                    ".profilecategory:has(.pchead:contains(Webcomic Description)) .pccontent"
                else -> "[data-manga-summary]"
            }
        d.select(".description-tags").remove()
        val summaryElement = d.selectFirst(summarySelector)
        val summary =
            if (source.kind == "baozimh-org-reader") summaryElement?.attr("content").orEmpty()
            else summaryElement?.text().orEmpty().removePrefix("简介：").removePrefix("简介:")
        return MangaWork(
            source.id,
            url,
            title,
            secureCover(source, SourceParsing.image(d.selectFirst(coverSelector), url)),
            d.select(authorSelector).joinToString(" / ") {
                it.text().removePrefix("作者：").removePrefix("作者:").trim()
            },
            summary,
        )
    }

    suspend fun chapters(source: MangaSource, work: MangaWork): List<MangaChapter> {
        if (source.kind == "qwantz-reader") return qwantzChapters(source, work)
        if (source.kind == "comicfury-reader") return furyChapters(source, work)
        val d = doc(source, work.url)
        if (source.kind == "baozimh-org-reader") return baoziChapters(source, work, d)
        val selector =
            when (source.kind) {
                "manhuazhan-reader" -> "a[href*='/chapter/']"
                "guazi-html" -> "[data-chapter-list] a[href*='chapter.php?id=']"
                "dm5-reader" ->
                    "#chapterlistload a,#chapter-list-1 a,.chapter-list a,#detail-list-select-1 a,.view-comment-sub a[href^='/m']"
                "mangabz-reader" -> "#chapterlistload a[href]"
                "duokan-cms" -> ".chapter-list a[href]"
                "fengche-cms" -> ".ewave-playlist-content a[href]"
                "77-mccms",
                "haokan-mccms" -> ".chapter-list a[href]"
                else -> "a[data-chapter-id]"
            }
        val numeric =
            if (source.kind.endsWith("-mccms"))
                d.selectFirst(".j-user-collect[data-id]")?.attr("data-id")?.takeIf {
                    Regex("^[0-9]+$").matches(it)
                } ?: error("缺少可信的作品编号")
            else ""
        val seen = mutableSetOf<String>()
        var links = d.select(selector).toList()
        // DM5's thumbnail directory is oldest first; its compact directory is newest first.
        val ascendingDm5 =
            source.kind == "dm5-reader" &&
                d.selectFirst("#detail-list-select-1.view-detail-list") != null
        if (source.kind in listOf("guazi-html", "dm5-reader", "mangabz-reader") && !ascendingDm5)
            links = links.reversed()
        val result = mutableListOf<MangaChapter>()
        for (link in links) {
            val url = SourceParsing.resolve(link.attr("href"), work.url) ?: continue
            if (!local(source, url) || link.text().isBlank() || !seen.add(url)) continue
            val p = path(url)
            val valid =
                when (source.kind) {
                    "dm5-reader",
                    "mangabz-reader" -> Regex("^/m\\d+/?$").matches(p)
                    "duokan-cms" ->
                        Regex("^${Regex.escape(path(work.url).trimEnd('/'))}/[0-9]+\\.html$")
                            .matches(p)
                    "fengche-cms" -> Regex("^/chapter/[A-Za-z0-9_-]+\\.html$").matches(p)
                    "77-mccms",
                    "haokan-mccms" ->
                        Regex(
                                "^/chapter${separator(source)}$numeric${separator(source)}[0-9]+\\.html$"
                            )
                            .matches(p)
                    else -> true
                }
            if (!valid) continue
            val access =
                if (link.hasClass("pay") || link.selectFirst(".vip,.pay,.detail-lock") != null)
                    "paid"
                else "available"
            val chapterTitle =
                if (source.kind == "dm5-reader")
                    link.selectFirst(".info > .title")?.ownText()?.trim()
                        ?: link.ownText().trim().ifEmpty { link.text() }
                else link.text()
            result += MangaChapter(work.key, url, chapterTitle, result.size, access)
        }
        if (source.kind.endsWith("-mccms") && result.isNotEmpty())
            directoryEntry(source, work).verified =
                VerifiedDirectory(result, System.nanoTime() + 120_000_000_000L)
        return result
    }

    suspend fun pages(source: MangaSource, chapter: MangaChapter): List<MangaPage> {
        when (source.kind) {
            "duokan-cms",
            "fengche-cms" -> {
                val workUrl = chapter.workKey.substringAfter('|')
                require(isWork(source, workUrl)) { "无效作品地址" }
                val p = path(chapter.url)
                require(
                    if (source.kind == "duokan-cms")
                        Regex("^${Regex.escape(path(workUrl).trimEnd('/'))}/[0-9]+\\.html$")
                            .matches(p)
                    else Regex("^/chapter/[A-Za-z0-9_-]+\\.html$").matches(p)
                ) {
                    "章节不属于当前作品"
                }
                return SourceParsing.cmsPages(source, chapter, doc(source, chapter.url).outerHtml())
            }
            "dm5-reader",
            "mangabz-reader" -> return dmPages(source, chapter)
            "qwantz-reader" -> return qwantzPages(source, chapter)
            "comicfury-reader" -> return furyPages(source, chapter)
            "baozimh-org-reader" -> {
                val workUrl = chapter.workKey.substringAfter('|')
                require(
                    path(chapter.url).startsWith(path(workUrl).trimEnd('/') + "/") &&
                        path(chapter.url).trim('/').split('/').size == 3
                ) {
                    "章节不属于当前作品"
                }
                val html = engine.renderedReader(source, chapter.url)
                return imagePages(
                    doc = SourceParsing.document(html, chapter.url),
                    selector = "#chapcontent img[data-src]",
                    url = chapter.url,
                )
            }
            "77-mccms",
            "haokan-mccms" -> {
                val workUrl = chapter.workKey.substringAfter('|')
                require(isWork(source, workUrl))
                val work = MangaWork(source.id, workUrl, "")
                require(
                    mccmsDirectory(source, work, chapter).any {
                        it.url == chapter.url && it.access == "available"
                    }
                ) {
                    "章节不属于当前作品或已受限"
                }
                return imagePages(
                    doc(source, chapter.url),
                    ".comic-content img.comic-image",
                    chapter.url,
                )
            }
        }
        val selector =
            when (source.kind) {
                "guazi-html" -> "img.reading-image"
                "manhuazhan-reader" -> "#ChapterContent img"
                else -> "[data-manga-reader] img"
            }
        val nextSelector =
            when (source.kind) {
                "guazi-html" -> "a[data-page-pagination]"
                "manhuazhan-reader" -> "a[data-chapter-page-next]"
                else -> "a[data-reader-next]"
            }
        val seen = mutableSetOf<String>()
        val visited = mutableSetOf<String>()
        val pages = mutableListOf<MangaPage>()
        var url: String? = chapter.url
        while (url != null) {
            currentCoroutineContext().ensureActive()
            val current = url
            require(visited.add(current)) { "正文分页重复" }
            require(visited.size <= 100) { "章节分页过多" }
            val d = doc(source, current)
            if (
                source.kind == "manhuazhan-reader" &&
                    Regex("\\bDATA\\s*=").containsMatchIn(d.outerHtml())
            ) {
                val values = org.json.JSONArray(engine.renderedReader(source, current))
                require(values.length() in 1..10000) { "浏览器未取得正文列表" }
                return (0 until values.length()).map { index ->
                    val image =
                        SourceParsing.resolve(values.getJSONObject(index).getString("url"), current)
                            ?: error("无效正文地址")
                    MangaPage(image, current)
                }
            }
            val parsed = imagePages(d, selector, current)
            parsed.forEach { page ->
                val identity =
                    page.url
                        .toHttpUrl()
                        .newBuilder()
                        .fragment(null)
                        .apply {
                            listOf("sign", "signature", "token", "expires", "expiry", "key")
                                .forEach(::removeAllQueryParameters)
                        }
                        .build()
                        .toString()
                if (seen.add(identity)) pages += page
            }
            url =
                d.selectFirst(nextSelector)?.attr("href")?.let {
                    SourceParsing.resolve(it, current)
                }
            url?.let { SourceParsing.requireScope(it, source) }
        }
        return pages
    }

    private fun imagePages(doc: Document, selector: String, url: String): List<MangaPage> {
        val images = doc.select(selector)
        require(images.isNotEmpty()) { "缺少正文区域；原站可能需要验证或阅读格式已变化" }
        val pages =
            images
                .map { image ->
                    val value = SourceParsing.image(image, url)
                    require(value.isNotEmpty()) { "正文包含无效图片地址" }
                    MangaPage(value, url)
                }
                .filterNot { page ->
                    listOf("loading", "placeholder", "advert", "banner").any {
                        page.url.toHttpUrl().pathSegments.last().lowercase().contains(it)
                    }
                }
        require(pages.isNotEmpty()) { "没有有效正文图片" }
        return pages
    }

    private suspend fun dmPages(source: MangaSource, chapter: MangaChapter): List<MangaPage> {
        require(Regex("^/m\\d+/?$").matches(path(chapter.url))) { "无效章节地址" }
        val bz = source.kind == "mangabz-reader"
        val prefix = if (bz) "MANGABZ" else "DM5"
        val d = doc(source, chapter.url)
        val html = d.outerHtml()
        require(
            d.selectFirst(".view-pay") == null &&
                !Regex("DM5_IS_PAY\\s*=\\s*(1|true)").containsMatchIn(html) &&
                SourceParsing.variable("isVip", html)?.lowercase() != "true"
        ) {
            "付费或受限章节，请在原站阅读"
        }
        val count =
            SourceParsing.match("${prefix}_IMAGE_COUNT\\s*=\\s*(\\d+)", html)?.toIntOrNull()
                ?: error("缺少公开阅读上下文")
        require(count in 1..1000)
        val cid = SourceParsing.match("${prefix}_CID\\s*=\\s*(\\d+)", html) ?: error("缺少章节编号")
        val mid = SourceParsing.match("${prefix}_MID\\s*=\\s*(\\d+)", html) ?: error("缺少作品编号")
        require(path(chapter.url).trim('/') == "m$cid") { "阅读数据与当前章节不一致" }
        if (bz) require(path(chapter.workKey.substringAfter('|')) == "/${mid}bz/") { "阅读数据不属于当前作品" }
        val params =
            mutableListOf(
                "cid" to cid,
                "key" to (d.selectFirst("#dm5_key")?.attr("value").orEmpty()),
                "_cid" to cid,
                "_mid" to mid,
                "_dt" to
                    (SourceParsing.variable("${prefix}_VIEWSIGN_DT", html) ?: error("缺少阅读签名日期")),
                "_sign" to (SourceParsing.variable("${prefix}_VIEWSIGN", html) ?: error("缺少公开阅读签名")),
            )
        if (!bz) params += listOf("language" to "1", "gtk" to "6")
        val pages = mutableListOf<MangaPage>()
        var page = 1
        while (page <= count) {
            currentCoroutineContext().ensureActive()
            val url =
                engine.endpoint(
                    chapter.url.trimEnd('/') + "/",
                    if (bz) "chapterimage.ashx" else "chapterfun.ashx",
                    params + listOf("page" to page.toString()),
                )
            val body =
                String(
                    engine.request(
                        source,
                        url,
                        chapter.url,
                        mapOf("X-Requested-With" to "XMLHttpRequest"),
                    ),
                    Charsets.UTF_8,
                )
            val urls = SourceParsing.dm5Urls(body, chapter.url)
            pages += MangaPage(urls.first(), chapter.url)
            page++
            if (bz && page <= count && urls.size > 1) {
                pages += MangaPage(urls[1], chapter.url)
                page++
            }
        }
        return pages
    }

    private suspend fun baoziChapters(
        source: MangaSource,
        work: MangaWork,
        d: Document,
    ): List<MangaChapter> {
        val mid =
            d.selectFirst("#mangachapters[data-mid]")?.attr("data-mid")?.takeIf {
                it.toLongOrNull() != null
            } ?: error("包子漫画缺少目录标识")
        val payload =
            engine.api(
                source,
                engine.endpoint(
                    "https://v2.apikk.top/",
                    "api/manga/get",
                    listOf("mid" to mid, "mode" to "all"),
                ),
                "v2.apikk.top",
                work.url,
                mapOf("Origin" to "https://baozimh.org"),
            )
        val data = payload.getJSONObject("data")
        require(
            payload.getBoolean("status") &&
                data.getString("id") == mid &&
                data.getString("slug") == path(work.url).trim('/').substringAfterLast('/')
        ) {
            "包子漫画目录与作品不匹配"
        }
        val seen = mutableSetOf<String>()
        return data
            .getJSONArray("chapters")
            .objects()
            .sortedBy { it.getJSONObject("attributes").getDouble("order") }
            .mapNotNull { item ->
                val a = item.getJSONObject("attributes")
                val slug = a.getString("slug")
                val title = a.getString("title")
                if (
                    title.isEmpty() ||
                        slug.isEmpty() ||
                        slug.contains('/') ||
                        slug.contains("..") ||
                        !seen.add(item.getString("id"))
                )
                    null
                else
                    MangaChapter(
                        work.key,
                        engine.endpoint(work.url.trimEnd('/') + "/", slug),
                        title,
                        seen.size - 1,
                    )
            }
    }

    suspend fun catalog(source: MangaSource): MangaCatalog {
        if (source.kind in listOf("xkcd-json", "qwantz-reader", "json-declared-v1"))
            return MangaCatalog(
                emptyList(),
                listOf(MangaSection("来源浏览", engine.browse(source), source.baseUrl)),
            )
        val url =
            if (source.kind == "comicfury-reader") engine.endpoint(source.baseUrl, "search.php")
            else source.baseUrl
        val document = doc(source, url)
        val genres = mutableListOf<MangaGenre>()
        val sections = mutableListOf<MangaSection>()
        val seen = mutableSetOf<String>()
        fun collect(d: Document, base: String) {
            for (link in d.select("a[href]")) {
                val target = SourceParsing.resolve(link.attr("href"), base) ?: continue
                val title = link.text().trim()
                if (
                    !local(source, target) ||
                        title.isBlank() ||
                        title.length > 20 ||
                        isWork(source, target) ||
                        !seen.add(target)
                )
                    continue
                val p = path(target)
                if (
                    Regex("(?i)(category|fenlei|genre|tag|list|sort|type|search\\.php)")
                        .containsMatchIn(p) &&
                        !Regex("^(?:第\\s*\\d+\\s*[话章回]|\\d+\\s*[.、])").containsMatchIn(title)
                )
                    genres += MangaGenre(title, target)
            }
        }
        collect(document, url)
        val taxonomy =
            when (source.kind) {
                "guazi-html" -> "category.php"
                "duokan-cms" -> "fenlei/area/guoman"
                "fengche-cms" -> "category/list/1"
                else -> null
            }
        taxonomy?.let {
            val target = engine.endpoint(source.baseUrl, it)
            collect(doc(source, target), target)
        }
        for (block in
            document.select(
                "section,.index-manga-list,.manga-list,.comic-list,.module,.index-list"
            )) {
            val heading = block.selectFirst("h2,h3,.title,.module-title")?.text().orEmpty()
            if (heading.isBlank() || heading.length > 30) continue
            val works = listingDoc(source, url, org.jsoup.Jsoup.parse(block.outerHtml(), url))
            if (works.isNotEmpty() && sections.none { it.title == heading })
                sections += MangaSection(heading, works, url)
        }
        if (sections.isEmpty())
            sections += MangaSection("来源推荐", listingDoc(source, url, document), url)
        return MangaCatalog(genres.distinctBy { it.url }, sections)
    }

    private fun qwantzNumber(source: MangaSource, url: String): String? {
        if (!local(source, url)) return null
        val u = url.toHttpUrl()
        val number = u.queryParameter("comic") ?: return null
        return number.takeIf {
            u.encodedPath == "/index.php" &&
                u.queryParameterValues("comic").size == 1 &&
                Regex("^[1-9][0-9]{0,8}$").matches(it)
        }
    }

    private fun qwantzCurrent(source: MangaSource, d: Document): Triple<String, String, String> {
        val permalink =
            d.selectFirst("meta[property=og:url]")?.attr("content")?.let {
                SourceParsing.resolve(it, source.baseUrl)
            } ?: error("恐龙漫画缺少当前期标识")
        val number = qwantzNumber(source, permalink) ?: error("恐龙漫画期号无效")
        val image =
            d.selectFirst("meta[property=og:image]")?.attr("content")?.let {
                SourceParsing.resolve(it, source.baseUrl)
            } ?: error("恐龙漫画缺少正文图片")
        require(
            local(source, image) &&
                path(image).startsWith("/comics/") &&
                path(image) != "/comics/" &&
                d.select("img.comic").any {
                    SourceParsing.resolve(it.attr("src"), source.baseUrl) == image
                }
        ) {
            "恐龙漫画正文与元数据不匹配"
        }
        return Triple(
            number,
            image,
            d.selectFirst("meta[property=og:description]")?.attr("content").orEmpty(),
        )
    }

    private suspend fun qwantzDetails(source: MangaSource, url: String): MangaWork {
        require(url.toHttpUrl().encodedPath == "/" && url.toHttpUrl().query == null)
        val (_, image, description) = qwantzCurrent(source, doc(source, url))
        return MangaWork(
            source.id,
            source.baseUrl,
            "Dinosaur Comics（恐龙漫画）",
            image,
            "Ryan North",
            "Ryan North 创作的英文原创网络漫画。来源：Dinosaur Comics 官方网站。\n$description",
        )
    }

    private suspend fun qwantzChapters(source: MangaSource, work: MangaWork): List<MangaChapter> {
        require(work.url.toHttpUrl().encodedPath == "/" && work.url.toHttpUrl().query == null)
        val archive = engine.endpoint(source.baseUrl, "archive.php")
        val d = doc(source, archive)
        val seen = mutableSetOf<String>()
        val entries = mutableListOf<Pair<String, String>>()
        for (link in d.select("ul.archive li a[href]")) {
            var url = SourceParsing.resolve(link.attr("href"), source.baseUrl) ?: continue
            val p = url.toHttpUrl()
            if (p.scheme == "http" && p.host == source.baseUrl.toHttpUrl().host && p.port == 80)
                url = p.newBuilder().scheme("https").build().toString()
            val number = qwantzNumber(source, url) ?: continue
            if (seen.add(number))
                entries +=
                    engine.endpoint(source.baseUrl, "index.php", listOf("comic" to number)) to
                        "第${number}期${if(link.text().isNotBlank()) " · ${link.text()}" else ""}"
        }
        require(entries.isNotEmpty()) { "恐龙漫画目录结构不匹配" }
        return entries.reversed().mapIndexed { ordinal, pair ->
            MangaChapter(work.key, pair.first, pair.second, ordinal)
        }
    }

    private suspend fun qwantzPages(source: MangaSource, chapter: MangaChapter): List<MangaPage> {
        require(chapter.workKey.substringAfter('|') == source.baseUrl)
        val number = qwantzNumber(source, chapter.url) ?: error("无效恐龙漫画期号")
        val (actual, image, _) = qwantzCurrent(source, doc(source, chapter.url))
        require(actual == number) { "原站返回了其他期，当前期可能已移除" }
        return listOf(MangaPage(image, chapter.url))
    }

    private suspend fun furyChapters(source: MangaSource, work: MangaWork): List<MangaChapter> {
        val slug = profileSlug(work.url) ?: error("无效 ComicFury 作品地址")
        val archive = engine.endpoint(source.baseUrl, "read/$slug/archive")
        var page = 1
        var lastPage = 1
        val seen = mutableSetOf<String>()
        val result = mutableListOf<MangaChapter>()
        while (page <= lastPage) {
            currentCoroutineContext().ensureActive()
            require(page <= 1000) { "ComicFury 目录分页超出限制" }
            val url = if (page == 1) archive else "$archive/page/$page"
            val d = doc(source, url)
            require(d.selectFirst(".archive-comics") != null) { "ComicFury 目录结构不匹配" }
            val pagination = d.select("a.vfpage[href]")
            if (pagination.isNotEmpty() || page > 1)
                require(d.selectFirst(".vfpagecurrent")?.text()?.toIntOrNull() == page) {
                    "ComicFury 目录分页重复或不完整"
                }
            for (link in pagination) {
                val next = SourceParsing.resolve(link.attr("href"), url) ?: error("无效目录分页地址")
                require(
                    local(source, next) &&
                        next.toHttpUrl().query == null &&
                        next.toHttpUrl().fragment == null
                )
                val pageNum =
                    if (path(next) == "/read/$slug/archive") 1
                    else
                        SourceParsing.match(
                                "^/read/${Regex.escape(slug)}/archive/page/([1-9][0-9]*)$",
                                path(next),
                            )
                            ?.toIntOrNull() ?: error("无效目录分页地址")
                require(pageNum <= 1000)
                lastPage = maxOf(lastPage, pageNum)
            }
            val start = result.size
            for (link in d.select(".archive-comics a[href]")) {
                val target = SourceParsing.resolve(link.attr("href"), url) ?: continue
                if (
                    !local(source, target) ||
                        target.toHttpUrl().query != null ||
                        target.toHttpUrl().fragment != null
                )
                    continue
                val number =
                    SourceParsing.match(
                        "^/read/${Regex.escape(slug)}/comics/([1-9][0-9]*)$",
                        path(target),
                    ) ?: continue
                val title = link.selectFirst(".archive-comic-title")?.text().orEmpty()
                require(title.isNotEmpty() && seen.add(number)) { "ComicFury 目录章节重复或缺少标题" }
                result += MangaChapter(work.key, target, title, result.size)
            }
            require(result.size > start) { "ComicFury 目录页为空，无法确认完整目录" }
            page++
        }
        return result
    }

    private suspend fun furyPages(source: MangaSource, chapter: MangaChapter): List<MangaPage> {
        val slug = profileSlug(chapter.workKey.substringAfter('|')) ?: error("无效作品地址")
        val number =
            SourceParsing.match(
                "^/read/${Regex.escape(slug)}/comics/([1-9][0-9]*)$",
                path(chapter.url),
            ) ?: error("章节不属于当前作品")
        val d = doc(source, chapter.url)
        val comic = d.select(".is--comic-page[data-comicid='$number']")
        require(comic.size == 1) { "ComicFury 正文章节与请求不匹配" }
        require(comic.first()!!.selectFirst(".is--comic-content .is--unsupported-notice") == null) {
            "此章的媒体格式仅支持在原站阅读"
        }
        val images = comic.first()!!.select(".is--comic-content .is--image-segment img")
        require(images.isNotEmpty()) { "ComicFury 未返回正文图片" }
        return images.map { image ->
            val target = SourceParsing.resolve(image.attr("src"), chapter.url) ?: error("无效正文图片地址")
            require(
                SourceParsing.scope(target, "https://img.comicfury.com/comics/") &&
                    path(target) != "/comics/"
            ) {
                "ComicFury 正文图片地址无效"
            }
            MangaPage(target, chapter.url)
        }
    }
}
