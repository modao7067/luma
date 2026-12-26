#include "lumadots.h"

#include <ctype.h>
#include <dirent.h>
#include <errno.h>
#include <fcntl.h>
#include <limits.h>
#include <math.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <time.h>
#include <unistd.h>

#define GW 160
#define GH 144
#define MIN_COLS 48
#define MIN_ROWS 40
#define PI_F 3.14159265358979323846f

#define MAX_FOES 36
#define MAX_ACTIVE 8
#define MAX_SHOTS 64
#define MAX_BULLETS 256
#define MAX_SPARKS 256
#define MAX_TOUCHES 16
#define MAX_CANDIDATES 4096
#define MAX_DIRS 256
#define ENOUGH_FILES 6
#define NAME_LEN 256

#define SIM_STEP (1.0 / 120.0)
#define GAP_SECONDS 0.35
#define DEAD_ZONE 0.14f
#define PLAYER_SPEED 82.0f
#define BEAM_SPEED_SHARE 0.45f
#define SPRAY_PERIOD 0.105f
#define BEAM_PERIOD 0.055f
#define DASH_SPEED 270.0f
#define DASH_SECONDS 0.17f
#define DASH_WAIT 1.1f
#define SHOT_SPEED 190.0f
#define ENERGY_FULL 100.0f
#define START_LIVES 3
#define START_Y (GH - 16.0f)
#define LOCKOUT_SECONDS 0.6f
#define MENU_TOP 42.0f
#define MENU_ROW 21.0f
#define HIST_BINS 200
#define HIST_MS 0.5

typedef struct {
    uint8_t r, g, b;
} rgb_t;

typedef struct {
    char name[NAME_LEN];
    int64_t size;
    float hp;
    rgb_t color;
    bool down;
} file_t;

typedef struct {
    int file;
    float x, y, home_x, vy, sway, phase;
    float hp, max_hp;
    int w, h;
    float fire_in, hurt;
    float spin;
    bool alive, boss, bombed;
} foe_t;

typedef struct {
    float x, y, vx, vy, life;
    rgb_t color;
} mote_t;

typedef enum { KEY_A, KEY_B, KEY_X, KEY_Y, KEY_SELECT, KEY_START, KEYS, ROLE_PAD, ROLE_FLIP, ROLE_NONE } role_t;
typedef enum { ST_READY, ST_PLAY, ST_PAUSE, ST_MENU, ST_WIN, ST_LOSE } state_t;
typedef enum { ITEM_GO, ITEM_RESTART, ITEM_MOVE, ITEM_QUIT } item_t;
typedef enum { SHOT_NONE, SHOT_SPRAY, SHOT_BEAM } shot_t;

typedef struct {
    int id;
    role_t role;
    float x, y;
} touch_t;

typedef struct {
    int w, h, screen_x, screen_w, screen_h, type, small;
    float s, k;
    float pad_x, pad_y, pad_r, travel;
    float x[KEYS], y[KEYS], r;
    float flip_x, flip_y, flip_icon;
    bool fits;
} layout_t;

typedef struct {
    uint32_t bins[HIST_BINS];
    uint32_t count;
    double sum;
} hist_t;

typedef struct {
    char dir_name[NAME_LEN];
    file_t files[MAX_FOES];
    int file_count;

    layout_t lay;
    touch_t touches[MAX_TOUCHES];
    int touch_count;
    bool analog;
    float knob;
    int sector;
    float dir_x, dir_y;
    float pressed[KEYS];
    bool held[KEYS], edge[KEYS], tapped;
    float tap_y;

    float key_x, key_y;
    double key_dir_until, key_until[KEYS];
    int nav, nav_key, menu_at;
    state_t menu_from;

    state_t state;
    double state_at, last_wall, now;
    double acc;
    uint64_t rng;

    float px, py;
    int lives, score, down_count, next_file;
    float energy, safe, fire_in, spawn_in, end_in, play_time;
    float bomb_r, bomb_x, bomb_y;
    float dash_in, dash_wait, dash_x, dash_y;
    bool beaming;
    float flash;
    bool boss_out;
    int label_file;
    float label_in;
    foe_t foes[MAX_ACTIVE];
    mote_t shots[MAX_SHOTS];
    mote_t bullets[MAX_BULLETS];
    mote_t sparks[MAX_SPARKS];
    int shot_count, bullet_count, spark_count;

    bool refit, played;
    int haptic_ms, haptic_strength, haptic_kind;
    hist_t intervals, press_wait;
    uint8_t *game;
} pocket_t;

static const rgb_t WHITE = { 240, 244, 250 };
static const rgb_t DIM = { 92, 100, 118 };
static const rgb_t CYAN = { 120, 226, 255 };
static const rgb_t AMBER = { 255, 184, 64 };
static const rgb_t RED = { 255, 74, 84 };

static const rgb_t CAPS[4] = { { 196, 34, 62 }, { 208, 142, 34 }, { 52, 104, 222 }, { 34, 150, 92 } };
static const rgb_t LIGHTS[4] = { { 255, 118, 134 }, { 255, 208, 110 }, { 138, 180, 255 }, { 116, 226, 162 } };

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

static const float SECTORS[8][2] = {
    { 1.0f, 0.0f }, { 0.70710678f, 0.70710678f }, { 0.0f, 1.0f }, { -0.70710678f, 0.70710678f },
    { -1.0f, 0.0f }, { -0.70710678f, -0.70710678f }, { 0.0f, -1.0f }, { 0.70710678f, -0.70710678f },
};

static float clampf(float v, float lo, float hi) {
    return v < lo ? lo : v > hi ? hi : v;
}

static float rnd(pocket_t *p) {
    p->rng ^= p->rng << 13;
    p->rng ^= p->rng >> 7;
    p->rng ^= p->rng << 17;
    return (float)(p->rng >> 40) / 16777216.0f;
}

static rgb_t shade(rgb_t c, float k) {
    return (rgb_t){
        (uint8_t)clampf((float)c.r * k, 0.0f, 255.0f),
        (uint8_t)clampf((float)c.g * k, 0.0f, 255.0f),
        (uint8_t)clampf((float)c.b * k, 0.0f, 255.0f),
    };
}

static void hist_add(hist_t *h, double seconds) {
    double ms = seconds * 1000.0;
    int bin = (int)(ms / HIST_MS);
    if (bin < 0) bin = 0;
    if (bin >= HIST_BINS) bin = HIST_BINS - 1;
    h->bins[bin]++;
    h->count++;
    h->sum += ms;
}

static double hist_at(const hist_t *h, double share) {
    uint32_t want = (uint32_t)ceil(share * (double)h->count);
    uint32_t seen = 0;
    for (int i = 0; i < HIST_BINS; i++) {
        seen += h->bins[i];
        if (seen >= want) return (i + 1) * HIST_MS;
    }
    return HIST_BINS * HIST_MS;
}

static rgb_t color_for_name(const char *name) {
    const char *dot = strrchr(name, '.');
    if (!dot || dot == name || !dot[1]) return (rgb_t){ 176, 184, 198 };
    uint32_t hash = 2166136261u;
    for (const char *c = dot + 1; *c; c++) {
        hash = (hash ^ (uint32_t)tolower((unsigned char)*c)) * 16777619u;
    }
    hash ^= hash >> 15;
    float hue = 40.0f + (float)(hash % 280u);
    float h = hue / 60.0f;
    float v = 235.0f, s = 0.72f;
    float x = 1.0f - fabsf(fmodf(h, 2.0f) - 1.0f);
    float hi = v, mid = v * (1.0f - s + s * x), lo = v * (1.0f - s);
    float r = lo, g = lo, b = lo;
    if (h < 1.0f) { r = hi; g = mid; }
    else if (h < 2.0f) { r = mid; g = hi; }
    else if (h < 3.0f) { g = hi; b = mid; }
    else if (h < 4.0f) { g = mid; b = hi; }
    else if (h < 5.0f) { r = mid; b = hi; }
    else { r = hi; b = mid; }
    float luma = 0.3f * r + 0.59f * g + 0.11f * b;
    if (luma < 130.0f) {
        float mix = (130.0f - luma) / (255.0f - luma);
        r += (255.0f - r) * mix;
        g += (255.0f - g) * mix;
        b += (255.0f - b) * mix;
    }
    return (rgb_t){ (uint8_t)r, (uint8_t)g, (uint8_t)b };
}

static float hp_for_size(int64_t size) {
    if (size <= 256) return 1.0f;
    return floorf(1.0f + 0.9f * log2f((float)size / 256.0f));
}

static void format_size(int64_t size, char out[16]) {
    static const char UNITS[] = "BKMGTP";
    double v = (double)size;
    int u = 0;
    while (v >= 1024.0 && u < 5) {
        v /= 1024.0;
        u++;
    }
    snprintf(out, 16, u > 0 && v < 10.0 ? "%.1f%c" : "%.0f%c", v, UNITS[u]);
}

static int cmp_big_first(const void *a, const void *b) {
    const file_t *x = a, *y = b;
    if (x->size != y->size) return x->size < y->size ? 1 : -1;
    return strcmp(x->name, y->name);
}

static int load_level(pocket_t *p, const char *path) {
    char real[PATH_MAX];
    if (!realpath(path, real)) return -1;
    const char *base = strrchr(real, '/');
    snprintf(p->dir_name, sizeof(p->dir_name), "%s", base && base[1] ? base + 1 : "/");

    file_t *found = calloc(MAX_CANDIDATES, sizeof(*found));
    char **dirs = calloc(MAX_DIRS, sizeof(*dirs));
    if (!found || !dirs) {
        free(found);
        free(dirs);
        errno = ENOMEM;
        return -1;
    }
    int count = 0, dir_count = 0, visited = 0, status = 0;
    dirs[dir_count++] = strdup(real);
    for (int d = 0; d < dir_count && visited < MAX_CANDIDATES; d++) {
        if (d > 0 && count >= ENOUGH_FILES) break;
        DIR *dir = dirs[d] ? opendir(dirs[d]) : NULL;
        if (!dir) {
            if (d == 0) {
                status = -1;
                break;
            }
            continue;
        }
        struct dirent *e;
        while (visited < MAX_CANDIDATES && (e = readdir(dir)) != NULL) {
            if (strcmp(e->d_name, ".") == 0 || strcmp(e->d_name, "..") == 0) continue;
            visited++;
            struct stat st;
            if (fstatat(dirfd(dir), e->d_name, &st, AT_SYMLINK_NOFOLLOW) != 0) continue;
            if (S_ISDIR(st.st_mode)) {
                if (e->d_name[0] == '.' || dir_count >= MAX_DIRS) continue;
                char sub[PATH_MAX];
                int n = snprintf(sub, sizeof(sub), "%s/%s", dirs[d], e->d_name);
                if (n > 0 && (size_t)n < sizeof(sub)) dirs[dir_count++] = strdup(sub);
            } else if (S_ISREG(st.st_mode) && count < MAX_CANDIDATES) {
                file_t *f = &found[count++];
                snprintf(f->name, sizeof(f->name), "%s", e->d_name);
                f->size = (int64_t)st.st_size;
            }
        }
        closedir(dir);
    }
    int saved = errno;
    for (int d = 0; d < dir_count; d++) free(dirs[d]);
    free(dirs);

    qsort(found, (size_t)count, sizeof(*found), cmp_big_first);
    p->file_count = count < MAX_FOES ? count : MAX_FOES;
    for (int i = 0; i < p->file_count; i++) {
        file_t *f = &p->files[i];
        *f = found[p->file_count - 1 - i];
        f->hp = hp_for_size(f->size);
        f->color = color_for_name(f->name);
        f->down = false;
    }
    free(found);
    errno = saved;
    return status;
}

