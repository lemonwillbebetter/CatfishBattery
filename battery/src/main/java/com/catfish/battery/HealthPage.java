package com.catfish.battery;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.List;
import java.util.TimeZone;

/**
 * Battery health: the SOH (BECM diagnostics where the car allows it, else the BMS over CAN) and how it falls with time, distance and cell spread (soh.csv). Simple shows the
 * number, a verdict and plain rates; Expert shows the three trend charts and the latest readings. Rates appear only
 * once HealthModel has enough data; before that the page says it is collecting.
 */
final class HealthPage extends FrameLayout {
    private static final String TAG = "CatfishBattery";
    private static final String PREF_VIEW = "health_view";
    private static final int TABLE_ROWS = 6;

    private final ChargingUi ui;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final SharedPreferences prefs;
    private final TextView simpleTab, expertTab;
    private final View simple, expert;
    private final HealthChartView.Ring ring;
    private final TextView soh, verdict, meta, rateKm, rateYear, projection, collectHead, collectBody, sinceNew;
    private final View rates, collect, sinceKicker, sinceRule;
    private final LinearLayout collectTrack;
    private final HealthChartView byTime, byKm, byDiff, byUsable;
    private final LinearLayout table;
    private boolean expertShown, visible;

    HealthPage(Context context) {
        super(context);
        ui = new ChargingUi(context);
        prefs = context.getSharedPreferences("battery_ui", Context.MODE_PRIVATE);
        LinearLayout card = ui.card();
        CompactPageLayout.attachScrollable(this, card, ui.compact);

        LinearLayout head = ui.row();
        if (ui.compact) head.setOrientation(LinearLayout.VERTICAL);
        head.setMinimumHeight(ui.dp(76));
        LinearLayout titles = ui.column();
        titles.addView(ui.title("Battery health"));
        TextView kicker = ui.kicker();
        // the Galaxy E5 cannot read the BECM (VehicleProfile.becmSohReadable): its SOH is the BMS's, over CAN, in Park
        boolean becm = VehicleProfile.becmSohReadable();
        ChargingUi.set(kicker, becm ? "SOH from the BECM, once a day in Park · tap to read now"
                : "BMS health readings are recorded when available in Park.");
        if (becm) kicker.setOnClickListener(v -> {
            BatteryDataHub.readBecmSohNow();
            android.widget.Toast.makeText(context, I18n.t("Reading the BECM (Park only)…"), android.widget.Toast.LENGTH_SHORT).show();
        });
        titles.addView(kicker);
        head.addView(titles, ui.compact ? ChargingUi.fillWidth()
                : new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        LinearLayout rail = ui.row();
        rail.setPadding(ui.dp(6), ui.dp(6), ui.dp(6), ui.dp(6));
        rail.setBackground(ui.box(ui.panel, ui.panelEdge, 999));
        simpleTab = toggle("Simple");
        expertTab = toggle("Expert");
        rail.addView(simpleTab);
        rail.addView(ui.space(12, 1));
        rail.addView(expertTab);
        simpleTab.setOnClickListener(v -> showExpert(false));
        expertTab.setOnClickListener(v -> showExpert(true));
        head.addView(rail);
        LinearLayout.LayoutParams headLp = ChargingUi.fillWidth();
        headLp.bottomMargin = ui.dp(24);
        card.addView(head, headLp);

        FrameLayout body = new FrameLayout(context);
        card.addView(body, ui.compact ? ChargingUi.fillWidth() : ChargingUi.fillHeight());

        // Simple: the number on the left, the rates (or the collecting note) on the right
        LinearLayout simpleRow = ui.row();
        if (ui.compact) simpleRow.setOrientation(LinearLayout.VERTICAL);
        simpleRow.setGravity(Gravity.NO_GRAVITY);
        LinearLayout left = ui.column();
        left.setGravity(Gravity.CENTER_HORIZONTAL);
        left.setPadding(ui.dp(28), ui.dp(28), ui.dp(28), ui.dp(28));
        ui.panel(left);
        FrameLayout dial = new FrameLayout(context);
        ring = new HealthChartView.Ring(context, ui);
        dial.addView(ring, new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        LinearLayout center = ui.column();
        center.setGravity(Gravity.CENTER);
        soh = ui.big(96, 104);
        verdict = ui.text(30, ui.good, 650);
        center.addView(soh, ChargingUi.wrap());
        center.addView(verdict, ChargingUi.wrap());
        dial.addView(center, new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        left.addView(dial, ui.compact ? new LinearLayout.LayoutParams(-1, ui.dp(340))
                : new LinearLayout.LayoutParams(ui.dp(520), 0, 1f));
        meta = ui.text(22, ui.muted, 400);
        meta.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams metaLp = ChargingUi.fillWidth();
        metaLp.topMargin = ui.dp(16);
        left.addView(meta, metaLp);
        simpleRow.addView(left, ui.compact ? ChargingUi.fillWidth()
                : new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f));
        simpleRow.addView(ui.compact ? ui.space(1, 24) : ui.space(24, 1));

        FrameLayout right = new FrameLayout(context);
        LinearLayout rateCol = ui.column();
        rateKm = tile(rateCol, "PER DISTANCE");
        rateYear = tile(rateCol, "PER TIME");
        projection = tile(rateCol, "PROJECTION");
        rates = rateCol;
        right.addView(rateCol, new LayoutParams(-1, ui.compact ? -2 : -1));
        LinearLayout collectCol = ui.column();
        collectCol.setGravity(Gravity.CENTER_VERTICAL);
        collectCol.setPadding(ui.dp(32), ui.dp(28), ui.dp(32), ui.dp(28));
        ui.panel(collectCol);
        TextView collectKicker = ui.label(22);
        ChargingUi.set(collectKicker, "COLLECTING DATA");
        collectCol.addView(collectKicker);
        collectHead = ui.big(48, 52);
        collectCol.addView(collectHead, margins(ChargingUi.fillWidth(), 12));
        collectTrack = ui.track(14);
        ((LinearLayout.LayoutParams) collectTrack.getLayoutParams()).topMargin = ui.dp(20);
        collectCol.addView(collectTrack);
        collectBody = ui.text(24, ui.muted, 400);
        ChargingUi.set(collectBody, I18n.f(becm ? "A rate needs readings over %d days and at least one SOH change. "
                + "The BECM is read once a day when the app opens in Park."
                : "A rate needs readings over %d days and at least one SOH change.",
                HealthModel.MIN_DAYS));
        collectCol.addView(collectBody, margins(ChargingUi.fillWidth(), 14));
        // a bare View with WRAP_CONTENT height measures to all the space left; keep the divider's own 1 dp height
        sinceRule = ui.divider(false);
        ((LinearLayout.LayoutParams) sinceRule.getLayoutParams()).topMargin = ui.dp(28);
        collectCol.addView(sinceRule);
        TextView sinceLabel = ui.label(22);
        sinceKicker = sinceLabel;
        ChargingUi.set(sinceLabel, "SINCE NEW · ASSUMES 100 % AT 0 KM");
        collectCol.addView(sinceKicker, margins(ChargingUi.fillWidth(), 28));
        sinceNew = ui.text(34, ui.text, 650);
        collectCol.addView(sinceNew, margins(ChargingUi.fillWidth(), 12));
        collect = collectCol;
        right.addView(collectCol, new LayoutParams(-1, ui.compact ? -2 : -1));
        simpleRow.addView(right, ui.compact ? ChargingUi.fillWidth()
                : new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1.4f));
        simple = simpleRow;
        body.addView(simpleRow, new LayoutParams(-1, ui.compact ? -2 : -1));

        // Expert: three trend charts over the latest readings
        LinearLayout expertCol = ui.column();
        LinearLayout charts = ui.row();
        if (ui.compact) charts.setOrientation(LinearLayout.VERTICAL);
        charts.setGravity(Gravity.NO_GRAVITY);
        byTime = new HealthChartView(context, ui, "SOH vs date", "", 365.2425, "%/year", "");
        byKm = new HealthChartView(context, ui, "SOH vs distance", "", 10_000, "%/10k km", "");
        byDiff = new HealthChartView(context, ui, "SOH vs cell spread", "V diff", 1, "%/mV", "correlation, not cause");
        // the BMS's usable window (CAN, once per park): a finer capacity trend than the 0.5 % SOH steps
        byUsable = new HealthChartView(context, ui, "Usable energy vs date", "", 365.2425, "kWh/year", "");
        byUsable.setYUnit(" kWh");
        HealthChartView[] all = { byTime, byKm, byDiff, byUsable };
        for (int i = 0; i < all.length; i++) {
            if (i > 0) charts.addView(ui.compact ? ui.space(1, 20) : ui.space(20, 1));
            ui.panel(all[i]);
            charts.addView(all[i], ui.compact ? new LinearLayout.LayoutParams(-1, ui.dp(320)) : ChargingUi.weight(1));
        }
        expertCol.addView(charts, ui.compact ? ChargingUi.fillWidth()
                : new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1.25f));
        table = ui.column();
        table.setPadding(ui.dp(24), ui.dp(14), ui.dp(24), ui.dp(14));
        ui.panel(table);
        LinearLayout.LayoutParams tableLp = ui.compact ? ChargingUi.fillWidth()
                : new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
        tableLp.topMargin = ui.dp(20);
        expertCol.addView(table, tableLp);
        expert = expertCol;
        body.addView(expertCol, new LayoutParams(-1, ui.compact ? -2 : -1));

        showExpert("expert".equals(prefs.getString(PREF_VIEW, "simple")));
    }

