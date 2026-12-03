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
        if (b2.openStream(outStream) == oboe::Result::OK && outStream) return true;

        oboe::AudioStreamBuilder b3;
        b3.setDirection(oboe::Direction::Output)
            ->setSharingMode(oboe::SharingMode::Shared)
            ->setDataCallback(outCb.get());
        return (b3.openStream(outStream) == oboe::Result::OK && outStream);
    }

    std::unique_ptr<InputCallback> inCb;
    std::unique_ptr<OutputCallback> outCb;
    std::shared_ptr<oboe::AudioStream> inStream;
    std::shared_ptr<oboe::AudioStream> outStream;

    std::vector<float> outRingL;
    std::vector<float> outRingR;
    std::atomic<size_t> ringWrite{0};
    std::atomic<size_t> ringRead{0};
    float lastSampleL = 0.0f;
    float lastSampleR = 0.0f;

    std::vector<float> bufL;
    std::vector<float> bufR;
    std::vector<float> recScratch;
    size_t writeIdx = 0;
    float modPhase = 0.0f;
    float smoothedDelayMs = 380.0f;
    float tapeLpL = 0.0f;
    float tapeLpR = 0.0f;
    float compEnv = 0.0f;
    float sibEnv = 0.0f;
    float outLimitEnv = 0.0f;
    float stereoSpreadZ = 0.0f;

    BiquadFilter rumbleCutIn;
    BiquadFilter hissCutIn;
    BiquadFilter deEssBand;
    BiquadFilter eqLowL;
    BiquadFilter eqMidL;
    BiquadFilter eqHighL;
    BiquadFilter fbHpL;
    BiquadFilter fbHpR;
    std::atomic<bool> eqDirty{true};

    ProReverb reverb;
    AsyncWavRecorder recorder;

    std::atomic<bool> running{false};
    std::atomic<float> delayMs{380.0f};
    std::atomic<float> feedback{0.48f};
    std::atomic<float> echoMix{0.55f};
    std::atomic<int> delayMode{2};
    std::atomic<bool> pingPong{true};
    std::atomic<bool> holdLoop{false};
    std::atomic<bool> bypassed{false};
    std::atomic<bool> wetOnly{false};

    std::atomic<int> revType{2};
    std::atomic<float> revSize{0.55f};
    std::atomic<float> revMix{0.20f};

    std::atomic<float> eqLowDb{1.8f};
    std::atomic<float> eqMidDb{1.0f};
    std::atomic<float> eqHighDb{0.5f};

    std::atomic<float> inGain{0.95f};
    std::atomic<float> outGain{1.10f};
    std::atomic<float> noiseGate{0.0f};
    std::atomic<float> vocalBoost{0.50f};

    std::atomic<float> inPeak{0.0f};
    std::atomic<float> outPeak{0.0f};
};

