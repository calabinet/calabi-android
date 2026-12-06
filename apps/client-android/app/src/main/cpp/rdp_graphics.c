#include "rdp_graphics.h"
#include <android/log.h>
#include <freerdp/gdi/gfx.h>
#include <freerdp/codec/h264.h>
#include <freerdp/client/cmdline.h>
#include <stdlib.h>
#include <string.h>

typedef BOOL (*CalabiAvcPresentFn)(rdpContext* context, void* userData);
extern int calabi_h264_async_submit(H264_CONTEXT* h264, rdpGdi* gdi, gdiGfxSurface* surface,
                                    const BYTE* srcData, UINT32 srcSize,
                                    const RECTANGLE_16* rects, UINT32 numRects,
                                    BOOL isAvc444, CalabiAvcPresentFn presentFn, void* userData);
extern int calabi_h264_async_drain(H264_CONTEXT* h264);

static CalabiGraphics* graphics(RdpgfxClientContext* channel) {
    rdpGdi* gdi = channel->custom;
    return calabi_gfx_from_context(gdi->context);
}

BOOL calabi_gfx_drain(CalabiGraphics* g) {
    if (!g || !g->async_h264) return TRUE;
    H264_CONTEXT* h = g->async_h264;
    g->async_h264 = NULL;
    if (calabi_h264_async_drain(h) < 0) {
        atomic_store(&g->failed, TRUE);
        return FALSE;
    }
    return TRUE;
}

static BOOL async_present(rdpContext* context, void* userData) {
    CalabiGraphics* g = (CalabiGraphics*)userData;
    if (!g->present(context)) {
        atomic_store(&g->failed, TRUE);
        return FALSE;
    }
    atomic_fetch_add(&g->frames, 1);
    return TRUE;
}

static UINT confirm(RdpgfxClientContext* channel, const RDPGFX_CAPS_CONFIRM_PDU* pdu) {
    CalabiGraphics* g = graphics(channel);
    const UINT rc = g->caps ? g->caps(channel, pdu) : CHANNEL_RC_OK;
    if (rc == CHANNEL_RC_OK && pdu->capsSet)
        __android_log_print(ANDROID_LOG_INFO, "CalabiRdp", "gfx_caps version=%u flags=%u", pdu->capsSet->version, pdu->capsSet->flags);
    return rc;
}

static UINT present(RdpgfxClientContext* channel) {
    CalabiGraphics* g = graphics(channel);
    rdpGdi* gdi = channel->custom;
    BOOL ok = g->present(gdi->context);
    if (!ok) { atomic_store(&g->failed, TRUE); return ERROR_INTERNAL_ERROR; }
    atomic_fetch_add(&g->frames, 1);
    return CHANNEL_RC_OK;
}

static UINT start_frame(RdpgfxClientContext* channel, const RDPGFX_START_FRAME_PDU* pdu) {
    CalabiGraphics* g = graphics(channel);
    g->async_frame_only = FALSE;
    return g->start_frame ? g->start_frame(channel, pdu) : CHANNEL_RC_OK;
}

static BOOL rects_in_surface(const gdiGfxSurface* s, const RECTANGLE_16* rects, UINT32 count) {
    if (!s || !rects || !count) return FALSE;
    for (UINT32 i = 0; i < count; i++) {
        if (rects[i].left >= rects[i].right || rects[i].top >= rects[i].bottom ||
            rects[i].right > s->width || rects[i].bottom > s->height)
            return FALSE;
    }
    return TRUE;
}

