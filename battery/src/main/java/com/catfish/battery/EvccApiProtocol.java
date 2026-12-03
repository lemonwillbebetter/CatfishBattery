package com.catfish.battery;

import android.os.Binder;
import android.os.IBinder;
import android.os.Parcel;
import android.os.RemoteException;
import android.util.Base64;

import org.json.JSONArray;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;

/**
 * Pure-Java, read-only Binder wire protocol for EVCC Open API 1.x ({@code com.kooo.evcc.evccapi}).
 *
 * Parcel layouts and transaction codes match EVCC's public {@code evccapi-contract} AIDL interfaces byte-for-byte.
 * Only read-only methods exist here: property/variable writes, actions and shell transactions are intentionally absent.
 */
final class EvccApiProtocol {
    static final int API_MAJOR = 1;
    static final String EVCC_PACKAGE = "com.kooo.evcc";
    static final String ACTION_BIND = "com.kooo.evcc.evccapi.BIND";
    static final String ACTION_OPEN_SETTINGS = "com.kooo.evcc.evccapi.OPEN_SETTINGS";
    static final String ACTION_OPEN_API_AUTHORIZATION = "com.kooo.evcc.action.OPEN_API_AUTHORIZATION";
    static final String EXTRA_PACKAGE_NAME = "package_name";
    static final int MAX_BATCH_SIZE = 100;
    static final int MAX_PROPERTY_SUBSCRIPTIONS = 256;

    static final String DESC_ROOT = "com.kooo.evcc.evccapi.IEvccApi";
    static final String DESC_SESSION = "com.kooo.evcc.evccapi.IEvccApiSession";
    static final String DESC_CALLBACK = "com.kooo.evcc.evccapi.IEvccApiCallback";

    // IEvccApi transaction codes (FIRST_CALL_TRANSACTION + slot index)
    private static final int TX_GET_API_INFO = IBinder.FIRST_CALL_TRANSACTION;
    private static final int TX_OPEN_SESSION = IBinder.FIRST_CALL_TRANSACTION + 1;

    // IEvccApiSession read-only transaction codes (slots 8..17 are writes/variables/actions/shell, never invoked)
    private static final int TX_GET_SESSION_INFO = IBinder.FIRST_CALL_TRANSACTION;
    private static final int TX_QUERY_CAPABILITIES = IBinder.FIRST_CALL_TRANSACTION + 1;
    private static final int TX_RESOLVE_PROPERTY = IBinder.FIRST_CALL_TRANSACTION + 2;
    private static final int TX_READ_PROPERTY = IBinder.FIRST_CALL_TRANSACTION + 3;
    private static final int TX_READ_PROPERTIES = IBinder.FIRST_CALL_TRANSACTION + 4;
    private static final int TX_REPLACE_SUBSCRIPTIONS = IBinder.FIRST_CALL_TRANSACTION + 5;
    private static final int TX_QUERY_PROPERTY_DIRECTORY = IBinder.FIRST_CALL_TRANSACTION + 6;
    private static final int TX_QUERY_SOURCE_STATES = IBinder.FIRST_CALL_TRANSACTION + 7;
    private static final int TX_CLOSE = IBinder.FIRST_CALL_TRANSACTION + 18;

    // IEvccApiCallback oneway transaction codes
    private static final int CB_ON_SESSION_CLOSED = IBinder.FIRST_CALL_TRANSACTION;
    private static final int CB_ON_PROPERTY_EVENT = IBinder.FIRST_CALL_TRANSACTION + 1;
    private static final int CB_ON_VARIABLE_EVENT = IBinder.FIRST_CALL_TRANSACTION + 2;
    private static final int CB_ON_SOURCE_STATE_CHANGED = IBinder.FIRST_CALL_TRANSACTION + 3;
    private static final int CB_ON_SHELL_COMPLETED = IBinder.FIRST_CALL_TRANSACTION + 4;
    private static final int CB_ON_RESYNC_REQUIRED = IBinder.FIRST_CALL_TRANSACTION + 5;
    private static final int CB_ON_MUSIC_STATE_CHANGED = IBinder.FIRST_CALL_TRANSACTION + 6;

