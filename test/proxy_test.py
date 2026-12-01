"""End-to-end test of the panel's ESPHome Bluetooth proxy, with aioesphomeapi (the library Home
Assistant uses), against the GATT test firmware in test/esp32-gatt.

    python3 -m venv .venv && .venv/bin/pip install aioesphomeapi
    .venv/bin/python test/proxy_test.py PANEL_IP [--key BASE64_KEY] [--device AA:BB:CC:DD:EE:FF]

Needs active connections on (`ble_active` = 1, or the switch in Home Assistant). Without --device
it looks for "WallPanel-GATT-Test" in the advertisements.
"""
import argparse
import asyncio
import struct
import sys

from aioesphomeapi import APIClient

BASE = "-5d8e-4c1b-9e2a-3f6b8c1d2e4f"
UUIDS = {f"7a5e000{i}{BASE}": n for i, n in
         enumerate(["service", "info", "echo", "wnr", "count", "notify", "indicate", "secret"])}

ok_count = 0
fail_count = 0


def check(name, cond, detail=""):
    global ok_count, fail_count
    if cond:
        ok_count += 1
    else:
        fail_count += 1
    print(f"  {'OK  ' if cond else 'FAIL'} {name}{(' — ' + detail) if detail else ''}")


def ad_name(data):
    i = 0
    while i + 1 < len(data):
        n = data[i]
        if n == 0 or i + 1 + n > len(data):
            break
        if data[i + 1] in (8, 9):
            return data[i + 2:i + 1 + n].decode("utf-8", "replace")
        i += 1 + n
    return None


async def main(a):
    cli = APIClient(a.host, 6053, None, noise_psk=a.key)
    await cli.connect(login=True)
    info = await cli.device_info()
    flags = info.bluetooth_proxy_feature_flags_compat(cli.api_version)
    print(f"{info.name}: API {cli.api_version.major}.{cli.api_version.minor}, proxy flags {flags}, "
          f"{'encrypted' if a.key else 'plaintext'}")
    check("active connections offered", flags & 2, f"flags={flags}")

    addr = int(a.device.replace(":", ""), 16) if a.device else None
    if addr is None:
        found = asyncio.get_event_loop().create_future()

        def on_adv(resp):
            for adv in resp.advertisements:
                if ad_name(adv.data) == "WallPanel-GATT-Test" and not found.done():
                    found.set_result(adv.address)

        unsub = cli.subscribe_bluetooth_le_raw_advertisements(on_adv)
        try:
            addr = await asyncio.wait_for(found, 20)
        except asyncio.TimeoutError:
            print("WallPanel-GATT-Test not heard in 20 s (is it powered and near the panel?)")
            return 1
        finally:
            unsub()
    mac = ":".join(f"{(addr >> s) & 0xff:02X}" for s in range(40, -1, -8))
    print(f"device {mac}")

    frees = []
    cli.subscribe_bluetooth_connections_free(lambda free, limit, alloc: frees.append(free))
    states = []
    t0 = asyncio.get_event_loop().time()
    await cli.bluetooth_device_connect(addr, lambda c, m, e: states.append((c, m, e)), timeout=30,
                                      feature_flags=flags, has_cache=False)
    check("connect", states and states[-1][0], f"{asyncio.get_event_loop().time() - t0:.1f} s, mtu {states[-1][1]}")

    svcs = await cli.bluetooth_gatt_get_services(addr)
    chars = {}
    for s in svcs.services:
        for c in s.characteristics:
            if str(c.uuid).lower() in UUIDS:
                chars[UUIDS[str(c.uuid).lower()]] = c
    check("services: the test service and its 7 characteristics", len(chars) == 7, ", ".join(sorted(chars)))
    if len(chars) < 7:
        return 1

    data = bytes(await cli.bluetooth_gatt_read(addr, chars["info"].handle, 10))
    check("read", data.startswith(b"hello from ESP32"), data.decode(errors="replace"))

    payload = bytes(range(200))
    await cli.bluetooth_gatt_write(addr, chars["echo"].handle, payload, True)
    back = bytes(await cli.bluetooth_gatt_read(addr, chars["echo"].handle, 10))
    check("write with response + read back (200 bytes)", back == payload, f"{len(back)} bytes back")

    before = struct.unpack("<I", bytes(await cli.bluetooth_gatt_read(addr, chars["count"].handle, 10)))[0]
    for i in range(20):
        await cli.bluetooth_gatt_write(addr, chars["wnr"].handle, bytes([i]), False)
    await asyncio.sleep(1)
    after = struct.unpack("<I", bytes(await cli.bluetooth_gatt_read(addr, chars["count"].handle, 10)))[0]
    check("20 writes without response", after - before == 20, f"device counted {after - before}")

    for kind, cccd_value in (("notify", b"\x01\x00"), ("indicate", b"\x02\x00")):
        c = chars[kind]
        cccd = [d for d in c.descriptors if str(d.uuid).lower().startswith("00002902")]
        got = []
        stop, _ = await cli.bluetooth_gatt_start_notify(addr, c.handle, lambda h, d: got.append(bytes(d)), 10)
        if cccd:
            await cli.bluetooth_gatt_write_descriptor(addr, cccd[0].handle, cccd_value)
        await asyncio.sleep(5)
        if cccd:
            await cli.bluetooth_gatt_write_descriptor(addr, cccd[0].handle, b"\x00\x00")
        await stop()
        values = [struct.unpack("<I", g)[0] for g in got if len(g) == 4]
        check(f"{kind} (5 s)", len(values) >= 3 and values == sorted(values), f"{len(values)} values {values[:6]}")

    try:
        data = bytes(await cli.bluetooth_gatt_read(addr, chars["secret"].handle, 20))
        check("encrypted read (Android pairs by itself)", data.startswith(b"secret"), data.decode(errors="replace"))
    except Exception as e:
        check("encrypted read (Android pairs by itself)", False, str(e)[-80:])
        if states and not states[-1][0]:  # the proxy dropped the link after the timeout
            await cli.bluetooth_device_connect(addr, lambda c, m, e: states.append((c, m, e)), timeout=30,
                                              feature_flags=flags, has_cache=False)
            await cli.bluetooth_gatt_get_services(addr)

    try:
        r = await cli.bluetooth_device_pair(addr)
        check("pair", r.paired, f"error {r.error}")
    except Exception as e:
        check("pair", False, str(e)[-80:])

    try:
        r = await cli.bluetooth_device_clear_cache(addr)
        check("clear cache", r.success, f"error {r.error}")
    except Exception as e:
        check("clear cache", False, str(e)[-80:])

    await cli.bluetooth_device_disconnect(addr)
    await asyncio.sleep(1)
    check("disconnect", states and not states[-1][0])

    try:
        r = await cli.bluetooth_device_unpair(addr)
        check("unpair (leaves the panel without the bond)", r.success, f"error {r.error}")
    except Exception as e:
        check("unpair", False, str(e)[-80:])

    check("free slots back to the limit", frees and frees[-1] == 3, f"updates {frees}")
    await cli.disconnect()
    print(f"\n{ok_count} OK, {fail_count} failed")
    return 1 if fail_count else 0


if __name__ == "__main__":
    p = argparse.ArgumentParser()
    p.add_argument("host")
    p.add_argument("--key", default=None, help="the panel's api_key, if encryption is on")
    p.add_argument("--device", default=None, help="test firmware's MAC, if not found by name")
    sys.exit(asyncio.run(main(p.parse_args())))
