// MTNaviogon: приём кадров и уведомлений по Wi-Fi.
// Вывод на экран (драйвер ST77916 + LVGL) берётся из старого проекта: chronosbridge/firmware.
// Здесь функции drawJpeg() и showNotification() оставлены заглушками.
#include <Arduino.h>
#include <WiFi.h>
#include <TJpg_Decoder.h>
#include "config.h"

static WiFiServer server(PORT);
static WiFiClient client;
static uint8_t* buf;                 // буфер под один пакет (PSRAM)
static const size_t BUF_SIZE = 96 * 1024;

static bool readFully(uint8_t* dst, size_t n) {
  uint32_t t = millis();
  while (n > 0) {
    if (!client.connected()) return false;
    int got = client.read(dst, n);
    if (got > 0) { dst += got; n -= got; t = millis(); }
    else if (millis() - t > 3000) return false;
    else delay(1);
  }
  return true;
}

// Блок декодированного JPEG (RGB565) -> экран. Подключить к драйверу дисплея.
static bool onBlock(int16_t x, int16_t y, uint16_t w, uint16_t h, uint16_t* bitmap) {
  // TODO: lcd_draw_bitmap(x, y, x + w, y + h, bitmap);
  return true;
}

static void showNotification(const char* app, const char* title, const char* text) {
  Serial.printf("notify: %s | %s | %s\n", app, title, text);  // TODO: LVGL
}

static void handlePacket(uint8_t type, uint32_t len) {
  if (type == 1) {
    TJpgDec.drawJpg(0, 0, buf, len);
  } else if (type == 2) {
    buf[len] = 0;
    const char* app = (const char*)buf;
    const char* title = app + strlen(app) + 1;
    if (title > (const char*)buf + len) title = "";
    const char* text = title + strlen(title) + 1;
    if (text > (const char*)buf + len) text = "";
    showNotification(app, title, text);
  } else if (type == 3) {
    const uint8_t pong[9] = {'M','T','N','V',3,0,0,0,0};
    client.write(pong, sizeof(pong));
  } else if (type == 4) {
    Serial.println("stream stopped");  // TODO: вернуть экран часов
  }
}

void setup() {
  Serial.begin(115200);
  buf = (uint8_t*)ps_malloc(BUF_SIZE);
  TJpgDec.setJpgScale(1);
  TJpgDec.setSwapBytes(true);
  TJpgDec.setCallback(onBlock);
  WiFi.mode(WIFI_STA);
  WiFi.setSleep(false);
  WiFi.begin(WIFI_SSID, WIFI_PASS);
  while (WiFi.status() != WL_CONNECTED) delay(300);
  Serial.printf("IP: %s\n", WiFi.localIP().toString().c_str());  // TODO: показать на экране
  server.begin();
  server.setNoDelay(true);
}

void loop() {
  if (!client || !client.connected()) {
    client = server.available();
    delay(20);
    return;
  }
  uint8_t h[9];
  if (client.available() < 9) { delay(1); return; }
  if (!readFully(h, 9) || h[0] != 'M' || h[1] != 'T' || h[2] != 'N' || h[3] != 'V') { client.stop(); return; }
  uint32_t len = h[5] | (h[6] << 8) | (h[7] << 16) | ((uint32_t)h[8] << 24);
  if (len >= BUF_SIZE) { client.stop(); return; }
  if (len && !readFully(buf, len)) { client.stop(); return; }
  handlePacket(h[4], len);
}
