package pl.rycerz.wpisnik.ui.parts

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.unit.dp

/**
 * The icons of the look (C.5): a 24 unit viewport, outline, stroke 1.8, round caps and joins, paths as drawn in the
 * mockups. The two parts of the mark are filled shapes on a 72 unit viewport, the middle 72 of the launcher icon's
 * 108 unit canvas, so the sun is a whole half disc.
 */
object WpisnikIcons {
    val Image = outline(
        "Image",
        "M5.5 5h13A2.5 2.5 0 0 1 21 7.5v9a2.5 2.5 0 0 1-2.5 2.5h-13A2.5 2.5 0 0 1 3 16.5v-9A2.5 2.5 0 0 1 5.5 5Z" +
            "M10.1 10a1.6 1.6 0 1 1-3.2 0a1.6 1.6 0 1 1 3.2 0M21 15.5l-5-5L7.5 19",
    )
    val Camera = outline("Camera", "M3 7h4l2-3h6l2 3h4v13H3ZM16 13a4 4 0 1 1-8 0a4 4 0 1 1 8 0")
    val Plus = outline("Plus", "M12 5v14M5 12h14")
    val Italic = outline("Italic", "M10.5 5.5H17M7 18.5h6.5M14 5.5l-4 13")
    val Link = outline("Link", "M10 14a4 4 0 0 0 5.7 0l3-3A4 4 0 0 0 13 5.3l-1 1M14 10a4 4 0 0 0-5.7 0l-3 3A4 4 0 0 0 11 18.7l1-1")
    val ListItem = outline("List", "M9.5 6.5H20M9.5 12H20M9.5 17.5H20M4 6.5h1.5M4 12h1.5M4 17.5h1.5")
    val Quote = outline("Quote", "M5 7h5v6l-2 4H6l1.5-4H5zM14 7h5v6l-2 4h-2l1.5-4H14z")
    val Later = outline(
        "Send later",
        "M16.5 2.5L8.3 10.7M16.5 2.5l-3.6 10M16.5 2.5L2.5 7.6l5.8 3.1 1.6 3" +
            "M21.5 17a4.7 4.7 0 1 1-9.4 0a4.7 4.7 0 1 1 9.4 0M16.8 14.8v2.4l1.6 1",
    )
    val Clock = outline("Clock", "M21 12a9 9 0 1 1-18 0a9 9 0 1 1 18 0M12 7v5.2l3.2 2")
    val Calendar = outline(
        "Calendar",
        "M6 5.5h12a2 2 0 0 1 2 2V18a2 2 0 0 1-2 2H6a2 2 0 0 1-2-2V7.5a2 2 0 0 1 2-2ZM4 10h16M8.5 3.5v4M15.5 3.5v4",
    )
    val Send: ImageVector = outline("Send", "M21 3L10.5 13.5M21 3l-6.5 18-4-7.5L3 9.5z")
    val Folder: ImageVector = outline("Folder", "M3 7.5a2 2 0 0 1 2-2h4l2 2h8a2 2 0 0 1 2 2v7.5a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2z")
    val Back: ImageVector = outline("Back", "M20 12H4M11 5l-7 7 7 7", autoMirror = true)
    val ChevronRight: ImageVector = outline("Chevron right", "M9 6l6 6-6 6", autoMirror = true)
    val ChevronDown: ImageVector = outline("Chevron down", "M6 9l6 6 6-6")

    /** The chevron down turned half a turn, as the mockups draw it. */
    val ChevronUp: ImageVector = outline("Chevron up", "M18 15l-6-6-6 6")
    val ToEnd = outline("To the end", "M12 4v10M7.5 10l4.500 4.500L16.500 10M5 19.500h14")
    val Check: ImageVector = outline("Check", "M5 12.5l4.5 4.5L19 7")

    /** Three dots: the mockups' circles of radius 0.9 written as arcs. */
    val More: ImageVector = outline(
        "More",
        "M12.9 5.5a.9 .9 0 1 0-1.8 0 .9 .9 0 1 0 1.8 0M12.9 12a.9 .9 0 1 0-1.8 0 .9 .9 0 1 0 1.8 0" +
            "M12.9 18.5a.9 .9 0 1 0-1.8 0 .9 .9 0 1 0 1.8 0",
    )
    val Pen: ImageVector = outline("Pen", "M4 20h4L19.5 8.5l-4-4L4 16zM13.5 6.5l4 4")
    val Close: ImageVector = outline("Close", "M6 6l12 12M18 6L6 18")

    /** The crossed eye. */
    val Draft: ImageVector = outline(
        "Draft",
        "M3 3l18 18M10.6 10.6a2 2 0 0 0 2.8 2.8M9.8 5.8a9.3 9.3 0 0 1 2.2-.3c6 0 9.5 6.5 9.5 6.5a17 17 0 0 1-2.7 3.3" +
            "M6 7.4A17 17 0 0 0 2.500 12s3.500 6.500 9.500 6.500c1.600 0 3-.5 4.300-1.200",
    )
    val CloudOff: ImageVector = outline("Cloud off", "M3 3l18 18M6 17a4 4 0 0 1-1-8m3-2a6 6 0 0 1 11 4 3 3 0 0 1 1 6M6 17h10")

    /** The circle with an exclamation mark: the mockups' circle of radius 9 written as arcs. */
    val Problem: ImageVector = outline("Problem", "M21 12a9 9 0 1 0-18 0 9 9 0 1 0 18 0M12 7.5v5.5M12 16.3v.2")

    /** The sun of the mark. */
    val MarkSun: ImageVector = filled("Mark sun", "M19,24A17,17 0 0 1 53,24Z")

    /** The three lines of text of the mark. */
    val MarkLines: ImageVector = filled(
        "Mark lines",
        "M16,32h40a3,3 0 0 1 0,6h-40a3,3 0 0 1 0,-6z",
        "M16,43h40a3,3 0 0 1 0,6h-40a3,3 0 0 1 0,-6z",
        "M16,54h20a3,3 0 0 1 0,6h-20a3,3 0 0 1 0,-6z",
    )
}

internal fun outline(name: String, path: String, autoMirror: Boolean = false): ImageVector =
    ImageVector.Builder(name, 24.dp, 24.dp, 24f, 24f, autoMirror = autoMirror).addPath(
        pathData = PathParser().parsePathString(path).toNodes(),
        stroke = SolidColor(Color.Black),
        strokeLineWidth = 1.8f,
        strokeLineCap = StrokeCap.Round,
        strokeLineJoin = StrokeJoin.Round,
    ).build()

private fun filled(name: String, vararg paths: String): ImageVector =
    ImageVector.Builder(name, 72.dp, 72.dp, 72f, 72f).apply {
        for (path in paths) addPath(pathData = PathParser().parsePathString(path).toNodes(), fill = SolidColor(Color.Black))
    }.build()
