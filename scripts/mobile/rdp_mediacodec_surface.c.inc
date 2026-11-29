/* Inserted into the pinned MediaCodec backend by rdp_mediacodec_patch.py.
 * Kirin's single-frame low-latency mode requires an ANativeWindow. Read its
 * ImageReader planes using their actual strides; never assume NV12 layout.
 * On Kirin EMUI 10 (vendor AHB format 0x30d), VDEC/gralloc align the luma
 * plane height to 32 rows, while NdkImageReader reports unaligned plane[1]
 * pointers and truncated chroma lengths when desc.height % 32 != 0. */
#include <pthread.h>
#include <sched.h>
#include <sys/resource.h>
#include <freerdp/gdi/gfx.h>
#include <freerdp/primitives.h>
#include <freerdp/codec/yuv.h>
#include <freerdp/codec/color.h>
#if defined(__ARM_NEON) || defined(__aarch64__)
#include <arm_neon.h>
#endif

static BOOL mediacodec_start_decoder(H264_CONTEXT* h264);

static inline void calabi_deinterleave_uv_row(BYTE* dstU, BYTE* dstV, const BYTE* srcUV,
                                              UINT32 uvWidth, BOOL swapUV)
{
    UINT32 x = 0;
#if defined(__ARM_NEON) || defined(__aarch64__)
    for (; x + 16u <= uvWidth; x += 16u)
    {
        uint8x16x2_t pair = vld2q_u8(srcUV + (size_t)x * 2u);
        vst1q_u8(dstU + x, swapUV ? pair.val[1] : pair.val[0]);
        vst1q_u8(dstV + x, swapUV ? pair.val[0] : pair.val[1]);
    }
#endif
    const size_t uOff = swapUV ? 1u : 0u;
    const size_t vOff = swapUV ? 0u : 1u;
    for (; x < uvWidth; x++)
    {
        dstU[x] = srcUV[(size_t)x * 2u + uOff];
        dstV[x] = srcUV[(size_t)x * 2u + vOff];
    }
}

