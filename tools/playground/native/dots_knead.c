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

#define KNEAD_STEP_HZ      60.0
#define KNEAD_PI           3.14159265358979323846f
#define KNEAD_MAX_TRACKED  LD_MAX_FINGERS

static void *alloc_aligned64(size_t bytes) {
    if (bytes == 0) bytes = 64;
    if (bytes > SIZE_MAX - 63u) {
        fputs("dots-knead: allocation size overflow\n", stderr);
        abort();
    }
    size_t sz = (bytes + 63u) & ~(size_t)63u;
    void *p = aligned_alloc(64, sz);
    if (!p) {
        fputs("dots-knead: out of memory\n", stderr);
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
} tracked_finger_t;

typedef struct {
    ld_movie_t *movie;

    int w;
    int h;
    int step;
    int gw;
    int gh;
    int gstride;
    int vstride;

    size_t u_cap;
    size_t v_cap;
    size_t base_cap;
    int row_cap;
    int trig_x_cap;
    int trig_y_cap;
    int trig_d_cap;

    float *ux;
    float *uy;
    float *ux_next;
    float *uy_next;
    float *vx;
    float *vy;

    float *base_rgba;
    float *row_ux;
    float *row_uy;
    float *row_sh;

    float *sin_x;
    float *cos_x;
    float *sin_y;
    float *cos_y;
    float *sin_d;
    float *gauss_ex;

    tracked_finger_t prev_fingers[KNEAD_MAX_TRACKED];
    size_t prev_count;

    bool clay_mode;
    bool is_flat;
    double owed;
    double last_tick_haptic;
    double last_thud_haptic;
    float peak_strain_prev;
    float max_disp;
    float energy;


    uint64_t haptic_count;
    int last_haptic_preset;
} knead_t;

static inline float *grid_row(float *buf, int stride, int gy) {
    return buf + (size_t)(gy + 1) * (size_t)stride + 1;
}

static inline const float *grid_row_c(const float *buf, int stride, int gy) {
    return buf + (size_t)(gy + 1) * (size_t)stride + 1;
}

static inline void knead_haptic(knead_t *k, ld_screen_t *s, int ms, int strength, int preset) {
    k->haptic_count++;
    k->last_haptic_preset = preset;
    ld_screen_haptic(s, ms, strength, preset);
}

static void knead_init(knead_t *k, ld_movie_t *movie) {
    memset(k, 0, sizeof(*k));
    k->movie = movie;
    k->is_flat = true;
    k->last_tick_haptic = -1.0;
    k->last_thud_haptic = -1.0;
}

static void knead_destroy(knead_t *k) {
    free(k->ux);
    free(k->uy);
    free(k->ux_next);
    free(k->uy_next);
    free(k->vx);
    free(k->vy);
    free(k->base_rgba);
    free(k->row_ux);
    free(k->row_uy);
    free(k->row_sh);
    free(k->sin_x);
    free(k->cos_x);
    free(k->sin_y);
    free(k->cos_y);
    free(k->sin_d);
    free(k->gauss_ex);
    memset(k, 0, sizeof(*k));
}

static void knead_resize(knead_t *k, int width, int height) {
    if (width < 2) width = 2;
    if (height < 2) height = 2;

    int step = (width >= 64 && height >= 48) ? 2 : 1;
    int gw = (width - 1) / step + 2;
    int gh = (height - 1) / step + 2;
    int gstride = (gw + 2 + 15) & ~15;
    int vstride = (gw + 15) & ~15;

    size_t u_need = (size_t)(gh + 2) * (size_t)gstride;
    size_t v_need = (size_t)gh * (size_t)vstride;
    size_t base_need = (size_t)height * (size_t)width * 4u;

    if (u_need > k->u_cap) {
        free(k->ux);
        free(k->uy);
        free(k->ux_next);
        free(k->uy_next);
        k->ux = alloc_aligned64(u_need * sizeof(float));
        k->uy = alloc_aligned64(u_need * sizeof(float));
        k->ux_next = alloc_aligned64(u_need * sizeof(float));
        k->uy_next = alloc_aligned64(u_need * sizeof(float));
        k->u_cap = u_need;
    }
    if (v_need > k->v_cap) {
        free(k->vx);
        free(k->vy);
        k->vx = alloc_aligned64(v_need * sizeof(float));
        k->vy = alloc_aligned64(v_need * sizeof(float));
        k->v_cap = v_need;
    }
    if (base_need > k->base_cap) {
        free(k->base_rgba);
        k->base_rgba = alloc_aligned64(base_need * sizeof(float));
        k->base_cap = base_need;
    }
    if (width + 16 > k->row_cap) {
        free(k->row_ux);
        free(k->row_uy);
        free(k->row_sh);
        k->row_cap = (width + 31) & ~15;
        k->row_ux = alloc_aligned64((size_t)k->row_cap * sizeof(float));
        k->row_uy = alloc_aligned64((size_t)k->row_cap * sizeof(float));
        k->row_sh = alloc_aligned64((size_t)k->row_cap * sizeof(float));
    }
    if (width + 16 > k->trig_x_cap || gw + 16 > k->trig_x_cap) {
        free(k->sin_x);
        free(k->cos_x);
        free(k->gauss_ex);
        int need = width > gw ? width : gw;
        k->trig_x_cap = (need + 31) & ~15;
        k->sin_x = alloc_aligned64((size_t)k->trig_x_cap * sizeof(float));
        k->cos_x = alloc_aligned64((size_t)k->trig_x_cap * sizeof(float));
        k->gauss_ex = alloc_aligned64((size_t)k->trig_x_cap * sizeof(float));
    }
    if (height + 16 > k->trig_y_cap) {
        free(k->sin_y);
        free(k->cos_y);
        k->trig_y_cap = (height + 31) & ~15;
        k->sin_y = alloc_aligned64((size_t)k->trig_y_cap * sizeof(float));
        k->cos_y = alloc_aligned64((size_t)k->trig_y_cap * sizeof(float));
    }
    if (width + height + 16 > k->trig_d_cap) {
        free(k->sin_d);
        k->trig_d_cap = (width + height + 31) & ~15;
        k->sin_d = alloc_aligned64((size_t)k->trig_d_cap * sizeof(float));
    }

    k->w = width;
    k->h = height;
    k->step = step;
    k->gw = gw;
    k->gh = gh;
    k->gstride = gstride;
    k->vstride = vstride;

    memset(k->ux, 0, u_need * sizeof(float));
    memset(k->uy, 0, u_need * sizeof(float));
    memset(k->ux_next, 0, u_need * sizeof(float));
    memset(k->uy_next, 0, u_need * sizeof(float));
    memset(k->vx, 0, v_need * sizeof(float));
    memset(k->vy, 0, v_need * sizeof(float));
    k->prev_count = 0;
    k->is_flat = true;
    k->max_disp = 0.0f;
    k->energy = 0.0f;
    k->peak_strain_prev = 0.0f;
}

static inline float clampf(float v, float lo, float hi) {
    return v < lo ? lo : (v > hi ? hi : v);
}

static inline float knead_base_radius(const knead_t *k) {
    float m = (float)(k->w < k->h ? k->w : k->h);
    return clampf(m * 0.145f, 7.0f, 34.0f);
}


static void knead_apply_poke(knead_t *k, float px, float py, float strength) {
    const float inv_step = 1.0f / (float)k->step;
    const float cx = px * inv_step;
    const float cy = py * inv_step;
    const float sigma = knead_base_radius(k) * 0.72f * inv_step;
    const float inv_2s2 = 1.0f / (2.0f * sigma * sigma);
    const float reach = sigma * 3.4f + 1.0f;

    int gx0 = (int)floorf(cx - reach);
    int gx1 = (int)ceilf(cx + reach);
    int gy0 = (int)floorf(cy - reach);
    int gy1 = (int)ceilf(cy + reach);
    if (gx0 < 1) gx0 = 1;
    if (gx1 > k->gw - 1) gx1 = k->gw - 1;
    if (gy0 < 1) gy0 = 1;
    if (gy1 > k->gh - 1) gy1 = k->gh - 1;
    if (gx0 >= gx1 || gy0 >= gy1) return;

    float *ex = k->gauss_ex;
    for (int gx = gx0; gx < gx1; gx++) {
        float dx = (float)gx - cx;
        ex[gx] = expf(-(dx * dx) * inv_2s2);
    }

    const float u_amp = strength * 0.45f;
    const float v_amp = strength * 0.78f;

    for (int gy = gy0; gy < gy1; gy++) {
        float dy = (float)gy - cy;
        float ey = expf(-(dy * dy) * inv_2s2);
        float *uxr = grid_row(k->ux, k->gstride, gy);
        float *uyr = grid_row(k->uy, k->gstride, gy);
        float *vxr = k->vx + (size_t)gy * (size_t)k->vstride;
        float *vyr = k->vy + (size_t)gy * (size_t)k->vstride;

        for (int gx = gx0; gx < gx1; gx++) {
            float dx = (float)gx - cx;
            float r2 = dx * dx + dy * dy;
            if (r2 < 1e-4f) continue;
            float w = ex[gx] * ey;

            float inv_r = 1.0f / sqrtf(r2);
            float ring = (r2 * inv_2s2) * 1.45f * w;
            float nx = dx * inv_r;
            float ny = dy * inv_r;
            vxr[gx] += nx * ring * v_amp;
            vyr[gx] += ny * ring * v_amp;
            uxr[gx] += nx * ring * u_amp;
            uyr[gx] += ny * ring * u_amp;
        }
    }
    k->is_flat = false;
}


static void knead_apply_drag(knead_t *k, float px, float py, float dx_dots, float dy_dots, float scale) {
    const float inv_step = 1.0f / (float)k->step;
    const float cx = px * inv_step;
    const float cy = py * inv_step;
    const float sigma = knead_base_radius(k) * inv_step;
    const float inv_2s2 = 1.0f / (2.0f * sigma * sigma);
    const float reach = sigma * 3.1f + 1.0f;

    int gx0 = (int)floorf(cx - reach);
    int gx1 = (int)ceilf(cx + reach);
    int gy0 = (int)floorf(cy - reach);
    int gy1 = (int)ceilf(cy + reach);
    if (gx0 < 1) gx0 = 1;
    if (gx1 > k->gw - 1) gx1 = k->gw - 1;
    if (gy0 < 1) gy0 = 1;
    if (gy1 > k->gh - 1) gy1 = k->gh - 1;
    if (gx0 >= gx1 || gy0 >= gy1) return;

    float *ex = k->gauss_ex;
    for (int gx = gx0; gx < gx1; gx++) {
        float d = (float)gx - cx;
        ex[gx] = expf(-(d * d) * inv_2s2);
    }

    const float ux_imp = dx_dots * (0.58f * scale);
    const float uy_imp = dy_dots * (0.58f * scale);
    const float vx_imp = dx_dots * (0.34f * scale);
    const float vy_imp = dy_dots * (0.34f * scale);

    for (int gy = gy0; gy < gy1; gy++) {
        float d = (float)gy - cy;
        float ey = expf(-(d * d) * inv_2s2);
        float *uxr = grid_row(k->ux, k->gstride, gy);
        float *uyr = grid_row(k->uy, k->gstride, gy);
        float *vxr = k->vx + (size_t)gy * (size_t)k->vstride;
        float *vyr = k->vy + (size_t)gy * (size_t)k->vstride;

        float32x4_t v_ux = vdupq_n_f32(ux_imp * ey);
        float32x4_t v_uy = vdupq_n_f32(uy_imp * ey);
        float32x4_t v_vx = vdupq_n_f32(vx_imp * ey);
        float32x4_t v_vy = vdupq_n_f32(vy_imp * ey);

        int gx = gx0;
        for (; gx + 4 <= gx1; gx += 4) {
            float32x4_t ve = vld1q_f32(ex + gx);
            vst1q_f32(uxr + gx, vfmaq_f32(vld1q_f32(uxr + gx), ve, v_ux));
            vst1q_f32(uyr + gx, vfmaq_f32(vld1q_f32(uyr + gx), ve, v_uy));
            vst1q_f32(vxr + gx, vfmaq_f32(vld1q_f32(vxr + gx), ve, v_vx));
            vst1q_f32(vyr + gx, vfmaq_f32(vld1q_f32(vyr + gx), ve, v_vy));
        }
        for (; gx < gx1; gx++) {
            float w = ex[gx] * ey;
            uxr[gx] += w * ux_imp;
            uyr[gx] += w * uy_imp;
            vxr[gx] += w * vx_imp;
            vyr[gx] += w * vy_imp;
        }
    }
    k->is_flat = false;
}


static void knead_apply_pinch_twist(
    knead_t *k,
    float cx_dots,
    float cy_dots,
    float radius_dots,
    float ds,
    float dtheta
) {
    const float inv_step = 1.0f / (float)k->step;
    const float cx = cx_dots * inv_step;
    const float cy = cy_dots * inv_step;
    const float sigma = radius_dots * inv_step;
    const float inv_2s2 = 1.0f / (2.0f * sigma * sigma);
    const float reach = sigma * 3.0f + 1.0f;

    int gx0 = (int)floorf(cx - reach);
    int gx1 = (int)ceilf(cx + reach);
    int gy0 = (int)floorf(cy - reach);
    int gy1 = (int)ceilf(cy + reach);
    if (gx0 < 1) gx0 = 1;
    if (gx1 > k->gw - 1) gx1 = k->gw - 1;
    if (gy0 < 1) gy0 = 1;
    if (gy1 > k->gh - 1) gy1 = k->gh - 1;
    if (gx0 >= gx1 || gy0 >= gy1) return;

    float *ex = k->gauss_ex;
    for (int gx = gx0; gx < gx1; gx++) {
        float d = (float)gx - cx;
        ex[gx] = expf(-(d * d) * inv_2s2);
    }

    const float fstep = (float)k->step;
    const float s_u = ds * 0.65f;
    const float s_v = ds * 0.35f;
    const float t_u = dtheta * 0.72f;
    const float t_v = dtheta * 0.38f;

    for (int gy = gy0; gy < gy1; gy++) {
        float rdy = ((float)gy - cy) * fstep;
        float ey = expf(-(((float)gy - cy) * ((float)gy - cy)) * inv_2s2);
        float *uxr = grid_row(k->ux, k->gstride, gy);
        float *uyr = grid_row(k->uy, k->gstride, gy);
        float *vxr = k->vx + (size_t)gy * (size_t)k->vstride;
        float *vyr = k->vy + (size_t)gy * (size_t)k->vstride;

        for (int gx = gx0; gx < gx1; gx++) {
            float rdx = ((float)gx - cx) * fstep;
            float w = ex[gx] * ey;

            uxr[gx] += w * (rdx * s_u - rdy * t_u);
            uyr[gx] += w * (rdy * s_u + rdx * t_u);
            vxr[gx] += w * (rdx * s_v - rdy * t_v);
            vyr[gx] += w * (rdy * s_v + rdx * t_v);
        }
    }
    k->is_flat = false;
}

static void knead_handle_input(knead_t *k, ld_screen_t *s, double t) {

    if (ld_screen_has_key(s, " ")) {
        k->clay_mode = !k->clay_mode;
        if (!k->clay_mode && !k->is_flat && k->max_disp > 1.5f) {
            knead_haptic(k, s, 28, 200, 2);
            k->last_thud_haptic = t;
        } else {
            knead_haptic(k, s, 12, 110, 1);
        }
    }


    if (ld_screen_has_key(s, "r") || ld_screen_has_key(s, "R")) {
        bool was_stretched = (!k->is_flat && k->max_disp > 1.0f);
        k->clay_mode = false;
        if (was_stretched) {
            for (int gy = 1; gy < k->gh - 1; gy++) {
                float *uxr = grid_row(k->ux, k->gstride, gy);
                float *uyr = grid_row(k->uy, k->gstride, gy);
                float *vxr = k->vx + (size_t)gy * (size_t)k->vstride;
                float *vyr = k->vy + (size_t)gy * (size_t)k->vstride;
                for (int gx = 1; gx < k->gw - 1; gx++) {
                    vxr[gx] = -uxr[gx] * 0.42f;
                    vyr[gx] = -uyr[gx] * 0.42f;
                    uxr[gx] *= 0.35f;
                    uyr[gx] *= 0.35f;
                }
            }
            knead_haptic(k, s, 32, 220, 2);
            k->last_thud_haptic = t;
        } else {
            memset(k->ux, 0, (size_t)(k->gh + 2) * (size_t)k->gstride * sizeof(float));
            memset(k->uy, 0, (size_t)(k->gh + 2) * (size_t)k->gstride * sizeof(float));
            memset(k->vx, 0, (size_t)k->gh * (size_t)k->vstride * sizeof(float));
            memset(k->vy, 0, (size_t)k->gh * (size_t)k->vstride * sizeof(float));
            k->is_flat = true;
            k->max_disp = 0.0f;
            k->energy = 0.0f;
        }
    }


    float p0x[KNEAD_MAX_TRACKED], p0y[KNEAD_MAX_TRACKED];
    float p1x[KNEAD_MAX_TRACKED], p1y[KNEAD_MAX_TRACKED];
    size_t matched = 0;

    float drag_energy = 0.0f;
    bool poked = false;
    const float base_r = knead_base_radius(k);

    for (size_t i = 0; i < s->finger_count && i < KNEAD_MAX_TRACKED; i++) {
        const ld_finger_t *f = &s->fingers[i];
        if (f->cancelled) continue;
        if (f->down) {
            float sx = f->x - f->dx;
            float sy = f->y - f->dy;
            float poke_strength = clampf(base_r * 0.48f, 3.2f, 12.0f);
            knead_apply_poke(k, sx, sy, poke_strength);
            poked = true;
            float idist = hypotf(f->dx, f->dy);
            if (idist > 0.25f) {
                knead_apply_drag(k, f->x, f->y, clampf(f->dx, -base_r, base_r), clampf(f->dy, -base_r, base_r), 1.0f);
                drag_energy += idist;
            }
            continue;
        }


        for (size_t j = 0; j < k->prev_count; j++) {
            if (k->prev_fingers[j].id == f->id) {
                float px = k->prev_fingers[j].x;
                float py = k->prev_fingers[j].y;
                float dx = f->x - px;
                float dy = f->y - py;
                float dist = hypotf(dx, dy);
                if (dist > 0.08f) {

                    int stamps = (int)ceilf(dist / fmaxf(base_r * 0.45f, 3.0f));
                    if (stamps < 1) stamps = 1;
                    if (stamps > 5) stamps = 5;
                    float inv_stamps = 1.0f / (float)stamps;
                    float step_dx = clampf(dx * inv_stamps, -base_r * 1.1f, base_r * 1.1f);
                    float step_dy = clampf(dy * inv_stamps, -base_r * 1.1f, base_r * 1.1f);
                    for (int st = 1; st <= stamps; st++) {
                        float alpha = (float)st * inv_stamps;
                        knead_apply_drag(k, px + dx * alpha, py + dy * alpha, step_dx, step_dy, 1.0f);
                    }
                    drag_energy += dist;
                }
                p0x[matched] = px;
                p0y[matched] = py;
                p1x[matched] = f->x;
                p1y[matched] = f->y;
                matched++;
                break;
            }
        }
    }


    if (matched >= 2) {
        float c0x = 0.0f, c0y = 0.0f, c1x = 0.0f, c1y = 0.0f;
        for (size_t m = 0; m < matched; m++) {
            c0x += p0x[m]; c0y += p0y[m];
            c1x += p1x[m]; c1y += p1y[m];
        }
        float inv_m = 1.0f / (float)matched;
        c0x *= inv_m; c0y *= inv_m;
        c1x *= inv_m; c1y *= inv_m;

        float denom = 0.0f, dot = 0.0f, cross = 0.0f, spread = 0.0f;
        for (size_t m = 0; m < matched; m++) {
            float ax = p0x[m] - c0x, ay = p0y[m] - c0y;
            float bx = p1x[m] - c1x, by = p1y[m] - c1y;
            denom += ax * ax + ay * ay;
            dot += ax * bx + ay * by;
            cross += ax * by - ay * bx;
            spread += hypotf(bx, by);
        }
        if (denom > 9.0f) {
            float scale_ratio = sqrtf(dot * dot + cross * cross) / denom;
            float ds = clampf(scale_ratio - 1.0f, -0.32f, 0.32f);
            float dtheta = clampf(atan2f(cross, dot), -0.42f, 0.42f);
            if (fabsf(ds) > 0.004f || fabsf(dtheta) > 0.006f) {
                float avg_r = spread * inv_m;
                float min_dim = (float)(k->w < k->h ? k->w : k->h);
                float r_eff = clampf(avg_r * 1.25f, base_r * 1.15f, min_dim * 0.44f);
                knead_apply_pinch_twist(k, c1x, c1y, r_eff, ds, dtheta);
                drag_energy += (fabsf(ds) + fabsf(dtheta)) * avg_r * 1.6f;
            }
        }
    }


    if (poked) {
        knead_haptic(k, s, 14, 150, 1);
    } else if (drag_energy > 2.2f && (t - k->last_tick_haptic) >= 0.085) {
        int strength = (int)clampf(52.0f + drag_energy * 5.2f, 55.0f, 145.0f);
        knead_haptic(k, s, 12, strength, 0);
        k->last_tick_haptic = t;
    }


    size_t next_cnt = 0;
    for (size_t i = 0; i < s->finger_count && next_cnt < KNEAD_MAX_TRACKED; i++) {
        if (!s->fingers[i].up) {
            k->prev_fingers[next_cnt].id = s->fingers[i].id;
            k->prev_fingers[next_cnt].x = s->fingers[i].x;
            k->prev_fingers[next_cnt].y = s->fingers[i].y;
            next_cnt++;
        }
    }
    k->prev_count = next_cnt;
}


static void knead_step(knead_t *k) {
    if (k->is_flat) return;

    const int gw = k->gw;
    const int gh = k->gh;
    const int gstride = k->gstride;
    const int vstride = k->vstride;

    const float min_dim = (float)(k->w < k->h ? k->w : k->h);
    const float u_max = clampf(min_dim * 0.36f, 4.0f, 160.0f);
    const float u_max2 = u_max * u_max;
    const float v_max = u_max * 0.45f;

    const float k_couple = k->clay_mode ? 0.0f : 0.20f;
    const float k_spring = k->clay_mode ? 0.0f : 0.036f;
    const float damp     = k->clay_mode ? 0.78f : 0.942f;

    const float32x4_t v_four    = vdupq_n_f32(4.0f);
    const float32x4_t v_kc      = vdupq_n_f32(k_couple);
    const float32x4_t v_ks      = vdupq_n_f32(k_spring);
    const float32x4_t v_damp    = vdupq_n_f32(damp);
    const float32x4_t v_umax    = vdupq_n_f32(u_max);
    const float32x4_t v_umax2   = vdupq_n_f32(u_max2);
    const float32x4_t v_vmax    = vdupq_n_f32(v_max);
    const float32x4_t v_nvmax   = vdupq_n_f32(-v_max);
    const float32x4_t v_half    = vdupq_n_f32(0.5f);

    float32x4_t v_max_u2 = vdupq_n_f32(0.0f);
    float32x4_t v_max_v2 = vdupq_n_f32(0.0f);
    float32x4_t v_energy = vdupq_n_f32(0.0f);


    memset(grid_row(k->ux_next, gstride, 0), 0, (size_t)gw * sizeof(float));
    memset(grid_row(k->uy_next, gstride, 0), 0, (size_t)gw * sizeof(float));
    if (gh > 1) {
        memset(grid_row(k->ux_next, gstride, gh - 1), 0, (size_t)gw * sizeof(float));
        memset(grid_row(k->uy_next, gstride, gh - 1), 0, (size_t)gw * sizeof(float));
    }

    for (int gy = 1; gy < gh - 1; gy++) {
        const float *ux_up  = grid_row_c(k->ux, gstride, gy - 1);
        const float *ux_cur = grid_row_c(k->ux, gstride, gy);
        const float *ux_dn  = grid_row_c(k->ux, gstride, gy + 1);

        const float *uy_up  = grid_row_c(k->uy, gstride, gy - 1);
        const float *uy_cur = grid_row_c(k->uy, gstride, gy);
        const float *uy_dn  = grid_row_c(k->uy, gstride, gy + 1);

        float *vxr = k->vx + (size_t)gy * (size_t)vstride;
        float *vyr = k->vy + (size_t)gy * (size_t)vstride;
        float *ux_out = grid_row(k->ux_next, gstride, gy);
        float *uy_out = grid_row(k->uy_next, gstride, gy);

        ux_out[0] = 0.0f;
        uy_out[0] = 0.0f;
        vxr[0] = 0.0f;
        vyr[0] = 0.0f;

        int gx = 1;
        for (; gx + 4 <= gw - 1; gx += 4) {
            float32x4_t cx = vld1q_f32(ux_cur + gx);
            float32x4_t cy = vld1q_f32(uy_cur + gx);
            float32x4_t lx = vfmsq_f32(
                vaddq_f32(vaddq_f32(vld1q_f32(ux_up + gx), vld1q_f32(ux_dn + gx)),
                          vaddq_f32(vld1q_f32(ux_cur + gx - 1), vld1q_f32(ux_cur + gx + 1))),
                cx, v_four);
            float32x4_t ly = vfmsq_f32(
                vaddq_f32(vaddq_f32(vld1q_f32(uy_up + gx), vld1q_f32(uy_dn + gx)),
                          vaddq_f32(vld1q_f32(uy_cur + gx - 1), vld1q_f32(uy_cur + gx + 1))),
                cy, v_four);

            float32x4_t fx = vfmsq_f32(vmulq_f32(lx, v_kc), cx, v_ks);
            float32x4_t fy = vfmsq_f32(vmulq_f32(ly, v_kc), cy, v_ks);

            float32x4_t nvx = vmulq_f32(vaddq_f32(vld1q_f32(vxr + gx), fx), v_damp);
            float32x4_t nvy = vmulq_f32(vaddq_f32(vld1q_f32(vyr + gx), fy), v_damp);
            nvx = vminq_f32(vmaxq_f32(nvx, v_nvmax), v_vmax);
            nvy = vminq_f32(vmaxq_f32(nvy, v_nvmax), v_vmax);

            float32x4_t nux = vaddq_f32(cx, nvx);
            float32x4_t nuy = vaddq_f32(cy, nvy);

            float32x4_t u2 = vfmaq_f32(vmulq_f32(nux, nux), nuy, nuy);
            uint32x4_t over = vcgtq_f32(u2, v_umax2);
            if (vmaxvq_u32(over) != 0u) {
                float32x4_t safe_u2 = vmaxq_f32(u2, v_umax2);
                float32x4_t inv_r = vrsqrteq_f32(safe_u2);
                inv_r = vmulq_f32(inv_r, vrsqrtsq_f32(vmulq_f32(safe_u2, inv_r), inv_r));
                float32x4_t sc = vmulq_f32(v_umax, inv_r);
                nux = vbslq_f32(over, vmulq_f32(nux, sc), nux);
                nuy = vbslq_f32(over, vmulq_f32(nuy, sc), nuy);
                nvx = vbslq_f32(over, vmulq_f32(nvx, v_half), nvx);
                nvy = vbslq_f32(over, vmulq_f32(nvy, v_half), nvy);
                u2 = vfmaq_f32(vmulq_f32(nux, nux), nuy, nuy);
            }

            float32x4_t v2 = vfmaq_f32(vmulq_f32(nvx, nvx), nvy, nvy);
            v_max_u2 = vmaxq_f32(v_max_u2, u2);
            v_max_v2 = vmaxq_f32(v_max_v2, v2);
            v_energy = vaddq_f32(v_energy, vaddq_f32(u2, v2));

            vst1q_f32(vxr + gx, nvx);
            vst1q_f32(vyr + gx, nvy);
            vst1q_f32(ux_out + gx, nux);
            vst1q_f32(uy_out + gx, nuy);
        }

        for (; gx < gw - 1; gx++) {
            float cx = ux_cur[gx], cy = uy_cur[gx];
            float lx = (ux_up[gx] + ux_dn[gx] + ux_cur[gx - 1] + ux_cur[gx + 1]) - 4.0f * cx;
            float ly = (uy_up[gx] + uy_dn[gx] + uy_cur[gx - 1] + uy_cur[gx + 1]) - 4.0f * cy;
            float nvx = clampf((vxr[gx] + k_couple * lx - k_spring * cx) * damp, -v_max, v_max);
            float nvy = clampf((vyr[gx] + k_couple * ly - k_spring * cy) * damp, -v_max, v_max);
            float nux = cx + nvx;
            float nuy = cy + nvy;
            float u2 = nux * nux + nuy * nuy;
            if (u2 > u_max2) {
                float sc = u_max / sqrtf(u2);
                nux *= sc;
                nuy *= sc;
                nvx *= 0.5f;
                nvy *= 0.5f;
                u2 = nux * nux + nuy * nuy;
            }
            float v2 = nvx * nvx + nvy * nvy;
            v_max_u2 = vmaxq_f32(v_max_u2, vdupq_n_f32(u2));
            v_max_v2 = vmaxq_f32(v_max_v2, vdupq_n_f32(v2));
            v_energy = vaddq_f32(v_energy, vdupq_n_f32(0.25f * (u2 + v2)));
            vxr[gx] = nvx;
            vyr[gx] = nvy;
            ux_out[gx] = nux;
            uy_out[gx] = nuy;
        }

        ux_out[gw - 1] = 0.0f;
        uy_out[gw - 1] = 0.0f;
        vxr[gw - 1] = 0.0f;
        vyr[gw - 1] = 0.0f;
    }

    float *tx = k->ux; k->ux = k->ux_next; k->ux_next = tx;
    float *ty = k->uy; k->uy = k->uy_next; k->uy_next = ty;

    float max_u = sqrtf(vmaxvq_f32(v_max_u2));
    float max_v = sqrtf(vmaxvq_f32(v_max_v2));
    k->max_disp = isfinite(max_u) ? max_u : 0.0f;
    k->energy = vaddvq_f32(v_energy);


    if (!k->clay_mode && max_u < 1.5e-3f && max_v < 1.5e-3f) {
        memset(k->ux, 0, (size_t)(gh + 2) * (size_t)gstride * sizeof(float));
        memset(k->uy, 0, (size_t)(gh + 2) * (size_t)gstride * sizeof(float));
        memset(k->vx, 0, (size_t)gh * (size_t)vstride * sizeof(float));
        memset(k->vy, 0, (size_t)gh * (size_t)vstride * sizeof(float));
        k->is_flat = true;
        k->max_disp = 0.0f;
        k->energy = 0.0f;
    }
}


static void knead_fill_procedural(knead_t *k, float t) {
    const int w = k->w;
    const int h = k->h;
    float *sin_x = k->sin_x;
    float *cos_x = k->cos_x;
    float *sin_y = k->sin_y;
    float *cos_y = k->cos_y;
    float *sin_d = k->sin_d;

    const float inv_wx = 1.0f / fmaxf((float)w * 0.12f, 8.0f);
    const float inv_wy = 1.0f / fmaxf((float)h * 0.14f, 8.0f);
    const float inv_wd = 1.0f / fmaxf((float)(w + h) * 0.085f, 10.0f);
    const int cell = (w >= 180) ? 16 : 12;

    for (int x = 0; x < w; x++) {
        float ax = (float)x * inv_wx + t * 0.55f;
        sin_x[x] = sinf(ax);
        cos_x[x] = cosf(ax * 0.65f - t * 0.35f);
    }
    for (int y = 0; y < h; y++) {
        float ay = (float)y * inv_wy - t * 0.42f;
        sin_y[y] = sinf(ay);
        cos_y[y] = cosf(ay * 0.72f + t * 0.31f);
    }
    int dlen = w + h;
    for (int d = 0; d < dlen; d++) {
        sin_d[d] = sinf((float)d * inv_wd + t * 0.38f);
    }

    const float32x4_t cg_cos = vdupq_n_f32(cosf(2.05f));
    const float32x4_t cg_sin = vdupq_n_f32(sinf(2.05f));
    const float32x4_t cb_cos = vdupq_n_f32(cosf(4.15f));
    const float32x4_t cb_sin = vdupq_n_f32(sinf(4.15f));

    const float32x4_t v_088  = vdupq_n_f32(0.88f);
    const float32x4_t v_055  = vdupq_n_f32(0.55f);
    const float32x4_t v_base = vdupq_n_f32(92.0f);
    const float32x4_t v_amp  = vdupq_n_f32(82.0f);
    const float32x4_t v_zero = vdupq_n_f32(0.0f);
    const float32x4_t v_255  = vdupq_n_f32(255.0f);

    for (int y = 0; y < h; y++) {
        const float32x4_t v_sy = vdupq_n_f32(sin_y[y]);
        const float32x4_t v_cy = vdupq_n_f32(cos_y[y]);
        const float *sd_row = sin_d + y;
        const int ym = y % cell;
        const bool y_line = (ym == 0);
        const int y_band = (y / cell) & 1;
        float *dst = k->base_rgba + (size_t)y * (size_t)w * 4u;

        int x = 0;
        for (; x + 4 <= w; x += 4) {
            float32x4_t sx = vld1q_f32(sin_x + x);
            float32x4_t cx = vld1q_f32(cos_x + x);
            float32x4_t sd = vld1q_f32(sd_row + x);
            float32x4_t phase = vmulq_f32(
                vaddq_f32(vaddq_f32(sx, v_sy), vfmaq_f32(sd, vmulq_f32(cx, v_cy), v_055)),
                v_088);

            float32x4_t sp, cp;
            neon_sincos_f32(phase, &sp, &cp);

            float32x4_t cr = cp;
            float32x4_t cg = vfmsq_f32(vmulq_f32(cp, cg_cos), sp, cg_sin);
            float32x4_t cb = vfmsq_f32(vmulq_f32(cp, cb_cos), sp, cb_sin);


            float mul_a[4], add_a[4];
            for (int lane = 0; lane < 4; lane++) {
                int xx = x + lane;
                int xm = xx % cell;
                bool x_line = (xm == 0);
                bool checker = (((xx / cell) ^ y_band) & 1) != 0;
                if (x_line && y_line) {
                    mul_a[lane] = 1.45f;
                    add_a[lane] = 88.0f;
                } else if (x_line || y_line) {
                    mul_a[lane] = 1.28f;
                    add_a[lane] = 36.0f;
                } else if ((xm == 1 || xm == cell - 1) && (ym == 1 || ym == cell - 1)) {
                    mul_a[lane] = 1.12f;
                    add_a[lane] = 14.0f;
                } else {
                    mul_a[lane] = checker ? 0.96f : 0.72f;
                    add_a[lane] = 0.0f;
                }
            }
            float32x4_t vmul = vld1q_f32(mul_a);
            float32x4_t vadd = vld1q_f32(add_a);

            float32x4x4_t rgba;
            rgba.val[0] = vminq_f32(vfmaq_f32(vadd, vfmaq_f32(v_base, v_amp, cr), vmul), v_255);
            rgba.val[1] = vminq_f32(vfmaq_f32(vadd, vfmaq_f32(v_base, v_amp, cg), vmul), v_255);
            rgba.val[2] = vminq_f32(vfmaq_f32(vadd, vfmaq_f32(v_base, v_amp, cb), vmul), v_255);
            rgba.val[3] = v_zero;
            vst4q_f32(dst + (size_t)x * 4u, rgba);
        }
        for (; x < w; x++) {
            float p = (sin_x[x] + sin_y[y] + sd_row[x] + 0.55f * cos_x[x] * cos_y[y]) * 0.88f;
            int xm = x % cell;
            bool x_line = (xm == 0);
            bool checker = (((x / cell) ^ y_band) & 1) != 0;
            float mul = (x_line && y_line) ? 1.45f : ((x_line || y_line) ? 1.28f : (checker ? 0.96f : 0.72f));
            float add = (x_line && y_line) ? 88.0f : ((x_line || y_line) ? 36.0f : 0.0f);
            float *d = dst + (size_t)x * 4u;
            d[0] = fminf((92.0f + 82.0f * cosf(p)) * mul + add, 255.0f);
            d[1] = fminf((92.0f + 82.0f * cosf(p + 2.05f)) * mul + add, 255.0f);
            d[2] = fminf((92.0f + 82.0f * cosf(p + 4.15f)) * mul + add, 255.0f);
            d[3] = 0.0f;
        }
    }
}


static void knead_load_movie_rgb(knead_t *k, const uint8_t *rgb) {
    const size_t n = (size_t)k->w * (size_t)k->h;
    float *dst = k->base_rgba;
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
    float sheen,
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
    res = vaddq_f32(res, vdupq_n_f32(sheen));

    out_rgb[0] = vgetq_lane_f32(res, 0);
    out_rgb[1] = vgetq_lane_f32(res, 1);
    out_rgb[2] = vgetq_lane_f32(res, 2);
}

static void knead_copy_identity_neon(const knead_t *k, float *dst_px) {
    const size_t n = (size_t)k->w * (size_t)k->h;
    const float *src = k->base_rgba;
    size_t i = 0;
    for (; i + 4 <= n; i += 4) {
        float32x4x4_t q = vld4q_f32(src + i * 4u);
        float32x4x3_t o;
        o.val[0] = q.val[0];
        o.val[1] = q.val[1];
        o.val[2] = q.val[2];
        vst3q_f32(dst_px + i * 3u, o);
    }
    for (; i < n; i++) {
        dst_px[i * 3u + 0] = src[i * 4u + 0];
        dst_px[i * 3u + 1] = src[i * 4u + 1];
        dst_px[i * 3u + 2] = src[i * 4u + 2];
    }
}

static void knead_warp_and_shade(knead_t *k, float *dst_px) {
    if (k->is_flat) {
        knead_copy_identity_neon(k, dst_px);
        return;
    }

    const int w = k->w;
    const int h = k->h;
    const int step = k->step;
    const int gstride = k->gstride;
    const float *base = k->base_rgba;
    float *row_ux = k->row_ux;
    float *row_uy = k->row_uy;
    float *row_sh = k->row_sh;

    const float max_x = (w > 1) ? ((float)w - 1.001f) : 0.0f;
    const float max_y = (h > 1) ? ((float)h - 1.001f) : 0.0f;

    const float32x4_t v_zero = vdupq_n_f32(0.0f);
    const float32x4_t v_half = vdupq_n_f32(0.5f);
    const float32x4_t v_maxx = vdupq_n_f32(max_x);
    const float32x4_t v_maxy = vdupq_n_f32(max_y);
    const float32x4_t v_sh_k = vdupq_n_f32(7.5f / (float)step);
    const float32x4_t v_smin = vdupq_n_f32(-22.0f);
    const float32x4_t v_smax = vdupq_n_f32(42.0f);
    const int32x4_t v_limx   = vdupq_n_s32((w >= 2) ? (w - 2) : 0);
    const int32x4_t v_limy   = vdupq_n_s32((h >= 2) ? (h - 2) : 0);
    static const float ramp4[4] = { 0.0f, 1.0f, 2.0f, 3.0f };
    const float32x4_t v_ramp = vld1q_f32(ramp4);

    for (int y = 0; y < h; y++) {
        const int gy = (step == 2) ? (y >> 1) : y;
        const bool odd_y = (step == 2) && ((y & 1) != 0);

        const float *ux0 = grid_row_c(k->ux, gstride, gy);
        const float *uy0 = grid_row_c(k->uy, gstride, gy);
        const float *ux1 = grid_row_c(k->ux, gstride, gy + 1);
        const float *uy1 = grid_row_c(k->uy, gstride, gy + 1);

        if (step == 2) {
            int gx = 0;
            int x = 0;
            for (; x + 8 <= w; x += 8, gx += 4) {
                float32x4_t x0_a = vld1q_f32(ux0 + gx);
                float32x4_t x0_b = vld1q_f32(ux0 + gx + 1);
                float32x4_t y0_a = vld1q_f32(uy0 + gx);
                float32x4_t y0_b = vld1q_f32(uy0 + gx + 1);
                float32x4_t x1_a = vld1q_f32(ux1 + gx);
                float32x4_t x1_b = vld1q_f32(ux1 + gx + 1);
                float32x4_t y1_a = vld1q_f32(uy1 + gx);
                float32x4_t y1_b = vld1q_f32(uy1 + gx + 1);

                float32x4_t ex = odd_y ? vmulq_f32(vaddq_f32(x0_a, x1_a), v_half) : x0_a;
                float32x4_t ey = odd_y ? vmulq_f32(vaddq_f32(y0_a, y1_a), v_half) : y0_a;
                float32x4_t ox_r = odd_y ? vmulq_f32(vaddq_f32(x0_b, x1_b), v_half) : x0_b;
                float32x4_t oy_r = odd_y ? vmulq_f32(vaddq_f32(y0_b, y1_b), v_half) : y0_b;

                float32x4_t ox = vmulq_f32(vaddq_f32(ex, ox_r), v_half);
                float32x4_t oy = vmulq_f32(vaddq_f32(ey, oy_r), v_half);


                float32x4_t div = vaddq_f32(vsubq_f32(x0_b, x0_a), vsubq_f32(y1_a, y0_a));
                float32x4_t sh = vminq_f32(vmaxq_f32(vmulq_f32(div, v_sh_k), v_smin), v_smax);

                vst1q_f32(row_ux + x,     vzip1q_f32(ex, ox));
                vst1q_f32(row_ux + x + 4, vzip2q_f32(ex, ox));
                vst1q_f32(row_uy + x,     vzip1q_f32(ey, oy));
                vst1q_f32(row_uy + x + 4, vzip2q_f32(ey, oy));
                vst1q_f32(row_sh + x,     vzip1q_f32(sh, sh));
                vst1q_f32(row_sh + x + 4, vzip2q_f32(sh, sh));
            }
            for (; x < w; x++) {
                int gxi = x >> 1;
                float ex = odd_y ? 0.5f * (ux0[gxi] + ux1[gxi]) : ux0[gxi];
                float ey = odd_y ? 0.5f * (uy0[gxi] + uy1[gxi]) : uy0[gxi];
                if (x & 1) {
                    float ex1 = odd_y ? 0.5f * (ux0[gxi + 1] + ux1[gxi + 1]) : ux0[gxi + 1];
                    float ey1 = odd_y ? 0.5f * (uy0[gxi + 1] + uy1[gxi + 1]) : uy0[gxi + 1];
                    row_ux[x] = 0.5f * (ex + ex1);
                    row_uy[x] = 0.5f * (ey + ey1);
                } else {
                    row_ux[x] = ex;
                    row_uy[x] = ey;
                }
                float div = (ux0[gxi + 1] - ux0[gxi]) + (uy1[gxi] - uy0[gxi]);
                row_sh[x] = clampf(div * (7.5f * 0.5f), -22.0f, 42.0f);
            }
        } else {
            int x = 0;
            for (; x + 4 <= w; x += 4) {
                float32x4_t x0 = vld1q_f32(ux0 + x);
                float32x4_t x1 = vld1q_f32(ux0 + x + 1);
                float32x4_t y0 = vld1q_f32(uy0 + x);
                float32x4_t y1 = vld1q_f32(uy1 + x);
                float32x4_t div = vaddq_f32(vsubq_f32(x1, x0), vsubq_f32(y1, y0));
                float32x4_t sh = vminq_f32(vmaxq_f32(vmulq_f32(div, v_sh_k), v_smin), v_smax);
                vst1q_f32(row_ux + x, x0);
                vst1q_f32(row_uy + x, y0);
                vst1q_f32(row_sh + x, sh);
            }
            for (; x < w; x++) {
                row_ux[x] = ux0[x];
                row_uy[x] = uy0[x];
                float div = (ux0[x + 1] - ux0[x]) + (uy1[x] - uy0[x]);
                row_sh[x] = clampf(div * 7.5f, -22.0f, 42.0f);
            }
        }

        const float32x4_t v_y = vdupq_n_f32((float)y);
        float *out_row = dst_px + (size_t)y * (size_t)w * 3u;
        int x = 0;
        for (; x + 4 <= w; x += 4) {
            float32x4_t vx = vaddq_f32(vdupq_n_f32((float)x), v_ramp);
            float32x4_t sx = vminq_f32(vmaxq_f32(vsubq_f32(vx, vld1q_f32(row_ux + x)), v_zero), v_maxx);
            float32x4_t sy = vminq_f32(vmaxq_f32(vsubq_f32(v_y, vld1q_f32(row_uy + x)), v_zero), v_maxy);
            float32x4_t sh = vld1q_f32(row_sh + x);

            int32x4_t ix = vminq_s32(vcvtq_s32_f32(sx), v_limx);
            int32x4_t iy = vminq_s32(vcvtq_s32_f32(sy), v_limy);
            float32x4_t fx = vsubq_f32(sx, vcvtq_f32_s32(ix));
            float32x4_t fy = vsubq_f32(sy, vcvtq_f32_s32(iy));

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
        for (; x < w; x++) {
            float sx = clampf((float)x - row_ux[x], 0.0f, max_x);
            float sy = clampf((float)y - row_uy[x], 0.0f, max_y);
            int ix = (int)sx;
            int iy = (int)sy;
            if (ix > w - 2) ix = w - 2;
            if (iy > h - 2) iy = h - 2;
            sample_bilinear_fast(base, w, ix, iy, sx - (float)ix, sy - (float)iy, row_sh[x], out_row + (size_t)x * 3u);
        }
    }
}

static void knead_draw(ld_screen_t *s, double t, void *userdata) {
    knead_t *k = (knead_t *)userdata;
    if (!s || !s->px || s->width < 2 || s->height < 2) return;
    if (s->resized || k->w != s->width || k->h != s->height) {
        knead_resize(k, s->width, s->height);
    }

    knead_handle_input(k, s, t);

    k->owed += fmin(s->dt, 0.08) * KNEAD_STEP_HZ;
    while (k->owed >= 1.0) {
        k->owed -= 1.0;
        knead_step(k);
    }


    const float thud_thresh = clampf((float)(k->w < k->h ? k->w : k->h) * 0.14f, 6.0f, 26.0f);
    if (k->max_disp >= thud_thresh && k->peak_strain_prev < thud_thresh && (t - k->last_thud_haptic) >= 0.25) {
        knead_haptic(k, s, 26, 200, 2);
        k->last_thud_haptic = t;
    }
    k->peak_strain_prev = k->max_disp;

    if (k->movie) {
        const uint8_t *frame = ld_movie_read(k->movie, s->width, s->height, t);
        if (frame) {
            knead_load_movie_rgb(k, frame);
        } else {
            knead_fill_procedural(k, (float)t);
        }
    } else {
        knead_fill_procedural(k, (float)t);
    }

    knead_warp_and_shade(k, s->px);


    if (k->clay_mode && s->width >= 32 && s->height >= 24) {
        float pulse = 0.72f + 0.28f * sinf((float)t * 4.5f);
        for (int dy = 2; dy <= 3; dy++) {
            for (int dx = 2; dx <= 3; dx++) {
                float *p = s->px + ((size_t)dy * (size_t)s->width + (size_t)(s->width - 1 - dx)) * 3u;
                p[0] = 255.0f * pulse;
                p[1] = 175.0f * pulse;
                p[2] = 45.0f * pulse;
            }
        }
    }
}


static int cmp_double(const void *a, const void *b) {
    double da = *(const double *)a;
    double db = *(const double *)b;
    return (da > db) - (da < db);
}

static int run_self_test(void) {
    knead_t k;
    knead_init(&k, NULL);

    ld_screen_t s;
    memset(&s, 0, sizeof(s));
    s.width = 80;
    s.height = 48;
    s.px = alloc_aligned64((size_t)258 * (size_t)144 * 3u * sizeof(float));
    s.resized = true;
    s.dt = 1.0 / 30.0;
    uint8_t *u8 = alloc_aligned64((size_t)258 * (size_t)144 * 3u);


    knead_draw(&s, 0.0, &k);
    s.resized = false;
    if (!k.is_flat || k.max_disp != 0.0f) {
        fprintf(stderr, "FAIL knead initial state not flat\n");
        goto fail;
    }
    for (int i = 0; i < s.width * s.height; i++) {
        for (int c = 0; c < 3; c++) {
            if (s.px[i * 3 + c] != k.base_rgba[i * 4 + c]) {
                fprintf(stderr, "FAIL knead identity mismatch at pixel %d ch %d\n", i, c);
                goto fail;
            }
        }
    }


    s.finger_count = 1;
    s.fingers[0] = (ld_finger_t){ .id = 1, .x = 40.0f, .y = 24.0f, .down = true, .up = false };
    knead_draw(&s, 1.0 / 30.0, &k);
    float disp_after_poke = k.max_disp;
    uint64_t haptics_after_poke = k.haptic_count;
    if (!(disp_after_poke > 0.3f && haptics_after_poke >= 1)) {
        fprintf(stderr, "FAIL knead poke: disp=%.4f haptics=%llu\n",
                disp_after_poke, (unsigned long long)haptics_after_poke);
        goto fail;
    }

    s.finger_count = 0;
    for (int i = 2; i <= 260; i++) {
        knead_draw(&s, (double)i / 30.0, &k);
    }
    if (!(k.is_flat && k.max_disp < 0.01f)) {
        fprintf(stderr, "FAIL knead poke rebound did not decay: disp=%.6f flat=%d\n",
                k.max_disp, (int)k.is_flat);
        goto fail;
    }


    s.key_count = 1;
    snprintf(s.keys[0], LD_KEY_LEN, " ");
    knead_draw(&s, 9.0, &k);
    s.key_count = 0;
    if (!k.clay_mode) {
        fprintf(stderr, "FAIL knead space did not enter clay mode\n");
        goto fail;
    }
    s.finger_count = 1;
    s.fingers[0] = (ld_finger_t){ .id = 2, .x = 30.0f, .y = 24.0f, .down = true, .up = false };
    knead_draw(&s, 9.033, &k);
    s.fingers[0] = (ld_finger_t){ .id = 2, .x = 46.0f, .y = 28.0f, .down = false, .up = false };
    knead_draw(&s, 9.066, &k);
    s.finger_count = 0;
    for (int i = 0; i < 60; i++) {
        knead_draw(&s, 9.1 + (double)i / 30.0, &k);
    }
    float clay_hold = k.max_disp;
    if (!(clay_hold > 1.0f)) {
        fprintf(stderr, "FAIL knead clay mode did not hold displacement: %.4f\n", clay_hold);
        goto fail;
    }
    s.key_count = 1;
    snprintf(s.keys[0], LD_KEY_LEN, "r");
    knead_draw(&s, 11.2, &k);
    s.key_count = 0;
    for (int i = 0; i < 240; i++) {
        knead_draw(&s, 11.233 + (double)i / 30.0, &k);
    }
    if (!(k.is_flat && k.max_disp < 0.01f)) {
        fprintf(stderr, "FAIL knead 'r' snap reset failed: disp=%.6f\n", k.max_disp);
        goto fail;
    }


    s.width = 258;
    s.height = 144;
    s.resized = true;
    knead_draw(&s, 20.0, &k);
    s.resized = false;

    for (int i = 0; i < 90; i++) {
        double tt = 20.0 + (double)(i + 1) / 30.0;
        float ang = (float)i * 0.14f;
        float rad = 22.0f + 16.0f * sinf((float)i * 0.25f);
        s.finger_count = 2;
        s.fingers[0] = (ld_finger_t){
            .id = 10, .x = 129.0f + rad * cosf(ang), .y = 72.0f + rad * sinf(ang),
            .down = (i == 0), .up = false
        };
        s.fingers[1] = (ld_finger_t){
            .id = 11, .x = 129.0f - rad * cosf(ang), .y = 72.0f - rad * sinf(ang),
            .down = (i == 0), .up = false
        };
        knead_draw(&s, tt, &k);
        ld_dither_f32_to_u8_neon(s.px, u8, s.width, s.height, 1.0f);
    }
    float energy_peak = k.energy;
    if (!isfinite(energy_peak) || energy_peak <= 0.0f) {
        fprintf(stderr, "FAIL knead multi-finger pinch energy invalid: %f\n", energy_peak);
        goto fail;
    }

    s.finger_count = 0;
    for (int i = 0; i < 60; i++) {
        knead_draw(&s, 23.0 + (double)(i + 1) / 30.0, &k);
    }
    if (!isfinite(k.energy) || k.energy >= energy_peak) {
        fprintf(stderr, "FAIL knead energy did not decay: before=%f after=%f\n", energy_peak, k.energy);
        goto fail;
    }
    for (int i = 0; i < s.width * s.height * 3; i++) {
        if (!isfinite(s.px[i])) {
            fprintf(stderr, "FAIL knead non-finite pixel at %d\n", i);
            goto fail;
        }
    }

    free(u8);
    free(s.px);
    knead_destroy(&k);
    printf("PASS dots-knead self-test (poke=%.2f clay=%.2f peak_E=%.1f->%.1f)\n",
           disp_after_poke, clay_hold, energy_peak, k.energy);
    return 0;

fail:
    free(u8);
    free(s.px);
    knead_destroy(&k);
    return 1;
}

static int run_bench(int frames, int width, int height, double fps) {
    knead_t k;
    knead_init(&k, NULL);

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


    knead_draw(&s, 0.0, &k);
    s.resized = false;
    s.finger_count = 2;
    s.fingers[0] = (ld_finger_t){ .id = 1, .x = width * 0.38f, .y = height * 0.5f, .down = true, .up = false };
    s.fingers[1] = (ld_finger_t){ .id = 2, .x = width * 0.62f, .y = height * 0.5f, .down = true, .up = false };
    knead_draw(&s, 1.0 / fps, &k);

    uint64_t checksum = 0;
    for (int i = 0; i < frames; i++) {
        float ang = (float)i * 0.08f;
        float rad = (float)(width < height ? width : height) * (0.20f + 0.05f * sinf(ang * 2.0f));
        s.finger_count = 2;
        s.fingers[0] = (ld_finger_t){
            .id = 1, .x = width * 0.5f + rad * cosf(ang), .y = height * 0.5f + rad * sinf(ang),
            .down = false, .up = false
        };
        s.fingers[1] = (ld_finger_t){
            .id = 2, .x = width * 0.5f - rad * cosf(ang), .y = height * 0.5f - rad * sinf(ang),
            .down = false, .up = false
        };
        double t0 = ld_monotonic_sec();
        knead_draw(&s, (double)(i + 2) / fps, &k);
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

    printf("{\"toy\":\"dots-knead\",\"width\":%d,\"height\":%d,\"frames\":%d,"
           "\"draw_median_ms\":%.4f,\"total_median_ms\":%.4f,\"total_p95_ms\":%.4f,"
           "\"fps_cap\":%.1f,\"checksum\":%llu}\n",
           width, height, frames, draw_med, med, p95,
           med > 0.0 ? (1000.0 / med) : 0.0, (unsigned long long)checksum);

    free(times);
    free(draw_times);
    free(u8);
    free(s.px);
    knead_destroy(&k);
    return 0;
}

static void print_usage(FILE *out) {
    fprintf(out,
        "Usage: dots-knead [OPTIONS] [media]\n"
        "Poke, drag, pinch, stretch, and swirl a video, picture, or neon jelly grid.\n"
        "Press Space to toggle Freeze Clay / Elastic Rebound, 'r' to snap reset.\n\n"
        "Options:\n"
        "  -L, --landscape        Request landscape orientation\n"
        "  --hdr [PEAK]           HDR peak luminance multiplier (1.2..8.0, default 4)\n"
        "  --round                Draw circular dots (default)\n"
        "  --square               Draw rounded squares instead of circles\n"
        "  --halftone             Shrink darker dots like printed halftone\n"
        "  --fps FPS              Target frame rate (default 30)\n"
        "  --bench N              Run N headless benchmark frames and print JSON\n"
        "  --bench-size WxH       Dot dimensions for --bench (default 258x144)\n"
        "  --self-test            Run built-in elastic physics verification\n"
        "  -h, --help             Show this help\n");
}

int main(int argc, char **argv) {
    const char *media = NULL;
    bool landscape = false;
    float hdr = 0.0f;
    bool round_dots = true;
    bool halftone = false;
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
                fprintf(stderr, "dots-knead: %s\n", err);
                return 2;
            }
        } else if (strcmp(arg, "--fps") == 0 || strncmp(arg, "--fps=", 6) == 0) {
            const char *val = (arg[5] == '=') ? (arg + 6) : ((i + 1 < argc) ? argv[++i] : NULL);
            if (!val || !*val) {
                fprintf(stderr, "dots-knead: --fps requires a number\n");
                return 2;
            }
            char *end = NULL;
            fps = strtod(val, &end);
            if (!end || *end != '\0' || !isfinite(fps) || fps <= 0.0) {
                fprintf(stderr, "dots-knead: invalid --fps '%s'\n", val);
                return 2;
            }
        } else if (strcmp(arg, "--bench") == 0) {
            if (i + 1 >= argc) {
                fprintf(stderr, "dots-knead: --bench requires frame count\n");
                return 2;
            }
            bench_frames = atoi(argv[++i]);
            if (bench_frames < 1) {
                fprintf(stderr, "dots-knead: --bench must be >= 1\n");
                return 2;
            }
        } else if (strcmp(arg, "--bench-size") == 0) {
            if (i + 1 >= argc || sscanf(argv[++i], "%dx%d", &bench_w, &bench_h) != 2 || bench_w < 2 || bench_h < 2) {
                fprintf(stderr, "dots-knead: --bench-size expects WxH (e.g. 258x144)\n");
                return 2;
            }
        } else if (strcmp(arg, "--self-test") == 0) {
            self_test = true;
        } else if (arg[0] == '-' && arg[1] != '\0') {
            fprintf(stderr, "dots-knead: unrecognized option '%s'\n", arg);
            return 2;
        } else if (!media) {
            media = arg;
        } else {
            fprintf(stderr, "dots-knead: unexpected argument '%s'\n", arg);
            return 2;
        }
    }

    if (self_test) return run_self_test();
    if (bench_frames > 0) return run_bench(bench_frames, bench_w, bench_h, fps);

    ld_movie_t *movie = NULL;
    if (media) {
        char err[256] = "";
        movie = ld_movie_open_err(media, 30.0, err, sizeof(err));
        if (!movie) {
            fprintf(stderr, "dots-knead: %s\n", err[0] ? err : "failed to open media");
            return 1;
        }
    }

    knead_t knead;
    knead_init(&knead, movie);

    ld_run_opts_t opts = ld_run_opts_default();
    opts.fps = fps;
    opts.landscape = landscape;
    opts.gamma = movie ? 0.0f : 1.0f;
    opts.hdr = hdr;
    opts.round_dots = round_dots;
    opts.halftone = halftone;

    int rc = ld_run(knead_draw, &knead, &opts);

    knead_destroy(&knead);
    if (movie) ld_movie_close(movie);
    return (rc == 0) ? 0 : 1;
}
