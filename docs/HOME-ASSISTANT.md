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
