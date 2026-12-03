package com.catfish.battery;

import static org.junit.Assert.*;
import org.junit.After;
import org.junit.Test;

public class BoschBatterySignalsTest {
    @After public void cleanup() { VehicleProfile.reset(); }

    @Test public void identifiesOnlyExactModelsAndKeepsTheirProtocolIsolated() {
        assertEquals(VehicleProfile.Model.G733, VehicleProfile.detectModel("G733", "ecarx", null));
        assertEquals(VehicleProfile.Model.G636, VehicleProfile.detectModel("G636", "ecarx", null));
        assertEquals(VehicleProfile.Model.GENERIC, VehicleProfile.detectModel("G733-pro", "ecarx", null));
        assertEquals(VehicleProfile.Model.GENERIC, VehicleProfile.detectModel("other", "ecarx", null));
        assertNull(VehiclePlatform.of("ecarx"));
        for (VehicleProfile.Model model : new VehicleProfile.Model[]{VehicleProfile.Model.G733, VehicleProfile.Model.G636}) {
            VehicleProfile.setDetectedModel(model);
            assertTrue(VehicleProfile.usesBoschSignals());
            assertTrue(VehicleProfile.usesEvccOnlySignals());
            assertFalse(VehicleProfile.usesE245Protocols());
            assertFalse(VehicleProfile.hasNativeCanStream());
            assertFalse(VehicleProfile.hasNativeCarPropertyReadings());
            assertFalse(VehicleProfile.becmSohReadable());
            assertFalse(VehicleProfile.hasVerifiedCurrentDirection());
            assertFalse(VehicleProfile.hasLfpReference());
            assertEquals(0, VehicleProfile.cellCount());
            assertEquals(0, VehicleProfile.sensorCount());
            assertEquals(VehicleProfile.Route.UNMATCHED, VehicleProfile.routeFor(model, VehicleProfile.Model.GALAXY_E5));
        }
        VehicleProfile.setDetectedModel(VehicleProfile.Model.GALAXY_E5);
        assertTrue(VehicleProfile.usesE245Protocols());
        assertTrue(VehicleProfile.hasNativeCanStream());
    }

    @Test public void convertsOemGearEnumsWithoutConfusingChargingIndication() {
        assertEquals(4, BoschBatterySignals.gear(2097712), 0);
        assertEquals(2, BoschBatterySignals.gear(2097728), 0);
        assertEquals(1, BoschBatterySignals.gear(2097680), 0);
        assertEquals(8, BoschBatterySignals.gear(2097696), 0);
        for (double invalid : new double[]{-1, 0, 4, 609225729, 2097712.1, Double.NaN})
            assertTrue(Double.isNaN(BoschBatterySignals.gear(invalid)));
    }

    @Test public void electricalBindingsRemainExactAndRejectUnconvertedAliases() {
        assertNotNull(BoschBatterySignals.match(EvccApiProtocol.Source.CAPI, "CLUSTER_CHARGE_HVBATTUDC", 0));
        assertNotNull(BoschBatterySignals.match(EvccApiProtocol.Source.CAPI, "CLUSTER_CHARGE_HVBATTIDC1", 0));
        assertNull(BoschBatterySignals.match(EvccApiProtocol.Source.CAPI, "CLUSTER_CHARGE_HVBATTIDC1", 1));
        assertNull(BoschBatterySignals.match(EvccApiProtocol.Source.AUTO, "CLUSTER_CHARGE_HVBATTIDC1", 0));
        assertNull(BoschBatterySignals.match(EvccApiProtocol.Source.VEHICLE_AIDL, "HvBattIDc1", 0));
        assertNull(BoschBatterySignals.match(EvccApiProtocol.Source.VEHICLE_AIDL, "pavehcharghvbattidc1", 0));
        assertNull(BoschBatterySignals.match(EvccApiProtocol.Source.ADAPT_API, "HYBRID_FUNC_BATTERY_SOC", 0));
        assertNull(BoschBatterySignals.match(EvccApiProtocol.Source.ADAPT_API, "SENSOR_TYPE_FUEL_LEVEL", 0));
    }

