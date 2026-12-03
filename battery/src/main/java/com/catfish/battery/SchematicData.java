package com.catfish.battery;

import java.util.Arrays;
import org.json.JSONArray;
import org.json.JSONObject;

/** Snapshot of the source readings used by the schematic. */
final class SchematicData {
    final double[] cells, temperatures, shares;
    final String[] loadPower, sensorReadings;
    final SchematicReadings.Band[] cellBands, sensorBands;
    final SchematicReadings.Cells extremes;
    final boolean hvOn, dcOn, plugged, dcPlug, charging, streamLive;
    final String soc, soh, packPower, packVoltage, packCurrent, packPowerTitle, range, packVA, loadsTitle, dcState, dcHigh, dcLow, dcInPower, dcOutPower, dcEfficiency,
            dcInVA, dcOutVA, lvVoltNote,
            lvSoc, lvVoltage, lvState, chargePower, chargeNote,
            kicker, powerLine, chargeTitle, chargeEta, socTarget, chargeAdded, inletName, inletValue;
    final int inlet;
    final double socProgress, socShare, dcdcPowerW, chargerPowerW;
    final SchematicReadings.Band lvBand;
    final boolean powerIn;
    // Optional live hybrid / trip / environment telemetry (empty / NaN on BEVs without these properties)
    final double combinedRangeKm, fuelRangeKm, fuelPct, tripAvgElc, tripDistanceKm;
    final double energyDrivingPct, energyClimatePct, energyBatteryPct, energyOtherPct;
    final double cabinTempC, ambientTempC;
    final String driveModeBadge, safetyLabel;
    final boolean hasHybridEnv;
    /** Drawn at all: the SOH beside the SOC, the 12 V battery's SOC (with its battery), each range view. */
    final boolean showSoh = !VehicleProfile.bmsDetailNotReported(), showLvSoc = !VehicleProfile.lvSocNotReported();
    final boolean[] rangeShown = {true,true,true};
    /** The loads rows drawn (motor, cabin climate, battery thermal, other). */
    final boolean[] loadShown;
    // swipe card pages: range and energy, pack power, extremes ("--" / NaN / 0 when unknown)
    final String rangeKm, energyLeft, packKwText, powerState, highCellV;
    /** The range card's three views (RANGE_RATED_VIEW, RANGE_DYNAMIC_VIEW, RANGE_REAL_VIEW): value, the note under it. */
    final String[] rangeValues = new String[3], rangeNotes = new String[3];
    /** Per view, the right half of the range card: the full-charge range, its note, and range now / full (NaN: no bar). */
    final String[] rangeFull = new String[3], rangeFullNotes = new String[3];
    final double[] rangeShare = new double[3];
    /** The view the car's own display mode matches, shown until the driver picks one. */
    final int rangeAuto;
    static final int RANGE_RATED_VIEW = 0, RANGE_DYNAMIC_VIEW = 1, RANGE_REAL_VIEW = 2;
    final double energyShare, packKw;
    final int highCell, hotSensor, coolSensor; // cell 1..cellCount, sensor 1-12, 0 = unknown
    /** Cells in this pack (116 / 118 / 134 ...), from the reader's detected pack; 118 when unknown. */
    final int cellCount;
    final boolean sohReading;
    /** energyLeft is the SOC x the detected pack's usable energy: the car does not report it (Galaxy E5). */
    final boolean energyEstimated;
    /** Under the energy left: only when it is an estimate from the SOC; empty for the car's own reading. */
    final String energyNote;
    /** Nominal pack voltage class next to "HV pack": "400 V" (all supported packs run 360-460 V). */
    final String packTag; // BECM DID 496D read in progress: the view shows a spinner in place of the value
    final boolean namedSensors;
    /** The 12 V battery's SOC as 0..1 for its glyph; NaN when unknown. */
    final double lvSocShare;

