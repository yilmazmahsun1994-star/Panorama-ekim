#include "warp.h"

#include <algorithm>
#include <cmath>
#include <cstring>
#include <vector>

#if defined(__ARM_NEON)
#include <arm_neon.h>
#elif defined(__SSE4_1__)
#include <smmintrin.h>
#endif

namespace pano {

LanczosTable::LanczosTable() {
    auto sinc = [](double x) { return std::abs(x) < 1e-12 ? 1.0 : std::sin(CV_PI * x) / (CV_PI * x); };
    for (int p = 0; p <= kPhases; ++p) {
        double w[8], sum = 0;
        for (int i = 0; i < 8; ++i) {
            const double x = (i - 3) - double(p) / kPhases;
            w[i] = std::abs(x) < 4 ? sinc(x) * sinc(x / 4) : 0;
            sum += w[i];
        }
        int total = 0, largest = 0;
        for (int i = 0; i < 8; ++i) {
            fixed[p][i] = int16_t(std::lround(w[i] / sum * (1 << kBits)));
            total += fixed[p][i];
            if (fixed[p][i] > fixed[p][largest]) largest = i;
        }
        fixed[p][largest] = int16_t(fixed[p][largest] + (1 << kBits) - total);
        for (int i = 0; i < 8; ++i) real[p][i] = float(fixed[p][i]) / float(1 << kBits);
    }
}

const LanczosTable& LanczosTable::get() {
    static const LanczosTable t;
    return t;
}

namespace {

// Yatay geçiş Q14 -> Q6'ya, dikey geçiş Q20 -> 8 bite yuvarlanır. Üç sürüm de bit bit aynıdır.
inline uint32_t sampleScalar(const uint8_t* p, size_t stride, const int16_t* wx, const int16_t* wy) {
    int acc[3] = {0, 0, 0};
    for (int r = 0; r < 8; ++r, p += stride)
        for (int c = 0; c < 3; ++c) {
            int s = 0;
            for (int i = 0; i < 8; ++i) s += p[4 * i + c] * wx[i];
            acc[c] += ((s + 128) >> 8) * wy[r];
        }
    uint8_t o[4];
    for (int c = 0; c < 3; ++c) o[c] = uint8_t(std::max(0, std::min(255, (acc[c] + (1 << 19)) >> 20)));
    o[3] = 0;
    uint32_t v;
    std::memcpy(&v, o, 4);
    return v;
}

#if defined(__ARM_NEON)
inline uint32_t sampleSimd(const uint8_t* p, size_t stride, const int16_t* wx, const int16_t* wy) {
    const int16x4_t a = vld1_s16(wx), b = vld1_s16(wx + 4);
    int32x4_t acc = vdupq_n_s32(0);
    for (int r = 0; r < 8; ++r, p += stride) {
        const uint8x16_t u = vld1q_u8(p), v = vld1q_u8(p + 16);
        const int16x8_t p01 = vreinterpretq_s16_u16(vmovl_u8(vget_low_u8(u)));
        const int16x8_t p23 = vreinterpretq_s16_u16(vmovl_u8(vget_high_u8(u)));
        const int16x8_t p45 = vreinterpretq_s16_u16(vmovl_u8(vget_low_u8(v)));
        const int16x8_t p67 = vreinterpretq_s16_u16(vmovl_u8(vget_high_u8(v)));
        int32x4_t s = vmull_lane_s16(vget_low_s16(p01), a, 0);
        s = vmlal_lane_s16(s, vget_high_s16(p01), a, 1);
        s = vmlal_lane_s16(s, vget_low_s16(p23), a, 2);
        s = vmlal_lane_s16(s, vget_high_s16(p23), a, 3);
        s = vmlal_lane_s16(s, vget_low_s16(p45), b, 0);
        s = vmlal_lane_s16(s, vget_high_s16(p45), b, 1);
        s = vmlal_lane_s16(s, vget_low_s16(p67), b, 2);
        s = vmlal_lane_s16(s, vget_high_s16(p67), b, 3);
        acc = vmlal_n_s16(acc, vrshrn_n_s32(s, 8), wy[r]);
    }
    const uint16x4_t h = vqmovun_s32(vrshrq_n_s32(acc, 20));
    const uint8x8_t o = vqmovn_u16(vcombine_u16(h, h));
    return vget_lane_u32(vreinterpret_u32_u8(o), 0) & 0x00ffffffu;
}
#define PANO_SIMD 1
#elif defined(__SSE4_1__)
inline uint32_t sampleSimd(const uint8_t* p, size_t stride, const int16_t* wx, const int16_t* wy) {
    const __m128i w = _mm_load_si128(reinterpret_cast<const __m128i*>(wx));
    const __m128i w01 = _mm_shuffle_epi32(w, 0x00), w23 = _mm_shuffle_epi32(w, 0x55);
    const __m128i w45 = _mm_shuffle_epi32(w, 0xaa), w67 = _mm_shuffle_epi32(w, 0xff);
    const __m128i pairs = _mm_setr_epi8(0, 4, 1, 5, 2, 6, 3, 7, 8, 12, 9, 13, 10, 14, 11, 15);
    const __m128i zero = _mm_setzero_si128(), round = _mm_set1_epi32(128);
    __m128i acc = zero;
    for (int r = 0; r < 8; ++r, p += stride) {
        const __m128i u = _mm_shuffle_epi8(_mm_loadu_si128(reinterpret_cast<const __m128i*>(p)), pairs);
        const __m128i v = _mm_shuffle_epi8(_mm_loadu_si128(reinterpret_cast<const __m128i*>(p + 16)), pairs);
        __m128i s = _mm_madd_epi16(_mm_unpacklo_epi8(u, zero), w01);
        s = _mm_add_epi32(s, _mm_madd_epi16(_mm_unpackhi_epi8(u, zero), w23));
        s = _mm_add_epi32(s, _mm_madd_epi16(_mm_unpacklo_epi8(v, zero), w45));
        s = _mm_add_epi32(s, _mm_madd_epi16(_mm_unpackhi_epi8(v, zero), w67));
        s = _mm_srai_epi32(_mm_add_epi32(s, round), 8);
        acc = _mm_add_epi32(acc, _mm_mullo_epi32(s, _mm_set1_epi32(wy[r])));
    }
    acc = _mm_srai_epi32(_mm_add_epi32(acc, _mm_set1_epi32(1 << 19)), 20);
    acc = _mm_packus_epi16(_mm_packs_epi32(acc, acc), zero);
    return uint32_t(_mm_cvtsi128_si32(acc)) & 0x00ffffffu;
}
#define PANO_SIMD 1
#else
#define PANO_SIMD 0
#endif

} // namespace

void warpCpu(const cv::Mat& src, const WarpGeometry& g, const cv::Rect& roi, cv::Mat& dst, bool forceScalar) {
    CV_Assert(src.type() == CV_8UC4);
    dst.create(roi.size(), CV_8UC4);
    const LanczosTable& lut = LanczosTable::get();
    const int W = roi.width, cols = src.cols, rows = src.rows;
    const size_t stride = src.step;
    const float cx = float(cols * 0.5 - 0.5), cy = float(rows * 0.5 - 0.5);
    const float maxU = float(cols - 1), maxV = float(rows - 1);
    const float lens = float(g.lens), limit = float(lensLimit(src.size()));

    // Trigonometri çift duyarlıkla sütun başına bir kez; iç döngü yalnızca çarpma/bölme yapar.
    std::vector<float> buf(size_t(W) * 8);
    float *xa = &buf[0], *ya = xa + W, *za = ya + W, *us = za + W, *vs = us + W;
    for (int x = 0; x < W; ++x) {
        const double t = g.yawStart + (roi.x + x + 0.5) / g.scale;
        const double s = std::sin(t), c = std::cos(t);
        xa[x] = float(g.focal * (g.Rt(0, 0) * s + g.Rt(0, 2) * c));
        ya[x] = float(g.focal * (g.Rt(1, 0) * s + g.Rt(1, 2) * c));
        za[x] = float(g.Rt(2, 0) * s + g.Rt(2, 2) * c);
    }
    for (int y = 0; y < roi.height; ++y) {
        const double v = g.vStart + (roi.y + y + 0.5) / g.scale;
        const float xv = float(g.focal * g.Rt(0, 1) * v), yv = float(g.focal * g.Rt(1, 1) * v);
        const float zv = float(g.Rt(2, 1) * v);
        for (int x = 0; x < W; ++x) {
            const float z = za[x] + zv, inv = 1.0f / z;
            const float u = (xa[x] + xv) * inv, w = (ya[x] + yv) * inv, r2 = u * u + w * w;
            const float bend = 1.0f + lens * (r2 < limit ? r2 : limit);
            const bool front = z > 1e-6f;
            us[x] = front ? u * bend + cx : -1e4f;
            vs[x] = front ? w * bend + cy : -1e4f;
        }
        uint32_t* out = dst.ptr<uint32_t>(y);
        for (int x = 0; x < W; ++x) {
            const float u = std::max(-8.0f, std::min(maxU + 8.0f, us[x]));
            const float w = std::max(-8.0f, std::min(maxV + 8.0f, vs[x]));
            const float fu = std::floor(u), fw = std::floor(w);
            const int bx = int(fu) - 3, by = int(fw) - 3;
            const int16_t* wx = lut.fixed[int((u - fu) * LanczosTable::kPhases + 0.5f)];
            const int16_t* wy = lut.fixed[int((w - fw) * LanczosTable::kPhases + 0.5f)];
            const uint8_t* p;
            size_t st = stride;
            alignas(16) uint8_t edge[8 * 8 * 4];
            if (bx >= 0 && by >= 0 && bx + 8 <= cols && by + 8 <= rows) {
                p = src.data + size_t(by) * stride + size_t(bx) * 4;
            } else {
                for (int j = 0; j < 8; ++j) {
                    const uint8_t* row = src.data + size_t(std::max(0, std::min(rows - 1, by + j))) * stride;
                    for (int i = 0; i < 8; ++i)
                        std::memcpy(edge + (j * 8 + i) * 4, row + size_t(std::max(0, std::min(cols - 1, bx + i))) * 4, 4);
                }
                p = edge;
                st = 32;
            }
#if PANO_SIMD
            uint32_t px = forceScalar ? sampleScalar(p, st, wx, wy) : sampleSimd(p, st, wx, wy);
#else
            uint32_t px = sampleScalar(p, st, wx, wy);
#endif
            const bool inside = us[x] >= 0 && vs[x] >= 0 && us[x] <= maxU && vs[x] <= maxV;
            out[x] = px | (inside ? 0xff000000u : 0u);
        }
    }
}

} // namespace pano
