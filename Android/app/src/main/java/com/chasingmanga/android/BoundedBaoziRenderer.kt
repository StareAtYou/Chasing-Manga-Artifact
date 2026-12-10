package com.chasingmanga.android

import android.annotation.SuppressLint
import android.content.Context
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import kotlin.coroutines.resume
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONTokener

/**
 * Bounded source-browser rendering for the adapters that need their public DOM. No downloaded or
 * user-provided expression is passed to evaluateJavascript. Navigation, wait time, document size,
 * and the DOM extraction are bounded.
 */
internal class BoundedBaoziRenderer(private val context: Context) {
    @SuppressLint("SetJavaScriptEnabled")
    suspend fun render(source: MangaSource, url: String): String =
        mutex.withLock {
            require(
                source.kind in
                    setOf(
                        "baozimh-org-reader",
                        "manhuazhan-reader",
                        "guazi-html",
                        "duokan-cms",
                        "fengche-cms",
                    ) && SourceParsing.scope(url, source.baseUrl)
            )
            withContext(Dispatchers.Main) {
                val web = WebView(context)
                try {
                    web.settings.javaScriptEnabled = true
                    web.settings.domStorageEnabled = true
                    web.settings.userAgentString = SourceEngine.USER_AGENT
                    web.settings.allowFileAccess = false
                    web.settings.allowContentAccess = false
                    var invalidNavigation = false
                    web.webViewClient =
                        object : WebViewClient() {
                            override fun shouldOverrideUrlLoading(
                                view: WebView,
                                request: WebResourceRequest,
                            ): Boolean {
                                val block =
                                    request.isForMainFrame &&
                                        !SourceParsing.scope(request.url.toString(), source.baseUrl)
                                if (block) invalidNavigation = true
                                return block
                            }
                        }
                    web.loadUrl(url)
                    withTimeout(25000) {
                        var result: String? = null
                        while (result == null) {
                            delay(400)
                            check(!invalidNavigation) { "正文跳转到其他来源" }
                            val value =
                                suspendCancellableCoroutine<String?> { continuation ->
                                    web.evaluateJavascript(
                                        when (source.kind) {
                                            "manhuazhan-reader" -> MANHUAZHAN
                                            "guazi-html" -> GUAZI
                                            "duokan-cms",
                                            "fengche-cms" -> DOCUMENT
                                            else -> EXTRACT
                                        }
                                    ) { raw ->
                                        if (continuation.isActive)
                                            continuation.resume(
                                                runCatching {
                                                        JSONTokener(raw).nextValue() as? String
                                                    }
                                                    .getOrNull()
                                            )
                                    }
                                }
                            if (!value.isNullOrEmpty()) {
                                if (value.trimStart().startsWith("<"))
                                    SourceParsing.document(value, url)
                                require(value.length <= 8 * 1024 * 1024) { "渲染文档过大" }
                                require(
                                    web.url?.let {
                                        SourceParsing.scope(it, source.baseUrl) &&
                                            SourceParsing.sameDocument(it, url)
                                    } == true
                                ) {
                                    "渲染页面与当前章节不一致"
                                }
                                result = value
                            }
                        }
                        result
                    }
                } finally {
                    web.stopLoading()
                    web.loadUrl("about:blank")
                    web.removeAllViews()
                    web.destroy()
                }
            }
        }

    companion object {
        private val mutex = Mutex()
        private const val CHALLENGE =
            "if(/just a moment|access denied|验证|captcha|login required|请登录/i.test(document.title))return document.documentElement.outerHTML.slice(0,8388609);"
        private const val MANHUAZHAN =
            "(function(){" +
                CHALLENGE +
                "if(typeof newImgs==='undefined'||!Array.isArray(newImgs)||!newImgs.length||newImgs.length>10000)return null;return JSON.stringify(newImgs);})()"
        private const val EXTRACT =
            "(function(){" +
                CHALLENGE +
                "var n=document.querySelectorAll('#chapcontent img[data-src]');if(!n.length||n.length>10000)return null;return document.documentElement.outerHTML.slice(0,8388609);})()"
        private const val GUAZI =
            "(function(){" +
                CHALLENGE +
                "if(!document.querySelector('img.reading-image'))return null;return document.documentElement.outerHTML.slice(0,8388609);})()"
        private const val DOCUMENT =
            "(function(){" +
                CHALLENGE +
                "if(document.readyState!=='complete'||!document.body)return null;return document.documentElement.outerHTML.slice(0,8388609);})()"
    }
}
