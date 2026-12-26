#include <jni.h>
#include <android/bitmap.h>
#if defined(__aarch64__)
#include <arm_neon.h>
#endif
#include <math.h>
#include <pthread.h>
#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>

extern int luma_ghostty_dot_lock(uint64_t generation, const uint8_t **out_ptr,
                                 size_t *out_len, uint32_t *out_w, uint32_t *out_h);
extern void luma_ghostty_dot_unlock(void);

enum {
    GLOW_CELL = 4,
    MAX_SIDE = 4096,
    MAX_DOT_BYTES = 4 * 1024 * 1024,
    ENCODE_STEPS = 4097,
    STACK_GLOW_COLS = 256,
    STACK_STRIP_BYTES = 24576
};

static const uint32_t LEVEL_ONE = 0xff000000u;
static const uint32_t LEVEL_TWO = 0xff808080u;
static const uint32_t LEVEL_FOUR = 0xffffffffu;

static pthread_once_t tables_once = PTHREAD_ONCE_INIT;
static uint16_t linear_from_srgb[256];
static uint8_t srgb_from_linear[ENCODE_STEPS];

static void build_tables(void) {
    for (int i = 0; i < 256; i++) {
        double value = i / 255.0;
        double light = value <= 0.04045 ? value / 12.92 : pow((value + 0.055) / 1.055, 2.4);
        linear_from_srgb[i] = (uint16_t)lround(light * 65535.0);
    }
    for (int i = 0; i < ENCODE_STEPS; i++) {
        double light = i / (double)(ENCODE_STEPS - 1);
        double value = light <= 0.0031308 ? light * 12.92 : 1.055 * pow(light, 1.0 / 2.4) - 0.055;
        srgb_from_linear[i] = (uint8_t)lround(value * 255.0);
    }
}

typedef struct {
    uint8_t *pixels;
    uint32_t stride;
} Surface;

static bool lock_surface(JNIEnv *env, jobject bitmap, uint32_t width, uint32_t height, Surface *surface) {
    AndroidBitmapInfo info;
    void *pixels = NULL;
    if (!bitmap || width == 0 || height == 0 || width > MAX_SIDE || height > MAX_SIDE ||
        AndroidBitmap_getInfo(env, bitmap, &info) != ANDROID_BITMAP_RESULT_SUCCESS ||
        info.format != ANDROID_BITMAP_FORMAT_RGBA_8888 || info.width != width || info.height != height ||
        (info.stride & 3u) != 0 || (size_t)info.stride < (size_t)width * 4u ||
        AndroidBitmap_lockPixels(env, bitmap, &pixels) != ANDROID_BITMAP_RESULT_SUCCESS)
        return false;
    if (!pixels || ((uintptr_t)pixels & 3u) != 0u) {
        AndroidBitmap_unlockPixels(env, bitmap);
        return false;
    }
    surface->pixels = (uint8_t *)pixels;
    surface->stride = info.stride;
    return true;
}

static inline uint32_t *surface_row(const Surface *surface, uint32_t y) {
    return (uint32_t *)(void *)(surface->pixels + (size_t)y * surface->stride);
}

static void expand_row(const uint8_t *restrict in, uint32_t *restrict out, uint32_t width) {
    uint32_t x = 0;
#if defined(__aarch64__)
    const uint8x16_t alpha16 = vdupq_n_u8(255);
    for (; x + 32u <= width; x += 32u) {
        uint8x16x3_t rgb0 = vld3q_u8(in + (size_t)x * 3u);
        uint8x16x3_t rgb1 = vld3q_u8(in + (size_t)(x + 16u) * 3u);
        uint8x16x4_t rgba0 = {{rgb0.val[0], rgb0.val[1], rgb0.val[2], alpha16}};
        uint8x16x4_t rgba1 = {{rgb1.val[0], rgb1.val[1], rgb1.val[2], alpha16}};
        vst4q_u8((uint8_t *)(out + x), rgba0);
        vst4q_u8((uint8_t *)(out + x + 16u), rgba1);
    }
    if (x + 16u <= width) {
        uint8x16x3_t rgb = vld3q_u8(in + (size_t)x * 3u);
        uint8x16x4_t rgba = {{rgb.val[0], rgb.val[1], rgb.val[2], alpha16}};
        vst4q_u8((uint8_t *)(out + x), rgba);
        x += 16u;
    }
    if (x + 8u <= width) {
        uint8x8x3_t rgb = vld3_u8(in + (size_t)x * 3u);
        uint8x8x4_t rgba = {{rgb.val[0], rgb.val[1], rgb.val[2], vget_low_u8(alpha16)}};
        vst4_u8((uint8_t *)(out + x), rgba);
        x += 8u;
    }
#endif
    for (; x < width; x++) {
        const uint8_t *p = in + (size_t)x * 3u;
        out[x] = 0xff000000u | ((uint32_t)p[2] << 16) | ((uint32_t)p[1] << 8) | p[0];
    }
}

