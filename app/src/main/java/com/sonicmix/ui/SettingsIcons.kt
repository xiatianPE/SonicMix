package com.sonicmix.ui

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.unit.dp

/** 设置二级页面图标：与分类图标同一套规格（24 网格、1.75 线宽、圆头圆角）。 */
private fun lineIcon(data: String): ImageVector =
    ImageVector.Builder(defaultWidth = 24.dp, defaultHeight = 24.dp, viewportWidth = 24f, viewportHeight = 24f)
        .addPath(
            pathData = PathParser().parsePathString(data).toNodes(),
            stroke = SolidColor(Color.Black),
            strokeLineWidth = 1.75f,
            strokeLineCap = StrokeCap.Round,
            strokeLineJoin = StrokeJoin.Round,
        )
        .build()

internal object SettingsIcons {
    val Scan by lazy { lineIcon("M4 8V5a1 1 0 0 1 1-1h3 M16 4h3a1 1 0 0 1 1 1v3 M20 16v3a1 1 0 0 1-1 1h-3 M8 20H5a1 1 0 0 1-1-1v-3 M4 12h16") }
    val Archive by lazy { lineIcon("M3 4h18v4h-18z M5 8v12h14v-12 M10 12h4") }
    val Recording by lazy { lineIcon("M9 6a3 3 0 0 1 6 0v5a3 3 0 0 1-6 0z M6 11a6 6 0 0 0 12 0 M12 17v4 M4 4l16 16") }
    val Folder by lazy { lineIcon("M3 7a2 2 0 0 1 2-2h4l2 2.5h8a2 2 0 0 1 2 2V17a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2z") }
    val FolderAdd by lazy { lineIcon("M3 7a2 2 0 0 1 2-2h4l2 2.5h8a2 2 0 0 1 2 2V17a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2z M12 10.5v5 M9.5 13h5") }
    val Short by lazy { lineIcon("M5 13a7 7 0 1 1 14 0a7 7 0 1 1 -14 0 M12 13V9.5 M9.5 3h5") }
    val Beat by lazy { lineIcon("M3 12h4l2-6 4 12 2-6h6") }
    val Cloud by lazy { lineIcon("M7 18a4 4 0 0 1-.5-8a6 6 0 0 1 11.500 1.500a3.300 3.300 0 0 1-.5 6.500z") }
    val Cover by lazy { lineIcon("M4 4h16v16h-16z M8.5 12a3.5 3.5 0 1 1 7.0 0a3.5 3.5 0 1 1 -7.0 0") }
    val Motion by lazy { lineIcon("M4 4h16v16h-16z M10 8.500l6 3.500-6 3.500z") }
    val Fullscreen by lazy { lineIcon("M4 9V4h5 M15 4h5v5 M20 15v5h-5 M9 20H4v-5") }
    val Volume by lazy { lineIcon("M4 9.500h3l5-4v13l-5-4H4z M15.500 9a4 4 0 0 1 0 6 M18 6.500a8 8 0 0 1 0 11") }
    val Engine by lazy { lineIcon("M3.5 12a8.5 8.5 0 1 1 17.0 0a8.5 8.5 0 1 1 -17.0 0 M10 8.500l6 3.500-6 3.500z") }
    val Format by lazy { lineIcon("M4 10v4 M8 6v12 M12 9v6 M16 4v16 M20 10v4") }
    val Sliders by lazy { lineIcon("M4 7h9 M17 7h3 M13 7a2 2 0 1 1 4 0a2 2 0 1 1 -4 0 M4 17h3 M11 17h9 M7 17a2 2 0 1 1 4 0a2 2 0 1 1 -4 0") }
    val Log by lazy { lineIcon("M5 3h14v18h-14z M8.500 8h7 M8.500 12h7 M8.500 16h4") }
    val Chip by lazy { lineIcon("M6 6h12v12h-12z M9 3v3 M15 3v3 M9 18v3 M15 18v3 M3 9h3 M3 15h3 M18 9h3 M18 15h3") }
    val System by lazy { lineIcon("M7 3h10v18h-10z M11 18h2") }
    val Light by lazy { lineIcon("M8 12a4 4 0 1 1 8 0a4 4 0 1 1 -8 0 M12 2.500v2.500 M12 19v2.500 M2.500 12H5 M19 12h2.500 M5.300 5.300l1.800 1.800 M16.900 16.900l1.800 1.800 M5.300 18.700l1.800-1.800 M16.900 7.100l1.800-1.800") }
    val Dark by lazy { lineIcon("M20 14.500A8.500 8.500 0 0 1 9.500 4a8.500 8.500 0 1 0 10.500 10.500z") }
    val PlayerOnly by lazy { lineIcon("M3.5 12a8.5 8.5 0 1 1 17.0 0a8.5 8.5 0 1 1 -17.0 0 M9.5 12a2.5 2.5 0 1 1 5.0 0a2.5 2.5 0 1 1 -5.0 0") }
    val Always by lazy { lineIcon("M12 3l2.200 6.800L21 12l-6.800 2.200L12 21l-2.200-6.800L3 12l6.800-2.200z") }
    val Off by lazy { lineIcon("M3.5 12a8.5 8.5 0 1 1 17.0 0a8.5 8.5 0 1 1 -17.0 0 M6 6l12 12") }
}

/** 设置页图标的固定配色（五彩，不跟随莫奈取色），深浅色背景下都能看清。 */
internal fun settingsIconColor(icon: ImageVector): Color = when (icon) {
    SettingsIcons.Folder, SettingsIcons.FolderAdd, SettingsIcons.Archive -> Color(0xFFF59E0B)
    SettingsIcons.Recording, SettingsIcons.Log -> Color(0xFFEF4444)
    SettingsIcons.Scan, SettingsIcons.Chip -> Color(0xFF10B981)
    SettingsIcons.Short, SettingsIcons.Cloud, SettingsIcons.Fullscreen -> Color(0xFF06B6D4)
    SettingsIcons.Beat, SettingsIcons.Cover -> Color(0xFFEC4899)
    SettingsIcons.Motion, SettingsIcons.Format, SettingsIcons.Sliders -> Color(0xFF8B5CF6)
    else -> Color(0xFF3B82F6)
}
