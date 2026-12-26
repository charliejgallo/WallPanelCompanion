# Changelog

## 0.8.1 — 2026-12-25

- **No false *Camera problem* after a restart of the app.** Android refuses the camera for an instant
  when it restarts the app in the background, and that instant could stay in Home Assistant for a
  minute. Now it takes a failure of 25 s, and both the problem and its end are told at once.
- *Dashboard in front* no longer goes off for a minute for the same reason.

## 0.8.0 — 2026-12-25

- **Updates from Home Assistant.** An *Update* entity shows the latest release on GitHub with what
  is new in it, and its *Install* button installs it: the app downloads the APK, checks it (size,
  SHA-256, package, a higher version; Android refuses another signature) and installs it through
  the panel's own adb, in about five seconds on the test panel. Nothing is installed without
  pressing it. `update_check` = 0 stops the app from asking GitHub.
- **Restart panel** and **Restart app** buttons.
- **Automatic brightness**, off by default: the awake brightness follows the light the camera sees,
  between *Brightness in the dark* and the *Screen* light's brightness. *Ambient light* is a sensor
  of its own.
- **A camera that hangs is noticed.** If it stops sending pictures without any error, the app opens
  it again after 30 s, and restarts itself if even that does not return. *Camera problem* tells
  Home Assistant.
- **Sound in the RTSP stream** (*RTSP sound*, off by default): the panel's microphone as AAC, open
  only while someone listens.
- The RTSP switches and password are in the app's settings screen too.

## 0.7.4 — 2026-12-25

- **The dashboard was reopened every 30 seconds** although it was already in front, and *Dashboard in
  front* said off: Android records which app came to the front a moment after it happens, and the
  app missed the event that was still on its way, for good. Each check now goes over the last
  minute again.
- **An empty line sent to the RTSP port closed the whole app**, with no login needed: a network scan
  was enough. A malformed message on the ESPHome port could do the same. Now that client is
  dropped, and nothing else.
- **A black screen after a restart of the app.** With *Turn the screen off*, if Android killed the
  app while the backlight was off, it came back thinking the screen was on, and touches went
  through to a dashboard nobody could see until the next time it dimmed. The app now switches the
  backlight on when it starts.
- **Any app on the panel could change the settings**, network adb included: `StartActivity`, which
  has to be open to others, handed what it was given on to the service. Now it passes nothing on.
- **Speaker**: a *Say* sent while the voice was starting was lost, and if the voice failed to start
  it stayed silent until the next reboot. A media player command that arrived just as something
  began to play could close the app; and music paused for an announcement that could not be
  played did not come back.
- **Bluetooth proxy**: when Android loses the scan (Bluetooth switched off and on), it starts again
  after two minutes of silence instead of up to 25, and *BLE advertisements* drops to 0 instead of
  showing the last value.
- **Camera**: switching it off and on quickly could leave it off.
- `tools/set_mqtt.sh` gives the panel a new MQTT password without showing it or leaving it in the
  shell history.
- Accents in `device_name` no longer leave dashes in the ESPHome name of a new panel (*Jardín* is
  `jardin`).

## 0.7.3 — 2026-12-24

- **Home Assistant lost the ESPHome device every 90 seconds**, for a moment: the app dropped a
  client it had not heard from in 90 s, counting on Home Assistant's pings, but Home Assistant only
  pings a device it hears nothing from, and the Bluetooth proxy streams advertisements all the
  time. Now the app pings the client itself after 30 s of silence, and drops it at 90 s only if
  nothing comes back.

## 0.7.2 — 2026-12-13

- **Presence detection came back by itself only half the time.** When Android kills the app and
  restarts its service in the background, it refuses the camera, and the app restarts itself from
  the foreground to get it back. That only caught the refusal when it came as the camera device's
  error 3; it can also come as `openCamera()` throwing `CAMERA_DISABLED` ("disabled by policy"),
  and then the camera stayed off for good: on the test panel, three and a half days without
  waking for anyone. Now both are caught; killing the process on the panel, the camera was back
  in about a second.

## 0.7.1 — 2026-12-04

- **Language** from Home Assistant: a select (*Auto*, *English*, *Español*) renames every entity
  at once, without changing their ids. Until now it was only `lang` over adb.
- The ESPHome name no longer follows the language: it is fixed the first time the API starts
  (`api_name`), so switching languages, or `device_name`, does not make Home Assistant refuse the
  panel as a different device.

- **Fixed a boot loop.** `build.sh` wrote a v4 signature (`.idsig`) next to the APK, so `adb install`
  installed incrementally (incfs), and this panel's kernel panics remounting incfs at boot: the
  next reboot looped on the boot logo. `build.sh` no longer signs v4 and `tools/install.sh`
  installs with `--no-incremental`. The release APKs were never affected (no `.idsig` was
  published). How the test panel was rescued: docs/HARDWARE.md.

## 0.7.0 — 2026-12-01

