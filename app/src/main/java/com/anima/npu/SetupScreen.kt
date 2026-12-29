package com.anima.npu

import androidx.compose.foundation.layout.PaddingValues
import android.os.StatFs
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.Checkbox
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope

private fun gb(bytes: Long) = "%.1f GB".format(bytes / 1e9)

/** What each model does, in a line, for the setup list. */
internal val MODEL_ABOUT = mapOf(
    "anima" to "プロンプトからアニメ調画像を生成（6サイズ対応・最速）。",
    "moss" to "文章から 768×768 の画像を8ステップで生成。",
    "moss-base" to "低速ですが表現が多様。ガイダンスとネガティブプロンプト対応（768×768）。",
    "ideogram" to "読める文字を含む 768×768 の画像生成と編集に対応（12ステップ）。",
    "fibo" to "指示通りに画像を編集します（編集専用）。",
    "wan" to "画像を短い動画に変換します。",
    "qwen" to "文章から 768×768 の画像を生成・編集。",
    "klein" to "文章から画像を生成・編集。",
    "ling" to "画像をキューに追加できる端末内チャット。メモリを 2.3〜4.9 GB 使用します。",
    "smallchat" to "メモリが少ない端末向けの小型チャットモデル。Lingより性能は控えめです。",
)

private const val GETTING_LISTS = "モデル一覧を取得中…"

/** Shown instead of the Create and Chat screens on a phone whose chip has no build of the models. */
@Composable
fun DeviceNotSupported(modifier: Modifier = Modifier) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("非対応の端末です", style = MaterialTheme.typography.headlineSmall)
        Text("この端末のチップは ${Chip.label} です。${Chip.SUPPORTED_TEXT} モデルはこれらのAIチップ専用のため他の端末では動作しません。", style = MaterialTheme.typography.bodyMedium)
    }
}

/**
 * First-run setup: tick the picture and chat models to download, then they all download at the same time.
 * [onDone] leaves the screen (finished or skipped); downloads carry on in [Installer] after that.
 */
