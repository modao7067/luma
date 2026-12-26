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

#define PET_PI            3.14159265358979323846f
#define PET_SLEEP_IDLE_S  12.0
#define PET_MAX_PARTICLES 160
#define PET_MAX_STARS     56
#define PET_MAX_TREATS    4
#define PET_TAIL_SEGS     5
#define PET_BALL_TRAIL    7
#define PET_MAX_TRACKED   LD_MAX_FINGERS


typedef struct {
    uint64_t s[4];
} rng_t;

static inline uint64_t splitmix64_next(uint64_t *st) {
    uint64_t z = (*st += 0x9e3779b97f4a7c15ULL);
    z = (z ^ (z >> 30)) * 0xbf58476d1ce4e5b9ULL;
    z = (z ^ (z >> 27)) * 0x94d049bb133111ebULL;
    return z ^ (z >> 31);
}

static void rng_seed(rng_t *r, uint64_t seed) {
    uint64_t st = seed ? seed : 0x6d2b79f5ULL;
    r->s[0] = splitmix64_next(&st);
    r->s[1] = splitmix64_next(&st);
    r->s[2] = splitmix64_next(&st);
    r->s[3] = splitmix64_next(&st);
}

static inline uint64_t rotl64(uint64_t x, int k) {
    return (x << k) | (x >> (64 - k));
}

static inline uint64_t rng_u64(rng_t *r) {
    uint64_t res = rotl64(r->s[1] * 5ULL, 7) * 9ULL;
    uint64_t t = r->s[1] << 17;
    r->s[2] ^= r->s[0];
    r->s[3] ^= r->s[1];
    r->s[1] ^= r->s[2];
    r->s[0] ^= r->s[3];
    r->s[2] ^= t;
    r->s[3] = rotl64(r->s[3], 45);
    return res;
}

static inline float rng_f01(rng_t *r) {
    return (float)((double)(rng_u64(r) >> 11) * (1.0 / 9007199254740992.0));
}

static inline float rng_uniform(rng_t *r, float lo, float hi) {
    return lo + (hi - lo) * rng_f01(r);
}

static inline float clampf(float v, float lo, float hi) {
    return v < lo ? lo : (v > hi ? hi : v);
}

static inline float lerpf(float a, float b, float t) {
    return a + (b - a) * t;
}

static void *alloc_aligned64(size_t bytes) {
    if (bytes == 0) bytes = 64;
    if (bytes > SIZE_MAX - 63u) {
        fputs("dots-pet: allocation size overflow\n", stderr);
        abort();
    }
    size_t sz = (bytes + 63u) & ~(size_t)63u;
    void *p = aligned_alloc(64, sz);
    if (!p) {
        fputs("dots-pet: out of memory\n", stderr);
        abort();
    }
    return p;
}


typedef enum {
    PET_IDLE = 0,
    PET_WANDER = 1,
    PET_SLEEP = 2,
    PET_CURIOUS = 3,
    PET_PETTING = 4,
    PET_PLAY = 5,
    PET_FEED = 6,
    PET_ZOOMIES = 7,
    PET_SURPRISE = 8,
} pet_state_t;

typedef enum {
    PART_NONE = 0,
    PART_SPARKLE = 1,
    PART_HEART = 2,
    PART_ZZZ = 3,
    PART_EXCLAIM = 4,
    PART_FOOTSTEP = 5,
} part_kind_t;

typedef struct {
    part_kind_t kind;
    float x, y;
    float vx, vy;
    float r, g, b;
    float age;
    float life;
    float phase;
} particle_t;

typedef struct {
    float nx, ny;
    float phase;
    float speed;
    float bright;
    float tint;
} star_t;

typedef struct {
    bool active;
    float x, y;
    float vx, vy;
    float spin;
    float life;
    int bats;
    float trail_x[PET_BALL_TRAIL];
    float trail_y[PET_BALL_TRAIL];
    int trail_len;
} ball_t;

typedef struct {
    bool active;
    float x, y;
    float vx, vy;
    float phase;
    bool landed;
} treat_t;

typedef struct {
    int id;
    float x, y;
} prev_finger_t;

typedef struct {
    rng_t rng;
    int w, h;
    float unit;
    float floor_y;

    pet_state_t state;
    float state_t;
    double last_interact_t;


    float x, y;
    float vx;
    float jump_y;
    float jump_vy;
    float squash;
    float squash_v;
    float facing;
    float walk_phase;
    float step_accum;


    float look_x, look_y;
    float blink_timer;
    float blink_amt;
    float ear_twitch_l;
    float ear_twitch_r;
    float ear_timer;
    float head_tilt;
    float mood;
    float aura_warmth;
    float purr_phase;


    float target_x;
    float wander_wait;
    float munch_timer;
    int munch_treat_idx;
    float zoom_dir;
    float spin_angle;


    float tail_x[PET_TAIL_SEGS];
    float tail_y[PET_TAIL_SEGS];


    double last_tap_t;
    float last_tap_x, last_tap_y;
    prev_finger_t prev_fingers[PET_MAX_TRACKED];
    size_t prev_count;
    float chase_x, chase_y;
    bool has_chase;


    double last_purr_haptic;
    double last_misc_haptic;
    float heart_cd;
    float zzz_cd;
    float zoom_spark_cd;
    float munch_spark_cd;


    star_t stars[PET_MAX_STARS];
    ball_t ball;
    treat_t treats[PET_MAX_TREATS];
    particle_t parts[PET_MAX_PARTICLES];
    size_t part_cursor;


    uint32_t states_visited_mask;
    uint64_t haptic_count;
    uint64_t purr_haptic_count;
    uint64_t hearts_spawned;
    uint64_t zzz_spawned;
    uint64_t treats_eaten;
    uint64_t ball_bounces;
    uint64_t ball_bats;
} pet_t;

static inline void pet_set_state(pet_t *p, pet_state_t next) {
    if (p->state != next) {
        p->state = next;
        p->state_t = 0.0f;
    }
    p->states_visited_mask |= (1u << (unsigned)next);
}

static inline void pet_haptic(pet_t *p, ld_screen_t *s, int ms, int strength, int preset) {
    p->haptic_count++;
    if (preset == 4) p->purr_haptic_count++;
    ld_screen_haptic(s, ms, strength, preset);
}

static void pet_spawn_part(
    pet_t *p,
    part_kind_t kind,
    float x, float y,
    float vx, float vy,
    float r, float g, float b,
    float life
) {
    particle_t *pt = &p->parts[p->part_cursor];
    p->part_cursor = (p->part_cursor + 1u) % PET_MAX_PARTICLES;
    pt->kind = kind;
    pt->x = x;
    pt->y = y;
    pt->vx = vx;
    pt->vy = vy;
    pt->r = r;
    pt->g = g;
    pt->b = b;
    pt->age = 0.0f;
    pt->life = life;
    pt->phase = rng_uniform(&p->rng, 0.0f, 6.283f);
    if (kind == PART_HEART) p->hearts_spawned++;
    if (kind == PART_ZZZ) p->zzz_spawned++;
}

static void pet_spawn_burst(pet_t *p, float x, float y, int count, float r, float g, float b, float speed) {
    for (int i = 0; i < count; i++) {
        float ang = rng_uniform(&p->rng, 0.0f, 2.0f * PET_PI);
        float sp = rng_uniform(&p->rng, speed * 0.35f, speed);
        pet_spawn_part(p, PART_SPARKLE, x, y,
                       cosf(ang) * sp, sinf(ang) * sp - speed * 0.25f,
                       r, g, b, rng_uniform(&p->rng, 0.35f, 0.75f));
    }
}

static void pet_spawn_ball(pet_t *p, float x, float y, float vx, float vy) {
    p->ball.active = true;
    p->ball.x = clampf(x, 6.0f * p->unit, (float)p->w - 6.0f * p->unit);
    p->ball.y = clampf(y, 6.0f * p->unit, p->floor_y - 4.0f * p->unit);
    p->ball.vx = vx;
    p->ball.vy = vy;
    p->ball.spin = 0.0f;
    p->ball.life = 13.0f;
    p->ball.bats = 0;
    p->ball.trail_len = 0;
    pet_spawn_burst(p, p->ball.x, p->ball.y, 7, 110.0f, 235.0f, 255.0f, 32.0f * p->unit);
}

static void pet_spawn_treat(pet_t *p, float x) {
    int slot = -1;
    for (int i = 0; i < PET_MAX_TREATS; i++) {
        if (!p->treats[i].active) {
            slot = i;
            break;
        }
    }
    if (slot < 0) slot = 0;
    treat_t *tr = &p->treats[slot];
    tr->active = true;
    tr->x = clampf(x, 8.0f * p->unit, (float)p->w - 8.0f * p->unit);
    tr->y = 5.0f * p->unit;
    tr->vx = rng_uniform(&p->rng, -10.0f, 10.0f) * p->unit;
    tr->vy = 8.0f * p->unit;
    tr->phase = rng_uniform(&p->rng, 0.0f, 6.283f);
    tr->landed = false;
    pet_spawn_burst(p, tr->x, tr->y, 5, 255.0f, 220.0f, 95.0f, 22.0f * p->unit);
}

static void pet_reset_tail(pet_t *p) {
    for (int i = 0; i < PET_TAIL_SEGS; i++) {
        p->tail_x[i] = p->x - p->facing * (8.0f + (float)i * 3.8f) * p->unit;
        p->tail_y[i] = p->floor_y - (7.0f + (float)i * 1.4f) * p->unit;
    }
}

static void pet_init(pet_t *p, uint64_t seed) {
    memset(p, 0, sizeof(*p));
    rng_seed(&p->rng, seed);
    p->squash = 1.0f;
    p->facing = 1.0f;
    p->mood = 0.68f;
    p->aura_warmth = 0.5f;
    p->blink_timer = 2.4f;
    p->ear_timer = 1.8f;
    p->wander_wait = 1.6f;
    p->munch_treat_idx = -1;
    p->last_tap_t = -10.0;
    p->last_purr_haptic = -10.0;
    p->last_misc_haptic = -10.0;
    for (int i = 0; i < PET_MAX_STARS; i++) {
        p->stars[i].nx = rng_f01(&p->rng);
        p->stars[i].ny = rng_uniform(&p->rng, 0.04f, 0.72f);
        p->stars[i].phase = rng_uniform(&p->rng, 0.0f, 6.283f);
        p->stars[i].speed = rng_uniform(&p->rng, 0.9f, 2.6f);
        p->stars[i].bright = rng_uniform(&p->rng, 0.35f, 1.0f);
        p->stars[i].tint = rng_f01(&p->rng);
    }
    pet_set_state(p, PET_IDLE);
}

