// JNI bridge used by the Kotlin Android app (CvNative.kt).
// Landmarks cross the boundary as a FloatArray of 63 values (21 x (x,y,z)).
#include "visionxr_cv.hpp"

#include <jni.h>

namespace {

visionxr::HandLandmarks fromJFloats(JNIEnv* env, jfloatArray arr) {
    visionxr::HandLandmarks hand{};
    if (arr == nullptr) return hand;
    jsize len = env->GetArrayLength(arr);
    if (len < 63) return hand;
    std::vector<jfloat> buf(63);
    env->GetFloatArrayRegion(arr, 0, 63, buf.data());
    for (int i = 0; i < 21; ++i) {
        hand[i] = {buf[i * 3], buf[i * 3 + 1], buf[i * 3 + 2]};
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
    jsize len = env->GetArrayLength(rgb);
    // Contract check: the C++ core reads width*height*3 bytes; a caller that
    // passes fewer than that would read the Java array's tail as zeros.
    if (len < static_cast<jsize>(width) * static_cast<jsize>(height) * 3) return nullptr;
    std::vector<jbyte> buf(static_cast<std::size_t>(len));
    env->GetByteArrayRegion(rgb, 0, len, buf.data());
    auto gray = visionxr::toGrayscale(reinterpret_cast<const unsigned char*>(buf.data()), width, height);
    jbyteArray out = env->NewByteArray(static_cast<jsize>(gray.size()));
    if (out != nullptr) {
        env->SetByteArrayRegion(out, 0, static_cast<jsize>(gray.size()),
                                reinterpret_cast<const jbyte*>(gray.data()));
    }
    return out;
}

} // extern "C"
