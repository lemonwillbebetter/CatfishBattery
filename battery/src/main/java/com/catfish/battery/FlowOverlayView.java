package com.catfish.battery;

import android.animation.ValueAnimator;
import android.content.Context;
import android.database.ContentObserver;
import android.graphics.BlurMaskFilter;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.view.View;
import android.view.animation.LinearInterpolator;

import org.json.JSONObject;

/** Luminous power-responsive energy streams and terminal pulses over the 3D pack schematic. */
final class FlowOverlayView extends View {
    private static final int ROUTE_COUNT = FlowGeometry.CHARGER + 1;
    private static final float BASE_SPACING = 86f, BASE_TAIL = 42f;
    private static final int TAIL_STEPS = 20;

    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint halo = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint wireOuter = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint wireCore = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint ring = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path[] wires = new Path[ROUTE_COUNT];
    private final float[][] paths = new float[ROUTE_COUNT][];
    private final float[] lengths = new float[ROUTE_COUNT];
    private final float[][] endpoints = new float[ROUTE_COUNT][4];
    private final float[] xy = new float[2];
    private final float[] travelled = new float[ROUTE_COUNT];
    private final float[] speeds = { 84f, 82f, 82f, 92f };
    private final float[] intensity = { 0.45f, 0.4f, 0.4f, 0.6f };

    private final ValueAnimator animator = ValueAnimator.ofFloat(0, 1);
    private final ContentObserver durationScale = new ContentObserver(new Handler(Looper.getMainLooper())) {
        @Override public void onChange(boolean selfChange) {
            readDurationScale();
        }
    };

    private UiPalette palette;
    private final boolean compact;
    private int portraitSensors;
    private PortraitSchematicLayout portraitLayout;
    private boolean allowMotion;
    private boolean running, reverseHv, v2l;
    private int routes;
    private long lastFrameMs;
    private float breathPhase;

