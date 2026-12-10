package com.chasingmanga.android

import com.chasingmanga.android.SourceParsing.objects
import java.util.UUID
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONObject

internal class JsonSources(private val engine: SourceEngine) {
    private fun JSONObject.text(key: String): String = if (isNull(key)) "" else optString(key)

    private fun uuid(value: String) =
        runCatching { UUID.fromString(value).toString().equals(value, true) }.getOrDefault(false)

    private fun safe(value: String) =
        value.isNotEmpty() && !value.contains("..") && Regex("^[a-zA-Z0-9_.-]+$").matches(value)

    private suspend fun dex(
        source: MangaSource,
        path: String,
        params: List<Pair<String, String>> = emptyList(),
    ): JSONObject {
        val value =
            engine.api(
                source,
                engine.endpoint("https://api.mangadex.org/", path, params),
                "api.mangadex.org",
            )
        require(value.getString("result") == "ok") { "MangaDex 接口返回错误" }
        return value
    }

    private fun preferred(value: JSONObject?): String {
        if (value == null) return ""
        return listOf("zh", "zh-hk", "en", "ja-ro", "zh-ro", "ja")
            .map { value.text(it) }
            .firstOrNull { it.isNotEmpty() }
            ?: value.keys().asSequence().sorted().map { value.text(it) }.firstOrNull().orEmpty()
    }

    private fun dexWork(source: MangaSource, item: JSONObject): MangaWork {
        val id = item.getString("id")
        require(uuid(id)) { "MangaDex 作品标识无效" }
        val a = item.getJSONObject("attributes")
        val titles = a.optJSONObject("title")
        val alternatives = a.optJSONArray("altTitles")?.objects().orEmpty()
        val chinese =
            alternatives.firstNotNullOfOrNull {
                it.text("zh").ifEmpty { it.text("zh-hk") }.takeIf(String::isNotEmpty)
            }
        val title =
            titles
                ?.text("zh")
                .orEmpty()
                .ifEmpty { titles?.text("zh-hk").orEmpty() }
                .ifEmpty { chinese ?: preferred(titles) }
        require(title.isNotEmpty()) { "MangaDex 缺少作品标题" }
        val relationships = item.getJSONArray("relationships").objects()
        val authors =
            relationships
                .filter { it.text("type") in listOf("author", "artist") }
                .mapNotNull { it.optJSONObject("attributes")?.text("name") }
                .filter { it.isNotBlank() }
                .distinct()
                .sorted()
                .joinToString(" / ")
        val filename =
            relationships
                .firstOrNull { it.text("type") == "cover_art" }
                ?.optJSONObject("attributes")
                ?.text("fileName")
        val cover =
            filename
                ?.takeIf(::safe)
                ?.let { "https://uploads.mangadex.org/covers/$id/$it.256.jpg" }
                .orEmpty()
        return MangaWork(
            source.id,
            engine.endpoint(source.baseUrl, "title/$id"),
            title,
            cover,
            authors,
            preferred(a.optJSONObject("description")) + "\n来源：MangaDex",
        )
    }

    suspend fun dexListing(
        source: MangaSource,
        query: String?,
        catalogUrl: String? = null,
    ): List<MangaWork> = dexPage(source, query, catalogUrl).works

    suspend fun dexPage(
        source: MangaSource,
        query: String?,
        catalogUrl: String? = null,
    ): CatalogPageResult {
        val params =
            mutableListOf("limit" to "40", "contentRating[]" to "safe", "includes[]" to "cover_art")
        if (query != null) params += "title" to query
        else {
            val catalog = catalogUrl?.toHttpUrl()
            val order = catalog?.queryParameter("order")
            params +=
                (if (order == "popular") "order[followedCount]"
                else "order[latestUploadedChapter]") to "desc"
            catalog?.queryParameter("includedTags[]")?.let {
                require(uuid(it))
                params += "includedTags[]" to it
            }
            catalog?.queryParameter("offset")?.let {
                require((it.toIntOrNull() ?: -1) in 0..10000)
                params += "offset" to it
            }
        }
        val payload = dex(source, "manga", params)
        val items = payload.getJSONArray("data").objects()
        val works = items.map { dexWork(source, it) }
        val currentUrl = (catalogUrl ?: engine.endpoint(source.baseUrl, "titles")).toHttpUrl()
        val offset = currentUrl.queryParameter("offset")?.toIntOrNull() ?: 0
        val hasMore =
            if (payload.has("total")) offset + items.size < payload.getInt("total")
            else items.size == 40
        val next =
            if (items.isNotEmpty() && hasMore && offset + items.size <= 10000)
                currentUrl
                    .newBuilder()
                    .setQueryParameter("offset", (offset + items.size).toString())
                    .build()
                    .toString()
            else null
        return CatalogPageResult(works, next)
    }