    @Test public void decodesSharedRawElectricalContractAndPreservesZeroAndResolution() {
        assertEquals(328, BoschBatterySignals.packVoltage(1312), 0);
        assertEquals(328.25, BoschBatterySignals.packVoltage(1313), 0);
        assertEquals(0, BoschBatterySignals.packVoltage(0), 0);
        assertEquals(511, BoschBatterySignals.packVoltage(2044), 0);
        assertEquals(.6, BoschBatterySignals.packCurrent(16386), 1e-12);
        assertEquals(-.1, BoschBatterySignals.packCurrent(16379), 1e-12);
        assertEquals(0, BoschBatterySignals.packCurrent(16380), 0);
        assertEquals(-1000, BoschBatterySignals.packCurrent(6380), 0);
        assertEquals(1000, BoschBatterySignals.packCurrent(26380), 0);
        for (double bad : new double[]{-1, .5, 2045, 2046, 2047, 2048, Float.MIN_VALUE,
                Double.MIN_VALUE, Double.NaN, Double.POSITIVE_INFINITY})
            assertTrue("voltage raw " + bad, Double.isNaN(BoschBatterySignals.packVoltage(bad)));
        for (double bad : new double[]{-1, 0, 6379, 26381, 32767, 32768, 16380.1, Float.MIN_VALUE,
                Double.MIN_VALUE, Double.NaN, Double.NEGATIVE_INFINITY})
            assertTrue("current raw " + bad, Double.isNaN(BoschBatterySignals.packCurrent(bad)));
    }

    @Test public void powerIsOnlyAnUnsignedMagnitudeAndMissingInputsStayUnknown() {
        assertEquals(.1968, BoschBatterySignals.powerMagnitudeKw(328d, .6d), 1e-12);
        assertEquals(.1968, BoschBatterySignals.powerMagnitudeKw(328d, -.6d), 1e-12);
        assertEquals(0, BoschBatterySignals.powerMagnitudeKw(328d, 0d), 0);
        assertNull(BoschBatterySignals.powerMagnitudeKw(null, .6d));
        assertNull(BoschBatterySignals.powerMagnitudeKw(328d, null));
        assertNull(BoschBatterySignals.powerMagnitudeKw(Double.NaN, 1d));
        assertNull(BoschBatterySignals.powerMagnitudeKw(512d, 1d));
        assertNull(BoschBatterySignals.powerMagnitudeKw(328d, 1001d));
        VehicleProfile.setDetectedModel(VehicleProfile.Model.G733);
        assertFalse(VehicleProfile.hasVerifiedCurrentDirection());
        assertNull(BoschBatterySignals.chargingKind(null, null));
    }

    @Test public void connectorDoesNotProveChargingAndUnknownEnumsRemainUnknown() {
        assertEquals(0, BoschBatterySignals.connector(605225489), 0);
        assertEquals(1, BoschBatterySignals.connector(605225490), 0);
        assertEquals(2, BoschBatterySignals.connector(605225491), 0);
        assertTrue(Double.isNaN(BoschBatterySignals.connector(605225496)));
        assertTrue(Double.isNaN(BoschBatterySignals.chargeState(609223424)));
        assertTrue(Double.isNaN(BoschBatterySignals.chargeState(609223434)));
        assertNull(BoschBatterySignals.chargingKind(null, 1d));
        assertNull(BoschBatterySignals.chargingKind(null, 2d));
        assertEquals("", BoschBatterySignals.chargingKind(null, 0d));
        assertEquals("ac", BoschBatterySignals.chargingKind(1d, 1d));
        assertEquals("dc", BoschBatterySignals.chargingKind(2d, 2d));
        assertEquals("ac", BoschBatterySignals.chargingKind(2d, 1d));
        assertNull(BoschBatterySignals.chargingKind(2d, null));
        assertNull(BoschBatterySignals.chargingKind(2d, 4d));
        assertNull(BoschBatterySignals.chargingKind(1d, 0d));
        assertEquals("", BoschBatterySignals.chargingKind(6d, 1d));
        assertNull(BoschBatterySignals.chargingKind(8d, 1d));
    }

