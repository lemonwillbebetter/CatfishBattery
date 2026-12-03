package com.catfish.battery;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.List;

import org.json.JSONObject;
import org.junit.After;
import org.junit.Test;

public class DataSheetTest {
    @After public void clean() { VehicleProfile.reset(); PackEnergy.setLatest(null); I18n.setZh(false); }

    private static boolean has(List<DataSheet.Row> rows, String item) {
        for (DataSheet.Row r : rows) if (r.item.equals(item)) return true;
        return false;
    }

    private static DataSheet.Row find(List<DataSheet.Row> rows, String item) {
        for (DataSheet.Row r : rows) if (r.item.equals(item)) return r;
        throw new AssertionError("no row " + item);
    }

    @Test public void theClusterSocIsTheBmsSocInsideItsWindow() {
        VehicleProfile.observeSocWindow(3, 100);
        // Galaxy E5, 2026-12-01: BMS 60.85 % = cluster 60, 97.9 % = 98, 23.4 % = 21 (owner's screen)
        assertEquals(59.64, VehicleProfile.displaySoc(60.85), 0.01);
        assertEquals(98, Math.round(VehicleProfile.displaySoc(97.9)));
        assertEquals(21, Math.round(VehicleProfile.displaySoc(23.4)));
        assertEquals(0, VehicleProfile.displaySoc(2), 0);
        VehicleProfile.reset();
        assertTrue(Double.isNaN(VehicleProfile.displaySoc(50))); // no window seen: the car's own figure is used instead
    }

    @Test public void theSocWindowComesFromFrame0x293() {
        List<CanSpiDecoder.Frame> frames = new ArrayList<>();
        frames.add(new CanSpiDecoder.Frame(CanSpiDecoder.BUS_PROPULSION, 0x293, new byte[] {
                0x20, 0x3c, (byte) 0xdf, (byte) 0xd0, 0x19, 0x1f, 0x6c, (byte) 0xbf })); // from the car, 2026-12-01
        double[] w = PackEnergy.socWindow(new CanSpiDecoder.Snapshot(0, frames));
        assertEquals(3, w[0], 0);
        assertEquals(100, w[1], 0);
        assertEquals(null, PackEnergy.socWindow(new CanSpiDecoder.Snapshot(0, new ArrayList<>())));
    }

    @Test public void rowsExplainEachValueAndExportAsCsv() throws Exception {
        JSONObject d = new JSONObject("{\"battVoltageV\":376.5,\"battCurrentA\":2.1,\"lvBatteryV\":13.6,\"dcdcHiA\":1.3,\"dcdcLoA\":29.8,"
                + "\"dcdcW\":460,\"socRaw\":100,\"energyWh\":10100,\"dcdcOn\":true,"
                + "\"signals\":{\"SOC_BMS\":{\"v\":23.4,\"src\":\"APVP HvBattSoc\"},\"SOC_DISPLAY\":{\"v\":21.03,\"src\":\"x\"},\"SPEED\":{\"v\":74.38,\"src\":\"VHAL\"}},"
                + "\"bms\":{\"leftWh\":10100,\"roomWh\":33100,\"sohPct\":95.5,\"ageMs\":20000},\"vehicle\":{\"kwh\":49.56,\"seenCells\":116},"
                + "\"cells\":[{\"cell\":1,\"millivolts\":3290}],\"cellTemps\":[{\"sensor\":1,\"tempC\":14}]}");
        List<DataSheet.Row> rows = DataSheet.rows(d, false);
        assertEquals("21.0 %", find(rows, "Displayed SOC").value);
        assertEquals("23.40 %", find(rows, "BMS SOC").value);
        assertEquals("489 W", find(rows, "HV side power").value);       // 376.5 V x 1.3 A
        assertEquals("405 W", find(rows, "12 V side power").value);     // 13.6 V x 29.8 A
        assertEquals("43.20 kWh", find(rows, "Usable energy").value);   // 10.1 + 33.1
        assertEquals("87.2 %", find(rows, "Usable vs nominal").value);
        assertEquals("74.4 km/h", find(rows, "Speed").value);
        assertEquals(UiFormat.MISSING, find(rows, "Odometer").value);  // never made up
        int all = DataSheet.rows(d, true).size();
        assertEquals(rows.size() + 2, all); // + one cell, one sensor
        String csv = DataSheet.csv(rows, "2026-12-01 14:00:00");
        assertTrue(csv.startsWith("Exported,2026-12-01 14:00:00\nGroup,Item,Value,Source,How it is worked out\n"));
        assertTrue(csv.contains("\"Usable energy ÷ nominal: ageing (SOH), the BMS's reserve and cold all take a share\""));
    }

