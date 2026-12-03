package com.catfish.battery;

import android.content.Context;
import android.view.Gravity;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import org.json.JSONObject;

import java.util.List;

/**
 * Data page: every value from the car and every worked-out figure (DataSheet), with its source and how it is worked
 * out, grouped. Two exports (Exports, owner 2026-12-01): the current data as CSV with every cell and sensor, and all
 * history as one JSON document. Refreshed every 3 s while shown, off the UI thread; the charges every 30 s.
 */
final class DataPage extends FrameLayout {
    private static final long RELOAD_MS = 3000L;
    private static final float[] WEIGHTS = { 1.15f, 1f, 1.35f, 2.2f };

    private final ChargingUi ui;
    private final TextView kicker;
    private final LinearLayout table;
    private boolean visible;
    private org.json.JSONArray sessions;
    private long sessionsAt;
    private int generation;
    private final Runnable tick = this::tick;

    DataPage(Context context) {
        super(context);
        ui = new ChargingUi(context);
        LinearLayout card = ui.card();
        addView(card, new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        LinearLayout head = ui.row();
        if (ui.compact) head.setOrientation(LinearLayout.VERTICAL);
        head.setMinimumHeight(ui.dp(76));
        LinearLayout titles = ui.column();
        titles.addView(ui.title("Data"));
        kicker = ui.kicker();
        ChargingUi.set(kicker, "Every value from the car and how each figure is worked out");
        titles.addView(kicker);
        head.addView(titles, ui.compact ? ChargingUi.fillWidth()
                : new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        LinearLayout actions = ui.compact ? ui.row() : head;
        if (ui.compact) head.addView(actions, ChargingUi.fillWidth());
        Button history = ui.button("Export all history", 24, false);
        history.setMinWidth(ui.dp(260));
        history.setOnClickListener(v -> exportHistory());
        actions.addView(history);
        Button export = ui.button("Export current data", 24, true);
        export.setMinWidth(ui.dp(260));
        export.setOnClickListener(v -> export());
        LinearLayout.LayoutParams exportLp = ChargingUi.wrap();
        exportLp.leftMargin = ui.dp(16);
        actions.addView(export, exportLp);
        LinearLayout.LayoutParams headLp = ChargingUi.fillWidth();
        headLp.bottomMargin = ui.dp(16);
        card.addView(head, headLp);

        LinearLayout panel = ui.column();
        ui.panel(panel);
        panel.setPadding(ui.dp(24), ui.dp(12), ui.dp(24), ui.dp(12));
        panel.addView(line(new String[] { I18n.t("Item"), I18n.t("Value"), I18n.t("Source"), I18n.t("How it is worked out") }, true));
        ScrollView scroll = new ScrollView(context);
        scroll.setVerticalScrollBarEnabled(true);
        table = ui.column();
        scroll.addView(table, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        panel.addView(scroll, ChargingUi.fillHeight());
        card.addView(panel, ChargingUi.fillHeight());
    }

    void setVisibleNow(boolean visible) {
        this.visible = visible;
        removeCallbacks(tick);
        if (visible) tick();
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

    private static JSONObject data() {
        try { return new JSONObject(BatteryDataHub.dataJson()); }
        catch (Exception e) { return new JSONObject(); }
    }

    private void load() {
        final int gen = ++generation;
        final boolean fresh = System.currentTimeMillis() - sessionsAt < 30_000L;
        final org.json.JSONArray known = sessions;
        ChargingUi.background(() -> {
            org.json.JSONArray list = known;
            if (!fresh) {
                try { list = new JSONObject(BatteryDataHub.sessionsJson()).optJSONArray("sessions"); }
                catch (Exception e) { list = known; }
            }
            final org.json.JSONArray charges = list;
            List<DataSheet.Row> rows = DataSheet.rows(data(), charges, false);
            post(() -> {
                if (!fresh) { sessions = charges; sessionsAt = System.currentTimeMillis(); }
                if (gen == generation && visible) render(rows);
            });
        });
    }

    private void render(List<DataSheet.Row> rows) {
        table.removeAllViews();
        String group = null;
        for (DataSheet.Row r : rows) {
            if (!r.group.equals(group)) {
                group = r.group;
                TextView g = ui.oneLine(ui.text(24, ui.accent, 700));
                ChargingUi.set(g, group);
                g.setPadding(0, ui.dp(table.getChildCount() == 0 ? 8 : 22), 0, ui.dp(6));
                table.addView(g);
            } else {
                table.addView(ui.divider(false));
            }
            table.addView(line(new String[] { r.item, r.value, r.source, r.how }, false));
        }
    }

    private LinearLayout line(String[] cells, boolean header) {
        if (ui.compact) {
            LinearLayout block = ui.column();
            LinearLayout values = ui.row();
            for (int i = 0; i < 2; i++) {
                TextView t = header ? ui.label(20) : ui.text(24, ui.text, i == 1 ? 700 : 500);
                t.setText(cells[i]);
                t.setPadding(0, ui.dp(8), ui.dp(16), ui.dp(8));
                values.addView(t, new LinearLayout.LayoutParams(0, -2, i == 0 ? 1.1f : 1f));
            }
            block.addView(values, ChargingUi.fillWidth());
            if (!header) for (int i = 2; i < cells.length; i++) {
                if (cells[i] == null || cells[i].isEmpty()) continue;
                TextView detail = ui.text(20, ui.muted, 400);
                detail.setText(I18n.f("%s: %s", I18n.t(i == 2 ? "Source" : "How it is worked out"), cells[i]));
                detail.setPadding(0, 0, 0, ui.dp(8));
                block.addView(detail, ChargingUi.fillWidth());
            }
            return block;
        }
        LinearLayout row = ui.row();
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setMinimumHeight(ui.dp(header ? 44 : 52));
        for (int i = 0; i < cells.length; i++) {
            TextView t = header ? ui.label(20) : ui.text(i == 1 ? 23 : 20, i == 1 ? ui.text : i == 0 ? ui.text : ui.muted, i == 1 ? 700 : 400);
            if (!header && i >= 2) t.setLineSpacing(ui.dp(2), 1f);
            t.setText(cells[i]); // already in the app language (DataSheet)
            t.setPadding(0, ui.dp(6), ui.dp(16), ui.dp(6));
            row.addView(t, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, WEIGHTS[i]));
        }
        return row;
    }

    /** The current data as CSV (also "-e view export" for car and emulator checks). */
    void export() { Exports.current(getContext()); }

    /** All history as JSON ("-e view export-history"). */
    void exportHistory() { Exports.history(getContext()); }
}
