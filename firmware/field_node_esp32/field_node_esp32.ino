/*
 * Field Node: a mock EV charger / home battery for the BLE Field Setup demo.
 *
 * Board:    any ESP32 dev board (ESP32-WROOM-32, ESP32-S3, ESP32-C3)
 * Library:  NimBLE-Arduino 2.x  (Arduino Library Manager: "NimBLE-Arduino" by h2zero)
 *           Adafruit SSD1306 2.x (only for boards with a 128x64 OLED; set HAS_OLED to 0 to drop it)
 * Core:     arduino-esp32 3.x or 4.x
 *
 * Implements the GATT table in docs/gatt-spec.md. The battery model mirrors
 * core/src/main/kotlin/dev/fieldsetup/core/sim/SimulatedFieldNode.kt so the app
 * behaves the same with real hardware and in demo mode.
 *
 * Security: every Field Node characteristic requires an encrypted, authenticated link
 * (LE Secure Connections, passkey entry, bonding). The 6-digit passkey is random per pairing
 * and is shown only on the OLED and the serial monitor, so pairing proves physical access.
 * New phones can pair only for 2 minutes after a short press of the BOOT button; already bonded
 * phones reconnect at any time. Holding BOOT for 5 seconds forgets every bonded phone.
 * See docs/security.md.
 *
 * No real power electronics are involved: all telemetry is simulated.
 */
#include <Arduino.h>
#include <NimBLEDevice.h>
#include <WiFi.h>

// Optional 0.96" SSD1306 OLED (128x64, I2C). Boards without one are detected at boot and skip it.
#ifndef HAS_OLED
#define HAS_OLED 1
#endif
#if HAS_OLED
#include <Wire.h>
#include <Adafruit_GFX.h>
#include <Adafruit_SSD1306.h>
#ifndef OLED_SDA
#define OLED_SDA 21
#endif
#ifndef OLED_SCL
#define OLED_SCL 22
#endif
#define OLED_ADDR 0x3C
static Adafruit_SSD1306 oled(128, 64, &Wire, -1);
static bool oledReady = false;
static uint32_t lastDrawMs = 0;
#endif

// ---- GATT UUIDs (keep in sync with FieldNodeGatt.kt) ---------------------------------------
#define SERVICE_UUID        "bf7d0001-10c6-4b96-84a6-cfcf3cde2279"
#define STATUS_UUID         "bf7d0002-10c6-4b96-84a6-cfcf3cde2279"
#define CONFIG_UUID         "bf7d0003-10c6-4b96-84a6-cfcf3cde2279"
#define WIFI_PROVISION_UUID "bf7d0004-10c6-4b96-84a6-cfcf3cde2279"
#define WIFI_STATUS_UUID    "bf7d0005-10c6-4b96-84a6-cfcf3cde2279"
#define COMMAND_UUID        "bf7d0006-10c6-4b96-84a6-cfcf3cde2279"

static const uint8_t PROTOCOL_VERSION = 1;
static const char* MODEL = "FN-ESP32-1";
// Demo-only commands (0x10 raise fault) are compiled out unless this is 1. A field unit must not let
// anyone, even a paired phone, fake a ground fault. Demo builds report "-demo" in the firmware
// revision, so the app only shows the button when the device actually supports it.
#ifndef ENABLE_DEMO_COMMANDS
#define ENABLE_DEMO_COMMANDS 0
#endif
#if ENABLE_DEMO_COMMANDS
static const char* FIRMWARE = "2.0.0-demo";
#else
static const char* FIRMWARE = "2.0.0";
#endif

#define PAIR_BUTTON_PIN 0  // the BOOT button on most dev boards (pressed = LOW)

#ifndef LED_BUILTIN
#define LED_BUILTIN 2
#endif

