package com.catfish.battery;

import android.content.Context;

import java.io.File;

/**
 * One battery reader + logger shared by every consumer (the web console and the in-app Battery
 * category), so the APVP subscription, the CSV logger exist once no matter
 * how many views show the data. Reference counted: the first acquire starts them, the last release
 * stops them.
 */
final class BatteryDataHub {
    private static volatile VehicleBatteryReader reader;
    private static BatteryLogger logger;
    private static SohRecorder soh;
    private static PackEnergy energy;
    private static EnergyLedger ledger;
    private static int users;
    private static Context appContext;

    private BatteryDataHub() { }

    static synchronized void acquire(Context context) {
        if (users++ > 0) return;
        Context app = context.getApplicationContext();
        appContext = app;
        I18n.init(app);
        VehicleProfile.init(app);
        startChannels(app);
        if (VehicleProfile.usesEvccOnlySignals()) return;
        VehicleBatteryReader owner = reader;
        // Static CarPropertyManager reads can wait for the car service. The activity never waits for this probe.
        new Thread(() -> {
            String value = CarProps.infoModel(app);
            synchronized (BatteryDataHub.class) {
                if (owner == reader) observeInfoModel(app, value);
            }
        }, "Catfish-model").start();
    }

    static File historyDir(Context context) {
        return new File(context.getFilesDir(), historyFolder(VehicleProfile.route(), context.getPackageName()));
    }

    // Each existing package retains its original data when updated. A different protocol gets its own open sessions.
    static String historyFolder(VehicleProfile.Route route, String packageName) {
        boolean originalDx11 = "com.catfish.battery.lynk08".equals(packageName);
        if (route == VehicleProfile.Route.BOSCH_EVCC) return "battery-history-" + VehicleProfile.model().name().toLowerCase(java.util.Locale.ROOT);
        if (route == VehicleProfile.Route.UNMATCHED) return "battery-history-unmatched";
        if (route == VehicleProfile.Route.E22H) return "battery-history-e22h";
        if ((route == VehicleProfile.Route.DX11) == originalDx11) return "battery-history";
        return route == VehicleProfile.Route.DX11 ? "battery-history-dx11" : "battery-history-e245";
    }

    private static void startChannels(Context app) {
        EvccApiChannel.init(app);
        reader = new VehicleBatteryReader(app);
        CarSignals.carCurrentGear = VehicleProfile.usesEvccOnlySignals() ? null : SohRecorder.carCurrentGear(app);
        CarSignals.carGear = VehicleProfile.usesEvccOnlySignals() ? null : SohRecorder.carGear(app);
        // the gRPC stream never pushes RANGE_REMAINING: read it through CarPropertyManager every 20 s
        if (VehicleProfile.usesE245Protocols()) reader.setRangeProbe(SohRecorder.carRange(app));
        File dir = historyDir(app);
        logger = new BatteryLogger(dir, reader);
        ledger = new EnergyLedger(dir);
        logger.ledger = ledger;
        logger.onAlert = soc -> announce(app, soc);
        // a finished charge: ask for the amount paid and the charger's kWh, when the driver turned that on
        BatteryLogger asking = logger;
        logger.onSessionClosed = start -> { if (asking.askAfterCharge()) ChargePrompt.closed(app, start); };
        logger.start();
        java.util.function.Supplier<Integer> gearSupplier = () -> {
            double g = CarSignals.value(CarSignals.Q.GEAR);
            return Double.isFinite(g) ? (int) Math.round(g) : null;
        };
        soh = new SohRecorder(dir, gearSupplier,
                () -> {
                    Double evccSoh = EvccApiChannel.bmsSohPct();
                    if (evccSoh != null) return evccSoh;
                    return VehicleProfile.usesE245Protocols() ? Double.valueOf(SohRecorder.fetchEgyCdn()) : null;
                });
        soh.setOdometer(() -> CarSignals.value(CarSignals.Q.ODOMETER));
        VehicleBatteryReader cellsFrom = reader;
        soh.setCellDiff(() -> {
            VehicleBatteryReader.Snapshot s = cellsFrom.read();
            Long max = BatteryLogger.cellMv(s.cells, s.cellMaxV, true), min = BatteryLogger.cellMv(s.cells, s.cellMinV, false);
            return max == null || min == null ? Double.NaN : (double) (max - min);
        });
        if (VehicleProfile.usesE245Protocols()) soh.start();
        // the BMS's energy left and usable window from EVCC (when enabled) or CAN (canspi, subscribe-only)
        energy = new PackEnergy(dir, gearSupplier,
                () -> cellsFrom.read().soc);
        if (VehicleProfile.usesE245Protocols()) energy.start();
    }

