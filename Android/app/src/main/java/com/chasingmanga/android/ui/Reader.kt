@file:OptIn(
    androidx.compose.foundation.ExperimentalFoundationApi::class,
    kotlinx.coroutines.FlowPreview::class,
)

package com.chasingmanga.android.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapRegionDecoder
import android.graphics.Rect
import android.util.LruCache
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.pager.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.*
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.chasingmanga.android.*
import java.io.File
import kotlin.math.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

private data class PageAsset(val file: File, val width: Int, val height: Int) {
    val slices: Int
        get() = ceil(height.toDouble() / 2048).toInt().coerceAtLeast(1)
}

private data class ReaderItem(
    val chapter: MangaChapter,
    val page: MangaPage,
    val pageIndex: Int,
    val slice: Int = 0,
) {
    val assetKey = "${chapter.key}:$pageIndex"
    val key = "$assetKey:$slice"
}

private class ReaderSession(
    val vm: MangaViewModel,
    val work: MangaWork,
    val scope: CoroutineScope,
) {
    val loaded = mutableStateListOf<MangaChapter>()
    val pages = mutableStateMapOf<String, List<MangaPage>>()
    val assets = mutableStateMapOf<String, PageAsset>()
    val errors = mutableStateMapOf<String, String>()
    private val chapterJobs = mutableMapOf<String, Job>()
    private val assetJobs = mutableMapOf<String, Job>()
    val slices = SliceCache(scope)
    val pagerRows by derivedStateOf {
        loaded.flatMap { chapter ->
            pages[chapter.key].orEmpty().mapIndexed { index, page ->
                ReaderItem(chapter, page, index)
            }
        }
    }
    val rows by derivedStateOf {
        buildList {
            for (row in pagerRows) {
                add(row)
                val count = assets[row.assetKey]?.slices ?: 1
                for (slice in 1 until count) add(row.copy(slice = slice))
            }
        }
    }
    val rowIndices by derivedStateOf { rows.withIndex().associate { it.value.key to it.index } }

    private fun discard(chapter: MangaChapter) {
        loaded.remove(chapter)
        val oldPages = pages.remove(chapter.key).orEmpty()
        for (index in oldPages.indices) {
            val key = "${chapter.key}:$index"
            assetJobs[key]?.cancel()
            assets.remove(key)
            errors.remove(key)
        }
    }

    fun focus(chapter: MangaChapter, directory: List<MangaChapter>) {
        // A directory jump must not splice two unrelated runs together.
        val index = directory.indexOfFirst { it.key == chapter.key }
        if (index < 0) return
        val keep = directory.subList(max(0, index - 1), min(directory.size, index + 2))
        loaded.toList().filterNot { old -> keep.any { it.key == old.key } }.forEach(::discard)
    }

    // Calls for the same chapter share work. A slow previous chapter must never block the next one.
    suspend fun loadChapter(chapter: MangaChapter, edge: MangaChapter? = null) {
        if (pages.containsKey(chapter.key)) return
        chapterJobs[chapter.key]?.let {
            it.join()
            if (edge != null || pages.containsKey(chapter.key)) return
        }
        coroutineScope {
            chapterJobs[chapter.key] = coroutineContext.job
            errors.remove(chapter.key)
            try {
                val offline = vm.repo.offlinePages(chapter)
                val result =
                    if (offline.isNotEmpty()) offline
                    else withContext(Dispatchers.IO) { vm.engine.pages(vm.source(work), chapter) }
                require(result.isNotEmpty()) { "此章节没有可读取页面" }
                if (edge != null) {
                    val before = chapter.ordinal < edge.ordinal
                    val index = if (before) result.lastIndex else 0
                    val boundary = ReaderItem(chapter, result[index], index)
                    // Publish the seam at its measured height, especially when prepending long
                    // pages.
                    loadAsset(boundary)?.join()
                    assets[boundary.assetKey]?.let { asset ->
                        slices.warm(asset, if (before) asset.slices - 1 else 0)
                    }
                    if ((if (before) loaded.firstOrNull() else loaded.lastOrNull()) != edge) {
                        assets.remove(boundary.assetKey)
                        errors.remove(boundary.assetKey)
                        return@coroutineScope
                    }
                }
                pages[chapter.key] = result
                val insertion = loaded.indexOfFirst { it.ordinal > chapter.ordinal }
                if (insertion >= 0) loaded.add(insertion, chapter) else loaded.add(chapter)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                errors[chapter.key] = e.localizedMessage ?: "章节载入失败"
            } finally {
                chapterJobs.remove(chapter.key)
            }
        }
    }

    fun loadAsset(row: ReaderItem, checkFile: Boolean = false): Job? {
        val key = row.assetKey
        assetJobs[key]?.let {
            return it
        }
        val existing = assets[key]
        if (existing != null && !checkFile) return null
        errors.remove(key)
        val job =
            scope.launch(start = CoroutineStart.LAZY) {
                try {
                    if (existing != null && withContext(Dispatchers.IO) { existing.file.exists() })
                        return@launch
                    assets.remove(key)
                    assets[key] =
                        withContext(Dispatchers.IO) {
                            val file = vm.repo.imageFile(work, row.page, row.chapter, row.pageIndex)
                            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                            BitmapFactory.decodeFile(file.path, bounds)
                            require(bounds.outWidth > 0 && bounds.outHeight > 0) { "图片数据无法解码" }
                            PageAsset(file, bounds.outWidth, bounds.outHeight)
                        }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    errors[key] = e.localizedMessage ?: "图片载入失败"
                } finally {
                    assetJobs.remove(key)
                }
            }
        assetJobs[key] = job
        job.start()
        return job
    }

    fun prefetch(
        first: Int,
        last: Int,
        directory: List<MangaChapter>,
        readerScope: CoroutineScope,
    ) {
        val items = rows
        val firstChapter = items[first].chapter
        val lastChapter = items[last].chapter
        // Keep a small contiguous window without evicting any partially visible chapter.
        val start = loaded.indexOf(firstChapter)
        val end = loaded.indexOf(lastChapter)
        loaded.toList().forEachIndexed { index, chapter ->
            if (index < start - 2 || index > end + 2) discard(chapter)
        }
        fun prepare(edge: MangaChapter, delta: Int) {
            val position = directory.indexOfFirst { it.key == edge.key }
            if (position < 0) return
            val chapter = directory.getOrNull(position + delta) ?: return
            if (chapter.key !in errors && chapter.key !in chapterJobs)
                readerScope.launch { loadChapter(chapter, edge) }
        }
        // At most one extra chapter beyond either visible edge, even for one-page chapters.
        if (first <= 6 && firstChapter == loaded.first()) prepare(loaded.first(), -1)
        if (items.lastIndex - last <= 6 && lastChapter == loaded.last()) prepare(loaded.last(), 1)
        for (distance in 1..3) {
            for (index in listOf(last + distance, first - distance)) {
                val row = items.getOrNull(index) ?: continue
                if (row.assetKey in errors || row.chapter !in loaded) continue
                val asset = assets[row.assetKey]
                if (asset == null && assetJobs.size < 4) {
                    val job = loadAsset(row)
                    if (distance <= 2 && job != null)
                        readerScope.launch {
                            job.join()
                            assets[row.assetKey]?.let {
                                slices.warm(it, if (index < first) it.slices - 1 else 0)
                            }
                        }
                } else if (asset != null && distance <= 2) slices.warm(asset, row.slice)
            }
        }
    }
}

