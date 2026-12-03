#include <jni.h>
#include <oboe/Oboe.h>
#include <cmath>
#include <cstdint>
#include <vector>
#include <atomic>
#include <algorithm>
#include <memory>
#include <fstream>
#include <string>
#include <thread>
#include <mutex>
#include <condition_variable>
#include <chrono>

namespace {

constexpr int32_t kSampleRate = 48000;
constexpr int32_t kChannelCount = 2;
constexpr float kPi = 3.14159265358979323846f;
constexpr size_t kRecordRingSamples = 48000 * 2 * 8;
constexpr size_t kOutRingFrames = 8192;

struct BiquadFilter {
    float b0 = 1.0f, b1 = 0.0f, b2 = 0.0f;
    float a1 = 0.0f, a2 = 0.0f;
    float z1 = 0.0f, z2 = 0.0f;

    void reset() {
        z1 = z2 = 0.0f;
    }

    void setHighPass(float sampleRate, float freq, float q) {
        float omega = 2.0f * kPi * freq / sampleRate;
        float sn = std::sin(omega);
        float cs = std::cos(omega);
        float alpha = sn / (2.0f * q);

        float a0 = 1.0f + alpha;
        b0 = ((1.0f + cs) * 0.5f) / a0;
        b1 = -(1.0f + cs) / a0;
        b2 = ((1.0f + cs) * 0.5f) / a0;
        a1 = (-2.0f * cs) / a0;
        a2 = (1.0f - alpha) / a0;
    }

    void setLowPass(float sampleRate, float freq, float q) {
        float omega = 2.0f * kPi * freq / sampleRate;
        float sn = std::sin(omega);
        float cs = std::cos(omega);
        float alpha = sn / (2.0f * q);

        float a0 = 1.0f + alpha;
        b0 = ((1.0f - cs) * 0.5f) / a0;
        b1 = (1.0f - cs) / a0;
        b2 = ((1.0f - cs) * 0.5f) / a0;
        a1 = (-2.0f * cs) / a0;
        a2 = (1.0f - alpha) / a0;
    }

    void setBandPass(float sampleRate, float freq, float q) {
        float omega = 2.0f * kPi * freq / sampleRate;
        float sn = std::sin(omega);
        float cs = std::cos(omega);
        float alpha = sn / (2.0f * q);

        float a0 = 1.0f + alpha;
        b0 = alpha / a0;
        b1 = 0.0f;
        b2 = -alpha / a0;
        a1 = (-2.0f * cs) / a0;
        a2 = (1.0f - alpha) / a0;
    }

    void setPeakingEQ(float sampleRate, float freq, float q, float gainDb) {
        float A = std::pow(10.0f, gainDb / 40.0f);
        float omega = 2.0f * kPi * freq / sampleRate;
        float sn = std::sin(omega);
        float cs = std::cos(omega);
        float alpha = sn / (2.0f * q);

        float invA = 1.0f / A;
        float a0 = 1.0f + alpha * invA;
        b0 = (1.0f + alpha * A) / a0;
        b1 = (-2.0f * cs) / a0;
        b2 = (1.0f - alpha * A) / a0;
        a1 = (-2.0f * cs) / a0;
        a2 = (1.0f - alpha * invA) / a0;
    }

    void setLowShelf(float sampleRate, float freq, float gainDb) {
        float A = std::pow(10.0f, gainDb / 40.0f);
        float omega = 2.0f * kPi * freq / sampleRate;
        float sn = std::sin(omega);
        float cs = std::cos(omega);
        float beta = std::sqrt(A) / 0.707f;

        float a0 = (A + 1.0f) + (A - 1.0f) * cs + beta * sn;
        b0 = (A * ((A + 1.0f) - (A - 1.0f) * cs + beta * sn)) / a0;
        b1 = (2.0f * A * ((A - 1.0f) - (A + 1.0f) * cs)) / a0;
        b2 = (A * ((A + 1.0f) - (A - 1.0f) * cs - beta * sn)) / a0;
        a1 = (-2.0f * ((A - 1.0f) + (A + 1.0f) * cs)) / a0;
        a2 = ((A + 1.0f) + (A - 1.0f) * cs - beta * sn) / a0;
    }

