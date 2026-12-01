/*
 * GATT test server for Wall Panel Companion's active Bluetooth proxy.
 *
 * One service with a characteristic for each thing the proxy has to carry:
 *   ...0001 info      read                 "hello from ESP32, uptime N s"
 *   ...0002 echo      read, write          returns what was last written (up to 244 bytes)
 *   ...0003 wnr       write without resp.  counts writes
 *   ...0004 count     read                 number of writes to wnr (uint32 LE)
 *   ...0005 notify    read, notify         counter, every second (uint32 LE)
 *   ...0006 indicate  read, indicate       counter, every second (uint32 LE)
 *   ...0007 secret    read (encrypted)     needs pairing (Just Works, bonded)
 * Service UUID 7a5e0000-5d8e-4c1b-9e2a-3f6b8c1d2e4f; characteristics 7a5e000N-...
 * Advertises as "WallPanel-GATT-Test". Everything it does is logged on the serial console.
 */
#include <stdbool.h>
#include <stdio.h>
#include <string.h>

#include "esp_log.h"
#include "esp_timer.h"
#include "freertos/FreeRTOS.h"
#include "freertos/task.h"
#include "host/ble_hs.h"
#include "host/util/util.h"
#include "nimble/nimble_port.h"
#include "nimble/nimble_port_freertos.h"
#include "nvs_flash.h"
#include "services/gap/ble_svc_gap.h"
#include "services/gatt/ble_svc_gatt.h"
#include "store/config/ble_store_config.h"

void ble_store_config_init(void);

static const char *TAG = "gatt-test";

#define UUID_TEST(x) BLE_UUID128_INIT(0x4f, 0x2e, 0x1d, 0x8c, 0x6b, 0x3f, 0x2a, 0x9e, \
                                      0x1b, 0x4c, 0x8e, 0x5d, (x), 0x00, 0x5e, 0x7a)
static const ble_uuid128_t svc_uuid = UUID_TEST(0x00);
static const ble_uuid128_t chr_info = UUID_TEST(0x01), chr_echo = UUID_TEST(0x02), chr_wnr = UUID_TEST(0x03),
                           chr_count = UUID_TEST(0x04), chr_notify = UUID_TEST(0x05), chr_indicate = UUID_TEST(0x06),
                           chr_secret = UUID_TEST(0x07);

enum { CHR_INFO = 1, CHR_ECHO, CHR_WNR, CHR_COUNT, CHR_NOTIFY, CHR_INDICATE, CHR_SECRET };

static uint8_t own_addr_type;
static uint16_t notify_handle, indicate_handle;
static uint16_t conn = BLE_HS_CONN_HANDLE_NONE;
static uint8_t echo_buf[244];
static uint16_t echo_len;
static uint32_t wnr_count, counter;
static bool notify_on, indicate_on;  // what the peer subscribed to

static void advertise(void);

static int append_u32(struct os_mbuf *om, uint32_t v) {
    uint8_t b[4] = {v & 0xff, (v >> 8) & 0xff, (v >> 16) & 0xff, (v >> 24) & 0xff};
    return os_mbuf_append(om, b, 4) == 0 ? 0 : BLE_ATT_ERR_INSUFFICIENT_RES;
}

static int chr_access(uint16_t conn_handle, uint16_t attr_handle, struct ble_gatt_access_ctxt *ctxt, void *arg) {
    int which = (int) (intptr_t) arg;
    if (ctxt->op == BLE_GATT_ACCESS_OP_READ_CHR) {
        switch (which) {
            case CHR_INFO: {
                char s[64];
                int n = snprintf(s, sizeof s, "hello from ESP32, uptime %lu s",
                                 (unsigned long) (esp_timer_get_time() / 1000000));
                ESP_LOGI(TAG, "read info");
                return os_mbuf_append(ctxt->om, s, n) == 0 ? 0 : BLE_ATT_ERR_INSUFFICIENT_RES;
            }
            case CHR_ECHO:
                ESP_LOGI(TAG, "read echo (%u bytes)", echo_len);
                return os_mbuf_append(ctxt->om, echo_buf, echo_len) == 0 ? 0 : BLE_ATT_ERR_INSUFFICIENT_RES;
            case CHR_COUNT:
                ESP_LOGI(TAG, "read count = %lu", (unsigned long) wnr_count);
                return append_u32(ctxt->om, wnr_count);
            case CHR_NOTIFY:
            case CHR_INDICATE:
                return append_u32(ctxt->om, counter);
            case CHR_SECRET: {
                static const char s[] = "secret: only over an encrypted link";
                ESP_LOGI(TAG, "read secret (encrypted link)");
                return os_mbuf_append(ctxt->om, s, sizeof s - 1) == 0 ? 0 : BLE_ATT_ERR_INSUFFICIENT_RES;
            }
        }
    } else if (ctxt->op == BLE_GATT_ACCESS_OP_WRITE_CHR) {
        uint16_t len = OS_MBUF_PKTLEN(ctxt->om);
        if (which == CHR_ECHO) {
            if (len > sizeof echo_buf) return BLE_ATT_ERR_INVALID_ATTR_VALUE_LEN;
            ble_hs_mbuf_to_flat(ctxt->om, echo_buf, sizeof echo_buf, &echo_len);
            ESP_LOGI(TAG, "write echo: %u bytes", echo_len);
            return 0;
        }
        if (which == CHR_WNR) {
            wnr_count++;
            ESP_LOGI(TAG, "write without response #%lu (%u bytes)", (unsigned long) wnr_count, len);
            return 0;
        }
    }
    return BLE_ATT_ERR_UNLIKELY;
}

