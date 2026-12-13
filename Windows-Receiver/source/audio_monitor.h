// 电脑回放与教室麦克风是两个独立采集源。环形缓冲解耦设备采样节奏与网络拉取节奏。
/* Native Windows WASAPI audio monitor for remote whiteboard viewing.
   Captures system playback (WASAPI loopback) and/or microphone, mixes to 16 kHz mono int16 PCM. */
extern void CoTaskMemFree(void *);

typedef struct MMDev MMDev;
typedef struct MMDevEnum MMDevEnum;
typedef struct AudClient AudClient;
typedef struct AudCap AudCap;

struct MMDevEnum {
    struct {
        void *qi, *add;
        U (*release)(MMDevEnum *);
        void *enumEndpoints;
        L (*getDefault)(MMDevEnum *, int, int, MMDev **);
    } *vt;
};
struct MMDev {
    struct {
        void *qi, *add;
        U (*release)(MMDev *);
        L (*activate)(MMDev *, const Guid *, U, void *, void **);
    } *vt;
};
struct AudClient {
    struct {
        void *qi, *add;
        U (*release)(AudClient *);
        L (*initialize)(AudClient *, int, U, int64_t, int64_t, const void *, const Guid *);
        void *getBufSize, *getLatency, *getPadding, *isFmtSupported;
        L (*getMixFormat)(AudClient *, void **);
        void *getPeriod;
        L (*start)(AudClient *);
        L (*stop)(AudClient *);
        void *reset, *setEvent;
        L (*getService)(AudClient *, const Guid *, void **);
    } *vt;
};
struct AudCap {
    struct {
        void *qi, *add;
        U (*release)(AudCap *);
        L (*getBuffer)(AudCap *, unsigned char **, U *, U *, uint64_t *, uint64_t *);
        L (*releaseBuffer)(AudCap *, U);
        L (*getNextPacketSize)(AudCap *, U *);
    } *vt;
};

#pragma pack(push, 1)
typedef struct {
    uint16_t tag, channels;
    uint32_t rate, avgBytes;
    uint16_t align, bits, cbSize;
    uint16_t validBits;
    uint32_t channelMask;
    Guid subFormat;
} WasapiWaveFmt;
#pragma pack(pop)

typedef struct {
    MMDev *dev;
    AudClient *cli;
    AudCap *cap;
    U rate, channels, bits, align;
    int isFloat;
    double step, pos;
    float prev;
    int hasPrev;
    float q[16000];
    int qLen;
    uint64_t nextRetry;
} WasapiStream;

static volatile L audmonLock;
static volatile L audmonRunning;
static volatile int audmonMask;
static volatile uint64_t audmonTouch;
static int16_t audmonRing[32000];
static int audmonHead, audmonCount;

static void audmon_lock(void) {
    L expected = 0;
    while (!__atomic_compare_exchange_n(&audmonLock, &expected, 1, 0, __ATOMIC_ACQUIRE, __ATOMIC_RELAXED)) {
        expected = 0;
        Sleep(0);
    }
}
static void audmon_unlock(void) { __atomic_store_n(&audmonLock, 0, __ATOMIC_RELEASE); }

static void audmon_ring_push(const int16_t *samples, int n) {
    if (n <= 0) return;
    audmon_lock();
    for (int i = 0; i < n; i++) {
        if (audmonCount == 32000) {
            audmonHead = (audmonHead + 1) % 32000;
            audmonCount--;
        }
        audmonRing[(audmonHead + audmonCount) % 32000] = samples[i];
        audmonCount++;
    }
    audmon_unlock();
}

static int audmon_ring_pop(int16_t *out, int maxSamples) {
    audmon_lock();
    int n = audmonCount < maxSamples ? audmonCount : maxSamples;
    for (int i = 0; i < n; i++) {
        out[i] = audmonRing[audmonHead];
        audmonHead = (audmonHead + 1) % 32000;
    }
    audmonCount -= n;
    audmon_unlock();
    return n;
}

static void audmon_ring_clear(void) {
    audmon_lock();
    audmonHead = 0;
    audmonCount = 0;
    audmon_unlock();
}

