#include "lumadots.h"

#include <errno.h>
#include <fcntl.h>
#include <math.h>
#include <poll.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>

#define PI_F 3.14159265f
#define MAX_LETTERS 1536
#define MAX_SPARKS 256
#define MAX_TOUCH 6
#define QUEUE_CAP 16384
#define QUEUE_SHOWN 5000
#define MEMORY_CAP 512
#define TONES 7
#define LEVELS 64
#define FOOT 0.68f
#define MAX_INNER 26
#define SLEEP_AFTER 18.0f
#define NIGHT 0.30f

typedef struct {
    float r, g, b;
} rgb_t;

typedef struct {
    float hx, hy, nx, ny, edge, tip, stiff;
    float x, y, vx, vy, loose, grip, phase;
    uint32_t key;
} mote_t;

typedef struct {
    float *hx, *hy, *nx, *ny, *edge, *tip, *stiff;
    float *x, *y, *vx, *vy, *loose, *grip, *phase;
    int count, cap;
} motes_t;

typedef struct {
    bool on, grounded;
    int first, count;
    float size;
    float x, y, vx, vy;
    float q, qv;
    float look_x, look_y;
    float sway, sway_v, droop;
    float crouch, hop_x, rest;
    float squint, love, ghost, dizzy;
    float eye_x[2], eye_y[2], eye_vx[2], eye_vy[2];
} lobe_t;

typedef struct {
    int id, lobe;
    float ax, ay, x, y, vx, vy, travel, age;
    bool on, seen, air;
} touch_t;

typedef struct {
    float x, y, vx, vy, aim;
    uint32_t code;
    uint8_t tone;
    bool drawn_in;
} letter_t;

typedef struct {
    float x, y, vx, vy, goal_x, goal_y, left;
    uint32_t code;
    uint8_t tone;
    int lobe;
} inner_t;

typedef struct {
    float x, y, vx, vy, age, life;
    rgb_t c;
    uint32_t code;
} spark_t;

typedef struct {
    uint64_t rng;
    int w, h;
    float full, floor;
    motes_t m;
    mote_t *scratch, *homes;
    int scratch_cap;
    float *lit;
    uint8_t *cover;
    lobe_t lobes[2];
    touch_t touches[MAX_TOUCH];
    letter_t letters[MAX_LETTERS];
    int letter_count;
    inner_t inner[MAX_INNER];
    int inner_count;
    spark_t sparks[MAX_SPARKS];
    int spark_at;
    uint8_t queue[QUEUE_CAP];
    int queue_at, queue_len;
    int strip;
    uint32_t memory[MEMORY_CAP];
    int memory_len, memory_at;
    float scroll;
    rgb_t ink, tint;
    uint64_t eaten, tones[TONES];
    float meal, mouth, gulp_haptic, purr_haptic;
    float idle, glance, glance_x, glance_y, blink, blink_at, wander, murmur;
    float split_age, sleep, pokes_at;
    int pokes, snack;
    int food_fd;
    float t, hello;
    rgb_t ramp[TONES][LEVELS];
    uint32_t bursts, splits, merges, hops, naps;
} pet_t;

static const uint16_t GLYPHS[64] = {
    000000, 022202, 055000, 057575, 036236, 051245, 025253, 022000,
    012221, 042224, 005250, 002720, 000024, 000700, 000002, 011244,
    075557, 026227, 071747, 071717, 055711, 074717, 074757, 071122,
    075757, 075717, 002020, 002024, 012421, 007070, 042124, 071202,
    075547, 025755, 065656, 034443, 065556, 074647, 074644, 034553,
    055755, 072227, 011152, 055655, 044447, 057755, 065555, 025552,
    065644, 025563, 065655, 034216, 072222, 055557, 055552, 055775,
    055255, 055222, 071247, 064446, 044211, 031113, 025000, 000007,
};

static const rgb_t STOPS[TONES][3] = {
    { { 70, 14, 124 }, { 255, 74, 96 }, { 255, 226, 190 } },
    { { 92, 14, 104 }, { 255, 104, 58 }, { 255, 230, 178 } },
    { { 116, 30, 62 }, { 255, 178, 34 }, { 255, 248, 204 } },
    { { 14, 30, 140 }, { 34, 164, 255 }, { 214, 248, 255 } },
    { { 4, 58, 108 }, { 26, 220, 156 }, { 220, 255, 224 } },
    { { 28, 10, 88 }, { 112, 66, 236 }, { 206, 186, 255 } },
    { { 104, 2, 116 }, { 255, 72, 196 }, { 255, 216, 246 } },
};

static const char SNACK[] = "int main(void) { puts(\"hello\"); return 0; }";

static float clampf(float v, float lo, float hi) {
    return v < lo ? lo : v > hi ? hi : v;
}

static float mixf(float a, float b, float t) {
    return a + (b - a) * t;
}

static rgb_t blend(rgb_t a, rgb_t b, float t) {
    return (rgb_t){ mixf(a.r, b.r, t), mixf(a.g, b.g, t), mixf(a.b, b.b, t) };
}

static rgb_t jelly_tint(rgb_t ink) {
    float hi = fmaxf(ink.r, fmaxf(ink.g, ink.b));
    float lo = fminf(ink.r, fminf(ink.g, ink.b));
    float chroma = hi - lo;
    float k = clampf((chroma - 18.0f) / 70.0f, 0.0f, 1.0f);
    float scale = 202.0f / fmaxf(chroma, 18.0f);
    rgb_t fruit = { 53.0f + (ink.r - lo) * scale, 53.0f + (ink.g - lo) * scale, 53.0f + (ink.b - lo) * scale };
    return blend((rgb_t){ 128, 98, 255 }, fruit, k * k * (3.0f - 2.0f * k));
}

static float rnd(pet_t *p) {
    p->rng ^= p->rng << 13;
    p->rng ^= p->rng >> 7;
    p->rng ^= p->rng << 17;
    return (float)(p->rng >> 40) / 16777216.0f;
}

static float span(pet_t *p, float lo, float hi) {
    return lo + (hi - lo) * rnd(p);
}

static void *need(void *old, size_t bytes) {
    void *out = realloc(old, bytes ? bytes : 1);
    if (!out) {
        fputs("dots-pet: out of memory\n", stderr);
        exit(1);
    }
    return out;
}

static void motes_reserve(motes_t *m, int count) {
    if (count <= m->cap) return;
    int cap = count + count / 4 + 64;
    float **fields[] = {
        &m->hx, &m->hy, &m->nx, &m->ny, &m->edge, &m->tip, &m->stiff,
        &m->x, &m->y, &m->vx, &m->vy, &m->loose, &m->grip, &m->phase,
    };
    for (size_t i = 0; i < sizeof fields / sizeof *fields; i++) {
        *fields[i] = need(*fields[i], (size_t)cap * sizeof(float));
    }
    m->cap = cap;
}

static mote_t mote_get(const motes_t *m, int i) {
    return (mote_t){
        .hx = m->hx[i], .hy = m->hy[i], .nx = m->nx[i], .ny = m->ny[i],
        .edge = m->edge[i], .tip = m->tip[i], .stiff = m->stiff[i],
        .x = m->x[i], .y = m->y[i], .vx = m->vx[i], .vy = m->vy[i],
        .loose = m->loose[i], .grip = m->grip[i], .phase = m->phase[i],
    };
}

static void mote_put(motes_t *m, int i, const mote_t *a) {
    m->hx[i] = a->hx;
    m->hy[i] = a->hy;
    m->nx[i] = a->nx;
    m->ny[i] = a->ny;
    m->edge[i] = a->edge;
    m->tip[i] = a->tip;
    m->stiff[i] = a->stiff;
    m->x[i] = a->x;
    m->y[i] = a->y;
    m->vx[i] = a->vx;
    m->vy[i] = a->vy;
    m->loose[i] = a->loose;
    m->grip[i] = a->grip;
    m->phase[i] = a->phase;
}

static uint32_t curve_key(float fx, float fy) {
    int x = (int)clampf((fx + 1.6f) * 80.0f, 0.0f, 255.0f);
    int y = (int)clampf((fy + 1.6f) * 80.0f, 0.0f, 255.0f);
    uint32_t key = 0;
    for (int s = 128; s > 0; s >>= 1) {
        int rx = (x & s) > 0, ry = (y & s) > 0;
        key += (uint32_t)(s * s * ((3 * rx) ^ ry));
        if (!ry) {
            if (rx) {
                x = 255 - x;
                y = 255 - y;
            }
            int swap = x;
            x = y;
            y = swap;
        }
    }
    return key;
}

static int by_key(const void *a, const void *b) {
    uint32_t x = ((const mote_t *)a)->key, y = ((const mote_t *)b)->key;
    return (x > y) - (x < y);
}

static int by_x(const void *a, const void *b) {
    float x = ((const mote_t *)a)->hx, y = ((const mote_t *)b)->hx;
    return (x > y) - (x < y);
}

static int by_row(const void *a, const void *b) {
    float x = ((const mote_t *)a)->hy, y = ((const mote_t *)b)->hy;
    return x != y ? (x > y) - (x < y) : by_x(a, b);
}

static float shape(float x, float y, float *tip) {
    float ax = fabsf(x) / 1.10f;
    *tip = expf(-x * x / 0.045f) * clampf(-y - 0.35f, 0.0f, 1.0f);
    if (y > 0.0f) {
        ax *= ax;
        float ay = y / FOOT;
        ay *= ay;
        return powf(ax * sqrtf(ax) + ay * sqrtf(ay), 1.0f / 3.0f);
    }
    float ay = -y / (0.93f + 0.26f * expf(-x * x / 0.026f));
    return sqrtf(ax * ax + ay * ay);
}

static int build_homes(float size, mote_t *out) {
    int reach = (int)ceilf(size * 1.35f), n = 0;
    for (int j = -reach; j <= reach; j++) {
        for (int i = -reach; i <= reach; i++) {
            float x = (float)i / size, y = (float)j / size, tip;
            float r = shape(x, y, &tip);
            if (r > 1.0f) continue;
            if (out) {
                float ux = x / 1.10f, uy = y > 0.0f ? y / FOOT : y / 0.98f;
                float len = hypotf(ux, uy), inv = len > 0.001f ? r / len : 0.0f;
                mote_t *h = &out[n];
                h->hx = (float)i;
                h->hy = (float)j;
                h->nx = ux * inv;
                h->ny = uy * inv;
                h->edge = r;
                h->tip = clampf(tip * 1.5f, 0.0f, 1.0f);
                h->stiff = 1.0f - 0.38f * r * r - 0.30f * h->tip;
                h->key = curve_key(x, y);
            }
            n++;
        }
    }
    return n;
}

static void match(mote_t *motes, const mote_t *homes, int n) {
    qsort(motes, (size_t)n, sizeof(mote_t), by_row);
    for (int from = 0, to; from < n; from = to) {
        for (to = from + 1; to < n && homes[to].hy == homes[from].hy; to++) {}
        qsort(motes + from, (size_t)(to - from), sizeof(mote_t), by_x);
        for (int i = from; i < to; i++) {
            const mote_t *h = &homes[i];
            mote_t *m = &motes[i];
            m->hx = h->hx;
            m->hy = h->hy;
            m->nx = h->nx;
            m->ny = h->ny;
            m->edge = h->edge;
            m->tip = h->tip;
            m->stiff = h->stiff;
            m->key = h->key;
        }
    }
    qsort(motes, (size_t)n, sizeof(mote_t), by_key);
}

