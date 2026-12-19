# Security model (v2)

What the Field Node and the app protect, from whom, and what is deliberately left out.
v1 had no link security at all; this page explains each control added in v2 and where it lives in the code.

## Assets

| Asset | Why it matters |
|---|---|
| Site Wi-Fi passphrase | Sent to the device during commissioning. Leaking it exposes the customer's network. |
| Device configuration (mode, max power, SOC window) | A wrong max power or mode can overload a circuit or drain a battery. |
| Commands (clear fault, reboot) | Clearing a real fault remotely hides a safety problem; reboot interrupts service. |
| Telemetry | Low sensitivity, but reveals when a home uses or stores energy. |

## Attackers considered

1. **Passive sniffer** nearby with a BLE capture tool (e.g. an nRF52 dongle), recording traffic, including the pairing itself.
2. **Active attacker in radio range** (parking lot, next apartment) who connects with nRF Connect and writes characteristics.
3. **Man-in-the-middle** who relays between the installer's phone and the device during pairing.
4. **Someone with the phone later** (lost phone, shared phone, backup of the phone).

Out of scope: an attacker with physical access to the board (they can reflash it), and a compromised phone OS.

## Controls

| # | Control | Stops | Where |
|---|---|---|---|
| 1 | **Every Field Node characteristic requires an encrypted, authenticated link** (`READ_ENC/READ_AUTHEN`, `WRITE_ENC/WRITE_AUTHEN`). The BLE stack rejects unpaired access with *Insufficient Authentication* before application code runs. | 2 | `firmware/…ino` `setup()` |
| 2 | **LE Secure Connections pairing** (`sc=true`). Keys come from an ECDH exchange, so a sniffer that records the pairing still cannot derive them (unlike LE Legacy pairing, which can be cracked offline). | 1 | `setSecurityAuth(true, true, true)` |
| 3 | **Passkey entry with MITM protection** (`mitm=true`, IO capability *DisplayOnly*). The device shows a fresh random 6-digit code on its OLED / serial monitor; the installer types it on the phone. "Just Works" links are disconnected in `onAuthenticationComplete`. | 3 | `onPassKeyDisplay()`, `onAuthenticationComplete()` |
| 4 | **Pairing window**: new phones can pair only for 2 minutes after a short press of the BOOT button; one pairing per press. Bonded phones reconnect any time. | 2, 3 (needs physical presence) | `pollPairButton()`, `enforcePairingRejection()` |
| 5 | **Forget all phones**: hold BOOT for 5 s to delete every bond (lost phone, change of installer). On the phone side, the app sends the user to Bluetooth settings, because apps have no public API to remove a bond. | 4 | firmware `pollPairButton()`, app `openBluetoothSettings()` |
| 6 | **Demo fault injection compiled out** of normal builds (`ENABLE_DEMO_COMMANDS=0`). Demo builds say so in their firmware revision (`2.0.0-demo`). | 2 (and paired-but-careless clients) | firmware `CommandCallbacks` |
| 7 | **Device Information stays public** (model, serial, firmware). Needed before pairing to confirm the unit; nothing secret. | – (deliberate) | firmware `setup()` |
| 8 | **Wi-Fi passphrase hygiene**: write-only characteristic, cleared after use, kept in RAM only (`WiFi.persistent(false)`), never printed on serial; the app masks it on screen, keeps it out of saved state and redacts it from the protocol trace. | 4 | firmware, `WifiTab.kt`, `BleFieldNodeClient.provisionWifi()` |
| 9 | **Nothing leaves the phone by backup**: `allowBackup=false` plus data extraction rules that also cover device-to-device transfer on Android 12+. Old CSV exports are deleted on each new export. | 4 | `AndroidManifest.xml`, `data_extraction_rules.xml`, `DeviceSession.exportCsv()` |
| 10 | **Input validation on the device** for every write (config ranges, TLV lengths), independent of the app. | 2 (via a paired but buggy/malicious client) | firmware `validConfig()`, `parseWifiTlv()` |

## App-side pairing flow

```
connectGatt → discoverServices → requestMtu        (only unprotected attributes so far)
   → bonded?  yes → continue (Android re-encrypts with the stored key)
              no  → createBond() → Android passkey dialog → ACTION_BOND_STATE_CHANGED
                       BONDED → continue
                       NONE   → "Pairing failed. Press BOOT, then connect again" (no auto-retry)
                       60 s   → "No pairing code was entered in time"
   → enable notifications → read status → Ready
```

The bond result is read two ways: the `ACTION_BOND_STATE_CHANGED` broadcast and polling `bondState` every 500 ms.
On a Pixel the broadcast did not reach a `RECEIVER_NOT_EXPORTED` receiver (the Bluetooth stack is a
separate app since Android 13), and the app sat in *Pairing* after a successful pairing. The receiver is now
exported (the broadcast is protected, so other apps can't fake it) and polling covers any phone where it still
doesn't arrive.

Why pair explicitly instead of letting the first protected read trigger it: on many phones the read that
triggers pairing fails or hangs, and GATT calls made while bonding is in progress can be dropped. Waiting for
the bond result first makes the behavior the same on every Android version.

A *stale bond* (the phone still has a key the device deleted) shows up as GATT status 5/15/137 or as repeated
link loss right after connecting. [`PairingErrors`](../core/src/main/kotlin/dev/fieldsetup/core/security/PairingErrors.kt)
turns both into "forget the device in Bluetooth settings", with a button that opens them.
In the hardware test, a Pixel instead dropped its old key and started a fresh pairing (passkey
dialog) by itself, so the user only had to open the pairing window again. Other phones may behave differently,
which is why both paths are handled.

When the device refuses a pairing (outside the window), Android reports it to the user as "incorrect PIN or
passkey": it can't tell a refusal from a wrong code. The app's message covers all three causes for that reason.

## Known gaps (a real product would need these)

- **No per-unit device authentication.** The phone trusts any device that advertises the service and completes
  pairing. A product would provision each unit with a certificate or key at the factory and have the app verify it.
- **No user roles.** Any paired phone can change every setting. Real chargers separate installer and owner rights.
- **No signed firmware updates / secure boot / flash encryption** on the ESP32. Bonding keys sit in NVS unencrypted.
- **Static passkey alternative not offered.** Boards without OLED rely on the serial monitor to show the code;
  a product without a display would use a per-unit code printed on the label, with the pairing window as the main guard.
- **No `FLAG_SECURE`** on the Wi-Fi screen, so screenshots are possible. Left out so the demo can be recorded.
- **Bluetooth address privacy is off**: the device uses its public address, so it can be tracked by address.