    /** The charge alert: a toast over whatever is on screen, and a notification that stays until read. */
    private static void announce(Context app, int soc) {
        String text = I18n.f("Battery charged to %d %%", soc);
        new android.os.Handler(android.os.Looper.getMainLooper()).post(() ->
                android.widget.Toast.makeText(app, text, android.widget.Toast.LENGTH_LONG).show());
        try {
            android.app.NotificationManager nm = app.getSystemService(android.app.NotificationManager.class);
            nm.createNotificationChannel(new android.app.NotificationChannel("battery_alert", I18n.t("Charge alert"),
                    android.app.NotificationManager.IMPORTANCE_HIGH));
            nm.notify(9003, new android.app.Notification.Builder(app, "battery_alert")
                    .setSmallIcon(android.R.drawable.ic_lock_idle_charging).setContentTitle(text)
                    .setAutoCancel(true).build());
        } catch (RuntimeException e) {
            android.util.Log.e("CatfishBattery", "Charge alert notification failed", e);
        }
    }

    static synchronized void release() {
        if (users == 0 || --users > 0) return;
        stopChannels();
    }

    private static void stopChannels() {
        logger.stop();
        soh.stop();
        energy.stop();
        if (ledger != null) ledger.saveOpen();
        reader.close();
        EvccApiChannel.stop();
        logger = null;
        soh = null;
        energy = null;
        ledger = null;
        reader = null;
    }

    /** Stop old subscriptions before changing the protocol, retaining the service/activity reference count. */
    static synchronized boolean selectVehicle(Context context, String name) {
        VehicleProfile.Model choice = VehicleProfile.modelOf(name);
        VehicleProfile.Route target = VehicleProfile.routeFor(VehicleProfile.detectedModel(), choice);
        return changeProfile(context, target, choice == null ? VehicleProfile.detectedModel() : choice,
                () -> VehicleProfile.save(context, name));
    }

    static void observeEvccModel(Context app, String value) {
        // The channel worker must finish its current callback before a profile change retires its session.
        new android.os.Handler(android.os.Looper.getMainLooper()).post(() -> {
            synchronized (BatteryDataHub.class) {
                if (users > 0 && EvccApiChannel.confirmsInfoModel(value)) observeInfoModel(app, value);
            }
        });
    }

    private static void observeInfoModel(Context app, String value) {
        if (value == null || value.isEmpty()) return;
        VehicleProfile.Identification found = VehicleProfile.identify(android.os.Build.MODEL, android.os.Build.PRODUCT, value);
        if (!VehicleProfile.acceptsIdentity(found)) return;
        VehicleProfile.Route target = VehicleProfile.routeFor(found.model, VehicleProfile.manualChoice(), found.familyNameOnly);
        changeProfile(app, target, VehicleProfile.manualChoice() == null ? found.model : VehicleProfile.manualChoice(),
                () -> VehicleProfile.applyIdentity(found));
    }

    static boolean needsChannelRestart(VehicleProfile.Route target, VehicleProfile.Model model) {
        return target != VehicleProfile.route() || model != VehicleProfile.model();
    }

    private static boolean changeProfile(Context app, VehicleProfile.Route target, VehicleProfile.Model model, Runnable apply) {
        boolean changed = needsChannelRestart(target, model);
        if (changed && users > 0) stopChannels();
        apply.run();
        if (changed && users > 0) startChannels(app.getApplicationContext());
        return changed;
    }

    /** Called when the app opens: the BECM SOH read, at most once per day and only in Park (see BecmSoh). */
    static synchronized void readBecmSohIfDue() {
        if (soh == null || !VehicleProfile.becmSohReadable()) return;
        Context app = appContext;
        soh.readBecmIfDue(() -> BecmSoh.read(app));
    }

    /** Health page "read now": the owner asked, so today's reading does not block it (Park and UdsPolicy still do). */
    static synchronized void readBecmSohNow() {
        if (soh == null || !VehicleProfile.becmSohReadable()) return;
        Context app = appContext;
        soh.readBecmNow(() -> BecmSoh.read(app));
    }

