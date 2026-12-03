package com.catfish.battery;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Every value the app reads from the car or works out, in one table: group, item, value, where it comes from and how
 * it is worked out. The Data page shows it and exports it as CSV. Built from the pages' JSON poll
 * (BatteryDataHub.dataJson), so it shows exactly what the other pages use. Pure: unit tested without Android.
 * Missing values read "—", never a made-up number.
 */
final class DataSheet {
    static final class Row {
        final String group, item, value, source, how;

        Row(String group, String item, String value, String source, String how) {
            this.group = group; this.item = item; this.value = value; this.source = source; this.how = how;
        }
    }

    private final List<Row> rows = new ArrayList<>();
    private String group = "";

    private DataSheet() { }

    private static String t(String en, String zh) { return I18n.zh() ? zh : en; }

    private void group(String en, String zh) { group = t(en, zh); }

    /**
     * One row; a missing value reads "--", except on a car whose pages leave out what it does not give
     * (VehicleProfile.hidesUnavailableReadings): there the row is not listed at all, and comes when the value does.
     */
    private void row(String en, String zh, String value, String source, String howEn, String howZh) {
        boolean missing = value == null || value.isEmpty();
        if (missing && VehicleProfile.hidesUnavailableReadings()) return;
        rows.add(new Row(group, t(en, zh), missing ? UiFormat.MISSING : value, source, t(howEn, howZh)));
    }

    static List<Row> rows(JSONObject data, boolean withCells) { return rows(data, null, withCells); }

    /** With the recorded charges (sessionsJson "sessions"), also the figures from what the driver typed for them. */
    static List<Row> rows(JSONObject data, JSONArray sessions, boolean withCells) {
        DataSheet s = new DataSheet();
        s.sessions = sessions;
        s.build(data == null ? new JSONObject() : data, withCells);
        return s.rows;
    }

    private JSONArray sessions;
    private JSONObject telemetrySources;

    private String source(String field, String fallback) {
        return telemetrySources == null ? fallback : telemetrySources.optString(field, "");
    }

    private String sources(String fallback, String... fields) {
        if (telemetrySources == null) return fallback;
        java.util.Set<String> names = new java.util.LinkedHashSet<>();
        for (String field : fields) {
            String name = source(field, "");
            if (!name.isEmpty()) names.add(name);
        }
        return String.join(" / ", names);
    }

    /**
     * Typed paid amounts and charger kWh (owner, 2026-12-01): the only high-confidence money and loss figures. With
     * nothing typed only the count shows; a loss or price is never filled in from estimates.
     */
    private void typed() {
        if (sessions == null) return;
        List<JSONObject> list = ChargeStats.list(sessions);
        int typed = 0;
        for (JSONObject x : list) if (ChargeStats.entered(x)) typed++;
        group("Typed for charges", "充电填写");
        row("Charges with typed values", "已填写的充电", typed + " / " + list.size(), t("You", "你填写的"),
                "Paid amount and the kWh the charger showed, typed after a charge (History)", "充电后在历史页填写的实付金额与充电桩度数");
        for (String type : new String[] { "ac", "dc" }) {
            ChargeStats.Loss l = ChargeStats.averageLoss(list, type);
            if (l == null) continue;
            boolean ac = "ac".equals(type);
            row(ac ? "Charging loss, AC" : "Charging loss, DC", ac ? "充电损耗（交流）" : "充电损耗（直流）", f(l.pct, 1, " %"),
                    t("Typed charger kWh, " + l.charges + (l.charges == 1 ? " charge" : " charges"), "充电桩度数 " + l.charges + " 次"),
                    "1 − Σ kWh into the pack ÷ Σ charger kWh; a typed kWh that does not fit the car is left out",
                    "1 − Σ入电池电量 ÷ Σ充电桩度数；与车辆记录明显不符的填写不参与计算");
        }
        ChargeStats.Price p = ChargeStats.averagePrice(list);
        if (Double.isFinite(p.perMeterKwh)) row("Paid per charger kWh", "实付单价（按充电桩度数）", f(p.perMeterKwh, 2, " /kWh"),
                t("Typed, " + p.meterCharges + (p.meterCharges == 1 ? " charge" : " charges"), "填写 " + p.meterCharges + " 次"),
                "Σ paid ÷ Σ charger kWh", "Σ实付金额 ÷ Σ充电桩度数");
        if (Double.isFinite(p.perPackKwh)) row("Paid per kWh stored", "实付单价（按入电池电量）", f(p.perPackKwh, 2, " /kWh"),
                t("Typed, " + p.paidCharges + (p.paidCharges == 1 ? " charge" : " charges"), "填写 " + p.paidCharges + " 次"),
                "Σ paid ÷ Σ kWh into the pack: losses included", "Σ实付金额 ÷ Σ入电池电量，已含充电损耗");
    }

