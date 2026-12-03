package com.catfish.battery;

import android.content.Context;
import android.content.res.ColorStateList;
import android.text.Editable;
import android.text.InputFilter;
import android.text.InputType;
import android.text.TextWatcher;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.EditorInfo;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TimeZone;
import java.util.function.IntConsumer;

/**
 * Settings page: a summary card per section on the left (Preferences, Chargers & prices, Totals & reset, About), each
 * showing its current values, and the open section on the right; Save at the bottom.
 * Loads BatteryDataHub.settingsJson(), saves with saveSettings(json); BatterySettings.clean stays the validation and
 * fields it would change show the saved value inline. Edits live in a {@link SettingsForm} until Save, so they
 * survive focus changes and switching tabs.
 */
final class SettingsPage extends FrameLayout {
    private static final String TAG = "CatfishBattery";

    private final ChargingUi ui;
    private static final String[] SECTIONS = { "Vehicle & language", "Data connection", "Region", "Preferences", "Chargers & prices", "Totals & reset", "About" };
    private static final int[] ICONS = { R.drawable.ic_settings_vehicle, R.drawable.ic_settings_connection,
            R.drawable.ic_settings_region, R.drawable.ic_settings_preferences, R.drawable.ic_settings_chargers,
            R.drawable.ic_settings_totals, R.drawable.ic_settings_about };
    // summary slots, in SECTIONS order
    private static final int S_VEHICLE = 0, S_CONNECTION = 1, S_REGION = 2, S_PREFS = 3, S_CHARGERS = 4, S_TOTALS = 5, S_ABOUT = 6;
    private static final long CONNECTION_POLL_MS = 2_000L;

    private final LinearLayout chargersBox, prefs, totals, region, pricesBox, vehicle, connection, connectionStatusBox;
    private Spinner connectionModeSpinner;
    private Spinner sectionPicker;
    private boolean connectionBinding, visibleNow;
    private int currentSection;
    private final Runnable connectionTick = this::tickConnection;
    private final Runnable evccListener = () -> post(this::refreshConnection);
    private TextView chargersNote;
    private final View[] items = new View[SECTIONS.length], panes;
    private final TextView[] summaries = new TextView[SECTIONS.length];
    private final ImageView[] sectionIcons = new ImageView[SECTIONS.length];
    private final ScrollView detail;
    private final TextView state;
    private final Button save;
    private final Map<String, TextView> errors = new HashMap<>();
    private final Map<String, TextView> unitLabels = new HashMap<>();
    private final List<View[]> defaultButtons = new ArrayList<>();
    private SettingsForm form;
    private JSONObject saved;
    private Long nextReset;
    private boolean dirty, loading, saving, binding;
    private TextView nextResetLine;
    private Spinner daySpinner;
    private ChargerPrices prices;
    private boolean pricesOnline, fetchStarted;
    private JSONObject live; // the dataJson() poll read when the page was shown, for the cost to 80 %

