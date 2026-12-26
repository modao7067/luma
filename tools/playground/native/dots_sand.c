#include "lumadots.h"

#include <math.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#define STEP_SEC      (1.0f / 90.0f)
#define SAND_SHARE    0.27f
#define SAND_LIMIT    0.42f
#define EMPTY         (-1)

enum { HELD, AIR, EMBER, REST, GONE, RETURN };

typedef struct {
    int id;
    float start_x, start_y;
    float x, y;
    bool dragged;
    bool seen;
} sand_finger_t;

typedef struct {
    ld_movie_t *movie;
    uint32_t rng;
    int w, h;
    size_t n;
    bool stars;
    float unit;

    float *x, *y, *vx, *vy;
    float *cr, *cg, *cb;
    float *heat;
    float *life, *span;
    float *fromx, *fromy;
    uint8_t *mode;
    uint8_t *shape;
    int32_t *cell;
    int32_t *grains;
    float *live;

    bool wave;
    float wx, wy, wr;
    float mean_light;
    size_t sand;
    bool scattered;
    float carry;
    float clock;

    sand_finger_t tracked[LD_MAX_FINGERS];
    size_t tracked_count;
    double last_grain_haptic;
    uint64_t haptic_count;
    uint64_t scooped_total;
} sand_t;

static float rnd(sand_t *a) {
    uint32_t v = a->rng;
    v ^= v << 13;
    v ^= v >> 17;
    v ^= v << 5;
    a->rng = v;
    return (float)(v >> 8) * (1.0f / 16777216.0f);
}

static float rnd_range(sand_t *a, float lo, float hi) {
    return lo + (hi - lo) * rnd(a);
}

static void sand_init(sand_t *a, ld_movie_t *movie, uint32_t seed) {
    memset(a, 0, sizeof(*a));
    a->movie = movie;
    a->last_grain_haptic = -1.0;
    a->rng = seed * 2654435761u ^ 0x9E3779B9u;
    if (a->rng == 0) a->rng = 1;
}

static void sand_free(sand_t *a) {
    float **floats[] = { &a->x, &a->y, &a->vx, &a->vy, &a->cr, &a->cg, &a->cb,
                         &a->heat, &a->life, &a->span, &a->fromx, &a->fromy, &a->live };
    for (size_t i = 0; i < sizeof(floats) / sizeof(floats[0]); i++) {
        free(*floats[i]);
        *floats[i] = NULL;
    }
    free(a->mode);
    free(a->shape);
    free(a->cell);
    free(a->grains);
    a->mode = a->shape = NULL;
    a->cell = a->grains = NULL;
}

static void *need(void *p) {
    if (!p) {
        fputs("dots-sand: out of memory\n", stderr);
        abort();
    }
    return p;
}

static void sand_resize(sand_t *a, int w, int h) {
    sand_free(a);
    a->w = w;
    a->h = h;
    a->n = (size_t)w * (size_t)h;
    a->unit = (float)h / 144.0f;
    float **floats[] = { &a->x, &a->y, &a->vx, &a->vy, &a->cr, &a->cg, &a->cb,
                         &a->heat, &a->life, &a->span, &a->fromx, &a->fromy };
    for (size_t i = 0; i < sizeof(floats) / sizeof(floats[0]); i++) {
        *floats[i] = need(calloc(a->n, sizeof(float)));
    }
    a->live = need(calloc(a->n * 3u, sizeof(float)));
    a->mode = need(calloc(a->n, 1));
    a->shape = need(calloc(a->n, 1));
    a->cell = need(malloc(a->n * sizeof(int32_t)));
    a->grains = need(malloc(a->n * sizeof(int32_t)));
    for (size_t i = 0; i < a->n; i++) {
        a->x[i] = (float)(i % (size_t)w) + 0.5f;
        a->y[i] = (float)(i / (size_t)w) + 0.5f;
        a->cell[i] = EMPTY;
    }
    a->wave = false;
    a->scattered = false;
    a->sand = 0;
    a->carry = 0.0f;
    a->tracked_count = 0;
}

static void read_picture(sand_t *a, double t) {
    if (a->movie) {
        const uint8_t *rgb = ld_movie_read(a->movie, a->w, a->h, t);
        if (rgb) {
            for (size_t i = 0; i < a->n * 3u; i++) a->live[i] = (float)rgb[i];
        }
        return;
    }
    const float s = 1.0f / (float)a->h;
    const float T = (float)t;
    for (int y = 0; y < a->h; y++) {
        for (int x = 0; x < a->w; x++) {
            float u = (float)(x - a->w / 2) * s, v = (float)(y - a->h / 2) * s;
            float d = sqrtf(u * u + v * v);
            float p = 4.0f * sinf(u * 3.1f + T * 0.7f) + 3.0f * cosf(v * 4.3f - T * 0.5f) + d * 9.0f - T * 1.6f;
            float glow = 0.35f + 0.65f * (0.5f + 0.5f * sinf(d * 26.0f - T * 3.0f));
            float *c = a->live + ((size_t)y * (size_t)a->w + (size_t)x) * 3u;
            c[0] = 255.0f * glow * (0.5f + 0.5f * cosf(p * 0.6f));
            c[1] = 255.0f * glow * (0.5f + 0.5f * cosf(p * 0.6f + 2.1f)) * 0.8f;
            c[2] = 255.0f * glow * (0.5f + 0.5f * cosf(p * 0.6f + 4.2f));
        }
    }
}

