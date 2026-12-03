package com.catfish.battery;

import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import static org.junit.Assert.*;

/** Known electrical readings remain visible without inventing current direction or internal pack data. */
public class BasicPackReadingsTest {
    @Before public void setup() { I18n.setZh(false); VehicleProfile.setDetectedModel(VehicleProfile.Model.G733); }
    @After public void cleanup() { VehicleProfile.reset(); I18n.setZh(false); }

    private JSONObject live(double current) throws Exception {
        return new JSONObject().put("streamConnected",true).put("soc",52)
                .put("battVoltageV",400).put("battCurrentA",current);
    }

    @Test public void bothCurrentSignsKeepMeasuredAmpsAndShowOnlyPowerMagnitude() throws Exception {
        for(var model:new VehicleProfile.Model[]{VehicleProfile.Model.G733,VehicleProfile.Model.G636}) {
            VehicleProfile.setDetectedModel(model);
            for(double amps:new double[]{-2.5,2.5}) {
                var d=new SchematicData(live(amps));
                assertEquals("400.0 V",d.packVoltage);
                assertEquals(amps<0?"−2.5 A":"2.5 A",d.packCurrent);
                assertEquals("1.0 kW",d.packPower);
                assertEquals(1,d.packKw,0);
                assertEquals("1.0",d.packKwText);
                assertEquals("Electrical power (absolute)",d.packPowerTitle);
                assertEquals("",d.powerState);
                assertFalse(d.powerIn);
                assertFalse(d.hvOn);
                assertFalse(d.charging);
                assertEquals(0,d.cellCount);
                assertEquals(0,d.temperatures.length);
            }
        }
        assertEquals("|400.0 V × −2.5 A| = 1.0 kW",SchematicReadings.powerLine(400,-2.5));
    }

    @Test public void actualZeroIsVisibleButMissingOrDisconnectedReadingsAreNotZero() throws Exception {
        var zero=new SchematicData(live(0));
        assertEquals("0.0 A",zero.packCurrent);
        assertEquals("0 W",zero.packPower);
        assertEquals("0.0",zero.packKwText);
        var partial=new SchematicData(live(2.5).put("battCurrentA",JSONObject.NULL));
        assertEquals("400.0 V",partial.packVoltage);
        assertEquals("--",partial.packCurrent);
        assertEquals("--",partial.packPower);
        var offline=new SchematicData(live(2.5).put("streamConnected",false));
        assertEquals("--",offline.packVoltage);
        assertEquals("--",offline.packCurrent);
        assertEquals("--",offline.packPower);
        assertTrue(Double.isNaN(offline.packKw));
    }

    @Test public void basicPackPresentationIsScopedAndOtherVehiclesRetainTheirPowerPresentation() throws Exception {
        for(var model:VehicleProfile.Model.values()) {
            VehicleProfile.reset();
            VehicleProfile.setDetectedModel(model);
            boolean basic=model==VehicleProfile.Model.G733 || model==VehicleProfile.Model.G636;
            assertEquals(model.name(),basic,VehicleProfile.showsBasicPackElectricalReadings());
            if(!basic) {
                var d=new SchematicData(live(-2.5));
                assertEquals(model.name(),"Pack power",d.packPowerTitle);
                assertEquals(model.name(),"−1.0",d.packKwText);
                assertFalse(model.name(),d.powerLine.startsWith("|"));
            }
        }
        for(var model:new VehicleProfile.Model[]{VehicleProfile.Model.XINGYUAN,VehicleProfile.Model.LYNK_08,
                VehicleProfile.Model.GALAXY_E5,VehicleProfile.Model.STARSHIP_7_2025}) {
            VehicleProfile.reset();
            VehicleProfile.setDetectedModel(model);
            assertFalse(VehicleProfile.showsBasicPackElectricalReadings());
            assertTrue(VehicleProfile.showsPackSchematic());
            assertEquals("400.0 V × 2.5 A = 1.0 kW IN",new SchematicData(live(-2.5)).powerLine);
        }
    }

    @Test public void knownDirectionRetainsExistingSignedPowerAndNewLabelHasChinese() throws Exception {
        I18n.setZh(true);
        assertEquals("电功率（绝对值）",new SchematicData(live(-2.5)).packPowerTitle);
        I18n.setZh(false);
        VehicleProfile.setDetectedModel(VehicleProfile.Model.GALAXY_E5);
        var d=new SchematicData(live(-2.5));
        assertEquals("1.0 kW IN",d.packPower);
        assertEquals(-1,d.packKw,0);
        assertEquals("−1.0",d.packKwText);
        assertEquals("Regen",d.powerState);
        assertTrue(d.powerIn);
        assertEquals("Pack power",d.packPowerTitle);
    }

    @Test public void reportedChargingPowerDoesNotAssignPackCurrentDirection() throws Exception {
        for(String kind:new String[]{"ac","dc"}) {
            var flow=new JSONObject().put("reportedChargingKind",kind).put("chargingWorkKw",7.5)
                    .put("obcV",400).put("obcA",-18.75);
            var d=new SchematicData(live(2.5).put("flow",flow));
            assertTrue(d.charging);
            assertEquals("dc".equals(kind),d.dcPlug);
            assertEquals("7.5 kW",d.chargePower);
            assertEquals("1.0 kW",d.packPower); // Independent pack V/I, not the charging-work meter.
            assertFalse(d.powerIn);
            assertFalse(d.hvOn);
            flow.put("reportedChargingKind",JSONObject.NULL).put("dx11ChargingKind","dc");
            var unavailable=new SchematicData(live(2.5).put("flow",flow));
            assertFalse(unavailable.charging);
            assertEquals("--",unavailable.chargePower);
        }
    }
}
