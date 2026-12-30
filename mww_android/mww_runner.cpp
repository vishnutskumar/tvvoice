#include <algorithm>
#include <chrono>
#include <cmath>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <fstream>
#include <memory>
#include <string>
#include <vector>

#include "tensorflow/lite/experimental/microfrontend/lib/frontend.h"
#include "tensorflow/lite/experimental/microfrontend/lib/frontend_util.h"
#include "tflite/c/c_api.h"

namespace {

bool readWavPcm16(const std::string& path, std::vector<int16_t>& out, int& sampleRate) {
    std::ifstream f(path, std::ios::binary);
    if (!f) return false;
    std::vector<uint8_t> buf((std::istreambuf_iterator<char>(f)), std::istreambuf_iterator<char>());
    if (buf.size() < 12 || std::memcmp(buf.data(), "RIFF", 4) != 0 || std::memcmp(buf.data() + 8, "WAVE", 4) != 0) {
        return false;
    }
    auto rd32 = [&](size_t off) -> uint32_t {
        return uint32_t(buf[off]) | (uint32_t(buf[off + 1]) << 8) |
               (uint32_t(buf[off + 2]) << 16) | (uint32_t(buf[off + 3]) << 24);
    };
    size_t pos = 12;
    sampleRate = 0;
    while (pos + 8 <= buf.size()) {
        uint32_t sz = rd32(pos + 4);
        size_t dataStart = pos + 8;
        if (dataStart + sz > buf.size()) return false;
        if (std::memcmp(buf.data() + pos, "fmt ", 4) == 0 && sz >= 16) {
            sampleRate = int(rd32(dataStart + 4));
        } else if (std::memcmp(buf.data() + pos, "data", 4) == 0) {
            size_t n = sz / 2;
            out.resize(n);
            std::memcpy(out.data(), buf.data() + dataStart, n * 2);
            return sampleRate > 0;
        }
        pos = dataStart + sz + (sz & 1);
    }
    return false;
}

}  // namespace

