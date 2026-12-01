#include <jni.h>
#include <oboe/Oboe.h>
#include <cmath>
#include <vector>
#include <atomic>
#include <algorithm>
#include <memory>
#include <fstream>
#include <string>
#include <thread>
#include <chrono>
#include <cstdint>

struct Biquad {
    float b0 = 1.0f, b1 = 0.0f, b2 = 0.0f, a1 = 0.0f, a2 = 0.0f;
    float z1 = 0.0f, z2 = 0.0f;

    void reset() { z1 = 0.0f; z2 = 0.0f; }

    float process(float in) {
        float out = in * b0 + z1;
        z1 = in * b1 + z2 - a1 * out;
        z2 = in * b2 - a2 * out;
        return out;
    }

    void setLowShelf(float sr, float freq, float db) {
        float A = std::pow(10.0f, db / 40.0f);
        float w0 = 2.0f * 3.14159265f * freq / sr;
        float cosw = std::cos(w0), sinw = std::sin(w0);
        float alpha = sinw / 2.0f * std::sqrt(2.0f);
        float sqA = std::sqrt(A);
        float a0 = (A + 1.0f) + (A - 1.0f) * cosw + 2.0f * sqA * alpha;
        b0 = (A * ((A + 1.0f) - (A - 1.0f) * cosw + 2.0f * sqA * alpha)) / a0;
        b1 = (2.0f * A * ((A - 1.0f) - (A + 1.0f) * cosw)) / a0;
        b2 = (A * ((A + 1.0f) - (A - 1.0f) * cosw - 2.0f * sqA * alpha)) / a0;
        a1 = (-2.0f * ((A - 1.0f) + (A + 1.0f) * cosw)) / a0;
        a2 = ((A + 1.0f) + (A - 1.0f) * cosw - 2.0f * sqA * alpha) / a0;
    }

    void setPeaking(float sr, float freq, float db, float Q = 1.0f) {
        float A = std::pow(10.0f, db / 40.0f);
        float w0 = 2.0f * 3.14159265f * freq / sr;
        float cosw = std::cos(w0), sinw = std::sin(w0);
        float alpha = sinw / (2.0f * Q);
        float a0 = 1.0f + alpha / A;
        b0 = (1.0f + alpha * A) / a0;
        b1 = (-2.0f * cosw) / a0;
        b2 = (1.0f - alpha * A) / a0;
        a1 = (-2.0f * cosw) / a0;
        a2 = (1.0f - alpha / A) / a0;
    }

    void setHighShelf(float sr, float freq, float db) {
        float A = std::pow(10.0f, db / 40.0f);
        float w0 = 2.0f * 3.14159265f * freq / sr;
        float cosw = std::cos(w0), sinw = std::sin(w0);
        float alpha = sinw / 2.0f * std::sqrt(2.0f);
        float sqA = std::sqrt(A);
        float a0 = (A + 1.0f) - (A - 1.0f) * cosw + 2.0f * sqA * alpha;
        b0 = (A * ((A + 1.0f) + (A - 1.0f) * cosw + 2.0f * sqA * alpha)) / a0;
        b1 = (-2.0f * A * ((A - 1.0f) + (A + 1.0f) * cosw)) / a0;
        b2 = (A * ((A + 1.0f) + (A - 1.0f) * cosw - 2.0f * sqA * alpha)) / a0;
        a1 = (2.0f * ((A - 1.0f) - (A + 1.0f) * cosw)) / a0;
        a2 = ((A + 1.0f) - (A - 1.0f) * cosw - 2.0f * sqA * alpha) / a0;
    }
};

struct CombFilter {
    std::vector<float> buf;
    int idx = 0;
    float dampState = 0.0f;
    void init(int size) { buf.assign(std::max(1, size), 0.0f); idx = 0; dampState = 0.0f; }
    float process(float in, float fb, float damp) {
        float out = buf[idx];
        dampState = out * (1.0f - damp) + dampState * damp;
        buf[idx] = in + dampState * fb;
        if (++idx >= (int)buf.size()) idx = 0;
        return out;
    }
};

