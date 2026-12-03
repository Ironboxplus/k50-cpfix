package top.ironbox.cpfix.proto

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.ExperimentalRoborazziApi
import com.github.takahirom.roborazzi.captureRoboImage
import com.github.takahirom.roborazzi.captureScreenRoboImage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import top.ironbox.cpfix.ui.CpfixPage
import top.ironbox.cpfix.ui.CpfixTheme
import top.ironbox.cpfix.ui.PageState
import top.ironbox.cpfix.ui.TimelineGeom

/** The real phone's size in dp. */
const val PHONE = "w411dp-h914dp-xhdpi"

/** Tall window for full-page captures (the page node wraps its content). */
const val TALL = "w411dp-h1500dp-xhdpi"

/**
 * Renders written to build/outputs/roborazzi (uploaded by design.yml). Every drag goes through
 * performTouchInput on the same handles a finger would use; positions come from the geometry the
 * screen draws with.
 */
@OptIn(ExperimentalRoborazziApi::class)
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = PHONE)
class ScreenshotTest {
    @get:Rule
    val compose = createComposeRule()

    private val session by lazy { loadSession(ApplicationProvider.getApplicationContext()) }

    private fun out(name: String) = "build/outputs/roborazzi/$name.png"

    private fun show(dark: Boolean = false, fullPage: Boolean = true): PageState {
        val state = PageState(session)
        compose.setContent { CpfixTheme(dark = dark) { CpfixPage(state, fullPage = fullPage, autoHideMs = 0L) } }
        compose.waitForIdle()
        return state
    }

    private fun page(name: String) = compose.onNodeWithTag("page").captureRoboImage(out(name))

    private fun dragTimelineKnob(state: PageState, name: String, target: (TimelineGeom) -> Float) {
        compose.onNodeWithTag("timeline").performTouchInput {
            val g = TimelineGeom.of(width.toFloat(), this, state)
            val start = g.knobs(state).first { it.k.name == name }.rect.center
            val end = Offset(start.x, target(g))
            // past the touch slop first, so short moves (10 mV is ~3 dp) still start a drag
            val away = if (end.y >= start.y) start.y + g.dp(24) else start.y - g.dp(24)
            down(start)
            moveTo(Offset(start.x, away))
            moveTo(end)
            up()
        }
        compose.waitForIdle()
    }

    private fun scrubTo(state: PageState, time: Double) {
        compose.onNodeWithTag("timeline").performTouchInput {
            // x and the chart rows do not depend on the value ranges
            val g = TimelineGeom(width.toFloat(), this, t0 = state.winStart, t1 = state.tEnd)
            val y = g.vBottom - g.dp(8)
            val x = g.x(time)
            down(Offset(x - g.dp(36), y))
            moveTo(Offset(x - g.dp(18), y))
            moveTo(Offset(x, y))
            up()
        }
        compose.waitForIdle()
    }

    @Test
    @Config(qualifiers = TALL)
    fun page_light() {
        show()
        page("01_page_light")
        compose.onNodeWithTag("sec_path").captureRoboImage(out("01a_path_now"))
        compose.onNodeWithTag("sec_timeline").captureRoboImage(out("01b_timeline"))
        compose.onNodeWithTag("sec_pd").captureRoboImage(out("01c_charger_phone"))
    }

    @Test
    @Config(qualifiers = TALL)
    fun page_dark() {
        show(dark = true)
        page("02_page_dark")
    }

    @Test
    fun phone_first_screen() {
        show(fullPage = false)
        compose.onRoot().captureRoboImage(out("03_phone_first_screen"))
    }

    @Test
    @Config(qualifiers = TALL)
    fun temp_band_dragged() {
        val state = show()
        dragTimelineKnob(state, "batt_temp_hi") { g -> g.ty(340f) }
        assertEquals(340, state.raw("batt_temp_hi"))
        page("04_temp_hi_34")
        compose.onNodeWithTag("sec_timeline").captureRoboImage(out("04a_timeline_temp_hi_34"))
    }

    @Test
    @Config(qualifiers = TALL)
    fun fcc_cap_2000() {
        val state = show()
        dragTimelineKnob(state, "fcc_cap_ma") { g -> g.cy(2000f) }
        assertEquals(2000, state.raw("fcc_cap_ma"))
        page("05_fcc_cap_2000")
    }

    @Test
    @Config(qualifiers = TALL)
    fun scrub_t20_vs_t120() {
        val state = show()
        scrubTo(state, 20.0)
        assertNotNull(state.cursor)
        page("06_scrub_t20")
        compose.onNodeWithTag("sec_path").captureRoboImage(out("06a_path_t20"))
        scrubTo(state, 120.0)
        page("07_scrub_t120")
        compose.onNodeWithTag("sec_path").captureRoboImage(out("07a_path_t120"))
    }

    @Test
    @Config(qualifiers = TALL)
    fun scrub_t20_dark() {
        val state = show(dark = true)
        scrubTo(state, 20.0)
        page("06d_scrub_t20_dark")
    }

    @Test
    fun handle_popover() {
        val state = show(fullPage = false)
        compose.onNodeWithTag("timeline").performTouchInput {
            val g = TimelineGeom.of(width.toFloat(), this, state)
            click(g.knobs(state).first { it.k.name == "batt_temp_hi" }.rect.center)
        }
        compose.waitForIdle()
        assertEquals("batt_temp_hi", state.popover?.name)
        captureScreenRoboImage(out("08_popover_temp_hi"))
    }

    @Test
    fun patch_sheet() {
        show(fullPage = false)
        compose.onNodeWithTag("patch_pill").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("P12").performClick()
        compose.waitForIdle()
        captureScreenRoboImage(out("09_patch_sheet"))
    }

    @Test
    fun patch_sheet_dark() {
        show(dark = true, fullPage = false)
        compose.onNodeWithTag("patch_pill").performClick()
        compose.waitForIdle()
        captureScreenRoboImage(out("09d_patch_sheet_dark"))
    }

    @Test
    fun undo_snackbar() {
        val state = show(fullPage = false)
        dragTimelineKnob(state, "fcc_cap_ma") { g -> g.cy(2000f) }
        assertEquals(2000, state.raw("fcc_cap_ma"))
        compose.onRoot().captureRoboImage(out("10_undo_snackbar"))
        compose.onNodeWithText("撤销").performClick()
        compose.waitForIdle()
        assertEquals(0, state.raw("fcc_cap_ma"))
        assertNull(state.snack)
        compose.onRoot().captureRoboImage(out("11_after_undo"))
    }

    @Test
    @Config(qualifiers = TALL)
    fun enable_off() {
        val state = show()
        compose.onNodeWithTag("enable").performClick()
        compose.waitForIdle()
        assertEquals(0, state.raw("enable"))
        page("12_enable_off_stock")
    }

    @Test
    @Config(qualifiers = TALL)
    fun fv_ceiling_4420() {
        val state = show()
        dragTimelineKnob(state, "fv_ceiling_mv") { g -> g.vy(4420f) }
        assertEquals(4420, state.raw("fv_ceiling_mv"))
        page("13_fv_ceiling_4420")
    }
}
