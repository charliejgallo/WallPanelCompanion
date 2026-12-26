#!/bin/zsh
# Installs (or updates) Wall Panel Companion on a panel over network adb, grants what it needs
# and starts it.
#
#   tools/install.sh 192.168.1.50                          # latest build in dist/
#   tools/install.sh 192.168.1.50 dist/wallpanel-0.3.0.apk
#   MQTT_HOST=192.168.1.10 MQTT_USER=panel MQTT_PASSWORD=... tools/install.sh 192.168.1.50
set -e
IP=${1:?usage: install.sh PANEL_IP [APK]}
APK=${2:-$(ls -t "$(dirname "$0")"/../dist/wallpanel-*.apk | head -1)}
P=com.charlie.wallpanel
export ANDROID_SERIAL=$IP:5555
adb connect $ANDROID_SERIAL >/dev/null
# Never incremental: this panel's kernel panics remounting incfs at boot (docs/HARDWARE.md).
adb install --no-incremental -r "$APK"
adb shell "appops set $P SYSTEM_ALERT_WINDOW allow; appops set $P WRITE_SETTINGS allow; appops set $P GET_USAGE_STATS allow
for p in CAMERA RECORD_AUDIO ACCESS_FINE_LOCATION ACCESS_BACKGROUND_LOCATION WRITE_SECURE_SETTINGS; do pm grant $P android.permission.\$p; done
dumpsys deviceidle whitelist +$P >/dev/null
am start -n $P/.StartActivity >/dev/null"
if [[ -n ${MQTT_HOST:-} ]]; then
  # The service is not exported: only root (adb root works on these panels) can pass it settings.
  adb root >/dev/null; sleep 3; adb connect $ANDROID_SERIAL >/dev/null; sleep 1
  adb shell am start-foreground-service -n $P/.PanelService --es mqtt_host "$MQTT_HOST" \
    --es mqtt_user "'${MQTT_USER:-}'" --es mqtt_pass "'${MQTT_PASSWORD:-}'" >/dev/null
fi
sleep 4
adb shell dumpsys activity service $P/.PanelService | grep -vE '^ *(SERVICE|Client|$)'