    static VehicleBatteryReader reader() { return reader; }
    static synchronized BatteryLogger logger() { return logger; }
    static synchronized SohRecorder soh() { return soh; }
    static synchronized PackEnergy energy() { return energy; }
    static synchronized EnergyLedger ledger() { return ledger; }

    /** The BMS usable-window history (once per park) for the Health page; empty when nothing holds the hub. */
    static java.util.List<PackEnergy.Entry> usableEntries() {
        if (!VehicleProfile.usesE245Protocols()) return java.util.Collections.emptyList();
        PackEnergy e = energy();
        return e == null ? new java.util.ArrayList<>() : e.entries();
    }

    /** SOH history for the Health page, oldest first; empty when nothing holds the hub. */
    static java.util.List<SohRecorder.Entry> sohEntries() {
        if (!VehicleProfile.usesE245Protocols()) return java.util.Collections.emptyList();
        SohRecorder s = soh();
        return s == null ? new java.util.ArrayList<>() : s.entries();
    }

    /** JSON for the pages' 1 s poll, with the saved energy totals; an offline snapshot when nothing holds the hub. */
    static String dataJson() {
        VehicleBatteryReader r = reader();
        BatteryLogger l = logger();
        String json = r == null ? "{\"streamConnected\":false,\"cells\":[]}" : r.read().toJson();
        // lastUpdatedMs lets the page tell a live reading from a stale cached one; read-only, from recorded arrival times.
        long updated = r == null ? 0L : r.lastUpdatedMs();
        json = json.substring(0, json.length() - 1) + ",\"lastUpdatedMs\":" + updated + "}";
        if (l != null) json = json.substring(0, json.length() - 1) + ",\"totals\":" + l.totalsJson() + "}";
        // driving consumption over the last 100 km within 30 days, for the range card's "real" range
        EnergyModel.Recent use = EnergyLedger.recent();
        json = json.substring(0, json.length() - 1) + ",\"energyUse\":{\"whPerKm\":" + (Double.isFinite(use.whPerKm) ? Math.round(use.whPerKm * 10) / 10d : "null")
                + ",\"km\":" + Math.round(use.km) + "}}";
        // every quantity with its source (CarSignals), the BMS's own energy figures and its SOC window, for the pages
        PackEnergy.Reading bms = PackEnergy.latest();
        long now = System.currentTimeMillis();
        Double carSoc;
        if (!VehicleProfile.usesE245Protocols() || VehicleProfile.readsCapiHybridTelemetry()) {
            CarSignals.Value display = CarSignals.get(CarSignals.Q.SOC_DISPLAY);
            carSoc = display.known() ? display.v : null;
        } else {
            Double evCarSoc = EvccApiChannel.useEvcc() ? EvccApiChannel.scalar(CarSignals.TYPE_EV_BATTERY_PERCENTAGE, 0, 100) : null;
            Float nativeCarSoc = VhalStream.floats().get(CarSignals.TYPE_EV_BATTERY_PERCENTAGE);
            carSoc = evCarSoc != null ? evCarSoc : (nativeCarSoc == null || !Float.isFinite(nativeCarSoc) ? null : nativeCarSoc.doubleValue());
        }
        json = json.substring(0, json.length() - 1) + ",\"socCar\":" + (carSoc == null ? "null" : carSoc)
                + ",\"dataChannel\":\"" + EvccApiChannel.modeName() + "\""
                + ",\"signals\":" + CarSignals.valuesJson()
                + ",\"bms\":" + (bms == null ? "null" : "{\"leftWh\":" + Math.round(bms.leftWh) + ",\"roomWh\":" + Math.round(bms.roomWh)
                        + ",\"sohPct\":" + (Double.isFinite(bms.sohPct) ? bms.sohPct : "null") + ",\"ageMs\":" + (now - bms.atMs) + "}")
                + ",\"socWindow\":" + (Double.isFinite(VehicleProfile.socWindowMin())
                        ? "{\"min\":" + VehicleProfile.socWindowMin() + ",\"max\":" + VehicleProfile.socWindowMax() + "}" : "null") + "}";
        SohRecorder s = soh();
        if (s == null) return json;
        Integer gear = s.gearNow(System.currentTimeMillis());
        return json.substring(0, json.length() - 1) + ",\"soh\":" + (VehicleProfile.usesE245Protocols() ? s.json() : "null") + ",\"gear\":" + gear
                + ",\"leftParkMs\":" + s.trip.leftParkMs() + "}";
    }