    void setVisibleNow(boolean visible) { this.visible = visible; }

    /** Reads soh.csv off the UI thread; called when the page is shown (SOH changes at most once a day). */
    void refresh() {
        ChargingUi.background(() -> {
            try {
                List<SohRecorder.Entry> rows = BatteryDataHub.sohEntries();
                HealthModel model = HealthModel.from(rows, System.currentTimeMillis(), TimeZone.getDefault());
                List<PackEnergy.Entry> usable = BatteryDataHub.usableEntries();
                main.post(() -> { if (visible) { render(model); renderUsable(usable); } });
            } catch (RuntimeException e) {
                Log.e(TAG, "Health page load failed", e);
            }
        });
    }

    private void render(HealthModel m) {
        ring.setPct(m.latest);
        ChargingUi.set(soh, m.sohText);
        ChargingUi.set(verdict, m.verdict);
        verdict.setTextColor(m.latest >= 90 ? ui.good : m.latest >= 80 ? ui.warn : Double.isNaN(m.latest) ? ui.muted : ui.danger);
        ChargingUi.set(meta, m.source.isEmpty() ? I18n.t("No reading yet") : m.source + " · " + m.readAt + " · " + m.kmText);
        rates.setVisibility(m.enough ? View.VISIBLE : View.GONE);
        collect.setVisibility(m.enough ? View.GONE : View.VISIBLE);
        ChargingUi.set(rateKm, m.per10kText);
        ChargingUi.set(rateYear, m.perYearText);
        ChargingUi.set(projection, m.projection.isEmpty() ? "No drop yet" : m.projection);
        boolean hasReadings = Double.isFinite(m.latest);
        ChargingUi.set(collectHead, hasReadings ? m.collecting : UiFormat.MISSING);
        collectTrack.setVisibility(hasReadings ? View.VISIBLE : View.GONE);
        sinceKicker.setVisibility(hasReadings ? View.VISIBLE : View.GONE);
        sinceRule.setVisibility(hasReadings ? View.VISIBLE : View.GONE);
        sinceNew.setVisibility(hasReadings ? View.VISIBLE : View.GONE);
        ui.track(collectTrack, 0, 100.0 * m.collectDays / HealthModel.MIN_DAYS);
        ChargingUi.set(sinceNew, m.sinceNew.isEmpty() ? UiFormat.MISSING : m.sinceNew);

        String d0 = m.table.isEmpty() ? "" : m.table.get(m.table.size() - 1)[0].split(" ")[0] + " " + m.table.get(m.table.size() - 1)[0].split(" ")[1];
        String d1 = m.table.isEmpty() ? "" : m.table.get(0)[0].split(" ")[0] + " " + m.table.get(0)[0].split(" ")[1];
        byTime.setNote(hasReadings ? m.roughNote : "");
        byKm.setNote(hasReadings ? m.roughNote : "");
        byTime.setData(m.days, m.pctsAll, m.byTime, d0, d1);
        byKm.setData(m.kms, m.pctsKm, m.byKm, kmLabel(m.kms, true), kmLabel(m.kms, false));
        byDiff.setData(m.diffs, m.pctsDiff, m.byDiff, mvLabel(m.diffs, true), mvLabel(m.diffs, false));

        table.removeAllViews();
        table.addView(tableRow(new String[]{"Date", "SOH", "Source", "Odometer", "V diff"}, true));
        for (int i = 0; i < Math.min(TABLE_ROWS, m.table.size()); i++) {
            table.addView(ui.divider(false));
            table.addView(tableRow(m.table.get(i), false));
        }
        if (m.table.isEmpty()) {
            TextView none = ui.text(22, ui.muted, 400);
            ChargingUi.set(none, VehicleProfile.becmSohReadable() ? "No SOH reading yet: open the app once in Park."
                    : "No battery health reading has been reported yet.");
            table.addView(none, margins(ChargingUi.fillWidth(), 16));
        }
    }

