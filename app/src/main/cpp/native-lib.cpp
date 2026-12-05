#include <jni.h>
#include <cmath>
#include <vector>
#include <algorithm>
#include <atomic>
#include <cstring>
#include <dlfcn.h>
#include <aaudio/AAudio.h>

static constexpr float kPi = 3.14159265358979323846f;
static constexpr int kMaxDelaySamples = 96000 * 4;
static constexpr int kRecRingSize = 262144;

static inline float clampf(float v, float lo, float hi) {
    return v < lo ? lo : (v > hi ? hi : v);
}

struct AAudioApi {
    void* lib = nullptr;
    aaudio_result_t (*createStreamBuilder)(AAudioStreamBuilder**) = nullptr;
    void (*setDirection)(AAudioStreamBuilder*, aaudio_direction_t) = nullptr;
    void (*setPerformanceMode)(AAudioStreamBuilder*, aaudio_performance_mode_t) = nullptr;
    void (*setSharingMode)(AAudioStreamBuilder*, aaudio_sharing_mode_t) = nullptr;
    void (*setFormat)(AAudioStreamBuilder*, aaudio_format_t) = nullptr;
    void (*setChannelCount)(AAudioStreamBuilder*, int32_t) = nullptr;
    void (*setSampleRate)(AAudioStreamBuilder*, int32_t) = nullptr;
    void (*setInputPreset)(AAudioStreamBuilder*, int32_t) = nullptr;
    void (*setDataCallback)(AAudioStreamBuilder*, AAudioStream_dataCallback, void*) = nullptr;
    aaudio_result_t (*openStream)(AAudioStreamBuilder*, AAudioStream**) = nullptr;
    aaudio_result_t (*deleteBuilder)(AAudioStreamBuilder*) = nullptr;
    aaudio_result_t (*requestStart)(AAudioStream*) = nullptr;
    aaudio_result_t (*requestStop)(AAudioStream*) = nullptr;
    aaudio_result_t (*closeStream)(AAudioStream*) = nullptr;
    aaudio_result_t (*readStream)(AAudioStream*, void*, int32_t, int64_t) = nullptr;
    int32_t (*getSampleRate)(AAudioStream*) = nullptr;
    int32_t (*getFramesPerBurst)(AAudioStream*) = nullptr;
    aaudio_result_t (*setBufferSizeInFrames)(AAudioStream*, int32_t) = nullptr;

    bool load() {
        if (lib) return true;
        lib = dlopen("libaaudio.so", RTLD_NOW);
        if (!lib) return false;
        createStreamBuilder = (decltype(createStreamBuilder))dlsym(lib, "AAudio_createStreamBuilder");
        setDirection = (decltype(setDirection))dlsym(lib, "AAudioStreamBuilder_setDirection");
        setPerformanceMode = (decltype(setPerformanceMode))dlsym(lib, "AAudioStreamBuilder_setPerformanceMode");
        setSharingMode = (decltype(setSharingMode))dlsym(lib, "AAudioStreamBuilder_setSharingMode");
        setFormat = (decltype(setFormat))dlsym(lib, "AAudioStreamBuilder_setFormat");
        setChannelCount = (decltype(setChannelCount))dlsym(lib, "AAudioStreamBuilder_setChannelCount");
        setSampleRate = (decltype(setSampleRate))dlsym(lib, "AAudioStreamBuilder_setSampleRate");
        setInputPreset = (decltype(setInputPreset))dlsym(lib, "AAudioStreamBuilder_setInputPreset");
        setDataCallback = (decltype(setDataCallback))dlsym(lib, "AAudioStreamBuilder_setDataCallback");
        openStream = (decltype(openStream))dlsym(lib, "AAudioStreamBuilder_openStream");
        deleteBuilder = (decltype(deleteBuilder))dlsym(lib, "AAudioStreamBuilder_delete");
        requestStart = (decltype(requestStart))dlsym(lib, "AAudioStream_requestStart");
        requestStop = (decltype(requestStop))dlsym(lib, "AAudioStream_requestStop");
        closeStream = (decltype(closeStream))dlsym(lib, "AAudioStream_close");
        readStream = (decltype(readStream))dlsym(lib, "AAudioStream_read");
        getSampleRate = (decltype(getSampleRate))dlsym(lib, "AAudioStream_getSampleRate");
        getFramesPerBurst = (decltype(getFramesPerBurst))dlsym(lib, "AAudioStream_getFramesPerBurst");
        setBufferSizeInFrames = (decltype(setBufferSizeInFrames))dlsym(lib, "AAudioStream_setBufferSizeInFrames");
        return createStreamBuilder && openStream && requestStart && readStream;
    }
};