    @Test public void reportedCapacityAndSignedCurrentKeepTheirOwnSourcesInTheExport() throws Exception {
        VehicleProfile.setDetectedModel(VehicleProfile.Model.LYNK_08);
        VehicleProfile.observeNominalWh(33_100);
        JSONObject d = new JSONObject().put("vehicle", new JSONObject(VehicleProfile.json()))
                .put("battVoltageV", 380).put("battCurrentA", -5)
                .put("signals", new JSONObject().put("ODOMETER", new JSONObject().put("v", 321.4).put("src", "EVCC · CAN Odometer")))
                .put("telemetrySources", new JSONObject().put("battVoltageV", "read voltage")
                        .put("battCurrentA", "read current").put("nominalWh", "read capacity"));
        List<DataSheet.Row> rows = DataSheet.rows(d, true);
        assertEquals("33.10 kWh", find(rows, "Reported pack capacity").value);
        assertEquals("read capacity", find(rows, "Reported pack capacity").source);
        assertEquals("321.4 km", find(rows, "Odometer").value);
        assertEquals("EVCC · CAN Odometer", find(rows, "Odometer").source);
        EnergyModel.Trip trip = new EnergyModel.Trip(1, 2, 321.4, 322.5, 0, 0, 0, 0, 0, 0, 0, 0);
        assertEquals("1.1 km", EnergyPage.tripDistance(trip));
        assertEquals("2 km", EnergyPage.tripDistance(new EnergyModel.Trip(1, 2, 321, 323, 0, 0, 0, 0, 0, 0, 0, 0)));
        assertEquals("0.0 km", EnergyPage.tripDistance(new EnergyModel.Trip(1, 2, 321.4, 321.4, 0, 0, 0, 0, 0, 0, 0, 0)));
        assertEquals(UiFormat.MISSING, EnergyPage.tripDistance(new EnergyModel.Trip(1, 2, Double.NaN, 323, 0, 0, 0, 0, 0, 0, 0, 0)));
        assertEquals(UiFormat.MISSING, EnergyPage.tripDistance(new EnergyModel.Trip(1, 2, 321, Double.NaN, 0, 0, 0, 0, 0, 0, 0, 0)));
        assertEquals(UiFormat.MISSING, EnergyPage.tripDistance(new EnergyModel.Trip(1, 2, 323, 321, 0, 0, 0, 0, 0, 0, 0, 0)));
        assertEquals("read current", find(rows, "Pack current").source);
        assertEquals("Positive = out of the pack", find(rows, "Pack current").how);
        assertTrue(!has(rows, "Usable energy"));   // not measured on drives yet: left out until it is
        assertTrue(!has(rows, "Cells in series")); // never given by this car: left out
        assertTrue(!has(rows, "State of health"));
        assertTrue(!DataSheet.csv(rows, "test").contains("0x293"));
    }

