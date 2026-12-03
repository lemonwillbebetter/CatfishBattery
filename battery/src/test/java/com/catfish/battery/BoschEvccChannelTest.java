package com.catfish.battery;

import static org.junit.Assert.*;
import com.catfish.battery.EvccApiProtocol.*;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

public class BoschEvccChannelTest {
    @Before public void setup() {
        VehicleProfile.setDetectedModel(VehicleProfile.Model.G733);
        EvccApiChannel.setModeForTest(EvccApiChannel.Mode.EVCC, EvccApiChannel.State.CONNECTED);
        source(Status.AVAILABLE, 1);
    }
    @After public void cleanup() {
        EvccApiChannel.resetForTest(); VehicleProfile.reset();
        VhalStream.floats().clear(); VhalStream.ints().clear();
    }
    private static void source(String state, long generation) {
        EvccApiChannel.handleSourceState(0, new SourceState(Source.ADAPT_API, state, "", generation, 1000));
    }
    private static PropertyRecord record(String name, double number, String type, boolean initialized, long generation) {
        return record(Source.ADAPT_API, name, number, type, initialized, generation);
    }
    private static PropertyRecord record(String source, String name, double number, String type, boolean initialized, long generation) {
        PropertySelector selector = new PropertySelector(null, name, source, 0, null);
        PropertyDescriptor descriptor = new PropertyDescriptor(source, 123, "", Collections.emptyList(), "", name,
                null, "", "", 0, "", type, "R", "", Collections.emptyList(), null, generation);
        Value value = new Value(ValueType.DOUBLE, null, null, number, null, null, "", initialized, Status.AVAILABLE, 1000);
        return new PropertyRecord("", selector, source, descriptor, value, Status.AVAILABLE, "", Collections.emptyList());
    }
    private static void accept(String name, double number) {
        EvccApiChannel.acceptRecord(record(name, number, "FLOAT", true, 1), 2000);
    }
    private static PropertyRecord textRecord(String source, String name, String type, String raw) {
        PropertyRecord base = record(source, name, 0, type, true, 1);
        Value value = new Value(ValueType.STRING, raw, null, null, null, raw, "display label", true, Status.AVAILABLE, 1000);
        return new PropertyRecord("", base.requestedSelector, source, base.descriptor, value,
                Status.AVAILABLE, "", Collections.emptyList());
    }
    private static final String SOC = "SETTING_FUNC_HV_BATT_EGY_SOC";
    private static final String PACK_U = "CLUSTER_CHARGE_HVBATTUDC", PACK_I = "CLUSTER_CHARGE_HVBATTIDC1";
    private static final String WORK_U = "CHARGE_FUNC_CHARGING_WORK_VOLTAGE", WORK_I = "CHARGE_FUNC_CHARGING_WORK_CURRENT";
    private static final String CONNECTOR = "CHARGE_FUNC_CHARGING_PLUG_STATE", CHARGE = "CHARGE_FUNC_HV_BATT_CHRG";

    private static void electricalSource(String state, long generation) {
        EvccApiChannel.handleSourceState(0, new SourceState(Source.CAPI, state, "", generation, 1000));
    }

    private static void electrical(String name, double raw, long generation) {
        EvccApiChannel.acceptRecord(record(Source.CAPI, name, raw, "FLOAT", true, generation), 2000);
    }

    @Test public void subscribesOnlyEnabledSourcesAndACompactNameWhitelist() {
        assertTrue(EvccApiChannel.buildSelectors(Collections.emptyList()).isEmpty());
        List<PropertySelector> electrical = EvccApiChannel.buildSelectors(Collections.singletonList(new SourceState(Source.CAPI, Status.AVAILABLE, "", 1, 0)));
        assertEquals(2, electrical.size());
        for (PropertySelector s : electrical) {
            assertNull(s.id); assertEquals(Source.CAPI, s.source); assertEquals(Integer.valueOf(0), s.areaId);
            assertTrue(PACK_U.equals(s.name) || PACK_I.equals(s.name));
        }
        List<PropertySelector> list = EvccApiChannel.buildSelectors(Collections.singletonList(new SourceState(Source.ADAPT_API, Status.AVAILABLE, "", 1, 0)));
        assertEquals(10, list.size());
        assertEquals(BoschBatterySignals.SIGNALS.size(), list.size() + electrical.size());
        assertTrue(list.size() < 16);
        for (PropertySelector s : list) {
            assertNull(s.id); assertEquals(Source.ADAPT_API, s.source); assertEquals(Integer.valueOf(0), s.areaId);
            assertFalse(s.name.isEmpty());
        }
    }

