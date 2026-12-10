package com.chasingmanga.android.ui

import android.annotation.SuppressLint
import android.webkit.CookieManager
import android.webkit.WebView
import android.webkit.WebViewClient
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
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.chasingmanga.android.*
import java.net.URI
import java.util.UUID

@Composable
fun SourcesScreen(vm: MangaViewModel) {
    val sources by vm.repo.sources.collectAsState()
    var editing by remember { mutableStateOf<MangaSource?>(null) }
    var adding by remember { mutableStateOf(false) }
    var deleting by remember { mutableStateOf<MangaSource?>(null) }
    var browsing by remember { mutableStateOf<MangaSource?>(null) }
    Column {
        PageHeader(
            "漫画源",
            vm::back,
            actions = {
                IconButton({ adding = true }) { Icon(Icons.Outlined.Add, "添加漫画源", tint = Teal) }
            },
        )
        LazyColumn(
            contentPadding = PaddingValues(20.dp),
            verticalArrangement = Arrangement.spacedBy(18.dp),
        ) {
            items(sources.filterNot(BuiltinSourcePolicy::isRetired), key = { it.id }) { source ->
                Column(
                    Modifier.fillMaxWidth()
                        .background(
                            MaterialTheme.colorScheme.surfaceVariant,
                            RoundedCornerShape(15.dp),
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
                        Switch(
                            source.enabled,
                            { vm.launch { vm.repo.saveSource(source.copy(enabled = it)) } },
                        )
                    }
                    Text(
                        source.baseUrl,
                        fontSize = 12.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                        SourceBadge(
                            if (source.kind == "unavailable") "暂不可用"
                            else if (source.kind == "unbound") "需要检测" else "已绑定解析器"
                        )
                        if (source.custom) SourceBadge("自定义来源")
                    }
                    Text(
                        source.kind,
                        fontSize = 11.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Row(Modifier.horizontalScroll(rememberScrollState())) {
                        TextButton({ editing = source }) { Text("编辑 / 检测", fontSize = 12.sp) }
                        TextButton({ vm.inspectSource(source) }, enabled = source.enabled) {
                            Text("检查浏览与搜索", fontSize = 12.sp)
                        }
                        TextButton({ browsing = source }) { Text("打开来源页面", fontSize = 12.sp) }
                        TextButton({ deleting = source }) {
                            Text("删除", fontSize = 12.sp, color = MaterialTheme.colorScheme.error)
                        }
                    }
                    if (vm.sourceLoading[source.id] == true)
                        LinearProgressIndicator(Modifier.fillMaxWidth())
                    vm.sourceErrors[source.id]?.let {
                        Text(it, fontSize = 12.sp, color = MaterialTheme.colorScheme.error)
                    }
                    vm.catalogs[source.id]?.let {
                        Text(
                            "已读取 ${it.sections.sumOf{s->s.works.size}} 个作品 · ${it.genres.size} 个分类",
                            fontSize = 12.sp,
                            color = Teal,
                        )
                    }
                }
            }
        }
    }
    if (adding || editing != null)
        SourceEditor(
            vm,
            editing,
            onDismiss = {
                adding = false
                editing = null
            },
        )
    deleting?.let { source ->
        AlertDialog(
            onDismissRequest = { deleting = null },
            title = { Text("删除漫画源？") },
            text = { Text("删除源配置后，书架、进度和已下载章节会保留。") },
            confirmButton = {
                TextButton({
                    vm.launch { vm.repo.removeSource(source.id) }
                    deleting = null
                }) {
                    Text("删除源配置", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = { TextButton({ deleting = null }) { Text("取消") } },
        )
    }
    browsing?.let { source -> SourceBrowser(vm, source) { browsing = null } }
}

@Composable
private fun SourceEditor(vm: MangaViewModel, source: MangaSource?, onDismiss: () -> Unit) {
    var name by remember { mutableStateOf(source?.name ?: "") }
    var url by remember { mutableStateOf(source?.baseUrl ?: "") }
    var samples by remember { mutableStateOf("") }
    var detecting by remember { mutableStateOf(false) }
    var report by remember { mutableStateOf<String?>(null) }
    var preview by remember { mutableStateOf<android.graphics.Bitmap?>(null) }
    var bound by remember { mutableStateOf(source) }
    var job by remember { mutableStateOf<kotlinx.coroutines.Job?>(null) }
    DisposableEffect(Unit) { onDispose { job?.cancel() } }
    Dialog(onDismiss, DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize()) {
            Column {
                PageHeader(if (source == null) "添加漫画源" else "编辑漫画源", onDismiss)
                Column(
                    Modifier.verticalScroll(rememberScrollState()).padding(22.dp),
                    verticalArrangement = Arrangement.spacedBy(16.dp),
                ) {
                    Text("来源信息", fontWeight = FontWeight.Bold)
                    OutlinedTextField(
                        name,
                        { name = it },
                        label = { Text("名称") },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        url,
                        { url = it },
                        label = { Text("https://漫画网站") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Text(
                        "输入网站地址，应用会尝试已有解析方式。",
                        fontSize = 12.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text("样本链接（可选）", fontWeight = FontWeight.Bold)
                    OutlinedTextField(
                        samples,
                        { samples = it },
                        label = { Text("每行一个漫画详情链接") },
                        minLines = 3,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Text(
                        "请提供实际作品详情链接。检测成功后会保存已验证的解析器类型；不同作品的样本越充分，检测越可靠。",
                        fontSize = 12.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    if (detecting) {
                        LinearProgressIndicator(Modifier.fillMaxWidth())
                        Text("正在检测作品、章节与正文…")
                        TextButton({
                            job?.cancel()
                            detecting = false
                        }) {
                            Text("取消检测")
                        }
                    } else
                        Button(
                            onClick = {
                                job =
                                    vm.launch {
                                        val canonical = URI(url.trim())
                                        require(
                                            canonical.scheme in listOf("http", "https") &&
                                                !canonical.host.isNullOrBlank()
                                        ) {
                                            "请输入有效来源网址"
                                        }
                                        val current =
                                            (bound
                                                    ?: MangaSource(
                                                        UUID.randomUUID().toString(),
                                                        name.ifBlank { canonical.host },
                                                        url.trim(),
                                                        "unbound",
                                                        true,
                                                        true,
                                                    ))
                                                .copy(
                                                    name = name.ifBlank { canonical.host },
                                                    baseUrl = url.trim(),
                                                )
                                        val links =
                                            samples
                                                .lines()
                                                .map { it.trim() }
                                                .filter { it.isNotEmpty() }
                                        detecting = true
                                        report = null
                                        try {
                                            val verifying = current.copy(enabled = true)
                                            val discoveredLinks =
                                                links.ifEmpty {
                                                    listOf(
                                                        discoverSourceSample(vm.engine, verifying)
                                                    )
                                                }
                                            var kind: String? = null
                                            for (sample in discoveredLinks) {
                                                val detected = vm.engine.detect(verifying, sample)
                                                require(kind == null || kind == detected) {
                                                    "样本使用不同解析方式，请检查来源"
                                                }
                                                kind = detected
                                                val verified = verifying.copy(kind = detected)
                                                val detail = vm.engine.details(verified, sample)
                                                val chapters = vm.engine.chapters(verified, detail)
                                                require(chapters.isNotEmpty()) { "未取得章节目录" }
                                                val pages =
                                                    vm.engine.pages(verified, chapters.first())
                                                require(pages.isNotEmpty()) { "未取得正文页" }
                                                val bytes =
                                                    vm.engine.imageBytes(verified, pages.first())
                                                preview =
                                                    kotlinx.coroutines.withContext(
                                                        kotlinx.coroutines.Dispatchers.IO
                                                    ) {
                                                        val bounds =
                                                            android.graphics.BitmapFactory.Options()
                                                                .apply { inJustDecodeBounds = true }
                                                        android.graphics.BitmapFactory
                                                            .decodeByteArray(
                                                                bytes,
                                                                0,
                                                                bytes.size,
                                                                bounds,
                                                            )
                                                        var sampleSize = 1
                                                        while (
                                                            bounds.outWidth / sampleSize > 600 ||
                                                                bounds.outHeight / sampleSize > 900
                                                        ) sampleSize *= 2
                                                        android.graphics.BitmapFactory
                                                            .decodeByteArray(
                                                                bytes,
                                                                0,
                                                                bytes.size,
                                                                android.graphics.BitmapFactory
                                                                    .Options()
                                                                    .apply {
                                                                        inSampleSize = sampleSize
                                                                    },
                                                            )
                                                    }
                                                require(preview != null) { "正文图片解码失败" }
                                            }
                                            val saved =
                                                current.copy(kind = kind ?: error("未识别到解析器"))
                                            vm.repo.saveSource(saved)
                                            bound = saved
                                            report = "检测通过 · 已保存解析器：${saved.kind}\n作品、章节和正文解析已验证。"
                                            vm.refreshSource(saved)
                                        } catch (e: kotlinx.coroutines.CancellationException) {
                                            throw e
                                        } catch (e: Exception) {
                                            report =
                                                "检测未通过：${e.localizedMessage}\n请检查网址或补充作品详情样本链接。"
                                        } finally {
                                            detecting = false
                                        }
                                    }
                            },
                            shape = RoundedCornerShape(10.dp),
                        ) {
                            Text(if (bound == null) "添加并检测" else "保存并重新检测")
                        }
                    preview?.let {
                        androidx.compose.foundation.Image(
                            it.asImageBitmap(),
                            "已验证的正文预览",
                            Modifier.fillMaxWidth().heightIn(max = 240.dp),
                            contentScale = androidx.compose.ui.layout.ContentScale.Fit,
                        )
                    }
                    report?.let {
                        Text(
                            it,
                            fontSize = 14.sp,
                            color =
                                if (it.startsWith("检测通过")) Teal else MaterialTheme.colorScheme.error,
                        )
                    }
                }
            }
        }
    }
}

@SuppressLint("SetJavaScriptEnabled")
@Composable
private fun SourceBrowser(vm: MangaViewModel, source: MangaSource, onDismiss: () -> Unit) {
    var web by remember { mutableStateOf<WebView?>(null) }
    DisposableEffect(Unit) {
        onDispose {
            web?.destroy()
            web = null
        }
    }
    Dialog(onDismiss, DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize()) {
            Column {
                PageHeader(source.name, onDismiss)
                TextButton({
                    CookieManager.getInstance().flush()
                    vm.refreshSource(source)
                    onDismiss()
                }) {
                    Text("保存访问状态并重试")
                }
                AndroidView(
                    factory = { context ->
                        WebView(context).apply {
                            settings.userAgentString = SourceEngine.USER_AGENT
                            settings.javaScriptEnabled = true
                            settings.domStorageEnabled = true
                            settings.allowFileAccess = false
                            settings.allowContentAccess = false
                            webViewClient = WebViewClient()
                            CookieManager.getInstance().setAcceptCookie(true)
                            loadUrl(source.baseUrl)
                            web = this
                        }
                    },
                    modifier = Modifier.fillMaxWidth().weight(1f),
                )
            }
        }
    }
}

/** Find an actual work URL from the source's declared browse structure before detection. */
private suspend fun discoverSourceSample(engine: SourceEngine, source: MangaSource): String {
    val host = URI(source.baseUrl).host
    val registered = engine.builtins.firstOrNull { URI(it.baseUrl).host == host }
    val candidates =
        buildList {
                if (registered != null && registered.enabled)
                    add(source.copy(kind = registered.kind))
                if (source.kind !in setOf("unbound", "unavailable")) add(source)
                add(source.copy(kind = "html-declared-v1"))
                add(source.copy(kind = "json-declared-v1"))
            }
            .distinctBy { it.kind }
    for (candidate in candidates) {
        try {
            engine.browse(candidate).firstOrNull()?.let {
                return it.url
            }
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            /* A different declared browse template may match. */
        }
    }
    // A source may place its only work directly on its root document.
    try {
        engine.detect(source, source.baseUrl)
        return source.baseUrl
    } catch (cancelled: kotlinx.coroutines.CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        error("首页未发现可验证的作品，请填写至少一个作品详情样本链接")
    }
}