@Composable
fun SetupScreen(firstRun: Boolean, onDone: () -> Unit) {
    val ctx = LocalContext.current
    if (!firstRun) androidx.activity.compose.BackHandler(onBack = onDone)
    val holo = LocalPaper.current.holo
    val heading = if (firstRun) "Animaへようこそ" else "モデルを選択"
    Column {
    if (holo) BackBar(heading, if (firstRun) null else onDone)
    Column(Modifier.verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        if (!holo) Text(heading, style = MaterialTheme.typography.headlineSmall)
        if (ModelStore.ALL.none { it.offered }) {
            DeviceNotSupported()
            Button(onClick = onDone) { Text("次へ") }
            return@Column
        }
        Text(if (Chip.animaOnly) "ダウンロードするモデルを選んでください。AnimaはAIチップ（${Chip.label}）で、他はグラフィックスチップ（低速）で動作します。ダウンロード後にデータは外部送信されません。"
            else if (Chip.supported) "ダウンロードするモデルを選んでください。すべてAIチップ（${Chip.label}）で動作し、外部送信は行われません。後から設定で追加・削除できます。"
            else "この端末（${Chip.label}）には対応AIチップがありませんが、MOSS-Image（画像生成）とFibo（画像編集）はグラフィックスチップで低速動作し、小型チャットはCPUで動きます。ダウンロード後にデータは外部送信されません。",
            style = MaterialTheme.typography.bodySmall)

        // each model's default build: the AI chip when this phone has one the model is built for, else the graphics chip
        val all = (ModelStore.SETUP_PICTURE + ModelStore.chatHere).map { it.active(ctx) }
        val manifests = remember { mutableStateMapOf<String, ModelStore.Manifest>() }
        var listStatus by remember { mutableStateOf(GETTING_LISTS) }
        // nothing ticked until the user picks; Anima is the one most people want, so it starts ticked
        val chosen = remember { mutableStateMapOf(ModelStore.byId(if (Chip.supported || Chip.animaOnly) "anima" else "moss").active(ctx).id to true) }
        var started by remember { mutableStateOf(Installer.tasks.isNotEmpty()) }
        // turning the mirror on or off fetches the lists again, through the new address
        var listsAsked by remember { mutableIntStateOf(0) }
        val onMirror = { listsAsked++ }

        LaunchedEffect(listsAsked) {
            listStatus = GETTING_LISTS
            // all the lists at once (each is a few kilobytes); a cached one stands in when offline
            val failed = coroutineScope {
                all.filter { it.available }.map { st ->
                    async {
                        val m = runCatching { st.fetchManifest(ctx) }.getOrNull() ?: st.cachedManifest(ctx)
                        if (m != null) manifests[st.id] = m
                        m == null
                    }
                }.awaitAll().count { it }
            }
            listStatus = if (failed > 0) "Hugging Faceから ${failed} 件のモデル一覧を取得できませんでした。接続を確認するか、後で再試行してください。中国本土では下の hf-mirror.com をオンにしてください。" else ""
        }

        fun sizeOf(st: ModelStore) = manifests[st.id]?.let { m -> m.bytes(m.variants.first().id) }
        val free = remember { runCatching { StatFs(ctx.getExternalFilesDir(null)!!.path).availableBytes }.getOrDefault(0L) }

        @Composable
        fun row(model: ModelStore) {
            val st = model.active(ctx)
            val have = st.installed(ctx) != null
            val size = sizeOf(st)
            val can = st.available && !have && size != null && !started
            PaperCard(Modifier.fillMaxWidth().clickable(enabled = can) { chosen[st.id] = chosen[st.id] != true }, padding = PaddingValues(0.dp)) {
                Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(checked = can && chosen[st.id] == true || have, onCheckedChange = { chosen[st.id] = it }, enabled = can)
                    Column(Modifier.padding(start = 8.dp).weight(1f)) {
                        Text(st.title, style = MaterialTheme.typography.titleMedium)
                        Text(MODEL_ABOUT[st.baseId] ?: "", style = MaterialTheme.typography.bodySmall)
                        Text(when {
                            !st.available -> "${Chip.label} にはまだ対応していません"
                            have -> "導入済み"
                            size == null -> if (listStatus == GETTING_LISTS) "サイズを取得中…" else "現在利用できません"
                            else -> "ダウンロード: ${gb(size)}"
                        }, style = MaterialTheme.typography.bodySmall)
                        Installer.task(st.id)?.let { t ->
                            LinearProgressIndicator(progress = { t.fraction }, modifier = Modifier.fillMaxWidth().padding(top = 6.dp))
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(t.status, style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
                                if (t.running) TextButton(onClick = { Installer.cancel(st.id) }) { Text("キャンセル") }
                            }
                        }
                    }
                }
            }
        }

        Text("画像と動画", style = MaterialTheme.typography.titleSmall)
        ModelStore.SETUP_PICTURE.forEach { row(it) }
        Text("チャット", style = MaterialTheme.typography.titleSmall)
        ModelStore.chatHere.forEach { row(it) }

        val picked = all.filter { it.available && chosen[it.id] == true && it.installed(ctx) == null && sizeOf(it) != null }
        val total = picked.sumOf { sizeOf(it) ?: 0L }
        if (listStatus.isNotEmpty()) Text(listStatus, style = MaterialTheme.typography.bodySmall)
        if (!started) {
            Text("選択中: ${gb(total)} / 空き容量: ${gb(free)}" +
                if (total > free) " 容量が足りません。" else "", style = MaterialTheme.typography.bodySmall)
            Text("Wi-Fi推奨。並列でダウンロードされ、アプリを閉じても続きます。",
                style = MaterialTheme.typography.bodySmall)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("hf-mirror.com 経由でダウンロード（中国本土）", Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                Switch(Mirror.on(ctx), { Mirror.set(ctx, it); onMirror() }, colors = paperSwitchColors())
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = {
                    // only the small chat model chosen: chat uses it (the "Lowest" setting) instead of waiting for Ling
                    val chat = picked.filter { it in ModelStore.SETUP_CHAT }
                    if (chat.size == 1 && chat[0] == ModelStore.SMALLCHAT) LocalLing.setExpertSlots(ctx, LocalLing.SMALL)
                    if (chat.size == 1 && chat[0] == ModelStore.LING && LocalLing.small(ctx)) LocalLing.setExpertSlots(ctx, 0)
                    for (st in picked) {
                        val m = manifests[st.id] ?: continue
                        Installer.start(ctx, st, m, m.variants.first().id) { Engine.release() }
                    }
                    started = true
                }, enabled = picked.isNotEmpty() && total <= free) {
                    Text(if (picked.size == 1) "1モデルをダウンロード" else "${picked.size}モデルをダウンロード")
                }
                Pill(if (firstRun) "スキップ" else "戻る", onClick = onDone)
            }
        } else {
            Text(if (Installer.running) "ダウンロード中。アプリを先に使えます。完了したモデルから順次表示されます。"
                else "完了しました。", style = MaterialTheme.typography.bodySmall)
            Button(onClick = onDone) { Text(if (Installer.running) "アプリへ進む" else if (firstRun) "開始" else "完了") }
        }
    }
    }
}
