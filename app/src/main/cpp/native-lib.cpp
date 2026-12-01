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
                  ->setSharingMode(oboe::SharingMode::Shared)
                  ->setFormat(oboe::AudioFormat::Float)
                  ->setChannelCount(oboe::ChannelCount::Mono)
                  ->setDataCallback(this);

        if (outBuilder.openStream(mOutputStream) != oboe::Result::OK) {
            return false;
        }

        mSampleRate = mOutputStream->getSampleRate();
        if (mSampleRate <= 0) mSampleRate = 48000;

        mDelayBuffer.assign(mSampleRate * 2, 0.0f);
        mInputBuf.assign(8192, 0.0f);
        mWriteIndex = 0;
        mHpPrevIn = 0.0f;
        mHpPrevOut = 0.0f;
        mLpState = 0.0f;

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
        int32_t bufSize = static_cast<int32_t>(mDelayBuffer.size());
        if (!mInputStream || bufSize <= 0) {
            std::fill(out, out + numFrames, 0.0f);
            return oboe::DataCallbackResult::Continue;
        }

        int32_t framesToRead = std::min(numFrames, static_cast<int32_t>(mInputBuf.size()));

        if (mDrainCount < 3) {
            mInputStream->read(mInputBuf.data(), framesToRead, 0);
            std::fill(out, out + numFrames, 0.0f);
            mDrainCount++;
            return oboe::DataCallbackResult::Continue;
        }

        auto result = mInputStream->read(mInputBuf.data(), framesToRead, 0);
        int32_t framesRead = (result == oboe::Result::OK) ? result.value() : 0;

        float delaySamples = (mDelayMs.load() * 0.001f) * static_cast<float>(mSampleRate);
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

            float readPos = static_cast<float>(mWriteIndex) - delaySamples;
            while (readPos < 0.0f) readPos += static_cast<float>(bufSize);
            int32_t idx0 = static_cast<int32_t>(readPos) % bufSize;
            int32_t idx1 = (idx0 + 1) % bufSize;
            float frac = readPos - std::floor(readPos);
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
