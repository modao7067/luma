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

#define GENERATIONS_PER_SECOND 14.0
#define IDLE_SECONDS           4.0
#define TRAIL_DECAY            0.93f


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

static inline float rng_f01(rng_t *rng) {
    return (float)((double)(rng_u64(rng) >> 11) * (1.0 / 9007199254740992.0));
}

static inline float rng_uniform(rng_t *rng, float lo, float hi) {
    return lo + (hi - lo) * rng_f01(rng);
}

static void *alloc_aligned64(size_t bytes) {
    if (bytes == 0) bytes = 64;
    size_t sz = (bytes + 63u) & ~(size_t)63u;
    return aligned_alloc(64, sz);
}


static float quickselect_f32(float *arr, size_t n, size_t k) {
    size_t left = 0;
    size_t right = n - 1;
    while (left < right) {
        size_t mid = left + ((right - left) >> 1);

        if (arr[mid] < arr[left]) { float t = arr[left]; arr[left] = arr[mid]; arr[mid] = t; }
        if (arr[right] < arr[left]) { float t = arr[left]; arr[left] = arr[right]; arr[right] = t; }
        if (arr[mid] < arr[right]) { float t = arr[mid]; arr[mid] = arr[right]; arr[right] = t; }
        float pivot = arr[right];

        size_t i = left;
        for (size_t j = left; j < right; j++) {
            if (arr[j] <= pivot) {
                float t = arr[i]; arr[i] = arr[j]; arr[j] = t;
                i++;
            }
        }
        float t = arr[i]; arr[i] = arr[right]; arr[right] = t;
        if (i == k) return arr[k];
        if (k < i) right = i - 1;
        else left = i + 1;
    }
    return arr[left];
}

static float exact_percentile(float *arr, size_t n, double pct) {
    if (n == 0) return 0.0f;
    if (n == 1) return arr[0];
    double pos = (pct / 100.0) * (double)(n - 1);
    size_t lo = (size_t)floor(pos);
    size_t hi = (size_t)ceil(pos);
    float vlo = quickselect_f32(arr, n, lo);
    if (hi == lo) return vlo;

    float vhi = arr[lo + 1];
    for (size_t i = lo + 2; i < n; i++) {
        if (arr[i] < vhi) vhi = arr[i];
    }
    return vlo + (float)(pos - (double)lo) * (vhi - vlo);
}

static inline void hue_rgb(float phase, float out[4]) {
    out[0] = 140.0f + 115.0f * cosf(phase);
    out[1] = 140.0f + 115.0f * cosf(phase + 2.1f);
    out[2] = 140.0f + 115.0f * cosf(phase + 4.2f);
    out[3] = 0.0f;
}


typedef struct {
    ld_movie_t *movie;
    rng_t rng;
    bool watching;
    double owed;
    double touched;

    int w;
    int h;
    int u8_stride;

    size_t u8_cap;
    size_t rgba_cap;
    size_t hsum_cap;

    uint8_t *alive_buf;
    uint8_t *alive_next_buf;
    uint8_t *hsum_ring[3];
    float *color_rgba;
    float *trail_rgba;
    float *light_scratch;
} life_t;

static void life_init(life_t *l, ld_movie_t *movie, uint64_t seed) {
    memset(l, 0, sizeof(*l));
    l->movie = movie;
    l->watching = (movie != NULL);
    rng_seed(&l->rng, seed);
}

static void life_destroy(life_t *l) {
    free(l->alive_buf);
    free(l->alive_next_buf);
    for (int i = 0; i < 3; i++) free(l->hsum_ring[i]);
    free(l->color_rgba);
    free(l->trail_rgba);
    free(l->light_scratch);
    memset(l, 0, sizeof(*l));
}

static inline uint8_t *alive_row(uint8_t *buf, int stride, int y) {
    return buf + (size_t)(y + 1) * (size_t)stride + 1;
}