    @Test public void chargingWorkRequiresValidStateAndKeepsChargerCurrentSeparate() throws Exception {
        BoschBatterySignals.ChargingWork ac = BoschBatterySignals.chargingWork(1d, 1d, 230d, -16d);
        assertNotNull(ac);
        assertEquals("ac", ac.kind);
        assertEquals(-16, ac.current, 0);
        assertEquals(3.68, ac.powerKw, 1e-12);
        org.json.JSONObject acFlow = new org.json.JSONObject(VehicleBatteryReader.boschFlowJson(1d, 1d, ac));
        assertEquals(-16, acFlow.getDouble("obcA"), 0);
        assertEquals(3.68, acFlow.getDouble("chargingWorkKw"), 1e-12);
        BoschBatterySignals.ChargingWork dc = BoschBatterySignals.chargingWork(2d, 2d, 400d, -100d);
        org.json.JSONObject dcFlow = new org.json.JSONObject(VehicleBatteryReader.boschFlowJson(2d, 2d, dc));
        assertEquals(40, dcFlow.getDouble("chargingWorkKw"), 0);
        assertFalse(dcFlow.has("obcV"));
        assertFalse(dcFlow.has("obcA"));
        assertEquals(0, BoschBatterySignals.chargingWork(1d, 1d, 230d, 0d).powerKw, 0);
        for (Double connector : new Double[]{null, 0d, 3d, 4d})
            assertNull(BoschBatterySignals.chargingWork(connector, 1d, 230d, 16d));
        for (Double charge : new Double[]{null, 0d, 1.5d, 6d, 7d, 8d, 9d, Double.NaN})
            assertNull(BoschBatterySignals.chargingWork(1d, charge, 230d, 16d));
        for (Double voltage : new Double[]{null, 0d, 49d, 1001d, Double.NaN})
            assertNull(BoschBatterySignals.chargingWork(1d, 1d, voltage, -200d));
        for (Double current : new Double[]{null, 1001d, -1001d, (double) Float.MIN_VALUE, Double.MIN_VALUE, Double.NaN})
            assertNull(BoschBatterySignals.chargingWork(1d, 1d, 230d, current));
        assertNull(BoschBatterySignals.chargingWork(2d, 2d, 1000d, 401d));
    }

    @Test public void missingValueSentinelsNeverBecomePhysicalZero() {
        for (String name : new String[]{"SETTING_FUNC_HV_BATT_EGY_SOC", "SENSOR_TYPE_CAR_SPEED",
                "SENSOR_TYPE_ODOMETER", "SENSOR_TYPE_ENDURANCE_MILEAGE_EV", "SENSOR_TYPE_ENDURANCE_MILEAGE_FUEL"}) {
            BoschBatterySignals.Signal signal = BoschBatterySignals.match(EvccApiProtocol.Source.ADAPT_API, name, 0);
            assertNotNull(signal);
            for (double invalid : new double[]{Float.MIN_VALUE, Double.MIN_VALUE, -Float.MIN_VALUE,
                    Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY, signal.high + 1, signal.low - 1}) {
                assertTrue(name + " accepted " + invalid, Double.isNaN(signal.canonical(invalid)));
            }
            assertEquals(name, 0, signal.canonical(0), 0);
        }
    }

    @Test public void snapshotLabelsPreserveKnownAndUnavailableStates() throws Exception {
        org.json.JSONObject charging = new org.json.JSONObject(VehicleBatteryReader.boschFlowJson(2d, 2d));
        assertEquals("DC connected", charging.getString("connectorLabel"));
        assertEquals("Quick charging", charging.getString("chargeStateLabel"));
        assertEquals("dc", charging.getString("reportedChargingKind"));
        org.json.JSONObject disconnected = new org.json.JSONObject(VehicleBatteryReader.boschFlowJson(0d, null));
        assertEquals("Disconnected", disconnected.getString("connectorLabel"));
        assertTrue(disconnected.isNull("chargeStateLabel"));
        assertEquals("", disconnected.getString("reportedChargingKind"));
        org.json.JSONObject unavailable = new org.json.JSONObject(VehicleBatteryReader.boschFlowJson(null, null));
        assertTrue(unavailable.isNull("connectorLabel"));
        assertTrue(unavailable.isNull("chargeStateLabel"));
        assertTrue(unavailable.isNull("reportedChargingKind"));
        assertFalse(charging.has("obcV"));
        assertFalse(charging.has("obcA"));
        assertNull(BoschBatterySignals.chargeStateLabel(0));
        assertNull(BoschBatterySignals.chargeStateLabel(1.5));
    }
}
