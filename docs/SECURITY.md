# Security

How the panel ships, and what Wall Panel Companion does about it.

| | As shipped | With the app |
|---|---|---|
| Network adb | TCP 5555, no authorization, `adb root` | off; switched on from Home Assistant when needed, and off again by itself |
| SELinux | permissive | left permissive (see below) |
| ESPHome API (Bluetooth proxy, speaker) | - | Noise encryption with your key |
| RTSP camera | - | off by default; Digest login |
| MQTT | - | outgoing only, to your broker |

## Network adb

adb on this firmware listens on TCP 5555 with no authorization (`ro.adb.secure` unset) and
`adb root` works: anyone on the network can take the panel over. Turning it off for good would also
close it to you; leaving it on leaves it open to everyone. So the app keeps it **off, and opens it
when you ask**:

- **Network adb**, a switch in Home Assistant, turns adb on or off. Home Assistant already asks
  who you are, so that is where the door is.
- It switches itself off after **Network adb off after** minutes (120 by default, 15 to 1440),
  whoever switched it on: Home Assistant, or *USB debugging* in Developer options on the panel.
  Switching it on again starts the count again. A full backup ([BACKUP.md](BACKUP.md)) takes about
  45 minutes.
- If the app ever cannot switch it on, Developer options on the panel still can.

It needs `WRITE_SECURE_SETTINGS`, a development permission `tools/install.sh` grants over adb; it
changes `adb_enabled`, nothing in the system partition. Turning adb off stops adbd altogether: on
the test panel port 5555 closed within six seconds, and opened again when switched back on.

```bash
adb shell am start-foreground-service -n com.charlie.wallpanel/.PanelService --es cmd adb_pause  # off for a minute, then on: a safe test
adb shell am start-foreground-service -n com.charlie.wallpanel/.PanelService --es cmd adb_off
```

Stronger still would be adb with key authorization (only your computer's key accepted), but that
means changing a read-only property in the system partition. The panel's bootloader is unlocked and
a backup exists, so it can be done; it is not done here.

## SELinux

The firmware runs SELinux permissive. Enforcing would cost the LED strips and switching the
backlight off: the app writes those sysfs files, which an enforcing policy forbids to apps; and it
would only last until the next reboot without changing the boot image. Permissive matters when a
malicious app is installed, so the answer is to keep few apps: the dashboard, this app, and what
you actually use. [TUNING.md](TUNING.md) lists what was stopped or removed.

## The rest

- The ESPHome API is encrypted once a key is set ([BLUETOOTH.md](BLUETOOTH.md)); the key never goes
  over MQTT.
- The RTSP stream uses Digest login; the video itself is not encrypted, as with any RTSP camera
  ([CAMERA.md](CAMERA.md)).
- MQTT is a connection from the panel to your broker; the panel listens on nothing for it.
- The last Android security patch is from October 2021; the dashboard is drawn by the Android
  System WebView, which updates from the Play Store.