static void measure_blocks_4rows(
        const uint32_t *d0, const uint32_t *d1, const uint32_t *d2, const uint32_t *d3,
        uint32_t *s0, uint32_t *s1, uint32_t *s2, uint32_t *s3, uint32_t width) {
    uint32_t x = 0;
#if defined(__aarch64__)
    const uint32x4_t v_zero = vdupq_n_u32(0);
    const uint32x4_t v_one = vdupq_n_u32(LEVEL_ONE);
    const uint32x4_t v_two = vdupq_n_u32(LEVEL_TWO);
    const uint32x4_t v_four = vdupq_n_u32(LEVEL_FOUR);
    for (; x + 8u <= width; x += 8u) {
        uint32x4_t a0 = vld1q_u32(d0 + x);
        uint32x4_t a1 = vld1q_u32(d1 + x);
        uint32x4_t a2 = vld1q_u32(d2 + x);
        uint32x4_t a3 = vld1q_u32(d3 + x);
        uint32x4_t b0 = vld1q_u32(d0 + x + 4u);
        uint32x4_t b1 = vld1q_u32(d1 + x + 4u);
        uint32x4_t b2 = vld1q_u32(d2 + x + 4u);
        uint32x4_t b3 = vld1q_u32(d3 + x + 4u);

        uint32x4_t ta_v = vceqq_u32(a0, a1);
        uint32x4_t ta_eq = vandq_u32(vceqq_u32(a0, vrev64q_u32(a0)), vandq_u32(ta_v, vrev64q_u32(ta_v)));
        uint32x4_t ba_v = vceqq_u32(a2, a3);
        uint32x4_t ba_eq = vandq_u32(vceqq_u32(a2, vrev64q_u32(a2)), vandq_u32(ba_v, vrev64q_u32(ba_v)));

        uint32x4_t tb_v = vceqq_u32(b0, b1);
        uint32x4_t tb_eq = vandq_u32(vceqq_u32(b0, vrev64q_u32(b0)), vandq_u32(tb_v, vrev64q_u32(tb_v)));
        uint32x4_t bb_v = vceqq_u32(b2, b3);
        uint32x4_t bb_eq = vandq_u32(vceqq_u32(b2, vrev64q_u32(b2)), vandq_u32(bb_v, vrev64q_u32(bb_v)));

        uint32x4_t ref_a = vdupq_laneq_u32(a0, 0);
        uint32x4_t diff_a = vorrq_u32(
            vorrq_u32(veorq_u32(a0, ref_a), veorq_u32(a1, ref_a)),
            vorrq_u32(veorq_u32(a2, ref_a), veorq_u32(a3, ref_a)));
        uint32x4_t eq4_a = vceqq_u32(diff_a, v_zero);
        eq4_a = vandq_u32(eq4_a, vrev64q_u32(eq4_a));
        eq4_a = vandq_u32(eq4_a, vextq_u32(eq4_a, eq4_a, 2));

        uint32x4_t ref_b = vdupq_laneq_u32(b0, 0);
        uint32x4_t diff_b = vorrq_u32(
            vorrq_u32(veorq_u32(b0, ref_b), veorq_u32(b1, ref_b)),
            vorrq_u32(veorq_u32(b2, ref_b), veorq_u32(b3, ref_b)));
        uint32x4_t eq4_b = vceqq_u32(diff_b, v_zero);
        eq4_b = vandq_u32(eq4_b, vrev64q_u32(eq4_b));
        eq4_b = vandq_u32(eq4_b, vextq_u32(eq4_b, eq4_b, 2));

        uint32x4_t top_a = vbslq_u32(eq4_a, v_four, vbslq_u32(ta_eq, v_two, v_one));
        uint32x4_t bot_a = vbslq_u32(eq4_a, v_four, vbslq_u32(ba_eq, v_two, v_one));
        uint32x4_t top_b = vbslq_u32(eq4_b, v_four, vbslq_u32(tb_eq, v_two, v_one));
        uint32x4_t bot_b = vbslq_u32(eq4_b, v_four, vbslq_u32(bb_eq, v_two, v_one));
        vst1q_u32(s0 + x, top_a);
        vst1q_u32(s0 + x + 4u, top_b);
        vst1q_u32(s1 + x, top_a);
        vst1q_u32(s1 + x + 4u, top_b);
        vst1q_u32(s2 + x, bot_a);
        vst1q_u32(s2 + x + 4u, bot_b);
        vst1q_u32(s3 + x, bot_a);
        vst1q_u32(s3 + x + 4u, bot_b);
    }
    if (x + 4u <= width) {
        uint32x4_t r0 = vld1q_u32(d0 + x);
        uint32x4_t r1 = vld1q_u32(d1 + x);
        uint32x4_t r2 = vld1q_u32(d2 + x);
        uint32x4_t r3 = vld1q_u32(d3 + x);

        uint32x4_t t_v = vceqq_u32(r0, r1);
        uint32x4_t t_eq = vandq_u32(vceqq_u32(r0, vrev64q_u32(r0)), vandq_u32(t_v, vrev64q_u32(t_v)));
        uint32x4_t b_v = vceqq_u32(r2, r3);
        uint32x4_t b_eq = vandq_u32(vceqq_u32(r2, vrev64q_u32(r2)), vandq_u32(b_v, vrev64q_u32(b_v)));

        uint32x4_t ref = vdupq_laneq_u32(r0, 0);
        uint32x4_t diff = vorrq_u32(
            vorrq_u32(veorq_u32(r0, ref), veorq_u32(r1, ref)),
            vorrq_u32(veorq_u32(r2, ref), veorq_u32(r3, ref)));
        uint32x4_t eq4 = vceqq_u32(diff, v_zero);
        eq4 = vandq_u32(eq4, vrev64q_u32(eq4));
        eq4 = vandq_u32(eq4, vextq_u32(eq4, eq4, 2));

        uint32x4_t top_sz = vbslq_u32(eq4, v_four, vbslq_u32(t_eq, v_two, v_one));
        uint32x4_t bot_sz = vbslq_u32(eq4, v_four, vbslq_u32(b_eq, v_two, v_one));
        vst1q_u32(s0 + x, top_sz);
        vst1q_u32(s1 + x, top_sz);
        vst1q_u32(s2 + x, bot_sz);
        vst1q_u32(s3 + x, bot_sz);
        x += 4u;
    }
#else
    for (; x + 4u <= width; x += 4u) {
        uint32_t c00 = d0[x], c02 = d0[x + 2u], c20 = d2[x], c22 = d2[x + 2u];
        bool tl = (((c00 ^ d0[x + 1u]) | (c00 ^ d1[x]) | (c00 ^ d1[x + 1u])) == 0);
        bool tr = (((c02 ^ d0[x + 3u]) | (c02 ^ d1[x + 2u]) | (c02 ^ d1[x + 3u])) == 0);
        bool bl = (((c20 ^ d2[x + 1u]) | (c20 ^ d3[x]) | (c20 ^ d3[x + 1u])) == 0);
        bool br = (((c22 ^ d2[x + 3u]) | (c22 ^ d3[x + 2u]) | (c22 ^ d3[x + 3u])) == 0);
        if (tl && tr && bl && br && c00 == c02 && c00 == c20 && c00 == c22) {
            for (uint32_t k = 0; k < 4u; k++) s0[x + k] = s1[x + k] = s2[x + k] = s3[x + k] = LEVEL_FOUR;
        } else {
            uint32_t vl = tl ? LEVEL_TWO : LEVEL_ONE, vr = tr ? LEVEL_TWO : LEVEL_ONE;
            uint32_t vbl = bl ? LEVEL_TWO : LEVEL_ONE, vbr = br ? LEVEL_TWO : LEVEL_ONE;
            s0[x] = s0[x + 1u] = s1[x] = s1[x + 1u] = vl;
            s0[x + 2u] = s0[x + 3u] = s1[x + 2u] = s1[x + 3u] = vr;
            s2[x] = s2[x + 1u] = s3[x] = s3[x + 1u] = vbl;
            s2[x + 2u] = s2[x + 3u] = s3[x + 2u] = s3[x + 3u] = vbr;
        }
    }
#endif
    if (x + 2u <= width) {
        uint32_t ct = d0[x], cb = d2[x];
        uint32_t vt = (((ct ^ d0[x + 1u]) | (ct ^ d1[x]) | (ct ^ d1[x + 1u])) == 0) ? LEVEL_TWO : LEVEL_ONE;
        uint32_t vb = (((cb ^ d2[x + 1u]) | (cb ^ d3[x]) | (cb ^ d3[x + 1u])) == 0) ? LEVEL_TWO : LEVEL_ONE;
        s0[x] = s0[x + 1u] = s1[x] = s1[x + 1u] = vt;
        s2[x] = s2[x + 1u] = s3[x] = s3[x + 1u] = vb;
        x += 2u;
    }
    if (x < width) {
        s0[x] = s1[x] = s2[x] = s3[x] = LEVEL_ONE;
    }
}