    void setHighShelf(float sampleRate, float freq, float gainDb) {
        float A = std::pow(10.0f, gainDb / 40.0f);
        float omega = 2.0f * kPi * freq / sampleRate;
        float sn = std::sin(omega);
        float cs = std::cos(omega);
        float beta = std::sqrt(A) / 0.707f;

        float a0 = (A + 1.0f) - (A - 1.0f) * cs + beta * sn;
        b0 = (A * ((A + 1.0f) + (A - 1.0f) * cs + beta * sn)) / a0;
        b1 = (-2.0f * A * ((A - 1.0f) + (A + 1.0f) * cs)) / a0;
        b2 = (A * ((A + 1.0f) + (A - 1.0f) * cs - beta * sn)) / a0;
        a1 = (2.0f * ((A - 1.0f) - (A + 1.0f) * cs)) / a0;
        a2 = ((A + 1.0f) - (A - 1.0f) * cs - beta * sn) / a0;
    }

    inline float process(float x) {
        float out = b0 * x + z1;
        z1 = b1 * x - a1 * out + z2;
        z2 = b2 * x - a2 * out;
        return out;
    }
};

struct CombFilter {
    std::vector<float> buf;
    size_t idx = 0;
    float feedback = 0.72f;
    float damp = 0.35f;
    float filterStore = 0.0f;

    void init(size_t size) {
        buf.assign(std::max<size_t>(size, 16), 0.0f);
        idx = 0;
        filterStore = 0.0f;
    }

    inline float process(float input) {
        float output = buf[idx];
        filterStore = output * (1.0f - damp) + filterStore * damp;
        buf[idx] = input + filterStore * feedback;
        idx++;
        if (idx >= buf.size()) idx = 0;
        return output;
    }
};

struct AllpassFilter {
    std::vector<float> buf;
    size_t idx = 0;
    float feedback = 0.5f;

    void init(size_t size) {
        buf.assign(std::max<size_t>(size, 8), 0.0f);
        idx = 0;
    }

    inline float process(float input) {
        float delayed = buf[idx];
        float output = -input + delayed;
        buf[idx] = input + delayed * feedback;
        idx++;
        if (idx >= buf.size()) idx = 0;
        return output;
    }
};

class ProReverb {
public:
    void init(int sampleRate) {
        sr = sampleRate;
        const int combLens[6] = {997, 1123, 1277, 1061, 1201, 1381};
        const int apLens[3] = {197, 389, 293};
        float scale = static_cast<float>(sr) / 44100.0f;

        for (int i = 0; i < 6; ++i) {
            combsL[i].init(static_cast<size_t>(combLens[i] * scale));
            combsR[i].init(static_cast<size_t>((combLens[i] + 19) * scale));
        }
        for (int i = 0; i < 3; ++i) {
            allpassL[i].init(static_cast<size_t>(apLens[i] * scale));
            allpassR[i].init(static_cast<size_t>((apLens[i] + 19) * scale));
        }
        updateParams(2, 0.55f, 0.20f);
    }

    void updateParams(int type, float size, float mix) {
        revType = type;
        size = std::clamp(size, 0.05f, 0.98f);
        mix = std::clamp(mix, 0.0f, 0.90f);
        revMix = mix;

        float fbBase = 0.64f + size * 0.24f;
        float dampBase = 0.40f - size * 0.14f;
        float apFb = 0.50f;

        switch (type) {
            case 1:
                fbBase = 0.54f + size * 0.18f;
                dampBase = 0.48f;
                apFb = 0.45f;
                break;
            case 2:
                fbBase = 0.68f + size * 0.18f;
                dampBase = 0.34f;
                apFb = 0.54f;
                break;
            case 3:
                fbBase = 0.66f + size * 0.18f;
                dampBase = 0.26f;
                apFb = 0.58f;
                break;
            case 4:
                fbBase = 0.75f + size * 0.14f;
                dampBase = 0.22f;
                apFb = 0.60f;
                break;
            default:
                revMix = 0.0f;
                return;
        }

        for (int i = 0; i < 6; ++i) {
            combsL[i].feedback = std::clamp(fbBase, 0.1f, 0.94f);
            combsR[i].feedback = std::clamp(fbBase, 0.1f, 0.94f);
            combsL[i].damp = std::clamp(dampBase, 0.12f, 0.85f);
            combsR[i].damp = std::clamp(dampBase, 0.12f, 0.85f);
        }
        for (int i = 0; i < 3; ++i) {
            allpassL[i].feedback = apFb;
            allpassR[i].feedback = apFb;
        }
    }

