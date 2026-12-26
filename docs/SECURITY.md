# Security

How the panel ships, and what Wall Panel Companion does about it.

| | As shipped | With the app |
|---|---|---|
| Network adb | TCP 5555, no authorization, `adb root` | off; switched on from Home Assistant when needed, and off again by itself |
| USB adb | the USB-C port, no authorization, `adb root` | the same switch: off with network adb |
| SELinux | permissive | left permissive (see below) |
| ESPHome API (Bluetooth proxy, speaker) | - | Noise encryption with your key |
| RTSP camera, and its sound | - | off by default, each with its own switch; Digest login |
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

## adb over USB

The panel's USB-C port is an adb device too, with the same lack of authorization and the same
`adb root`: anyone who reaches the connector with a cable and anything that speaks adb owns the
panel. On the test panel it was an ESP32-P4 board running [P4OS](https://github.com/charliejgallo/P4OS)
as the USB host, which read the panel's details, its log and its screen, with no prompt on the
panel:

![An ESP32-P4 board connected to the wall panel's USB-C port, reading it over adb](images/usb-adb-from-p4.jpg)

It is the same `adbd` that listens on port 5555 (`sys.usb.config` is `adb`), so **the *Network
adb* switch closes both**: with adb off, the USB port offers nothing either. While it is on, for
the minutes it stays on, both are open. On a wall the port is behind the panel, which is the real
protection; on a panel within reach, keep the switch off.

It is also a way back in: with Android running and adb on, a cable reaches the panel when the
network does not, and `adb reboot recovery` or `adb reboot loader` (Rockchip's Loader mode) are a
command away. It does not help with a panel that does not boot: adb starts too late for that
([HARDWARE.md](HARDWARE.md#never-install-incrementally)).

## SELinux

The firmware runs SELinux permissive. Enforcing would cost the LED strips and switching the
backlight off: the app writes those sysfs files, which an enforcing policy forbids to apps; and it
would only last until the next reboot without changing the boot image. Permissive matters when a
malicious app is installed, so the answer is to keep few apps: the dashboard, this app, and what
you actually use. [TUNING.md](TUNING.md) lists what was stopped or removed.

## The rest

- **Updates and *Restart panel* use the panel's own adb** ([HOME-ASSISTANT.md](HOME-ASSISTANT.md#updates-and-restarts)):
  if it was off, port 5555 is open for about half a minute while they run, to the network too.
  Whoever can press buttons in your Home Assistant, or write to your broker, can start them; what
  gets installed is only what is signed with the installed app's key.
- The microphone is off unless *RTSP sound* is on, and then open only while a client listens.
- The service that takes settings and commands is not exported, so only root (adb) can reach it.
  `StartActivity` is open to other apps, and passes nothing on (until 0.7.4 it handed its extras to
  the service, so any installed app could change the settings or switch network adb on).
- A malformed request on the RTSP or ESPHome port only drops that client (until 0.7.4 it could close
  the app, with no login).
- The ESPHome API is encrypted once a key is set ([BLUETOOTH.md](BLUETOOTH.md)); the key never goes
  over MQTT.
- The RTSP stream uses Digest login; the video itself is not encrypted, as with any RTSP camera
  ([CAMERA.md](CAMERA.md)).
- MQTT is a connection from the panel to your broker; the panel listens on nothing for it.
- The last Android security patch is from October 2021; the dashboard is drawn by the Android
  System WebView, which updates from the Play Store.
