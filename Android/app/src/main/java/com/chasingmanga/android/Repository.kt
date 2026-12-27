package com.chasingmanga.android

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.util.AtomicFile
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import org.json.JSONArray
import org.json.JSONObject

/** Local-only library. Every durable mutation and file operation runs on Dispatchers.IO. */
class MangaRepository(context: Context, val engine: SourceEngine) {
    private val context = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Mutex()
    private val ready = CompletableDeferred<Unit>()
    private val root = File(this.context.filesDir, "library")
    private val offline = File(root, "offline")
    private val trash = File(root, "trash")
    private val cache = File(this.context.cacheDir, "reading-images")
    private val stateFile = AtomicFile(File(root, "library.json"))
    private val _sources = MutableStateFlow<List<MangaSource>>(emptyList())
    val sources: StateFlow<List<MangaSource>> = _sources.asStateFlow()
    private val _shelf = MutableStateFlow<List<ShelfEntry>>(emptyList())
    val shelf = _shelf.asStateFlow()
    private val _history = MutableStateFlow<List<ReadingProgress>>(emptyList())
    val history = _history.asStateFlow()
    private val _downloads = MutableStateFlow<List<DownloadEntry>>(emptyList())
    val downloads = _downloads.asStateFlow()
    private val _theme = MutableStateFlow("system")
    val theme = _theme.asStateFlow()
    private val _notifications = MutableStateFlow(false)
    val notifications = _notifications.asStateFlow()
    private val _preferences = MutableStateFlow(ReaderPreferences())
    val preferences = _preferences.asStateFlow()
    private val _knownWorks = MutableStateFlow<List<MangaWork>>(emptyList())
    val knownWorks = _knownWorks.asStateFlow()
    private val _updates = MutableStateFlow<List<Pair<MangaWork, List<MangaChapter>>>>(emptyList())
    val updates = _updates.asStateFlow()
    private val _updateErrors = MutableStateFlow<Map<String, String>>(emptyMap())
    val updateErrors = _updateErrors.asStateFlow()
    private val _followUpdates = MutableStateFlow<Set<String>>(emptySet())
    val followUpdates = _followUpdates.asStateFlow()
    private val chapters = ConcurrentHashMap<String, List<MangaChapter>>()
    private val manifests = ConcurrentHashMap<String, Manifest>()
    private val epochs = mutableMapOf<String, Long>()
    private val jobs = mutableMapOf<String, Job>()
    private val tokens = mutableMapOf<String, String>()
    private val workImageSlots = mutableMapOf<String, Semaphore>()
    // Bound transfers AND downloaded buffers, leaving two request permits for reading.
    private val lowMemory =
        context.getSystemService(ActivityManager::class.java)?.let {
            it.isLowRamDevice || it.memoryClass < 192
        } ?: true
    private val network = Semaphore(if (lowMemory) 8 else SourceEngine.REQUEST_SLOTS)
    private val background = Semaphore(if (lowMemory) 6 else DownloadPolicy.BACKGROUND_IMAGES)
    private val readingWaiters = AtomicInteger()
    private val updateBaseline = mutableMapOf<String, Set<String>>()
    private var serviceRequested = false

    private data class StoredPage(
        val page: MangaPage,
        val filename: String,
        val digest: String,
        val bytes: Int,
    )

    private data class Manifest(val pages: List<MangaPage>, val entries: Map<Int, StoredPage>)

    init {
        synchronized(Companion) { if (instance == null) instance = this }
        scope.launch {
            try {
                root.mkdirs()
                offline.mkdirs()
                trash.mkdirs()
                cache.mkdirs()
                load()
                // The state snapshot commits removal before recursive cleanup; orphan folders are
                // safe to discard.
                val retained = _downloads.value.map { it.id }.toSet()
                val garbage =
                    offline.listFiles().orEmpty().filter { it.name !in retained } +
                        trash.listFiles().orEmpty().toList()
                ready.complete(Unit)
                scope.launch { garbage.forEach { it.deleteRecursively() } }
                lock.withLock { scheduleLocked() }
            } catch (error: Throwable) {
                ready.completeExceptionally(error)
            }
        }
    }

    suspend fun awaitReady() {
        ready.await()
    }

    private suspend fun <T> mutate(block: suspend () -> T): T =
        withContext(Dispatchers.IO) {
            awaitReady()
            lock.withLock { block() }
        }

    private fun source(id: String): MangaSource =
        _sources.value.firstOrNull { it.id == id && it.enabled } ?: error("来源已停用或删除，请先在来源管理中启用")

    private fun workEpoch(key: String) = epochs[key] ?: 0L

    private fun imageLimit(kind: String?) =
        minOf(DownloadPolicy.imagesPerWork(kind), if (lowMemory) 4 else Int.MAX_VALUE)

    private fun rememberWorkLocked(work: MangaWork) {
        _knownWorks.value =
            listOf(work) + _knownWorks.value.filterNot { it.key == work.key }.take(499)
    }