static void life_ensure_buffers(life_t *l, int width, int height) {
    if (width < 1) width = 1;
    if (height < 1) height = 1;

    int u8_stride = (width + 2 + 15) & ~15;
    size_t u8_need = (size_t)(height + 2) * (size_t)u8_stride;
    size_t rgba_need = (size_t)height * (size_t)width * 4u;

    if (u8_need > l->u8_cap) {
        free(l->alive_buf);
        free(l->alive_next_buf);
        l->alive_buf = alloc_aligned64(u8_need);
        l->alive_next_buf = alloc_aligned64(u8_need);
        l->u8_cap = u8_need;
    }
    if ((size_t)u8_stride > l->hsum_cap) {
        for (int i = 0; i < 3; i++) {
            free(l->hsum_ring[i]);
            l->hsum_ring[i] = alloc_aligned64((size_t)u8_stride + 16u);
        }
        l->hsum_cap = (size_t)u8_stride;
    }
    if (rgba_need > l->rgba_cap) {
        free(l->color_rgba);
        free(l->trail_rgba);
        free(l->light_scratch);
        l->color_rgba = alloc_aligned64(rgba_need * sizeof(float));
        l->trail_rgba = alloc_aligned64(rgba_need * sizeof(float));
        l->light_scratch = alloc_aligned64((size_t)height * (size_t)width * sizeof(float));
        l->rgba_cap = rgba_need;
    }

    l->w = width;
    l->h = height;
    l->u8_stride = u8_stride;
}

static void life_soup(life_t *l, int width, int height) {
    life_ensure_buffers(l, width, height);
    const int w = l->w;
    const int h = l->h;
    const int stride = l->u8_stride;

    float phase0 = rng_uniform(&l->rng, 0.0f, 6.3f);
    float *sin_x = malloc((size_t)w * sizeof(float));
    for (int x = 0; x < w; x++) sin_x[x] = 2.0f * sinf((float)x / 47.0f);

    memset(l->alive_buf, 0, (size_t)(h + 2) * (size_t)stride);
    memset(l->trail_rgba, 0, (size_t)h * (size_t)w * 4u * sizeof(float));

    for (int y = 0; y < h; y++) {
        float py = phase0 + 2.0f * sinf((float)y / 37.0f);
        uint8_t *arow = alive_row(l->alive_buf, stride, y);
        float *crow = l->color_rgba + (size_t)y * (size_t)w * 4u;
        for (int x = 0; x < w; x++) {
            hue_rgb(py + sin_x[x], crow + (size_t)x * 4u);
            arow[x] = (rng_f01(&l->rng) < 0.28f) ? 1u : 0u;
        }
    }
    free(sin_x);
}

static void life_awaken(life_t *l, const uint8_t *rgb, int width, int height) {
    life_ensure_buffers(l, width, height);
    const size_t n = (size_t)width * (size_t)height;
    float *col = l->color_rgba;
    float *trl = l->trail_rgba;
    float *light = l->light_scratch;

    for (size_t i = 0; i < n; i++) {
        float r = (float)rgb[i * 3u + 0];
        float g = (float)rgb[i * 3u + 1];
        float b = (float)rgb[i * 3u + 2];
        col[i * 4u + 0] = r;
        col[i * 4u + 1] = g;
        col[i * 4u + 2] = b;
        col[i * 4u + 3] = 0.0f;
        trl[i * 4u + 0] = r;
        trl[i * 4u + 1] = g;
        trl[i * 4u + 2] = b;
        trl[i * 4u + 3] = 0.0f;
        light[i] = 0.299f * r + 0.587f * g + 0.114f * b;
    }


    float *tmp = malloc(n * sizeof(float));
    memcpy(tmp, light, n * sizeof(float));
    float lo = exact_percentile(tmp, n, 5.0);
    float hi = exact_percentile(tmp, n, 95.0);
    free(tmp);

    float denom = hi - lo;
    if (denom < 1.0f) denom = 1.0f;
    float inv_denom = 1.0f / denom;

    memset(l->alive_buf, 0, (size_t)(height + 2) * (size_t)l->u8_stride);
    for (int y = 0; y < height; y++) {
        uint8_t *arow = alive_row(l->alive_buf, l->u8_stride, y);
        const float *lrow = light + (size_t)y * (size_t)width;
        for (int x = 0; x < width; x++) {
            float v = (lrow[x] - lo) * inv_denom;
            if (v < 0.0f) v = 0.0f;
            else if (v > 1.0f) v = 1.0f;
            arow[x] = (rng_f01(&l->rng) < v * 0.55f) ? 1u : 0u;
        }
    }
}