bool DigitalDelayEngine::start() {
    if (running.load()) return true;

    size_t maxDelaySamples = static_cast<size_t>(kSampleRate * 3.5f) + 64;
    bufL.assign(maxDelaySamples, 0.0f);
    bufR.assign(maxDelaySamples, 0.0f);
    outRingL.assign(kOutRingFrames, 0.0f);
    outRingR.assign(kOutRingFrames, 0.0f);
    recScratch.assign(4096 * kChannelCount, 0.0f);

    ringWrite.store(0, std::memory_order_relaxed);
    ringRead.store(0, std::memory_order_relaxed);
    lastSampleL = 0.0f;
    lastSampleR = 0.0f;

    writeIdx = 0;
    modPhase = 0.0f;
    smoothedDelayMs = delayMs.load();
    tapeLpL = tapeLpR = 0.0f;
    compEnv = 0.0f;
    sibEnv = 0.0f;
    outLimitEnv = 0.0f;
    stereoSpreadZ = 0.0f;
    inPeak.store(0.0f);
    outPeak.store(0.0f);

    rumbleCutIn.reset();
    hissCutIn.reset();
    deEssBand.reset();
    eqLowL.reset();
    eqMidL.reset();
    eqHighL.reset();
    fbHpL.reset();
    fbHpR.reset();

    reverb.init(kSampleRate);
    updateFilters();

    inCb = std::make_unique<InputCallback>(*this);
    outCb = std::make_unique<OutputCallback>(*this);

    if (!openInputWithFallback()) {
        cleanupStreams();
        return false;
    }

    int32_t actualSr = inStream->getSampleRate();
    if (actualSr <= 0) actualSr = kSampleRate;
    reverb.init(actualSr);
    updateFiltersWithRate(actualSr);

    int32_t burstFrames = inStream->getFramesPerBurst();
    if (burstFrames <= 0) burstFrames = 192;

    size_t prefill = std::min<size_t>(static_cast<size_t>(burstFrames) * 3, kOutRingFrames / 4);
    ringWrite.store(prefill, std::memory_order_release);

    if (!openOutputWithFallback(actualSr)) {
        cleanupStreams();
        return false;
    }

    int32_t outBurst = outStream->getFramesPerBurst();
    if (outBurst > 0) {
        outStream->setBufferSizeInFrames(outBurst * 3);
    }

    running.store(true, std::memory_order_release);

    if (outStream->start() != oboe::Result::OK) {
        running.store(false, std::memory_order_release);
        cleanupStreams();
        return false;
    }
    if (inStream->start() != oboe::Result::OK) {
        running.store(false, std::memory_order_release);
        cleanupStreams();
        return false;
    }

    return true;
}

void DigitalDelayEngine::stop() {
    recorder.stop();
    if (!running.exchange(false)) return;
    cleanupStreams();
}

void DigitalDelayEngine::setDelayParams(float ms, float fb, float mix, int mode, bool pp, bool hold, bool bypass) {
    delayMs.store(std::clamp(ms, 10.0f, 3200.0f));
    feedback.store(std::clamp(fb, 0.0f, 0.92f));
    echoMix.store(std::clamp(mix, 0.0f, 1.0f));
    delayMode.store(std::clamp(mode, 0, 7));
    pingPong.store(pp);
    holdLoop.store(hold);
    bypassed.store(bypass);
}

void DigitalDelayEngine::setReverbParams(int type, float size, float mix) {
    revType.store(type);
    revSize.store(size);
    revMix.store(mix);
    reverb.updateParams(type, size, mix);
}

void DigitalDelayEngine::setEqParams(float lowDb, float midDb, float highDb) {
    eqLowDb.store(std::clamp(lowDb, -15.0f, 15.0f));
    eqMidDb.store(std::clamp(midDb, -15.0f, 15.0f));
    eqHighDb.store(std::clamp(highDb, -15.0f, 15.0f));
    eqDirty.store(true);
}

void DigitalDelayEngine::setIoParams(float inG, float outG, float gate, bool wet) {
    inGain.store(std::clamp(inG, 0.0f, 4.0f));
    outGain.store(std::clamp(outG, 0.0f, 4.0f));
    noiseGate.store(std::clamp(gate, 0.0f, 0.25f));
    wetOnly.store(wet);
}

void DigitalDelayEngine::setVocalBoost(float boost) {
    vocalBoost.store(std::clamp(boost, 0.0f, 1.0f));
    eqDirty.store(true);
}

bool DigitalDelayEngine::startRecording(const std::string &path) {
    int sr = outStream ? outStream->getSampleRate() : kSampleRate;
    if (sr <= 0) sr = kSampleRate;
    return recorder.start(path, sr, kChannelCount);
}

void DigitalDelayEngine::stopRecording() {
    recorder.stop();
}

