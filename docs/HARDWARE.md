# The hardware

What one of these panels turned out to be, read from the panel itself over adb.

| | |
|---|---|
| SoC | Rockchip RK3566, 4× Cortex-A55; the firmware caps it at 1.416 GHz (the chip does 1.8) |
| RAM | 4 GB, plus 2 GB of zram |
| Storage | 29 GB eMMC (`mmcblk2`), userdata 25 GB |
| Screen | 1280×800, 160 dpi, Goodix GT9xx touch |
| Network | 100 Mbit Ethernet with PoE; Broadcom Wi-Fi/Bluetooth over SDIO (`bcmdhd`), Wi-Fi off |
| Camera | front, GalaxyCore GC2145 (2 MP); the app uses it at 176×144 |
| Sensors | accelerometer (two drivers: BMA2xx and MiraMEMS DA223) |
| RTC | HYM8563 |
| Firmware | Android 11, `userdebug` build, bootloader unlocked (verified boot "orange"), SELinux **permissive** |

## What the firmware pretends to have

- **Light and proximity sensors.** Android lists both, and the firmware's auto-brightness is on,
  but the EM3071X they would be fails at boot (`ps_em3071x: fail to read devid`,
  `ls_em3071x: fail to init sensor`). Auto-brightness does nothing and nothing ever comes close.
  That is why the app watches the camera instead.
- **A presence sensor.** The vendor driver exports `adw_human` (gpio-42, input) next to the LED
  pins. On this panel it stays high whatever happens in front of it, with no interrupt: there is no
  module behind it.

Check yours with `adb shell dmesg | grep -iE "em3071|adw"`.

## The LED strips

Three GPIOs behind a vendor driver, written through sysfs:

```
/sys/devices/virtual/adw/adwdev/adwgreen   -> gpio-120, the RED channel
/sys/devices/virtual/adw/adwdev/adwred     -> gpio-121, the GREEN channel
/sys/devices/virtual/adw/adwdev/adwblue    -> gpio-123, blue
```

Write `o` to light a channel and `c` to turn it off. **The red and green file names are swapped**
(the bundled "Xblight" app swaps them back). There is no PWM behind them, so there are eight
colours (each channel on or off) and no brightness; the app's effects are timing patterns. The
files are mode 777, and with SELinux permissive any app can write them.

The driver also has `adw_1B0` and `adw_1B1` (gpio-40/41, outputs, low): unknown, left alone.

## Never install incrementally

Android 11 can install an app *incrementally*: the APK is mounted from Incremental FS (`incfs`)
under `/data/incremental/` and streamed in as it is used. `adb install` does it on its own when a
v4 signature (`app.apk.idsig`, which `apksigner` writes by default) sits next to the APK. The app
installs and runs normally, but at the next boot this panel's kernel panics remounting it
(`incfs_kill_sb`, a NULL pointer, 12 seconds in) and the panel loops on the boot logo forever:

```
incfs: Error accessing: /data/incremental/MT_data_app_vmdl128/backing_store.
Unable to handle kernel NULL pointer dereference at virtual address 0000000000000010
pc : incfs_kill_sb+0x14/0x40
Kernel panic - not syncing: Fatal exception
```

Install with `adb install --no-incremental` (`tools/install.sh` does), and reboot once after
installing anything over adb. The panic is kept in
`/sys/fs/pstore/dmesg-ramoops-0` across the reboot.

A panel already caught in the loop has nothing reachable over the network, and Recovery's menu
wants volume keys the panel does not have. What worked: Rockchip's **Loader mode** over the USB-C
port (reached with the *restart* pinhole held at power-on; the Mac only saw the panel through a
USB-A to USB-C cable) and [`rkdeveloptool`](https://github.com/rockchip-linux/rkdeveloptool),
to write a wipe request into the `misc` partition (an AOSP `bootloader_message` at offset 0:
`boot-recovery`, then `recovery\n--wipe_data\n` at byte 64) and reboot with `rkdeveloptool rd`.
Recovery wipes userdata on its own and the panel boots clean, with adb open again.

## Partitions

`uboot trust misc dtbo vbmeta boot recovery backup cache metadata baseparameter security super
userdata`, plus the GPT and Rockchip's idbloader in the first 4 MiB. `super` (3.1 GB) holds
system, vendor and product as dynamic partitions. userdata uses file-based encryption with
metadata encryption.

## Security, as shipped

- **adb listens on TCP 5555 with no authorization** (`ro.adb.secure` unset), and `adb root` works.
  Anyone on the network can take the panel over; the USB-C port is the same adb, for anyone with a
  cable. Wall Panel Companion keeps it off and switches it
  on from Home Assistant when needed ([SECURITY.md](SECURITY.md)).
- **SELinux is permissive** on the whole system.
- The last Android security patch is from October 2021. The dashboard itself is drawn by the
  Android System WebView, which updates from the Play Store and was current.
