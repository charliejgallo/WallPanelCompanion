package com.charlie.wallpanel;

import android.content.Context;
import android.graphics.ImageFormat;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.media.Image;
import android.media.ImageReader;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;
import android.util.Range;
import android.util.Size;

import java.nio.ByteBuffer;
import java.util.Collections;

/**
 * Motion by frame differencing at low resolution.
 * Splits the luma into a GW x GH grid, subtracts the mean change of the whole image (so a change
 * of light or exposure does not count) and reports the % of cells that changed.
 * Someone walking right past the panel fills much of the image: a high %. Far away: a low %.
 */
final class MotionDetector {
    interface Listener {
        void onMotionLevel(int percent);
        void onCameraState(String state);
        /** Android refused the camera to a service started from the background. */
        void onCameraBlocked();
    }

    private static final int GW = 32, GH = 24;

    private final Context ctx;
    private final Listener l;
    // one thread for good: open() and close() run on it in the order they were asked for
    private final HandlerThread thread = new HandlerThread("camera");
    private final Handler bh;
    private CameraDevice cam;
    private CameraCaptureSession session;
    private ImageReader reader;
    private int[] prev;
    private long lastProc;
    private volatile int intervalMs = 250;
    private volatile int cellDelta = 14;
    private volatile String wantedSize = "";
    /** The video encoder's input, while the RTSP stream is on: the camera also draws there. */
    private volatile android.view.Surface streamSurface;
    private volatile boolean streamingNow;

    /** Adds (or with null removes) the encoder's surface: the camera session is rebuilt. */
    void setStreamSurface(android.view.Surface s) {
        streamSurface = s;
        if (running) bh.post(this::reopen);
    }

    private Runnable shoot;
    private volatile boolean running;
    /** mean luma of the last frame (0..255): ~0 = the camera sees nothing (darkness) */
    volatile int luma = -1;

    // how much light there is: the picture's brightness, corrected by how the camera had to expose it
    private volatile long exposureNs;
    private volatile int iso;
    private volatile float light = Float.NaN;
    private volatile long lightAt;

    /** Light in front of the panel, in stops (+1 = twice the light); NaN without a recent picture. */
    float light() { return SystemClock.uptimeMillis() - lightAt > 60_000 ? Float.NaN : light; }

    String meter() {
        return String.format(java.util.Locale.US, "%.1f (luma %d, %.1f ms, iso %d)", light(), luma, exposureNs / 1e6, iso);
    }

    private final CameraCaptureSession.CaptureCallback meterCb = new CameraCaptureSession.CaptureCallback() {
        @Override public void onCaptureCompleted(CameraCaptureSession s, CaptureRequest q, android.hardware.camera2.TotalCaptureResult r) {
            Long e = r.get(android.hardware.camera2.CaptureResult.SENSOR_EXPOSURE_TIME);
            Integer i = r.get(android.hardware.camera2.CaptureResult.SENSOR_SENSITIVITY);
            exposureNs = e == null ? 0 : e;
            iso = i == null ? 0 : i;
        }
    };

    // the camera can stop sending pictures without any error
    private static final long STALL_MS = 30_000;
    private volatile long lastFrame, lastAnswer = SystemClock.uptimeMillis();

    /** Now and then: reopens a camera that went quiet. */
    void checkStalled() {
        bh.post(() -> {
            lastAnswer = SystemClock.uptimeMillis();
            if (running && session != null && lastAnswer - lastFrame > STALL_MS) retry("no picture in 30 s");
        });
    }

    /** How long the camera thread has been stuck in a call that does not return. */
    long stuckMs() { return SystemClock.uptimeMillis() - lastAnswer; }

    MotionDetector(Context ctx, Listener l) {
        this.ctx = ctx;
        this.l = l;
        thread.start();
        bh = new Handler(thread.getLooper());
    }

    /** size: "WxH" from the camera's list, or "" for the smallest. A new size reopens the camera. */
    void setParams(int fps, int cellDelta, String size) {
        intervalMs = 1000 / Math.max(1, fps);
        this.cellDelta = cellDelta;
        if (!size.equals(wantedSize)) {
            wantedSize = size;
            if (running) bh.post(this::reopen);
        }
    }

