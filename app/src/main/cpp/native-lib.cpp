#include <jni.h>
#include <cmath>
#include <vector>
#include <algorithm>
#include <atomic>
#include <cstring>
#include <memory>
#include <oboe/Oboe.h>

static constexpr float kPi = 3.14159265358979323846f;
static constexpr int kMaxDelaySamples = 96000 * 4;
static constexpr int kShortDelaySamples = 96000 / 2;
static constexpr int kPreDelaySamples = 8192;
static constexpr int kRecRingSize = 262144;

static inline float clampf(float v, float lo, float hi) {
    return v < lo ? lo : (v > hi ? hi : v);
}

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

class NaatOboeEngine : public oboe::AudioStreamDataCallback {
public:
    std::shared_ptr<oboe::AudioStream> inStream;
    std::shared_ptr<oboe::AudioStream> outStream;
    std::atomic<bool> running{false};
    std::atomic<int> activeSampleRate{48000};
    int warmupCallbacks = 0;
    float lastSample = 0.f;

    float sampleRate = 48000.f;
    float scratchIn[4096];

    // Atomic UI Parameters
    std::atomic<float> echoLevel{0.55f};
    std::atomic<float> feedback{0.48f};
    std::atomic<float> delayMs{380.f};
    std::atomic<float> reverbMix{0.32f};
    std::atomic<float> reverbDecay{0.82f};
    std::atomic<float> reverbDamp{0.35f};
    std::atomic<float> micGain{2.2f};
    std::atomic<float> gateThresh{0.0035f};
    std::atomic<float> masterGain{1.0f};
    std::atomic<float> shortMs{115.f};
    std::atomic<float> shortMix{0.38f};
    std::atomic<float> eqLowDb{-2.0f};    // Lightens heavy/boxy low-mids
    std::atomic<float> eqMidDb{3.0f};     // Mithaas / Sweetness (3.5kHz)
    std::atomic<float> eqHighDb{1.5f};    // Soft Air / Clarity (7.2kHz)
    std::atomic<bool> eqDirty{true};
    std::atomic<bool> pingPong{true};
    std::atomic<bool> hold{false};
    std::atomic<bool> pakistaniMode{false};
    std::atomic<bool> autoBeat{false};
    std::atomic<bool> bypass{false};
    std::atomic<bool> clearRequested{false};

    std::atomic<float> inMeter{0.f};
    std::atomic<float> outMeter{0.f};
    std::atomic<float> detectedDelayMs{390.f};

    // Lock-free WAV recording ring buffer
    std::atomic<bool> recording{false};
    int16_t recRing[kRecRingSize];
    std::atomic<int> recWrite{0};
    std::atomic<int> recRead{0};

    // Smoothed DSP parameters
    float sEchoLevel = 0.55f;
    float sFeedback = 0.48f;
    float sDelaySamples = 48000.f * 0.38f;
    float sShortSamples = 48000.f * 0.115f;
    float sReverbMix = 0.32f;

    // Clean Sweet & Surili Vocal Chain + Hiss-Cut
    Biquad rumbleHpf, hissLpf, eqLow, eqSweet, eqAir, revHpf;
    float rmsEnv = 0.f;
    float expGain = 1.f;

    // Auto-tempo onset detector
    float beatFastEnv = 0.f;
    float beatSlowEnv = 0.f;
    int samplesSinceOnset = 0;
    float onsetIntervals[4] = {390.f, 390.f, 390.f, 390.f};
    int onsetIdx = 0;

    // Delay & Pre-Delay Buffers
    std::vector<float> delayBufL, delayBufR;
    int writeIdx = 0;

    std::vector<float> shortBufL, shortBufR;
    int shortWriteIdx = 0;

    float preDelayBuf[kPreDelaySamples];
    int preDelayIdx = 0;
    int preDelayLen = 1440;

    CombFilter combL[4], combR[4];
    AllPassFilter apL[2], apR[2];

