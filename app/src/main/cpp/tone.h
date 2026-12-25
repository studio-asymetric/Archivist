// Turns HLG HDR (10-bit, BT.2020) into ordinary colours (8-bit, BT.709).
#pragma once
#include <algorithm>
#include <cmath>
#include <cstdint>
#include <thread>
#include <vector>

class ToneMap {
    // Every 16th value of Y, U and V is worked out exactly once; the values between are blended.
    static constexpr int N = 65;
    struct Entry { uint16_t y, u, v; }; // 8-bit results times 64
    std::vector<Entry> table;

    static double hlgToScene(double e) {
        const double a = 0.17883277, b = 0.28466892, c = 0.55991073;
        return e <= 0.5 ? e * e / 3 : (std::exp((e - c) / a) + b) / 12;
    }

    // Leaves everything up to ordinary white nearly alone and folds the highlights in above that.
    static double curve(double x) {
        const double knee = 0.6, top = 1000.0 / 203.0;
        if (x <= knee) return x;
        const double s = (x - knee) / (1 - knee), max = (top - knee) / (1 - knee);
        return std::min(1.0, knee + (1 - knee) * s * (1 + s / (max * max)) / (1 + s));
    }

public:
    explicit ToneMap(bool full) : table((size_t) N * N * N) {
        for (int i = 0; i < N; i++) for (int j = 0; j < N; j++) for (int k = 0; k < N; k++) {
            const double y = full ? i * 16 / 1023.0 : (i * 16 - 64) / 876.0;
            const double u = (j * 16 - 512) / (full ? 1023.0 : 896.0), v = (k * 16 - 512) / (full ? 1023.0 : 896.0);
            auto unit = [](double x) { return std::clamp(x, 0.0, 1.0); };
            double r = hlgToScene(unit(y + 1.4746 * v));
            double g = hlgToScene(unit(y - 0.16455 * u - 0.57135 * v));
            double b = hlgToScene(unit(y + 1.8814 * u));
            // Light of a 1000 nit screen, where 1 is ordinary white (203 nits).
            const double light = 0.2627 * r + 0.6780 * g + 0.0593 * b;
            const double gain = light > 0 ? std::pow(light, 0.2) * 1000 / 203 : 0;
            r *= gain; g *= gain; b *= gain;
            double R = std::max(0.0, 1.660491 * r - 0.587641 * g - 0.072850 * b);
            double G = std::max(0.0, -0.124550 * r + 1.132900 * g - 0.008349 * b);
            double B = std::max(0.0, -0.018151 * r - 0.100579 * g + 1.118730 * b);
            // The same factor for all three keeps the hue.
            const double peak = std::max({R, G, B});
            const double scale = peak > 0 ? curve(peak) / peak : 0;
            auto gamma = [&](double x) { return std::pow(unit(x * scale), 1 / 2.2); };
            R = gamma(R); G = gamma(G); B = gamma(B);
            const double Y = 0.2126 * R + 0.7152 * G + 0.0722 * B;
            table[((size_t) i * N + j) * N + k] = {
                (uint16_t) std::lround((16 + 219 * Y) * 64),
                (uint16_t) std::lround((128 + 224 * (B - Y) / 1.8556) * 64),
                (uint16_t) std::lround((128 + 224 * (R - Y) / 1.5748) * 64),
            };
        }
    }

    // Planes without gaps; width and height are even.
    void frame(const uint16_t *y, const uint16_t *u, const uint16_t *v, uint8_t *dy, uint8_t *du, uint8_t *dv, int w, int h) const {
        const int parts = 4;
        std::vector<std::thread> threads;
        for (int p = 0; p < parts; p++) {
            threads.emplace_back([=, this] { rows(y, u, v, dy, du, dv, w, h / 2 * p / parts, h / 2 * (p + 1) / parts); });
        }
        for (auto &t : threads) t.join();
    }

private:
    void rows(const uint16_t *y, const uint16_t *u, const uint16_t *v, uint8_t *dy, uint8_t *du, uint8_t *dv, int w, int from, int to) const {
        for (int cy = from; cy < to; cy++) for (int cx = 0; cx < w / 2; cx++) {
            const int cu = u[cy * (w / 2) + cx] & 1023, cv = v[cy * (w / 2) + cx] & 1023;
            const int ju = cu >> 4, fu = cu & 15, jv = cv >> 4, fv = cv & 15;
            const int weight[4] = {(16 - fu) * (16 - fv), (16 - fu) * fv, fu * (16 - fv), fu * fv};
            const size_t offset[4] = {(size_t) ju * N + jv, (size_t) ju * N + jv + 1, (size_t) (ju + 1) * N + jv, (size_t) (ju + 1) * N + jv + 1};
            int sum = 0;
            for (int d = 0; d < 4; d++) {
                const size_t at = (size_t) (cy * 2 + d / 2) * w + cx * 2 + d % 2;
                const int value = y[at] & 1023, i = value >> 4, f = value & 15;
                sum += value;
                const Entry *low = &table[(size_t) i * N * N], *high = low + N * N;
                uint32_t total = 0;
                for (int c = 0; c < 4; c++) total += weight[c] * ((16 - f) * low[offset[c]].y + f * high[offset[c]].y);
                dy[at] = (uint8_t) ((total + (1 << 17)) >> 18);
            }
            const int value = sum / 4, i = value >> 4, f = value & 15;
            const Entry *low = &table[(size_t) i * N * N], *high = low + N * N;
            uint32_t tu = 0, tv = 0;
            for (int c = 0; c < 4; c++) {
                tu += weight[c] * ((16 - f) * low[offset[c]].u + f * high[offset[c]].u);
                tv += weight[c] * ((16 - f) * low[offset[c]].v + f * high[offset[c]].v);
            }
            du[cy * (w / 2) + cx] = (uint8_t) ((tu + (1 << 17)) >> 18);
            dv[cy * (w / 2) + cx] = (uint8_t) ((tv + (1 << 17)) >> 18);
        }
    }
};
