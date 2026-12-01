# The LED strips

The strips on the sides of the panel are a light in Home Assistant, *LED strips*: on/off, a
colour and an effect. They are three GPIOs with no PWM behind them ([HARDWARE.md](HARDWARE.md)), so
there are **eight colours** (red, green, blue, yellow, cyan, magenta, white, off) and no
brightness: a colour you pick is rounded to the nearest of them (a channel lights when it reaches
half of the brightest one). Effects are timing patterns:

| Effect | |
|---|---|
| Solid | |
| Blink | half a second on, half off |
| Fast blink | 150 ms |
| Heartbeat | two short beats a second |
| Rainbow | the six colours in turn (ignores the colour) |
| Slow blink | a second on, a second off |
| Red and blue | alternating (ignores the colour) |

## Notifications

A notification shows a pattern for a while and then puts the strips back as they were, whatever
the light was doing:

```yaml
action: mqtt.publish
data:
  topic: wallpanel/<android id>/led_notify/set
  payload: '{"color": "blue", "effect": "heartbeat", "seconds": 20}'
```

`color` is a name (in English or Spanish), `#rrggbb` or `r,g,b`; `effect` an effect's id
(`solid`, `blink`, `fast_blink`, `heartbeat`, `rainbow`, `slow_blink`, `red_blue`) or its name.
The payload `off` ends a notification early. The `<android id>` is in the device's MQTT info in
Home Assistant.

From adb: `--es led_notify '{"color":"green","seconds":5}'`, `--es led ON`, `--es led_rgb 255,0,0`,
`--es led_effect blink` (see [BUILDING.md](BUILDING.md)).