    @Test public void enumStringTransportRestoresConnectorGearAndChargingWithoutParsingLabels() {
        EvccApiChannel.acceptRecord(textRecord(Source.ADAPT_API, CONNECTOR, "Enum", "605225489"), 2000);
        assertEquals(0, EvccApiChannel.scalar(BoschBatterySignals.CONNECTOR_STATE, 0, 4), 0);
        EvccApiChannel.acceptRecord(textRecord(Source.ADAPT_API, CONNECTOR, "Enum", "605225490"), 2000);
        EvccApiChannel.acceptRecord(textRecord(Source.ADAPT_API, CHARGE, "Enum", "609223425"), 2000);
        EvccApiChannel.acceptRecord(textRecord(Source.ADAPT_API, "SENSOR_TYPE_GEAR", "Enum", "2097712"), 2000);
        assertEquals(1, EvccApiChannel.scalar(BoschBatterySignals.CONNECTOR_STATE, 0, 4), 0);
        assertEquals(1, EvccApiChannel.scalar(BoschBatterySignals.CHARGE_STATE, 1, 9), 0);
        assertEquals(4, CarSignals.value(CarSignals.Q.GEAR), 0);
        accept(WORK_U, 230); accept(WORK_I, 16);
        assertEquals(3.68, EvccApiChannel.boschChargingWork().powerKw, 1e-12);
        EvccApiChannel.acceptRecord(textRecord(Source.ADAPT_API, CONNECTOR, "Enum", "605225489"), 3000);
        assertNull(EvccApiChannel.boschChargingWork());
        // Existing Int32 numeric transport is unaffected.
        EvccApiChannel.acceptRecord(record(CONNECTOR, 605225491, "Int32", true, 1), 4000);
        assertEquals(2, EvccApiChannel.scalar(BoschBatterySignals.CONNECTOR_STATE, 0, 4), 0);
    }

    @Test public void enumTextMustBeExactDecimalAndStillMatchTheOemWhitelist() {
        for (String bad : new String[]{null, "", " ", "AC connected", "605225490 (AC)", "605225490.0",
                "6.05225490e8", "0x24130212", "+605225490", " 605225490", "605225490 ", "-",
                "2147483648", "-2147483649", "999999999999999999", "605225488", "605225494", "-1", "0"}) {
            accept(CONNECTOR, 605225490);
            EvccApiChannel.acceptRecord(textRecord(Source.ADAPT_API, CONNECTOR, "Enum", bad), 3000);
            assertNull("accepted " + bad, EvccApiChannel.scalar(BoschBatterySignals.CONNECTOR_STATE, 0, 4));
        }
        EvccApiChannel.acceptRecord(textRecord(Source.ADAPT_API, CONNECTOR, "Enum", "605225493"), 3000);
        assertEquals(4, EvccApiChannel.scalar(BoschBatterySignals.CONNECTOR_STATE, 0, 4), 0);
        for (String bad : new String[]{"609223424", "609223434"}) {
            EvccApiChannel.acceptRecord(textRecord(Source.ADAPT_API, CHARGE, "Enum", bad), 3000);
            assertNull(EvccApiChannel.scalar(BoschBatterySignals.CHARGE_STATE, 1, 9));
        }
        EvccApiChannel.acceptRecord(textRecord(Source.ADAPT_API, "SENSOR_TYPE_GEAR", "Enum", "609225729"), 3000);
        assertFalse(CarSignals.get(CarSignals.Q.GEAR).known());
    }

