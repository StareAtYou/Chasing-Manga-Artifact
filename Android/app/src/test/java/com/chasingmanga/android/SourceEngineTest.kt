package com.chasingmanga.android

import java.util.Base64
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

/** Adapter regression fixtures exercise real parsing and image verification, without live sites. */
class SourceEngineTest {
    private val png =
        Base64.getDecoder()
            .decode(
                "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVQIHWP4z8DwHwAFgAI/ScLbtAAAAABJRU5ErkJggg=="
            )

    private fun source(kind: String) =
        SourceEngine.builtinSources().firstOrNull { it.kind == kind }
            ?: MangaSource(
                "historical-$kind",
                kind,
                "https://" +
                    when (kind) {
                        "77-mccms" -> "www.77hh.net"
                        "manhuazhan-reader" -> "www.manhuazhan.com"
                        "fengche-cms" -> "www.fengchemh.com"
                        else -> error("Missing source $kind")
                    } +
                    "/",
                kind,
                custom = true,
            )

    private fun fixture(name: String) =
        javaClass.classLoader!!.getResourceAsStream("sources/$name")!!.bufferedReader().use {
            it.readText()
        }

    private fun engine(
        values: Map<String, String>,
        rendered: Map<String, String> = emptyMap(),
        requests: MutableList<SourceRequest> = mutableListOf(),
    ): SourceEngine =
        SourceEngine(
            SourceTransport { request ->
                requests += request
                if (request.image) png
                else
                    (values[request.url] ?: error("Unexpected request ${request.url}"))
                        .toByteArray()
            },
            SourceReaderRenderer { _, url -> rendered[url] ?: error("Unexpected render $url") },
        )

    private suspend fun assertReadable(
        engine: SourceEngine,
        s: MangaSource,
        workUrl: String,
        expectedTitle: String = "测试漫画",
    ): List<MangaChapter> {
        val browse = engine.browse(s)
        assertTrue("${s.kind} browse", browse.any { it.url == workUrl })
        val work = engine.details(s, workUrl)
        assertEquals(expectedTitle, work.title)
        val chapters = engine.chapters(s, work)
        assertTrue(chapters.isNotEmpty())
        assertEquals((0 until chapters.size).toList(), chapters.map { it.ordinal })
        val pages = engine.pages(s, chapters.first())
        assertTrue(pages.isNotEmpty())
        assertArrayEquals(png, engine.imageBytes(s, pages.first()))
        return chapters
    }

    @Test
    fun retiredDefaultRegistryRemainsAvailableOnlyForExplicitCustomRecords() =
        runBlocking<Unit> {
            val retired = SourceEngine.adapterSources().first { it.kind == "manhuazhan-reader" }
            assertFalse(SourceEngine.builtinSources().any { it.kind == retired.kind })
            val work = retired.baseUrl + "comic/8/"
            val chapter = retired.baseUrl + "chapter/8-10.html"
            val values =
                mapOf(
                    retired.baseUrl to "<a href='$work' title='测试漫画'></a>",
                    work to "<h1>测试漫画</h1><a href='$chapter'>第1话</a>",
                    chapter to
                        "<div id='ChapterContent'><img src='https://images.test/1.png'></div>",
                )
            val e = engine(values)
            assertThrows(IllegalStateException::class.java) { runBlocking { e.browse(retired) } }
            val custom = retired.copy(id = "user-custom", custom = true)
            assertEquals(1, e.browse(custom).size)
            assertEquals("manhuazhan-reader", e.detect(custom.copy(kind = "unknown"), work))
            assertThrows(IllegalArgumentException::class.java) {
                runBlocking { e.browse(custom.copy(baseUrl = "https://unrelated.test/")) }
            }
        }