    void start() {
        if (running) return;
        running = true;
        bh.post(this::reopen);
    }

    void stop() {
        running = false;
        bh.post(() -> { cancelRetry(); close(); });
        l.onCameraState("off");
    }

    /** For good: the service is going away. */
    void shutdown() {
        stop();
        bh.post(thread::quitSafely);
    }

    private void reopen() { cancelRetry(); close(); open(); }

    private int gen;              // bumped on every open/close: callbacks of an older camera are ignored
    private boolean retryPending;
    private final Runnable retryRun = () -> { retryPending = false; open(); };

    private void cancelRetry() { bh.removeCallbacks(retryRun); retryPending = false; }

    /** One retry at a time (Android reports a failure through more than one callback). */
    private void retry(String why) {
        if (retryPending) return;
        retryPending = true;
        l.onCameraState("error: " + why + " (retrying in 15 s)");
        close();
        // What Android 11 answers a service started from the background: ERROR_CAMERA_DISABLED (3)
        // from the device, or openCamera() throwing CameraAccessException CAMERA_DISABLED
        // ("disabled by policy"), which a service the system restarted after killing it gets.
        if (why.equals("code 3") || why.contains("CAMERA_DISABLED") || why.startsWith("no camera permission"))
            l.onCameraBlocked();
        if (running) bh.postDelayed(retryRun, 15000);
    }

    /** Try again now (after the service was started again from the foreground). */
    void reopenSoon() {
        if (!running) return;
        bh.post(() -> { if (cam == null && session == null) reopen(); });
    }

    private void close() {
        gen++;
        try { if (session != null) session.close(); } catch (Exception ignored) { }
        try { if (cam != null) cam.close(); } catch (Exception ignored) { }
        try { if (reader != null) reader.close(); } catch (Exception ignored) { }
        session = null; cam = null; reader = null; prev = null;
    }