    @Test public void enumStringExceptionCannotAdmitPhysicalMeasurementsOrOtherDescriptorTypes() {
        electricalSource(Status.AVAILABLE, 1);
        for (String type : new String[]{"Enum", "Float", "Int32"}) {
            EvccApiChannel.acceptRecord(textRecord(Source.CAPI, PACK_U, type, "1312"), 2000);
            EvccApiChannel.acceptRecord(textRecord(Source.CAPI, PACK_I, type, "16380"), 2000);
            EvccApiChannel.acceptRecord(textRecord(Source.ADAPT_API, WORK_U, type, "230"), 2000);
            EvccApiChannel.acceptRecord(textRecord(Source.ADAPT_API, WORK_I, type, "16"), 2000);
            EvccApiChannel.acceptRecord(textRecord(Source.ADAPT_API, SOC, type, "50"), 2000);
            assertNull(EvccApiChannel.scalar(VehicleBatteryReader.BATT_VOLTAGE_V, 0, 511));
            assertNull(EvccApiChannel.scalar(VehicleBatteryReader.BATT_CURRENT_A, -1000, 1000));
            assertNull(EvccApiChannel.scalar(BoschBatterySignals.CHARGING_WORK_V, 50, 1000));
            assertNull(EvccApiChannel.scalar(BoschBatterySignals.CHARGING_WORK_A, -1000, 1000));
            assertFalse(CarSignals.get(CarSignals.Q.SOC_DISPLAY).known());
        }
        for (String type : new String[]{"Int32", "Float", "String"}) {
            EvccApiChannel.acceptRecord(textRecord(Source.ADAPT_API, CONNECTOR, type, "605225490"), 2000);
            assertNull(EvccApiChannel.scalar(BoschBatterySignals.CONNECTOR_STATE, 0, 4));
        }
    }

    @Test public void convertsElectricalReadingsOnceAndReportsExactSourceAndRawInput() throws Exception {
        for (VehicleProfile.Model model : new VehicleProfile.Model[]{VehicleProfile.Model.G733, VehicleProfile.Model.G636}) {
            VehicleProfile.setDetectedModel(model);
            electricalSource(Status.AVAILABLE, 1);
            electrical(PACK_U, 1313, 1);
            electrical(PACK_I, 16374, 1);
            EvccApiChannel.Reading u = EvccApiChannel.reading(VehicleBatteryReader.BATT_VOLTAGE_V, 0, 511);
            EvccApiChannel.Reading i = EvccApiChannel.reading(VehicleBatteryReader.BATT_CURRENT_A, -1000, 1000);
            assertNotNull(u); assertNotNull(i);
            assertEquals(328.25, u.value, 0); assertEquals(-.6, i.value, 1e-12);
            assertEquals(1313, u.rawValue, 0); assertEquals(16374, i.rawValue, 0);
            assertEquals(Source.CAPI, u.source); assertEquals(PACK_U, u.propName);
            assertTrue(u.displaySource().contains("1313 × 0.25 V"));
            assertTrue(i.displaySource().contains("16374 × 0.1 − 1638 A"));
            VehicleBatteryReader reader = new VehicleBatteryReader(null);
            try {
                VehicleBatteryReader.Snapshot snapshot = reader.read();
                assertEquals(328.25, snapshot.battVoltageV, 0);
                assertEquals(-.6, snapshot.battCurrentA, 1e-12);
                assertEquals(.19695, snapshot.battPowerKw, 1e-12);
                assertNull(reader.packPowerKw()); // The magnitude must never become the directional integration source.
                assertNull(snapshot.energyWh); assertNull(snapshot.hvBattCap); assertNull(snapshot.battTempAvgC);
                assertTrue(snapshot.cells.isEmpty());
                assertFalse(VehicleProfile.hasVerifiedCurrentDirection());
                assertTrue(new org.json.JSONObject(snapshot.flowJson).isNull("reportedChargingKind"));
            } finally { reader.close(); }
        }
    }