    private fun addShelfLocked(work: MangaWork): ShelfEntry {
        rememberWorkLocked(work)
        _shelf.value
            .firstOrNull { item -> item.works.any { it.key == work.key } }
            ?.let {
                return it
            }
        val item = ShelfEntry(UUID.randomUUID().toString(), work.title, listOf(work), work.key)
        _shelf.value = _shelf.value + item
        _followUpdates.value = _followUpdates.value + work.key
        return item
    }

    suspend fun saveSource(source: MangaSource) = mutate {
        require(
            source.id.isNotBlank() &&
                (source.baseUrl.startsWith("https://") || source.baseUrl.startsWith("http://"))
        )
        val stored = BuiltinSourcePolicy.migrate(listOf(source)).single()
        _sources.value = _sources.value.filterNot { it.id == stored.id } + stored
        if (!stored.enabled) pauseSourceLocked(stored.id)
        persist()
    }

    suspend fun removeSource(id: String) = mutate {
        _sources.value =
            _sources.value.mapNotNull {
                if (it.id != id) it else if (it.custom) null else it.copy(enabled = false)
            }
        pauseSourceLocked(id)
        persist()
    }

    private fun pauseSourceLocked(id: String) {
        _downloads.value =
            _downloads.value.map {
                if (it.work.sourceId == id && it.state in setOf("running", "queued")) {
                    jobs.remove(it.id)?.cancel()
                    tokens.remove(it.id)
                    it.copy(state = "paused", error = "来源已停用或删除")
                } else it
            }
        scheduleLocked()
    }

    suspend fun addToShelf(work: MangaWork): ShelfEntry = mutate {
        addShelfLocked(work).also { persist() }
    }

    suspend fun removeFromShelf(id: String) = mutate {
        val entry = _shelf.value.firstOrNull { it.id == id } ?: return@mutate
        val keys = entry.works.map { it.key }.toSet()
        keys.forEach { epochs[it] = workEpoch(it) + 1 }
        val tasks = _downloads.value.filter { it.work.key in keys }
        tasks.forEach {
            jobs.remove(it.id)?.cancel()
            tokens.remove(it.id)
        }
        _shelf.value = _shelf.value.filterNot { it.id == id }
        _downloads.value = _downloads.value.filterNot { it.work.key in keys }
        _followUpdates.value = _followUpdates.value - keys
        _updates.value = _updates.value.filterNot { it.first.key in keys }
        _updateErrors.value = _updateErrors.value - keys
        // Commit logical deletion first. New requests receive distinct task IDs and cannot reuse
        // detached folders.
        persist()
        val detached = File(trash, UUID.randomUUID().toString()).apply { mkdirs() }
        tasks.forEach { task ->
            manifests.remove(task.id)
            val folder = File(offline, task.id)
            if (folder.exists() && !folder.renameTo(File(detached, task.id))) {
                // A failed rename must not make deletion unbounded on the caller's path.
                scope.launch { folder.deleteRecursively() }
            }
        }
        scope.launch { detached.deleteRecursively() }
        scheduleLocked()
    }

    suspend fun associate(shelfId: String, work: MangaWork) = mutate {
        require(_shelf.value.any { it.id == shelfId }) { "书架项目不存在" }
        _shelf.value =
            _shelf.value.mapNotNull { item ->
                if (item.id == shelfId)
                    item.copy(works = item.works.filterNot { it.key == work.key } + work)
                else {
                    val remaining = item.works.filterNot { it.key == work.key }
                    if (remaining.isEmpty()) null
                    else
                        item.copy(
                            works = remaining,
                            preferredKey =
                                if (item.preferredKey == work.key) remaining.first().key
                                else item.preferredKey,
                        )
                }
            }
        rememberWorkLocked(work)
        _followUpdates.value = _followUpdates.value + work.key
        persist()
    }

    suspend fun dissociate(shelfId: String, workKey: String) = mutate {
        val item = _shelf.value.firstOrNull { it.id == shelfId } ?: return@mutate
        val detached = item.works.firstOrNull { it.key == workKey } ?: return@mutate
        if (item.works.size <= 1) return@mutate
        val remaining = item.works.filterNot { it.key == workKey }
        _shelf.value =
            _shelf.value.map {
                if (it.id == shelfId)
                    it.copy(
                        works = remaining,
                        preferredKey =
                            if (it.preferredKey == workKey) remaining.first().key
                            else it.preferredKey,
                    )
                else it
            }
        // Keep independent downloaded content reachable after unlinking its source.
        addShelfLocked(detached)
        persist()
    }

    suspend fun prefer(shelfId: String, workKey: String) = mutate {
        _shelf.value =
            _shelf.value.map {
                if (it.id == shelfId && it.works.any { w -> w.key == workKey })
                    it.copy(preferredKey = workKey)
                else it
            }
        persist()
    }