static float light_of(const float *c) {
    return (0.2126f * c[0] + 0.7152f * c[1] + 0.0722f * c[2]) * (1.0f / 255.0f);
}

static void burst(sand_t *a, float x, float y) {
    double sum = 0.0;
    for (size_t i = 0; i < a->n; i++) sum += light_of(a->live + i * 3u);
    a->mean_light = fmaxf((float)(sum / (double)a->n), 0.02f);
    a->wx = x;
    a->wy = y;
    a->wr = 0.0f;
    a->wave = true;
    a->scattered = true;
    a->sand = 0;
}

static void break_loose(sand_t *a, size_t i, float dx, float dy, float dist) {
    const float *c = a->live + i * 3u;
    if (a->mode[i] == HELD) {
        a->cr[i] = c[0];
        a->cg[i] = c[1];
        a->cb[i] = c[2];
    }
    float near = 1.0f / (1.0f + dist / (30.0f * a->unit));
    float inv = dist > 0.01f ? 1.0f / dist : 0.0f;
    float speed = (55.0f + 230.0f * near) * a->unit * rnd_range(a, 0.35f, 1.15f);
    float turn = rnd_range(a, -0.45f, 0.45f);
    float ux = dx * inv, uy = dy * inv;
    a->vx[i] = (ux - uy * turn) * speed;
    a->vy[i] = (uy + ux * turn) * speed - rnd_range(a, 10.0f, 70.0f) * a->unit;
    a->heat[i] = 0.6f + 1.6f * near;
    float pick = rnd(a);
    a->shape[i] = a->stars ? (pick < 0.6f ? LD_SYMBOL_STAR : pick < 0.85f ? LD_SYMBOL_DIAMOND : LD_SYMBOL_PLUS)
                           : (pick < 0.7f ? LD_SYMBOL_HEART : pick < 0.87f ? LD_SYMBOL_PLUS : LD_SYMBOL_TRIANGLE);

    float chance = SAND_SHARE * light_of(c) / a->mean_light;
    chance = fminf(fmaxf(chance, 0.04f), 0.9f);
    if ((float)a->sand < SAND_LIMIT * (float)a->n && rnd(a) < chance) {
        a->mode[i] = AIR;
        a->sand++;
    } else {
        a->mode[i] = EMBER;
        a->life[i] = 0.0f;
        a->span[i] = rnd_range(a, 0.35f, 1.5f);
    }
}

static void advance_wave(sand_t *a, float dt) {
    if (!a->wave) return;
    a->wr += (90.0f + a->wr * 2.6f) * a->unit * dt;
    const float r2 = a->wr * a->wr;
    size_t waiting = 0;
    for (size_t i = 0; i < a->n; i++) {
        if (a->mode[i] != HELD && a->mode[i] != RETURN) continue;
        float dx = a->x[i] - a->wx, dy = a->y[i] - a->wy;
        float d2 = dx * dx + dy * dy;
        if (d2 <= r2) break_loose(a, i, dx, dy, sqrtf(d2));
        else waiting++;
    }
    if (waiting == 0) a->wave = false;
}

static void settle(sand_t *a, size_t i, int cx, int cy) {
    const int from = cy;
    for (int off = 0; off < a->w * 2; off++) {
        int column = cx + ((off & 1) ? -(off + 1) / 2 : off / 2);
        if (column < 0 || column >= a->w) continue;
        for (cy = from; cy >= 0; cy--) {
            if (a->cell[(size_t)cy * (size_t)a->w + (size_t)column] == EMPTY) break;
        }
        if (cy >= 0) {
            cx = column;
            break;
        }
    }
    a->cell[(size_t)cy * (size_t)a->w + (size_t)cx] = (int32_t)i;
    a->mode[i] = REST;
    a->x[i] = (float)cx + 0.5f;
    a->y[i] = (float)cy + 0.5f;
    a->vx[i] = a->vy[i] = 0.0f;
}

static void fly(sand_t *a, float dt) {
    const float gravity = 250.0f * a->unit;
    const float drag = expf(-0.3f * dt);
    const float cool = expf(-3.2f * dt);
    const float right = (float)a->w - 0.01f;
    for (size_t i = 0; i < a->n; i++) {
        uint8_t mode = a->mode[i];
        a->heat[i] *= cool;
        if (mode != AIR && mode != EMBER) continue;
        a->vy[i] += gravity * (mode == EMBER ? 0.35f : 1.0f) * dt;
        a->vx[i] *= drag;
        a->x[i] += a->vx[i] * dt;
        a->y[i] += a->vy[i] * dt;
        if (a->x[i] < 0.0f) {
            a->x[i] = -a->x[i];
            a->vx[i] = -a->vx[i];
        } else if (a->x[i] > right) {
            a->x[i] = 2.0f * right - a->x[i];
            a->vx[i] = -a->vx[i];
        }
        a->x[i] = fminf(fmaxf(a->x[i], 0.0f), right);
        if (mode == EMBER) {
            a->life[i] += dt;
            if (a->life[i] >= a->span[i] || a->y[i] >= (float)a->h) a->mode[i] = GONE;
            continue;
        }
        if (a->vy[i] <= 0.0f || a->y[i] < 0.0f) continue;
        int cx = (int)a->x[i], cy = (int)a->y[i];
        if (cy >= a->h) settle(a, i, cx, a->h - 1);
        else if (a->cell[(size_t)cy * (size_t)a->w + (size_t)cx] != EMPTY) settle(a, i, cx, cy);
    }
}

