package com.catfish.battery;

import android.content.Context;
import android.util.Log;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Read-only view of the vehicle-property stream cache already used by Custom Profiles. */
public final class VehicleBatteryReader {
    private static final String TAG = "CFBatteryReader";
    private static final int SOC_PERCENT = 0x2160730E;
    private static final int SOC_DISPLAY = 0x21608057;
    static final int SOC_APVP = 0x126005BA;
    /**
     * SOC preference. HvBattSoc (APVP, the BMS value in 0.05 % steps) first: on build 244520 both VHAL percentages are
     * whole numbers (2026-11-21: TYPE_EV_BATTERY_PERCENTAGE 80.0, DispHvBattLvlOfChrg 80.0, HvBattSoc 80.95), so the
     * page showed "80.0 %". The VHAL values are the fallback while APVP is down (its scalars are dropped on disconnect).
     */
    static final int[] SOC_IDS = {SOC_APVP, SOC_PERCENT, SOC_DISPLAY};
    static final String[] SOC_SOURCES = {"HvBattSoc", "TYPE_EV_BATTERY_PERCENTAGE", "DispHvBattLvlOfChrg"};
    // Explicitly selected for the web dashboard from the supplied EVCC export.
    static final int RANGE_KM = 291504904;
    // Galaxy Starship 7 (E245 VHAL family): the electric and the fuel range of SENSOR_TYPE_ENDURANCE_MILEAGE_EV / _FUEL
    // (198 + 121 = RANGE_REMAINING 319 on the car, 2026-12-02) and TYPE_FUEL_PERCENTAGE (int %)
    static final int EV_RANGE_KM = 0x216072DA, FUEL_RANGE_KM = 0x216072D9, FUEL_PERCENT = 0x21407313;
    static final int ENERGY_WH = 0x11600309;
    static final int BATTERY_TEMP = 0x21607653;
    static final int BATT_CURRENT_A = 308282801;
    static final int BATT_VOLTAGE_V = 308282803;
    static final int CELL_MAX_V = 0x126005BD;
    static final int CELL_MIN_V = 0x126005BF;
    private static final int CELL_UI_ARRAY = 0x12700B9E;
    // Read-only ZCU->AP diagnostics on the same APVP subscription.
    static final int HV_TEMP_MAX_C = 308282837;
    static final int HV_TEMP_MIN_C = 308282838;
    static final int HV_TEMP_AVG_C = 308282836;
    static final int LV_BATTERY_V = 308282129;
    static final int SOC_RAW = 308282181;
    // Battery health inputs (read-only, same subscription): estimated present capacity + HV pack capacity.
    // BattCpEstimdRaw is a low-voltage battery estimate on FS12-A1, never a numerator for HV battery SOH.
    static final int BATT_CAP_ESTIMD = 306185030;
    static final int HV_BATT_CAP = 308282798;
    // DC-DC converter and DC charging, read-only on the same subscription.
    static final int DCDC_ACTIVE = 306185790;
    static final int DCDC_HI_A = 308282947;
    static final int DCDC_LO_A = 308282958;
    static final int DC_CHARGE_STATE = 306185644;
    static final int DC_CHARGE_KW = 308282795;
    // HV load breakdown and ISG bus. The three PwrCns/PwrAct counters are watts (HvConvPwrAct 620 against the measured
    // DC-DC 13.6 V x 44 A on 2026-09-29); TotDrvPwrAct is logged raw, scale unknown.
    static final int CABIN_THERM_W = 306184675;
    static final int BATT_THERM_W = 306184674;
    // Energy-distribution thermal loads (AcEgyDistbn / ThmEgyDistbn, 20 W steps, 0..20440 W; raw 1023 = 20460 W invalid).
    // Kept on separate canonical keys so dead 0 W values on HvCabinThermPwrCns / HvBattThermPwrCns never shadow live readings.
    static final int CABIN_EGY_DISTBN_W = 0x7F000013;
    static final int BATT_THM_EGY_DISTBN_W = 0x7F000014;
    static final int DCDC_W = 306184676;
    static final int ISG_CURRENT_A = 308281832;
    static final int ISG_VOLTAGE_V = 308282990;
    static final int TOT_DRIVE_PWR = 306184741;

    static int cabinThermalKey() {
        return VehicleProfile.usesEnergyDistributionThermalLoads() ? CABIN_EGY_DISTBN_W : CABIN_THERM_W;
    }

    static int batteryThermalKey() {
        return VehicleProfile.usesEnergyDistributionThermalLoads() ? BATT_THM_EGY_DISTBN_W : BATT_THERM_W;
    }

    static double thermalMaxW() {
        return VehicleProfile.usesEnergyDistributionThermalLoads() ? 20440d : 40000d;
    }
    // Energy-flow tab (read-only, same subscription): HV relay, on-board charger, plug handles, charge lid, session
    // energy / ETA / target SOC, V2L output, warnings. Exposed raw under "flow" in the JSON; enums decoded in the page.
    static final int[] FLOW_IDS = {306185657, 306185799, 308282952, 308282950, 306185797, 306185645, 306184632, 306184633,
            308282806, 306185647, 308282987, 291504192, 308282946, 308282944, 306185807, 306185808, 306185842, 306185663};
    static final String[] FLOW_KEYS = {"relay", "obcState", "obcV", "obcA", "obcHandle", "dcHandle", "lidAc", "lidDc",
            "chargeKwh", "chargeEtaMin", "driveEtaMin", "targetSoc", "v2lV", "v2lA", "dischargeWarn", "dischargeFault", "fullChargeCaution",
            "cellMaxNo"}; // HvBattVoltMaxSerlNr: number (1-118) of the BMS's highest cell
    /** Per-card freshness for the flow page: key -> property whose arrival time is reported as ageMs. */
    private static final String[] AGE_KEYS = {"pack", "motor", "cabin", "therm", "dcdc", "lv", "chg", "dc", "v2l", "relay"};
    private static final int[] AGE_IDS = {308282801, ISG_CURRENT_A, CABIN_THERM_W, BATT_THERM_W, DCDC_W, LV_BATTERY_V, 308282950, DC_CHARGE_KW, 308282944, 306185657};

    private final Context context;
    private final LinkedHashMap<Integer, CellSample> cells = new LinkedHashMap<>();
    private final LinkedHashMap<Integer, CellSample> observedCells = new LinkedHashMap<>();
    private final LinkedHashMap<Integer, Double> observedScalars = new LinkedHashMap<>();
    private final LinkedHashMap<Integer, Long> observedAtMs = new LinkedHashMap<>();
    /** Latest temperature per sensor 1..12 from PA_HvBattCellTinfo_Res or the plain HvBattCellTInfo pair; collected passively. */
    private final LinkedHashMap<Integer, Integer> cellTemps = new LinkedHashMap<>();
    private final Set<Integer> loggedScalarProperties = new HashSet<>();
    /** Shared VHAL stream (port 40004) that the rest of the app already listens to; attached read-only. */
    private VhalStream observer;
    private final Lynk08Vhal dx11 = VehicleProfile.usesLynk08Signals() ? new Lynk08Vhal() : null;
    private final VhalStream.Listener listener = new VhalStream.Listener() {
        @Override public void onValue(int propId, int areaId, int intValue, float floatValue, boolean isFloat) {
            if (dx11 != null) {
                dx11.update(propId, areaId, isFloat ? (double) floatValue : intValue, isFloat);
            } else if (VehicleProfile.usesE245Protocols() && !VehicleProfile.readsCapiHybridTelemetry()) {
                acceptScalar(isFloat, propId, intValue, floatValue);
            }
        }
        @Override public void onAvailability(int propId, int areaId, boolean available) {
            if (dx11 != null) {
                if (!available) dx11.invalidate(propId, areaId);
                return;
            }
            if (!available) synchronized (VehicleBatteryReader.this) { observedScalars.remove(propId); }
        }
        @Override public void onConnected(boolean connected) {
            if (!connected && dx11 != null) dx11.disconnect();
            if (!connected) synchronized (VehicleBatteryReader.this) { observedScalars.keySet().removeIf(id -> !isApvpScalar(id)); }
        }
    };
    private final ApvpBatteryStream apvp;
    private final NativeCanFallback nativeCan;
    private boolean apvpConnected;
    private boolean analyzing;
    private long analysisStartedAtMs;
    private long lastCellUpdateAtMs;
    private long lastObservedCellUpdateAtMs;
    private int cellPayloadCount;
    private int lastCellPayloadLength;
    private ScheduledExecutorService rangeExecutor;
    private Double probedRangeKm;
    /** VehiclePropertyStatus 0/1/2 from the probe; -1 probe failed; -2 no probe configured. */
    private int rangeStatus = -2;
    private static final Pattern PROBE_STATUS = Pattern.compile("status: (\\d+)");
    private static final Pattern PROBE_FLOAT = Pattern.compile("floatValues: \\[([-0-9.]+)\\]");

    public VehicleBatteryReader(Context context) {
        this.context = context == null ? null : context.getApplicationContext();
        nativeCan = VehicleProfile.hasNativeCanStream()
                ? new NativeCanFallback(android.os.Build.PRODUCT, android.os.Build.ID,
                        () -> SohRecorder.fetchSnapshot(1883, 1500, SohRecorder.CONNECT_ENERGY)) : null;
        if (VehicleProfile.hasNativeGrpcStreams()) {
            try {
                // Attach before the server's initial SendAllPropertyValuesToStream response arrives.
                ensureClient();
            } catch (Exception e) {
                Log.w(TAG, "Initial vehicle stream attachment unavailable", e);
            }
            apvp = new ApvpBatteryStream(new ApvpBatteryStream.Listener() {
                @Override public void scalar(int id, double value) { acceptScalar(true,id,0,value); }
                @Override public void cells(int[] payload) { acceptCellArray(payload); }
                @Override public void cellTemps(int[] payload) { acceptCellTempArray(payload); }
                @Override public void cellTemp(int sensor, int tempC) { acceptPlainCellTemp(sensor, tempC); }
                @Override public void connected(boolean connected) {
                    synchronized (VehicleBatteryReader.this) {
                        apvpConnected=connected;
                        if (connected) { beginAnalysis(); return; }
                        if (dx11 != null) {
                            observedScalars.clear();
                            observedAtMs.clear();
                        } else {
                            observedScalars.keySet().removeIf(VehicleBatteryReader::isApvpScalar);
                        }
                        cells.clear(); observedCells.clear(); cellTemps.clear();
                        lastCellUpdateAtMs=0; lastObservedCellUpdateAtMs=0;
                        cellPayloadCount=0; lastCellPayloadLength=0;
                    }
                }
            });
        } else {
            apvp = null;
        }
        if (dx11 != null) {
            rangeExecutor = Executors.newSingleThreadScheduledExecutor();
            rangeExecutor.scheduleWithFixedDelay(() -> dx11.poll(this.context), 0, 5, TimeUnit.SECONDS);
        }
        beginAnalysis();
    }