- **Network adb** from Home Assistant: a switch, and it switches itself off after *Network adb off
  after* minutes (120 by default), whoever switched it on. `WRITE_SECURE_SETTINGS`, granted by
  `tools/install.sh`. docs/SECURITY.md.

## 0.6.1 — 2026-12-01

- **Turn the screen off** instead of dimming (*With nobody around*, a select in Home Assistant;
  `dim_mode`): the backlight goes off while Android stays awake, so a touch or motion still wakes
  the panel. Spares the LCD's backlight and the PoE budget.

## 0.6.0 — 2026-12-01

- **RTSP camera** for Frigate or any NVR: the front camera as H.264 from the SoC's hardware
  encoder, `rtsp://panel:<password>@<panel>:8554/camera`, Digest login, RTP over TCP. 1600x1200 at
  about 8 fps by default; the encoder runs only while a client watches; presence detection keeps
  running. A switch and a clients sensor in Home Assistant.

## 0.5.0 — 2026-12-01

- **Speaker**: a media player in Home Assistant through the ESPHome API (URLs and media sources,
  announcements that pause and resume what plays, volume, mute, pause, stop; MP3 through Home
  Assistant's ffmpeg proxy), and a *Say* notify entity that speaks with the panel's own TTS.
- **Health**: SoC temperature, free RAM, free storage, CPU load, boot time and *Dashboard in front*.
- **Watchdog**: brings the dashboard back when it is not in front while dimmed or untouched for two
  minutes.
- **Open view** (text) and **Back to dashboard** (button): the Companion app's deep link, waking
  the screen.

## 0.4.3 — 2026-12-01

- The number of GATT connections at once is a setting (`ble_max_connections`, 1 to 7, default 3)
  and a number in Home Assistant, *Bluetooth connections at once*; Home Assistant gets the new
  limit at once. Five at once tested through the panel: reads kept a median of 85-120 ms.

## 0.4.2 — 2026-12-01

- A GATT connection belongs to the API client that opened it: its answers go only there, and it is
  closed when that client leaves (before, a test client leaving with Home Assistant still
  connected left the BLE connection open).
- While Android is pairing a device, an operation waits up to 60 s, so someone can accept the
  pairing notification on the panel.
- test/esp32-gatt only updates the characteristics the peer subscribed to (a pending update held
  NimBLE's indication queue). test/proxy_test.py: 14 of 14 through the panel, encrypted.

## 0.4.1 — 2026-12-01

- Fixed a crash: an advertisement sent while the API connection was closing (a race on the output
  stream) took the app down. Android restarted it from the background, where Android 11 refuses
  the camera, so presence stopped working.
- When Android refuses the camera, the app starts itself again from the foreground (at most every
  two minutes) and the camera comes back.
- Camera retries are one at a time: Android reports a failure through two callbacks, and the
  retries doubled every round.

## 0.4.0 — 2026-12-01

- **Active Bluetooth proxy**: Home Assistant can connect to BLE devices through the panel (connect,
  services, read, write, notify/indicate, descriptors, pairing, cache clearing, three at a time).
  Off by default; a *Bluetooth active connections* switch in Home Assistant (`ble_active`).
- **Encrypted API**: ESPHome's Noise (`Noise_NNpsk0_25519_ChaChaPoly_SHA256`), with X25519 in
  plain Java. `cmd gen_api_key`, `api_key`, `api_plaintext` for the switch-over. Off by default.
- test/esp32-gatt: a GATT test server for an ESP32; test/proxy_test.py drives it through the panel.

## 0.3.1 — 2026-12-01

- The camera asks for one frame at a time at 320×240, instead of a 15-20 fps stream at 176×144:
  the camera's cost went from a third of a core to under a tenth, and the HAL stopped logging an
  RGA error per frame. `camera_size` picks another size.
- Back to the dashboard when dimming (`return_home`, a switch in Home Assistant): a panel left on
  another app, or whose Companion app closed, is on the dashboard again once it dims.
- docs/TUNING.md: Home Assistant as the preferred home app, compiling it ahead of time, the
  camera's cost, and what the dashboard itself costs.

## 0.3.0 — 2026-12-01

- **Bluetooth proxy for Home Assistant**: an ESPHome native API server (plaintext, port 6053,
  announced over mDNS) that streams raw BLE advertisements, like an ESP32 `bluetooth_proxy` in
  passive mode. New entities: *Bluetooth proxy* switch, *BLE advertisements* per minute.
- Renamed Wall Panel Companion (`com.charlie.wallpanel`); code and documentation in English;
  entity names and the settings screen in English or Spanish after the panel's language.
- LED effects have ids (`blink`, `heartbeat`...) and accept their names in either language.
- Panels set up with 0.2 keep their Home Assistant entities (`id_prefix=atenuador`).

## 0.2.0 — 2026-12-01

- The side LED strips as an RGB light with effects, and timed notifications (`led_notify`).

## 0.1.0 — 2026-11-30

- Dims the screen after a while without touch or motion; a touch wakes it without pressing the
  dashboard; the front camera wakes it for someone close by. MQTT discovery for Home Assistant.