static void refit(pet_t *p) {
    int want[2] = { 0, 0 }, total = 0, have = 0;
    for (int l = 0; l < 2; l++) {
        if (!p->lobes[l].on) continue;
        want[l] = build_homes(p->lobes[l].size, NULL);
        total += want[l];
        have += p->lobes[l].count;
    }
    int room = (total > have ? total : have) + 8;
    if (room > p->scratch_cap) {
        p->scratch_cap = room + room / 4;
        p->scratch = need(p->scratch, (size_t)p->scratch_cap * sizeof(mote_t));
        p->homes = need(p->homes, (size_t)p->scratch_cap * 2u * sizeof(mote_t));
    }
    mote_t *kept = p->homes + p->scratch_cap;
    int at = 0;
    int start[2] = { 0, 0 };
    for (int l = 0; l < 2; l++) {
        start[l] = at;
        for (int i = 0; p->lobes[l].on && i < p->lobes[l].count; i++) kept[at++] = mote_get(&p->m, p->lobes[l].first + i);
    }
    motes_reserve(&p->m, total);
    int first = 0;
    for (int l = 0; l < 2; l++) {
        lobe_t *b = &p->lobes[l];
        if (!b->on) continue;
        int n = want[l];
        build_homes(b->size, p->homes);
        for (int i = 0; i < n; i++) {
            if (i < b->count) {
                p->scratch[i] = kept[start[l] + i];
            } else if (b->count > 0) {
                p->scratch[i] = kept[start[l] + (int)(rnd(p) * 0.9999f * (float)b->count)];
                p->scratch[i].phase = span(p, 0.0f, 2.0f * PI_F);
            } else {
                p->scratch[i] = (mote_t){
                    .hx = p->homes[i].hx, .hy = p->homes[i].hy,
                    .x = b->x + p->homes[i].hx, .y = b->y + p->homes[i].hy,
                    .grip = 1.0f, .phase = span(p, 0.0f, 2.0f * PI_F),
                };
            }
        }
        match(p->scratch, p->homes, n);
        for (int i = 0; i < n; i++) mote_put(&p->m, first + i, &p->scratch[i]);
        b->first = first;
        b->count = n;
        first += n;
    }
    p->m.count = first;
}

static float grown(const pet_t *p) {
    return p->full * (0.80f + 0.20f * (1.0f - expf(-(float)p->eaten / 2200.0f)));
}

static int tone_of(uint32_t c) {
    if (c >= 128) return 6;
    if (c >= 'a' && c <= 'z') return 1;
    if (c >= 'A' && c <= 'Z') return 2;
    if (c >= '0' && c <= '9') return 3;
    if (c <= 32) return 5;
    return 4;
}

static void digest(pet_t *p, uint32_t code, int bytes) {
    p->eaten += (uint64_t)bytes;
    int tone = tone_of(code);
    p->tones[tone] += (uint64_t)bytes;
    if (code <= 32) return;
    p->ink = blend(p->ink, STOPS[tone][1], 0.12f);
    p->memory[p->memory_at] = code;
    p->memory_at = (p->memory_at + 1) % MEMORY_CAP;
    if (p->memory_len < MEMORY_CAP) p->memory_len++;
}

static void spark(pet_t *p, float x, float y, float vx, float vy, float life, rgb_t c, uint32_t code) {
    p->sparks[p->spark_at] = (spark_t){ x, y, vx, vy, 0.0f, life, c, code };
    p->spark_at = (p->spark_at + 1) % MAX_SPARKS;
}

static float foot(const lobe_t *b) {
    return FOOT * b->size * b->q;
}

static void lobe_reset(pet_t *p, lobe_t *b, float x, float size) {
    memset(b, 0, sizeof *b);
    b->on = b->grounded = true;
    b->size = size;
    b->q = 1.0f;
    b->x = x;
    b->y = p->floor - foot(b);
    b->rest = 1.0f;
    for (int e = 0; e < 2; e++) {
        b->eye_x[e] = x;
        b->eye_y[e] = b->y;
    }
}

static void setup_ramps(pet_t *p) {
    for (int k = 0; k < TONES; k++) {
        for (int i = 0; i < LEVELS; i++) {
            float u = (float)i / (float)(LEVELS - 1);
            const rgb_t *s = STOPS[k];
            float dim = clampf(u * 3.2f, 0.0f, 1.0f);
            float a = clampf((u - 0.10f) / 0.42f, 0.0f, 1.0f), b = clampf((u - 0.58f) / 0.42f, 0.0f, 1.0f);
            a = a * a * (3.0f - 2.0f * a);
            b *= b;
            p->ramp[k][i] = (rgb_t){
                mixf(mixf(s[0].r, s[1].r, a), s[2].r, b) * (0.35f + 0.65f * dim),
                mixf(mixf(s[0].g, s[1].g, a), s[2].g, b) * (0.35f + 0.65f * dim),
                mixf(mixf(s[0].b, s[1].b, a), s[2].b, b) * (0.35f + 0.65f * dim),
            };
        }
    }
}

static void pet_init(pet_t *p, uint64_t seed) {
    memset(p, 0, sizeof *p);
    p->rng = seed ? seed : 0x9e3779b97f4a7c15ULL;
    for (int i = 0; i < 8; i++) (void)rnd(p);
    p->food_fd = -1;
    p->blink_at = 1.6f;
    p->wander = 5.0f;
    p->ink = STOPS[0][1];
    p->tint = jelly_tint(p->ink);
    setup_ramps(p);
}

static void pet_free(pet_t *p) {
    motes_t *m = &p->m;
    float *fields[] = {
        m->hx, m->hy, m->nx, m->ny, m->edge, m->tip, m->stiff,
        m->x, m->y, m->vx, m->vy, m->loose, m->grip, m->phase,
    };
    for (size_t i = 0; i < sizeof fields / sizeof *fields; i++) free(fields[i]);
    free(p->scratch);
    free(p->homes);
    free(p->lit);
    free(p->cover);
}

static void pet_resize(pet_t *p, int w, int h) {
    float sx = p->w ? (float)w / (float)p->w : 1.0f;
    bool first = p->w == 0;
    p->w = w;
    p->h = h;
    p->full = fmaxf(5.0f, 0.300f * fminf((float)w, (float)h * 1.05f));
    p->floor = roundf((float)h * (h > w ? 0.74f : 0.86f));
    p->lit = need(p->lit, (size_t)w * (size_t)h * 3u * sizeof(float));
    p->cover = need(p->cover, (size_t)w * (size_t)h);
    p->letter_count = p->inner_count = 0;
    memset(p->touches, 0, sizeof p->touches);
    memset(p->sparks, 0, sizeof p->sparks);
    float x = first ? (float)w * 0.5f : clampf(p->lobes[0].x * sx, p->full, (float)w - p->full);
    p->lobes[1].on = false;
    lobe_reset(p, &p->lobes[0], x, grown(p));
    refit(p);
}

static void enqueue(pet_t *p, const uint8_t *data, size_t len) {
    for (size_t i = 0; i < len; i++) {
        uint8_t c = data[i];
        if (p->strip == 1) {
            p->strip = c == '[' ? 2 : c == ']' ? 3 : 0;
            continue;
        }
        if (p->strip == 2) {
            if (c >= 0x40 && c <= 0x7e) p->strip = 0;
            continue;
        }
        if (p->strip == 3) {
            if (c == 7) p->strip = 0;
            else if (c == 27) p->strip = 1;
            continue;
        }
        if (c == 27) {
            p->strip = 1;
            continue;
        }
        if (c < 32 && c != '\n' && c != '\t') continue;
        if (p->queue_len >= QUEUE_SHOWN) {
            uint8_t old = p->queue[p->queue_at];
            digest(p, old, 1);
            p->queue_at = (p->queue_at + 1) % QUEUE_CAP;
            p->queue_len--;
        }
        p->queue[(p->queue_at + p->queue_len) % QUEUE_CAP] = c;
        p->queue_len++;
    }
}

static void read_food(pet_t *p) {
    if (p->food_fd < 0) return;
    uint8_t buf[16384];
    for (int k = 0; k < 4; k++) {
        struct pollfd f = { .fd = p->food_fd, .events = POLLIN };
        if (poll(&f, 1, 0) <= 0) return;
        ssize_t n = read(p->food_fd, buf, sizeof buf);
        if (n < 0 && (errno == EINTR || errno == EAGAIN)) return;
        if (n <= 0) {
            close(p->food_fd);
            p->food_fd = -1;
            return;
        }
        enqueue(p, buf, (size_t)n);
        p->idle = 0.0f;
    }
}

static uint32_t take_char(pet_t *p, int *bytes) {
    uint8_t c = p->queue[p->queue_at];
    int need_bytes = c >= 0xf0 ? 4 : c >= 0xe0 ? 3 : c >= 0xc0 ? 2 : 1;
    if (need_bytes > p->queue_len) need_bytes = p->queue_len;
    uint32_t code = need_bytes > 1 ? (uint32_t)(c & (0xff >> (need_bytes + 1))) : c;
    for (int i = 1; i < need_bytes; i++) code = code << 6 | (p->queue[(p->queue_at + i) % QUEUE_CAP] & 0x3fu);
    p->queue_at = (p->queue_at + need_bytes) % QUEUE_CAP;
    p->queue_len -= need_bytes;
    *bytes = need_bytes;
    return code;
}

static int letter_scale(const pet_t *p) {
    int k = (int)((fminf((float)p->w, (float)p->h) + 60.0f) / 160.0f);
    return k < 1 ? 1 : k;
}

static void drop_letter(pet_t *p, uint32_t code, float x, float y, float vy) {
    if (p->letter_count >= MAX_LETTERS) {
        digest(p, code, 1);
        return;
    }
    p->letters[p->letter_count++] = (letter_t){ .x = x, .y = y, .vy = vy, .aim = span(p, -0.72f, 0.72f), .code = code, .tone = (uint8_t)tone_of(code) };
}

static void serve_line(pet_t *p, float speed, float ahead) {
    int k = letter_scale(p);
    int columns = (p->w - 6) / (4 * k), at = 0;
    float left = ((float)p->w - (float)(columns * 4 * k)) * 0.5f + 2.0f * (float)k;
    while (p->queue_len > 0) {
        int bytes;
        uint32_t c = p->queue[p->queue_at];
        int wide = c >= 128 ? 2 : c == '\t' ? 2 : 1;
        if (c != '\n' && at + wide > columns) return;
        c = take_char(p, &bytes);
        if (c == '\n') {
            digest(p, c, 1);
            if (at > 0) return;
            continue;
        }
        if (c <= 32) digest(p, c, 1);
        else drop_letter(p, c, left + ((float)at + (float)(wide - 1) * 0.5f) * (float)(4 * k), -4.0f * (float)k + ahead, speed);
        at += wide;
    }
}

