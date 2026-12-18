package com.sonicmix.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ArrowBack
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.sonicmix.audio.AudioTuning
import com.sonicmix.PlaybackController
import com.sonicmix.audio.NewAudioEngineNative
import kotlinx.coroutines.delay
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.roundToInt

/** 开发者模式：实时调节响度归一化与限幅器。所有改动立即生效并自动保存。 */
@Composable
internal fun DeveloperScreen(onBack: () -> Unit, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    var v by remember { mutableStateOf(AudioTuning.values) }
    fun set(next: AudioTuning.Values) {
        v = next
        AudioTuning.update(context, next)
    }

    // 限幅器实时读数：每 0.5 秒取一次"这段时间里压得最狠的瞬间"。
    var nowDb by remember { mutableFloatStateOf(0f) }
    var worstDb by remember { mutableFloatStateOf(0f) }
    var normText by remember { mutableStateOf("") }
    LaunchedEffect(Unit) {
        val recent = ArrayDeque<Float>()
        while (true) {
            val gain = NewAudioEngineNative.takeLimiterMinGain()
            val db = if (gain in 0.0001f..1f) -20f * log10(gain) else 0f
            recent.addLast(db)
            if (recent.size > 20) recent.removeFirst() // ≈ 最近 10 秒
            nowDb = db
            worstDb = recent.fold(0f) { acc, x -> max(acc, x) }
            normText = PlaybackController.peek()?.describeNormalization().orEmpty()
            delay(500)
        }
    }

    Column(
        modifier.fillMaxSize().statusBarFade()
            .verticalScroll(rememberScrollState())
            .topBarsPadding().navigationBarsPadding()
            .padding(horizontal = 20.dp)
    ) {
        Row(Modifier.fillMaxWidth().padding(vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            FlatCircleButton(Icons.Rounded.ArrowBack, "返回", onBack, size = 40.dp)
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text("开发者模式", color = TextMain, fontSize = 22.sp, fontWeight = FontWeight.Bold)
            }
        }

        DevPanel {
            Text("限幅器实时读数", color = TextMain, fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
            Spacer(Modifier.height(6.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text("最近 0.5 秒最大压缩", color = Muted, fontSize = 12.sp)
                Text("%.1f dB".format(nowDb), color = DeckA, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text("最近 10 秒最大压缩", color = Muted, fontSize = 12.sp)
                Text("%.1f dB".format(worstDb), color = DeckA, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
            }
            Spacer(Modifier.height(6.dp))
            Text(normText, color = TextMain, fontSize = 11.sp, lineHeight = 15.sp)
            Spacer(Modifier.height(4.dp))
            Text(
                "0 dB 表示限幅器没动；越大说明被压得越狠。放歌时观察，一般想保持在 2 dB 以内。",
                color = Muted, fontSize = 12.sp, lineHeight = 17.sp
            )
        }

        Spacer(Modifier.height(18.dp))
        Text("预设", color = DeckA, fontWeight = FontWeight.SemiBold, fontSize = 12.sp)
        Spacer(Modifier.height(10.dp))
        DevPanel {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf(
                    "干净" to AudioTuning.PRESET_CLEAN,
                    "均衡" to AudioTuning.PRESET_BALANCED,
                    "响亮" to AudioTuning.PRESET_LOUD,
                ).forEach { (label, preset) ->
                    Box(
                        Modifier.weight(1f).clip(RoundedCornerShape(16.dp)).background(ChipFill)
                            .clickable { set(preset.withVirtualBassOf(v)) }.padding(vertical = 12.dp),
                        contentAlignment = Alignment.Center
                    ) { Text(label, color = TextMain, fontSize = 13.sp, fontWeight = FontWeight.Medium) }
                }
            }
            Spacer(Modifier.height(6.dp))
            Text("预设会覆盖下面除“虚拟低音”外的所有参数；之后仍可单独微调。", color = Muted, fontSize = 10.sp)
        }

        Spacer(Modifier.height(18.dp))
        Text("响度归一化", color = DeckA, fontWeight = FontWeight.SemiBold, fontSize = 12.sp)
        Spacer(Modifier.height(10.dp))
        DevPanel {
            DevSlider("目标响度", "越大越响。−14 是主流流媒体，−11 是 Spotify 响亮模式。",
                v.targetLufs, -20f..-6f, 0.5f, "%.1f LUFS") { set(v.copy(targetLufs = it)) }
            DevDivider()
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f).padding(end = 12.dp)) {
                    Text("按峰值限制提升", color = TextMain, fontWeight = FontWeight.Medium, fontSize = 13.sp)
                    Text(
                        "开：峰值高的歌不会被抬过“天花板 + 限幅余量”，限幅器压得少，但这些歌调目标响度没用。关：永远按目标响度来，想多响有多响，由限幅器兜底（可能压得很明显）。限幅器关闭时这一项始终按“开”处理。",
                        color = Muted, fontSize = 12.sp, lineHeight = 17.sp
                    )
                }
                SonicSwitch(checked = v.peakAwareBoost, onCheckedChange = { set(v.copy(peakAwareBoost = it)) })
            }
            DevDivider()
            DevSlider("最大提升", "安静的歌最多被抬高多少 dB。",
                v.maxBoostDb, 0f..18f, 1f, "%.0f dB") { set(v.copy(maxBoostDb = it)) }
            DevDivider()
            DevSlider("限幅余量", "“按峰值限制提升”开启时生效，自动限制在 0–3 dB，避免常规歌曲压缩过深；限幅器关闭时按 0 处理。",
                v.limiterAllowanceDb, 0f..3f, 0.5f, "%.1f dB") { set(v.copy(limiterAllowanceDb = it)) }
        }

        Spacer(Modifier.height(18.dp))
        Text("输出增益", color = DeckA, fontWeight = FontWeight.SemiBold, fontSize = 12.sp)
        Spacer(Modifier.height(10.dp))
        DevPanel {
            DevSlider("扬声器增益", "内置扬声器路由的额外增益。",
                v.speakerGainDb, 0f..12f, 0.5f, "+%.1f dB") { set(v.copy(speakerGainDb = it)) }
            DevDivider()
            DevSlider("蓝牙增益", "蓝牙耳机/音箱路由的额外增益。",
                v.bluetoothGainDb, 0f..12f, 0.5f, "+%.1f dB") { set(v.copy(bluetoothGainDb = it)) }
            DevDivider()
            DevSlider("有线耳机增益", "有线/USB 耳机路由的额外增益。",
                v.wiredGainDb, 0f..12f, 0.5f, "+%.1f dB") { set(v.copy(wiredGainDb = it)) }
            DevDivider()
            DevSlider("全局增益", "对所有路由生效，叠加在归一化之后、限幅器之前，调它一定会改变音量。",
                v.globalGainDb, -6f..6f, 0.5f, "%+.1f dB") { set(v.copy(globalGainDb = it)) }
        }

        Spacer(Modifier.height(18.dp))
        Text("限幅器", color = DeckA, fontWeight = FontWeight.SemiBold, fontSize = 12.sp)
        Spacer(Modifier.height(10.dp))
        DevPanel {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f).padding(end = 12.dp)) {
                    Text("启用限幅器", color = TextMain, fontWeight = FontWeight.Medium, fontSize = 13.sp)
                    Text(
                        "关闭后不做动态压缩，但仍会按混合后的峰值做即时静态衰减；每首歌也会按采样峰值限制增益，因此不会裸奔削波。动态大的歌曲可能会偏小声。",
                        color = Muted, fontSize = 12.sp, lineHeight = 17.sp
                    )
                }
                SonicSwitch(checked = v.limiterEnabled, onCheckedChange = { set(v.copy(limiterEnabled = it)) })
            }
            DevDivider()
            DevSlider("天花板", "输出峰值的上限。−1 dBFS 是行业常用值；调到 0 会更响但更容易削波。",
                v.ceilingDb, -3f..0f, 0.1f, "%.1f dBFS") { set(v.copy(ceilingDb = it)) }
            DevDivider()
            DevSlider("软膝宽度", "天花板之前开始平滑压缩的范围。0 为硬限幅，越大越柔和但更早开始压。",
                v.kneeDb, 0f..3f, 0.1f, "%.1f dB") { set(v.copy(kneeDb = it)) }
            DevDivider()
            Text(
                "攻击由 1.5 ms 前瞻窗口内的峰值自动决定，不再使用独立攻击时间；深度压缩时释放会自适应延长至 200–300 ms。",
                color = Muted, fontSize = 12.sp, lineHeight = 17.sp
            )
            DevDivider()
            DevSlider("基础释放时间", "默认 100 ms；持续压缩较深时自动延长至 200–300 ms，降低泵感。",
                v.releaseMs, 50f..120f, 5f, "%.0f ms") { set(v.copy(releaseMs = it)) }
        }

        Spacer(Modifier.height(18.dp))
        Text("虚拟低音", color = DeckA, fontWeight = FontWeight.SemiBold, fontSize = 12.sp)
        Spacer(Modifier.height(10.dp))
        DevPanel {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f).padding(end = 12.dp)) {
                    Text("启用虚拟低音", color = TextMain, fontWeight = FontWeight.Medium, fontSize = 13.sp)
                    Text(
                        "给小喇叭用：扬声器放不出的低频，用它的谐波让大脑“脑补”出低音感。会同时削掉下限频率以下的原始低频以保护喇叭。耳机和大音箱本身不缺低频，建议关闭。",
                        color = Muted, fontSize = 12.sp, lineHeight = 17.sp
                    )
                }
                SonicSwitch(checked = v.virtualBassEnabled, onCheckedChange = { set(v.copy(virtualBassEnabled = it)) })
            }
            DevDivider()
            DevSlider("强度", "谐波叠加量。过大会显得浑浊、有嗡嗡声。",
                v.virtualBassAmount, 0f..1f, 0.05f, "%.2f") { set(v.copy(virtualBassAmount = it)) }
            DevDivider()
            DevSlider("低音上限", "要扩展的低频段上沿；谐波会落在其 1.5–3 倍范围内。",
                v.virtualBassCutoffHz, 60f..250f, 5f, "%.0f Hz") { set(v.copy(virtualBassCutoffHz = it)) }
            DevDivider()
            DevSlider("扬声器下限", "设备真正放得出的最低频率，手机内置喇叭通常 80–150 Hz。低于此频率的原始信号会被衰减并由谐波替代。",
                v.virtualBassLowCutHz, 20f..150f, 5f, "%.0f Hz") { set(v.copy(virtualBassLowCutHz = it)) }
        }

        Spacer(Modifier.height(18.dp))
        Text("播放缓冲", color = DeckA, fontWeight = FontWeight.SemiBold, fontSize = 12.sp)
        Spacer(Modifier.height(10.dp))
        DevPanel {
            DevSlider("开播预缓冲", "新歌/拖动进度后先攒多少毫秒的数据再出声，避免开头卡顿。",
                v.primeMs, 0f..500f, 10f, "%.0f ms") { set(v.copy(primeMs = it)) }
        }

        Spacer(Modifier.height(14.dp))
        TextButton(onClick = { set(AudioTuning.PRESET_BALANCED) }) { Text("恢复默认（均衡）") }
        Text(
            "所有改动即时生效并自动保存。调得过大可能导致失真或损伤听力，请先把系统音量调低。",
            color = Muted, fontSize = 11.sp, lineHeight = 17.sp
        )
        Spacer(Modifier.height(28.dp))
    }
}

