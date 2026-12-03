package com.catfish.battery;

import java.util.Locale;

/**
 * Which car and which battery pack the app runs on.
 *
 * Model: Build.MODEL first, then the VHAL INFO_MODEL; the driver can pin it in Settings > Vehicle. The Galaxy E5 and
 * the overseas EX5 share the e245 platform and Build.PRODUCT (antora1000_e245); only the model tells them apart: "E245"
 * is the Galaxy E5, "Geely EX5" the EX5. "E245-A1" and other suffixed builds stay generic.
 *
 * Pack: everything is read from the car, nothing is looked up. Cells: frame 0 of the BMS cell struct
 * (PA_HvBattCellUIInfo_Res). Capacity: HvBattCap (Ah). Temperature sensors: HvBattCellTNr. Rated range: the car has no
 * signal for it (DstEstimdToEmptyForTarSoc1 read 395 km in rated mode on a 440 km E245: the range at the charge
 * target), so it is estimated from the car's rated remaining range across SOC ({@link RatedRangeEstimate}).
 * Nominal energy: cells x Ah x 3.2 V (LFP nominal; 116 x 133.5 Ah gives 49.55 kWh against the 49.52 published for the
 * 440 km Galaxy E5); shown as "nominal" only. The energy the app works with is the BMS's own usable window
 * (HvBattEgyAvlDcha1 + HvBattEgyAvlChrg1 from CAN, see PackEnergy), kept in prefs so it is known before the first read.
 */
final class VehicleProfile {
    enum Model {
        GALAXY_E5("银河 E5", "Galaxy E5", "E245"),
        EX5("吉利 EX5", "Geely EX5", "E245"),
        EX5_EMI("吉利 EX5 EM-i", "Geely EX5 EM-i", "P145"),
        // 2026 Galaxy Starship 7 EM-i (China; the EX5 EM-i abroad): a plug-in hybrid on the E245 data paths
        STARSHIP_7("银河星舰 7", "Galaxy Starship 7", "P145"),
        STARSHIP_7_2025("银河星舰 7（25 款）", "Galaxy Starship 7 (2025)", "P145"),
        GALAXY_L6_EMI("银河 L6 EM-i", "Galaxy L6 EM-i", "FS12-A1"),
        EX2("吉利 EX2", "Geely EX2", "E22"),
        // Geely Geome Xingyuan (China; Android 9 ECARX E02, Build.MODEL E22H / Build.PRODUCT IHU801G): EVCC CAPI route
        XINGYUAN("银河星愿", "Geome Xingyuan", "E22H"),
        LYNK_08("领克 08", "Lynk & Co 08", "DX11"),
        // 2026 Lynk & Co 08 EM-P (DX11-A1, GEEA 3.0): an E245-family data car, not the 2023 DX11's protocol
        LYNK_08_2026("领克 08（26 款）", "Lynk & Co 08 (2026)", "DX11-A1"),
        G733("G733", "G733", "G733"),
        G636("G636", "G636", "G636"),
        GENERIC("--", "--", "");

        final String zh, en, code;

        Model(String zh, String en, String code) { this.zh = zh; this.en = en; this.code = code; }

        String title() { return displayTitle(this, android.os.Build.MODEL, android.os.Build.PRODUCT, I18n.zh()); }
    }

    /** Nominal LFP cell voltage. */
    static final double CELL_V = 3.2;
    static final int MAX_CELLS = 200, MAX_SENSORS = 24;
    /** ShowTypOfDTESet: 1 = rated (NormalType), 2 = dynamic. */
    static final int RANGE_RATED = 1, RANGE_DYNAMIC = 2;

    private static volatile Model model = Model.GENERIC;
    private static volatile Model manualModel;
    private static volatile int seenCells, seenSensors, maxSensor, usableWh;
    private static volatile double seenAh = Double.NaN, reportedWh = Double.NaN;
    private static volatile android.content.SharedPreferences store;

    private VehicleProfile() { }

    static final class Identification {
        final Model model;
        final String source;
        final boolean familyNameOnly;

        Identification(Model model, String source) {
            this(model, source, false);
        }

        Identification(Model model, String source, boolean familyNameOnly) {
            this.model = model;
            this.source = source;
            this.familyNameOnly = familyNameOnly;
        }
    }

    private static final Identification UNKNOWN = new Identification(Model.GENERIC, "");
    private static volatile String modelSource = "";
    private static volatile boolean otherDx11Generation, familyNameOnly;

    static Model detectModel(String buildModel, String buildProduct, String vhalInfoModel) {
        return identify(buildModel, buildProduct, vhalInfoModel).model;
    }