static void burst(pet_t *p, ld_screen_t *s, int l, float fx, float fy) {
    lobe_t *b = &p->lobes[l];
    motes_t *m = &p->m;
    for (int i = b->first; i < b->first + b->count; i++) {
        float dx = m->x[i] - fx, dy = m->y[i] - fy;
        float d = hypotf(dx, dy) + 0.5f, a = span(p, -0.5f, 0.5f);
        float speed = b->size * span(p, 3.0f, 15.0f);
        float ux = dx / d, uy = dy / d;
        m->vx[i] = (ux * cosf(a) - uy * sinf(a)) * speed;
        m->vy[i] = (ux * sinf(a) + uy * cosf(a)) * speed - b->size * 2.0f;
        m->loose[i] = span(p, 1.2f, 2.5f);
        m->grip[i] = 0.0f;
    }
    for (int i = 0; i < p->inner_count; i++) {
        const inner_t *c = &p->inner[i];
        const lobe_t *in = &p->lobes[c->lobe];
        drop_letter(p, c->code, in->x + c->x, in->y + c->y, 0.0f);
        letter_t *out = &p->letters[p->letter_count - 1];
        out->vx = c->x * 7.0f + span(p, -1.0f, 1.0f) * b->size;
        out->vy = c->y * 7.0f - b->size * 4.0f;
        out->drawn_in = true;
    }
    p->inner_count = 0;
    b->ghost = 2.7f;
    b->vx = b->vy = 0.0f;
    b->love = 0.0f;
    p->pokes = 0;
    p->bursts++;
    ld_screen_haptic(s, 45, 230, 2);
}

static void poke(pet_t *p, ld_screen_t *s, int l, float fx, float fy) {
    lobe_t *b = &p->lobes[l];
    motes_t *m = &p->m;
    p->pokes = p->t - p->pokes_at < 0.75f ? p->pokes + 1 : 1;
    p->pokes_at = p->t;
    if (p->pokes >= 4 && !p->lobes[1].on) {
        burst(p, s, l, fx, fy);
        return;
    }
    float reach = b->size * 0.62f;
    for (int i = b->first; i < b->first + b->count; i++) {
        float dx = m->x[i] - fx, dy = m->y[i] - fy, d2 = dx * dx + dy * dy;
        float w = 1.0f / (1.0f + d2 * d2 / (reach * reach * reach * reach));
        float inv = b->size * (5.0f + 1.6f * (float)p->pokes) * w / (sqrtf(d2) + 1.0f);
        m->vx[i] += dx * inv;
        m->vy[i] += dy * inv;
    }
    b->squint = 0.28f;
    b->qv -= 1.6f;
    b->sway_v += (b->x - fx) / b->size * 9.0f;
    ld_screen_haptic(s, 12, 120 + 30 * p->pokes, 1);
}

static void divide(pet_t *p, ld_screen_t *s) {
    lobe_t *a = &p->lobes[0], *b = &p->lobes[1];
    int n = a->count;
    for (int i = 0; i < n; i++) p->scratch[i] = mote_get(&p->m, a->first + i);
    qsort(p->scratch, (size_t)n, sizeof(mote_t), by_x);
    for (int i = 0; i < n; i++) mote_put(&p->m, i, &p->scratch[i]);
    float size = a->size * 0.7071f;
    touch_t *left = NULL, *right = NULL;
    for (int k = 0; k < MAX_TOUCH; k++) {
        touch_t *f = &p->touches[k];
        if (!f->on || f->air) continue;
        if (!left) left = f;
        else if (f->x < left->x) {
            right = left;
            left = f;
        } else right = f;
    }
    *b = *a;
    a->size = b->size = size;
    a->first = 0;
    a->count = n / 2;
    b->first = n / 2;
    b->count = n - n / 2;
    b->on = true;
    a->love = b->love = 0.0f;
    for (int l = 0; l < 2; l++) {
        lobe_t *h = &p->lobes[l];
        float x = 0.0f, y = 0.0f;
        for (int i = h->first; i < h->first + h->count; i++) {
            x += p->m.x[i];
            y += p->m.y[i];
        }
        h->x = x / (float)h->count;
        h->y = y / (float)h->count;
        h->eye_x[l] = h->x;
        h->eye_y[l] = h->y;
    }
    a->grounded = b->grounded = false;
    if (left) {
        left->lobe = 0;
        left->ax = left->ay = 0.0f;
    }
    if (right) {
        right->lobe = 1;
        right->ax = right->ay = 0.0f;
    }
    a->squint = b->squint = 0.35f;
    for (int i = 0; i < p->inner_count; i++) {
        inner_t *c = &p->inner[i];
        c->lobe = c->x > 0.0f;
        c->x += c->lobe ? -size * 0.6f : size * 0.6f;
    }
    p->split_age = 0.0f;
    p->splits++;
    refit(p);
    ld_screen_haptic(s, 40, 220, 2);
}

static void unite(pet_t *p, ld_screen_t *s) {
    lobe_t *a = &p->lobes[0], *b = &p->lobes[1];
    for (int i = b->first; i < b->first + b->count; i++) {
        p->m.hx[i] += b->x - a->x;
        p->m.hy[i] += b->y - a->y;
    }
    a->x = (a->x + b->x) * 0.5f;
    a->y = fminf(a->y, b->y);
    a->vx = (a->vx + b->vx) * 0.3f;
    a->size = grown(p);
    a->count += b->count;
    a->first = 0;
    a->grounded = false;
    a->qv = 5.0f;
    a->love = 1.0f;
    b->on = false;
    b->count = 0;
    for (int k = 0; k < MAX_TOUCH; k++) p->touches[k].lobe = 0;
    for (int i = 0; i < p->inner_count; i++) p->inner[i].lobe = 0;
    p->merges++;
    refit(p);
    ld_screen_haptic(s, 30, 180, 3);
}

static int hit_lobe(const pet_t *p, float x, float y) {
    int best = -1;
    float near = 1.0f;
    for (int l = 0; l < 2; l++) {
        const lobe_t *b = &p->lobes[l];
        if (!b->on || b->ghost > 0.0f) continue;
        float d = hypotf(x - b->x, y - b->y) / (b->size * 1.12f + 3.0f);
        if (d < near) {
            near = d;
            best = l;
        }
    }
    return best;
}

static void slash(pet_t *p, const touch_t *f, float dt) {
    float speed = hypotf(f->vx, f->vy);
    if (speed < p->full * 5.0f) return;
    motes_t *m = &p->m;
    float reach = p->full * 0.34f, r2 = reach * reach;
    float px = f->x - f->vx * dt, py = f->y - f->vy * dt;
    float lx = f->x - px, ly = f->y - py, len2 = lx * lx + ly * ly + 1e-3f;
    bool tear = speed > p->full * 11.0f;
    for (int i = 0; i < m->count; i++) {
        float u = clampf(((m->x[i] - px) * lx + (m->y[i] - py) * ly) / len2, 0.0f, 1.0f);
        float dx = m->x[i] - px - lx * u, dy = m->y[i] - py - ly * u, d2 = dx * dx + dy * dy;
        if (d2 > r2) continue;
        float w = 1.0f - d2 / r2;
        m->vx[i] += f->vx * w * 0.35f;
        m->vy[i] += f->vy * w * 0.35f;
        if (tear && rnd(p) < w * 0.5f) {
            m->loose[i] = span(p, 0.4f, 1.3f);
            m->grip[i] = 0.0f;
        }
    }
}

static void wake(pet_t *p, lobe_t *b) {
    if (p->sleep > 0.5f) {
        b->qv += 5.0f;
        b->squint = 0.2f;
    }
    p->idle = 0.0f;
    p->sleep = 0.0f;
}

static void handle_touch(pet_t *p, ld_screen_t *s, float dt) {
    for (int k = 0; k < MAX_TOUCH; k++) p->touches[k].seen = false;
    for (size_t i = 0; i < s->finger_count; i++) {
        const ld_finger_t *f = &s->fingers[i];
        touch_t *t = NULL;
        for (int k = 0; k < MAX_TOUCH; k++) {
            if (p->touches[k].on && p->touches[k].id == f->id) t = &p->touches[k];
        }
        if (f->down) {
            for (int k = 0; k < MAX_TOUCH && !t; k++) {
                if (!p->touches[k].on) t = &p->touches[k];
            }
            if (!t) continue;
            int l = hit_lobe(p, f->x, f->y);
            *t = (touch_t){ .id = f->id, .lobe = l, .on = true, .air = l < 0, .x = f->x, .y = f->y };
            if (l >= 0) {
                t->ax = f->x - p->lobes[l].x;
                t->ay = f->y - p->lobes[l].y;
                poke(p, s, l, f->x, f->y);
            }
            wake(p, &p->lobes[l < 0 ? 0 : l]);
        }
        if (!t) continue;
        t->seen = true;
        float mx = f->x - t->x, my = f->y - t->y, move = hypotf(mx, my);
        t->vx = mixf(t->vx, mx / dt, 0.6f);
        t->vy = mixf(t->vy, my / dt, 0.6f);
        t->x = f->x;
        t->y = f->y;
        t->travel += move;
        t->age += dt;
        p->idle = 0.0f;
        if (t->air) {
            slash(p, t, dt);
        } else {
            lobe_t *b = &p->lobes[t->lobe];
            float off = hypotf(t->x - b->x - t->ax, t->y - b->y - t->ay);
            if (!p->lobes[1].on && off < b->size * 0.75f && t->travel > b->size * 0.4f) {
                b->love = clampf(b->love + move / b->size * 0.22f, 0.0f, 1.3f);
            }
        }
        if (f->up) {
            if (t->air && !f->cancelled && t->age < 0.28f && t->travel < 6.0f && p->letter_count < 40) {
                for (int k = 0; k < 3; k++) {
                    uint32_t c;
                    do {
                        c = (uint8_t)SNACK[p->snack];
                        p->snack = (p->snack + 1) % (int)(sizeof SNACK - 1);
                    } while (c == ' ');
                    float gap = 5.0f * (float)letter_scale(p);
                    drop_letter(p, c, clampf(t->x + gap * (float)(k - 1), 3.0f, (float)p->w - 3.0f), t->y, 0.0f);
                }
            }
            t->on = false;
        }
    }
    for (int k = 0; k < MAX_TOUCH; k++) {
        if (p->touches[k].on && !p->touches[k].seen) p->touches[k].on = false;
    }
    if (!p->lobes[1].on && p->lobes[0].ghost <= 0.0f) {
        touch_t *a = NULL;
        for (int k = 0; k < MAX_TOUCH; k++) {
            touch_t *f = &p->touches[k];
            if (!f->on || f->air) continue;
            if (!a) a = f;
            else if (fabsf(f->x - a->x) > p->lobes[0].size * 2.0f) {
                divide(p, s);
                break;
            }
        }
    }
}

static void handle_keys(pet_t *p, ld_screen_t *s) {
    for (size_t i = 0; i < s->key_count; i++) {
        const char *k = s->keys[i];
        uint8_t c = (uint8_t)k[0];
        if (c <= 32 || (c < 128 && k[1])) continue;
        uint32_t code = c;
        if (c >= 0xc0) {
            int n = c >= 0xf0 ? 4 : c >= 0xe0 ? 3 : 2;
            code = c & (0xffu >> (n + 1));
            for (int j = 1; j < n && k[j]; j++) code = code << 6 | ((uint8_t)k[j] & 0x3fu);
        }
        wake(p, &p->lobes[0]);
        drop_letter(p, code, clampf(p->lobes[0].x + span(p, -1.2f, 1.2f) * p->full, 4.0f, (float)p->w - 4.0f), -3.0f, p->full);
    }
}