struct AllpassFilter {
    std::vector<float> buf;
    int idx = 0;
    void init(int size) { buf.assign(std::max(1, size), 0.0f); idx = 0; }
    float process(float in) {
        float bufOut = buf[idx];
        float out = -in + bufOut;
        buf[idx] = in + bufOut * 0.5f;
        if (++idx >= (int)buf.size()) idx = 0;
        return out;
    }
};

class DdmProEngine : public oboe::AudioStreamDataCallback {
public:
    bool start() {
        stop();

        oboe::AudioStreamBuilder outBuilder;
        outBuilder.setDirection(oboe::Direction::Output)
                  ->setPerformanceMode(oboe::PerformanceMode::LowLatency)
                  ->setSharingMode(oboe::SharingMode::Shared)
                  ->setFormat(oboe::AudioFormat::Float)
                  ->setChannelCount(oboe::ChannelCount::Stereo)
                  ->setUsage(oboe::Usage::Media)
                  ->setContentType(oboe::ContentType::Music)
                  ->setDataCallback(this);

        if (outBuilder.openStream(mOutputStream) != oboe::Result::OK) return false;

        mSampleRate = mOutputStream->getSampleRate();
        if (mSampleRate <= 0) mSampleRate = 48000;

        int maxDelaySamples = mSampleRate * 4;
        mDelayL.assign(maxDelaySamples, 0.0f);
        mDelayR.assign(maxDelaySamples, 0.0f);
        mInputBuf.assign(8192, 0.0f);
        mWriteIdx = 0;
        mHpPrevIn = 0.0f; mHpPrevOut = 0.0f;
        mLpL = 0.0f; mLpR = 0.0f;
        mGateEnv = 0.0f; mLfoPhase = 0.0f;

        float scale = (float)mSampleRate / 44100.0f;
        int combSizes[4] = { (int)(1116 * scale), (int)(1188 * scale), (int)(1277 * scale), (int)(1356 * scale) };
        int apSizes[2] = { (int)(556 * scale), (int)(441 * scale) };
        for (int i = 0; i < 4; ++i) mCombs[i].init(combSizes[i]);
        for (int i = 0; i < 2; ++i) mAllpasses[i].init(apSizes[i]);

        mEqLow.reset(); mEqMid.reset(); mEqHigh.reset();
        updateEqFilters();

        oboe::AudioStreamBuilder inBuilder;
        inBuilder.setDirection(oboe::Direction::Input)
                 ->setPerformanceMode(oboe::PerformanceMode::LowLatency)
                 ->setSharingMode(oboe::SharingMode::Shared)
                 ->setFormat(oboe::AudioFormat::Float)
                 ->setChannelCount(oboe::ChannelCount::Mono)
                 ->setSampleRate(mSampleRate)
                 ->setSampleRateConversionQuality(oboe::SampleRateConversionQuality::Medium)
                 ->setInputPreset(oboe::InputPreset::Generic);

        if (inBuilder.openStream(mInputStream) != oboe::Result::OK) {
            mOutputStream->close();
            mOutputStream.reset();
            return false;
        }

        mDrainCount = 0;
        if (mInputStream->requestStart() != oboe::Result::OK ||
            mOutputStream->requestStart() != oboe::Result::OK) {
            stop();
            return false;
        }
        return true;
    }

    void stop() {
        stopRecording();
        if (mOutputStream) {
            mOutputStream->stop();
            mOutputStream->close();
            mOutputStream.reset();
        }
        if (mInputStream) {
            mInputStream->stop();
            mInputStream->close();
            mInputStream.reset();
        }
    }