// ---- Domain values (keep in sync with DeviceModels.kt) -------------------------------------
enum OperatingState : uint8_t { IDLE = 0, CHARGING = 1, DISCHARGING = 2, FAULT = 3 };
enum OperatingMode : uint8_t { AUTO = 0, CHARGE_ONLY = 1, DISCHARGE_ONLY = 2, MAINTENANCE = 3 };
enum WifiState : uint8_t { WIFI_NOT_CONFIGURED = 0, WIFI_CONNECTING = 1, WIFI_CONNECTED = 2, WIFI_FAILED = 3 };

enum Opcode : uint8_t { OP_CLEAR_FAULT = 0x01, OP_REBOOT = 0x02, OP_IDENTIFY = 0x03, OP_SIMULATE_FAULT = 0x10 };

static const uint16_t FAULT_NONE = 0x0000;
static const uint16_t MAX_POWER_LIMIT_W = 22000;
static const int8_t RSSI_NONE = 0x7F;

struct Config {
  uint8_t mode = AUTO;
  uint16_t maxPowerW = 7400;
  uint8_t socMin = 10;
  uint8_t socMax = 90;
  uint16_t reportIntervalMs = 1000;
};

// ---- State ---------------------------------------------------------------------------------
static Config config;
static double soc = 55.0;
static uint8_t opState = IDLE;
static uint16_t faultCode = FAULT_NONE;
static double voltage = 400.0;
static double current = 0.0;
static uint16_t sequence = 0;
static uint32_t lastTickMs = 0;
static uint32_t identifyUntilMs = 0;
static bool rebootRequested = false;

static uint8_t wifiState = WIFI_NOT_CONFIGURED;
static uint32_t wifiStartedMs = 0;
static const uint32_t WIFI_JOIN_TIMEOUT_MS = 15000;

static const double CAPACITY_WH = 10000.0;
static const double TIME_SCALE = 60.0;  // simulated battery runs 60x real time for demos

static char bleName[12];
static NimBLECharacteristic* statusChar;
static NimBLECharacteristic* configChar;
static NimBLECharacteristic* wifiStatusChar;

// ---- Pairing state -------------------------------------------------------------------------
static const uint32_t PASSKEY_SHOW_MS = 60000;  // how long the code stays on the OLED
static uint32_t displayedPasskey = 0;
static uint32_t passkeyShownAtMs = 0;
static bool passkeyVisible = false;

static const uint32_t PAIRING_WINDOW_MS = 120000;
static const uint32_t FORGET_HOLD_MS = 5000;
static uint32_t pairingOpenUntilMs = 0;   // 0 = closed
static volatile bool rejectPairing = false;  // set from the BLE task, handled in loop()
static uint32_t buttonDownAtMs = 0;
static bool forgetDone = false;

static bool pairingWindowOpen() { return pairingOpenUntilMs != 0 && (int32_t)(pairingOpenUntilMs - millis()) > 0; }

// ---- Little-endian helpers -----------------------------------------------------------------
static void putU16(uint8_t* p, uint16_t v) { p[0] = v & 0xFF; p[1] = v >> 8; }
static void putU32(uint8_t* p, uint32_t v) { for (int i = 0; i < 4; i++) p[i] = (v >> (8 * i)) & 0xFF; }
static uint16_t getU16(const uint8_t* p) { return p[0] | (p[1] << 8); }

// ---- Encoders (byte layouts documented in docs/gatt-spec.md) --------------------------------
static void encodeStatus(uint8_t out[16]) {
  uint32_t uptimeS = millis() / 1000;
  int temperature = 25 + (int)(fabs(voltage * current) / 800.0);
  out[0] = PROTOCOL_VERSION;
  out[1] = opState;
  putU16(out + 2, (uint16_t)lround(voltage * 10));
  putU16(out + 4, (uint16_t)(int16_t)lround(current * 10));
  out[6] = (uint8_t)constrain((int)soc, 0, 100);
  out[7] = (uint8_t)(int8_t)temperature;
  putU16(out + 8, faultCode);
  putU32(out + 10, uptimeS);
  putU16(out + 14, sequence);
}

