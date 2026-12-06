#include "scene_etc2.h"

#include <algorithm>
#include <cstdint>
#include <limits>

namespace mirage_etc2 {
namespace {

inline constexpr int kEtc1ModTable[8][2] = {
    {2, 8}, {5, 17}, {9, 29}, {13, 42}, {18, 60}, {24, 80}, {33, 106}, {47, 183},
};

inline constexpr int kEtc2ThDist[8] = {3, 6, 11, 16, 23, 32, 41, 64};

inline constexpr int8_t kEacModTable[16][8] = {
    {-3, -6, -9, -15, 2, 5, 8, 14}, {-3, -7, -10, -13, 2, 6, 9, 12}, {-2, -5, -8, -13, 1, 4, 7, 12},
    {-2, -4, -6, -13, 1, 3, 5, 12}, {-3, -6, -8, -12, 2, 5, 7, 11},  {-3, -7, -9, -11, 2, 6, 8, 10},
    {-4, -7, -8, -11, 3, 6, 7, 10}, {-3, -5, -8, -11, 2, 4, 7, 10},  {-2, -6, -8, -10, 1, 5, 7, 9},
    {-2, -5, -8, -10, 1, 4, 7, 9},  {-2, -4, -8, -10, 1, 3, 7, 9},   {-2, -5, -7, -10, 1, 4, 6, 9},
    {-3, -4, -7, -10, 2, 3, 6, 9},  {-1, -2, -3, -10, 0, 1, 2, 9},   {-4, -6, -8, -9, 3, 5, 7, 8},
    {-3, -5, -7, -9, 2, 4, 6, 8},
};

inline uint8_t clamp_u8(int v) {
    return static_cast<uint8_t>(v < 0 ? 0 : (v > 255 ? 255 : v));
}

inline uint8_t extend_4to8(uint8_t v) {
    return static_cast<uint8_t>((v << 4) | v);
}
inline uint8_t extend_5to8(uint8_t v) {
    return static_cast<uint8_t>((v << 3) | (v >> 2));
}
inline uint8_t extend_6to8(uint8_t v) {
    return static_cast<uint8_t>((v << 2) | (v >> 4));
}
inline uint8_t extend_7to8(uint8_t v) {
    return static_cast<uint8_t>((v << 1) | (v >> 6));
}

inline uint8_t quantize_4(uint8_t v) {
    return static_cast<uint8_t>((static_cast<uint32_t>(v) * 15U + 127U) / 255U);
}
inline uint8_t quantize_5(uint8_t v) {
    return static_cast<uint8_t>((static_cast<uint32_t>(v) * 31U + 127U) / 255U);
}
inline uint8_t quantize_6(uint8_t v) {
    return static_cast<uint8_t>((static_cast<uint32_t>(v) * 63U + 127U) / 255U);
}
inline uint8_t quantize_7(uint8_t v) {
    return static_cast<uint8_t>((static_cast<uint32_t>(v) * 127U + 127U) / 255U);
}

inline uint32_t sq_diff3(const uint8_t a[3], const uint8_t b[3]) {
    const int dr = static_cast<int>(a[0]) - static_cast<int>(b[0]);
    const int dg = static_cast<int>(a[1]) - static_cast<int>(b[1]);
    const int db = static_cast<int>(a[2]) - static_cast<int>(b[2]);
    return static_cast<uint32_t>(dr * dr + dg * dg + db * db);
}

inline uint32_t sq_diff3_vals(const uint8_t a[3], uint8_t r, uint8_t g, uint8_t b) {
    const int dr = static_cast<int>(a[0]) - static_cast<int>(r);
    const int dg = static_cast<int>(a[1]) - static_cast<int>(g);
    const int db = static_cast<int>(a[2]) - static_cast<int>(b);
    return static_cast<uint32_t>(dr * dr + dg * dg + db * db);
}

inline void store_be64(uint8_t* dst, uint64_t v) {
    for (int i = 7; i >= 0; --i) {
        dst[i] = static_cast<uint8_t>(v & 0xffU);
        v >>= 8;
    }
}

uint64_t encode_eac_alpha_block(const uint8_t alpha[16], uint8_t& out_min_a, uint8_t& out_max_a) {
    uint8_t min_a = 255;
    uint8_t max_a = 0;
    for (int p = 0; p < 16; ++p) {
        const uint8_t a = alpha[p];
        if (a < min_a)
            min_a = a;
        if (a > max_a)
            max_a = a;
    }
    out_min_a = min_a;
    out_max_a = max_a;

    // Exact constant-alpha blocks compatible with both OpenGL ES 3.0 11-bit GPUs and 8-bit
    // decoders.
    if (min_a == max_a) {
        if (min_a == 0)
            return UINT64_C(0x0010000000000000);
        if (min_a == 255)
            return UINT64_C(0xffffffffffffffff);
        // mul = 0, table = 13 (selector 4 -> modifier 0), all 16 selectors = 4 (0b100).
        return (static_cast<uint64_t>(min_a) << 56) | (UINT64_C(13) << 48) |
               UINT64_C(0x924924924924);
    }

    const int span = static_cast<int>(max_a) - static_cast<int>(min_a);
    uint32_t best_err = std::numeric_limits<uint32_t>::max();
    uint64_t best_word =
        (static_cast<uint64_t>(min_a) << 56) | (UINT64_C(13) << 48) | UINT64_C(0x924924924924);

    for (uint64_t tbl = 0; tbl < 16; ++tbl) {
        const int8_t* mods = kEacModTable[tbl];
        const int tbl_span = static_cast<int>(mods[7]) - static_cast<int>(mods[3]);
        const int approx_mul = std::clamp((span + tbl_span / 2) / tbl_span, 1, 15);
        const int center = static_cast<int>(min_a) +
                           ((-static_cast<int>(mods[3])) * span + tbl_span / 2) / tbl_span;
        const int mul_lo = std::max(1, approx_mul - 1);
        const int mul_hi = std::min(15, approx_mul + 1);

        for (int mul = mul_lo; mul <= mul_hi; ++mul) {
            int prev_base = -1;
            for (int delta = -1; delta <= 1; ++delta) {
                const int base = std::clamp(center + delta, 0, 255);
                if (base == prev_base)
                    continue;
                prev_base = base;

                uint8_t palette[8];
                for (int k = 0; k < 8; ++k) {
                    palette[k] = clamp_u8(base + static_cast<int>(mods[k]) * mul);
                }

                // EAC modifier tables guarantee palette[3..0] ascending and palette[4..7]
                // ascending.
                uint32_t err = 0;
                uint64_t indices = 0;
                for (int p = 0; p < 16; ++p) {
                    const uint8_t a = alpha[p];
                    uint32_t best_k;
                    uint32_t best_d;
                    if (a <= palette[0]) {
                        best_k = 0;
                        best_d = static_cast<uint32_t>(palette[0] - a);
                        for (uint32_t k = 1; k < 4; ++k) {
                            const uint8_t pv = palette[k];
                            const uint32_t d = static_cast<uint32_t>(a > pv ? a - pv : pv - a);
                            if (d < best_d) {
                                best_d = d;
                                best_k = k;
                            }
                        }
                    } else if (a >= palette[4]) {
                        best_k = 4;
                        best_d = static_cast<uint32_t>(a - palette[4]);
                        for (uint32_t k = 5; k < 8; ++k) {
                            const uint8_t pv = palette[k];
                            const uint32_t d = static_cast<uint32_t>(a > pv ? a - pv : pv - a);
                            if (d < best_d) {
                                best_d = d;
                                best_k = k;
                            }
                        }
                    } else {
                        const uint32_t d0 = static_cast<uint32_t>(a - palette[0]);
                        const uint32_t d4 = static_cast<uint32_t>(palette[4] - a);
                        if (d0 <= d4) {
                            best_k = 0;
                            best_d = d0;
                        } else {
                            best_k = 4;
                            best_d = d4;
                        }
                    }
                    err += best_d * best_d;
                    if (err >= best_err)
                        break;
                    indices = (indices << 3) | best_k;
                }

                if (err < best_err) {
                    best_err = err;
                    best_word = (static_cast<uint64_t>(base) << 56) |
                                (static_cast<uint64_t>(mul) << 52) | (tbl << 48) | indices;
                    if (best_err == 0)
                        return best_word;
                }
            }
        }
    }

    return best_word;
}

inline uint64_t pack_planar_word(uint8_t ro, uint8_t go, uint8_t bo, uint8_t rh, uint8_t gh,
                                 uint8_t bh, uint8_t rv, uint8_t gv, uint8_t bv) {
    uint64_t w = 0;
    w |= (static_cast<uint64_t>(ro & 0x3fU) << 57);
    w |= (static_cast<uint64_t>((go >> 6) & 0x01U) << 56);
    w |= (static_cast<uint64_t>(go & 0x3fU) << 49);
    w |= (static_cast<uint64_t>((bo >> 5) & 0x01U) << 48);
    w |= (static_cast<uint64_t>((bo >> 3) & 0x03U) << 43);
    w |= (static_cast<uint64_t>(bo & 0x07U) << 39);
    w |= (static_cast<uint64_t>((rh >> 1) & 0x1fU) << 34);
    w |= (UINT64_C(1) << 33);
    w |= (static_cast<uint64_t>(rh & 0x01U) << 32);
    w |= (static_cast<uint64_t>(gh & 0x7fU) << 25);
    w |= (static_cast<uint64_t>(bh & 0x3fU) << 19);
    w |= (static_cast<uint64_t>(rv & 0x3fU) << 13);
    w |= (static_cast<uint64_t>(gv & 0x7fU) << 6);
    w |= static_cast<uint64_t>(bv & 0x3fU);

    if (((w >> 58) & 1U) != 0)
        w |= (UINT64_C(1) << 63);
    if (((w >> 50) & 1U) != 0)
        w |= (UINT64_C(1) << 55);
    const uint8_t ba2 = static_cast<uint8_t>((w >> 43) & 0x03U);
    const uint8_t bb2 = static_cast<uint8_t>((w >> 40) & 0x03U);
    if (ba2 + bb2 < 4)
        w |= (UINT64_C(1) << 42);
    else
        w |= (UINT64_C(0x07) << 45);
    return w;
}

inline uint64_t pack_t_word(const uint8_t c1[3], const uint8_t c2[3], uint8_t dist_idx,
                            uint16_t msb, uint16_t lsb) {
    const uint8_t r1a = (c1[0] >> 2) & 0x03U;
    const uint8_t r1b = c1[0] & 0x03U;
    uint64_t w = (static_cast<uint64_t>(r1a) << 59) | (static_cast<uint64_t>(r1b) << 56) |
                 (static_cast<uint64_t>(c1[1]) << 52) | (static_cast<uint64_t>(c1[2]) << 48) |
                 (static_cast<uint64_t>(c2[0]) << 44) | (static_cast<uint64_t>(c2[1]) << 40) |
                 (static_cast<uint64_t>(c2[2]) << 36) |
                 (static_cast<uint64_t>((dist_idx >> 1) & 0x03U) << 34) | (UINT64_C(1) << 33) |
                 (static_cast<uint64_t>(dist_idx & 0x01U) << 32) |
                 (static_cast<uint64_t>(msb) << 16) | static_cast<uint64_t>(lsb);
    if (r1a + r1b < 4)
        w |= (UINT64_C(1) << 58);
    else
        w |= (UINT64_C(0x07) << 61);
    return w;
}

inline uint64_t pack_h_word(const uint8_t c1[3], const uint8_t c2[3], uint8_t dist_idx,
                            uint16_t msb, uint16_t lsb) {
    const uint8_t g1a = (c1[1] >> 1) & 0x07U;
    const uint8_t g1b = c1[1] & 0x01U;
    const uint8_t b1a = (c1[2] >> 3) & 0x01U;
    const uint8_t b1b = c1[2] & 0x07U;
    uint64_t w = (static_cast<uint64_t>(c1[0]) << 59) | (static_cast<uint64_t>(g1a) << 56) |
                 (static_cast<uint64_t>(g1b) << 52) | (static_cast<uint64_t>(b1a) << 51) |
                 (static_cast<uint64_t>(b1b) << 47) | (static_cast<uint64_t>(c2[0]) << 43) |
                 (static_cast<uint64_t>(c2[1]) << 39) | (static_cast<uint64_t>(c2[2]) << 35) |
                 (static_cast<uint64_t>((dist_idx >> 2) & 0x01U) << 34) | (UINT64_C(1) << 33) |
                 (static_cast<uint64_t>((dist_idx >> 1) & 0x01U) << 32) |
                 (static_cast<uint64_t>(msb) << 16) | static_cast<uint64_t>(lsb);
    if ((g1a & 0x04U) != 0)
        w |= (UINT64_C(1) << 63);
    const uint8_t ga2 = static_cast<uint8_t>((g1b << 1) | b1a);
    const uint8_t gb2 = static_cast<uint8_t>((b1b >> 1) & 0x03U);
    if (ga2 + gb2 < 4)
        w |= (UINT64_C(1) << 50);
    else
        w |= (UINT64_C(0x07) << 53);
    return w;
}

inline uint64_t encode_constant_rgb_block(const uint8_t c[3]) {
    const uint8_t ro = quantize_6(c[0]);
    const uint8_t go = quantize_7(c[1]);
    const uint8_t bo = quantize_6(c[2]);
    const uint64_t planar_word = pack_planar_word(ro, go, bo, ro, go, bo, ro, go, bo);
    const uint32_t planar_err =
        16U * sq_diff3_vals(c, extend_6to8(ro), extend_7to8(go), extend_6to8(bo));
    if (planar_err == 0)
        return planar_word;

    uint64_t best_word = planar_word;
    uint32_t best_err = planar_err;

    auto fit_uniform = [&](uint8_t br, uint8_t bg, uint8_t bb, int& out_cw,
                           int& out_code) -> uint32_t {
        uint32_t best_px_err = std::numeric_limits<uint32_t>::max();
        out_cw = 0;
        out_code = 0;
        for (int cw = 0; cw < 8; ++cw) {
            const int small = kEtc1ModTable[cw][0];
            const int large = kEtc1ModTable[cw][1];
            const int deltas[4] = {small, large, -small, -large};
            for (int code = 0; code < 4; ++code) {
                const int d = deltas[code];
                const uint32_t e = sq_diff3_vals(c, clamp_u8(static_cast<int>(br) + d),
                                                 clamp_u8(static_cast<int>(bg) + d),
                                                 clamp_u8(static_cast<int>(bb) + d));
                if (e < best_px_err) {
                    best_px_err = e;
                    out_cw = cw;
                    out_code = code;
                    if (e == 0)
                        return 0;
                }
            }
        }
        return best_px_err;
    };

    const uint8_t r5 = quantize_5(c[0]);
    const uint8_t g5 = quantize_5(c[1]);
    const uint8_t b5 = quantize_5(c[2]);
    int cw_d = 0, code_d = 0;
    const uint32_t diff_err =
        16U * fit_uniform(extend_5to8(r5), extend_5to8(g5), extend_5to8(b5), cw_d, code_d);
    if (diff_err < best_err) {
        const uint64_t msb = (code_d & 2) ? UINT64_C(0xffff) : 0;
        const uint64_t lsb = (code_d & 1) ? UINT64_C(0xffff) : 0;
        best_err = diff_err;
        best_word = (static_cast<uint64_t>(r5) << 59) | (static_cast<uint64_t>(g5) << 51) |
                    (static_cast<uint64_t>(b5) << 43) | (static_cast<uint64_t>(cw_d) << 37) |
                    (static_cast<uint64_t>(cw_d) << 34) | (UINT64_C(1) << 33) | (msb << 16) | lsb;
        if (best_err == 0)
            return best_word;
    }

    const uint8_t r4 = quantize_4(c[0]);
    const uint8_t g4 = quantize_4(c[1]);
    const uint8_t b4 = quantize_4(c[2]);
    int cw_i = 0, code_i = 0;
    const uint32_t indiv_err =
        16U * fit_uniform(extend_4to8(r4), extend_4to8(g4), extend_4to8(b4), cw_i, code_i);
    if (indiv_err < best_err) {
        const uint64_t msb = (code_i & 2) ? UINT64_C(0xffff) : 0;
        const uint64_t lsb = (code_i & 1) ? UINT64_C(0xffff) : 0;
        best_word = (static_cast<uint64_t>(r4) << 60) | (static_cast<uint64_t>(r4) << 56) |
                    (static_cast<uint64_t>(g4) << 52) | (static_cast<uint64_t>(g4) << 48) |
                    (static_cast<uint64_t>(b4) << 44) | (static_cast<uint64_t>(b4) << 40) |
                    (static_cast<uint64_t>(cw_i) << 37) | (static_cast<uint64_t>(cw_i) << 34) |
                    (msb << 16) | lsb;
    }

    return best_word;
}

inline int div_round_80_clamp(int num) {
    if (num <= 0)
        return 0;
    const int val = (num + 40) / 80;
    return val > 255 ? 255 : val;
}

uint32_t try_encode_planar(const uint8_t rgb[16][3], const uint32_t weights[16],
                           uint64_t& out_word) {
    uint8_t co_u8[3], ch_u8[3], cv_u8[3];
    for (int ch = 0; ch < 3; ++ch) {
        int sum_c = 0;
        int sum_2xc = 0;
        int sum_2yc = 0;
        for (int x = 0; x < 4; ++x) {
            const int wx = x * 2 - 3;
            int col_sum = 0;
            for (int y = 0; y < 4; ++y) {
                const int c = static_cast<int>(rgb[x * 4 + y][ch]);
                col_sum += c;
                sum_2yc += (y * 2 - 3) * c;
            }
            sum_c += col_sum;
            sum_2xc += wx * col_sum;
        }
        const int base5 = 5 * sum_c;
        co_u8[ch] = static_cast<uint8_t>(div_round_80_clamp(base5 - 3 * sum_2xc - 3 * sum_2yc));
        ch_u8[ch] = static_cast<uint8_t>(div_round_80_clamp(base5 + 5 * sum_2xc - 3 * sum_2yc));
        cv_u8[ch] = static_cast<uint8_t>(div_round_80_clamp(base5 - 3 * sum_2xc + 5 * sum_2yc));
    }

    const uint8_t ro = quantize_6(co_u8[0]), go = quantize_7(co_u8[1]), bo = quantize_6(co_u8[2]);
    const uint8_t rh = quantize_6(ch_u8[0]), gh = quantize_7(ch_u8[1]), bh = quantize_6(ch_u8[2]);
    const uint8_t rv = quantize_6(cv_u8[0]), gv = quantize_7(cv_u8[1]), bv = quantize_6(cv_u8[2]);
    out_word = pack_planar_word(ro, go, bo, rh, gh, bh, rv, gv, bv);

    const int er0 = extend_6to8(ro), eg0 = extend_7to8(go), eb0 = extend_6to8(bo);
    const int dx_r = static_cast<int>(extend_6to8(rh)) - er0;
    const int dx_g = static_cast<int>(extend_7to8(gh)) - eg0;
    const int dx_b = static_cast<int>(extend_6to8(bh)) - eb0;
    const int dy_r = static_cast<int>(extend_6to8(rv)) - er0;
    const int dy_g = static_cast<int>(extend_7to8(gv)) - eg0;
    const int dy_b = static_cast<int>(extend_6to8(bv)) - eb0;

    uint32_t err = 0;
    for (int x = 0; x < 4; ++x) {
        const int bx_r = x * dx_r + 4 * er0 + 2;
        const int bx_g = x * dx_g + 4 * eg0 + 2;
        const int bx_b = x * dx_b + 4 * eb0 + 2;
        for (int y = 0; y < 4; ++y) {
            const int idx = x * 4 + y;
            const uint8_t r = clamp_u8((bx_r + y * dy_r) >> 2);
            const uint8_t g = clamp_u8((bx_g + y * dy_g) >> 2);
            const uint8_t b = clamp_u8((bx_b + y * dy_b) >> 2);
            err += weights[idx] * sq_diff3_vals(rgb[idx], r, g, b);
        }
    }
    return err;
}

void fit_subblock(const uint8_t rgb[16][3], const uint32_t weights[16], const int indices[8],
                  const uint8_t base[3], int& best_cw, uint16_t& best_msb, uint16_t& best_lsb,
                  uint32_t& best_err) {
    best_cw = 0;
    best_msb = 0;
    best_lsb = 0;
    best_err = std::numeric_limits<uint32_t>::max();

    for (int cw = 0; cw < 8; ++cw) {
        const int small = kEtc1ModTable[cw][0];
        const int large = kEtc1ModTable[cw][1];
        const int deltas[4] = {small, large, -small, -large};
        uint8_t cands[4][3];
        for (int code = 0; code < 4; ++code) {
            const int d = deltas[code];
            cands[code][0] = clamp_u8(static_cast<int>(base[0]) + d);
            cands[code][1] = clamp_u8(static_cast<int>(base[1]) + d);
            cands[code][2] = clamp_u8(static_cast<int>(base[2]) + d);
        }

        uint16_t msb_bits = 0;
        uint16_t lsb_bits = 0;
        uint32_t err = 0;
        for (int i = 0; i < 8; ++i) {
            const int p = indices[i];
            const uint8_t* px = rgb[p];
            int best_code = 0;
            uint32_t best_px_err = std::numeric_limits<uint32_t>::max();
            for (int code = 0; code < 4; ++code) {
                const uint32_t e = sq_diff3(px, cands[code]);
                if (e < best_px_err) {
                    best_px_err = e;
                    best_code = code;
                }
            }
            err += weights[p] * best_px_err;
            if (err >= best_err)
                break;
            if ((best_code & 2) != 0)
                msb_bits |= static_cast<uint16_t>(1U << p);
            if ((best_code & 1) != 0)
                lsb_bits |= static_cast<uint16_t>(1U << p);
        }

        if (err < best_err) {
            best_err = err;
            best_cw = cw;
            best_msb = msb_bits;
            best_lsb = lsb_bits;
            if (best_err == 0)
                break;
        }
    }
}

void average_subblock(const uint8_t rgb[16][3], const uint8_t alpha[16], bool has_mixed_alpha,
                      const int indices[8], uint8_t avg[3]) {
    uint32_t vis_sum[3] = {0, 0, 0};
    uint32_t all_sum[3] = {0, 0, 0};
    uint32_t vis_cnt = 0;
    for (int i = 0; i < 8; ++i) {
        const int p = indices[i];
        all_sum[0] += rgb[p][0];
        all_sum[1] += rgb[p][1];
        all_sum[2] += rgb[p][2];
        if (has_mixed_alpha && alpha[p] > 0) {
            vis_cnt++;
            vis_sum[0] += rgb[p][0];
            vis_sum[1] += rgb[p][1];
            vis_sum[2] += rgb[p][2];
        }
    }
    if (vis_cnt > 0) {
        const uint32_t half = vis_cnt >> 1;
        avg[0] = static_cast<uint8_t>((vis_sum[0] + half) / vis_cnt);
        avg[1] = static_cast<uint8_t>((vis_sum[1] + half) / vis_cnt);
        avg[2] = static_cast<uint8_t>((vis_sum[2] + half) / vis_cnt);
    } else {
        avg[0] = static_cast<uint8_t>((all_sum[0] + 4U) >> 3);
        avg[1] = static_cast<uint8_t>((all_sum[1] + 4U) >> 3);
        avg[2] = static_cast<uint8_t>((all_sum[2] + 4U) >> 3);
    }
}

uint32_t try_encode_diff_or_indiv(const uint8_t rgb[16][3], const uint8_t alpha[16],
                                  const uint32_t weights[16], bool has_mixed_alpha, bool flip,
                                  bool differential, uint64_t& out_word) {
    static constexpr int kSub0Flip0[8] = {0, 1, 2, 3, 4, 5, 6, 7};
    static constexpr int kSub1Flip0[8] = {8, 9, 10, 11, 12, 13, 14, 15};
    static constexpr int kSub0Flip1[8] = {0, 1, 4, 5, 8, 9, 12, 13};
    static constexpr int kSub1Flip1[8] = {2, 3, 6, 7, 10, 11, 14, 15};
    const int* sub0_idx = flip ? kSub0Flip1 : kSub0Flip0;
    const int* sub1_idx = flip ? kSub1Flip1 : kSub1Flip0;

    uint8_t avg0[3], avg1[3];
    average_subblock(rgb, alpha, has_mixed_alpha, sub0_idx, avg0);
    average_subblock(rgb, alpha, has_mixed_alpha, sub1_idx, avg1);

    uint8_t q0[3], q1[3];
    uint64_t header_bits = 0;
    if (differential) {
        const uint8_t r0 = quantize_5(avg0[0]);
        const uint8_t g0 = quantize_5(avg0[1]);
        const uint8_t b0 = quantize_5(avg0[2]);
        const int dr =
            std::clamp(static_cast<int>(quantize_5(avg1[0])) - static_cast<int>(r0), -4, 3);
        const int dg =
            std::clamp(static_cast<int>(quantize_5(avg1[1])) - static_cast<int>(g0), -4, 3);
        const int db =
            std::clamp(static_cast<int>(quantize_5(avg1[2])) - static_cast<int>(b0), -4, 3);
        const uint8_t r1 = static_cast<uint8_t>(static_cast<int>(r0) + dr);
        const uint8_t g1 = static_cast<uint8_t>(static_cast<int>(g0) + dg);
        const uint8_t b1 = static_cast<uint8_t>(static_cast<int>(b0) + db);
        header_bits = (static_cast<uint64_t>(r0) << 59) | (static_cast<uint64_t>(dr & 0x07) << 56) |
                      (static_cast<uint64_t>(g0) << 51) | (static_cast<uint64_t>(dg & 0x07) << 48) |
                      (static_cast<uint64_t>(b0) << 43) | (static_cast<uint64_t>(db & 0x07) << 40) |
                      (UINT64_C(1) << 33) | (flip ? UINT64_C(1) << 32 : 0);
        q0[0] = extend_5to8(r0);
        q0[1] = extend_5to8(g0);
        q0[2] = extend_5to8(b0);
        q1[0] = extend_5to8(r1);
        q1[1] = extend_5to8(g1);
        q1[2] = extend_5to8(b1);
    } else {
        const uint8_t r0 = quantize_4(avg0[0]), g0 = quantize_4(avg0[1]), b0 = quantize_4(avg0[2]);
        const uint8_t r1 = quantize_4(avg1[0]), g1 = quantize_4(avg1[1]), b1 = quantize_4(avg1[2]);
        header_bits = (static_cast<uint64_t>(r0) << 60) | (static_cast<uint64_t>(r1) << 56) |
                      (static_cast<uint64_t>(g0) << 52) | (static_cast<uint64_t>(g1) << 48) |
                      (static_cast<uint64_t>(b0) << 44) | (static_cast<uint64_t>(b1) << 40) |
                      (flip ? UINT64_C(1) << 32 : 0);
        q0[0] = extend_4to8(r0);
        q0[1] = extend_4to8(g0);
        q0[2] = extend_4to8(b0);
        q1[0] = extend_4to8(r1);
        q1[1] = extend_4to8(g1);
        q1[2] = extend_4to8(b1);
    }

    int cw0 = 0, cw1 = 0;
    uint16_t msb0 = 0, lsb0 = 0, msb1 = 0, lsb1 = 0;
    uint32_t err0 = 0, err1 = 0;
    fit_subblock(rgb, weights, sub0_idx, q0, cw0, msb0, lsb0, err0);
    fit_subblock(rgb, weights, sub1_idx, q1, cw1, msb1, lsb1, err1);

    out_word = header_bits | (static_cast<uint64_t>(cw0) << 37) |
               (static_cast<uint64_t>(cw1) << 34) | (static_cast<uint64_t>(msb0 | msb1) << 16) |
               static_cast<uint64_t>(lsb0 | lsb1);
    return err0 + err1;
}

bool match_palette4(const uint8_t rgb[16][3], const uint32_t weights[16], const uint8_t pal[4][3],
                    uint32_t limit, uint16_t& out_msb, uint16_t& out_lsb, uint32_t& out_err) {
    uint32_t err = 0;
    uint16_t msb = 0;
    uint16_t lsb = 0;
    for (int p = 0; p < 16; ++p) {
        const uint8_t* px = rgb[p];
        int best_k = 0;
        uint32_t best_e = std::numeric_limits<uint32_t>::max();
        for (int k = 0; k < 4; ++k) {
            const uint32_t e = sq_diff3(px, pal[k]);
            if (e < best_e) {
                best_e = e;
                best_k = k;
            }
        }
        err += weights[p] * best_e;
        if (err >= limit)
            return false;
        if ((best_k & 2) != 0)
            msb |= static_cast<uint16_t>(1U << p);
        if ((best_k & 1) != 0)
            lsb |= static_cast<uint16_t>(1U << p);
    }
    out_msb = msb;
    out_lsb = lsb;
    out_err = err;
    return true;
}

void try_encode_t_and_h(const uint8_t rgb[16][3], const uint8_t alpha[16],
                        const uint32_t weights[16], bool has_mixed_alpha, uint32_t& best_err,
                        uint64_t& best_word) {
    uint8_t min_c[3] = {255, 255, 255};
    uint8_t max_c[3] = {0, 0, 0};
    for (int p = 0; p < 16; ++p) {
        if (has_mixed_alpha && alpha[p] == 0)
            continue;
        for (int c = 0; c < 3; ++c) {
            if (rgb[p][c] < min_c[c])
                min_c[c] = rgb[p][c];
            if (rgb[p][c] > max_c[c])
                max_c[c] = rgb[p][c];
        }
    }
    int axis = 0;
    if (max_c[1] - min_c[1] > max_c[axis] - min_c[axis])
        axis = 1;
    if (max_c[2] - min_c[2] > max_c[axis] - min_c[axis])
        axis = 2;
    const uint8_t split = static_cast<uint8_t>(
        (static_cast<uint16_t>(min_c[axis]) + static_cast<uint16_t>(max_c[axis])) >> 1);

    uint32_t sum_lo[3] = {0, 0, 0}, sum_hi[3] = {0, 0, 0};
    uint32_t cnt_lo = 0, cnt_hi = 0;
    for (int p = 0; p < 16; ++p) {
        if (has_mixed_alpha && alpha[p] == 0)
            continue;
        if (rgb[p][axis] <= split) {
            cnt_lo++;
            sum_lo[0] += rgb[p][0];
            sum_lo[1] += rgb[p][1];
            sum_lo[2] += rgb[p][2];
        } else {
            cnt_hi++;
            sum_hi[0] += rgb[p][0];
            sum_hi[1] += rgb[p][1];
            sum_hi[2] += rgb[p][2];
        }
    }
    if (cnt_lo == 0 || cnt_hi == 0)
        return;

    const uint8_t c1_4[3] = {
        quantize_4(static_cast<uint8_t>(sum_lo[0] / cnt_lo)),
        quantize_4(static_cast<uint8_t>(sum_lo[1] / cnt_lo)),
        quantize_4(static_cast<uint8_t>(sum_lo[2] / cnt_lo)),
    };
    const uint8_t c2_4[3] = {
        quantize_4(static_cast<uint8_t>(sum_hi[0] / cnt_hi)),
        quantize_4(static_cast<uint8_t>(sum_hi[1] / cnt_hi)),
        quantize_4(static_cast<uint8_t>(sum_hi[2] / cnt_hi)),
    };

    // T-mode (both cluster orderings)
    for (int swap = 0; swap < 2; ++swap) {
        const uint8_t* a4 = swap == 0 ? c1_4 : c2_4;
        const uint8_t* b4 = swap == 0 ? c2_4 : c1_4;
        const uint8_t base1[3] = {extend_4to8(a4[0]), extend_4to8(a4[1]), extend_4to8(a4[2])};
        const uint8_t base2[3] = {extend_4to8(b4[0]), extend_4to8(b4[1]), extend_4to8(b4[2])};
        for (int di = 0; di < 8; ++di) {
            const int d = kEtc2ThDist[di];
            const uint8_t pal[4][3] = {
                {base1[0], base1[1], base1[2]},
                {clamp_u8(static_cast<int>(base2[0]) + d), clamp_u8(static_cast<int>(base2[1]) + d),
                 clamp_u8(static_cast<int>(base2[2]) + d)},
                {base2[0], base2[1], base2[2]},
                {clamp_u8(static_cast<int>(base2[0]) - d), clamp_u8(static_cast<int>(base2[1]) - d),
                 clamp_u8(static_cast<int>(base2[2]) - d)},
            };
            uint16_t msb = 0, lsb = 0;
            uint32_t err = 0;
            if (match_palette4(rgb, weights, pal, best_err, msb, lsb, err)) {
                best_err = err;
                best_word = pack_t_word(a4, b4, static_cast<uint8_t>(di), msb, lsb);
            }
        }
    }

    // H-mode
    const uint32_t val1 =
        (static_cast<uint32_t>(c1_4[0]) << 8) | (static_cast<uint32_t>(c1_4[1]) << 4) | c1_4[2];
    const uint32_t val2 =
        (static_cast<uint32_t>(c2_4[0]) << 8) | (static_cast<uint32_t>(c2_4[1]) << 4) | c2_4[2];
    if (val1 != val2) {
        for (int di = 0; di < 8; ++di) {
            const bool want_ge = (di & 1) == 1;
            const uint8_t* a4 = ((val1 >= val2) == want_ge) ? c1_4 : c2_4;
            const uint8_t* b4 = ((val1 >= val2) == want_ge) ? c2_4 : c1_4;
            const uint8_t base1[3] = {extend_4to8(a4[0]), extend_4to8(a4[1]), extend_4to8(a4[2])};
            const uint8_t base2[3] = {extend_4to8(b4[0]), extend_4to8(b4[1]), extend_4to8(b4[2])};
            const int d = kEtc2ThDist[di];
            const uint8_t pal[4][3] = {
                {clamp_u8(static_cast<int>(base1[0]) + d), clamp_u8(static_cast<int>(base1[1]) + d),
                 clamp_u8(static_cast<int>(base1[2]) + d)},
                {clamp_u8(static_cast<int>(base1[0]) - d), clamp_u8(static_cast<int>(base1[1]) - d),
                 clamp_u8(static_cast<int>(base1[2]) - d)},
                {clamp_u8(static_cast<int>(base2[0]) + d), clamp_u8(static_cast<int>(base2[1]) + d),
                 clamp_u8(static_cast<int>(base2[2]) + d)},
                {clamp_u8(static_cast<int>(base2[0]) - d), clamp_u8(static_cast<int>(base2[1]) - d),
                 clamp_u8(static_cast<int>(base2[2]) - d)},
            };
            uint16_t msb = 0, lsb = 0;
            uint32_t err = 0;
            if (match_palette4(rgb, weights, pal, best_err, msb, lsb, err)) {
                best_err = err;
                best_word = pack_h_word(a4, b4, static_cast<uint8_t>(di), msb, lsb);
            }
        }
    }
}

uint64_t encode_etc2_rgb_block(const uint8_t rgb[16][3], const uint8_t alpha[16], uint8_t min_a,
                               uint8_t max_a) {
    bool all_equal = true;
    const uint8_t r0 = rgb[0][0], g0 = rgb[0][1], b0 = rgb[0][2];
    for (int p = 1; p < 16; ++p) {
        if (rgb[p][0] != r0 || rgb[p][1] != g0 || rgb[p][2] != b0) {
            all_equal = false;
            break;
        }
    }
    if (all_equal) {
        return encode_constant_rgb_block(rgb[0]);
    }

    const bool has_mixed_alpha = (min_a == 0 && max_a > 0);
    uint32_t weights[16];
    for (int p = 0; p < 16; ++p) {
        weights[p] = (has_mixed_alpha && alpha[p] == 0) ? 1U : (has_mixed_alpha ? 64U : 1U);
    }

    uint64_t best_word = 0;
    uint32_t best_err = try_encode_planar(rgb, weights, best_word);
    if (best_err == 0)
        return best_word;

    for (int flip = 0; flip <= 1; ++flip) {
        uint64_t diff_w = 0;
        const uint32_t diff_err =
            try_encode_diff_or_indiv(rgb, alpha, weights, has_mixed_alpha, flip != 0, true, diff_w);
        if (diff_err < best_err) {
            best_err = diff_err;
            best_word = diff_w;
            if (best_err == 0)
                return best_word;
        }
        uint64_t ind_w = 0;
        const uint32_t ind_err =
            try_encode_diff_or_indiv(rgb, alpha, weights, has_mixed_alpha, flip != 0, false, ind_w);
        if (ind_err < best_err) {
            best_err = ind_err;
            best_word = ind_w;
            if (best_err == 0)
                return best_word;
        }
    }

    const uint32_t th_threshold = has_mixed_alpha ? 4096U : 64U;
    if (best_err > th_threshold) {
        try_encode_t_and_h(rgb, alpha, weights, has_mixed_alpha, best_err, best_word);
    }

    return best_word;
}

}  // namespace

void encode_etc2_rgba8_argb_block_rows(const uint32_t* argb, int width, uint8_t* out,
                                       int block_row_begin, int block_row_end) {
    const int blocks_x = width >> 2;
    const size_t stride = static_cast<size_t>(width);
    for (int by = block_row_begin; by < block_row_end; ++by) {
        const uint32_t* row0 = argb + static_cast<size_t>(by) * 4U * stride;
        const uint32_t* row1 = row0 + stride;
        const uint32_t* row2 = row1 + stride;
        const uint32_t* row3 = row2 + stride;
        uint8_t* dst_row = out + static_cast<size_t>(by) * static_cast<size_t>(blocks_x) * 16U;

        for (int bx = 0; bx < blocks_x; ++bx) {
            const int x0 = bx * 4;
            uint8_t rgb[16][3];
            uint8_t alpha[16];
            for (int x = 0; x < 4; ++x) {
                const uint32_t px[4] = {row0[x0 + x], row1[x0 + x], row2[x0 + x], row3[x0 + x]};
                const int base = x * 4;
                for (int y = 0; y < 4; ++y) {
                    const uint32_t p = px[y];
                    rgb[base + y][0] = static_cast<uint8_t>(p >> 16);
                    rgb[base + y][1] = static_cast<uint8_t>(p >> 8);
                    rgb[base + y][2] = static_cast<uint8_t>(p);
                    alpha[base + y] = static_cast<uint8_t>(p >> 24);
                }
            }

            uint8_t min_a = 255;
            uint8_t max_a = 0;
            const uint64_t alpha_word = encode_eac_alpha_block(alpha, min_a, max_a);
            const uint64_t rgb_word = encode_etc2_rgb_block(rgb, alpha, min_a, max_a);
            uint8_t* dst = dst_row + static_cast<size_t>(bx) * 16U;
            store_be64(dst, alpha_word);
            store_be64(dst + 8, rgb_word);
        }
    }
}

}  // namespace mirage_etc2