    @Test public void basicPackPowerPageAndCsvStateMagnitudeInBothLanguages() throws Exception {
        for (VehicleProfile.Model model : new VehicleProfile.Model[]{VehicleProfile.Model.G733, VehicleProfile.Model.G636}) {
            VehicleProfile.setDetectedModel(model);
            for (boolean chinese : new boolean[]{false, true}) {
                I18n.setZh(chinese);
                String title = chinese ? "电池包功率（绝对值）" : "Pack power (absolute)";
                String how = chinese ? "|电压 × 电流| ÷ 1000" : "|Voltage × current| ÷ 1000";
                for (double current : new double[]{-5, 5, 0}) {
                    JSONObject data = new JSONObject().put("battVoltageV", 400).put("battCurrentA", current);
                    DataSheet.Row page = find(DataSheet.rows(data, false), title);
                    assertEquals(current == 0 ? "0.00 kW" : "2.00 kW", page.value);
                    assertEquals(how, page.how);
                    List<DataSheet.Row> exported = DataSheet.rows(data, true);
                    DataSheet.Row export = find(exported, title);
                    assertEquals(page.value, export.value);
                    assertEquals(page.how, export.how);
                    assertTrue(DataSheet.csv(exported, "test").contains(title + "," + page.value + ",," + how));
                }
                JSONObject missing = new JSONObject().put("battVoltageV", 400).put("battCurrentA", JSONObject.NULL);
                assertTrue(!has(DataSheet.rows(missing, true), title));
            }
        }
    }

    @Test public void otherProfilesKeepSignedPowerAndTheirExistingFormula() throws Exception {
        JSONObject data = new JSONObject().put("battVoltageV", 400).put("battCurrentA", -5);
        for (VehicleProfile.Model model : new VehicleProfile.Model[]{VehicleProfile.Model.GALAXY_E5,
                VehicleProfile.Model.LYNK_08, VehicleProfile.Model.XINGYUAN, VehicleProfile.Model.STARSHIP_7_2025}) {
            VehicleProfile.reset();
            VehicleProfile.setDetectedModel(model);
            for (boolean chinese : new boolean[]{false, true}) {
                I18n.setZh(chinese);
                String title = chinese ? "电池包功率" : "Pack power";
                DataSheet.Row row = find(DataSheet.rows(data, true), title);
                assertEquals("-2.00 kW", row.value);
                assertEquals(chinese ? "电压 × 电流" : "Voltage × current", row.how);
                assertTrue(!has(DataSheet.rows(data, false), chinese ? "电池包功率（绝对值）" : "Pack power (absolute)"));
            }
        }
    }

    @Test public void aLynk08LeavesOutWhatItNeverGivesAndEstimatesTheEnergyFromDrives() throws Exception {
        VehicleProfile.setDetectedModel(VehicleProfile.Model.LYNK_08);
        VehicleProfile.observeNominalWh(42_940);
        VehicleProfile.setMeasuredWhPerSoc(395);
        I18n.setZh(true);
        JSONObject d = new JSONObject().put("vehicle", new JSONObject(VehicleProfile.json()))
                .put("energyEstWh", 26_400).put("telemetrySources", new JSONObject())
                .put("signals", new JSONObject().put("ODOMETER", new JSONObject().put("v", 73247.4)
                        .put("src", "VHAL PERF_ODOMETER + " + CarSignals.SPEED_INTEGRATED)));
        List<DataSheet.Row> rows = DataSheet.rows(d, true);
        for (String item : new String[] { "BMS SOC", "SOC 窗口", "串数", "最高单体", "最低单体", "单体压差", "温度 最高 / 最低 / 平均",
                "温度传感器", "健康度 SOH", "可充入电量", "BMS 数据时间", "12 V 蓄电池 SOC", "实测行驶电耗", "真实续航" })
            assertTrue(item, !has(rows, item));
        for (DataSheet.Row r : rows) assertTrue(r.item, !UiFormat.MISSING.equals(r.value));
        assertEquals("≈ 26.40 kWh", find(rows, "剩余电量").value);
        assertEquals("行驶实测", find(rows, "剩余电量").source);
        assertEquals("≈ 39.50 kWh", find(rows, "可用总电量").value);
        assertEquals("≈ 92.0 %", find(rows, "可用 / 车机报告容量").value);
        assertEquals("≈ 395 Wh", find(rows, "每 1 % SOC 电量").value);
        assertEquals("73247.4 km", find(rows, "总里程").value);
        // once measured, the driving use shows, counting electric km only
        List<DataSheet.Row> driven = DataSheet.rows(new JSONObject(d.toString())
                .put("energyUse", new JSONObject().put("whPerKm", 180).put("km", 40)), true);
        assertEquals("18.0 kWh/100km", find(driven, "实测行驶电耗").value);
        assertTrue(find(driven, "实测行驶电耗").how.contains("发动机工作的路段不计"));
        StatusFacts f = StatusFacts.from(d.put("streamConnected", true));
        assertEquals("≈ 39.5 kWh", f.usable);
        assertTrue(f.usableNote.contains("行驶实测"));
        // a Galaxy E5 without its BMS yet still waits ("--"), it is not "not reported"
        VehicleProfile.setDetectedModel(VehicleProfile.Model.GALAXY_E5);
        List<DataSheet.Row> e5 = DataSheet.rows(new JSONObject(), true);
        assertEquals(UiFormat.MISSING, find(e5, "串数").value);
        assertEquals(UiFormat.MISSING, find(e5, "健康度 SOH").value);
    }

