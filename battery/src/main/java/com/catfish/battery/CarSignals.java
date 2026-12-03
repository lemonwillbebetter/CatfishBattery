package com.catfish.battery;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.function.DoubleSupplier;

/**
 * Where each vehicle quantity comes from, in one place: every quantity lists its sources in order of trust (the BMS's
 * own CAN frames, then APVP, then VHAL), each with its unit conversion, and the first source with a value wins. A car
 * that lacks a source simply falls through to the next; another model is supported by adding its sources here, not by
 * touching the pages. Values are SI-ish app units: Wh, km, km/h. NaN = unavailable (never a made-up number).
 *
 * Units checked on the Galaxy E5 (EVCC fleet log while driving, 2026-12-01): PERF_VEHICLE_SPEED is m/s although the
 * table calls it km/h (20.66 against 78 km/h on the cluster; PERF_VEHICLE_SPEED_DISPLAY 21.39 m/s = 77 km/h), so it is
 * x 3.6. PERF_ODOMETER is km in 1 km steps; CAN TotDstTrvld / BkpOfDstTrvldHiResl carry it in 0.1 km. GEAR_SELECTION / CURRENT_GEAR use the VehicleGear values (Park = 4, D = 8).
 *
 * The gear (owner's car and EVCC fleet logs, 2026-12-01): the Galaxy E5 never writes GEAR_SELECTION. car_service gives
 * it timestamp 0 and value 4 (Park), and all 129 E245 fleet snapshots hold 4, the 19 taken at up to 113 km/h too, while
 * CURRENT_GEAR reads 8 (D) when moving and 4 when parked, its timestamp following each shift. 1.9.0 read EVCC's
 * GEAR_SELECTION first, so the car looked parked at every stop and the Energy page cut each drive at every red light.
 * CURRENT_GEAR now comes first everywhere, and a gear that says Park while the car moves is not believed (see gear()).
 */
final class CarSignals {
    enum Q {
        SOC_BMS("BMS SOC", "%"), SOC_DISPLAY("Displayed SOC", "%"),
        ENERGY_LEFT("Energy left", "Wh"), USABLE("Usable energy", "Wh"), GEAR("Gear", ""),
        SPEED("Speed", "km/h"), ODOMETER("Odometer", "km"), RANGE_RATED("Rated-condition range", "km"),
        RANGE_MODE("Range display mode", ""), FULL_RANGE("Full-charge range", "km");

        final String label, unit;

        Q(String label, String unit) { this.label = label; this.unit = unit; }
    }

    static final class Source {
        final String name;
        final DoubleSupplier read;

        Source(String name, DoubleSupplier read) { this.name = name; this.read = read; }
    }

    static final class Value {
        static final Value NONE = new Value(Double.NaN, "");
        final double v;
        final String source;

        Value(double v, String source) { this.v = v; this.source = source; }

        boolean known() { return Double.isFinite(v); }
    }

    static final int GEAR_SELECTION = 0x11400400, CURRENT_GEAR = 0x11400401, GEAR_PARK = 4;
    static final int PERF_ODOMETER = 0x11600204, PERF_VEHICLE_SPEED = 0x11600207, EV_BATTERY_LEVEL = 0x11600309;
    static final int TYPE_CHARGING_ENDURANCE_MILEAGE = 0x2160730F; // E245 vendor: the full-charge range, as TarSoc1

    private static final Map<Q, List<Source>> CHAIN = new EnumMap<>(Q.class);
    /** CURRENT_GEAR and GEAR_SELECTION through CarPropertyManager, set by BatteryDataHub (needs a Context). */
    static volatile java.util.function.Supplier<Integer> carCurrentGear, carGear;
    /** Above this the car is moving: a Park gear reading then is a dead or stale value. */
    static final double MOVING_KMH = 2;

    static final int TYPE_EV_BATTERY_PERCENTAGE = 0x2160730E, DISP_HV_BATT_LVL = 0x21608057;

