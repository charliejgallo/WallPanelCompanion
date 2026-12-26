package com.charlie.wallpanel;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;

/** A minimal MQTT 3.1.1 client: QoS 0, retain, last will, subscribe, reconnects by itself. */
final class Mqtt implements Runnable {
    interface Listener {
        void onMqttConnected(Mqtt m);
        void onMqttMessage(String topic, String payload, boolean retained);
        void onMqttState(String state);
    }

    private final String host, user, pass, clientId, willTopic;
    private final int port;
    private final Listener l;
    private volatile boolean running;
    private Socket sock;
    private OutputStream out;
    private Thread thread, pinger;

    Mqtt(String host, int port, String user, String pass, String clientId, String willTopic, Listener l) {
        this.host = host; this.port = port; this.user = user; this.pass = pass;
        this.clientId = clientId; this.willTopic = willTopic; this.l = l;
    }

    void start() {
        running = true;
        thread = new Thread(this, "mqtt");
        thread.start();
    }

    void stop() {
        running = false;
        try { publish(willTopic, "offline", true); } catch (Exception ignored) { }
        try { send(new byte[]{(byte) 0xE0, 0}); } catch (Exception ignored) { } // DISCONNECT
        closeSock();
        if (thread != null) thread.interrupt();
    }

    boolean connected() { return out != null; }

    @Override public void run() {
        while (running) {
            try {
                loop();
            } catch (Exception e) {
                if (running) l.onMqttState("disconnected: " + e.getMessage());
            }
            closeSock();
            for (int i = 0; i < 50 && running; i++) {
                try { Thread.sleep(100); } catch (InterruptedException e) { return; }
            }
        }
    }

    private void loop() throws IOException {
        Socket s = new Socket();
        s.connect(new InetSocketAddress(host, port), 5000);
        s.setSoTimeout(65000);
        s.setTcpNoDelay(true);
        sock = s;
        DataInputStream in = new DataInputStream(s.getInputStream());
        OutputStream o = s.getOutputStream();

        ByteArrayOutputStream vh = new ByteArrayOutputStream();
        str(vh, "MQTT");
        vh.write(4);
        int flags = 0x02 | 0x04 | 0x20; // clean session, will, will retain
        if (!user.isEmpty()) flags |= 0x80;
        if (!pass.isEmpty()) flags |= 0x40;
        vh.write(flags);
        vh.write(0); vh.write(30); // keepalive 30 s
        str(vh, clientId);
        str(vh, willTopic);
        str(vh, "offline");
        if (!user.isEmpty()) str(vh, user);
        if (!pass.isEmpty()) str(vh, pass);
        synchronized (this) { o.write(packet(0x10, vh.toByteArray())); o.flush(); }

        int t = in.readUnsignedByte();
        int len = remaining(in);
        byte[] ack = new byte[len];
        in.readFully(ack);
        if ((t >> 4) != 2 || len < 2) throw new IOException("unexpected reply");
        if (ack[1] != 0) throw new IOException(ack[1] == 4 || ack[1] == 5
                ? "user or password rejected" : "CONNACK " + ack[1]);
        if (!running) throw new IOException("stopped"); // replaced while it was connecting
        out = o;
        l.onMqttState("connected to " + host);

        pinger = new Thread(() -> {
            while (running && out == o) {
                try { Thread.sleep(20000); send(new byte[]{(byte) 0xC0, 0}); } catch (Exception e) { return; }
            }
        }, "mqtt-ping");
        pinger.start();

        l.onMqttConnected(this);

        while (running) {
            int h = in.readUnsignedByte();
            int n = remaining(in);
            byte[] body = new byte[n];
            in.readFully(body);
            if ((h >> 4) == 3) { // PUBLISH
                int tl = ((body[0] & 0xff) << 8) | (body[1] & 0xff);
                String topic = new String(body, 2, tl, StandardCharsets.UTF_8);
                int off = 2 + tl + (((h >> 1) & 3) > 0 ? 2 : 0);
                l.onMqttMessage(topic, new String(body, off, n - off, StandardCharsets.UTF_8), (h & 1) != 0);
            }
        }
    }

    void publish(String topic, String payload, boolean retain) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        str(b, topic);
        b.write(payload.getBytes(StandardCharsets.UTF_8));
        send(packet(0x30 | (retain ? 1 : 0), b.toByteArray()));
    }

    void subscribe(String filter) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        b.write(0); b.write(1); // packet id
        str(b, filter);
        b.write(0); // QoS 0
        send(packet(0x82, b.toByteArray()));
    }

    private synchronized void send(byte[] p) throws IOException {
        OutputStream o = out;
        if (o == null) throw new IOException("not connected");
        o.write(p);
        o.flush();
    }

    private void closeSock() {
        out = null;
        try { if (sock != null) sock.close(); } catch (IOException ignored) { }
        sock = null;
        if (pinger != null) pinger.interrupt();
    }

    private static byte[] packet(int type, byte[] body) {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        b.write(type);
        int n = body.length;
        do {
            int d = n % 128;
            n /= 128;
            b.write(n > 0 ? d | 0x80 : d);
        } while (n > 0);
        b.write(body, 0, body.length);
        return b.toByteArray();
    }

    private static int remaining(DataInputStream in) throws IOException {
        int v = 0, mul = 1, d;
        do {
            d = in.readUnsignedByte();
            v += (d & 127) * mul;
            mul *= 128;
        } while ((d & 128) != 0);
        return v;
    }

    private static void str(ByteArrayOutputStream b, String s) {
        byte[] x = s.getBytes(StandardCharsets.UTF_8);
        b.write(x.length >> 8);
        b.write(x.length & 0xff);
        b.write(x, 0, x.length);
    }
}
