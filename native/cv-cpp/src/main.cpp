// CLI demo: classify a built-in synthetic open-palm hand and run the
// image pipeline on a synthetic test frame. Exits 0 on success.
#include "visionxr_cv.hpp"

#include <cmath>
#include <cstdio>
#include <vector>

int main() {
    visionxr::HandLandmarks open{};
    open[0] = {0.50f, 0.90f, 0.f};
    open[4] = {0.25f, 0.55f, 0.f};
    open[6] = {0.38f, 0.45f, 0.f}; open[8] = {0.35f, 0.20f, 0.f};
    open[9] = {0.50f, 0.50f, 0.f};
    open[10] = {0.49f, 0.42f, 0.f}; open[12] = {0.50f, 0.15f, 0.f};
    open[14] = {0.60f, 0.42f, 0.f}; open[16] = {0.65f, 0.20f, 0.f};
    open[18] = {0.70f, 0.48f, 0.f}; open[20] = {0.80f, 0.30f, 0.f};

    std::printf("synthetic hand -> gesture=%s pinch_ratio=%.3f\n",
                visionxr::gestureName(visionxr::classify(open)), visionxr::pinchRatio(open));

    // 8x8 RGB frame: black left half, white right half.
    std::vector<unsigned char> rgb(8 * 8 * 3, 0);
    for (int y = 0; y < 8; ++y)
        for (int x = 4; x < 8; ++x)
            for (int c = 0; c < 3; ++c) rgb[(y * 8 + x) * 3 + c] = 255;
    auto gray = visionxr::toGrayscale(rgb.data(), 8, 8);
    auto blurred = gray;
    visionxr::boxBlur(blurred, 8, 8, 1);
    auto mag = visionxr::sobelMagnitude(blurred, 8, 8);
    double edgeSum = 0.0;
    for (float v : mag) edgeSum += v;
    std::printf("test frame -> gray[0]=%d gray[7]=%d sobel_sum=%.1f motion_vs_self=%.3f\n",
                gray[0], gray[7], edgeSum, visionxr::motionScore(gray, gray));
    return 0;
}