static void pet_resize(pet_t *p, int w, int h) {
    if (w < 8) w = 8;
    if (h < 8) h = 8;
    bool first = (p->w == 0 || p->h == 0);
    float norm_x = first ? 0.5f : clampf(p->x / (float)p->w, 0.12f, 0.88f);
    p->w = w;
    p->h = h;
    p->unit = clampf(fminf((float)w * 0.62f, (float)h) / 96.0f, 0.42f, 2.5f);
    p->floor_y = (float)h * 0.80f;
    p->x = norm_x * (float)w;
    p->y = p->floor_y;
    p->target_x = clampf(p->x, 16.0f * p->unit, (float)w - 16.0f * p->unit);
    if (p->ball.active) {
        p->ball.x = clampf(p->ball.x, 4.0f, (float)w - 4.0f);
        p->ball.y = clampf(p->ball.y, 4.0f, p->floor_y - 3.0f);
    }
    for (int i = 0; i < PET_MAX_TREATS; i++) {
        if (p->treats[i].active) {
            p->treats[i].x = clampf(p->treats[i].x, 4.0f, (float)w - 4.0f);
            p->treats[i].y = clampf(p->treats[i].y, 4.0f, p->floor_y - 2.0f);
        }
    }
    pet_reset_tail(p);
}

static int pet_nearest_treat(const pet_t *p) {
    int best = -1;
    float best_d = 1e9f;
    for (int i = 0; i < PET_MAX_TREATS; i++) {
        if (!p->treats[i].active) continue;
        float d = fabsf(p->treats[i].x - p->x);
        if (d < best_d) {
            best_d = d;
            best = i;
        }
    }
    return best;
}

static void pet_wake(pet_t *p, ld_screen_t *s, double t) {
    pet_set_state(p, PET_SURPRISE);
    p->jump_vy = -74.0f * p->unit;
    p->squash_v = 5.5f;
    p->blink_amt = 0.0f;
    p->ear_twitch_l = 1.0f;
    p->ear_twitch_r = 1.0f;
    pet_spawn_part(p, PART_EXCLAIM, p->x, p->floor_y - 24.0f * p->unit,
                   0.0f, -14.0f * p->unit, 255.0f, 235.0f, 110.0f, 0.70f);
    pet_spawn_burst(p, p->x, p->floor_y - 12.0f * p->unit, 8, 175.0f, 230.0f, 255.0f, 36.0f * p->unit);
    if (t - p->last_misc_haptic >= 0.06) {
        pet_haptic(p, s, 16, 145, 1);
        p->last_misc_haptic = t;
    }
}

static void pet_trigger_zoomies(pet_t *p, ld_screen_t *s, double t) {
    pet_set_state(p, PET_ZOOMIES);
    p->zoom_dir = (p->x < (float)p->w * 0.5f) ? 1.0f : -1.0f;
    p->jump_vy = -82.0f * p->unit;
    p->squash_v = 6.0f;
    p->spin_angle = 0.0f;
    p->mood = clampf(p->mood + 0.14f, 0.0f, 1.0f);
    pet_spawn_burst(p, p->x, p->floor_y - 12.0f * p->unit, 14, 255.0f, 180.0f, 255.0f, 52.0f * p->unit);
    if (t - p->last_misc_haptic >= 0.08) {
        pet_haptic(p, s, 22, 170, 2);
        p->last_misc_haptic = t;
    }
}


static void pet_handle_input(pet_t *p, ld_screen_t *s, double t, float dt) {
    const float pet_cx = p->x;
    const float pet_cy = p->floor_y + p->jump_y - 11.0f * p->unit;
    const float pet_hit_r = 18.0f * p->unit;


    if (ld_screen_has_key(s, "f") || ld_screen_has_key(s, "F")) {
        p->last_interact_t = t;
        float tx = clampf(p->x + rng_uniform(&p->rng, -34.0f, 34.0f) * p->unit,
                          10.0f * p->unit, (float)p->w - 10.0f * p->unit);
        pet_spawn_treat(p, tx);
        if (p->state == PET_SLEEP) {
            pet_wake(p, s, t);
        } else {
            pet_set_state(p, PET_FEED);
            p->munch_timer = 0.0f;
            p->munch_treat_idx = -1;
        }
        if (t - p->last_misc_haptic >= 0.05) {
            pet_haptic(p, s, 10, 95, 1);
            p->last_misc_haptic = t;
        }
    }

    if (ld_screen_has_key(s, "b") || ld_screen_has_key(s, "B")) {
        p->last_interact_t = t;
        float dir = (p->x > (float)p->w * 0.5f) ? -1.0f : 1.0f;
        float bx = clampf(p->x + dir * 24.0f * p->unit, 10.0f * p->unit, (float)p->w - 10.0f * p->unit);
        float by = fmaxf(p->floor_y - 42.0f * p->unit, 8.0f * p->unit);
        pet_spawn_ball(p, bx, by, dir * 58.0f * p->unit, -36.0f * p->unit);
        if (p->state == PET_SLEEP) {
            pet_wake(p, s, t);
        } else {
            pet_set_state(p, PET_PLAY);
        }
        if (t - p->last_misc_haptic >= 0.05) {
            pet_haptic(p, s, 12, 115, 1);
            p->last_misc_haptic = t;
        }
    }

    if (ld_screen_has_key(s, "z") || ld_screen_has_key(s, "Z")) {
        p->last_interact_t = t;
        pet_trigger_zoomies(p, s, t);
    }

    if (ld_screen_has_key(s, " ")) {
        p->last_interact_t = t;
        if (p->state == PET_SLEEP) {
            pet_wake(p, s, t);
        } else if (p->jump_y >= -0.5f) {
            p->jump_vy = -68.0f * p->unit;
            p->squash_v = 5.0f;
            pet_spawn_burst(p, p->x, p->floor_y - 4.0f * p->unit, 6, 170.0f, 235.0f, 255.0f, 28.0f * p->unit);
            pet_haptic(p, s, 12, 105, 1);
        }
    }


    bool petting_now = false;
    bool chasing_now = false;
    bool fast_swipe = false;
    int near_pet_fingers = 0;
    float rub_speed = 0.0f;
    float best_chase_x = p->x, best_chase_y = pet_cy;

    for (size_t i = 0; i < s->finger_count && i < PET_MAX_TRACKED; i++) {
        const ld_finger_t *f = &s->fingers[i];
        if (f->cancelled) continue;
        p->last_interact_t = t;

        float dx = f->dx, dy = f->dy;
        for (size_t j = 0; j < p->prev_count; j++) {
            if (p->prev_fingers[j].id == f->id) {
                dx = f->x - p->prev_fingers[j].x;
                dy = f->y - p->prev_fingers[j].y;
                break;
            }
        }
        float spd = hypotf(dx, dy) / fmaxf(dt, 1.0f / 120.0f);
        if (spd > 195.0f * p->unit) {
            fast_swipe = true;
        }

        float dist_pet = hypotf(f->x - pet_cx, f->y - pet_cy);

        if (f->down) {

            if (p->state == PET_SLEEP) {
                pet_wake(p, s, t);
                continue;
            }


            if (f->y < (float)p->h * 0.16f && dist_pet > pet_hit_r) {
                pet_spawn_treat(p, f->x);
                pet_set_state(p, PET_FEED);
                p->munch_timer = 0.0f;
                p->munch_treat_idx = -1;
                if (t - p->last_misc_haptic >= 0.05) {
                    pet_haptic(p, s, 10, 95, 1);
                    p->last_misc_haptic = t;
                }
                continue;
            }


            float tap_dist = hypotf(f->x - p->last_tap_x, f->y - p->last_tap_y);
            if ((t - p->last_tap_t) <= 0.40 && tap_dist <= 26.0f * p->unit && dist_pet > pet_hit_r * 0.65f) {
                float dir = (f->x >= p->x) ? -1.0f : 1.0f;
                pet_spawn_ball(p, f->x, f->y, dir * 55.0f * p->unit, -48.0f * p->unit);
                pet_set_state(p, PET_PLAY);
                p->last_tap_t = -10.0;
                if (t - p->last_misc_haptic >= 0.05) {
                    pet_haptic(p, s, 14, 125, 1);
                    p->last_misc_haptic = t;
                }
                continue;
            }
            p->last_tap_t = t;
            p->last_tap_x = f->x;
            p->last_tap_y = f->y;
        }

        if (dist_pet <= pet_hit_r) {
            near_pet_fingers++;
            petting_now = true;
            rub_speed += hypotf(dx, dy);
        } else {
            chasing_now = true;
            best_chase_x = f->x;
            best_chase_y = f->y;
        }
    }


    if ((near_pet_fingers >= 2 || fast_swipe) && p->state != PET_ZOOMIES && p->state != PET_SURPRISE) {
        pet_trigger_zoomies(p, s, t);
    } else if (petting_now && p->state != PET_ZOOMIES && p->state != PET_SURPRISE) {
        pet_set_state(p, PET_PETTING);
        p->has_chase = false;
        p->mood = clampf(p->mood + dt * (0.14f + 0.04f * fminf(rub_speed, 4.0f)), 0.0f, 1.0f);
        p->squash_v -= (1.5f + 0.35f * fminf(rub_speed, 3.0f)) * dt * 18.0f;
        p->head_tilt = sinf((float)t * 6.5f) * 0.22f;
        p->heart_cd -= dt * (1.0f + 0.4f * fminf(rub_speed, 3.0f));
        if (p->heart_cd <= 0.0f) {
            p->heart_cd = 0.24f;
            float hx = p->x + rng_uniform(&p->rng, -10.0f, 10.0f) * p->unit;
            float hy = p->floor_y - 19.0f * p->unit;
            pet_spawn_part(p, PART_HEART, hx, hy,
                           rng_uniform(&p->rng, -5.0f, 5.0f) * p->unit,
                           -16.0f * p->unit,
                           255.0f, 105.0f, 175.0f, 1.35f);
        }

        if (t - p->last_purr_haptic >= 0.22) {
            pet_haptic(p, s, 28, 76, 4);
            p->last_purr_haptic = t;
        }
    } else if (chasing_now && p->state != PET_ZOOMIES && p->state != PET_SURPRISE) {
        pet_set_state(p, PET_CURIOUS);
        p->has_chase = true;
        p->chase_x = best_chase_x;
        p->chase_y = best_chase_y;
    } else {
        p->has_chase = false;
        if (p->state == PET_PETTING && p->state_t > 0.35f) {
            pet_set_state(p, PET_IDLE);
        } else if (p->state == PET_CURIOUS && p->state_t > 0.45f) {
            pet_set_state(p, PET_IDLE);
        }
    }


    size_t ncnt = 0;
    for (size_t i = 0; i < s->finger_count && ncnt < PET_MAX_TRACKED; i++) {
        if (!s->fingers[i].up) {
            p->prev_fingers[ncnt].id = s->fingers[i].id;
            p->prev_fingers[ncnt].x = s->fingers[i].x;
            p->prev_fingers[ncnt].y = s->fingers[i].y;
            ncnt++;
        }
    }
    p->prev_count = ncnt;
}


