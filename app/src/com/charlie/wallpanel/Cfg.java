package com.charlie.wallpanel;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Bundle;

import java.util.Locale;

/** Persistent settings. Every key can also be set with an intent extra (see README). */
final class Cfg {
    static final String TIMEOUT = "timeout_s";          // no activity -> dim
    static final String BRIGHT = "bright_awake";        // 1..255
    static final String DIM = "bright_dim";             // 0..255
    static final String SHIELD_ALPHA = "shield_alpha";  // 0..230, extra black layer while dimmed
    static final String MOTION_ON = "motion_enabled";   // 0/1
    static final String MOTION_PCT = "motion_pct";      // % of the image that must change
    static final String MOTION_WAKE = "motion_wake_s";  // how long motion keeps the screen on
    static final String CELL_DELTA = "cell_delta";      // luma change per grid cell (0..255)
    static final String FPS = "camera_fps";
    static final String KEEP_ON = "keep_screen_on";     // 0/1: never let Android turn the screen off
    static final String BLE_ON = "ble_enabled";         // 0/1: ESPHome Bluetooth proxy
    static final String BLE_ACTIVE = "ble_active";      // 0/1: also GATT connections (active proxy)
    static final String BLE_MAX = "ble_max_connections"; // GATT connections at once (1..7)
    static final String RTSP_ON = "rtsp_enabled";       // 0/1: H.264 over RTSP (Frigate)
    static final String RTSP_PORT = "rtsp_port";
    static final String RTSP_KBPS = "rtsp_kbps";
    static final String RTSP_FPS = "rtsp_fps";
    static final String RTSP_USER = "rtsp_user";
    static final String RTSP_PASS = "rtsp_pass";        // empty when enabling: one is generated
    static final String RTSP_SIZE = "rtsp_size";        // "WxH"
    static final String RTSP_AUDIO = "rtsp_audio";      // 0/1: the microphone in the RTSP stream
    static final String AUTO_BRIGHT = "auto_bright";    // 0/1: brightness after the light the camera sees
    static final String BRIGHT_DARK = "bright_dark";    // with it: the brightness in the dark (bright_awake in full light)
    static final String LIGHT_LO = "light_lo";          // the light readings (x10) taken as dark and as full light
    static final String LIGHT_HI = "light_hi";
    static final String UPDATE_CHECK = "update_check";  // 0/1: ask GitHub for new releases every six hours
    static final String UPDATE_URL = "update_url";      // the "latest release" JSON
    static final String API_PLAIN = "api_plaintext";    // 0/1: with a key, still accept plaintext clients
    static final String API_KEY = "api_key";            // base64 32-byte Noise key; "" = no encryption
    static final String API_PORT = "api_port";          // ESPHome native API port
    static final String RETURN_HOME = "return_home";    // 0/1: back to the dashboard when dimming
    static final String MQTT_PORT = "mqtt_port";
    static final String MQTT_HOST = "mqtt_host";
    static final String MQTT_USER = "mqtt_user";
    static final String MQTT_PASS = "mqtt_pass";
    static final String NAME = "device_name";
    static final String HOME_PKG = "home_package";      // the dashboard app
    static final String CAMERA_SIZE = "camera_size";   // "WxH" (falls back to the smallest)
    static final String ADB_MINUTES = "adb_minutes";     // network adb switches itself off after this
    static final String DIM_MODE = "dim_mode";         // "dim" or "off": what the panel does with nobody around
    static final String LANG = "lang";                  // "", "en" or "es" ("" = the tablet's language)
    static final String ID_PREFIX = "id_prefix";        // MQTT topics and unique ids
    static final String API_NAME = "api_name";          // the ESPHome name, fixed the first time the API starts

    static final String[] INTS = {TIMEOUT, BRIGHT, DIM, SHIELD_ALPHA, MOTION_ON, MOTION_PCT,
            MOTION_WAKE, CELL_DELTA, FPS, KEEP_ON, BLE_ON, API_PORT, MQTT_PORT, RETURN_HOME, BLE_ACTIVE, API_PLAIN, BLE_MAX, RTSP_ON, RTSP_PORT, RTSP_KBPS, RTSP_FPS, ADB_MINUTES,
            RTSP_AUDIO, AUTO_BRIGHT, BRIGHT_DARK, LIGHT_LO, LIGHT_HI, UPDATE_CHECK};
    static final String[] STRINGS = {MQTT_HOST, MQTT_USER, MQTT_PASS, NAME, LANG, ID_PREFIX, CAMERA_SIZE, HOME_PKG, API_KEY, RTSP_USER, RTSP_PASS, RTSP_SIZE, DIM_MODE, API_NAME, UPDATE_URL};