    /** Use an identifying build before the optional global INFO_MODEL. Some vehicles share the same VHAL string. */
    static Identification identify(String buildModel, String buildProduct, String vhalInfoModel) {
        String m = norm(buildModel), info = norm(vhalInfoModel);
        VehiclePlatform platform = VehiclePlatform.of(buildProduct);
        // Bosch/QNX head units share PRODUCT=ecarx with unrelated vehicles: exact MODEL only.
        if (m.equals("g733")) return new Identification(Model.G733, "Build.MODEL");
        if (m.equals("g636")) return new Identification(Model.G636, "Build.MODEL");
        // the 2026 Lynk 08 checked on a car (2026-12-02: Build.MODEL DX11-A1, PRODUCT DHU065L, INFO_MODEL 999722 as on the
        // Galaxy E5): before the guard that keeps other DX11 builds off the 2023 protocol
        if (m.equals(LYNK_08_2026_BUILD)) return new Identification(Model.LYNK_08_2026, "Build.MODEL");
        if (otherDx11Build(m, buildProduct)) return UNKNOWN;
        // only the build checked on a car (2026-12-02: Build.MODEL P145-A1-E04, Build.PRODUCT DHU650G, INFO_MODEL
        // 512068); other suffixed P145 builds stay generic until one is checked
        if (m.equals(STARSHIP_7_BUILD)) return new Identification(Model.STARSHIP_7, "Build.MODEL");
        // Owner-confirmed 2025 Starship 7, Android 9 / IHU039G. Match the bare model only, not P145 variants
        // or the overseas EX5 EM-i identified by its product platform.
        if (m.equals("p145")) return new Identification(Model.STARSHIP_7_2025, "Build.MODEL");
        // Owner-supplied diagnostic, 2026-12-02: Android 9 FS12-A1 / IHU040G. The head-unit product is not
        // a vehicle platform code; do not rename all P145 / EX5 EM-i cars as the reference APK did.
        if (m.equals("fs12-a1")) return new Identification(Model.GALAXY_L6_EMI, "Build.MODEL");
        // Checked on real car 2026-12-03: Android 9 ECARX E02 (Build.PRODUCT IHU801G).
        // ro.product.model is E22H, while ECARX framework exposes Build.MODEL with underscore trim suffixes
        // (e.g. "E22H___7", "E22H___5", "E22H___4"). Exclude dash-suffixed variants like "E22H-B1" (aligned with
        // EX2/E245) as well as overseas EX2 (E22) and generic IHU801G builds.
        if (e22hCode(m)) return new Identification(Model.XINGYUAN, "Build.MODEL");
        if (oldDx11Code(m)) return new Identification(Model.LYNK_08, "Build.MODEL");
        if (platform == VehiclePlatform.LYNK_08) return new Identification(Model.LYNK_08, "Build.PRODUCT");
        if (m.equals("e245")) return new Identification(Model.GALAXY_E5, "Build.MODEL");
        // Some EM-i builds also call themselves Geely EX5.
        if (platform == VehiclePlatform.EX5_EMI) return new Identification(Model.EX5_EMI, "Build.PRODUCT");
        Model named = geelyName(m);
        if (named != null) return new Identification(named, "Build.MODEL");
        if (platform == VehiclePlatform.EX2) return new Identification(Model.EX2, "Build.PRODUCT");
        if (m.contains("e245-")) return UNKNOWN;
        if (platform == VehiclePlatform.EX5 && m.isEmpty() && info.equals("999722"))
            return new Identification(Model.GALAXY_E5, "Build.PRODUCT + VHAL INFO_MODEL");
        // The 2026 Lynk 08 also bears the same marketing name. Only an exact old-generation identifier
        // selects DX11 telemetry when the product is unknown. A driver can still pick the profile manually.
        if (platform == null && oldDx11Code(info)) return new Identification(Model.LYNK_08, "VHAL INFO_MODEL");
        if (platform == null && isLynk08Name(m)) return new Identification(Model.LYNK_08, "Build.MODEL", true);
        if (platform == null && isLynk08Name(info)) return new Identification(Model.LYNK_08, "VHAL INFO_MODEL", true);
        named = geelyName(info);
        return named == null ? UNKNOWN : new Identification(named, "VHAL INFO_MODEL");
    }

    static final String STARSHIP_7_BUILD = "p145-a1-e04", LYNK_08_2026_BUILD = "dx11-a1";

    private static boolean oldDx11Code(String model) {
        return model.equals("dx11") || model.equals("se1000_dx11_slave");
    }

    private static boolean e22hCode(String model) {
        return model.equals("e22h") || model.startsWith("e22h_");
    }

    private static boolean otherDx11Build(String model, String product) {
        return (model.startsWith("dx11-") && !model.equals(LYNK_08_2026_BUILD)) || VehiclePlatform.isDx11Variant(product);
    }

    private static boolean isLynk08Name(String name) {
        String compact = name.replace(" ", "");
        return compact.equals("领克08") || compact.equals("领克08em-p")
                || compact.equals("lynk&co08") || compact.equals("lynk&co08em-p");
    }

