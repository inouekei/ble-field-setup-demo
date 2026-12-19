# BLE Field Setup Demo

**An Android app for commissioning energy devices over Bluetooth Low Energy:
scan, connect, monitor live telemetry, write settings, provision Wi-Fi, and export logs.
The device it talks to is an ESP32 that simulates an EV charger / home battery.**

Kotlin · Jetpack Compose · Coroutines/Flow · Android BLE GATT · ESP32 (NimBLE)

📹 **[30-second demo video](docs/demo.mp4)** (demo mode: live status, link-loss recovery, settings write, Wi-Fi provisioning, protocol trace)

| Scan | Pairing | Status | Settings | Wi-Fi |
|---|---|---|---|---|
| <img src="docs/images/scan.png" width="160" alt="Scan screen"> | <img src="docs/images/pairing.png" width="160" alt="Passkey pairing with the device's 6-digit code"> | <img src="docs/images/status.png" width="160" alt="Live status over the encrypted link"> | <img src="docs/images/settings.png" width="160" alt="Settings write with read-back verification"> | <img src="docs/images/wifi.png" width="160" alt="Wi-Fi provisioning"> |

<sub>Screenshots from a Pixel 6a connected to the ESP32 (v2, LE Secure Connections pairing). The demo video shows demo mode.</sub>

---

## Why this exists

Installers of EV chargers, PV inverters and home batteries usually commission the unit with a phone app
over BLE: confirm it's the right unit, check live values, set limits, connect it to the site's Wi-Fi,
and keep a record. The UI is the easy part. The hard part is making BLE reliable on real phones in real
buildings. This project is a compact, end-to-end example of that kind of app, including the firmware side.

## Features

- **Scan** filtered by service UUID, with signal strength, a bounded scan window, and clear messages for
  missing permissions, Bluetooth off, and scan throttling
- **Live status** via GATT notifications: state, voltage, current, power, SOC, temperature, with charts
- **Link quality**: a sequence number in every packet exposes notification loss to the installer
- **Settings** form with field-level validation, write-with-response, and **read-back verification**
- **Wi-Fi provisioning** over a TLV characteristic, with join progress reported back by the device
- **Fault handling**: fault codes become plain-language next steps; clear-fault and identify (blink LED) commands
- **Automatic reconnection** with exponential backoff and jitter, visible in an always-on status banner
- **CSV export** of telemetry, shared through the Android share sheet
- **Protocol trace**: timestamped TX/RX hex log for debugging with firmware engineers
- **Secure pairing** (v2): LE Secure Connections with a random 6-digit passkey shown on the device, a 2-minute
  pairing window opened by a button press, and clear recovery steps for failed or stale pairings
  ([security model](docs/security.md))
- **Demo mode**: the whole app runs against an in-process simulator, no hardware needed

## Android BLE pitfalls handled