static layout_t make_layout(int w, int h) {
    layout_t l;
    memset(&l, 0, sizeof(l));
    l.w = w;
    l.h = h;
    l.fits = w >= MIN_COLS * LD_DOTS_X && h >= MIN_ROWS * LD_DOTS_Y;
    if (!l.fits) return l;
    int tall = (int)((float)h * 0.545f);
    l.screen_w = (int)fminf((float)w, (float)tall * (float)GW / (float)GH);
    l.screen_h = (int)lroundf((float)l.screen_w * (float)GH / (float)GW);
    l.screen_x = (w - l.screen_w) / 2;
    l.s = (float)l.screen_w / (float)GW;
    l.type = (int)fmaxf(1.0f, l.s + 0.7f);

    float top = (float)l.screen_h, room = (float)(h - l.screen_h);
    float k = fminf((float)w / 180.0f, room / 136.0f);
    float side = 37.0f * k + ((float)w - 180.0f * k) * 0.08f;
    l.k = k;
    l.small = (int)fmaxf(1.0f, k + 0.7f);
    l.pad_x = side;
    l.pad_y = top + room * 0.46f;
    l.pad_r = 31.0f * k;
    l.travel = 18.0f * k;
    l.r = 12.0f * k;
    float cx = (float)w - side, cy = l.pad_y, off = 20.0f * k;
    l.x[KEY_A] = cx + off;
    l.y[KEY_A] = cy;
    l.x[KEY_B] = cx;
    l.y[KEY_B] = cy + off;
    l.x[KEY_X] = cx;
    l.y[KEY_X] = cy - off;
    l.x[KEY_Y] = cx - off;
    l.y[KEY_Y] = cy;
    float apart = fmaxf(20.0f * k, 13.0f * (float)l.small);
    l.x[KEY_SELECT] = (float)w * 0.5f - apart;
    l.x[KEY_START] = (float)w * 0.5f + apart;
    l.y[KEY_SELECT] = l.y[KEY_START] = (float)h - 22.0f * k;
    l.flip_icon = 12.0f * k + 2.5f * (float)l.small;
    l.flip_x = 5.0f * k + 2.5f * (float)l.small + l.flip_icon;
    l.flip_y = top + 12.0f * k;
    return l;
}

static void clear_inputs(pocket_t *p) {
    p->touch_count = 0;
    p->dir_x = p->dir_y = 0.0f;
    p->sector = -1;
    p->nav = p->nav_key = 0;
    p->tapped = false;
    p->key_dir_until = 0.0;
    for (int i = 0; i < KEYS; i++) {
        p->held[i] = p->edge[i] = false;
        p->key_until[i] = 0.0;
    }
}

static void set_state(pocket_t *p, state_t state) {
    p->state = state;
    p->state_at = p->now;
    p->acc = 0.0;
}

static void buzz(pocket_t *p, int ms, int strength, int kind) {
    if (kind < p->haptic_kind) return;
    p->haptic_ms = ms;
    p->haptic_strength = strength;
    p->haptic_kind = kind;
}

static void start_level(pocket_t *p) {
    p->px = GW * 0.5f;
    p->py = START_Y;
    p->lives = START_LIVES;
    p->score = 0;
    p->down_count = 0;
    p->next_file = 0;
    p->energy = ENERGY_FULL;
    p->safe = 1.0f;
    p->fire_in = 0.0f;
    p->spawn_in = 0.4f;
    p->end_in = 0.0f;
    p->play_time = 0.0f;
    p->bomb_r = -1.0f;
    p->dash_in = p->dash_wait = 0.0f;
    p->beaming = false;
    p->flash = 0.0f;
    p->boss_out = false;
    p->label_file = -1;
    p->label_in = 0.0f;
    p->shot_count = p->bullet_count = p->spark_count = 0;
    memset(p->foes, 0, sizeof(p->foes));
    for (int i = 0; i < p->file_count; i++) p->files[i].down = false;
}

static void add_spark(pocket_t *p, float x, float y, float vx, float vy, float life, rgb_t c) {
    if (p->spark_count >= MAX_SPARKS) return;
    p->sparks[p->spark_count++] = (mote_t){ x, y, vx, vy, life, c };
}

static void add_bullet(pocket_t *p, float x, float y, float angle, float speed) {
    if (p->bullet_count >= MAX_BULLETS) return;
    p->bullets[p->bullet_count++] =
        (mote_t){ x, y, cosf(angle) * speed, sinf(angle) * speed, 12.0f, RED };
}

static void spawn_foe(pocket_t *p, int file, bool boss) {
    for (int i = 0; i < MAX_ACTIVE; i++) {
        foe_t *f = &p->foes[i];
        if (f->alive) continue;
        memset(f, 0, sizeof(*f));
        float hp = p->files[file].hp;
        f->alive = true;
        f->boss = boss;
        f->file = file;
        f->max_hp = f->hp = boss ? 60.0f + hp * 9.0f : hp;
        f->w = boss ? 38 : 9 + 2 * (int)clampf(hp * 0.45f, 0.0f, 5.0f);
        f->h = boss ? 44 : f->w + 3;
        f->sway = boss ? 0.0f : 4.0f + rnd(p) * 14.0f;
        float edge = (float)f->w * 0.5f + f->sway + 2.0f;
        f->home_x = boss ? GW * 0.5f : edge + rnd(p) * (GW - 2.0f * edge);
        f->x = f->home_x;
        f->y = -(float)f->h * 0.5f - 2.0f;
        f->vy = boss ? 26.0f : 11.0f + rnd(p) * 9.0f;
        f->phase = rnd(p) * 2.0f * PI_F;
        f->fire_in = boss ? 1.6f : 0.9f + rnd(p) * 1.6f;
        return;
    }
}

static void kill_foe(pocket_t *p, foe_t *f) {
    file_t *file = &p->files[f->file];
    f->alive = false;
    file->down = true;
    p->down_count++;
    p->score += (int)(f->max_hp * 10.0f);
    p->energy = fminf(ENERGY_FULL, p->energy + 13.0f);
    p->label_file = f->file;
    p->label_in = 1.8f;
    int n = f->boss ? 110 : 14 + f->w;
    for (int i = 0; i < n; i++) {
        float a = rnd(p) * 2.0f * PI_F;
        float v = 14.0f + rnd(p) * (f->boss ? 90.0f : 52.0f);
        add_spark(p, f->x + (rnd(p) - 0.5f) * (float)f->w, f->y + (rnd(p) - 0.5f) * (float)f->h,
                  cosf(a) * v, sinf(a) * v, 0.35f + rnd(p) * (f->boss ? 1.0f : 0.5f), file->color);
    }
    if (f->boss) {
        p->bullet_count = 0;
        p->flash = 1.0f;
        p->end_in = 1.4f;
        buzz(p, 60, 255, LD_HAPTIC_HEAVY);
    }
}

static void hurt_foe(pocket_t *p, foe_t *f, float damage) {
    f->hp -= damage;
    f->hurt = 0.06f;
    if (f->hp <= 0.0f) kill_foe(p, f);
}

static void hurt_player(pocket_t *p) {
    if (p->safe > 0.0f || p->dash_in > 0.0f || p->lives <= 0 || p->end_in > 0.0f) return;
    p->lives--;
    p->safe = 1.6f;
    p->flash = 0.7f;
    buzz(p, 40, 230, LD_HAPTIC_DOUBLE);
    for (int i = 0; i < 26; i++) {
        float a = rnd(p) * 2.0f * PI_F, v = 20.0f + rnd(p) * 60.0f;
        add_spark(p, p->px, p->py, cosf(a) * v, sinf(a) * v, 0.3f + rnd(p) * 0.5f, CYAN);
    }
    int kept = 0;
    for (int i = 0; i < p->bullet_count; i++) {
        float dx = p->bullets[i].x - p->px, dy = p->bullets[i].y - p->py;
        if (dx * dx + dy * dy > 28.0f * 28.0f) p->bullets[kept++] = p->bullets[i];
    }
    p->bullet_count = kept;
    if (p->lives <= 0) p->end_in = 1.1f;
}

static void foe_fire(pocket_t *p, foe_t *f) {
    float aim = atan2f(p->py - f->y, p->px - f->x);
    if (f->boss) {
        f->spin += 0.37f;
        bool ring = f->hp < f->max_hp * 0.5f || ((int)(f->spin / 0.37f) & 3) == 0;
        if (ring) {
            for (int i = 0; i < 12; i++) {
                add_bullet(p, f->x, f->y, f->spin + (float)i * PI_F / 6.0f, 36.0f);
            }
            f->fire_in = 1.05f;
        } else {
            for (int i = -1; i <= 1; i++) add_bullet(p, f->x, f->y + 12.0f, aim + (float)i * 0.22f, 56.0f);
            f->fire_in = 0.62f;
        }
        return;
    }
    float speed = 38.0f + 14.0f * (float)p->down_count / (float)p->file_count;
    if (f->max_hp >= 9.0f) {
        for (int i = -1; i <= 1; i++) add_bullet(p, f->x, f->y, aim + (float)i * 0.3f, speed);
        f->fire_in = 2.4f + rnd(p) * 1.2f;
    } else {
        add_bullet(p, f->x, f->y, aim, speed);
        f->fire_in = 1.9f + rnd(p) * 1.6f;
    }
}

static void step_foes(pocket_t *p, float dt) {
    int active = 0;
    for (int i = 0; i < MAX_ACTIVE; i++) {
        foe_t *f = &p->foes[i];
        if (!f->alive) continue;
        active++;
        f->hurt = fmaxf(0.0f, f->hurt - dt);
        f->phase += dt * (f->boss ? 0.8f : 1.5f);
        if (f->boss) {
            if (f->y < 36.0f) {
                f->y += f->vy * dt;
                f->phase = 0.0f;
            } else {
                f->x = f->home_x + sinf(f->phase) * 44.0f;
            }
        } else {
            f->y += f->vy * dt;
            f->x = f->home_x + sinf(f->phase) * f->sway;
            if (f->y > GH + (float)f->h) f->y = -(float)f->h * 0.5f - 2.0f;
        }
        f->fire_in -= dt;
        if (f->fire_in <= 0.0f) {
            if (f->y > 4.0f && f->y < p->py - 12.0f && p->end_in <= 0.0f) foe_fire(p, f);
            else f->fire_in = 0.3f;
        }
        if (fabsf(f->x - p->px) < (float)f->w * 0.5f + 2.0f && fabsf(f->y - p->py) < (float)f->h * 0.5f + 2.0f) {
            hurt_player(p);
        }
    }
    if (p->end_in > 0.0f) return;
    p->spawn_in -= dt;
    if (p->spawn_in > 0.0f) return;
    int last = p->file_count - 1;
    int cap = 3 + (int)(3.0f * (float)p->down_count / (float)p->file_count);
    if (p->next_file < last && active < cap) {
        spawn_foe(p, p->next_file++, false);
        p->spawn_in = 0.55f;
    } else if (p->next_file == last && active == 0 && !p->boss_out) {
        spawn_foe(p, last, true);
        p->next_file++;
        p->boss_out = true;
        p->label_file = last;
        p->label_in = 2.6f;
        buzz(p, 30, 200, LD_HAPTIC_HEAVY);
    }
}

static void step_motes(mote_t *m, int *count, float dt) {
    int kept = 0;
    for (int i = 0; i < *count; i++) {
        mote_t q = m[i];
        q.x += q.vx * dt;
        q.y += q.vy * dt;
        q.life -= dt;
        if (q.life > 0.0f && q.x > -4.0f && q.x < GW + 4.0f && q.y > -6.0f && q.y < GH + 4.0f) m[kept++] = q;
    }
    *count = kept;
}

static void step_shots(pocket_t *p) {
    int kept = 0;
    for (int i = 0; i < p->shot_count; i++) {
        mote_t s = p->shots[i];
        bool spent = false;
        for (int j = 0; j < MAX_ACTIVE && !spent; j++) {
            foe_t *f = &p->foes[j];
            if (!f->alive) continue;
            if (fabsf(s.x - f->x) <= (float)f->w * 0.5f + 1.0f && fabsf(s.y - f->y) <= (float)f->h * 0.5f + 1.0f) {
                add_spark(p, s.x, s.y, (rnd(p) - 0.5f) * 40.0f, 16.0f + rnd(p) * 20.0f, 0.16f, WHITE);
                hurt_foe(p, f, 1.0f);
                spent = true;
            }
        }
        if (!spent) p->shots[kept++] = s;
    }
    p->shot_count = kept;
}

static void step_bomb(pocket_t *p, float dt) {
    if (p->bomb_r < 0.0f) return;
    p->bomb_r += 330.0f * dt;
    int kept = 0;
    for (int i = 0; i < p->bullet_count; i++) {
        mote_t b = p->bullets[i];
        if (hypotf(b.x - p->bomb_x, b.y - p->bomb_y) < p->bomb_r) {
            add_spark(p, b.x, b.y, 0.0f, -12.0f, 0.25f, AMBER);
        } else {
            p->bullets[kept++] = b;
        }
    }
    p->bullet_count = kept;
    for (int i = 0; i < MAX_ACTIVE; i++) {
        foe_t *f = &p->foes[i];
        if (!f->alive || f->bombed || hypotf(f->x - p->bomb_x, f->y - p->bomb_y) > p->bomb_r) continue;
        f->bombed = true;
        hurt_foe(p, f, 12.0f);
    }
    if (p->bomb_r > 230.0f) p->bomb_r = -1.0f;
}

