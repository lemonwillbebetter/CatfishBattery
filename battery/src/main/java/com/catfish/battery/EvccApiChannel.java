package com.catfish.battery;

import android.content.ActivityNotFoundException;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.os.IBinder;
import android.os.RemoteException;
import android.util.Log;

import com.catfish.battery.EvccApiProtocol.ApiInfo;
import com.catfish.battery.EvccApiProtocol.CallbackStub;
import com.catfish.battery.EvccApiProtocol.EventType;
import com.catfish.battery.EvccApiProtocol.OperationResult;
import com.catfish.battery.EvccApiProtocol.Permission;
import com.catfish.battery.EvccApiProtocol.PropertyDescriptor;
import com.catfish.battery.EvccApiProtocol.PropertyRecord;
import com.catfish.battery.EvccApiProtocol.PropertySelector;
import com.catfish.battery.EvccApiProtocol.RootProxy;
import com.catfish.battery.EvccApiProtocol.SessionInfo;
import com.catfish.battery.EvccApiProtocol.SessionProxy;
import com.catfish.battery.EvccApiProtocol.Source;
import com.catfish.battery.EvccApiProtocol.SourceState;
import com.catfish.battery.EvccApiProtocol.Status;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/**
 * EVCC Open API data channel with per-property automatic fallback to the built-in channels.
 *
 * Two modes (persisted in {@code battery_channel} prefs, default {@link Mode#EVCC}):
 * - {@link Mode#EVCC}: binds read-only to {@code com.kooo.evcc.evccapi.BIND}, subscribes in one batch to every
 *   battery/vehicle property, and serves live EVCC readings first. Any property that EVCC cannot provide (EVCC not
 *   installed, unauthorized, disconnected, source unavailable, property missing/pending/out-of-range) transparently
 *   falls back to the built-in channels.
 * - {@link Mode#NATIVE}: uses only Catfish Battery's built-in VHAL / APVP / CAN / CarPropertyManager channels.
 *   Never binds to EVCC.
 */
final class EvccApiChannel {
    private static final String TAG = "CatfishEvccApi";
    private static final String PREFS = "battery_channel";
    private static final String KEY_MODE = "mode";
    private static final long[] RETRY_DELAYS_MS = { 1_000, 2_000, 5_000, 10_000, 30_000 };
    private static final long BIND_TIMEOUT_MS = 15_000L;
    private static final long RANGE_MODE_POLL_S = 60L;
    private static final long READ_FALLBACK_POLL_S = 10L;
    // ON_CHANGE is quiet while parked. Re-read only the Bosch whitelist before the six-second UI stale limit.
    private static final long BOSCH_READ_REFRESH_S = 3L;

    /** Dedicated internal keys for CAN-only BMS signals (outside APVP / VHAL id ranges). */
    static final int CAN_ENERGY_LEFT = 0x7F010001;
    static final int CAN_ROOM_WH = 0x7F010002;
    static final int CAN_SOH_PCT = 0x7F010003;
    static final int CAN_SOC_MIN = 0x7F010004;
    static final int CAN_SOC_MAX = 0x7F010005;
    static final int CAN_ODOMETER = 0x7F010006;
    /** The odometer in 0.1 km: BkpOfDstTrvldHiResl / TotDstTrvld (EVCC's CAN source has the first, 49316.9 km). */
    static final int CAN_ODOMETER_HIRES = 0x7F010007;

    enum Mode {
        NATIVE("native"),
        EVCC("evcc");

        final String id;
        Mode(String id) { this.id = id; }

        static Mode parse(String s) { return "native".equals(s) ? NATIVE : EVCC; }
    }

    enum State {
        DISABLED,
        NOT_INSTALLED,
        BINDING,
        CONNECTED,
        UNAUTHORIZED,
        SERVICE_DISABLED,
        MISSING_PERMISSION,
        INCOMPATIBLE,
        WAITING_TO_RETRY,
        DISCONNECTED
    }

    enum Route {
        EVCC,
        NATIVE,
        FALLBACK,
        UNAVAILABLE
    }

    /** One live scalar reading delivered by EVCC Open API. */
    static final class Reading {
        final double value;
        final String source;      // e.g. "APVP", "VHAL", "CAN", "GEELY_CAPI"
        final String propName;    // descriptor name or selector name
        final long updatedAtMs;
        final double rawValue;
        final String conversion;

        Reading(double value, String source, String propName, long updatedAtMs) {
            this(value, source, propName, updatedAtMs, Double.NaN, "");
        }

        Reading(double value, String source, String propName, long updatedAtMs, double rawValue, String conversion) {
            this.value = value;
            this.source = source == null ? "" : source;
            this.propName = propName == null ? "" : propName;
            this.updatedAtMs = updatedAtMs;
            this.rawValue = rawValue;
            this.conversion = conversion == null ? "" : conversion;
        }

        String displaySource() {
            StringBuilder b = new StringBuilder("EVCC");
            if (!source.isEmpty()) b.append(" · ").append(source);
            if (!propName.isEmpty()) b.append(' ').append(propName);
            if (Double.isFinite(rawValue) && !conversion.isEmpty())
                b.append(" · ").append(String.format(Locale.ROOT, "%.0f", rawValue)).append(' ').append(conversion);
            return b.toString();
        }
    }

    /** Diagnostic status of one logical property selector from EVCC (even when no value arrived). */
    static final class PropDiag {
        final String status;
        final String source;
        final String propName;
        final String message;

        PropDiag(String status, String source, String propName, String message) {
            this.status = status == null ? "" : status;
            this.source = source == null ? "" : source;
            this.propName = propName == null ? "" : propName;
            this.message = message == null ? "" : message;
        }
    }

    /** One property row shown in Settings -> Data connection -> Property link status. */
    static final class PropertyRow {
        final String group;
        final String label;
        final Route route;
        final String channelTag;
        final String sourceDetail;
        final String valueText;

        PropertyRow(String group, String label, Route route, String channelTag, String sourceDetail, String valueText) {
            this.group = group; this.label = label; this.route = route;
            this.channelTag = channelTag; this.sourceDetail = sourceDetail; this.valueText = valueText;
        }
    }

    /** Full diagnostic snapshot for Settings -> Data connection. */
    static final class StatusSnapshot {
        final Mode mode;
        final State state;
        final String detail;
        final ApiInfo apiInfo;
        final SessionInfo sessionInfo;
        final boolean readPollFallback;
        final int acceptedSubscriptions, failedSubscriptions;
        final List<SourceState> evccSources;
        final boolean nativeVhalConnected, nativeApvpConnected, nativeCanFresh;
        final int nativeVhalCount, nativeApvpCount;
        final long nativeCanAgeS;
        final String nativeCanDetail;
        final List<PropertyRow> properties;
        final int evccCount, fallbackCount, nativeCount, unavailableCount;

        StatusSnapshot(Mode mode, State state, String detail, ApiInfo apiInfo, SessionInfo sessionInfo,
                       boolean readPollFallback, int acceptedSubscriptions, int failedSubscriptions,
                       List<SourceState> evccSources, boolean nativeVhalConnected, boolean nativeApvpConnected,
                       boolean nativeCanFresh, int nativeVhalCount, int nativeApvpCount, long nativeCanAgeS,
                       List<PropertyRow> properties, int evccCount, int fallbackCount, int nativeCount, int unavailableCount) {
            this.mode = mode; this.state = state; this.detail = detail; this.apiInfo = apiInfo;
            this.sessionInfo = sessionInfo; this.readPollFallback = readPollFallback;
            this.acceptedSubscriptions = acceptedSubscriptions; this.failedSubscriptions = failedSubscriptions;
            this.evccSources = evccSources; this.nativeVhalConnected = nativeVhalConnected;
            this.nativeApvpConnected = nativeApvpConnected; this.nativeCanFresh = nativeCanFresh;
            this.nativeCanDetail = VehicleProfile.hasNativeCanStream() ? NativeCanFallback.reason() : "Waiting";
            this.nativeVhalCount = nativeVhalCount; this.nativeApvpCount = nativeApvpCount;
            this.nativeCanAgeS = nativeCanAgeS; this.properties = properties;
            this.evccCount = evccCount; this.fallbackCount = fallbackCount;
            this.nativeCount = nativeCount; this.unavailableCount = unavailableCount;
        }
    }

    /** Declarative binding from an internal key to one or more EVCC property selectors. */
    private static final class Binding {
        final int key;
        final List<PropertySelector> canSelectors;
        final List<PropertySelector> selectors;
        final List<PropertySelector> geelySelectors;

        Binding(int key, List<PropertySelector> canSelectors, List<PropertySelector> selectors, List<PropertySelector> geelySelectors) {
            this.key = key;
            this.canSelectors = canSelectors;
            this.selectors = selectors;
            this.geelySelectors = geelySelectors;
        }
    }

    private static final List<Binding> BINDINGS = buildBindings();
    private static final Map<Integer, Binding> BINDING_BY_KEY = indexBindings();
    /**
     * A plug-in hybrid on the E245 paths (VehicleProfile.readsE245HybridTelemetry: the Galaxy Starship 7): electric and
     * fuel range, fuel level, engine speed and the traction motor. Subscribed only there, so a Galaxy E5 keeps its list.
     */
    private static final List<Binding> HYBRID_BINDINGS = buildHybridBindings();
    private static final Map<Integer, Binding> HYBRID_BY_KEY = index(HYBRID_BINDINGS);
    /**
     * Energy-distribution cabin / battery thermal loads ({@code AcEgyDistbn} / {@code ThmEgyDistbn}) on hybrids where
     * {@code HvCabinThermPwrCns} / {@code HvBattThermPwrCns} stay 0 W or are absent. Subscribed only when
     * {@link VehicleProfile#usesEnergyDistributionThermalLoads()} is true.
     */
    private static final List<Binding> ENERGY_DISTBN_THERMAL_BINDINGS = Collections.unmodifiableList(Arrays.asList(
            bind(VehicleBatteryReader.CABIN_EGY_DISTBN_W, names("AcEgyDistbn"), Collections.emptyList()),
            bind(VehicleBatteryReader.BATT_THM_EGY_DISTBN_W, names("ThmEgyDistbn"), Collections.emptyList())));
    private static final Map<Integer, Binding> ENERGY_DISTBN_BY_KEY = index(ENERGY_DISTBN_THERMAL_BINDINGS);
    private static final List<Binding> CAPI_HYBRID_BINDINGS = buildCapiHybridBindings(true);
    private static final Map<Integer, Binding> CAPI_HYBRID_BY_KEY = index(CAPI_HYBRID_BINDINGS);
    private static final List<Binding> P145_HYBRID_BINDINGS = buildCapiHybridBindings(false);
    private static final Map<Integer, Binding> P145_HYBRID_BY_KEY = index(P145_HYBRID_BINDINGS);

    private static List<Binding> capiHybridBindings() {
        return VehicleProfile.hasAdaptApiHybridCluster() ? CAPI_HYBRID_BINDINGS : P145_HYBRID_BINDINGS;
    }

    private static Binding capiHybridBinding(int key) {
        return (VehicleProfile.hasAdaptApiHybridCluster() ? CAPI_HYBRID_BY_KEY : P145_HYBRID_BY_KEY).get(key);
    }

    // DX11 is a plug-in hybrid. Its standard RANGE_REMAINING is the combined fuel/electric range.
    // APVP IDs also shift between builds, so use its names and subscribe only within their source.
    private static final Lynk08Vhal.Signal[] DX11_VHAL = Lynk08Vhal.Signal.values();
    private static final Map<PropertySelector, Integer> DX11_KEYS = dx11Keys();
    private static final Map<Integer, List<PropertySelector>> DX11_BY_KEY = dx11ByKey();

    private static Map<PropertySelector, Integer> dx11Keys() {
        Map<PropertySelector, Integer> keys = new LinkedHashMap<>();
        for (Lynk08Vhal.Signal s : DX11_VHAL) {
            int key = (s == Lynk08Vhal.Signal.DISPLAY || s == Lynk08Vhal.Signal.CLUSTER)
                    ? CarSignals.TYPE_EV_BATTERY_PERCENTAGE
                    : s == Lynk08Vhal.Signal.RANGE ? VehicleBatteryReader.RANGE_KM : s.key;
            keys.put(vhal(s.id, s.area), key);
        }
        for (Map.Entry<Integer, String> e : ApvpBatteryStream.lynk08SignalNames().entrySet()) {
            keys.put(apvp(e.getValue()), e.getKey());
        }
        return Collections.unmodifiableMap(keys);
    }

    private static PropertySelector vhal(int id) {
        return vhal(id, 0);
    }

    private static PropertySelector vhal(int id, int areaId) {
        return new PropertySelector((long) id, "", Source.VHAL, areaId, null);
    }

    private static PropertySelector apvp(String name) {
        return new PropertySelector(null, name, Source.APVP, 0, null);
    }

    // E22H (Geome Xingyuan): pure EVCC CAPI route, strictly scoped to Source.CAPI area 0.
    private static final PropertySelector E22H_CLIMATE_SEL = new PropertySelector(null, "e22h.climateW", Source.CAPI, 0, null);
    private static final PropertySelector E22H_DRIVE_SEL = new PropertySelector(null, "e22h.driveW", Source.CAPI, 0, null);
    private static final PropertySelector E22H_OTHER_SEL = new PropertySelector(null, "e22h.otherW", Source.CAPI, 0, null);
    private static final List<PropertySelector> E22H_SELECTORS = e22hSelectors();
    private static final Map<Integer, List<PropertySelector>> E22H_BY_KEY = e22hByKey();

    private static List<PropertySelector> e22hSelectors() {
        List<PropertySelector> out = new ArrayList<>(E22hCapiSignals.SPECS.size() + 16);
        for (E22hCapiSignals.Spec s : E22hCapiSignals.SPECS) {
            out.add(s.selector);
            if (s.fallbackSelector != null) out.add(s.fallbackSelector);
        }
        return Collections.unmodifiableList(out);
    }

    private static Map<Integer, List<PropertySelector>> e22hByKey() {
        Map<Integer, List<PropertySelector>> byKey = new HashMap<>();
        // Primary selectors first so live zone 0x08000000 readings always outrank area 0 fallbacks.
        for (E22hCapiSignals.Spec s : E22hCapiSignals.SPECS) {
            if (s.encoding == E22hCapiSignals.Encoding.ENERGY_DISPLAY_7B) continue;
            byKey.computeIfAbsent(s.key, k -> new ArrayList<>()).add(s.selector);
        }
        for (E22hCapiSignals.Spec s : E22hCapiSignals.SPECS) {
            if (s.encoding == E22hCapiSignals.Encoding.ENERGY_DISPLAY_7B || s.fallbackSelector == null) continue;
            byKey.computeIfAbsent(s.key, k -> new ArrayList<>()).add(s.fallbackSelector);
        }
        byKey.put(CapiHybridSignals.CLIMATE_POWER_W, Collections.singletonList(E22H_CLIMATE_SEL));
        byKey.put(E22hCapiSignals.DRIVE_POWER_W, Collections.singletonList(E22H_DRIVE_SEL));
        byKey.put(E22hCapiSignals.OTHER_POWER_W, Collections.singletonList(E22H_OTHER_SEL));
        return Collections.unmodifiableMap(byKey);
    }

    private static Map<Integer, List<PropertySelector>> dx11ByKey() {
        Map<Integer, List<PropertySelector>> byKey = new HashMap<>();
        for (Map.Entry<PropertySelector, Integer> e : DX11_KEYS.entrySet()) {
            byKey.computeIfAbsent(e.getValue(), k -> new ArrayList<>()).add(e.getKey());
        }
        byKey.get(CarSignals.TYPE_EV_BATTERY_PERCENTAGE).addAll(byKey.get(ApvpBatteryStream.DX11_DISPLAY_SOC));
        return byKey;
    }