    SettingsPage(Context context) {
        super(context);
        ui = new ChargingUi(context);
        LinearLayout card = ui.card();
        addView(card, new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        LinearLayout body = ui.row();
        body.setGravity(Gravity.NO_GRAVITY);
        card.addView(body, ChargingUi.fillHeight());

        // left: one card per section with its current values, so the state reads without opening it
        ScrollView navScroll = new ScrollView(context);
        navScroll.setVerticalScrollBarEnabled(false);
        LinearLayout list = ui.column();
        for (int i = 0; i < SECTIONS.length; i++) {
            final int at = i;
            summaries[i] = ui.oneLine(ui.text(20, ui.muted, 400));
            items[i] = item(i, SECTIONS[i], summaries[i]);
            items[i].setOnClickListener(v -> show(at));
            LinearLayout.LayoutParams lp = ChargingUi.fillWidth();
            if (i > 0) lp.topMargin = ui.dp(12);
            list.addView(items[i], lp);
        }
        navScroll.addView(list, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        if (ui.compact) {
            body.setOrientation(LinearLayout.VERTICAL);
            sectionPicker = spinner(SECTIONS, 0, i -> { if (i != currentSection) show(i); });
            body.addView(sectionPicker, ChargingUi.fillWidth());
            body.addView(ui.space(1, 16));
        } else {
            body.addView(navScroll, new LinearLayout.LayoutParams(ui.dp(560), ViewGroup.LayoutParams.MATCH_PARENT));
            body.addView(ui.space(24, 1));
        }

        // right: the open section
        detail = pane();
        LinearLayout sections = ui.column();
        detail.addView(sections, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        body.addView(detail, ui.compact ? ChargingUi.fillHeight() : ChargingUi.weight(1f));

        LinearLayout chargers = ui.column();
        View chargersHead = h3("Chargers & prices", TOU_NOTE);
        chargersNote = (TextView) ((LinearLayout) chargersHead).getChildAt(1);
        chargers.addView(chargersHead);
        chargersBox = ui.column();
        chargers.addView(chargersBox, ChargingUi.fillWidth());
        Button add = ui.button("+ Add charger", 24, false);
        add.setOnClickListener(v -> addCharger());
        LinearLayout.LayoutParams addLp = ChargingUi.wrap();
        addLp.topMargin = ui.dp(20);
        chargers.addView(add, addLp);
        prefs = ui.column();
        totals = ui.column();
        region = ui.column();
        pricesBox = ui.column();
        vehicle = ui.column();
        connection = ui.column();
        connectionStatusBox = ui.column();
        panes = new View[] { vehicle, connection, region, prefs, chargers, totals, about() };
        for (View p : panes) sections.addView(p, ChargingUi.fillWidth());

        // save bar
        LinearLayout bar = ui.row();
        bar.setBackground(ui.box(ui.panel, ui.panelEdge, 18));
        bar.setPadding(ui.dp(18), ui.dp(12), ui.dp(18), ui.dp(12));
        state = ui.oneLine(ui.text(24, ui.muted, 600));
        bar.addView(state, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        save = ui.button("Save", 28, true);
        save.setMinWidth(ui.dp(220));
        save.setOnClickListener(v -> save());
        bar.addView(save);
        LinearLayout.LayoutParams barLp = ChargingUi.fillWidth();
        barLp.topMargin = ui.dp(20);
        card.addView(bar, barLp);
        setState("Loading…", ui.muted);
        saveEnabled(false);
        buildVehicle();
        buildConnection();
        ChargingUi.set(summaries[S_ABOUT], "v" + BuildConfig.VERSION_NAME + " · " + I18n.t("built") + " " + UiFormat.date(BuildConfig.BUILD_TIME, TimeZone.getDefault()));
        show(0);
    }

    private LinearLayout item(int section, String title, TextView summary) {
        LinearLayout row = ui.row();
        row.setPadding(ui.dp(20), ui.dp(18), ui.dp(16), ui.dp(18));
        row.setClickable(true);
        row.setFocusable(true);
        ImageView ic = new ImageView(getContext());
        ic.setImageResource(ICONS[section]);
        ic.setScaleType(ImageView.ScaleType.FIT_CENTER);
        ic.setPadding(ui.dp(14), ui.dp(14), ui.dp(14), ui.dp(14));
        ic.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO); // the whole row has its section label
        sectionIcons[section] = ic;
        row.addView(ic, new LinearLayout.LayoutParams(ui.dp(64), ui.dp(64)));
        LinearLayout text = ui.column();
        TextView t = ui.text(26, ui.text, 700);
        ChargingUi.set(t, title);
        text.addView(t);
        summary.setPadding(0, ui.dp(8), 0, 0);
        text.addView(summary);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        lp.leftMargin = ui.dp(18);
        row.addView(text, lp);
        TextView chevron = ui.text(34, ui.muted, 400);
        ChargingUi.set(chevron, "›");
        row.addView(chevron);
        row.setContentDescription(I18n.t(title));
        return row;
    }

    /** Opens one section on the right and marks its card. */
    private void show(int at) {
        at = Math.max(0, Math.min(panes.length - 1, at));
        currentSection = at;
        if (sectionPicker != null && sectionPicker.getSelectedItemPosition() != at) sectionPicker.setSelection(at);
        for (int i = 0; i < panes.length; i++) {
            boolean on = i == at;
            panes[i].setVisibility(on ? VISIBLE : GONE);
            items[i].setBackground(ui.box(on ? (ui.night ? 0x144CC9F0 : 0x0F2368C5) : ui.panel, on ? ui.accent : ui.panelEdge, 20));
            items[i].setSelected(on);
            sectionIcons[i].setImageTintList(ColorStateList.valueOf(on
                    ? getContext().getColor(R.color.tab_on_text) : ui.muted));
            sectionIcons[i].setBackground(ui.box(on ? ui.accent : (ui.night ? 0x164CC9F0 : 0x122368C5), 0, 16));
        }
        detail.scrollTo(0, 0);
        updateConnectionPolling();
    }

    android.os.Bundle saveUiState() {
        android.os.Bundle out = new android.os.Bundle();
        out.putInt("section", currentSection);
        out.putInt("scroll", detail.getScrollY());
        out.putBoolean("dirty", dirty);
        if (saved != null) out.putString("saved", saved.toString());
        if (nextReset != null) out.putLong("nextReset", nextReset);
        if (form != null) {
            try {
                JSONObject draft = form.toJson().put("lossAc", form.lossAc).put("lossDc", form.lossDc).put("budget", form.budget);
                org.json.JSONArray chargers = draft.getJSONArray("chargers");
                for (int i = 0; i < form.chargers.size(); i++) {
                    SettingsForm.Charger c = form.chargers.get(i);
                    chargers.getJSONObject(i).put("name", c.name).put("price", c.price).put("offPeak", c.offPeak).put("peak", c.peak);
                }
                out.putString("draft", draft.toString());
            } catch (JSONException e) { Log.w(TAG, "Settings draft could not be retained", e); }
        }
        return out;
    }

    void restoreUiState(android.os.Bundle state) {
        if (state == null) return;
        show(state.getInt("section", 0));
        String draft = state.getString("draft");
        if (draft != null) {
            try {
                JSONObject raw = new JSONObject(draft);
                form = SettingsForm.from(raw);
                form.lossAc = raw.optString("lossAc");
                form.lossDc = raw.optString("lossDc");
                form.budget = raw.optString("budget");
                org.json.JSONArray chargers = raw.optJSONArray("chargers");
                for (int i = 0; chargers != null && i < form.chargers.size(); i++) {
                    JSONObject x = chargers.getJSONObject(i);
                    SettingsForm.Charger c = form.chargers.get(i);
                    c.name = x.optString("name"); c.price = x.optString("price");
                    c.offPeak = x.optString("offPeak"); c.peak = x.optString("peak");
                }
                saved = state.getString("saved") == null ? null : new JSONObject(state.getString("saved"));
                nextReset = state.containsKey("nextReset") ? state.getLong("nextReset") : null;
                dirty = state.getBoolean("dirty");
                build();
                if (dirty) changed(); else idle();
            } catch (JSONException e) { Log.w(TAG, "Settings draft could not be restored", e); }
        }
        detail.post(() -> detail.scrollTo(0, state.getInt("scroll", 0)));
        // Draft restoration intentionally keeps dirty=true. Still reload reference prices and live metadata;
        // load() refreshes those before its dirty guard and will not overwrite the driver's form.
        if (prices == null) load();
    }

    static final String[] VIEWS = { "vehicle", "connection", "region", "prefs", "chargers", "totals", "about" };

    /** One of {@link #VIEWS} opens that section; other names are ignored. */
    void showView(String view) {
        for (int i = 0; i < VIEWS.length; i++) if (VIEWS[i].equals(view)) show(i);
    }

    private void summaries() {
        if (form == null) return;
        ChargingUi.set(summaries[S_REGION], ChargerPrices.regionSummary(prices, form.currency));
        ChargingUi.set(summaries[S_PREFS], form.prefsSummary());
        ChargingUi.set(summaries[S_CHARGERS], form.chargersSummary());
        ChargingUi.set(summaries[S_TOTALS], form.totalsSummary());
    }

    private void saveEnabled(boolean on) {
        save.setEnabled(on);
        save.setAlpha(on ? 1f : .45f);
    }

    /** Nothing edited: say whether these are saved settings or the defaults. */
    private void idle() {
        boolean wasSaved = saved != null && saved.optBoolean("_saved");
        setState(wasSaved ? "✓  Saved" : "Default settings", wasSaved ? ui.good : ui.muted);
        saveEnabled(false);
    }

    // ---- Region: currency, peak hours and public charger prices ----

    static final String TOU_NOTE = "TOU: weekdays 09:00–22:00 on-peak, nights and weekends off-peak. A charge while parked "
            + "has no known time and counts as off-peak. Public holidays are not known.";

    /** The country picks the currency; its peak hours and public networks follow. */
    private void buildRegion() {
        region.removeAllViews();
        region.addView(h3("Region", "Sets the currency, the peak hours and the public charging networks listed below."));
        java.util.List<String[]> choices = ChargerPrices.regionChoices(prices);
        String[] labels = new String[choices.size()];
        int at = 0;
        for (int i = 0; i < labels.length; i++) {
            labels[i] = choices.get(i)[1] + " · " + ChargingCost.CURRENCY.get(choices.get(i)[0]);
            if (choices.get(i)[0].equals(form.currency)) at = i;
        }
        boolean wasBinding = binding;
        binding = true;
        prow(region, "Country", "every price and total uses its currency", spinner(labels, at, i -> {
            if (choices.get(i)[0].equals(form.currency)) return;
            form.currency = choices.get(i)[0];
            units();
            changed();
            post(this::buildRegion);
        }));
        binding = wasBinding;
        LinearLayout.LayoutParams lp = ChargingUi.fillWidth();
        lp.topMargin = ui.dp(24);
        if (pricesBox.getParent() != null) ((ViewGroup) pricesBox.getParent()).removeView(pricesBox);
        region.addView(pricesBox, lp);
        buildPrices();
        ChargerPrices.Region r = prices == null ? null : prices.forCurrency(form.currency);
        if (chargersNote != null) ChargingUi.set(chargersNote, r != null && !r.peakHours.isEmpty() ? I18n.t(r.peakHours) + (I18n.zh() ? "。" : ".") : TOU_NOTE);
        summaries();
    }

    /** Once per app run: the GitHub copy of the price list, off the settings thread so a slow network never blocks Save. */
    private void fetchPrices() {
        if (fetchStarted) return;
        fetchStarted = true;
        Context app = getContext().getApplicationContext();
        ChargingUi.background(() -> {
            ChargerPrices fresh = ChargerPrices.fetch(app);
            if (fresh == null) return;
            post(() -> { prices = fresh; pricesOnline = true; if (form != null) buildRegion(); });
        });
    }

    /** The networks for the chosen currency, each with its price, the cost from the live SOC to 80 % and its source. */
    private void buildPrices() {
        pricesBox.removeAllViews();
        if (form == null) return;
        ChargerPrices.Region r = prices == null ? null : prices.forCurrency(form.currency);
        if (r == null) {
            TextView none = hint(I18n.f("No public network list for %s yet; add your chargers by hand.", form.currency));
            pricesBox.addView(none);
            return;
        }
        String updated = ChargerPrices.dateText(prices.updated);
        pricesBox.addView(h3(I18n.t("Charging prices") + " · " + I18n.t(r.name),
                (updated.isEmpty() ? "" : I18n.t("Updated") + " " + updated + " · ") + I18n.t(pricesOnline ? "online copy" : "offline copy")
                        + I18n.t(". Tap Add to make one your charger, then Save.")));
        double loss = SettingsForm.priceOf(form.lossDc);
        Double kwh = ChargerPrices.kwhTo(live, 80);
        Double soc = live == null ? null : ChargingCost.num(live, "soc");
        String basis = kwh == null ? I18n.t("Cost to 80 % needs the car's live SOC and pack energy.")
                : kwh == 0 ? I18n.f("The pack is at %s, already at 80 %% or more.", UiFormat.fixed(soc, 0, " %"))
                : I18n.f("Cost to 80 %%: %s from %s", UiFormat.fixed(kwh, 1, " kWh"), UiFormat.fixed(soc, 0, " %"))
                        + (loss > 0 ? I18n.f(", DC loss %s %% added.", SettingsForm.shown(loss)) : I18n.zh() ? "。" : ".");
        TextView note = hint(r.peakHours.isEmpty() ? basis : I18n.t(r.peakHours) + (I18n.zh() ? "。" : ". ") + basis);
        note.setPadding(0, 0, 0, ui.dp(8));
        pricesBox.addView(note);
        ChargingCost money = new ChargingCost(form.toJson(), TimeZone.getDefault());
        for (ChargerPrices.Network n : r.networks) {
            pricesBox.addView(ui.divider(false));
            pricesBox.addView(priceRow(n, kwh, loss, money), ChargingUi.fillWidth());
        }
    }

    private LinearLayout priceRow(ChargerPrices.Network n, Double kwh, double loss, ChargingCost money) {
        LinearLayout row = ui.row();
        row.setPadding(0, ui.dp(14), 0, ui.dp(14));
        LinearLayout text = ui.column();
        TextView name = ui.text(24, ui.text, 700);
        ChargingUi.set(name, n.detail.isEmpty() ? I18n.t(n.brand) : I18n.t(n.brand) + " · " + I18n.t(n.detail));
        text.addView(name);
        String from = n.from ? I18n.t("from") + " " : "";
        String rate = n.tou ? from + rate(n.peak) + " " + I18n.t("on-peak") + " · " + rate(n.offPeak) + " " + I18n.t("off-peak") : from + rate(n.price);
        String to80 = "  ·  " + I18n.t("to 80 %") + " ";
        String cost = kwh == null ? "" : n.tou
                ? to80 + money.money(ChargerPrices.cost(kwh, n.peak, loss)) + " / " + money.money(ChargerPrices.cost(kwh, n.offPeak, loss))
                : to80 + money.money(ChargerPrices.cost(kwh, n.price, loss));
        TextView price = ui.text(22, ui.accent2, 600);
        price.setPadding(0, ui.dp(4), 0, 0);
        ChargingUi.set(price, rate + cost);
        text.addView(price);
        TextView source = ui.text(18, ui.muted2, 400);
        source.setPadding(0, ui.dp(4), 0, 0);
        String date = ChargerPrices.dateText(n.date);
        ChargingUi.set(source, I18n.t(n.source) + (date.isEmpty() ? "" : " · " + date));
        text.addView(source);
        row.addView(text, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        Button add = ui.button("+ Add", 22, false);
        add.setContentDescription(I18n.f("Add %s as a charger", n.chargerName()));
        add.setOnClickListener(v -> addFromNetwork(n));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ui.dp(76));
        lp.leftMargin = ui.dp(16);
        row.addView(add, lp);
        return row;
    }

    /** "7.40 ฿/kWh"; three decimals only when the source has them (US averages like 0.649). */
    private String rate(double v) {
        boolean cents = Math.abs(v * 100 - Math.round(v * 100)) < 1e-6;
        return UiFormat.fixed(v, cents ? 2 : 3, " " + unitText());
    }

    /** A new charger row filled from a network's prices; the driver still taps Save, as for any edit. */
    private void addFromNetwork(ChargerPrices.Network n) {
        SettingsForm.Charger c = form.addCharger(System.currentTimeMillis());
        c.name = n.chargerName();
        c.tou = n.tou;
        c.price = n.tou ? "" : SettingsForm.shown(n.price);
        c.peak = SettingsForm.shown(n.peak);
        c.offPeak = SettingsForm.shown(n.offPeak);
        binding = true;
        addRow(c);
        binding = false;
        markDefaults();
        changed();
        Toast.makeText(getContext(), I18n.f("Added %s to Chargers & prices. Tap Save to keep it.", c.name), Toast.LENGTH_SHORT).show();
    }

    private TextView hint(String text) {
        TextView t = ui.text(20, ui.muted, 400);
        t.setLineSpacing(ui.dp(4), 1f);
        ChargingUi.set(t, text);
        return t;
    }

    // ---- About ----

    /** Set to the owner's https://ko-fi.com/<name> to show the Ko-fi card with its QR code; empty hides it. */
    static final String KOFI_URL = "https://ko-fi.com/catfishfarm";
    /** The fork's developer and repository (Apache-2.0: the original author's notice above stays). */
    static final String FORK_DEVELOPER = "@四十六", FORK_URL = "https://github.com/suyunkai/CatfishBattery";
    /** The fork developer's Alipay payment code (the payload of their Alipay QR); empty hides it. */
    static final String FORK_ALIPAY_URL = "https://qr.alipay.com/2m616981ff0p8qhlnphly9c";

    private LinearLayout about() {
        LinearLayout row = ui.row();
        row.setGravity(Gravity.TOP);
        LinearLayout info = ui.column();
        info.addView(h3("Catfish Battery", "Battery, charging and health for Geely EVs (Galaxy E5, EX5) and the Lynk & Co 08 EM-P. Read-only: it never writes to the car."));
        fact(info, "Vehicle", VehicleProfile.model().title() + " (" + android.os.Build.MODEL + " · " + android.os.Build.PRODUCT + ")", false);
        fact(info, "Version", BuildConfig.VERSION_NAME + " (" + I18n.t("build") + " " + BuildConfig.VERSION_CODE + ")", false);
        fact(info, "Built", UiFormat.dateTime(BuildConfig.BUILD_TIME, TimeZone.getDefault()), false);
        fact(info, "Commit", BuildConfig.GIT_COMMIT, true);
        fact(info, "Signer", signer(), true);
        fact(info, "Source", "github.com/Antony-12s/CatfishBattery", true);
        fact(info, "License", "Apache-2.0 · © 2026 Antony-12s", false);
        fact(info, "Fork developer", FORK_DEVELOPER, false);
        fact(info, "Fork", FORK_URL.replaceFirst("^https?://", ""), true);
        row.addView(info, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        if (!KOFI_URL.isEmpty() || !FORK_ALIPAY_URL.isEmpty()) {
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.leftMargin = ui.dp(28);
            row.addView(support(), lp);
        }
        if (ui.compact) ResponsiveUi.stack(row, ui.dp(20));
        return row;
    }

    private void fact(LinearLayout into, String label, String value, boolean mono) {
        if (into.getChildCount() > 1) into.addView(ui.divider(false));
        LinearLayout row = ui.row();
        row.setPadding(0, ui.dp(16), 0, ui.dp(16));
        TextView k = ui.text(22, ui.muted, 500);
        ChargingUi.set(k, label);
        row.addView(k, new LinearLayout.LayoutParams(ui.dp(190), ViewGroup.LayoutParams.WRAP_CONTENT));
        TextView v = ui.text(mono ? 22 : 24, ui.text, 500);
        if (mono) v.setTypeface(android.graphics.Typeface.MONOSPACE);
        ChargingUi.set(v, value);
        row.addView(v, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        into.addView(row, ChargingUi.fillWidth());
    }

    /** The first 8 and last 4 hex digits of the APK signer's SHA-256, as in the release notes. */
    private String signer() {
        try {
            android.content.pm.PackageInfo p = getContext().getPackageManager().getPackageInfo(getContext().getPackageName(),
                    android.content.pm.PackageManager.GET_SIGNING_CERTIFICATES);
            byte[] d = java.security.MessageDigest.getInstance("SHA-256")
                    .digest(p.signingInfo.getApkContentsSigners()[0].toByteArray());
            String hex = String.format("%064x", new java.math.BigInteger(1, d));
            return hex.substring(0, 8) + "…" + hex.substring(60);
        } catch (Exception e) {
            return UiFormat.MISSING;
        }
    }

    /** Support card: original author's Ko-fi, fork developer's Alipay, and Bobo's WeChat reward code side by side. */
    private View support() {
        LinearLayout c = ui.column();
        c.setGravity(Gravity.CENTER_HORIZONTAL);
        c.setPadding(ui.dp(24), ui.dp(24), ui.dp(24), ui.dp(24));
        c.setBackground(ui.box(ui.night ? 0x1A4CC9F0 : 0x0F2368C5, ui.night ? 0x594CC9F0 : ui.panelEdge, 22));
        TextView t = ui.text(26, ui.text, 700);
        ChargingUi.set(t, "Buy me a coffee");
        c.addView(t);
        TextView s = ui.text(20, ui.muted, 400);
        s.setGravity(Gravity.CENTER);
        s.setPadding(0, ui.dp(8), 0, ui.dp(16));
        ChargingUi.set(s, "Scan with your phone to support the app.");
        c.addView(s);
        LinearLayout codes = ui.row();
        codes.setGravity(Gravity.TOP);
        if (!KOFI_URL.isEmpty()) codes.addView(qrCode("Original author · Ko-fi", KOFI_URL, "Ko-fi QR code",
                KOFI_URL.replaceFirst("^https?://", "")));
        if (!FORK_ALIPAY_URL.isEmpty()) {
            addQr(codes, qrCode("Fork developer · Alipay", FORK_ALIPAY_URL, "Alipay QR code", FORK_DEVELOPER));
        }
        addQr(codes, qrImage("波波", R.drawable.qr_bobo_wechat, "Bobo WeChat reward code", "波波"));
        c.addView(codes);
        return c;
    }

    private void addQr(LinearLayout codes, View code) {
        if (codes.getChildCount() > 0) {
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.leftMargin = ui.dp(22);
            codes.addView(code, lp);
        } else {
            codes.addView(code);
        }
    }

    private View qrCode(String title, String url, String description, String caption) {
        android.widget.ImageView qr = new android.widget.ImageView(getContext());
        qr.setImageBitmap(qr(url, 400));
        return qrCard(title, qr, description, caption, 14);
    }

    private View qrImage(String title, int drawableRes, String description, String caption) {
        android.widget.ImageView qr = new android.widget.ImageView(getContext());
        qr.setImageResource(drawableRes);
        qr.setScaleType(android.widget.ImageView.ScaleType.FIT_CENTER);
        return qrCard(title, qr, description, caption, 8);
    }

    private View qrCard(String title, android.widget.ImageView qr, String description, String caption, int padDp) {
        LinearLayout c = ui.column();
        c.setGravity(Gravity.CENTER_HORIZONTAL);
        TextView t = ui.text(20, ui.text, 600);
        t.setPadding(0, 0, 0, ui.dp(10));
        ChargingUi.set(t, title);
        c.addView(t);
        qr.setBackground(ui.box(0xFFFFFFFF, 0, 16));
        qr.setPadding(ui.dp(padDp), ui.dp(padDp), ui.dp(padDp), ui.dp(padDp));
        qr.setContentDescription(I18n.t(description));
        c.addView(qr, new LinearLayout.LayoutParams(ui.dp(210), ui.dp(210)));
        TextView u = ui.text(20, ui.accent, 600);
        u.setPadding(0, ui.dp(12), 0, 0);
        ChargingUi.set(u, caption);
        c.addView(u);
        return c;
    }

    private static android.graphics.Bitmap qr(String text, int size) {
        try {
            com.google.zxing.common.BitMatrix m = new com.google.zxing.qrcode.QRCodeWriter().encode(text,
                    com.google.zxing.BarcodeFormat.QR_CODE, size, size, Map.of(com.google.zxing.EncodeHintType.MARGIN, 0));
            int[] px = new int[size * size];
            for (int y = 0; y < size; y++) for (int x = 0; x < size; x++) px[y * size + x] = m.get(x, y) ? 0xFF000000 : 0xFFFFFFFF;
            return android.graphics.Bitmap.createBitmap(px, size, size, android.graphics.Bitmap.Config.ARGB_8888);
        } catch (com.google.zxing.WriterException e) {
            return null;
        }
    }

    /** Called when the page becomes visible and then periodically; loads once, then keeps the edits. */
    void refresh() {
        if (form == null) load();
    }

    /** Becoming visible reloads only when nothing is being edited, so unsaved edits stay. */
    void setVisibleNow(boolean visible) {
        visibleNow = visible;
        if (visible && !dirty && !saving) load();
        if (visible) {
            buildVehicle();
            refreshConnection();
        }
        if (!visible) clearFocus();
        updateConnectionPolling();
    }

    @Override protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        EvccApiChannel.addListener(evccListener);
        updateConnectionPolling();
    }

    @Override protected void onDetachedFromWindow() {
        EvccApiChannel.removeListener(evccListener);
        removeCallbacks(connectionTick);
        if (odometerDialog != null && odometerDialog.isShowing()) odometerDialog.dismiss();
        odometerDialog = null;
        super.onDetachedFromWindow();
    }

    private void updateConnectionPolling() {
        removeCallbacks(connectionTick);
        if (visibleNow && currentSection == S_CONNECTION) {
            refreshConnection();
            postDelayed(connectionTick, CONNECTION_POLL_MS);
        }
    }

    private void tickConnection() {
        if (!visibleNow || currentSection != S_CONNECTION) return;
        refreshConnection();
        postDelayed(connectionTick, CONNECTION_POLL_MS);
    }

    private void load() {
        if (loading) return;
        loading = true;
        ChargingUi.background(() -> {
            String json;
            try { json = BatteryDataHub.settingsJson(); }
            catch (RuntimeException e) { Log.e(TAG, "Battery settings unavailable", e); json = null; }
            JSONObject poll;
            try { poll = new JSONObject(BatteryDataHub.dataJson()); }
            catch (JSONException | RuntimeException e) { poll = null; }
            ChargerPrices list = prices != null ? prices : ChargerPrices.load(getContext().getApplicationContext());
            final String j = json;
            final JSONObject p = poll;
            post(() -> {
                loading = false;
                live = p;
                if (prices == null) prices = list;
                fetchPrices();
                if (form != null) buildRegion();
                if (dirty || saving) return; // the driver started editing meanwhile
                if (!apply(j)) { if (form == null) setState("Settings unavailable", ui.danger); return; }
                idle();
            });
        });
    }

    /** Takes a settingsJson() / saveSettings() reply into the form; false when it does not parse. */
    private boolean apply(String json) {
        if (json == null) return false;
        try {
            JSONObject d = new JSONObject(json);
            JSONObject s = d.optJSONObject("settings");
            if (s == null) return false;
            saved = new JSONObject(s.toString()).put("_saved", d.optBoolean("saved"));
            nextReset = d.isNull("nextReset") ? null : d.optLong("nextReset");
            form = SettingsForm.from(s);
        } catch (JSONException e) {
            return false;
        }
        dirty = false;
        build();
        return true;
    }

    private void save() {
        if (form == null || saving) return;
        clearFocus();
        saving = true;
        saveEnabled(false);
        final String json = form.toJson().toString();
        ChargingUi.background(() -> {
            String reply;
            try { reply = BatteryDataHub.saveSettings(json); }
            catch (RuntimeException e) { Log.e(TAG, "Battery settings not saved", e); reply = null; }
            final String r = reply;
            post(() -> {
                saving = false;
                if (r != null && apply(r)) {
                    idle();
                    Toast.makeText(getContext(), I18n.t("Settings saved"), Toast.LENGTH_SHORT).show();
                } else {
                    setState("Not saved, try again", ui.danger);
                    saveEnabled(true);
                }
            });
        });
    }

    private void changed() {
        dirty = true;
        setState("●  Unsaved changes", ui.warn);
        saveEnabled(!saving);
        showIssues();
        buildPrices(); // the DC loss feeds the cost to 80 %
        summaries();
    }

    private void setState(String text, int color) {
        ChargingUi.set(state, text);
        state.setTextColor(color);
    }

    // ---- building the form ----

    private void build() {
        binding = true;
        errors.clear();
        unitLabels.clear();
        defaultButtons.clear();
        chargersBox.removeAllViews();
        for (SettingsForm.Charger c : form.chargers) addRow(c);
        buildPrefs();
        buildRegion();
        binding = false;
        markDefaults();
        showIssues();
        summaries();
    }

    private void addRow(SettingsForm.Charger c) {
        LinearLayout box = ui.column();
        if (chargersBox.getChildCount() > 0) chargersBox.addView(ui.divider(false));
        box.setPadding(0, ui.dp(20), 0, ui.dp(20));
        LinearLayout row = ui.row();
        row.setGravity(Gravity.TOP);
        int gap = ui.dp(18);

        LinearLayout main = ui.column();
        EditText name = input(c.name, "Name", false);
        name.setFilters(new InputFilter[] { new InputFilter.LengthFilter(40) });
        name.setContentDescription(I18n.t("Charger name"));
        name.addTextChangedListener(watch(s -> { c.name = s; changed(); }));
        main.addView(name, ChargingUi.fillWidth());
        main.addView(error("charger." + c.id + ".name"));
        LinearLayout defs = ui.row();
        TextView acDef = defButton("AC default", v -> { form.ac = c.id; markDefaults(); changed(); });
        TextView dcDef = defButton("DC default", v -> { form.dc = c.id; markDefaults(); changed(); });
        defs.addView(acDef, new LinearLayout.LayoutParams(0, ui.dp(76), 1f));
        defs.addView(ui.space(10, 1));
        defs.addView(dcDef, new LinearLayout.LayoutParams(0, ui.dp(76), 1f));
        defaultButtons.add(new View[] { acDef, dcDef });
        acDef.setTag(c.id);
        LinearLayout.LayoutParams defsLp = ChargingUi.fillWidth();
        defsLp.topMargin = ui.dp(10);
        main.addView(defs, defsLp);
        row.addView(main, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.2f));

        TextView tou = ui.text(21, ui.muted, 700);
        tou.setGravity(Gravity.CENTER);
        tou.setClickable(true);
        tou.setFocusable(true);
        LinearLayout.LayoutParams touLp = new LinearLayout.LayoutParams(ui.dp(152), ui.dp(76));
        touLp.leftMargin = gap;
        row.addView(tou, touLp);

        LinearLayout single = priceField(c, "price", "Price", "Price per kWh", null);
        LinearLayout off = priceField(c, "offPeak", "0", "Off-peak price per kWh", "off-peak");
        LinearLayout peak = priceField(c, "peak", "0", "On-peak price per kWh", "on-peak");
        row.addView(single, cell(2f, gap));
        row.addView(off, cell(1f, gap));
        row.addView(peak, cell(1f, gap));
        LinearLayout hours = offPeakHours(c);
        Runnable touShown = () -> {
            ChargingUi.set(tou, (c.tou ? "☑" : "☐") + "  " + I18n.t("TOU"));
            tou.setTextColor(c.tou ? ui.accent2 : ui.muted);
            tou.setBackground(ui.box(c.tou ? (ui.night ? 0x244CC9F0 : 0x1A2368C5) : 0, c.tou ? ui.accent : ui.night ? 0x2E4CC9F0 : ui.panelEdge, 14));
            single.setVisibility(c.tou ? GONE : VISIBLE);
            off.setVisibility(c.tou ? VISIBLE : GONE);
            peak.setVisibility(c.tou ? VISIBLE : GONE);
            hours.setVisibility(c.tou ? VISIBLE : GONE);
        };
        touShown.run();
        tou.setOnClickListener(v -> { c.tou = !c.tou; touShown.run(); changed(); });

        Button del = ui.button("✕", 26, false);
        del.setPadding(0, 0, 0, 0);
        del.setContentDescription(I18n.t("Remove charger"));
        del.setOnClickListener(v -> {
            if (!form.remove(c.id)) {
                Toast.makeText(getContext(), I18n.t("Keep at least one charger"), Toast.LENGTH_SHORT).show();
                return;
            }
            binding = true;
            chargersBox.removeAllViews();
            errors.keySet().removeIf(k -> k.startsWith("charger."));
            unitLabels.keySet().removeIf(k -> k.startsWith("charger."));
            defaultButtons.clear();
            for (SettingsForm.Charger x : form.chargers) addRow(x);
            binding = false;
            markDefaults();
            changed();
        });
        LinearLayout.LayoutParams delLp = new LinearLayout.LayoutParams(ui.dp(76), ui.dp(76));
        delLp.leftMargin = gap;
        row.addView(del, delLp);
        if (ui.compact) ResponsiveUi.stack(row, ui.dp(12));
        box.addView(row, ChargingUi.fillWidth());
        box.addView(hours, ChargingUi.fillWidth());
        chargersBox.addView(box, ChargingUi.fillWidth());
    }

    /**
     * A TOU charger's off-peak hours (owner, 2026-12-01: every charge was priced by the Thai rule): from / to in whole
     * hours, across midnight when from is later, and weekends off-peak all day. Unset hours show the region's default.
     */
    private LinearLayout offPeakHours(SettingsForm.Charger c) {
        int[] def = BatterySettings.offPeakDefault(form.currency);
        if (c.offStart < 0) { c.offStart = def[0]; c.offEnd = def[1]; c.weekendOff = def[2] == 1; }
        LinearLayout hours = ui.row();
        hours.setPadding(0, ui.dp(12), 0, 0);
        TextView label = ui.text(21, ui.muted, 600);
        ChargingUi.set(label, "Off-peak hours");
        hours.addView(label, gapRight(ChargingUi.wrap(), 16));
        String[] names = new String[24];
        for (int h = 0; h < 24; h++) names[h] = String.format(java.util.Locale.ROOT, "%02d:00", h);
        hours.addView(spinner(names, c.offStart, i -> { c.offStart = i; changed(); }));
        TextView dash = ui.text(24, ui.muted, 500);
        dash.setText("\u2013");
        dash.setPadding(ui.dp(12), 0, ui.dp(12), 0);
        hours.addView(dash);
        hours.addView(spinner(names, c.offEnd, i -> { c.offEnd = i; changed(); }));
        TextView weekends = ui.text(21, ui.muted, 700);
        weekends.setGravity(Gravity.CENTER);
        weekends.setPadding(ui.dp(18), 0, ui.dp(18), 0);
        weekends.setClickable(true);
        weekends.setFocusable(true);
        Runnable shown = () -> {
            ChargingUi.set(weekends, (c.weekendOff ? "☑" : "☐") + "  " + I18n.t("Weekends off-peak"));
            weekends.setTextColor(c.weekendOff ? ui.accent2 : ui.muted);
            weekends.setBackground(ui.box(c.weekendOff ? (ui.night ? 0x244CC9F0 : 0x1A2368C5) : 0,
                    c.weekendOff ? ui.accent : ui.night ? 0x2E4CC9F0 : ui.panelEdge, 14));
        };
        shown.run();
        weekends.setOnClickListener(v -> { c.weekendOff = !c.weekendOff; shown.run(); changed(); });
        LinearLayout.LayoutParams wl = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ui.dp(76));
        wl.leftMargin = ui.dp(18);
        hours.addView(weekends, wl);
        if (ui.compact) ResponsiveUi.stack(hours, ui.dp(8));
        return hours;
    }

    private LinearLayout.LayoutParams gapRight(LinearLayout.LayoutParams lp, int dp) {
        lp.rightMargin = ui.dp(dp);
        return lp;
    }

    /** A price box with the currency unit inside on the right and an optional caption above. */
    private LinearLayout priceField(SettingsForm.Charger c, String key, String placeholder, String label, String caption) {
        LinearLayout col = ui.column();
        if (caption != null) {
            TextView cap = ui.oneLine(ui.text(19, ui.muted, 500));
            ChargingUi.set(cap, caption);
            cap.setPadding(ui.dp(4), 0, 0, ui.dp(4));
            col.addView(cap);
        }
        String value = "price".equals(key) ? c.price : "offPeak".equals(key) ? c.offPeak : c.peak;
        FrameLayout field = new FrameLayout(getContext());
        EditText e = input(value, placeholder, true);
        e.setContentDescription(label);
        e.setPadding(ui.dp(18), 0, ui.dp(110), 0);
        e.addTextChangedListener(watch(s -> {
            if ("price".equals(key)) c.price = s; else if ("offPeak".equals(key)) c.offPeak = s; else c.peak = s;
            changed();
        }));
        field.addView(e, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ui.dp(76)));
        TextView unit = ui.text(18, ui.muted, 500);
        unit.setPadding(0, 0, ui.dp(16), 0);
        ChargingUi.set(unit, unitText());
        unitLabels.put("charger." + c.id + "." + key, unit);
        field.addView(unit, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.END | Gravity.CENTER_VERTICAL));
        col.addView(field, ChargingUi.fillWidth());
        col.addView(error("charger." + c.id + "." + key));
        return col;
    }