static void add_shot(pocket_t *p, float x, float angle) {
    if (p->shot_count >= MAX_SHOTS) return;
    p->shots[p->shot_count++] = (mote_t){
        p->px + x, p->py - 5.0f, sinf(angle) * SHOT_SPEED, -cosf(angle) * SHOT_SPEED, 2.0f, WHITE,
    };
}

static void fire(pocket_t *p, shot_t shot) {
    if (shot == SHOT_BEAM) {
        add_shot(p, -1.5f, 0.0f);
        add_shot(p, 1.5f, 0.0f);
        p->fire_in = BEAM_PERIOD;
    } else {
        for (int i = -1; i <= 1; i++) add_shot(p, (float)i * 2.0f, (float)i * 0.13f);
        p->fire_in = SPRAY_PERIOD;
    }
}

static void start_dash(pocket_t *p) {
    if (p->dash_wait > 0.0f || (p->dir_x == 0.0f && p->dir_y == 0.0f)) return;
    float far = hypotf(p->dir_x, p->dir_y);
    p->dash_x = p->dir_x / far;
    p->dash_y = p->dir_y / far;
    p->dash_in = DASH_SECONDS;
    p->dash_wait = DASH_WAIT;
    buzz(p, 20, 170, LD_HAPTIC_CLICK);
}

static void start_bomb(pocket_t *p) {
    if (p->energy < ENERGY_FULL || p->bomb_r >= 0.0f) return;
    p->energy = 0.0f;
    p->bomb_r = 0.0f;
    p->bomb_x = p->px;
    p->bomb_y = p->py;
    p->flash = 0.5f;
    for (int i = 0; i < MAX_ACTIVE; i++) p->foes[i].bombed = false;
    buzz(p, 45, 255, LD_HAPTIC_HEAVY);
}

static void step_player(pocket_t *p, float dt, shot_t shot) {
    float speed = PLAYER_SPEED * (shot == SHOT_BEAM ? BEAM_SPEED_SHARE : 1.0f);
    float vx = p->dir_x * speed, vy = p->dir_y * speed;
    p->dash_wait = fmaxf(0.0f, p->dash_wait - dt);
    if (p->dash_in > 0.0f) {
        p->dash_in = fmaxf(0.0f, p->dash_in - dt);
        vx = p->dash_x * DASH_SPEED;
        vy = p->dash_y * DASH_SPEED;
        add_spark(p, p->px + (rnd(p) - 0.5f) * 6.0f, p->py + (rnd(p) - 0.5f) * 6.0f, 0.0f, 0.0f, 0.22f, CYAN);
    }
    p->px = clampf(p->px + vx * dt, 5.0f, GW - 5.0f);
    p->py = clampf(p->py + vy * dt, 14.0f, GH - 6.0f);
    p->energy = fminf(ENERGY_FULL, p->energy + 2.5f * dt);
    p->beaming = shot == SHOT_BEAM;
    p->fire_in -= dt;
    if (shot != SHOT_NONE && p->fire_in <= 0.0f) fire(p, shot);
}

static void step_game(pocket_t *p, float dt, shot_t shot) {
    p->play_time += dt;
    p->safe = fmaxf(0.0f, p->safe - dt);
    p->flash = fmaxf(0.0f, p->flash - dt * 3.0f);
    p->label_in = fmaxf(0.0f, p->label_in - dt);
    if (p->lives > 0) step_player(p, dt, shot);
    step_motes(p->shots, &p->shot_count, dt);
    step_motes(p->bullets, &p->bullet_count, dt);
    step_motes(p->sparks, &p->spark_count, dt);
    step_shots(p);
    step_bomb(p, dt);
    step_foes(p, dt);
    if (p->lives > 0 && p->safe <= 0.0f) {
        for (int i = 0; i < p->bullet_count; i++) {
            float dx = p->bullets[i].x - p->px, dy = p->bullets[i].y - p->py;
            if (dx * dx + dy * dy < 3.2f * 3.2f) {
                hurt_player(p);
                break;
            }
        }
    }
    if (p->end_in > 0.0f) {
        p->end_in -= dt;
        if (p->end_in <= 0.0f) set_state(p, p->lives > 0 ? ST_WIN : ST_LOSE);
    }
}

static touch_t *find_touch(pocket_t *p, int id) {
    for (int i = 0; i < p->touch_count; i++) {
        if (p->touches[i].id == id) return &p->touches[i];
    }
    return NULL;
}

static void drop_touch(pocket_t *p, int id) {
    for (int i = 0; i < p->touch_count; i++) {
        if (p->touches[i].id != id) continue;
        p->touches[i] = p->touches[--p->touch_count];
        return;
    }
}

static const touch_t *touch_on(const pocket_t *p, role_t role) {
    for (int i = 0; i < p->touch_count; i++) {
        if (p->touches[i].role == role) return &p->touches[i];
    }
    return NULL;
}

static role_t role_at(const pocket_t *p, float x, float y) {
    const layout_t *l = &p->lay;
    float top = (float)l->screen_h;
    if (y < top) return ROLE_NONE;
    if (y < top + 25.0f * l->k && x < l->flip_x + l->flip_icon + 10.0f * l->k) return ROLE_FLIP;
    for (int i = KEY_SELECT; i <= KEY_START; i++) {
        if (fabsf(x - l->x[i]) < 16.0f * l->k && fabsf(y - l->y[i]) < 16.0f * l->k) return (role_t)i;
    }
    if (x < (float)l->w * 0.5f && hypotf(x - l->pad_x, y - l->pad_y) < l->pad_r * 1.6f) {
        return touch_on(p, ROLE_PAD) ? ROLE_NONE : ROLE_PAD;
    }
    role_t best = ROLE_NONE;
    float near = l->r * 2.1f;
    for (int i = KEY_A; i <= KEY_Y; i++) {
        float d = hypotf(x - l->x[i], y - l->y[i]);
        if (d >= near) continue;
        near = d;
        best = (role_t)i;
    }
    return best;
}

static void flip_pad(pocket_t *p) {
    p->analog = !p->analog;
    p->sector = -1;
}

static void press(pocket_t *p, const ld_finger_t *f) {
    drop_touch(p, f->id);
    if (p->touch_count >= MAX_TOUCHES) return;
    role_t role = role_at(p, f->x, f->y);
    p->touches[p->touch_count++] = (touch_t){ f->id, role, f->x, f->y };
    if (role < KEYS) {
        p->edge[role] = true;
        buzz(p, 10, 110, LD_HAPTIC_CLICK);
    } else if (role == ROLE_FLIP) {
        flip_pad(p);
        buzz(p, 14, 150, LD_HAPTIC_CLICK);
    } else if (role == ROLE_NONE && f->y < (float)p->lay.screen_h) {
        p->tapped = true;
        p->tap_y = f->y / p->lay.s;
    }
}

static bool read_touches(pocket_t *p, const ld_screen_t *s) {
    bool lost = false;
    for (size_t i = 0; i < s->finger_count; i++) {
        const ld_finger_t *f = &s->fingers[i];
        if (f->down) {
            press(p, f);
            hist_add(&p->press_wait, fmax(0.0, p->now - f->down_time));
        }
        touch_t *t = find_touch(p, f->id);
        if (t) {
            t->x = f->x;
            t->y = f->y;
        }
        if (f->up) {
            drop_touch(p, f->id);
            lost = lost || f->cancelled;
        }
    }
    for (int i = p->touch_count - 1; i >= 0; i--) {
        bool seen = false;
        for (size_t j = 0; j < s->finger_count && !seen; j++) {
            seen = s->fingers[j].id == p->touches[i].id && !s->fingers[j].up;
        }
        if (!seen) drop_touch(p, p->touches[i].id);
    }
    return lost;
}

static void tap_key(pocket_t *p, role_t key) {
    p->edge[key] = true;
    p->key_until[key] = p->now + 0.45;
}

static void read_keys(pocket_t *p, const ld_screen_t *s) {
    static const struct { const char *name; float x, y; } DIRS[8] = {
        { "left", -1, 0 }, { "right", 1, 0 }, { "up", 0, -1 }, { "down", 0, 1 },
        { "a", -1, 0 }, { "d", 1, 0 }, { "w", 0, -1 }, { "s", 0, 1 },
    };
    static const struct { const char *name; role_t key; } MAP[10] = {
        { " ", KEY_A }, { "l", KEY_A }, { "k", KEY_B }, { "i", KEY_X }, { "j", KEY_Y },
        { "enter", KEY_START }, { "p", KEY_START }, { "tab", KEY_SELECT }, { "m", KEY_SELECT }, { "backspace", KEY_B },
    };
    p->nav_key = 0;
    for (size_t i = 0; i < s->key_count; i++) {
        const char *k = s->keys[i];
        for (int d = 0; d < 8; d++) {
            if (strcmp(k, DIRS[d].name) != 0) continue;
            if (p->state == ST_MENU) {
                p->nav_key = (int)DIRS[d].y;
                continue;
            }
            bool again = p->now < p->key_dir_until && p->key_x == DIRS[d].x && p->key_y == DIRS[d].y;
            p->key_x = DIRS[d].x;
            p->key_y = DIRS[d].y;
            p->key_dir_until = p->now + (again ? 0.12 : 0.45);
        }
        for (int m = 0; m < 10; m++) {
            if (strcmp(k, MAP[m].name) == 0) tap_key(p, MAP[m].key);
        }
        if (strcmp(k, "t") == 0) flip_pad(p);
    }
}

static void read_pad(pocket_t *p, float dx, float dy) {
    float far = hypotf(dx, dy);
    if (p->analog) {
        float push = far / p->lay.travel;
        if (push <= DEAD_ZONE) return;
        float v = fminf(1.0f, (push - DEAD_ZONE) / (0.9f - DEAD_ZONE));
        p->dir_x = dx / far * v;
        p->dir_y = dy / far * v;
        return;
    }
    if (far < 5.0f * p->lay.k) {
        p->sector = -1;
        return;
    }
    float turn = atan2f(dy, dx) / (PI_F * 0.25f);
    int sector = (int)lroundf(turn) & 7;
    if (p->sector >= 0 && fabsf(remainderf(turn - (float)p->sector, 8.0f)) < 0.6f) sector = p->sector;
    if (sector != p->sector) buzz(p, 8, 60, LD_HAPTIC_CUSTOM);
    p->sector = sector;
    p->dir_x = SECTORS[sector][0];
    p->dir_y = SECTORS[sector][1];
}

static void read_controls(pocket_t *p) {
    for (int i = 0; i < KEYS; i++) p->held[i] = touch_on(p, (role_t)i) != NULL || p->now < p->key_until[i];
    p->dir_x = p->dir_y = 0.0f;
    const touch_t *t = touch_on(p, ROLE_PAD);
    if (t) {
        read_pad(p, t->x - p->lay.pad_x, t->y - p->lay.pad_y);
        return;
    }
    p->sector = -1;
    if (p->now < p->key_dir_until) {
        p->dir_x = p->key_x;
        p->dir_y = p->key_y;
    }
}

static void pause_game(pocket_t *p) {
    clear_inputs(p);
    set_state(p, ST_PAUSE);
}

static int menu_items(const pocket_t *p, item_t out[4]) {
    int n = 0;
    out[n++] = ITEM_GO;
    if (p->menu_from == ST_PLAY || p->menu_from == ST_PAUSE) out[n++] = ITEM_RESTART;
    out[n++] = ITEM_MOVE;
    out[n++] = ITEM_QUIT;
    return n;
}

static const char *item_name(const pocket_t *p, item_t item) {
    switch (item) {
        case ITEM_GO:
            if (p->menu_from == ST_READY) return "PLAY";
            return p->menu_from == ST_WIN || p->menu_from == ST_LOSE ? "AGAIN" : "RESUME";
        case ITEM_RESTART: return "RESTART";
        case ITEM_MOVE: return p->analog ? "MOVE STICK" : "MOVE D-PAD";
        case ITEM_QUIT: return "QUIT";
    }
    return "";
}

static void play(pocket_t *p, bool fresh) {
    if (fresh) {
        p->played = true;
        start_level(p);
    }
    set_state(p, ST_PLAY);
}

static bool use_menu(pocket_t *p) {
    item_t items[4];
    int count = menu_items(p, items);
    int nav = p->dir_y > 0.5f ? 1 : p->dir_y < -0.5f ? -1 : 0;
    int step = p->nav_key ? p->nav_key : nav != p->nav ? nav : 0;
    p->nav = nav;
    if (step) {
        p->menu_at = (p->menu_at + step + count) % count;
        buzz(p, 8, 60, LD_HAPTIC_CUSTOM);
    }
    if (p->edge[KEY_B] || p->edge[KEY_SELECT]) {
        set_state(p, p->menu_from);
        return true;
    }
    bool go = p->edge[KEY_A] || p->edge[KEY_START];
    if (p->tapped) {
        int row = (int)floorf((p->tap_y - MENU_TOP) / MENU_ROW);
        if (row >= 0 && row < count) {
            p->menu_at = row;
            go = true;
        }
    }
    if (!go) return true;
    switch (items[p->menu_at]) {
        case ITEM_GO: play(p, p->menu_from != ST_PLAY && p->menu_from != ST_PAUSE); break;
        case ITEM_RESTART: play(p, true); break;
        case ITEM_MOVE: flip_pad(p); break;
        case ITEM_QUIT: return false;
    }
    return true;
}