static void step_inner(pet_t *p, float dt) {
    float hurry = 1.0f + (float)p->inner_count / 14.0f;
    for (int i = 0; i < p->inner_count;) {
        inner_t *c = &p->inner[i];
        const lobe_t *b = &p->lobes[c->lobe];
        float R = b->size, tip, r = shape(c->x / R, c->y / R, &tip);
        float a = p->t * 1.1f + (float)(c->code % 7u);
        c->vx += ((c->goal_x * R - c->x) * 5.0f + cosf(a) * R * 0.4f - c->vx * 3.4f - b->vx * 0.25f) * dt;
        c->vy += ((c->goal_y * R - c->y) * 5.0f + sinf(a * 0.8f) * R * 0.4f - c->vy * 3.4f - b->vy * 0.15f) * dt;
        if (r > 0.70f) {
            float push = (r - 0.70f) * 26.0f * dt;
            c->vx -= c->x * push * 4.0f;
            c->vy -= c->y * push * 4.0f;
        }
        c->x += c->vx * dt;
        c->y += c->vy * dt;
        c->left -= dt * hurry;
        if (c->left <= 0.0f) {
            *c = p->inner[--p->inner_count];
            continue;
        }
        i++;
    }
}

static void swallow(pet_t *p, ld_screen_t *s, const letter_t *c) {
    lobe_t *b = &p->lobes[0];
    motes_t *m = &p->m;
    digest(p, c->code, c->code >= 0x800 ? 3 : c->code >= 0x80 ? 2 : 1);
    p->meal += 1.0f;
    if (p->inner_count >= MAX_INNER) {
        p->inner[0] = p->inner[--p->inner_count];
    }
    float turn = span(p, 0.0f, 2.0f * PI_F), far = span(p, 0.45f, 0.72f);
    p->inner[p->inner_count++] = (inner_t){
        .goal_x = cosf(turn) * far * 1.05f, .goal_y = sinf(turn) * far * (sinf(turn) > 0.0f ? 0.62f : 0.90f),
        .x = c->x - b->x, .y = c->y - b->y, .vx = c->vx * 0.35f, .vy = c->vy * 0.35f,
        .left = span(p, 1.4f, 3.0f), .code = c->code, .tone = c->tone,
    };
    float r2 = b->size * b->size * 0.07f;
    for (int i = b->first; i < b->first + b->count; i++) {
        float dx = m->x[i] - c->x, dy = m->y[i] - c->y, w = 1.0f - (dx * dx + dy * dy) / r2;
        if (w > 0.0f) {
            m->vx[i] += c->vx * w * 0.09f;
            m->vy[i] += c->vy * w * 0.09f;
        }
    }
    b->qv -= 0.012f;
    if (p->t - p->gulp_haptic > 0.11f) {
        ld_screen_haptic(s, 7, 70, 1);
        p->gulp_haptic = p->t;
    }
}

static void greet(pet_t *p, float dt) {
    static const char HELLO[] = "HELLO, WORLD";
    if (p->hello <= 0.0f) return;
    if (p->eaten > 0 || p->queue_len > 0 || p->letter_count > 0) p->hello = 0.0f;
    float before = p->hello;
    p->hello = fmaxf(0.0f, p->hello - dt);
    if (before <= 0.0f || p->hello > 0.0f) return;
    float gap = 4.0f * (float)letter_scale(p), n = (float)(sizeof HELLO - 1);
    for (int i = 0; HELLO[i]; i++) {
        if (HELLO[i] != ' ') drop_letter(p, (uint8_t)HELLO[i], p->lobes[0].x + ((float)i - (n - 1.0f) * 0.5f) * gap, -gap, p->full);
    }
}

static void step_food(pet_t *p, ld_screen_t *s, float dt) {
    greet(p, dt);
    lobe_t *b = &p->lobes[0];
    bool ready = b->ghost <= 0.0f && !p->lobes[1].on;
    int k = letter_scale(p);
    float speed = p->full * (1.5f + 2.5f * clampf((float)p->queue_len / 1500.0f, 0.0f, 1.0f));
    if (p->queue_len > 0) p->idle = 0.0f;
    if (p->queue_len > 0 && ready) {
        p->scroll += speed * dt;
        if (p->scroll >= 7.0f * (float)k) {
            p->scroll = fminf(p->scroll - 7.0f * (float)k, 7.0f * (float)k);
            serve_line(p, speed, p->scroll);
        }
    }
    float near = 1e9f, sx = powf(b->q, -0.8f);
    for (int i = 0; i < p->letter_count;) {
        letter_t *c = &p->letters[i];
        float mx = b->x + c->aim * b->size, my = b->y - b->size * 0.45f;
        float dx = mx - c->x, dy = my - c->y, d = hypotf(dx, dy) + 0.01f;
        if (ready && (d < b->size * 1.9f || c->drawn_in || dy < b->size * 0.6f)) {
            c->drawn_in = true;
            float pull = b->size * (4.5f + 3.0f * clampf(1.6f - d / b->size, 0.0f, 1.0f));
            float blend = clampf(dt * 7.0f, 0.0f, 1.0f);
            float arch = clampf(dy < b->size * 0.4f ? 0.9f : 0.0f, 0.0f, 0.9f) * clampf(fabsf(dx) / b->size - 0.5f, 0.0f, 1.0f);
            c->vx = mixf(c->vx, dx / d * pull, blend);
            c->vy = mixf(c->vy, (dy / d - arch) * pull, blend);
        } else if (ready) {
            c->vy = p->queue_len > 0 || c->vy >= speed ? speed : mixf(c->vy, speed, clampf(dt * 3.0f, 0.0f, 1.0f));
        } else {
            c->vx = c->vx * expf(-2.6f * dt) + cosf(p->t * 2.0f + c->y) * p->full * 0.2f * dt;
            c->vy = c->vy * expf(-2.6f * dt) + sinf(p->t * 3.0f + c->x) * p->full * 0.3f * dt;
        }
        c->x = clampf(c->x + c->vx * dt, 2.0f, (float)p->w - 2.0f);
        c->y = fminf(c->y + c->vy * dt, p->floor - 3.0f * (float)k);
        near = fminf(near, d);
        float tip;
        if (ready && shape((c->x - b->x) / (b->size * sx), (c->y - b->y) / (b->size * b->q), &tip) < 0.90f) {
            swallow(p, s, c);
            p->letters[i] = p->letters[--p->letter_count];
            continue;
        }
        i++;
    }
    float open = near < b->size * 2.2f ? 0.7f + 0.3f * sinf(p->t * 15.0f) : 0.0f;
    p->mouth = mixf(p->mouth, open, clampf(dt * 14.0f, 0.0f, 1.0f));
    if (p->letter_count == 0 && p->queue_len == 0 && p->meal > 0.0f && p->inner_count == 0) {
        if (p->meal >= 24.0f) {
            for (int i = 0; i < 34; i++) {
                float a = (float)i / 34.0f * 2.0f * PI_F;
                spark(p, b->x, b->y - b->size * 0.9f, cosf(a) * b->size * 2.4f, sinf(a) * b->size * 1.1f - b->size * 1.6f, 0.6f, p->ramp[i % 4 + 1][46], 0);
            }
            b->qv += 4.5f;
            ld_screen_haptic(s, 30, 150, 3);
        }
        b->love = fmaxf(b->love, 0.9f);
        p->meal = 0.0f;
    }
    float size = grown(p);
    if (ready && size - b->size > 0.5f) {
        b->size = size;
        refit(p);
        b->qv += 1.2f;
    }
}

static bool lure(const pet_t *p, const lobe_t *b, float *x, float *y) {
    for (int k = 0; k < MAX_TOUCH; k++) {
        const touch_t *f = &p->touches[k];
        if (f->on && (f->air || &p->lobes[f->lobe] == b)) {
            *x = f->x;
            *y = f->y;
            return true;
        }
    }
    return false;
}

static void hop(pet_t *p, lobe_t *b, float to) {
    if (!b->grounded || b->crouch > 0.0f || b->rest > 0.0f) return;
    b->crouch = 0.13f;
    b->hop_x = clampf(to - b->x, -b->size * 1.7f, b->size * 1.7f);
    p->hops++;
}