    static {
        put(Q.SOC_BMS, new Source("APVP HvBattSoc", () -> apvp(VehicleBatteryReader.SOC_APVP, 0, 100)));
        // the cluster's SOC: the BMS SOC inside the BMS's window (one decimal), else the car's whole-number figure
        put(Q.SOC_DISPLAY,
                new Source("HvBattSoc in the BMS window (CAN 0x293)", () -> VehicleProfile.displaySoc(value(Q.SOC_BMS))),
                new Source("APVP DispHvBattLvlOfChrg", () -> VehicleProfile.readsCapiHybridTelemetry()
                        ? apvp(ApvpBatteryStream.DX11_DISPLAY_SOC, 0, 100) : Double.NaN),
                new Source("VHAL TYPE_EV_BATTERY_PERCENTAGE", () -> vhalFloat(TYPE_EV_BATTERY_PERCENTAGE, 1)),
                new Source("VHAL DispHvBattLvlOfChrg", () -> vhalFloat(DISP_HV_BATT_LVL, 1)));
        put(Q.ENERGY_LEFT,
                new Source("CAN 0x286 HvBattEgyAvlDcha1", () -> {
                    PackEnergy.Reading r = PackEnergy.latest();
                    return r != null && r.fresh(System.currentTimeMillis()) ? r.leftWh : Double.NaN;
                }),
                // the Galaxy E5 keeps it at 0: a zero with charge in the pack means "not reported"
                new Source("VHAL EV_BATTERY_LEVEL", () -> VehicleProfile.batteryLevelIsUnreported()
                        ? Double.NaN : positive(vhalFloat(EV_BATTERY_LEVEL, 1))));
        put(Q.USABLE,
                new Source("CAN 0x286 + 0x298", () -> {
                    PackEnergy.Reading r = PackEnergy.latest();
                    return r != null && r.fresh(System.currentTimeMillis()) ? r.usableWh() : Double.NaN;
                }),
                new Source("CAN, last seen", () -> positive(VehicleProfile.usableWh())));
        // CURRENT_GEAR first: the Galaxy E5's GEAR_SELECTION is a dead 4 (Park); see the class comment
        put(Q.GEAR,
                new Source("CarPropertyManager CURRENT_GEAR", () -> carInt(carCurrentGear)),
                new Source("VHAL CURRENT_GEAR", () -> vhalInt(CURRENT_GEAR)),
                new Source("CarPropertyManager GEAR_SELECTION", () -> carInt(carGear)),
                new Source("VHAL GEAR_SELECTION", () -> vhalInt(GEAR_SELECTION)));
        put(Q.SPEED,
                new Source("VHAL PERF_VEHICLE_SPEED (m/s)", () -> Math.abs(vhalFloat(PERF_VEHICLE_SPEED, 3.6))),
                new Source("APVP VehSpdLgtA (m/s)", () -> Math.abs(apvp(ApvpBatteryStream.SPEED_MS, -100, 100) * 3.6)));
        // 0.1 km first (owner, 2026-12-01: a 3-5 km trip measured in whole km was off by up to a third); the car's 1 km
        // values (VHAL, CAN 0x160) only when the CAN frames carrying it are not forwarded in this car state
        put(Q.ODOMETER,
                new Source("CAN TotDstTrvld / BkpOfDstTrvldHiResl (0.1 km)", () -> PackEnergy.odometerHiResKm(System.currentTimeMillis())),
                new Source("VHAL PERF_ODOMETER", () -> Math.floor(vhalFloat(PERF_ODOMETER, 1))),
                new Source("CAN 0x160 BkpOfDstTrvld", () -> PackEnergy.odometerKm(System.currentTimeMillis())));
        put(Q.RANGE_RATED, new Source("APVP DstEstimdToEmptyForDrvgElecPred", () -> givenRange(apvp(ApvpBatteryStream.RATED_REMAIN, 0, 2000))));
        put(Q.RANGE_MODE, new Source("APVP ShowTypOfDTESet", () -> apvp(ApvpBatteryStream.RANGE_MODE, 1, 2)));
        put(Q.FULL_RANGE,
                new Source("APVP DstEstimdToEmptyForTarSoc1", () -> apvp(ApvpBatteryStream.FULL_RANGE, 1, 2000)),
                new Source("VHAL TYPE_CHARGING_ENDURANCE_MILEAGE", () -> positive(vhalFloat(TYPE_CHARGING_ENDURANCE_MILEAGE, 1))));
    }

