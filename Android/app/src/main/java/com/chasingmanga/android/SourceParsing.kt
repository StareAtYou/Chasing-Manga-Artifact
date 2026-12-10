package com.chasingmanga.android

import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element

/** Parsers accept known data formats; downloaded script is never evaluated. */
internal object SourceParsing {
    private val quoted = "('(?:\\\\.|[^'\\\\])*'|\"(?:\\\\.|[^\"\\\\])*\")"

    fun match(pattern: String, text: String): String? =
        Regex(pattern, RegexOption.DOT_MATCHES_ALL).find(text)?.groupValues?.getOrNull(1)

    fun resolve(value: String, base: String): String? {
        val raw = value.trim()
        if (raw.isEmpty() || raw.startsWith("javascript:", true) || raw.startsWith("data:", true))
            return null
        val target = base.toHttpUrlOrNull()?.resolve(raw) ?: return null
        if (target.username.isNotEmpty() || target.password.isNotEmpty()) return null
        return target.toString()
    }

    fun scope(url: String, base: String): Boolean {
        val target = url.toHttpUrlOrNull() ?: return false
        val origin = base.toHttpUrlOrNull() ?: return false
        if (
            target.scheme != origin.scheme ||
                target.host != origin.host ||
                target.port != origin.port ||
                target.username.isNotEmpty() ||
                target.password.isNotEmpty()
        )
            return false
        // Check the raw URL too: HttpUrl deliberately normalizes dot segments.
        val rawPath = runCatching { java.net.URI(url).rawPath }.getOrNull() ?: return false
        if (Regex("(?i)(?:^|/)(?:\\.|%2e){1,2}(?:/|$)").containsMatchIn(rawPath)) return false
        val prefix = origin.encodedPath.trimEnd('/')
        return prefix.isEmpty() ||
            target.encodedPath == prefix ||
            target.encodedPath.startsWith("$prefix/")
    }

    fun requireScope(url: String, source: MangaSource): String {
        require(scope(url, source.baseUrl)) { "页面地址不属于当前来源" }
        return url
    }

    fun sameDocument(a: String, b: String): Boolean {
        fun normalized(value: String): String? {
            val url = value.toHttpUrlOrNull() ?: return null
            val builder = url.newBuilder().fragment(null).query(null)
            if (url.encodedPath != "/") builder.encodedPath(url.encodedPath.trimEnd('/'))
            url.queryParameterNames
                .filterNot { it in setOf("from", "ref") || it.startsWith("utm_") }
                .sorted()
                .forEach { name ->
                    url.queryParameterValues(name).forEach { builder.addQueryParameter(name, it) }
                }
            return builder.build().toString()
        }
        return normalized(a) == normalized(b)
    }

    fun document(html: String, url: String): Document {
        val doc = Jsoup.parse(html, url)
        val title = doc.title().trim().lowercase()
        when {
            title == "403 forbidden" -> error("来源拒绝访问（403）")
            title.startsWith("content warning - comic fury") ->
                error("ComicFury 要求确认内容提示，请在浏览器中打开原站后重试")
            listOf("just a moment", "access denied", "验证", "captcha").any(title::contains) ->
                error("来源需要浏览器验证，请在来源管理中打开原站后重试")
            listOf("login required", "请登录").any(title::contains) -> error("来源需要登录")
            html.contains("您所在地区无法观看该漫画") -> error("该漫画在当前地区不可用")
            doc.select(".chapter-list-empty-tips").text().contains("已下架") -> error("作品已下架")
            doc.select("h1 span").any { it.text() in listOf("章節下架", "章节下架", "章節已下架", "章节已下架") } ->
                error("作品已下架")
        }
        return doc
    }

    fun image(element: Element?, base: String): String =
        element
            ?.let { e ->
                listOf("data-src", "data-original", "data-background", "src", "content")
                    .firstNotNullOfOrNull { resolve(e.attr(it), base) }
            }
            .orEmpty()

    fun title(element: Element): String =
        listOf(
                element.attr("title"),
                element.selectFirst("h2,h3,.comic-name,.title")?.text().orEmpty(),
                element.selectFirst("img")?.attr("alt").orEmpty(),
                element.text(),
            )
            .firstOrNull { it.isNotBlank() }
            ?.trim()
            ?.removeSuffix("漫画封面")
            .orEmpty()

    fun variable(name: String, text: String): String? =
        match("\\b${Regex.escape(name)}\\s*=\\s*$quoted", text)?.let(::literal)