    suspend fun dexCatalog(source: MangaSource): MangaCatalog {
        val popular = engine.endpoint(source.baseUrl, "titles", listOf("order" to "popular"))
        val latest = engine.endpoint(source.baseUrl, "titles")
        val tags =
            dex(source, "manga/tag").getJSONArray("data").objects().filter {
                it.getJSONObject("attributes").text("group") == "genre"
            }
        val genres =
            tags.mapNotNull { item ->
                val id = item.getString("id")
                val title = preferred(item.getJSONObject("attributes").getJSONObject("name"))
                if (!uuid(id) || title.isBlank()) null
                else
                    MangaGenre(
                        title,
                        engine.endpoint(source.baseUrl, "titles", listOf("includedTags[]" to id)),
                    )
            }
        return MangaCatalog(
            genres,
            listOf(
                MangaSection("关注人气榜", dexListing(source, null, popular), popular),
                MangaSection("最近更新", dexListing(source, null, latest), latest),
            ),
        )
    }

    private suspend fun xkcd(source: MangaSource, number: Int? = null): JSONObject {
        val endpoint =
            engine.endpoint(
                source.baseUrl,
                if (number == null) "info.0.json" else "$number/info.0.json",
            )
        val value = JSONObject(engine.text(source, endpoint))
        require(
            value.getInt("num") in 1..100000 && (number == null || value.getInt("num") == number)
        ) {
            "xkcd JSON 与请求不匹配"
        }
        return value
    }

    private suspend fun declared(source: MangaSource, url: String): JSONObject {
        val value = JSONObject(engine.text(source, url))
        require(value.getInt("schemaVersion") == 1) { "未知 JSON 结构" }
        return value
    }

    private fun declaredWork(source: MangaSource, item: JSONObject, base: String): MangaWork {
        require(item.getString("id").isNotBlank() && item.getString("title").isNotBlank()) {
            "作品字段无效"
        }
        val url = SourceParsing.resolve(item.getString("url"), base) ?: error("无效作品地址")
        SourceParsing.requireScope(url, source)
        return MangaWork(
            source.id,
            url,
            item.getString("title"),
            SourceParsing.resolve(item.text("coverURL"), base).orEmpty(),
            item.text("author"),
            item.text("summary"),
        )
    }

    suspend fun browse(source: MangaSource): List<MangaWork> =
        when (source.kind) {
            "mangadex-api" -> dexListing(source, null)
            "xkcd-json" -> listOf(details(source, source.baseUrl))
            else ->
                declared(source, source.baseUrl).getJSONArray("works").objects().map {
                    declaredWork(source, it, source.baseUrl)
                }
        }

    suspend fun search(source: MangaSource, query: String): List<MangaWork> =
        when (source.kind) {
            "mangadex-api" -> dexListing(source, query)
            "xkcd-json" ->
                if (
                    "xkcd randall munroe 兰德尔 门罗".contains(query.lowercase()) ||
                        query.lowercase().contains("xkcd")
                )
                    browse(source)
                else emptyList()
            else -> error("此 JSON 来源未声明搜索接口")
        }