struct Biquad {
    float b0 = 1.f, b1 = 0.f, b2 = 0.f, a1 = 0.f, a2 = 0.f;
    float z1 = 0.f, z2 = 0.f;

    void setHighPass(float fs, float freq, float q) {
        float w0 = 2.f * kPi * freq / fs;
        float cosw = cosf(w0), sinw = sinf(w0);
        float alpha = sinw / (2.f * q);
        float a0 = 1.f + alpha;
        b0 = ((1.f + cosw) * 0.5f) / a0;
        b1 = -(1.f + cosw) / a0;
        b2 = ((1.f + cosw) * 0.5f) / a0;
        a1 = (-2.f * cosw) / a0;
        a2 = (1.f - alpha) / a0;
    }

    void setLowPass(float fs, float freq, float q) {
        float w0 = 2.f * kPi * freq / fs;
        float cosw = cosf(w0), sinw = sinf(w0);
        float alpha = sinw / (2.f * q);
        float a0 = 1.f + alpha;
        b0 = ((1.f - cosw) * 0.5f) / a0;
        b1 = (1.f - cosw) / a0;
        b2 = ((1.f - cosw) * 0.5f) / a0;
        a1 = (-2.f * cosw) / a0;
        a2 = (1.f - alpha) / a0;
    }

    void setPeaking(float fs, float freq, float q, float gainDb) {
        float A = powf(10.f, gainDb / 40.f);
        float w0 = 2.f * kPi * freq / fs;
        float cosw = cosf(w0), sinw = sinf(w0);
        float alpha = sinw / (2.f * q);
        float a0 = 1.f + alpha / A;
        b0 = (1.f + alpha * A) / a0;
        b1 = (-2.f * cosw) / a0;
        b2 = (1.f - alpha * A) / a0;
        a1 = (-2.f * cosw) / a0;
        a2 = (1.f - alpha / A) / a0;
    }

    inline float process(float x) {
        float y = b0 * x + z1;
        z1 = b1 * x - a1 * y + z2;
        z2 = b2 * x - a2 * y;
        return y;
    }
};

struct CombFilter {
    std::vector<float> buf;
    int idx = 0;
    float lpState = 0.f;

    void init(int size) {
        buf.assign(std::max(16, size), 0.f);
        idx = 0;
        lpState = 0.f;
    }

    inline float process(float x, float feedback, float damp) {
        float out = buf[idx];
        lpState = out * (1.f - damp) + lpState * damp;
        buf[idx] = x + lpState * feedback;
        if (++idx >= (int)buf.size()) idx = 0;
        return out;
    }
};

struct AllPassFilter {
    std::vector<float> buf;
    int idx = 0;

    void init(int size) {
        buf.assign(std::max(16, size), 0.f);
        idx = 0;
    }

    inline float process(float x) {
        float bufOut = buf[idx];
        float out = -x + bufOut;
        buf[idx] = x + bufOut * 0.5f;
        if (++idx >= (int)buf.size()) idx = 0;
        return out;
    }
};

class NaatVocalDspEngine {
public:
    AAudioApi aa;
    AAudioStream* inStream = nullptr;
    AAudioStream* outStream = nullptr;
    std::atomic<bool> running{false};
    std::atomic<int> activeSampleRate{48000};
    int warmupCallbacks = 0;
    float lastSample = 0.f;

    float sampleRate = 48000.f;
    float scratchIn[4096];

