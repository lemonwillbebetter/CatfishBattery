package com.catfish.battery;

import org.junit.Test;
import static org.junit.Assert.*;

public class PortraitCellsLayoutTest {
    @Test public void allModulesAndFourteenSensorsFitAboveBottomFacts() {
        var layout=new PortraitCellsLayout(1320,1350,1,4,14);
        assertEquals(2,layout.moduleColumns);
        assertEquals(4,layout.modules.length);
        assertEquals(14,layout.sensors.length);
        inside(layout,1320,1350);
        for(float[] box:layout.modules) {
            int columns=WindowLayoutProfile.columns(box[2]-box[0]-24,104,6,10);
            int rows=WindowLayoutProfile.rows(30,columns);
            float tileHeight=(box[3]-box[1]-56-(rows-1)*6)/rows;
            assertTrue("Cell readings need readable tile height",tileHeight>=65);
        }
        for(float[] box:layout.sensors) assertTrue(box[3]-box[1]>=60);
    }

    @Test public void sensorCountAndDensityUseTheActualViewport() {
        inside(new PortraitCellsLayout(1320,1300,1,4,24),1320,1300);
        inside(new PortraitCellsLayout(1080,1500,1.5f,4,12),1080,1500);
        var empty=new PortraitCellsLayout(1320,1460,1,0,0);
        assertEquals(0,empty.contentBounds().length);
        assertTrue(empty.sensorTop+54<1460);
    }

    private static void inside(PortraitCellsLayout layout,int width,int height) {
        for(float[] box:layout.contentBounds()) assertTrue(java.util.Arrays.toString(box),
                box[0]>=0 && box[1]>=0 && box[2]<=width+.01 && box[3]<=height+.01 && box[3]>=box[1]);
    }
}