    /** Usable window (kWh) by day since the first park reading, with its trend; the latest value under the SOH. */
    private void renderUsable(List<PackEnergy.Entry> rows) {
        int n = rows.size();
        double[] x = new double[n], y = new double[n];
        for (int i = 0; i < n; i++) {
            x[i] = (rows.get(i).ts - rows.get(0).ts) / 86_400_000d;
            y[i] = rows.get(i).usableWh / 1000d;
        }
        TimeZone zone = TimeZone.getDefault();
        // like the SOH charts: a trend only once the readings span HealthModel.MIN_DAYS; and only through readings taken
        // at a mild pack temperature (or before temperatures were kept), since the window shrinks in the cold
        double[][] mild = HealthModel.mildOnly(rows, x, y);
        boolean enough = mild[0].length >= 2 && mild[0][mild[0].length - 1] - mild[0][0] >= HealthModel.MIN_DAYS;
        byUsable.setNote(n == 0 ? "" : enough ? I18n.t("trend from readings at 15-35 °C pack temperature")
                : I18n.f("rough until %d days of readings (%d so far)", HealthModel.MIN_DAYS, (int) x[n - 1] + 1));
        byUsable.setData(x, y, enough ? HealthModel.fit(mild[0], mild[1]) : null,
                n == 0 ? "" : UiFormat.date(rows.get(0).ts, zone), n == 0 ? "" : UiFormat.date(rows.get(n - 1).ts, zone));
        int live = VehicleProfile.usableWh();
        if (live > 0) ChargingUi.set(meta, meta.getText() + " · " + I18n.f("Usable %s (BMS)", UiFormat.fixed(live / 1000d, 1, " kWh")));
    }