    @Test public void electricalTransportRejectsLabelsPacketsAndBooleansEvenWithNumericDescriptor() {
        electricalSource(Status.AVAILABLE, 1);
        PropertyRecord original = record(Source.CAPI, PACK_I, 16380, "FLOAT", true, 1);
        Value[] invalid = {
                new Value(ValueType.STRING, "16380", null, null, null, null, "", true, Status.AVAILABLE, 1000),
                new Value(ValueType.BOOLEAN, null, null, null, true, null, "", true, Status.AVAILABLE, 1000),
                new Value(ValueType.BYTES_BASE64, "AQAAAA==", null, null, null, null, "", true, Status.AVAILABLE, 1000)
        };
        for (Value value : invalid) {
            electrical(PACK_I, 16380, 1);
            assertEquals(0, EvccApiChannel.scalar(VehicleBatteryReader.BATT_CURRENT_A, -1000, 1000), 0);
            EvccApiChannel.acceptRecord(new PropertyRecord("", original.requestedSelector, Source.CAPI,
                    original.descriptor, value, Status.AVAILABLE, "", Collections.emptyList()), 3000);
            assertNull(EvccApiChannel.scalar(VehicleBatteryReader.BATT_CURRENT_A, -1000, 1000));
        }
        electrical(PACK_U, 1312, 1);
        electrical(PACK_U, 1312.5, 1);
        assertNull(EvccApiChannel.scalar(VehicleBatteryReader.BATT_VOLTAGE_V, 0, 511));
    }

    @Test public void electricalValuesCannotUseWrongSourceAreaOrUninitializedDefault() {
        electricalSource(Status.AVAILABLE, 1);
        EvccApiChannel.acceptRecord(record(Source.ADAPT_API, PACK_U, 1312, "INT32", true, 1), 2000);
        assertNull(EvccApiChannel.scalar(VehicleBatteryReader.BATT_VOLTAGE_V, 0, 511));
        PropertyRecord good = record(Source.CAPI, PACK_U, 1312, "INT32", true, 1);
        PropertyDescriptor wrongArea = new PropertyDescriptor(Source.CAPI, 123, "", Collections.emptyList(), "", PACK_U,
                null, "", "", 1, "", "INT32", "R", "", Collections.emptyList(), null, 1);
        EvccApiChannel.acceptRecord(new PropertyRecord("", good.requestedSelector, Source.CAPI, wrongArea,
                good.value, Status.AVAILABLE, "", Collections.emptyList()), 2000);
        assertNull(EvccApiChannel.scalar(VehicleBatteryReader.BATT_VOLTAGE_V, 0, 511));
        electrical(PACK_U, 1312, 1);
        EvccApiChannel.acceptRecord(record(Source.CAPI, PACK_U, 0, "INT32", false, 1), 3000);
        assertNull(EvccApiChannel.scalar(VehicleBatteryReader.BATT_VOLTAGE_V, 0, 511));
        electrical(PACK_U, 0, 1);
        assertEquals(0, EvccApiChannel.scalar(VehicleBatteryReader.BATT_VOLTAGE_V, 0, 511), 0);
    }

    @Test public void capiDisconnectAndMissingRefreshClearElectricalValuesWithoutClearingSoc() {
        accept(SOC, 43);
        electricalSource(Status.AVAILABLE, 1);
        electrical(PACK_U, 1312, 1); electrical(PACK_I, 16386, 1);
        electricalSource(Status.UNAVAILABLE, 1);
        assertNull(EvccApiChannel.scalar(VehicleBatteryReader.BATT_VOLTAGE_V, 0, 511));
        assertNull(EvccApiChannel.scalar(VehicleBatteryReader.BATT_CURRENT_A, -1000, 1000));
        assertEquals(43, CarSignals.value(CarSignals.Q.SOC_DISPLAY), 0);
        electricalSource(Status.AVAILABLE, 2);
        electrical(PACK_I, 16387, 1); // Late callback from the previous source generation.
        assertNull(EvccApiChannel.scalar(VehicleBatteryReader.BATT_CURRENT_A, -1000, 1000));
        electrical(PACK_I, 16380, 2);
        assertEquals(0, EvccApiChannel.scalar(VehicleBatteryReader.BATT_CURRENT_A, -1000, 1000), 0);
        PropertyRecord refreshed = record(Source.CAPI, PACK_I, 16380, "FLOAT", true, 2);
        EvccApiChannel.acceptReadBatch(EvccApiChannel.epochForTest(), null, List.of(refreshed.requestedSelector),
                Collections.emptyList(), 4000, true);
        assertNull(EvccApiChannel.scalar(VehicleBatteryReader.BATT_CURRENT_A, -1000, 1000));
        assertEquals(43, CarSignals.value(CarSignals.Q.SOC_DISPLAY), 0);
    }