    private static Model geelyName(String name) {
        if (name.equals("galaxy e5") || name.equals("geely galaxy e5")
                || name.replace(" ", "").equals("银河e5")) return Model.GALAXY_E5;
        if (name.contains("ex5 em-i") || name.contains("ex5 emi")) return Model.EX5_EMI;
        if (name.contains("ex5")) return Model.EX5;
        if (name.contains("ex2")) return Model.EX2;
        if (name.contains("xingyuan") || name.replace(" ", "").contains("星愿")) return Model.XINGYUAN;
        return null;
    }

    /** Nominal kWh: cells x Ah x the chemistry's nominal cell voltage; NaN unless both are known. */
    static double nominalKwh(int cells, double ah) {
        return usesE245Protocols() && cells > 0 && Double.isFinite(ah) && ah > 0 ? cells * ah * nominalCellVolts() / 1000 : Double.NaN;
    }

    /** A cell above this is no LFP (its charge limit is 3.65 V): the pack is an NMC one. */
    static final double NMC_CELL_V = 3.75, NMC_NOMINAL_V = 3.65;
    static final String KEY_CHEMISTRY = "packChemistry";
    private static volatile boolean nmc;

    /**
     * The nominal cell voltage: 3.2 V (LFP, the Galaxy E5 and EX5) unless a cell was ever seen above NMC_CELL_V, then
     * 3.65 V (NMC). Owner, 2026-12-01: the 3.2 V was fixed in the code, wrong for any NMC model added later.
     */
    static double nominalCellVolts() { return nmc ? NMC_NOMINAL_V : CELL_V; }

    static boolean nmcPack() { return nmc; }

    /** The highest cell now (V): one above NMC_CELL_V marks the pack NMC for good. */
    static void observeCellMax(double volts) {
        if (!usesE245Protocols() || nmc || !(volts > NMC_CELL_V && volts < 4.5)) return;
        nmc = true;
        android.content.SharedPreferences p = store;
        if (p != null) p.edit().putBoolean(packKey(KEY_CHEMISTRY), true).apply();
    }

    /** P1 P2 P3 P4 cell counts: the larger halves first, so 118 = 30 30 29 29 (the EX5 drawing) and 134 = 34 34 33 33. */
    static int[] modules(int cells) {
        int base = cells / 4, extra = cells % 4;
        int[] out = new int[4];
        for (int i = 0; i < 4; i++) out[i] = base + (i < extra ? 1 : 0);
        return out;
    }

    /** First cell of each module P1..P4 in cell-number order. */
    static int[] moduleStarts(int cells) {
        int[] sizes = modules(cells), starts = new int[4];
        for (int i = 0, at = 1; i < 4; at += sizes[i++]) starts[i] = at;
        return starts;
    }

    // ---- live state ----

    static final String KEY_MODEL = "vehicleModel", KEY_USABLE = "usableWh", KEY_SOC_WINDOW = "socWindow", KEY_RATED_POINTS = "ratedRangePoints", AUTO = "auto";
    private static final long RATED_SAVE_MS = 60_000L;
    private static final RatedRangeEstimate rated = new RatedRangeEstimate();
    private static volatile long ratedSavedAt;
    private static volatile boolean ratedDirty;

    /** Detects the model, applies the driver's pinned model and restores the usable window seen before. */
    static synchronized void init(android.content.Context context) {
        android.content.SharedPreferences prefs = context.getApplicationContext().getSharedPreferences(I18n.PREFS, android.content.Context.MODE_PRIVATE);
        if (store != null) return; // The service and activity share one identity, including late VHAL results.
        store = prefs;
        otherDx11Generation = otherDx11Build(norm(android.os.Build.MODEL), android.os.Build.PRODUCT);
        Identification build = identify(android.os.Build.MODEL, android.os.Build.PRODUCT, null);
        model = build.model;
        modelSource = build.source;
        familyNameOnly = build.familyNameOnly;
        manualModel = modelOf(prefs.getString(KEY_MODEL, AUTO));
        restorePack();
    }

    // Keep the original keys for existing installations. An 08 may already have run the older
    // app as a generic vehicle; its old E245-derived SOC window is not evidence about this pack.
    private static String packKey(String key) {
        if (usesE245Protocols()) return key;
        if (usesBoschSignals()) return model().name().toLowerCase(Locale.ROOT) + "." + key;
        return (usesLynk08Signals() ? "lynk08." : usesE22hCapiSignals() ? "e22h." : "unmatched.") + key;
    }

    private static void restorePack() {
        nmc = false;
        flowWhPerSoc = Double.NaN;
        seenCells = 0;
        seenSensors = 0;
        maxSensor = 0;
        seenAh = reportedWh = Double.NaN;
        usableWh = 0;
        socMin = socMax = Double.NaN;
        ratedSavedAt = 0;
        ratedDirty = false;
        rated.load(null);
        BatterySettings.defaultCurrency = chinaMarket() ? "CNY" : "THB";
        android.content.SharedPreferences p = store;
        if (p == null) return;
        nmc = usesE245Protocols() && p.getBoolean(packKey(KEY_CHEMISTRY), false);
        usableWh = p.getInt(packKey(KEY_USABLE), 0);
        String[] w = p.getString(packKey(KEY_SOC_WINDOW), "").split(",");
        if (usesE245Protocols() && w.length == 2) try {
            double min = Double.parseDouble(w[0]), max = Double.parseDouble(w[1]);
            if (min >= 0 && min < max && max <= 100) { socMin = min; socMax = max; }
        } catch (NumberFormatException ignored) { }
        rated.load(p.getString(packKey(KEY_RATED_POINTS), null));
    }

