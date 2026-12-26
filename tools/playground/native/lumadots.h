#ifndef LUMADOTS_H
#define LUMADOTS_H

#include <math.h>
#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>
#include <sys/types.h>
#include <sys/uio.h>
#include <termios.h>

#ifdef __cplusplus
extern "C" {
#endif


#define LD_VTD_PROTO_REV             10
#define LD_DOTS_X                    2
#define LD_DOTS_Y                    4
#define LD_APC_CHUNK_BYTES           3072u
#define LD_AUDIO_CHUNK_BYTES         49152u
#define LD_ZLIB_WORTH_RATIO          0.85
#define LD_MAX_DIMENSION             4096
#define LD_MAX_RAW_BYTES             (4u * 1024u * 1024u)
#define LD_MAX_IN_FLIGHT             2
#define LD_DRAIN_SECONDS             0.1
#define LD_ACK_TIMEOUT_SECONDS       0.5
#define LD_DEFAULT_LANDSCAPE_TIMEOUT 0.75
#define LD_DEFAULT_SEEK_DEBOUNCE     0.18
#define LD_DEFAULT_RESIZE_DEBOUNCE   0.12
#define LD_ESCAPE_KEY_SECONDS        0.10
#define LD_MAX_STEP_SECONDS          0.10

#define LD_CIRCLE_GAMMA              0.72f
#define LD_SQUIRCLE_GAMMA            0.84f
#define LD_ROUND_GAMMA               0.78f
#define LD_DEFAULT_DOT_RADIUS        0.46f
#define LD_DEFAULT_BG_TINT           0.10f
#define LD_DEFAULT_HDR_PEAK          4.0f

#define LD_EFFECT_MIX                1u
#define LD_EFFECT_NO_FADE            2u
#define LD_EFFECT_ROUND              4u
#define LD_EFFECT_HALFTONE           8u

#define LD_LAYOUT_2X4                (1u << 0)
#define LD_LAYOUT_1X2                (1u << 1)

#define LD_SWSCALE_WHITE             65280.0f

#define LD_MAX_FINGERS               64
#define LD_MAX_KEYS                  128
#define LD_KEY_LEN                   16

typedef enum {
    LD_MODE_2X4 = 0,
    LD_MODE_HEART = 1,
    LD_MODE_STAR = 2,
    LD_MODE_BRAILLE = 3,
} ld_mode_t;

typedef struct {
    bool ok;
    uint32_t layouts;
    bool frame_update;
    bool zlib;
    bool orient;
    bool ui_ack;
    bool no_cursor_move;
    bool ambient_bg;
    bool hdr;
    bool effects;
    bool round_dots;
    bool halftone;
    bool text_ink;
    bool raw_touch;
    bool haptics;
    bool audio;
    bool term_scale;
} ld_caps_t;

typedef struct {
    int width;
    int height;
    double fps;
    double duration;
    bool has_duration;
    double aspect;
    char pix_fmt[64];
    char color_space[64];
    int rotation;
    char color_transfer[64];
    char color_primaries[64];
    bool has_audio;
    int audio_rate;
    int audio_channels;
} ld_video_info_t;


double ld_monotonic_sec(void);
uint64_t ld_monotonic_ns(void);

int ld_write_all(int fd, const void *buf, size_t len);
int ld_writev_all(int fd, struct iovec *iov, int iovcnt);


typedef struct {
    int in_fd;
    int out_fd;
    bool interactive;
    bool input_eof;
    bool raw_active;
    struct termios orig_termios;
} ld_term_t;

int ld_term_init(ld_term_t *t, int in_fd, int out_fd);
int ld_term_enter_raw(ld_term_t *t);
void ld_term_restore_raw(ld_term_t *t);
ssize_t ld_term_read(ld_term_t *t, uint8_t *buf, size_t size, double timeout_sec);
void ld_term_winsize(const ld_term_t *t, int *cols, int *rows, int *xpixel, int *ypixel);


bool ld_query_tty_winsize(int *cols, int *rows, int *xpixel, int *ypixel);


ld_caps_t ld_parse_probe_reply(const uint8_t *data, size_t len);


ld_caps_t ld_probe_caps_raw(ld_term_t *t, double timeout_sec);


ld_caps_t ld_probe_caps_fd(int in_fd, int out_fd, double timeout_sec, bool check_mux_env);


int ld_orient(int out_fd, const char *mode);
void ld_landscape_size(ld_term_t *t, double timeout_sec, int *out_cols, int *out_rows);


int ld_raw_touch_mode(int out_fd, bool enable);


int ld_term_scale_cols(int out_fd, int cols);
int ld_term_scale_cols_aligned(int out_fd, int cols, bool align_pitch);
int ld_term_scale_max(int out_fd);
int ld_term_scale_step(int out_fd, int delta);


enum {
    LD_HAPTIC_CUSTOM = 0,
    LD_HAPTIC_CLICK  = 1,
    LD_HAPTIC_HEAVY  = 2,
    LD_HAPTIC_DOUBLE = 3,
    LD_HAPTIC_PURR   = 4,
};


int ld_haptic(int out_fd, int duration_ms, int strength, int preset);


int ld_audio_open(int out_fd, uint16_t stream_id, int sample_rate, int channels, int vol);
int ld_audio_data(int out_fd, uint16_t stream_id, const uint8_t *pcm, size_t pcm_len, bool compress);
int ld_audio_ctrl(int out_fd, uint16_t stream_id, const char *op, int vol);


typedef enum {
    LD_EV_NONE = 0,
    LD_EV_UI_ACK,
    LD_EV_DA1,
    LD_EV_KEY,
    LD_EV_MOUSE,
    LD_EV_SIGINT,
    LD_EV_TOUCH,
} ld_ev_kind_t;

typedef enum {
    LD_TOUCH_DOWN = 0,
    LD_TOUCH_MOVE = 1,
    LD_TOUCH_UP = 2,
    LD_TOUCH_CANCEL = 3,
} ld_touch_state_t;

typedef struct {
    ld_ev_kind_t kind;
    uint32_t ack_id;
    char key[LD_KEY_LEN];
    int mouse_btn;
    int mouse_col;
    int mouse_row;
    bool mouse_pressed;
    int touch_id;
    ld_touch_state_t touch_state;
    float touch_x;
    float touch_y;
    float touch_w;
    float touch_h;
} ld_input_event_t;

typedef struct {
    uint8_t buf[8192];
    size_t len;
    double last_input_sec;
    bool toy_mode;
} ld_input_parser_t;

void ld_input_parser_init(ld_input_parser_t *p, bool toy_mode);
bool ld_input_parser_has_partial(const ld_input_parser_t *p);
size_t ld_input_parser_feed(
    ld_input_parser_t *p,
    const uint8_t *data,
    size_t data_len,
    double now_sec,
    ld_input_event_t *out_events,
    size_t max_events
);

size_t ld_input_parser_flush_esc(
    ld_input_parser_t *p,
    double now_sec,
    ld_input_event_t *out_event
);


int ld_calculate_grid(
    double video_w,
    double video_h,
    int term_cols,
    int term_rows,
    int req_cols,
    bool full_height,
    ld_mode_t mode,
    int *out_cols,
    int *out_rows
);
bool ld_validate_grid(int cols, int rows, ld_mode_t mode);
int ld_encode_bg_scale(float bg_tint);
int ld_encode_dot_radius_pct(float dot_radius);
int ld_encode_hdr_peak(float peak);
float ld_base_gamma(const ld_caps_t *caps, bool round_dots);
float ld_base_gamma_for_radius(const ld_caps_t *caps, float dot_radius, bool round_dots);
float ld_rgb48_white_level(int width, int height, const ld_video_info_t *info);


int ld_parse_hdr_arg(
    int argc,
    char **argv,
    int *idx,
    float *out_hdr,
    char *errbuf,
    size_t errsize
);


size_t ld_base64_encode_neon(char *dst, const uint8_t *src, size_t len);

typedef struct {
    int cols;
    int rows;
    ld_mode_t mode;
    bool first;
    bool use_zlib;
    uint32_t block_id;
    bool no_cursor_move;
    int bg_scale;
    int dot_radius_pct;
    int hdr_peak;
    uint32_t effects;
    bool emit_style_on_update;
    bool emit_hdr_on_update;
    int term_cols;
    int term_rows;
    bool alt_screen;
    bool emit_prefix;
} ld_frame_opts_t;

typedef struct {
    uint8_t *masks;
    size_t masks_cap;
    size_t masks_len;
    uint8_t *ink_buf;
    size_t ink_cap;
} ld_braille_state_t;

void ld_braille_state_reset(ld_braille_state_t *st);
void ld_braille_state_destroy(ld_braille_state_t *st);

typedef struct ld_encoder ld_encoder_t;

ld_encoder_t *ld_encoder_create(void);
void ld_encoder_destroy(ld_encoder_t *enc);
bool ld_encoder_has_libdeflate(const ld_encoder_t *enc);
void ld_encoder_reset_braille(ld_encoder_t *enc);


int ld_encode_luma_frame(
    ld_encoder_t *enc,
    const uint8_t *payload,
    size_t payload_len,
    const ld_frame_opts_t *opts,
    const uint8_t **out_data,
    size_t *out_len
);


int ld_encode_braille_frame(
    ld_encoder_t *enc,
    const uint8_t *rgb,
    size_t rgb_len,
    const ld_frame_opts_t *opts,
    bool ink,
    const uint8_t **out_data,
    size_t *out_len
);


int ld_encode_apc_raw(
    ld_encoder_t *enc,
    const uint8_t *payload,
    size_t payload_len,
    int cols,
    int rows,
    bool is_2x4,
    uint32_t block_id,
    const uint8_t **out_data,
    size_t *out_len
);


int ld_encode_ansi_frame(
    ld_encoder_t *enc,
    const uint8_t *rgb,
    int cols,
    int rows,
    ld_mode_t mode,
    int term_cols,
    int term_rows,
    bool alt_screen,
    bool first,
    const uint8_t **out_data,
    size_t *out_len
);


void ld_u8_to_f32_neon(const uint8_t *src, float *dst, size_t count);


void ld_dither_f32_to_u8_neon(
    const float *rgb_f32,
    uint8_t *dst_u8,
    int width,
    int height,
    float gamma
);

void ld_pack_symbols_neon(
    const uint8_t *rgb,
    uint8_t *dst_sym_rgb,
    size_t num_pixels,
    ld_mode_t mode
);


bool ld_build_gamma_lut(float gamma, int32_t lut[256]);
void ld_apply_gamma_u8_neon(
    const uint8_t *src,
    uint8_t *dst,
    size_t num_pixels,
    const int32_t lut[256]
);

typedef struct ld_tone_mapper ld_tone_mapper_t;

ld_tone_mapper_t *ld_tone_mapper_create(
    int width,
    int height,
    float gamma,
    double fps,
    bool adaptive,
    bool merge
);
void ld_tone_mapper_destroy(ld_tone_mapper_t *tm);
void ld_tone_mapper_reset(ld_tone_mapper_t *tm);
void ld_tone_mapper_set_white(ld_tone_mapper_t *tm, float white_level);


void ld_tone_mapper_map(
    ld_tone_mapper_t *tm,
    const uint16_t *rgb48le,
    uint8_t *out_rgb24
);


void ld_resolve_video_path(const char *path, char *out, size_t out_size);
int ld_probe_video(const char *path, ld_video_info_t *out, char *errbuf, size_t errsize);
int ld_build_video_filter(
    int width,
    int height,
    double fps,
    const ld_video_info_t *info,
    bool cover,
    char *out,
    size_t out_size
);

typedef struct ld_ffmpeg_source ld_ffmpeg_source_t;


ld_ffmpeg_source_t *ld_ffmpeg_open_vf(
    const char *path,
    int width,
    int height,
    double start_sec,
    double duration_sec,
    const char *vf,
    bool deep_rgb48,
    char *errbuf,
    size_t errsize
);


ld_ffmpeg_source_t *ld_ffmpeg_open(
    const char *path,
    int width,
    int height,
    double fps,
    double start_sec,
    double duration_sec,
    const ld_video_info_t *info,
    bool cover,
    bool deep_rgb48,
    char *errbuf,
    size_t errsize
);


int ld_ffmpeg_read_frame(
    ld_ffmpeg_source_t *src,
    const uint8_t **out_ptr,
    char *errbuf,
    size_t errsize
);

size_t ld_ffmpeg_frame_bytes(const ld_ffmpeg_source_t *src);
void ld_ffmpeg_close(ld_ffmpeg_source_t *src);


typedef struct {
    int id;
    float x;
    float y;
    bool down;
    bool up;
    float dx;
    float dy;
    float prev_x;
    float prev_y;
    double down_time;
    float age;
    bool cancelled;
} ld_finger_t;


enum {
    LD_SYMBOL_EMPTY = 0,
    LD_SYMBOL_SMALL_DOT = 1,
    LD_SYMBOL_DOT = 2,
    LD_SYMBOL_TRIANGLE = 3,
    LD_SYMBOL_HEART = 4,
    LD_SYMBOL_PLUS = 5,
    LD_SYMBOL_DIAMOND = 6,
    LD_SYMBOL_STAR = 7,
    LD_SYMBOL_AUTO = 255,
};

typedef struct ld_screen {
    int width;
    int height;
    float *px;
    size_t px_cap_floats;
    ld_mode_t mode;
    uint8_t *symbols;
    float glow;
    float dot_radius;
    float hdr;
    bool resized;
    bool running;
    double dt;
    uint64_t frame;
    int scroll;
    ld_finger_t fingers[LD_MAX_FINGERS];
    size_t finger_count;
    char keys[LD_MAX_KEYS][LD_KEY_LEN];
    size_t key_count;
    ld_caps_t caps;
    bool raw_touch;
    int _out_fd;
    bool _haptic_ready;
    double _last_haptic_sec;
} ld_screen_t;

bool ld_screen_has_key(const ld_screen_t *s, const char *key);
bool ld_screen_has_tap(const ld_screen_t *s);
bool ld_screen_has_release(const ld_screen_t *s);
void ld_screen_haptic(ld_screen_t *s, int duration_ms, int strength, int preset);
void ld_screen_quit(ld_screen_t *s);
void ld_screen_clear(ld_screen_t *s, float r, float g, float b);
void ld_screen_fade(ld_screen_t *s, float keep);
void ld_screen_dot(ld_screen_t *s, float x, float y, float r, float g, float b);
void ld_screen_circle(ld_screen_t *s, float x, float y, float radius, float r, float g, float b);
void ld_screen_line(ld_screen_t *s, float x0, float y0, float x1, float y1, float r, float g, float b, float width);
void ld_screen_light(ld_screen_t *s, float x, float y, float radius, float r, float g, float b);

typedef struct ld_movie ld_movie_t;


ld_movie_t *ld_movie_open(const char *path, double fps);
ld_movie_t *ld_movie_open_err(const char *path, double fps, char *errbuf, size_t errsize);

const uint8_t *ld_movie_read(ld_movie_t *m, int width, int height, double t);
void ld_movie_close(ld_movie_t *m);

typedef void (*ld_draw_fn)(ld_screen_t *s, double t, void *userdata);

typedef struct {
    double fps;
    bool landscape;
    float glow;
    float dot_radius;
    float gamma;
    float hdr;
    bool round_dots;
    bool halftone;
    bool no_fade;
    ld_mode_t mode;
    const char *const *quit_keys;
    size_t quit_key_count;
} ld_run_opts_t;

static inline ld_run_opts_t ld_run_opts_default(void) {
    ld_run_opts_t opts;
    opts.fps = 30.0;
    opts.landscape = false;
    opts.glow = LD_DEFAULT_BG_TINT;
    opts.dot_radius = LD_DEFAULT_DOT_RADIUS;
    opts.gamma = 1.0f;
    opts.hdr = 0.0f;
    opts.round_dots = true;
    opts.halftone = false;
    opts.no_fade = false;
    opts.mode = LD_MODE_2X4;
    opts.quit_keys = NULL;
    opts.quit_key_count = 0;
    return opts;
}


int ld_run(ld_draw_fn draw, void *userdata, const ld_run_opts_t *opts);

#ifdef __cplusplus
}
#endif

#endif
