// Standalone Android fixture: no network, platform clipboard, or user data.
#include "rdp_clipboard.h"
#include <assert.h>
#include <stdarg.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <winpr/clipboard.h>

typedef struct { jsize length; const WCHAR* value; } TestString;
typedef struct { jsize length; BYTE* value; } TestArray;
static int lists, reads, notices, last_id, last_error, png_lists;
static int changes, change_error, retries;
static int initial_lists;
static UINT initial_result = CHANNEL_RC_OK;
static size_t last_length, sent_bytes;
static WCHAR received[CALABI_CLIP_MAX + 1];
static BYTE sent[(CALABI_CLIP_MAX + 1) * 2];
static BOOL sent_ok;

static jsize JNICALL string_length(JNIEnv* env, jstring value) { (void)env; return ((TestString*)value)->length; }
static jsize JNICALL array_length(JNIEnv* env, jarray value) { (void)env; return ((TestArray*)value)->length; }
static void JNICALL array_region(JNIEnv* env, jbyteArray value, jsize start, jsize length, jbyte* out) {
    (void)env; TestArray* a = (TestArray*)value;
    assert(start >= 0 && length >= 0 && start + length <= a->length);
    memcpy(out, a->value + start, length);
}
static void JNICALL string_region(JNIEnv* env, jstring value, jsize start, jsize length, jchar* out) {
    (void)env; TestString* s = (TestString*)value;
    assert(start >= 0 && length >= 0 && start + length <= s->length);
    if (length) memcpy(out, s->value + start, length * sizeof(WCHAR));
}
static jstring JNICALL new_string(JNIEnv* env, const jchar* value, jsize length) {
    (void)env;
    TestString* s = malloc(sizeof(*s) + (length + 1) * sizeof(WCHAR)); assert(s);
    s->length = length; s->value = (WCHAR*)(s + 1);
    memcpy((void*)s->value, value, length * sizeof(WCHAR));
    return (jstring)s;
}
static void JNICALL delete_local(JNIEnv* env, jobject value) { (void)env; free(value); }
static void JNICALL notify(JNIEnv* env, jobject object, jmethodID method, ...) {
    (void)env; (void)object; (void)method;
    va_list args; va_start(args, method);
    int id = va_arg(args, int); TestString* text = (TestString*)va_arg(args, jstring); int error = va_arg(args, int);
    va_end(args);
    if (!id) return;
    if (id == -1) { assert(!text); changes++; change_error = error; return; }
    if (id == -2) { assert(!text); retries++; return; }
    notices++; last_id = id; last_error = error; last_length = text ? text->length : 0;
    assert(last_length <= CALABI_CLIP_MAX);
    if (text) memcpy(received, text->value, last_length * sizeof(WCHAR));
}
static jboolean JNICALL no_exception(JNIEnv* env) { (void)env; return JNI_FALSE; }
static void JNICALL clear_exception(JNIEnv* env) { (void)env; }
static const struct JNINativeInterface java = { .GetStringLength = string_length, .GetStringRegion = string_region,
    .GetArrayLength = array_length, .GetByteArrayRegion = array_region,
    .NewString = new_string, .DeleteLocalRef = delete_local, .CallVoidMethod = notify,
    .ExceptionCheck = no_exception, .ExceptionClear = clear_exception };

