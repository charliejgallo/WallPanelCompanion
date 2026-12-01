#!/bin/zsh
# Uninstalls orphaned copies of com.google.android.trichromelibrary (Chrome's shared library).
# On these Android 11 panels every Chrome/WebView update left its old copy behind; one panel had
# 61 of them, ~20 GB, and its storage at 94 %. Copies still used by an app are refused by
# Android, so this is safe to run.
#
#   tools/remove_trichrome.sh 192.168.1.50
IP=${1:?usage: remove_trichrome.sh PANEL_IP}
export ANDROID_SERIAL=$IP:5555
adb connect $ANDROID_SERIAL >/dev/null
adb shell 'df -h /data | tail -1'
adb shell 'n=0; for v in $(dumpsys package libraries | grep -o "trichromelibrary version=[0-9]*" | cut -d= -f2 | sort -u); do
  r=$(pm uninstall com.google.android.trichromelibrary_$v); [ "$r" = Success ] && n=$((n+1)) || echo "$v: $r"; done; echo "removed: $n"'
adb shell 'df -h /data | tail -1'
