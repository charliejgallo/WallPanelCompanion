# The speaker

The panel's speaker can be used two ways from Home Assistant.

## A media player

Through the ESPHome API, the panel's ESPHome device has a **media player**, *Speaker*: play a URL
or a media source, announcements, volume, mute, pause, stop. It declares MP3 as its format, so Home
Assistant converts what it sends (its ffmpeg proxy) to something Android plays. An announcement
pauses what is playing and resumes it afterwards; it is reported as *playing*, as ESPHome does.

```yaml
- action: tts.speak
  target: { entity_id: tts.home_assistant_cloud }      # or Piper, Google Translate...
  data:
    media_player_entity_id: media_player.wall_panel_speaker
    message: "Someone is at the door"
```

Tested with `aioesphomeapi`: volume, an announcement, playing, pause and stop, each with its state.

## Say

**Say**, an MQTT notify entity, speaks with the panel's own text-to-speech instead (Google TTS on
the test panel, with Spanish and English voices), so it works even when Home Assistant's TTS does
not:

```yaml
- action: notify.send_message
  target: { entity_id: notify.wall_panel_say }
  data: { message: "The gate is open" }
```

The MQTT payload can also be `{"text": "...", "lang": "es-AR"}`; without `lang`, the panel's
language. From adb: `--es say "text"`.