static void life_sprinkle(life_t *l, float cx, float cy, double t) {
    const int w = l->w;
    const int h = l->h;
    const int stride = l->u8_stride;

    int x0 = (int)floorf(cx - 9.5f);
    int x1 = (int)ceilf(cx + 9.5f);
    int y0 = (int)floorf(cy - 9.5f);
    int y1 = (int)ceilf(cy + 9.5f);
    if (x0 < 0) x0 = 0;
    if (x1 > w) x1 = w;
    if (y0 < 0) y0 = 0;
    if (y1 > h) y1 = h;
    if (x0 >= x1 || y0 >= y1) return;

    float hcol[4];
    hue_rgb((float)(t * 0.9), hcol);

    for (int y = y0; y < y1; y++) {
        float dy = (float)y + 0.5f - cy;
        float dy2 = dy * dy;
        uint8_t *arow = alive_row(l->alive_buf, stride, y);
        float *crow = l->color_rgba + (size_t)y * (size_t)w * 4u;
        for (int x = x0; x < x1; x++) {
            float dx = (float)x + 0.5f - cx;
            if (dx * dx + dy2 < 81.0f && rng_f01(&l->rng) < 0.4f) {
                arow[x] = 1u;
                float *c = crow + (size_t)x * 4u;
                c[0] = hcol[0];
                c[1] = hcol[1];
                c[2] = hcol[2];
                c[3] = 0.0f;
            }
        }
    }
}


static void life_fill_toroidal_halo(life_t *l) {
    const int w = l->w;
    const int h = l->h;
    const int stride = l->u8_stride;
    uint8_t *buf = l->alive_buf;

    for (int y = 0; y < h; y++) {
        uint8_t *row = alive_row(buf, stride, y);
        row[-1] = row[w - 1];
        row[w] = row[0];
    }
    memcpy(buf, buf + (size_t)h * (size_t)stride, (size_t)(w + 2));
    memcpy(buf + (size_t)(h + 1) * (size_t)stride, buf + stride, (size_t)(w + 2));
}


static inline void life_hsum_row(const uint8_t *row, uint8_t *dst, int w) {
    int x = 0;
    for (; x + 16 <= w; x += 16) {
        uint8x16_t vl = vld1q_u8(row + x - 1);
        uint8x16_t vc = vld1q_u8(row + x);
        uint8x16_t vr = vld1q_u8(row + x + 1);
        vst1q_u8(dst + x, vaddq_u8(vaddq_u8(vl, vc), vr));
    }
    for (; x < w; x++) {
        dst[x] = (uint8_t)(row[x - 1] + row[x] + row[x + 1]);
    }
}