static void pet_update_world(pet_t *p, ld_screen_t *s, double t, float dt) {
    const float u = p->unit;
    const float margin = 13.0f * u;
    const float min_x = fminf(margin, (float)p->w * 0.45f);
    const float max_x = fmaxf((float)p->w - margin, (float)p->w * 0.55f);

    p->state_t += dt;
    p->mood = clampf(p->mood - dt * 0.004f, 0.22f, 1.0f);


    p->blink_timer -= dt;
    if (p->blink_timer <= 0.0f) {
        p->blink_timer = rng_uniform(&p->rng, 2.6f, 5.2f);
        p->blink_amt = 1.0f;
    }
    p->blink_amt = fmaxf(0.0f, p->blink_amt - dt * 5.8f);

    p->ear_timer -= dt;
    if (p->ear_timer <= 0.0f) {
        p->ear_timer = rng_uniform(&p->rng, 1.4f, 4.0f);
        if (rng_f01(&p->rng) < 0.5f) p->ear_twitch_l = 1.0f;
        else p->ear_twitch_r = 1.0f;
    }
    p->ear_twitch_l = fmaxf(0.0f, p->ear_twitch_l - dt * 4.5f);
    p->ear_twitch_r = fmaxf(0.0f, p->ear_twitch_r - dt * 4.5f);


    for (int i = 0; i < PET_MAX_TREATS; i++) {
        treat_t *tr = &p->treats[i];
        if (!tr->active) continue;
        tr->phase += dt * 4.2f;
        if (!tr->landed) {
            tr->vy += 120.0f * u * dt;
            tr->x += tr->vx * dt;
            tr->y += tr->vy * dt;
            if (tr->x < 4.0f * u) { tr->x = 4.0f * u; tr->vx = fabsf(tr->vx) * 0.6f; }
            if (tr->x > (float)p->w - 4.0f * u) { tr->x = (float)p->w - 4.0f * u; tr->vx = -fabsf(tr->vx) * 0.6f; }
            if (tr->y >= p->floor_y - 2.5f * u) {
                tr->y = p->floor_y - 2.5f * u;
                if (fabsf(tr->vy) > 22.0f * u) {
                    tr->vy = -tr->vy * 0.42f;
                    tr->vx *= 0.65f;
                } else {
                    tr->vy = 0.0f;
                    tr->vx = 0.0f;
                    tr->landed = true;
                }
            }
        }
    }


    if (p->ball.active) {
        ball_t *b = &p->ball;
        b->life -= dt;
        const float br = 4.2f * u;
        b->vy += 165.0f * u * dt;
        b->x += b->vx * dt;
        b->y += b->vy * dt;
        b->spin += (b->vx / fmaxf(br, 1.0f)) * dt;

        bool bounced = false;
        if (b->x < br + 1.0f) {
            b->x = br + 1.0f;
            b->vx = fabsf(b->vx) * 0.82f;
            bounced = true;
        } else if (b->x > (float)p->w - br - 1.0f) {
            b->x = (float)p->w - br - 1.0f;
            b->vx = -fabsf(b->vx) * 0.82f;
            bounced = true;
        }
        if (b->y < br + 1.0f) {
            b->y = br + 1.0f;
            b->vy = fabsf(b->vy) * 0.78f;
            bounced = true;
        } else if (b->y >= p->floor_y - br) {
            b->y = p->floor_y - br;
            if (fabsf(b->vy) > 18.0f * u) {
                b->vy = -fabsf(b->vy) * 0.76f;
                bounced = true;
            } else {
                b->vy = 0.0f;
            }
            b->vx *= expf(-1.2f * dt);
        }
        if (bounced) {
            p->ball_bounces++;
            pet_spawn_burst(p, b->x, b->y, 4, 120.0f, 240.0f, 255.0f, 24.0f * u);
            if (t - p->last_misc_haptic >= 0.07) {
                pet_haptic(p, s, 9, 85, 1);
                p->last_misc_haptic = t;
            }
        }


        for (int k = PET_BALL_TRAIL - 1; k > 0; k--) {
            b->trail_x[k] = b->trail_x[k - 1];
            b->trail_y[k] = b->trail_y[k - 1];
        }
        b->trail_x[0] = b->x;
        b->trail_y[0] = b->y;
        if (b->trail_len < PET_BALL_TRAIL) b->trail_len++;

        if (b->life <= 0.0f || b->bats >= 6) {
            pet_spawn_burst(p, b->x, b->y, 10, 140.0f, 245.0f, 255.0f, 32.0f * u);
            b->active = false;
        }
    }


    int treat_idx = pet_nearest_treat(p);
    if (p->state == PET_IDLE || p->state == PET_WANDER) {
        if (treat_idx >= 0) {
            pet_set_state(p, PET_FEED);
            p->munch_timer = 0.0f;
            p->munch_treat_idx = -1;
        } else if (p->ball.active) {
            pet_set_state(p, PET_PLAY);
        } else if ((t - p->last_interact_t) >= PET_SLEEP_IDLE_S) {
            pet_set_state(p, PET_SLEEP);
            p->zzz_cd = 0.25f;
        }
    }


    float desired_vx = 0.0f;
    float desired_look_x = 0.0f;
    float desired_look_y = 0.0f;
    float target_squash = 1.0f;

    switch (p->state) {
    case PET_IDLE:
        desired_vx = 0.0f;
        desired_look_x = sinf((float)t * 0.8f) * 0.5f;
        desired_look_y = cosf((float)t * 0.55f) * 0.2f;
        p->head_tilt *= expf(-5.0f * dt);
        p->wander_wait -= dt;
        if (p->wander_wait <= 0.0f) {
            p->target_x = rng_uniform(&p->rng, min_x, max_x);
            if (fabsf(p->target_x - p->x) < 12.0f * u) {
                p->target_x = (p->x < (float)p->w * 0.5f) ? (max_x - 8.0f * u) : (min_x + 8.0f * u);
            }
            pet_set_state(p, PET_WANDER);
        }
        break;

    case PET_WANDER: {
        float dx = p->target_x - p->x;
        if (fabsf(dx) <= 3.0f * u || p->state_t > 5.0f) {
            p->wander_wait = rng_uniform(&p->rng, 1.8f, 4.0f);
            pet_set_state(p, PET_IDLE);
        } else {
            float dir = dx > 0.0f ? 1.0f : -1.0f;
            desired_vx = dir * 26.0f * u;
            desired_look_x = dir * 0.65f;
            if (p->jump_y >= -0.2f && sinf(p->walk_phase) > 0.92f) {
                p->jump_vy = -26.0f * u;
                p->squash_v = 2.2f;
            }
        }
        break;
    }

    case PET_SLEEP:
        desired_vx = 0.0f;
        target_squash = 0.80f + 0.05f * sinf((float)t * 1.6f);
        p->head_tilt = lerpf(p->head_tilt, 0.14f * p->facing, clampf(dt * 3.0f, 0.0f, 1.0f));
        p->zzz_cd -= dt;
        if (p->zzz_cd <= 0.0f) {
            p->zzz_cd = 1.05f;
            pet_spawn_part(p, PART_ZZZ,
                           p->x + p->facing * 7.0f * u,
                           p->floor_y - 16.0f * u,
                           p->facing * 5.0f * u,
                           -12.5f * u,
                           150.0f, 195.0f, 255.0f, 1.9f);
        }
        break;

    case PET_CURIOUS: {
        float dx = p->chase_x - p->x;
        float dy = p->chase_y - (p->floor_y - 12.0f * u);
        float len = hypotf(dx, dy);
        if (len > 1.0f) {
            desired_look_x = clampf(dx / len, -1.0f, 1.0f);
            desired_look_y = clampf(dy / len, -0.8f, 0.8f);
        }
        if (fabsf(dx) > 9.0f * u) {
            float dir = dx > 0.0f ? 1.0f : -1.0f;
            desired_vx = dir * 56.0f * u;
            if (p->jump_y >= -0.2f && p->state_t > 0.15f && fmodf(p->state_t, 0.55f) < dt * 1.5f) {
                p->jump_vy = -44.0f * u;
                p->squash_v = 3.5f;
            }
        } else {
            desired_vx = 0.0f;
            if (p->chase_y < p->floor_y - 24.0f * u && p->jump_y >= -0.2f && p->state_t > 0.25f) {
                p->jump_vy = -66.0f * u;
                p->squash_v = 4.5f;
            }
        }
        break;
    }

    case PET_PETTING:
        desired_vx = 0.0f;
        target_squash = 0.86f + 0.04f * sinf((float)t * 14.0f);
        p->purr_phase += dt * 16.0f;
        break;

    case PET_PLAY: {
        if (!p->ball.active) {
            pet_set_state(p, PET_IDLE);
            p->wander_wait = 1.5f;
            break;
        }
        float dx = p->ball.x - p->x;
        float dy = p->ball.y - (p->floor_y - 10.0f * u);
        float d = hypotf(dx, dy);
        if (d > 1.0f) {
            desired_look_x = clampf(dx / d, -1.0f, 1.0f);
            desired_look_y = clampf(dy / d, -0.9f, 0.8f);
        }
        float dir = dx >= 0.0f ? 1.0f : -1.0f;
        desired_vx = dir * 74.0f * u;


        if (d < 15.0f * u && p->ball.y > p->floor_y - 34.0f * u) {
            float bat_dir = (p->ball.x < (float)p->w * 0.5f) ? 1.0f : -1.0f;
            if (fabsf(p->ball.vx) < 25.0f * u) {
                bat_dir = (p->x < (float)p->w * 0.5f) ? 1.0f : -1.0f;
            }
            p->ball.vx = bat_dir * rng_uniform(&p->rng, 68.0f, 105.0f) * u;
            p->ball.vy = -rng_uniform(&p->rng, 64.0f, 96.0f) * u;
            p->ball.bats++;
            p->ball_bats++;
            p->jump_vy = -52.0f * u;
            p->squash_v = 4.6f;
            p->mood = clampf(p->mood + 0.08f, 0.0f, 1.0f);
            pet_spawn_burst(p, p->ball.x, p->ball.y, 9, 255.0f, 150.0f, 245.0f, 44.0f * u);
            if (t - p->last_misc_haptic >= 0.07) {
                pet_haptic(p, s, 14, 130, 1);
                p->last_misc_haptic = t;
            }
        }
        break;
    }

    case PET_FEED: {
        if (p->munch_timer > 0.0f) {
            desired_vx = 0.0f;
            target_squash = 0.92f + 0.07f * sinf((float)t * 18.0f);
            p->munch_timer -= dt;
            p->munch_spark_cd -= dt;
            if (p->munch_spark_cd <= 0.0f) {
                p->munch_spark_cd = 0.14f;
                pet_spawn_part(p, PART_SPARKLE,
                               p->x + p->facing * 9.0f * u,
                               p->floor_y - 9.0f * u,
                               rng_uniform(&p->rng, -16.0f, 16.0f) * u,
                               rng_uniform(&p->rng, -24.0f, -8.0f) * u,
                               255.0f, 225.0f, 90.0f, 0.55f);
            }
            if (p->munch_timer <= 0.0f) {
                if (p->munch_treat_idx >= 0 && p->munch_treat_idx < PET_MAX_TREATS) {
                    p->treats[p->munch_treat_idx].active = false;
                }
                p->munch_treat_idx = -1;
                p->treats_eaten++;
                p->mood = clampf(p->mood + 0.22f, 0.0f, 1.0f);
                p->jump_vy = -42.0f * u;
                p->squash_v = 3.8f;
                pet_spawn_part(p, PART_HEART, p->x, p->floor_y - 20.0f * u,
                               0.0f, -15.0f * u, 255.0f, 120.0f, 185.0f, 1.3f);
                pet_spawn_burst(p, p->x, p->floor_y - 12.0f * u, 10, 255.0f, 230.0f, 110.0f, 38.0f * u);
                pet_haptic(p, s, 20, 140, 3);
                if (pet_nearest_treat(p) < 0) {
                    pet_set_state(p, PET_IDLE);
                    p->wander_wait = 2.0f;
                }
            }
            break;
        }
        if (treat_idx < 0) {
            pet_set_state(p, PET_IDLE);
            break;
        }
        treat_t *tr = &p->treats[treat_idx];
        float dx = tr->x - p->x;
        desired_look_x = dx >= 0.0f ? 0.85f : -0.85f;
        desired_look_y = clampf((tr->y - (p->floor_y - 10.0f * u)) / (30.0f * u), -0.8f, 0.7f);
        if (fabsf(dx) <= 9.5f * u && tr->y >= p->floor_y - 12.0f * u) {
            p->munch_timer = 0.78f;
            p->munch_treat_idx = treat_idx;
            p->munch_spark_cd = 0.05f;
            desired_vx = 0.0f;
        } else {
            desired_vx = (dx >= 0.0f ? 1.0f : -1.0f) * 66.0f * u;
        }
        break;
    }

    case PET_ZOOMIES: {
        desired_vx = p->zoom_dir * 112.0f * u;
        p->spin_angle += dt * 11.0f;
        if (p->x <= min_x + 2.0f * u) {
            p->zoom_dir = 1.0f;
            p->jump_vy = -66.0f * u;
            p->squash_v = 4.5f;
            if (t - p->last_misc_haptic >= 0.15) {
                pet_haptic(p, s, 10, 110, 1);
                p->last_misc_haptic = t;
            }
        } else if (p->x >= max_x - 2.0f * u) {
            p->zoom_dir = -1.0f;
            p->jump_vy = -66.0f * u;
            p->squash_v = 4.5f;
            if (t - p->last_misc_haptic >= 0.15) {
                pet_haptic(p, s, 10, 110, 1);
                p->last_misc_haptic = t;
            }
        }
        p->zoom_spark_cd -= dt;
        if (p->zoom_spark_cd <= 0.0f) {
            p->zoom_spark_cd = 0.055f;
            float hue = (float)t * 5.0f;
            pet_spawn_part(p, PART_SPARKLE,
                           p->x - p->zoom_dir * 6.0f * u,
                           p->floor_y + p->jump_y - 8.0f * u,
                           -p->zoom_dir * 18.0f * u,
                           rng_uniform(&p->rng, -14.0f, 6.0f) * u,
                           155.0f + 100.0f * cosf(hue),
                           155.0f + 100.0f * cosf(hue + 2.1f),
                           155.0f + 100.0f * cosf(hue + 4.2f),
                           0.55f);
        }
        if (p->state_t >= 2.6f) {
            pet_set_state(p, PET_IDLE);
            p->wander_wait = 1.6f;
        }
        break;
    }

    case PET_SURPRISE:
        desired_vx = 0.0f;
        if (p->state_t >= 0.55f) {
            if (pet_nearest_treat(p) >= 0) pet_set_state(p, PET_FEED);
            else if (p->ball.active) pet_set_state(p, PET_PLAY);
            else pet_set_state(p, PET_IDLE);
            p->wander_wait = 1.5f;
        }
        break;
    }


    p->vx = lerpf(p->vx, desired_vx, clampf(dt * 9.0f, 0.0f, 1.0f));
    p->x = clampf(p->x + p->vx * dt, min_x, max_x);
    if (fabsf(p->vx) > 2.5f * u) {
        float target_face = p->vx > 0.0f ? 1.0f : -1.0f;
        p->facing = lerpf(p->facing, target_face, clampf(dt * 12.0f, 0.0f, 1.0f));
        p->walk_phase += dt * (4.5f + fabsf(p->vx) / fmaxf(8.0f * u, 1.0f));
        p->step_accum += fabsf(p->vx) * dt;
        if (p->step_accum > 14.0f * u && p->jump_y >= -0.5f) {
            p->step_accum = 0.0f;
            pet_spawn_part(p, PART_FOOTSTEP, p->x, p->floor_y + 0.5f * u,
                           0.0f, 0.0f, 120.0f, 210.0f, 255.0f, 0.85f);
        }
    }


    p->jump_vy += 240.0f * u * dt;
    p->jump_y += p->jump_vy * dt;
    if (p->jump_y >= 0.0f) {
        if (p->jump_vy > 22.0f * u) {
            p->squash_v -= clampf(p->jump_vy / (22.0f * u), 1.0f, 4.5f);
        }
        p->jump_y = 0.0f;
        p->jump_vy = 0.0f;
    }


    float breath = (p->state == PET_SLEEP) ? 0.0f : (0.03f * sinf((float)t * 3.1f));
    float sq_force = ((target_squash + breath) - p->squash) * 95.0f;
    p->squash_v = (p->squash_v + sq_force * dt) * expf(-9.5f * dt);
    p->squash = clampf(p->squash + p->squash_v * dt, 0.72f, 1.32f);

    p->look_x = lerpf(p->look_x, desired_look_x, clampf(dt * 10.0f, 0.0f, 1.0f));
    p->look_y = lerpf(p->look_y, desired_look_y, clampf(dt * 10.0f, 0.0f, 1.0f));
    float target_warm = (p->state == PET_SLEEP) ? 0.05f
                      : (p->state == PET_PETTING ? 1.0f : clampf(p->mood, 0.2f, 0.95f));
    p->aura_warmth = lerpf(p->aura_warmth, target_warm, clampf(dt * 2.5f, 0.0f, 1.0f));


    float face_dir = (p->facing >= 0.0f) ? 1.0f : -1.0f;
    float wag_hz = (p->state == PET_PETTING || p->state == PET_ZOOMIES) ? 11.0f
                 : (p->state == PET_PLAY || p->state == PET_CURIOUS ? 6.5f : 2.6f);
    float wag_amp = (p->state == PET_SLEEP) ? 0.4f
                  : ((p->state == PET_PETTING || p->state == PET_ZOOMIES) ? 5.2f : 2.6f);

    float anchor_x = p->x - face_dir * 8.5f * u;
    float anchor_y = p->floor_y + p->jump_y - 6.5f * u * p->squash;
    p->tail_x[0] = anchor_x;
    p->tail_y[0] = anchor_y;

    for (int i = 1; i < PET_TAIL_SEGS; i++) {
        float fi = (float)i;
        float tx, ty;
        if (p->state == PET_SLEEP) {

            float ang = -0.3f + fi * 0.52f;
            tx = p->x - face_dir * (8.5f * cosf(ang) - fi * 2.2f) * u;
            ty = p->floor_y - (3.5f - 1.0f * sinf(ang)) * u;
        } else {
            float sway = sinf((float)t * wag_hz - fi * 0.72f) * wag_amp * (0.4f + 0.25f * fi) * u;
            tx = anchor_x - face_dir * (fi * 3.9f) * u + sway * 0.45f;
            ty = anchor_y - (fi * 2.5f + 0.5f * fi * fi * 0.25f) * u + sway;
        }
        float follow = clampf(dt * (16.0f - fi * 1.4f), 0.0f, 1.0f);
        p->tail_x[i] = lerpf(p->tail_x[i], tx, follow);
        p->tail_y[i] = lerpf(p->tail_y[i], ty, follow);
    }


    for (int i = 0; i < PET_MAX_PARTICLES; i++) {
        particle_t *pt = &p->parts[i];
        if (pt->kind == PART_NONE) continue;
        pt->age += dt;
        if (pt->age >= pt->life) {
            pt->kind = PART_NONE;
            continue;
        }
        if (pt->kind == PART_HEART || pt->kind == PART_ZZZ) {
            pt->x += (pt->vx + sinf(pt->age * 4.5f + pt->phase) * 7.0f * u) * dt;
            pt->y += pt->vy * dt;
        } else if (pt->kind == PART_SPARKLE) {
            pt->vy += 38.0f * u * dt;
            pt->x += pt->vx * dt;
            pt->y += pt->vy * dt;
        } else if (pt->kind == PART_EXCLAIM) {
            pt->y += pt->vy * dt;
            pt->vy *= expf(-3.5f * dt);
        }
    }
}


