package com.charlie.wallpanel;

import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothManager;
import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanCallback;
import android.bluetooth.le.ScanFilter;
import android.bluetooth.le.ScanRecord;
import android.bluetooth.le.ScanResult;
import android.bluetooth.le.ScanSettings;
import android.content.Context;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Continuous BLE scan that turns every advertisement into an ESPHome BluetoothLERawAdvertisement
 * and hands them over in batches (every 100 ms, at most 32 per message).
 *
 * Android notes: the scan is restarted every 25 minutes, because Android downgrades a scan that
 * runs for 30 minutes to "opportunistic"; and an unfiltered scan stops with the screen off
 * (here the screen never turns off).
 */
final class BleScanner {
    interface Sink { void onAdvertisements(List<byte[]> ads); }

    private static final long RESTART_MS = 25 * 60_000L;
    private static final int FLUSH_MS = 100, MAX_BATCH = 32;
    private static final long QUIET_MS = 120_000; // no advertisement at all in this long: scan again

    private final Context ctx;
    private final Sink sink;
    private final HandlerThread thread = new HandlerThread("ble");
    private final Handler h;
    private final List<byte[]> pending = new ArrayList<>();
    private BluetoothLeScanner scanner;
    private volatile boolean running;
    volatile String state = "off";
    private int countThisMinute, lastMinuteCount;
    private long minuteStart, lastHeard;

    BleScanner(Context ctx, Sink sink) {
        this.ctx = ctx;
        this.sink = sink;
        thread.start();
        h = new Handler(thread.getLooper());
    }

    /** Advertisements received in the last full minute. */
    int perMinute() { return SystemClock.uptimeMillis() - minuteStart > 120_000 ? 0 : lastMinuteCount; }

    void start() {
        if (running) return;
        running = true;
        h.post(this::startScan);
        h.postDelayed(flush, FLUSH_MS);
    }

    void stop() {
        running = false;
        h.removeCallbacksAndMessages(null);
        h.post(this::stopScan);
        state = "off";
    }

    private void startScan() {
        if (!running) return;
        BluetoothManager bm = (BluetoothManager) ctx.getSystemService(Context.BLUETOOTH_SERVICE);
        BluetoothAdapter ad = bm == null ? null : bm.getAdapter();
        if (ad == null) { state = "no Bluetooth adapter"; return; }
        if (!ad.isEnabled()) { state = "Bluetooth is off (retrying)"; h.postDelayed(this::startScan, 30_000); return; }
        scanner = ad.getBluetoothLeScanner();
        if (scanner == null) { state = "no LE scanner (retrying)"; h.postDelayed(this::startScan, 30_000); return; }
        ScanSettings st = new ScanSettings.Builder()
                .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
                .setCallbackType(ScanSettings.CALLBACK_TYPE_ALL_MATCHES)
                .setMatchMode(ScanSettings.MATCH_MODE_AGGRESSIVE)
                .setReportDelay(0)
                .build();
        try {
            // one empty filter: same results as no filter
            scanner.startScan(Collections.singletonList(new ScanFilter.Builder().build()), st, cb);
            state = "scanning";
            lastHeard = SystemClock.uptimeMillis();
        } catch (SecurityException e) {
            state = "no location permission";
            return;
        } catch (Exception e) {
            state = "error: " + e.getMessage();
        }
        h.postDelayed(restart, RESTART_MS);
    }

    private void stopScan() {
        try { if (scanner != null) scanner.stopScan(cb); } catch (Exception ignored) { }
        scanner = null;
    }

    private final Runnable restart = new Runnable() {
        @Override public void run() {
            stopScan();
            h.postDelayed(BleScanner.this::startScan, 1000);
        }
    };

    private final ScanCallback cb = new ScanCallback() {
        @Override public void onScanResult(int callbackType, ScanResult r) { add(r); }

        @Override public void onBatchScanResults(List<ScanResult> results) { for (ScanResult r : results) add(r); }

        @Override public void onScanFailed(int errorCode) {
            state = "scan failed (" + errorCode + "), retrying";
            h.removeCallbacks(restart);
            stopScan();
            h.postDelayed(BleScanner.this::startScan, 10_000);
        }
    };

    private void add(ScanResult r) {
        ScanRecord rec = r.getScanRecord();
        byte[] raw = rec == null ? null : rec.getBytes();
        if (raw == null) return;
        // Android pads the record (advertisement + scan response) to 62 bytes: trim the zeros.
        int n = 0;
        while (n < raw.length) {
            int len = raw[n] & 0xff;
            if (len == 0 || n + 1 + len > raw.length) break;
            n += 1 + len;
        }
        byte[] data = new byte[n];
        System.arraycopy(raw, 0, data, 0, n);
        long addr = Long.parseLong(r.getDevice().getAddress().replace(":", ""), 16);
        // BluetoothLERawAdvertisement: address, rssi, address_type, data
        // (Android 11 does not expose the address type: 0 = public)
        byte[] msg = new Proto().uintForced(1, addr).sintForced(2, r.getRssi()).bytes(4, data).toBytes();
        synchronized (pending) { pending.add(msg); }
        long now = SystemClock.uptimeMillis();
        lastHeard = now;
        if (now - minuteStart >= 60_000) { lastMinuteCount = countThisMinute; countThisMinute = 0; minuteStart = now; }
        countThisMinute++;
    }

    private final Runnable flush = new Runnable() {
        @Override public void run() {
            while (true) {
                List<byte[]> batch;
                synchronized (pending) {
                    if (pending.isEmpty()) break;
                    if (pending.size() > 2000) pending.subList(0, pending.size() - 2000).clear(); // falling behind
                    int n = Math.min(MAX_BATCH, pending.size());
                    batch = new ArrayList<>(pending.subList(0, n));
                    pending.subList(0, n).clear();
                }
                try {
                    sink.onAdvertisements(batch);
                } catch (RuntimeException e) { // never let a send take the whole app down
                    android.util.Log.w(PanelService.TAG, "advertisements", e);
                }
            }
            // Bluetooth switched off and on, or its process restarted: Android drops the scan silently
            if (scanner != null && SystemClock.uptimeMillis() - lastHeard > QUIET_MS) {
                android.util.Log.i(PanelService.TAG, "ble: nothing heard in two minutes, scanning again");
                lastHeard = SystemClock.uptimeMillis();
                h.removeCallbacks(restart);
                h.post(restart);
            }
            if (running) h.postDelayed(this, FLUSH_MS);
        }
    };
}
