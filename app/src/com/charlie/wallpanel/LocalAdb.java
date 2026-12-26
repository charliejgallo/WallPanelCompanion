package com.charlie.wallpanel;

import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;

/**
 * A minimal adb client, for the app to talk to the panel's own adbd: Android 11 does not let an app
 * install its own update or reboot, and adb's shell user may do both. It works because adbd on
 * these panels asks for no authorization (ro.adb.secure unset); where it does, connect() fails.
 * Protocol: 24-byte little-endian headers (command, arg0, arg1, length, checksum, ~command) and data.
 */
final class LocalAdb implements Closeable {
    private static final int CNXN = 0x4e584e43, AUTH = 0x48545541, OPEN = 0x4e45504f, OKAY = 0x59414b4f,
            CLSE = 0x45534c43, WRTE = 0x45545257;
    private static final int VERSION = 0x01000000, MAX = 64 * 1024;

    interface Progress { void sent(long bytes); }

    private final Socket s = new Socket();
    private final DataInputStream in;
    private final OutputStream out;
    private int max = 4096, nextId = 1;
    private int cmd, arg0, arg1;
    private byte[] data;

    /** Waits up to timeoutMs for adbd to answer: it takes a moment to start after switching adb on. */
    static LocalAdb connect(String host, int port, long timeoutMs) throws IOException {
        long end = System.nanoTime() + timeoutMs * 1_000_000;
        while (true) {
            try {
                return new LocalAdb(host, port);
            } catch (Refused e) {
                throw e;
            } catch (IOException e) {
                if (System.nanoTime() > end) throw new IOException("adb does not answer: " + e.getMessage());
                try { Thread.sleep(500); } catch (InterruptedException ie) { throw new IOException("interrupted"); }
            }
        }
    }

    private static final class Refused extends IOException {
        Refused(String m) { super(m); }
    }

    private LocalAdb(String host, int port) throws IOException {
        try {
            s.connect(new InetSocketAddress(host, port), 3000);
            s.setSoTimeout(5000);
            s.setTcpNoDelay(true);
            in = new DataInputStream(s.getInputStream());
            out = s.getOutputStream();
            send(CNXN, VERSION, MAX, "host::\0".getBytes(StandardCharsets.UTF_8));
            read();
            if (cmd == AUTH) throw new Refused("adb asks for authorization on this panel");
            if (cmd != CNXN) throw new IOException("unexpected adb reply");
            max = Math.max(4096, Math.min(MAX, arg1));
        } catch (IOException e) {
            close();
            throw e;
        }
    }

    /** Runs a service ("exec:<command>", "reboot:"), feeding it `body` if any; returns what it wrote. */
    String run(String service, InputStream body, int timeoutMs, Progress p) throws IOException {
        s.setSoTimeout(timeoutMs);
        int id = nextId++, remote = 0;
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        byte[] buf = new byte[max];
        long sent = 0;
        send(OPEN, id, 0, (service + "\0").getBytes(StandardCharsets.UTF_8));
        while (true) {
            read();
            if (arg1 != id) continue; // of an earlier stream
            if (cmd == OKAY) { // it took the last piece: the next one
                remote = arg0;
                if (body == null) continue;
                int n = body.read(buf);
                if (n <= 0) { body = null; continue; }
                send(WRTE, id, remote, java.util.Arrays.copyOf(buf, n));
                sent += n;
                if (p != null) p.sent(sent);
            } else if (cmd == WRTE) {
                o.write(data);
                send(OKAY, id, arg0, new byte[0]);
            } else if (cmd == CLSE) {
                if (remote == 0) throw new IOException("adb refused " + service);
                send(CLSE, id, remote, new byte[0]);
                return new String(o.toByteArray(), StandardCharsets.UTF_8).trim();
            }
        }
    }

    private void send(int c, int a0, int a1, byte[] d) throws IOException {
        int sum = 0;
        for (byte b : d) sum += b & 0xff;
        ByteBuffer b = ByteBuffer.allocate(24 + d.length).order(ByteOrder.LITTLE_ENDIAN);
        b.putInt(c).putInt(a0).putInt(a1).putInt(d.length).putInt(sum).putInt(~c).put(d);
        out.write(b.array());
        out.flush();
    }

    private void read() throws IOException {
        byte[] h = new byte[24];
        in.readFully(h);
        ByteBuffer b = ByteBuffer.wrap(h).order(ByteOrder.LITTLE_ENDIAN);
        cmd = b.getInt();
        arg0 = b.getInt();
        arg1 = b.getInt();
        int len = b.getInt();
        b.getInt();
        if (b.getInt() != ~cmd || len < 0 || len > 1024 * 1024) throw new IOException("bad adb message");
        data = new byte[len];
        in.readFully(data);
    }

    @Override public void close() { try { s.close(); } catch (IOException ignored) { } }
}
