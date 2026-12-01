# Backing the panel up

Before changing anything, take a full copy. The panel ships with network adb open and a
`userdebug` build, so `adb root` works and the eMMC can be read block by block.

```bash
adb connect 192.168.1.50:5555
tools/backup_firmware.sh 192.168.1.50 ~/Backups/wall-panel
tools/backup_data.sh 192.168.1.50 ~/Backups/wall-panel
```

## What is copied

**`backup_firmware.sh`: every partition except userdata, raw.** The GPT and the Rockchip
idbloader (the first 4 MiB of the disk), the eMMC's two hardware boot partitions, `uboot`,
`trust`, `boot`, `recovery`, `dtbo`, `vbmeta`, `misc`, `metadata`, and `super` in 256 MiB parts.
About 4.4 GB. With this a panel that no longer boots can be brought back.

Each part is hashed with SHA-256 on the panel and again on the computer, and copied again when
they differ; the hashes end up in `firmware/SHA256SUMS`. Long transfers matter here: **adb over
TCP on this firmware hangs** after a few hundred megabytes of `adb exec-out`, so the parts are
small, and a part whose file stops growing for 15 seconds is restarted.

**`backup_data.sh`: `/data` file by file.** userdata is encrypted with a key tied to the device,
so a raw image of it is only good for this same panel, and takes 25 GB. The script reads it as
root instead, decrypted, and archives it with tar (owners as numbers) compressed with zstd. It
leaves out the orphaned Chrome libraries described in [TUNING.md](TUNING.md), which can be most
of the 25 GB. Tar does not keep SELinux labels, so the script also saves `ls -lZRn /data` beside
it. The stream goes over a plain TCP socket: the panel's toybox `nc` runs tar when the computer
connects, which avoids adb's stall altogether.

The script prints the number of entries in the archive and on the panel; they should match
(sockets in `/data` are reported by tar as "unknown file type" and are not needed).

## Restoring

**The firmware**, from a panel that still runs adb (as root, or from recovery):

```bash
cd firmware && shasum -a 256 -c SHA256SUMS
cat super_*.img > super.img
for p in uboot trust misc dtbo vbmeta boot recovery backup cache metadata baseparameter security super; do
  adb push $p.img /data/local/tmp/ &&
  adb shell "dd if=/data/local/tmp/$p.img of=/dev/block/by-name/$p bs=1M && rm /data/local/tmp/$p.img"
done
```

`super` is 3 GB; with a full userdata, push it in parts or through `nc` as the data backup does.

A panel that does not even reach recovery goes into Rockchip's Maskrom/Loader mode and is written
with `rkdeveloptool` (or RKDevTool on Windows): `00_gpt_and_idbloader.img` at sector 0 and each
partition at the start sector listed in `partitions.txt`.

**Files from `/data`**, for example the Home Assistant app's settings:

```bash
zstd -dc data.tar.zst | tar -x data/data/io.homeassistant.companion.android
adb push data/data/io.homeassistant.companion.android /data/data/
adb shell 'A=/data/data/io.homeassistant.companion.android; chown -R $(stat -c %u:%g $A) $A; restorecon -R $A'
```

Stop the app first (`am force-stop`), and restore its files as the app's own user, as above.
