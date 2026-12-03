package com.catfish.battery;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.After;
import org.junit.Test;

/** Verifies virtual-DPI calculation and post-inset refinement across E245, 2023/2026 Lynk 08 and other head units. */
public class DisplayScaleTest {
    @After public void clearCache() { DisplayScale.clearCacheForTest(); }

    @Test public void baselineCarsStayExact160Dpi() {
        // Galaxy E5 (E245) & 2023 Lynk 08 (DX11): 2560x1600 @ 160 dpi, status bar 96 px + climate dock 160 px
        DisplayScale.Snapshot e245 = DisplayScale.resolve(2560, 1600, 0, 96, 0, 160, 2560, 1440, 160);
        assertEquals(2560, e245.usableW);
        assertEquals(1344, e245.usableH);
        assertEquals(160, e245.targetDpi);
        assertFalse(DisplayScale.refineFromInsets(e245, 2560, 1600, 0, 96, 0, 160));
    }

    @Test public void dx11A1Normalizes256DpiToExact160Dpi() {
        // 2026 Lynk 08 (DX11-A1): same 2560x1600 physical screen and 96/160 bars, but shipped at 256 dpi (1.6x)
        DisplayScale.Snapshot a1 = DisplayScale.resolve(2560, 1600, 0, 96, 0, 160, 2560, 1440, 256);
        assertEquals(2560, a1.usableW);
        assertEquals(1344, a1.usableH);
        assertEquals(256, a1.systemDpi);
        assertEquals(160, a1.targetDpi);
        // Even if insets are initially 0 during attachBaseContext, DisplayMetrics fallback (2560x1440) still yields 160 dpi
        DisplayScale.Snapshot preAttach = DisplayScale.resolve(2560, 1600, 0, 0, 0, 0, 2560, 1440, 256);
        assertEquals(160, preAttach.targetDpi);
        assertFalse(DisplayScale.refineFromInsets(preAttach, 2560, 1600, 0, 96, 0, 160));
    }

    @Test public void smallerAndWiderScreensScaleByTighterAxis() {
        // 1920x1200 with 72 px top + 120 px bottom -> 1920x1008 (exact 0.75x of 2560x1344 -> 120 dpi)
        assertEquals(120, DisplayScale.targetDensityDpi(1920, 1008));
        // 1920x1080 with 72 px top + 108 px bottom -> 1920x900 (height-bound: 900/1344 = 0.6696 -> 107 dpi)
        assertEquals(107, DisplayScale.targetDensityDpi(1920, 900));
        // 2880x1620 with 96 px top + 160 px bottom -> 2880x1364 (height-bound: 1364/1344 = 1.0149 -> 162 dpi)
        assertEquals(162, DisplayScale.targetDensityDpi(2880, 1364));
        // Ultra-wide 2560x1080 with 60 px top + 120 px bottom -> 2560x900 -> 107 dpi (keeps full height unclipped)
        assertEquals(107, DisplayScale.targetDensityDpi(2560, 900));
    }

    @Test public void refineFromInsetsRequestsRecreateOnlyWhenTargetShiftsMaterially() {
        // Pre-attach 1920x1080 saw zero insets + fallback 1920x1008 -> 120 dpi; real insets reveal 1920x900 -> 107 dpi
        DisplayScale.Snapshot pre = DisplayScale.resolve(1920, 1080, 0, 0, 0, 0, 1920, 1008, 240);
        assertEquals(120, pre.targetDpi);
        assertTrue(DisplayScale.refineFromInsets(pre, 1920, 1080, 0, 72, 0, 108));
        // After recreate with cached insets, targetDpi is already 107 -> no second recreate
        DisplayScale.Snapshot post = DisplayScale.resolve(1920, 1080, 0, 72, 0, 108, 1920, 1008, 240);
        assertEquals(107, post.targetDpi);
        assertFalse(DisplayScale.refineFromInsets(post, 1920, 1080, 0, 72, 0, 108));
    }

    @Test public void invalidDimensionsClampSafely() {
        assertEquals(DisplayScale.BASE_DPI, DisplayScale.targetDensityDpi(0, 1344));
        assertEquals(DisplayScale.BASE_DPI, DisplayScale.targetDensityDpi(2560, -1));
        assertEquals(DisplayScale.MIN_DPI, DisplayScale.targetDensityDpi(640, 360));
        assertEquals(DisplayScale.MAX_DPI, DisplayScale.targetDensityDpi(20000, 12000));
    }

    @Test public void android9FullContentCorrectionSurvivesReopening() {
        // Android 9 DisplayMetrics excludes the dock while the OEM gives this Activity the full window.
        // A real zero-inset measurement must not fall back to the smaller pre-attach DisplayMetrics again.
        DisplayScale.Snapshot first = DisplayScale.resolveMeasured(1920, 1080, 0, 0, 0, 0, 1920, 968, 160);
        assertEquals(115, first.targetDpi);
        assertTrue(DisplayScale.refineFromContent(first, 1920, 1080));
        for (int opening = 2; opening <= 5; opening++) {
            DisplayScale.Snapshot reopened = DisplayScale.resolveMeasured(1920, 1080, 0, 0, 0, 0, 1920, 968, 160);
            assertEquals("Opening " + opening + " must use the measured content", 120, reopened.targetDpi);
            assertFalse("A stable window must stop recreating", DisplayScale.refineFromContent(reopened, 1920, 1080));
        }
    }

