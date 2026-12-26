# Wall Panel Companion

A small Android app, and a guide, for the cheap PoE wall tablets built on a **Rockchip RK3566**
with Android 11 that are sold as Home Assistant panels (10", 1280×800, Ethernet with PoE, RGB light
strips on the sides). The Home Assistant Companion app stays in front as the dashboard and
launcher; this app runs beside it and does what the panel itself does badly or not at all.

![Testing the Bluetooth proxy: the panel with its Home Assistant dashboard, an ESP32-C3 test server, and an ESP32-P4 board showing the C3's log](docs/images/ble-proxy-test.jpg)

## What it does

- **The screen sleeps and wakes for people** ([SCREEN.md](docs/SCREEN.md)). With nobody around
  it dims, or switches the backlight off altogether. A touch anywhere wakes it, and the first touch
  only wakes it: it never presses the button under the finger. Someone walking up to it wakes it
  too, seen by the front camera (the light and proximity sensors Android lists do not exist on this
  board). It always comes back to the dashboard, and Home Assistant can open any view on it.
- **A Bluetooth proxy** ([BLUETOOTH.md](docs/BLUETOOTH.md)). The panel speaks ESPHome's native
  API, so Home Assistant adds it like an ESP32 running `bluetooth_proxy`: every BLE sensor around
  it, and active connections for the devices that need them (up to seven at once), with ESPHome's
  Noise encryption.
- **A camera for Frigate** ([CAMERA.md](docs/CAMERA.md)): the front camera as H.264 over RTSP,
  encoded in hardware, only while someone watches, with the panel's microphone if you want it.
- **The speaker** ([SPEAKER.md](docs/SPEAKER.md)): a media player for `tts.speak`, chimes and
  announcements, and a *Say* entity that speaks with the panel's own voice.
- **The side LED strips** ([LEDS.md](docs/LEDS.md)): an RGB light with effects, and notifications
  that go back to what the strips were doing.
- **It looks after itself**: temperature, memory, storage and load as sensors, a watchdog that
  brings the dashboard back if the Companion app closes or another app is left open, and the camera
  back within a second when Android restarts the app in the background, or after it hangs.
- **It updates from Home Assistant** ([HOME-ASSISTANT.md](docs/HOME-ASSISTANT.md#updates-and-restarts)):
  a new release here shows up as an update with an *Install* button, and there are buttons to
  restart the app or the panel.
- **It closes the door the firmware leaves open** ([SECURITY.md](docs/SECURITY.md)): adb, over
  the network and over USB, root with no password on these panels, stays off and is opened from Home
  Assistant when needed.

Everything is set from Home Assistant ([HOME-ASSISTANT.md](docs/HOME-ASSISTANT.md)), by MQTT
discovery and the ESPHome integration, in **English or Spanish**: a *Language* select renames every
entity at once, and their ids, history and automations stay as they were. The app is under 100 KB,
has no dependencies, needs no root, and builds with a shell script, without Gradle.

<table>
<tr>
<td width="50%"><img src="docs/images/ha-mqtt-device.png" alt="The panel's MQTT device in Home Assistant: controls, sensors and activity"></td>
<td width="50%"><img src="docs/images/ha-esphome-device.png" alt="The panel's ESPHome device in Home Assistant: the speaker and a Bluetooth device connected through the proxy"></td>
</tr>
<tr>
<td>The MQTT device: screen, LED strips, presence, settings and health.</td>
<td>The ESPHome device: the speaker, and the Bluetooth proxy with a device connected through it.</td>
</tr>
</table>

<details>
<summary>Every entity of the MQTT device</summary>
<br>
<img src="docs/images/ha-mqtt-entities.png" alt="Every entity of the MQTT device: controls, sensors, the Say notifier, configuration and diagnostics" width="420">
</details>

The guide also covers what made the panel usable in the first place: a full backup of the eMMC
before touching anything, the 20 GB of orphaned Chrome libraries that had filled its storage, what
to stop in the background, and what the hardware really has. And how to get a panel back: the
USB-C port is an adb device too (here read by an ESP32-P4 board running
[P4OS](https://github.com/charliejgallo/P4OS), [SECURITY.md](docs/SECURITY.md#adb-over-usb)), and
the one thing that sent the test panel into a boot loop, an incremental `adb install`, is
documented with the way out ([HARDWARE.md](docs/HARDWARE.md#never-install-incrementally)).

<img src="docs/images/usb-adb-from-p4.jpg" alt="An ESP32-P4 board reading the wall panel over adb through its USB-C port" width="420">

## Getting started

1. **Back the panel up** ([BACKUP.md](docs/BACKUP.md)). These panels ship with network adb open and
   `adb root` working, so it is a matter of two scripts.
2. **Clean it up** ([TUNING.md](docs/TUNING.md)): free the storage, keep only Home Assistant in the
   foreground, make it the home app.
3. **Install the app**: the latest APK,
   [`wallpanel-0.8.1.apk`](../../releases/download/v0.8.1/wallpanel-0.8.1.apk) from
   [release 0.8.1](../../releases/tag/v0.8.1), or build it ([BUILDING.md](docs/BUILDING.md)):

   ```bash
   MQTT_HOST=192.168.1.10 MQTT_USER=panel MQTT_PASSWORD=secret tools/install.sh 192.168.1.50 wallpanel-0.8.1.apk
   ```

   Then reboot the panel once. `tools/install.sh` never installs incrementally: on these panels an
   incremental `adb install` ends in a boot loop at the next reboot
   ([HARDWARE.md](docs/HARDWARE.md#never-install-incrementally)).

4. **In Home Assistant** the panel appears as an MQTT device, and as a discovered ESPHome device
   ([HOME-ASSISTANT.md](docs/HOME-ASSISTANT.md)).

## The guide

| | |
|---|---|
| [HARDWARE.md](docs/HARDWARE.md) | What the board has and what the firmware only pretends to have; the LED driver; security as shipped. |
| [BACKUP.md](docs/BACKUP.md) | A full eMMC backup over the network, verified, and how to restore it. |
| [TUNING.md](docs/TUNING.md) | Storage, background apps, the home app, compiling ahead of time, what the dashboard costs. |
| [HOME-ASSISTANT.md](docs/HOME-ASSISTANT.md) | Connecting, every entity, recipes (a doorbell, storage alerts). |
| [SCREEN.md](docs/SCREEN.md) | Dim or off, waking by touch and presence, tuning the camera, the watchdog, opening views. |
| [BLUETOOTH.md](docs/BLUETOOTH.md) | The ESPHome Bluetooth proxy: passive, active connections, encryption, how it was tested. |
| [CAMERA.md](docs/CAMERA.md) | The camera over RTSP for Frigate, measured. |
| [SPEAKER.md](docs/SPEAKER.md) | The media player and *Say*. |
| [LEDS.md](docs/LEDS.md) | The side strips: colours, effects, notifications. |
| [SECURITY.md](docs/SECURITY.md) | Network adb off and opened from Home Assistant, SELinux, what is encrypted. |
| [BUILDING.md](docs/BUILDING.md) | Building without Gradle, installing, every setting from adb, `dumpsys` status, the code. |

[test/](test) holds a GATT test server for an ESP32 and the script that checks the Bluetooth proxy
against it; [tools/](tools) the backup, cleanup and install scripts. Changes are in
[CHANGELOG.md](CHANGELOG.md).

## Status

**Current release: [0.8.1](../../releases/tag/v0.8.1)** (2026-12-25). It updates itself
from Home Assistant when you press *Install*, has buttons to restart the app and the panel, can
follow the light in the room, notices a camera that hangs, and can add the microphone to the RTSP
stream. It has to be installed by hand once; from then on new releases show up in Home Assistant.
0.8.1 fixes a false *Camera problem* after a restart of the app.
Every change is in [CHANGELOG.md](CHANGELOG.md).

Tested on one panel: build `XB-RK3566-NR-EN-02MJ101-HNH9365-EDITION11-20250210` (Android 11,
security patch 2021-10-01), with Home Assistant 2026.12. Other RK3566 panels with the same vendor
`adw` driver should work as they are; on panels without it the LED light is simply not offered, and
where the backlight cannot be switched off the panel dims under a black layer instead.

## License

MIT. See [LICENSE](LICENSE).