    suspend fun details(source: MangaSource, url: String): MangaWork =
        when (source.kind) {
            "mangadex-api" -> {
                val id =
                    url.toHttpUrl().pathSegments.let { p ->
                        require(p.size == 2 && p[0] == "title")
                        p[1]
                    }
                require(uuid(id))
                val item =
                    dex(
                            source,
                            "manga/$id",
                            listOf(
                                "includes[]" to "cover_art",
                                "includes[]" to "author",
                                "includes[]" to "artist",
                            ),
                        )
                        .getJSONObject("data")
                require(item.getString("id") == id)
                dexWork(source, item)
            }
            "xkcd-json" -> {
                require(url.toHttpUrl().encodedPath == "/")
                val latest = xkcd(source)
                MangaWork(
                    source.id,
                    source.baseUrl,
                    "xkcd",
                    SourceParsing.resolve(latest.getString("img"), url).orEmpty(),
                    "Randall Munroe",
                    "英文原创网络漫画。来源：xkcd 官方 JSON。\n" + latest.getString("alt"),
                )
            }
            else -> declaredWork(source, declared(source, url).getJSONObject("work"), url)
        }

    suspend fun chapters(source: MangaSource, work: MangaWork): List<MangaChapter> =
        when (source.kind) {
            "mangadex-api" -> dexChapters(source, work)
            "xkcd-json" -> {
                require(work.url == source.baseUrl)
                val latest = xkcd(source)
                (1..latest.getInt("num"))
                    .filter { it != 404 }
                    .mapIndexed { ordinal, n ->
                        MangaChapter(
                            work.key,
                            engine.endpoint(source.baseUrl, "$n/"),
                            "第${n}期" +
                                (if (n == latest.getInt("num"))
                                    " · ${latest.getString("safe_title")}"
                                else ""),
                            ordinal,
                        )
                    }
            }
            else -> {
                val seen = mutableSetOf<String>()
                declared(source, work.url)
                    .getJSONArray("chapters")
                    .objects()
                    .sortedBy { it.getInt("ordinal") }
                    .map { item ->
                        require(
                            item.getString("id").isNotEmpty() && seen.add(item.getString("id"))
                        ) {
                            "无效或重复章节"
                        }
                        val url =
                            SourceParsing.resolve(item.getString("url"), work.url)
                                ?: error("无效章节地址")
                        SourceParsing.requireScope(url, source)
                        MangaChapter(work.key, url, item.getString("title"), item.getInt("ordinal"))
                    }
            }
        }

    private suspend fun dexChapters(source: MangaSource, work: MangaWork): List<MangaChapter> {
        val segments = work.url.toHttpUrl().pathSegments
        require(segments.size == 2 && segments[0] == "title" && uuid(segments[1]))
        val id = segments[1]
        var offset = 0
        val result = mutableListOf<MangaChapter>()
        val seen = mutableSetOf<String>()
        repeat(100) {
            currentCoroutineContext().ensureActive()
            val feed =
                dex(
                    source,
                    "manga/$id/feed",
                    listOf(
                        "limit" to "100",
                        "offset" to offset.toString(),
                        "translatedLanguage[]" to "zh",
                        "translatedLanguage[]" to "zh-hk",
                        "translatedLanguage[]" to "en",
                        "order[chapter]" to "asc",
                        "includes[]" to "scanlation_group",
                    ),
                )
            val data = feed.getJSONArray("data").objects()
            val total = feed.getInt("total")
            require(total >= 0)
            for (item in data) {
                val chapterId = item.getString("id")
                val a = item.getJSONObject("attributes")
                if (
                    !uuid(chapterId) ||
                        a.getInt("pages") <= 0 ||
                        a.optBoolean("isUnavailable") ||
                        a.text("externalUrl").isNotEmpty() ||
                        !seen.add(chapterId)
                )
                    continue
                val relatedWork =
                    item
                        .getJSONArray("relationships")
                        .objects()
                        .firstOrNull { it.text("type") == "manga" }
                        ?.text("id")
                require(relatedWork == null || relatedWork == id) { "MangaDex 章节属于其他作品" }
                val groups =
                    item
                        .getJSONArray("relationships")
                        .objects()
                        .filter { it.text("type") == "scanlation_group" }
                        .mapNotNull { it.optJSONObject("attributes")?.text("name") }
                        .joinToString(" / ")
                val chapter = a.text("chapter")
                val title =
                    listOf(
                            if (chapter.isBlank()) "番外" else "第${chapter}话",
                            a.text("title"),
                            "[${a.getString("translatedLanguage")}]",
                            groups,
                        )
                        .filter { it.isNotBlank() }
                        .joinToString(" · ")
                result +=
                    MangaChapter(
                        work.key,
                        engine.endpoint(source.baseUrl, "chapter/$chapterId"),
                        title,
                        result.size,
                    )
            }
            offset += data.size
            if (offset >= total) return result
            require(data.isNotEmpty()) { "MangaDex 目录不完整，请稍后重试" }
        }
        error("MangaDex 目录超过读取上限")
    }