    @Test
    fun guaziParsesRealSelectorsReversesDirectoryAndCollectsReaderPagination() =
        runBlocking<Unit> {
            val s = source("guazi-html")
            val work = s.baseUrl + "comic.php?id=8"
            val first = s.baseUrl + "chapter.php?id=10"
            val last = s.baseUrl + "chapter.php?id=11"
            val second = s.baseUrl + "chapter.php?id=10&page=2"
            val home = "<a href='$work'><h3>测试漫画</h3><img src='https://images.test/cover.png'></a>"
            val detail =
                "<h1 id='cinema-title'>测试漫画</h1><img class='cinema-cover' src='https://images.test/cover.png'><div data-chapter-list><a href='$last'>第2话</a><a href='$first'>第1话</a></div>"
            val e =
                engine(
                    mapOf(
                        s.baseUrl to home,
                        work to detail,
                        first to
                            "<img class='reading-image' src='https://images.test/1.png'><a data-page-pagination href='$second'>next</a>",
                        second to "<img class='reading-image' src='https://images.test/2.png'>",
                        last to "<img class='reading-image' src='https://images.test/3.png'>",
                        s.baseUrl + "category.php?keyword=%E6%B5%8B%E8%AF%95" to home,
                    )
                )
            assertEquals(listOf(first, last), assertReadable(e, s, work).map { it.url })
            assertEquals(2, e.pages(s, MangaChapter("${s.id}|$work", first, "", 0)).size)
            assertEquals(1, e.search(s, "测试").size)
        }

    @Test
    fun dm5AndMangabzUseTheirPublicSignedPageEndpoints() =
        runBlocking<Unit> {
            for (kind in listOf("dm5-reader", "mangabz-reader")) {
                val s = source(kind)
                val bz = kind == "mangabz-reader"
                val work = s.baseUrl + (if (bz) "8bz/" else "manhua-test/")
                val chapter = s.baseUrl + "m10/"
                val home =
                    "<a href='$work' title='测试漫画'><img src='https://images.test/cover.png'></a>"
                val detail =
                    if (bz)
                        "<h1 class='detail-info-title'>测试漫画</h1><div id='chapterlistload'><a href='$chapter'>第1话</a></div>"
                    else
                        "<div class='banner_detail_form'><div class='info'><p class='title'>测试漫画</p></div></div><div id='chapterlistload'><a href='$chapter'>第1话</a></div>"
                val prefix = if (bz) "MANGABZ" else "DM5"
                val reader =
                    "<script>var ${prefix}_IMAGE_COUNT=1;var ${prefix}_CID=10;var ${prefix}_MID=8;var ${prefix}_VIEWSIGN_DT='date';var ${prefix}_VIEWSIGN='signature';</script>"
                val params =
                    "cid=10&key=&_cid=10&_mid=8&_dt=date&_sign=signature" +
                        (if (bz) "" else "&language=1&gtk=6") +
                        "&page=1"
                val endpoint =
                    chapter + (if (bz) "chapterimage.ashx?" else "chapterfun.ashx?") + params
                val e =
                    engine(
                        mapOf(
                            s.baseUrl to home,
                            work to detail,
                            chapter to reader,
                            endpoint to
                                "function dm5imagefun(){var pix='https://images.test/';var pvalue=['1.png'];pvalue[i]=pix+pvalue[i]+'?sign=now';return pvalue}",
                        )
                    )
                assertReadable(e, s, work)
            }
        }

    @Test
    fun dm5ThumbnailDirectoryKeepsAscendingOrderAndMarksLockedChapters() =
        runBlocking<Unit> {
            val s = source("dm5-reader")
            val work = MangaWork(s.id, s.baseUrl + "manhua-yidengjiading/", "一等家丁")
            val detail =
                """
            <div id='chapterlistload'><ul id='detail-list-select-1' class='view-detail-list'>
            <li><a href='/m1176377/'><div class='info'><p class='title'>第1回 <span>（54P）</span></p><p class='tip'>2021-08-23</p></div></a></li>
            <li><a href='/m1415454/'><div class='info'><p class='title'>第390回 <span>（25P）</span></p><p class='tip'>2023-06-10</p><span class='detail-lock'></span></div></a></li>
            </ul></div>
        """
                    .trimIndent()
            val chapters = engine(mapOf(work.url to detail)).chapters(s, work)
            assertEquals(listOf("第1回", "第390回"), chapters.map { it.title })
            assertEquals(listOf("available", "paid"), chapters.map { it.access })
            assertEquals(s.baseUrl + "m1176377/", chapters.first().url)
        }

