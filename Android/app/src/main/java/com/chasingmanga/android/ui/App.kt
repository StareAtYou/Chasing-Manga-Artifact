@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package com.chasingmanga.android.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import coil.request.ImageRequest
import com.chasingmanga.android.*

val Teal = Color(0xFF28AEC1)

@Composable
fun MangaApp(vm: MangaViewModel) {
    val theme by vm.repo.theme.collectAsState()
    val dark =
        when (theme) {
            "dark" -> true
            "light" -> false
            else -> isSystemInDarkTheme()
        }
    MaterialTheme(
        colorScheme =
            if (dark)
                darkColorScheme(
                    primary = Teal,
                    secondary = Teal,
                    background = Color(0xFF141416),
                    surface = Color(0xFF141416),
                    surfaceVariant = Color(0xFF252528),
                )
            else
                lightColorScheme(
                    primary = Teal,
                    secondary = Teal,
                    background = Color.White,
                    surface = Color.White,
                    surfaceVariant = Color(0xFFF2F2F5),
                ),
        typography = Typography(),
    ) {
        val destination = vm.path.lastOrNull()
        BackHandler(vm.path.isNotEmpty()) { vm.back() }
        Scaffold(
            bottomBar = {
                if (destination !is Destination.Reader)
                    NavigationBar(
                        containerColor = MaterialTheme.colorScheme.surface,
                        tonalElevation = 0.dp,
                    ) {
                        val labels = listOf("书架", "推荐", "发现", "更新")
                        val icons =
                            listOf(
                                Icons.Outlined.LibraryBooks,
                                Icons.Outlined.Layers,
                                Icons.Outlined.Search,
                                Icons.Outlined.AutoAwesome,
                            )
                        labels.forEachIndexed { i, label ->
                            NavigationBarItem(
                                selected = vm.tab == i,
                                onClick = {
                                    vm.tab = i
                                    vm.path.clear()
                                },
                                icon = { Icon(icons[i], label) },
                                label = { Text(label) },
                                colors =
                                    NavigationBarItemDefaults.colors(
                                        indicatorColor = Color.Transparent,
                                        selectedIconColor = Teal,
                                        selectedTextColor = Teal,
                                    ),
                            )
                        }
                    }
            }
        ) { padding ->
            Box(Modifier.fillMaxSize().padding(padding)) {
                when (val route = destination) {
                    null ->
                        when (vm.tab) {
                            0 -> LibraryScreen(vm)
                            1 -> RecommendationsScreen(vm)
                            2 -> DiscoveryScreen(vm)
                            else -> UpdatesScreen(vm)
                        }
                    is Destination.Work -> WorkScreen(vm, route.work)
                    is Destination.Chapters -> ChapterScreen(vm, route.work)
                    is Destination.Reader -> ReaderScreen(vm, route.work, route.chapter)
                    is Destination.Column -> ColumnScreen(vm, route)
                    Destination.Sources -> SourcesScreen(vm)
                    Destination.Settings -> SettingsScreen(vm)
                    Destination.History -> HistoryScreen(vm)
                    is Destination.Downloads -> DownloadsScreen(vm, route.workKey)
                }
                if (vm.busy)
                    LinearProgressIndicator(Modifier.fillMaxWidth().align(Alignment.TopCenter))
            }
        }
        vm.message?.let {
            AlertDialog(
                onDismissRequest = { vm.message = null },
                title = { Text("操作未完成") },
                text = { Text(it) },
                confirmButton = { TextButton(onClick = { vm.message = null }) { Text("好") } },
            )
        }
    }
}

@Composable
fun PageHeader(
    title: String,
    back: (() -> Unit)? = null,
    actions: @Composable RowScope.() -> Unit = {},
) {
    Column(Modifier.fillMaxWidth()) {
        Row(
            Modifier.fillMaxWidth().height(52.dp).padding(horizontal = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (back != null)
                IconButton(onClick = back) {
                    Icon(Icons.AutoMirrored.Outlined.ArrowBack, "返回", tint = Teal)
                }
            Spacer(Modifier.weight(1f))
            actions()
        }
        Text(
            title,
            fontSize = 32.sp,
            fontWeight = FontWeight.Bold,
            modifier = Modifier.padding(start = 20.dp, end = 20.dp, bottom = 22.dp),
            maxLines = 2,
        )
    }
}

@Composable
fun SourceBadge(name: String) {
    Text(
        name,
        color = Teal,
        fontSize = 12.sp,
        modifier =
            Modifier.background(Teal.copy(alpha = .09f), RoundedCornerShape(30.dp))
                .padding(horizontal = 10.dp, vertical = 5.dp),
        maxLines = 1,
    )
}

@Composable
fun Cover(work: MangaWork, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    AsyncImage(
        model =
            ImageRequest.Builder(context)
                .data(work.cover)
                .setHeader("Referer", work.url)
                .setHeader("User-Agent", SourceEngine.USER_AGENT)
                .apply {
                    android.webkit.CookieManager.getInstance()
                        .getCookie(work.cover)
                        ?.takeIf { it.isNotBlank() }
                        ?.let { setHeader("Cookie", it) }
                }
                .crossfade(true)
                .build(),
        contentDescription = work.title,
        contentScale = ContentScale.Crop,
        modifier =
            modifier
                .aspectRatio(5f / 7f)
                .background(MaterialTheme.colorScheme.surfaceVariant, RoundedCornerShape(10.dp))
                .then(Modifier.clipShape()),
    )
}

private fun Modifier.clipShape() =
    this.then(Modifier.clip(androidx.compose.foundation.shape.RoundedCornerShape(10.dp)))

@Composable
fun EmptyState(
    title: String,
    description: String,
    icon: @Composable () -> Unit = {
        Icon(
            Icons.Outlined.MenuBook,
            null,
            Modifier.size(48.dp),
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    },
    action: @Composable () -> Unit = {},
) {
    Column(
        Modifier.fillMaxWidth().padding(vertical = 60.dp, horizontal = 28.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        icon()
        Text(title, fontSize = 22.sp, fontWeight = FontWeight.Bold)
        Text(description, color = MaterialTheme.colorScheme.onSurfaceVariant)
        action()
    }
}

@Composable
fun SmallHeading(title: String, subtitle: String = "", action: (@Composable () -> Unit)? = null) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, fontSize = 22.sp, fontWeight = FontWeight.Bold)
            if (subtitle.isNotEmpty())
                Text(subtitle, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        action?.invoke()
    }
}

@Composable
fun WorkRow(vm: MangaViewModel, work: MangaWork, onClick: () -> Unit = { vm.openDetails(work) }) {
    Row(
        Modifier.fillMaxWidth()
            .background(
                MaterialTheme.colorScheme.surfaceVariant.copy(alpha = .65f),
                RoundedCornerShape(14.dp),
            )
            .clickable(onClick = onClick)
            .padding(12.dp),
        horizontalArrangement = Arrangement.spacedBy(14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Cover(work, Modifier.width(60.dp))
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(work.title, fontWeight = FontWeight.Bold, maxLines = 2)
            SourceBadge(vm.sourceName(work.sourceId))
            if (work.author.isNotEmpty())
                Text(
                    work.author,
                    fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
        }
        Icon(Icons.Outlined.ChevronRight, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}