// Main-thread bookkeeping, with a shared, byte-bounded cache for visible and upcoming strips.
private class SliceCache(private val scope: CoroutineScope) {
    private data class Key(val asset: PageAsset, val slice: Int)

    private val budget = (Runtime.getRuntime().maxMemory() / 8).coerceAtMost(32L * 1024 * 1024)
    private val cache =
        object : LruCache<Key, Bitmap>(budget.toInt()) {
            override fun sizeOf(key: Key, value: Bitmap) = value.allocationByteCount
        }
    private val decoding = mutableMapOf<Key, Deferred<Result<Bitmap>>>()
    private val slots = Semaphore(2)

    fun cached(asset: PageAsset, slice: Int) = cache.get(Key(asset, slice))

    fun warm(asset: PageAsset, slice: Int) {
        if (decoding.size < 4 && cached(asset, slice) == null) request(Key(asset, slice))
    }

    suspend fun bitmap(asset: PageAsset, slice: Int): Bitmap =
        cached(asset, slice) ?: request(Key(asset, slice)).await().getOrThrow()

    private fun request(key: Key): Deferred<Result<Bitmap>> {
        decoding[key]?.let {
            return it
        }
        val task =
            scope.async(start = CoroutineStart.LAZY) {
                try {
                    val bitmap =
                        slots.withPermit {
                            withContext(Dispatchers.IO) {
                                decodeRegion(key.asset, key.slice).also { it.prepareToDraw() }
                            }
                        }
                    cache.put(key, bitmap)
                    Result.success(bitmap)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Result.failure<Bitmap>(e)
                } finally {
                    decoding.remove(key)
                }
            }
        decoding[key] = task
        task.start()
        return task
    }
}

