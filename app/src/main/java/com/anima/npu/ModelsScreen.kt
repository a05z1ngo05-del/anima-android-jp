package com.anima.npu

import androidx.compose.foundation.layout.PaddingValues
import android.os.StatFs
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private fun gb(bytes: Long) = "%.1f GB".format(bytes / 1e9)

/**
 * The models page (Settings): every model with its builds — the AI-chip one when this phone's chip has it, and the
 * graphics-chip one when the model has it. Each build can be downloaded, deleted, downloaded again or updated on
 * its own, and a model with both picks which one draws. Updates fetch only the files that changed.
 * [onChanged]: something was installed, deleted or switched (the app re-reads what is installed).
 */
@Composable
fun ModelsScreen(onChanged: () -> Unit, onBack: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    BackHandler(onBack = onBack)
    // every model is listed: one with no build for this phone says so instead of quietly missing
    val models = ModelStore.SETUP_PICTURE + ModelStore.chatHere
    val builds = models.flatMap { listOfNotNull(it.takeIf { m -> m.aiChip }, it.gpu?.takeIf { g -> g.available }) }
    val manifests = remember { mutableStateMapOf<String, ModelStore.Manifest>() }
    val fresh = remember { mutableStateMapOf<String, Boolean>() }   // the list came from Hugging Face just now (updates only then)
    var tick by remember { mutableIntStateOf(0) }       // bumped after a delete or a switch, to read the folders again
    var checking by remember { mutableStateOf(false) }
    var checked by remember { mutableStateOf("") }
    var confirm by remember { mutableStateOf<Pair<ModelStore, Boolean>?>(null) }   // (build, true = download again)
    val qTick by Queue.store.changed.collectAsState()

    // the lists from Hugging Face (a few kilobytes each, all at once); the cached ones stand in when offline
    suspend fun check() {
        checking = true
        val failed = coroutineScope {
            builds.map { b ->
                async(Dispatchers.IO) {
                    val m = runCatching { b.fetchManifest(ctx) }.getOrNull()
                    (m ?: b.cachedManifest(ctx))?.let { manifests[b.id] = it }
                    m?.let { b.noteVersion(ctx, it) }
                    fresh[b.id] = m != null
                    b.title.takeIf { m == null }
                }
            }.awaitAll().filterNotNull().distinct()
        }
        checking = false
        tick++
        checked = if (failed.isNotEmpty()) "Hugging Faceから ${failed.joinToString(", ")} のファイル一覧を取得できなかったため、更新は表示されません。" else "下に表示されているもの以外は最新です。"
    }
    LaunchedEffect(Unit) {
        builds.forEach { b -> b.cachedManifest(ctx)?.let { manifests[b.id] = it } }
        check()
    }
    // a download that finished while this page is open
    LaunchedEffect(Installer.tasks.values.count { !it.running }) { tick++; onChanged() }

    /** The model is drawing (or Ling answering) right now: its files must not go away under it. */
    fun inUse(m: ModelStore) = when (m.baseId) {
        "ling", "smallchat" -> Chat.busy()
        else -> Queue.store.all().any { it.state == JobState.DRAWING && it.model == m.baseId }
    }

    fun start(b: ModelStore, again: Boolean) {
        val m = manifests[b.id] ?: return
        scope.launch {
            if (again) withContext(Dispatchers.IO) { free(b); b.delete(ctx) }
            Installer.start(ctx, b, m, b.installed(ctx) ?: m.variants.first().id) { Engine.release() }
            tick++
        }
    }

    val holo = LocalPaper.current.holo
    Column {
    if (holo) BackBar("モデル管理", onBack)
    Column(Modifier.verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        if (!holo) {
            TextButton(onClick = onBack) { Text("‹ 戻る") }
            Text("モデル管理", style = MaterialTheme.typography.headlineSmall)
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Pill(if (checking) "確認中…" else "更新を確認", enabled = !checking) { scope.launch { check() } }
            val free = remember(tick) { runCatching { StatFs(ctx.getExternalFilesDir(null)!!.path).availableBytes }.getOrDefault(0L) }
            Text("空き: ${gb(free)}", style = MaterialTheme.typography.bodySmall)
        }
        if (checked.isNotEmpty()) Text(checked, style = MaterialTheme.typography.bodySmall)

        for (model in models) {
            // read again after deletes, switches and finished downloads
            val gpuOn = remember(tick) { model.runsOnGpu(ctx) }
            PaperCard(Modifier.fillMaxWidth(), padding = PaddingValues(0.dp)) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(model.title, style = MaterialTheme.typography.titleMedium)
                    val g = model.gpu?.takeIf { it.available }
                    // every model shows the choice; a side with no build yet is greyed out and says so
                    if (model in ModelStore.SETUP_CHAT && LocalLing.onProcessor)
                        Text("端末のCPUで動作します。", style = MaterialTheme.typography.bodySmall)
                    else run {
                        Text(if (model in ModelStore.SETUP_CHAT) "動作先" else "生成先", style = MaterialTheme.typography.labelMedium)
                        val sides = listOf(false, true)
                        fun exists(on: Boolean) = if (on) g != null || model.sameFilesOnGpu else model.aiChip
                        PillChoices(listOf("AIチップ", "グラフィックスチップ"), if (exists(gpuOn)) sides.indexOf(gpuOn) else -1,
                            enabledAt = { exists(sides[it]) }) { i ->
                            val on = sides[i]
                            if (gpuOn != on) { model.setRunsOnGpu(ctx, on); tick++; onChanged() }
                        }
                        if (!model.aiChip) Text("AIチップ: この端末向けビルドは未対応です。", style = MaterialTheme.typography.bodySmall)
                        if (g == null && !model.sameFilesOnGpu) Text("グラフィックスチップ: 未ビルドです。", style = MaterialTheme.typography.bodySmall)
                    }
                    for (b in listOfNotNull(model.takeIf { it.aiChip }, g)) {
                        if (model.aiChip && g != null) HorizontalDivider()
                        BuildRow(b, manifests[b.id], fresh[b.id] == true, tick + qTick.hashCode(), inUse(b), onStart = { again -> start(b, again) },
                            onDelete = { confirm = b to false }, onRedownload = { confirm = b to true })
                    }
                }
            }
        }
        Text("ライセンス: " + models.joinToString(" ") { it.licence }, style = MaterialTheme.typography.bodySmall)
    }
    }

    confirm?.let { (b, again) ->
        val where = if (b.onGraphicsChip) "（グラフィックスチップ）" else if (ModelStore.byId(b.baseId).gpu?.available == true) "（AIチップ）" else ""
        AlertDialog(onDismissRequest = { confirm = null },
            title = { Text((if (again) "${b.title} を再ダウンロードしますか？" else "${b.title} を削除しますか？") + where) },
            text = { Text(if (again) "ファイルを削除し、Hugging Faceから再取得します。生成異常やファイル破損時に使ってください。" else "端末からファイルを削除します。後から再ダウンロードできます。") },
            confirmButton = { TextButton(onClick = {
                confirm = null
                if (again) start(b, true)
                else scope.launch { withContext(Dispatchers.IO) { free(b); b.delete(ctx) }; tick++; onChanged() }
            }) { Text(if (again) "再ダウンロード" else "削除") } },
            dismissButton = { TextButton(onClick = { confirm = null }) { Text("キャンセル") } })
    }
}