static void measure_blocks_tail(const Surface *dots, const Surface *sizes, uint32_t y0, uint32_t count, uint32_t width) {
    uint32_t y = y0;
    if (count >= 2u) {
        const uint32_t *d0 = surface_row(dots, y), *d1 = surface_row(dots, y + 1u);
        uint32_t *s0 = surface_row(sizes, y), *s1 = surface_row(sizes, y + 1u);
        uint32_t x = 0;
        for (; x + 2u <= width; x += 2u) {
            uint32_t c = d0[x];
            uint32_t v = (((c ^ d0[x + 1u]) | (c ^ d1[x]) | (c ^ d1[x + 1u])) == 0) ? LEVEL_TWO : LEVEL_ONE;
            s0[x] = s0[x + 1u] = s1[x] = s1[x + 1u] = v;
        }
        if (x < width) s0[x] = s1[x] = LEVEL_ONE;
        y += 2u;
        count -= 2u;
    }
    if (count == 1u) {
        uint32_t *row = surface_row(sizes, y);
        for (uint32_t x = 0; x < width; x++) row[x] = LEVEL_ONE;
    }
}

static void accumulate_brightness_rows(const uint8_t *rgb, uint32_t row_count, uint32_t width,
                                       uint64_t *tot_r, uint64_t *tot_g, uint64_t *tot_b) {
    const uint16_t *lut = linear_from_srgb;
    uint64_t sr = *tot_r, sg = *tot_g, sb = *tot_b;
    size_t pixels = (size_t)row_count * width;
    size_t i = 0;
    const uint8_t *p = rgb;
    for (; i + 4u <= pixels; i += 4u, p += 12) {
        sr += (uint32_t)lut[p[0]] + lut[p[3]] + lut[p[6]] + lut[p[9]];
        sg += (uint32_t)lut[p[1]] + lut[p[4]] + lut[p[7]] + lut[p[10]];
        sb += (uint32_t)lut[p[2]] + lut[p[5]] + lut[p[8]] + lut[p[11]];
    }
    for (; i < pixels; i++, p += 3) {
        sr += lut[p[0]];
        sg += lut[p[1]];
        sb += lut[p[2]];
    }
    *tot_r = sr;
    *tot_g = sg;
    *tot_b = sb;
}

