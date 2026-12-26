package com.charlie.wallpanel;

import android.content.Context;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.util.Log;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * A minimal ESPHome native API server that makes the panel a Bluetooth proxy for Home Assistant,
 * like an ESP32 running bluetooth_proxy: HA adds it with the ESPHome integration, receives raw BLE
 * advertisements from it and, with active connections on, connects to BLE devices through it.
 *
 * Two transports, as ESPHome has:
 * - plaintext: 0x00, varint length, varint message type, protobuf payload;
 * - Noise (when an encryption key is set): frames of 0x01 + 16-bit length; a hello, the
 *   Noise_NNpsk0_25519_ChaChaPoly_SHA256 handshake, then each message encrypted as
 *   type(16) + length(16) + payload.
 * Message ids and fields follow esphome/components/api/api.proto.
 */
final class EspApi {
    // message types (api.proto)
    private static final int HELLO_REQ = 1, HELLO_RESP = 2, AUTH_REQ = 3, AUTH_RESP = 4, DISCONNECT_REQ = 5,
            DISCONNECT_RESP = 6, PING_REQ = 7, PING_RESP = 8, DEVICE_INFO_REQ = 9, DEVICE_INFO_RESP = 10,
            LIST_ENTITIES_REQ = 11, LIST_ENTITIES_DONE = 19, SUBSCRIBE_STATES = 20, SUBSCRIBE_BLE_ADV = 66,
            LIST_MEDIA_PLAYER = 63, MEDIA_PLAYER_STATE = 64, MEDIA_PLAYER_COMMAND = 65,
            UNSUBSCRIBE_BLE_ADV = 87, BLE_RAW_ADVS = 93;
    // BluetoothProxyFeature
    private static final int PASSIVE_SCAN = 1, ACTIVE_CONNECTIONS = 2, REMOTE_CACHING = 4, PAIRING = 8,
            CACHE_CLEARING = 16, RAW_ADVERTISEMENTS = 32;
    // Answer as API 1.14: clients then read the proxy flags from DeviceInfoResponse and do not
    // ask for DeviceCapabilities (1.15+).
    private static final int API_MAJOR = 1, API_MINOR = 14;
    private static final int PING_AFTER_MS = 30_000, MAX_SILENCES = 3; // a dead client is dropped at 90 s
    static final String ESPHOME_VERSION = "2026.11.0";
    private static final byte[] PROLOGUE = "NoiseAPIInit".getBytes(StandardCharsets.US_ASCII);

    interface Listener { void onApiState(String state); }

    private final Context ctx;
    private final int port;
    private final String name, friendly, mac, btMac, model;
    private final byte[] psk;           // null = plaintext
    private final boolean allowPlain;   // with a key: still accept plaintext clients
    private final GattProxy gatt;       // null = passive proxy
    private final Speaker speaker;      // null = no media player entity
    private final String speakerName;
    private static final int KEY_SPEAKER = 0x53504b31; // entity key ("SPK1")
    // HA media player features: PAUSE, VOLUME_SET, VOLUME_MUTE, PLAY_MEDIA, VOLUME_STEP, STOP, PLAY,
    // BROWSE_MEDIA, MEDIA_ANNOUNCE
    private static final int SPEAKER_FEATURES = 1 | 4 | 8 | 512 | 1024 | 4096 | 16384 | 131072 | 1048576;
    private final Listener l;
    private final List<Client> clients = new CopyOnWriteArrayList<>();
    private final SecureRandom rnd = new SecureRandom();
    private volatile boolean running;
    private ServerSocket server;
    private NsdManager.RegistrationListener nsdReg;

    EspApi(Context ctx, int port, String name, String friendly, String mac, String btMac, String model,
           byte[] psk, boolean allowPlain, boolean active, Speaker speaker, String speakerName, Listener l) {
        this.ctx = ctx; this.port = port; this.name = name; this.friendly = friendly;
        this.mac = mac; this.btMac = btMac; this.model = model; this.l = l;
        this.psk = psk;
        this.speaker = speaker;
        this.speakerName = speakerName;
        this.allowPlain = psk == null || allowPlain;
        this.gatt = active ? new GattProxy(ctx, (to, type, payload) -> ((Client) to).send(type, payload)) : null;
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
        if (gatt != null) gatt.shutdown();
        if (nsdReg != null) {
            try { ((NsdManager) ctx.getSystemService(Context.NSD_SERVICE)).unregisterService(nsdReg); }
            catch (Exception ignored) { }
            nsdReg = null;
        }
    }

    boolean encrypted() { return psk != null; }