    suspend fun pages(source: MangaSource, chapter: MangaChapter): List<MangaPage> =
        when (source.kind) {
            "mangadex-api" -> dexPages(source, chapter)
            "xkcd-json" -> {
                require(chapter.workKey.substringAfter('|') == source.baseUrl)
                val segments = chapter.url.toHttpUrl().pathSegments.filter { it.isNotBlank() }
                require(segments.size == 1)
                val n = segments[0].toInt()
                require(n > 0 && n != 404)
                val comic = xkcd(source, n)
                val image =
                    SourceParsing.resolve(comic.getString("img"), source.baseUrl)
                        ?: error("无效 xkcd 正文地址")
                require(SourceParsing.scope(image, "https://imgs.xkcd.com/"))
                listOf(MangaPage(image, chapter.url))
            }
            else -> {
                val seen = mutableSetOf<String>()
                val ordinals = mutableSetOf<Int>()
                declared(source, chapter.url)
                    .getJSONArray("pages")
                    .objects()
                    .sortedBy { it.getInt("ordinal") }
                    .map { item ->
                        require(
                            item.getString("id").isNotEmpty() &&
                                seen.add(item.getString("id")) &&
                                item.getInt("ordinal") >= 0 &&
                                ordinals.add(item.getInt("ordinal"))
                        ) {
                            "无效或重复页"
                        }
                        MangaPage(
                            SourceParsing.resolve(item.getString("url"), chapter.url)
                                ?: error("无效正文地址"),
                            chapter.url,
                        )
                    }
            }
        }

    private suspend fun dexPages(source: MangaSource, chapter: MangaChapter): List<MangaPage> {
        val segments = chapter.url.toHttpUrl().pathSegments
        require(segments.size == 2 && segments[0] == "chapter" && uuid(segments[1]))
        val id = segments[1]
        val workUrl = chapter.workKey.substringAfter('|')
        SourceParsing.requireScope(workUrl, source)
        val work = workUrl.toHttpUrl().pathSegments
        require(work.size == 2 && work[0] == "title" && uuid(work[1]))
        val chapterInfo = dex(source, "chapter/$id").getJSONObject("data")
        require(
            chapterInfo.getString("id") == id &&
                chapterInfo.getJSONArray("relationships").objects().any {
                    it.text("type") == "manga" && it.text("id") == work[1]
                }
        ) {
            "章节不属于当前作品"
        }
        val attrs = chapterInfo.getJSONObject("attributes")
        require(
            !attrs.optBoolean("isUnavailable") &&
                attrs.text("externalUrl").isEmpty() &&
                attrs.optInt("pages") > 0
        ) {
            "章节不可用"
        }
        val value = dex(source, "at-home/server/$id", listOf("forcePort443" to "true"))
        val base = value.getString("baseUrl").toHttpUrl()
        require(
            base.scheme == "https" &&
                base.username.isEmpty() &&
                base.password.isEmpty() &&
                (base.host.endsWith(".mangadex.network") || base.host.endsWith(".mangadex.org"))
        ) {
            "MangaDex 正文地址无效"
        }
        val data = value.getJSONObject("chapter")
        val hash = data.getString("hash")
        require(safe(hash))
        val original = data.getJSONArray("data")
        val saver = data.getJSONArray("dataSaver")
        val useSaver = saver.length() > 0 && saver.length() == original.length()
        val files = if (useSaver) saver else original
        require(files.length() > 0)
        return (0 until files.length()).map { index ->
            val file = files.getString(index)
            require(safe(file))
            MangaPage(
                engine.endpoint(
                    base.toString().trimEnd('/') + "/",
                    (if (useSaver) "data-saver/" else "data/") + "$hash/$file",
                ),
                chapter.url,
            )
        }
    }
}
