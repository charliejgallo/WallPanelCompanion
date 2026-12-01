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

## Partitions

`uboot trust misc dtbo vbmeta boot recovery backup cache metadata baseparameter security super
userdata`, plus the GPT and Rockchip's idbloader in the first 4 MiB. `super` (3.1 GB) holds
system, vendor and product as dynamic partitions. userdata uses file-based encryption with
metadata encryption.

## Security, as shipped

- **adb listens on TCP 5555 with no authorization** (`ro.adb.secure` unset), and `adb root` works.
  Anyone on the network can take the panel over. Turn adb off when you are done
  (`settings put global adb_enabled 0`, back on from Developer options) or keep the panel on a
  network you trust.
- **SELinux is permissive** on the whole system.
- The last Android security patch is from October 2021. The dashboard itself is drawn by the
  Android System WebView, which updates from the Play Store and was current.
