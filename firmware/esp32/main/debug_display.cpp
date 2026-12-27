#include "debug_display.hpp"

#include "battery_status.hpp"
#include "font5x7.hpp"

#include "driver/gpio.h"
#include "driver/spi_master.h"
#include "esp_heap_caps.h"
#include "esp_lcd_panel_io.h"
#include "esp_lcd_panel_ops.h"
#include "esp_lcd_panel_st7789.h"
#include "esp_log.h"
#include "freertos/FreeRTOS.h"
#include "freertos/semphr.h"

#include <cstring>

namespace hawknet_hw {

namespace {

constexpr const char* TAG = "hawknet_lcd";

// Landscape. Seeed_GFX2's verified JD9853A rotation 1 is MADCTL MV | BGR with the visible
// 172 rows starting at panel row 34.
constexpr int LCD_W = 320;
constexpr int LCD_H = 172;
constexpr int LCD_X_GAP = 0;
constexpr int LCD_Y_GAP = 34;

constexpr int SCALE = 2;
constexpr int CELL_W = (FONT_GLYPH_W + 1) * SCALE;  // 12 px
constexpr int CELL_H = 18;                          // 14 px glyph + 4 px leading
constexpr int MARGIN_X = (LCD_W - STATUS_COLS * CELL_W) / 2;
constexpr int MARGIN_Y = (LCD_H - STATUS_ROWS * CELL_H) / 2;
static_assert(MARGIN_X >= 0 && MARGIN_Y >= 0, "status grid must fit the panel");

constexpr spi_host_device_t LCD_SPI_HOST = SPI2_HOST;
constexpr uint16_t COLOR_BG = 0x0000;

esp_lcd_panel_handle_t s_panel = nullptr;
SemaphoreHandle_t s_flush_done = nullptr;
uint16_t* s_row_buf = nullptr;  // One CELL_H-high strip, in DMA-capable internal RAM.
StatusLines s_shown;
bool s_shown_valid = false;

// The panel takes RGB565 big-endian; the ESP32-S3 is little-endian.
constexpr uint16_t to_panel(uint16_t rgb565) {
    return static_cast<uint16_t>((rgb565 >> 8) | (rgb565 << 8));
}

bool IRAM_ATTR on_flush_done(esp_lcd_panel_io_handle_t, esp_lcd_panel_io_event_data_t*, void*) {
    BaseType_t woken = pdFALSE;
    xSemaphoreGiveFromISR(s_flush_done, &woken);
    return woken == pdTRUE;
}

// Fills the strip buffer with one row of text.
void render_row(const StatusLine& row) {
    const uint16_t bg = to_panel(COLOR_BG);
    const uint16_t fg = to_panel(row.color);
    for (int i = 0; i < LCD_W * CELL_H; ++i) s_row_buf[i] = bg;

    const int glyph_top = (CELL_H - FONT_GLYPH_H * SCALE) / 2;
    const int n = static_cast<int>(row.text.size()) < STATUS_COLS ? static_cast<int>(row.text.size()) : STATUS_COLS;
    for (int c = 0; c < n; ++c) {
        char ch = row.text[c];
        if (ch < FONT_FIRST_CHAR || ch > FONT_LAST_CHAR) ch = '?';
        const uint8_t* glyph = FONT_5X7[ch - FONT_FIRST_CHAR];
        const int x0 = MARGIN_X + c * CELL_W;
        for (int gx = 0; gx < FONT_GLYPH_W; ++gx) {
            for (int gy = 0; gy < FONT_GLYPH_H; ++gy) {
                if (!(glyph[gx] & (1u << gy))) continue;
                for (int dy = 0; dy < SCALE; ++dy) {
                    uint16_t* p = s_row_buf + (glyph_top + gy * SCALE + dy) * LCD_W + x0 + gx * SCALE;
                    for (int dx = 0; dx < SCALE; ++dx) p[dx] = fg;
                }
            }
        }
    }
}

// Sends the strip buffer to panel rows [y, y + CELL_H) and waits until the DMA has read it.
void flush_row(int y) {
    esp_lcd_panel_draw_bitmap(s_panel, 0, y, LCD_W, y + CELL_H, s_row_buf);
    xSemaphoreTake(s_flush_done, portMAX_DELAY);
}

}  // namespace

bool display_init() {
    if (!DEBUG_DISPLAY_ENABLED) return false;

    s_flush_done = xSemaphoreCreateBinary();
    s_row_buf = static_cast<uint16_t*>(
        heap_caps_malloc(LCD_W * CELL_H * sizeof(uint16_t), MALLOC_CAP_DMA | MALLOC_CAP_INTERNAL));
    if (!s_flush_done || !s_row_buf) {
        ESP_LOGE(TAG, "Out of memory for the display");
        return false;
    }

    spi_bus_config_t bus{};
    bus.sclk_io_num = LCD_SCLK_GPIO;
    bus.mosi_io_num = LCD_MOSI_GPIO;
    bus.miso_io_num = -1;
    bus.quadwp_io_num = -1;
    bus.quadhd_io_num = -1;
    bus.max_transfer_sz = LCD_W * CELL_H * sizeof(uint16_t);
    esp_err_t err = spi_bus_initialize(LCD_SPI_HOST, &bus, SPI_DMA_CH_AUTO);
    if (err != ESP_OK) {
        ESP_LOGE(TAG, "spi_bus_initialize: %s", esp_err_to_name(err));
        return false;
    }

    esp_lcd_panel_io_handle_t io = nullptr;
    esp_lcd_panel_io_spi_config_t io_cfg{};
    io_cfg.cs_gpio_num = static_cast<gpio_num_t>(LCD_CS_GPIO);
    io_cfg.dc_gpio_num = static_cast<gpio_num_t>(LCD_DC_GPIO);
    io_cfg.spi_mode = 0;
    io_cfg.pclk_hz = LCD_SPI_CLOCK_HZ;
    io_cfg.trans_queue_depth = 4;
    io_cfg.on_color_trans_done = on_flush_done;
    io_cfg.lcd_cmd_bits = 8;
    io_cfg.lcd_param_bits = 8;
    err = esp_lcd_new_panel_io_spi(static_cast<esp_lcd_spi_bus_handle_t>(LCD_SPI_HOST), &io_cfg, &io);
    if (err != ESP_OK) {
        ESP_LOGE(TAG, "esp_lcd_new_panel_io_spi: %s", esp_err_to_name(err));
        return false;
    }

    // The JD9853A takes the ST7789 init sequence (Seeed_GFX2 reuses it for this panel).
    esp_lcd_panel_dev_config_t panel_cfg{};
    panel_cfg.reset_gpio_num = static_cast<gpio_num_t>(LCD_RST_GPIO);
    panel_cfg.rgb_ele_order = LCD_RGB_ELEMENT_ORDER_BGR;
    panel_cfg.bits_per_pixel = 16;
    err = esp_lcd_new_panel_st7789(io, &panel_cfg, &s_panel);
    if (err != ESP_OK) {
        ESP_LOGE(TAG, "esp_lcd_new_panel_st7789: %s", esp_err_to_name(err));
        return false;
    }

    esp_lcd_panel_reset(s_panel);
    esp_lcd_panel_init(s_panel);
    esp_lcd_panel_invert_color(s_panel, false);
    esp_lcd_panel_swap_xy(s_panel, true);
    esp_lcd_panel_mirror(s_panel, false, false);
    esp_lcd_panel_set_gap(s_panel, LCD_X_GAP, LCD_Y_GAP);

    // Clear the whole panel before lighting the backlight so no stale RAM shows.
    std::memset(s_row_buf, 0, LCD_W * CELL_H * sizeof(uint16_t));
    for (int y = 0; y < LCD_H; y += CELL_H) {
        int h = (LCD_H - y) < CELL_H ? (LCD_H - y) : CELL_H;
        esp_lcd_panel_draw_bitmap(s_panel, 0, y, LCD_W, y + h, s_row_buf);
        xSemaphoreTake(s_flush_done, portMAX_DELAY);
    }
    esp_lcd_panel_disp_on_off(s_panel, true);
    gpio_set_level(static_cast<gpio_num_t>(LCD_BACKLIGHT_GPIO), 1);

    ESP_LOGI(TAG, "Debug display on");
    return true;
}

void display_show(const StatusLines& lines) {
    if (!s_panel) return;
    for (int r = 0; r < STATUS_ROWS; ++r) {
        if (s_shown_valid && lines[r] == s_shown[r]) continue;
        render_row(lines[r]);
        flush_row(MARGIN_Y + r * CELL_H);
    }
    s_shown = lines;
    s_shown_valid = true;
}

}  // namespace hawknet_hw
