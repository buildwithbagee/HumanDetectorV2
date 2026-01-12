/*
 * ESP32-CAM with RD-03E Sensor
 * - Provides camera frames via HTTP on request
 * - Reads distance sensor data via UART0 (GPIO3 RX, GPIO1 TX)
 * - Broadcasts sensor data + ESP32-CAM IP via UDP every 2 seconds when not receiving capture requests
 * 
 * Pin Connections (based on ESP32-CAM pinout):
 * - RD-03E RX -> ESP32-CAM GPIO1 (U0_TXD)
 * - RD-03E TX -> ESP32-CAM GPIO3 (U0_RXD)
 * - RD-03E VCC -> 5V
 * - RD-03E GND -> GND
 * 
 * Endpoints:
 * - GET / or GET /capture - Single camera frame
 */

#include "esp_camera.h"
#include <WiFi.h>
#include <WiFiUdp.h>
#include <WebServer.h>
#include <Preferences.h>

// ===== WiFi Configuration =====
const char* ap_ssid = "ESP32CAM-Setup";     // AP name
const char* ap_password = "12345678";       // AP password

// Stored WiFi credentials
String stored_ssid = "";
String stored_password = "";

// WiFi mode state
enum WiFiMode {
  MODE_AP,           // Access Point mode for provisioning
  MODE_CONNECTING,   // Attempting to connect to stored credentials
  MODE_CONNECTED     // Successfully connected to WiFi
};
WiFiMode currentMode = MODE_AP;
Preferences preferences;

// ===== UDP Configuration =====
WiFiUDP udp;
WiFiUDP udpLog;  // Separate UDP instance for logging
WiFiUDP udpCredentials;  // UDP instance for receiving credentials from app
IPAddress broadcastIP(255, 255, 255, 255);  // Broadcast to all devices on network
const int udpPort = 12345;
const int udpLogPort = 13131;  // Port for serial log broadcasting
const int udpCredPort = 12346;  // Port for receiving WiFi credentials from app
unsigned long lastCaptureRequestTime = 0;
unsigned long lastUdpSendTime = 0;
const unsigned long captureTimeout = 5000;  // 5 seconds - if no capture request, start broadcasting
const unsigned long udpSendInterval = 2000; // 2 seconds - broadcast interval
bool wifiConnected = false;  // Track WiFi connection status for logging

// ===== Camera Configuration (AI-Thinker ESP32-CAM) =====
#define PWDN_GPIO_NUM     32
#define RESET_GPIO_NUM    -1
#define XCLK_GPIO_NUM      0
#define SIOD_GPIO_NUM     26
#define SIOC_GPIO_NUM     27
#define Y9_GPIO_NUM       35
#define Y8_GPIO_NUM       34
#define Y7_GPIO_NUM       39
#define Y6_GPIO_NUM       36
#define Y5_GPIO_NUM       21
#define Y4_GPIO_NUM       19
#define Y3_GPIO_NUM       18
#define Y2_GPIO_NUM        5
#define VSYNC_GPIO_NUM    25
#define HREF_GPIO_NUM     23
#define PCLK_GPIO_NUM     22

// ===== RD-03E Sensor Configuration =====
// Using UART0 (Serial) - GPIO3 (RX), GPIO1 (TX)
// Note: This shares with USB serial, but ESP32-CAM doesn't have USB
uint8_t RX_BUF[64] = {0};  
uint8_t RX_count = 0;      
uint8_t RX_temp;           
uint16_t range;
float currentDistance = 0.0; // Track current distance in meters
uint8_t currentGesture = 0x00; // Track current gesture
bool sensorDataValid = false; // Flag to indicate if we have valid sensor data

// ===== HTTP Server =====
WebServer server(80);

// ===== Custom Logging Functions =====
// These functions send logs ONLY via UDP to avoid interfering with sensor data on Serial
void logPrint(const char* message) {
  if (wifiConnected) {
    udpLog.beginPacket(broadcastIP, udpLogPort);
    udpLog.write((uint8_t*)message, strlen(message));
    udpLog.endPacket();
  }
}

