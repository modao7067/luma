#include "lumadots.h"

#include <arm_neon.h>
#include <errno.h>
#include <math.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>

#define WAVE_HZ      60.0
#define IDLE_SECONDS 2.5


typedef struct {
    uint64_t s[4];
} rng_t;

static inline uint64_t splitmix64_next(uint64_t *state) {
    uint64_t z = (*state += 0x9e3779b97f4a7c15ULL);
    z = (z ^ (z >> 30)) * 0xbf58476d1ce4e5b9ULL;
    z = (z ^ (z >> 27)) * 0x94d049bb133111ebULL;
    return z ^ (z >> 31);
}

static void rng_seed(rng_t *rng, uint64_t seed) {
    uint64_t st = seed;
    rng->s[0] = splitmix64_next(&st);
    rng->s[1] = splitmix64_next(&st);
    rng->s[2] = splitmix64_next(&st);
    rng->s[3] = splitmix64_next(&st);
}

static inline uint64_t rotl64(uint64_t x, int k) {
    return (x << k) | (x >> (64 - k));
}

static inline uint64_t rng_u64(rng_t *rng) {
    const uint64_t result = rotl64(rng->s[1] * 5ULL, 7) * 9ULL;
    const uint64_t t = rng->s[1] << 17;
    rng->s[2] ^= rng->s[0];
    rng->s[3] ^= rng->s[1];
    rng->s[1] ^= rng->s[2];
    rng->s[0] ^= rng->s[3];
    rng->s[2] ^= t;
    rng->s[3] = rotl64(rng->s[3], 45);
    return result;
}

static inline float rng_uniform(rng_t *rng, float lo, float hi) {
    double u = (double)(rng_u64(rng) >> 11) * (1.0 / 9007199254740992.0);
    return lo + (float)(u * (double)(hi - lo));
}

static void *alloc_aligned64(size_t bytes) {
    if (bytes == 0) bytes = 64;
    if (bytes > SIZE_MAX - 63u) {
        fputs("dots-ripple: allocation size overflow\n", stderr);
        abort();
    }
    size_t sz = (bytes + 63u) & ~(size_t)63u;
    void *p = aligned_alloc(64, sz);
    if (!p) {
        fputs("dots-ripple: out of memory\n", stderr);
        abort();
    }
    return p;
}


static inline void neon_sincos_f32(float32x4_t x, float32x4_t *out_sin, float32x4_t *out_cos) {
    const float32x4_t inv_pio2 = vdupq_n_f32(0.63661977236758134308f);
    const float32x4_t pio2_hi  = vdupq_n_f32(1.57079637050628662109f);
    const float32x4_t pio2_lo  = vdupq_n_f32(-4.37113900018624283e-8f);

    int32x4_t qi = vcvtnq_s32_f32(vmulq_f32(x, inv_pio2));
    float32x4_t qf = vcvtq_f32_s32(qi);

    float32x4_t r = vfmsq_f32(x, qf, pio2_hi);
    r = vfmsq_f32(r, qf, pio2_lo);
    float32x4_t r2 = vmulq_f32(r, r);


    float32x4_t sp = vdupq_n_f32(-1.9515295891e-4f);
    sp = vfmaq_f32(vdupq_n_f32(8.3321608736e-3f), sp, r2);
    sp = vfmaq_f32(vdupq_n_f32(-1.6666654611e-1f), sp, r2);
    sp = vfmaq_f32(r, vmulq_f32(r, r2), sp);


    float32x4_t cp = vdupq_n_f32(2.443315711809948e-5f);
    cp = vfmaq_f32(vdupq_n_f32(-1.388731625493765e-3f), cp, r2);
    cp = vfmaq_f32(vdupq_n_f32(4.166664568298827e-2f), cp, r2);
    cp = vfmaq_f32(vdupq_n_f32(-0.5f), cp, r2);
    cp = vfmaq_f32(vdupq_n_f32(1.0f), cp, r2);

    uint32x4_t qu = vreinterpretq_u32_s32(qi);
    uint32x4_t swap_mask = vtstq_u32(qu, vdupq_n_u32(1u));
    float32x4_t sin_raw = vbslq_f32(swap_mask, cp, sp);
    float32x4_t cos_raw = vbslq_f32(swap_mask, sp, cp);

    uint32x4_t sin_sign = vshlq_n_u32(vandq_u32(qu, vdupq_n_u32(2u)), 30);
    uint32x4_t cos_sign = vshlq_n_u32(vandq_u32(vaddq_u32(qu, vdupq_n_u32(1u)), vdupq_n_u32(2u)), 30);

    *out_sin = vreinterpretq_f32_u32(veorq_u32(vreinterpretq_u32_f32(sin_raw), sin_sign));
    *out_cos = vreinterpretq_f32_u32(veorq_u32(vreinterpretq_u32_f32(cos_raw), cos_sign));
}


typedef struct {
    int id;
    float x;
    float y;
} ripple_finger_t;

typedef struct {
    ld_movie_t *movie;
    rng_t rng;
    double touched;
    double owed;
    double last_wake_haptic;

    int w;
    int h;
    int stride;
    int spd_stride;

    size_t level_cap;
    size_t spd_cap;
    size_t base_cap;
    int sin_x_cap;
    int sin_y_cap;
    int sin_d_cap;

    float *level_buf;
    float *level_next_buf;
    float *speed_buf;
    float *base_rgba;
    float *sin_x;
    float *sin_y;
    float *sin_d;
    float *drop_ex;

    ripple_finger_t prev_fingers[LD_MAX_FINGERS];
    size_t prev_count;
    uint64_t haptic_count;
} ripple_t;