static int calabi_surface_picture(H264_CONTEXT* h264, H264_CONTEXT_MEDIACODEC* sys,
                                  uint64_t pictureTime)
{
    AImage* image = NULL;
    media_status_t rc = AMEDIA_IMGREADER_NO_BUFFER_AVAILABLE;
    for (int attempt = 0; attempt < 1000; attempt++)
    {
        rc = AImageReader_acquireNextImage(sys->imageReader, &image);
        if (rc != AMEDIA_IMGREADER_NO_BUFFER_AVAILABLE) break;
        if (attempt < 8)
            sched_yield();
        else
            usleep(200);
    }
    if (rc != AMEDIA_OK || !image)
    {
        __android_log_print(ANDROID_LOG_WARN, "CalabiRdp", "avc_surface_acquire error=%d", rc);
        return -1;
    }
    int result = -1;
    AHardwareBuffer* lockedHb = NULL;
    int32_t imageWidth = 0, imageHeight = 0, count = 0;
    int64_t timestamp = 0;
    AImageCropRect crop = {0};
    if (AImage_getWidth(image, &imageWidth) != AMEDIA_OK ||
        AImage_getHeight(image, &imageHeight) != AMEDIA_OK ||
        AImage_getCropRect(image, &crop) != AMEDIA_OK ||
        AImage_getNumberOfPlanes(image, &count) != AMEDIA_OK || count != 3 ||
        AImage_getTimestamp(image, &timestamp) != AMEDIA_OK ||
        timestamp != (int64_t)(pictureTime * 1000) ||
        crop.left < 0 || crop.top < 0 || crop.right > imageWidth || crop.bottom > imageHeight ||
        crop.right <= crop.left || crop.bottom <= crop.top)
        goto done;
    const UINT32 width = (UINT32)(crop.right - crop.left);
    const UINT32 height = (UINT32)(crop.bottom - crop.top);
    if (width > MEDIACODEC_MAXIMUM_DIMENSION || height > MEDIACODEC_MAXIMUM_DIMENSION)
        goto done;
    const size_t yBytes = (size_t)width * height;
    const UINT32 uvWidth = (width + 1) / 2, uvHeight = (height + 1) / 2;
    const size_t uvBytes = (size_t)uvWidth * uvHeight;
    const size_t capacity = yBytes + 2 * uvBytes;
    if (sys->decodeI420Capacity < capacity)
    {
        BYTE* next = realloc(sys->decodeI420Buffer, capacity);
        if (!next) goto done;
        sys->decodeI420Buffer = next;
        sys->decodeI420Capacity = capacity;
    }
    uint8_t* planeData[3] = {NULL, NULL, NULL};
    int planeLength[3] = {0, 0, 0};
    int planeRowStride[3] = {0, 0, 0};
    int planePixelStride[3] = {0, 0, 0};
    for (int plane = 0; plane < 3; plane++)
    {
        if (AImage_getPlaneData(image, plane, &planeData[plane], &planeLength[plane]) != AMEDIA_OK ||
            !planeData[plane] || planeLength[plane] <= 0 ||
            AImage_getPlaneRowStride(image, plane, &planeRowStride[plane]) != AMEDIA_OK ||
            planeRowStride[plane] <= 0 ||
            AImage_getPlanePixelStride(image, plane, &planePixelStride[plane]) != AMEDIA_OK ||
            planePixelStride[plane] <= 0)
            goto done;
    }
    AHardwareBuffer* hb = NULL;
    AHardwareBuffer_Desc desc = {0};
    const BOOL haveHb = (AImage_getHardwareBuffer(image, &hb) == AMEDIA_OK && hb != NULL);
    if (haveHb)
        AHardwareBuffer_describe(hb, &desc);
    const uint8_t* uvLow = planeData[1] < planeData[2] ? planeData[1] : planeData[2];
    const uint32_t alignedHeight = haveHb ? ((desc.height + 31u) & ~31u) : 0u;
    const BOOL hisiUnalignedChroma =
        haveHb &&
        desc.format == 0x30du &&
        desc.width >= (uint32_t)crop.right &&
        desc.height >= (uint32_t)crop.bottom &&
        desc.height <= (uint32_t)MEDIACODEC_MAXIMUM_DIMENSION &&
        desc.stride == (uint32_t)planeRowStride[0] &&
        planeRowStride[1] == planeRowStride[0] &&
        planeRowStride[2] == planeRowStride[0] &&
        planePixelStride[0] == 1 &&
        planePixelStride[1] == 2 &&
        planePixelStride[2] == 2 &&
        uvLow > planeData[0] &&
        (planeData[2] == planeData[1] + 1 || planeData[1] == planeData[2] + 1) &&
        alignedHeight > desc.height &&
        (size_t)(uvLow - planeData[0]) == (size_t)planeRowStride[0] * desc.height;
    if (!sys->firstFrameReported)
    {
        for (int plane = 0; plane < 3; plane++)
            __android_log_print(ANDROID_LOG_INFO, "CalabiRdp",
                "avc_plane p=%d row=%d pixel=%d len=%d diff=%td image=%dx%d crop=%d,%d,%d,%d",
                plane, planeRowStride[plane], planePixelStride[plane], planeLength[plane],
                planeData[plane] - planeData[0], imageWidth, imageHeight,
                crop.left, crop.top, crop.right, crop.bottom);
        if (haveHb)
            __android_log_print(ANDROID_LOG_INFO, "CalabiRdp",
                "avc_ahb size=%ux%u stride=%u fmt=0x%x aligned_h=%u fix=%d",
                desc.width, desc.height, desc.stride, desc.format, alignedHeight, hisiUnalignedChroma ? 1 : 0);
    }
    if (hisiUnalignedChroma)
    {
        const UINT32 uvLeft = (UINT32)crop.left / 2u;
        const UINT32 uvTop = (UINT32)crop.top / 2u;
        if ((UINT32)crop.left + width > desc.stride ||
            (UINT32)crop.top + height > desc.height ||
            (uvLeft + uvWidth) * 2u > desc.stride ||
            uvTop + uvHeight > (alignedHeight + 1u) / 2u)
            goto done;
        void* raw = NULL;
        if (AHardwareBuffer_lock(hb, AHARDWAREBUFFER_USAGE_CPU_READ_OFTEN, -1, NULL, &raw) != 0 || !raw)
        {
            __android_log_print(ANDROID_LOG_WARN, "CalabiRdp", "avc_ahb_lock_failed");
            goto done;
        }
        lockedHb = hb;
        const BYTE* base = (const BYTE*)raw;
        const size_t stride = desc.stride;
        BYTE* dstY = sys->decodeI420Buffer;
        for (UINT32 y = 0; y < height; y++)
            memcpy(dstY + (size_t)y * width, base + (size_t)((UINT32)crop.top + y) * stride + (UINT32)crop.left, width);
        const BYTE* uvBase = base + (size_t)alignedHeight * stride;
        const BOOL swapUV = (planeData[1] > planeData[2]);
        BYTE* dstU = sys->decodeI420Buffer + yBytes;
        BYTE* dstV = sys->decodeI420Buffer + yBytes + uvBytes;
        for (UINT32 y = 0; y < uvHeight; y++)
        {
            const BYTE* row = uvBase + (size_t)(uvTop + y) * stride + (size_t)uvLeft * 2u;
            calabi_deinterleave_uv_row(dstU + (size_t)y * uvWidth, dstV + (size_t)y * uvWidth, row, uvWidth, swapUV);
        }
    }
    else if (planePixelStride[0] == 1 && planePixelStride[1] == 2 && planePixelStride[2] == 2 &&
             planeRowStride[1] == planeRowStride[2] &&
             (planeData[2] == planeData[1] + 1 || planeData[1] == planeData[2] + 1))
    {
        /* Single-pass copy for semi-planar NV12/NV21 (Y memcpy + NEON UV deinterleave). */
        const size_t lastY = (size_t)((UINT32)crop.top + height - 1u) * (size_t)planeRowStride[0] +
                             (size_t)((UINT32)crop.left + width - 1u);
        const UINT32 uvLeft = (UINT32)crop.left / 2u;
        const UINT32 uvTop = (UINT32)crop.top / 2u;
        const size_t lastUV = (size_t)(uvTop + uvHeight - 1u) * (size_t)planeRowStride[1] +
                              (size_t)(uvLeft + uvWidth - 1u) * 2u;
        if (lastY >= (size_t)planeLength[0] || lastUV >= (size_t)planeLength[1] || lastUV >= (size_t)planeLength[2])
            goto done;
        BYTE* dstY = sys->decodeI420Buffer;
        if (crop.left == 0 && (UINT32)planeRowStride[0] == width)
            memcpy(dstY, planeData[0] + (size_t)crop.top * width, yBytes);
        else
            for (UINT32 y = 0; y < height; y++)
                memcpy(dstY + (size_t)y * width,
                       planeData[0] + (size_t)((UINT32)crop.top + y) * (size_t)planeRowStride[0] + (size_t)crop.left,
                       width);
        const BOOL swapUV = (planeData[1] > planeData[2]);
        const BYTE* uvBase = swapUV ? planeData[2] : planeData[1];
        const size_t uvStride = (size_t)planeRowStride[1];
        BYTE* dstU = sys->decodeI420Buffer + yBytes;
        BYTE* dstV = sys->decodeI420Buffer + yBytes + uvBytes;
        for (UINT32 y = 0; y < uvHeight; y++)
        {
            const BYTE* row = uvBase + (size_t)(uvTop + y) * uvStride + (size_t)uvLeft * 2u;
            calabi_deinterleave_uv_row(dstU + (size_t)y * uvWidth, dstV + (size_t)y * uvWidth, row, uvWidth, swapUV);
        }
    }
    else
    {
        for (int plane = 0; plane < 3; plane++)
        {
            const uint8_t* data = planeData[plane];
            const int length = planeLength[plane];
            const int rowStride = planeRowStride[plane];
            const int pixelStride = planePixelStride[plane];
            const UINT32 rows = plane ? uvHeight : height;
            const UINT32 columns = plane ? uvWidth : width;
            const UINT32 left = plane ? (UINT32)crop.left / 2 : (UINT32)crop.left;
            const UINT32 top = plane ? (UINT32)crop.top / 2 : (UINT32)crop.top;
            const size_t last = (size_t)(top + rows - 1) * rowStride +
                                (size_t)(left + columns - 1) * pixelStride;
            if (last >= (size_t)length) goto done;
            BYTE* dest = sys->decodeI420Buffer + (plane ? yBytes + (plane - 1) * uvBytes : 0);
            for (UINT32 y = 0; y < rows; y++)
            {
                const BYTE* row = data + (size_t)(top + y) * rowStride + (size_t)left * pixelStride;
                if (pixelStride == 1)
                    memcpy(dest + (size_t)y * columns, row, columns);
                else
                    for (UINT32 x = 0; x < columns; x++) dest[(size_t)y * columns + x] = row[(size_t)x * pixelStride];
            }
        }
    }
    h264->pYUVData[0] = sys->decodeI420Buffer;
    h264->pYUVData[1] = sys->decodeI420Buffer + yBytes;
    h264->pYUVData[2] = sys->decodeI420Buffer + yBytes + uvBytes;
    h264->iStride[0] = width;
    h264->iStride[1] = h264->iStride[2] = uvWidth;
    h264->YUVWidth = width;
    h264->YUVHeight = height;
    if (!sys->firstFrameReported)
    {
        sys->firstFrameReported = TRUE;
        __android_log_print(ANDROID_LOG_INFO, "CalabiRdp", "avc_decoded_first %ux%u surface=1", width, height);
    }
    result = 1;
done:
    if (lockedHb)
        AHardwareBuffer_unlock(lockedHb, NULL);
    if (result < 0)
        __android_log_print(ANDROID_LOG_WARN, "CalabiRdp", "avc_surface_layout size=%dx%d planes=%d timestamp=%lld expected=%llu", imageWidth, imageHeight, count, (long long)timestamp, (unsigned long long)(pictureTime * 1000));
    AImage_delete(image);
    return result;
}

