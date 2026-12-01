package com.charlie.wallpanel;

import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCallback;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattDescriptor;
import android.bluetooth.BluetoothGattService;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Handler;
import android.os.HandlerThread;
import android.util.Log;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Active Bluetooth proxy: Home Assistant connects to BLE devices through the panel (the ESPHome
 * bluetooth_proxy "active connections"). Requests arrive from EspApi already decoded as raw
 * protobuf bodies; answers go back through Out.
 *
 * ESPHome addresses attributes by ATT handle. Android hides handles, but a service's and a
 * characteristic's instance id are their handles (the characteristic's value handle, as ESPHome
 * uses); a descriptor's is read by reflection, falling back to "value handle + 1 + index".
 * Android runs one GATT operation at a time per connection, so requests are queued.
 */
final class GattProxy {
    /** `to` is the API client a message is for (the one that opened the connection). */
    interface Out { void send(Object to, int type, byte[] payload); }

    private volatile int limit = 3;
    // api.proto message ids
    static final int DEVICE_REQ = 68, CONN_RESP = 69, GET_SERVICES = 70, SERVICES_RESP = 71, SERVICES_DONE = 72,
            READ = 73, READ_RESP = 74, WRITE = 75, READ_DESC = 76, WRITE_DESC = 77, NOTIFY = 78, NOTIFY_DATA = 79,
            SUB_FREE = 80, FREE_RESP = 81, ERROR_RESP = 82, WRITE_RESP = 83, NOTIFY_RESP = 84, PAIR_RESP = 85,
            UNPAIR_RESP = 86, CLEAR_RESP = 88;
    // BluetoothDeviceRequestType
    private static final int REQ_CONNECT = 0, REQ_DISCONNECT = 1, REQ_PAIR = 2, REQ_UNPAIR = 3,
            REQ_CONNECT_V3_CACHE = 4, REQ_CONNECT_V3_NO_CACHE = 5, REQ_CLEAR_CACHE = 6;
    private static final int GATT_ERROR = 133, NO_RESOURCES = 128, NOT_CONNECTED = 0x0101, BAD_HANDLE = 0x01;
    private static final long OP_TIMEOUT_MS = 9_000, BONDING_MAX_MS = 60_000;

    private final Context ctx;
    private final Out out;
    private final HandlerThread thread = new HandlerThread("gatt");
    private final Handler h;
    private final Map<Long, Conn> conns = new LinkedHashMap<>();
    private final Map<Long, Object> pairing = new HashMap<>();          // address -> who asked
    private final java.util.Set<Object> freeSubscribers = new java.util.HashSet<>();
    private Object requester;                                           // the client of the request being handled
    private final BroadcastReceiver bondReceiver;

