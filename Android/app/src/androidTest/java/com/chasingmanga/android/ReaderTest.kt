package com.chasingmanga.android

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.core.app.ApplicationProvider
import com.chasingmanga.android.ui.MangaApp
import java.io.ByteArrayOutputStream
import java.net.ServerSocket
import java.net.SocketException
import java.util.UUID
import kotlin.concurrent.thread
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test

/** Local original pixels verify the real image/network path and long-image reader. */
class ReaderTest {
    @get:Rule val compose = createComposeRule()
    private lateinit var model: MangaViewModel
    private lateinit var server: ServerSocket
    private lateinit var source: MangaSource
    private lateinit var work: MangaWork
    private lateinit var chapters: List<MangaChapter>
    private var serverThread: Thread? = null
    @Volatile private var failImages = false

    @Before
    fun setUp() {
        val bitmap = Bitmap.createBitmap(600, 5000, Bitmap.Config.RGB_565)
        Canvas(bitmap).apply {
            drawColor(Color.rgb(211, 238, 232))
            val paint =
                Paint().apply {
                    color = Color.rgb(18, 124, 128)
                    textSize = 42f
                }
            for (index in 0..9) drawText(
                "Original reader test $index",
                30f,
                200f + index * 480f,
                paint,
            )
        }
        val image =
            ByteArrayOutputStream()
                .also { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
                .toByteArray()
        bitmap.recycle()
        server = ServerSocket(0)
        val base = "http://127.0.0.1:${server.localPort}/"
        source =
            MangaSource(
                UUID.randomUUID().toString(),
                "本地阅读验证",
                base,
                "json-declared-v1",
                true,
                true,
            )
        work = MangaWork(source.id, base + "book", "本地原创阅读样本")
        chapters = (1..3).map { MangaChapter(work.key, base + "chapter$it", "本地第${it}章", it - 1) }
        serverThread =
            thread(isDaemon = true, name = "reader-test-fixture") {
                while (!server.isClosed) {
                    try {
                        server.accept().use { socket ->
                            val input = socket.getInputStream().bufferedReader()
                            val path = input.readLine().split(' ')[1]
                            while (!input.readLine().isNullOrEmpty()) {
                                /* HTTP request headers */
                            }
                            val bytes =
                                if (path.startsWith("/image")) {
                                    if (failImages) "invalid image".toByteArray() else image
                                } else {
                                    """{"schemaVersion":1,"pages":[{"id":"p0","ordinal":0,"url":"${base}image.png"},{"id":"p1","ordinal":1,"url":"${base}image2.png"}]}"""
                                        .toByteArray()
                                }
                            val type =
                                if (path.startsWith("/image")) "image/png" else "application/json"
                            socket.getOutputStream().apply {
                                write(
                                    "HTTP/1.1 200 OK\r\nContent-Type: $type\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n"
                                        .toByteArray()
                                )
                                write(bytes)
                                flush()
                            }
                        }
                    } catch (_: SocketException) {
                        break
                    }
                }
            }
        model = MangaViewModel(ApplicationProvider.getApplicationContext<Application>())
        runBlocking {
            model.repo.awaitReady()
            model.repo.setPreferences(ReaderPreferences())
            model.repo.saveSource(source)
            model.repo.rememberWork(work)
            model.repo.rememberChapters(work, chapters)
        }
        compose.runOnUiThread {
            model.chapters[work.key] = chapters
            model.path.add(Destination.Reader(work, chapters[1]))
        }
        compose.setContent { MangaApp(model) }
    }

    @After
    fun tearDown() {
        server.close()
        serverThread?.join(1000)
        runBlocking { model.repo.removeSource(source.id) }
    }

    @Test
    fun chapterPrependRetainsAnchorAndStoresProgress() {
        compose.waitUntil(20_000) { model.repo.history.value.any { it.workKey == work.key } }
        compose.onNodeWithTag("reader-current-title").assertTextEquals("本地第2章")
        // Prepending is automatic near the chapter start; switching mode must preserve that anchor.
        compose.waitForIdle()
        compose.onNodeWithTag("reader-current-title").assertTextEquals("本地第2章")
        compose.onNodeWithContentDescription("阅读设置").performClick()
        compose.onNodeWithText("逐页阅读").performClick()
        compose.onNodeWithContentDescription("阅读设置").performClick()
        compose.onNodeWithText("从右向左").performClick()
        compose.waitUntil {
            model.repo.preferences.value.mode == "paged" && model.repo.preferences.value.rtl
        }
        compose.onNodeWithTag("reader-current-title").assertTextEquals("本地第2章")
    }

    @Test
    fun chapterButtonsAndRepeatedSelectionSaveTheVisibleChapter() {
        compose.waitUntil(20_000) { model.repo.history.value.any { it.workKey == work.key } }
        compose.onNodeWithContentDescription("下一章").performSemanticsAction(
            SemanticsActions.OnClick
        ) { click ->
            compose.runOnUiThread {
                click()
                click()
            }
        }
        compose.waitUntil(20_000) {
            model.repo.history.value.any {
                it.workKey == work.key && it.chapterUrl == chapters[2].url
            }
        }
        compose.onNodeWithTag("reader-current-title").assertTextEquals("本地第3章")
        compose.onNodeWithContentDescription("上一章").performClick()
        compose.waitUntil(20_000) {
            model.repo.history.value.any {
                it.workKey == work.key && it.chapterUrl == chapters[1].url
            }
        }
        compose.onNodeWithTag("reader-current-title").assertTextEquals("本地第2章")
    }

    @Test
    fun reopeningRestoresLongImagePageAndOffset() {
        compose.waitUntil(20_000) { model.repo.history.value.any { it.workKey == work.key } }
        compose.runOnUiThread { model.path.clear() }
        compose.waitForIdle()
        runBlocking {
            model.repo.saveProgress(
                ReadingProgress(work.key, chapters[1].url, chapters[1].title, 1, .55f)
            )
        }
        val saved = model.repo.history.value.first { it.workKey == work.key }
        compose.runOnUiThread { model.path.add(Destination.Reader(work, chapters[1])) }
        compose.waitUntil(20_000) {
            model.repo.history.value.any {
                it.workKey == work.key && it.updatedAt > saved.updatedAt
            }
        }
        val restored = model.repo.history.value.first { it.workKey == work.key }
        assertEquals(chapters[1].url, restored.chapterUrl)
        assertEquals(1, restored.page)
        assertTrue(
            "Expected restored offset near .55, was ${restored.offset}",
            kotlin.math.abs(restored.offset - .55f) < .03f,
        )
        compose.onNodeWithTag("reader-current-title").assertTextEquals("本地第2章")
    }

    @Test
    fun failedRestoreImageDoesNotBlockNextChapterProgress() {
        compose.waitUntil(20_000) { model.repo.history.value.any { it.workKey == work.key } }
        compose.runOnUiThread { model.path.clear() }
        compose.waitForIdle()
        runBlocking {
            model.repo.clearCache()
            model.repo.saveProgress(
                ReadingProgress(work.key, chapters[1].url, chapters[1].title, 1, .55f)
            )
        }
        failImages = true
        compose.runOnUiThread { model.path.add(Destination.Reader(work, chapters[1])) }
        compose.waitUntil(20_000) {
            compose.onAllNodesWithText("原站返回的内容不是有效图片，请重新检测来源").fetchSemanticsNodes().isNotEmpty()
        }
        failImages = false
        compose.onNodeWithContentDescription("下一章").performClick()
        compose.waitUntil(20_000) {
            model.repo.history.value.any {
                it.workKey == work.key && it.chapterUrl == chapters[2].url
            }
        }
        compose.onNodeWithTag("reader-current-title").assertTextEquals("本地第3章")
    }
}
