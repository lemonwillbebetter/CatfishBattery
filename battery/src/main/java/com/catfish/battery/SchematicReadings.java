package com.catfish.battery;

import org.json.JSONObject;

import java.util.Arrays;

final class SchematicReadings {
    enum Band { WAIT, GOOD, WARN, DANGER }

    static final class Cells {
        private final double median;
        private final int minimum;
        private final int maximum;

        Cells(double median, int minimum, int maximum) {
            this.median = median;
            this.minimum = minimum;
            this.maximum = maximum;
        }

        double median() { return median; }
        int minimum() { return minimum; }
        int maximum() { return maximum; }

        static Cells of(double[] readings) {
            double[] sorted = Arrays.stream(readings).filter(Double::isFinite).sorted().toArray();
            int size = sorted.length;
            if (size == 0) return new Cells(Double.NaN, -1, -1);
            double median = (sorted[(size - 1) / 2] + sorted[size / 2]) / 2;
            if (sorted[size - 1] - sorted[0] <= 2) return new Cells(median, -1, -1);
            return new Cells(median, indexOf(readings, sorted[0]), indexOf(readings, sorted[size - 1]));
        }

        private static int indexOf(double[] readings, double value) {
            for (int i = 0; i < readings.length; i++) if (readings[i] == value) return i;
            return -1;
        }
    }

    static Band cellBand(double value, double median) {
        if (!Double.isFinite(value)) return Band.WAIT;
        double delta = Math.abs(value - median);
        if (CellsModel.cellBad(value) || delta > 8) return Band.DANGER;
        return delta > 2 ? Band.WARN : Band.GOOD;
    }

    static Band sensorBand(double value) {
        if (!Double.isFinite(value)) return Band.WAIT;
        if (value > 42) return Band.DANGER;
        return value >= 35 ? Band.WARN : Band.GOOD;
    }

    static int shade(int color, float factor) {
        return (color & 0xff000000)
                | Math.round(((color >> 16) & 255) * factor) << 16
                | Math.round(((color >> 8) & 255) * factor) << 8
                | Math.round((color & 255) * factor);
    }

    static String cellTip(int cell, double mv) {
        return I18n.t("Cell") + " " + UiFormat.fixed(cell,0,"") + " · "
                + (Double.isFinite(mv) ? UiFormat.fixed(mv / 1000,3," V") : I18n.t("waiting"));
    }

    static String sensorTip(int sensor, String name, double temp) {
        return "T" + UiFormat.fixed(sensor,0,"") + " · " + name + " · "
                + (Double.isFinite(temp) ? UiFormat.fixed(temp,0," °C") : I18n.t("not seen yet"));
    }

    /** BECM DID 496D comes in 0.01 % steps, canspi EgyCdn in 0.5 % steps: show only the digits the source has. */
    static String soh(double pct, String source) {
        return SohRecorder.BECM.equals(source) ? UiFormat.percent2(pct) : UiFormat.fixed(pct,1," %");
    }

    static String chargeNote(double kwh, double minutes) {
        return I18n.f("%s in · %s left",UiFormat.fixed(kwh,1," kWh"),UiFormat.duration(minutes));
    }

    /** "391.5 V × 2.7 A = 1.1 kW OUT": the pack's volts times amps, then the power with its direction. */
    static String powerLine(double volts, double amps) {
        boolean directed = VehicleProfile.hasVerifiedCurrentDirection();
        String operands = UiFormat.fixed(volts,1," V") + " \u00d7 " + UiFormat.fixed(directed ? Math.abs(amps) : amps,1," A");
        return (VehicleProfile.showsBasicPackElectricalReadings() ? "|" + operands + "|" : operands) + " = " + packPower(volts * amps);
    }

    static final int V2L_BLUE = 0xff4aa3ff;
    static final int INLET_NONE = 0, INLET_AC = 1, INLET_DC = 2, INLET_V2L = 3;

    /**
     * Which charge-inlet icon to show, from read-only signals: CCS2 while the DC handle (DCChrgnHndlSts) is connected
     * and energy flows into the pack, AC Type 2 for the AC handle (OnBdChrgrHndlSts1), V2L when the vehicle-to-load
     * output (DchaUAct x DchaIAct) delivers at least 50 W. Nothing when no energy flows, e.g. plugged in and full.
     */
    static int inlet(JSONObject data) {
        if (data == null || !Boolean.TRUE.equals(data.opt("streamConnected"))) return INLET_NONE;
        JSONObject flow = data.optJSONObject("flow");
        double v2lW = opt(flow,"v2lV",0,300) * opt(flow,"v2lA",0,100);
        if (v2lW >= 50) return INLET_V2L;
        String kind = chargingKind(flow);
        if ("dc".equals(kind)) return INLET_DC;
        if ("ac".equals(kind)) return INLET_AC;
        if (!VehicleProfile.hasVerifiedCurrentDirection()) return INLET_NONE;
        double amps = opt(data,"battCurrentA",-1000,1000);
        if (!(amps < -.5)) return INLET_NONE;
        if (FlowGeometry.plugged(Double.NaN,opt(flow,"dcHandle",0,5))) return INLET_DC;
        return FlowGeometry.plugged(opt(flow,"obcHandle",0,11),Double.NaN) ? INLET_AC : INLET_NONE;
    }

    /** A canonical reported state takes precedence even when unavailable; don't borrow a stale legacy state. */
    static String chargingKind(JSONObject flow) {
        if (flow == null) return "";
        return flow.optString(flow.has("reportedChargingKind") ? "reportedChargingKind" : "dx11ChargingKind", "");
    }

    private static double opt(JSONObject o, String key, double lo, double hi) {
        double v = o == null ? Double.NaN : o.optDouble(key, Double.NaN);
        return v >= lo && v <= hi ? v : Double.NaN;
    }

    static String packPower(double watts) {
        if (!VehicleProfile.hasVerifiedCurrentDirection())
            return UiFormat.power(VehicleProfile.showsBasicPackElectricalReadings() ? Math.abs(watts) : watts);
        double absolute = Math.abs(watts);
        return UiFormat.power(absolute) + (absolute >= 30 ? " " + I18n.t(watts < 0 ? "IN" : "OUT") : "");
    }

    static double knownLoad(double value) { return Double.isFinite(value) ? Math.max(0,value) : 0; }

    /** Independent low-load samples can show output above input. That is not a measured 100 % efficiency. */
    static double converterEfficiency(double inputW, double outputW) {
        return Double.isFinite(inputW) && Double.isFinite(outputW) && inputW > 50
                && outputW >= 0 && outputW <= inputW ? 100 * outputW / inputW : Double.NaN;
    }

    /** On a hybrid the ISG is the generator; a partial reading is not total motor power. */
    static double motorPower(double isg, double traction) {
        if (VehicleProfile.hasCombustionEngine() && (!Double.isFinite(isg) || !Double.isFinite(traction)))
            return Double.NaN;
        return Double.isFinite(isg) && Double.isFinite(traction) ? isg + traction : Double.isFinite(isg) ? isg : traction;
    }

    /** Pack input without a plug is not necessarily regenerative braking on a hybrid. */
    static String unpluggedInputState(double engineRpm) {
        if (!VehicleProfile.hasCombustionEngine()) return "Regen";
        // Engine RPM alone cannot distinguish generation from simultaneous braking; don't attribute the input.
        return engineRpm == 0 ? "Regen" : "IN";
    }

    private SchematicReadings() {}
}
