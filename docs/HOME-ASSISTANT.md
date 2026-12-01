# Home Assistant

The app talks to Home Assistant in two ways: **MQTT discovery** for the screen, the camera and
the LED strips, and **ESPHome's native API** for the Bluetooth proxy.

## MQTT

Give the app the broker (the Mosquitto add-on, usually), from the settings screen or from adb:

```bash
adb shell am start-foreground-service -n com.charlie.wallpanel/.PanelService \
  --es mqtt_host 192.168.1.10 --es mqtt_user panel --es mqtt_pass "'secret'"
```

A device named *Wall panel* (*Tablet pared* in Spanish; `device_name` changes it) appears under
MQTT with:

| Entity | |
|---|---|
| **Screen** (light) | On = awake, off = dimmed. Its brightness is the awake brightness. |
| **With nobody around** (select, config) | *Dim*, or *Turn the screen off* (the backlight goes off; a touch or motion still wakes it). |
| **Motion nearby** (binary sensor) | Someone in front of the camera; on for 5 s after the last motion. |
| **Motion level** (sensor, diagnostic) | % of the picture that changed, four times a second. For tuning. |
| **LED strips** (light) | The side strips: colour and effect. |
| **Camera detection**, **Bluetooth proxy**, **Back to dashboard when dimming** (switches, config) | |
| **Time to dim**, **On after motion** (seconds), **Dimmed brightness** (0-255), **Motion threshold** (%), **Extra darkening** (numbers, config) | |
| **BLE advertisements** (sensor, diagnostic) | Advertisements heard in the last minute. |
| **SoC temperature**, **Free RAM**, **Free storage**, **CPU load**, **Up since** (sensors, diagnostic) | The panel's health, every minute. |
| **Dashboard in front** (binary sensor, diagnostic) | Whether the dashboard app is the one on screen. |
| **Back to dashboard** (button) | Wakes the screen and opens the default dashboard. |
| **Open view** (text) | A dashboard path (`/lovelace/cameras`, `/history`...): wakes the screen and opens it. |
| **Say** (notify) | The panel says the message with its own text-to-speech. |
| **Bluetooth connections at once** (number, config) | See *Active connections*. |
| **RTSP camera** (switch, config), **RTSP clients** (sensor, diagnostic) | See *The camera for Frigate*. |

Entity names follow the panel's language, English or Spanish (`lang` forces one). Topics are
`wallpanel/<android id>/...`; the panel publishes `online` on `wallpanel/<id>/status` and the
broker publishes `offline` when it goes away.

## Dim or off

Android's lowest brightness on this panel is 3.5 % (10 of 255 at the driver), so a "dimmed" panel
still glows. *With nobody around* = *Turn the screen off* switches the backlight off instead
(`/sys/class/backlight/backlight/bl_power`, which this firmware leaves writable), while Android
stays awake: the dashboard keeps running, the camera keeps watching, and a touch still reaches the
wake shield and turns it back on. (Putting Android itself to sleep would not do: on this panel a
touch does not wake a sleeping screen.)

An LCD does not burn in like an OLED, but a static picture day and night can leave faint image
retention, and the LED backlight is what wears; with the backlight off most of the day, both go
away, and the panel draws less from the PoE switch. Where the backlight cannot be switched, the
panel falls back to its lowest brightness under an opaque black layer.

## Health and the watchdog

Every minute the panel reports its SoC temperature, free RAM and storage, CPU load, when it
booted, and whether the dashboard is in front (from Android's usage events: `tools/install.sh`
grants the permission). An alert on *Free storage* catches the orphaned-Chrome-libraries problem
of [TUNING.md](TUNING.md) before it slows the panel down.

The watchdog keeps the dashboard in front: every 30 s, when the screen is dimmed or nobody touched
it for two minutes, and another app is in front (the Companion app closed or crashed, someone left
Settings open), it brings the dashboard back. It is part of *Back to dashboard when dimming*.

## Opening a view

*Open view* takes a dashboard path and opens it with the Companion app's deep link
(`homeassistant://navigate/<path>`), waking the screen. For a doorbell:

```yaml
- action: text.set_value
  target: { entity_id: text.wall_panel_open_view }
  data: { value: /lovelace/door }
```

The Companion app reloads the page, so it takes a few seconds. The screen dims again after the
usual time, and *Back to dashboard* (or the next dimming) goes back to the default dashboard.

## The speaker

The panel's speaker is a **media player** in Home Assistant, through the ESPHome API (it is an
entity of the ESPHome device, *Speaker*): play a URL or a media source, announcements, volume,
mute, pause, stop. It declares MP3 as its format, so Home Assistant converts what it sends (its
ffmpeg proxy) to something Android plays. An announcement pauses what is playing and resumes it.