void logPrintln(const char* message) {
  if (wifiConnected) {
    char buffer[512];
    snprintf(buffer, sizeof(buffer), "%s\n", message);
    udpLog.beginPacket(broadcastIP, udpLogPort);
    udpLog.write((uint8_t*)buffer, strlen(buffer));
    udpLog.endPacket();
  }
}

void logPrintf(const char* format, ...) {
  if (wifiConnected) {
    char buffer[512];
    va_list args;
    va_start(args, format);
    vsnprintf(buffer, sizeof(buffer), format, args);
    va_end(args);
    
    udpLog.beginPacket(broadcastIP, udpLogPort);
    udpLog.write((uint8_t*)buffer, strlen(buffer));
    udpLog.endPacket();
  }
}

void setup() {
  Serial.begin(256000);
  delay(1000);

  if (!initCamera()) {
    delay(5000);
    ESP.restart();
  }

  preferences.begin("wifi-creds", false);
  stored_ssid = preferences.getString("ssid", "");
  stored_password = preferences.getString("password", "");
  
  if (stored_ssid.length() > 0) {
    currentMode = MODE_CONNECTING;
    connectToStoredWiFi();
  } else {
    startAPMode();
  }
  
  setupWebServer();
  server.begin();
}

void loop() {
  server.handleClient();
  
  if (currentMode == MODE_AP) {
    handleCredentialsFromApp();
  }
  
  readSensorData();
  
  if (currentMode == MODE_CONNECTED) {
    if (WiFi.status() != WL_CONNECTED) {
      logPrintln("WiFi disconnected, restarting AP mode");
      startAPMode();
    } else {
      if (millis() - lastUdpSendTime >= udpSendInterval) {
        unsigned long timeSinceLastCapture = millis() - lastCaptureRequestTime;
        bool isIdle = (timeSinceLastCapture >= captureTimeout);
        sendDataViaUDP(isIdle);
        lastUdpSendTime = millis();
      }
    }
  }
}

// ===== Camera Initialization =====
bool initCamera() {
  camera_config_t config;
  config.ledc_channel = LEDC_CHANNEL_0;
  config.ledc_timer = LEDC_TIMER_0;
  config.pin_d0 = Y2_GPIO_NUM;
  config.pin_d1 = Y3_GPIO_NUM;
  config.pin_d2 = Y4_GPIO_NUM;
  config.pin_d3 = Y5_GPIO_NUM;
  config.pin_d4 = Y6_GPIO_NUM;
  config.pin_d5 = Y7_GPIO_NUM;
  config.pin_d6 = Y8_GPIO_NUM;
  config.pin_d7 = Y9_GPIO_NUM;
  config.pin_xclk = XCLK_GPIO_NUM;
  config.pin_pclk = PCLK_GPIO_NUM;
  config.pin_vsync = VSYNC_GPIO_NUM;
  config.pin_href = HREF_GPIO_NUM;
  config.pin_sscb_sda = SIOD_GPIO_NUM;
  config.pin_sscb_scl = SIOC_GPIO_NUM;
  config.pin_pwdn = PWDN_GPIO_NUM;
  config.pin_reset = RESET_GPIO_NUM;
  config.xclk_freq_hz = 20000000;
  config.pixel_format = PIXFORMAT_JPEG;

  // Init with high specs for quality
  if (psramFound()) {
    config.frame_size = FRAMESIZE_UXGA;  // 1600x1200
    config.jpeg_quality = 10;             // 0-63 lower means higher quality
    config.fb_count = 2;
  } else {
    config.frame_size = FRAMESIZE_SVGA;   // 800x600
    config.jpeg_quality = 12;
    config.fb_count = 1;
  }

  // Camera init
  esp_err_t err = esp_camera_init(&config);
  if (err != ESP_OK) {
    return false;
  }

  // Adjust sensor settings
  sensor_t * s = esp_camera_sensor_get();
  if (s != NULL) {
    s->set_framesize(s, FRAMESIZE_VGA); // 640x480 for better performance
  }

  return true;
}

// ===== Start AP Mode =====
void startAPMode() {
  WiFi.mode(WIFI_AP);
  WiFi.softAP(ap_ssid, ap_password);
  currentMode = MODE_AP;
  wifiConnected = false;
  
  IPAddress IP = WiFi.softAPIP();
  
  udpCredentials.begin(udpCredPort);
}