static UINT caps(CliprdrClientContext* channel, const CLIPRDR_CAPABILITIES* value) {
    (void)channel;
    assert(value->cCapabilitiesSets == 1);
    assert(((CLIPRDR_GENERAL_CAPABILITY_SET*)value->capabilitySets)->generalFlags == CB_USE_LONG_FORMAT_NAMES);
    return CHANNEL_RC_OK;
}
static UINT formats(CliprdrClientContext* channel, const CLIPRDR_FORMAT_LIST* value) {
    if (value->numFormats == 0) {
        CalabiClipboard* clip = channel->custom;
        assert(value->common.msgType == CB_FORMAT_LIST && !value->formats);
        assert(clip->initializing && !clip->ready && !clip->offer && !clip->offer_image);
        initial_lists++;
        return initial_result;
    }
    lists++;
    if (value->numFormats == 2) {
        assert(value->formats[0].formatId == CALABI_CLIP_PNG_FORMAT && !strcmp(value->formats[0].formatName, "PNG"));
        assert(value->formats[1].formatId == CF_DIB); png_lists++;
    } else assert(value->numFormats == 1 && (value->formats[0].formatId == CF_UNICODETEXT || value->formats[0].formatId == CF_DIB));
    return CHANNEL_RC_OK;
}
static UINT ack(CliprdrClientContext* channel, const CLIPRDR_FORMAT_LIST_RESPONSE* value) {
    (void)channel; assert(value->common.msgFlags == CB_RESPONSE_OK); return CHANNEL_RC_OK;
}
static UINT request(CliprdrClientContext* channel, const CLIPRDR_FORMAT_DATA_REQUEST* value) {
    (void)channel; reads++; assert(value->requestedFormatId == CF_UNICODETEXT); return CHANNEL_RC_OK;
}
static UINT data(CliprdrClientContext* channel, const CLIPRDR_FORMAT_DATA_RESPONSE* value) {
    (void)channel; sent_ok = value->common.msgFlags == CB_RESPONSE_OK; sent_bytes = value->common.dataLen;
    assert(sent_bytes <= sizeof(sent)); if (sent_bytes) memcpy(sent, value->requestedFormatData, sent_bytes);
    return CHANNEL_RC_OK;
}
static UINT file_response(CliprdrClientContext* channel, const CLIPRDR_FILE_CONTENTS_RESPONSE* value) {
    (void)channel; assert(value->common.msgFlags == CB_RESPONSE_FAIL && value->streamId == 42 && value->cbRequested == 0);
    return CHANNEL_RC_OK;
}