    @Test
    fun dm5CompactDirectoryRemainsOldestFirstAndPaywallStopsBeforeImageRequests() =
        runBlocking<Unit> {
            val s = source("dm5-reader")
            val work = MangaWork(s.id, s.baseUrl + "manhua-test/", "测试漫画")
            val first = s.baseUrl + "m195802/"
            val last = s.baseUrl + "m201078/"
            val requests = mutableListOf<SourceRequest>()
            val e =
                engine(
                    mapOf(
                        work.url to
                            "<ul id='detail-list-select-1' class='view-win-list'><li><a href='$last'>第4话 <span>（29P）</span></a></li><li><a href='$first'>第1话 <span>（39P）</span></a></li></ul>",
                        last to "<div class='view-pay'><p>购买此章节</p></div>",
                    ),
                    requests = requests,
                )
            val chapters = e.chapters(s, work)
            assertEquals(listOf("第1话", "第4话"), chapters.map { it.title })
            val error = runCatching { e.pages(s, chapters.last()) }.exceptionOrNull()
            assertTrue(error?.message.orEmpty().contains("付费或受限章节"))
            assertEquals(listOf(work.url, last), requests.map { it.url })
        }

    @Test
    fun manhuazhanUsesFormSearchAndBoundedDeclaredReaderMetadata() =
        runBlocking<Unit> {
            val s = source("manhuazhan-reader")
            val work = s.baseUrl + "comic/8/"
            val chapter = s.baseUrl + "chapter/8-10.html"
            val requests = mutableListOf<SourceRequest>()
            val home = "<a href='$work' title='测试漫画'><img src='https://images.test/cover.png'></a>"
            val detail = "<h1>测试漫画</h1><a href='$chapter'>第1话</a>"
            val reader =
                "<script>var DATA='known-site-data';</script><div id='ChapterContent'></div>"
            val e =
                engine(
                    mapOf(
                        s.baseUrl to home,
                        work to detail,
                        chapter to reader,
                        s.baseUrl + "search" to home,
                    ),
                    mapOf(chapter to "[{\"url\":\"https://images.test/1.png\"}]"),
                    requests,
                )
            assertReadable(e, s, work)
            assertEquals(1, e.search(s, "测试 &+").size)
            assertEquals(mapOf("key" to "测试 &+"), requests.last().form)
        }

    @Test
    fun baoziValidatesPublicApiOwnershipAndUsesRenderedReaderDom() =
        runBlocking<Unit> {
            val s = source("baozimh-org-reader")
            val work = s.baseUrl + "manga/hero"
            val chapter = "$work/first"
            val home = "<a href='$work'><h3>测试漫画</h3><img src='https://images.test/cover.png'></a>"
            val detail = "<h1>测试漫画</h1><div id='mangachapters' data-mid='8'></div>"
            val api =
                """{"status":true,"data":{"id":"8","slug":"hero","chapters":[{"id":"10","attributes":{"title":"第1话","slug":"first","order":1}}]}}"""
            val e =
                engine(
                    mapOf(
                        s.baseUrl to home,
                        work to detail,
                        "https://v2.apikk.top/api/manga/get?mid=8&mode=all" to api,
                    ),
                    mapOf(
                        chapter to
                            "<div id='chapcontent'><img data-src='https://images.test/1.png'></div>"
                    ),
                )
            assertReadable(e, s, work)
            val wrong =
                engine(
                    mapOf(
                        work to detail,
                        "https://v2.apikk.top/api/manga/get?mid=8&mode=all" to
                            api.replace("\"hero\"", "\"other\""),
                    )
                )
            assertThrows(Exception::class.java) {
                runBlocking { wrong.chapters(s, MangaWork(s.id, work, "测试漫画")) }
            }
        }

