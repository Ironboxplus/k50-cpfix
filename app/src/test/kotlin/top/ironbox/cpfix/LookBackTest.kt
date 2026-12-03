package top.ironbox.cpfix

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import top.ironbox.cpfix.ui.PageState
import java.time.Instant
import java.time.ZoneOffset

/** Looking back: the right end of the time slider is live, the window is frozen, data never moves the cursor. */
class LookBackTest {
    private fun sample(t: Double, pumps: Boolean = true) = Sample(
        t = t, vbatMv = 4300, ibatMa = 2000, tempDc = 330, soc = 70,
        status = mapOf(Status.STARTUP to mapOf("state" to if (pumps) "3" else "0")),
    )

    private fun session(from: Int, to: Int, wall: Long? = null) = Session(
        version = "test",
        pdos = emptyList(),
        params = Params.all.associate { it.name to it.default },
        patches = emptyList(),
        samples = (from until to).map { sample(it.toDouble()) },
        newestWallMs = wall,
    )

    private fun state(s: Session = session(0, 600)) = PageState(s, ZoneOffset.UTC)

    @Test
    fun liveByDefaultWithTheSliderAtTheRightEnd() {
        val st = state()
        assertNull(st.cursor)
        assertEquals(1f, st.sliderPos, 0f)
        assertEquals(st.tEnd, st.winEnd, 0.0)
        assertEquals(st.n - 1, st.shownIndex)
        assertEquals(st.n, st.visibleEnd)
    }

    @Test
    fun theLiveWindowSlidesWithTheData() {
        val st = state()
        st.update(session(0, 660))
        assertEquals(659.0, st.winEnd, 0.0)
        assertEquals(659.0 - 600.0, st.winStart, 0.0)
        assertNull(st.cursor)
    }

    @Test
    fun theRightEndOfTheSliderIsLive() {
        val st = state()
        st.slideTo(0.5f)
        assertNotNull(st.cursor)
        st.slideTo(1f)
        assertNull(st.cursor)
        st.slideTo(0.9f)
        assertNotNull(st.cursor)
        st.slideTo(0.99f)
        assertNull(st.cursor)
        assertEquals(1f, st.sliderPos, 0f)
    }

    @Test
    fun lookingBackFreezesTheWindowAndDataDoesNotMoveIt() {
        val st = state()
        st.slideTo(0.5f)
        val cursor = st.cursor!!
        val start = st.winStart
        val end = st.winEnd
        assertEquals(end - 300.0, cursor, 2.0)
        st.update(session(0, 700))
        st.update(session(0, 800))
        assertEquals(cursor, st.cursor!!, 0.0)
        assertEquals(start, st.winStart, 0.0)
        assertEquals(end, st.winEnd, 0.0)
        // samples keep arriving behind the frozen edge, but only the window is drawn
        assertEquals(799.0, st.tEnd, 0.0)
        assertEquals(end.toInt() + 1, st.visibleEnd)
        // and the way back is live again, at the newest sample
        st.goLive()
        assertNull(st.cursor)
        assertEquals(799.0, st.winEnd, 0.0)
        assertEquals(st.n - 1, st.shownIndex)
    }

    @Test
    fun theCursorDoesNotJumpToLiveWhenItFallsOffTheLeft() {
        val st = state()
        st.slideTo(0.02f)
        val cursor = st.cursor!!
        // the recording moved on far beyond the window the cursor was in
        st.update(session(1500, 2300))
        assertEquals(cursor, st.cursor!!, 0.0)
    }

    @Test
    fun anEventChipStartsTheLookAndTheSliderDropsIt() {
        val st = state()
        val chip = EventChip(300, 300.0, "退泵", "接近满电")
        st.lookAt(chip)
        assertEquals(300.0, st.cursor!!, 0.0)
        assertEquals(chip, st.lookEvent)
        st.slideTo(0.4f)
        assertNull(st.lookEvent)
        assertTrue(st.cursor != null)
        st.goLive()
        assertNull(st.lookEvent)
    }

    @Test
    fun theEventTimeIsTheWallClockWhenItIsKnown() {
        val wall = Instant.parse("2026-12-04T03:46:00Z").toEpochMilli()
        val st = state(session(0, 600, wall))
        assertEquals("03:46", st.clockText(st.tEnd))
        assertEquals("03:44", st.clockText(st.tEnd - 120))
        assertEquals("−2:00", state().clockText(599.0 - 120))
    }

    @Test
    fun aReleaseLessThanOneStepFromTheStartCommitsNothing() {
        val st = state()
        st.lifted = "entry_vbat_margin_mv"
        st.preview("entry_vbat_margin_mv", 94)
        st.endDrag()
        assertEquals(90, st.raw("entry_vbat_margin_mv"))
        assertNull(st.snack)
        assertNull(st.lifted)
        assertFalse(st.isDragging("entry_vbat_margin_mv"))
        st.preview("entry_vbat_margin_mv", 100)
        st.endDrag()
        assertEquals(100, st.raw("entry_vbat_margin_mv"))
        assertNotNull(st.snack)
    }

    @Test
    fun readingDeviceValuesDoesNotLookLikeAChange() {
        val st = state()
        st.update(session(0, 601))
        assertNull(st.snack)
    }
}
