package com.catfish.battery;

import android.app.Activity;
import android.content.res.ColorStateList;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.style.ForegroundColorSpan;
import android.text.style.RelativeSizeSpan;
import android.util.Log;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONObject;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Locale;
import java.util.TimeZone;

/**
 * The form for one charge (owner, 2026-12-01): the kWh the charger showed and the amount paid, typed fast. Two big
 * fields; the number pad on the right types into the one that is lit, a slider under each sets it roughly (kWh
 * directly, the amount through the price per kWh), − / + nudge it, and the charger's own prices from Settings fill
 * the amount in one tap. The line at the bottom shows the loss and price these give, and warns when the kWh does not
 * fit what the car recorded. The charger chips pick which charger it was (the estimate's price when nothing is paid).
 * Lies over the whole activity; saved through BatteryDataHub (setEntry / clearEntry / setCharger) off the UI thread.
 */
final class ChargeEntryDialog extends FrameLayout {
    private static final String TAG = "CatfishBattery";
    private static final int KWH = 0, PAID = 1;
    /** Slider ranges: kWh up to 1.5 x the car's kWh (at least 20), price per kWh up to 3 (or 1.5 x the dearest charger). */
    private static final double KWH_STEP = 0.1, RATE_STEP = 0.01;

    private final Activity activity;
    private final ChargingUi ui;
    private final JSONObject session;
    private final ChargingCost cost;
    private final Runnable onChange;
    private final boolean prompted, hadEntry;
    private final long start;
    private final Double carKwh;
    private final String[] text = { "", "" };
    private final TextView[] values = new TextView[2];
    private final LinearLayout[] boxes = new LinearLayout[2];
    private final TextView preview, rateLabel;
    private final SeekBar kwhBar, rateBar;
    private final double kwhMax, rateMax;
    private Button next;
    private int active = KWH;
    private boolean binding, saving;
    private String charger, chargerAtOpen;
    private final LinearLayout chargerChips, rateChips;
    private final HistoryModel.Picker picker;