    static int def(String k) {
        switch (k) {
            case TIMEOUT: return 60;
            case BRIGHT: return 200;
            case DIM: return 6;
            case MOTION_ON: return 1;
            case MOTION_PCT: return 12;
            case MOTION_WAKE: return 15;
            case CELL_DELTA: return 14;
            case FPS: return 4;
            case KEEP_ON: return 1;
            case BLE_ON: return 1;
            case RETURN_HOME: return 1;
            case BLE_MAX: return 3;
            case RTSP_PORT: return 8554;
            case RTSP_KBPS: return 2000;
            case RTSP_FPS: return 8; // what the sensor gives at full resolution
            case ADB_MINUTES: return 120;
            case UPDATE_CHECK: return 1;
            case BRIGHT_DARK: return 40;
            case LIGHT_LO: return 40; // what the test panel reads at night; its camera does not tell the exposure
            case LIGHT_HI: return 65;
            case API_PORT: return 6053;
            case MQTT_PORT: return 1883;
        }
        return 0;
    }

    static int min(String k) {
        switch (k) {
            case TIMEOUT: return 5;
            case BRIGHT: case BRIGHT_DARK: case MOTION_PCT: case FPS: case API_PORT: case MQTT_PORT: case BLE_MAX: case RTSP_PORT: case RTSP_FPS: return 1;
            case RTSP_KBPS: return 200;
            case ADB_MINUTES: return 15;
            case MOTION_WAKE: return 2;
            case CELL_DELTA: return 3;
        }
        return 0;
    }

    static int max(String k) {
        switch (k) {
            case TIMEOUT: return 86400;
            case BRIGHT: case BRIGHT_DARK: case DIM: return 255;
            case SHIELD_ALPHA: return 230;
            case MOTION_ON: case KEEP_ON: case BLE_ON: case RETURN_HOME: case BLE_ACTIVE: case API_PLAIN: return 1;
            case MOTION_PCT: return 90;
            case MOTION_WAKE: return 3600;
            case CELL_DELTA: return 120;
            case FPS: return 10;
            case BLE_MAX: return 7; // Android's Bluetooth stack: 7 links
            case RTSP_KBPS: return 8000;
            case RTSP_FPS: return 30;
            case RTSP_ON: case RTSP_AUDIO: case AUTO_BRIGHT: case UPDATE_CHECK: return 1;
            case ADB_MINUTES: return 1440;
            case API_PORT: case MQTT_PORT: case RTSP_PORT: return 65535;
        }
        return Integer.MAX_VALUE;
    }

    final SharedPreferences p;

    Cfg(Context c) { p = c.getSharedPreferences("cfg", Context.MODE_PRIVATE); }

    int i(String k) { return p.getInt(k, def(k)); }

    String s(String k) {
        String v = p.getString(k, "");
        if (!v.isEmpty()) return v;
        switch (k) {
            case NAME: return es() ? "Tablet pared" : "Wall panel";
            case ID_PREFIX: return "wallpanel";
            case CAMERA_SIZE: return "320x240";
            case HOME_PKG: return "io.homeassistant.companion.android";
            case RTSP_USER: return "panel";
            case DIM_MODE: return "dim";
            case UPDATE_URL: return Updater.RELEASES;
            case RTSP_SIZE: return "1600x1200"; // the sensor's whole field of view // the smallest size this HAL scales without errors
        }
        return v;
    }

    boolean es() {
        String l = p.getString(LANG, "");
        if (l.isEmpty()) l = Locale.getDefault().getLanguage();
        return l.startsWith("es");
    }

    /** English or Spanish, after the "lang" setting. */
    String tr(String en, String es) { return es() ? es : en; }

    void setI(String k, int v) {
        p.edit().putInt(k, Math.max(min(k), Math.min(max(k), v))).apply();
    }

    void setS(String k, String v) { p.edit().putString(k, v == null ? "" : v.trim()).apply(); }

    /** Applies intent extras (adb shell am start-foreground-service ... --ei timeout_s 90 --es mqtt_host x). */
    boolean apply(Bundle b) {
        if (b == null) return false;
        boolean changed = false;
        for (String k : INTS) {
            if (b.containsKey(k)) {
                Object o = b.get(k);
                try {
                    setI(k, o instanceof Integer ? (Integer) o : Integer.parseInt(String.valueOf(o)));
                    changed = true;
                } catch (NumberFormatException ignored) { }
            }
        }
        for (String k : STRINGS) {
            if (b.containsKey(k)) { setS(k, String.valueOf(b.get(k))); changed = true; }
        }
        return changed;
    }
}