    SchematicData(JSONObject data) {
        boolean live = data != null && Boolean.TRUE.equals(data.opt("streamConnected"));
        streamLive = live;
        JSONObject flow = live ? data.optJSONObject("flow") : null;
        JSONObject current = live ? data : null;
        JSONObject hy = live ? data.optJSONObject("hybrid") : null;
        cellCount = cellCount(data);
        cells = samples(data,"cells","cell","millivolts",cellCount,2000,5000);
        int sensors = CellsModel.sensorCount(current);
        temperatures = samples(current,"cellTemps","sensor","tempC",sensors,-40,120);
        // the twelve anchors carry the places of the 12-sensor packs (EX5, Galaxy E5); another pack shows S1..S12 only
        namedSensors = VehicleProfile.hasEx5PackDrawing() && sensors == CellsModel.SENSORS;
        extremes = SchematicReadings.Cells.of(cells);
        cellBands = new SchematicReadings.Band[cells.length];
        for (int i = 0; i < cells.length; i++) {
            cellBands[i] = SchematicReadings.cellBand(cells[i],extremes.median());
        }
        sensorReadings = new String[temperatures.length];
        sensorBands = new SchematicReadings.Band[temperatures.length];
        for (int i = 0; i < temperatures.length; i++) {
            sensorReadings[i] = UiFormat.fixed(temperatures[i],0,"°");
            sensorBands[i] = SchematicReadings.sensorBand(temperatures[i]);
        }
        double volts = number(current,"battVoltageV",0,1000);
        double amps = number(current,"battCurrentA",-1000,1000);
        double watts = volts * amps;
        boolean knownDirection = VehicleProfile.hasVerifiedCurrentDirection();
        boolean basicElectricals = VehicleProfile.showsBasicPackElectricalReadings();
        boolean into = knownDirection && amps < -.5, out = knownDirection && amps > .5;
        inlet = SchematicReadings.inlet(data);
        boolean reportedCharge = inlet == SchematicReadings.INLET_AC || inlet == SchematicReadings.INLET_DC;
        String chargingKind = SchematicReadings.chargingKind(flow);
        dcPlug = "dc".equals(chargingKind) || (!knownDirection ? inlet == SchematicReadings.INLET_DC : plugged(number(flow,"dcHandle",0,5)));
        plugged = reportedCharge || (knownDirection && (dcPlug || plugged(number(flow,"obcHandle",0,11))));
        charging = !knownDirection ? reportedCharge : ("dc".equals(chargingKind) || "ac".equals(chargingKind) || (plugged && into));
        hvOn = out || into && !plugged;
        Object dcdcOn = current == null ? null : current.opt("dcdcOn");
        dcOn = Boolean.TRUE.equals(dcdcOn);
        double lv = number(current,"lvBatteryV",6,20);
        double low = number(current,"dcdcLoA",0,300);
        double converter = number(current,"dcdcW",0,10000);
        double derived = lv * low;
        double conv = Double.isFinite(converter) ? converter : derived;
        double isg = number(current,"isgVoltageV",0,1000) * number(current,"isgCurrentA",-1000,1000);
        double whl = number(flow,"whlMotW",-1_000_000,1_000_000);
        double motor = SchematicReadings.motorPower(isg, whl);
        double cabin = number(current,"cabinThermW",0,40000);
        double thermal = number(current,"battThermW",0,40000);
        // a car that gives no cabin / battery thermal load (VehicleProfile.thermalPowerNotReported): those rows are left
        // out and "other" is what the motor and the DC-DC do not take
        boolean thermalGiven = !VehicleProfile.thermalPowerNotReported();
        loadShown = new boolean[] {true,thermalGiven,thermalGiven,true};
        double other = out ? Math.max(0,watts - motor - (thermalGiven ? cabin + thermal : 0) - conv) : Double.NaN;
        double[] loads = {motor,cabin,thermal,other};
        loadPower = new String[loads.length];
        shares = new double[loads.length];
        double sum = Arrays.stream(loads).map(SchematicReadings::knownLoad).sum()
                + SchematicReadings.knownLoad(conv);
        double denom = Math.max(out ? SchematicReadings.knownLoad(watts) : 0, sum);
        for (int i = 0; i < loads.length; i++) {
            loadPower[i] = UiFormat.power(loads[i]);
            shares[i] = denom > 0 ? SchematicReadings.knownLoad(loads[i]) / denom : 0;
        }
        double km = number(current,"rangeKm",0,1500);
        JSONObject health = data == null ? null : data.optJSONObject("soh");
        soh = SchematicReadings.soh(number(health,"pct",0,100),health == null ? null : health.optString("source",null));
        sohReading = health != null && "reading".equals(health.optString("state"));
        // the big SOC is the cluster's (the BMS SOC inside the BMS window); the BMS's own SOC goes next to the title
        JSONObject signals = current == null ? null : current.optJSONObject("signals");
        double shown = signalValue(signals,"SOC_DISPLAY",0,100), bmsSoc = signalValue(signals,"SOC_BMS",0,100);
        double shownSocVal = Double.isFinite(shown) ? shown : number(current,"soc",0,100);
        soc = UiFormat.fixed(shownSocVal,1,"%");
        socShare = Double.isFinite(shownSocVal) ? Math.max(0, Math.min(1, shownSocVal / 100.0)) : Double.NaN;
        dcdcPowerW = Double.isFinite(conv) ? conv : Double.NaN;
        lvSoc = UiFormat.fixed(number(current,"socRaw",0,100),0," %");
        lvSocShare = number(current,"socRaw",0,100) / 100;
        packPower = SchematicReadings.packPower(watts);
        packVoltage = UiFormat.fixed(volts,1," V");
        packCurrent = UiFormat.fixed(amps,1," A");
        packPowerTitle = I18n.t(basicElectricals ? "Electrical power (absolute)" : "Pack power");
        powerIn = into;
        range = Double.isFinite(km) ? "≈ " + UiFormat.fixed(km,0," km") : "";
        packTag = packTag(data) + (Double.isFinite(shown) && Double.isFinite(bmsSoc) ? " \u00b7 BMS " + UiFormat.fixed(bmsSoc,1," %") : "");
        packVA = packVoltage + " · " + packCurrent;
        double v2lW = number(flow,"v2lV",0,300) * number(flow,"v2lA",0,100);
        String unpluggedInput = SchematicReadings.unpluggedInputState(number(hy,"engineRpm",0,10000));
        loadsTitle = inlet == SchematicReadings.INLET_V2L ? I18n.t("Power out") + " \u00b7 V2L " + UiFormat.power(v2lW)
                : !knownDirection ? UiFormat.MISSING : I18n.t(into && !plugged ? unpluggedInput : out || charging ? "In use" : "Idle")
                + (hvOn && Double.isFinite(watts) ? " · " + UiFormat.power(Math.abs(watts)) : "");
        dcState = dcdcOn instanceof Boolean ? (dcOn ? "ON" : "OFF") : UiFormat.MISSING;
        lvState = dcdcOn instanceof Boolean ? (dcOn ? "charging" : "discharging") : UiFormat.MISSING;
        // each side as volts x amps: the pack into the converter, the converter into the 12 V system (fleet logs: the
        // ZCU's HvConvPwrAct sits between the two, about the input)
        double high = number(current,"dcdcHiA",0,50);
        dcHigh = UiFormat.fixed(high,1," A") + (Double.isFinite(volts * high) ? " · " + UiFormat.power(volts * high) : "");
        dcLow = UiFormat.fixed(low,1," A") + (Double.isFinite(derived) ? " · " + UiFormat.power(derived) : "");
        double in = volts * high;
        boolean zcuIn = !Double.isFinite(in) && Double.isFinite(converter);
        dcInPower = Double.isFinite(in) ? UiFormat.power(in) : zcuIn ? UiFormat.power(converter) : UiFormat.MISSING;
        dcOutPower = Double.isFinite(derived) ? UiFormat.power(derived) : UiFormat.MISSING;
        double efficiency = SchematicReadings.converterEfficiency(in, derived);
        dcEfficiency = Double.isFinite(efficiency) ? I18n.f("%d %% efficient",(int) Math.round(efficiency)) : "";
        dcInVA = zcuIn ? I18n.t("ZCU report") : UiFormat.fixed(volts,0," V") + " \u00b7 " + UiFormat.fixed(high,1," A");
        dcOutVA = UiFormat.fixed(lv,1," V") + " \u00b7 " + UiFormat.fixed(low,1," A");
        lvVoltNote = !(dcdcOn instanceof Boolean) ? UiFormat.MISSING : I18n.t(dcOn ? "held by the DC-DC" : "from the 12 V battery");
        lvVoltage = UiFormat.fixed(lv,1," V");
        lvBand = lv < 11.5 ? SchematicReadings.Band.DANGER : lv < 12 ? SchematicReadings.Band.WARN
                : dcOn && Double.isFinite(lv) ? SchematicReadings.Band.GOOD : SchematicReadings.Band.WAIT;
        double charger = dcPlug ? number(current,"dcChargeKw",0,400) * 1000
                : number(flow,"obcV",0,1000) * number(flow,"obcA",0,1000);
        // This optional power is already gated by a reported active charging state in the source adapter.
        // Its current sign is not assumed to match the pack's convention.
        double workPower = reportedCharge ? number(flow,"chargingWorkKw",0,400) : Double.NaN;
        if (Double.isFinite(workPower)) charger = workPower * 1000;
        chargePower = UiFormat.power(Double.isFinite(charger) ? charger : charging && knownDirection ? -watts : Double.NaN);
        double socNow = number(current,"soc",0,100), target = number(flow,"targetSoc",1,100);
        double eta = charging ? number(flow,"chargeEtaMin",0,1440) : Double.NaN;
        double chargerW = Double.isFinite(charger) ? charger : charging && knownDirection ? -watts : Double.NaN;
        chargerPowerW = chargerW;
        combinedRangeKm = number(hy, "combinedRangeKm", 0, 3000);
        fuelRangeKm = number(hy, "fuelRangeKm", 0, 2000);
        fuelPct = number(hy, "fuelPct", 0, 100);
        tripAvgElc = number(hy, "tripAvgElc", 0, 200);
        tripDistanceKm = number(hy, "tripDistanceKm", 0, 1_000_000);
        energyDrivingPct = number(hy, "energyDrivingPct", 0, 100);
        energyClimatePct = number(hy, "energyClimatePct", 0, 100);
        energyBatteryPct = number(hy, "energyBatteryPct", 0, 100);
        energyOtherPct = number(hy, "energyOtherPct", 0, 100);
        cabinTempC = number(hy, "cabinTempC", -50, 100);
        ambientTempC = number(hy, "ambientTempC", -50, 100);
        double dm = number(hy, "driveMode", 0, 255);
        double apvpBm = number(hy, "apvpBatteryUsageMode", 1, 7);
        double vhalBm = number(hy, "hybridBatteryMode", 1, 10);
        String dmText = Double.isFinite(dm) ? I18n.t(Lynk08Vhal.driveModeLabel(dm)) : "";
        String bmText = Double.isFinite(apvpBm) ? I18n.t(Lynk08Vhal.apvpBatteryUsageLabel(apvpBm))
                : Double.isFinite(vhalBm) ? I18n.t(Lynk08Vhal.hybridBatteryModeLabel(vhalBm)) : "";
        driveModeBadge = !dmText.isEmpty() && !bmText.isEmpty() ? dmText + " \u00b7 " + bmText
                : !dmText.isEmpty() ? dmText : bmText;
        double run = number(hy, "thermalRunaway", 0, 10);
        double warn = number(hy, "batteryWarning", 1, 10);
        if (Double.isFinite(run) && Math.rint(run) != 0) safetyLabel = I18n.t("Alert");
        else if (Double.isFinite(warn) && Math.rint(warn) != 1) safetyLabel = I18n.t(Lynk08Vhal.batteryWarningLabel(warn));
        else if (Double.isFinite(run) || Double.isFinite(warn)) safetyLabel = I18n.t("Normal");
        else safetyLabel = "";
        hasHybridEnv = Double.isFinite(tripAvgElc) || Double.isFinite(cabinTempC) || Double.isFinite(energyDrivingPct);
        kicker = I18n.t("HV PACK") + " \u00b7 " + packTag + (range.isEmpty() ? "" : " \u00b7 " + range);
        powerLine = SchematicReadings.powerLine(volts,amps);
        chargeTitle = I18n.t("Charging") + " \u00b7 " + (dcPlug ? "DC" : "AC") + (Double.isFinite(chargerW) ? " " + UiFormat.power(chargerW) : "");
        chargeEta = Double.isNaN(eta) ? "" : Double.isNaN(target) || target >= 100
                ? I18n.f("Full in %s",UiFormat.duration(eta))
                : I18n.f("To %s in %s",UiFormat.fixed(target,0," %"),UiFormat.duration(eta));
        socTarget = UiFormat.fixed(socNow,0," %") + (Double.isNaN(target) ? "" : " \u2192 " + UiFormat.fixed(target,0," %"));
        socProgress = Double.isFinite(socNow) ? socNow / (Double.isFinite(target) ? target : 100) : 0;
        chargeAdded = UiFormat.fixed(number(flow,"chargeKwh",0,200),1," kWh");
        inletName = inlet == SchematicReadings.INLET_DC ? (VehicleProfile.hasEx5PackDrawing() ? "CCS2" : "DC")
                : (VehicleProfile.hasEx5PackDrawing() ? "AC Type 2" : "AC");
        inletValue = inlet == SchematicReadings.INLET_V2L ? UiFormat.power(v2lW) + " " + I18n.t("out") : UiFormat.power(chargerW);
        rangeKm = UiFormat.fixed(km,0,"");
        double reported = number(current,"energyWh",0,200000);
        energyEstimated = Double.isNaN(reported) && Double.isFinite(number(current,"energyEstWh",0,200000));
        energyNote = energyEstimated ? I18n.t("Estimated from SOC and the last BMS reading") : "";
        double energy = energyEstimated ? number(current,"energyEstWh",0,200000) : reported;
        energyLeft = (energyEstimated ? "≈ " : "") + UiFormat.fixed(energy / 1000,1," kWh");
        energyShare = Double.isFinite(energy) && Double.isFinite(socNow) ? socNow / 100 : Double.NaN;
        JSONObject vehicle = current == null ? null : current.optJSONObject("vehicle");
        JSONObject use = data == null ? null : data.optJSONObject("energyUse");
        double mode = number(flow,"rangeMode",1,2);
        rangeAuto = mode == VehicleProfile.RANGE_RATED ? RANGE_RATED_VIEW : RANGE_DYNAMIC_VIEW;
        rangeViews(rangeValues,rangeNotes,mode,km,number(flow,"ratedRemainKm",0,2000),number(vehicle,"ratedKm",1,2000),energy,number(vehicle,"usableWh",1000,300000),
                number(use,"whPerKm",1,1000),number(use,"km",0,1e7));
        // the real range rests on the energy left: an estimated energy left makes it an estimate too
        if (energyEstimated && rangeValues[RANGE_REAL_VIEW].matches("[0-9]+")) rangeValues[RANGE_REAL_VIEW] = "\u2248 " + rangeValues[RANGE_REAL_VIEW];
        // a view the car gives nothing for (dynamic while it shows rated) is left out where the pages hide what is
        // missing; the real range stays, collecting until it has the km
        if (VehicleProfile.hidesUnavailableReadings())
            for (int i = 0; i < 2; i++) rangeShown[i] = !UiFormat.MISSING.equals(rangeValues[i]);
        double usable = number(vehicle,"usableWh",1000,300000), whPerKm = number(use,"whPerKm",1,1000);
        rangeFulls(rangeValues,rangeFull,rangeFullNotes,rangeShare,number(vehicle,"ratedKm",1,2000),
                signalValue(current == null ? null : current.optJSONObject("signals"),"FULL_RANGE",1,2000),number(flow,"targetSoc",1,100),
                number(use,"km",0,1e7) >= EnergyModel.REAL_MIN_KM && Double.isFinite(usable) && Double.isFinite(whPerKm) ? usable / whPerKm : Double.NaN);
        // Unknown current direction is still a valid electrical reading, not proof of charge or drive power.
        packKw = (basicElectricals ? Math.abs(watts) : watts) / 1000;
        packKwText = Double.isNaN(packKw) ? UiFormat.MISSING
                : (basicElectricals ? "" : (packKw >= .05 ? "+" : packKw <= -.05 ? "\u2212" : "")) + String.format(java.util.Locale.US,"%.1f",Math.abs(packKw));
        powerState = charging ? "Charging" : !knownDirection || Double.isNaN(watts) ? "" : into && !plugged ? unpluggedInput : out ? "In use" : "Idle";
        double maxNo = number(flow,"cellMaxNo",1,cellCount);
        highCell = Double.isNaN(maxNo) ? 0 : (int) maxNo; // the BMS's highest cell (HvBattVoltMaxSerlNr)
        highCellV = UiFormat.fixed(number(current,"cellMaxV",2,5),3," V");
        hotSensor = extreme(temperatures,true) + 1;
        coolSensor = extreme(temperatures,false) + 1;
        chargeNote = SchematicReadings.chargeNote(number(flow,"chargeKwh",0,200),
                charging ? number(flow,"chargeEtaMin",0,1440) : Double.NaN);
    }

