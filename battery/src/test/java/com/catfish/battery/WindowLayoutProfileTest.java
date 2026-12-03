package com.catfish.battery;

import org.junit.Test;
import static org.junit.Assert.*;

public class WindowLayoutProfileTest {
    @Test public void tallMdpiCarUsesPortraitEvenThoughItIsWiderThanTabletBreakpoints() {
        DisplayScale.Snapshot g733 = DisplayScale.resolve(1440, 1920, 0, 88, 0, 136, 1440, 1832, 160);
        assertEquals(1440, g733.usableW);
        assertEquals(1696, g733.usableH);
        assertTrue(WindowLayoutProfile.compact(g733.usableW, g733.usableH));
        assertEquals(160, g733.targetDpi);
        assertFalse(DisplayScale.refineFromInsets(g733, 1440, 1920, 0, 88, 0, 136));
    }

    @Test public void existingLandscapeDensityAndGeometryStayUnchanged() {
        assertFalse(WindowLayoutProfile.compact(2560, 1344));
        assertEquals(160, WindowLayoutProfile.densityDpi(2560, 1344, 256));
        assertEquals(107, WindowLayoutProfile.densityDpi(1920, 896, 160));
        assertEquals(107, WindowLayoutProfile.densityDpi(2560, 900, 240));
    }

    @Test public void aCompactWindowCanUseItsSystemDensityWithoutPretendingToBeWide() {
        assertEquals(240, WindowLayoutProfile.densityDpi(1080, 1700, 240));
        assertFalse(WindowLayoutProfile.compact(0, 1700));
        assertFalse(WindowLayoutProfile.compact(900, 0));
        assertEquals(160, WindowLayoutProfile.densityDpi(1440, 1696, 0));
    }

    @Test public void tileRowsPreserveEveryItemAtDifferentWidths() {
        int wide = WindowLayoutProfile.columns(1300, 104, 8, 10);
        int narrow = WindowLayoutProfile.columns(400, 104, 8, 10);
        assertEquals(10, wide);
        assertEquals(3, narrow);
        assertEquals(3, WindowLayoutProfile.rows(30, wide));
        assertEquals(12, WindowLayoutProfile.rows(34, narrow));
        assertEquals(0, WindowLayoutProfile.rows(0, narrow));
        assertEquals(1, WindowLayoutProfile.columns(50, 104, 8, 10));
    }

    @Test public void legacySchematicSharesTheSameDrawingAndHitTestTransform() {
        for (int width : new int[] { 400, 900, 1320, 1440 }) {
            int height = WindowLayoutProfile.schematicHeight(width);
            SchematicGeometry.Fit fit = SchematicGeometry.fit(width, height);
            assertEquals(764, fit.designX(fit.x(764)), .001f);
            assertEquals(192, fit.designY(fit.y(192)), .001f);
            assertTrue(fit.x(SchematicGeometry.LEFT) >= -.01f);
            assertTrue(fit.x(SchematicGeometry.LEFT + SchematicGeometry.WIDTH) <= width + .01f);
            for (int route = 0; route < 4; route++) {
                String key = new String[] { "hv", "dc", "lv", "chg" }[route];
                assertArrayEquals(SchematicGeometry.flowPath(key, fit.sideOutset(), fit.verticalOutset()),
                        FlowGeometry.points(route, fit), 0);
            }
        }
    }
}