    static void save(android.content.Context context, String modelName) {
        context.getApplicationContext().getSharedPreferences(I18n.PREFS, android.content.Context.MODE_PRIVATE).edit()
                .putString(KEY_MODEL, modelOf(modelName) == null ? AUTO : modelName).apply();
        setManual(modelOf(modelName));
    }

    static Model modelOf(String name) {
        for (Model m : Model.values()) if (m.name().equals(name)) return m;
        return null;
    }

    static Model detectedModel() { return model; }
    static Model manualChoice() { return manualModel; }

    static synchronized void applyIdentity(Identification identity) {
        if (!acceptsIdentity(identity)) return;
        String previous = packKey("");
        model = identity.model;
        modelSource = identity.source;
        familyNameOnly = identity.familyNameOnly;
        if (!previous.equals(packKey(""))) restorePack();
        BatterySettings.defaultCurrency = chinaMarket() ? "CNY" : "THB";
    }

    static boolean acceptsIdentity(Identification found) {
        return found.model != Model.GENERIC
                && !(found.familyNameOnly && model == Model.LYNK_08 && !familyNameOnly);
    }

    static synchronized void setDetectedModel(Model m) {
        String previous = packKey("");
        model = m == null ? Model.GENERIC : m;
        familyNameOnly = false;
        if (!previous.equals(packKey(""))) restorePack();
        BatterySettings.defaultCurrency = chinaMarket() ? "CNY" : "THB";
    }

    static synchronized void setManual(Model m) {
        String previous = packKey("");
        manualModel = m;
        if (!previous.equals(packKey(""))) restorePack();
    }

    /** Frame 0 of the cell struct; the latest count wins (a reconnect re-reads it). */
    static synchronized void observeCells(int cells) {
        if (cells > 0 && cells <= MAX_CELLS) seenCells = cells;
    }

    /** HvBattCap (Ah). */
    static synchronized void observeCapacity(double ah) {
        if (Double.isFinite(ah) && ah > 0) seenAh = ah;
    }

    /** Head-unit capacity in Wh. It may change, and is neither a nameplate nor a usable window. */
    static synchronized void observeNominalWh(double wh) {
        if (usesLynk08Signals()) reportedWh = Double.isFinite(wh) && wh >= 1000 && wh <= 300_000 ? wh : Double.NaN;
    }

    /** HvBattCellTNr: the number of temperature sensors. */
    static synchronized void observeSensorCount(int count) {
        if (count > 0 && count <= MAX_SENSORS) seenSensors = count;
    }

    /** A sensor number on the temperature multiplex, for cars without HvBattCellTNr. */
    static synchronized void observeSensorNumber(int number) {
        if (number > maxSensor && number <= MAX_SENSORS) maxSensor = number;
    }

    /**
     * The BMS's usable window (HvBattEgyAvlDcha1 + HvBattEgyAvlChrg1, Wh). Saved when it moves by 100 Wh or more, so a
     * restart has it before the first CAN read without writing prefs every 30 s.
     */
    static synchronized void observeUsableEnergy(double wh) {
        if (!Double.isFinite(wh) || wh < 1000 || wh > 300_000) return;
        int rounded = (int) Math.round(wh), before = usableWh;
        usableWh = rounded;
        android.content.SharedPreferences p = store;
        if (p != null && Math.abs(rounded - before) >= 100) p.edit().putInt(packKey(KEY_USABLE), rounded).apply();
    }

    /** SOC and the car's rated remaining range at the same moment, for the rated range estimate; saved at most once a minute. */
    static synchronized void observeRatedRemain(double soc, double remainKm, long ts) {
        if (rated.observe(soc, remainKm, ts)) ratedDirty = true;
        if (!ratedDirty || ts - ratedSavedAt < RATED_SAVE_MS) return;
        ratedDirty = false;
        ratedSavedAt = ts;
        android.content.SharedPreferences p = store;
        if (p != null) p.edit().putString(packKey(KEY_RATED_POINTS), rated.save()).apply();
    }

    private static volatile double socMin = Double.NaN, socMax = Double.NaN;