    /**
     * The three range views. Rated: the car's rated-condition remaining range (DstEstimdToEmptyForDrvgElecPred), else
     * RANGE_REMAINING in rated mode, else the rated range x energy left / usable window ("≈"). Dynamic: RANGE_REMAINING
     * unless the car shows rated (it then gives no dynamic figure). Real: energy left / the app's measured driving
     * consumption over the last 100 km within 30 days; "collecting" under 30 km. Values are bare numbers ("231") or a word / "—".
     * The car's own figures need no note (the tab names them); a note says only how an estimate was made or why not.
     */
    static void rangeViews(String[] values,String[] notes,double mode,double km,double ratedRemain,double ratedKm,
                           double leftWh,double usableWh,double whPerKm,double realKm) {
        boolean ratedMode = mode == VehicleProfile.RANGE_RATED;
        // rated
        if (Double.isFinite(ratedRemain)) {
            values[RANGE_RATED_VIEW] = UiFormat.fixed(ratedRemain,0,"");
            notes[RANGE_RATED_VIEW] = "";
        } else if (ratedMode && Double.isFinite(km)) {
            values[RANGE_RATED_VIEW] = UiFormat.fixed(km,0,"");
            notes[RANGE_RATED_VIEW] = "";
        } else if (Double.isFinite(ratedKm) && Double.isFinite(leftWh) && Double.isFinite(usableWh)) {
            values[RANGE_RATED_VIEW] = "\u2248 " + UiFormat.fixed(ratedKm * leftWh / usableWh,0,"");
            notes[RANGE_RATED_VIEW] = I18n.t("Rated range x energy left");
        } else {
            values[RANGE_RATED_VIEW] = UiFormat.MISSING;
            notes[RANGE_RATED_VIEW] = I18n.t("The car does not report it yet");
        }
        // dynamic
        if (!ratedMode && Double.isFinite(km)) {
            values[RANGE_DYNAMIC_VIEW] = UiFormat.fixed(km,0,"");
            notes[RANGE_DYNAMIC_VIEW] = "";
        } else {
            values[RANGE_DYNAMIC_VIEW] = UiFormat.MISSING;
            notes[RANGE_DYNAMIC_VIEW] = I18n.t(ratedMode ? "Not given while the car shows rated" : "The car does not report it yet");
        }
        // real
        boolean enough = Double.isFinite(whPerKm) && whPerKm > 0 && realKm >= EnergyModel.REAL_MIN_KM;
        if (enough && Double.isFinite(leftWh)) {
            values[RANGE_REAL_VIEW] = UiFormat.fixed(leftWh / whPerKm,0,"");
            notes[RANGE_REAL_VIEW] = I18n.f("Measured %.1f kWh/100km over %d km",whPerKm / 10,(int) Math.round(Math.min(realKm,EnergyModel.REAL_KM)));
        } else {
            values[RANGE_REAL_VIEW] = enough ? UiFormat.MISSING : I18n.t("Collecting");
            notes[RANGE_REAL_VIEW] = enough ? I18n.t("Energy left unknown")
                    : I18n.f("Driven %d / %d km",(int) Math.floor(Double.isFinite(realKm) ? realKm : 0),(int) EnergyModel.REAL_MIN_KM);
        }
    }