static void downsample_glow_band(const uint8_t *rgb, uint32_t cell_h, uint32_t width,
                                 uint32_t *raw_row, uint32_t glow_cols,
                                 uint64_t *tot_r, uint64_t *tot_g, uint64_t *tot_b) {
    const uint16_t *lut = linear_from_srgb;
    const size_t row_bytes = (size_t)width * 3u;
    uint64_t sr = *tot_r, sg = *tot_g, sb = *tot_b;
    uint32_t full_cells = width >> 2;

    if (cell_h == 4u) {
        const uint8_t *r0 = rgb;
        const uint8_t *r1 = rgb + row_bytes;
        const uint8_t *r2 = rgb + row_bytes * 2u;
        const uint8_t *r3 = rgb + row_bytes * 3u;
        const uint8_t *p0 = r0;
        const uint8_t *p1 = r1;
        const uint8_t *p2 = r2;
        const uint8_t *p3 = r3;
        uint32_t *dst = raw_row;
        for (uint32_t cx = 0; cx < full_cells; cx++, p0 += 12, p1 += 12, p2 += 12, p3 += 12, dst += 4) {
            uint32_t r_01 = ((uint32_t)lut[p0[0]] + lut[p0[3]]) + ((uint32_t)lut[p0[6]] + lut[p0[9]])
                          + ((uint32_t)lut[p1[0]] + lut[p1[3]]) + ((uint32_t)lut[p1[6]] + lut[p1[9]]);
            uint32_t r_23 = ((uint32_t)lut[p2[0]] + lut[p2[3]]) + ((uint32_t)lut[p2[6]] + lut[p2[9]])
                          + ((uint32_t)lut[p3[0]] + lut[p3[3]]) + ((uint32_t)lut[p3[6]] + lut[p3[9]]);
            uint32_t g_01 = ((uint32_t)lut[p0[1]] + lut[p0[4]]) + ((uint32_t)lut[p0[7]] + lut[p0[10]])
                          + ((uint32_t)lut[p1[1]] + lut[p1[4]]) + ((uint32_t)lut[p1[7]] + lut[p1[10]]);
            uint32_t g_23 = ((uint32_t)lut[p2[1]] + lut[p2[4]]) + ((uint32_t)lut[p2[7]] + lut[p2[10]])
                          + ((uint32_t)lut[p3[1]] + lut[p3[4]]) + ((uint32_t)lut[p3[7]] + lut[p3[10]]);
            uint32_t b_01 = ((uint32_t)lut[p0[2]] + lut[p0[5]]) + ((uint32_t)lut[p0[8]] + lut[p0[11]])
                          + ((uint32_t)lut[p1[2]] + lut[p1[5]]) + ((uint32_t)lut[p1[8]] + lut[p1[11]]);
            uint32_t b_23 = ((uint32_t)lut[p2[2]] + lut[p2[5]]) + ((uint32_t)lut[p2[8]] + lut[p2[11]])
                          + ((uint32_t)lut[p3[2]] + lut[p3[5]]) + ((uint32_t)lut[p3[8]] + lut[p3[11]]);
            uint32_t cr = r_01 + r_23;
            uint32_t cg = g_01 + g_23;
            uint32_t cb = b_01 + b_23;
            sr += cr;
            sg += cg;
            sb += cb;
            dst[0] = cr >> 4;
            dst[1] = cg >> 4;
            dst[2] = cb >> 4;
            dst[3] = 0;
        }
        if (full_cells < glow_cols) {
            uint32_t rem_w = width - (full_cells << 2);
            uint32_t cr = 0, cg = 0, cb = 0;
            for (uint32_t dy = 0; dy < 4u; dy++) {
                const uint8_t *p = rgb + (size_t)dy * row_bytes + (size_t)full_cells * 12u;
                for (uint32_t dx = 0; dx < rem_w; dx++, p += 3) {
                    cr += lut[p[0]];
                    cg += lut[p[1]];
                    cb += lut[p[2]];
                }
            }
            sr += cr;
            sg += cg;
            sb += cb;
            uint32_t area = 4u * rem_w;
            uint32_t *dst = raw_row + (size_t)full_cells * 4u;
            dst[0] = cr / area;
            dst[1] = cg / area;
            dst[2] = cb / area;
            dst[3] = 0;
        }
    } else {
        for (uint32_t cx = 0; cx < glow_cols; cx++) {
            uint32_t x0 = cx << 2;
            uint32_t cw = width - x0 < GLOW_CELL ? width - x0 : GLOW_CELL;
            uint32_t cr = 0, cg = 0, cb = 0;
            for (uint32_t dy = 0; dy < cell_h; dy++) {
                const uint8_t *p = rgb + (size_t)dy * row_bytes + (size_t)x0 * 3u;
                for (uint32_t dx = 0; dx < cw; dx++, p += 3) {
                    cr += lut[p[0]];
                    cg += lut[p[1]];
                    cb += lut[p[2]];
                }
            }
            sr += cr;
            sg += cg;
            sb += cb;
            uint32_t area = cell_h * cw;
            uint32_t *dst = raw_row + (size_t)cx * 4u;
            dst[0] = cr / area;
            dst[1] = cg / area;
            dst[2] = cb / area;
            dst[3] = 0;
        }
    }
    *tot_r = sr;
    *tot_g = sg;
    *tot_b = sb;
}

