#include <jni.h>
#include <oboe/Oboe.h>
#include <cmath>
#include <vector>
#include <atomic>
#include <algorithm>
#include <memory>

class DdmAudioEngine : public oboe::AudioStreamDataCallback {
public:
    bool start() {
        stop();

        oboe::AudioStreamBuilder outBuilder;
        outBuilder.setDirection(oboe::Direction::Output)
                  ->setPerformanceMode(oboe::PerformanceMode::LowLatency)
                  ->setSharingMode(oboe::SharingMode::Exclusive)
                  ->setFormat(oboe::AudioFormat::Float)
                  ->setChannelCount(oboe::ChannelCount::Mono)
                  ->setDataCallback(this);

        if (outBuilder.openStream(mOutputStream) != oboe::Result::OK) {
            return false;
        }

        mSampleRate = mOutputStream->getSampleRate();
        mDelayBuffer.assign(mSampleRate * 2, 0.0f);
        mWriteIndex = 0;
        mHpPrevIn = 0.0f;
        mHpPrevOut = 0.0f;
        mLpState = 0.0f;
        mInputBuf.assign(2048, 0.0f);

        oboe::AudioStreamBuilder inBuilder;
        inBuilder.setDirection(oboe::Direction::Input)
                 ->setPerformanceMode(oboe::PerformanceMode::LowLatency)
                 ->setSharingMode(oboe::SharingMode::Exclusive)
                 ->setFormat(oboe::AudioFormat::Float)
                 ->setChannelCount(oboe::ChannelCount::Mono)
                 ->setSampleRate(mSampleRate)
                 ->setInputPreset(oboe::InputPreset::VoicePerformance);

        if (inBuilder.openStream(mInputStream) != oboe::Result::OK) {
            mOutputStream->close();
            return false;
        }

        mDrainCount = 0;
        mInputStream->requestStart();
        mOutputStream->requestStart();
        return true;
    }

    void stop() {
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

    void setParams(float delayMs, float feedback, float mix, float masterGain, bool wetOnly) {
        mDelayMs.store(std::clamp(delayMs, 30.0f, 1500.0f));
        mFeedback.store(std::clamp(feedback, 0.0f, 0.88f));
        mMix.store(std::clamp(mix, 0.0f, 1.0f));
        mMasterGain.store(std::clamp(masterGain, 0.2f, 3.0f));
        mWetOnly.store(wetOnly);
    }

    oboe::DataCallbackResult onAudioReady(
            oboe::AudioStream *outStream,
            void *audioData,
            int32_t numFrames) override {

        auto *out = static_cast<float *>(audioData);
        if (!mInputStream) {
            std::fill(out, out + numFrames, 0.0f);
            return oboe::DataCallbackResult::Continue;
        }

        if ((int32_t)mInputBuf.size() < numFrames) {
            mInputBuf.resize(numFrames, 0.0f);
        }

        if (mDrainCount < 3) {
            mInputStream->read(mInputBuf.data(), numFrames, 0);
            std::fill(out, out + numFrames, 0.0f);
            mDrainCount++;
            return oboe::DataCallbackResult::Continue;
        }

        auto result = mInputStream->read(mInputBuf.data(), numFrames, 0);
        int32_t framesRead = (result == oboe::Result::OK) ? result.value() : 0;

        float delaySamples = (mDelayMs.load() * 0.001f) * (float)mSampleRate;
        int32_t bufSize = (int32_t)mDelayBuffer.size();
        float fb = mFeedback.load();
        float mix = mMix.load();
        float gain = mMasterGain.load();
        bool wetOnly = mWetOnly.load();

        for (int32_t i = 0; i < numFrames; ++i) {
            float dry = (i < framesRead) ? mInputBuf[i] : 0.0f;

            float hp = 0.988f * (mHpPrevOut + dry - mHpPrevIn);
            mHpPrevIn = dry;
            mHpPrevOut = hp;
            dry = hp;

            float readPos = (float)mWriteIndex - delaySamples;
            if (readPos < 0.0f) readPos += (float)bufSize;
            int32_t idx0 = (int32_t)readPos;
            int32_t idx1 = (idx0 + 1) % bufSize;
            float frac = readPos - (float)idx0;
            float delayed = mDelayBuffer[idx0] * (1.0f - frac) + mDelayBuffer[idx1] * frac;

            mLpState = mLpState + 0.55f * (delayed - mLpState);
            float wet = mLpState;

            mDelayBuffer[mWriteIndex] = std::tanh(dry + wet * fb);
            mWriteIndex = (mWriteIndex + 1) % bufSize;

            float combined = wetOnly ? (wet * mix) : (dry + wet * mix);
            out[i] = std::tanh(combined * gain) * 0.92f;
        }

        return oboe::DataCallbackResult::Continue;
    }

private:
    std::shared_ptr<oboe::AudioStream> mInputStream;
    std::shared_ptr<oboe::AudioStream> mOutputStream;
    std::vector<float> mDelayBuffer;
    std::vector<float> mInputBuf;
    int32_t mSampleRate = 48000;
    int32_t mWriteIndex = 0;
    int32_t mDrainCount = 0;
    float mHpPrevIn = 0.0f;
    float mHpPrevOut = 0.0f;
    float mLpState = 0.0f;

    std::atomic<float> mDelayMs{380.0f};
    std::atomic<float> mFeedback{0.45f};
    std::atomic<float> mMix{0.55f};
    std::atomic<float> mMasterGain{1.4f};
    std::atomic<bool> mWetOnly{false};
};

static DdmAudioEngine gEngine;

extern "C" {

JNIEXPORT jboolean JNICALL
Java_com_qadri_ddm_MainActivity_startEngine(JNIEnv *, jobject) {
    return gEngine.start() ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL
Java_com_qadri_ddm_MainActivity_stopEngine(JNIEnv *, jobject) {
    gEngine.stop();
}

JNIEXPORT void JNICALL
Java_com_qadri_ddm_MainActivity_setParams(
        JNIEnv *, jobject,
        jfloat delayMs, jfloat feedback, jfloat mix, jfloat masterGain, jboolean wetOnly) {
    gEngine.setParams(delayMs, feedback, mix, masterGain, wetOnly == JNI_TRUE);
}

}
