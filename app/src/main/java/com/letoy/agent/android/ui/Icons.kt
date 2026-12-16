package com.letoy.agent.android.ui

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.addPathNodes
import androidx.compose.ui.unit.dp

/** 用到的几个 Material 图标（路径来自 Material Icons，Apache 2.0；线条图标来自 Lucide，ISC），免得引整个图标库。 */
internal object LetoyIcons {
    val Send = icon("Send", "M2.01,21L23,12 2.01,3 2,10l15,2 -15,2z")

    val Stop = icon("Stop", "M6,6h12v12H6z")

    // Lucide square-pen（ISC）
    val NewChat = strokeIcon(
        "NewChat",
        "M12,3H5a2,2 0,0 0,-2 2v14a2,2 0,0 0,2 2h14a2,2 0,0 0,2 -2v-7",
        "M18.375,2.625a1,1 0,0 1,3 3l-9.013,9.014a2,2 0,0 1,-0.853 0.505l-2.873,0.84a0.5,0.5 0,0 1,-0.62 -0.62" +
            "l0.84,-2.873a2,2 0,0 1,0.506 -0.852z",
    )

    val Back = strokeIcon("Back", "M15,18l-6,-6 6,-6")

    // Lucide maximize-2（ISC）：悬浮框「在 letoy 中打开」
    val Expand = strokeIcon("Expand", "M15,3h6v6", "M9,21H3v-6", "M21,3l-7,7", "M3,21l7,-7")

    val ChevronRight = strokeIcon("ChevronRight", "M9,18l6,-6 -6,-6")

    // Lucide x（ISC）：公钥列表行的移除钮
    val X = strokeIcon("X", "M18,6L6,18", "M6,6l12,12")

    // Lucide rotate-cw（ISC）
    val Refresh = strokeIcon(
        "Refresh",
        "M21,12a9,9 0,1 1,-9 -9c2.52,0 4.93,1 6.74,2.74L21,8",
        "M21,3v5h-5",
    )

    // Lucide settings（ISC）
    val Settings = strokeIcon(
        "Settings",
        "M12.22,2h-0.44a2,2 0,0 0,-2 2v0.18a2,2 0,0 1,-1 1.73l-0.43,0.25a2,2 0,0 1,-2 0l-0.15,-0.08a2,2 0,0 0," +
            "-2.73 0.73l-0.22,0.38a2,2 0,0 0,0.73 2.73l0.15,0.1a2,2 0,0 1,1 1.72v0.51a2,2 0,0 1,-1 1.74l-0.15,0.09" +
            "a2,2 0,0 0,-0.73 2.73l0.22,0.38a2,2 0,0 0,2.73 0.73l0.15,-0.08a2,2 0,0 1,2 0l0.43,0.25a2,2 0,0 1,1 1.73" +
            "V20a2,2 0,0 0,2 2h0.44a2,2 0,0 0,2 -2v-0.18a2,2 0,0 1,1 -1.73l0.43,-0.25a2,2 0,0 1,2 0l0.15,0.08" +
            "a2,2 0,0 0,2.73 -0.73l0.22,-0.39a2,2 0,0 0,-0.73 -2.73l-0.15,-0.08a2,2 0,0 1,-1 -1.74v-0.5a2,2 0,0 1," +
            "1 -1.74l0.15,-0.09a2,2 0,0 0,0.73 -2.73l-0.22,-0.38a2,2 0,0 0,-2.73 -0.73l-0.15,0.08a2,2 0,0 1,-2 0" +
            "l-0.43,-0.25a2,2 0,0 1,-1 -1.73V4a2,2 0,0 0,-2 -2z",
        "M15,12a3,3 0,1 1,-6 0a3,3 0,1 1,6 0z",
    )

    val Plus = strokeIcon("Plus", "M5,12h14", "M12,5v14")

    val Check = strokeIcon("Check", "M20,6L9,17l-5,-5")

    // Lucide x（ISC）
    val Close = strokeIcon("Close", "M18,6L6,18", "M6,6l12,12")

    val ChevronDown = strokeIcon("ChevronDown", "M6,9l6,6 6,-6")

    // Lucide terminal（ISC）
    val Terminal = strokeIcon("Terminal", "M4 17l6 -6 -6 -6", "M12 19h8")

    // ChatGPT 式两短横菜单（抽屉入口）
    val Menu = strokeIcon("Menu", "M4,9h16", "M4,15h10")