static bool act_on_buttons(pocket_t *p) {
    bool go = p->edge[KEY_A] || p->edge[KEY_START] || p->tapped;
    if (p->state == ST_MENU) return use_menu(p);
    if (p->edge[KEY_SELECT]) {
        p->menu_from = p->state;
        p->menu_at = 0;
        clear_inputs(p);
        set_state(p, ST_MENU);
        return true;
    }
    switch (p->state) {
        case ST_READY:
            if (go) play(p, true);
            break;
        case ST_PLAY:
            if (p->edge[KEY_START]) {
                pause_game(p);
            } else if (p->lives > 0) {
                if (p->edge[KEY_B]) start_bomb(p);
                if (p->edge[KEY_Y]) start_dash(p);
            }
            break;
        case ST_PAUSE:
            if (go) play(p, false);
            break;
        case ST_WIN:
        case ST_LOSE:
            if (go && p->now - p->state_at >= LOCKOUT_SECONDS) play(p, true);
            break;
        case ST_MENU:
            break;
    }
    return true;
}

static void put(pocket_t *p, int x, int y, rgb_t c) {
    if ((unsigned)x >= (unsigned)p->lay.screen_w || (unsigned)y >= (unsigned)p->lay.screen_h) return;
    uint8_t *d = &p->game[((size_t)y * (size_t)p->lay.screen_w + (size_t)x) * 3u];
    d[0] = c.r;
    d[1] = c.g;
    d[2] = c.b;
}

static void box(pocket_t *p, int x, int y, int w, int h, rgb_t c) {
    for (int j = 0; j < h; j++) {
        for (int i = 0; i < w; i++) put(p, x + i, y + j, c);
    }
}

static int at(const pocket_t *p, float world) {
    return (int)lroundf(world * p->lay.s);
}

static int text_length(const char *s) {
    int n = 0;
    for (; *s; s++) n += ((unsigned char)*s & 0xC0u) != 0x80u;
    return n;
}

static void text(pocket_t *p, int x, int y, const char *s, int size, rgb_t c) {
    for (; *s; s++) {
        unsigned char ch = (unsigned char)*s;
        if ((ch & 0xC0u) == 0x80u) continue;
        uint16_t bits = 000200;
        if (ch >= 'a' && ch <= 'z') bits = GLYPHS[ch - 'a' + 'A' - 32];
        else if (ch >= 32 && ch < 96) bits = GLYPHS[ch - 32];
        for (int i = 0; i < 15; i++) {
            if (bits >> (14 - i) & 1) box(p, x + (i % 3) * size, y + (i / 3) * size, size, size, c);
        }
        x += 4 * size;
    }
}

static int wide(const char *s, int size) {
    return (text_length(s) * 4 - 1) * size;
}

static int fit_size(const pocket_t *p, const char *s, int most) {
    int size = most;
    while (size > 1 && wide(s, size) > p->lay.screen_w * 94 / 100) size--;
    return size;
}

static void text_mid(pocket_t *p, float y, const char *s, int size, rgb_t c) {
    size = fit_size(p, s, size);
    text(p, (p->lay.screen_w - wide(s, size)) / 2, at(p, y), s, size, c);
}

static void text_right(pocket_t *p, int x, int y, const char *s, int size, rgb_t c) {
    text(p, x - wide(s, size), y, s, size, c);
}

static void fit_name(const char *name, int room, char *out, size_t cap) {
    if (text_length(name) <= room) {
        snprintf(out, cap, "%s", name);
        return;
    }
    const char *dot = strrchr(name, '.');
    int tail = dot && dot != name && text_length(dot) <= 7 ? text_length(dot) : 0;
    int keep = room - tail - 2;
    size_t bytes = 0;
    for (int seen = 0; name[bytes]; bytes++) {
        if (((unsigned char)name[bytes] & 0xC0u) != 0x80u && seen++ == keep) break;
    }
    snprintf(out, cap, "%.*s..%s", (int)bytes, name, tail ? dot : "");
}

static void draw_file(pocket_t *p, const foe_t *f) {
    float s = p->lay.s;
    rgb_t c = p->files[f->file].color;
    int w = (int)fmaxf(5.0f, roundf((float)f->w * s)), h = (int)fmaxf(7.0f, roundf((float)f->h * s));
    int x0 = (int)lroundf(f->x * s - (float)w * 0.5f);
    int y0 = (int)lroundf(f->y * s - (float)h * 0.5f);
    int thin = (int)fmaxf(1.0f, s + 0.35f);
    int gap = (int)fmaxf(3.0f, roundf(3.0f * s));
    int fold = f->boss ? w / 4 : w / 3;
    float left = clampf(f->hp / f->max_hp, 0.0f, 1.0f);
    int full_from = h - thin - (int)ceilf((float)(h - 2 * thin) * left);
    for (int y = 0; y < h; y++) {
        for (int x = 0; x < w; x++) {
            int cut = x - (w - 1 - fold) - y;
            if (cut > 0) continue;
            bool edge = x < thin || y < thin || x >= w - thin || y >= h - thin || cut > -thin;
            bool flap = !edge && x > w - 1 - fold && y <= fold;
            bool line = !edge && !flap && x > thin && x < w - 1 - thin && y % gap >= gap - thin && y > fold / 2;
            float k = edge ? 1.0f : flap ? 0.62f : y >= full_from ? (line ? 0.24f : 0.52f) : (line ? 0.20f : 0.07f);
            put(p, x0 + x, y0 + y, f->hurt > 0.0f ? shade(WHITE, edge ? 1.0f : 0.7f) : shade(c, k));
        }
    }
}

static void draw_ship(pocket_t *p) {
    float s = p->lay.s;
    int cx = at(p, p->px), cy = at(p, p->py);
    int reach = (int)ceilf(8.0f * s);
    float flame = 5.8f + (float)((int)(p->play_time * 30.0f) & 1);
    for (int y = -reach; y <= reach; y++) {
        for (int x = -reach; x <= reach; x++) {
            float a = fabsf((float)x) / s, v = (float)y / s;
            bool body = v >= -4.5f && v <= 3.6f && a <= 0.55f + (v + 4.5f) * 0.17f;
            bool wing = a <= 4.5f && v >= 0.55f * a - 0.3f && v <= 2.3f + 0.5f * a;
            bool glass = a <= 0.62f && v >= -2.4f && v <= 0.9f;
            if (glass) put(p, cx + x, cy + y, CYAN);
            else if (body || wing) put(p, cx + x, cy + y, WHITE);
            else if (a <= 0.62f && v > 3.6f && v <= flame) put(p, cx + x, cy + y, shade(AMBER, 1.7f - 0.22f * v));
        }
    }
    if (p->beaming) {
        int core = (int)fmaxf(1.0f, roundf(s));
        box(p, cx - core, cy - core, 2 * core + 1, 2 * core + 1, RED);
        put(p, cx, cy, WHITE);
    }
}

static void draw_bullet(pocket_t *p, const mote_t *b) {
    float r = fmaxf(1.5f, 1.55f * p->lay.s);
    float inner = r * 0.45f;
    int cx = at(p, b->x), cy = at(p, b->y), reach = (int)r;
    for (int y = -reach; y <= reach; y++) {
        for (int x = -reach; x <= reach; x++) {
            float d = (float)(x * x + y * y);
            if (d <= r * r) put(p, cx + x, cy + y, d <= inner * inner ? WHITE : RED);
        }
    }
}

static void draw_world(pocket_t *p) {
    int unit = (int)fmaxf(1.0f, p->lay.s + 0.35f);
    for (int i = 0; i < 44; i++) {
        uint32_t h = (uint32_t)i * 2654435761u;
        float speed = 6.0f + (float)(h >> 28);
        float y = fmodf((float)((h >> 12) % GH) + (p->play_time + (float)p->acc) * speed, GH);
        put(p, at(p, (float)((h >> 4) % GW)), at(p, y), shade(DIM, 0.18f + 0.02f * (float)(h >> 28)));
    }
    for (int i = 0; i < p->spark_count; i++) {
        const mote_t *m = &p->sparks[i];
        box(p, at(p, m->x), at(p, m->y), unit, unit, shade(m->color, clampf(m->life * 3.0f, 0.15f, 1.0f)));
    }
    for (int i = 0; i < MAX_ACTIVE; i++) {
        if (p->foes[i].alive) draw_file(p, &p->foes[i]);
    }
    int length = (int)fmaxf(3.0f, roundf(4.0f * p->lay.s));
    for (int i = 0; i < p->shot_count; i++) {
        int x = at(p, p->shots[i].x) - unit / 2, y = at(p, p->shots[i].y);
        for (int j = 0; j < length; j++) {
            float t = (float)j / (float)length;
            box(p, x, y + j, unit, 1, j < unit ? WHITE : shade(CYAN, 1.1f - t));
        }
    }
    if (p->lives > 0 && (p->safe <= 0.0f || ((int)(p->safe * 14.0f) & 1) == 0)) draw_ship(p);
    for (int i = 0; i < p->bullet_count; i++) draw_bullet(p, &p->bullets[i]);
    if (p->bomb_r >= 0.0f) {
        float cx = p->bomb_x * p->lay.s, cy = p->bomb_y * p->lay.s;
        float r1 = p->bomb_r * p->lay.s, r0 = fmaxf(0.0f, r1 - 5.0f * p->lay.s);
        for (int y = 0; y < p->lay.screen_h; y++) {
            for (int x = 0; x < p->lay.screen_w; x++) {
                float dx = (float)x - cx, dy = (float)y - cy, d = dx * dx + dy * dy;
                if (d <= r1 * r1 && d > r0 * r0) put(p, x, y, shade(AMBER, 0.2f + 0.8f * (sqrtf(d) - r0) / (r1 - r0)));
            }
        }
    }
}

static void draw_hud(pocket_t *p) {
    const layout_t *l = &p->lay;
    char line[64];
    int size = l->type, m = at(p, 3.0f), right = l->screen_w - m;
    snprintf(line, sizeof(line), "%d", p->score);
    text(p, m, m, line, size, WHITE);
    snprintf(line, sizeof(line), "%d/%d", p->down_count, p->file_count);
    text_right(p, right, m, line, size, DIM);
    for (int i = 0; i < START_LIVES; i++) {
        box(p, l->screen_w / 2 + (i * 6 - 8) * size, m + size, 4 * size, 3 * size, i < p->lives ? CYAN : shade(DIM, 0.35f));
    }
    for (int i = 0; i < MAX_ACTIVE; i++) {
        const foe_t *f = &p->foes[i];
        if (!f->alive || !f->boss) continue;
        float left = clampf(f->hp / f->max_hp, 0.0f, 1.0f);
        box(p, m, m + 7 * size, right - m, size, shade(DIM, 0.4f));
        box(p, m, m + 7 * size, (int)((float)(right - m) * left), size, p->files[f->file].color);
    }
    if (p->label_in > 0.0f && p->label_file >= 0) {
        const file_t *f = &p->files[p->label_file];
        char bytes[16], name[NAME_LEN + 8];
        format_size(f->size, bytes);
        fit_name(f->name, (right - m) / (4 * size) - text_length(bytes) - 1, name, sizeof(name));
        float k = clampf(p->label_in * 2.5f, 0.0f, 1.0f);
        int y = l->screen_h - m - 5 * size;
        text(p, m, y, name, size, shade(f->color, k));
        text_right(p, right, y, bytes, size, shade(DIM, k));
    }
}

static void dim_game(pocket_t *p, unsigned share) {
    size_t n = (size_t)p->lay.screen_w * (size_t)p->lay.screen_h * 3u;
    for (size_t i = 0; i < n; i++) p->game[i] = (uint8_t)(p->game[i] / share);
}

static void draw_notice(pocket_t *p, const char *title, rgb_t color, const char *go) {
    dim_game(p, 5);
    text_mid(p, 44.0f, title, 3 * p->lay.type, color);
    text_mid(p, 80.0f, go, 2 * p->lay.type, WHITE);
    text_mid(p, 104.0f, "SELECT FOR MENU", p->lay.type, DIM);
}