    suspend fun saveProgress(progress: ReadingProgress) = mutate {
        if (
            _history.value.any {
                it.workKey == progress.workKey && it.updatedAt > progress.updatedAt
            }
        )
            return@mutate
        _updates.value =
            _updates.value.mapNotNull { (work, values) ->
                val remaining =
                    values.filterNot {
                        it.workKey == progress.workKey && it.url == progress.chapterUrl
                    }
                if (remaining.isEmpty()) null else work to remaining
            }
        _history.value =
            (listOf(
                    progress.copy(
                        page = progress.page.coerceAtLeast(0),
                        offset =
                            if (progress.offset.isFinite()) progress.offset.coerceAtLeast(0f)
                            else 0f,
                    )
                ) + _history.value.filterNot { it.workKey == progress.workKey })
                .take(1000)
        persist()
    }

    fun knownWork(workKey: String): MangaWork? =
        _knownWorks.value.firstOrNull { it.key == workKey }
            ?: _shelf.value.flatMap { it.works }.firstOrNull { it.key == workKey }

    suspend fun rememberWork(work: MangaWork) = mutate {
        rememberWorkLocked(work)
        persist()
    }

    fun cachedChapters(work: MangaWork): List<MangaChapter> = chapters[work.key].orEmpty()

    suspend fun rememberChapters(work: MangaWork, value: List<MangaChapter>) = mutate {
        rememberWorkLocked(work)
        chapters[work.key] = value
        if (work.key !in updateBaseline) updateBaseline[work.key] = value.map { it.key }.toSet()
        persist()
    }

    suspend fun setTheme(value: String) = mutate {
        _theme.value = value
        persist()
    }

    suspend fun setPreferences(value: ReaderPreferences) = mutate {
        _preferences.value = value
        persist()
    }

    suspend fun setNotifications(value: Boolean) = mutate {
        _notifications.value = value
        persist()
    }

    suspend fun markUpdateRead(chapter: MangaChapter) = mutate {
        _updates.value =
            _updates.value.mapNotNull { (work, values) ->
                val remaining = values.filterNot { it.key == chapter.key }
                if (remaining.isEmpty()) null else work to remaining
            }
        persist()
    }

    suspend fun setFollowUpdates(workKey: String, value: Boolean) = mutate {
        _followUpdates.value =
            if (value) _followUpdates.value + workKey else _followUpdates.value - workKey
        persist()
    }

    suspend fun clearCache() =
        withContext(Dispatchers.IO) {
            awaitReady()
            // Rename under the same lock used when committing reader cache files.
            val detached =
                lock.withLock {
                    File(context.cacheDir, "old-images-${UUID.randomUUID()}").also { target ->
                        if (cache.exists()) check(cache.renameTo(target)) { "暂时无法清理缓存" }
                        cache.mkdirs()
                    }
                }
            scope.launch { detached.deleteRecursively() }
            Unit
        }

    suspend fun downloadWork(work: MangaWork) {
        val epoch = mutate { workEpoch(work.key) }
        val value = engine.chapters(source(work.sourceId), work)
        enqueue(work, value, epoch)
    }

    suspend fun downloadChapters(work: MangaWork, chapters: List<MangaChapter>) {
        val epoch = mutate { workEpoch(work.key) }
        enqueue(work, chapters, epoch)
    }

    private suspend fun enqueue(work: MangaWork, value: List<MangaChapter>, epoch: Long) = mutate {
        check(workEpoch(work.key) == epoch) { "作品已从书架移除，请重新发起下载" }
        source(work.sourceId)
        val available =
            value
                .filter { it.workKey == work.key && it.access == "available" }
                .distinctBy { it.key }
        require(available.isNotEmpty()) { "没有可下载的免费章节；付费或受限章节不能离线下载" }
        addShelfLocked(work)
        chapters[work.key] =
            (chapters[work.key].orEmpty() + value).distinctBy { it.key }.sortedBy { it.ordinal }
        val entries = _downloads.value.toMutableList()
        available.forEach { chapter ->
            val index = entries.indexOfFirst { it.chapter.key == chapter.key }
            if (index < 0) entries.add(DownloadEntry(UUID.randomUUID().toString(), work, chapter))
            else if (entries[index].state in setOf("failed", "paused", "cancelled"))
                entries[index] = entries[index].copy(state = "queued", error = "")
        }
        _downloads.value = entries
        persist()
        scheduleLocked()
    }

    fun requestPauseActiveDownloads(reason: String) {
        scope.launch { runCatching { pauseActiveDownloads(reason) } }
    }

    suspend fun pauseActiveDownloads(reason: String) = mutate {
        _downloads.value =
            _downloads.value.map {
                if (it.state in setOf("queued", "running")) {
                    jobs.remove(it.id)?.cancel()
                    tokens.remove(it.id)
                    it.copy(state = "paused", error = reason)
                } else it
            }
        serviceRequested = false
        persist()
    }

