/*
   MIT License

  Copyright (c) 2025 Felix Biego

  Permission is hereby granted, free of charge, to any person obtaining a copy
  of this software and associated documentation files (the "Software"), to deal
  in the Software without restriction, including without limitation the rights
  to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
  copies of the Software, and to permit persons to whom the Software is
  furnished to do so, subject to the following conditions:

  The above copyright notice and this permission notice shall be included in all
  copies or substantial portions of the Software.

  THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
  IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
  FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
  AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
  LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
  OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
  SOFTWARE.

  ______________  _____
  ___  __/___  /_ ___(_)_____ _______ _______
  __  /_  __  __ \__  / _  _ \__  __ `/_  __ \
  _  __/  _  /_/ /_  /  /  __/_  /_/ / / /_/ /
  /_/     /_.___/ /_/   \___/ _\__, /  \____/
                              /____/

*/

#include <Arduino.h>
#include <ChronosESP32.h>
#include <Preferences.h>
#include <cstdint>
#include <stdlib.h>
#include <timber.h>

#include "globals.hpp"
#include "lvgl_port.hpp"
#include "main.h"
#include "navio_ui.h"

ChronosESP32 watch("Chronos Navio"); // set the bluetooth name
Preferences prefs;
Navigation nav;

bool nav_active = false;
uint32_t nav_crc = 0xFFFFFFFF;
lv_image_dsc_t nav_icon_dsc;

ScreenTimeoutState screen_timeout;

static uint32_t physical_internal_ram_kb() {
#if defined(CONFIG_IDF_TARGET_ESP32)
  return 520;
#elif defined(CONFIG_IDF_TARGET_ESP32S2)
  return 320;
#elif defined(CONFIG_IDF_TARGET_ESP32S3)
  return 512;
#elif defined(CONFIG_IDF_TARGET_ESP32C2)
  return 272;
#elif defined(CONFIG_IDF_TARGET_ESP32C3)
  return 400;
#elif defined(CONFIG_IDF_TARGET_ESP32C6)
  return 512;
#elif defined(CONFIG_IDF_TARGET_ESP32H2)
  return 320;
#elif defined(CONFIG_IDF_TARGET_ESP32P4)
  return 768;
#else
  return 0;
#endif
}

static uint8_t language_map(uint8_t id) {
  switch (id) {
  case 0: // chinese
    return 9; 
  case 1: // english
    return 0;
  case 4: // portuguese
    return 1;
  case 5: // russian
    return 6;
  case 6: // ja
    return 10;
  case 7: // zh
    return 9;
  case 8: //de
    return 2;
  case 10: // th
    return 8;
  default:
    return 0;
  }
}

static uint8_t brightness_percent_to_level(int32_t value) {
  value = constrain(value, 0, 100);
  return (uint8_t)((value * 255) / 100);
}

static void set_screen_brightness_level(uint8_t value) {
#if BOARD_HAS_CUSTOM_BRIGHTNESS == 1
  board::set_brightness(value);
#else
  tft.setBrightness(value);
#endif
}

static void apply_screen_brightness() {
  if (!screen_timeout.awake) {
    set_screen_brightness_level(0);
    return;
  }

  set_screen_brightness_level(
      brightness_percent_to_level(navio_subject_get_screen_brightness()));
}

static void set_screen_awake(bool awake) {
  if (screen_timeout.awake == awake) {
    return;
  }

  screen_timeout.awake = awake;
  apply_screen_brightness();
}

static bool screen_is_awake() { return screen_timeout.awake; }

static void screen_activity(uint32_t extra_ms = 0) {
  screen_timeout.last_activity_ms = millis() + extra_ms;
  set_screen_awake(true);
}

static void set_screen_timeout(int32_t value) {
  screen_timeout.enabled = BOARD_ENABLE_SCREEN_TIMEOUT && value < 4;

  if (value <= 0) {
    screen_timeout.timeout_ms = 5000;
  } else if (value < 4) {
    screen_timeout.timeout_ms = 10000UL * (uint32_t)value;
  }

  screen_activity();
}

static void board_screen_input_task() {
  if (board::screen_toggle_requested()) {
    if (screen_is_awake()) {
      set_screen_awake(false);
    } else {
      screen_activity();
    }
    return;
  }

  if (board::wakeup_activity()) {
    screen_activity();
  }
}

static void screen_timeout_task() {
  if (!screen_timeout.enabled) {
    set_screen_awake(true);
    return;
  }

  if (nav.active) {
    screen_activity();
    return;
  }

  uint32_t elapsed = millis() - screen_timeout.last_activity_ms;
  if (screen_timeout.awake && elapsed >= screen_timeout.timeout_ms) {
    Timber.w("Screen timeout");
    set_screen_awake(false);
  }
}



// ---------------- Уведомления, иконки приложений и входящий звонок (добавлено) ----------------
// Положите notif_font.h в папку include/ проекта.
#include "notif_font.h"

#define NOTIF_SHOW_MS 6000
#define CALL_MAX_MS 60000

// Шрифты (DejaVu Sans, кириллица) создаются один раз через TinyTTF
static lv_font_t *f_title = nullptr; // жирный 24
static lv_font_t *f_text = nullptr;  // обычный 20
static lv_font_t *f_small = nullptr; // обычный 16
static lv_font_t *f_call = nullptr;  // жирный 34

static void notif_init_fonts() {
  if (f_title) {
    return;
  }
  f_title = lv_tiny_ttf_create_data(notif_font_bold_ttf, notif_font_bold_ttf_size, 24);
  f_text = lv_tiny_ttf_create_data(notif_font_ttf, notif_font_ttf_size, 20);
  f_small = lv_tiny_ttf_create_data(notif_font_ttf, notif_font_ttf_size, 16);
  f_call = lv_tiny_ttf_create_data(notif_font_bold_ttf, notif_font_bold_ttf_size, 34);
}

// Данные, которые BLE-задача передаёт в основной цикл (LVGL из BLE-задачи не трогаем)
static char notif_title[64];
static char notif_text[200];
static char notif_app[32];
static char notif_time[8];
static int notif_icon = 0x03;
static volatile bool notif_pending = false;