/* 2-thread hardware decode pipeline: producer queues H.264 access units up to
 * CALABI_AVC_PIPE_MAX_INFLIGHT frames ahead so MediaCodec/VDEC stays fed instead
 * of draining its multi-stage pipeline on every frame, while the consumer thread
 * collects outputs in strict FIFO order, runs YUV->BGRX32 + surface copy, and
 * notifies presentation. Non-video / barrier RDPGFX commands drain to 0 first. */
#define CALABI_AVC_PIPE_SLOTS 4
#define CALABI_AVC_PIPE_MAX_INFLIGHT 3

typedef BOOL (*CalabiAvcPresentFn)(rdpContext* context, void* userData);

typedef struct
{
    uint64_t pictureTime;
    rdpGdi* gdi;
    gdiGfxSurface* surface;
    RECTANGLE_16* rects;
    UINT32 numRects;
    UINT32 rectsCap;
    BOOL isAvc444;
    CalabiAvcPresentFn presentFn;
    void* userData;
} CalabiAvcJob;

typedef struct
{
    H264_CONTEXT* h264;
    H264_CONTEXT_MEDIACODEC* sys;
    pthread_t thread;
    BOOL started;
    pthread_mutex_t mu;
    pthread_cond_t cv_work;
    pthread_cond_t cv_space;
    pthread_cond_t cv_empty;
    CalabiAvcJob ring[CALABI_AVC_PIPE_SLOTS];
    unsigned head, tail, inflight;
    BOOL stop;
    BOOL failed;
} CalabiAvcPipe;