static inline void life_inherit_parent_color(life_t *l, int x, int y) {
    const int w = l->w;
    const int h = l->h;
    const int stride = l->u8_stride;
    const int ym1 = (y == 0) ? (h - 1) : (y - 1);
    const int yp1 = (y + 1 == h) ? 0 : (y + 1);
    const int xm1 = (x == 0) ? (w - 1) : (x - 1);
    const int xp1 = (x + 1 == w) ? 0 : (x + 1);

    const uint8_t *a_up  = alive_row(l->alive_buf, stride, ym1);
    const uint8_t *a_cur = alive_row(l->alive_buf, stride, y);
    const uint8_t *a_dn  = alive_row(l->alive_buf, stride, yp1);

    const float *c_up  = l->color_rgba + (size_t)ym1 * (size_t)w * 4u;
    const float *c_cur = l->color_rgba + (size_t)y   * (size_t)w * 4u;
    const float *c_dn  = l->color_rgba + (size_t)yp1 * (size_t)w * 4u;

    float32x4_t sum = vdupq_n_f32(0.0f);
    if (a_up[xm1]) sum = vaddq_f32(sum, vld1q_f32(c_up + (size_t)xm1 * 4u));
    if (a_up[x])   sum = vaddq_f32(sum, vld1q_f32(c_up + (size_t)x   * 4u));
    if (a_up[xp1]) sum = vaddq_f32(sum, vld1q_f32(c_up + (size_t)xp1 * 4u));
    if (a_cur[xm1]) sum = vaddq_f32(sum, vld1q_f32(c_cur + (size_t)xm1 * 4u));
    if (a_cur[xp1]) sum = vaddq_f32(sum, vld1q_f32(c_cur + (size_t)xp1 * 4u));
    if (a_dn[xm1]) sum = vaddq_f32(sum, vld1q_f32(c_dn + (size_t)xm1 * 4u));
    if (a_dn[x])   sum = vaddq_f32(sum, vld1q_f32(c_dn + (size_t)x   * 4u));
    if (a_dn[xp1]) sum = vaddq_f32(sum, vld1q_f32(c_dn + (size_t)xp1 * 4u));

    vst1q_f32(l->color_rgba + ((size_t)y * (size_t)w + (size_t)x) * 4u,
              vmulq_n_f32(sum, 1.0f / 3.0f));
}


static void life_step(life_t *l) {
    const int w = l->w;
    const int h = l->h;
    const int stride = l->u8_stride;

    life_fill_toroidal_halo(l);


    life_hsum_row(alive_row(l->alive_buf, stride, -1), l->hsum_ring[0], w);
    life_hsum_row(alive_row(l->alive_buf, stride,  0), l->hsum_ring[1], w);

    const uint8x16_t v_one   = vdupq_n_u8(1u);
    const uint8x16_t v_two   = vdupq_n_u8(2u);
    const uint8x16_t v_three = vdupq_n_u8(3u);
    const float32x4_t v_06   = vdupq_n_f32(0.6f);
    const float32x4_t v_trl  = vdupq_n_f32(TRAIL_DECAY);

    for (int y = 0; y < h; y++) {
        uint8_t *h_up  = l->hsum_ring[(y + 0) % 3];
        uint8_t *h_cur = l->hsum_ring[(y + 1) % 3];
        uint8_t *h_dn  = l->hsum_ring[(y + 2) % 3];
        life_hsum_row(alive_row(l->alive_buf, stride, y + 1), h_dn, w);

        const uint8_t *a_cur = alive_row(l->alive_buf, stride, y);
        uint8_t *a_nxt = alive_row(l->alive_next_buf, stride, y);
        float *c_row = l->color_rgba + (size_t)y * (size_t)w * 4u;
        float *t_row = l->trail_rgba + (size_t)y * (size_t)w * 4u;

        int x = 0;
        for (; x + 16 <= w; x += 16) {
            uint8x16_t va = vld1q_u8(a_cur + x);
            uint8x16_t vn = vsubq_u8(
                vaddq_u8(vaddq_u8(vld1q_u8(h_up + x), vld1q_u8(h_cur + x)), vld1q_u8(h_dn + x)),
                va);

            uint8x16_t v_eq3 = vceqq_u8(vn, v_three);
            uint8x16_t v_eq2 = vceqq_u8(vn, v_two);
            uint8x16_t v_al  = vtstq_u8(va, v_one);
            uint8x16_t v_born = vbicq_u8(v_eq3, v_al);
            uint8x16_t v_next = vandq_u8(
                vorrq_u8(v_born, vandq_u8(v_al, vorrq_u8(v_eq2, v_eq3))),
                v_one);
            vst1q_u8(a_nxt + x, v_next);


            uint64x2_t b64 = vreinterpretq_u64_u8(v_born);
            uint64_t lo = vgetq_lane_u64(b64, 0);
            uint64_t hi = vgetq_lane_u64(b64, 1);
            while (lo != 0) {
                int idx = __builtin_ctzll(lo) >> 3;
                lo &= ~(0xFFULL << (idx * 8));
                life_inherit_parent_color(l, x + idx, y);
            }
            while (hi != 0) {
                int idx = __builtin_ctzll(hi) >> 3;
                hi &= ~(0xFFULL << (idx * 8));
                life_inherit_parent_color(l, x + 8 + idx, y);
            }


            uint64x2_t a64 = vreinterpretq_u64_u8(v_al);
            if ((vgetq_lane_u64(a64, 0) | vgetq_lane_u64(a64, 1)) == 0) {
                for (int k = 0; k < 16; k++) {
                    size_t off = (size_t)(x + k) * 4u;
                    vst1q_f32(t_row + off, vmulq_f32(vld1q_f32(t_row + off), v_trl));
                }
            } else {
                for (int k = 0; k < 16; k++) {
                    size_t off = (size_t)(x + k) * 4u;
                    float32x4_t vc = vld1q_f32(c_row + off);
                    float32x4_t vt = vld1q_f32(t_row + off);
                    uint32x4_t vm = vdupq_n_u32(-(uint32_t)a_cur[x + k]);
                    vst1q_f32(t_row + off, vbslq_f32(vm, vmulq_f32(vc, v_06), vmulq_f32(vt, v_trl)));
                }
            }
        }

        for (; x < w; x++) {
            uint8_t a = a_cur[x];
            uint8_t n = (uint8_t)(h_up[x] + h_cur[x] + h_dn[x] - a);
            bool born = (!a) && (n == 3u);
            a_nxt[x] = (born || (a && (n == 2u || n == 3u))) ? 1u : 0u;
            if (born) life_inherit_parent_color(l, x, y);

            size_t off = (size_t)x * 4u;
            float32x4_t vc = vld1q_f32(c_row + off);
            float32x4_t vt = vld1q_f32(t_row + off);
            uint32x4_t vm = vdupq_n_u32(-(uint32_t)a);
            vst1q_f32(t_row + off, vbslq_f32(vm, vmulq_f32(vc, v_06), vmulq_f32(vt, v_trl)));
        }
    }

    uint8_t *tmp = l->alive_buf;
    l->alive_buf = l->alive_next_buf;
    l->alive_next_buf = tmp;
}