static void draw_menu(pocket_t *p) {
    dim_game(p, 7);
    item_t items[4];
    int count = menu_items(p, items);
    int size = fit_size(p, "> MOVE D-PAD", 2 * p->lay.type);
    int x = (p->lay.screen_w - wide("> MOVE D-PAD", size)) / 2;
    text_mid(p, 18.0f, "MENU", 2 * p->lay.type, DIM);
    for (int i = 0; i < count; i++) {
        bool on = i == p->menu_at;
        int y = at(p, MENU_TOP + MENU_ROW * ((float)i + 0.5f)) - 5 * size / 2;
        if (on) text(p, x, y, ">", size, AMBER);
        text(p, x + 8 * size, y, item_name(p, items[i]), size, on ? WHITE : DIM);
    }
}

static void draw_ready(pocket_t *p) {
    int size = p->lay.type, room = p->lay.screen_w * 94 / 100 / (4 * size);
    char name[NAME_LEN + 8], bytes[16], line[NAME_LEN + 32];
    fit_name(p->dir_name, room, name, sizeof(name));
    text_mid(p, 24.0f, name, 2 * size, WHITE);
    snprintf(line, sizeof(line), "%d FILE%s", p->file_count, p->file_count == 1 ? "" : "S");
    text_mid(p, 44.0f, line, size, DIM);
    const file_t *boss = &p->files[p->file_count - 1];
    format_size(boss->size, bytes);
    fit_name(boss->name, room - text_length(bytes) - 7, name, sizeof(name));
    snprintf(line, sizeof(line), "BOSS %s %s", name, bytes);
    text_mid(p, 56.0f, line, size, boss->color);
    if (fmod(p->now - p->state_at, 1.1) < 0.75) text_mid(p, 76.0f, "PRESS START", 2 * size, AMBER);
    int mid = p->lay.screen_w / 2, gap = 9 * size;
    text_mid(p, 96.0f, "BEAM", size, LIGHTS[KEY_X]);
    text_right(p, mid - gap, at(p, 105.0f), "DASH", size, LIGHTS[KEY_Y]);
    text(p, mid + gap, at(p, 105.0f), "SPRAY", size, LIGHTS[KEY_A]);
    text_mid(p, 114.0f, "BOMB", size, LIGHTS[KEY_B]);
}

static void draw_game(pocket_t *p) {
    size_t n = (size_t)p->lay.screen_w * (size_t)p->lay.screen_h;
    for (size_t i = 0; i < n; i++) {
        p->game[i * 3 + 0] = 8;
        p->game[i * 3 + 1] = 11;
        p->game[i * 3 + 2] = 19;
    }
    draw_world(p);
    if (p->state == ST_READY) {
        draw_ready(p);
        return;
    }
    if (p->flash > 0.0f) {
        rgb_t c = p->lives > 0 && p->safe > 1.0f ? RED : AMBER;
        int k = (int)(p->flash * 70.0f);
        for (size_t i = 0; i < n; i++) {
            uint8_t *d = &p->game[i * 3];
            d[0] = (uint8_t)(d[0] + (c.r - d[0]) * k / 255);
            d[1] = (uint8_t)(d[1] + (c.g - d[1]) * k / 255);
            d[2] = (uint8_t)(d[2] + (c.b - d[2]) * k / 255);
        }
    }
    if (p->state != ST_MENU || p->menu_from != ST_READY) draw_hud(p);
    if (p->state == ST_PAUSE) draw_notice(p, "PAUSED", WHITE, "PRESS START");
    if (p->state == ST_WIN) draw_notice(p, "ALL CLEAR", AMBER, "PLAY AGAIN");
    if (p->state == ST_LOSE) draw_notice(p, "GAME OVER", RED, "TRY AGAIN");
    if (p->state == ST_MENU) draw_menu(p);
}

static void dot(ld_screen_t *s, int x, int y, rgb_t c) {
    if ((unsigned)x >= (unsigned)s->width || (unsigned)y >= (unsigned)s->height) return;
    float *d = &s->px[((size_t)y * (size_t)s->width + (size_t)x) * 3u];
    d[0] = (float)c.r;
    d[1] = (float)c.g;
    d[2] = (float)c.b;
}

static void disc(ld_screen_t *s, float cx, float cy, float r, rgb_t c, rgb_t light) {
    cx = roundf(cx);
    cy = roundf(cy);
    r = roundf(r);
    for (int y = (int)floorf(cy - r); y <= (int)ceilf(cy + r); y++) {
        for (int x = (int)floorf(cx - r); x <= (int)ceilf(cx + r); x++) {
            float dx = (float)x + 0.5f - cx, dy = (float)y + 0.5f - cy;
            float d2 = dx * dx + dy * dy;
            if (d2 > r * r) continue;
            bool lit = d2 > (r - 2.2f) * (r - 2.2f) && dx + dy < -0.55f * r;
            dot(s, x, y, lit ? light : c);
        }
    }
}

static void ring(ld_screen_t *s, float cx, float cy, float r1, float thick, float share, rgb_t on, rgb_t off) {
    cx = roundf(cx);
    cy = roundf(cy);
    r1 = roundf(r1);
    float r0 = r1 - thick;
    for (int y = (int)floorf(cy - r1); y <= (int)ceilf(cy + r1); y++) {
        for (int x = (int)floorf(cx - r1); x <= (int)ceilf(cx + r1); x++) {
            float dx = (float)x + 0.5f - cx, dy = (float)y + 0.5f - cy;
            float d = hypotf(dx, dy);
            if (d < r0 || d > r1) continue;
            float turn = atan2f(dx, -dy) / (2.0f * PI_F);
            if (turn < 0.0f) turn += 1.0f;
            dot(s, x, y, turn < share ? on : off);
        }
    }
}

static void capsule(ld_screen_t *s, float ax, float ay, float bx, float by, float r, rgb_t c) {
    float ux = bx - ax, uy = by - ay, len2 = ux * ux + uy * uy;
    for (int y = (int)floorf(fminf(ay, by) - r); y <= (int)ceilf(fmaxf(ay, by) + r); y++) {
        for (int x = (int)floorf(fminf(ax, bx) - r); x <= (int)ceilf(fmaxf(ax, bx) + r); x++) {
            float dx = (float)x + 0.5f - ax, dy = (float)y + 0.5f - ay;
            float t = len2 > 0.0f ? clampf((dx * ux + dy * uy) / len2, 0.0f, 1.0f) : 0.0f;
            dx -= ux * t;
            dy -= uy * t;
            if (dx * dx + dy * dy <= r * r) dot(s, x, y, c);
        }
    }
}

static void print(ld_screen_t *s, int x, int y, const char *text, int size, rgb_t c) {
    for (; *text; text++, x += 4 * size) {
        uint16_t bits = GLYPHS[(unsigned char)*text - 32];
        for (int i = 0; i < 15; i++) {
            if (!(bits >> (14 - i) & 1)) continue;
            for (int j = 0; j < size * size; j++) dot(s, x + (i % 3) * size + j % size, y + (i / 3) * size + j / size, c);
        }
    }
}

static void draw_key(const pocket_t *p, ld_screen_t *s, role_t key, float fill) {
    const layout_t *l = &p->lay;
    float down = p->pressed[key], x = roundf(l->x[key]), y = roundf(l->y[key]), r = roundf(l->r);
    float lift = roundf(3.0f * l->k * (1.0f - down));
    rgb_t cap = shade(CAPS[key], 1.0f + 0.3f * down), empty = shade(CAPS[key], 0.26f);
    bool full = fill >= 1.0f;
    disc(s, x, y, r, shade(CAPS[key], full ? 0.38f : 0.14f), shade(CAPS[key], full ? 0.38f : 0.14f));
    disc(s, x, y - lift, r, full ? cap : empty, full ? LIGHTS[key] : shade(CAPS[key], 0.5f));
    if (!full) {
        float level = y - lift + r - 2.0f * r * fill;
        for (int j = (int)ceilf(level); j < (int)(y - lift + r); j++) {
            for (int i = (int)(x - r); i < (int)(x + r); i++) {
                float dx = (float)i + 0.5f - x, dy = (float)j + 0.5f - (y - lift);
                if (dx * dx + dy * dy <= r * r) dot(s, i, j, shade(CAPS[key], 0.6f));
            }
        }
    }
}

static bool in_cross(float x, float y, float arm, float half, float round) {
    x = fabsf(x);
    y = fabsf(y);
    float along = fmaxf(x, y), across = fminf(x, y);
    if (along > arm || across > half) return false;
    float ex = along - (arm - round), ey = across - (half - round);
    return ex <= 0.0f || ey <= 0.0f || ex * ex + ey * ey <= round * round;
}

static void draw_cross(const pocket_t *p, ld_screen_t *s, float cx, float cy) {
    float k = p->lay.k, arm = roundf(27.0f * k), half = roundf(9.0f * k), round = 2.5f * k;
    int tx = p->dir_x > 0.3f ? 1 : p->dir_x < -0.3f ? -1 : 0, ty = p->dir_y > 0.3f ? 1 : p->dir_y < -0.3f ? -1 : 0;
    bool down = tx || ty;
    float lift = roundf(down ? k : 3.0f * k);
    rgb_t cap = { 84, 87, 100 }, wall = { 32, 33, 39 };
    int reach = (int)arm + 1;
    for (int pass = 0; pass < 2; pass++) {
        for (int j = -reach; j < reach; j++) {
            for (int i = -reach; i < reach; i++) {
                float x = (float)i + 0.5f, y = (float)j + 0.5f;
                if (!in_cross(x, y, arm, half, round)) continue;
                int sx = (int)cx + i, sy = (int)cy + j;
                if (pass == 0) {
                    dot(s, sx, sy, wall);
                    continue;
                }
                float ax = fabsf(x), ay = fabsf(y);
                bool lit = (ax > ay ? (x > 0.0f ? 1 : -1) == tx : (y > 0.0f ? 1 : -1) == ty) && fmaxf(ax, ay) > half;
                float tip = fmaxf(ax, ay) - (arm - 9.0f * k), side = fminf(ax, ay);
                bool arrow = tip >= 0.0f && side <= 5.0f * k - tip;
                rgb_t c = lit ? shade(cap, 1.75f) : cap;
                if (!in_cross(x - 1.0f, y - 1.0f, arm, half, round)) c = shade(cap, lit ? 2.4f : 1.55f);
                if (arrow) c = lit ? WHITE : shade(cap, 0.42f);
                if (x * x + y * y <= 25.0f * k * k) c = shade(cap, 0.72f);
                dot(s, sx, sy - (int)lift, c);
            }
        }
    }
}

static void draw_stick(const pocket_t *p, ld_screen_t *s, float cx, float cy) {
    const layout_t *l = &p->lay;
    const touch_t *t = touch_on(p, ROLE_PAD);
    float ox = p->dir_x, oy = p->dir_y;
    if (t) {
        ox = (t->x - l->pad_x) / l->travel;
        oy = (t->y - l->pad_y) / l->travel;
        float far = fmaxf(1.0f, hypotf(ox, oy));
        ox /= far;
        oy /= far;
    }
    float hx = cx + ox * l->travel * 0.75f, hy = cy + oy * l->travel * 0.75f, cap = l->pad_r * 0.55f;
    rgb_t wall = { 34, 35, 41 }, top = t ? (rgb_t){ 122, 126, 142 } : (rgb_t){ 88, 91, 104 };
    disc(s, hx, hy + 3.0f * l->k, cap, wall, wall);
    disc(s, hx, hy, cap, top, shade(top, 1.6f));
    disc(s, hx, hy, cap * 0.55f, shade(top, 0.8f), shade(top, 0.8f));
}

static void draw_flip(const pocket_t *p, ld_screen_t *s) {
    const layout_t *l = &p->lay;
    float k = l->k, half = 9.0f * k, r = 4.5f * k;
    rgb_t on = { 214, 220, 234 }, off = { 52, 55, 66 };
    capsule(s, l->flip_x - half + r, l->flip_y, l->flip_x + half - r, l->flip_y, r, (rgb_t){ 30, 32, 39 });
    float knob = l->flip_x + (half - r) * (2.0f * p->knob - 1.0f);
    disc(s, knob, l->flip_y, r - 0.4f * k, (rgb_t){ 150, 155, 172 }, (rgb_t){ 206, 211, 226 });
    int size = l->small, y0 = (int)roundf(l->flip_y - 2.5f * (float)size);
    for (int i = 0; i < 25; i++) {
        int x = i % 5, y = i / 5;
        bool plus = x == 2 || y == 2;
        bool hoop = (x == 0 || x == 4) ? y > 0 && y < 4 : (y == 0 || y == 4);
        for (int j = 0; j < size * size; j++) {
            int dx = x * size + j % size, dy = y0 + y * size + j / size;
            if (plus) dot(s, (int)(l->flip_x - l->flip_icon - 2.5f * (float)size) + dx, dy, p->analog ? off : on);
            if (hoop) dot(s, (int)(l->flip_x + l->flip_icon - 2.5f * (float)size) + dx, dy, p->analog ? on : off);
        }
    }
}