    // Modes: 0=50ms, 1=200ms, 2=800ms, 3=3200ms, 4=ANALOG, 5=TAPE, 6=MOD, 7=WARM(Multi-Tap)
    void setDelayParams(float delayMs, float feedback, float mix, int mode, bool pingPong, bool hold, bool bypass) {
        mDelayMs.store(std::clamp(delayMs, 10.0f, 3200.0f));
        mFeedback.store(std::clamp(feedback, 0.0f, 0.90f));
        mMix.store(std::clamp(mix, 0.0f, 1.0f));
        mDelayMode.store(std::clamp(mode, 0, 7));
        mPingPong.store(pingPong);
        mHold.store(hold);
        mBypass.store(bypass);
    }

    void setReverbParams(int type, float size, float mix) {
        mRevType.store(type);
        mRevSize.store(std::clamp(size, 0.1f, 0.95f));
        mRevMix.store(std::clamp(mix, 0.0f, 0.85f));
    }

    void setEqParams(float lowDb, float midDb, float highDb) {
        mLowDb.store(std::clamp(lowDb, -12.0f, 12.0f));
        mMidDb.store(std::clamp(midDb, -12.0f, 12.0f));
        mHighDb.store(std::clamp(highDb, -12.0f, 12.0f));
        mEqDirty.store(true);
    }

    void setIoParams(float inGain, float outGain, float noiseGate, bool wetOnly) {
        mInGain.store(std::clamp(inGain, 0.1f, 3.0f));
        mOutGain.store(std::clamp(outGain, 0.1f, 3.0f));
        mNoiseGate.store(std::clamp(noiseGate, 0.0f, 0.15f));
        mWetOnly.store(wetOnly);
    }

    float getInPeak() { return mInPeak.exchange(0.0f); }
    float getOutPeak() { return mOutPeak.exchange(0.0f); }

    bool startRecording(const std::string &path) {
        stopRecording();
        mRecRing.assign(131072, 0);
        mRecWrite.store(0);
        mRecRead.store(0);
        mRecPath = path;
        mIsRecording.store(true);
        mRecThread = std::thread([this]() { recordWriterLoop(); });
        return true;
    }

    void stopRecording() {
        if (mIsRecording.exchange(false)) {
            if (mRecThread.joinable()) mRecThread.join();
        }
    }