    void initDsp(float fs) {
        sampleRate = fs > 8000.f ? fs : 48000.f;
        activeSampleRate.store((int)sampleRate);

        delayBufL.assign(kMaxDelaySamples, 0.f);
        delayBufR.assign(kMaxDelaySamples, 0.f);
        writeIdx = 0;

        shortBufL.assign(kShortDelaySamples, 0.f);
        shortBufR.assign(kShortDelaySamples, 0.f);
        shortWriteIdx = 0;

        std::memset(preDelayBuf, 0, sizeof(preDelayBuf));
        preDelayIdx = 0;
        preDelayLen = std::clamp((int)(sampleRate * 0.030f), 64, kPreDelaySamples - 4);

        sDelaySamples = sampleRate * (delayMs.load() * 0.001f);
        sShortSamples = sampleRate * (shortMs.load() * 0.001f);

        // 140Hz HPF removes heavy/muddy boominess; 9.2kHz LPF cuts mic hiss cleanly
        rumbleHpf.setHighPass(sampleRate, 140.f, 0.707f);
        hissLpf.setLowPass(sampleRate, 9200.f, 0.707f);
        revHpf.setHighPass(sampleRate, 260.f, 0.707f);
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
        eqLow.setPeaking(sampleRate, 280.f, 1.0f, eqLowDb.load());      // Controls heaviness / bhaari-pan
        eqSweet.setPeaking(sampleRate, 3500.f, 1.1f, eqMidDb.load());   // Mithaas / Surili sweetness
        eqAir.setPeaking(sampleRate, 7200.f, 1.2f, eqHighDb.load());    // Soft studio air / clarity
        eqDirty.store(false);
    }

    inline float readDelay(const std::vector<float>& buf, int wIdx, int bufSize, float delaySamples) {
        float readPos = (float)wIdx - delaySamples;
        while (readPos < 0.f) readPos += (float)bufSize;
        int idx0 = (int)readPos % bufSize;
        int idx1 = (idx0 + 1) % bufSize;
        float frac = readPos - floorf(readPos);
        return buf[idx0] * (1.f - frac) + buf[idx1] * frac;
    }

    static inline float cleanLimiter(float x) {
        float ax = fabsf(x);
        if (ax <= 0.85f) return x;
        float sign = (x >= 0.f) ? 1.f : -1.f;
        return sign * (0.85f + 0.14f * tanhf((ax - 0.85f) / 0.14f));
    }