static void draw_controls(const pocket_t *p, ld_screen_t *s) {
    const layout_t *l = &p->lay;
    float cx = roundf(l->pad_x), cy = roundf(l->pad_y);
    bool busy = p->dir_x != 0.0f || p->dir_y != 0.0f;
    rgb_t pit = { 13, 13, 16 }, rim = busy ? (rgb_t){ 78, 82, 96 } : (rgb_t){ 40, 42, 50 };
    disc(s, cx, cy, l->pad_r, pit, pit);
    ring(s, cx, cy, l->pad_r, 1.4f, 1.0f, rim, rim);
    if (p->analog) draw_stick(p, s, cx, cy);
    else draw_cross(p, s, cx, cy);
    draw_flip(p, s);

    draw_key(p, s, KEY_X, 1.0f);
    draw_key(p, s, KEY_Y, 1.0f - p->dash_wait / DASH_WAIT);
    draw_key(p, s, KEY_A, 1.0f);
    draw_key(p, s, KEY_B, p->energy / ENERGY_FULL);

    static const char *const NAMES[2] = { "SELECT", "START" };
    for (int i = KEY_SELECT; i <= KEY_START; i++) {
        float x = l->x[i], y = l->y[i], dx = 5.6f * l->k, dy = 2.6f * l->k, r = 3.0f * l->k;
        float lift = 1.6f * l->k * (1.0f - p->pressed[i]);
        rgb_t cap = shade((rgb_t){ 92, 96, 110 }, 1.0f + 0.9f * p->pressed[i]);
        capsule(s, x - dx, y + dy, x + dx, y - dy, r, (rgb_t){ 32, 33, 39 });
        capsule(s, x - dx, y + dy - lift, x + dx, y - dy - lift, r, cap);
        const char *name = NAMES[i - KEY_SELECT];
        print(s, (int)x - wide(name, l->small) / 2, (int)(y + 8.5f * l->k), name, l->small, (rgb_t){ 74, 78, 92 });
    }
}

static void blit_game(const pocket_t *p, ld_screen_t *s) {
    const layout_t *l = &p->lay;
    size_t row = (size_t)l->screen_w * 3u;
    for (int y = 0; y < l->screen_h; y++) {
        ld_u8_to_f32_neon(&p->game[(size_t)y * row],
                          &s->px[((size_t)y * (size_t)s->width + (size_t)l->screen_x) * 3u], row);
    }
}

static void ease_controls(pocket_t *p, float dt) {
    float fall = expf(-dt / 0.045f);
    for (int i = 0; i < KEYS; i++) p->pressed[i] = p->held[i] || p->edge[i] ? 1.0f : p->pressed[i] * fall;
    p->knob += ((p->analog ? 1.0f : 0.0f) - p->knob) * (1.0f - fall);
}

static bool resize(pocket_t *p, int w, int h) {
    bool had = p->lay.w > 0;
    p->lay = make_layout(w, h);
    clear_inputs(p);
    if (had && p->state == ST_PLAY) pause_game(p);
    if (!p->lay.fits) return false;
    uint8_t *game = realloc(p->game, (size_t)p->lay.screen_w * (size_t)p->lay.screen_h * 3u);
    if (!game) return false;
    p->game = game;
    return true;
}

static void pocket_frame(pocket_t *p, ld_screen_t *s, double wall) {
    p->now = wall;
    p->haptic_kind = 0;
    p->haptic_ms = 0;
    ld_screen_clear(s, 0.0f, 0.0f, 0.0f);
    if ((s->resized || p->lay.w != s->width || p->lay.h != s->height) && !resize(p, s->width, s->height)) {
        p->refit = !p->lay.fits;
        ld_screen_quit(s);
        return;
    }

    double gap = p->last_wall > 0.0 ? wall - p->last_wall : 0.0;
    p->last_wall = wall;
    if (gap > 0.0) hist_add(&p->intervals, gap);
    memset(p->edge, 0, sizeof(p->edge));
    p->tapped = false;
    bool lost = false;
    if (!s->resized) {
        lost = read_touches(p, s);
        read_keys(p, s);
    }
    if (p->state == ST_PLAY && (lost || gap > GAP_SECONDS)) pause_game(p);
    read_controls(p);
    if (!act_on_buttons(p)) {
        ld_screen_quit(s);
        return;
    }

    if (p->state == ST_PLAY) {
        bool spray = p->held[KEY_A] || p->edge[KEY_A], beam = p->held[KEY_X] || p->edge[KEY_X];
        bool struck = p->edge[KEY_A] || p->edge[KEY_X];
        p->acc += fmin(gap, 0.1);
        if (struck) p->fire_in = fminf(p->fire_in, 0.0f);
        if (struck && p->acc < SIM_STEP) p->acc = SIM_STEP;
        while (p->acc >= SIM_STEP && p->state == ST_PLAY) {
            step_game(p, (float)SIM_STEP, beam ? SHOT_BEAM : spray ? SHOT_SPRAY : SHOT_NONE);
            p->acc -= SIM_STEP;
        }
    }
    ease_controls(p, clampf((float)gap, 0.0f, 0.1f));
    draw_game(p);
    blit_game(p, s);
    draw_controls(p, s);
    if (p->haptic_ms > 0) ld_screen_haptic(s, p->haptic_ms, p->haptic_strength, p->haptic_kind);
}

static void pocket_draw(ld_screen_t *s, double t, void *userdata) {
    (void)t;
    pocket_frame(userdata, s, ld_monotonic_sec());
}

static void pocket_init(pocket_t *p, uint64_t seed) {
    p->rng = seed ? seed : 0x9e3779b97f4a7c15ULL;
    p->state = ST_READY;
    p->label_file = -1;
    p->energy = ENERGY_FULL;
    p->lives = START_LIVES;
    p->bomb_r = -1.0f;
    p->px = GW * 0.5f;
    p->py = START_Y;
    p->sector = -1;
    p->knob = p->analog ? 1.0f : 0.0f;
}

static void print_name(FILE *out, const char *name) {
    for (; *name; name++) {
        unsigned char c = (unsigned char)*name;
        fputc(c < 32 || c == 127 ? '?' : c, out);
    }
}

static void print_summary(const pocket_t *p, bool stats) {
    if (p->played) {
        int seconds = (int)p->play_time;
        fputs("luma-pocket: ", stdout);
        print_name(stdout, p->dir_name);
        printf("  %d/%d files down, score %d, %d:%02d\n",
               p->down_count, p->file_count, p->score, seconds / 60, seconds % 60);
        int left = p->file_count - p->down_count, shown = 0;
        if (left > 0) {
            fputs("  still standing:", stdout);
            for (int i = p->file_count - 1; i >= 0 && shown < 3; i--) {
                if (p->files[i].down) continue;
                fputs(shown++ ? ", " : " ", stdout);
                print_name(stdout, p->files[i].name);
            }
            if (left > shown) printf(" and %d more", left - shown);
            fputc('\n', stdout);
        }
        puts("  Only names and sizes were read. Your files were not touched.");
    }
    if (stats && p->intervals.count > 0) {
        printf("  %u frames, %.1f fps, frame gap p95 %.1f ms",
               p->intervals.count, 1000.0 * p->intervals.count / p->intervals.sum, hist_at(&p->intervals, 0.95));
        if (p->press_wait.count > 0) {
            printf(", press to draw median %.1f ms / p95 %.1f ms",
                   hist_at(&p->press_wait, 0.5), hist_at(&p->press_wait, 0.95));
        }
        fputc('\n', stdout);
    }
}

static bool pad_file(char out[PATH_MAX], bool create) {
    const char *base = getenv("XDG_STATE_HOME"), *home = getenv("HOME");
    char dir[PATH_MAX];
    int n = base && base[0] == '/' ? snprintf(dir, sizeof(dir), "%s", base)
          : home && home[0] == '/' ? snprintf(dir, sizeof(dir), "%s/.local/state", home) : -1;
    if (n < 0 || (size_t)n >= sizeof(dir)) return false;
    for (char *c = dir + 1; create; c++) {
        if (*c && *c != '/') continue;
        char keep = *c;
        *c = '\0';
        if (mkdir(dir, 0700) != 0 && errno != EEXIST) return false;
        *c = keep;
        if (!keep) break;
    }
    n = snprintf(out, PATH_MAX, "%s/luma-pocket", dir);
    return n > 0 && n < PATH_MAX;
}

static bool load_analog(void) {
    char path[PATH_MAX], word[8] = "";
    if (!pad_file(path, false)) return false;
    FILE *f = fopen(path, "r");
    if (!f) return false;
    bool analog = fgets(word, sizeof(word), f) && strncmp(word, "stick", 5) == 0;
    fclose(f);
    return analog;
}

static void save_analog(bool analog) {
    char path[PATH_MAX];
    if (!pad_file(path, true)) return;
    FILE *f = fopen(path, "w");
    if (!f) return;
    fputs(analog ? "stick\n" : "dpad\n", f);
    fclose(f);
}

static bool wait_for_room(void) {
    int cols = 0, rows = 0, xp = 0, yp = 0, last_cols = -1, last_rows = -1;
    int steady = 0;
    bool asked = false;
    const struct timespec nap = { 0, 50 * 1000 * 1000 };
    for (;;) {
        if (!ld_query_tty_winsize(&cols, &rows, &xp, &yp)) return false;
        bool fits = cols >= MIN_COLS && rows >= MIN_ROWS;
        steady = cols == last_cols && rows == last_rows ? steady + 1 : 0;
        if (fits && (!asked || steady >= 6)) break;
        if (!fits && !asked) {
            printf("luma-pocket needs %dx%d cells. Hide the keyboard, or pinch to shrink the text;\n"
                   "the game starts by itself. Ctrl+C cancels.\n", MIN_COLS, MIN_ROWS);
            asked = true;
        }
        if (steady == 0) {
            printf("\r\x1b[K  now %dx%d", cols, rows);
            fflush(stdout);
        }
        last_cols = cols;
        last_rows = rows;
        nanosleep(&nap, NULL);
    }
    if (asked) fputs("\r\x1b[K", stdout);
    fflush(stdout);
    return true;
}

typedef struct {
    ld_screen_t s;
    pocket_t *p;
    double t;
    int failures;
} rig_t;

static void rig_frame(rig_t *r) {
    r->t += 1.0 / 60.0;
    pocket_frame(r->p, &r->s, r->t);
    r->s.resized = false;
    r->s.key_count = 0;
    size_t kept = 0;
    for (size_t i = 0; i < r->s.finger_count; i++) {
        if (r->s.fingers[i].up) continue;
        r->s.fingers[i].down = false;
        r->s.fingers[kept++] = r->s.fingers[i];
    }
    r->s.finger_count = kept;
}

static void rig_down(rig_t *r, int id, float x, float y) {
    r->s.fingers[r->s.finger_count++] = (ld_finger_t){ .id = id, .x = x, .y = y, .down = true, .down_time = r->t };
}

static ld_finger_t *rig_finger(rig_t *r, int id) {
    for (size_t i = 0; i < r->s.finger_count; i++) {
        if (r->s.fingers[i].id == id && !r->s.fingers[i].up) return &r->s.fingers[i];
    }
    static ld_finger_t none;
    return &none;
}

static void rig_expect(rig_t *r, bool ok, const char *what) {
    if (ok) return;
    r->failures++;
    fprintf(stderr, "FAIL %s\n", what);
}

static void rig_key(rig_t *r, const char *key) {
    snprintf(r->s.keys[0], LD_KEY_LEN, "%s", key);
    r->s.key_count = 1;
    rig_frame(r);
}

static bool rig_size(rig_t *r, int w, int h) {
    float *px = realloc(r->s.px, (size_t)w * (size_t)h * 3u * sizeof(float));
    if (!px) return false;
    r->s.px = px;
    r->s.width = w;
    r->s.height = h;
    r->s.resized = true;
    r->s.running = true;
    return true;
}

static void rig_level(pocket_t *p, int count) {
    static const char *const EXT[6] = { "c", "md", "png", "mp4", "json", "" };
    p->file_count = count;
    snprintf(p->dir_name, sizeof(p->dir_name), "sample");
    for (int i = 0; i < count; i++) {
        file_t *f = &p->files[i];
        snprintf(f->name, sizeof(f->name), "item-%02d%s%s", i, EXT[i % 6][0] ? "." : "", EXT[i % 6]);
        f->size = (int64_t)64 << (i * 20 / count);
        f->hp = hp_for_size(f->size);
        f->color = color_for_name(f->name);
    }
}