    @Test
    fun bothCmsAdaptersRetainMetadataCoversAndCompleteDirectory() =
        runBlocking<Unit> {
            for (fengche in listOf(false, true)) {
                val s = source(if (fengche) "fengche-cms" else "duokan-cms")
                val work = s.baseUrl + (if (fengche) "comic/hero" else "manhua/hero")
                val chapter =
                    s.baseUrl + (if (fengche) "chapter/one.html" else "manhua/hero/1.html")
                val home =
                    if (fengche)
                        "<a href='$work' title='测试漫画'><div class='img-wrapper' data-original='http://www.fengchemh.com/cover.png'></div></a>"
                    else
                        "<div><div class='comic-cover' data-original='https://images.test/cover.png'></div><a href='$work' title='测试漫画'>测试漫画</a></div>"
                val detail =
                    if (fengche)
                        "<div class='vod-info'><div class='img-wrapper' data-original='https://images.test/cover.png'></div><div class='info'><h1><a>测试漫画</a></h1><p><span>作者：测试作者</span></p><div class='desc'>测试简介</div></div></div><div class='ewave-playlist-content'><a href='$chapter'>第1话</a></div>"
                    else
                        "<div class='comic-detail'><h1 class='title'><span>测试漫画</span><span class='score'>9.9</span></h1><p><span>作者：测试作者</span></p><p class='desc'>简介：测试简介</p></div><ul class='chapter-list'><a href='$chapter'>第1话</a></ul>"
                val e =
                    engine(
                        mapOf(
                            s.baseUrl to home,
                            work to detail,
                            chapter to
                                fixture(
                                    if (fengche) "fengche-cms-reader.html"
                                    else "duokan-cms-reader.html"
                                ),
                        )
                    )
                assertReadable(e, s, work)
                val parsed = e.details(s, work)
                assertEquals("测试作者", parsed.author)
                assertEquals("测试简介", parsed.summary)
                assertTrue(e.browse(s).first().cover.startsWith("https://"))
            }
        }

    @Test
    fun haokanReusesVerifiedDirectoryButRefreshesForNewChapters() =
        runBlocking<Unit> {
            val s = source("haokan-mccms")
            val work = MangaWork(s.id, s.baseUrl + "comic_hero.html", "测试漫画")
            fun chapter(index: Int) =
                MangaChapter(work.key, s.baseUrl + "chapter_8_$index.html", "第${index}话", index)
            fun directory(count: Int) =
                "<i class='j-user-collect' data-id='8'></i><div class='chapter-list'>" +
                    (1..count).joinToString("") { "<a href='${chapter(it).url}'>第${it}话</a>" } +
                    "</div>"
            var published = 3
            var directoryRequests = 0
            val e =
                SourceEngine(
                    SourceTransport { request ->
                        if (request.url == work.url) {
                            directoryRequests++
                            directory(published).toByteArray()
                        } else
                            "<div class='comic-content'><img class='comic-image' src='https://images.test/1.png'></div>"
                                .toByteArray()
                    }
                )
            assertEquals(3, e.chapters(s, work).size)
            (1..3).forEach { assertEquals(1, e.pages(s, chapter(it)).size) }
            assertEquals(
                "Each chapter must not re-fetch the entire verified work directory",
                1,
                directoryRequests,
            )
            published = 4
            assertEquals(1, e.pages(s, chapter(4)).size)
            assertEquals(2, directoryRequests)
            assertThrows(IllegalArgumentException::class.java) {
                runBlocking { e.pages(s, chapter(4).copy(url = s.baseUrl + "chapter_9_4.html")) }
            }
        }

    @Test
    fun bothMccmsAdaptersRejectOtherWorksChaptersAndReadTheirDeclaredImages() =
        runBlocking<Unit> {
            for (kind in listOf("77-mccms", "haokan-mccms")) {
                val s = source(kind)
                val sep = if (kind == "77-mccms") "-" else "_"
                val work = s.baseUrl + "comic${sep}hero.html"
                val chapter = s.baseUrl + "chapter${sep}8${sep}10.html"
                val detail =
                    "<div class='comic-meta-info'><h1>《测试漫画》</h1></div><i class='j-user-collect' data-id='8'></i><div class='chapter-list'><a href='$chapter'>第1话</a><a href='${s.baseUrl}chapter${sep}9${sep}11.html'>其他作品</a></div>"
                val e =
                    engine(
                        mapOf(
                            s.baseUrl to "<a href='$work' title='测试漫画'>测试漫画</a>",
                            work to detail,
                            chapter to
                                "<div class='comic-content'><img class='comic-image' data-src='https://images.test/1.png'></div>",
                        )
                    )
                assertEquals(1, assertReadable(e, s, work).size)
                assertThrows(Exception::class.java) {
                    runBlocking {
                        e.pages(
                            s,
                            MangaChapter(
                                "${s.id}|$work",
                                s.baseUrl + "chapter${sep}9${sep}11.html",
                                "",
                                0,
                            ),
                        )
                    }
                }
            }
        }

