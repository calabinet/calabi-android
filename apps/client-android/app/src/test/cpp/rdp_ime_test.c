#include <freerdp/freerdp.h>
#include "rdp_ime_channel.h"
#include <assert.h>
#include <stdio.h>

static int ime_calls, caption_calls;
static BOOL last_editing;
static int last_flags, last_ack;
static uint32_t last_seq;
static int caps_writes;
static UINT VCAPITYPE write_caps(void* init, DWORD open, void* data, ULONG length, void* user) {
    (void)init; (void)open;
    const BYTE expected[8]={2,2,1,0,0,0,0,0};
    assert(length==8 && !memcmp(data,expected,8) && data==user);
    caps_writes++;
    free(data); // Stand in for CHANNEL_EVENT_WRITE_COMPLETE.
    return CHANNEL_RC_OK;
}
static uint16_t last_geometry[10];
static void ime(void* user, BOOL editing, int flags, int ack, uint32_t seq,
                int cx, int cy, int l, int t, int r, int b) {
    (void)user;(void)cx;(void)cy;(void)l;(void)t;(void)r;(void)b;
    last_editing=editing;last_flags=flags;last_ack=ack;last_seq=seq;ime_calls++;
}
static void caption(void* user, const uint16_t* geometry) {
    (void)user;caption_calls++;memcpy(last_geometry,geometry,sizeof(last_geometry));
}
static void put16(BYTE* p, uint16_t value) { p[0]=value>>8;p[1]=value; }
int main(void) {
    CalabiImeChannel channel={.open=1,.callback=ime,.caption_callback=caption};
    channel.api.pVirtualChannelWriteEx=write_caps;
    BYTE p[40]={3,1,0,9,0,0,0,7};
    const uint16_t expected[10]={1280,720,1140,1,1187,36,1235,1,1279,36};
    for (size_t i=0;i<10;i++) put16(p+20+i*2,expected[i]);
    // Preserve IME and geometry across split static-channel deliveries.
    calabi_ime_event(&channel,1,CHANNEL_EVENT_DATA_RECEIVED,p,13,40,CHANNEL_FLAG_FIRST);
    assert(!ime_calls && !caption_calls);
    calabi_ime_event(&channel,1,CHANNEL_EVENT_DATA_RECEIVED,p+13,27,40,CHANNEL_FLAG_LAST);
    assert(ime_calls==1 && caption_calls==1 && last_editing && last_ack==9 && last_seq==7 && !memcmp(last_geometry,expected,sizeof(expected)));
    // Non-editing secure-desktop flag (bit 5) passes through on v3 packets.
    BYTE sec[40]={3,0,0x20,0,0,0,0,8};
    calabi_ime_event(&channel,1,CHANNEL_EVENT_DATA_RECEIVED,sec,40,40,CHANNEL_FLAG_FIRST|CHANNEL_FLAG_LAST);
    assert(ime_calls==2 && !last_editing && last_flags==0x20 && last_seq==8);
    // Legacy server packets clear optional hotspots without losing IME behavior.
    p[0]=2;
    calabi_ime_event(&channel,1,CHANNEL_EVENT_DATA_RECEIVED,p,20,20,CHANNEL_FLAG_FIRST|CHANNEL_FLAG_LAST);
    assert(ime_calls==3 && caption_calls==3 && last_editing && last_ack==9 && last_seq==7);
    assert(caps_writes==1); // Late monitor's first v2 reply starts negotiation.
    for(size_t i=0;i<10;i++) assert(last_geometry[i]==0);
    calabi_ime_event(&channel,1,CHANNEL_EVENT_DATA_RECEIVED,p,20,20,CHANNEL_FLAG_FIRST|CHANNEL_FLAG_LAST);
    assert(caps_writes==1); // Legacy replies cannot create a write/reply loop.
    channel.caps_attempt_at=GetTickCount64()-1000;
    calabi_ime_event(&channel,1,CHANNEL_EVENT_DATA_RECEIVED,p,20,20,CHANNEL_FLAG_FIRST|CHANNEL_FLAG_LAST);
    assert(caps_writes==2); // A lost advertisement may be retried.
    p[0]=3;
    calabi_ime_event(&channel,1,CHANNEL_EVENT_DATA_RECEIVED,p,40,40,CHANNEL_FLAG_FIRST|CHANNEL_FLAG_LAST);
    p[0]=2;
    calabi_ime_event(&channel,1,CHANNEL_EVENT_DATA_RECEIVED,p,20,20,CHANNEL_FLAG_FIRST|CHANNEL_FLAG_LAST);
    assert(caps_writes==3); // A replacement monitor starts with v2 again.
    const int valid_ime_calls=ime_calls, valid_caption_calls=caption_calls;
    p[0]=3;
    calabi_ime_event(&channel,1,CHANNEL_EVENT_DATA_RECEIVED,p,20,20,CHANNEL_FLAG_FIRST|CHANNEL_FLAG_LAST);
    assert(ime_calls==valid_ime_calls && caption_calls==valid_caption_calls); // Version/size mismatch rejected.
    calabi_ime_event(&channel,1,CHANNEL_EVENT_DATA_RECEIVED,p,13,40,CHANNEL_FLAG_FIRST);
    calabi_ime_event(&channel,1,CHANNEL_EVENT_DATA_RECEIVED,p,40,40,CHANNEL_FLAG_LAST);
    assert(ime_calls==valid_ime_calls && caption_calls==valid_caption_calls); // Overflow fragment rejected.
    puts("IME/caption fixtures passed: v2 fallback, v3 geometry, fragmentation and malformed packets");
    return 0;
}
