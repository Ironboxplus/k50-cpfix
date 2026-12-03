package top.ironbox.cpfix.proto

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipe
import androidx.compose.ui.test.swipeRight
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.ExperimentalRoborazziApi
import com.github.takahirom.roborazzi.captureRoboImage
import com.github.takahirom.roborazzi.captureScreenRoboImage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import top.ironbox.cpfix.Params
import top.ironbox.cpfix.Session
import top.ironbox.cpfix.ui.CpfixPage
import top.ironbox.cpfix.ui.CpfixTheme
import top.ironbox.cpfix.ui.NoRootMessage
import top.ironbox.cpfix.ui.PageState
import top.ironbox.cpfix.ui.StatusMessage
import top.ironbox.cpfix.ui.TimelineGeom
import java.time.Instant
import java.time.ZoneOffset

/** The real phone's size in dp. */
const val PHONE = "w411dp-h914dp-xhdpi"

/** Tall window for full-page captures (the page node wraps its content). */
const val TALL = "w411dp-h3300dp-xhdpi"

/** Wall clock of the newest recorded sample, so the event chips show fixed times. */
private val NEWEST = Instant.parse("2026-12-04T03:46:00Z").toEpochMilli()

/**
 * Renders written to build/outputs/roborazzi (uploaded by design.yml), and the touch behaviour checks. Every touch
 * goes through performTouchInput on the same handles a finger would use; positions come from the geometry the
 * screen draws with.
 */
@OptIn(ExperimentalRoborazziApi::class)
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = PHONE)
class ScreenshotTest {
    @get:Rule
    val compose = createComposeRule()

    private val recorded by lazy { loadSession(ApplicationProvider.getApplicationContext()).copy(newestWallMs = NEWEST) }

    private fun out(name: String) = "build/outputs/roborazzi/$name.png"

    private fun show(dark: Boolean = false, fullPage: Boolean = true, session: Session = recorded): PageState {
        val state = PageState(session, ZoneOffset.UTC)
        compose.setContent { CpfixTheme(dark = dark) { CpfixPage(state, fullPage = fullPage, autoHideMs = 0L) } }
        compose.waitForIdle()
        return state
    }

    private fun page(name: String) = compose.onNodeWithTag("page").captureRoboImage(out(name))

    private fun values(state: PageState) = Params.all.associate { it.name to state.raw(it.name) }

    /** A knob picked up by a long press, then dragged; [shot] captures the chart section while it is lifted. */
    private fun liftAndDrag(state: PageState, name: String, shot: String? = null, target: (TimelineGeom) -> Float) {
        compose.onNodeWithTag("timeline").performTouchInput {
            val g = TimelineGeom.of(width.toFloat(), this, state)
            val k = g.knobs(state).first { it.name == name }
            val start = k.center
            // the value follows the finger's movement from the line, not the pushed-in knob position
            val end = Offset(start.x, target(g) + (start.y - k.y))
            down(start)
            advanceEventTime(viewConfiguration.longPressTimeoutMillis + 150)
            moveTo(Offset(start.x, (start.y + end.y) / 2))
            if (shot != null) {
                compose.waitForIdle()
                compose.onNodeWithTag("sec_timeline").captureRoboImage(out(shot))
            }
            moveTo(end)
            up()
        }
        compose.waitForIdle()
    }

    private fun withCounter(s: Session, from: Int, node: String, key: String, bump: Int): Session = s.copy(
        samples = s.samples.mapIndexed { i, x ->
            if (i < from) x else {
                val cur = x.status[node].orEmpty()
                val next = (cur[key]?.toIntOrNull() ?: 0) + bump
                x.copy(status = x.status + (node to (cur + (key to next.toString()))))
            }
        },
    )

    // ------------------------------------------------------------------ the page