static void check_controls(rig_t *r) {
    pocket_t *p = r->p;
    const layout_t *l = &p->lay;
    rig_frame(r);
    rig_expect(r, p->state == ST_READY, "starts on the title");
    rig_down(r, 1, l->x[KEY_START], l->y[KEY_START]);
    rig_frame(r);
    rig_expect(r, p->state == ST_PLAY, "START begins the level");
    rig_expect(r, p->pressed[KEY_START] == 1.0f, "a key sinks on the frame it is pressed");
    rig_finger(r, 1)->up = true;
    rig_frame(r);

    p->safe = 1e6f;
    float x = p->px, y = p->py;
    rig_down(r, 2, l->pad_x + 14.0f * l->k, l->pad_y - 16.0f * l->k);
    for (int i = 0; i < 12; i++) rig_frame(r);
    rig_expect(r, p->px > x + 5.0f && fabsf((p->px - x) + (p->py - y)) < 1e-2f, "the D-pad moves exactly diagonally");
    for (int i = 0; i < 8; i++) {
        float a = (float)i * PI_F / 4.0f + 0.3f;
        rig_finger(r, 2)->x = l->pad_x + cosf(a) * l->pad_r * 2.0f;
        rig_finger(r, 2)->y = l->pad_y + sinf(a) * l->pad_r * 2.0f;
        rig_frame(r);
        rig_expect(r, p->sector == i && fabsf(hypotf(p->dir_x, p->dir_y) - 1.0f) < 1e-3f, "sliding reaches all eight ways");
    }
    float edge = 7.0f * PI_F / 4.0f + PI_F / 8.0f;
    rig_finger(r, 2)->x = l->pad_x + cosf(edge + 0.05f) * l->pad_r;
    rig_finger(r, 2)->y = l->pad_y + sinf(edge + 0.05f) * l->pad_r;
    rig_frame(r);
    rig_expect(r, p->sector == 7, "a thumb resting on a border does not flicker");
    rig_finger(r, 2)->x = l->pad_x + 1.0f;
    rig_finger(r, 2)->y = l->pad_y;
    rig_frame(r);
    rig_expect(r, p->dir_x == 0.0f && p->dir_y == 0.0f, "the middle of the D-pad is neutral");

    rig_down(r, 3, l->flip_x, l->flip_y);
    rig_frame(r);
    rig_finger(r, 3)->up = true;
    rig_expect(r, p->analog, "the switch selects the stick");
    float a = 0.4f, part = l->travel * 0.5f;
    rig_finger(r, 2)->x = l->pad_x + cosf(a) * part;
    rig_finger(r, 2)->y = l->pad_y + sinf(a) * part;
    rig_frame(r);
    float speed = hypotf(p->dir_x, p->dir_y);
    rig_expect(r, fabsf(atan2f(p->dir_y, p->dir_x) - a) < 1e-3f && speed > 0.2f && speed < 0.8f,
               "the stick keeps any angle and part speed");
    rig_finger(r, 2)->x = l->pad_x + l->pad_r * 3.0f;
    rig_frame(r);
    rig_expect(r, fabsf(hypotf(p->dir_x, p->dir_y) - 1.0f) < 1e-3f, "stick speed is capped");

    int before = p->shot_count;
    rig_down(r, 4, l->x[KEY_A], l->y[KEY_A]);
    rig_frame(r);
    rig_expect(r, p->shot_count == before + 3 && p->dir_x > 0.5f, "A sprays while moving");
    float energy = p->energy;
    rig_finger(r, 4)->x = l->x[KEY_B];
    rig_finger(r, 4)->y = l->y[KEY_B];
    rig_frame(r);
    rig_expect(r, p->held[KEY_A] && !p->held[KEY_B] && p->energy >= energy, "sliding from A to B keeps A");
    rig_finger(r, 2)->up = true;
    x = p->px;
    rig_frame(r);
    rig_expect(r, p->px == x && p->held[KEY_A], "letting go of the pad stops at once and keeps A");
    rig_down(r, 2, l->pad_x - l->travel, l->pad_y);
    rig_finger(r, 4)->up = true;
    for (int i = 0; i < 6; i++) rig_frame(r);
    float fast = x - p->px;
    rig_expect(r, fast > 0.0f && !p->held[KEY_A], "letting go of A keeps moving");

    p->shot_count = 0;
    x = p->px;
    rig_down(r, 5, l->x[KEY_X], l->y[KEY_X]);
    for (int i = 0; i < 6; i++) rig_frame(r);
    rig_expect(r, p->shot_count >= 2 && p->shots[0].vx == 0.0f && x - p->px < fast * 0.6f, "X fires straight and slows down");
    rig_finger(r, 5)->up = true;
    rig_frame(r);

    p->safe = 0.0f;
    p->lives = START_LIVES;
    x = p->px;
    rig_down(r, 6, l->x[KEY_Y], l->y[KEY_Y]);
    rig_frame(r);
    rig_expect(r, p->dash_in > 0.0f, "Y dashes");
    hurt_player(p);
    rig_expect(r, p->lives == START_LIVES, "a dash passes through bullets");
    rig_finger(r, 6)->up = true;
    for (int i = 0; i < 12; i++) rig_frame(r);
    rig_expect(r, x - p->px > fast * 2.0f && p->dash_in == 0.0f && p->dash_wait > 0.0f, "a dash is quick and needs a rest");
    p->safe = 1e6f;

    p->shot_count = 0;
    p->fire_in = 0.05f;
    rig_down(r, 7, l->x[KEY_A], l->y[KEY_A]);
    rig_finger(r, 7)->up = true;
    rig_frame(r);
    rig_expect(r, p->shot_count == 3, "a tap shorter than one frame still fires");

    p->energy = ENERGY_FULL;
    rig_down(r, 8, l->x[KEY_B], l->y[KEY_B]);
    rig_frame(r);
    rig_expect(r, p->energy < 1.0f && p->bomb_r > 0.0f, "B spends the charge");
    p->energy = ENERGY_FULL;
    p->bomb_r = -1.0f;
    for (int i = 0; i < 20; i++) rig_frame(r);
    rig_expect(r, p->energy == ENERGY_FULL, "holding B does not repeat");
    rig_finger(r, 8)->up = true;
    rig_frame(r);

    rig_down(r, 9, l->x[KEY_START], l->y[KEY_START]);
    rig_frame(r);
    rig_expect(r, p->state == ST_PAUSE && p->touch_count == 0, "START pauses and clears held input");
    float time = p->play_time;
    for (int i = 0; i < 30; i++) rig_frame(r);
    rig_expect(r, p->play_time == time, "pause freezes the game");
    rig_finger(r, 9)->up = true;
    rig_down(r, 10, l->x[KEY_START], l->y[KEY_START]);
    rig_frame(r);
    rig_expect(r, p->state == ST_PLAY && p->dir_x == 0.0f, "START resumes and movement needs a new touch");
    rig_finger(r, 10)->up = true;
    rig_finger(r, 2)->up = true;
    rig_frame(r);

    r->t += 3.0;
    time = p->play_time;
    rig_frame(r);
    rig_expect(r, p->state == ST_PAUSE && p->play_time == time, "coming back from the background is paused");
    rig_down(r, 11, (float)l->screen_x + 60.0f, (float)l->screen_h * 0.5f);
    rig_frame(r);
    rig_expect(r, p->state == ST_PLAY, "tapping the screen resumes");
    rig_finger(r, 11)->up = true;
    rig_frame(r);
    rig_down(r, 12, l->x[KEY_A], l->y[KEY_A]);
    rig_frame(r);
    rig_finger(r, 12)->cancelled = true;
    rig_finger(r, 12)->up = true;
    rig_frame(r);
    rig_expect(r, p->state == ST_PAUSE && !p->held[KEY_A], "a cancelled touch pauses");
    r->s.finger_count = 0;
    rig_key(r, "p");
    rig_expect(r, p->state == ST_PLAY, "the keyboard resumes");
}

static void check_menu(rig_t *r) {
    pocket_t *p = r->p;
    const layout_t *l = &p->lay;
    rig_down(r, 30, l->x[KEY_SELECT], l->y[KEY_SELECT]);
    rig_frame(r);
    rig_expect(r, p->state == ST_MENU && p->menu_at == 0, "SELECT opens the menu");
    rig_finger(r, 30)->up = true;
    rig_frame(r);
    float time = p->play_time;
    if (p->analog) flip_pad(p);
    rig_down(r, 31, l->pad_x, l->pad_y + l->pad_r * 0.7f);
    for (int i = 0; i < 20; i++) rig_frame(r);
    rig_expect(r, p->menu_at == 1 && p->play_time == time, "holding down moves one row and the game waits");
    rig_finger(r, 31)->up = true;
    rig_frame(r);
    rig_key(r, "down");
    rig_expect(r, p->menu_at == 2, "arrow keys move too");
    rig_down(r, 32, l->x[KEY_A], l->y[KEY_A]);
    rig_frame(r);
    rig_expect(r, p->analog && p->state == ST_MENU, "MOVE switches the pad");
    rig_finger(r, 32)->up = true;
    rig_down(r, 33, l->x[KEY_B], l->y[KEY_B]);
    p->energy = ENERGY_FULL;
    rig_frame(r);
    rig_expect(r, p->state == ST_PLAY && p->bomb_r < 0.0f, "B goes back without using the bomb");
    rig_finger(r, 33)->up = true;
    rig_frame(r);
    p->score = 777;
    rig_key(r, "m");
    rig_down(r, 34, (float)l->screen_x + 80.0f, (MENU_TOP + MENU_ROW * 1.5f) * l->s);
    rig_frame(r);
    rig_expect(r, p->state == ST_PLAY && p->score == 0, "tapping RESTART starts over");
    rig_finger(r, 34)->up = true;
    rig_frame(r);
    rig_key(r, "m");
    rig_key(r, "up");
    rig_key(r, "enter");
    rig_expect(r, !r->s.running, "QUIT leaves");
    r->s.running = true;
    p->state = ST_PLAY;

    rig_down(r, 35, l->x[KEY_A], l->y[KEY_A]);
    rig_frame(r);
    if (!rig_size(r, 200, 320)) return;
    rig_finger(r, 35)->up = true;
    rig_frame(r);
    rig_expect(r, p->state == ST_PAUSE && !p->held[KEY_A] && p->lay.w == 200, "resizing pauses and drops input");
    if (!rig_size(r, 90, 120)) return;
    rig_frame(r);
    rig_expect(r, p->refit && !r->s.running, "a window that is too small asks for room");
    p->refit = false;
}

static void check_layouts(rig_t *r) {
    static const int SIZES[10][2] = {
        { 96, 160 }, { 106, 180 }, { 124, 212 }, { 132, 228 }, { 160, 252 },
        { 180, 308 }, { 180, 396 }, { 240, 412 }, { 282, 480 }, { 480, 480 },
    };
    for (int i = 0; i < 10; i++) {
        pocket_t probe = { .lay = make_layout(SIZES[i][0], SIZES[i][1]) };
        const layout_t *l = &probe.lay;
        float top = (float)l->screen_h, k = l->k;
        bool ok = l->fits && (l->screen_w == l->w || l->h < l->w * 5 / 3) && l->screen_h <= l->h * 55 / 100;
        ok = ok && l->pad_x - l->pad_r >= 0.0f && l->pad_y - l->pad_r > l->flip_y + 5.0f * k;
        ok = ok && l->x[KEY_A] + l->r <= (float)l->w && l->y[KEY_X] - l->r - 3.0f * k > top;
        ok = ok && l->x[KEY_Y] - l->r > l->pad_x + l->pad_r;
        ok = ok && l->y[KEY_START] - 8.0f * k > fmaxf(l->y[KEY_B] + l->r, l->pad_y + l->pad_r);
        ok = ok && l->y[KEY_START] + 8.5f * k + 5.0f * (float)l->small <= (float)l->h;
        ok = ok && l->x[KEY_START] - l->x[KEY_SELECT] >= 21.0f * (float)l->small;
        for (int a = KEY_A; a <= KEY_Y; a++) {
            for (int b = a + 1; b <= KEY_Y; b++) ok = ok && hypotf(l->x[a] - l->x[b], l->y[a] - l->y[b]) > 2.0f * l->r + 1.5f;
        }
        for (int a = 0; a < KEYS; a++) ok = ok && role_at(&probe, l->x[a], l->y[a]) == (role_t)a;
        ok = ok && role_at(&probe, l->flip_x, l->flip_y) == ROLE_FLIP;
        for (int a = 0; a < 8; a++) {
            ok = ok && role_at(&probe, l->pad_x + SECTORS[a][0] * l->pad_r, l->pad_y + SECTORS[a][1] * l->pad_r) == ROLE_PAD;
        }
        char what[64];
        snprintf(what, sizeof(what), "layout %dx%d", l->w, l->h);
        rig_expect(r, ok, what);
    }
}