static void move_grain(sand_t *a, size_t from, size_t to) {
    int32_t id = a->cell[from];
    a->cell[to] = id;
    a->cell[from] = EMPTY;
    a->x[id] = (float)(to % (size_t)a->w) + 0.5f;
    a->y[id] = (float)(to / (size_t)a->w) + 0.5f;
}

static void slide(sand_t *a) {
    const int w = a->w;
    for (int y = a->h - 2; y >= 0; y--) {
        int32_t *row = a->cell + (size_t)y * (size_t)w;
        const int32_t *below = row + w;
        const bool flip = rnd(a) < 0.5f;
        for (int k = 0; k < w; k++) {
            int x = flip ? w - 1 - k : k;
            if (row[x] == EMPTY) continue;
            size_t at = (size_t)y * (size_t)w + (size_t)x;
            if (below[x] == EMPTY) {
                if (y + 2 < a->h && below[w + x] == EMPTY) {
                    int32_t id = row[x];
                    row[x] = EMPTY;
                    a->mode[id] = AIR;
                    a->vy[id] = 60.0f * a->unit;
                } else {
                    move_grain(a, at, at + (size_t)w);
                }
                continue;
            }
            bool left = x > 0 && row[x - 1] == EMPTY && below[x - 1] == EMPTY;
            bool right = x + 1 < w && row[x + 1] == EMPTY && below[x + 1] == EMPTY;
            if (!left && !right) continue;
            if (rnd(a) > 0.7f) continue;
            if (left && right) left = rnd(a) < 0.5f;
            move_grain(a, at, left ? at + (size_t)w - 1u : at + (size_t)w + 1u);
        }
    }
}

static void kick(sand_t *a, int strength) {
    const float power = fminf((float)abs(strength), 4.0f) * 0.3f + 0.7f;
    const int depth = 3 + 3 * abs(strength);
    for (int x = 0; x < a->w; x++) {
        int taken = 0;
        for (int y = 0; y < a->h && taken < depth; y++) {
            size_t at = (size_t)y * (size_t)a->w + (size_t)x;
            int32_t id = a->cell[at];
            if (id == EMPTY) continue;
            taken++;
            a->cell[at] = EMPTY;
            a->mode[id] = AIR;
            a->vx[id] = rnd_range(a, -45.0f, 45.0f) * a->unit;
            a->vy[id] = -rnd_range(a, 60.0f, 235.0f) * power * a->unit;
            a->heat[id] = rnd_range(a, 0.3f, 1.4f);
        }
    }
}

static void gather(sand_t *a, float x, float y) {
    size_t count = 0;
    for (size_t i = 0; i < a->n; i++) {
        if (a->mode[i] == REST || a->mode[i] == AIR) a->grains[count++] = (int32_t)i;
        a->cell[i] = EMPTY;
    }
    const float reach = 1.0f / hypotf((float)a->w, (float)a->h);
    for (size_t i = 0; i < a->n; i++) {
        if (a->mode[i] == HELD || a->mode[i] == RETURN) continue;
        if (a->mode[i] == GONE) {
            size_t g = count ? (size_t)a->grains[(size_t)(rnd(a) * (float)count) % count] : i;
            a->x[i] = count ? a->x[g] : x;
            a->y[i] = count ? a->y[g] : y;
            a->cr[i] = a->cr[g];
            a->cg[i] = a->cg[g];
            a->cb[i] = a->cb[g];
        }
        a->mode[i] = RETURN;
        a->fromx[i] = a->x[i];
        a->fromy[i] = a->y[i];
        float hx = (float)(i % (size_t)a->w) + 0.5f, hy = (float)(i / (size_t)a->w) + 0.5f;
        a->life[i] = -(hypotf(hx - x, hy - y) * reach * 0.9f + rnd(a) * 0.25f);
        a->span[i] = rnd_range(a, 0.75f, 1.15f);
    }
    a->wave = false;
    a->scattered = false;
}

static void bring_home(sand_t *a, float dt) {
    for (size_t i = 0; i < a->n; i++) {
        if (a->mode[i] != RETURN) continue;
        a->life[i] += dt;
        if (a->life[i] <= 0.0f) continue;
        float hx = (float)(i % (size_t)a->w) + 0.5f, hy = (float)(i / (size_t)a->w) + 0.5f;
        float u = a->life[i] / a->span[i];
        if (u >= 1.0f) {
            a->mode[i] = HELD;
            a->x[i] = hx;
            a->y[i] = hy;
            a->heat[i] = 0.9f;
            continue;
        }
        float e = u * u * (3.0f - 2.0f * u);
        float bow = 1.7f * u * (1.0f - u) * (1.0f - u);
        float dx = hx - a->fromx[i], dy = hy - a->fromy[i];
        a->x[i] = a->fromx[i] + dx * e - dy * bow;
        a->y[i] = a->fromy[i] + dy * e + dx * bow * 0.6f;
    }
}