int main(void) {
    CalabiClipboard clip = {0}; calabi_clip_init(&clip);
    CliprdrClientContext channel = { .ClientCapabilities = caps, .ClientFormatList = formats,
        .ClientFormatListResponse = ack, .ClientFormatDataRequest = request, .ClientFormatDataResponse = data,
        .ClientFileContentsResponse = file_response };
    calabi_clip_connected(&clip, &channel);
    JNIEnv env = &java;
    #define POLL() calabi_clip_poll(&clip, &env, NULL, NULL)
    CLIPRDR_MONITOR_READY ready = {0};
    assert(channel.MonitorReady(&channel, &ready) == CHANNEL_RC_OK); POLL();
    assert(!clip.ready && clip.initializing && initial_lists == 1 && lists == 0 && reads == 0);
    assert(!calabi_clip_request(&clip, &env, 2, NULL, 99)); // No user requests before initialization ACK.
    CLIPRDR_FORMAT_LIST_RESPONSE initialized = {.common.msgFlags = CB_RESPONSE_OK};
    assert(channel.ServerFormatListResponse(&channel, &initialized) == CHANNEL_RC_OK); POLL();
    assert(clip.ready && !clip.initializing && lists == 0 && reads == 0);
    CLIPRDR_FORMAT unicode = {.formatId = CF_UNICODETEXT};
    CLIPRDR_FORMAT_LIST remote = {.numFormats = 1, .formats = &unicode};
    assert(channel.ServerFormatList(&channel, &remote) == CHANNEL_RC_OK); POLL(); assert(reads == 0);
    assert(changes == 1 && change_error == 0); // Notify ownership without fetching content.
    POLL(); assert(changes == 1); // One notification per observed change.
    static const WCHAR sample[] = {'C','N',0x4e2d,0x6587,0xd83d,0xde00,13,10};
    TestString value = {.length = 8, .value = sample};
    BYTE bytes[18] = {0};
    for (size_t i = 0; i < 8; i++) { bytes[i * 2] = sample[i]; bytes[i * 2 + 1] = sample[i] >> 8; }
    CLIPRDR_FORMAT_DATA_RESPONSE response = { .common.msgFlags = CB_RESPONSE_OK, .common.dataLen = sizeof(bytes), .requestedFormatData = bytes };
    assert(calabi_clip_request(&clip, &env, 2, NULL, 1)); POLL(); assert(reads == 1);
    assert(channel.ServerFormatDataResponse(&channel, &response) == CHANNEL_RC_OK); POLL();
    assert(last_id == 1 && last_error == 0 && last_length == 8 && memcmp(received, sample, sizeof(sample)) == 0);
    assert(calabi_clip_request(&clip, &env, 1, (jstring)&value, 2)); POLL(); assert(lists == 1);
    CLIPRDR_FORMAT_DATA_REQUEST ask = {.requestedFormatId = CF_UNICODETEXT};
    assert(channel.ServerFormatDataRequest(&channel, &ask) == CHANNEL_RC_OK);
    assert(sent_ok && sent_bytes == sizeof(bytes) && memcmp(sent, bytes, sizeof(bytes)) == 0);
    ask.requestedFormatId = 999;
    assert(channel.ServerFormatDataRequest(&channel, &ask) == CHANNEL_RC_OK && !sent_ok && sent_bytes == 0);
    CLIPRDR_FORMAT_LIST_RESPONSE accepted = {.common.msgFlags = CB_RESPONSE_OK};
    assert(channel.ServerFormatListResponse(&channel, &accepted) == CHANNEL_RC_OK); POLL(); assert(last_id == 2 && !last_error);
    CLIPRDR_FILE_CONTENTS_REQUEST file = {.streamId = 42};
    assert(channel.ServerFileContentsRequest(&channel, &file) == CHANNEL_RC_OK);
    TestString huge = {.length = CALABI_CLIP_MAX + 1};
    assert(!calabi_clip_request(&clip, &env, 1, (jstring)&huge, 3));
    WCHAR bad_text[] = {0xd800}; TestString bad = {.length = 1, .value = bad_text};
    assert(!calabi_clip_request(&clip, &env, 1, (jstring)&bad, 3));
    bad_text[0] = 0; assert(!calabi_clip_request(&clip, &env, 1, (jstring)&bad, 3));

    // A cancelled request cannot attach its late response to a later request.
    assert(calabi_clip_request(&clip, &env, 2, NULL, 10)); POLL();
    assert(calabi_clip_request(&clip, &env, 3, NULL, 10));
    assert(!calabi_clip_request(&clip, &env, 2, NULL, 11));
    int previous = notices;
    assert(channel.ServerFormatDataResponse(&channel, &response) == CHANNEL_RC_OK); POLL(); assert(notices == previous);
    assert(calabi_clip_request(&clip, &env, 2, NULL, 11)); POLL();
    assert(channel.ServerFormatDataResponse(&channel, &response) == CHANNEL_RC_OK); POLL(); assert(last_id == 11 && !last_error);
    // Timeout and clipboard-ownership changes also quarantine the old wire response.
    assert(calabi_clip_request(&clip, &env, 2, NULL, 20)); POLL(); clip.deadline = 0; POLL();
    assert(last_id == 20 && last_error == 4 && !calabi_clip_request(&clip, &env, 2, NULL, 21));
    assert(channel.ServerFormatDataResponse(&channel, &response) == CHANNEL_RC_OK); POLL();
    assert(calabi_clip_request(&clip, &env, 2, NULL, 30)); POLL();
    assert(channel.ServerFormatList(&channel, &remote) == CHANNEL_RC_OK); POLL(); assert(last_id == 30 && last_error == 5);
    int previous_changes = changes;
    int previous_retries = retries;
    assert(channel.ServerFormatDataResponse(&channel, &response) == CHANNEL_RC_OK); POLL();
    assert(changes == previous_changes && retries == previous_retries + 1); // Retry is not a fresh Ctrl+C result.
    // Reject odd, oversized, unterminated and malformed UTF-16 payloads before exposing text.
    const UINT32 invalid_lengths[] = {3, (CALABI_CLIP_MAX + 2) * 2, 2, 4};
    BYTE invalid[] = {0, 0xd8, 0, 0};
    for (size_t i = 0; i < 4; i++) {
        assert(calabi_clip_request(&clip, &env, 2, NULL, 40 + i)); POLL();
        CLIPRDR_FORMAT_DATA_RESPONSE malformed = {.common.msgFlags = CB_RESPONSE_OK,
            .common.dataLen = invalid_lengths[i], .requestedFormatData = invalid};
        assert(channel.ServerFormatDataResponse(&channel, &malformed) == CHANNEL_RC_OK); POLL(); assert(last_error == 3);
    }
    CLIPRDR_FORMAT_LIST empty = {0};
    assert(channel.ServerFormatList(&channel, &empty) == CHANNEL_RC_OK);
    previous = reads; assert(calabi_clip_request(&clip, &env, 2, NULL, 50)); POLL(); assert(last_error == 2 && reads == previous);
    assert(change_error == 2); // Non-text ownership also reaches the foreground policy.
    assert(calabi_clip_request(&clip, &env, 1, (jstring)&value, 60)); POLL(); clip.deadline = 0; POLL();
    assert(last_error == 4 && !calabi_clip_request(&clip, &env, 1, (jstring)&value, 61));
    assert(channel.ServerFormatListResponse(&channel, &accepted) == CHANNEL_RC_OK); POLL();
    assert(calabi_clip_request(&clip, &env, 1, (jstring)&value, 61)); POLL();
    assert(channel.ServerFormatListResponse(&channel, &accepted) == CHANNEL_RC_OK); POLL(); assert(last_id == 61 && !last_error);
    // A one-pixel red DIB is published as image bytes, never as text or a file.
    BYTE dib[44] = {40,0,0,0, 1,0,0,0, 1,0,0,0, 1,0,24,0, 0,0,0,0, 4};
    dib[42] = 255;
    TestArray image = {.length = sizeof(dib), .value = dib};
    assert(calabi_clip_image(&clip, &env, (jbyteArray)&image, NULL, 80)); POLL();
    ask.requestedFormatId = CF_UNICODETEXT;
    assert(channel.ServerFormatDataRequest(&channel, &ask) == CHANNEL_RC_OK && !sent_ok);
    ask.requestedFormatId = CF_DIB;
    assert(channel.ServerFormatDataRequest(&channel, &ask) == CHANNEL_RC_OK && sent_ok);
    assert(sent_bytes == sizeof(dib) && memcmp(sent, dib, sizeof(dib)) == 0);
    assert(channel.ServerFormatListResponse(&channel, &accepted) == CHANNEL_RC_OK); POLL();
    assert(last_id == 80 && !last_error);
    dib[14] = 32; assert(!calabi_clip_image(&clip, &env, (jbyteArray)&image, NULL, 81)); dib[14] = 24;
    image.length--; assert(!calabi_clip_image(&clip, &env, (jbyteArray)&image, NULL, 81)); image.length++;
    assert(calabi_clip_image(&clip, &env, (jbyteArray)&image, NULL, 81));
    assert(calabi_clip_request(&clip, &env, 3, NULL, 81)); assert(clip.command_image == NULL);
    assert(calabi_clip_request(&clip, &env, 1, (jstring)&value, 82)); POLL();
    assert(clip.offer_image == NULL);
    assert(channel.ServerFormatListResponse(&channel, &accepted) == CHANNEL_RC_OK); POLL();
    assert(calabi_clip_image(&clip, &env, (jbyteArray)&image, NULL, 83)); POLL();
    clip.deadline = 0; POLL(); assert(last_id == 83 && last_error == 4);
    assert(!calabi_clip_image(&clip, &env, (jbyteArray)&image, NULL, 84));
    assert(channel.ServerFormatListResponse(&channel, &accepted) == CHANNEL_RC_OK); POLL();
    assert(calabi_clip_image(&clip, &env, (jbyteArray)&image, NULL, 84)); POLL();
    assert(channel.ServerFormatList(&channel, &remote) == CHANNEL_RC_OK); assert(clip.offer_image == NULL);
    assert(channel.ServerFormatListResponse(&channel, &accepted) == CHANNEL_RC_OK); POLL();
    assert(last_id == 84 && last_error == 5);
    // PNG is first for modern inputs, while bitmap-only consumers keep the exact DIB fallback.
    BYTE png_data[] = {137,80,78,71,13,10,26,10,0,0,0,13,73,72,68,82,0,0,0,1,0,0,0,1,8,2,0,0,0,144,119,83,222,0,0,0,12,73,68,65,84,120,156,99,248,207,192,0,0,3,1,1,0,201,254,146,239,0,0,0,0,73,69,78,68,174,66,96,130};
    TestArray png_image = {.length = sizeof(png_data), .value = png_data};
    assert(calabi_clip_image(&clip, &env, (jbyteArray)&image, (jbyteArray)&png_image, 90)); POLL();
    assert(png_lists == 1);
    ask.requestedFormatId = CALABI_CLIP_PNG_FORMAT;
    assert(channel.ServerFormatDataRequest(&channel, &ask) == CHANNEL_RC_OK && sent_ok);
    assert(sent_bytes == sizeof(png_data) && !memcmp(sent, png_data, sent_bytes));
    ask.requestedFormatId = CF_DIB;
    assert(channel.ServerFormatDataRequest(&channel, &ask) == CHANNEL_RC_OK && sent_ok);
    assert(sent_bytes == sizeof(dib) && !memcmp(sent, dib, sent_bytes));
    ask.requestedFormatId = CF_UNICODETEXT;
    assert(channel.ServerFormatDataRequest(&channel, &ask) == CHANNEL_RC_OK && !sent_ok);
    assert(channel.ServerFormatListResponse(&channel, &accepted) == CHANNEL_RC_OK); POLL();
    png_data[19] = 2; // Mismatched dimensions and malformed signatures never leave the client.
    assert(!calabi_clip_image(&clip, &env, (jbyteArray)&image, (jbyteArray)&png_image, 91));
    png_data[19] = 1; png_data[0] = 0;
    assert(!calabi_clip_image(&clip, &env, (jbyteArray)&image, (jbyteArray)&png_image, 91));
    png_data[0] = 137;
    png_image.length = CALABI_CLIP_PNG_MAX + 1;
    assert(!calabi_clip_image(&clip, &env, (jbyteArray)&image, (jbyteArray)&png_image, 91));
    png_image.length = sizeof(png_data);
    assert(calabi_clip_image(&clip, &env, (jbyteArray)&image, (jbyteArray)&png_image, 91));
    assert(calabi_clip_request(&clip, &env, 3, NULL, 91));
    assert(clip.command_png == NULL && clip.command_image == NULL);
    assert(calabi_clip_image(&clip, &env, (jbyteArray)&image, (jbyteArray)&png_image, 92)); POLL();
    assert(channel.ServerFormatList(&channel, &remote) == CHANNEL_RC_OK);
    assert(clip.offer_png == NULL && clip.offer_image == NULL);
    assert(channel.ServerFormatListResponse(&channel, &accepted) == CHANNEL_RC_OK); POLL();
    assert(calabi_clip_image(&clip, &env, (jbyteArray)&image, (jbyteArray)&png_image, 93)); POLL();
    calabi_clip_disconnected(&clip); assert(!clip.ready && clip.offer == NULL && clip.command_text == NULL);
    assert(clip.offer_image == NULL && clip.command_image == NULL && clip.offer_png == NULL && clip.command_png == NULL);
    assert(!calabi_clip_request(&clip, &env, 2, NULL, 70));
    calabi_clip_free(&clip);
    memset(&clip, 0, sizeof(clip)); calabi_clip_init(&clip); calabi_clip_connected(&clip, &channel);
    initial_result = 1;
    assert(channel.MonitorReady(&channel, &ready) == 1);
    assert(!clip.ready && !clip.initializing);
    assert(!calabi_clip_request(&clip, &env, 2, NULL, 100));
    calabi_clip_free(&clip);
    memset(&clip, 0, sizeof(clip)); calabi_clip_init(&clip); calabi_clip_connected(&clip, &channel);
    initial_result = CHANNEL_RC_OK;
    assert(channel.MonitorReady(&channel, &ready) == CHANNEL_RC_OK);
    CLIPRDR_FORMAT_LIST_RESPONSE rejected = {.common.msgFlags = CB_RESPONSE_FAIL};
    assert(channel.ServerFormatListResponse(&channel, &rejected) == CHANNEL_RC_OK);
    assert(!clip.ready && !clip.initializing);
    calabi_clip_disconnected(&clip);
    assert(!clip.initializing);
    calabi_clip_free(&clip);
    puts("Clipboard native fixtures passed: initialization list/ACK/failure, PNG-first and DIB fallback, ownership notifications, UTF-16, limits, no files, cancellation, timeout, stale-response wakeup and disconnect cleanup");
    return 0;
}