    /** Opens the form over {@code activity}; {@code prompted}: shown by the charge-end prompt (offers to turn it off). */
    static ChargeEntryDialog show(Activity activity, JSONObject session, HistoryModel.Picker picker, ChargingCost cost,
                                  boolean prompted, Runnable onChange) {
        ViewGroup root = activity.findViewById(android.R.id.content);
        for (int i = root.getChildCount() - 1; i >= 0; i--) {
            if (root.getChildAt(i) instanceof ChargeEntryDialog) root.removeViewAt(i);
        }
        ChargeEntryDialog d = new ChargeEntryDialog(activity, session, picker, cost, prompted, onChange);
        root.addView(d, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        return d;
    }

    static boolean showing(Activity activity) {
        ViewGroup root = activity.findViewById(android.R.id.content);
        for (int i = 0; i < root.getChildCount(); i++) if (root.getChildAt(i) instanceof ChargeEntryDialog) return true;
        return false;
    }

    static android.os.Bundle saveUiState(Activity activity) {
        ViewGroup root = activity.findViewById(android.R.id.content);
        for (int i = 0; i < root.getChildCount(); i++) {
            if (!(root.getChildAt(i) instanceof ChargeEntryDialog)) continue;
            ChargeEntryDialog d = (ChargeEntryDialog) root.getChildAt(i);
            android.os.Bundle out = new android.os.Bundle();
            out.putLong("start", d.start); out.putBoolean("prompted", d.prompted);
            out.putString("kwh", d.text[KWH]); out.putString("paid", d.text[PAID]);
            out.putString("charger", d.charger); out.putInt("active", d.active);
            return out;
        }
        return null;
    }

    void restoreUiState(android.os.Bundle state) {
        if (state == null || state.getLong("start") != start) return;
        text[KWH] = state.getString("kwh", ""); text[PAID] = state.getString("paid", "");
        charger = state.getString("charger", charger);
        buildChargerChips();
        activate(state.getInt("active") == PAID ? PAID : KWH);
        refresh();
    }

    private ChargeEntryDialog(Activity activity, JSONObject session, HistoryModel.Picker picker, ChargingCost cost,
                              boolean prompted, Runnable onChange) {
        super(activity);
        this.activity = activity;
        this.session = session;
        this.picker = picker;
        this.cost = cost;
        this.prompted = prompted;
        this.onChange = onChange;
        ui = new ChargingUi(activity);
        start = session.optLong("start");
        carKwh = ChargingCost.kwhOf(session);
        hadEntry = ChargeStats.entered(session);
        Double paid = ChargeStats.paid(session), meter = ChargeStats.meter(session);
        if (meter != null) text[KWH] = plain(meter, 2);
        if (paid != null) text[PAID] = plain(paid, 2);
        charger = ChargingCost.str(session, "charger");
        if (charger == null) charger = "";
        chargerAtOpen = charger;
        // Stored pick of the AC/DC default is the same as Default on the form (that charger is not listed twice).
        if (picker != null) {
            for (HistoryModel.Option o : picker.options) {
                if (o.id.isEmpty() && o.on) { charger = ""; break; }
            }
        }
        kwhMax = carKwh != null && carKwh > 0 ? Math.max(20, Math.ceil(carKwh * 1.5 / 10) * 10) : 100;
        rateMax = Math.max(3, Math.ceil(maxRate() * 1.5));

        setBackgroundColor(0xA6000000);
        setClickable(true); // nothing under it takes the taps
        LinearLayout card = ui.column();
        card.setClickable(true);
        card.setBackground(ui.box(ui.night ? 0xFF101C28 : ui.surface, ui.cardEdge, 28));
        card.setPadding(ui.dp(36), ui.dp(30), ui.dp(36), ui.dp(30));
        FrameLayout.LayoutParams cardLp = new FrameLayout.LayoutParams(
                ui.compact ? Math.max(1, ResponsiveUi.width(activity) - ui.dp(48)) : ui.dp(1720),
                ui.compact ? Math.max(1, ResponsiveUi.height(activity) - ui.dp(48)) : ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER);
        cardLp.leftMargin = cardLp.rightMargin = ui.dp(ui.compact ? 24 : 48);
        addView(card, cardLp);

        // head: what charge this is, and the actions
        LinearLayout head = ui.row();
        LinearLayout titles = ui.column();
        TextView title = ui.text(32, ui.text, 750);
        ChargingUi.set(title, prompted ? "Charge finished: fill it in" : hadEntry ? "Edit this charge" : "Fill in this charge");
        titles.addView(title);
        TextView sub = ui.oneLine(ui.text(22, ui.muted, 500));
        sub.setPadding(0, ui.dp(8), 0, 0);
        ChargingUi.set(sub, describe());
        titles.addView(sub);
        head.addView(titles, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        if (hadEntry) {
            Button delete = ui.button("Delete typed values", 22, false);
            delete.setTextColor(ui.danger);
            delete.setOnClickListener(v -> delete(delete));
            head.addView(delete, gap(ChargingUi.wrap(), 16));
        }
        Button later = ui.button(prompted ? "Later" : "Cancel", 24, false);
        later.setMinWidth(ui.dp(160));
        later.setOnClickListener(v -> close());
        head.addView(later, gap(ChargingUi.wrap(), 16));
        Button save = ui.button("Save", 26, true);
        save.setMinWidth(ui.dp(200));
        save.setOnClickListener(v -> save());
        head.addView(save, gap(ChargingUi.wrap(), 16));
        if (ui.compact) {
            LinearLayout actions = ui.row();
            while (head.getChildCount() > 1) {
                View action = head.getChildAt(1);
                head.removeViewAt(1);
                if (action instanceof Button) { ((Button) action).setMinWidth(0); ((Button) action).setMinimumWidth(0); }
                actions.addView(action, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            }
            head.setOrientation(LinearLayout.VERTICAL);
            titles.setLayoutParams(ChargingUi.fillWidth());
            head.addView(actions, top(ChargingUi.fillWidth(), 12));
        }
        card.addView(head, ChargingUi.fillWidth());
        LinearLayout content = card;
        if (ui.compact) {
            android.widget.ScrollView scroll = new android.widget.ScrollView(activity);
            content = ui.column();
            scroll.addView(content, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            card.addView(scroll, ChargingUi.fillHeight());
        }

        // which charger: the default for its kind, or one from Settings
        chargerChips = ui.row();
        rateChips = ui.row();
        if (picker != null && picker.options.size() > 1) {
            LinearLayout chargers = ui.row();
            TextView label = ui.text(22, ui.muted, 600);
            ChargingUi.set(label, "Charger");
            chargers.addView(label, new LinearLayout.LayoutParams(ui.dp(150), ViewGroup.LayoutParams.WRAP_CONTENT));
            HorizontalScrollView scroll = new HorizontalScrollView(activity);
            scroll.setHorizontalScrollBarEnabled(false);
            scroll.addView(chargerChips);
            chargers.addView(scroll, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            LinearLayout.LayoutParams lp = ChargingUi.fillWidth();
            lp.topMargin = ui.dp(22);
            content.addView(chargers, lp);
        }

        // the two fields with their sliders | the number pad
        LinearLayout body = ui.row();
        body.setGravity(Gravity.TOP);
        LinearLayout.LayoutParams bodyLp = ChargingUi.fillWidth();
        bodyLp.topMargin = ui.dp(22);
        content.addView(body, bodyLp);
        LinearLayout fields = ui.column();
        body.addView(fields, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        body.addView(ui.space(36, 1));
        body.addView(pad(), new LinearLayout.LayoutParams(ui.dp(560), ViewGroup.LayoutParams.WRAP_CONTENT));
        if (ui.compact) {
            body.removeViewAt(1);
            ResponsiveUi.stack(body, ui.dp(24));
        }

        fields.addView(field(KWH, "kWh the charger showed", carKwh == null ? "" : I18n.f("car recorded %s", UiFormat.fixed(carKwh, 1, " kWh"))));
        kwhBar = slider((int) Math.round(kwhMax / KWH_STEP));
        LinearLayout kwhRow = sliderRow(kwhBar, () -> nudge(KWH, -KWH_STEP), () -> nudge(KWH, KWH_STEP), null);
        fields.addView(kwhRow, top(ChargingUi.fillWidth(), 12));
        kwhBar.setOnSeekBarChangeListener(listener(p -> { activate(KWH); setText(KWH, plain(p * KWH_STEP, 1)); }));

        fields.addView(field(PAID, "Amount paid", ""), top(ChargingUi.fillWidth(), 26));
        rateLabel = ui.oneLine(ui.text(22, ui.text, 700));
        rateLabel.setGravity(Gravity.END);
        rateBar = slider((int) Math.round(rateMax / RATE_STEP));
        LinearLayout rateRow = sliderRow(rateBar, () -> nudgeRate(-RATE_STEP), () -> nudgeRate(RATE_STEP), rateLabel);
        fields.addView(rateRow, top(ChargingUi.fillWidth(), 12));
        rateBar.setOnSeekBarChangeListener(listener(p -> setRate(p * RATE_STEP)));
        HorizontalScrollView rates = new HorizontalScrollView(activity);
        rates.setHorizontalScrollBarEnabled(false);
        rates.addView(rateChips);
        fields.addView(rates, top(ChargingUi.fillWidth(), 12));

        preview = ui.text(22, ui.muted, 600);
        preview.setLineSpacing(ui.dp(4), 1f);
        fields.addView(preview, top(ChargingUi.fillWidth(), 18));

        if (prompted) {
            TextView off = ui.text(20, ui.accent, 600);
            ChargingUi.set(off, "Stop asking after each charge");
            off.setPadding(0, ui.dp(14), 0, ui.dp(4));
            off.setClickable(true);
            off.setOnClickListener(v -> stopAsking(off));
            fields.addView(off, top(ChargingUi.wrap(), 6));
        }

        buildChargerChips();
        activate(text[KWH].isEmpty() || !text[PAID].isEmpty() ? KWH : PAID);
        refresh();
    }

    // ---- building ----

    /** "Mon 1 Dec · 14:05 · DC · 23 % → 80 % · car +28.4 kWh". */
    private String describe() {
        TimeZone tz = TimeZone.getDefault();
        String type = ChargingCost.str(session, "type");
        Double a = ChargingCost.num(session, "socStart"), z = ChargingCost.num(session, "socEnd");
        StringBuilder b = new StringBuilder(ChargingModel.when(start, false, tz));
        if (type != null && !type.isEmpty()) b.append(" · ").append(type.toUpperCase(Locale.ROOT));
        b.append(" · ").append(ChargingModel.fixed(a, 0, "")).append(" → ").append(ChargingModel.fixed(z, 0, " %"));
        if (carKwh != null) b.append(" · ").append(I18n.f("car recorded %s", "+" + UiFormat.fixed(carKwh, 1, " kWh")));
        return b.toString();
    }

    /** A field: its name, the big value box (tap to type into it) and, on the right, the car's own figure. */
    private View field(int which, String name, String reference) {
        LinearLayout col = ui.column();
        LinearLayout labels = ui.row();
        TextView n = ui.text(22, ui.muted, 600);
        ChargingUi.set(n, name);
        labels.addView(n, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        if (!reference.isEmpty()) {
            TextView r = ui.text(20, ui.muted2, 500);
            ChargingUi.set(r, reference);
            labels.addView(r);
        }
        col.addView(labels, ChargingUi.fillWidth());
        LinearLayout box = ui.row();
        box.setMinimumHeight(ui.dp(104));
        box.setPadding(ui.dp(26), 0, ui.dp(26), 0);
        box.setClickable(true);
        box.setOnClickListener(v -> activate(which));
        TextView value = ui.oneLine(ui.text(48, ui.text, 750));
        box.addView(value, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        boxes[which] = box;
        values[which] = value;
        col.addView(box, top(ChargingUi.fillWidth(), 8));
        return col;
    }

    private SeekBar slider(int max) {
        SeekBar s = new SeekBar(activity);
        s.setMax(max);
        s.setProgressTintList(ColorStateList.valueOf(ui.accent));
        s.setThumbTintList(ColorStateList.valueOf(ui.accent));
        s.setProgressBackgroundTintList(ColorStateList.valueOf(ui.night ? 0x404CC9F0 : 0xFFC8D5E2));
        s.setMinimumHeight(ui.dp(64));
        s.setPadding(ui.dp(30), 0, ui.dp(30), 0);
        return s;
    }

    /** − slider + (and a value label at the end for the price per kWh); − / + repeat while held. */
    private LinearLayout sliderRow(SeekBar bar, Runnable down, Runnable up, TextView label) {
        LinearLayout row = ui.row();
        row.addView(stepper("−", down), new LinearLayout.LayoutParams(ui.dp(76), ui.dp(64)));
        row.addView(bar, new LinearLayout.LayoutParams(0, ui.dp(64), 1f));
        row.addView(stepper("+", up), new LinearLayout.LayoutParams(ui.dp(76), ui.dp(64)));
        if (label != null) row.addView(label, gap(new LinearLayout.LayoutParams(ui.dp(230), ViewGroup.LayoutParams.WRAP_CONTENT), 16));
        return row;
    }

    @android.annotation.SuppressLint("ClickableViewAccessibility") // the tap still clicks; holding repeats it
    private TextView stepper(String sign, Runnable step) {
        TextView b = ui.text(34, ui.text, 700);
        b.setGravity(Gravity.CENTER);
        b.setBackground(ui.box(ui.night ? 0x14FFFFFF : 0xFFF0F5FA, ui.night ? 0x2E4CC9F0 : ui.panelEdge, 14));
        b.setText(sign);
        b.setClickable(true);
        b.setOnClickListener(v -> step.run());
        Runnable[] repeat = new Runnable[1];
        repeat[0] = () -> { step.run(); b.postDelayed(repeat[0], 70); };
        b.setOnTouchListener((v, e) -> {
            if (e.getAction() == MotionEvent.ACTION_DOWN) b.postDelayed(repeat[0], 450);
            else if (e.getAction() == MotionEvent.ACTION_UP || e.getAction() == MotionEvent.ACTION_CANCEL) b.removeCallbacks(repeat[0]);
            return false;
        });
        return b;
    }

    /** 1-9, ".", 0, ⌫ in a 3 x 4 grid, then Clear and Next. */
    private LinearLayout pad() {
        LinearLayout pad = ui.column();
        String[] keys = { "1", "2", "3", "4", "5", "6", "7", "8", "9", ".", "0", "⌫" };
        for (int r = 0; r < 4; r++) {
            LinearLayout row = ui.row();
            for (int c = 0; c < 3; c++) {
                String k = keys[r * 3 + c];
                Button b = ui.button(k, 38, false);
                b.setTextColor("⌫".equals(k) ? ui.muted : ui.text);
                b.setBackground(ui.box(ui.night ? 0x10FFFFFF : 0xFFF3F7FB, ui.night ? 0x2E4CC9F0 : ui.panelEdge, 16));
                b.setOnClickListener(v -> key(k));
                if ("⌫".equals(k)) b.setOnLongClickListener(v -> { setText(active, ""); return true; });
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, ui.dp(100), 1f);
                if (c > 0) lp.leftMargin = ui.dp(12);
                row.addView(b, lp);
            }
            pad.addView(row, r == 0 ? ChargingUi.fillWidth() : top(ChargingUi.fillWidth(), 12));
        }
        LinearLayout actions = ui.row();
        Button clear = ui.button("Clear", 24, false);
        clear.setOnClickListener(v -> setText(active, ""));
        actions.addView(clear, new LinearLayout.LayoutParams(0, ui.dp(84), 1f));
        next = ui.button("Next", 24, false);
        next.setOnClickListener(v -> activate(active == KWH ? PAID : KWH));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, ui.dp(84), 2f);
        lp.leftMargin = ui.dp(12);
        actions.addView(next, lp);
        pad.addView(actions, top(ChargingUi.fillWidth(), 12));
        return pad;
    }

    /** Default (the AC / DC default from Settings) and every other charger; picking one also offers its prices. */
    private void buildChargerChips() {
        chargerChips.removeAllViews();
        if (picker != null) {
            for (HistoryModel.Option o : picker.options) {
                boolean on = o.id.equals(charger);
                TextView chip = chip(o.name, on);
                chip.setOnClickListener(v -> { charger = o.id; buildChargerChips(); });
                chargerChips.addView(chip, gap(ChargingUi.wrap(), chargerChips.getChildCount() == 0 ? 0 : 12));
            }
        }
        buildRateChips();
    }

    /** The picked charger's price(s) per kWh: one tap sets the amount at that price. */
    private void buildRateChips() {
        rateChips.removeAllViews();
        JSONObject c = cost.chargerOf(sessionWithCharger());
        if (c == null) return;
        if (c.optBoolean("tou")) {
            addRateChip(c.optString("name") + " · " + I18n.t("off-peak"), c.optDouble("offPeak", 0));
            addRateChip(c.optString("name") + " · " + I18n.t("on-peak"), c.optDouble("peak", 0));
        } else {
            addRateChip(c.optString("name"), c.optDouble("price", 0));
        }
    }

    private void addRateChip(String name, double rate) {
        if (!(rate > 0)) return;
        TextView chip = chip(name + "  " + cost.rateText(rate), false);
        chip.setOnClickListener(v -> setRate(rate));
        rateChips.addView(chip, gap(ChargingUi.wrap(), rateChips.getChildCount() == 0 ? 0 : 12));
    }

    private TextView chip(String label, boolean on) {
        TextView t = ui.oneLine(ui.text(22, on ? ui.onAccent : ui.text, 650));
        t.setGravity(Gravity.CENTER_VERTICAL);
        t.setMinHeight(ui.dp(64));
        t.setPadding(ui.dp(22), 0, ui.dp(22), 0);
        t.setBackground(on ? ui.box(ui.accent, 0, 999) : ui.box(0, ui.night ? 0x404CC9F0 : ui.panelEdge, 999));
        t.setClickable(true);
        ChargingUi.set(t, label);
        return t;
    }

    // ---- typing ----

    private void activate(int which) {
        active = which;
        for (int i = 0; i < 2; i++) {
            boolean on = i == which;
            GradientDrawableHolder.paint(boxes[i], ui, on);
        }
        if (next != null) ChargingUi.set(next, which == KWH ? "Next: amount paid" : "Next: charger kWh");
    }

    private void key(String k) {
        String t = text[active];
        if ("⌫".equals(k)) { setText(active, t.isEmpty() ? t : t.substring(0, t.length() - 1)); return; }
        if (".".equals(k)) { if (!t.contains(".")) setText(active, t.isEmpty() ? "0." : t + "."); return; }
        int dot = t.indexOf('.');
        if (dot >= 0 && t.length() - dot > 2) return; // two decimals at most
        String n = "0".equals(t) ? k : t + k;
        double limit = active == KWH ? ChargeEntries.KWH_MAX : ChargeEntries.PAID_MAX;
        if (value(n) > limit) return;
        setText(active, n);
    }

    private void setText(int which, String t) {
        text[which] = t;
        refresh();
    }

    private void nudge(int which, double step) {
        activate(which);
        double v = Math.max(0, (Double.isNaN(value(text[which])) ? (which == KWH && carKwh != null ? carKwh : 0) : value(text[which])) + step);
        setText(which, plain(Math.min(which == KWH ? ChargeEntries.KWH_MAX : ChargeEntries.PAID_MAX, v), which == KWH ? 1 : 2));
    }

    /** The kWh the amount is priced on: the charger's when typed, else what the car recorded. */
    private double kwhBase() {
        double k = value(text[KWH]);
        if (Double.isFinite(k) && k > 0) return k;
        return carKwh != null && carKwh > 0 ? carKwh : Double.NaN;
    }

    private void setRate(double rate) {
        double base = kwhBase();
        activate(PAID);
        if (!Double.isFinite(base)) { flash(I18n.t("Type the charger kWh first")); return; }
        setText(PAID, plain(rate * base, 2));
    }

    private void nudgeRate(double step) {
        double base = kwhBase(), paid = value(text[PAID]);
        double rate = Double.isFinite(paid) && Double.isFinite(base) ? paid / base : 0;
        setRate(Math.max(0, Math.round((rate + step) * 100) / 100d));
    }

    /** Values, sliders and the line under them, from the typed text. */
    private void refresh() {
        binding = true;
        String sym = cost.symbol();
        for (int i = 0; i < 2; i++) {
            String t = text[i];
            SpannableStringBuilder b = new SpannableStringBuilder();
            if (i == PAID) append(b, sym + " ", ui.muted, 0.6f);
            if (t.isEmpty()) append(b, I18n.t("not typed"), ui.muted2, 0.62f);
            else b.append(t);
            if (i == KWH) append(b, "  kWh", ui.muted, 0.55f);
            values[i].setText(b);
        }
        double k = value(text[KWH]), p = value(text[PAID]), base = kwhBase();
        kwhBar.setProgress(Double.isFinite(k) ? (int) Math.round(Math.min(kwhMax, k) / KWH_STEP) : 0);
        double rate = Double.isFinite(p) && Double.isFinite(base) && base > 0 ? p / base : Double.NaN;
        rateBar.setProgress(Double.isFinite(rate) ? (int) Math.round(Math.min(rateMax, rate) / RATE_STEP) : 0);
        ChargingUi.set(rateLabel, Double.isFinite(rate) ? cost.rateText(rate) : I18n.t("price per kWh"));
        preview.setText(previewText(k, p));
        binding = false;
    }

    /** "loss 9.1 % · 1.46 ¥/kWh", or what does not fit. */
    private CharSequence previewText(double k, double p) {
        SpannableStringBuilder b = new SpannableStringBuilder();
        boolean hasK = Double.isFinite(k) && k > 0, hasP = Double.isFinite(p);
        if (!hasK && !hasP) {
            append(b, I18n.t("Type at least one of them. Only typed values count as paid and give the charging loss; "
                    + "a charge left empty keeps an estimate from the Settings prices."), ui.muted, 1f);
            return b;
        }
        if (hasK && carKwh != null && carKwh > 0) {
            double loss = (1 - carKwh / k) * 100;
            if (loss < ChargeStats.LOSS_MIN) append(b, I18n.f("The car took in %s, more than the charger gave: check the kWh", UiFormat.fixed(carKwh, 1, " kWh")), ui.warn, 1f);
            else if (loss > ChargeStats.LOSS_MAX) append(b, I18n.f("A %s loss is too high: check the kWh", UiFormat.fixed(loss, 0, " %")), ui.warn, 1f);
            else append(b, I18n.t("Charging loss") + " " + UiFormat.fixed(Math.max(0, loss), 1, " %"), ui.text, 1f);
        }
        if (hasP && hasK) {
            sep(b);
            append(b, I18n.f("%s per charger kWh", cost.money(p / k)), ui.text, 1f);
        }
        if (hasP && carKwh != null && carKwh > 0) {
            sep(b);
            append(b, I18n.f("%s per kWh stored", cost.money(p / carKwh)), ui.muted, 1f);
        }
        return b;
    }

    private static void sep(SpannableStringBuilder b) { if (b.length() > 0) b.append("   ·   "); }

    private static void append(SpannableStringBuilder b, String s, int color, float size) {
        int at = b.length();
        b.append(s);
        b.setSpan(new ForegroundColorSpan(color), at, b.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        if (size != 1f) b.setSpan(new RelativeSizeSpan(size), at, b.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
    }

    private SeekBar.OnSeekBarChangeListener listener(java.util.function.IntConsumer onUser) {
        return new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar s, int progress, boolean fromUser) {
                if (fromUser && !binding) onUser.accept(progress);
            }
            @Override public void onStartTrackingTouch(SeekBar s) { }
            @Override public void onStopTrackingTouch(SeekBar s) { }
        };
    }

    // ---- saving ----

    private void save() {
        if (saving) return;
        double k = value(text[KWH]), p = value(text[PAID]);
        boolean typed = Double.isFinite(k) || Double.isFinite(p);
        boolean pick = !charger.equals(chargerAtOpen);
        if (!typed && !pick) { flash(I18n.t("Type the charger kWh or the amount paid")); return; }
        if (typed && !ChargeEntries.valid(p, k)) { flash(I18n.t("Check the values: kWh above 0, amounts 0 or more")); return; }
        saving = true;
        final String chosen = charger;
        ChargingUi.background(() -> {
            boolean ok = true;
            try {
                if (typed) BatteryDataHub.setEntry(start, p, k);
                else if (hadEntry) BatteryDataHub.clearEntry(start);
                if (pick) BatteryDataHub.setCharger(String.valueOf(start), chosen);
            } catch (RuntimeException e) { Log.e(TAG, "Charge entry not saved", e); ok = false; }
            final boolean done = ok;
            post(() -> {
                saving = false;
                if (!done) { flash(I18n.t("Not saved, try again")); return; }
                Toast.makeText(activity, I18n.t("Charge saved"), Toast.LENGTH_SHORT).show();
                close();
                if (onChange != null) onChange.run();
            });
        });
    }

    /** Two taps: the first arms it for 4 s. Removes the typed values only; the charge stays. */
    private void delete(Button b) {
        if (b.getTag() == null) {
            b.setTag(Boolean.TRUE);
            ChargingUi.set(b, "Tap again to delete");
            b.postDelayed(() -> { b.setTag(null); ChargingUi.set(b, "Delete typed values"); }, 4000);
            return;
        }
        ChargingUi.background(() -> {
            boolean ok = true;
            try { BatteryDataHub.clearEntry(start); }
            catch (RuntimeException e) { Log.e(TAG, "Charge entry not deleted", e); ok = false; }
            final boolean done = ok;
            post(() -> {
                if (!done) { flash(I18n.t("Not saved, try again")); return; }
                Toast.makeText(activity, I18n.t("Typed values deleted"), Toast.LENGTH_SHORT).show();
                close();
                if (onChange != null) onChange.run();
            });
        });
    }

    /** Turns the charge-end prompt off in Settings, from the prompt itself. */
    private void stopAsking(TextView link) {
        link.setEnabled(false);
        ChargingUi.background(() -> {
            boolean ok = true;
            try {
                JSONObject s = new JSONObject(BatteryDataHub.settingsJson()).getJSONObject("settings");
                BatteryDataHub.saveSettings(s.put("askAfterCharge", false).toString());
            } catch (Exception e) { Log.e(TAG, "Prompt setting not saved", e); ok = false; }
            final boolean done = ok;
            post(() -> {
                ChargingUi.set(link, done ? "Turned off; turn it on again in Settings > Preferences" : "Not saved, try again");
                link.setEnabled(!done);
            });
        });
    }

    void close() {
        ChargePrompt.clear(activity);
        if (getParent() instanceof ViewGroup) ((ViewGroup) getParent()).removeView(this);
    }

    private void flash(String message) {
        preview.setText(message);
        preview.setTextColor(ui.warn);
        preview.postDelayed(() -> { preview.setTextColor(ui.muted); refresh(); }, 2500);
    }

    // ---- helpers ----

    private JSONObject sessionWithCharger() {
        try { return new JSONObject(session.toString()).put("charger", charger.isEmpty() ? JSONObject.NULL : charger); }
        catch (org.json.JSONException e) { return session; }
    }

    private double maxRate() {
        double max = 0;
        org.json.JSONArray list = cost.settingsChargers();
        for (int i = 0; list != null && i < list.length(); i++) {
            JSONObject c = list.optJSONObject(i);
            if (c == null) continue;
            max = Math.max(max, Math.max(c.optDouble("price", 0), Math.max(c.optDouble("peak", 0), c.optDouble("offPeak", 0))));
        }
        return max;
    }

    /** The typed text as a number; NaN when empty. */
    static double value(String t) {
        if (t == null || t.isEmpty() || ".".equals(t)) return Double.NaN;
        try { return Double.parseDouble(t.endsWith(".") ? t + "0" : t); } catch (NumberFormatException e) { return Double.NaN; }
    }

    /** A number as the field shows it: at most {@code decimals}, no trailing zeros. */
    static String plain(double v, int decimals) {
        return new BigDecimal(v).setScale(decimals, RoundingMode.HALF_UP).stripTrailingZeros().toPlainString();
    }

    private LinearLayout.LayoutParams gap(LinearLayout.LayoutParams lp, int left) {
        lp.leftMargin = ui.dp(left);
        return lp;
    }

    private LinearLayout.LayoutParams top(LinearLayout.LayoutParams lp, int dp) {
        lp.topMargin = ui.dp(dp);
        return lp;
    }

    /** The field boxes: lit (accent edge, tint) for the one the pad types into. */
    private static final class GradientDrawableHolder {
        static void paint(LinearLayout box, ChargingUi ui, boolean on) {
            android.graphics.drawable.GradientDrawable d = ui.box(on ? (ui.night ? 0x1A4CC9F0 : 0x0F2368C5) : (ui.night ? 0x08FFFFFF : 0xFFF6F9FC),
                    0, 18);
            d.setStroke(ui.dp(on ? 3 : 1), on ? ui.accent : ui.night ? 0x334CC9F0 : ui.panelEdge);
            box.setBackground(d);
        }
    }
}
