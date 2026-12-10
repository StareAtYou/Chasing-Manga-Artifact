package com.chasingmanga.android

import android.graphics.BitmapFactory
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Explicit opt-in diagnostic. Network restrictions are recorded per source. */
class SourceLiveProbeTest {
    @Test
    fun auditNativeAdapters() = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("live") == "true")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val engine = SourceEngine(context)
        val slots = Semaphore(2)
        val selectedKind = InstrumentationRegistry.getArguments().getString("source")
        val selected = engine.builtins.filter { selectedKind == null || it.kind == selectedKind }
        val results =
            selected
                .map { source ->
                    async {
                        slots.withPermit {
                            val result =
                                JSONObject()
                                    .put("source", source.name)
                                    .put("readingVerified", false)
                            if (!source.enabled) return@withPermit result.put("disabled", true)
                            try {
                                withTimeout(90000) {
                                    val works = engine.browse(source)
                                    result.put("browseCount", works.size)
                                    try {
                                        val query =
                                            if (source.kind == "xkcd-json") "xkcd"
                                            else if (source.kind == "qwantz-reader") "dinosaur"
                                            else works.firstOrNull()?.title ?: "一人之下"
                                        result.put("searchCount", engine.search(source, query).size)
                                    } catch (e: Exception) {
                                        result.put("searchError", e.message)
                                    }
                                    val work =
                                        engine.details(
                                            source,
                                            InstrumentationRegistry.getArguments()
                                                .getString("workUrl") ?: works.first().url,
                                        )
                                    result.put("work", work.title)
                                    val chapters =
                                        engine.chapters(source, work).filter {
                                            it.access == "available"
                                        }
                                    result.put("chapterCount", chapters.size)
                                    val images = JSONArray()
                                    listOf(chapters.first(), chapters.last())
                                        .distinctBy { it.key }
                                        .forEach { chapter ->
                                            val pages = engine.pages(source, chapter)
                                            val bytes = engine.imageBytes(source, pages.first())
                                            val options =
                                                BitmapFactory.Options().apply {
                                                    inJustDecodeBounds = true
                                                }
                                            BitmapFactory.decodeByteArray(
                                                bytes,
                                                0,
                                                bytes.size,
                                                options,
                                            )
                                            check(options.outWidth > 0 && options.outHeight > 0)
                                            images.put(
                                                JSONObject()
                                                    .put("chapter", chapter.title)
                                                    .put("pages", pages.size)
                                                    .put("width", options.outWidth)
                                                    .put("height", options.outHeight)
                                            )
                                        }
                                    result.put("images", images).put("readingVerified", true)
                                }
                            } catch (e: Exception) {
                                result.put("error", e.message ?: e.javaClass.simpleName)
                            }
                            result
                        }
                    }
                }
                .awaitAll()
        File(context.filesDir, "source-live-probe.json").writeText(JSONArray(results).toString(2))
    }
}
