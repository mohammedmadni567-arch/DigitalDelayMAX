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
    std::atomic<float> micGain{2.2f};       // Dynamic mic clean preamp boost
    std::atomic<float> gateThresh{0.0025f}; // Soft expander threshold
    std::atomic<float> masterGain{1.0f};
    std::atomic<bool> pingPong{true};
    std::atomic<bool> hold{false};
    std::atomic<bool> pakistaniMode{false}; // false = BOSS DD, true = Pakistani Echo
    std::atomic<int> pakStyle{0};           // 0 = Owais Raza, 1 = Hafiz Tahir, 2 = Zohaib Ashrafi
    std::atomic<bool> autoBeat{false};      // Auto-beat tempo lock for Naat
    std::atomic<bool> bypass{false};
    std::atomic<bool> clearRequested{false};

    std::atomic<float> inMeter{0.f};
    std::atomic<float> outMeter{0.f};
    std::atomic<float> detectedDelayMs{380.f};

    // Lock-free WAV recording ring buffer
    std::atomic<bool> recording{false};
    int16_t recRing[kRecRingSize];
    std::atomic<int> recWrite{0};
    std::atomic<int> recRead{0};
    float recLevelGain = 2.2f;

    // Smoothed DSP parameters
    float sEchoLevel = 0.55f;
    float sFeedback = 0.48f;
    float sDelaySamples = 48000.f * 0.38f;
    float sReverbMix = 0.32f;

    // Clean vocal & echo filters (removes hiss without colouring original voice)
    Biquad rumbleHpf, hissLpf, echoToneL, echoToneR;
    int lastPakToneStyle = -1;
    float rmsEnv = 0.f;
    float expGain = 1.f;

    // Auto-beat onset detector state
    float beatFastEnv = 0.f;
    float beatSlowEnv = 0.f;
    int samplesSinceOnset = 0;
    float onsetIntervals[4] = {380.f, 380.f, 380.f, 380.f};
    int onsetIdx = 0;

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

        // 80Hz sub-rumble cut + 8.5kHz clean hiss cut (keeps 100% original voice natural)
        rumbleHpf.setHighPass(sampleRate, 80.f, 0.707f);
        hissLpf.setLowPass(sampleRate, 8500.f, 0.707f);
        updateEchoTone(false, 0);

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

    void updateEchoTone(bool isPak, int style) {
        int key = isPak ? (10 + style) : 0;
        if (key == lastPakToneStyle) return;
        lastPakToneStyle = key;

        float cutoff = 5200.f; // Clean BOSS DD default
        if (isPak) {
            if (style == 0) cutoff = 2900.f;      // Owais Raza Qadri: warm deep repeats
            else if (style == 1) cutoff = 4400.f; // Hafiz Tahir Qadri: crisp punchy repeats
            else cutoff = 3400.f;                 // Zohaib Ashrafi: soulful smooth repeats
        }
        echoToneL.setLowPass(sampleRate, cutoff, 0.707f);
        echoToneR.setLowPass(sampleRate, cutoff, 0.707f);
    }

    inline float readDelay(const std::vector<float>& buf, float delaySamples) {
        float readPos = (float)writeIdx - delaySamples;
        while (readPos < 0.f) readPos += (float)kMaxDelaySamples;
        int idx0 = (int)readPos % kMaxDelaySamples;
        int idx1 = (idx0 + 1) % kMaxDelaySamples;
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
        if (clearRequested.exchange(false)) {
            std::fill(delayBufL.begin(), delayBufL.end(), 0.f);
            std::fill(delayBufR.begin(), delayBufR.end(), 0.f);
        }

        const bool isPak = pakistaniMode.load();
        const int pStyle = pakStyle.load();
        const bool isAutoBeat = isPak && autoBeat.load();
        updateEchoTone(isPak, pStyle);

        const float targetEcho = bypass.load() ? 0.f : echoLevel.load();
        const float targetFb = hold.load() ? 0.92f : std::min(0.86f, feedback.load());
        const float activeMs = isAutoBeat ? detectedDelayMs.load() : delayMs.load();
        const float targetDelaySamp = clampf(activeMs * 0.001f * sampleRate, 480.f, (float)(kMaxDelaySamples - 16));
        const float targetRevMix = bypass.load() ? 0.f : reverbMix.load();
        const float revFb = clampf(reverbDecay.load(), 0.45f, 0.90f);
        const float revDamp = clampf(reverbDamp.load(), 0.1f, 0.70f);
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
            sReverbMix += (targetRevMix - sReverbMix) * 0.002f;

            // 1. Clean Dynamic Mic Preamp + Hiss & Rumble Removal (100% natural voice)
            float raw = inMono[i] * mPreamp;
            float clean = hissLpf.process(rumbleHpf.process(raw));
            float absX = fabsf(clean);
            if (absX > peakIn) peakIn = absX;

            // 2. Smooth Soft-Expander (no sudden hiss pumping when speaking!)
            rmsEnv += (absX - rmsEnv) * (absX > rmsEnv ? 0.04f : 0.0015f);
            float targetExp = 1.f;
            if (gThresh > 0.0001f && rmsEnv < gThresh) {
                float ratio = rmsEnv / gThresh;
                targetExp = ratio * ratio; // Smooth quadratic downward expansion
            }
            expGain += (targetExp - expGain) * (targetExp > expGain ? 0.015f : 0.0006f);
            float dry = clean * expGain;

            // 3. Auto-Beat Tempo Detection for Pakistani Naat Mode
            if (isAutoBeat) {
                samplesSinceOnset++;
                beatFastEnv += (absX - beatFastEnv) * (absX > beatFastEnv ? 0.08f : 0.004f);
                beatSlowEnv += (absX - beatSlowEnv) * 0.0005f;
                int minSamples = (int)(sampleRate * 0.26f); // 260ms min
                int maxSamples = (int)(sampleRate * 0.65f); // 650ms max
                if (samplesSinceOnset > minSamples && beatFastEnv > (beatSlowEnv * 1.85f + 0.03f)) {
                    if (samplesSinceOnset < maxSamples) {
                        float ms = (samplesSinceOnset * 1000.f) / sampleRate;
                        onsetIntervals[onsetIdx] = ms;
                        onsetIdx = (onsetIdx + 1) & 3;
                        float avgMs = (onsetIntervals[0] + onsetIntervals[1] + onsetIntervals[2] + onsetIntervals[3]) * 0.25f;
                        detectedDelayMs.store(clampf(avgMs, 260.f, 600.f));
                    }
                    samplesSinceOnset = 0;
                }
            }

            // 4. Echo Engine: BOSS DD Mode vs Pakistani Naat Echo Mode
            float dL = 0.f, dR = 0.f;
            if (!isPak) {
                // 100% Classic BOSS DD Stereo / Ping-Pong Delay
                dL = readDelay(delayBufL, sDelaySamples);
                dR = readDelay(delayBufR, isPingPong ? sDelaySamples : sDelaySamples * 0.5f);
            } else {
                // Pakistani Naat Signature Multi-Tap Echo
                if (pStyle == 0) {
                    // Owais Raza Qadri: Main deep repeat + subtle 0.5x warm pre-tap
                    dL = readDelay(delayBufL, sDelaySamples) * 0.85f + readDelay(delayBufL, sDelaySamples * 0.5f) * 0.22f;
                    dR = readDelay(delayBufR, sDelaySamples) * 0.85f + readDelay(delayBufR, sDelaySamples * 0.5f) * 0.22f;
                } else if (pStyle == 1) {
                    // Hafiz Tahir Qadri: Tight, crisp rhythmic stereo delay
                    dL = readDelay(delayBufL, sDelaySamples);
                    dR = readDelay(delayBufR, sDelaySamples);
                } else {
                    // Zohaib Ashrafi: Wide soulful dotted-feel stereo flow
                    dL = readDelay(delayBufL, sDelaySamples);
                    dR = readDelay(delayBufR, sDelaySamples * 0.75f);
                }
            }

            float warmL = echoToneL.process(dL);
            float warmR = echoToneR.process(dR);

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

            // 5. Studio Hall Reverb
            float revIn = (dry + (echoOutL + echoOutR) * 0.22f) * 0.30f;
            float rL = 0.f, rR = 0.f;
            for (int c = 0; c < 4; ++c) {
                rL += combL[c].process(revIn, revFb, revDamp);
                rR += combR[c].process(revIn, revFb, revDamp);
            }
            rL = apL[1].process(apL[0].process(rL * 0.25f));
            rR = apR[1].process(apR[0].process(rR * 0.25f));

            // 6. Live Clean Output
            float liveL = cleanLimiter((dry + echoOutL + rL * sReverbMix) * mGain);
            float liveR = cleanLimiter((dry + echoOutR + rR * sReverbMix) * mGain);

            float absO = std::max(fabsf(liveL), fabsf(liveR));
            if (absO > peakOut) peakOut = absO;

            outStereo[i * 2] = liveL;
            outStereo[i * 2 + 1] = liveR;

            // 7. Loud, Clean, Original-Tone WAV Recording
            if (isRec) {
                float rawPeak = std::max(fabsf(liveL), fabsf(liveR));
                float targetRecGain = (rawPeak > 0.015f) ? clampf(0.80f / rawPeak, 1.2f, 3.2f) : 2.2f;
                recLevelGain += (targetRecGain - recLevelGain) * (targetRecGain < recLevelGain ? 0.02f : 0.0005f);

                float recL = cleanLimiter(liveL * recLevelGain);
                float recR = cleanLimiter(liveR * recLevelGain);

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
            if (warmupCallbacks < 2) {
                warmupCallbacks++;
                std::memset(outBuf, 0, sizeof(float) * frames * 2);
                return oboe::DataCallbackResult::Continue;
            }
            auto res = inStream->read(scratchIn, frames, 0);
            int32_t got = res ? res.value() : 0;
            if (got < frames) {
                float s = (got > 0) ? scratchIn[got - 1] : lastSample;
                for (int i = got; i < frames; ++i) {
                    s *= 0.92f;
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
                 ->setInputPreset(oboe::InputPreset::VoicePerformance);

        if (inBuilder.openStream(inStream) != oboe::Result::OK || !inStream) {
            inStream.reset();
            stopAudio();
            return false;
        }

        warmupCallbacks = 0;
        lastSample = 0.f;
        recLevelGain = 2.2f;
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
        jboolean pingPong, jboolean hold, jboolean pakistaniMode,
        jint pakStyle, jboolean autoBeat, jboolean bypass) {
    gEngine.echoLevel.store(echoLevel);
    gEngine.feedback.store(feedback);
    gEngine.delayMs.store(delayMs);
    gEngine.reverbMix.store(reverbMix);
    gEngine.reverbDecay.store(reverbDecay);
    gEngine.reverbDamp.store(reverbDamp);
    gEngine.micGain.store(micGain);
    gEngine.gateThresh.store(gateThresh);
    gEngine.masterGain.store(masterGain);
    gEngine.pingPong.store(pingPong);
    gEngine.hold.store(hold);
    gEngine.pakistaniMode.store(pakistaniMode);
    gEngine.pakStyle.store(pakStyle);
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
        gEngine.recLevelGain = 2.2f;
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