static inline void add_light(float *px, int w, int h, float x, float y, float r, float g, float b) {
    x -= 0.5f;
    y -= 0.5f;
    int ix = (int)floorf(x), iy = (int)floorf(y);
    float fx = x - (float)ix, fy = y - (float)iy;
    for (int j = 0; j < 2; j++) {
        int py = iy + j;
        if (py < 0 || py >= h) continue;
        float wy = j ? fy : 1.0f - fy;
        for (int k = 0; k < 2; k++) {
            int pxx = ix + k;
            if (pxx < 0 || pxx >= w) continue;
            float s = wy * (k ? fx : 1.0f - fx);
            float *d = px + ((size_t)py * (size_t)w + (size_t)pxx) * 3u;
            d[0] += r * s;
            d[1] += g * s;
            d[2] += b * s;
        }
    }
}

static void add_shape(sand_t *a, ld_screen_t *s, size_t i, float r, float g, float b, bool tumble) {
    int x = (int)floorf(a->x[i]), y = (int)floorf(a->y[i]);
    if (x < 0 || y < 0 || x >= a->w || y >= a->h) return;
    size_t at = (size_t)y * (size_t)a->w + (size_t)x;
    float *d = s->px + at * 3u;
    float before = d[0] + d[1] + d[2];
    if (r + g + b > before) {
        static const uint8_t turns[] = { LD_SYMBOL_PLUS, LD_SYMBOL_TRIANGLE, LD_SYMBOL_DIAMOND };
        int turn = tumble ? (int)(a->clock * 9.0f + (float)(i % 97u)) % 6 : 5;
        s->symbols[at] = turn < 3 ? turns[turn] : a->shape[i];
        d[0] = r;
        d[1] = g;
        d[2] = b;
    }
}

static void paint(sand_t *a, ld_screen_t *s) {
    const int w = a->w, h = a->h;
    float *px = s->px;
    memset(px, 0, a->n * 3u * sizeof(float));
    for (size_t i = 0; i < a->n; i++) {
        const float heat = a->heat[i];
        const float *c = a->live + i * 3u;
        switch (a->mode[i]) {
        case HELD: {
            float boost = 1.0f + heat;
            float white = heat * 22.0f;
            if (a->wave) {
                float dx = a->x[i] - a->wx, dy = a->y[i] - a->wy;
                float ahead = (sqrtf(dx * dx + dy * dy) - a->wr) / (5.0f * a->unit);
                if (ahead < 3.0f) {
                    float ring = expf(-ahead * ahead);
                    boost += 1.6f * ring;
                    white += 90.0f * ring;
                }
            }
            float *d = px + i * 3u;
            d[0] += c[0] * boost + white;
            d[1] += c[1] * boost + white;
            d[2] += c[2] * boost + white;
            break;
        }
        case AIR:
        case EMBER: {
            float fade = a->mode[i] == EMBER ? 1.0f - a->life[i] / a->span[i] : 1.0f;
            float gain = fade * (0.55f + heat);
            float r = (a->cr[i] + 46.0f * heat) * gain;
            float g = (a->cg[i] + 26.0f * heat) * gain;
            float b = (a->cb[i] + 12.0f * heat) * gain;
            if (s->symbols) {
                add_shape(a, s, i, r, g, b, true);
                break;
            }
            float tx = a->vx[i] * 0.011f, ty = a->vy[i] * 0.011f;
            add_light(px, w, h, a->x[i], a->y[i], r * 0.6f, g * 0.6f, b * 0.6f);
            add_light(px, w, h, a->x[i] - tx, a->y[i] - ty, r * 0.3f, g * 0.3f, b * 0.3f);
            add_light(px, w, h, a->x[i] - 2.0f * tx, a->y[i] - 2.0f * ty, r * 0.14f, g * 0.14f, b * 0.14f);
            break;
        }
        case REST: {
            int cx = (int)a->x[i], cy = (int)a->y[i];
            bool open = cy == 0 || a->cell[(size_t)(cy - 1) * (size_t)w + (size_t)cx] == EMPTY;
            if (open && rnd(a) < 0.0035f) a->heat[i] = 2.2f;
            float gain = (open ? 1.25f : 0.82f) + heat;
            if (s->symbols) {
                s->symbols[(size_t)cy * (size_t)w + (size_t)cx] = heat > 0.8f ? LD_SYMBOL_PLUS : a->shape[i];
            }
            float *d = px + ((size_t)cy * (size_t)w + (size_t)cx) * 3u;
            d[0] += a->cr[i] * gain + heat * 20.0f;
            d[1] += a->cg[i] * gain + heat * 20.0f;
            d[2] += a->cb[i] * gain + heat * 20.0f;
            break;
        }
        case RETURN: {
            float u = fmaxf(a->life[i], 0.0f) / a->span[i];
            float start = 0.34f * (1.0f - u) + u;
            float m = u * u;
            float r = (a->cr[i] * (1.0f - m) + c[0] * m) * start;
            float g = (a->cg[i] * (1.0f - m) + c[1] * m) * start;
            float b = (a->cb[i] * (1.0f - m) + c[2] * m) * start;
            if (s->symbols) add_shape(a, s, i, r, g, b, true);
            else add_light(px, w, h, a->x[i], a->y[i], r, g, b);
            break;
        }
        default:
            break;
        }
    }
    for (size_t i = 0; i < a->n; i++) {
        float *d = px + i * 3u;
        float peak = fmaxf(d[0], fmaxf(d[1], d[2]));
        if (peak <= 255.0f) continue;
        float keep = 255.0f / peak;
        float spill = fminf((peak - 255.0f) * 0.22f, 150.0f);
        for (int k = 0; k < 3; k++) d[k] = fminf(d[k] * keep + spill, 255.0f);
    }
}

