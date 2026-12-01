# The camera for Frigate (RTSP)

With **RTSP camera** on (a switch in Home Assistant, or `rtsp_enabled`), the panel serves its front
camera as H.264 over RTSP, for Frigate or any NVR:

```
rtsp://panel:<password>@<panel IP>:8554/camera
```

The password is generated when RTSP is first switched on (`rtsp_pass` sets your own); it is in the
app's settings screen and in `adb shell dumpsys activity service com.charlie.wallpanel/.PanelService`.
Authentication is Digest, so the password does not travel in the clear; the video itself is not
encrypted, as with any RTSP camera. Try it first in VLC or `ffplay -rtsp_transport tcp <url>`.

## In Frigate

Through Frigate's go2rtc, so Frigate and Home Assistant share one connection to the panel:

```yaml
go2rtc:
  streams:
    wall_panel: rtsp://panel:<password>@<panel IP>:8554/camera

cameras:
  wall_panel:
    ffmpeg:
      inputs:
        - path: rtsp://127.0.0.1:8554/wall_panel
          input_args: preset-rtsp-restream
          roles: [detect, record]
    detect:
      width: 1600
      height: 1200
      fps: 5
```

## How it works

The camera draws straight into the SoC's hardware H.264 encoder (MediaCodec,
`OMX.rk.video_encoder.avc`), next to the small stream the presence detection reads, which keeps
working ([SCREEN.md](SCREEN.md)). The encoder runs only while a client is watching and stops ten
seconds after the last one leaves; then the camera goes back to single frames.

The server is a small RTSP implementation: OPTIONS, DESCRIBE (an SDP with the SPS and PPS),
SETUP, PLAY, GET_PARAMETER and TEARDOWN, with RTP over the RTSP connection (interleaved TCP; a
client asking for UDP is told to use TCP, and ffmpeg, go2rtc and VLC then do). H.264 goes in RTP as
RFC 6184 says: single NAL units, or FU-A fragments for the large ones, with the SPS and PPS ahead
of every keyframe. A client that falls behind skips to the next keyframe instead of slowing the
others.

## Measured

On the test panel (GC2145 sensor), with ffmpeg:

| `rtsp_size` | Frames | CPU (camera + codec + app) | |
|---|---|---|---|
| **1600x1200** (default) | ~8 fps | 32 % of a core | the sensor's whole field of view |
| 1280x720 | ~8 fps | 34 % | cropped to 16:9 |
| 640x480 | ~16 fps | 47 % | the sensor's binned mode |

Above 640x480 the sensor runs at its full-resolution rate, about 8 fps: plenty for Frigate, which
detects at 5. Sixty seconds at 1600x1200 and 2 Mbit/s: 491 frames, none dropped; and a long
session in VLC, none dropped either. The camera HAL scales through Rockchip's RGA, which fails at
these sizes and falls back to the CPU: that is most of the CPU above. `rtsp_kbps` (2000) and
`rtsp_fps` (8) tune the encoder.
