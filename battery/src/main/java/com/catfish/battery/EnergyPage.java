package com.catfish.battery;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Log;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * Energy page: the real consumption, from the ledger's trips and parks (EnergyLedger / EnergyModel). One card with the
 * range (1 h .. 30 d, as on the Charging page) on top, five figures (driving, overall with parking, parking per day,
 * regen, range achievement) and the trips of the range. A figure without enough data says "collecting" with its progress. Recomputed
 * off the UI thread when shown and once a minute while shown (the ledger only changes every 10 s anyway).
 */
final class EnergyPage extends FrameLayout {
    private static final String TAG = "CatfishBattery";
    private static final long RELOAD_MS = 60_000L;
    private static final int MAX_TRIPS = 30;

    private final ChargingUi ui;
    private final SharedPreferences prefs;
    private String range;
    private final List<TextView> rangeButtons = new ArrayList<>();
    private final TextView kicker;
    private final List<TextView[]> tiles = new ArrayList<>();
    private final LinearLayout tripRows;
    private boolean visible;
    private int generation;
    private final Runnable tick = this::tick;

    EnergyPage(Context context) {
        super(context);
        ui = new ChargingUi(context);
        prefs = context.getSharedPreferences("battery_pages", Context.MODE_PRIVATE);
        range = ChargingModel.range(prefs.getString("energyRange", "7d"));

        LinearLayout card = ui.card();
        addView(card, new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        LinearLayout head = ui.row();
        if (ui.compact) head.setOrientation(LinearLayout.VERTICAL);
        head.setMinimumHeight(ui.dp(76));
        LinearLayout titles = ui.column();
        titles.addView(ui.title("Energy use"));
        kicker = ui.kicker();
        titles.addView(kicker);
        head.addView(titles, ui.compact ? ChargingUi.fillWidth()
                : new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        head.addView(ui.compact ? CompactPageLayout.horizontal(rangeRail()) : rangeRail());
        LinearLayout.LayoutParams headLp = ChargingUi.fillWidth();
        headLp.bottomMargin = ui.dp(20);
        card.addView(head, headLp);

        LinearLayout stats = ui.row();
        stats.setBackground(ui.box(ui.panel, ui.panelEdge, 20));
        String[] labels = { "Driving", "Overall, with parking", "Parked", "Regen", "Range achievement" };
        for (int i = 0; i < labels.length; i++) {
            if (i > 0 && !ui.compact) stats.addView(ui.divider(true));
            LinearLayout tile = ui.column();
            tile.setPadding(ui.dp(28), ui.dp(22), ui.dp(28), ui.dp(22));
            TextView small = ui.label(22), strong = ui.big(42, 50), em = ui.oneLine(ui.text(20, ui.muted2, 400));
            ChargingUi.set(small, labels[i]);
            ChargingUi.set(strong, UiFormat.MISSING);
            strong.setPadding(0, ui.dp(8), 0, ui.dp(6));
            tile.addView(small);
            tile.addView(strong);
            tile.addView(em);
            tiles.add(new TextView[] { small, strong, em });
            if (ui.compact) {
                small.setSingleLine(false);
                em.setSingleLine(false);
                CompactPageLayout.addTile(ui, stats, tile, i);
            } else stats.addView(tile, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        }
        LinearLayout.LayoutParams statsLp = ChargingUi.fillWidth();
        statsLp.bottomMargin = ui.dp(20);
        card.addView(stats, statsLp);

        LinearLayout list = ui.column();
        ui.panel(list);
        list.setPadding(ui.dp(24), ui.dp(16), ui.dp(24), ui.dp(16));
        list.addView(tripRow(new String[] { "Trip", "Distance", "Driving use", "Avg speed", "Regen", "Climate", "Achievement" }, true));
        ScrollView scroll = new ScrollView(context);
        scroll.setVerticalScrollBarEnabled(false);
        tripRows = ui.column();
        scroll.addView(tripRows, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        list.addView(scroll, ChargingUi.fillHeight());
        card.addView(list, ChargingUi.fillHeight());

        markRange();
        ChargingUi.set(kicker, ChargingModel.rangeLabel(range));
    }

    void setVisibleNow(boolean visible) {
        this.visible = visible;
        removeCallbacks(tick);
        if (visible) { load(); postDelayed(tick, RELOAD_MS); }
    }

    private void tick() {
        if (!visible) return;
        load();
        postDelayed(tick, RELOAD_MS);
    }

    @Override protected void onDetachedFromWindow() {
        removeCallbacks(tick);
        super.onDetachedFromWindow();
    }

    static long rangeMs(String r) {
        switch (ChargingModel.range(r)) {
            case "1h": return 3_600_000L;
            case "6h": return 6 * 3_600_000L;
            case "7d": return 7 * 86_400_000L;
            case "30d": return 30 * 86_400_000L;
            default: return 86_400_000L;
        }
    }

    private void load() {
        final int gen = ++generation;
        final String r = range;
        ChargingUi.background(() -> {
            EnergyModel.Summary s;
            try {
                EnergyLedger ledger = BatteryDataHub.ledger();
                long now = System.currentTimeMillis();
                s = ledger == null ? new EnergyModel.Summary()
                        : EnergyModel.summarize(ledger.trips(), ledger.parks(), now - rangeMs(r), now, VehicleProfile.ratedKmPer100Soc());
            } catch (RuntimeException e) {
                Log.e(TAG, "Energy page load failed", e);
                s = new EnergyModel.Summary();
            }
            final EnergyModel.Summary sum = s;
            post(() -> { if (gen == generation && visible) render(sum); });
        });
    }

    private void render(EnergyModel.Summary s) {
        boolean verified = VehicleProfile.hasVerifiedCurrentDirection();
        if (verified) {
            renderTotals(s);
        } else {
            ChargingUi.set(kicker, "Electrical consumption awaits verification of the current direction.");
            for (int i = 0; i < tiles.size(); i++) tile(i, UiFormat.MISSING, "", false);
        }
        tripRows.removeAllViews();
        if (s.trips.isEmpty()) {
            TextView none = ui.text(22, ui.muted, 400);
            ChargingUi.set(none, verified ? "No driving in this range" : "No trip measurements available");
            none.setPadding(0, ui.dp(20), 0, 0);
            tripRows.addView(none);
            return;
        }
        SimpleDateFormat day = new SimpleDateFormat(I18n.zh() ? "M月d日 HH:mm" : "d MMM HH:mm", I18n.zh() ? Locale.CHINA : Locale.ENGLISH);
        SimpleDateFormat time = new SimpleDateFormat("HH:mm", Locale.ROOT);
        double kmPer100Soc = VehicleProfile.ratedKmPer100Soc();
        for (int i = 0; i < Math.min(MAX_TRIPS, s.trips.size()); i++) {
            EnergyModel.Trip t = s.trips.get(i);
            double km = t.km(), evKm = t.evKm(), hours = (t.end - t.start) / 3_600_000d;
            // a plug-in hybrid's use counts the electric km only; a drive mostly on the engine has none to show
            String use = evKm >= EnergyModel.SHORT_TRIP_KM ? UiFormat.fixed(t.evNetWh() / evKm / 10, 1, " kWh/100km")
                    : t.engineRan() && km >= EnergyModel.SHORT_TRIP_KM ? I18n.t("Engine on") : I18n.t("Too short");
            String speed = hours > 0 && km > 0 ? UiFormat.fixed(km / hours, 0, " km/h") : UiFormat.MISSING;
            String climate = t.usedWh > 0 ? UiFormat.fixed(100 * t.climateWh / t.usedWh, 0, " %") : UiFormat.MISSING;
            double a = t.achievement(kmPer100Soc);
            String tripAchieved = Double.isFinite(a) ? (t.ratedCoarse(kmPer100Soc) ? "≈ " : "") + UiFormat.fixed(a * 100, 0, " %")
                    : km < EnergyModel.ACHIEVE_TRIP_KM ? I18n.t("Too short") : UiFormat.MISSING;
            tripRows.addView(ui.divider(false));
            tripRows.addView(tripRow(new String[] { day.format(new Date(t.start)) + "–" + time.format(new Date(t.end)),
                    tripDistance(t), verified ? use : UiFormat.MISSING, speed,
                    verified ? UiFormat.fixed(t.regenWh / 1000, 2, " kWh") : UiFormat.MISSING,
                    verified ? climate : UiFormat.MISSING, verified ? tripAchieved : UiFormat.MISSING }, false));
        }
    }

    static String tripDistance(EnergyModel.Trip trip) {
        if (!Double.isFinite(trip.odoStart) || !Double.isFinite(trip.odoEnd)) return UiFormat.MISSING;
        if (trip.odoStart < 0 || trip.odoEnd < trip.odoStart) return UiFormat.MISSING;
        return UiFormat.fixed(trip.km(), tenths(trip) ? 1 : 0, " km");
    }

    /** A trip measured on the 0.1 km odometer (from 1.9.2) shows its tenth; older ones were whole km. */
    static boolean tenths(EnergyModel.Trip t) {
        return Double.isFinite(t.odoStart) && Double.isFinite(t.odoEnd)
                && (Math.abs(t.odoStart - Math.rint(t.odoStart)) > 1e-6 || Math.abs(t.odoEnd - Math.rint(t.odoEnd)) > 1e-6);
    }

    private void renderTotals(EnergyModel.Summary s) {
        double drive = s.driveKwh100(), total = s.totalKwh100(), park = s.parkKwhDay();
        boolean hybrid = VehicleProfile.hasCombustionEngine();
        String collectingKm = I18n.f(hybrid ? "Collecting · %.1f / %.0f electric km" : "Collecting · %.1f / %.0f km",
                s.evKm, EnergyModel.DRIVE_MIN_KM);
        tile(0, Double.isFinite(drive) ? UiFormat.fixed(drive, 1, "") : I18n.t("Collecting"),
                Double.isFinite(drive) ? (hybrid ? I18n.f("kWh/100km · %.0f km electric, %.0f km with the engine", s.evKm, s.engineKm())
                        : I18n.f("kWh/100km · %.0f km driven", s.km)) : collectingKm, false);
        tile(1, Double.isFinite(total) ? (s.parkEstimated ? "≈ " : "") + UiFormat.fixed(total, 1, "") : I18n.t("Collecting"),
                Double.isFinite(total) ? I18n.t("kWh/100km, parking spread over the distance") : collectingKm, false);
        double socDay = s.parkSocDay();
        tile(2, Double.isFinite(park) ? (s.parkEstimated ? "≈ " : "") + UiFormat.fixed(park, 2, "") : I18n.t("Collecting"),
                Double.isFinite(park) ? I18n.t("kWh/day") + (Double.isFinite(socDay) ? " · " + I18n.f("%.1f %% SOC/day", socDay) : "")
                        : I18n.f("Collecting · %.1f / %.0f h parked", s.parkHours, EnergyModel.PARK_MIN_H), false);
        double share = s.regenShare();
        tile(3, s.usedWh > 0 ? UiFormat.fixed(s.regenWh / 1000, 1, "") : UiFormat.MISSING,
                s.usedWh > 0 ? I18n.t("kWh") + (Double.isFinite(share) ? " · " + I18n.f("%.0f %% of the energy used", share * 100) : "") : "",
                s.regenWh > 0);
        double achieved = s.achievement();
        tile(4, Double.isFinite(achieved) ? (s.ratedCoarse ? "≈ " : "") + UiFormat.fixed(achieved * 100, 0, " %") : I18n.t("Collecting"),
                Double.isFinite(achieved) ? I18n.f("%.0f km driven / %.0f km rated", s.achieveKm, s.ratedKmUsed)
                        : I18n.f("Collecting · %.1f / %.0f km", s.achieveKm, EnergyModel.DRIVE_MIN_KM), false);
    }

    private void tile(int i, String value, String sub, boolean good) {
        TextView[] v = tiles.get(i);
        ChargingUi.set(v[1], value);
        ChargingUi.set(v[2], sub);
        v[1].setTextColor(good ? ui.good : ui.text);
    }

    private LinearLayout tripRow(String[] cells, boolean header) {
        if (ui.compact) {
            LinearLayout block = ui.column();
            TextView title = ui.text(header ? 20 : 24, header ? ui.muted : ui.text, 700);
            ChargingUi.set(title, cells[0]);
            title.setPadding(0, ui.dp(12), 0, ui.dp(8));
            block.addView(title, ChargingUi.fillWidth());
            if (!header) {
                String[] labels = { "Trip", "Distance", "Driving use", "Avg speed", "Regen", "Climate", "Achievement" };
                LinearLayout grid = ui.column();
                int shown = 0;
                for (int i = 1; i < cells.length; i++) {
                    if (i == 5 && VehicleProfile.thermalPowerNotReported()) continue;
                    TextView value = ui.text(22, ui.text, 400);
                    value.setText(I18n.f("%s: %s", I18n.t(labels[i]), cells[i]));
                    CompactPageLayout.addTile(ui, grid, value, shown++);
                }
                block.addView(grid, ChargingUi.fillWidth());
            }
            return block;
        }
        LinearLayout row = ui.row();
        row.setMinimumHeight(ui.dp(header ? 44 : 56));
        float[] weights = { 1.5f, 0.8f, 1.2f, 0.9f, 0.9f, 0.7f, 0.8f };
        for (int i = 0; i < cells.length; i++) {
            if (i == 5 && VehicleProfile.thermalPowerNotReported()) continue; // no climate load on this car: no column
            TextView t = ui.oneLine(header ? ui.label(20) : ui.text(23, ui.text, i == 2 ? 700 : 400));
            ChargingUi.set(t, cells[i]);
            row.addView(t, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, weights[i]));
        }
        return row;
    }

    private View rangeRail() {
        LinearLayout rail = ui.row();
        rail.setPadding(ui.dp(6), ui.dp(6), ui.dp(6), ui.dp(6));
        rail.setBackground(ui.night ? ui.box(0, 0x2E4CC9F0, 999) : ui.box(ui.panel, ui.panelEdge, 20));
        rail.setContentDescription(I18n.t("Chart range"));
        for (String r : ChargingModel.RANGES) {
            TextView b = ui.text(24, ui.muted, 700);
            b.setGravity(Gravity.CENTER);
            b.setMinWidth(ui.dp(92));
            b.setMinHeight(ui.dp(76));
            b.setPadding(ui.dp(26), ui.dp(12), ui.dp(26), ui.dp(12));
            ChargingUi.set(b, ChargingPage.rangeName(r));
            b.setTag(r);
            b.setClickable(true);
            b.setFocusable(true);
            b.setOnClickListener(v -> setRange(r));
            rangeButtons.add(b);
            rail.addView(b);
        }
        return rail;
    }

    private void setRange(String r) {
        range = ChargingModel.range(r);
        prefs.edit().putString("energyRange", range).apply();
        markRange();
        ChargingUi.set(kicker, ChargingModel.rangeLabel(range));
        load();
    }

    private void markRange() {
        for (TextView b : rangeButtons) {
            boolean on = range.equals(b.getTag());
            ui.pill(b, on, ui.night ? 999 : 15);
            b.setSelected(on);
        }
    }
}
