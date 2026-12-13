package pl.rycerz.wpisnik.ui.composer

import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import pl.rycerz.wpisnik.core.post.DraftPhoto

/** The three landscapes from the drawings. Screen tests never read personal photos. */
@Composable
internal fun TestPhoto(photo: DraftPhoto, modifier: Modifier) {
    Canvas(modifier) {
        val (sky, hill, shore) = when (photo.sha256.first()) {
            '2' -> listOf(0xffe8c9a0, 0xffb5763f, 0xff6e4424)
            '3' -> listOf(0xffbfd3dc, 0xff8c9aa1, 0xff5b666c)
            else -> listOf(0xff9db7c4, 0xff5e7f63, 0xff3f5a47)
        }
        drawRect(Color(sky))
        fun slope(height: Float) = Path().apply {
            moveTo(0f, size.height * (height + .09f))
            lineTo(size.width, size.height * (height - .09f))
            lineTo(size.width, size.height)
            lineTo(0f, size.height)
            close()
        }
        drawPath(slope(.46f), Color(hill))
        drawPath(slope(.70f), Color(shore))
    }
}