static char call_number[96]; // "Имя\nномер" или просто номер
static volatile uint8_t call_cmd = 0; // 0 - ничего, 1 - показать, 2 - скрыть
static portMUX_TYPE notif_mux = portMUX_INITIALIZER_UNLOCKED;

// копирование в фиксированный буфер без разрыва UTF-8 символа
static void copy_utf8(char *dst, size_t cap, const String &src) {
  size_t n = src.length() < cap - 1 ? src.length() : cap - 1;
  while (n > 0 && n < src.length() && (((uint8_t)src[n]) & 0xC0) == 0x80) {
    n--;
  }
  memcpy(dst, src.c_str(), n);
  dst[n] = 0;
}

void notificationCallback(Notification n) {
  portENTER_CRITICAL(&notif_mux);
  copy_utf8(notif_title, sizeof(notif_title), n.title);
  copy_utf8(notif_text, sizeof(notif_text), n.message);
  copy_utf8(notif_app, sizeof(notif_app), n.app);
  copy_utf8(notif_time, sizeof(notif_time), n.time);
  notif_icon = n.icon;
  notif_pending = true;
  portEXIT_CRITICAL(&notif_mux);
}

// Звонок: state=true - входящий (message = номер), false - отмена
void ringerCallback(String number, bool state) {
  portENTER_CRITICAL(&notif_mux);
  copy_utf8(call_number, sizeof(call_number), number);
  call_cmd = state ? 1 : 2;
  portEXIT_CRITICAL(&notif_mux);
}

// ---- значки приложений: цветной круг + символ (id берётся из таблицы ChronosESP32::appName) ----
struct BadgeStyle {
  uint8_t id;
  uint32_t color;
  const char *glyph;
  bool dark_text;
};

static const BadgeStyle BADGES[] = {
    {0x03, 0x2E9E5B, "\xE2\x9C\x89", false}, // Message  - конверт (запасной вариант)
    {0x01, 0x2ECC71, "\xE2\x98\x8E", false}, // звонок   - телефон
    {0x04, 0x607D8B, "\xE2\x9C\x89", false}, // Mail
    {0x07, 0x12B7F5, "Q", false},            // Tencent
    {0x08, 0x00AFF0, "S", false},            // Skype
    {0x09, 0x07C160, "W", false},            // WeChat
    {0x0A, 0x25D366, "W", false},            // WhatsApp
    {0x0B, 0xEA4335, "M", false},            // Gmail
    {0x0E, 0x06C755, "L", false},            // Line
    {0x0F, 0x000000, "X", false},            // Twitter / X
    {0x10, 0x1877F2, "f", false},            // Facebook
    {0x11, 0x0084FF, "m", false},            // Messenger
    {0x12, 0xE1306C, "I", false},            // Instagram
    {0x13, 0xE6162D, "W", false},            // Weibo
    {0x14, 0xFEE500, "K", true},             // KakaoTalk
    {0x16, 0x7360F2, "V", false},            // Viber
    {0x17, 0x0077FF, "VK", false},           // VKontakte
    {0x18, 0x2AABEE, "T", false},            // Telegram
    {0x1B, 0x3296FA, "D", false},            // DingTalk
    {0x20, 0x128C7E, "W", false},            // WhatsApp Business
};

static const BadgeStyle &badge_for(int id) {
  for (const BadgeStyle &b : BADGES) {
    if (b.id == id) {
      return b;
    }
  }
  return BADGES[0];
}

static void make_plain(lv_obj_t *o) {
  lv_obj_set_style_bg_opa(o, LV_OPA_TRANSP, 0);
  lv_obj_set_style_border_width(o, 0, 0);
  lv_obj_set_style_pad_all(o, 0, 0);
  lv_obj_remove_flag(o, LV_OBJ_FLAG_SCROLLABLE);
}

static lv_obj_t *badge_create(lv_obj_t *parent, int size, lv_font_t *font) {
  lv_obj_t *o = lv_obj_create(parent);
  lv_obj_set_size(o, size, size);
  lv_obj_set_style_radius(o, LV_RADIUS_CIRCLE, 0);
  lv_obj_set_style_pad_all(o, 0, 0);
  lv_obj_set_style_border_color(o, lv_color_white(), 0);
  lv_obj_remove_flag(o, LV_OBJ_FLAG_SCROLLABLE);
  lv_obj_t *l = lv_label_create(o);
  if (font) {
    lv_obj_set_style_text_font(l, font, 0);
  }
  lv_obj_center(l);
  return o;
}

static void badge_apply(lv_obj_t *badge, int id) {
  const BadgeStyle &b = badge_for(id);
  lv_obj_t *l = lv_obj_get_child(badge, 0);
  lv_obj_set_style_bg_color(badge, lv_color_hex(b.color), 0);
  lv_obj_set_style_border_width(badge, id == 0x0F ? 1 : 0, 0); // чёрный значок X обводим белым
  lv_label_set_text(l, b.glyph);
  lv_obj_set_style_text_color(l, b.dark_text ? lv_color_black() : lv_color_white(), 0);
}

static lv_obj_t *make_label(lv_obj_t *parent, lv_font_t *font, uint32_t color) {
  lv_obj_t *l = lv_label_create(parent);
  lv_obj_set_width(l, lv_pct(100));
  lv_obj_set_style_text_color(l, lv_color_hex(color), 0);
  if (font) {
    lv_obj_set_style_text_font(l, font, 0);
  }
  return l;
}

// ---- окно уведомления ----
static lv_obj_t *notif_box = nullptr;
static lv_obj_t *notif_badge = nullptr;
static lv_obj_t *notif_title_lbl = nullptr;
static lv_obj_t *notif_meta_lbl = nullptr;
static lv_obj_t *notif_text_lbl = nullptr;
static lv_timer_t *notif_timer = nullptr;

static void notif_hide() {
  if (notif_box) {
    lv_obj_add_flag(notif_box, LV_OBJ_FLAG_HIDDEN);
  }
  if (notif_timer) {
    lv_timer_pause(notif_timer);
  }
}
static void notif_timer_cb(lv_timer_t *) { notif_hide(); }
static void notif_click_cb(lv_event_t *) { notif_hide(); }