    // 发送：上箭头（Lucide arrow-up，ISC）——圆钮里比纸飞机利落
    val ArrowUp = strokeIcon("ArrowUp", "M12,19V5", "M5,12l7,-7 7,7")

    // 停止：圆角实心方块，放进圆钮里
    val StopSquare = icon("StopSquare",
        "M8,6h8a2,2 0,0 1,2 2v8a2,2 0,0 1,-2 2h-8a2,2 0,0 1,-2 -2v-8a2,2 0,0 1,2 -2z")

    // Lucide copy（ISC）
    val Copy = strokeIcon(
        "Copy",
        "M10,8h10a2,2 0,0 1,2 2v10a2,2 0,0 1,-2 2h-10a2,2 0,0 1,-2 -2v-10a2,2 0,0 1,2 -2z",
        "M4,16c-1.1,0 -2,-0.9 -2,-2V4c0,-1.1 0.9,-2 2,-2h10c1.1,0 2,0.9 2,2",
    )

    // Lucide search（ISC）
    val Search = strokeIcon("Search", "M19,11a8,8 0,1 1,-16 0a8,8 0,1 1,16 0z", "M21,21l-4.3,-4.3")
    // Lucide edit-3 / trash-2 / globe（设置页 Provider 行的编辑删除、语言行）
    val Pencil = strokeIcon("Pencil", "M12,20h9", "M16.5,3.5a2.12,2.12 0,0 1,3,3L7,19l-4,1 1,-4z")
    val Trash = strokeIcon("Trash", "M3,6h18", "M19,6v14a2,2 0,0 1,-2,2H7a2,2 0,0 1,-2,-2V6",
        "M8,6V4a2,2 0,0 1,2,-2h4a2,2 0,0 1,2,2v2")
    val Globe = strokeIcon("Globe", "M22,12a10,10 0,1 1,-20,0a10,10 0,1 1,20,0z", "M2,12h20",
        "M12,2a15.3,15.3 0,0 1,4,10a15.3,15.3 0,0 1,-4,10a15.3,15.3 0,0 1,-4,-10a15.3,15.3 0,0 1,4,-10z")

