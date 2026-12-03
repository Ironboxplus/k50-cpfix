package top.ironbox.cpfix.proto

import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onRoot
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.captureRoboImage
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Phone-width renders, written to build/outputs/roborazzi (uploaded by design.yml). */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "w411dp-h914dp-xhdpi")
class ScreenshotTest {
    @get:Rule
    val compose = createComposeRule()

    private val session by lazy { loadSession(ApplicationProvider.getApplicationContext()) }

    @Test
    fun overview() {
        compose.setContent { ProtoTheme { ProtoApp(session) } }
        compose.onRoot().captureRoboImage("build/outputs/roborazzi/overview.png")
    }
}