static inline void blend_dot(ld_screen_t *s, int x, int y, float r, float g, float b, float a) {
    if (x < 0 || x >= s->width || y < 0 || y >= s->height || a <= 0.0f) return;
    if (a > 1.0f) a = 1.0f;
    float *d = s->px + ((size_t)y * (size_t)s->width + (size_t)x) * 3u;
    d[0] += (r - d[0]) * a;
    d[1] += (g - d[1]) * a;
    d[2] += (b - d[2]) * a;
}

static inline void add_dot(ld_screen_t *s, int x, int y, float r, float g, float b, float a) {
    if (x < 0 || x >= s->width || y < 0 || y >= s->height || a <= 0.0f) return;
    float *d = s->px + ((size_t)y * (size_t)s->width + (size_t)x) * 3u;
    d[0] = fminf(d[0] + r * a, 255.0f);
    d[1] = fminf(d[1] + g * a, 255.0f);
    d[2] = fminf(d[2] + b * a, 255.0f);
}

static void draw_ellipse(
    ld_screen_t *s,
    float cx, float cy,
    float rx, float ry,
    float r, float g, float b,
    float rim_r, float rim_g, float rim_b,
    float alpha
) {
    if (rx < 0.5f || ry < 0.5f) return;
    int x0 = (int)floorf(cx - rx - 1.5f); if (x0 < 0) x0 = 0;
    int x1 = (int)ceilf(cx + rx + 1.5f);  if (x1 > s->width) x1 = s->width;
    int y0 = (int)floorf(cy - ry - 1.5f); if (y0 < 0) y0 = 0;
    int y1 = (int)ceilf(cy + ry + 1.5f);  if (y1 > s->height) y1 = s->height;
    float inv_rx = 1.0f / rx;
    float inv_ry = 1.0f / ry;
    float edge_w = 1.0f / fmaxf(fminf(rx, ry), 1.5f);

    for (int y = y0; y < y1; y++) {
        float ny = ((float)y + 0.5f - cy) * inv_ry;
        float ny2 = ny * ny;
        if (ny2 > 1.35f) continue;
        float *row = s->px + (size_t)y * (size_t)s->width * 3u;
        for (int x = x0; x < x1; x++) {
            float nx = ((float)x + 0.5f - cx) * inv_rx;
            float d2 = nx * nx + ny2;
            if (d2 > 1.25f) continue;
            float d = sqrtf(d2);
            float cov = clampf((1.0f - d) / edge_w + 0.5f, 0.0f, 1.0f) * alpha;
            if (cov <= 0.0f) continue;

            float rim = clampf((d - 0.55f) * 2.2f, 0.0f, 1.0f);
            float shade = 1.06f - 0.18f * (ny + 0.35f) - 0.12f * d2;
            float cr = clampf(lerpf(r * shade, rim_r, rim * 0.52f), 0.0f, 255.0f);
            float cg = clampf(lerpf(g * shade, rim_g, rim * 0.52f), 0.0f, 255.0f);
            float cb = clampf(lerpf(b * shade, rim_b, rim * 0.52f), 0.0f, 255.0f);
            float *p = row + (size_t)x * 3u;
            p[0] += (cr - p[0]) * cov;
            p[1] += (cg - p[1]) * cov;
            p[2] += (cb - p[2]) * cov;
        }
    }
}

