# BLE Field Setup Demo

**An Android app for commissioning energy devices over Bluetooth Low Energy:
scan, connect, monitor live telemetry, write settings, provision Wi-Fi, and export logs.
The device it talks to is an ESP32 that simulates an EV charger / home battery.**

Kotlin · Jetpack Compose · Coroutines/Flow · Android BLE GATT · ESP32 (NimBLE)

📹 **[30-second demo video](docs/demo.mp4)** (demo mode: live status, link-loss recovery, settings write, Wi-Fi provisioning, protocol trace)

| Scan | Status | Settings | Wi-Fi |
|---|---|---|---|
| <img src="docs/images/scan.png" width="200" alt="Scan screen"> | <img src="docs/images/status.png" width="200" alt="Live status with charts"> | <img src="docs/images/settings.png" width="200" alt="Settings form"> | <img src="docs/images/wifi.png" width="200" alt="Wi-Fi provisioning"> |

<sub>Screenshots from demo mode on the Android emulator.</sub>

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
3. The board advertises as `FN-XXXX`. Open the app, tap **Scan**, and connect.
   The serial monitor (115200 baud) logs connections, config writes and Wi-Fi joins.

Tested end to end with an ESP32-WROOM-32 DevKit V1 board (esp32 core 4.0.0, NimBLE-Arduino 2.6.0)
and an Android 14 phone.

### 3. With a second phone instead of an ESP32

Configure the GATT server in [nRF Connect](https://www.nordicsemi.com/Products/Development-tools/nrf-connect-for-mobile)
using the table in [docs/gatt-spec.md](docs/gatt-spec.md) and the hex test vector for the Status value.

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
docs/       GATT specification
```

## Known limitations

- The link is not encrypted, so Wi-Fi credentials are sent in clear over BLE. A production device should
  require LE Secure Connections pairing. This is left out to keep the demo easy to run.
- One device at a time; no background or foreground-service connection.
- Telemetry is simulated. No real power electronics are involved.

## About

Built by **Kei Inoue**, an Android (Kotlin) engineer who has worked on apps that connect to hardware
(BLE, QR), with earlier experience in energy and telecom projects.

## License

[MIT](LICENSE)
