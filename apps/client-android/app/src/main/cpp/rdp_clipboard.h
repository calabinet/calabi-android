#pragma once
#include <jni.h>
#include <pthread.h>
#include <freerdp/freerdp.h>
#include <freerdp/client/cliprdr.h>

#define CALABI_CLIP_MAX 32768u
#define CALABI_CLIP_IMAGE_MAX (32u * 1024u * 1024u)
#define CALABI_CLIP_PNG_MAX (8u * 1024u * 1024u)
#define CALABI_CLIP_PNG_FORMAT 0xc001u
typedef struct {
    pthread_mutex_t lock;
    CliprdrClientContext* channel;
    BOOL ready, initializing, ready_notice, remote_unicode, read_inflight, write_inflight, formats_notice, retry_notice;
    UINT32 generation, requested_generation;
    int command, command_id, pending_kind, pending_id, notice_id, notice_error;
    UINT64 deadline;
    WCHAR *offer, *command_text, *notice_text;
    size_t offer_length, command_length, notice_length;
    BYTE *offer_image, *command_image;
    size_t offer_image_length, command_image_length;
    BYTE *offer_png, *command_png;
    size_t offer_png_length, command_png_length;
    UINT64 image_started;
} CalabiClipboard;

void calabi_clip_init(CalabiClipboard* clip);
void calabi_clip_free(CalabiClipboard* clip);
void calabi_clip_connected(CalabiClipboard* clip, CliprdrClientContext* channel);
void calabi_clip_disconnected(CalabiClipboard* clip);
BOOL calabi_clip_request(CalabiClipboard* clip, JNIEnv* env, int command, jstring text, int id);
BOOL calabi_clip_image(CalabiClipboard* clip, JNIEnv* env, jbyteArray image, jbyteArray png, int id);
void calabi_clip_poll(CalabiClipboard* clip, JNIEnv* env, jobject callback, jmethodID method);
BOOL calabi_clip_text_valid(const WCHAR* text, size_t length);