    std::atomic<float> echoLevel{0.55f};
    std::atomic<float> feedback{0.48f};
    std::atomic<float> delayMs{380.f};
    std::atomic<float> reverbMix{0.32f};
    std::atomic<float> reverbDecay{0.82f};
    std::atomic<float> reverbDamp{0.35f};
    std::atomic<float> eqLowDb{2.0f};
    std::atomic<float> eqPresDb{3.5f};
    std::atomic<float> deEssAmt{0.65f};
    std::atomic<float> gateThresh{0.0020f};
    std::atomic<float> masterGain{1.0f};
    std::atomic<bool> pingPong{true};
    std::atomic<bool> hold{false};
    std::atomic<bool> onlyEcho{false};
    std::atomic<bool> bypass{false};
    std::atomic<bool> eqDirty{true};
    std::atomic<bool> clearRequested{false};

    std::atomic<float> inMeter{0.f};
    std::atomic<float> outMeter{0.f};

    std::atomic<bool> recording{false};
    int16_t recRing[kRecRingSize];
    std::atomic<int> recWrite{0};
    std::atomic<int> recRead{0};

    float sEchoLevel = 0.55f;
    float sFeedback = 0.48f;
    float sDelaySamples = 48000.f * 0.38f;
    float sReverbMix = 0.32f;

    Biquad hpf, hissLp, lowWarm, presence, deEsser, echoLpL, echoLpR;
    float compEnv = 0.f;
    float rmsEnv = 0.f;
    float gateEnv = 0.f;

    std::vector<float> delayBufL, delayBufR;
    int writeIdx = 0;

    CombFilter combL[4], combR[4];
    AllPassFilter apL[2], apR[2];

    void initDsp(float fs) {
        sampleRate = fs > 8000.f ? fs : 48000.f;
        activeSampleRate.store((int)sampleRate);
        delayBufL.assign(kMaxDelaySamples, 0.f);
        delayBufR.assign(kMaxDelaySamples, 0.f);
        writeIdx = 0;
        sDelaySamples = sampleRate * (delayMs.load() * 0.001f);

        hpf.setHighPass(sampleRate, 100.f, 0.707f);
        hissLp.setLowPass(sampleRate, 10500.f, 0.707f);
        echoLpL.setLowPass(sampleRate, 3600.f, 0.707f);
        echoLpR.setLowPass(sampleRate, 3600.f, 0.707f);
        refreshEq();

        float scale = sampleRate / 48000.f;
        const int cL[4] = {1557, 1617, 1491, 1422};
        const int cR[4] = {1580, 1640, 1514, 1445};
        for (int i = 0; i < 4; ++i) {
            combL[i].init((int)(cL[i] * scale));
            combR[i].init((int)(cR[i] * scale));
        }
        apL[0].init((int)(225 * scale));
        apL[1].init((int)(556 * scale));
        apR[0].init((int)(248 * scale));
        apR[1].init((int)(579 * scale));
    }

    void refreshEq() {
        lowWarm.setPeaking(sampleRate, 240.f, 1.1f, eqLowDb.load());
        presence.setPeaking(sampleRate, 3200.f, 1.3f, eqPresDb.load());
        deEsser.setPeaking(sampleRate, 6800.f, 2.8f, -4.5f * deEssAmt.load());
        eqDirty.store(false);
    }

    inline float readDelay(const std::vector<float>& buf, float delaySamples) {
        float readPos = (float)writeIdx - delaySamples;
        while (readPos < 0.f) readPos += (float)kMaxDelaySamples;
        int idx0 = (int)readPos % kMaxDelaySamples;
        int idx1 = (idx0 + 1) % kMaxDelaySamples;
        float frac = readPos - floorf(readPos);
        return buf[idx0] * (1.f - frac) + buf[idx1] * frac;
    }

