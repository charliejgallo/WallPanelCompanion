# GATT test server

An ESP-IDF (5.5) firmware for any ESP32 with Bluetooth LE that exercises everything the panel's
active proxy carries: read, write with and without response, notify, indicate, and a
characteristic that can only be read over an encrypted (paired) link. It advertises as
`WallPanel-GATT-Test` and logs every access on the serial console.

```bash
. ~/esp/esp-idf/export.sh
idf.py set-target esp32        # or esp32c3, esp32c6, esp32s3...
idf.py -p /dev/cu.usbserial-XXXX flash monitor
```

Then, with `ble_active` on in the panel:

```bash
python3 -m venv .venv && .venv/bin/pip install aioesphomeapi
.venv/bin/python test/proxy_test.py PANEL_IP            # add --key ... if the API is encrypted
```

| Characteristic | UUID | |
|---|---|---|
| info | `7a5e0001-5d8e-4c1b-9e2a-3f6b8c1d2e4f` | read: "hello from ESP32, uptime N s" |
| echo | `7a5e0002-…` | read and write (with response): returns what was written |
| wnr | `7a5e0003-…` | write without response: counted |
| count | `7a5e0004-…` | read: writes received on wnr (uint32 LE) |
| notify | `7a5e0005-…` | notify: a counter every second |
| indicate | `7a5e0006-…` | indicate: the same counter |
| secret | `7a5e0007-…` | read, encrypted link only (Just Works pairing, bonded) |
