// Dependency-free assert tests: run via `ctest` or the exe directly.
#include "visionxr_cv.hpp"

#include <cmath>
#include <cstdio>
#include <limits>

static int failures = 0;
#define CHECK(cond, msg)                                       \
    do {                                                       \
        if (!(cond)) {                                         \
            std::printf("FAIL: %s (line %d)\n", msg, __LINE__); \
            ++failures;                                        \
        }                                                      \
    } while (0)

static visionxr::HandLandmarks baseHand() {
    // Wrist at (0.5, 0.9); all other points filled per-gesture below.
    visionxr::HandLandmarks h{};
    h[0] = {0.50f, 0.90f, 0.f};
    h[9] = {0.50f, 0.50f, 0.f}; // dist(0,9) = 0.40
    return h;
}

int main() {
    // ---- grayscale: pure red/green/blue/white
    const unsigned char rgb[] = {255, 0, 0, 0, 255, 0, 0, 0, 255, 255, 255, 255};
    auto gray = visionxr::toGrayscale(rgb, 4, 1);
    CHECK(gray[0] == 76, "red -> 76");
    CHECK(gray[1] == 150, "green -> 150");
    CHECK(gray[2] == 29, "blue -> 29");
    CHECK(gray[3] == 255, "white -> 255");

    // ---- box blur spreads an impulse and lowers the peak
    std::vector<unsigned char> img(9, 0);
    img[4] = 255;
    visionxr::boxBlur(img, 3, 3, 1);
    CHECK(img[4] < 255 && img[4] > 0, "blur lowers centre peak");
    CHECK(img[0] > 0, "blur spreads impulse to corner");

    // ---- Sobel: zero on flat area, strong on a vertical edge
    std::vector<unsigned char> edge(25, 0);
    for (int y = 0; y < 5; ++y)
        for (int x = 2; x < 5; ++x) edge[y * 5 + x] = 255;
    auto mag = visionxr::sobelMagnitude(edge, 5, 5);
    CHECK(mag[2 * 5 + 0] < 1.f, "sobel flat on left");
    CHECK(mag[2 * 5 + 2] > 100.f, "sobel strong at edge");

    // ---- motion score
    std::vector<unsigned char> a(4, 10), b(4, 10), c(4, 245);
    CHECK(visionxr::motionScore(a, b) == 0.0, "identical frames -> 0 motion");
    CHECK(visionxr::motionScore(a, c) > 0.9, "opposite frames -> ~1 motion");

    // ---- size-guard regressions: a too-small buffer must not read OOB
    {
        std::vector<unsigned char> small(4, 200);
        auto m = visionxr::sobelMagnitude(small, 5, 5); // 4 bytes for a 5x5 image
        CHECK(m.size() == 4, "sobel keeps output size on size mismatch");
        CHECK(m[0] == 0.f && m[3] == 0.f, "sobel returns zeros on size mismatch");
        auto g = visionxr::toGrayscale(nullptr, 4, 1);
        CHECK(g.empty(), "grayscale null input -> empty");
        auto g0 = visionxr::toGrayscale(rgb, 0, 5);
        CHECK(g0.empty(), "grayscale zero width -> empty");
    }

    // ---- open palm: all fingers extended, thumb far from index tip
    {
        auto h = baseHand();
        h[4] = {0.25f, 0.55f, 0.f};
        h[6] = {0.38f, 0.45f, 0.f}; h[8] = {0.35f, 0.20f, 0.f};
        h[10] = {0.49f, 0.42f, 0.f}; h[12] = {0.50f, 0.15f, 0.f};
        h[14] = {0.60f, 0.42f, 0.f}; h[16] = {0.65f, 0.20f, 0.f};
        h[18] = {0.70f, 0.48f, 0.f}; h[20] = {0.80f, 0.30f, 0.f};
        CHECK(visionxr::classify(h) == visionxr::Gesture::OpenPalm, "open palm classified");
        CHECK(visionxr::pinchRatio(h) > 0.60, "open palm pinch ratio > 0.60");
    }

    // ---- fist: every tip closer to the wrist than its joint
    {
        auto h = baseHand();
        h[4] = {0.38f, 0.60f, 0.f};
        h[6] = {0.38f, 0.38f, 0.f}; h[8] = {0.40f, 0.45f, 0.f};
        h[10] = {0.49f, 0.35f, 0.f}; h[12] = {0.48f, 0.42f, 0.f};
        h[14] = {0.60f, 0.35f, 0.f}; h[16] = {0.56f, 0.42f, 0.f};
        h[18] = {0.70f, 0.38f, 0.f}; h[20] = {0.64f, 0.45f, 0.f};
        CHECK(visionxr::classify(h) == visionxr::Gesture::Fist, "fist classified");
    }

    // ---- pinch: thumb tip touches index tip
    {
        auto h = baseHand();
        h[4] = {0.36f, 0.22f, 0.f};
        h[6] = {0.38f, 0.45f, 0.f}; h[8] = {0.35f, 0.20f, 0.f};
        h[10] = {0.49f, 0.42f, 0.f}; h[12] = {0.50f, 0.40f, 0.f};
        h[14] = {0.60f, 0.42f, 0.f}; h[16] = {0.65f, 0.40f, 0.f};
        h[18] = {0.70f, 0.48f, 0.f}; h[20] = {0.72f, 0.45f, 0.f};
        CHECK(visionxr::pinchRatio(h) < 0.33, "pinch ratio < 0.33");
        CHECK(visionxr::classify(h) == visionxr::Gesture::Pinch, "pinch classified");
    }

    // ---- pointing: index extended, middle/ring folded, thumb away
    {
        auto h = baseHand();
        h[4] = {0.20f, 0.60f, 0.f};
        h[6] = {0.50f, 0.45f, 0.f}; h[8] = {0.50f, 0.10f, 0.f};
        h[10] = {0.52f, 0.48f, 0.f}; h[12] = {0.55f, 0.50f, 0.f};
        h[14] = {0.60f, 0.48f, 0.f}; h[16] = {0.62f, 0.52f, 0.f};
        h[18] = {0.68f, 0.50f, 0.f}; h[20] = {0.70f, 0.55f, 0.f};
        CHECK(visionxr::classify(h) == visionxr::Gesture::Pointing, "pointing classified");
    }

    // ---- none: fingertips exactly on their joints, thumb mid-distance
    {
        auto h = baseHand();
        h[4] = {0.42f, 0.30f, 0.f}; // dist to index tip (0.40,0.45) ~0.15 -> ratio ~0.38
        h[6] = {0.40f, 0.45f, 0.f}; h[8] = {0.40f, 0.45f, 0.f};
        h[10] = {0.49f, 0.42f, 0.f}; h[12] = {0.49f, 0.42f, 0.f};
        h[14] = {0.60f, 0.42f, 0.f}; h[16] = {0.60f, 0.42f, 0.f};
        h[18] = {0.70f, 0.48f, 0.f}; h[20] = {0.70f, 0.48f, 0.f};
        const double r = visionxr::pinchRatio(h);
        CHECK(r > 0.33 && r < 0.60, "none-case pinch ratio between thresholds");
        CHECK(visionxr::classify(h) == visionxr::Gesture::None, "ambiguous hand -> none");
    }

    // ---- One-Euro: constant input converges to the value
    {
        visionxr::OneEuroFilter f;
        double v = 0.0;
        for (int i = 0; i < 200; ++i) v = f.filter(0.75, 1.0 / 60.0);
        CHECK(std::abs(v - 0.75) < 1e-6, "one-euro converges on constant input");
    }

    // ---- smoother: first frame passes through unchanged (initialised)
    {
        auto h = baseHand();
        visionxr::LandmarkSmoother s;
        auto out = s.smooth(h, 1.0 / 60.0);
        CHECK(std::abs(out[0].x - h[0].x) < 1e-6f, "smoother first frame passthrough");
        s.reset();
        auto out2 = s.smooth(h, 1.0 / 60.0);
        CHECK(std::abs(out2[0].x - h[0].x) < 1e-6f, "smoother reset passthrough");
    }

    // ---- safety regressions: boxBlur mismatch, grayscale overflow, NaN filter
    {
        std::vector<unsigned char> tiny(4, 128);
        visionxr::boxBlur(tiny, 10, 10, 1);
        CHECK(tiny.size() == 4 && tiny[0] == 128, "boxBlur ignores undersized buffer");
        auto huge = visionxr::toGrayscale(rgb, 50000, 50000);
        CHECK(huge.empty(), "grayscale rejects overflow dimensions");
        visionxr::OneEuroFilter nf;
        CHECK(std::isfinite(nf.filter(std::numeric_limits<double>::quiet_NaN(), 1.0 / 60.0)), "filter guards NaN init");
        double v = nf.filter(0.5, 1.0 / 60.0);
        double v2 = nf.filter(std::numeric_limits<double>::quiet_NaN(), 1.0 / 60.0);
        CHECK(std::abs(v2 - v) < 1e-9, "filter holds last good value on NaN");
    }

    if (failures == 0) std::printf("ALL C++ CV TESTS PASSED\n");
    return failures == 0 ? 0 : 1;
}