    inline void processStereo(float inL, float inR, float &outL, float &outR) {
        if (revType == 0 || revMix <= 0.0001f) {
            outL = inL;
            outR = inR;
            return;
        }

        float monoIn = (inL + inR) * 0.5f * 0.022f;
        float sumL = 0.0f;
        float sumR = 0.0f;

        for (int i = 0; i < 6; ++i) {
            sumL += combsL[i].process(monoIn);
            sumR += combsR[i].process(monoIn);
        }
        for (int i = 0; i < 3; ++i) {
            sumL = allpassL[i].process(sumL);
            sumR = allpassR[i].process(sumR);
        }

        float wetL = sumL * 0.44f;
        float wetR = sumR * 0.44f;

        outL = inL * (1.0f - revMix * 0.12f) + wetL * revMix * 1.75f;
        outR = inR * (1.0f - revMix * 0.12f) + wetR * revMix * 1.75f;
    }

private:
    int sr = kSampleRate;
    int revType = 2;
    float revMix = 0.20f;
    CombFilter combsL[6];
    CombFilter combsR[6];
    AllpassFilter allpassL[3];
    AllpassFilter allpassR[3];
};

class AsyncWavRecorder {
public:
    AsyncWavRecorder() : ring(kRecordRingSamples, 0.0f) {
        writerThread = std::thread([this]() { runWriter(); });
    }

    ~AsyncWavRecorder() {
        stop();
        {
            std::lock_guard<std::mutex> lock(cvMtx);
            shuttingDown.store(true);
        }
        cv.notify_all();
        if (writerThread.joinable()) {
            writerThread.join();
        }
    }

    bool start(const std::string &path, int sampleRate, int channels) {
        stop();
        std::lock_guard<std::mutex> lock(fileMtx);
        file.open(path, std::ios::binary | std::ios::trunc);
        if (!file.is_open()) return false;

        this->sampleRate = sampleRate;
        this->channels = channels;
        dataBytes = 0;
        writeIdx.store(0, std::memory_order_relaxed);
        readIdx.store(0, std::memory_order_relaxed);
        writeWavHeader(0);
        active.store(true, std::memory_order_release);
        cv.notify_all();
        return true;
    }

    inline void pushSamples(const float *interleaved, int numFrames) {
        if (!active.load(std::memory_order_acquire)) return;
        size_t total = static_cast<size_t>(numFrames) * static_cast<size_t>(channels);
        size_t w = writeIdx.load(std::memory_order_relaxed);
        size_t r = readIdx.load(std::memory_order_acquire);
        size_t cap = ring.size();

        for (size_t i = 0; i < total; ++i) {
            size_t nextW = (w + 1) % cap;
            if (nextW == r) {
                break;
            }
            ring[w] = std::clamp(interleaved[i], -1.0f, 1.0f);
            w = nextW;
        }
        writeIdx.store(w, std::memory_order_release);
        cv.notify_one();
    }

    void stop() {
        bool wasActive = active.exchange(false, std::memory_order_acq_rel);
        if (wasActive) {
            cv.notify_all();
            for (int i = 0; i < 60; ++i) {
                if (writeIdx.load(std::memory_order_acquire) == readIdx.load(std::memory_order_acquire)) {
                    break;
                }
                std::this_thread::sleep_for(std::chrono::milliseconds(5));
            }
        }
        std::lock_guard<std::mutex> lock(fileMtx);
        if (file.is_open()) {
            file.seekp(0, std::ios::beg);
            writeWavHeader(dataBytes);
            file.flush();
            file.close();
        }
    }

private:
    inline float nextRandUnit() {
        ditherSeed = ditherSeed * 1664525u + 1013904223u;
        return static_cast<float>(ditherSeed & 0x00FFFFFFu) / static_cast<float>(0x01000000u);
    }

    void runWriter() {
        std::vector<int16_t> pcmChunk;
        pcmChunk.reserve(16384);
        while (!shuttingDown.load(std::memory_order_acquire)) {
            {
                std::unique_lock<std::mutex> lk(cvMtx);
                cv.wait_for(lk, std::chrono::milliseconds(30), [this]() {
                    return shuttingDown.load() ||
                           writeIdx.load(std::memory_order_acquire) != readIdx.load(std::memory_order_acquire);
                });
            }

            size_t r = readIdx.load(std::memory_order_relaxed);
            size_t w = writeIdx.load(std::memory_order_acquire);
            if (r == w) continue;

            pcmChunk.clear();
            size_t cap = ring.size();
            while (r != w) {
                float tpdf = (nextRandUnit() - nextRandUnit()) * 0.5f;
                float scaled = ring[r] * 32767.0f + tpdf;
                int32_t clamped = static_cast<int32_t>(std::clamp(scaled, -32768.0f, 32767.0f));
                pcmChunk.push_back(static_cast<int16_t>(clamped));
                r = (r + 1) % cap;
            }
            readIdx.store(r, std::memory_order_release);

            std::lock_guard<std::mutex> lock(fileMtx);
            if (file.is_open() && !pcmChunk.empty()) {
                size_t bytes = pcmChunk.size() * sizeof(int16_t);
                file.write(reinterpret_cast<const char *>(pcmChunk.data()), bytes);
                dataBytes += static_cast<uint32_t>(bytes);
            }
        }
    }

