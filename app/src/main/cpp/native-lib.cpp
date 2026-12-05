#include <jni.h>
#include <cmath>
#include <vector>
#include <algorithm>
#include <atomic>

static constexpr float kPi = 3.14159265358979323846f;
static constexpr int kMaxDelaySamples = 48000 * 4; // Up to 4 seconds @ 48kHz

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

    void reset() { z1 = z2 = 0.f; }
};

struct CombFilter {
    std::vector<float> buf;
    int idx = 0;
    float lpState = 0.f;

    void init(int size) {
        buf.assign(size, 0.f);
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
        buf.assign(size, 0.f);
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
    float sampleRate = 48000.f;

    // Atomic parameters from UI
    std::atomic<float> echoLevel{0.55f};
    std::atomic<float> feedback{0.48f};
    std::atomic<float> delayMs{380.f};
    std::atomic<float> reverbMix{0.32f};
    std::atomic<float> reverbDecay{0.82f};
    std::atomic<float> reverbDamp{0.35f};
    std::atomic<float> eqLowDb{2.0f};
    std::atomic<float> eqPresDb{3.5f};
    std::atomic<float> deEssAmt{0.65f};
    std::atomic<float> gateThresh{0.0025f};
    std::atomic<float> masterGain{1.0f};
    std::atomic<bool> pingPong{true};
    std::atomic<bool> hold{false};
    std::atomic<bool> onlyEcho{false};
    std::atomic<bool> bypass{false};

    std::atomic<float> inMeter{0.f};
    std::atomic<float> outMeter{0.f};

    // Smoothed internal values
    float sEchoLevel = 0.55f;
    float sFeedback = 0.48f;
    float sDelaySamples = 48000.f * 0.38f;
    float sReverbMix = 0.32f;

    // Vocal Preamp Filters
    Biquad hpf, lowWarm, presence, deEsser, echoLpL, echoLpR;
    float compEnv = 0.f;
    float gateEnv = 0.f;

    // Delay buffers
    std::vector<float> delayBufL, delayBufR;
    int writeIdx = 0;

    // Stereo Hall Reverb
    CombFilter combL[4], combR[4];
    AllPassFilter apL[2], apR[2];

    void init(float fs) {
        sampleRate = fs > 8000.f ? fs : 48000.f;
        delayBufL.assign(kMaxDelaySamples, 0.f);
        delayBufR.assign(kMaxDelaySamples, 0.f);
        writeIdx = 0;

        hpf.setHighPass(sampleRate, 85.f, 0.707f);
        echoLpL.setLowPass(sampleRate, 3800.f, 0.707f);
        echoLpR.setLowPass(sampleRate, 3800.f, 0.707f);
        updateEqFilters();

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

    void updateEqFilters() {
        lowWarm.setPeaking(sampleRate, 240.f, 1.1f, eqLowDb.load());
        presence.setPeaking(sampleRate, 3200.f, 1.3f, eqPresDb.load());
        deEsser.setPeaking(sampleRate, 6800.f, 2.8f, -4.5f * deEssAmt.load());
    }

    void clearTails() {
        std::fill(delayBufL.begin(), delayBufL.end(), 0.f);
        std::fill(delayBufR.begin(), delayBufR.end(), 0.f);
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
        const float targetEcho = bypass.load() ? 0.f : echoLevel.load();
        const float targetFb = hold.load() ? 0.92f : std::min(0.86f, feedback.load());
        const float targetDelaySamp = std::clamp(delayMs.load() * 0.001f * sampleRate, 480.f, (float)(kMaxDelaySamples - 16));
        const float targetRevMix = bypass.load() ? 0.f : reverbMix.load();
        const float revFb = std::clamp(reverbDecay.load(), 0.45f, 0.91f);
        const float revDamp = std::clamp(reverbDamp.load(), 0.1f, 0.75f);
        const float gThresh = gateThresh.load();
        const float mGain = masterGain.load();
        const bool isPingPong = pingPong.load();
        const bool isOnlyEcho = onlyEcho.load() && !bypass.load();

        float peakIn = 0.f;
        float peakOut = 0.f;

        for (int i = 0; i < frames; ++i) {
            // Parameter smoothing (zero clicks/pops)
            sEchoLevel += (targetEcho - sEchoLevel) * 0.002f;
            sFeedback += (targetFb - sFeedback) * 0.002f;
            sDelaySamples += (targetDelaySamp - sDelaySamples) * 0.0008f;
            sReverbMix += (targetRevMix - sReverbMix) * 0.002f;

            float x = inMono[i];
            float absX = fabsf(x);
            if (absX > peakIn) peakIn = absX;

            // Smooth Input Noise Gate
            float gateTarget = (absX > gThresh) ? 1.f : 0.f;
            gateEnv += (gateTarget - gateEnv) * (gateTarget > gateEnv ? 0.01f : 0.0005f);
            x *= gateEnv;

            // Ultra Clear Vocal Preamp Chain
            float v = hpf.process(x);
            v = lowWarm.process(v);
            v = presence.process(v);
            v = deEsser.process(v);

            // Natural Soft-Knee Compressor
            float absV = fabsf(v);
            compEnv += (absV - compEnv) * (absV > compEnv ? 0.015f : 0.0015f);
            float compGain = 1.f;
            if (compEnv > 0.18f) {
                float over = compEnv / 0.18f;
                compGain = powf(over, -0.58f); // ~2.4:1 smooth ratio
            }
            float dry = v * compGain;

            // Signature Naat Stereo / Ping-Pong Echo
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

            // Studio Hall Stereo Reverb
            float revIn = (dry + (echoOutL + echoOutR) * 0.25f) * 0.35f;
            float rL = 0.f, rR = 0.f;
            for (int c = 0; c < 4; ++c) {
                rL += combL[c].process(revIn, revFb, revDamp);
                rR += combR[c].process(revIn, revFb, revDamp);
            }
            rL = apL[1].process(apL[0].process(rL * 0.25f));
            rR = apR[1].process(apR[0].process(rR * 0.25f));

            // Mix Dry + Echo + Reverb
            float dryMix = isOnlyEcho ? 0.f : dry;
            float outL = (dryMix + echoOutL + rL * sReverbMix) * mGain;
            float outR = (dryMix + echoOutR + rR * sReverbMix) * mGain;

            // Transparent Peak Limiter (Soft saturation + safety clamp)
            outL = tanhf(outL * 0.95f);
            outR = tanhf(outR * 0.95f);

            float absO = std::max(fabsf(outL), fabsf(outR));
            if (absO > peakOut) peakOut = absO;

            outStereo[i * 2] = outL;
            outStereo[i * 2 + 1] = outR;
        }

        inMeter.store(std::min(1.f, peakIn * 2.2f));
        outMeter.store(std::min(1.f, peakOut * 1.4f));
    }
};

static NaatVocalDspEngine gEngine;

extern "C" {

JNIEXPORT void JNICALL
Java_com_qadri_ddm_MainActivity_nativeInit(JNIEnv*, jobject, jfloat sampleRate) {
    gEngine.init(sampleRate);
}

JNIEXPORT void JNICALL
Java_com_qadri_ddm_MainActivity_nativeProcess(JNIEnv* env, jobject, jfloatArray inArr, jfloatArray outArr, jint frames) {
    jfloat* inPtr = env->GetFloatArrayElements(inArr, nullptr);
    jfloat* outPtr = env->GetFloatArrayElements(outArr, nullptr);
    if (inPtr && outPtr) {
        gEngine.processBlock(inPtr, outPtr, frames);
    }
    if (inPtr) env->ReleaseFloatArrayElements(inArr, inPtr, JNI_ABORT);
    if (outPtr) env->ReleaseFloatArrayElements(outArr, outPtr, 0);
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
    gEngine.updateEqFilters();
}

JNIEXPORT void JNICALL
Java_com_qadri_ddm_MainActivity_nativeClearTails(JNIEnv*, jobject) {
    gEngine.clearTails();
}

JNIEXPORT jfloat JNICALL
Java_com_qadri_ddm_MainActivity_nativeGetInMeter(JNIEnv*, jobject) {
    return gEngine.inMeter.load();
}

JNIEXPORT jfloat JNICALL
Java_com_qadri_ddm_MainActivity_nativeGetOutMeter(JNIEnv*, jobject) {
    return gEngine.outMeter.load();
}

}
