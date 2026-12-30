package org.cmotb.capture.modality

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** AUTO switching plan presets, validation rules and timeline (data-format §7). */
class AutoSwitchPlanTest {

    @Test
    fun fixedPresetsHaveDocumentedSequences() {
        assertEquals(listOf(Modality.RGB, Modality.NIR), AutoPlanner.fixedSequence(AutoPreset.A))
        assertEquals(listOf(Modality.NIR, Modality.RGB), AutoPlanner.fixedSequence(AutoPreset.B))
        assertEquals(listOf(Modality.RGB, Modality.NIR, Modality.RGB), AutoPlanner.fixedSequence(AutoPreset.C))
        assertEquals(listOf(Modality.NIR, Modality.RGB, Modality.NIR), AutoPlanner.fixedSequence(AutoPreset.D))
        assertNull(AutoPlanner.fixedSequence(AutoPreset.E))
    }

    @Test
    fun everyPresetDefaultIsValid() {
        for (preset in AutoPreset.entries) {
            val cfg = AutoPlanner.defaultsFor(preset)
            val v = AutoPlanner.validate(cfg)
            assertTrue("preset $preset invalid: ${v.errors}", v.valid)
            assertTrue(v.errors.isEmpty())
            assertNotNull("preset $preset plan null", AutoPlanner.buildPlan(cfg))
            assertTrue("preset $preset total out of 30..120", v.computedTotalS in 30..120)
            assertEquals("preset $preset switch_count", v.sequence.size - 1, v.switchCount)
        }
    }

    @Test
    fun defaultConfigsMatchExpectedDwellsAndSwitchCounts() {
        assertEquals(30, AutoPlanner.defaultsFor(AutoPreset.A).dwellS)
        assertEquals(60, AutoPlanner.defaultsFor(AutoPreset.A).totalS)
        assertEquals(1, AutoPlanner.defaultsFor(AutoPreset.A).switchCount)
        assertEquals(20, AutoPlanner.defaultsFor(AutoPreset.C).dwellS)
        assertEquals(60, AutoPlanner.defaultsFor(AutoPreset.C).totalS)
        assertEquals(2, AutoPlanner.defaultsFor(AutoPreset.C).switchCount)
        assertEquals(10, AutoPlanner.defaultsFor(AutoPreset.E).dwellS)
        assertEquals(60, AutoPlanner.defaultsFor(AutoPreset.E).totalS)
        assertEquals(5, AutoPlanner.defaultsFor(AutoPreset.E).switchCount)
    }

    @Test
    fun presetEUsesInitialModalityAndAlternates() {
        val fromNir = AutoPlanner.sequenceFor(
            AutoPlanConfig(AutoPreset.E, Modality.NIR, dwellS = 10, totalS = 60, switchCount = 5),
        )
        assertEquals(
            listOf(Modality.NIR, Modality.RGB, Modality.NIR, Modality.RGB, Modality.NIR, Modality.RGB),
            fromNir,
        )
        val fromRgb = AutoPlanner.sequenceFor(
            AutoPlanConfig(AutoPreset.E, Modality.RGB, dwellS = 10, totalS = 60, switchCount = 3),
        )
        assertEquals(listOf(Modality.RGB, Modality.NIR, Modality.RGB, Modality.NIR), fromRgb)
    }

    @Test
    fun presetEAutoInitialFallsBackToRgb() {
        val seq = AutoPlanner.sequenceFor(
            AutoPlanConfig(AutoPreset.E, Modality.AUTO, dwellS = 10, totalS = 60, switchCount = 1),
        )
        assertEquals(listOf(Modality.RGB, Modality.NIR), seq)
    }

    @Test
    fun presetEOutOfRangeSwitchCountIsRejected() {
        val zero = AutoPlanConfig(AutoPreset.E, Modality.RGB, dwellS = 30, totalS = 60, switchCount = 0)
        val v0 = AutoPlanner.validate(zero)
        assertFalse(v0.valid)
        assertTrue(v0.errors.any { it.contains("切换次数") })
        assertNull(AutoPlanner.buildPlan(zero))

        val tooMany = AutoPlanConfig(AutoPreset.E, Modality.RGB, dwellS = 10, totalS = 100, switchCount = 9)
        val v9 = AutoPlanner.validate(tooMany)
        assertFalse(v9.valid)
        assertTrue(v9.errors.any { it.contains("切换次数") })
    }

