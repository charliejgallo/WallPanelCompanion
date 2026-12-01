#!/bin/zsh
# Raw backup of the panel's eMMC, everything except userdata, partition by partition.
# Every part is hashed on the panel and on this computer, and retried if they differ or if the
# transfer stalls (adb over TCP on this firmware hangs on long streams).
#
#   tools/backup_firmware.sh 192.168.1.50 ~/Backups/wall-panel
#
# Needs adb root (the stock firmware is a userdebug build: `adb root` works).
set -u
IP=${1:?usage: backup_firmware.sh PANEL_IP OUTPUT_DIR}
OUT=${2:?usage: backup_firmware.sh PANEL_IP OUTPUT_DIR}
export ANDROID_SERIAL=$IP:5555
adb connect $ANDROID_SERIAL >/dev/null
adb root >/dev/null; sleep 3; adb connect $ANDROID_SERIAL >/dev/null
mkdir -p $OUT/firmware && cd $OUT
: > firmware/SHA256SUMS

adb shell getprop > getprop.txt
adb shell 'for p in /sys/block/mmcblk*/mmcblk*p*; do echo "$(basename $p) start=$(cat $p/start) size=$(cat $p/size) $(grep PARTNAME $p/uevent)"; done' > partitions.txt
adb shell 'pm list packages -f -U --show-versioncode' > packages.txt
DISK=$(adb shell 'basename $(readlink -f /dev/block/by-name/userdata) | sed "s/p[0-9]*$//"' | tr -d '\r')
echo "disk: $DISK"

dump() {  # name device skipMiB countMiB
  local name=$1 dev=$2 skip=$3 count=$4 out=firmware/$1.img devsum hostsum try pid last now
  devsum=$(adb shell "dd if=$dev bs=1048576 skip=$skip count=$count 2>/dev/null | sha256sum" | awk '{print $1}')
  for try in 1 2 3; do
    adb exec-out "dd if=$dev bs=1048576 skip=$skip count=$count 2>/dev/null" > $out &
    pid=$! last=-1
    while kill -0 $pid 2>/dev/null; do
      sleep 15; now=$(stat -f %z $out 2>/dev/null || stat -c %s $out)
      if [[ $now == $last ]]; then kill $pid; echo "  $name: stalled, retrying"; break; fi
      last=$now
    done
    wait $pid 2>/dev/null
    hostsum=$(shasum -a 256 $out | awk '{print $1}')
    if [[ $hostsum == $devsum ]]; then
      echo "$hostsum  $name.img" >> firmware/SHA256SUMS
      echo "OK  $name"; return 0
    fi
    echo "  $name: hash mismatch (try $try)"
  done
  echo "FAILED $name"; return 1
}

size_mib() { echo $(( ($(adb shell "cat /sys/class/block/\$(basename \$(readlink /dev/block/by-name/$1))/size" | tr -d '\r') + 2047) / 2048 )); }

dump 00_gpt_and_idbloader /dev/block/$DISK 0 4   # sectors 0..8191: GPT + Rockchip idbloader
adb exec-out "dd if=/dev/block/${DISK}boot0 bs=512k 2>/dev/null" > firmware/${DISK}boot0.img
adb exec-out "dd if=/dev/block/${DISK}boot1 bs=512k 2>/dev/null" > firmware/${DISK}boot1.img
for p in $(adb shell 'ls /dev/block/by-name/' | tr -d '\r' | grep -vE "^(userdata|super|$DISK.*)$"); do
  dump $p /dev/block/by-name/$p 0 $(size_mib $p)
done
SUPER=$(size_mib super)
for ((i=0; i<SUPER; i+=256)); do   # super (system, vendor, product) in 256 MiB parts
  dump super_$(printf %04d $i) /dev/block/by-name/super $i $(( SUPER-i < 256 ? SUPER-i : 256 ))
done
echo "done: $OUT"