    void processBlock(const float* inMono, float* outStereo, int frames) {
        if (eqDirty.load()) refreshEq();
        if (clearRequested.exchange(false)) {
            std::fill(delayBufL.begin(), delayBufL.end(), 0.f);
            std::fill(delayBufR.begin(), delayBufR.end(), 0.f);
        }

        const float targetEcho = bypass.load() ? 0.f : echoLevel.load();
        const float targetFb = hold.load() ? 0.92f : std::min(0.86f, feedback.load());
        const float targetDelaySamp = clampf(delayMs.load() * 0.001f * sampleRate, 480.f, (float)(kMaxDelaySamples - 16));
        const float targetRevMix = bypass.load() ? 0.f : reverbMix.load();
        const float revFb = clampf(reverbDecay.load(), 0.45f, 0.91f);
        const float revDamp = clampf(reverbDamp.load(), 0.1f, 0.75f);
        const float gThresh = gateThresh.load();
        const float mGain = masterGain.load();
        const bool isPingPong = pingPong.load();
        const bool isOnlyEcho = onlyEcho.load() && !bypass.load();
        const bool isRec = recording.load();

        float peakIn = 0.f;
        float peakOut = 0.f;

        for (int i = 0; i < frames; ++i) {
            sEchoLevel += (targetEcho - sEchoLevel) * 0.002f;
            sFeedback += (targetFb - sFeedback) * 0.002f;
            sDelaySamples += (targetDelaySamp - sDelaySamples) * 0.0008f;
            sReverbMix += (targetRevMix - sReverbMix) * 0.002f;

            float x = hissLp.process(hpf.process(inMono[i]));
            float absX = fabsf(x);
            if (absX > peakIn) peakIn = absX;

            rmsEnv += (absX - rmsEnv) * (absX > rmsEnv ? 0.05f : 0.002f);
            float gateTarget = (rmsEnv > gThresh) ? 1.f : 0.f;
            gateEnv += (gateTarget - gateEnv) * (gateTarget > gateEnv ? 0.012f : 0.0004f);
            x *= gateEnv;

            float v = lowWarm.process(x);
            v = presence.process(v);
            v = deEsser.process(v);

            float absV = fabsf(v);
            compEnv += (absV - compEnv) * (absV > compEnv ? 0.015f : 0.0015f);
            float compGain = 1.f;
            if (compEnv > 0.20f) {
                compGain = powf(compEnv / 0.20f, -0.55f);
            }
            float dry = v * compGain;

            float dL = readDelay(delayBufL, sDelaySamples);
            float dR = readDelay(delayBufR, isPingPong ? sDelaySamples : sDelaySamples * 0.5f);
            float warmL = echoLpL.process(dL);
            float warmR = echoLpR.process(dR);

            if (isPingPong) {
                delayBufL[writeIdx] = dry + warmR * sFeedback;
                delayBufR[writeIdx] = warmL * sFeedback;
            } else {
                delayBufL[writeIdx] = dry + warmL * sFeedback;
                delayBufR[writeIdx] = dry + warmR * sFeedback;
            }
            if (++writeIdx >= kMaxDelaySamples) writeIdx = 0;

            float echoOutL = warmL * sEchoLevel;
            float echoOutR = warmR * sEchoLevel;

            float revIn = (dry + (echoOutL + echoOutR) * 0.25f) * 0.35f;
            float rL = 0.f, rR = 0.f;
            for (int c = 0; c < 4; ++c) {
                rL += combL[c].process(revIn, revFb, revDamp);
                rR += combR[c].process(revIn, revFb, revDamp);
            }
            rL = apL[1].process(apL[0].process(rL * 0.25f));
            rR = apR[1].process(apR[0].process(rR * 0.25f));

            float dryMix = isOnlyEcho ? 0.f : dry;
            float outL = tanhf((dryMix + echoOutL + rL * sReverbMix) * mGain * 0.95f);
            float outR = tanhf((dryMix + echoOutR + rR * sReverbMix) * mGain * 0.95f);

            float absO = std::max(fabsf(outL), fabsf(outR));
            if (absO > peakOut) peakOut = absO;

            outStereo[i * 2] = outL;
            outStereo[i * 2 + 1] = outR;

            if (isRec) {
                int w = recWrite.load(std::memory_order_relaxed);
                int next1 = (w + 1) & (kRecRingSize - 1);
                int next2 = (w + 2) & (kRecRingSize - 1);
                if (next2 != recRead.load(std::memory_order_acquire)) {
                    recRing[w] = (int16_t)(clampf(outL, -1.f, 1.f) * 32767.f);
                    recRing[next1] = (int16_t)(clampf(outR, -1.f, 1.f) * 32767.f);
                    recWrite.store(next2, std::memory_order_release);
                }
            }
        }

        inMeter.store(std::min(1.f, peakIn * 2.4f));
        outMeter.store(std::min(1.f, peakOut * 1.5f));
    }