static void blur_glow_horiz(const uint32_t *restrict raw_row, uint32_t *restrict out_row, uint32_t glow_cols) {
    if (glow_cols == 1u) {
#if defined(__aarch64__)
        uint32x4_t m = vld1q_u32(raw_row);
        vst1q_u32(out_row, vshlq_n_u32(m, 2));
#else
        out_row[0] = raw_row[0] << 2;
        out_row[1] = raw_row[1] << 2;
        out_row[2] = raw_row[2] << 2;
        out_row[3] = 0;
#endif
        return;
    }
#if defined(__aarch64__)
    {
        uint32x4_t m = vld1q_u32(raw_row);
        uint32x4_t r = vld1q_u32(raw_row + 4);
        vst1q_u32(out_row, vaddq_u32(vaddq_u32(m, r), vshlq_n_u32(m, 1)));
    }
    for (uint32_t x = 1u; x + 1u < glow_cols; x++) {
        uint32x4_t l = vld1q_u32(raw_row + (size_t)(x - 1u) * 4u);
        uint32x4_t m = vld1q_u32(raw_row + (size_t)x * 4u);
        uint32x4_t r = vld1q_u32(raw_row + (size_t)(x + 1u) * 4u);
        vst1q_u32(out_row + (size_t)x * 4u, vaddq_u32(vaddq_u32(l, r), vshlq_n_u32(m, 1)));
    }
    {
        uint32_t last = glow_cols - 1u;
        uint32x4_t l = vld1q_u32(raw_row + (size_t)(last - 1u) * 4u);
        uint32x4_t m = vld1q_u32(raw_row + (size_t)last * 4u);
        vst1q_u32(out_row + (size_t)last * 4u, vaddq_u32(vaddq_u32(l, m), vshlq_n_u32(m, 1)));
    }
#else
    for (uint32_t x = 0; x < glow_cols; x++) {
        uint32_t left = x ? x - 1u : 0u;
        uint32_t right = x + 1u < glow_cols ? x + 1u : x;
        for (uint32_t c = 0; c < 3u; c++) {
            out_row[x * 4u + c] = raw_row[left * 4u + c] + 2u * raw_row[x * 4u + c] + raw_row[right * 4u + c];
        }
        out_row[x * 4u + 3u] = 0;
    }
#endif
}

static void emit_glow_row(const uint32_t *up, const uint32_t *mid, const uint32_t *down,
                          uint32_t *restrict out, uint32_t glow_cols) {
    const uint8_t *enc = srgb_from_linear;
#if defined(__aarch64__)
    uint32_t x = 0;
    for (; x + 2u <= glow_cols; x += 2u) {
        size_t o0 = (size_t)x * 4u;
        size_t o1 = o0 + 4u;
        uint32x4_t s0 = vaddq_u32(vaddq_u32(vld1q_u32(up + o0), vld1q_u32(down + o0)),
                                  vshlq_n_u32(vld1q_u32(mid + o0), 1));
        uint32x4_t s1 = vaddq_u32(vaddq_u32(vld1q_u32(up + o1), vld1q_u32(down + o1)),
                                  vshlq_n_u32(vld1q_u32(mid + o1), 1));
        uint32x4_t i0 = vrshrq_n_u32(s0, 8);
        uint32x4_t i1 = vrshrq_n_u32(s1, 8);
        uint32_t r0 = enc[vgetq_lane_u32(i0, 0)], g0 = enc[vgetq_lane_u32(i0, 1)], b0 = enc[vgetq_lane_u32(i0, 2)];
        uint32_t r1 = enc[vgetq_lane_u32(i1, 0)], g1 = enc[vgetq_lane_u32(i1, 1)], b1 = enc[vgetq_lane_u32(i1, 2)];
        out[x] = 0xff000000u | (b0 << 16) | (g0 << 8) | r0;
        out[x + 1u] = 0xff000000u | (b1 << 16) | (g1 << 8) | r1;
    }
    if (x < glow_cols) {
        size_t off = (size_t)x * 4u;
        uint32x4_t sum = vaddq_u32(vaddq_u32(vld1q_u32(up + off), vld1q_u32(down + off)),
                                   vshlq_n_u32(vld1q_u32(mid + off), 1));
        uint32x4_t idx = vrshrq_n_u32(sum, 8);
        uint32_t r = enc[vgetq_lane_u32(idx, 0)];
        uint32_t g = enc[vgetq_lane_u32(idx, 1)];
        uint32_t b = enc[vgetq_lane_u32(idx, 2)];
        out[x] = 0xff000000u | (b << 16) | (g << 8) | r;
    }
#else
    for (uint32_t x = 0; x < glow_cols; x++) {
        size_t off = (size_t)x * 4u;
        uint32_t r = enc[(up[off] + 2u * mid[off] + down[off] + 128u) >> 8];
        uint32_t g = enc[(up[off + 1u] + 2u * mid[off + 1u] + down[off + 1u] + 128u) >> 8];
        uint32_t b = enc[(up[off + 2u] + 2u * mid[off + 2u] + down[off + 2u] + 128u) >> 8];
        out[x] = 0xff000000u | (b << 16) | (g << 8) | r;
    }
#endif
}

typedef struct {
    const uint8_t *direct_rgb;
    JNIEnv *env;
    jbyteArray array;
} RgbSource;

