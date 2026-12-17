# Field Node GATT specification (protocol v1)

A *Field Node* is a mock EV charger / home battery. This document is the single source of truth
for the firmware (`firmware/field_node_esp32`) and the app (`core/.../protocol`).

All multi-byte integers are **little-endian**. Every structured value starts with a
protocol version byte so mismatched firmware is detected instead of misread.

## Advertising

| Field | Value |
|---|---|
| Local name | `FN-XXXX` (last 4 hex digits of the chip ID) |
| Service UUID (in the advertisement packet) | `bf7d0001-10c6-4b96-84a6-cfcf3cde2279` |

## Field Node service `bf7d0001-10c6-4b96-84a6-cfcf3cde2279`

| Characteristic | UUID | Properties | Size |
|---|---|---|---|
| Status | `bf7d0002-…` | Read, Notify | 16 B |
| Config | `bf7d0003-…` | Read, Write | 8 B |
| Wi-Fi Provision | `bf7d0004-…` | Write | variable (TLV, ≤ 102 B) |
| Wi-Fi Status | `bf7d0005-…` | Read, Notify | 2 B |
| Command | `bf7d0006-…` | Write | 1–3 B |

(`…` = `-10c6-4b96-84a6-cfcf3cde2279`)

### Security (firmware 2.x)

Every characteristic of this service, including the notification CCCDs, requires an **encrypted link
authenticated with MITM protection** (LE Secure Connections, passkey entry, bonding). Unpaired access gets
ATT error `0x05` Insufficient Authentication. The device has IO capability *DisplayOnly* and shows a random
6-digit passkey. New phones can pair only within 2 minutes of a short press on the device's BOOT button.
See [security.md](security.md). The byte formats below are unchanged from firmware 1.x.

### Status (16 bytes)

| Offset | Type | Field | Unit / values |
|---|---|---|---|
| 0 | u8 | protocol version | `1` |
| 1 | u8 | state | 0 idle, 1 charging, 2 discharging, 3 fault |
| 2 | u16 | voltage | 0.1 V |
| 4 | s16 | current | 0.1 A, positive = charging |
| 6 | u8 | state of charge | % |
| 7 | s8 | temperature | °C |
| 8 | u16 | error code | see below, `0` = none |
| 10 | u32 | uptime | seconds |
| 14 | u16 | sequence | +1 per notification, wraps at 65535 |

Test vector (discharging, 402.5 V, −18.3 A, 76 %, −5 °C, uptime 86 400 s, seq 0xFFFE):

```
01 02 B9 0F 49 FF 4C FB 00 00 80 51 01 00 FE FF
```

The sequence number lets the app measure notification loss (notifications are unacknowledged).

### Error codes

| Code | Meaning |
|---|---|
| `0x0101` | DC bus over-voltage |
| `0x0102` | DC bus under-voltage |
| `0x0201` | Over-temperature |
| `0x0301` | Ground fault |
| `0x0401` | Upstream communication timeout |

The high byte groups codes by subsystem. Apps must display unknown codes rather than fail.

### Config (8 bytes)

| Offset | Type | Field | Valid range |
|---|---|---|---|
| 0 | u8 | protocol version | `1` |
| 1 | u8 | mode | 0 auto, 1 charge only, 2 discharge only, 3 maintenance |
| 2 | u16 | max power | 0–22 000 W |
| 4 | u8 | min SOC | 0–100 %, < max SOC |
| 5 | u8 | max SOC | 0–100 % |
| 6 | u16 | report interval | 200–10 000 ms |

The device re-validates every write. An invalid value is discarded and the previous config is kept,
so clients **must read back** after writing to confirm (the app does this automatically).

### Wi-Fi Provision (TLV, write only)

A sequence of `type (u8) | length (u8) | value`:

| Type | Value |
|---|---|
| `0x01` | SSID, UTF-8, 1–32 bytes |
| `0x02` | passphrase, UTF-8, 0 (open) or 8–63 bytes |
| `0x03` | security, u8: 0 open, 1 WPA2-PSK, 2 WPA3-SAE |

Unknown types are skipped, so fields can be added without breaking older firmware.
The payload can exceed the default ATT MTU; the app requests MTU 185, and Android falls back
to a long (prepared) write if the phone refuses. The value is never readable back.

Credentials are protected by link-layer encryption (see *Security* above). Firmware 1.x sent them over an
unencrypted link.

### Wi-Fi Status (2 bytes)

| Offset | Type | Field |
|---|---|---|
| 0 | u8 | 0 not configured, 1 connecting, 2 connected, 3 failed |
| 1 | s8 | RSSI in dBm, `0x7F` = not available |

### Command

| Opcode | Arguments | Effect |
|---|---|---|
| `0x01` | – | Clear fault |
| `0x02` | – | Reboot (the link drops; the app reconnects automatically) |
| `0x03` | – | Identify: blink LED for 5 s |
| `0x10` | u16 error code | Demo builds only (`ENABLE_DEMO_COMMANDS=1`, firmware revision ends in `-demo`): raise the given fault. Ignored otherwise. |

## Device Information service `0x180A`

Readable without pairing, so the app can confirm the unit before asking the installer to pair.

| Characteristic | UUID | Example |
|---|---|---|
| Model Number | `0x2A24` | `FN-ESP32-1` |
| Serial Number | `0x2A25` | `A1B2C3D4E5F6` |
| Firmware Revision | `0x2A26` | `2.0.0` (`2.0.0-demo` with demo commands) |
