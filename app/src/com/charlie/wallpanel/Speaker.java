package com.charlie.wallpanel;

import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.media.MediaPlayer;
import android.os.Handler;
import android.os.HandlerThread;
import android.speech.tts.TextToSpeech;
import android.util.Log;

import java.util.Locale;

/**
 * The panel's speaker, for Home Assistant: a media player (URLs, announcements, volume, mute)
 * through the ESPHome API, and the panel's own text-to-speech through MQTT.
 * An announcement pauses what is playing and resumes it afterwards.
 */
final class Speaker {
    // ESPHome MediaPlayerState
    static final int IDLE = 1, PLAYING = 2, PAUSED = 3, ANNOUNCING = 4;
    // ESPHome MediaPlayerCommand
    static final int CMD_PLAY = 0, CMD_PAUSE = 1, CMD_STOP = 2, CMD_MUTE = 3, CMD_UNMUTE = 4, CMD_TOGGLE = 5,
            CMD_VOLUME_UP = 6, CMD_VOLUME_DOWN = 7;

    interface Listener { void onSpeakerState(); }

    private final Context ctx;
    private final Listener l;
    private final AudioManager am;
    private final HandlerThread thread = new HandlerThread("speaker");
    private final Handler h;
    private MediaPlayer main, announce;
    private boolean mainPaused, mainWasPlaying;
    private TextToSpeech tts;
    private boolean ttsReady;
    private final java.util.List<String[]> toSay = new java.util.ArrayList<>(); // {text, lang}, while the TTS starts
    private volatile int state = IDLE;
    private AudioFocusRequest focus;

    Speaker(Context ctx, Listener l) {
        this.ctx = ctx;
        this.l = l;
        am = (AudioManager) ctx.getSystemService(Context.AUDIO_SERVICE);
        thread.start();
        h = new Handler(thread.getLooper());
    }

    int state() { return state; }

    float volume() {
        int max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
        return max == 0 ? 0 : am.getStreamVolume(AudioManager.STREAM_MUSIC) / (float) max;
    }

    boolean muted() { return am.isStreamMute(AudioManager.STREAM_MUSIC); }

    void shutdown() {
        h.post(() -> {
            release(true);
            release(false);
            if (tts != null) tts.shutdown();
            thread.quitSafely();
        });
    }

    // ---------------------------------------------------------------- commands

    void play(String url, boolean announcement) {
        h.post(() -> {
            if (announcement) {
                if (main != null && main.isPlaying()) { main.pause(); mainWasPlaying = true; }
                release(false);
                announce = start(url, true);
                if (announce == null) announcementOver(); // what it paused goes on
            } else {
                release(true);
                mainPaused = false;
                main = start(url, false);
                if (main == null) update();
            }
        });
    }

