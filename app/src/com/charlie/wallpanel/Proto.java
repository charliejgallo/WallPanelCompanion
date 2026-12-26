package com.charlie.wallpanel;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

/** Just enough protobuf for the ESPHome native API: varints, zigzag, strings, bytes, nested messages. */
final class Proto {
    private final ByteArrayOutputStream b = new ByteArrayOutputStream(64);

    Proto uint(int field, long v) {
        if (v == 0) return this;
        key(field, 0);
        varint(b, v);
        return this;
    }

    /** Written even when zero (ESPHome marks some fields "force"). */
    Proto uintForced(int field, long v) {
        key(field, 0);
        varint(b, v);
        return this;
    }

    Proto sintForced(int field, int v) {
        key(field, 0);
        varint(b, ((v << 1) ^ (v >> 31)) & 0xffffffffL); // zigzag (sint32)
        return this;
    }

    Proto bool(int field, boolean v) { return v ? uint(field, 1) : this; }

    Proto str(int field, String s) {
        if (s == null || s.isEmpty()) return this;
        return bytes(field, s.getBytes(StandardCharsets.UTF_8));
    }

    Proto bytes(int field, byte[] d) {
        key(field, 2);
        varint(b, d.length);
        b.write(d, 0, d.length);
        return this;
    }

    /** fixed32, written even when zero (entity keys). */
    Proto fixed32(int field, int v) {
        key(field, 5);
        b.write(v);
        b.write(v >> 8);
        b.write(v >> 16);
        b.write(v >> 24);
        return this;
    }

    Proto float32(int field, float v) { return fixed32(field, Float.floatToIntBits(v)); }

    /** A packed repeated varint field (proto3's default for repeated numbers). */
    Proto packed(int field, long... vals) {
        ByteArrayOutputStream p = new ByteArrayOutputStream();
        for (long v : vals) varint(p, v);
        return bytes(field, p.toByteArray());
    }

    byte[] toBytes() { return b.toByteArray(); }

    /** Reads one fixed32 (or float) field as raw bits; null if absent. */
    static Integer fixed32Field(byte[] msg, int wanted) {
        int i = 0;
        try {
            while (i < msg.length) {
                long[] kv = varintAt(msg, i);
                i = (int) kv[1];
                int field = (int) (kv[0] >>> 3), wire = (int) (kv[0] & 7);
                if (wire == 5) {
                    int v = (msg[i] & 0xff) | (msg[i + 1] & 0xff) << 8 | (msg[i + 2] & 0xff) << 16 | (msg[i + 3] & 0xff) << 24;
                    if (field == wanted) return v;
                    i += 4;
                } else if (wire == 0) {
                    i = (int) varintAt(msg, i)[1];
                } else if (wire == 2) {
                    long[] len = varintAt(msg, i);
                    i = (int) (len[1] + len[0]);
                } else if (wire == 1) {
                    i += 8;
                } else break;
            }
        } catch (ArrayIndexOutOfBoundsException ignored) { }
        return null;
    }

    /** Reads one length-delimited (bytes/string) field; empty if absent. */
    static byte[] bytesField(byte[] msg, int wanted) {
        int i = 0;
        try {
            while (i < msg.length) {
                long[] kv = varintAt(msg, i);
                i = (int) kv[1];
                int field = (int) (kv[0] >>> 3), wire = (int) (kv[0] & 7);
                if (wire == 0) {
                    i = (int) varintAt(msg, i)[1];
                } else if (wire == 2) {
                    long[] len = varintAt(msg, i);
                    int start = (int) len[1], n = (int) len[0];
                    if (n < 0 || n > msg.length - start) break; // longer than the message
                    if (field == wanted) {
                        byte[] out = new byte[n];
                        System.arraycopy(msg, start, out, 0, n);
                        return out;
                    }
                    i = start + n;
                } else if (wire == 5) {
                    i += 4;
                } else if (wire == 1) {
                    i += 8;
                } else break;
            }
        } catch (ArrayIndexOutOfBoundsException ignored) { }
        return new byte[0];
    }

    private void key(int field, int wire) { varint(b, ((long) field << 3) | wire); }

    static void varint(ByteArrayOutputStream o, long v) {
        while ((v & ~0x7FL) != 0) {
            o.write((int) ((v & 0x7F) | 0x80));
            v >>>= 7;
        }
        o.write((int) v);
    }

    static long readVarint(InputStream in) throws IOException {
        long v = 0;
        int shift = 0;
        while (true) {
            int c = in.read();
            if (c < 0) throw new IOException("closed");
            v |= (long) (c & 0x7F) << shift;
            if ((c & 0x80) == 0) return v;
            shift += 7;
            if (shift > 63) throw new IOException("bad varint");
        }
    }

    /** Reads one unsigned varint field from a message body; returns def if absent. */
    static long field(byte[] msg, int wanted, long def) {
        int i = 0;
        try {
            while (i < msg.length) {
                long[] kv = varintAt(msg, i);
                i = (int) kv[1];
                int field = (int) (kv[0] >>> 3), wire = (int) (kv[0] & 7);
                if (wire == 0) {
                    long[] v = varintAt(msg, i);
                    i = (int) v[1];
                    if (field == wanted) return v[0];
                } else if (wire == 2) {
                    long[] len = varintAt(msg, i);
                    i = (int) (len[1] + len[0]);
                } else if (wire == 5) {
                    i += 4;
                } else if (wire == 1) {
                    i += 8;
                } else return def;
            }
        } catch (ArrayIndexOutOfBoundsException ignored) { }
        return def;
    }

    private static long[] varintAt(byte[] d, int i) {
        long v = 0;
        int shift = 0;
        while (true) {
            int c = d[i++] & 0xff;
            v |= (long) (c & 0x7F) << shift;
            if ((c & 0x80) == 0) return new long[]{v, i};
            shift += 7;
        }
    }
}