    @Test public void chargingWorkIsStateGatedAndCannotReplacePackReadings() throws Exception {
        accept(WORK_U, 0); accept(WORK_I, -200);
        assertNull(EvccApiChannel.boschChargingWork());
        accept(CONNECTOR, 605225490); accept(CHARGE, 609223425);
        accept(WORK_U, 230); accept(WORK_I, -16);
        assertEquals(3.68, EvccApiChannel.boschChargingWork().powerKw, 1e-12);
        assertNull(EvccApiChannel.scalar(VehicleBatteryReader.BATT_VOLTAGE_V, 0, 511));
        assertNull(EvccApiChannel.scalar(VehicleBatteryReader.BATT_CURRENT_A, -1000, 1000));
        VehicleBatteryReader reader = new VehicleBatteryReader(null);
        try {
            VehicleBatteryReader.Snapshot ac = reader.read();
            org.json.JSONObject flow = new org.json.JSONObject(ac.flowJson);
            assertEquals(230, flow.getDouble("obcV"), 0);
            assertEquals(-16, flow.getDouble("obcA"), 0);
            assertNull(ac.dcChargeKw);
            assertNull(ac.battVoltageV); assertNull(ac.battCurrentA); assertNull(ac.battPowerKw);
            accept(CONNECTOR, 605225491); accept(CHARGE, 609223426);
            assertNull(EvccApiChannel.boschChargingWork()); // Never carry AC values across a connector change.
            accept(WORK_U, 400); accept(WORK_I, -100);
            VehicleBatteryReader.Snapshot dc = reader.read();
            assertEquals(40, dc.dcChargeKw, 0);
            flow = new org.json.JSONObject(dc.flowJson);
            assertFalse(flow.has("obcV")); assertFalse(flow.has("obcA"));
            assertEquals(-100, flow.getDouble("chargingWorkA"), 0);
            assertNull(reader.packPowerKw());
            electricalSource(Status.AVAILABLE, 1);
            electrical(PACK_U, 1312, 1); electrical(PACK_I, 16386, 1);
            EvccApiChannel.acceptRecord(record(Source.CAPI, WORK_U, 500, "FLOAT", true, 1), 3000);
            assertEquals(400, EvccApiChannel.boschChargingWork().voltage, 0);
            source(Status.UNAVAILABLE, 1);
            assertNull(EvccApiChannel.boschChargingWork());
            assertEquals(328, reader.read().battVoltageV, 0); // Independent source loss only clears its own data.
        } finally { reader.close(); }
    }

    @Test public void unplugMissingRefreshAndInvalidChargeStateDiscardChargingWork() {
        accept(CONNECTOR, 605225490); accept(CHARGE, 609223425);
        accept(WORK_U, 230); accept(WORK_I, 16);
        assertNotNull(EvccApiChannel.boschChargingWork());
        accept(CONNECTOR, 605225489);
        assertNull(EvccApiChannel.boschChargingWork());
        accept(CONNECTOR, 605225490);
        assertNull(EvccApiChannel.boschChargingWork()); // A new plug event must receive new work values.
        accept(WORK_U, 230); accept(WORK_I, 16);
        assertNotNull(EvccApiChannel.boschChargingWork());
        PropertySelector current = record(WORK_I, 16, "FLOAT", true, 1).requestedSelector;
        EvccApiChannel.acceptReadBatch(EvccApiChannel.epochForTest(), null, List.of(current), Collections.emptyList(), 4000, true);
        assertNull(EvccApiChannel.boschChargingWork());
        accept(WORK_I, 16);
        assertNotNull(EvccApiChannel.boschChargingWork());
        accept(CHARGE, 609223424); // OEM DEFAULT is not proof of active charging.
        assertNull(EvccApiChannel.boschChargingWork());
        accept(CHARGE, 609223425);
        assertNull(EvccApiChannel.boschChargingWork());
    }

