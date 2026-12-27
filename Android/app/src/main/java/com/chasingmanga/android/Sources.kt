package com.chasingmanga.android

import android.content.Context
import android.webkit.CookieManager
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.FormBody
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject

/** Native adapters share bounded HTTP, exact source scopes, and explicit parser failures. */
data class CatalogPageResult(val works: List<MangaWork>, val nextUrl: String? = null)

internal data class SourceRequest(
    val source: MangaSource,
    val url: String,
    val referer: String?,
    val headers: Map<String, String>,
    val form: Map<String, String>?,
    val image: Boolean,
)

internal fun interface SourceTransport {
    suspend fun load(request: SourceRequest): ByteArray
}

internal fun interface SourceReaderRenderer {
    suspend fun render(source: MangaSource, url: String): String
}

class SourceEngine
private constructor(
    context: Context?,
    private val transport: SourceTransport?,
    private val renderer: SourceReaderRenderer?,
) {
    constructor(context: Context) : this(context, null, null)

    internal constructor(
        transport: SourceTransport,
        renderer: SourceReaderRenderer? = null,
    ) : this(null, transport, renderer)

    internal val context = context?.applicationContext
    private val slots = Semaphore(REQUEST_SLOTS)
    private val client =
        OkHttpClient.Builder()
            // Match transport permits so the default per-host limit cannot consume the
            // two requests reserved for reading when background transfers are saturated.
            .dispatcher(okhttp3.Dispatcher().apply { maxRequestsPerHost = REQUEST_SLOTS })
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(35, TimeUnit.SECONDS)
            .callTimeout(60, TimeUnit.SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .build()
    val builtins: List<MangaSource> = builtinSources()
    private val html = HtmlSources(this)
    private val json = JsonSources(this)

    internal suspend fun request(
        source: MangaSource,
        url: String,
        referer: String? = null,
        headers: Map<String, String> = emptyMap(),
        form: Map<String, String>? = null,
        externalHost: String? = null,
        image: Boolean = false,
    ): ByteArray =
        slots.withPermit {
            withContext(Dispatchers.IO) {
                var target = url
                var post = form
                repeat(6) {
                    val parsed = target.toHttpUrlOrNull() ?: error("无效网络地址")
                    require(parsed.username.isEmpty() && parsed.password.isEmpty()) { "无效网络地址" }
                    if (!image) {
                        if (externalHost == null) SourceParsing.requireScope(target, source)
                        else
                            require(
                                parsed.scheme == "https" &&
                                    parsed.host == externalHost &&
                                    parsed.port == 443
                            ) {
                                "接口跳转到其他来源"
                            }
                    }
                    if (transport != null)
                        return@withContext transport.load(
                            SourceRequest(source, target, referer, headers, form, image)
                        )
                    val builder =
                        Request.Builder()
                            .url(target)
                            .header("User-Agent", USER_AGENT)
                            .header(
                                "Accept",
                                if (image) "image/avif,image/webp,image/*,*/*;q=0.8"
                                else
                                    "text/html,application/xhtml+xml,application/json;q=0.9,*/*;q=0.8",
                            )
                    if (referer != null) builder.header("Referer", referer)
                    headers.forEach { (name, value) -> builder.header(name, value) }
                    // Only attach cookies belonging to the request host. No global cookie header.
                    val cookie =
                        runCatching { CookieManager.getInstance().getCookie(target) }.getOrNull()
                    if (!cookie.isNullOrBlank()) builder.header("Cookie", cookie)
                    post?.let { fields ->
                        builder.post(
                            FormBody.Builder()
                                .apply { fields.forEach { (k, v) -> add(k, v) } }
                                .build()
                        )
                    }
                    val request = builder.build()
                    val response =
                        execute(request, if (image) 64L * 1024 * 1024 else 16L * 1024 * 1024)
                    if (response.cookies.isNotEmpty())
                        withContext(Dispatchers.Main) {
                            runCatching {
                                CookieManager.getInstance().apply {
                                    response.cookies.forEach { setCookie(target, it) }
                                    flush()
                                }
                            }
                        }
                    if (response.code in 300..399) {
                        val destination =
                            response.location?.let { parsed.resolve(it)?.toString() }
                                ?: error("来源返回无效跳转")
                        if (!image && externalHost == null) {
                            SourceParsing.requireScope(destination, source)
                            require(SourceParsing.sameDocument(url, destination)) {
                                "页面跳转到了其他作品或章节，请检查来源"
                            }
                        }
                        target = destination
                        if (
                            response.code == 303 ||
                                ((response.code == 301 || response.code == 302) && post != null)
                        )
                            post = null
                    } else {
                        check(response.code in 200..299) {
                            when (response.code) {
                                401 -> "来源需要登录"
                                403 -> "来源拒绝访问（403），请在浏览器中完成验证"
                                404 -> "原站内容不存在（404）"
                                429 -> "来源请求过多，请稍后重试"
                                else -> "来源请求失败（${response.code}）"
                            }
                        }
                        return@withContext response.bytes
                    }
                }
                error("来源跳转过多")
            }
        }

    private data class HttpReply(
        val code: Int,
        val location: String?,
        val cookies: List<String>,
        val bytes: ByteArray,
    )

    private suspend fun execute(request: Request, limit: Long): HttpReply =
        suspendCancellableCoroutine { continuation ->
            val call = client.newCall(request)
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(
                object : okhttp3.Callback {
                    override fun onFailure(call: okhttp3.Call, e: java.io.IOException) {
                        if (continuation.isActive) continuation.resumeWithException(e)
                    }

                    override fun onResponse(call: okhttp3.Call, response: okhttp3.Response) {
                        try {
                            response.use {
                                val bytes =
                                    if (response.isSuccessful) {
                                        val body = response.body ?: error("来源响应为空")
                                        require(body.contentLength() <= limit) { "来源响应过大" }
                                        body.byteStream().use { input ->
                                            val out = java.io.ByteArrayOutputStream()
                                            val buffer = ByteArray(16384)
                                            while (true) {
                                                if (!continuation.isActive) return
                                                val n = input.read(buffer)
                                                if (n < 0) break
                                                require(out.size() + n <= limit) { "来源响应过大" }
                                                out.write(buffer, 0, n)
                                            }
                                            out.toByteArray()
                                        }
                                    } else ByteArray(0)
                                if (continuation.isActive)
                                    continuation.resume(
                                        HttpReply(
                                            response.code,
                                            response.header("Location"),
                                            response.headers("Set-Cookie"),
                                            bytes,
                                        )
                                    )
                            }
                        } catch (error: Exception) {
                            if (continuation.isActive) continuation.resumeWithException(error)
                        }
                    }
                }
            )
        }

    internal suspend fun renderedReader(source: MangaSource, url: String): String =
        renderer?.render(source, url)
            ?: BoundedBaoziRenderer(requireNotNull(context) { "此来源正文需要 Android 浏览器环境" })
                .render(source, url)

    internal suspend fun text(
        source: MangaSource,
        url: String,
        referer: String? = source.baseUrl,
        form: Map<String, String>? = null,
    ): String = String(request(source, url, referer, form = form), Charsets.UTF_8)

    internal suspend fun api(
        source: MangaSource,
        url: String,
        host: String,
        referer: String? = null,
        headers: Map<String, String> = emptyMap(),
    ): JSONObject =
        JSONObject(
            String(
                request(
                    source,
                    url,
                    referer,
                    headers + mapOf("Accept" to "application/json"),
                    externalHost = host,
                ),
                Charsets.UTF_8,
            )
        )

    internal fun endpoint(
        base: String,
        path: String,
        params: List<Pair<String, String>> = emptyList(),
    ): String =
        base
            .toHttpUrl()
            .resolve(path)!!
            .newBuilder()
            .apply { params.forEach { (k, v) -> addQueryParameter(k, v) } }
            .build()
            .toString()

    private fun check(source: MangaSource) {
        check(source.enabled && !BuiltinSourcePolicy.isRetired(source)) { "此来源已停用" }
        val parsed = source.baseUrl.toHttpUrlOrNull() ?: error("来源地址无效")
        require(parsed.username.isEmpty() && parsed.password.isEmpty()) { "来源地址无效" }
        val kind = source.kind
        val builtin = adapterSources().firstOrNull { it.kind == kind && kind != "unavailable" }
        if (builtin != null) {
            val allowed =
                when (kind) {
                    "mangadex-api" -> setOf("mangadex.org", "www.mangadex.org")
                    "xkcd-json" -> setOf("xkcd.com", "www.xkcd.com")
                    else -> setOf(builtin.baseUrl.toHttpUrl().host)
                }
            require(
                parsed.scheme == "https" &&
                    parsed.host in allowed &&
                    parsed.port == 443 &&
                    parsed.encodedPath == "/" &&
                    parsed.query == null &&
                    parsed.fragment == null
            ) {
                "解析器与来源地址不匹配，请重新检测"
            }
        } else require(kind in setOf("html-declared-v1", "json-declared-v1")) { "未知解析器，请重新检测来源" }
    }

    suspend fun browse(source: MangaSource): List<MangaWork> {
        check(source)
        return if (source.kind in jsonKinds) json.browse(source) else html.browse(source)
    }

    suspend fun search(source: MangaSource, query: String): List<MangaWork> {
        check(source)
        if (query.isBlank()) return emptyList()
        return if (source.kind in jsonKinds) json.search(source, query.trim())
        else html.search(source, query.trim())
    }

    suspend fun details(source: MangaSource, url: String): MangaWork {
        check(source)
        SourceParsing.requireScope(url, source)
        return if (source.kind in jsonKinds) json.details(source, url)
        else html.details(source, url)
    }

    suspend fun chapters(source: MangaSource, work: MangaWork): List<MangaChapter> {
        check(source)
        require(work.sourceId == source.id)
        SourceParsing.requireScope(work.url, source)
        val chapters =
            if (source.kind in jsonKinds) json.chapters(source, work)
            else html.chapters(source, work)
        check(chapters.isNotEmpty()) { "缺少完整章节目录，原站结构可能已变化" }
        return chapters
    }

    suspend fun pages(source: MangaSource, chapter: MangaChapter): List<MangaPage> {
        check(source)
        require(chapter.workKey.substringBefore('|') == source.id) { "章节不属于当前来源" }
        SourceParsing.requireScope(chapter.url, source)
        check(chapter.access == "available") {
            if (chapter.access == "login") "章节需要登录" else "付费或受限章节，请在原站阅读"
        }
        val pages =
            if (source.kind in jsonKinds) json.pages(source, chapter)
            else html.pages(source, chapter)
        require(pages.size in 1..10000) { "正文图片列表为空或超出上限" }
        return pages
    }

    suspend fun catalog(source: MangaSource): MangaCatalog {
        check(source)
        return if (source.kind == "mangadex-api") json.dexCatalog(source) else html.catalog(source)
    }

    suspend fun catalogPage(source: MangaSource, url: String): List<MangaWork> =
        catalogPageResult(source, url).works

    suspend fun catalogPageResult(source: MangaSource, url: String): CatalogPageResult {
        check(source)
        SourceParsing.requireScope(url, source)
        return if (source.kind == "mangadex-api") json.dexPage(source, null, url)
        else if (source.kind in jsonKinds || source.kind == "qwantz-reader") {
            require(url == source.baseUrl) { "此来源不提供分类分页" }
            CatalogPageResult(browse(source))
        } else html.listingResult(source, url)
    }

    suspend fun imageBytes(source: MangaSource, page: MangaPage): ByteArray {
        check(source)
        page.referer?.let { SourceParsing.requireScope(it, source) }
        var bytes = request(source, page.url, page.referer, image = true)
        if (page.encoding != null) {
            require(page.encoding == "fengcheAES" && source.kind == "fengche-cms") { "未知图片编码" }
            val key = "my2ecret782ecret"
            bytes = SourceParsing.decryptAES(bytes, key, key.toByteArray())
        }
        check(SourceParsing.validImage(bytes)) { "原站返回的内容不是有效图片，请重新检测来源" }
        return bytes
    }

    suspend fun detect(source: MangaSource, sampleUrl: String): String {
        SourceParsing.requireScope(sampleUrl, source)
        val known =
            adapterSources().firstOrNull {
                it.baseUrl.toHttpUrl().host == source.baseUrl.toHttpUrl().host
            }
        val kind =
            if (known != null) {
                check(known.enabled) { "此来源暂不可用" }
                known.kind
            } else {
                val body = text(source, sampleUrl)
                if (body.trimStart().startsWith("{")) {
                    val value = JSONObject(body)
                    require(
                        value.optInt("schemaVersion") == 1 &&
                            value.has("work") &&
                            value.has("chapters")
                    ) {
                        "未知 JSON 作品结构"
                    }
                    "json-declared-v1"
                } else {
                    val doc = SourceParsing.document(body, sampleUrl)
                    require(
                        doc.selectFirst("[data-manga-title],.manga-title") != null &&
                            doc.select("a[data-chapter-id]").isNotEmpty()
                    ) {
                        "未检测到受支持的声明式作品与章节结构"
                    }
                    "html-declared-v1"
                }
            }
        val bound = source.copy(kind = kind, enabled = true)
        val work = details(bound, sampleUrl)
        val directory = chapters(bound, work).filter { it.access == "available" }
        check(directory.isNotEmpty()) { "没有可验证的公开章节" }
        for (chapter in listOf(directory.first(), directory.last()).distinctBy { it.url }) {
            val resources = pages(bound, chapter)
            for (page in
                listOf(resources.first(), resources.last()).distinctBy { it.url }) imageBytes(
                bound,
                page,
            )
        }
        return kind
    }

    companion object {
        internal const val REQUEST_SLOTS = 16
        internal const val USER_AGENT =
            "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
        internal val jsonKinds = setOf("mangadex-api", "xkcd-json", "json-declared-v1")

        fun builtinSources(): List<MangaSource> =
            adapterSources().filterNot(BuiltinSourcePolicy::isRetired)

        // Adapter formats survive removal of a default source, including explicit custom records.
        internal fun adapterSources(): List<MangaSource> {
            val names =
                listOf(
                    "漫画站",
                    "瓜子漫画",
                    "DM5",
                    "MangaDex",
                    "xkcd（英文原创）",
                    "包子漫画（org）",
                    "MangaBZ",
                    "ComicFury（英文原创）",
                    "Dinosaur Comics（英文原创）",
                    "多看漫画",
                    "风车漫画",
                    "77漫画",
                    "好看漫画",
                    "古古漫画（暂不可用）",
                )
            val hosts =
                listOf(
                    "www.manhuazhan.com",
                    "www.guazimanhua.com",
                    "www.dm5.com",
                    "mangadex.org",
                    "xkcd.com",
                    "baozimh.org",
                    "www.mangabz.com",
                    "comicfury.com",
                    "www.qwantz.com",
                    "www.duokanmh.com",
                    "www.fengchemh.com",
                    "www.77hh.net",
                    "www.haokantxt.com",
                    "www.gugu5.com",
                )
            val kinds =
                listOf(
                    "manhuazhan-reader",
                    "guazi-html",
                    "dm5-reader",
                    "mangadex-api",
                    "xkcd-json",
                    "baozimh-org-reader",
                    "mangabz-reader",
                    "comicfury-reader",
                    "qwantz-reader",
                    "duokan-cms",
                    "fengche-cms",
                    "77-mccms",
                    "haokan-mccms",
                    "unavailable",
                )
            return names.indices.map {
                MangaSource(
                    "00000000-0000-0000-0000-${(100+it).toString().padStart(12,'0')}",
                    names[it],
                    "https://${hosts[it]}/",
                    kinds[it],
                    it != 13,
                )
            }
        }
    }
}