static void ripple_init(ripple_t *r, ld_movie_t *movie, uint64_t seed) {
    memset(r, 0, sizeof(*r));
    r->movie = movie;
    r->last_wake_haptic = -1.0;
    rng_seed(&r->rng, seed);
}

static void ripple_destroy(ripple_t *r) {
    free(r->level_buf);
    free(r->level_next_buf);
    free(r->speed_buf);
    free(r->base_rgba);
    free(r->sin_x);
    free(r->sin_y);
    free(r->sin_d);
    free(r->drop_ex);
    memset(r, 0, sizeof(*r));
}

static inline float *ripple_row(float *buf, int stride, int y) {
    return buf + (size_t)(y + 1) * (size_t)stride + 1;
}

static void ripple_resize(ripple_t *r, int width, int height) {
    if (width < 1) width = 1;
    if (height < 1) height = 1;

    int stride = (width + 2 + 15) & ~15;
    int spd_stride = (width + 15) & ~15;
    size_t level_need = (size_t)(height + 2) * (size_t)stride;
    size_t spd_need = (size_t)height * (size_t)spd_stride;
    size_t base_need = (size_t)height * (size_t)width * 4u;

    if (level_need > r->level_cap) {
        free(r->level_buf);
        free(r->level_next_buf);
        r->level_buf = alloc_aligned64(level_need * sizeof(float));
        r->level_next_buf = alloc_aligned64(level_need * sizeof(float));
        r->level_cap = level_need;
    }
    if (spd_need > r->spd_cap) {
        free(r->speed_buf);
        r->speed_buf = alloc_aligned64(spd_need * sizeof(float));
        r->spd_cap = spd_need;
    }
    if (base_need > r->base_cap) {
        free(r->base_rgba);
        r->base_rgba = alloc_aligned64(base_need * sizeof(float));
        r->base_cap = base_need;
    }
    if (width + 16 > r->sin_x_cap) {
        free(r->sin_x);
        free(r->drop_ex);
        r->sin_x_cap = (width + 31) & ~15;
        r->sin_x = alloc_aligned64((size_t)r->sin_x_cap * sizeof(float));
        r->drop_ex = alloc_aligned64((size_t)r->sin_x_cap * sizeof(float));
    }
    if (height + 16 > r->sin_y_cap) {
        free(r->sin_y);
        r->sin_y_cap = (height + 31) & ~15;
        r->sin_y = alloc_aligned64((size_t)r->sin_y_cap * sizeof(float));
    }
    if (width + height + 16 > r->sin_d_cap) {
        free(r->sin_d);
        r->sin_d_cap = (width + height + 31) & ~15;
        r->sin_d = alloc_aligned64((size_t)r->sin_d_cap * sizeof(float));
    }

    r->w = width;
    r->h = height;
    r->stride = stride;
    r->spd_stride = spd_stride;

    memset(r->level_buf, 0, level_need * sizeof(float));
    memset(r->level_next_buf, 0, level_need * sizeof(float));
    memset(r->speed_buf, 0, spd_need * sizeof(float));
    r->prev_count = 0;
}


static void ripple_drop(ripple_t *r, float cx, float cy, float strength, float radius) {
    const int w = r->w;
    const int h = r->h;
    const int stride = r->stride;
    const float inv_2r2 = 1.0f / (2.0f * radius * radius);
    const float reach = radius * 6.0f + 1.0f;

    int x0 = (int)floorf(cx - reach);
    int x1 = (int)ceilf(cx + reach);
    int y0 = (int)floorf(cy - reach);
    int y1 = (int)ceilf(cy + reach);
    if (x0 < 0) x0 = 0;
    if (x1 > w) x1 = w;
    if (y0 < 0) y0 = 0;
    if (y1 > h) y1 = h;
    if (x0 >= x1 || y0 >= y1) return;

    float *ex = r->drop_ex;
    for (int x = x0; x < x1; x++) {
        float dx = (float)x + 0.5f - cx;
        ex[x] = expf(-(dx * dx) * inv_2r2);
    }

    for (int y = y0; y < y1; y++) {
        float dy = (float)y + 0.5f - cy;
        float sy = strength * expf(-(dy * dy) * inv_2r2);
        float *row = ripple_row(r->level_buf, stride, y);
        int x = x0;
        for (; x + 4 <= x1; x += 4) {
            float32x4_t vl = vld1q_f32(row + x);
            float32x4_t ve = vld1q_f32(ex + x);
            vst1q_f32(row + x, vfmsq_n_f32(vl, ve, sy));
        }
        for (; x < x1; x++) {
            row[x] -= sy * ex[x];
        }
    }
}


static void ripple_fill_halo(ripple_t *r) {
    const int w = r->w;
    const int h = r->h;
    const int stride = r->stride;
    float *buf = r->level_buf;

    for (int y = 0; y < h; y++) {
        float *row = ripple_row(buf, stride, y);
        row[-1] = row[0];
        row[w] = row[w - 1];
    }
    memcpy(buf, buf + stride, (size_t)(w + 2) * sizeof(float));
    memcpy(buf + (size_t)(h + 1) * (size_t)stride,
           buf + (size_t)h * (size_t)stride,
           (size_t)(w + 2) * sizeof(float));
}