static size_t scoop(sand_t *a, float x0, float y0, float x1, float y1, float dt) {
    const float u = a->unit > 0.01f ? a->unit : 0.01f;
    const float inv_dt = 1.0f / fmaxf(dt, 1.0f / 120.0f);
    const float max_v = 270.0f * u;
    float fvx = fminf(fmaxf((x1 - x0) * inv_dt, -max_v), max_v);
    float fvy = fminf(fmaxf((y1 - y0) * inv_dt, -max_v), max_v);
    const float rad = fmaxf(4.5f, 9.5f * u);
    const float rad2 = rad * rad;

    int minx = (int)floorf(fminf(x0, x1) - rad); if (minx < 0) minx = 0;
    int maxx = (int)ceilf(fmaxf(x0, x1) + rad);  if (maxx > a->w) maxx = a->w;
    int miny = (int)floorf(fminf(y0, y1) - rad); if (miny < 0) miny = 0;
    int maxy = (int)ceilf(fmaxf(y0, y1) + rad);  if (maxy > a->h) maxy = a->h;

    const float sx = x1 - x0;
    const float sy = y1 - y0;
    const float slen2 = sx * sx + sy * sy;
    size_t scooped = 0;

    for (int cy = miny; cy < maxy; cy++) {
        float py = (float)cy + 0.5f;
        int32_t *row = a->cell + (size_t)cy * (size_t)a->w;
        for (int cx = minx; cx < maxx; cx++) {
            int32_t id = row[cx];
            if (id == EMPTY) continue;
            float px = (float)cx + 0.5f;
            float along = 0.0f;
            if (slen2 > 1e-4f) {
                along = ((px - x0) * sx + (py - y0) * sy) / slen2;
                if (along < 0.0f) along = 0.0f;
                if (along > 1.0f) along = 1.0f;
            }
            float dx = px - (x0 + sx * along);
            float dy = py - (y0 + sy * along);
            float d2 = dx * dx + dy * dy;
            if (d2 > rad2) continue;

            float fall = 1.0f - sqrtf(d2) / rad;
            row[cx] = EMPTY;
            a->mode[id] = AIR;
            float plow = (0.45f + 0.75f * fall);
            float inv_d = d2 > 0.01f ? (1.0f / sqrtf(d2)) : 0.0f;
            a->vx[id] = fvx * plow + dx * inv_d * 35.0f * u * fall + rnd_range(a, -22.0f, 22.0f) * u;
            a->vy[id] = fvy * plow - rnd_range(a, 24.0f, 82.0f) * u * (0.4f + 0.6f * fall);
            a->heat[id] = fmaxf(a->heat[id], 0.55f + 1.1f * fall);
            scooped++;
        }
    }


    const float air_r2 = rad2 * 1.44f;
    for (size_t i = 0; i < a->n; i++) {
        if (a->mode[i] != AIR) continue;
        float dx = a->x[i] - x1;
        float dy = a->y[i] - y1;
        float d2 = dx * dx + dy * dy;
        if (d2 < air_r2) {
            float k = 0.35f * (1.0f - sqrtf(d2) / (rad * 1.2f));
            a->vx[i] = fminf(fmaxf(a->vx[i] + (fvx - a->vx[i]) * k, -max_v), max_v);
            a->vy[i] = fminf(fmaxf(a->vy[i] + (fvy - a->vy[i]) * k - 18.0f * u * k, -max_v), max_v);
            a->heat[i] = fmaxf(a->heat[i], 0.45f + 0.7f * k);
        }
    }
    return scooped;
}

