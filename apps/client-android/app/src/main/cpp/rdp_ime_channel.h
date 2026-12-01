#pragma once
#include <freerdp/svc.h>
#include <freerdp/channels/channels.h>
#include <pthread.h>
#include <winpr/sysinfo.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>

enum {
    CALABI_IME_V1_SIZE = 8,
    CALABI_IME_V2_SIZE = 20,
    CALABI_IME_V3_SIZE = 40,
    CALABI_IME_MAX_SIZE = 40,
    CALABI_IME_TAP_SIZE = 8,
    CALABI_IME_VERSION_1 = 1,
    CALABI_IME_VERSION_2 = 2,
    CALABI_IME_TAP_KIND = 1
};

typedef void (*CalabiImeCallback)(void* user, BOOL editing, int flags, int tap_ack, uint32_t seq,
                                  int caret_x, int caret_y,
                                  int left, int top, int right, int bottom);
typedef void (*CalabiCaptionCallback)(void* user, const uint16_t* geometry);

typedef struct CalabiImeChannel CalabiImeChannel;

typedef struct {
    CalabiImeCallback callback;
    CalabiCaptionCallback caption_callback;
    void* user;
    CalabiImeChannel** slot;
    pthread_mutex_t* slot_lock;
} CalabiImeConfig;

struct CalabiImeChannel {
    CHANNEL_ENTRY_POINTS_EX api;
    void* init;
    DWORD open;
    CalabiImeCallback callback;
    CalabiCaptionCallback caption_callback;
    void* user;
    CalabiImeChannel** slot;
    pthread_mutex_t* slot_lock;
    BYTE packet[CALABI_IME_MAX_SIZE];
    UINT used;
    UINT expected;
    BOOL collecting;
    BOOL caps_attempted;
    UINT64 caps_attempt_at;
};

// The Windows monitor can open or take over this channel after CONNECTED.
// Re-advertise on legacy replies, including after a v3-capable monitor restarts.
static void calabi_ime_advertise(CalabiImeChannel* channel) {
    const UINT64 now = GetTickCount64();
    if (!channel->open || (channel->caps_attempted && now - channel->caps_attempt_at < 1000))
        return;
    channel->caps_attempted = TRUE;
    channel->caps_attempt_at = now;
    BYTE* caps = calloc(CALABI_IME_TAP_SIZE, 1);
    if (!caps) return;
    caps[0] = 2; caps[1] = 2; caps[2] = 1;
    if (channel->api.pVirtualChannelWriteEx(channel->init, channel->open, caps, CALABI_IME_TAP_SIZE, caps) != CHANNEL_RC_OK)
        free(caps);
}

static uint16_t calabi_ime_be16(const BYTE* p) {
    return (uint16_t)(((uint16_t)p[0] << 8) | (uint16_t)p[1]);
}

static uint32_t calabi_ime_be32(const BYTE* p) {
    return ((uint32_t)p[0] << 24) | ((uint32_t)p[1] << 16) |
           ((uint32_t)p[2] << 8) | (uint32_t)p[3];
}

static VOID VCAPITYPE calabi_ime_event(void* user, DWORD handle, UINT event, void* data,
                                       UINT32 length, UINT32 total, UINT32 flags) {
    CalabiImeChannel* channel = (CalabiImeChannel*)user;
    (void)handle;
    if (event == CHANNEL_EVENT_WRITE_COMPLETE || event == CHANNEL_EVENT_WRITE_CANCELLED) {
        free(data);
        return;
    }
    if (event != CHANNEL_EVENT_DATA_RECEIVED || !channel->open)
        return;
    if (flags & CHANNEL_FLAG_FIRST) {
        channel->used = 0;
        channel->expected = (total == CALABI_IME_V1_SIZE || total == CALABI_IME_V2_SIZE || total == CALABI_IME_V3_SIZE) ? total : 0;
        channel->collecting = channel->expected > 0;
    }
    if (!channel->collecting || total != channel->expected ||
        length > channel->expected - channel->used) {
        channel->collecting = FALSE;
        return;
    }
    memcpy(channel->packet + channel->used, data, length);
    channel->used += length;
    if (!(flags & CHANNEL_FLAG_LAST))
        return;
    channel->collecting = FALSE;
    if (channel->used != channel->expected)
        return;
    const BYTE ver = channel->packet[0];
    const BOOL editing = channel->packet[1] != 0;
    int pkt_flags = (int)channel->packet[2];
    int tap_ack = 0;
    const uint32_t seq = calabi_ime_be32(channel->packet + 4);
    int caret_x = 0, caret_y = 0, left = 0, top = 0, right = 0, bottom = 0;
    if (ver == CALABI_IME_VERSION_1 && channel->used == CALABI_IME_V1_SIZE) {
        pkt_flags &= 0x03;
    } else if ((ver == CALABI_IME_VERSION_2 && channel->used == CALABI_IME_V2_SIZE) ||
               (ver == 3 && channel->used == CALABI_IME_V3_SIZE)) {
        tap_ack = (int)channel->packet[3];
        caret_x = (int)calabi_ime_be16(channel->packet + 8);
        caret_y = (int)calabi_ime_be16(channel->packet + 10);
        left = (int)calabi_ime_be16(channel->packet + 12);
        top = (int)calabi_ime_be16(channel->packet + 14);
        right = (int)calabi_ime_be16(channel->packet + 16);
        bottom = (int)calabi_ime_be16(channel->packet + 18);
    } else {
        return;
    }
    if (ver == 3) channel->caps_attempted = FALSE;
    else calabi_ime_advertise(channel);
    if (channel->callback)
        channel->callback(channel->user, editing, pkt_flags, tap_ack, seq, caret_x, caret_y, left, top, right, bottom);
    if (channel->caption_callback) {
        uint16_t geometry[10] = {0};
        if (ver == 3) for (size_t i = 0; i < 10; i++) geometry[i] = calabi_ime_be16(channel->packet + 20 + i * 2);
        channel->caption_callback(channel->user, geometry);
    }
}

