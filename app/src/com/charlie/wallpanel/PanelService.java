package com.charlie.wallpanel;

import android.annotation.SuppressLint;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.ContentResolver;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.util.Log;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.FileDescriptor;
import java.io.PrintWriter;
import java.security.MessageDigest;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * The whole companion runs in this foreground service:
 * - screen: dims after a while with no touch and no motion in front of the camera; a touch
 *   anywhere wakes it for TIMEOUT seconds, motion for MOTION_WAKE seconds; while dimmed a
 *   transparent shield takes the first touch, so waking the panel never presses a dashboard button;
 * - LED strips, MQTT discovery for Home Assistant, and the ESPHome Bluetooth proxy.
 */
public class PanelService extends Service implements MotionDetector.Listener, Mqtt.Listener,
        BleScanner.Sink, EspApi.Listener, Speaker.Listener, RtspServer.Host {
    static final String TAG = "WallPanel";
    static volatile PanelService instance;

    Cfg cfg;
    private Handler h;
    private WindowManager wm;
    private View watcher, shield;
    private volatile boolean dimmed;
    private long deadline, ignoreMotionUntil, motionOffAt;
    private boolean motionOn;
    private MotionDetector motion;
    private Mqtt mqtt;
    private String mqttKey;
    private Leds leds;
    private BleScanner ble;
    private EspApi api;
    private Speaker speaker;
    private RtspServer rtsp;
    private String rtspState = "";
    private VideoEncoder encoder;
    private Health health;
    private long lastTouchAt, lastWatch;
    private String base, devId, prefix;
    private volatile String discoveredLang; // the language of the names Home Assistant was sent
    private int lastBrightness = -1;
    private final ExecutorService sender = Executors.newSingleThreadExecutor();
    private final ExecutorService worker = Executors.newSingleThreadExecutor(); // updates, the panel's own adb
    private Microphone mic;
    private Updater updater;
    private volatile int updating = -1; // percent; -1 = not installing
    private volatile boolean usingAdb;
    private long startedAt;

    // live state, for the settings screen and `dumpsys`
    volatile int motionLevel, touches;
    volatile String cameraState = "-", mqttState = "not configured", apiState = "off";
    private int lastSentLevel = -1;
    private long lastLevelSent;
    private final int[] levelHist = new int[40]; // ~10 s at 4 fps
    private int levelPos;

    @Override public IBinder onBind(Intent i) { return null; }

    @Override public void onCreate() {
        super.onCreate();
        instance = this;
        cfg = new Cfg(this);
        h = new Handler(Looper.getMainLooper());
        wm = (WindowManager) getSystemService(WINDOW_SERVICE);
        devId = Settings.Secure.getString(getContentResolver(), Settings.Secure.ANDROID_ID);
        prefix = cfg.s(Cfg.ID_PREFIX);
        base = prefix + "/" + devId;

        NotificationManager nm = getSystemService(NotificationManager.class);
        nm.createNotificationChannel(new NotificationChannel("panel", "Wall Panel Companion", NotificationManager.IMPORTANCE_MIN));
        notification = new Notification.Builder(this, "panel")
                .setContentTitle("Wall Panel Companion")
                .setSmallIcon(android.R.drawable.ic_menu_view)
                .setOngoing(true).build();
        startForeground(1, notification, serviceTypes());
        startedAt = SystemClock.uptimeMillis();
        updater = new Updater(this);
        String to = cfg.p.getString(UPDATE_TO, "");
        if (!to.isEmpty()) {
            cfg.p.edit().remove(UPDATE_TO).apply();
            if (to.equals(BuildInfo.VERSION)) Log.i(TAG, "updated to " + to);
            else updater.error = "version " + to + " was not installed";
        }

        backlight(true); // the app may have been killed with it off, and it stays off
        addWatcher();
        if (Leds.available()) {
            leds = new Leds();
            leds.set(cfg.p.getBoolean("led_on", false), cfg.p.getInt("led_mask", Leds.R | Leds.G | Leds.B),
                    cfg.p.getString("led_effect", Leds.SOLID));
        }
        motion = new MotionDetector(this, this);
        ble = new BleScanner(this, this);
        speaker = new Speaker(this, this);
        health = new Health(this);
        lastTouchAt = SystemClock.uptimeMillis();
        applyConfig();
        wake(cfg.i(Cfg.TIMEOUT));
        h.post(tick);
        h.postDelayed(updateCheck, 60_000);
    }

    private int serviceTypes() {
        int t = ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA | ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION;
        if (checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) == android.content.pm.PackageManager.PERMISSION_GRANTED)
            t |= ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE;
        return t;
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        // a start from the foreground (StartActivity) restores the camera and location access
        startForeground(1, notification, serviceTypes());
        motion.reopenSoon();
        if (intent == null) return START_STICKY;
        if (cfg.apply(intent.getExtras())) applyConfig();
        String cmd = intent.getStringExtra("cmd");
        if ("dim".equals(cmd)) dim();
        if ("wake".equals(cmd)) wake(cfg.i(Cfg.TIMEOUT));
        if ("gen_api_key".equals(cmd)) newApiKey();
        if ("update_check".equals(cmd)) checkUpdate();
        if ("update_install".equals(cmd)) installUpdate();
        if ("restart_app".equals(cmd)) restartApp("asked over adb");
        if ("reboot".equals(cmd)) reboot();
        if ("adb_off".equals(cmd)) setAdb(false);
        if ("adb_on".equals(cmd)) setAdb(true);
        // a safe test: off now, back on by itself after a minute
        if ("adb_pause".equals(cmd) && setAdb(false)) h.postDelayed(() -> setAdb(true), 60_000);
        // the same as the MQTT commands, for adb and for panels without MQTT
        for (String k : new String[]{"say", "navigate", "go_home"}) {
            String v = intent.getStringExtra(k);
            if (v != null) onMqttMessage(base + "/" + k + "/set", v, false);
        }
        for (String k : new String[]{"led", "led_rgb", "led_effect", "led_notify"}) {
            String v = intent.getStringExtra(k);
            if (v != null) handleLed(k, v);
        }
        return START_STICKY;
    }

    @Override public void onDestroy() {
        instance = null;
        h.removeCallbacksAndMessages(null);
        motion.shutdown();
        ble.stop();
        if (api != null) api.stop();
        if (rtsp != null) rtsp.stop();
        stopEncoder();
        stopMic();
        worker.shutdownNow();
        if (mqtt != null) mqtt.stop();
        if (leds != null) leds.shutdown();
        speaker.shutdown();
        removeShield();
        try { if (watcher != null) wm.removeView(watcher); } catch (Exception ignored) { }
        backlight(true);
        setBrightness(cfg.i(Cfg.BRIGHT));
        super.onDestroy();
    }

    /** Re-reads the settings: camera, Bluetooth proxy, MQTT, keep-on, brightness. */
    void applyConfig() {
        if (cfg.i(Cfg.KEEP_ON) == 1 && Settings.System.canWrite(this)) {
            try {
                Settings.System.putInt(getContentResolver(), Settings.System.SCREEN_OFF_TIMEOUT, Integer.MAX_VALUE);
            } catch (Exception e) { Log.w(TAG, "screen timeout", e); }
        }
        motion.setParams(cfg.i(Cfg.FPS), cfg.i(Cfg.CELL_DELTA), cfg.s(Cfg.CAMERA_SIZE));
        if (cfg.i(Cfg.MOTION_ON) == 1 || encoder != null) motion.start(); else motion.stop();
        applyRtsp();
        setBrightness(dimmed ? cfg.i(Cfg.DIM) : awakeBrightness());
        if (shield != null && !backlightOff) shield.setBackgroundColor(Color.argb(cfg.i(Cfg.SHIELD_ALPHA), 0, 0, 0));
        if (dimmed) {
            if (!"off".equals(cfg.s(Cfg.DIM_MODE)) && backlightOff) { backlight(true); backlightOff = false; }
            applyDimMode();
        }
        applyBle();
        restartMqtt();
        final Mqtt m = mqtt;
        if (m != null && m.connected() && !cfg.tr("en", "es").equals(discoveredLang)) {
            sender.execute(() -> onMqttConnected(m)); // every name again, in the new language
            return; // it ends with publishAll()
        }
        publishAll();
    }

    // ---------------------------------------------------------------- screen

    private final Runnable tick = new Runnable() {
        @Override public void run() {
            long now = SystemClock.uptimeMillis();
            if (!dimmed && now >= deadline) dim();
            if (motionOn && now >= motionOffAt) { motionOn = false; pub("motion", "OFF"); }
            if (now - lastWatch > 30_000) {
                lastWatch = now;
                watchdog(now);
                adbWatch(now);
                returnAdb(now);
                motion.checkStalled();
                if (motion.stuckMs() > 180_000) restartApp("the camera does not answer");
            }
            followLight(now);
            h.postDelayed(this, 250);
        }
    };

    void dim() {
        if (dimmed) return;
        dimmed = true;
        ignoreMotionUntil = SystemClock.uptimeMillis() + 2500; // the screen's own light changes the picture
        setBrightness(cfg.i(Cfg.DIM));
        addShield();
        applyDimMode();
        publishScreen();
        if (cfg.i(Cfg.RETURN_HOME) == 1) returnHome();
    }

    private static final String BL_POWER = "/sys/class/backlight/backlight/bl_power";
    private boolean backlightOff;

    /**
     * With "off", the backlight goes off (the LCD's backlight is what wears, and it saves power).
     * Android stays awake, so a touch still reaches the shield and wakes the panel; and the
     * camera keeps watching. Where the backlight cannot be switched, the shield turns opaque black.
     */
    private void applyDimMode() {
        if (!dimmed) return;
        boolean off = "off".equals(cfg.s(Cfg.DIM_MODE));
        if (off == backlightOff) return;
        boolean ok = backlight(!off);
        backlightOff = off;
        if (shield != null)
            shield.setBackgroundColor(off && !ok ? Color.BLACK : Color.argb(cfg.i(Cfg.SHIELD_ALPHA), 0, 0, 0));
    }

    /** FB_BLANK on the backlight: 0 = on, 4 = powered down. False if it cannot be written. */
    private boolean backlight(boolean on) {
        try (java.io.FileOutputStream f = new java.io.FileOutputStream(BL_POWER)) {
            f.write(on ? '0' : '4');
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * Brings the dashboard back to the front: if Home Assistant closed or someone left another app
     * open, the panel is on the dashboard again once it dims. The HOME intent goes to the dashboard
     * package explicitly (without it Android may show the "choose a home app" dialog), and when the
     * dashboard is already in front it does not redraw.
     */
    private void returnHome() {
        try {
            Intent i = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
                    .setPackage(cfg.s(Cfg.HOME_PKG)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            if (i.resolveActivity(getPackageManager()) == null) {
                i = getPackageManager().getLaunchIntentForPackage(cfg.s(Cfg.HOME_PKG));
                if (i == null) { Log.w(TAG, "return home: " + cfg.s(Cfg.HOME_PKG) + " not found"); return; }
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            }
            startActivity(i);
        } catch (Exception e) { Log.w(TAG, "return home", e); }
    }

    /** Wakes the screen if needed and keeps it on for at least `secs` seconds. */
    void wake(int secs) {
        long now = SystemClock.uptimeMillis();
        deadline = Math.max(deadline, now + secs * 1000L);
        if (!dimmed && watcher != null && (cfg.i(Cfg.AUTO_BRIGHT) == 1 || lastBrightness == cfg.i(Cfg.BRIGHT))) return;
        dimmed = false;
        ignoreMotionUntil = now + 2500;
        if (backlightOff) { backlight(true); backlightOff = false; }
        setBrightness(awakeBrightness());
        removeShield();
        publishScreen();
    }

    // ---- brightness after the light the camera sees

    private int target = -1;
    private long lastStep;

    /** The light in front of the panel, 0 (dark) to 100 (full light); -1 when the camera does not say. */
    private int lightPct() {
        float l = motion.light(), lo = cfg.i(Cfg.LIGHT_LO) / 10f, hi = cfg.i(Cfg.LIGHT_HI) / 10f;
        if (Float.isNaN(l) || hi <= lo) return -1;
        return Math.round(Math.max(0, Math.min(1, (l - lo) / (hi - lo))) * 100);
    }

    /** What the screen should have when on: bright_awake, or with auto_bright something from bright_dark up to it. */
    private int awakeBrightness() {
        int full = cfg.i(Cfg.BRIGHT), dark = Math.min(full, cfg.i(Cfg.BRIGHT_DARK)), pct = lightPct();
        return cfg.i(Cfg.AUTO_BRIGHT) != 1 || pct < 0 ? full : dark + (full - dark) * pct / 100;
    }

    /** Follows the light in small steps, and leaves small changes alone. */
    private void followLight(long now) {
        if (dimmed || cfg.i(Cfg.AUTO_BRIGHT) != 1) { target = -1; return; }
        if (target < 0) {
            if (now - lastStep < 2000) return;
            lastStep = now;
            int want = awakeBrightness();
            if (Math.abs(want - lastBrightness) < Math.max(4, lastBrightness / 8)) return;
            target = want;
        }
        int d = target - lastBrightness, step = d / 6 != 0 ? d / 6 : Integer.signum(d);
        if (d != 0) setBrightness(lastBrightness + step);
        if (lastBrightness == target) target = -1;
    }

    /**
     * The dashboard should be in front: when the panel is dimmed, or nobody touched it for two
     * minutes, and something else is in front (Home Assistant closed or crashed, another app left
     * open), bring the dashboard back.
     */
    private void watchdog(long now) {
        if (cfg.i(Cfg.RETURN_HOME) != 1) return;
        String fg = health.foreground();
        if (fg.isEmpty() || fg.equals(cfg.s(Cfg.HOME_PKG))) return;
        if (dimmed || now - lastTouchAt > 120_000) {
            Log.i(TAG, "watchdog: " + fg + " in front, back to the dashboard");
            returnHome();
        }
    }

    // ---------------------------------------------------------------- network adb

    /**
     * Network adb (no authorization and root on this firmware) stays off, and is switched on from
     * Home Assistant when needed: it then switches itself off after ADB_MINUTES, whoever switched
     * it on (Home Assistant, or Developer options on the panel). Needs WRITE_SECURE_SETTINGS.
     */
    private long adbOffAt;
    private boolean adbWasOn;

    boolean adbOn() {
        return Settings.Global.getInt(getContentResolver(), Settings.Global.ADB_ENABLED, 0) == 1;
    }

    /** False when the app may not change it (WRITE_SECURE_SETTINGS not granted). */
    synchronized boolean setAdb(boolean on) {
        try {
            Settings.Global.putInt(getContentResolver(), Settings.Global.ADB_ENABLED, on ? 1 : 0);
        } catch (SecurityException e) {
            Log.w(TAG, "adb: WRITE_SECURE_SETTINGS not granted");
            return false;
        }
        adbWasOn = on;
        adbOffAt = on ? SystemClock.uptimeMillis() + cfg.i(Cfg.ADB_MINUTES) * 60_000L : 0;
        Log.i(TAG, "adb " + (on ? "on for " + cfg.i(Cfg.ADB_MINUTES) + " min" : "off"));
        pub("adb/state", on ? "ON" : "OFF");
        return true;
    }

    // ---- the app's own use of adb: installing an update, rebooting

    private static final String BORROWED = "adb_borrowed", UPDATE_TO = "update_to";

    private interface AdbJob { void run(LocalAdb adb) throws Exception; }

    /**
     * Runs a job through the panel's own adbd, switching adb on for it if it is off. On an error adb
     * goes off again at once. Otherwise the job ends this process, and the next one switches it off
     * once it works (returnAdb): if a new version does not even start, adb is still there to fix it.
     */
    private void withOwnAdb(AdbJob job) throws Exception {
        usingAdb = true;
        boolean was = adbOn();
        try {
            if (!was) {
                cfg.p.edit().putBoolean(BORROWED, true).commit();
                if (!setAdb(true)) throw new java.io.IOException("WRITE_SECURE_SETTINGS not granted");
            }
            try (LocalAdb adb = LocalAdb.connect("127.0.0.1", 5555, 20_000)) { job.run(adb); }
        } catch (Exception e) {
            if (!was) { cfg.p.edit().remove(BORROWED).apply(); setAdb(false); }
            throw e;
        } finally {
            usingAdb = false;
        }
    }

    /** Switches off the adb a job left on, once this process has proved to work. */
    private void returnAdb(long now) {
        if (usingAdb || updating >= 0 || !cfg.p.getBoolean(BORROWED, false) || now - startedAt < 20_000) return;
        if (!cfg.s(Cfg.MQTT_HOST).isEmpty() && (mqtt == null || !mqtt.connected())) return;
        cfg.p.edit().remove(BORROWED).apply();
        setAdb(false);
    }

    /** Reboots the panel, which an app may not do by itself. */
    private void reboot() {
        Log.i(TAG, "rebooting the panel");
        worker.execute(() -> {
            try { withOwnAdb(adb -> adb.run("reboot:", null, 20_000, null)); }
            catch (Exception e) { Log.w(TAG, "reboot", e); }
        });
    }

    /** Ends the process: Android starts the service again in about a second. */
    private void restartApp(String why) {
        Log.i(TAG, "restarting the app: " + why);
        h.postDelayed(() -> android.os.Process.killProcess(android.os.Process.myPid()), 500);
    }

    private final Runnable updateCheck = new Runnable() {
        @Override public void run() {
            if (cfg.i(Cfg.UPDATE_CHECK) == 1) checkUpdate();
            h.postDelayed(this, 6 * 3600_000L);
        }
    };

    private void checkUpdate() {
        worker.execute(() -> {
            try {
                updater.check(cfg.s(Cfg.UPDATE_URL));
                updater.error = "";
                Log.i(TAG, "update: latest is " + updater.latest);
            } catch (Exception e) { Log.w(TAG, "update check: " + e); }
            publishUpdate();
        });
    }

    /** Only when asked to: nothing is installed by itself. */
    private void installUpdate() {
        if (updating >= 0) return;
        updating = 0;
        publishUpdate();
        worker.execute(() -> {
            try {
                updater.check(cfg.s(Cfg.UPDATE_URL)); // the release may have changed since the last look
                updater.error = "";
                if (!updater.available()) throw new java.io.IOException("there is no newer version");
                java.io.File f = updater.download(p -> { updating = p * 8 / 10; publishUpdate(); });
                updating = 90;
                publishUpdate();
                Log.i(TAG, "update: installing " + updater.latest);
                cfg.p.edit().putString(UPDATE_TO, updater.latest).commit();
                withOwnAdb(adb -> Updater.install(adb, f));
                return; // installed: Android is about to stop this process
            } catch (Exception e) {
                Log.w(TAG, "update", e);
                updater.error = String.valueOf(e.getMessage());
                cfg.p.edit().remove(UPDATE_TO).apply();
            }
            updating = -1;
            publishUpdate();
        });
    }

    private void publishUpdate() {
        try { pub("update/state", updater.json(updating)); } catch (Exception e) { Log.w(TAG, "update state", e); }
    }

    private synchronized void adbWatch(long now) {
        boolean on = adbOn();
        if (on && !adbWasOn) adbOffAt = now + cfg.i(Cfg.ADB_MINUTES) * 60_000L; // switched on elsewhere
        if (on != adbWasOn) pub("adb/state", on ? "ON" : "OFF");
        adbWasOn = on;
        if (on && adbOffAt > 0 && now >= adbOffAt) setAdb(false);
    }

    /** Opens a view of the dashboard (Home Assistant's deep link) and wakes the screen. */
    private void openPath(String path) {
        String p = path.trim();
        while (p.startsWith("/")) p = p.substring(1);
        try {
            Intent i = new Intent(Intent.ACTION_VIEW, android.net.Uri.parse("homeassistant://navigate/" + p))
                    .setPackage(cfg.s(Cfg.HOME_PKG)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(i);
            Log.i(TAG, "navigate: /" + p);
        } catch (Exception e) { Log.w(TAG, "navigate", e); }
        deadline = 0;
        wake(cfg.i(Cfg.TIMEOUT));
    }

    private void onTouchAnywhere() {
        touches++;
        lastTouchAt = SystemClock.uptimeMillis();
        deadline = SystemClock.uptimeMillis() + cfg.i(Cfg.TIMEOUT) * 1000L; // a touch restarts the full time
        if (dimmed) wake(cfg.i(Cfg.TIMEOUT));
    }

    private void setBrightness(int v) {
        lastBrightness = v;
        if (!Settings.System.canWrite(this)) return;
        ContentResolver cr = getContentResolver();
        try {
            Settings.System.putInt(cr, Settings.System.SCREEN_BRIGHTNESS_MODE, Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL);
            Settings.System.putInt(cr, Settings.System.SCREEN_BRIGHTNESS, v);
        } catch (Exception e) { Log.w(TAG, "brightness", e); }
    }

    /** A 1x1 overlay with WATCH_OUTSIDE_TOUCH: told about every touch on any app, without taking it. */
    @SuppressLint("ClickableViewAccessibility")
    private void addWatcher() {
        if (!Settings.canDrawOverlays(this)) return;
        WindowManager.LayoutParams lp = new WindowManager.LayoutParams(1, 1,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                        | WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH
                        | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT);
        lp.gravity = Gravity.TOP | Gravity.START;
        watcher = new View(this);
        watcher.setOnTouchListener((v, e) -> {
            int a = e.getActionMasked();
            if (a == MotionEvent.ACTION_OUTSIDE || a == MotionEvent.ACTION_DOWN) onTouchAnywhere();
            return false;
        });
        try { wm.addView(watcher, lp); } catch (Exception e) { watcher = null; Log.w(TAG, "watcher", e); }
    }

    /** Full-screen overlay while dimmed: eats the first touch (and can darken further). */
    @SuppressLint("ClickableViewAccessibility")
    private void addShield() {
        if (shield != null || !Settings.canDrawOverlays(this)) return;
        WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                        | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT);
        View v = new View(this);
        v.setBackgroundColor(Color.argb(cfg.i(Cfg.SHIELD_ALPHA), 0, 0, 0));
        v.setOnTouchListener((x, e) -> {
            if (e.getActionMasked() == MotionEvent.ACTION_DOWN) onTouchAnywhere();
            return true;
        });
        try { wm.addView(v, lp); shield = v; } catch (Exception e) { Log.w(TAG, "shield", e); }
    }

    private void removeShield() {
        if (shield == null) return;
        try { wm.removeView(shield); } catch (Exception ignored) { }
        shield = null;
    }

    boolean isDimmed() { return dimmed; }

    long secondsLeft() { return dimmed ? 0 : Math.max(0, (deadline - SystemClock.uptimeMillis()) / 1000); }

    // ---------------------------------------------------------------- camera

    @Override public void onMotionLevel(int pct) {
        if (cfg.i(Cfg.MOTION_ON) != 1) return; // the camera may be on only for the stream
        motionLevel = pct;
        levelHist[levelPos++ % levelHist.length] = pct;
        long now = SystemClock.uptimeMillis();
        if (Math.abs(pct - lastSentLevel) >= 2 && now - lastLevelSent > 1000 || now - lastLevelSent > 30000) {
            lastSentLevel = pct;
            lastLevelSent = now;
            pub("motion_level", String.valueOf(pct));
        }
        if (pct < cfg.i(Cfg.MOTION_PCT)) return;
        h.post(() -> {
            long t = SystemClock.uptimeMillis();
            if (t < ignoreMotionUntil) return;
            motionOffAt = t + 5000;
            if (!motionOn) { motionOn = true; pub("motion", "ON"); }
            wake(cfg.i(Cfg.MOTION_WAKE));
        });
    }

    @Override public void onCameraState(String s) {
        Log.i(TAG, "camera: " + s);
        h.post(() -> {
            cameraState = s;
            if (!s.startsWith("error")) {
                cameraErrorAt = 0;
                publishCameraProblem(false);
            } else if (cameraErrorAt == 0) {
                cameraErrorAt = SystemClock.uptimeMillis();
                h.postDelayed(() -> publishCameraProblem(false), CAMERA_PROBLEM_MS + 100);
            }
        });
    }

    /**
     * Only a failure that lasts is a problem: after a restart from the background Android refuses
     * the camera for an instant (onCameraBlocked), and a retry comes 15 s after any error.
     */
    private static final long CAMERA_PROBLEM_MS = 25_000;
    private long cameraErrorAt; // 0 = no error; main thread
    private boolean cameraProblem;

    private void publishCameraProblem(boolean always) {
        boolean p = cameraErrorAt != 0 && SystemClock.uptimeMillis() - cameraErrorAt >= CAMERA_PROBLEM_MS;
        if (p == cameraProblem && !always) return;
        cameraProblem = p;
        pub("camera_problem", p ? "ON" : "OFF");
    }

    private boolean dashboardAway;

    /** Another app in front counts once it is still there 5 s later: StartActivity passes in an instant. */
    private void publishDashboard(boolean again) {
        String fg = health.foreground();
        if (fg.isEmpty()) return;
        boolean front = fg.equals(cfg.s(Cfg.HOME_PKG));
        if (!front && !dashboardAway && !again) {
            h.postDelayed(() -> publishDashboard(true), 5_000);
            return;
        }
        dashboardAway = !front;
        pub("dashboard", front ? "ON" : "OFF");
    }

    private long lastForegroundRestart;
    private Notification notification;

    /**
     * Android 11 refuses the camera to a foreground service that was (re)started from the
     * background: after a crash, or by the system. StartActivity starts it again from the
     * foreground (allowed: the app may draw overlays), at most every two minutes.
     */
    @Override public void onCameraBlocked() {
        long now = SystemClock.uptimeMillis();
        if (now - lastForegroundRestart < 120_000 && lastForegroundRestart != 0) return;
        lastForegroundRestart = now;
        Log.i(TAG, "camera blocked: restarting the service from the foreground");
        h.post(() -> {
            try {
                startActivity(new Intent(this, StartActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                        | Intent.FLAG_ACTIVITY_NO_ANIMATION));
            } catch (Exception e) { Log.w(TAG, "start activity", e); }
        });
    }

    private int maxLevel10s() {
        int m = 0;
        for (int v : levelHist) m = Math.max(m, v);
        return m;
    }

    // ---------------------------------------------------------------- Bluetooth proxy

    private String apiKeyState = "";

    /**
     * Starts, stops or restarts the ESPHome API. A change of port, key or active connections
     * restarts it: the clients reconnect and read the new capabilities (Home Assistant only reads
     * them when it connects).
     */
    private void applyBle() {
        boolean want = cfg.i(Cfg.BLE_ON) == 1;
        String state = cfg.i(Cfg.API_PORT) + "|" + cfg.s(Cfg.API_KEY) + "|" + cfg.i(Cfg.API_PLAIN) + "|"
                + cfg.i(Cfg.BLE_ACTIVE) + "|" + cfg.s(Cfg.NAME) + "|" + cfg.s(Cfg.API_NAME);
        if (api != null && (!want || !state.equals(apiKeyState))) {
            api.stop();
            api = null;
            apiState = "off";
        }
        if (!want) { ble.stop(); return; }
        if (api == null) {
            byte[] psk = null;
            String key = cfg.s(Cfg.API_KEY);
            if (!key.isEmpty()) {
                try {
                    psk = android.util.Base64.decode(key, android.util.Base64.DEFAULT);
                    if (psk.length != 32) { Log.w(TAG, "api_key is not 32 bytes: ignored"); psk = null; }
                } catch (IllegalArgumentException e) { Log.w(TAG, "api_key is not base64: ignored"); }
            }
            // Home Assistant knows an ESPHome device by its name and refuses one that changed it, so
            // the name is fixed the first time: changing the language or device_name keeps it.
            String name = cfg.s(Cfg.API_NAME);
            if (name.isEmpty()) { name = hostname(cfg.s(Cfg.NAME)); cfg.setS(Cfg.API_NAME, name); }
            String mac = fakeMac(0);
            api = new EspApi(this, cfg.i(Cfg.API_PORT), name, cfg.s(Cfg.NAME), mac, fakeMac(1),
                    Build.HARDWARE + " Android " + Build.VERSION.RELEASE, psk, cfg.i(Cfg.API_PLAIN) == 1,
                    cfg.i(Cfg.BLE_ACTIVE) == 1, speaker, cfg.tr("Speaker", "Parlante"), this);
            apiKeyState = cfg.i(Cfg.API_PORT) + "|" + cfg.s(Cfg.API_KEY) + "|" + cfg.i(Cfg.API_PLAIN) + "|"
                    + cfg.i(Cfg.BLE_ACTIVE) + "|" + cfg.s(Cfg.NAME) + "|" + cfg.s(Cfg.API_NAME);
            api.start();
        }
        api.setGattLimit(cfg.i(Cfg.BLE_MAX));
        ble.start();
    }

    /** A new random Noise key for the ESPHome API (what Home Assistant asks for when adding it). */
    void newApiKey() {
        byte[] k = new byte[32];
        new java.security.SecureRandom().nextBytes(k);
        cfg.setS(Cfg.API_KEY, android.util.Base64.encodeToString(k, android.util.Base64.NO_WRAP));
        applyConfig();
    }

    @Override public void onAdvertisements(List<byte[]> ads) {
        EspApi a = api;
        if (a != null) a.sendAdvertisements(ads);
    }

    @Override public void onApiState(String s) { apiState = s; Log.i(TAG, "esphome api: " + s); }

    // ---------------------------------------------------------------- RTSP camera

    /** Starts, stops or restarts the RTSP server after the settings. */
    private void applyRtsp() {
        boolean want = cfg.i(Cfg.RTSP_ON) == 1;
        if (want && cfg.s(Cfg.RTSP_PASS).isEmpty()) {
            String abc = "abcdefghijkmnpqrstuvwxyz23456789";
            java.security.SecureRandom r = new java.security.SecureRandom();
            StringBuilder p = new StringBuilder();
            for (int i = 0; i < 12; i++) p.append(abc.charAt(r.nextInt(abc.length())));
            cfg.setS(Cfg.RTSP_PASS, p.toString());
        }
        String state = want + "|" + cfg.i(Cfg.RTSP_PORT) + "|" + cfg.s(Cfg.RTSP_USER) + "|" + cfg.s(Cfg.RTSP_PASS)
                + "|" + cfg.s(Cfg.RTSP_SIZE) + "|" + cfg.i(Cfg.RTSP_KBPS) + "|" + cfg.i(Cfg.RTSP_FPS)
                + "|" + cfg.i(Cfg.RTSP_AUDIO);
        if (state.equals(rtspState)) return;
        rtspState = state;
        if (rtsp != null) { rtsp.stop(); rtsp = null; }
        stopEncoder();
        stopMic();
        if (!want) return;
        rtsp = new RtspServer(cfg.i(Cfg.RTSP_PORT), "camera", cfg.s(Cfg.RTSP_USER), cfg.s(Cfg.RTSP_PASS),
                cfg.i(Cfg.RTSP_AUDIO) == 1, this);
        rtsp.start();
        Log.i(TAG, "rtsp on port " + cfg.i(Cfg.RTSP_PORT));
    }

    /** RtspServer: a client asked for the stream. */
    @Override public synchronized VideoEncoder ensureEncoder() {
        if (encoder != null) return encoder;
        try {
            String[] wh = cfg.s(Cfg.RTSP_SIZE).split("x");
            final RtspServer r = rtsp;
            VideoEncoder e = new VideoEncoder(Integer.parseInt(wh[0]), Integer.parseInt(wh[1]), cfg.i(Cfg.RTSP_FPS),
                    cfg.i(Cfg.RTSP_KBPS) * 1000, (nals, pts, key) -> { if (r != null) r.onAccessUnit(nals, pts, key); });
            android.view.Surface s = e.start();
            encoder = e;
            h.post(() -> {
                motion.setParams(cfg.i(Cfg.FPS), cfg.i(Cfg.CELL_DELTA), cfg.s(Cfg.CAMERA_SIZE));
                motion.start();
                motion.setStreamSurface(s);
            });
            return e;
        } catch (Exception ex) {
            Log.w(TAG, "encoder", ex);
            return null;
        }
    }

    /** RtspServer: clients playing changed. With nobody watching, the encoder stops after 10 s. */
    @Override public void onClients(int playing, int listening) {
        pub("rtsp_clients", String.valueOf(playing));
        if (listening > 0) startMic(); else stopMic();
        h.removeCallbacks(idleStream);
        if (playing == 0) h.postDelayed(idleStream, 10_000);
    }

    /** The microphone is open only while a client takes the sound. */
    private synchronized void startMic() {
        if (mic != null && mic.running()) return;
        final RtspServer r = rtsp;
        if (r == null) return;
        mic = new Microphone(r::onAudio);
        mic.start();
    }

    private synchronized void stopMic() {
        if (mic != null) mic.stop();
        mic = null;
    }

    private final Runnable idleStream = () -> {
        RtspServer r = rtsp;
        if (r == null || r.playing() == 0) stopEncoder();
    };

    private synchronized void stopEncoder() {
        if (encoder == null) return;
        motion.setStreamSurface(null);
        final VideoEncoder e = encoder;
        encoder = null;
        h.postDelayed(e::stop, 1500); // after the camera let go of its surface
        if (cfg.i(Cfg.MOTION_ON) != 1) motion.stop();
        Log.i(TAG, "rtsp: nobody watching, encoder off");
    }

    @Override public void onSpeakerState() {
        EspApi a = api;
        if (a != null) a.pushSpeakerState();
    }

    /**
     * A stable, locally administered MAC derived from ANDROID_ID: Home Assistant keys ESPHome
     * devices by MAC, and Android 11 hides the real ones from apps.
     */
    private String fakeMac(int variant) {
        try {
            byte[] d = MessageDigest.getInstance("SHA-256").digest((devId + "wallpanel").getBytes("UTF-8"));
            d[0] = (byte) ((d[0] & 0xFC) | 0x02);
            d[5] = (byte) (d[5] ^ variant);
            StringBuilder s = new StringBuilder();
            for (int i = 0; i < 6; i++) s.append(i == 0 ? "" : ":").append(String.format("%02X", d[i] & 0xff));
            return s.toString();
        } catch (Exception e) {
            return "02:00:00:00:00:0" + variant;
        }
    }

    /** ESPHome node names are hostnames: lowercase, digits and '-', at most 31 characters. */
    static String hostname(String s) {
        String n = java.text.Normalizer.normalize(s.toLowerCase(), java.text.Normalizer.Form.NFD)
                .replaceAll("\\p{M}+", "").replaceAll("[^a-z0-9]+", "-").replaceAll("^-|-$", "");
        if (n.isEmpty()) n = "wall-panel";
        return n.length() > 31 ? n.substring(0, 31) : n;
    }

    // ---------------------------------------------------------------- MQTT / Home Assistant

    private void restartMqtt() {
        String host = cfg.s(Cfg.MQTT_HOST);
        String key = host + cfg.i(Cfg.MQTT_PORT) + cfg.s(Cfg.MQTT_USER) + cfg.s(Cfg.MQTT_PASS).hashCode();
        if (mqtt != null && key.equals(mqttKey)) return;
        if (mqtt != null) { final Mqtt old = mqtt; new Thread(old::stop).start(); mqtt = null; }
        mqttKey = key;
        if (host.isEmpty()) { mqttState = "not configured"; return; }
        mqttState = "connecting…";
        mqtt = new Mqtt(host, cfg.i(Cfg.MQTT_PORT), cfg.s(Cfg.MQTT_USER), cfg.s(Cfg.MQTT_PASS),
                prefix + "-" + devId, base + "/status", this);
        mqtt.start();
    }

    @Override public void onMqttState(String s) { mqttState = s; Log.i(TAG, "mqtt: " + s); }

    /**
     * Unique id of an entity. Panels set up with the first version ("atenuador", in Spanish) keep
     * their old ids so Home Assistant keeps the same entities.
     */
    private String uid(String key) {
        String k = key;
        if ("atenuador".equals(prefix)) {
            switch (key) {
                case "screen": k = "pantalla"; break;
                case "motion": k = "movimiento"; break;
                case "motion_level": k = "nivel"; break;
                case "camera": k = "camara"; break;
                case "leds": k = "tiras"; break;
            }
        }
        return prefix + "_" + devId + "_" + k;
    }

    @Override public void onMqttConnected(Mqtt m) {
        discoveredLang = cfg.tr("en", "es");
        try {
            JSONObject dev = new JSONObject()
                    .put("identifiers", new JSONArray().put(prefix + "_" + devId))
                    .put("name", cfg.s(Cfg.NAME))
                    .put("manufacturer", Build.MANUFACTURER)
                    .put("model", Build.MODEL + " (Android " + Build.VERSION.RELEASE + ")")
                    .put("sw_version", "Wall Panel Companion " + BuildInfo.VERSION);
            String p = "homeassistant/";

            m.publish(p + "light/" + uid("screen") + "/config", entity(dev, "screen", cfg.tr("Screen", "Pantalla"), "mdi:tablet-dashboard")
                    .put("cmd_t", base + "/screen/set").put("stat_t", base + "/screen/state")
                    .put("bri_cmd_t", base + "/bright_awake/set").put("bri_stat_t", base + "/bright_awake/state")
                    .put("bri_scl", 255).toString(), true);

            m.publish(p + "binary_sensor/" + uid("motion") + "/config", entity(dev, "motion", cfg.tr("Motion nearby", "Movimiento cerca"), null)
                    .put("stat_t", base + "/motion").put("dev_cla", "motion").toString(), true);

            m.publish(p + "sensor/" + uid("motion_level") + "/config", entity(dev, "motion_level", cfg.tr("Motion level", "Nivel de movimiento"), "mdi:motion-sensor")
                    .put("stat_t", base + "/motion_level").put("unit_of_meas", "%")
                    .put("stat_cla", "measurement").put("ent_cat", "diagnostic").toString(), true);

            m.publish(p + "switch/" + uid("camera") + "/config", entity(dev, "camera", cfg.tr("Camera detection", "Detección por cámara"), "mdi:cctv")
                    .put("cmd_t", base + "/motion_enabled/set").put("stat_t", base + "/motion_enabled/state")
                    .put("ent_cat", "config").toString(), true);

            m.publish(p + "switch/" + uid("ble") + "/config", entity(dev, "ble", cfg.tr("Bluetooth proxy", "Proxy Bluetooth"), "mdi:bluetooth-connect")
                    .put("cmd_t", base + "/ble_enabled/set").put("stat_t", base + "/ble_enabled/state")
                    .put("ent_cat", "config").toString(), true);

            m.publish(p + "switch/" + uid("return_home") + "/config", entity(dev, "return_home", cfg.tr("Back to dashboard when dimming", "Volver al dashboard al atenuar"), "mdi:home-import-outline")
                    .put("cmd_t", base + "/return_home/set").put("stat_t", base + "/return_home/state")
                    .put("ent_cat", "config").toString(), true);

            m.publish(p + "switch/" + uid("ble_active") + "/config", entity(dev, "ble_active", cfg.tr("Bluetooth active connections", "Conexiones Bluetooth activas"), "mdi:bluetooth-transfer")
                    .put("cmd_t", base + "/ble_active/set").put("stat_t", base + "/ble_active/state")
                    .put("ent_cat", "config").toString(), true);

            m.publish(p + "switch/" + uid("adb") + "/config", entity(dev, "adb", cfg.tr("Network adb", "ADB por red"), "mdi:console-network")
                    .put("cmd_t", base + "/adb/set").put("stat_t", base + "/adb/state")
                    .put("ent_cat", "config").toString(), true);
            number(m, dev, Cfg.ADB_MINUTES, cfg.tr("Network adb off after", "ADB: apagar tras"), "min", 15, 1440, 15, "mdi:timer-lock-outline");
            m.publish(p + "select/" + uid("dim_mode") + "/config", entity(dev, "dim_mode", cfg.tr("With nobody around", "Cuando no hay nadie"), "mdi:monitor-shimmer")
                    .put("cmd_t", base + "/dim_mode/set").put("stat_t", base + "/dim_mode/state")
                    .put("options", new JSONArray().put(dimLabel("dim")).put(dimLabel("off")))
                    .put("ent_cat", "config").toString(), true);
            m.publish(p + "select/" + uid("lang") + "/config", entity(dev, "lang", cfg.tr("Language", "Idioma"), "mdi:translate")
                    .put("cmd_t", base + "/lang/set").put("stat_t", base + "/lang/state")
                    .put("options", new JSONArray().put(LANG_AUTO).put(LANG_EN).put(LANG_ES))
                    .put("ent_cat", "config").toString(), true);
            m.publish(p + "switch/" + uid("rtsp") + "/config", entity(dev, "rtsp", cfg.tr("RTSP camera", "Cámara RTSP"), "mdi:cctv")
                    .put("cmd_t", base + "/rtsp_enabled/set").put("stat_t", base + "/rtsp_enabled/state")
                    .put("ent_cat", "config").toString(), true);
            m.publish(p + "sensor/" + uid("rtsp_clients") + "/config", entity(dev, "rtsp_clients", cfg.tr("RTSP clients", "Clientes RTSP"), "mdi:account-eye")
                    .put("stat_t", base + "/rtsp_clients").put("ent_cat", "diagnostic").toString(), true);
            // the panel's health
            m.publish(p + "sensor/" + uid("soc_temp") + "/config", entity(dev, "soc_temp", cfg.tr("SoC temperature", "Temperatura del SoC"), null)
                    .put("stat_t", base + "/soc_temp").put("unit_of_meas", "°C").put("dev_cla", "temperature")
                    .put("stat_cla", "measurement").put("ent_cat", "diagnostic").toString(), true);
            m.publish(p + "sensor/" + uid("ram_free") + "/config", entity(dev, "ram_free", cfg.tr("Free RAM", "RAM libre"), "mdi:memory")
                    .put("stat_t", base + "/ram_free").put("unit_of_meas", "MB").put("stat_cla", "measurement")
                    .put("ent_cat", "diagnostic").toString(), true);
            m.publish(p + "sensor/" + uid("storage_free") + "/config", entity(dev, "storage_free", cfg.tr("Free storage", "Almacenamiento libre"), "mdi:harddisk")
                    .put("stat_t", base + "/storage_free").put("unit_of_meas", "%").put("stat_cla", "measurement")
                    .put("ent_cat", "diagnostic").toString(), true);
            m.publish(p + "sensor/" + uid("load") + "/config", entity(dev, "load", cfg.tr("CPU load", "Carga de CPU"), "mdi:chip")
                    .put("stat_t", base + "/load").put("stat_cla", "measurement").put("ent_cat", "diagnostic").toString(), true);
            m.publish(p + "sensor/" + uid("boot") + "/config", entity(dev, "boot", cfg.tr("Up since", "Encendida desde"), "mdi:restart")
                    .put("stat_t", base + "/boot").put("dev_cla", "timestamp").put("ent_cat", "diagnostic").toString(), true);
            m.publish(p + "binary_sensor/" + uid("dashboard") + "/config", entity(dev, "dashboard", cfg.tr("Dashboard in front", "Dashboard al frente"), "mdi:view-dashboard")
                    .put("stat_t", base + "/dashboard").put("ent_cat", "diagnostic").toString(), true);
            m.publish(p + "binary_sensor/" + uid("camera_problem") + "/config", entity(dev, "camera_problem", cfg.tr("Camera problem", "Problema con la cámara"), null)
                    .put("stat_t", base + "/camera_problem").put("dev_cla", "problem").put("ent_cat", "diagnostic").toString(), true);
            m.publish(p + "sensor/" + uid("light") + "/config", entity(dev, "light", cfg.tr("Ambient light", "Luz ambiente"), "mdi:theme-light-dark")
                    .put("stat_t", base + "/light").put("unit_of_meas", "%").put("stat_cla", "measurement").put("ent_cat", "diagnostic").toString(), true);
            m.publish(p + "switch/" + uid("auto_bright") + "/config", entity(dev, "auto_bright", cfg.tr("Automatic brightness", "Brillo automático"), "mdi:brightness-auto")
                    .put("cmd_t", base + "/auto_bright/set").put("stat_t", base + "/auto_bright/state")
                    .put("ent_cat", "config").toString(), true);
            number(m, dev, Cfg.BRIGHT_DARK, cfg.tr("Brightness in the dark", "Brillo a oscuras"), null, 1, 255, 1, "mdi:brightness-3");
            m.publish(p + "switch/" + uid("rtsp_audio") + "/config", entity(dev, "rtsp_audio", cfg.tr("RTSP sound", "Sonido RTSP"), "mdi:microphone")
                    .put("cmd_t", base + "/rtsp_audio/set").put("stat_t", base + "/rtsp_audio/state")
                    .put("ent_cat", "config").toString(), true);
            m.publish(p + "update/" + uid("update") + "/config", entity(dev, "update", cfg.tr("Update", "Actualización"), null)
                    .put("cmd_t", base + "/update/set").put("stat_t", base + "/update/state").put("payload_install", "install")
                    .put("dev_cla", "firmware").toString(), true);
            m.publish(p + "button/" + uid("reboot") + "/config", entity(dev, "reboot", cfg.tr("Restart panel", "Reiniciar tablet"), null)
                    .put("cmd_t", base + "/reboot/set").put("dev_cla", "restart").put("ent_cat", "config").toString(), true);
            m.publish(p + "button/" + uid("restart_app") + "/config", entity(dev, "restart_app", cfg.tr("Restart app", "Reiniciar app"), "mdi:application-cog-outline")
                    .put("cmd_t", base + "/restart_app/set").put("ent_cat", "config").toString(), true);
            m.publish(p + "button/" + uid("go_home") + "/config", entity(dev, "go_home", cfg.tr("Back to dashboard", "Volver al dashboard"), "mdi:home-import-outline")
                    .put("cmd_t", base + "/go_home/set").toString(), true);
            m.publish(p + "text/" + uid("navigate") + "/config", entity(dev, "navigate", cfg.tr("Open view", "Abrir vista"), "mdi:link-variant")
                    .put("cmd_t", base + "/navigate/set").put("max", 255).toString(), true);
            m.publish(p + "notify/" + uid("say") + "/config", entity(dev, "say", cfg.tr("Say", "Decir"), "mdi:account-voice")
                    .put("cmd_t", base + "/say/set").toString(), true);

            m.publish(p + "sensor/" + uid("ble_rate") + "/config", entity(dev, "ble_rate", cfg.tr("BLE advertisements", "Anuncios BLE"), "mdi:bluetooth-audio")
                    .put("stat_t", base + "/ble_rate").put("unit_of_meas", "/min")
                    .put("stat_cla", "measurement").put("ent_cat", "diagnostic").toString(), true);

            number(m, dev, Cfg.TIMEOUT, cfg.tr("Time to dim", "Tiempo hasta atenuar"), "s", 5, 3600, 5, "mdi:timer-outline");
            number(m, dev, Cfg.DIM, cfg.tr("Dimmed brightness", "Brillo atenuado"), null, 0, 255, 1, "mdi:brightness-4");
            number(m, dev, Cfg.MOTION_PCT, cfg.tr("Motion threshold", "Umbral de movimiento"), "%", 1, 90, 1, "mdi:tune");
            number(m, dev, Cfg.MOTION_WAKE, cfg.tr("On after motion", "Encendida por movimiento"), "s", 2, 600, 1, "mdi:walk");
            number(m, dev, Cfg.BLE_MAX, cfg.tr("Bluetooth connections at once", "Conexiones Bluetooth simultáneas"), null, 1, 7, 1, "mdi:bluetooth-settings");
            number(m, dev, Cfg.SHIELD_ALPHA, cfg.tr("Extra darkening", "Oscurecimiento extra"), null, 0, 230, 5, "mdi:circle-half-full");

            if (leds != null) {
                JSONArray fx = new JSONArray();
                for (String e : Leds.EFFECTS) fx.put(Leds.label(e, cfg.es()));
                m.publish(p + "light/" + uid("leds") + "/config", entity(dev, "leds", cfg.tr("LED strips", "Tiras LED"), "mdi:led-strip-variant")
                        .put("cmd_t", base + "/led/set").put("stat_t", base + "/led/state")
                        .put("rgb_cmd_t", base + "/led_rgb/set").put("rgb_stat_t", base + "/led_rgb/state")
                        .put("fx_cmd_t", base + "/led_effect/set").put("fx_stat_t", base + "/led_effect/state")
                        .put("fx_list", fx).toString(), true);
            }

            m.subscribe(base + "/+/set");
            m.publish(base + "/status", "online", true);
            publishAll();
        } catch (Exception e) {
            Log.w(TAG, "discovery", e);
        }
    }

    private JSONObject entity(JSONObject dev, String key, String name, String icon) throws Exception {
        JSONObject o = new JSONObject().put("uniq_id", uid(key)).put("obj_id", uid(key)).put("name", name)
                .put("avty_t", base + "/status").put("dev", dev);
        if (icon != null) o.put("ic", icon);
        return o;
    }

    private void number(Mqtt m, JSONObject dev, String key, String name, String unit,
                        int min, int max, int step, String icon) throws Exception {
        JSONObject o = entity(dev, key, name, icon)
                .put("cmd_t", base + "/" + key + "/set").put("stat_t", base + "/" + key + "/state")
                .put("min", min).put("max", max).put("step", step).put("mode", "box").put("ent_cat", "config");
        if (unit != null) o.put("unit_of_meas", unit);
        m.publish("homeassistant/number/" + uid(key) + "/config", o.toString(), true);
    }

    @Override public void onMqttMessage(String topic, String payload, boolean retained) {
        if (!topic.startsWith(base + "/") || !topic.endsWith("/set")) return;
        final String key = topic.substring(base.length() + 1, topic.length() - 4);
        final String val = payload.trim();
        if (key.startsWith("led")) { h.post(() -> handleLed(key, val)); return; }
        if (key.equals("say")) { // text, or {"text": "...", "lang": "es-AR"}
            String text = val, lang = cfg.es() ? "es" : "en";
            if (val.startsWith("{")) {
                try {
                    JSONObject o = new JSONObject(val);
                    text = o.optString("text", "");
                    lang = o.optString("lang", lang);
                } catch (Exception ignored) { }
            }
            if (!text.isEmpty()) speaker.say(text, lang);
            return;
        }
        // the default dashboard: Home Assistant's deep link with no path (it reloads the page)
        if (key.equals("go_home")) { h.post(() -> openPath("")); return; }
        if (key.equals("navigate")) { h.post(() -> openPath(val)); return; }
        if (key.equals("adb")) {
            h.post(() -> { cfg.p.edit().remove(BORROWED).apply(); setAdb(val.equalsIgnoreCase("ON")); });
            return;
        }
        if (key.equals("reboot") || key.equals("restart_app") || key.equals("update")) {
            // a retained one would come back at every connection: a restart loop
            if (retained) { Log.w(TAG, key + ": retained command ignored"); return; }
            h.post(() -> {
                if (key.equals("reboot")) reboot();
                else if (key.equals("restart_app")) restartApp("asked from Home Assistant");
                else if (val.equalsIgnoreCase("install")) installUpdate();
                else checkUpdate();
            });
            return;
        }
        h.post(() -> {
            switch (key) {
                case "lang": {
                    String l = val.toLowerCase();
                    cfg.setS(Cfg.LANG, l.startsWith("en") ? "en" : l.startsWith("es") ? "es" : "");
                    applyConfig();
                    break;
                }
                case "dim_mode": {
                    String v = val.equalsIgnoreCase("off") || val.equals(dimLabel("off"))
                            || val.equalsIgnoreCase("Turn the screen off") || val.equalsIgnoreCase("Apagar pantalla") ? "off" : "dim";
                    cfg.setS(Cfg.DIM_MODE, v);
                    applyConfig();
                    break;
                }
                case "screen":
                    deadline = 0;
                    if (val.equalsIgnoreCase("OFF")) dim(); else wake(cfg.i(Cfg.TIMEOUT));
                    break;
                case "motion_enabled":
                case "ble_enabled":
                case "ble_active":
                case "rtsp_enabled":
                case "return_home":
                case "rtsp_audio":
                case "auto_bright":
                    cfg.setI(key, val.equalsIgnoreCase("ON") ? 1 : 0);
                    applyConfig();
                    break;
                default:
                    for (String k : Cfg.INTS) {
                        if (!k.equals(key)) continue;
                        try { cfg.setI(k, (int) Math.round(Double.parseDouble(val))); } catch (Exception ignored) { }
                        if (Cfg.BRIGHT.equals(k)) { deadline = 0; wake(cfg.i(Cfg.TIMEOUT)); }
                        applyConfig();
                    }
            }
        });
    }

    /**
     * led: ON/OFF · led_rgb: "r,g,b" · led_effect: id or name ·
     * led_notify: {"color":"red","effect":"blink","seconds":10}, a colour name, or "off" to cancel
     */
    void handleLed(String key, String val) {
        if (leds == null) return;
        switch (key) {
            case "led":
                leds.set(val.equalsIgnoreCase("ON"), 0, null);
                break;
            case "led_rgb": {
                int m = Leds.parseColor(val);
                leds.set(m != 0, m, null); // HA sends the colour, then ON; black turns it off
                break;
            }
            case "led_effect":
                leds.set(true, 0, val);
                break;
            case "led_notify":
                if (val.equalsIgnoreCase("off")) { leds.cancelNotify(); return; }
                try {
                    JSONObject o = val.startsWith("{") ? new JSONObject(val) : new JSONObject().put("color", val);
                    leds.notify(Leds.parseColor(o.optString("color", "red")),
                            o.optString("effect", "blink"), o.optInt("seconds", 10));
                } catch (Exception e) { Log.w(TAG, "led_notify", e); }
                return; // a notification does not change the saved state
        }
        cfg.p.edit().putBoolean("led_on", leds.isOn()).putInt("led_mask", leds.mask())
                .putString("led_effect", leds.effect()).apply();
        publishLeds();
    }

    private void publishLeds() {
        if (leds == null) return;
        pub("led/state", leds.isOn() ? "ON" : "OFF");
        pub("led_rgb/state", Leds.toRgb(leds.mask()));
        pub("led_effect/state", Leds.label(leds.effect(), cfg.es()));
    }

    private void publishScreen() { pub("screen/state", dimmed ? "OFF" : "ON"); }

    void publishAll() {
        publishScreen();
        for (String k : new String[]{Cfg.TIMEOUT, Cfg.DIM, Cfg.MOTION_PCT, Cfg.MOTION_WAKE, Cfg.SHIELD_ALPHA, Cfg.BRIGHT, Cfg.BLE_MAX, Cfg.BRIGHT_DARK})
            pub(k + "/state", String.valueOf(cfg.i(k)));
        pub("motion_enabled/state", cfg.i(Cfg.MOTION_ON) == 1 ? "ON" : "OFF");
        pub("ble_enabled/state", cfg.i(Cfg.BLE_ON) == 1 ? "ON" : "OFF");
        pub("return_home/state", cfg.i(Cfg.RETURN_HOME) == 1 ? "ON" : "OFF");
        pub("ble_active/state", cfg.i(Cfg.BLE_ACTIVE) == 1 ? "ON" : "OFF");
        pub("rtsp_enabled/state", cfg.i(Cfg.RTSP_ON) == 1 ? "ON" : "OFF");
        pub("rtsp_audio/state", cfg.i(Cfg.RTSP_AUDIO) == 1 ? "ON" : "OFF");
        pub("auto_bright/state", cfg.i(Cfg.AUTO_BRIGHT) == 1 ? "ON" : "OFF");
        publishUpdate();
        pub("dim_mode/state", dimLabel(cfg.s(Cfg.DIM_MODE)));
        pub("lang/state", langLabel());
        pub("adb/state", adbOn() ? "ON" : "OFF");
        pub(Cfg.ADB_MINUTES + "/state", String.valueOf(cfg.i(Cfg.ADB_MINUTES)));
        pub("motion", motionOn ? "ON" : "OFF");
        publishLeds();
        h.post(this::publishHealth);
        h.removeCallbacks(bleRate);
        h.postDelayed(bleRate, 60_000);
    }

    private final Runnable bleRate = new Runnable() {
        @Override public void run() {
            pub("ble_rate", String.valueOf(api == null ? 0 : ble.perMinute()));
            publishHealth();
            h.postDelayed(this, 60_000);
        }
    };

    // each language by its own name, whatever the language of the rest
    private static final String LANG_AUTO = "Auto", LANG_EN = "English", LANG_ES = "Español";

    private String langLabel() {
        String l = cfg.s(Cfg.LANG);
        return "en".equals(l) ? LANG_EN : "es".equals(l) ? LANG_ES : LANG_AUTO;
    }

    private String dimLabel(String mode) {
        return "off".equals(mode) ? cfg.tr("Turn the screen off", "Apagar pantalla") : cfg.tr("Dim", "Atenuar");
    }

    private void publishHealth() {
        float t = health.socTemp(), ld = health.load();
        if (!Float.isNaN(t)) pub("soc_temp", String.format(java.util.Locale.US, "%.1f", t));
        if (!Float.isNaN(ld)) pub("load", String.format(java.util.Locale.US, "%.2f", ld));
        pub("ram_free", String.valueOf(health.ramAvailableMb()));
        pub("storage_free", String.valueOf(health.storageFreePct()));
        pub("boot", java.time.Instant.ofEpochSecond(health.bootEpoch()).toString());
        int light = lightPct();
        if (light >= 0) pub("light", String.valueOf(light));
        publishCameraProblem(true);
        publishDashboard(false);
    }

    private void pub(String sub, String payload) {
        final Mqtt m = mqtt;
        if (m == null || !m.connected()) return;
        final boolean retain = !sub.equals("motion_level") && !sub.equals("ble_rate") && !sub.equals("load");
        sender.execute(() -> {
            try { m.publish(base + "/" + sub, payload, retain); } catch (Exception ignored) { }
        });
    }

    /** adb shell dumpsys activity service com.charlie.wallpanel/.PanelService */
    @Override protected void dump(FileDescriptor fd, PrintWriter w, String[] args) {
        w.println("version=" + BuildInfo.VERSION + " prefix=" + prefix + " lang=" + (cfg.es() ? "es" : "en"));
        w.println("adb=" + (adbOn() ? "on, off in " + Math.max(0, (adbOffAt - SystemClock.uptimeMillis()) / 60_000) + " min" : "off"));
        w.println("dim_mode=" + cfg.s(Cfg.DIM_MODE) + " backlight=" + (backlightOff ? "off" : "on"));
        w.println("screen=" + (dimmed ? "dimmed" : "on") + " left=" + secondsLeft() + "s touches=" + touches);
        w.println("motion=" + motionLevel + "% threshold=" + cfg.i(Cfg.MOTION_PCT) + "% max10s=" + maxLevel10s()
                + " motionOn=" + motionOn);
        w.println("camera=" + cameraState + " light=" + motion.meter() + " " + lightPct() + "%");
        w.println("brightness=" + lastBrightness + " auto=" + cfg.i(Cfg.AUTO_BRIGHT) + " update: latest=" + updater.latest
                + (updating >= 0 ? " installing " + updating + "%" : "") + (updater.error.isEmpty() ? "" : " error: " + updater.error));
        w.println("mqtt=" + mqttState);
        w.println("ble=" + ble.state + " adverts/min=" + ble.perMinute() + " api=" + apiState
                + (api != null ? " clients=" + api.clientsDescription() : ""));
        w.println("ble_active=" + cfg.i(Cfg.BLE_ACTIVE) + " max=" + cfg.i(Cfg.BLE_MAX) + " gatt=" + (api != null ? api.gattDescription() : "off")
                + " encryption=" + (api != null && api.encrypted() ? "noise" + (cfg.i(Cfg.API_PLAIN) == 1 ? "+plaintext" : "") : "off"));
        if (!cfg.s(Cfg.API_KEY).isEmpty()) w.println("api_key=" + cfg.s(Cfg.API_KEY));
        w.println("rtsp=" + (rtsp == null ? "off" : "rtsp://" + cfg.s(Cfg.RTSP_USER) + ":" + cfg.s(Cfg.RTSP_PASS)
                + "@<panel>:" + cfg.i(Cfg.RTSP_PORT) + "/camera clients=" + rtsp.describe())
                + " encoder=" + (encoder == null ? "off" : encoder.width + "x" + encoder.height + " frames=" + encoder.frames)
                + " mic=" + (mic != null && mic.running() ? mic.level + " dB" : "off"));
        w.println("health: soc=" + health.socTemp() + "C load=" + health.load() + " ram=" + health.ramAvailableMb()
                + "MB storage=" + health.storageFreePct() + "% front=" + health.foreground()
                + " speaker=" + speaker.state() + " vol=" + speaker.volume());
        w.println("overlay=" + Settings.canDrawOverlays(this) + " settings=" + Settings.System.canWrite(this)
                + " watcher=" + (watcher != null) + " shield=" + (shield != null));
        w.println(leds == null ? "leds=unavailable" : "leds=" + (leds.isOn() ? "ON" : "OFF")
                + " rgb=" + Leds.toRgb(leds.mask()) + " effect=" + leds.effect());
        StringBuilder sb = new StringBuilder("cfg:");
        for (String k : Cfg.INTS) sb.append(' ').append(k).append('=').append(cfg.i(k));
        sb.append(" mqtt_host=").append(cfg.s(Cfg.MQTT_HOST))
                .append(" mqtt_pass=").append(cfg.s(Cfg.MQTT_PASS).isEmpty() ? "no" : "set");
        w.println(sb);
    }
}
