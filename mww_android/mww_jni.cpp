#include <jni.h>
#include <algorithm>
#include <cmath>
#include <cstdint>
#include <cstring>
#include <string>
#include <vector>

#include "tensorflow/lite/experimental/microfrontend/lib/frontend.h"
#include "tensorflow/lite/experimental/microfrontend/lib/frontend_util.h"
#include "tflite/c/c_api.h"
#include "tflite/c/c_api_experimental.h"

namespace {

struct MwwSession {
    TfLiteModel* model = nullptr;
    TfLiteInterpreter* interp = nullptr;
    TfLiteTensor* inTensor = nullptr;
    const TfLiteTensor* outTensor = nullptr;
    int stride = 3;
    int bins = 40;
    float inScale = 0.101961f;
    int32_t inZeroPoint = -128;
    float outScale = 1.0f / 256.0f;
    int32_t outZeroPoint = 0;
    TfLiteType outType = kTfLiteUInt8;

    FrontendConfig feCfg{};
    FrontendState feState{};
    bool feInit = false;

    std::vector<int16_t> pcmRemainder;
    std::vector<int8_t> featBuf;
    int slicesReady = 0;
    int64_t totalSamplesProcessed = 0;

    std::vector<float> probWindow;
    int windowIdx = 0;
    int windowCount = 0;

    ~MwwSession() {
        if (feInit) FrontendFreeStateContents(&feState);
        if (interp) TfLiteInterpreterDelete(interp);
        if (model) TfLiteModelDelete(model);
    }

    bool initFrontend() {
        if (feInit) {
            FrontendFreeStateContents(&feState);
            feInit = false;
        }
        FrontendFillConfigWithDefaults(&feCfg);
        feCfg.window.size_ms = 30;
        feCfg.window.step_size_ms = 10;
        feCfg.filterbank.num_channels = 40;
        feCfg.filterbank.lower_band_limit = 125.0f;
        feCfg.filterbank.upper_band_limit = 7500.0f;
        feCfg.noise_reduction.smoothing_bits = 10;
        feCfg.noise_reduction.even_smoothing = 0.025f;
        feCfg.noise_reduction.odd_smoothing = 0.06f;
        feCfg.noise_reduction.min_signal_remaining = 0.05f;
        feCfg.pcan_gain_control.enable_pcan = 1;
        feCfg.pcan_gain_control.strength = 0.95f;
        feCfg.pcan_gain_control.offset = 80.0f;
        feCfg.pcan_gain_control.gain_bits = 21;
        feCfg.log_scale.enable_log = 1;
        feCfg.log_scale.scale_shift = 6;
        feInit = FrontendPopulateState(&feCfg, &feState, 16000) != 0;
        return feInit;
    }

    /** Soft reset: clears streaming model state & sliding window while keeping PCAN warm. */
    void resetModelStateOnly() {
        if (interp) TfLiteInterpreterResetVariableTensors(interp);
        slicesReady = 0;
        std::fill(probWindow.begin(), probWindow.end(), 0.0f);
        windowIdx = 0;
        windowCount = 0;
    }

    /** Hard reset on real audio discontinuity: resets both PCAN frontend and model state. */
    void resetAll() {
        resetModelStateOnly();
        initFrontend();
        pcmRemainder.clear();
    }

    float decodeOutputProb() const {
        if (!outTensor) return 0.0f;
        float val = 0.0f;
        if (outType == kTfLiteUInt8) {
            uint8_t raw = 0;
            TfLiteTensorCopyToBuffer(outTensor, &raw, 1);
            val = (float(raw) - float(outZeroPoint)) * outScale;
        } else if (outType == kTfLiteInt8) {
            int8_t raw = 0;
            TfLiteTensorCopyToBuffer(outTensor, &raw, 1);
            val = (float(raw) - float(outZeroPoint)) * outScale;
        } else if (outType == kTfLiteFloat32) {
            TfLiteTensorCopyToBuffer(outTensor, &val, sizeof(float));
        }
        return std::max(0.0f, std::min(1.0f, val));
    }

    /**
     * Feeds PCM16 samples and writes:
     *   maxProbOut          - peak single-step probability in this chunk
     *   peakAvgSampleOffset - exact sample offset within this chunk where peak sliding-window avg occurred
     * Returns peak sliding-window average probability in this chunk.
     */
    float feedPcm16(const int16_t* samples, size_t count, float& maxProbOut, int32_t& peakAvgSampleOffset) {
        maxProbOut = 0.0f;
        peakAvgSampleOffset = int32_t(count);
        float maxAvg = 0.0f;
        if (!feInit || !interp) return 0.0f;

        size_t priorRem = pcmRemainder.size();
        pcmRemainder.insert(pcmRemainder.end(), samples, samples + count);
        size_t pos = 0;
        while (pos + 160 <= pcmRemainder.size()) {
            size_t samplesRead = 0;
            FrontendOutput fo = FrontendProcessSamples(&feState, pcmRemainder.data() + pos, 160, &samplesRead);
            pos += 160;
            totalSamplesProcessed += 160;
            if (fo.size != size_t(bins)) continue;

            int8_t* dst = featBuf.data() + size_t(slicesReady) * size_t(bins);
            for (int i = 0; i < bins; ++i) {
                float scaled = (fo.values[i] * 0.0390625f) / inScale + float(inZeroPoint);
                int32_t q = int32_t(std::lround(scaled));
                dst[i] = static_cast<int8_t>(std::max<int32_t>(-128, std::min<int32_t>(127, q)));
            }
            if (++slicesReady == stride) {
                slicesReady = 0;
                TfLiteTensorCopyFromBuffer(inTensor, featBuf.data(), featBuf.size());
                if (TfLiteInterpreterInvoke(interp) != kTfLiteOk) continue;
                float prob = decodeOutputProb();
                if (prob > maxProbOut) maxProbOut = prob;
                if (!probWindow.empty()) {
                    probWindow[windowIdx] = prob;
                    windowIdx = (windowIdx + 1) % int(probWindow.size());
                    if (windowCount < int(probWindow.size())) windowCount++;
                    float sum = 0.0f;
                    for (float v : probWindow) sum += v;
                    float avg = sum / float(probWindow.size());
                    if (avg >= maxAvg) {
                        maxAvg = avg;
                        int64_t rel = int64_t(pos) - int64_t(priorRem);
                        peakAvgSampleOffset = int32_t(std::max<int64_t>(0, std::min<int64_t>(int64_t(count), rel)));
                    }
                }
            }
        }
        if (pos > 0) {
            pcmRemainder.erase(pcmRemainder.begin(), pcmRemainder.begin() + pos);
        }
        return maxAvg;
    }
};

}  // namespace

