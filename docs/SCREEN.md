# The screen

The panel's screen should be bright when someone is using it or walking up to it, dark the rest
of the time, and always on the dashboard. Wall Panel Companion does that beside the Companion app,
without root.

## Dim or off

After *Time to dim* (60 s by default) without a touch or anyone in front of the camera, the panel
does what *With nobody around* says:

- **Dim**: the backlight goes down to *Dimmed brightness*. Android's lowest brightness on this
  panel is 3.5 % (10 of 255 at the driver), so a dimmed panel still glows.
- **Turn the screen off**: the backlight goes off (`/sys/class/backlight/backlight/bl_power`, which
  this firmware leaves writable) while Android stays awake. The dashboard keeps running, the camera
  keeps watching, and a touch still wakes it. Putting Android itself to sleep would not do: on this
  panel a touch does not wake a sleeping screen.

An LCD does not burn in like an OLED, but a static picture day and night can leave faint image
retention, and the LED backlight is what wears; with the backlight off most of the day both go
away, and the panel draws less from the PoE switch. Where the backlight cannot be switched, the
panel falls back to its lowest brightness under an opaque black layer.

Android's own screen timeout is set to the maximum (`keep_screen_on`), for the same reason: a
screen Android turned off would not wake on a touch.

## Automatic brightness

With **Automatic brightness** on (off by default), the awake brightness follows the light in the
room: *Brightness in the dark* (40) at one end, the brightness of the *Screen* light at the other.
The panel has no light sensor, so the light is how bright the camera's picture is. It moves in small
steps and leaves small changes alone; waking up, the screen goes straight to the right brightness.

**Ambient light** shows the reading, 0 to 100 %. The camera adjusts its own exposure and does not
say how much, so this tells a dark room from a lit one, not a lit one from a sunny one. If 0 and
100 % do not match your room, look at `light=` in the status and set `light_lo` and `light_hi`, ten
times those readings (40 and 65 by default). Without the camera (*Camera detection* off), the
brightness is the *Screen* light's.

## Waking it up

- **A touch anywhere.** A 1×1 overlay with `FLAG_WATCH_OUTSIDE_TOUCH` is told about every touch on
  any app without taking it. While the panel is dark, a transparent full-screen *shield* takes the
  first touch, so waking the panel never presses whatever button of the dashboard was under the
  finger. The next touch works as usual.
- **Someone in front of it.** The front camera looks at a 320×240 picture four times a second. It
  splits it into a 32×24 grid, subtracts the change of the whole picture (so the panel's own light
  or a lamp turning on does not count), and measures the share of cells that changed. Someone right
  in front of the panel fills much of the picture; someone across the room, little. Above *Motion
  threshold* the panel wakes for *On after motion* seconds (15), shorter than a touch.
- **Home Assistant**: the *Screen* light, *Open view*, *Back to dashboard*.

The camera takes single frames instead of a stream: on this panel's HAL that took the camera from a
third of a core to under a tenth (see [TUNING.md](TUNING.md)).

## Tuning the presence

Watch **Motion level** while walking past the panel: right in front of it, at a couple of metres,
across the room. Set **Motion threshold** between what you want and what you do not. On the test
panel someone at arm's length gave 70 %, someone passing by 16 %, an empty room 0.

In the dark the camera sees nothing (**Motion level** stays at 0, and `luma` in the status is near
0): then only a touch wakes the panel. There is no light or proximity sensor to help: the firmware
lists them, but the board has none ([HARDWARE.md](HARDWARE.md)).

## Always on the dashboard

- **Back to dashboard when dimming** brings the dashboard app to the front each time the panel
  dims. It uses the HOME intent aimed at the Companion app: without the package Android may show
  its *choose a home app* dialog, and when the dashboard is already in front nothing is redrawn.
- **The watchdog** checks every 30 s: if the panel is dark, or nobody touched it for two minutes,
  and another app is in front (the Companion app closed or crashed, someone left Settings open), the
  dashboard comes back. It reads the app in front from Android's usage events (`tools/install.sh`
  grants the permission).
- If Android refuses the camera to the service (Android 11 does, to a foreground service restarted
  from the background), the app starts itself again from the foreground, at most every two minutes.
- If the camera stops sending pictures without an error, the app opens it again after 30 s; if the
  camera service does not even answer, after three minutes the app restarts itself. *Camera
  problem* is on meanwhile.

Make the Companion app the preferred home app too ([TUNING.md](TUNING.md)), so the Home button and
a restart land on it.

## Opening a view

*Open view* takes a dashboard path and opens it with the Companion app's deep link
(`homeassistant://navigate/<path>`), waking the screen; *Back to dashboard* opens the default
dashboard the same way. The Companion app reloads the page, so it takes ten seconds or so.

```yaml
- action: text.set_value
  target: { entity_id: text.wall_panel_open_view }
  data: { value: /lovelace/door }
```