static void notif_build() {
  notif_init_fonts();
  notif_box = lv_obj_create(lv_layer_top());
  lv_obj_set_width(notif_box, lv_pct(78)); // уже экрана: на круглом дисплее углы не обрежутся
  lv_obj_set_height(notif_box, LV_SIZE_CONTENT);
  lv_obj_align(notif_box, LV_ALIGN_CENTER, 0, 0);
  lv_obj_set_style_bg_color(notif_box, lv_color_black(), 0);
  lv_obj_set_style_bg_opa(notif_box, LV_OPA_90, 0);
  lv_obj_set_style_border_color(notif_box, lv_color_white(), 0);
  lv_obj_set_style_border_width(notif_box, 1, 0);
  lv_obj_set_style_radius(notif_box, 16, 0);
  lv_obj_set_style_pad_all(notif_box, 12, 0);
  lv_obj_set_style_pad_row(notif_box, 8, 0);
  lv_obj_set_flex_flow(notif_box, LV_FLEX_FLOW_COLUMN);
  lv_obj_remove_flag(notif_box, LV_OBJ_FLAG_SCROLLABLE);
  lv_obj_add_event_cb(notif_box, notif_click_cb, LV_EVENT_CLICKED, nullptr);

  // шапка: значок | заголовок + «приложение · время»
  lv_obj_t *head = lv_obj_create(notif_box);
  make_plain(head);
  lv_obj_set_width(head, lv_pct(100));
  lv_obj_set_height(head, LV_SIZE_CONTENT);
  lv_obj_set_flex_flow(head, LV_FLEX_FLOW_ROW);
  lv_obj_set_flex_align(head, LV_FLEX_ALIGN_START, LV_FLEX_ALIGN_CENTER, LV_FLEX_ALIGN_CENTER);
  lv_obj_set_style_pad_column(head, 10, 0);

  notif_badge = badge_create(head, 44, f_title);

  lv_obj_t *col = lv_obj_create(head);
  make_plain(col);
  lv_obj_set_height(col, LV_SIZE_CONTENT);
  lv_obj_set_flex_grow(col, 1);
  lv_obj_set_flex_flow(col, LV_FLEX_FLOW_COLUMN);
  notif_title_lbl = make_label(col, f_title, 0xFFFFFF);
  notif_meta_lbl = make_label(col, f_small, 0xAAAAAA);

  notif_text_lbl = make_label(notif_box, f_text, 0xFFFFFF);

  notif_timer = lv_timer_create(notif_timer_cb, NOTIF_SHOW_MS, nullptr);
  lv_timer_pause(notif_timer);
}

static void notif_show(int icon, const char *title, const char *app, const char *tm, const char *text) {
  if (!notif_box) {
    notif_build();
  }
  badge_apply(notif_badge, icon);
  lv_label_set_text(notif_title_lbl, title[0] ? title : app);
  char meta[64];
  if (tm[0]) {
    snprintf(meta, sizeof(meta), "%s \xC2\xB7 %s", app, tm); // «приложение · 12:34»
  } else {
    snprintf(meta, sizeof(meta), "%s", app);
  }
  lv_label_set_text(notif_meta_lbl, meta);
  lv_label_set_text(notif_text_lbl, text);
  lv_obj_remove_flag(notif_box, LV_OBJ_FLAG_HIDDEN);
  lv_obj_move_foreground(notif_box);
  lv_timer_reset(notif_timer);
  lv_timer_resume(notif_timer);
}

// ---- экран входящего звонка с номером ----
static lv_obj_t *call_box = nullptr;
static lv_obj_t *call_badge = nullptr;
static lv_obj_t *call_number_lbl = nullptr; // имя контакта или номер
static lv_obj_t *call_sub_lbl = nullptr;    // номер под именем
static lv_timer_t *call_timer = nullptr;
static bool call_visible = false;

static void call_hide() {
  call_visible = false;
  if (call_box) {
    lv_obj_add_flag(call_box, LV_OBJ_FLAG_HIDDEN);
  }
  if (call_timer) {
    lv_timer_pause(call_timer);
  }
}
static void call_timer_cb(lv_timer_t *) { call_hide(); } // страховка: если пакет отмены потерялся
static void call_click_cb(lv_event_t *) { call_hide(); }

static void call_build() {
  notif_init_fonts();
  call_box = lv_obj_create(lv_layer_top());
  lv_obj_set_width(call_box, lv_pct(84));
  lv_obj_set_height(call_box, LV_SIZE_CONTENT);
  lv_obj_align(call_box, LV_ALIGN_CENTER, 0, 0);
  lv_obj_set_style_bg_color(call_box, lv_color_black(), 0);
  lv_obj_set_style_bg_opa(call_box, LV_OPA_COVER, 0);
  lv_obj_set_style_border_color(call_box, lv_color_hex(0x2ECC71), 0);
  lv_obj_set_style_border_width(call_box, 2, 0);
  lv_obj_set_style_radius(call_box, 24, 0);
  lv_obj_set_style_pad_all(call_box, 16, 0);
  lv_obj_set_style_pad_row(call_box, 10, 0);
  lv_obj_set_flex_flow(call_box, LV_FLEX_FLOW_COLUMN);
  lv_obj_set_flex_align(call_box, LV_FLEX_ALIGN_START, LV_FLEX_ALIGN_CENTER, LV_FLEX_ALIGN_CENTER);
  lv_obj_remove_flag(call_box, LV_OBJ_FLAG_SCROLLABLE);
  lv_obj_add_event_cb(call_box, call_click_cb, LV_EVENT_CLICKED, nullptr);

  call_badge = badge_create(call_box, 64, f_call);
  badge_apply(call_badge, 0x01);

  lv_obj_t *cap = make_label(call_box, f_text, 0xAAAAAA);
  lv_label_set_text(cap, "\xD0\x92\xD1\x85\xD0\xBE\xD0\xB4\xD1\x8F\xD1\x89\xD0\xB8\xD0\xB9 \xD0\xB2\xD1\x8B\xD0\xB7\xD0\xBE\xD0\xB2"); // «Входящий вызов»
  lv_obj_set_style_text_align(cap, LV_TEXT_ALIGN_CENTER, 0);

  call_number_lbl = make_label(call_box, f_call, 0xFFFFFF);
  lv_obj_set_style_text_align(call_number_lbl, LV_TEXT_ALIGN_CENTER, 0);

  call_sub_lbl = make_label(call_box, f_text, 0xAAAAAA);
  lv_obj_set_style_text_align(call_sub_lbl, LV_TEXT_ALIGN_CENTER, 0);
  lv_obj_add_flag(call_sub_lbl, LV_OBJ_FLAG_HIDDEN);

  call_timer = lv_timer_create(call_timer_cb, CALL_MAX_MS, nullptr);
  lv_timer_pause(call_timer);
}