    private CarSignals() { }

    private static void put(Q q, Source... sources) { CHAIN.put(q, Collections.unmodifiableList(Arrays.asList(sources))); }

    /** The first source with a value, or NONE. In EVCC Open API mode, tries EVCC first and falls back per property. */
    static Value get(Q q) {
        if (VehicleProfile.usesBoschSignals()) return bosch(q);
        if (VehicleProfile.usesLynk08Signals()) return lynk08(q);
        if (VehicleProfile.usesE22hCapiSignals()) return e22h(q);
        if (!VehicleProfile.usesE245Protocols()) return Value.NONE;
        if (q == Q.GEAR) return gear();
        if (EvccApiChannel.useEvcc()) {
            Value evcc = fromEvcc(q);
            if (evcc.known()) return evcc;
        }
        // Native CAN is independent of EVCC. Resolve its own identities and units; never feed E245 raw positions.
        Value nativeCan = nativeCan(q);
        if (VehicleProfile.readsCapiHybridTelemetry() && nativeCan.known()) return nativeCan;
        for (Source s : sources(q)) {
            double v;
            try { v = s.read.getAsDouble(); } catch (RuntimeException e) { v = Double.NaN; }
            if (Double.isFinite(v)) return new Value(v, s.name);
        }
        return nativeCan;
    }

    private static Value bosch(Q q) {
        int key;
        switch (q) {
            case SOC_DISPLAY: key = TYPE_EV_BATTERY_PERCENTAGE; break;
            case SOC_BMS: key = VehicleBatteryReader.SOC_APVP; break;
            case GEAR: key = CURRENT_GEAR; break;
            case SPEED: key = PERF_VEHICLE_SPEED; break;
            case ODOMETER: key = PERF_ODOMETER; break;
            default: return Value.NONE;
        }
        EvccApiChannel.Reading value = EvccApiChannel.reading(key, -1e9, 1e9);
        if (value == null) return Value.NONE;
        double number = q == Q.SPEED ? Math.abs(kmh(value.value)) : value.value;
        if (q == Q.GEAR && !plausibleGear(number, value(Q.SPEED))) return Value.NONE;
        return new Value(number, value.displaySource());
    }

    private static Value nativeCan(Q q) {
        if (!VehicleProfile.hasNativeCanStream()) return Value.NONE;
        if (VehicleProfile.usesE245CanLayout() && q == Q.ENERGY_LEFT) return Value.NONE; // keep paired BMS window guard
        int key;
        switch (q) {
            case SOC_BMS: key = VehicleBatteryReader.SOC_APVP; break;
            case SOC_DISPLAY: key = TYPE_EV_BATTERY_PERCENTAGE; break;
            case GEAR: key = CURRENT_GEAR; break;
            case SPEED: key = ApvpBatteryStream.SPEED_MS; break;
            case ODOMETER: key = EvccApiChannel.CAN_ODOMETER_HIRES; break;
            case ENERGY_LEFT: key = EvccApiChannel.CAN_ENERGY_LEFT; break;
            case RANGE_MODE: key = ApvpBatteryStream.RANGE_MODE; break;
            case FULL_RANGE: key = ApvpBatteryStream.FULL_RANGE; break;
            case RANGE_RATED: key = ApvpBatteryStream.RATED_REMAIN; break;
            default: return Value.NONE;
        }
        NativeCanSignals.Reading r = NativeCanFallback.reading(key, -1e9, 1e9);
        if (r == null && q == Q.ODOMETER) r = NativeCanFallback.reading(EvccApiChannel.CAN_ODOMETER, 0, 2_000_000);
        if (r == null) return Value.NONE;
        double v = q == Q.SPEED ? Math.abs(kmh(r.value)) : q == Q.RANGE_RATED ? givenRange(r.value) : r.value;
        return Double.isFinite(v) ? new Value(v, r.source) : Value.NONE;
    }