static void sand_draw(ld_screen_t *s, double t, void *userdata) {
    sand_t *a = userdata;
    if (s->resized || a->w != s->width || a->h != s->height) sand_resize(a, s->width, s->height);
    read_picture(a, t);

    bool key_act = ld_screen_has_key(s, " ") || ld_screen_has_key(s, "enter");
    if (key_act) {
        float ax = (float)a->w * 0.5f, ay = (float)a->h * 0.5f;
        a->tracked_count = 0;
        if (a->scattered) {
            gather(a, ax, ay);
            a->haptic_count++;
            ld_screen_haptic(s, 20, 145, 1);
        } else {
            burst(a, ax, ay);
            a->haptic_count++;
            ld_screen_haptic(s, 36, 230, 2);
        }
    } else if (!a->scattered) {
        a->tracked_count = 0;
        for (size_t i = 0; i < s->finger_count; i++) {
            if (!s->fingers[i].down) continue;
            burst(a, s->fingers[i].x, s->fingers[i].y);
            a->haptic_count++;
            ld_screen_haptic(s, 36, 230, 2);
            break;
        }
    } else {

        for (size_t j = 0; j < a->tracked_count; j++) {
            a->tracked[j].seen = false;
        }
        const float drag_thresh = fmaxf(1.5f, 2.5f * a->unit);
        const float dt_f = fmaxf((float)s->dt, 1.0f / 120.0f);
        size_t frame_scooped = 0;
        bool any_drag_active = false;
        bool tap_gather = false;
        float gx = (float)a->w * 0.5f, gy = (float)a->h * 0.5f;

        for (size_t i = 0; i < s->finger_count; i++) {
            const ld_finger_t *f = &s->fingers[i];
            int idx = -1;
            for (size_t j = 0; j < a->tracked_count; j++) {
                if (a->tracked[j].id == f->id) {
                    idx = (int)j;
                    break;
                }
            }
            if (f->down || idx < 0) {
                if (idx < 0 && a->tracked_count < LD_MAX_FINGERS) {
                    idx = (int)a->tracked_count++;
                }
                if (idx >= 0) {
                    a->tracked[idx].id = f->id;
                    a->tracked[idx].start_x = f->x;
                    a->tracked[idx].start_y = f->y;
                    a->tracked[idx].x = f->x;
                    a->tracked[idx].y = f->y;
                    a->tracked[idx].dragged = false;
                    a->tracked[idx].seen = true;
                }
            } else {
                sand_finger_t *tr = &a->tracked[idx];
                tr->seen = true;
                float moved = hypotf(f->x - tr->start_x, f->y - tr->start_y);
                if (moved >= drag_thresh) tr->dragged = true;
                if (tr->dragged) {
                    any_drag_active = true;
                    frame_scooped += scoop(a, tr->x, tr->y, f->x, f->y, dt_f);
                }
                tr->x = f->x;
                tr->y = f->y;
            }
            if (idx >= 0 && f->up) {
                if (!a->tracked[idx].dragged && !f->cancelled) {
                    tap_gather = true;
                    gx = a->tracked[idx].start_x;
                    gy = a->tracked[idx].start_y;
                }
                a->tracked[idx].seen = false;
            }
        }

        size_t widx = 0;
        for (size_t j = 0; j < a->tracked_count; j++) {
            if (!a->tracked[j].seen) {
                if (!a->tracked[j].dragged) {
                    tap_gather = true;
                    gx = a->tracked[j].start_x;
                    gy = a->tracked[j].start_y;
                }
            } else {
                if (a->tracked[j].dragged) any_drag_active = true;
                if (widx != j) a->tracked[widx] = a->tracked[j];
                widx++;
            }
        }
        a->tracked_count = widx;

        if (frame_scooped > 0) {
            a->scooped_total += frame_scooped;
            if (t - a->last_grain_haptic >= 0.075) {
                int str = (int)fminf(120.0f, 52.0f + (float)frame_scooped * 1.4f);
                a->haptic_count++;
                ld_screen_haptic(s, 10, str, 0);
                a->last_grain_haptic = t;
            }
        } else if (tap_gather && !any_drag_active && a->tracked_count == 0) {
            gather(a, gx, gy);
            a->haptic_count++;
            ld_screen_haptic(s, 20, 145, 1);
        } else if (s->scroll != 0) {
            kick(a, s->scroll);
        }
    }

    a->stars = s->mode == LD_MODE_STAR;
    a->clock = (float)fmod(t, 1000.0);
    const int slides = 1 + (int)ceilf(a->unit);
    a->carry += fminf((float)s->dt, 0.06f);
    while (a->carry >= STEP_SEC) {
        a->carry -= STEP_SEC;
        advance_wave(a, STEP_SEC);
        fly(a, STEP_SEC);
        for (int i = 0; i < slides; i++) slide(a);
        bring_home(a, STEP_SEC);
    }
    paint(a, s);
}

static size_t count_mode(const sand_t *a, uint8_t mode) {
    size_t total = 0;
    for (size_t i = 0; i < a->n; i++) total += a->mode[i] == mode;
    return total;
}

static bool cells_consistent(const sand_t *a) {
    size_t filled = 0;
    for (size_t c = 0; c < a->n; c++) {
        int32_t id = a->cell[c];
        if (id == EMPTY) continue;
        filled++;
        if (a->mode[id] != REST) return false;
        if ((size_t)a->y[id] * (size_t)a->w + (size_t)a->x[id] != c) return false;
    }
    return filled == count_mode(a, REST);
}