    // ---- Vehicle & language: applied at once, not with Save (they are app settings, not charge settings) ----

    /** Model and pack (auto-detected, or pinned by the driver) and the app language. */
    private void buildVehicle() {
        vehicle.removeAllViews();
        vehicle.addView(h3("Vehicle & language", "The car is detected automatically; pick it only when the detection is wrong. The battery pack is read live from the BMS."));

        VehicleProfile.Model[] models = VehicleProfile.Model.values();
        String[] modelLabels = new String[models.length + 1];
        modelLabels[0] = I18n.t("Automatic") + " · " + VehicleProfile.detectedModel().title();
        int modelAt = 0;
        for (int i = 0; i < models.length; i++) {
            modelLabels[i + 1] = models[i].title();
            if (VehicleProfile.modelManual() && VehicleProfile.model() == models[i]) modelAt = i + 1;
        }
        prow(vehicle, "Vehicle model", "Choose your model if automatic detection is incorrect.", spinner(modelLabels, modelAt, i -> {
            String chosen = i == 0 ? VehicleProfile.AUTO : models[i - 1].name();
            if (BatteryDataHub.selectVehicle(getContext(), chosen) && getContext() instanceof BatteryActivity activity) {
                activity.recreate();
                return;
            }
            vehicleChanged();
        }));

        // the pack is read from the BMS, not chosen: cells (cell struct), Ah (HvBattCap), energy = cells x Ah x 3.2 V
        String summary = VehicleProfile.packSummary();
        if (!VehicleProfile.bmsDetailNotReported() || VehicleProfile.reportsPackCapacity() || !summary.isEmpty()) {
            prow(vehicle, "Battery pack", VehicleProfile.reportsPackCapacity() ? "Available pack measurements from the vehicle"
                    : "Reported by the BMS; nominal energy = cells × Ah × nominal cell voltage (3.2 V LFP, 3.65 V NMC)",
                    readOnly(summary.isEmpty() ? I18n.t("waiting for the BMS") : summary));
        }
        // the BMS's own usable window (CAN 0x286 + 0x298) and SOH (0x293): ageing, reserve and temperature included
        PackEnergy.Reading bms = PackEnergy.latest();
        int usable = VehicleProfile.usableWh();
        if (VehicleProfile.bmsDetailNotReported()) {
            // no BMS window on this car: the drives' energy per SOC point x 100 once measured, else no row at all
            if (VehicleProfile.whPerSocMeasured())
                prow(vehicle, "Usable energy", "Energy per 1 % SOC measured on drives × 100 (an estimate)",
                        readOnly("≈ " + UiFormat.fixed(VehicleProfile.whPerSocFlow() / 10, 1, " kWh")));
        } else {
            String usableText = usable <= 0 ? UiFormat.MISSING : UiFormat.fixed(usable / 1000d, 1, " kWh")
                    + (bms != null && Double.isFinite(bms.sohPct) ? " · SOH " + UiFormat.fixed(bms.sohPct, 1, " %") : "");
            prow(vehicle, "Usable energy", "From the BMS: energy left + room to full, ageing and temperature included",
                    readOnly(usableText));
        }
        // the car has no signal for it: shown only once the estimate rests on enough SOC
        int rated = VehicleProfile.ratedRangeKm();
        if (rated > 0) prow(vehicle, "Rated range", "Estimated from the car's rated remaining range across SOC", readOnly("≈ " + rated + " km"));

        String[] languages = { "中文", "English" };
        prow(vehicle, "Language", "中文 / English", spinner(languages, I18n.zh() ? 0 : 1, i -> {
            I18n.save(getContext(), i == 0 ? I18n.ZH : I18n.EN);
            if (getContext() instanceof BatteryActivity) ((BatteryActivity) getContext()).languageChanged();
        }));
        vehicleSummary();
    }