    void processBlock(const float* inMono, float* outStereo, int frames) {
        if (eqDirty.load()) refreshEq();
        if (clearRequested.exchange(false)) {
            std::fill(delayBufL.begin(), delayBufL.end(), 0.f);
            std::fill(delayBufR.begin(), delayBufR.end(), 0.f);
            std::fill(shortBufL.begin(), shortBufL.end(), 0.f);
            std::fill(shortBufR.begin(), shortBufR.end(), 0.f);
            std::memset(preDelayBuf, 0, sizeof(preDelayBuf));
        }

        const bool isPak = pakistaniMode.load();
        const bool isAutoBeat = isPak && autoBeat.load();

        const float targetEcho = bypass.load() ? 0.f : echoLevel.load();
        const float targetFb = hold.load() ? 0.92f : std::min(0.86f, feedback.load());
        const float activeMs = isAutoBeat ? detectedDelayMs.load() : delayMs.load();
        const float targetDelaySamp = clampf(activeMs * 0.001f * sampleRate, 480.f, (float)(kMaxDelaySamples - 16));
        const float targetShortSamp = clampf(shortMs.load() * 0.001f * sampleRate, 480.f, (float)(kShortDelaySamples - 16));
        const float sMix = clampf(shortMix.load(), 0.f, 0.80f);
        const float targetRevMix = bypass.load() ? 0.f : reverbMix.load();
        const float revFb = clampf(reverbDecay.load(), 0.45f, 0.90f);
        const float revDamp = clampf(reverbDamp.load(), 0.12f, 0.65f);
        const float mPreamp = clampf(micGain.load(), 0.5f, 6.0f);
        const float gThresh = gateThresh.load();
        const float mGain = masterGain.load();
        const bool isPingPong = pingPong.load();
        const bool isRec = recording.load();

        float peakIn = 0.f;
        float peakOut = 0.f;

        for (int i = 0; i < frames; ++i) {
            sEchoLevel += (targetEcho - sEchoLevel) * 0.002f;
            sFeedback += (targetFb - sFeedback) * 0.002f;
            sDelaySamples += (targetDelaySamp - sDelaySamples) * (isAutoBeat ? 0.0002f : 0.0008f);
            sShortSamples += (targetShortSamp - sShortSamples) * 0.001f;
            sReverbMix += (targetRevMix - sReverbMix) * 0.002f;

            // 1. Preamp + Rumble/Hiss Cut
            float raw = hissLpf.process(rumbleHpf.process(inMono[i] * mPreamp));
            float absX = fabsf(raw);
            if (absX > peakIn) peakIn = absX;

            // 2. Gentle Downward Expander (reduces background hiss smoothly, never hard-cuts voice)
            rmsEnv += (absX - rmsEnv) * (absX > rmsEnv ? 0.05f : 0.0015f);
            float targetExp = 1.f;
            if (gThresh > 0.0001f && rmsEnv < gThresh) {
                float ratio = rmsEnv / gThresh;
                targetExp = 0.12f + 0.88f * (ratio * ratio); // Smooth floor reduction (no harsh pumping)
            }
            expGain += (targetExp - expGain) * (targetExp > expGain ? 0.02f : 0.0006f);
            float clean = raw * expGain;

            // 3. Sweet & Light 3-Band Vocal EQ (Mithaas + Light Weight + Clarity)
            float dry = eqAir.process(eqSweet.process(eqLow.process(clean)));

            // 4. Auto-Tempo Detection
            if (isAutoBeat) {
                samplesSinceOnset++;
                beatFastEnv += (absX - beatFastEnv) * (absX > beatFastEnv ? 0.08f : 0.004f);
                beatSlowEnv += (absX - beatSlowEnv) * 0.0005f;
                int minSamples = (int)(sampleRate * 0.28f);
                int maxSamples = (int)(sampleRate * 0.65f);
                if (samplesSinceOnset > minSamples && beatFastEnv > (beatSlowEnv * 1.85f + 0.03f)) {
                    if (samplesSinceOnset < maxSamples) {
                        float ms = (samplesSinceOnset * 1000.f) / sampleRate;
                        onsetIntervals[onsetIdx] = ms;
                        onsetIdx = (onsetIdx + 1) & 3;
                        float avgMs = (onsetIntervals[0] + onsetIntervals[1] + onsetIntervals[2] + onsetIntervals[3]) * 0.25f;
                        detectedDelayMs.store(clampf(avgMs, 280.f, 600.f));
                    }
                    samplesSinceOnset = 0;
                }
            }

            float echoOutL = 0.f, echoOutR = 0.f;

            if (!isPak) {
                // --- ENGINE 1: 100% PURE DIGITAL BOSS DD ---
                float dL = readDelay(delayBufL, writeIdx, kMaxDelaySamples, sDelaySamples);
                float dR = readDelay(delayBufR, writeIdx, kMaxDelaySamples, isPingPong ? sDelaySamples : sDelaySamples * 0.5f);

                if (isPingPong) {
                    delayBufL[writeIdx] = dry + dR * sFeedback;
                    delayBufR[writeIdx] = dL * sFeedback;
                } else {
                    delayBufL[writeIdx] = dry + dL * sFeedback;
                    delayBufR[writeIdx] = dry + dR * sFeedback;
                }
                echoOutL = dL * sEchoLevel;
                echoOutR = dR * sEchoLevel;
            } else {
                // --- ENGINE 2: S100 PAKISTANI DUAL DIGITAL ECHO ---
                float sL = readDelay(shortBufL, shortWriteIdx, kShortDelaySamples, sShortSamples);
                float sR = readDelay(shortBufR, shortWriteIdx, kShortDelaySamples, sShortSamples * 1.15f);
                shortBufL[shortWriteIdx] = dry + sL * 0.22f;
                shortBufR[shortWriteIdx] = dry + sR * 0.22f;

                float lL = readDelay(delayBufL, writeIdx, kMaxDelaySamples, sDelaySamples);
                float lR = readDelay(delayBufR, writeIdx, kMaxDelaySamples, isPingPong ? sDelaySamples : sDelaySamples * 0.90f);

                float longIn = dry + (sL + sR) * 0.12f;
                if (isPingPong) {
                    delayBufL[writeIdx] = longIn + lR * sFeedback;
                    delayBufR[writeIdx] = lL * sFeedback;
                } else {
                    delayBufL[writeIdx] = longIn + lL * sFeedback;
                    delayBufR[writeIdx] = longIn + lR * sFeedback;
                }

                echoOutL = (sL * sMix + lL * 0.95f) * sEchoLevel;
                echoOutR = (sR * sMix + lR * 0.95f) * sEchoLevel;
            }

            if (++writeIdx >= kMaxDelaySamples) writeIdx = 0;
            if (++shortWriteIdx >= kShortDelaySamples) shortWriteIdx = 0;

            // 5. 30ms Pre-Delay Studio Hall Reverb
            float revFeed = revHpf.process((dry + (echoOutL + echoOutR) * 0.25f) * 0.30f);
            int pdReadIdx = preDelayIdx - preDelayLen;
            if (pdReadIdx < 0) pdReadIdx += kPreDelaySamples;
            float preDelayed = preDelayBuf[pdReadIdx];
            preDelayBuf[preDelayIdx] = revFeed;
            if (++preDelayIdx >= kPreDelaySamples) preDelayIdx = 0;

            float rL = 0.f, rR = 0.f;
            for (int c = 0; c < 4; ++c) {
                rL += combL[c].process(preDelayed, revFb, revDamp);
                rR += combR[c].process(preDelayed, revFb, revDamp);
            }
            rL = apL[1].process(apL[0].process(rL * 0.25f));
            rR = apR[1].process(apR[0].process(rR * 0.25f));

            // 6. Clean Live Output
            float mixL = (dry + echoOutL + rL * sReverbMix) * mGain;
            float mixR = (dry + echoOutR + rR * sReverbMix) * mGain;
            float liveL = cleanLimiter(mixL);
            float liveR = cleanLimiter(mixR);

            float absO = std::max(fabsf(liveL), fabsf(liveR));
            if (absO > peakOut) peakOut = absO;

            outStereo[i * 2] = liveL;
            outStereo[i * 2 + 1] = liveR;

            // 7. Extra-Loud, Broadcast-Quality WAV Recording (2.8x clean boost + transparent limiter)
            if (isRec) {
                float recL = cleanLimiter(mixL * 2.8f);
                float recR = cleanLimiter(mixR * 2.8f);

                int w = recWrite.load(std::memory_order_relaxed);
                int next1 = (w + 1) & (kRecRingSize - 1);
                int next2 = (w + 2) & (kRecRingSize - 1);
                if (next2 != recRead.load(std::memory_order_acquire)) {
                    recRing[w] = (int16_t)(clampf(recL, -1.f, 1.f) * 32767.f);
                    recRing[next1] = (int16_t)(clampf(recR, -1.f, 1.f) * 32767.f);
                    recWrite.store(next2, std::memory_order_release);
                }
            }
        }

        inMeter.store(std::min(1.f, peakIn * 2.2f));
        outMeter.store(std::min(1.f, peakOut * 1.5f));
    }