    /**
     * The range card's right half, so it does not repeat the energy left (the capacity strip shows that): each view's
     * full-charge range and how far the range now goes into it. Rated: the rated range (fitted from the car's
     * rated-condition range against SOC). Dynamic: the car's range at its charge target (DstEstimdToEmptyForTarSoc1).
     * Real: usable energy / measured driving use.
     */
    static void rangeFulls(String[] values,String[] full,String[] notes,double[] share,double ratedKm,double targetKm,
                           double targetSoc,double realFullKm) {
        double[] km = {ratedKm,targetKm,realFullKm};
        String[] how = {I18n.t("Rated range, fitted from the car's data"),
                Double.isFinite(targetSoc) ? I18n.f("The car's figure, charged to %d %%",(int) Math.round(targetSoc)) : I18n.t("The car's figure at its charge target"),
                I18n.t("Usable energy ÷ measured use")};
        for (int i = 0; i < 3; i++) {
            boolean known = Double.isFinite(km[i]) && km[i] > 0;
            full[i] = known ? (i == RANGE_REAL_VIEW ? "\u2248 " : "") + UiFormat.fixed(km[i],0," km") : UiFormat.MISSING;
            notes[i] = known ? how[i] : i == RANGE_REAL_VIEW ? I18n.f("Needs %d km of driving",(int) EnergyModel.REAL_MIN_KM) : I18n.t("The car does not report it yet");
            double now = rangeNumber(values[i]);
            share[i] = known && Double.isFinite(now) ? Math.max(0,Math.min(1,now / km[i])) : Double.NaN;
        }
    }

