#include <cstdint>
#include <cstdio>
#include <cstring>
typedef int portMUX_TYPE; static portMUX_TYPE notif_mux=0;
#define portENTER_CRITICAL(x) (void)0
#define portEXIT_CRITICAL(x) (void)0
static uint32_t millis(){return 12345;}
struct S{template<class...A>void printf(const char*f,A...a){::printf(f,a...);}} Serial;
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

int main(){
  FILE*f=fopen("/tmp/maptest/packets.bin","rb"); uint8_t buf[512];
  while(true){ uint8_t h[2]; if(fread(h,1,2,f)!=2)break; int n=h[0]*256+h[1]; fread(buf,1,n,f); mapDataCallback(buf,n); }
  int fr=map_front, rd=map_ready;
  printf("ready=%d last=%u\n",rd,(unsigned)map_last_ms);
  const MapBuf*m=&map_buf[1-map_front];
  printf("npoly=%d npts=%d\n",m->npoly,m->npts);
  for(int k=0;k<m->npoly;k++){ printf("cls%d:",m->cls[k]); for(int j=0;j<m->cnt[k];j++) printf(" (%d,%d)",m->x[m->first[k]+j],m->y[m->first[k]+j]); printf("\n"); }
  (void)fr; return 0; }
