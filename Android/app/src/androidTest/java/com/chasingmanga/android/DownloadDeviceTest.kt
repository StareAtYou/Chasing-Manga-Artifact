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
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** Real HTTP + real disk, independent of public source availability. */
class DownloadDeviceTest {
    private fun lowMemoryDevice(): Boolean =
        InstrumentationRegistry.getInstrumentation()
            .targetContext
            .getSystemService(android.app.ActivityManager::class.java)
            .let { it.isLowRamDevice || it.memoryClass < 192 }

    private class IsolatedContext(base: Context) : ContextWrapper(base) {
        val directory = File(base.cacheDir, "download-test-${UUID.randomUUID()}").apply { mkdirs() }

        override fun getApplicationContext(): Context = this

        override fun getFilesDir(): File = File(directory, "files").apply { mkdirs() }

        override fun getCacheDir(): File = File(directory, "cache").apply { mkdirs() }

        // Test the queue without attaching a global singleton service to this isolated library.
        override fun startForegroundService(intent: Intent): ComponentName =
            ComponentName(this, DownloadService::class.java)
    }

    private class Fixture(imageBytes: ByteArray? = null) : Closeable {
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
        @Volatile var pageCount = 3
        @Volatile var imageDelayMs = 0L
        @Volatile var pairReaders = false
        val readersReady = CountDownLatch(2)
        @Volatile var omitFirstChapter = false
        val image =
            imageBytes
                ?: Base64.decode(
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
                                    for (index in 0 until pageCount) put(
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
                            if (pairReaders && path.startsWith("/image/reading-")) {
                                readersReady.countDown()
                                check(readersReady.await(10, TimeUnit.SECONDS))
                            }
                            if (imageDelayMs > 0) Thread.sleep(imageDelayMs)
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
    fun haokanUsesAvailableBandwidthAcrossLargeImageTransfers() =
        runBlocking<Unit> {
            val context =
                IsolatedContext(InstrumentationRegistry.getInstrumentation().targetContext)
            try {
                val bitmap =
                    android.graphics.Bitmap.createBitmap(
                        256,
                        256,
                        android.graphics.Bitmap.Config.ARGB_8888,
                    )
                val random = java.util.Random(8)
                bitmap.setPixels(
                    IntArray(256 * 256) { random.nextInt() or (0xff shl 24) },
                    0,
                    256,
                    0,
                    0,
                    256,
                    256,
                )
                val payload =
                    java.io.ByteArrayOutputStream().use {
                        bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)
                        it.toByteArray()
                    }
                bitmap.recycle()
                Fixture(payload).use { fixture ->
                    fixture.release.countDown()
                    fixture.imageDelayMs = 200
                    val source = SourceEngine.builtinSources().first { it.kind == "haokan-mccms" }
                    val work = MangaWork(source.id, source.baseUrl + "comic_test.html", "测试漫画")
                    val chapter =
                        MangaChapter(work.key, source.baseUrl + "chapter_8_10.html", "第一话", 0)
                    val requests = AtomicInteger()
                    val engine =
                        SourceEngine(
                            SourceTransport { request ->
                                if (request.image)
                                    java.net
                                        .URL(request.url)
                                        .openConnection()
                                        .apply {
                                            connectTimeout = 3000
                                            readTimeout = 5000
                                        }
                                        .getInputStream()
                                        .use { it.readBytes() }
                                else if (request.url == work.url) {
                                    requests.incrementAndGet()
                                    "<i class='j-user-collect' data-id='8'></i><div class='chapter-list'><a href='${chapter.url}'>第一话</a></div>"
                                        .toByteArray()
                                } else
                                    "<div class='comic-content'>"
                                        .let { start ->
                                            (start +
                                                    (0 until 36).joinToString("") {
                                                        "<img class='comic-image' src='${fixture.base}image/haokan/$it'>"
                                                    } +
                                                    "</div>")
                                                .toByteArray()
                                        }
                            }
                        )
                    val repository = MangaRepository(context, engine)
                    repository.awaitReady()
                    engine.chapters(source, work)
                    val started = android.os.SystemClock.elapsedRealtime()
                    repository.downloadChapters(work, listOf(chapter))
                    until {
                        repository.downloads.value.single().state in setOf("completed", "failed")
                    }
                    android.util.Log.i(
                        "DownloadBenchmark",
                        "haokanPages=36 delayMs=200 elapsedMs=${android.os.SystemClock.elapsedRealtime()-started} peak=${fixture.maxImages.get()} directoryRequests=${requests.get()}",
                    )
                    assertEquals("completed", repository.downloads.value.single().state)
                    assertEquals(36, repository.offlinePages(chapter).size)
                    fixture.close()
                    (0 until 36).forEach {
                        assertArrayEquals(
                            fixture.image,
                            repository.offlineImageFile(chapter, it)!!.readBytes(),
                        )
                    }
                    repository.removeFromShelf(repository.shelf.value.single().id)
                    assertTrue(
                        "Haokan's fast source must not remain limited to four transfers",
                        fixture.maxImages.get() >= if (lowMemoryDevice()) 3 else 8,
                    )
                    assertTrue(fixture.maxImages.get() <= if (lowMemoryDevice()) 4 else 12)
                    assertEquals(1, requests.get())
                }
            } finally {
                context.directory.deleteRecursively()
            }
        }

    @Test
    fun guaziDownloadsUseMoreCapacityWithoutChangingImageOrder() =
        runBlocking<Unit> {
            val context =
                IsolatedContext(InstrumentationRegistry.getInstrumentation().targetContext)
            try {
                val source = SourceEngine.builtinSources().first { it.kind == "guazi-html" }
                val active = AtomicInteger()
                val peak = AtomicInteger()
                val png =
                    Base64.decode(
                        "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+/lZkAAAAASUVORK5CYII=",
                        Base64.DEFAULT,
                    )
                val engine =
                    SourceEngine(
                        SourceTransport { request ->
                            if (request.image) {
                                val n = active.incrementAndGet()
                                peak.updateAndGet { maxOf(it, n) }
                                try {
                                    delay(200)
                                    png
                                } finally {
                                    active.decrementAndGet()
                                }
                            } else
                                (0 until 24)
                                    .joinToString("") {
                                        "<img class='reading-image' src='https://images.test/$it.png'>"
                                    }
                                    .toByteArray()
                        }
                    )
                val repository = MangaRepository(context, engine)
                repository.awaitReady()
                val work = MangaWork(source.id, source.baseUrl + "comic.php?id=8", "测试漫画")
                val chapter = MangaChapter(work.key, source.baseUrl + "chapter.php?id=10", "第一话", 0)
                val started = android.os.SystemClock.elapsedRealtime()
                repository.downloadChapters(work, listOf(chapter))
                until { repository.downloads.value.single().state in setOf("completed", "failed") }
                android.util.Log.i(
                    "DownloadBenchmark",
                    "guaziPages=24 delayMs=200 elapsedMs=${android.os.SystemClock.elapsedRealtime()-started} peak=${peak.get()}",
                )
                assertEquals("completed", repository.downloads.value.single().state)
                assertEquals(
                    (0 until 24).map { "https://images.test/$it.png" },
                    repository.offlinePages(chapter).map { it.url },
                )
                repository.removeFromShelf(repository.shelf.value.single().id)
                assertTrue(
                    "Guazi image requests underuse the available capacity: ${peak.get()}",
                    peak.get() >= if (lowMemoryDevice()) 3 else 5,
                )
                assertTrue(peak.get() <= if (lowMemoryDevice()) 4 else 6)
            } finally {
                context.directory.deleteRecursively()
            }
        }

    @Test
    fun longChaptersDoNotRewriteTheEntirePageManifestForEveryImage() =
        runBlocking<Unit> {
            val context =
                IsolatedContext(InstrumentationRegistry.getInstrumentation().targetContext)
            try {
                Fixture().use { fixture ->
                    fixture.pageCount = 160
                    fixture.release.countDown()
                    val repository = MangaRepository(context, SourceEngine(context))
                    repository.awaitReady()
                    repository.saveSource(source(fixture))
                    val work = work(fixture)
                    fun bytesWritten() =
                        File("/proc/self/io")
                            .readLines()
                            .first { it.startsWith("wchar:") }
                            .substringAfter(':')
                            .trim()
                            .toLong()
                    val before = bytesWritten()
                    val started = android.os.SystemClock.elapsedRealtime()
                    repository.downloadChapters(work, listOf(chapter(fixture, work)))
                    until {
                        repository.downloads.value.single().state in setOf("completed", "failed")
                    }
                    val elapsed = android.os.SystemClock.elapsedRealtime() - started
                    val written = bytesWritten() - before
                    android.util.Log.i(
                        "DownloadBenchmark",
                        "fastChapter pages=160 elapsedMs=$elapsed writtenBytes=$written",
                    )
                    assertEquals("completed", repository.downloads.value.single().state)
                    assertEquals(160, repository.offlinePages(chapter(fixture, work)).size)
                    repository.removeFromShelf(repository.shelf.value.single().id)
                    assertTrue(
                        "Tiny images should not cause quadratic metadata writes: $written bytes",
                        written < 1_500_000,
                    )
                }
            } finally {
                context.directory.deleteRecursively()
            }
        }

    @Test
    fun offlineDownloadsReuseAlreadyReadImagesWithoutFetchingThemAgain() =
        runBlocking<Unit> {
            val context =
                IsolatedContext(InstrumentationRegistry.getInstrumentation().targetContext)
            try {
                Fixture().use { fixture ->
                    fixture.release.countDown()
                    val repository = MangaRepository(context, SourceEngine(context))
                    repository.awaitReady()
                    val source = source(fixture)
                    repository.saveSource(source)
                    val work = work(fixture)
                    val chapter = chapter(fixture, work)
                    val pages = repository.engine.pages(source, chapter)
                    pages.forEachIndexed { index, page ->
                        repository.imageFile(work, page, chapter, index)
                    }
                    repository.downloadChapters(work, listOf(chapter))
                    until {
                        repository.downloads.value.single().state in setOf("completed", "failed")
                    }
                    assertEquals("completed", repository.downloads.value.single().state)
                    fixture.close()
                    pages.indices.forEach { index ->
                        assertArrayEquals(
                            fixture.image,
                            repository.offlineImageFile(chapter, index)!!.readBytes(),
                        )
                    }
                    repository.removeFromShelf(repository.shelf.value.single().id)
                    assertTrue(
                        "Reading cache must avoid duplicate network transfers: ${fixture.imageRequests}",
                        fixture.imageRequests.values.all { it == 1 },
                    )
                }
            } finally {
                context.directory.deleteRecursively()
            }
        }

    @Test
    fun downloadsPagesConcurrentlyWithBoundedWorkersAndStableOfflineOrder() =
        runBlocking<Unit> {
            val peaks = mutableListOf<Int>()
            // Both a single chapter and a whole-work queue must make use of fast connections.
            for (chapterCount in listOf(1, 2)) {
                val context =
                    IsolatedContext(InstrumentationRegistry.getInstrumentation().targetContext)
                try {
                    Fixture().use { fixture ->
                        fixture.pageCount = 24
                        fixture.imageDelayMs = 200
                        fixture.release.countDown()
                        val repository = MangaRepository(context, SourceEngine(context))
                        repository.awaitReady()
                        repository.saveSource(source(fixture))
                        val work = work(fixture)
                        val chapters =
                            (0 until chapterCount).map { index ->
                                chapter(fixture, work, "benchmark-$index").copy(ordinal = index)
                            }
                        val started = android.os.SystemClock.elapsedRealtime()
                        repository.downloadChapters(work, chapters)
                        until {
                            repository.downloads.value.all {
                                it.state in setOf("completed", "failed")
                            }
                        }
                        val elapsed = android.os.SystemClock.elapsedRealtime() - started
                        val peak = fixture.maxImages.get()
                        peaks.add(peak)
                        android.util.Log.i(
                            "DownloadBenchmark",
                            "chapters=$chapterCount pages=${24*chapterCount} delayMs=200 elapsedMs=$elapsed peak=$peak",
                        )
                        assertTrue(repository.downloads.value.all { it.state == "completed" })
                        for (chapter in chapters) {
                            val pages = repository.offlinePages(chapter)
                            assertEquals(24, pages.size)
                            for (index in pages.indices) {
                                assertTrue(pages[index].url.endsWith("/$index"))
                                assertArrayEquals(
                                    fixture.image,
                                    repository.offlineImageFile(chapter, index)!!.readBytes(),
                                )
                            }
                        }
                        assertEquals(24 * chapterCount, fixture.imageRequests.size)
                        assertTrue(fixture.imageRequests.values.all { it == 1 })
                        repository.removeFromShelf(repository.shelf.value.single().id)
                    }
                } finally {
                    context.directory.deleteRecursively()
                }
            }
            assertTrue(
                "Sequential page downloads underuse the connection: peaks=$peaks",
                peaks.all { it >= 3 },
            )
            assertTrue(
                "Background downloads must remain bounded: peaks=$peaks",
                peaks.all { it <= 4 },
            )
        }

    @Test
    fun slowWorkLeavesCapacityForANewWork() =
        runBlocking<Unit> {
            val context =
                IsolatedContext(InstrumentationRegistry.getInstrumentation().targetContext)
            try {
                Fixture().use { fixture ->
                    fixture.pageCount = 8
                    val repository = MangaRepository(context, SourceEngine(context))
                    repository.awaitReady()
                    repository.saveSource(source(fixture))
                    val first = work(fixture)
                    repository.downloadChapters(first, listOf(chapter(fixture, first)))
                    until { fixture.activeImages.get() == 4 }
                    val other = work(fixture, "other")
                    repository.downloadChapters(other, listOf(chapter(fixture, other, "other")))
                    val advanced =
                        withTimeoutOrNull(2_000) {
                            until { fixture.worksSeen.contains("other") }
                            true
                        }
                    fixture.release.countDown()
                    repository.pauseActiveDownloads("测试结束")
                    repository.shelf.value.forEach { repository.removeFromShelf(it.id) }
                    assertEquals("A slow work must not monopolize image capacity", true, advanced)
                }
            } finally {
                context.directory.deleteRecursively()
            }
        }

    @Test
    fun saturatedDownloadsLeaveTwoSameHostRequestsAvailableForReading() =
        runBlocking<Unit> {
            val context =
                IsolatedContext(InstrumentationRegistry.getInstrumentation().targetContext)
            try {
                Fixture().use { fixture ->
                    fixture.pageCount = 8
                    fixture.pairReaders = true
                    val repository = MangaRepository(context, SourceEngine(context))
                    repository.awaitReady()
                    repository.saveSource(source(fixture))
                    val work = work(fixture)
                    val chapter = chapter(fixture, work)
                    repository.downloadChapters(work, listOf(chapter))
                    until { fixture.activeImages.get() == 4 }
                    val other = work(fixture, "other")
                    repository.downloadChapters(other, listOf(chapter(fixture, other, "other")))
                    for (name in listOf("third", "fourth")) {
                        val extra = work(fixture, name)
                        repository.downloadChapters(extra, listOf(chapter(fixture, extra, name)))
                    }
                    until { fixture.activeImages.get() == if (lowMemoryDevice()) 6 else 14 }
                    val images =
                        withTimeoutOrNull(2_000) {
                            coroutineScope {
                                listOf("a", "b")
                                    .map { name ->
                                        async {
                                            repository.imageFile(
                                                work,
                                                MangaPage("${fixture.base}image/reading-$name/0"),
                                                chapter,
                                                99,
                                            )
                                        }
                                    }
                                    .awaitAll()
                            }
                        }
                    fixture.release.countDown()
                    repository.pauseActiveDownloads("测试结束")
                    assertNotNull(
                        "The HTTP per-host limit must not consume the reader's reserved capacity",
                        images,
                    )
                    images!!.forEach { assertArrayEquals(fixture.image, it.readBytes()) }
                    repository.shelf.value.forEach { repository.removeFromShelf(it.id) }
                }
            } finally {
                context.directory.deleteRecursively()
            }
        }

    @Test
    fun corruptReadingCacheFallsBackToDownloadingValidImages() =
        runBlocking<Unit> {
            val context =
                IsolatedContext(InstrumentationRegistry.getInstrumentation().targetContext)
            try {
                Fixture().use { fixture ->
                    fixture.release.countDown()
                    val repository = MangaRepository(context, SourceEngine(context))
                    repository.awaitReady()
                    val source = source(fixture)
                    repository.saveSource(source)
                    val work = work(fixture)
                    val chapter = chapter(fixture, work)
                    val page = repository.engine.pages(source, chapter).first()
                    repository.imageFile(work, page, chapter, 0).writeText("broken cache")
                    repository.downloadChapters(work, listOf(chapter))
                    until {
                        repository.downloads.value.single().state in setOf("completed", "failed")
                    }
                    assertEquals("completed", repository.downloads.value.single().state)
                    assertEquals(2, fixture.imageRequests["/image/one/0"])
                    assertArrayEquals(
                        fixture.image,
                        repository.offlineImageFile(chapter, 0)!!.readBytes(),
                    )
                    repository.removeFromShelf(repository.shelf.value.single().id)
                }
            } finally {
                context.directory.deleteRecursively()
            }
        }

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
                // Simulate a corrupt duplicate and an interrupted last journal append.
                // Neither may discard the earlier verified page during process recovery.
                val journal = File(context.filesDir, "library/offline/$id/progress.jsonl")
                val corrupt =
                    JSONObject(journal.readLines().first { it.isNotBlank() })
                        .put("digest", "bad-digest")
                journal.appendText("\n$corrupt\n{\"index\":")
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