    /**
     * HvBattSocLimMin / Max (CAN 0x293): the SOC window the BMS lets the car use. The cluster shows the BMS SOC inside it,
     * (SOC - min) / (max - min): with 3 .. 100 % on the Galaxy E5 this matched the cluster on 110 of 111 EVCC fleet logs
     * (the other one off by 1 %, a reading taken mid-change). Saved so it is known while the CAN frame is not forwarded.
     */
    static synchronized void observeSocWindow(double min, double max) {
        if (!usesE245Protocols() || !(min >= 0 && min < max && max <= 100)) return;
        boolean changed = Math.abs(min - socMin) > 0.01 || Math.abs(max - socMax) > 0.01 || Double.isNaN(socMin);
        socMin = min; socMax = max;
        android.content.SharedPreferences p = store;
        if (changed && p != null) p.edit().putString(packKey(KEY_SOC_WINDOW), min + "," + max).apply();
    }

    /** The cluster's SOC for a BMS SOC (one decimal more than the cluster); NaN until the window is known. */
    static double displaySoc(double bmsSoc) {
        // FS12-A1 reports 47 % on the cluster with BMS 47.4 %. Mapping through its 3..100 window would
        // incorrectly show 45.8 %. Use the explicit cluster signal, without inventing fractional precision.
        if (readsCapiHybridTelemetry()) return Double.NaN;
        if (bmsSocIsDisplayedSoc()) return Double.isFinite(bmsSoc) ? Math.max(0, Math.min(100, bmsSoc)) : Double.NaN;
        double min = socMin, max = socMax;
        if (!Double.isFinite(bmsSoc) || !(max > min)) return Double.NaN;
        return Math.max(0, Math.min(100, (bmsSoc - min) / (max - min) * 100));
    }

    static double socWindowMin() { return socMin; }
    static double socWindowMax() { return socMax; }

    /** The BMS's usable window in Wh (live, else the last one seen); 0 until the first CAN read. */
    static int usableWh() { return usableWh; }

    static Model model() {
        Model m = manualModel;
        return m != null ? m : model;
    }

    static boolean modelManual() { return manualModel != null; }

    /**
     * Whether the BECM's SOH (UDS DID 496D through Dxapp's VehicleDiagIF) can be read. Not on the Galaxy E5: its
     * firmware has no com.geely.udsmiddleware.VehicleDiagIF (ClassNotFoundException on the car, 2026-12-01), so its SOH
     * comes from the BMS over CAN (HvBattEgyCdn, canspi) alone.
     */
    static boolean becmSohReadable() {
        // the cars it was written for; a model added later (the Starship 7 reads its SOH over CAN) is never sent the
        // diagnostic request until it is checked on that car
        Model m = model();
        return usesE245Protocols() && (m == Model.EX5 || m == Model.EX5_EMI || m == Model.EX2);
    }

    /** A China-market car: prices in CNY by default. */
    private static boolean chinaMarket() {
        return !usesE245Protocols() || model == Model.GALAXY_E5 || model == Model.STARSHIP_7 || model == Model.LYNK_08_2026
                || model == Model.GALAXY_L6_EMI || model == Model.STARSHIP_7_2025 || model == Model.XINGYUAN;
    }

    /** The 2026 Galaxy Starship 7 EM-i on the E245 data paths: a plug-in hybrid (see the capabilities below). */
    private static boolean starship7() { return usesE245Protocols() && model() == Model.STARSHIP_7; }

    /**
     * The GEEA 3.0 plug-in hybrids on the E245 data paths: the 2026 Galaxy Starship 7 (P145-A1-E04) and the 2026 Lynk 08
     * (DX11-A1). Both carry the E245 APVP names and CAN layout (their DBCs 24R3U1 / 26R1U10 match bit for bit, but for
     * TotDstTrvld), with a combined RANGE_REMAINING and dead thermal powers (EVCC fleet logs, 2026-12-02).
     */
    private static boolean geea3Hybrid() {
        return usesE245Protocols() && (model() == Model.STARSHIP_7 || model() == Model.LYNK_08_2026);
    }

    enum Route { E245, DX11, BOSCH_EVCC, E22H, UNMATCHED }

    static Route routeFor(Model detected, Model selected) {
        return routeFor(detected, selected, familyNameOnly);
    }

    static Route routeFor(Model detected, Model selected, boolean familyOnly) {
        if (otherDx11Generation || (familyOnly && selected == null)) return Route.UNMATCHED;
        boolean boschDetected = detected == Model.G733 || detected == Model.G636;
        boolean boschSelected = selected == Model.G733 || selected == Model.G636;
        if (boschDetected) return selected == null || selected == detected ? Route.BOSCH_EVCC : Route.UNMATCHED;
        if (boschSelected) return detected == Model.GENERIC ? Route.BOSCH_EVCC : Route.UNMATCHED;
        if ((detected == Model.GALAXY_L6_EMI || detected == Model.STARSHIP_7_2025 || detected == Model.XINGYUAN)
                && selected != null && selected != detected)
            return Route.UNMATCHED;
        // a 2026 Lynk 08 never reads through the 2023 DX11's vendor ids, even when that model is picked by hand
        if (detected == Model.LYNK_08_2026 && selected == Model.LYNK_08) return Route.UNMATCHED;
        Model active = selected == null ? detected : selected;
        if (active == Model.LYNK_08) return Route.DX11;
        if (detected == Model.LYNK_08) return Route.UNMATCHED;
        if (active == Model.XINGYUAN) return Route.E22H;
        return Route.E245;
    }