static void encodeConfig(uint8_t out[8]) {
  out[0] = PROTOCOL_VERSION;
  out[1] = config.mode;
  putU16(out + 2, config.maxPowerW);
  out[4] = config.socMin;
  out[5] = config.socMax;
  putU16(out + 6, config.reportIntervalMs);
}

static void publishWifiStatus(bool notify) {
  uint8_t out[2] = {wifiState, (uint8_t)RSSI_NONE};
  if (wifiState == WIFI_CONNECTED) out[1] = (uint8_t)(int8_t)WiFi.RSSI();
  wifiStatusChar->setValue(out, sizeof(out));
  if (notify) wifiStatusChar->notify();
}

// ---- Validation: never trust the client (mirrors ConfigValidator.kt) -------------------------
static bool validConfig(const Config& c) {
  return c.mode <= MAINTENANCE && c.maxPowerW <= MAX_POWER_LIMIT_W && c.socMin <= 100 && c.socMax <= 100 &&
         c.socMin < c.socMax && c.reportIntervalMs >= 200 && c.reportIntervalMs <= 10000;
}

// ---- Battery model (mirrors SimulatedFieldNode.kt) -------------------------------------------
static uint8_t nextState() {
  switch (config.mode) {
    case MAINTENANCE: return IDLE;
    case CHARGE_ONLY: return soc < config.socMax ? CHARGING : IDLE;
    case DISCHARGE_ONLY: return soc > config.socMin ? DISCHARGING : IDLE;
    default:  // AUTO: cycle inside the SOC window so the demo always shows movement
      if (opState == CHARGING && soc >= config.socMax) return DISCHARGING;
      if (opState == DISCHARGING && soc <= config.socMin) return CHARGING;
      if (opState == CHARGING || opState == DISCHARGING) return opState;
      return soc < config.socMax ? CHARGING : DISCHARGING;
  }
}

static void updateBattery(uint32_t elapsedMs) {
  if (faultCode != FAULT_NONE) {
    opState = FAULT;
    current = 0;
    return;
  }
  opState = nextState();
  double powerW = opState == CHARGING ? config.maxPowerW : opState == DISCHARGING ? -(double)config.maxPowerW : 0;
  double hours = elapsedMs / 3600000.0 * TIME_SCALE;
  soc = constrain(soc + powerW * hours / CAPACITY_WH * 100.0, 0.0, 100.0);
  voltage = 360 + 0.8 * soc + random(-30, 31) / 100.0;
  current = powerW / voltage;
}

// ---- Wi-Fi provisioning ----------------------------------------------------------------------
// TLV: 0x01 SSID, 0x02 passphrase, 0x03 security. Unknown types are skipped for forward compatibility.
static bool parseWifiTlv(const uint8_t* data, size_t len, String& ssid, String& pass) {
  size_t i = 0;
  bool haveSsid = false;
  while (i + 2 <= len) {
    uint8_t type = data[i], l = data[i + 1];
    if (i + 2 + l > len) return false;  // truncated
    const char* v = (const char*)(data + i + 2);
    if (type == 0x01) { ssid = String(v, l); haveSsid = l >= 1 && l <= 32; }
    else if (type == 0x02) { pass = String(v, l); }
    i += 2 + l;
  }
  return haveSsid && i == len;
}

static void startWifiJoin(const String& ssid, const String& pass) {
  WiFi.disconnect(true);
  WiFi.mode(WIFI_STA);
  WiFi.begin(ssid.c_str(), pass.length() ? pass.c_str() : nullptr);
  wifiState = WIFI_CONNECTING;
  wifiStartedMs = millis();
  publishWifiStatus(true);
  Serial.printf("[wifi] joining '%s'\n", ssid.c_str());  // never print the passphrase
}