static const struct ble_gatt_svc_def services[] = {
    {
        .type = BLE_GATT_SVC_TYPE_PRIMARY,
        .uuid = &svc_uuid.u,
        .characteristics = (struct ble_gatt_chr_def[]) {
            {.uuid = &chr_info.u, .access_cb = chr_access, .arg = (void *) CHR_INFO, .flags = BLE_GATT_CHR_F_READ},
            {.uuid = &chr_echo.u, .access_cb = chr_access, .arg = (void *) CHR_ECHO,
             .flags = BLE_GATT_CHR_F_READ | BLE_GATT_CHR_F_WRITE},
            {.uuid = &chr_wnr.u, .access_cb = chr_access, .arg = (void *) CHR_WNR, .flags = BLE_GATT_CHR_F_WRITE_NO_RSP},
            {.uuid = &chr_count.u, .access_cb = chr_access, .arg = (void *) CHR_COUNT, .flags = BLE_GATT_CHR_F_READ},
            {.uuid = &chr_notify.u, .access_cb = chr_access, .arg = (void *) CHR_NOTIFY,
             .flags = BLE_GATT_CHR_F_READ | BLE_GATT_CHR_F_NOTIFY, .val_handle = &notify_handle},
            {.uuid = &chr_indicate.u, .access_cb = chr_access, .arg = (void *) CHR_INDICATE,
             .flags = BLE_GATT_CHR_F_READ | BLE_GATT_CHR_F_INDICATE, .val_handle = &indicate_handle},
            {.uuid = &chr_secret.u, .access_cb = chr_access, .arg = (void *) CHR_SECRET,
             .flags = BLE_GATT_CHR_F_READ | BLE_GATT_CHR_F_READ_ENC},
            {0},
        },
    },
    {0},
};

static int gap_event(struct ble_gap_event *event, void *arg) {
    struct ble_gap_conn_desc desc;
    switch (event->type) {
        case BLE_GAP_EVENT_CONNECT:
            if (event->connect.status == 0) {
                conn = event->connect.conn_handle;
                ble_gap_conn_find(conn, &desc);
                ESP_LOGI(TAG, "connected: %02x:%02x:%02x:%02x:%02x:%02x", desc.peer_ota_addr.val[5],
                         desc.peer_ota_addr.val[4], desc.peer_ota_addr.val[3], desc.peer_ota_addr.val[2],
                         desc.peer_ota_addr.val[1], desc.peer_ota_addr.val[0]);
            } else {
                ESP_LOGW(TAG, "connect failed: %d", event->connect.status);
                advertise();
            }
            return 0;
        case BLE_GAP_EVENT_DISCONNECT:
            ESP_LOGI(TAG, "disconnected, reason 0x%x", event->disconnect.reason);
            conn = BLE_HS_CONN_HANDLE_NONE;
            notify_on = indicate_on = false;
            advertise();
            return 0;
        case BLE_GAP_EVENT_SUBSCRIBE:
            if (event->subscribe.attr_handle == notify_handle) notify_on = event->subscribe.cur_notify;
            if (event->subscribe.attr_handle == indicate_handle) indicate_on = event->subscribe.cur_indicate;
            ESP_LOGI(TAG, "subscribe handle %u: notify %d, indicate %d", event->subscribe.attr_handle,
                     event->subscribe.cur_notify, event->subscribe.cur_indicate);
            return 0;
        case BLE_GAP_EVENT_MTU:
            ESP_LOGI(TAG, "mtu %u", event->mtu.value);
            return 0;
        case BLE_GAP_EVENT_ENC_CHANGE:
            ESP_LOGI(TAG, "encryption change: status %d", event->enc_change.status);
            return 0;
        case BLE_GAP_EVENT_REPEAT_PAIRING:
            // the peer forgot the bond: forget ours and pair again
            ble_gap_conn_find(event->repeat_pairing.conn_handle, &desc);
            ble_store_util_delete_peer(&desc.peer_id_addr);
            return BLE_GAP_REPEAT_PAIRING_RETRY;
        case BLE_GAP_EVENT_ADV_COMPLETE:
            advertise();
            return 0;
    }
    return 0;
}

