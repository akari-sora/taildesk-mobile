#pragma once
#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>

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
    int32_t event_kind, // 1=connected, 2=disconnected, 3=cursor_shape, 4=display_changed, 5=sas_ok, 6=sas_fail, -1=error
    const char *detail_utf8
);

// M0 網卡探針：回傳 JSON 字串，呼叫端須以 tr_free_string 釋放
char *tr_probe_interfaces_json(void);
void tr_free_string(char *ptr);

// 建立 Offer（寫入 out_sdp_json，並回傳 Prepared 狀態的 Handle）
TrSessionHandle *tr_session_prepare(
    bool require_tailscale,
    bool explicit_bind,
    const char *hint_ip_utf8,
    uint8_t hevc_level_id, // 傳 0 代表強制只用 H.264
    char **out_offer_sdp
);

int32_t tr_session_start_ios(
    TrSessionHandle *handle,
    const char *answer_sdp_utf8,
    void *user_data,
    TrIosVideoCallback on_video,
    TrEventCallback on_event
);

void tr_session_notify_first_frame_decoded(TrSessionHandle *handle);
void tr_session_request_keyframe(TrSessionHandle *handle);
void tr_session_pointer_move(TrSessionHandle *handle, float x_norm, float y_norm);
void tr_session_mouse_button(TrSessionHandle *handle, bool down, uint8_t button, float x_norm, float y_norm);
void tr_session_wheel(TrSessionHandle *handle, float dx, float dy, bool pixel_units);
void tr_session_key(TrSessionHandle *handle, bool down, bool repeat, const char *w3c_code_utf8);
void tr_session_set_modifiers(TrSessionHandle *handle, uint8_t mods);
void tr_session_text_input(TrSessionHandle *handle, const char *text_utf8);
void tr_session_send_sas(TrSessionHandle *handle);
void tr_session_destroy(TrSessionHandle *handle);