static UINT surface(RdpgfxClientContext* channel, const RDPGFX_SURFACE_COMMAND* cmd) {
    CalabiGraphics* g = graphics(channel);
    rdpGdi* gdi = (rdpGdi*)channel->custom;
    const BOOL isAvc444 = (cmd->codecId == RDPGFX_CODECID_AVC444 || cmd->codecId == RDPGFX_CODECID_AVC444v2);
    const BOOL isAvc420 = (cmd->codecId == RDPGFX_CODECID_AVC420);

    if (isAvc444 && cmd->extra && atomic_load_explicit(&g->avc, memory_order_relaxed) < 8) {
        const RDPGFX_AVC444_BITMAP_STREAM* stream = cmd->extra;
        __android_log_print(ANDROID_LOG_INFO, "CalabiRdp",
            "gfx_avc444 codec=%u op=%u surface=%u rect=%u,%u,%u,%u regions=%u/%u",
            cmd->codecId, stream->LC, cmd->surfaceId, cmd->left, cmd->top, cmd->right, cmd->bottom,
            stream->bitstream[0].meta.numRegionRects, stream->bitstream[1].meta.numRegionRects);
    }

    /* Fast-path: pipeline steady-state AVC444_LUMA (LC=1) and AVC420 frames into
     * MediaCodec so OMX.hisi runs at 2-3 frames in flight instead of 1-in-1-out. */
    if (atomic_load_explicit(&g->avc, memory_order_relaxed) >= 1 && gdi && gdi->inGfxFrame &&
        (isAvc420 || (isAvc444 && cmd->extra && ((const RDPGFX_AVC444_BITMAP_STREAM*)cmd->extra)->LC == 1))) {
        gdiGfxSurface* surf = channel->GetSurfaceData
            ? (gdiGfxSurface*)channel->GetSurfaceData(channel, (UINT16)(cmd->surfaceId <= UINT16_MAX ? cmd->surfaceId : UINT16_MAX))
            : NULL;
        if (surf && surf->h264 && surf->outputMapped && !surf->windowMapped &&
            surf->outputOriginX == 0 && surf->outputOriginY == 0 &&
            surf->outputTargetWidth == surf->mappedWidth && surf->outputTargetHeight == surf->mappedHeight &&
            gdi->width > 0 && gdi->height > 0 &&
            (UINT32)gdi->width >= surf->mappedWidth && (UINT32)gdi->height >= surf->mappedHeight &&
            cmd->left <= surf->width && cmd->right <= surf->width &&
            cmd->top <= surf->height && cmd->bottom <= surf->height) {
            const BYTE* bsData = NULL;
            UINT32 bsLen = 0;
            const RECTANGLE_16* rects = NULL;
            UINT32 numRects = 0;
            if (isAvc444) {
                const RDPGFX_AVC444_BITMAP_STREAM* stream = cmd->extra;
                bsData = stream->bitstream[0].data;
                bsLen = stream->bitstream[0].length;
                rects = stream->bitstream[0].meta.regionRects;
                numRects = stream->bitstream[0].meta.numRegionRects;
            } else if (cmd->extra) {
                const RDPGFX_AVC420_BITMAP_STREAM* stream = cmd->extra;
                bsData = stream->data;
                bsLen = stream->length;
                rects = stream->meta.regionRects;
                numRects = stream->meta.numRegionRects;
            }
            if (bsData && bsLen > 0 && rects_in_surface(surf, rects, numRects)) {
                if (g->async_h264 && g->async_h264 != surf->h264) {
                    if (!calabi_gfx_drain(g)) return ERROR_INTERNAL_ERROR;
                }
                const int sub = calabi_h264_async_submit(
                    surf->h264, gdi, surf, bsData, bsLen, rects, numRects, isAvc444, async_present, g);
                if (sub > 0) {
                    g->async_h264 = surf->h264;
                    g->async_frame_only = TRUE;
                    atomic_fetch_add(&g->avc, 1);
                    return CHANNEL_RC_OK;
                }
                if (sub < 0) {
                    atomic_store(&g->failed, TRUE);
                    return ERROR_INTERNAL_ERROR;
                }
            }
        }
    }

    if (!calabi_gfx_drain(g)) return ERROR_INTERNAL_ERROR;
    g->async_frame_only = FALSE;

    UINT rc = g->surface(channel, cmd);
    if (rc != CHANNEL_RC_OK) { atomic_store(&g->failed, TRUE); return rc; }
    if (isAvc420 || isAvc444) {
        if (atomic_fetch_add(&g->avc, 1) == 0) {
            __android_log_print(ANDROID_LOG_INFO, "CalabiRdp", "gfx_avc_first codec=%u", cmd->codecId);
            g->notify(gdi->context, 2);
        }
    }
    if (!gdi->inGfxFrame) rc = present(channel);
    return rc;
}

