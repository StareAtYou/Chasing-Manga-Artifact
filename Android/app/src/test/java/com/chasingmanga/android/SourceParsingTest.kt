package com.chasingmanga.android

import java.util.Base64
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class SourceParsingTest {
    private fun fixture(name: String) =
        javaClass.classLoader!!.getResourceAsStream("sources/$name")!!.bufferedReader().use {
            it.readText()
        }

    private fun source(fengche: Boolean) =
        if (fengche)
            MangaSource("historical-fengche", "风车漫画", "https://www.fengchemh.com/", "fengche-cms")
        else SourceEngine.builtinSources().first { it.kind == "duokan-cms" }

    private fun chapter(fengche: Boolean): MangaChapter {
        val s = source(fengche)
        val work = if (fengche) "comic/hero" else "manhua/hero"
        val path = if (fengche) "chapter/one.html" else "manhua/hero/1.html"
        return MangaChapter("${s.id}|${s.baseUrl}$work", "${s.baseUrl}$path", "第1话", 0)
    }

    @Test
    fun duokanMhpicRequiresChapterRefererDespiteStaleNoReferrerFlag() {
        val pages =
            SourceParsing.cmsPages(source(false), chapter(false), fixture("duokan-cms-mhpic.html"))
        assertEquals(
            listOf(chapter(false).url, chapter(false).url, null, null),
            pages.map { it.referer },
        )
    }

    @Test
    fun nativeCmsDecryptionPreservesPageOrderAndReferer() {
        for (fengche in listOf(false, true)) {
            val name = if (fengche) "fengche-cms-reader.html" else "duokan-cms-reader.html"
            val pages = SourceParsing.cmsPages(source(fengche), chapter(fengche), fixture(name))
            assertEquals(2, pages.size)
            assertEquals(
                if (fengche) "https://images.test/1.webp" else "https://origin.test/1.webp",
                pages.first().url,
            )
            assertEquals(chapter(fengche).url, pages.first().referer)
        }
    }

    @Test
    fun cmsKeepsAbsoluteImagesAndAppliesOnlyDeclaredRelativeRelay() {
        val pages =
            SourceParsing.cmsPages(
                source(false),
                chapter(false),
                fixture("duokan-cms-absolute.html"),
            )
        assertEquals("https://images.test/already-routed.webp", pages[0].url)
        assertEquals(
            "https://relay.test/" +
                Base64.getEncoder().encodeToString("relative.webp".toByteArray()),
            pages[1].url,
        )
        assertTrue(pages.all { it.referer == null })
    }

    @Test
    fun cmsRejectsWrongChapterWrongHostUnavailableAndInvalidImage() {
        for ((fengche, name) in
            listOf(
                false to "duokan-cms-wrong-chapter.html",
                false to "duokan-cms-down.html",
                true to "fengche-cms-wrong-host.html",
                true to "fengche-cms-invalid-image.html",
            )) {
            assertThrows(Exception::class.java) {
                SourceParsing.cmsPages(source(fengche), chapter(fengche), fixture(name))
            }
        }
        assertThrows(Exception::class.java) {
            SourceParsing.cmsEnvelope("<script>var params='%%%';</script>", false)
        }
    }

    @Test
    fun fengcheEncryptedTransportDecodesPublishedVector() {
        val pages =
            SourceParsing.cmsPages(
                source(true),
                chapter(true),
                fixture("fengche-cms-encrypted.html"),
            )
        assertEquals("fengcheAES", pages[0].encoding)
        assertEquals("https://img1.baipiaoguai.org/book/content/1.bin", pages[0].url)
        assertNull(pages[0].referer)
        val vector = JSONObject(fixture("fengche-image-vector.json"))
        val key = "my2ecret782ecret"
        val plain =
            SourceParsing.decryptAES(
                Base64.getDecoder().decode(vector.getString("encrypted")),
                key,
                key.toByteArray(),
            )
        assertArrayEquals(Base64.getDecoder().decode(vector.getString("png")), plain)
        assertTrue(SourceParsing.validImage(plain))
        assertFalse(SourceParsing.validImage("<html>verification</html>".toByteArray()))
    }

    @Test
    fun knownDm5PackedTemplateIsDecodedWithoutEvaluatingScript() {
        val packed =
            "eval(function(p,a,c,k,e,d){return p}('0 1(){2 3=\\'https://images.test/\\';2 4=[\\'a.jpg\\'];4[i]=3+4[i]+\\'?sign=x\\';return 4}var d;d=1();',10,5,'function|dm5imagefun|var|pix|pvalue'.split('|'),0,{}))"
        assertEquals(
            listOf("https://images.test/a.jpg?sign=x"),
            SourceParsing.dm5Urls(packed, "https://www.dm5.com/m101/"),
        )
        assertThrows(IllegalArgumentException::class.java) {
            SourceParsing.dm5Urls(
                "function dm5imagefun(){var pix='https://x/';var pvalue=[evil()];pvalue[i]=pix+pvalue[i]+''}",
                "https://www.dm5.com/m1/",
            )
        }
    }

    @Test
    fun sourceBoundaryRejectsOffsiteCredentialsTraversalAndPathPrefixConfusion() {
        val base = "https://example.com/manga/"
        assertTrue(SourceParsing.scope("https://example.com/manga/book", base))
        for (url in
            listOf(
                "http://example.com/manga/book",
                "https://other.com/manga/book",
                "https://example.com/mangabook",
                "https://user:password@example.com/manga/book",
                "https://example.com/manga/../book",
                "https://example.com/manga/%2e%2e/book",
            )) assertFalse(url, SourceParsing.scope(url, base))
    }

    @Test
    fun catalogPaginationFollowsOnlyAdvertisedNextLinkWithinSameCategory() {
        val source = MangaSource("test", "test", "https://example.com/", "html-declared-v1")
        val current = "https://example.com/category?tag=action&page=1"
        val html =
            "<a rel='next' href='https://other.com/category?tag=action&page=2'>Next</a><a rel='next' href='/category?tag=romance&page=2'>Next</a><a rel='next' href='/category?tag=action&page=2'>Next</a>"
        assertEquals(
            "https://example.com/category?tag=action&page=2",
            SourceParsing.catalogNext(SourceParsing.document(html, current), current, source),
        )
        val path = "https://example.com/fenlei/action/page/1"
        assertEquals(
            "https://example.com/fenlei/action/page/2",
            SourceParsing.catalogNext(
                SourceParsing.document("<a href='/fenlei/action/page/2'>下一页</a>", path),
                path,
                source,
            ),
        )
    }

    @Test
    fun builtinIdsMatchIosAndRetiredSourcesAreAbsent() {
        val values = SourceEngine.builtinSources()
        val activeIds = (101..109).toList() + 112
        assertEquals(
            activeIds.map { "00000000-0000-0000-0000-" + it.toString().padStart(12, '0') },
            values.map { it.id },
        )
        assertEquals(10, values.size)
        assertTrue(values.all { it.enabled })
        assertFalse(
            values.any {
                it.kind in setOf("manhuazhan-reader", "fengche-cms", "77-mccms", "unavailable")
            }
        )
    }

    @Test
    fun challengesAndRemovedWorksNeverParseAsSuccessfulEmptyDocuments() {
        assertThrows(IllegalStateException::class.java) {
            SourceParsing.document("<title>Just a moment...</title>", "https://example.com/")
        }
        assertThrows(IllegalStateException::class.java) {
            SourceParsing.document(
                "<div class='chapter-list-empty-tips'>该漫画已下架</div>",
                "https://example.com/",
            )
        }
        SourceParsing.document("<h1>作品</h1><aside>其他漫画已下架</aside>", "https://example.com/")
    }
}