static int calabi_bytebuffer_picture(H264_CONTEXT* h264, H264_CONTEXT_MEDIACODEC* sys,
                                     ssize_t outputBufferId, const AMediaCodecBufferInfo* bufferInfo)
{
    size_t outputBufferSize = 0;
    uint8_t* outputBuffer = AMediaCodec_getOutputBuffer(sys->decoder, (size_t)outputBufferId, &outputBufferSize);
    if (!outputBuffer || bufferInfo->offset < 0 || (size_t)bufferInfo->offset > outputBufferSize)
    {
        AMediaCodec_releaseOutputBuffer(sys->decoder, (size_t)outputBufferId, false);
        return -1;
    }
    outputBuffer += bufferInfo->offset;
    outputBufferSize -= (size_t)bufferInfo->offset;
    const size_t lumaSize = (size_t)sys->outputStride * (size_t)sys->outputSliceHeight;
    const int32_t chromaStride = sys->outputStride / 2;
    const int32_t chromaHeight = (sys->outputSliceHeight + 1) / 2;
    const size_t minRequiredSize = lumaSize + (size_t)sys->outputStride * (size_t)chromaHeight;
    if (outputBufferSize < minRequiredSize || sys->outputWidth <= 0 || sys->outputHeight <= 0)
    {
        AMediaCodec_releaseOutputBuffer(sys->decoder, (size_t)outputBufferId, false);
        return -1;
    }
    const UINT32 dstYStride = (UINT32)sys->outputWidth;
    const UINT32 dstUVStride = (UINT32)((sys->outputWidth + 1) / 2);
    const UINT32 uvHeight = (UINT32)((sys->outputHeight + 1) / 2);
    const size_t yBytes = (size_t)dstYStride * (size_t)sys->outputHeight;
    const size_t uvBytes = (size_t)dstUVStride * (size_t)uvHeight;
    const size_t neededCapacity = yBytes + uvBytes * 2;
    if (sys->decodeI420Capacity < neededCapacity)
    {
        BYTE* newBuf = (BYTE*)realloc(sys->decodeI420Buffer, neededCapacity);
        if (!newBuf)
        {
            AMediaCodec_releaseOutputBuffer(sys->decoder, (size_t)outputBufferId, false);
            return -1;
        }
        sys->decodeI420Buffer = newBuf;
        sys->decodeI420Capacity = neededCapacity;
    }
    BYTE* dstY = sys->decodeI420Buffer;
    BYTE* dstU = sys->decodeI420Buffer + yBytes;
    BYTE* dstV = sys->decodeI420Buffer + yBytes + uvBytes;
    const uint8_t* srcY = outputBuffer + (size_t)sys->cropTop * (size_t)sys->outputStride + (size_t)sys->cropLeft;
    for (int32_t y = 0; y < sys->outputHeight; y++)
        memcpy(dstY + (size_t)y * dstYStride, srcY + (size_t)y * (size_t)sys->outputStride, dstYStride);
    if (sys->colorFormat == COLOR_FormatYUV420Planar)
    {
        const size_t chromaSize = (size_t)chromaStride * (size_t)chromaHeight;
        const uint8_t* srcU = outputBuffer + lumaSize +
                              (size_t)(sys->cropTop / 2) * (size_t)chromaStride + (size_t)(sys->cropLeft / 2);
        const uint8_t* srcV = outputBuffer + lumaSize + chromaSize +
                              (size_t)(sys->cropTop / 2) * (size_t)chromaStride + (size_t)(sys->cropLeft / 2);
        for (UINT32 y = 0; y < uvHeight; y++)
        {
            memcpy(dstU + (size_t)y * dstUVStride, srcU + (size_t)y * (size_t)chromaStride, dstUVStride);
            memcpy(dstV + (size_t)y * dstUVStride, srcV + (size_t)y * (size_t)chromaStride, dstUVStride);
        }
    }
    else
    {
        const uint8_t* srcUV = outputBuffer + lumaSize +
                               (size_t)(sys->cropTop / 2) * (size_t)sys->outputStride +
                               ((size_t)sys->cropLeft & ~1ULL);
        for (UINT32 y = 0; y < uvHeight; y++)
            calabi_deinterleave_uv_row(dstU + (size_t)y * dstUVStride, dstV + (size_t)y * dstUVStride,
                                       srcUV + (size_t)y * (size_t)sys->outputStride, dstUVStride, FALSE);
    }
    AMediaCodec_releaseOutputBuffer(sys->decoder, (size_t)outputBufferId, false);
    h264->pYUVData[0] = dstY;
    h264->pYUVData[1] = dstU;
    h264->pYUVData[2] = dstV;
    h264->iStride[0] = dstYStride;
    h264->iStride[1] = h264->iStride[2] = dstUVStride;
    h264->YUVWidth = (UINT32)sys->outputWidth;
    h264->YUVHeight = (UINT32)sys->outputHeight;
    return 1;
}