oboe::DataCallbackResult DigitalDelayEngine::processInput(oboe::AudioStream *audioStream, void *audioData, int32_t numFrames) {
    if (audioStream != inStream.get() || !running.load(std::memory_order_acquire)) {
        return oboe::DataCallbackResult::Stop;
    }

    int32_t sr = audioStream->getSampleRate();
    if (sr <= 0) sr = kSampleRate;

    if (eqDirty.exchange(false)) {
        updateFiltersWithRate(sr);
    }

    const float *inSamples = static_cast<const float *>(audioData);
    float gIn = inGain.load();
    float gOut = outGain.load();
    float boost = vocalBoost.load();
    float targetMs = delayMs.load();
    float fb = feedback.load();
    float mix = echoMix.load();
    int mode = delayMode.load();
    bool pp = pingPong.load();
    bool hold = holdLoop.load();
    bool isBypass = bypassed.load();
    bool isWetOnly = wetOnly.load();

    size_t bufLen = bufL.size();
    if (bufLen < 64) return oboe::DataCallbackResult::Continue;

    if (recScratch.size() < static_cast<size_t>(numFrames * kChannelCount)) {
        recScratch.resize(static_cast<size_t>(numFrames * kChannelCount));
    }

    size_t w = ringWrite.load(std::memory_order_relaxed);
    size_t r = ringRead.load(std::memory_order_acquire);

    float maxPeakIn = 0.0f;
    float maxPeakOut = 0.0f;
    float liftScale = 0.90f + boost * 0.20f;

    int32_t inCh = audioStream->getChannelCount();
    if (inCh <= 0) inCh = 1;

    float effectiveTargetMs = targetMs;
    switch (mode) {
        case 0: effectiveTargetMs = std::clamp(targetMs, 10.0f, 50.0f); break;
        case 1: effectiveTargetMs = std::clamp(targetMs, 50.0f, 200.0f); break;
        case 2: effectiveTargetMs = std::clamp(targetMs, 200.0f, 800.0f); break;
        case 3: effectiveTargetMs = std::clamp(targetMs, 800.0f, 3200.0f); break;
        default: effectiveTargetMs = std::clamp(targetMs, 30.0f, 2000.0f); break;
    }

    float compAttack = 1.0f - std::exp(-1.0f / (0.010f * static_cast<float>(sr)));
    float compRelease = 1.0f - std::exp(-1.0f / (0.120f * static_cast<float>(sr)));
    float limAttack = 1.0f - std::exp(-1.0f / (0.002f * static_cast<float>(sr)));
    float limRelease = 1.0f - std::exp(-1.0f / (0.085f * static_cast<float>(sr)));

    for (int i = 0; i < numFrames; ++i) {
        float raw = inSamples[i * inCh] * gIn * liftScale;
        float absRaw = std::fabs(raw);
        if (absRaw > maxPeakIn) maxPeakIn = absRaw;

        // 1. Crystal-clean input conditioning
        float cleanIn = rumbleCutIn.process(raw);
        cleanIn = hissCutIn.process(cleanIn);

        // 2. Transparent De-Esser (only reduces sharp s/sh peaks)
        float sibSig = deEssBand.process(cleanIn);
        float absSib = std::fabs(sibSig);
        sibEnv += (absSib - sibEnv) * ((absSib > sibEnv) ? 0.10f : 0.006f);
        float sibReduce = std::clamp((sibEnv - 0.055f) * 2.5f, 0.0f, 0.40f);
        cleanIn -= sibSig * sibReduce;

        // 3. Transparent Studio Leveler (keeps real original voice dynamics clear & full)
        float absClean = std::fabs(cleanIn);
        compEnv += (absClean - compEnv) * ((absClean > compEnv) ? compAttack : compRelease);
        float compGain = 1.0f;
        if (compEnv > 0.22f) {
            float excess = compEnv - 0.22f;
            float target = 0.22f + excess * 0.50f;
            compGain = target / (compEnv + 1e-6f);
        }
        float shapedMono = cleanIn * compGain * (1.10f + boost * 0.08f);

        // 4. Natural Vocal EQ
        shapedMono = eqLowL.process(shapedMono);
        shapedMono = eqMidL.process(shapedMono);
        shapedMono = eqHighL.process(shapedMono);

        // 5. Detailed Stereo Output Imaging
        float diffSample = shapedMono - stereoSpreadZ;
        stereoSpreadZ += 0.22f * diffSample;
        float detailL = shapedMono + diffSample * 0.18f;
        float detailR = shapedMono - diffSample * 0.18f;

        float liveL = isWetOnly ? 0.0f : detailL;
        float liveR = isWetOnly ? 0.0f : detailR;

        float echoOutL = 0.0f;
        float echoOutR = 0.0f;

        smoothedDelayMs += 0.0025f * (effectiveTargetMs - smoothedDelayMs);

        if (!isBypass) {
            float modOffset = 0.0f;
            if (mode == 5) {
                modPhase += 2.0f * kPi * 1.2f / static_cast<float>(sr);
                if (modPhase > 2.0f * kPi) modPhase -= 2.0f * kPi;
                modOffset = std::sin(modPhase) * 1.2f;
            } else if (mode == 6) {
                modPhase += 2.0f * kPi * 2.2f / static_cast<float>(sr);
                if (modPhase > 2.0f * kPi) modPhase -= 2.0f * kPi;
                modOffset = std::sin(modPhase) * 2.6f;
            }

            float delaySamplesF = ((smoothedDelayMs + modOffset) * 0.001f) * static_cast<float>(sr);
            delaySamplesF = std::clamp(delaySamplesF, 16.0f, static_cast<float>(bufLen - 4));

            float echoL = readInterpolated(bufL, delaySamplesF);
            float echoR = readInterpolated(bufR, pp ? delaySamplesF * 1.032f : delaySamplesF);

            float effFb = hold ? std::max(fb, 0.86f) : fb;
            float feedInL = hold ? 0.0f : detailL;
            float feedInR = hold ? 0.0f : detailR;

            float nextL, nextR;
            if (pp) {
                nextL = feedInL + echoR * effFb;
                nextR = feedInR * 0.65f + echoL * effFb;
            } else {
                nextL = feedInL + echoL * effFb;
                nextR = feedInR + echoR * effFb;
            }

            // Clean sub-bass trim so feedback never gets muddy
            nextL = fbHpL.process(nextL);
            nextR = fbHpR.process(nextR);

            // Pure crystal-clear original voice repeats in Digital modes (0,1,2,3,6);
            // Warm vintage damping ONLY in Analog (4), Tape (5), and Warm (7) modes
            if (mode == 4 || mode == 5 || mode == 7) {
                float tailAlpha = (mode == 5) ? 0.28f : 0.36f;
                tapeLpL += tailAlpha * (nextL - tapeLpL);
                tapeLpR += tailAlpha * (nextR - tapeLpR);
                nextL = tapeLpL;
                nextR = tapeLpR;
            }

            bufL[writeIdx] = std::clamp(nextL, -1.2f, 1.2f);
            bufR[writeIdx] = std::clamp(nextR, -1.2f, 1.2f);
            writeIdx = (writeIdx + 1) % bufLen;

            echoOutL = echoL * mix * 1.15f;
            echoOutR = echoR * mix * 1.15f;
        }

        float combinedL = liveL + echoOutL;
        float combinedR = liveR + echoOutR;

        float revL = combinedL;
        float revR = combinedR;
        reverb.processStereo(combinedL, combinedR, revL, revR);

        // 6. Crystal-Clear Stereo Mastering Limiter (zero speaker crackle, 100% original tone)
        float scaledL = revL * gOut;
        float scaledR = revR * gOut;
        float stereoPeak = std::max(std::fabs(scaledL), std::fabs(scaledR));
        outLimitEnv += (stereoPeak - outLimitEnv) * ((stereoPeak > outLimitEnv) ? limAttack : limRelease);
        float masterGain = (outLimitEnv > 0.82f) ? (0.82f / (outLimitEnv + 1e-6f)) : 1.0f;

        float finalL = softLimitSpeaker(scaledL * masterGain);
        float finalR = softLimitSpeaker(scaledR * masterGain);

        float peakFrame = std::max(std::fabs(finalL), std::fabs(finalR));
        if (peakFrame > maxPeakOut) maxPeakOut = peakFrame;

        recScratch[i * 2] = finalL;
        recScratch[i * 2 + 1] = finalR;

        size_t nextW = (w + 1) % kOutRingFrames;
        if (nextW != r) {
            outRingL[w] = finalL;
            outRingR[w] = finalR;
            w = nextW;
        }
    }

    ringWrite.store(w, std::memory_order_release);
    recorder.pushSamples(recScratch.data(), numFrames);

    inPeak.store(std::clamp(maxPeakIn, 0.0f, 1.0f));
    outPeak.store(std::clamp(maxPeakOut, 0.0f, 1.0f));
    return oboe::DataCallbackResult::Continue;
}