    private static Value lynk08(Q q) {
        switch (q) {
            case SOC_DISPLAY:
                return lynk08Value(TYPE_EV_BATTERY_PERCENTAGE, 0, 100);
            case GEAR: {
                Value gear = lynk08Value(CURRENT_GEAR, 1, 8);
                return Lynk08Vhal.Signal.GEAR.valid(gear.v) && plausibleGear(gear.v, value(Q.SPEED)) ? gear : Value.NONE;
            }
            case SPEED: {
                Value speed = lynk08Value(PERF_VEHICLE_SPEED, -100, 100);
                if (speed.known()) return new Value(Math.abs(kmh(speed.v)), speed.source);
                speed = lynk08Value(ApvpBatteryStream.SPEED_MS, -100, 100);
                return speed.known() ? new Value(Math.abs(kmh(speed.v)), speed.source) : Value.NONE;
            }
            case ODOMETER: {
                // Prefer EVCC CAN 0.1 km when active; else VHAL PERF_ODOMETER (1 km) with the tenth from the speed
                // integrated since the counter's last step (OdometerRefiner).
                Value can = evccValue(EvccApiChannel.reading(EvccApiChannel.CAN_ODOMETER, 0, 2_000_000), 1, false);
                if (can.known()) return can;
                Value vhal = wholeKmOdometer();
                if (!vhal.known() || !VehicleProfile.refinesOdometerBySpeed() || !OdometerRefiner.SHARED.anchored()) return vhal;
                return new Value(OdometerRefiner.SHARED.refined(vhal.v), vhal.source + " + " + SPEED_INTEGRATED);
            }
            case RANGE_MODE:
                return lynk08Value(ApvpBatteryStream.RANGE_MODE, 1, 2);
            case RANGE_RATED: {
                Value mode = lynk08Value(ApvpBatteryStream.RANGE_MODE, 1, 2);
                if (!mode.known() || mode.v != VehicleProfile.RANGE_RATED) return Value.NONE;
                return lynk08Value(VehicleBatteryReader.RANGE_KM, 0, 1500);
            }
            default:
                // DX11 reports combined fuel + electric RANGE_REMAINING and a placeholder EV_BATTERY_LEVEL.
                return Value.NONE;
        }
    }

    /**
     * E22H (Geome Xingyuan, Android 9 ECARX E02) over EVCC Open API CAPI:
     * - PERF_ODOMETER (0x287000a3) is native 0.1 km (no flooring needed).
     * - PERF_VEHICLE_SPEED (0x28700240) is already km/h (CarService sentinel 0xB3FA = 8191 * 0.05625 * 100 / 100.0).
     * - RANGE_REMAINING follows INFO_ID_MMI_ODOMETERREQ (0 = rated, 1 = dynamic).
     */
    private static Value e22h(Q q) {
        if (!EvccApiChannel.useEvcc()) return Value.NONE;
        switch (q) {
            case SOC_DISPLAY:
                return evccValue(EvccApiChannel.reading(TYPE_EV_BATTERY_PERCENTAGE, 0, 100), 1, false);
            case GEAR: {
                Value gear = evccValue(EvccApiChannel.reading(CURRENT_GEAR, 1, 8), 1, false);
                return gear.known() && plausibleGear(gear.v, value(Q.SPEED)) ? gear : Value.NONE;
            }
            case SPEED:
                return evccValue(EvccApiChannel.reading(PERF_VEHICLE_SPEED, 0, 300), 1, false);
            case ODOMETER:
                return evccValue(EvccApiChannel.reading(PERF_ODOMETER, 0, 2_000_000), 1, false);
            case RANGE_MODE:
                return evccValue(EvccApiChannel.reading(ApvpBatteryStream.RANGE_MODE, 1, 2), 1, false);
            case RANGE_RATED: {
                Value mode = evccValue(EvccApiChannel.reading(ApvpBatteryStream.RANGE_MODE, 1, 2), 1, false);
                if (!mode.known() || mode.v != VehicleProfile.RANGE_RATED) return Value.NONE;
                return evccValue(EvccApiChannel.reading(VehicleBatteryReader.RANGE_KM, 0, 1500), 1, false);
            }
            default:
                return Value.NONE;
        }
    }