    private void open() {
        if (!running) return;
        final int g = ++gen;
        try {
            CameraManager cm = (CameraManager) ctx.getSystemService(Context.CAMERA_SERVICE);
            String[] ids = cm.getCameraIdList();
            if (ids.length == 0) { l.onCameraState("no camera"); return; }
            String id = ids[0];
            for (String c : ids) {
                Integer f = cm.getCameraCharacteristics(c).get(CameraCharacteristics.LENS_FACING);
                if (f != null && f == CameraCharacteristics.LENS_FACING_FRONT) { id = c; break; }
            }
            CameraCharacteristics ch = cm.getCameraCharacteristics(id);
            StreamConfigurationMap map = ch.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
            Size best = null;
            for (Size s : map.getOutputSizes(ImageFormat.YUV_420_888)) {
                if ((s.getWidth() + "x" + s.getHeight()).equals(wantedSize)) { best = s; break; }
                if (s.getWidth() < 160 || s.getHeight() < 120) continue;
                if (best == null || (long) s.getWidth() * s.getHeight() < (long) best.getWidth() * best.getHeight())
                    best = s;
            }
            if (best == null) { l.onCameraState("no YUV size"); return; }
            Range<Integer> fpsRange = null;
            Range<Integer>[] ranges = ch.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES);
            if (ranges != null) for (Range<Integer> r : ranges)
                if (fpsRange == null || r.getUpper() < fpsRange.getUpper()
                        || (r.getUpper().equals(fpsRange.getUpper()) && r.getLower() < fpsRange.getLower()))
                    fpsRange = r;
            final Range<Integer> fr = fpsRange;
            final Size size = best;
            final android.view.Surface stream = streamSurface;
            streamingNow = stream != null;

            reader = ImageReader.newInstance(size.getWidth(), size.getHeight(), ImageFormat.YUV_420_888, 2);
            reader.setOnImageAvailableListener(r -> {
                Image img = null;
                try {
                    img = r.acquireLatestImage();
                    if (img == null) return;
                    long now = SystemClock.uptimeMillis();
                    lastFrame = now;
                    if (streamingNow && now - lastProc < intervalMs) return; // the stream runs at 15-20 fps
                    lastProc = now;
                    process(img);
                } catch (Exception ignored) {
                } finally {
                    if (img != null) img.close();
                }
            }, bh);

            cm.openCamera(id, new CameraDevice.StateCallback() {
                @Override public void onOpened(CameraDevice c) {
                    if (g != gen) { c.close(); return; }
                    cam = c;
                    try {
                        java.util.List<android.view.Surface> outs = new java.util.ArrayList<>();
                        outs.add(reader.getSurface());
                        if (stream != null) outs.add(stream);
                        c.createCaptureSession(outs,
                                new CameraCaptureSession.StateCallback() {
                                    @Override public void onConfigured(CameraCaptureSession s) {
                                        session = s;
                                        lastFrame = SystemClock.uptimeMillis();
                                        try {
                                            CaptureRequest.Builder b = c.createCaptureRequest(
                                                    stream != null ? CameraDevice.TEMPLATE_RECORD : CameraDevice.TEMPLATE_PREVIEW);
                                            b.addTarget(reader.getSurface());
                                            if (stream != null) b.addTarget(stream);
                                            if (fr != null) b.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, fr);
                                            final CaptureRequest req = b.build();
                                            if (stream == null) {
                                                // one frame per analysis instead of a 15-20 fps stream
                                                shoot = new Runnable() {
                                                    @Override public void run() {
                                                        if (session != s) return;
                                                        try { s.capture(req, meterCb, bh); } catch (Exception e) { retry(e.toString()); return; }
                                                        bh.postDelayed(this, intervalMs);
                                                    }
                                                };
                                                bh.post(shoot);
                                            } else s.setRepeatingRequest(req, meterCb, bh);
                                            l.onCameraState("ok " + size.getWidth() + "x" + size.getHeight()
                                                    + (fr != null ? " " + fr : "") + (stream != null ? " + stream" : ""));
                                        } catch (Exception e) { retry(e.toString()); }
                                    }
                                    @Override public void onConfigureFailed(CameraCaptureSession s) { retry("session"); }
                                }, bh);
                    } catch (CameraAccessException e) { retry(e.toString()); }
                }
                @Override public void onDisconnected(CameraDevice c) { if (g == gen) retry("disconnected"); else c.close(); }
                @Override public void onError(CameraDevice c, int e) { if (g == gen) retry("code " + e); else c.close(); }
            }, bh);
        } catch (SecurityException e) {
            retry("no camera permission");
        } catch (Exception e) {
            retry(e.toString());
        }
    }

    private void process(Image img) {
        Image.Plane y = img.getPlanes()[0];
        ByteBuffer buf = y.getBuffer();
        int w = img.getWidth(), h = img.getHeight();
        int rs = y.getRowStride(), ps = y.getPixelStride();
        int[] cur = new int[GW * GH];
        int[] cnt = new int[GW * GH];
        int step = Math.max(2, w / 128); // ~128 samples across, whatever the size
        for (int py = 0; py < h; py += step) {
            int gy = py * GH / h, row = py * rs;
            for (int px = 0; px < w; px += step) {
                int g = gy * GW + px * GW / w;
                cur[g] += buf.get(row + px * ps) & 0xff;
                cnt[g]++;
            }
        }
        long tot = 0;
        for (int i = 0; i < cur.length; i++) { cur[i] = cnt[i] == 0 ? 0 : cur[i] / cnt[i]; tot += cur[i]; }
        luma = (int) (tot / cur.length);
        double lv = Math.log(luma + 1) / Math.log(2);
        if (exposureNs > 0 && iso > 0) lv += 6 - Math.log(exposureNs / 1e6 * iso / 100) / Math.log(2);
        float l0 = light();
        light = Float.isNaN(l0) ? (float) lv : l0 + 0.05f * ((float) lv - l0); // smoothed over ~5 s
        lightAt = SystemClock.uptimeMillis();
        int[] p = prev;
        prev = cur;
        if (p == null) return;
        long sum = 0;
        for (int i = 0; i < cur.length; i++) sum += cur[i] - p[i];
        int mean = (int) (sum / cur.length);
        int changed = 0, cd = cellDelta;
        for (int i = 0; i < cur.length; i++) if (Math.abs(cur[i] - p[i] - mean) > cd) changed++;
        l.onMotionLevel(changed * 100 / cur.length);
    }
}