// 关闭采集时释放对应设备接口，切换音源后不能继续消费上一设备的缓冲。
static void wasapi_close(WasapiStream *s) {
    if (s->cli) s->cli->vt->stop(s->cli);
    if (s->cap) { s->cap->vt->release(s->cap); s->cap = 0; }
    if (s->cli) { s->cli->vt->release(s->cli); s->cli = 0; }
    if (s->dev) { s->dev->vt->release(s->dev); s->dev = 0; }
    s->qLen = 0;
    s->pos = 0.0;
    s->hasPrev = 0;
    s->prev = 0.0f;
}

static int wasapi_open(MMDevEnum *en, int dataFlow, U flags, WasapiStream *s) {
    static const Guid IID_IAudioClient = {0x1cb9ad4c, 0xdbfa, 0x4c32, {0xb1, 0x78, 0xc2, 0xf5, 0x68, 0xa7, 0x03, 0xb2}};
    static const Guid IID_IAudioCaptureClient = {0xc8adbd64, 0xe71e, 0x48a0, {0xa4, 0xde, 0x18, 0x5c, 0x39, 0x5c, 0xd3, 0x17}};
    static const Guid SUB_FLOAT = {0x00000003, 0x0000, 0x0010, {0x80, 0x00, 0x00, 0xaa, 0x00, 0x38, 0x9b, 0x71}};

    wasapi_close(s);
    if (!en || en->vt->getDefault(en, dataFlow, 0, &s->dev) < 0 || !s->dev) goto fail;
    if (s->dev->vt->activate(s->dev, &IID_IAudioClient, 23, 0, (void **)&s->cli) < 0 || !s->cli) goto fail;

    void *rawFmt = 0;
    if (s->cli->vt->getMixFormat(s->cli, &rawFmt) < 0 || !rawFmt) goto fail;
    const WasapiWaveFmt *wf = (const WasapiWaveFmt *)rawFmt;
    s->rate = wf->rate;
    s->channels = wf->channels;
    s->bits = wf->bits;
    s->align = wf->align;
    s->isFloat = (wf->tag == 3) || (wf->tag == 0xfffe && wf->cbSize >= 22 && bytes_eq((const unsigned char *)&wf->subFormat, (const char *)&SUB_FLOAT, (int)sizeof(Guid)));

    L hr = s->cli->vt->initialize(s->cli, 0, flags, 500000, 0, rawFmt, 0);
    CoTaskMemFree(rawFmt);
    if (hr < 0 || s->rate < 8000 || s->rate > 384000 || s->channels < 1 || s->channels > 16) goto fail;
    if (s->cli->vt->getService(s->cli, &IID_IAudioCaptureClient, (void **)&s->cap) < 0 || !s->cap) goto fail;
    if (s->cli->vt->start(s->cli) < 0) goto fail;

    s->step = (double)s->rate / 16000.0;
    s->pos = 0.0;
    s->prev = 0.0f;
    s->hasPrev = 0;
    s->qLen = 0;
    return 1;
fail:
    wasapi_close(s);
    s->nextRetry = GetTickCount64() + 1500;
    return 0;
}

static float wasapi_read_mono(const WasapiStream *s, const unsigned char *frame) {
    float sum = 0.0f;
    U ch = s->channels;
    if (s->isFloat && s->bits == 32) {
        const float *fp = (const float *)frame;
        for (U c = 0; c < ch; c++) sum += fp[c];
    } else if (s->bits == 16) {
        const int16_t *sp = (const int16_t *)frame;
        for (U c = 0; c < ch; c++) sum += (float)sp[c] * (1.0f / 32768.0f);
    } else if (s->bits == 32) {
        const int32_t *ip = (const int32_t *)frame;
        for (U c = 0; c < ch; c++) sum += (float)ip[c] * (1.0f / 2147483648.0f);
    } else if (s->bits == 24) {
        for (U c = 0; c < ch; c++) {
            const unsigned char *b = frame + c * 3;
            int32_t v = (int32_t)(((U)b[0] << 8) | ((U)b[1] << 16) | ((U)b[2] << 24));
            sum += (float)v * (1.0f / 2147483648.0f);
        }
    }
    return sum / (float)ch;
}

