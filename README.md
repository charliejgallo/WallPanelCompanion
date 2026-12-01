# Wall Panel Companion

A small Android app, and a guide, for the cheap PoE wall tablets built on a **Rockchip RK3566**
with Android 11 that are sold as Home Assistant panels (10", 1280×800, Ethernet with PoE, RGB
light strips on the sides). The Home Assistant Companion app stays in front as the dashboard and
launcher; this app runs beside it and does the things the panel itself does badly or not at all:

- **The screen dims by itself and wakes for people.** After a minute with no touch and nobody in
  front of it, the backlight goes down. A touch anywhere brings it back, and the first touch only
  wakes it: it never presses whatever button was under the finger. Someone walking right past it
  wakes it too, for a shorter while, seen by the front camera (the light and proximity sensors that
  Android lists do not exist on this board).
- **The side LED strips from Home Assistant**, as an RGB light with effects (blink, heartbeat,
  rainbow...), and as notifications: a doorbell can make them beat blue for twenty seconds and then
  go back to what they were.
- **A Bluetooth proxy for Home Assistant.** The panel speaks ESPHome's native API, so Home
  Assistant adds it like an ESP32 running `bluetooth_proxy` and hears every BLE sensor around it:
  thermometers, plant sensors, presence. With active connections on, Home Assistant also connects
  to devices through it (locks, meters, anything that needs GATT), and the API can be encrypted
  with ESPHome's own Noise key.
- **A camera for Frigate**: the front camera as H.264 over RTSP, encoded in hardware, only while
  someone watches, with the presence detection still running.
- **The speaker in Home Assistant**: a media player for `tts.speak`, chimes and announcements,
  and a *Say* entity that speaks with the panel's own voice.
- **It looks after itself**: temperature, memory, storage and load as sensors, and a watchdog that
  brings the dashboard back if the Companion app closes or another app is left open. Home
  Assistant can open any view on it (a doorbell showing the door camera).
- **Everything is set from Home Assistant**, over MQTT discovery: the screen as a light (on/dim,
  brightness), *motion nearby*, the motion level for tuning, the time before dimming, the dimmed
  brightness, the camera and proxy switches.

![Testing the Bluetooth proxy: the panel with its Home Assistant dashboard, an ESP32-C3 test server, and an ESP32-P4 board showing the C3's log](docs/images/ble-proxy-test.jpg)

The app is about 60 KB, has no dependencies, needs no root, and is built with a shell script, no Gradle.

The [guide](docs/) covers the rest of what made the panel usable: a full backup of the eMMC before
touching anything, the 20 GB of orphaned Chrome libraries that had filled its storage, what to stop
in the background, and what the hardware really has.

## Getting started

1. **Back the panel up.** [docs/BACKUP.md](docs/BACKUP.md). These panels ship with network adb open
   and `adb root` working, so it is a matter of two scripts.
2. **Clean it up.** [docs/TUNING.md](docs/TUNING.md): free the storage, keep only Home Assistant in
   the foreground.
3. **Build and install the app** ([docs/BUILDING.md](docs/BUILDING.md)):

   ```bash
   ./build.sh
   MQTT_HOST=192.168.1.10 MQTT_USER=panel MQTT_PASSWORD=secret tools/install.sh 192.168.1.50
   ```

4. **In Home Assistant**, the panel shows up as an MQTT device, and as a discovered ESPHome device
   for the Bluetooth proxy. [docs/HOME-ASSISTANT.md](docs/HOME-ASSISTANT.md).

## The guide

| | |
|---|---|
| [HARDWARE.md](docs/HARDWARE.md) | What the board has and what the firmware only pretends to have; the LED driver; security. |
| [BACKUP.md](docs/BACKUP.md) | Full eMMC backup over the network, verified, and how to restore it. |
| [TUNING.md](docs/TUNING.md) | Storage, background apps, Chrome, animations, keeping the screen on. |
| [HOME-ASSISTANT.md](docs/HOME-ASSISTANT.md) | The entities, the LED notifications, the Bluetooth proxy, tuning the camera. |
| [BUILDING.md](docs/BUILDING.md) | Building without Gradle, settings from adb, `dumpsys` status. |

## Status

Tested on one panel: build `XB-RK3566-NR-EN-02MJ101-HNH9365-EDITION11-20250210` (Android 11,
security patch 2021-10-01), with Home Assistant 2026.11. Other RK3566 panels with the same vendor
`adw` driver should work as they are; on panels without it the LED light is simply not offered.

## License

MIT. See [LICENSE](LICENSE).