static void draw_triangle(
    ld_screen_t *s,
    float x0, float y0,
    float x1, float y1,
    float x2, float y2,
    float r, float g, float b
) {
    int bx0 = (int)floorf(fminf(x0, fminf(x1, x2))) - 1; if (bx0 < 0) bx0 = 0;
    int bx1 = (int)ceilf(fmaxf(x0, fmaxf(x1, x2))) + 1;  if (bx1 > s->width) bx1 = s->width;
    int by0 = (int)floorf(fminf(y0, fminf(y1, y2))) - 1; if (by0 < 0) by0 = 0;
    int by1 = (int)ceilf(fmaxf(y0, fmaxf(y1, y2))) + 1;  if (by1 > s->height) by1 = s->height;

    float area = (x1 - x0) * (y2 - y0) - (y1 - y0) * (x2 - x0);
    if (fabsf(area) < 1e-4f) return;
    float sgn = area > 0.0f ? 1.0f : -1.0f;

    for (int y = by0; y < by1; y++) {
        float py = (float)y + 0.5f;
        for (int x = bx0; x < bx1; x++) {
            float px = (float)x + 0.5f;
            float e0 = ((x1 - x0) * (py - y0) - (y1 - y0) * (px - x0)) * sgn;
            float e1 = ((x2 - x1) * (py - y1) - (y2 - y1) * (px - x1)) * sgn;
            float e2 = ((x0 - x2) * (py - y2) - (y0 - y2) * (px - x2)) * sgn;
            if (e0 >= -0.35f && e1 >= -0.35f && e2 >= -0.35f) {
                blend_dot(s, x, y, r, g, b, 1.0f);
            }
        }
    }
}

static void draw_pixel_bitmap(
    ld_screen_t *s,
    int cx, int cy,
    const uint8_t *rows,
    int bw, int bh,
    float r, float g, float b,
    float alpha,
    bool additive
) {
    int ox = cx - bw / 2;
    int oy = cy - bh / 2;
    for (int j = 0; j < bh; j++) {
        uint8_t bits = rows[j];
        for (int i = 0; i < bw; i++) {
            if ((bits >> (bw - 1 - i)) & 1u) {
                if (additive) add_dot(s, ox + i, oy + j, r, g, b, alpha);
                else blend_dot(s, ox + i, oy + j, r, g, b, alpha);
            }
        }
    }
}


static void pet_draw_backdrop_neon(const pet_t *p, ld_screen_t *s, float t) {
    const int w = s->width;
    const int h = s->height;
    const float inv_h = 1.0f / (float)h;
    const float floor_y = p->floor_y;
    const float u = p->unit;


    float aura_r = lerpf(42.0f, 128.0f, p->aura_warmth);
    float aura_g = lerpf(82.0f, 76.0f, p->aura_warmth);
    float aura_b = lerpf(155.0f, 148.0f, p->aura_warmth);
    if (p->state == PET_ZOOMIES) {
        aura_r = 120.0f + 75.0f * cosf(t * 4.5f);
        aura_g = 110.0f + 65.0f * cosf(t * 4.5f + 2.1f);
        aura_b = 135.0f + 85.0f * cosf(t * 4.5f + 4.2f);
    } else if (p->state == PET_PETTING) {
        aura_r = 155.0f;
        aura_g = 62.0f;
        aura_b = 118.0f;
    }

    const float spot_inv_rx = 1.0f / fmaxf(38.0f * u, 14.0f);
    static const float ramp4[4] = { 0.0f, 1.0f, 2.0f, 3.0f };
    const float32x4_t v_ramp = vld1q_f32(ramp4);
    const float32x4_t v_zero = vdupq_n_f32(0.0f);
    const float32x4_t v_one  = vdupq_n_f32(1.0f);
    const float32x4_t v_px   = vdupq_n_f32(p->x);
    const float32x4_t v_irx  = vdupq_n_f32(spot_inv_rx);

    for (int y = 0; y < h; y++) {
        float yf = (float)y;
        float ny = yf * inv_h;
        float br, bg, bb;
        float spot_y = 0.0f;

        if (yf < floor_y) {
            float sky_t = yf / fmaxf(floor_y, 1.0f);
            br = 5.0f + 13.0f * sky_t * sky_t;
            bg = 8.0f + 16.0f * sky_t * sky_t;
            bb = 20.0f + 32.0f * sky_t;
            float dy_h = fabsf(yf - floor_y);
            if (dy_h < 22.0f * u) {
                float f = 1.0f - dy_h / (22.0f * u);
                spot_y = f * f * 0.55f;
            }
        } else {
            float fl_t = (yf - floor_y) / fmaxf((float)h - floor_y, 1.0f);
            float line = expf(-((yf - floor_y) * (yf - floor_y)) / fmaxf(1.8f * u * u, 0.8f));
            br = 12.0f * (1.0f - 0.55f * fl_t) + line * (22.0f + aura_r * 0.25f);
            bg = 16.0f * (1.0f - 0.50f * fl_t) + line * (32.0f + aura_g * 0.28f);
            bb = 34.0f * (1.0f - 0.45f * fl_t) + line * (58.0f + aura_b * 0.28f);
            float dy_f = (yf - floor_y) / fmaxf(16.0f * u, 6.0f);
            float fy = fmaxf(0.0f, 1.0f - dy_f);
            spot_y = fy * fy * 0.85f;
        }
        (void)ny;

        float *row = s->px + (size_t)y * (size_t)w * 3u;
        const float32x4_t v_br = vdupq_n_f32(br);
        const float32x4_t v_bg = vdupq_n_f32(bg);
        const float32x4_t v_bb = vdupq_n_f32(bb);
        const float32x4_t v_ar = vdupq_n_f32(aura_r * spot_y);
        const float32x4_t v_ag = vdupq_n_f32(aura_g * spot_y);
        const float32x4_t v_ab = vdupq_n_f32(aura_b * spot_y);

        int x = 0;
        if (spot_y > 0.002f) {
            for (; x + 4 <= w; x += 4) {
                float32x4_t vx = vaddq_f32(vdupq_n_f32((float)x + 0.5f), v_ramp);
                float32x4_t dx = vmulq_f32(vsubq_f32(vx, v_px), v_irx);
                float32x4_t fall = vmaxq_f32(vsubq_f32(v_one, vmulq_f32(dx, dx)), v_zero);
                fall = vmulq_f32(fall, fall);
                float32x4x3_t rgb;
                rgb.val[0] = vfmaq_f32(v_br, v_ar, fall);
                rgb.val[1] = vfmaq_f32(v_bg, v_ag, fall);
                rgb.val[2] = vfmaq_f32(v_bb, v_ab, fall);
                vst3q_f32(row + (size_t)x * 3u, rgb);
            }
            for (; x < w; x++) {
                float dx = ((float)x + 0.5f - p->x) * spot_inv_rx;
                float fall = fmaxf(0.0f, 1.0f - dx * dx);
                fall *= fall;
                row[x * 3 + 0] = br + aura_r * spot_y * fall;
                row[x * 3 + 1] = bg + aura_g * spot_y * fall;
                row[x * 3 + 2] = bb + aura_b * spot_y * fall;
            }
        } else {
            float32x4x3_t rgb = {{ v_br, v_bg, v_bb }};
            for (; x + 4 <= w; x += 4) {
                vst3q_f32(row + (size_t)x * 3u, rgb);
            }
            for (; x < w; x++) {
                row[x * 3 + 0] = br;
                row[x * 3 + 1] = bg;
                row[x * 3 + 2] = bb;
            }
        }
    }


    for (int i = 0; i < PET_MAX_STARS; i++) {
        const star_t *st = &p->stars[i];
        int sx = (int)(st->nx * (float)w);
        int sy = (int)(st->ny * (float)h);
        if (sy >= (int)floor_y - 2) continue;
        float tw = 0.32f + 0.68f * (0.5f + 0.5f * sinf(t * st->speed + st->phase));
        float lum = st->bright * tw * 175.0f;
        float sr = lum * lerpf(0.78f, 1.05f, st->tint);
        float sg = lum * lerpf(0.88f, 0.96f, st->tint);
        float sb = lum * lerpf(1.15f, 0.85f, st->tint);
        add_dot(s, sx, sy, sr, sg, sb, 1.0f);
        if (st->bright > 0.78f && tw > 0.72f) {
            add_dot(s, sx - 1, sy, sr, sg, sb, 0.35f);
            add_dot(s, sx + 1, sy, sr, sg, sb, 0.35f);
            add_dot(s, sx, sy - 1, sr, sg, sb, 0.35f);
            add_dot(s, sx, sy + 1, sr, sg, sb, 0.35f);
        }
    }
}


