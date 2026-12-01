# Making the panel fast

The goal is one thing done well: the Home Assistant Companion app, in front, as the launcher.
Everything below was done over adb.

## Storage: 20 GB of orphaned Chrome libraries

The panel that started this had its 24 GB of userdata 94 % full, with nothing on it but a
dashboard. `/data/app` held **61 copies of `com.google.android.trichromelibrary`**, Chrome's
shared library, about 390 MB each: every Chrome or WebView update had installed a new one and
Android 11 never removed the old. By then Chrome and the WebView had moved to builds that do not
use it at all (`dumpsys package` lists no app using a static library), so every copy was dead.

A nearly full disk slows Android down: apps cannot be compiled ahead of time and the WebView's
caches have no room. Uninstall them through the package manager, not by deleting folders:

```bash
tools/remove_trichrome.sh 192.168.1.50
```

It went from 94 % to 17 %. Android refuses to uninstall a copy that something still uses.

Disabling Chrome (Home Assistant draws with the WebView, which is a separate package) keeps its
updates from piling up again:

```bash
adb shell pm disable-user --user 0 com.android.chrome
```

The app's Home Assistant entities include nothing about storage, but the Companion app has an
*Internal storage* sensor: enable it and alert below 20 %.

## Background apps

Spotify, YouTube and VLC were running in the background, and with Google Play services took about
900 MB of the 4 GB. Stop them and take away their right to run in the background (they still work
when opened by hand):

```bash
for p in com.spotify.music com.google.android.youtube org.videolan.vlc; do
  adb shell am force-stop $p
  adb shell cmd appops set $p RUN_ANY_IN_BACKGROUND ignore
done
```

Leave Google Play services: the Companion app's push notifications go through it.

## Animations

```bash
adb shell 'settings put global window_animation_scale 0; settings put global transition_animation_scale 0; settings put global animator_duration_scale 0'
```

## Screen

With the screen off, a touch does not wake this panel, so it should never turn off: Wall Panel
Companion sets Android's screen timeout to the maximum and dims the backlight instead. If you do
not use the app, turn on *Keep screen on* in the Companion app's settings.

## Not worth it

- **A newer Android.** There are no builds for this board beyond the vendor's.
- **The CPU's 1.8 GHz.** The device tree stops at 1.416 GHz; raising it means editing the dtb, and
  on PoE the panel's thermal and power budget is the likely reason for the cap.