static void life_render(const life_t *l, float *dst_px) {
    const int w = l->w;
    const int h = l->h;
    const int stride = l->u8_stride;
    const float32x4_t v_25 = vdupq_n_f32(25.0f);

    for (int y = 0; y < h; y++) {
        const uint8_t *arow = alive_row(l->alive_buf, stride, y);
        const float *crow = l->color_rgba + (size_t)y * (size_t)w * 4u;
        const float *trow = l->trail_rgba + (size_t)y * (size_t)w * 4u;
        float *out = dst_px + (size_t)y * (size_t)w * 3u;

        int x = 0;
        for (; x + 4 <= w; x += 4) {
            uint32_t a4;
            memcpy(&a4, arow + x, sizeof(a4));
            float32x4x4_t t4 = vld4q_f32(trow + (size_t)x * 4u);
            if (a4 == 0) {
                float32x4x3_t rgb;
                rgb.val[0] = t4.val[0];
                rgb.val[1] = t4.val[1];
                rgb.val[2] = t4.val[2];
                vst3q_f32(out + (size_t)x * 3u, rgb);
            } else {
                float32x4x4_t c4 = vld4q_f32(crow + (size_t)x * 4u);
                uint32_t m_arr[4] = {
                    -(uint32_t)arow[x + 0],
                    -(uint32_t)arow[x + 1],
                    -(uint32_t)arow[x + 2],
                    -(uint32_t)arow[x + 3],
                };
                uint32x4_t vm = vld1q_u32(m_arr);
                float32x4x3_t rgb;
                rgb.val[0] = vbslq_f32(vm, vaddq_f32(c4.val[0], v_25), t4.val[0]);
                rgb.val[1] = vbslq_f32(vm, vaddq_f32(c4.val[1], v_25), t4.val[1]);
                rgb.val[2] = vbslq_f32(vm, vaddq_f32(c4.val[2], v_25), t4.val[2]);
                vst3q_f32(out + (size_t)x * 3u, rgb);
            }
        }
        for (; x < w; x++) {
            const float *src = arow[x] ? (crow + (size_t)x * 4u) : (trow + (size_t)x * 4u);
            float add = arow[x] ? 25.0f : 0.0f;
            out[(size_t)x * 3u + 0] = src[0] + add;
            out[(size_t)x * 3u + 1] = src[1] + add;
            out[(size_t)x * 3u + 2] = src[2] + add;
        }
    }
}

