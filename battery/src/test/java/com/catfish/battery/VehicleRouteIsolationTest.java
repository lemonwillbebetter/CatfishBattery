package com.catfish.battery;

import static org.junit.Assert.*;
import com.catfish.battery.EvccApiProtocol.*;
import java.util.Collections;
import java.util.List;
import org.junit.After;
import org.junit.Test;

/** Cross-route regression checks for the Bosch / E22H merge. */
public class VehicleRouteIsolationTest {
    @After public void cleanup() {
        EvccApiChannel.resetForTest();
        VehicleProfile.reset();
        VhalStream.floats().clear();
        VhalStream.ints().clear();
        CarSignals.carGear = null;
        CarSignals.carCurrentGear = null;
    }

    private static void select(VehicleProfile.Model model) {
        EvccApiChannel.resetForTest();
        VehicleProfile.reset();
        VehicleProfile.setDetectedModel(model);
        EvccApiChannel.setModeForTest(EvccApiChannel.Mode.EVCC, EvccApiChannel.State.CONNECTED);
        for (String source : new String[]{Source.ADAPT_API, Source.CAPI})
            EvccApiChannel.handleSourceState(0, new SourceState(source, Status.AVAILABLE, "", 1, 1000));
    }

    private static PropertyRecord record(String source, int id, String name, int area, String dataType, Value value) {
        PropertySelector selector = Source.ADAPT_API.equals(source)
                ? new PropertySelector(null, name, source, area, null)
                : new PropertySelector(id & 0xFFFF_FFFFL, "", source, area, null);
        PropertyDescriptor descriptor = new PropertyDescriptor(source, id & 0xFFFF_FFFFL, "", Collections.emptyList(), "", name,
                null, "", "", area, "", dataType, "R", "", Collections.emptyList(), null, 1);
        return new PropertyRecord("", selector, source, descriptor, value, Status.OK, "", Collections.emptyList());
    }

    private static Value number(double number) {
        return new Value(ValueType.DOUBLE, null, null, number, null, null, "", true, Status.AVAILABLE, 1000);
    }

    private static Value bytes(String bytes) {
        return new Value(ValueType.STRING, bytes, null, null, null, bytes, bytes, true, Status.AVAILABLE, 1000);
    }

    @Test public void capabilitiesKeepBoschUnknownAndE22hVerifiedWithoutNativeFallback() {
        for (VehicleProfile.Model model : new VehicleProfile.Model[]{VehicleProfile.Model.G733, VehicleProfile.Model.G636}) {
            select(model);
            assertEquals(VehicleProfile.Route.BOSCH_EVCC, VehicleProfile.route());
            assertTrue(VehicleProfile.usesEvccOnlySignals());
            assertFalse(VehicleProfile.hasNativeGrpcStreams());
            assertFalse(VehicleProfile.hasNativeCanStream());
            assertFalse(VehicleProfile.hasNativeCarPropertyReadings());
            assertFalse(VehicleProfile.hasVerifiedCurrentDirection());
            assertFalse(VehicleProfile.usesEnergyDistributionThermalLoads());
            assertTrue(VehicleProfile.showsCellsView()); // Empty-state entry remains accessible.
            assertFalse(VehicleProfile.showsHealthPage());
        }
        select(VehicleProfile.Model.XINGYUAN);
        assertEquals(VehicleProfile.Route.E22H, VehicleProfile.route());
        assertTrue(VehicleProfile.usesEvccOnlySignals());
        assertFalse(VehicleProfile.hasNativeGrpcStreams());
        assertFalse(VehicleProfile.hasNativeCanStream());
        assertFalse(VehicleProfile.hasNativeCarPropertyReadings());
        assertTrue(VehicleProfile.hasVerifiedCurrentDirection());
        assertFalse(VehicleProfile.showsCellsView());
        assertFalse(VehicleProfile.usesEnergyDistributionThermalLoads());
        select(VehicleProfile.Model.LYNK_08);
        assertFalse(VehicleProfile.showsCellsView());
        select(VehicleProfile.Model.GALAXY_E5);
        assertTrue(VehicleProfile.hasNativeGrpcStreams());
        assertTrue(VehicleProfile.hasNativeCanStream());
        assertTrue(VehicleProfile.showsCellsView());
        select(VehicleProfile.Model.STARSHIP_7);
        assertTrue(VehicleProfile.usesEnergyDistributionThermalLoads());
    }

    @Test public void wrongManualProfileNeverStartsAnotherVehiclesNativeRoute() {
        for (VehicleProfile.Model actual : new VehicleProfile.Model[]{VehicleProfile.Model.G733,
                VehicleProfile.Model.G636, VehicleProfile.Model.XINGYUAN}) {
            select(actual);
            VehicleProfile.setManual(VehicleProfile.Model.GALAXY_E5);
            assertEquals(VehicleProfile.Route.UNMATCHED, VehicleProfile.route());
            assertTrue(VehicleProfile.usesEvccOnlySignals());
            assertFalse(VehicleProfile.hasNativeGrpcStreams());
            assertFalse(VehicleProfile.hasNativeCanStream());
            assertFalse(VehicleProfile.hasVerifiedCurrentDirection());
            assertTrue(EvccApiChannel.buildSelectors(Collections.emptyList()).isEmpty());
        }
    }