static void call_show(const char *number) {
  if (!call_box) {
    call_build();
  }
  notif_hide(); // уведомление не должно перекрывать звонок
  // Телефон присылает "Имя\nномер" (если номер есть в контактах) или просто номер
  const char *nl = strchr(number, '\n');
  if (nl) {
    char first[sizeof(call_number)];
    size_t n = (size_t)(nl - number);
    if (n > sizeof(first) - 1) {
      n = sizeof(first) - 1;
    }
    memcpy(first, number, n);
    first[n] = 0;
    lv_label_set_text(call_number_lbl, first[0] ? first : "?");
    lv_label_set_text(call_sub_lbl, nl + 1);
    lv_obj_remove_flag(call_sub_lbl, LV_OBJ_FLAG_HIDDEN);
  } else {
    lv_label_set_text(call_number_lbl, number[0] ? number : "?");
    lv_obj_add_flag(call_sub_lbl, LV_OBJ_FLAG_HIDDEN);
  }
  lv_obj_remove_flag(call_box, LV_OBJ_FLAG_HIDDEN);
  lv_obj_move_foreground(call_box);
  lv_timer_reset(call_timer);
  lv_timer_resume(call_timer);
  call_visible = true;
}

// Вызывать из loop() — там же, где lv_timer_handler(), в том же потоке.
static void notif_task() {
  uint8_t cmd;
  char num[sizeof(call_number)];
  portENTER_CRITICAL(&notif_mux);
  cmd = call_cmd;
  call_cmd = 0;
  memcpy(num, call_number, sizeof(num));
  portEXIT_CRITICAL(&notif_mux);

  if (cmd == 1) {
    screen_activity(); // разбудить экран
    call_show(num);
  } else if (cmd == 2) {
    call_hide();
  }
  if (call_visible) {
    screen_activity(); // пока звонок, экран не гасим
  }

  if (!notif_pending) {
    return;
  }
  char t[sizeof(notif_title)];
  char m[sizeof(notif_text)];
  char a[sizeof(notif_app)];
  char tm[sizeof(notif_time)];
  int icon;
  portENTER_CRITICAL(&notif_mux);
  memcpy(t, notif_title, sizeof(t));
  memcpy(m, notif_text, sizeof(m));
  memcpy(a, notif_app, sizeof(a));
  memcpy(tm, notif_time, sizeof(tm));
  icon = notif_icon;
  notif_pending = false;
  portEXIT_CRITICAL(&notif_mux);

  if (call_visible) {
    return; // во время звонка уведомления не показываем
  }
  screen_activity();
  notif_show(icon, t, a, tm, m);
}
// ---------------- конец блока ----------------

// ---------------- Мини-карта (добавлено) ----------------
// Телефон шлёт векторные кадры (opcode 0xD1, см. README): дороги в координатах экрана 360x360,
// направление движения - вверх, пользователь в точке (MAP_USER_X, MAP_USER_Y).
#define MAP_BASE 360.0f
#define MAP_USER_X 180
#define MAP_USER_Y 230
#define MAP_TIMEOUT_MS 6000
#define MAP_MAX_POLY 128
#define MAP_MAX_PTS 900

struct MapBuf {
  uint16_t npoly;
  uint16_t npts;
  uint8_t cls[MAP_MAX_POLY];
  uint16_t first[MAP_MAX_POLY];
  uint8_t cnt[MAP_MAX_POLY];
  int16_t x[MAP_MAX_PTS];
  int16_t y[MAP_MAX_PTS];
};

static MapBuf map_buf[2];
static volatile uint8_t map_front = 0;   // кадр, который рисует LVGL
static volatile bool map_ready = false;  // в запасном буфере собран новый кадр
static volatile uint32_t map_last_ms = 0; // 0 - карта выключена
static MapBuf *map_asm = nullptr;        // кадр, который сейчас собирается (только BLE-задача)
static uint8_t map_asm_id = 0;
static uint8_t map_asm_count = 0;
static uint8_t map_asm_got = 0;