static UINT end_frame(RdpgfxClientContext* channel, const RDPGFX_END_FRAME_PDU* pdu) {
    CalabiGraphics* g = graphics(channel);
    rdpGdi* gdi = (rdpGdi*)channel->custom;
    if (g->async_frame_only) {
        g->async_frame_only = FALSE;
        if (gdi) gdi->inGfxFrame = FALSE;
        return atomic_load(&g->failed) ? ERROR_INTERNAL_ERROR : CHANNEL_RC_OK;
    }
    if (!calabi_gfx_drain(g)) return ERROR_INTERNAL_ERROR;
    const UINT rc = g->end(channel, pdu);
    if (rc != CHANNEL_RC_OK) { atomic_store(&g->failed, TRUE); return rc; }
    return present(channel);
}

#define DEFINE_BARRIER(name, pdu_type, field) \
static UINT barrier_##name(RdpgfxClientContext* channel, const pdu_type* pdu) { \
    CalabiGraphics* g = graphics(channel); \
    if (!calabi_gfx_drain(g)) return ERROR_INTERNAL_ERROR; \
    g->async_frame_only = FALSE; \
    return g->field ? g->field(channel, pdu) : CHANNEL_RC_OK; \
}

DEFINE_BARRIER(reset_graphics, RDPGFX_RESET_GRAPHICS_PDU, reset_graphics)
DEFINE_BARRIER(delete_surface, RDPGFX_DELETE_SURFACE_PDU, delete_surface)
DEFINE_BARRIER(delete_encoding_context, RDPGFX_DELETE_ENCODING_CONTEXT_PDU, delete_encoding_context)
DEFINE_BARRIER(solid_fill, RDPGFX_SOLID_FILL_PDU, solid_fill)
DEFINE_BARRIER(surface_to_surface, RDPGFX_SURFACE_TO_SURFACE_PDU, surface_to_surface)
DEFINE_BARRIER(surface_to_cache, RDPGFX_SURFACE_TO_CACHE_PDU, surface_to_cache)
DEFINE_BARRIER(cache_to_surface, RDPGFX_CACHE_TO_SURFACE_PDU, cache_to_surface)
DEFINE_BARRIER(map_surface_to_output, RDPGFX_MAP_SURFACE_TO_OUTPUT_PDU, map_surface_to_output)
DEFINE_BARRIER(map_surface_to_scaled_output, RDPGFX_MAP_SURFACE_TO_SCALED_OUTPUT_PDU, map_surface_to_scaled_output)
DEFINE_BARRIER(map_surface_to_window, RDPGFX_MAP_SURFACE_TO_WINDOW_PDU, map_surface_to_window)
DEFINE_BARRIER(map_surface_to_scaled_window, RDPGFX_MAP_SURFACE_TO_SCALED_WINDOW_PDU, map_surface_to_scaled_window)

static UINT reject_open(RdpgfxClientContext* channel, BOOL* advertise, BOOL* ack) {
    (void)channel; *advertise = *ack = FALSE; return ERROR_INTERNAL_ERROR;
}