    @Test
    fun comicfuryValidatesProfileArchiveAndComicImageOwnership() =
        runBlocking<Unit> {
            val s = source("comicfury-reader")
            val work = s.baseUrl + "comicprofile.php?url=hero"
            val chapter = s.baseUrl + "read/hero/comics/10"
            val archive = s.baseUrl + "read/hero/archive"
            val home =
                "<div class='webcomic-results'><div class='webcomic-result'><div class='webcomic-result-title'><a href='$work'>测试漫画</a></div></div></div>"
            val detail =
                "<div class='profileinfobox'><div class='username-and-title'><h1 class='authorname'>测试漫画</h1></div><a href='$archive'>archive</a></div>"
            val e =
                engine(
                    mapOf(
                        s.baseUrl + "search.php" to home,
                        work to detail,
                        archive to
                            "<div class='archive-comics'><a href='$chapter'><span class='archive-comic-title'>第1话</span></a></div>",
                        chapter to
                            "<div class='is--comic-page' data-comicid='10'><div class='is--comic-content'><div class='is--image-segment'><img src='https://img.comicfury.com/comics/hero/1.png'></div></div></div>",
                    )
                )
            assertReadable(e, s, work)
        }

    @Test
    fun qwantzCanonicalizesArchiveAndChecksBodyAgainstMetadata() =
        runBlocking<Unit> {
            val s = source("qwantz-reader")
            val chapter = s.baseUrl + "index.php?comic=10"
            val reader =
                "<meta property='og:url' content='$chapter'><meta property='og:image' content='${s.baseUrl}comics/10.png'><img class='comic' src='${s.baseUrl}comics/10.png'>"
            val e =
                engine(
                    mapOf(
                        s.baseUrl to reader,
                        s.baseUrl + "archive.php" to
                            "<ul class='archive'><li><a href='http://www.qwantz.com/index.php?comic=10'>2026-01-01</a></li></ul>",
                        chapter to reader,
                    )
                )
            assertReadable(e, s, s.baseUrl, "Dinosaur Comics（恐龙漫画）")
        }

    @Test
    fun xkcdBuildsCompleteNumberedSeriesAndValidatesOfficialImageHost() =
        runBlocking<Unit> {
            val s = source("xkcd-json")
            val data =
                """{"num":1,"safe_title":"First","img":"https://imgs.xkcd.com/comics/first.png","alt":"Description"}"""
            val e =
                engine(
                    mapOf(s.baseUrl + "info.0.json" to data, s.baseUrl + "1/info.0.json" to data)
                )
            assertReadable(e, s, s.baseUrl, "xkcd")
        }