static void life_draw(ld_screen_t *s, double t, void *userdata) {
    life_t *l = (life_t *)userdata;
    bool restart = ld_screen_has_key(s, " ");

    if (l->movie == NULL) {
        if (s->resized || restart || l->w != s->width || l->h != s->height) {
            life_soup(l, s->width, s->height);
        }
    } else if (l->watching || s->resized || restart || l->w != s->width || l->h != s->height) {
        const uint8_t *image = ld_movie_read(l->movie, s->width, s->height, t);
        if (image) {
            ld_u8_to_f32_neon(image, s->px, (size_t)s->width * (size_t)s->height * 3u);
        }
        bool has_tap = ld_screen_has_tap(s);
        if (!l->watching || !(has_tap || restart)) {
            l->watching = true;
            return;
        }
        l->watching = false;
        l->touched = t;
        if (image) {
            life_awaken(l, image, s->width, s->height);
        } else {
            life_soup(l, s->width, s->height);
        }
    }

    for (size_t i = 0; i < s->finger_count; i++) {
        const ld_finger_t *f = &s->fingers[i];
        l->touched = t;
        life_sprinkle(l, f->x, f->y, t);
    }

    if (t - l->touched > IDLE_SECONDS) {
        l->touched = t;
        life_sprinkle(l, rng_uniform(&l->rng, 0.0f, (float)s->width),
                      rng_uniform(&l->rng, 0.0f, (float)s->height), t);
    }

    l->owed += s->dt * GENERATIONS_PER_SECOND;
    while (l->owed >= 1.0) {
        l->owed -= 1.0;
        life_step(l);
    }

    life_render(l, s->px);
}


static int cmp_double(const void *a, const void *b) {
    double da = *(const double *)a;
    double db = *(const double *)b;
    return (da > db) - (da < db);
}

static int run_self_test(void) {
    life_t l;
    life_init(&l, NULL, 1ULL);
    life_soup(&l, 9, 9);


    memset(l.alive_buf, 0, (size_t)(l.h + 2) * (size_t)l.u8_stride);
    for (int x = 3; x < 6; x++) {
        alive_row(l.alive_buf, l.u8_stride, 4)[x] = 1u;
        float *c = l.color_rgba + ((size_t)4 * 9u + (size_t)x) * 4u;
        c[0] = 30.0f; c[1] = 60.0f; c[2] = 90.0f; c[3] = 0.0f;
    }

    life_step(&l);

    for (int y = 0; y < 9; y++) {
        const uint8_t *row = alive_row(l.alive_buf, l.u8_stride, y);
        for (int x = 0; x < 9; x++) {
            uint8_t expect = (x == 4 && y >= 3 && y <= 5) ? 1u : 0u;
            if (row[x] != expect) {
                fprintf(stderr, "FAIL life blinker gen1 at (%d,%d): got %u want %u\n", x, y, row[x], expect);
                life_destroy(&l);
                return 1;
            }
        }
    }
    const float *c34 = l.color_rgba + ((size_t)3 * 9u + 4u) * 4u;
    if (fabsf(c34[0] - 30.0f) > 1e-3f || fabsf(c34[1] - 60.0f) > 1e-3f || fabsf(c34[2] - 90.0f) > 1e-3f) {
        fprintf(stderr, "FAIL life color inheritance: got (%.2f, %.2f, %.2f)\n", c34[0], c34[1], c34[2]);
        life_destroy(&l);
        return 1;
    }

    life_step(&l);

    for (int y = 0; y < 9; y++) {
        const uint8_t *row = alive_row(l.alive_buf, l.u8_stride, y);
        for (int x = 0; x < 9; x++) {
            uint8_t expect = (y == 4 && x >= 3 && x <= 5) ? 1u : 0u;
            if (row[x] != expect) {
                fprintf(stderr, "FAIL life blinker gen2 at (%d,%d): got %u want %u\n", x, y, row[x], expect);
                life_destroy(&l);
                return 1;
            }
        }
    }


    memset(l.alive_buf, 0, (size_t)(l.h + 2) * (size_t)l.u8_stride);
    alive_row(l.alive_buf, l.u8_stride, 0)[8] = 1u;
    alive_row(l.alive_buf, l.u8_stride, 0)[0] = 1u;
    alive_row(l.alive_buf, l.u8_stride, 0)[1] = 1u;
    life_step(&l);
    if (!alive_row(l.alive_buf, l.u8_stride, 8)[0] ||
        !alive_row(l.alive_buf, l.u8_stride, 0)[0] ||
        !alive_row(l.alive_buf, l.u8_stride, 1)[0]) {
        fprintf(stderr, "FAIL life toroidal edge wrap\n");
        life_destroy(&l);
        return 1;
    }

    life_destroy(&l);
    printf("PASS dots-life self-test (blinker + color inheritance + toroidal wrap)\n");
    return 0;
}