    private static List<Binding> buildBindings() {
        List<Binding> b = new ArrayList<>();
        // SOC
        b.add(bind(VehicleBatteryReader.SOC_APVP, names("HvBattSoc"), names("SignalId_HvBattSoc")));
        b.add(bind(CarSignals.TYPE_EV_BATTERY_PERCENTAGE,
                Arrays.asList(PropertySelector.byId(CarSignals.TYPE_EV_BATTERY_PERCENTAGE), PropertySelector.byName("TYPE_EV_BATTERY_PERCENTAGE")),
                Collections.emptyList()));
        b.add(bind(CarSignals.DISP_HV_BATT_LVL,
                Arrays.asList(PropertySelector.byId(CarSignals.DISP_HV_BATT_LVL), PropertySelector.byName("DispHvBattLvlOfChrg")),
                names("SignalId_DispHvBattLvlOfChrg")));
        // Driving: gear, speed, odometer
        b.add(bind(CarSignals.GEAR_SELECTION,
                Arrays.asList(PropertySelector.byId(CarSignals.GEAR_SELECTION), PropertySelector.byName("GEAR_SELECTION")),
                Collections.emptyList()));
        b.add(bind(CarSignals.CURRENT_GEAR,
                Arrays.asList(PropertySelector.byId(CarSignals.CURRENT_GEAR), PropertySelector.byName("CURRENT_GEAR")),
                Collections.emptyList()));
        b.add(bind(CarSignals.PERF_VEHICLE_SPEED,
                Arrays.asList(PropertySelector.byId(CarSignals.PERF_VEHICLE_SPEED), PropertySelector.byName("PERF_VEHICLE_SPEED")),
                Collections.emptyList()));
        b.add(bind(ApvpBatteryStream.SPEED_MS, names("VehSpdLgtA"), names("SignalId_VehSpdLgtA")));
        b.add(bind(CarSignals.PERF_ODOMETER,
                Arrays.asList(PropertySelector.byId(CarSignals.PERF_ODOMETER), PropertySelector.byName("PERF_ODOMETER")),
                Collections.emptyList()));
        b.add(bindCan(CAN_ODOMETER, canNames("BkpOfDstTrvld"), names("BkpOfDstTrvld"), Collections.emptyList()));
        b.add(bindCan(CAN_ODOMETER_HIRES, canNames("BkpOfDstTrvldHiResl", "TotDstTrvld"),
                names("BkpOfDstTrvldHiResl", "TotDstTrvld"), Collections.emptyList()));
        // Range
        b.add(bind(VehicleBatteryReader.RANGE_KM,
                Arrays.asList(PropertySelector.byId(VehicleBatteryReader.RANGE_KM), PropertySelector.byName("RANGE_REMAINING")),
                Collections.emptyList()));
        b.add(bind(ApvpBatteryStream.RATED_REMAIN, names("DstEstimdToEmptyForDrvgElecPred"), Collections.emptyList()));
        b.add(bind(ApvpBatteryStream.RANGE_MODE, names("ShowTypOfDTESet"), Collections.emptyList()));
        b.add(bind(ApvpBatteryStream.FULL_RANGE, names("DstEstimdToEmptyForTarSoc1"), Collections.emptyList()));
        b.add(bind(CarSignals.TYPE_CHARGING_ENDURANCE_MILEAGE,
                Arrays.asList(PropertySelector.byId(CarSignals.TYPE_CHARGING_ENDURANCE_MILEAGE), PropertySelector.byName("TYPE_CHARGING_ENDURANCE_MILEAGE")),
                Collections.emptyList()));
        // BMS energy & health (prefer EVCC CAN when enabled so APVP dead-zero signals cannot shadow CAN 0x286/0x298)
        b.add(bindCan(CAN_ENERGY_LEFT, canNames("HvBattEgyAvlDcha1"), names("HvBattEgyAvlDcha1"), names("SignalId_HvBattEgyAvlDcha1")));
        b.add(bindCan(CAN_ROOM_WH, canNames("HvBattEgyAvlChrg1"), names("HvBattEgyAvlChrg1"), names("SignalId_HvBattEgyAvlChrg1")));
        b.add(bindCan(CAN_SOH_PCT, canNames("HvBattEgyCdn"), names("HvBattEgyCdn"), Collections.emptyList()));
        b.add(bindCan(CAN_SOC_MIN, canNames("HvBattSocLimMin"), names("HvBattSocLimMin"), Collections.emptyList()));
        b.add(bindCan(CAN_SOC_MAX, canNames("HvBattSocLimMax"), names("HvBattSocLimMax"), Collections.emptyList()));
        b.add(bind(CarSignals.EV_BATTERY_LEVEL,
                Arrays.asList(PropertySelector.byId(CarSignals.EV_BATTERY_LEVEL), PropertySelector.byName("EV_BATTERY_LEVEL")),
                Collections.emptyList()));
        // Pack electrical & thermal
        b.add(bind(VehicleBatteryReader.BATT_VOLTAGE_V, names("HvBattUDc"), names("SignalId_HvBattUDc")));
        b.add(bind(VehicleBatteryReader.BATT_CURRENT_A, names("HvBattIDc1"), names("SignalId_HvBattIDc1")));
        b.add(bind(VehicleBatteryReader.CELL_MAX_V, Collections.singletonList(PropertySelector.byId(VehicleBatteryReader.CELL_MAX_V)), Collections.emptyList()));
        b.add(bind(VehicleBatteryReader.CELL_MIN_V, Collections.singletonList(PropertySelector.byId(VehicleBatteryReader.CELL_MIN_V)), Collections.emptyList()));
        b.add(bind(ApvpBatteryStream.CELL_U_MAX, names("CellUMax"), Collections.emptyList()));
        b.add(bind(ApvpBatteryStream.CELL_U_MIN, names("CellUMin"), Collections.emptyList()));
        b.add(bind(ApvpBatteryStream.CELL_UI_ARRAY, names("PA_HvBattCellUIInfo_Res"), Collections.emptyList()));
        b.add(bind(ApvpBatteryStream.CELL_TEMP_ARRAY, names("PA_HvBattCellTinfo_Res"), Collections.emptyList()));
        b.add(bind(ApvpBatteryStream.CELL_T_SENSOR, names("HvBattCellTInfoHvBattTSnsrNr"), Collections.emptyList()));
        b.add(bind(ApvpBatteryStream.CELL_T_VALUE, names("HvBattCellTInfoHvBattSnsrT"), Collections.emptyList()));
        b.add(bind(ApvpBatteryStream.SENSOR_COUNT, names("HvBattCellTNr"), Collections.emptyList()));
        b.add(bind(VehicleBatteryReader.HV_TEMP_MAX_C, names("HvBattTMax"), Collections.emptyList()));
        b.add(bind(VehicleBatteryReader.HV_TEMP_MIN_C, names("HvBattTMin"), Collections.emptyList()));
        b.add(bind(VehicleBatteryReader.HV_TEMP_AVG_C, names("HvBattTAvg"), Collections.emptyList()));
        b.add(bind(VehicleBatteryReader.BATTERY_TEMP, Collections.singletonList(PropertySelector.byId(VehicleBatteryReader.BATTERY_TEMP)), Collections.emptyList()));
        b.add(bind(VehicleBatteryReader.HV_BATT_CAP, names("HvBattCap"), Collections.emptyList()));
        b.add(bind(VehicleBatteryReader.BATT_CAP_ESTIMD, names("BattCpEstimdRaw"), Collections.emptyList()));
        // DC-DC & 12 V
        b.add(bind(VehicleBatteryReader.LV_BATTERY_V, names("VehBattUSysU"), Collections.emptyList()));
        b.add(bind(VehicleBatteryReader.SOC_RAW, names("BattSocRaw"), Collections.emptyList()));
        b.add(bind(VehicleBatteryReader.DCDC_ACTIVE, names("DcDcActvd"), Collections.emptyList()));
        b.add(bind(VehicleBatteryReader.DCDC_HI_A, names("IDcDcActHiSide"), Collections.emptyList()));
        b.add(bind(VehicleBatteryReader.DCDC_LO_A, names("IDcDcActLoSideIDcDcActLoSide", "IDcDcActLoSide"), Collections.emptyList()));
        b.add(bind(VehicleBatteryReader.DCDC_W, names("HvConvPwrAct"), Collections.emptyList()));
        // Loads
        b.add(bind(VehicleBatteryReader.ISG_CURRENT_A, names("IsgIDc"), Collections.emptyList()));
        b.add(bind(VehicleBatteryReader.ISG_VOLTAGE_V, names("IsgUDc"), Collections.emptyList()));
        b.add(bind(VehicleBatteryReader.TOT_DRIVE_PWR, names("TotDrvPwrAct"), Collections.emptyList()));
        b.add(bind(VehicleBatteryReader.CABIN_THERM_W, names("HvCabinThermPwrCns"), names("SignalId_HvCabinThermPwrCns")));
        b.add(bind(VehicleBatteryReader.BATT_THERM_W, names("HvBattThermPwrCns"), names("SignalId_HvBattThermPwrCns")));
        // Charging & energy-flow signals
        b.add(bind(VehicleBatteryReader.DC_CHARGE_STATE, names("DCChrgSt"), Collections.emptyList()));
        b.add(bind(VehicleBatteryReader.DC_CHARGE_KW, names("DCChaPwrAct"), names("SignalId_DCChaPwrAct")));
        b.add(bind(306185657, names("HvSysRlyStsHvSysRlySts", "HvSysRlySts"), Collections.emptyList()));
        b.add(bind(306185799, names("OnBdChrgrSt"), Collections.emptyList()));
        b.add(bind(308282952, names("OnBdChrgrUAct"), Collections.emptyList()));
        b.add(bind(308282950, names("OnBdChrgrIAct"), Collections.emptyList()));
        b.add(bind(306185797, names("OnBdChrgrHndlSts1"), Collections.emptyList()));
        b.add(bind(306185645, names("DCChrgnHndlSts"), Collections.emptyList()));
        b.add(bind(306184632, names("ChrgLidAcSts"), Collections.emptyList()));
        b.add(bind(306184633, names("ChrgLidDCorAcDcSts"), Collections.emptyList()));
        b.add(bind(308282806, names("TotSingleChrgEgy"), Collections.emptyList()));
        b.add(bind(306185647, names("HvBattChrgnTiEstimd"), names("SignalId_HvBattChrgnTiEstimd")));
        b.add(bind(308282987, names("RemnTiOfDrvChrg"), Collections.emptyList()));
        b.add(bind(291504192, names("PrpsnHvBattUsgOfChrgTarSOC"), Collections.emptyList()));
        b.add(bind(308282946, names("DchaUAct"), names("SignalId_DchaUAct")));
        b.add(bind(308282944, names("DchaIAct"), names("SignalId_DchaIAct")));
        b.add(bind(306185807, names("DischrgPwrExceedWarn"), Collections.emptyList()));
        b.add(bind(306185808, names("DischrgPwrExceedFlt"), Collections.emptyList()));
        b.add(bind(306185842, names("HvBattFullChrgCaution"), Collections.emptyList()));
        b.add(bind(306185663, names("HvBattVoltMaxSerlNr"), Collections.emptyList()));
        return Collections.unmodifiableList(b);
    }

    private static Map<Integer, Binding> indexBindings() { return index(BINDINGS); }

    private static Map<Integer, Binding> index(List<Binding> bindings) {
        Map<Integer, Binding> m = new HashMap<>();
        for (Binding b : bindings) m.put(b.key, b);
        return Collections.unmodifiableMap(m);
    }

    private static List<Binding> buildHybridBindings() {
        List<Binding> b = new ArrayList<>();
        b.add(bind(VehicleBatteryReader.EV_RANGE_KM, Arrays.asList(PropertySelector.byId(VehicleBatteryReader.EV_RANGE_KM),
                PropertySelector.byName("SENSOR_TYPE_ENDURANCE_MILEAGE_EV")), Collections.emptyList()));
        b.add(bind(VehicleBatteryReader.FUEL_RANGE_KM, Arrays.asList(PropertySelector.byId(VehicleBatteryReader.FUEL_RANGE_KM),
                PropertySelector.byName("SENSOR_TYPE_ENDURANCE_MILEAGE_FUEL")), Collections.emptyList()));
        b.add(bind(VehicleBatteryReader.FUEL_PERCENT, Arrays.asList(PropertySelector.byId(VehicleBatteryReader.FUEL_PERCENT),
                PropertySelector.byName("TYPE_FUEL_PERCENTAGE")), Collections.emptyList()));
        b.add(bind(ApvpBatteryStream.DX11_ENGINE_RPM, names("EngNSafeEngN"), Collections.emptyList()));
        b.add(bind(ApvpBatteryStream.WHL_MOT_V, names("WhlMotSysUdc"), Collections.emptyList()));
        b.add(bind(ApvpBatteryStream.WHL_MOT_A, names("WhlMotSysIdc"), Collections.emptyList()));
        return Collections.unmodifiableList(b);
    }

    /** Source-scoped Android 9 hybrids: L6 uses AdaptAPI cluster fields; P145 has verified APVP fuel / range
     * fields and no AdaptAPI. Each gets its own audited CAN reference map. No raw frame layout is inferred. */
    private static List<Binding> buildCapiHybridBindings(boolean adaptApi) {
        List<Binding> out = new ArrayList<>();
        List<Binding> base = new ArrayList<>(BINDINGS);
        base.addAll(HYBRID_BINDINGS);
        for (Binding b : base) {
            List<PropertySelector> selectors = new ArrayList<>();
            if (!CapiHybridSignals.supported(b.key) || b.key == CarSignals.PERF_VEHICLE_SPEED
                    || b.key == CarSignals.TYPE_CHARGING_ENDURANCE_MILEAGE
                    || b.key == VehicleBatteryReader.CABIN_THERM_W || b.key == VehicleBatteryReader.BATT_THERM_W
                    || (!adaptApi && b.key == 306185808)) continue; // P145 has no DischrgPwrExceedFlt
            if (b.key == CarSignals.TYPE_EV_BATTERY_PERCENTAGE) {
                if (adaptApi) selectors.add(scopedName("TYPE_EV_BATTERY_PERCENTAGE", Source.ADAPT_API, 0));
                selectors.add(scopedName("DispHvBattLvlOfChrg", Source.APVP, 0));
                addCapiCan(selectors, "DispHvBattLvlOfChrg", adaptApi);
            } else if (b.key == VehicleBatteryReader.EV_RANGE_KM) {
                if (adaptApi) selectors.add(scopedName("SENSOR_TYPE_ENDURANCE_MILEAGE_EV", Source.ADAPT_API, 0));
                selectors.add(scopedName("DstEstimdToEmptyForDrvgElecIndcdDstToEmpty", Source.APVP, 0));
                addCapiCan(selectors, "DstEstimdToEmptyForDrvgElecIndcdDstToEmpty", adaptApi);
            } else if (b.key == VehicleBatteryReader.FUEL_RANGE_KM) {
                if (adaptApi) selectors.add(scopedName("SENSOR_TYPE_ENDURANCE_MILEAGE_FUEL", Source.ADAPT_API, 0));
                else addCapiApvpCan(selectors, "DstToEmptyIndcdDstToEmpty", false);
            } else if (b.key == VehicleBatteryReader.FUEL_PERCENT) {
                if (adaptApi) selectors.add(scopedName("TYPE_FUEL_PERCENTAGE", Source.ADAPT_API, 1));
                else addCapiApvpCan(selectors, "PercOfFuLvlIndcn", false);
            } else if (b.key == CarSignals.CURRENT_GEAR || b.key == CarSignals.GEAR_SELECTION
                    || b.key == CarSignals.PERF_ODOMETER || b.key == VehicleBatteryReader.RANGE_KM) {
                for (PropertySelector s : b.selectors) if (!s.name.isEmpty()) selectors.add(scopedName(s.name, Source.CAPI, 0));
                if (!adaptApi && b.key == VehicleBatteryReader.RANGE_KM)
                    addCapiApvpCan(selectors, "TotDstToEmptyDstToEmpty", false);
            } else {
                // Keep CAN-first BMS energy/health and odometer, APVP-first ordinary scalars/structs.
                for (PropertySelector s : b.canSelectors) addCapiCan(selectors, s.name, adaptApi);
                for (PropertySelector s : b.selectors) if (!s.name.isEmpty()) selectors.add(scopedName(s.name, Source.APVP, 0));
                for (PropertySelector s : b.selectors) if (!s.name.isEmpty() && !s.name.startsWith("PA_")
                        && b.key != ApvpBatteryStream.CELL_T_SENSOR && b.key != ApvpBatteryStream.CELL_T_VALUE) {
                    addCapiCan(selectors, s.name, adaptApi);
                }
            }
            if (!selectors.isEmpty()) out.add(bind(b.key, selectors, Collections.emptyList()));
        }
        List<PropertySelector> hold = new ArrayList<>();
        if (adaptApi) hold.add(scopedName("HYBRID_FUNC_BATTERY_SOC", Source.ADAPT_API, 0));
        addCapiApvpCan(hold, "PrpsnHvBattUsgOfChrgTarSOC", adaptApi);
        out.add(bind(CapiHybridSignals.HOLD_SOC, hold, Collections.emptyList()));
        {
            List<PropertySelector> cabin = new ArrayList<>(), battTherm = new ArrayList<>();
            addCapiApvpCan(cabin, "AcEgyDistbn", adaptApi);
            addCapiApvpCan(battTherm, "ThmEgyDistbn", adaptApi);
            out.add(bind(VehicleBatteryReader.CABIN_EGY_DISTBN_W, cabin, Collections.emptyList()));
            out.add(bind(VehicleBatteryReader.BATT_THM_EGY_DISTBN_W, battTherm, Collections.emptyList()));
            List<PropertySelector> climate = new ArrayList<>(), batteryClimate = new ArrayList<>();
            addCapiCan(climate, "ClimaPwrCns", adaptApi);
            addCapiCan(batteryClimate, "HvBattClimaPwr", adaptApi);
            out.add(bind(CapiHybridSignals.CLIMATE_POWER_W, climate, Collections.emptyList()));
            out.add(bind(CapiHybridSignals.BATTERY_CLIMATE_POWER_W, batteryClimate, Collections.emptyList()));
        }
        if (!adaptApi) {
            List<PropertySelector> fuel = new ArrayList<>();
            addCapiApvpCan(fuel, "FuLvlIndcdFuLvlValFromFuTbl", false);
            fuel.add(scopedName("FUEL_LEVEL", Source.CAPI, 0)); // mL, normalized to L on acceptance
            out.add(bind(CapiHybridSignals.FUEL_LITERS, fuel, Collections.emptyList()));
        }
        return Collections.unmodifiableList(out);
    }

    private static void addCapiApvpCan(List<PropertySelector> selectors, String name, boolean adaptApi) {
        selectors.add(scopedName(name, Source.APVP, 0));
        addCapiCan(selectors, name, adaptApi);
    }

    private static void addCapiCan(List<PropertySelector> selectors, String name, boolean adaptApi) {
        String reference = CapiHybridSignals.canReference(name, adaptApi);
        if (reference == null) return;
        PropertySelector s = scopedName(reference, Source.CAN, 0);
        if (!selectors.contains(s)) selectors.add(s);
    }

    private static PropertySelector scopedName(String name, String source, int area) {
        return new PropertySelector(null, name, source, area, null);
    }

    /** Accept only our selected source, name and area, including callbacks which omit requestedSelector. */
    private static PropertySelector capiHybridSelector(PropertyRecord rec) {
        PropertyDescriptor d = rec.descriptor;
        PropertySelector requested = rec.requestedSelector;
        for (Binding b : capiHybridBindings()) for (PropertySelector s : b.selectors) {
            if (requested != null && !s.equals(requested)) continue;
            if (!rec.resolvedSource.isEmpty() && !s.source.equals(rec.resolvedSource)) continue;
            if (d != null && (!s.source.equals(d.source) || s.areaId != d.areaId || !dx11NameMatches(s, d))) continue;
            // Errors may omit the descriptor; a matching request must still invalidate its previous value.
            // A successful CAN value, however, requires both the qualified reference and friendly name.
            if (Source.CAN.equals(s.source) && (d == null ? EvccApiProtocol.isUsable(rec)
                    : !CapiHybridSignals.canNameMatches(s.name, d.name))) continue;
            if (requested == null && d == null) continue;
            if (staleDx11Source(s.source, d)) continue;
            return s;
        }
        return null;
    }

    private static Binding bind(int key, List<PropertySelector> selectors, List<PropertySelector> geelySelectors) {
        return new Binding(key, Collections.emptyList(), Collections.unmodifiableList(selectors), Collections.unmodifiableList(geelySelectors));
    }

    private static Binding bindCan(int key, List<PropertySelector> canSelectors, List<PropertySelector> selectors, List<PropertySelector> geelySelectors) {
        return new Binding(key, Collections.unmodifiableList(canSelectors), Collections.unmodifiableList(selectors), Collections.unmodifiableList(geelySelectors));
    }

    private static List<PropertySelector> names(String... list) {
        List<PropertySelector> out = new ArrayList<>(list.length);
        for (String n : list) out.add(PropertySelector.byName(n));
        return out;
    }

    private static List<PropertySelector> canNames(String... list) {
        List<PropertySelector> out = new ArrayList<>(list.length);
        for (String n : list) out.add(PropertySelector.byName(n, Source.CAN));
        return out;
    }

    // ---- Shared state ----

    private static final Object LOCK = new Object();
    private static final CopyOnWriteArrayList<Runnable> LISTENERS = new CopyOnWriteArrayList<>();