    oboe::DataCallbackResult onAudioReady(
            oboe::AudioStream* /*oboeStream*/, void* audioData, int32_t numFrames) override {
        auto* outBuf = static_cast<float*>(audioData);
        if (!running.load() || numFrames <= 0) {
            std::memset(outBuf, 0, sizeof(float) * numFrames * 2);
            return oboe::DataCallbackResult::Continue;
        }

        int32_t frames = std::min(numFrames, 4096);
        if (inStream) {
            if (warmupCallbacks < 3) {
                warmupCallbacks++;
                std::memset(outBuf, 0, sizeof(float) * frames * 2);
                return oboe::DataCallbackResult::Continue;
            }
            auto res = inStream->read(scratchIn, frames, 2000000LL);
            int32_t got = res ? res.value() : 0;
            if (got < frames) {
                float s = (got > 0) ? scratchIn[got - 1] : lastSample;
                for (int i = got; i < frames; ++i) {
                    s *= 0.95f;
                    scratchIn[i] = s;
                }
            }
            lastSample = scratchIn[frames - 1];
        } else {
            std::memset(scratchIn, 0, sizeof(float) * frames);
        }

        processBlock(scratchIn, outBuf, frames);
        return oboe::DataCallbackResult::Continue;
    }

    bool startAudio() {
        if (running.load()) return true;

        oboe::AudioStreamBuilder outBuilder;
        outBuilder.setDirection(oboe::Direction::Output)
                  ->setPerformanceMode(oboe::PerformanceMode::LowLatency)
                  ->setSharingMode(oboe::SharingMode::Exclusive)
                  ->setFormat(oboe::AudioFormat::Float)
                  ->setChannelCount(oboe::ChannelCount::Stereo)
                  ->setDataCallback(this);

        if (outBuilder.openStream(outStream) != oboe::Result::OK || !outStream) {
            outStream.reset();
            return false;
        }

        int32_t fs = outStream->getSampleRate();
        if (fs <= 0) fs = 48000;
        initDsp((float)fs);
        outStream->setBufferSizeInFrames(outStream->getFramesPerBurst() * 2);

        oboe::AudioStreamBuilder inBuilder;
        inBuilder.setDirection(oboe::Direction::Input)
                 ->setPerformanceMode(oboe::PerformanceMode::LowLatency)
                 ->setSharingMode(oboe::SharingMode::Exclusive)
                 ->setFormat(oboe::AudioFormat::Float)
                 ->setChannelCount(oboe::ChannelCount::Mono)
                 ->setSampleRate(fs)
                 ->setInputPreset(oboe::InputPreset::VoiceRecognition);

        if (inBuilder.openStream(inStream) != oboe::Result::OK || !inStream) {
            inStream.reset();
            stopAudio();
            return false;
        }

        warmupCallbacks = 0;
        lastSample = 0.f;
        running.store(true);
        inStream->requestStart();
        outStream->requestStart();
        return true;
    }