    @Test public void forcedBatchAppliesStateBeforeWorkRegardlessOfResponseOrder() {
        PropertyRecord voltage = record(WORK_U, 400, "FLOAT", true, 1);
        PropertyRecord current = record(WORK_I, -100, "FLOAT", true, 1);
        PropertyRecord charge = record(CHARGE, 609223426, "INT32", true, 1);
        PropertyRecord connector = record(CONNECTOR, 605225491, "INT32", true, 1);
        List<PropertySelector> requested = List.of(connector.requestedSelector, charge.requestedSelector,
                voltage.requestedSelector, current.requestedSelector);
        EvccApiChannel.acceptReadBatch(EvccApiChannel.epochForTest(), null, requested,
                List.of(voltage, current, charge, connector), 4000, true);
        assertEquals(40, EvccApiChannel.boschChargingWork().powerKw, 0);
        assertEquals(4000, EvccApiChannel.lastUpdatedMs());
        EvccApiChannel.acceptReadBatch(EvccApiChannel.epochForTest(), null, requested,
                List.of(voltage, current, connector), 5000, true);
        assertNull(EvccApiChannel.boschChargingWork()); // Missing state cannot reuse the previous batch's state.
    }

    @Test public void normalizesOnlyVerifiedFieldsAndNeverFallsThroughToE245() {
        accept(SOC, 43);
        assertEquals(43, CarSignals.value(CarSignals.Q.SOC_DISPLAY), 0);
        assertFalse(CarSignals.get(CarSignals.Q.SOC_BMS).known());
        accept("SENSOR_TYPE_CAR_SPEED", 10);
        assertEquals(36, CarSignals.value(CarSignals.Q.SPEED), 1e-6);
        accept("SENSOR_TYPE_GEAR", 2097696);
        assertEquals(8, CarSignals.value(CarSignals.Q.GEAR), 0);
        EvccApiChannel.acceptRecord(record("CHARGE_FUNC_CHARGING_PLUG_STATE", 605225489, "Enum", true, 1), 2000);
        assertEquals(0, EvccApiChannel.scalar(BoschBatterySignals.CONNECTOR_STATE, 0, 4), 0);
        accept("SENSOR_TYPE_ODOMETER", 12000);
        assertEquals(12000, CarSignals.value(CarSignals.Q.ODOMETER), 0);
        accept("SENSOR_TYPE_ENDURANCE_MILEAGE_EV", 54);
        accept("SENSOR_TYPE_ENDURANCE_MILEAGE_FUEL", 127);
        assertEquals(54, EvccApiChannel.scalar(VehicleBatteryReader.EV_RANGE_KM, 0, 1500), 0);
        assertEquals(127, EvccApiChannel.scalar(VehicleBatteryReader.FUEL_RANGE_KM, 0, 2000), 0);
        assertNull(EvccApiChannel.scalar(VehicleBatteryReader.RANGE_KM, 0, 3000)); // Combined range never shadows EV.
        accept("HYBRID_FUNC_BATTERY_SOC", .85);
        assertEquals(43, CarSignals.value(CarSignals.Q.SOC_DISPLAY), 0);
        VhalStream.floats().put(VehicleBatteryReader.BATT_VOLTAGE_V, 333f);
        assertNull(EvccApiChannel.scalar(VehicleBatteryReader.BATT_VOLTAGE_V, 0, 1000));
        EvccApiChannel.setModeForTest(EvccApiChannel.Mode.NATIVE, EvccApiChannel.State.DISABLED);
        assertFalse(CarSignals.get(CarSignals.Q.SOC_DISPLAY).known());
    }