    @Test public void modelSourceAndOdometerResolutionFollowTheReading() throws Exception {
        JSONObject vehicle = new JSONObject().put("modelName", "Geely EX5").put("modelSource", "VHAL INFO_MODEL");
        JSONObject odometer = new JSONObject().put("v", 12000.5).put("src", "EVCC CAN BkpOfDstTrvldHiResl");
        JSONObject data = new JSONObject().put("vehicle", vehicle).put("signals", new JSONObject().put("ODOMETER", odometer));
        List<DataSheet.Row> rows = DataSheet.rows(data, false);
        assertEquals("VHAL INFO_MODEL", find(rows, "Model").source);
        assertEquals("12000.5 km", find(rows, "Odometer").value);
        vehicle.put("modelAuto", false);
        odometer.put("v", 12000).put("src", "VHAL PERF_ODOMETER");
        rows = DataSheet.rows(data, false);
        assertEquals("Settings", find(rows, "Model").source);
        assertEquals("12000 km", find(rows, "Odometer").value);
        vehicle.remove("modelSource");
        vehicle.put("modelAuto", true);
        assertEquals("", find(DataSheet.rows(data, false), "Model").source);
    }

    @Test public void theOdometerComesFromTheZoneControllerFrame() {
        // a made-up 12,345 km written with the DBC's Motorola bit order into a zeroed 64-byte CAN FD frame
        byte[] frame = new byte[64];
        long raw = 12_345;
        int bit = CanSpiDecoder.ODOMETER.startBit;
        for (int i = CanSpiDecoder.ODOMETER.length - 1; i >= 0; i--) {
            if (((raw >> i) & 1) != 0) frame[bit / 8] |= (byte) (1 << (bit % 8));
            bit = bit % 8 == 0 ? bit + 15 : bit - 1;
        }
        List<CanSpiDecoder.Frame> frames = new ArrayList<>();
        frames.add(new CanSpiDecoder.Frame(CanSpiDecoder.BUS_ZCU1, 0x160, frame));
        assertEquals(12_345, CanSpiDecoder.ODOMETER.value(new CanSpiDecoder.Snapshot(0, frames)), 0);
        frames.set(0, new CanSpiDecoder.Frame(CanSpiDecoder.BUS_PROPULSION, 0x160, frame)); // another bus: not it
        assertTrue(Double.isNaN(CanSpiDecoder.ODOMETER.value(new CanSpiDecoder.Snapshot(0, frames))));
    }

