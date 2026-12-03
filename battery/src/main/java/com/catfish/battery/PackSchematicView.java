package com.catfish.battery;

import android.animation.ValueAnimator;
import android.content.Context;
import android.database.ContentObserver;
import android.graphics.BlurMaskFilter;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.DashPathEffect;
import android.graphics.Paint;
import android.graphics.Matrix;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.RadialGradient;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.view.MotionEvent;
import android.view.View;

import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

import static com.catfish.battery.SchematicGeometry.*;
import static com.catfish.battery.SchematicReadings.shade;

/** Static artwork, readings and touch targets for the native Status schematic. */
final class PackSchematicView extends View {
    private static final Typeface NORMAL = Typeface.create("sans-serif-medium", Typeface.NORMAL);
    private static final Typeface BOLD = Typeface.create("sans-serif", Typeface.BOLD);
    private static final Typeface LIGHT = Typeface.create("sans-serif-light", Typeface.NORMAL);
    private static final int NIGHT_ACCENT = 0xff4cc9f0;
    private static final Typeface MONO = Typeface.create("monospace", Typeface.BOLD);
    private static final DashPathEffect DASH = new DashPathEffect(new float[]{4, 5}, 0);
    private static final String[] LOAD_NAMES = {"Motor", "Cabin climate", "Battery thermal", "Other"};
    private static final String[] FLOW_KEYS = {"hv", "dc", "lv", "chg"};

    private final Shader nightPanel = new RadialGradient(0,0,1,
            new int[]{0xff10202e,0xff08121b,0xff050c13},new float[]{0,.6f,1},Shader.TileMode.CLAMP);
    // day: a soft grey-blue floor, lighter at the top, like a studio backdrop
    private final Shader dayPanel = new LinearGradient(0,0,0,HEIGHT,new int[]{0xfff6f9fc,0xffe6edf4,0xffdbe4ee},
            new float[]{0,.6f,1},Shader.TileMode.CLAMP);
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final List<DrawableBox> solids = new ArrayList<>();
    private final DrawableBox[] cells = new DrawableBox[VehicleProfile.MAX_CELLS];
    private final Prism[] tiles = new Prism[VehicleProfile.MAX_CELLS];
    private final int[] tileModule = new int[VehicleProfile.MAX_CELLS];
    private final float[] tilePos = new float[VehicleProfile.MAX_CELLS]; // normalized 0..1 along pack length (BMS -> far end)
    private int[] tileOrder = new int[0]; // cell indexes back to front (plan y - x ascending)
    private DrawableBox bms;
    private int cellCount = -1;
    private final List<DrawableSensor> sensors = new ArrayList<>();
    private final Path[] flows = new Path[FLOW_KEYS.length];
    private final float[][] flowPaths = new float[FLOW_KEYS.length][];
    private final Path sparkLine = new Path(), sparkArea = new Path(), swipeClip = new Path();
    private float sparkEndX, sparkEndY;
    private SocTrend trend;
    // glass pack (2026-11-19): soft floor reflection + atmospheric energy underglow under the tray
    private final Shader floorGlow = new RadialGradient(0,0,1,new int[]{0x45000000,0x21000000,0},
            new float[]{0,.55f,1},Shader.TileMode.CLAMP);
    private final Shader auraCyan = new RadialGradient(0,0,1,new int[]{0x424cc9f0,0x184cc9f0,0},
            new float[]{0,.55f,1},Shader.TileMode.CLAMP);
    private final Shader auraGreen = new RadialGradient(0,0,1,new int[]{0x463ee07f,0x1c3ee07f,0},
            new float[]{0,.55f,1},Shader.TileMode.CLAMP);
    private final Shader auraStandby = new RadialGradient(0,0,1,new int[]{0x2638bdf8,0x0f38bdf8,0},
            new float[]{0,.55f,1},Shader.TileMode.CLAMP);
    private final Point floor = iso(185,175,0);
    private final Point busPlusStart = iso(66,87-BUS_HALF+.5f,BUS_Z1);
    private final Point busPlusEnd = iso(BUS_END,87-BUS_HALF+.5f,BUS_Z1);
    private final Point busMinusStart = iso(66,92-BUS_HALF+.5f,BUS_Z1);
    private final Point busMinusEnd = iso(BUS_END,92-BUS_HALF+.5f,BUS_Z1);
    private final Paint pulsePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final float[] animShares = new float[4];
    private float animPackKw, animRangeShare, ambientPhase, busPhase;
    private boolean animInitialized, running = true, allowMotion = ValueAnimator.areAnimatorsEnabled();
    private long lastAnimMs;
    private final ContentObserver durationScale = new ContentObserver(new Handler(Looper.getMainLooper())) {
        @Override public void onChange(boolean selfChange) { readDurationScale(); }
    };
    // swipe card above Loads: Range, Pack power, Extremes
    private static final String[] PAGES = {"Range","Pack power","Extremes"};
    // Pack power bar ends (owner, 2026-11-19): regen peaks around 130-140 kW, drive around 180 kW
    private static final int REGEN_KW = 140, DRIVE_KW = 180;
    private final SwipePager pager = new SwipePager(PAGES.length,SWIPE_R-SWIPE_L,ValueAnimator.areAnimatorsEnabled());
    private boolean swiping;
    // HV bus (2026-12-01, owner: the bars floated and did not come out of the housing): two solid bars, red B+ and dark
    // B−, tops at z 45 through the B+ / B− anchors as before. They leave the BMS through an orange HV connector on the
    // lid's back edge, sit in insulating holders across the gap between the back and front modules (the holders rest on
    // the back modules' rims and stop at y 94, so the front modules' tiles are never painted over), and end under an
    // orange cover on P4's far rim.
    private static final float BUS_Z0 = 42.5f, BUS_Z1 = 45, BUS_HALF = 1.7f, BUS_END = 352;
    private static final float[] HOLDER_X = {116,178,252,312}; // clear of the air sensor at x 208
    private final Prism busPlus = new Prism(oct(54,87-BUS_HALF,BUS_END-54,2*BUS_HALF,0),BUS_Z0,BUS_Z1);
    private final Prism busMinus = new Prism(oct(54,92-BUS_HALF,BUS_END-54,2*BUS_HALF,0),BUS_Z0,BUS_Z1);
    private final Path busPlusLit = line(iso(66,87-BUS_HALF+.5f,BUS_Z1),iso(BUS_END,87-BUS_HALF+.5f,BUS_Z1));
    private final Path busMinusLit = line(iso(66,92-BUS_HALF+.5f,BUS_Z1),iso(BUS_END,92-BUS_HALF+.5f,BUS_Z1));
    private final Prism[] holders = new Prism[HOLDER_X.length];
    private final Path[] holderSlots = new Path[HOLDER_X.length];
    private final Prism busCover = new Prism(oct(BUS_END-10,82,20,12,1.5f),39,50);
    // HV connector: the part past the housing's back wall (drawn before the housing, which hides what it should) and the
    // part on the lid (drawn after it); both share the chamfered plan on the far side, so the top reads as one block.
    private final Prism hvOut = new Prism(new float[][]{{54,80},{64,80},{66,82},{66,100},{64,102},{54,102}},39,58);
    private final Prism hvTop = new Prism(oct(42,80,24,22,2),54,58);
    private final Prism hvLever = new Prism(oct(47,85,14,12,2),58,59.6f);
    private final Path hvGrip = line(iso(49,91,59.6f),iso(59,91,59.6f)); // the lever's grip line
    private final Path hvSeam = polyline(new float[]{iso(42,82,55.8f).x(),iso(42,82,55.8f).y(),iso(42,100,55.8f).x(),
            iso(42,100,55.8f).y(),iso(44,102,55.8f).x(),iso(44,102,55.8f).y(),iso(64,102,55.8f).x(),iso(64,102,55.8f).y()});
    // ports on the BMS's left wall (owner: the four dots looked flat): each a short cylinder standing out of a raised
    // connector plate, drawn in the wall's own plane (WALL maps plan y, z on x = -1 to the screen), its face on the anchor
    private static final Matrix WALL = new Matrix();
    static { WALL.setValues(new float[]{1.1f,0,0,.62f,-1.25f,0,0,0,1}); }
    private static final float PORT_R = 6, PORT_LEN = 5;
    private static final int[] PORTS = {5,6,9,10};
    private final Point wallOrigin = iso(-1,0,0);
    private final Sensor[] ports = new Sensor[PORTS.length];
    private final Shader[] portShades = new Shader[PORTS.length];
    private int portShadeTheme = -1;
    private final RectF portPlate = new RectF(58,20,166,44);
    private final Path bmsBevel = new Path(), bmsFoot = new Path();
    // lit back edges of the BMS lid (its top face corners a, b, c: box(0,0,0,12,54,180,42))
    private final Path bmsGlint = polyline(new float[]{iso(4,0,54).x(),iso(4,0,54).y(),iso(50,0,54).x(),iso(50,0,54).y(),
            iso(54,4,54).x(),iso(54,4,54).y(),iso(54,176,54).x(),iso(54,176,54).y()}); // follows the housing's cut corners
    private SchematicData data = new SchematicData(null);
    // Pack redesign (2026-12, owner asked for EnergyFlow's battery): a chamfered metal tray with a recessed well and
    // clips, four module casings with a lit rim, and every cell a chamfered tile in a grid (SchematicGeometry.tiles),
    // neon on a dark well at night, frosted mint on a teal well by day. Anchors, wires and the bus bars are unchanged.
    private final Prism tray = new Prism(oct(-6,-6,372,192,16),0,12);
    // BMS block (2026-12): a chamfered housing with a brushed lid, a recessed finned panel, a status light, and a
    // connector plate behind the coolant / DC ports. Plan 0..54 x 0..180, z 12..54, as the box it replaces (anchors unchanged).
    private final Prism bmsBody = new Prism(oct(0,0,54,180,4),12,54);
    private final Path bmsInset = new Prism(oct(7,9,31,162,3),54,54).top; // ends at x 38, short of the HV connector
    private final Path bmsFins = new Path();
    private final Point bmsLed = iso(46,170,54);
    private final Shader bmsLidNight = new LinearGradient(iso(0,0,54).x(),iso(0,0,54).y(),iso(54,180,54).x(),iso(54,180,54).y(),
            new int[]{0xff34435a,0xff222c3c,0xff1a2230},new float[]{0,.5f,1},Shader.TileMode.CLAMP);
    private final Shader bmsLidDay = new LinearGradient(iso(0,0,54).x(),iso(0,0,54).y(),iso(54,180,54).x(),iso(54,180,54).y(),
            new int[]{0xffffffff,0xffeef3f8,0xffdbe4ed},new float[]{0,.5f,1},Shader.TileMode.CLAMP);
    private final Path trayWell = new Prism(oct(3,3,354,174,10),12,12).top;
    private final Path trayRim = tray.top;
    private final Prism[] casings = new Prism[MODULE_AT.length];
    private final Path[] caseRims = new Path[MODULE_AT.length];
    private final Path clips = new Path();
    // back to front: P4 (back-right), P1, P3, P2 (front-left); the BMS block is drawn after them
    private static final int[] MODULE_ORDER = {3,0,2,1};
    private final Paint glow = new Paint(Paint.ANTI_ALIAS_FLAG);
    // cell lift (CellMotion): targets are rebuilt in setData/setNight, never in onDraw
    private final CellMotion motion = new CellMotion(VehicleProfile.MAX_CELLS, ValueAnimator.areAnimatorsEnabled());
    private final float[] lifts = new float[VehicleProfile.MAX_CELLS];
    private final int[] liftColors = new int[VehicleProfile.MAX_CELLS];
    private final boolean[] dangers = new boolean[VehicleProfile.MAX_CELLS];
    private UiPalette palette;
    private final boolean compact;
    private PortraitSchematicLayout portraitLayout;
    private PortraitSchematicLayout.Box voltageHeader, currentHeader, powerHeader;
    private final Prism illustrativeShell = new Prism(oct(-6,-6,372,192,16),0,42);
    private final List<String[]> portraitMetrics = new ArrayList<>();
    private Selection selected;
    private float downX, downY;
    private float sideOutset, verticalOutset;