// MAP-PARSER-BEGIN
// Вызывается из BLE-задачи для каждого собранного пакета. LVGL здесь не трогаем.
void mapDataCallback(uint8_t *d, int len) {
  if (len < 10 || d[0] != 0xAB || d[3] != 0xFE || d[4] != 0xD1) {
    return;
  }
  uint8_t mode = d[5];
  if (mode == 0) {
    map_last_ms = 0;
    map_asm = nullptr;
    return;
  }
  uint8_t id = d[6], idx = d[7], cnt = d[8];

  if (idx == 0) {
    // начало нового кадра: сбросить готовый-но-не-показанный и писать в запасной буфер
    portENTER_CRITICAL(&notif_mux);
    map_ready = false;
    map_asm = &map_buf[1 - map_front];
    portEXIT_CRITICAL(&notif_mux);
    map_asm->npoly = 0;
    map_asm->npts = 0;
    map_asm_id = id;
    map_asm_count = cnt;
    map_asm_got = 0;
  } else if (map_asm == nullptr || id != map_asm_id) {
    return; // начало кадра потеряно, ждём следующий
  }

  MapBuf *b = map_asm;
  int end = d[1] * 256 + d[2] + 3;
  if (end > len) {
    end = len;
  }
  int i = 10;
  while (i + 6 <= end) {
    uint8_t c = d[i];
    uint8_t n = d[i + 1];
    if (n < 1) {
      break;
    }
    int need = 6 + (n - 1) * 2;
    if (i + need > end) {
      break;
    }
    if (b->npoly >= MAP_MAX_POLY || b->npts + n > MAP_MAX_PTS) {
      break;
    }
    int16_t x = (int16_t)((d[i + 2] << 8) | d[i + 3]);
    int16_t y = (int16_t)((d[i + 4] << 8) | d[i + 5]);
    uint16_t p = b->npts;
    b->cls[b->npoly] = c;
    b->first[b->npoly] = p;
    b->cnt[b->npoly] = n;
    b->npoly++;
    b->x[p] = x;
    b->y[p] = y;
    for (int k = 1; k < n; k++) {
      x += (int8_t)d[i + 6 + (k - 1) * 2];
      y += (int8_t)d[i + 7 + (k - 1) * 2];
      b->x[p + k] = x;
      b->y[p + k] = y;
    }
    b->npts = p + n;
    i += need;
  }

  map_asm_got++;
  if (map_asm_got >= map_asm_count) {
    portENTER_CRITICAL(&notif_mux);
    map_ready = true;
    map_last_ms = millis();
    map_asm = nullptr;
    portEXIT_CRITICAL(&notif_mux);
    Serial.printf("map frame: %u polylines, %u points\n", b->npoly, b->npts);
  }
}
// MAP-PARSER-END

static lv_obj_t *map_obj = nullptr;
static bool map_shown = false;

static void map_draw_cb(lv_event_t *e) {
  lv_layer_t *layer = lv_event_get_layer(e);
  lv_area_t a;
  lv_obj_get_coords(map_obj, &a);
  float sc = (float)(a.x2 - a.x1 + 1) / MAP_BASE;
  const MapBuf *m = &map_buf[map_front];

  static const uint32_t col[3] = {0x4A4F57, 0x7C8590, 0xC9A23B}; // обычные, средние, главные
  static const float wid[3] = {2.0f, 3.0f, 4.0f};

  lv_draw_line_dsc_t d;
  lv_draw_line_dsc_init(&d);
  d.opa = LV_OPA_80;
  d.round_start = 1;
  d.round_end = 1;
  for (int c = 0; c < 3; c++) {
    d.color = lv_color_hex(col[c]);
    int w = (int)(wid[c] * sc + 0.5f);
    d.width = w < 1 ? 1 : w;
    for (uint16_t k = 0; k < m->npoly; k++) {
      if (m->cls[k] != c) {
        continue;
      }
      uint16_t p = m->first[k];
      for (uint8_t j = 0; j + 1 < m->cnt[k]; j++) {
        d.p1.x = (lv_value_precise_t)(a.x1 + m->x[p + j] * sc);
        d.p1.y = (lv_value_precise_t)(a.y1 + m->y[p + j] * sc);
        d.p2.x = (lv_value_precise_t)(a.x1 + m->x[p + j + 1] * sc);
        d.p2.y = (lv_value_precise_t)(a.y1 + m->y[p + j + 1] * sc);
        lv_draw_line(layer, &d);
      }
    }
  }

  // Позиция: голубая стрелка вверх с тёмной вырезкой
  float ux = a.x1 + MAP_USER_X * sc;
  float uy = a.y1 + MAP_USER_Y * sc;
  lv_draw_triangle_dsc_t t;
  lv_draw_triangle_dsc_init(&t);
  t.opa = LV_OPA_COVER;
  t.color = lv_color_hex(0x00C8FF);
  t.p[0].x = (lv_value_precise_t)ux;
  t.p[0].y = (lv_value_precise_t)(uy - 16 * sc);
  t.p[1].x = (lv_value_precise_t)(ux - 11 * sc);
  t.p[1].y = (lv_value_precise_t)(uy + 12 * sc);
  t.p[2].x = (lv_value_precise_t)(ux + 11 * sc);
  t.p[2].y = (lv_value_precise_t)(uy + 12 * sc);
  lv_draw_triangle(layer, &t);
  t.color = lv_color_black();
  t.p[0].y = (lv_value_precise_t)(uy + 2 * sc);
  t.p[1].x = (lv_value_precise_t)(ux - 6 * sc);
  t.p[1].y = (lv_value_precise_t)(uy + 12 * sc);
  t.p[2].x = (lv_value_precise_t)(ux + 6 * sc);
  t.p[2].y = (lv_value_precise_t)(uy + 12 * sc);
  lv_draw_triangle(layer, &t);
}

static void map_create() {
  map_obj = lv_obj_create(lv_layer_top());
  lv_obj_remove_style_all(map_obj);
  lv_obj_set_size(map_obj, lv_pct(100), lv_pct(100));
  lv_obj_set_pos(map_obj, 0, 0);
  lv_obj_remove_flag(map_obj, LV_OBJ_FLAG_CLICKABLE); // касания проходят к экрану под картой
  lv_obj_remove_flag(map_obj, LV_OBJ_FLAG_SCROLLABLE);
  lv_obj_add_flag(map_obj, LV_OBJ_FLAG_HIDDEN);
  lv_obj_add_event_cb(map_obj, map_draw_cb, LV_EVENT_DRAW_MAIN, nullptr);
  lv_obj_move_background(map_obj); // уведомления и звонок рисуются поверх карты
}

// Вызывать из loop() рядом с lv_timer_handler(): здесь меняем буферы и показываем/прячем карту.
static void map_task() {
  bool swapped = false;
  uint32_t last;
  portENTER_CRITICAL(&notif_mux);
  if (map_ready) {
    map_front = 1 - map_front;
    map_ready = false;
    swapped = true;
  }
  last = map_last_ms;
  portEXIT_CRITICAL(&notif_mux);

  if (!map_obj) {
    if (!swapped) {
      return;
    }
    map_create();
  }

  bool want = last != 0 && (millis() - last) < MAP_TIMEOUT_MS;
  if (want && !map_shown) {
    lv_obj_remove_flag(map_obj, LV_OBJ_FLAG_HIDDEN);
    map_shown = true;
    lv_obj_invalidate(map_obj);
  } else if (!want && map_shown) {
    lv_obj_add_flag(map_obj, LV_OBJ_FLAG_HIDDEN);
    map_shown = false;
  }
  if (swapped && map_shown) {
    screen_activity(); // пока едем и приходят кадры, экран не гасим
    lv_obj_invalidate(map_obj);
  }
}
// ---------------- конец блока карты ----------------