@Composable
private fun DevPanel(content: @Composable ColumnScope.() -> Unit) {
    Column(
        Modifier.fillMaxWidth().clip(FlatCardShape).background(LocalSonicPalette.current.glassSolid).padding(16.dp),
        content = content,
    )
}

@Composable
private fun DevDivider() {
    HorizontalDivider(color = Hairline, modifier = Modifier.padding(vertical = 8.dp))
}

@Composable
private fun DevSlider(
    title: String,
    description: String,
    value: Float,
    range: ClosedFloatingPointRange<Float>,
    step: Float,
    format: String,
    onChange: (Float) -> Unit,
) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(title, color = TextMain, fontWeight = FontWeight.Medium, fontSize = 13.sp, modifier = Modifier.weight(1f))
        Text(format.format(value), color = DeckA, fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
    }
    Text(description, color = Muted, fontSize = 12.sp, lineHeight = 17.sp)
    Slider(
        value = value.coerceIn(range.start, range.endInclusive),
        onValueChange = { raw ->
            val snapped = (raw / step).roundToInt() * step
            onChange(snapped.coerceIn(range.start, range.endInclusive))
        },
        valueRange = range,
    )
}

private fun AudioTuning.Values.withVirtualBassOf(other: AudioTuning.Values) = copy(
    virtualBassEnabled = other.virtualBassEnabled,
    virtualBassAmount = other.virtualBassAmount,
    virtualBassCutoffHz = other.virtualBassCutoffHz,
    virtualBassLowCutHz = other.virtualBassLowCutHz,
)