    static Route route() { return routeFor(model, manualModel); }
    static boolean usesBoschSignals() { return route() == Route.BOSCH_EVCC; }
    /** No audited native fallback exists for these head units, including a mismatched manual profile. */
    static boolean usesEvccOnlySignals() {
        return usesBoschSignals() || usesE22hCapiSignals()
                || model == Model.G733 || model == Model.G636 || model == Model.XINGYUAN;
    }
    static boolean usesLynk08Signals() { return route() == Route.DX11; }
    static boolean usesE22hCapiSignals() { return route() == Route.E22H; }
    static boolean usesE245Protocols() { return route() == Route.E245; }
    /** Whether the built-in localhost VHAL (:40004) / APVP (:40005) gRPC daemons exist on this vehicle route. */
    static boolean hasNativeGrpcStreams() { return usesE245Protocols() || usesLynk08Signals(); }
    static boolean supportsCanOdometerOverride() { return usesLynk08Signals(); }
    static boolean hasNativeCarPropertyReadings() { return usesLynk08Signals(); }
    // CAPI hybrids require their independently audited firmware gates as well as the model capability.
    static boolean usesE245CanLayout() { return usesE245Protocols() && !readsCapiHybridTelemetry(); }
    static boolean usesL6CanLayout() { return usesE245Protocols() && model() == Model.GALAXY_L6_EMI; }
    static boolean usesP145CanLayout() { return usesE245Protocols() && model() == Model.STARSHIP_7_2025; }
    static boolean hasNativeCanStream() { return usesE245CanLayout() || usesL6CanLayout() || usesP145CanLayout(); }
    static boolean readsCapiHybridTelemetry() {
        return usesE245Protocols() && (model() == Model.GALAXY_L6_EMI || model() == Model.STARSHIP_7_2025);
    }
    /** L6 has verified AdaptAPI cluster fields; bare P145 reads its own APVP cluster / fuel signals. */
    static boolean hasAdaptApiHybridCluster() { return readsCapiHybridTelemetry() && model() == Model.GALAXY_L6_EMI; }
    static boolean hasApvpHybridFuelReadings() { return readsCapiHybridTelemetry() && model() == Model.STARSHIP_7_2025; }
    /** Both Android 9 CAPI hybrids report 150000 Wh placeholders for capacity and energy left. */
    static boolean batteryLevelIsUnreported() { return readsCapiHybridTelemetry(); }
    static boolean reportsPackCapacity() { return usesLynk08Signals(); }

    /** Positive pack current = discharge out of the pack, negative = charge/regen in (verified live on E245, DX11 and E22H AC charge). */
    static boolean hasVerifiedCurrentDirection() { return usesE245Protocols() || usesLynk08Signals() || usesE22hCapiSignals(); }

    static boolean hasLfpReference() { return usesE245Protocols() && !nmc; }

    /** Whether to draw the 3D pack schematic and live energy-flow overlay. */
    static boolean showsPackSchematic() { return usesE245Protocols() || usesLynk08Signals() || usesE22hCapiSignals(); }

    /** Audited pack V/I without verified internals or current direction: show an external shell and neutral readings. */
    static boolean showsBasicPackElectricalReadings() { return usesBoschSignals(); }

    /** EX5/E245-specific pack defaults (118 cells, 12 named temperature sensor positions, per-cell view layout). */
    static boolean hasEx5PackDrawing() { return usesE245Protocols(); }

    /**
     * The car exposes no BMS cell/SOH/window detail: no cell voltages, multi-point pack temperatures, SOH, BMS SOC
     * window, BMS energy left or room to full. Applies to Bosch G733/G636, DX11 (2023 Lynk & Co 08 EM-P) and E22H
     * (Geome Xingyuan, which reports pack average temperature only). No SOH or Health page is shown; Bosch retains
     * the Cells entry with an unavailable explanation.
     */
    static boolean bmsDetailNotReported() { return usesBoschSignals() || usesLynk08Signals() || usesE22hCapiSignals(); }

    /**
     * The pages leave out what the car does not give instead of showing "--" (owner, 2026-12-02, on the Lynk 08: what
     * cannot be had is not shown at all). A value that comes later (a charge, a fit, a measurement) appears then.
     */
    static boolean hidesUnavailableReadings() {
        return usesBoschSignals() || usesLynk08Signals() || usesE22hCapiSignals() || geea3Hybrid() || readsCapiHybridTelemetry();
    }

    /** Bosch retains the Cells entry with an honest unavailable state; other routes keep their existing policy. */
    static boolean showsCellsView() { return usesBoschSignals() || !bmsDetailNotReported(); }

