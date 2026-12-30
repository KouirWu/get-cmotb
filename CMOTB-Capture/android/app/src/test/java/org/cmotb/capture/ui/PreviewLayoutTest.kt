package org.cmotb.capture.ui

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Regression coverage for the real-device layout fixes (realme RMX3560, Android 14):
 * - portrait 360dp wide must use the single scroll column (two-row status strip, single-line chips);
 * - rotated landscape is only ~236dp tall after system bars + bottom tabs, so it must take the
 *   LANDSCAPE_SHORT path (video weight + modality strip moved to the right column);
 * - MuMu 1280x720 (853x480dp screen) is "tall landscape" and must keep the original layout path.
 * These are pure dp decisions; the actual Compose rendering is not covered by JVM tests.
 */
class PreviewLayoutTest {

    @Test
    fun realmePortraitUsesSingleColumn() {
        assertEquals(PreviewLayoutMode.PORTRAIT, previewLayoutMode(360f, 700f))
    }

    @Test
    fun narrowPortraitPhoneWithLargeFontUsesSingleColumn() {
        assertEquals(PreviewLayoutMode.PORTRAIT, previewLayoutMode(320f, 640f))
    }

    @Test
    fun realmeRotatedLandscapeIsShortLandscape() {
        // 2412x1080 px @480dpi = 804x360dp screen; ~236dp after status bar, gesture bar and tabs.
        assertEquals(PreviewLayoutMode.LANDSCAPE_SHORT, previewLayoutMode(804f, 236f))
    }

    @Test
    fun muMuLandscapeStaysOnTallLandscapePath() {
        // 1280x720 px @240dpi = 853x480dp screen; ~376dp after system bars and tabs.
        assertEquals(PreviewLayoutMode.LANDSCAPE, previewLayoutMode(853f, 376f))
    }

    @Test
    fun tabletLandscapeIsTallLandscape() {
        assertEquals(PreviewLayoutMode.LANDSCAPE, previewLayoutMode(1280f, 720f))
    }

    @Test
    fun shortLandscapeThresholdIsInclusiveAt340dp() {
        assertEquals(PreviewLayoutMode.LANDSCAPE, previewLayoutMode(800f, 340f))
        assertEquals(PreviewLayoutMode.LANDSCAPE_SHORT, previewLayoutMode(800f, 339.9f))
    }

    @Test
    fun narrowLandscapeBelow640dpFallsBackToSingleColumn() {
        // A small split-screen window is not wide enough for two columns.
        assertEquals(PreviewLayoutMode.PORTRAIT, previewLayoutMode(600f, 300f))
    }

    @Test
    fun squareWindowUsesSingleColumn() {
        assertEquals(PreviewLayoutMode.PORTRAIT, previewLayoutMode(600f, 600f))
    }
}