// ===== Handle Credentials from App via UDP =====
void handleCredentialsFromApp() {
  int packetSize = udpCredentials.parsePacket();
  if (packetSize) {
    char incomingPacket[256];
    int len = udpCredentials.read(incomingPacket, 255);
    if (len > 0) {
      incomingPacket[len] = 0;
    }
    
    String packet = String(incomingPacket);
    
    int ssidStart = packet.indexOf("ssid:");
    int passStart = packet.indexOf("pass:");
    
    if (ssidStart != -1 && passStart != -1) {
      ssidStart += 5;
      String receivedSSID = packet.substring(ssidStart, passStart);
      receivedSSID.trim();
      
      passStart += 5;
      String receivedPassword = packet.substring(passStart);
      receivedPassword.trim();
      
      if (receivedSSID.length() > 0) {
        stored_ssid = receivedSSID;
        stored_password = receivedPassword;
        
        preferences.putString("ssid", stored_ssid);
        preferences.putString("password", stored_password);
        
        udpCredentials.stop();
        
        delay(1000);
        ESP.restart();
      }
    }
  }
}

// ===== Connect to Stored WiFi =====
void connectToStoredWiFi() {
  WiFi.mode(WIFI_STA);
  WiFi.begin(stored_ssid.c_str(), stored_password.c_str());

  int attempts = 0;
  while (WiFi.status() != WL_CONNECTED && attempts < 20) {
    delay(500);
    attempts++;
  }

  if (WiFi.status() == WL_CONNECTED) {
    currentMode = MODE_CONNECTED;
    wifiConnected = true;
    delay(100);
    logPrintln("\nWiFi connected!");
    logPrint("IP Address: ");
    logPrintln(WiFi.localIP().toString().c_str());
    logPrint("Broadcasting UDP to: ");
    logPrint(broadcastIP.toString().c_str());
    logPrint(":");
    logPrintf("%d\n", udpPort);
    logPrint("Logging UDP to port: ");
    logPrintf("%d\n", udpLogPort);
  } else {
    startAPMode();
  }
}

// ===== Setup Web Server =====
void setupWebServer() {
  server.on("/", HTTP_GET, []() {
    if (currentMode == MODE_AP) {
      String html = "<!DOCTYPE html><html><head><meta name='viewport' content='width=device-width, initial-scale=1'>";
      html += "<style>body{font-family:Arial;padding:20px;max-width:400px;margin:auto;}";
      html += "input{width:100%;padding:10px;margin:10px 0;box-sizing:border-box;}";
      html += "button{width:100%;padding:15px;background:#4CAF50;color:white;border:none;cursor:pointer;}";
      html += "button:hover{background:#45a049;}</style></head><body>";
      html += "<h2>ESP32-CAM WiFi Setup</h2>";
      html += "<form action='/connect' method='POST'>";
      html += "<label>WiFi SSID:</label><input type='text' name='ssid' required>";
      html += "<label>Password:</label><input type='password' name='password' required>";
      html += "<button type='submit'>Connect</button></form></body></html>";
      server.send(200, "text/html", html);
    } else {
      server.send(200, "text/plain", "ESP32-CAM is connected to WiFi");
    }
  });

  server.on("/connect", HTTP_POST, []() {
    if (server.hasArg("ssid") && server.hasArg("password")) {
      stored_ssid = server.arg("ssid");
      stored_password = server.arg("password");
      
      preferences.putString("ssid", stored_ssid);
      preferences.putString("password", stored_password);
      
      String html = "<!DOCTYPE html><html><head><meta http-equiv='refresh' content='10;url=/'>";
      html += "<style>body{font-family:Arial;padding:20px;text-align:center;}</style></head><body>";
      html += "<h2>Connecting to WiFi...</h2><p>Please wait while the device connects to your network.</p>";
      html += "<p>The device will restart in AP mode if connection fails.</p></body></html>";
      server.send(200, "text/html", html);
      
      delay(2000);
      ESP.restart();
    } else {
      server.send(400, "text/plain", "Missing SSID or Password");
    }
  });

  server.on("/capture", HTTP_GET, []() {
    if (currentMode == MODE_CONNECTED) {
      lastCaptureRequestTime = millis();
      sendCameraFrameWeb();
    } else {
      server.send(503, "text/plain", "Camera not available in AP mode");
    }
  });
  
  server.on("/reset", HTTP_GET, []() {
    preferences.clear();
    server.send(200, "text/plain", "WiFi credentials cleared. Restarting...");
    delay(2000);
    ESP.restart();
  });
}