static void pollWifi() {
  if (wifiState != WIFI_CONNECTING) return;
  if (WiFi.status() == WL_CONNECTED) {
    wifiState = WIFI_CONNECTED;
    Serial.printf("[wifi] connected, IP %s\n", WiFi.localIP().toString().c_str());
    publishWifiStatus(true);
  } else if (millis() - wifiStartedMs > WIFI_JOIN_TIMEOUT_MS) {
    wifiState = WIFI_FAILED;
    WiFi.disconnect(true);
    Serial.println("[wifi] join failed");
    publishWifiStatus(true);
  }
}

// ---- BLE callbacks ---------------------------------------------------------------------------
class ServerCallbacks : public NimBLEServerCallbacks {
  void onConnect(NimBLEServer* server, NimBLEConnInfo& info) override {
    Serial.printf("[ble] connected %s\n", info.getAddress().toString().c_str());
  }
  void onDisconnect(NimBLEServer* server, NimBLEConnInfo& info, int reason) override {
    Serial.printf("[ble] disconnected, reason 0x%02X\n", reason);
    NimBLEDevice::startAdvertising();
  }
  void onMTUChange(uint16_t mtu, NimBLEConnInfo& info) override { Serial.printf("[ble] MTU %u\n", mtu); }

  // Called when a phone starts pairing. We have a display but no keyboard (DISPLAY_ONLY), so the
  // stack picks "passkey entry": we show a code and the installer types it on the phone.
  // A fresh random code each time: a fixed code printed in a manual would let anyone pair.
  uint32_t onPassKeyDisplay() override {
    if (!pairingWindowOpen()) {
      // Not in pairing mode: show nothing and drop the link from loop(). The phone's pairing fails.
      Serial.println("[sec] pairing attempt outside the pairing window, rejected");
      rejectPairing = true;
      return esp_random() % 1000000;  // must return something; nobody ever sees it
    }
    displayedPasskey = esp_random() % 1000000;
    passkeyShownAtMs = millis();
    passkeyVisible = true;
    Serial.printf("[sec] pairing requested, passkey %06lu\n", (unsigned long)displayedPasskey);
    return displayedPasskey;
  }

  // Called when encryption is up (new pairing, or a bonded phone reconnecting).
  // Refuse links that are encrypted but not MITM-protected (e.g. a phone that forced "Just Works").
  void onAuthenticationComplete(NimBLEConnInfo& info) override {
    bool wasNewPairing = passkeyVisible;  // false when a bonded phone just re-encrypted
    passkeyVisible = false;
    if (!info.isEncrypted() || !info.isAuthenticated()) {
      Serial.println("[sec] link not authenticated, disconnecting");
      NimBLEDevice::getServer()->disconnect(info);
      return;
    }
    Serial.printf("[sec] secured: bonded=%d key=%u bytes\n", info.isBonded(), info.getSecKeySize());
    if (wasNewPairing) pairingOpenUntilMs = 0;  // one new phone per button press
  }
};

class ConfigCallbacks : public NimBLECharacteristicCallbacks {
  void onWrite(NimBLECharacteristic* c, NimBLEConnInfo& info) override {
    NimBLEAttValue v = c->getValue();
    const uint8_t* d = v.data();
    Config next;
    bool ok = v.length() == 8 && d[0] == PROTOCOL_VERSION;
    if (ok) {
      next.mode = d[1];
      next.maxPowerW = getU16(d + 2);
      next.socMin = d[4];
      next.socMax = d[5];
      next.reportIntervalMs = getU16(d + 6);
      ok = validConfig(next);
    }
    if (ok) {
      config = next;
      Serial.printf("[cfg] mode=%u maxPower=%u soc=%u..%u interval=%u\n", config.mode, config.maxPowerW,
                    config.socMin, config.socMax, config.reportIntervalMs);
    } else {
      // NimBLE-Arduino can't return an ATT error from onWrite, so restore the stored value.
      // The app reads back after every write and reports the mismatch to the installer.
      Serial.println("[cfg] rejected invalid config");
    }
    uint8_t out[8];
    encodeConfig(out);
    c->setValue(out, sizeof(out));
  }
};

