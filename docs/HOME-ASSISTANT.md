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
| **Motion nearby** (binary sensor) | Someone in front of the camera; on for 5 s after the last motion. |
| **Motion level** (sensor, diagnostic) | % of the picture that changed, four times a second. For tuning. |
| **LED strips** (light) | The side strips: colour and effect. |
| **Camera detection**, **Bluetooth proxy**, **Back to dashboard when dimming** (switches, config) | |
| **Time to dim**, **On after motion** (seconds), **Dimmed brightness** (0-255), **Motion threshold** (%), **Extra darkening** (numbers, config) | |
| **BLE advertisements** (sensor, diagnostic) | Advertisements heard in the last minute. |

Entity names follow the panel's language, English or Spanish (`lang` forces one). Topics are
`wallpanel/<android id>/...`; the panel publishes `online` on `wallpanel/<id>/status` and the
broker publishes `offline` when it goes away.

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
encryption key) and it becomes a Bluetooth scanner like an ESP32 proxy: passive scanning with raw
advertisements, which is what sensors need (Xiaomi, Govee, Inkbird, SwitchBot, BTHome, iBeacons
for presence...).

If it is not discovered, add it by hand: *Settings → Devices & services → Add integration →
ESPHome*, the panel's IP, port 6053.

Limits:

- **No active connections** (GATT): devices that must be connected to, rather than listened to,
  need a real ESP32 proxy.
- **Plaintext only.** The API connection is not encrypted (ESPHome's Noise encryption is not
  implemented); keep the panel on your own network.
- Android 11 needs location turned on to return scan results, and does not tell apps whether an
  address is public or random: every address is reported as public.
- The scan is restarted every 25 minutes, because Android quietly downgrades a scan that runs for
  30 minutes.