    /** Source note of a whole-km odometer refined by the integrated speed. */
    static final String SPEED_INTEGRATED = "∫ PERF_VEHICLE_SPEED";

    /**
     * The DX11's whole-km odometer (VHAL PERF_ODOMETER, floored), NONE when a CAN 0.1 km value is available or on other
     * cars: what OdometerRefiner refines.
     */
    static Value wholeKmOdometer() {
        if (!VehicleProfile.usesLynk08Signals()) return Value.NONE;
        if (evccValue(EvccApiChannel.reading(EvccApiChannel.CAN_ODOMETER, 0, 2_000_000), 1, false).known()) return Value.NONE;
        Value vhal = lynk08Value(PERF_ODOMETER, 0, 2_000_000);
        return vhal.known() ? new Value(Math.floor(vhal.v), vhal.source) : Value.NONE;
    }

    private static Value lynk08Value(int key, double low, double high) {
        if (EvccApiChannel.useEvcc()) {
            EvccApiChannel.Reading r = EvccApiChannel.reading(key, low, high);
            if (r != null) return new Value(r.value, r.displaySource());
        }
        VehicleBatteryReader reader = BatteryDataHub.reader();
        return reader == null ? Value.NONE : reader.dx11Reading(key, low, high, false);
    }

    /** EVCC Open API reading for {@code q}, or NONE (caller immediately falls back to built-in sources). */
    private static Value fromEvcc(Q q) {
        switch (q) {
            case SOC_BMS:
                return evccValue(EvccApiChannel.reading(VehicleBatteryReader.SOC_APVP, 0, 100), 1, false);
            case SOC_DISPLAY: {
                EvccApiChannel.Reading bmsSoc = EvccApiChannel.reading(VehicleBatteryReader.SOC_APVP, 0, 100);
                if (bmsSoc != null) {
                    double mapped = VehicleProfile.displaySoc(bmsSoc.value);
                    if (Double.isFinite(mapped)) return new Value(mapped, bmsSoc.displaySource()
                            + (VehicleProfile.bmsSocIsDisplayedSoc() ? "" : " (BMS window)"));
                }
                Value pct = evccValue(EvccApiChannel.reading(TYPE_EV_BATTERY_PERCENTAGE, 0, 100), 1, false);
                if (pct.known()) return pct;
                return evccValue(EvccApiChannel.reading(DISP_HV_BATT_LVL, 0, 100), 1, false);
            }
            case ENERGY_LEFT: {
                PackEnergy.Reading bms = EvccApiChannel.bmsEnergyReading(System.currentTimeMillis());
                if (bms != null) {
                    EvccApiChannel.Reading left = EvccApiChannel.reading(EvccApiChannel.CAN_ENERGY_LEFT, 0, 163_800);
                    return new Value(bms.leftWh, left == null ? "EVCC" : left.displaySource());
                }
                // Ignore a bare 0 when room-to-full is absent (E245 APVP reports HvBattEgyAvlDcha1 = 0).
                Value can = evccValue(EvccApiChannel.reading(EvccApiChannel.CAN_ENERGY_LEFT, 1, 163_800), 1, false);
                if (can.known()) return can;
                if (VehicleProfile.batteryLevelIsUnreported()) return Value.NONE;
                return evccValue(EvccApiChannel.reading(EV_BATTERY_LEVEL, 0.001, 200_000), 1, false);
            }
            case USABLE: {
                PackEnergy.Reading bms = EvccApiChannel.bmsEnergyReading(System.currentTimeMillis());
                if (bms != null) {
                    EvccApiChannel.Reading left = EvccApiChannel.reading(EvccApiChannel.CAN_ENERGY_LEFT, 0, 163_800);
                    String src = left == null ? "EVCC" : "EVCC · " + left.source + " HvBattEgyAvlDcha1 + Chrg1";
                    return new Value(bms.usableWh(), src);
                }
                return Value.NONE;
            }
            case SPEED: {
                EvccApiChannel.Reading s = EvccApiChannel.reading(PERF_VEHICLE_SPEED, -100, 100);
                if (s != null) return new Value(Math.abs(s.value * 3.6), s.displaySource());
                s = EvccApiChannel.reading(ApvpBatteryStream.SPEED_MS, -100, 100);
                return s != null ? new Value(Math.abs(s.value * 3.6), s.displaySource()) : Value.NONE;
            }
            case ODOMETER: {
                EvccApiChannel.Reading hi = EvccApiChannel.reading(EvccApiChannel.CAN_ODOMETER_HIRES, 1, 2_000_000);
                if (hi != null) return new Value(Math.floor(hi.value * 10 + 1e-6) / 10, hi.displaySource());
                // EVCC's own CAN source off: the app's canspi 0.1 km before EVCC's whole-km values (1.9.2's intent)
                double own = PackEnergy.odometerHiResKm(System.currentTimeMillis());
                if (Double.isFinite(own)) return new Value(own, "CAN TotDstTrvld / BkpOfDstTrvldHiResl (0.1 km)");
                EvccApiChannel.Reading o = EvccApiChannel.reading(PERF_ODOMETER, 0, 2_000_000);
                if (o != null) return new Value(Math.floor(o.value), o.displaySource());
                o = EvccApiChannel.reading(EvccApiChannel.CAN_ODOMETER, 1, 2_000_000);
                return o != null ? new Value(Math.floor(o.value), o.displaySource()) : Value.NONE;
            }
            case RANGE_RATED: {
                Value r = evccValue(EvccApiChannel.reading(ApvpBatteryStream.RATED_REMAIN, 0, 2000), 1, false);
                return r.known() && Double.isFinite(givenRange(r.v)) ? r : Value.NONE;
            }
            case RANGE_MODE:
                return evccValue(EvccApiChannel.reading(ApvpBatteryStream.RANGE_MODE, 1, 2), 1, false);
            case FULL_RANGE: {
                Value r = evccValue(EvccApiChannel.reading(ApvpBatteryStream.FULL_RANGE, 1, 2000), 1, false);
                return r.known() ? r : evccValue(EvccApiChannel.reading(TYPE_CHARGING_ENDURANCE_MILEAGE, 1, 2000), 1, false);
            }
            default:
                return Value.NONE;
        }
    }