// ===== Read RD-03E Sensor Data =====
void readSensorData() {
  // Check for data from Serial (UART0)
  while (Serial.available()) {
    RX_temp = Serial.read(); // Read a byte from Serial
    
    if (RX_count < sizeof(RX_BUF)) {  // Check FIRST
      RX_BUF[RX_count++] = RX_temp;  // Only write if safe
    }

    // Check if we have a valid packet (minimum 5 bytes needed)
    if (RX_count >= 5) {
      // Check for valid frame: AA + distance (2 bytes) + gesture (1 byte) + 55
      if (RX_BUF[0] == 0xAA && RX_BUF[RX_count - 1] == 0x55) {
        // Extract distance and gesture
        range = (RX_BUF[2] << 8) | RX_BUF[1]; // Combine distance bytes in little-endian format
        currentGesture = RX_BUF[3]; // Gesture information (1 byte)

        // Convert distance to meters
        currentDistance = range / 100.0; // Convert cm to meters
        sensorDataValid = true;

        // Output distance in meters and gesture for debugging
        logPrintf("[SENSOR] Distance: %.2f m, Gesture: 0x%02X\n", currentDistance, currentGesture);

        // Reset buffer and count after processing a packet
        memset(RX_BUF, 0x00, sizeof(RX_BUF));
        RX_count = 0;
      } else {
        // If we receive an unexpected byte, reset the buffer if full
        if (RX_count >= sizeof(RX_BUF)) {
          memset(RX_BUF, 0x00, sizeof(RX_BUF));
          RX_count = 0;
        }
      }
    }
  }
}

// ===== Send Single Camera Frame via WebServer =====
void sendCameraFrameWeb() {
  camera_fb_t * fb = esp_camera_fb_get();
  
  if (!fb) {
    server.send(500, "text/plain", "Camera capture failed");
    return;
  }

  server.sendHeader("Content-Disposition", "inline; filename=capture.jpg");
  server.send_P(200, "image/jpeg", (const char *)fb->buf, fb->len);
  
  esp_camera_fb_return(fb);
}

// ===== Send Sensor Data via UDP =====
// isIdle: true = send IP + sensor data, false = send only sensor data
void sendDataViaUDP(bool isIdle) {
  if (WiFi.status() != WL_CONNECTED) {
    logPrintln("[UDP] WiFi not connected!");
    return;
  }
  
  char udpBuffer[256];
  
  if (isIdle) {
    // Idle mode: send IP + sensor data
    if (sensorDataValid) {
      snprintf(udpBuffer, sizeof(udpBuffer),
               "{\"ip\":\"%s\",\"distance\":%.2f}",
               WiFi.localIP().toString().c_str(),
               currentDistance);
    } else {
      snprintf(udpBuffer, sizeof(udpBuffer),
               "{\"ip\":\"%s\",\"distance\":null}",
               WiFi.localIP().toString().c_str());
    }
    logPrintf("[UDP-IDLE] Sent: %s\n", udpBuffer);
  } else {
    // Active mode: send only sensor data
    if (sensorDataValid) {
      snprintf(udpBuffer, sizeof(udpBuffer),
               "{\"distance\":%.2f}",
               currentDistance);
    } else {
      snprintf(udpBuffer, sizeof(udpBuffer),
               "{\"distance\":null}");
    }
    logPrintf("[UDP-ACTIVE] Sent: %s\n", udpBuffer);
  }
  
  udp.beginPacket(broadcastIP, udpPort);
  udp.write((uint8_t*)udpBuffer, strlen(udpBuffer));
  int result = udp.endPacket();
  
  if (result != 1) {
    logPrintf("[UDP] Send failed (code: %d)\n", result);
  }
}