static void step_lobe(pet_t *p, ld_screen_t *s, int l, float dt) {
    lobe_t *b = &p->lobes[l];
    lobe_t *other = &p->lobes[1 - l];
    float g = b->size * 34.0f;
    float want_q = 1.0f + 0.022f * sinf(p->t * 2.6f + (float)l);
    float tx = 0.0f, ty = 0.0f;
    bool held = false, seen = false;
    b->rest = fmaxf(0.0f, b->rest - dt);
    b->squint = fmaxf(0.0f, b->squint - dt);
    b->dizzy = fmaxf(0.0f, b->dizzy - dt);
    b->love = fmaxf(0.0f, b->love - dt * 0.35f);

    if (b->ghost > 0.0f) {
        b->ghost -= dt;
        if (b->ghost <= 0.0f) {
            b->grounded = false;
            b->qv = 4.0f;
            b->dizzy = 0.0f;
        }
        b->look_x = mixf(b->look_x, sinf(p->t * 5.5f) * 0.95f, clampf(dt * 14.0f, 0.0f, 1.0f));
        b->look_y = mixf(b->look_y, cosf(p->t * 2.1f) * 0.5f, clampf(dt * 8.0f, 0.0f, 1.0f));
        return;
    }

    float fx = 0.0f, fy = 0.0f;
    for (int k = 0; k < MAX_TOUCH; k++) {
        const touch_t *f = &p->touches[k];
        if (!f->on || f->air || f->lobe != l) continue;
        float dx = f->x - b->x - f->ax, dy = f->y - b->y - f->ay, d = hypotf(dx, dy);
        float slack = b->size * 0.55f;
        if (d > slack) {
            float pull = (d - slack) / d;
            fx += dx * pull * 230.0f;
            fy += dy * pull * 230.0f;
            held = true;
        }
    }
    if (held) {
        b->vx += fx * dt;
        b->vy += fy * dt;
        b->vx *= expf(-13.0f * dt);
        b->vy *= expf(-13.0f * dt);
        if (b->vy < 0.0f || b->y + foot(b) < p->floor - 1.0f) b->grounded = false;
        want_q = 1.12f;
        b->crouch = 0.0f;
    }

    if (lure(p, b, &tx, &ty)) {
        seen = true;
        if (!held && fabsf(tx - b->x) > b->size * 1.25f) hop(p, b, tx);
    } else if (l == 0 && p->letter_count > 0) {
        const letter_t *low = &p->letters[0];
        for (int i = 1; i < p->letter_count; i++) {
            if (p->letters[i].y > low->y) low = &p->letters[i];
        }
        tx = low->x;
        ty = low->y;
        seen = true;
        if (p->letter_count < 40 && fabsf(tx - b->x) > b->size * 2.0f) hop(p, b, tx);
    } else if (other->on) {
        tx = other->x;
        ty = other->y;
        seen = true;
        if (p->split_age > 0.9f) hop(p, b, b->x + (other->x > b->x ? 1.0f : -1.0f) * b->size * 1.65f);
    }

    float lx = p->glance_x, ly = p->glance_y;
    if (seen) {
        float dx = tx - b->x, dy = ty - b->y, d = hypotf(dx, dy) + b->size * 0.6f;
        lx = clampf(dx / d * 1.25f, -1.0f, 1.0f);
        ly = clampf(dy / d * 1.25f, -1.0f, 1.0f);
    }
    if (p->sleep > 0.0f) {
        want_q = mixf(want_q, 0.68f + 0.045f * sinf(p->t * 1.5f), p->sleep);
        lx *= 1.0f - p->sleep;
        ly = mixf(ly, 0.6f, p->sleep);
    }
    float turn = clampf(dt * 11.0f, 0.0f, 1.0f);
    b->look_x = mixf(b->look_x, lx, turn);
    b->look_y = mixf(b->look_y, ly, turn);

    if (b->crouch > 0.0f) {
        want_q = 0.70f;
        b->crouch -= dt;
        if (b->crouch <= 0.0f && b->grounded) {
            b->grounded = false;
            float rise = b->size * 9.5f;
            b->vy = -rise;
            b->vx = b->hop_x / (2.0f * rise / g);
            b->qv += 4.5f;
        }
    }

    b->qv += ((want_q - b->q) * 210.0f - b->qv * 9.0f) * dt;
    b->q = clampf(b->q + b->qv * dt, 0.55f, 1.45f);
    float drift = clampf(-b->vx / b->size * 0.09f, -0.9f, 0.9f) - b->look_x * 0.10f;
    b->sway_v += ((drift - b->sway) * 120.0f - b->sway_v * 5.0f) * dt;
    b->sway = clampf(b->sway + b->sway_v * dt, -1.3f, 1.3f);
    b->droop = mixf(b->droop, clampf(p->sleep + 0.5f * clampf(b->love, 0.0f, 1.0f), 0.0f, 1.0f), clampf(dt * 5.0f, 0.0f, 1.0f));

    if (!b->grounded) {
        b->vy += g * dt * (held ? 0.35f : 1.0f);
        b->x += b->vx * dt;
        b->y += b->vy * dt;
        if (b->y + foot(b) >= p->floor && b->vy >= 0.0f) {
            float hit = b->vy / b->size;
            b->y = p->floor - foot(b);
            b->qv -= clampf(hit * 0.55f, 0.0f, 9.0f);
            b->vx *= 0.15f;
            b->vy = 0.0f;
            b->grounded = true;
            b->rest = 0.22f;
            if (hit > 14.0f) {
                b->squint = 0.35f;
                ld_screen_haptic(s, 22, 170, 2);
            } else if (hit > 5.0f) {
                ld_screen_haptic(s, 8, 80, 1);
            }
        }
    } else {
        b->y = p->floor - foot(b);
        b->x += b->vx * dt;
        b->vx *= expf(-9.0f * dt);
    }
    float wall = b->size * 0.92f;
    if (b->x < wall || b->x > (float)p->w - wall) {
        float hit = fabsf(b->vx) / b->size;
        b->x = clampf(b->x, wall, fmaxf(wall, (float)p->w - wall));
        if (hit > 6.0f) {
            b->qv += clampf(hit * 0.4f, 0.0f, 7.0f);
            b->squint = 0.3f;
            ld_screen_haptic(s, 16, 150, 1);
        }
        b->vx *= -0.35f;
    }
    if (b->y < b->size) {
        b->y = b->size;
        b->vy = fmaxf(b->vy, 0.0f);
    }

    if (b->love > 0.45f && p->t - p->purr_haptic > 0.24f && lure(p, b, &tx, &ty)) {
        p->purr_haptic = p->t;
        ld_screen_haptic(s, 30, 74, 4);
        spark(p, b->x + span(p, -0.6f, 0.6f) * b->size, b->y - b->size * 0.8f, span(p, -6.0f, 6.0f), -b->size * 0.9f, 0.9f, p->ramp[6][44], 0);
    }
}

static void step_motes(pet_t *p, int l, float dt) {
    const lobe_t *b = &p->lobes[l];
    motes_t *m = &p->m;
    const float sy = b->q, sx = powf(b->q, -0.8f), size = b->size, inv = 1.0f / size;
    const float bx = b->x, by = b->y, bvx = b->vx * 0.75f, bvy = b->vy * 0.75f;
    const float tip_x = b->sway * size * 0.42f, tip_y = (0.16f * b->droop + 0.10f * b->sway * b->sway) * size;
    const float purr = b->love > 0.35f ? size * 0.012f : 0.0f, wave = p->t * 30.0f;
    const float ground = p->floor - 0.5f, right = (float)p->w - 0.51f;
    const float ghost = b->ghost > 0.0f ? 1.0f : 0.0f;
    float gx[MAX_TOUCH], gy[MAX_TOUCH], px[MAX_TOUCH], py[MAX_TOUCH];
    int grabs = 0;
    for (int k = 0; k < MAX_TOUCH; k++) {
        const touch_t *f = &p->touches[k];
        if (!f->on || f->air || f->lobe != l) continue;
        gx[grabs] = f->ax;
        gy[grabs] = f->ay;
        px[grabs] = f->x - bx - f->ax;
        py[grabs] = f->y - by - f->ay;
        grabs++;
    }
    const float reach = 1.0f / (size * size * 0.95f);
    for (int i = b->first; i < b->first + b->count; i++) {
        float hx = m->hx[i], hy = m->hy[i];
        float tx = hx * sx + purr * sinf(wave + hy * inv * 9.0f), ty = hy * sy, limp = m->tip[i];
        for (int k = 0; k < grabs; k++) {
            float dx = hx - gx[k], dy = hy - gy[k];
            float w = fmaxf(0.0f, 1.0f - (dx * dx + dy * dy) * reach);
            w *= w;
            tx += px[k] * w;
            ty += py[k] * w;
            limp *= 1.0f - w;
        }
        tx += limp * tip_x;
        ty += limp * tip_y;
        float x = m->x[i], y = m->y[i], vx = m->vx[i], vy = m->vy[i];
        if (m->loose[i] > 0.0f) {
            float a = p->t * 0.9f + m->phase[i] + (x + y) * 0.03f;
            float drag = expf(-2.3f * dt);
            vx = vx * drag + cosf(a) * size * 2.2f * dt;
            vy = vy * drag + sinf(a) * size * 2.2f * dt;
            m->loose[i] -= dt;
        } else {
            float grip = m->grip[i] = fminf(1.0f, m->grip[i] + dt * 0.9f * (1.0f - 0.6f * ghost));
            float k = 330.0f * m->stiff[i] * grip * grip + 3.0f;
            float c = 1.05f * sqrtf(k);
            vx += ((bx + tx - x) * k - (vx - bvx * grip) * c) * dt;
            vy += ((by + ty - y) * k - (vy - bvy * grip) * c) * dt;
        }
        x += vx * dt;
        y += vy * dt;
        if (y > ground) {
            y = ground;
            vy = vy > 0.0f ? -vy * 0.2f : vy;
        }
        if (x < 0.5f || x > right) {
            x = clampf(x, 0.5f, right);
            vx *= -0.4f;
        }
        if (y < 0.5f) {
            y = 0.5f;
            vy *= -0.4f;
        }
        m->x[i] = x;
        m->y[i] = y;
        m->vx[i] = vx;
        m->vy[i] = vy;
    }
}

static void step_mind(pet_t *p, float dt) {
    p->idle += dt;
    p->split_age += dt;
    float to = p->idle > SLEEP_AFTER && !p->lobes[1].on && p->lobes[0].ghost <= 0.0f ? 1.0f : 0.0f;
    if (to > 0.5f && p->sleep <= 0.0f) p->naps++;
    p->sleep = clampf(p->sleep + (to > p->sleep ? 0.45f : -4.0f) * dt, 0.0f, 1.0f);
    p->glance -= dt;
    if (p->glance <= 0.0f) {
        bool rest = rnd(p) < 0.45f;
        p->glance = span(p, 0.7f, 2.6f);
        p->glance_x = rest ? 0.0f : span(p, -0.9f, 0.9f);
        p->glance_y = rest ? 0.0f : span(p, -0.6f, 0.4f);
    }
    p->blink_at -= dt;
    if (p->blink_at <= 0.0f) {
        p->blink = 0.16f;
        p->blink_at = rnd(p) < 0.2f ? 0.3f : span(p, 1.8f, 4.6f);
    }
    p->blink = fmaxf(0.0f, p->blink - dt);
    p->wander -= dt;
    if (p->wander <= 0.0f) {
        p->wander = span(p, 3.5f, 8.0f);
        if (p->sleep <= 0.0f && p->idle > 3.0f && !p->lobes[1].on) {
            float edge = p->full * 1.2f;
            hop(p, &p->lobes[0], span(p, edge, fmaxf(edge, (float)p->w - edge)));
        }
    }
    if (p->sleep > 0.95f) {
        p->murmur -= dt;
        if (p->murmur <= 0.0f) {
            const lobe_t *b = &p->lobes[0];
            uint32_t code = p->memory_len ? p->memory[(int)(rnd(p) * 0.9999f * (float)p->memory_len)] : 'z';
            p->murmur = span(p, 0.7f, 1.4f);
            spark(p, b->x + b->size * 0.35f, b->y - b->size * 0.55f, b->size * 0.22f, -b->size * 0.42f, 2.6f, p->ramp[tone_of(code)][42], code);
        }
    }
}

static void put(ld_screen_t *s, int x, int y, rgb_t c, float k) {
    if (x < 0 || y < 0 || x >= s->width || y >= s->height) return;
    float *d = s->px + ((size_t)y * (size_t)s->width + (size_t)x) * 3u;
    d[0] = c.r * k;
    d[1] = c.g * k;
    d[2] = c.b * k;
}

static void draw_glyph(ld_screen_t *s, uint32_t code, float cx, float cy, int k, rgb_t c, float opacity, float keep) {
    int cols = 3;
    uint32_t bits;
    if (code >= 128) {
        uint32_t h = code * 2654435761u;
        cols = 5;
        bits = (h >> 7 & 0x1ffffffu) | 0x0e00000u | 0x0001000u | 0x000000eu;
    } else {
        if (code >= 'a' && code <= 'z') code -= 32;
        else if (code == '{') code = '(';
        else if (code == '}') code = ')';
        else if (code == '|') code = '!';
        else if (code == '~' || code == '`') code = '-';
        bits = code >= 32 && code < 96 ? GLYPHS[code - 32] : 0;
    }
    int x0 = (int)floorf(cx - (float)(cols * k) * 0.5f + 0.5f), y0 = (int)floorf(cy - 2.5f * (float)k + 0.5f);
    for (int j = 0; j < 5 * k; j++) {
        for (int i = 0; i < cols * k; i++) {
            if (keep < 1.0f && (float)((uint32_t)(i * 7 + j * 13 + 5) * 2654435761u >> 24) / 255.0f > keep) continue;
            if (!(bits >> ((4 - j / k) * cols + cols - 1 - i / k) & 1u)) continue;
            int x = x0 + i, y = y0 + j;
            if (x < 0 || y < 0 || x >= s->width || y >= s->height) continue;
            float *d = s->px + ((size_t)y * (size_t)s->width + (size_t)x) * 3u;
            d[0] = mixf(d[0], c.r, opacity);
            d[1] = mixf(d[1], c.g, opacity);
            d[2] = mixf(d[2], c.b, opacity);
        }
    }
}