static void advertise(void) {
    struct ble_hs_adv_fields f = {0};
    const char *name = ble_svc_gap_device_name();
    f.flags = BLE_HS_ADV_F_DISC_GEN | BLE_HS_ADV_F_BREDR_UNSUP;
    f.name = (uint8_t *) name;
    f.name_len = strlen(name);
    f.name_is_complete = 1;
    ble_gap_adv_set_fields(&f);

    struct ble_hs_adv_fields rsp = {0};
    rsp.uuids128 = &svc_uuid;
    rsp.num_uuids128 = 1;
    rsp.uuids128_is_complete = 1;
    ble_gap_adv_rsp_set_fields(&rsp);

    struct ble_gap_adv_params p = {0};
    p.conn_mode = BLE_GAP_CONN_MODE_UND;
    p.disc_mode = BLE_GAP_DISC_MODE_GEN;
    int rc = ble_gap_adv_start(own_addr_type, NULL, BLE_HS_FOREVER, &p, gap_event, NULL);
    if (rc != 0 && rc != BLE_HS_EALREADY) ESP_LOGE(TAG, "advertise: %d", rc);
}

static void on_sync(void) {
    ble_hs_util_ensure_addr(0);
    ble_hs_id_infer_auto(0, &own_addr_type);
    uint8_t a[6] = {0};
    ble_hs_id_copy_addr(own_addr_type, a, NULL);
    ESP_LOGI(TAG, "advertising as %s, address %02X:%02X:%02X:%02X:%02X:%02X", ble_svc_gap_device_name(),
             a[5], a[4], a[3], a[2], a[1], a[0]);
    advertise();
}

static void on_reset(int reason) { ESP_LOGW(TAG, "host reset: %d", reason); }

static void host_task(void *param) {
    nimble_port_run();
    nimble_port_freertos_deinit();
}

static void tick_task(void *param) {
    for (;;) {
        vTaskDelay(pdMS_TO_TICKS(1000));
        counter++;
        // Only what the peer subscribed to: NimBLE sends one indication at a time and a pending
        // update on a characteristic nobody indicates can hold the queue.
        if (conn != BLE_HS_CONN_HANDLE_NONE) {
            if (notify_on) ble_gatts_chr_updated(notify_handle);
            if (indicate_on) ble_gatts_chr_updated(indicate_handle);
        }
    }
}

void app_main(void) {
    esp_err_t err = nvs_flash_init();
    if (err == ESP_ERR_NVS_NO_FREE_PAGES || err == ESP_ERR_NVS_NEW_VERSION_FOUND) {
        nvs_flash_erase();
        nvs_flash_init();
    }
    ESP_ERROR_CHECK(nimble_port_init());
    ble_hs_cfg.sync_cb = on_sync;
    ble_hs_cfg.reset_cb = on_reset;
    ble_hs_cfg.store_status_cb = ble_store_util_status_rr;
    ble_hs_cfg.sm_io_cap = BLE_SM_IO_CAP_NO_IO;  // Just Works
    ble_hs_cfg.sm_bonding = 1;
    ble_hs_cfg.sm_sc = 1;
    ble_hs_cfg.sm_our_key_dist = BLE_SM_PAIR_KEY_DIST_ENC | BLE_SM_PAIR_KEY_DIST_ID;
    ble_hs_cfg.sm_their_key_dist = BLE_SM_PAIR_KEY_DIST_ENC | BLE_SM_PAIR_KEY_DIST_ID;

    ble_svc_gap_init();
    ble_svc_gatt_init();
    ESP_ERROR_CHECK(ble_gatts_count_cfg(services));
    ESP_ERROR_CHECK(ble_gatts_add_svcs(services));
    ble_svc_gap_device_name_set("WallPanel-GATT-Test");
    ble_store_config_init();

    nimble_port_freertos_init(host_task);
    xTaskCreate(tick_task, "tick", 3072, NULL, 5, NULL);
}