oboe::DataCallbackResult DigitalDelayEngine::processOutput(oboe::AudioStream *audioStream, void *audioData, int32_t numFrames) {
    float *outSamples = static_cast<float *>(audioData);
    int32_t outCh = audioStream ? audioStream->getChannelCount() : kChannelCount;
    if (outCh <= 0) outCh = kChannelCount;

    if (!running.load(std::memory_order_acquire)) {
        std::fill(outSamples, outSamples + numFrames * outCh, 0.0f);
        return oboe::DataCallbackResult::Stop;
    }

    size_t r = ringRead.load(std::memory_order_relaxed);
    size_t w = ringWrite.load(std::memory_order_acquire);

    for (int i = 0; i < numFrames; ++i) {
        if (r != w) {
            lastSampleL = outRingL[r];
            lastSampleR = outRingR[r];
            r = (r + 1) % kOutRingFrames;
        } else {
            lastSampleL *= 0.85f;
            lastSampleR *= 0.85f;
        }
        for (int c = 0; c < outCh; ++c) {
            outSamples[i * outCh + c] = (c % 2 == 0) ? lastSampleL : lastSampleR;
        }
    }

    ringRead.store(r, std::memory_order_release);
    return oboe::DataCallbackResult::Continue;
}

DigitalDelayEngine gEngine;

} // namespace

