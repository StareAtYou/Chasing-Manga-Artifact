package com.chasingmanga.android.ui

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import com.chasingmanga.android.*

@Composable
fun SettingsScreen(vm: MangaViewModel) {
    val theme by vm.repo.theme.collectAsState()
    val notifications by vm.repo.notifications.collectAsState()
    val context = LocalContext.current
    val permission =
        rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            vm.launch { vm.repo.setNotifications(granted) }
        }
    var cleared by remember { mutableStateOf(false) }
    Column {
        PageHeader("设置", vm::back)
        Column(
            Modifier.verticalScroll(rememberScrollState()).padding(22.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Text(
                "外观",
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            listOf("system" to "跟随系统", "light" to "浅色", "dark" to "深色").forEach { (value, label) ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    RadioButton(theme == value, { vm.launch { vm.repo.setTheme(value) } })
                    Text(label)
                }
            }
            HorizontalDivider()
            Text(
                "更新提醒",
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("新章节通知", modifier = Modifier.weight(1f))
                Switch(
                    notifications,
                    { enabled ->
                        if (
                            enabled &&
                                Build.VERSION.SDK_INT >= 33 &&
                                ContextCompat.checkSelfPermission(
                                    context,
                                    Manifest.permission.POST_NOTIFICATIONS,
                                ) != PackageManager.PERMISSION_GRANTED
                        )
                            permission.launch(Manifest.permission.POST_NOTIFICATIONS)
                        else vm.launch { vm.repo.setNotifications(enabled) }
                    },
                )
            }
            Text(
                "关闭通知或拒绝权限时，更新列表仍可使用。",
                fontSize = 12.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            HorizontalDivider()
            Text(
                "本地存储",
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text("自动缓存上限 256 MB · 长图按需分块解码")
            TextButton({
                vm.launch {
                    vm.repo.clearCache()
                    cleared = true
                }
            }) {
                Text("清理自动缓存")
            }
            if (cleared) Text("自动缓存已清理", color = Teal, fontSize = 12.sp)
            Text(
                "清理缓存会保留已下载章节。",
                fontSize = 12.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            HorizontalDivider()
            Text(
                "书架、阅读进度和已下载章节保存在本机，不提供账户或同步。",
                fontSize = 12.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}