static void pet_draw_creature(const pet_t *p, ld_screen_t *s, float t) {
    const float u = p->unit;
    const float cx = p->x;
    const float sq_y = p->squash;
    const float sq_x = 1.0f / sqrtf(fmaxf(sq_y, 0.5f));
    const float body_rx = 11.2f * u * sq_x;
    const float body_ry = 8.4f * u * sq_y;
    const float body_cy = p->floor_y + p->jump_y - body_ry * 0.92f;
    const float face = p->facing;


    float coat_r = lerpf(185.0f, 252.0f, p->aura_warmth);
    float coat_g = lerpf(216.0f, 226.0f, p->aura_warmth);
    float coat_b = lerpf(255.0f, 222.0f, p->aura_warmth);
    float rim_r = 120.0f, rim_g = 220.0f, rim_b = 255.0f;

    if (p->state == PET_SLEEP) {
        coat_r = 152.0f; coat_g = 178.0f; coat_b = 242.0f;
        rim_r = 95.0f; rim_g = 140.0f; rim_b = 255.0f;
    } else if (p->state == PET_PETTING) {
        coat_r = 255.0f; coat_g = 212.0f; coat_b = 232.0f;
        rim_r = 255.0f; rim_g = 125.0f; rim_b = 195.0f;
    } else if (p->state == PET_ZOOMIES) {
        coat_r = 215.0f + 40.0f * cosf(t * 9.0f);
        coat_g = 210.0f + 45.0f * cosf(t * 9.0f + 2.1f);
        coat_b = 215.0f + 40.0f * cosf(t * 9.0f + 4.2f);
        rim_r = 255.0f; rim_g = 215.0f; rim_b = 110.0f;
    }


    float jump_scale = clampf(1.0f + p->jump_y / fmaxf(70.0f * u, 1.0f), 0.35f, 1.0f);
    draw_ellipse(s, cx, p->floor_y + 1.0f * u,
                 11.5f * u * jump_scale, 2.3f * u * jump_scale,
                 5.0f, 8.0f, 18.0f, 8.0f, 12.0f, 24.0f, 0.65f);


    if (p->state != PET_SLEEP) {
        const int sub = 12;
        for (int s_i = sub; s_i >= 0; s_i--) {
            float frac = (float)s_i / (float)sub;
            float fidx = frac * (float)(PET_TAIL_SEGS - 1);
            int idx0 = (int)floorf(fidx);
            int idx1 = idx0 + 1;
            if (idx1 >= PET_TAIL_SEGS) { idx0 = PET_TAIL_SEGS - 1; idx1 = PET_TAIL_SEGS - 1; }
            float lt = fidx - (float)idx0;
            float tx = lerpf(p->tail_x[idx0], p->tail_x[idx1], lt);
            float ty = lerpf(p->tail_y[idx0], p->tail_y[idx1], lt);

            float plume = sinf(powf(frac, 0.78f) * PET_PI);
            float tr = (2.1f + 3.4f * plume + 0.6f * (1.0f - frac)) * u;
            float cr = lerpf(coat_r * 0.96f, 255.0f, frac * 0.78f);
            float cg = lerpf(coat_g * 0.96f, 236.0f, frac * 0.72f);
            float cb = lerpf(coat_b, 165.0f + 90.0f * (1.0f - p->aura_warmth), frac * 0.65f);
            draw_ellipse(s, tx, ty, tr, tr * 0.92f,
                         cr, cg, cb, cr * 1.03f, cg * 1.03f, cb * 1.03f, 1.0f);
        }
    }


    draw_ellipse(s, cx, body_cy, body_rx, body_ry,
                 coat_r, coat_g, coat_b, rim_r, rim_g, rim_b, 1.0f);
    draw_ellipse(s, cx + face * 1.8f * u, body_cy + 1.4f * u,
                 body_rx * 0.56f, body_ry * 0.58f,
                 255.0f, 245.0f, 248.0f, 255.0f, 238.0f, 245.0f, 0.78f);


    float trot = (fabsf(p->vx) > 2.5f * u) ? sinf(p->walk_phase) : 0.0f;
    float paw_l_x = cx - 4.8f * u + trot * 2.2f * u;
    float paw_r_x = cx + 4.8f * u - trot * 2.2f * u;
    float paw_l_y = p->floor_y + p->jump_y - (1.8f + fmaxf(0.0f, trot) * 2.4f) * u;
    float paw_r_y = p->floor_y + p->jump_y - (1.8f + fmaxf(0.0f, -trot) * 2.4f) * u;
    draw_ellipse(s, paw_l_x, paw_l_y, 2.7f * u, 2.0f * u,
                 255.0f, 236.0f, 244.0f, rim_r, rim_g, rim_b, 1.0f);
    draw_ellipse(s, paw_r_x, paw_r_y, 2.7f * u, 2.0f * u,
                 255.0f, 236.0f, 244.0f, rim_r, rim_g, rim_b, 1.0f);


    float head_bob = (p->state == PET_SLEEP) ? 3.2f * u
                   : (sinf(t * 3.1f + 0.6f) * 0.5f * u - fabsf(trot) * 0.6f * u);
    float head_x = cx + face * (p->state == PET_SLEEP ? 3.5f : 2.8f) * u + p->head_tilt * 3.0f * u;
    float head_y = body_cy - body_ry * 0.68f + head_bob;
    float head_rx = 9.4f * u * lerpf(sq_x, 1.0f, 0.45f);
    float head_ry = 8.0f * u * lerpf(sq_y, 1.0f, 0.45f);


    float ear_droop = (p->state == PET_SLEEP) ? 2.6f * u : ((p->state == PET_PETTING) ? 1.4f * u : 0.0f);
    float ear_perk = (p->state == PET_CURIOUS || p->state == PET_PLAY || p->state == PET_SURPRISE) ? 1.8f * u : 0.0f;


    float le_bx0 = head_x - 7.8f * u, le_by0 = head_y - 3.0f * u;
    float le_bx1 = head_x - 2.0f * u, le_by1 = head_y - 6.8f * u;
    float le_tip_x = head_x - (8.8f + p->ear_twitch_l * 2.2f) * u;
    float le_tip_y = head_y - (13.4f + ear_perk - ear_droop - p->ear_twitch_l * 1.4f) * u;
    draw_triangle(s, le_bx0, le_by0, le_bx1, le_by1, le_tip_x, le_tip_y, coat_r, coat_g, coat_b);
    draw_triangle(s,
                  lerpf(le_bx0, le_tip_x, 0.24f) + 1.1f * u, lerpf(le_by0, le_tip_y, 0.20f),
                  lerpf(le_bx1, le_tip_x, 0.18f) - 0.6f * u, lerpf(le_by1, le_tip_y, 0.20f) + 0.9f * u,
                  lerpf((le_bx0 + le_bx1) * 0.5f, le_tip_x, 0.68f), lerpf((le_by0 + le_by1) * 0.5f, le_tip_y, 0.68f),
                  255.0f, 152.0f, 195.0f);


    float re_bx0 = head_x + 2.0f * u, re_by0 = head_y - 6.8f * u;
    float re_bx1 = head_x + 7.8f * u, re_by1 = head_y - 3.0f * u;
    float re_tip_x = head_x + (8.8f + p->ear_twitch_r * 2.2f) * u;
    float re_tip_y = head_y - (13.4f + ear_perk - ear_droop - p->ear_twitch_r * 1.4f) * u;
    draw_triangle(s, re_bx0, re_by0, re_bx1, re_by1, re_tip_x, re_tip_y, coat_r, coat_g, coat_b);
    draw_triangle(s,
                  lerpf(re_bx0, re_tip_x, 0.18f) + 0.6f * u, lerpf(re_by0, re_tip_y, 0.20f) + 0.9f * u,
                  lerpf(re_bx1, re_tip_x, 0.24f) - 1.1f * u, lerpf(re_by1, re_tip_y, 0.20f),
                  lerpf((re_bx0 + re_bx1) * 0.5f, re_tip_x, 0.68f), lerpf((re_by0 + re_by1) * 0.5f, re_tip_y, 0.68f),
                  255.0f, 152.0f, 195.0f);


    draw_ellipse(s, head_x, head_y, head_rx, head_ry,
                 coat_r, coat_g, coat_b, rim_r, rim_g, rim_b, 1.0f);


    if (p->state == PET_SLEEP) {
        const int sub = 10;
        for (int s_i = 0; s_i <= sub; s_i++) {
            float frac = (float)s_i / (float)sub;
            float fidx = frac * (float)(PET_TAIL_SEGS - 1);
            int idx0 = (int)floorf(fidx);
            int idx1 = idx0 + 1;
            if (idx1 >= PET_TAIL_SEGS) { idx0 = PET_TAIL_SEGS - 1; idx1 = PET_TAIL_SEGS - 1; }
            float lt = fidx - (float)idx0;
            float tx = lerpf(p->tail_x[idx0], p->tail_x[idx1], lt);
            float ty = lerpf(p->tail_y[idx0], p->tail_y[idx1], lt);
            float tr = (2.1f + 2.3f * sinf(powf(frac, 0.8f) * PET_PI)) * u;
            float cr = lerpf(coat_r, 235.0f, frac * 0.5f);
            float cg = lerpf(coat_g, 220.0f, frac * 0.5f);
            float cb = lerpf(coat_b, 255.0f, frac * 0.4f);
            draw_ellipse(s, tx, ty, tr, tr * 0.82f,
                         cr, cg, cb, cr * 1.03f, cg * 1.03f, cb * 1.03f, 1.0f);
        }
    }


    float face_cx = head_x + face * 1.4f * u;
    float eye_sep = 3.8f * u;
    float eye_y = head_y - 0.5f * u;
    float el_x = face_cx - eye_sep;
    float er_x = face_cx + eye_sep;


    float blush_a = (p->state == PET_PETTING) ? 0.88f : (0.28f + 0.35f * p->mood);
    draw_ellipse(s, el_x - 1.6f * u, eye_y + 2.5f * u, 2.2f * u, 1.3f * u,
                 255.0f, 110.0f, 165.0f, 255.0f, 125.0f, 175.0f, blush_a);
    draw_ellipse(s, er_x + 1.6f * u, eye_y + 2.5f * u, 2.2f * u, 1.3f * u,
                 255.0f, 110.0f, 165.0f, 255.0f, 125.0f, 175.0f, blush_a);

    if (p->state == PET_PETTING || (p->state == PET_FEED && p->munch_timer > 0.0f)) {

        static const uint8_t HAPPY_EYE[3] = { 0x04, 0x0A, 0x11 };
        draw_pixel_bitmap(s, (int)roundf(el_x), (int)roundf(eye_y), HAPPY_EYE, 5, 3, 42.0f, 28.0f, 68.0f, 1.0f, false);
        draw_pixel_bitmap(s, (int)roundf(er_x), (int)roundf(eye_y), HAPPY_EYE, 5, 3, 42.0f, 28.0f, 68.0f, 1.0f, false);
    } else if (p->state == PET_SLEEP) {

        static const uint8_t SLEEP_EYE[3] = { 0x11, 0x0A, 0x04 };
        draw_pixel_bitmap(s, (int)roundf(el_x), (int)roundf(eye_y + 0.5f * u), SLEEP_EYE, 5, 3, 42.0f, 52.0f, 96.0f, 1.0f, false);
        draw_pixel_bitmap(s, (int)roundf(er_x), (int)roundf(eye_y + 0.5f * u), SLEEP_EYE, 5, 3, 42.0f, 52.0f, 96.0f, 1.0f, false);
    } else if (p->blink_amt > 0.55f) {

        static const uint8_t BLINK_EYE[1] = { 0x1F };
        draw_pixel_bitmap(s, (int)roundf(el_x), (int)roundf(eye_y), BLINK_EYE, 5, 1, 32.0f, 28.0f, 58.0f, 1.0f, false);
        draw_pixel_bitmap(s, (int)roundf(er_x), (int)roundf(eye_y), BLINK_EYE, 5, 1, 32.0f, 28.0f, 58.0f, 1.0f, false);
    } else {

        float er = (p->state == PET_SURPRISE ? 2.45f : 2.05f) * u;
        float gx = p->look_x * 0.95f * u;
        float gy = p->look_y * 0.75f * u;
        draw_ellipse(s, el_x + gx * 0.4f, eye_y + gy * 0.4f, er, er * 1.12f,
                     22.0f, 20.0f, 48.0f, 55.0f, 42.0f, 110.0f, 1.0f);
        draw_ellipse(s, er_x + gx * 0.4f, eye_y + gy * 0.4f, er, er * 1.12f,
                     22.0f, 20.0f, 48.0f, 55.0f, 42.0f, 110.0f, 1.0f);

        float sr = fmaxf(0.85f * u, 0.75f);
        draw_ellipse(s, el_x + gx * 0.65f - 0.55f * u, eye_y + gy * 0.65f - 0.65f * u, sr, sr,
                     255.0f, 255.0f, 255.0f, 210.0f, 245.0f, 255.0f, 1.0f);
        draw_ellipse(s, er_x + gx * 0.65f - 0.55f * u, eye_y + gy * 0.65f - 0.65f * u, sr, sr,
                     255.0f, 255.0f, 255.0f, 210.0f, 245.0f, 255.0f, 1.0f);
        if (p->state == PET_ZOOMIES || p->state == PET_SURPRISE) {
            add_dot(s, (int)roundf(el_x + 0.6f * u), (int)roundf(eye_y + 0.7f * u), 180.0f, 245.0f, 255.0f, 0.9f);
            add_dot(s, (int)roundf(er_x + 0.6f * u), (int)roundf(eye_y + 0.7f * u), 180.0f, 245.0f, 255.0f, 0.9f);
        }
    }


    int nx = (int)roundf(face_cx);
    int ny = (int)roundf(eye_y + 2.0f * u);
    blend_dot(s, nx, ny, 255.0f, 125.0f, 170.0f, 1.0f);
    if (p->state == PET_FEED && p->munch_timer > 0.0f && sinf(t * 22.0f) > 0.0f) {
        draw_ellipse(s, face_cx, eye_y + 3.5f * u, 1.5f * u, 1.2f * u,
                     220.0f, 75.0f, 115.0f, 255.0f, 130.0f, 165.0f, 1.0f);
    } else if (p->state != PET_SLEEP) {
        blend_dot(s, nx - 1, ny + 1, 75.0f, 55.0f, 95.0f, 0.85f);
        blend_dot(s, nx + 1, ny + 1, 75.0f, 55.0f, 95.0f, 0.85f);
    }
}

