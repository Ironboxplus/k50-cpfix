package top.ironbox.cpfix

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class RulesTest {
    // ------------------------------------------------------------ cpfix_policy.h: thermal hysteresis

    @Test
    fun thermalInitialIsRelaxedBelowHi() {
        assertTrue(thermalInitial(temp = 399, hi = 400))
        assertFalse(thermalInitial(temp = 400, hi = 400))
        assertFalse(thermalInitial(temp = 450, hi = 400))
    }

    @Test
    fun thermalNextHysteresis() {
        val hi = 400
        val lo = 380
        // at or above hi: stock thermal, whatever it was
        assertFalse(thermalNext(400, hi, lo, cur = true))
        assertFalse(thermalNext(450, hi, lo, cur = false))
        // at or below lo: relaxed
        assertTrue(thermalNext(380, hi, lo, cur = false))
        assertTrue(thermalNext(300, hi, lo, cur = true))
        // in between: keep
        assertTrue(thermalNext(390, hi, lo, cur = true))
        assertFalse(thermalNext(390, hi, lo, cur = false))
    }

    @Test
    fun theRelaxEdgeIsAtLeastOneDegreeBelowHi() {
        assertEquals(390, bandLo(hi = 400, lo = 395))
        assertEquals(390, bandLo(hi = 400, lo = 400))
        assertEquals(380, bandLo(hi = 400, lo = 380))
        // lo 39.5 against hi 40.0: effective lo is 39.0, so 39.5 does not relax
        assertFalse(thermalNext(395, hi = 400, lo = 395, cur = false))
        assertTrue(thermalNext(390, hi = 400, lo = 395, cur = false))
    }

    private fun temps(vararg dc: Int) = dc.mapIndexed { i, t -> Sample(t = i.toDouble(), tempDc = t) }

    @Test
    fun relaxStatesFollowTheHysteresisOverTheSamples() {
        val rules = Rules(temps(350, 390, 400, 395, 385, 380, 390, 370))
        val relax = rules.relaxStates(override = true, hi = 400, lo = 380)
        // start below hi: relaxed; at 40.0 stock; stays stock until 38.0; relaxed again; stays through 39.0
        assertEquals(listOf(true, true, false, false, false, true, true, true), relax.toList())
        assertEquals(List(8) { false }, rules.relaxStates(override = false, hi = 400, lo = 380).toList())
    }

    @Test
    fun relaxStateStartsStockWhenTheFirstReadingIsHot() {
        val rules = Rules(temps(420, 395, 385, 379))
        val relax = rules.relaxStates(override = true, hi = 400, lo = 380)
        assertEquals(listOf(false, false, false, true), relax.toList())
    }

    @Test
    fun relaxStateSkipsSamplesWithoutTemperature() {
        val s = listOf(Sample(0.0, tempDc = 350), Sample(1.0), Sample(2.0, tempDc = 410), Sample(3.0))
        val relax = Rules(s).relaxStates(true, 400, 380)
        assertEquals(listOf(true, true, false, false), relax.toList())
    }

    @Test
    fun fvTargetIsCeilingOrCycleDropLimited() {
        assertEquals(4340, fvTarget(ceilingMv = 4440, dropMaxMv = 100))
        assertEquals(4440, fvTarget(ceilingMv = 4440, dropMaxMv = 0))
        assertEquals(4390, fvTarget(ceilingMv = 4440, dropMaxMv = 50))
        assertEquals(4300, fvTarget(ceilingMv = 4300, dropMaxMv = 0))
    }

    // ------------------------------------------------------------ vendor taper exit

    private fun run(vbat: List<Int?>, pumpsOffAfter: Boolean = true): Rules {
        val samples = vbat.mapIndexed { i, v ->
            Sample(t = i.toDouble(), vbatMv = v, status = mapOf(Status.STARTUP to mapOf("state" to "3")))
        }.toMutableList()
        if (pumpsOffAfter) samples += Sample(t = vbat.size.toDouble(), vbatMv = 4439, status = mapOf(Status.STARTUP to mapOf("state" to "4")))
        return Rules(samples)
    }

    @Test
    fun taperEndsAtTheFourthConsecutiveCheckNearFv() {
        // threshold fv - 5 = 4435: one check low in between resets the count
        val rules = run(listOf(4300, 4300, 4436, 4436, 4436, 4300, 4436, 4436, 4436, 4436, 4436))
        assertEquals(9.0, rules.taperExit(4440)!!, 1e-9)
        assertEquals(11.0, rules.recordedExitT!!, 1e-9)
    }

    @Test
    fun taperNeverEndsWhenTheCheckIsMissedEveryFourth() {
        val rules = run(listOf(4436, 4436, 4436, 4300, 4436, 4436, 4436, 4300))
        assertNull(rules.taperExit(4440))
    }

    @Test
    fun aLowerVoltageLimitEndsTheTaperEarlier() {
        val rules = run(listOf(4300, 4330, 4336, 4337, 4338, 4339, 4340, 4400))
        assertEquals(5.0, rules.taperExit(4340)!!, 1e-9)
        assertNull(rules.taperExit(4440))
    }

    @Test
    fun unknownVoltageDoesNotCount() {
        val rules = run(listOf(4436, 4436, null, 4436, 4436))
        // the unknown check looks back to the previous reading, so the count goes on
        assertEquals(3.0, rules.taperExit(4440)!!, 1e-9)
    }

    @Test
    fun thePumpRunIsTheLatestOne() {
        val states = listOf("3", "3", "4", "3", "3", "3", "4")
        val samples = states.mapIndexed { i, st ->
            Sample(t = i.toDouble(), vbatMv = 4436, status = mapOf(Status.STARTUP to mapOf("state" to st)))
        }
        val r = Rules(samples)
        assertEquals(3, r.tuneStart)
        assertEquals(6, r.recordedExitIdx)
        // the first run is too short to say anything about; the second ends after 4 checks at t=6
        assertEquals(6.0, r.taperExit(4440)!!, 1e-9)
    }

    @Test
    fun aCapUnderThe2500FloorHoldsThePumpsAtOnce() {
        val rules = run(listOf(4300, 4300, 4300))
        assertEquals(0.0, rules.predictedExit(capMa = 2000, fv = 4340)!!, 1e-9)
        assertNull(rules.predictedExit(capMa = 0, fv = 4440))
        assertNull(rules.predictedExit(capMa = 3000, fv = 4440))
    }

    // ------------------------------------------------------------ the recorded session

    private val recording: Session by lazy {
        // working directory of the app unit tests is app/ (build.gradle.kts)
        SessionJson.parse(File("../design/data/session_20261204.json").readText(Charsets.UTF_8))
    }

    @Test
    fun theRecordedTaperEndsAbout43Seconds() {
        val rules = Rules(recording.samples)
        val rec = rules.recordedExitT
        assertNotNull(rec)
        assertEquals(42.9, rec!!, 1.0)
        val params = recording.params
        val fv = fvTarget(params.getValue("fv_ceiling_mv"), params.getValue("fv_drop_max_mv"))
        val pred = rules.taperExit(fv)
        assertNotNull(pred)
        assertEquals(43.0, pred!!, 1.5)
        assertFalse(rules.exitChanged(pred))
    }

    @Test
    fun theRecordingThroughTheModelHasDecodedPdosAndPatches() {
        assertEquals(5, recording.pdos.size)
        assertTrue(recording.pdos.any { it is Pdo.Pps })
        assertTrue(recording.patches.isNotEmpty())
        assertTrue(recording.patches.all { it.ok() })
        assertTrue(recording.moduleLoaded)
        assertEquals(0.0, recording.samples.first().t, 1e-9)
    }
}
