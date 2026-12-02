#include <cstdint>
#include <cstdio>
#include <cstring>
typedef int portMUX_TYPE; static portMUX_TYPE notif_mux=0;
#define portENTER_CRITICAL(x) (void)0
#define portEXIT_CRITICAL(x) (void)0
static uint32_t millis(){return 777;}
#include "packets.h"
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
  }
}


// копия обработчика 0xEE из ChronosESP32.cpp
static uint8_t navicon[288]; static uint32_t navcrc;
static void lib_ee(const uint8_t*data){ uint8_t pos=data[6]; navcrc=uint32_t(data[7]<<24)|uint32_t(data[8]<<16)|uint32_t(data[9]<<8)|uint32_t(data[10]); for(int i=0;i<96;i++) navicon[i+96*pos]=data[11+i]; }
int main(){
  const uint8_t* ic[3]={icon0,icon1,icon2};
  for(int i=0;i<3;i++){ int L=ic[i][1]*256+ic[i][2]+3; if(L!=icon_len[i]){printf("FAIL len\n");return 1;} lib_ee(ic[i]); }
  if(memcmp(navicon,arrow,288)||navcrc!=CRC){printf("FAIL icon\n");return 1;}
  const uint8_t* ln[3]={lane0,lane1,lane2};
  for(int i=0;i<3;i++) lane_parse(ln[i], sizeof(lane0));
  lane_parse(lstate, sizeof(lstate));
  for(int i=0;i<3;i++) if(memcmp(lane_stage[i],lanebits[i],128)){printf("FAIL lane %d\n",i);return 1;}
  if(lane_stage_count!=3||lane_stage_mask!=5||!lane_dirty||lane_last_ms!=777){printf("FAIL state\n");return 1;}
  lane_parse(lhide,sizeof(lhide)); if(lane_last_ms!=0){printf("FAIL hide\n");return 1;}
  puts("OK: иконка 0xEE и полосы 0xD2 разобраны верно"); return 0; }
