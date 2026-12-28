package pl.rycerz.wpisnik.ui

import android.graphics.HardwareRenderer
import org.robolectric.annotation.ClassName
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.annotation.RealObject
import org.robolectric.shadows.GraphicsShadowPicker
import org.robolectric.shadows.ShadowHardwareRenderer
import org.robolectric.shadows.ShadowNativeHardwareRenderer
import org.robolectric.util.ReflectionHelpers.ClassParameter.from
import org.robolectric.util.ReflectionHelpers.callInstanceMethod

/**
 * Draws every frame, for all tests with real graphics (robolectric.properties). The native renderer skips a frame that is
 * not newer than the last one, and Robolectric 4.18.1 can stamp a frame a step (15 ms) back. A screen ready within that step
 * after its empty window was skipped, and its picture showed the empty window. Robolectric's own guard covers only 2 ms.
 */
@Implements(
    HardwareRenderer::class, isInAndroidSdk = false, callNativeMethodsByDefault = true,
    shadowPicker = EveryFrameDrawn.Picker::class,
)
class EveryFrameDrawn : ShadowNativeHardwareRenderer() {
    @RealObject private lateinit var renderer: HardwareRenderer

    @Implementation
    fun syncAndDrawFrame(@ClassName("android.graphics.FrameInfo") frame: Any): Int {
        callInstanceMethod<Unit>(renderer, "forceDrawNextFrame")
        return callInstanceMethod(ShadowNativeHardwareRenderer::class.java, this, "syncAndDrawFrame", from(frame.javaClass, frame))
    }

    class Picker : GraphicsShadowPicker<Any>(ShadowHardwareRenderer::class.java, EveryFrameDrawn::class.java)
}