    static aaudio_data_callback_result_t onAudioOutput(
            AAudioStream* /*stream*/, void* userData, void* audioData, int32_t numFrames) {
        auto* eng = static_cast<NaatVocalDspEngine*>(userData);
        auto* outBuf = static_cast<float*>(audioData);
        if (!eng || !eng->running.load() || numFrames <= 0) {
            std::memset(outBuf, 0, sizeof(float) * numFrames * 2);
            return AAUDIO_CALLBACK_RESULT_CONTINUE;
        }

        int32_t frames = std::min(numFrames, 4096);
        if (eng->inStream) {
            if (eng->warmupCallbacks < 2) {
                eng->warmupCallbacks++;
                std::memset(outBuf, 0, sizeof(float) * frames * 2);
                return AAUDIO_CALLBACK_RESULT_CONTINUE;
            }

            int32_t totalRead = 0;
            int32_t r = eng->aa.readStream(eng->inStream, eng->scratchIn, frames, 1500000LL);
            if (r > 0) totalRead = r;

            if (totalRead < frames) {
                float s = (totalRead > 0) ? eng->scratchIn[totalRead - 1] : eng->lastSample;
                for (int i = totalRead; i < frames; ++i) {
                    s *= 0.92f;
                    eng->scratchIn[i] = s;
                }
            }
            eng->lastSample = eng->scratchIn[frames - 1];
        } else {
            std::memset(eng->scratchIn, 0, sizeof(float) * frames);
        }

        eng->processBlock(eng->scratchIn, outBuf, frames);
        return AAUDIO_CALLBACK_RESULT_CONTINUE;
    }

    bool startAudio() {
        if (running.load()) return true;
        if (!aa.load()) return false;

        AAudioStreamBuilder* outBuilder = nullptr;
        if (aa.createStreamBuilder(&outBuilder) != AAUDIO_OK) return false;
        aa.setDirection(outBuilder, AAUDIO_DIRECTION_OUTPUT);
        aa.setPerformanceMode(outBuilder, AAUDIO_PERFORMANCE_MODE_LOW_LATENCY);
        aa.setSharingMode(outBuilder, AAUDIO_SHARING_MODE_EXCLUSIVE);
        aa.setFormat(outBuilder, AAUDIO_FORMAT_PCM_FLOAT);
        aa.setChannelCount(outBuilder, 2);
        aa.setDataCallback(outBuilder, onAudioOutput, this);

        aaudio_result_t res = aa.openStream(outBuilder, &outStream);
        aa.deleteBuilder(outBuilder);
        if (res != AAUDIO_OK || !outStream) {
            outStream = nullptr;
            return false;
        }

        int32_t fs = aa.getSampleRate ? aa.getSampleRate(outStream) : 48000;
        if (fs <= 0) fs = 48000;
        initDsp((float)fs);

        if (aa.getFramesPerBurst && aa.setBufferSizeInFrames) {
            int32_t burst = aa.getFramesPerBurst(outStream);
            if (burst > 0) aa.setBufferSizeInFrames(outStream, burst * 2);
        }

        AAudioStreamBuilder* inBuilder = nullptr;
        if (aa.createStreamBuilder(&inBuilder) != AAUDIO_OK) {
            stopAudio();
            return false;
        }
        aa.setDirection(inBuilder, AAUDIO_DIRECTION_INPUT);
        aa.setPerformanceMode(inBuilder, AAUDIO_PERFORMANCE_MODE_LOW_LATENCY);
        aa.setSharingMode(inBuilder, AAUDIO_SHARING_MODE_EXCLUSIVE);
        aa.setFormat(inBuilder, AAUDIO_FORMAT_PCM_FLOAT);
        aa.setChannelCount(inBuilder, 1);
        aa.setSampleRate(inBuilder, fs);
        if (aa.setInputPreset) {
            aa.setInputPreset(inBuilder, 9);
        }

        res = aa.openStream(inBuilder, &inStream);
        aa.deleteBuilder(inBuilder);
        if (res != AAUDIO_OK || !inStream) {
            inStream = nullptr;
            stopAudio();
            return false;
        }

        warmupCallbacks = 0;
        lastSample = 0.f;
        running.store(true);
        aa.requestStart(inStream);
        aa.requestStart(outStream);
        return true;
    }