    private static volatile Context appContext;
    private static volatile Mode mode = Mode.EVCC;
    private static volatile State state = State.DISCONNECTED;
    private static volatile String detail = "";
    private static volatile ApiInfo apiInfo;
    private static volatile SessionInfo sessionInfo;
    private static volatile boolean readPollFallback;
    private static volatile int acceptedSubscriptions, failedSubscriptions;

    private static ScheduledExecutorService worker;
    private static volatile boolean started;
    private static boolean bound;
    private static long epoch;
    private static IBinder activeBinder;
    private static IBinder.DeathRecipient activeDeath;
    private static ServiceConnection activeConn;
    private static SessionProxy activeSession;
    private static ScheduledFuture<?> retryTask;
    private static ScheduledFuture<?> bindTimeoutTask;
    private static ScheduledFuture<?> pollTask;
    private static int retryAttempt;
    private static volatile long successfulConnections;
    private static long lastSequence;
    private static String sessionInfoModel;
    private static boolean waitingForVhalModel;

    private static boolean resyncPending;

    // Live EVCC readings, keyed by selector (and resolved by priority per internal key)
    private static final Map<PropertySelector, Integer> SELECTOR_TO_KEY = new ConcurrentHashMap<>();
    private static final Map<String, Integer> NAME_TO_KEY = new ConcurrentHashMap<>();
    private static final Map<Long, Integer> ID_TO_KEY = new ConcurrentHashMap<>();
    private static final Map<PropertySelector, Reading> BY_SELECTOR = new ConcurrentHashMap<>();
    private static final Map<Integer, PropDiag> DIAG_BY_KEY = new ConcurrentHashMap<>();
    private static final Map<String, SourceState> SOURCE_STATES = new ConcurrentHashMap<>();
    private static final Set<Integer> E22H_LOGGED_PROPS = Collections.newSetFromMap(new ConcurrentHashMap<>());
    private static final Map<Integer, VehicleBatteryReader.CellSample> CELLS = new ConcurrentHashMap<>();
    private static final Map<Integer, Integer> CELL_TEMPS = new ConcurrentHashMap<>();
    private static final ApvpBatteryStream.TempMux TEMP_MUX = new ApvpBatteryStream.TempMux();
    private static volatile long lastDataAtMs;
    private static volatile long lastCellAtMs;
    private static volatile String cellSource = "", cellTempSource = "";
    private static final String KEY_ODO_SELECTOR = "dx11CanOdometer", KEY_ODO_UNIT = "dx11CanOdometerUnit";
    private static volatile String odometerOverride = "", odometerUnit = "km";
    private static volatile Lynk08CanOdometer canOdometer;
    private static volatile PropertySelector manualOdometer;

    private static volatile List<PropertySelector> activeSelectors = Collections.emptyList();

    static {
        // the hybrid bindings too (1.9.6 left them out: their values arrived and were dropped for want of a key)
        List<Binding> all = new ArrayList<>(BINDINGS);
        all.addAll(HYBRID_BINDINGS);
        all.addAll(ENERGY_DISTBN_THERMAL_BINDINGS);
        for (Binding b : all) {
            for (PropertySelector s : b.canSelectors) indexSelector(s, b.key);
            for (PropertySelector s : b.selectors) indexSelector(s, b.key);
            for (PropertySelector s : b.geelySelectors) indexSelector(s, b.key);
        }
    }

    /** The binding of an internal key, the hybrid ones included. */
    private static Binding bindingFor(int key) {
        if (VehicleProfile.readsCapiHybridTelemetry()) return capiHybridBinding(key);
        Binding b = BINDING_BY_KEY.get(key);
        if (b != null) return b;
        b = HYBRID_BY_KEY.get(key);
        return b != null ? b : ENERGY_DISTBN_BY_KEY.get(key);
    }

    private static void indexSelector(PropertySelector s, int key) {
        SELECTOR_TO_KEY.put(s, key);
        if (!s.name.isEmpty()) NAME_TO_KEY.putIfAbsent(s.name.toLowerCase(Locale.ROOT), key);
        if (s.id != null) ID_TO_KEY.putIfAbsent(s.id, key);
    }

    private EvccApiChannel() { }

    // ---- Lifecycle & mode control ----

    /** Loads the saved channel mode and starts EVCC binding if EVCC mode is active. */
    static void init(Context context) {
        Context app = context.getApplicationContext();
        appContext = app;
        SharedPreferences prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        Mode saved = Mode.parse(prefs.getString(KEY_MODE, Mode.EVCC.id));
        synchronized (LOCK) {
            configureCanOdometer(prefs.getString(KEY_ODO_SELECTOR, ""), prefs.getString(KEY_ODO_UNIT, "km"));
            mode = saved;
            started = true;
            if (mode == Mode.EVCC) {
                ensureWorker();
                retryAttempt = 0;
                scheduleBindNowLocked();
            } else {
                updateStateLocked(State.DISABLED, "");
            }
        }
    }

    /** Called by BatteryDataHub.release() when the last user releases the hub. */
    static void stop() {
        ScheduledExecutorService oldWorker;
        synchronized (LOCK) {
            started = false;
            disconnectLocked(mode == Mode.EVCC ? State.DISCONNECTED : State.DISABLED, "");
            oldWorker = worker;
            worker = null;
        }
        if (oldWorker != null) oldWorker.shutdownNow();
    }

    static Mode mode() { return mode; }
    static String modeName() { return mode.id; }
    static boolean useEvcc() { return mode == Mode.EVCC; }
    static State state() { return state; }
    static boolean isConnected() { return mode == Mode.EVCC && state == State.CONNECTED; }

    static String odometerOverride() { return odometerOverride; }
    static String odometerUnit() { return odometerUnit; }

    static boolean setOdometerOverride(Context context, String nameOrId, String unit) {
        String text = nameOrId == null ? "" : nameOrId.trim();
        if (!text.isEmpty() && (Lynk08CanOdometer.manualSelector(text) == null || !Lynk08CanOdometer.validUnit(unit))) return false;
        String selectedUnit = text.isEmpty() ? "km" : unit;
        synchronized (LOCK) {
            if (text.equals(odometerOverride) && selectedUnit.equals(odometerUnit)) return true;
            context.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                    .putString(KEY_ODO_SELECTOR, text).putString(KEY_ODO_UNIT, selectedUnit).apply();
            configureCanOdometer(text, selectedUnit);
        }
        reconnect();
        return true;
    }

    static void configureCanOdometer(String text, String unit) {
        odometerOverride = text;
        odometerUnit = unit;
        manualOdometer = Lynk08CanOdometer.manualSelector(text);
        replaceCanOdometer(null);
    }

