package pl.rycerz.wpisnik.ui.theme

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Shapes
import androidx.compose.ui.unit.dp

/** What you press is round, what holds text has 16 dp corners, fields have 8. `large` and `extraLarge` keep Material's 16 and 28. */
val WpisnikShapes: Shapes = Shapes(
    extraSmall = RoundedCornerShape(8.dp),
    small = RoundedCornerShape(16.dp),
    medium = RoundedCornerShape(16.dp),
)