    /** A range the car gives: NaN for the 0 a car sends whatever the charge (VehicleProfile.zeroRangeIsUnreported). */
    static double givenRange(double km) {
        return km <= 0 && VehicleProfile.zeroRangeIsUnreported() ? Double.NaN : km;
    }

    private static Value evccValue(EvccApiChannel.Reading r, double scale, boolean floor) {
        if (r == null || !Double.isFinite(r.value)) return Value.NONE;
        double v = r.value * scale;
        return new Value(floor ? Math.floor(v) : v, r.displaySource());
    }

    static double value(Q q) { return get(q).v; }

    /**
     * The gear: EVCC's CURRENT_GEAR then GEAR_SELECTION (in EVCC mode), then the built-in sources, CURRENT_GEAR first.
     * A source that says Park while the speed is above MOVING_KMH is skipped: that is a dead or stale value (the
     * Galaxy E5's GEAR_SELECTION), and believing it cut every drive at the first stop.
     */
    private static Value gear() {
        double speed = value(Q.SPEED);
        if (EvccApiChannel.useEvcc()) {
            for (int id : new int[] { CURRENT_GEAR, GEAR_SELECTION }) {
                Value v = evccValue(EvccApiChannel.reading(id, 0, 1024), 1, false);
                if (v.known() && plausibleGear(v.v, speed)) return v;
            }
        }
        for (Source s : sources(Q.GEAR)) {
            double v;
            try { v = s.read.getAsDouble(); } catch (RuntimeException e) { v = Double.NaN; }
            if (Double.isFinite(v) && plausibleGear(v, speed)) return new Value(v, s.name);
        }
        Value can = nativeCan(Q.GEAR);
        if (can.known() && plausibleGear(can.v, speed)) return can;
        return Value.NONE;
    }