    void writeWavHeader(uint32_t pcmDataBytes) {
        uint16_t audioFormat = 1;
        uint16_t numCh = static_cast<uint16_t>(channels);
        uint32_t sr = static_cast<uint32_t>(sampleRate);
        uint16_t bitsPerSample = 16;
        uint32_t byteRate = sr * numCh * (bitsPerSample / 8);
        uint16_t blockAlign = numCh * (bitsPerSample / 8);
        uint32_t chunkSize = 36 + pcmDataBytes;

        file.write("RIFF", 4);
        file.write(reinterpret_cast<const char *>(&chunkSize), 4);
        file.write("WAVE", 4);
        file.write("fmt ", 4);
        uint32_t subchunk1Size = 16;
        file.write(reinterpret_cast<const char *>(&subchunk1Size), 4);
        file.write(reinterpret_cast<const char *>(&audioFormat), 2);
        file.write(reinterpret_cast<const char *>(&numCh), 2);
        file.write(reinterpret_cast<const char *>(&sr), 4);
        file.write(reinterpret_cast<const char *>(&byteRate), 4);
        file.write(reinterpret_cast<const char *>(&blockAlign), 2);
        file.write(reinterpret_cast<const char *>(&bitsPerSample), 2);
        file.write("data", 4);
        file.write(reinterpret_cast<const char *>(&pcmDataBytes), 4);
    }

    std::vector<float> ring;
    std::atomic<size_t> writeIdx{0};
    std::atomic<size_t> readIdx{0};
    std::atomic<bool> active{false};
    std::atomic<bool> shuttingDown{false};

    std::mutex cvMtx;
    std::condition_variable cv;
    std::mutex fileMtx;
    std::ofstream file;
    std::thread writerThread;

    int sampleRate = kSampleRate;
    int channels = kChannelCount;
    uint32_t dataBytes = 0;
    uint32_t ditherSeed = 2463534242u;
};

class DigitalDelayEngine {
public:
    bool start();
    void stop();
    void setDelayParams(float ms, float fb, float mix, int mode, bool pp, bool hold, bool bypass);
    void setReverbParams(int type, float size, float mix);
    void setEqParams(float lowDb, float midDb, float highDb);
    void setIoParams(float inG, float outG, float gate, bool wet);
    void setVocalBoost(float boost);
    float getInPeak() const { return inPeak.load(); }
    float getOutPeak() const { return outPeak.load(); }
    bool startRecording(const std::string &path);
    void stopRecording();

    oboe::DataCallbackResult processInput(oboe::AudioStream *audioStream, void *audioData, int32_t numFrames);
    oboe::DataCallbackResult processOutput(oboe::AudioStream *audioStream, void *audioData, int32_t numFrames);

private:
    struct InputCallback : public oboe::AudioStreamCallback {
        explicit InputCallback(DigitalDelayEngine &parent) : engine(parent) {}
        oboe::DataCallbackResult onAudioReady(oboe::AudioStream *s, void *d, int32_t n) override {
            return engine.processInput(s, d, n);
        }
        DigitalDelayEngine &engine;
    };

    struct OutputCallback : public oboe::AudioStreamCallback {
        explicit OutputCallback(DigitalDelayEngine &parent) : engine(parent) {}
        oboe::DataCallbackResult onAudioReady(oboe::AudioStream *s, void *d, int32_t n) override {
            return engine.processOutput(s, d, n);
        }
        DigitalDelayEngine &engine;
    };

    inline float readInterpolated(const std::vector<float> &buf, float delaySamples) const {
        size_t n = buf.size();
        float readPos = static_cast<float>(writeIdx) - delaySamples;
        while (readPos < 0.0f) readPos += static_cast<float>(n);
        while (readPos >= static_cast<float>(n)) readPos -= static_cast<float>(n);

        size_t idx0 = static_cast<size_t>(readPos) % n;
        size_t idx1 = (idx0 + 1) % n;
        float frac = readPos - std::floor(readPos);
        return buf[idx0] * (1.0f - frac) + buf[idx1] * frac;
    }