    @Test
    fun mangadexPreservesNullableApiFieldsAndChecksChapterRelationship() =
        runBlocking<Unit> {
            val s = source("mangadex-api")
            val mid = "00000000-0000-0000-0000-000000000001"
            val cid = "00000000-0000-0000-0000-000000000002"
            val work = s.baseUrl + "title/$mid"
            val manga =
                """{"id":"$mid","attributes":{"title":{"en":"English"},"altTitles":[{"zh":"测试漫画"}],"description":{"zh":"简介"}},"relationships":[]}"""
            val chapter =
                """{"id":"$cid","attributes":{"chapter":"1","title":null,"translatedLanguage":"zh","pages":1,"externalUrl":null,"isUnavailable":false},"relationships":[{"type":"manga","id":"$mid"}]}"""
            val e =
                engine(
                    mapOf(
                        "https://api.mangadex.org/manga?limit=40&contentRating%5B%5D=safe&includes%5B%5D=cover_art&order%5BlatestUploadedChapter%5D=desc" to
                            """{"result":"ok","data":[$manga]}""",
                        "https://api.mangadex.org/manga/$mid?includes%5B%5D=cover_art&includes%5B%5D=author&includes%5B%5D=artist" to
                            """{"result":"ok","data":$manga}""",
                        "https://api.mangadex.org/manga/$mid/feed?limit=100&offset=0&translatedLanguage%5B%5D=zh&translatedLanguage%5B%5D=zh-hk&translatedLanguage%5B%5D=en&order%5Bchapter%5D=asc&includes%5B%5D=scanlation_group" to
                            """{"result":"ok","data":[$chapter],"total":1}""",
                        "https://api.mangadex.org/chapter/$cid" to
                            """{"result":"ok","data":$chapter}""",
                        "https://api.mangadex.org/at-home/server/$cid?forcePort443=true" to
                            """{"result":"ok","baseUrl":"https://node.mangadex.network","chapter":{"hash":"abcd","data":["1.png"],"dataSaver":["small.png"]}}""",
                    )
                )
            val chapters = assertReadable(e, s, work)
            assertFalse(chapters.first().title.contains("null"))
        }

    @Test
    fun customDetectionRequiresFirstAndLastChapterAndActualImagesBeforeBinding() =
        runBlocking<Unit> {
            val s =
                MangaSource("custom", "Custom", "https://custom.test/", "unknown", custom = true)
            val work = s.baseUrl + "work"
            val first = s.baseUrl + "first"
            val last = s.baseUrl + "last"
            val detail =
                "<h1 data-manga-title>测试漫画</h1><a data-chapter-id='1' href='$first'>第1话</a><a data-chapter-id='2' href='$last'>第2话</a>"
            val requests = mutableListOf<SourceRequest>()
            val e =
                engine(
                    mapOf(
                        work to detail,
                        first to
                            "<div data-manga-reader><img src='https://images.test/first.png'></div>",
                        last to
                            "<div data-manga-reader><img src='https://images.test/last.png'></div>",
                    ),
                    requests = requests,
                )
            assertEquals("html-declared-v1", e.detect(s, work))
            assertEquals(
                setOf("https://images.test/first.png", "https://images.test/last.png"),
                requests.filter { it.image }.map { it.url }.toSet(),
            )
            val broken =
                SourceEngine(
                    SourceTransport { request ->
                        if (request.image) "<html>captcha</html>".toByteArray()
                        else
                            (if (request.url == work) detail
                                else
                                    "<div data-manga-reader><img src='https://images.test/first.png'></div>")
                                .toByteArray()
                    }
                )
            assertThrows(Exception::class.java) { runBlocking { broken.detect(s, work) } }
        }

    @Test
    fun guazi403UsesBoundedDomButStillReportsBrowserChallenges() =
        runBlocking<Unit> {
            val s = source("guazi-html")
            val chapter =
                MangaChapter(
                    "${s.id}|${s.baseUrl}comic.php?id=8",
                    s.baseUrl + "chapter.php?id=10",
                    "第1话",
                    0,
                )
            var renders = 0
            val e =
                SourceEngine(
                    SourceTransport { error("来源拒绝访问（403）") },
                    SourceReaderRenderer { _, _ ->
                        renders++
                        "<img class='reading-image' src='https://images.test/1.png'>"
                    },
                )
            assertEquals("https://images.test/1.png", e.pages(s, chapter).first().url)
            assertEquals(1, renders)
            val blocked =
                SourceEngine(
                    SourceTransport { error("来源拒绝访问（403）") },
                    SourceReaderRenderer { _, _ -> "<title>Just a moment...</title>" },
                )
            assertThrows(IllegalStateException::class.java) {
                runBlocking { blocked.pages(s, chapter) }
            }
        }