```yaml
- action: tts.speak
  target: { entity_id: tts.home_assistant_cloud }      # or Piper, Google Translate...
  data:
    media_player_entity_id: media_player.wall_panel_speaker
    message: "Someone is at the door"
```

**Say** (an MQTT notify entity) uses the panel's own text-to-speech instead (Google TTS on the
test panel, with Spanish and English voices), so it works even when Home Assistant's TTS does not:

```yaml
- action: notify.send_message
  target: { entity_id: notify.wall_panel_say }
  data: { message: "The gate is open" }
```

The MQTT payload can also be `{"text": "...", "lang": "es-AR"}`. Together with an LED notification
(above), a doorbell can light the strips, speak, and open the door camera's view at once.

## The camera for Frigate (RTSP)

With **RTSP camera** on (a switch in the MQTT device, or `rtsp_enabled`), the panel serves its
front camera as H.264 over RTSP, for Frigate or any NVR:

```
rtsp://panel:<password>@<panel IP>:8554/camera
```

The password is generated when RTSP is first switched on (`rtsp_pass` sets your own); it is in the
app's settings screen and in `adb shell dumpsys activity service com.charlie.wallpanel/.PanelService`.
Authentication is Digest, so the password does not travel in the clear; the video itself is not
encrypted, as with any RTSP camera.

In Frigate (through its go2rtc, so Frigate and Home Assistant share one connection to the panel):

```yaml
go2rtc:
  streams:
    wall_panel: rtsp://panel:<password>@<panel IP>:8554/camera

cameras:
  wall_panel:
    ffmpeg:
      inputs:
        - path: rtsp://127.0.0.1:8554/wall_panel
          input_args: preset-rtsp-restream
          roles: [detect, record]
    detect:
      width: 1600
      height: 1200
      fps: 5
```

How it works: the camera draws straight into the SoC's hardware H.264 encoder (MediaCodec,
`OMX.rk.video_encoder.avc`), next to the small stream the presence detection reads, which keeps
working. The encoder runs only while a client is watching and stops ten seconds after the last
one leaves. RTP goes over the RTSP connection (interleaved TCP; a client asking for UDP is told to
use TCP), and a client that falls behind skips to the next keyframe instead of slowing the others.

On the test panel (GC2145 sensor), measured with ffmpeg:

| `rtsp_size` | Frames | CPU (camera + codec + app) | Notes |
|---|---|---|---|
| **1600x1200** (default) | ~8 fps | 32 % of a core | the sensor's whole field of view |
| 1280x720 | ~8 fps | 34 % | cropped to 16:9 |
| 640x480 | ~16 fps | 47 % | the sensor's binned mode |

Above 640x480 the sensor runs at its full-resolution rate, about 8 fps: plenty for Frigate, which
detects at 5. Sixty seconds at 1600x1200 and 2 Mbit/s: 491 frames, none dropped. The camera HAL
scales through Rockchip's RGA, which logs errors at these sizes and falls back to the CPU; that is
most of the CPU above. `rtsp_kbps` and `rtsp_fps` tune the encoder.

## Tuning the camera

Watch **Motion level** while walking past the panel: right in front of it, at a couple of metres,
across the room. Set **Motion threshold** between what you want and what you do not. On the test
panel someone at arm's length gave 70 %, someone passing by 16 %, an empty room 0.

In the dark the camera sees nothing (the **Motion level** stays at 0 and `luma` in the status is
near 0): then only a touch wakes the panel.

## LED notifications

The strips have eight colours and no brightness (see [HARDWARE.md](HARDWARE.md)); any colour you
pick is rounded to the nearest. Effects: Solid, Blink, Fast blink, Heartbeat, Rainbow, Slow blink,
Red and blue.

A notification shows a pattern for a while and then puts the strips back as they were:

```yaml
action: mqtt.publish
data:
  topic: wallpanel/<android id>/led_notify/set
  payload: '{"color": "blue", "effect": "heartbeat", "seconds": 20}'
```

`color` is a name (red, green, blue, yellow, cyan, magenta, white, or the Spanish ones), `#rrggbb`
or `r,g,b`; `effect` an effect's id or name. `off` ends a notification early.

## Bluetooth proxy

The app runs a small ESPHome native API server on port 6053 and announces itself over mDNS as
`_esphomelib._tcp`, so Home Assistant offers it as a discovered **ESPHome** device. Add it (no
encryption key, or see *Encryption* below) and it becomes a Bluetooth scanner like an ESP32 proxy: passive scanning with raw
advertisements, which is what sensors need (Xiaomi, Govee, Inkbird, SwitchBot, BTHome, iBeacons
for presence...).

