# Changelog

## 0.3.0 — 2026-12-01

- **Bluetooth proxy for Home Assistant**: an ESPHome native API server (plaintext, port 6053,
  announced over mDNS) that streams raw BLE advertisements, like an ESP32 `bluetooth_proxy` in
  passive mode. New entities: *Bluetooth proxy* switch, *BLE advertisements* per minute.
- Renamed Wall Panel Companion (`com.charlie.wallpanel`); code and documentation in English;
  entity names and the settings screen in English or Spanish after the panel's language.
- LED effects have ids (`blink`, `heartbeat`...) and accept their names in either language.
- Panels set up with 0.2 keep their Home Assistant entities (`id_prefix=atenuador`).

## 0.2.0 — 2026-12-01

- The side LED strips as an RGB light with effects, and timed notifications (`led_notify`).

## 0.1.0 — 2026-11-30

- Dims the screen after a while without touch or motion; a touch wakes it without pressing the
  dashboard; the front camera wakes it for someone close by. MQTT discovery for Home Assistant.
