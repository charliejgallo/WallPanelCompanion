#!/bin/zsh
# File-level backup of /data (decrypted, as root), streamed over a plain TCP socket with the
# panel's toybox nc: adb's own stream hangs after a few hundred MB on this firmware.
# Orphaned TrichromeLibrary copies (see docs/TUNING.md) are left out: they can be ~20 GB.
#
#   tools/backup_data.sh 192.168.1.50 ~/Backups/wall-panel
set -u
IP=${1:?usage: backup_data.sh PANEL_IP OUTPUT_DIR}
OUT=${2:?usage: backup_data.sh PANEL_IP OUTPUT_DIR}
PORT=9999
export ANDROID_SERIAL=$IP:5555
adb connect $ANDROID_SERIAL >/dev/null
adb root >/dev/null; sleep 3; adb connect $ANDROID_SERIAL >/dev/null
mkdir -p $OUT

adb shell 'ls -lZRn /data 2>/dev/null' | zstd -q -f -o $OUT/data_selinux_listing.txt.zst
adb shell "cd / && for d in data/app/~~*; do ls \$d | grep -q '^com.google.android.trichromelibrary_' && echo \$d; done > /data/local/tmp/exclude.txt
cat > /data/local/tmp/send_data.sh <<EOF
cd / && tar -c --numeric-owner -X /data/local/tmp/exclude.txt -f - data 2>/data/local/tmp/tar_err.txt
EOF
chmod 755 /data/local/tmp/send_data.sh
setsid nohup nc -l -p $PORT /data/local/tmp/send_data.sh </dev/null >/dev/null 2>&1 &"
sleep 2
nc $IP $PORT </dev/null | zstd -T0 -6 -q -f -o $OUT/data.tar.zst
echo "entries in archive: $(zstd -dc $OUT/data.tar.zst | tar -t 2>/dev/null | wc -l)"
echo "entries on panel:   $(adb shell 'find /data -xdev 2>/dev/null | grep -vF -f /data/local/tmp/exclude.txt | wc -l')"
adb shell 'rm -f /data/local/tmp/send_data.sh /data/local/tmp/exclude.txt /data/local/tmp/tar_err.txt'
