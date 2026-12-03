package com.catfish.battery;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/** Read-only G733/G636 semantic bindings; raw cluster encodings are converted only here. */
final class BoschBatterySignals {
    static final int CONNECTOR_STATE = 0x7F020001, CHARGE_STATE = 0x7F020002;
    static final int CHARGING_WORK_V = 0x7F020003, CHARGING_WORK_A = 0x7F020004;
    static final double PACK_VOLTAGE_MAX = 511, PACK_CURRENT_LIMIT = 1000;
    static final class Signal {
        final int key;
        final String source, name;
        final int area;
        final double low, high;
        final boolean whole;

        Signal(int key, String source, String name, double low, double high, boolean whole) {
            this.key = key; this.source = source; this.name = name; this.area = 0;
            this.low = low; this.high = high; this.whole = whole;
        }

        double canonical(double raw) {
            // OEM getters may report Float.MIN_VALUE when no measurement exists. Keep real zero,
            // but never round a subnormal/sentinel into a plausible zero on the dashboard.
            if (!Double.isFinite(raw) || (raw != 0 && Math.abs(raw) < 1e-30)) return Double.NaN;
            if (key == CarSignals.CURRENT_GEAR) return gear(raw);
            if (key == CONNECTOR_STATE) return connector(raw);
            if (key == CHARGE_STATE) return chargeState(raw);
            if (key == VehicleBatteryReader.BATT_VOLTAGE_V) return packVoltage(raw);
            if (key == VehicleBatteryReader.BATT_CURRENT_A) return packCurrent(raw);
            return Double.isFinite(raw) && raw >= low && raw <= high && (!whole || raw == Math.rint(raw))
                    ? raw : Double.NaN;
        }

        boolean rawElectrical() {
            return key == VehicleBatteryReader.BATT_VOLTAGE_V || key == VehicleBatteryReader.BATT_CURRENT_A;
        }

        String conversion() {
            if (key == VehicleBatteryReader.BATT_VOLTAGE_V) return "× 0.25 V";
            if (key == VehicleBatteryReader.BATT_CURRENT_A) return "× 0.1 − 1638 A";
            return "";
        }
    }

    // This is the current displayed energy SOC, distinct from HYBRID_FUNC_BATTERY_SOC (hold target).
    // QNX's 11/15-bit unsigned raw fields agree with the shared DBC and this car's OEM SDK formula.
    // G636 shares the binding, but still needs vehicle acceptance. Neither PA defaults nor AIDL Sig aliases
    // are fallback measurements; current direction and reserved-code meanings are not inferred from this formula.
    static final List<Signal> SIGNALS = Collections.unmodifiableList(Arrays.asList(
            new Signal(CarSignals.TYPE_EV_BATTERY_PERCENTAGE, EvccApiProtocol.Source.ADAPT_API,
                    "SETTING_FUNC_HV_BATT_EGY_SOC", 0, 100, true),
            new Signal(CarSignals.CURRENT_GEAR, EvccApiProtocol.Source.ADAPT_API,
                    "SENSOR_TYPE_GEAR", 1, 8, true),
            new Signal(CarSignals.PERF_VEHICLE_SPEED, EvccApiProtocol.Source.ADAPT_API,
                    "SENSOR_TYPE_CAR_SPEED", -100, 100, false),
            new Signal(CONNECTOR_STATE, EvccApiProtocol.Source.ADAPT_API,
                    "CHARGE_FUNC_CHARGING_PLUG_STATE", 0, 4, true),
            new Signal(CHARGE_STATE, EvccApiProtocol.Source.ADAPT_API,
                    "CHARGE_FUNC_HV_BATT_CHRG", 1, 9, true),
            new Signal(CarSignals.PERF_ODOMETER, EvccApiProtocol.Source.ADAPT_API,
                    "SENSOR_TYPE_ODOMETER", 0, 2_000_000, false),
            new Signal(VehicleBatteryReader.EV_RANGE_KM, EvccApiProtocol.Source.ADAPT_API,
                    "SENSOR_TYPE_ENDURANCE_MILEAGE_EV", 0, 1500, false),
            new Signal(VehicleBatteryReader.FUEL_RANGE_KM, EvccApiProtocol.Source.ADAPT_API,
                    "SENSOR_TYPE_ENDURANCE_MILEAGE_FUEL", 0, 2000, false),
            new Signal(VehicleBatteryReader.BATT_VOLTAGE_V, EvccApiProtocol.Source.CAPI,
                    "CLUSTER_CHARGE_HVBATTUDC", 0, PACK_VOLTAGE_MAX, true),
            new Signal(VehicleBatteryReader.BATT_CURRENT_A, EvccApiProtocol.Source.CAPI,
                    "CLUSTER_CHARGE_HVBATTIDC1", -PACK_CURRENT_LIMIT, PACK_CURRENT_LIMIT, true),
            new Signal(CHARGING_WORK_V, EvccApiProtocol.Source.ADAPT_API,
                    "CHARGE_FUNC_CHARGING_WORK_VOLTAGE", 50, 1000, false),
            new Signal(CHARGING_WORK_A, EvccApiProtocol.Source.ADAPT_API,
                    "CHARGE_FUNC_CHARGING_WORK_CURRENT", -1000, 1000, false)
    ));