class WifiProvisionCallbacks : public NimBLECharacteristicCallbacks {
  void onWrite(NimBLECharacteristic* c, NimBLEConnInfo& info) override {
    NimBLEAttValue v = c->getValue();
    String ssid, pass;
    if (parseWifiTlv(v.data(), v.length(), ssid, pass)) {
      startWifiJoin(ssid, pass);
    } else {
      wifiState = WIFI_FAILED;
      publishWifiStatus(true);
      Serial.println("[wifi] malformed provisioning payload");
    }
    uint8_t empty = 0;
    c->setValue(&empty, 0);  // write-only: don't leave credentials readable in the attribute
  }
};

class CommandCallbacks : public NimBLECharacteristicCallbacks {
  void onWrite(NimBLECharacteristic* c, NimBLEConnInfo& info) override {
    NimBLEAttValue v = c->getValue();
    if (v.length() < 1) return;
    const uint8_t* d = v.data();
    switch (d[0]) {
      case OP_CLEAR_FAULT:
        faultCode = FAULT_NONE;
        if (opState == FAULT) opState = IDLE;
        break;
      case OP_REBOOT:
        rebootRequested = true;  // after the write response has gone out
        break;
      case OP_IDENTIFY:
        identifyUntilMs = millis() + 5000;
        break;
#if ENABLE_DEMO_COMMANDS
      case OP_SIMULATE_FAULT:
        if (v.length() == 3) {
          faultCode = getU16(d + 1);
          opState = FAULT;
        }
        break;
#endif
      default:
        Serial.printf("[cmd] unknown opcode 0x%02X\n", d[0]);
    }
  }
};

// ---- Pairing button --------------------------------------------------------------------------
// Short press: open the pairing window. Hold 5 s: forget all bonded phones (e.g. a lost phone,
// or handing the unit to a new installer company).
static void pollPairButton(uint32_t now) {
  bool down = digitalRead(PAIR_BUTTON_PIN) == LOW;
  if (down && buttonDownAtMs == 0) {
    buttonDownAtMs = now;
    forgetDone = false;
  } else if (down && !forgetDone && now - buttonDownAtMs >= FORGET_HOLD_MS) {
    forgetDone = true;
    pairingOpenUntilMs = 0;
    NimBLEServer* server = NimBLEDevice::getServer();
    for (uint16_t h : server->getPeerDevices()) server->disconnect(h);
    delay(200);  // let the disconnects finish: a bond in use by a live link can't be deleted
    NimBLEDevice::deleteAllBonds();
    Serial.println("[sec] all bonds deleted");
  } else if (!down && buttonDownAtMs != 0) {
    uint32_t held = now - buttonDownAtMs;
    buttonDownAtMs = 0;
    if (held >= 50 && !forgetDone) {  // 50 ms debounce
      pairingOpenUntilMs = now + PAIRING_WINDOW_MS;
      if (pairingOpenUntilMs == 0) pairingOpenUntilMs = 1;
      Serial.println("[sec] pairing window open for 120 s");
    }
  }
}

// Drops every link that is not encrypted yet, i.e. the phone whose pairing we just refused.
static void enforcePairingRejection() {
  if (!rejectPairing) return;
  rejectPairing = false;
  NimBLEServer* server = NimBLEDevice::getServer();
  for (uint16_t h : server->getPeerDevices()) {
    if (!server->getPeerInfoByHandle(h).isEncrypted()) server->disconnect(h);
  }
}

// ---- OLED status screen ------------------------------------------------------------------------
#if HAS_OLED
static const char* stateLabel() {
  switch (opState) {
    case CHARGING: return "Charging";
    case DISCHARGING: return "Discharging";
    case FAULT: return "FAULT";
    default: return "Idle";
  }
}

static const char* wifiLabel() {
  switch (wifiState) {
    case WIFI_CONNECTING: return "joining";
    case WIFI_CONNECTED: return "connected";
    case WIFI_FAILED: return "failed";
    default: return "not set";
  }
}

