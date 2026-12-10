package com.chasingmanga.android

import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.util.Base64
import androidx.test.platform.app.InstrumentationRegistry
import java.io.Closeable
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** Real HTTP + real disk, independent of public source availability. */
class DownloadDeviceTest {
    private class IsolatedContext(base: Context) : ContextWrapper(base) {
        val directory = File(base.cacheDir, "download-test-${UUID.randomUUID()}").apply { mkdirs() }

        override fun getApplicationContext(): Context = this

        override fun getFilesDir(): File = File(directory, "files").apply { mkdirs() }

        override fun getCacheDir(): File = File(directory, "cache").apply { mkdirs() }

        // Test the queue without attaching a global singleton service to this isolated library.
        override fun startForegroundService(intent: Intent): ComponentName =
            ComponentName(this, DownloadService::class.java)
    }

    private class Fixture : Closeable {
        private val server = ServerSocket(0, 20, InetAddress.getByName("127.0.0.1"))
        private val executor =
            Executors.newCachedThreadPool { task ->
                Thread(task, "manga-fixture").apply { isDaemon = true }
            }
        private val sockets = ConcurrentHashMap.newKeySet<Socket>()
        val base = "http://127.0.0.1:${server.localPort}/"
        val blocked = CountDownLatch(1)
        val release = CountDownLatch(1)
        val imageRequests = ConcurrentHashMap<String, Int>()
        val activeImages = AtomicInteger()
        val maxImages = AtomicInteger()
        val worksSeen = ConcurrentHashMap.newKeySet<String>()
        val chapterCount = AtomicInteger(1)
        @Volatile var omitFirstChapter = false
        val image =
            Base64.decode(
                "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+/lZkAAAAASUVORK5CYII=",
                Base64.DEFAULT,
            )

        init {
            executor.execute {
                while (!server.isClosed) {
                    val socket =
                        try {
                            server.accept()
                        } catch (_: Exception) {
                            break
                        }
                    sockets.add(socket)
                    executor.execute {
                        runCatching { respond(socket) }
                        sockets.remove(socket)
                        runCatching { socket.close() }
                    }
                }
            }
        }

        private fun respond(socket: Socket) {
            socket.soTimeout = 10_000
            val input = socket.getInputStream().bufferedReader()
            val path = input.readLine()?.split(' ')?.getOrNull(1)?.substringBefore('?') ?: return
            while (!input.readLine().isNullOrEmpty()) {}
            var type = "application/json"
            var status = "200 OK"
            val body =
                when {
                    path.startsWith("/work/") -> {
                        val name = path.substringAfterLast('/')
                        JSONObject()
                            .put("schemaVersion", 1)
                            .put(
                                "chapters",
                                JSONArray().apply {
                                    for (index in
                                        (if (omitFirstChapter) 1 else 0) until
                                            chapterCount.get()) put(
                                        JSONObject()
                                            .put("id", "$name-$index")
                                            .put("title", "第${index+1}话")
                                            .put("ordinal", index)
                                            .put("url", "${base}chapter/$name-$index")
                                    )
                                },
                            )
                            .toString()
                            .toByteArray()
                    }
                    path.startsWith("/chapter/") -> {
                        val name = path.substringAfterLast('/')
                        JSONObject()
                            .put("schemaVersion", 1)
                            .put(
                                "pages",
                                JSONArray().apply {
                                    for (index in 0..2) put(
                                        JSONObject()
                                            .put("id", "$name-$index")
                                            .put("ordinal", index)
                                            .put("url", "${base}image/$name/$index")
                                    )
                                },
                            )
                            .toString()
                            .toByteArray()
                    }
                    path.startsWith("/image/") -> {
                        type = "image/png"
                        imageRequests.compute(path) { _, count -> (count ?: 0) + 1 }
                        val count = activeImages.incrementAndGet()
                        maxImages.updateAndGet { maxOf(it, count) }
                        worksSeen.add(path.split('/')[2])
                        try {
                            if (!path.endsWith("/0")) {
                                blocked.countDown()
                                check(release.await(15, TimeUnit.SECONDS)) {
                                    "fixture release timed out"
                                }
                            }
                            image
                        } finally {
                            activeImages.decrementAndGet()
                        }
                    }
                    else -> {
                        status = "404 Not Found"
                        "{}".toByteArray()
                    }
                }
            socket.getOutputStream().apply {
                write(
                    "HTTP/1.1 $status\r\nContent-Type: $type\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n"
                        .toByteArray()
                )
                write(body)
                flush()
            }
        }