    void command(int cmd) {
        h.post(() -> {
            switch (cmd) {
                case CMD_PLAY:
                    if (main != null && mainPaused) { main.start(); mainPaused = false; }
                    break;
                case CMD_PAUSE:
                    if (main != null && main.isPlaying()) { main.pause(); mainPaused = true; }
                    break;
                case CMD_TOGGLE:
                    if (main != null) {
                        if (main.isPlaying()) { main.pause(); mainPaused = true; } else { main.start(); mainPaused = false; }
                    }
                    break;
                case CMD_STOP:
                    release(true);
                    release(false);
                    break;
                case CMD_MUTE: am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_MUTE, 0); break;
                case CMD_UNMUTE: am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_UNMUTE, 0); break;
                case CMD_VOLUME_UP: am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_RAISE, 0); break;
                case CMD_VOLUME_DOWN: am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_LOWER, 0); break;
            }
            update();
        });
    }

    void setVolume(float v) {
        h.post(() -> {
            int max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
            am.setStreamVolume(AudioManager.STREAM_MUSIC, Math.round(Math.max(0, Math.min(1, v)) * max), 0);
            update();
        });
    }

    /** The panel's own TTS (Google TTS on the test panel). lang: "es", "en", "es-AR"...; empty = the panel's. */
    void say(String text, String lang) {
        h.post(() -> {
            if (ttsReady) { speakNow(text, lang); return; }
            toSay.add(new String[]{text, lang});
            if (tts != null) return; // starting: it is said when it is ready
            tts = new TextToSpeech(ctx, status -> h.post(() -> {
                java.util.List<String[]> waiting = new java.util.ArrayList<>(toSay);
                toSay.clear();
                ttsReady = status == TextToSpeech.SUCCESS;
                if (ttsReady) for (String[] t : waiting) { if (ttsReady) speakNow(t[0], t[1]); } // it may fail halfway
                else { Log.w(PanelService.TAG, "tts init failed: " + status); dropTts(); }
            }));
        });
    }

    /** The next say() starts the TTS again. */
    private void dropTts() {
        if (tts != null) tts.shutdown();
        tts = null;
        ttsReady = false;
    }

    private void speakNow(String text, String lang) {
        if (lang != null && !lang.isEmpty()) tts.setLanguage(Locale.forLanguageTag(lang));
        if (main != null && main.isPlaying()) { main.pause(); mainWasPlaying = true; }
        tts.setOnUtteranceProgressListener(new android.speech.tts.UtteranceProgressListener() {
            @Override public void onStart(String id) { h.post(() -> { state = ANNOUNCING; l.onSpeakerState(); }); }
            @Override public void onDone(String id) { h.post(Speaker.this::announcementOver); }
            @Override public void onError(String id) { h.post(Speaker.this::announcementOver); }
        });
        if (tts.speak(text, TextToSpeech.QUEUE_ADD, null, "say-" + System.nanoTime()) != TextToSpeech.SUCCESS) {
            Log.w(PanelService.TAG, "tts: not speaking");
            dropTts();
            announcementOver();
        }
    }

    // ---------------------------------------------------------------- players

    private MediaPlayer start(String url, boolean isAnnouncement) {
        MediaPlayer p = new MediaPlayer();
        try {
            p.setAudioAttributes(new AudioAttributes.Builder()
                    .setUsage(isAnnouncement ? AudioAttributes.USAGE_ASSISTANCE_SONIFICATION : AudioAttributes.USAGE_MEDIA)
                    .setContentType(isAnnouncement ? AudioAttributes.CONTENT_TYPE_SPEECH : AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build());
            p.setDataSource(url);
            // each of these runs a moment later: by then another play or a stop may have released it
            p.setOnPreparedListener(mp -> h.post(() -> {
                if (mp != (isAnnouncement ? announce : main)) return;
                requestFocus(isAnnouncement);
                mp.start();
                update();
            }));
            p.setOnCompletionListener(mp -> h.post(() -> {
                if (mp != (isAnnouncement ? announce : main)) return;
                if (isAnnouncement) announcementOver();
                else { release(true); update(); }
            }));
            p.setOnErrorListener((mp, what, extra) -> {
                Log.w(PanelService.TAG, "player error " + what + "/" + extra + " for " + url);
                h.post(() -> {
                    if (mp != (isAnnouncement ? announce : main)) return;
                    if (isAnnouncement) announcementOver();
                    else { release(true); update(); }
                });
                return true;
            });
            p.prepareAsync();
            if (isAnnouncement) { state = ANNOUNCING; l.onSpeakerState(); }
        } catch (Exception e) {
            Log.w(PanelService.TAG, "player: " + url, e);
            p.release();
            return null;
        }
        return p;
    }

    private void announcementOver() {
        release(false);
        if (main != null && mainWasPlaying && !mainPaused) main.start();
        mainWasPlaying = false;
        update();
    }

    private void release(boolean isMain) {
        MediaPlayer p = isMain ? main : announce;
        if (p == null) return;
        try { p.stop(); } catch (Exception ignored) { }
        p.release();
        if (isMain) main = null; else announce = null;
        if (main == null && announce == null) abandonFocus();
    }

    private void requestFocus(boolean transientFocus) {
        focus = new AudioFocusRequest.Builder(transientFocus ? AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK
                : AudioManager.AUDIOFOCUS_GAIN).build();
        am.requestAudioFocus(focus);
    }

    private void abandonFocus() {
        if (focus != null) am.abandonAudioFocusRequest(focus);
        focus = null;
    }

    private void update() {
        int s;
        if (announce != null || (tts != null && tts.isSpeaking())) s = ANNOUNCING;
        else if (main != null && main.isPlaying()) s = PLAYING;
        else if (main != null && mainPaused) s = PAUSED;
        else s = IDLE;
        state = s;
        l.onSpeakerState();
    }
}