static void frame(sand_t *a, ld_screen_t *s, double *t, bool tap, float x, float y, int scroll) {
    s->finger_count = tap ? 1u : 0u;
    s->fingers[0] = (ld_finger_t){ .id = 0, .x = x, .y = y, .down = tap, .up = false };
    s->scroll = scroll;
    if (s->symbols) memset(s->symbols, LD_SYMBOL_AUTO, (size_t)s->width * (size_t)s->height);
    s->dt = 1.0 / 30.0;
    *t += s->dt;
    sand_draw(s, *t, a);
    s->resized = false;
}

#define CHECK(cond, name) do { \
    if (!(cond)) { fprintf(stderr, "FAIL dots-sand %s\n", name); return 1; } \
} while (0)

static int self_test_size(int w, int h, ld_mode_t mode) {
    sand_t a;
    sand_init(&a, NULL, 7);
    ld_screen_t s;
    memset(&s, 0, sizeof(s));
    s.width = w;
    s.height = h;
    s.px = need(malloc((size_t)w * (size_t)h * 3u * sizeof(float)));
    s.resized = true;
    s.mode = mode;
    s.symbols = mode == LD_MODE_2X4 ? NULL : need(malloc((size_t)w * (size_t)h));
    double t = 0.0;

    frame(&a, &s, &t, false, 0, 0, 0);
    CHECK(memcmp(s.px, a.live, a.n * 3u * sizeof(float)) == 0, "untouched picture is shown exactly");
    frame(&a, &s, &t, true, (float)w * 0.3f, (float)h * 0.4f, 0);
    for (int i = 0; i < 300; i++) frame(&a, &s, &t, false, 0, 0, 0);
    CHECK(count_mode(&a, HELD) == 0 && count_mode(&a, EMBER) == 0 && count_mode(&a, AIR) == 0, "everything lands");
    size_t rest = count_mode(&a, REST);
    CHECK(rest == a.sand && rest > a.n / 10u && rest < a.n / 2u, "a dune remains");
    CHECK(cells_consistent(&a), "each grain owns one cell");
    for (int i = 0; i < 40; i++) frame(&a, &s, &t, false, 0, 0, i % 4 - 2);
    CHECK(count_mode(&a, REST) + count_mode(&a, AIR) == rest && cells_consistent(&a), "kicking keeps every grain");


    if (w >= 40 && h >= 40) {
        for (int i = 0; i < 80; i++) frame(&a, &s, &t, false, 0, 0, 0);
        uint64_t scooped_before = a.scooped_total;
        for (int i = 0; i < 10; i++) {
            float prog = (float)i / 9.0f;
            s.finger_count = 2;
            s.fingers[0] = (ld_finger_t){
                .id = 10, .x = (float)w * (0.2f + 0.6f * prog), .y = (float)h * 0.88f,
                .down = (i == 0), .up = (i == 9)
            };
            s.fingers[1] = (ld_finger_t){
                .id = 11, .x = (float)w * 0.5f, .y = (float)h * (0.95f - 0.35f * prog),
                .down = (i == 0), .up = (i == 9)
            };
            s.scroll = 0;
            if (s.symbols) memset(s.symbols, LD_SYMBOL_AUTO, (size_t)s.width * (size_t)s.height);
            s.dt = 1.0 / 30.0;
            t += s.dt;
            sand_draw(&s, t, &a);
        }
        s.finger_count = 0;
        CHECK(a.scattered && a.scooped_total > scooped_before, "multi-finger drag scoops sand without gathering");
        CHECK(count_mode(&a, REST) + count_mode(&a, AIR) == rest && cells_consistent(&a), "scooping keeps every grain");
    }

    frame(&a, &s, &t, true, (float)w * 0.8f, (float)h * 0.2f, 0);
    for (int i = 0; i < 20; i++) frame(&a, &s, &t, false, 0, 0, 0);
    frame(&a, &s, &t, true, 0.0f, 0.0f, 0);
    for (int i = 0; i < 6; i++) frame(&a, &s, &t, false, 0, 0, 0);
    frame(&a, &s, &t, true, (float)w, (float)h, 0);
    for (int i = 0; i < 400; i++) frame(&a, &s, &t, false, 0, 0, 0);
    CHECK(count_mode(&a, HELD) == a.n, "every dot returns home after interruptions");
    CHECK(a.haptic_count >= 2, "blast and gather fire haptics");
    for (size_t i = 0; i < a.n * 3u; i++) {
        CHECK(fabsf(s.px[i] - a.live[i]) < 0.5f, "the rebuilt picture matches the live one");
    }
    free(s.symbols);
    free(s.px);
    sand_free(&a);
    return 0;
}

static int self_test(void) {
    static const int sizes[][2] = { { 258, 144 }, { 96, 200 }, { 2, 4 }, { 400, 224 }, { 43, 74 } };
    for (size_t i = 0; i < sizeof(sizes) / sizeof(sizes[0]); i++) {
        const int last = sizes[i][0] > 100 ? LD_MODE_2X4 : LD_MODE_STAR;
        for (int mode = LD_MODE_2X4; mode <= last; mode++) {
            if (self_test_size(sizes[i][0], sizes[i][1], (ld_mode_t)mode) != 0) {
                fprintf(stderr, "at %dx%d mode %d\n", sizes[i][0], sizes[i][1], mode);
                return 1;
            }
        }
    }
    puts("PASS dots-sand self-test");
    return 0;
}