    private TextView readOnly(String value) {
        TextView v = ui.text(24, ui.text, 600);
        v.setGravity(Gravity.END);
        ChargingUi.set(v, value);
        return v;
    }

    private void vehicleChanged() {
        vehicleSummary();
        post(this::buildVehicle); // the Automatic rows show the new detection
    }

    private void vehicleSummary() {
        ChargingUi.set(summaries[S_VEHICLE], VehicleProfile.title() + " · " + (I18n.zh() ? "中文" : "English"));
    }

    // ---- Data connection: built-in channels vs EVCC Open API (with per-property fallback), applied at once ----

    private void buildConnection() {
        connection.removeAllViews();
        connection.addView(h3("Data connection", VehicleProfile.usesEvccOnlySignals()
                ? "This vehicle uses EVCC Open API. Built-in channels are not available for this profile."

                : VehicleProfile.supportsCanOdometerOverride()
                ? "EVCC can fall back to supported built-in signals. Odometer prefers EVCC CAN (0.1 km) and falls back to VHAL."
                : "Choose built-in vehicle channels or EVCC Open API. In EVCC mode, any property EVCC cannot provide falls back to the built-in channels automatically."));
        String[] modeLabels = { VehicleProfile.usesEvccOnlySignals() ? "EVCC Open API" : "EVCC Open API (auto fallback)", "Built-in channels" };
        connectionBinding = true;
        connectionModeSpinner = spinner(modeLabels, EvccApiChannel.useEvcc() ? 0 : 1, i -> {
            if (connectionBinding) return;
            EvccApiChannel.setMode(getContext(), i == 0 ? EvccApiChannel.Mode.EVCC : EvccApiChannel.Mode.NATIVE);
            refreshConnection();
        });
        connectionBinding = false;
        prow(connection, "Connection mode", "Applies at once; read-only in both modes", connectionModeSpinner);
        if (VehicleProfile.supportsCanOdometerOverride()) {
            String override = EvccApiChannel.odometerOverride();
            Button configure = ui.button(override.isEmpty() ? "Automatic" : override + " · " + EvccApiChannel.odometerUnit(), 22, false);
            configure.setSingleLine();
            configure.setEllipsize(android.text.TextUtils.TruncateAt.END);
            configure.setOnClickListener(view -> configureCanOdometer());
            prow(connection, "CAN odometer", "Prefers EVCC CAN for 0.1 km total mileage, falling back to VHAL. Select a signal if automatic detection finds none.", configure);
        }
        LinearLayout.LayoutParams boxLp = ChargingUi.fillWidth();
        boxLp.topMargin = ui.dp(18);
        if (connectionStatusBox.getParent() != null) ((ViewGroup) connectionStatusBox.getParent()).removeView(connectionStatusBox);
        connection.addView(connectionStatusBox, boxLp);
        refreshConnection();
    }