    private static byte[] motorola(CanSpiDecoder.Signal s, long raw) {
        byte[] frame = new byte[64];
        int bit = s.startBit;
        for (int i = s.length - 1; i >= 0; i--) {
            if (((raw >> i) & 1) != 0) frame[bit / 8] |= (byte) (1 << (bit % 8));
            bit = bit % 8 == 0 ? bit + 15 : bit - 1;
        }
        return frame;
    }

    @Test public void theFineOdometerReadsTenthsAndFallsBackFrameByFrame() {
        // the owner's 49316.9 km (raw 493169), made up into zeroed frames on the buses the car forwards them on
        List<CanSpiDecoder.Frame> frames = new ArrayList<>();
        frames.add(new CanSpiDecoder.Frame(CanSpiDecoder.BUS_CONNECTIVITY, 0x3C0, motorola(CanSpiDecoder.ODOMETER_HIRES, 493169)));
        assertEquals(49316.9, PackEnergy.hiResOdometer(new CanSpiDecoder.Snapshot(0, frames)), 1e-9);
        frames.add(new CanSpiDecoder.Frame(CanSpiDecoder.BUS_ZCU2, 0x103, motorola(CanSpiDecoder.ODOMETER_TOT, 493170)));
        assertEquals(49317.0, PackEnergy.hiResOdometer(new CanSpiDecoder.Snapshot(0, frames)), 1e-9); // TotDstTrvld first
        frames.clear(); // neither frame forwarded in this car state: none, the 1 km value takes over
        assertTrue(Double.isNaN(PackEnergy.hiResOdometer(new CanSpiDecoder.Snapshot(0, frames))));
        frames.add(new CanSpiDecoder.Frame(CanSpiDecoder.BUS_ZCU2, 0x103, new byte[8])); // a short frame: not read
        assertTrue(Double.isNaN(PackEnergy.hiResOdometer(new CanSpiDecoder.Snapshot(0, frames))));
    }

    @Test public void theNominalCellVoltageFollowsTheChemistry() {
        VehicleProfile.reset();
        assertEquals(49.56, VehicleProfile.nominalKwh(116, 133.5), 0.01); // LFP until shown otherwise
        VehicleProfile.observeCellMax(3.65); // an LFP cell at full charge
        assertEquals(3.2, VehicleProfile.nominalCellVolts(), 0);
        VehicleProfile.observeCellMax(4.05);
        assertEquals(3.65, VehicleProfile.nominalCellVolts(), 0);
        assertEquals(116 * 133.5 * 3.65 / 1000, VehicleProfile.nominalKwh(116, 133.5), 1e-9);
        VehicleProfile.reset();
    }

    @Test public void theUsableTrendUsesMildTemperaturesOnly() {
        java.util.List<PackEnergy.Entry> rows = java.util.Arrays.asList(new PackEnergy.Entry(0, 43_300, 80, 22),
                new PackEnergy.Entry(1, 41_000, 80, 2), new PackEnergy.Entry(2, 43_200, 80, Double.NaN));
        double[][] m = HealthModel.mildOnly(rows, new double[] { 0, 10, 40 }, new double[] { 43.3, 41.0, 43.2 });
        assertEquals(2, m[0].length); // the 2 °C morning is left out of the trend
        assertEquals(40, m[0][1], 0);
        PackEnergy.Entry back = PackEnergy.parse(PackEnergy.row(new PackEnergy.Entry(5, 43_340, 85.8, 17.4)));
        assertEquals(17.4, back.tempC, 1e-9);
        assertTrue(Double.isNaN(PackEnergy.parse("5,43340,85.8").tempC)); // a row from before 1.9.2
    }

