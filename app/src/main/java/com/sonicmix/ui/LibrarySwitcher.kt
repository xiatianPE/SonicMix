package com.sonicmix.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.chrisbanes.haze.HazeState
import kotlin.math.roundToInt

/** 标题下方的「曲库 ▾ / 资料库 ▾」；点击时回报自己左下角的位置，胶囊就从这里弹出。 */
@Composable
internal fun LibrarySwitchLabel(text: String, onClick: (Offset) -> Unit, modifier: Modifier = Modifier) {
    var anchor by remember { mutableStateOf(Offset.Zero) }
    Row(
        modifier
            .onGloballyPositioned { anchor = it.positionInRoot() + Offset(0f, it.size.height.toFloat()) }
            .clip(RoundedCornerShape(50))
            .clickable { onClick(anchor) }
            .padding(vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(text, color = Muted, fontSize = 12.sp)
        Icon(Icons.Rounded.ExpandMore, "切换页面", tint = Muted, modifier = Modifier.size(16.dp))
    }
}

/** 液态玻璃切换胶囊。必须画在 Haze 源的外面，才能折射到下面的列表。 */
@Composable
internal fun LibrarySwitchCapsule(
    anchor: Offset,
    hazeState: HazeState,
    showBrowser: Boolean,
    onSelect: (Boolean) -> Unit,
    onDismiss: () -> Unit,
) {
    BackHandler(onBack = onDismiss)
    // 点胶囊以外的任何地方收起
    Box(Modifier.fillMaxSize().clickable(remember { MutableInteractionSource() }, indication = null, onClick = onDismiss))
    val shape = RoundedCornerShape(50)
    Box(
        Modifier
            .offset { IntOffset(anchor.x.roundToInt(), anchor.y.roundToInt() + 4.dp.roundToPx()) }
            .liquidGlassFrame(shape)
    ) {
        LiquidGlassBackdrop(hazeState, SonicLiquidGlassHazeStyle, fadeIn = false, legibilityTint = true)
        Row(Modifier.padding(4.dp)) {
            listOf(false to "曲库", true to "资料库").forEach { (browser, label) ->
                Text(
                    label,
                    color = if (browser == showBrowser) DeckA else TextMain,
                    fontSize = 15.sp, fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.clip(shape).clickable { onSelect(browser) }
                        .padding(horizontal = 22.dp, vertical = 11.dp),
                )
            }
        }
    }
}