static void pet_draw_objects_and_particles(const pet_t *p, ld_screen_t *s, float t) {
    const float u = p->unit;


    static const uint8_t TREAT_STAR[5] = { 0x04, 0x0E, 0x1F, 0x0E, 0x04 };
    for (int i = 0; i < PET_MAX_TREATS; i++) {
        const treat_t *tr = &p->treats[i];
        if (!tr->active) continue;
        float glow = 0.82f + 0.18f * sinf(tr->phase);
        ld_screen_light(s, tr->x, tr->y, 8.5f * u, 95.0f * glow, 72.0f * glow, 16.0f);
        draw_pixel_bitmap(s, (int)roundf(tr->x), (int)roundf(tr->y), TREAT_STAR, 5, 5,
                          255.0f, 224.0f, 90.0f, 1.0f, false);
        add_dot(s, (int)roundf(tr->x), (int)roundf(tr->y), 255.0f, 255.0f, 220.0f, 0.8f);
    }


    if (p->ball.active) {
        const ball_t *b = &p->ball;
        const float br = 4.2f * u;
        for (int k = b->trail_len - 1; k >= 1; k--) {
            float fade = 1.0f - (float)k / (float)PET_BALL_TRAIL;
            ld_screen_light(s, b->trail_x[k], b->trail_y[k], br * (0.8f + 0.5f * fade),
                            55.0f * fade, 110.0f * fade, 145.0f * fade);
        }
        ld_screen_light(s, b->x, b->y, br * 2.4f, 65.0f, 115.0f, 145.0f);
        draw_ellipse(s, b->x, b->y, br, br,
                     80.0f, 235.0f, 255.0f, 255.0f, 115.0f, 235.0f, 1.0f);

        float sx = b->x + cosf(b->spin) * br * 0.48f;
        float sy = b->y + sinf(b->spin) * br * 0.48f;
        draw_ellipse(s, sx, sy, fmaxf(1.2f * u, 0.9f), fmaxf(1.2f * u, 0.9f),
                     255.0f, 155.0f, 245.0f, 255.0f, 235.0f, 255.0f, 0.95f);
    }


    static const uint8_t HEART_5X5[5] = { 0x0A, 0x1F, 0x1F, 0x0E, 0x04 };
    static const uint8_t ZZZ_4X5[5]   = { 0x0F, 0x02, 0x04, 0x08, 0x0F };
    static const uint8_t EXCLAIM_3X5[5] = { 0x02, 0x02, 0x02, 0x00, 0x02 };

    for (int i = 0; i < PET_MAX_PARTICLES; i++) {
        const particle_t *pt = &p->parts[i];
        if (pt->kind == PART_NONE) continue;
        float frac = pt->age / fmaxf(pt->life, 0.01f);
        float alpha = clampf(1.0f - frac * frac, 0.0f, 1.0f);
        int ix = (int)roundf(pt->x);
        int iy = (int)roundf(pt->y);

        switch (pt->kind) {
        case PART_HEART:
            draw_pixel_bitmap(s, ix, iy, HEART_5X5, 5, 5, pt->r, pt->g, pt->b, alpha, true);
            break;
        case PART_ZZZ:
            draw_pixel_bitmap(s, ix, iy, ZZZ_4X5, 4, 5, pt->r, pt->g, pt->b, alpha, true);
            break;
        case PART_EXCLAIM:
            draw_pixel_bitmap(s, ix, iy, EXCLAIM_3X5, 3, 5, pt->r, pt->g, pt->b, alpha, true);
            break;
        case PART_SPARKLE:
            add_dot(s, ix, iy, pt->r, pt->g, pt->b, alpha);
            add_dot(s, ix - 1, iy, pt->r, pt->g, pt->b, alpha * 0.45f);
            add_dot(s, ix + 1, iy, pt->r, pt->g, pt->b, alpha * 0.45f);
            add_dot(s, ix, iy - 1, pt->r, pt->g, pt->b, alpha * 0.45f);
            add_dot(s, ix, iy + 1, pt->r, pt->g, pt->b, alpha * 0.45f);
            break;
        case PART_FOOTSTEP:
            add_dot(s, ix, iy, pt->r, pt->g, pt->b, alpha * 0.55f);
            add_dot(s, ix + 1, iy, pt->r, pt->g, pt->b, alpha * 0.35f);
            break;
        default:
            break;
        }
    }


    if (s->width >= 64 && s->height >= 40) {
        float hearts_val = p->mood * 3.0f;
        float pulse = 0.88f + 0.12f * sinf(t * 3.5f);
        for (int i = 0; i < 3; i++) {
            float fill = clampf(hearts_val - (float)i, 0.0f, 1.0f);
            int hx = 5 + i * 7;
            int hy = 5;
            if (fill > 0.15f) {
                draw_pixel_bitmap(s, hx, hy, HEART_5X5, 5, 5,
                                  255.0f * pulse, 105.0f * pulse, 165.0f * pulse,
                                  0.25f + 0.65f * fill, true);
            } else {
                draw_pixel_bitmap(s, hx, hy, HEART_5X5, 5, 5,
                                  75.0f, 82.0f, 115.0f, 0.30f, true);
            }
        }
    }
}

static void pet_draw(ld_screen_t *s, double t, void *userdata) {
    pet_t *p = (pet_t *)userdata;
    if (!s || !s->px || s->width < 2 || s->height < 2) return;
    if (s->resized || p->w != s->width || p->h != s->height) {
        pet_resize(p, s->width, s->height);
    }

    float dt = clampf((float)s->dt, 1e-3f, 0.08f);
    pet_handle_input(p, s, t, dt);
    pet_update_world(p, s, t, dt);

    pet_draw_backdrop_neon(p, s, (float)t);
    pet_draw_creature(p, s, (float)t);
    pet_draw_objects_and_particles(p, s, (float)t);
}


static int cmp_double(const void *a, const void *b) {
    double da = *(const double *)a;
    double db = *(const double *)b;
    return (da > db) - (da < db);
}

static bool check_pet_invariants(const pet_t *p, const ld_screen_t *s) {
    if (!isfinite(p->x) || !isfinite(p->y) || !isfinite(p->vx) ||
        !isfinite(p->jump_y) || !isfinite(p->squash) || !isfinite(p->mood)) {
        return false;
    }
    if (p->x < 0.0f || p->x > (float)p->w) return false;
    for (int i = 0; i < PET_TAIL_SEGS; i++) {
        if (!isfinite(p->tail_x[i]) || !isfinite(p->tail_y[i])) return false;
    }
    for (int i = 0; i < s->width * s->height * 3; i++) {
        if (!isfinite(s->px[i])) return false;
    }
    return true;
}

