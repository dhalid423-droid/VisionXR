#pragma once

// VisionXR - native CV core (C++17, no external dependencies).
//
// Ported from the original single-file web app:
//   * hand-gesture maths in handle()  -> classify(), pinchRatio()
//   * cursor smoothing in handle()    -> OneEuroFilter / LandmarkSmoother
//   * image ops the web version got for free from MediaPipe/OpenCV-in-browser
//     are implemented here directly so the Android (JNI) path does not need
//     a JS/WASM runtime: grayscale, box blur, Sobel edges, frame differencing.
//
// Landmark layout is MediaPipe HandLandmarker: 21 points,
// 0=wrist, 4=thumb tip, 8=index tip, 9=middle-finger MCP, 20=pinky tip.

#include <array>
#include <cstddef>
#include <vector>

namespace visionxr {

struct Landmark {
    float x = 0.f;
    float y = 0.f;
    float z = 0.f;
};

using HandLandmarks = std::array<Landmark, 21>;

// ---------------------------------------------------------------- image ops
// Grayscale images are row-major, one byte per pixel.

std::vector<unsigned char> toGrayscale(const unsigned char* rgb, int width, int height);
void boxBlur(std::vector<unsigned char>& gray, int width, int height, int radius = 1);
std::vector<float> sobelMagnitude(const std::vector<unsigned char>& gray, int width, int height);
double motionScore(const std::vector<unsigned char>& a, const std::vector<unsigned char>& b);

// ------------------------------------------------------------- gesture maths
double dist2d(const Landmark& a, const Landmark& b);
// dist(thumb tip, index tip) / dist(wrist, middle MCP). Original thresholds:
// pinch starts < 0.33, ends > 0.50 (handle()); two-hand pinch < 0.36.
double pinchRatio(const HandLandmarks& hand);

enum class Gesture : int {
    None = 0,
    Pinch = 1,
    Pointing = 2,
    OpenPalm = 3,
    Fist = 4,
};

// Single-label classification. Precedence: Fist > OpenPalm > Pointing > Pinch.
// Thresholds are the original app's: finger extended when
// dist(wrist,tip) > dist(wrist,joint) * 1.12; pointing needs pinchRatio > 0.42;
// open palm needs pinchRatio > 0.60 with all four fingers extended.
Gesture classify(const HandLandmarks& hand);
bool fingerExtended(const HandLandmarks& hand, int tip, int pip);
bool isFist(const HandLandmarks& hand);
bool isOpenPalm(const HandLandmarks& hand);
bool isPointing(const HandLandmarks& hand);
const char* gestureName(Gesture g);

// ---------------------------------------------------------------- smoothing
// One-Euro filter (Casiez et al.): low lag when moving fast, steady when
// still. Replaces the original's fixed lerp (k = 0.40 / 0.55).
class OneEuroFilter {
public:
    OneEuroFilter(double minCutoff = 1.0, double beta = 0.007, double dCutoff = 1.0)
        : minCutoff_(minCutoff), beta_(beta), dCutoff_(dCutoff) {}
    double filter(double x, double dtSeconds);
    void reset() { initialized_ = false; }

private:
    double alpha(double cutoff, double dt) const;
    double minCutoff_, beta_, dCutoff_;
    double xPrev_ = 0.0, dxPrev_ = 0.0;
    bool initialized_ = false;
};

class LandmarkSmoother {
public:
    LandmarkSmoother() = default;
    HandLandmarks smooth(const HandLandmarks& hand, double dtSeconds);
    void reset();

private:
    std::array<OneEuroFilter, 21> fx_, fy_;
};

} // namespace visionxr