    private LinearLayout tableRow(String[] cells, boolean header) {
        if (ui.compact) {
            LinearLayout block = ui.column();
            if (header) {
                TextView title = ui.label(20);
                ChargingUi.set(title, "Date");
                block.addView(title);
                return block;
            }
            TextView title = ui.text(24, ui.text, 700);
            title.setText(I18n.f("%s · %s", cells[0], cells[1]));
            title.setPadding(0, ui.dp(12), 0, ui.dp(8));
            block.addView(title);
            String[] labels = { "Date", "SOH", "Source", "Odometer", "V diff" };
            for (int i = 2; i < cells.length; i++) {
                TextView detail = ui.text(22, ui.muted, 400);
                detail.setText(I18n.f("%s: %s", I18n.t(labels[i]), cells[i]));
                block.addView(detail, ChargingUi.fillWidth());
            }
            return block;
        }
        LinearLayout row = ui.row();
        row.setMinimumHeight(ui.dp(header ? 44 : 50));
        float[] weights = { 1.3f, 1f, 1f, 1.1f, 0.9f };
        for (int i = 0; i < cells.length; i++) {
            TextView t;
            if (!header && i == 2) {
                t = ui.tag(cells[i], HealthModel.sourceName(SohRecorder.BECM).equals(cells[i]), false);
                t.setPadding(ui.dp(12), ui.dp(4), ui.dp(12), ui.dp(4));
                LinearLayout holder = ui.row();
                holder.addView(t, ChargingUi.wrap());
                row.addView(holder, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, weights[i]));
                continue;
            }
            t = ui.oneLine(header ? ui.label(20) : ui.text(23, ui.text, i == 1 ? 700 : 400));
            ChargingUi.set(t, cells[i]);
            row.addView(t, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, weights[i]));
        }
        return row;
    }

    private TextView tile(LinearLayout column, String label) {
        LinearLayout tile = ui.column();
        tile.setGravity(Gravity.CENTER_VERTICAL);
        tile.setPadding(ui.dp(32), ui.dp(20), ui.dp(32), ui.dp(20));
        ui.panel(tile);
        TextView k = ui.label(22);
        ChargingUi.set(k, label);
        tile.addView(k);
        TextView value = ui.text(40, ui.text, 650);
        tile.addView(value, margins(ChargingUi.fillWidth(), 10));
        LinearLayout.LayoutParams lp = ui.compact ? ChargingUi.fillWidth()
                : new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
        if (column.getChildCount() > 0) lp.topMargin = ui.dp(20);
        column.addView(tile, lp);
        return value;
    }

    private TextView toggle(String label) {
        TextView t = ui.text(24, ui.muted, 650);
        t.setGravity(Gravity.CENTER);
        t.setMinHeight(ui.dp(60));
        t.setPadding(ui.dp(28), 0, ui.dp(28), 0);
        ChargingUi.set(t, label);
        t.setClickable(true);
        return t;
    }

    void showView(String view) { showExpert("expert".equals(view)); }

    private void showExpert(boolean on) {
        expertShown = on;
        simple.setVisibility(on ? View.GONE : View.VISIBLE);
        expert.setVisibility(on ? View.VISIBLE : View.GONE);
        ui.pill(simpleTab, !on, 999);
        ui.pill(expertTab, on, 999);
        prefs.edit().putString(PREF_VIEW, on ? "expert" : "simple").apply();
    }

    private static String kmLabel(double[] kms, boolean low) {
        if (kms.length == 0) return "";
        double v = low ? Double.POSITIVE_INFINITY : Double.NEGATIVE_INFINITY;
        for (double k : kms) v = low ? Math.min(v, k) : Math.max(v, k);
        return String.format(java.util.Locale.US, "%,.0f km", v);
    }

    private static String mvLabel(double[] mv, boolean low) {
        if (mv.length == 0) return "";
        double v = low ? Double.POSITIVE_INFINITY : Double.NEGATIVE_INFINITY;
        for (double k : mv) v = low ? Math.min(v, k) : Math.max(v, k);
        return UiFormat.fixed(v, 0, " mV");
    }

    private LinearLayout.LayoutParams margins(LinearLayout.LayoutParams lp, int topDp) {
        lp.topMargin = ui.dp(topDp);
        return lp;
    }
}