    private void build(JSONObject d, boolean withCells) {
        JSONObject sig = d.optJSONObject("signals"), flow = d.optJSONObject("flow"), v = d.optJSONObject("vehicle"),
                bms = d.optJSONObject("bms"), win = d.optJSONObject("socWindow"), use = d.optJSONObject("energyUse"),
                soh = d.optJSONObject("soh"), totals = d.optJSONObject("totals"), hy = d.optJSONObject("hybrid");
        double volts = n(d, "battVoltageV"), amps = n(d, "battCurrentA"), lv = n(d, "lvBatteryV");
        double hiA = n(d, "dcdcHiA"), loA = n(d, "dcdcLoA");
        double nominalKwh = n(v, "kwh"), usable = Double.isFinite(n(bms, "leftWh")) ? n(bms, "leftWh") + n(bms, "roomWh") : n(v, "usableWh");

        telemetrySources = d.optJSONObject("telemetrySources");
        if (telemetrySources == null && (VehicleProfile.reportsPackCapacity() || VehicleProfile.usesE22hCapiSignals()))
            telemetrySources = new JSONObject();
        boolean detailed = telemetrySources != null;
        group("Vehicle", "车辆");
        String modelSource = v == null ? "" : v.optString("modelSource");
        if (v != null && !v.optBoolean("modelAuto", true)) modelSource = t("Settings", "设置");
        row("Model", "车型", v == null ? "" : v.optString("modelName"), modelSource,
                "Detected from the head unit or vehicle model, or selected in Settings", "根据车机和车辆上报的型号识别，也可在设置中指定");
        String ch = d.optString("dataChannel", "evcc");
        row("Data channel", "数据通道", "native".equals(ch) ? t("Built-in channels", "自有通道") : VehicleProfile.usesEvccOnlySignals() ? "EVCC Open API" : t("EVCC Open API (auto fallback)", "EVCC 开放 API（自动回退）"),
                t("Settings", "设置"), "Switchable in Settings > Data connection", "可在 设置 › 数据连接 中切换");
        double gear = sigV(sig, "GEAR");
        row("Gear", "挡位", Double.isFinite(gear) ? gearName((int) gear) : "", src(sig, "GEAR"), "VehicleGear: P = 4, R = 2, N = 1, D = 8", "车辆挡位枚举：P=4，R=2，N=1，D=8");
        row("Speed", "车速", f(sigV(sig, "SPEED"), 1, " km/h"), src(sig, "SPEED"), "Speed in km/h", "以 km/h 显示车速");
        String odoSource = src(sig, "ODOMETER");
        double odoVal = sigV(sig, "ODOMETER");
        boolean integrated = odoSource.contains(CarSignals.SPEED_INTEGRATED);
        boolean fineOdo = integrated || (Double.isFinite(odoVal) && Math.abs(odoVal - Math.rint(odoVal)) > 1e-6)
                || odoSource.contains("BkpOfDstTrvldHiResl") || odoSource.contains("TotDstTrvld")
                || (VehicleProfile.supportsCanOdometerOverride() && odoSource.contains("CAN"));
        if (integrated) {
            row("Odometer", "总里程", f(odoVal, 1, " km"), odoSource,
                    "0.1 km from EVCC CAN when available; else the car's whole km, the tenth from the speed integrated since the counter last stepped",
                    "EVCC CAN 可用时精度 0.1 km；否则取车辆的整公里读数，十分位由上次进位后的车速积分得出");
        } else if (VehicleProfile.usesBoschSignals()) {
            row("Odometer", "总里程", f(odoVal, fineOdo ? 1 : 0, " km"), odoSource,
                    "Distance reported in km by the vehicle; no additional scaling or integration",
                    "车辆直接上报的累计公里数，不额外缩放或积分");
        } else {
            row("Odometer", "总里程", f(odoVal, fineOdo ? 1 : 0, " km"), odoSource,
                    VehicleProfile.usesE22hCapiSignals()
                            ? "0.1 km from EVCC CAPI PERF_ODOMETER"
                            : VehicleProfile.supportsCanOdometerOverride()
                            ? "0.1 km from EVCC CAN when available, else VHAL PERF_ODOMETER (1 km)"
                            : "0.1 km from CAN TotDstTrvld / BkpOfDstTrvldHiResl when the car forwards them, else the 1 km value",
                    VehicleProfile.usesE22hCapiSignals()
                            ? "从 EVCC CAPI PERF_ODOMETER 读取（0.1 km 精度）"
                            : VehicleProfile.supportsCanOdometerOverride()
                            ? "EVCC CAN 可用时精度 0.1 km，否则回退到 VHAL PERF_ODOMETER（1 km）"
                            : "车辆转发 CAN TotDstTrvld / BkpOfDstTrvldHiResl 时精度 0.1 km，否则用 1 km 精度的值");
        }

        group("Charge level", "电量");
        double bmsSoc = sigV(sig, "SOC_BMS"), shown = sigV(sig, "SOC_DISPLAY");
        row("Displayed SOC", "表显 SOC", f(shown, 1, " %"), src(sig, "SOC_DISPLAY"),
                "Cluster SOC reported by the vehicle, or BMS SOC mapped to a verified usable window",
                "读取车辆表显 SOC，具备已验证窗口时可由 BMS SOC 映射");
        row("BMS SOC", "BMS SOC", f(bmsSoc, 2, " %"), src(sig, "SOC_BMS"), "The battery's own SOC over its whole window",
                "电池管理系统自己的 SOC，按整个电量窗口计算");
        row("Car SOC", "车机 SOC", f(n(d, "socCar"), 0, " %"), source("socCar", "VHAL TYPE_EV_BATTERY_PERCENTAGE"), "As reported by the head unit", "取自车机上报值");
        row("SOC window", "SOC 窗口", VehicleProfile.bmsDetailNotReported() ? "" : join(" – ", f(n(win, "min"), 1, " %"), f(n(win, "max"), 1, " %")),
                source("socWindow", "CAN 0x293 HvBattSocLimMin / Max"),
                "The part of the BMS SOC the car may use; displayed SOC follows the vehicle's verified signal",
                "车辆可以使用的 BMS SOC 范围；表显 SOC 使用该车已确认的信号");

        group("Battery pack", "电池包");
        row("Cells in series", "串数", n(v, "seenCells") > 0 ? f(n(v, "seenCells"), 0, "") : "", source("seenCells", "PA_HvBattCellUIInfo_Res frame 0"), "Reported by the BMS", "BMS 上报");
        row("Capacity", "容量", f(n(v, "ah"), 1, " Ah"), source("hvBattCap", "HvBattCap"), "Reported by the BMS (rated, not aged)", "BMS 上报的额定容量，不含衰减");
        if (VehicleProfile.reportsPackCapacity()) {
            row("Reported pack capacity", "车机报告容量", f(n(v, "reportedKwh"), 2, " kWh"), source("nominalWh", ""),
                    "Capacity reported by the head unit, converted from Wh", "车机上报的容量，由 Wh 换算");
        } else {
            boolean nmc = VehicleProfile.nmcPack();
            row("Nominal energy", "标称电量", f(nominalKwh, 2, " kWh"), "",
                    nmc ? "Cells × capacity × 3.65 V (NMC: a cell was seen above 3.75 V)" : "Cells × capacity × 3.2 V (LFP; no cell above 3.75 V seen)",
                    nmc ? "串数 × 容量 × 3.65 V（三元锂：曾出现高于 3.75 V 的单体）" : "串数 × 容量 × 3.2 V（磷酸铁锂：未出现高于 3.75 V 的单体）");
        }
        row("Pack voltage", "电池包电压", f(volts, 1, " V"), source("battVoltageV", "HvBattUDc"), "Measured", "实测");
        row("Pack current", "电池包电流", f(amps, 1, " A"), source("battCurrentA", "HvBattIDc1"), VehicleProfile.hasVerifiedCurrentDirection() ? "Positive = out of the pack" : "Signed current as reported", VehicleProfile.hasVerifiedCurrentDirection() ? "正值为放电" : "保留车机上报的电流正负号");
        if (VehicleProfile.showsBasicPackElectricalReadings()) {
            row("Pack power (absolute)", "电池包功率（绝对值）", f(Math.abs(volts * amps) / 1000, 2, " kW"), "",
                    "|Voltage × current| ÷ 1000", "|电压 × 电流| ÷ 1000");
        } else {
            row("Pack power", "电池包功率", f(volts * amps / 1000, 2, " kW"), "", "Voltage × current", "电压 × 电流");
        }
        double hi = n(d, "cellMaxV"), lo = n(d, "cellMinV");
        row("Highest cell", "最高单体", f(hi * 1000, 0, " mV"), source("cellMaxV", "CellUMax"), "BMS's own maximum", "BMS 上报的最高单体电压");
        row("Lowest cell", "最低单体", f(lo * 1000, 0, " mV"), source("cellMinV", "CellUMin"), "BMS's own minimum", "BMS 上报的最低单体电压");
        row("Cell spread", "单体压差", f((hi - lo) * 1000, 0, " mV"), "", "Highest − lowest", "最高 − 最低");
        if (VehicleProfile.bmsDetailNotReported()) {
            row("Pack temp avg", "电池包均温", f(n(d, "battTempAvgC"), 1, " °C"),
                    source("battTempAvgC", ""), "Reported by the vehicle", "车辆上报");
        } else {
            row("Temperature max / min / avg", "温度 最高 / 最低 / 平均",
                    join(" / ", f(n(d, "battTempMaxC"), 1, " °C"), f(n(d, "battTempMinC"), 1, " °C"), f(n(d, "battTempAvgC"), 1, " °C")),
                    sources("HvBattTMax / TMin / TAvg", "battTempMaxC", "battTempMinC", "battTempAvgC"), "Reported by the BMS", "BMS 上报");
        }
        row("Temperature sensors", "温度传感器", n(v, "sensors") > 0 ? f(n(v, "sensors"), 0, "") : "", source("sensors", "HvBattCellTNr"), "Reported by the BMS", "BMS 上报");
        double sohPct = Double.isFinite(n(bms, "sohPct")) ? n(bms, "sohPct") : n(soh, "pct");
        row("State of health", "健康度 SOH", f(sohPct, 1, " %"), source("sohPct", Double.isFinite(n(bms, "sohPct")) ? "CAN 0x293 HvBattEgyCdn" : "BECM DID 496D / CAN"),
                "Reported by the BMS", "BMS 上报");

        group("Energy", "能量");
        double left = n(d, "energyWh"), est = n(d, "energyEstWh");
        if (VehicleProfile.bmsDetailNotReported()) {
            // No BMS energy on this car: the energy per SOC point measured on drives (pack power integrated against the
            // displayed SOC) gives the rest, each with "≈". The car's reported capacity is the nominal.
            double perSoc = n(v, "measuredWhPerSoc"), reportedKwh = n(v, "reportedKwh");
            String measured = t("Measured on drives", "行驶实测");
            row("Energy left", "剩余电量", Double.isFinite(left) ? f(left / 1000, 2, " kWh") : Double.isFinite(est) ? "≈ " + f(est / 1000, 2, " kWh") : "",
                    Double.isFinite(left) ? src(sig, "ENERGY_LEFT") : measured, "Displayed SOC × energy per 1 % SOC (≈); needs a few drives",
                    "表显 SOC × 每 1 % SOC 电量（≈）；需要先行驶几次");
            row("Usable energy", "可用总电量", Double.isFinite(perSoc) ? "≈ " + f(perSoc / 10, 2, " kWh") : "", measured,
                    "Energy per 1 % SOC × 100: the displayed 0–100 % as measured on drives",
                    "每 1 % SOC 电量 × 100：行驶实测的表显 0–100 % 对应电量");
            row("Usable vs reported", "可用 / 车机报告容量", Double.isFinite(perSoc) && reportedKwh > 0 ? "≈ " + f(perSoc * 10 / reportedKwh, 1, " %") : "", measured,
                    "Usable energy ÷ the capacity the car reports: an estimate, not the BMS's SOH",
                    "可用总电量 ÷ 车机报告容量：估算值，不是 BMS 的 SOH");
            row("Energy per 1 % SOC", "每 1 % SOC 电量", Double.isFinite(perSoc) ? "≈ " + f(perSoc, 0, " Wh") : "", measured,
                    "Pack energy out − back in ÷ the displayed SOC drop, over the latest drives (at least 5 points)",
                    "最近几次行驶中电池净输出电量 ÷ 表显 SOC 下降量（至少累计 5 %）");
        } else {
            row("Energy left", "剩余电量", Double.isFinite(left) ? f(left / 1000, 2, " kWh") : Double.isFinite(est) ? "≈ " + f(est / 1000, 2, " kWh") : "",
                    src(sig, "ENERGY_LEFT"), "The BMS's energy still available; else window × SOC (≈)",
                    "BMS 计算的当前可放出电量；读不到时用 可用总电量 × SOC 估算（≈）");
            row("Room to full", "可充入电量", f(n(bms, "roomWh") / 1000, 2, " kWh"), source("roomWh", "CAN 0x298 HvBattEgyAvlChrg1"), "Energy the pack can still take", "还能充进去的电量");
            row("Usable energy", "可用总电量", f(usable / 1000, 2, " kWh"), detailed ? src(sig, "USABLE") : "CAN 0x286 + 0x298", "Energy left + room to full: the BMS's whole window today, with ageing and temperature",
                    "剩余电量 + 可充入电量：BMS 当前的整个可用窗口，已计入衰减和温度");
            row("Usable vs nominal", "可用 / 标称", f(usable / 10 / nominalKwh, 1, " %"), "",
                    "Usable energy ÷ nominal: ageing (SOH), the BMS's reserve and cold all take a share",
                    "可用总电量 ÷ 标称电量：衰减（SOH）、BMS 保留电量和低温都会让它变小");
            row("Energy per 1 % SOC", "每 1 % SOC 电量", f(usable / 100, 0, " Wh"), "", "Usable energy ÷ 100", "可用总电量 ÷ 100");
            row("BMS reading age", "BMS 数据时间", f(n(bms, "ageMs") / 1000, 0, " s"), source("bms", "canspi (MQTT, subscribe only)"), "Read once a minute; the frames are not forwarded in every car state",
                    "每分钟读取一次；部分车辆状态下这些帧不转发");
        }

        group("Range", "续航");
        double mode = sigV(sig, "RANGE_MODE");
        String rangeSrc = d.optString("rangeSource", "");
        boolean electricRange = detailed || VehicleProfile.rangeRemainingIsCombined();
        row(electricRange ? "Displayed electric range" : "Car range", electricRange ? "仪表纯电续航" : "车机续航", f(n(d, "rangeKm"), 0, " km"), rangeSrc.isEmpty() ? source("rangeKm", "VHAL RANGE_REMAINING") : rangeSrc, "As the car shows it, under its display mode", "车机显示的续航，跟随车机的显示模式");
        if (detailed) {
            row("Estimated electric range (APVP)", "纯电预估续航（APVP）", f(n(flow, "dx11EstimatedRangeKm"), 0, " km"),
                    source("dx11EstimatedRangeKm", ""), "Separately reported electric range estimate", "单独上报的纯电预估里程");
        }
        if (hy != null) {
            row("Fuel range", "燃油续航", f(n(hy, "fuelRangeKm"), 0, " km"), source("fuelRangeKm", "VHAL SENSOR_TYPE_ENDURANCE_MILEAGE_FUEL"),
                    "Estimated remaining range on fuel", "车机估算的剩余燃油续航");
            row("Combined range", "综合续航", f(n(hy, "combinedRangeKm"), 0, " km"), source("combinedRangeKm", "VHAL RANGE_REMAINING"),
                    "Combined electric and fuel range reported by the vehicle", "车辆上报的油电综合续航");
        }
        row("Range display mode", "续航显示模式", mode == 1 ? t("Rated", "标称") : mode == 2 ? t("Dynamic", "动态") : "", src(sig, "RANGE_MODE"), "1 = rated, 2 = dynamic", "1 = 标称，2 = 动态");
        row("Rated-condition range", "标准工况续航", f(sigV(sig, "RANGE_RATED"), 0, " km"), src(sig, "RANGE_RATED"), "Remaining range under rated conditions, in either mode", "按标准工况算的剩余续航，两种模式下都有");
        row("Range at charge target", "目标 SOC 续航", f(sigV(sig, "FULL_RANGE"), 0, " km"), src(sig, "FULL_RANGE"), "Range once charged to the target SOC", "充到目标 SOC 后的续航");
        row("Rated range", "标称续航", f(n(v, "ratedKm"), 0, " km"), "", "Fitted from rated-condition range vs SOC, read at 100 %", "用标准工况续航与 SOC 拟合直线，取 100 % 处的值");
        double whPerKm = VehicleProfile.hasVerifiedCurrentDirection() ? n(use, "whPerKm") : Double.NaN;
        int realKm = (int) EnergyModel.REAL_KM, realMinKm = (int) EnergyModel.REAL_MIN_KM;
        boolean hybrid = VehicleProfile.hasCombustionEngine();
        row("Measured driving use", "实测行驶电耗", f(whPerKm / 10, 1, " kWh/100km"), "App (trip ledger)",
                hybrid ? "Pack energy out − regen, over the last " + realKm + " km on electricity (km with the engine running left out)"
                        : "Pack energy out − regen, over the last " + realKm + " km driven",
                hybrid ? "电池输出 − 动能回收，按最近 " + realKm + " km 纯电行驶计算（发动机工作的路段不计）"
                        : "电池输出 − 动能回收，按最近 " + realKm + " km 行驶计算");
        double realLeft = Double.isFinite(left) ? left : est;
        row("Real range", "真实续航", n(use, "km") >= EnergyModel.REAL_MIN_KM ? f(realLeft / whPerKm, 0, " km") : "", "",
                "Energy left ÷ measured driving use (needs " + realMinKm + " km)", "剩余电量 ÷ 实测行驶电耗（需累计 " + realMinKm + " km）");
        if (hy == null && Double.isFinite(n(flow, "e22hTripAvgElc"))) {
            row("Car avg electric use", "车机平均电耗", f(n(flow, "e22hTripAvgElc"), 1, " kWh/100km"),
                    source("e22hTripAvgElc", ""), "Head-unit average electric consumption", "车机统计的平均电耗");
        }

        if (hy != null) {
            group("Hybrid & powertrain", "混动与动力");
            double driveMode = n(hy, "driveMode");
            row("Drive mode", "驾驶模式", Double.isFinite(driveMode) ? I18n.t(Lynk08Vhal.driveModeLabel(driveMode)) : "",
                    source("driveMode", ""), "Current vehicle drive mode selection", "车辆当前驾驶模式");
            double apvpUsage = n(hy, "apvpBatteryUsageMode"), vhalUsage = n(hy, "hybridBatteryMode");
            String battModeText = Double.isFinite(apvpUsage) && apvpUsage > 0 ? I18n.t(Lynk08Vhal.apvpBatteryUsageLabel(apvpUsage))
                    : Double.isFinite(vhalUsage) ? I18n.t(Lynk08Vhal.hybridBatteryModeLabel(vhalUsage)) : "";
            String battModeSrc = Double.isFinite(apvpUsage) && apvpUsage > 0 ? source("apvpBatteryUsageMode", "") : source("hybridBatteryMode", "");
            row("Battery usage mode", "电池能量管理", battModeText, battModeSrc,
                    "Hybrid energy management strategy (Normal / Hold / Smart hold / Force charge)", "混动保电/强制保电策略");
            row("Hybrid hold target SOC", "保电目标 SOC", f(n(hy, "hybridHoldSoc"), 0, " %"), source("hybridHoldSoc", ""),
                    "Configured target SOC for battery hold or charge mode", "设定的保电或行车充电目标电量");
            double regen = n(hy, "regenLevel");
            row("Energy regeneration", "能量回收等级", Double.isFinite(regen) ? I18n.t(Lynk08Vhal.regenLevelLabel(regen)) : "",
                    source("regenLevel", ""), "Regenerative braking strength level", "动能回收强度等级");
            double propMode = n(hy, "propulsionMode");
            row("Propulsion state", "动力驱动状态", Double.isFinite(propMode) ? I18n.t(Lynk08Vhal.propulsionStateLabel(propMode)) : "",
                    source("propulsionMode", ""), "Active EV / engine / charging drive state", "当前电驱、发动机直驱或发电状态");
            row("Engine speed", "发动机转速", f(n(hy, "engineRpm"), 0, " rpm"), source("engineRpm", "APVP EngNSafeEngN"),
                    "Live engine RPM reported by VDDM", "VDDM 上报的实时发动机转速");
            row("Fuel level", "燃油液位", f(n(hy, "fuelPct"), 0, " %"), source("fuelPct", "VHAL TYPE_FUEL_PERCENTAGE"),
                    "Remaining fuel tank percentage", "油箱剩余油量百分比");
            row("Fuel volume", "剩余燃油", f(n(hy, "fuelLiters"), 1, " L"), source("fuelLiters", ""),
                    "Reported fuel volume in litres; independent of the reported tank percentage",
                    "车辆上报的剩余燃油升数；与油量百分比分别读取");
            double engKm = n(hy, "engineMileageKm");
            String evKmText = "";
            if (Double.isFinite(odoVal) && Double.isFinite(engKm) && odoVal >= engKm && odoVal > 0) {
                double evKm = odoVal - engKm;
                evKmText = f(evKm, 0, " km") + " (" + f(evKm / odoVal * 100, 1, " %") + ")";
            }
            row("Pure EV mileage", "纯电累计里程", evKmText, "",
                    "Odometer − engine mileage, and share of total distance", "总里程 − 发动机累计里程，及其占总里程比例");
            row("Engine mileage", "发动机累计里程", f(engKm, 0, " km"), source("engineMileageKm", ""),
                    "Cumulative distance driven with the engine", "发动机累计介入行驶里程");
            row("Estimated fuel saved", "累计节油估算", f(n(hy, "fuelSavedL"), 1, " L"), source("fuelSavedL", ""),
                    "Vehicle-estimated fuel saved over total mileage", "车机统计的总里程估算节油量");

            group("Car trip computer & energy split", "车机行程与能耗分布");
            row("Car avg electric use", "车机平均电耗", f(n(hy, "tripAvgElc"), 1, " kWh/100km"), source("tripAvgElc", ""),
                    "Head-unit trip computer subtotal average electric consumption", "车机小计行程统计的平均电耗");
            row("Car avg fuel use", "车机平均油耗", f(n(hy, "tripAvgFuel"), 1, " L/100km"), source("tripAvgFuel", ""),
                    "Head-unit trip computer subtotal average fuel consumption", "车机小计行程统计的平均油耗");
            row("Trip distance", "车机小计里程", f(n(hy, "tripDistanceKm"), 1, " km"), source("tripDistanceKm", ""),
                    "Subtotal trip distance tracked by the head unit", "车机当前小计统计的总行驶里程");
            row("Trip avg speed", "车机平均车速", f(n(hy, "tripAvgSpeed"), 1, " km/h"), source("tripAvgSpeed", ""),
                    "Subtotal average speed tracked by the head unit", "车机当前小计统计的平均车速");
            double tripSec = n(hy, "tripDurationS");
            row("Trip duration", "车机行驶时长", Double.isFinite(tripSec) ? UiFormat.duration(tripSec / 60.0) : "",
                    source("tripDurationS", ""), "Subtotal driving time tracked by the head unit", "车机当前小计统计的累计行驶时长");
            row("Energy split · Driving", "能耗占比 · 驱动", f(n(hy, "energyDrivingPct"), 0, " %"), source("energyDrivingPct", ""),
                    "Share of electrical energy used for propulsion", "用于驱动行驶的电量占比");
            row("Energy split · Climate", "能耗占比 · 空调", f(n(hy, "energyClimatePct"), 0, " %"), source("energyClimatePct", ""),
                    "Share of electrical energy used for cabin climate", "用于座舱空调的电量占比");
            row("Energy split · Battery thermal", "能耗占比 · 电池温控", f(n(hy, "energyBatteryPct"), 0, " %"), source("energyBatteryPct", ""),
                    "Share of electrical energy used for battery thermal management", "用于电池加热/冷却温控的电量占比");
            row("Energy split · Other", "能耗占比 · 其他", f(n(hy, "energyOtherPct"), 0, " %"), source("energyOtherPct", ""),
                    "Share of electrical energy used by low-voltage and other systems", "用于低压电子与其他系统的电量占比");
        }

        group("DC-DC and 12 V", "DC-DC 与 12 V");
        Object on = d.opt("dcdcOn");
        row("DC-DC", "DC-DC 状态", on instanceof Boolean ? ((Boolean) on ? t("On", "开启") : t("Off", "关闭")) : "", source("dcdcOn", "DcDcActvd"), "Converter running", "转换器是否工作");
        row("HV side current", "高压侧电流", f(hiA, 1, " A"), source("dcdcHiA", "IDcDcActHiSide"), "Measured by the converter", "DC-DC 实测");
        row("HV side power", "高压侧功率", f(volts * hiA, 0, " W"), "", "Pack voltage × HV side current: what the converter takes", "电池包电压 × 高压侧电流：DC-DC 从高压取的功率");
        row("12 V side current", "低压侧电流", f(loA, 1, " A"), source("dcdcLoA", "IDcDcActLoSide"), "Measured by the converter", "DC-DC 实测");
        row("12 V voltage", "12 V 电压", f(lv, 1, " V"), source("lvBatteryV", "VehBattUSysU"), "System voltage (the converter's output while it runs)", "12 V 系统电压（DC-DC 工作时即其输出电压）");
        row("12 V side power", "低压侧功率", f(lv * loA, 0, " W"), "", "12 V voltage × 12 V side current: what the 12 V loads and battery get",
                "12 V 电压 × 低压侧电流：12 V 用电器和蓄电池实际得到的功率");
        row("Converter efficiency", "转换效率", f(SchematicReadings.converterEfficiency(volts * hiA, lv * loA), 0, " %"), "",
                "12 V side ÷ HV side; unavailable when input is too low or sampled output exceeds input",
                "低压侧 ÷ 高压侧；输入过低或采样输出大于输入时不显示");
        row("Converter power (ZCU)", "DC-DC 功率（ZCU）", f(n(d, "dcdcW"), 0, " W"), source("dcdcW", "HvConvPwrAct"), "The zone controller's figure, 20 W steps", "区域控制器给出的值，精度 20 W");
        row("12 V battery SOC", "12 V 蓄电池 SOC", VehicleProfile.lvSocNotReported() ? "" : f(n(d, "socRaw"), 1, " %"), source("socRaw", "BattSocRaw (ZCU battery sensor)"),
                "From the 12 V battery sensor; sits near 100 % while the DC-DC keeps it charged", "来自 12 V 蓄电池传感器；DC-DC 持续补电时通常接近 100 %");

        group("Loads", "负载");
        double isgV = n(d, "isgVoltageV"), isgA = n(d, "isgCurrentA"), isg = isgV * isgA;
        double whlV = n(flow, "whlMotV"), whlA = n(flow, "whlMotA"), whl = n(flow, "whlMotW");
        double motor = SchematicReadings.motorPower(isg, whl);
        row("Motor", "电机", f(motor, 0, " W"), sources(Double.isFinite(whl) ? "IsgUDc × IsgIDc + WhlMotSysUdc × WhlMotSysIdc" : "IsgUDc × IsgIDc",
                "isgVoltageV", "isgCurrentA", "whlMotV", "whlMotA"), "Inverter voltage × current", "电机控制器电压 × 电流");
        if (hy != null) {
            row("P1 ISG motor", "P1 发电/驱动电机", join(" · ", f(isgV, 1, " V"), f(isgA, 1, " A"), f(isg, 0, " W")),
                    sources("IsgUDc / IsgIDc", "isgVoltageV", "isgCurrentA"), "P1 motor bus voltage, current and power", "P1 电机母线电压、电流与功率");
            row("P3 traction motor", "P3 驱动电机", join(" · ", f(whlV, 1, " V"), f(whlA, 1, " A"), f(whl, 0, " W")),
                    sources("WhlMotSysUdc / Idc", "whlMotV", "whlMotA"), "P3 drive motor bus voltage, current and power", "P3 驱动电机母线电压、电流与功率");
        }
        boolean egyDistbn = VehicleProfile.usesEnergyDistributionThermalLoads();
        row("Cabin climate", "座舱空调", f(n(d, "cabinThermW"), 0, " W"),
                source("cabinThermW", egyDistbn ? "AcEgyDistbn" : "HvCabinThermPwrCns"), "Reported", "车辆上报");
        row("Battery thermal", "电池热管理", f(n(d, "battThermW"), 0, " W"),
                source("battThermW", egyDistbn ? "ThmEgyDistbn" : "HvBattThermPwrCns"), "Reported", "车辆上报");
        if (Double.isFinite(n(flow, "climatePowerW")))
            row("Climate power signal", "空调功率信号", f(n(flow, "climatePowerW"), 0, " W"), source("climatePowerW", "ClimaPwrCns"),
                    "Reported signal; not verified as total HV climate load", "原厂信号；尚未证实等于完整高压空调负载");
        if (Double.isFinite(n(flow, "batteryClimatePowerW")))
            row("Battery climate power signal", "电池温控功率信号", f(n(flow, "batteryClimatePowerW"), 0, " W"), source("batteryClimatePowerW", "HvBattClimaPwr"),
                    "Reported signal; not used in the HV load breakdown", "原厂信号；暂不用于高压负载拆分");
        if (Double.isFinite(n(flow, "e22hDrivePowerW")))
            row("Drive power signal", "驱动功率信号", f(n(flow, "e22hDrivePowerW"), 0, " W"), source("e22hDrivePowerW", ""),
                    "Reported display power; not used in the HV load breakdown", "原厂能耗显示信号；暂不用于高压负载拆分");
        if (Double.isFinite(n(flow, "e22hOtherPowerW")))
            row("Other power signal", "其他负载功率信号", f(n(flow, "e22hOtherPowerW"), 0, " W"), source("e22hOtherPowerW", ""),
                    "Reported display power; not used in the HV load breakdown", "原厂能耗显示信号；暂不用于高压负载拆分");

        group("Charging", "充电");
        if (detailed) {
            String kind = flow == null ? "" : flow.optString("dx11ChargingKind");
            row("Charging type", "充电类型", "dc".equals(kind) ? t("DC charging", "直流充电") : "ac".equals(kind) ? t("AC charging", "交流充电") : "",
                    source("dx11ChargingKind", ""), "Vehicle-reported charging state", "依据车辆上报的充电状态");
            double cs = n(flow, "dx11ChargeState");
            row("Charge state", "充电状态", Double.isFinite(cs) ? f(cs, 0, "") + " (" + I18n.t(Lynk08Vhal.chargeStateLabel(cs)) + ")" : "",
                    source("dx11ChargeState", ""),
                    "0/1/3/4 idle or ended, 2 AC, 15/24/28 DC, 8 V2L", "0/1/3/4 空闲或结束，2 交流充，15/24/28 直流充，8 对外放电");
            double ps = n(flow, "dx11ConnectorState");
            row("Charge connector", "充电枪连接", Double.isFinite(ps) ? f(ps, 0, "") + " (" + I18n.t(Lynk08Vhal.connectorStateLabel(ps)) + ")" : "",
                    source("dx11ConnectorState", ""),
                    "10/18 disconnected, 2/9/13/14/19/20/21 connected", "10/18 未连接，2/9/13/14/19/20/21 已连接");
        }
        if (hy != null) {
            double plugType = n(hy, "chargePlugType");
            row("Charge plug type", "充电枪类型", Double.isFinite(plugType) ? I18n.t(Lynk08Vhal.plugTypeLabel(plugType)) : "",
                    source("chargePlugType", ""), "AC, DC or V2L plug classification", "交流、直流或对外放电枪类型");
            row("Max AC current limit", "交流最大电流限制", f(n(hy, "chargeMaxCurrentA"), 0, " A"), source("chargeMaxCurrentA", ""),
                    "Configured AC charging current limit", "车机设定的交流充电最大电流");
            row("AC charge power", "交流充电功率", f(n(hy, "acChargeW"), 0, " W"), source("acChargeW", ""),
                    "Active AC charging power reported by VDDM", "VDDM 上报的实时交流充电功率");
            row("V2L discharge power", "对外放电功率", f(n(hy, "v2lPowerW"), 0, " W"), source("v2lPowerW", ""),
                    "Active V2L external discharge power", "实时对外放电（V2L）功率");
            row("Last V2L energy", "单次对外放电量", f(n(hy, "v2lEnergyKwh"), 1, " kWh"), source("v2lEnergyKwh", ""),
                    "Energy delivered during the current or last V2L discharge", "本次或上次对外放电累计电量");
            double chrgMin = n(hy, "totalChrgMin");
            row("Last charge/discharge duration", "充放电时长", Double.isFinite(chrgMin) ? UiFormat.duration(chrgMin) : "",
                    source("totalChrgMin", ""), "Total duration reported by TotChrgDischTime", "车辆上报的充放电时长");
        }
        row("Energy of the last charge", "本次 / 上次充入", f(n(flow, "chargeKwh"), 1, " kWh"), source("chargeKwh", "TotSingleChrgEgy"), "Reported by the BMS", "BMS 上报");
        row("Charge time left", "充满剩余时间", f(n(flow, "chargeEtaMin"), 0, " min"), source("chargeEtaMin", "HvBattChrgnTiEstimd"), "Reported; 2047 = not charging", "车辆上报；2047 表示未在充电");
        row("Charge target", "充电目标 SOC", f(n(flow, "targetSoc"), 0, " %"), source("targetSoc", "PrpsnHvBattUsgOfChrgTarSOC"), "Reported", "车辆上报");
        row("DC charge power", "直流充电功率", f(n(d, "dcChargeKw"), 1, " kW"), source("dcChargeKw", "DCChaPwrAct"), "Reported", "车辆上报");
        row("AC charger", "交流充电机", join(" · ", f(n(flow, "obcV"), 0, " V"), f(n(flow, "obcA"), 1, " A")), sources("OnBdChrgrUAct / IAct", "obcV", "obcA"), "Reported", "车辆上报");
        if (hy == null && Double.isFinite(n(flow, "e22hAcChargeKw")))
            row("AC charge power", "交流充电功率", f(n(flow, "e22hAcChargeKw"), 1, " kW"), source("e22hAcChargeKw", ""),
                    "Reported by the vehicle", "车辆上报");

        if (hy != null) {
            group("Environment, safety & chassis", "环境、安全与车况");
            row("Cabin temperature", "座舱温度", f(n(hy, "cabinTempC"), 1, " °C"), source("cabinTempC", ""),
                    "Measured interior cabin temperature", "车内座舱实测温度");
            row("Ambient temperature", "车外环境温度", f(n(hy, "ambientTempC"), 1, " °C"), source("ambientTempC", ""),
                    "Measured exterior ambient temperature", "车外环境实测温度");
            double warn = n(hy, "batteryWarning");
            row("Battery status indicator", "电池状态指示", Double.isFinite(warn) ? I18n.t(Lynk08Vhal.batteryWarningLabel(warn)) : "",
                    source("batteryWarning", ""), "Vehicle HV battery warning indicator color", "车辆高压电池状态指示灯");
            double runaway = n(hy, "thermalRunaway");
            row("Thermal runaway monitor", "热失控监测", Double.isFinite(runaway) ? I18n.t(Lynk08Vhal.thermalRunawayLabel(runaway)) : "",
                    source("thermalRunaway", ""), "Battery thermal runaway warning status", "动力电池热失控告警监测状态");
            double precond = n(hy, "thermPrecond");
            row("Supercharge thermal conditioning", "超充预热/温控", Double.isFinite(precond) ? I18n.t(Lynk08Vhal.thermPrecondLabel(precond)) : "",
                    source("thermPrecond", ""), "Fast-charge battery thermal preconditioning status", "快充电池预热与温控状态");
            String tpmsP = join(" / ", f(n(hy, "tirePressureFl"), 1, ""), f(n(hy, "tirePressureFr"), 1, ""),
                    f(n(hy, "tirePressureRl"), 1, ""), f(n(hy, "tirePressureRr"), 1, ""));
            row("Tire pressure (FL/FR/RL/RR)", "胎压（左前/右前/左后/右后）", tpmsP.isEmpty() ? "" : tpmsP + " bar",
                    sources("", "tirePressureFl", "tirePressureFr", "tirePressureRl", "tirePressureRr"),
                    "Four-wheel TPMS pressure in bar", "四轮胎压传感器读数（bar）");
            String tpmsT = join(" / ", f(n(hy, "tireTempFl"), 0, ""), f(n(hy, "tireTempFr"), 0, ""),
                    f(n(hy, "tireTempRl"), 0, ""), f(n(hy, "tireTempRr"), 0, ""));
            row("Tire temperature (FL/FR/RL/RR)", "胎温（左前/右前/左后/右后）", tpmsT.isEmpty() ? "" : tpmsT + " °C",
                    sources("", "tireTempFl", "tireTempFr", "tireTempRl", "tireTempRr"),
                    "Four-wheel TPMS temperature in °C", "四轮胎温传感器读数（°C）");
            row("Next service mileage", "距下次保养里程", f(n(hy, "maintenanceKm"), 0, " km"), source("maintenanceKm", ""),
                    "Remaining distance to scheduled maintenance", "距离下次定期保养的剩余里程");
            row("Next service time", "距下次保养天数", f(n(hy, "maintenanceDays"), 0, t(" days", " 天")), source("maintenanceDays", ""),
                    "Remaining days to scheduled maintenance", "距离下次定期保养的剩余天数");
        }

        typed();

        group("Totals since reset", "清零后累计");
        if (!VehicleProfile.hasVerifiedCurrentDirection()) totals = null;
        row("Used", "用电", f(n(totals, "usedWh") / 1000, 2, " kWh"), "App", "Pack power out, integrated every second", "电池输出功率，每秒积分");
        row("Charged", "充电", f(n(totals, "chargedWh") / 1000, 2, " kWh"), "App", "Pack power in while plugged in", "插枪时电池输入功率积分");
        row("Regen", "动能回收", f(n(totals, "regenWh") / 1000, 2, " kWh"), "App", "Pack power in while driving", "行驶中电池输入功率积分");

        if (!withCells) return;
        group("Cell voltages", "单体电压");
        JSONArray cells = d.optJSONArray("cells");
        for (int i = 0; cells != null && i < cells.length(); i++) {
            JSONObject c = cells.optJSONObject(i);
            if (c == null) continue;
            row("Cell " + c.optInt("cell"), "单体 " + c.optInt("cell"), f(n(c, "millivolts"), 0, " mV"), source("cells", "PA_HvBattCellUIInfo_Res"), "Reported by the BMS", "BMS 上报");
        }
        group("Temperature sensors", "温度传感器");
        JSONArray temps = d.optJSONArray("cellTemps");
        for (int i = 0; temps != null && i < temps.length(); i++) {
            JSONObject c = temps.optJSONObject(i);
            if (c == null) continue;
            row("Sensor " + c.optInt("sensor"), "传感器 " + c.optInt("sensor"), f(n(c, "tempC"), 0, " °C"), source("cellTemps", "HvBattCellTInfo"), "Reported by the BMS", "BMS 上报");
        }
    }