extern "C" {

JNIEXPORT jlong JNICALL Java_local_tvvoice_MicroWakeNative_nativeCreate(
        JNIEnv* env, jclass, jstring jModelPath, jint slidingWindowSize) {
    if (!jModelPath) return 0;
    const char* path = env->GetStringUTFChars(jModelPath, nullptr);
    auto* sess = new MwwSession();
    sess->model = TfLiteModelCreateFromFile(path);
    env->ReleaseStringUTFChars(jModelPath, path);
    if (!sess->model) {
        delete sess;
        return 0;
    }
    TfLiteInterpreterOptions* opts = TfLiteInterpreterOptionsCreate();
    TfLiteInterpreterOptionsSetNumThreads(opts, 1);
    sess->interp = TfLiteInterpreterCreate(sess->model, opts);
    TfLiteInterpreterOptionsDelete(opts);
    if (!sess->interp || TfLiteInterpreterAllocateTensors(sess->interp) != kTfLiteOk) {
        delete sess;
        return 0;
    }
    sess->inTensor = TfLiteInterpreterGetInputTensor(sess->interp, 0);
    sess->outTensor = TfLiteInterpreterGetOutputTensor(sess->interp, 0);
    if (!sess->inTensor || !sess->outTensor || TfLiteTensorNumDims(sess->inTensor) < 3) {
        delete sess;
        return 0;
    }
    sess->stride = std::max(1, int(TfLiteTensorDim(sess->inTensor, 1)));
    sess->bins = std::max(1, int(TfLiteTensorDim(sess->inTensor, 2)));
    TfLiteQuantizationParams iq = TfLiteTensorQuantizationParams(sess->inTensor);
    if (iq.scale > 0.0f) {
        sess->inScale = iq.scale;
        sess->inZeroPoint = iq.zero_point;
    }
    sess->outType = TfLiteTensorType(sess->outTensor);
    TfLiteQuantizationParams oq = TfLiteTensorQuantizationParams(sess->outTensor);
    if (oq.scale > 0.0f) {
        sess->outScale = oq.scale;
        sess->outZeroPoint = oq.zero_point;
    }
    sess->featBuf.resize(size_t(sess->stride) * size_t(sess->bins));
    sess->probWindow.assign(size_t(std::max(1, int(slidingWindowSize))), 0.0f);
    if (!sess->initFrontend()) {
        delete sess;
        return 0;
    }
    return reinterpret_cast<jlong>(sess);
}

JNIEXPORT jfloat JNICALL Java_local_tvvoice_MicroWakeNative_nativeFeed(
        JNIEnv* env, jclass, jlong handle, jbyteArray jPcm, jint offset, jint length,
        jfloatArray jOutMaxProb, jintArray jOutSampleOffset) {
    auto* sess = reinterpret_cast<MwwSession*>(handle);
    if (!sess || !jPcm || length <= 1) return 0.0f;
    jsize arrLen = env->GetArrayLength(jPcm);
    if (offset < 0 || length < 0 || offset + length > arrLen) return 0.0f;
    int numSamples = length / 2;
    std::vector<int16_t> samples(static_cast<size_t>(numSamples));
    env->GetByteArrayRegion(jPcm, offset, numSamples * 2, reinterpret_cast<jbyte*>(samples.data()));
    float maxProb = 0.0f;
    int32_t sampleOff = numSamples;
    float maxAvg = sess->feedPcm16(samples.data(), samples.size(), maxProb, sampleOff);
    if (jOutMaxProb && env->GetArrayLength(jOutMaxProb) >= 1) {
        env->SetFloatArrayRegion(jOutMaxProb, 0, 1, &maxProb);
    }
    if (jOutSampleOffset && env->GetArrayLength(jOutSampleOffset) >= 1) {
        jint val = static_cast<jint>(sampleOff);
        env->SetIntArrayRegion(jOutSampleOffset, 0, 1, &val);
    }
    return maxAvg;
}

JNIEXPORT void JNICALL Java_local_tvvoice_MicroWakeNative_nativeReset(JNIEnv*, jclass, jlong handle) {
    auto* sess = reinterpret_cast<MwwSession*>(handle);
    if (sess) sess->resetAll();
}

JNIEXPORT void JNICALL Java_local_tvvoice_MicroWakeNative_nativeResetModelOnly(JNIEnv*, jclass, jlong handle) {
    auto* sess = reinterpret_cast<MwwSession*>(handle);
    if (sess) sess->resetModelStateOnly();
}

JNIEXPORT void JNICALL Java_local_tvvoice_MicroWakeNative_nativeClose(JNIEnv*, jclass, jlong handle) {
    auto* sess = reinterpret_cast<MwwSession*>(handle);
    delete sess;
}

}  // extern "C"