| Problem on real phones | What the app does |
|---|---|
| Only one GATT operation may be in flight; a second call silently fails | All operations are serialized through a coroutine `Mutex` + `CompletableDeferred`, each with a timeout ([`BleFieldNodeClient`](app/src/main/java/dev/fieldsetup/app/ble/BleFieldNodeClient.kt)) |
| GATT status 133 and stale connections after errors | Always `close()` the `BluetoothGatt` before retrying; reconnect with backoff ([`ReconnectPolicy`](core/src/main/kotlin/dev/fieldsetup/core/connection/ReconnectPolicy.kt)) |
| Link dies without a disconnect callback | An operation timeout is treated as link loss and triggers reconnection |
| Permissions changed in Android 12 | `BLUETOOTH_SCAN` (`neverForLocation`) + `BLUETOOTH_CONNECT` on 12+, fine location on 11 and below, with a path to Settings after permanent denial |
| Android 13 replaced the read/write/notify APIs | Uses the new `writeCharacteristic(…, value, type)` / `onCharacteristicChanged(…, value)` APIs on 33+, with the deprecated versions on older releases (copying the shared buffer) |
| Payloads larger than the default 23-byte MTU | Requests MTU 185, keeps working if refused (Android falls back to long writes) |
| Dual-mode phones try Classic first | `connectGatt(…, TRANSPORT_LE)` |
| Scanning more than ~5 times / 30 s is throttled | Bounded 15 s scans and an explicit "scanning too frequently" message |
| A "successful" write doesn't mean the device accepted the value | Reads the config back after every write and reports mismatches |
| Firmware and app versions drift | Version byte in every structured payload; strict length checks; unknown fault codes shown, not crashed on |
| Reading a protected characteristic starts pairing implicitly, and the read may fail or hang; GATT calls during bonding get dropped | Pairs explicitly with `createBond()` after service discovery and waits for `ACTION_BOND_STATE_CHANGED` before any protected operation |
| `ACTION_BOND_STATE_CHANGED` never reaches a `RECEIVER_NOT_EXPORTED` receiver on some phones (seen on a Pixel; the Bluetooth stack is a separate app since Android 13) | Exported receiver (it's a protected broadcast) plus polling `bondState` every 500 ms |
| The phone keeps a bond the device has deleted, and apps can't remove bonds | Detects the failure (status 5/15/137 or link loss right after connecting while bonded) and offers a shortcut to Bluetooth settings ([`PairingErrors`](core/src/main/kotlin/dev/fieldsetup/core/security/PairingErrors.kt)) |

## Architecture

```mermaid
flowchart LR
    subgraph app["app (Android)"]
        UI["Compose screens<br/>Scan · Status · Settings · Wi-Fi · Log"] --> VM["FieldSetupViewModel<br/>DeviceSession"]
        VM --> BLE["BleFieldNodeClient<br/>GATT op queue · reconnect"]
        VM --> SIMC["SimulatedFieldNodeClient<br/>(demo mode)"]
    end
    subgraph core["core (pure Kotlin, unit-tested)"]
        IF["FieldNodeClient interface"]
        CODEC["FieldNodeCodec<br/>validators"]
        CONN["ReconnectPolicy<br/>SequenceTracker"]
        LOG["TelemetryLog · CsvExporter"]
        SIM["SimulatedFieldNode"]
    end
    BLE -. implements .-> IF
    SIMC -. implements .-> IF
    BLE --> CODEC
    SIMC --> SIM --> CODEC
    BLE <-->|"BLE GATT"| FW["ESP32 firmware<br/>(NimBLE-Arduino)"]
```

- **`core`** has no Android dependencies: protocol encoding, validation, reconnect policy, packet-loss
  tracking, CSV export, and a byte-level device simulator. It builds and tests on any JVM.
- **`app`** depends only on the `FieldNodeClient` interface, so every screen works the same against
  real hardware and the simulator.
- **`firmware`** implements the same GATT table and battery model on an ESP32.

The byte-level protocol is specified in **[docs/gatt-spec.md](docs/gatt-spec.md)**, with a test vector
shared by the unit tests.

## Getting started

### 1. Try it without hardware

1. Open the project in Android Studio (Narwhal 3 or newer) and run the `app` configuration
   on a phone or emulator (Android 8.0+).
2. Tap **Try demo (no hardware)**.
3. On the Status tab, tap **Simulate link loss** to watch automatic reconnection.
   In Wi-Fi, the passphrase `wrongpassword` shows the failure path.

### 2. With an ESP32 (about ¥1,500 / $10)

1. Install the [Arduino IDE](https://www.arduino.cc/en/software), the **esp32** board package (3.x or 4.x)
   and the **NimBLE-Arduino** library (2.x) from the Library Manager. For boards with a 0.96" SSD1306 OLED,
   also install **Adafruit SSD1306**; the screen then shows the device name, connection, SOC, power and Wi-Fi
   state. Boards without a display are detected at boot and run without it.
2. Open `firmware/field_node_esp32/field_node_esp32.ino`, select your board, and upload.
   If the upload fails on a board with a CH340 USB chip, lower the upload speed to 115200.
3. The board advertises as `FN-XXXX`. **Press the BOOT button once** (the LED blinks slowly for 2 minutes),
   then open the app, tap **Scan**, and connect.
4. Android asks for a pairing code. Type the 6-digit code shown on the OLED (or in the serial monitor at
   115200 baud). The phone stays paired: later connections need no button and no code.
   Holding BOOT for 5 seconds makes the board forget all phones; then also choose *Forget* for `FN-XXXX`
   in the phone's Bluetooth settings (the app's Settings tab has a shortcut).
5. To try the fault screens on hardware, build with `#define ENABLE_DEMO_COMMANDS 1`.
   The serial monitor also logs connections, pairing, config writes and Wi-Fi joins.

v1 (no pairing) is kept under the [`v1.0.0`](../../tree/v1.0.0) tag.

v2 was tested on the same ESP32 board (no OLED: passkey read from the serial monitor) with a Pixel phone:
pairing refused outside the window, passkey pairing, reconnect without a code, settings write/read-back over
the encrypted link, and forgetting all phones with a 5-second BOOT press.

v1 was tested end to end with an ESP32-WROOM-32 DevKit V1 board (esp32 core 4.0.0, NimBLE-Arduino 2.6.0)
and an Android 14 phone.

### 3. With a second phone instead of an ESP32

Configure the GATT server in [nRF Connect](https://www.nordicsemi.com/Products/Development-tools/nrf-connect-for-mobile)
using the table in [docs/gatt-spec.md](docs/gatt-spec.md) and the hex test vector for the Status value.
Set the characteristic permissions to "encrypted, MITM" to match firmware 2.x.

### Command line

```bash
./gradlew :core:test        # protocol, validation, reconnect and simulator tests (no Android SDK needed)
./gradlew :app:assembleDebug
```

## Project structure

```
core/       Pure Kotlin: protocol, models, validation, reconnect, CSV, simulator (+ unit tests)
app/        Android app: BLE client, scanner, ViewModel, Compose UI
firmware/   ESP32 Arduino sketch implementing the Field Node
docs/       GATT specification, security model
```

## Known limitations

- Pairing secures the link, but the phone does not verify that the device is genuine (no per-unit certificate),
  and any paired phone has full rights. See [Known gaps](docs/security.md#known-gaps-a-real-product-would-need-these).
- One device at a time; no background or foreground-service connection.
- Telemetry is simulated. No real power electronics are involved.

## About

Built by **Kei Inoue**, an Android (Kotlin) engineer who has worked on apps that connect to hardware
(BLE, QR), with earlier experience in energy and telecom projects.

## License

[MIT](LICENSE)