    void stopAudio() {
        running.store(false);
        if (outStream) {
            outStream->requestStop();
            outStream->close();
            outStream.reset();
        }
        if (inStream) {
            inStream->requestStop();
            inStream->close();
            inStream.reset();
        }
        inMeter.store(0.f);
        outMeter.store(0.f);
    }
};

static NaatOboeEngine gEngine;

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
        jfloat micGain, jfloat gateThresh, jfloat masterGain,
        jfloat shortMs, jfloat shortMix,
        jfloat eqLowDb, jfloat eqMidDb, jfloat eqHighDb,
        jboolean pingPong, jboolean hold, jboolean pakistaniMode,
        jboolean autoBeat, jboolean bypass) {
    gEngine.echoLevel.store(echoLevel);
    gEngine.feedback.store(feedback);
    gEngine.delayMs.store(delayMs);
    gEngine.reverbMix.store(reverbMix);
    gEngine.reverbDecay.store(reverbDecay);
    gEngine.reverbDamp.store(reverbDamp);
    gEngine.micGain.store(micGain);
    gEngine.gateThresh.store(gateThresh);
    gEngine.masterGain.store(masterGain);
    gEngine.shortMs.store(shortMs);
    gEngine.shortMix.store(shortMix);
    gEngine.eqLowDb.store(eqLowDb);
    gEngine.eqMidDb.store(eqMidDb);
    gEngine.eqHighDb.store(eqHighDb);
    gEngine.eqDirty.store(true);
    gEngine.pingPong.store(pingPong);
    gEngine.hold.store(hold);
    gEngine.pakistaniMode.store(pakistaniMode);
    gEngine.autoBeat.store(autoBeat);
    gEngine.bypass.store(bypass);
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

JNIEXPORT jfloat JNICALL
Java_com_qadri_ddm_MainActivity_nativeGetDetectedDelayMs(JNIEnv*, jobject) {
    return gEngine.detectedDelayMs.load();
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