    oboe::DataCallbackResult onAudioReady(oboe::AudioStream *, void *audioData, int32_t numFrames) override {
        auto *out = static_cast<float *>(audioData);
        int32_t bufSize = (int32_t)mDelayL.size();
        if (!mInputStream || bufSize <= 0) {
            std::fill(out, out + numFrames * 2, 0.0f);
            return oboe::DataCallbackResult::Continue;
        }

        if (mEqDirty.exchange(false)) updateEqFilters();

        int32_t framesToRead = std::min(numFrames, (int32_t)mInputBuf.size());
        if (mDrainCount < 3) {
            mInputStream->read(mInputBuf.data(), framesToRead, 0);
            std::fill(out, out + numFrames * 2, 0.0f);
            mDrainCount++;
            return oboe::DataCallbackResult::Continue;
        }

        auto res = mInputStream->read(mInputBuf.data(), framesToRead, 0);
        int32_t framesRead = (res == oboe::Result::OK) ? res.value() : 0;

        float inGain = mInGain.load();
        float outGain = mOutGain.load();
        float gateThresh = mNoiseGate.load();
        bool wetOnly = mWetOnly.load();
        bool bypass = mBypass.load();
        bool pingPong = mPingPong.load();
        bool hold = mHold.load();
        int dMode = mDelayMode.load();
        float delayMs = mDelayMs.load();
        float fb = mFeedback.load();
        float dMix = mMix.load();
        int revType = mRevType.load();
        float revSize = mRevSize.load();
        float revMix = mRevMix.load();

        float revFb = 0.5f + revSize * 0.42f;
        float revDamp = 0.35f;
        if (revType == 1) { revFb *= 0.78f; revDamp = 0.45f; }
        else if (revType == 2) { revFb *= 0.92f; revDamp = 0.30f; }
        else if (revType == 3) { revFb *= 0.88f; revDamp = 0.12f; }
        else if (revType == 4) { revFb = std::min(0.96f, revFb * 1.05f); revDamp = 0.25f; }

        // Mode-specific tone & character
        float lpCoeff = 0.72f;   // Digital clean (50/200/800/3200ms)
        float satDrive = 1.0f;
        float modRate = 0.0f;
        float modDepthMs = 0.0f;
        bool multiTap = false;

        if (dMode == 4) { // ANALOG (BOSS DM-2 / DD-8 warm BBD)
            lpCoeff = 0.26f; satDrive = 1.25f;
        } else if (dMode == 5) { // TAPE (Vintage Space Echo flutter + warmth)
            lpCoeff = 0.38f; satDrive = 1.35f; modRate = 2.8f; modDepthMs = 1.4f;
        } else if (dMode == 6) { // MODULATE (Lush chorus vocal echo)
            lpCoeff = 0.62f; modRate = 1.3f; modDepthMs = 3.0f;
        } else if (dMode == 7) { // WARM (Stage Dual-Tap Mehfil fullness)
            lpCoeff = 0.45f; satDrive = 1.15f; multiTap = true;
        }

        float baseDelaySamples = (delayMs * 0.001f) * (float)mSampleRate;
        float localInPeak = 0.0f;
        float localOutPeak = 0.0f;
        bool rec = mIsRecording.load();
        size_t ringMask = mRecRing.size() - 1;

        for (int32_t i = 0; i < numFrames; ++i) {
            float raw = (i < framesRead) ? mInputBuf[i] * inGain : 0.0f;

            float hp = 0.988f * (mHpPrevOut + raw - mHpPrevIn);
            mHpPrevIn = raw; mHpPrevOut = hp;

            float absIn = std::fabs(hp);
            if (absIn > localInPeak) localInPeak = absIn;
            if (gateThresh > 0.0005f) {
                float target = (absIn > gateThresh) ? 1.0f : 0.0f;
                float coeff = (target > mGateEnv) ? 0.15f : 0.002f;
                mGateEnv += coeff * (target - mGateEnv);
                hp *= mGateEnv;
            }

            float eqd = mEqHigh.process(mEqMid.process(mEqLow.process(hp)));
            float outL = eqd, outR = eqd;

            if (!bypass) {
                float modOffset = 0.0f;
                if (modRate > 0.0f) {
                    mLfoPhase += 2.0f * 3.14159265f * modRate / (float)mSampleRate;
                    if (mLfoPhase > 6.2831853f) mLfoPhase -= 6.2831853f;
                    modOffset = std::sin(mLfoPhase) * (modDepthMs * 0.001f * (float)mSampleRate);
                }

                float readPos = (float)mWriteIdx - std::max(10.0f, baseDelaySamples + modOffset);
                while (readPos < 0.0f) readPos += (float)bufSize;
                int32_t idx0 = (int32_t)readPos % bufSize;
                int32_t idx1 = (idx0 + 1) % bufSize;
                float frac = readPos - std::floor(readPos);

                float delL = mDelayL[idx0] * (1.0f - frac) + mDelayL[idx1] * frac;
                float delR = mDelayR[idx0] * (1.0f - frac) + mDelayR[idx1] * frac;

                if (multiTap) {
                    float tap2Pos = (float)mWriteIdx - std::max(10.0f, baseDelaySamples * 0.5f);
                    while (tap2Pos < 0.0f) tap2Pos += (float)bufSize;
                    int32_t t0 = (int32_t)tap2Pos % bufSize;
                    delL = delL * 0.78f + mDelayR[t0] * 0.35f;
                    delR = delR * 0.78f + mDelayL[t0] * 0.35f;
                }

                mLpL += lpCoeff * (delL - mLpL);
                mLpR += lpCoeff * (delR - mLpR);

                if (hold) {
                    mDelayL[mWriteIdx] = delL;
                    mDelayR[mWriteIdx] = delR;
                } else if (pingPong) {
                    mDelayL[mWriteIdx] = std::tanh((eqd + mLpR * fb) * satDrive);
                    mDelayR[mWriteIdx] = std::tanh((mLpL * fb) * satDrive);
                } else {
                    float fbSig = std::tanh((eqd + mLpL * fb) * satDrive);
                    mDelayL[mWriteIdx] = fbSig;
                    mDelayR[mWriteIdx] = fbSig;
                }
                mWriteIdx = (mWriteIdx + 1) % bufSize;

                float wetL = mLpL * dMix;
                float wetR = mLpR * dMix;

                float revOut = 0.0f;
                if (revType > 0 && revMix > 0.01f) {
                    float revIn = eqd + (wetL + wetR) * 0.25f;
                    float cSum = 0.0f;
                    for (int c = 0; c < 4; ++c) cSum += mCombs[c].process(revIn, revFb, revDamp);
                    revOut = mAllpasses[1].process(mAllpasses[0].process(cSum * 0.25f)) * revMix;
                }

                if (wetOnly) {
                    outL = wetL + revOut;
                    outR = wetR + revOut;
                } else {
                    outL = eqd + wetL + revOut;
                    outR = eqd + wetR + revOut;
                }
            }

            outL = std::tanh(outL * outGain) * 0.94f;
            outR = std::tanh(outR * outGain) * 0.94f;

            out[i * 2] = outL;
            out[i * 2 + 1] = outR;

            float absOut = std::max(std::fabs(outL), std::fabs(outR));
            if (absOut > localOutPeak) localOutPeak = absOut;

            if (rec && ringMask > 0) {
                size_t w = mRecWrite.load(std::memory_order_relaxed);
                mRecRing[w & ringMask] = (int16_t)(std::clamp(outL, -1.0f, 1.0f) * 32767.0f);
                mRecRing[(w + 1) & ringMask] = (int16_t)(std::clamp(outR, -1.0f, 1.0f) * 32767.0f);
                mRecWrite.store(w + 2, std::memory_order_release);
            }
        }

        float prevIn = mInPeak.load();
        if (localInPeak > prevIn) mInPeak.store(localInPeak);
        float prevOut = mOutPeak.load();
        if (localOutPeak > prevOut) mOutPeak.store(localOutPeak);

        return oboe::DataCallbackResult::Continue;
    }

private:
    void updateEqFilters() {
        mEqLow.setLowShelf((float)mSampleRate, 130.0f, mLowDb.load());
        mEqMid.setPeaking((float)mSampleRate, 1100.0f, mMidDb.load(), 1.0f);
        mEqHigh.setHighShelf((float)mSampleRate, 4800.0f, mHighDb.load());
    }