static void ripple_step(ripple_t *r) {
    const int w = r->w;
    const int h = r->h;
    const int stride = r->stride;
    const int spd_stride = r->spd_stride;

    ripple_fill_halo(r);

    const float32x4_t v_four = vdupq_n_f32(4.0f);
    const float32x4_t v_030  = vdupq_n_f32(0.3f);
    const float32x4_t v_099  = vdupq_n_f32(0.99f);

    for (int y = 0; y < h; y++) {
        const float *up  = ripple_row(r->level_buf, stride, y - 1);
        const float *cur = ripple_row(r->level_buf, stride, y);
        const float *dn  = ripple_row(r->level_buf, stride, y + 1);
        float *spd = r->speed_buf + (size_t)y * (size_t)spd_stride;
        float *nxt = ripple_row(r->level_next_buf, stride, y);

        int x = 0;
        for (; x + 8 <= w; x += 8) {
            float32x4_t c0 = vld1q_f32(cur + x);
            float32x4_t c1 = vld1q_f32(cur + x + 4);
            float32x4_t sum0 = vaddq_f32(vaddq_f32(vld1q_f32(up + x), vld1q_f32(dn + x)),
                                         vaddq_f32(vld1q_f32(cur + x - 1), vld1q_f32(cur + x + 1)));
            float32x4_t sum1 = vaddq_f32(vaddq_f32(vld1q_f32(up + x + 4), vld1q_f32(dn + x + 4)),
                                         vaddq_f32(vld1q_f32(cur + x + 3), vld1q_f32(cur + x + 5)));
            float32x4_t pull0 = vfmsq_f32(sum0, c0, v_four);
            float32x4_t pull1 = vfmsq_f32(sum1, c1, v_four);

            float32x4_t s0 = vmulq_f32(vfmaq_f32(vld1q_f32(spd + x), pull0, v_030), v_099);
            float32x4_t s1 = vmulq_f32(vfmaq_f32(vld1q_f32(spd + x + 4), pull1, v_030), v_099);

            vst1q_f32(spd + x, s0);
            vst1q_f32(spd + x + 4, s1);
            vst1q_f32(nxt + x, vaddq_f32(c0, s0));
            vst1q_f32(nxt + x + 4, vaddq_f32(c1, s1));
        }
        for (; x + 4 <= w; x += 4) {
            float32x4_t c0 = vld1q_f32(cur + x);
            float32x4_t sum0 = vaddq_f32(vaddq_f32(vld1q_f32(up + x), vld1q_f32(dn + x)),
                                         vaddq_f32(vld1q_f32(cur + x - 1), vld1q_f32(cur + x + 1)));
            float32x4_t pull0 = vfmsq_f32(sum0, c0, v_four);
            float32x4_t s0 = vmulq_f32(vfmaq_f32(vld1q_f32(spd + x), pull0, v_030), v_099);
            vst1q_f32(spd + x, s0);
            vst1q_f32(nxt + x, vaddq_f32(c0, s0));
        }
        for (; x < w; x++) {
            float pull = (up[x] + dn[x] + cur[x - 1] + cur[x + 1]) - 4.0f * cur[x];
            float s = (spd[x] + 0.3f * pull) * 0.99f;
            spd[x] = s;
            nxt[x] = cur[x] + s;
        }
    }

    float *tmp = r->level_buf;
    r->level_buf = r->level_next_buf;
    r->level_next_buf = tmp;
}


static void ripple_fill_procedural(ripple_t *r, float t) {
    const int w = r->w;
    const int h = r->h;
    float *sin_x = r->sin_x;
    float *sin_y = r->sin_y;
    float *sin_d = r->sin_d;

    const float tx = t * 0.35f;
    const float ty = -t * 0.28f;
    const float td = t * 0.2f;
    const float inv31 = 1.0f / 31.0f;
    const float inv23 = 1.0f / 23.0f;
    const float inv41 = 1.0f / 41.0f;

    for (int x = 0; x < w; x++) sin_x[x] = sinf((float)x * inv31 + tx);
    for (int y = 0; y < h; y++) sin_y[y] = sinf((float)y * inv23 + ty);
    int diag_len = w + h;
    for (int d = 0; d < diag_len; d++) sin_d[d] = sinf((float)d * inv41 + td);


    const float32x4_t cg_cos = vdupq_n_f32(cosf(1.9f));
    const float32x4_t cg_sin = vdupq_n_f32(sinf(1.9f));
    const float32x4_t cb_cos = vdupq_n_f32(cosf(4.1f));
    const float32x4_t cb_sin = vdupq_n_f32(sinf(4.1f));

    const float32x4_t v_09   = vdupq_n_f32(0.9f);
    const float32x4_t v_62   = vdupq_n_f32(62.0f);
    const float32x4_t v_52   = vdupq_n_f32(52.0f);
    const float32x4_t v_zero = vdupq_n_f32(0.0f);
    const float32x4_t v_trow = vdupq_n_f32(1.7f);
    const float32x4_t v_tone = vdupq_n_f32(1.0f);
    static const float tile_col0[4] = { 1.7f, 1.0f, 1.0f, 1.0f };
    const float32x4_t v_tcol = vld1q_f32(tile_col0);

    for (int y = 0; y < h; y++) {
        const float32x4_t v_sy = vdupq_n_f32(sin_y[y]);
        const bool tile_row = ((y & 15) == 0);
        const float *sd_row = sin_d + y;
        float *dst = r->base_rgba + (size_t)y * (size_t)w * 4u;

        int x = 0;
        for (; x + 4 <= w; x += 4) {
            float32x4_t phase = vaddq_f32(vaddq_f32(vld1q_f32(sin_x + x), v_sy), vld1q_f32(sd_row + x));
            float32x4_t p = vmulq_f32(phase, v_09);
            float32x4_t sp, cp;
            neon_sincos_f32(p, &sp, &cp);

            float32x4_t cr = cp;
            float32x4_t cg = vfmsq_f32(vmulq_f32(cp, cg_cos), sp, cg_sin);
            float32x4_t cb = vfmsq_f32(vmulq_f32(cp, cb_cos), sp, cb_sin);

            float32x4_t tile = tile_row ? v_trow : (((x & 15) == 0) ? v_tcol : v_tone);
            float32x4x4_t rgba;
            rgba.val[0] = vmulq_f32(vfmaq_f32(v_62, v_52, cr), tile);
            rgba.val[1] = vmulq_f32(vfmaq_f32(v_62, v_52, cg), tile);
            rgba.val[2] = vmulq_f32(vfmaq_f32(v_62, v_52, cb), tile);
            rgba.val[3] = v_zero;
            vst4q_f32(dst + (size_t)x * 4u, rgba);
        }
        for (; x < w; x++) {
            float p = (sin_x[x] + sin_y[y] + sd_row[x]) * 0.9f;
            float tile = (tile_row || ((x & 15) == 0)) ? 1.7f : 1.0f;
            float *d = dst + (size_t)x * 4u;
            d[0] = (62.0f + 52.0f * cosf(p)) * tile;
            d[1] = (62.0f + 52.0f * cosf(p + 1.9f)) * tile;
            d[2] = (62.0f + 52.0f * cosf(p + 4.1f)) * tile;
            d[3] = 0.0f;
        }
    }
}