    @Test public void sameCanonicalKeysRemainScopedToDifferentPhysicalSources() {
        PropertyRecord boschSoc = record(Source.ADAPT_API, 123, "SETTING_FUNC_HV_BATT_EGY_SOC", 0, "INT32", number(53));
        PropertyRecord e22hSoc = record(Source.CAPI, E22hCapiSignals.PROP_SOC, "INFO_ID_BMSH_BATTSOC", 0, "Float", number(79.3));
        select(VehicleProfile.Model.G733);
        EvccApiChannel.acceptRecord(e22hSoc, 2000);
        assertFalse(CarSignals.get(CarSignals.Q.SOC_DISPLAY).known());
        EvccApiChannel.acceptRecord(boschSoc, 2000);
        assertEquals(53, CarSignals.value(CarSignals.Q.SOC_DISPLAY), 0);
        EvccApiChannel.acceptRecord(record(Source.ADAPT_API, 124, "SENSOR_TYPE_CAR_SPEED", 0, "Float", number(10)), 2000);
        assertEquals(36, CarSignals.value(CarSignals.Q.SPEED), 0);
        select(VehicleProfile.Model.XINGYUAN);
        EvccApiChannel.acceptRecord(boschSoc, 2000);
        assertFalse(CarSignals.get(CarSignals.Q.SOC_DISPLAY).known());
        EvccApiChannel.acceptRecord(e22hSoc, 2000);
        assertEquals(79.3, CarSignals.value(CarSignals.Q.SOC_DISPLAY), 1e-6);
        EvccApiChannel.acceptRecord(record(Source.CAPI, E22hCapiSignals.PROP_SPEED, "PERF_VEHICLE_SPEED", 0, "Float", number(10)), 2000);
        assertEquals(10, CarSignals.value(CarSignals.Q.SPEED), 0);
    }

    @Test public void selectorAreaAndRawPacketRulesRemainRouteSpecific() {
        List<SourceState> sources = List.of(new SourceState(Source.ADAPT_API, Status.AVAILABLE, "", 1, 1000),
                new SourceState(Source.CAPI, Status.AVAILABLE, "", 1, 1000));
        select(VehicleProfile.Model.G733);
        List<PropertySelector> bosch = EvccApiChannel.buildSelectors(sources);
        assertEquals(BoschBatterySignals.SIGNALS.size(), bosch.size());
        for (PropertySelector selector : bosch) {
            assertTrue(Source.ADAPT_API.equals(selector.source) || Source.CAPI.equals(selector.source));
            assertEquals(Integer.valueOf(0), selector.areaId);
            assertNull(selector.id);
        }
        PropertyRecord current = record(Source.CAPI, E22hCapiSignals.PROP_BATT_CURR, "INFO_ID_BMSH_BATTCURR",
                E22hCapiSignals.AREA_ECARX_BYTES, "Bytes", bytes("[38, 19]"));
        EvccApiChannel.acceptRecord(current, 2000);
        assertNull(EvccApiChannel.scalar(VehicleBatteryReader.BATT_CURRENT_A, -600, 600));

        select(VehicleProfile.Model.XINGYUAN);
        List<PropertySelector> e22h = EvccApiChannel.buildSelectors(sources);
        assertTrue(e22h.stream().allMatch(selector -> Source.CAPI.equals(selector.source)));
        assertTrue(e22h.contains(E22hCapiSignals.byPropId(E22hCapiSignals.PROP_BATT_CURR).selector));
        assertTrue(e22h.contains(E22hCapiSignals.byPropId(E22hCapiSignals.PROP_OBC_CC).fallbackSelector));
        EvccApiChannel.acceptRecord(current, 2000);
        assertEquals(-9.8, EvccApiChannel.scalar(VehicleBatteryReader.BATT_CURRENT_A, -600, 600), 1e-6);
        EvccApiChannel.acceptRecord(record(Source.CAPI, E22hCapiSignals.PROP_BATT_CURR, "INFO_ID_BMSH_BATTCURR",
                0, "Bytes", bytes("[162, 19]")), 3000);
        assertEquals(-9.8, EvccApiChannel.scalar(VehicleBatteryReader.BATT_CURRENT_A, -600, 600), 1e-6);
    }

    @Test public void readerNeverUsesAnE245CacheForEitherEvccOnlyRoute() {
        VhalStream.floats().put(VehicleBatteryReader.BATT_VOLTAGE_V, 333f);
        for (VehicleProfile.Model model : new VehicleProfile.Model[]{VehicleProfile.Model.G733, VehicleProfile.Model.XINGYUAN}) {
            select(model);
            VehicleBatteryReader reader = new VehicleBatteryReader(null);
            try {
                assertNull(reader.nativeScalar(VehicleBatteryReader.BATT_VOLTAGE_V, 1, 1000));
                assertNull(reader.read().battVoltageV);
            } finally { reader.close(); }
        }
    }
}
