# Building

No Gradle and no dependencies: `build.sh` runs the SDK's tools by hand (aapt2, javac, d8,
zipalign, apksigner). It needs a JDK 17 and two SDK packages:

```bash
brew install openjdk@17 android-commandlinetools
sdkmanager --sdk_root=$HOME/Library/Android/sdk "platforms;android-30" "build-tools;34.0.0"
./build.sh                       # -> dist/wallpanel-<version>.apk
```

`JAVA_HOME` and `ANDROID_HOME` override the defaults. The first build creates
`app/release.keystore` (not in git): keep it, since Android only accepts an update signed with the
same key.

## Installing

```bash
tools/install.sh 192.168.1.50
```

It installs the APK and grants what the app needs, which on a normal phone the user would grant by
hand: drawing over other apps (the touch watcher and the wake shield), changing system settings
(brightness and screen timeout), the camera, location (Android 11 only returns BLE scan results
with it), the microphone (used only with `rtsp_audio`), and leaving battery optimisation. Then it starts the service through `StartActivity`,
because Android 11 only lets a service use the camera and location when it was started from the
foreground. At boot, `BootReceiver` does the same.

It installs with `--no-incremental`, and `build.sh` signs without a v4 signature: an incremental
install sends this panel into a boot loop at the next reboot ([HARDWARE.md](HARDWARE.md#never-install-incrementally)).
Installing by hand, do the same: `adb install --no-incremental -r wallpanel.apk`.

## Settings from adb

Every setting is an extra for the service (`--ei` for numbers, `--es` for text). The service is
not exported, so this needs `adb root` first (a reboot puts adb back to the normal shell, which gets
*Permission Denial*):

```bash
adb root
adb shell am start-foreground-service -n com.charlie.wallpanel/.PanelService --ei timeout_s 90 --ei motion_pct 15
```

| Key | Default | |
|---|---|---|
| `timeout_s` | 60 | seconds without touch or motion before dimming |
| `bright_awake`, `bright_dim` | 200, 6 | backlight, 0-255 |
| `shield_alpha` | 0 | black layer over the screen while dimmed, 0-230 |
| `motion_enabled`, `motion_pct`, `motion_wake_s` | 1, 12, 15 | camera on, threshold %, seconds on after motion |
| `cell_delta`, `camera_fps` | 14, 4 | per-cell luma change, frames analysed per second |
| `keep_screen_on` | 1 | set Android's screen timeout to the maximum |
| `dim_mode` | `dim` | `dim`, or `off` (backlight off) when nobody is around |
| `adb_minutes` | 120 | network adb switches itself off after this, 15 to 1440 |
| `return_home`, `home_package` | 1, the Companion app | bring the dashboard to the front when dimming |
| `camera_size` | `320x240` | camera stream size (`WxH`) |
| `ble_enabled`, `api_port` | 1, 6053 | Bluetooth proxy |
| `ble_active` | 0 | active connections (GATT) through the proxy |
| `ble_max_connections` | 3 | GATT connections at once, 1 to 7 |
| `rtsp_enabled`, `rtsp_port` | 0, 8554 | the camera as H.264 over RTSP, at `/camera` |
| `rtsp_user`, `rtsp_pass` | `panel`, - | Digest login (a password is generated when enabling, if empty) |
| `rtsp_size`, `rtsp_fps`, `rtsp_kbps` | `1600x1200`, 8, 2000 | the encoder |
| `rtsp_audio` | 0 | the microphone in the stream |
| `auto_bright`, `bright_dark` | 0, 40 | brightness after the light the camera sees, and its lowest |
| `light_lo`, `light_hi` | 40, 65 | the light readings (x10) taken as dark and as full light |
| `update_check`, `update_url` | 1, this repository | ask for new releases every six hours; the `releases/latest` JSON |
| `api_key`, `api_plaintext` | -, 0 | Noise key in base64 (empty = no encryption); with a key, also accept plaintext |
| `mqtt_host`, `mqtt_port`, `mqtt_user`, `mqtt_pass` | -, 1883 | broker |
| `device_name`, `lang` | -, - | name in Home Assistant; `en` or `es` (empty = the panel's language) |
| `id_prefix` | `wallpanel` | first part of the MQTT topics and unique ids |
| `api_name` | the device name, the first time | the ESPHome name; fixed once set, because Home Assistant refuses an ESPHome device whose name changed |

And commands: `--es cmd dim`, `--es cmd wake`, `--es cmd gen_api_key`, `--es say "text"`,
`--es navigate /history`, `--es go_home 1`, `--es cmd adb_on`, `--es cmd adb_off`, `--es cmd adb_pause`,
`--es cmd update_check`, `--es cmd update_install`, `--es cmd reboot`, `--es cmd restart_app`, `--es led ON`, `--es led_rgb 255,0,0`,
`--es led_effect blink`, `--es led_notify '{"color":"green","seconds":5}'`.

## Status

```bash
adb shell dumpsys activity service com.charlie.wallpanel/.PanelService
```

```
version=0.3.0 prefix=wallpanel lang=en
screen=on left=54s touches=3
motion=0% threshold=12% max10s=16 motionOn=false
camera=ok 176x144 [15, 20] luma=30
mqtt=connected to 192.168.1.10
ble=scanning adverts/min=1046 api=streaming to 192.168.1.10
...
```

## How it works

| File | |
|---|---|
| `PanelService` | The foreground service: screen state, overlays, MQTT discovery and commands. |
| `MotionDetector` | Camera2 at the smallest YUV size; a 32×24 grid of mean luma, minus the whole frame's change, gives the % of cells that changed. |
| `Leds` | The `adw` GPIOs and the effect patterns. |
| `Mqtt` | A minimal MQTT 3.1.1 client (QoS 0, retain, last will). |
| `EspApi`, `Proto` | ESPHome native API: plaintext and Noise framing, hello, device info, advertisements. |
| `Noise`, `X25519` | The Noise NNpsk0 handshake and ChaCha20-Poly1305; X25519 in plain Java (Android 11 has none for apps), checked against RFC 7748 and the JDK. |
| `VideoEncoder`, `RtspServer` | Hardware H.264 from the camera, and RTSP/RTP (RFC 6184) with Digest login. |
| `Speaker` | The media player (MediaPlayer, audio focus, announcements) and the panel's TTS. |
| `Health` | Temperature, memory, storage, load, boot time, the app in front. |
| `GattProxy` | Active connections: connect, services, read, write, notify, descriptors, pairing, cache. |
| `BleScanner` | Android's LE scanner, raw advertisements batched every 100 ms. |
| `MainActivity` | Status and settings, in English or Spanish. |