    /** False for Park while the car moves faster than MOVING_KMH; an unknown speed does not rule a gear out. */
    static boolean plausibleGear(double gear, double speedKmh) {
        return !(parked(gear) && speedKmh > MOVING_KMH);
    }

    private static double carInt(java.util.function.Supplier<Integer> read) {
        Integer v = read == null ? null : read.get();
        return v == null ? Double.NaN : v;
    }

    static List<Source> sources(Q q) {
        List<Source> list = CHAIN.get(q);
        return list == null ? new ArrayList<>() : list;
    }

    /** Parked: the gear says Park; unknown gear is not parked (callers treat it as "unknown"). */
    static boolean parked(double gear) { return gear == GEAR_PARK; }

    /** m/s from VHAL to km/h. */
    static double kmh(double metresPerSecond) { return metresPerSecond * 3.6; }

    private static double positive(double v) { return v > 0 ? v : Double.NaN; }

    private static double vhalFloat(int id, double scale) {
        if (VehicleProfile.readsCapiHybridTelemetry()) return Double.NaN;
        Float f = VhalStream.floats().get(id);
        return f == null || !Float.isFinite(f) ? Double.NaN : f * scale;
    }

    private static double vhalInt(int id) {
        if (VehicleProfile.readsCapiHybridTelemetry()) return Double.NaN;
        Integer i = VhalStream.ints().get(id);
        return i == null ? Double.NaN : i;
    }

    private static double apvp(int key, double lo, double hi) {
        VehicleBatteryReader r = BatteryDataHub.reader();
        Double v = r == null ? null : r.apvpValue(key, lo, hi);
        return v == null ? Double.NaN : v;
    }

    /** {"SOC_BMS":{"v":60.85,"src":"APVP HvBattSoc"}, …}: every quantity's value (null when none) and its source. */
    static String valuesJson() {
        StringBuilder b = new StringBuilder("{");
        for (Q q : Q.values()) {
            Value v = get(q);
            if (b.length() > 1) b.append(',');
            b.append('"').append(q.name()).append("\":{\"v\":").append(v.known() ? String.valueOf(Math.round(v.v * 100) / 100d) : "null")
                    .append(",\"src\":\"").append(v.source).append("\"}");
        }
        return b.append('}').toString();
    }

    /** {"ENERGY_LEFT":"CAN 0x286 …", …}: which source each quantity uses right now ("" when none), for Settings. */
    static String sourcesJson() {
        StringBuilder b = new StringBuilder("{");
        for (Q q : Q.values()) {
            if (b.length() > 1) b.append(',');
            b.append('"').append(q.name()).append("\":\"").append(get(q).source).append('"');
        }
        return b.append('}').toString();
    }
}
