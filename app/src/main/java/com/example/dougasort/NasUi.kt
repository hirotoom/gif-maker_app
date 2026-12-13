package com.example.dougasort

import android.Manifest
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.work.WorkInfo
import androidx.work.WorkManager

private val NasColor = Color(0xFF1565C0)

/**
 * The NAS controls above the bottom bar: send the selection, show progress, and move what has safely
 * arrived to the trash (through the same system confirmation as every other deletion).
 */
@Composable
fun NasPanel(
    vm: MainViewModel,
    selected: List<VideoItem>,
    onQueued: () -> Unit,
    requestDelete: (List<VideoItem>) -> Unit,
) {
    val ctx = LocalContext.current
    val videos by vm.videos.collectAsState()
    val meta by vm.meta.collectAsState()
    val infos by remember { WorkManager.getInstance(ctx).getWorkInfosForUniqueWorkFlow(UploadWorker.WORK_NAME) }
        .collectAsState(initial = emptyList<WorkInfo>())
    val active = infos.firstOrNull { it.state == WorkInfo.State.RUNNING }
        ?: infos.firstOrNull { it.state == WorkInfo.State.ENQUEUED || it.state == WorkInfo.State.BLOCKED }
    val progress = active?.progress?.getString(UploadWorker.KEY_TEXT)
    // Recomputed whenever the upload moves on, because it reads what the worker has recorded.
    val sent = remember(videos, infos) { NasStore.sentAmong(ctx, videos) }
    val message = remember(infos) { NasStore.message(ctx) }

    var showSettings by remember { mutableStateOf(false) }
    var confirm by remember { mutableStateOf<List<VideoItem>?>(null) }

    // When an upload that we watched finishes, ask right away to clear the sent videos.
    var watching by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(active == null, sent.size) {
        if (active != null) {
            watching = true
        } else if (watching && sent.isNotEmpty()) {
            watching = false
            requestDelete(sent)
        }
    }

    val begin: (List<VideoItem>) -> Unit = { chosen ->
        NasStore.enqueue(
            ctx,
            chosen.map { v ->
                QueuedUpload(v.id, v.name, v.size, v.dateAdded, meta[v.id]?.tags.orEmpty().toList())
            },
        )
        NasStore.setMessage(ctx, "")
        UploadWorker.start(ctx)
        onQueued()
    }
    var waiting by remember { mutableStateOf<List<VideoItem>>(emptyList()) }
    val permissions = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        // Uploading works without them (no notification, no recording location), so go on either way.
        begin(waiting)
        waiting = emptyList()
    }

    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        if (progress != null) {
            Text(progress, fontSize = 12.sp, maxLines = 1)
            LinearProgressIndicator(
                progress = { (active?.progress?.getInt(UploadWorker.KEY_PERCENT, 0) ?: 0) / 100f },
                modifier = Modifier.fillMaxWidth(),
            )
        } else if (message.isNotEmpty()) {
            Text(message, fontSize = 12.sp)
        }
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            if (selected.isNotEmpty()) {
                ActionButton(
                    "NASへ送る ${selected.size}件",
                    { if (NasStore.server(ctx).isEmpty()) showSettings = true else confirm = selected },
                    Modifier.weight(1f),
                    NasColor,
                )
            } else if (sent.isNotEmpty()) {
                ActionButton(
                    "送信済み ${sent.size}件をゴミ箱へ",
                    { requestDelete(sent) },
                    Modifier.weight(1f),
                    NasColor,
                )
            }
            if (active != null) ActionButton("送信中止", { UploadWorker.cancel(ctx) })
            ActionButton("NAS設定", { showSettings = true })
        }
    }

    confirm?.let { chosen ->
        AlertDialog(
            onDismissRequest = { confirm = null },
            title = { Text("NASへ送る") },
            text = {
                Text(
                    "${chosen.size}件(${formatSize(chosen.sumOf { it.size })})を送ります。\n" +
                        "届いたことを確認した後、ゴミ箱へ移すか聞きます。モバイル通信では通信量に注意してください。",
                )
            },
            confirmButton = {
                TextButton({
                    confirm = null
                    waiting = chosen
                    val wanted = mutableListOf(Manifest.permission.ACCESS_MEDIA_LOCATION)
                    if (Build.VERSION.SDK_INT >= 33) wanted += Manifest.permission.POST_NOTIFICATIONS
                    permissions.launch(wanted.toTypedArray())
                }) { Text("送る") }
            },
            dismissButton = { TextButton({ confirm = null }) { Text("やめる") } },
        )
    }

    if (showSettings) {
        var address by remember { mutableStateOf(NasStore.server(ctx)) }
        val valid = address.isBlank() || address.trim().startsWith("https://")
        AlertDialog(
            onDismissRequest = { showSettings = false },
            title = { Text("NASの送信先") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("MyCloud を開くときのアドレスを入力します。Tailscale の接続が必要です。")
                    OutlinedTextField(
                        value = address,
                        onValueChange = { address = it },
                        singleLine = true,
                        placeholder = { Text("https://…ts.net") },
                        isError = !valid,
                    )
                }
            },
            confirmButton = {
                TextButton(
                    {
                        NasStore.setServer(ctx, address)
                        showSettings = false
                    },
                    enabled = valid,
                ) { Text("保存") }
            },
            dismissButton = { TextButton({ showSettings = false }) { Text("閉じる") } },
        )
    }
}
