// JNI bridge used by the Kotlin Android app (CvNative.kt).
// Landmarks cross the boundary as a FloatArray of 63 values (21 x (x,y,z)).
#include "visionxr_cv.hpp"

#include <cmath>
#include <cstdint>
#include <jni.h>
#include <limits>
#include <vector>

namespace {

constexpr int64_t kMaxJniPixels = 64LL * 1024LL * 1024LL;

float safeFloat(jfloat v) {
    return std::isfinite(v) ? static_cast<float>(v) : 0.f;
}

visionxr::HandLandmarks fromJFloats(JNIEnv* env, jfloatArray arr) {
    visionxr::HandLandmarks hand{};
    if (arr == nullptr) return hand;
    jsize len = env->GetArrayLength(arr);
    if (len < 63) return hand;
    std::vector<jfloat> buf(63);
    env->GetFloatArrayRegion(arr, 0, 63, buf.data());
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
        return hand;
    }
    for (int i = 0; i < 21; ++i) {
        hand[i] = {safeFloat(buf[i * 3]), safeFloat(buf[i * 3 + 1]), safeFloat(buf[i * 3 + 2])};
    }
    return hand;
}

} // namespace

extern "C" {

JNIEXPORT jfloat JNICALL
Java_com_visionxr_cv_CvNative_nativePinchRatio(JNIEnv* env, jclass /*clazz*/, jfloatArray landmarks) {
    return static_cast<jfloat>(visionxr::pinchRatio(fromJFloats(env, landmarks)));
}

JNIEXPORT jint JNICALL
Java_com_visionxr_cv_CvNative_nativeClassify(JNIEnv* env, jclass /*clazz*/, jfloatArray landmarks) {
    return static_cast<jint>(visionxr::classify(fromJFloats(env, landmarks)));
}

JNIEXPORT jbyteArray JNICALL
Java_com_visionxr_cv_CvNative_nativeGrayscale(JNIEnv* env, jclass /*clazz*/,
                                              jbyteArray rgb, jint width, jint height) {
    if (rgb == nullptr || width <= 0 || height <= 0) return nullptr;
    const int64_t pixels = static_cast<int64_t>(width) * static_cast<int64_t>(height);
    if (pixels <= 0 || pixels > kMaxJniPixels) return nullptr;
    const int64_t requiredBytes = pixels * 3LL;
    if (requiredBytes > std::numeric_limits<jsize>::max()) return nullptr;
    jsize len = env->GetArrayLength(rgb);
    // Contract check: the C++ core reads width*height*3 bytes without signed 32-bit overflow.
    if (static_cast<int64_t>(len) < requiredBytes) return nullptr;
    std::vector<jbyte> buf(static_cast<std::size_t>(requiredBytes));
    env->GetByteArrayRegion(rgb, 0, static_cast<jsize>(requiredBytes), buf.data());
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
        return nullptr;
    }
    auto gray = visionxr::toGrayscale(reinterpret_cast<const unsigned char*>(buf.data()), width, height);
    if (gray.empty()) return nullptr;
    jbyteArray out = env->NewByteArray(static_cast<jsize>(gray.size()));
    if (out != nullptr) {
        env->SetByteArrayRegion(out, 0, static_cast<jsize>(gray.size()),
                                reinterpret_cast<const jbyte*>(gray.data()));
    }
    return out;
}

} // extern "C"