    @Test
    fun cmsSearchReusesVerifiedDomAndNeverReturnsChallengeAsEmptySuccess() =
        runBlocking<Unit> {
            val s = source("fengche-cms")
            val work = s.baseUrl + "comic/hero"
            val transport = SourceTransport { "<title>安全验证 - 风车漫画</title>".toByteArray() }
            val e =
                SourceEngine(
                    transport,
                    SourceReaderRenderer { _, _ -> "<a href='$work' title='测试漫画'>测试漫画</a>" },
                )
            assertEquals(1, e.search(s, "测试").size)
            val blocked =
                SourceEngine(
                    transport,
                    SourceReaderRenderer { _, _ -> "<title>安全验证 - 风车漫画</title>" },
                )
            assertThrows(IllegalStateException::class.java) {
                runBlocking { blocked.search(s, "测试") }
            }
        }

    @Test
    fun knownHostDetectionAlsoVerifiesActualImageBytes() =
        runBlocking<Unit> {
            val s = source("xkcd-json")
            val data =
                """{"num":1,"safe_title":"First","img":"https://imgs.xkcd.com/comics/first.png","alt":"Description"}"""
            val requests = mutableListOf<SourceRequest>()
            val e =
                engine(
                    mapOf(s.baseUrl + "info.0.json" to data, s.baseUrl + "1/info.0.json" to data),
                    requests = requests,
                )
            assertEquals("xkcd-json", e.detect(s.copy(kind = "unknown"), s.baseUrl))
            assertTrue(requests.any { it.image })
            val broken =
                SourceEngine(
                    SourceTransport { request ->
                        if (request.image) "Forbidden".toByteArray() else data.toByteArray()
                    }
                )
            assertThrows(Exception::class.java) {
                runBlocking { broken.detect(s.copy(kind = "unknown"), s.baseUrl) }
            }
        }

    @Test
    fun declaredJsonReadsStableOrdinalPagesAndRejectsDuplicates() =
        runBlocking<Unit> {
            val s =
                MangaSource("json", "JSON", "https://json.test/", "json-declared-v1", custom = true)
            val work = s.baseUrl + "work"
            val chapter = s.baseUrl + "chapter"
            val item = """{"id":"w","title":"测试漫画","url":"$work"}"""
            val e =
                engine(
                    mapOf(
                        s.baseUrl to """{"schemaVersion":1,"works":[$item]}""",
                        work to
                            """{"schemaVersion":1,"work":$item,"chapters":[{"id":"c","title":"第1话","url":"$chapter","ordinal":0}]}""",
                        chapter to
                            """{"schemaVersion":1,"pages":[{"id":"p","ordinal":0,"url":"https://images.test/1.png"}]}""",
                    )
                )
            assertReadable(e, s, work)
        }

    @Test
    fun dm5ListingOmitsNavigationAndKeepsDeclaredComicCards() =
        runBlocking<Unit> {
            val s = source("dm5-reader")
            val e =
                engine(
                    mapOf(
                        s.baseUrl to
                            """
            <a href='/manhua-new/'>最新</a><a href='/manhua-rank/'>排行</a>
            <a href='/manhua-list/'>分类</a>
            <div class='mh-item'><a href='/manhua-first/'>第一部</a></div>
            <a href='/manhua-second/' title='第二部'>阅读</a>
        """
                    )
                )
            assertEquals(listOf("第一部", "第二部"), e.browse(s).map { it.title })
        }

    @Test
    fun replaced77DomainAndComicfuryContentGateFailExplicitly() =
        runBlocking<Unit> {
            val s = source("77-mccms")
            val e =
                engine(
                    mapOf(s.baseUrl to "<title>FIODPAY: faz igual ou dobra</title><h1>FIODPAY</h1>")
                )
            val replaced =
                assertThrows(IllegalArgumentException::class.java) { runBlocking { e.browse(s) } }
            assertTrue(replaced.message.orEmpty().contains("原域名可能已变更"))
            val fury = source("comicfury-reader")
            val work = MangaWork(fury.id, fury.baseUrl + "comicprofile.php?url=hero", "Hero")
            val gated =
                engine(
                    mapOf(
                        fury.baseUrl + "read/hero/archive" to
                            "<title>Content Warning - Comic Fury Webcomic Hosting</title>"
                    )
                )
            val warning =
                assertThrows(IllegalStateException::class.java) {
                    runBlocking { gated.chapters(fury, work) }
                }
            assertTrue(warning.message.orEmpty().contains("确认内容提示"))
        }
}