        override fun close() {
            release.countDown()
            runCatching { server.close() }
            sockets.forEach { runCatching { it.close() } }
            executor.shutdownNow()
        }
    }

    private suspend fun until(condition: () -> Boolean) =
        withTimeout(15_000) { while (!condition()) delay(30) }

    private fun source(fixture: Fixture) =
        MangaSource("local-fixture", "本地测试源", fixture.base, "json-declared-v1", custom = true)

    private fun work(fixture: Fixture, name: String = "one") =
        MangaWork("local-fixture", "${fixture.base}work/$name", "测试漫画 $name")

    private fun chapter(fixture: Fixture, work: MangaWork, name: String = "one") =
        MangaChapter(work.key, "${fixture.base}chapter/$name", "第一话", 0)

    @Test
    fun pauseResumeAndProcessRecoveryKeepVerifiedOfflineImages() =
        runBlocking<Unit> {
            val context =
                IsolatedContext(InstrumentationRegistry.getInstrumentation().targetContext)
            Fixture().use { fixture ->
                var repository = MangaRepository(context, SourceEngine(context))
                repository.awaitReady()
                repository.saveSource(source(fixture))
                val work = work(fixture)
                val chapter = chapter(fixture, work)
                repository.downloadChapters(
                    work,
                    listOf(
                        chapter,
                        chapter.copy(url = "${fixture.base}chapter/paid", access = "paid"),
                    ),
                )
                until {
                    fixture.blocked.count == 0L &&
                        repository.downloads.value.single().completed == 1
                }
                val id = repository.downloads.value.single().id
                repository.pauseDownload(id)
                assertEquals("paused", repository.downloads.value.single().state)
                repository =
                    MangaRepository(context, SourceEngine(context)).also { it.awaitReady() }
                assertEquals("paused", repository.downloads.value.single().state)
                assertEquals(1, repository.downloads.value.single().completed)
                fixture.release.countDown()
                repository.resumeDownload(id)
                until { repository.downloads.value.single().state in setOf("completed", "failed") }
                assertEquals(
                    repository.downloads.value.single().error,
                    "completed",
                    repository.downloads.value.single().state,
                )
                assertEquals(3, repository.offlinePages(chapter).size)
                assertEquals(1, fixture.imageRequests["/image/one/0"])
                assertArrayEquals(
                    fixture.image,
                    repository.offlineImageFile(chapter, 1)!!.readBytes(),
                )
                assertEquals(1, repository.shelf.value.size)
                repository.saveProgress(
                    ReadingProgress(work.key, chapter.url, chapter.title, page = 2)
                )
                fixture.close() // All subsequent image reads must work without any HTTP server.
                val restored = MangaRepository(context, SourceEngine(context))
                restored.awaitReady()
                assertEquals("completed", restored.downloads.value.single().state)
                val pages = restored.offlinePages(chapter)
                assertEquals(3, pages.size)
                restored.removeSource("local-fixture")
                assertArrayEquals(
                    fixture.image,
                    restored.imageFile(work, pages[2], chapter, 2).readBytes(),
                )
                restored.cancelDownload(restored.downloads.value.single().id)
                assertTrue(restored.downloads.value.isEmpty())
                assertTrue(restored.offlinePages(chapter).isEmpty())
                restored.removeFromShelf(restored.shelf.value.single().id)
                assertTrue(restored.downloads.value.isEmpty())
                assertTrue(restored.offlinePages(chapter).isEmpty())
                assertEquals(2, restored.history.value.single().page)
            }
            context.directory.deleteRecursively()
        }