    static double packVoltage(double raw) {
        // Shared DBC maximum is 511 V. Values above it are rejected conservatively; their OEM meaning is unknown.
        if (!rawInteger(raw, 0x7ff)) return Double.NaN;
        double value = raw * .25;
        return value <= PACK_VOLTAGE_MAX ? value : Double.NaN;
    }

    static double packCurrent(double raw) {
        if (!rawInteger(raw, 0x7fff)) return Double.NaN;
        // Algebraically raw * .1 - 1638; subtraction before division keeps the exact zero code 16380 at zero.
        double value = (raw - 16380d) / 10d;
        // Retain the existing consumer's physical guard, not a claimed OEM reserved-code table.
        return Math.abs(value) <= PACK_CURRENT_LIMIT ? value : Double.NaN;
    }

    private static boolean rawInteger(double raw, int max) {
        return Double.isFinite(raw) && raw >= 0 && raw <= max && raw == Math.rint(raw);
    }

    /** Power magnitude for display only. Its sign must not feed flow direction or energy integration. */
    static Double powerMagnitudeKw(Double voltage, Double current) {
        if (voltage == null || current == null || !Double.isFinite(voltage) || !Double.isFinite(current)
                || voltage < 0 || voltage > PACK_VOLTAGE_MAX || Math.abs(current) > PACK_CURRENT_LIMIT) return null;
        return Math.abs(voltage * current) / 1000d;
    }

    static final class ChargingWork {
        final String kind;
        final double voltage, current, powerKw;
        ChargingWork(String kind, double voltage, double current) {
            this.kind = kind; this.voltage = voltage; this.current = current;
            this.powerKw = Math.abs(voltage * current) / 1000d;
        }
    }

    /** OEM work values describe the active charger side, never the battery's net power/current. */
    static ChargingWork chargingWork(Double connector, Double charge, Double voltage, Double current) {
        String kind = chargingKind(charge, connector);
        if (!("ac".equals(kind) || "dc".equals(kind)) || voltage == null || current == null
                || charge == null || charge != Math.rint(charge)
                || !Double.isFinite(voltage) || !Double.isFinite(current) || voltage < 50 || voltage > 1000
                || (current != 0 && Math.abs(current) < 1e-30)
                || Math.abs(current) > 1000 || Math.abs(voltage * current) > 400_000) return null;
        return new ChargingWork(kind, voltage, current);
    }

    static Signal match(String source, String name, int area) {
        for (Signal signal : SIGNALS) {
            if (signal.area == area && signal.source.equals(source) && signal.name.equals(name)) return signal;
        }
        return null;
    }

    /** OEM ISensorEvent enum, not CHARGE_FUNC_GEAR_LVL_INDCN (that is an indication level). */
    static double gear(double raw) {
        if (!Double.isFinite(raw) || raw != Math.rint(raw)) return Double.NaN;
        if (raw == 2097712) return 4;
        if (raw == 2097728) return 2;
        if (raw == 2097680) return 1;
        if (raw == 2097696) return 8;
        return Double.NaN;
    }

    /** 0 disconnected, 1 AC connected, 2 DC connected, 3 discharge, 4 waiting. Never charging proof. */
    static double connector(double raw) {
        if (!Double.isFinite(raw) || raw != Math.rint(raw) || raw < 605225489 || raw > 605225493) return Double.NaN;
        return raw - 605225489;
    }

    /** SDK enum 1..9: slow/quick/super/boost/wireless/end/fault/heating/reserving. Default and NONE are unknown. */
    static double chargeState(double raw) {
        if (!Double.isFinite(raw) || raw != Math.rint(raw) || raw < 609223425 || raw > 609223433) return Double.NaN;
        return raw - 609223424;
    }

    /** Connected alone is not charging. Empty string means confirmed idle; null means unknown. */
    static String chargingKind(Double charge, Double connector) {
        if (connector != null && connector == 0) {
            return charge != null && charge >= 1 && charge <= 5 ? null : "";
        }
        if (charge == null) return null;
        if (charge == 6 || charge == 7) return "";
        // The OEM speed/category labels do not prove AC versus DC. Only the connector identifies that.
        if (charge >= 1 && charge <= 5 && connector != null) {
            if (connector == 1) return "ac";
            if (connector == 2) return "dc";
        }
        return null;
    }

    static String connectorLabel(double value) {
        if (value == 0) return "Disconnected";
        if (value == 1) return "AC connected";
        if (value == 2) return "DC connected";
        if (value == 3) return "Discharge connector";
        if (value == 4) return "Connected · waiting";
        return null;
    }

    static String chargeStateLabel(double value) {
        if (!Double.isFinite(value) || value != Math.rint(value)) return null;
        switch ((int) value) {
            case 1: return "Slow charging";
            case 2: return "Quick charging";
            case 3: return "Super charging";
            case 4: return "Boost charging";
            case 5: return "Wireless charging";
            case 6: return "Charging finished";
            case 7: return "Charging fault";
            case 8: return "Battery heating";
            case 9: return "Scheduled charging";
            default: return null;
        }
    }

    private BoschBatterySignals() { }
}
