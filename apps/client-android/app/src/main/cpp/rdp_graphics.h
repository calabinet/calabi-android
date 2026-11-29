#pragma once
#include <stdatomic.h>
#include <freerdp/freerdp.h>
#include <freerdp/client/rdpgfx.h>
#include <freerdp/channels/channels.h>
#include <freerdp/codec/h264.h>

typedef struct {
    RdpgfxClientContext* channel;
    pcRdpgfxCapsConfirm caps;
    pcRdpgfxResetGraphics reset_graphics;
    pcRdpgfxStartFrame start_frame;
    pcRdpgfxSurfaceCommand surface;
    pcRdpgfxEndFrame end;
    pcRdpgfxDeleteSurface delete_surface;
    pcRdpgfxDeleteEncodingContext delete_encoding_context;
    pcRdpgfxSolidFill solid_fill;
    pcRdpgfxSurfaceToSurface surface_to_surface;
    pcRdpgfxSurfaceToCache surface_to_cache;
    pcRdpgfxCacheToSurface cache_to_surface;
    pcRdpgfxMapSurfaceToOutput map_surface_to_output;
    pcRdpgfxMapSurfaceToScaledOutput map_surface_to_scaled_output;
    pcRdpgfxMapSurfaceToWindow map_surface_to_window;
    pcRdpgfxMapSurfaceToScaledWindow map_surface_to_scaled_window;
    H264_CONTEXT* async_h264;
    BOOL async_frame_only;
    atomic_bool enabled, fallback;
    atomic_bool failed;
    atomic_uint_fast64_t frames, avc;
    BOOL (*present)(rdpContext*);
    void (*notify)(rdpContext*, int);
} CalabiGraphics;

CalabiGraphics* calabi_gfx_from_context(rdpContext* context);

BOOL calabi_gfx_configure(CalabiGraphics* g, rdpSettings* settings, BOOL enabled);
void calabi_gfx_connected(rdpContext* context, const ChannelConnectedEventArgs* args);
void calabi_gfx_disconnected(rdpContext* context, const ChannelDisconnectedEventArgs* args);
BOOL calabi_gfx_drain(CalabiGraphics* g);