static float upload_pipeline(const RgbSource *src, uint32_t columns, uint32_t rows,
                             const Surface *dots, const Surface *sizes, const Surface *glow,
                             bool need_brightness) {
    const size_t row_bytes = (size_t)columns * 3u;
    const uint32_t glow_cols = (columns + GLOW_CELL - 1u) / GLOW_CELL;
    const uint32_t glow_rows = (rows + GLOW_CELL - 1u) / GLOW_CELL;
    const bool has_glow = glow->pixels != NULL;
    const bool has_sizes = sizes->pixels != NULL;

    uint32_t stack_glow[4u * STACK_GLOW_COLS * 4u] __attribute__((aligned(16)));
    uint32_t *glow_mem = NULL;
    uint32_t *raw_row = NULL;
    uint32_t *ring[3] = {NULL, NULL, NULL};
    if (has_glow) {
        size_t row_elems = (size_t)glow_cols * 4u;
        if (glow_cols <= STACK_GLOW_COLS) {
            raw_row = stack_glow;
        } else {
            glow_mem = (uint32_t *)malloc(4u * row_elems * sizeof(uint32_t));
            if (!glow_mem) return -1.0f;
            raw_row = glow_mem;
        }
        ring[0] = raw_row + row_elems;
        ring[1] = ring[0] + row_elems;
        ring[2] = ring[1] + row_elems;
    }

    uint8_t stack_strip[STACK_STRIP_BYTES] __attribute__((aligned(16)));
    uint8_t *heap_strip = NULL;
    uint8_t *strip_buf = NULL;
    uint32_t strip_max_rows = 0;
    if (!src->direct_rgb) {
        if (row_bytes * 4u <= STACK_STRIP_BYTES) {
            strip_buf = stack_strip;
            strip_max_rows = (uint32_t)(STACK_STRIP_BYTES / row_bytes) & ~3u;
            if (strip_max_rows < 4u) strip_max_rows = 4u;
        } else {
            heap_strip = (uint8_t *)malloc(row_bytes * 4u);
            if (!heap_strip) {
                free(glow_mem);
                return -1.0f;
            }
            strip_buf = heap_strip;
            strip_max_rows = 4u;
        }
    }

    uint64_t tot_r = 0, tot_g = 0, tot_b = 0;
    uint32_t buffered_y = 0, buffered_end = 0;

    for (uint32_t gy = 0; gy < glow_rows; gy++) {
        uint32_t y0 = gy * GLOW_CELL;
        uint32_t cell_h = rows - y0 < GLOW_CELL ? rows - y0 : GLOW_CELL;
        const uint8_t *band_rgb;
        if (src->direct_rgb) {
            band_rgb = src->direct_rgb + (size_t)y0 * row_bytes;
        } else {
            if (y0 >= buffered_end) {
                uint32_t take = rows - y0 < strip_max_rows ? rows - y0 : strip_max_rows;
                (*src->env)->GetByteArrayRegion(
                    src->env, src->array,
                    (jsize)((size_t)y0 * row_bytes),
                    (jsize)((size_t)take * row_bytes),
                    (jbyte *)strip_buf);
                buffered_y = y0;
                buffered_end = y0 + take;
            }
            band_rgb = strip_buf + (size_t)(y0 - buffered_y) * row_bytes;
        }

        for (uint32_t dy = 0; dy < cell_h; dy++) {
            expand_row(band_rgb + (size_t)dy * row_bytes, surface_row(dots, y0 + dy), columns);
        }

        if (has_sizes) {
            if (cell_h == 4u) {
                measure_blocks_4rows(
                    surface_row(dots, y0), surface_row(dots, y0 + 1u),
                    surface_row(dots, y0 + 2u), surface_row(dots, y0 + 3u),
                    surface_row(sizes, y0), surface_row(sizes, y0 + 1u),
                    surface_row(sizes, y0 + 2u), surface_row(sizes, y0 + 3u),
                    columns);
            } else {
                measure_blocks_tail(dots, sizes, y0, cell_h, columns);
            }
        }

        if (has_glow) {
            downsample_glow_band(band_rgb, cell_h, columns, raw_row, glow_cols, &tot_r, &tot_g, &tot_b);
            blur_glow_horiz(raw_row, ring[gy % 3u], glow_cols);
            if (gy == 1u) {
                emit_glow_row(ring[0], ring[0], ring[1], surface_row(glow, 0), glow_cols);
            } else if (gy >= 2u) {
                emit_glow_row(ring[(gy - 2u) % 3u], ring[(gy - 1u) % 3u], ring[gy % 3u],
                              surface_row(glow, gy - 1u), glow_cols);
            }
        } else if (need_brightness) {
            accumulate_brightness_rows(band_rgb, cell_h, columns, &tot_r, &tot_g, &tot_b);
        }
    }

    if (has_glow) {
        if (glow_rows == 1u) {
            emit_glow_row(ring[0], ring[0], ring[0], surface_row(glow, 0), glow_cols);
        } else {
            emit_glow_row(ring[(glow_rows - 2u) % 3u], ring[(glow_rows - 1u) % 3u],
                          ring[(glow_rows - 1u) % 3u], surface_row(glow, glow_rows - 1u), glow_cols);
        }
    }

    free(heap_strip);
    free(glow_mem);

    if (!has_glow && !need_brightness) return 0.0f;
    double luma = 0.2126 * (double)tot_r + 0.7152 * (double)tot_g + 0.0722 * (double)tot_b;
    return (float)(luma / (65535.0 * (double)columns * (double)rows));
}

JNIEXPORT jfloat JNICALL Java_com_termux_terminal_DotPixels_uploadBytes(
        JNIEnv *env, jclass cls, jbyteArray data, jint width, jint height,
        jobject dots_bitmap, jobject sizes_bitmap, jobject glow_bitmap, jboolean need_brightness) {
    (void)cls;
    if (!data || !dots_bitmap || width < 2 || height < 4 || width > MAX_SIDE || height > MAX_SIDE) return -1.0f;
    if (sizes_bitmap && (*env)->IsSameObject(env, dots_bitmap, sizes_bitmap) == JNI_TRUE) return -1.0f;
    if (glow_bitmap && ((*env)->IsSameObject(env, dots_bitmap, glow_bitmap) == JNI_TRUE ||
                        (sizes_bitmap && (*env)->IsSameObject(env, sizes_bitmap, glow_bitmap) == JNI_TRUE))) return -1.0f;
    size_t expected = (size_t)(uint32_t)width * (size_t)(uint32_t)height * 3u;
    if ((size_t)(*env)->GetArrayLength(env, data) != expected) return -1.0f;
    pthread_once(&tables_once, build_tables);

    uint32_t columns = (uint32_t)width, rows = (uint32_t)height;
    Surface dots = {0}, sizes = {0}, glow = {0};
    if (!lock_surface(env, dots_bitmap, columns, rows, &dots)) return -1.0f;
    bool ready = (!sizes_bitmap || lock_surface(env, sizes_bitmap, columns, rows, &sizes)) &&
        (!glow_bitmap || lock_surface(env, glow_bitmap, (columns + GLOW_CELL - 1u) / GLOW_CELL,
                                      (rows + GLOW_CELL - 1u) / GLOW_CELL, &glow));
    float brightness = -1.0f;
    if (ready) {
        RgbSource src = { .direct_rgb = NULL, .env = env, .array = data };
        brightness = upload_pipeline(&src, columns, rows, &dots, &sizes, &glow, need_brightness == JNI_TRUE);
    }
    if (glow.pixels) AndroidBitmap_unlockPixels(env, glow_bitmap);
    if (sizes.pixels) AndroidBitmap_unlockPixels(env, sizes_bitmap);
    AndroidBitmap_unlockPixels(env, dots_bitmap);
    return brightness;
}