    @Test
    @Config(qualifiers = TALL)
    fun page_light() {
        show()
        page("01_page_light")
        compose.onNodeWithTag("sec_path").captureRoboImage(out("01a_path_now"))
        compose.onNodeWithTag("sec_timeline").captureRoboImage(out("01b_charts"))
        compose.onNodeWithTag("sec_pd").captureRoboImage(out("01c_charger_phone"))
        compose.onNodeWithTag("settings").captureRoboImage(out("01d_settings"))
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
    fun phone_settings_screen() {
        show(fullPage = false)
        compose.onNodeWithTag("group_电流与温控").performScrollTo()
        compose.waitForIdle()
        compose.onRoot().captureRoboImage(out("03b_settings_screen"))
    }

    // ------------------------------------------------------------------ handles

    @Test
    @Config(qualifiers = TALL)
    fun temp_band_dragged_by_its_knob() {
        val state = show()
        liftAndDrag(state, "batt_temp_hi", shot = "04b_knob_lifted") { g -> g.ty(340f) }
        assertEquals(340, state.raw("batt_temp_hi"))
        assertNotNull(state.snack)
        page("04_temp_hi_34")
        compose.onNodeWithTag("sec_timeline").captureRoboImage(out("04a_charts_temp_hi_34"))
    }

    @Test
    fun knob_lifted_look() {
        val state = show(fullPage = false)
        compose.onNodeWithTag("sec_timeline").performScrollTo()
        state.lifted = "batt_temp_hi"
        compose.waitForIdle()
        compose.onNodeWithTag("sec_timeline").captureRoboImage(out("04c_knob_lifted_look"))
    }

    @Test
    @Config(qualifiers = TALL)
    fun fv_ceiling_dragged() {
        val state = show()
        liftAndDrag(state, "fv_ceiling_mv") { g -> g.vy(4420f) }
        assertEquals(4420, state.raw("fv_ceiling_mv"))
        page("13_fv_ceiling_4420")
    }

    @Test
    fun a_tap_on_a_knob_opens_the_editor_and_changes_nothing() {
        val state = show(fullPage = false)
        val before = values(state)
        compose.onNodeWithTag("timeline").performTouchInput {
            val g = TimelineGeom.of(width.toFloat(), this, state)
            click(g.knobs(state).first { it.name == "batt_temp_hi" }.center)
        }
        compose.waitForIdle()
        assertEquals("batt_temp_hi", state.popover?.name)
        assertEquals(before, values(state))
        assertNull(state.snack)
        captureScreenRoboImage(out("08_popover_temp_hi"))
    }

    @Test
    fun scrolling_across_the_charts_changes_nothing() {
        val state = show(fullPage = false)
        val before = values(state)
        compose.onNodeWithTag("sec_timeline").performScrollTo()
        compose.waitForIdle()
        // quick swipes that start right on each knob, up and down, like a finger scrolling the page
        for (name in listOf("batt_temp_hi", "batt_temp_lo", "fv_ceiling_mv")) {
            compose.onNodeWithTag("timeline").performTouchInput {
                val g = TimelineGeom.of(width.toFloat(), this, state)
                val c = g.knobs(state).first { it.name == name }.center
                swipe(c, Offset(c.x, (c.y - g.dp(120)).coerceAtLeast(2f)), durationMillis = 120)
                swipe(c, Offset(c.x, (c.y + g.dp(120)).coerceAtMost(height - 2f)), durationMillis = 120)
            }
            compose.waitForIdle()
        }
        // and a slower drag across the middle of the charts
        compose.onNodeWithTag("timeline").performTouchInput {
            swipe(Offset(width / 2f, height * 0.8f), Offset(width / 2f, height * 0.2f), durationMillis = 300)
        }
        compose.waitForIdle()
        assertEquals(before, values(state))
        assertNull(state.snack)
        assertNull(state.lifted)
        assertNull(state.cursor)
    }

    @Test
    fun a_scroll_that_ends_on_a_knob_changes_nothing() {
        val state = show(fullPage = false)
        val before = values(state)
        compose.onNodeWithTag("scroll").performTouchInput {
            swipe(Offset(width / 2f, height * 0.9f), Offset(width / 2f, height * 0.1f), durationMillis = 150)
        }
        compose.waitForIdle()
        assertEquals(before, values(state))
        assertNull(state.snack)
    }

    @Test
    fun a_long_press_then_drag_changes_the_value() {
        val state = show(fullPage = false)
        compose.onNodeWithTag("sec_timeline").performScrollTo()
        compose.waitForIdle()
        assertEquals(420, state.raw("batt_temp_hi"))
        liftAndDrag(state, "batt_temp_hi") { g -> g.ty(360f) }
        assertEquals(360, state.raw("batt_temp_hi"))
        assertNotNull(state.snack)
        assertNull(state.lifted)
    }

    @Test
    fun a_long_press_without_moving_changes_nothing() {
        val state = show(fullPage = false)
        compose.onNodeWithTag("sec_timeline").performScrollTo()
        compose.waitForIdle()
        val before = values(state)
        liftAndDrag(state, "fv_ceiling_mv") { g -> g.knobs(state).first { it.name == "fv_ceiling_mv" }.y + 1f }
        assertEquals(before, values(state))
        assertNull(state.snack)
    }

    // ------------------------------------------------------------------ looking back

    @Test
    @Config(qualifiers = TALL)
    fun event_chip_tapped() {
        val state = show()
        compose.onAllNodesWithTag("chip").onFirst().performClick()
        compose.waitForIdle()
        assertNotNull(state.cursor)
        assertNotNull(state.lookEvent)
        compose.onNodeWithTag("look_banner").assertIsDisplayed()
        val cursor = state.cursor
        val end = state.winEnd
        page("06_chip_look")
        // data goes on arriving: the window stays, the cursor stays
        val s = recorded
        val extra = (1..40).map { k -> s.samples.last().let { it.copy(t = it.t + k) } }
        state.update(s.copy(samples = s.samples + extra))
        compose.waitForIdle()
        assertEquals(cursor, state.cursor)
        assertEquals(end, state.winEnd, 0.0)
        page("06b_after_update_frozen")
        compose.onNodeWithTag("go_live").performClick()
        compose.waitForIdle()
        assertNull(state.cursor)
        assertEquals(state.tEnd, state.winEnd, 0.0)
    }

    @Test
    fun event_chip_tapped_phone() {
        show(fullPage = false)
        compose.onAllNodesWithTag("chip").onFirst().performScrollTo().performClick()
        compose.waitForIdle()
        compose.onNodeWithTag("sec_timeline").performScrollTo()
        compose.waitForIdle()
        compose.onRoot().captureRoboImage(out("06a_chip_look_phone"))
    }

    @Test
    @Config(qualifiers = TALL)
    fun time_slider_moved() {
        val state = show()
        compose.onNodeWithTag("time_slider").performSemanticsAction(SemanticsActions.SetProgress) { it(0.4f) }
        compose.waitForIdle()
        assertNotNull(state.cursor)
        assertNull(state.lookEvent)
        page("07_slider_moved")
        compose.onNodeWithTag("time_slider").performSemanticsAction(SemanticsActions.SetProgress) { it(1f) }
        compose.waitForIdle()
        assertNull(state.cursor)
        page("07a_slider_back_live")
    }

    @Test
    @Config(qualifiers = TALL)
    fun many_event_chips() {
        var s = withCounter(recorded, 90, "softreset", "tolerated", 1)
        s = withCounter(s, 120, "pdRecovery", "hard_resets", 1)
        s = withCounter(s, 150, "sourceLimit", "holds", 1)
        s = withCounter(s, 165, "softreset", "exits", 1)
        show(session = s)
        compose.onNodeWithTag("sec_timeline").captureRoboImage(out("16_many_event_chips"))
    }

    @Test
    fun no_events() {
        val s = recorded.copy(samples = recorded.samples.take(24))
        show(fullPage = true, session = s)
        compose.onNodeWithTag("no_events").assertIsDisplayed()
        compose.onNodeWithTag("sec_timeline").captureRoboImage(out("17_no_events"))
    }

    // ------------------------------------------------------------------ settings

    @Test
    fun entry_high_soc_from_the_settings() {
        val state = show(fullPage = false)
        compose.onNodeWithTag("plus_entry_high_soc").performScrollTo().performClick()
        compose.waitForIdle()
        assertEquals(50, state.raw("entry_high_soc"))
        compose.onNodeWithTag("snackbar").assertIsDisplayed()
        compose.onNodeWithText("进泵电量上限 → 50 % · 下次开始快充时生效", substring = true).assertIsDisplayed()
        compose.onRoot().captureRoboImage(out("14_entry_high_soc_snackbar"))
    }

    @Test
    @Config(qualifiers = TALL)
    fun fcc_cap_from_the_settings_shows_on_the_chart() {
        val state = show()
        assertEquals(0, state.raw("fcc_cap_ma"))
        repeat(16) { compose.onNodeWithTag("plus_fcc_cap_ma").performClick() }
        compose.waitForIdle()
        assertEquals(2000, state.raw("fcc_cap_ma"))
        page("05_fcc_cap_2000_from_settings")
        compose.onNodeWithTag("sec_timeline").captureRoboImage(out("05a_charts_with_cap"))
    }

    @Test
    fun value_dialog_needs_ok() {
        val state = show(fullPage = false)
        compose.onNodeWithTag("value_fv_drop_max_mv").performScrollTo().performClick()
        compose.waitForIdle()
        compose.onNodeWithTag("dialog_slider").performSemanticsAction(SemanticsActions.SetProgress) { it(100f) }
        compose.waitForIdle()
        captureScreenRoboImage(out("15_value_dialog"))
        assertEquals(0, state.raw("fv_drop_max_mv"))
        compose.onNodeWithText("取消").performClick()
        compose.waitForIdle()
        assertEquals(0, state.raw("fv_drop_max_mv"))
        compose.onNodeWithTag("value_fv_drop_max_mv").performClick()
        compose.waitForIdle()
        compose.waitForIdle()
        compose.onNodeWithTag("dialog_slider").performSemanticsAction(SemanticsActions.SetProgress) { it(100f) }
        compose.waitForIdle()
        compose.onNodeWithTag("dialog_ok").performClick()
        compose.waitForIdle()
        assertEquals(100, state.raw("fv_drop_max_mv"))
        assertNotNull(state.snack)
    }

    @Test
    fun undo_snackbar() {
        val state = show(fullPage = false)
        compose.onNodeWithTag("switch_fast_ramp").performScrollTo().performClick()
        compose.waitForIdle()
        assertEquals(0, state.raw("fast_ramp"))
        compose.onRoot().captureRoboImage(out("10_undo_snackbar"))
        compose.onNodeWithText("撤销").performClick()
        compose.waitForIdle()
        assertEquals(1, state.raw("fast_ramp"))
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

    // ------------------------------------------------------------------ sheet and the other states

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
    fun no_charger() {
        val last = recorded.samples.last()
        val s = recorded.copy(samples = recorded.samples.dropLast(1) + last.copy(online = 0, ibatMa = -420, cpmVbusMv = 0, cpsVbusMv = 0))
        show(fullPage = false, session = s)
        compose.onRoot().captureRoboImage(out("18_no_charger"))
    }

    @Test
    fun module_not_loaded() {
        show(fullPage = false, session = recorded.copy(moduleLoaded = false))
        compose.onNodeWithTag("not_loaded").assertIsDisplayed()
        compose.onRoot().captureRoboImage(out("19_module_not_loaded"))
    }

    @Test
    fun loading_and_no_root() {
        compose.setContent { CpfixTheme { StatusMessage("读取中", "正在读取充电状态…", loading = true) } }
        compose.waitForIdle()
        compose.onRoot().captureRoboImage(out("20_loading"))
    }

    @Test
    fun no_root() {
        compose.setContent { CpfixTheme { NoRootMessage() } }
        compose.waitForIdle()
        compose.onRoot().captureRoboImage(out("20b_no_root"))
    }
}