    @Test public void reportedNonzeroInsetsCannotDiscardContentCorrection() {
        // Some newer OEMs expose only part of their reserved bars through WindowMetrics.
        DisplayScale.Snapshot first = DisplayScale.resolveMeasured(1920, 1080, 0, 0, 0, 80, 1920, 1000, 240);
        assertTrue(DisplayScale.refineFromContent(first, 1920, 896));
        DisplayScale.Snapshot recreated = DisplayScale.resolveMeasured(1920, 1080, 0, 0, 0, 80, 1920, 1000, 240);
        assertEquals(107, recreated.targetDpi);
        assertFalse(DisplayScale.refineFromContent(recreated, 1920, 896));
    }

    @Test public void changedWindowOrSystemDensityInvalidatesContentCorrection() {
        DisplayScale.Snapshot first = DisplayScale.resolveMeasured(1920, 1080, 0, 0, 0, 0, 1920, 968, 160);
        assertTrue(DisplayScale.refineFromContent(first, 1920, 1080));
        // Same physical display, different usable area: do not carry a fullscreen correction into a docked window.
        DisplayScale.Snapshot docked = DisplayScale.resolveMeasured(1920, 1080, 0, 0, 0, 0, 1920, 896, 160);
        assertEquals(896, docked.usableH);
        assertEquals(107, docked.targetDpi);
        assertTrue(DisplayScale.refineFromContent(docked, 1920, 968));
        DisplayScale.Snapshot density = DisplayScale.resolveMeasured(1920, 1080, 0, 0, 0, 0, 1920, 896, 240);
        assertEquals(896, density.usableH);
        assertTrue(DisplayScale.refineFromContent(density, 1920, 1080));
        DisplayScale.Snapshot resized = DisplayScale.resolveMeasured(1280, 1080, 0, 0, 0, 0, 1280, 896, 240);
        assertEquals(1280, resized.usableW);
        assertEquals(896, resized.usableH);
        assertEquals(80, resized.targetDpi);
    }

    @Test public void configurationJitterDoesNotRecreateAnUnchangedScale() {
        DisplayScale.Snapshot first = DisplayScale.resolve(2560, 1600, 0, 96, 0, 160, 2560, 1440, 256);
        DisplayScale.Snapshot bars = DisplayScale.resolve(2560, 1600, 0, 0, 0, 160, 2560, 1440, 256);
        assertFalse(first.needsRecreation(bars));
        DisplayScale.Snapshot rounding = DisplayScale.resolve(2560, 1600, 0, 96, 0, 170, 2560, 1430, 256);
        assertFalse(first.needsRecreation(rounding));
        DisplayScale.Snapshot smaller = DisplayScale.resolve(1920, 1080, 0, 72, 0, 112, 1920, 968, 160);
        assertTrue(first.needsRecreation(smaller));
    }

    @Test public void invalidLayoutDoesNotPoisonTheLastMeasuredContent() {
        DisplayScale.Snapshot first = DisplayScale.resolveMeasured(1920, 1080, 0, 0, 0, 0, 1920, 968, 160);
        assertTrue(DisplayScale.refineFromContent(first, 1920, 896));
        assertFalse(DisplayScale.refineFromContent(first, 0, 896));
        assertFalse(DisplayScale.refineFromContent(first, 1920, 1081));
        assertEquals(107, DisplayScale.resolveMeasured(1920, 1080, 0, 0, 0, 0, 1920, 968, 160).targetDpi);
    }

    @Test public void android9ContentRefinesConsumedOemInsets() {
        // P145 reports 1920x968 before attach, but the actual area excludes another 72 px status bar.
        DisplayScale.Snapshot before = DisplayScale.resolve(1920, 1080, 0, 0, 0, 0, 1920, 968, 160);
        assertTrue(DisplayScale.refineFromContent(before, 1920, 896));
        DisplayScale.Snapshot after = DisplayScale.resolve(1920, 1080, 0, 72, 0, 112, 1920, 968, 160);
        assertEquals(107, after.targetDpi);
        assertFalse(DisplayScale.refineFromContent(after, 1920, 896));
        assertFalse(DisplayScale.refineFromContent(after, 0, 896));
    }
    @Test public void portraitContentCorrectionKeepsSystemDensityAndStopsRecreating() {
        DisplayScale.Snapshot first = DisplayScale.resolveMeasured(1440, 1920, 0, 0, 0, 0, 1440, 1784, 160);
        assertEquals(160, first.targetDpi);
        assertFalse(DisplayScale.refineFromContent(first, 1440, 1696));
        DisplayScale.Snapshot reopened = DisplayScale.resolveMeasured(1440, 1920, 0, 0, 0, 0, 1440, 1784, 160);
        assertEquals(1696, reopened.usableH);
        assertEquals(160, reopened.targetDpi);
        assertFalse(DisplayScale.refineFromContent(reopened, 1440, 1696));
    }

    @Test public void sameDensityStillRecreatesWhenLayoutFamilyChanges() {
        DisplayScale.Snapshot portrait = DisplayScale.resolve(1440, 1920, 0, 88, 0, 136, 1440, 1784, 160);
        DisplayScale.Snapshot landscape = DisplayScale.resolve(2560, 1600, 0, 96, 0, 160, 2560, 1440, 160);
        assertEquals(portrait.targetDpi, landscape.targetDpi);
        assertTrue(portrait.needsRecreation(landscape));
    }

}