    static final class Source {
        static final String AUTO = "AUTO";
        static final String VHAL = "VHAL";
        static final String APVP = "APVP";
        static final String VEHICLE_AIDL = "VEHICLE_AIDL";
        static final String CAPI = "CAPI";
        static final String ADAPT_API = "ADAPT_API";
        static final String SOA = "SOA";
        static final String CAN = "CAN";
        static final String GEELY_CAPI = "GEELY_CAPI";
        static final String GEELY_AIDL = "GEELY_AIDL";
        static final String ECARX_VHAL = "ECARX_VHAL";
        static final String YFVE = "YFVE";
        private Source() { }
    }

    static final class ResolutionMode {
        static final String AUTO_PRIORITY = "AUTO_PRIORITY";
        private ResolutionMode() { }
    }

    static final class Status {
        static final String OK = "OK";
        static final String ACCEPTED = "ACCEPTED";
        static final String PENDING = "PENDING";
        static final String AVAILABLE = "AVAILABLE";
        static final String UNAVAILABLE = "UNAVAILABLE";
        static final String TIMEOUT = "TIMEOUT";
        static final String UNSUPPORTED = "UNSUPPORTED";
        static final String NOT_FOUND = "NOT_FOUND";
        static final String AMBIGUOUS_SOURCE = "AMBIGUOUS_SOURCE";
        static final String AMBIGUOUS_AREA = "AMBIGUOUS_AREA";
        static final String PERMISSION_DENIED = "PERMISSION_DENIED";
        static final String SERVICE_DISABLED = "SERVICE_DISABLED";
        static final String SESSION_CLOSED = "SESSION_CLOSED";
        static final String FAILED = "FAILED";
        private Status() { }
    }

    static final class EventType {
        static final String INITIAL_SNAPSHOT = "INITIAL_SNAPSHOT";
        static final String VALUE_CHANGED = "VALUE_CHANGED";
        static final String SOURCE_CHANGED = "SOURCE_CHANGED";
        private EventType() { }
    }

    static final class Permission {
        static final String PROPERTY_DIRECTORY = "property.directory";
        static final String PROPERTY_READ = "property.read";
        static final String PROPERTY_LISTEN = "property.listen";
        private Permission() { }
    }

    static final class ValueType {
        static final String NULL = "NULL";
        static final String STRING = "STRING";
        static final String LONG = "LONG";
        static final String DOUBLE = "DOUBLE";
        static final String BOOLEAN = "BOOLEAN";
        static final String JSON = "JSON";
        static final String BYTES_BASE64 = "BYTES_BASE64";
        private ValueType() { }
    }

    private EvccApiProtocol() { }

    // ---- Wire models (exact Parcel layout from evccapi-contract) ----

    static final class ApiInfo {
        final int apiMajor, apiMinor;
        final String contractHash, serviceVersionName;
        final long serviceVersionCode, capabilitiesRevision;

        ApiInfo(int apiMajor, int apiMinor, String contractHash, String serviceVersionName,
                long serviceVersionCode, long capabilitiesRevision) {
            this.apiMajor = apiMajor; this.apiMinor = apiMinor; this.contractHash = contractHash;
            this.serviceVersionName = serviceVersionName; this.serviceVersionCode = serviceVersionCode;
            this.capabilitiesRevision = capabilitiesRevision;
        }

        static ApiInfo read(Parcel p) {
            return new ApiInfo(p.readInt(), p.readInt(), reqStr(p), reqStr(p), p.readLong(), p.readLong());
        }
    }

    static final class SessionInfo {
        final String sessionId, clientPackage, preset;
        final List<String> grantedPermissions;
        final long grantRevision, createdAt;

        SessionInfo(String sessionId, String clientPackage, List<String> grantedPermissions,
                    String preset, long grantRevision, long createdAt) {
            this.sessionId = sessionId; this.clientPackage = clientPackage;
            this.grantedPermissions = Collections.unmodifiableList(grantedPermissions);
            this.preset = preset; this.grantRevision = grantRevision; this.createdAt = createdAt;
        }

