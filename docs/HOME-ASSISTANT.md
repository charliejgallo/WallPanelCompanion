# Home Assistant

The panel appears in Home Assistant as two devices:

- **An MQTT device** (*Wall panel*, or *Tablet pared* in Spanish; `device_name` renames it): the
  screen, presence, LED strips, health, and the switches and settings of everything else.
- **An ESPHome device**: the Bluetooth proxy and the speaker, through ESPHome's native API.

![The MQTT device in Home Assistant](images/ha-mqtt-device.png)

![The ESPHome device in Home Assistant](images/ha-esphome-device.png)

## Connecting

**MQTT**: give the app the broker (the Mosquitto add-on, usually), from the settings screen, from
`tools/install.sh`, or from adb (as root):

```bash
adb root
adb shell am start-foreground-service -n com.charlie.wallpanel/.PanelService \
  --es mqtt_host 192.168.1.10 --es mqtt_user panel --es mqtt_pass "'secret'"
```

To change the broker's password later, `tools/set_mqtt.sh 192.168.1.50` asks for the new one without
showing it and waits until the panel connects. Switch *Network adb* on **before** changing it in the
broker: once the panel is off MQTT that switch does not reach it.

The device and its entities appear by MQTT discovery. Topics are `wallpanel/<android id>/...`; the
panel publishes `online` on `wallpanel/<id>/status`, and the broker `offline` when it goes away.

**ESPHome**: Home Assistant discovers the panel over mDNS and offers to add it; with an encryption
key it asks for the key. See [BLUETOOTH.md](BLUETOOTH.md).

## Entities

Names are in English or Spanish: **Language** (*Auto*, *English*, *Español*) chooses, and *Auto*
follows the panel's own language. Changing it renames every entity in Home Assistant at once; their
entity ids, history and automations stay as they were (Home Assistant can rename the ids too, from
the device page).

| Entity | Kind | |
|---|---|---|
| **Screen** | light | On = awake, off = dark; brightness = the awake brightness. [SCREEN.md](SCREEN.md) |
| **With nobody around** | select, config | *Dim* or *Turn the screen off*. |
| **Language** | select, config | *Auto*, *English* or *Español*: the names of every entity. |
| **Automatic brightness**, **Brightness in the dark** | switch, number, config | Follows the light in the room. [SCREEN.md](SCREEN.md#automatic-brightness) |
| **Ambient light** | sensor, diagnostic | 0-100 %, as the camera sees it. |
| **Time to dim**, **On after motion** | numbers (s), config | |
| **Dimmed brightness**, **Extra darkening** | numbers, config | 0-255; a black layer while dimmed. |
| **Motion nearby** | binary sensor | Someone in front of the camera; on for 5 s after the last motion. |
| **Motion level** | sensor, diagnostic | % of the picture that changed. For tuning **Motion threshold**. |
| **Camera detection**, **Back to dashboard when dimming** | switches, config | |
| **Back to dashboard** | button | Wakes the screen on the default dashboard. |
| **Open view** | text | A dashboard path: wakes the screen and opens it. |
| **LED strips** | light | Colour and effect. [LEDS.md](LEDS.md) |
| **Say** | notify | Speaks with the panel's own voice. [SPEAKER.md](SPEAKER.md) |
| **Speaker** | media player (ESPHome) | `tts.speak`, sounds, announcements, volume. |
| **RTSP camera** | switch, config | The camera for Frigate. [CAMERA.md](CAMERA.md) |
| **RTSP sound** | switch, config | The microphone in that stream. |
| **RTSP clients** | sensor, diagnostic | How many are watching. |
| **Camera problem** | binary sensor, diagnostic | The camera has been failing for 25 s; the app keeps trying to get it back. |
| **Bluetooth proxy**, **Bluetooth active connections** | switches, config | [BLUETOOTH.md](BLUETOOTH.md) |
| **Bluetooth connections at once** | number, config | 1 to 7. |
| **BLE advertisements** | sensor, diagnostic | Heard in the last minute. |
| **SoC temperature**, **Free RAM**, **Free storage**, **CPU load**, **Up since** | sensors, diagnostic | Every minute. |
| **Dashboard in front** | binary sensor, diagnostic | Whether the dashboard app is on screen. |
| **Update** | update | A new release, and its *Install* button. See below. |
| **Restart panel**, **Restart app** | buttons, config | See below. |
| **Network adb**, **Network adb off after** | switch, number (min), config | [SECURITY.md](SECURITY.md) |

<details>
<summary>All of them, as Home Assistant shows them</summary>
<br>
<img src="images/ha-mqtt-entities.png" alt="Every entity of the MQTT device" width="420">
</details>

## Updates and restarts

**Update** asks GitHub for the latest release a minute after the app starts and every six hours, and
shows its version and what is new. Nothing installs by itself. Pressing *Install*:

1. The app asks GitHub again and downloads the APK. It checks its size and SHA-256 against what
   GitHub says, that it is this app and that its version is higher. Android then refuses it unless it
   is signed with the same key as the installed one, so an APK you built yourself does not update to
   the published ones, nor the other way round.
2. Android 11 does not let an app install anything without someone accepting it on the screen, but
   adb does, and on these panels adb asks for no authorization. If network adb is off, the app
   switches it on, connects to it from inside the panel and streams the APK to Android's installer,
   never incrementally ([HARDWARE.md](HARDWARE.md#never-install-incrementally)).
3. Android restarts the app. Once the new version is connected to the broker, it switches adb off
   again: about half a minute in all. If the new version did not start, adb would stay on, so that
   you can get in and fix it.

If something fails, the reason is in the entity's notes, and the installed version stays.

The app only talks to `api.github.com` and GitHub's downloads, and sends nothing about the panel.
`update_check` = 0 stops it from asking on its own, and `update_url` points it to another
repository's `releases/latest` (a fork's).

**Restart panel** reboots it the same way, through its own adb. **Restart app** only ends the app:
Android starts it again in a couple of seconds, and the dashboard does not notice. A *retained* MQTT
command is ignored for these three, or it would restart the panel at every connection.

## Recipes

**A doorbell**: light the strips, speak, and show the door camera.

```yaml
actions:
  - action: mqtt.publish
    data:
      topic: wallpanel/<android id>/led_notify/set
      payload: '{"color": "blue", "effect": "heartbeat", "seconds": 30}'
  - action: notify.send_message
    target: { entity_id: notify.wall_panel_say }
    data: { message: "Someone is at the door" }
  - action: text.set_value
    target: { entity_id: text.wall_panel_open_view }
    data: { value: /lovelace/door }
```

**Storage running out** (the orphaned Chrome libraries of [TUNING.md](TUNING.md) can come back):

```yaml
triggers:
  - trigger: numeric_state
    entity_id: sensor.wall_panel_free_storage
    below: 20
actions:
  - action: notify.notify
    data: { message: "The wall panel is running out of storage" }
```

**Dark at night, awake for the morning**: switch *With nobody around* to *Turn the screen off* at
night and back to *Dim* in the morning (`select.select_option`), or leave it off all day: a touch
or someone walking up wakes it.