@Composable
fun ReaderScreen(vm: MangaViewModel, work: MangaWork, initial: MangaChapter) {
    val preferences by vm.repo.preferences.collectAsState()
    val scope = rememberCoroutineScope { Dispatchers.Main.immediate }
    val session = remember(work.key, initial.key) { ReaderSession(vm, work, scope) }
    val directory = vm.chapters[work.key].orEmpty()
    var current by remember { mutableStateOf(initial) }
    var currentPage by remember { mutableIntStateOf(0) }
    var menu by remember { mutableStateOf(false) }
    var chapterMenu by remember { mutableStateOf(false) }
    var restoring by remember { mutableStateOf(true) }
    var navigationJob by remember { mutableStateOf<Job?>(null) }
    var switchingMode by remember { mutableStateOf(false) }
    var modeJob by remember { mutableStateOf<Job?>(null) }
    var modeGeneration by remember { mutableIntStateOf(0) }
    var navigating by remember { mutableStateOf(false) }
    var navigationGeneration by remember { mutableIntStateOf(0) }
    val listState = rememberLazyListState()
    val pagerState = rememberPagerState { session.pagerRows.size }
    val background =
        when (preferences.background) {
            "light" -> Color(0xFFF4F4F6)
            "dark" -> Color(0xFF111113)
            else -> MaterialTheme.colorScheme.background
        }
    val initialProgress = remember {
        vm.repo.history.value.firstOrNull { it.workKey == work.key && it.chapterUrl == initial.url }
    }
    val rows = session.rows
    val pagerRows = session.pagerRows
    var scale by remember { mutableFloatStateOf(1f) }
    var translation by remember { mutableStateOf(Offset.Zero) }
    LaunchedEffect(initial.key) {
        session.loadChapter(initial)
        if (session.loaded.isEmpty()) restoring = false
    }
    LaunchedEffect(
        session.loaded.size,
        session.assets.size,
        session.errors.toMap(),
        preferences.mode,
    ) {
        if (restoring && rows.isNotEmpty()) {
            val targetPage = initialProgress?.page ?: 0
            val index =
                rows
                    .indexOfFirst { it.chapter.key == initial.key && it.pageIndex == targetPage }
                    .coerceAtLeast(0)
            val target = rows[index]
            if (session.errors.containsKey(target.assetKey)) {
                // Keep the saved page visible even when its image cannot provide offset bounds.
                if (preferences.mode == "scroll") {
                    listState.scrollToItem(index)
                } else {
                    val pageIndex =
                        pagerRows.indexOfFirst {
                            it.chapter.key == target.chapter.key && it.pageIndex == target.pageIndex
                        }
                    if (pageIndex >= 0) pagerState.scrollToPage(pageIndex)
                }
                restoring = false
                return@LaunchedEffect
            }
            session.loadAsset(target)
            if (session.assets.containsKey(target.assetKey)) {
                val asset = session.assets[target.assetKey]!!
                val originalOffset = ((initialProgress?.offset ?: 0f) * asset.height).toInt()
                val slice = (originalOffset / 2048).coerceIn(0, asset.slices - 1)
                val rowIndex =
                    session.rows
                        .indexOfFirst {
                            it.chapter.key == initial.key &&
                                it.pageIndex == targetPage &&
                                it.slice == slice
                        }
                        .coerceAtLeast(0)
                val displayWidth = listState.layoutInfo.viewportSize.width.coerceAtLeast(1)
                val pixelOffset =
                    ((originalOffset % 2048) * displayWidth.toFloat() / asset.width).roundToInt()
                if (preferences.mode == "scroll") listState.scrollToItem(rowIndex, pixelOffset)
                val pageIndex =
                    pagerRows
                        .indexOfFirst {
                            it.chapter.key == initial.key && it.pageIndex == targetPage
                        }
                        .coerceAtLeast(0)
                if (preferences.mode == "paged" && pagerRows.isNotEmpty())
                    pagerState.scrollToPage(pageIndex)
                restoring = false
            }
        }
    }
    LaunchedEffect(listState, preferences.mode, directory) {
        if (preferences.mode != "scroll") return@LaunchedEffect
        // Observe position by stable keys. Indices can change before LazyColumn remeasures a
        // prepend.
        snapshotFlow {
                val visible = listState.layoutInfo.visibleItemsInfo
                val indices = session.rowIndices
                val first = visible.firstNotNullOfOrNull { indices[it.key] }
                val last = visible.asReversed().firstNotNullOfOrNull { indices[it.key] }
                if (restoring || switchingMode || navigating || first == null || last == null) null
                else Triple(first, last, session.rows)
            }
            .filterNotNull()
            .collect { (first, last, items) ->
                val row = items[first]
                current = row.chapter
                currentPage = row.pageIndex
                session.prefetch(first, last, directory, this)
            }
    }
    LaunchedEffect(listState, preferences.mode) {
        if (preferences.mode != "scroll") return@LaunchedEffect
        // Only disk writes wait for scrolling to settle.
        snapshotFlow {
                val layout = listState.layoutInfo
                val key = layout.visibleItemsInfo.firstOrNull()?.key
                val row = session.rowIndices[key]?.let { session.rows[it] }
                if (restoring || switchingMode || navigating || row == null) null
                else Triple(row, listState.firstVisibleItemScrollOffset, layout.viewportSize.width)
            }
            .debounce(180)
            .filterNotNull()
            .collect { (row, offset, width) ->
                val asset = session.assets[row.assetKey]
                val fraction =
                    if (asset != null)
                        (row.slice * 2048 +
                            offset.toFloat() * asset.width / width.coerceAtLeast(1)) / asset.height
                    else 0f
                vm.repo.saveProgress(
                    ReadingProgress(
                        work.key,
                        row.chapter.url,
                        row.chapter.title,
                        row.pageIndex,
                        fraction.coerceIn(0f, .999999f),
                    )
                )
            }
    }
    LaunchedEffect(pagerState, preferences.mode) {
        if (preferences.mode == "paged")
            snapshotFlow {
                    Triple(
                        pagerState.settledPage,
                        session.loaded.size,
                        restoring || switchingMode || navigating,
                    )
                }
                .collect { (index, _, isRestoring) ->
                    val all = session.pagerRows
                    val row = all.getOrNull(index) ?: return@collect
                    if (!isRestoring) {
                        current = row.chapter
                        currentPage = row.pageIndex
                        vm.repo.saveProgress(
                            ReadingProgress(
                                work.key,
                                row.chapter.url,
                                row.chapter.title,
                                row.pageIndex,
                            )
                        )
                        if (index >= all.lastIndex - 1) {
                            val last = session.loaded.lastOrNull()
                            val next =
                                directory.getOrNull(
                                    directory.indexOfFirst { it.key == last?.key } + 1
                                )
                            if (next != null) session.loadChapter(next)
                        }
                    }
                }
    }
    fun setMode(mode: String) {
        ++navigationGeneration
        navigationJob?.cancel()
        navigating = false
        val targetChapter = current.key
        val targetPage = currentPage
        val generation = ++modeGeneration
        modeJob?.cancel()
        switchingMode = true
        modeJob =
            scope.launch {
                try {
                    // Compose the destination before asking its scroll state to await a layout.
                    vm.repo.setPreferences(preferences.copy(mode = mode))
                    if (mode == "paged") {
                        val index =
                            session.pagerRows.indexOfFirst {
                                it.chapter.key == targetChapter && it.pageIndex == targetPage
                            }
                        if (index >= 0) pagerState.scrollToPage(index)
                    } else {
                        val index =
                            session.rows.indexOfFirst {
                                it.chapter.key == targetChapter && it.pageIndex == targetPage
                            }
                        if (index >= 0) listState.scrollToItem(index)
                    }
                    scale = 1f
                    translation = Offset.Zero
                } finally {
                    if (generation == modeGeneration) switchingMode = false
                }
            }
    }
    fun navigate(chapter: MangaChapter) {
        ++modeGeneration
        modeJob?.cancel()
        switchingMode = false
        restoring = false
        val generation = ++navigationGeneration
        navigationJob?.cancel()
        navigating = true
        navigationJob =
            scope.launch {
                try {
                    session.loadChapter(chapter)
                    if (chapter.key !in session.pages) {
                        vm.message = session.errors[chapter.key]
                        return@launch
                    }
                    session.focus(chapter, directory)
                    val target =
                        session.rows.firstOrNull { it.chapter.key == chapter.key } ?: return@launch
                    session.loadAsset(target)?.join()
                    if (preferences.mode == "scroll") {
                        // Newly loaded pages must reach the list before its position can be
                        // addressed.
                        do {
                            snapshotFlow {
                                    listState.layoutInfo.totalItemsCount == session.rows.size + 1
                                }
                                .first { it }
                            // Layout publishes its info while measuring. Post the forced scroll
                            // after that pass, then recheck in case another image added slices.
                            yield()
                        } while (listState.layoutInfo.totalItemsCount != session.rows.size + 1)
                        val index = session.rows.indexOfFirst { it.key == target.key }
                        if (index >= 0) listState.scrollToItem(index)
                    } else {
                        val paged = session.pagerRows.indexOfFirst { it.key == target.key }
                        if (paged >= 0) pagerState.scrollToPage(paged)
                    }
                    current = chapter
                    currentPage = 0
                    scale = 1f
                    translation = Offset.Zero
                } finally {
                    if (generation == navigationGeneration) navigating = false
                }
            }
    }

    Column(Modifier.fillMaxSize().background(background)) {
        Row(
            Modifier.fillMaxWidth().heightIn(min = 54.dp).padding(horizontal = 5.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(vm::back) {
                Icon(Icons.AutoMirrored.Outlined.ArrowBack, "返回作品", tint = Teal)
            }
            Text(
                "${session.pages[current.key]?.size ?: 0} 页",
                fontSize = 12.sp,
                modifier = Modifier.weight(1f),
            )
            val currentIndex = directory.indexOfFirst { it.key == current.key }
            IconButton(
                { directory.getOrNull(currentIndex - 1)?.let { navigate(it) } },
                enabled = currentIndex > 0,
            ) {
                Icon(
                    Icons.Outlined.SkipPrevious,
                    "上一章",
                    tint =
                        if (currentIndex > 0) Teal
                        else MaterialTheme.colorScheme.onSurface.copy(alpha = .25f),
                )
            }
            Box {
                IconButton({ chapterMenu = true }) {
                    Icon(Icons.Outlined.FormatListBulleted, "章节目录", tint = Teal)
                }
                DropdownMenu(chapterMenu, { chapterMenu = false }) {
                    directory.forEach { chapter ->
                        DropdownMenuItem(
                            text = {
                                Text(
                                    chapter.title,
                                    color =
                                        if (chapter.key == current.key) Teal
                                        else MaterialTheme.colorScheme.onSurface,
                                )
                            },
                            onClick = {
                                chapterMenu = false
                                navigate(chapter)
                            },
                        )
                    }
                }
            }
            IconButton(
                { directory.getOrNull(currentIndex + 1)?.let { navigate(it) } },
                enabled = currentIndex >= 0 && currentIndex < directory.lastIndex,
            ) {
                Icon(Icons.Outlined.SkipNext, "下一章", tint = Teal)
            }
            Box {
                IconButton({ menu = true }) { Icon(Icons.Outlined.MenuBook, "阅读设置", tint = Teal) }
                DropdownMenu(menu, { menu = false }) {
                    listOf("scroll" to "纵向滚动", "paged" to "逐页阅读").forEach { (mode, title) ->
                        DropdownMenuItem(
                            text = { Text((if (preferences.mode == mode) "✓ " else "") + title) },
                            onClick = {
                                setMode(mode)
                                menu = false
                            },
                        )
                    }
                    HorizontalDivider()
                    listOf(false to "从左向右", true to "从右向左").forEach { (rtl, title) ->
                        DropdownMenuItem(
                            text = { Text((if (preferences.rtl == rtl) "✓ " else "") + title) },
                            onClick = {
                                vm.launch { vm.repo.setPreferences(preferences.copy(rtl = rtl)) }
                                menu = false
                            },
                        )
                    }
                    HorizontalDivider()
                    listOf("system" to "跟随系统背景", "light" to "浅色背景", "dark" to "深色背景").forEach {
                        (value, title) ->
                        DropdownMenuItem(
                            text = {
                                Text((if (preferences.background == value) "✓ " else "") + title)
                            },
                            onClick = {
                                vm.launch {
                                    vm.repo.setPreferences(preferences.copy(background = value))
                                }
                                menu = false
                            },
                        )
                    }
                }
            }
        }
        Text(
            current.title,
            fontWeight = FontWeight.Bold,
            fontSize = 28.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier =
                Modifier.testTag("reader-current-title")
                    .padding(horizontal = 20.dp, vertical = 12.dp),
        )

        session.errors[current.key]?.let {
            Text(it, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(20.dp))
            TextButton({ scope.launch { session.loadChapter(current) } }) { Text("重试章节") }
        }
        Box(
            Modifier.fillMaxWidth().weight(1f).clipToBounds().pointerInput(Unit) {
                detectTransformGestures { _, pan, zoom, _ ->
                    scale = (scale * zoom).coerceIn(1f, 5f)
                    translation =
                        if (scale <= 1f) Offset.Zero
                        else
                            Offset(
                                (translation.x + pan.x).coerceIn(
                                    -size.width * (scale - 1) / 2,
                                    size.width * (scale - 1) / 2,
                                ),
                                (translation.y + pan.y).coerceIn(
                                    -size.height * (scale - 1) / 2,
                                    size.height * (scale - 1) / 2,
                                ),
                            )
                }
            }
        ) {
            val zoom =
                Modifier.graphicsLayer {
                    scaleX = scale
                    scaleY = scale
                    translationX = translation.x
                    translationY = translation.y
                }
            if (preferences.mode == "scroll")
                LazyColumn(
                    state = listState,
                    modifier = Modifier.testTag("reader-scroll").fillMaxSize().then(zoom),
                    userScrollEnabled = scale <= 1.01f,
                ) {
                    items(rows, key = { it.key }) { row ->
                        LaunchedEffect(row.assetKey) { session.loadAsset(row, checkFile = true) }
                        val asset = session.assets[row.assetKey]
                        if (asset == null)
                            PagePlaceholder(session.errors[row.assetKey]) { session.loadAsset(row) }
                        else
                            ImageSlice(session.slices, asset, row.slice, Modifier.fillMaxWidth()) {
                                session.assets.remove(row.assetKey)
                                session.loadAsset(row)
                            }
                    }
                    // Keep a pending boundary compact and never anchor a fling to a moving footer.
                    val last = session.loaded.lastOrNull()
                    val lastIndex = directory.indexOfFirst { it.key == last?.key }
                    val next = if (lastIndex >= 0) directory.getOrNull(lastIndex + 1) else null
                    item(key = "reader-end-${last?.key}") {
                        Column(
                            Modifier.fillMaxWidth()
                                .then(
                                    if (next == null) Modifier.fillParentMaxHeight() else Modifier
                                )
                                .padding(20.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                        ) {
                            if (navigating) CircularProgressIndicator()
                            else {
                                if (next != null)
                                    TextButton({ navigate(next) }) { Text("下一章 · ${next.title}") }
                                else
                                    Text(
                                        "已读至最后一章",
                                        fontSize = 12.sp,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                            }
                        }
                    }
                }
            else
                HorizontalPager(
                    state = pagerState,
                    reverseLayout = preferences.rtl,
                    key = { pagerRows.getOrNull(it)?.key ?: it },
                    userScrollEnabled = scale <= 1.01f,
                    modifier = Modifier.fillMaxSize().then(zoom),
                ) { index ->
                    pagerRows.getOrNull(index)?.let { row ->
                        LaunchedEffect(row.assetKey) { session.loadAsset(row, checkFile = true) }
                        val asset = session.assets[row.assetKey]
                        if (asset == null)
                            PagePlaceholder(session.errors[row.assetKey]) { session.loadAsset(row) }
                        else if (asset.height > asset.width * 2.2)
                            LazyColumn(Modifier.fillMaxSize()) {
                                items(asset.slices, key = { it }) { slice ->
                                    ImageSlice(
                                        session.slices,
                                        asset,
                                        slice,
                                        Modifier.fillMaxWidth(),
                                    ) {
                                        session.assets.remove(row.assetKey)
                                        session.loadAsset(row)
                                    }
                                }
                            }
                        else
                            PagedImage(asset) {
                                session.assets.remove(row.assetKey)
                                session.loadAsset(row)
                            }
                    }
                }
            if (restoring && session.errors.isEmpty())
                CircularProgressIndicator(Modifier.align(Alignment.Center))
            if (scale > 1f)
                TextButton(
                    {
                        scale = 1f
                        translation = Offset.Zero
                    },
                    Modifier.align(Alignment.BottomEnd).background(background.copy(alpha = .85f)),
                ) {
                    Text("重置缩放")
                }
        }
        Row(
            Modifier.fillMaxWidth().height(56.dp).padding(horizontal = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TextButton({
                scope.launch {
                    scale = 1f
                    translation = Offset.Zero
                    if (preferences.mode == "paged") {
                        if (pagerState.currentPage > 0)
                            pagerState.animateScrollToPage(pagerState.currentPage - 1)
                        else
                            directory
                                .getOrNull(directory.indexOfFirst { it.key == current.key } - 1)
                                ?.let { navigate(it) }
                    } else
                        listState.animateScrollToItem(
                            (listState.firstVisibleItemIndex - 1).coerceAtLeast(0)
                        )
                }
            }) {
                Text("‹ 上一页")
            }
            Spacer(Modifier.weight(1f))
            Text("${currentPage+1} / ${session.pages[current.key]?.size ?: 0}", fontSize = 14.sp)
            Spacer(Modifier.weight(1f))
            TextButton({
                scope.launch {
                    scale = 1f
                    translation = Offset.Zero
                    if (preferences.mode == "paged") {
                        if (pagerState.currentPage < pagerRows.lastIndex)
                            pagerState.animateScrollToPage(pagerState.currentPage + 1)
                        else
                            directory
                                .getOrNull(directory.indexOfFirst { it.key == current.key } + 1)
                                ?.let { navigate(it) }
                    } else
                        listState.animateScrollToItem(
                            (listState.firstVisibleItemIndex + 1).coerceAtMost(
                                session.rows.lastIndex.coerceAtLeast(0)
                            )
                        )
                }
            }) {
                Text("下一页 ›")
            }
        }
    }
}

@Composable
private fun PagePlaceholder(error: String?, retry: () -> Unit) {
    Box(Modifier.fillMaxWidth().height(300.dp), contentAlignment = Alignment.Center) {
        if (error == null) CircularProgressIndicator()
        else
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text(
                    error,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.padding(20.dp),
                )
                TextButton(retry) { Text("重新载入图片") }
            }
    }
}

@Composable
private fun ImageSlice(
    cache: SliceCache,
    asset: PageAsset,
    slice: Int,
    modifier: Modifier,
    retry: () -> Unit,
) {
    val height = min(2048, asset.height - slice * 2048)
    var error by remember(asset.file.path, slice) { mutableStateOf<String?>(null) }
    var attempt by remember { mutableIntStateOf(0) }
    var bitmap by remember(asset, slice, attempt) { mutableStateOf(cache.cached(asset, slice)) }
    LaunchedEffect(asset, slice, attempt) {
        if (bitmap != null) return@LaunchedEffect
        try {
            bitmap = cache.bitmap(asset, slice)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            error = e.localizedMessage ?: "图片解码失败"
        }
    }
    val target = modifier.aspectRatio(asset.width.toFloat() / height)
    bitmap?.let {
        Image(it.asImageBitmap(), null, modifier = target, contentScale = ContentScale.FillBounds)
    }
        ?: if (error != null)
            PagePlaceholder(error) {
                error = null
                attempt++
                retry()
            }
        else
            Box(target, contentAlignment = Alignment.Center) {
                CircularProgressIndicator(Modifier.size(22.dp))
            }
}

private fun decodeRegion(asset: PageAsset, slice: Int): Bitmap {
    check(asset.file.exists()) { "图片缓存已清理，请重新载入" }
    val sample = decodeSample(asset.width, 1600)
    val top = slice * 2048
    val bottom = min(asset.height, (slice + 1) * 2048)
    // Region decoding avoids allocating the entire original long image.
    try {
        val decoder = BitmapRegionDecoder.newInstance(asset.file.path, false)
        try {
            decoder
                .decodeRegion(
                    Rect(0, top, asset.width, bottom),
                    BitmapFactory.Options().apply {
                        inSampleSize = sample
                        inPreferredConfig = Bitmap.Config.RGB_565
                    },
                )
                ?.let {
                    return it
                }
        } finally {
            decoder.recycle()
        }
    } catch (_: Exception) {
        /* GIF/AVIF codecs may not offer region decoding. */
    }
    // Unsupported region codecs use a bounded full decode, then crop the matching strip.
    val fallbackSample = max(sample, decodeSample(asset.height, 4096))
    val full =
        BitmapFactory.decodeFile(
            asset.file.path,
            BitmapFactory.Options().apply {
                inSampleSize = fallbackSample
                inPreferredConfig = Bitmap.Config.RGB_565
            },
        ) ?: error("图片数据无法解码")
    return try {
        val croppedTop =
            (top.toLong() * full.height / asset.height).toInt().coerceIn(0, full.height - 1)
        val croppedBottom =
            (bottom.toLong() * full.height / asset.height)
                .toInt()
                .coerceIn(croppedTop + 1, full.height)
        Bitmap.createBitmap(full, 0, croppedTop, full.width, croppedBottom - croppedTop).also {
            if (it !== full) full.recycle()
        }
    } catch (e: Exception) {
        full.recycle()
        throw e
    }
}

@Composable
private fun PagedImage(asset: PageAsset, retry: () -> Unit) {
    var error by remember(asset.file.path) { mutableStateOf<String?>(null) }
    var attempt by remember { mutableIntStateOf(0) }
    var bitmap by remember(asset.file.path, attempt) { mutableStateOf<Bitmap?>(null) }
    LaunchedEffect(asset.file.path, attempt) {
        bitmap = null
        try {
            bitmap =
                withContext(Dispatchers.IO) {
                    val sample =
                        max(decodeSample(asset.width, 1600), decodeSample(asset.height, 2400))
                    BitmapFactory.decodeFile(
                        asset.file.path,
                        BitmapFactory.Options().apply {
                            inSampleSize = sample
                            inPreferredConfig = Bitmap.Config.RGB_565
                        },
                    ) ?: error("图片数据无法解码")
                }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            error = e.localizedMessage ?: "图片解码失败"
        }
    }
    bitmap?.let {
        Image(it.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Fit)
    }
        ?: if (error != null)
            PagePlaceholder(error) {
                error = null
                attempt++
                retry()
            }
        else
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                CircularProgressIndicator()
            }
}

private fun decodeSample(dimension: Int, bound: Int): Int {
    var sample = 1
    while (dimension / sample > bound) sample *= 2
    return sample
}
