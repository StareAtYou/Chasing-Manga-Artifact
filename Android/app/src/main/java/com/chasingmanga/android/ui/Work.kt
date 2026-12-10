@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package com.chasingmanga.android.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.chasingmanga.android.*
import kotlinx.coroutines.async

@Composable
fun WorkScreen(vm: MangaViewModel, initial: MangaWork) {
    val shelf by vm.repo.shelf.collectAsState()
    val history by vm.repo.history.collectAsState()
    val work = vm.opened[initial.key] ?: initial
    val entry = shelf.firstOrNull { e -> e.works.any { it.key == initial.key } }
    val works = entry?.works ?: listOf(work)
    var association by remember { mutableStateOf(false) }
    var remove by remember { mutableStateOf(false) }
    var summaryExpanded by remember { mutableStateOf(false) }
    LaunchedEffect(works) { works.forEach { w -> vm.launch { vm.loadChapters(w) } } }
    Column {
        PageHeader(work.title, vm::back)
        LazyColumn(
            contentPadding = PaddingValues(22.dp),
            verticalArrangement = Arrangement.spacedBy(23.dp),
        ) {
            item {
                Row(horizontalArrangement = Arrangement.spacedBy(20.dp)) {
                    Cover(work, Modifier.width(108.dp))
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text(work.title, fontSize = 22.sp, fontWeight = FontWeight.Bold)
                        if (work.author.isNotBlank())
                            Text(work.author, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text(
                            "${works.size} 个关联来源 · 点击来源卡片阅读",
                            fontSize = 13.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Button(
                            {
                                if (entry == null) vm.launch { vm.repo.addToShelf(work) }
                                else remove = true
                            },
                            shape = RoundedCornerShape(9.dp),
                        ) {
                            Text(if (entry == null) "加入书架" else "移出书架")
                        }
                        if (entry != null)
                            OutlinedButton(
                                { vm.path.add(Destination.Downloads(work.key)) },
                                shape = RoundedCornerShape(9.dp),
                            ) {
                                Text("管理下载")
                            }
                    }
                }
            }
            if (work.summary.isNotBlank())
                item {
                    Column {
                        Text(
                            work.summary,
                            maxLines = if (summaryExpanded) Int.MAX_VALUE else 5,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        if (work.summary.length > 120)
                            TextButton({ summaryExpanded = !summaryExpanded }) {
                                Text(if (summaryExpanded) "收起简介" else "展开简介")
                            }
                    }
                }
            item {
                SmallHeading(
                    "阅读来源",
                    action = {
                        TextButton({ association = true }) {
                            Icon(Icons.Outlined.AddLink, null)
                            Spacer(Modifier.width(5.dp))
                            Text("关联其他来源")
                        }
                    },
                )
            }
            items(works, key = { it.key }) { resource ->
                val progress = history.firstOrNull { it.workKey == resource.key }
                val source = vm.source(resource)
                val chapters = vm.chapters[resource.key]
                Column(
                    Modifier.fillMaxWidth()
                        .background(
                            MaterialTheme.colorScheme.surfaceVariant,
                            RoundedCornerShape(16.dp),
                        )
                        .clickable { vm.read(resource) }
                        .padding(18.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        SourceBadge(vm.sourceName(resource.sourceId))
                        if (entry?.preferredKey == resource.key)
                            Text(
                                "  当前来源",
                                fontSize = 12.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        Spacer(Modifier.weight(1f))
                        Text(
                            "${chapters?.size ?: 0} 章",
                            fontSize = 12.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Text(resource.title, fontWeight = FontWeight.Bold)
                    chapters?.lastOrNull()?.let {
                        Text(
                            "最新：${it.title}",
                            fontSize = 13.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Text(
                        if (progress == null) "开始阅读" else "继续阅读：${progress.chapterTitle}",
                        fontSize = 14.sp,
                        color = Teal,
                    )
                    OutlinedButton(
                        { vm.path.add(Destination.Chapters(resource)) },
                        shape = RoundedCornerShape(8.dp),
                    ) {
                        Icon(Icons.Outlined.FormatListBulleted, null, Modifier.size(17.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("章节目录")
                    }
                    OutlinedButton(
                        {
                            vm.launch {
                                vm.repo.downloadWork(resource)
                                vm.path.add(Destination.Downloads(resource.key))
                            }
                        },
                        enabled = source.enabled,
                        shape = RoundedCornerShape(8.dp),
                    ) {
                        Icon(Icons.Outlined.DownloadForOffline, null, Modifier.size(17.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("下载整部漫画")
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("关注这个来源的更新", fontSize = 14.sp, modifier = Modifier.weight(1f))
                        Switch(resource.key in vm.followed, { vm.follow(resource, it) })
                    }
                    if (works.size > 1)
                        TextButton({ vm.launch { vm.repo.dissociate(entry!!.id, resource.key) } }) {
                            Text("解除关联", fontSize = 12.sp)
                        }
                    if (!source.enabled)
                        Text(
                            "来源已停用或删除，已下载章节仍可离线阅读",
                            fontSize = 12.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                }
            }
        }
    }
    if (remove)
        AlertDialog(
            onDismissRequest = { remove = false },
            title = { Text("移出书架并删除下载？") },
            text = { Text("该作品所有关联来源的下载都会删除，阅读历史和进度会保留。") },
            confirmButton = {
                TextButton({
                    vm.launch { vm.repo.removeFromShelf(entry!!.id) }
                    remove = false
                }) {
                    Text("移出并删除全部下载", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = { TextButton({ remove = false }) { Text("取消") } },
        )
    if (association) AssociationDialog(vm, work, works, onDismiss = { association = false })
}

@Composable
fun ChapterScreen(vm: MangaViewModel, work: MangaWork) {
    var selected by remember { mutableStateOf<Set<String>>(emptySet()) }
    var selecting by remember { mutableStateOf(false) }
    var descending by remember { mutableStateOf(false) }
    val chapters = vm.chapters[work.key].orEmpty()
    val downloads by vm.repo.downloads.collectAsState()
    val history by vm.repo.history.collectAsState()
    var loading by remember { mutableStateOf(false) }
    LaunchedEffect(work) {
        loading = true
        vm.launch {
            try {
                vm.loadChapters(work)
            } finally {
                loading = false
            }
        }
    }
    Column {
        PageHeader(
            "章节目录",
            vm::back,
            actions = {
                TextButton({ descending = !descending }) { Text(if (descending) "正序" else "倒序") }
                TextButton({
                    selecting = !selecting
                    selected = emptySet()
                }) {
                    Text(if (selecting) "完成" else "选择")
                }
            },
        )
        Text(
            work.title,
            modifier = Modifier.padding(horizontal = 22.dp),
            fontWeight = FontWeight.Bold,
        )
        Row(Modifier.padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            if (selecting) {
                TextButton({ selected = chapters.map { it.key }.toSet() }) { Text("全选") }
                TextButton({ selected = emptySet() }) { Text("清空") }
                TextButton(
                    {
                        vm.launch {
                            vm.repo.downloadChapters(work, chapters.filter { it.key in selected })
                            vm.path.add(Destination.Downloads(work.key))
                        }
                    },
                    enabled = selected.isNotEmpty(),
                ) {
                    Text("下载 ${selected.size} 章")
                }
            } else
                TextButton({
                    vm.launch {
                        vm.repo.downloadWork(work)
                        vm.path.add(Destination.Downloads(work.key))
                    }
                }) {
                    Icon(Icons.Outlined.Download, null)
                    Spacer(Modifier.width(8.dp))
                    Text("下载整部漫画")
                }
        }
        if (loading) LinearProgressIndicator(Modifier.fillMaxWidth())
        if (!loading && chapters.isEmpty())
            EmptyState(
                "未取得章节目录",
                "请在漫画源管理检查解析，或稍后重试。",
                action = { TextButton({ vm.launch { vm.loadChapters(work) } }) { Text("重试") } },
            )
        LazyColumn(contentPadding = PaddingValues(bottom = 20.dp)) {
            items(if (descending) chapters.asReversed() else chapters, key = { it.key }) { chapter
                ->
                val task = downloads.firstOrNull { it.chapter.key == chapter.key }
                val progress =
                    history.firstOrNull { it.workKey == work.key && it.chapterUrl == chapter.url }
                Row(
                    Modifier.fillMaxWidth()
                        .clickable {
                            if (selecting)
                                selected =
                                    if (chapter.key in selected) selected - chapter.key
                                    else selected + chapter.key
                            else vm.read(work, chapter)
                        }
                        .padding(horizontal = 22.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (selecting)
                        Checkbox(
                            chapter.key in selected,
                            { checked ->
                                selected =
                                    if (checked) selected + chapter.key else selected - chapter.key
                            },
                        )
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(
                            chapter.title,
                            color =
                                if (progress != null) Teal else MaterialTheme.colorScheme.onSurface,
                        )
                        if (progress != null)
                            Text("读至第 ${progress.page+1} 页", fontSize = 11.sp, color = Teal)
                        if (chapter.access != "available")
                            Text(
                                if (chapter.access == "locked") "需要在来源网站解锁" else chapter.access,
                                fontSize = 11.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                    }
                    if (task?.state == "completed")
                        Icon(
                            Icons.Outlined.OfflinePin,
                            "已离线",
                            tint = Teal,
                            modifier = Modifier.size(20.dp),
                        )
                    else if (task != null) Text("${task.completed}/${task.total}", fontSize = 11.sp)
                    else if (!selecting)
                        IconButton({
                            vm.launch { vm.repo.downloadChapters(work, listOf(chapter)) }
                        }) {
                            Icon(Icons.Outlined.Download, "下载此章", tint = Teal)
                        }
                }
                HorizontalDivider(
                    Modifier.padding(start = 22.dp),
                    color = MaterialTheme.colorScheme.surfaceVariant,
                )
            }
        }
    }
}

@Composable
fun AssociationDialog(
    vm: MangaViewModel,
    work: MangaWork,
    existing: List<MangaWork>,
    onDismiss: () -> Unit,
) {
    var query by remember { mutableStateOf(work.title) }
    var filter by remember { mutableStateOf("") }
    var results by remember { mutableStateOf<List<MangaWork>>(emptyList()) }
    var loading by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf("") }
    var candidate by remember { mutableStateOf<MangaWork?>(null) }
    var showLink by remember { mutableStateOf(false) }
    val sources by vm.repo.sources.collectAsState()
    LaunchedEffect(query) {
        kotlinx.coroutines.delay(300)
        results = emptyList()
        if (query.isNotBlank()) {
            loading = true
            error = ""
            try {
                kotlinx.coroutines.coroutineScope {
                    sources
                        .filter { it.enabled }
                        .map { s ->
                            async {
                                runCatching { vm.engine.search(s, query) }
                                    .onFailure { error += "${s.name}：${it.localizedMessage}\n" }
                                    .getOrDefault(emptyList())
                            }
                        }
                        .forEach { results = results + it.await() }
                }
            } finally {
                loading = false
            }
        }
    }
    androidx.compose.ui.window.Dialog(
        onDismissRequest = onDismiss,
        properties = androidx.compose.ui.window.DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surface) {
            Column {
                PageHeader("关联其他来源", onDismiss)
                LazyColumn(
                    contentPadding = PaddingValues(20.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    item {
                        Text(
                            "搜索其他来源，核对作品与版本后确认关联。每个来源保留自己的目录和阅读进度。",
                            fontSize = 13.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    item {
                        OutlinedTextField(
                            query,
                            { query = it },
                            label = { Text("作品名称或别名") },
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Text(
                            "已打开的其他作品 · 可手动选择别名",
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier.padding(top = 20.dp, bottom = 10.dp),
                        )
                        OutlinedTextField(
                            filter,
                            { filter = it },
                            label = { Text("筛选已打开作品") },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                    val opened =
                        vm.opened.values.filter { item ->
                            existing.none { it.key == item.key } &&
                                item.title.contains(filter, true)
                        }
                    items(opened, key = { "opened:${it.key}" }) { result ->
                        WorkRow(vm, result) { candidate = result }
                    }
                    if (opened.isEmpty()) item { Text("可先从发现页打开其他来源的作品，再回来关联。", fontSize = 12.sp) }
                    item {
                        TextButton({ showLink = true }) {
                            Icon(Icons.Outlined.Link, null)
                            Spacer(Modifier.width(6.dp))
                            Text("通过作品链接关联")
                        }
                        Text("搜索结果", fontWeight = FontWeight.Bold)
                    }
                    if (loading) item { LinearProgressIndicator(Modifier.fillMaxWidth()) }
                    if (error.isNotEmpty())
                        item {
                            Text(error, fontSize = 12.sp, color = MaterialTheme.colorScheme.error)
                        }
                    items(
                        results
                            .filter { r -> existing.none { it.key == r.key } }
                            .distinctBy { it.key },
                        key = { "result:${it.key}" },
                    ) { result ->
                        WorkRow(vm, result) { candidate = result }
                    }
                    if (!loading && results.isEmpty())
                        item {
                            Text(
                                "暂未找到其他来源。可以修改关键词，或先添加并验证新的漫画源。",
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                }
            }
        }
    }
    if (showLink) OpenLinkDialog(vm, { showLink = false }, { candidate = it })
    candidate?.let { choice ->
        AlertDialog(
            onDismissRequest = { candidate = null },
            title = { Text("确认关联同一作品？") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("请核对作品和版本：")
                    Text(choice.title, fontWeight = FontWeight.Bold)
                    SourceBadge(vm.sourceName(choice.sourceId))
                    Text(choice.author)
                    Text("关联到《${work.title}》后，来源保留独立目录与阅读进度。", fontSize = 13.sp)
                }
            },
            confirmButton = {
                TextButton({
                    vm.launch {
                        val entry =
                            vm.entry(work)
                                ?: run {
                                    vm.repo.addToShelf(work)
                                    vm.entry(work)
                                }
                                ?: error("请先加入书架")
                        vm.repo.associate(entry.id, choice)
                        candidate = null
                        onDismiss()
                    }
                }) {
                    Text("确认关联")
                }
            },
            dismissButton = { TextButton({ candidate = null }) { Text("取消") } },
        )
    }
}