void calabi_gfx_connected(rdpContext* context, const ChannelConnectedEventArgs* args) {
    CalabiGraphics* g = calabi_gfx_from_context(context);
    if (!args || strcmp(args->name, RDPGFX_DVC_CHANNEL_NAME) || !g->enabled) return;
    RdpgfxClientContext* channel = args->pInterface;
    if (!channel || g->channel) return;
    if (!context->gdi || !gdi_graphics_pipeline_init(context->gdi, channel)) {
        freerdp_client_codecs_free(channel->codecs); channel->codecs = NULL; channel->custom = NULL;
        if (context->gdi) context->gdi->gfx = NULL;
        channel->OnOpen = reject_open; atomic_store(&g->failed, TRUE); return;
    }
    g->channel = channel;
    g->async_h264 = NULL;
    g->async_frame_only = FALSE;
    g->caps = channel->CapsConfirm;
    g->reset_graphics = channel->ResetGraphics;
    g->start_frame = channel->StartFrame;
    g->surface = channel->SurfaceCommand;
    g->end = channel->EndFrame;
    g->delete_surface = channel->DeleteSurface;
    g->delete_encoding_context = channel->DeleteEncodingContext;
    g->solid_fill = channel->SolidFill;
    g->surface_to_surface = channel->SurfaceToSurface;
    g->surface_to_cache = channel->SurfaceToCache;
    g->cache_to_surface = channel->CacheToSurface;
    g->map_surface_to_output = channel->MapSurfaceToOutput;
    g->map_surface_to_scaled_output = channel->MapSurfaceToScaledOutput;
    g->map_surface_to_window = channel->MapSurfaceToWindow;
    g->map_surface_to_scaled_window = channel->MapSurfaceToScaledWindow;

    channel->CapsConfirm = confirm;
    channel->ResetGraphics = barrier_reset_graphics;
    channel->StartFrame = start_frame;
    channel->SurfaceCommand = surface;
    channel->EndFrame = end_frame;
    channel->DeleteSurface = barrier_delete_surface;
    channel->DeleteEncodingContext = barrier_delete_encoding_context;
    channel->SolidFill = barrier_solid_fill;
    channel->SurfaceToSurface = barrier_surface_to_surface;
    channel->SurfaceToCache = barrier_surface_to_cache;
    channel->CacheToSurface = barrier_cache_to_surface;
    channel->MapSurfaceToOutput = barrier_map_surface_to_output;
    channel->MapSurfaceToScaledOutput = barrier_map_surface_to_scaled_output;
    channel->MapSurfaceToWindow = barrier_map_surface_to_window;
    channel->MapSurfaceToScaledWindow = barrier_map_surface_to_scaled_window;
    g->notify(context, 1);
}

void calabi_gfx_disconnected(rdpContext* context, const ChannelDisconnectedEventArgs* args) {
    CalabiGraphics* g = calabi_gfx_from_context(context);
    if (!args || strcmp(args->name, RDPGFX_DVC_CHANNEL_NAME) || !g->channel || g->channel != args->pInterface) return;
    (void)calabi_gfx_drain(g);
    g->async_frame_only = FALSE;
    g->channel->CapsConfirm = g->caps;
    g->channel->ResetGraphics = g->reset_graphics;
    g->channel->StartFrame = g->start_frame;
    g->channel->SurfaceCommand = g->surface;
    g->channel->EndFrame = g->end;
    g->channel->DeleteSurface = g->delete_surface;
    g->channel->DeleteEncodingContext = g->delete_encoding_context;
    g->channel->SolidFill = g->solid_fill;
    g->channel->SurfaceToSurface = g->surface_to_surface;
    g->channel->SurfaceToCache = g->surface_to_cache;
    g->channel->CacheToSurface = g->cache_to_surface;
    g->channel->MapSurfaceToOutput = g->map_surface_to_output;
    g->channel->MapSurfaceToScaledOutput = g->map_surface_to_scaled_output;
    g->channel->MapSurfaceToWindow = g->map_surface_to_window;
    g->channel->MapSurfaceToScaledWindow = g->map_surface_to_scaled_window;
    if (context->gdi) { gdi_graphics_pipeline_uninit(context->gdi, g->channel); context->gdi->inGfxFrame = FALSE; }
    atomic_store(&g->avc, 0);
    g->channel = NULL;
}

BOOL calabi_gfx_configure(CalabiGraphics* g, rdpSettings* settings, BOOL enabled) {
    if (enabled) {
        setenv("CALABI_RDP_ANDROID_AVC_EAGER", "1", 1);
        H264_CONTEXT* probe = h264_context_new(FALSE);
        enabled = probe != NULL;
        h264_context_free(probe);
        setenv("CALABI_RDP_ANDROID_AVC_EAGER", "0", 1);
    }
    g->enabled = enabled;
    return freerdp_settings_set_bool(settings, FreeRDP_SynchronousDynamicChannels, TRUE) &&
        freerdp_settings_set_bool(settings, FreeRDP_SupportDynamicChannels, enabled) &&
        freerdp_settings_set_bool(settings, FreeRDP_SupportGraphicsPipeline, enabled) &&
        freerdp_settings_set_bool(settings, FreeRDP_GfxH264, enabled) &&
        freerdp_settings_set_bool(settings, FreeRDP_GfxThinClient, enabled) &&
        freerdp_settings_set_bool(settings, FreeRDP_GfxAVC444, enabled) &&
        freerdp_settings_set_bool(settings, FreeRDP_GfxAVC444v2, enabled);
}