static void wasapi_push_q(WasapiStream *s, float v) {
    if (s->qLen >= 16000) {
        int drop = 1600;
        for (int i = 0; i < s->qLen - drop; i++) s->q[i] = s->q[i + drop];
        s->qLen -= drop;
    }
    s->q[s->qLen++] = v;
}

static int wasapi_pump(WasapiStream *s) {
    if (!s->cap) return 0;
    for (int iter = 0; iter < 16; iter++) {
        U pkt = 0;
        if (s->cap->vt->getNextPacketSize(s->cap, &pkt) < 0) {
            wasapi_close(s);
            s->nextRetry = GetTickCount64() + 1000;
            return -1;
        }
        if (!pkt) break;
        unsigned char *data = 0;
        U frames = 0, flags = 0;
        if (s->cap->vt->getBuffer(s->cap, &data, &frames, &flags, 0, 0) < 0) {
            wasapi_close(s);
            s->nextRetry = GetTickCount64() + 1000;
            return -1;
        }
        if (frames > 0) {
            int silent = (flags & 2u) || !data;
            while (s->pos < (double)frames) {
                int idx = (int)s->pos;
                float frac = (float)(s->pos - (double)idx);
                float cur = silent ? 0.0f : wasapi_read_mono(s, data + (size_t)idx * s->align);
                float a = (idx == 0) ? (s->hasPrev ? s->prev : cur)
                                     : (silent ? 0.0f : wasapi_read_mono(s, data + (size_t)(idx - 1) * s->align));
                wasapi_push_q(s, a + (cur - a) * frac);
                s->pos += s->step;
            }
            s->prev = silent ? 0.0f : wasapi_read_mono(s, data + (size_t)(frames - 1) * s->align);
            s->hasPrev = 1;
            s->pos -= (double)frames;
            if (s->pos < 0.0) s->pos = 0.0;
        }
        s->cap->vt->releaseBuffer(s->cap, frames);
    }
    return 0;
}

static int16_t audmon_clip(float v) {
    if (v > 1.0f) v = 1.0f;
    if (v < -1.0f) v = -1.0f;
    return (int16_t)(v * 32767.0f);
}

static void wasapi_consume(WasapiStream *s, int n) {
    if (n <= 0) return;
    if (n >= s->qLen) { s->qLen = 0; return; }
    for (int i = 0; i < s->qLen - n; i++) s->q[i] = s->q[i + n];
    s->qLen -= n;
}

