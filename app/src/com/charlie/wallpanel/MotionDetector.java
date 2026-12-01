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
    }

    private static final int GW = 32, GH = 24;

    private final Context ctx;
    private final Listener l;
    private HandlerThread thread;
    private Handler bh;
    private CameraDevice cam;
    private CameraCaptureSession session;
    private ImageReader reader;
    private int[] prev;
    private long lastProc;
    private volatile int intervalMs = 250;
    private volatile int cellDelta = 14;
    private volatile boolean running;
    /** mean luma of the last frame (0..255): ~0 = the camera sees nothing (darkness) */
    volatile int luma = -1;

    MotionDetector(Context ctx, Listener l) { this.ctx = ctx; this.l = l; }

    void setParams(int fps, int cellDelta) {
        intervalMs = 1000 / Math.max(1, fps);
        this.cellDelta = cellDelta;
    }

    void start() {
        if (running) return;
        running = true;
        thread = new HandlerThread("camera");
        thread.start();
        bh = new Handler(thread.getLooper());
        bh.post(this::open);
    }

    void stop() {
        running = false;
        if (bh != null) bh.post(() -> { close(); thread.quitSafely(); });
        l.onCameraState("off");
    }

    private void retry(String why) {
        l.onCameraState("error: " + why + " (retrying in 15 s)");
        close();
        if (running) bh.postDelayed(this::open, 15000);
    }

    private void close() {
        try { if (session != null) session.close(); } catch (Exception ignored) { }
        try { if (cam != null) cam.close(); } catch (Exception ignored) { }
        try { if (reader != null) reader.close(); } catch (Exception ignored) { }
        session = null; cam = null; reader = null; prev = null;
    }

    private void open() {
        if (!running) return;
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

            reader = ImageReader.newInstance(size.getWidth(), size.getHeight(), ImageFormat.YUV_420_888, 2);
            reader.setOnImageAvailableListener(r -> {
                Image img = null;
                try {
                    img = r.acquireLatestImage();
                    if (img == null) return;
                    long now = SystemClock.uptimeMillis();
                    if (now - lastProc < intervalMs) return;
                    lastProc = now;
                    process(img);
                } catch (Exception ignored) {
                } finally {
                    if (img != null) img.close();
                }
            }, bh);

            cm.openCamera(id, new CameraDevice.StateCallback() {
                @Override public void onOpened(CameraDevice c) {
                    cam = c;
                    try {
                        c.createCaptureSession(Collections.singletonList(reader.getSurface()),
                                new CameraCaptureSession.StateCallback() {
                                    @Override public void onConfigured(CameraCaptureSession s) {
                                        session = s;
                                        try {
                                            CaptureRequest.Builder b = c.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);
                                            b.addTarget(reader.getSurface());
                                            if (fr != null) b.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, fr);
                                            s.setRepeatingRequest(b.build(), null, bh);
                                            l.onCameraState("ok " + size.getWidth() + "x" + size.getHeight()
                                                    + (fr != null ? " " + fr : ""));
                                        } catch (Exception e) { retry(e.toString()); }
                                    }
                                    @Override public void onConfigureFailed(CameraCaptureSession s) { retry("session"); }
                                }, bh);
                    } catch (CameraAccessException e) { retry(e.toString()); }
                }
                @Override public void onDisconnected(CameraDevice c) { retry("disconnected"); }
                @Override public void onError(CameraDevice c, int e) { retry("code " + e); }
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
        for (int py = 0; py < h; py += 2) {
            int gy = py * GH / h, row = py * rs;
            for (int px = 0; px < w; px += 2) {
                int g = gy * GW + px * GW / w;
                cur[g] += buf.get(row + px * ps) & 0xff;
                cnt[g]++;
            }
        }
        long tot = 0;
        for (int i = 0; i < cur.length; i++) { cur[i] = cnt[i] == 0 ? 0 : cur[i] / cnt[i]; tot += cur[i]; }
        luma = (int) (tot / cur.length);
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
