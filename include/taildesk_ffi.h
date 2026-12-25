#pragma once
#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>

// 執行緒規則
// - 除了 tr_session_destroy 以外，同一個 handle 的函式可以從任何執行緒同時呼叫（內部有鎖）。
// - tr_session_destroy 會釋放 handle：不能和同一個 handle 的其他呼叫同時進行，
//   回來之後這個指標就不能再傳給任何函式，也不能 destroy 第二次。不要在回呼裡呼叫它。
// - 回呼都在函式庫自己的 IO 執行緒上執行。tr_session_destroy 回來之後不會再有回呼。
// - handle 傳 NULL 時所有函式都不做事。
typedef struct TrSessionHandle TrSessionHandle;

typedef void (*TrIosVideoCallback)(
    void *user_data,
    bool is_hevc,
    bool is_keyframe,
    const uint8_t *vps_ptr, size_t vps_len,
    const uint8_t *sps_ptr, size_t sps_len,
    const uint8_t *pps_ptr, size_t pps_len,
    const uint8_t *hvcc_ptr, size_t hvcc_len,
    uint64_t pts_90khz
);

typedef void (*TrEventCallback)(
    void *user_data,
    int32_t event_kind, // 見下面的 TR_EVENT_*
    const char *detail_utf8 // 只在回呼期間有效
);

// event_kind 的值。1 到 6 和 -1 是原本就有的，7 之後是後來加的。
#define TR_EVENT_ERROR (-1)          // 引擎錯誤，工作階段已經結束；detail 是錯誤訊息
#define TR_EVENT_CONNECTED 1         // 連上了，或斷線後在寬限時間內恢復
#define TR_EVENT_DISCONNECTED 2      // 主機沒有回應（2 秒沒有封包，或 ICE 回報斷線），可能自己恢復；工作階段還在，但不收新的輸入
#define TR_EVENT_CURSOR_SHAPE 3      // detail 是游標名稱
#define TR_EVENT_DISPLAY_CHANGED 4
#define TR_EVENT_SAS_OK 5
#define TR_EVENT_SAS_FAIL 6
#define TR_EVENT_CONNECTION_LOST 7   // 連線沒了，工作階段已經結束（斷線超過寬限時間，或對方關閉）。
                                     // 要重連就 destroy 這個 handle，照 tr_reconnect_delay_ms 等過之後重新 prepare。
                                     // detail 是 "no-answer"：tr_session_check_alive 問出來的，不用等就能重連；
                                     // "never-connected"：HTTP 通、UDP 一包都沒有，多半被防火牆擋住；其他是 "connection-lost"
#define TR_EVENT_TEXT_NOT_SENT 8     // 有字元送不出去（主機是 Linux，字元對不到按鍵）；detail 是十進位的字元數
#define TR_EVENT_VIDEO_SIZE 9        // 畫面大小（從關鍵幀的 SPS 讀到，第一次和每次改變時）；detail 是 "寬x高"
#define TR_EVENT_CURSOR_EMBEDDED 10  // 主機有沒有把游標畫進畫面；detail 是 "1" 或 "0"
#define TR_EVENT_STATS 11            // 每秒一次；detail 是 "來回毫秒,每秒張數,每秒千位元,掉包千分比"，沒量到的是 -1
#define TR_EVENT_CLIPBOARD_TEXT 12   // 主機上複製了文字；detail 是內容，可能是密碼，不要寫紀錄
#define TR_EVENT_CLIPBOARD_CHANGED 13 // 主機的剪貼簿換了，但內容太大或不是純文字：要用 GET /api/clipboard 去拿
#define TR_EVENT_SESSION_REPLACED 14   // 另一台裝置接管了，主機接著就關線。不要自己重連，會把對方踢掉
#define TR_EVENT_DIRECTION_SWITCHED 15 // 對面那台反過來控制，主機接著就關線。不要自己重連
#define TR_EVENT_CLIPBOARD_FILES 16    // 主機上複製了檔案；detail 是 JSON 陣列，每個有 name、size、token。
                                       // 用 GET /api/files/download?token= 去拿。token 是通行證，不要寫紀錄
#define TR_EVENT_SOUND_OFFER 17        // 目前只有 Android 用：連線中途才要聲音時，要送給主機的邀請（SDP）

// M0 網卡探針：回傳 JSON 字串，呼叫端須以 tr_free_string 釋放
char *tr_probe_interfaces_json(void);
void tr_free_string(char *ptr);

// 綁 UDP、建立 Offer。out_offer_sdp 不能是 NULL。
// 成功：回傳 Prepared 狀態的 Handle，*out_offer_sdp 是 offer SDP（用 tr_free_string 釋放）。
// 失敗（沒有可用的網路介面、建不出工作階段、out_offer_sdp 是 NULL）：回傳 NULL，*out_offer_sdp 是 NULL。
// 不會只給其中一個。
TrSessionHandle *tr_session_prepare(
    bool require_tailscale,
    bool explicit_bind,
    const char *hint_ip_utf8,
    uint8_t hevc_level_id, // 傳 0 代表強制只用 H.264
    char **out_offer_sdp
);