    /** Saves the mode and applies it immediately (connects on EVCC, unbinds and clears cache on NATIVE). */
    static void setMode(Context context, Mode newMode) {
        if (newMode == null) newMode = Mode.EVCC;
        Context app = context.getApplicationContext();
        appContext = app;
        app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY_MODE, newMode.id).apply();
        synchronized (LOCK) {
            if (mode == newMode) {
                if (mode == Mode.EVCC && state != State.CONNECTED && state != State.BINDING) {
                    ensureWorker();
                    retryAttempt = 0;
                    scheduleBindNowLocked();
                }
                return;
            }
            mode = newMode;
            if (mode == Mode.EVCC) {
                started = true;
                ensureWorker();
                retryAttempt = 0;
                scheduleBindNowLocked();
            } else {
                disconnectLocked(State.DISABLED, "");
            }
        }
        notifyListeners();
    }

    /** Manual reconnect from Settings (also re-checks EVCC install / authorization). */
    static void reconnect() {
        synchronized (LOCK) {
            if (mode != Mode.EVCC || appContext == null) return;
            started = true;
            ensureWorker();
            disconnectLocked(State.DISCONNECTED, "");
            retryAttempt = 0;
            scheduleBindNowLocked();
        }
        notifyListeners();
    }

    /** Called when BatteryActivity resumes: retries once if EVCC mode was waiting on user authorization/install. */
    static void onAppResume() {
        synchronized (LOCK) {
            if (mode != Mode.EVCC || appContext == null) return;
            if (state == State.UNAUTHORIZED || state == State.SERVICE_DISABLED || state == State.MISSING_PERMISSION
                    || state == State.NOT_INSTALLED || state == State.DISCONNECTED || state == State.INCOMPATIBLE) {
                started = true;
                ensureWorker();
                retryAttempt = 0;
                scheduleBindNowLocked();
            }
        }
    }

    /**
     * EVCC Open API is the data channel (the default, or the driver's pick) and EVCC refuses it for want of the
     * driver's authorization: an explicit denial or a session without property.read.
     * Not installed, disabled service, connecting and disconnected are not proof of an authorization problem.
     */
    static boolean needsAuthorization() { return mode == Mode.EVCC && needsAuthorization(state); }

    static boolean needsAuthorization(State s) {
        return s == State.UNAUTHORIZED || s == State.MISSING_PERMISSION;
    }

    static long successfulConnections() { return successfulConnections; }

    /** Opens EVCC's per-app authorization dialog, falling back to EVCC Open API settings on older EVCC builds. */
    static boolean openAuthorization(Context context) {
        if (context == null) return false;
        Intent auth = new Intent(EvccApiProtocol.ACTION_OPEN_API_AUTHORIZATION)
                .setPackage(EvccApiProtocol.EVCC_PACKAGE)
                .putExtra(EvccApiProtocol.EXTRA_PACKAGE_NAME, context.getPackageName())
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        if (tryStartActivity(context, auth)) return true;
        Intent settings = new Intent(EvccApiProtocol.ACTION_OPEN_SETTINGS)
                .setPackage(EvccApiProtocol.EVCC_PACKAGE)
                .putExtra(EvccApiProtocol.EXTRA_PACKAGE_NAME, context.getPackageName())
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        return tryStartActivity(context, settings);
    }

    private static boolean tryStartActivity(Context context, Intent intent) {
        try {
            context.startActivity(intent);
            return true;
        } catch (ActivityNotFoundException | SecurityException e) {
            return false;
        }
    }

    static boolean isEvccInstalled(Context context) {
        if (context == null) return false;
        try {
            context.getPackageManager().getPackageInfo(EvccApiProtocol.EVCC_PACKAGE, 0);
            return true;
        } catch (PackageManager.NameNotFoundException e) {
            return false;
        }
    }

    static void addListener(Runnable r) { if (r != null) LISTENERS.addIfAbsent(r); }
    static void removeListener(Runnable r) { LISTENERS.remove(r); }

    private static void notifyListeners() {
        for (Runnable r : LISTENERS) {
            try { r.run(); } catch (RuntimeException ignored) { }
        }
    }

    // ---- Data read API (thread-safe, non-blocking) ----

    /** The first live EVCC reading for {@code key} inside [lo, hi], or null when EVCC is off or lacks it. */
    static Reading reading(int key, double lo, double hi) {
        if (mode != Mode.EVCC) return null;
        if (VehicleProfile.usesBoschSignals()) {
            if (state != State.CONNECTED) return null;
            for (BoschBatterySignals.Signal signal : BoschBatterySignals.SIGNALS) {
                if (signal.key != key) continue;
                SourceState ss = SOURCE_STATES.get(signal.source);
                if (ss == null || !Status.AVAILABLE.equals(ss.state)) continue;
                Reading value = BY_SELECTOR.get(scopedName(signal.name, signal.source, signal.area));
                if (value != null && value.value >= lo && value.value <= hi) return value;
            }
            return null;
        }
        if (VehicleProfile.usesLynk08Signals()) {
            if (key == CAN_ODOMETER) {
                Lynk08CanOdometer target = canOdometer;
                if (target == null) return null;
                SourceState current = SOURCE_STATES.get(Source.CAN);
                if (current != null && (!Status.AVAILABLE.equals(current.state)
                        || (target.generation > 0 && current.sourceGeneration > target.generation))) return null;
                Reading value = BY_SELECTOR.get(target.selector);
                return value != null && value.value >= lo && value.value <= hi ? value : null;
            }
            List<PropertySelector> selectors = DX11_BY_KEY.get(key);
            return selectors == null ? null : findReading(selectors, lo, hi);
        }
        if (VehicleProfile.usesE22hCapiSignals()) {
            List<PropertySelector> selectors = E22H_BY_KEY.get(key);
            return selectors == null ? null : findReading(selectors, lo, hi);
        }
        if (!VehicleProfile.usesE245Protocols()) return null;
        if (VehicleProfile.readsCapiHybridTelemetry()) {
            Binding b = capiHybridBinding(key);
            return b == null ? null : findReading(b.selectors, lo, hi);
        }
        Binding b = BINDING_BY_KEY.get(key);
        if (b == null && VehicleProfile.readsE245HybridTelemetry()) b = HYBRID_BY_KEY.get(key);
        if (b == null && VehicleProfile.usesEnergyDistributionThermalLoads()) b = ENERGY_DISTBN_BY_KEY.get(key);
        if (b == null) return null;
        Reading hit = findReading(b.canSelectors, lo, hi);
        if (hit != null) return hit;
        hit = findReading(b.selectors, lo, hi);
        if (hit != null) return hit;
        return findReading(b.geelySelectors, lo, hi);
    }

    private static Reading findReading(List<PropertySelector> selectors, double lo, double hi) {
        for (PropertySelector s : selectors) {
            Reading r = BY_SELECTOR.get(s);
            if (r != null && Double.isFinite(r.value) && r.value >= lo && r.value <= hi) return r;
        }
        return null;
    }

    static Double scalar(int key, double lo, double hi) {
        Reading r = reading(key, lo, hi);
        return r == null ? null : r.value;
    }

    static long lastUpdatedMs() { return mode == Mode.EVCC ? lastDataAtMs : 0L; }
    static long lastCellUpdateAtMs() { return mode == Mode.EVCC ? lastCellAtMs : 0L; }

    static List<VehicleBatteryReader.CellSample> cells() {
        if (mode != Mode.EVCC || !VehicleProfile.usesE245Protocols() || CELLS.isEmpty()) return Collections.emptyList();
        List<VehicleBatteryReader.CellSample> out = new ArrayList<>(CELLS.values());
        Collections.sort(out, Comparator.comparingInt(a -> a.cell));
        return out;
    }

    static List<VehicleBatteryReader.CellTemp> cellTemps() {
        if (mode != Mode.EVCC || !VehicleProfile.usesE245Protocols() || CELL_TEMPS.isEmpty()) return Collections.emptyList();
        List<VehicleBatteryReader.CellTemp> out = new ArrayList<>();
        for (int sensor = 1; sensor <= VehicleProfile.MAX_SENSORS; sensor++) {
            Integer t = CELL_TEMPS.get(sensor);
            if (t != null) out.add(new VehicleBatteryReader.CellTemp(sensor, t));
        }
        return out;
    }

    /** BMS energy snapshot from EVCC (CAN / Geely signals) when both left and room are live from the same source; null otherwise. */
    static PackEnergy.Reading bmsEnergyReading(long now) {
        if (mode != Mode.EVCC) return null;
        Reading left = reading(CAN_ENERGY_LEFT, 0, 163_800);
        Reading room = reading(CAN_ROOM_WH, 0, 163_800);
        if (left == null || room == null || left.value + room.value < 1000) return null;
        if (!left.source.isEmpty() && !room.source.isEmpty() && !left.source.equals(room.source)) return null;
        Reading soh = reading(CAN_SOH_PCT, 0.1, 100);
        long at = Math.max(left.updatedAtMs, room.updatedAtMs);
        return new PackEnergy.Reading(left.value, room.value, soh == null ? Double.NaN : soh.value, at > 0 ? at : now);
    }

    /** BMS SOH (%) from EVCC when available, else null. */
    static Double bmsSohPct() {
        return mode == Mode.EVCC ? scalar(CAN_SOH_PCT, 0.1, 100) : null;
    }

    /** Diagnostic note from EVCC for a key (e.g. NOT_FOUND / PENDING), empty if none. */
    static PropDiag diag(int key) { return DIAG_BY_KEY.get(key); }

    // ---- Binder lifecycle (worker thread) ----

    private static void ensureWorker() {
        if (worker != null && !worker.isShutdown()) return;
        worker = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "CFEvccApi");
            t.setDaemon(true);
            return t;
        });
    }

    private static void scheduleBindNowLocked() {
        cancelTask(retryTask);
        retryTask = null;
        if (worker != null && !worker.isShutdown()) {
            worker.execute(EvccApiChannel::bindNow);
        }
    }

    private static void bindNow() {
        Context app = appContext;
        if (app == null) return;
        long myEpoch;
        ServiceConnection conn;
        synchronized (LOCK) {
            if (!started || mode != Mode.EVCC || bound || state == State.BINDING || state == State.CONNECTED) return;
            if (!isEvccInstalled(app)) {
                updateStateLocked(State.NOT_INSTALLED, "EVCC is not installed");
                notifyListeners();
                return;
            }
            bound = true;
            myEpoch = ++epoch;
            conn = createConnection(myEpoch);
            activeConn = conn;
            updateStateLocked(State.BINDING, "Connecting to EVCC");
        }
        notifyListeners();

        Intent intent = new Intent(EvccApiProtocol.ACTION_BIND).setPackage(EvccApiProtocol.EVCC_PACKAGE);
        boolean ok;
        try {
            ok = app.bindService(intent, conn, Context.BIND_AUTO_CREATE);
        } catch (SecurityException e) {
            Log.w(TAG, "EVCC bind rejected: " + e.getMessage());
            synchronized (LOCK) {
                if (epoch == myEpoch) disconnectLocked(State.UNAUTHORIZED, e.getMessage() == null ? "" : e.getMessage());
            }
            notifyListeners();
            return;
        } catch (RuntimeException e) {
            Log.w(TAG, "EVCC bind failed: " + e.getMessage());
            ok = false;
        }
        if (!ok) {
            // The service may be disabled or still starting; a false bind is not an explicit permission denial.
            synchronized (LOCK) {
                if (epoch == myEpoch) {
                    scheduleReconnectLocked("EVCC service unavailable");
                }
            }
            notifyListeners();
            return;
        }
        synchronized (LOCK) {
            if (epoch == myEpoch && activeSession == null && worker != null && !worker.isShutdown()) {
                cancelTask(bindTimeoutTask);
                bindTimeoutTask = worker.schedule(() -> {
                    synchronized (LOCK) {
                        if (epoch == myEpoch && activeSession == null) {
                            scheduleReconnectLocked("Handshake timed out");
                        }
                    }
                    notifyListeners();
                }, BIND_TIMEOUT_MS, TimeUnit.MILLISECONDS);
            }
        }
    }

    private static ServiceConnection createConnection(long myEpoch) {
        return new ServiceConnection() {
            @Override public void onServiceConnected(ComponentName name, IBinder service) {
                ScheduledExecutorService exec;
                synchronized (LOCK) {
                    if (epoch != myEpoch || !started || mode != Mode.EVCC) return;
                    activeBinder = service;
                    exec = worker;
                }
                if (exec != null && !exec.isShutdown()) exec.execute(() -> openSession(myEpoch, service));
            }

            @Override public void onServiceDisconnected(ComponentName name) {
                synchronized (LOCK) {
                    if (epoch == myEpoch && started && mode == Mode.EVCC) scheduleReconnectLocked("Service disconnected");
                }
                notifyListeners();
            }

            @Override public void onBindingDied(ComponentName name) {
                synchronized (LOCK) {
                    if (epoch == myEpoch && started && mode == Mode.EVCC) scheduleReconnectLocked("Binding died");
                }
                notifyListeners();
            }

            @Override public void onNullBinding(ComponentName name) {
                synchronized (LOCK) {
                    if (epoch == myEpoch && started && mode == Mode.EVCC) {
                        disconnectLocked(State.UNAUTHORIZED, "EVCC returned null binding (not authorized)");
                    }
                }
                notifyListeners();
            }
        };
    }

    private static void openSession(long myEpoch, IBinder binder) {
        IBinder.DeathRecipient death = () -> {
            synchronized (LOCK) {
                if (epoch == myEpoch && started && mode == Mode.EVCC) scheduleReconnectLocked("EVCC binder died");
            }
            notifyListeners();
        };
        try {
            synchronized (LOCK) {
                if (epoch != myEpoch) return;
                activeDeath = death;
            }
            binder.linkToDeath(death, 0);
        } catch (RemoteException e) {
            synchronized (LOCK) {
                if (epoch == myEpoch) scheduleReconnectLocked("Binder already dead");
            }
            notifyListeners();
            return;
        }

        SessionProxy opened = null;
        try {
            RootProxy root = new RootProxy(binder);
            ApiInfo info = root.getApiInfo();
            if (info == null || info.apiMajor != EvccApiProtocol.API_MAJOR) {
                String ver = info == null ? "null" : info.apiMajor + "." + info.apiMinor;
                synchronized (LOCK) {
                    if (epoch == myEpoch) disconnectLocked(State.INCOMPATIBLE, "Unsupported EvccApi " + ver);
                }
                notifyListeners();
                return;
            }
            Context app = appContext;
            if (app == null) return;
            CallbackStub cb = createCallback(myEpoch);
            opened = root.openSession(app.getPackageName(), cb);
            if (opened == null) {
                synchronized (LOCK) {
                    if (epoch == myEpoch) disconnectLocked(State.UNAUTHORIZED, "Session rejected by EVCC");
                }
                notifyListeners();
                return;
            }
            SessionInfo sInfo = opened.getSessionInfo();
            if (sInfo == null) throw new RemoteException("Empty session info");

            boolean hasRead = sInfo.has(Permission.PROPERTY_READ);
            boolean hasListen = sInfo.has(Permission.PROPERTY_LISTEN);
            boolean hasDir = sInfo.has(Permission.PROPERTY_DIRECTORY);

            List<SourceState> states = hasDir ? opened.querySourceStates() : Collections.emptyList();

            synchronized (LOCK) {
                if (epoch != myEpoch || !started || mode != Mode.EVCC) {
                    safeClose(opened);
                    return;
                }
                SOURCE_STATES.clear();
                for (SourceState ss : states) SOURCE_STATES.put(ss.source, ss);
                apiInfo = info;
                sessionInfo = sInfo;
                activeSession = opened;
                SourceState vhal = SOURCE_STATES.get(Source.VHAL);
                waitingForVhalModel = vhal == null || !Status.AVAILABLE.equals(vhal.state);
                cancelTask(bindTimeoutTask);
                bindTimeoutTask = null;
                retryAttempt = 0;
                lastSequence = 0;
                resyncPending = false;
                if (!hasRead) {
                    updateStateLocked(State.MISSING_PERMISSION, "Missing property.read permission");
                    notifyListeners();
                    return;
                }
                readPollFallback = !hasListen;
                successfulConnections++;
                updateStateLocked(State.CONNECTED, "EvccApi " + info.apiMajor + "." + info.apiMinor);
            }
            notifyListeners();

            readInfoModel(myEpoch, opened);
            synchronized (LOCK) {
                if (epoch != myEpoch || activeSession != opened) return; // identity may have switched the profile
            }
            discoverCanOdometer(myEpoch, opened, states);
            List<PropertySelector> selectors = buildSelectors(states);
            synchronized (LOCK) {
                if (epoch != myEpoch || activeSession != opened) return;
                activeSelectors = selectors;
            }
            if (hasListen) {
                subscribeBatch(myEpoch, opened, selectors);
                if (VehicleProfile.usesBoschSignals()) scheduleBoschReadRefresh(myEpoch);
                else scheduleRangeModeRefresh(myEpoch);
            } else {
                pollReadBatch(myEpoch, opened, selectors);
                if (VehicleProfile.usesBoschSignals()) scheduleBoschReadRefresh(myEpoch);
                else scheduleReadFallbackPoll(myEpoch);
            }
            if (hasDir) refreshSourceStates(myEpoch, opened);
        } catch (SecurityException e) {
            safeClose(opened);
            Log.w(TAG, "EVCC session security error: " + e.getMessage());
            synchronized (LOCK) {
                if (epoch == myEpoch) disconnectLocked(State.UNAUTHORIZED, e.getMessage() == null ? "" : e.getMessage());
            }
            notifyListeners();
        } catch (Throwable t) {
            safeClose(opened);
            Log.w(TAG, "EVCC session open failed: " + t.getMessage());
            synchronized (LOCK) {
                if (epoch == myEpoch && started && mode == Mode.EVCC) {
                    scheduleReconnectLocked(t.getMessage() == null ? t.getClass().getSimpleName() : t.getMessage());
                }
            }
            notifyListeners();
        }
    }

    private static boolean refreshSourceStates(long myEpoch, SessionProxy session) {
        try {
            List<SourceState> refreshed = session.querySourceStates();
            boolean retryModel;
            List<PropertySelector> boschUpdated = null;
            synchronized (LOCK) {
                if (epoch != myEpoch || session != activeSession || !started || mode != Mode.EVCC) return false;
                if (VehicleProfile.usesBoschSignals()) {
                    // RPC snapshots and queued callbacks can arrive in a different order. Keep the
                    // newest generation for this session, including when a source temporarily disappears.
                    Map<String, SourceState> current = new LinkedHashMap<>();
                    for (SourceState candidate : refreshed) {
                        SourceState old = SOURCE_STATES.get(candidate.source);
                        current.put(candidate.source, olderSourceGeneration(old, candidate) ? old : candidate);
                    }
                    for (SourceState old : SOURCE_STATES.values()) {
                        if (!current.containsKey(old.source)) current.put(old.source,
                                new SourceState(old.source, Status.UNAVAILABLE, old.message, old.sourceGeneration, old.updatedAt));
                    }
                    refreshed = new ArrayList<>(current.values());
                    for (SourceState old : SOURCE_STATES.values()) {
                        SourceState next = null;
                        for (SourceState candidate : refreshed) if (old.source.equals(candidate.source)) { next = candidate; break; }
                        if (next == null || !Status.AVAILABLE.equals(next.state) || next.sourceGeneration != old.sourceGeneration)
                            invalidateSourceValues(old.source);
                    }
                    List<PropertySelector> updated = buildSelectors(refreshed);
                    if (!updated.equals(activeSelectors)) { activeSelectors = updated; boschUpdated = updated; }
                }
                SourceState previous = SOURCE_STATES.get(Source.VHAL);
                SOURCE_STATES.clear();
                for (SourceState ss : refreshed) SOURCE_STATES.put(ss.source, ss);
                retryModel = modelSourceChanged(previous, SOURCE_STATES.get(Source.VHAL));
            }
            if (retryModel) readInfoModel(myEpoch, session);
            if (boschUpdated != null && !readPollFallback) subscribeBatch(myEpoch, session, boschUpdated);
            notifyListeners();
            return true;
        } catch (RemoteException ignored) { return false; }
    }

    /** The model is a static string, read independently of the numeric battery profile on this worker. */
    private static void readInfoModel(long myEpoch, SessionProxy session) {
        if (VehicleProfile.usesEvccOnlySignals()) return;
        synchronized (LOCK) {
            if (epoch != myEpoch || session != activeSession || sessionInfo == null
                    || !sessionInfo.has(Permission.PROPERTY_READ) || state != State.CONNECTED) return;
        }
        PropertyRecord record;
        try {
            record = session.readProperty(vhal(CarProps.INFO_MODEL), false);
        } catch (RemoteException | RuntimeException unavailable) {
            return;
        }
        String model = infoModel(record);
        if (model == null) return;
        Context app;
        synchronized (LOCK) {
            if (epoch != myEpoch || session != activeSession || state != State.CONNECTED) return;
            SourceState source = SOURCE_STATES.get(Source.VHAL);
            if (source != null && (Status.UNAVAILABLE.equals(source.state)
                    || (source.sourceGeneration > 0 && record.descriptor.sourceGeneration > 0
                    && source.sourceGeneration != record.descriptor.sourceGeneration))) return;
            sessionInfoModel = model;
            waitingForVhalModel = false;
            app = appContext;
        }
        if (app != null) BatteryDataHub.observeEvccModel(app, model);
    }

    /** Recheck inside the hub before applying an observation delivered outside the channel lock. */
    static boolean confirmsInfoModel(String model) {
        synchronized (LOCK) {
            return model != null && model.equals(sessionInfoModel) && state == State.CONNECTED && activeSession != null;
        }
    }

    static String infoModel(PropertyRecord record) {
        if (!EvccApiProtocol.isUsable(record) || !Source.VHAL.equals(record.resolvedSource)) return null;
        PropertyDescriptor d = record.descriptor;
        if (d == null || !Source.VHAL.equals(d.source) || d.areaId != 0 || d.canonicalId != CarProps.INFO_MODEL
                || !"STRING".equalsIgnoreCase(d.dataType) || !EvccApiProtocol.ValueType.STRING.equals(record.value.type)
                || record.value.observedAt < 0 || record.value.stringValue == null) return null;
        if (record.requestedSelector != null && !record.requestedSelector.equals(vhal(CarProps.INFO_MODEL))) return null;
        String model = record.value.stringValue.trim();
        return model.isEmpty() ? null : model;
    }

    /** This optional CAN lookup must never disconnect a working VHAL/APVP session. */
    private static void discoverCanOdometer(long myEpoch, SessionProxy session, List<SourceState> states) {
        if (!VehicleProfile.usesLynk08Signals() || !odometerOverride.isEmpty()) return;
        SessionInfo info = sessionInfo;
        if (info == null || !info.has(Permission.PROPERTY_DIRECTORY)
                || (!states.isEmpty() && !anySourceActive(states, Source.CAN))) return;
        Lynk08CanOdometer target = null;
        try {
            target = Lynk08CanOdometer.discover(session::canDirectory);
        } catch (RemoteException | RuntimeException e) {
            Log.i(TAG, "CAN odometer directory unavailable");
        }
        synchronized (LOCK) {
            if (epoch != myEpoch || activeSession != session || !odometerOverride.isEmpty()) return;
            replaceCanOdometer(target);
        }
    }

    static void replaceCanOdometer(Lynk08CanOdometer target) {
        if (canOdometer != null) BY_SELECTOR.remove(canOdometer.selector);
        canOdometer = target;
    }

    static List<PropertySelector> buildSelectors(List<SourceState> states) {
        if (VehicleProfile.usesBoschSignals()) {
            List<PropertySelector> selectors = new ArrayList<>();
            for (BoschBatterySignals.Signal signal : BoschBatterySignals.SIGNALS) {
                for (SourceState ss : states) {
                    if (signal.source.equals(ss.source) && (Status.AVAILABLE.equals(ss.state) || Status.PENDING.equals(ss.state))) {
                        selectors.add(scopedName(signal.name, signal.source, signal.area));
                        break;
                    }
                }
            }
            return Collections.unmodifiableList(selectors);
        }
        if (VehicleProfile.usesLynk08Signals()) {
            // Keeping both scoped sources subscribed lets a currently-off source come back online.
            List<PropertySelector> selectors = new ArrayList<>(DX11_KEYS.keySet());
            Lynk08CanOdometer target = canOdometer;
            PropertySelector manual = manualOdometer;
            if (manual != null) selectors.add(manual);
            else if (target != null) selectors.add(target.selector);
            return selectors;
        }
        if (VehicleProfile.usesE22hCapiSignals()) {
            return E22H_SELECTORS;
        }
        if (!VehicleProfile.usesE245Protocols()) return Collections.emptyList();
        if (VehicleProfile.readsCapiHybridTelemetry()) {
            List<PropertySelector> out = new ArrayList<>();
            for (Binding b : capiHybridBindings()) for (PropertySelector s : b.selectors)
                if ((states.isEmpty() || anySourceActive(states, s.source)) && !out.contains(s)) out.add(s);
            return Collections.unmodifiableList(out);
        }
        boolean includeCan = states.isEmpty() || anySourceActive(states, Source.CAN);
        boolean includeGeely = states.isEmpty() || anySourceActive(states, Source.GEELY_CAPI, Source.GEELY_AIDL);
        List<PropertySelector> out = new ArrayList<>();
        Set<PropertySelector> seen = new HashSet<>();
        List<Binding> bindings = new ArrayList<>();
        boolean egyDistbn = VehicleProfile.usesEnergyDistributionThermalLoads();
        for (Binding b : BINDINGS) {
            if (egyDistbn && (b.key == VehicleBatteryReader.CABIN_THERM_W
                    || b.key == VehicleBatteryReader.BATT_THERM_W)) continue;
            bindings.add(b);
        }
        if (VehicleProfile.readsE245HybridTelemetry()) bindings.addAll(HYBRID_BINDINGS);
        if (egyDistbn) bindings.addAll(ENERGY_DISTBN_THERMAL_BINDINGS);
        for (Binding b : bindings) {
            if (includeCan) {
                for (PropertySelector s : b.canSelectors) if (seen.add(s)) out.add(s);
            }
            for (PropertySelector s : b.selectors) if (seen.add(s)) out.add(s);
            if (includeGeely) {
                for (PropertySelector s : b.geelySelectors) if (seen.add(s)) out.add(s);
            }
        }
        if (out.size() > EvccApiProtocol.MAX_PROPERTY_SUBSCRIPTIONS) {
            out = new ArrayList<>(out.subList(0, EvccApiProtocol.MAX_PROPERTY_SUBSCRIPTIONS));
        }
        return Collections.unmodifiableList(out);
    }

    private static boolean anySourceActive(List<SourceState> states, String... names) {
        for (SourceState ss : states) {
            if (Status.UNAVAILABLE.equals(ss.state)) continue;
            for (String n : names) if (n.equals(ss.source)) return true;
        }
        return false;
    }

    private static void subscribeBatch(long myEpoch, SessionProxy session, List<PropertySelector> selectors) {
        try {
            OperationResult res = session.replaceSubscriptions(selectors);
            synchronized (LOCK) {
                if (epoch != myEpoch) return;
                if (res != null) {
                    acceptedSubscriptions = res.acceptedCount;
                    failedSubscriptions = res.failedCount;
                    Log.i(TAG, "EVCC subscribed: status=" + res.status + " accepted=" + res.acceptedCount
                            + " failed=" + res.failedCount + " msg=" + res.message);
                }
            }
            notifyListeners();
        } catch (RemoteException e) {
            Log.w(TAG, "EVCC subscribe failed: " + e.getMessage());
            synchronized (LOCK) {
                if (epoch == myEpoch && started && mode == Mode.EVCC) scheduleReconnectLocked("Subscribe failed");
            }
            notifyListeners();
        }
    }

    private static void pollReadBatch(long myEpoch, SessionProxy session, List<PropertySelector> selectors) {
        pollReadBatch(myEpoch, session, selectors, false);
    }

    private static void pollReadBatch(long myEpoch, SessionProxy session, List<PropertySelector> selectors, boolean forceRefresh) {
        try {
            for (int i = 0; i < selectors.size(); i += EvccApiProtocol.MAX_BATCH_SIZE) {
                synchronized (LOCK) { if (epoch != myEpoch) return; }
                List<PropertySelector> chunk = selectors.subList(i, Math.min(selectors.size(), i + EvccApiProtocol.MAX_BATCH_SIZE));
                List<PropertyRecord> records = session.readProperties(chunk, forceRefresh);
                acceptReadBatch(myEpoch, session, chunk, records, System.currentTimeMillis(), forceRefresh);
            }
            notifyListeners();
        } catch (RemoteException e) {
            Log.w(TAG, "EVCC batch read failed: " + e.getMessage());
            synchronized (LOCK) {
                if (epoch == myEpoch && started && mode == Mode.EVCC) scheduleReconnectLocked("Batch read failed");
            }
            notifyListeners();
        }
    }

    /** A completed forced read is a new receipt, not a claim about the ECU's sampling time. */
    static void acceptReadBatch(long requestEpoch, SessionProxy owner, List<PropertySelector> requested,
                               List<PropertyRecord> records, long receivedAt, boolean forced) {
        synchronized (LOCK) {
            if (requestEpoch != epoch || owner != activeSession || mode != Mode.EVCC || state != State.CONNECTED) return;
            if (forced && VehicleProfile.usesBoschSignals()) {
                // Missing/error/invalid entries must not keep a previous value alive after a failed refresh.
                for (PropertySelector selector : requested) BY_SELECTOR.remove(selector);
            }
            if (records != null && VehicleProfile.usesBoschSignals()) {
                // A server may return a batch in another order. Apply connector/state first, since their
                // transitions invalidate old work readings, then retain the freshly read work pair.
                for (PropertyRecord record : records) if (!isBoschWorkRecord(record)) acceptRecord(record, receivedAt);
                for (PropertyRecord record : records) if (isBoschWorkRecord(record)) acceptRecord(record, receivedAt);
            } else if (records != null) for (PropertyRecord record : records) acceptRecord(record, receivedAt);
        }
    }

    private static boolean isBoschWorkRecord(PropertyRecord record) {
        if (record == null) return false;
        PropertySelector requested = record.requestedSelector;
        PropertyDescriptor descriptor = record.descriptor;
        String name = requested != null ? requested.name : descriptor == null ? "" : descriptor.name;
        return "CHARGE_FUNC_CHARGING_WORK_VOLTAGE".equals(name) || "CHARGE_FUNC_CHARGING_WORK_CURRENT".equals(name);
    }

    private static void scheduleBoschReadRefresh(long myEpoch) {
        synchronized (LOCK) {
            cancelTask(pollTask);
            if (epoch != myEpoch || worker == null || worker.isShutdown() || !VehicleProfile.usesBoschSignals()) return;
            // Same single worker as callbacks, with a delay after completion: slow reads cannot overlap or accumulate.
            pollTask = worker.scheduleWithFixedDelay(() -> {
                SessionProxy session;
                synchronized (LOCK) {
                    if (epoch != myEpoch || !started || mode != Mode.EVCC || activeSession == null) return;
                    session = activeSession;
                }
                if (!refreshSourceStates(myEpoch, session)) {
                    synchronized (LOCK) {
                        if (epoch == myEpoch && activeSession == session && started && mode == Mode.EVCC)
                            scheduleReconnectLocked("Source state query failed");
                    }
                    return;
                }
                List<PropertySelector> selectors;
                synchronized (LOCK) {
                    if (epoch != myEpoch || activeSession != session) return;
                    selectors = activeSelectors;
                }
                pollReadBatch(myEpoch, session, selectors, true);
            }, BOSCH_READ_REFRESH_S, BOSCH_READ_REFRESH_S, TimeUnit.SECONDS);
        }
    }

    private static void scheduleRangeModeRefresh(long myEpoch) {
        synchronized (LOCK) {
            cancelTask(pollTask);
            if (epoch != myEpoch || worker == null || worker.isShutdown()
                    || (!VehicleProfile.usesE245Protocols() && !VehicleProfile.usesLynk08Signals())) return;
            pollTask = worker.scheduleWithFixedDelay(() -> {
                SessionProxy s;
                synchronized (LOCK) {
                    if (epoch != myEpoch || activeSession == null) return;
                    s = activeSession;
                }
                // ShowTypOfDTESet is an APVP control signal that is not pushed on change; read promptly and refresh every minute.
                Reading cur = reading(ApvpBatteryStream.RANGE_MODE, 1, 2);
                if (cur != null && !Source.APVP.equals(cur.source)) return;
                PropertySelector sel = VehicleProfile.usesLynk08Signals()
                        ? apvp("ShowTypOfDTESet") : PropertySelector.byName("ShowTypOfDTESet");
                try {
                    PropertyRecord rec = s.readProperty(sel, true);
                    if (rec != null) acceptRecord(rec, System.currentTimeMillis());
                } catch (RemoteException ignored) { }
            }, 2L, RANGE_MODE_POLL_S, TimeUnit.SECONDS);
        }
    }

    private static void scheduleReadFallbackPoll(long myEpoch) {
        synchronized (LOCK) {
            cancelTask(pollTask);
            if (epoch != myEpoch || worker == null || worker.isShutdown()) return;
            pollTask = worker.scheduleWithFixedDelay(() -> {
                SessionProxy s;
                List<PropertySelector> sels;
                synchronized (LOCK) {
                    if (epoch != myEpoch || activeSession == null) return;
                    s = activeSession;
                    sels = activeSelectors;
                }
                pollReadBatch(myEpoch, s, sels);
            }, READ_FALLBACK_POLL_S, READ_FALLBACK_POLL_S, TimeUnit.SECONDS);
        }
    }

    private static CallbackStub createCallback(long myEpoch) {
        return new CallbackStub() {
            @Override void onSessionClosed(OperationResult reason) {
                enqueue(myEpoch, () -> handleSessionClosed(myEpoch, reason));
            }

            @Override void onPropertyEvent(PropertyRecord record, long sequence, String eventType) {
                enqueue(myEpoch, () -> {
                    if (!observeSequence(myEpoch, sequence)) return;
                    acceptRecord(record, System.currentTimeMillis());
                });
            }

            @Override void onSourceStateChanged(SourceState ss, long sequence) {
                enqueue(myEpoch, () -> {
                    if (!observeSequence(myEpoch, sequence)) return;
                    handleSourceState(myEpoch, ss);
                });
            }

            @Override void onResyncRequired(long expectedSequence, long actualSequence) {
                enqueue(myEpoch, () -> {
                    synchronized (LOCK) {
                        if (epoch != myEpoch) return;
                        lastSequence = actualSequence;
                    }
                    triggerResync(myEpoch);
                });
            }
        };
    }

    private static void enqueue(long myEpoch, Runnable work) {
        ScheduledExecutorService exec;
        synchronized (LOCK) {
            if (epoch != myEpoch) return;
            exec = worker;
        }
        if (exec != null && !exec.isShutdown()) exec.execute(work);
    }

    private static boolean observeSequence(long myEpoch, long sequence) {
        boolean gap = false;
        synchronized (LOCK) {
            if (epoch != myEpoch) return false;
            if (sequence > 0) {
                if (sequence <= lastSequence) return false;
                if (lastSequence > 0 && sequence > lastSequence + 1) gap = true;
                lastSequence = sequence;
            }
        }
        if (gap) triggerResync(myEpoch);
        return true;
    }

    private static void triggerResync(long myEpoch) {
        SessionProxy s;
        List<PropertySelector> sels;
        synchronized (LOCK) {
            if (epoch != myEpoch || activeSession == null || resyncPending || readPollFallback) return;
            resyncPending = true;
            s = activeSession;
            sels = activeSelectors;
        }
        try {
            subscribeBatch(myEpoch, s, sels);
        } finally {
            synchronized (LOCK) {
                if (epoch == myEpoch) resyncPending = false;
            }
        }
    }

    private static void handleSessionClosed(long myEpoch, OperationResult reason) {
        String st = reason == null ? Status.SESSION_CLOSED : reason.status;
        String msg = reason == null ? "" : reason.message;
        synchronized (LOCK) {
            if (epoch != myEpoch) return;
            if (Status.PERMISSION_DENIED.equals(st)) {
                disconnectLocked(State.UNAUTHORIZED, msg);
            } else if (Status.SERVICE_DISABLED.equals(st)) {
                disconnectLocked(State.SERVICE_DISABLED, msg);
            } else if (started && mode == Mode.EVCC) {
                scheduleReconnectLocked("Session closed: " + st);
            } else {
                disconnectLocked(State.DISCONNECTED, msg);
            }
        }
        notifyListeners();
    }

    /** Caller holds LOCK. Repeated AVAILABLE notifications in one generation do not reread static data. */
    private static boolean modelSourceChanged(SourceState previous, SourceState current) {
        boolean available = current != null && Status.AVAILABLE.equals(current.state);
        boolean restored = available && (waitingForVhalModel || previous == null
                || !Status.AVAILABLE.equals(previous.state) || previous.sourceGeneration != current.sourceGeneration);
        waitingForVhalModel = !available;
        if (!available || restored) sessionInfoModel = null;
        return restored;
    }

    static void handleSourceState(long myEpoch, SourceState ss) {
        if (ss == null || ss.source.isEmpty()) return;
        SourceState prev;
        boolean retryModel;
        synchronized (LOCK) {
            if (myEpoch > 0 && epoch != myEpoch) return;
            if (VehicleProfile.usesBoschSignals() && olderSourceGeneration(SOURCE_STATES.get(ss.source), ss)) return;
            prev = SOURCE_STATES.put(ss.source, ss);
            retryModel = Source.VHAL.equals(ss.source) && modelSourceChanged(prev, ss);
        }
        boolean scopedReset = (VehicleProfile.usesBoschSignals() || VehicleProfile.usesLynk08Signals()
                || VehicleProfile.readsCapiHybridTelemetry() || VehicleProfile.usesE22hCapiSignals()) && prev != null
                && (!Status.AVAILABLE.equals(ss.state) || prev.sourceGeneration != ss.sourceGeneration);
        if (Status.UNAVAILABLE.equals(ss.state) || scopedReset) invalidateSourceValues(ss.source);
        if (Status.AVAILABLE.equals(ss.state)) {
            boolean cameUp = prev == null || !Status.AVAILABLE.equals(prev.state) || prev.sourceGeneration != ss.sourceGeneration;
            if ((cameUp || retryModel) && myEpoch > 0) {
                // Rebuild selectors in case GEELY_CAPI / GEELY_AIDL or another source just became available.
                SessionProxy s;
                List<PropertySelector> updated;
                List<SourceState> sources = new ArrayList<>(SOURCE_STATES.values());
                synchronized (LOCK) {
                    if (epoch != myEpoch || activeSession == null) return;
                    s = activeSession;
                }
                if (retryModel) readInfoModel(myEpoch, s);
                if (Source.CAN.equals(ss.source)) discoverCanOdometer(myEpoch, s, sources);
                synchronized (LOCK) {
                    if (epoch != myEpoch || activeSession != s) return;
                    updated = buildSelectors(sources);
                    activeSelectors = updated;
                }
                if (!readPollFallback) subscribeBatch(myEpoch, s, updated);
            }
        }
        notifyListeners();
    }

    /** Generations are monotonic within one session; disconnect clears the comparison baseline. */
    private static boolean olderSourceGeneration(SourceState previous, SourceState incoming) {
        return previous != null && incoming.sourceGeneration < previous.sourceGeneration;
    }

    /** Clears all cached EVCC readings that originated from {@code source}, triggering instant native fallback. */
    static void invalidateSourceValues(String source) {
        if (source == null || source.isEmpty()) return;
        BY_SELECTOR.entrySet().removeIf(e -> source.equals(e.getValue().source));
        if (source.equals(cellSource)) {
            CELLS.clear();
            cellSource = "";
        }
        if (source.equals(cellTempSource)) {
            CELL_TEMPS.clear();
            cellTempSource = "";
        }
    }

    private static void scheduleReconnectLocked(String reason) {
        clearConnectionLocked();
        if (!started || mode != Mode.EVCC) {
            updateStateLocked(mode == Mode.EVCC ? State.DISCONNECTED : State.DISABLED, reason);
            return;
        }
        long delay = RETRY_DELAYS_MS[Math.min(retryAttempt, RETRY_DELAYS_MS.length - 1)];
        retryAttempt = Math.min(retryAttempt + 1, RETRY_DELAYS_MS.length);
        updateStateLocked(State.WAITING_TO_RETRY, reason);
        cancelTask(retryTask);
        if (worker != null && !worker.isShutdown()) {
            retryTask = worker.schedule(EvccApiChannel::bindNow, delay, TimeUnit.MILLISECONDS);
        }
    }

    private static void disconnectLocked(State targetState, String reason) {
        cancelTask(retryTask);
        retryTask = null;
        clearConnectionLocked();
        updateStateLocked(targetState, reason);
    }

    private static void clearConnectionLocked() {
        epoch++;
        cancelTask(bindTimeoutTask);
        bindTimeoutTask = null;
        cancelTask(pollTask);
        pollTask = null;
        SessionProxy oldSession = activeSession;
        activeSession = null;
        IBinder oldBinder = activeBinder;
        IBinder.DeathRecipient oldDeath = activeDeath;
        ServiceConnection oldConn = activeConn;
        boolean wasBound = bound;
        activeBinder = null;
        activeDeath = null;
        activeConn = null;
        bound = false;
        apiInfo = null;
        sessionInfo = null;
        readPollFallback = false;
        acceptedSubscriptions = 0;
        failedSubscriptions = 0;
        lastSequence = 0;
        resyncPending = false;
        clearDataCaches();

        if (oldBinder != null && oldDeath != null) {
            try { oldBinder.unlinkToDeath(oldDeath, 0); } catch (RuntimeException ignored) { }
        }
        if (oldSession != null) {
            // Release EVCC session leases cleanly off the caller lock.
            ScheduledExecutorService exec = worker;
            if (exec != null && !exec.isShutdown()) {
                exec.execute(() -> {
                    try { oldSession.replaceSubscriptions(Collections.emptyList()); } catch (Throwable ignored) { }
                    safeClose(oldSession);
                });
            } else {
                safeClose(oldSession);
            }
        }
        Context app = appContext;
        if (wasBound && oldConn != null && app != null) {
            try { app.unbindService(oldConn); } catch (IllegalArgumentException ignored) { }
        }
    }

    private static void clearDataCaches() {
        sessionInfoModel = null;
        waitingForVhalModel = false;
        canOdometer = null;
        BY_SELECTOR.clear();
        DIAG_BY_KEY.clear();
        SOURCE_STATES.clear();
        E22H_LOGGED_PROPS.clear();
        CELLS.clear();
        CELL_TEMPS.clear();
        synchronized (TEMP_MUX) { TEMP_MUX.reset(); }
        cellSource = "";
        cellTempSource = "";
        lastDataAtMs = 0;
        lastCellAtMs = 0;
    }

    private static void safeClose(SessionProxy session) {
        if (session == null) return;
        try { session.close(); } catch (Throwable ignored) { }
    }

    private static void cancelTask(ScheduledFuture<?> task) {
        if (task != null) task.cancel(false);
    }

    private static void updateStateLocked(State newState, String newDetail) {
        state = newState;
        detail = newDetail == null ? "" : newDetail;
    }

    // ---- Incoming property record processing (package-private for unit tests) ----

    static void acceptRecord(PropertyRecord rec, long now) {
        if (rec == null) return;
        if (VehicleProfile.usesBoschSignals()) { acceptBoschRecord(rec, now); return; }
        if (VehicleProfile.usesLynk08Signals()) {
            acceptDx11Record(rec, now);
            return;
        }
        if (VehicleProfile.usesE22hCapiSignals()) {
            acceptE22hRecord(rec, now);
            return;
        }
        if (!VehicleProfile.usesE245Protocols()) return;
        PropertySelector sel = rec.requestedSelector;
        Integer key = null;
        if (VehicleProfile.readsCapiHybridTelemetry()) {
            sel = capiHybridSelector(rec);
            if (sel == null) return;
            for (Binding b : capiHybridBindings()) if (b.selectors.contains(sel)) { key = b.key; break; }
        } else {
            key = sel == null ? null : SELECTOR_TO_KEY.get(sel);
        }
        if (key == null && !VehicleProfile.readsCapiHybridTelemetry() && rec.descriptor != null) {
            if (!rec.descriptor.name.isEmpty()) key = NAME_TO_KEY.get(rec.descriptor.name.toLowerCase(Locale.ROOT));
            if (key == null) key = ID_TO_KEY.get(rec.descriptor.canonicalId & 0xFFFF_FFFFL);
            if (key == null) {
                for (String alias : rec.descriptor.aliases) {
                    key = NAME_TO_KEY.get(alias.toLowerCase(Locale.ROOT));
                    if (key != null) break;
                }
            }
        }
        if (key == null) return;
        if ((key == VehicleBatteryReader.CABIN_EGY_DISTBN_W || key == VehicleBatteryReader.BATT_THM_EGY_DISTBN_W)
                && !VehicleProfile.usesEnergyDistributionThermalLoads()) return;

        String resolvedSrc = !rec.resolvedSource.isEmpty() ? rec.resolvedSource
                : (rec.descriptor == null ? "" : rec.descriptor.source);
        String rawName = rec.descriptor != null && !rec.descriptor.name.isEmpty() ? rec.descriptor.name
                : (sel != null ? sel.name : "");
        String propName = normalizePropName(key, rec, rawName);

        if (!EvccApiProtocol.isUsable(rec)) {
            if (sel != null) BY_SELECTOR.remove(sel);
            String st = rec.value != null && !rec.value.initialized ? rec.value.status : rec.status;
            DIAG_BY_KEY.put(key, new PropDiag(st, resolvedSrc, propName, rec.message));
            return;
        }
        noteSourceLive(resolvedSrc, rec.descriptor == null ? 0L : rec.descriptor.sourceGeneration, now);

        // Special array/multiplex decoders
        if (key == ApvpBatteryStream.CELL_UI_ARRAY) {
            int[] raw = extractStructPayload(EvccApiProtocol.parseIntArray(rec.value), 24);
            if (raw != null) {
                VehicleBatteryReader.DecodedCells decoded = VehicleBatteryReader.decodeCells(raw);
                if (decoded.cellCount > 0) VehicleProfile.observeCells(decoded.cellCount);
                for (VehicleBatteryReader.CellSample c : decoded.cells) CELLS.put(c.cell, c);
                if (!decoded.cells.isEmpty() || decoded.cellCount > 0) {
                    cellSource = resolvedSrc;
                    lastCellAtMs = now;
                    lastDataAtMs = now;
                    DIAG_BY_KEY.put(key, new PropDiag(Status.AVAILABLE, resolvedSrc, propName, ""));
                }
            }
            return;
        }
        if (key == ApvpBatteryStream.CELL_TEMP_ARRAY) {
            int[] raw = extractStructPayload(EvccApiProtocol.parseIntArray(rec.value), 6);
            int[] decoded = VehicleBatteryReader.decodeCellTemp(raw);
            if (decoded != null) {
                CELL_TEMPS.put(decoded[0], decoded[1]);
                VehicleProfile.observeSensorNumber(decoded[0]);
                cellTempSource = resolvedSrc;
                lastDataAtMs = now;
                DIAG_BY_KEY.put(key, new PropDiag(Status.AVAILABLE, resolvedSrc, propName, ""));
            }
            return;
        }

        double num = EvccApiProtocol.parseDouble(rec.value);
        if (VehicleProfile.readsCapiHybridTelemetry()) num = CapiHybridSignals.canonicalValue(key, resolvedSrc, num);
        boolean invalidEnergyDistbn = (key == VehicleBatteryReader.CABIN_EGY_DISTBN_W
                || key == VehicleBatteryReader.BATT_THM_EGY_DISTBN_W)
                && (!Double.isFinite(num) || num < 0 || num > 20440 || num != Math.rint(num));
        if (!Double.isFinite(num) || invalidEnergyDistbn
                || (VehicleProfile.readsCapiHybridTelemetry() && !CapiHybridSignals.valid(key, num))) {
            Binding owner = sel == null ? bindingFor(key) : null;
            PropertySelector slot = sel != null ? sel : (owner != null && !owner.selectors.isEmpty() ? owner.selectors.get(0) : null);
            if (slot != null) BY_SELECTOR.remove(slot);
            DIAG_BY_KEY.put(key, new PropDiag(Status.UNSUPPORTED, resolvedSrc, propName,
                    Double.isFinite(num) ? "Invalid signal value" : "Non-numeric value"));
            return;
        }

        if (key == ApvpBatteryStream.CELL_T_SENSOR || key == ApvpBatteryStream.CELL_T_VALUE) {
            double[] pair = { key == ApvpBatteryStream.CELL_T_SENSOR ? num : Double.NaN,
                    key == ApvpBatteryStream.CELL_T_VALUE ? num : Double.NaN };
            int[] decoded;
            synchronized (TEMP_MUX) { decoded = TEMP_MUX.accept(pair); }
            if (decoded != null) {
                CELL_TEMPS.put(decoded[0], decoded[1]);
                VehicleProfile.observeSensorNumber(decoded[0]);
                cellTempSource = resolvedSrc;
                lastDataAtMs = now;
                DIAG_BY_KEY.put(ApvpBatteryStream.CELL_TEMP_ARRAY, new PropDiag(Status.AVAILABLE, resolvedSrc, propName, ""));
            }
            return;
        }

        // Store scalar reading
        Binding owner = bindingFor(key);
        if (sel == null && owner == null) return;
        PropertySelector slot = sel != null ? sel : owner.selectors.get(0);
        BY_SELECTOR.put(slot, new Reading(num, resolvedSrc, propName, now));
        DIAG_BY_KEY.put(key, new PropDiag(Status.AVAILABLE, resolvedSrc, propName, ""));
        lastDataAtMs = now;

        // Keep VehicleProfile up to date just like native streams
        if (key == VehicleBatteryReader.HV_BATT_CAP) VehicleProfile.observeCapacity(num);
        if (key == ApvpBatteryStream.SENSOR_COUNT) VehicleProfile.observeSensorCount((int) num);
        if (key == CAN_SOC_MIN || key == CAN_SOC_MAX) {
            Double lo = scalar(CAN_SOC_MIN, 0, 20), hi = scalar(CAN_SOC_MAX, 80, 100);
            if (lo != null && hi != null) VehicleProfile.observeSocWindow(lo, hi);
        }
        if (key == CAN_ENERGY_LEFT || key == CAN_ROOM_WH) {
            PackEnergy.Reading bms = bmsEnergyReading(now);
            if (bms != null) VehicleProfile.observeUsableEnergy(bms.usableWh());
        }
    }

    /** Bosch uses exact source/name selectors; the adapter alone converts accepted scalar raw codes. */
    private static void acceptBoschRecord(PropertyRecord rec, long now) {
        PropertyDescriptor d = rec.descriptor;
        PropertySelector requested = rec.requestedSelector;
        BoschBatterySignals.Signal signal = requested == null
                ? (d == null ? null : BoschBatterySignals.match(d.source, d.name, d.areaId))
                : requested.id != null ? null : BoschBatterySignals.match(requested.source, requested.name,
                        requested.areaId == null ? -1 : requested.areaId);
        if (signal == null) return;
        PropertySelector selector = scopedName(signal.name, signal.source, signal.area);
        SourceState current = SOURCE_STATES.get(signal.source);
        // Source status is authoritative. An old callback cannot revive a disabled or replaced source.
        if (current == null || !(Status.AVAILABLE.equals(current.state) || Status.PENDING.equals(current.state))
                || (d != null && current.sourceGeneration > 0 && d.sourceGeneration != current.sourceGeneration)) return;
        if (!EvccApiProtocol.isUsable(rec)) {
            BY_SELECTOR.remove(selector);
            if (signal.key == BoschBatterySignals.CONNECTOR_STATE || signal.key == BoschBatterySignals.CHARGE_STATE)
                clearBoschChargingWork();
            DIAG_BY_KEY.put(signal.key, new PropDiag(rec.status, signal.source, signal.name, rec.message));
            return;
        }
        if (d == null || d.areaId != signal.area || !signal.source.equals(d.source) || !signal.name.equals(d.name)
                || (!rec.resolvedSource.isEmpty() && !signal.source.equals(rec.resolvedSource))) return;
        // Only scalar numeric descriptors: never parse an opaque PA packet or formatted arbitrary text as a number.
        String type = d.dataType.toUpperCase(Locale.ROOT);
        boolean enumKey = signal.key == CarSignals.CURRENT_GEAR || signal.key == BoschBatterySignals.CONNECTOR_STATE
                || signal.key == BoschBatterySignals.CHARGE_STATE;
        boolean numeric = type.equals("INT32") || type.equals("INT64") || type.equals("FLOAT") || type.equals("DOUBLE")
                || (type.equals("ENUM") && enumKey);
        // Scalar measurements and raw codes may be LONG or DOUBLE, never booleans, labels or PA packets.
        boolean scalarNumber = EvccApiProtocol.ValueType.LONG.equals(rec.value.type)
                || EvccApiProtocol.ValueType.DOUBLE.equals(rec.value.type);
        double raw = numeric && scalarNumber ? dx11Number(rec.value, d.dataType) : Double.NaN;
        // EVCC transports Enum descriptors as STRING. Only these three known enums may use the
        // exact decimal raw field; their OEM whitelist still validates the parsed integer below.
        if (enumKey && type.equals("ENUM") && EvccApiProtocol.ValueType.STRING.equals(rec.value.type))
            raw = strictDecimalEnum(rec.value.rawValue);
        double value = signal.canonical(raw);
        if (!Double.isFinite(value)) {
            BY_SELECTOR.remove(selector);
            if (signal.key == BoschBatterySignals.CONNECTOR_STATE || signal.key == BoschBatterySignals.CHARGE_STATE)
                clearBoschChargingWork();
            DIAG_BY_KEY.put(signal.key, new PropDiag(Status.UNSUPPORTED, signal.source, signal.name, "Invalid signal value"));
            return;
        }
        noteSourceLive(d.source, d.sourceGeneration, now);
        if (signal.key == BoschBatterySignals.CONNECTOR_STATE || signal.key == BoschBatterySignals.CHARGE_STATE) {
            Reading previous = BY_SELECTOR.get(selector);
            if (previous == null || previous.value != value) clearBoschChargingWork();
        }
        BY_SELECTOR.put(selector, new Reading(value, d.source, d.name, now,
                signal.rawElectrical() ? raw : Double.NaN, signal.conversion()));
        DIAG_BY_KEY.put(signal.key, new PropDiag(Status.AVAILABLE, d.source, d.name, ""));
        lastDataAtMs = now;
    }

    private static double strictDecimalEnum(String raw) {
        if (raw == null || raw.isEmpty() || raw.length() > 11) return Double.NaN;
        int start = raw.charAt(0) == '-' ? 1 : 0;
        if (start == raw.length()) return Double.NaN;
        for (int i = start; i < raw.length(); i++)
            if (raw.charAt(i) < '0' || raw.charAt(i) > '9') return Double.NaN;
        try { return Integer.parseInt(raw); }
        catch (NumberFormatException invalid) { return Double.NaN; }
    }

    private static void clearBoschChargingWork() {
        for (BoschBatterySignals.Signal candidate : BoschBatterySignals.SIGNALS) {
            if (candidate.key == BoschBatterySignals.CHARGING_WORK_V || candidate.key == BoschBatterySignals.CHARGING_WORK_A) {
                BY_SELECTOR.remove(scopedName(candidate.name, candidate.source, candidate.area));
                DIAG_BY_KEY.put(candidate.key, new PropDiag(Status.UNAVAILABLE, candidate.source, candidate.name, ""));
            }
        }
    }

    static BoschBatterySignals.ChargingWork boschChargingWork() {
        if (!VehicleProfile.usesBoschSignals()) return null;
        return BoschBatterySignals.chargingWork(scalar(BoschBatterySignals.CONNECTOR_STATE, 0, 4),
                scalar(BoschBatterySignals.CHARGE_STATE, 1, 9), scalar(BoschBatterySignals.CHARGING_WORK_V, 50, 1000),
                scalar(BoschBatterySignals.CHARGING_WORK_A, -1000, 1000));
    }

    private static void acceptDx11Record(PropertyRecord rec, long now) {
        PropertyDescriptor d = rec.descriptor;
        PropertySelector selector = rec.requestedSelector;
        Lynk08CanOdometer target = canOdometer;
        PropertySelector manual = manualOdometer;
        boolean manualRecord = manual != null && (manual.equals(selector)
                || (selector == null && d != null && Source.CAN.equals(d.source)
                && (manual.id != null ? manual.id == d.canonicalId : manual.name.equals(d.name))));
        if (manualRecord && staleDx11Source(Source.CAN, d)) return;
        if (manualRecord && EvccApiProtocol.isUsable(rec) && (rec.resolvedSource.isEmpty() || Source.CAN.equals(rec.resolvedSource))) {
            // A name specified by the driver may initially be pending. Resolve it against the
            // actual source/area/units on a usable event, including on reconnection.
            Lynk08CanOdometer resolved = Lynk08CanOdometer.match(d, manual, odometerUnit);
            if (resolved != null && !resolved.same(target)) {
                replaceCanOdometer(resolved);
                target = resolved;
            }
        }
        boolean odometer = target != null && (manualRecord || target.selector.equals(selector)
                || (selector == null && d != null && Source.CAN.equals(d.source) && target.id == d.canonicalId));
        if (odometer) selector = target.selector;
        if (selector == null && d != null) {
            if (Source.VHAL.equals(d.source)) selector = vhal((int) d.canonicalId, d.areaId);
            else if (Source.APVP.equals(d.source) && d.areaId == 0) selector = findDx11ApvpSelector(d);
        }
        Integer key = odometer ? Integer.valueOf(CAN_ODOMETER) : DX11_KEYS.get(selector);
        if (key == null) return;
        if (staleDx11Source(selector.source, d)) return;
        if (!EvccApiProtocol.isUsable(rec)) {
            BY_SELECTOR.remove(selector);
            String status = rec.value != null && !Status.AVAILABLE.equals(rec.value.status)
                    ? rec.value.status : rec.status;
            DIAG_BY_KEY.put(key, new PropDiag(status, selector.source, selector.name, rec.message));
            return;
        }
        int expectedArea = selector.areaId == null ? 0 : selector.areaId;
        if (d == null || d.areaId != expectedArea || !selector.source.equals(d.source)
                || (!rec.resolvedSource.isEmpty() && !selector.source.equals(rec.resolvedSource))
                || (selector.id != null ? selector.id != d.canonicalId : !dx11NameMatches(selector, d))) {
            BY_SELECTOR.remove(selector);
            return;
        }
        Lynk08Vhal.Signal vhalSig = Source.VHAL.equals(d.source) ? Lynk08Vhal.byIdAndArea((int) d.canonicalId, d.areaId) : null;
        if (vhalSig != null && vhalSig.integerType()
                && (!("INT32".equalsIgnoreCase(d.dataType) || "ENUM".equalsIgnoreCase(d.dataType))
                || !(EvccApiProtocol.ValueType.LONG.equals(rec.value.type)
                || EvccApiProtocol.ValueType.STRING.equals(rec.value.type)))) {
            BY_SELECTOR.remove(selector);
            return;
        }
        double value = dx11Number(rec.value, d.dataType);
        boolean valid;
        if (odometer) {
            value = target.kilometres(value, rec.value.type);
            // Identity, generation and unit were already resolved on discovery. Some event
            // descriptors omit the description; a conflicting unit or another generation still fails.
            Lynk08CanOdometer current = Lynk08CanOdometer.match(d, target.selector, target.unit);
            valid = target.same(current) && Double.isFinite(value);
        } else {
            valid = Source.VHAL.equals(d.source) ? (vhalSig != null && vhalSig.valid(value))
                    : ApvpBatteryStream.lynk08ValueValid(key, value);
        }
        if (!valid) {
            BY_SELECTOR.remove(selector);
            return;
        }

        String name = normalizePropName(key, rec, d.name);
        noteSourceLive(d.source, d.sourceGeneration, now);
        BY_SELECTOR.put(selector, new Reading(value, d.source, name, now));
        DIAG_BY_KEY.put(key, new PropDiag(Status.AVAILABLE, d.source, name, ""));
        lastDataAtMs = now;
        if (key == VehicleBatteryReader.HV_BATT_CAP) VehicleProfile.observeCapacity(value);
        if (key == Lynk08Vhal.CAPACITY_WH) VehicleProfile.observeNominalWh(value);
    }

    /** Accepts strictly Source.CAPI area 0 records for E22H (Geome Xingyuan), decoding CarService scalars & raw byte[]. */
    private static void acceptE22hRecord(PropertyRecord rec, long now) {
        PropertyDescriptor d = rec.descriptor;
        PropertySelector requested = rec.requestedSelector;
        if (!rec.resolvedSource.isEmpty() && !Source.CAPI.equals(rec.resolvedSource)) return;
        if (d != null && !Source.CAPI.equals(d.source)) return;
        if (requested != null && !Source.CAPI.equals(requested.source)) return;

        Long propId = requested != null && requested.id != null ? requested.id
                : (d != null ? Long.valueOf(d.canonicalId & 0xFFFF_FFFFL) : null);
        if (propId == null) return;
        E22hCapiSignals.Spec spec = E22hCapiSignals.byPropId(propId);
        if (spec == null) return;
        if (d != null && (d.canonicalId & 0xFFFF_FFFFL) != (spec.propId & 0xFFFF_FFFFL)) return;
        int recArea = d != null ? d.areaId : (requested != null && requested.areaId != null ? requested.areaId : -1);
        if (requested != null && requested.areaId != null && d != null && requested.areaId != d.areaId) return;
        PropertySelector target;
        if (recArea == spec.areaId) {
            target = spec.selector;
        } else if (spec.fallbackSelector != null && recArea == E22hCapiSignals.AREA_GLOBAL) {
            target = spec.fallbackSelector;
        } else {
            return;
        }
        if (staleDx11Source(Source.CAPI, d)) return;

        String propName = E22hCapiSignals.displayName(spec, d == null ? "" : d.name);
        if (!EvccApiProtocol.isUsable(rec)) {
            BY_SELECTOR.remove(target);
            if (spec.encoding == E22hCapiSignals.Encoding.ENERGY_DISPLAY_7B) {
                BY_SELECTOR.remove(E22H_CLIMATE_SEL);
                BY_SELECTOR.remove(E22H_DRIVE_SEL);
                BY_SELECTOR.remove(E22H_OTHER_SEL);
            }
            if (target == spec.selector || !BY_SELECTOR.containsKey(spec.selector)) {
                String st = rec.value != null && !Status.AVAILABLE.equals(rec.value.status) ? rec.value.status : rec.status;
                DIAG_BY_KEY.put(spec.key, new PropDiag(st, Source.CAPI, propName, rec.message));
            }
            return;
        }

        String dataType = d == null ? "" : d.dataType;
        noteSourceLive(Source.CAPI, d == null ? 0L : d.sourceGeneration, now);

        if (spec.encoding == E22hCapiSignals.Encoding.ENERGY_DISPLAY_7B) {
            E22hCapiSignals.EnergyDisplay disp = E22hCapiSignals.decodeEnergyDisplay(rec.value, dataType);
            if (E22H_LOGGED_PROPS.add(spec.propId)) {
                Log.i(TAG, "E22H CAPI 0x" + Integer.toHexString(spec.propId) + " area=0x" + Integer.toHexString(spec.areaId)
                        + " (" + propName + ") dt=" + dataType
                        + " vt=" + rec.value.type + " raw=" + rec.value.rawValue + " str=" + rec.value.stringValue
                        + " -> " + (disp == null ? "null" : ("drv=" + disp.driveW + "W ac=" + disp.climateW + "W oth=" + disp.otherW + "W")));
            }
            if (disp == null) {
                BY_SELECTOR.remove(E22H_CLIMATE_SEL);
                BY_SELECTOR.remove(E22H_DRIVE_SEL);
                BY_SELECTOR.remove(E22H_OTHER_SEL);
                DIAG_BY_KEY.put(CapiHybridSignals.CLIMATE_POWER_W, new PropDiag(Status.UNSUPPORTED, Source.CAPI, propName, "Invalid byte payload"));
                return;
            }
            if (Double.isFinite(disp.climateW)) {
                BY_SELECTOR.put(E22H_CLIMATE_SEL, new Reading(disp.climateW, Source.CAPI, propName, now));
                DIAG_BY_KEY.put(CapiHybridSignals.CLIMATE_POWER_W, new PropDiag(Status.AVAILABLE, Source.CAPI, propName, ""));
            } else {
                BY_SELECTOR.remove(E22H_CLIMATE_SEL);
            }
            if (Double.isFinite(disp.driveW)) {
                BY_SELECTOR.put(E22H_DRIVE_SEL, new Reading(disp.driveW, Source.CAPI, propName, now));
            } else {
                BY_SELECTOR.remove(E22H_DRIVE_SEL);
            }
            if (Double.isFinite(disp.otherW)) {
                BY_SELECTOR.put(E22H_OTHER_SEL, new Reading(disp.otherW, Source.CAPI, propName, now));
            } else {
                BY_SELECTOR.remove(E22H_OTHER_SEL);
            }
            lastDataAtMs = now;
            return;
        }

        double value = E22hCapiSignals.decodeScalar(spec, rec.value, dataType);
        if (E22H_LOGGED_PROPS.add(spec.propId ^ (recArea == 0 ? 0 : 1))) {
            Log.i(TAG, "E22H CAPI 0x" + Integer.toHexString(spec.propId) + " area=0x" + Integer.toHexString(recArea)
                    + " (" + propName + ") dt=" + dataType
                    + " vt=" + rec.value.type + " d=" + rec.value.doubleValue + " l=" + rec.value.longValue
                    + " b=" + rec.value.booleanValue + " raw=" + rec.value.rawValue + " str=" + rec.value.stringValue
                    + " -> " + value);
        }
        if (!Double.isFinite(value)) {
            BY_SELECTOR.remove(target);
            if (target == spec.selector || !BY_SELECTOR.containsKey(spec.selector)) {
                DIAG_BY_KEY.put(spec.key, new PropDiag(Status.UNSUPPORTED, Source.CAPI, propName, "Invalid E22H CAPI value"));
            }
            return;
        }
        BY_SELECTOR.put(target, new Reading(value, Source.CAPI, propName, now));
        DIAG_BY_KEY.put(spec.key, new PropDiag(Status.AVAILABLE, Source.CAPI, propName, ""));
        lastDataAtMs = now;
    }

    private static PropertySelector findDx11ApvpSelector(PropertyDescriptor d) {
        PropertySelector exact = apvp(d.name);
        if (DX11_KEYS.containsKey(exact)) return exact;
        for (PropertySelector candidate : DX11_KEYS.keySet()) {
            if (Source.APVP.equals(candidate.source) && dx11NameMatches(candidate, d)) return candidate;
        }
        return exact;
    }

    private static boolean dx11NameMatches(PropertySelector selector, PropertyDescriptor d) {
        if (selector.name.equals(d.name) || ApvpSignalConfig.sameSpelling(selector.name, d.name)) return true;
        for (String alias : d.aliases) {
            if (selector.name.equals(alias) || ApvpSignalConfig.sameSpelling(selector.name, alias)) return true;
        }
        return false;
    }

    private static boolean staleDx11Source(String source, PropertyDescriptor descriptor) {
        SourceState current = SOURCE_STATES.get(source);
        return current != null && (Status.UNAVAILABLE.equals(current.state)
                || (descriptor != null && descriptor.sourceGeneration > 0 && descriptor.sourceGeneration < current.sourceGeneration));
    }

    private static double dx11Number(EvccApiProtocol.Value value, String descriptorType) {
        if (EvccApiProtocol.ValueType.LONG.equals(value.type) || EvccApiProtocol.ValueType.DOUBLE.equals(value.type)) {
            return EvccApiProtocol.parseDouble(value);
        }
        String dt = descriptorType == null ? "" : descriptorType.trim().toUpperCase(Locale.ROOT);
        if (EvccApiProtocol.ValueType.BOOLEAN.equals(value.type)) {
            if (dt.equals("BOOLEAN") || dt.equals("BOOL") || dt.contains("ENUM") || dt.contains("INT")) {
                return EvccApiProtocol.parseDouble(value);
            }
            return Double.NaN;
        }
        // Some providers transport numeric primitives or APVP enums ("1 (ConversionToLVSide)") as strings.
        // Accept numeric/enum descriptors via EvccApiProtocol.parseDouble; never parse opaque structs or text labels.
        if (!EvccApiProtocol.ValueType.STRING.equals(value.type)) return Double.NaN;
        if (dt.isEmpty() || dt.equals("FLOAT") || dt.equals("DOUBLE") || dt.contains("INT") || dt.contains("ENUM")) {
            return EvccApiProtocol.parseDouble(value);
        }
        return Double.NaN;
    }

    /**
     * Corrects EVCC's VhalPropertyNames display typo where AOSP GEAR_SELECTION (0x11400400) and CURRENT_GEAR
     * (0x11400401) are mislabeled as HVAC_FAN_SPEED / HVAC_FAN_DIRECTION while still carrying real gear values.
     */
    private static String normalizePropName(int key, PropertyRecord rec, String name) {
        long cid = rec.descriptor == null ? -1L : (rec.descriptor.canonicalId & 0xFFFF_FFFFL);
        if (key == CarSignals.GEAR_SELECTION && cid == (CarSignals.GEAR_SELECTION & 0xFFFF_FFFFL)
                && name.toUpperCase(Locale.ROOT).startsWith("HVAC_")) {
            return "GEAR_SELECTION";
        }
        if (key == CarSignals.CURRENT_GEAR && cid == (CarSignals.CURRENT_GEAR & 0xFFFF_FFFFL)
                && name.toUpperCase(Locale.ROOT).startsWith("HVAC_")) {
            return "CURRENT_GEAR";
        }
        return name;
    }

    /** Promotes a source from PENDING/absent to AVAILABLE once it actually delivers usable data. */
    private static void noteSourceLive(String source, long generation, long now) {
        if (source == null || source.isEmpty()) return;
        SourceState cur = SOURCE_STATES.get(source);
        if (cur == null || Status.PENDING.equals(cur.state)) {
            SOURCE_STATES.put(source, new SourceState(source, Status.AVAILABLE, cur == null ? "" : cur.message,
                    generation > 0 ? generation : (cur == null ? 0L : cur.sourceGeneration), now));
        }
    }

    /** Unwraps PAUInt8ArrayFuncTypeN raw struct bytes when EVCC delivers BYTES_BASE64 instead of extracted data[]. */
    private static int[] extractStructPayload(int[] raw, int expectedLen) {
        if (raw == null || raw.length == expectedLen) return raw;
        int padded = (expectedLen + 3) & ~3;
        if (raw.length == expectedLen + 12 || raw.length == padded + 12) {
            byte[] bytes = new byte[raw.length];
            for (int i = 0; i < raw.length; i++) bytes[i] = (byte) raw[i];
            return ApvpBatteryStream.structData(bytes, expectedLen);
        }
        return raw;
    }

    // ---- Status & property-link diagnostics for Settings ----

    /** Concise one-line summary for the Settings left-hand card. */
    static String summaryLine() {
        if (mode == Mode.NATIVE) {
            VehicleBatteryReader r = BatteryDataHub.reader();
            boolean v = r != null && r.vhalConnected();
            boolean a = r != null && r.apvpConnected();
            if (v && a) return I18n.t("Built-in channels") + " · VHAL · APVP";
            if (v) return I18n.t("Built-in channels") + " · VHAL";
            if (r != null && r.hasLynk08VhalValues()) {
                return I18n.t("Built-in channels") + (a ? " · CarPropertyManager · APVP" : " · CarPropertyManager");
            }
            if (a) return I18n.t("Built-in channels") + " · APVP";
            if (VehicleProfile.usesE22hCapiSignals()) return I18n.t("Built-in channels") + " · " + I18n.t("Requires EVCC Open API");
            return I18n.t("Built-in channels") + " · " + I18n.t("Waiting for car");
        }
        String st = I18n.t(stateLabel(state));
        return st.startsWith("EVCC") ? st : "EVCC · " + st;
    }

    static String stateLabel(State s) {
        switch (s) {
            case DISABLED: return "Not in use (built-in mode)";
            case NOT_INSTALLED: return "EVCC not installed";
            case BINDING: return "Connecting to EVCC…";
            case CONNECTED: return "Connected";
            case UNAUTHORIZED: return "Not authorized in EVCC";
            case SERVICE_DISABLED: return "EVCC Open API not enabled or not authorized";
            case MISSING_PERMISSION: return "Missing property read permission";
            case INCOMPATIBLE: return "Incompatible EVCC API version";
            case WAITING_TO_RETRY: return "Disconnected · retrying…";
            default: return "Disconnected";
        }
    }

    /** Full connection + per-property fallback status snapshot for Settings -> Data connection. */
    static StatusSnapshot statusSnapshot() {
        long now = System.currentTimeMillis();
        VehicleBatteryReader reader = BatteryDataHub.reader();
        boolean vhalUp = reader != null && reader.vhalConnected();
        boolean apvpUp = reader != null && reader.apvpConnected();
        int vhalCnt = VhalStream.floats().size() + VhalStream.ints().size();
        int apvpCnt = reader == null ? 0 : reader.nativeApvpScalarCount();
        PackEnergy.Reading bms = VehicleProfile.usesE245Protocols() ? PackEnergy.nativeLatest() : null;
        boolean canFresh = bms != null && bms.fresh(now);
        long canAgeS = bms == null ? -1 : Math.max(0, (now - bms.atMs) / 1000L);
        if (VehicleProfile.hasNativeCanStream()) {
            long nativeAt = NativeCanFallback.lastUpdatedMs();
            canFresh = nativeAt > 0;
            canAgeS = nativeAt > 0 ? Math.max(0, (now - nativeAt) / 1000L) : -1;
        }

        List<SourceState> sources = new ArrayList<>(SOURCE_STATES.values());
        Collections.sort(sources, Comparator.comparing(s -> s.source));

        List<PropertyRow> rows = buildPropertyRows(reader, bms, now);
        int evccC = 0, fbC = 0, natC = 0, unC = 0;
        for (PropertyRow pr : rows) {
            if (pr.route == Route.EVCC) evccC++;
            else if (pr.route == Route.FALLBACK) fbC++;
            else if (pr.route == Route.NATIVE) natC++;
            else unC++;
        }

        return new StatusSnapshot(mode, state, detail, apiInfo, sessionInfo, readPollFallback,
                acceptedSubscriptions, failedSubscriptions, Collections.unmodifiableList(sources),
                vhalUp, apvpUp, canFresh, vhalCnt, apvpCnt, canAgeS,
                Collections.unmodifiableList(rows), evccC, fbC, natC, unC);
    }

    private static List<PropertyRow> buildPropertyRows(VehicleBatteryReader r, PackEnergy.Reading bms, long now) {
        List<PropertyRow> out = new ArrayList<>();
        boolean evcc = mode == Mode.EVCC;
        if (VehicleProfile.usesBoschSignals()) {
            out.add(signalRow("Charge level", "Car SOC", CarSignals.Q.SOC_DISPLAY, CarSignals.TYPE_EV_BATTERY_PERCENTAGE,
                    v -> UiFormat.fixed(v, 0, " %"), evcc));
            out.add(scalarRow("Battery pack", "Pack voltage", r, VehicleBatteryReader.BATT_VOLTAGE_V,
                    0, BoschBatterySignals.PACK_VOLTAGE_MAX, "", v -> UiFormat.fixed(v, 2, " V"), evcc));
            out.add(scalarRow("Battery pack", "Pack current", r, VehicleBatteryReader.BATT_CURRENT_A,
                    -BoschBatterySignals.PACK_CURRENT_LIMIT, BoschBatterySignals.PACK_CURRENT_LIMIT, "",
                    v -> UiFormat.fixed(v, 1, " A"), evcc));
            out.add(signalRow("Vehicle", "Gear", CarSignals.Q.GEAR, CarSignals.CURRENT_GEAR, v -> gearText((int) v), evcc));
            out.add(signalRow("Vehicle", "Speed", CarSignals.Q.SPEED, CarSignals.PERF_VEHICLE_SPEED,
                    v -> UiFormat.fixed(v, 1, " km/h"), evcc));
            out.add(scalarRow("Charging", "Charging connector", r, BoschBatterySignals.CONNECTOR_STATE, 0, 4, "",
                    v -> I18n.t(BoschBatterySignals.connectorLabel(v)), evcc));
            out.add(scalarRow("Charging", "Charge state", r, BoschBatterySignals.CHARGE_STATE, 1, 9, "",
                    v -> I18n.t(BoschBatterySignals.chargeStateLabel(v)), evcc));
            BoschBatterySignals.ChargingWork work = boschChargingWork();
            out.add(work == null ? unavailableRow("Charging", "Charging work voltage", BoschBatterySignals.CHARGING_WORK_V, evcc)
                    : scalarRow("Charging", "Charging work voltage", r, BoschBatterySignals.CHARGING_WORK_V,
                            50, 1000, "", v -> UiFormat.fixed(v, 2, " V"), evcc));
            out.add(work == null ? unavailableRow("Charging", "Charging work current", BoschBatterySignals.CHARGING_WORK_A, evcc)
                    : scalarRow("Charging", "Charging work current", r, BoschBatterySignals.CHARGING_WORK_A,
                            -1000, 1000, "", v -> UiFormat.fixed(v, 1, " A"), evcc));
            out.add(signalRow("Vehicle", "Odometer", CarSignals.Q.ODOMETER, CarSignals.PERF_ODOMETER,
                    v -> UiFormat.fixed(v, 1, " km"), evcc));
            out.add(scalarRow("Range", "Electric range", r, VehicleBatteryReader.EV_RANGE_KM, 0, 1500, "",
                    v -> UiFormat.fixed(v, 0, " km"), evcc));
            out.add(scalarRow("Hybrid", "Fuel range", r, VehicleBatteryReader.FUEL_RANGE_KM, 0, 2000, "",
                    v -> UiFormat.fixed(v, 0, " km"), evcc));
            return out;
        }
        if (VehicleProfile.usesE22hCapiSignals()) {
            out.add(signalRow("Vehicle", "Gear", CarSignals.Q.GEAR, CarSignals.CURRENT_GEAR, v -> gearText((int) Math.round(v)), evcc));
            out.add(signalRow("Vehicle", "Speed", CarSignals.Q.SPEED, CarSignals.PERF_VEHICLE_SPEED, v -> UiFormat.fixed(v, 1, " km/h"), evcc));
            out.add(signalRow("Vehicle", "Odometer", CarSignals.Q.ODOMETER, CarSignals.PERF_ODOMETER,
                    v -> UiFormat.fixed(v, Math.abs(v - Math.rint(v)) > 1e-6 ? 1 : 0, " km"), evcc));
            out.add(signalRow("Charge level", "Car SOC", CarSignals.Q.SOC_DISPLAY, CarSignals.TYPE_EV_BATTERY_PERCENTAGE,
                    v -> UiFormat.fixed(v, 1, " %"), evcc));
            out.add(scalarRow("Battery pack", "Pack voltage", r, VehicleBatteryReader.BATT_VOLTAGE_V, 50, 1000, "", v -> UiFormat.fixed(v, 1, " V"), evcc));
            out.add(scalarRow("Battery pack", "Pack current", r, VehicleBatteryReader.BATT_CURRENT_A, -600, 600, "", v -> UiFormat.fixed(v, 1, " A"), evcc));
            out.add(scalarRow("Battery pack", "Pack temp avg", r, VehicleBatteryReader.HV_TEMP_AVG_C, -40, 120, "", v -> UiFormat.fixed(v, 1, " °C"), evcc));
            out.add(rangeRow(r, evcc));
            out.add(signalRow("Range", "Range display mode", CarSignals.Q.RANGE_MODE, ApvpBatteryStream.RANGE_MODE,
                    v -> v == 1 ? I18n.t("Rated") : v == 2 ? I18n.t("Dynamic") : UiFormat.MISSING, evcc));
            out.add(scalarRow("DC-DC and 12 V", "DC-DC", r, VehicleBatteryReader.DCDC_ACTIVE, 0, 1, "", v -> I18n.t(v != 0 ? "On" : "Off"), evcc));
            out.add(scalarRow("DC-DC and 12 V", "12 V voltage", r, VehicleBatteryReader.LV_BATTERY_V, 6, 20, "", v -> UiFormat.fixed(v, 1, " V"), evcc));
            out.add(scalarRow("Charging", "AC charge power", r, E22hCapiSignals.AC_CHARGE_KW, 0, 25, "", v -> UiFormat.fixed(v, 1, " kW"), evcc));
            out.add(scalarRow("Charging", "AC charger voltage", r, 308282952, 0, 1000, "", v -> UiFormat.fixed(v, 1, " V"), evcc));
            out.add(scalarRow("Charging", "AC charger current", r, 308282950, 0, 200, "", v -> UiFormat.fixed(v, 1, " A"), evcc));
            out.add(scalarRow("Charging", "Charge ETA", r, 306185647, 0, 1440, "", UiFormat::duration, evcc));
            out.add(scalarRow("Charging", "DC charge power", r, VehicleBatteryReader.DC_CHARGE_KW, 0, 400, "", v -> UiFormat.fixed(v, 1, " kW"), evcc));
            out.add(scalarRow("Trip & environment", "Car avg electric use", r, E22hCapiSignals.TRIP_AVG_ELC, -20, 100, "", v -> UiFormat.fixed(v, 1, " kWh/100km"), evcc));
            out.add(scalarRow("Loads", "Climate power signal", r, CapiHybridSignals.CLIMATE_POWER_W, 0, 25500, "", v -> UiFormat.fixed(v, 0, " W"), evcc));
            return out;
        }
        // Vehicle
        out.add(signalRow("Vehicle", "Gear", CarSignals.Q.GEAR, CarSignals.CURRENT_GEAR, v -> gearText((int) Math.round(v)), evcc));
        out.add(signalRow("Vehicle", "Speed", CarSignals.Q.SPEED, CarSignals.PERF_VEHICLE_SPEED, v -> UiFormat.fixed(v, 1, " km/h"), evcc));
        int odometerKey = VehicleProfile.usesLynk08Signals() && (canOdometer != null || manualOdometer != null)
                ? CAN_ODOMETER : CarSignals.PERF_ODOMETER;
        out.add(signalRow("Vehicle", "Odometer", CarSignals.Q.ODOMETER, odometerKey,
                v -> UiFormat.fixed(v, Math.abs(v - Math.rint(v)) > 1e-6 ? 1 : 0, " km"), evcc));
        // Charge level
        out.add(signalRow("Charge level", "BMS SOC", CarSignals.Q.SOC_BMS, VehicleBatteryReader.SOC_APVP, v -> UiFormat.fixed(v, 2, " %"), evcc));
        if (VehicleProfile.usesLynk08Signals()) {
            out.add(signalRow("Charge level", "Car SOC", CarSignals.Q.SOC_DISPLAY, CarSignals.TYPE_EV_BATTERY_PERCENTAGE,
                    v -> UiFormat.fixed(v, 1, " %"), evcc));
            out.add(scalarRow("Battery pack", "Reported pack capacity", r, Lynk08Vhal.CAPACITY_WH, 1000, 300_000,
                    "VHAL INFO_EV_BATTERY_CAPACITY", v -> UiFormat.fixed(v / 1000, 2, " kWh"), evcc));
        } else if (VehicleProfile.readsCapiHybridTelemetry()) {
            out.add(signalRow("Charge level", "Car SOC", CarSignals.Q.SOC_DISPLAY, CarSignals.TYPE_EV_BATTERY_PERCENTAGE,
                    v -> UiFormat.fixed(v, 0, " %"), evcc));
        } else {
            out.add(scalarRow("Charge level", "Car SOC", r, CarSignals.TYPE_EV_BATTERY_PERCENTAGE, 0, 100,
                    "VHAL TYPE_EV_BATTERY_PERCENTAGE", v -> UiFormat.fixed(v, 0, " %"), evcc));
        }
        // Battery pack
        out.add(scalarRow("Battery pack", "Pack voltage", r, VehicleBatteryReader.BATT_VOLTAGE_V, 0, 1000, "APVP HvBattUDc", v -> UiFormat.fixed(v, 1, " V"), evcc));
        out.add(scalarRow("Battery pack", "Pack current", r, VehicleBatteryReader.BATT_CURRENT_A, -1000, 1000, "APVP HvBattIDc1", v -> UiFormat.fixed(v, 1, " A"), evcc));
        out.add(scalarRow("Battery pack", "Capacity", r, VehicleBatteryReader.HV_BATT_CAP, 1, 1000, "APVP HvBattCap", v -> UiFormat.fixed(v, 1, " Ah"), evcc));
        out.add(scalarRow("Battery pack", "Highest cell", r, ApvpBatteryStream.CELL_U_MAX, 2, 5, "APVP CellUMax", v -> UiFormat.fixed(v * 1000, 0, " mV"), evcc));
        out.add(scalarRow("Battery pack", "Lowest cell", r, ApvpBatteryStream.CELL_U_MIN, 2, 5, "APVP CellUMin", v -> UiFormat.fixed(v * 1000, 0, " mV"), evcc));
        out.add(scalarRow("Battery pack", "Pack temp avg", r, VehicleBatteryReader.HV_TEMP_AVG_C, -40, 120, "APVP HvBattTAvg", v -> UiFormat.fixed(v, 1, " °C"), evcc));
        out.add(cellsRow(r, evcc));
        out.add(cellTempsRow(r, evcc));
        // BMS energy & health
        out.add(signalRow("Energy", "Energy left", CarSignals.Q.ENERGY_LEFT, CAN_ENERGY_LEFT, v -> UiFormat.fixed(v / 1000, 2, " kWh"), evcc));
        out.add(roomRow(bms, now, evcc));
        out.add(sohRow(bms, now, evcc));
        // Range
        out.add(rangeRow(r, evcc));
        out.add(signalRow("Range", "Range display mode", CarSignals.Q.RANGE_MODE, ApvpBatteryStream.RANGE_MODE,
                v -> v == 1 ? I18n.t("Rated") : v == 2 ? I18n.t("Dynamic") : UiFormat.MISSING, evcc));
        out.add(signalRow("Range", "Rated-condition range", CarSignals.Q.RANGE_RATED, ApvpBatteryStream.RATED_REMAIN, v -> UiFormat.fixed(v, 0, " km"), evcc));
        out.add(signalRow("Range", "Range at charge target", CarSignals.Q.FULL_RANGE, ApvpBatteryStream.FULL_RANGE, v -> UiFormat.fixed(v, 0, " km"), evcc));
        if (VehicleProfile.readsE245HybridTelemetry()) {
            out.add(scalarRow("Hybrid", "Combined range", r, VehicleBatteryReader.RANGE_KM, 0, 3000,
                    "VHAL RANGE_REMAINING", v -> UiFormat.fixed(v, 0, " km"), evcc));
            out.add(scalarRow("Hybrid", "Fuel range", r, VehicleBatteryReader.FUEL_RANGE_KM, 0, 2000,
                    "VHAL SENSOR_TYPE_ENDURANCE_MILEAGE_FUEL", v -> UiFormat.fixed(v, 0, " km"), evcc));
            out.add(scalarRow("Hybrid", "Fuel level", r, VehicleBatteryReader.FUEL_PERCENT, 0, 100,
                    "VHAL TYPE_FUEL_PERCENTAGE", v -> UiFormat.fixed(v, 0, " %"), evcc));
            out.add(scalarRow("Hybrid", "Engine speed", r, ApvpBatteryStream.DX11_ENGINE_RPM, 0, 10000,
                    "APVP EngNSafeEngN", v -> UiFormat.fixed(v, 0, " rpm"), evcc));
            out.add(scalarRow("Hybrid", "Traction motor voltage", r, ApvpBatteryStream.WHL_MOT_V, 0, 1000,
                    "APVP WhlMotSysUdc", v -> UiFormat.fixed(v, 1, " V"), evcc));
            out.add(scalarRow("Hybrid", "Traction motor current", r, ApvpBatteryStream.WHL_MOT_A, -1000, 1000,
                    "APVP WhlMotSysIdc", v -> UiFormat.fixed(v, 1, " A"), evcc));
            if (VehicleProfile.readsCapiHybridTelemetry())
                out.add(scalarRow("Hybrid", "Hybrid hold target SOC", r, CapiHybridSignals.HOLD_SOC, 0, 100,
                        "", v -> UiFormat.fixed(v, 0, " %"), evcc));
            if (VehicleProfile.hasApvpHybridFuelReadings())
                out.add(scalarRow("Hybrid", "Fuel volume", r, CapiHybridSignals.FUEL_LITERS, 0, 200,
                        "APVP FuLvlIndcdFuLvlValFromFuTbl", v -> UiFormat.fixed(v, 1, " L"), evcc));
        }
        // DC-DC, loads & charging
        if (VehicleProfile.usesLynk08Signals()) {
            out.add(scalarRow("Hybrid", "Combined range", r, Lynk08Vhal.KEY_COMBINED_RANGE, 0, 3000,
                    "VHAL RANGE_REMAINING", v -> UiFormat.fixed(v, 0, " km"), evcc));
            out.add(scalarRow("Hybrid", "Fuel range", r, Lynk08Vhal.FUEL_RANGE_ID, 0, 2000,
                    "VHAL SENSOR_TYPE_ENDURANCE_MILEAGE_FUEL", v -> UiFormat.fixed(v, 0, " km"), evcc));
            out.add(scalarRow("Hybrid", "Fuel level", r, Lynk08Vhal.FUEL_PERCENT_ID, 0, 100,
                    "VHAL TYPE_FUEL_PERCENTAGE", v -> UiFormat.fixed(v, 0, " %"), evcc));
            out.add(scalarRow("Hybrid", "Drive mode", r, Lynk08Vhal.DRIVE_MODE_ID, 0, 255,
                    "VHAL DRIVE_MODE_SELECT", v -> I18n.t(Lynk08Vhal.driveModeLabel(v)), evcc));
            out.add(scalarRow("Hybrid", "Battery usage mode", r, Lynk08Vhal.HYBRID_BATTERY_MODE_ID, 0, 10,
                    "VHAL HYBRID_FUNC_BATTERY_MODE", v -> I18n.t(Lynk08Vhal.hybridBatteryModeLabel(v)), evcc));
            out.add(scalarRow("Hybrid", "Energy regeneration", r, Lynk08Vhal.REGEN_LEVEL_ID, 0, 10,
                    "VHAL SETTING_FUNC_ENERGY_REGENERATION", v -> I18n.t(Lynk08Vhal.regenLevelLabel(v)), evcc));
            out.add(scalarRow("Trip & environment", "Car avg electric use", r, Lynk08Vhal.TRIP_AVG_ELC_ID, 0, 200,
                    "VHAL TYPE_AVG_ENERGY_CONSUMPTION", v -> UiFormat.fixed(v, 1, " kWh/100km"), evcc));
            out.add(scalarRow("Trip & environment", "Cabin temperature", r, Lynk08Vhal.CABIN_TEMP_ID, -50, 100,
                    "VHAL CABIN_TEMPERATURE", v -> UiFormat.fixed(v, 1, " °C"), evcc));
            out.add(scalarRow("Trip & environment", "Ambient temperature", r, Lynk08Vhal.AMBIENT_TEMP_ID, -50, 100,
                    "VHAL AMBIENT_TEMPERATURE", v -> UiFormat.fixed(v, 1, " °C"), evcc));
            out.add(scalarRow("Charging", "Charge state", r, Lynk08Vhal.CHARGE_STATE, 0, 31,
                    "VHAL CHARGE_FUNC_CHARGING_DISCHARGING_STATE", v -> I18n.t(Lynk08Vhal.chargeStateLabel(v)), evcc));
            out.add(scalarRow("Charging", "Charge connector", r, Lynk08Vhal.CONNECTOR_STATE, 0, 31,
                    "VHAL CHARGE_FUNC_CHARGING_PLUG_STATE", v -> I18n.t(Lynk08Vhal.connectorStateLabel(v)), evcc));
            out.add(scalarRow("Charging", "Charge target", r, Lynk08Vhal.CHARGE_TARGET_SOC, 1, 100,
                    "VHAL CHARGE_FUNC_CHARGING_SOC", v -> UiFormat.fixed(v, 0, " %"), evcc));
        }
        out.add(scalarRow("DC-DC and 12 V", "DC-DC", r, VehicleBatteryReader.DCDC_ACTIVE, 0, 255, "APVP DcDcActvd", v -> I18n.t(v != 0 ? "On" : "Off"), evcc));
        out.add(scalarRow("DC-DC and 12 V", "12 V voltage", r, VehicleBatteryReader.LV_BATTERY_V, 6, 20, "APVP VehBattUSysU", v -> UiFormat.fixed(v, 1, " V"), evcc));
        out.add(scalarRow("Loads", VehicleProfile.hasCombustionEngine() ? "Generator current" : "Motor current",
                r, VehicleBatteryReader.ISG_CURRENT_A, -1000, 1000, "APVP IsgIDc", v -> UiFormat.fixed(v, 1, " A"), evcc));
        boolean egyDistbn = VehicleProfile.usesEnergyDistributionThermalLoads();
        double thermalMax = VehicleBatteryReader.thermalMaxW();
        out.add(scalarRow("Loads", "Cabin climate", r, VehicleBatteryReader.cabinThermalKey(), 0, thermalMax,
                egyDistbn ? "APVP AcEgyDistbn" : "APVP HvCabinThermPwrCns", v -> UiFormat.fixed(v, 0, " W"), evcc));
        out.add(scalarRow("Loads", "Battery thermal", r, VehicleBatteryReader.batteryThermalKey(), 0, thermalMax,
                egyDistbn ? "APVP ThmEgyDistbn" : "APVP HvBattThermPwrCns", v -> UiFormat.fixed(v, 0, " W"), evcc));
        if (VehicleProfile.readsCapiHybridTelemetry()) {
            out.add(scalarRow("Loads", "Climate power signal", r, CapiHybridSignals.CLIMATE_POWER_W, 0, 2046,
                    "CAN ClimaPwrCns", v -> UiFormat.fixed(v, 0, " W"), evcc));
            out.add(scalarRow("Loads", "Battery climate power signal", r, CapiHybridSignals.BATTERY_CLIMATE_POWER_W, 0, 204600,
                    "CAN HvBattClimaPwr", v -> UiFormat.fixed(v, 0, " W"), evcc));
        }
        out.add(scalarRow("Charging", "DC charge power", r, VehicleBatteryReader.DC_CHARGE_KW, 0, 400, "APVP DCChaPwrAct", v -> UiFormat.fixed(v, 1, " kW"), evcc));
        out.add(scalarRow("Charging", "AC charger current", r, 308282950, 0, 200, "APVP OnBdChrgrIAct", v -> UiFormat.fixed(v, 1, " A"), evcc));
        out.add(scalarRow("Charging", "HV relay", r, 306185657, 0, 255, "APVP HvSysRlySts", v -> UiFormat.fixed(v, 0, ""), evcc));
        return out;
    }

    private interface Fmt { String format(double v); }

    private static PropertyRow signalRow(String group, String label, CarSignals.Q q, int diagKey, Fmt fmt, boolean evccMode) {
        CarSignals.Value v = CarSignals.get(q);
        if (!v.known()) {
            return unavailableRow(group, label, diagKey, evccMode);
        }
        boolean fromEvcc = v.source.startsWith("EVCC");
        Route route = fromEvcc ? Route.EVCC : (evccMode ? Route.FALLBACK : Route.NATIVE);
        return new PropertyRow(group, label, route, routeTag(route, fromEvcc ? evccSourcePrefix(v.source) : ""),
                v.source, fmt.format(v.v));
    }

    private static PropertyRow scalarRow(String group, String label, VehicleBatteryReader r, int key,
                                         double lo, double hi, String nativeLabel, Fmt fmt, boolean evccMode) {
        if (evccMode) {
            Reading ev = reading(key, lo, hi);
            if (ev != null) {
                return new PropertyRow(group, label, Route.EVCC, routeTag(Route.EVCC, ev.source),
                        ev.displaySource(), fmt.format(ev.value));
            }
        }
        if (r != null && VehicleProfile.usesLynk08Signals()) {
            CarSignals.Value nativeValue = r.dx11Reading(key, lo, hi, false);
            if (!nativeValue.known()) return unavailableRow(group, label, key, evccMode);
            Route route = evccMode ? Route.FALLBACK : Route.NATIVE;
            return new PropertyRow(group, label, route, routeTag(route, ""), nativeValue.source, fmt.format(nativeValue.v));
        }
        Double nat = r == null ? null : r.nativeScalar(key, lo, hi);
        if (nat != null) {
            Route route = evccMode ? Route.FALLBACK : Route.NATIVE;
            String nativeSource = r.nativeScalarSource(key, lo, hi);
            if (nativeSource.startsWith("CAN ")) nativeLabel = nativeSource;
            return new PropertyRow(group, label, route, routeTag(route, ""), nativeLabel, fmt.format(nat));
        }
        return unavailableRow(group, label, key, evccMode);
    }

    private static PropertyRow cellsRow(VehicleBatteryReader r, boolean evccMode) {
        int evccCount = evccMode && VehicleProfile.usesE245Protocols() ? CELLS.size() : 0;
        if (evccCount > 0) {
            return new PropertyRow("Battery pack", "Cell voltages", Route.EVCC, routeTag(Route.EVCC, cellSource),
                    "EVCC · " + cellSource + " PA_HvBattCellUIInfo_Res", evccCount + " / " + VehicleProfile.cellCount());
        }
        int natCount = r == null ? 0 : r.nativeCellCount();
        if (natCount > 0) {
            Route route = evccMode ? Route.FALLBACK : Route.NATIVE;
            return new PropertyRow("Battery pack", "Cell voltages", route, routeTag(route, ""),
                    "APVP PA_HvBattCellUIInfo_Res", natCount + " / " + VehicleProfile.cellCount());
        }
        return unavailableRow("Battery pack", "Cell voltages", ApvpBatteryStream.CELL_UI_ARRAY, evccMode);
    }

    private static PropertyRow cellTempsRow(VehicleBatteryReader r, boolean evccMode) {
        int evccCount = evccMode && VehicleProfile.usesE245Protocols() ? CELL_TEMPS.size() : 0;
        if (evccCount > 0) {
            return new PropertyRow("Battery pack", "Temperature sensors", Route.EVCC, routeTag(Route.EVCC, cellTempSource),
                    "EVCC · " + cellTempSource + " CellTemp", evccCount + " / " + VehicleProfile.sensorCount());
        }
        int natCount = r == null ? 0 : r.nativeCellTempCount();
        if (natCount > 0) {
            Route route = evccMode ? Route.FALLBACK : Route.NATIVE;
            return new PropertyRow("Battery pack", "Temperature sensors", route, routeTag(route, ""),
                    "APVP CellTemp", natCount + " / " + VehicleProfile.sensorCount());
        }
        return unavailableRow("Battery pack", "Temperature sensors", ApvpBatteryStream.CELL_TEMP_ARRAY, evccMode);
    }

    private static PropertyRow roomRow(PackEnergy.Reading bms, long now, boolean evccMode) {
        if (evccMode) {
            PackEnergy.Reading evBms = bmsEnergyReading(now);
            Reading ev = evBms != null ? reading(CAN_ROOM_WH, 0, 163_800) : reading(CAN_ROOM_WH, 1, 163_800);
            if (ev != null) {
                return new PropertyRow("Energy", "Room to full", Route.EVCC, routeTag(Route.EVCC, ev.source),
                        ev.displaySource(), UiFormat.fixed(ev.value / 1000, 2, " kWh"));
            }
        }
        if (bms != null && bms.fresh(now) && Double.isFinite(bms.roomWh)) {
            Route route = evccMode ? Route.FALLBACK : Route.NATIVE;
            return new PropertyRow("Energy", "Room to full", route, routeTag(route, ""),
                    "CAN 0x298 HvBattEgyAvlChrg1", UiFormat.fixed(bms.roomWh / 1000, 2, " kWh"));
        }
        return unavailableRow("Energy", "Room to full", CAN_ROOM_WH, evccMode);
    }

    private static PropertyRow sohRow(PackEnergy.Reading bms, long now, boolean evccMode) {
        if (evccMode) {
            Reading ev = reading(CAN_SOH_PCT, 0.1, 100);
            if (ev != null) {
                return new PropertyRow("Energy", "State of health", Route.EVCC, routeTag(Route.EVCC, ev.source),
                        ev.displaySource(), UiFormat.fixed(ev.value, 1, " %"));
            }
        }
        if (bms != null && bms.fresh(now) && Double.isFinite(bms.sohPct)) {
            Route route = evccMode ? Route.FALLBACK : Route.NATIVE;
            return new PropertyRow("Energy", "State of health", route, routeTag(route, ""),
                    "CAN 0x293 HvBattEgyCdn", UiFormat.fixed(bms.sohPct, 1, " %"));
        }
        return unavailableRow("Energy", "State of health", CAN_SOH_PCT, evccMode);
    }

    private static PropertyRow rangeRow(VehicleBatteryReader r, boolean evccMode) {
        // On these hybrids RANGE_REMAINING includes fuel; use the same electric range as the battery snapshot.
        boolean combined = VehicleProfile.rangeRemainingIsCombined();
        int key = combined ? VehicleBatteryReader.EV_RANGE_KM : VehicleBatteryReader.RANGE_KM;
        String label = combined ? "Electric range" : "Car range";
        if (evccMode) {
            Reading ev = reading(key, 0, 1500);
            if (ev != null) {
                return new PropertyRow("Range", label, Route.EVCC, routeTag(Route.EVCC, ev.source),
                        ev.displaySource(), UiFormat.fixed(ev.value, 0, " km"));
            }
        }
        Double nat = r == null ? null : r.nativeRangeKm();
        if (nat != null) {
            Route route = evccMode ? Route.FALLBACK : Route.NATIVE;
            return new PropertyRow("Range", label, route, routeTag(route, ""),
                    r.nativeRangeSource(), UiFormat.fixed(nat, 0, " km"));
        }
        return unavailableRow("Range", label, key, evccMode);
    }

    private static PropertyRow unavailableRow(String group, String label, int diagKey, boolean evccMode) {
        String note = I18n.t("not available");
        if (evccMode) {
            PropDiag d = DIAG_BY_KEY.get(diagKey);
            if (state != State.CONNECTED) {
                String st = I18n.t(stateLabel(state));
                note = st.startsWith("EVCC") ? st : "EVCC: " + st;
            } else if (d != null && !d.status.isEmpty() && !Status.AVAILABLE.equals(d.status) && !Status.OK.equals(d.status)) {
                note = "EVCC: " + d.status;
            }
        }
        return new PropertyRow(group, label, Route.UNAVAILABLE, routeTag(Route.UNAVAILABLE, ""), note, UiFormat.MISSING);
    }

    private static String routeTag(Route route, String evccSrc) {
        switch (route) {
            case EVCC: return evccSrc == null || evccSrc.isEmpty() ? "EVCC" : "EVCC · " + evccSrc;
            case FALLBACK: return I18n.t("Fallback · Built-in");
            case NATIVE: return I18n.t("Built-in");
            default: return I18n.t("Unavailable");
        }
    }

    private static String evccSourcePrefix(String display) {
        // "EVCC · APVP HvBattSoc" -> "APVP"
        int dot = display.indexOf('·');
        if (dot < 0) return "";
        String rest = display.substring(dot + 1).trim();
        int sp = rest.indexOf(' ');
        return sp > 0 ? rest.substring(0, sp) : rest;
    }

    private static String gearText(int g) {
        return g == 4 ? "P" : g == 2 ? "R" : g == 1 ? "N" : g == 8 ? "D" : String.valueOf(g);
    }

    // ---- Test hooks (pure JVM unit tests without Android Context) ----

    static void resetForTest() {
        synchronized (LOCK) {
            cancelTask(retryTask); retryTask = null;
            cancelTask(bindTimeoutTask); bindTimeoutTask = null;
            cancelTask(pollTask); pollTask = null;
            started = false;
            successfulConnections = 0;
            mode = Mode.NATIVE;
            configureCanOdometer("", "km");
            state = State.DISABLED;
            detail = "";
            apiInfo = null;
            sessionInfo = null;
            readPollFallback = false;
            acceptedSubscriptions = 0;
            failedSubscriptions = 0;
            lastSequence = 0;
            clearDataCaches();
        }
    }

    static long epochForTest() { synchronized (LOCK) { return epoch; } }

    static void setModeForTest(Mode m, State s) {
        synchronized (LOCK) {
            mode = m;
            state = s;
        }
    }
}