        boolean has(String permission) { return grantedPermissions.contains(permission); }

        static SessionInfo read(Parcel p) {
            String sid = reqStr(p), pkg = reqStr(p);
            List<String> perms = p.createStringArrayList();
            return new SessionInfo(sid, pkg, perms == null ? Collections.emptyList() : perms,
                    reqStr(p), p.readLong(), p.readLong());
        }
    }

    static final class OperationResult {
        final String requestId, status, message;
        final int acceptedCount, failedCount;

        OperationResult(String requestId, String status, String message, int acceptedCount, int failedCount) {
            this.requestId = requestId; this.status = status; this.message = message;
            this.acceptedCount = acceptedCount; this.failedCount = failedCount;
        }

        boolean isSuccess() { return Status.OK.equals(status) || Status.ACCEPTED.equals(status); }

        static OperationResult read(Parcel p) {
            return new OperationResult(reqStr(p), reqStr(p), reqStr(p), p.readInt(), p.readInt());
        }
    }

    static final class PropertySelector {
        final Long id;
        final String name, source, resolutionMode;
        final Integer areaId;

        PropertySelector(Long id, String name, String source, Integer areaId, String resolutionMode) {
            this.id = id;
            this.name = name == null ? "" : name;
            this.source = source == null || source.isEmpty() ? Source.AUTO : source;
            this.areaId = areaId;
            this.resolutionMode = resolutionMode == null || resolutionMode.isEmpty() ? ResolutionMode.AUTO_PRIORITY : resolutionMode;
        }

        static PropertySelector byId(long id) { return new PropertySelector(id & 0xFFFF_FFFFL, "", Source.AUTO, null, ResolutionMode.AUTO_PRIORITY); }
        static PropertySelector byName(String name) { return new PropertySelector(null, name, Source.AUTO, null, ResolutionMode.AUTO_PRIORITY); }
        static PropertySelector byName(String name, String source) { return new PropertySelector(null, name, source, null, ResolutionMode.AUTO_PRIORITY); }

        void write(Parcel p) {
            writeNullableLong(p, id);
            p.writeString(name);
            p.writeString(source);
            writeNullableInt(p, areaId);
            p.writeString(resolutionMode);
        }

        static PropertySelector read(Parcel p) {
            return new PropertySelector(readNullableLong(p), reqStr(p), reqStr(p), readNullableInt(p), reqStr(p));
        }

        @Override public boolean equals(Object o) {
            if (!(o instanceof PropertySelector)) return false;
            PropertySelector x = (PropertySelector) o;
            return Objects.equals(id, x.id) && name.equals(x.name) && source.equals(x.source)
                    && Objects.equals(areaId, x.areaId) && resolutionMode.equals(x.resolutionMode);
        }

        @Override public int hashCode() { return Objects.hash(id, name, source, areaId, resolutionMode); }
    }

    static final class PropertyDescriptor {
        final String source, nativeId, hexId, name, description, group, areaType, areaName, dataType, access, changeMode, userNote;
        final long canonicalId, sourceGeneration;
        final int areaId;
        final List<String> aliases, enumOptions;

        PropertyDescriptor(String source, long canonicalId, String nativeId, List<String> aliases, String hexId,
                           String name, String description, String group, String areaType, int areaId, String areaName,
                           String dataType, String access, String changeMode, List<String> enumOptions, String userNote,
                           long sourceGeneration) {
            this.source = source; this.canonicalId = canonicalId; this.nativeId = nativeId;
            this.aliases = Collections.unmodifiableList(aliases); this.hexId = hexId; this.name = name;
            this.description = description; this.group = group; this.areaType = areaType; this.areaId = areaId;
            this.areaName = areaName; this.dataType = dataType; this.access = access; this.changeMode = changeMode;
            this.enumOptions = Collections.unmodifiableList(enumOptions); this.userNote = userNote;
            this.sourceGeneration = sourceGeneration;
        }