JNIEXPORT jfloat JNICALL Java_com_termux_terminal_DotPixels_uploadNative(
        JNIEnv *env, jclass cls, jlong generation, jint width, jint height,
        jobject dots_bitmap, jobject sizes_bitmap, jobject glow_bitmap, jboolean need_brightness) {
    (void)cls;
    if (generation == 0 || !dots_bitmap || width < 2 || height < 4 || width > MAX_SIDE || height > MAX_SIDE) return -1.0f;
    if (sizes_bitmap && (*env)->IsSameObject(env, dots_bitmap, sizes_bitmap) == JNI_TRUE) return -1.0f;
    if (glow_bitmap && ((*env)->IsSameObject(env, dots_bitmap, glow_bitmap) == JNI_TRUE ||
                        (sizes_bitmap && (*env)->IsSameObject(env, sizes_bitmap, glow_bitmap) == JNI_TRUE))) return -1.0f;
    pthread_once(&tables_once, build_tables);

    uint32_t columns = (uint32_t)width, rows = (uint32_t)height;
    size_t expected = (size_t)columns * rows * 3u;
    Surface dots = {0}, sizes = {0}, glow = {0};
    if (!lock_surface(env, dots_bitmap, columns, rows, &dots)) return -1.0f;
    bool ready = (!sizes_bitmap || lock_surface(env, sizes_bitmap, columns, rows, &sizes)) &&
        (!glow_bitmap || lock_surface(env, glow_bitmap, (columns + GLOW_CELL - 1u) / GLOW_CELL,
                                      (rows + GLOW_CELL - 1u) / GLOW_CELL, &glow));
    float brightness = -1.0f;
    if (ready) {
        const uint8_t *ptr = NULL;
        size_t len = 0;
        uint32_t reg_w = 0, reg_h = 0;
        if (luma_ghostty_dot_lock((uint64_t)generation, &ptr, &len, &reg_w, &reg_h)) {
            if (ptr && reg_w == columns && reg_h == rows && len == expected) {
                RgbSource src = { .direct_rgb = ptr, .env = NULL, .array = NULL };
                brightness = upload_pipeline(&src, columns, rows, &dots, &sizes, &glow, need_brightness == JNI_TRUE);
            }
            luma_ghostty_dot_unlock();
        }
    }
    if (glow.pixels) AndroidBitmap_unlockPixels(env, glow_bitmap);
    if (sizes.pixels) AndroidBitmap_unlockPixels(env, sizes_bitmap);
    AndroidBitmap_unlockPixels(env, dots_bitmap);
    return brightness;
}

JNIEXPORT jbyteArray JNICALL Java_com_termux_terminal_DotPixels_readNative(
        JNIEnv *env, jclass cls, jlong generation, jint expected_length) {
    (void)cls;
    if (generation == 0 || expected_length <= 0 || expected_length > MAX_DOT_BYTES) return NULL;
    jbyteArray out = (*env)->NewByteArray(env, expected_length);
    if (!out) return NULL;
    const uint8_t *ptr = NULL;
    size_t len = 0;
    uint32_t reg_w = 0, reg_h = 0;
    if (!luma_ghostty_dot_lock((uint64_t)generation, &ptr, &len, &reg_w, &reg_h)) {
        (*env)->DeleteLocalRef(env, out);
        return NULL;
    }
    bool ok = ptr != NULL && len == (size_t)expected_length;
    if (ok) {
        (*env)->SetByteArrayRegion(env, out, 0, expected_length, (const jbyte *)ptr);
    }
    luma_ghostty_dot_unlock();
    if (!ok) {
        (*env)->DeleteLocalRef(env, out);
        return NULL;
    }
    return out;
}