// ---------------- Полосы движения (добавлено) ----------------
// Телефон шлёт opcode 0xD2 (см. README):
//   FE D2 00                      - спрятать полосы
//   FE D2 01 idx count w h data   - картинка полосы idx из count (32x32, 1 бит, старший бит слева)
//   FE D2 02 count mask           - сколько полос и какие подсвечены (бит i = полоса i); шлётся постоянно как «пульс»
// Полосы рисуются полоской над экраном навигации. Положение подбирайте под свой экран: LANE_Y.
#define LANE_MAX 8
#define LANE_PX 32
#define LANE_BYTES (LANE_PX * LANE_PX / 8)
#define LANE_GAP 4
#define LANE_Y 44                 // отступ полоски от верха экрана 360x360
#define LANE_TIMEOUT_MS 15000     // нет «пульса» - прячем
#define LANE_COLOR_ON 0xFFFFFF    // подсвеченная (по ней едем)
#define LANE_COLOR_OFF 0x5C6168   // остальные

static uint8_t lane_stage[LANE_MAX][LANE_BYTES]; // сюда пишет BLE-задача
static uint8_t lane_bits[LANE_MAX][LANE_BYTES];  // отсюда рисует LVGL (меняется только в lane_task)
static volatile uint8_t lane_stage_count = 0;
static volatile uint8_t lane_stage_mask = 0;
static volatile bool lane_dirty = false;
static volatile uint32_t lane_last_ms = 0;       // 0 - полосы не показывать

static lv_obj_t *lane_box = nullptr;
static lv_obj_t *lane_img[LANE_MAX];
static lv_image_dsc_t lane_dsc[LANE_MAX];
static bool lane_shown = false;
static bool lane_need_apply = false;
static uint8_t lane_count = 0;
static uint8_t lane_mask = 0;

// Вызывается из BLE-задачи. LVGL здесь не трогаем.
static void lane_parse(const uint8_t *d, int len) {
  uint8_t mode = d[5];
  if (mode == 0) {
    portENTER_CRITICAL(&notif_mux);
    lane_last_ms = 0;
    portEXIT_CRITICAL(&notif_mux);
  } else if (mode == 1) {
    if (len < 10 + LANE_BYTES) {
      return;
    }
    uint8_t idx = d[6];
    if (idx >= LANE_MAX || d[8] != LANE_PX || d[9] != LANE_PX) {
      return;
    }
    memcpy(lane_stage[idx], d + 10, LANE_BYTES);
    Timber.d("lane glyph %d received", idx);
  } else if (mode == 2) {
    if (len < 8) {
      return;
    }
    uint8_t cnt = d[6] > LANE_MAX ? LANE_MAX : d[6];
    portENTER_CRITICAL(&notif_mux);
    lane_stage_count = cnt;
    lane_stage_mask = d[7];
    lane_dirty = true;
    lane_last_ms = millis();
    portEXIT_CRITICAL(&notif_mux);
    Timber.d("lane state: count=%d mask=0x%02X nav.active=%d", cnt, d[7], nav.active);
  }
}

// Единая точка входа для watch.setDataCallback: полосы (0xD2) или карта (0xD1).
void navExtraDataCallback(uint8_t *d, int len) {
  if (len >= 6 && d[0] == 0xAB && d[3] == 0xFE && d[4] == 0xD2) {
    lane_parse(d, len);
  } else {
    mapDataCallback(d, len);
  }
}

static void lane_create() {
  lane_box = lv_obj_create(lv_layer_top());
  lv_obj_remove_style_all(lane_box);
  lv_obj_set_size(lane_box, LANE_PX, LANE_PX);
  lv_obj_align(lane_box, LV_ALIGN_TOP_MID, 0, LANE_Y);
  lv_obj_remove_flag(lane_box, LV_OBJ_FLAG_CLICKABLE); // касания проходят к экрану под полосами
  lv_obj_remove_flag(lane_box, LV_OBJ_FLAG_SCROLLABLE);
  lv_obj_add_flag(lane_box, LV_OBJ_FLAG_HIDDEN);
  for (int i = 0; i < LANE_MAX; i++) {
    lane_dsc[i].header.magic = LV_IMAGE_HEADER_MAGIC;
    lane_dsc[i].header.cf = LV_COLOR_FORMAT_A1;
    lane_dsc[i].header.w = LANE_PX;
    lane_dsc[i].header.h = LANE_PX;
    lane_dsc[i].header.stride = LANE_PX / 8;
    lane_dsc[i].header.reserved_2 = 0;
    lane_dsc[i].header.flags = 0;
    lane_dsc[i].data_size = LANE_BYTES;
    lane_dsc[i].data = lane_bits[i];
    lane_dsc[i].reserved = NULL;
    lane_img[i] = lv_image_create(lane_box);
    lv_image_set_src(lane_img[i], &lane_dsc[i]);
    lv_obj_set_style_image_recolor_opa(lane_img[i], LV_OPA_COVER, 0);
    lv_obj_add_flag(lane_img[i], LV_OBJ_FLAG_HIDDEN);
  }
}