    fun literal(input: String): String {
        require(input.length >= 2 && input.first() in "'\"" && input.last() == input.first()) {
            "无效字符串"
        }
        val out = StringBuilder()
        var i = 1
        while (i < input.length - 1) {
            val c = input[i++]
            if (c != '\\') {
                out.append(c)
                continue
            }
            require(i < input.length - 1) { "字符串截断" }
            when (val escaped = input[i++]) {
                'n' -> out.append('\n')
                'r' -> out.append('\r')
                't' -> out.append('\t')
                '\'',
                '"',
                '\\',
                '/' -> out.append(escaped)
                'x',
                'u' -> {
                    val count = if (escaped == 'x') 2 else 4
                    require(i + count <= input.length - 1)
                    out.append(input.substring(i, i + count).toInt(16).toChar())
                    i += count
                }
                else -> error("不支持的字符串转义")
            }
        }
        return out.toString()
    }

    fun stringArray(array: String): List<String> {
        val regex = Regex(quoted)
        val matches = regex.findAll(array).toList()
        require(
            matches.isNotEmpty() && regex.replace(array, "").all { it.isWhitespace() || it == ',' }
        ) {
            "正文数组含未知表达式"
        }
        return matches.map { literal(it.value) }
    }

    fun unpack(input: String): String {
        require(input.length <= 1_000_000) { "接口响应过大" }
        if (!input.trimStart().startsWith("eval(function(")) return input
        val pattern =
            "\\}\\(\\s*$quoted\\s*,\\s*(\\d+)\\s*,\\s*(\\d+)\\s*,\\s*$quoted\\.split\\('\\|'\\)"
        val values =
            Regex(pattern, RegexOption.DOT_MATCHES_ALL).find(input)?.groupValues
                ?: error("未知压缩数据格式")
        val payload = literal(values[1])
        val radix = values[2].toInt()
        val count = values[3].toInt()
        val words = literal(values[4]).split('|')
        require(radix in 2..62 && count in 0..10000 && words.size >= count) { "压缩字典无效" }
        val digits = "0123456789abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ"
        return Regex("\\b[0-9A-Za-z]+\\b").replace(payload) { token ->
            var index = 0L
            var valid = true
            for (c in token.value) {
                val digit = digits.indexOf(c)
                if (digit !in 0 until radix || index > 10000) {
                    valid = false
                    break
                }
                index = index * radix + digit
            }
            if (valid && index < words.size && words[index.toInt()].isNotEmpty())
                words[index.toInt()]
            else token.value
        }
    }

    fun dm5Urls(script: String, base: String): List<String> {
        val text = unpack(script)
        require(text.contains("dm5imagefun")) { "未知正文数据模板" }
        val prefix = variable("pix", text) ?: error("缺少图片前缀")
        val array = match("\\bpvalue\\s*=\\s*\\[([^\\]]*)\\]", text) ?: error("缺少图片数组")
        val suffix =
            match("pvalue\\[i\\]\\s*=\\s*pix\\s*\\+\\s*pvalue\\[i\\]\\s*\\+\\s*$quoted", text)
                ?.let(::literal) ?: error("缺少图片后缀")
        return stringArray(array).map { value ->
            resolve(
                if (
                    value.startsWith("http://") ||
                        value.startsWith("https://") ||
                        value.startsWith("//")
                )
                    value
                else prefix + value + suffix,
                base,
            ) ?: error("无效正文地址")
        }
    }

    fun decryptAES(data: ByteArray, key: String, iv: ByteArray): ByteArray {
        val keyBytes = key.toByteArray(Charsets.UTF_8)
        require(
            keyBytes.size in listOf(16, 24, 32) &&
                iv.size == 16 &&
                data.isNotEmpty() &&
                data.size % 16 == 0 &&
                data.size <= 64 * 1024 * 1024
        ) {
            "阅读数据格式无效"
        }
        return Cipher.getInstance("AES/CBC/PKCS5Padding").run {
            init(Cipher.DECRYPT_MODE, SecretKeySpec(keyBytes, "AES"), IvParameterSpec(iv))
            doFinal(data)
        }
    }

    fun cmsEnvelope(html: String, fengche: Boolean): JSONObject {
        val value = variable("params", html) ?: error("缺少有效阅读数据")
        require(value.length <= 12 * 1024 * 1024)
        val bytes = Base64.getDecoder().decode(value)
        require(bytes.size > 16)
        val key = if (fengche) "9S8\$vJnU2ANeSRoF" else "5V&RoR%Jf@pJPydF"
        return JSONObject(
            String(
                decryptAES(bytes.copyOfRange(16, bytes.size), key, bytes.copyOfRange(0, 16)),
                Charsets.UTF_8,
            )
        )
    }