    /** The km in a range value ("231", "≈ 267"); NaN for a word or "—". */
    static double rangeNumber(String value) {
        String digits = value == null ? "" : value.replace("\u2248","").trim();
        return digits.matches("[0-9]+") ? Double.parseDouble(digits) : Double.NaN;
    }

    /** A CarSignals value from the page JSON ({"SOC_BMS":{"v":..,"src":..}}), NaN when missing or out of range. */
    static double signalValue(JSONObject signals,String key,double min,double max) {
        JSONObject q = signals == null ? null : signals.optJSONObject(key);
        return number(q,"v",min,max);
    }

    /** "400 V" (or "800 V"), or "118 串" / "118 cells" once the reader knows the pack. */
    static String packTag(JSONObject data) {
        JSONObject v = data == null ? null : data.optJSONObject("vehicle");
        int cells = v == null ? 0 : v.optInt("cells", 0);
        if (v == null || v.optInt("seenCells", 0) == 0) {
            if (!VehicleProfile.showsPackSchematic()) return UiFormat.MISSING;
            double volts = number(data, "battVoltageV", 0, 1000);
            return volts > 550 ? "800 V" : "400 V";
        }
        return cells + (I18n.zh() ? " 串" : " cells");
    }

    /** expectedCellCount from the reader (the detected pack), 118 (the EX5 drawing) when absent or out of range. */
    static int cellCount(JSONObject data) {
        int n = data == null ? 0 : data.optInt("expectedCellCount", 0);
        return n >= 1 && n <= VehicleProfile.MAX_CELLS ? n : VehicleProfile.hasEx5PackDrawing() ? 118 : 0;
    }