    @Test
    fun presetEBoundarySwitchCountsEightIsValid() {
        val cfg = AutoPlanConfig(AutoPreset.E, Modality.RGB, dwellS = 10, totalS = 90, switchCount = 8)
        val v = AutoPlanner.validate(cfg)
        assertTrue(v.errors.toString(), v.valid)
        assertEquals(9, v.sequence.size)
        assertEquals(8, v.switchCount)
        assertEquals(90, v.computedTotalS)
    }

    @Test
    fun totalDurationMustBeWithin30To120Seconds() {
        val below = AutoPlanner.validate(AutoPlanConfig(AutoPreset.A, Modality.RGB, dwellS = 14, totalS = 28, switchCount = 1))
        assertFalse(below.valid)
        assertTrue(below.errors.any { it.contains("30–120") })
        val above = AutoPlanner.validate(AutoPlanConfig(AutoPreset.A, Modality.RGB, dwellS = 61, totalS = 122, switchCount = 1))
        assertFalse(above.valid)
        assertTrue(above.errors.any { it.contains("30–120") })

        assertTrue(AutoPlanner.validate(AutoPlanConfig(AutoPreset.A, Modality.RGB, dwellS = 15, totalS = 30, switchCount = 1)).valid)
        assertTrue(AutoPlanner.validate(AutoPlanConfig(AutoPreset.A, Modality.RGB, dwellS = 60, totalS = 120, switchCount = 1)).valid)
    }

    @Test
    fun dwellMustBeAtLeastFiveSeconds() {
        val cfg = AutoPlanConfig(AutoPreset.C, Modality.RGB, dwellS = 4, totalS = 12, switchCount = 2)
        val v = AutoPlanner.validate(cfg)
        assertFalse(v.valid)
        assertTrue(v.errors.any { it.contains("最小") || it.contains("5") })
    }

    @Test
    fun dwellTimesSegmentsMustEqualTotal() {
        val cfg = AutoPlanConfig(AutoPreset.C, Modality.RGB, dwellS = 20, totalS = 70, switchCount = 2)
        val v = AutoPlanner.validate(cfg)
        assertFalse(v.valid)
        assertTrue(v.errors.any { it.contains("不一致") })
        assertEquals(60, v.computedTotalS)
        assertNull(AutoPlanner.buildPlan(cfg))
    }

    @Test
    fun buildPlanSerializesContractFields() {
        val plan = AutoPlanner.buildPlan(AutoPlanner.defaultsFor(AutoPreset.C))!!
        assertEquals("C", plan.preset)
        assertEquals(listOf("RGB", "NIR", "RGB"), plan.sequence)
        assertEquals("RGB", plan.initialModality)
        assertEquals(20, plan.modalityDurationS)
        assertEquals(60, plan.totalDurationS)
        assertEquals(2, plan.switchCount)
        assertEquals(20, plan.dwellS)
        assertEquals(5, plan.minCommandIntervalS)
    }

    @Test
    fun planTimelineCoversWholeDurationWithoutOverlap() {
        val plan = AutoPlanner.buildPlan(AutoPlanner.defaultsFor(AutoPreset.C))!!
        val timeline = plan.timeline()
        assertEquals(3, timeline.size)
        assertEquals(PlanSegment(0, Modality.RGB, 0, 20), timeline[0])
        assertEquals(PlanSegment(1, Modality.NIR, 20, 40), timeline[1])
        assertEquals(PlanSegment(2, Modality.RGB, 40, 60), timeline[2])
        assertEquals(plan.totalDurationS, timeline.last().endS)
        for (i in 1 until timeline.size) assertEquals(timeline[i - 1].endS, timeline[i].startS)
    }