static void draw_glow(pet_t *p, ld_screen_t *s, const lobe_t *b) {
    rgb_t c = p->tint;
    float lift = clampf(1.0f - (p->floor - b->y - foot(b)) / (b->size * 2.0f), 0.15f, 1.0f);
    float wide = b->size * (1.9f - 0.5f * lift), deep = b->size * 0.46f;
    float gain = (b->ghost > 0.0f ? 0.03f : 0.30f * lift) * (1.0f - 0.6f * p->sleep);
    for (int y = (int)p->floor; y < p->h; y++) {
        float v = 1.0f - ((float)y - p->floor + 0.5f) / deep;
        if (v <= 0.0f) break;
        for (int x = (int)(b->x - wide); x <= (int)(b->x + wide); x++) {
            float u = ((float)x + 0.5f - b->x) / wide;
            float k = 1.0f - u * u;
            if (k <= 0.0f) continue;
            put(s, x, y, c, gain * k * k * v * v);
        }
    }
}

static void draw_motes(pet_t *p, const lobe_t *b) {
    const motes_t *m = &p->m;
    const int w = p->w;
    float lx = -0.56f, ly = -0.68f, tx, ty, hot = 0.0f;
    if (lure(p, b, &tx, &ty)) {
        float dx = tx - b->x, dy = ty - b->y, inv = 0.88f / (hypotf(dx, dy) + b->size * 0.5f);
        lx = mixf(lx, dx * inv, 0.5f);
        ly = mixf(ly, dy * inv, 0.5f);
        hot = 0.30f;
    } else {
        tx = ty = -1e6f;
    }
    const float warm = clampf(b->love, 0.0f, 1.0f) * 0.10f, dim = 1.0f - NIGHT * p->sleep;
    const float heat = 1.0f / (b->size * b->size * 0.20f);
    const rgb_t tint = p->tint;
    const rgb_t shadow = { 42.0f + 0.17f * tint.r, 10.0f + 0.18f * tint.g, 80.0f + 0.22f * tint.b };
    const rgb_t light = { 248, 250, 255 };
    const rgb_t caustic = blend((rgb_t){ 74, 241, 255 }, (rgb_t){ 255, 181, 79 }, tint.r / 255.0f);
    const float shimmer = 0.012f * sinf(p->t * 1.7f);
    const float gl = 1.0f / (hypotf(lx, ly) + 1e-3f), ux = lx * gl, uy = ly * gl;
    for (int i = b->first; i < b->first + b->count; i++) {
        float nx = m->nx[i], ny = m->ny[i], edge = m->edge[i], free = 1.0f - m->grip[i];
        float face = nx * ux + ny * uy, r2 = edge * edge;
        float rim = r2 * r2 * r2;
        float base = fmaxf(0.0f, ny * 0.88f + nx * 0.24f);
        float u = 0.32f + 0.18f * r2 + 0.34f * fmaxf(0.0f, face) + 0.19f * base;
        u += warm + shimmer * ny;
        float dx = m->x[i] - tx, dy = m->y[i] - ty;
        u += hot * fmaxf(0.0f, 1.0f - (dx * dx + dy * dy) * heat);
        float glow = rim * rim * (0.36f + 0.21f * face) + 0.16f * fmaxf(0.0f, face) * r2;
        float pool = base * base * (1.0f - 0.82f * rim);
        rgb_t c = blend(shadow, tint, clampf(u * 1.52f, 0.0f, 1.0f));
        c = blend(c, caustic, pool);
        c = blend(c, light, glow);
        if (free > 0.0f) {
            float flicker = 0.5f + 0.5f * sinf(p->t * 6.0f + m->phase[i]);
            c = blend(c, blend(tint, light, flicker * 0.72f), free);
        }
        size_t at = (size_t)(int)m->y[i] * (size_t)w + (size_t)(int)m->x[i];
        float r = c.r * dim, g = c.g * dim, bl = c.b * dim;
        float *d = p->lit + at * 3u;
        bool held = p->cover[at] != 0;
        if (m->grip[i] > 0.85f) p->cover[at] = 2;
        else if (!held) p->cover[at] = 1;
        if (held && d[0] + d[1] + d[2] >= r + g + bl) continue;
        d[0] = r;
        d[1] = g;
        d[2] = bl;
    }
}

static void bridge(pet_t *p, int start, int step, int count, int gap) {
    int last = -1;
    for (int i = 0; i < count; i++) {
        if (p->cover[start + i * step] < 2) continue;
        int hole = i - last - 1;
        if (last >= 0 && hole > 0 && hole <= gap) {
            const float *a = p->lit + (size_t)(start + last * step) * 3u, *b = p->lit + (size_t)(start + i * step) * 3u;
            for (int k = 1; k <= hole; k++) {
                int at = start + (last + k) * step;
                if (p->cover[at]) continue;
                float u = (float)k / (float)(hole + 1);
                float *d = p->lit + (size_t)at * 3u;
                for (int c = 0; c < 3; c++) d[c] = mixf(a[c], b[c], u);
                p->cover[at] = 3;
            }
        }
        last = i;
    }
}

static void lay_motes(pet_t *p, ld_screen_t *s) {
    const int w = p->w, h = p->h, gap = (int)fmaxf(1.0f, p->full * 0.16f);
    for (int x = 0; x < w; x++) bridge(p, x, w, h, gap);
    for (int y = 0; y < h; y++) bridge(p, y * w, 1, w, gap);
    for (int x = 0; x < w; x++) bridge(p, x, w, h, gap);
    for (size_t at = 0; at < (size_t)w * (size_t)h; at++) {
        if (p->cover[at]) memcpy(s->px + at * 3u, p->lit + at * 3u, 3u * sizeof(float));
    }
}

static void draw_gloss(pet_t *p, ld_screen_t *s, const lobe_t *b) {
    float lx = -0.56f, ly = -0.68f, tx, ty, R = b->size;
    if (b->ghost > 0.0f) return;
    if (lure(p, b, &tx, &ty)) {
        float dx = tx - b->x, dy = ty - b->y, inv = 0.88f / (hypotf(dx, dy) + R * 0.5f);
        lx = mixf(lx, dx * inv, 0.5f);
        ly = mixf(ly, dy * inv, 0.5f);
    }
    float gl = 1.0f / (hypotf(lx, ly) + 1e-3f), ux = lx * gl, uy = ly * gl;
    float hx = lx * 0.68f * R, hy = ly * 0.88f * R, cx = b->x + hx * powf(b->q, -0.8f), cy = b->y + hy * b->q;
    for (int k = 0; k < MAX_TOUCH; k++) {
        const touch_t *f = &p->touches[k];
        if (!f->on || f->air || &p->lobes[f->lobe] != b) continue;
        float dx = hx - f->ax, dy = hy - f->ay, w = fmaxf(0.0f, 1.0f - (dx * dx + dy * dy) / (R * R * 0.95f));
        cx += (f->x - b->x - f->ax) * w * w;
        cy += (f->y - b->y - f->ay) * w * w;
    }
    float half = 0.21f * R, thin = 0.085f * R;
    for (int y = (int)floorf(cy - half); y <= (int)ceilf(cy + half); y++) {
        for (int x = (int)floorf(cx - half); x <= (int)ceilf(cx + half); x++) {
            if (x < 0 || y < 0 || x >= p->w || y >= p->h || p->cover[y * p->w + x] < 2) continue;
            float qx = (float)x + 0.5f - cx, qy = (float)y + 0.5f - cy;
            float along = (qx * uy - qy * ux) / half, across = (qx * ux + qy * uy) / thin;
            if (along * along + across * across < 1.0f) put(s, x, y, (rgb_t){ 255.0f, 250.0f, 240.0f }, 1.0f - NIGHT * p->sleep);
        }
    }
}

static void draw_inner(pet_t *p, ld_screen_t *s) {
    for (int i = 0; i < p->inner_count; i++) {
        const inner_t *c = &p->inner[i];
        const lobe_t *b = &p->lobes[c->lobe];
        float fade = clampf(c->left * 0.85f, 0.0f, 1.0f);
        float depth = clampf(-c->y / b->size * 1.8f, 0.0f, 1.0f);
        float opacity = (0.08f + 0.34f * depth) * fade * fade / (1.0f + 0.054f * (float)p->inner_count);
        draw_glyph(s, c->code, b->x + c->x * powf(b->q, -0.8f), b->y + c->y * b->q,
                   letter_scale(p), p->ramp[c->tone][56], opacity, 1.0f);
    }
}

static void fill_oval(ld_screen_t *s, float cx, float cy, float rx, float ry, rgb_t c) {
    if (rx < 0.5f) rx = 0.5f;
    if (ry < 0.5f) ry = 0.5f;
    for (int y = (int)floorf(cy - ry); y <= (int)ceilf(cy + ry); y++) {
        for (int x = (int)floorf(cx - rx); x <= (int)ceilf(cx + rx); x++) {
            float u = ((float)x + 0.5f - cx) / rx, v = ((float)y + 0.5f - cy) / ry;
            if (u * u + v * v <= 1.0f) put(s, x, y, c, 1.0f);
        }
    }
}

static void draw_arc(ld_screen_t *s, float cx, float cy, float rx, float rise, float thick, rgb_t c) {
    for (int x = (int)floorf(cx - rx); x <= (int)ceilf(cx + rx); x++) {
        float u = ((float)x + 0.5f - cx) / rx;
        if (u * u > 1.0f) continue;
        float y = cy + rise * (u * u - 0.5f);
        for (int j = (int)floorf(y - thick * 0.5f + 0.5f); j < (int)floorf(y + thick * 0.5f + 0.5f); j++) put(s, x, j, c, 1.0f);
    }
}