    suspend fun pauseDownload(id: String) = transition(id, "paused")

    suspend fun resumeDownload(id: String) = transition(id, "queued")

    suspend fun cancelDownload(id: String) = deleteDownload(id)

    suspend fun deleteDownload(id: String) = mutate { deleteDownloadLocked(id) }

    private fun deleteDownloadLocked(id: String) {
        jobs.remove(id)?.cancel()
        tokens.remove(id)
        _downloads.value = _downloads.value.filterNot { it.id == id }
        manifests.remove(id)
        persist()
        val original = File(offline, id)
        val detached = File(trash, UUID.randomUUID().toString())
        if (original.exists()) {
            if (original.renameTo(detached)) scope.launch { detached.deleteRecursively() }
            else scope.launch { original.deleteRecursively() }
        }
        scheduleLocked()
    }

    suspend fun retryDownload(id: String) = transition(id, "queued")

    private suspend fun transition(id: String, state: String) = mutate {
        val entry = _downloads.value.firstOrNull { it.id == id } ?: return@mutate
        if (entry.state == "completed") {
            if (state == "cancelled") deleteDownloadLocked(id)
            return@mutate
        }
        if (state == "queued") {
            source(entry.work.sourceId)
            addShelfLocked(entry.work)
        }
        jobs.remove(id)?.cancel()
        tokens.remove(id)
        _downloads.value =
            _downloads.value.map { if (it.id == id) it.copy(state = state, error = "") else it }
        persist()
        scheduleLocked()
    }

    private fun scheduleLocked() {
        val activeWorks =
            _downloads.value.filter { jobs.containsKey(it.id) }.map { it.work.key }.toSet()
        workImageSlots.keys.retainAll(activeWorks)
        while (jobs.size < DownloadPolicy.MAX_CHAPTERS) {
            val active = _downloads.value.filter { jobs.containsKey(it.id) }
            val next =
                DownloadPolicy.next(_downloads.value.filterNot { jobs.containsKey(it.id) }, active)
                    ?: break
            val token = UUID.randomUUID().toString()
            tokens[next.id] = token
            val workSlots =
                workImageSlots.getOrPut(next.work.key) {
                    Semaphore(
                        imageLimit(_sources.value.firstOrNull { it.id == next.work.sourceId }?.kind)
                    )
                }
            val job =
                scope.launch(start = CoroutineStart.LAZY) { runDownload(next, token, workSlots) }
            jobs[next.id] = job
            job.start()
        }
        val active = _downloads.value.any { it.state == "queued" || it.state == "running" }
        if (active && !serviceRequested) {
            serviceRequested = true
            try {
                context.startForegroundService(Intent(context, DownloadService::class.java))
            } catch (_: RuntimeException) {
                serviceRequested =
                    false /* Android may restrict background starts; foreground UI still downloads. */
            }
        } else if (!active) serviceRequested = false
    }

    private fun current(id: String, token: String) {
        if (tokens[id] != token || _downloads.value.none { it.id == id })
            throw CancellationException()
    }

    private suspend fun updateDownload(
        id: String,
        token: String,
        transform: (DownloadEntry) -> DownloadEntry,
    ) =
        lock.withLock {
            current(id, token)
            _downloads.value = _downloads.value.map { if (it.id == id) transform(it) else it }
            persist()
        }