static void blend_span(const uint8_t *a, const uint8_t *b, uint8_t *target, size_t bytes, uint32_t weight) {
    size_t i = 0;
#if defined(__aarch64__)
    const uint8_t wb = (uint8_t)weight;
    const uint8_t wa = (uint8_t)(256u - weight);
    const uint8x8_t v_wa = vdup_n_u8(wa);
    const uint8x8_t v_wb = vdup_n_u8(wb);
    const uint8x16_t v_wa_q = vdupq_n_u8(wa);
    const uint8x16_t v_wb_q = vdupq_n_u8(wb);
    for (; i + 32u <= bytes; i += 32u) {
        uint8x16_t a0 = vld1q_u8(a + i);
        uint8x16_t b0 = vld1q_u8(b + i);
        uint8x16_t a1 = vld1q_u8(a + i + 16u);
        uint8x16_t b1 = vld1q_u8(b + i + 16u);
        uint16x8_t lo0 = vmlal_u8(vmull_u8(vget_low_u8(a0), v_wa), vget_low_u8(b0), v_wb);
        uint16x8_t hi0 = vmlal_high_u8(vmull_high_u8(a0, v_wa_q), b0, v_wb_q);
        uint16x8_t lo1 = vmlal_u8(vmull_u8(vget_low_u8(a1), v_wa), vget_low_u8(b1), v_wb);
        uint16x8_t hi1 = vmlal_high_u8(vmull_high_u8(a1, v_wa_q), b1, v_wb_q);
        vst1q_u8(target + i, vcombine_u8(vrshrn_n_u16(lo0, 8), vrshrn_n_u16(hi0, 8)));
        vst1q_u8(target + i + 16u, vcombine_u8(vrshrn_n_u16(lo1, 8), vrshrn_n_u16(hi1, 8)));
    }
    if (i + 16u <= bytes) {
        uint8x16_t a0 = vld1q_u8(a + i);
        uint8x16_t b0 = vld1q_u8(b + i);
        uint16x8_t lo0 = vmlal_u8(vmull_u8(vget_low_u8(a0), v_wa), vget_low_u8(b0), v_wb);
        uint16x8_t hi0 = vmlal_high_u8(vmull_high_u8(a0, v_wa_q), b0, v_wb_q);
        vst1q_u8(target + i, vcombine_u8(vrshrn_n_u16(lo0, 8), vrshrn_n_u16(hi0, 8)));
        i += 16u;
    }
    if (i + 8u <= bytes) {
        uint8x8_t a0 = vld1_u8(a + i);
        uint8x8_t b0 = vld1_u8(b + i);
        uint16x8_t sum = vmlal_u8(vmull_u8(a0, v_wa), b0, v_wb);
        vst1_u8(target + i, vrshrn_n_u16(sum, 8));
        i += 8u;
    }
#endif
    uint32_t inv = 256u - weight;
    for (; i < bytes; i++) {
        target[i] = (uint8_t)(((uint32_t)a[i] * inv + (uint32_t)b[i] * weight + 128u) >> 8);
    }
}

JNIEXPORT jboolean JNICALL Java_com_termux_terminal_DotPixels_blend(
        JNIEnv *env, jclass cls, jobject from_bitmap, jobject to_bitmap, jobject out_bitmap, jint weight) {
    (void)cls;
    AndroidBitmapInfo info;
    if (!from_bitmap || !to_bitmap || !out_bitmap || weight < 0 || weight > 256 ||
        AndroidBitmap_getInfo(env, from_bitmap, &info) != ANDROID_BITMAP_RESULT_SUCCESS ||
        info.format != ANDROID_BITMAP_FORMAT_RGBA_8888 ||
        info.width == 0 || info.height == 0 || info.width > MAX_SIDE || info.height > MAX_SIDE) {
        return JNI_FALSE;
    }

    bool same_ft = (*env)->IsSameObject(env, from_bitmap, to_bitmap) == JNI_TRUE;
    bool same_fo = (*env)->IsSameObject(env, from_bitmap, out_bitmap) == JNI_TRUE;
    bool same_to = (*env)->IsSameObject(env, to_bitmap, out_bitmap) == JNI_TRUE;

    Surface from = {0}, to = {0}, out = {0};
    bool lock_from = lock_surface(env, from_bitmap, info.width, info.height, &from);
    bool lock_to = false, lock_out = false;
    bool ready = lock_from;
    if (ready) {
        if (same_ft) {
            to = from;
        } else {
            lock_to = lock_surface(env, to_bitmap, info.width, info.height, &to);
            ready = lock_to;
        }
    }
    if (ready) {
        if (same_fo) {
            out = from;
        } else if (same_to) {
            out = to;
        } else {
            lock_out = lock_surface(env, out_bitmap, info.width, info.height, &out);
            ready = lock_out;
        }
    }

    if (ready) {
        size_t row_bytes = (size_t)info.width * 4u;
        bool packed = from.stride == row_bytes && to.stride == row_bytes && out.stride == row_bytes;
        if (weight == 0) {
            if (out.pixels != from.pixels) {
                if (packed) {
                    memcpy(out.pixels, from.pixels, row_bytes * info.height);
                } else {
                    for (uint32_t y = 0; y < info.height; y++) {
                        memcpy(surface_row(&out, y), surface_row(&from, y), row_bytes);
                    }
                }
            }
        } else if (weight == 256) {
            if (out.pixels != to.pixels) {
                if (packed) {
                    memcpy(out.pixels, to.pixels, row_bytes * info.height);
                } else {
                    for (uint32_t y = 0; y < info.height; y++) {
                        memcpy(surface_row(&out, y), surface_row(&to, y), row_bytes);
                    }
                }
            }
        } else if (packed) {
            blend_span(from.pixels, to.pixels, out.pixels, row_bytes * info.height, (uint32_t)weight);
        } else {
            for (uint32_t y = 0; y < info.height; y++) {
                blend_span((const uint8_t *)surface_row(&from, y),
                           (const uint8_t *)surface_row(&to, y),
                           (uint8_t *)surface_row(&out, y),
                           row_bytes, (uint32_t)weight);
            }
        }
    }

    if (lock_out) AndroidBitmap_unlockPixels(env, out_bitmap);
    if (lock_to) AndroidBitmap_unlockPixels(env, to_bitmap);
    if (lock_from) AndroidBitmap_unlockPixels(env, from_bitmap);
    return ready ? JNI_TRUE : JNI_FALSE;
}