static void ripple_load_movie_rgb(ripple_t *r, const uint8_t *rgb) {
    const size_t n = (size_t)r->w * (size_t)r->h;
    float *dst = r->base_rgba;
    const float32x4_t v_zero = vdupq_n_f32(0.0f);
    size_t i = 0;
    for (; i + 16 <= n; i += 16) {
        uint8x16x3_t p = vld3q_u8(rgb + i * 3u);
        uint16x8_t r_lo = vmovl_u8(vget_low_u8(p.val[0]));
        uint16x8_t r_hi = vmovl_u8(vget_high_u8(p.val[0]));
        uint16x8_t g_lo = vmovl_u8(vget_low_u8(p.val[1]));
        uint16x8_t g_hi = vmovl_u8(vget_high_u8(p.val[1]));
        uint16x8_t b_lo = vmovl_u8(vget_low_u8(p.val[2]));
        uint16x8_t b_hi = vmovl_u8(vget_high_u8(p.val[2]));

        float32x4x4_t q;
        q.val[3] = v_zero;

        q.val[0] = vcvtq_f32_u32(vmovl_u16(vget_low_u16(r_lo)));
        q.val[1] = vcvtq_f32_u32(vmovl_u16(vget_low_u16(g_lo)));
        q.val[2] = vcvtq_f32_u32(vmovl_u16(vget_low_u16(b_lo)));
        vst4q_f32(dst + (i + 0) * 4u, q);

        q.val[0] = vcvtq_f32_u32(vmovl_u16(vget_high_u16(r_lo)));
        q.val[1] = vcvtq_f32_u32(vmovl_u16(vget_high_u16(g_lo)));
        q.val[2] = vcvtq_f32_u32(vmovl_u16(vget_high_u16(b_lo)));
        vst4q_f32(dst + (i + 4) * 4u, q);

        q.val[0] = vcvtq_f32_u32(vmovl_u16(vget_low_u16(r_hi)));
        q.val[1] = vcvtq_f32_u32(vmovl_u16(vget_low_u16(g_hi)));
        q.val[2] = vcvtq_f32_u32(vmovl_u16(vget_low_u16(b_hi)));
        vst4q_f32(dst + (i + 8) * 4u, q);

        q.val[0] = vcvtq_f32_u32(vmovl_u16(vget_high_u16(r_hi)));
        q.val[1] = vcvtq_f32_u32(vmovl_u16(vget_high_u16(g_hi)));
        q.val[2] = vcvtq_f32_u32(vmovl_u16(vget_high_u16(b_hi)));
        vst4q_f32(dst + (i + 12) * 4u, q);
    }
    for (; i < n; i++) {
        dst[i * 4u + 0] = (float)rgb[i * 3u + 0];
        dst[i * 4u + 1] = (float)rgb[i * 3u + 1];
        dst[i * 4u + 2] = (float)rgb[i * 3u + 2];
        dst[i * 4u + 3] = 0.0f;
    }
}


static inline void sample_bilinear_fast(
    const float *base,
    int w,
    int x0,
    int y0,
    float fx,
    float fy,
    float shine,
    float *out_rgb
) {
    const float *row0 = base + ((size_t)y0 * (size_t)w + (size_t)x0) * 4u;
    const float *row1 = row0 + (size_t)w * 4u;

    float32x4_t p00 = vld1q_f32(row0);
    float32x4_t p01 = vld1q_f32(row0 + 4);
    float32x4_t p10 = vld1q_f32(row1);
    float32x4_t p11 = vld1q_f32(row1 + 4);

    float32x4_t top = vfmaq_n_f32(p00, vsubq_f32(p01, p00), fx);
    float32x4_t bot = vfmaq_n_f32(p10, vsubq_f32(p11, p10), fx);
    float32x4_t res = vfmaq_n_f32(top, vsubq_f32(bot, top), fy);
    res = vaddq_f32(res, vdupq_n_f32(shine));

    out_rgb[0] = vgetq_lane_f32(res, 0);
    out_rgb[1] = vgetq_lane_f32(res, 1);
    out_rgb[2] = vgetq_lane_f32(res, 2);
}


static inline void sample_bilinear_rgba(
    const float *base,
    int w,
    int h,
    float wx,
    float wy,
    float shine,
    float *out_rgb
) {
    if (w < 2 || h < 2) {
        int ix = (w < 2) ? 0 : (wx < 0.0f ? 0 : (wx >= (float)(w - 1) ? w - 1 : (int)wx));
        int iy = (h < 2) ? 0 : (wy < 0.0f ? 0 : (wy >= (float)(h - 1) ? h - 1 : (int)wy));
        const float *p = base + ((size_t)iy * (size_t)w + (size_t)ix) * 4u;
        out_rgb[0] = p[0] + shine;
        out_rgb[1] = p[1] + shine;
        out_rgb[2] = p[2] + shine;
        return;
    }

    int x0 = (int)wx;
    int y0 = (int)wy;
    if (x0 > w - 2) x0 = w - 2;
    if (y0 > h - 2) y0 = h - 2;
    sample_bilinear_fast(base, w, x0, y0, wx - (float)x0, wy - (float)y0, shine, out_rgb);
}