    @Test public void refusesWrongSourceAreaOrIdentityEvenWithMatchingRequest() {
        PropertyRecord good = record(SOC, 43, "INT32", true, 1);
        PropertyDescriptor wrongArea = new PropertyDescriptor(Source.ADAPT_API, 123, "", Collections.emptyList(), "", SOC,
                null, "", "", 1, "", "INT32", "R", "", Collections.emptyList(), null, 1);
        EvccApiChannel.acceptRecord(new PropertyRecord("", good.requestedSelector, Source.ADAPT_API, wrongArea,
                good.value, Status.AVAILABLE, "", Collections.emptyList()), 2000);
        assertFalse(CarSignals.get(CarSignals.Q.SOC_DISPLAY).known());
        EvccApiChannel.acceptRecord(new PropertyRecord("", good.requestedSelector, Source.CAPI, good.descriptor,
                good.value, Status.AVAILABLE, "", Collections.emptyList()), 2000);
        assertFalse(CarSignals.get(CarSignals.Q.SOC_DISPLAY).known());
        PropertyRecord hold = record("HYBRID_FUNC_BATTERY_SOC", 85, "INT32", true, 1);
        EvccApiChannel.acceptRecord(new PropertyRecord("", good.requestedSelector, Source.ADAPT_API, hold.descriptor,
                hold.value, Status.AVAILABLE, "", Collections.emptyList()), 2000);
        assertFalse(CarSignals.get(CarSignals.Q.SOC_DISPLAY).known());
    }

    @Test public void invalidOrOpaqueValuesClearTheirPriorReading() {
        accept(SOC, 43);
        EvccApiChannel.acceptRecord(record(SOC, 44, "BYTES", true, 1), 3000);
        assertFalse(CarSignals.get(CarSignals.Q.SOC_DISPLAY).known());
        accept(SOC, 43);
        EvccApiChannel.acceptRecord(record(SOC, 44, "INT32", false, 1), 3000);
        assertFalse(CarSignals.get(CarSignals.Q.SOC_DISPLAY).known());
        accept(SOC, 430);
        assertFalse(CarSignals.get(CarSignals.Q.SOC_DISPLAY).known());
        accept(SOC, 0);
        assertEquals(0, CarSignals.value(CarSignals.Q.SOC_DISPLAY), 0); // Valid zero is distinct from uninitialized.
    }

    @Test public void disconnectAndGenerationChangesDropOldValuesAndLateCallbacks() {
        accept(SOC, 43);
        source(Status.UNAVAILABLE, 1);
        assertFalse(CarSignals.get(CarSignals.Q.SOC_DISPLAY).known());
        accept(SOC, 44);
        assertFalse(CarSignals.get(CarSignals.Q.SOC_DISPLAY).known());
        source(Status.AVAILABLE, 2);
        accept(SOC, 45);
        assertFalse(CarSignals.get(CarSignals.Q.SOC_DISPLAY).known());
        EvccApiChannel.acceptRecord(record(SOC, 46, "INT32", true, 2), 3000);
        assertEquals(46, CarSignals.value(CarSignals.Q.SOC_DISPLAY), 0);
        source(Status.PENDING, 2);
        assertFalse(CarSignals.get(CarSignals.Q.SOC_DISPLAY).known());
    }

    @Test public void forcedReadConfirmsUnchangedValuesButSourceHeartbeatDoesNot() {
        accept(SOC, 43);
        PropertyRecord unchanged = record(SOC, 43, "INT32", true, 1);
        EvccApiChannel.acceptReadBatch(EvccApiChannel.epochForTest(), null,
                List.of(unchanged.requestedSelector), List.of(unchanged), 5000, true);
        assertEquals(43, CarSignals.value(CarSignals.Q.SOC_DISPLAY), 0);
        assertEquals(5000, EvccApiChannel.lastUpdatedMs());
        EvccApiChannel.handleSourceState(0, new SourceState(Source.ADAPT_API, Status.AVAILABLE, "", 1, 9000));
        assertEquals(5000, EvccApiChannel.lastUpdatedMs());
    }

    @Test public void missingOrInvalidForcedReadClearsValueWithoutRefreshingItsReceipt() {
        accept(SOC, 43);
        PropertyRecord unavailable = record(SOC, 43, "INT32", false, 1);
        EvccApiChannel.acceptReadBatch(EvccApiChannel.epochForTest(), null,
                List.of(unavailable.requestedSelector), Collections.emptyList(), 5000, true);
        assertFalse(CarSignals.get(CarSignals.Q.SOC_DISPLAY).known());
        assertEquals(2000, EvccApiChannel.lastUpdatedMs());
        accept(SOC, 43);
        EvccApiChannel.acceptReadBatch(EvccApiChannel.epochForTest(), null,
                List.of(unavailable.requestedSelector), List.of(unavailable), 6000, true);
        assertFalse(CarSignals.get(CarSignals.Q.SOC_DISPLAY).known());
        assertEquals(2000, EvccApiChannel.lastUpdatedMs());
        accept("CHARGE_FUNC_HV_BATT_CHRG", 609223425);
        accept("CHARGE_FUNC_HV_BATT_CHRG", 609223424);
        assertNull(EvccApiChannel.scalar(BoschBatterySignals.CHARGE_STATE, 1, 9));
    }