static void* calabi_avc_pipe_consumer(void* arg)
{
    CalabiAvcPipe* pipe = (CalabiAvcPipe*)arg;
    H264_CONTEXT* h264 = pipe->h264;
    H264_CONTEXT_MEDIACODEC* sys = pipe->sys;
    (void)setpriority(PRIO_PROCESS, 0, -4);

    for (;;)
    {
        pthread_mutex_lock(&pipe->mu);
        while (!pipe->stop && !pipe->failed && pipe->inflight == 0)
            pthread_cond_wait(&pipe->cv_work, &pipe->mu);
        if (pipe->stop || pipe->failed)
        {
            pthread_mutex_unlock(&pipe->mu);
            break;
        }
        CalabiAvcJob* job = &pipe->ring[pipe->head];
        pthread_mutex_unlock(&pipe->mu);

        int decoded = 0;
        int outputRetries = 0;
        while (!decoded)
        {
            AMediaCodecBufferInfo bufferInfo = {0};
            ssize_t outputBufferId = AMediaCodec_dequeueOutputBuffer(
                sys->decoder, &bufferInfo, MEDIACODEC_OUTPUT_DEQUEUE_TIMEOUT);
            if (outputBufferId >= 0)
            {
                if (!sys->imageReader && bufferInfo.size <= 0)
                {
                    AMediaCodec_releaseOutputBuffer(sys->decoder, (size_t)outputBufferId, false);
                    if (++outputRetries > MEDIACODEC_DECODE_MAX_RETRIES) { decoded = -1; break; }
                    continue;
                }
                if ((uint64_t)bufferInfo.presentationTimeUs != job->pictureTime)
                {
                    __android_log_print(ANDROID_LOG_WARN, "CalabiRdp",
                        "avc_pipe_mismatch expected=%llu actual=%lld",
                        (unsigned long long)job->pictureTime, (long long)bufferInfo.presentationTimeUs);
                    AMediaCodec_releaseOutputBuffer(sys->decoder, (size_t)outputBufferId, false);
                    decoded = -1;
                    break;
                }
                if (sys->imageReader)
                {
                    if (AMediaCodec_releaseOutputBuffer(sys->decoder, (size_t)outputBufferId, true) != AMEDIA_OK)
                    {
                        decoded = -1;
                        break;
                    }
                    decoded = calabi_surface_picture(h264, sys, job->pictureTime);
                }
                else
                {
                    decoded = calabi_bytebuffer_picture(h264, sys, outputBufferId, &bufferInfo);
                }
                if (decoded <= 0) break;

                gdiGfxSurface* surface = job->surface;
                rdpGdi* gdi = job->gdi;
                const BYTE* pYUVData[3] = { h264->pYUVData[0], h264->pYUVData[1], h264->pYUVData[2] };
                BOOL yuvOk;
                if (job->isAvc444)
                {
                    BYTE* pYUVDstData[3] = { h264->pYUV444Data[0], h264->pYUV444Data[1], h264->pYUV444Data[2] };
                    yuvOk = yuv444_context_decode(h264->yuv, AVC444_LUMA, pYUVData, h264->iStride,
                                                  h264->YUVHeight, pYUVDstData, h264->iYUV444Stride,
                                                  surface->format, surface->data, surface->scanline,
                                                  job->rects, job->numRects);
                }
                else
                {
                    yuvOk = yuv420_context_decode(h264->yuv, pYUVData, h264->iStride, h264->YUVHeight,
                                                  surface->format, surface->data, surface->scanline,
                                                  job->rects, job->numRects);
                }
                if (!yuvOk) { decoded = -1; break; }

                if (!gdi->suppressOutput)
                {
                    const UINT32 mapW = surface->mappedWidth;
                    const UINT32 mapH = surface->mappedHeight;
                    for (UINT32 i = 0; i < job->numRects; i++)
                    {
                        const UINT32 x0 = job->rects[i].left;
                        const UINT32 y0 = job->rects[i].top;
                        const UINT32 x1 = job->rects[i].right < mapW ? job->rects[i].right : mapW;
                        const UINT32 y1 = job->rects[i].bottom < mapH ? job->rects[i].bottom : mapH;
                        if (x1 <= x0 || y1 <= y0) continue;
                        const size_t rowBytes = (size_t)(x1 - x0) * 4u;
                        if (x0 == 0 && x1 == mapW && surface->scanline == (UINT32)gdi->stride &&
                            rowBytes == surface->scanline)
                        {
                            memcpy(gdi->primary_buffer + (size_t)y0 * (size_t)gdi->stride,
                                   surface->data + (size_t)y0 * surface->scanline,
                                   rowBytes * (size_t)(y1 - y0));
                        }
                        else
                        {
                            for (UINT32 y = y0; y < y1; y++)
                                memcpy(gdi->primary_buffer + (size_t)y * (size_t)gdi->stride + (size_t)x0 * 4u,
                                       surface->data + (size_t)y * surface->scanline + (size_t)x0 * 4u,
                                       rowBytes);
                        }
                    }
                }
                if (!job->presentFn(gdi->context, job->userData)) { decoded = -1; break; }
            }
            else if (outputBufferId == AMEDIACODEC_INFO_OUTPUT_FORMAT_CHANGED)
            {
                if (update_mediacodec_outputformat(h264) < 0) { decoded = -1; break; }
            }
            else if (outputBufferId == AMEDIACODEC_INFO_TRY_AGAIN_LATER)
            {
                pthread_mutex_lock(&pipe->mu);
                const BOOL stopping = pipe->stop;
                pthread_mutex_unlock(&pipe->mu);
                if (stopping) { decoded = 0; break; }
                if (++outputRetries > MEDIACODEC_DECODE_MAX_RETRIES)
                {
                    __android_log_print(ANDROID_LOG_WARN, "CalabiRdp",
                        "avc_pipe_timeout pts=%llu", (unsigned long long)job->pictureTime);
                    decoded = -1;
                    break;
                }
            }
            else if (outputBufferId != AMEDIACODEC_INFO_OUTPUT_BUFFERS_CHANGED)
            {
                decoded = -1;
                break;
            }
        }

        pthread_mutex_lock(&pipe->mu);
        if (decoded < 0)
        {
            pipe->failed = TRUE;
            pipe->inflight = 0;
            pthread_cond_broadcast(&pipe->cv_space);
            pthread_cond_broadcast(&pipe->cv_empty);
            pthread_mutex_unlock(&pipe->mu);
            break;
        }
        if (decoded > 0)
        {
            pipe->head = (pipe->head + 1u) % CALABI_AVC_PIPE_SLOTS;
            pipe->inflight--;
            pthread_cond_signal(&pipe->cv_space);
            if (pipe->inflight == 0)
                pthread_cond_broadcast(&pipe->cv_empty);
        }
        pthread_mutex_unlock(&pipe->mu);
    }
    return NULL;
}

