package com.charlie.wallpanel;

import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;

import java.io.File;
import java.io.FileOutputStream;

/**
 * The RGB strips on the sides of the panel. They are three on/off GPIOs behind the vendor's "adw"
 * driver: no PWM, so there are 8 colours (each channel on or off) and effects are timing patterns.
 * The driver's file names are swapped: "adwgreen" lights the RED channel and "adwred" the GREEN one.
 */
final class Leds {
    private static final String D = "/sys/devices/virtual/adw/adwdev/";
    private static final String[] PIN = {D + "adwgreen", D + "adwred", D + "adwblue"}; // real R, G, B
    static final int R = 1, G = 2, B = 4;

    static final String SOLID = "solid";
    static final String[] EFFECTS = {SOLID, "blink", "fast_blink", "heartbeat", "rainbow", "slow_blink", "red_blue"};
    private static final String[] EN = {"Solid", "Blink", "Fast blink", "Heartbeat", "Rainbow", "Slow blink", "Red and blue"};
    private static final String[] ES = {"Fijo", "Titilar", "Titilar rápido", "Latido", "Arcoíris", "Alternar con apagado", "Rojo y azul"};

    private final HandlerThread thread = new HandlerThread("leds");
    private final Handler h;
    private int written = -1;

    // normal state (the one Home Assistant's light controls)
    private boolean on;
    private int mask = R | G | B;
    private String effect = SOLID;

    // temporary notification, shown on top of the normal state until notifyUntil
    private int nMask;
    private String nEffect;
    private long notifyUntil;

    private long t0;

    Leds() {
        thread.start();
        h = new Handler(thread.getLooper());
    }

    static boolean available() { return new File(PIN[0]).canWrite(); }

    static String label(String id, boolean es) {
        for (int i = 0; i < EFFECTS.length; i++) if (EFFECTS[i].equals(id)) return es ? ES[i] : EN[i];
        return id;
    }

    /** Effect id from an id or a name in either language; null when unknown. */
    static String effectId(String s) {
        if (s == null) return null;
        s = s.trim();
        for (int i = 0; i < EFFECTS.length; i++)
            if (EFFECTS[i].equalsIgnoreCase(s) || EN[i].equalsIgnoreCase(s) || ES[i].equalsIgnoreCase(s)) return EFFECTS[i];
        return null;
    }

    synchronized void set(boolean on, int mask, String effect) {
        this.on = on;
        if (mask > 0) this.mask = mask;
        String id = effectId(effect);
        if (id != null) this.effect = id;
        restart();
    }

    /** Shows a pattern for `secs` seconds, then goes back to the normal state. */
    synchronized void notify(int mask, String effect, int secs) {
        nMask = mask > 0 ? mask : R;
        String id = effectId(effect);
        nEffect = id != null ? id : "blink";
        notifyUntil = SystemClock.uptimeMillis() + Math.max(1, secs) * 1000L;
        restart();
    }

    synchronized void cancelNotify() { notifyUntil = 0; restart(); }

    boolean isOn() { return on; }
    int mask() { return mask; }
    String effect() { return effect; }

    void shutdown() {
        h.removeCallbacksAndMessages(null);
        h.post(() -> { write(0); thread.quitSafely(); });
    }

    private void restart() {
        h.removeCallbacksAndMessages(null);
        t0 = SystemClock.uptimeMillis();
        h.post(step);
    }

    private final Runnable step = new Runnable() {
        @Override public void run() {
            long now = SystemClock.uptimeMillis();
            int m;
            String e;
            boolean active;
            synchronized (Leds.this) {
                boolean notifying = now < notifyUntil;
                if (!notifying && notifyUntil != 0) { notifyUntil = 0; t0 = now; }
                active = notifying || on;
                m = notifying ? nMask : mask;
                e = notifying ? nEffect : effect;
            }
            if (!active) { write(0); return; }
            long t = now - t0;
            int out, next;
            switch (e) {
                case "blink": out = (t / 500) % 2 == 0 ? m : 0; next = 500; break;
                case "fast_blink": out = (t / 150) % 2 == 0 ? m : 0; next = 150; break;
                case "heartbeat": {
                    long p = t % 1000;
                    out = (p < 120 || (p >= 240 && p < 360)) ? m : 0;
                    next = 60;
                    break;
                }
                case "rainbow": {
                    int[] seq = {R, R | G, G, G | B, B, B | R};
                    out = seq[(int) ((t / 400) % seq.length)];
                    next = 400;
                    break;
                }
                case "slow_blink": out = (t / 1000) % 2 == 0 ? m : 0; next = 1000; break;
                case "red_blue": out = (t / 300) % 2 == 0 ? R : B; next = 300; break;
                default: out = m; next = -1;
            }
            write(out);
            synchronized (Leds.this) {
                // a solid notification still has to wake up to restore the normal state
                if (next < 0 && notifyUntil > now) next = (int) (notifyUntil - now);
            }
            if (next > 0) h.postDelayed(this, next - (SystemClock.uptimeMillis() - now) % next);
        }
    };

    private void write(int m) {
        if (m == written) return;
        for (int i = 0; i < 3; i++) {
            int bit = 1 << i;
            if (written >= 0 && ((written ^ m) & bit) == 0) continue;
            try (FileOutputStream f = new FileOutputStream(PIN[i])) {
                f.write((m & bit) != 0 ? 'o' : 'c');
            } catch (Exception ignored) { }
        }
        written = m;
    }

    /** RGB 0..255 -> channels on (a channel is on when it reaches half of the brightest one). */
    static int fromRgb(int r, int g, int b) {
        int mx = Math.max(r, Math.max(g, b));
        if (mx <= 0) return 0;
        return (r * 2 >= mx ? R : 0) | (g * 2 >= mx ? G : 0) | (b * 2 >= mx ? B : 0);
    }

    static String toRgb(int m) {
        return ((m & R) != 0 ? 255 : 0) + "," + ((m & G) != 0 ? 255 : 0) + "," + ((m & B) != 0 ? 255 : 0);
    }

    /** "red", "rojo", "#ff0000", "255,0,0" or [255,0,0] -> channel mask (0 = unknown/black). */
    static int parseColor(String s) {
        if (s == null) return 0;
        s = s.trim().toLowerCase().replace("[", "").replace("]", "").replace("\"", "");
        switch (s) {
            case "red": case "rojo": return R;
            case "green": case "verde": return G;
            case "blue": case "azul": return B;
            case "yellow": case "amarillo": return R | G;
            case "cyan": case "cian": case "celeste": return G | B;
            case "magenta": case "purple": case "violeta": return R | B;
            case "white": case "blanco": return R | G | B;
        }
        try {
            if (s.startsWith("#") && s.length() == 7) {
                int v = Integer.parseInt(s.substring(1), 16);
                return fromRgb(v >> 16 & 255, v >> 8 & 255, v & 255);
            }
            String[] p = s.split(",");
            if (p.length == 3)
                return fromRgb(Integer.parseInt(p[0].trim()), Integer.parseInt(p[1].trim()), Integer.parseInt(p[2].trim()));
        } catch (NumberFormatException ignored) { }
        return 0;
    }
}
