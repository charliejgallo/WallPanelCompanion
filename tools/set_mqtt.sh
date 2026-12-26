#!/bin/zsh
# Gives the panel a new MQTT password (and user or broker, if they changed) and waits until it
# connects. It asks for the password without showing it; it never goes on a command line, so it
# stays out of the shell history and of the process list.
#
#   tools/set_mqtt.sh 192.168.1.50
#
# Needs network adb. Switch it on from Home Assistant BEFORE changing the password in the broker:
# afterwards the panel is off MQTT and the switch does not reach it (then use USB debugging in the
# panel's Developer options, or type the password in the app's settings screen).
set -e
IP=${1:?usage: set_mqtt.sh PANEL_IP}
P=com.charlie.wallpanel
export ANDROID_SERIAL=$IP:5555

connect() {
  for i in {1..10}; do
    adb connect $ANDROID_SERIAL >/dev/null 2>&1 || true
    [[ "$(adb get-state 2>/dev/null)" == device ]] && return 0
    sleep 1
  done
  return 1
}
state() { adb shell dumpsys activity service $P/.PanelService 2>/dev/null </dev/null | tr -d '\r' | sed -n 's/^ *mqtt=//p' }

# An adb server left running for days on a Mac can lose the local network ("No route to host" while
# the port answers): a new one fixes it.
if ! connect && nc -z -w 3 $IP 5555 2>/dev/null; then adb kill-server; fi
if ! connect; then
  echo "No adb at $ANDROID_SERIAL: switch on \"Network adb\" in Home Assistant, or USB debugging on the panel."
  exit 1
fi
adb root >/dev/null 2>&1 </dev/null || true # the service only takes settings from root
sleep 2
connect || { echo "adb did not come back after adb root"; exit 1 }
echo "now: $(state)"

IFS= read -r "HOST?Broker (Enter = keep): "
IFS= read -r "NEWUSER?User (Enter = keep): "
IFS= read -rs "PASS?New password (not shown): "; echo
[[ -n $PASS ]] || { echo "No password, nothing changed."; exit 1 }
IFS= read -rs "AGAIN?Again: "; echo
[[ $PASS == $AGAIN ]] || { echo "They do not match, nothing changed."; exit 1 }

# (qq) quotes for the panel's shell, whatever the password holds; the command goes in by stdin
CMD="am start-foreground-service -n $P/.PanelService --es mqtt_pass ${(qq)PASS}"
[[ -n $HOST ]] && CMD+=" --es mqtt_host ${(qq)HOST}"
[[ -n $NEWUSER ]] && CMD+=" --es mqtt_user ${(qq)NEWUSER}"
OUT=$(print -r -- "$CMD" | adb shell 2>&1) || true
if [[ $OUT == *Error* || $OUT == *Exception* ]]; then
  echo "The panel did not take it: ${OUT//$PASS/***}"
  exit 1
fi

for i in {1..15}; do
  sleep 2
  S=$(state)
  [[ $S == connected* ]] && { echo "ok: $S"; exit 0 }
  [[ $S == *rejected* && $i -gt 3 ]] && break
done
echo "saved, but not connected: ${S:-no answer from the app}"
[[ $S == *rejected* ]] && echo "The broker refuses this user or password. If you have not changed it there yet, change it now: the panel keeps trying."
exit 1