static int calabi_avc_pipe_drain(H264_CONTEXT_MEDIACODEC* sys)
{
    if (!sys || !sys->asyncPipe) return 0;
    CalabiAvcPipe* pipe = (CalabiAvcPipe*)sys->asyncPipe;
    pthread_mutex_lock(&pipe->mu);
    while (!pipe->stop && !pipe->failed && pipe->inflight > 0)
        pthread_cond_wait(&pipe->cv_empty, &pipe->mu);
    const int rc = pipe->failed ? -1 : 0;
    pthread_mutex_unlock(&pipe->mu);
    return rc;
}

static void calabi_avc_pipe_stop(H264_CONTEXT_MEDIACODEC* sys)
{
    if (!sys || !sys->asyncPipe) return;
    CalabiAvcPipe* pipe = (CalabiAvcPipe*)sys->asyncPipe;
    pthread_mutex_lock(&pipe->mu);
    pipe->stop = TRUE;
    pthread_cond_broadcast(&pipe->cv_work);
    pthread_cond_broadcast(&pipe->cv_space);
    pthread_cond_broadcast(&pipe->cv_empty);
    pthread_mutex_unlock(&pipe->mu);
    if (pipe->started)
        pthread_join(pipe->thread, NULL);
    for (unsigned i = 0; i < CALABI_AVC_PIPE_SLOTS; i++)
        free(pipe->ring[i].rects);
    pthread_mutex_destroy(&pipe->mu);
    pthread_cond_destroy(&pipe->cv_work);
    pthread_cond_destroy(&pipe->cv_space);
    pthread_cond_destroy(&pipe->cv_empty);
    free(pipe);
    sys->asyncPipe = NULL;
}