        static PropertyDescriptor read(Parcel p) {
            String src = reqStr(p); long cid = p.readLong(); String nid = reqStr(p);
            List<String> al = p.createStringArrayList();
            String hex = reqStr(p), nm = reqStr(p), desc = p.readString(), grp = reqStr(p), at = reqStr(p);
            int aid = p.readInt();
            String an = reqStr(p), dt = reqStr(p), acc = reqStr(p), cm = reqStr(p);
            List<String> en = p.createStringArrayList();
            String note = p.readString(); long gen = p.readLong();
            return new PropertyDescriptor(src, cid, nid, al == null ? Collections.emptyList() : al, hex, nm, desc, grp,
                    at, aid, an, dt, acc, cm, en == null ? Collections.emptyList() : en, note, gen);
        }
    }

    static final class Value {
        final String type, stringValue, rawValue, displayValue, status;
        final Long longValue;
        final Double doubleValue;
        final Boolean booleanValue;
        final boolean initialized;
        final long observedAt;

        Value(String type, String stringValue, Long longValue, Double doubleValue, Boolean booleanValue,
              String rawValue, String displayValue, boolean initialized, String status, long observedAt) {
            this.type = type; this.stringValue = stringValue; this.longValue = longValue;
            this.doubleValue = doubleValue; this.booleanValue = booleanValue; this.rawValue = rawValue;
            this.displayValue = displayValue; this.initialized = initialized; this.status = status;
            this.observedAt = observedAt;
        }

        static Value read(Parcel p) {
            return new Value(reqStr(p), p.readString(), readNullableLong(p), readNullableDouble(p),
                    readNullableBoolean(p), p.readString(), reqStr(p), readBool(p), reqStr(p), p.readLong());
        }
    }

    static final class PropertyRecord {
        final String requestId, resolvedSource, status, message;
        final PropertySelector requestedSelector;
        final PropertyDescriptor descriptor;
        final Value value;
        final List<PropertyDescriptor> candidates;

        PropertyRecord(String requestId, PropertySelector requestedSelector, String resolvedSource,
                       PropertyDescriptor descriptor, Value value, String status, String message,
                       List<PropertyDescriptor> candidates) {
            this.requestId = requestId; this.requestedSelector = requestedSelector;
            this.resolvedSource = resolvedSource; this.descriptor = descriptor; this.value = value;
            this.status = status; this.message = message;
            this.candidates = Collections.unmodifiableList(candidates);
        }

        static PropertyRecord read(Parcel p) {
            String rid = reqStr(p);
            PropertySelector sel = readBool(p) ? PropertySelector.read(p) : null;
            String src = reqStr(p);
            PropertyDescriptor desc = readBool(p) ? PropertyDescriptor.read(p) : null;
            Value val = readBool(p) ? Value.read(p) : null;
            String st = reqStr(p), msg = reqStr(p);
            List<PropertyDescriptor> cands = readDescriptorList(p);
            return new PropertyRecord(rid, sel, src, desc, val, st, msg, cands);
        }
    }

    static final class DirectoryPage {
        final List<PropertyRecord> items;
        final String next, snapshot, status;

        DirectoryPage(List<PropertyRecord> items, String next, String snapshot, String status) {
            this.items = items; this.next = next; this.snapshot = snapshot; this.status = status;
        }

        static DirectoryPage read(Parcel p) {
            reqStr(p); // requestId
            List<PropertyRecord> items = readList(p, PropertyRecord::read);
            String next = reqStr(p), snapshot = reqStr(p), status = reqStr(p);
            reqStr(p); // message
            readList(p, SourceState::read);
            return new DirectoryPage(items, next, snapshot, status);
        }
    }

    static final class SourceState {
        final String source, state, message;
        final long sourceGeneration, updatedAt;

        SourceState(String source, String state, String message, long sourceGeneration, long updatedAt) {
            this.source = source; this.state = state; this.message = message;
            this.sourceGeneration = sourceGeneration; this.updatedAt = updatedAt;
        }

        static SourceState read(Parcel p) {
            return new SourceState(reqStr(p), reqStr(p), reqStr(p), p.readLong(), p.readLong());
        }
    }

    static final class Capability {
        final String id, reason, requiredPermission;
        final boolean available;