static void ripple_warp_and_shade(ripple_t *r, float *dst_px) {
    const int w = r->w;
    const int h = r->h;
    const int stride = r->stride;
    const float *base = r->base_rgba;

    const float max_x = (w > 1) ? ((float)w - 1.001f) : 0.0f;
    const float max_y = (h > 1) ? ((float)h - 1.001f) : 0.0f;

    const float32x4_t v_zero  = vdupq_n_f32(0.0f);
    const float32x4_t v_maxx  = vdupq_n_f32(max_x);
    const float32x4_t v_maxy  = vdupq_n_f32(max_y);
    const float32x4_t v_24    = vdupq_n_f32(24.0f);
    const float32x4_t v_m230  = vdupq_n_f32(-230.0f);
    const float32x4_t v_smin  = vdupq_n_f32(-80.0f);
    const float32x4_t v_smax  = vdupq_n_f32(170.0f);
    const float32x4_t v_half  = vdupq_n_f32(0.5f);
    const int32x4_t v_limx    = vdupq_n_s32((w >= 2) ? (w - 2) : 0);
    const int32x4_t v_limy    = vdupq_n_s32((h >= 2) ? (h - 2) : 0);
    static const float ramp4[4] = { 0.0f, 1.0f, 2.0f, 3.0f };
    const float32x4_t v_ramp  = vld1q_f32(ramp4);
    const bool fast_grid = (w >= 2 && h >= 2);

    for (int y = 0; y < h; y++) {
        const float *cur = ripple_row(r->level_buf, stride, y);
        const float *up  = (y > 0) ? ripple_row(r->level_buf, stride, y - 1) : cur;
        const float *dn  = (y + 1 < h) ? ripple_row(r->level_buf, stride, y + 1) : cur;
        const float y_scale = (h < 2) ? 0.0f : ((y == 0 || y == h - 1) ? 1.0f : 0.5f);
        const float32x4_t v_yscale = vdupq_n_f32(y_scale);
        const float32x4_t v_y = vdupq_n_f32((float)y);
        float *out_row = dst_px + (size_t)y * (size_t)w * 3u;


        {
            float sx0 = (w >= 2) ? (cur[1] - cur[0]) : 0.0f;
            float sy0 = (dn[0] - up[0]) * y_scale;
            float wx0 = sx0 * 24.0f;
            float wy0 = (float)y + sy0 * 24.0f;
            if (wx0 < 0.0f) wx0 = 0.0f; else if (wx0 > max_x) wx0 = max_x;
            if (wy0 < 0.0f) wy0 = 0.0f; else if (wy0 > max_y) wy0 = max_y;
            float sh0 = (sx0 + sy0) * -230.0f;
            if (sh0 < -80.0f) sh0 = -80.0f; else if (sh0 > 170.0f) sh0 = 170.0f;
            sample_bilinear_rgba(base, w, h, wx0, wy0, sh0, out_row);
        }


        int x = 1;
        if (fast_grid) {
            for (; x + 4 <= w - 1; x += 4) {
                float32x4_t sx = vmulq_f32(vsubq_f32(vld1q_f32(cur + x + 1), vld1q_f32(cur + x - 1)), v_half);
                float32x4_t sy = vmulq_f32(vsubq_f32(vld1q_f32(dn + x), vld1q_f32(up + x)), v_yscale);

                float32x4_t vx = vaddq_f32(vdupq_n_f32((float)x), v_ramp);
                float32x4_t wx = vminq_f32(vmaxq_f32(vfmaq_f32(vx, sx, v_24), v_zero), v_maxx);
                float32x4_t wy = vminq_f32(vmaxq_f32(vfmaq_f32(v_y, sy, v_24), v_zero), v_maxy);
                float32x4_t sh = vminq_f32(vmaxq_f32(vmulq_f32(vaddq_f32(sx, sy), v_m230), v_smin), v_smax);

                int32x4_t ix = vminq_s32(vcvtq_s32_f32(wx), v_limx);
                int32x4_t iy = vminq_s32(vcvtq_s32_f32(wy), v_limy);
                float32x4_t fx = vsubq_f32(wx, vcvtq_f32_s32(ix));
                float32x4_t fy = vsubq_f32(wy, vcvtq_f32_s32(iy));

                int32_t ix_a[4], iy_a[4];
                float fx_a[4], fy_a[4], sh_a[4];
                vst1q_s32(ix_a, ix);
                vst1q_s32(iy_a, iy);
                vst1q_f32(fx_a, fx);
                vst1q_f32(fy_a, fy);
                vst1q_f32(sh_a, sh);

                sample_bilinear_fast(base, w, ix_a[0], iy_a[0], fx_a[0], fy_a[0], sh_a[0], out_row + (size_t)(x + 0) * 3u);
                sample_bilinear_fast(base, w, ix_a[1], iy_a[1], fx_a[1], fy_a[1], sh_a[1], out_row + (size_t)(x + 1) * 3u);
                sample_bilinear_fast(base, w, ix_a[2], iy_a[2], fx_a[2], fy_a[2], sh_a[2], out_row + (size_t)(x + 2) * 3u);
                sample_bilinear_fast(base, w, ix_a[3], iy_a[3], fx_a[3], fy_a[3], sh_a[3], out_row + (size_t)(x + 3) * 3u);
            }
        }

        for (; x < w; x++) {
            float sx = (x == w - 1) ? (cur[w - 1] - cur[w - 2]) : (0.5f * (cur[x + 1] - cur[x - 1]));
            float sy = (dn[x] - up[x]) * y_scale;
            float wx = (float)x + sx * 24.0f;
            float wy = (float)y + sy * 24.0f;
            if (wx < 0.0f) wx = 0.0f; else if (wx > max_x) wx = max_x;
            if (wy < 0.0f) wy = 0.0f; else if (wy > max_y) wy = max_y;
            float sh = (sx + sy) * -230.0f;
            if (sh < -80.0f) sh = -80.0f; else if (sh > 170.0f) sh = 170.0f;
            sample_bilinear_rgba(base, w, h, wx, wy, sh, out_row + (size_t)x * 3u);
        }
    }
}