static void lane_apply() {
  uint8_t cnt = lane_count;
  int total = cnt * LANE_PX + (cnt > 0 ? (cnt - 1) * LANE_GAP : 0);
  lv_obj_set_size(lane_box, total < LANE_PX ? LANE_PX : total, LANE_PX);
  lv_obj_align(lane_box, LV_ALIGN_TOP_MID, 0, LANE_Y);
  for (int i = 0; i < LANE_MAX; i++) {
    if (i < cnt) {
      lv_obj_set_pos(lane_img[i], i * (LANE_PX + LANE_GAP), 0);
      lv_obj_set_style_image_recolor(lane_img[i], lv_color_hex((lane_mask >> i) & 1 ? LANE_COLOR_ON : LANE_COLOR_OFF), 0);
      lv_obj_remove_flag(lane_img[i], LV_OBJ_FLAG_HIDDEN);
      lv_obj_invalidate(lane_img[i]);
    } else {
      lv_obj_add_flag(lane_img[i], LV_OBJ_FLAG_HIDDEN);
    }
  }
  lv_obj_invalidate(lane_box);
}

// Вызывать из loop() рядом с map_task(): забирает данные из BLE-задачи и показывает/прячет полосы.
static void lane_task() {
  bool dirty;
  uint32_t last;
  portENTER_CRITICAL(&notif_mux);
  dirty = lane_dirty;
  lane_dirty = false;
  last = lane_last_ms;
  if (dirty) {
    lane_count = lane_stage_count;
    lane_mask = lane_stage_mask;
    memcpy(lane_bits, lane_stage, sizeof(lane_bits));
  }
  portEXIT_CRITICAL(&notif_mux);
  if (dirty) {
    lane_need_apply = true;
  }

  bool want = nav.active && last != 0 && (millis() - last) < LANE_TIMEOUT_MS && lane_count > 0;
  if (!lane_box) {
    if (!want) {
      return;
    }
    lane_create();
  }
  if (want && lane_need_apply) {
    lane_apply();
    lane_need_apply = false;
  }
  if (want && !lane_shown) {
    lv_obj_remove_flag(lane_box, LV_OBJ_FLAG_HIDDEN);
    lane_shown = true;
  } else if (!want && lane_shown) {
    lv_obj_add_flag(lane_box, LV_OBJ_FLAG_HIDDEN);
    lane_shown = false;
  }
}
// ---------------- конец блока полос ----------------

void configCallback(Config config, uint32_t a, uint32_t b) {
  switch (config) {
  case CF_NAV_DATA: {
    nav = watch.getNavigation();

    Timber.d("Navigation data received: active=%d, title=%s, directions=%s, duration=%s, eta=%s, distance=%s",
             nav.active, nav.title.c_str(), nav.directions.c_str(),
             nav.duration.c_str(), nav.eta.c_str(), nav.distance.c_str());
    String sep = (nav.duration != "" && nav.distance != "") ? " | " : " ";
    if (!nav.active) {
      nav.directions = "nav_start";
      nav.title = "navigation";
      nav.duration = watch.isConnected() ? lv_translation_get("inactive")
                                         : lv_translation_get("disconnected");
      nav.eta = "Chronos";
      nav.distance = "";
      sep = " ";
      nav_crc = 0xFFFFFFFF;
    }
    if (!nav.isNavigation && nav.active) {
      nav.directions = nav.title;
      nav.title = "";
      sep = " ";
    }
    String navText;
    String nl = (nav.duration == "" && nav.distance == "") ? "" : "\n";

    if (nav.active) {
      if (navio_subject_get_show_arrival_time()) {
        navText = nav.eta + nl + nav.duration + sep + nav.distance;
      } else {
        navText = nav.duration + sep + nav.distance;
      }

      
      if (nav.title == "") {
        nav.title = " ";
      }
      if (nav.speed != "") {
        nav.title = nav.title + " | " + nav.speed;
      }
    } else {
      navText = nav.eta + nl + nav.duration + sep + nav.distance;
    }

    navio_subject_set_nav_text(navText.c_str());
    navio_subject_set_nav_title(nav.title.c_str());
    navio_subject_set_nav_directions(nav.directions.c_str());
    if (nav.active && nav.hasIcon) {
      navio_subject_set_nav_icon((void *)&nav_icon_dsc);
    } else {
      navio_subject_set_nav_icon((void *)img_navio_tr_48);
    }
  } break;
  case CF_NAV_ICON:

    if (a == 2) {
      nav = watch.getNavigation();
      if (nav_crc != nav.iconCRC) {
        nav_crc = nav.iconCRC;
        navio_subject_set_nav_icon((void *)&nav_icon_dsc);
      }
    }
    break;
  case CF_APP: {
    String appVersion = "v" + watch.getAppVersion();
    navio_subject_set_chronos_app_version(appVersion.c_str());
    prefs.putString("app_version", appVersion);
  } break;
  case CF_LANG:
    navio_subject_set_language(language_map(b));
    break;
  case CF_HR24:
    prefs.putBool("hr24", b);
    break;
  case CF_FONT:
    navio_subject_set_theme_color(a);
    prefs.putInt("theme_color", a);
    break;
  case CF_RST:
    prefs.clear();
    ESP.restart();
    break;
  case CF_FIND:
    screen_activity();
    break;
  }
}

static uint8_t normalize_screen_rotation(int32_t rotation) {
  int32_t value = rotation % 4;
  if (value < 0) {
    value += 4;
  }
  return (uint8_t)value;
}

static uint8_t display_rotation_from_ui(int32_t rotation) {
  return normalize_screen_rotation(rotation + BOARD_ROTATION_OFFSET);
}

void navio_subject_screen_brightness_change(int32_t value) {
  apply_screen_brightness();
  prefs.putInt("brightness", value);
}

void navio_subject_screen_rotation_change(int32_t value) {

#if BOARD_ROTATION_LOCKED == 1
  return;
#endif

  if (SCREEN_WIDTH != SCREEN_HEIGHT && value % 2 != 0) {
    return;
  }

#if BOARD_SW_ROTATION == 1
  lv_display_set_rotation(
      lv_display_get_default(),
      lvgl_port_get_rotation(display_rotation_from_ui(value)));
#else
  tft.setRotation(display_rotation_from_ui(value));
  // screen rotation has changed, invalidate to redraw
  lv_obj_invalidate(lv_screen_active());
#endif

  prefs.putInt("rotation", value);
}

void navio_subject_language_change(int32_t value) {
  // handle language change if needed
  prefs.putInt("language", value);
}