If it is not discovered, add it by hand: *Settings → Devices & services → Add integration →
ESPHome*, the panel's IP, port 6053.

### Active connections

With **Bluetooth active connections** on (a switch in the MQTT device, or `ble_active`), Home
Assistant can also *connect* to devices through the panel, for the integrations that need it
(locks, some thermostats and meters, SwitchBot commands): connect, read, write with and without
response, notifications and indications, descriptors, pairing and cache clearing, three devices at
a time by default (*Bluetooth connections at once*, `ble_max_connections`, 1 to 7: Android's
Bluetooth stack allows seven links). Home Assistant sees a change at once, in the free-slots
message.

With five devices connected at once on the test panel (an ESP32-C3, a Xiaomi thermometer, an
ESP32-P4 board, another ESP32 and an LD2410 radar), reads on the first one kept a median of
85-120 ms and no errors, as with one. Six and seven were not tried, for want of devices. Switching it restarts the API server, so Home Assistant reconnects and sees the
new capabilities. It starts off.

How it maps onto Android, and what that costs:

- ESPHome names attributes by ATT handle; Android hides handles. A service's and a
  characteristic's instance id are their handles. A descriptor's handle is in a field Android 11
  does not let apps read (`hidden API ... denied`), so the app counts it: the characteristic's
  value handle + 1 + the descriptor's index, which is how GATT servers lay them out in practice.
  (`adb shell settings put global hidden_api_policy 1` would let it read the real one.)
- Android runs one GATT operation at a time per connection: requests are queued.
- **Pairing needs a tap on the panel.** When a device must be paired (Home Assistant asks for it,
  or a read answers "insufficient authentication" and Android pairs by itself), Android shows a
  *Pair with ...?* notification on the panel, because the app runs in the background, and waits
  for someone to accept it. An ordinary app cannot accept it for you (that takes the system's
  `BLUETOOTH_PRIVILEGED`). Once paired, the bond is kept. While Android is pairing, the app waits
  up to 60 s for the operation; any other operation that gets no answer for 9 s is reported as an
  error and the connection dropped, because Android keeps such a link busy and refuses everything
  after it.
- A connection belongs to the API client that opened it, as in ESPHome: its answers go only to
  that client, and it is closed when that client disconnects.

![The proxy test: an ESP32-P4 board (left) showing the ESP32-C3's serial log while the panel (right) reads it over Bluetooth](images/ble-proxy-test.jpg)

*The proxy under test: the ESP32-C3 test server in front, connected to an ESP32-P4 board
([P4OS](https://github.com/charliejgallo/P4OS)) that shows its serial log, while the panel relays
reads, writes and notifications between it and Home Assistant.*

Tested through the panel with `aioesphomeapi`, over the encrypted API: a Xiaomi LYWSD02
thermometer (the full service tree, reads, temperature notifications through its CCCD) and an
ESP32-C3 running [test/esp32-gatt](../test/esp32-gatt), where [test/proxy_test.py](../test/proxy_test.py)
passes all 14 checks: connect (1.1 s, MTU 247), services, read, a 200-byte write read back, 20
writes without response, notifications, indications, an encrypted read (after accepting the
pairing notification), pair, clear cache, disconnect, unpair and the free slots.

### Encryption

ESPHome's Noise encryption (`Noise_NNpsk0_25519_ChaChaPoly_SHA256`) is implemented. Create a key
on the panel and give it to Home Assistant:

```bash
adb shell am start-foreground-service -n com.charlie.wallpanel/.PanelService --es cmd gen_api_key
adb shell dumpsys activity service com.charlie.wallpanel/.PanelService | grep api_key
```

(or *New encryption key* in the app's settings). From then on a client without the key is told the
connection requires encryption, and Home Assistant asks for it (*Settings → Devices & services →
ESPHome → the panel → Reconfigure*). `api_plaintext` = 1 keeps accepting clients without the key
while you switch over. `api_key` = empty goes back to plaintext.

The key travels only in that `dumpsys` output and the app's settings screen, never over MQTT.

### Limits

- Android 11 needs location turned on to return scan results, and does not tell apps whether an
  address is public or random: every address is reported as public. Connecting works anyway,
  because Android remembers each device's address type from the scan.
- The scan is restarted every 25 minutes, because Android quietly downgrades a scan that runs for
  30 minutes.
- Each connection takes radio time from scanning. On the test panel five connections made no
  measurable difference to reads, but how many advertisements still get through depends on the
  connected devices' intervals: if sensors start reporting late, lower the limit.