static int run_self_test(void) {
    pet_t p;
    pet_init(&p, 42ULL);

    ld_screen_t s;
    memset(&s, 0, sizeof(s));
    s.width = 258;
    s.height = 144;
    s.px = alloc_aligned64((size_t)s.width * (size_t)s.height * 3u * sizeof(float));
    s.resized = true;
    s.dt = 1.0 / 30.0;
    uint8_t *u8 = alloc_aligned64((size_t)s.width * (size_t)s.height * 3u);

    double t = 0.0;
    const double dt = 1.0 / 30.0;


    for (int i = 0; i < 90; i++) {
        t += dt;
        pet_draw(&s, t, &p);
        s.resized = false;
    }
    if ((p.states_visited_mask & (1u << PET_WANDER)) == 0u) {
        fprintf(stderr, "FAIL pet did not enter WANDER\n");
        goto fail;
    }


    float start_x = p.x;
    float far_x = (p.x < 129.0f) ? 220.0f : 38.0f;
    for (int i = 0; i < 25; i++) {
        t += dt;
        s.finger_count = 1;
        s.fingers[0] = (ld_finger_t){ .id = 1, .x = far_x, .y = p.floor_y - 12.0f, .down = (i == 0), .up = false };
        pet_draw(&s, t, &p);
    }
    s.finger_count = 0;
    if ((p.states_visited_mask & (1u << PET_CURIOUS)) == 0u || fabsf(p.x - start_x) < 4.0f) {
        fprintf(stderr, "FAIL pet did not chase finger (dx=%.2f)\n", fabsf(p.x - start_x));
        goto fail;
    }


    for (int i = 0; i < 24; i++) {
        t += dt;
        s.finger_count = 1;
        s.fingers[0] = (ld_finger_t){
            .id = 2,
            .x = p.x + sinf((float)i * 0.6f) * 4.0f,
            .y = p.floor_y - 12.0f,
            .down = (i == 0),
            .up = false
        };
        pet_draw(&s, t, &p);
    }
    s.finger_count = 0;
    if ((p.states_visited_mask & (1u << PET_PETTING)) == 0u || p.hearts_spawned == 0 || p.purr_haptic_count == 0) {
        fprintf(stderr, "FAIL pet petting/purr: hearts=%llu purr=%llu\n",
                (unsigned long long)p.hearts_spawned, (unsigned long long)p.purr_haptic_count);
        goto fail;
    }


    for (int i = 0; i < 420; i++) {
        t += dt;
        pet_draw(&s, t, &p);
    }
    if (p.state != PET_SLEEP || p.zzz_spawned == 0) {
        fprintf(stderr, "FAIL pet sleep: state=%d zzz=%llu\n", (int)p.state, (unsigned long long)p.zzz_spawned);
        goto fail;
    }
    t += dt;
    s.finger_count = 1;
    s.fingers[0] = (ld_finger_t){ .id = 3, .x = p.x, .y = p.floor_y - 10.0f, .down = true, .up = false };
    pet_draw(&s, t, &p);
    s.finger_count = 0;
    if (p.state != PET_SURPRISE) {
        fprintf(stderr, "FAIL pet wake: expected SURPRISE got %d\n", (int)p.state);
        goto fail;
    }


    for (int i = 0; i < 24; i++) { t += dt; pet_draw(&s, t, &p); }
    s.key_count = 1;
    snprintf(s.keys[0], LD_KEY_LEN, "f");
    t += dt;
    pet_draw(&s, t, &p);
    s.key_count = 0;
    for (int i = 0; i < 150; i++) {
        t += dt;
        pet_draw(&s, t, &p);
    }
    if ((p.states_visited_mask & (1u << PET_FEED)) == 0u || p.treats_eaten == 0) {
        fprintf(stderr, "FAIL pet feed: eaten=%llu\n", (unsigned long long)p.treats_eaten);
        goto fail;
    }


    s.key_count = 1;
    snprintf(s.keys[0], LD_KEY_LEN, "b");
    t += dt;
    pet_draw(&s, t, &p);
    s.key_count = 0;
    for (int i = 0; i < 140; i++) {
        t += dt;
        pet_draw(&s, t, &p);
        ld_dither_f32_to_u8_neon(s.px, u8, s.width, s.height, 1.0f);
    }
    if ((p.states_visited_mask & (1u << PET_PLAY)) == 0u || p.ball_bounces == 0) {
        fprintf(stderr, "FAIL pet play/ball: bounces=%llu\n", (unsigned long long)p.ball_bounces);
        goto fail;
    }


    t += dt;
    s.finger_count = 2;
    s.fingers[0] = (ld_finger_t){ .id = 10, .x = p.x - 4.0f, .y = p.floor_y - 10.0f, .down = true, .up = false };
    s.fingers[1] = (ld_finger_t){ .id = 11, .x = p.x + 4.0f, .y = p.floor_y - 10.0f, .down = true, .up = false };
    pet_draw(&s, t, &p);
    s.finger_count = 0;
    if ((p.states_visited_mask & (1u << PET_ZOOMIES)) == 0u) {
        fprintf(stderr, "FAIL pet multi-finger tickle did not enter ZOOMIES\n");
        goto fail;
    }
    s.width = 80;
    s.height = 48;
    s.resized = true;
    for (int i = 0; i < 40; i++) {
        t += dt;
        pet_draw(&s, t, &p);
        s.resized = false;
        if (!check_pet_invariants(&p, &s)) {
            fprintf(stderr, "FAIL pet invariants violated after resize\n");
            goto fail;
        }
    }

    free(u8);
    free(s.px);
    printf("PASS dots-pet self-test (mask=0x%x hearts=%llu purr=%llu zzz=%llu treats=%llu bounces=%llu bats=%llu)\n",
           p.states_visited_mask,
           (unsigned long long)p.hearts_spawned,
           (unsigned long long)p.purr_haptic_count,
           (unsigned long long)p.zzz_spawned,
           (unsigned long long)p.treats_eaten,
           (unsigned long long)p.ball_bounces,
           (unsigned long long)p.ball_bats);
    return 0;

fail:
    free(u8);
    free(s.px);
    return 1;
}

static int run_bench(int frames, int width, int height, uint64_t seed, double fps) {
    pet_t p;
    pet_init(&p, seed);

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


    pet_draw(&s, 0.0, &p);
    s.resized = false;
    s.key_count = 1;
    snprintf(s.keys[0], LD_KEY_LEN, "b");
    pet_draw(&s, 1.0 / fps, &p);
    s.key_count = 0;

    uint64_t checksum = 0;
    for (int i = 0; i < frames; i++) {
        double t0 = ld_monotonic_sec();
        pet_draw(&s, (double)(i + 2) / fps, &p);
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

    printf("{\"toy\":\"dots-pet\",\"width\":%d,\"height\":%d,\"frames\":%d,"
           "\"draw_median_ms\":%.4f,\"total_median_ms\":%.4f,\"total_p95_ms\":%.4f,"
           "\"fps_cap\":%.1f,\"checksum\":%llu}\n",
           width, height, frames, draw_med, med, p95,
           med > 0.0 ? (1000.0 / med) : 0.0, (unsigned long long)checksum);

    free(times);
    free(draw_times);
    free(u8);
    free(s.px);
    return 0;
}

static void print_usage(FILE *out) {
    fprintf(out,
        "Usage: dots-pet [OPTIONS]\n"
        "Meet Lumi, an interactive glowing dot-matrix companion.\n"
        "Touch/drag to lure, rub Lumi to pet & purr, double-tap or 'b' for yarn ball,\n"
        "tap top edge or 'f' to feed treats, swipe fast or 'z' for zoomies!\n\n"
        "Options:\n"
        "  -L, --landscape        Request landscape orientation\n"
        "  --hdr [PEAK]           HDR peak luminance multiplier (1.2..8.0, default 4)\n"
        "  --round                Draw circular dots (default)\n"
        "  --square               Draw rounded squares instead of circles\n"
        "  --halftone             Shrink darker dots like printed halftone\n"
        "  --seed N               Deterministic PRNG seed\n"
        "  --fps FPS              Target frame rate (default 30)\n"
        "  --bench N              Run N headless benchmark frames and print JSON\n"
        "  --bench-size WxH       Dot dimensions for --bench (default 258x144)\n"
        "  --self-test            Run built-in state-machine & physics verification\n"
        "  -h, --help             Show this help\n");
}

int main(int argc, char **argv) {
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
                fprintf(stderr, "dots-pet: %s\n", err);
                return 2;
            }
        } else if (strcmp(arg, "--seed") == 0 || strncmp(arg, "--seed=", 7) == 0) {
            const char *val = (arg[6] == '=') ? (arg + 7) : ((i + 1 < argc) ? argv[++i] : NULL);
            if (!val || !*val) {
                fprintf(stderr, "dots-pet: --seed requires an integer\n");
                return 2;
            }
            char *end = NULL;
            errno = 0;
            seed = strtoull(val, &end, 0);
            if (errno != 0 || !end || *end != '\0') {
                fprintf(stderr, "dots-pet: invalid --seed '%s'\n", val);
                return 2;
            }
            has_seed = true;
        } else if (strcmp(arg, "--fps") == 0 || strncmp(arg, "--fps=", 6) == 0) {
            const char *val = (arg[5] == '=') ? (arg + 6) : ((i + 1 < argc) ? argv[++i] : NULL);
            if (!val || !*val) {
                fprintf(stderr, "dots-pet: --fps requires a number\n");
                return 2;
            }
            char *end = NULL;
            fps = strtod(val, &end);
            if (!end || *end != '\0' || !isfinite(fps) || fps <= 0.0) {
                fprintf(stderr, "dots-pet: invalid --fps '%s'\n", val);
                return 2;
            }
        } else if (strcmp(arg, "--bench") == 0) {
            if (i + 1 >= argc) {
                fprintf(stderr, "dots-pet: --bench requires frame count\n");
                return 2;
            }
            bench_frames = atoi(argv[++i]);
            if (bench_frames < 1) {
                fprintf(stderr, "dots-pet: --bench must be >= 1\n");
                return 2;
            }
        } else if (strcmp(arg, "--bench-size") == 0) {
            if (i + 1 >= argc || sscanf(argv[++i], "%dx%d", &bench_w, &bench_h) != 2 || bench_w < 8 || bench_h < 8) {
                fprintf(stderr, "dots-pet: --bench-size expects WxH (e.g. 258x144)\n");
                return 2;
            }
        } else if (strcmp(arg, "--self-test") == 0) {
            self_test = true;
        } else {
            fprintf(stderr, "dots-pet: unrecognized argument '%s'\n", arg);
            return 2;
        }
    }

    if (!has_seed) {
        seed = ld_monotonic_ns() ^ ((uint64_t)getpid() << 32) ^ 0x9e3779b97f4a7c15ULL;
    }

    if (self_test) return run_self_test();
    if (bench_frames > 0) return run_bench(bench_frames, bench_w, bench_h, seed, fps);

    pet_t pet;
    pet_init(&pet, seed);

    ld_run_opts_t opts = ld_run_opts_default();
    opts.fps = fps;
    opts.landscape = landscape;
    opts.glow = 0.14f;
    opts.gamma = 1.0f;
    opts.hdr = hdr;
    opts.round_dots = round_dots;
    opts.halftone = halftone;

    int rc = ld_run(pet_draw, &pet, &opts);
    return (rc == 0) ? 0 : 1;
}
