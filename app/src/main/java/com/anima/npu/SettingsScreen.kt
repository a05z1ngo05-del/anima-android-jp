package com.anima.npu

import androidx.compose.foundation.Image
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.Spacer

/** The app's settings, grouped as in the Paper design: Models, Look, Drawing. */
@Composable
fun SettingsScreen(onSetup: () -> Unit) {
    val ctx = LocalContext.current
    val p = LocalPaper.current
    val models: @Composable ColumnScope.() -> Unit = {
        SectionLabel("モデル")
        PaperCard(padding = PaddingValues(horizontal = 16.dp)) {
            // counted again whenever a download finishes, so a model that just arrived shows up at once
            val downloaded = Installer.tasks.values.count { !it.running && !it.failed }
            val onPhone = remember(downloaded) { ModelStore.ALL.count { it.active(ctx).installed(ctx) != null } }
            PaperRow(Modifier.clickable(onClick = onSetup)) {
                Column(Modifier.weight(1f)) {
                    RowTitle("モデル管理")
                    Note(if (onPhone == 1) "端末内に 1 モデル" else "端末内に ${onPhone} モデル")
                    if (!Chip.supported && !Chip.animaOnly) Note("${Chip.label}: AIチップ非対応のためグラフィックスチップで動作します。")
                }
                Icon(AppIcons.Chevron, null, tint = p.muted)
            }
            PaperRow {
                Column(Modifier.weight(1f)) {
                    RowTitle("hf-mirror.com 経由でダウンロード")
                    Note("中国本土などHugging Faceに接続できない環境向けです。")
                }
                Switch(Mirror.on(ctx), { Mirror.set(ctx, it) }, colors = paperSwitchColors())
            }

            // (setting, label, what it means): the memory each one takes; no speeds, they differ between phones
            val choices = listOf(
                Triple(0, "最速", "Ling · 4.9 GB"),
                Triple(48, "バランス", "Ling · 2.6 GB"),
                Triple(32, "低メモリ", "Ling · 2.3 GB"),
                Triple(LocalLing.SMALL, "最小", "Qwen3.5 0.8B · 1.4 GB · 軽量"),
            )
            var slots by remember { mutableIntStateOf(LocalLing.expertSlots(ctx)) }
            if (LocalLing.onProcessor) Block {
                RowTitle("チャットモデル")
                Note("Qwen3.5 0.8B · 1.4 GB · AIチップ非対応のためCPUで動作")
            } else Block {
                RowTitle("チャットモデル")
                Segmented(choices.map { it.second }, choices.indexOfFirst { it.first == slots }) { i ->
                    val n = choices[i].first
                    if (slots != n) { slots = n; LocalLing.setExpertSlots(ctx, n) }
                }
                Note(choices.firstOrNull { it.first == slots }?.third ?: "")
            }
            HorizontalDivider(color = p.divider)

            val engines = listOf("自動", "OpenCL", "Vulkan")
            var engine by remember { mutableIntStateOf(GpuEngine.engineChoice(ctx)) }
            Block {
                RowTitle("グラフィックスエンジン")
                Segmented(engines, engine) { i -> if (engine != i) { engine = i; GpuEngine.setEngineChoice(ctx, i) } }
                Note(when (engine) {
                    1 -> "OpenCLですべてのモデルをグラフィックスチップ上で生成します。"
                    2 -> "Vulkanで ${GpuEngine.VULKAN_MODELS} を生成し、他はOpenCLを使います。Vulkanが失敗した場合はOpenCLに切り替わります。"
                    else -> "Snapdragon 8 Elite Gen 5では高速なVulkanで ${GpuEngine.VULKAN_MODELS} を生成し、他はOpenCLを使います。"
                })
            }
        }

    }
    val look: @Composable ColumnScope.() -> Unit = {
        SectionLabel("外観")
        PaperCard(padding = PaddingValues(horizontal = 16.dp)) {
            Block {
                RowTitle("スタイル")
                Segmented(listOf("ペーパー", "Holo"), Look.style.ordinal) { Look.setStyle(ctx, AppStyle.values()[it]) }
                Note(if (Look.style == AppStyle.HOLO) "Android 4風のフラットなグレーと明るい青。" else "柔らかい配色と丸みのある角。")
            }
            HorizontalDivider(color = p.divider)
            Block {
                // Holo's dark is near-black, not the pure black of Paper's
                val dark = if (Look.style == AppStyle.HOLO) "ダーク" else "ブラック"
                RowTitle("テーマ")
                Segmented(listOf("端末に合わせる", "ライト", dark), Look.mode.ordinal) { Look.set(ctx, ThemeMode.values()[it]) }
                Note(when (Look.mode) {
                    ThemeMode.PHONE -> "端末のダークモード設定に従います。"
                    ThemeMode.LIGHT -> "常にライト表示。"
                    ThemeMode.BLACK -> "常に ${dark.lowercase()} 表示。"
                })
            }
            HorizontalDivider(color = p.divider)
            var icon by remember { mutableStateOf(AppIcon.current(ctx)) }
            Block {
                RowTitle("アプリアイコン")
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    AppIcon.ALL.forEach { (alias, name, res) ->
                        val shape = corners(14.dp)
                        Image(painterResource(res), name, Modifier.size(52.dp).clip(shape)
                            .border(if (icon == alias) 2.dp else 1.dp, if (icon == alias) p.accent else p.line, shape)
                            .clickable { if (icon != alias) { icon = alias; AppIcon.set(ctx, alias) } },
                            contentScale = ContentScale.Crop)
                    }
                }
            }
        }

    }
    val drawing: @Composable ColumnScope.() -> Unit = {
        SectionLabel("生成中")
        PaperCard(padding = PaddingValues(horizontal = 16.dp)) {
            if (Chip.supported) PaperRow {
                Text("生成した画像を自動で4倍拡大", Modifier.weight(1f), fontSize = 15.sp, fontWeight = FontWeight.Medium)
                Switch(Upscaler.auto(ctx), { Upscaler.setAuto(ctx, it) }, colors = paperSwitchColors())
            }
            PaperRow(divider = false) {
                Text("上部に使用状況を表示", Modifier.weight(1f), fontSize = 15.sp, fontWeight = FontWeight.Medium)
                Switch(StatsBar.shown(ctx), { StatsBar.set(ctx, it) }, colors = paperSwitchColors())
            }
        }
    }
    val about: @Composable ColumnScope.() -> Unit = {
        SectionLabel("アプリ情報")
        val scope = rememberCoroutineScope()
        var checking by remember { mutableStateOf(false) }
        val u = AppUpdate.available
        PaperCard(padding = PaddingValues(horizontal = 16.dp)) {
            PaperRow {
                RowTitle("バージョン")
                Spacer(Modifier.weight(1f))
                Text(if (BuildConfig.APP_BUILD == 0L) "テストビルド" else "ビルド ${BuildConfig.APP_BUILD}", fontSize = 14.sp, color = p.muted)
            }
            PaperRow(divider = false) {
                Text(when {
                    u != null -> "ビルド ${u.build} が利用可能"
                    checking -> "確認中…"
                    BuildConfig.APP_BUILD == 0L -> "テストビルドは更新されません"
                    else -> "最新です"
                }, Modifier.weight(1f), fontSize = 14.sp, color = p.muted)
                if (u != null) Pill("インストール", enabled = !AppUpdate.busy) {
                    scope.launch { AppUpdate.install(ctx) {
                        when {
                            QueueService.running -> "画像を生成中"
                            Chat.busy() -> "${LocalLing.name(ctx)} が応答中"
                            else -> null
                        }
                    } }
                } else if (BuildConfig.APP_BUILD != 0L) Pill(if (checking) "確認中…" else "更新を確認", enabled = !checking) {
                    scope.launch { checking = true; try { AppUpdate.check(ctx) } finally { checking = false } }
                }
            }
            if (AppUpdate.status.isNotEmpty()) Note(AppUpdate.status)
        }
    }
    // unfolded: two columns, as in the design (Models and Drawing on the left, Look and About on the right)
    if (isWide()) Row(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        horizontalArrangement = Arrangement.spacedBy(16.dp)) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(12.dp)) { models(); drawing() }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(12.dp)) { look(); about() }
    } else Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        models(); look(); drawing(); about(); Spacer(Modifier.height(8.dp))
    }
}

@Composable
private fun RowTitle(text: String) = Text(text, fontSize = 15.sp, fontWeight = FontWeight.Medium)

@Composable
private fun Note(text: String) = Text(text, style = MaterialTheme.typography.bodySmall, color = LocalPaper.current.muted)

/** A setting with its control under its name, inside a card. */
@Composable
private fun Block(content: @Composable ColumnScope.() -> Unit) =
    Column(Modifier.fillMaxWidth().padding(vertical = 14.dp), verticalArrangement = Arrangement.spacedBy(10.dp), content = content)
