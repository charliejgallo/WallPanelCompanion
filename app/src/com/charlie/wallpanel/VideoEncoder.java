package com.charlie.wallpanel;

import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.os.Bundle;
import android.util.Log;
import android.view.Surface;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;

/**
 * H.264 from the camera with the SoC's hardware encoder (MediaCodec, input surface): the camera
 * draws into the surface, the encoder hands out NAL units (Annex B start codes removed).
 */
final class VideoEncoder {
    interface Sink { void onAccessUnit(List<byte[]> nals, long ptsUs, boolean keyframe); }

    final int width, height, fps, bitrate;
    private final Sink sink;
    private MediaCodec codec;
    private Surface surface;
    private Thread drain;
    private volatile boolean running;
    volatile byte[] sps, pps;
    volatile long frames;

    VideoEncoder(int width, int height, int fps, int bitrate, Sink sink) {
        this.width = width; this.height = height; this.fps = fps; this.bitrate = bitrate; this.sink = sink;
    }

    /** Starts the encoder; the returned surface is where the camera draws. */
    Surface start() throws Exception {
        MediaFormat f = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height);
        f.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
        f.setInteger(MediaFormat.KEY_BIT_RATE, bitrate);
        f.setInteger(MediaFormat.KEY_FRAME_RATE, fps);
        f.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2);
        f.setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileMain);
        f.setInteger(MediaFormat.KEY_LEVEL, MediaCodecInfo.CodecProfileLevel.AVCLevel31);
        f.setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR);
        // repeat the last frame if the camera stalls, so a client keeps getting a picture
        f.setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 1_000_000L / Math.max(1, fps) * 3);
        codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC);
        try {
            codec.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
        } catch (Exception e) { // some encoders refuse Main/3.1: let them choose
            f.setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline);
            f.removeKey(MediaFormat.KEY_LEVEL);
            codec.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
        }
        surface = codec.createInputSurface();
        codec.start();
        running = true;
        drain = new Thread(this::drainLoop, "h264");
        drain.start();
        Log.i(PanelService.TAG, "encoder " + codec.getName() + " " + width + "x" + height + " " + bitrate / 1000 + " kbps");
        return surface;
    }

    void stop() {
        running = false;
        try { if (drain != null) drain.join(1000); } catch (InterruptedException ignored) { }
        try { codec.stop(); } catch (Exception ignored) { }
        try { codec.release(); } catch (Exception ignored) { }
        try { surface.release(); } catch (Exception ignored) { }
    }

    /** Ask for a keyframe now (a new client, or one that fell behind). */
    void requestKeyframe() {
        try {
            Bundle b = new Bundle();
            b.putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0);
            codec.setParameters(b);
        } catch (Exception ignored) { }
    }

    private void drainLoop() {
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        while (running) {
            int idx;
            try {
                idx = codec.dequeueOutputBuffer(info, 100_000);
            } catch (Exception e) {
                Log.w(PanelService.TAG, "encoder", e);
                return;
            }
            if (idx < 0) continue;
            ByteBuffer buf = codec.getOutputBuffer(idx);
            byte[] data = new byte[info.size];
            if (buf != null) {
                buf.position(info.offset);
                buf.get(data, 0, info.size);
            }
            codec.releaseOutputBuffer(idx, false);
            List<byte[]> nals = split(data);
            boolean key = (info.flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0;
            List<byte[]> out = new ArrayList<>();
            for (byte[] n : nals) {
                if (n.length == 0) continue;
                int type = n[0] & 0x1f;
                if (type == 7) sps = n;
                else if (type == 8) pps = n;
                else out.add(n);
                if (type == 5) key = true;
            }
            if ((info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0 || out.isEmpty()) continue;
            if (key && sps != null && pps != null) { // SPS/PPS ahead of every keyframe
                out.add(0, pps);
                out.add(0, sps);
            }
            frames++;
            sink.onAccessUnit(out, info.presentationTimeUs, key);
        }
    }

    /** Annex B byte stream -> NAL units. */
    static List<byte[]> split(byte[] d) {
        List<byte[]> out = new ArrayList<>();
        int i = 0, start = -1;
        while (i + 3 <= d.length) {
            boolean sc3 = d[i] == 0 && d[i + 1] == 0 && d[i + 2] == 1;
            boolean sc4 = i + 4 <= d.length && d[i] == 0 && d[i + 1] == 0 && d[i + 2] == 0 && d[i + 3] == 1;
            if (sc3 || sc4) {
                if (start >= 0) out.add(java.util.Arrays.copyOfRange(d, start, i));
                i += sc4 ? 4 : 3;
                start = i;
            } else i++;
        }
        if (start >= 0 && start < d.length) out.add(java.util.Arrays.copyOfRange(d, start, d.length));
        if (start < 0 && d.length > 0) out.add(d); // no start codes: one NAL
        return out;
    }
}