int main(int argc, char** argv) {
    if (argc < 3) {
        std::fprintf(stderr, "Usage: %s <model.tflite> <wav1> [wav2 ...]\n", argv[0]);
        return 2;
    }
    const char* modelPath = argv[1];
    std::unique_ptr<TfLiteModel, decltype(&TfLiteModelDelete)> model(
        TfLiteModelCreateFromFile(modelPath), TfLiteModelDelete);
    if (!model) {
        std::fprintf(stderr, "Failed to load model: %s\n", modelPath);
        return 1;
    }
    std::unique_ptr<TfLiteInterpreterOptions, decltype(&TfLiteInterpreterOptionsDelete)> opts(
        TfLiteInterpreterOptionsCreate(), TfLiteInterpreterOptionsDelete);
    TfLiteInterpreterOptionsSetNumThreads(opts.get(), 1);

    FrontendConfig cfg{};
    FrontendFillConfigWithDefaults(&cfg);
    cfg.window.size_ms = 30;
    cfg.window.step_size_ms = 10;
    cfg.filterbank.num_channels = 40;
    cfg.filterbank.lower_band_limit = 125.0f;
    cfg.filterbank.upper_band_limit = 7500.0f;
    cfg.noise_reduction.smoothing_bits = 10;
    cfg.noise_reduction.even_smoothing = 0.025f;
    cfg.noise_reduction.odd_smoothing = 0.06f;
    cfg.noise_reduction.min_signal_remaining = 0.05f;
    cfg.pcan_gain_control.enable_pcan = 1;
    cfg.pcan_gain_control.strength = 0.95f;
    cfg.pcan_gain_control.offset = 80.0f;
    cfg.pcan_gain_control.gain_bits = 21;
    cfg.log_scale.enable_log = 1;
    cfg.log_scale.scale_shift = 6;

    bool reportedModel = false;
    for (int a = 2; a < argc; ++a) {
        std::vector<int16_t> pcm;
        int sr = 0;
        if (!readWavPcm16(argv[a], pcm, sr)) {
            std::fprintf(stderr, "Failed to read wav: %s\n", argv[a]);
            continue;
        }
        // The streaming model's resource variables survive ResetVariableTensors.
        std::unique_ptr<TfLiteInterpreter, decltype(&TfLiteInterpreterDelete)> interp(
            TfLiteInterpreterCreate(model.get(), opts.get()), TfLiteInterpreterDelete);
        if (!interp || TfLiteInterpreterAllocateTensors(interp.get()) != kTfLiteOk) {
            std::fprintf(stderr, "Failed to initialize interpreter\n");
            return 1;
        }
        TfLiteTensor* inTensor = TfLiteInterpreterGetInputTensor(interp.get(), 0);
        const TfLiteTensor* outTensor = TfLiteInterpreterGetOutputTensor(interp.get(), 0);
        if (TfLiteTensorNumDims(inTensor) != 3 || TfLiteTensorDim(inTensor, 0) != 1 ||
            TfLiteTensorDim(inTensor, 1) <= 0 || TfLiteTensorDim(inTensor, 2) != cfg.filterbank.num_channels ||
            TfLiteTensorType(inTensor) != kTfLiteInt8 || TfLiteTensorType(outTensor) != kTfLiteUInt8 ||
            TfLiteTensorByteSize(outTensor) != 1) {
            std::fprintf(stderr, "Expected a streaming INT8-input, UINT8-output wake model\n");
            return 1;
        }
        const int stride = TfLiteTensorDim(inTensor, 1);
        const int bins = TfLiteTensorDim(inTensor, 2);
        const TfLiteQuantizationParams inQ = TfLiteTensorQuantizationParams(inTensor);
        const TfLiteQuantizationParams outQ = TfLiteTensorQuantizationParams(outTensor);
        if (!reportedModel) {
            std::printf("Model=%s input=[1,%d,%d] type=%d scale=%.6f zp=%d outType=%d\n",
                        modelPath, stride, bins, int(TfLiteTensorType(inTensor)),
                        inQ.scale, inQ.zero_point, int(TfLiteTensorType(outTensor)));
            reportedModel = true;
        }
        FrontendState fe{};
        if (!FrontendPopulateState(&cfg, &fe, 16000)) {
            std::fprintf(stderr, "FrontendPopulateState failed\n");
            return 1;
        }

        std::vector<int8_t> featBuf(size_t(stride) * size_t(bins));
        int slicesReady = 0;
        float window[5] = {0, 0, 0, 0, 0};
        int wIdx = 0;
        float maxProb = 0.0f;
        float maxAvg = 0.0f;
        int invokes = 0;

        auto t0 = std::chrono::steady_clock::now();
        for (size_t off = 0; off + 160 <= pcm.size(); off += 160) {
            size_t samplesRead = 0;
            FrontendOutput fo = FrontendProcessSamples(&fe, pcm.data() + off, 160, &samplesRead);
            if (fo.size != size_t(bins)) continue;
            int8_t* dst = featBuf.data() + size_t(slicesReady) * size_t(bins);
            for (int i = 0; i < bins; ++i) {
                float scaled = (fo.values[i] * 0.0390625f) / inQ.scale + float(inQ.zero_point);
                int32_t q = int32_t(std::lround(scaled));
                dst[i] = static_cast<int8_t>(std::max<int32_t>(-128, std::min<int32_t>(127, q)));
            }
            if (++slicesReady == stride) {
                slicesReady = 0;
                TfLiteTensorCopyFromBuffer(inTensor, featBuf.data(), featBuf.size());
                if (TfLiteInterpreterInvoke(interp.get()) != kTfLiteOk) {
                    std::fprintf(stderr, "Invoke failed\n");
                    break;
                }
                uint8_t outU8 = 0;
                TfLiteTensorCopyToBuffer(outTensor, &outU8, 1);
                float prob = std::clamp((float(outU8) - float(outQ.zero_point)) * outQ.scale, 0.0f, 1.0f);
                window[wIdx] = prob;
                wIdx = (wIdx + 1) % 5;
                float avg = (window[0] + window[1] + window[2] + window[3] + window[4]) / 5.0f;
                if (prob > maxProb) maxProb = prob;
                if (avg > maxAvg) maxAvg = avg;
                invokes++;
            }
        }
        auto t1 = std::chrono::steady_clock::now();
        double elapsedMs = std::chrono::duration<double, std::milli>(t1 - t0).count();
        double audioSec = double(pcm.size()) / 16000.0;
        double rtf = (elapsedMs / 1000.0) / (audioSec > 0 ? audioSec : 1.0);
        std::printf("CLIP=%s dur=%.2fs invokes=%d elapsed=%.1fms RTF=%.4f maxProb=%.3f maxAvg5=%.3f\n",
                    argv[a], audioSec, invokes, elapsedMs, rtf, maxProb, maxAvg);
        FrontendFreeStateContents(&fe);
    }

    return 0;
}