// on_video 和 on_event 都不能是 NULL，而且在 tr_session_destroy 回來之前都要能呼叫（user_data 也要活到那時候）。
// 回傳值：0 成功；-1 handle、answer、on_video 或 on_event 是 NULL（工作階段還在，可以再試）；
// -2 沒有還沒啟動的工作階段（已經啟動過或啟動失敗過）；
// -3 answer 不是 UTF-8（工作階段還在，可以再試）；-4 answer 不被接受或 IO 執行緒起不來
// （工作階段已經用掉，要重新 prepare）；-99 內部 panic。
int32_t tr_session_start_ios(
    TrSessionHandle *handle,
    const char *answer_sdp_utf8,
    void *user_data,
    TrIosVideoCallback on_video,
    TrEventCallback on_event
);

void tr_session_notify_first_frame_decoded(TrSessionHandle *handle);
void tr_session_request_keyframe(TrSessionHandle *handle);
// App 回到前景時呼叫：看看主機還在不在。1.2 秒內沒有新的封包就會收到 TR_EVENT_CONNECTION_LOST
void tr_session_check_alive(TrSessionHandle *handle);
// 放開所有還按著的滑鼠鍵和按鍵，修飾鍵歸零；工作階段照常
void tr_session_release_held(TrSessionHandle *handle);
void tr_session_pointer_move(TrSessionHandle *handle, float x_norm, float y_norm);
void tr_session_mouse_button(TrSessionHandle *handle, bool down, uint8_t button, float x_norm, float y_norm);
void tr_session_wheel(TrSessionHandle *handle, float dx, float dy, bool pixel_units);
// 觸控板的縮放手勢，只有 Mac 主機收。phase：0 開始、1 進行、2 結束；amount 是這一步的比例，0.1 是放大一成
void tr_session_magnify(TrSessionHandle *handle, int32_t phase, float amount);
void tr_session_key(TrSessionHandle *handle, bool down, bool repeat, const char *w3c_code_utf8);
void tr_session_set_modifiers(TrSessionHandle *handle, uint8_t mods);
// 文字怎麼送由模式決定（見 tr_session_set_text_input_mode）：文字模式整段用 JSON text；
// 按鍵模式一個字元一組按鍵事件，對不到按鍵的字元不會送出，數量用 TR_EVENT_TEXT_NOT_SENT 回報。
void tr_session_text_input(TrSessionHandle *handle, const char *text_utf8);
// 主機平台：GET /api/status 的 platform（"macos"、"windows"、"linux"）。啟動前後都可以呼叫。
// NULL 或不認得的字串當成不知道，文字照舊用 JSON text 送。
void tr_session_set_host_platform(TrSessionHandle *handle, const char *platform_utf8);
// 文字輸入模式：0 文字（整段 JSON text）、1 按鍵（一個字元一組按鍵事件，給不接受
// 文字注入的欄位用，例如 macOS 鎖定畫面的密碼欄）。啟動前後都可以呼叫。
// 選過之後以這個選擇為準，之後設定主機平台不會把它重置；沒呼叫過就依主機平台決定
// （Linux 按鍵、其他文字）。其他值當成沒設定，維持現況。
void tr_session_set_text_input_mode(TrSessionHandle *handle, int32_t mode);
void tr_session_send_sas(TrSessionHandle *handle);
// 關閉工作階段、等 IO 執行緒結束，然後釋放 handle。限制見檔案開頭的執行緒規則。
void tr_session_destroy(TrSessionHandle *handle);

// 第 attempt 次重連（從 0 算）之前要等幾毫秒；回 -1 代表已經超過放棄的總時間，不要再試。
// 每次重連都是重新 prepare、重新送 offer；舊的工作階段由 App 去 DELETE。
int64_t tr_reconnect_delay_ms(uint32_t attempt, bool is_direct_mode);

// 畫面等比例放進 View 之後佔的矩形（View 座標，原點在左上）。
// 參數不合理或任何輸出指標是 NULL 就回 false，不寫輸出。
bool tr_video_rect_in_view(
    uint32_t video_w, uint32_t video_h,
    float view_w, float view_h,
    float *out_x, float *out_y, float *out_w, float *out_h
);

// View 上的一點換成畫面的正規化座標（0 到 1），可以直接給 pointer_move 和 mouse_button。
// 回 1：點在畫面上。回 0：點在黑邊上，輸出是夾到畫面邊緣的座標。回 -1：參數不合理，不寫輸出。
int32_t tr_view_point_to_video(
    uint32_t video_w, uint32_t video_h,
    float view_w, float view_h,
    float view_x, float view_y,
    float *out_x_norm, float *out_y_norm
);