    @Override protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        sideOutset = compact ? 0 : fit(w, h).sideOutset();
        verticalOutset = compact ? 0 : fit(w, h).verticalOutset();
        if (compact) updatePortraitLayout(w,h);
        for (int i = 0; i < FLOW_KEYS.length; i++) {
            flowPaths[i] = compact ? portraitLayout.route(i) : flowPath(FLOW_KEYS[i], sideOutset, verticalOutset);
            flows[i] = polyline(flowPaths[i]);
        }
        for (int i = 0; i < sensors.size(); i++) sensors.set(i, new DrawableSensor(sensors.get(i).sensor));
        selected = null;
    }

    private void updatePortraitLayout(int width,int height) {
        portraitLayout = PortraitSchematicLayout.fit(width,height,VehicleProfile.showsPackSchematic(),data.sensorReadings.length,portraitMetrics.size());
        voltageHeader = portraitLayout.electrical(0);
        currentHeader = portraitLayout.electrical(1);
        powerHeader = portraitLayout.electrical(2);
    }

    PackSchematicView(Context context) {
        super(context);
        palette = UiPalette.of(context);
        compact = ResponsiveUi.compact(context);
        Matrix gradient = new Matrix();
        gradient.setScale(WIDTH/2f,HEIGHT*.55f);
        gradient.postTranslate(LEFT+WIDTH/2f,HEIGHT*.45f);
        nightPanel.setLocalMatrix(gradient);
        Matrix glow = new Matrix();
        glow.setScale(232,24);
        floorGlow.setLocalMatrix(glow);
        Matrix auraMatrix = new Matrix();
        auraMatrix.setScale(262,38);
        auraCyan.setLocalMatrix(auraMatrix);
        auraGreen.setLocalMatrix(auraMatrix);
        auraStandby.setLocalMatrix(auraMatrix);
        pulsePaint.setStyle(Paint.Style.STROKE);
        pulsePaint.setStrokeCap(Paint.Cap.ROUND);
        pulsePaint.setStrokeJoin(Paint.Join.ROUND);
        buildSolids(visualCells(data.cellCount));
        for (float y = 18; y <= 162; y += 8) { // fins across the BMS lid's inset
            Point a = iso(11,y,54), b = iso(34,y,54);
            bmsFins.moveTo(a.x(),a.y());
            bmsFins.lineTo(b.x(),b.y());
        }
        // the lid's rounded front edges catch the light just under the top; the housing's foot gets a contact shadow
        float[][] front = {{54,176},{50,180},{4,180},{0,176},{0,4}};
        for (int i = 0; i < front.length; i++) {
            Point b = iso(front[i][0],front[i][1],52.9f), f = iso(front[i][0],front[i][1],12);
            if (i == 0) { bmsBevel.moveTo(b.x(),b.y()); bmsFoot.moveTo(f.x(),f.y()); }
            else { bmsBevel.lineTo(b.x(),b.y()); bmsFoot.lineTo(f.x(),f.y()); }
        }
        for (int h = 0; h < HOLDER_X.length; h++) {
            float x = HOLDER_X[h];
            holders[h] = new Prism(oct(x-4,81,8,13,1.2f),39,48);
            Point a = iso(x-2.2f,83,48), b = iso(x-2.2f,93,48); // the clamp's split line across its top
            holderSlots[h] = line(a,b);
        }
        for (int m = 0; m < MODULE_AT.length; m++) {
            casings[m] = new Prism(oct(MODULE_AT[m][0],MODULE_AT[m][1],MODULE_W,MODULE_H,6),12,CASE_TOP);
            caseRims[m] = casings[m].top;
        }
        // clips on the tray frame, like the latches round EnergyFlow's pack
        for (float x : new float[]{60,180,300}) { clip(x,-3,12); clip(x,183,12); }
        for (float y : new float[]{50,130}) { clip(-3,y,12); clip(363,y,12); }
        this.glow.setStyle(Paint.Style.STROKE);
        this.glow.setStrokeJoin(Paint.Join.ROUND);
        this.glow.setMaskFilter(new BlurMaskFilter(7,BlurMaskFilter.Blur.NORMAL));
        for (Sensor sensor : sensors()) {
            sensors.add(new DrawableSensor(sensor));
            for (int k = 0; k < PORTS.length; k++) if (PORTS[k] == sensor.number()) ports[k] = sensor;
        }
        for (int i = 0; i < flows.length; i++) {
            flowPaths[i] = flowPath(FLOW_KEYS[i]);
            flows[i] = polyline(flowPaths[i]);
        }
        setClickable(true);
        setContentDescription(I18n.t("Battery pack schematic and energy flow"));
        retargetCells(); // grey WAIT colours until the first reading, which then blends in
    }

    /** The BMS block and one box per cell of the detected pack, drawn back to front. */
    private void buildSolids(int count) {
        if (count == cellCount) return;
        cellCount = count;
        solids.clear();
        java.util.Arrays.fill(cells,null);
        java.util.Arrays.fill(tiles,null);
        for (Box box : solids(count)) {
            DrawableBox drawable = new DrawableBox(box);
            solids.add(drawable);
            if (box.cell() > 0) cells[box.cell() - 1] = drawable;
            else bms = drawable;
        }
        for (float[] t : SchematicGeometry.tiles(count)) {
            int i = (int) t[0] - 1;
            float cut = Math.min(t[4],t[5]) * .12f;
            tiles[i] = new Prism(oct(t[2],t[3],t[4],t[5],cut),TILE_Z,TILE_TOP);
            tileModule[i] = (int) t[1];
            float cx = t[2] + t[4] * .5f;
            tilePos[i] = Math.max(0f, Math.min(1f, (cx - 62f) / 290f));
        }
        float[][] plan = SchematicGeometry.tiles(count);
        tileOrder = java.util.stream.IntStream.range(0,count).boxed()
                .sorted(java.util.Comparator.comparingDouble(i -> plan[i][3] + plan[i][5] / 2 - plan[i][2] - plan[i][4] / 2))
                .mapToInt(Integer::intValue).toArray();
        if (selected != null && selected.cell > count) selected = null;
    }

    private static int visualCells(int count) {
        return count > 0 ? count : (VehicleProfile.showsPackSchematic() ? 118 : 0);
    }

    void setRunning(boolean running) {
        if (this.running == running) return;
        this.running = running;
        lastAnimMs = SystemClock.uptimeMillis();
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
        super.onDetachedFromWindow();
    }

    private void readDurationScale() {
        allowMotion = Settings.Global.getFloat(getContext().getContentResolver(),
                Settings.Global.ANIMATOR_DURATION_SCALE, 1) > 0;
        lastAnimMs = SystemClock.uptimeMillis();
        invalidate();
    }

    private boolean shouldAnimateAmbient() {
        return running && allowMotion && isAttachedToWindow() && VehicleProfile.showsPackSchematic() && data.streamLive;
    }

    private void stepAmbient(long now) {
        boolean active = shouldAnimateAmbient();
        if (!animInitialized || !active) {
            for (int i = 0; i < animShares.length; i++) animShares[i] = i < data.shares.length ? (float) data.shares[i] : 0f;
            animPackKw = Double.isFinite(data.packKw) ? (float) data.packKw : 0f;
            double rs = data.rangeShare[rangeView()];
            animRangeShare = Double.isFinite(rs) ? (float) rs : 0f;
            animInitialized = true;
            lastAnimMs = now;
            return;
        }
        float dt = lastAnimMs == 0 ? 0.016f : Math.min(0.05f, Math.max(0f, (now - lastAnimMs) / 1000f));
        lastAnimMs = now;
        float kwMag = Double.isFinite(data.packKw) ? (float) Math.abs(data.packKw) : 0.35f;
        float powerSpeed = (float) Math.sqrt(Math.max(0f, Math.min(1f, kwMag / 50f)));
        ambientPhase = (ambientPhase + dt * (0.28f + 0.34f * powerSpeed)) % 1f;
        busPhase = (busPhase + dt * (0.42f + 0.95f * powerSpeed)) % 1f;
        float smooth = 1f - (float) Math.exp(-dt * 8.5f);
        for (int i = 0; i < animShares.length; i++) {
            float target = i < data.shares.length ? (float) data.shares[i] : 0f;
            animShares[i] += (target - animShares[i]) * smooth;
        }
        float targetKw = Double.isFinite(data.packKw) ? (float) data.packKw : 0f;
        animPackKw += (targetKw - animPackKw) * smooth;
        double rs = data.rangeShare[rangeView()];
        float targetRange = Double.isFinite(rs) ? (float) rs : 0f;
        animRangeShare += (targetRange - animRangeShare) * smooth;
    }

    void setData(JSONObject batteryData) {
        data = new SchematicData(batteryData);
        if (compact) {
            updatePortraitMetrics(batteryData);
            updatePortraitLayout(getWidth(),getHeight());
            for (int i=0;i<flows.length;i++) { flowPaths[i]=portraitLayout.route(i); flows[i]=polyline(flowPaths[i]); }
        }
        buildSolids(visualCells(data.cellCount));
        if (selected != null && selected.cell > data.cells.length) selected = null;
        if (selected != null && selected.sensor != null && selected.sensor.number() > data.sensorReadings.length) selected = null;
        retargetCells();
        invalidate();
    }

    float[][] portraitContentBounds() {
        if (portraitLayout == null) return new float[0][];
        float[][] bounds=portraitLayout.contentBounds(data.sensorReadings.length,portraitMetrics.size());
        for (float[] rect:bounds) for(int i=0;i<rect.length;i++) rect[i]*=portraitLayout.scale;
        return bounds;
    }

    private void updatePortraitMetrics(JSONObject snapshot) {
        portraitMetrics.clear();
        if (!data.streamLive || snapshot == null) return;
        JSONObject signals = snapshot.optJSONObject("signals"), flow = snapshot.optJSONObject("flow");
        addPortraitMetric("EV range", data.rangeKm + (UiFormat.MISSING.equals(data.rangeKm) ? "" : " km"));
        addPortraitMetric("Fuel range", UiFormat.fixed(data.fuelRangeKm, 0, " km"));
        addPortraitMetric("Odometer", UiFormat.fixed(SchematicData.signalValue(signals,"ODOMETER",0,10_000_000),1," km"));
        addPortraitMetric("Speed", UiFormat.fixed(SchematicData.signalValue(signals,"SPEED",0,400),0," km/h"));
        double gear = SchematicData.signalValue(signals,"GEAR",1,255);
        if (Double.isFinite(gear)) addPortraitMetric("Gear", DataSheet.gearName((int) gear));
        if (flow != null && flow.opt("connectorLabel") instanceof String connector) addPortraitMetric("Charging connector", I18n.t(connector));
        if (flow != null && flow.opt("chargeStateLabel") instanceof String charge) addPortraitMetric("Charge state", I18n.t(charge));
        // Preserve a real zero, but do not make absent DC-DC/LV fields look like a zero reading.
        addPortraitMetric("12 V battery", data.lvVoltage);
    }

    private void addPortraitMetric(String title, String value) {
        if (value != null && !value.isEmpty() && !UiFormat.MISSING.equals(value)) portraitMetrics.add(new String[]{I18n.t(title), value});
    }

    private static void transform(Canvas canvas, PortraitSchematicLayout.Transform t) {
        canvas.translate(t.x,t.y);
        canvas.scale(t.scale,t.scale);
    }

    private void drawPortrait(Canvas canvas) {
        float scale = portraitLayout == null ? 0 : portraitLayout.scale;
        if (scale <= 0) return;
        long now = SystemClock.uptimeMillis();
        motion.step(now);
        stepAmbient(now);
        pager.step(now);
        boolean verified = VehicleProfile.showsPackSchematic();
        canvas.save();
        canvas.scale(scale, scale);
        round(canvas,0,0,760,getHeight()/scale,14,palette.bgDeep,palette.line);
        title(canvas,I18n.t("HV pack"),24,31);
        label(canvas,data.soc,24,97,58,ink(),palette.night ? LIGHT : BOLD,Paint.Align.LEFT);
        if (data.showSoh && !UiFormat.MISSING.equals(data.soh))
            label(canvas,"SOH " + data.soh,240,31,14,muted(),NORMAL,Paint.Align.RIGHT);
        if (VehicleProfile.showsBasicPackElectricalReadings()) {
            drawElectricalReading(canvas,voltageHeader.left,voltageHeader.top,voltageHeader.right,voltageHeader.bottom,I18n.t("Pack voltage"),data.packVoltage,12,24);
            drawElectricalReading(canvas,currentHeader.left,currentHeader.top,currentHeader.right,currentHeader.bottom,I18n.t("Pack current"),data.packCurrent,12,24);
            drawElectricalReading(canvas,powerHeader.left,powerHeader.top,powerHeader.right,powerHeader.bottom,data.packPowerTitle,data.packPower,11.5f,23);
        } else if (!UiFormat.MISSING.equals(data.packKwText)) {
            label(canvas,data.packPowerTitle,280,34,15,muted(),NORMAL,Paint.Align.LEFT);
            label(canvas,data.packPower,280,74,24,data.powerIn ? palette.good : ink(),BOLD,Paint.Align.LEFT);
            label(canvas,data.packVA,280,101,13,muted(),NORMAL,Paint.Align.LEFT);
        }
        canvas.save();
        canvas.translate(520-SPARK_L,0);
        drawTrend(canvas,tone(NIGHT_ACCENT,palette.accent));
        canvas.restore();
        canvas.save();
        transform(canvas,portraitLayout.pack);
        if (verified) {
            drawPack(canvas,now);
            for (DrawableSensor sensor : sensors) {
                if (sensor.sensor.number() > data.sensorReadings.length) continue;
                if (sensor.sensor.tag()) drawSensor(canvas,sensor);
                else circle(canvas,sensor.sensor.anchor(),3.5f,sensor.sensor.color(),sensor.sensor.outline(),1);
            }
            drawSelection(canvas,now);
            drawTooltip(canvas);
        } else {
            drawIllustrativeShell(canvas);
        }
        canvas.restore();
        label(canvas,I18n.t(verified ? "Illustrative pack layout" : "Battery pack illustration"),380,portraitLayout.captionY,15,muted(),NORMAL,Paint.Align.CENTER);
        if (verified && data.inlet != SchematicReadings.INLET_NONE)
            label(canvas,data.inletName+" · "+data.inletValue,742,portraitLayout.captionY,11.5f,
                    data.inlet==SchematicReadings.INLET_V2L?SchematicReadings.V2L_BLUE:palette.good,NORMAL,Paint.Align.RIGHT);
        if (!verified) {
            label(canvas,I18n.t("Internal data not reported"),380,portraitLayout.captionY+21,13,muted(),NORMAL,Paint.Align.CENTER);
            for (int i=0;i<portraitMetrics.size();i++) {
                PortraitSchematicLayout.Box box=portraitLayout.metric(i);
                float x=box.left,y=box.top;
                round(canvas,x,y,box.right,box.bottom,10,palette.surface,palette.line);
                label(canvas,portraitMetrics.get(i)[0],x+14,y+18,13,muted(),NORMAL,Paint.Align.LEFT);
                String value=portraitMetrics.get(i)[1];
                float size=Math.min(24,322/Math.max(1,measure(value,24,BOLD))*24);
                label(canvas,value,x+14,y+43,size,ink(),BOLD,Paint.Align.LEFT);
            }
            if (portraitMetrics.isEmpty()) label(canvas,I18n.t("Waiting for vehicle data"),380,portraitLayout.cardsTop+32,21,muted(),NORMAL,Paint.Align.CENTER);
        } else {
            int active=tone(NIGHT_ACCENT,palette.accent);
            // The fixed port paths use the same layout/camera as FlowOverlayView and touch hit testing.
            for (int route=0;route<FLOW_KEYS.length;route++) {
                if (route==FlowGeometry.CHARGER && data.inlet==SchematicReadings.INLET_NONE) continue;
                paint.setPathEffect(DASH);
                stroke(canvas,flows[route],tone(0x804cc9f0,0xff8298af),2);
                paint.setPathEffect(null);
            }
            canvas.save(); transform(canvas,portraitLayout.range); drawSwipeCard(canvas); canvas.restore();
            drawPortraitLoads(canvas,portraitLayout.loads,active);
            drawPortraitConverter(canvas,portraitLayout.converter);
            drawPortraitLowVoltage(canvas,portraitLayout.lowVoltage);
            if (data.sensorReadings.length>0) {
                label(canvas,I18n.t("Sensor temperatures"),18,portraitLayout.sensorTop+13,12,muted(),BOLD,Paint.Align.LEFT);
                for (int i=0;i<data.sensorReadings.length;i++) {
                    PortraitSchematicLayout.Box box=portraitLayout.sensor(i);
                    float x=box.left,y=box.top;
                    round(canvas,x,y,box.right,box.bottom,6,palette.surface,palette.line);
                    String name="S"+(i+1);
                    for (DrawableSensor sensor:sensors) if (sensor.sensor.number()==i+1) { name=sensorName(sensor.sensor); break; }
                    float size=Math.min(10.5f,(box.right-x-10)/Math.max(1,measure(name,10.5f,NORMAL))*10.5f);
                    label(canvas,name,x+5,y+12,size,muted(),NORMAL,Paint.Align.LEFT);
                    label(canvas,data.sensorReadings[i],x+5,y+29,16,bandInk(data.sensorBands[i],ink()),BOLD,Paint.Align.LEFT);
                }
            }
        }
        canvas.restore();
        if (verified && (motion.moving() || motion.hovering() || pager.moving() || pager.dragging() || shouldAnimateAmbient())) postInvalidateOnAnimation();
    }

    private void drawElectricalReading(Canvas canvas,float left,float top,float right,float bottom,String title,String value,float labelSize,float valueSize) {
        float width=right-left;
        labelSize=Math.min(labelSize,width/Math.max(1,measure(title,labelSize,NORMAL))*labelSize);
        valueSize=Math.min(valueSize,width/Math.max(1,measure(value,valueSize,BOLD))*valueSize);
        label(canvas,title,left,top+labelSize,labelSize,muted(),NORMAL,Paint.Align.LEFT);
        label(canvas,value,left,bottom-5,valueSize,ink(),BOLD,Paint.Align.LEFT);
    }

    /** Only an external illustration: no internal topology, cell count, temperature or flow direction is implied. */
    private void drawIllustrativeShell(Canvas canvas) {
        canvas.save();
        canvas.translate(floor.x(),floor.y()+12);
        canvas.rotate(-29);
        paint.setShader(floorGlow);
        paint.setStyle(Paint.Style.FILL);
        paint.setAlpha(palette.night ? 255 : 100);
        canvas.drawOval(-232,-24,232,24,paint);
        paint.setShader(null);
        canvas.restore();
        illustrativeShell.draw(canvas,tone(0xff1b2e3e,0xffb4c8d8),tone(0xff31485c,0xffe2edf3),tone(0xff91acc1,0xff7c99ad),1.2f);
        stroke(canvas,illustrativeShell.top,tone(0xff7b9cb7,0xfff6fbff),1.5f);
    }

    private void drawPortraitLoads(Canvas c,PortraitSchematicLayout.Box b,int active) {
        round(c,b.left,b.top,b.right,b.bottom,10,palette.surface,palette.line);
        String title=data.charging ? data.chargeTitle : I18n.t("Loads");
        float titleRoom=b.right-b.left-28;
        if (data.charging && !data.chargeEta.isEmpty()) {
            float etaSize=11.5f;
            label(c,data.chargeEta,b.right-14,b.top+21,etaSize,palette.good,NORMAL,Paint.Align.RIGHT);
            titleRoom-=measure(data.chargeEta,etaSize,NORMAL)+12;
        }
        float titleSize=Math.min(15,titleRoom/Math.max(1,measure(title,15,BOLD))*15);
        label(c,title,b.left+14,b.top+21,titleSize,data.charging?palette.good:ink(),BOLD,Paint.Align.LEFT);
        if(!data.charging) pill(c,data.loadsTitle,b.right-12,b.top+20,data.hvOn?active:muted(),data.hvOn);
        if(data.charging) {
            portraitRow(c,b,0,"SOC",data.socTarget,data.socProgress,palette.good);
            portraitRow(c,b,1,I18n.t("Added"),data.chargeAdded,-1,0);
            int row=2;
            if(data.loadShown[1]) portraitRow(c,b,row++,I18n.t(LOAD_NAMES[1]),data.loadPower[1],animShares[1],active);
            if(data.loadShown[2]) portraitRow(c,b,row,I18n.t(LOAD_NAMES[2]),data.loadPower[2],animShares[2],active);
        } else {
            for(int i=0,row=0;i<LOAD_NAMES.length;i++) if(data.loadShown[i])
                portraitRow(c,b,row++,I18n.t(LOAD_NAMES[i]),data.loadPower[i],animShares[i],active);
        }
    }

    private void portraitRow(Canvas c,PortraitSchematicLayout.Box b,int row,String title,String value,double share,int color) {
        float y=b.top+44+row*22;
        label(c,title,b.left+14,y,12.5f,muted(),NORMAL,Paint.Align.LEFT);
        label(c,value,b.right-14,y,17,ink(),BOLD,Paint.Align.RIGHT);
        if(Double.isFinite(share) && share>=0) {
            float left=b.left+14,right=b.right-14;
            round(c,left,y+4,right,y+5.5f,1,palette.line,0);
            round(c,left,y+4,left+(right-left)*(float)Math.min(1,share),y+5.5f,1,color,0);
        }
    }

    private void drawPortraitConverter(Canvas c,PortraitSchematicLayout.Box b) {
        round(c,b.left,b.top,b.right,b.bottom,10,palette.surface,palette.line);
        label(c,"DC-DC",b.left+12,b.top+18,14,ink(),BOLD,Paint.Align.LEFT);
        label(c,data.dcEfficiency,b.left+76,b.top+18,10,muted(),NORMAL,Paint.Align.LEFT);
        pill(c,I18n.t(data.dcState),b.right-12,b.top+18,data.dcOn?palette.good:muted(),data.dcOn);
        String[] heads={I18n.t("HV in"),I18n.t("12 V out")}, values={data.dcInPower,data.dcOutPower}, notes={data.dcInVA,data.dcOutVA};
        for(int i=0;i<2;i++) {
            float x=b.left+12+i*174;
            label(c,heads[i],x,b.top+35,10.5f,muted(),NORMAL,Paint.Align.LEFT);
            label(c,values[i],x,b.top+55,20,ink(),BOLD,Paint.Align.LEFT);
            label(c,notes[i],x,b.top+71,10.5f,muted(),NORMAL,Paint.Align.LEFT);
        }
    }

    private void drawPortraitLowVoltage(Canvas c,PortraitSchematicLayout.Box b) {
        round(c,b.left,b.top,b.right,b.bottom,10,palette.surface,palette.line);
        label(c,I18n.t("12 V battery"),b.left+12,b.top+19,14,ink(),BOLD,Paint.Align.LEFT);
        if(!UiFormat.MISSING.equals(data.lvState)) pill(c,I18n.t(data.lvState),b.right-12,b.top+18,data.dcOn?palette.good:muted(),data.dcOn);
        label(c,data.lvVoltage,b.left+12,b.top+53,24,bandInk(data.lvBand,ink()),BOLD,Paint.Align.LEFT);
        label(c,data.lvVoltNote,b.left+12,b.top+71,10.5f,muted(),NORMAL,Paint.Align.LEFT);
        if(data.showLvSoc) {
            label(c,"SOC",b.left+160,b.top+35,10.5f,muted(),NORMAL,Paint.Align.LEFT);
            label(c,data.lvSoc,b.left+160,b.top+57,21,ink(),BOLD,Paint.Align.LEFT);
            drawLvBattery(c,b.right-12,b.top+49,data.lvSocShare,data.dcOn);
        }
    }

    void setNight(boolean night) {
        if (palette.night == night) return;
        palette = UiPalette.of(night);
        retargetCells();
        invalidate();
    }

    int cardPage() { return pager.page(); }

    void restoreCardPage(int page) {
        pager.restore(page);
        invalidate();
    }

    @Override protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        if (compact) { drawPortrait(canvas); return; }
        Fit fit = fit(getWidth(),getHeight());
        if (fit.scale() <= 0) return;
        long now = SystemClock.uptimeMillis();
        motion.step(now);
        stepAmbient(now);
        canvas.save();
        canvas.translate(fit.offsetX(),fit.offsetY());
        canvas.scale(fit.scale(),fit.scale());
        canvas.clipRect(LEFT-sideOutset,-verticalOutset,LEFT+WIDTH+sideOutset,HEIGHT+verticalOutset);
        paint.setShader(palette.night ? nightPanel : dayPanel);
        round(canvas,LEFT-sideOutset,-verticalOutset,LEFT+WIDTH+sideOutset,HEIGHT+verticalOutset,12,palette.bgDeep,0);
        paint.setShader(null);
        round(canvas,LEFT-sideOutset,-verticalOutset,LEFT+WIDTH+sideOutset,HEIGHT+verticalOutset,12,0,tone(0x144cc9f0,palette.line));
        pager.step(now);
        drawSystem(canvas);
        canvas.save();
        canvas.translate(sideOutset, -verticalOutset);
        drawSwipeCard(canvas);
        canvas.restore();
        if (VehicleProfile.showsPackSchematic()) {
            drawPack(canvas,now);
            canvas.save();
            canvas.translate(-sideOutset, 0);
            drawLegendGroups(canvas);
            canvas.restore();
            for (DrawableSensor sensor : sensors) {
                if (sensor.sensor.number() <= data.sensorReadings.length) drawSensor(canvas,sensor);
            }
            drawSelection(canvas,now);
            drawTooltip(canvas);
        } else if (VehicleProfile.showsBasicPackElectricalReadings()) {
            drawIllustrativeShell(canvas);
            // Reuse the otherwise empty sensor-legend space; verified landscape packs retain their old layout.
            float x=HERO_L+16-sideOutset;
            drawElectricalReading(canvas,x,156,x+218,219,I18n.t("Pack voltage"),data.packVoltage,15,29);
            drawElectricalReading(canvas,x,238,x+218,301,I18n.t("Pack current"),data.packCurrent,15,29);
            drawElectricalReading(canvas,x,320,x+218,383,data.packPowerTitle,data.packPower,15,29);
            label(canvas,I18n.t("Battery pack illustration"),x+109,420,15,muted(),NORMAL,Paint.Align.CENTER);
            label(canvas,I18n.t("Internal data not reported"),x+109,440,13,muted(),NORMAL,Paint.Align.CENTER);
        } else {
            // Retain the original unsupported-profile placeholder outside the audited basic electrical route.
            round(canvas,210,169,690,270,17,palette.surface,muted());
            label(canvas,I18n.t("Internal pack layout unverified"),450,226,20,ink(),NORMAL,Paint.Align.CENTER);
        }
        canvas.restore();
        if (motion.moving() || motion.hovering() || pager.moving() || pager.dragging() || shouldAnimateAmbient()) postInvalidateOnAnimation();
    }

    /** Active pack energy tint: luminous emerald on charge/regen, electric cyan on discharge, sky-cyan on DC-DC/standby. */
    private int packEnergyColor() {
        if (data.charging || data.powerIn) return tone(0xff3ee07f, 0xff16a34a);
        if (data.hvOn) return tone(0xff4cc9f0, 0xff0284c7);
        return tone(0xff38bdf8, 0xff0ea5e9);
    }

    /**
     * The pack, back to front: atmospheric floor underglow & shadow, tray with its well and clips, then per module
     * (back first) the casing and its cell tiles, then the BMS block and the bus bars.
     */
    private void drawPack(Canvas canvas,long now) {
        int edge = tone(0x664cc9f0,0xff9fb2c6), glint = tone(0xffe3eef7,0xffffffff);
        float breath = shouldAnimateAmbient() ? 0.5f + 0.5f * (float) Math.sin(ambientPhase * Math.PI * 2.0) : 0.72f;
        int energyTint = packEnergyColor();
        boolean packFlow = data.streamLive && (data.hvOn || data.charging || data.dcOn);

        canvas.save();
        canvas.translate(floor.x(),floor.y()+12);
        canvas.rotate(-29);
        if (palette.night && data.streamLive) {
            paint.setShader(data.charging || data.powerIn ? auraGreen : data.hvOn ? auraCyan : auraStandby);
            paint.setStyle(Paint.Style.FILL);
            paint.setAlpha(Math.round((packFlow ? 165 : 105) + (packFlow ? 75 : 40) * breath));
            canvas.drawOval(-262,-38,262,38,paint);
            paint.setShader(null);
        }
        paint.setShader(floorGlow);
        paint.setStyle(Paint.Style.FILL);
        paint.setAlpha(palette.night ? 255 : 120);
        canvas.drawOval(-232,-24,232,24,paint);
        paint.setShader(null);
        canvas.restore();

        // tray: brushed frame, a darker recessed well, latches on the frame, a thin breathing lit rim
        int frame = tone(0xff1d2732,0xffe8eef4), frameEdge = tone(0xff3d4e60,0xffaebdcc);
        tray.draw(canvas,tone(0xff19222d,0xffc9d5e0),frame,frameEdge,.9f);
        fill(tone(0xff080d13,0xffd3dee7));
        canvas.drawPath(trayWell,paint);
        stroke(canvas,trayWell,tone(0xff2b3a49,0xffb9c8d5),.8f);
        fill(tone(0xff2f3e4d,0xffc3d0dc));
        canvas.drawPath(clips,paint);
        int rim = data.streamLive ? energyTint : tone(0xff4cc9f0,0xff8aa3ba);
        if (palette.night) {
            int rimGlowA = data.streamLive ? Math.round(78 + 56 * breath) : 0x59;
            glow.setColor((rim & 0xffffff) | (rimGlowA << 24));
            glow.setStrokeWidth(data.streamLive ? 4.8f : 4f);
            canvas.drawPath(trayRim,glow);
        }
        int rimStrokeA = data.streamLive ? tone(Math.round(150 + 55 * breath), 0xc8) : tone(0x99, 0xb3);
        stroke(canvas,trayRim,(rim & 0xffffff) | (rimStrokeA << 24),1.15f);

        boolean any = false;
        for (SchematicReadings.Band band : data.cellBands) any |= band != SchematicReadings.Band.WAIT;
        boolean illustrativeLive = !any && data.streamLive;
        int lit = any ? tone(0xff3ee07f,0xffffffff)
                : illustrativeLive ? energyTint : tone(0xff4a5a6e,0xffffffff);
        int casingWall = any ? tone(0xff0f1c17,0xffd2e6dd)
                : illustrativeLive ? (data.charging || data.powerIn ? tone(0xff0d1f18,0xffd2e8df) : tone(0xff0c1b26,0xffd1e3ef))
                : tone(0xff0f1c17,0xffd2e6dd);
        int casingTop = any ? tone(0xff030907,0xff7fa898)
                : illustrativeLive ? tone(0xff040c12,0xff86aec4) : tone(0xff030907,0xffaebccb);
        for (int m : MODULE_ORDER) {
            glow.setColor(tone(0x99000000,0x2e203a55)); // contact shadow where the casing meets the well
            glow.setStrokeWidth(5);
            canvas.drawPath(casings[m].foot,glow);
            casings[m].draw(canvas,casingWall,casingTop,0,0);
            casings[m].shadeWalls(canvas,tone(0x00000000,0x00ffffff),tone(0x47000000,0x1f203a55));
            if (palette.night && (any || illustrativeLive)) {
                int caseGlowA = any ? Math.round(92 + 36 * breath) : Math.round(62 + 52 * breath);
                glow.setColor((lit & 0xffffff) | (caseGlowA << 24));
                glow.setStrokeWidth(any ? 4.2f : 4.6f);
                canvas.drawPath(caseRims[m],glow);
            }
            int caseEdgeA = any ? tone(0xb3, 0xe6)
                    : illustrativeLive ? tone(Math.round(135 + 65 * breath), 0xd8) : tone(0x80, 0xe6);
            stroke(canvas,caseRims[m],(lit & 0xffffff) | (caseEdgeA << 24),palette.night ? 1.15f : 1.5f);
            for (int i : tileOrder) if (tileModule[i] == m) drawTile(canvas,i,now,illustrativeLive,energyTint,breath);
        }

        // after every module (the bus parts stop at y 94, short of the front modules' tiles) and before the housing,
        // which then hides the bars' start and the connector's lower part where they pass behind it
        drawBus(canvas,breath,packFlow);
        if (bms != null) drawBms(canvas,edge,glint,data.streamLive || any,breath,packFlow);
    }

    private int hvTopColor() { return tone(0xff3d2714,0xfff5a24c); }
    private int hvWallColor() { return tone(0xff2e1c0d,0xffe98a30); }
    private int hvEdgeColor() { return tone(0xccf59a42,0xffbc671e); }

    /** The bars with their lit top edges, travelling HV energy pulses, insulating holders, cover, and outer HV connector. */
    private void drawBus(Canvas c, float breath, boolean packFlow) {
        bar(c,busPlus,tone(0xffd8505b,0xfff2616b),tone(0xff7c2a33,0xffbf3f4b),busPlusLit,tone(0x99ffb3b8,0xccffd6d9));
        if (palette.night) {
            int busGlowA = packFlow ? Math.round(98 + 48 * breath) : 0x73;
            glow.setColor(0x00f2616b | (busGlowA << 24));
            glow.setStrokeWidth(packFlow ? 5.8f : 5f);
            c.drawPath(busPlusLit,glow);
        }
        bar(c,busMinus,tone(0xff354152,0xff3e5062),tone(0xff161c26,0xff222c38),busMinusLit,tone(0x738fa6c0,0x99ffffff));

        // Animated travelling luminous pulses along B+ (and subtle counter-glint on B-) while HV energy flows
        if (packFlow) {
            boolean intoPack = data.charging || data.powerIn;
            int pulseGlow = intoPack ? 0x003ee07f : 0x00ff7a84;
            int pulseCore = intoPack ? 0x00c8ffe0 : 0x00ffe5e8;
            drawBusPulses(c, busPlusStart, busPlusEnd, intoPack, pulseGlow, pulseCore, 3, 0.16f, 1f);
            drawBusPulses(c, busMinusStart, busMinusEnd, !intoPack, 0x004cc9f0, 0x00cfefff, 2, 0.12f, 0.45f);
        }

        int holderEdge = tone(0x734cc9f0,0xff35414e);
        for (int h = 0; h < holders.length; h++) {
            holders[h].draw(c,tone(0xff19212c,0xff526273),tone(0xff222c39,0xff667789),holderEdge,.7f);
            stroke(c,holderSlots[h],tone(0xff070b10,0xff3a4654),.9f);
        }
        hvPart(c,busCover,breath,packFlow);
        hvPart(c,hvOut,breath,packFlow);
    }

    /** Travelling luminous streaks gliding along a bus bar segment (zero per-frame allocation). */
    private void drawBusPulses(Canvas c, Point a, Point b, boolean forward, int glowRgb, int coreRgb,
                               int count, float segLen, float strength) {
        for (int i = 0; i < count; i++) {
            float head = (busPhase + i / (float) count) % 1f;
            float t0 = forward ? Math.max(0f, head - segLen) : Math.max(0f, 1f - head);
            float t1 = forward ? Math.min(1f, head) : Math.min(1f, 1f - head + segLen);
            if (t1 - t0 < 0.01f) continue;
            float mid = (t0 + t1) * 0.5f;
            float edgeFade = Math.min(1f, Math.min(mid, 1f - mid) * 7f);
            float x0 = a.x() + (b.x() - a.x()) * t0, y0 = a.y() + (b.y() - a.y()) * t0;
            float x1 = a.x() + (b.x() - a.x()) * t1, y1 = a.y() + (b.y() - a.y()) * t1;
            int gA = Math.min(255, Math.round((palette.night ? 185 : 130) * edgeFade * strength));
            glow.setColor(glowRgb | (gA << 24));
            glow.setStrokeWidth(6.5f);
            c.drawLine(x0, y0, x1, y1, glow);
            int cA = Math.min(255, Math.round((palette.night ? 240 : 210) * edgeFade * strength));
            pulsePaint.setColor(coreRgb | (cA << 24));
            pulsePaint.setStrokeWidth(2.1f);
            c.drawLine(x0, y0, x1, y1, pulsePaint);
        }
    }

    private void bar(Canvas c,Prism p,int top,int side,Path lit,int litColor) {
        fill(side);
        for (Path w : p.walls) c.drawPath(w,paint);
        fill(top);
        c.drawPath(p.top,paint);
        for (Path w : p.walls) stroke(c,w,mix(side,0xff000000,.35f),.5f);
        stroke(c,lit,litColor,.9f);
    }

    /** An orange high-voltage part: shaded walls, a lit edge (breathing neon at night when HV flows). */
    private void hvPart(Canvas c,Prism p,float breath,boolean packFlow) {
        p.draw(c,hvWallColor(),hvTopColor(),hvEdgeColor(),.8f);
        if (palette.night) {
            int hvGlowA = packFlow ? Math.round(72 + 52 * breath) : 0x47;
            glow.setColor(0x00f59a42 | (hvGlowA << 24));
            glow.setStrokeWidth(packFlow ? 5.2f : 4f);
            c.drawPath(p.top,glow);
        }
    }

    /** The connector's part on the lid: its top covers the whole block; a seam round it and a locking lever on top. */
    private void drawHvConnector(Canvas c,float breath,boolean packFlow) {
        hvPart(c,hvTop,breath,packFlow);
        stroke(c,hvSeam,tone(0xff140b04,0xffb35d17),.8f);
        hvLever.draw(c,tone(0xff24170b,0xffd0761f),tone(0xff2e1d0e,0xffe58a35),tone(0x99f59a42,0xffa95715),.6f);
        stroke(c,hvGrip,tone(0x80f5b070,0xccffffff),.8f);
    }

    /**
     * The connector plate on the housing's left wall and the four ports on it, drawn in the wall's plane: a raised plate
     * with screws, and per port a flange, a shaded cylinder out to the face on the anchor, a dark bore, a glint.
     */
    private void drawPorts(Canvas c) {
        int theme = palette.night ? 1 : 0;
        if (portShadeTheme != theme) {
            portShadeTheme = theme;
            float nx = -.705f * PORT_R, ny = .709f * PORT_R; // across the barrel, towards the light (upper left)
            for (int k = 0; k < PORTS.length; k++) {
                int color = ports[k].color();
                portShades[k] = new LinearGradient(-nx,-ny,nx,ny,new int[]{mix(color,0xff000000,.55f),mix(color,0xff000000,.18f),
                        mix(color,0xffffffff,.38f),mix(color,0xff000000,.1f)},new float[]{0,.42f,.8f,1},Shader.TileMode.CLAMP);
            }
        }
        c.save();
        c.translate(wallOrigin.x(),wallOrigin.y());
        c.concat(WALL);
        RectF p = portPlate;
        c.save();
        c.translate(1,.992f); // the plate's edge, one unit towards the wall: its top and far end show
        fill(tone(0xff2b3849,0xfff7f9fb));
        c.drawRoundRect(p,3,3,paint);
        c.restore();
        fill(tone(0xff0b1119,0xffc5d1dd));
        c.drawRoundRect(p,3,3,paint);
        outline(tone(0x594cc9f0,0xff8fa3b7),.6f);
        c.drawRoundRect(p,3,3,paint);
        for (int i = 0; i < 4; i++) {
            float u = i % 2 == 0 ? p.left + 3.6f : p.right - 3.6f, v = i < 2 ? p.top + 3.6f : p.bottom - 3.6f;
            circle(c,new Point(u,v),1.4f,tone(0xff3c4c60,0xffa3b4c5),tone(0xff070b10,0xff7c90a5),.4f);
        }
        for (int k = 0; k < PORTS.length; k++) {
            Sensor s = ports[k];
            float u = (s.anchor().x() - wallOrigin.x()) / 1.1f, v = (.62f * u - (s.anchor().y() - wallOrigin.y())) / 1.25f;
            drawPort(c,u,v,s.color(),k);
        }
        c.restore();
    }

    /** One port in the wall's plane (canvas already mapped): face centred on (u, v), its base PORT_LEN into the wall. */
    private void drawPort(Canvas c,float u,float v,int color,int k) {
        float r = PORT_R, bu = PORT_LEN, bv = .992f * PORT_LEN; // one unit into the wall is (+1, +0.992) here
        c.save();
        c.translate(u,v);
        fill(tone(0xff05080d,0xff98aabb)); // flange
        c.drawCircle(bu,bv,r+1.8f,paint);
        outline(tone(0x664cc9f0,0xff74889d),.5f);
        c.drawCircle(bu,bv,r+1.8f,paint);
        outline(color,2*r); // the barrel: a round-capped stroke is the cylinder's outline in this plane
        paint.setShader(portShades[k]);
        c.drawLine(bu,bv,0,0,paint);
        paint.setShader(null);
        fill(mix(color,0xffffffff,.24f));
        c.drawCircle(0,0,r,paint);
        outline(mix(color,0xff000000,.45f),.6f);
        c.drawCircle(0,0,r,paint);
        float bore = r * .56f;
        fill(tone(0xff04070b,0xff1c242e));
        c.drawCircle(0,0,bore,paint);
        outline(0x73ffffff,.6f); // the bore's far wall catches the light
        c.drawArc(-bore+.5f,-bore+.5f,bore-.5f,bore-.5f,-85,70,false,paint);
        outline(0xd9ffffff,.9f); // glint on the rim, towards the light
        c.drawArc(-r+.9f,-r+.9f,r-.9f,r-.9f,100,70,false,paint);
        c.restore();
    }

    /** The BMS housing: walls, brushed lid, finned inset, connector plate with the ports, breathing status light, HV connector. */
    private void drawBms(Canvas c,int edge,int glint,boolean live,float breath,boolean packFlow) {
        glow.setColor(tone(0x99000000,0x38203a55)); // contact shadow on the tray
        glow.setStrokeWidth(6);
        c.drawPath(bmsFoot,glow);
        bmsBody.drawWalls(c,tone(0xff1e2736,0xffd0dbe6));
        bmsBody.shadeWalls(c,tone(0x0fffffff,0x4dffffff),tone(0x59000000,0x2b203a55));
        for (Path wall : bmsBody.walls) stroke(c,wall,edge,.8f);
        drawPorts(c);
        paint.setShader(palette.night ? bmsLidNight : bmsLidDay);
        paint.setStyle(Paint.Style.FILL);
        c.drawPath(bmsBody.top,paint);
        paint.setShader(null);
        stroke(c,bmsBody.top,edge,.9f);
        fill(tone(0xff141b26,0xffd7e1ea));
        c.drawPath(bmsInset,paint);
        stroke(c,bmsFins,tone(0xff0a0e15,0xffb9c7d4),1.3f);
        c.save();
        c.translate(0,.9f);
        stroke(c,bmsFins,tone(0x1fffffff,0xccffffff),.7f); // the lit edge of each fin
        c.restore();
        stroke(c,bmsInset,tone(0x40a8c4dc,0xffa9bccd),.8f);
        stroke(c,bmsGlint,(glint & 0xffffff) | tone(0x99000000,0xe6000000),1.1f);
        stroke(c,bmsBevel,tone(0x2effffff,0xe6ffffff),1f);
        int led = live ? palette.good : tone(0xff4a5a6e,0xff9fb2c6);
        if (live) {
            int haloA = Math.round((palette.night ? 115 : 85) + 80 * breath);
            glow.setColor((led & 0xffffff) | (haloA << 24));
            glow.setStrokeWidth(5.5f + 2f * breath);
            c.drawCircle(bmsLed.x(),bmsLed.y(),2.4f + 1.4f * breath,glow);
        }
        circle(c,bmsLed,2.8f,live ? mix(led,0xffffffff,0.22f * breath) : led,tone(0xff0a0f17,0xffffffff),.8f);
        drawHvConnector(c,breath,packFlow);
    }

    /**
     * One cell tile. Night: a dark face lit by its band colour, a neon edge and a soft halo. When the car has no
     * per-cell bus (illustrative live mode), a smooth travelling holographic energy wave sweeps uniformly across
     * the pack in the active energy direction without mimicking per-cell voltage deltas.
     */
    private void drawTile(Canvas c,int i,long now,boolean illustrativeLive,int energyTint,float breath) {
        Prism t = tiles[i];
        SchematicReadings.Band band = i < data.cellBands.length ? data.cellBands[i] : SchematicReadings.Band.WAIT;
        boolean calm = band == SchematicReadings.Band.GOOD || band == SchematicReadings.Band.WAIT;
        int color = motion.color(i);
        float wave = 0f;
        if (illustrativeLive) {
            boolean intoPack = data.charging || data.powerIn;
            float dir = intoPack ? -1f : 1f; // wave flows far-end -> BMS on discharge, BMS -> far-end on charge/regen
            float raw = 0.5f + 0.5f * (float) Math.sin((tilePos[i] * 1.85f + dir * ambientPhase * 2f) * Math.PI);
            wave = raw * raw; // crisp travelling highlight crest
            float tintK = (palette.night ? 0.28f : 0.22f) + (palette.night ? 0.44f : 0.32f) * wave;
            color = mix(color, energyTint, tintK);
        }
        float lift = motion.offset(i,now);
        if (lift > .3f) {
            fill(dangers[i] ? (palette.danger & 0xffffff) | 0x66000000 : tone(0xcc000000,0x40000000));
            c.drawPath(t.foot,paint);
        }
        c.save();
        c.translate(0,-lift*1.25f); // iso(): one unit of height is 1.25 design px up
        if (palette.night) {
            int face = mix(color,0xff04100a,illustrativeLive ? (.78f - .16f * wave) : calm ? .74f : .45f);
            t.drawWalls(c,mix(color,0xff04100a,.6f));
            fill(face);
            c.drawPath(t.top,paint);
            int haloAlpha = illustrativeLive ? Math.round(28 + 46 * wave) : 0x33;
            stroke(c,t.top,(color & 0xffffff) | (haloAlpha << 24),illustrativeLive ? 3.8f : 3.6f);
            int edgeAlpha = illustrativeLive ? Math.round(145 + 100 * wave) : 0xff;
            stroke(c,t.top,(color & 0xffffff) | (edgeAlpha << 24),1.1f);
        } else {
            t.drawWalls(c,mix(color,0xffffffff,calm ? .45f : .2f));
            fill(mix(color,0xffffffff,illustrativeLive ? (.72f - .14f * wave) : calm ? .74f : .45f));
            c.drawPath(t.top,paint);
            stroke(c,t.top,mix(color,0xff1d4f3f,.3f) & 0xe6ffffff,.9f);
        }
        c.restore();
    }

    /** a blended towards b by k (0: a, 1: b), opaque. */
    private static int mix(int a,int b,float k) {
        int r = Math.round(((a >> 16) & 255) * (1-k) + ((b >> 16) & 255) * k);
        int g = Math.round(((a >> 8) & 255) * (1-k) + ((b >> 8) & 255) * k);
        int bl = Math.round((a & 255) * (1-k) + (b & 255) * k);
        return 0xff000000 | (r << 16) | (g << 8) | bl;
    }

    /** A latch on the tray frame: a small raised block centred on (x, y). */
    private void clip(float x,float y,float z) {
        Path p = new Prism(oct(x-7,y-2.5f,14,5,1.2f),z,z+1.5f).top;
        clips.addPath(p);
    }

    /** A w x h rectangle in plan with its corners cut by {@code cut}, clockwise from the back edge. */
    private static float[][] oct(float x,float y,float w,float h,float cut) {
        float x1 = x + w, y1 = y + h;
        return new float[][]{{x+cut,y},{x1-cut,y},{x1,y+cut},{x1,y1-cut},{x1-cut,y1},{x+cut,y1},{x,y1-cut},{x,y+cut}};
    }

    /** New lift and colour targets from the current readings; the ripple starts at the most deviating cell. */
    private void retargetCells() {
        double median = data.extremes.median();
        int hot = 0;
        double worst = -1;
        for (int i = 0; i < lifts.length; i++) {
            if (i >= data.cellBands.length) { lifts[i] = 0; liftColors[i] = cellColor(SchematicReadings.Band.WAIT); dangers[i] = false; continue; }
            SchematicReadings.Band band = data.cellBands[i];
            double deviation = data.cells[i] - median;
            lifts[i] = CellMotion.lift(band,deviation);
            liftColors[i] = cellColor(band);
            dangers[i] = band == SchematicReadings.Band.DANGER;
            if (Double.isFinite(deviation) && Math.abs(deviation) > worst) { worst = Math.abs(deviation); hot = i; }
        }
        motion.retarget(lifts,liftColors,dangers,hot,SystemClock.uptimeMillis());
    }

    /** Small rotating arc while the BECM SOH read runs (about 1-2 s); keeps animating only while shown. */
    private void spinner(Canvas canvas, float cx, float cy, float r) {
        float sweep = (android.os.SystemClock.uptimeMillis() % 900L) * 360f / 900f;
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeWidth(3f);
        paint.setStrokeCap(Paint.Cap.ROUND);
        paint.setColor(muted());
        paint.setAlpha(70);
        canvas.drawCircle(cx,cy,r,paint);
        paint.setColor(tone(NIGHT_ACCENT,palette.accent));
        canvas.drawArc(cx-r,cy-r,cx+r,cy+r,sweep,100f,false,paint);
        paint.setStrokeCap(Paint.Cap.BUTT);
        paint.setStyle(Paint.Style.FILL);
        postInvalidateOnAnimation();
    }

    // Layout 2026-11-19 (design units, wires in SchematicGeometry.flowPath): HV pack card + SOC graph top-left with the
    // sensor legend under it; swipe card, Loads, and 12 V on the right sharing one left edge; DC-DC under the pack.
    // HERO_R widened slightly (390 -> 414) so the SOC trend header has clean breathing room even in English charging mode
    // while staying >44 design units clear of the 3D pack's back edge at zero outset.
    private static final float HERO_L = -92, HERO_T = 6, HERO_R = 414, HERO_B = 127, RIGHT = 1278;
    // right column (2026-12-01, owner: more room for the range card): swipe card 8..128, Loads 148..340 (rows 36
    // apart; still crossing the pack wire at 192 and the inlet wire at 298), DC-DC and 12 V 352..452 around the wires at 392
    private static final float SWIPE_L = 884, SWIPE_T = 8, SWIPE_R = RIGHT, SWIPE_B = 128, DOTS_Y = 136;
    private static final float LOADS_L = 884, LOADS_T = 148, LOADS_B = 340, LOAD_ROW = 36, LOAD_FIRST = 58;
    private static final float INLET_L = 696, INLET_R = 856, INLET_T = 274, INLET_B = 322;
    // DC-DC and 12 V (2026-12-01, owner: too tall, the 12 V card too loose): two compact rows, centred on the wires at 392
    private static final float LOW_T = 352, LOW_B = 452, DC_L = 574, DC_R = 856, LV_L = 884;
    private static final float SPARK_L = HERO_L + 277, SPARK_R = HERO_R - 16, SPARK_T = HERO_T + 46, SPARK_B = HERO_B - 26;

    void setTrend(SocTrend trend) {
        this.trend = trend;
        invalidate();
    }

    private void drawSystem(Canvas canvas) {
        int dim = tone(0x804cc9f0,0xff8298af), active = tone(NIGHT_ACCENT,palette.accent);
        int flowColor = data.charging ? palette.good : active;
        boolean[] enabled = {data.hvOn || data.charging,data.dcOn,data.dcOn,data.charging};
        boolean inletOn = data.inlet != SchematicReadings.INLET_NONE, v2l = data.inlet == SchematicReadings.INLET_V2L;
        int inletColor = v2l ? SchematicReadings.V2L_BLUE : palette.good;
        enabled[3] = inletOn;
        for (int i = 0; VehicleProfile.showsPackSchematic() && i < flows.length; i++) {
            if (i == 3 && !inletOn) continue; // no plug icon, no inlet wire
            paint.setPathEffect(enabled[i] ? null : DASH);
            stroke(canvas,flows[i],enabled[i] ? (i == 3 ? inletColor : i == 0 && data.charging ? palette.good : active) : dim,2.5f);
            paint.setPathEffect(null);
            float[] xy = flowPaths[i];
            int port = !enabled[i] ? dim : i == 3 ? inletColor : flowColor;
            circle(canvas,new Point(xy[0],xy[1]),4,port,0,0);
            circle(canvas,new Point(xy[xy.length-2],xy[xy.length-1]),4,port,0,0);
        }

        drawHero(canvas, active, flowColor);
        drawLoads(canvas, active, v2l, inletColor);
        if (inletOn) drawInlet(canvas,inletColor,data.inlet == SchematicReadings.INLET_DC);
        drawConverter(canvas);
        canvas.save();
        canvas.translate(0, verticalOutset);
        drawLowVoltage(canvas);
        canvas.restore();
    }

    private void drawHero(Canvas canvas, int active, int flowColor) {
        // HV pack: SOC, SOH, power line, SOC graph. No card box: its border ran 8 units inside the panel's own and
        // never lined up with it (owner, 2026-12-01); the figures sit straight on the panel.
        canvas.save();
        canvas.translate(-sideOutset, -verticalOutset);
        float hx = HERO_L + 16;
        title(canvas,I18n.t("HV pack"),hx,HERO_T+25);
        float tagX = hx + measure(I18n.t("HV pack"),18,BOLD) + 10;
        label(canvas,data.packTag,tagX,HERO_T+25,13,muted(),NORMAL,Paint.Align.LEFT);
        if (!data.driveModeBadge.isEmpty()) {
            float badgeRight = SPARK_L - 20;
            float badgeW = measure(data.driveModeBadge, 11.5f, BOLD) + 16;
            if (badgeRight - badgeW > tagX + measure(data.packTag, 13, NORMAL) + 8) {
                round(canvas, badgeRight - badgeW, HERO_T + 10, badgeRight, HERO_T + 29, 9.5f,
                        (active & 0xffffff) | tone(0x20000000, 0x16000000), (active & 0xffffff) | tone(0x66000000, 0x44000000));
                label(canvas, data.driveModeBadge, badgeRight - badgeW / 2f, HERO_T + 23.5f, 11.5f, active, BOLD, Paint.Align.CENTER);
            }
        }
        Typeface socFont = palette.night ? LIGHT : BOLD;
        label(canvas,data.soc,hx,HERO_T+82,46,ink(),socFont,Paint.Align.LEFT);
        float sep = hx + 150;
        if (data.showSoh) {
            round(canvas,sep,HERO_T+44,sep+1.5f,HERO_T+84,0,tone(0x404cc9f0,palette.line),0);
            label(canvas,"SOH",sep+12,HERO_T+52,12,kicker(),MONO,Paint.Align.LEFT);
            if (data.sohReading) spinner(canvas,sep+24,HERO_T+70,11);
            else label(canvas,data.soh,sep+12,HERO_T+82,22,ink(),BOLD,Paint.Align.LEFT);
        }
        if (!VehicleProfile.showsBasicPackElectricalReadings())
            label(canvas,data.powerLine,hx,HERO_B-13,15,data.powerIn ? palette.good : tone(NIGHT_ACCENT,ink()),BOLD,Paint.Align.LEFT);
        round(canvas,SPARK_L-12,HERO_T+14,SPARK_L-11,HERO_B-14,0,tone(0x214cc9f0,palette.line),0);
        drawTrend(canvas,flowColor);
        canvas.restore();

    }

    private void drawLoads(Canvas canvas, int active, boolean v2l, int inletColor) {
        // Loads, or the charge in progress
        canvas.save();
        canvas.translate(sideOutset, 0);
        node(canvas,LOADS_L,LOADS_T-verticalOutset,RIGHT,LOADS_B+verticalOutset,data.charging ? palette.good : v2l ? inletColor : 0);
        float lx = LOADS_L + 16, rx = RIGHT - 16;
        if (data.charging) {
            label(canvas,data.chargeTitle,lx,LOADS_T+27-verticalOutset,18,palette.good,BOLD,Paint.Align.LEFT);
            if (!data.chargeEta.isEmpty()) pill(canvas,data.chargeEta,rx,LOADS_T+26-verticalOutset,palette.good,true);
            row(canvas,"SOC",data.socTarget,loadRowY(0),data.socProgress,palette.good);
            row(canvas,I18n.t("Added"),data.chargeAdded,loadRowY(1),-1,0);
            if (data.loadShown[1]) row(canvas,I18n.t(LOAD_NAMES[1]),data.loadPower[1],loadRowY(2),animShares[1],active);
            if (data.loadShown[2]) row(canvas,I18n.t(LOAD_NAMES[2]),data.loadPower[2],loadRowY(3),animShares[2],active);
        } else {
            if (v2l) label(canvas,data.loadsTitle,lx,LOADS_T+27-verticalOutset,18,inletColor,BOLD,Paint.Align.LEFT);
            else {
                title(canvas,I18n.t("Loads"),lx,LOADS_T+27-verticalOutset);
                pill(canvas,data.loadsTitle,rx,LOADS_T+26-verticalOutset,data.hvOn ? active : muted(),data.hvOn);
            }
            for (int i = 0, k = 0; i < LOAD_NAMES.length; i++) {
                if (!data.loadShown[i]) continue; // a load the car does not give is left out, the rows close up
                row(canvas,I18n.t(LOAD_NAMES[i]),data.loadPower[i],loadRowY(k++),animShares[i],active);
            }
        }
        canvas.restore();

    }

    private void drawConverter(Canvas canvas) {
        // DC-DC and the 12 V battery
        canvas.save();
        canvas.translate(0, verticalOutset);
        node(canvas,DC_L,LOW_T,DC_R,LOW_B);
        title(canvas,"DC-DC",DC_L+16,LOW_T+26);
        label(canvas,data.dcEfficiency,DC_L+28+measure("DC-DC",18,BOLD),LOW_T+26,13,muted(),NORMAL,Paint.Align.LEFT);
        pill(canvas,I18n.t(data.dcState),DC_R-16,LOW_T+25,data.dcOn ? palette.good : muted(),data.dcOn);
        // two columns, HV in -> 12 V out: power (volts x amps) over the volts and amps it comes from
        float colA = DC_L + 16, colB = DC_L + 162, mid = (DC_L + 16 + colB) / 2f + 58;
        figure(canvas,colA,I18n.t("HV in"),data.dcInPower,data.dcInVA,ink());
        label(canvas,"\u2192",mid,LOW_T+73,16,muted(),NORMAL,Paint.Align.CENTER);
        figure(canvas,colB,I18n.t("12 V out"),data.dcOutPower,data.dcOutVA,ink());
        canvas.restore();
    }

    private void drawLowVoltage(Canvas canvas) {
        canvas.save();
        canvas.translate(sideOutset, 0);
        node(canvas,LV_L,LOW_T,RIGHT,LOW_B);
        title(canvas,I18n.t("12 V battery"),LV_L+16,LOW_T+26);
        boolean lvCharging = "charging".equals(data.lvState);
        if (!UiFormat.MISSING.equals(data.lvState)) pill(canvas,I18n.t(data.lvState),RIGHT-16,LOW_T+25,lvCharging ? palette.good : muted(),lvCharging);
        // voltage and SOC with where each comes from, and a battery filled to the SOC
        figure(canvas,LV_L+16,I18n.t("Voltage"),data.lvVoltage,data.lvVoltNote,bandInk(data.lvBand,ink()));
        if (data.showLvSoc) {
            figure(canvas,LV_L+146,"SOC",data.lvSoc,I18n.t("battery sensor"),ink());
            drawLvBattery(canvas,LV_GLYPH_RIGHT,LV_GLYPH_CY,data.lvSocShare,lvCharging);
        }
        canvas.restore();
    }

    private float loadRowY(int row) {
        return LOADS_T + LOAD_FIRST + row * LOAD_ROW + verticalOutset * (2 * row / 3f - 1);
    }

    /** A small label, a figure under it and a note under that: one column of the DC-DC and 12 V cards. */
    private void figure(Canvas c,float x,String head,String main,String sub,int color) {
        label(c,head,x,LOW_T+50,12,muted(),NORMAL,Paint.Align.LEFT);
        label(c,main,x,LOW_T+75,20,color,BOLD,Paint.Align.LEFT);
        label(c,sub,x,LOW_T+93,12,muted(),NORMAL,Paint.Align.LEFT);
    }

    static final float LV_GLYPH_W = 46, LV_GLYPH_H = 22, LV_GLYPH_RIGHT = RIGHT - 16, LV_GLYPH_CY = LOW_T + 66;

    /**
     * The 12 V battery glyph's body in this view's pixels, so the capacity battery under the drawing can line up with it
     * (owner, 2026-12-01); empty before the first layout.
     */
    RectF lvGlyphBounds() {
        RectF r = new RectF();
        if (getWidth() == 0) return r;
        Fit fit = fit(getWidth(),getHeight());
        float l = LV_GLYPH_RIGHT + sideOutset - LV_GLYPH_W - 4, t = LV_GLYPH_CY - LV_GLYPH_H / 2 + verticalOutset;
        r.set(fit.x(l),fit.y(t),fit.x(l + LV_GLYPH_W),fit.y(t + LV_GLYPH_H));
        return r;
    }

    /**
     * A 12 V battery glyph (body 46 x 22 and a terminal) ending at {@code right}, centred on {@code cy}, filled to
     * {@code share}; always green, so it stays apart from the blue capacity battery under the drawing.
     */
    private void drawLvBattery(Canvas c,float right,float cy,double share,boolean charging) {
        float w = LV_GLYPH_W, h = LV_GLYPH_H, l = right - w - 4, t = cy - h / 2;
        int edge = tone(0x8c9aa7bd,palette.muted), fill = palette.good;
        round(c,l,t,l + w,t + h,5,0,edge);
        round(c,l + w,cy - 5,l + w + 4,cy + 5,1.5f,edge,0);
        if (Double.isFinite(share) && share > 0) round(c,l + 3,t + 3,l + 3 + (w - 6) * (float) Math.min(1,share),t + h - 3,3,fill,0);
    }

    /** A state pill ending at {@code right}, text baseline {@code y}; filled tints it with {@code color}. */
    private void pill(Canvas c,String text,float right,float y,int color,boolean filled) {
        if (text == null || text.isEmpty()) return;
        float w = measure(text,13,BOLD) + 22;
        round(c,right-w,y-17,right,y+6,11.5f,filled ? (color & 0xffffff) | tone(0x24000000,0x1c000000) : tone(0xff0d1a26,0xfff0f5fa),
                filled ? color : tone(0x384cc9f0,palette.line));
        label(c,text,right-w/2,y-1,13,color,BOLD,Paint.Align.CENTER);
    }

    /** Swipe card above Loads: three pages on one strip, clipped to the card; dots under it show the page. */
    private void drawSwipeCard(Canvas c) {
        float w = SWIPE_R - SWIPE_L, offset = pager.offset();
        c.save();
        swipeClip.rewind();
        swipeClip.addRoundRect(SWIPE_L,SWIPE_T-2,SWIPE_R,SWIPE_B+2,14,14,Path.Direction.CW);
        c.clipPath(swipeClip);
        for (int i = 0; i < PAGES.length; i++) {
            float dx = i * w + offset;
            if (dx <= -w || dx >= w) continue;
            c.save();
            c.translate(dx,0);
            node(c,SWIPE_L,SWIPE_T,SWIPE_R,SWIPE_B);
            boolean hybridPage3 = i == 2 && data.highCell == 0 && data.hotSensor == 0 && data.coolSensor == 0 && data.hasHybridEnv;
            title(c,i == 1 ? data.packPowerTitle : I18n.t(hybridPage3 ? "Trip & env" : PAGES[i]),SWIPE_L+16,SWIPE_T+27);
            if (i == 0) drawRangePage(c);
            else if (i == 1) drawPowerPage(c);
            else drawExtremesPage(c);
            c.restore();
        }
        c.restore();
        float at = -offset / w, mid = (SWIPE_L + SWIPE_R) / 2;
        for (int i = 0; i < PAGES.length; i++) {
            float k = Math.max(0,1 - Math.abs(at - i));
            fill(k > .5f ? tone(NIGHT_ACCENT,palette.accent) : muted());
            paint.setAlpha((int) (255 * (.35f + .65f * k)));
            c.drawCircle(mid + (i - (PAGES.length - 1) / 2f) * 14,DOTS_Y,2.6f + 1.2f * k,paint);
        }
    }

    private static final String[] RANGE_VIEW_NAMES = {"Rated","Dynamic","Real"};
    private static String rangeViewName(int index) {
        return I18n.t(RANGE_VIEW_NAMES[index]);
    }

    private static final String RANGE_VIEW_KEY = "rangeView";
    /** The driver's pick (SchematicData.RANGE_*_VIEW), -1 = follow the car's display mode. Kept in the app only. */
    private int rangeView = -2;
    private final RectF[] rangeSegments = {new RectF(),new RectF(),new RectF()};

    private int rangeView() {
        if (rangeView == -2) rangeView = getContext().getSharedPreferences("battery_ui",Context.MODE_PRIVATE).getInt(RANGE_VIEW_KEY,-1);
        int view = rangeView >= 0 && rangeView < 3 ? rangeView : data.rangeAuto;
        if (data.rangeShown[view]) return view;
        // a view left out (nothing for it now): the car's own, else the first one shown
        if (data.rangeShown[data.rangeAuto]) return data.rangeAuto;
        for (int i = 0; i < 3; i++) if (data.rangeShown[i]) return i;
        return SchematicData.RANGE_REAL_VIEW;
    }

    private void pickRangeView(int view) {
        rangeView = view == data.rangeAuto ? -1 : view;
        getContext().getSharedPreferences("battery_ui",Context.MODE_PRIVATE).edit().putInt(RANGE_VIEW_KEY,rangeView).apply();
        announceForAccessibility(rangeViewName(view));
        invalidate();
    }

    private void drawRangePage(Canvas c) {
        float l = SWIPE_L, t = SWIPE_T, r = SWIPE_R, b = SWIPE_B;
        int view = rangeView(), accent = tone(NIGHT_ACCENT,palette.accent);
        // rated / dynamic / real: tap to switch; the dot marks the one the car itself shows
        float x = r - 16;
        for (int i = 2; i >= 0; i--) {
            RectF seg = rangeSegments[i];
            if (!data.rangeShown[i]) { seg.setEmpty(); continue; }
            String name = rangeViewName(i);
            float w = measure(name,12,BOLD) + 18;
            seg.set(x - w,t + 11,x,t + 33);
            boolean on = i == view;
            round(c,seg.left,seg.top,seg.right,seg.bottom,11,on ? (accent & 0xffffff) | tone(0x33000000,0x24000000) : 0,
                    on ? accent : tone(0x384cc9f0,palette.line));
            label(c,name,seg.centerX(),seg.bottom - 7,12,on ? accent : muted(),BOLD,Paint.Align.CENTER);
            if (i == data.rangeAuto && i != SchematicData.RANGE_REAL_VIEW) {
                fill(accent);
                c.drawCircle(seg.right - 4,seg.top + 4,2.2f,paint);
            }
            x = seg.left - 4;
        }
        label(c,data.rangeNotes[view],l + 16,t + 48,11,muted(),NORMAL,Paint.Align.LEFT);
        Typeface big = palette.night ? LIGHT : BOLD;
        String value = data.rangeValues[view];
        boolean number = value.matches("[\u2248 0-9]+");
        float size = number ? 40 : 28;
        label(c,value,l+16,t+88,size,ink(),big,Paint.Align.LEFT);
        if (number) label(c,"km",l+22+measure(value,size,big),t+87,16,muted(),NORMAL,Paint.Align.LEFT);
        // right half: this view's full-charge range, or on PHEVs when full-charge range is absent, real combined + fuel range
        float sx = l + 190;
        round(c,sx-14,t+42,sx-12.5f,t+92,0,tone(0x214cc9f0,palette.line),0);
        boolean hybridFallback = UiFormat.MISSING.equals(data.rangeFull[view]) && Double.isFinite(data.combinedRangeKm) && data.combinedRangeKm > 0;
        if (hybridFallback) {
            label(c,I18n.t("Combined range"),sx,t+54,13,muted(),NORMAL,Paint.Align.LEFT);
            value(c,UiFormat.fixed(data.combinedRangeKm,0," km"),r-16,t+54);
            round(c,sx,t+64,r-16,t+68,2,track(),0);
            double evNow = SchematicData.rangeNumber(data.rangeValues[view]);
            if (!Double.isFinite(evNow) && Double.isFinite(data.fuelRangeKm)) evNow = Math.max(0, data.combinedRangeKm - data.fuelRangeKm);
            float barW = r - 16 - sx;
            float evShare = Double.isFinite(evNow) ? (float) Math.max(0, Math.min(1, evNow / data.combinedRangeKm)) : 0f;
            float fuelShare = Double.isFinite(data.fuelRangeKm) ? (float) Math.max(0, Math.min(1 - evShare, data.fuelRangeKm / data.combinedRangeKm)) : 0f;
            if (evShare > 0) round(c,sx,t+64,sx + barW * evShare,t+68,2,accent,0);
            if (fuelShare > 0) round(c,sx + barW * evShare + (evShare > 0 ? 1.5f : 0),t+64,
                    sx + barW * Math.min(1f, evShare + fuelShare),t+68,2,tone(0xfff59e0b,0xffd97706),0);
            String note = Double.isFinite(data.fuelRangeKm)
                    ? I18n.t("Fuel") + " " + UiFormat.fixed(data.fuelRangeKm,0," km")
                    + (Double.isFinite(data.fuelPct) ? " \u00b7 " + UiFormat.fixed(data.fuelPct,0," %") : "")
                    : Double.isFinite(data.fuelPct) ? I18n.t("Fuel") + " " + UiFormat.fixed(data.fuelPct,0," %") : "";
            label(c,note,sx,t+86,12,muted(),NORMAL,Paint.Align.LEFT);
        } else {
            label(c,I18n.t("Full-charge range"),sx,t+54,13,muted(),NORMAL,Paint.Align.LEFT);
            value(c,data.rangeFull[view],r-16,t+54);
            round(c,sx,t+64,r-16,t+68,2,track(),0);
            double share = data.rangeShare[view];
            if (Double.isFinite(share)) {
                float fillShare = shouldAnimateAmbient() ? animRangeShare : (float) share;
                round(c,sx,t+64,sx+(r-16-sx)*Math.max(0f,Math.min(1f,fillShare)),t+68,2,accent,0);
            }
            label(c,data.rangeFullNotes[view],sx,t+86,12,muted(),NORMAL,Paint.Align.LEFT);
        }
        // the three views side by side, so a glance compares them without switching
        round(c,l+16,b-27,r-16,b-26,0,tone(0x1a4cc9f0,palette.line),0);
        int shownViews = 0;
        for (boolean on : data.rangeShown) if (on) shownViews++;
        float cw = (r - l - 32) / Math.max(1, shownViews);
        for (int i = 0, k = 0; i < 3; i++) {
            if (!data.rangeShown[i]) continue;
            float cx = l + 16 + k++ * cw;
            label(c,rangeViewName(i),cx,b-9,12,i == view ? accent : muted(),i == view ? BOLD : NORMAL,Paint.Align.LEFT);
            String v = data.rangeValues[i];
            label(c,v.matches("[\u2248 0-9]+") ? v + " km" : v,cx + measure(rangeViewName(i),12,BOLD) + 8,b-9,13,
                    i == view ? ink() : muted(),BOLD,Paint.Align.LEFT);
        }
    }

    private void drawPowerPage(Canvas c) {
        float l = SWIPE_L, r = SWIPE_R, b = SWIPE_B, t = SWIPE_T;
        int accent = tone(NIGHT_ACCENT,palette.accent);
        String state = data.powerState;
        boolean green = "Charging".equals(state) || "Regen".equals(state);
        pill(c,I18n.t(state),r-16,t+26,green ? palette.good : "In use".equals(state) ? accent : muted(),green || "In use".equals(state));
        Typeface big = palette.night ? LIGHT : BOLD;
        boolean in = VehicleProfile.hasVerifiedCurrentDirection() && data.packKw <= -.05;
        label(c,data.packVA,l+16,t+50,13,muted(),NORMAL,Paint.Align.LEFT);
        label(c,data.packKwText,l+16,b-22,34,in ? palette.good : ink(),big,Paint.Align.LEFT);
        label(c,"kW",l+22+measure(data.packKwText,34,big),b-23,15,muted(),NORMAL,Paint.Align.LEFT);
        if (!VehicleProfile.hasVerifiedCurrentDirection()) return;
        // one bar on one kW scale: up to REGEN_KW back into the pack on the left, DRIVE_KW out on the right
        float bl = l + 150, br = r - 16, zero = bl + (br - bl) * REGEN_KW / (REGEN_KW + DRIVE_KW), y = b - 34;
        round(c,bl,y-3,br,y+3,3,track(),0);
        double kwDraw = shouldAnimateAmbient() ? animPackKw : data.packKw;
        if (Double.isFinite(kwDraw) && Math.abs(kwDraw) >= .05) {
            int barCol = kwDraw > 0 ? accent : palette.good;
            float x = kwDraw > 0 ? zero + (br - zero) * (float) Math.min(1,kwDraw / DRIVE_KW)
                    : zero - (zero - bl) * (float) Math.min(1,-kwDraw / REGEN_KW);
            round(c,Math.min(x,zero),y-3,Math.max(x,zero),y+3,3,barCol,0);
            if (palette.night) {
                glow.setColor((barCol & 0xffffff) | 0x99000000);
                glow.setStrokeWidth(5f);
                c.drawCircle(x, y, 2.5f, glow);
            }
            circle(c, new Point(x, y), 3f, mix(barCol, 0xffffffff, 0.45f), 0, 0);
        }
        round(c,zero-.75f,y-8,zero+.75f,y+8,0,muted(),0);
        label(c,I18n.t(data.charging ? "Into pack" : "Regen"),bl,y-10,11.5f,muted(),NORMAL,Paint.Align.LEFT);
        label(c,I18n.t("Drive"),br,y-10,11.5f,muted(),NORMAL,Paint.Align.RIGHT);
        label(c,String.valueOf(REGEN_KW),bl,y+18,11,muted(),NORMAL,Paint.Align.LEFT);
        label(c,"0",zero,y+18,11,muted(),NORMAL,Paint.Align.CENTER);
        label(c,String.valueOf(DRIVE_KW),br,y+18,11,muted(),NORMAL,Paint.Align.RIGHT);
    }

    private void drawExtremesPage(Canvas c) {
        float l = SWIPE_L, t = SWIPE_T, col = (SWIPE_R - SWIPE_L - 32) / 3;
        int hot = data.hotSensor, cool = data.coolSensor;
        if (data.highCell == 0 && hot == 0 && cool == 0 && data.hasHybridEnv) {
            String elcVal = Double.isFinite(data.tripAvgElc) ? UiFormat.fixed(data.tripAvgElc, 1, "") : UiFormat.MISSING;
            String elcSub = "kWh/100km";
            extreme(c, l + 16, I18n.t("Car avg use"), elcVal, elcSub, ink());
            String envVal = Double.isFinite(data.cabinTempC) || Double.isFinite(data.ambientTempC)
                    ? (Double.isFinite(data.cabinTempC) ? UiFormat.fixed(data.cabinTempC, 0, "\u00b0") : UiFormat.MISSING)
                    + " / " + (Double.isFinite(data.ambientTempC) ? UiFormat.fixed(data.ambientTempC, 0, "\u00b0") : UiFormat.MISSING)
                    : UiFormat.MISSING;
            String envSub = data.safetyLabel.isEmpty() ? I18n.t("Cabin / Ambient") : I18n.t("Battery") + " " + data.safetyLabel;
            extreme(c, l + 16 + col, I18n.t("Cabin / Ambient"), envVal, envSub, ink());
            String drvVal = Double.isFinite(data.energyDrivingPct) ? UiFormat.fixed(data.energyDrivingPct, 0, " %") : UiFormat.MISSING;
            String drvSub = Double.isFinite(data.energyClimatePct) ? I18n.t("Climate") + " " + UiFormat.fixed(data.energyClimatePct, 0, "%")
                    + (Double.isFinite(data.energyOtherPct) ? " \u00b7 " + I18n.t("Other") + " " + UiFormat.fixed(data.energyOtherPct, 0, "%") : "")
                    : I18n.t("Energy split");
            extreme(c, l + 16 + 2 * col, I18n.t("Driving share"), drvVal, drvSub, tone(NIGHT_ACCENT, palette.accent));
            return;
        }
        extreme(c,l+16,"\u25b2 " + I18n.t("Highest cell"),data.highCellV,data.highCell == 0 ? I18n.t("cell") + " --" : I18n.t("cell") + " #" + data.highCell,ink());
        extreme(c,l+16+col,"\u25b2 " + I18n.t("Hottest"),hot == 0 ? UiFormat.MISSING : data.sensorReadings[hot-1] + "C",
                hot == 0 ? I18n.t("sensor") + " --" : "S" + hot + " \u00b7 " + sensorName(hot),hot == 0 ? ink() : bandInk(data.sensorBands[hot-1],ink()));
        extreme(c,l+16+2*col,"\u25bc " + I18n.t("Coolest"),cool == 0 ? UiFormat.MISSING : data.sensorReadings[cool-1] + "C",
                cool == 0 ? I18n.t("sensor") + " --" : "S" + cool + " \u00b7 " + sensorName(cool),ink());
    }

    private void extreme(Canvas c,float x,String head,String main,String sub,int color) {
        label(c,head,x,SWIPE_T+52,12,muted(),NORMAL,Paint.Align.LEFT);
        label(c,main,x,SWIPE_T+82,22,color,BOLD,Paint.Align.LEFT);
        label(c,sub,x,SWIPE_T+104,12,muted(),NORMAL,Paint.Align.LEFT);
    }

    private String sensorName(int number) {
        if (!data.namedSensors) return "S" + number;
        for (DrawableSensor d : sensors) if (d.sensor.number() == number) return I18n.t(d.sensor.name());
        return "";
    }

    private int track() { return tone(0x1f4cc9f0,0xffdce6f0); }

    /** The plug badge left of the Loads card: AC Type 2 or CCS2 icon with its power; green in, blue out (V2L). */
    private void drawInlet(Canvas c,int color,boolean ccs2) {
        round(c,INLET_L,INLET_T,INLET_R,INLET_B,12,(color & 0x00ffffff) | 0x1c000000,color);
        float cx = INLET_L + 23, cy = (INLET_T + INLET_B) / 2f;
        c.save();
        c.translate(cx,cy);
        float k = .58f;
        c.scale(k,k);
        c.translate(-30,ccs2 ? -34 : -32);
        outline(color,3);
        c.drawPath(ccs2 ? CCS2_SHELL : TYPE2_SHELL,paint);
        fill(color);
        float[][] pins = ccs2 ? CCS2_PINS : TYPE2_PINS;
        for (float[] p : pins) c.drawCircle(p[0],p[1],p[2],paint);
        c.restore();
        label(c,data.inletName,INLET_L+45,cy-4,14,color,BOLD,Paint.Align.LEFT);
        label(c,data.inletValue,INLET_L+45,cy+14,12,color,NORMAL,Paint.Align.LEFT);
    }

    // connector faces in a 60-unit box: Type 2 (flat top, 7 pins); CCS2 (Type 2 signal half over two DC pins)
    private static final Path TYPE2_SHELL = new Path(), CCS2_SHELL = new Path();
    private static final float[][] TYPE2_PINS = {{23,21,2.6f},{37,21,2.6f},{17,32,4},{30,32,4},{43,32,4},{23,44,4},{37,44,4}};
    private static final float[][] CCS2_PINS = {{23,15,2.6f},{37,15,2.6f},{30,27,4},{20,53,6},{40,53,6}};
    static {
        TYPE2_SHELL.moveTo(11.2f,14);
        TYPE2_SHELL.lineTo(48.8f,14);
        TYPE2_SHELL.arcTo(4,6,56,58,-43.8f,267.6f,false);
        TYPE2_SHELL.close();
        CCS2_SHELL.moveTo(11.2f,8);
        CCS2_SHELL.lineTo(48.8f,8);
        CCS2_SHELL.arcTo(6,-6,54,38,-35,250,false);
        CCS2_SHELL.close();
        CCS2_SHELL.addRoundRect(9,42,51,64,11,11,Path.Direction.CW);
    }

    /** One card row: label left, value right, an optional share bar underneath (share < 0: no bar). */
    private void row(Canvas c,String name,String reading,float y,double share,int barColor) {
        label(c,name,LOADS_L+16,y,15,muted(),NORMAL,Paint.Align.LEFT);
        value(c,reading,RIGHT-16,y);
        if (share < 0) return;
        round(c,LOADS_L+16,y+8,RIGHT-16,y+12,2,track(),0);
        float w = (RIGHT-LOADS_L-32) * (float) Math.max(0,Math.min(1,share));
        if (w > 0) {
            round(c,LOADS_L+16,y+8,LOADS_L+16+w,y+12,2,barColor,0);
            if (w > 6 && palette.night) {
                fill(mix(barColor, 0xffffffff, 0.55f));
                c.drawCircle(LOADS_L + 16 + w, y + 10, 2.2f, paint);
            }
        }
    }

    /** The SOC sparkline in the HV PACK card; its window follows the car's state (SocTrend). */
    private void drawTrend(Canvas c,int color) {
        SocTrend t = trend;
        Typeface labelFont = I18n.zh() ? NORMAL : MONO;
        String labelText = t == null ? "SOC" : t.label;
        if (t == null || t.empty()) {
            float lSize = SocTrend.HeaderLayout.fitSize(SocTrend.HeaderLayout.LABEL_SIZE,
                    measure(labelText,SocTrend.HeaderLayout.LABEL_SIZE,labelFont),SPARK_R - SPARK_L);
            label(c,labelText,SPARK_L,HERO_T+25,lSize,kicker(),labelFont,Paint.Align.LEFT);
            label(c,I18n.t("collecting data"),(SPARK_L+SPARK_R)/2,(SPARK_T+SPARK_B)/2+5,13,muted(),NORMAL,Paint.Align.CENTER);
            return;
        }
        SocTrend.HeaderLayout header = SocTrend.HeaderLayout.compute(
                SPARK_L,SPARK_R,HERO_T,SPARK_T,t,
                measure(labelText,SocTrend.HeaderLayout.LABEL_SIZE,labelFont),
                measure(t.delta,SocTrend.HeaderLayout.DELTA_SIZE,BOLD),
                measure(t.change,SocTrend.HeaderLayout.DELTA_SIZE,BOLD),
                measure(t.duration,SocTrend.HeaderLayout.DURATION_SIZE,NORMAL));
        label(c,labelText,SPARK_L,header.row1Y,header.labelSize,kicker(),labelFont,Paint.Align.LEFT);
        if (!header.row1Right.isEmpty())
            label(c,header.row1Right,SPARK_R,header.row1Y,header.row1RightSize,ink(),BOLD,Paint.Align.RIGHT);
        if (header.hasRow2)
            label(c,header.row2Right,SPARK_R,header.row2Y,header.row2RightSize,
                    header.row2Muted ? muted() : ink(),header.row2Muted ? NORMAL : BOLD,Paint.Align.RIGHT);
        float plotTop = header.plotTop;
        float span = Math.max(1,t.toMs - t.fromMs), range = (float) Math.max(1e-6,t.hi - t.lo);
        sparkLine.rewind();
        for (int i = 0; i < t.soc.length; i++) {
            float x = SPARK_L + (float) ((t.ts[i] - t.fromMs) / span) * (SPARK_R - SPARK_L);
            float y = SPARK_B - (float) ((t.soc[i] - t.lo) / range) * (SPARK_B - plotTop);
            if (i == 0) sparkLine.moveTo(x,y); else sparkLine.lineTo(x,y);
            if (i == t.soc.length - 1) { sparkEndX = x; sparkEndY = y; }
        }
        float startX = SPARK_L + (float) ((t.ts[0] - t.fromMs) / span) * (SPARK_R - SPARK_L);
        sparkArea.set(sparkLine);
        sparkArea.lineTo(sparkEndX,SPARK_B);
        sparkArea.lineTo(startX,SPARK_B);
        sparkArea.close();
        round(c,SPARK_L,SPARK_B,SPARK_R,SPARK_B+1,0,tone(0xff1b3043,palette.line),0);
        fill(color);
        paint.setAlpha(30);
        c.drawPath(sparkArea,paint);
        if (Double.isFinite(t.target)) {
            float y = SPARK_B - (float) ((t.target - t.lo) / range) * (SPARK_B - plotTop);
            paint.setPathEffect(DASH);
            outline(palette.good,1.5f);
            c.drawLine(SPARK_L,y,SPARK_R,y,paint);
            paint.setPathEffect(null);
            String targetText = UiFormat.fixed(t.target,0," %");
            float ty = header.targetLabelY(y,SPARK_L,measure(targetText,11,NORMAL));
            label(c,targetText,SPARK_L,ty,11,palette.good,NORMAL,Paint.Align.LEFT);
        }
        stroke(c,sparkLine,color,2.2f);
        if (shouldAnimateAmbient()) {
            float pulse = (ambientPhase * 2f) % 1f;
            float r = 4.2f + 5.8f * pulse;
            int a = Math.round(160 * (1f - pulse) * (1f - pulse));
            if (a > 4) {
                outline((color & 0xffffff) | (a << 24), 1.4f);
                c.drawCircle(sparkEndX, sparkEndY, r, paint);
            }
        }
        circle(c,new Point(sparkEndX,sparkEndY),4,mix(color,0xffffffff,0.3f),0,0);
        label(c,t.fromText,SPARK_L,SPARK_B+16,11,muted(),NORMAL,Paint.Align.LEFT);
        label(c,I18n.t("now"),SPARK_R,SPARK_B+16,11,muted(),NORMAL,Paint.Align.RIGHT);
    }

    /** Group headers of the sensor legend with a bar beside each group's rows (LEGEND_HEADER_Y in the geometry). */
    private void drawLegendGroups(Canvas canvas) {
        if (!data.namedSensors) return; // the groups are places on a 12-sensor pack
        int[] rowsPerGroup = {1,2,2,2};
        int color = kicker(); // group headers are labels, not accents
        paint.setLetterSpacing(1/12f);
        for (int g = 0; g < LEGEND_GROUPS.length; g++) {
            float header = sensorRowY(LEGEND_HEADER_Y[g], verticalOutset);
            float last = sensorRowY(LEGEND_HEADER_Y[g] + 22 + (rowsPerGroup[g]-1) * 26, verticalOutset);
            label(canvas,I18n.t(LEGEND_GROUPS[g]),LEGEND_X,header,12,color,MONO,Paint.Align.LEFT);
            round(canvas,LEGEND_X-12,header-11,LEGEND_X-9,last+9,1.5f,(tone(0xff5f7890,0xff9fb2c6) & 0xffffff) | 0x8c000000,0);
        }
        paint.setLetterSpacing(0);
    }

    /** The anchor's place name on a 12-sensor pack, else just its number ("S5"). */
    private String sensorName(Sensor sensor) {
        return data.namedSensors ? I18n.t(sensor.label()) : "S" + sensor.number();
    }

    private void drawSensor(Canvas canvas, DrawableSensor drawable) {
        Sensor sensor = drawable.sensor;
        Point at = sensor.labelAt();
        stroke(canvas,drawable.lead,tone(0xff5f7890,0xff8c7131),1.4f);
        circle(canvas,sensor.anchor(),2.6f,tone(0xff8599af,0xffa18436),0,0);
        int index = sensor.number()-1;
        String reading = data.sensorReadings[index];
        int readingColor = bandInk(data.sensorBands[index],ink());
        if (sensor.tag()) {
            String name = sensorName(sensor);
            float nameWidth = measure(name,12,NORMAL), width = nameWidth + 6 + measure(reading,14,BOLD) + 20;
            RectF r = drawable.labelBounds;
            r.set(at.x()-width/2,at.y()-12,at.x()+width/2,at.y()+12);
            round(canvas,r.left,r.top,r.right,r.bottom,7,tone(0xd9080c14,0xf2ffffff),tone(0x59a0afc8,palette.line));
            label(canvas,name,r.left+10,at.y()+5,12,muted(),NORMAL,Paint.Align.LEFT);
            label(canvas,reading,r.left+16+nameWidth,at.y()+5,14,readingColor,BOLD,Paint.Align.LEFT);
        } else {
            canvas.save();
            canvas.translate(-sideOutset, sensorRowY(at.y(), verticalOutset) - at.y());
            circle(canvas,new Point(at.x()+5,at.y()-5),5,sensor.color(),sensor.outline(),1);
            label(canvas,sensorName(sensor),at.x()+17,at.y(),16,muted(),NORMAL,Paint.Align.LEFT);
            label(canvas,reading,LEGEND_VALUE_X,at.y(),17,readingColor,BOLD,Paint.Align.RIGHT);
            canvas.restore();
        }
    }

    private Selection target(float x, float y) {
        if (!VehicleProfile.showsPackSchematic()) return null;
        for (int i = sensors.size()-1; i >= 0; i--) {
            DrawableSensor target = sensors.get(i);
            Sensor s = target.sensor;
            if (s.number() > data.sensorReadings.length) continue;
            if (target.labelBounds.contains(x,y)) return new Selection(0,s,target.labelBounds);
            Point at = s.anchor();
            float radius = s.number() == 5 || s.number() == 6 || s.number() == 9 || s.number() == 10 ? 8 : 5;
            if (Math.hypot(x-at.x(),y-at.y()) <= radius) {
                return new Selection(0,s,new RectF(at.x()-radius,at.y()-radius,at.x()+radius,at.y()+radius));
            }
        }
        if (data.cells.length == 0) return null;
        for (int i = solids.size()-1; i >= 0; i--) {
            DrawableBox box = solids.get(i);
            if (!box.bounds.contains(x,y)) continue;
            for (int j = 2; j >= 0; j--) {
                if (box.faces[j].contains(x,y)) {
                    return box.geometry.cell() == 0 ? null : new Selection(box.geometry.cell(),null,box.faceBounds[j]);
                }
            }
        }
        return null;
    }

    private float cardX(float x) {
        return compact ? portraitLayout.range.sourceX(x / portraitLayout.scale)
                : fit(getWidth(),getHeight()).designX(x) - sideOutset;
    }

    private float cardY(float y) {
        return compact ? portraitLayout.range.sourceY(y / portraitLayout.scale)
                : fit(getWidth(),getHeight()).designY(y) + verticalOutset;
    }

    private float packX(float x) {
        return compact ? portraitLayout.pack.sourceX(x / portraitLayout.scale)
                : fit(getWidth(),getHeight()).designX(x);
    }

    private float packY(float y) {
        return compact ? portraitLayout.pack.sourceY(y / portraitLayout.scale)
                : fit(getWidth(),getHeight()).designY(y);
    }

    @Override public boolean onTouchEvent(MotionEvent event) {
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN -> {
                downX = event.getX();
                downY = event.getY();
                Fit fit = fit(getWidth(),getHeight());
                float x = cardX(downX), y = cardY(downY);
                swiping = (!compact || VehicleProfile.showsPackSchematic()) && fit.scale() > 0 && x >= SWIPE_L && x <= SWIPE_R && y >= SWIPE_T && y <= SWIPE_B;
                if (swiping) pager.down(x,event.getEventTime());
                return true;
            }
            case MotionEvent.ACTION_MOVE -> {
                if (!swiping) return true;
                Fit fit = fit(getWidth(),getHeight());
                pager.move(cardX(event.getX()),event.getEventTime());
                int slop = android.view.ViewConfiguration.get(getContext()).getScaledTouchSlop();
                if (Math.abs(event.getX()-downX) > slop && getParent() != null) getParent().requestDisallowInterceptTouchEvent(true);
                postInvalidateOnAnimation();
                return true;
            }
            case MotionEvent.ACTION_CANCEL -> {
                if (swiping) {
                    swiping = false;
                    pager.up(cardX(downX),event.getEventTime()); // springs back
                    postInvalidateOnAnimation();
                }
                return true;
            }
            case MotionEvent.ACTION_UP -> {
                Fit fit = fit(getWidth(),getHeight());
                if (swiping) {
                    swiping = false;
                    int slop = android.view.ViewConfiguration.get(getContext()).getScaledTouchSlop();
                    float ux = cardX(event.getX()), uy = cardY(event.getY());
                    if (pager.page() == 0 && Math.hypot(event.getX()-downX,event.getY()-downY) <= slop) {
                        for (int i = 0; i < rangeSegments.length; i++) {
                            RectF seg = rangeSegments[i];
                            if (!seg.isEmpty() && ux >= seg.left - 4 && ux <= seg.right + 4 && uy >= seg.top - 8 && uy <= seg.bottom + 8) {
                                pager.up(cardX(downX),event.getEventTime()); // springs back, no page turn
                                pickRangeView(i);
                                return true;
                            }
                        }
                    }
                    pager.up(cardX(event.getX()),event.getEventTime());
                    postInvalidateOnAnimation();
                    return true;
                }
                float tapX = cardX(event.getX()), tapY = cardY(event.getY());
                if ((!compact || VehicleProfile.showsPackSchematic()) && fit.scale() > 0 && Math.abs(tapY-DOTS_Y) <= 10 && Math.abs(tapX-(SWIPE_L+SWIPE_R)/2) <= 30) {
                    pager.go(Math.round((tapX-(SWIPE_L+SWIPE_R)/2)/14) + (PAGES.length-1)/2,event.getEventTime());
                    postInvalidateOnAnimation();
                    return true;
                }
                int slop = android.view.ViewConfiguration.get(getContext()).getScaledTouchSlop();
                if (fit.scale() > 0 && Math.hypot(event.getX()-downX,event.getY()-downY) <= slop) {
                    selected = target(packX(event.getX()),packY(event.getY()));
                    performClick();
                    if (selected != null) announceForAccessibility(selected.text(data));
                    invalidate();
                }
                return true;
            }
            default -> { return true; }
        }
    }

    @Override public boolean performClick() {
        super.performClick();
        return true;
    }

    private void drawSelection(Canvas canvas,long now) {
        if (selected == null) return;
        RectF r = selected.bounds;
        float dy = selected.cell > 0 ? -motion.offset(selected.cell-1,now)*1.25f : 0; // follow a lifted cell
        outline(tone(0xff8addf5,palette.accent),2.5f);
        canvas.drawRoundRect(r.left-3,r.top-3+dy,r.right+3,r.bottom+3+dy,3,3,paint);
    }

    private void drawTooltip(Canvas canvas) {
        if (selected == null) return;
        RectF r = selected.bounds;
        String tip = selected.text(data);
        float textSize=compact ? 13/portraitLayout.pack.scale : 13;
        float width = measure(tip,textSize,NORMAL)+20;
        float left=compact ? portraitLayout.pack.sourceX(8) : LEFT-sideOutset+4;
        float right=compact ? portraitLayout.pack.sourceX(752) : LEFT+WIDTH+sideOutset-4;
        float x = Math.max(left,Math.min(r.centerX()-width/2,right-width));
        float y = r.top >= 38 ? r.top-36 : r.bottom+10;
        float height=compact ? textSize+13 : 26;
        round(canvas,x,y,x+width,y+height,8,palette.surface2,palette.line);
        label(canvas,tip,x+10,y+height-8,textSize,palette.text,NORMAL,Paint.Align.LEFT);
    }

    private int cellColor(SchematicReadings.Band band) {
        return switch (band) {
            case GOOD -> tone(0xff35d47c,0xff34cf96); // neon jade at night, glass mint by day
            case WARN -> tone(0xffeb9a04,0xfff5b73c);
            case DANGER -> tone(0xfffa7fb3,0xfff2616b); // night: berry, not red (red reads as broken)
            case WAIT -> tone(0xff2a3645,0xffc1d1df);
        };
    }

    private int bandInk(SchematicReadings.Band band,int fallback) {
        return switch (band) {
            case GOOD -> palette.good;
            case WARN -> palette.warn;
            case DANGER -> palette.danger;
            case WAIT -> fallback;
        };
    }

    private int tone(int night,int day) { return palette.night ? night : day; }
    private int ink() { return tone(0xffeef3fb,palette.text); }
    private int muted() { return tone(0xff9aa7bd,palette.muted); }
    private int kicker() { return tone(0xff8f9cb3,palette.muted); }
    private int nodeColor() { return tone(0xe60D1A26,palette.surface); }

    private void node(Canvas c,float l,float t,float r,float b) { node(c,l,t,r,b,0); }

    /** A card; accent != 0 draws its border in that colour (the Loads card turns green while charging). */
    private void node(Canvas c,float l,float t,float r,float b,int accent) {
        round(c,l,t,r,b,14,nodeColor(),accent != 0 ? accent : tone(0x384cc9f0,palette.line));
        if (palette.night) {
            outline(accent != 0 ? ((accent & 0xffffff) | 0x44000000) : 0x269adfff, 1f);
            c.drawLine(l + 16, t + 1, r - 16, t + 1, paint);
        }
    }
    private void title(Canvas c,String s,float x,float y) { label(c,s,x,y,18,tone(0xffe3eef7,ink()),BOLD,Paint.Align.LEFT); }
    private void value(Canvas c,String s,float x,float y) { label(c,s,x,y,18,ink(),BOLD,Paint.Align.RIGHT); }
    private void readLabel(Canvas c,String s,float x,float y,int color) {
        label(c,s,x,y,17,color,NORMAL,Paint.Align.LEFT);
    }

    private void drawBox(Canvas c,DrawableBox b,int top,int side,int front,int edge,float width) {
        face(c,b.paths[0],side,edge,width);
        face(c,b.paths[1],front,edge,width);
        face(c,b.paths[2],top,edge,width);
    }

    private void face(Canvas c,Path p,int color,int edge,float width) {
        fill(color);
        c.drawPath(p,paint);
        stroke(c,p,edge,width);
    }

    private void fill(int color) {
        paint.setStyle(Paint.Style.FILL);
        paint.setColor(color);
    }

    private void outline(int color,float width) {
        paint.setColor(color);
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeWidth(width);
        paint.setStrokeCap(Paint.Cap.ROUND);
        paint.setStrokeJoin(Paint.Join.ROUND);
    }

    private void stroke(Canvas c,Path path,int color,float width) {
        outline(color,width);
        c.drawPath(path,paint);
    }

    private void round(Canvas c,float l,float t,float r,float b,float radius,int color,int edge) {
        if (color != 0) {
            fill(color);
            c.drawRoundRect(l,t,r,b,radius,radius,paint);
        }
        if (edge != 0) {
            outline(edge,1);
            c.drawRoundRect(l,t,r,b,radius,radius,paint);
        }
    }

    private void circle(Canvas c,Point p,float radius,int color,int edge,float width) {
        fill(color);
        c.drawCircle(p.x(),p.y(),radius,paint);
        if (edge != 0) {
            outline(edge,width);
            c.drawCircle(p.x(),p.y(),radius,paint);
        }
    }

    private void textStyle(float size,Typeface font,Paint.Align align) {
        paint.setTypeface(font);
        paint.setTextSize(size);
        paint.setTextAlign(align);
    }

    private void label(Canvas c,String text,float x,float y,float size,int color,Typeface font,Paint.Align align) {
        fill(color);
        textStyle(size,font,align);
        c.drawText(text,x,y,paint);
    }

    private float measure(String text,float size,Typeface font) {
        textStyle(size,font,Paint.Align.LEFT);
        return paint.measureText(text);
    }

    private static Path polyline(float[] xy) {
        Path path = new Path();
        path.moveTo(xy[0],xy[1]);
        for (int i = 2; i < xy.length; i += 2) path.lineTo(xy[i],xy[i+1]);
        return path;
    }

    private static Path line(Point a,Point b) { return polyline(new float[]{a.x(),a.y(),b.x(),b.y()}); }

    private static final class DrawableBox {
        final Box geometry;
        final Face[] faces;
        final Path[] paths = new Path[3];
        final RectF[] faceBounds = new RectF[3];
        final RectF bounds = new RectF();

        DrawableBox(Box box) {
            geometry = box;
            faces = new Face[]{box.side(),box.front(),box.top()};
            for (int i = 0; i < faces.length; i++) {
                Face f = faces[i];
                paths[i] = polyline(new float[]{f.a().x(),f.a().y(),f.b().x(),f.b().y(),
                        f.c().x(),f.c().y(),f.d().x(),f.d().y()});
                paths[i].close();
                faceBounds[i] = new RectF();
                paths[i].computeBounds(faceBounds[i],true);
                bounds.union(faceBounds[i]);
            }
        }
    }

    /**
     * A convex plan polygon extruded from z0 to z1 in iso: its top, its footprint and the walls that face the viewer
     * (outward normal with ny > nx), each with a shade from its direction: .72 for a left wall, .54 for a front one.
     */
    private final class Prism {
        final Path top, foot;
        final Path[] walls;
        final float[] shades;
        private final float[][] fall; // per wall: a point on its top edge and the point straight down its face
        private Shader[] fallShades;
        private int fallTop, fallBottom;

        Prism(float[][] plan,float z0,float z1) {
            top = ring(plan,z1);
            foot = ring(plan,z0);
            List<Path> w = new ArrayList<>();
            List<Float> k = new ArrayList<>();
            List<float[]> g = new ArrayList<>();
            for (int i = 0; i < plan.length && z1 > z0; i++) {
                float[] p = plan[i], q = plan[(i + 1) % plan.length];
                float nx = q[1] - p[1], ny = p[0] - q[0], len = (float) Math.hypot(nx,ny);
                if (len < 1e-3f || ny - nx <= 1e-3f) continue;
                nx /= len;
                ny /= len;
                Point a = iso(p[0],p[1],z1), b = iso(q[0],q[1],z1), c = iso(q[0],q[1],z0), d = iso(p[0],p[1],z0);
                Path path = polyline(new float[]{a.x(),a.y(),b.x(),b.y(),c.x(),c.y(),d.x(),d.y()});
                path.close();
                w.add(path);
                k.add(.63f + .09f * (-nx - ny));
                // height runs straight down the screen; the gradient must be level along the wall's top edge, so it
                // runs across that edge: the drop with its part along the edge taken out
                float ex = b.x() - a.x(), ey = b.y() - a.y(), el = (float) Math.hypot(ex,ey), drop = 1.25f * (z1 - z0);
                float along = el < 1e-3f ? 0 : drop * ey / el;
                g.add(new float[]{a.x(),a.y(),a.x() - (el < 1e-3f ? 0 : along * ex / el),a.y() + drop - (el < 1e-3f ? 0 : along * ey / el)});
            }
            walls = w.toArray(new Path[0]);
            fall = g.toArray(new float[0][]);
            shades = new float[k.size()];
            for (int i = 0; i < shades.length; i++) shades[i] = k.get(i);
        }

        /** Light falling off down the walls: {@code top} at the top edge to {@code bottom} at the foot, over the fills. */
        void shadeWalls(Canvas c,int top,int bottom) {
            if (fallShades == null || top != fallTop || bottom != fallBottom) {
                fallTop = top;
                fallBottom = bottom;
                fallShades = new Shader[walls.length];
                for (int i = 0; i < walls.length; i++) {
                    float[] f = fall[i];
                    fallShades[i] = new LinearGradient(f[0],f[1],f[2],f[3],top,bottom,Shader.TileMode.CLAMP);
                }
            }
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(0xff000000);
            for (int i = 0; i < walls.length; i++) {
                paint.setShader(fallShades[i]);
                c.drawPath(walls[i],paint);
            }
            paint.setShader(null);
        }

        void drawWalls(Canvas c,int color) {
            for (int i = 0; i < walls.length; i++) {
                float k = shades[i] / .72f * .8f; // left wall .8, front wall .6
                fill(shade(color,palette.night ? k : 1 - (1 - k) * .5f)); // day walls stay frosted
                c.drawPath(walls[i],paint);
            }
        }

        /** Walls shaded from {@code wall}, the top filled with {@code topColor}; edge 0 draws no outline. */
        void draw(Canvas c,int wall,int topColor,int edge,float width) {
            drawWalls(c,wall);
            if (edge != 0) for (Path p : walls) stroke(c,p,edge,width);
            fill(topColor);
            c.drawPath(top,paint);
            if (edge != 0) stroke(c,top,edge,width);
        }

        private Path ring(float[][] plan,float z) {
            float[] xy = new float[plan.length * 2];
            for (int i = 0; i < plan.length; i++) {
                Point p = iso(plan[i][0],plan[i][1],z);
                xy[2*i] = p.x();
                xy[2*i+1] = p.y();
            }
            Path path = polyline(xy);
            path.close();
            return path;
        }
    }

    private final class DrawableSensor {
        final Sensor sensor;
        final Path lead;
        final RectF labelBounds;

        DrawableSensor(Sensor sensor) {
            this.sensor = sensor;
            Point a = sensor.anchor(), p = sensor.labelAt();
            if (sensor.tag()) {
                float half = (sensor.label().length()*7.2f+48)/2, toward = Math.signum(p.y()-a.y());
                labelBounds = new RectF(p.x()-half,p.y()-12,p.x()+half,p.y()+12); // resized to the text when drawn
                lead = line(a,new Point(a.x(),p.y()-toward*12));
            } else {
                float y = sensorRowY(p.y(), verticalOutset);
                labelBounds = new RectF(LEGEND_X-12-sideOutset,y-16,LEGEND_VALUE_X+4-sideOutset,y+6);
                float[] trace = legendTrace(sensor, verticalOutset);
                trace[0] -= sideOutset;
                lead = polyline(trace);
            }
        }
    }

    private static final class Selection {
        private final int cell;
        private final Sensor sensor;
        private final RectF bounds;

        Selection(int cell,Sensor sensor,RectF bounds) {
            this.cell = cell;
            this.sensor = sensor;
            this.bounds = bounds;
        }


        String text(SchematicData data) {
            return cell != 0 ? SchematicReadings.cellTip(cell,data.cells[cell-1])
                    : SchematicReadings.sensorTip(sensor.number(),data.namedSensors ? I18n.t(sensor.name()) : "S" + sensor.number(),data.temperatures[sensor.number()-1]);
        }
    }
}
