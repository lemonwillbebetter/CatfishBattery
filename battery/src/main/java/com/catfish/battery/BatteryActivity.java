package com.catfish.battery;

import android.app.Activity;
import android.content.res.Configuration;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.FrameLayout;

import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import org.json.JSONObject;

/**
 * The battery pages as native views under the native tab bar. The header freshness and visible Status page get
 * BatteryDataHub.dataJson() once a second while resumed, read on a background thread; Charging and History refresh every
 * 30 s and Settings when shown, as the WebView pages polled. Day/night changes recreate the activity (resolved colours
 * do not update on existing views); the selected page survives the recreate.
 */
public final class BatteryActivity extends Activity {
    private static final String TAG = "CatfishBattery";
    // Keep "status" as the legacy intent name for Schematic; Cells is now a first-level destination.
    private static final String[] PAGES = { "status", "cells", "energy", "charging", "history", "health", "data", "settings" };
    private static final int SLOW_REFRESH_S = 30;

    private final Handler main = new Handler(Looper.getMainLooper());
    private Button[] tabs;
    private android.widget.HorizontalScrollView tabScroll;
    private android.widget.TextView vehicleTitle, dataStatus;
    private final StatusFreshness freshness = new StatusFreshness();
    private StatusStyle headerStyle;
    private int dataStatusColor;
    private View[] pages;
    private StatusPage status;
    private ChargingPage charging;
    private HistoryPage history;
    private HealthPage health;
    private DataPage dataPage;
    private EnergyPage energy;
    private SettingsPage settings;
    private volatile String page = "status";
    private volatile boolean resumed;
    private EvccAuthorizationCheck authorizationCheck;
    private android.app.Dialog evccPrompt;
    private Bundle restoredChargeEntry;
    private DisplayScale.Snapshot displaySnapshot;
    private int appliedUiModeNight;
    private boolean layoutChecked;
    private int contentWidth, contentHeight;
    private boolean recreatePending;

    private ScheduledExecutorService poller;
    private ScheduledFuture<?> tick;
    private int ticks;
    private volatile VehicleProfile.Route displayedRoute;

    private static final String CAR_ENERGY = "android.car.permission.CAR_ENERGY";