    GattProxy(Context ctx, Out out) {
        this.ctx = ctx;
        this.out = out;
        thread.start();
        h = new Handler(thread.getLooper());
        bondReceiver = new BroadcastReceiver() {
            @Override public void onReceive(Context c, Intent i) {
                BluetoothDevice d = i.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE);
                int st = i.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, BluetoothDevice.BOND_NONE);
                if (d == null) return;
                final long addr = addr(d.getAddress());
                h.post(() -> {
                    if (!pairing.containsKey(addr)) return;
                    if (st == BluetoothDevice.BOND_BONDED) {
                        send(pairing.remove(addr), PAIR_RESP, new Proto().uintForced(1, addr).bool(2, true).toBytes());
                    } else if (st == BluetoothDevice.BOND_NONE) {
                        send(pairing.remove(addr), PAIR_RESP, new Proto().uintForced(1, addr).uint(3, 1).toBytes());
                    }
                });
            }
        };
        ctx.registerReceiver(bondReceiver, new IntentFilter(BluetoothDevice.ACTION_BOND_STATE_CHANGED));
    }

    int connections() { return conns.size(); }

    /** Connections at once. Home Assistant learns it from the free-slots message, at once. */
    void setLimit(int n) {
        h.post(() -> {
            if (n == limit) return;
            limit = n;
            sendFree();
        });
    }

    String describe() {
        StringBuilder s = new StringBuilder();
        for (Conn c : conns.values()) {
            if (s.length() > 0) s.append(", ");
            s.append(c.mac).append(c.ready ? " (mtu " + c.mtu + ")" : " (connecting)");
        }
        return s.length() == 0 ? "-" : s.toString();
    }

    /** All API clients went away: drop every connection, as an ESP32 proxy does. */
    void disconnectAll() { clientGone(null); }

    /** An API client went away: drop the connections it opened (all of them for null), as ESPHome does. */
    void clientGone(Object client) {
        h.post(() -> {
            if (client == null) freeSubscribers.clear(); else freeSubscribers.remove(client);
            for (Conn c : new ArrayList<>(conns.values())) {
                if (client != null && c.owner != client) continue;
                c.owner = null; // nobody to tell
                if (c.gatt != null) c.gatt.disconnect();
                finish(c, 0);
            }
        });
    }

    void shutdown() {
        try { ctx.unregisterReceiver(bondReceiver); } catch (Exception ignored) { }
        disconnectAll();
        h.post(thread::quitSafely);
    }

    /** One request from Home Assistant. */
    void handle(int type, byte[] msg, Object from) { h.post(() -> { requester = from; dispatch(type, msg); requester = null; }); }

    private void dispatch(int type, byte[] m) {
        long addr = Proto.field(m, 1, 0);
        int handle = (int) Proto.field(m, 2, 0);
        Conn c = conns.get(addr);
        switch (type) {
            case DEVICE_REQ:
                switch ((int) Proto.field(m, 2, 0)) {
                    case REQ_CONNECT: case REQ_CONNECT_V3_CACHE: case REQ_CONNECT_V3_NO_CACHE: connect(addr); break;
                    case REQ_DISCONNECT: disconnect(addr); break;
                    case REQ_PAIR: pair(addr); break;
                    case REQ_UNPAIR: unpair(addr); break;
                    case REQ_CLEAR_CACHE: clearCache(addr); break;
                }
                return;
            case SUB_FREE:
                freeSubscribers.add(requester);
                sendFree();
                return;
            case GET_SERVICES:
                if (c == null || !c.ready) { error(requester, addr, 0, NOT_CONNECTED); return; }
                for (BluetoothGattService s : c.gatt.getServices())
                    send(requester, SERVICES_RESP, new Proto().uintForced(1, addr).bytes(2, service(c, s)).toBytes());
                send(requester, SERVICES_DONE, new Proto().uintForced(1, addr).toBytes());
                return;
            case NOTIFY: {
                if (c == null || !c.ready) { error(requester, addr, handle, NOT_CONNECTED); return; }
                BluetoothGattCharacteristic ch = c.chars.get(handle);
                if (ch == null) { error(requester, addr, handle, BAD_HANDLE); return; }
                // only the local registration: Home Assistant writes the CCCD itself
                boolean enable = Proto.field(m, 3, 0) != 0;
                if (c.gatt.setCharacteristicNotification(ch, enable))
                    send(requester, NOTIFY_RESP, new Proto().uintForced(1, addr).uintForced(2, handle).toBytes());
                else error(requester, addr, handle, GATT_ERROR);
                return;
            }
            case READ: case WRITE: case READ_DESC: case WRITE_DESC:
                if (c == null || !c.ready) { error(requester, addr, handle, NOT_CONNECTED); return; }
                enqueue(c, new Op(type, handle, m));
        }
    }

    // ---------------------------------------------------------------- connections

    private final class Conn {
        final long addr;
        final String mac;
        BluetoothGatt gatt;
        int mtu = 23;
        boolean connected, ready, discovering;
        final Map<Integer, BluetoothGattCharacteristic> chars = new HashMap<>();
        final Map<Integer, BluetoothGattDescriptor> descs = new HashMap<>();
        final ArrayDeque<Op> queue = new ArrayDeque<>();
        Op current;
        Object owner;

        Conn(long addr, Object owner) { this.addr = addr; this.mac = mac(addr); this.owner = owner; }
    }

    private void connect(long addr) {
        Conn c = conns.get(addr);
        if (c != null) {
            if (c.ready) sendConn(requester, addr, true, c.mtu, 0);
            return; // still connecting: the answer comes when it is done
        }
        if (conns.size() >= limit) { sendConn(requester, addr, false, 0, NO_RESOURCES); return; }
        BluetoothManager bm = (BluetoothManager) ctx.getSystemService(Context.BLUETOOTH_SERVICE);
        BluetoothAdapter ad = bm == null ? null : bm.getAdapter();
        if (ad == null || !ad.isEnabled()) { sendConn(requester, addr, false, 0, GATT_ERROR); return; }
        c = new Conn(addr, requester);
        conns.put(addr, c);
        sendFree();
        final Conn cc = c;
        try {
            BluetoothDevice dev = ad.getRemoteDevice(c.mac);
            c.gatt = dev.connectGatt(ctx, false, callback(cc), BluetoothDevice.TRANSPORT_LE);
            if (c.gatt == null) finish(c, GATT_ERROR);
            else Log.i(PanelService.TAG, "gatt: connecting " + c.mac);
        } catch (Exception e) {
            Log.w(PanelService.TAG, "gatt connect", e);
            finish(c, GATT_ERROR);
        }
    }

    private void disconnect(long addr) {
        Conn c = conns.get(addr);
        if (c == null) { sendConn(requester, addr, false, 0, 0); return; }
        if (!c.connected || c.gatt == null) { if (c.gatt != null) c.gatt.disconnect(); finish(c, 0); return; }
        c.gatt.disconnect(); // finish() runs from the callback
        h.postDelayed(() -> { if (conns.get(addr) == c) finish(c, 0); }, 5000);
    }

    /** Connection over (or never made): close, tell Home Assistant, fail what was pending. */
    private void finish(Conn c, int status) {
        if (conns.get(c.addr) != c) return;
        conns.remove(c.addr);
        try { if (c.gatt != null) c.gatt.close(); } catch (Exception ignored) { }
        if (c.current != null) error(c.owner, c.addr, c.current.handle, NOT_CONNECTED);
        for (Op o : c.queue) error(c.owner, c.addr, o.handle, NOT_CONNECTED);
        c.queue.clear();
        c.current = null;
        sendConn(c.owner, c.addr, false, 0, status);
        sendFree();
        Log.i(PanelService.TAG, "gatt: " + c.mac + " closed (" + status + ")");
    }

    private BluetoothGattCallback callback(Conn c) {
        return new BluetoothGattCallback() {
            @Override public void onConnectionStateChange(BluetoothGatt g, int status, int state) {
                h.post(() -> {
                    if (state == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                        c.connected = true;
                        if (!g.requestMtu(517)) discover(c);
                    } else if (state == BluetoothProfile.STATE_DISCONNECTED) {
                        finish(c, status == BluetoothGatt.GATT_SUCCESS ? 0 : status);
                    }
                });
            }

            @Override public void onMtuChanged(BluetoothGatt g, int mtu, int status) {
                h.post(() -> {
                    if (status == BluetoothGatt.GATT_SUCCESS) c.mtu = mtu;
                    discover(c);
                });
            }

            @Override public void onServicesDiscovered(BluetoothGatt g, int status) {
                h.post(() -> {
                    if (status != BluetoothGatt.GATT_SUCCESS) { g.disconnect(); finish(c, status); return; }
                    index(c);
                    c.ready = true;
                    sendConn(c.owner, c.addr, true, c.mtu, 0);
                    Log.i(PanelService.TAG, "gatt: " + c.mac + " ready, " + g.getServices().size() + " services, mtu " + c.mtu);
                });
            }

            @Override public void onCharacteristicRead(BluetoothGatt g, BluetoothGattCharacteristic ch, int status) {
                final byte[] v = ch.getValue();
                h.post(() -> complete(c, READ, ch.getInstanceId(), status, v));
            }

            @Override public void onCharacteristicWrite(BluetoothGatt g, BluetoothGattCharacteristic ch, int status) {
                h.post(() -> complete(c, WRITE, ch.getInstanceId(), status, null));
            }

            @Override public void onDescriptorRead(BluetoothGatt g, BluetoothGattDescriptor d, int status) {
                final byte[] v = d.getValue();
                h.post(() -> complete(c, READ_DESC, c.current != null ? c.current.handle : -1, status, v));
            }

            @Override public void onDescriptorWrite(BluetoothGatt g, BluetoothGattDescriptor d, int status) {
                h.post(() -> complete(c, WRITE_DESC, c.current != null ? c.current.handle : -1, status, null));
            }

            @Override public void onCharacteristicChanged(BluetoothGatt g, BluetoothGattCharacteristic ch) {
                final byte[] v = ch.getValue();
                final int handle = ch.getInstanceId();
                h.post(() -> send(c.owner, NOTIFY_DATA, new Proto().uintForced(1, c.addr).uintForced(2, handle)
                        .bytes(3, v == null ? new byte[0] : v).toBytes()));
            }
        };
    }

    private void discover(Conn c) {
        if (c.discovering || c.gatt == null) return;
        c.discovering = true;
        if (!c.gatt.discoverServices()) { c.gatt.disconnect(); finish(c, GATT_ERROR); }
    }

    private void index(Conn c) {
        c.chars.clear();
        c.descs.clear();
        for (BluetoothGattService s : c.gatt.getServices()) {
            for (BluetoothGattCharacteristic ch : s.getCharacteristics()) {
                c.chars.put(ch.getInstanceId(), ch);
                List<BluetoothGattDescriptor> ds = ch.getDescriptors();
                for (int i = 0; i < ds.size(); i++) c.descs.put(descHandle(ds.get(i), ch, i), ds.get(i));
            }
        }
    }

    // ---------------------------------------------------------------- operations

    private final class Op {
        final int type, handle;
        final byte[] msg;
        Runnable timeout;
        long started;

        Op(int type, int handle, byte[] msg) { this.type = type; this.handle = handle; this.msg = msg; }
    }

    private void enqueue(Conn c, Op op) {
        c.queue.add(op);
        if (c.current == null) next(c);
    }

    private void next(Conn c) {
        while (c.current == null && !c.queue.isEmpty()) {
            Op op = c.queue.poll();
            if (start(c, op)) {
                c.current = op;
                op.started = android.os.SystemClock.uptimeMillis();
                op.timeout = new Runnable() { @Override public void run() {
                    if (c.current != op) return;
                    // Android is pairing (a "pair with...?" notification waits on the panel): give
                    // someone time to accept it before giving up.
                    if (c.gatt != null && c.gatt.getDevice().getBondState() == BluetoothDevice.BOND_BONDING
                            && android.os.SystemClock.uptimeMillis() - op.started < BONDING_MAX_MS) {
                        h.postDelayed(this, 2000);
                        return;
                    }
                    // No answer: Android keeps the link "busy" (an operation it is retrying with
                    // authentication, say) and refuses everything after it. Report the error and drop
                    // the connection, so Home Assistant can connect again cleanly.
                    Log.w(PanelService.TAG, "gatt: " + c.mac + " op " + op.type + " on " + op.handle + " timed out, disconnecting");
                    error(c.owner, c.addr, op.handle, GATT_ERROR);
                    c.current = null;
                    if (c.gatt != null) c.gatt.disconnect();
                    h.postDelayed(() -> { if (conns.get(c.addr) == c) finish(c, GATT_ERROR); }, 3000);
                } };
                h.postDelayed(op.timeout, OP_TIMEOUT_MS);
            }
        }
    }

    /** Starts an operation; false (after sending the error) when it could not start. */
    private boolean start(Conn c, Op op) {
        BluetoothGatt g = c.gatt;
        boolean ok;
        switch (op.type) {
            case READ: {
                BluetoothGattCharacteristic ch = c.chars.get(op.handle);
                if (ch == null) { error(c.owner, c.addr, op.handle, BAD_HANDLE); return false; }
                ok = g.readCharacteristic(ch);
                break;
            }
            case WRITE: {
                BluetoothGattCharacteristic ch = c.chars.get(op.handle);
                if (ch == null) { error(c.owner, c.addr, op.handle, BAD_HANDLE); return false; }
                boolean response = Proto.field(op.msg, 3, 0) != 0;
                ch.setWriteType(response ? BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                        : BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE);
                ch.setValue(Proto.bytesField(op.msg, 4));
                ok = g.writeCharacteristic(ch);
                break;
            }
            case READ_DESC: {
                BluetoothGattDescriptor d = c.descs.get(op.handle);
                if (d == null) { error(c.owner, c.addr, op.handle, BAD_HANDLE); return false; }
                ok = g.readDescriptor(d);
                break;
            }
            case WRITE_DESC: {
                BluetoothGattDescriptor d = c.descs.get(op.handle);
                if (d == null) { error(c.owner, c.addr, op.handle, BAD_HANDLE); return false; }
                d.setValue(Proto.bytesField(op.msg, 3));
                ok = g.writeDescriptor(d);
                break;
            }
            default:
                return false;
        }
        if (!ok) {
            Log.w(PanelService.TAG, "gatt: " + c.mac + " op " + op.type + " on " + op.handle + " refused by Android");
            error(c.owner, c.addr, op.handle, GATT_ERROR);
        }
        return ok;
    }

    private void complete(Conn c, int type, int handle, int status, byte[] value) {
        Op op = c.current;
        if (op == null || op.type != type) return; // late callback after a timeout
        h.removeCallbacks(op.timeout);
        c.current = null;
        if (status != BluetoothGatt.GATT_SUCCESS) {
            Log.w(PanelService.TAG, "gatt: " + c.mac + " op " + type + " on " + op.handle + " status " + status);
            error(c.owner, c.addr, op.handle, status);
        }
        else if (type == READ || type == READ_DESC)
            send(c.owner, READ_RESP, new Proto().uintForced(1, c.addr).uintForced(2, op.handle)
                    .bytes(3, value == null ? new byte[0] : value).toBytes());
        else if (type == WRITE_DESC || Proto.field(op.msg, 3, 0) != 0) // writes without response: no answer
            send(c.owner, WRITE_RESP, new Proto().uintForced(1, c.addr).uintForced(2, op.handle).toBytes());
        next(c);
    }

    // ---------------------------------------------------------------- pairing, cache

    private void pair(long addr) {
        BluetoothDevice d = device(addr);
        if (d == null) { send(requester, PAIR_RESP, new Proto().uintForced(1, addr).uint(3, GATT_ERROR).toBytes()); return; }
        if (d.getBondState() == BluetoothDevice.BOND_BONDED) {
            send(requester, PAIR_RESP, new Proto().uintForced(1, addr).bool(2, true).toBytes());
            return;
        }
        pairing.put(addr, requester);
        if (!d.createBond()) {
            pairing.remove(addr);
            send(requester, PAIR_RESP, new Proto().uintForced(1, addr).uint(3, GATT_ERROR).toBytes());
        }
    }

    private void unpair(long addr) {
        BluetoothDevice d = device(addr);
        boolean ok = false;
        if (d != null) {
            if (d.getBondState() == BluetoothDevice.BOND_NONE) ok = true;
            else try {
                Method m = d.getClass().getMethod("removeBond");
                ok = (Boolean) m.invoke(d);
            } catch (Exception e) { Log.w(PanelService.TAG, "removeBond", e); }
        }
        send(requester, UNPAIR_RESP, new Proto().uintForced(1, addr).bool(2, ok).uint(3, ok ? 0 : GATT_ERROR).toBytes());
    }

    private void clearCache(long addr) {
        Conn c = conns.get(addr);
        boolean ok = true;
        if (c != null && c.gatt != null) {
            try {
                Method m = c.gatt.getClass().getMethod("refresh");
                ok = (Boolean) m.invoke(c.gatt);
            } catch (Exception e) { ok = false; Log.w(PanelService.TAG, "gatt refresh", e); }
        }
        send(requester, CLEAR_RESP, new Proto().uintForced(1, addr).bool(2, ok).uint(3, ok ? 0 : GATT_ERROR).toBytes());
    }

    // ---------------------------------------------------------------- messages

    private byte[] service(Conn c, BluetoothGattService s) {
        Proto p = new Proto().packed(1, hi(s.getUuid()), lo(s.getUuid())).uintForced(2, s.getInstanceId());
        for (BluetoothGattCharacteristic ch : s.getCharacteristics()) {
            Proto pc = new Proto().packed(1, hi(ch.getUuid()), lo(ch.getUuid()))
                    .uintForced(2, ch.getInstanceId()).uint(3, ch.getProperties());
            List<BluetoothGattDescriptor> ds = ch.getDescriptors();
            for (int i = 0; i < ds.size(); i++) {
                BluetoothGattDescriptor d = ds.get(i);
                pc.bytes(4, new Proto().packed(1, hi(d.getUuid()), lo(d.getUuid()))
                        .uintForced(2, descHandle(d, ch, i)).toBytes());
            }
            p.bytes(3, pc.toBytes());
        }
        return p.toBytes();
    }

    private void sendConn(Object to, long addr, boolean connected, int mtu, int error) {
        send(to, CONN_RESP, new Proto().uintForced(1, addr).bool(2, connected).uint(3, mtu).uint(4, error).toBytes());
    }

    private void sendFree() {
        if (freeSubscribers.isEmpty()) return;
        long[] allocated = new long[conns.size()];
        int i = 0;
        for (long a : conns.keySet()) allocated[i++] = a;
        Proto p = new Proto().uint(1, Math.max(0, limit - conns.size())).uint(2, limit);
        if (allocated.length > 0) p.packed(3, allocated);
        byte[] b = p.toBytes();
        for (Object to : freeSubscribers) send(to, FREE_RESP, b);
    }

    private void error(Object to, long addr, int handle, int code) {
        send(to, ERROR_RESP, new Proto().uintForced(1, addr).uintForced(2, Math.max(0, handle)).uint(3, code).toBytes());
    }

    private void send(Object to, int type, byte[] payload) { if (to != null) out.send(to, type, payload); }

    // ---------------------------------------------------------------- helpers

    private BluetoothDevice device(long addr) {
        BluetoothManager bm = (BluetoothManager) ctx.getSystemService(Context.BLUETOOTH_SERVICE);
        BluetoothAdapter ad = bm == null ? null : bm.getAdapter();
        return ad == null ? null : ad.getRemoteDevice(mac(addr));
    }

    private static Method descInstanceMethod;
    private static Field descInstanceField;
    private static boolean descReflectTried;

    /** A descriptor's ATT handle: Android keeps it in a hidden field. */
    static int descHandle(BluetoothGattDescriptor d, BluetoothGattCharacteristic ch, int index) {
        if (!descReflectTried) {
            descReflectTried = true;
            try {
                descInstanceMethod = BluetoothGattDescriptor.class.getDeclaredMethod("getInstanceId");
                descInstanceMethod.setAccessible(true);
            } catch (Throwable t) {
                try {
                    descInstanceField = BluetoothGattDescriptor.class.getDeclaredField("mInstance");
                    descInstanceField.setAccessible(true);
                } catch (Throwable t2) {
                    Log.w(PanelService.TAG, "descriptor handles: using value handle + 1 + index");
                }
            }
        }
        try {
            if (descInstanceMethod != null) return (Integer) descInstanceMethod.invoke(d);
            if (descInstanceField != null) return descInstanceField.getInt(d);
        } catch (Throwable ignored) { }
        return ch.getInstanceId() + 1 + index;
    }

    static long addr(String mac) { return Long.parseLong(mac.replace(":", ""), 16); }

    static String mac(long a) {
        StringBuilder s = new StringBuilder();
        for (int i = 5; i >= 0; i--) {
            s.append(String.format("%02X", (a >> (8 * i)) & 0xff));
            if (i > 0) s.append(':');
        }
        return s.toString();
    }

    private static long hi(UUID u) { return u.getMostSignificantBits(); }

    private static long lo(UUID u) { return u.getLeastSignificantBits(); }
}