    fun cmsPages(source: MangaSource, chapter: MangaChapter, html: String): List<MangaPage> {
        val fengche = source.kind == "fengche-cms"
        val p = cmsEnvelope(html, fengche)
        require(p.optString("host") == source.baseUrl.toHttpUrlOrNull()?.host) { "阅读数据属于其他来源" }
        require(p.optString("comic_status") != "down" && p.optInt("comic_down", 0) == 0) { "作品已下架" }
        if (!fengche) {
            val workUrl = chapter.workKey.substringAfter('|')
            require(
                p.optString("comic_url") == workUrl.toHttpUrlOrNull()?.encodedPath &&
                    p.optString("chapter_url") == chapter.url.toHttpUrlOrNull()?.encodedPath
            ) {
                "章节阅读数据与请求不一致"
            }
        }
        val images =
            p.optJSONArray(if (fengche) "images" else "chapter_images") ?: error("缺少正文图片列表")
        require(images.length() in 1..10000) { "正文页数无效" }
        val imageHost = p.optJSONArray("images_hosts")?.optString(0).orEmpty()
        return (0 until images.length()).map { index ->
            val raw = images.getString(index)
            var value = raw
            var encoding: String? = null
            if (
                !fengche &&
                    imageHost.isNotEmpty() &&
                    !Regex("^(?:https?://|//)").containsMatchIn(raw)
            ) {
                value =
                    imageHost.trimEnd('/') +
                        "/" +
                        if (p.optBoolean("images_base64"))
                            Base64.getEncoder().encodeToString(raw.toByteArray())
                        else raw.trimStart('/')
            }
            if (
                fengche &&
                    p.optInt("source_id") == 12 &&
                    raw.startsWith('/') &&
                    !raw.startsWith("//")
            ) {
                value = "https://img1.baipiaoguai.org$raw"
                encoding = "fengcheAES"
            }
            var image = resolve(value, chapter.url) ?: error("正文包含无效图片地址")
            val parsed = image.toHttpUrlOrNull()!!
            if (parsed.host == source.baseUrl.toHttpUrlOrNull()?.host && parsed.scheme == "http")
                image = parsed.newBuilder().scheme("https").build().toString()
            MangaPage(
                image,
                if (
                    encoding == null &&
                        (!p.optBoolean("no_referrer") ||
                            (!fengche &&
                                (parsed.host == "mhpic.net" || parsed.host.endsWith(".mhpic.net"))))
                )
                    chapter.url
                else null,
                encoding,
            )
        }
    }

    fun catalogNext(document: Document, url: String, source: MangaSource): String? {
        fun family(value: String): String {
            val parsed = value.toHttpUrlOrNull() ?: return ""
            val path = parsed.encodedPath.replace(Regex("-p[0-9]+(?=/|$)|/page/[0-9]+/?$"), "")
            val builder =
                parsed.newBuilder().encodedPath(path.ifEmpty { "/" }).fragment(null).query(null)
            parsed.queryParameterNames
                .filterNot { it.lowercase() in setOf("page", "p", "pageindex", "offset") }
                .sorted()
                .forEach { name ->
                    parsed.queryParameterValues(name).forEach { value ->
                        builder.addQueryParameter(name, value)
                    }
                }
            return builder.build().toString()
        }
        for (link in document.select("a[href],a[data-url]")) {
            val title = link.text().trim().lowercase()
            val hint = link.attr("title").trim().lowercase()
            val rel = link.attr("rel").lowercase().split(' ')
            if (
                "next" !in rel &&
                    title !in setOf("下一页", "next", "next page", "next >", ">", "›", "»") &&
                    hint !in setOf("下一页", "next", "next page")
            )
                continue
            val target =
                resolve(link.attr("href").ifEmpty { link.attr("data-url") }, url) ?: continue
            if (target != url && scope(target, source.baseUrl) && family(target) == family(url))
                return target
        }
        return null
    }

    fun validImage(bytes: ByteArray): Boolean {
        if (bytes.size < 12) return false
        fun at(index: Int) = bytes[index].toInt() and 255
        return (at(0) == 255 && at(1) == 216 && at(2) == 255) ||
            bytes
                .copyOfRange(0, 8)
                .contentEquals(byteArrayOf(137.toByte(), 80, 78, 71, 13, 10, 26, 10)) ||
            String(bytes.copyOfRange(0, 6), Charsets.US_ASCII) in listOf("GIF87a", "GIF89a") ||
            (String(bytes.copyOfRange(0, 4), Charsets.US_ASCII) == "RIFF" &&
                String(bytes.copyOfRange(8, 12), Charsets.US_ASCII) == "WEBP") ||
            (String(bytes.copyOfRange(4, 8), Charsets.US_ASCII) == "ftyp" &&
                String(bytes.copyOfRange(8, 12), Charsets.US_ASCII) in
                    listOf("avif", "avis", "heic", "heix"))
    }

    fun JSONArray.objects(): List<JSONObject> = (0 until length()).map { getJSONObject(it) }
}
