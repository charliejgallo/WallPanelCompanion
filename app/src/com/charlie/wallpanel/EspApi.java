package com.charlie.wallpanel;

import android.content.Context;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.util.Log;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * A minimal ESPHome native API server (plaintext) that makes the tablet a passive Bluetooth
 * proxy for Home Assistant, like an ESP32 running bluetooth_proxy: HA adds it with the ESPHome
 * integration and receives raw BLE advertisements from it. No entities, no GATT connections.
 *
 * Framing (plaintext): 0x00, varint payload length, varint message type, payload (protobuf).
 * Message ids and fields follow esphome/components/api/api.proto.
 */
final class EspApi {
    // message types (api.proto)
    private static final int HELLO_REQ = 1, HELLO_RESP = 2, AUTH_REQ = 3, AUTH_RESP = 4, DISCONNECT_REQ = 5, DISCONNECT_RESP = 6,
            PING_REQ = 7, PING_RESP = 8, DEVICE_INFO_REQ = 9, DEVICE_INFO_RESP = 10,
            LIST_ENTITIES_REQ = 11, LIST_ENTITIES_DONE = 19, SUBSCRIBE_BLE_ADV = 66,
            UNSUBSCRIBE_BLE_ADV = 87, BLE_RAW_ADVS = 93;
    // BluetoothProxyFeature: PASSIVE_SCAN | RAW_ADVERTISEMENTS
    private static final int PROXY_FEATURES = 1 | 32;
    // Answer as API 1.14: clients then read the proxy flags from DeviceInfoResponse and do not
    // ask for DeviceCapabilities (1.15+).
    private static final int API_MAJOR = 1, API_MINOR = 14;
    static final String ESPHOME_VERSION = "2026.11.0";

    interface Listener { void onApiState(String state); }

    private final Context ctx;
    private final int port;
    private final String name, friendly, mac, btMac, model;
    private final Listener l;
    private final List<Client> clients = new CopyOnWriteArrayList<>();
    private volatile boolean running;
    private ServerSocket server;
    private NsdManager.RegistrationListener nsdReg;

    EspApi(Context ctx, int port, String name, String friendly, String mac, String btMac, String model, Listener l) {
        this.ctx = ctx; this.port = port; this.name = name; this.friendly = friendly;
        this.mac = mac; this.btMac = btMac; this.model = model; this.l = l;
    }

    void start() {
        running = true;
        new Thread(this::acceptLoop, "esphome-api").start();
        advertise();
    }

    void stop() {
        running = false;
        try { if (server != null) server.close(); } catch (IOException ignored) { }
        for (Client c : clients) c.close();
        if (nsdReg != null) {
            try { ((NsdManager) ctx.getSystemService(Context.NSD_SERVICE)).unregisterService(nsdReg); }
            catch (Exception ignored) { }
            nsdReg = null;
        }
    }

    int subscribers() {
        int n = 0;
        for (Client c : clients) if (c.bleSubscribed) n++;
        return n;
    }

    String clientsDescription() {
        StringBuilder s = new StringBuilder();
        for (Client c : clients) {
            if (s.length() > 0) s.append(", ");
            s.append(c.peer).append(c.bleSubscribed ? " (BLE)" : "");
        }
        return s.length() == 0 ? "-" : s.toString();
    }

    /** Sends a batch of encoded BluetoothLERawAdvertisement messages to every subscribed client. */
    void sendAdvertisements(List<byte[]> ads) {
        if (ads.isEmpty()) return;
        Proto p = new Proto();
        for (byte[] a : ads) p.bytes(1, a);
        byte[] payload = p.toBytes();
        for (Client c : clients) if (c.bleSubscribed) c.send(BLE_RAW_ADVS, payload);
    }

    private void acceptLoop() {
        while (running) {
            try (ServerSocket ss = new ServerSocket(port)) {
                server = ss;
                l.onApiState("listening on " + port);
                while (running) {
                    Socket s = ss.accept();
                    Client c = new Client(s);
                    clients.add(c);
                    new Thread(c, "esphome-client").start();
                }
            } catch (IOException e) {
                if (running) {
                    l.onApiState("error: " + e.getMessage());
                    try { Thread.sleep(5000); } catch (InterruptedException ignored) { return; }
                }
            }
        }
    }