    static void resetTotals() {
        BatteryLogger l = logger();
        if (l != null) l.resetTotals(System.currentTimeMillis());
    }

    static String historyJson(String range) {
        BatteryLogger l = logger();
        long hours = "1h".equals(range) ? 1L : "6h".equals(range) ? 6L : "7d".equals(range) ? 168L : "30d".equals(range) ? 720L : 24L;
        return l == null ? "{\"points\":[],\"sessions\":[],\"live\":null,\"stats\":{}}"
                : l.historyJson(System.currentTimeMillis() - hours * 3600000L, 600);
    }

    static String sessionsJson() {
        BatteryLogger l = logger();
        return l == null ? "{\"sessions\":[],\"live\":null}" : l.sessionsJson();
    }

    static String settingsJson() {
        BatteryLogger l = logger();
        return l == null ? "{\"saved\":false,\"settings\":" + BatterySettings.clean(null) + "}" : l.settingsJson();
    }

    /** Saves the settings a page sent, cleaned; the clean copy comes back. */
    static String saveSettings(String raw) {
        BatteryLogger l = logger();
        if (l == null) throw new IllegalStateException("The battery logger is not running.");
        return l.saveSettings(raw);
    }

    /** What the driver typed for a charge: the amount paid and the kWh the charger showed (NaN = left empty). */
    static void setEntry(long start, double paid, double meterKwh) {
        BatteryLogger l = logger();
        if (l == null) throw new IllegalStateException("The battery logger is not running.");
        l.setEntry(start, paid, meterKwh, System.currentTimeMillis());
    }

    static void clearEntry(long start) {
        BatteryLogger l = logger();
        if (l == null) throw new IllegalStateException("The battery logger is not running.");
        l.clearEntry(start, System.currentTimeMillis());
    }

    /**
     * Writes the full history export (HistoryExport): every stored table, the charges joined with what was typed, the
     * settings, the vehicle and the current readings.
     */
    static void writeHistory(java.io.Writer out) throws java.io.IOException {
        BatteryLogger l = logger();
        if (l == null) throw new java.io.IOException("The battery logger is not running.");
        java.util.TimeZone tz = java.util.TimeZone.getDefault();
        try {
            org.json.JSONObject sessions = new org.json.JSONObject(l.sessionsJson());
            org.json.JSONObject settings = new org.json.JSONObject(l.settingsJson()).optJSONObject("settings");
            org.json.JSONArray list = sessions.optJSONArray("sessions");
            ChargingCost cost = ChargeStats.measured(new ChargingCost(settings, tz), ChargeStats.list(list));
            long now = System.currentTimeMillis();
            org.json.JSONObject meta = new org.json.JSONObject()
                    .put("app", "Catfish Battery " + BuildConfig.VERSION_NAME + " (" + BuildConfig.VERSION_CODE + ")")
                    .put("exportedAt", now).put("exportedAtLocal", HistoryExport.stamp(now, tz)).put("timeZone", tz.getID())
                    .put("language", I18n.zh() ? "zh" : "en")
                    .put("vehicle", new org.json.JSONObject().put("model", VehicleProfile.title())
                            .put("pack", VehicleProfile.packSummary()).put("usableWh", VehicleProfile.usableWh() > 0 ? VehicleProfile.usableWh() : org.json.JSONObject.NULL)
                            .put("socWindowMin", Double.isFinite(VehicleProfile.socWindowMin()) ? VehicleProfile.socWindowMin() : null)
                            .put("socWindowMax", Double.isFinite(VehicleProfile.socWindowMax()) ? VehicleProfile.socWindowMax() : null))
                    .put("current", new org.json.JSONObject(dataJson()))
                    .put("chargingNow", sessions.opt("live"));
            HistoryExport.write(out, l.dir(), meta, settings, list, cost, tz);
        } catch (org.json.JSONException e) {
            throw new java.io.IOException(e);
        }
    }

    /** The driver's pick of charger for the charge that started at {@code start}; empty goes back to the default. */
    static void setCharger(String start, String charger) {
        BatteryLogger l = logger();
        if (l == null) throw new IllegalStateException("The battery logger is not running.");
        l.setCharger(Long.parseLong(start), charger == null ? "" : charger);
    }
}
