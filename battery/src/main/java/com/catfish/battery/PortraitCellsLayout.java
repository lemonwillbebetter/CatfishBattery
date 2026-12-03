package com.catfish.battery;

/** Fits every module and sensor inside the supplied portrait viewport, without scroll content. */
final class PortraitCellsLayout {
    final float[][] modules, sensors;
    final float sensorTop;
    final int moduleColumns, sensorColumns;

    PortraitCellsLayout(int width,int height,float density,int moduleCount,int sensorCount) {
        float gap=12*density;
        moduleColumns=WindowLayoutProfile.columns(width,430*density,gap,2);
        int moduleRows=WindowLayoutProfile.rows(moduleCount,moduleColumns);
        sensorColumns=WindowLayoutProfile.columns(width,130*density,6*density,10);
        int sensorRows=WindowLayoutProfile.rows(sensorCount,sensorColumns);
        float sensorBlock=Math.min(height*.3f,(sensorCount>0?32+sensorRows*72:72)*density);
        float moduleBottom=moduleCount>0?Math.max(0,height-sensorBlock-gap):Math.min(height*.35f,160*density);
        sensorTop=moduleBottom+gap;
        float moduleWidth=(width-gap*(moduleColumns-1))/moduleColumns;
        float moduleHeight=moduleRows>0?(moduleBottom-gap*(moduleRows-1))/moduleRows:0;
        modules=new float[moduleCount][];
        for(int i=0;i<moduleCount;i++) {
            float x=(i%moduleColumns)*(moduleWidth+gap),y=(i/moduleColumns)*(moduleHeight+gap);
            modules[i]=new float[]{x,y,x+moduleWidth,y+moduleHeight};
        }
        sensors=new float[sensorCount][];
        float available=Math.max(0,height-sensorTop-32*density),rowHeight=sensorRows>0?available/sensorRows:0;
        float sensorWidth=(width-6*density*(sensorColumns-1))/sensorColumns;
        for(int i=0;i<sensorCount;i++) {
            float x=(i%sensorColumns)*(sensorWidth+6*density),y=sensorTop+32*density+(i/sensorColumns)*rowHeight;
            sensors[i]=new float[]{x,y,x+sensorWidth,y+Math.max(0,rowHeight-6*density)};
        }
    }

    float[][] contentBounds() {
        float[][] all=new float[modules.length+sensors.length][];
        System.arraycopy(modules,0,all,0,modules.length);System.arraycopy(sensors,0,all,modules.length,sensors.length);
        return all;
    }
}
