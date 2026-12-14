// Opt-in CPU bridge only. No OrtEnvironment Java binding or process shutdown hooks.
#include <jni.h>
#include <memory>
#include <vector>
#include <stdexcept>
#include "onnxruntime_cxx_api.h"

namespace {
struct Owner {
    // Reverse destruction order is intentional: session, options, environment.
    Ort::Env env{ORT_LOGGING_LEVEL_WARNING, "daily_bge"};
    Ort::SessionOptions options;
    Ort::Session session{nullptr};

    Owner(const void* bytes, size_t length) {
        options.SetIntraOpNumThreads(1).SetInterOpNumThreads(1);
        session = Ort::Session(env, bytes, length, options);
    }
};

void fail(JNIEnv* j) {
    if (!j->ExceptionCheck()) j->ThrowNew(j->FindClass("java/lang/IllegalStateException"), "Offline encoder failed");
}
} // namespace

#define BGE_METHOD(name) Java_com_dailysatori_service_assistant_BgeNative_##name

extern "C" JNIEXPORT jlong JNICALL BGE_METHOD(create)(JNIEnv* j, jobject self, jobject dir) {
    constexpr size_t length = 23903394;
    try {
        auto fill = j->GetMethodID(j->GetObjectClass(self), "fillWeights", "(Ljava/io/File;Ljava/nio/ByteBuffer;)V");
        if (!fill) return 0;
        std::unique_ptr<unsigned char[]> bytes(new unsigned char[length]);
        jobject buffer = j->NewDirectByteBuffer(bytes.get(), length);
        if (!buffer) { fail(j); return 0; }
        j->CallVoidMethod(self, fill, dir, buffer);
        j->DeleteLocalRef(buffer);
        if (j->ExceptionCheck()) return 0;
        // The default ONNX loader copies the model. Never enable zero-copy ORT-format loading here.
        return reinterpret_cast<jlong>(new Owner(bytes.get(), length));
    } catch (...) { fail(j); return 0; }
}

extern "C" JNIEXPORT void JNICALL BGE_METHOD(release)(JNIEnv*, jobject, jlong handle) {
    delete reinterpret_cast<Owner*>(handle);
}

extern "C" JNIEXPORT jfloatArray JNICALL BGE_METHOD(infer)(JNIEnv* j, jobject, jlong handle, jlongArray input) {
    try {
        const auto n = input ? j->GetArrayLength(input) : 0;
        if (!handle || n < 2 || n > 512) throw std::invalid_argument("input");
        auto& owner = *reinterpret_cast<Owner*>(handle);
        std::vector<jlong> ids(n), mask(n, 1), types(n);
        j->GetLongArrayRegion(input, 0, n, ids.data());
        if (j->ExceptionCheck()) return nullptr;
        int64_t shape[] = {1, n};
        auto cpu = Ort::MemoryInfo::CreateCpu(OrtArenaAllocator, OrtMemTypeDefault);
        auto tensor = [&](auto& values) {
            return Ort::Value::CreateTensor(cpu, values.data(), n * sizeof(jlong), shape, 2,
                                            ONNX_TENSOR_ELEMENT_DATA_TYPE_INT64);
        };
        Ort::Value values[] = {tensor(ids), tensor(mask), tensor(types)};
        const char* names[] = {"input_ids", "attention_mask", "token_type_ids"};
        const char* outputs[] = {"last_hidden_state"};
        auto states = owner.session.Run(Ort::RunOptions{nullptr}, names, values, 3, outputs, 1);
        if (states[0].GetTensorTypeAndShapeInfo().GetShape() != std::vector<int64_t>{1, n, 512})
            throw std::runtime_error("shape");
        auto result = j->NewFloatArray(512);
        if (result) j->SetFloatArrayRegion(result, 0, 512, states[0].GetTensorData<float>());
        return result;
    } catch (...) { fail(j); return nullptr; }
}