    inline float softLimitSpeaker(float x) const {
        constexpr float thresh = 0.78f;
        float ax = std::fabs(x);
        if (ax <= thresh) return x;
        float sign = (x >= 0.0f) ? 1.0f : -1.0f;
        float over = ax - thresh;
        return sign * (thresh + (0.96f - thresh) * std::tanh(over / (0.96f - thresh)));
    }

    void updateFilters() {
        updateFiltersWithRate(kSampleRate);
    }

    void updateFiltersWithRate(int sampleRate) {
        float srF = static_cast<float>(sampleRate);
        float b = std::clamp(vocalBoost.load(), 0.0f, 1.0f);

        // Transparent input conditioning: cut sub-rumble/AC hum (<70Hz) & ultrasonic hiss (>12.5kHz)
        rumbleCutIn.setHighPass(srF, 70.0f, 0.707f);
        hissCutIn.setLowPass(srF, 12500.0f, 0.707f);
        // Gentle split-band De-Esser to tame only harsh sibilance spikes
        deEssBand.setBandPass(srF, 6800.0f, 1.6f);

        // Real, natural & full-bodied vocal EQ
        eqLowL.setLowShelf(srF, 175.0f, eqLowDb.load() + b * 2.6f);
        eqMidL.setPeakingEQ(srF, 1050.0f, 0.90f, eqMidDb.load() + b * 1.4f);
        eqHighL.setHighShelf(srF, 4200.0f, eqHighDb.load() + b * 0.6f);

        // Clean high-pass inside feedback loop so repeats stay crystal clear & never muddy
        fbHpL.setHighPass(srF, 95.0f, 0.707f);
        fbHpR.setHighPass(srF, 95.0f, 0.707f);
    }

    void cleanupStreams() {
        if (inStream) {
            inStream->requestStop();
            inStream->close();
            inStream.reset();
        }
        if (outStream) {
            outStream->requestStop();
            outStream->close();
            outStream.reset();
        }
        inCb.reset();
        outCb.reset();
    }

    bool openInputWithFallback() {
        oboe::AudioStreamBuilder b1;
        b1.setDirection(oboe::Direction::Input)
            ->setPerformanceMode(oboe::PerformanceMode::LowLatency)
            ->setSharingMode(oboe::SharingMode::Shared)
            ->setInputPreset(oboe::InputPreset::VoiceRecognition)
            ->setChannelCount(oboe::ChannelCount::Mono)
            ->setSampleRate(kSampleRate)
            ->setFormat(oboe::AudioFormat::Float)
            ->setDataCallback(inCb.get());
        if (b1.openStream(inStream) == oboe::Result::OK && inStream) return true;

        oboe::AudioStreamBuilder b2;
        b2.setDirection(oboe::Direction::Input)
            ->setSharingMode(oboe::SharingMode::Shared)
            ->setInputPreset(oboe::InputPreset::Camcorder)
            ->setChannelCount(oboe::ChannelCount::Mono)
            ->setFormat(oboe::AudioFormat::Float)
            ->setDataCallback(inCb.get());
        if (b2.openStream(inStream) == oboe::Result::OK && inStream) return true;

        oboe::AudioStreamBuilder b3;
        b3.setDirection(oboe::Direction::Input)
            ->setSharingMode(oboe::SharingMode::Shared)
            ->setDataCallback(inCb.get());
        return (b3.openStream(inStream) == oboe::Result::OK && inStream);
    }

    bool openOutputWithFallback(int32_t sampleRate) {
        oboe::AudioStreamBuilder b1;
        b1.setDirection(oboe::Direction::Output)
            ->setPerformanceMode(oboe::PerformanceMode::LowLatency)
            ->setSharingMode(oboe::SharingMode::Shared)
            ->setUsage(oboe::Usage::Media)
            ->setContentType(oboe::ContentType::Music)
            ->setChannelCount(kChannelCount)
            ->setSampleRate(sampleRate)
            ->setFormat(oboe::AudioFormat::Float)
            ->setDataCallback(outCb.get());
        if (b1.openStream(outStream) == oboe::Result::OK && outStream) return true;

        oboe::AudioStreamBuilder b2;
        b2.setDirection(oboe::Direction::Output)
            ->setSharingMode(oboe::SharingMode::Shared)
            ->setChannelCount(kChannelCount)
            ->setFormat(oboe::AudioFormat::Float)
            ->setDataCallback(outCb.get());
        if (b2.open