    /**
     * The gRPC daemon never pushes RANGE_REMAINING, so poll car_service as root instead.
     * ponytail: one root shell every 20 s; upgrade path = declare CAR_ENERGY in the manifest and use
     * CarPropertyManager (needs a full apktool rebuild).
     */
    public synchronized void setRangeProbe(final Callable<String> probe) {
        if (rangeExecutor != null) rangeExecutor.shutdownNow();
        rangeStatus = -1;
        rangeExecutor = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "CFRangeProbe"); t.setDaemon(true); return t;
        });
        rangeExecutor.scheduleWithFixedDelay(() -> {
            double[] parsed;
            try { parsed = parseRangeProbe(probe.call()); }
            catch (Throwable t) { Log.w(TAG, "Range probe failed", t); parsed = new double[]{-1, Double.NaN}; }
            synchronized (VehicleBatteryReader.this) {
                rangeStatus = (int) parsed[0];
                probedRangeKm = Double.isNaN(parsed[1]) ? null : parsed[1];
            }
        }, 3, 20, TimeUnit.SECONDS);
    }

    /**
     * Returns {status, km}: status -1 when unparsable, km NaN unless status is 0 or 2 and 0..1500.
     * Status 2 (UNAVAILABLE) is accepted on purpose: this head unit's VHAL flags RANGE_REMAINING
     * unavailable permanently while the value tracks the dashboard (451 km on both, 2026-09-17).
     */
    static double[] parseRangeProbe(String text) {
        Matcher status = PROBE_STATUS.matcher(text == null ? "" : text);
        if (!status.find()) return new double[]{-1, Double.NaN};
        int code = Integer.parseInt(status.group(1));
        Matcher value = PROBE_FLOAT.matcher(text);
        double km = Double.NaN;
        if ((code == 0 || code == 2) && value.find()) {
            try { km = Double.parseDouble(value.group(1)); } catch (NumberFormatException ignored) {}
            if (km < 0 || km > 1500) km = Double.NaN;
        }
        return new double[]{code, km};
    }

    /** Restarts the 118-cell collection on request (POST /batt-analyze); nothing on the page calls it any more. */
    public synchronized Snapshot startAnalyzing() {
        beginAnalysis();
        return read();
    }

    /**
     * Collection is automatic and read-only: it starts with the reader, restarts on every APVP
     * reconnect and whenever read() finds no collected cell, seeded from the passively observed cells.
     */
    private synchronized void beginAnalysis() {
        cells.clear();
        cells.putAll(observedCells);
        analyzing = true;
        analysisStartedAtMs = System.currentTimeMillis();
        lastCellUpdateAtMs = lastObservedCellUpdateAtMs;
    }

    public synchronized Snapshot read() {
        if (VehicleProfile.usesBoschSignals()) return readBoschSnapshot();
        if (cells.isEmpty()) beginAnalysis();
        try {
            if (VehicleProfile.usesE22hCapiSignals()) return readE22h();
            if (VehicleProfile.hasNativeGrpcStreams()) ensureClient();
            boolean vhalConnected = observer != null && observer.isConnected();
            boolean nativeCanConnected = NativeCanFallback.lastUpdatedMs() > 0;
            boolean evccMode = EvccApiChannel.useEvcc();
            boolean evccConnected = evccMode && EvccApiChannel.isConnected();
            if (!vhalConnected && !apvpConnected && !evccConnected && !nativeCanConnected
                    && (dx11 == null || !dx11.available())) return unavailableSnapshot();
            if (!VehicleProfile.usesE245Protocols() && dx11 == null) return unavailableSnapshot();
            Map<Integer, Float> floats = VhalStream.floats();
            Map<Integer, Integer> integers = VhalStream.ints();
            Double soc;
            String source;
            if (dx11 != null) {
                CarSignals.Value displayed = dx11Reading(CarSignals.TYPE_EV_BATTERY_PERCENTAGE, 0, 100, evccMode);
                soc = displayed.known() ? displayed.v : null;
                source = displayed.source;
                CarSignals.Value reported = dx11Reading(Lynk08Vhal.CAPACITY_WH, 1000, 300000, evccMode);
                VehicleProfile.observeNominalWh(reported.v);
            } else {
                int socAt = pickSoc(id -> readScalar(floats, integers, id, 0d, 100d));
                soc = socAt < 0 ? null : readScalar(floats, integers, SOC_IDS[socAt], 0d, 100d);
                EvccApiChannel.Reading ev = socAt >= 0 && evccMode ? EvccApiChannel.reading(SOC_IDS[socAt], 0, 100) : null;
                source = ev != null ? ev.displaySource() : socAt < 0 ? "" : SOC_SOURCES[socAt];
                if (ev == null && socAt >= 0) {
                    String nativeSource = nativeScalarSource(SOC_IDS[socAt], 0, 100);
                    if (nativeSource.startsWith("CAN ")) source = nativeSource;
                }
                if (VehicleProfile.readsCapiHybridTelemetry()) {
                    CarSignals.Value displayed = CarSignals.get(CarSignals.Q.SOC_DISPLAY);
                    soc = displayed.known() ? displayed.v : null;
                    source = displayed.source;
                }
            }
            Double cellMax = readScalar(floats, integers, CELL_MAX_V, 2d, 5d);
            Double cellMin = readScalar(floats, integers, CELL_MIN_V, 2d, 5d);
            if (cellMax == null) cellMax = readApvpScalar(ApvpBatteryStream.CELL_U_MAX, 2d, 5d);
            if (cellMin == null) cellMin = readApvpScalar(ApvpBatteryStream.CELL_U_MIN, 2d, 5d);
            if (cellMax != null && cellMin != null && (cellMax < cellMin || cellMax - cellMin > 1d)) {
                cellMax = null;
                cellMin = null;
            }
            if (cellMax != null) VehicleProfile.observeCellMax(cellMax); // the chemistry: an LFP cell never passes 3.65 V
            Double battVoltage = readApvpScalar(BATT_VOLTAGE_V, 0d, 1000d);
            Double battCurrent = readApvpScalar(BATT_CURRENT_A, -1000d, 1000d);
            Double range;
            String rangeSource;
            if (dx11 != null) {
                CarSignals.Value electric = dx11Reading(RANGE_KM, 0, 1500, evccMode);
                range = electric.known() ? electric.v : null;
                rangeSource = electric.source;
            } else if (VehicleProfile.rangeRemainingIsCombined()) {
                // RANGE_REMAINING is electric + fuel here: the electric range, EVCC first, then the VHAL cache
                EvccApiChannel.Reading evRange = evccMode ? EvccApiChannel.reading(EV_RANGE_KM, 0, 1500) : null;
                range = evRange != null ? Double.valueOf(evRange.value) : nativeRangeKm();
                rangeSource = evRange != null ? evRange.displaySource() : nativeRangeSource();
            } else {
                EvccApiChannel.Reading evRange = evccMode ? EvccApiChannel.reading(RANGE_KM, 0, 1500) : null;
                Double vhalRange = evRange != null ? null : reading(floats, integers, RANGE_KM, 0, 1500);
                range = pickRange(evRange, vhalRange, probedRangeKm);
                rangeSource = evRange != null ? evRange.displaySource()
                        : vhalRange != null ? "VHAL cache" : probedRangeKm != null ? "car_service" : "";
            }
            // DcDcActvd: 1 = ConversionToLVSide; retain the DC state enum (fault/prestart is not charging).
            Double dcdcActive = readScalar(floats, integers, DCDC_ACTIVE, 0d, 255d);
            Double dcChargeState = readScalar(floats, integers, DC_CHARGE_STATE, 0d, 255d);
            // energy left: the first source CarSignals has (EVCC when enabled, BMS over CAN, then the car's VHAL value)
            CarSignals.Value left = CarSignals.get(CarSignals.Q.ENERGY_LEFT);
            Double leftWh = left.known() ? packEnergy(left.v, soc) : null;
            String leftFrom = leftWh == null ? "" : (left.source.startsWith("CAN") || left.source.contains("HvBattEgyAvlDcha1")) ? "bms" : "car";
            List<CellSample> evccCells = evccMode ? EvccApiChannel.cells() : Collections.emptyList();
            List<CellSample> snapCells = !evccCells.isEmpty() ? evccCells : cellSnapshot();
            long snapCellAt = !evccCells.isEmpty() ? EvccApiChannel.lastCellUpdateAtMs() : lastCellUpdateAtMs;
            List<CellTemp> evccTemps = evccMode ? EvccApiChannel.cellTemps() : Collections.emptyList();
            List<CellTemp> snapTemps = !evccTemps.isEmpty() ? evccTemps : cellTempSnapshot();
            int reportedRangeStatus = dx11 == null && !VehicleProfile.rangeRemainingIsCombined() ? rangeStatus : range == null ? -1 : 0;
            Snapshot result = new Snapshot(true, soc, source, range, reportedRangeStatus, rangeSource, leftWh, leftFrom,
                    readScalar(floats, integers, BATTERY_TEMP, -40d, 120d), battVoltage, battCurrent,
                    powerKw(battVoltage, battCurrent), cellMax, cellMin, snapCells, analyzing,
                    analysisStartedAtMs, snapCellAt, cellPayloadCount, lastCellPayloadLength,
                    readScalar(floats, integers, HV_TEMP_MAX_C, -40d, 120d),
                    readScalar(floats, integers, HV_TEMP_MIN_C, -40d, 120d),
                    readScalar(floats, integers, HV_TEMP_AVG_C, -40d, 120d),
                    readScalar(floats, integers, LV_BATTERY_V, 6d, 20d),
                    readScalar(floats, integers, SOC_RAW, 0d, 100d), snapTemps,
                    dcdcActive == null ? null : dcdcActive != 0d,
                    readScalar(floats, integers, DCDC_HI_A, 0d, 50d), readScalar(floats, integers, DCDC_LO_A, 0d, 300d),
                    dcChargeState == null ? null : dcChargeState.intValue(),
                    readScalar(floats, integers, DC_CHARGE_KW, 0d, 400d),
                    VehicleProfile.thermalPowerNotReported() ? null : readScalar(floats, integers, cabinThermalKey(), 0d, thermalMaxW()),
                    VehicleProfile.thermalPowerNotReported() ? null : readScalar(floats, integers, batteryThermalKey(), 0d, thermalMaxW()),
                    readScalar(floats, integers, DCDC_W, 0d, 10000d), readScalar(floats, integers, ISG_CURRENT_A, -1000d, 1000d),
                    readScalar(floats, integers, ISG_VOLTAGE_V, 0d, 1000d), readScalar(floats, integers, TOT_DRIVE_PWR, -1000000d, 1000000d),
                    readScalar(floats, integers, BATT_CAP_ESTIMD, 0d, 1000000d), readScalar(floats, integers, HV_BATT_CAP, 0d, 1000000d),
                    (apvpConnected || evccConnected || nativeCanConnected || dx11 != null) ? flowJson(evccMode) : "{}");
            if (dx11 != null) {
                result.telemetrySources = dx11Sources(evccMode);
                result.hybridJson = dx11HybridJson(evccMode);
            } else if (VehicleProfile.readsE245HybridTelemetry()) {
                result.hybridJson = e245HybridJson(floats, integers);
                result.telemetrySources = VehicleProfile.readsCapiHybridTelemetry() ? capiHybridSources() : nativeCanSources();
            }
            return result;
        } catch (Exception e) {
            Log.w(TAG, "Battery stream cache unavailable", e);
            return unavailableSnapshot();
        }
    }

    /** E22H (Geome Xingyuan) snapshot strictly from EVCC Open API CAPI. */
    private synchronized Snapshot readE22h() {
        if (!EvccApiChannel.useEvcc() || !EvccApiChannel.isConnected()) return unavailableSnapshot();
        CarSignals.Value socVal = CarSignals.get(CarSignals.Q.SOC_DISPLAY);
        Double soc = socVal.known() ? socVal.v : null;
        String socSource = socVal.source;
        EvccApiChannel.Reading evRange = EvccApiChannel.reading(RANGE_KM, 0, 1500);
        Double range = evRange != null ? Double.valueOf(evRange.value) : null;
        String rangeSource = evRange != null ? evRange.displaySource() : "";
        Double battVoltage = EvccApiChannel.scalar(BATT_VOLTAGE_V, 50d, 1000d);
        Double battCurrent = EvccApiChannel.scalar(BATT_CURRENT_A, -600d, 600d);
        Double tempAvg = EvccApiChannel.scalar(HV_TEMP_AVG_C, -40d, 120d);
        Double lvBatteryV = EvccApiChannel.scalar(LV_BATTERY_V, 6d, 20d);
        Double dcdcActive = EvccApiChannel.scalar(DCDC_ACTIVE, 0d, 1d);
        Double dcChargeKw = EvccApiChannel.scalar(DC_CHARGE_KW, 0d, 400d);
        Snapshot result = new Snapshot(true, soc, socSource, range, range == null ? -1 : 0, rangeSource,
                null, "", tempAvg, battVoltage, battCurrent, powerKw(battVoltage, battCurrent),
                null, null, Collections.emptyList(), false, analysisStartedAtMs, 0L, 0, 0,
                null, null, tempAvg, lvBatteryV, null, Collections.emptyList(),
                dcdcActive == null ? null : dcdcActive != 0d, null, null, null, dcChargeKw,
                null, null, null, null, null, null, null, null, e22hFlowJson(range));
        result.telemetrySources = e22hSources();
        return result;
    }

    private String e22hFlowJson(Double rangeKm) {
        Double obcV = EvccApiChannel.scalar(308282952, 0, 1000);
        Double obcA = EvccApiChannel.scalar(308282950, 0, 200);
        Double chargeEtaMin = EvccApiChannel.scalar(306185647, 0, 1440);
        Double ccLine = EvccApiChannel.scalar(E22hCapiSignals.OBC_CC_LINE, 0, 15);
        Double cpLine = EvccApiChannel.scalar(E22hCapiSignals.OBC_CP_LINE, 0, 15);
        Double dcCc2 = EvccApiChannel.scalar(E22hCapiSignals.DC_CC2_LINE, 0, 15);
        Double v2lCc = EvccApiChannel.scalar(E22hCapiSignals.V2L_CC_LINE, 0, 15);
        Double obcHandle = E22hCapiSignals.acHandle(ccLine, cpLine, dcCc2);
        Double dcHandle = E22hCapiSignals.dcHandle(ccLine, cpLine, dcCc2);
        Double rangeMode = EvccApiChannel.scalar(ApvpBatteryStream.RANGE_MODE, 1, 2);
        Double ratedRemain = rangeMode != null && rangeMode == VehicleProfile.RANGE_RATED ? rangeKm : null;
        Double climateW = EvccApiChannel.scalar(CapiHybridSignals.CLIMATE_POWER_W, 0, 25500);
        Double acChargeKw = EvccApiChannel.scalar(E22hCapiSignals.AC_CHARGE_KW, 0, 25);
        Double driveW = EvccApiChannel.scalar(E22hCapiSignals.DRIVE_POWER_W, -200_000, 250_000);
        Double otherW = EvccApiChannel.scalar(E22hCapiSignals.OTHER_POWER_W, 0, 25500);
        Double tripAvgElc = EvccApiChannel.scalar(E22hCapiSignals.TRIP_AVG_ELC, -20, 100);

        StringBuilder b = new StringBuilder("{");
        b.append("\"obcV\":").append(Snapshot.number(obcV))
                .append(",\"obcA\":").append(Snapshot.number(obcA))
                .append(",\"obcHandle\":").append(Snapshot.number(obcHandle))
                .append(",\"dcHandle\":").append(Snapshot.number(dcHandle))
                .append(",\"chargeEtaMin\":").append(Snapshot.number(chargeEtaMin))
                .append(",\"rangeMode\":").append(Snapshot.number(rangeMode))
                .append(",\"ratedRemainKm\":").append(Snapshot.number(ratedRemain))
                .append(",\"climatePowerW\":").append(Snapshot.number(climateW))
                .append(",\"e22hAcChargeKw\":").append(Snapshot.number(acChargeKw))
                .append(",\"e22hDrivePowerW\":").append(Snapshot.number(driveW))
                .append(",\"e22hOtherPowerW\":").append(Snapshot.number(otherW))
                .append(",\"e22hTripAvgElc\":").append(Snapshot.number(tripAvgElc))
                .append(",\"e22hV2lPlugged\":").append(E22hCapiSignals.v2lPlugged(v2lCc));
        b.append(",\"ageMs\":{");
        long now = System.currentTimeMillis();
        for (int i = 0; i < AGE_IDS.length; i++) {
            EvccApiChannel.Reading r = EvccApiChannel.reading(AGE_IDS[i], -1e9, 1e9);
            Long at = r != null && r.updatedAtMs > 0 ? r.updatedAtMs : null;
            b.append(i > 0 ? "," : "").append('"').append(AGE_KEYS[i]).append("\":")
                    .append(at == null ? "null" : String.valueOf(Math.max(0, now - at)));
        }
        return b.append("}}").toString();
    }

    private String e22hSources() {
        org.json.JSONObject out = new org.json.JSONObject();
        try {
            CarSignals.Value displayed = CarSignals.get(CarSignals.Q.SOC_DISPLAY);
            if (displayed.known()) out.put("socCar", displayed.source);
            addEvccSource(out, "battVoltageV", BATT_VOLTAGE_V, 50, 1000);
            addEvccSource(out, "battCurrentA", BATT_CURRENT_A, -600, 600);
            addEvccSource(out, "battTempAvgC", HV_TEMP_AVG_C, -40, 120);
            addEvccSource(out, "rangeKm", RANGE_KM, 0, 1500);
            addEvccSource(out, "lvBatteryV", LV_BATTERY_V, 6, 20);
            addEvccSource(out, "dcdcOn", DCDC_ACTIVE, 0, 1);
            addEvccSource(out, "dcChargeKw", DC_CHARGE_KW, 0, 400);
            addEvccSource(out, "obcV", 308282952, 0, 1000);
            addEvccSource(out, "obcA", 308282950, 0, 200);
            addEvccSource(out, "chargeEtaMin", 306185647, 0, 1440);
            addEvccSource(out, "climatePowerW", CapiHybridSignals.CLIMATE_POWER_W, 0, 25500);
            addEvccSource(out, "e22hAcChargeKw", E22hCapiSignals.AC_CHARGE_KW, 0, 25);
            addEvccSource(out, "e22hDrivePowerW", E22hCapiSignals.DRIVE_POWER_W, -200_000, 250_000);
            addEvccSource(out, "e22hOtherPowerW", E22hCapiSignals.OTHER_POWER_W, 0, 25500);
            addEvccSource(out, "e22hTripAvgElc", E22hCapiSignals.TRIP_AVG_ELC, -20, 100);
        } catch (org.json.JSONException impossible) { throw new IllegalStateException(impossible); }
        return out.toString();
    }

    private static void addEvccSource(org.json.JSONObject out, String field, int key, double lo, double hi)
            throws org.json.JSONException {
        EvccApiChannel.Reading r = EvccApiChannel.reading(key, lo, hi);
        if (r != null) out.put(field, r.displaySource());
    }

    /**
     * Energy left when neither the BMS (CAN) nor the car (VHAL) gave one: the last BMS window seen x SOC, or the
     * driving-calibrated Wh per SOC point x SOC once measured, shown with "≈"; null without a SOC or before calibrated.
     */
    static Double estimatedEnergyWh(Double soc) {
        double perSoc = VehicleProfile.whPerSoc();
        if (!Double.isFinite(perSoc) && VehicleProfile.whPerSocMeasured()) perSoc = VehicleProfile.whPerSocFlow();
        return soc == null || !Double.isFinite(perSoc) ? null : perSoc * soc;
    }

    /**
     * The car's pack energy (Wh); null when it does not report one. The Galaxy E5 keeps EV_BATTERY_LEVEL at 0.0 with
     * any SOC (EVCC logs and the car, 2026-12), so a zero with a SOC above 1 % means "not reported", never an empty pack.
     */
    static Double packEnergy(Double wh, Double soc) {
        if (wh == null) return null;
        return wh <= 0 && (soc == null || soc > 1) ? null : wh;
    }

    private synchronized void ensureClient() {
        if (observer != null || VehicleProfile.usesEvccOnlySignals()) return;
        observer = VhalStream.shared();
        observer.addListener(listener);
        Log.i(TAG, "Read-only battery observer attached");
    }

    private synchronized void acceptScalar(boolean floating, int propertyId, Number integerValue,
                                           Number floatValue) {
        double value = floating ? floatValue.doubleValue() : integerValue.doubleValue();
        if (dx11 != null) {
            if (!ApvpBatteryStream.lynk08ScalarSupported(propertyId)) return;
            if (!ApvpBatteryStream.lynk08ValueValid(propertyId, value)) {
                observedScalars.remove(propertyId);
                observedAtMs.remove(propertyId);
                return;
            }
        } else if (!VehicleProfile.usesE245Protocols() || !isTrackedScalar(propertyId)) return;
        if (VehicleProfile.readsCapiHybridTelemetry() && !CapiHybridSignals.valid(propertyId, value)) {
            observedScalars.remove(propertyId);
            observedAtMs.remove(propertyId);
            return;
        }
        if (Double.isFinite(value)) {
            if (propertyId == HV_BATT_CAP) VehicleProfile.observeCapacity(value);
            if (propertyId == ApvpBatteryStream.SENSOR_COUNT) VehicleProfile.observeSensorCount((int) value);
            observedScalars.put(propertyId, value);
            observedAtMs.put(propertyId, System.currentTimeMillis());
            if (loggedScalarProperties.add(propertyId))
                Log.i(TAG, "Observed battery property " + propertyId + " = " + value);
        }
    }

    private static boolean isTrackedScalar(int propertyId) {
        return propertyId == SOC_PERCENT || propertyId == SOC_DISPLAY || propertyId == SOC_APVP ||
                propertyId == RANGE_KM || propertyId == ENERGY_WH || propertyId == BATTERY_TEMP ||
                propertyId == CELL_MAX_V || propertyId == CELL_MIN_V || isApvpScalar(propertyId);
    }

    /** Scalars that arrive on the APVP subscription (dropped together when it disconnects). */
    private static boolean isApvpScalar(int propertyId) {
        if (VehicleProfile.hasApvpHybridFuelReadings() && CapiHybridSignals.nativeFuelKey(propertyId)) return true;
        return propertyId == BATT_CURRENT_A || propertyId == BATT_VOLTAGE_V ||
                propertyId == HV_TEMP_MAX_C || propertyId == HV_TEMP_MIN_C || propertyId == HV_TEMP_AVG_C ||
                propertyId == LV_BATTERY_V || propertyId == SOC_RAW || propertyId == SOC_APVP ||
                propertyId == DCDC_ACTIVE || propertyId == DCDC_HI_A || propertyId == DCDC_LO_A ||
                propertyId == DC_CHARGE_STATE || propertyId == DC_CHARGE_KW ||
                propertyId == CABIN_THERM_W || propertyId == BATT_THERM_W ||
                propertyId == CABIN_EGY_DISTBN_W || propertyId == BATT_THM_EGY_DISTBN_W || propertyId == DCDC_W ||
                propertyId == ISG_CURRENT_A || propertyId == ISG_VOLTAGE_V || propertyId == TOT_DRIVE_PWR ||
                propertyId == BATT_CAP_ESTIMD || propertyId == HV_BATT_CAP || isFlowId(propertyId) ||
                propertyId == ApvpBatteryStream.CELL_U_MAX || propertyId == ApvpBatteryStream.CELL_U_MIN ||
                propertyId == ApvpBatteryStream.SENSOR_COUNT || propertyId == ApvpBatteryStream.RANGE_MODE ||
                propertyId == ApvpBatteryStream.FULL_RANGE || propertyId == ApvpBatteryStream.RATED_REMAIN ||
                propertyId == ApvpBatteryStream.SPEED_MS || propertyId == CapiHybridSignals.HOLD_SOC ||
                (propertyId >= ApvpBatteryStream.DX11_DISPLAY_SOC && propertyId <= ApvpBatteryStream.DX11_TOTAL_CHRG_MIN);
    }

    private static boolean isFlowId(int propertyId) {
        for (int id : FLOW_IDS) if (id == propertyId) return true;
        return false;
    }

    /** {"relay":1,...,"ageMs":{"pack":800,...}} from EVCC (when enabled) with per-signal fallback to native APVP. */
    private synchronized String flowJson(boolean evccMode) {
        StringBuilder b = new StringBuilder("{");
        for (int i = 0; i < FLOW_IDS.length; i++) {
            Double value = dx11 != null && FLOW_IDS[i] == 291504192
                    ? dx11Number(Lynk08Vhal.CHARGE_TARGET_SOC, 1, 100, evccMode)
                    : readApvpScalar(FLOW_IDS[i], -1e9, 1e9);
            b.append(i > 0 ? "," : "").append('"').append(FLOW_KEYS[i]).append("\":").append(Snapshot.number(value));
        }
        if (dx11 != null) {
            Double charging = dx11Number(Lynk08Vhal.CHARGE_STATE, 0, 31, evccMode);
            Double connector = dx11Number(Lynk08Vhal.CONNECTOR_STATE, 0, 31, evccMode);
            String kind = lynk08ChargingKind(charging, connector, readApvpScalar(DC_CHARGE_STATE, 0, 13),
                    readApvpScalar(306185799, 0, 12));
            Double whlV = readApvpScalar(ApvpBatteryStream.WHL_MOT_V, 0, 1000);
            Double whlA = readApvpScalar(ApvpBatteryStream.WHL_MOT_A, -1000, 1000);
            Double whlW = whlV != null && whlA != null ? Double.valueOf(whlV * whlA) : null;
            b.append(",\"dx11EstimatedRangeKm\":").append(Snapshot.number(readApvpScalar(ApvpBatteryStream.DX11_ELECTRIC_RANGE, 0, 1500)))
                    .append(",\"dx11ChargeState\":").append(Snapshot.number(charging))
                    .append(",\"dx11ConnectorState\":").append(Snapshot.number(connector))
                    .append(",\"dx11ChargingKind\":").append(kind == null ? "null" : org.json.JSONObject.quote(kind))
                    .append(",\"whlMotV\":").append(Snapshot.number(whlV))
                    .append(",\"whlMotA\":").append(Snapshot.number(whlA))
                    .append(",\"whlMotW\":").append(Snapshot.number(whlW));
        } else if (VehicleProfile.readsE245HybridTelemetry()) {
            // the traction motor (IEM WhlMotSys); IsgUDc / IsgIDc is the generator on this hybrid
            Double whlV = readApvpScalar(ApvpBatteryStream.WHL_MOT_V, 0, 1000);
            Double whlA = readApvpScalar(ApvpBatteryStream.WHL_MOT_A, -1000, 1000);
            Double whlW = whlV != null && whlA != null ? Double.valueOf(whlV * whlA) : null;
            b.append(",\"whlMotV\":").append(Snapshot.number(whlV))
                    .append(",\"whlMotA\":").append(Snapshot.number(whlA))
                    .append(",\"whlMotW\":").append(Snapshot.number(whlW));
        }
        // range display mode (1 rated, 2 dynamic) and the full-charge range under it
        b.append(",\"rangeMode\":").append(Snapshot.number(readApvpScalar(ApvpBatteryStream.RANGE_MODE, 0, 10)))
         .append(",\"fullRangeKm\":").append(Snapshot.number(readApvpScalar(ApvpBatteryStream.FULL_RANGE, 1, 2000)));
        Double ratedRemain = readApvpScalar(ApvpBatteryStream.RATED_REMAIN, 0, 2000);
        if (ratedRemain != null && !Double.isFinite(CarSignals.givenRange(ratedRemain))) ratedRemain = null;
        b.append(",\"ratedRemainKm\":").append(Snapshot.number(ratedRemain));
        b.append(",\"climatePowerW\":").append(Snapshot.number(readApvpScalar(CapiHybridSignals.CLIMATE_POWER_W, 0, 2046)))
         .append(",\"batteryClimatePowerW\":").append(Snapshot.number(readApvpScalar(CapiHybridSignals.BATTERY_CLIMATE_POWER_W, 0, 204600)));
        b.append(",\"ageMs\":{");
        long now = System.currentTimeMillis();
        for (int i = 0; i < AGE_IDS.length; i++) {
            int ageId = AGE_IDS[i] == CABIN_THERM_W ? cabinThermalKey()
                    : AGE_IDS[i] == BATT_THERM_W ? batteryThermalKey() : AGE_IDS[i];
            Long at = null;
            if (evccMode) {
                EvccApiChannel.Reading r = EvccApiChannel.reading(ageId, -1e9, 1e9);
                if (r != null && r.updatedAtMs > 0) at = r.updatedAtMs;
            }
            if (at == null) at = observedAtMs.get(ageId);
            if (at == null) {
                NativeCanSignals.Reading can = NativeCanFallback.reading(ageId, -1e9, 1e9);
                if (can != null) at = can.atMs;
            }
            b.append(i > 0 ? "," : "").append('"').append(AGE_KEYS[i]).append("\":").append(at == null ? "null" : String.valueOf(Math.max(0, now - at)));
        }
        return b.append("}}").toString();
    }

    /** Empty = confirmed idle; null = no decisive sample. A plugged-in handle alone is insufficient. */
    static String lynk08ChargingKind(Double state, Double connector, Double dc, Double obc) {
        int key = lynk08ChargeSource(state, connector, dc, obc);
        if (key == Lynk08Vhal.CHARGE_STATE) {
            if (Lynk08Vhal.isDcChargingState(state)) return "dc";
            if (Lynk08Vhal.isAcChargingState(state)) return "ac";
            return "";
        }
        if (key == DC_CHARGE_STATE) return (dc == 2 || dc == 12) ? "dc" : "";
        return key == 306185799 ? "ac" : null;
    }

    private static int lynk08ChargeSource(Double state, Double connector, Double dc, Double obc) {
        if (state != null && (Lynk08Vhal.isDcChargingState(state) || Lynk08Vhal.isAcChargingState(state))) {
            return Lynk08Vhal.CHARGE_STATE;
        }
        if (state != null && Lynk08Vhal.isIdleChargeState(state)
                && connector != null && Lynk08Vhal.isDisconnectedPlugState(connector)) {
            return Lynk08Vhal.CHARGE_STATE;
        }
        if (dc != null && (dc == 2 || dc == 12)) return DC_CHARGE_STATE;
        if (obc != null && obc == 2) return 306185799;
        if (dc != null && obc != null && (dc == 0 || dc == 10) && (obc == 0 || obc == 10)) return DC_CHARGE_STATE;
        return 0;
    }

    private synchronized void acceptCellTempArray(int[] raw) {
        int[] decoded = decodeCellTemp(raw);
        if (decoded == null) return;
        Integer previous = cellTemps.put(decoded[0], decoded[1]);
        VehicleProfile.observeSensorNumber(decoded[0]);
        if (previous == null)
            Log.i(TAG, "Cell temperature sensor " + decoded[0] + " = " + decoded[1] + " C, total " +
                    cellTemps.size() + "/" + VehicleProfile.sensorCount());
    }

    /**
     * Plain HvBattCellTInfo multiplex (firmware without the struct). Whole degrees C, no offset: on build 244520 every
     * sensor read 20 while the float HvBattTMax/TMin read 20.5. Sensors 5-12 are coolant, bus bars, BMS board and
     * air, so no pack min/max bound applies; cellTempPair already limits it to -40..120.
     */
    private synchronized void acceptPlainCellTemp(int sensor, int tempC) {
        Integer previous = cellTemps.put(sensor, tempC);
        VehicleProfile.observeSensorNumber(sensor);
        if (previous == null)
            Log.i(TAG, "Cell temperature sensor " + sensor + " = " + tempC + " C (plain signals), total " +
                    cellTemps.size() + "/" + VehicleProfile.sensorCount());
    }

    /** PA_HvBattCellTinfo_Res data[6] = valid, temp+40, sensor 1..HvBattCellTNr, 0, 0, 0; returns {sensor, degC} or null. */
    static int[] decodeCellTemp(int[] raw) {
        if (raw == null || raw.length < 3) return null;
        int valid = byteValue(raw[0]), offsetTemp = byteValue(raw[1]), sensor = byteValue(raw[2]);
        int temp = offsetTemp - 40;
        if (valid != 1 || sensor < 1 || sensor > VehicleProfile.MAX_SENSORS || offsetTemp < 0 ||
                temp < -40 || temp > 120) return null;
        return new int[]{sensor, temp};
    }

    private synchronized List<CellTemp> cellTempSnapshot() {
        ArrayList<CellTemp> out = new ArrayList<>();
        for (int sensor = 1; sensor <= VehicleProfile.MAX_SENSORS; sensor++) {
            Integer temp = cellTemps.get(sensor);
            if (temp != null) out.add(new CellTemp(sensor, temp));
        }
        return out;
    }

    private synchronized void acceptCellArray(int[] raw) {
        if (!VehicleProfile.usesE245Protocols()) return;
        DecodedCells struct = decodeCells(raw);
        if (struct.cellCount > 0) VehicleProfile.observeCells(struct.cellCount);
        List<CellSample> decoded = struct.cells;
        cellPayloadCount++;
        lastCellPayloadLength = raw == null ? 0 : raw.length;
        if (decoded.isEmpty()) {
            if (cellPayloadCount == 1)
                Log.i(TAG, "Cell struct received: " + lastCellPayloadLength +
                        " integers, no valid six-byte record decoded");
            return;
        }
        int previousCount = observedCells.size();
        long now = System.currentTimeMillis();
        for (CellSample sample : decoded) {
            observedCells.put(sample.cell, sample);
            if (analyzing) cells.put(sample.cell, sample);
        }
        lastObservedCellUpdateAtMs = now;
        if (analyzing) lastCellUpdateAtMs = now;
        if (observedCells.size() != previousCount || cellPayloadCount == 1)
            Log.i(TAG, "Cell struct received: " + lastCellPayloadLength + " integers, decoded " +
                    decoded.size() + " records, total " + observedCells.size() + "/" +
                    VehicleProfile.cellCount());
    }

    private synchronized List<CellSample> cellSnapshot() {
        ArrayList<CellSample> out = new ArrayList<>(cells.values());
        Collections.sort(out, new Comparator<CellSample>() {
            @Override public int compare(CellSample a, CellSample b) { return a.cell - b.cell; }
        });
        return out;
    }

    /** Decodes the observed 24-byte payload: valid, U1, U2, U3, U4 high, U4 low. */
    /**
     * PA_HvBattCellUIInfo_Res: records of six bytes {valid, frame, frames, number, value high, value low}; value =
     * 13 bits of mV (the low 3 bits are flags). frames = cells + 3 on every record. Frame 0 carries the cell count in
     * number (and the pack voltage in 0.1 V), frame 1 the highest cell (number, mV), frame 2 the lowest, frame 3.. the
     * cells, number = frame - 2. Checked on 468 records from EX5 and Galaxy E5 logs (116 / 118 / 134 cells).
     * Until 1.6.6 the frame was read as the cell number: cells 1-2 showed the max/min record and the last two were lost.
     */
    static List<CellSample> decodeCellSamples(int[] raw) { return decodeCells(raw).cells; }

    static final class DecodedCells {
        final List<CellSample> cells = new ArrayList<>();
        /** From frame 0, else frames - 3 of any valid record; 0 when unknown. */
        int cellCount;
    }

    static DecodedCells decodeCells(int[] raw) {
        DecodedCells best = new DecodedCells();
        if (raw == null || raw.length < 6) return best;
        int lastOffset = Math.min(5, raw.length - 6);
        for (int offset = 0; offset <= lastOffset; offset++) {
            DecodedCells candidate = new DecodedCells();
            int records = 0;
            for (int i = offset; i + 5 < raw.length; i += 6) {
                int valid = byteValue(raw[i]), frame = byteValue(raw[i + 1]), frames = byteValue(raw[i + 2]);
                int number = byteValue(raw[i + 3]), high = byteValue(raw[i + 4]), low = byteValue(raw[i + 5]);
                if (valid != 1 || frame < 0 || frames < 4 || number < 0 || high < 0 || low < 0 || frame >= frames) continue;
                int cells = frames - 3;
                if (cells > VehicleProfile.MAX_CELLS) continue;
                records++;
                int packed = (high << 8) | low, millivolts = packed >>> 3;
                if (frame == 0) {
                    if (number == cells) candidate.cellCount = cells;
                    continue;
                }
                if (candidate.cellCount == 0) candidate.cellCount = cells;
                if (frame < 3 || number != frame - 2 || number > cells) continue; // 1 = highest, 2 = lowest
                if (millivolts >= 2000 && millivolts <= 5000)
                    candidate.cells.add(new CellSample(number, frames, frame, millivolts, packed & 7));
            }
            if (records > 0 && (candidate.cells.size() > best.cells.size() || best.cellCount == 0)) best = candidate;
        }
        return best;
    }

    private static int byteValue(int value) { return value >= -128 && value <= 255 ? value & 0xff : -1; }

    static Double value(Map<Integer, ?> values, int id, double low, double high) {
        Object raw = values == null ? null : values.get(id);
        if (!(raw instanceof Number)) return null;
        double number = ((Number) raw).doubleValue();
        return Double.isFinite(number) && number >= low && number <= high ? number : null;
    }

    private synchronized Double readScalar(Map<Integer, ?> floats, Map<Integer, ?> integers, int id,
                                           double low, double high) {
        if (dx11 != null) return dx11Number(id, low, high, EvccApiChannel.useEvcc());
        if (EvccApiChannel.useEvcc()) {
            Double ev = EvccApiChannel.scalar(id, low, high);
            if (ev != null) return ev;
        }
        return VehicleProfile.usesEvccOnlySignals() ? null : reading(floats, integers, id, low, high);
    }

    private synchronized Double readApvpScalar(int id, double low, double high) {
        if (dx11 != null) return dx11Number(id, low, high, EvccApiChannel.useEvcc());
        if (EvccApiChannel.useEvcc()) {
            Double ev = EvccApiChannel.scalar(id, low, high);
            if (ev != null) return ev;
        }
        if (VehicleProfile.usesEvccOnlySignals()) return null;
        Double nativeApvp = apvpConnected ? value(observedScalars, id, low, high) : null;
        return nativeApvp != null ? nativeApvp : NativeCanFallback.scalar(id, low, high);
    }

    private synchronized Double reading(Map<Integer, ?> floats, Map<Integer, ?> integers, int id,
                                        double low, double high) {
        Double found = value(observedScalars, id, low, high);
        if (VehicleProfile.readsCapiHybridTelemetry())
            return found != null ? found : NativeCanFallback.scalar(id, low, high); // never reuse E245 vendor VHAL IDs
        if (found == null) found = value(floats, id, low, high);
        if (found == null) found = value(integers, id, low, high);
        return found != null ? found : NativeCanFallback.scalar(id, low, high);
    }

    private Double dx11Number(int key, double low, double high, boolean evcc) {
        CarSignals.Value value = dx11Reading(key, low, high, evcc);
        return value.known() ? value.v : null;
    }

    /** The DX11's VHAL IDs and the app's canonical APVP keys are separate namespaces. */
    synchronized CarSignals.Value dx11Reading(int key, double low, double high, boolean evcc) {
        if (dx11 == null || !VehicleProfile.usesLynk08Signals()) return CarSignals.Value.NONE;
        if (evcc) {
            EvccApiChannel.Reading r = EvccApiChannel.reading(key, low, high);
            if (r != null) return new CarSignals.Value(r.value, r.displaySource());
        }
        Lynk08Vhal.Signal signal = null;
        if (key == CarSignals.TYPE_EV_BATTERY_PERCENTAGE) {
            CarSignals.Value display = dx11.reading(Lynk08Vhal.Signal.DISPLAY);
            if (display.known()) return display;
            display = dx11.reading(Lynk08Vhal.Signal.CLUSTER);
            if (display.known()) return display;
            key = ApvpBatteryStream.DX11_DISPLAY_SOC;
        } else if (key == RANGE_KM) {
            signal = Lynk08Vhal.Signal.RANGE;
        } else {
            signal = Lynk08Vhal.byKey(key);
        }
        if (signal != null) {
            CarSignals.Value v = dx11.reading(signal);
            return v.known() && v.v >= low && v.v <= high ? v : CarSignals.Value.NONE;
        }
        if (!apvpConnected || !ApvpBatteryStream.lynk08ScalarSupported(key)) return CarSignals.Value.NONE;
        Double raw = value(observedScalars, key, low, high);
        return raw == null ? CarSignals.Value.NONE
                : new CarSignals.Value(raw, "APVP " + ApvpBatteryStream.lynk08SignalNames().get(key));
    }

    private String dx11HybridJson(boolean evcc) {
        org.json.JSONObject o = new org.json.JSONObject();
        try {
            putOpt(o, "fuelRangeKm", dx11Number(Lynk08Vhal.FUEL_RANGE_ID, 0, 2000, evcc));
            putOpt(o, "combinedRangeKm", dx11Number(Lynk08Vhal.KEY_COMBINED_RANGE, 0, 3000, evcc));
            putOpt(o, "fuelPct", dx11Number(Lynk08Vhal.FUEL_PERCENT_ID, 0, 100, evcc));
            putOpt(o, "hybridHoldSoc", dx11Number(Lynk08Vhal.HYBRID_HOLD_SOC_ID, 0, 100, evcc));
            putOpt(o, "hybridBatteryMode", dx11Number(Lynk08Vhal.HYBRID_BATTERY_MODE_ID, 0, 10, evcc));
            putOpt(o, "apvpBatteryUsageMode", dx11Number(ApvpBatteryStream.DX11_BATT_USAGE_MODE, 0, 7, evcc));
            putOpt(o, "regenLevel", dx11Number(Lynk08Vhal.REGEN_LEVEL_ID, 0, 10, evcc));
            putOpt(o, "driveMode", dx11Number(Lynk08Vhal.DRIVE_MODE_ID, 0, 255, evcc));
            putOpt(o, "engineMileageKm", dx11Number(Lynk08Vhal.ENGINE_MILEAGE_ID, 0, 2_000_000, evcc));
            putOpt(o, "fuelSavedL", dx11Number(Lynk08Vhal.FUEL_SAVED_ID, 0, 1_000_000, evcc));
            putOpt(o, "engineRpm", dx11Number(ApvpBatteryStream.DX11_ENGINE_RPM, 0, 10000, evcc));
            putOpt(o, "propulsionMode", dx11Number(ApvpBatteryStream.DX11_PROPULSION_MODE, 0, 20, evcc));

            putOpt(o, "tripAvgElc", dx11Number(Lynk08Vhal.TRIP_AVG_ELC_ID, 0, 200, evcc));
            putOpt(o, "tripAvgFuel", dx11Number(Lynk08Vhal.TRIP_AVG_FUEL_ID, 0, 100, evcc));
            putOpt(o, "tripDistanceKm", dx11Number(Lynk08Vhal.TRIP_DISTANCE_ID, 0, 1_000_000, evcc));
            putOpt(o, "tripAvgSpeed", dx11Number(Lynk08Vhal.TRIP_AVG_SPEED_ID, 0, 300, evcc));
            putOpt(o, "tripDurationS", dx11Number(Lynk08Vhal.TRIP_DURATION_ID, 0, 100_000_000, evcc));

            putOpt(o, "energyDrivingPct", dx11Number(Lynk08Vhal.ENERGY_DRIVING_ID, 0, 100, evcc));
            putOpt(o, "energyClimatePct", dx11Number(Lynk08Vhal.ENERGY_CLIMATE_ID, 0, 100, evcc));
            putOpt(o, "energyBatteryPct", dx11Number(Lynk08Vhal.ENERGY_BATTERY_ID, 0, 100, evcc));
            putOpt(o, "energyOtherPct", dx11Number(Lynk08Vhal.ENERGY_OTHER_ID, 0, 100, evcc));

            putOpt(o, "cabinTempC", dx11Number(Lynk08Vhal.CABIN_TEMP_ID, -50, 100, evcc));
            putOpt(o, "ambientTempC", dx11Number(Lynk08Vhal.AMBIENT_TEMP_ID, -50, 100, evcc));
            putOpt(o, "thermalRunaway", dx11Number(Lynk08Vhal.THERMAL_RUNAWAY_ID, 0, 10, evcc));
            putOpt(o, "batteryWarning", dx11Number(Lynk08Vhal.BATTERY_WARNING_ID, 0, 10, evcc));
            putOpt(o, "chargePlugType", dx11Number(Lynk08Vhal.CHARGE_PLUG_TYPE_ID, 0, 10, evcc));
            putOpt(o, "chargeMaxCurrentA", dx11Number(Lynk08Vhal.CHARGE_MAX_CURRENT_ID, 0, 200, evcc));
            putOpt(o, "maintenanceKm", dx11Number(Lynk08Vhal.MAINTENANCE_KM_ID, 0, 100_000, evcc));
            putOpt(o, "maintenanceDays", dx11Number(Lynk08Vhal.MAINTENANCE_DAYS_ID, 0, 2000, evcc));

            putOpt(o, "tirePressureFl", dx11Number(Lynk08Vhal.KEY_TIRE_P_FL, 0.5, 6.0, evcc));
            putOpt(o, "tirePressureFr", dx11Number(Lynk08Vhal.KEY_TIRE_P_FR, 0.5, 6.0, evcc));
            putOpt(o, "tirePressureRl", dx11Number(Lynk08Vhal.KEY_TIRE_P_RL, 0.5, 6.0, evcc));
            putOpt(o, "tirePressureRr", dx11Number(Lynk08Vhal.KEY_TIRE_P_RR, 0.5, 6.0, evcc));
            putOpt(o, "tireTempFl", dx11Number(Lynk08Vhal.KEY_TIRE_T_FL, -40, 150, evcc));
            putOpt(o, "tireTempFr", dx11Number(Lynk08Vhal.KEY_TIRE_T_FR, -40, 150, evcc));
            putOpt(o, "tireTempRl", dx11Number(Lynk08Vhal.KEY_TIRE_T_RL, -40, 150, evcc));
            putOpt(o, "tireTempRr", dx11Number(Lynk08Vhal.KEY_TIRE_T_RR, -40, 150, evcc));

            putOpt(o, "acChargeW", dx11Number(ApvpBatteryStream.DX11_AC_CHARGE_W, 0, 50000, evcc));
            putOpt(o, "v2lPowerW", dx11Number(ApvpBatteryStream.DX11_V2L_POWER_W, 0, 50000, evcc));
            putOpt(o, "v2lEnergyKwh", dx11Number(ApvpBatteryStream.DX11_V2L_ENERGY_KWH, 0, 200, evcc));
            putOpt(o, "thermPrecond", dx11Number(ApvpBatteryStream.DX11_THERM_PRECOND, 0, 5, evcc));
            putOpt(o, "powerLimit", dx11Number(ApvpBatteryStream.DX11_POWER_LIMIT, 0, 10, evcc));
            putOpt(o, "totalChrgMin", dx11Number(ApvpBatteryStream.DX11_TOTAL_CHRG_MIN, 0, 100000, evcc));
        } catch (org.json.JSONException impossible) { throw new IllegalStateException(impossible); }
        return o.length() == 0 ? "null" : o.toString();
    }

    private static void putOpt(org.json.JSONObject o, String key, Double v) throws org.json.JSONException {
        if (v != null && Double.isFinite(v)) o.put(key, v);
    }

    private String dx11Sources(boolean evcc) {
        org.json.JSONObject sources = new org.json.JSONObject();
        try {
            addSource(sources, "dx11EstimatedRangeKm", ApvpBatteryStream.DX11_ELECTRIC_RANGE, evcc);
            addSource(sources, "socCar", CarSignals.TYPE_EV_BATTERY_PERCENTAGE, evcc);
            addSource(sources, "nominalWh", Lynk08Vhal.CAPACITY_WH, evcc);
            addSource(sources, "hvBattCap", HV_BATT_CAP, evcc);
            addSource(sources, "battVoltageV", BATT_VOLTAGE_V, evcc);
            addSource(sources, "battCurrentA", BATT_CURRENT_A, evcc);
            addSource(sources, "lvBatteryV", LV_BATTERY_V, evcc);
            addSource(sources, "dcdcOn", DCDC_ACTIVE, evcc);
            int deciding = lynk08ChargeSource(dx11Number(Lynk08Vhal.CHARGE_STATE, 0, 31, evcc),
                    dx11Number(Lynk08Vhal.CONNECTOR_STATE, 0, 31, evcc),
                    readApvpScalar(DC_CHARGE_STATE, 0, 13), readApvpScalar(306185799, 0, 12));
            if (deciding != 0) addSource(sources, "dx11ChargingKind", deciding, evcc);
            addSource(sources, "dx11ChargeState", Lynk08Vhal.CHARGE_STATE, evcc);
            addSource(sources, "dx11ConnectorState", Lynk08Vhal.CONNECTOR_STATE, evcc);
            addSource(sources, "dcdcHiA", DCDC_HI_A, evcc);
            addSource(sources, "dcdcLoA", DCDC_LO_A, evcc);
            addSource(sources, "dcdcW", DCDC_W, evcc);
            addSource(sources, "dcChargeState", DC_CHARGE_STATE, evcc);
            addSource(sources, "dcChargeKw", DC_CHARGE_KW, evcc);
            addSource(sources, "socRaw", SOC_RAW, evcc);
            addSource(sources, "cabinThermW", CABIN_THERM_W, evcc);
            addSource(sources, "battThermW", BATT_THERM_W, evcc);
            addSource(sources, "isgCurrentA", ISG_CURRENT_A, evcc);
            addSource(sources, "isgVoltageV", ISG_VOLTAGE_V, evcc);
            addSource(sources, "whlMotA", ApvpBatteryStream.WHL_MOT_A, evcc);
            addSource(sources, "whlMotV", ApvpBatteryStream.WHL_MOT_V, evcc);
            addSource(sources, "totDrivePwr", TOT_DRIVE_PWR, evcc);
            for (int i = 0; i < FLOW_IDS.length; i++) {
                int id = FLOW_IDS[i] == 291504192 ? Lynk08Vhal.CHARGE_TARGET_SOC : FLOW_IDS[i];
                addSource(sources, FLOW_KEYS[i], id, evcc);
            }
            addSource(sources, "fuelRangeKm", Lynk08Vhal.FUEL_RANGE_ID, evcc);
            addSource(sources, "combinedRangeKm", Lynk08Vhal.KEY_COMBINED_RANGE, evcc);
            addSource(sources, "fuelPct", Lynk08Vhal.FUEL_PERCENT_ID, evcc);
            addSource(sources, "hybridHoldSoc", Lynk08Vhal.HYBRID_HOLD_SOC_ID, evcc);
            addSource(sources, "hybridBatteryMode", Lynk08Vhal.HYBRID_BATTERY_MODE_ID, evcc);
            addSource(sources, "apvpBatteryUsageMode", ApvpBatteryStream.DX11_BATT_USAGE_MODE, evcc);
            addSource(sources, "regenLevel", Lynk08Vhal.REGEN_LEVEL_ID, evcc);
            addSource(sources, "driveMode", Lynk08Vhal.DRIVE_MODE_ID, evcc);
            addSource(sources, "engineMileageKm", Lynk08Vhal.ENGINE_MILEAGE_ID, evcc);
            addSource(sources, "fuelSavedL", Lynk08Vhal.FUEL_SAVED_ID, evcc);
            addSource(sources, "engineRpm", ApvpBatteryStream.DX11_ENGINE_RPM, evcc);
            addSource(sources, "propulsionMode", ApvpBatteryStream.DX11_PROPULSION_MODE, evcc);
            addSource(sources, "tripAvgElc", Lynk08Vhal.TRIP_AVG_ELC_ID, evcc);
            addSource(sources, "tripAvgFuel", Lynk08Vhal.TRIP_AVG_FUEL_ID, evcc);
            addSource(sources, "tripDistanceKm", Lynk08Vhal.TRIP_DISTANCE_ID, evcc);
            addSource(sources, "tripAvgSpeed", Lynk08Vhal.TRIP_AVG_SPEED_ID, evcc);
            addSource(sources, "tripDurationS", Lynk08Vhal.TRIP_DURATION_ID, evcc);
            addSource(sources, "energyDrivingPct", Lynk08Vhal.ENERGY_DRIVING_ID, evcc);
            addSource(sources, "energyClimatePct", Lynk08Vhal.ENERGY_CLIMATE_ID, evcc);
            addSource(sources, "energyBatteryPct", Lynk08Vhal.ENERGY_BATTERY_ID, evcc);
            addSource(sources, "energyOtherPct", Lynk08Vhal.ENERGY_OTHER_ID, evcc);
            addSource(sources, "cabinTempC", Lynk08Vhal.CABIN_TEMP_ID, evcc);
            addSource(sources, "ambientTempC", Lynk08Vhal.AMBIENT_TEMP_ID, evcc);
            addSource(sources, "thermalRunaway", Lynk08Vhal.THERMAL_RUNAWAY_ID, evcc);
            addSource(sources, "batteryWarning", Lynk08Vhal.BATTERY_WARNING_ID, evcc);
            addSource(sources, "chargePlugType", Lynk08Vhal.CHARGE_PLUG_TYPE_ID, evcc);
            addSource(sources, "chargeMaxCurrentA", Lynk08Vhal.CHARGE_MAX_CURRENT_ID, evcc);
            addSource(sources, "maintenanceKm", Lynk08Vhal.MAINTENANCE_KM_ID, evcc);
            addSource(sources, "maintenanceDays", Lynk08Vhal.MAINTENANCE_DAYS_ID, evcc);
            addSource(sources, "tirePressureFl", Lynk08Vhal.KEY_TIRE_P_FL, evcc);
            addSource(sources, "tirePressureFr", Lynk08Vhal.KEY_TIRE_P_FR, evcc);
            addSource(sources, "tirePressureRl", Lynk08Vhal.KEY_TIRE_P_RL, evcc);
            addSource(sources, "tirePressureRr", Lynk08Vhal.KEY_TIRE_P_RR, evcc);
            addSource(sources, "tireTempFl", Lynk08Vhal.KEY_TIRE_T_FL, evcc);
            addSource(sources, "tireTempFr", Lynk08Vhal.KEY_TIRE_T_FR, evcc);
            addSource(sources, "tireTempRl", Lynk08Vhal.KEY_TIRE_T_RL, evcc);
            addSource(sources, "tireTempRr", Lynk08Vhal.KEY_TIRE_T_RR, evcc);
            addSource(sources, "acChargeW", ApvpBatteryStream.DX11_AC_CHARGE_W, evcc);
            addSource(sources, "v2lPowerW", ApvpBatteryStream.DX11_V2L_POWER_W, evcc);
            addSource(sources, "v2lEnergyKwh", ApvpBatteryStream.DX11_V2L_ENERGY_KWH, evcc);
            addSource(sources, "thermPrecond", ApvpBatteryStream.DX11_THERM_PRECOND, evcc);
            addSource(sources, "powerLimit", ApvpBatteryStream.DX11_POWER_LIMIT, evcc);
            addSource(sources, "totalChrgMin", ApvpBatteryStream.DX11_TOTAL_CHRG_MIN, evcc);
        } catch (org.json.JSONException impossible) { throw new IllegalStateException(impossible); }
        return sources.toString();
    }

    private void addSource(org.json.JSONObject fields, String field, int key, boolean evcc) throws org.json.JSONException {
        CarSignals.Value v = dx11Reading(key, -1e9, 1e9, evcc);
        if (v.known()) fields.put(field, v.source);
    }

    /** Native-only reading (ignores EVCC), for Settings fallback diagnostics. */
    synchronized Double nativeScalar(int id, double low, double high) {
        if (VehicleProfile.usesEvccOnlySignals()) return null;
        if (dx11 != null) return dx11Number(id, low, high, false);
        if (isApvpScalar(id)) {
            Double nativeApvp = apvpConnected ? value(observedScalars, id, low, high) : null;
            return nativeApvp != null ? nativeApvp : NativeCanFallback.scalar(id, low, high);
        }
        return reading(VhalStream.floats(), VhalStream.ints(), id, low, high);
    }

    synchronized String nativeScalarSource(int key, double low, double high) {
        if (VehicleProfile.usesEvccOnlySignals()) return "";
        if (apvpValue(key, low, high) != null) return "APVP";
        if (!isApvpScalar(key) && (value(observedScalars, key, low, high) != null
                || value(VhalStream.floats(), key, low, high) != null || value(VhalStream.ints(), key, low, high) != null)
                && !VehicleProfile.readsCapiHybridTelemetry()) return "VHAL";
        NativeCanSignals.Reading can = NativeCanFallback.reading(key, low, high);
        return can == null ? "" : can.source;
    }

    /** Label E245 fallback fields only when CAN really won; preserve existing labels for the normal streams. */
    private String nativeCanSources() throws org.json.JSONException {
        org.json.JSONObject out = new org.json.JSONObject();
        int[] ids = {HV_BATT_CAP, BATT_VOLTAGE_V, BATT_CURRENT_A, HV_TEMP_AVG_C, HV_TEMP_MIN_C, HV_TEMP_MAX_C};
        String[] fields = {"hvBattCap", "battVoltageV", "battCurrentA", "battTempAvgC", "battTempMinC", "battTempMaxC"};
        for (int i = 0; i < ids.length; i++) {
            if (EvccApiChannel.reading(ids[i], -1e9, 1e9) != null) continue;
            String source = nativeScalarSource(ids[i], -1e9, 1e9);
            if (source.startsWith("CAN ")) out.put(fields[i], source);
        }
        return out.toString();
    }

    synchronized boolean hasLynk08VhalValues() { return dx11 != null && dx11.available(); }
    synchronized boolean vhalConnected() { return observer != null && observer.isConnected(); }
    synchronized boolean apvpConnected() { return apvpConnected; }
    synchronized int nativeCellCount() { return cells.size(); }
    synchronized int nativeCellTempCount() { return cellTemps.size(); }

    synchronized int nativeApvpScalarCount() {
        if (!apvpConnected) return 0;
        int n = 0;
        for (Integer id : observedScalars.keySet()) if (id != null && isApvpScalar(id)) n++;
        return n;
    }

    /**
     * A plug-in hybrid on the E245 paths (Galaxy Starship 7): fuel and combined range, fuel level, engine speed. Each
     * value EVCC Open API first, then the built-in VHAL / APVP channel; a missing one is left out of the JSON.
     */
    private String e245HybridJson(Map<Integer, Float> floats, Map<Integer, Integer> integers) {
        org.json.JSONObject o = new org.json.JSONObject();
        try {
            Double combined = readScalar(floats, integers, RANGE_KM, 0, 3000);
            putOpt(o, "combinedRangeKm", combined != null ? combined : probedRangeKm); // the stream may not push it
            Double fuelRange = readScalar(floats, integers, FUEL_RANGE_KM, 0, 2000), fuelPct = readScalar(floats, integers, FUEL_PERCENT, 0, 100);
            // both 0 together right after the head unit starts (6 of 26 fleet logs): not given yet, not an empty tank
            if (VehicleProfile.zeroFuelPairIsUnreported() && fuelRange != null && fuelPct != null
                    && fuelRange == 0 && fuelPct == 0) fuelRange = fuelPct = null;
            putOpt(o, "fuelRangeKm", fuelRange);
            putOpt(o, "fuelPct", fuelPct);
            putOpt(o, "engineRpm", readApvpScalar(ApvpBatteryStream.DX11_ENGINE_RPM, 0, 10000));
            if (VehicleProfile.readsCapiHybridTelemetry()) putOpt(o, "hybridHoldSoc",
                    readApvpScalar(CapiHybridSignals.HOLD_SOC, 0, 100));
            if (VehicleProfile.hasApvpHybridFuelReadings()) putOpt(o, "fuelLiters",
                    readApvpScalar(CapiHybridSignals.FUEL_LITERS, 0, 200));
        } catch (org.json.JSONException ignored) { }
        return o.toString();
    }

    /** Actual property provenance for source-scoped hybrid telemetry (the Data page must not label it VHAL). */
    private String capiHybridSources() throws org.json.JSONException {
        org.json.JSONObject out = new org.json.JSONObject();
        CarSignals.Value displayed = CarSignals.get(CarSignals.Q.SOC_DISPLAY);
        if (displayed.known()) out.put("socCar", displayed.source);
        capiHybridSource(out, "hvBattCap", HV_BATT_CAP, 0, 1000000);
        capiHybridSource(out, "battVoltageV", BATT_VOLTAGE_V, 0, 1000);
        capiHybridSource(out, "battCurrentA", BATT_CURRENT_A, -1000, 1000);
        capiHybridSource(out, "cellMaxV", ApvpBatteryStream.CELL_U_MAX, 2, 5);
        capiHybridSource(out, "cellMinV", ApvpBatteryStream.CELL_U_MIN, 2, 5);
        capiHybridSource(out, "sensors", ApvpBatteryStream.SENSOR_COUNT, 1, VehicleProfile.MAX_SENSORS);
        capiHybridSource(out, "battTempMaxC", HV_TEMP_MAX_C, -40, 120);
        capiHybridSource(out, "battTempMinC", HV_TEMP_MIN_C, -40, 120);
        capiHybridSource(out, "battTempAvgC", HV_TEMP_AVG_C, -40, 120);
        capiHybridSource(out, "sohPct", EvccApiChannel.CAN_SOH_PCT, 0.1, 100);
        capiHybridSource(out, "roomWh", EvccApiChannel.CAN_ROOM_WH, 0, 163800);
        capiHybridSource(out, "bms", EvccApiChannel.CAN_ENERGY_LEFT, 0, 163800);
        capiHybridSource(out, "socWindow", EvccApiChannel.CAN_SOC_MIN, 0, 20);
        capiHybridSource(out, "combinedRangeKm", RANGE_KM, 0, 3000);
        capiHybridSource(out, "fuelRangeKm", FUEL_RANGE_KM, 0, 2000);
        capiHybridSource(out, "fuelPct", FUEL_PERCENT, 0, 100);
        if (VehicleProfile.hasApvpHybridFuelReadings())
            capiHybridSource(out, "fuelLiters", CapiHybridSignals.FUEL_LITERS, 0, 200);
        capiHybridSource(out, "engineRpm", ApvpBatteryStream.DX11_ENGINE_RPM, 0, 10000);
        capiHybridSource(out, "hybridHoldSoc", CapiHybridSignals.HOLD_SOC, 0, 100);
        capiHybridSource(out, "lvBatteryV", LV_BATTERY_V, 6, 20);
        capiHybridSource(out, "socRaw", SOC_RAW, 0, 100);
        capiHybridSource(out, "dcdcHiA", DCDC_HI_A, 0, 50);
        capiHybridSource(out, "dcdcLoA", DCDC_LO_A, 0, 300);
        capiHybridSource(out, "dcdcW", DCDC_W, 0, 10000);
        capiHybridSource(out, "dcdcOn", DCDC_ACTIVE, 0, 1);
        capiHybridSource(out, "dcChargeState", DC_CHARGE_STATE, 0, 13);
        capiHybridSource(out, "dcChargeKw", DC_CHARGE_KW, 0, 400);
        capiHybridSource(out, "isgVoltageV", ISG_VOLTAGE_V, 0, 1000);
        capiHybridSource(out, "isgCurrentA", ISG_CURRENT_A, -1000, 1000);
        capiHybridSource(out, "whlMotV", ApvpBatteryStream.WHL_MOT_V, 0, 1000);
        capiHybridSource(out, "whlMotA", ApvpBatteryStream.WHL_MOT_A, -1000, 1000);
        capiHybridSource(out, "cabinThermW", cabinThermalKey(), 0, thermalMaxW());
        capiHybridSource(out, "battThermW", batteryThermalKey(), 0, thermalMaxW());
        capiHybridSource(out, "climatePowerW", CapiHybridSignals.CLIMATE_POWER_W, 0, 2046);
        capiHybridSource(out, "batteryClimatePowerW", CapiHybridSignals.BATTERY_CLIMATE_POWER_W, 0, 204600);
        for (int i = 0; i < FLOW_IDS.length; i++) capiHybridSource(out, FLOW_KEYS[i], FLOW_IDS[i], -1e9, 1e9);
        if (!EvccApiChannel.cells().isEmpty() || VehicleProfile.seenCells() > 0)
            out.put("seenCells", "APVP PA_HvBattCellUIInfo_Res frame 0");
        return out.toString();
    }

    private void capiHybridSource(org.json.JSONObject out, String field, int key, double low, double high)
            throws org.json.JSONException {
        EvccApiChannel.Reading ev = EvccApiChannel.reading(key, low, high);
        if (ev != null) out.put(field, ev.displaySource());
        else if (apvpValue(key, low, high) != null) out.put(field, "APVP");
        else {
            NativeCanSignals.Reading can = NativeCanFallback.reading(key, low, high);
            if (can != null) out.put(field, can.source);
        }
    }

    synchronized Double nativeRangeKm() {
        if (VehicleProfile.usesEvccOnlySignals()) return null;
        if (VehicleProfile.readsCapiHybridTelemetry()) {
            Double ap = apvpValue(ApvpBatteryStream.DX11_ELECTRIC_RANGE, 0, 1500);
            return ap != null ? ap : NativeCanFallback.scalar(EV_RANGE_KM, 0, 1500);
        }
        if (VehicleProfile.rangeRemainingIsCombined()) return reading(VhalStream.floats(), VhalStream.ints(), EV_RANGE_KM, 0d, 1500d);
        if (dx11 != null) return dx11Number(RANGE_KM, 0, 1500, false);
        Double v = reading(VhalStream.floats(), VhalStream.ints(), RANGE_KM, 0d, 1500d);
        return v != null ? v : probedRangeKm;
    }

    synchronized String nativeRangeSource() {
        if (VehicleProfile.usesEvccOnlySignals()) return "";
        NativeCanSignals.Reading can = NativeCanFallback.reading(EV_RANGE_KM, 0, 1500);
        if (can != null && apvpValue(ApvpBatteryStream.DX11_ELECTRIC_RANGE, 0, 1500) == null) return can.source;
        if (VehicleProfile.readsCapiHybridTelemetry()) return nativeRangeKm() != null
                ? "APVP DstEstimdToEmptyForDrvgElecIndcdDstToEmpty" : "";
        if (VehicleProfile.rangeRemainingIsCombined())
            return reading(VhalStream.floats(), VhalStream.ints(), EV_RANGE_KM, 0d, 1500d) != null ? "VHAL SENSOR_TYPE_ENDURANCE_MILEAGE_EV" : "";
        if (dx11 != null) return dx11Reading(RANGE_KM, 0, 1500, false).source;
        Double v = reading(VhalStream.floats(), VhalStream.ints(), RANGE_KM, 0d, 1500d);
        return v != null ? "VHAL RANGE_REMAINING" : probedRangeKm != null ? "CarPropertyManager RANGE_REMAINING" : "";
    }

    /** Picks range (km) from EVCC, else VHAL cache, else CarPropertyManager probe; never auto-unboxes a null Double. */
    static Double pickRange(EvccApiChannel.Reading evRange, Double vhalRange, Double probedRange) {
        if (evRange != null && Double.isFinite(evRange.value)) return evRange.value;
        return vhalRange != null ? vhalRange : probedRange;
    }

    /** Index into SOC_IDS of the first SOC that reads (in range), -1 when none does. */
    static int pickSoc(java.util.function.IntFunction<Double> read) {
        for (int i = 0; i < SOC_IDS.length; i++) if (read.apply(SOC_IDS[i]) != null) return i;
        return -1;
    }

    /**
     * Pack power now (kW, + out of the pack) from the cached voltage and current the snapshot uses; null when no channel
     * is connected or either is missing. Cheap (no snapshot, no I/O): BatteryLogger reads it every second.
     */
    synchronized Double packPowerKw() {
        if (VehicleProfile.usesBoschSignals()) return null; // Directional integration is not yet verified for this route.
        boolean evccLive = EvccApiChannel.useEvcc() && EvccApiChannel.isConnected();
        if (!apvpConnected && !evccLive) return null;
        return powerKw(readApvpScalar(BATT_VOLTAGE_V, 0d, 1000d), readApvpScalar(BATT_CURRENT_A, -1000d, 1000d));
    }

    /**
     * Whether the engine may be putting energy in now, for the one-second split of driving use: false on a car without
     * one; on a plug-in hybrid true while EngNSafeEngN (APVP) is above 0 rpm or unknown. Cheap, cached values only.
     */
    synchronized boolean engineMayRun() {
        if (!VehicleProfile.hasCombustionEngine()) return false;
        Double rpm = dx11 != null ? dx11Number(ApvpBatteryStream.DX11_ENGINE_RPM, 0, 10000, EvccApiChannel.useEvcc())
                : readApvpScalar(ApvpBatteryStream.DX11_ENGINE_RPM, 0, 10000);
        return rpm == null || rpm > 0;
    }

    static Double powerKw(Double voltageV, Double currentA) {
        if (voltageV == null || currentA == null) return null;
        double power = voltageV * currentA / 1000d;
        return Double.isFinite(power) ? power : null;
    }

    /**
     * Most recent arrival time (epoch ms, this device's clock) of any tracked reading, cell or scalar;
     * 0 before any data has ever arrived. The page compares it to its own clock to show data freshness and
     * flag stale values. Read-only: this only reports observation times already recorded by the stream.
     */
    public synchronized long lastUpdatedMs() {
        long max = Math.max(lastObservedCellUpdateAtMs, lastCellUpdateAtMs);
        for (Long at : observedAtMs.values()) if (at != null && at > max) max = at;
        if (dx11 != null) max = Math.max(max, dx11.updatedAt());
        max = Math.max(max, NativeCanFallback.lastUpdatedMs());
        long ev = EvccApiChannel.lastUpdatedMs();
        return Math.max(max, ev);
    }

    /** An APVP scalar by the app's key (ApvpBatteryStream ids), null when missing, out of range or the stream is down. */
    synchronized Double apvpValue(int key, double low, double high) {
        return apvpConnected ? value(observedScalars, key, low, high) : null;
    }

    public void close() {
        if (nativeCan != null) nativeCan.close();
        if (apvp != null) apvp.close();
        synchronized (this) {
            if (rangeExecutor != null) rangeExecutor.shutdownNow();
            if (observer != null) { observer.removeListener(listener); observer = null; }
        }
    }

    /** EVCC-only profile: no fallback to another platform's caches or raw frame layout. */
    private Snapshot readBoschSnapshot() {
        if (!EvccApiChannel.isConnected()) return unavailableSnapshot();
        EvccApiChannel.Reading display = EvccApiChannel.reading(CarSignals.TYPE_EV_BATTERY_PERCENTAGE, 0, 100);
        EvccApiChannel.Reading rangeReading = EvccApiChannel.reading(EV_RANGE_KM, 0, 1500);
        Double range = rangeReading == null ? null : Double.valueOf(rangeReading.value);
        EvccApiChannel.Reading voltageReading = EvccApiChannel.reading(BATT_VOLTAGE_V, 0, BoschBatterySignals.PACK_VOLTAGE_MAX);
        EvccApiChannel.Reading currentReading = EvccApiChannel.reading(BATT_CURRENT_A,
                -BoschBatterySignals.PACK_CURRENT_LIMIT, BoschBatterySignals.PACK_CURRENT_LIMIT);
        Double voltage = voltageReading == null ? null : Double.valueOf(voltageReading.value);
        Double current = currentReading == null ? null : Double.valueOf(currentReading.value);
        Double connector = EvccApiChannel.scalar(BoschBatterySignals.CONNECTOR_STATE, 0, 4);
        Double charge = EvccApiChannel.scalar(BoschBatterySignals.CHARGE_STATE, 1, 9);
        BoschBatterySignals.ChargingWork work = EvccApiChannel.boschChargingWork();
        String flow = boschFlowJson(connector, charge, work);
        Snapshot snapshot = new Snapshot(true, display == null ? null : Double.valueOf(display.value),
                display == null ? "" : display.displaySource(), range, range == null ? -1 : 0,
                rangeReading == null ? "" : rangeReading.displaySource(), null, "",
                null, voltage, current, BoschBatterySignals.powerMagnitudeKw(voltage, current),
                null, null, Collections.emptyList(), false, 0, 0, 0, 0,
                null, null, null, EvccApiChannel.scalar(LV_BATTERY_V, 6, 20), null, Collections.emptyList(),
                null, null, null, null, work != null && "dc".equals(work.kind) ? Double.valueOf(work.powerKw) : null,
                null, null, null, null, null, null, null, null, flow);
        org.json.JSONObject sources = new org.json.JSONObject();
        try {
            if (display != null) sources.put("socCar", display.displaySource());
            if (rangeReading != null) sources.put("rangeKm", rangeReading.displaySource());
            if (voltageReading != null) sources.put("battVoltageV", voltageReading.displaySource());
            if (currentReading != null) sources.put("battCurrentA", currentReading.displaySource());
            if (work != null) {
                EvccApiChannel.Reading workV = EvccApiChannel.reading(BoschBatterySignals.CHARGING_WORK_V, 50, 1000);
                EvccApiChannel.Reading workA = EvccApiChannel.reading(BoschBatterySignals.CHARGING_WORK_A, -1000, 1000);
                if (workV != null) sources.put("chargingWorkV", workV.displaySource());
                if (workA != null) sources.put("chargingWorkA", workA.displaySource());
                if ("ac".equals(work.kind)) {
                    if (workV != null) sources.put("obcV", workV.displaySource());
                    if (workA != null) sources.put("obcA", workA.displaySource());
                } else if (workV != null && workA != null) {
                    sources.put("dcChargeKw", workV.displaySource() + " × " + workA.displaySource());
                }
            }
            org.json.JSONObject hybrid = new org.json.JSONObject();
            EvccApiChannel.Reading fuel = EvccApiChannel.reading(FUEL_RANGE_KM, 0, 2000);
            if (fuel != null) { hybrid.put("fuelRangeKm", fuel.value); sources.put("fuelRangeKm", fuel.displaySource()); }
            snapshot.hybridJson = hybrid.toString();
            snapshot.telemetrySources = sources.toString();
        } catch (org.json.JSONException impossible) { throw new IllegalStateException(impossible); }
        return snapshot;
    }

    /** Display-ready semantics stay in the adapter layer; unknown state remains JSON null. */
    static String boschFlowJson(Double connector, Double charge) {
        return boschFlowJson(connector, charge, null);
    }

    static String boschFlowJson(Double connector, Double charge, BoschBatterySignals.ChargingWork work) {
        String kind = BoschBatterySignals.chargingKind(charge, connector);
        String connectorLabel = connector == null ? null : BoschBatterySignals.connectorLabel(connector);
        String chargeLabel = charge == null ? null : BoschBatterySignals.chargeStateLabel(charge);
        String workJson = work == null ? "" : ",\"chargingWorkV\":" + work.voltage + ",\"chargingWorkA\":" + work.current
                + ",\"chargingWorkKw\":" + work.powerKw
                + ("ac".equals(work.kind) ? ",\"obcV\":" + work.voltage + ",\"obcA\":" + work.current : "");
        return "{\"reportedChargingKind\":" + (kind == null ? "null" : org.json.JSONObject.quote(kind))
                + ",\"connectorState\":" + Snapshot.number(connector) + ",\"chargeState\":" + Snapshot.number(charge)
                + ",\"connectorLabel\":" + (connectorLabel == null ? "null" : org.json.JSONObject.quote(connectorLabel))
                + ",\"chargeStateLabel\":" + (chargeLabel == null ? "null" : org.json.JSONObject.quote(chargeLabel)) + workJson + "}";
    }

    private synchronized Snapshot unavailableSnapshot() {
        if (dx11 != null) VehicleProfile.observeNominalWh(Double.NaN);
        return new Snapshot(false, null, "", null, rangeStatus, "", null, "", null, null, null, null, null, null,
                cellSnapshot(), analyzing, analysisStartedAtMs, lastCellUpdateAtMs,
                cellPayloadCount, lastCellPayloadLength, null, null, null, null, null, cellTempSnapshot(),
                null, null, null, null, null, null, null, null, null, null, null, null, null, "{}");
    }

    public static final class Snapshot {
        public final boolean streamConnected;
        public final Double soc, rangeKm, energyWh, batteryTempC, battVoltageV, battCurrentA,
                battPowerKw, cellMaxV, cellMinV, battTempMaxC, battTempMinC, battTempAvgC, lvBatteryV, socRaw,
                dcdcHiA, dcdcLoA, dcChargeKw;
        /** HvCabinThermPwrCns, HvBattThermPwrCns, HvConvPwrAct (W); IsgIDc (A), IsgUDc (V); TotDrvPwrAct raw (log only). */
        public final Double cabinThermW, battThermW, dcdcW, isgCurrentA, isgVoltageV, totDrivePwr;
        /** Raw battery estimate (not HV SOH) and the HV battery's rated capacity in Ah. */
        public final Double battCapEstimd, hvBattCap;
        /** Pre-serialised energy-flow scalars (see FLOW_KEYS) plus per-card ageMs; "{}" when the APVP stream is down. */
        public final String flowJson;
        private String telemetrySources = "null";
        private String hybridJson = "null";
        /** DcDcActvd == 1 (ConversionToLVSide); null until seen. */
        public final Boolean dcdcOn;
        /** DCChrgSt raw enum, 0 = Idle; null until seen. */
        public final Integer dcChargeState;
        public final List<CellTemp> cellTemps;
        public final int cellTempCount;
        public final String socSource, rangeSource;
        /** "bms" (CAN HvBattEgyAvlDcha1), "car" (VHAL EV_BATTERY_LEVEL) or "" (none: estimated from the SOC). */
        public final String energySource;
        public final int rangeStatus;
        public final List<CellSample> cells;
        public final boolean analyzing, analysisComplete;
        public final long analysisStartedAtMs, lastCellUpdateAtMs;
        public final int cellPayloadCount, lastCellPayloadLength;

        Snapshot(boolean streamConnected, Double soc, String socSource, Double rangeKm, int rangeStatus,
                 String rangeSource, Double energyWh, String energySource, Double batteryTempC, Double battVoltageV, Double battCurrentA, Double battPowerKw,
                 Double cellMaxV, Double cellMinV, List<CellSample> cells, boolean analyzing,
                 long analysisStartedAtMs, long lastCellUpdateAtMs, int cellPayloadCount,
                 int lastCellPayloadLength, Double battTempMaxC, Double battTempMinC, Double battTempAvgC,
                 Double lvBatteryV, Double socRaw, List<CellTemp> cellTemps, Boolean dcdcOn, Double dcdcHiA,
                 Double dcdcLoA, Integer dcChargeState, Double dcChargeKw, Double cabinThermW, Double battThermW,
                 Double dcdcW, Double isgCurrentA, Double isgVoltageV, Double totDrivePwr,
                 Double battCapEstimd, Double hvBattCap, String flowJson) {
            this.streamConnected = streamConnected;
            this.soc = soc; this.socSource = socSource; this.rangeKm = rangeKm; this.energyWh = energyWh;
            this.energySource = energySource;
            this.rangeStatus = rangeStatus; this.rangeSource = rangeSource;
            this.batteryTempC = batteryTempC; this.battVoltageV = battVoltageV;
            this.battCurrentA = battCurrentA; this.battPowerKw = battPowerKw;
            this.cellMaxV = cellMaxV; this.cellMinV = cellMinV;
            this.cells = cells;
            this.analyzing = analyzing;
            this.analysisComplete = VehicleProfile.cellCount() > 0 && cells.size() >= VehicleProfile.cellCount();
            this.analysisStartedAtMs = analysisStartedAtMs;
            this.lastCellUpdateAtMs = lastCellUpdateAtMs;
            this.cellPayloadCount = cellPayloadCount;
            this.lastCellPayloadLength = lastCellPayloadLength;
            this.battTempMaxC = battTempMaxC; this.battTempMinC = battTempMinC; this.battTempAvgC = battTempAvgC;
            this.lvBatteryV = lvBatteryV; this.socRaw = socRaw;
            this.cellTemps = cellTemps;
            this.cellTempCount = cellTemps.size();
            this.dcdcOn = dcdcOn; this.dcdcHiA = dcdcHiA; this.dcdcLoA = dcdcLoA;
            this.dcChargeState = dcChargeState; this.dcChargeKw = dcChargeKw;
            this.cabinThermW = cabinThermW; this.battThermW = battThermW; this.dcdcW = dcdcW;
            this.isgCurrentA = isgCurrentA; this.isgVoltageV = isgVoltageV; this.totDrivePwr = totDrivePwr;
            this.battCapEstimd = battCapEstimd; this.hvBattCap = hvBattCap;
            this.flowJson = flowJson;
        }

        public String toJson() {
            return "{\"streamConnected\":" + streamConnected + ",\"soc\":" + number(soc) +
                    ",\"socSource\":\"" + socSource + "\",\"rangeKm\":" + number(rangeKm) +
                    ",\"rangeStatus\":" + rangeStatus + ",\"rangeSource\":\"" + rangeSource + "\"" +
                    ",\"energyWh\":" + number(energyWh) +
                    ",\"energySource\":\"" + energySource + "\"" +
                    ",\"energyEstWh\":" + number(energyWh != null ? null : estimatedEnergyWh(soc)) +
                    ",\"batteryTempC\":" + number(batteryTempC) +
                    ",\"battVoltageV\":" + number(battVoltageV) +
                    ",\"battCurrentA\":" + number(battCurrentA) +
                    ",\"battPowerKw\":" + number(battPowerKw) +
                    ",\"cellMaxV\":" + number(cellMaxV) + ",\"cellMinV\":" + number(cellMinV) +
                    ",\"expectedCellCount\":" + VehicleProfile.cellCount() +
                    ",\"vehicle\":" + VehicleProfile.json() +
                    ",\"analyzing\":" + analyzing + ",\"analysisComplete\":" + analysisComplete +
                    ",\"analysisStartedAtMs\":" + analysisStartedAtMs +
                    ",\"lastCellUpdateAtMs\":" + lastCellUpdateAtMs +
                    ",\"cellPayloadCount\":" + cellPayloadCount +
                    ",\"lastCellPayloadLength\":" + lastCellPayloadLength +
                    ",\"cells\":" + cellsJson(cells) +
                    ",\"battTempMaxC\":" + number(battTempMaxC) + ",\"battTempMinC\":" + number(battTempMinC) +
                    ",\"battTempAvgC\":" + number(battTempAvgC) + ",\"lvBatteryV\":" + number(lvBatteryV) +
                    ",\"socRaw\":" + number(socRaw) +
                    ",\"expectedCellTempCount\":" + VehicleProfile.sensorCount() +
                    ",\"cellTempCount\":" + cellTempCount + ",\"cellTemps\":" + cellsJson(cellTemps) +
                    ",\"dcdcOn\":" + dcdcOn + ",\"dcdcHiA\":" + number(dcdcHiA) + ",\"dcdcLoA\":" + number(dcdcLoA) +
                    ",\"dcChargeState\":" + dcChargeState + ",\"dcChargeKw\":" + number(dcChargeKw) +
                    ",\"cabinThermW\":" + number(cabinThermW) + ",\"battThermW\":" + number(battThermW) + ",\"dcdcW\":" + number(dcdcW) +
                    ",\"isgCurrentA\":" + number(isgCurrentA) + ",\"isgVoltageV\":" + number(isgVoltageV) + ",\"totDrivePwr\":" + number(totDrivePwr) +
                    ",\"battCapEstimd\":" + number(battCapEstimd) + ",\"hvBattCap\":" + number(hvBattCap) +
                    ",\"telemetrySources\":" + telemetrySources + ",\"hybrid\":" + hybridJson + ",\"flow\":" + flowJson + "}";
        }

        private static String cellsJson(List<?> cells) {
            StringBuilder out = new StringBuilder("[");
            for (int i = 0; i < cells.size(); i++) {
                if (i > 0) out.append(',');
                Object c = cells.get(i);
                out.append(c instanceof CellTemp ? ((CellTemp) c).toJson() : ((CellSample) c).toJson());
            }
            return out.append(']').toString();
        }

        private static String number(Double value) {
            return value == null ? "null" : String.format(Locale.US, "%.3f", value);
        }
    }

    public static final class CellSample {
        public final int cell, u2, u3, millivolts, flags;
        CellSample(int cell, int u2, int u3, int millivolts, int flags) {
            this.cell = cell; this.u2 = u2; this.u3 = u3;
            this.millivolts = millivolts; this.flags = flags;
        }
        String toJson() {
            return "{\"cell\":" + cell + ",\"u2\":" + u2 + ",\"u3\":" + u3 +
                    ",\"millivolts\":" + millivolts + ",\"flags\":" + flags + "}";
        }
    }

    public static final class CellTemp {
        public final int sensor, tempC;
        CellTemp(int sensor, int tempC) { this.sensor = sensor; this.tempC = tempC; }
        String toJson() { return "{\"sensor\":" + sensor + ",\"tempC\":" + tempC + "}"; }
    }
}
