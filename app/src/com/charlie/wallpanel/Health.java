package com.charlie.wallpanel;

import android.app.ActivityManager;
import android.app.usage.UsageEvents;
import android.app.usage.UsageStatsManager;
import android.content.Context;
import android.os.Environment;
import android.os.StatFs;
import android.os.SystemClock;

import java.io.BufferedReader;
import java.io.FileReader;

/** The panel's own health, for Home Assistant, and which app is in front. */
final class Health {
    private final Context ctx;
    private String foreground = "";
    private long queriedUntil;
    private static final long OVERLAP_MS = 60_000;

    Health(Context ctx) { this.ctx = ctx; }

    /** SoC temperature in °C, or NaN. */
    float socTemp() {
        String v = readLine("/sys/class/thermal/thermal_zone0/temp");
        try { return Integer.parseInt(v.trim()) / 1000f; } catch (Exception e) { return Float.NaN; }
    }

    /** 1-minute load average, or NaN (Android may not let an app read it). */
    float load() {
        String v = readLine("/proc/loadavg");
        try { return Float.parseFloat(v.split(" ")[0]); } catch (Exception e) { return Float.NaN; }
    }

    int ramAvailableMb() {
        ActivityManager.MemoryInfo mi = new ActivityManager.MemoryInfo();
        ((ActivityManager) ctx.getSystemService(Context.ACTIVITY_SERVICE)).getMemoryInfo(mi);
        return (int) (mi.availMem / (1024 * 1024));
    }

    int storageFreePct() {
        StatFs s = new StatFs(Environment.getDataDirectory().getPath());
        return (int) (100L * s.getAvailableBytes() / Math.max(1, s.getTotalBytes()));
    }

    /** Boot time, epoch seconds. */
    long bootEpoch() {
        return (System.currentTimeMillis() - SystemClock.elapsedRealtime()) / 1000;
    }

    /**
     * The package in front, from the usage events (needs GET_USAGE_STATS, granted by
     * tools/install.sh). Empty when unknown. Android records an event a moment after it happens, so
     * each query goes over the last minute again: one that starts where the previous ended misses
     * the events that were still on their way, for good.
     */
    String foreground() {
        try {
            UsageStatsManager usm = (UsageStatsManager) ctx.getSystemService(Context.USAGE_STATS_SERVICE);
            long now = System.currentTimeMillis();
            // the first time, and if the clock went back: the last hours
            long from = queriedUntil == 0 || now < queriedUntil ? now - 6 * 3600_000L : queriedUntil - OVERLAP_MS;
            UsageEvents ev = usm.queryEvents(from, now);
            UsageEvents.Event e = new UsageEvents.Event();
            while (ev.hasNextEvent()) {
                ev.getNextEvent(e);
                if (e.getEventType() == UsageEvents.Event.ACTIVITY_RESUMED) foreground = e.getPackageName();
            }
            queriedUntil = now;
        } catch (Exception ignored) { }
        return foreground;
    }

    private static String readLine(String path) {
        try (BufferedReader r = new BufferedReader(new FileReader(path))) {
            String l = r.readLine();
            return l == null ? "" : l;
        } catch (Exception e) {
            return "";
        }
    }
}