    /** mDNS: _esphomelib._tcp, so Home Assistant discovers it like any ESPHome device. */
    private void advertise() {
        try {
            NsdServiceInfo si = new NsdServiceInfo();
            si.setServiceName(name);
            si.setServiceType("_esphomelib._tcp");
            si.setPort(port);
            si.setAttribute("mac", mac.replace(":", "").toLowerCase());
            si.setAttribute("version", ESPHOME_VERSION);
            si.setAttribute("friendly_name", friendly);
            si.setAttribute("platform", "Android");
            si.setAttribute("board", model);
            si.setAttribute("network", "ethernet");
            si.setAttribute("project_name", "charlie.wall_panel_companion");
            si.setAttribute("project_version", BuildInfo.VERSION);
            nsdReg = new NsdManager.RegistrationListener() {
                @Override public void onRegistrationFailed(NsdServiceInfo s, int e) { Log.w(PanelService.TAG, "mDNS failed " + e); }
                @Override public void onUnregistrationFailed(NsdServiceInfo s, int e) { }
                @Override public void onServiceRegistered(NsdServiceInfo s) { Log.i(PanelService.TAG, "mDNS " + s.getServiceName()); }
                @Override public void onServiceUnregistered(NsdServiceInfo s) { }
            };
            ((NsdManager) ctx.getSystemService(Context.NSD_SERVICE))
                    .registerService(si, NsdManager.PROTOCOL_DNS_SD, nsdReg);
        } catch (Exception e) {
            Log.w(PanelService.TAG, "mDNS", e);
        }
    }

    private final class Client implements Runnable {
        final Socket s;
        final String peer;
        OutputStream out;
        volatile boolean bleSubscribed;

        Client(Socket s) {
            this.s = s;
            this.peer = s.getInetAddress().getHostAddress();
        }

        @Override public void run() {
            try {
                s.setTcpNoDelay(true);
                s.setSoTimeout(90_000); // HA pings every ~20 s
                out = s.getOutputStream();
                InputStream in = new BufferedInputStream(s.getInputStream());
                while (running) {
                    int ind = in.read();
                    if (ind < 0) break;
                    if (ind != 0) { // 0x01 = Noise: encryption is not supported
                        Log.w(PanelService.TAG, peer + ": encrypted connection refused (no key configured)");
                        break;
                    }
                    int len = (int) Proto.readVarint(in);
                    int type = (int) Proto.readVarint(in);
                    if (len < 0 || len > 65536) break;
                    byte[] msg = new byte[len];
                    int r = 0;
                    while (r < len) {
                        int n = in.read(msg, r, len - r);
                        if (n < 0) throw new IOException("closed");
                        r += n;
                    }
                    if (!handle(type, msg)) break;
                }
            } catch (SocketTimeoutException e) {
                Log.i(PanelService.TAG, peer + ": timeout");
            } catch (IOException ignored) {
            } finally {
                close();
            }
        }

        private boolean handle(int type, byte[] msg) {
            switch (type) {
                case HELLO_REQ:
                    send(HELLO_RESP, new Proto().uintForced(1, API_MAJOR).uintForced(2, API_MINOR)
                            .str(3, "Wall Panel Companion " + BuildInfo.VERSION).str(4, name).toBytes());
                    l.onApiState("client " + peer);
                    return true;
                case AUTH_REQ: // older clients (before ESPHome 2026.1) still log in: no password
                    send(AUTH_RESP, new byte[0]);
                    return true;
                case DEVICE_INFO_REQ:
                    send(DEVICE_INFO_RESP, new Proto()
                            .str(2, name).str(3, mac).str(4, ESPHOME_VERSION).str(5, BuildInfo.VERSION)
                            .str(6, model).str(8, "charlie.wall_panel_companion").str(9, BuildInfo.VERSION)
                            .str(12, "Android").str(13, friendly)
                            .uint(15, PROXY_FEATURES).str(18, btMac).toBytes());
                    return true;
                case LIST_ENTITIES_REQ:
                    send(LIST_ENTITIES_DONE, new byte[0]);
                    return true;
                case PING_REQ:
                    send(PING_RESP, new byte[0]);
                    return true;
                case SUBSCRIBE_BLE_ADV:
                    bleSubscribed = true; // flags=1 (raw) is the only kind we send
                    l.onApiState("streaming to " + peer);
                    return true;
                case UNSUBSCRIBE_BLE_ADV:
                    bleSubscribed = false;
                    return true;
                case DISCONNECT_REQ:
                    send(DISCONNECT_RESP, new byte[0]);
                    return false;
                default:
                    return true; // subscribe states/logs/services/HA states, ping responses...: nothing to do
            }
        }

        synchronized void send(int type, byte[] payload) {
            if (out == null) return;
            ByteArrayOutputStream f = new ByteArrayOutputStream(payload.length + 8);
            f.write(0);
            Proto.varint(f, payload.length);
            Proto.varint(f, type);
            f.write(payload, 0, payload.length);
            try {
                out.write(f.toByteArray());
                out.flush();
            } catch (IOException e) {
                close();
            }
        }

        void close() {
            bleSubscribed = false;
            out = null;
            try { s.close(); } catch (IOException ignored) { }
            if (clients.remove(this)) l.onApiState(clients.isEmpty() ? "listening on " + port : "client " + clientsDescription());
        }
    }
}
