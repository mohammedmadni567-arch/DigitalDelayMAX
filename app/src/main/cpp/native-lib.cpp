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
#include <mutex>
#include <condition_variable>
#include <chrono>

namespace {

constexpr int32_t kSampleRate = 48000;
constexpr int32_t kChannelCount = 2;
constexpr float kPi = 3.14159265358979323846f;
constexpr size_t kRecordRingSamples = 48000 * 2 * 4;
constexpr size_t kOutRingFrames = 4096; // ~85ms max capacity, kept low for minimal latency

struct BiquadFilter {
    float b0 = 1.0f, b1 = 0.0f, b2 = 0.0f;
    float a1 = 0.0f, a2 = 0.0f;
    float z1 = 0.0f, z2 = 0.0f;

    void reset() {
        z1 = z2 = 0.0f;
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
    float feedback = 0.75f;
    float damp = 0.25f;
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
            combsR[i].init(static_cast<size_t>((combLens[i] + 17) * scale));
        }
        for (int i = 0; i < 3; ++i) {
            allpassL[i].init(static_cast<size_t>(apLens[i] * scale));
            allpassR[i].init(static_cast<size_t>((apLens[i] + 17) * scale));
        }
        updateParams(2, 0.55f, 0.25f);
    }

    void updateParams(int type, float size, float mix) {
        revType = type;
        size = std::clamp(size, 0.05f, 0.98f);
        mix = std::clamp(mix, 0.0f, 0.95f);
        revMix = mix;

        float fbBase = 0.65f + size * 0.28f;
        float dampBase = 0.35f - size * 0.20f;
        float apFb = 0.50f;

        switch (type) {
            case 1:
                fbBase = 0.55f + size * 0.22f;
                dampBase = 0.45f;
                apFb = 0.45f;
                break;
            case 2:
                fbBase = 0.72f + size * 0.20f;
                dampBase = 0.25f;
                apFb = 0.55f;
                break;
            case 3:
                fbBase = 0.68f + size * 0.22f;
                dampBase = 0.15f;
                apFb = 0.62f;
                break;
            case 4:
                fbBase = 0.80f + size * 0.15f;
                dampBase = 0.12f;
                apFb = 0.65f;
                break;
            default:
                revMix = 0.0f;
                return;
        }

        for (int i = 0; i < 6; ++i) {
            combsL[i].feedback = std::clamp(fbBase, 0.1f, 0.97f);
            combsR[i].feedback = std::clamp(fbBase, 0.1f, 0.97f);
            combsL[i].damp = std::clamp(dampBase, 0.02f, 0.85f);
            combsR[i].damp = std::clamp(dampBase, 0.02f, 0.85f);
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

        float monoIn = (inL + inR) * 0.5f * 0.03f;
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

        float wetL = sumL * 0.52f;
        float wetR = sumR * 0.52f;

        outL = inL * (1.0f - revMix * 0.30f) + wetL * revMix * 2.2f;
        outR = inR * (1.0f - revMix * 0.30f) + wetR * revMix * 2.2f;
    }

private:
    int sr = kSampleRate;
    int revType = 2;
    float revMix = 0.25f;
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
            for (int i = 0; i < 40; ++i) {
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
    void runWriter() {
        std::vector<int16_t> pcmChunk;
        while (!shuttingDown.load(std::memory_order_acquire)) {
            {
                std::unique_lock<std::mutex> lk(cvMtx);
                cv.wait_for(lk, std::chrono::milliseconds(50), [this]() {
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
                pcmChunk.push_back(static_cast<int16_t>(ring[r] * 32767.0f));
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

    void updateFilters() {
        updateFiltersWithRate(kSampleRate);
    }

    void updateFiltersWithRate(int sampleRate) {
        float srF = static_cast<float>(sampleRate);
        float b = std::clamp(vocalBoost.load(), 0.0f, 1.0f);
        eqLowL.setLowShelf(srF, 130.0f, eqLowDb.load() - b * 1.5f);
        eqMidL.setPeakingEQ(srF, 1450.0f, 1.3f, eqMidDb.load() + b * 4.5f);
        eqHighL.setHighShelf(srF, 5200.0f, eqHighDb.load() + b * 3.5f);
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

    std::unique_ptr<InputCallback> inCb;
    std::unique_ptr<OutputCallback> outCb;
    std::shared_ptr<oboe::AudioStream> inStream;
    std::shared_ptr<oboe::AudioStream> outStream;

    // Stereo ring buffer between mic callback and earphone callback
    std::vector<float> outRingL;
    std::vector<float> outRingR;
    std::atomic<size_t> ringWrite{0};
    std::atomic<size_t> ringRead{0};

    std::vector<float> bufL;
    std::vector<float> bufR;
    std::vector<float> recScratch;
    size_t writeIdx = 0;
    float modPhase = 0.0f;
    float tapeLpL = 0.0f;
    float tapeLpR = 0.0f;
    float gateEnv = 0.0f;
    float fastEnv = 0.0f;

    BiquadFilter eqLowL;
    BiquadFilter eqMidL;
    BiquadFilter eqHighL;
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
    std::atomic<float> revMix{0.25f};

    std::atomic<float> eqLowDb{0.0f};
    std::atomic<float> eqMidDb{1.5f};
    std::atomic<float> eqHighDb{2.0f};

    std::atomic<float> inGain{1.35f};
    std::atomic<float> outGain{1.5f};
    std::atomic<float> noiseGate{0.008f};
    std::atomic<float> vocalBoost{0.65f};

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
    ringWrite.store(0, std::memory_order_relaxed);
    ringRead.store(0, std::memory_order_relaxed);

    writeIdx = 0;
    modPhase = 0.0f;
    tapeLpL = tapeLpR = 0.0f;
    gateEnv = 0.0f;
    fastEnv = 0.0f;
    inPeak.store(0.0f);
    outPeak.store(0.0f);

    reverb.init(kSampleRate);
    updateFilters();

    inCb = std::make_unique<InputCallback>(*this);
    outCb = std::make_unique<OutputCallback>(*this);

    oboe::AudioStreamBuilder inBuilder;
    inBuilder.setAudioApi(oboe::AudioApi::AAudio)
        ->setDirection(oboe::Direction::Input)
        ->setPerformanceMode(oboe::PerformanceMode::LowLatency)
        ->setSharingMode(oboe::SharingMode::Exclusive)
        ->setInputPreset(oboe::InputPreset::VoiceRecognition)
        ->setChannelCount(oboe::ChannelCount::Mono)
        ->setSampleRate(kSampleRate)
        ->setFormat(oboe::AudioFormat::Float)
        ->setDataCallback(inCb.get());

    oboe::Result rIn = inBuilder.openStream(inStream);
    if (rIn != oboe::Result::OK) {
        inBuilder.setAudioApi(oboe::AudioApi::Unspecified)
            ->setSharingMode(oboe::SharingMode::Shared)
            ->setInputPreset(oboe::InputPreset::Camcorder);
        rIn = inBuilder.openStream(inStream);
        if (rIn != oboe::Result::OK) {
            cleanupStreams();
            return false;
        }
    }

    int32_t actualSr = inStream->getSampleRate();
    if (actualSr > 0 && actualSr != kSampleRate) {
        reverb.init(actualSr);
        updateFiltersWithRate(actualSr);
    }

    int32_t burstFrames = inStream->getFramesPerBurst();
    if (burstFrames <= 0) burstFrames = 96;

    // Pre-fill small initial headroom (~1.5 bursts) so syllables don't chop at start
    size_t prefill = std::min<size_t>(static_cast<size_t>(burstFrames) * 2, kOutRingFrames / 4);
    ringWrite.store(prefill, std::memory_order_release);

    oboe::AudioStreamBuilder outBuilder;
    outBuilder.setAudioApi(inStream->getAudioApi())
        ->setDirection(oboe::Direction::Output)
        ->setPerformanceMode(oboe::PerformanceMode::LowLatency)
        ->setSharingMode(oboe::SharingMode::Exclusive)
        ->setUsage(oboe::Usage::Media)
        ->setContentType(oboe::ContentType::Music)
        ->setChannelCount(kChannelCount)
        ->setSampleRate(actualSr > 0 ? actualSr : kSampleRate)
        ->setFramesPerCallback(burstFrames)
        ->setFormat(oboe::AudioFormat::Float)
        ->setDataCallback(outCb.get());

    oboe::Result rOut = outBuilder.openStream(outStream);
    if (rOut != oboe::Result::OK) {
        outBuilder.setSharingMode(oboe::SharingMode::Shared);
        rOut = outBuilder.openStream(outStream);
        if (rOut != oboe::Result::OK) {
            cleanupStreams();
            return false;
        }
    }

    int32_t outBurst = outStream->getFramesPerBurst();
    if (outBurst > 0) {
        outStream->setBufferSizeInFrames(outBurst * 2);
    }

    if (outStream