    /** Index of the first highest (or lowest) finite reading, -1 when there is none. */
    private static int extreme(double[] readings, boolean highest) {
        int at = -1;
        for (int i = 0; i < readings.length; i++) {
            if (!Double.isFinite(readings[i])) continue;
            if (at < 0 || (highest ? readings[i] > readings[at] : readings[i] < readings[at])) at = i;
        }
        return at;
    }

    private static boolean plugged(double handle) { return handle >= 1 && handle <= 3; }

    private static double number(JSONObject object, String key, double min, double max) {
        if (object != null && object.opt(key) instanceof Number reading) {
            double value = reading.doubleValue();
            if (value >= min && value <= max) return value;
        }
        return Double.NaN;
    }

    private static double[] samples(JSONObject data, String key, String id, String field,
                                    int count, int min, int max) {
        double[] readings = new double[count];
        Arrays.fill(readings,Double.NaN);
        JSONArray samples = data == null ? null : data.optJSONArray(key);
        if (samples == null) return readings;
        for (int i = 0; i < samples.length(); i++) {
            JSONObject sample = samples.optJSONObject(i);
            double index = number(sample,id,1,count), value = number(sample,field,min,max);
            if (index == Math.rint(index) && value == Math.rint(value)) readings[(int) index - 1] = value;
        }
        return readings;
    }
}
