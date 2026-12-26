package com.charlie.wallpanel;

import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.media.MediaRecorder;
import android.util.Log;

import java.nio.ByteBuffer;

/** The panel's microphone as AAC (16 kHz, mono), for the RTSP stream. Open only while someone listens. */
final class Microphone {
    interface Sink { void onAudio(byte[] aac, long samples); }

    static final int RATE = 16000, FRAME = 1024; // samples per AAC frame
    static final String CONFIG = "1408";         // AudioSpecificConfig: AAC-LC, 16 kHz, one channel

    private final Sink sink;
    private Thread thread;
    private volatile boolean running;
    /** Level of the last frame, dB below full scale; -99 = pure digital silence (or not running). */
    volatile int level = -99;

    Microphone(Sink sink) { this.sink = sink; }

    void start() {
        running = true;
        thread = new Thread(this::loop, "microphone");
        thread.start();
    }

    void stop() { running = false; }

    private void loop() {
        AudioRecord rec = null;
        MediaCodec enc = null;
        try {
            int min = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
            // VOICE_RECOGNITION: on the test panel the audio HAL gives pure silence for any other source
            rec = new AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, RATE, AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT, Math.max(min, FRAME * 2 * 8));
            if (rec.getState() != AudioRecord.STATE_INITIALIZED) throw new IllegalStateException("no microphone");
            MediaFormat f = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, RATE, 1);
            f.setInteger(MediaFormat.KEY_BIT_RATE, 48_000);
            f.setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC);
            enc = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC);
            enc.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            enc.start();
            rec.startRecording();
            Log.i(PanelService.TAG, "microphone on");
            byte[] pcm = new byte[FRAME * 2];
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            long in = 0, out = 0;
            while (running) {
                int n = 0;
                while (n < pcm.length && running) {
                    int r = rec.read(pcm, n, pcm.length - n);
                    if (r <= 0) throw new IllegalStateException("read " + r);
                    n += r;
                }
                level = level(pcm);
                int i = enc.dequeueInputBuffer(200_000);
                if (i >= 0) {
                    ByteBuffer b = enc.getInputBuffer(i);
                    b.clear();
                    b.put(pcm);
                    enc.queueInputBuffer(i, 0, pcm.length, in * 1_000_000 / RATE, 0);
                }
                in += FRAME;
                for (int o; (o = enc.dequeueOutputBuffer(info, 0)) != MediaCodec.INFO_TRY_AGAIN_LATER; ) {
                    if (o < 0) continue; // the format, once
                    if ((info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0 && info.size > 0) {
                        byte[] aac = new byte[info.size];
                        ByteBuffer b = enc.getOutputBuffer(o);
                        b.position(info.offset);
                        b.get(aac);
                        sink.onAudio(aac, info.presentationTimeUs * RATE / 1_000_000);
                        out++;
                    }
                    enc.releaseOutputBuffer(o, false);
                }
            }
            Log.i(PanelService.TAG, "microphone off (" + out + " frames)");
        } catch (Exception e) {
            Log.w(PanelService.TAG, "microphone", e);
        } finally {
            running = false;
            level = -99;
            try { if (rec != null) rec.release(); } catch (Exception ignored) { }
            try { if (enc != null) enc.release(); } catch (Exception ignored) { }
        }
    }

    boolean running() { return running; }

    private static int level(byte[] pcm) {
        double sum = 0;
        for (int i = 0; i + 1 < pcm.length; i += 2) {
            int v = (short) ((pcm[i] & 0xff) | pcm[i + 1] << 8);
            sum += (double) v * v;
        }
        double rms = Math.sqrt(sum / (pcm.length / 2));
        return (int) Math.max(-99, Math.round(20 * Math.log10(Math.max(rms, 1e-3) / 32768)));
    }
}
