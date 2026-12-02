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

Wall Panel Companion reports *Free storage* to Home Assistant: alert below 20 % (a recipe is in
[HOME-ASSISTANT.md](HOME-ASSISTANT.md)), before the panel slows down again.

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

Better still, uninstall what a wall panel does not need: fewer apps is also what makes a
permissive SELinux tolerable ([SECURITY.md](SECURITY.md)). The test panel kept only the Companion
app, Wall Panel Companion and Google's (Play Store, Play services, the package verifier); Spotify,
YouTube, VLC, an SSH client, a VPN, the router's app and the vendor's LED app (Xblight, which
Wall Panel Companion replaces) went, 1.3 GB with their data:

```bash
for p in com.spotify.music com.google.android.youtube org.videolan.vlc; do adb shell pm uninstall $p; done
```

## Animations

```bash
adb shell 'settings put global window_animation_scale 0; settings put global transition_animation_scale 0; settings put global animator_duration_scale 0'
```

## Screen

With the screen off, a touch does not wake this panel, so it should never turn off: Wall Panel
Companion sets Android's screen timeout to the maximum and dims or switches off the backlight
instead ([SCREEN.md](SCREEN.md)). If you do not use the app, turn on *Keep screen on* in the
Companion app's settings.

## Home Assistant as the home app

The Companion app can be the launcher, but with two home apps installed (it and the stock
Launcher3) Android keeps no default: when the Companion app closes, the Home button lands on
Launcher3, and an app that asks for "home" gets the *choose a home app* dialog. Make it the
preferred one:

```bash
adb shell pm set-home-activity io.homeassistant.companion.android/.launch.LauncherAlias
```

Wall Panel Companion also brings the dashboard back every time the screen dims (*Back to
dashboard when dimming*), so a panel left on another app, or whose Companion app closed, is on the
dashboard again a minute later.

## Compile the dashboard ahead of time

Android compiles apps only partly (`speed-profile`) and interprets the rest. Compiling the
Companion app and the WebView fully takes a couple of minutes and makes the app start and scroll
a little faster (on the test panel: cold start 2.7-2.9 s, median frame 12 ms):

```bash
for p in io.homeassistant.companion.android com.google.android.webview; do
  adb shell cmd package compile -m speed -f $p
done
```

An update from the Play Store goes back to `speed-profile`; run it again after updates.

## The camera's hidden cost

The camera HAL scales every frame with Rockchip's RGA, and at some sizes the RGA fails and logs it
(`rga_mm: ... map dma_buf error`), once per frame, about 300 log lines a second between logcat and
the kernel console, while the HAL falls back to the CPU. At 320×240 and 640×480 it does not fail.
And the sensor streams 15-20 frames a second whatever the app reads. Wall Panel Companion asks for
320×240 and requests single frames, four a second, instead of a stream: the camera went from a
third of a core to under a tenth. Any app that keeps this camera open pays this.

## The dashboard itself

What is left is Home Assistant's frontend, in the WebView. Measured through the WebView's
DevTools (the firmware is a debug build, so the Companion app's WebView can be inspected with
`adb forward tcp:9222 localabstract:webview_devtools_remote_<pid>`), a dashboard showing nothing
that changed still ran JavaScript a third of the time:

- The automatic **Home dashboard's summary cards** (lights, climate, security...) recompute over
  every entity in the house on every state change. A dashboard of your own for the panel, with the
  cards it needs, avoids it.
- **A noisy entity** is paid by every open frontend: an automation whose state changed three times
  a second was the most frequent update on the test system.

## Not worth it

- **A newer Android.** There are no builds for this board beyond the vendor's.
- **The CPU's 1.8 GHz.** The device tree stops at 1.416 GHz; raising it means editing the dtb, and
  on PoE the panel's thermal and power budget is the likely reason for the cap.