    private suspend fun runDownload(initial: DownloadEntry, token: String, workSlots: Semaphore) {
        try {
            updateDownload(initial.id, token) { it.copy(state = "running", error = "") }
            val source = source(initial.work.sourceId)
            val existing = manifests[initial.id]
            // A complete saved page list is usable without network discovery; refresh URLs only for
            // unfinished work.
            val pages = retry { engine.pages(source, initial.chapter) }
            require(pages.isNotEmpty()) { "章节没有可下载的页面" }
            var manifest =
                Manifest(
                    pages,
                    existing
                        ?.entries
                        .orEmpty()
                        .filter { (index, saved) ->
                            pages.getOrNull(index) != null &&
                                validPage(File(offline, initial.id), saved)
                        }
                        .mapValues { (index, saved) -> saved.copy(page = pages[index]) },
                )
            lock.withLock {
                current(initial.id, token)
                saveManifest(initial.id, manifest)
            }
            updateDownload(initial.id, token) {
                it.copy(completed = manifest.entries.size, total = pages.size)
            }
            val pending = pages.indices.filterNot { manifest.entries.containsKey(it) }
            val cursor = AtomicInteger()
            // A small worker pool avoids one coroutine/buffer per page in long chapters.
            // coroutineScope joins all workers and cancels siblings on failure or pause.
            coroutineScope {
                repeat(minOf(imageLimit(source.kind), pending.size)) {
                    launch {
                        while (true) {
                            ensureActive()
                            val index = pending.getOrNull(cursor.getAndIncrement()) ?: break
                            val page = pages[index]
                            workSlots.withPermit {
                                retry {
                                    background.withPermit {
                                        val bytes =
                                            cachedImageBytes(initial.work, page)
                                                ?: run {
                                                    while (readingWaiters.get() > 0) delay(30)
                                                    network.withPermit {
                                                        engine.imageBytes(source, page)
                                                    }
                                                }
                                        require(bytes.isNotEmpty()) { "图片数据为空" }
                                        val filename = "$index.image"
                                        val saved =
                                            StoredPage(page, filename, digest(bytes), bytes.size)
                                        // Hold the permit through disk commit so slow storage
                                        // cannot accumulate more full images in memory.
                                        lock.withLock {
                                            current(initial.id, token)
                                            val folder =
                                                File(offline, initial.id).apply { mkdirs() }
                                            atomicWrite(File(folder, filename), bytes)
                                            appendProgress(initial.id, index, saved)
                                            manifest =
                                                manifest.copy(
                                                    entries = manifest.entries + (index to saved)
                                                )
                                            manifests[initial.id] = manifest
                                            _downloads.value =
                                                _downloads.value.map {
                                                    if (it.id == initial.id)
                                                        it.copy(
                                                            completed = manifest.entries.size,
                                                            total = pages.size,
                                                        )
                                                    else it
                                                }
                                            // The durable journal recovers progress without
                                            // rewriting the entire library for every image.
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
            lock.withLock {
                current(initial.id, token)
                saveManifest(initial.id, manifest)
            }
            updateDownload(initial.id, token) {
                it.copy(state = "completed", completed = pages.size, total = pages.size, error = "")
            }
        } catch (_: CancellationException) {} catch (error: Throwable) {
            lock.withLock {
                if (tokens[initial.id] == token) {
                    _downloads.value =
                        _downloads.value.map {
                            if (it.id == initial.id)
                                it.copy(state = "failed", error = error.message ?: "下载失败")
                            else it
                        }
                    runCatching { persist() }
                    if (_notifications.value)
                        DownloadService.notifyError(
                            context,
                            initial.work.title,
                            error.message ?: "下载失败",
                        )
                }
            }
        } finally {
            lock.withLock {
                if (tokens[initial.id] == token) {
                    tokens.remove(initial.id)
                    jobs.remove(initial.id)
                }
                scheduleLocked()
            }
        }
    }

    private suspend fun <T> retry(operation: suspend () -> T): T {
        var last: Throwable? = null
        repeat(3) { attempt ->
            currentCoroutineContext().ensureActive()
            try {
                return operation()
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                last = error
                if (attempt < 2) delay(750L shl attempt)
            }
        }
        throw last ?: IllegalStateException("下载失败")
    }

    fun offlinePages(chapter: MangaChapter): List<MangaPage> {
        val task =
            _downloads.value.firstOrNull {
                it.chapter.key == chapter.key && it.state == "completed"
            } ?: return emptyList()
        val manifest = manifests[task.id] ?: return emptyList()
        return if (manifest.entries.size == manifest.pages.size) manifest.pages else emptyList()
    }

    suspend fun offlineImageFile(chapter: MangaChapter, index: Int): File? =
        withContext(Dispatchers.IO) {
            awaitReady()
            val task =
                _downloads.value.firstOrNull {
                    it.chapter.key == chapter.key && it.state == "completed"
                } ?: return@withContext null
            val saved = manifests[task.id]?.entries?.get(index) ?: return@withContext null
            val folder = File(offline, task.id)
            if (validPage(folder, saved)) File(folder, saved.filename) else null
        }

    suspend fun imageFile(
        work: MangaWork,
        page: MangaPage,
        chapter: MangaChapter,
        pageIndex: Int,
    ): File =
        withContext(Dispatchers.IO) {
            awaitReady()
            offlineImageFile(chapter, pageIndex)?.let {
                return@withContext it
            }
            val cached = readingCacheFile(work, page)
            if (cached.exists() && cached.length() > 0) {
                cached.setLastModified(System.currentTimeMillis())
                return@withContext cached
            }
            readingWaiters.incrementAndGet()
            val bytes =
                try {
                    network.withPermit { engine.imageBytes(source(work.sourceId), page) }
                } finally {
                    readingWaiters.decrementAndGet()
                }
            lock.withLock {
                cache.mkdirs()
                atomicWrite(cached, bytes)
                trimCacheLocked(cached.name)
            }
            cached
        }

    suspend fun checkUpdates(): List<Pair<MangaWork, List<MangaChapter>>> =
        withContext(Dispatchers.IO) {
            awaitReady()
            val works =
                (_shelf.value.flatMap { it.works } + _knownWorks.value)
                    .filter { it.key in _followUpdates.value }
                    .distinctBy { it.key }
            var succeeded = 0
            val failures = mutableListOf<Throwable>()
            for (work in works) {
                try {
                    val fresh = engine.chapters(source(work.sourceId), work)
                    mutate {
                        if (work.key !in _followUpdates.value) return@mutate
                        val before = updateBaseline[work.key]
                        val new =
                            if (before == null) emptyList() else fresh.filter { it.key !in before }
                        val unread =
                            _updates.value
                                .firstOrNull { it.first.key == work.key }
                                ?.second
                                .orEmpty()
                        val combined = (unread + new).distinctBy { it.key }
                        _updates.value =
                            _updates.value.filterNot { it.first.key == work.key } +
                                if (combined.isEmpty()) emptyList() else listOf(work to combined)
                        // Keep every observed chapter in the baseline if a source temporarily omits
                        // old entries.
                        updateBaseline[work.key] = before.orEmpty() + fresh.map { it.key }
                        chapters[work.key] = fresh
                        _updateErrors.value = _updateErrors.value - work.key
                        persist() // Commit the observation before delivering a reminder, preventing
                        // duplicates on recovery.
                        if (_notifications.value && new.isNotEmpty())
                            DownloadService.notifyUpdates(context, work.title, new)
                    }
                    succeeded++
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    failures.add(error)
                    mutate {
                        _updateErrors.value =
                            _updateErrors.value + (work.key to (error.message ?: "检查更新失败"))
                        persist()
                    }
                }
            }
            if (works.isNotEmpty() && succeeded == 0 && failures.isNotEmpty())
                throw failures.first()
            _updates.value
        }

    private fun trimCacheLocked(protected: String? = null) {
        val files = cache.listFiles().orEmpty().filter { it.isFile && it.name.endsWith(".image") }
        var bytes = files.sumOf { it.length() }
        for (file in files.sortedBy { it.lastModified() }) {
            if (bytes <= 256L * 1024 * 1024) break
            if (file.name != protected) {
                val length = file.length()
                if (file.delete()) bytes -= length
            }
        }
    }

    private fun validPage(folder: File, page: StoredPage): Boolean =
        runCatching {
                val file = File(folder, page.filename)
                page.filename.matches(Regex("[0-9]+\\.image")) &&
                    file.length() == page.bytes.toLong() &&
                    digest(file.readBytes()) == page.digest
            }
            .getOrDefault(false)

    private fun readingCacheFile(work: MangaWork, page: MangaPage) =
        File(
            cache,
            digest((work.key + "|" + page.url + "|" + page.encoding).toByteArray()) + ".image",
        )

    private fun cachedImageBytes(work: MangaWork, page: MangaPage): ByteArray? =
        runCatching {
                val file = readingCacheFile(work, page)
                if (file.length() !in 1..64L * 1024 * 1024) null
                else file.readBytes().takeIf { SourceParsing.validImage(it) }
            }
            .getOrNull()

    private fun storedPageJson(index: Int, page: StoredPage) =
        JSONObject()
            .put("index", index)
            .put("page", pageJson(page.page))
            .put("filename", page.filename)
            .put("digest", page.digest)
            .put("bytes", page.bytes)

    private fun readStoredPage(json: JSONObject) =
        StoredPage(
            readPage(json.getJSONObject("page")),
            json.getString("filename"),
            json.getString("digest"),
            json.getInt("bytes"),
        )

    // Append a fixed-size durable record instead of rewriting the growing full manifest.
    // Leading newlines isolate a torn final record from subsequent retries after an I/O failure.
    private fun appendProgress(id: String, index: Int, page: StoredPage) {
        val record = "\n" + storedPageJson(index, page).toString() + "\n"
        FileOutputStream(File(File(offline, id), "progress.jsonl"), true).use {
            it.write(record.toByteArray())
            it.fd.sync()
        }
    }

    private fun saveManifest(id: String, manifest: Manifest) {
        val json =
            JSONObject()
                .put("version", 1)
                .put("decoded", true)
                .put("pages", array(manifest.pages) { pageJson(it) })
                .put(
                    "entries",
                    array(manifest.entries.entries.sortedBy { it.key }) {
                        storedPageJson(it.key, it.value)
                    },
                )
        File(offline, id).mkdirs()
        atomicWrite(File(File(offline, id), "manifest.json"), json.toString().toByteArray())
        File(File(offline, id), "progress.jsonl").delete()
        manifests[id] = manifest
    }

    private fun load() {
        if (stateFile.baseFile.exists() || File(stateFile.baseFile.path + ".bak").exists()) {
            val data =
                JSONObject(stateFile.openRead().use { it.readBytes().toString(Charsets.UTF_8) })
            val savedSources =
                data.optJSONArray("sources").objects().map {
                    MangaSource(
                        it.getString("id"),
                        it.getString("name"),
                        it.getString("baseUrl"),
                        it.getString("kind"),
                        it.optBoolean("enabled", true),
                        it.optBoolean("custom", false),
                    )
                }
            _sources.value =
                savedSources +
                    engine.builtins.filter { builtin -> savedSources.none { it.id == builtin.id } }
            _shelf.value =
                data.optJSONArray("shelf").objects().map {
                    ShelfEntry(
                        it.getString("id"),
                        it.getString("title"),
                        it.optJSONArray("works").objects().map(::readWork),
                        it.getString("preferredKey"),
                        it.optLong("addedAt"),
                    )
                }
            _knownWorks.value = data.optJSONArray("works").objects().map(::readWork)
            _history.value =
                data.optJSONArray("history").objects().map {
                    ReadingProgress(
                        it.getString("workKey"),
                        it.getString("chapterUrl"),
                        it.getString("chapterTitle"),
                        it.optInt("page"),
                        it.optDouble("offset", 0.0).toFloat(),
                        it.optLong("updatedAt"),
                    )
                }
            _downloads.value =
                data.optJSONArray("downloads").objects().map {
                    DownloadEntry(
                        it.getString("id"),
                        readWork(it.getJSONObject("work")),
                        readChapter(it.getJSONObject("chapter")),
                        DownloadPolicy.restoredState(it.optString("state", "queued")),
                        it.optInt("completed"),
                        it.optInt("total"),
                        it.optString("error"),
                    )
                }
            _theme.value = data.optString("theme", "system")
            _notifications.value = data.optBoolean("notifications", false)
            data.optJSONObject("preferences")?.let {
                _preferences.value =
                    ReaderPreferences(
                        it.optString("mode", "scroll"),
                        it.optBoolean("rtl"),
                        it.optString("background", "system"),
                    )
            }
            _followUpdates.value = data.optJSONArray("followUpdates").strings().toSet()
            _updates.value =
                data.optJSONArray("updates").objects().map {
                    readWork(it.getJSONObject("work")) to
                        it.optJSONArray("chapters").objects().map(::readChapter)
                }
            data.optJSONObject("updateErrors")?.let { map ->
                _updateErrors.value = map.keys().asSequence().associateWith { map.getString(it) }
            }
            data.optJSONObject("chapters")?.let { map ->
                map.keys().forEach { key ->
                    chapters[key] = map.optJSONArray(key).objects().map(::readChapter)
                }
            }
            data.optJSONObject("baseline")?.let { map ->
                map.keys().forEach { key ->
                    updateBaseline[key] = map.optJSONArray(key).strings().toSet()
                }
            }
        }
        if (_sources.value.isEmpty()) _sources.value = engine.builtins
        _sources.value = BuiltinSourcePolicy.migrate(_sources.value)
        val retiredIDs = _sources.value.filter(BuiltinSourcePolicy::isRetired).map { it.id }.toSet()
        _downloads.value =
            _downloads.value.map { task ->
                if (task.work.sourceId in retiredIDs && task.state in setOf("queued", "running"))
                    task.copy(state = "paused", error = "来源已停用或删除")
                else task
            }
        trimCacheLocked()
        _downloads.value.forEach { task ->
            runCatching {
                val data =
                    JSONObject(
                        AtomicFile(File(File(offline, task.id), "manifest.json")).openRead().use {
                            it.readBytes().toString(Charsets.UTF_8)
                        }
                    )
                val pages = data.optJSONArray("pages").objects().map(::readPage)
                val entries =
                    data
                        .optJSONArray("entries")
                        .objects()
                        .associate { it.getInt("index") to readStoredPage(it) }
                        .filter { (index, saved) ->
                            index in pages.indices &&
                                saved.page == pages[index] &&
                                validPage(File(offline, task.id), saved)
                        }
                        .toMutableMap()
                val journal = File(File(offline, task.id), "progress.jsonl")
                if (journal.exists())
                    journal.forEachLine { line ->
                        runCatching {
                            val record = JSONObject(line)
                            val index = record.getInt("index")
                            val saved = readStoredPage(record)
                            if (
                                index in pages.indices &&
                                    saved.page == pages[index] &&
                                    validPage(File(offline, task.id), saved)
                            )
                                entries[index] = saved
                        }
                    }
                manifests[task.id] = Manifest(pages, entries)
            }
        }
        _downloads.value =
            _downloads.value.map { task ->
                val manifest = manifests[task.id]
                val count = manifest?.entries?.size ?: 0
                if (
                    task.state == "completed" &&
                        (manifest == null || count != task.total || count == 0)
                )
                    task.copy(state = "failed", completed = count, error = "离线文件缺失或损坏，请重试下载")
                else task.copy(completed = count)
            }
        persist()
    }

    private fun persist() {
        val data =
            JSONObject()
                .put("version", 1)
                .put(
                    "sources",
                    array(_sources.value) {
                        JSONObject()
                            .put("id", it.id)
                            .put("name", it.name)
                            .put("baseUrl", it.baseUrl)
                            .put("kind", it.kind)
                            .put("enabled", it.enabled)
                            .put("custom", it.custom)
                    },
                )
                .put(
                    "shelf",
                    array(_shelf.value) {
                        JSONObject()
                            .put("id", it.id)
                            .put("title", it.title)
                            .put("works", array(it.works, ::workJson))
                            .put("preferredKey", it.preferredKey)
                            .put("addedAt", it.addedAt)
                    },
                )
                .put("works", array(_knownWorks.value, ::workJson))
                .put(
                    "history",
                    array(_history.value) {
                        JSONObject()
                            .put("workKey", it.workKey)
                            .put("chapterUrl", it.chapterUrl)
                            .put("chapterTitle", it.chapterTitle)
                            .put("page", it.page)
                            .put("offset", it.offset)
                            .put("updatedAt", it.updatedAt)
                    },
                )
                .put(
                    "downloads",
                    array(_downloads.value) {
                        JSONObject()
                            .put("id", it.id)
                            .put("work", workJson(it.work))
                            .put("chapter", chapterJson(it.chapter))
                            .put("state", it.state)
                            .put("completed", it.completed)
                            .put("total", it.total)
                            .put("error", it.error)
                    },
                )
                .put("theme", _theme.value)
                .put("notifications", _notifications.value)
                .put(
                    "preferences",
                    JSONObject()
                        .put("mode", _preferences.value.mode)
                        .put("rtl", _preferences.value.rtl)
                        .put("background", _preferences.value.background),
                )
                .put("followUpdates", JSONArray(_followUpdates.value.toList()))
                .put(
                    "updates",
                    array(_updates.value) {
                        JSONObject()
                            .put("work", workJson(it.first))
                            .put("chapters", array(it.second, ::chapterJson))
                    },
                )
                .put("updateErrors", JSONObject(_updateErrors.value))
                .put(
                    "chapters",
                    JSONObject().apply {
                        chapters.forEach { (key, value) -> put(key, array(value, ::chapterJson)) }
                    },
                )
                .put(
                    "baseline",
                    JSONObject().apply {
                        updateBaseline.forEach { (key, value) ->
                            put(key, JSONArray(value.toList()))
                        }
                    },
                )
        atomicWrite(stateFile.baseFile, data.toString().toByteArray())
    }

    companion object {
        @Volatile private var instance: MangaRepository? = null

        fun get(context: Context): MangaRepository =
            instance
                ?: synchronized(this) {
                    instance
                        ?: MangaRepository(
                                context.applicationContext,
                                SourceEngine(context.applicationContext),
                            )
                            .also { instance = it }
                }

        private fun digest(data: ByteArray) =
            MessageDigest.getInstance("SHA-256").digest(data).joinToString("") { "%02x".format(it) }

        private fun atomicWrite(file: File, bytes: ByteArray) {
            file.parentFile?.mkdirs()
            val atomic = AtomicFile(file)
            val output = atomic.startWrite()
            try {
                output.write(bytes)
                atomic.finishWrite(output)
            } catch (error: Throwable) {
                atomic.failWrite(output)
                throw error
            }
        }

        private fun <T> array(items: Iterable<T>, block: (T) -> JSONObject) =
            JSONArray().apply { items.forEach { put(block(it)) } }

        private fun JSONArray?.objects(): List<JSONObject> =
            if (this == null) emptyList() else (0 until length()).map { getJSONObject(it) }

        private fun JSONArray?.strings(): List<String> =
            if (this == null) emptyList() else (0 until length()).map { getString(it) }

        private fun workJson(w: MangaWork) =
            JSONObject()
                .put("sourceId", w.sourceId)
                .put("url", w.url)
                .put("title", w.title)
                .put("cover", w.cover)
                .put("author", w.author)
                .put("summary", w.summary)

        private fun readWork(o: JSONObject) =
            MangaWork(
                o.getString("sourceId"),
                o.getString("url"),
                o.getString("title"),
                o.optString("cover"),
                o.optString("author"),
                o.optString("summary"),
            )

        private fun chapterJson(c: MangaChapter) =
            JSONObject()
                .put("workKey", c.workKey)
                .put("url", c.url)
                .put("title", c.title)
                .put("ordinal", c.ordinal)
                .put("access", c.access)

        private fun readChapter(o: JSONObject) =
            MangaChapter(
                o.getString("workKey"),
                o.getString("url"),
                o.getString("title"),
                o.getInt("ordinal"),
                o.optString("access", "available"),
            )

        private fun pageJson(p: MangaPage) =
            JSONObject()
                .put("url", p.url)
                .put("referer", p.referer ?: JSONObject.NULL)
                .put("encoding", p.encoding ?: JSONObject.NULL)

        private fun readPage(o: JSONObject) =
            MangaPage(
                o.getString("url"),
                if (o.isNull("referer")) null else o.optString("referer"),
                if (o.isNull("encoding")) null else o.optString("encoding"),
            )
    }
}
