#include "visionxr_cv.hpp"

#include <algorithm>
#include <cmath>
#include <cstdint>
#include <limits>

namespace visionxr {

namespace {
// Guard against absurd dimensions overflowing size_t or allocating gigabytes.
constexpr std::size_t kMaxImagePixels = 64u * 1024u * 1024u;

bool validDimensions(int width, int height, std::size_t& outPixels) {
    if (width <= 0 || height <= 0) return false;
    const auto w = static_cast<std::size_t>(width);
    const auto h = static_cast<std::size_t>(height);
    if (w > kMaxImagePixels / h) return false;
    outPixels = w * h;
    return true;
}
} // namespace

// ---------------------------------------------------------------- image ops

std::vector<unsigned char> toGrayscale(const unsigned char* rgb, int width, int height) {
    std::size_t n = 0;
    if (rgb == nullptr || !validDimensions(width, height, n)) return {};
    std::vector<unsigned char> gray(n);
    for (std::size_t i = 0; i < n; ++i) {
        const double r = rgb[i * 3], g = rgb[i * 3 + 1], b = rgb[i * 3 + 2];
        gray[i] = static_cast<unsigned char>(std::lround(0.299 * r + 0.587 * g + 0.114 * b));
    }
    return gray;
}

void boxBlur(std::vector<unsigned char>& gray, int width, int height, int radius) {
    std::size_t n = 0;
    if (radius <= 0 || !validDimensions(width, height, n) || gray.size() < n) return;
    const int clampedRadius = std::min(radius, 64);
    const std::vector<unsigned char> src = gray;
    const int window = 2 * clampedRadius + 1;
    const double norm = 1.0 / (window * window);
    for (int y = 0; y < height; ++y) {
        for (int x = 0; x < width; ++x) {
            double sum = 0.0;
            for (int dy = -clampedRadius; dy <= clampedRadius; ++dy) {
                const int yy = std::clamp(y + dy, 0, height - 1);
                for (int dx = -clampedRadius; dx <= clampedRadius; ++dx) {
                    const int xx = std::clamp(x + dx, 0, width - 1);
                    sum += src[static_cast<std::size_t>(yy) * width + xx];
                }
            }
            gray[static_cast<std::size_t>(y) * width + x] =
                static_cast<unsigned char>(std::lround(sum * norm));
        }
    }
}

std::vector<float> sobelMagnitude(const std::vector<unsigned char>& gray, int width, int height) {
    // Guard: callers pass width/height from the image they built `gray` for,
    // but a mismatch would read out of bounds here (every access goes through
    // `at` which clamps only the coordinates, not the buffer length).
    std::size_t n = 0;
    if (!validDimensions(width, height, n) || gray.size() < n) {
        return std::vector<float>(gray.size(), 0.f);
    }
    std::vector<float> mag(gray.size(), 0.f);
    auto at = [&](int x, int y) {
        x = std::clamp(x, 0, width - 1);
        y = std::clamp(y, 0, height - 1);
        return static_cast<double>(gray[static_cast<std::size_t>(y) * width + x]);
    };
    for (int y = 0; y < height; ++y) {
        for (int x = 0; x < width; ++x) {
            const double gx = -at(x - 1, y - 1) - 2 * at(x - 1, y) - at(x - 1, y + 1) +
                              at(x + 1, y - 1) + 2 * at(x + 1, y) + at(x + 1, y + 1);
            const double gy = -at(x - 1, y - 1) - 2 * at(x, y - 1) - at(x + 1, y - 1) +
                              at(x - 1, y + 1) + 2 * at(x, y + 1) + at(x + 1, y + 1);
            mag[static_cast<std::size_t>(y) * width + x] =
                static_cast<float>(std::sqrt(gx * gx + gy * gy));
        }
    }
    return mag;
}

double motionScore(const std::vector<unsigned char>& a, const std::vector<unsigned char>& b) {
    if (a.empty() || a.size() != b.size()) return 0.0;
    double sum = 0.0;
    for (std::size_t i = 0; i < a.size(); ++i) sum += std::abs(static_cast<int>(a[i]) - b[i]);
    return (sum / static_cast<double>(a.size())) / 255.0;
}

// ------------------------------------------------------------- gesture maths

double dist2d(const Landmark& a, const Landmark& b) {
    const double dx = a.x - b.x, dy = a.y - b.y;
    return std::sqrt(dx * dx + dy * dy);
}

double pinchRatio(const HandLandmarks& hand) {
    const double size = dist2d(hand[0], hand[9]);
    if (size <= 1e-9) return 0.0;
    return dist2d(hand[4], hand[8]) / size;
}

bool fingerExtended(const HandLandmarks& hand, int tip, int pip) {
    return dist2d(hand[0], hand[tip]) > dist2d(hand[0], hand[pip]) * 1.12;
}

bool isFist(const HandLandmarks& hand) {
    static constexpr int kFingers[4][2] = {{8, 6}, {12, 10}, {16, 14}, {20, 18}};
    for (const auto& f : kFingers) {
        if (!(dist2d(hand[0], hand[f[0]]) < dist2d(hand[0], hand[f[1]]) * 1.0)) return false;
    }
    return true;
}

bool isOpenPalm(const HandLandmarks& hand) {
    static constexpr int kFingers[4][2] = {{8, 6}, {12, 10}, {16, 14}, {20, 18}};
    if (pinchRatio(hand) <= 0.60) return false;
    for (const auto& f : kFingers) {
        if (!fingerExtended(hand, f[0], f[1])) return false;
    }
    return true;
}

bool isPointing(const HandLandmarks& hand) {
    return fingerExtended(hand, 8, 6) && !fingerExtended(hand, 12, 10) &&
           !fingerExtended(hand, 16, 14) && pinchRatio(hand) > 0.42;
}

Gesture classify(const HandLandmarks& hand) {
    if (isFist(hand)) return Gesture::Fist;
    if (isOpenPalm(hand)) return Gesture::OpenPalm;
    if (isPointing(hand)) return Gesture::Pointing;
    if (pinchRatio(hand) < 0.33) return Gesture::Pinch;
    return Gesture::None;
}

const char* gestureName(Gesture g) {
    switch (g) {
        case Gesture::Pinch: return "pinch";
        case Gesture::Pointing: return "pointing";
        case Gesture::OpenPalm: return "open_palm";
        case Gesture::Fist: return "fist";
        default: return "none";
    }
}

// ---------------------------------------------------------------- smoothing

double OneEuroFilter::alpha(double cutoff, double dt) const {
    const double tau = 1.0 / (2.0 * 3.141592653589793 * cutoff);
    return 1.0 / (1.0 + tau / std::max(dt, 1e-6));
}

double OneEuroFilter::filter(double x, double dtSeconds) {
    if (!std::isfinite(x)) return initialized_ ? xPrev_ : 0.0;
    const double dt = (std::isfinite(dtSeconds) && dtSeconds > 1e-6) ? dtSeconds : 1e-6;
    if (!initialized_) {
        xPrev_ = x;
        dxPrev_ = 0.0;
        initialized_ = true;
        return x;
    }
    const double dx = (x - xPrev_) / dt;
    const double aD = alpha(dCutoff_, dt);
    const double dxHat = aD * dx + (1.0 - aD) * dxPrev_;
    const double cutoff = minCutoff_ + beta_ * std::abs(dxHat);
    const double a = alpha(cutoff, dt);
    const double xHat = a * x + (1.0 - a) * xPrev_;
    xPrev_ = xHat;
    dxPrev_ = dxHat;
    return xHat;
}

HandLandmarks LandmarkSmoother::smooth(const HandLandmarks& hand, double dtSeconds) {
    HandLandmarks out = hand;
    for (int i = 0; i < 21; ++i) {
        out[i].x = static_cast<float>(fx_[i].filter(hand[i].x, dtSeconds));
        out[i].y = static_cast<float>(fy_[i].filter(hand[i].y, dtSeconds));
    }
    return out;
}

void LandmarkSmoother::reset() {
    for (auto& f : fx_) f.reset();
    for (auto& f : fy_) f.reset();
}

} // namespace visionxr