static void draw_face(pet_t *p, ld_screen_t *s, int l, float dt) {
    static const rgb_t INK = { 26, 4, 38 }, WHITE = { 255, 252, 246 }, OFF = { 0, 0, 0 }, LID = { 255, 214, 186 };
    lobe_t *b = &p->lobes[l];
    float R = b->size, stretch = b->q;
    bool half = p->lobes[1].on, ghost = b->ghost > 0.0f;
    float fx = b->x + b->look_x * R * 0.25f, fy = b->y - R * (0.06f - b->look_y * 0.15f) * stretch;
    float apart = R * 0.38f * (1.0f - 0.16f * fabsf(b->look_x));
    float big = half ? 1.25f : 1.0f;
    float thick = fmaxf(1.0f, roundf(R * 0.055f));
    for (int e = 0; e < 2; e++) {
        if (half && e != l) continue;
        float want_x = half ? fx : fx + (e ? apart : -apart), want_y = fy;
        if (ghost) {
            want_x += sinf(p->t * 2.3f + (float)e * 2.0f) * R * 0.05f;
            want_y += cosf(p->t * 1.9f + (float)e * 1.4f) * R * 0.07f;
        }
        float k = ghost ? 60.0f : 900.0f, c = ghost ? 5.0f : 42.0f;
        b->eye_vx[e] += ((want_x - b->eye_x[e]) * k - (b->eye_vx[e] - b->vx) * c) * dt;
        b->eye_vy[e] += ((want_y - b->eye_y[e]) * k - (b->eye_vy[e] - b->vy) * c) * dt;
        b->eye_x[e] = clampf(b->eye_x[e] + b->eye_vx[e] * dt, want_x - R * 0.4f, want_x + R * 0.4f);
        b->eye_y[e] = clampf(b->eye_y[e] + b->eye_vy[e] * dt, want_y - R * 0.4f, want_y + R * 0.4f);
        float x = b->eye_x[e], y = b->eye_y[e];
        float side = b->look_x * (e ? 1.0f : -1.0f);
        float rx = R * 0.145f * big * (1.0f - 0.14f * fmaxf(0.0f, side)), ry = R * 0.200f * big;
        if (p->sleep > 0.6f && !ghost) {
            draw_arc(s, x, y + R * 0.08f, rx * 1.15f, -R * 0.10f, thick, LID);
        } else if (b->squint > 0.0f && !ghost) {
            float lean = e ? -1.0f : 1.0f;
            if (half) lean = 0.0f;
            for (int i = 0; i <= (int)(rx * 2.0f); i++) {
                float u = (float)i / (rx * 2.0f);
                float px = x + (u - 0.5f) * rx * 2.0f, py = fabsf(lean > 0.0f ? 1.0f - u : u) * ry * 0.75f;
                for (int j = 0; j < (int)thick; j++) {
                    put(s, (int)px, (int)(y - py * 0.9f) + j, INK, 1.0f);
                    put(s, (int)px, (int)(y + py * 0.9f) + j, INK, 1.0f);
                }
            }
        } else if (b->love > 0.45f && !ghost) {
            draw_arc(s, x, y, rx * 1.25f, R * 0.20f, thick + 1.0f, INK);
        } else {
            float shut = p->blink > 0.0f ? fabsf(p->blink - 0.08f) / 0.08f : 1.0f;
            shut = fminf(shut, 1.0f - 1.3f * p->sleep);
            if (ghost) shut = b->ghost > 2.35f ? 1.0f : shut;
            if (shut < 0.25f) {
                draw_arc(s, x, y, rx, 0.0f, thick, ghost ? WHITE : INK);
                continue;
            }
            fill_oval(s, x, y, rx, ry * shut, WHITE);
            float wide = ghost ? 0.42f : p->mouth > 0.3f ? 0.74f : 0.68f;
            float px = x + b->look_x * rx * 0.38f, py = y + b->look_y * ry * 0.34f;
            fill_oval(s, px, py, rx * wide, fminf(ry * wide * 0.96f, ry * shut), ghost ? OFF : INK);
            if (shut > 0.6f) fill_oval(s, px - rx * 0.24f, py - ry * 0.26f, fmaxf(0.5f, rx * 0.20f), fmaxf(0.5f, rx * 0.22f), WHITE);
        }
    }
    if (ghost || half || p->sleep > 0.6f) return;
    float mx = b->x + b->look_x * R * 0.24f, my = b->y + R * (0.26f + b->look_y * 0.10f) * stretch;
    float joy = clampf(b->love, 0.0f, 1.0f);
    if (p->mouth > 0.2f) fill_oval(s, mx, my, R * 0.085f, R * 0.115f * p->mouth, INK);
    else draw_arc(s, mx, my, R * (0.10f + 0.05f * joy), -R * (0.06f + 0.07f * joy), thick, INK);
}

static void draw_sparks(pet_t *p, ld_screen_t *s, float dt) {
    for (int i = 0; i < MAX_SPARKS; i++) {
        spark_t *k = &p->sparks[i];
        if (k->age >= k->life) continue;
        k->age += dt;
        if (k->code) k->vx += sinf(k->age * 3.0f) * p->full * 0.25f * dt;
        else k->vx *= expf(-1.6f * dt);
        k->x += k->vx * dt;
        k->y += k->vy * dt;
        float fade = clampf(1.0f - k->age / k->life, 0.0f, 1.0f);
        if (k->code) draw_glyph(s, k->code, k->x, k->y, letter_scale(p), k->c, 1.0f, fminf(1.0f, fade * 2.2f));
        else {
            int x = (int)k->x, y = (int)k->y;
            if (x < 0 || y < 0 || x >= s->width || y >= s->height) continue;
            const float *d = s->px + ((size_t)y * (size_t)s->width + (size_t)x) * 3u;
            if ((k->c.r + k->c.g + k->c.b) * fade > d[0] + d[1] + d[2]) put(s, x, y, k->c, fade);
        }
    }
}

static void pet_draw(ld_screen_t *s, double t, void *user) {
    pet_t *p = user;
    if (s->width < 8 || s->height < 8) return;
    if (s->resized || p->w != s->width || p->h != s->height) pet_resize(p, s->width, s->height);
    float dt = clampf((float)s->dt, 0.001f, 0.034f);
    p->t = (float)t;
    read_food(p);
    handle_keys(p, s);
    handle_touch(p, s, dt);
    step_mind(p, clampf((float)s->dt, 0.001f, 0.25f));
    step_food(p, s, dt);
    step_inner(p, dt);
    p->tint = blend(p->tint, jelly_tint(p->ink), 1.0f - expf(-1.65f * dt));
    for (int l = 0; l < 2; l++) {
        if (!p->lobes[l].on) continue;
        step_lobe(p, s, l, dt);
        step_motes(p, l, dt);
    }
    if (p->lobes[1].on && p->split_age > 0.5f) {
        const lobe_t *a = &p->lobes[0], *b = &p->lobes[1];
        if (hypotf(a->x - b->x, a->y - b->y) < (a->size + b->size) * 0.72f) unite(p, s);
    }

    size_t dots = (size_t)p->w * (size_t)p->h;
    memset(s->px, 0, dots * 3u * sizeof(float));
    memset(p->cover, 0, dots);
    for (int l = 0; l < 2; l++) {
        if (p->lobes[l].on) draw_glow(p, s, &p->lobes[l]);
    }
    for (int l = 0; l < 2; l++) {
        if (p->lobes[l].on) draw_motes(p, &p->lobes[l]);
    }
    lay_motes(p, s);
    for (int l = 0; l < 2; l++) {
        if (p->lobes[l].on) draw_gloss(p, s, &p->lobes[l]);
    }
    draw_inner(p, s);
    for (int l = 0; l < 2; l++) {
        if (p->lobes[l].on) draw_face(p, s, l, dt);
    }
    int k = letter_scale(p);
    for (int i = 0; i < p->letter_count; i++) {
        const letter_t *c = &p->letters[i];
        draw_glyph(s, c->code, c->x, c->y, k, p->ramp[c->tone][44], 1.0f, 1.0f);
    }
    draw_sparks(p, s, dt);
}

static bool sane(const pet_t *p) {
    int n = 0;
    for (int l = 0; l < 2; l++) {
        const lobe_t *b = &p->lobes[l];
        if (!b->on) continue;
        if (!isfinite(b->x) || !isfinite(b->y) || !isfinite(b->q)) return false;
        n += b->count;
    }
    if (n != p->m.count) return false;
    for (int i = 0; i < n; i++) {
        if (!(p->m.x[i] >= 0.0f && p->m.x[i] < (float)p->w && p->m.y[i] >= 0.0f && p->m.y[i] < (float)p->h)) return false;
    }
    return true;
}

typedef struct {
    pet_t *p;
    ld_screen_t s;
    double t;
} rig_t;

static void rig_size(rig_t *r, int w, int h) {
    r->s.width = w;
    r->s.height = h;
    r->s.px = need(r->s.px, (size_t)w * (size_t)h * 3u * sizeof(float));
    r->s.resized = true;
}

static bool rig_run(rig_t *r, float seconds) {
    int n = (int)(seconds * 60.0f + 0.5f);
    for (int i = 0; i < n; i++) {
        r->s.dt = 1.0 / 60.0;
        r->t += r->s.dt;
        pet_draw(&r->s, r->t, r->p);
        r->s.resized = false;
        r->s.key_count = 0;
        for (size_t k = 0; k < r->s.finger_count; k++) r->s.fingers[k].down = false;
        size_t keep = 0;
        for (size_t k = 0; k < r->s.finger_count; k++) {
            if (!r->s.fingers[k].up) r->s.fingers[keep++] = r->s.fingers[k];
        }
        r->s.finger_count = keep;
        if (!sane(r->p)) return false;
    }
    return true;
}

static void rig_down(rig_t *r, int id, float x, float y) {
    r->s.fingers[r->s.finger_count++] = (ld_finger_t){ .id = id, .x = x, .y = y, .down = true };
}

static void rig_up(rig_t *r) {
    for (size_t k = 0; k < r->s.finger_count; k++) r->s.fingers[k].up = true;
}

static float settled(const pet_t *p) {
    float worst = 0.0f;
    const lobe_t *b = &p->lobes[0];
    for (int i = 0; i < p->m.count; i++) {
        worst = fmaxf(worst, hypotf(p->m.x[i] - b->x - p->m.hx[i], p->m.y[i] - b->y - p->m.hy[i]) / b->size);
    }
    return worst;
}

#define EXPECT(cond) do { if (!(cond)) { fprintf(stderr, "FAIL %dx%d line %d: %s\n", w, h, __LINE__, #cond); goto done; } } while (0)