    void recordWriterLoop() {
        std::ofstream file(mRecPath, std::ios::binary);
        if (!file.is_open()) return;
        uint8_t header[44] = {0};
        file.write(reinterpret_cast<char *>(header), 44);

        uint32_t dataBytes = 0;
        size_t ringMask = mRecRing.size() - 1;
        std::vector<int16_t> chunk;
        chunk.reserve(4096);

        while (mIsRecording.load() || mRecRead.load() < mRecWrite.load()) {
            size_t r = mRecRead.load(std::memory_order_relaxed);
            size_t w = mRecWrite.load(std::memory_order_acquire);
            if (w > r) {
                size_t avail = std::min(w - r, (size_t)4096);
                chunk.clear();
                for (size_t k = 0; k < avail; ++k) chunk.push_back(mRecRing[(r + k) & ringMask]);
                mRecRead.store(r + avail, std::memory_order_release);
                file.write(reinterpret_cast<char *>(chunk.data()), avail * sizeof(int16_t));
                dataBytes += (uint32_t)(avail * sizeof(int16_t));
            } else {
                std::this_thread::sleep_for(std::chrono::milliseconds(10));
            }
        }

        uint32_t sr = (uint32_t)mSampleRate;
        uint16_t ch = 2, bps = 16;
        uint32_t byteRate = sr * ch * (bps / 8);
        uint16_t blockAlign = ch * (bps / 8);
        uint32_t riffSize = 36 + dataBytes;

        file.seekp(0, std::ios::beg);
        file.write("RIFF", 4);
        file.write(reinterpret_cast<char *>(&riffSize), 4);
        file.write("WAVEfmt ", 8);
        uint32_t fmtSize = 16; uint16_t audioFmt = 1;
        file.write(reinterpret_cast<char *>(&fmtSize), 4);
        file.write(reinterpret_cast<char *>(&audioFmt), 2);
        file.write(reinterpret_cast<char *>(&ch), 2);
        file.write(reinterpret_cast<char *>(&sr), 4);
        file.write(reinterpret_cast<char *>(&byteRate), 4);
        file.write(reinterpret_cast<char *>(&blockAlign), 2);
        file.write(reinterpret_cast<char *>(&bps), 2);
        file.write("data", 4);
        file.write(reinterpret_cast<char *>(&dataBytes), 4);
        file.close();
    }

