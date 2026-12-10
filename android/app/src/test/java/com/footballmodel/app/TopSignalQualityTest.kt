package com.footballmodel.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TopSignalQualityTest {
    @Test fun exposesTheThreeConfiguredPresets() {
        assertEquals(Triple(0.60, 5.0, 0.06), Triple(TopSignalQuality.preset("basic").probability, TopSignalQuality.preset("basic").edgePp, TopSignalQuality.preset("basic").ev))
        assertEquals(Triple(0.65, 7.0, 0.07), Triple(TopSignalQuality.preset("enhanced").probability, TopSignalQuality.preset("enhanced").edgePp, TopSignalQuality.preset("enhanced").ev))
        assertEquals(Triple(0.70, 8.0, 0.08), Triple(TopSignalQuality.preset("strict").probability, TopSignalQuality.preset("strict").edgePp, TopSignalQuality.preset("strict").ev))
    }

    @Test fun basicSignalDoesNotPassEnhancedOrStrict() {
        assertTrue(TopSignalQuality.passes(0.62, 5.5, 0.06, 2.0, "basic"))
        assertFalse(TopSignalQuality.passes(0.62, 5.5, 0.06, 2.0, "enhanced"))
        assertFalse(TopSignalQuality.passes(0.62, 5.5, 0.06, 2.0, "strict"))
    }

    @Test fun enhancedSignalPassesBasicAndEnhancedButNotStrict() {
        assertTrue(TopSignalQuality.passes(0.67, 7.2, 0.075, 2.0, "basic"))
        assertTrue(TopSignalQuality.passes(0.67, 7.2, 0.075, 2.0, "enhanced"))
        assertFalse(TopSignalQuality.passes(0.67, 7.2, 0.075, 2.0, "strict"))
    }

    @Test fun strictSignalPassesEveryPreset() {
        assertTrue(TopSignalQuality.passes(0.72, 8.5, 0.09, 2.0, "basic"))
        assertTrue(TopSignalQuality.passes(0.72, 8.5, 0.09, 2.0, "enhanced"))
        assertTrue(TopSignalQuality.passes(0.72, 8.5, 0.09, 2.0, "strict"))
    }

    @Test fun rejectsOddsBelowMinimumAndInvalidMetrics() {
        assertFalse(TopSignalQuality.passes(0.8, 9.0, 0.1, 1.49, "basic"))
        assertFalse(TopSignalQuality.passes(Double.NaN, 9.0, 0.1, 2.0, "basic"))
        assertFalse(TopSignalQuality.passes(0.8, Double.NaN, 0.1, 2.0, "basic"))
        assertFalse(TopSignalQuality.passes(0.8, 9.0, Double.NaN, 2.0, "basic"))
    }

    @Test fun unknownSettingFallsBackToBasic() {
        assertEquals("basic", TopSignalQuality.selectedKey("unknown"))
        assertTrue(TopSignalQuality.passes(0.62, 5.5, 0.06, 2.0, "unknown"))
    }
}