    // 设置页前导图标（0.38 设置页整理：同卡要么都有图标要么都没有）
    val Upload = strokeIcon("Upload", "M21,15v4a2,2 0,0 1,-2,2H5a2,2 0,0 1,-2,-2v-4",
        "M17,8l-5,-5 -5,5", "M12,3v12")
    val Download = strokeIcon("Download", "M21,15v4a2,2 0,0 1,-2,2H5a2,2 0,0 1,-2,-2v-4",
        "M7,10l5,5 5,-5", "M12,15V3")
    val Share = strokeIcon("Share", "M21,5a3,3 0,1 1,-6,0a3,3 0,1 1,6,0z", "M9,12a3,3 0,1 1,-6,0a3,3 0,1 1,6,0z",
        "M21,19a3,3 0,1 1,-6,0a3,3 0,1 1,6,0z", "M8.59,13.51l6.83,3.98", "M15.41,6.51l-6.82,3.98")
    val Info = strokeIcon("Info", "M22,12a10,10 0,1 1,-20,0a10,10 0,1 1,20,0z", "M12,16v-4", "M12,8h0.01")
    val Power = strokeIcon("Power", "M18.36,6.64a9,9 0,1 1,-12.73,0", "M12,2v10")
    val Laptop = strokeIcon("Laptop", "M4,6a2,2 0,0 1,2,-2h12a2,2 0,0 1,2,2v9H4z", "M2,19h20")
    val Phone = strokeIcon("Phone", "M7,2h10a2,2 0,0 1,2,2v16a2,2 0,0 1,-2,2H7a2,2 0,0 1,-2,-2V4a2,2 0,0 1,2,-2z",
        "M12,18h0.01")
    val Pulse = strokeIcon("Pulse", "M22,12h-4l-3,9L9,3l-3,9H2")
    val Package = strokeIcon("Package", "M21,8l-9,-5 -9,5v8l9,5 9,-5z", "M3,8l9,5 9,-5", "M12,13v8")
    val Shield = strokeIcon("Shield", "M12,22s8,-4 8,-10V5l-8,-3 -8,3v7c0,6 8,10 8,10z")
    val Image = strokeIcon("Image", "M5,3h14a2,2 0,0 1,2,2v14a2,2 0,0 1,-2,2H5a2,2 0,0 1,-2,-2V5a2,2 0,0 1,2,-2z",
        "M10,9a1.5,1.5 0,1 1,-3,0a1.5,1.5 0,1 1,3,0z", "M21,15l-5,-5L5,21")
    // 设置页专用 Lucide 线性图标（与上同源同线宽，避免同屏/相邻行撞图标）
    val Gauge = strokeIcon("Gauge", "M12,14l4,-4", "M3.34,19a10,10 0,1 1,17.32 0")
    val Blocks = strokeIcon(
        "Blocks",
        "M4,3h5a1,1 0,0 1,1 1v5a1,1 0,0 1,-1 1H4a1,1 0,0 1,-1 -1V4a1,1 0,0 1,1 -1z",
        "M15,3h5a1,1 0,0 1,1 1v5a1,1 0,0 1,-1 1h-5a1,1 0,0 1,-1 -1V4a1,1 0,0 1,1 -1z",
        "M4,14h5a1,1 0,0 1,1 1v5a1,1 0,0 1,-1 1H4a1,1 0,0 1,-1 -1v-5a1,1 0,0 1,1 -1z",
        "M15,14h5a1,1 0,0 1,1 1v5a1,1 0,0 1,-1 1h-5a1,1 0,0 1,-1 -1v-5a1,1 0,0 1,1 -1z",
    )
    val Plug = strokeIcon("Plug", "M12,22v-5", "M9,8V2", "M15,8V2", "M18,8v5a4,4 0,0 1,-4 4h-4a4,4 0,0 1,-4 -4V8Z")
    val Sparkles = strokeIcon(
        "Sparkles",
        "M11.017,2.814a1,1 0,0 1,1.966 0l1.051,5.558a2,2 0,0 0,1.594 1.594l5.558,1.051a1,1 0,0 1,0 1.966" +
            "l-5.558,1.051a2,2 0,0 0,-1.594 1.594l-1.051,5.558a1,1 0,0 1,-1.966 0l-1.051,-5.558" +
            "a2,2 0,0 0,-1.594 -1.594l-5.558,-1.051a1,1 0,0 1,0 -1.966l5.558,-1.051a2,2 0,0 0,1.594 -1.594z",
        "M20,2v4",
        "M22,4h-4",
    )
    val Database = strokeIcon(
        "Database",
        "M21,5c0,1.66 -4.03,3 -9,3S3,6.66 3,5s4.03,-3 9,-3 9,1.34 9,3z",
        "M3,5v14a9,3 0,0 0,18 0V5",
        "M3,12a9,3 0,0 0,18 0",
    )
    val PanelRight = strokeIcon(
        "PanelRight",
        "M5,3h14a2,2 0,0 1,2 2v14a2,2 0,0 1,-2 2H5a2,2 0,0 1,-2 -2V5a2,2 0,0 1,2 -2z",
        "M15,3v18",
    )
    val Zap = strokeIcon("Zap", "M13,2L3,14h9l-1,8 10,-12h-9l1,-8z")
    val Archive = strokeIcon(
        "Archive",
        "M3,3h18a1,1 0,0 1,1 1v3a1,1 0,0 1,-1 1H3a1,1 0,0 1,-1 -1V4a1,1 0,0 1,1 -1z",
        "M4,8v11a2,2 0,0 0,2 2h12a2,2 0,0 0,2 -2V8",
        "M10,12h4",
    )
    val Link = strokeIcon("Link", "M9,17H7A5,5 0,0 1,7 7h2", "M15,7h2a5,5 0,1 1,0 10h-2", "M8,12h8")
    // Lucide file-text（ISC）：开源许可
    val FileText = strokeIcon(
        "FileText",
        "M15,2H6a2,2 0,0 0,-2 2v16a2,2 0,0 0,2 2h12a2,2 0,0 0,2 -2V7Z",
        "M14,2v4a2,2 0,0 0,2 2h4",
        "M10,9H8",
        "M16,13H8",
        "M16,17H8",
    )

    private fun strokeIcon(name: String, vararg paths: String) =
        paths.fold(ImageVector.Builder(name, 24.dp, 24.dp, 24f, 24f)) { b, p -> b.stroke(p) }.build()

    private fun ImageVector.Builder.stroke(path: String) = addPath(
        addPathNodes(path),
        stroke = SolidColor(Color.Black),
        strokeLineWidth = 2f,
        strokeLineCap = StrokeCap.Round,
        strokeLineJoin = StrokeJoin.Round,
    )

    private fun icon(name: String, path: String) =
        ImageVector.Builder(name, 24.dp, 24.dp, 24f, 24f)
            .addPath(addPathNodes(path), fill = SolidColor(Color.Black))
            .build()
}
