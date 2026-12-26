package com.charlie.wallpanel;

import android.content.Context;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

/**
 * Updates from GitHub: looks up the latest release, downloads its APK and checks it (size, SHA-256,
 * package, a higher version). Android itself refuses an APK signed with another key. Installing is
 * the service's job. Runs on the service's worker thread, one thing at a time.
 */
final class Updater {
    static final String RELEASES = "https://api.github.com/repos/charliejgallo/WallPanelCompanion/releases/latest";

    interface Progress { void at(int percent); }

    private final Context ctx;
    volatile String latest = BuildInfo.VERSION, page = "", notes = "", error = "";
    private String apkUrl = "", sha256 = "";
    private long size;

    Updater(Context ctx) { this.ctx = ctx; }

    boolean available() { return newer(latest, BuildInfo.VERSION) && !apkUrl.isEmpty(); }

    /** The state of Home Assistant's update entity. percent: -1 = not installing. */
    String json(int percent) throws Exception {
        String s = error.isEmpty() ? notes : "Last attempt: " + error;
        return new JSONObject().put("installed_version", BuildInfo.VERSION).put("latest_version", latest)
                .put("title", "Wall Panel Companion").put("release_url", page)
                .put("release_summary", s.length() > 250 ? s.substring(0, 249) + "…" : s) // Home Assistant takes 255
                .put("in_progress", percent >= 0)
                .put("update_percentage", percent >= 0 ? percent : JSONObject.NULL).toString();
    }

    void check(String url) throws Exception {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        try (InputStream in = open(url).getInputStream()) {
            byte[] buf = new byte[8192];
            for (int n; (n = in.read(buf)) > 0; ) {
                b.write(buf, 0, n);
                if (b.size() > 1_000_000) throw new IOException("reply too long");
            }
        }
        JSONObject r = new JSONObject(b.toString("UTF-8"));
        String v = r.getString("tag_name").replaceFirst("^v", "");
        String apk = "", digest = "";
        long len = 0;
        JSONArray as = r.getJSONArray("assets");
        for (int i = 0; i < as.length(); i++) {
            JSONObject a = as.getJSONObject(i);
            if (!a.getString("name").endsWith(".apk")) continue;
            apk = a.getString("browser_download_url");
            len = a.optLong("size");
            digest = a.isNull("digest") ? "" : a.optString("digest");
        }
        apkUrl = apk;
        size = len;
        sha256 = digest.startsWith("sha256:") ? digest.substring(7) : "";
        page = r.optString("html_url");
        notes = summary(r.optString("body"), v);
        latest = newer(v, BuildInfo.VERSION) && !apk.isEmpty() ? v : BuildInfo.VERSION;
    }

    /** What the notes say is new in this version, as plain text; their beginning if there is no such part. */
    static String summary(String body, String version) {
        body = body.replace("\r", "");
        int i = body.indexOf("New in " + version);
        if (i >= 0) {
            int nl = body.indexOf('\n', i), end = nl < 0 ? -1 : body.indexOf("\n\n", nl);
            if (nl >= 0) body = end < 0 ? body.substring(nl + 1) : body.substring(nl + 1, end);
        }
        return body.replaceAll("\\s*\\(?\\[([^\\]]*)\\]\\([^)]*\\)\\)?", " $1").replaceAll("[*`]", "").trim();
    }

    /** Downloads the release's APK and checks it. */
    File download(Progress p) throws Exception {
        File f = new File(ctx.getCacheDir(), "update.apk");
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        long got = 0;
        int last = -1;
        try (InputStream in = open(apkUrl).getInputStream(); FileOutputStream o = new FileOutputStream(f)) {
            byte[] buf = new byte[32768];
            for (int n; (n = in.read(buf)) > 0; ) {
                o.write(buf, 0, n);
                md.update(buf, 0, n);
                got += n;
                if (got > 100_000_000L) throw new IOException("the download is too long");
                int pct = size > 0 ? (int) Math.min(100, got * 100 / size) : 0;
                if (pct / 10 != last / 10) { last = pct; p.at(pct); }
            }
        }
        if (size > 0 && got != size) throw new IOException("incomplete download (" + got + " of " + size + " bytes)");
        StringBuilder hex = new StringBuilder();
        for (byte x : md.digest()) hex.append(String.format("%02x", x));
        if (!sha256.isEmpty() && !sha256.equalsIgnoreCase(hex.toString())) throw new IOException("the download does not match its SHA-256");
        PackageManager pm = ctx.getPackageManager();
        PackageInfo a = pm.getPackageArchiveInfo(f.getPath(), 0), me = pm.getPackageInfo(ctx.getPackageName(), 0);
        if (a == null || !ctx.getPackageName().equals(a.packageName)) throw new IOException("the download is not this app");
        if (a.getLongVersionCode() <= me.getLongVersionCode()) throw new IOException("the download is not newer than this version");
        return f;
    }

    /** Streams the APK to Android's installer through adb, never incrementally. Usually it does not
     *  return: Android stops the app to replace it. */
    static void install(LocalAdb adb, File apk) throws IOException {
        String r;
        try (InputStream in = new FileInputStream(apk)) {
            r = adb.run("exec:cmd package install -r -g -S " + apk.length(), in, 120_000, null);
        }
        if (!r.contains("Success")) throw new IOException(r.isEmpty() ? "Android did not answer" : r);
    }

    private static HttpURLConnection open(String url) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(15_000);
        c.setReadTimeout(30_000);
        c.setRequestProperty("User-Agent", "WallPanelCompanion");
        if (c.getResponseCode() != 200) throw new IOException("HTTP " + c.getResponseCode());
        return c;
    }

    /** a > b, number by number: 0.10.0 > 0.9.1. */
    static boolean newer(String a, String b) {
        String[] x = a.split("[^0-9]+"), y = b.split("[^0-9]+");
        for (int i = 0; i < Math.max(x.length, y.length); i++) {
            int m = i < x.length && !x[i].isEmpty() ? Integer.parseInt(x[i]) : 0;
            int n = i < y.length && !y[i].isEmpty() ? Integer.parseInt(y[i]) : 0;
            if (m != n) return m > n;
        }
        return false;
    }
}