static void setupOled() {
  Wire.begin(OLED_SDA, OLED_SCL);
  Wire.beginTransmission(OLED_ADDR);
  if (Wire.endTransmission() != 0) {  // nothing answered at 0x3C: board has no display
    Serial.println("[oled] not found, running without display");
    return;
  }
  oledReady = oled.begin(SSD1306_SWITCHCAPVCC, OLED_ADDR);
  if (!oledReady) Serial.println("[oled] init failed");
}

// Redraws at most 4 times a second. Identify inverts the screen in step with the LED.
static void drawOled(uint32_t now, bool connected, bool identifying) {
  if (!oledReady || now - lastDrawMs < 250) return;
  lastDrawMs = now;
  oled.clearDisplay();
  oled.setTextColor(SSD1306_WHITE);

  if (passkeyVisible) {  // pairing in progress: the code is the only thing on screen
    oled.setTextSize(1);
    oled.setCursor(0, 0);
    oled.print("Pairing code");
    oled.setTextSize(3);
    oled.setCursor(10, 24);
    oled.printf("%06lu", (unsigned long)displayedPasskey);
    oled.invertDisplay(false);
    oled.display();
    return;
  }

  oled.setTextSize(1);
  oled.setCursor(0, 0);
  oled.print(bleName);
  oled.setCursor(128 - 6 * 9, 0);
  oled.print(connected ? "connected" : "advertis.");
  oled.drawFastHLine(0, 10, 128, SSD1306_WHITE);

  oled.setTextSize(2);
  oled.setCursor(0, 16);
  oled.printf("%3d%%", constrain((int)soc, 0, 100));
  oled.setTextSize(1);
  oled.setCursor(56, 16);
  oled.print(stateLabel());
  oled.setCursor(56, 26);
  oled.printf("%+.2f kW", voltage * current / 1000.0);

  oled.setCursor(0, 40);
  oled.printf("%.1f V  %+.1f A", voltage, current);
  oled.setCursor(0, 54);
  if (pairingWindowOpen()) {
    oled.printf("Pairing open %lus", (unsigned long)((pairingOpenUntilMs - now) / 1000));
  } else if (faultCode != FAULT_NONE) {
    oled.printf("Fault 0x%04X", faultCode);
  } else {
    oled.printf("Wi-Fi: %s", wifiLabel());
  }

  oled.invertDisplay(identifying && (now / 100) % 2);
  oled.display();
}
#endif