extern "C" {

JNIEXPORT jboolean JNICALL Java_com_qadri_ddm_MainActivity_startEngine(JNIEnv *, jobject) {
    return gEngine.start() ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL Java_com_qadri_ddm_MainActivity_stopEngine(JNIEnv *, jobject) {
    gEngine.stop();
}

JNIEXPORT void JNICALL Java_com_qadri_ddm_MainActivity_setDelayParams(
        JNIEnv *, jobject, jfloat delayMs, jfloat feedback, jfloat mix,
        jint mode, jboolean pingPong, jboolean hold, jboolean bypass) {
    gEngine.setDelayParams(
        delayMs, feedback, mix, mode,
        pingPong == JNI_TRUE, hold == JNI_TRUE, bypass == JNI_TRUE
    );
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
        JNIEnv *, jobject, jfloat inGain, jfloat outGain, jfloat noiseGate, jboolean wetOnly) {
    gEngine.setIoParams(inGain, outGain, noiseGate, wetOnly == JNI_TRUE);
}

JNIEXPORT void JNICALL Java_com_qadri_ddm_MainActivity_setVocalBoost(
        JNIEnv *, jobject, jfloat boost) {
    gEngine.setVocalBoost(boost);
}

JNIEXPORT jfloatArray JNICALL Java_com_qadri_ddm_MainActivity_getLevels(JNIEnv *env, jobject) {
    jfloatArray arr = env->NewFloatArray(2);
    float vals[2] = { gEngine.getInPeak(), gEngine.getOutPeak() };
    env->SetFloatArrayRegion(arr, 0, 2, vals);
    return arr;
}

JNIEXPORT jboolean JNICALL Java_com_qadri_ddm_MainActivity_startRecording(JNIEnv *env, jobject, jstring jpath) {
    const char *cpath = env->GetStringUTFChars(jpath, nullptr);
    std::string path(cpath ? cpath : "");
    env->ReleaseStringUTFChars(jpath, cpath);
    return gEngine.startRecording(path) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL Java_com_qadri_ddm_MainActivity_stopRecording(JNIEnv *, jobject) {
    gEngine.stopRecording();
}

}
