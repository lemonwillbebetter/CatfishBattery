package com.catfish.battery;

import org.junit.Test;
import static org.junit.Assert.*;

public class PortraitSchematicLayoutTest {
    @Test public void unknownPackAndAllEightMetricsFitOneScreen() {
        var layout=PortraitSchematicLayout.fit(1320,1460,false,0,8);
        assertInside(layout,0,8);
        assertTrue("Pack stays the visual subject",650*layout.pack.scale/760>.85);
        assertTrue("Metric labels remain readable",13*layout.scale>=20);
        assertTrue("Metric readings remain readable",24*layout.scale>=36);
    }

    @Test public void completePackAndBottomCardsSensorsFitReducedBody() {
        for(int sensors:new int[]{12,14,24}) {
            var layout=PortraitSchematicLayout.fit(1320,1300,true,sensors,0);
            assertInside(layout,sensors,0);
            assertTrue(650*layout.pack.scale/760>.55);
            assertTrue(10.5f*layout.scale>=18);
            assertTrue(layout.converter.bottom<layout.height);
            assertTrue(layout.lowVoltage.bottom<layout.height);
        }
    }

    @Test public void electricalReadingsShareTheHeaderWithoutDisplacingThePackOrBottomCards() {
        for(int height:new int[]{1300,1460}) {
            var layout=PortraitSchematicLayout.fit(1320,height,false,0,8);
            assertInside(layout,0,8);
            for(int i=0;i<3;i++) {
                var reading=layout.electrical(i);
                assertTrue("Clear of SOC",reading.left>=260);
                assertTrue("Clear of SOC trend",reading.right<=508);
                assertTrue("Clear of 3D shell",reading.bottom<layout.pack.y(40));
                assertTrue("Readable values",23*layout.scale>=36);
                for(int j=i+1;j<3;j++) {
                    var other=layout.electrical(j);
                    assertTrue("Readings do not overlap",reading.right<=other.left || other.right<=reading.left
                            || reading.bottom<=other.top || other.bottom<=reading.top);
                }
            }
        }
    }

    @Test public void widthAndHeightChooseCameraWithoutDistortingGeometry() {
        var tall=PortraitSchematicLayout.fit(1320,1460,true,14,0);
        var shorter=PortraitSchematicLayout.fit(1320,1200,true,14,0);
        assertTrue(tall.pack.scale>shorter.pack.scale);
        assertEquals(tall.scale,shorter.scale,0); // card text size remains tied to readable width, not whole-scene shrink
        for(var layout:new PortraitSchematicLayout[]{tall,shorter}) {
            for(float x:new float[]{150,430,764}) assertEquals(x,layout.pack.sourceX(layout.pack.x(x)),.001);
            for(float y:new float[]{60,192,392}) assertEquals(y,layout.pack.sourceY(layout.pack.y(y)),.001);
            assertEquals(884,layout.range.sourceX(layout.range.x(884)),.001);
            assertEquals(136,layout.range.sourceY(layout.range.y(136)),.001);
            assertEquals(layout.pack.x(764),layout.route(FlowGeometry.HV)[0],0);
            assertEquals(layout.pack.y(192),layout.route(FlowGeometry.HV)[1],0);
            assertEquals(layout.pack.x(430),layout.route(FlowGeometry.DC)[0],0);
            assertEquals(layout.pack.y(392),layout.route(FlowGeometry.DC)[1],0);
        }
    }

    @Test public void converterWireAvoidsCaptionAtDifferentWindowHeights() {
        for(int h:new int[]{1200,1300,1460}) {
            var layout=PortraitSchematicLayout.fit(1320,h,true,14,0);
            float[] route=layout.route(FlowGeometry.DC);
            for(int i=2;i<route.length;i+=2) for(int step=0;step<=100;step++) {
                float f=step/100f,x=route[i-2]+(route[i]-route[i-2])*f,y=route[i-1]+(route[i+1]-route[i-1])*f;
                assertFalse("DC wire crosses caption",x>=298 && x<=462 && y>=layout.captionY-22 && y<=layout.captionY+14);
            }
        }
    }

    private static void assertInside(PortraitSchematicLayout layout,int sensors,int metrics) {
        for(float[] box:layout.contentBounds(sensors,metrics)) {
            assertTrue(java.util.Arrays.toString(box),box[0]>=0 && box[1]>=0 && box[2]<=760.01 && box[3]<=layout.height+.01);
        }
        for(int r=0;r<4;r++) {
            float[] points=layout.route(r);
            for(int i=0;i<points.length;i+=2) assertTrue(points[i]>=0 && points[i]<=760 && points[i+1]>=0 && points[i+1]<=layout.height);
        }
    }
}