    @Test
    fun unreadUpdatesSurviveRepeatedChecksReloadAndTemporaryDirectoryOmissions() =
        runBlocking<Unit> {
            val context =
                IsolatedContext(InstrumentationRegistry.getInstrumentation().targetContext)
            Fixture().use { fixture ->
                var repository = MangaRepository(context, SourceEngine(context))
                repository.awaitReady()
                repository.saveSource(source(fixture))
                val work = work(fixture)
                repository.addToShelf(work)
                assertTrue(repository.checkUpdates().isEmpty())
                fixture.chapterCount.set(2)
                val fresh = repository.checkUpdates().single().second.single()
                assertEquals("第2话", fresh.title)
                assertEquals(fresh, repository.checkUpdates().single().second.single())
                repository =
                    MangaRepository(context, SourceEngine(context)).also { it.awaitReady() }
                assertEquals(fresh, repository.updates.value.single().second.single())
                repository.saveProgress(ReadingProgress(work.key, fresh.url, fresh.title))
                assertTrue(repository.updates.value.isEmpty())
                fixture.omitFirstChapter = true
                assertTrue(repository.checkUpdates().isEmpty())
                fixture.omitFirstChapter = false
                assertTrue(repository.checkUpdates().isEmpty())
            }
            context.directory.deleteRecursively()
        }

    @Test
    fun removingInFlightDownloadThenReaddingCannotPublishOldFiles() =
        runBlocking<Unit> {
            val context =
                IsolatedContext(InstrumentationRegistry.getInstrumentation().targetContext)
            Fixture().use { fixture ->
                val repository = MangaRepository(context, SourceEngine(context))
                repository.awaitReady()
                repository.saveSource(source(fixture))
                val firstWork = work(fixture)
                val firstChapter = chapter(fixture, firstWork)
                val otherWork = work(fixture, "other")
                val otherChapter = chapter(fixture, otherWork, "other")
                repository.downloadChapters(firstWork, listOf(firstChapter))
                repository.downloadChapters(otherWork, listOf(otherChapter))
                until {
                    fixture.worksSeen.containsAll(listOf("one", "other")) &&
                        fixture.blocked.count == 0L
                }
                val oldId = repository.downloads.value.first { it.work.key == firstWork.key }.id
                val shelfId =
                    repository.shelf.value.first { it.works.any { w -> w.key == firstWork.key } }.id
                withTimeout(2_000) { repository.removeFromShelf(shelfId) }
                assertTrue(repository.downloads.value.none { it.id == oldId })
                repository.downloadChapters(firstWork, listOf(firstChapter))
                val replacement = repository.downloads.value.first { it.work.key == firstWork.key }
                assertNotEquals(oldId, replacement.id)
                val visiblePage = MangaPage("${fixture.base}image/reading/0", firstChapter.url)
                val readingFile =
                    withTimeout(2_000) {
                        repository.imageFile(firstWork, visiblePage, firstChapter, 99)
                    }
                assertArrayEquals(fixture.image, readingFile.readBytes())
                fixture.release.countDown()
                until {
                    repository.downloads.value.all { it.state in setOf("completed", "failed") }
                }
                assertTrue(repository.downloads.value.all { it.state == "completed" })
                // Three background images plus a reserved reader image remain bounded.
                assertTrue(fixture.maxImages.get() <= 4)
                assertEquals(2, repository.shelf.value.size)
                assertTrue(repository.downloads.value.none { it.id == oldId })
                assertArrayEquals(
                    fixture.image,
                    repository.offlineImageFile(firstChapter, 2)!!.readBytes(),
                )
                until { !File(context.filesDir, "library/offline/$oldId").exists() }
                assertEquals(3, repository.offlinePages(otherChapter).size)
            }
            context.directory.deleteRecursively()
        }
}
