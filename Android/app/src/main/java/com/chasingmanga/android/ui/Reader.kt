@file:OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)

package com.chasingmanga.android.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapRegionDecoder
import android.graphics.Rect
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
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.chasingmanga.android.*
import java.io.File
import kotlin.math.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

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
    val key
        get() = "${chapter.key}:$pageIndex:$slice"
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
    val loading = mutableStateMapOf<String, Boolean>()
    var chapterLoading by mutableStateOf(false)
    val rows: List<ReaderItem>
        get() =
            loaded.flatMap { chapter ->
                pages[chapter.key].orEmpty().flatMapIndexed { index, page ->
                    List(assets["${chapter.key}:$index"]?.slices ?: 1) { slice ->
                        ReaderItem(chapter, page, index, slice)
                    }
                }
            }

    private val chapterLock = Mutex()

    suspend fun loadChapter(chapter: MangaChapter) =
        chapterLock.withLock {
            if (loaded.any { it.key == chapter.key }) return@withLock
            chapterLoading = true
            try {
                val offline = vm.repo.offlinePages(chapter)
                val result =
                    if (offline.isNotEmpty()) offline else vm.engine.pages(vm.source(work), chapter)
                require(result.isNotEmpty()) { "此章节没有可读取页面" }
                pages[chapter.key] = result
                val insertion = loaded.indexOfFirst { it.ordinal > chapter.ordinal }
                if (insertion >= 0) loaded.add(insertion, chapter) else loaded.add(chapter)
                errors.remove(chapter.key)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                errors[chapter.key] = e.localizedMessage ?: "章节载入失败"
            } finally {
                chapterLoading = false
            }
        }

    fun assetKey(row: ReaderItem) = "${row.chapter.key}:${row.pageIndex}"

    fun loadAsset(row: ReaderItem) {
        val key = assetKey(row)
        if (assets[key]?.file?.exists() == true || loading[key] == true) return
        assets.remove(key)
        loading[key] = true
        errors.remove(key)
        scope.launch {
            try {
                val asset =
                    withContext(Dispatchers.IO) {
                        val file =
                            vm.repo.offlineImageFile(row.chapter, row.pageIndex)
                                ?: vm.repo.imageFile(work, row.page, row.chapter, row.pageIndex)
                        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                        BitmapFactory.decodeFile(file.path, bounds)
                        require(bounds.outWidth > 0 && bounds.outHeight > 0) { "图片数据无法解码" }
                        PageAsset(file, bounds.outWidth, bounds.outHeight)
                    }
                assets[key] = asset
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                errors[key] = e.localizedMessage ?: "图片载入失败"
            } finally {
                loading[key] = false
            }
        }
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
    val pagerState = rememberPagerState {
        session.loaded.flatMap { session.pages[it.key].orEmpty() }.size
    }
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
    val pagerRows =
        session.loaded.flatMap { chapter ->
            session.pages[chapter.key].orEmpty().mapIndexed { index, page ->
                ReaderItem(chapter, page, index)
            }
        }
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
            if (session.errors.containsKey(session.assetKey(target))) {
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
            if (session.assets.containsKey(session.assetKey(target))) {
                val asset = session.assets[session.assetKey(target)]!!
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
    LaunchedEffect(listState, preferences.mode) {
        if (preferences.mode == "scroll")
            snapshotFlow {
                    Triple(
                        listState.layoutInfo.visibleItemsInfo.firstOrNull()?.key as? String,
                        listState.firstVisibleItemScrollOffset,
                        restoring || switchingMode || navigating,
                    )
                }
                .debounce(180)
                .collect { (key, offset, isRestoring) ->
                    val index = session.rows.indexOfFirst { it.key == key }
                    val row = session.rows.getOrNull(index) ?: return@collect
                    if (!isRestoring) {
                        current = row.chapter
                        currentPage = row.pageIndex
                        val asset = session.assets[session.assetKey(row)]
                        val width = listState.layoutInfo.viewportSize.width.coerceAtLeast(1)
                        val fraction =
                            if (asset != null)
                                (row.slice * 2048 + offset.toFloat() * asset.width / width) /
                                    asset.height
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
                        val first = session.loaded.firstOrNull()
                        val last = session.loaded.lastOrNull()
                        if (!session.chapterLoading && first != null && index <= 1) {
                            val previous =
                                directory.getOrNull(
                                    directory.indexOfFirst { it.key == first.key } - 1
                                )
                            if (previous != null) {
                                session.loadChapter(previous)
                            }
                        }
                        if (
                            !session.chapterLoading &&
                                last != null &&
                                index >= session.rows.size - 3
                        ) {
                            val next =
                                directory.getOrNull(
                                    directory.indexOfFirst { it.key == last.key } + 1
                                )
                            if (next != null) session.loadChapter(next)
                        }
                    }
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
                    val all =
                        session.loaded.flatMap { chapter ->
                            session.pages[chapter.key].orEmpty().mapIndexed { pageIndex, page ->
                                ReaderItem(chapter, page, pageIndex)
                            }
                        }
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
                        if (index >= all.lastIndex - 1 && !session.chapterLoading) {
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
                            pagerRows.indexOfFirst {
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
                    val target =
                        session.rows.firstOrNull { it.chapter.key == chapter.key } ?: return@launch
                    session.loadAsset(target)
                    snapshotFlow {
                            session.assets.containsKey(session.assetKey(target)) ||
                                session.errors.containsKey(session.assetKey(target))
                        }
                        .first { it }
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
                        val paged =
                            session.loaded
                                .flatMap { c ->
                                    session.pages[c.key].orEmpty().mapIndexed { i, p ->
                                        ReaderItem(c, p, i)
                                    }
                                }
                                .indexOfFirst { it.key == target.key }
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
            modifier =
                Modifier.testTag("reader-current-title")
                    .padding(horizontal = 20.dp, vertical = 12.dp),
        )
        if (session.chapterLoading) LinearProgressIndicator(Modifier.fillMaxWidth())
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
                        LaunchedEffect(row.key) { session.loadAsset(row) }
                        val asset = session.assets[session.assetKey(row)]
                        if (asset == null)
                            PagePlaceholder(session.errors[session.assetKey(row)]) {
                                session.loadAsset(row)
                            }
                        else
                            ImageSlice(asset, row.slice, Modifier.fillMaxWidth()) {
                                session.assets.remove(session.assetKey(row))
                                session.loadAsset(row)
                            }
                    }
                    item(key = "reader-end") {
                        Column(
                            Modifier.fillMaxWidth().fillParentMaxHeight().padding(20.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                        ) {
                            if (session.chapterLoading) CircularProgressIndicator()
                            else {
                                val last = session.loaded.lastOrNull()
                                val next =
                                    directory.getOrNull(
                                        directory.indexOfFirst { it.key == last?.key } + 1
                                    )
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
                        LaunchedEffect(row.key) { session.loadAsset(row) }
                        val asset = session.assets[session.assetKey(row)]
                        if (asset == null)
                            PagePlaceholder(session.errors[session.assetKey(row)]) {
                                session.loadAsset(row)
                            }
                        else if (asset.height > asset.width * 2.2)
                            LazyColumn(Modifier.fillMaxSize()) {
                                items(asset.slices, key = { it }) { slice ->
                                    ImageSlice(asset, slice, Modifier.fillMaxWidth()) {
                                        session.assets.remove(session.assetKey(row))
                                        session.loadAsset(row)
                                    }
                                }
                            }
                        else
                            PagedImage(asset) {
                                session.assets.remove(session.assetKey(row))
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
private fun ImageSlice(asset: PageAsset, slice: Int, modifier: Modifier, retry: () -> Unit) {
    val height = min(2048, asset.height - slice * 2048)
    var error by remember(asset.file.path, slice) { mutableStateOf<String?>(null) }
    var attempt by remember { mutableIntStateOf(0) }
    var bitmap by remember(asset.file.path, slice, attempt) { mutableStateOf<Bitmap?>(null) }
    LaunchedEffect(asset.file.path, slice, attempt) {
        bitmap = null
        try {
            bitmap = withContext(Dispatchers.IO) { decodeRegion(asset, slice) }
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