    @Test public void delayedReadCannotRestoreAStoppedSession() throws Exception {
        accept(SOC, 43);
        PropertyRecord delayed = record(SOC, 44, "INT32", true, 1);
        long requestEpoch = EvccApiChannel.epochForTest();
        CountDownLatch entered = new CountDownLatch(1), completeRead = new CountDownLatch(1);
        Thread inFlight = new Thread(() -> {
            entered.countDown();
            try { completeRead.await(2, TimeUnit.SECONDS); }
            catch (InterruptedException e) { Thread.currentThread().interrupt(); return; }
            EvccApiChannel.acceptReadBatch(requestEpoch, null, List.of(delayed.requestedSelector),
                    List.of(delayed), 5000, true);
        });
        inFlight.start();
        try {
            assertTrue(entered.await(2, TimeUnit.SECONDS));
            EvccApiChannel.stop();
        } finally {
            completeRead.countDown();
            inFlight.join(2000);
        }
        assertFalse(inFlight.isAlive());
        assertFalse(CarSignals.get(CarSignals.Q.SOC_DISPLAY).known());
        assertEquals(0, EvccApiChannel.lastUpdatedMs());
    }

    @Test public void delayedReadCannotCrossModeOrSourceGeneration() {
        PropertyRecord delayed = record(SOC, 44, "INT32", true, 1);
        long requestEpoch = EvccApiChannel.epochForTest();
        EvccApiChannel.setModeForTest(EvccApiChannel.Mode.NATIVE, EvccApiChannel.State.DISABLED);
        EvccApiChannel.acceptReadBatch(requestEpoch, null, List.of(delayed.requestedSelector), List.of(delayed), 5000, true);
        EvccApiChannel.setModeForTest(EvccApiChannel.Mode.EVCC, EvccApiChannel.State.CONNECTED);
        assertFalse(CarSignals.get(CarSignals.Q.SOC_DISPLAY).known());
        source(Status.AVAILABLE, 2);
        EvccApiChannel.acceptReadBatch(requestEpoch, null, List.of(delayed.requestedSelector), List.of(delayed), 5000, true);
        assertFalse(CarSignals.get(CarSignals.Q.SOC_DISPLAY).known());
        assertEquals(0, EvccApiChannel.lastUpdatedMs());
        source(Status.UNAVAILABLE, 2);
        PropertyRecord inactive = record(SOC, 45, "INT32", true, 2);
        EvccApiChannel.acceptReadBatch(requestEpoch, null, List.of(inactive.requestedSelector), List.of(inactive), 6000, true);
        assertFalse(CarSignals.get(CarSignals.Q.SOC_DISPLAY).known());
        assertEquals(0, EvccApiChannel.lastUpdatedMs());
    }

    @Test public void queuedSourceCallbacksCannotRollBackTheKnownGeneration() {
        accept(SOC, 43);
        source(Status.AVAILABLE, 2);
        source(Status.AVAILABLE, 1); // Queued before the generation-2 source query completed.
        accept(SOC, 44);
        assertFalse(CarSignals.get(CarSignals.Q.SOC_DISPLAY).known());
        EvccApiChannel.acceptRecord(record(SOC, 46, "INT32", true, 2), 3000);
        assertEquals(46, CarSignals.value(CarSignals.Q.SOC_DISPLAY), 0);
        source(Status.UNAVAILABLE, 1); // An old disconnect also cannot clear the newer reading.
        assertEquals(46, CarSignals.value(CarSignals.Q.SOC_DISPLAY), 0);
        assertEquals(3000, EvccApiChannel.lastUpdatedMs());
        source(Status.UNAVAILABLE, 2); // A current-generation disconnect still clears immediately.
        assertFalse(CarSignals.get(CarSignals.Q.SOC_DISPLAY).known());
    }
}
