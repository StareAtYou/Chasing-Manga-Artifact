@file:OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)

package com.chasingmanga.android.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.lazy.grid.*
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
import java.text.DateFormat
import java.util.Date

@Composable
fun LibraryScreen(vm: MangaViewModel) {
    val shelf by vm.repo.shelf.collectAsState()
    val downloads by vm.repo.downloads.collectAsState()
    val history by vm.repo.history.collectAsState()
    var filter by remember { mutableIntStateOf(0) }
    var removing by remember { mutableStateOf<ShelfEntry?>(null) }
    var menu by remember { mutableStateOf<String?>(null) }
    val visible =
        shelf.filter { entry ->
            val tasks = downloads.filter { d -> entry.works.any { it.key == d.work.key } }
            when (filter) {
                1 -> tasks.any { it.state == "completed" }
                2 -> tasks.any { it.state in listOf("queued", "running") }
                else -> true
            }
        }
    Column(Modifier.fillMaxSize()) {
        PageHeader(
            "书架",
            actions = {
                IconButton({ vm.path.add(Destination.Downloads()) }) {
                    Icon(Icons.Outlined.DownloadForOffline, "管理下载", tint = Teal)
                }
                IconButton({ vm.path.add(Destination.History) }) {
                    Icon(Icons.Outlined.History, "阅读历史", tint = Teal)
                }
                IconButton({ vm.path.add(Destination.Settings) }) {
                    Icon(Icons.Outlined.Settings, "设置", tint = Teal)
                }
            },
        )
        Row(
            Modifier.padding(horizontal = 16.dp)
                .fillMaxWidth()
                .background(MaterialTheme.colorScheme.surfaceVariant, RoundedCornerShape(9.dp))
                .padding(3.dp)
        ) {
            listOf("全部", "已离线", "下载中").forEachIndexed { i, text ->
                Box(
                    Modifier.weight(1f)
                        .background(
                            if (filter == i) MaterialTheme.colorScheme.surface
                            else MaterialTheme.colorScheme.surfaceVariant,
                            RoundedCornerShape(7.dp),
                        )
                        .clickable { filter = i }
                        .padding(vertical = 8.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(text, fontSize = 14.sp)
                }
            }
        }
        if (downloads.isNotEmpty())
            TextButton(
                { vm.path.add(Destination.Downloads()) },
                Modifier.padding(horizontal = 10.dp),
            ) {
                Icon(Icons.Outlined.Download, null)
                Spacer(Modifier.width(8.dp))
                Text("书架下载")
                Spacer(Modifier.weight(1f))
                Text(
                    "${downloads.count{it.state=="completed"}} 章已离线 · ${downloads.count{it.state in listOf("queued","running")}} 章下载中",
                    fontSize = 11.sp,
                )
            }
        when {
            shelf.isEmpty() ->
                EmptyState(
                    "书架还空着",
                    "浏览或搜索漫画，选择来源后加入书架。",
                    action = { Button({ vm.tab = 2 }) { Text("去发现漫画") } },
                )
            visible.isEmpty() -> EmptyState("没有匹配的漫画", "切换到全部，或在作品目录中下载章节。")
            else ->
                LazyVerticalGrid(
                    columns = GridCells.Adaptive(145.dp),
                    contentPadding = PaddingValues(24.dp),
                    horizontalArrangement = Arrangement.spacedBy(28.dp),
                    verticalArrangement = Arrangement.spacedBy(26.dp),
                ) {
                    items(visible, key = { it.id }) { entry ->
                        val work =
                            entry.works.firstOrNull { it.key == entry.preferredKey }
                                ?: entry.works.first()
                        val tasks =
                            downloads.filter { d -> entry.works.any { it.key == d.work.key } }
                        Column(
                            Modifier.combinedClickable(
                                onClick = { vm.read(work) },
                                onLongClick = { menu = entry.id },
                            ),
                            verticalArrangement = Arrangement.spacedBy(9.dp),
                        ) {
                            Cover(work, Modifier.width(120.dp))
                            Text(
                                entry.title,
                                fontWeight = FontWeight.Bold,
                                fontSize = 17.sp,
                                maxLines = 2,
                            )
                            SourceBadge(vm.sourceName(work.sourceId))
                            history
                                .firstOrNull { it.workKey == work.key }
                                ?.let {
                                    Text(
                                        it.chapterTitle,
                                        fontSize = 12.sp,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                    )
                                }
                            if (tasks.isNotEmpty()) {
                                Text("${tasks.count{it.state=="completed"}} 章已离线", fontSize = 12.sp)
                                val active =
                                    tasks.filter { it.state in listOf("queued", "running") }
                                if (active.isNotEmpty()) {
                                    LinearProgressIndicator(
                                        progress = {
                                            active.sumOf { it.completed }.toFloat() /
                                                active.sumOf { it.total }.coerceAtLeast(1)
                                        },
                                        modifier = Modifier.width(120.dp),
                                    )
                                    Text("${active.size} 章下载中", fontSize = 12.sp)
                                }
                                TextButton(
                                    { vm.path.add(Destination.Downloads(work.key)) },
                                    contentPadding = PaddingValues(0.dp),
                                ) {
                                    Text("管理下载", fontSize = 12.sp)
                                }
                            }
                            TextButton(
                                { vm.openDetails(work) },
                                contentPadding = PaddingValues(0.dp),
                            ) {
                                Text("详情 / 更换来源", fontSize = 12.sp)
                            }
                            DropdownMenu(
                                expanded = menu == entry.id,
                                onDismissRequest = { menu = null },
                            ) {
                                DropdownMenuItem(
                                    text = { Text("继续阅读") },
                                    onClick = {
                                        menu = null
                                        vm.read(work)
                                    },
                                )
                                DropdownMenuItem(
                                    text = { Text("作品详情 / 更换来源") },
                                    onClick = {
                                        menu = null
                                        vm.openDetails(work)
                                    },
                                )
                                DropdownMenuItem(
                                    text = { Text("移出书架") },
                                    onClick = {
                                        menu = null
                                        removing = entry
                                    },
                                )
                            }
                        }
                    }
                }
        }
    }
    removing?.let { entry ->
        AlertDialog(
            onDismissRequest = { removing = null },
            title = { Text("移出书架并删除下载？") },
            text = { Text("该作品所有关联来源的下载都会删除，阅读历史和进度会保留。") },
            confirmButton = {
                TextButton({
                    vm.launch { vm.repo.removeFromShelf(entry.id) }
                    removing = null
                }) {
                    Text("移出并删除全部下载", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = { TextButton({ removing = null }) { Text("取消") } },
        )
    }
}

@Composable
fun HistoryScreen(vm: MangaViewModel) {
    val history by vm.repo.history.collectAsState()
    val shelf by vm.repo.shelf.collectAsState()
    Column {
        PageHeader("阅读历史", vm::back)
        if (history.isEmpty()) EmptyState("暂无阅读历史", "阅读过的章节会自动保存在这里。")
        LazyColumn(
            contentPadding = PaddingValues(horizontal = 20.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            items(history, key = { it.workKey }) { progress ->
                val work =
                    vm.opened[progress.workKey]
                        ?: shelf.flatMap { it.works }.firstOrNull { it.key == progress.workKey }
                        ?: vm.repo.knownWork(progress.workKey)
                Surface(
                    onClick = { if (work != null) vm.read(work) },
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.surfaceVariant,
                ) {
                    Column(
                        Modifier.fillMaxWidth().padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(work?.title ?: "历史漫画", fontWeight = FontWeight.Bold)
                        Text("${progress.chapterTitle} · 第 ${progress.page+1} 页")
                        SourceBadge(
                            vm.sourceName(work?.sourceId ?: progress.workKey.substringBefore('|'))
                        )
                        Text(
                            DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT)
                                .format(Date(progress.updatedAt)),
                            fontSize = 12.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }
    }
}

@Composable
fun DownloadsScreen(vm: MangaViewModel, workKey: String?) {
    val downloads by vm.repo.downloads.collectAsState()
    val shelf by vm.repo.shelf.collectAsState()
    var state by remember { mutableIntStateOf(0) }
    val linked =
        shelf.firstOrNull { e -> e.works.any { it.key == workKey } }?.works?.map { it.key }
            ?: listOfNotNull(workKey)
    val tasks =
        downloads.filter {
            (workKey == null || it.work.key in linked) &&
                when (state) {
                    1 -> it.state == "completed"
                    2 -> it.state in listOf("queued", "running")
                    3 -> it.state in listOf("failed", "paused")
                    else -> true
                }
        }
    Column {
        PageHeader("下载管理", vm::back)
        Row(
            Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 20.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            listOf("全部", "已离线", "下载中", "暂停 / 失败").forEachIndexed { i, label ->
                FilterChip(selected = state == i, onClick = { state = i }, label = { Text(label) })
            }
        }
        if (tasks.isEmpty()) EmptyState("暂无下载任务", "在作品详情下载整部漫画，或在章节目录选择章节。")
        LazyColumn(
            contentPadding = PaddingValues(20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            items(tasks, key = { it.id }) { task ->
                Column(
                    Modifier.fillMaxWidth()
                        .background(
                            MaterialTheme.colorScheme.surfaceVariant,
                            RoundedCornerShape(14.dp),
                        )
                        .padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(task.work.title, fontWeight = FontWeight.Bold)
                    Text(task.chapter.title)
                    SourceBadge(vm.sourceName(task.work.sourceId))
                    Text(
                        "${downloadLabel(task.state)} · ${task.completed} / ${task.total} 页",
                        fontSize = 12.sp,
                    )
                    if (task.total > 0)
                        LinearProgressIndicator(
                            progress = { task.completed.toFloat() / task.total },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    if (task.error.isNotBlank())
                        Text(task.error, color = MaterialTheme.colorScheme.error, fontSize = 12.sp)
                    Row {
                        when (task.state) {
                            "running",
                            "queued" ->
                                TextButton({ vm.launch { vm.repo.pauseDownload(task.id) } }) {
                                    Text("暂停")
                                }
                            "paused" ->
                                TextButton({ vm.launch { vm.repo.resumeDownload(task.id) } }) {
                                    Text("继续下载")
                                }
                            "failed" ->
                                TextButton({ vm.launch { vm.repo.retryDownload(task.id) } }) {
                                    Text("重试")
                                }
                            "completed" ->
                                TextButton({ vm.read(task.work, task.chapter) }) { Text("离线阅读") }
                        }
                        Spacer(Modifier.weight(1f))
                        TextButton({ vm.launch { vm.repo.cancelDownload(task.id) } }) {
                            Text(
                                if (task.state == "completed") "删除下载" else "取消",
                                color = MaterialTheme.colorScheme.error,
                            )
                        }
                    }
                }
            }
        }
    }
}

private fun downloadLabel(state: String) =
    when (state) {
        "running" -> "下载中"
        "queued" -> "等待下载"
        "paused" -> "已暂停"
        "completed" -> "已离线"
        "failed" -> "下载失败"
        else -> state
    }

@Composable
fun UpdatesScreen(vm: MangaViewModel) {
    val errors by vm.repo.updateErrors.collectAsState()
    LaunchedEffect(Unit) { vm.checkUpdates() }
    Column {
        PageHeader(
            "更新",
            actions = {
                IconButton(vm::checkUpdates) { Icon(Icons.Outlined.Refresh, "检查更新", tint = Teal) }
            },
        )
        errors.forEach { (key, error) ->
            Text(
                "${vm.repo.knownWork(key)?.title ?: "来源"}：$error",
                fontSize = 12.sp,
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.padding(horizontal = 20.dp, vertical = 4.dp),
            )
        }
        if (vm.updates.isEmpty()) EmptyState("暂时没有新章节", "书架作品的新章节会显示在这里。可以在作品详情关注来源更新。")
        LazyColumn(
            contentPadding = PaddingValues(20.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            items(vm.updates, key = { it.first.key }) { (work, chapters) ->
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    WorkRow(vm, work)
                    chapters.forEach { chapter ->
                        TextButton({ vm.read(work, chapter) }) {
                            Icon(Icons.Outlined.AutoAwesome, null)
                            Spacer(Modifier.width(8.dp))
                            Text(chapter.title)
                            Spacer(Modifier.weight(1f))
                            Text("阅读")
                        }
                    }
                }
            }
        }
    }
}