    /** The Health page (SOH and the BMS's usable energy over time) has something to show on this car. */
    static boolean showsHealthPage() { return !bmsDetailNotReported(); }

    /** The car has no 12 V battery sensor SOC (DX11 and E22H report the 12 V system voltage only). */
    static boolean lvSocNotReported() {
        // the Starship 7's 12 V sensor sends BattSocRaw 0 % and BattURaw 5 V (APVP and CAN, 2026-12-02): no sensor
        return usesLynk08Signals() || usesE22hCapiSignals() || starship7();
    }

    /** A plug-in hybrid: the engine can drive the wheels or charge the pack, so driving use counts electric km only. */
    static boolean hasCombustionEngine() { return usesBoschSignals() || usesLynk08Signals() || geea3Hybrid() || readsCapiHybridTelemetry(); }

    /**
     * VHAL RANGE_REMAINING is the combined electric + fuel range (Starship 7: 319 = 198 electric + 121 fuel,
     * 2026-12-02): the electric range is SENSOR_TYPE_ENDURANCE_MILEAGE_EV, and the combined one is shown as such.
     */
    static boolean rangeRemainingIsCombined() { return geea3Hybrid() || readsCapiHybridTelemetry(); }

    /**
     * The rated-condition range and the range at the charge target (DstEstimdToEmptyForDrvgElecPred / ForTarSoc1)
     * read 0 here whatever the charge (APVP and CAN, 2026-12-02): a 0 is "not given", not an empty pack.
     */
    static boolean zeroRangeIsUnreported() { return geea3Hybrid() || readsCapiHybridTelemetry(); }

    /** Verified boot-time empty fuel pair on the GEEA 3 hybrids only, not an Android 9 empty tank. */
    static boolean zeroFuelPairIsUnreported() { return geea3Hybrid(); }

    /** The car's own DBC puts TotDstTrvld in ZCU_CANFD2 0x3F (0x103 there is a head-unit settings frame). */
    static boolean totDistanceInZcu2Frame3F() { return geea3Hybrid(); }

    /**
     * Cabin climate and battery thermal loads come from the energy-distribution signals ({@code AcEgyDistbn} /
     * {@code ThmEgyDistbn}, mapped to VHAL {@code TRIP_ED_CLIMATE_ENERGY_FLOW} / {@code TRIP_ED_BATTERY_ENERGY_FLOW}
     * on the 2026 Starship 7) rather than {@code HvCabinThermPwrCns} / {@code HvBattThermPwrCns}, which stay 0 W or
     * are absent on these hybrids. Verified on live P145-A1-E04 (2026-12-03, PTC heating) and real-car diagnostics for
     * bare P145 (2026-12-03) and FS12-A1 (2026-12-02, A/C cooling).
     */
    static boolean usesEnergyDistributionThermalLoads() {
        return usesE245Protocols() && (model() == Model.STARSHIP_7 || readsCapiHybridTelemetry());
    }

    /**
     * Cabin climate and battery thermal HV loads are not separately reported on DX11-A1 (keeps them hidden until
     * AcEgyDistbn / ThmEgyDistbn are verified on a live car with HVAC active) or E22H (exposes only a coarse
     * unverified AC power byte in 0x2870035c and no battery thermal power).
     */
    static boolean thermalPowerNotReported() {
        return (geea3Hybrid() && !usesEnergyDistributionThermalLoads()) || usesE22hCapiSignals();
    }

    /**
     * The cluster's SOC is the BMS SOC itself (DX11-A1: 86.65 -> 87, 54.55 -> 55, 25.85 -> 26 in 25 fleet logs; Starship 7:
     * 98.65 -> 99): no mapping through the CAN SOC window (1 .. 100 % there), which fits the Galaxy E5 only.
     */
    static boolean bmsSocIsDisplayedSoc() { return geea3Hybrid(); }

    /** Fuel level and range, combined range and engine speed are read on the E245 paths (VHAL + APVP). */
    static boolean readsE245HybridTelemetry() { return geea3Hybrid() || readsCapiHybridTelemetry(); }

    /**
     * The odometer comes in whole km only (no CAN 0.1 km feed): trips refine it by integrating the speed between the
     * counter's steps (OdometerRefiner).
     */
    static boolean refinesOdometerBySpeed() { return usesLynk08Signals(); }

    /** Cells to draw: the count the BMS reported, else 118 (the EX5 drawing) until the first struct. */
    static int cellCount() {
        int seen = seenCells;
        return seen > 0 ? seen : hasEx5PackDrawing() ? 118 : 0;
    }

    static int seenCells() { return seenCells; }

    /** HvBattCap in Ah; NaN until reported. */
    static double capacityAh() { return seenAh; }

    /** Temperature sensors: HvBattCellTNr, else the highest number seen, else 12 (the schematic's anchors). */
    static int sensorCount() {
        if (seenSensors > 0) return seenSensors;
        return maxSensor > 0 ? maxSensor : hasEx5PackDrawing() ? 12 : 0;
    }