static void ripple_draw(ld_screen_t *s, double t, void *userdata) {
    ripple_t *r = (ripple_t *)userdata;
    if (s->resized || r->w != s->width || r->h != s->height) {
        ripple_resize(r, s->width, s->height);
    }

    const float dt = (float)((s->dt > 1.0 / 120.0) ? s->dt : (1.0 / 120.0));
    bool any_down = false;
    float max_drag_spd = 0.0f;

    for (size_t i = 0; i < s->finger_count; i++) {
        const ld_finger_t *f = &s->fingers[i];
        if (f->cancelled) continue;
        r->touched = t;
        if (f->down) {
            float sx = f->x - f->dx;
            float sy = f->y - f->dy;
            ripple_drop(r, sx, sy, 9.0f, 5.0f);
            if (hypotf(f->dx, f->dy) > 0.25f) {
                ripple_drop(r, f->x, f->y, 3.5f, 4.5f);
            }
            any_down = true;
            continue;
        }

        bool found = false;
        float px = f->x, py = f->y;
        for (size_t j = 0; j < r->prev_count; j++) {
            if (r->prev_fingers[j].id == f->id) {
                px = r->prev_fingers[j].x;
                py = r->prev_fingers[j].y;
                found = true;
                break;
            }
        }
        if (found) {
            float dx = f->x - px;
            float dy = f->y - py;
            float dist = hypotf(dx, dy);
            if (dist > 0.25f) {
                float spd = dist / dt;
                if (spd > max_drag_spd) max_drag_spd = spd;
                int stamps = (int)ceilf(dist / 2.8f);
                if (stamps < 1) stamps = 1;
                if (stamps > 14) stamps = 14;
                float raw_str = 2.2f + spd * 0.018f;
                if (raw_str > 6.2f) raw_str = 6.2f;
                float stamp_str = raw_str / powf((float)stamps, 0.65f);
                float rad = 3.6f + spd * 0.005f;
                if (rad > 5.4f) rad = 5.4f;
                float inv_stamps = 1.0f / (float)stamps;
                for (int st = 1; st <= stamps; st++) {
                    float a = (float)st * inv_stamps;
                    ripple_drop(r, px + dx * a, py + dy * a, stamp_str, rad);
                }
            } else {
                ripple_drop(r, f->x, f->y, 1.8f, 4.5f);
            }
        } else {
            ripple_drop(r, f->x, f->y, 3.0f, 5.0f);
        }
    }

    if (any_down) {
        r->haptic_count++;
        ld_screen_haptic(s, 14, 155, 1);
    } else if (max_drag_spd > 42.0f && (t - r->last_wake_haptic) >= 0.11) {
        int str = (int)(48.0f + max_drag_spd * 0.22f);
        if (str < 52) str = 52;
        if (str > 115) str = 115;
        r->haptic_count++;
        ld_screen_haptic(s, 10, str, 0);
        r->last_wake_haptic = t;
    }

    size_t next_prev = 0;
    for (size_t i = 0; i < s->finger_count && next_prev < LD_MAX_FINGERS; i++) {
        if (!s->fingers[i].up) {
            r->prev_fingers[next_prev].id = s->fingers[i].id;
            r->prev_fingers[next_prev].x = s->fingers[i].x;
            r->prev_fingers[next_prev].y = s->fingers[i].y;
            next_prev++;
        }
    }
    r->prev_count = next_prev;

    if (t - r->touched > IDLE_SECONDS) {
        r->touched = t;
        ripple_drop(r, rng_uniform(&r->rng, 0.0f, (float)s->width),
                    rng_uniform(&r->rng, 0.0f, (float)s->height), 4.0f, 4.0f);
    }

    r->owed += s->dt * WAVE_HZ;
    while (r->owed >= 1.0) {
        r->owed -= 1.0;
        ripple_step(r);
    }

    if (r->movie) {
        const uint8_t *frame = ld_movie_read(r->movie, s->width, s->height, t);
        if (frame) {
            ripple_load_movie_rgb(r, frame);
        } else {
            ripple_fill_procedural(r, (float)t);
        }
    } else {
        ripple_fill_procedural(r, (float)t);
    }

    ripple_warp_and_shade(r, s->px);
}


static int cmp_double(const void *a, const void *b) {
    double da = *(const double *)a;
    double db = *(const double *)b;
    return (da > db) - (da < db);
}