    std::shared_ptr<oboe::AudioStream> mInputStream;
    std::shared_ptr<oboe::AudioStream> mOutputStream;
    std::vector<float> mDelayL, mDelayR, mInputBuf;
    CombFilter mCombs[4];
    AllpassFilter mAllpasses[2];
    Biquad mEqLow, mEqMid, mEqHigh;

    int32_t mSampleRate = 48000, mWriteIdx = 0, mDrainCount = 0;
    float mHpPrevIn = 0.0f, mHpPrevOut = 0.0f, mLpL = 0.0f, mLpR = 0.0f, mGateEnv = 0.0f, mLfoPhase = 0.0f;

    std::atomic<float> mDelayMs{380.0f}, mFeedback{0.48f}, mMix{0.55f};
    std::atomic<int> mDelayMode{2}, mRevType{2};
    std::atomic<bool> mPingPong{true}, mHold{false}, mBypass{false}, mWetOnly{false}, mEqDirty{false};
    std::atomic<float> mRevSize{0.55f}, mRevMix{0.25f};
    std::atomic<float> mLowDb{0.0f}, mMidDb{1.5f}, mHighDb{2.0f};
    std::atomic<float> mInGain{1.2f}, mOutGain{1.4f}, mNoiseGate{0.012f};
    std::atomic<float> mInPeak{0.0f}, mOutPeak{0.0f};

    std::vector<int16_t> mRecRing;
    std::atomic<size_t> mRecWrite{0}, mRecRead{0};
    std::atomic<bool> mIsRecording{false};
    std::string mRecPath;
    std::thread mRecThread;
};

static DdmProEngine gEngine;

extern "C" {

JNIEXPORT jboolean JNICALL Java_com_qadri_ddm_MainActivity_startEngine(JNIEnv *, jobject) {
    return gEngine.start() ? JNI_TRUE : JNI_FALSE;
}
JNIEXPORT void JNICALL Java_com_qadri_ddm_MainActivity_stopEngine(JNIEnv *, jobject) {
    gEngine.stop();
}
JNIEXPORT void JNICALL Java_com_qadri_ddm_MainActivity_setDelayParams(
        JNIEnv *, jobject, jfloat delayMs, jfloat feedback, jfloat mix, jint mode,
        jboolean pingPong, jboolean hold, jboolean bypass) {
    gEngine.setDelayParams(delayMs, feedback, mix, mode, pingPong == JNI_TRUE, hold == JNI_TRUE, bypass == JNI_TRUE);
}
JNIEXPORT void JNICALL Java_com_qadri_ddm_MainActivity_setReverbParams(
        JNIEnv *, jobject, jint type, jfloat size, jfloat mix) {
    gEngine.setReverbParams(type, size, mix);
}
JNIEXPORT void JNICALL Java_com_qadri_ddm_MainActivity_setEqParams(
        JNIEnv *, jobject, jfloat lowDb, jfloat midDb, jfloat highDb) {
    gEngine.setEqParams(lowDb, midDb, highDb);
}
JNIEXPORT void JNICALL Java_com_qadri_ddm_MainActivity_setIoParams(
        JNIEnv *, jobject, jfloat inGain, jfloat outGain, jfloat noiseGate, jboolean 