static U audmon_thread(void *arg) {
    (void)arg;
    static const Guid CLSID_MMDevEnum = {0xbcde0395, 0xe52f, 0x467c, {0x8e, 0x3d, 0xc4, 0x57, 0x92, 0x91, 0x69, 0x2e}};
    static const Guid IID_MMDevEnum = {0xa95664d2, 0x9614, 0x4f35, {0xa7, 0x46, 0xde, 0x8d, 0xb6, 0x36, 0x17, 0xe6}};

    L co = CoInitializeEx(0, 0);
    MMDevEnum *en = 0;
    CoCreateInstance(&CLSID_MMDevEnum, 0, 23, &IID_MMDevEnum, (void **)&en);

    WasapiStream sys = {0}, mic = {0};
    int16_t mixBuf[4096];

    while (1) {
        int mask = __atomic_load_n(&audmonMask, __ATOMIC_ACQUIRE);
        uint64_t nowMs = GetTickCount64();
        uint64_t lastTouch = __atomic_load_n(&audmonTouch, __ATOMIC_ACQUIRE);
        if (!mask || (nowMs > lastTouch && nowMs - lastTouch > 10000)) {
            __atomic_store_n(&audmonMask, 0, __ATOMIC_RELEASE);
            break;
        }
        int wantSys = (mask & 1) != 0;
        int wantMic = (mask & 2) != 0;

        if (wantSys && !sys.cap && nowMs >= sys.nextRetry) wasapi_open(en, 0, 0x00020000u, &sys);
        if (!wantSys && sys.cap) wasapi_close(&sys);
        if (wantMic && !mic.cap && nowMs >= mic.nextRetry) wasapi_open(en, 1, 0, &mic);
        if (!wantMic && mic.cap) wasapi_close(&mic);

        if (wantSys && sys.cap) wasapi_pump(&sys);
        if (wantMic && mic.cap) wasapi_pump(&mic);

        if (wantSys && wantMic) {
            if (sys.qLen > 0 && mic.qLen > 0) {
                int n = sys.qLen < mic.qLen ? sys.qLen : mic.qLen;
                if (n > 4096) n = 4096;
                for (int i = 0; i < n; i++) mixBuf[i] = audmon_clip(sys.q[i] + mic.q[i]);
                wasapi_consume(&sys, n);
                wasapi_consume(&mic, n);
                audmon_ring_push(mixBuf, n);
            } else if (mic.qLen >= 640 && sys.qLen == 0) {
                int n = mic.qLen > 4096 ? 4096 : mic.qLen;
                for (int i = 0; i < n; i++) mixBuf[i] = audmon_clip(mic.q[i]);
                wasapi_consume(&mic, n);
                audmon_ring_push(mixBuf, n);
            } else if (sys.qLen >= 640 && mic.qLen == 0) {
                int n = sys.qLen > 4096 ? 4096 : sys.qLen;
                for (int i = 0; i < n; i++) mixBuf[i] = audmon_clip(sys.q[i]);
                wasapi_consume(&sys, n);
                audmon_ring_push(mixBuf, n);
            }
        } else if (wantSys && sys.qLen > 0) {
            int n = sys.qLen > 4096 ? 4096 : sys.qLen;
            for (int i = 0; i < n; i++) mixBuf[i] = audmon_clip(sys.q[i]);
            wasapi_consume(&sys, n);
            audmon_ring_push(mixBuf, n);
        } else if (wantMic && mic.qLen > 0) {
            int n = mic.qLen > 4096 ? 4096 : mic.qLen;
            for (int i = 0; i < n; i++) mixBuf[i] = audmon_clip(mic.q[i]);
            wasapi_consume(&mic, n);
            audmon_ring_push(mixBuf, n);
        }
        Sleep(15);
    }

    wasapi_close(&sys);
    wasapi_close(&mic);
    if (en) en->vt->release(en);
    if (co >= 0) CoUninitialize();
    audmon_ring_clear();
    __atomic_store_n(&audmonRunning, 0, __ATOMIC_RELEASE);
    return 0;
}

static void audmon_stop(void) {
    __atomic_store_n(&audmonMask, 0, __ATOMIC_RELEASE);
    audmon_ring_clear();
}

static int audmon_command(Command *cmd, int mask) {
    if (!cmd->cloudLease) return 403;
    __atomic_store_n(&audmonTouch, GetTickCount64(), __ATOMIC_RELEASE);
    __atomic_store_n(&audmonMask, mask, __ATOMIC_RELEASE);
    if (!mask) {
        audmon_ring_clear();
        memcpy(cmd->result, "A1|stopped", 11);
        return 200;
    }
    L expected = 0;
    if (__atomic_compare_exchange_n(&audmonRunning, &expected, 1, 0, __ATOMIC_ACQ_REL, __ATOMIC_RELAXED)) {
        H th = CreateThread(0, 0, audmon_thread, 0, 0, 0);
        if (th) CloseHandle(th);
        else { __atomic_store_n(&audmonRunning, 0, __ATOMIC_RELEASE); return 503; }
    }
    int16_t pcm[16000];
    int n = audmon_ring_pop(pcm, 16000);
    size_t rawBytes = (size_t)n * 2;
    size_t b64Len = 4 * ((rawBytes + 2) / 3);
    cmd->details = malloc(b64Len + 4);
    if (!cmd->details) return 503;
    static const char abc[] = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
    char *out = cmd->details;
    *out++ = 'A'; *out++ = '1'; *out++ = '|';
    const unsigned char *p = (const unsigned char *)pcm;
    for (size_t i = 0; i < rawBytes; i += 3) {
        U v = ((U)p[i] << 16) | (i + 1 < rawBytes ? (U)p[i + 1] << 8 : 0) | (i + 2 < rawBytes ? p[i + 2] : 0);
        *out++ = abc[v >> 18];
        *out++ = abc[(v >> 12) & 63];
        *out++ = i + 1 < rawBytes ? abc[(v >> 6) & 63] : '=';
        *out++ = i + 2 < rawBytes ? abc[v & 63] : '=';
    }
    *out = 0;
    return 200;
}
