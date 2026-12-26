package com.charlie.wallpanel;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.text.InputType;
import android.view.View;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.LinkedHashMap;
import java.util.Map;

/** Live status and settings. Everything here can also be changed from Home Assistant over MQTT. */
public class MainActivity extends Activity {
    private final Handler h = new Handler(Looper.getMainLooper());
    private TextView status;
    private Cfg cfg;
    private final Map<String, EditText> ints = new LinkedHashMap<>();
    private final Map<String, EditText> strs = new LinkedHashMap<>();
    private final Map<String, CheckBox> checks = new LinkedHashMap<>();

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        cfg = new Cfg(this);
        int pad = (int) (16 * getResources().getDisplayMetrics().density);
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setPadding(pad, pad, pad, pad);

        TextView title = new TextView(this);
        title.setText("Wall Panel Companion " + BuildInfo.VERSION);
        title.setTextSize(22);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        col.addView(title);

        status = new TextView(this);
        status.setTypeface(Typeface.MONOSPACE);
        status.setPadding(0, pad / 2, 0, pad);
        col.addView(status);

        LinearLayout row = new LinearLayout(this);
        row.addView(button(cfg.tr("Overlay permission", "Permiso superposición"), v -> startActivity(new Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:" + getPackageName())))));
        row.addView(button(cfg.tr("Settings permission", "Permiso ajustes"), v -> startActivity(new Intent(
                Settings.ACTION_MANAGE_WRITE_SETTINGS, Uri.parse("package:" + getPackageName())))));
        row.addView(button(cfg.tr("Dim now", "Atenuar ahora"), v -> {
            PanelService s = PanelService.instance;
            if (s != null) s.dim();
        }));
        col.addView(row);

        section(col, cfg.tr("Screen", "Pantalla"));
        intField(col, Cfg.TIMEOUT, cfg.tr("Seconds without activity before dimming", "Segundos sin actividad hasta atenuar"));
        intField(col, Cfg.BRIGHT, cfg.tr("Brightness when on (1-255)", "Brillo encendida (1-255)"));
        intField(col, Cfg.DIM, cfg.tr("Brightness when dimmed (0-255)", "Brillo atenuada (0-255)"));
        intField(col, Cfg.SHIELD_ALPHA, cfg.tr("Extra darkening when dimmed (0-230)", "Oscurecimiento extra atenuada (0-230)"));
        CheckBox off = new CheckBox(this);
        off.setText(cfg.tr("Turn the screen off instead of dimming", "Apagar la pantalla en vez de atenuar"));
        off.setChecked("off".equals(cfg.s(Cfg.DIM_MODE)));
        off.setOnCheckedChangeListener((btn, on) -> {
            cfg.setS(Cfg.DIM_MODE, on ? "off" : "dim");
            PanelService s = PanelService.instance;
            if (s != null) s.applyConfig();
        });
        col.addView(off);
        check(col, Cfg.KEEP_ON, cfg.tr("Never let Android turn the screen off", "Que Android nunca apague la pantalla"));
        check(col, Cfg.RETURN_HOME, cfg.tr("Back to the dashboard when dimming", "Volver al dashboard al atenuar"));

        check(col, Cfg.AUTO_BRIGHT, cfg.tr("Brightness after the light the camera sees", "Brillo según la luz que ve la cámara"));
        intField(col, Cfg.BRIGHT_DARK, cfg.tr("With it, brightness in the dark (1-255)", "Con eso, brillo a oscuras (1-255)"));

        section(col, cfg.tr("Camera (someone nearby)", "Cámara (alguien cerca)"));
        check(col, Cfg.MOTION_ON, cfg.tr("Camera detection", "Detección por cámara"));
        intField(col, Cfg.MOTION_PCT, cfg.tr("Threshold: % of the image that changes", "Umbral: % de imagen que cambia"));
        intField(col, Cfg.MOTION_WAKE, cfg.tr("Seconds on after motion", "Segundos encendida por movimiento"));
        intField(col, Cfg.CELL_DELTA, cfg.tr("Per-cell sensitivity (lower = more sensitive)", "Sensibilidad por celda (menor = más sensible)"));
        intField(col, Cfg.FPS, cfg.tr("Frames analysed per second", "Cuadros por segundo analizados"));

        section(col, cfg.tr("Camera over RTSP", "Cámara por RTSP"));
        check(col, Cfg.RTSP_ON, cfg.tr("RTSP camera (Frigate)", "Cámara RTSP (Frigate)"));
        check(col, Cfg.RTSP_AUDIO, cfg.tr("With sound (the panel's microphone)", "Con sonido (el micrófono de la tablet)"));
        strField(col, Cfg.RTSP_PASS, cfg.tr("Password (empty = unchanged)", "Clave (vacía = no cambiar)"), false);

        section(col, cfg.tr("Bluetooth proxy (ESPHome)", "Proxy Bluetooth (ESPHome)"));
        check(col, Cfg.BLE_ON, cfg.tr("Bluetooth proxy for Home Assistant", "Proxy Bluetooth para Home Assistant"));
        check(col, Cfg.BLE_ACTIVE, cfg.tr("Active connections (GATT)", "Conexiones activas (GATT)"));
        intField(col, Cfg.API_PORT, cfg.tr("ESPHome API port", "Puerto de la API de ESPHome"));
        strField(col, Cfg.API_KEY, cfg.tr("Encryption key (base64, empty = none)", "Clave de cifrado (base64, vacía = sin cifrado)"), false);
        check(col, Cfg.API_PLAIN, cfg.tr("With a key, still accept unencrypted clients", "Con clave, aceptar también clientes sin cifrar"));
        col.addView(button(cfg.tr("New encryption key", "Nueva clave de cifrado"), v -> {
            PanelService s = PanelService.instance;
            if (s != null) { s.newApiKey(); recreate(); }
        }));

        section(col, "MQTT (Home Assistant)");
        strField(col, Cfg.NAME, cfg.tr("Name in Home Assistant", "Nombre en Home Assistant"), false);
        strField(col, Cfg.MQTT_HOST, cfg.tr("Broker (IP)", "Broker (IP)"), false);
        intField(col, Cfg.MQTT_PORT, cfg.tr("Port", "Puerto"));
        strField(col, Cfg.MQTT_USER, cfg.tr("User", "Usuario"), false);
        strField(col, Cfg.MQTT_PASS, cfg.tr("Password", "Clave"), true);

        col.addView(button(cfg.tr("Save", "Guardar"), v -> save()));

        ScrollView sv = new ScrollView(this);
        sv.addView(col);
        setContentView(sv);

        startForegroundService(new Intent(this, PanelService.class));
    }

    @Override protected void onResume() { super.onResume(); h.post(refresh); }

    @Override protected void onPause() { super.onPause(); h.removeCallbacks(refresh); }

    private final Runnable refresh = new Runnable() {
        @Override public void run() {
            PanelService s = PanelService.instance;
            StringBuilder t = new StringBuilder();
            t.append(cfg.tr("Overlay: ", "Superposición: ")).append(yes(Settings.canDrawOverlays(MainActivity.this))).append('\n');
            t.append(cfg.tr("System settings: ", "Ajustes del sistema: ")).append(yes(Settings.System.canWrite(MainActivity.this))).append('\n');
            if (s == null) t.append(cfg.tr("Service: stopped\n", "Servicio: detenido\n"));
            else {
                t.append(cfg.tr("Screen: ", "Pantalla: ")).append(s.isDimmed() ? cfg.tr("dimmed", "atenuada")
                        : cfg.tr("on", "encendida") + " (" + s.secondsLeft() + " s)").append('\n');
                t.append(cfg.tr("Motion: ", "Movimiento: ")).append(s.motionLevel).append(" % (")
                        .append(cfg.tr("threshold ", "umbral ")).append(cfg.i(Cfg.MOTION_PCT)).append(" %)\n");
                t.append(cfg.tr("Camera: ", "Cámara: ")).append(s.cameraState).append('\n');
                t.append("MQTT: ").append(s.mqttState).append('\n');
                t.append("Bluetooth: ").append(s.apiState).append('\n');
            }
            status.setText(t);
            h.postDelayed(this, 300);
        }
    };

    private String yes(boolean b) { return b ? cfg.tr("yes", "sí") : "NO"; }

    private void save() {
        for (Map.Entry<String, EditText> e : ints.entrySet()) {
            try { cfg.setI(e.getKey(), Integer.parseInt(e.getValue().getText().toString().trim())); }
            catch (NumberFormatException ignored) { }
        }
        for (Map.Entry<String, EditText> e : strs.entrySet()) {
            if ((Cfg.MQTT_PASS.equals(e.getKey()) || Cfg.RTSP_PASS.equals(e.getKey()))
                    && e.getValue().getText().length() == 0) continue; // empty = unchanged
            cfg.setS(e.getKey(), e.getValue().getText().toString());
        }
        for (Map.Entry<String, CheckBox> e : checks.entrySet()) cfg.setI(e.getKey(), e.getValue().isChecked() ? 1 : 0);
        PanelService s = PanelService.instance;
        if (s != null) s.applyConfig();
        else startForegroundService(new Intent(this, PanelService.class));
        for (Map.Entry<String, EditText> e : ints.entrySet()) e.getValue().setText(String.valueOf(cfg.i(e.getKey())));
    }

    private Button button(String text, View.OnClickListener l) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        b.setOnClickListener(l);
        return b;
    }

    private void section(LinearLayout col, String text) {
        TextView t = new TextView(this);
        t.setText(text);
        t.setTextSize(18);
        t.setTypeface(Typeface.DEFAULT_BOLD);
        t.setPadding(0, 24, 0, 4);
        col.addView(t);
    }

    private void label(LinearLayout col, String text) {
        TextView t = new TextView(this);
        t.setText(text);
        col.addView(t);
    }

    private void intField(LinearLayout col, String key, String text) {
        label(col, text);
        EditText e = new EditText(this);
        e.setInputType(InputType.TYPE_CLASS_NUMBER);
        e.setText(String.valueOf(cfg.i(key)));
        col.addView(e);
        ints.put(key, e);
    }

    private void strField(LinearLayout col, String key, String text, boolean secret) {
        label(col, text);
        EditText e = new EditText(this);
        e.setSingleLine(true);
        if (secret) {
            e.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
            if (!cfg.s(key).isEmpty()) e.setHint(cfg.tr("(saved; empty = unchanged)", "(guardada; vacío = no cambiar)"));
        } else e.setText(cfg.s(key));
        col.addView(e);
        strs.put(key, e);
    }

    private void check(LinearLayout col, String key, String text) {
        CheckBox c = new CheckBox(this);
        c.setText(text);
        c.setChecked(cfg.i(key) == 1);
        col.addView(c);
        checks.put(key, c);
    }
}