static int self_test_at(int w, int h) {
    pet_t *p = need(NULL, sizeof *p);
    pet_init(p, 42);
    rig_t r = { .p = p };
    int rc = 1;
    rig_size(&r, w, h);
    EXPECT(rig_run(&r, 1.0f));
    lobe_t *b = &p->lobes[0];
    int whole = p->m.count;

    for (int k = 0; k < 4; k++) {
        rig_down(&r, 1, b->x, b->y);
        EXPECT(rig_run(&r, 0.05f));
        rig_up(&r);
        EXPECT(rig_run(&r, 0.10f));
    }
    EXPECT(p->bursts == 1 && b->ghost > 0.0f);
    EXPECT(rig_run(&r, 0.7f) && settled(p) > 1.0f);
    EXPECT(rig_run(&r, 5.5f) && b->ghost <= 0.0f && settled(p) < 0.5f);
    EXPECT(p->m.count == whole);

    float cx = b->x, cy = b->y;
    rig_down(&r, 2, cx - b->size * 0.4f, cy);
    rig_down(&r, 3, cx + b->size * 0.4f, cy);
    for (int i = 0; i < 50; i++) {
        r.s.fingers[0].x = fmaxf(1.0f, r.s.fingers[0].x - b->size * 0.05f);
        r.s.fingers[1].x = fminf((float)w - 1.0f, r.s.fingers[1].x + b->size * 0.05f);
        EXPECT(rig_run(&r, 1.0f / 60.0f));
    }
    EXPECT(p->splits == 1 && p->lobes[1].on);
    EXPECT(abs(p->m.count - whole) <= whole / 20 + 8);
    rig_up(&r);
    EXPECT(rig_run(&r, 9.0f));
    EXPECT(p->merges == 1 && !p->lobes[1].on);

    const char *meal = "static int x = 42;\n\x1b[31mprintf(\"%d\\n\", x);\x1b[0m\n\xe4\xbd\xa0\xe5\xa5\xbd\n";
    enqueue(p, (const uint8_t *)meal, strlen(meal));
    EXPECT(rig_run(&r, 12.0f));
    EXPECT(p->queue_len == 0 && p->letter_count == 0 && p->tones[6] == 6);
    EXPECT(p->eaten == strlen(meal) - 9);
    EXPECT(p->inner_count == 0);
    rgb_t target = jelly_tint(p->ink);
    EXPECT(fabsf(p->tint.r - target.r) + fabsf(p->tint.g - target.g) + fabsf(p->tint.b - target.b) < 1.0f);

    uint8_t block[4096];
    for (size_t i = 0; i < sizeof block; i++) block[i] = (uint8_t)(i * 31u + i / 97u);
    for (int i = 0; i < 40; i++) {
        enqueue(p, block, sizeof block);
        EXPECT(rig_run(&r, 1.0f / 60.0f));
    }
    EXPECT(p->queue_len <= QUEUE_SHOWN);
    p->queue_len = 0;
    EXPECT(rig_run(&r, 8.0f) && p->letter_count == 0);

    rig_down(&r, 4, b->x, b->y);
    for (int i = 0; i < 40; i++) {
        r.s.fingers[0].x = b->x + sinf((float)i * 0.7f) * b->size * 0.4f;
        EXPECT(rig_run(&r, 1.0f / 60.0f));
    }
    EXPECT(b->love > 0.45f);
    for (int i = 0; i < 40; i++) {
        r.s.fingers[0].y = fmaxf(2.0f, r.s.fingers[0].y - b->size * 0.06f);
        EXPECT(rig_run(&r, 1.0f / 60.0f));
    }
    EXPECT(!b->grounded);
    rig_up(&r);
    EXPECT(rig_run(&r, 2.0f) && b->grounded);

    EXPECT(rig_run(&r, SLEEP_AFTER + 6.0f) && p->sleep > 0.95f && p->naps > 0);
    rig_down(&r, 5, 1.0f, 1.0f);
    EXPECT(rig_run(&r, 0.4f) && p->sleep < 0.05f);
    rig_size(&r, h, w);
    EXPECT(rig_run(&r, 2.0f));
    rig_size(&r, 40, 32);
    rig_up(&r);
    EXPECT(rig_run(&r, 2.0f));
    rc = 0;
done:
    free(r.s.px);
    pet_free(p);
    free(p);
    return rc;
}

static int self_test(void) {
    static const int SIZES[][2] = { { 96, 160 }, { 124, 212 }, { 258, 144 }, { 282, 480 }, { 40, 40 } };
    for (size_t i = 0; i < sizeof SIZES / sizeof *SIZES; i++) {
        if (self_test_at(SIZES[i][0], SIZES[i][1])) return 1;
    }
    puts("PASS dots-pet-next self-test");
    return 0;
}

static int by_time(const void *a, const void *b) {
    double x = *(const double *)a, y = *(const double *)b;
    return (x > y) - (x < y);
}

static int bench(int frames, int w, int h, uint64_t seed) {
    pet_t *p = need(NULL, sizeof *p);
    pet_init(p, seed);
    rig_t r = { .p = p };
    rig_size(&r, w, h);
    double *ms = need(NULL, (size_t)frames * sizeof *ms);
    for (int i = 0; i < frames; i++) {
        if (i % 200 == 20) enqueue(p, (const uint8_t *)SNACK, sizeof SNACK - 1);
        if (i % 300 == 150) burst(p, &r.s, 0, p->lobes[0].x, p->lobes[0].y);
        double at = ld_monotonic_sec();
        rig_run(&r, 1.0f / 60.0f);
        ms[i] = (ld_monotonic_sec() - at) * 1000.0;
    }
    qsort(ms, (size_t)frames, sizeof *ms, by_time);
    printf("{\"toy\":\"dots-pet-next\",\"width\":%d,\"height\":%d,\"dots\":%d,\"median_ms\":%.4f,\"p95_ms\":%.4f,\"max_ms\":%.4f}\n",
           w, h, p->m.count, ms[frames / 2], ms[(int)((double)(frames - 1) * 0.95)], ms[frames - 1]);
    free(ms);
    free(r.s.px);
    pet_free(p);
    free(p);
    return 0;
}

static void keepsake(pet_t *p) {
    static const uint8_t BITS[4][2] = { { 1, 8 }, { 2, 16 }, { 4, 32 }, { 64, 128 } };
    const int w = 40, h = 36;
    rig_t r = { .p = p };
    p->idle = p->sleep = p->blink = 0.0f;
    p->blink_at = 100.0f;
    p->glance = 100.0f;
    p->glance_x = p->glance_y = 0.0f;
    p->wander = 100.0f;
    p->queue_len = p->memory_len = 0;
    r.t = p->t;
    rig_size(&r, w, h);
    pet_resize(p, w, h);
    p->floor = 33.0f;
    p->full = 15.5f;
    lobe_reset(p, &p->lobes[0], 20.0f, 15.5f);
    r.s.resized = false;
    refit(p);
    rig_run(&r, 1.5f);
    for (int y = 0; y < h; y += 4) {
        for (int x = 0; x < w; x += 2) {
            float sum[3] = { 0 };
            int mask = 0, n = 0;
            for (int j = 0; j < 4; j++) {
                for (int i = 0; i < 2; i++) {
                    const float *d = r.s.px + ((size_t)(y + j) * (size_t)w + (size_t)(x + i)) * 3u;
                    if (fmaxf(d[0], fmaxf(d[1], d[2])) < 48.0f) continue;
                    mask |= BITS[j][i];
                    n++;
                    for (int c = 0; c < 3; c++) sum[c] += d[c];
                }
            }
            if (!mask) {
                putchar(' ');
                continue;
            }
            printf("\x1b[38;2;%d;%d;%dm%c%c%c", (int)(sum[0] / (float)n), (int)(sum[1] / (float)n), (int)(sum[2] / (float)n),
                   0xe2, 0xa0 | mask >> 6, 0x80 | (mask & 63));
        }
        fputs("\x1b[0m\n", stdout);
    }
    if (p->eaten < 1024) printf("ate %llu bytes\n", (unsigned long long)p->eaten);
    else printf("ate %.1f KB\n", (double)p->eaten / 1024.0);
    free(r.s.px);
}

static void usage(FILE *out) {
    fputs(
        "Usage: [command |] dots-pet-next [OPTIONS]\n"
        "A creature made of dots. Whatever you pipe in, it eats; its coat is the file.\n\n"
        "  git log | dots-pet-next      feed it anything\n"
        "  type                         every key you press is a snack\n"
        "  tap the dark                 drop a few letters there\n"
        "  poke, rub, drag, throw       it is soft; poke fast and it bursts\n"
        "  two fingers apart            tear it in half\n"
        "  Esc or Ctrl+C                leave\n\n"
        "Options:\n"
        "  -L, --landscape   Request landscape orientation\n"
        "  --hdr [PEAK]      HDR peak luminance multiplier (1.2..8.0, default 4)\n"
        "  --square          Rounded squares instead of circles\n"
        "  --even            Keep every dot the same size\n"
        "  --fps FPS         Target frame rate (default 60)\n"
        "  --seed N          Fixed random seed\n"
        "  --bench N         Time N headless frames\n"
        "  --bench-size WxH  Dots for --bench (default 124x212)\n"
        "  --self-test       Check physics, feeding and gestures\n", out);
}

static bool number(int argc, char **argv, int *i, double lo, double hi, double *out) {
    if (*i + 1 >= argc) return false;
    char *end;
    *out = strtod(argv[++*i], &end);
    return !*end && isfinite(*out) && *out >= lo && *out <= hi;
}

int main(int argc, char **argv) {
    ld_run_opts_t opts = ld_run_opts_default();
    static const char *const QUIT[] = { "esc" };
    double fps = 60.0, frames = 0.0, seed = 0.0;
    int bw = 124, bh = 212;
    opts.halftone = true;
    opts.glow = 0.0f;
    opts.quit_keys = QUIT;
    opts.quit_key_count = 1;
    for (int i = 1; i < argc; i++) {
        const char *a = argv[i];
        bool ok = true;
        if (!strcmp(a, "-h") || !strcmp(a, "--help")) {
            usage(stdout);
            return 0;
        } else if (!strcmp(a, "--self-test")) return self_test();
        else if (!strcmp(a, "-L") || !strcmp(a, "--landscape")) opts.landscape = true;
        else if (!strcmp(a, "--square")) opts.round_dots = false;
        else if (!strcmp(a, "--even")) opts.halftone = false;
        else if (!strcmp(a, "--hdr") || !strncmp(a, "--hdr=", 6)) {
            char err[128];
            if (ld_parse_hdr_arg(argc, argv, &i, &opts.hdr, err, sizeof err)) {
                fprintf(stderr, "dots-pet-next: %s\n", err);
                return 2;
            }
        } else if (!strcmp(a, "--fps")) ok = number(argc, argv, &i, 5.0, 240.0, &fps);
        else if (!strcmp(a, "--seed")) ok = number(argc, argv, &i, 0.0, 9e15, &seed);
        else if (!strcmp(a, "--bench")) ok = number(argc, argv, &i, 1.0, 1e6, &frames);
        else if (!strcmp(a, "--bench-size")) {
            ok = i + 1 < argc && sscanf(argv[++i], "%dx%d", &bw, &bh) == 2 && bw >= 16 && bh >= 16 && bw <= 2000 && bh <= 2000;
        } else ok = false;
        if (!ok) {
            fprintf(stderr, "dots-pet-next: bad argument '%s' (see --help)\n", a);
            return 2;
        }
    }
    uint64_t start = seed > 0.0 ? (uint64_t)seed : ld_monotonic_ns() ^ (uint64_t)getpid() << 32;
    if (frames > 0.0) return bench((int)frames, bw, bh, start);

    pet_t *p = need(NULL, sizeof *p);
    pet_init(p, start);
    if (!isatty(STDIN_FILENO)) {
        int tty = open("/dev/tty", O_RDWR | O_CLOEXEC);
        if (tty < 0) {
            fputs("dots-pet-next needs a terminal\n", stderr);
            free(p);
            return 1;
        }
        p->food_fd = fcntl(STDIN_FILENO, F_DUPFD_CLOEXEC, 3);
        dup2(tty, STDIN_FILENO);
        close(tty);
    }
    if (p->food_fd < 0) p->hello = 1.6f;
    opts.fps = fps;
    int rc = ld_run(pet_draw, p, &opts);
    if (rc == 0 && p->eaten > 0) keepsake(p);
    if (p->food_fd >= 0) close(p->food_fd);
    pet_free(p);
    free(p);
    return rc == 0 ? 0 : 1;
}