static int run_bench(int frames, int width, int height, uint64_t seed, double fps) {
    life_t l;
    life_init(&l, NULL, seed);

    ld_screen_t s;
    memset(&s, 0, sizeof(s));
    s.width = width;
    s.height = height;
    s.px = alloc_aligned64((size_t)width * (size_t)height * 3u * sizeof(float));
    s.resized = true;
    s.dt = 1.0 / fps;
    uint8_t *u8 = alloc_aligned64((size_t)width * (size_t)height * 3u);
    double *step_times = malloc((size_t)frames * sizeof(double));
    double *frame_times = malloc((size_t)frames * sizeof(double));

    life_draw(&s, 0.0, &l);
    ld_dither_f32_to_u8_neon(s.px, u8, width, height, 1.0f);
    s.resized = false;

    uint64_t checksum = 0;
    for (int i = 0; i < frames; i++) {
        double t0 = ld_monotonic_sec();
        life_step(&l);
        double t1 = ld_monotonic_sec();
        life_render(&l, s.px);
        ld_dither_f32_to_u8_neon(s.px, u8, width, height, 1.0f);
        double t2 = ld_monotonic_sec();
        step_times[i] = (t1 - t0) * 1000.0;
        frame_times[i] = (t2 - t0) * 1000.0;
        checksum += u8[0] + u8[(size_t)width * (size_t)height * 3u / 2u];
    }

    qsort(step_times, (size_t)frames, sizeof(double), cmp_double);
    qsort(frame_times, (size_t)frames, sizeof(double), cmp_double);
    double smed = step_times[frames / 2];
    double fmed = frame_times[frames / 2];
    double fp95 = frame_times[(int)((double)(frames - 1) * 0.95)];

    printf("{\"toy\":\"dots-life\",\"width\":%d,\"height\":%d,\"frames\":%d,"
           "\"step_median_ms\":%.4f,\"total_median_ms\":%.4f,\"total_p95_ms\":%.4f,"
           "\"fps_cap\":%.1f,\"checksum\":%llu}\n",
           width, height, frames, smed, fmed, fp95,
           fmed > 0.0 ? (1000.0 / fmed) : 0.0, (unsigned long long)checksum);

    free(step_times);
    free(frame_times);
    free(u8);
    free(s.px);
    life_destroy(&l);
    return 0;
}