/** Lets go of whatever has the build's files open: the AI chip's pieces, or the chat model. */
private fun free(b: ModelStore) {
    if (b.baseId == "ling" || b.baseId == "smallchat") LocalLing.stop()
    Engine.release()
    Engines.invalidate(b.baseId)
}

/** One build of a model: what is on the phone, what an update would fetch, and its buttons. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun BuildRow(
    b: ModelStore, m: ModelStore.Manifest?, fresh: Boolean, tick: Int, inUse: Boolean,
    onStart: (Boolean) -> Unit, onDelete: () -> Unit, onRedownload: () -> Unit,
) {
    val ctx = LocalContext.current
    val uri = LocalUriHandler.current
    val task = Installer.task(b.id)
    val busy = task?.running == true
    val variant = remember(tick, busy) { b.installed(ctx) }
    val version = remember(tick, busy) { b.installedVersion(ctx) }
    // only against a list fetched just now: a cached one can be older than the files on the phone
    val changed = remember(tick, busy, m, fresh) { if (m != null && fresh && variant != null) b.outdated(ctx, m) else emptyList() }
    val label = if (b.onGraphicsChip) "グラフィックスチップ" else if (b.gpu?.available == true) "AIチップ" else null
    val size = m?.let { it.bytes(variant ?: it.variants.first().id) }

    Text(buildString {
        label?.let { append(it).append(": ") }
        append(if (variant != null) "導入済み（バージョン ${version}）" else "未ダウンロード")
        size?.let { append(" · ").append(gb(it)) }
    }, style = MaterialTheme.typography.bodyMedium)
    if (variant != null && m != null && changed.isNotEmpty()) {
        Text((if (m.version > version) "バージョン ${m.version} に更新" else "更新あり") + (m.notes.trimEnd('.', ' ').takeIf { it.isNotBlank() }?.let { ": $it" } ?: "") +
            "。${gb(changed.sumOf { it.size })} をダウンロード（${changed.size} / ${(m.shared + m.variant(variant).files).size} ファイル）。",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
    }
    if (inUse) Text("使用中です。完了後に削除・再ダウンロードできます。", style = MaterialTheme.typography.bodySmall)
    task?.let { t ->
        if (t.running || t.failed) {
            if (t.running) LinearProgressIndicator(progress = { t.fraction }, modifier = Modifier.fillMaxWidth())
            Text(t.status, style = MaterialTheme.typography.bodySmall)
        }
    }
    // wraps onto a second line when Update, Download again and Delete do not fit side by side
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        when {
            busy -> Pill("キャンセル", onClick = { Installer.cancel(b.id) })
            variant == null -> Button(onClick = { onStart(false) }, enabled = m != null) { Text("ダウンロード") }
            else -> {
                if (changed.isNotEmpty()) Button(onClick = { onStart(false) }, enabled = !inUse) { Text("更新") }
                Pill("再ダウンロード", enabled = m != null && !inUse, onClick = onRedownload)
                Pill("削除", enabled = !inUse, onClick = onDelete)
            }
        }
        b.pageUrl?.let { url -> Pill("モデルページ") { uri.openUri(url) } }
    }
}