        Capability(String id, boolean available, String reason, String requiredPermission) {
            this.id = id; this.available = available; this.reason = reason; this.requiredPermission = requiredPermission;
        }

        static Capability read(Parcel p) {
            return new Capability(reqStr(p), readBool(p), reqStr(p), reqStr(p));
        }
    }

    // ---- Pure value decoding (unit tested without Android) ----

    /** Whether a property record carries an initialized, live reading. */
    static boolean isUsable(PropertyRecord r) {
        if (r == null || r.value == null || !r.value.initialized) return false;
        boolean recOk = Status.OK.equals(r.status) || Status.AVAILABLE.equals(r.status);
        boolean valOk = Status.OK.equals(r.value.status) || Status.AVAILABLE.equals(r.value.status);
        return recOk && valOk;
    }

    /** Numeric value from a typed EvccValue, or NaN when uninitialized, unavailable or non-numeric. */
    static double parseDouble(Value v) {
        if (v == null || !v.initialized) return Double.NaN;
        if (!Status.OK.equals(v.status) && !Status.AVAILABLE.equals(v.status)) return Double.NaN;
        if (ValueType.DOUBLE.equals(v.type)) return v.doubleValue != null && Double.isFinite(v.doubleValue) ? v.doubleValue : Double.NaN;
        if (ValueType.LONG.equals(v.type)) return v.longValue != null ? v.longValue.doubleValue() : Double.NaN;
        if (ValueType.BOOLEAN.equals(v.type)) return v.booleanValue != null ? (v.booleanValue ? 1d : 0d) : Double.NaN;
        if (ValueType.STRING.equals(v.type)) {
            double parsed = parseLeadingNumber(v.stringValue);
            return Double.isFinite(parsed) ? parsed : parseLeadingNumber(v.rawValue);
        }
        return Double.NaN;
    }

    private static double parseLeadingNumber(String text) {
        if (text == null) return Double.NaN;
        String t = text.trim();
        if (t.isEmpty()) return Double.NaN;
        try {
            double d = Double.parseDouble(t);
            return Double.isFinite(d) ? d : Double.NaN;
        } catch (NumberFormatException ignored) { }
        // Enum formatted as "4 (PARK)" or "0x04"
        int end = 0;
        while (end < t.length() && !Character.isWhitespace(t.charAt(end)) && t.charAt(end) != '(') end++;
        if (end <= 0) return Double.NaN;
        String head = t.substring(0, end);
        try {
            if (head.startsWith("0x") || head.startsWith("0X")) return Long.parseLong(head.substring(2), 16);
            double d = Double.parseDouble(head);
            return Double.isFinite(d) ? d : Double.NaN;
        } catch (NumberFormatException ignored) {
            return Double.NaN;
        }
    }

    /**
     * Integer/byte array payload (e.g. PA_HvBattCellUIInfo_Res / PA_HvBattCellTinfo_Res), or null.
     * Supports BYTES_BASE64, JSON arrays ("[1, 0, ...]"), and EVCC's APVP struct formatting
     * ("availability=0, data=[1, 0, ...], format=0, status=0", enforcing 0 on all present status flags).
     */
    static int[] parseIntArray(Value v) {
        if (v == null || !v.initialized) return null;
        if (!Status.OK.equals(v.status) && !Status.AVAILABLE.equals(v.status)) return null;
        if (ValueType.BYTES_BASE64.equals(v.type)) {
            String b64 = v.stringValue != null ? v.stringValue : v.rawValue;
            if (b64 == null || b64.trim().isEmpty()) return null;
            try {
                byte[] bytes = Base64.decode(b64.trim(), Base64.DEFAULT);
                int[] out = new int[bytes.length];
                for (int i = 0; i < bytes.length; i++) out[i] = bytes[i] & 0xFF;
                return out;
            } catch (IllegalArgumentException e) {
                return null;
            }
        }
        String text = v.stringValue != null ? v.stringValue : v.rawValue;
        if (text == null) text = v.displayValue;
        if (text == null) return null;
        String t = text.trim();
        if (t.startsWith("[") && t.endsWith("]")) return parseJsonIntArray(t);
        return parseApvpStructArray(t);
    }

