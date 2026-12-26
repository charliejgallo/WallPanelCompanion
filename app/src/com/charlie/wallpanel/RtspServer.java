package com.charlie.wallpanel;

import android.util.Base64;
import android.util.Log;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * A small RTSP server for the camera (rtsp://panel:8554/camera), H.264 and, if it is on, the
 * microphone as AAC (RFC 3640), for Frigate or any NVR:
 * OPTIONS, DESCRIBE (SDP with SPS/PPS), SETUP (RTP over the RTSP connection, interleaved; UDP is
 * declined, so clients fall back to TCP), PLAY, GET_PARAMETER, TEARDOWN. Digest authentication.
 * H.264 goes in RTP as RFC 6184 says: single NAL units, or FU-A fragments for the big ones.
 */
final class RtspServer {
    interface Host {
        /** Starts the encoder if it is not running; null if it cannot. */
        VideoEncoder ensureEncoder();
        /** playing: clients watching; listening: those that also take the sound. */
        void onClients(int playing, int listening);
    }

    private static final String REALM = "WallPanel";
    private static final int MTU = 1400;

    private final int port;
    private final String user, pass, path;
    private final Host host;
    private final boolean audio;
    private final List<Client> clients = new CopyOnWriteArrayList<>();
    private final SecureRandom rnd = new SecureRandom();
    private volatile boolean running;
    private ServerSocket server;

    RtspServer(int port, String path, String user, String pass, boolean audio, Host host) {
        this.port = port; this.path = path; this.user = user; this.pass = pass; this.audio = audio; this.host = host;
    }

    void start() {
        running = true;
        new Thread(this::acceptLoop, "rtsp").start();
    }

    void stop() {
        running = false;
        try { if (server != null) server.close(); } catch (IOException ignored) { }
        for (Client c : clients) c.close();
    }

    int playing() {
        int n = 0;
        for (Client c : clients) if (c.playing) n++;
        return n;
    }

    int listening() {
        int n = 0;
        for (Client c : clients) if (c.playing && c.audioChannel >= 0) n++;
        return n;
    }

    String describe() {
        StringBuilder s = new StringBuilder();
        for (Client c : clients) {
            if (s.length() > 0) s.append(", ");
            s.append(c.peer).append(c.playing ? " (playing" + (c.audioChannel >= 0 ? " with sound" : "") + ", dropped " + c.dropped + ")" : "");
        }
        return s.length() == 0 ? "-" : s.toString();
    }

    /** One encoded frame for every playing client. */
    void onAccessUnit(List<byte[]> nals, long ptsUs, boolean keyframe) {
        if (clients.isEmpty()) return;
        long ts = ptsUs * 90 / 1000; // 90 kHz
        for (Client c : clients) if (c.playing) c.queueFrame(nals, ts, keyframe);
    }

    /** One AAC frame for every client that listens; samples: its place in time. */
    void onAudio(byte[] aac, long samples) {
        for (Client c : clients) if (c.playing && c.audioChannel >= 0 && !c.waitKeyframe) c.queueAudio(aac, samples);
    }

    private void acceptLoop() {
        while (running) {
            try (ServerSocket ss = new ServerSocket(port)) {
                server = ss;
                while (running) {
                    Client c = new Client(ss.accept());
                    clients.add(c);
                    new Thread(c, "rtsp-client").start();
                }
            } catch (IOException e) {
                if (running) {
                    Log.w(PanelService.TAG, "rtsp: " + e.getMessage());
                    try { Thread.sleep(5000); } catch (InterruptedException ie) { return; }
                }
            }
        }
    }

    private final class Client implements Runnable {
        final Socket s;
        final String peer;
        OutputStream out;
        final String nonce = Long.toHexString(rnd.nextLong());
        final String session = Long.toHexString(rnd.nextLong() & 0x7fffffffffffffffL);
        volatile boolean playing;
        int channel = 0;
        volatile int audioChannel = -1; // -1: the client did not ask for the sound
        int seq = rnd.nextInt(0xffff), audioSeq = rnd.nextInt(0xffff);
        final int ssrc = rnd.nextInt(), audioSsrc = rnd.nextInt();
        final ArrayBlockingQueue<byte[]> queue = new ArrayBlockingQueue<>(600);
        volatile boolean waitKeyframe = true;
        long dropped;
        VideoEncoder enc;

        Client(Socket s) { this.s = s; this.peer = s.getInetAddress().getHostAddress(); }

        @Override public void run() {
            Thread writer = null;
            try {
                s.setTcpNoDelay(true);
                out = s.getOutputStream();
                InputStream in = s.getInputStream();
                writer = new Thread(this::writeLoop, "rtsp-writer");
                writer.start();
                while (running) {
                    int b = in.read();
                    if (b < 0) break;
                    if (b == '$') { // interleaved RTCP from the client: skip it
                        in.read();
                        int len = (in.read() << 8) | in.read();
                        for (int i = 0; i < len; i++) if (in.read() < 0) return;
                        continue;
                    }
                    if (!request((char) b + readHead(in))) break;
                }
            } catch (IOException ignored) {
            } catch (RuntimeException e) { // whatever a client sends must not take the app down
                Log.w(PanelService.TAG, "rtsp: " + peer + ": bad request", e);
            } finally {
                close();
                if (writer != null) writer.interrupt();
            }
        }

        /** The rest of a request head, up to the empty line. */
        private String readHead(InputStream in) throws IOException {
            StringBuilder sb = new StringBuilder();
            int c;
            while ((c = in.read()) >= 0) {
                sb.append((char) c);
                int n = sb.length();
                if (n >= 4 && sb.charAt(n - 1) == '\n' && sb.charAt(n - 2) == '\r' && sb.charAt(n - 3) == '\n') break;
                if (n > 8192) throw new IOException("head too long");
            }
            return sb.toString();
        }

        private boolean request(String head) throws IOException {
            String[] lines = head.split("\r\n");
            String[] first = lines.length == 0 ? lines : lines[0].split(" "); // an empty line has none
            if (first.length < 3) return false;
            String method = first[0], uri = first[1];
            Map<String, String> hd = new HashMap<>();
            for (int i = 1; i < lines.length; i++) {
                int k = lines[i].indexOf(':');
                if (k > 0) hd.put(lines[i].substring(0, k).trim().toLowerCase(), lines[i].substring(k + 1).trim());
            }
            String cseq = hd.getOrDefault("cseq", "0");
            if (method.equals("OPTIONS")) {
                reply(200, cseq, "Public: OPTIONS, DESCRIBE, SETUP, PLAY, TEARDOWN, GET_PARAMETER\r\n", null);
                return true;
            }
            if (!pass.isEmpty() && !authorized(method, hd.get("authorization"))) {
                reply(401, cseq, "WWW-Authenticate: Digest realm=\"" + REALM + "\", nonce=\"" + nonce + "\"\r\n", null);
                return true;
            }
            switch (method) {
                case "DESCRIBE": {
                    if (!uri.contains("/" + path)) { reply(404, cseq, "", null); return true; }
                    enc = host.ensureEncoder();
                    long t0 = System.currentTimeMillis();
                    while (enc != null && (enc.sps == null || enc.pps == null) && System.currentTimeMillis() - t0 < 5000)
                        try { Thread.sleep(50); } catch (InterruptedException e) { return false; }
                    if (enc == null || enc.sps == null) { reply(503, cseq, "", null); return true; }
                    String base = uri.endsWith("/") ? uri : uri + "/";
                    String sdp = "v=0\r\no=- 0 0 IN IP4 " + s.getLocalAddress().getHostAddress() + "\r\n"
                            + "s=Wall Panel Companion\r\nc=IN IP4 0.0.0.0\r\nt=0 0\r\na=control:*\r\n"
                            + "m=video 0 RTP/AVP 96\r\na=rtpmap:96 H264/90000\r\n"
                            + "a=fmtp:96 packetization-mode=1;profile-level-id=" + hex3(enc.sps) + ";sprop-parameter-sets="
                            + b64(enc.sps) + "," + b64(enc.pps) + "\r\n"
                            + "a=framerate:" + enc.fps + "\r\na=control:trackID=0\r\n";
                    if (audio) sdp += "m=audio 0 RTP/AVP 97\r\na=rtpmap:97 mpeg4-generic/" + Microphone.RATE + "/1\r\n"
                            + "a=fmtp:97 streamtype=5;profile-level-id=1;mode=AAC-hbr;sizelength=13;indexlength=3;"
                            + "indexdeltalength=3;config=" + Microphone.CONFIG + "\r\na=control:trackID=1\r\n";
                    reply(200, cseq, "Content-Base: " + base + "\r\nContent-Type: application/sdp\r\n", sdp);
                    return true;
                }
                case "SETUP": {
                    String tr = hd.getOrDefault("transport", "");
                    if (!tr.contains("RTP/AVP/TCP")) { // only interleaved: the client retries with TCP
                        reply(461, cseq, "", null);
                        return true;
                    }
                    boolean sound = uri.contains("trackID=1");
                    if (sound && !audio) { reply(404, cseq, "", null); return true; }
                    int k = tr.indexOf("interleaved="), ch = sound ? 2 : 0;
                    if (k >= 0) {
                        try { ch = Integer.parseInt(tr.substring(k + 12).split("[-;]")[0]); } catch (Exception ignored) { }
                    }
                    if (sound) audioChannel = ch; else channel = ch;
                    reply(200, cseq, "Transport: RTP/AVP/TCP;unicast;interleaved=" + ch + "-" + (ch + 1)
                            + ";ssrc=" + String.format("%08X", sound ? audioSsrc : ssrc) + "\r\nSession: " + session + ";timeout=60\r\n", null);
                    return true;
                }
                case "PLAY":
                    if (enc == null) enc = host.ensureEncoder();
                    reply(200, cseq, "Session: " + session + "\r\nRange: npt=0.000-\r\n", null);
                    waitKeyframe = true;
                    playing = true;
                    if (enc != null) enc.requestKeyframe();
                    host.onClients(playing(), listening());
                    Log.i(PanelService.TAG, "rtsp: " + peer + " playing" + (audioChannel >= 0 ? " with sound" : ""));
                    return true;
                case "GET_PARAMETER":
                    reply(200, cseq, "Session: " + session + "\r\n", null);
                    return true;
                case "TEARDOWN":
                    reply(200, cseq, "Session: " + session + "\r\n", null);
                    return false;
                default:
                    reply(405, cseq, "", null);
                    return true;
            }
        }

        private boolean authorized(String method, String auth) {
            if (auth == null || !auth.startsWith("Digest ")) return false;
            Map<String, String> p = new HashMap<>();
            for (String part : auth.substring(7).split(",(?=(?:[^\"]*\"[^\"]*\")*[^\"]*$)")) {
                int k = part.indexOf('=');
                if (k > 0) p.put(part.substring(0, k).trim(), part.substring(k + 1).trim().replace("\"", ""));
            }
            if (!user.equals(p.get("username")) || !nonce.equals(p.get("nonce"))) return false;
            String ha1 = md5(user + ":" + REALM + ":" + pass);
            String ha2 = md5(method + ":" + p.getOrDefault("uri", ""));
            return md5(ha1 + ":" + nonce + ":" + ha2).equalsIgnoreCase(p.getOrDefault("response", ""));
        }

        private void reply(int code, String cseq, String headers, String body) throws IOException {
            String reason;
            switch (code) {
                case 200: reason = "OK"; break;
                case 401: reason = "Unauthorized"; break;
                case 404: reason = "Not Found"; break;
                case 405: reason = "Method Not Allowed"; break;
                case 461: reason = "Unsupported Transport"; break;
                default: reason = "Service Unavailable";
            }
            byte[] b = body == null ? new byte[0] : body.getBytes(StandardCharsets.UTF_8);
            String r = "RTSP/1.0 " + code + " " + reason + "\r\nCSeq: " + cseq + "\r\nServer: WallPanelCompanion\r\n"
                    + headers + (b.length > 0 ? "Content-Length: " + b.length + "\r\n" : "") + "\r\n";
            synchronized (this) {
                out.write(r.getBytes(StandardCharsets.UTF_8));
                if (b.length > 0) out.write(b);
                out.flush();
            }
        }

        // ---------------------------------------------------------------- RTP

        void queueFrame(List<byte[]> nals, long ts, boolean keyframe) {
            if (waitKeyframe) {
                if (!keyframe) return;
                waitKeyframe = false;
            }
            for (int i = 0; i < nals.size(); i++) {
                byte[] n = nals.get(i);
                boolean last = i == nals.size() - 1;
                if (n.length <= MTU) {
                    if (!queue.offer(rtp(n, 0, n.length, null, ts, last))) { behind(); return; }
                } else { // FU-A
                    byte nri = (byte) (n[0] & 0x60), type = (byte) (n[0] & 0x1f);
                    int off = 1;
                    while (off < n.length) {
                        int len = Math.min(MTU - 2, n.length - off);
                        boolean start = off == 1, end = off + len >= n.length;
                        byte[] fu = {(byte) (nri | 28), (byte) ((start ? 0x80 : 0) | (end ? 0x40 : 0) | type)};
                        if (!queue.offer(rtp(n, off, len, fu, ts, last && end))) { behind(); return; }
                        off += len;
                    }
                }
            }
        }

        /** The client cannot keep up: drop until the next keyframe. */
        private void behind() {
            queue.clear();
            dropped++;
            waitKeyframe = true;
            if (enc != null) enc.requestKeyframe();
        }

        private byte[] rtp(byte[] nal, int off, int len, byte[] fuHeader, long ts, boolean marker) {
            int hl = fuHeader == null ? 0 : fuHeader.length;
            int plen = 12 + hl + len;
            byte[] p = new byte[4 + plen];
            header(p, channel, 96, marker, seq++ & 0xffff, ts, ssrc);
            if (hl > 0) System.arraycopy(fuHeader, 0, p, 16, hl);
            System.arraycopy(nal, off, p, 16 + hl, len);
            return p;
        }

        /** RFC 3640, AAC-hbr: one frame per packet, after a 16-bit AU header (size << 3). */
        void queueAudio(byte[] aac, long ts) {
            byte[] p = new byte[4 + 12 + 4 + aac.length];
            header(p, audioChannel, 97, true, audioSeq++ & 0xffff, ts, audioSsrc);
            p[17] = 16; // the headers' length, in bits
            p[18] = (byte) (aac.length >> 5);
            p[19] = (byte) (aac.length << 3);
            System.arraycopy(aac, 0, p, 20, aac.length);
            queue.offer(p); // a client that falls behind loses it
        }

        /** The interleaved frame's 4 bytes and the RTP header's 12. */
        private void header(byte[] p, int ch, int type, boolean marker, int sq, long ts, int src) {
            int len = p.length - 4;
            p[0] = '$';
            p[1] = (byte) ch;
            p[2] = (byte) (len >> 8);
            p[3] = (byte) len;
            p[4] = (byte) 0x80;
            p[5] = (byte) ((marker ? 0x80 : 0) | type);
            p[6] = (byte) (sq >> 8);
            p[7] = (byte) sq;
            for (int i = 0; i < 4; i++) {
                p[8 + i] = (byte) (ts >> (24 - 8 * i));
                p[12 + i] = (byte) (src >> (24 - 8 * i));
            }
        }

        private void writeLoop() {
            try {
                while (running && !s.isClosed()) {
                    byte[] p = queue.take();
                    synchronized (this) { out.write(p); }
                    if (queue.isEmpty()) synchronized (this) { out.flush(); }
                }
            } catch (InterruptedException | IOException ignored) {
            } finally {
                close();
            }
        }

        void close() {
            boolean was = clients.remove(this);
            playing = false;
            try { s.close(); } catch (IOException ignored) { }
            if (was) {
                host.onClients(playing(), listening());
                Log.i(PanelService.TAG, "rtsp: " + peer + " gone");
            }
        }
    }

    private static String b64(byte[] b) { return Base64.encodeToString(b, Base64.NO_WRAP); }

    private static String hex3(byte[] sps) {
        return sps.length < 4 ? "42e01f" : String.format("%02x%02x%02x", sps[1] & 0xff, sps[2] & 0xff, sps[3] & 0xff);
    }

    private static String md5(String s) {
        try {
            byte[] d = MessageDigest.getInstance("MD5").digest(s.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (byte x : d) sb.append(String.format("%02x", x));
            return sb.toString();
        } catch (Exception e) { return ""; }
    }
}