    @android.annotation.SuppressLint("AppBundleLocaleChanges") // standalone APK, never split by Play App Bundle
    @Override protected void attachBaseContext(android.content.Context base) {
        I18n.init(base);
        displaySnapshot = DisplayScale.measure(base);
        super.attachBaseContext(base);
        Configuration override = new Configuration();
        override.setLocale(I18n.locale());
        override.densityDpi = displaySnapshot.targetDpi;
        override.fontScale = 1.0f;
        applyOverrideConfiguration(override);
    }

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        authorizationCheck = new EvccAuthorizationCheck(
                state == null ? android.os.SystemClock.elapsedRealtime() : state.getLong("authOpenedAt"),
                state == null ? EvccApiChannel.successfulConnections() : state.getLong("authSuccesses"));
        if (state != null) {
            authorizationCheck.phase = state.getInt("authPhase");
            authorizationCheck.retryAt = state.getLong("authRetryAt");
        }
        appliedUiModeNight = getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK;
        // Some Flyme ROMs expose the window background behind their transparent status bar instead of
        // drawing statusBarColor. Keep that backdrop continuous with the page without hiding system controls.
        getWindow().setBackgroundDrawableResource(R.color.app_background);
        BatteryService.start(this);
        BatteryDataHub.acquire(this);
        // range (RANGE_REMAINING) needs the car's energy permission; ask once, the range probe picks it up when granted
        if (!VehicleProfile.usesEvccOnlySignals() && checkSelfPermission(CAR_ENERGY) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[] { CAR_ENERGY }, 1);
        }
        setContentView(R.layout.activity_battery);
        if (compactLayout()) configureCompactHeader();
        View content = findViewById(android.R.id.content);
        if (content != null) {
            content.addOnLayoutChangeListener((v, left, top, right, bottom, oldL, oldT, oldR, oldB) -> {
                if (!layoutChecked && right > left && bottom > top) {
                    layoutChecked = true;
                    contentWidth = right - left;
                    contentHeight = bottom - top;
                    // OEM decor can consume the insets before they reach this view. Its laid-out content is the
                    // authoritative space between status bar and climate dock. Measure once, before opening the IME.
                    Log.i(TAG, "UI window " + (right - left) + "x" + (bottom - top)
                            + " at " + getResources().getDisplayMetrics().densityDpi + " dpi");
                    if (DisplayScale.refineFromContent(displaySnapshot, right - left, bottom - top)) {
                        requestUiRecreation("content " + (right - left) + "x" + (bottom - top));
                    }
                }
            });
        }
        if (state != null) page = state.getString("page", page);
        if (state == null) page = requestedPage(getIntent(), page);
        vehicleTitle = findViewById(R.id.vehicle_title);
        dataStatus = findViewById(R.id.battery_data_status);
        headerStyle = new StatusStyle(this);
        updateDataStatus(freshness.update(false, 0, System.currentTimeMillis()));
        updateVehicleTitle();
        tabs = new Button[] { findViewById(R.id.battery_tab_status), findViewById(R.id.battery_tab_cells), findViewById(R.id.battery_tab_energy), findViewById(R.id.battery_tab_charging),
                findViewById(R.id.battery_tab_history), findViewById(R.id.battery_tab_health), findViewById(R.id.battery_tab_data),
                findViewById(R.id.battery_tab_settings) };
        displayedRoute = VehicleProfile.route();
        status = new StatusPage(this);
        if (state == null && requestedPage(getIntent(), null) == null && status.cellsShown()) page = "cells";
        energy = new EnergyPage(this);
        charging = new ChargingPage(this);
        history = new HistoryPage(this);
        health = new HealthPage(this);
        dataPage = new DataPage(this);
        settings = new SettingsPage(this);
        pages = new View[] { status, energy, charging, history, health, dataPage, settings };
        FrameLayout slot = findViewById(R.id.battery_page_slot);
        for (View p : pages) {
            p.setVisibility(View.GONE);
            slot.addView(p, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        }
        for (int i = 0; i < tabs.length; i++) {
            final String name = PAGES[i];
            tabs[i].setOnClickListener(v -> select(name));
        }
        if (!VehicleProfile.showsCellsView()) {
            tabs[java.util.Arrays.asList(PAGES).indexOf("cells")].setVisibility(View.GONE);
            if ("cells".equals(page)) page = "status";
        }
        // no SOH or BMS energy history on this car: no Health page (the tabs share the bar)
        if (!VehicleProfile.showsHealthPage()) {
            tabs[java.util.Arrays.asList(PAGES).indexOf("health")].setVisibility(View.GONE);
            if ("health".equals(page)) page = "status";
        }
        if (state != null) {
            settings.restoreUiState(state.getBundle("settingsUi"));
            status.restoreUiState(state.getBundle("statusUi"));
        }
        show(page);
        if (state == null && getIntent() != null && getIntent().getStringExtra("view") != null) showView(getIntent().getStringExtra("view"));
        if (state != null) restoredChargeEntry = state.getBundle("chargeEntryUi");
        if (restoredChargeEntry != null) openChargeEntry(restoredChargeEntry.getLong("start"), restoredChargeEntry.getBoolean("prompted"));
        else openRequestedEntry(getIntent());
    }

    /** "am start ... -e page settings|energy|…" opens that tab (and "-e view cells" the Cells view); unknown names are ignored. */
    /** "-e view schematic|cells" for Status, "simple|expert" for Health, "export" for Data (its Export button),
     *  "vehicle|connection|region|prefs|chargers|totals|about" for Settings (emulator and car checks; taps do not reach). */
    private void showView(String view) {
        if ("export".equals(view)) dataPage.export();
        else if ("export-history".equals(view)) dataPage.exportHistory();
        else if ("simple".equals(view) || "expert".equals(view)) health.showView(view);
        else if (java.util.Arrays.asList(SettingsPage.VIEWS).contains(view)) settings.showView(view);
        else if ("cells".equals(view) || "schematic".equals(view)) select("cells".equals(view) ? "cells" : "status");
    }

    // ---- the charge form: from History, Charging, the charge-end prompt and its notification ----

    /** The charge the charge-end prompt is waiting on, if any, while this window is in front. */
    void checkChargePrompt() {
        if (restoredChargeEntry != null) return;
        long start = ChargePrompt.pending(this);
        if (start > 0 && resumed && !ChargeEntryDialog.showing(this)) openChargeEntry(start, true);
    }

    /** "-e entry &lt;start ms&gt;" (car and emulator checks) opens that charge's form; the notification's own charge is left to the prompt. */
    private void openRequestedEntry(android.content.Intent intent) {
        String entry = intent == null ? null : intent.getStringExtra("entry");
        if (entry == null) return;
        try {
            long start = Long.parseLong(entry.trim());
            if (start != ChargePrompt.pending(this)) openChargeEntry(start, false);
        } catch (NumberFormatException ignored) { }
    }

    /** The form for the charge that started at {@code start}; sessions and prices are read off the UI thread. */
    void openChargeEntry(long start, boolean prompted) {
        ChargingUi.background(() -> {
            HistoryModel m;
            try {
                JSONObject data = new JSONObject(BatteryDataHub.sessionsJson());
                JSONObject settings = new JSONObject(BatteryDataHub.settingsJson()).optJSONObject("settings");
                java.util.TimeZone tz = java.util.TimeZone.getDefault();
                m = new HistoryModel(data, new ChargingCost(settings, tz), System.currentTimeMillis(), tz);
            } catch (Exception e) {
                Log.e(TAG, "Charge form data unavailable", e);
                m = null;
            }
            final HistoryModel model = m;
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed()) return;
                if (model == null) { restoredChargeEntry = null; return; }
                HistoryModel.Row live = model.liveRow();
                JSONObject s = model.session(start);
                if (s == null || live != null && live.start == start) {
                    restoredChargeEntry = null;
                    if (prompted) ChargePrompt.clear(this);
                    else if (s != null) android.widget.Toast.makeText(this, I18n.t("Fill it in once the charge has ended"),
                            android.widget.Toast.LENGTH_SHORT).show();
                    return;
                }
                ChargeEntryDialog form = ChargeEntryDialog.show(this, s, model.picker(start), model.cost(), prompted, this::chargeEntryChanged);
                if (restoredChargeEntry != null && restoredChargeEntry.getLong("start") == start) {
                    form.restoreUiState(restoredChargeEntry);
                    restoredChargeEntry = null;
                }
            });
        });
    }

    /** A charge's typed values or charger changed: the pages that show them read them again. */
    private void chargeEntryChanged() {
        history.reload();
        charging.reload();
    }

    private static String requestedPage(android.content.Intent intent, String fallback) {
        String asked = intent == null ? null : intent.getStringExtra("page");
        if ("schematic".equals(asked)) return "status";
        for (String p : PAGES) if (p.equals(asked)) return p;
        return fallback;
    }

    @Override protected void onNewIntent(android.content.Intent intent) {
        super.onNewIntent(intent);
        String asked = requestedPage(intent, null);
        if (asked != null) select(asked);
        if (intent != null && intent.getStringExtra("view") != null) showView(intent.getStringExtra("view"));
        openRequestedEntry(intent);
    }

    @Override protected void onResume() {
        super.onResume();
        resumed = true;
        EvccApiChannel.onAppResume();
        BatteryDataHub.readBecmSohIfDue();
        poller = Executors.newSingleThreadScheduledExecutor();
        setPageVisible(page, true);
        ticks = 0;
        tick = poller.scheduleWithFixedDelay(this::onTick, 0, 1, TimeUnit.SECONDS);
        ChargePrompt.front = new java.lang.ref.WeakReference<>(this);
        checkChargePrompt();
    }

    /**
     * EVCC Open API is the data channel but EVCC has not authorized the app: say so once per opening and offer the way
     * to EVCC's authorization (Settings > Data connection has the same button). The app reads through its built-in
     * channels meanwhile; on returning, onResume retries the connection.
     */
    private void promptEvccAuthorization() {
        if (!resumed || isFinishing() || isDestroyed()) return;
        EvccAuthorizationCheck.Action action = authorizationCheck.next(android.os.SystemClock.elapsedRealtime(),
                EvccApiChannel.useEvcc(), EvccApiChannel.isConnected(),
                EvccApiChannel.successfulConnections(), EvccApiChannel.needsAuthorization());
        if (action == EvccAuthorizationCheck.Action.RETRY) {
            EvccApiChannel.reconnect();
            return;
        }
        if (action != EvccAuthorizationCheck.Action.SHOW) return;
        evccPrompt = BatteryDialog.showEvccAuthorization(this, () -> {
            if (!EvccApiChannel.openAuthorization(this))
                android.widget.Toast.makeText(this, I18n.t("EVCC is not installed or does not support direct authorization"),
                        android.widget.Toast.LENGTH_LONG).show();
        });
    }

    @Override protected void onPause() {
        resumed = false;
        ChargePrompt.front = null;
        if (tick != null) tick.cancel(false);
        if (poller != null) poller.shutdownNow();
        poller = null;
        setPageVisible(page, false);
        super.onPause();
    }

    @Override protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        out.putString("page", page);
        out.putBundle("settingsUi", settings.saveUiState());
        out.putBundle("statusUi", status.saveUiState());
        out.putBundle("chargeEntryUi", restoredChargeEntry != null ? restoredChargeEntry : ChargeEntryDialog.saveUiState(this));
        out.putLong("authOpenedAt", authorizationCheck.openedAt);
        out.putLong("authSuccesses", authorizationCheck.successesAtOpen);
        out.putInt("authPhase", authorizationCheck.phase);
        out.putLong("authRetryAt", authorizationCheck.retryAt);
    }

    @Override public void onConfigurationChanged(Configuration config) {
        super.onConfigurationChanged(config);
        // Views already relayout for pixel-bound changes. Reinflate only for a different theme or app scale;
        // OEM system-bar events can repeat while returning from the launcher without changing either.
        int night = config.uiMode & Configuration.UI_MODE_NIGHT_MASK;
        DisplayScale.Snapshot now = DisplayScale.measure(getBaseContext());
        if (night != appliedUiModeNight || displaySnapshot.needsRecreation(now)) {
            requestUiRecreation("configuration dpi=" + displaySnapshot.targetDpi + "->" + now.targetDpi
                    + " night=" + appliedUiModeNight + "->" + night);
        }
    }

    /** Coalesce layout and configuration callbacks before the pending replacement Activity is created. */
    private void requestUiRecreation(String reason) {
        if (recreatePending || isFinishing() || isDestroyed()) return;
        recreatePending = true;
        Log.i(TAG, "UI recreate: " + reason);
        main.post(() -> {
            if (!isFinishing() && !isDestroyed()) recreate();
        });
    }

    @Override protected void onDestroy() {
        main.removeCallbacksAndMessages(null);
        if (evccPrompt != null && evccPrompt.isShowing()) evccPrompt.dismiss();
        BatteryDataHub.release();
        super.onDestroy();
    }

    private void select(String name) {
        if (name.equals(page)) return;
        if ("health".equals(name) && !VehicleProfile.showsHealthPage()) return;
        if ("cells".equals(name) && !VehicleProfile.showsCellsView()) return;
        if (resumed) setPageVisible(page, false);
        page = name;
        show(name);
        if (resumed) {
            setPageVisible(name, true);
            ticks = 0;
            if (isPackPage(name) && poller != null) poller.execute(this::pollStatus);
        }
    }

    private void show(String name) {
        // Schematic and Cells share the same data/facts view, but have separate navigation selections.
        for (View p : pages) p.setVisibility(View.GONE);
        for (int i = 0; i < PAGES.length; i++) {
            boolean on = PAGES[i].equals(name);
            if (on) pages[i < 2 ? 0 : i - 1].setVisibility(View.VISIBLE);
            tabs[i].setSelected(on);
            if (on && tabScroll != null) {
                Button selectedTab = tabs[i];
                tabScroll.post(() -> tabScroll.smoothScrollTo(
                        Math.max(0, selectedTab.getLeft() - (tabScroll.getWidth() - selectedTab.getWidth()) / 2), 0));
            }
        }
        if (isPackPage(name)) status.showView("cells".equals(name) ? "cells" : "schematic");
    }

    boolean compactLayout() {
        return displaySnapshot != null && WindowLayoutProfile.compact(displaySnapshot.usableW, displaySnapshot.usableH);
    }

    int usableWidth() { return contentWidth > 0 ? contentWidth : displaySnapshot.usableW; }
    int usableHeight() { return contentHeight > 0 ? contentHeight : displaySnapshot.usableH; }

    private void configureCompactHeader() {
        android.widget.LinearLayout rail = findViewById(R.id.battery_tabs);
        android.widget.LinearLayout header = (android.widget.LinearLayout) rail.getParent();
        android.widget.LinearLayout brand = (android.widget.LinearLayout) header.getChildAt(0);
        ChargingUi ui = new ChargingUi(this);
        header.setOrientation(android.widget.LinearLayout.VERTICAL);
        android.widget.LinearLayout.LayoutParams headerLp = (android.widget.LinearLayout.LayoutParams) header.getLayoutParams();
        headerLp.height = ViewGroup.LayoutParams.WRAP_CONTENT;
        headerLp.bottomMargin = ui.dp(14);
        header.setLayoutParams(headerLp);
        brand.setOrientation(android.widget.LinearLayout.HORIZONTAL);
        brand.setGravity(android.view.Gravity.CENTER_VERTICAL);
        brand.setLayoutParams(new android.widget.LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ui.dp(58)));
        brand.getChildAt(0).setLayoutParams(new android.widget.LinearLayout.LayoutParams(0, ui.dp(48), 1f));
        android.widget.TextView vehicle = findViewById(R.id.vehicle_title);
        vehicle.setMaxWidth(Math.max(ui.dp(160), usableWidth() / 2));
        vehicle.setLayoutParams(new android.widget.LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        header.removeView(rail);
        tabScroll = new android.widget.HorizontalScrollView(this);
        tabScroll.setHorizontalScrollBarEnabled(false);
        tabScroll.setFillViewport(true);
        rail.setLayoutParams(new android.widget.FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ui.dp(80)));
        for (int i = 0; i < rail.getChildCount(); i++) {
            android.widget.LinearLayout.LayoutParams lp = new android.widget.LinearLayout.LayoutParams(ui.dp(160), ui.dp(64));
            lp.rightMargin = ui.dp(8);
            rail.getChildAt(i).setLayoutParams(lp);
            Button tab = (Button) rail.getChildAt(i);
            tab.setTextSize(26);
            tab.setMaxLines(1);
            tab.setEllipsize(android.text.TextUtils.TruncateAt.END);
        }
        tabScroll.addView(rail);
        header.addView(tabScroll, new android.widget.LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ui.dp(80)));
    }

    private static boolean isPackPage(String name) { return "status".equals(name) || "cells".equals(name); }

    private void setPageVisible(String name, boolean visible) {
        switch (name) {
            case "energy": energy.setVisibleNow(visible); break;
            case "charging": charging.setVisibleNow(visible); if (visible) charging.refresh(); break;
            case "history": history.setVisibleNow(visible); if (visible) history.refresh(); break;
            case "health": health.setVisibleNow(visible); if (visible) health.refresh(); break;
            case "data": dataPage.setVisibleNow(visible); break;
            case "settings": settings.setVisibleNow(visible); if (visible) settings.refresh(); break;
            default: status.setVisibleNow(visible); break;
        }
    }

    /** Background thread, once a second while resumed. */
    private void onTick() {
        if (displayedRoute != VehicleProfile.route()) {
            main.post(() -> {
                if (!resumed || displayedRoute == VehicleProfile.route()) return;
                displayedRoute = VehicleProfile.route();
                requestUiRecreation("vehicle route");
            });
            return;
        }
        // EVCC connects in the background: the prompt waits for its answer, then shows once
        main.post(this::promptEvccAuthorization);
        String now = page;
        // The header belongs to every page; keep its freshness current when Status is hidden too.
        pollStatus();
        if (isPackPage(now)) return;
        main.post(() -> {
            if (!resumed || !now.equals(page) || ++ticks < SLOW_REFRESH_S) return;
            ticks = 0;
            if ("charging".equals(now)) charging.refresh();
            else if ("history".equals(now)) history.refresh();
        });
    }

    private void pollStatus() {
        JSONObject data;
        try {
            data = new JSONObject(BatteryDataHub.dataJson());
        } catch (Exception e) {
            Log.e(TAG, "Battery data unavailable", e);
            data = offline();
        }
        final JSONObject snapshot = data;
        main.post(() -> {
            if (!resumed || isFinishing() || isDestroyed()) return;
            updateVehicleTitle(); // the model can change once the car reports it
            StatusFreshness.State state = freshness.update(snapshot.optBoolean("streamConnected", false),
                    snapshot.optLong("lastUpdatedMs", 0), System.currentTimeMillis());
            updateDataStatus(state);
            if (isPackPage(page)) status.refresh(snapshot, state);
        });
    }

    private void updateDataStatus(StatusFreshness.State state) {
        if (!state.label.contentEquals(dataStatus.getText())) dataStatus.setText(state.label);
        dataStatus.setContentDescription(state.label + ", " + state.updated);
        StatusStyle s = headerStyle;
        int color = state.kind == StatusFreshness.LIVE ? s.good : state.kind == StatusFreshness.STALE ? s.warn
                : s.night ? s.muted : s.danger;
        if (color == dataStatusColor) return;
        dataStatusColor = color;
        dataStatus.setTextColor(color);
        dataStatus.setBackground(s.round(StatusStyle.alpha(color, s.night ? 0.08f : 0.10f), 999,
                StatusStyle.alpha(color, s.night ? 0.35f : 0.25f), 1));
        android.graphics.drawable.GradientDrawable dot = new android.graphics.drawable.GradientDrawable();
        dot.setShape(android.graphics.drawable.GradientDrawable.OVAL);
        dot.setColor(color);
        dot.setSize(s.px(7), s.px(7));
        dataStatus.setCompoundDrawablesRelativeWithIntrinsicBounds(dot, null, null, null);
    }

    /** "银河 E5" under the app name: the car's name, never only its code (E245). */
    private void updateVehicleTitle() {
        String title = VehicleProfile.title();
        if (vehicleTitle != null && !title.contentEquals(vehicleTitle.getText())) vehicleTitle.setText(title);
    }

    /** Settings changed the language: rebuild every page in it (the selected page survives, as on day/night). */
    void languageChanged() { recreate(); }

    private static JSONObject offline() {
        try {
            return new JSONObject("{\"streamConnected\":false,\"cells\":[]}");
        } catch (Exception e) {
            return new JSONObject();
        }
    }
}
