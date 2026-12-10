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
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.chasingmanga.android.*
import java.text.SimpleDateFormat
import java.util.*

@Composable
fun RecommendationsScreen(vm: MangaViewModel) {
    val sources by vm.repo.sources.collectAsState()
    var genresOpen by remember { mutableStateOf(false) }
    LaunchedEffect(sources) { vm.refreshCatalogs() }
    Column {
        PageHeader(
            "推荐",
            actions = {
                IconButton({ vm.refreshCatalogs(true) }) {
                    Icon(Icons.Outlined.Refresh, "刷新推荐", tint = Teal)
                }
                IconButton({ vm.path.add(Destination.Sources) }) {
                    Icon(Icons.Outlined.Tune, "管理漫画源", tint = Teal)
                }
            },
        )
        LazyColumn(
            contentPadding = PaddingValues(start = 22.dp, end = 22.dp, bottom = 26.dp),
            verticalArrangement = Arrangement.spacedBy(28.dp),
        ) {
            item {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        SimpleDateFormat("yyyy年M月d日 EEEE", Locale.CHINESE).format(Date()),
                        fontSize = 15.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text("发现下一部好漫画", fontSize = 28.sp, fontWeight = FontWeight.Bold)
                    Text(
                        "按各来源的真实榜单和分类浏览，自行选择阅读来源。",
                        fontSize = 15.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            val featured =
                sources
                    .filter { it.enabled }
                    .mapNotNull { source ->
                        vm.catalogs[source.id]
                            ?.sections
                            ?.firstOrNull { it.works.isNotEmpty() }
                            ?.let { source to it }
                    }
            if (featured.isNotEmpty())
                item {
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                        items(featured, key = { it.first.id }) { (source, section) ->
                            val work = section.works.first()
                            Column(
                                Modifier.width(308.dp)
                                    .background(
                                        Brush.linearGradient(
                                            listOf(Teal.copy(alpha = .17f), Teal.copy(alpha = .04f))
                                        ),
                                        RoundedCornerShape(26.dp),
                                    )
                                    .clickable { vm.openDetails(work) }
                                    .padding(22.dp),
                                verticalArrangement = Arrangement.spacedBy(14.dp),
                            ) {
                                Text(
                                    "${source.name} · ${section.title}",
                                    fontSize = 14.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                Text(
                                    "原站推荐",
                                    fontSize = 12.sp,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                Row(
                                    horizontalArrangement = Arrangement.spacedBy(16.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Cover(work, Modifier.width(96.dp))
                                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                        Text(
                                            work.title,
                                            fontSize = 20.sp,
                                            fontWeight = FontWeight.Bold,
                                            maxLines = 3,
                                        )
                                        Text(
                                            "从原站榜单开始探索",
                                            fontSize = 13.sp,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                        Text("➜ 查看漫画", fontWeight = FontWeight.Bold, color = Teal)
                                    }
                                }
                            }
                        }
                    }
                }
            val genres =
                sources
                    .filter { it.enabled }
                    .flatMap { source ->
                        vm.catalogs[source.id]?.genres.orEmpty().map { source to it }
                    }
            if (genres.isNotEmpty())
                item {
                    Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
                        Row(
                            Modifier.fillMaxWidth().clickable { genresOpen = !genresOpen },
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text("按分类发现", fontSize = 22.sp, fontWeight = FontWeight.Bold)
                            Text(
                                "  ${genres.map{it.second.title}.distinct().size} 类",
                                fontSize = 12.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Spacer(Modifier.weight(1f))
                            Icon(
                                if (genresOpen) Icons.Outlined.ExpandLess
                                else Icons.Outlined.ExpandMore,
                                null,
                            )
                        }
                        if (genresOpen)
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                genres
                                    .distinctBy { it.second.title }
                                    .forEach { (source, genre) ->
                                        OutlinedButton(
                                            {
                                                vm.path.add(
                                                    Destination.Column(
                                                        source,
                                                        genre.title,
                                                        genre.url,
                                                    )
                                                )
                                            },
                                            shape = RoundedCornerShape(12.dp),
                                        ) {
                                            Text(genre.title)
                                        }
                                    }
                            }
                    }
                }
            sources
                .filter { it.enabled }
                .forEach { source ->
                    vm.catalogs[source.id]
                        ?.sections
                        ?.filter { it.works.isNotEmpty() }
                        ?.forEach { section ->
                            item(key = "${source.id}:${section.title}") {
                                Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
                                    SmallHeading(
                                        section.title,
                                        "原站榜单 · ${source.name}",
                                        action = {
                                            TextButton({
                                                vm.path.add(
                                                    Destination.Column(
                                                        source,
                                                        section.title,
                                                        section.url,
                                                    )
                                                )
                                            }) {
                                                Text("查看全部")
                                            }
                                        },
                                    )
                                    WorkRail(vm, section.works)
                                }
                            }
                        }
                }
            item { SmallHeading("探索来源专栏") }
            items(sources.filter { it.enabled }, key = { "source:" + it.id }) { source ->
                Column(
                    Modifier.fillMaxWidth()
                        .background(
                            MaterialTheme.colorScheme.surfaceVariant,
                            RoundedCornerShape(16.dp),
                        )
                        .padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            source.name,
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier.weight(1f),
                        )
                        if (vm.sourceLoading[source.id] == true)
                            CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                    }
                    Text(
                        "${vm.catalogs[source.id]?.genres?.size ?: 0} 个原站分类",
                        fontSize = 12.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    OutlinedButton({ vm.path.add(Destination.Column(source, source.name)) }) {
                        Text("进入专栏")
                    }
                    vm.sourceErrors[source.id]?.let {
                        Text(
                            it,
                            fontSize = 12.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        TextButton({ vm.refreshSource(source) }) { Text("重试此来源") }
                    }
                }
            }
            if (featured.isEmpty() && vm.sourceLoading.values.none { it })
                item { EmptyState("暂未取得最新推荐", "重试来源，或在源管理中检测解析。已下载漫画仍在书架中。") }
        }
    }
}

@Composable
fun WorkRail(vm: MangaViewModel, works: List<MangaWork>) {
    LazyRow(horizontalArrangement = Arrangement.spacedBy(17.dp)) {
        items(works.distinctBy { it.key }, key = { it.key }) { work ->
            Column(
                Modifier.width(110.dp).clickable { vm.openDetails(work) },
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Cover(work, Modifier.fillMaxWidth())
                Text(work.title, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, maxLines = 2)
            }
        }
    }
}

@Composable
fun ColumnScreen(vm: MangaViewModel, route: Destination.Column) {
    var works by remember(route) { mutableStateOf<List<MangaWork>>(emptyList()) }
    var loading by remember(route) { mutableStateOf(true) }
    var error by remember(route) { mutableStateOf<String?>(null) }
    var reload by remember { mutableIntStateOf(0) }
    var nextUrl by remember(route) { mutableStateOf<String?>(null) }
    var loadingMore by remember { mutableStateOf(false) }
    LaunchedEffect(route, reload) {
        loading = true
        error = null
        try {
            if (route.url.isBlank()) {
                val catalog = vm.engine.catalog(route.source)
                vm.catalogs[route.source.id] = catalog
                works =
                    catalog.sections
                        .flatMap { it.works }
                        .distinctBy { it.key }
                        .ifEmpty { vm.engine.browse(route.source) }
            } else {
                val result = vm.engine.catalogPageResult(route.source, route.url)
                works = result.works
                nextUrl = result.nextUrl
            }
        } catch (e: Exception) {
            error = e.localizedMessage
        } finally {
            loading = false
        }
    }
    Column {
        PageHeader(
            route.title,
            vm::back,
            actions = {
                IconButton({ reload++ }) { Icon(Icons.Outlined.Refresh, "刷新专栏", tint = Teal) }
            },
        )
        LazyColumn(
            contentPadding = PaddingValues(20.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            if (route.url.isBlank())
                item {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        vm.catalogs[route.source.id]?.genres.orEmpty().forEach { genre ->
                            AssistChip(
                                onClick = {
                                    vm.path.add(
                                        Destination.Column(route.source, genre.title, genre.url)
                                    )
                                },
                                label = { Text(genre.title) },
                            )
                        }
                    }
                }
            if (loading) item { LinearProgressIndicator(Modifier.fillMaxWidth()) }
            error?.let {
                item {
                    Text(it, color = MaterialTheme.colorScheme.error)
                    TextButton({ reload++ }) { Text("重试") }
                }
            }
            items(works, key = { it.key }) { WorkRow(vm, it) }
            if (nextUrl != null)
                item {
                    OutlinedButton(
                        enabled = !loadingMore,
                        onClick = {
                            vm.launch {
                                loadingMore = true
                                try {
                                    val result =
                                        vm.engine.catalogPageResult(route.source, nextUrl!!)
                                    works = (works + result.works).distinctBy { it.key }
                                    nextUrl = result.nextUrl
                                } finally {
                                    loadingMore = false
                                }
                            }
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        if (loadingMore)
                            CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                        else Text("加载下一页")
                    }
                }
            if (!loading && works.isEmpty()) item { EmptyState("暂无作品", "该分类尚未返回作品，请重试或检查来源。") }
        }
    }
}

@Composable
fun DiscoveryScreen(vm: MangaViewModel) {
    val sources by vm.repo.sources.collectAsState()
    var scopeMenu by remember { mutableStateOf(false) }
    var customize by remember { mutableStateOf(false) }
    var link by remember { mutableStateOf(false) }
    val selected = sources.filter { it.enabled && (vm.scopeIds == null || it.id in vm.scopeIds!!) }
    Column {
        PageHeader(
            "发现",
            actions = {
                IconButton({ vm.search() }) { Icon(Icons.Outlined.Refresh, "刷新搜索", tint = Teal) }
                IconButton({ link = true }) { Icon(Icons.Outlined.Link, "打开作品链接", tint = Teal) }
                IconButton({ vm.path.add(Destination.Sources) }) {
                    Icon(Icons.Outlined.Tune, "管理漫画源", tint = Teal)
                }
            },
        )
        OutlinedTextField(
            value = vm.query,
            onValueChange = { vm.search(it) },
            placeholder = { Text("搜索漫画名称") },
            singleLine = true,
            leadingIcon = { Icon(Icons.Outlined.Search, null) },
            trailingIcon = {
                if (vm.query.isNotBlank())
                    IconButton({ vm.search("") }) { Icon(Icons.Outlined.Close, "清空搜索") }
            },
            shape = RoundedCornerShape(12.dp),
            modifier = Modifier.padding(horizontal = 20.dp).fillMaxWidth(),
        )
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("搜索范围", fontSize = 14.sp)
            Spacer(Modifier.weight(1f))
            Box {
                TextButton({ scopeMenu = true }) {
                    Text(
                        if (vm.scopeIds == null) "全部漫画源"
                        else if (selected.size == 1) selected.first().name
                        else "自定义范围 · ${selected.size} 源"
                    )
                    Icon(Icons.Outlined.ExpandMore, null)
                }
                DropdownMenu(expanded = scopeMenu, onDismissRequest = { scopeMenu = false }) {
                    DropdownMenuItem(
                        text = { Text("全部漫画源") },
                        onClick = {
                            vm.setScope(null)
                            scopeMenu = false
                        },
                    )
                    sources
                        .filter { it.enabled }
                        .forEach { s ->
                            DropdownMenuItem(
                                text = { Text(s.name) },
                                onClick = {
                                    vm.setScope(setOf(s.id))
                                    scopeMenu = false
                                },
                            )
                        }
                    DropdownMenuItem(
                        text = { Text("自定义多源…") },
                        onClick = {
                            scopeMenu = false
                            customize = true
                        },
                    )
                }
            }
        }
        LazyColumn(
            contentPadding = PaddingValues(horizontal = 20.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            item {
                Text(
                    if (selected.isEmpty()) "当前范围没有可搜索来源"
                    else "将在 ${selected.size} 个已启用的漫画源中搜索，结果保留来源标识。",
                    fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (vm.searching)
                item {
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                    Text("正在搜索，结果会逐步显示…", fontSize = 12.sp)
                }
            vm.sourceErrors.forEach { (id, error) ->
                item {
                    Text(
                        "${vm.sourceName(id)}：$error",
                        fontSize = 12.sp,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }
            if (vm.query.isNotBlank()) {
                item { Text("搜索结果 · ${vm.searchResults.size}", fontWeight = FontWeight.Bold) }
                items(vm.searchResults, key = { it.key }) { WorkRow(vm, it) }
                if (!vm.searching && vm.searchResults.isEmpty())
                    item { EmptyState("没有找到漫画", "试试作品别名或更短的关键词。") }
            } else {
                val opened = vm.opened.values.toList()
                if (opened.isNotEmpty()) {
                    item { Text("已验证的作品", fontWeight = FontWeight.Bold) }
                    items(opened, key = { it.key }) { WorkRow(vm, it) }
                } else
                    item {
                        EmptyState(
                            "寻找喜欢的漫画",
                            "搜索作品名称、打开作品链接，或前往推荐浏览分类和来源专栏。",
                            icon = {
                                Icon(Icons.Outlined.Search, null, Modifier.size(48.dp), tint = Teal)
                            },
                        )
                    }
                item { Button({ vm.tab = 1 }) { Text("浏览推荐与分类") } }
            }
        }
    }
    if (customize)
        AlertDialog(
            onDismissRequest = { customize = false },
            title = { Text("自定义搜索范围") },
            text = {
                Column {
                    Row {
                        TextButton({ vm.setScope(null) }) { Text("全选") }
                        TextButton({ vm.setScope(emptySet()) }) { Text("清空选择") }
                    }
                    sources
                        .filter { it.enabled }
                        .forEach { source ->
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Checkbox(
                                    checked = source in selected,
                                    onCheckedChange = { enabled ->
                                        vm.setScope(
                                            if (enabled) selected.map { it.id }.toSet() + source.id
                                            else selected.map { it.id }.toSet() - source.id
                                        )
                                    },
                                )
                                Text(source.name)
                            }
                        }
                }
            },
            confirmButton = { TextButton({ customize = false }) { Text("完成") } },
        )
    if (link) OpenLinkDialog(vm, onDismiss = { link = false })
}

@Composable
fun OpenLinkDialog(
    vm: MangaViewModel,
    onDismiss: () -> Unit,
    onLoaded: ((MangaWork) -> Unit)? = null,
) {
    val sources by vm.repo.sources.collectAsState()
    var url by remember { mutableStateOf("") }
    var selected by remember { mutableStateOf(sources.firstOrNull { it.enabled }?.id) }
    var menu by remember { mutableStateOf(false) }
    var loading by remember { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("打开作品链接") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Box {
                    OutlinedButton({ menu = true }) {
                        Text(sources.firstOrNull { it.id == selected }?.name ?: "选择来源")
                    }
                    DropdownMenu(menu, { menu = false }) {
                        sources
                            .filter { it.enabled }
                            .forEach { s ->
                                DropdownMenuItem(
                                    text = { Text(s.name) },
                                    onClick = {
                                        selected = s.id
                                        menu = false
                                    },
                                )
                            }
                    }
                }
                OutlinedTextField(
                    url,
                    { url = it },
                    label = { Text("作品详情 URL") },
                    singleLine = true,
                )
                Text("选择对应来源，读取作品资料和章节目录。", fontSize = 12.sp)
                if (loading) LinearProgressIndicator(Modifier.fillMaxWidth())
            }
        },
        confirmButton = {
            TextButton(
                enabled = !loading,
                onClick = {
                    vm.launch {
                        val source = sources.firstOrNull { it.id == selected } ?: error("请选择来源")
                        require(url.startsWith("https://") || url.startsWith("http://")) {
                            "请输入有效作品链接"
                        }
                        loading = true
                        try {
                            val work = vm.engine.details(source, url.trim())
                            vm.opened[work.key] = work
                            onDismiss()
                            if (onLoaded != null) onLoaded(work) else vm.openDetails(work)
                        } finally {
                            loading = false
                        }
                    }
                },
            ) {
                Text("核对作品")
            }
        },
        dismissButton = { TextButton(onDismiss) { Text("取消") } },
    )
}
