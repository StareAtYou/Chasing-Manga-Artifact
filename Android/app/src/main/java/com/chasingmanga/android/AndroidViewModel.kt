package com.chasingmanga.android

import android.app.Application
import androidx.compose.runtime.*
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collectLatest

sealed interface Destination {
    data class Work(val work: MangaWork) : Destination

    data class Chapters(val work: MangaWork) : Destination

    data class Reader(val work: MangaWork, val chapter: MangaChapter) : Destination

    data class Column(val source: MangaSource, val title: String, val url: String = "") :
        Destination

    data object Sources : Destination

    data object Settings : Destination

    data object History : Destination

    data class Downloads(val workKey: String? = null) : Destination
}

class MangaViewModel(application: Application) : AndroidViewModel(application) {
    val repo = MangaRepository.get(application)
    val engine = repo.engine
    var tab by mutableIntStateOf(0)
    val path = mutableStateListOf<Destination>()
    var message by mutableStateOf<String?>(null)
    var busy by mutableStateOf(false)
    val opened = mutableStateMapOf<String, MangaWork>()
    val chapters = mutableStateMapOf<String, List<MangaChapter>>()
    val catalogs = mutableStateMapOf<String, MangaCatalog>()
    val sourceErrors = mutableStateMapOf<String, String>()
    val sourceLoading = mutableStateMapOf<String, Boolean>()
    val searchResults = mutableStateListOf<MangaWork>()
    var searching by mutableStateOf(false)
    var query by mutableStateOf("")
    var scopeIds by mutableStateOf<Set<String>?>(null)
    var updates by mutableStateOf<List<Pair<MangaWork, List<MangaChapter>>>>(emptyList())
    private var searchJob: Job? = null
    var followed by mutableStateOf<Set<String>>(emptySet())

    init {
        viewModelScope.launch { repo.followUpdates.collectLatest { followed = it } }
        viewModelScope.launch { repo.updates.collectLatest { updates = it } }
        viewModelScope.launch {
            repo.awaitReady()
            repo.knownWorks.value.forEach { opened[it.key] = it }
        }
    }

    fun launch(block: suspend CoroutineScope.() -> Unit) =
        viewModelScope.launch {
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                message = e.localizedMessage ?: "操作未完成，请重试"
            }
        }

    fun back() {
        if (path.isNotEmpty()) path.removeAt(path.lastIndex)
    }

    fun source(work: MangaWork) =
        repo.sources.value.firstOrNull { it.id == work.sourceId }
            ?: engine.builtins.firstOrNull { it.id == work.sourceId }
            ?: MangaSource(work.sourceId, "已删除来源", work.url, "generic", false)

    fun sourceName(id: String) =
        repo.sources.value.firstOrNull { it.id == id }?.name
            ?: engine.builtins.firstOrNull { it.id == id }?.name
            ?: "已删除来源"

    fun entry(work: MangaWork) =
        repo.shelf.value.firstOrNull { e -> e.works.any { it.key == work.key } }

    fun openDetails(work: MangaWork) {
        opened[work.key] = work
        path.add(Destination.Work(work))
        launch {
            val detail = runCatching { engine.details(source(work), work.url) }.getOrDefault(work)
            opened[detail.key] = detail
            repo.rememberWork(detail)
            loadChapters(detail)
        }
    }

    suspend fun loadChapters(work: MangaWork): List<MangaChapter> {
        chapters[work.key]?.let {
            return it
        }
        val cached = repo.cachedChapters(work)
        return try {
            engine.chapters(source(work), work).also {
                chapters[work.key] = it
                repo.rememberChapters(work, it)
            }
        } catch (e: Exception) {
            if (cached.isEmpty()) throw e else cached.also { chapters[work.key] = it }
        }
    }

    fun read(work: MangaWork, chapter: MangaChapter? = null) {
        launch {
            busy = true
            try {
                val directory = loadChapters(work)
                val progress = repo.history.value.firstOrNull { it.workKey == work.key }
                val target =
                    chapter
                        ?: directory.firstOrNull { it.url == progress?.chapterUrl }
                        ?: directory.firstOrNull()
                if (target == null) {
                    message = "此来源尚未取得章节，请检查来源解析"
                    return@launch
                }
                entry(work)?.let { repo.prefer(it.id, work.key) }
                path.add(Destination.Reader(work, target))
            } finally {
                busy = false
            }
        }
    }

    fun refreshCatalogs(force: Boolean = false) {
        repo.sources.value.filter { it.enabled }.forEach { refreshSource(it, force) }
    }

    fun refreshSource(source: MangaSource, force: Boolean = true) {
        if (sourceLoading[source.id] == true || (!force && catalogs.containsKey(source.id))) return
        launch {
            sourceLoading[source.id] = true
            sourceErrors.remove(source.id)
            try {
                catalogs[source.id] = engine.catalog(source)
            } catch (e: Exception) {
                sourceErrors[source.id] = e.localizedMessage ?: "读取失败"
            } finally {
                sourceLoading[source.id] = false
            }
        }
    }

    fun inspectSource(source: MangaSource) {
        launch {
            sourceLoading[source.id] = true
            sourceErrors.remove(source.id)
            try {
                val works = engine.browse(source)
                catalogs[source.id] =
                    runCatching { engine.catalog(source) }
                        .getOrElse {
                            MangaCatalog(emptyList(), listOf(MangaSection("来源浏览", works)))
                        }
                val sample = works.firstOrNull()?.title
                if (sample == null) sourceErrors[source.id] = "浏览：未返回作品，尚不能验证搜索"
                else
                    try {
                        engine.search(source, sample)
                    } catch (e: Exception) {
                        sourceErrors[source.id] = "浏览已通过；搜索：${e.localizedMessage}"
                    }
            } catch (e: Exception) {
                sourceErrors[source.id] = "浏览：${e.localizedMessage}"
            } finally {
                sourceLoading[source.id] = false
            }
        }
    }

    fun search(value: String = query) {
        query = value
        searchJob?.cancel()
        searchResults.clear()
        sourceErrors.clear()
        if (value.isBlank()) {
            searching = false
            return
        }
        searchJob = launch {
            delay(300)
            searching = true
            try {
                coroutineScope {
                    repo.sources.value
                        .filter { it.enabled && (scopeIds == null || it.id in scopeIds!!) }
                        .map { source ->
                            async {
                                try {
                                    val result = engine.search(source, value)
                                    searchResults.addAll(
                                        result.filter { w ->
                                            searchResults.none { it.key == w.key }
                                        }
                                    )
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (e: Exception) {
                                    sourceErrors[source.id] = e.localizedMessage ?: "搜索失败"
                                }
                            }
                        }
                        .awaitAll()
                }
            } finally {
                searching = false
            }
        }
    }

    fun setScope(ids: Set<String>?) {
        scopeIds = ids
        search()
    }

    fun follow(work: MangaWork, value: Boolean) {
        launch { repo.setFollowUpdates(work.key, value) }
    }

    fun checkUpdates() {
        launch {
            busy = true
            try {
                updates = repo.checkUpdates()
                chapters.keys.toList().forEach { key ->
                    repo.knownWork(key)?.let { work ->
                        val fresh = repo.cachedChapters(work)
                        if (fresh.isNotEmpty()) chapters[key] = fresh
                    }
                }
            } finally {
                busy = false
            }
        }
    }
}