static int run_self_test(void) {
    ripple_t r;
    ripple_init(&r, NULL, 1ULL);

    ld_screen_t s;
    memset(&s, 0, sizeof(s));
    s.width = 80;
    s.height = 48;
    s.px = alloc_aligned64((size_t)s.width * (size_t)s.height * 3u * sizeof(float));
    s.resized = true;
    uint8_t *u8 = alloc_aligned64((size_t)s.width * (size_t)s.height * 3u);

    for (int i = 0; i < 12; i++) {
        s.dt = 1.0 / 30.0;
        s.finger_count = 0;
        if (i == 2) {
            s.fingers[0].id = 0;
            s.fingers[0].x = 40.0f;
            s.fingers[0].y = 24.0f;
            s.fingers[0].down = true;
            s.fingers[0].up = false;
            s.finger_count = 1;
        }
        ripple_draw(&s, (double)i / 30.0, &r);
        ld_dither_f32_to_u8_neon(s.px, u8, s.width, s.height, 1.0f);
        s.resized = false;
        s.frame++;
    }

    float max_mid = 0.0f;
    const float *row24 = ripple_row(r.level_buf, r.stride, 24);
    for (int x = 50; x < 62; x++) {
        float v = fabsf(row24[x]);
        if (v > max_mid) max_mid = v;
    }
    float max_edge = 0.0f;
    for (int y = 0; y < 48; y++) {
        const float *row = ripple_row(r.level_buf, r.stride, y);
        for (int x = 0; x < 6; x++) {
            float v = fabsf(row[x]);
            if (v > max_edge) max_edge = v;
        }
    }

    if (!(max_mid > 0.05f && max_edge < 0.01f)) {
        fprintf(stderr, "FAIL ripple propagation: max_mid=%f max_edge=%f\n", max_mid, max_edge);
        free(u8);
        free(s.px);
        ripple_destroy(&r);
        return 1;
    }


    ripple_destroy(&r);
    ripple_init(&r, NULL, 1ULL);
    s.width = 80;
    s.height = 48;
    s.resized = true;
    for (int i = 0; i < 400; i++) {
        if (i == 20) {
            s.width = 48;
            s.height = 80;
            s.resized = true;
        }
        s.dt = 1.0 / 30.0;
        s.finger_count = 0;
        if (i >= 3 && i <= 14) {
            float prog = (float)(i - 3) * 4.5f;
            s.fingers[0] = (ld_finger_t){ .id = 1, .x = 10.0f + prog, .y = 18.0f, .down = (i == 3), .up = (i == 14) };
            s.fingers[1] = (ld_finger_t){ .id = 2, .x = 70.0f - prog, .y = 32.0f, .down = (i == 3), .up = (i == 14) };
            s.finger_count = 2;
        }
        ripple_draw(&s, (double)i / 30.0, &r);
        s.resized = false;
    }
    if (r.haptic_count < 2) {
        fprintf(stderr, "FAIL ripple multi-touch drag haptics: count=%llu\n", (unsigned long long)r.haptic_count);
        free(u8);
        free(s.px);
        ripple_destroy(&r);
        return 1;
    }
    for (int i = 0; i < s.width * s.height * 3; i++) {
        if (!isfinite(s.px[i])) {
            fprintf(stderr, "FAIL ripple non-finite output at %d\n", i);
            free(u8);
            free(s.px);
            ripple_destroy(&r);
            return 1;
        }
    }

    uint64_t total_haptics = r.haptic_count;
    free(u8);
    free(s.px);
    ripple_destroy(&r);
    printf("PASS dots-ripple self-test (max_mid=%.4f max_edge=%.6f haptics=%llu)\n",
           max_mid, max_edge, (unsigned long long)total_haptics);
    return 0;
}

static int run_bench(int frames, int width, int height, uint64_t seed, double fps) {
    ripple_t r;
    ripple_init(&r, NULL, seed);

    ld_screen_t s;
    memset(&s, 0, sizeof(s));
    s.width = width;
    s.height = height;
    s.px = alloc_aligned64((size_t)width * (size_t)height * 3u * sizeof(float));
    s.resized = true;
    s.dt = 1.0 / fps;
    uint8_t *u8 = alloc_aligned64((size_t)width * (size_t)height * 3u);
    double *times = alloc_aligned64((size_t)frames * sizeof(double));
    double *draw_times = alloc_aligned64((size_t)frames * sizeof(double));


    ripple_draw(&s, 0.0, &r);
    ld_dither_f32_to_u8_neon(s.px, u8, width, height, 1.0f);
    s.resized = false;

    uint64_t checksum = 0;
    for (int i = 0; i < frames; i++) {
        s.finger_count = 0;
        if (i == 2) {
            s.fingers[0] = (ld_finger_t){ .id = 0, .x = width * 0.5f, .y = height * 0.5f, .down = true, .up = false };
            s.finger_count = 1;
        }
        double t0 = ld_monotonic_sec();
        ripple_draw(&s, (double)(i + 1) / fps, &r);
        double t1 = ld_monotonic_sec();
        ld_dither_f32_to_u8_neon(s.px, u8, width, height, 1.0f);
        double t2 = ld_monotonic_sec();
        draw_times[i] = (t1 - t0) * 1000.0;
        times[i] = (t2 - t0) * 1000.0;
        checksum += u8[0] + u8[(size_t)width * (size_t)height * 3u / 2u];
    }

    qsort(times, (size_t)frames, sizeof(double), cmp_double);
    qsort(draw_times, (size_t)frames, sizeof(double), cmp_double);
    double med = times[frames / 2];
    double p95 = times[(int)((double)(frames - 1) * 0.95)];
    double draw_med = draw_times[frames / 2];

    printf("{\"toy\":\"dots-ripple\",\"width\":%d,\"height\":%d,\"frames\":%d,"
           "\"draw_median_ms\":%.4f,\"total_median_ms\":%.4f,\"total_p95_ms\":%.4f,"
           "\"fps_cap\":%.1f,\"checksum\":%llu}\n",
           width, height, frames, draw_med, med, p95,
           med > 0.0 ? (1000.0 / med) : 0.0, (unsigned long long)checksum);

    free(times);
    free(draw_times);
    free(u8);
    free(s.px);
    ripple_destroy(&r);
    return 0;
}