static void print_usage(FILE *out) {
    fprintf(out,
        "Usage: dots-life [OPTIONS] [media]\n"
        "Conway's Game of Life whose newborn cells inherit their parents' colors.\n\n"
        "Options:\n"
        "  -L, --landscape        Request landscape orientation\n"
        "  --hdr [PEAK]           HDR peak luminance multiplier (1.2..8.0, default 4)\n"
        "  --square               Draw rounded squares instead of circles\n"
        "  --halftone             Shrink darker dots like printed halftone\n"
        "  --seed N               Deterministic PRNG seed\n"
        "  --fps FPS              Target frame rate (default 30)\n"
        "  --bench N              Run N headless benchmark steps+renders and print JSON\n"
        "  --bench-size WxH       Dot dimensions for --bench (default 258x144)\n"
        "  --self-test            Run built-in Conway rules & color inheritance test\n"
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
                fprintf(stderr, "dots-life: %s\n", err);
                return 2;
            }
        } else if (strcmp(arg, "--seed") == 0 || strncmp(arg, "--seed=", 7) == 0) {
            const char *val = (arg[6] == '=') ? (arg + 7) : ((i + 1 < argc) ? argv[++i] : NULL);
            if (!val || !*val) {
                fprintf(stderr, "dots-life: --seed requires an integer\n");
                return 2;
            }
            char *end = NULL;
            errno = 0;
            seed = strtoull(val, &end, 0);
            if (errno != 0 || !end || *end != '\0') {
                fprintf(stderr, "dots-life: invalid --seed '%s'\n", val);
                return 2;
            }
            has_seed = true;
        } else if (strcmp(arg, "--fps") == 0 || strncmp(arg, "--fps=", 6) == 0) {
            const char *val = (arg[5] == '=') ? (arg + 6) : ((i + 1 < argc) ? argv[++i] : NULL);
            if (!val || !*val) {
                fprintf(stderr, "dots-life: --fps requires a number\n");
                return 2;
            }
            char *end = NULL;
            fps = strtod(val, &end);
            if (!end || *end != '\0' || !isfinite(fps) || fps <= 0.0) {
                fprintf(stderr, "dots-life: invalid --fps '%s'\n", val);
                return 2;
            }
        } else if (strcmp(arg, "--bench") == 0) {
            if (i + 1 >= argc) {
                fprintf(stderr, "dots-life: --bench requires frame count\n");
                return 2;
            }
            bench_frames = atoi(argv[++i]);
            if (bench_frames < 1) {
                fprintf(stderr, "dots-life: --bench must be >= 1\n");
                return 2;
            }
        } else if (strcmp(arg, "--bench-size") == 0) {
            if (i + 1 >= argc || sscanf(argv[++i], "%dx%d", &bench_w, &bench_h) != 2 || bench_w < 2 || bench_h < 2) {
                fprintf(stderr, "dots-life: --bench-size expects WxH (e.g. 258x144)\n");
                return 2;
            }
        } else if (strcmp(arg, "--self-test") == 0) {
            self_test = true;
        } else if (arg[0] == '-' && arg[1] != '\0') {
            fprintf(stderr, "dots-life: unrecognized option '%s'\n", arg);
            return 2;
        } else if (!media) {
            media = arg;
        } else {
            fprintf(stderr, "dots-life: unexpected argument '%s'\n", arg);
            return 2;
        }
    }

    if (!has_seed) {
        seed = ld_monotonic_ns() ^ ((uint64_t)getpid() << 32) ^ 0xa0761d6478bd642fULL;
    }

    if (self_test) return run_self_test();
    if (bench_frames > 0) return run_bench(bench_frames, bench_w, bench_h, seed, fps);

    ld_movie_t *movie = NULL;
    if (media) {
        char err[256];
        movie = ld_movie_open_err(media, 30.0, err, sizeof(err));
        if (!movie) {
            fprintf(stderr, "dots-life: %s\n", err[0] ? err : "failed to open media");
            return 1;
        }
    }

    life_t life;
    life_init(&life, movie, seed);

    ld_run_opts_t opts = ld_run_opts_default();
    opts.fps = fps;
    opts.landscape = landscape;
    opts.gamma = movie ? 0.0f : 1.0f;
    opts.hdr = hdr;
    opts.round_dots = round_dots;
    opts.halftone = halftone;

    int rc = ld_run(life_draw, &life, &opts);

    life_destroy(&life);
    if (movie) ld_movie_close(movie);
    return (rc == 0) ? 0 : 1;
}