static void calabi_ime_set_slot(CalabiImeChannel* channel, CalabiImeChannel* value) {
    if (!channel->slot || !channel->slot_lock)
        return;
    pthread_mutex_lock(channel->slot_lock);
    if (value != NULL || *channel->slot == channel)
        *channel->slot = value;
    pthread_mutex_unlock(channel->slot_lock);
}

static VOID VCAPITYPE calabi_ime_init(void* user, void* init, UINT event, void* data, UINT length) {
    CalabiImeChannel* channel = (CalabiImeChannel*)user;
    (void)init; (void)data; (void)length;
    if (event == CHANNEL_EVENT_CONNECTED) {
        if (channel->api.pVirtualChannelOpenEx(channel->init, &channel->open, "calime", calabi_ime_event) != CHANNEL_RC_OK) {
            channel->open = 0;
        } else {
            calabi_ime_set_slot(channel, channel);
            // Explicit opt-in: older Windows agents ignore this unknown request
            // and keep sending v2, so their IME support is unaffected.
            // Wait for the first server reply: it proves a monitor is reading.
            channel->caps_attempted = FALSE;
        }
    } else if (event == CHANNEL_EVENT_DISCONNECTED) {
        channel->collecting = FALSE;
        calabi_ime_set_slot(channel, NULL);
        if (channel->open) {
            channel->api.pVirtualChannelCloseEx(channel->init, channel->open);
            channel->open = 0;
            if (channel->callback)
                channel->callback(channel->user, FALSE, 0, 0, 0, 0, 0, 0, 0, 0, 0);
            if (channel->caption_callback) { uint16_t empty[10] = {0}; channel->caption_callback(channel->user, empty); }
        }
    } else if (event == CHANNEL_EVENT_TERMINATED) {
        calabi_ime_set_slot(channel, NULL);
        free(channel);
    }
}

static BOOL VCAPITYPE calabi_ime_entry(PCHANNEL_ENTRY_POINTS_EX api, void* init) {
    CHANNEL_ENTRY_POINTS_FREERDP_EX* extended = (CHANNEL_ENTRY_POINTS_FREERDP_EX*)api;
    if (api->cbSize < sizeof(*extended) || extended->MagicNumber != FREERDP_CHANNEL_MAGIC_NUMBER)
        return FALSE;
    const CalabiImeConfig* config = (const CalabiImeConfig*)extended->pExtendedData;
    if (!config || !config->callback)
        return FALSE;
    CalabiImeChannel* channel = (CalabiImeChannel*)calloc(1, sizeof(*channel));
    if (!channel)
        return FALSE;
    channel->api = *api;
    channel->init = init;
    channel->callback = config->callback;
    channel->caption_callback = config->caption_callback;
    channel->user = config->user;
    channel->slot = config->slot;
    channel->slot_lock = config->slot_lock;
    CHANNEL_DEF def = {0};
    memcpy(def.name, "calime", sizeof("calime"));
    def.options = CHANNEL_OPTION_INITIALIZED | CHANNEL_OPTION_ENCRYPT_RDP;
    if (api->pVirtualChannelInitEx(channel, NULL, init, &def, 1, VIRTUAL_CHANNEL_VERSION_WIN2000, calabi_ime_init) != CHANNEL_RC_OK) {
        free(channel);
        return FALSE;
    }
    return TRUE;
}

static UINT calabi_ime_load(freerdp* rdp, CalabiImeCallback callback, CalabiCaptionCallback caption_callback, void* user,
                            CalabiImeChannel** slot, pthread_mutex_t* slot_lock) {
    CalabiImeConfig config = { .callback = callback, .caption_callback = caption_callback, .user = user, .slot = slot, .slot_lock = slot_lock };
    return freerdp_channels_client_load_ex(rdp->context->channels, rdp->context->settings,
                                           calabi_ime_entry, &config);
}

static BOOL calabi_ime_send_tap(CalabiImeChannel** slot, pthread_mutex_t* slot_lock,
                                uint16_t tap_id, uint16_t norm_x, uint16_t norm_y) {
    if (!slot || !slot_lock)
        return FALSE;
    pthread_mutex_lock(slot_lock);
    CalabiImeChannel* channel = *slot;
    BOOL ok = FALSE;
    if (channel && channel->open) {
        BYTE* pkt = (BYTE*)malloc(CALABI_IME_TAP_SIZE);
        if (pkt) {
            pkt[0] = CALABI_IME_VERSION_2;
            pkt[1] = CALABI_IME_TAP_KIND;
            pkt[2] = (BYTE)(tap_id >> 8);
            pkt[3] = (BYTE)(tap_id & 0xFF);
            pkt[4] = (BYTE)(norm_x >> 8);
            pkt[5] = (BYTE)(norm_x & 0xFF);
            pkt[6] = (BYTE)(norm_y >> 8);
            pkt[7] = (BYTE)(norm_y & 0xFF);
            if (channel->api.pVirtualChannelWriteEx(channel->init, channel->open, pkt, CALABI_IME_TAP_SIZE, pkt) == CHANNEL_RC_OK) {
                ok = TRUE;
            } else {
                free(pkt);
            }
        }
    }
    pthread_mutex_unlock(slot_lock);
    return ok;
}