static void check_winnable(rig_t *r, int files, int w, int h) {
    pocket_t *p = r->p;
    r->s.finger_count = 0;
    if (!rig_size(r, w, h)) return;
    rig_level(p, files);
    p->state = ST_READY;
    rig_frame(r);
    rig_down(r, 20, p->lay.x[KEY_A], p->lay.y[KEY_A]);
    rig_frame(r);
    if (!p->analog) flip_pad(p);
    rig_down(r, 21, p->lay.pad_x, p->lay.pad_y);
    int frames = 0;
    for (; frames < 60 * 600 && p->state == ST_PLAY; frames++) {
        const foe_t *best = NULL;
        for (int i = 0; i < MAX_ACTIVE; i++) {
            const foe_t *f = &p->foes[i];
            if (f->alive && f->y < p->py - 8.0f && (!best || f->y > best->y)) best = f;
        }
        float want = best ? clampf((best->x - p->px) / 6.0f, -1.0f, 1.0f) : 0.0f;
        rig_finger(r, 21)->x = p->lay.pad_x + want * p->lay.travel;
        rig_finger(r, 21)->y = p->lay.pad_y;
        p->lives = START_LIVES;
        rig_frame(r);
        bool sane = isfinite(p->px) && isfinite(p->py) && p->bullet_count <= MAX_BULLETS && p->spark_count <= MAX_SPARKS;
        if (!sane) break;
    }
    char what[64];
    snprintf(what, sizeof(what), "%d-file level can be finished", files);
    rig_expect(r, p->state == ST_WIN && p->down_count == files, what);
    printf("  %d files at %dx%d: cleared in %.0f s\n", files, w, h, (double)frames / 60.0);
}

static void check_level_scan(rig_t *r) {
    char root[] = "/tmp/luma-pocket-XXXXXX";
    if (!mkdtemp(root)) return;
    static const struct { const char *name; int size; } ITEMS[4] = {
        { "a.txt", 10 }, { "b.c", 3000 }, { "c.c", 70000 }, { "d", 0 },
    };
    char path[PATH_MAX];
    for (int i = 0; i < 4; i++) {
        snprintf(path, sizeof(path), "%s/%s", root, ITEMS[i].name);
        FILE *f = fopen(path, "w");
        if (!f) continue;
        if (ftruncate(fileno(f), ITEMS[i].size) != 0) r->failures++;
        fclose(f);
    }
    snprintf(path, sizeof(path), "%s/link", root);
    if (symlink("/etc/passwd", path) != 0) r->failures++;
    pocket_t *q = calloc(1, sizeof(*q));
    if (q) {
        int rc = load_level(q, root);
        rig_expect(r, rc == 0 && q->file_count == 4, "scan finds the regular files and skips links");
        rig_expect(r, strcmp(q->files[3].name, "c.c") == 0 && strcmp(q->files[0].name, "d") == 0,
                   "the largest file comes last");
        rig_expect(r, q->files[3].hp > q->files[2].hp && q->files[2].hp > q->files[1].hp, "bigger files take more hits");
        rgb_t a = q->files[2].color, b = q->files[3].color;
        rig_expect(r, a.r == b.r && a.g == b.g && a.b == b.b, "one extension has one color");
        rig_expect(r, load_level(q, "/nonexistent-luma-pocket") != 0, "a missing directory is an error");
        free(q);
    }
    unlink(path);
    for (int i = 0; i < 4; i++) {
        snprintf(path, sizeof(path), "%s/%s", root, ITEMS[i].name);
        unlink(path);
    }
    rmdir(root);
}

static int run_self_test(void) {
    rig_t r;
    memset(&r, 0, sizeof(r));
    r.t = 1.0;
    r.p = calloc(1, sizeof(*r.p));
    if (!r.p || !rig_size(&r, 180, 308)) return 1;
    pocket_init(r.p, 7);
    rig_level(r.p, 12);
    check_layouts(&r);
    check_level_scan(&r);
    check_controls(&r);
    check_menu(&r);
    check_winnable(&r, 1, 96, 160);
    check_winnable(&r, 12, 180, 308);
    check_winnable(&r, MAX_FOES, 282, 480);
    free(r.s.px);
    free(r.p->game);
    free(r.p);
    if (r.failures) return 1;
    puts("PASS luma-pocket self-test");
    return 0;
}

static int cmp_double(const void *a, const void *b) {
    double x = *(const double *)a, y = *(const double *)b;
    return (x > y) - (x < y);
}

static int run_bench(int frames, int w, int h) {
    rig_t r;
    memset(&r, 0, sizeof(r));
    r.t = 1.0;
    r.p = calloc(1, sizeof(*r.p));
    double *ms = calloc((size_t)frames, sizeof(*ms));
    uint8_t *rgb = malloc((size_t)w * (size_t)h * 3u);
    if (!r.p || !ms || !rgb || !rig_size(&r, w, h)) return 1;
    pocket_init(r.p, 7);
    rig_level(r.p, MAX_FOES);
    rig_frame(&r);
    if (!r.p->lay.fits) {
        fprintf(stderr, "luma-pocket: --bench-size must be at least %dx%d\n",
                MIN_COLS * LD_DOTS_X, MIN_ROWS * LD_DOTS_Y);
        return 2;
    }
    rig_down(&r, 1, r.p->lay.x[KEY_A], r.p->lay.y[KEY_A]);
    for (int i = 0; i < frames; i++) {
        r.p->lives = START_LIVES;
        r.p->end_in = 0.0f;
        while (r.p->bullet_count < MAX_BULLETS) add_bullet(r.p, rnd(r.p) * GW, rnd(r.p) * 60.0f, rnd(r.p) * 6.28f, 30.0f);
        if (r.p->bomb_r < 0.0f) {
            r.p->bomb_x = r.p->bomb_y = 80.0f;
            r.p->bomb_r = i % 60 == 0 ? 0.0f : -1.0f;
        }
        double t0 = ld_monotonic_sec();
        rig_frame(&r);
        ld_dither_f32_to_u8_neon(r.s.px, rgb, w, h, 1.0f);
        ms[i] = (ld_monotonic_sec() - t0) * 1000.0;
    }
    qsort(ms, (size_t)frames, sizeof(*ms), cmp_double);
    printf("{\"toy\":\"luma-pocket\",\"width\":%d,\"height\":%d,\"frames\":%d,"
           "\"median_ms\":%.4f,\"p95_ms\":%.4f,\"max_ms\":%.4f}\n",
           w, h, frames, ms[frames / 2], ms[(int)((frames - 1) * 0.95)], ms[frames - 1]);
    free(rgb);
    free(ms);
    free(r.s.px);
    free(r.p->game);
    free(r.p);
    return 0;
}

static void print_usage(FILE *out) {
    fputs("Usage: luma-pocket [DIRECTORY] [OPTIONS]\n"
          "A handheld drawn in the terminal. The files in DIRECTORY (default: here) are the level:\n"
          "bigger files take more hits, the extension picks the color, the largest is the boss.\n"
          "Only names and sizes are read.\n\n"
          "The picture fits any text size; smaller text gives finer dots. Pinch before starting.\n\n"
          "  Red    (right)   spray, hold\n"
          "  Blue   (top)     beam, hold: straight, stronger, moves slowly\n"
          "  Yellow (bottom)  bomb, once full\n"
          "  Green  (left)    dash through bullets while moving\n"
          "  START pauses, SELECT opens the menu\n"
          "The small switch by the pad changes between the eight-way D-pad and a stick.\n"
          "Keyboard: arrows or WASD, space or L red, I blue, K yellow, J green,\n"
          "Enter START, Tab SELECT, T the switch.\n"
          "Q, Esc or Ctrl+C quits.\n\n"
          "Options:\n"
          "  --fps FPS         Target frame rate (default 60)\n"
          "  --hdr [PEAK]      HDR peak luminance multiplier (1.2..8.0, default 4)\n"
          "  --square          Draw rounded squares instead of circles\n"
          "  --stats           Print frame pacing and touch delay on exit\n"
          "  --bench N         Time N headless frames and print JSON\n"
          "  --bench-size WxH  Dots for --bench (default 180x308)\n"
          "  --self-test       Check controls, layouts and levels\n"
          "  -h, --help        Show this help\n", out);
}

static int fail(const char *message, const char *value) {
    fprintf(stderr, "luma-pocket: %s%s%s\n", message, value ? " " : "", value ? value : "");
    return 2;
}

int main(int argc, char **argv) {
    const char *path = NULL;
    double fps = 60.0;
    float hdr = 0.0f;
    bool round_dots = true, stats = false;
    int bench = 0, bench_w = 180, bench_h = 308;

    for (int i = 1; i < argc; i++) {
        const char *arg = argv[i];
        if (strcmp(arg, "-h") == 0 || strcmp(arg, "--help") == 0) {
            print_usage(stdout);
            return 0;
        } else if (strcmp(arg, "--self-test") == 0) {
            return run_self_test();
        } else if (strcmp(arg, "--square") == 0) {
            round_dots = false;
        } else if (strcmp(arg, "--round") == 0) {
            round_dots = true;
        } else if (strcmp(arg, "--stats") == 0) {
            stats = true;
        } else if (strcmp(arg, "--hdr") == 0 || strncmp(arg, "--hdr=", 6) == 0) {
            char err[128];
            if (ld_parse_hdr_arg(argc, argv, &i, &hdr, err, sizeof(err)) != 0) return fail(err, NULL);
        } else if (strcmp(arg, "--fps") == 0 || strncmp(arg, "--fps=", 6) == 0) {
            const char *val = arg[5] == '=' ? arg + 6 : i + 1 < argc ? argv[++i] : "";
            char *end = NULL;
            fps = strtod(val, &end);
            if (end == val || *end || !isfinite(fps) || fps < 10.0 || fps > 240.0) {
                return fail("--fps expects 10 to 240, got", val);
            }
        } else if (strcmp(arg, "--bench") == 0) {
            bench = i + 1 < argc ? atoi(argv[++i]) : 0;
            if (bench < 1) return fail("--bench expects a frame count", NULL);
        } else if (strcmp(arg, "--bench-size") == 0) {
            if (i + 1 >= argc || sscanf(argv[++i], "%dx%d", &bench_w, &bench_h) != 2 || bench_w < 8 || bench_h < 8 ||
                bench_w > LD_MAX_DIMENSION || bench_h > LD_MAX_DIMENSION) {
                return fail("--bench-size expects WxH", NULL);
            }
        } else if (arg[0] == '-' && arg[1]) {
            return fail("unrecognized argument", arg);
        } else if (path) {
            return fail("only one directory at a time", NULL);
        } else {
            path = arg;
        }
    }
    if (bench > 0) return run_bench(bench, bench_w, bench_h);

    pocket_t *p = calloc(1, sizeof(*p));
    if (!p) return 1;
    if (!path) path = ".";
    if (load_level(p, path) != 0) {
        fprintf(stderr, "luma-pocket: cannot read %s: %s\n", path, strerror(errno));
        free(p);
        return 2;
    }
    if (p->file_count == 0) {
        fprintf(stderr, "luma-pocket: %s has no files to fight\n", path);
        free(p);
        return 1;
    }
    if (!isatty(STDIN_FILENO) || !isatty(STDOUT_FILENO)) {
        fprintf(stderr, "luma-pocket needs an interactive terminal\n");
        free(p);
        return 1;
    }
    bool analog = load_analog();
    p->analog = analog;
    pocket_init(p, ld_monotonic_ns() ^ ((uint64_t)getpid() << 32));

    ld_run_opts_t opts = ld_run_opts_default();
    opts.fps = fps;
    opts.glow = 0.0f;
    opts.hdr = hdr;
    opts.round_dots = round_dots;
    opts.no_fade = true;

    int rc = 0;
    do {
        p->refit = false;
        if (!wait_for_room()) {
            rc = -1;
            break;
        }
        rc = ld_run(pocket_draw, p, &opts);
        p->last_wall = 0.0;
    } while (rc == 0 && p->refit);
    if (p->analog != analog) save_analog(p->analog);
    print_summary(p, stats);
    free(p->game);
    free(p);
    return rc == 0 ? 0 : 1;
}
