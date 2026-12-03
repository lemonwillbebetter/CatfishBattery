package com.catfish.battery;

import android.app.Instrumentation;
import android.app.Activity;
import android.content.Context;
import android.content.ComponentName;
import android.content.Intent;
import android.content.ServiceConnection;
import android.os.Bundle;
import android.os.IBinder;
import android.os.SystemClock;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import static com.catfish.battery.EvccApiProtocol.*;

/** Explicit, read-only audit using the installed app's existing EVCC grant. No UI or vehicle mutations. */
public final class BatteryApiAuditInstrumentation extends Instrumentation {
    private Bundle args;
    @Override public void onCreate(Bundle arguments) { args = arguments; start(); }
    @Override public void onStart() {
        Bundle result = new Bundle();
        Context ctx = getTargetContext();
        SessionProxy session = null;
        boolean bound = false;
        CountDownLatch connected = new CountDownLatch(1);
        IBinder[] binder = new IBinder[1];
        ServiceConnection connection = new ServiceConnection() {
            public void onServiceConnected(ComponentName name, IBinder service) { binder[0] = service; connected.countDown(); }
            public void onServiceDisconnected(ComponentName name) { }
            public void onNullBinding(ComponentName name) { connected.countDown(); }
        };
        try {
            if (args == null || !"true".equals(args.getString("readOnlyAudit")))
                throw new IllegalArgumentException("Explicit readOnlyAudit=true required");
            bound = ctx.bindService(new Intent(ACTION_BIND).setPackage(EVCC_PACKAGE), connection, Context.BIND_AUTO_CREATE);
            if (!bound || !connected.await(12, TimeUnit.SECONDS) || binder[0] == null)
                throw new IllegalStateException("EVCC bind unavailable");
            RootProxy root = new RootProxy(binder[0]);
            ApiInfo api = root.getApiInfo();
            if (api == null || api.apiMajor != 1) throw new IllegalStateException("Unsupported API");
            session = root.openSession(ctx.getPackageName(), new CallbackStub() {
                void onSessionClosed(OperationResult reason) { }
                void onPropertyEvent(PropertyRecord record, long seq, String type) { }
                void onSourceStateChanged(SourceState state, long seq) { }
                void onResyncRequired(long expected, long actual) { }
            });
            if (session == null) throw new IllegalStateException("Existing read grant required");
            SessionInfo info = session.getSessionInfo();
            if (!info.has(Permission.PROPERTY_READ) || !info.has(Permission.PROPERTY_DIRECTORY))
                throw new IllegalStateException("Read and directory grant required");
            JSONObject report = new JSONObject().put("model", android.os.Build.MODEL)
                    .put("time", System.currentTimeMillis()).put("api", api.apiMajor + "." + api.apiMinor);
            JSONArray states = new JSONArray();
            for (SourceState s : session.querySourceStates()) states.put(new JSONObject()
                    .put("source", s.source).put("state", s.state).put("generation", s.sourceGeneration));
            report.put("sources", states);
            LinkedHashMap<String, PropertySelector> selectors = new LinkedHashMap<>();
            JSONArray directory = new JSONArray();
            for (String source : new String[]{Source.CAPI, Source.VEHICLE_AIDL, Source.ADAPT_API}) {
                for (String query : new String[]{"batt", "cell", "charging_work", "bms"}) {
                    String next = "", snapshot = "";
                    for (int page = 0; page < 25; page++) {
                        DirectoryPage found = session.directory(source, query, next, snapshot);
                        if (found == null || !Status.OK.equals(found.status)) break;
                        for (PropertyRecord rec : found.items) {
                            PropertyDescriptor d = rec.descriptor;
                            if (d == null || !source.equals(d.source)) continue;
                            String key = d.source + ":" + d.canonicalId + "/" + d.areaId;
                            if (!selectors.containsKey(key)) {
                                selectors.put(key, new PropertySelector(d.canonicalId, "", source, d.areaId, null));
                                directory.put(record(rec));
                            }
                        }
                        next = found.next; snapshot = found.snapshot;
                        if (next.isEmpty()) break;
                    }
                }
            }
            report.put("directory", directory);
            JSONArray missing = new JSONArray();
            for (long id : new long[]{0x2140a552L, 0x2140a54dL, 0x2140a54fL,
                    0x2140a1dfL, 0x2140a1e0L, 0x2140a1e1L, 0x2140a1e2L})
                missing.put(record(session.readProperty(new PropertySelector(id, "", Source.CAPI, 0, null), true)));
            report.put("targetedMissing", missing);
            if (selectors.size() > 400) throw new IllegalStateException("Audit selector bound exceeded");
            List<PropertySelector> all = new ArrayList<>(selectors.values());
            // Audit the app's exact semantic bindings as well as the broad battery directory. These
            // name/area selectors include gear and connector, which need not match directory queries.
            List<PropertySelector> boschSelectors = new ArrayList<>();
            JSONArray boschBindings = new JSONArray();
            for (BoschBatterySignals.Signal signal : BoschBatterySignals.SIGNALS) {
                boschSelectors.add(new PropertySelector(null, signal.name, signal.source, signal.area, null));
                boschBindings.put(new JSONObject().put("source", signal.source).put("name", signal.name).put("area", signal.area));
            }
            if (boschSelectors.size() > 25) throw new IllegalStateException("Bosch audit selector bound exceeded");
            report.put("boschBindings", boschBindings).put("directoryCount", all.size())
                    .put("boschSelectorCount", boschSelectors.size());
            JSONArray samples = new JSONArray();
            for (int round = 0; round < 3; round++) {
                JSONArray values = new JSONArray();
                for (int start = 0; start < all.size(); start += 25)
                    for (PropertyRecord rec : session.readProperties(all.subList(start, Math.min(start + 25, all.size())), true))
                        values.put(record(rec));
                JSONArray boschValues = new JSONArray();
                for (PropertyRecord rec : session.readProperties(boschSelectors, true)) boschValues.put(record(rec));
                samples.put(new JSONObject().put("time", System.currentTimeMillis()).put("records", values)
                        .put("boschRecords", boschValues));
                if (round != 2) SystemClock.sleep(2000);
            }
            report.put("samples", samples);
            File file = new File(ctx.getExternalFilesDir(null), "battery-api-audit.json");
            try (FileOutputStream out = new FileOutputStream(file)) {
                out.write(report.toString(2).getBytes(StandardCharsets.UTF_8));
            }
            result.putString("path", file.getAbsolutePath());
            result.putString("result", "PASS " + selectors.size() + " directory + " + boschSelectors.size() + " Bosch read-only selectors");
        } catch (Throwable t) {
            result.putString("error", t.getClass().getSimpleName() + ": " + t.getMessage());
        } finally {
            if (session != null) try { session.close(); } catch (Exception ignored) { }
            if (bound) ctx.unbindService(connection);
        }
        finish(result.containsKey("error") ? Activity.RESULT_CANCELED : Activity.RESULT_OK, result);
    }

    private static JSONObject record(PropertyRecord rec) throws Exception {
        if (rec == null) return new JSONObject().put("status", "NULL");
        JSONObject out = new JSONObject().put("status", rec.status).put("message", rec.message)
                .put("resolvedSource", rec.resolvedSource);
        if (rec.requestedSelector != null) out.put("request", new JSONObject().put("id", rec.requestedSelector.id)
                .put("name", rec.requestedSelector.name).put("source", rec.requestedSelector.source).put("area", rec.requestedSelector.areaId));
        PropertyDescriptor d = rec.descriptor;
        if (d != null) out.put("descriptor", new JSONObject().put("id", d.canonicalId).put("name", d.name)
                .put("source", d.source).put("area", d.areaId).put("type", d.dataType)
                .put("aliases", new JSONArray(d.aliases)).put("generation", d.sourceGeneration));
        Value v = rec.value;
        if (v != null) out.put("value", new JSONObject().put("type", v.type).put("raw", v.rawValue)
                .put("display", v.displayValue).put("status", v.status).put("initialized", v.initialized)
                .put("observedAt", v.observedAt));
        return out;
    }
}