    @Test
    fun fitTotalReturnsValidMultipleOfSegmentsInsideBounds() {
        assertEquals(60, AutoPlanner.fitTotal(60, 3))
        assertEquals(60, AutoPlanner.fitTotal(59, 3))
        assertEquals(30, AutoPlanner.fitTotal(30, 3))
        assertEquals(30, AutoPlanner.fitTotal(31, 3))
        assertEquals(120, AutoPlanner.fitTotal(120, 2))
        assertEquals(119, AutoPlanner.fitTotal(120, 7))
        assertEquals(63, AutoPlanner.fitTotal(60, 7))
        // Every fitted value must yield a valid plan for preset E.
        for (switches in 1..8) {
            val n = switches + 1
            val total = AutoPlanner.fitTotal(60, n)
            assertEquals("segments=$n", 0, total % n)
            assertTrue(total in 30..120)
            val cfg = AutoPlanner.refitForSequence(
                AutoPlanConfig(AutoPreset.E, Modality.RGB, dwellS = 10, totalS = 60, switchCount = switches),
            )
            val v = AutoPlanner.validate(cfg)
            assertTrue("switches=$switches -> $cfg : ${v.errors}", v.valid)
        }
    }

    @Test
    fun choosePresetResetsDwellAndKeepsInitialOnlyForCustom() {
        val previous = AutoPlanConfig(AutoPreset.C, Modality.NIR, dwellS = 25, totalS = 75, switchCount = 2)
        val toA = AutoPlanner.choosePreset(previous, AutoPreset.A)
        assertEquals(AutoPreset.A, toA.preset)
        assertEquals(30, toA.dwellS)
        assertEquals(60, toA.totalS)
        assertEquals(Modality.RGB, toA.initialModality)

        val toE = AutoPlanner.choosePreset(previous, AutoPreset.E)
        assertEquals(AutoPreset.E, toE.preset)
        assertEquals(Modality.NIR, toE.initialModality)
        assertEquals(5, toE.switchCount)

        val toC = AutoPlanner.choosePreset(previous, AutoPreset.C)
        assertEquals(Modality.RGB, toC.initialModality)
    }

    @Test
    fun withDwellKeepsTotalConsistent() {
        val c = AutoPlanner.defaultsFor(AutoPreset.C)
        val edited = AutoPlanner.withDwell(c, 25)
        assertEquals(25, edited.dwellS)
        assertEquals(75, edited.totalS)
        assertTrue(AutoPlanner.validate(edited).valid)
    }

    @Test
    fun refitForSequenceProducesConsistentTotalAndDwell() {
        val cfg = AutoPlanConfig(AutoPreset.E, Modality.NIR, dwellS = 10, totalS = 60, switchCount = 3)
        val refit = AutoPlanner.refitForSequence(cfg)
        assertEquals(4, AutoPlanner.validate(refit).sequence.size)
        assertEquals(60, refit.totalS)
        assertEquals(15, refit.dwellS)
        assertEquals(60, refit.dwellS * 4)
        assertTrue(AutoPlanner.validate(refit).valid)
    }

    @Test
    fun presetLookupAndModalityLabelsAreCaseInsensitive() {
        assertEquals(AutoPreset.A, AutoPreset.fromId("a"))
        assertEquals(AutoPreset.C, AutoPreset.fromId(null))
        assertEquals(AutoPreset.C, AutoPreset.fromId("unknown"))
        assertEquals(Modality.NIR, Modality.fromLabel("nir"))
        assertEquals(Modality.RGB, Modality.fromLabel(" RGB "))
        assertNull(Modality.fromLabel("thermal"))
    }

    @Test
    fun minCommandIntervalAndDwellLowerBoundAgreeAtFiveSeconds() {
        assertEquals(5, AutoSwitchPlan.MIN_COMMAND_INTERVAL_S)
        assertEquals(5, AutoPlanner.MIN_DWELL_S)
        val boundary = AutoPlanner.validate(AutoPlanConfig(AutoPreset.C, Modality.RGB, dwellS = 5, totalS = 15, switchCount = 2))
        // 15 s total is below the 30 s floor even though dwell == 5 is allowed.
        assertFalse(boundary.valid)
        assertTrue(boundary.errors.any { it.contains("30–120") })
        assertTrue(AutoPlanner.validate(AutoPlanConfig(AutoPreset.C, Modality.RGB, dwellS = 10, totalS = 30, switchCount = 2)).valid)
    }
}
