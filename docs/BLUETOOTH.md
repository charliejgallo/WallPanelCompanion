# The Bluetooth proxy

The app runs a small ESPHome native API server on port 6053 and announces itself over mDNS as
`_esphomelib._tcp`, so Home Assistant offers it as a discovered **ESPHome** device. Added, it
becomes a Bluetooth proxy like an ESP32 running `bluetooth_proxy`: Home Assistant hears every BLE
device around the panel (Xiaomi, Govee, Inkbird, SwitchBot, BTHome, iBeacons for presence...).

If it is not discovered, add it by hand: *Settings → Devices & services → Add integration →
ESPHome*, the panel's IP, port 6053.

## Passive

Raw advertisements, which is what sensors need. Android's LE scanner runs continuously in low
latency mode; advertisements go to Home Assistant in batches every 100 ms. On the test panel it
hears 700 to 1,900 a minute.

## Active connections

With **Bluetooth active connections** on (a switch in Home Assistant, or `ble_active`), Home
Assistant can also *connect* to devices through the panel, for the integrations that need it
(locks, some thermostats and meters, SwitchBot commands): connect, read, write with and without
response, notifications and indications, descriptors, pairing and cache clearing. It starts off;
switching it restarts the API server, so Home Assistant reconnects and sees the new capabilities.

**Bluetooth connections at once** (`ble_max_connections`, 1 to 7, default 3) sets how many devices
at a time; Android's Bluetooth stack allows seven links. Home Assistant gets a change at once, in
the free-slots message. With five devices connected at once on the test panel (an ESP32-C3, a
Xiaomi thermometer, an ESP32-P4 board, another ESP32 and an LD2410 radar), reads on the first one
kept a median of 85-120 ms and no errors, as with one. Six and seven were not tried, for want of
devices.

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
  `BLUETOOTH_PRIVILEGED`). Once paired, the bond is kept. While Android is pairing, an operation
  waits up to 60 s; any other operation that gets no answer for 9 s is reported as an error and the
  connection dropped, because Android keeps such a link busy and refuses everything after it.
- A connection belongs to the API client that opened it, as in ESPHome: its answers go only to
  that client, and it is closed when that client disconnects.

![The proxy test: an ESP32-P4 board (left) showing the ESP32-C3's serial log while the panel (right) reads it over Bluetooth](images/ble-proxy-test.jpg)

*The proxy under test: the ESP32-C3 test server in front, connected to an ESP32-P4 board
([P4OS](https://github.com/charliejgallo/P4OS)) that shows its serial log, while the panel relays
reads, writes and notifications between it and Home Assistant.*

Tested through the panel with `aioesphomeapi` (the library Home Assistant uses), over the
encrypted API: a Xiaomi LYWSD02 thermometer (the full service tree, reads, temperature
notifications through its CCCD) and an ESP32-C3 running [test/esp32-gatt](../test/esp32-gatt),
where [test/proxy_test.py](../test/proxy_test.py) passes all 14 checks: connect (1.1 s, MTU 247),
services, read, a 200-byte write read back, 20 writes without response, notifications,
indications, an encrypted read (after accepting the pairing notification), pair, clear cache,
disconnect, unpair and the free slots.

## Encryption

ESPHome's Noise encryption (`Noise_NNpsk0_25519_ChaChaPoly_SHA256`) is implemented, with X25519 in
plain Java (Android 11 has none for apps; checked against RFC 7748 and the JDK). Create a key on the
panel and give it to Home Assistant:

```bash
adb shell am start-foreground-service -n com.charlie.wallpanel/.PanelService --es cmd gen_api_key
adb shell dumpsys activity service com.charlie.wallpanel/.PanelService | grep api_key
```

(or *New encryption key* in the app's settings). From then on a client without the key is told the
connection requires encryption, and Home Assistant asks for it (*Settings → Devices & services →
ESPHome → the panel → Reconfigure*). `api_plaintext` = 1 keeps accepting clients without the key
while you switch over; `api_key` = empty goes back to plaintext. The key travels only in that
`dumpsys` output and the app's settings screen, never over MQTT.

## Limits

- Android 11 needs location turned on to return scan results, and does not tell apps whether an
  address is public or random: every address is reported as public. Connecting works anyway,
  because Android remembers each device's address type from the scan.
- The scan is restarted every 25 minutes, because Android quietly downgrades a scan that runs for
  30 minutes.
- Each connection takes radio time from scanning. On the test panel five connections made no
  measurable difference to reads, but how many advertisements still get through depends on the
  connected devices' intervals: if sensors start reporting late, lower the limit.