FREERDP_API int calabi_h264_async_drain(H264_CONTEXT* h264)
{
    if (!h264 || !h264->pSystemData) return 0;
    return calabi_avc_pipe_drain((H264_CONTEXT_MEDIACODEC*)h264->pSystemData);
}

FREERDP_API int calabi_h264_async_submit(H264_CONTEXT* h264, rdpGdi* gdi, gdiGfxSurface* surface,
                                         const BYTE* srcData, UINT32 srcSize,
                                         const RECTANGLE_16* rects, UINT32 numRects,
                                         BOOL isAvc444, CalabiAvcPresentFn presentFn, void* userData)
{
    if (!h264 || !h264->pSystemData || !gdi || !surface || !srcData || !srcSize ||
        !rects || !numRects || !presentFn || h264->Compressor)
        return 0;
    H264_CONTEXT_MEDIACODEC* sys = (H264_CONTEXT_MEDIACODEC*)h264->pSystemData;
    if (!sys->decoderStarted || !sys->firstFrameReported)
        return 0;
    if (isAvc444 && (!h264->pYUV444Data[0] || !h264->pYUV444Data[1] || !h264->pYUV444Data[2]))
        return 0;
    if ((UINT32)sys->width != h264->width || (UINT32)sys->height != h264->height ||
        h264->width != surface->width || h264->height != surface->height)
        return 0;
    if (surface->format != gdi->dstFormat &&
        !(surface->format == PIXEL_FORMAT_BGRA32 && gdi->dstFormat == PIXEL_FORMAT_BGRX32))
        return 0;

    CalabiAvcPipe* pipe = (CalabiAvcPipe*)sys->asyncPipe;
    if (!pipe)
    {
        pipe = (CalabiAvcPipe*)calloc(1, sizeof(CalabiAvcPipe));
        if (!pipe) return 0;
        pipe->h264 = h264;
        pipe->sys = sys;
        pthread_mutex_init(&pipe->mu, NULL);
        pthread_cond_init(&pipe->cv_work, NULL);
        pthread_cond_init(&pipe->cv_space, NULL);
        pthread_cond_init(&pipe->cv_empty, NULL);
        if (pthread_create(&pipe->thread, NULL, calabi_avc_pipe_consumer, pipe) != 0)
        {
            pthread_mutex_destroy(&pipe->mu);
            pthread_cond_destroy(&pipe->cv_work);
            pthread_cond_destroy(&pipe->cv_space);
            pthread_cond_destroy(&pipe->cv_empty);
            free(pipe);
            return 0;
        }
        pipe->started = TRUE;
        sys->asyncPipe = pipe;
    }

    pthread_mutex_lock(&pipe->mu);
    while (!pipe->stop && !pipe->failed && pipe->inflight >= CALABI_AVC_PIPE_MAX_INFLIGHT)
        pthread_cond_wait(&pipe->cv_space, &pipe->mu);
    const BOOL bad = pipe->stop || pipe->failed;
    const unsigned slotIdx = pipe->tail;
    pthread_mutex_unlock(&pipe->mu);
    if (bad) return -1;

    ssize_t inputBufferId = -1;
    for (int r = 0; r < MEDIACODEC_DECODE_MAX_RETRIES; r++)
    {
        inputBufferId = AMediaCodec_dequeueInputBuffer(sys->decoder, MEDIACODEC_INPUT_DEQUEUE_TIMEOUT);
        if (inputBufferId >= 0) break;
    }
    if (inputBufferId < 0) return -1;

    size_t inputBufferSize = 0;
    uint8_t* inputBuffer = AMediaCodec_getInputBuffer(sys->decoder, (size_t)inputBufferId, &inputBufferSize);
    if (!inputBuffer) return -1;
    if (srcSize > inputBufferSize)
    {
        /* Fallback to sync path for chunked input; release empty buffer first. */
        AMediaCodec_queueInputBuffer(sys->decoder, (size_t)inputBufferId, 0, 0, 0, 0);
        return 0;
    }

    CalabiAvcJob* job = &pipe->ring[slotIdx];
    if (job->rectsCap < numRects)
    {
        RECTANGLE_16* next = (RECTANGLE_16*)realloc(job->rects, (size_t)numRects * sizeof(RECTANGLE_16));
        if (!next)
        {
            AMediaCodec_queueInputBuffer(sys->decoder, (size_t)inputBufferId, 0, 0, 0, 0);
            return -1;
        }
        job->rects = next;
        job->rectsCap = numRects;
    }
    memcpy(job->rects, rects, (size_t)numRects * sizeof(RECTANGLE_16));
    job->numRects = numRects;
    job->gdi = gdi;
    job->surface = surface;
    job->isAvc444 = isAvc444;
    job->presentFn = presentFn;
    job->userData = userData;

    const uint64_t pictureTime = ++sys->decodeSequence * 33333;
    job->pictureTime = pictureTime;

    memcpy(inputBuffer, srcData, srcSize);
    if (AMediaCodec_queueInputBuffer(sys->decoder, (size_t)inputBufferId, 0, srcSize, pictureTime, 0) != AMEDIA_OK)
        return -1;

    pthread_mutex_lock(&pipe->mu);
    pipe->tail = (pipe->tail + 1u) % CALABI_AVC_PIPE_SLOTS;
    pipe->inflight++;
    pthread_cond_signal(&pipe->cv_work);
    pthread_mutex_unlock(&pipe->mu);
    return 1;
}