static int by_value(const void *a, const void *b) {
    double x = *(const double *)a, y = *(const double *)b;
    return (x > y) - (x < y);
}

static int bench(int w, int h) {
    enum { FRAMES = 240 };
    sand_t a;
    sand_init(&a, NULL, 1);
    ld_screen_t s;
    memset(&s, 0, sizeof(s));
    s.width = w;
    s.height = h;
    s.px = need(malloc((size_t)w * (size_t)h * 3u * sizeof(float)));
    s.resized = true;
    double t = 0.0, times[FRAMES];
    for (int i = 0; i < FRAMES; i++) {
        double began = ld_monotonic_sec();
        frame(&a, &s, &t, i == 10 || i == 150, (float)w * 0.5f, (float)h * 0.5f, 0);
        times[i] = (ld_monotonic_sec() - began) * 1000.0;
    }
    qsort(times, FRAMES, sizeof(double), by_value);
    printf("{\"toy\":\"dots-sand\",\"width\":%d,\"height\":%d,\"median_ms\":%.3f,\"p95_ms\":%.3f,\"max_ms\":%.3f}\n",
           w, h, times[FRAMES / 2], times[FRAMES * 95 / 100], times[FRAMES - 1]);
    free(s.px);
    sand_free(&a);
    return 0;
}

static void usage(FILE *out) {
    fputs("Usage: dots-sand [OPTIONS] [media]\n"
          "Tap to blow the picture into sand; drag horizontally or vertically to scoop & throw dunes;\n"
          "tap again (or press Space) to pull it back together.\n\n"
          "Options:\n"
          "  -m, --mode MODE   2x4 (fine dots), heart or star (default: 2x4)\n"
          "  -L, --landscape   Request landscape orientation\n"
          "  --hdr [PEAK]      HDR peak luminance multiplier (1.2..8.0, default 4)\n"
          "  --square          Draw rounded squares instead of circles\n"
          "  --halftone        Shrink darker dots like printed halftone\n"
          "  --bench WxH       Measure frame time without a terminal\n"
          "  --self-test       Check the simulation\n"
          "  -h, --help        Show this help\n", out);
}

int main(int argc, char **argv) {
    const char *media = NULL;
    ld_run_opts_t opts = ld_run_opts_default();
    for (int i = 1; i < argc; i++) {
        const char *arg = argv[i];
        if (!strcmp(arg, "-h") || !strcmp(arg, "--help")) {
            usage(stdout);
            return 0;
        } else if (!strcmp(arg, "-L") || !strcmp(arg, "--landscape")) {
            opts.landscape = true;
        } else if (!strcmp(arg, "-m") || !strcmp(arg, "--mode")) {
            const char *value = i + 1 < argc ? argv[++i] : "";
            if (!strcmp(value, "2x4")) opts.mode = LD_MODE_2X4;
            else if (!strcmp(value, "heart")) opts.mode = LD_MODE_HEART;
            else if (!strcmp(value, "star")) opts.mode = LD_MODE_STAR;
            else {
                fputs("dots-sand: --mode must be 2x4, heart or star\n", stderr);
                return 2;
            }
        } else if (!strcmp(arg, "--round")) {
            opts.round_dots = true;
        } else if (!strcmp(arg, "--square")) {
            opts.round_dots = false;
        } else if (!strcmp(arg, "--halftone")) {
            opts.halftone = true;
        } else if (!strcmp(arg, "--hdr") || !strncmp(arg, "--hdr=", 6)) {
            char err[128];
            if (ld_parse_hdr_arg(argc, argv, &i, &opts.hdr, err, sizeof(err)) != 0) {
                fprintf(stderr, "dots-sand: %s\n", err);
                return 2;
            }
        } else if (!strcmp(arg, "--self-test")) {
            return self_test();
        } else if (!strcmp(arg, "--bench")) {
            int w = 0, h = 0;
            if (i + 1 >= argc || sscanf(argv[++i], "%dx%d", &w, &h) != 2 || w < 2 || h < 4 || w > 4096 || h > 4096) {
                fputs("dots-sand: --bench needs WxH\n", stderr);
                return 2;
            }
            return bench(w, h);
        } else if (arg[0] == '-' && arg[1] != '\0') {
            fprintf(stderr, "dots-sand: unknown option '%s'\n", arg);
            return 2;
        } else if (media) {
            fprintf(stderr, "dots-sand: unexpected argument '%s'\n", arg);
            return 2;
        } else {
            media = arg;
        }
    }

    ld_movie_t *movie = NULL;
    if (media) {
        char err[256] = "";
        movie = ld_movie_open_err(media, 0.0, err, sizeof(err));
        if (!movie) {
            fprintf(stderr, "dots-sand: %s\n", err[0] ? err : "cannot open media");
            return 1;
        }
        opts.gamma = 0.0f;
    }
    sand_t sand;
    sand_init(&sand, movie, (uint32_t)ld_monotonic_ns());
    int rc = ld_run(sand_draw, &sand, &opts);
    sand_free(&sand);
    if (movie) ld_movie_close(movie);
    return rc == 0 ? 0 : 1;
}