void navio_subject_screen_timeout_change(int32_t value) {
  set_screen_timeout(value);
  prefs.putInt("screen_timeout", value);
}
void navio_subject_icon_size_change(int32_t value) {
  prefs.putInt("icon_size", value);
}

void navio_subject_show_system_time_change(int32_t value) {

  if (!nav.active && !value) {
    navio_subject_set_nav_text("Chronos");
  }
  prefs.putInt("show_time", value);
}

void navio_subject_show_arrival_time_change(int32_t value) {
  prefs.putInt("show_eta", value);
}
void navio_subject_show_directions_change(int32_t value) {
  prefs.putInt("show_directions", value);
}

void navio_subject_directions_size_change(int32_t value)
{
  prefs.putInt("directions_size", value);
}

void navio_ui_reset_confirm_cb(lv_event_t *e) {

  prefs.clear();
  ESP.restart();
}

void on_settings_status(bool state) {}


void setup() {

  Serial.begin(115200);

  prefs.begin("my-app");

  board::before_display_init();

  tft.init();
  tft.initDMA();
  tft.startWrite();
  tft.fillScreen(0x0000);
  set_screen_brightness_level(255);
  board::after_display_init();

  int brightness = prefs.getInt("brightness", 80);
  int language = prefs.getInt("language", 0);
  int rotation = prefs.getInt("rotation", 0);
#if BOARD_ROTATION_LOCKED == 1 && BOARD_ROTATION_VALUE >= 0
  rotation = BOARD_ROTATION_VALUE;
#endif
  int screen_timeout = prefs.getInt("screen_timeout", 2);
  bool hr24 = prefs.getBool("hr24", true); // 24-часовой формат по умолчанию
  int icon_size = prefs.getInt("icon_size", 0);

  int show_time = prefs.getInt("show_time", 1);
  int show_eta = prefs.getInt("show_eta", 1);
  int show_directions = prefs.getInt("show_directions", 1);
  int directions_size = prefs.getInt("directions_size", 0);
  uint32_t theme_color = prefs.getInt("theme_color", 0xFFFFFF);
  String app_version = prefs.getString("app_version", "N/A");

  lvgl_port_set_screen_callbacks(screen_is_awake, screen_activity);
  lvgl_port_init();

  navio_ui_init("");
  board::after_ui_init();

  navio_ui_set_screen(SCREEN_WIDTH, SCREEN_HEIGHT);

  lv_screen_load(screen_launch());

  watch.setConfigurationCallback(configCallback);
  watch.setNotificationCallback(notificationCallback);
  watch.setRingerCallback(ringerCallback);
  watch.setDataCallback(navExtraDataCallback);
  watch.begin();
  watch.setBattery(100);
  watch.set24Hour(hr24);

  nav_icon_dsc.header.magic = LV_IMAGE_HEADER_MAGIC;
  nav_icon_dsc.header.cf = LV_COLOR_FORMAT_A1;
  nav_icon_dsc.header.w = 48;
  nav_icon_dsc.header.h = 48;
  nav_icon_dsc.header.stride = 6;
  nav_icon_dsc.header.reserved_2 = 0;
  nav_icon_dsc.header.flags = 0;
  nav_icon_dsc.data_size = 48 * 48 / 8;
  nav_icon_dsc.data = nav.icon;
  nav_icon_dsc.reserved = NULL;

  navio_subject_set_board_mac(watch.getAddress().c_str());
  char version[16];
  lv_snprintf(version, sizeof(version), "v%d.%d.%d", CS_VERSION_MAJOR,
              CS_VERSION_MINOR, CS_VERSION_PATCH);
  navio_subject_set_chronos_esp_version(version);

  navio_subject_set_board_oem(BOARD_OEM);
  navio_subject_set_board_name(BOARD_NAME);
  navio_subject_set_board_type(ESP.getChipModel());
  uint32_t ram_kb = physical_internal_ram_kb();
  navio_subject_set_board_ram(
      ram_kb > 0 ? (String(ram_kb) + "KB").c_str() : "N/A");
  navio_subject_set_board_flash(
      (String((ESP.getFlashChipSize() / (1024.0 * 1024.0)), 0) + "MB").c_str());
  navio_subject_set_board_psram(
      (String((ESP.getPsramSize() / (1024.0 * 1024.0)), 0) + "MB").c_str());
  navio_subject_set_display_type(DISPLAY_TYPE);

  navio_subject_set_firmware_version(FIRMWARE_VERSION);

  navio_subject_set_screen_mode(UI_MODE);
  navio_subject_set_screen_brightness_supported(!BOARD_HAS_CUSTOM_BRIGHTNESS);

  navio_subject_set_chronos_app_version(app_version.c_str());
  navio_subject_set_language(language);
  navio_subject_set_screen_rotation(rotation);
  navio_subject_set_screen_brightness(brightness);
  navio_subject_set_screen_timeout(screen_timeout);

  if (icon_size != 0) {
    navio_subject_set_icon_size(icon_size);
  }
  navio_subject_set_directions_size(directions_size);
  navio_subject_set_show_system_time(show_time);
  navio_subject_set_show_arrival_time(show_eta);
  navio_subject_set_show_directions(show_directions);
  // navio_subject_set_nav_icon((void *)&nav_icon_dsc);
  navio_subject_set_nav_text("Chronos");
  navio_subject_set_nav_title("navigation");
  navio_subject_set_nav_directions("nav_info");
  navio_subject_set_theme_color(theme_color);

  Serial.println("Setup complete");
}

void loop() {
  lv_timer_handler(); // Update the UI-
  delay(5);
  watch.loop();
  board::loop();
  board_screen_input_task();
  notif_task();
  map_task();
  lane_task();

  String time =
      watch.getHourZ() + watch.getTime(":%M ") + watch.getAmPmC(false);
  navio_subject_set_system_time(time.c_str());

  if (!nav.active && navio_subject_get_show_system_time()) {
    navio_subject_set_nav_text(time.c_str());
  }

  navio_subject_set_connected(watch.isConnected());
  navio_subject_set_navigation(nav.active);

  screen_timeout_task();
}