    private static int[] parseJsonIntArray(String bracketed) {
        try {
            JSONArray a = new JSONArray(bracketed);
            int[] out = new int[a.length()];
            for (int i = 0; i < a.length(); i++) out[i] = a.getInt(i);
            return out;
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * Parses EVCC ApvpSignalManager.formatStructBytes() output such as
     * "availability=0(AVAILABLE), data=[1, 0, ...], format=0, status=0".
     * Returns null unless every present availability/format/status flag equals 0 and a bracketed int array is found.
     */
    private static int[] parseApvpStructArray(String text) {
        if (text == null || text.indexOf('[') < 0 || text.indexOf('=') < 0) return null;
        String dataArray = null;
        String fallbackArray = null;
        int len = text.length();
        int i = 0;
        while (i < len) {
            while (i < len && (text.charAt(i) == ' ' || text.charAt(i) == ',' || text.charAt(i) == ';')) i++;
            if (i >= len) break;
            int eq = text.indexOf('=', i);
            if (eq < 0) break;
            String key = text.substring(i, eq).trim().toLowerCase(java.util.Locale.ROOT);
            int valStart = eq + 1;
            while (valStart < len && text.charAt(valStart) == ' ') valStart++;
            int valEnd;
            if (valStart < len && text.charAt(valStart) == '[') {
                int close = text.indexOf(']', valStart);
                if (close < 0) return null;
                valEnd = close + 1;
            } else {
                valEnd = valStart;
                while (valEnd < len && text.charAt(valEnd) != ',' && text.charAt(valEnd) != ';') valEnd++;
            }
            String val = text.substring(valStart, valEnd).trim();
            if ("availability".equals(key) || "format".equals(key) || "status".equals(key)) {
                double flag = parseLeadingNumber(val);
                if (!Double.isFinite(flag) || flag != 0d) return null;
            } else if (val.startsWith("[") && val.endsWith("]")) {
                if ("data".equals(key)) dataArray = val;
                else if (fallbackArray == null) fallbackArray = val;
            }
            i = valEnd;
        }
        String chosen = dataArray != null ? dataArray : fallbackArray;
        return chosen == null ? null : parseJsonIntArray(chosen);
    }

    // ---- Read-only Binder proxies & callback stub ----

    static final class RootProxy {
        private final IBinder remote;

        RootProxy(IBinder remote) { this.remote = remote; }

        ApiInfo getApiInfo() throws RemoteException {
            Parcel data = Parcel.obtain(), reply = Parcel.obtain();
            try {
                data.writeInterfaceToken(DESC_ROOT);
                remote.transact(TX_GET_API_INFO, data, reply, 0);
                reply.readException();
                return reply.readInt() != 0 ? ApiInfo.read(reply) : null;
            } finally { reply.recycle(); data.recycle(); }
        }

        SessionProxy openSession(String packageName, IBinder callback) throws RemoteException {
            Parcel data = Parcel.obtain(), reply = Parcel.obtain();
            try {
                data.writeInterfaceToken(DESC_ROOT);
                data.writeString(packageName);
                data.writeStrongBinder(callback);
                remote.transact(TX_OPEN_SESSION, data, reply, 0);
                reply.readException();
                IBinder session = reply.readStrongBinder();
                return session == null ? null : new SessionProxy(session);
            } finally { reply.recycle(); data.recycle(); }
        }
    }

    static final class SessionProxy {
        private final IBinder remote;

        SessionProxy(IBinder remote) { this.remote = remote; }

        SessionInfo getSessionInfo() throws RemoteException {
            Parcel data = Parcel.obtain(), reply = Parcel.obtain();
            try {
                data.writeInterfaceToken(DESC_SESSION);
                remote.transact(TX_GET_SESSION_INFO, data, reply, 0);
                reply.readException();
                return reply.readInt() != 0 ? SessionInfo.read(reply) : null;
            } finally { reply.recycle(); data.recycle(); }
        }

        List<Capability> queryCapabilities() throws RemoteException {
            Parcel data = Parcel.obtain(), reply = Parcel.obtain();
            try {
                data.writeInterfaceToken(DESC_SESSION);
                remote.transact(TX_QUERY_CAPABILITIES, data, reply, 0);
                reply.readException();
                return readList(reply, Capability::read);
            } finally { reply.recycle(); data.recycle(); }
        }

        PropertyRecord resolveProperty(PropertySelector selector) throws RemoteException {
            Parcel data = Parcel.obtain(), reply = Parcel.obtain();
            try {
                data.writeInterfaceToken(DESC_SESSION);
                writeTypedSelector(data, selector);
                remote.transact(TX_RESOLVE_PROPERTY, data, reply, 0);
                reply.readException();
                return reply.readInt() != 0 ? PropertyRecord.read(reply) : null;
            } finally { reply.recycle(); data.recycle(); }
        }

        PropertyRecord readProperty(PropertySelector selector, boolean forceRefresh) throws RemoteException {
            Parcel data = Parcel.obtain(), reply = Parcel.obtain();
            try {
                data.writeInterfaceToken(DESC_SESSION);
                writeTypedSelector(data, selector);
                data.writeInt(forceRefresh ? 1 : 0);
                remote.transact(TX_READ_PROPERTY, data, reply, 0);
                reply.readException();
                return reply.readInt() != 0 ? PropertyRecord.read(reply) : null;
            } finally { reply.recycle(); data.recycle(); }
        }

        List<PropertyRecord> readProperties(List<PropertySelector> selectors, boolean forceRefresh) throws RemoteException {
            Parcel data = Parcel.obtain(), reply = Parcel.obtain();
            try {
                data.writeInterfaceToken(DESC_SESSION);
                writeSelectorList(data, selectors);
                data.writeInt(forceRefresh ? 1 : 0);
                remote.transact(TX_READ_PROPERTIES, data, reply, 0);
                reply.readException();
                return readList(reply, PropertyRecord::read);
            } finally { reply.recycle(); data.recycle(); }
        }

        OperationResult replaceSubscriptions(List<PropertySelector> selectors) throws RemoteException {
            Parcel data = Parcel.obtain(), reply = Parcel.obtain();
            try {
                data.writeInterfaceToken(DESC_SESSION);
                writeSelectorList(data, selectors);
                remote.transact(TX_REPLACE_SUBSCRIPTIONS, data, reply, 0);
                reply.readException();
                return reply.readInt() != 0 ? OperationResult.read(reply) : null;
            } finally { reply.recycle(); data.recycle(); }
        }

        /** Ordinary directory only: scoped descriptors, no live scan or bulk values. */
        DirectoryPage canDirectory(String query, String pageToken, String snapshotToken) throws RemoteException {
            return directory(Source.CAN, query, pageToken, snapshotToken);
        }

        /** Source-scoped catalog lookup shared with read-only integration diagnostics. */
        DirectoryPage directory(String source, String query, String pageToken, String snapshotToken) throws RemoteException {
            Parcel data = Parcel.obtain(), reply = Parcel.obtain();
            try {
                data.writeInterfaceToken(DESC_SESSION);
                data.writeInt(1);
                data.writeString(java.util.UUID.randomUUID().toString());
                data.writeString(pageToken);
                data.writeString(source);
                data.writeString(query);
                data.writeInt(40);
                data.writeInt(0);
                data.writeString("DIRECTORY");
                data.writeString(snapshotToken);
                if (!remote.transact(TX_QUERY_PROPERTY_DIRECTORY, data, reply, 0)) return null;
                reply.readException();
                return reply.readInt() == 0 ? null : DirectoryPage.read(reply);
            } finally { reply.recycle(); data.recycle(); }
        }

        List<SourceState> querySourceStates() throws RemoteException {
            Parcel data = Parcel.obtain(), reply = Parcel.obtain();
            try {
                data.writeInterfaceToken(DESC_SESSION);
                remote.transact(TX_QUERY_SOURCE_STATES, data, reply, 0);
                reply.readException();
                return readList(reply, SourceState::read);
            } finally { reply.recycle(); data.recycle(); }
        }

        void close() throws RemoteException {
            Parcel data = Parcel.obtain(), reply = Parcel.obtain();
            try {
                data.writeInterfaceToken(DESC_SESSION);
                remote.transact(TX_CLOSE, data, reply, 0);
                reply.readException();
            } finally { reply.recycle(); data.recycle(); }
        }
    }

    static abstract class CallbackStub extends Binder {
        CallbackStub() { attachInterface(null, DESC_CALLBACK); }

        @Override public String getInterfaceDescriptor() { return DESC_CALLBACK; }

        abstract void onSessionClosed(OperationResult reason);
        abstract void onPropertyEvent(PropertyRecord record, long sequence, String eventType);
        abstract void onSourceStateChanged(SourceState state, long sequence);
        abstract void onResyncRequired(long expectedSequence, long actualSequence);

        @Override protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) throws RemoteException {
            if (code == INTERFACE_TRANSACTION) {
                reply.writeString(DESC_CALLBACK);
                return true;
            }
            switch (code) {
                case CB_ON_SESSION_CLOSED:
                    data.enforceInterface(DESC_CALLBACK);
                    onSessionClosed(data.readInt() != 0 ? OperationResult.read(data) : null);
                    return true;
                case CB_ON_PROPERTY_EVENT:
                    data.enforceInterface(DESC_CALLBACK);
                    onPropertyEvent(data.readInt() != 0 ? PropertyRecord.read(data) : null, data.readLong(), reqStr(data));
                    return true;
                case CB_ON_SOURCE_STATE_CHANGED:
                    data.enforceInterface(DESC_CALLBACK);
                    onSourceStateChanged(data.readInt() != 0 ? SourceState.read(data) : null, data.readLong());
                    return true;
                case CB_ON_RESYNC_REQUIRED:
                    data.enforceInterface(DESC_CALLBACK);
                    onResyncRequired(data.readLong(), data.readLong());
                    return true;
                case CB_ON_VARIABLE_EVENT:
                case CB_ON_SHELL_COMPLETED:
                case CB_ON_MUSIC_STATE_CHANGED:
                    // Not subscribed by this read-only client.
                    data.enforceInterface(DESC_CALLBACK);
                    return true;
                default:
                    return super.onTransact(code, data, reply, flags);
            }
        }
    }

    // ---- Parcel helpers matching ParcelSupport.kt ----

    private interface Reader<T> { T read(Parcel p); }

    private static String reqStr(Parcel p) { String s = p.readString(); return s == null ? "" : s; }
    private static boolean readBool(Parcel p) { return p.readInt() != 0; }
    private static void writeBool(Parcel p, boolean v) { p.writeInt(v ? 1 : 0); }

    private static void writeNullableLong(Parcel p, Long v) { writeBool(p, v != null); if (v != null) p.writeLong(v); }
    private static Long readNullableLong(Parcel p) { return readBool(p) ? p.readLong() : null; }

    private static void writeNullableInt(Parcel p, Integer v) { writeBool(p, v != null); if (v != null) p.writeInt(v); }
    private static Integer readNullableInt(Parcel p) { return readBool(p) ? p.readInt() : null; }

    private static Double readNullableDouble(Parcel p) { return readBool(p) ? p.readDouble() : null; }
    private static Boolean readNullableBoolean(Parcel p) { return readBool(p) ? readBool(p) : null; }

    private static void writeTypedSelector(Parcel p, PropertySelector s) {
        if (s != null) { p.writeInt(1); s.write(p); } else p.writeInt(0);
    }

    private static void writeSelectorList(Parcel p, List<PropertySelector> list) {
        if (list == null) { p.writeInt(-1); return; }
        p.writeInt(list.size());
        for (PropertySelector s : list) writeTypedSelector(p, s);
    }

    private static <T> List<T> readList(Parcel p, Reader<T> reader) {
        int n = p.readInt();
        if (n <= 0) return Collections.emptyList();
        List<T> out = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            T item = p.readInt() != 0 ? reader.read(p) : null;
            if (item != null) out.add(item);
        }
        return out;
    }

    private static List<PropertyDescriptor> readDescriptorList(Parcel p) {
        return readList(p, PropertyDescriptor::read);
    }
}
