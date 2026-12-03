package com.catfish.battery;

/** One-screen portrait viewport. Text/cards keep their width scale; the original pack camera takes remaining height. */
final class PortraitSchematicLayout {
    static final float WIDTH = 760;
    final float scale, height, packBottom, captionY, cardsTop, sensorTop, metricRow = 56;
    final int sensorColumns, sensorRows, metricRows;
    final boolean verified;
    final Transform pack, range;
    final Box loads, converter, lowVoltage;

    static final class Transform {
        final float scale, x, y;
        Transform(float scale, float x, float y) { this.scale = scale; this.x = x; this.y = y; }
        float x(float source) { return x + source * scale; }
        float y(float source) { return y + source * scale; }
        float sourceX(float output) { return (output - x) / scale; }
        float sourceY(float output) { return (output - y) / scale; }
    }

    static final class Box {
        final float left, top, right, bottom;
        Box(float left,float top,float right,float bottom) { this.left=left;this.top=top;this.right=right;this.bottom=bottom; }
        float[] coordinates() { return new float[]{left,top,right,bottom}; }
    }

    private PortraitSchematicLayout(int width, int pixelsHigh, boolean verified, int sensors, int metrics) {
        this.verified=verified;
        scale=Math.max(1,width)/WIDTH;
        height=Math.max(1,pixelsHigh)/scale;
        sensorColumns=Math.max(1,Math.min(14,sensors));
        sensorRows=WindowLayoutProfile.rows(sensors,sensorColumns);
        metricRows=Math.max(1,WindowLayoutProfile.rows(metrics,2));
        float sensorHeight=sensors>0 ? 18+sensorRows*42 : 0;
        float footer=verified ? 204+(sensors>0?8+sensorHeight:0) : metricRows*metricRow;
        float captionHeight=verified ? 28 : 49;
        float packRoom=Math.max(40,height-116-captionHeight-footer-12);
        float camera=Math.min(1.1f,packRoom/410f);
        pack=new Transform(camera,(WIDTH-650*camera)/2-140*camera,116-40*camera);
        packBottom=pack.y(450);
        captionY=packBottom+20;
        cardsTop=packBottom+captionHeight;
        range=slot(884,8,394,18,cardsTop,350);
        loads=new Box(392,cardsTop,742,cardsTop+118);
        converter=new Box(18,cardsTop+126,368,cardsTop+204);
        lowVoltage=new Box(392,cardsTop+126,742,cardsTop+204);
        sensorTop=cardsTop+212;
    }

    static PortraitSchematicLayout fit(int width,int height,boolean verified,int sensors,int metrics) {
        return new PortraitSchematicLayout(width,height,verified,sensors,metrics);
    }

    private static Transform slot(float left,float top,float width,float x,float y,float targetWidth) {
        float scale=targetWidth/width;
        return new Transform(scale,x-left*scale,y-top*scale);
    }

    Box metric(int index) {
        float x=18+(index%2)*374,y=cardsTop+(index/2)*metricRow;
        return new Box(x,y,x+350,y+50);
    }

    /** The basic pack's electrical readings occupy the existing header, leaving the pack and bottom cards intact. */
    Box electrical(int index) {
        return switch(index) {
            case 0 -> new Box(266,12,380,65);
            case 1 -> new Box(392,12,508,65);
            case 2 -> new Box(266,72,508,113);
            default -> throw new IllegalArgumentException("Unknown electrical reading " + index);
        };
    }

    Box sensor(int index) {
        float gap=5,width=(724-gap*(sensorColumns-1))/sensorColumns;
        float x=18+(index%sensorColumns)*(width+gap),y=sensorTop+18+(index/sensorColumns)*42;
        return new Box(x,y,x+width,y+36);
    }

    /** Both drawing and animation use these endpoints; original pack ports are unchanged. */
    float[] route(int route) {
        float px=pack.x(430),py=pack.y(392),turn=Math.min(260,px-48);
        return switch(route) {
            case FlowGeometry.HV -> new float[]{pack.x(764),pack.y(192),750,pack.y(192),750,loads.top+34,742,loads.top+34};
            case FlowGeometry.DC -> new float[]{px,py,px,py+12,turn,packBottom+8,6,packBottom+8,6,converter.top+38,18,converter.top+38};
            case FlowGeometry.LV -> new float[]{converter.right,converter.top+40,lowVoltage.left,lowVoltage.top+40};
            case FlowGeometry.CHARGER -> new float[]{742,loads.top+96,750,loads.top+96,750,loads.top+74,742,loads.top+74};
            default -> throw new IllegalArgumentException("Unknown route "+route);
        };
    }

    float[][] contentBounds(int sensors,int metrics) {
        java.util.ArrayList<float[]> bounds=new java.util.ArrayList<>();
        bounds.add(new float[]{18,10,742,113});
        bounds.add(new float[]{pack.x(140),pack.y(40),pack.x(790),pack.y(450)});
        if(verified) {
            bounds.add(new float[]{18,cardsTop,368,cardsTop+118});
            bounds.add(loads.coordinates());bounds.add(converter.coordinates());bounds.add(lowVoltage.coordinates());
            for(int i=0;i<sensors;i++) bounds.add(sensor(i).coordinates());
        } else {
            for(int i=0;i<3;i++) bounds.add(electrical(i).coordinates());
            for(int i=0;i<metrics;i++) bounds.add(metric(i).coordinates());
        }
        return bounds.toArray(new float[0][]);
    }
}