    private android.app.Dialog odometerDialog;

    private void configureCanOdometer() {
        LinearLayout form = ui.column();
        EditText selector = input(EvccApiChannel.odometerOverride(), I18n.t("Exact signal name or ID"), false);
        selector.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        selector.setContentDescription(I18n.t("Exact signal name or ID"));
        form.addView(selector, ChargingUi.fillWidth());
        TextView err = ui.text(19, ui.danger, 600);
        err.setPadding(ui.dp(4), ui.dp(10), 0, ui.dp(6));
        err.setVisibility(GONE);
        form.addView(err, ChargingUi.fillWidth());
        selector.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) { }
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) { }
            @Override public void afterTextChanged(Editable s) { err.setVisibility(GONE); }
        });
        String[] units = {"km", "m"};
        Spinner unit = spinner(units, "m".equals(EvccApiChannel.odometerUnit()) ? 1 : 0, index -> { });
        prow(form, "Signal unit", "Unit of the decoded CAN value", unit);
        if (odometerDialog != null && odometerDialog.isShowing()) odometerDialog.dismiss();
        odometerDialog = BatteryDialog.showCanOdometer(getContext(), form, () -> {
            String value = selector.getText().toString().trim();
            if (!EvccApiChannel.setOdometerOverride(getContext(), value, units[unit.getSelectedItemPosition()])) {
                ChargingUi.set(err, "Enter an exact CAN signal name or a valid numeric ID.");
                err.setVisibility(VISIBLE);
                return false;
            }
            buildConnection();
            return true;
        });
    }

    private void refreshConnection() {
        ChargingUi.set(summaries[S_CONNECTION], EvccApiChannel.summaryLine());
        if (connectionModeSpinner != null) {
            int want = EvccApiChannel.useEvcc() ? 0 : 1;
            if (connectionModeSpinner.getSelectedItemPosition() != want) {
                connectionBinding = true;
                connectionModeSpinner.setSelection(want, false);
                connectionBinding = false;
            }
        }
        ChargingUi.background(() -> {
            EvccApiChannel.StatusSnapshot snap = EvccApiChannel.statusSnapshot();
            post(() -> renderConnection(snap));
        });
    }

    private void renderConnection(EvccApiChannel.StatusSnapshot snap) {
        if (snap == null) return;
        ChargingUi.set(summaries[S_CONNECTION], EvccApiChannel.summaryLine());
        connectionStatusBox.removeAllViews();
        connectionStatusBox.addView(evccStatusCard(snap), ChargingUi.fillWidth());
        if (VehicleProfile.hasNativeGrpcStreams() || VehicleProfile.hasNativeCanStream() || VehicleProfile.hasNativeCarPropertyReadings()) {
            LinearLayout.LayoutParams nativeLp = ChargingUi.fillWidth();
            nativeLp.topMargin = ui.dp(16);
            connectionStatusBox.addView(nativeStatusCard(snap), nativeLp);
        }

        LinearLayout.LayoutParams propsLp = ChargingUi.fillWidth();
        propsLp.topMargin = ui.dp(16);
        connectionStatusBox.addView(propertyStatusCard(snap), propsLp);
    }

    private View evccStatusCard(EvccApiChannel.StatusSnapshot snap) {
        LinearLayout card = ui.column();
        card.setBackground(ui.box(ui.night ? 0x0AFFFFFF : ui.surface, ui.panelEdge, 18));
        card.setPadding(ui.dp(22), ui.dp(18), ui.dp(22), ui.dp(18));

        LinearLayout head = ui.row();
        LinearLayout titleCol = ui.column();
        TextView title = ui.text(24, ui.text, 700);
        ChargingUi.set(title, "EVCC Open API status");
        titleCol.addView(title);
        TextView badge = ui.text(21, stateColor(snap.state), 700);
        badge.setPadding(0, ui.dp(6), 0, 0);
        ChargingUi.set(badge, "●  " + I18n.t(EvccApiChannel.stateLabel(snap.state)));
        titleCol.addView(badge);
        head.addView(titleCol, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        if (snap.mode == EvccApiChannel.Mode.EVCC) {
            Button auth = ui.button("Authorize in EVCC", 20, false);
            auth.setOnClickListener(v -> {
                if (!EvccApiChannel.openAuthorization(getContext())) {
                    Toast.makeText(getContext(), I18n.t("EVCC is not installed or does not support direct authorization"),
                            Toast.LENGTH_SHORT).show();
                }
            });
            head.addView(auth);
            Button retry = ui.button("Reconnect", 20, false);
            retry.setOnClickListener(v -> EvccApiChannel.reconnect());
            LinearLayout.LayoutParams retryLp = ChargingUi.wrap();
            retryLp.leftMargin = ui.dp(12);
            head.addView(retry, retryLp);
        }
        card.addView(head, ChargingUi.fillWidth());

        if (snap.mode == EvccApiChannel.Mode.NATIVE) {
            addConnNote(card, I18n.t(VehicleProfile.usesEvccOnlySignals()
                    ? "Built-in channels are unavailable for this vehicle. Select EVCC Open API to receive data."
                    : "Currently using built-in channels; EVCC Open API stays disconnected to save resources."), ui.muted);
            return card;
        }

        if (snap.state == EvccApiChannel.State.CONNECTED && snap.apiInfo != null) {
            StringBuilder meta = new StringBuilder();
            meta.append("EvccApi ").append(snap.apiInfo.apiMajor).append('.').append(snap.apiInfo.apiMinor);
            if (!snap.apiInfo.serviceVersionName.isEmpty()) meta.append(" · EVCC ").append(snap.apiInfo.serviceVersionName);
            if (snap.sessionInfo != null && !snap.sessionInfo.preset.isEmpty()) {
                meta.append(" · ").append(I18n.t("Preset")).append(' ').append(snap.sessionInfo.preset);
            }
            if (snap.acceptedSubscriptions > 0) {
                meta.append(" · ").append(I18n.f("Subscribed %d", snap.acceptedSubscriptions));
            }
            addConnNote(card, meta.toString(), ui.muted);
            if (snap.readPollFallback) {
                addConnNote(card, I18n.t("Property listen permission is not granted; polling every 10 s instead of push updates."), ui.warn);
            }
            if (!snap.evccSources.isEmpty()) {
                List<EvccApiProtocol.SourceState> active = new ArrayList<>();
                int offCount = 0;
                for (EvccApiProtocol.SourceState ss : snap.evccSources) {
                    if (EvccApiProtocol.Status.UNAVAILABLE.equals(ss.state)) offCount++;
                    else active.add(ss);
                }
                StringBuilder src = new StringBuilder(I18n.t("EVCC property sources")).append(I18n.zh() ? "：" : ": ");
                if (active.isEmpty()) {
                    src.append(I18n.t("none active"));
                } else {
                    for (int i = 0; i < active.size(); i++) {
                        EvccApiProtocol.SourceState ss = active.get(i);
                        if (i > 0) src.append(" · ");
                        src.append(ss.source).append(' ').append(I18n.t(evccSourceStateWord(ss.state)));
                    }
                }
                if (offCount > 0) {
                    src.append(I18n.zh() ? "（" : " (")
                            .append(I18n.f("%d off", offCount))
                            .append(I18n.zh() ? "）" : ")");
                }
                addConnNote(card, src.toString(), ui.muted);
            }
        } else if (snap.state == EvccApiChannel.State.UNAUTHORIZED || snap.state == EvccApiChannel.State.SERVICE_DISABLED
                || snap.state == EvccApiChannel.State.MISSING_PERMISSION) {
            addConnNote(card, I18n.t(VehicleProfile.usesEvccOnlySignals()
                    ? "Authorize Read-only access in EVCC, then return here to receive data."
                    : "Tap Authorize in EVCC, enable Read-only (or Standard) permission and save, then return here. Falling back to built-in channels meanwhile."), ui.warn);
        } else if (snap.state == EvccApiChannel.State.NOT_INSTALLED) {
            addConnNote(card, I18n.t(VehicleProfile.usesEvccOnlySignals()
                    ? "EVCC is required to read this vehicle. Install EVCC and authorize Read-only access."
                    : "EVCC is not installed on this device. Automatically using built-in channels."), ui.warn);
        } else if (!snap.detail.isEmpty()) {
            addConnNote(card, snap.detail, ui.muted);
        }
        return card;
    }

    private View nativeStatusCard(EvccApiChannel.StatusSnapshot snap) {
        LinearLayout card = ui.column();
        card.setBackground(ui.box(ui.night ? 0x0AFFFFFF : ui.surface, ui.panelEdge, 18));
        card.setPadding(ui.dp(22), ui.dp(16), ui.dp(22), ui.dp(16));

        TextView title = ui.text(22, ui.text, 700);
        ChargingUi.set(title, snap.mode == EvccApiChannel.Mode.EVCC ? "Built-in fallback channels" : "Built-in channels");
        card.addView(title);

        LinearLayout row = ui.row();
        row.setPadding(0, ui.dp(12), 0, 0);
        if (VehicleProfile.hasNativeCarPropertyReadings()) {
            int count = 0;
            for (EvccApiChannel.PropertyRow property : snap.properties) {
                if (property.sourceDetail.startsWith("CarPropertyManager")) count++;
            }
            String carStatus = count > 0 ? I18n.f("Readings · %d", count)
                    : snap.nativeVhalConnected ? I18n.t("Standby") : I18n.t("No reading yet");
            row.addView(channelChip("CarPropertyManager", carStatus, count > 0 ? ui.good : ui.muted), cell(1f, 0));
        }
        row.addView(channelChip("VHAL (40004)",
                snap.nativeVhalConnected ? I18n.f("Connected · %d", snap.nativeVhalCount) : I18n.t("Disconnected"),
                snap.nativeVhalConnected ? ui.good : ui.muted), cell(1f, VehicleProfile.hasNativeCarPropertyReadings() ? ui.dp(12) : 0));
        row.addView(channelChip("APVP (40005)",
                snap.nativeApvpConnected ? I18n.f("Connected · %d", snap.nativeApvpCount) : I18n.t("Disconnected"),
                snap.nativeApvpConnected ? ui.good : ui.muted), cell(1f, ui.dp(12)));
        if (VehicleProfile.hasNativeCanStream()) row.addView(channelChip("CAN (canspi)",
                snap.nativeCanFresh ? I18n.f("Live · %ds ago", (int) snap.nativeCanAgeS) : I18n.t(snap.nativeCanDetail),
                snap.nativeCanFresh ? ui.good : ui.muted), cell(1f, ui.dp(12)));
        card.addView(row, ChargingUi.fillWidth());
        return card;
    }

    private View channelChip(String name, String status, int color) {
        LinearLayout box = ui.column();
        box.setBackground(ui.box(ui.night ? 0x08FFFFFF : ui.panel, ui.panelEdge, 14));
        box.setPadding(ui.dp(14), ui.dp(12), ui.dp(14), ui.dp(12));
        TextView t = ui.oneLine(ui.text(19, ui.muted, 600));
        t.setText(name);
        box.addView(t);
        TextView s = ui.oneLine(ui.text(20, color, 700));
        s.setPadding(0, ui.dp(6), 0, 0);
        s.setText("● " + status);
        box.addView(s);
        return box;
    }

    private View propertyStatusCard(EvccApiChannel.StatusSnapshot snap) {
        LinearLayout card = ui.column();
        card.setBackground(ui.box(ui.night ? 0x0AFFFFFF : ui.surface, ui.panelEdge, 18));
        card.setPadding(ui.dp(22), ui.dp(18), ui.dp(22), ui.dp(14));

        LinearLayout head = ui.row();
        TextView title = ui.text(24, ui.text, 700);
        ChargingUi.set(title, "Property link status");
        head.addView(title, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        String counts = snap.mode == EvccApiChannel.Mode.EVCC
                ? I18n.f("EVCC %d · Fallback %d · Unavailable %d", snap.evccCount, snap.fallbackCount, snap.unavailableCount)
                : I18n.f("Built-in %d · Unavailable %d", snap.nativeCount, snap.unavailableCount);
        TextView stat = ui.text(20, ui.muted, 600);
        stat.setText(counts);
        head.addView(stat);
        card.addView(head, ChargingUi.fillWidth());

        // Table header
        LinearLayout th = ui.row();
        th.setPadding(0, ui.dp(14), 0, ui.dp(10));
        th.addView(propCell(I18n.t("Property"), 19, ui.muted, 600, Gravity.START), cell(1.2f, 0));
        th.addView(propCell(I18n.t("Channel"), 19, ui.muted, 600, Gravity.START), cell(1.0f, ui.dp(12)));
        th.addView(propCell(I18n.t("Source & value"), 19, ui.muted, 600, Gravity.END), cell(1.8f, ui.dp(12)));
        card.addView(th, ChargingUi.fillWidth());

        for (EvccApiChannel.PropertyRow pr : snap.properties) {
            card.addView(ui.divider(false));
            LinearLayout r = ui.row();
            r.setPadding(0, ui.dp(12), 0, ui.dp(12));
            r.addView(propCell(I18n.t(pr.label), 21, ui.text, 600, Gravity.START), cell(1.2f, 0));
            r.addView(propCell(pr.channelTag, 19, routeColor(pr.route), 700, Gravity.START), cell(1.0f, ui.dp(12)));

            LinearLayout right = ui.column();
            right.setGravity(Gravity.END);
            TextView val = ui.oneLine(ui.text(21, pr.route == EvccApiChannel.Route.UNAVAILABLE ? ui.muted : ui.text, 700));
            val.setGravity(Gravity.END);
            val.setText(pr.valueText);
            right.addView(val);
            TextView src = ui.oneLine(ui.text(17, ui.muted, 400));
            src.setGravity(Gravity.END);
            src.setPadding(0, ui.dp(2), 0, 0);
            src.setText(pr.sourceDetail);
            right.addView(src);
            r.addView(right, cell(1.8f, ui.dp(12)));
            card.addView(r, ChargingUi.fillWidth());
        }
        return card;
    }

    private TextView propCell(String text, float sp, int color, int weight, int gravity) {
        TextView t = ui.oneLine(ui.text(sp, color, weight));
        t.setGravity(gravity);
        t.setText(text);
        return t;
    }

    private void addConnNote(LinearLayout into, String text, int color) {
        TextView t = ui.text(19, color, 400);
        t.setPadding(0, ui.dp(10), 0, 0);
        t.setLineSpacing(ui.dp(4), 1f);
        t.setText(text);
        into.addView(t, ChargingUi.fillWidth());
    }

    private int stateColor(EvccApiChannel.State s) {
        switch (s) {
            case CONNECTED: return ui.good;
            case BINDING:
            case WAITING_TO_RETRY:
            case MISSING_PERMISSION: return ui.warn;
            case UNAUTHORIZED:
            case SERVICE_DISABLED:
            case NOT_INSTALLED:
            case INCOMPATIBLE: return ui.danger;
            default: return ui.muted;
        }
    }

    private int routeColor(EvccApiChannel.Route r) {
        switch (r) {
            case EVCC: return ui.good;
            case FALLBACK: return ui.warn;
            case NATIVE: return ui.accent;
            default: return ui.muted;
        }
    }

    private static String evccSourceStateWord(String s) {
        if (EvccApiProtocol.Status.AVAILABLE.equals(s)) return "Available";
        if (EvccApiProtocol.Status.PENDING.equals(s)) return "Pending";
        return "Off";
    }

    private void buildPrefs() {
        prefs.removeAllViews();
        prefs.addView(h3("Preferences", "Cost, budget and alerts."));
        totals.removeAllViews();
        totals.addView(h3("Totals & reset", "Used, charged and regen totals and their cost. Charge history and settings are never cleared."));


        LinearLayout pair = ui.row();
        pair.setGravity(Gravity.TOP);
        pair.addView(numberField("lossAc", form.lossAc, "% AC", "AC charging loss", s -> form.lossAc = s), half(0));
        pair.addView(numberField("lossDc", form.lossDc, "% DC", "DC charging loss", s -> form.lossDc = s), half(12));
        prow(prefs, "Charging loss", "what the pack does not keep; every cost grows by it", pair);
        prow(prefs, "Monthly budget", "History shows the month against it; 0 = none",
                numberField("budget", form.budget, null, "Monthly budget", s -> form.budget = s));

        String[] alerts = new String[SettingsForm.ALERT_STEPS.length];
        int alertAt = 0;
        for (int i = 0; i < alerts.length; i++) {
            int p = SettingsForm.ALERT_STEPS[i];
            alerts[i] = p == 0 ? "Off" : p + " %";
            if (p == form.alertSoc) alertAt = i;
        }
        prow(prefs, "Charge alert", "a message on screen once per charge",
                spinner(alerts, alertAt, i -> { form.alertSoc = SettingsForm.ALERT_STEPS[i]; changed(); }));
        prow(prefs, "Ask after each charge", "a form to type the amount paid and the kWh the charger showed",
                spinner(new String[] { "Off", "On" }, form.askAfterCharge ? 1 : 0, i -> { form.askAfterCharge = i == 1; changed(); }));

        Button reset = ui.button("Reset now", 22, false);
        reset.setOnClickListener(v -> resetNow(reset));
        prow(totals, "Reset now", "asks for a second tap", reset);
        Button current = ui.button("Export current data", 22, false);
        current.setOnClickListener(v -> Exports.current(getContext()));
        prow(totals, "Export current data", "every reading and how it is worked out, as a table (CSV)", current);
        Button history = ui.button("Export all history", 22, false);
        history.setOnClickListener(v -> Exports.history(getContext()));
        prow(totals, "Export all history", "every stored record in one file (JSON), to hand to an AI", history);

        // Off, Every month, Every 2 .. 12 months in one menu, then the day
        String[] intervals = new String[13];
        intervals[0] = I18n.t("Off");
        intervals[1] = I18n.t("Every month");
        for (int m = 2; m <= 12; m++) intervals[m] = I18n.f("Every %d months", m);
        int intervalAt = "off".equals(form.resetMode) ? 0 : "months".equals(form.resetMode) ? Math.max(2, Math.min(12, form.resetMonths)) : 1;
        LinearLayout auto = ui.row();
        auto.addView(spinner(intervals, intervalAt, i -> {
            form.resetMode = i == 0 ? "off" : i == 1 ? "monthly" : "months";
            if (i >= 2) form.resetMonths = i;
            resetShown();
            changed();
        }), half(0));
        String[] days = new String[31];
        for (int d = 1; d <= 31; d++) days[d - 1] = d == 31 ? I18n.t("Last day") : I18n.f("Day %d", d);
        daySpinner = spinner(days, form.resetDay - 1, i -> { form.resetDay = i + 1; resetShown(); changed(); });
        auto.addView(daySpinner, half(12));
        LinearLayout autoRow = prow(totals, "Auto reset", "", auto);
        nextResetLine = (TextView) ((LinearLayout) autoRow.getChildAt(0)).getChildAt(1);
        nextResetLine.setVisibility(VISIBLE);
        resetShown();
    }

    private void resetShown() {
        if (form == null || nextResetLine == null) return;
        daySpinner.setVisibility("off".equals(form.resetMode) ? GONE : VISIBLE);
        ChargingUi.set(nextResetLine, "off".equals(form.resetMode) ? "totals keep counting"
                : form.nextResetText(saved, nextReset, TimeZone.getDefault()));
        summaries();
    }

    /** Two taps: the first arms the button for 4 s, the second clears the totals (not history or settings). */
    private void resetNow(Button b) {
        if (b.getTag() == null) {
            b.setTag(Boolean.TRUE);
            ChargingUi.set(b, "Tap again to reset");
            b.postDelayed(() -> { b.setTag(null); ChargingUi.set(b, "Reset now"); }, 4000);
            return;
        }
        b.setTag(null);
        ChargingUi.set(b, "Reset now");
        ChargingUi.background(() -> {
            boolean ok = true;
            String json = null;
            try {
                BatteryDataHub.resetTotals();
                json = BatteryDataHub.settingsJson();
            } catch (RuntimeException e) { Log.e(TAG, "Totals reset failed", e); ok = false; }
            final boolean done = ok;
            final String j = json;
            post(() -> {
                Toast.makeText(getContext(), I18n.t(done ? "Totals reset" : "Reset failed, try again"), Toast.LENGTH_SHORT).show();
                if (done && j != null) {
                    try { nextReset = new JSONObject(j).isNull("nextReset") ? null : new JSONObject(j).optLong("nextReset"); }
                    catch (JSONException e) { nextReset = null; }
                    resetShown();
                }
            });
        });
    }

    private void addCharger() {
        if (form == null) return;
        SettingsForm.Charger c = form.addCharger(System.currentTimeMillis());
        binding = true;
        addRow(c);
        binding = false;
        markDefaults();
        changed();
        View name = firstEdit(chargersBox.getChildAt(chargersBox.getChildCount() - 1));
        if (name != null) name.requestFocus();
    }

    private static View firstEdit(View v) {
        if (v instanceof EditText) return v;
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) {
                View f = firstEdit(g.getChildAt(i));
                if (f != null) return f;
            }
        }
        return null;
    }

    /** The AC / DC default badges: filled on the default charger, outlined elsewhere. */
    private void markDefaults() {
        int edge = ui.night ? 0x2E4CC9F0 : ui.panelEdge;
        for (View[] pair : defaultButtons) {
            String id = (String) pair[0].getTag();
            boolean[] on = { id.equals(form.ac), id.equals(form.dc) };
            for (int i = 0; i < 2; i++) {
                TextView b = (TextView) pair[i];
                ui.pill(b, on[i], 14);
                ChargingUi.set(b, (on[i] ? "✓  " : "") + I18n.t(i == 0 ? "AC default" : "DC default"));
                if (!on[i]) b.setBackground(ui.box(0, edge, 14));
                b.setSelected(on[i]);
            }
        }
    }

    /** Currency changed: every unit label follows. */
    private void units() {
        for (Map.Entry<String, TextView> e : unitLabels.entrySet()) {
            ChargingUi.set(e.getValue(), "budget".equals(e.getKey()) ? currencySymbol() : unitText());
        }
    }

    private String unitText() { return currencySymbol() + "/kWh"; }

    private String currencySymbol() {
        String s = form == null ? null : ChargingCost.CURRENCY.get(form.currency);
        return s == null ? "฿" : s;
    }

    private void showIssues() {
        if (form == null) return;
        Map<String, String> issues = form.issues();
        for (Map.Entry<String, TextView> e : errors.entrySet()) {
            String msg = issues.get(e.getKey());
            ChargingUi.set(e.getValue(), msg == null ? "" : msg);
            e.getValue().setVisibility(msg == null ? GONE : VISIBLE);
        }
    }

    // ---- small views ----

    private ScrollView pane() {
        ScrollView s = new ScrollView(getContext());
        ui.panel(s);
        s.setPadding(ui.dp(26), ui.dp(26), ui.dp(26), ui.dp(26));
        s.setClipToPadding(true);
        s.setFillViewport(true);
        return s;
    }

    private View h3(String title, String small) {
        LinearLayout box = ui.column();
        box.setPadding(0, 0, 0, ui.dp(16));
        TextView t = ui.text(28, ui.text, 700);
        ChargingUi.set(t, title);
        box.addView(t);
        if (small != null) {
            TextView s = ui.text(20, ui.muted, 400);
            s.setPadding(0, ui.dp(6), 0, 0);
            ChargingUi.set(s, small);
            box.addView(s);
        }
        return box;
    }

    /** A preference row: bold label and helper on the left, the control on the right. */
    /** Every control in a row (box, menu, button, pair) takes this width, so their edges line up down the page. */
    private static final int CONTROL_W = 440;

    private LinearLayout prow(LinearLayout into, String label, String small, View control) {
        LinearLayout row = ui.row();
        row.setPadding(0, ui.dp(16), 0, ui.dp(16));
        LinearLayout text = ui.column();
        TextView b = ui.text(26, ui.text, 700);
        ChargingUi.set(b, label);
        text.addView(b);
        TextView s = ui.text(20, ui.muted, 400);
        s.setPadding(0, ui.dp(4), ui.dp(12), 0);
        s.setMaxWidth(ui.dp(400));
        ChargingUi.set(s, small == null ? "" : small);
        s.setVisibility(small == null ? GONE : VISIBLE);
        text.addView(s);
        row.addView(text, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        // a read-only value stays as wide as its text (right-aligned); everything else fills the control column
        boolean readOnly = control instanceof TextView && !(control instanceof Button) && !(control instanceof EditText);
        LinearLayout.LayoutParams lp = readOnly ? ChargingUi.wrap()
                : new LinearLayout.LayoutParams(ui.dp(CONTROL_W), ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.leftMargin = ui.dp(20);
        row.addView(control, lp);
        if (ui.compact) ResponsiveUi.stack(row, ui.dp(12));
        if (into.getChildCount() > 1) into.addView(ui.divider(false));
        into.addView(row, ChargingUi.fillWidth());
        return row;
    }

    /** A number box (losses, budget) with its unit inside, and its inline error below. */
    private View numberField(String key, String value, String suffix, String label, java.util.function.Consumer<String> set) {
        LinearLayout col = ui.column();
        FrameLayout field = new FrameLayout(getContext());
        EditText e = input(value, "0", true);
        e.setContentDescription(label);
        boolean budget = suffix == null;
        e.setPadding(ui.dp(budget ? 52 : 18), 0, ui.dp(budget ? 18 : 70), 0);
        e.addTextChangedListener(watch(s -> { set.accept(s); changed(); }));
        field.addView(e, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ui.dp(76)));
        TextView unit = ui.text(budget ? 24 : 18, ui.muted, 600);
        if (budget) {
            unit.setPadding(ui.dp(18), 0, 0, 0);
            unitLabels.put(key, unit);
            ChargingUi.set(unit, currencySymbol());
        } else {
            unit.setPadding(0, 0, ui.dp(14), 0);
            ChargingUi.set(unit, suffix);
        }
        field.addView(unit, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                (budget ? Gravity.START : Gravity.END) | Gravity.CENTER_VERTICAL));
        col.addView(field, ChargingUi.fillWidth());
        col.addView(error(key));
        return col;
    }

    /** Half of the control column; {@code left} dp from the item before it. */
    private LinearLayout.LayoutParams half(int left) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        lp.leftMargin = ui.dp(left);
        return lp;
    }

    private TextView error(String key) {
        TextView t = ui.text(19, ui.danger, 600);
        t.setPadding(ui.dp(4), ui.dp(6), 0, 0);
        t.setVisibility(GONE);
        errors.put(key, t);
        return t;
    }

    private EditText input(String value, String placeholder, boolean number) {
        EditText e = new EditText(getContext());
        e.setTextSize(TypedValue.COMPLEX_UNIT_SP, 26);
        e.setTextColor(ui.text);
        e.setHintTextColor(ui.muted2);
        e.setSingleLine(true);
        e.setHint(I18n.t(placeholder));
        e.setImeOptions(EditorInfo.IME_ACTION_DONE | EditorInfo.IME_FLAG_NO_EXTRACT_UI);
        // the car's number pad has no decimal point: any non-digit typed is taken as one (SettingsForm.priceText)
        e.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_WORDS);
        // like the WebView's inputmode=decimal: a number pad, but the text key listener keeps * # and spaces
        if (number) e.setRawInputType(InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_FLAG_DECIMAL);
        e.setPadding(ui.dp(18), 0, ui.dp(18), 0);
        e.setMinHeight(ui.dp(76));
        e.setBackground(ui.box(ui.night ? 0x08FFFFFF : ui.surface, ui.night ? 0x334CC9F0 : ui.panelEdge, 14));
        e.setText(value);
        if (number) e.setTag(Boolean.TRUE);
        return e;
    }

    /** A watcher that keeps number boxes as SettingsForm.priceText and reports user edits only. */
    private TextWatcher watch(java.util.function.Consumer<String> onEdit) {
        return new TextWatcher() {
            private boolean self;
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) { }
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) { }
            @Override public void afterTextChanged(Editable s) {
                if (self || binding) return;
                View focused = findFocus();
                if (focused instanceof EditText && focused.getTag() == Boolean.TRUE) {
                    String clean = SettingsForm.priceText(s.toString());
                    if (!clean.contentEquals(s)) {
                        self = true;
                        s.replace(0, s.length(), clean);
                        self = false;
                    }
                }
                onEdit.accept(s.toString());
            }
        };
    }

    private TextView defButton(String text, View.OnClickListener click) {
        TextView b = ui.text(19, ui.muted, 700);
        b.setGravity(Gravity.CENTER);
        b.setPadding(ui.dp(10), ui.dp(8), ui.dp(10), ui.dp(8));
        b.setClickable(true);
        b.setFocusable(true);
        ChargingUi.set(b, text);
        b.setOnClickListener(click);
        return b;
    }

    private Spinner spinner(String[] labels, int selected, IntConsumer onPick) {
        Spinner s = new Spinner(getContext(), Spinner.MODE_DROPDOWN);
        String[] shown = new String[labels.length];
        for (int i = 0; i < labels.length; i++) shown[i] = I18n.t(labels[i]);
        ArrayAdapter<String> a = new ArrayAdapter<String>(getContext(), android.R.layout.simple_spinner_item, shown) {
            @Override public View getView(int position, View convertView, ViewGroup parent) {
                return style((TextView) super.getView(position, convertView, parent), false);
            }
            @Override public View getDropDownView(int position, View convertView, ViewGroup parent) {
                return style((TextView) super.getDropDownView(position, convertView, parent), true);
            }
        };
        a.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        s.setAdapter(a);
        s.setSelection(Math.max(0, Math.min(labels.length - 1, selected)), false);
        s.setMinimumWidth(ui.dp(210));
        s.setMinimumHeight(ui.dp(76));
        s.setBackground(ui.box(ui.night ? 0x08FFFFFF : ui.surface, ui.night ? 0x334CC9F0 : ui.panelEdge, 14));
        s.setPopupBackgroundDrawable(ui.box(ui.night ? ui.card : ui.surface, ui.cardEdge, 14));
        s.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            private int last = s.getSelectedItemPosition();
            @Override public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
                if (binding || position == last) return;
                last = position;
                onPick.accept(position);
            }
            @Override public void onNothingSelected(AdapterView<?> parent) { }
        });
        return s;
    }

    private TextView style(TextView t, boolean dropDown) {
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 26);
        t.setTextColor(ui.text);
        t.setMinHeight(ui.dp(76));
        t.setGravity(Gravity.CENTER_VERTICAL);
        t.setPadding(ui.dp(18), 0, ui.dp(dropDown ? 18 : 30), 0);
        return t;
    }

    private static LinearLayout.LayoutParams cell(float weight, int gap) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, weight);
        lp.leftMargin = gap;
        return lp;
    }
}