    String clientsDescription() {
        StringBuilder s = new StringBuilder();
        for (Client c : clients) {
            if (s.length() > 0) s.append(", ");
            s.append(c.peer).append(c.noise != null ? " (noise)" : "").append(c.bleSubscribed ? " (BLE)" : "");
        }
        return s.length() == 0 ? "-" : s.toString();
    }

    String gattDescription() { return gatt == null ? "off" : gatt.describe(); }

    void setGattLimit(int n) { if (gatt != null) gatt.setLimit(n); }

    private int features() {
        int f = PASSIVE_SCAN | RAW_ADVERTISEMENTS;
        if (gatt != null) f |= ACTIVE_CONNECTIONS | REMOTE_CACHING | PAIRING | CACHE_CLEARING;
        return f;
    }

    /** The speaker's state, to every client that subscribed to states. */
    void pushSpeakerState() {
        if (speaker == null) return;
        byte[] p = speakerState();
        for (Client c : clients) if (c.statesSubscribed) c.send(MEDIA_PLAYER_STATE, p);
    }

    private byte[] speakerState() {
        // an announcement is reported as playing, as ESPHome does (Home Assistant has no "announcing")
        int st = speaker.state() == Speaker.ANNOUNCING ? Speaker.PLAYING : speaker.state();
        return new Proto().fixed32(1, KEY_SPEAKER).uint(2, st).float32(3, speaker.volume())
                .bool(4, speaker.muted()).toBytes();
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
                l.onApiState("listening on " + port + (psk != null ? " (encrypted)" : ""));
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
            si.setAttribute("mac", macHex());
            si.setAttribute("version", ESPHOME_VERSION);
            si.setAttribute("friendly_name", friendly);
            si.setAttribute("platform", "Android");
            si.setAttribute("board", model);
            si.setAttribute("network", "ethernet");
            si.setAttribute("project_name", "charlie.wall_panel_companion");
            si.setAttribute("project_version", BuildInfo.VERSION);
            if (psk != null) si.setAttribute("api_encryption", Noise.PROTOCOL);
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

    private String macHex() { return mac.replace(":", "").toLowerCase(); }

    private final class Client implements Runnable {
        final Socket s;
        final String peer;
        OutputStream out;
        InputStream in;
        Noise.CipherState rx, noise; // noise != null: encrypted connection (noise = our sending cipher)
        volatile boolean bleSubscribed, ready, statesSubscribed;

        Client(Socket s) {
            this.s = s;
            this.peer = s.getInetAddress().getHostAddress();
        }

        @Override public void run() {
            try {
                s.setTcpNoDelay(true);
                s.setSoTimeout(PING_AFTER_MS);
                out = s.getOutputStream();
                in = new BufferedInputStream(new KeepAlive(s.getInputStream()));
                int ind = in.read();
                if (ind == 0x00) {
                    if (!allowPlain) {
                        // what an encrypted ESPHome device answers: a Noise frame, so the client asks for the key
                        rawFrame(concat(new byte[]{1}, "Bad indicator byte".getBytes(StandardCharsets.US_ASCII)));
                        Log.i(PanelService.TAG, peer + ": plaintext refused, encryption key required");
                        return;
                    }
                    plaintextLoop();
                } else if (ind == 0x01) {
                    if (psk == null) {
                        out.write(new byte[]{0, 0, 0}); // "the device is using plaintext"
                        out.flush();
                        Log.i(PanelService.TAG, peer + ": encrypted connection refused, no key configured");
                        return;
                    }
                    noiseHandshake();
                    noiseLoop();
                }
            } catch (SocketTimeoutException e) {
                Log.i(PanelService.TAG, peer + ": timeout");
            } catch (IOException | GeneralSecurityException ignored) {
            } catch (RuntimeException e) { // whatever a client sends must not take the app down
                Log.w(PanelService.TAG, peer + ": bad message", e);
            } finally {
                close();
            }
        }

        /**
         * Pings the client after PING_AFTER_MS without hearing from it, and gives up (the timeout
         * goes on to run()) after MAX_SILENCES of them. Home Assistant only pings a device it hears
         * nothing from, and this one streams advertisements all the time: its silence is normal.
         * The ping goes from its own thread, so that a write stuck on a dead client cannot keep the
         * reader from timing out, which is what closes the socket and frees that write.
         */
        private final class KeepAlive extends FilterInputStream {
            KeepAlive(InputStream in) { super(in); }

            @Override public int read(byte[] b, int off, int len) throws IOException {
                for (int silences = 1; ; silences++) {
                    try {
                        return super.read(b, off, len);
                    } catch (SocketTimeoutException e) {
                        if (silences >= MAX_SILENCES) throw e;
                        if (ready) new Thread(() -> send(PING_REQ, new byte[0]), "esphome-ping").start();
                    }
                }
            }
        }

        // ---------------------------------------------------------------- plaintext

        private void plaintextLoop() throws IOException {
            boolean first = true;
            while (running) {
                if (!first) {
                    int ind = in.read();
                    if (ind != 0) return;
                }
                first = false;
                int len = (int) Proto.readVarint(in);
                int type = (int) Proto.readVarint(in);
                if (len < 0 || len > 65536) return;
                if (!handle(type, readFully(len))) return;
            }
        }

        // ---------------------------------------------------------------- Noise

        private void noiseHandshake() throws IOException, GeneralSecurityException {
            byte[] hello = readNoiseFrame(true);          // indicator already read
            byte[] prologue = new byte[PROLOGUE.length + 2 + hello.length];
            System.arraycopy(PROLOGUE, 0, prologue, 0, PROLOGUE.length);
            prologue[PROLOGUE.length] = (byte) (hello.length >> 8);
            prologue[PROLOGUE.length + 1] = (byte) hello.length;
            System.arraycopy(hello, 0, prologue, PROLOGUE.length + 2, hello.length);
            Noise n = new Noise(psk, prologue);

            // server hello: protocol 0x01, name\0, mac\0
            byte[] nm = name.getBytes(StandardCharsets.UTF_8), mc = macHex().getBytes(StandardCharsets.US_ASCII);
            byte[] sh = new byte[1 + nm.length + 1 + mc.length + 1];
            sh[0] = 1;
            System.arraycopy(nm, 0, sh, 1, nm.length);
            System.arraycopy(mc, 0, sh, 2 + nm.length, mc.length);
            rawFrame(sh);

            byte[] hs = readNoiseFrame(false);
            if (hs.length == 0 || hs[0] != 0) {
                rawFrame(concat(new byte[]{1}, "Bad handshake error byte".getBytes(StandardCharsets.US_ASCII)));
                throw new IOException("bad handshake");
            }
            try {
                n.readMessage1(java.util.Arrays.copyOfRange(hs, 1, hs.length));
            } catch (GeneralSecurityException e) {
                rawFrame(concat(new byte[]{1}, "Handshake MAC failure".getBytes(StandardCharsets.US_ASCII)));
                Log.i(PanelService.TAG, peer + ": wrong encryption key");
                throw e;
            }
            rawFrame(concat(new byte[]{0}, n.writeMessage2(new byte[0], rnd)));
            Noise.CipherState[] cs = n.split();
            rx = cs[0];
            synchronized (this) { noise = cs[1]; }
        }

        private void noiseLoop() throws IOException, GeneralSecurityException {
            while (running) {
                byte[] frame = readNoiseFrame(false);
                byte[] m = rx.decrypt(null, frame);
                if (m.length < 4) return;
                int type = ((m[0] & 0xff) << 8) | (m[1] & 0xff);
                int len = ((m[2] & 0xff) << 8) | (m[3] & 0xff);
                if (len > m.length - 4) return;
                if (!handle(type, java.util.Arrays.copyOfRange(m, 4, 4 + len))) return;
            }
        }

        /** A 0x01 frame; skipIndicator when the first byte was already read. */
        private byte[] readNoiseFrame(boolean skipIndicator) throws IOException {
            if (!skipIndicator && in.read() != 0x01) throw new IOException("bad indicator");
            int hi = in.read(), lo = in.read();
            if (hi < 0 || lo < 0) throw new IOException("closed");
            return readFully((hi << 8) | lo);
        }

        private synchronized void rawFrame(byte[] data) throws IOException {
            final OutputStream o = out;
            if (o == null) throw new IOException("closed");
            byte[] f = new byte[3 + data.length];
            f[0] = 1;
            f[1] = (byte) (data.length >> 8);
            f[2] = (byte) data.length;
            System.arraycopy(data, 0, f, 3, data.length);
            o.write(f);
            o.flush();
        }

        // ---------------------------------------------------------------- messages

        private boolean handle(int type, byte[] msg) {
            switch (type) {
                case HELLO_REQ:
                    send(HELLO_RESP, new Proto().uintForced(1, API_MAJOR).uintForced(2, API_MINOR)
                            .str(3, "Wall Panel Companion " + BuildInfo.VERSION).str(4, name).toBytes());
                    ready = true;
                    l.onApiState("client " + peer + (noise != null ? " (encrypted)" : ""));
                    return true;
                case AUTH_REQ: // older clients (before ESPHome 2026.1) still log in: no password
                    send(AUTH_RESP, new byte[0]);
                    return true;
                case DEVICE_INFO_REQ:
                    send(DEVICE_INFO_RESP, new Proto()
                            .str(2, name).str(3, mac).str(4, ESPHOME_VERSION).str(5, BuildInfo.VERSION)
                            .str(6, model).str(8, "charlie.wall_panel_companion").str(9, BuildInfo.VERSION)
                            .str(12, "Android").str(13, friendly)
                            .uint(15, features()).str(18, btMac).toBytes());
                    return true;
                case LIST_ENTITIES_REQ:
                    if (speaker != null) {
                        // HA converts what it plays to these (its ffmpeg proxy): MP3, which Android plays
                        byte[] def = new Proto().str(1, "mp3").uint(2, 48000).uint(3, 2).toBytes();
                        byte[] ann = new Proto().str(1, "mp3").uint(2, 22050).uint(3, 1).uint(4, 1).toBytes();
                        send(LIST_MEDIA_PLAYER, new Proto().str(1, "speaker").fixed32(2, KEY_SPEAKER)
                                .bytes(3, speakerName.getBytes(StandardCharsets.UTF_8)).str(5, "mdi:speaker")
                                .bytes(9, def).bytes(9, ann).uint(11, SPEAKER_FEATURES).toBytes());
                    }
                    send(LIST_ENTITIES_DONE, new byte[0]);
                    return true;
                case SUBSCRIBE_STATES:
                    statesSubscribed = true;
                    if (speaker != null) send(MEDIA_PLAYER_STATE, speakerState());
                    return true;
                case MEDIA_PLAYER_COMMAND: {
                    if (speaker == null) return true;
                    Integer key = Proto.fixed32Field(msg, 1);
                    if (key == null || key != KEY_SPEAKER) return true;
                    if (Proto.field(msg, 4, 0) != 0) {
                        Integer v = Proto.fixed32Field(msg, 5);
                        speaker.setVolume(v == null ? 0 : Float.intBitsToFloat(v));
                    }
                    if (Proto.field(msg, 6, 0) != 0) {
                        String url = new String(Proto.bytesField(msg, 7), StandardCharsets.UTF_8);
                        Log.i(PanelService.TAG, "media player: " + url);
                        speaker.play(url, Proto.field(msg, 9, 0) != 0);
                    } else if (Proto.field(msg, 2, 0) != 0) {
                        speaker.command((int) Proto.field(msg, 3, 0));
                    }
                    return true;
                }
                case PING_REQ:
                    send(PING_RESP, new byte[0]);
                    return true;
                case SUBSCRIBE_BLE_ADV:
                    bleSubscribed = true; // flags=1 (raw) is the only kind we send
                    l.onApiState("streaming to " + peer + (noise != null ? " (encrypted)" : ""));
                    return true;
                case UNSUBSCRIBE_BLE_ADV:
                    bleSubscribed = false;
                    return true;
                case DISCONNECT_REQ:
                    send(DISCONNECT_RESP, new byte[0]);
                    return false;
                default:
                    if (gatt != null && type >= GattProxy.DEVICE_REQ && type <= GattProxy.CLEAR_RESP)
                        gatt.handle(type, msg, this);
                    return true; // subscribe states/logs/services/HA states, ping responses...: nothing to do
            }
        }

        synchronized void send(int type, byte[] payload) {
            final OutputStream o = out; // close() may clear it from the reader thread
            if (o == null) return;
            try {
                if (noise != null) {
                    byte[] m = new byte[4 + payload.length];
                    m[0] = (byte) (type >> 8);
                    m[1] = (byte) type;
                    m[2] = (byte) (payload.length >> 8);
                    m[3] = (byte) payload.length;
                    System.arraycopy(payload, 0, m, 4, payload.length);
                    rawFrame(noise.encrypt(null, m));
                } else {
                    ByteArrayOutputStream f = new ByteArrayOutputStream(payload.length + 8);
                    f.write(0);
                    Proto.varint(f, payload.length);
                    Proto.varint(f, type);
                    f.write(payload, 0, payload.length);
                    o.write(f.toByteArray());
                    o.flush();
                }
            } catch (IOException | GeneralSecurityException | RuntimeException e) {
                close();
            }
        }

        private byte[] readFully(int len) throws IOException {
            byte[] msg = new byte[len];
            int r = 0;
            while (r < len) {
                int n = in.read(msg, r, len - r);
                if (n < 0) throw new IOException("closed");
                r += n;
            }
            return msg;
        }

        void close() {
            bleSubscribed = false;
            ready = false;
            out = null;
            try { s.close(); } catch (IOException ignored) { }
            if (clients.remove(this)) {
                l.onApiState(clients.isEmpty() ? "listening on " + port : "client " + clientsDescription());
                if (gatt != null) gatt.clientGone(this);
            }
        }
    }

    private static byte[] concat(byte[] a, byte[] b) {
        byte[] r = new byte[a.length + b.length];
        System.arraycopy(a, 0, r, 0, a.length);
        System.arraycopy(b, 0, r, a.length, b.length);
        return r;
    }
}