    @Override protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        rebuildGeometry(w,h);
    }

    private void rebuildGeometry(int w,int h) {
        SchematicGeometry.Fit fit = SchematicGeometry.fit(w, h);
        if (compact) portraitLayout=PortraitSchematicLayout.fit(w,h,VehicleProfile.showsPackSchematic(),portraitSensors,0);
        for (int route = 0; route < ROUTE_COUNT; route++) {
            float[] p = compact ? portraitLayout.route(route) : FlowGeometry.points(route, fit);
            paths[route] = p;
            lengths[route] = FlowGeometry.length(p);
            wires[route].rewind();
            wires[route].moveTo(p[0], p[1]);
            for (int i = 2; i < p.length; i += 2) wires[route].lineTo(p[i], p[i + 1]);
            endpoints[route][0] = p[0];
            endpoints[route][1] = p[1];
            endpoints[route][2] = p[p.length - 2];
            endpoints[route][3] = p[p.length - 1];
        }
    }

    FlowOverlayView(Context context) {
        super(context);
        palette = UiPalette.of(context);
        compact = ResponsiveUi.compact(context);
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);

        halo.setStyle(Paint.Style.FILL);
        halo.setMaskFilter(new BlurMaskFilter(8, BlurMaskFilter.Blur.NORMAL));

        wireOuter.setStyle(Paint.Style.STROKE);
        wireOuter.setStrokeWidth(12f);
        wireOuter.setStrokeCap(Paint.Cap.ROUND);
        wireOuter.setStrokeJoin(Paint.Join.ROUND);
        wireOuter.setMaskFilter(new BlurMaskFilter(8, BlurMaskFilter.Blur.NORMAL));

        wireCore.setStyle(Paint.Style.STROKE);
        wireCore.setStrokeWidth(3.0f);
        wireCore.setStrokeCap(Paint.Cap.ROUND);
        wireCore.setStrokeJoin(Paint.Join.ROUND);

        ring.setStyle(Paint.Style.STROKE);
        ring.setStrokeWidth(1.6f);

        for (int route = 0; route < ROUTE_COUNT; route++) {
            float[] p = FlowGeometry.points(route);
            paths[route] = p;
            lengths[route] = FlowGeometry.length(p);
            Path path = new Path();
            path.moveTo(p[0], p[1]);
            for (int i = 2; i < p.length; i += 2) path.lineTo(p[i], p[i + 1]);
            wires[route] = path;
            endpoints[route][0] = p[0];
            endpoints[route][1] = p[1];
            endpoints[route][2] = p[p.length - 2];
            endpoints[route][3] = p[p.length - 1];
        }

        animator.setDuration(1400);
        animator.setInterpolator(new LinearInterpolator());
        animator.setRepeatCount(ValueAnimator.INFINITE);
        animator.addUpdateListener(animation -> invalidate());
    }

    void setData(JSONObject batteryData) {
        if (compact) {
            int sensors=CellsModel.sensorCount(batteryData != null && Boolean.TRUE.equals(batteryData.opt("streamConnected")) ? batteryData : null);
            if (sensors!=portraitSensors) { portraitSensors=sensors;rebuildGeometry(getWidth(),getHeight()); }
        }
        int active = 0;
        boolean reverse = false;
        int inlet = SchematicReadings.inlet(batteryData);
        double packKw = Double.NaN, dcdcW = Double.NaN, chargerW = Double.NaN;
        if (VehicleProfile.showsPackSchematic() && batteryData != null && Boolean.TRUE.equals(batteryData.opt("streamConnected"))) {
            JSONObject flow = batteryData.optJSONObject("flow");
            double volts = number(batteryData, "battVoltageV");
            double amps = number(batteryData, "battCurrentA");
            if (Double.isFinite(volts) && Double.isFinite(amps)) packKw = volts * amps / 1000.0;
            dcdcW = number(batteryData, "dcdcW");
            if (!Double.isFinite(dcdcW)) {
                double lv = number(batteryData, "lvBatteryV"), loA = number(batteryData, "dcdcLoA");
                if (Double.isFinite(lv) && Double.isFinite(loA)) dcdcW = lv * loA;
            }
            double dcKw = number(batteryData, "dcChargeKw");
            double obcV = number(flow, "obcV"), obcA = number(flow, "obcA");
            if (Double.isFinite(dcKw) && dcKw > 0.05) chargerW = dcKw * 1000.0;
            else if (Double.isFinite(obcV) && Double.isFinite(obcA) && obcV * obcA > 50) chargerW = obcV * obcA;
            else if (Double.isFinite(packKw) && packKw < -0.05) chargerW = -packKw * 1000.0;

            boolean plugged = FlowGeometry.plugged(number(flow, "obcHandle"), number(flow, "dcHandle"))
                    || inlet == SchematicReadings.INLET_AC || inlet == SchematicReadings.INLET_DC;
            active = FlowGeometry.activeRoutes(amps, plugged, Boolean.TRUE.equals(batteryData.opt("dcdcOn")));
            reverse = (active & (1 << FlowGeometry.HV)) != 0 && amps < 0;
        }
        boolean out = VehicleProfile.showsPackSchematic() && inlet == SchematicReadings.INLET_V2L;
        if (out) active |= 1 << FlowGeometry.CHARGER; // power out through the inlet: card -> inlet, blue

        // Power-responsive flow speed and glow intensity (smooth sqrt curve: gentle at idle, brisk at high kW)
        float hvNorm = normPower(Double.isFinite(packKw) ? Math.abs(packKw) : 0.4, 60.0);
        float dcNorm = normPower(Double.isFinite(dcdcW) ? Math.abs(dcdcW) : 300.0, 2000.0);
        float chgNorm = normPower(Double.isFinite(chargerW) ? Math.abs(chargerW) : 3500.0, 60000.0);
        speeds[FlowGeometry.HV] = 78f + 148f * hvNorm;
        speeds[FlowGeometry.DC] = 74f + 68f * dcNorm;
        speeds[FlowGeometry.LV] = 74f + 68f * dcNorm;
        speeds[FlowGeometry.CHARGER] = 82f + 138f * chgNorm;
        intensity[FlowGeometry.HV] = 0.55f + 0.45f * hvNorm;
        intensity[FlowGeometry.DC] = 0.52f + 0.48f * dcNorm;
        intensity[FlowGeometry.LV] = 0.52f + 0.48f * dcNorm;
        intensity[FlowGeometry.CHARGER] = 0.65f + 0.35f * chgNorm;

        if (active == routes && reverse == reverseHv && out == v2l) return;
        v2l = out;
        routes = active;
        reverseHv = reverse;
        updateAnimation();
    }

    private static float normPower(double power, double ref) {
        if (!Double.isFinite(power) || power <= 0 || ref <= 0) return 0f;
        return (float) Math.sqrt(Math.max(0.0, Math.min(1.0, power / ref)));
    }

    private static double number(JSONObject object, String key) {
        Object value = object == null ? null : object.opt(key);
        return value instanceof Number ? ((Number) value).doubleValue() : Double.NaN;
    }

    void setRunning(boolean running) {
        if (this.running == running) return;
        this.running = running;
        updateAnimation();
    }

    void setNight(boolean night) {
        palette = UiPalette.of(night);
        invalidate();
    }

    @Override protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        getContext().getContentResolver().registerContentObserver(
                Settings.Global.getUriFor(Settings.Global.ANIMATOR_DURATION_SCALE), false, durationScale);
        readDurationScale();
    }

    @Override protected void onDetachedFromWindow() {
        getContext().getContentResolver().unregisterContentObserver(durationScale);
        animator.cancel();
        super.onDetachedFromWindow();
    }

    private void readDurationScale() {
        allowMotion = Settings.Global.getFloat(getContext().getContentResolver(),
                Settings.Global.ANIMATOR_DURATION_SCALE, 1) > 0;
        updateAnimation();
    }

    private void updateAnimation() {
        if (running && routes != 0 && isAttachedToWindow() && allowMotion) {
            lastFrameMs = SystemClock.uptimeMillis();
            if (!animator.isStarted()) animator.start();
        } else {
            animator.cancel();
        }
        invalidate();
    }

    @Override protected void onDraw(Canvas canvas) {
        if (!running || routes == 0) return;
        float scale = compact ? (portraitLayout==null?0:portraitLayout.scale) : FlowGeometry.scale(getWidth(), getHeight());
        if (scale <= 0) return;

        boolean moving = animator.isStarted();
        long now = SystemClock.uptimeMillis();
        if (moving) {
            float dt = lastFrameMs == 0 ? 0.016f : Math.min(0.05f, Math.max(0f, (now - lastFrameMs) / 1000f));
            lastFrameMs = now;
            breathPhase = (breathPhase + dt * 0.42f) % 1f;
            for (int r = 0; r < ROUTE_COUNT; r++) {
                travelled[r] = (travelled[r] + dt * speeds[r]) % 10000f;
            }
        }
        float breath = moving ? 0.5f + 0.5f * (float) Math.sin(breathPhase * Math.PI * 2.0) : 0.7f;

        canvas.save();
        if (!compact) canvas.translate(FlowGeometry.originX(getWidth(), scale), FlowGeometry.originY(getHeight(), scale));
        canvas.scale(scale, scale);

        boolean charging = !v2l && (routes & (1 << FlowGeometry.CHARGER)) != 0;
        int drawn = FlowGeometry.drawn(routes);
        for (int route = 0; route < ROUTE_COUNT; route++) {
            if ((drawn & (1 << route)) == 0) continue;
            // towards the pack: regen and charging on the pack wire
            boolean reverse = route == FlowGeometry.HV && (reverseHv || charging) || route == FlowGeometry.CHARGER && v2l;
            int color = routeColor(route, reverse);
            float powerK = intensity[route];

            // Dual-layer luminous conduit: soft ambient aura + crisp glowing core rail
            int outerAlpha = Math.round((palette.night ? 46 + 26 * breath : 26 + 14 * breath) * powerK);
            wireOuter.setColor((color & 0xffffff) | (clampAlpha(outerAlpha) << 24));
            canvas.drawPath(wires[route], wireOuter);

            int coreAlpha = Math.round((palette.night ? 105 + 45 * breath : 95 + 35 * breath) * powerK);
            wireCore.setColor((mix(color, 0xffffffff, palette.night ? 0.25f : 0.1f) & 0xffffff) | (clampAlpha(coreAlpha) << 24));
            canvas.drawPath(wires[route], wireCore);

            // Pulsing terminal ripples at route start & end
            drawTerminalPulse(canvas, endpoints[route][0], endpoints[route][1], color, breathPhase, powerK, moving);
            drawTerminalPulse(canvas, endpoints[route][2], endpoints[route][3], color, (breathPhase + 0.5f) % 1f, powerK, moving);

            float length = lengths[route];
            float tail = Math.min(BASE_TAIL, length * 0.76f);
            float spacing = Math.max(BASE_SPACING, length * 0.52f + tail * 0.65f);
            if (!moving) {
                energyBolt(canvas, route, length * 0.62f, length, tail, reverse, color, powerK);
                continue;
            }
            for (float head = travelled[route] % spacing; head < length + tail; head += spacing) {
                energyBolt(canvas, route, head, length, tail, reverse, color, powerK);
            }
        }
        canvas.restore();
        if (moving) postInvalidateOnAnimation();
    }

    private int routeColor(int route, boolean reverse) {
        if (route == FlowGeometry.CHARGER && v2l) return SchematicReadings.V2L_BLUE;
        if (route == FlowGeometry.CHARGER || reverse) return palette.good;
        if (route == FlowGeometry.DC || route == FlowGeometry.LV) return palette.night ? 0xff38bdf8 : 0xff0284c7;
        return palette.night ? 0xff4cc9f0 : palette.accent;
    }

    /** Delicate expanding ripple + luminous core at an active conduit's connection port. */
    private void drawTerminalPulse(Canvas canvas, float x, float y, int color, float phase, float powerK, boolean moving) {
        int coreCol = mix(color, 0xffffffff, palette.night ? 0.45f : 0.2f);
        halo.setColor((color & 0xffffff) | (clampAlpha(Math.round((palette.night ? 110 : 75) * powerK)) << 24));
        canvas.drawCircle(x, y, 7.2f, halo);
        paint.setStyle(Paint.Style.FILL);
        paint.setColor((coreCol & 0xffffff) | 0xe6000000);
        canvas.drawCircle(x, y, 3.6f, paint);

        if (!moving) return;
        float expand = 4.2f + 8.5f * phase;
        float fade = (1f - phase) * (1f - phase);
        int ringAlpha = clampAlpha(Math.round((palette.night ? 165 : 120) * fade * powerK));
        if (ringAlpha > 4) {
            ring.setColor((color & 0xffffff) | (ringAlpha << 24));
            canvas.drawCircle(x, y, expand, ring);
        }
    }

    /** Smooth tapered photon ribbon with soft outer bloom and bright white-hot core at its leading head. */
    private void energyBolt(Canvas canvas, int route, float head, float length, float tail,
                            boolean reverse, int color, float powerK) {
        paint.setStyle(Paint.Style.FILL);
        int coreWhite = mix(color, 0xffffffff, palette.night ? 0.72f : 0.52f);
        int midTint = mix(color, 0xffffffff, palette.night ? 0.25f : 0.12f);

        for (int k = TAIL_STEPS; k >= 0; k--) {
            float d = head - k * tail / TAIL_STEPS;
            if (d < 0 || d > length) continue;
            float along = 1f - k / (float) (TAIL_STEPS + 1);
            float edge = Math.min(1f, Math.min(d, length - d) / 10f); // smooth fade in/out at wire terminals
            float ease = along * along;
            float fraction = reverse ? 1f - d / length : d / length;
            FlowGeometry.position(paths[route], fraction, xy);

            if (k == 0) {
                int bloomA = clampAlpha(Math.round((palette.night ? 185 : 130) * edge * powerK));
                halo.setColor((color & 0xffffff) | (bloomA << 24));
                canvas.drawCircle(xy[0], xy[1], 11.5f, halo);
                paint.setColor((coreWhite & 0xffffff) | (clampAlpha(Math.round(255 * edge)) << 24));
                canvas.drawCircle(xy[0], xy[1], 4.3f, paint);
                paint.setColor(0x00ffffff | (clampAlpha(Math.round(235 * edge)) << 24));
                canvas.drawCircle(xy[0], xy[1], 2.2f, paint);
            } else {
                if (k % 3 == 0 && along > 0.35f) {
                    int trailBloom = clampAlpha(Math.round((palette.night ? 95 : 65) * ease * edge * powerK));
                    halo.setColor((color & 0xffffff) | (trailBloom << 24));
                    canvas.drawCircle(xy[0], xy[1], 6.5f * along, halo);
                }
                int segCol = along > 0.7f ? midTint : color;
                int segAlpha = clampAlpha(Math.round((palette.night ? 225 : 195) * ease * edge));
                paint.setColor((segCol & 0xffffff) | (segAlpha << 24));
                canvas.drawCircle(xy[0], xy[1], 0.9f + 2.8f * along, paint);
            }
        }
    }

    private static int clampAlpha(int a) { return Math.max(0, Math.min(255, a)); }

    private static int mix(int a, int b, float k) {
        int r = Math.round(((a >> 16) & 255) * (1 - k) + ((b >> 16) & 255) * k);
        int g = Math.round(((a >> 8) & 255) * (1 - k) + ((b >> 8) & 255) * k);
        int bl = Math.round((a & 255) * (1 - k) + (b & 255) * k);
        return 0xff000000 | (r << 16) | (g << 8) | bl;
    }
}