static void print_usage(FILE *out) {
    fprintf(out,
        "Usage: dots-ripple [OPTIONS] [media]\n"
        "Tap to send ripples through a video, a picture, or a drifting color field.\n\n"
        "Options:\n"
        "  -L, --landscape        Request landscape orientation\n"
        "  --hdr [PEAK]           HDR peak luminance multiplier (1.2..8.0, default 4)\n"
        "  --square               Draw rounded squares instead of circles\n"
        "  --halftone             Shrink darker dots like printed halftone\n"
        "  --seed N               Deterministic PRNG seed\n"
        "  --fps FPS              Target frame rate (default 30)\n"
        "  --bench N              Run N headless benchmark frames and print JSON\n"
        "  --bench-size WxH       Dot dimensions for --bench (default 258x144)\n"
        "  --self-test            Run built-in physics verification\n"
        "  -h, --help             Show this help\n");
}

int main(int argc, char **argv) {
    const char *media = NULL;
    bool landscape = false;
    float hdr = 0.0f;
    bool round_dots = true;
    bool halftone = false;
    bool has_seed = false;
    uint64_t seed = 0;
    double fps = 30.0;
    int bench_frames = 0;
    int bench_w = 258;
    int bench_h = 144;
    bool self_test = false;

    for (int i = 1; i < argc; i++) {
        const char *arg = argv[i];
        if (strcmp(arg, "-h") == 0 || strcmp(arg, "--help") == 0) {
            print_usage(stdout);
            return 0;
        } else if (strcmp(arg, "-L") == 0 || strcmp(arg, "--landscape") == 0) {
            landscape = true;
        } else if (strcmp(arg, "--round") == 0) {
            round_dots = true;
        } else if (strcmp(arg, "--square") == 0) {
            round_dots = false;
        } else if (strcmp(arg, "--halftone") == 0) {
            halftone = true;
        } else if (strcmp(arg, "--hdr") == 0 || strncmp(arg, "--hdr=", 6) == 0) {
            char err[128];
            if (ld_parse_hdr_arg(argc, argv, &i, &hdr, err, sizeof(err)) != 0) {
                fprintf(stderr, "dots-ripple: %s\n", err);
                return 2;
            }
        } else if (strcmp(arg, "--seed") == 0 || strncmp(arg, "--seed=", 7) == 0) {
            const char *val = (arg[6] == '=') ? (arg + 7) : ((i + 1 < argc) ? argv[++i] : NULL);
            if (!val || !*val) {
                fprintf(stderr, "dots-ripple: --seed requires an integer\n");
                return 2;
            }
            char *end = NULL;
            errno = 0;
            seed = strtoull(val, &end, 0);
            if (errno != 0 || !end || *end != '\0') {
                fprintf(stderr, "dots-ripple: invalid --seed '%s'\n", val);
                return 2;
            }
            has_seed = true;
        } else if (strcmp(arg, "--fps") == 0 || strncmp(arg, "--fps=", 6) == 0) {
            const char *val = (arg[5] == '=') ? (arg + 6) : ((i + 1 < argc) ? argv[++i] : NULL);
            if (!val || !*val) {
                fprintf(stderr, "dots-ripple: --fps requires a number\n");
                return 2;
            }
            char *end = NULL;
            fps = strtod(val, &end);
            if (!end || *end != '\0' || !isfinite(fps) || fps <= 0.0) {
                fprintf(stderr, "dots-ripple: invalid --fps '%s'\n", val);
                return 2;
            }
        } else if (strcmp(arg, "--bench") == 0) {
            if (i + 1 >= argc) {
                fprintf(stderr, "dots-ripple: --bench requires frame count\n");
                return 2;
            }
            bench_frames = atoi(argv[++i]);
            if (bench_frames < 1) {
                fprintf(stderr, "dots-ripple: --bench must be >= 1\n");
                return 2;
            }
        } else if (strcmp(arg, "--bench-size") == 0) {
            if (i + 1 >= argc || sscanf(argv[++i], "%dx%d", &bench_w, &bench_h) != 2 || bench_w < 2 || bench_h < 2) {
                fprintf(stderr, "dots-ripple: --bench-size expects WxH (e.g. 258x144)\n");
                return 2;
            }
        } else if (strcmp(arg, "--self-test") == 0) {
            self_test = true;
        } else if (arg[0] == '-' && arg[1] != '\0') {
            fprintf(stderr, "dots-ripple: unrecognized option '%s'\n", arg);
            return 2;
        } else if (!media) {
            media = arg;
        } else {
            fprintf(stderr, "dots-ripple: unexpected argument '%s'\n", arg);
            return 2;
        }
    }

    if (!has_seed) {
        seed = ld_monotonic_ns() ^ ((uint64_t)getpid() << 32) ^ 0x517cc1b727220a95ULL;
    }

    if (self_test) return run_self_test();
    if (bench_frames > 0) return run_bench(bench_frames, bench_w, bench_h, seed, fps);

    ld_movie_t *movie = NULL;
    if (media) {
        char err[256];
        movie = ld_movie_open_err(media, 30.0, err, sizeof(err));
        if (!movie) {
            fprintf(stderr, "dots-ripple: %s\n", err[0] ? err : "failed to open media");
            return 1;
        }
    }

    ripple_t ripple;
    ripple_init(&ripple, movie, seed);

    ld_run_opts_t opts = ld_run_opts_default();
    opts.fps = fps;
    opts.landscape = landscape;
    opts.gamma = movie ? 0.0f : 1.0f;
    opts.hdr = hdr;
    opts.round_dots = round_dots;
    opts.halftone = halftone;

    int rc = ld_run(ripple_draw, &ripple, &opts);

    ripple_destroy(&ripple);
    if (movie) ld_movie_close(movie);
    return (rc == 0) ? 0 : 1;
}
