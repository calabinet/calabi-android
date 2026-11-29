"""Small, reproducible adjustments to the hash-verified FreeRDP source archive."""
import tarfile
from pathlib import Path


def apply(source, archive):
    relative = 'libfreerdp/codec/h264_mediacodec.c'
    with tarfile.open(archive) as bundle:
        text = bundle.extractfile('freerdp-3.33.0/' + relative).read().decode('utf-8')
    changes = [
        ('#include <freerdp/config.h>', '#include <freerdp/config.h>\n#include <stdlib.h>\n#include <unistd.h>\n#include <android/log.h>\n#include <media/NdkImageReader.h>\n#include <android/hardware_buffer.h>'),
        ('\tBOOL decoderStarted;', '\tBOOL decoderStarted;\n\tBOOL firstFrameReported;\n\tuint64_t decodeSequence;\n\tAImageReader* imageReader;\n\tvoid* asyncPipe;'),
        ('WINPR_ATTR_NODISCARD\nstatic int mediacodec_decompress(H264_CONTEXT* h264, const BYTE* pSrcData, UINT32 SrcSize)',
         Path(__file__).with_name('rdp_mediacodec_surface.c.inc').read_text(encoding='utf-8') +
         '\nWINPR_ATTR_NODISCARD\nstatic int mediacodec_decompress(H264_CONTEXT* h264, const BYTE* pSrcData, UINT32 SrcSize)'),
        ('\t\t\t\tsys->currentOutputBufferIndex = outputBufferId;\n\n\t\t\t\tsize_t outputBufferSize',
         '\t\t\tif (sys->imageReader) {\n'
         '\t\t\t\tif ((uint64_t)bufferInfo.presentationTimeUs != pictureTime ||\n'
         '\t\t\t\t    AMediaCodec_releaseOutputBuffer(sys->decoder, outputBufferId, true) != AMEDIA_OK) return -1;\n'
         '\t\t\t\treturn calabi_surface_picture(h264, sys, pictureTime);\n'
         '\t\t\t}\n'
         '\t\t\tsys->currentOutputBufferIndex = outputBufferId;\n\n\t\t\tsize_t outputBufferSize'),
        ('\trelease_current_outputbuffer(h264);\n\n\tif ((h264->width',
         '\tif (calabi_avc_pipe_drain(sys) < 0) return -1;\n'
         '\tif (!sys->decoderStarted && !mediacodec_start_decoder(h264)) return -1;\n'
         '\trelease_current_outputbuffer(h264);\n'
         '\tconst uint64_t pictureTime = ++sys->decodeSequence * 33333;\n'
         '\tunsigned nalMask = 0;\n'
         '\tfor (UINT32 i = 0; i + 4 < SrcSize; i++)\n'
         '\t\tif (pSrcData[i] == 0 && pSrcData[i+1] == 0 && pSrcData[i+2] == 1) nalMask |= 1u << (pSrcData[i+3] & 31);\n'
         '\tif (sys->decodeSequence <= 3) __android_log_print(ANDROID_LOG_INFO, "CalabiRdp", "avc_input sequence=%llu size=%u nal_mask=0x%x", (unsigned long long)sys->decodeSequence, SrcSize, nalMask);\n\n\tif ((h264->width'),
        ('sys->decoder, inputBufferId, 0, numberOfBytesToCopy, 0, 0);',
         'sys->decoder, inputBufferId, 0, numberOfBytesToCopy, pictureTime, 0);'),
        ('\t\t\t\t/* The picture starts at the reported offset, not at the buffer base. */',
         '\t\t\t\t/* RDP dirty regions describe this exact picture, never a buffered predecessor. */\n'
         '\t\t\t\tif ((uint64_t)bufferInfo.presentationTimeUs != pictureTime) {\n'
         '\t\t\t\t\t__android_log_print(ANDROID_LOG_WARN, "CalabiRdp", "avc_picture_mismatch expected=%llu actual=%lld", (unsigned long long)pictureTime, (long long)bufferInfo.presentationTimeUs);\n'
         '\t\t\t\t\treturn -1;\n'
         '\t\t\t\t}\n'
         '\t\t\t\t/* The picture starts at the reported offset, not at the buffer base. */'),
        ('"AMediaCodec_dequeueOutputBuffer no buffer ready yet");\n\t\t\t\t\treturn 0;',
         '"AMediaCodec_dequeueOutputBuffer no buffer ready yet");\n'
         '\t\t\t\t\t__android_log_print(ANDROID_LOG_WARN, "CalabiRdp", "avc_picture_timeout sequence=%llu", (unsigned long long)sys->decodeSequence);\n'
         '\t\t\t\t\treturn -1;'),
        ('\t/* Low-latency decode for remote desktop: drop frame reordering, ask for realtime scheduling. */\n'
         '\tAMediaFormat_setInt32(format, MEDIACODEC_KEY_LOW_LATENCY, 1);',
         '\t/* Only set Android 11+ standard low-latency when the selected hardware codec advertises\n'
         '\t * FEATURE_LowLatency; codecs like OMX.hisi on Android 12 reject it with 0x80001001. */\n'
         '\tconst char* stdLowLat = getenv("CALABI_RDP_ANDROID_AVC_LOW_LATENCY");\n'
         '\tif (stdLowLat && strcmp(stdLowLat, "1") == 0)\n'
         '\t\tAMediaFormat_setInt32(format, MEDIACODEC_KEY_LOW_LATENCY, 1);'),
        ('\tif (sys->decoder != nullptr)\n\t{\n\t\trelease_current_outputbuffer(h264);',
         '\tcalabi_avc_pipe_stop(sys);\n\n\tif (sys->decoder != nullptr)\n\t{\n\t\trelease_current_outputbuffer(h264);'),
        ('\tsys->decoder = AMediaCodec_createDecoderByType(CODEC_NAME);',
         '\tconst char* selected = getenv("CALABI_RDP_ANDROID_AVC_DECODER");\n'
         '\tif (!selected || !selected[0]) goto EXCEPTION;\n'
         '\tconst char* eager = getenv("CALABI_RDP_ANDROID_AVC_EAGER");\n'
         '\tif (!eager || strcmp(eager, "1") != 0)\n'
         '\t\treturn TRUE;\n'
         '\tif (!mediacodec_start_decoder(h264))\n'
         '\t\tgoto EXCEPTION;\n'
         '\treturn TRUE;\n'
         'EXCEPTION:\n'
         '\tmediacodec_uninit(h264);\n'
         '\treturn FALSE;\n'
         '}\n\n'
         'static BOOL mediacodec_start_decoder(H264_CONTEXT* h264)\n'
         '{\n'
         '\tH264_CONTEXT_MEDIACODEC* sys = (H264_CONTEXT_MEDIACODEC*)h264->pSystemData;\n'
         '\tmedia_status_t status = AMEDIA_OK;\n'
         '\tif (!sys) return FALSE;\n'
         '\tif (sys->decoderStarted) return TRUE;\n'
         '\tif (h264->width >= (UINT32)MEDIACODEC_MINIMUM_WIDTH && h264->width <= (UINT32)MEDIACODEC_MAXIMUM_DIMENSION &&\n'
         '\t    h264->height >= (UINT32)MEDIACODEC_MINIMUM_HEIGHT && h264->height <= (UINT32)MEDIACODEC_MAXIMUM_DIMENSION) {\n'
         '\t\tsys->width = sys->outputWidth = (int32_t)h264->width;\n'
         '\t\tsys->height = sys->outputHeight = (int32_t)h264->height;\n'
         '\t}\n'
         '\tconst char* selected = getenv("CALABI_RDP_ANDROID_AVC_DECODER");\n'
         '\tsys->decoder = (selected && selected[0]) ? AMediaCodec_createCodecByName(selected) : nullptr;'),
        ('\tstatus = AMediaCodec_configure(sys->decoder, sys->inputFormat, nullptr, nullptr, 0);',
         '\t/* Kirin Android Q/S uses Huawei vendor low-latency extension with an ANativeWindow.\n'
         '\t * Other vendors use standard low-latency only when advertised. Always retain timestamp checks. */\n'
         '\tconst BOOL hisi = selected && strncmp(selected, "OMX.hisi.", 9) == 0;\n'
         '\tif (hisi) {\n'
         '\t\tAMediaFormat_setInt32(sys->inputFormat, "vendor.hisi-ext-low-latency-video-dec.video-scene-for-low-latency-req", 1);\n'
         '\t\tAMediaFormat_setInt32(sys->inputFormat, "vendor.hisi-ext-low-latency-video-dec.video-scene-for-low-latency-rdy", -1);\n'
         '\t}\n'
         '\tANativeWindow* outputWindow = NULL;\n'
         '\tif (hisi) {\n'
         '\t\tif (AImageReader_newWithUsage(sys->width, sys->height, AIMAGE_FORMAT_YUV_420_888, AHARDWAREBUFFER_USAGE_CPU_READ_OFTEN, 1, &sys->imageReader) != AMEDIA_OK ||\n'
         '\t\t    AImageReader_getWindow(sys->imageReader, &outputWindow) != AMEDIA_OK) goto EXCEPTION;\n'
         '\t}\n'
         '\tstatus = AMediaCodec_configure(sys->decoder, sys->inputFormat, outputWindow, nullptr, 0);\n'
         '\tif (status != AMEDIA_OK) {\n'
         '\t\tconst char* stdLowLat = getenv("CALABI_RDP_ANDROID_AVC_LOW_LATENCY");\n'
         '\t\tif (stdLowLat && strcmp(stdLowLat, "1") == 0) {\n'
         '\t\t\t__android_log_print(ANDROID_LOG_WARN, "CalabiRdp", "avc_configure_retry_no_low_latency status=%d", status);\n'
         '\t\t\tAMediaFormat* retryFmt = AMediaFormat_new();\n'
         '\t\t\tif (retryFmt) {\n'
         '\t\t\t\tAMediaFormat_setString(retryFmt, AMEDIAFORMAT_KEY_MIME, CODEC_NAME);\n'
         '\t\t\t\tAMediaFormat_setInt32(retryFmt, AMEDIAFORMAT_KEY_WIDTH, sys->width);\n'
         '\t\t\t\tAMediaFormat_setInt32(retryFmt, AMEDIAFORMAT_KEY_HEIGHT, sys->height);\n'
         '\t\t\t\tAMediaFormat_setInt32(retryFmt, AMEDIAFORMAT_KEY_COLOR_FORMAT, COLOR_FormatYUV420Planar);\n'
         '\t\t\t\tif (__builtin_available(android 28, *)) AMediaFormat_setInt32(retryFmt, AMEDIAFORMAT_KEY_PRIORITY, 0);\n'
         '\t\t\t\tif (hisi) {\n'
         '\t\t\t\t\tAMediaFormat_setInt32(retryFmt, "vendor.hisi-ext-low-latency-video-dec.video-scene-for-low-latency-req", 1);\n'
         '\t\t\t\t\tAMediaFormat_setInt32(retryFmt, "vendor.hisi-ext-low-latency-video-dec.video-scene-for-low-latency-rdy", -1);\n'
         '\t\t\t\t}\n'
         '\t\t\t\tset_mediacodec_format(h264, &sys->inputFormat, retryFmt);\n'
         '\t\t\t\tstatus = AMediaCodec_configure(sys->decoder, sys->inputFormat, outputWindow, nullptr, 0);\n'
         '\t\t\t}\n'
         '\t\t}\n'
         '\t}'),
        ('\tsys->decodeI420Buffer = nullptr;\n\tfree(sys->spsPpsData);',
         '\tsys->decodeI420Buffer = nullptr;\n\tif (sys->imageReader) { AImageReader_delete(sys->imageReader); sys->imageReader = nullptr; }\n\tfree(sys->spsPpsData);'),
        ('\tsys->decoderStarted = TRUE;\n\treturn TRUE;',
         '\tif (hisi) {\n'
         '\t\tint32_t ready = -1;\n'
         '\t\tAMediaFormat* query = AMediaCodec_getInputFormat(sys->decoder);\n'
         '\t\tif (query) {\n'
         '\t\t\tAMediaFormat_getInt32(query, "vendor.hisi-ext-low-latency-video-dec.video-scene-for-low-latency-rdy", &ready);\n'
         '\t\t\tAMediaFormat_delete(query);\n'
         '\t\t}\n'
         '\t\tif (ready < 0) {\n'
         '\t\t\tAMediaFormat* outQ = AMediaCodec_getOutputFormat(sys->decoder);\n'
         '\t\t\tif (outQ) {\n'
         '\t\t\t\tAMediaFormat_getInt32(outQ, "vendor.hisi-ext-low-latency-video-dec.video-scene-for-low-latency-rdy", &ready);\n'
         '\t\t\t\tAMediaFormat_delete(outQ);\n'
         '\t\t\t}\n'
         '\t\t}\n'
         '\t\t__android_log_print(ANDROID_LOG_INFO, "CalabiRdp", "avc_low_latency_hisi ready=%d size=%dx%d", ready, sys->width, sys->height);\n'
         '\t}\n'
         '\tsys->decoderStarted = TRUE;\n\treturn TRUE;'),
        ('WLog_Print(h264->log, WLOG_DEBUG, "MediaCodec using %s codec [%s]", CODEC_NAME, codec_name);',
         '__android_log_print(ANDROID_LOG_INFO, "CalabiRdp", "avc_decoder=%s", codec_name);'),
        ('\t\t\t\th264->YUVHeight = (UINT32)sys->outputHeight;',
         '\t\t\t\th264->YUVHeight = (UINT32)sys->outputHeight;\n'
         '\t\t\t\tif (!sys->firstFrameReported) {\n'
         '\t\t\t\t\tsys->firstFrameReported = TRUE;\n'
         '\t\t\t\t\t__android_log_print(ANDROID_LOG_INFO, "CalabiRdp", "avc_decoded_first %ux%u format=%d", h264->YUVWidth, h264->YUVHeight, sys->colorFormat);\n'
         '\t\t\t\t}'),
    ]
    for before, after in changes:
        if text.count(before) != 1:
            raise RuntimeError('Pinned MediaCodec patch no longer matches upstream source: ' + repr(before[:100]))
        text = text.replace(before, after)
    target = source / relative
    # Do not touch timestamps on a no-op rebuild.
    if target.read_text(encoding='utf-8') != text:
        target.write_text(text, encoding='utf-8', newline='\n')
    relative = 'libfreerdp/gdi/gfx.c'
    with tarfile.open(archive) as bundle:
        text = bundle.extractfile('freerdp-3.33.0/' + relative).read().decode('utf-8')
    for mode in ('420', '444'):
        before = f'WLog_WARN(TAG, "avc{mode}_decompress failure: %" PRId32 ", ignoring update.", rc);\n\t\treturn CHANNEL_RC_OK;'
        if text.count(before) != 1:
            raise RuntimeError('Pinned AVC error propagation patch no longer matches')
        text = text.replace(before, f'WLog_WARN(TAG, "avc{mode}_decompress failure: %" PRId32, rc);\n\t\treturn ERROR_INTERNAL_ERROR;')
    target = source / relative
    if target.read_text(encoding='utf-8') != text:
        target.write_text(text, encoding='utf-8', newline='\n')
    relative = 'libfreerdp/codec/yuv.c'
    with tarfile.open(archive) as bundle:
        text = bundle.extractfile('freerdp-3.33.0/' + relative).read().decode('utf-8')
    # 1. MS-RDPEGFX 3.3.8.3.3 renders a main-view rectangle as YUV420 until
    #    its auxiliary view arrives. The combined planes still cache that main
    #    view for subsequent chroma-only updates.
    # 2. Split large combine rectangles into 256-row horizontal strips (even / 16-row
    #    aligned) so full-screen 1080p video combines across cores in parallel instead
    #    of stalling on 1 worker thread.
    # 3. Only iterate waitCount slots in free_objects() instead of all 8,160 preallocated slots.
    yuv_changes = [
        ('\tpYUVCDstData[0] = pYUVDstData[0];',
         '\tif (type == AVC444_LUMA)\n'
         '\t\treturn pool_decode(context, yuv420_process_work_callback, pYUVData, iStride,\n'
         '\t\t                   srcYuvHeight, DstFormat, dest, nDstStep, regionRects, numRegionRects);\n\n'
         '\tpYUVCDstData[0] = pYUVDstData[0];'),
        ('\t/* case where we use threads */\n'
         '\tfor (UINT32 x = 0; x < numRegionRects; x++)\n'
         '\t{\n'
         '\t\tYUV_COMBINE_WORK_PARAM* current = nullptr;\n'
         '\n'
         '\t\tif (context->work_object_count <= waitCount)\n'
         '\t\t{\n'
         '\t\t\tfree_objects(context->work_objects, context->work_object_count);\n'
         '\t\t\twaitCount = 0;\n'
         '\t\t}\n'
         '\t\tcurrent = &context->work_combined_params[waitCount];\n'
         '\t\t*current = pool_decode_rect_param(&regionRects[x], context, type, pYUVData, iStride,\n'
         '\t\t                                  pYUVDstData, iDstStride);\n'
         '\n'
         '\t\tif (!submit_object(&context->work_objects[waitCount], cb, current, context))\n'
         '\t\t\tgoto fail;\n'
         '\t\twaitCount++;\n'
         '\t}\n'
         '\n'
         '\trc = TRUE;\n'
         'fail:\n'
         '\tfree_objects(context->work_objects, context->work_object_count);',
         '\t/* case where we use threads: split large single rect into 4 strips (3 pool + 1 local)\n'
         '\t * to avoid waking little cores on mobile big.LITTLE SoCs. */\n'
         '\tif (numRegionRects == 1)\n'
         '\t{\n'
         '\t\tconst RECTANGLE_16 r = regionRects[0];\n'
         '\t\tconst UINT32 rw = (r.right > r.left) ? (UINT32)(r.right - r.left) : 0;\n'
         '\t\tconst UINT32 rh = (r.bottom > r.top) ? (UINT32)(r.bottom - r.top) : 0;\n'
         '\t\tif (rh >= 128 && rw * rh >= 65536)\n'
         '\t\t{\n'
         '\t\t\tconst UINT32 step = (((rh + 3u) / 4u) + 15u) & ~15u;\n'
         '\t\t\tRECTANGLE_16 first = r;\n'
         '\t\t\tUINT32 cut = ((UINT32)r.top + step) & ~1u;\n'
         '\t\t\tif (cut > (UINT32)r.top && cut < (UINT32)r.bottom)\n'
         '\t\t\t\tfirst.bottom = (UINT16)cut;\n'
         '\t\t\tUINT32 top = first.bottom;\n'
         '\t\t\twhile (top < (UINT32)r.bottom && waitCount < context->work_object_count)\n'
         '\t\t\t{\n'
         '\t\t\t\tRECTANGLE_16 strip = r;\n'
         '\t\t\t\tstrip.top = (UINT16)top;\n'
         '\t\t\t\tUINT32 next = (top + step) & ~1u;\n'
         '\t\t\t\tif (next > top && next < (UINT32)r.bottom)\n'
         '\t\t\t\t\tstrip.bottom = (UINT16)next;\n'
         '\t\t\t\tYUV_COMBINE_WORK_PARAM* current = &context->work_combined_params[waitCount];\n'
         '\t\t\t\t*current = pool_decode_rect_param(&strip, context, type, pYUVData, iStride,\n'
         '\t\t\t\t                                  pYUVDstData, iDstStride);\n'
         '\t\t\t\tif (!submit_object(&context->work_objects[waitCount], cb, current, context))\n'
         '\t\t\t\t\tgoto fail;\n'
         '\t\t\t\twaitCount++;\n'
         '\t\t\t\ttop = strip.bottom;\n'
         '\t\t\t}\n'
         '\t\t\tYUV_COMBINE_WORK_PARAM local = pool_decode_rect_param(&first, context, type, pYUVData, iStride,\n'
         '\t\t\t                                                      pYUVDstData, iDstStride);\n'
         '\t\t\tcb(nullptr, &local, nullptr);\n'
         '\t\t\trc = TRUE;\n'
         '\t\t\tgoto fail;\n'
         '\t\t}\n'
         '\t}\n'
         '\tfor (UINT32 x = 0; x < numRegionRects; x++)\n'
         '\t{\n'
         '\t\tif (context->work_object_count <= waitCount)\n'
         '\t\t{\n'
         '\t\t\tfree_objects(context->work_objects, waitCount);\n'
         '\t\t\twaitCount = 0;\n'
         '\t\t}\n'
         '\t\tYUV_COMBINE_WORK_PARAM* current = &context->work_combined_params[waitCount];\n'
         '\t\t*current = pool_decode_rect_param(&regionRects[x], context, type, pYUVData, iStride,\n'
         '\t\t                                  pYUVDstData, iDstStride);\n'
         '\t\tif (!submit_object(&context->work_objects[waitCount], cb, current, context))\n'
         '\t\t\tgoto fail;\n'
         '\t\twaitCount++;\n'
         '\t}\n'
         '\n'
         '\trc = TRUE;\n'
         'fail:\n'
         '\tfree_objects(context->work_objects, waitCount);'),
        ('\t/* case where we use threads */\n'
         '\tfor (UINT32 x = 0; x < numRegionRects; x++)\n'
         '\t{\n'
         '\t\tRECTANGLE_16 r = clamp(context, &regionRects[x], yuvHeight);',
         '\t/* case where we use threads: split large single rect into 4 horizontal strips\n'
         '\t * (3 threadpool + 1 local) to keep work on big cores with minimal pool overhead. */\n'
         '\tif (numRegionRects == 1)\n'
         '\t{\n'
         '\t\tconst RECTANGLE_16 r = clamp(context, &regionRects[0], yuvHeight);\n'
         '\t\tconst UINT32 rw = (r.right > r.left) ? (UINT32)(r.right - r.left) : 0;\n'
         '\t\tconst UINT32 rh = (r.bottom > r.top) ? (UINT32)(r.bottom - r.top) : 0;\n'
         '\t\tif (rh >= 128 && rw * rh >= 65536)\n'
         '\t\t{\n'
         '\t\t\tconst UINT32 step = (((rh + 3u) / 4u) + 15u) & ~15u;\n'
         '\t\t\tRECTANGLE_16 first = r;\n'
         '\t\t\tUINT32 cut = ((UINT32)r.top + step) & ~1u;\n'
         '\t\t\tif (cut > (UINT32)r.top && cut < (UINT32)r.bottom)\n'
         '\t\t\t\tfirst.bottom = (UINT16)cut;\n'
         '\t\t\tUINT32 top = first.bottom;\n'
         '\t\t\twhile (top < (UINT32)r.bottom && waitCount < context->work_object_count)\n'
         '\t\t\t{\n'
         '\t\t\t\tRECTANGLE_16 strip = r;\n'
         '\t\t\t\tstrip.top = (UINT16)top;\n'
         '\t\t\t\tUINT32 next = (top + step) & ~1u;\n'
         '\t\t\t\tif (next > top && next < (UINT32)r.bottom)\n'
         '\t\t\t\t\tstrip.bottom = (UINT16)next;\n'
         '\t\t\t\tYUV_PROCESS_WORK_PARAM* cur = &context->work_dec_params[waitCount];\n'
         '\t\t\t\t*cur = pool_decode_param(&strip, context, pYUVData, iStride, DstFormat, dest, nDstStep);\n'
         '\t\t\t\tif (!submit_object(&context->work_objects[waitCount], cb, cur, context))\n'
         '\t\t\t\t\tgoto fail;\n'
         '\t\t\t\twaitCount++;\n'
         '\t\t\t\ttop = strip.bottom;\n'
         '\t\t\t}\n'
         '\t\t\tYUV_PROCESS_WORK_PARAM local = pool_decode_param(&first, context, pYUVData, iStride, DstFormat, dest, nDstStep);\n'
         '\t\t\tcb(nullptr, &local, nullptr);\n'
         '\t\t\trc = TRUE;\n'
         '\t\t\tgoto fail;\n'
         '\t\t}\n'
         '\t}\n'
         '\tfor (UINT32 x = 0; x < numRegionRects; x++)\n'
         '\t{\n'
         '\t\tRECTANGLE_16 r = clamp(context, &regionRects[x], yuvHeight);'),
        ('\t\t\tr.left += YUV_TILE_SIZE;\n'
         '\t\t}\n'
         '\t}\n'
         '\trc = TRUE;\n'
         'fail:\n'
         '\tfree_objects(context->work_objects, context->work_object_count);',
         '\t\t\tr.left += YUV_TILE_SIZE;\n'
         '\t\t}\n'
         '\t}\n'
         '\trc = TRUE;\n'
         'fail:\n'
         '\tfree_objects(context->work_objects, waitCount);'),
    ]
    for before, after in yuv_changes:
        if text.count(before) != 1:
            raise RuntimeError('Pinned YUV patch no longer matches upstream source: ' + repr(before[:100]))
        text = text.replace(before, after)
    target = source / relative
    if target.read_text(encoding='utf-8') != text:
        target.write_text(text, encoding='utf-8', newline='\n')
    relative = 'libfreerdp/codec/CMakeLists.txt'
    with tarfile.open(archive) as bundle:
        text = bundle.extractfile('freerdp-3.33.0/' + relative).read().decode('utf-8')
    before = '  find_library(MEDIACODEC mediandk REQUIRED)\n  list(APPEND CODEC_LIBS ${MEDIACODEC})'
    if text.count(before) != 1:
        raise RuntimeError('Pinned MediaCodec CMake linkage patch no longer matches')
    text = text.replace(
        before,
        '  find_library(MEDIACODEC mediandk REQUIRED)\n'
        '  find_library(ANDROID_LIB android REQUIRED)\n'
        '  list(APPEND CODEC_LIBS ${MEDIACODEC} ${ANDROID_LIB})',
    )
    target = source / relative
    if target.read_text(encoding='utf-8') != text:
        target.write_text(text, encoding='utf-8', newline='\n')