    void stopAudio() {
        running.store(false);
        if (outStream) {
            aa.requestStop(outStream);
            aa.closeStream(outStream);
            outStream = nullptr;
        }
        if (inStream) {
            aa.requestStop(inStream);
            aa.closeStream(inStream);
            inStream = nullptr;
        }
        inMeter.store(0.f);
        outMeter.store(0.f);
    }
};

static NaatVocalDspEngine gEngine;

extern "C" {

JNIEXPORT void JNICALL
Java_com_qadri_ddm_MainActivity_nativeInit(JNIEnv*, jobject, jfloat sampleRate) {
    gEngine.initDsp(sampleRate);
}

JNIEXPORT jboolean JNICALL
Java_com_qadri_ddm_MainActivity_nativeStartAudio(JNIEnv*, jobject) {
    return gEngine.startAudio() ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL
Java_com_qadri_ddm_MainActivity_nativeStopAudio(JNIEnv*, jobject) {
    gEngine.stopAudio();
}

JNIEXPORT jint JNICALL
Java_com_qadri_ddm_MainActivity_nativeGetSampleRate(JNIEnv*, jobject) {
    return gEngine.activeSampleRate.load();
}

JNIEXPORT void JNICALL
Java_com_qadri_ddm_MainActivity_nativeSetParams(
        JNIEnv*, jobject,
        jfloat echoLevel, jfloat feedback, jfloat delayMs,
        jfloat reverbMix, jfloat reverbDecay, jfloat reverbDamp,
        jfloat eqLowDb, jfloat eqPresDb, jfloat deEssAmt,
        jfloat gateThresh, jfloat masterGain,
        jboolean pingPong, jboolean hold, jboolean onlyEcho, jboolean bypass) {
    gEngine.echoLevel.store(echoLevel);
    gEngine.feedback.store(feedback);
    gEngine.delayMs.store(delayMs);
    gEngine.reverbMix.store(reverbMix);
    gEngine.reverbDecay.store(reverbDecay);
    gEngine.reverbDamp.store(reverbDamp);
    gEngine.eqLowDb.store(eqLowDb);
    gEngine.eqPresDb.store(eqPresDb);
    gEngine.deEssAmt.store(deEssAmt);
    gEngine.gateThresh.store(gateThresh);
    gEngine.masterGain.store(masterGain);
    gEngine.pingPong.store(pingPong);
    gEngine.hold.store(hold);
    gEngine.onlyEcho.store(onlyEcho);
    gEngine.bypass.store(bypass);
    gEngine.eqDirty.store(true);
}

JNIEXPORT void JNICALL
Java_com_qadri_ddm_MainActivity_nativeClearTails(JNIEnv*, jobject) {
    gEngine.clearRequested.store(true);
}

JNIEXPORT jfloat JNICALL
Java_com_qadri_ddm_MainActivity_nativeGetInMeter(JNIEnv*, jobject) {
    return gEngine.inMeter.load();
}

JNIEXPORT jfloat JNICALL
Java_com_qadri_ddm_MainActivity_nativeGetOutMeter(JNIEnv*, jobject) {
    return gEngine.outMeter.load();
}

JNIEXPORT void JNICALL
Java_com_qadri_ddm_MainActivity_nativeSetRecording(JNIEnv*, jobject, jboolean enabled) {
    if (enabled) {
        gEngine.recRead.store(0);
        gEngine.recWrite.store(0);
    }
    gEngine.recording.store(enabled);
}

JNIEXPORT jshortArray JNICALL
Java_com_qadri_ddm_MainActivity_nativeDrainRecording(JNIEnv* env, jobject) {
    int r = gEngine.recRead.load(std::memory_order_relaxed);
    int w = gEngine.recWrite.load(std::memory_order_acquire);
    int avail = (w - r) & (kRecRingSize - 1);
    if (avail <= 0) return env->NewShortArray(0);

    std::vector<int16_t> tmp(avail);
    for (int i = 0; i < avail; ++i) {
        tmp[i] = gEngine.recRing[(r + i) & (kRecRingSize - 1)];
    }
    gEngine.recRead.store((r + avail) & (kRecRingSize - 1), std::memory_order_release);

    jshortArray arr = env->NewShortArray(avail);
    env->SetShortArrayRegion(arr, 0, avail, tmp.data());
    return arr;
}

}