// ---- Setup / loop ----------------------------------------------------------------------------
void setup() {
  Serial.begin(115200);
  pinMode(LED_BUILTIN, OUTPUT);
  pinMode(PAIR_BUTTON_PIN, INPUT_PULLUP);
  randomSeed(esp_random());
  // Keep provisioned Wi-Fi credentials in RAM only, so a demo board never stores a real passphrase in flash.
  WiFi.persistent(false);
#if HAS_OLED
  setupOled();
#endif

  // Unique name per board from the MAC, e.g. "FN-1A2B".
  uint64_t mac = ESP.getEfuseMac();
  char serial[16];
  snprintf(bleName, sizeof(bleName), "FN-%04X", (uint16_t)(mac >> 32));
  const char* name = bleName;
  snprintf(serial, sizeof(serial), "%012llX", mac);

  NimBLEDevice::init(name);
  NimBLEDevice::setMTU(185);
  // bonding = remember the phone, mitm = require passkey (no "Just Works"), sc = LE Secure Connections
  // (ECDH key exchange, so a sniffer that records the pairing still can't derive the key).
  NimBLEDevice::setSecurityAuth(true, true, true);
  NimBLEDevice::setSecurityIOCap(BLE_HS_IO_DISPLAY_ONLY);
  NimBLEServer* server = NimBLEDevice::createServer();
  server->setCallbacks(new ServerCallbacks());

  NimBLEService* svc = server->createService(SERVICE_UUID);
  // *_ENC + *_AUTHEN: the stack itself answers "insufficient authentication" to an unpaired phone,
  // before our callbacks run. The CCCDs (notification switches) inherit the read requirement.
  const uint16_t R = NIMBLE_PROPERTY::READ | NIMBLE_PROPERTY::READ_ENC | NIMBLE_PROPERTY::READ_AUTHEN;
  const uint16_t W = NIMBLE_PROPERTY::WRITE | NIMBLE_PROPERTY::WRITE_ENC | NIMBLE_PROPERTY::WRITE_AUTHEN;
  statusChar = svc->createCharacteristic(STATUS_UUID, R | NIMBLE_PROPERTY::NOTIFY);
  configChar = svc->createCharacteristic(CONFIG_UUID, R | W);
  NimBLECharacteristic* wifiProv = svc->createCharacteristic(WIFI_PROVISION_UUID, W);
  wifiStatusChar = svc->createCharacteristic(WIFI_STATUS_UUID, R | NIMBLE_PROPERTY::NOTIFY);
  NimBLECharacteristic* command = svc->createCharacteristic(COMMAND_UUID, W);

  configChar->setCallbacks(new ConfigCallbacks());
  wifiProv->setCallbacks(new WifiProvisionCallbacks());
  command->setCallbacks(new CommandCallbacks());

  uint8_t buf[16];
  encodeStatus(buf);
  statusChar->setValue(buf, 16);
  encodeConfig(buf);
  configChar->setValue(buf, 8);
  publishWifiStatus(false);
  svc->start();

  // Standard Device Information Service. Left readable without pairing on purpose: the app checks
  // model and firmware version before asking the installer to pair, and none of it is secret.
  NimBLEService* dis = server->createService("180A");
  dis->createCharacteristic("2A24", NIMBLE_PROPERTY::READ)->setValue(std::string(MODEL));
  dis->createCharacteristic("2A25", NIMBLE_PROPERTY::READ)->setValue(std::string(serial));
  dis->createCharacteristic("2A26", NIMBLE_PROPERTY::READ)->setValue(std::string(FIRMWARE));
  dis->start();

  // Flags (3) + 128-bit service UUID (18) + name (9) = 30 bytes: fits one legacy advertisement,
  // so phones that filter by UUID in hardware still see the name without a scan response.
  NimBLEAdvertising* adv = NimBLEDevice::getAdvertising();
  adv->addServiceUUID(SERVICE_UUID);
  adv->setName(std::string(name));
  adv->start();

  lastTickMs = millis();
  Serial.printf("[ble] advertising as %s (%d bonded phone(s))\n", name, NimBLEDevice::getNumBonds());
  Serial.println("[sec] press BOOT to allow a new phone to pair, hold 5 s to forget all phones");
}

void loop() {
  uint32_t now = millis();

  if (now - lastTickMs >= config.reportIntervalMs) {
    updateBattery(now - lastTickMs);
    lastTickMs = now;
    sequence++;
    uint8_t buf[16];
    encodeStatus(buf);
    statusChar->setValue(buf, sizeof(buf));
    statusChar->notify();  // no-op when no client has subscribed
  }

  pollWifi();
  if (passkeyVisible && now - passkeyShownAtMs > PASSKEY_SHOW_MS) passkeyVisible = false;
  pollPairButton(now);
  enforcePairingRejection();
  if (pairingOpenUntilMs != 0 && !pairingWindowOpen()) {
    pairingOpenUntilMs = 0;
    Serial.println("[sec] pairing window closed");
  }

  // Identify: fast blink; pairing window: slow blink; otherwise LED on while connected.
  bool connected = NimBLEDevice::getServer()->getConnectedCount() > 0;
  bool identifying = now < identifyUntilMs;
  bool led = identifying ? (now / 100) % 2 : pairingWindowOpen() ? (now / 500) % 2 : connected;
  digitalWrite(LED_BUILTIN, led);
#if HAS_OLED
  drawOled(now, connected, identifying);
#endif

  if (rebootRequested) {
    delay(200);
    ESP.restart();
  }
  delay(10);
}