    @Test public void theRangeCardShowsEachViewsFullRangeNotTheEnergyLeft() {
        String[] values = {"269", "231", "Collecting"}, full = new String[3], notes = new String[3];
        double[] share = new double[3];
        SchematicData.rangeFulls(values, full, notes, share, 440, 391, 100, Double.NaN);
        assertEquals("440 km", full[SchematicData.RANGE_RATED_VIEW]);
        assertEquals(269 / 440d, share[SchematicData.RANGE_RATED_VIEW], 1e-9);
        assertEquals("391 km", full[SchematicData.RANGE_DYNAMIC_VIEW]);
        assertEquals("The car's figure, charged to 100 %", notes[SchematicData.RANGE_DYNAMIC_VIEW]);
        assertEquals(UiFormat.MISSING, full[SchematicData.RANGE_REAL_VIEW]);
        assertEquals("Needs 30 km of driving", notes[SchematicData.RANGE_REAL_VIEW]);
        assertTrue(Double.isNaN(share[SchematicData.RANGE_REAL_VIEW]));
        assertEquals(267, SchematicData.rangeNumber("\u2248 267"), 0);
    }

    @Test public void hybridTripAndChassisRowsPopulateFromHybridObject() throws Exception {
        VehicleProfile.setDetectedModel(VehicleProfile.Model.LYNK_08);
        JSONObject d = new JSONObject()
                .put("signals", new JSONObject().put("ODOMETER", new JSONObject().put("v", 73247).put("src", "EVCC · VHAL PERF_ODOMETER")))
                .put("isgVoltageV", 385.5).put("isgCurrentA", 0.0)
                .put("flow", new JSONObject().put("whlMotV", 0.0).put("whlMotA", 0.0).put("whlMotW", 0.0))
                .put("hybrid", new JSONObject()
                        .put("fuelRangeKm", 164).put("combinedRangeKm", 342).put("fuelPct", 18)
                        .put("driveMode", 16).put("hybridBatteryMode", 3).put("regenLevel", 1)
                        .put("engineMileageKm", 9954).put("fuelSavedL", 47.6).put("engineRpm", 0)
                        .put("tripAvgElc", 17.8).put("tripAvgFuel", 0.1).put("tripDistanceKm", 3029.2)
                        .put("tripAvgSpeed", 33.0).put("tripDurationS", 330300)
                        .put("energyDrivingPct", 89).put("energyClimatePct", 4)
                        .put("energyBatteryPct", 1).put("energyOtherPct", 6)
                        .put("cabinTempC", 27.1).put("ambientTempC", 19.0)
                        .put("batteryWarning", 1).put("thermalRunaway", 0)
                        .put("tirePressureFl", 2.6).put("tirePressureFr", 2.5)
                        .put("tirePressureRl", 2.6).put("tirePressureRr", 2.6)
                        .put("tireTempFl", 20).put("tireTempFr", 17)
                        .put("tireTempRl", 17).put("tireTempRr", 17)
                        .put("maintenanceKm", 12491).put("maintenanceDays", 331)
                        .put("v2lEnergyKwh", 0.7).put("chargeMaxCurrentA", 32));
        List<DataSheet.Row> rows = DataSheet.rows(d, false);
        assertEquals("164 km", find(rows, "Fuel range").value);
        assertEquals("342 km", find(rows, "Combined range").value);
        assertEquals("Standard", find(rows, "Drive mode").value);
        assertEquals("Force charge", find(rows, "Battery usage mode").value);
        assertEquals("63293 km (86.4 %)", find(rows, "Pure EV mileage").value);
        assertEquals("17.8 kWh/100km", find(rows, "Car avg electric use").value);
        assertEquals("89 %", find(rows, "Energy split · Driving").value);
        assertEquals("27.1 °C", find(rows, "Cabin temperature").value);
        assertEquals("2.6 / 2.5 / 2.6 / 2.6 bar", find(rows, "Tire pressure (FL/FR/RL/RR)").value);
        assertEquals("20 / 17 / 17 / 17 °C", find(rows, "Tire temperature (FL/FR/RL/RR)").value);
        assertEquals("0.7 kWh", find(rows, "Last V2L energy").value);
    }
}
