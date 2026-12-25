// Shrinks one colour plane with a Lanczos filter: every output pixel is weighed from all the source
// pixels around its exact position, so edges stay even and crisp.
#pragma once
#include <algorithm>
#include <cmath>
#include <cstdint>
#include <vector>

class Resizer {
    struct Axis {
        int taps = 0;
        std::vector<int> start;
        std::vector<float> weights; // taps for each output pixel

        Axis(int from, int to) {
            const double step = (double) from / to, wide = std::max(step, 1.0), reach = 3 * wide;
            taps = std::min(from, (int) std::ceil(reach) * 2 + 1);
            start.resize(to);
            weights.assign((size_t) to * taps, 0);
            for (int i = 0; i < to; i++) {
                const double centre = (i + 0.5) * step;
                start[i] = std::clamp((int) std::floor(centre - reach + 0.5), 0, from - taps);
                float *w = &weights[(size_t) i * taps];
                double sum = 0;
                for (int k = 0; k < taps; k++) sum += w[k] = (float) lanczos((start[i] + k + 0.5 - centre) / wide);
                for (int k = 0; k < taps; k++) w[k] = (float) (w[k] / sum);
            }
        }

        static double lanczos(double x) {
            if (std::abs(x) < 1e-9) return 1;
            if (std::abs(x) >= 3) return 0;
            const double a = M_PI * x;
            return 3 * std::sin(a) * std::sin(a / 3) / (a * a);
        }
    };

    int sw, sh, dw, dh;
    Axis across, down;
    std::vector<float> rows; // the source rows in use, as numbers, in a ring
    std::vector<float> mixed;

public:
    Resizer(int sw, int sh, int dw, int dh) : sw(sw), sh(sh), dw(dw), dh(dh), across(sw, dw), down(sh, dh),
        rows((size_t) sw * down.taps), mixed(sw) {}

    bool fits(int w, int h) const { return w == sw && h == sh; }

    template <typename T>
    void run(const uint8_t *src, int rowStride, int pixelStride, T *dst, int shift, float most) {
        int ready = 0; // source rows read so far
        for (int y = 0; y < dh; y++) {
            const int first = down.start[y];
            for (ready = std::max(ready, first); ready < first + down.taps; ready++) {
                const uint8_t *s = src + (size_t) ready * rowStride;
                float *row = &rows[(size_t) (ready % down.taps) * sw];
                for (int x = 0; x < sw; x++) row[x] = (float) (*(const T *) (s + (size_t) x * pixelStride) >> shift);
            }
            float *mix = mixed.data();
            std::fill(mixed.begin(), mixed.end(), 0.f);
            for (int k = 0; k < down.taps; k++) {
                const float w = down.weights[(size_t) y * down.taps + k];
                const float *row = &rows[(size_t) ((first + k) % down.taps) * sw];
                for (int x = 0; x < sw; x++) mix[x] += w * row[x];
            }
            T *out = dst + (size_t) y * dw;
            const int taps = across.taps;
            for (int x = 0; x < dw; x++) {
#pragma clang fp reassociate(on) contract(fast)
                const float *w = &across.weights[(size_t) x * taps], *s = mix + across.start[x];
                float sum = 0;
                for (int k = 0; k < taps; k++) sum += w[k] * s[k];
                out[x] = (T) (std::min(std::max(sum, 0.f), most) + 0.5f);
            }
        }
    }
};