    /** The estimated rated range at 100 % in km; 0 until the car's readings span enough SOC. */
    static int ratedRangeKm() { return rated.km(System.currentTimeMillis()); }

    /** Rated km per 100 SOC points from the same estimate, for trips without the rated remaining range; NaN until then. */
    static double ratedKmPer100Soc() { return rated.kmPer100Soc(System.currentTimeMillis()); }

    /** Reported pack Wh when available, otherwise the observed cells and chemistry on supported packs. */
    static double energyKwh() { return Double.isFinite(reportedWh) ? reportedWh / 1000 : nominalKwh(seenCells, seenAh); }

    /** Usable Wh per SOC %: the BMS window / 100, the level of the energy left at a SOC ("≈" energy left); NaN until known. */
    static double whPerSoc() {
        int wh = usableWh;
        return wh > 0 ? wh / 100d : Double.NaN;
    }

    private static volatile double flowWhPerSoc = Double.NaN;

    /**
     * Energy that leaves the pack per SOC point, measured over recent drives (EnergyModel.whPerSoc), for SOC changes
     * turned into energy (parking drain, a charge the head unit slept through); the window / 100 until measured. The
     * window over-states a change: the BMS's available energy also climbs as the pack warms on a drive (owner's car,
     * 2026-12-01: the energy left fell 363-373 Wh per point against 433 for the window).
     */
    static double whPerSocFlow() {
        double f = flowWhPerSoc;
        return Double.isFinite(f) ? f : whPerSoc();
    }

    static boolean whPerSocMeasured() { return Double.isFinite(flowWhPerSoc); }

    /** From EnergyLedger after a trip; anything outside 100 .. 5000 Wh per point is not a pack and is dropped. */
    static void setMeasuredWhPerSoc(double wh) { flowWhPerSoc = hasVerifiedCurrentDirection() && wh > 100 && wh < 5000 ? wh : Double.NaN; }

    /** "116 串 · 133.5 Ah · 标称 49.6 kWh" from what the BMS reported; "" before the first struct. */
    static String packSummary() {
        int cells = seenCells;
        double ah = seenAh, kwh = energyKwh();
        java.util.List<String> parts = new java.util.ArrayList<>(3);
        if (cells > 0) parts.add(cells + (I18n.zh() ? " 串" : " cells"));
        if (Double.isFinite(ah)) parts.add(UiFormat.fixed(ah, 1, " Ah"));
        if (Double.isFinite(kwh)) parts.add(I18n.t(reportsPackCapacity() ? "Reported pack capacity" : "nominal") + " " + UiFormat.fixed(kwh, 1, " kWh"));
        return String.join(" · ", parts);
    }

    /** The car's name under the app name: "银河 E5". */
    static String title() { return model().title(); }

    /** An unrecognized profile still has a device-reported model code; this label never selects a protocol. */
    static String displayTitle(Model selected, String buildModel, String buildProduct, boolean chinese) {
        if (selected != Model.GENERIC) return chinese ? selected.zh : selected.en;
        for (String raw : new String[]{buildModel, buildProduct}) {
            if (raw == null) continue;
            String code = raw.trim().replaceAll("[\\p{Cntrl}]+", " ");
            if (!code.isEmpty() && !"unknown".equalsIgnoreCase(code) && !"null".equalsIgnoreCase(code)) return code;
        }
        return UiFormat.MISSING;
    }

    /** JSON for the pages. */
    static String json() {
        double kwh = energyKwh(), ah = seenAh;
        int ratedKm = ratedRangeKm();
        return "{\"model\":\"" + model().name() + "\",\"modelName\":" + org.json.JSONObject.quote(title())
                + ",\"packSummary\":\"" + packSummary() + "\",\"cells\":" + cellCount() + ",\"sensors\":" + sensorCount()
                + ",\"seenCells\":" + seenCells + ",\"ah\":" + (Double.isFinite(ah) ? ah : "null")
                + ",\"kwh\":" + (usesE245Protocols() && Double.isFinite(kwh) ? Math.round(kwh * 100) / 100d : "null")
                + ",\"reportedKwh\":" + (Double.isFinite(reportedWh) ? reportedWh / 1000 : "null")
                + ",\"ratedKm\":" + (ratedKm > 0 ? ratedKm : "null") + ",\"usableWh\":" + (usableWh > 0 ? usableWh : "null")
                + ",\"measuredWhPerSoc\":" + (whPerSocMeasured() ? Math.round(flowWhPerSoc * 10) / 10d : "null")
                + ",\"modelSource\":\"" + modelSource + "\",\"modelAuto\":" + !modelManual() + "}";
    }

    /** Test hook: forget everything observed and pinned. */
    static void reset() {
        model = Model.GENERIC; manualModel = null; store = null; modelSource = ""; otherDx11Generation = familyNameOnly = false;
        restorePack();
    }

    private static String norm(String s) { return s == null ? "" : s.trim().toLowerCase(Locale.ROOT); }
}