    /** RFC 4180 CSV with a header row; UTF-8 (the caller adds a BOM so spreadsheet apps read the Chinese). */
    static String csv(List<Row> rows, String stamp) {
        StringBuilder b = new StringBuilder();
        b.append(cell(t("Exported", "导出时间"))).append(',').append(cell(stamp)).append('\n');
        b.append(String.join(",", cell(t("Group", "分组")), cell(t("Item", "项目")), cell(t("Value", "数值")),
                cell(t("Source", "来源")), cell(t("How it is worked out", "计算方式")))).append('\n');
        for (Row r : rows) b.append(String.join(",", cell(r.group), cell(r.item), cell(r.value), cell(r.source), cell(r.how))).append('\n');
        return b.toString();
    }

    private static String cell(String s) {
        String v = s == null ? "" : s;
        return v.contains(",") || v.contains("\"") || v.contains("\n") ? "\"" + v.replace("\"", "\"\"") + "\"" : v;
    }

    static String gearName(int gear) {
        switch (gear) {
            case 4: return "P";
            case 2: return "R";
            case 1: return "N";
            case 8: return "D";
            default: return String.valueOf(gear);
        }
    }

    private static double sigV(JSONObject sig, String key) {
        JSONObject q = sig == null ? null : sig.optJSONObject(key);
        return n(q, "v");
    }

    private static String src(JSONObject sig, String key) {
        JSONObject q = sig == null ? null : sig.optJSONObject(key);
        return q == null ? "" : q.optString("src", "");
    }

    private static double n(JSONObject o, String key) {
        Object v = o == null ? null : o.opt(key);
        return v instanceof Number ? ((Number) v).doubleValue() : Double.NaN;
    }

    /** The parts joined, a missing part as "—"; "" when every part is missing. */
    private static String join(String sep, String... parts) {
        boolean any = false;
        for (String p : parts) any |= !p.isEmpty();
        if (!any) return "";
        StringBuilder b = new StringBuilder();
        for (String p : parts) { if (b.length() > 0) b.append(sep); b.append(p.isEmpty() ? UiFormat.MISSING : p); }
        return b.toString();
    }

    /** A number with a unit, "" when not finite. */
    private static String f(double v, int decimals, String unit) {
        return Double.isFinite(v) ? String.format(Locale.US, "%." + decimals + "f", v) + unit : "";
    }
}
