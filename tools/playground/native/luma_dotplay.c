#include "lumadots.h"

#include <ctype.h>
#include <errno.h>
#include <fcntl.h>
#include <math.h>
#include <poll.h>
#include <pthread.h>
#include <signal.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/wait.h>
#include <unistd.h>


#define HUD_HOLD_SECONDS     2.0
#define HUD_FADE_SECONDS     0.4
#define AUDIO_SAMPLE_RATE    48000
#define AUDIO_CHANNELS       2
#define AUDIO_FRAME_ALIGN    4u
#define AUDIO_BYTES_PER_SEC  (AUDIO_SAMPLE_RATE * AUDIO_CHANNELS * 2)
#define AUDIO_CHUNK_SIZE     7680u
#define AUDIO_LEAD_SECONDS   0.10
#define PIPE_PEEK_MAX        131072u

static volatile sig_atomic_t g_interrupted = 0;
static volatile sig_atomic_t g_resized = 0;

static void on_interrupt_sig(int sig) {
    (void)sig;
    g_interrupted = 1;
}

static void on_winch_sig(int sig) {
    (void)sig;
    g_resized = 1;
}

static inline bool mode_is_2x4_grid(ld_mode_t mode) {
    return mode == LD_MODE_2X4 || mode == LD_MODE_BRAILLE;
}


typedef enum {
    PIPE_FMT_RGB24 = 0,
    PIPE_FMT_RGBA = 1,
    PIPE_FMT_RGB48LE = 2,
} pipe_fmt_t;

typedef enum {
    HDR_SRC_AUTO = 0,
    HDR_SRC_SDR = 1,
    HDR_SRC_PQ = 2,
    HDR_SRC_HLG = 3,
} hdr_source_t;

typedef struct {
    const char *video_path;
    ld_mode_t mode;
    int columns;
    double fps;
    double duration;
    double start;
    bool has_pipe;
    int pipe_w;
    int pipe_h;
    pipe_fmt_t pipe_fmt;
    hdr_source_t hdr_source;
    bool no_audio;
    int volume;
    bool has_gamma;
    float gamma;
    float dot_radius;
    float bg_tint;
    float hdr;
    bool mix;
    bool no_fade;
    bool square_dots;
    bool halftone;
    bool landscape;
    bool keep_landscape;
    bool alt_screen;
    bool loop;
    bool no_zlib;
    bool ansi;
} cli_args_t;

static void print_usage(FILE *fp) {
    fprintf(
        fp,
        "Usage: luma-dotplay [OPTIONS] [VIDEO_PATH]\n\n"
        "Play video, image, or piped stream as Luma native RGB dots, braille, or ANSI.\n\n"
        "Options:\n"
        "  -m, --mode {2x4,heart,star,braille}\n"
        "                               Render layout (default: 2x4); braille prints real\n"
        "                               characters that can be selected and copied\n"
        "  -w, --columns N              Target width in terminal columns\n"
        "      --fps FPS                Playback frame rate (> 0)\n"
        "      --duration SEC           Playback duration limit (> 0)\n"
        "      --start SEC              Start timestamp in seconds (>= 0)\n"
        "      --pipe WxH               Read raw pixel frames of size WxH from stdin\n"
        "      --pipe-fmt {rgb24,rgba,rgb48le}\n"
        "                               Raw pipe pixel format (default: rgb24)\n"
        "      --hdr-source {auto,sdr,pq,hlg}\n"
        "                               Input transfer mode for tone mapping (default: auto)\n"
        "      --no-audio               Disable native terminal audio playback\n"
        "      --volume N               Initial audio volume 0..100 (default: 100)\n"
        "      --gamma G                Fixed hue-preserving gamma (0.30..2.00; default adapts)\n"
        "      --dot-radius R           2x4 dot radius fraction (0.20..0.50, default 0.46; 0.50=seamless)\n"
        "      --bg-tint T              Per-cell ambient background tint (0.0..0.25, default 0.10)\n"
        "      --hdr [PEAK]             Allow HDR highlights up to PEAK times (1.2..8, default 4)\n"
        "      --mix                    Merge flat 2x2/4x4 areas into bigger dots\n"
        "      --no-fade                Switch frames instantly instead of blending dots\n"
        "      --square                 Draw rounded squares instead of circles\n"
        "      --halftone               Shrink darker dots like printed halftone\n"
        "  -L, --landscape              Request immersive phone landscape before sizing\n"
        "      --keep-landscape         Keep the requested orientation after exit\n"
        "      --alt, --alt-screen      Play in centered black-curtain alternate screen buffer\n"
        "      --loop                   Loop playback\n"
        "      --no-zlib                Disable zlib compression\n"
        "      --ansi                   Force 24-bit ANSI fallback\n"
        "  -h, --help                   Show this help message and exit\n"
    );
}

static bool parse_double_val(const char *s, double *out) {
    if (!s || !*s) return false;
    errno = 0;
    char *end = NULL;
    double v = strtod(s, &end);
    if (errno != 0 || end == s || *end != '\0' || !isfinite(v)) return false;
    *out = v;
    return true;
}

static bool parse_bounded(const char *name, const char *s, double lo, double hi, float *out) {
    double v = 0.0;
    if (!parse_double_val(s, &v) || v < lo || v > hi) {
        fprintf(stderr, "luma-dotplay: %s must be between %g and %g (got '%s')\n",
                name, lo, hi, s ? s : "");
        return false;
    }
    *out = (float)v;
    return true;
}

static bool parse_pipe_size_str(const char *s, int *out_w, int *out_h) {
    if (!s || !*s) return false;
    const char *sep = strchr(s, 'x');
    if (!sep) sep = strchr(s, 'X');
    if (!sep || sep == s || sep[1] == '\0') return false;
    char *e1 = NULL;
    char *e2 = NULL;
    errno = 0;
    long w = strtol(s, &e1, 10);
    if (errno != 0 || e1 != sep) return false;
    errno = 0;
    long h = strtol(sep + 1, &e2, 10);
    if (errno != 0 || *e2 != '\0') return false;
    if (w < 1 || h < 1 || w > LD_MAX_DIMENSION * 2L || h > LD_MAX_DIMENSION * 4L) {
        return false;
    }
    *out_w = (int)w;
    *out_h = (int)h;
    return true;
}

static const char *take_val(int argc, char **argv, int *i, const char *eq_val, const char *flag) {
    if (eq_val) return eq_val;
    if (*i + 1 >= argc) {
        fprintf(stderr, "luma-dotplay: option %s requires an argument\n", flag);
        return NULL;
    }
    (*i)++;
    return argv[*i];
}

static int parse_cli(int argc, char **argv, cli_args_t *args) {
    memset(args, 0, sizeof(*args));
    args->mode = LD_MODE_2X4;
    args->dot_radius = LD_DEFAULT_DOT_RADIUS;
    args->bg_tint = LD_DEFAULT_BG_TINT;
    args->pipe_fmt = PIPE_FMT_RGB24;
    args->hdr_source = HDR_SRC_AUTO;
    args->volume = 100;

    bool end_opts = false;
    for (int i = 1; i < argc; i++) {
        const char *a = argv[i];
        if (!end_opts && strcmp(a, "--") == 0) {
            end_opts = true;
            continue;
        }
        if (end_opts || a[0] != '-' || strcmp(a, "-") == 0) {
            if (args->video_path != NULL) {
                fprintf(stderr, "luma-dotplay: unexpected extra positional argument '%s'\n", a);
                return -1;
            }
            args->video_path = a;
            continue;
        }
        if (strcmp(a, "-h") == 0 || strcmp(a, "--help") == 0) {
            print_usage(stdout);
            return 1;
        }
        if (strcmp(a, "--hdr") == 0 || strncmp(a, "--hdr=", 6) == 0) {
            char err[256];
            if (ld_parse_hdr_arg(argc, argv, &i, &args->hdr, err, sizeof(err)) != 0) {
                fprintf(stderr, "luma-dotplay: %s\n", err);
                return -1;
            }
            continue;
        }
        if (strcmp(a, "--mix") == 0) { args->mix = true; continue; }
        if (strcmp(a, "--no-fade") == 0) { args->no_fade = true; continue; }
        if (strcmp(a, "--round") == 0) { args->square_dots = false; continue; }
        if (strcmp(a, "--square") == 0) { args->square_dots = true; continue; }
        if (strcmp(a, "--halftone") == 0) { args->halftone = true; continue; }
        if (strcmp(a, "-L") == 0 || strcmp(a, "--landscape") == 0) { args->landscape = true; continue; }
        if (strcmp(a, "--keep-landscape") == 0) { args->keep_landscape = true; continue; }
        if (strcmp(a, "--alt") == 0 || strcmp(a, "--alt-screen") == 0) { args->alt_screen = true; continue; }
        if (strcmp(a, "--loop") == 0) { args->loop = true; continue; }
        if (strcmp(a, "--no-zlib") == 0) { args->no_zlib = true; continue; }
        if (strcmp(a, "--ansi") == 0) { args->ansi = true; continue; }
        if (strcmp(a, "--no-audio") == 0) { args->no_audio = true; continue; }

        const char *eq = strchr(a, '=');
        size_t flen = eq ? (size_t)(eq - a) : strlen(a);
        const char *eq_val = eq ? (eq + 1) : NULL;

        if ((flen == 2 && strncmp(a, "-m", 2) == 0) ||
            (flen == 6 && strncmp(a, "--mode", 6) == 0)) {
            const char *v = take_val(argc, argv, &i, eq_val, "--mode");
            if (!v) return -1;
            if (strcmp(v, "2x4") == 0) args->mode = LD_MODE_2X4;
            else if (strcmp(v, "heart") == 0) args->mode = LD_MODE_HEART;
            else if (strcmp(v, "star") == 0) args->mode = LD_MODE_STAR;
            else if (strcmp(v, "braille") == 0) args->mode = LD_MODE_BRAILLE;
            else {
                fprintf(stderr, "luma-dotplay: invalid mode '%s' (choose 2x4, heart, star, or braille)\n", v);
                return -1;
            }
            continue;
        }
        if ((flen == 2 && strncmp(a, "-w", 2) == 0) ||
            (flen == 9 && strncmp(a, "--columns", 9) == 0)) {
            const char *v = take_val(argc, argv, &i, eq_val, "--columns");
            if (!v) return -1;
            char *end = NULL;
            errno = 0;
            long c = strtol(v, &end, 10);
            if (errno != 0 || end == v || *end != '\0' || c < 1 || c > LD_MAX_DIMENSION) {
                fprintf(stderr, "luma-dotplay: --columns must be a positive integer (got '%s')\n", v);
                return -1;
            }
            args->columns = (int)c;
            continue;
        }
        if (flen == 5 && strncmp(a, "--fps", 5) == 0) {
            const char *v = take_val(argc, argv, &i, eq_val, "--fps");
            if (!v) return -1;
            if (!parse_double_val(v, &args->fps) || args->fps <= 0.0) {
                fprintf(stderr, "luma-dotplay: --fps must be greater than zero\n");
                return -1;
            }
            continue;
        }
        if (flen == 10 && strncmp(a, "--duration", 10) == 0) {
            const char *v = take_val(argc, argv, &i, eq_val, "--duration");
            if (!v) return -1;
            if (!parse_double_val(v, &args->duration) || args->duration <= 0.0) {
                fprintf(stderr, "luma-dotplay: --duration must be greater than zero\n");
                return -1;
            }
            continue;
        }
        if (flen == 7 && strncmp(a, "--start", 7) == 0) {
            const char *v = take_val(argc, argv, &i, eq_val, "--start");
            if (!v) return -1;
            if (!parse_double_val(v, &args->start) || args->start < 0.0) {
                fprintf(stderr, "luma-dotplay: --start must be zero or greater\n");
                return -1;
            }
            continue;
        }
        if (flen == 6 && strncmp(a, "--pipe", 6) == 0) {
            const char *v = take_val(argc, argv, &i, eq_val, "--pipe");
            if (!v) return -1;
            if (!parse_pipe_size_str(v, &args->pipe_w, &args->pipe_h)) {
                fprintf(stderr, "luma-dotplay: --pipe must be WxH (got '%s')\n", v);
                return -1;
            }
            args->has_pipe = true;
            continue;
        }
        if (flen == 10 && strncmp(a, "--pipe-fmt", 10) == 0) {
            const char *v = take_val(argc, argv, &i, eq_val, "--pipe-fmt");
            if (!v) return -1;
            if (strcmp(v, "rgb24") == 0) args->pipe_fmt = PIPE_FMT_RGB24;
            else if (strcmp(v, "rgba") == 0) args->pipe_fmt = PIPE_FMT_RGBA;
            else if (strcmp(v, "rgb48le") == 0) args->pipe_fmt = PIPE_FMT_RGB48LE;
            else {
                fprintf(stderr, "luma-dotplay: invalid --pipe-fmt '%s' (choose rgb24, rgba, or rgb48le)\n", v);
                return -1;
            }
            continue;
        }
        if (flen == 12 && strncmp(a, "--hdr-source", 12) == 0) {
            const char *v = take_val(argc, argv, &i, eq_val, "--hdr-source");
            if (!v) return -1;
            if (strcmp(v, "auto") == 0) args->hdr_source = HDR_SRC_AUTO;
            else if (strcmp(v, "sdr") == 0) args->hdr_source = HDR_SRC_SDR;
            else if (strcmp(v, "pq") == 0) args->hdr_source = HDR_SRC_PQ;
            else if (strcmp(v, "hlg") == 0) args->hdr_source = HDR_SRC_HLG;
            else {
                fprintf(stderr, "luma-dotplay: invalid --hdr-source '%s' (choose auto, sdr, pq, or hlg)\n", v);
                return -1;
            }
            continue;
        }
        if (flen == 8 && strncmp(a, "--volume", 8) == 0) {
            const char *v = take_val(argc, argv, &i, eq_val, "--volume");
            if (!v) return -1;
            char *end = NULL;
            errno = 0;
            long vol = strtol(v, &end, 10);
            if (errno != 0 || end == v || *end != '\0' || vol < 0 || vol > 100) {
                fprintf(stderr, "luma-dotplay: --volume must be between 0 and 100 (got '%s')\n", v);
                return -1;
            }
            args->volume = (int)vol;
            continue;
        }
        if (flen == 7 && strncmp(a, "--gamma", 7) == 0) {
            const char *v = take_val(argc, argv, &i, eq_val, "--gamma");
            if (!v) return -1;
            if (!parse_bounded("--gamma", v, 0.30, 2.00, &args->gamma)) return -1;
            args->has_gamma = true;
            continue;
        }
        if (flen == 12 && strncmp(a, "--dot-radius", 12) == 0) {
            const char *v = take_val(argc, argv, &i, eq_val, "--dot-radius");
            if (!v) return -1;
            if (!parse_bounded("--dot-radius", v, 0.20, 0.50, &args->dot_radius)) return -1;
            continue;
        }
        if ((flen == 9 && strncmp(a, "--bg-tint", 9) == 0) ||
            (flen == 10 && strncmp(a, "--bg-scale", 10) == 0)) {
            const char *v = take_val(argc, argv, &i, eq_val, "--bg-tint");
            if (!v) return -1;
            if (!parse_bounded("--bg-tint", v, 0.0, 0.25, &args->bg_tint)) return -1;
            continue;
        }

        fprintf(stderr, "luma-dotplay: unknown option '%s'\n", a);
        return -1;
    }

    if (!args->video_path) {
        if (args->has_pipe) {
            args->video_path = "-";
        } else {
            fprintf(stderr, "luma-dotplay: missing VIDEO_PATH (try --help)\n");
            return -1;
        }
    }
    return 0;
}


static hdr_source_t resolve_hdr_source(const ld_video_info_t *info, hdr_source_t override) {
    if (override != HDR_SRC_AUTO) return override;
    if (info && info->color_transfer[0] != '\0') {
        if (strcasecmp(info->color_transfer, "smpte2084") == 0) return HDR_SRC_PQ;
        if (strcasecmp(info->color_transfer, "arib-std-b67") == 0) return HDR_SRC_HLG;
    }
    return HDR_SRC_SDR;
}

static bool is_rgb_pix_fmt_local(const char *fmt) {
    static const char *const pfxs[] = {
        "rgb", "bgr", "0rgb", "0bgr", "gbr", "argb", "abgr", "pal"
    };
    if (!fmt || !*fmt) return false;
    for (size_t i = 0; i < sizeof(pfxs) / sizeof(pfxs[0]); i++) {
        if (strncmp(fmt, pfxs[i], strlen(pfxs[i])) == 0) return true;
    }
    return false;
}

static bool is_valid_zscale_primary(const char *p) {
    if (!p || !*p) return false;
    return strcmp(p, "bt709") == 0 || strcmp(p, "bt2020") == 0 ||
           strcmp(p, "smpte432") == 0 || strcmp(p, "smpte431") == 0 ||
           strcmp(p, "bt470bg") == 0 || strcmp(p, "smpte170m") == 0;
}

static bool is_valid_zscale_matrix(const char *m) {
    if (!m || !*m) return false;
    return strcmp(m, "bt709") == 0 || strcmp(m, "bt2020nc") == 0 ||
           strcmp(m, "bt2020c") == 0 || strcmp(m, "bt470bg") == 0 ||
           strcmp(m, "smpte170m") == 0 || strcmp(m, "gbr") == 0;
}

static int build_hdr_tonemap_filter(
    int width,
    int height,
    double fps,
    const ld_video_info_t *info,
    hdr_source_t resolved_hdr,
    float hdr_peak_val,
    char *out,
    size_t out_size
) {
    const char *tin = (resolved_hdr == HDR_SRC_PQ) ? "smpte2084" : "arib-std-b67";
    const char *pin = (info && is_valid_zscale_primary(info->color_primaries))
                          ? info->color_primaries : "bt2020";
    bool is_rgb_in = (info && is_rgb_pix_fmt_local(info->pix_fmt));
    const char *min_m = "bt2020nc";
    const char *in_range = "tv";
    if (is_rgb_in) {
        min_m = "gbr";
        in_range = "pc";
    } else {
        if (info && is_valid_zscale_matrix(info->color_space)) {
            min_m = info->color_space;
        }
        if (info && strncmp(info->pix_fmt, "yuvj", 4) == 0) {
            in_range = "pc";
        }
    }
    bool shrinking = true;
    if (info && info->width > 0 && info->height > 0) {
        double rw = (double)info->width / (double)width;
        double rh = (double)info->height / (double)height;
        shrinking = (rw < rh ? rw : rh) >= 1.0;
    }
    const char *zfilt = shrinking ? "bilinear" : "bicubic";
    int npl = 100;
    const char *tm = "tonemap=tonemap=hable:desat=0";
    if (hdr_peak_val > 0.0f) {
        double raw_npl = 100.0 + 25.0 * (double)hdr_peak_val;
        if (raw_npl < 120.0) raw_npl = 120.0;
        if (raw_npl > 300.0) raw_npl = 300.0;
        npl = (int)lrint(raw_npl);
        tm = "tonemap=tonemap=mobius:param=0.3:desat=0";
    }
    int n;
    if (is_rgb_in) {
        n = snprintf(
            out, out_size,
            "fps=%.12g,format=gbrpf32le,"
            "setparams=range=pc:color_primaries=%s:color_trc=%s:colorspace=gbr,"
            "zscale=t=linear:npl=%d,zscale=w=%d:h=%d:p=bt709:f=%s,%s,"
            "zscale=t=bt709:m=gbr:r=pc,format=rgb48le",
            fps, pin, tin, npl, width, height, zfilt, tm
        );
    } else {
        n = snprintf(
            out, out_size,
            "fps=%.12g,"
            "setparams=range=%s:color_primaries=%s:color_trc=%s:colorspace=%s,"
            "zscale=t=linear:npl=%d,format=gbrpf32le,"
            "zscale=w=%d:h=%d:p=bt709:f=%s,%s,"
            "zscale=t=bt709:m=gbr:r=pc,format=rgb48le",
            fps, in_range, pin, tin, min_m, npl, width, height, zfilt, tm
        );
    }
    return (n > 0 && (size_t)n < out_size) ? 0 : -1;
}


typedef enum {
    HUD_INFO = 0,
    HUD_SEEK = 1,
    HUD_PAUSE = 2,
    HUD_PLAY = 3,
    HUD_VOL = 4,
    HUD_MUTE = 5,
} hud_kind_t;

static uint16_t font_3x5_glyph(char ch) {
    switch (toupper((unsigned char)ch)) {
    case '0': return 0x7B6Fu;
    case '1': return 0x2C97u;
    case '2': return 0x73E7u;
    case '3': return 0x73CFu;
    case '4': return 0x5BC9u;
    case '5': return 0x79CFu;
    case '6': return 0x79EFu;
    case '7': return 0x7252u;
    case '8': return 0x7BEFu;
    case '9': return 0x7BCFu;
    case ':': return 0x0410u;
    case '/': return 0x12A4u;
    case '%': return 0x52A5u;
    case '-': return 0x01C0u;
    case '+': return 0x05D0u;
    case '>': return 0x4DF4u;
    case '<': return 0x17D9u;
    case '|': return 0x5B6Du;
    case 'V': return 0x5B6Au;
    case 'O': return 0x7B6Fu;
    case 'L': return 0x4927u;
    case 'M': return 0x5FEDu;
    case 'U': return 0x5B6Fu;
    case 'T': return 0x7492u;
    case 'E': return 0x79A7u;
    case 'X': return 0x5AADu;
    default:  return 0u;
    }
}

static inline uint8_t blend_u8(uint8_t dst, uint8_t src, float alpha) {
    float v = (float)dst * (1.0f - alpha) + (float)src * alpha + 0.5f;
    if (v < 0.0f) return 0u;
    if (v > 255.0f) return 255u;
    return (uint8_t)v;
}

static void hud_blend_rect(
    uint8_t *rgb, int w, int h,
    int x0, int y0, int x1, int y1,
    uint8_t cr, uint8_t cg, uint8_t cb, float alpha
) {
    if (alpha <= 0.0f) return;
    if (alpha > 1.0f) alpha = 1.0f;
    if (x0 < 0) x0 = 0;
    if (y0 < 0) y0 = 0;
    if (x1 > w) x1 = w;
    if (y1 > h) y1 = h;
    if (x0 >= x1 || y0 >= y1) return;
    for (int y = y0; y < y1; y++) {
        uint8_t *row = rgb + (size_t)y * (size_t)w * 3u;
        for (int x = x0; x < x1; x++) {
            uint8_t *px = row + (size_t)x * 3u;
            px[0] = blend_u8(px[0], cr, alpha);
            px[1] = blend_u8(px[1], cg, alpha);
            px[2] = blend_u8(px[2], cb, alpha);
        }
    }
}

static void hud_draw_text_3x5(
    uint8_t *rgb, int w, int h,
    int x, int y, const char *text,
    uint8_t cr, uint8_t cg, uint8_t cb, float alpha, int max_x
) {
    int limit_x = max_x < w ? max_x : w;
    if (alpha > 1.0f) alpha = 1.0f;
    int cursor = x;
    for (const char *s = text; *s; s++) {
        if (cursor + 3 > limit_x) break;
        uint16_t bits = font_3x5_glyph(*s);
        if (bits) {
            for (int gy = 0; gy < 5; gy++) {
                int py = y + gy;
                if (py < 0 || py >= h) continue;
                uint16_t row_bits = (bits >> ((4 - gy) * 3)) & 7u;
                uint8_t *row = rgb + (size_t)py * (size_t)w * 3u;
                for (int gx = 0; gx < 3; gx++) {
                    if (row_bits & (4u >> gx)) {
                        int px = cursor + gx;
                        if (px >= 0 && px < limit_x) {
                            uint8_t *dst = row + (size_t)px * 3u;
                            dst[0] = blend_u8(dst[0], cr, alpha);
                            dst[1] = blend_u8(dst[1], cg, alpha);
                            dst[2] = blend_u8(dst[2], cb, alpha);
                        }
                    }
                }
            }
        }
        cursor += 4;
    }
}

static void format_mmss(double sec, char out[16]) {
    int total = (int)(sec + 0.001);
    if (total < 0) total = 0;
    int mins = total / 60;
    if (mins > 999) mins = 999;
    int secs = total % 60;
    snprintf(out, 16, "%02d:%02d", mins, secs);
}

static void hud_render_rgb(
    uint8_t *rgb,
    int width,
    int height,
    float alpha,
    double pts,
    bool has_duration,
    double duration,
    bool paused,
    hud_kind_t kind,
    int volume,
    bool muted,
    bool has_audio
) {
    if (!rgb || alpha <= 0.0f || width < 48 || height < 24) return;
    int pad_x = width / 24; if (pad_x < 2) pad_x = 2;
    int pad_y = height / 24; if (pad_y < 1) pad_y = 1;
    int hud_h = (height >= 40) ? 13 : 11;
    int y1 = height - pad_y;
    int y0 = y1 - hud_h; if (y0 < 0) y0 = 0;
    int x0 = pad_x;
    int x1 = width - pad_x;
    if (x1 - x0 < 36 || y1 - y0 < 10) return;

    hud_blend_rect(rgb, width, height, x0, y0, x1, y1, 10, 12, 18, 0.74f * alpha);
    hud_blend_rect(rgb, width, height, x0, y0, x1, y0 + 1, 65, 78, 102, 0.65f * alpha);

    int inner_x0 = x0 + 2;
    int inner_x1 = x1 - 2;
    int text_y = y0 + 2;
    int bar_h = 2;
    int bar_y = ((y1 - y0) >= 12) ? (y1 - 3) : (y1 - 2);

    bool is_vol = (kind == HUD_VOL || kind == HUD_MUTE);
    char t_pts[16], t_dur[16], time_text[40], vol_text[24];
    format_mmss(pts, t_pts);
    if (has_duration && duration > 0.0) {
        format_mmss(duration, t_dur);
        snprintf(time_text, sizeof(time_text), "%s/%s", t_pts, t_dur);
    } else {
        snprintf(time_text, sizeof(time_text), "%s", t_pts);
    }
    if (muted) snprintf(vol_text, sizeof(vol_text), "MUTE");
    else snprintf(vol_text, sizeof(vol_text), "VOL %d%%", volume);

    char icon = (is_vol && muted) ? 'X' : (is_vol ? 'V' : (paused ? '|' : '>'));
    char left_label[64], right_label[48];
    right_label[0] = '\0';
    if (is_vol) {
        snprintf(left_label, sizeof(left_label), "%c %s", icon, vol_text);
        if (inner_x1 - inner_x0 >= 92) {
            snprintf(right_label, sizeof(right_label), "%s", time_text);
        }
    } else {
        snprintf(left_label, sizeof(left_label), "%c %s", icon, time_text);
        if (has_audio && (inner_x1 - inner_x0) >= 88) {
            if (muted) snprintf(right_label, sizeof(right_label), "MUTE");
            else snprintf(right_label, sizeof(right_label), "V%d%%", volume);
        }
    }

    hud_draw_text_3x5(rgb, width, height, inner_x0, text_y, left_label,
                      242, 246, 255, alpha, inner_x1);
    if (right_label[0] != '\0') {
        int rw = (int)strlen(right_label) * 4 - 1;
        int rx = inner_x1 - rw;
        if (rx > inner_x0 + (int)strlen(left_label) * 4 + 2) {
            uint8_t rr = muted ? 255 : 175;
            uint8_t rg = muted ? 110 : 225;
            uint8_t rb = muted ? 110 : 200;
            hud_draw_text_3x5(rgb, width, height, rx, text_y, right_label,
                              rr, rg, rb, alpha, inner_x1);
        }
    }

    int bar_w = inner_x1 - inner_x0;
    if (bar_w >= 8) {
        hud_blend_rect(rgb, width, height, inner_x0, bar_y, inner_x1, bar_y + bar_h,
                       54, 62, 78, 0.85f * alpha);
        double frac = 0.0;
        uint8_t fr = 80, fg = 212, fb = 255;
        if (is_vol) {
            frac = muted ? 0.0 : ((double)volume / 100.0);
            if (muted) { fr = 255; fg = 95; fb = 95; }
            else { fr = 90; fg = 235; fb = 150; }
        } else if (has_duration && duration > 0.0) {
            frac = pts / duration;
            if (paused) { fr = 255; fg = 195; fb = 70; }
        }
        if (frac < 0.0) frac = 0.0;
        if (frac > 1.0) frac = 1.0;
        int fill_w = (int)lrint((double)bar_w * frac);
        if (fill_w > 0) {
            hud_blend_rect(rgb, width, height, inner_x0, bar_y,
                           inner_x0 + fill_w, bar_y + bar_h,
                           fr, fg, fb, 0.95f * alpha);
        }
        if (is_vol || (has_duration && duration > 0.0)) {
            int kx = inner_x0 + fill_w - 1;
            if (kx < inner_x0) kx = inner_x0;
            if (kx > inner_x1 - 2) kx = inner_x1 - 2;
            hud_blend_rect(rgb, width, height, kx, bar_y - 1,
                           kx + 2, bar_y + bar_h + 1,
                           255, 255, 255, alpha);
        }
    }
}


typedef struct {
    bool enabled;
    bool opened;
    bool closed;
    bool paused;
    bool eof;
    int out_fd;
    uint16_t stream_id;
    int volume;
    bool muted;
    char path[4096];

    pid_t pid;
    int pipe_fd;
    uint8_t pcm_buf[AUDIO_CHUNK_SIZE];
    size_t pcm_len;
    uint64_t bytes_sent;
    double segment_started;
    bool has_segment_started;
} audio_player_t;

static void sleep_short_ms(int ms) {
    struct timespec ts;
    ts.tv_sec = ms / 1000;
    ts.tv_nsec = (long)(ms % 1000) * 1000000L;
    while (nanosleep(&ts, &ts) < 0 && errno == EINTR) {}
}

static void audio_stop_child(audio_player_t *a) {
    if (a->pipe_fd >= 0) {
        close(a->pipe_fd);
        a->pipe_fd = -1;
    }
    if (a->pid > 0) {
        int status = 0;
        if (waitpid(a->pid, &status, WNOHANG) == 0) {
            (void)kill(a->pid, SIGTERM);
            double deadline = ld_monotonic_sec() + 0.25;
            bool reaped = false;
            while (ld_monotonic_sec() < deadline) {
                if (waitpid(a->pid, &status, WNOHANG) == a->pid) {
                    reaped = true;
                    break;
                }
                sleep_short_ms(5);
            }
            if (!reaped) {
                (void)kill(a->pid, SIGKILL);
                while (waitpid(a->pid, &status, 0) < 0 && errno == EINTR) {}
            }
        }
        a->pid = -1;
    }
    a->pcm_len = 0;
    a->bytes_sent = 0;
    a->eof = false;
}

static bool audio_spawn_child(audio_player_t *a, double start_sec, double duration_sec) {
    audio_stop_child(a);
    int fds[2];
    if (pipe2(fds, O_CLOEXEC) != 0) return false;
    (void)fcntl(fds[0], F_SETPIPE_SZ, 256 * 1024);

    char start_str[64], dur_str[64];
    char *argv[32];
    int argc = 0;
    argv[argc++] = "/usr/bin/ffmpeg";
    argv[argc++] = "-nostdin";
    argv[argc++] = "-v";
    argv[argc++] = "error";
    if (start_sec > 0.0) {
        snprintf(start_str, sizeof(start_str), "%.12g", start_sec);
        argv[argc++] = "-ss";
        argv[argc++] = start_str;
    }
    argv[argc++] = "-i";
    argv[argc++] = a->path;
    if (duration_sec > 0.0) {
        snprintf(dur_str, sizeof(dur_str), "%.12g", duration_sec);
        argv[argc++] = "-t";
        argv[argc++] = dur_str;
    }
    argv[argc++] = "-map";
    argv[argc++] = "0:a:0";
    argv[argc++] = "-vn";
    argv[argc++] = "-sn";
    argv[argc++] = "-dn";
    argv[argc++] = "-f";
    argv[argc++] = "s16le";
    argv[argc++] = "-ac";
    argv[argc++] = "2";
    argv[argc++] = "-ar";
    argv[argc++] = "48000";
    argv[argc++] = "pipe:1";
    argv[argc] = NULL;

    pid_t pid = fork();
    if (pid < 0) {
        close(fds[0]);
        close(fds[1]);
        return false;
    }
    if (pid == 0) {
        int devnull = open("/dev/null", O_RDWR);
        if (devnull >= 0) {
            dup2(devnull, STDIN_FILENO);
            dup2(devnull, STDERR_FILENO);
            close(devnull);
        }
        dup2(fds[1], STDOUT_FILENO);
        close(fds[0]);
        close(fds[1]);
        execv("/usr/bin/ffmpeg", argv);
        _exit(127);
    }

    close(fds[1]);
    int fl = fcntl(fds[0], F_GETFL, 0);
    if (fl >= 0) (void)fcntl(fds[0], F_SETFL, fl | O_NONBLOCK);
    a->pid = pid;
    a->pipe_fd = fds[0];
    a->pcm_len = 0;
    a->bytes_sent = 0;
    a->eof = false;
    return true;
}

static void audio_init(audio_player_t *a, int out_fd, const char *path, int volume, bool enabled) {
    memset(a, 0, sizeof(*a));
    a->enabled = enabled;
    a->out_fd = out_fd;
    a->stream_id = 1;
    a->volume = volume < 0 ? 0 : (volume > 100 ? 100 : volume);
    a->pid = -1;
    a->pipe_fd = -1;
    if (path) snprintf(a->path, sizeof(a->path), "%s", path);
}

static int audio_effective_vol(const audio_player_t *a) {
    return a->muted ? 0 : a->volume;
}

static void audio_open(audio_player_t *a, double start_sec, double dur_sec, double now_sec) {
    if (!a->enabled || a->closed) return;
    if (!a->opened) {
        if (ld_audio_open(a->out_fd, a->stream_id, AUDIO_SAMPLE_RATE, AUDIO_CHANNELS,
                          audio_effective_vol(a)) == 0) {
            a->opened = true;
        } else {
            return;
        }
    }
    a->segment_started = now_sec;
    a->has_segment_started = true;
    (void)audio_spawn_child(a, start_sec, dur_sec);
}

static void audio_pump(audio_player_t *a, double now_sec) {
    if (!a->enabled || !a->opened || a->closed || a->paused || a->eof || a->pipe_fd < 0) {
        return;
    }
    if (!a->has_segment_started) {
        a->segment_started = now_sec;
        a->has_segment_started = true;
    }
    double play_elapsed = now_sec - a->segment_started;
    if (play_elapsed < 0.0) play_elapsed = 0.0;
    double target_sec = play_elapsed + AUDIO_LEAD_SECONDS;

    for (int chunks = 0; chunks < 4; chunks++) {
        double sent_sec = (double)a->bytes_sent / (double)AUDIO_BYTES_PER_SEC;
        if (sent_sec >= target_sec) break;

        while (a->pcm_len < AUDIO_CHUNK_SIZE) {
            ssize_t n = read(a->pipe_fd, a->pcm_buf + a->pcm_len, AUDIO_CHUNK_SIZE - a->pcm_len);
            if (n > 0) {
                a->pcm_len += (size_t)n;
            } else if (n == 0) {
                a->eof = true;
                break;
            } else if (errno == EINTR) {
                continue;
            } else if (errno == EAGAIN || errno == EWOULDBLOCK) {
                break;
            } else {
                a->eof = true;
                break;
            }
        }

        if (a->pcm_len == AUDIO_CHUNK_SIZE) {
            if (ld_audio_data(a->out_fd, a->stream_id, a->pcm_buf, AUDIO_CHUNK_SIZE, false) == 0) {
                a->bytes_sent += AUDIO_CHUNK_SIZE;
            }
            a->pcm_len = 0;
        } else if (a->eof) {
            size_t aligned = (a->pcm_len / AUDIO_FRAME_ALIGN) * AUDIO_FRAME_ALIGN;
            if (aligned > 0) {
                if (ld_audio_data(a->out_fd, a->stream_id, a->pcm_buf, aligned, false) == 0) {
                    a->bytes_sent += aligned;
                }
            }
            a->pcm_len = 0;
            break;
        } else {
            break;
        }
    }
}

static void audio_pause(audio_player_t *a) {
    if (a->enabled && a->opened && !a->closed && !a->paused) {
        a->paused = true;
        (void)ld_audio_ctrl(a->out_fd, a->stream_id, "pause", 0);
    }
}

static void audio_resume(audio_player_t *a, double pause_dur) {
    if (a->enabled && a->opened && !a->closed && a->paused) {
        a->paused = false;
        if (a->has_segment_started) a->segment_started += pause_dur;
        (void)ld_audio_ctrl(a->out_fd, a->stream_id, "resume", 0);
    }
}

static void audio_flush_stop(audio_player_t *a) {
    if (!a->enabled || !a->opened || a->closed) return;
    (void)ld_audio_ctrl(a->out_fd, a->stream_id, "flush", 0);
    audio_stop_child(a);
}

static void audio_restart_at(audio_player_t *a, double target_pts, double rem_dur, double now_sec) {
    if (!a->enabled || !a->opened || a->closed) return;
    a->segment_started = now_sec;
    a->has_segment_started = true;
    (void)audio_spawn_child(a, target_pts, rem_dur);
}

static void audio_seek(audio_player_t *a, double target_pts, double rem_dur, double now_sec) {
    if (!a->enabled || !a->opened || a->closed) return;
    (void)ld_audio_ctrl(a->out_fd, a->stream_id, "flush", 0);
    a->segment_started = now_sec;
    a->has_segment_started = true;
    (void)audio_spawn_child(a, target_pts, rem_dur);
}

static void audio_loop_restart(audio_player_t *a, double loop_start_pts, double rem_dur, double now_sec) {
    if (!a->enabled || !a->opened || a->closed) return;
    (void)ld_audio_ctrl(a->out_fd, a->stream_id, "flush", 0);
    a->segment_started = now_sec;
    a->has_segment_started = true;
    (void)audio_spawn_child(a, loop_start_pts, rem_dur);
}

static void audio_set_vol_delta(audio_player_t *a, int delta) {
    a->muted = false;
    a->volume += delta;
    if (a->volume < 0) a->volume = 0;
    if (a->volume > 100) a->volume = 100;
    if (a->enabled && a->opened && !a->closed) {
        (void)ld_audio_ctrl(a->out_fd, a->stream_id, "vol", audio_effective_vol(a));
    }
}

static void audio_toggle_mute(audio_player_t *a) {
    a->muted = !a->muted;
    if (a->enabled && a->opened && !a->closed) {
        (void)ld_audio_ctrl(a->out_fd, a->stream_id, "vol", audio_effective_vol(a));
    }
}

static void audio_close(audio_player_t *a) {
    if (a->closed) return;
    a->closed = true;
    if (a->enabled && a->opened) {
        (void)ld_audio_ctrl(a->out_fd, a->stream_id, "close", 0);
    }
    audio_stop_child(a);
}


static size_t read_pipe_peek_fd(int fd, uint8_t *buf, size_t max_bytes) {
    size_t len = 0;
    while (len < max_bytes) {
        ssize_t n = read(fd, buf + len, max_bytes - len);
        if (n > 0) {
            len += (size_t)n;
            if (len >= 65536u) {
                struct pollfd pfd = { .fd = fd, .events = POLLIN, .revents = 0 };
                if (poll(&pfd, 1, 10) <= 0) break;
            }
        } else if (n == 0) {
            break;
        } else if (errno == EINTR) {
            if (g_interrupted) break;
            continue;
        } else {
            break;
        }
    }
    return len;
}

static bool parse_frac_pos_local(const char *s, char sep, double *out) {
    if (!s || !*s || strcmp(s, "N/A") == 0 || strcmp(s, "0/0") == 0) return false;
    const char *mid = strchr(s, sep);
    double val = 0.0;
    if (mid) {
        char *e1 = NULL, *e2 = NULL;
        double num = strtod(s, &e1);
        double den = strtod(mid + 1, &e2);
        if (e1 != mid || e2 == mid + 1 || den == 0.0) return false;
        val = num / den;
    } else {
        char *e = NULL;
        val = strtod(s, &e);
        if (e == s || *e != '\0') return false;
    }
    if (!isfinite(val) || val <= 0.0) return false;
    *out = val;
    return true;
}

static void strip_quotes_local(char *s) {
    size_t len = strlen(s);
    while (len > 0 && (s[len - 1] == '\n' || s[len - 1] == '\r')) s[--len] = '\0';
    if (len >= 2 && s[0] == '"' && s[len - 1] == '"') {
        memmove(s, s + 1, len - 2);
        s[len - 2] = '\0';
    }
}

static bool probe_video_from_buffer(const uint8_t *data, size_t len, ld_video_info_t *out) {
    memset(out, 0, sizeof(*out));
    int in_p[2], out_p[2];
    if (pipe2(in_p, O_CLOEXEC) != 0) return false;
    if (pipe2(out_p, O_CLOEXEC) != 0) { close(in_p[0]); close(in_p[1]); return false; }

    pid_t pid = fork();
    if (pid < 0) {
        close(in_p[0]); close(in_p[1]); close(out_p[0]); close(out_p[1]);
        return false;
    }
    if (pid == 0) {
        int devnull = open("/dev/null", O_WRONLY);
        if (devnull >= 0) { dup2(devnull, STDERR_FILENO); close(devnull); }
        dup2(in_p[0], STDIN_FILENO);
        dup2(out_p[1], STDOUT_FILENO);
        close(in_p[0]); close(in_p[1]); close(out_p[0]); close(out_p[1]);
        char *const argv[] = {
            "/usr/bin/ffprobe", "-v", "error", "-show_streams", "-show_format",
            "-of", "flat", "-i", "pipe:0", NULL
        };
        execv("/usr/bin/ffprobe", argv);
        _exit(127);
    }
    close(in_p[0]);
    close(out_p[1]);

    int fl_in = fcntl(in_p[1], F_GETFL, 0);
    if (fl_in >= 0) (void)fcntl(in_p[1], F_SETFL, fl_in | O_NONBLOCK);
    int fl_out = fcntl(out_p[0], F_GETFL, 0);
    if (fl_out >= 0) (void)fcntl(out_p[0], F_SETFL, fl_out | O_NONBLOCK);

    char obuf[32768];
    size_t olen = 0;
    size_t woff = 0;
    bool in_open = (len > 0);
    if (!in_open) { close(in_p[1]); in_p[1] = -1; }
    bool out_open = true;

    while (in_open || out_open) {
        struct pollfd pfds[2] = {
            { .fd = in_open ? in_p[1] : -1, .events = POLLOUT, .revents = 0 },
            { .fd = out_open ? out_p[0] : -1, .events = POLLIN, .revents = 0 },
        };
        int rc = poll(pfds, 2, 2000);
        if (rc <= 0) {
            if (rc < 0 && errno == EINTR) continue;
            break;
        }
        if (in_open && (pfds[0].revents & (POLLOUT | POLLERR | POLLHUP))) {
            ssize_t w = write(in_p[1], data + woff, len - woff);
            if (w > 0) {
                woff += (size_t)w;
                if (woff >= len) { close(in_p[1]); in_p[1] = -1; in_open = false; }
            } else if (w < 0 && (errno == EAGAIN || errno == EINTR)) {

            } else {
                close(in_p[1]); in_p[1] = -1; in_open = false;
            }
        }
        if (out_open && (pfds[1].revents & (POLLIN | POLLHUP | POLLERR))) {
            char tmp[1024];
            ssize_t r = read(out_p[0], tmp, sizeof(tmp));
            if (r > 0) {
                size_t avail = sizeof(obuf) - 1 - olen;
                size_t cp = (size_t)r < avail ? (size_t)r : avail;
                memcpy(obuf + olen, tmp, cp);
                olen += cp;
            } else if (r == 0 || (errno != EAGAIN && errno != EINTR)) {
                close(out_p[0]); out_p[0] = -1; out_open = false;
            }
        }
    }
    if (in_p[1] >= 0) close(in_p[1]);
    if (out_p[0] >= 0) close(out_p[0]);
    obuf[olen] = '\0';

    int status = 0;
    while (waitpid(pid, &status, 0) < 0 && errno == EINTR) {}
    if (!WIFEXITED(status) || WEXITSTATUS(status) != 0) return false;

    double avg_fps = 0.0, r_fps = 0.0, dar = 0.0, sar = 1.0;
    bool has_avg = false, has_r = false, has_dar = false;
    bool has_rot = false;
    double rot_deg = 0.0;
    int v_idx = -1;


    char *copy = strdup(obuf);
    if (!copy) return false;
    for (char *line = copy; line && *line; ) {
        char *nl = strchr(line, '\n');
        if (nl) *nl = '\0';
        if (strncmp(line, "streams.stream.", 15) == 0) {
            char *dot = strchr(line + 15, '.');
            if (dot && strncmp(dot, ".codec_type=", 12) == 0) {
                char *val = dot + 12;
                strip_quotes_local(val);
                if (strcmp(val, "video") == 0 && v_idx < 0) {
                    v_idx = atoi(line + 15);
                }
            }
        }
        line = nl ? nl + 1 : NULL;
    }
    free(copy);
    if (v_idx < 0) return false;

    char pfx[48];
    snprintf(pfx, sizeof(pfx), "streams.stream.%d.", v_idx);
    size_t pfx_len = strlen(pfx);

    for (char *line = obuf; line && *line; ) {
        char *nl = strchr(line, '\n');
        if (nl) *nl = '\0';
        char *eq = strchr(line, '=');
        if (eq && strncmp(line, pfx, pfx_len) == 0) {
            *eq = '\0';
            const char *key = line + pfx_len;
            char *val = eq + 1;
            strip_quotes_local(val);
            if (strcmp(key, "width") == 0) out->width = atoi(val);
            else if (strcmp(key, "height") == 0) out->height = atoi(val);
            else if (strcmp(key, "pix_fmt") == 0) snprintf(out->pix_fmt, sizeof(out->pix_fmt), "%s", val);
            else if (strcmp(key, "color_space") == 0) snprintf(out->color_space, sizeof(out->color_space), "%s", val);
            else if (strcmp(key, "color_transfer") == 0) snprintf(out->color_transfer, sizeof(out->color_transfer), "%s", val);
            else if (strcmp(key, "color_primaries") == 0) snprintf(out->color_primaries, sizeof(out->color_primaries), "%s", val);
            else if (strcmp(key, "avg_frame_rate") == 0) has_avg = parse_frac_pos_local(val, '/', &avg_fps);
            else if (strcmp(key, "r_frame_rate") == 0) has_r = parse_frac_pos_local(val, '/', &r_fps);
            else if (strcmp(key, "display_aspect_ratio") == 0) has_dar = parse_frac_pos_local(val, ':', &dar);
            else if (strcmp(key, "sample_aspect_ratio") == 0) { double s = 0.0; if (parse_frac_pos_local(val, ':', &s)) sar = s; }
            else if (!has_rot && (strstr(key, ".rotation") != NULL || strcasecmp(key, "tags.rotate") == 0)) {
                double deg = 0.0;
                if (parse_double_val(val, &deg)) { rot_deg = deg; has_rot = true; }
            }
        }
        line = nl ? nl + 1 : NULL;
    }

    if (out->width <= 0 || out->height <= 0) return false;
    out->fps = has_avg ? avg_fps : (has_r ? r_fps : 30.0);
    out->aspect = has_dar ? dar : ((double)out->width * sar / (double)out->height);
    if (has_rot) {
        int r = ((int)lrint(rot_deg) % 360 + 360) % 360;
        static const int cardinals[4] = {0, 90, 180, 270};
        for (int k = 0; k < 4; k++) {
            int d = abs(r - cardinals[k]);
            if (d <= 1 || d >= 359) {
                r = cardinals[k];
                break;
            }
        }
        if (r == 90 || r == 270) {
            int tmp = out->width;
            out->width = out->height;
            out->height = tmp;
            out->aspect = 1.0 / out->aspect;
        }
        out->rotation = r;
    }
    return true;
}

typedef struct {
    pid_t pid;
    int out_fd;
    int in_fd;
    int src_pipe_fd;
    uint8_t *peek_buf;
    size_t peek_len;
    size_t frame_bytes;
    uint8_t *frame_buf;
    pthread_t feed_thread;
    bool feed_started;
    volatile sig_atomic_t cancel;
} encoded_pipe_t;

static void *encoded_pipe_feeder(void *arg) {
    encoded_pipe_t *ep = (encoded_pipe_t *)arg;
    size_t off = 0;
    while (!ep->cancel && off < ep->peek_len) {
        ssize_t w = write(ep->in_fd, ep->peek_buf + off, ep->peek_len - off);
        if (w > 0) off += (size_t)w;
        else if (w < 0 && errno == EINTR) continue;
        else goto done;
    }
    uint8_t buf[32768];
    while (!ep->cancel) {
        struct pollfd pfd = { .fd = ep->src_pipe_fd, .events = POLLIN, .revents = 0 };
        int rc = poll(&pfd, 1, 50);
        if (rc < 0) {
            if (errno == EINTR) continue;
            break;
        }
        if (rc == 0) continue;
        ssize_t r = read(ep->src_pipe_fd, buf, sizeof(buf));
        if (r <= 0) {
            if (r < 0 && errno == EINTR) continue;
            break;
        }
        size_t woff = 0;
        while (!ep->cancel && woff < (size_t)r) {
            ssize_t w = write(ep->in_fd, buf + woff, (size_t)r - woff);
            if (w > 0) woff += (size_t)w;
            else if (w < 0 && errno == EINTR) continue;
            else goto done;
        }
    }
done:
    if (ep->in_fd >= 0) {
        close(ep->in_fd);
        ep->in_fd = -1;
    }
    return NULL;
}

static void encoded_pipe_close(encoded_pipe_t *ep) {
    if (!ep) return;
    ep->cancel = 1;
    if (ep->out_fd >= 0) { close(ep->out_fd); ep->out_fd = -1; }
    if (ep->pid > 0) {
        int status = 0;
        if (waitpid(ep->pid, &status, WNOHANG) == 0) {
            (void)kill(ep->pid, SIGTERM);
            double deadline = ld_monotonic_sec() + 0.25;
            bool reaped = false;
            while (ld_monotonic_sec() < deadline) {
                if (waitpid(ep->pid, &status, WNOHANG) == ep->pid) { reaped = true; break; }
                sleep_short_ms(5);
            }
            if (!reaped) {
                (void)kill(ep->pid, SIGKILL);
                while (waitpid(ep->pid, &status, 0) < 0 && errno == EINTR) {}
            }
        }
        ep->pid = -1;
    }
    if (ep->feed_started) {
        pthread_join(ep->feed_thread, NULL);
        ep->feed_started = false;
    }
    if (ep->in_fd >= 0) { close(ep->in_fd); ep->in_fd = -1; }
    free(ep->frame_buf);
    ep->frame_buf = NULL;
    free(ep);
}

static encoded_pipe_t *encoded_pipe_open(
    int src_pipe_fd,
    uint8_t *peek_buf,
    size_t peek_len,
    int width,
    int height,
    double duration_sec,
    const char *vf,
    char *errbuf,
    size_t errsize
) {
    encoded_pipe_t *ep = (encoded_pipe_t *)calloc(1, sizeof(*ep));
    if (!ep) return NULL;
    ep->pid = -1;
    ep->out_fd = -1;
    ep->in_fd = -1;
    ep->src_pipe_fd = src_pipe_fd;
    ep->peek_buf = peek_buf;
    ep->peek_len = peek_len;
    ep->frame_bytes = (size_t)width * (size_t)height * 6u;
    ep->frame_buf = (uint8_t *)malloc(ep->frame_bytes);
    if (!ep->frame_buf) {
        if (errbuf && errsize) snprintf(errbuf, errsize, "out of memory");
        encoded_pipe_close(ep);
        return NULL;
    }

    int in_p[2], out_p[2];
    if (pipe2(in_p, O_CLOEXEC) != 0) {
        if (errbuf && errsize) snprintf(errbuf, errsize, "pipe failed");
        encoded_pipe_close(ep);
        return NULL;
    }
    if (pipe2(out_p, O_CLOEXEC) != 0) {
        close(in_p[0]); close(in_p[1]);
        if (errbuf && errsize) snprintf(errbuf, errsize, "pipe failed");
        encoded_pipe_close(ep);
        return NULL;
    }
    (void)fcntl(out_p[0], F_SETPIPE_SZ, 1024 * 1024);

    char dur_str[64];
    char *argv[32];
    int argc = 0;
    argv[argc++] = "/usr/bin/ffmpeg";
    argv[argc++] = "-nostdin";
    argv[argc++] = "-v";
    argv[argc++] = "error";
    argv[argc++] = "-i";
    argv[argc++] = "pipe:0";
    if (duration_sec > 0.0) {
        snprintf(dur_str, sizeof(dur_str), "%.12g", duration_sec);
        argv[argc++] = "-t";
        argv[argc++] = dur_str;
    }
    argv[argc++] = "-map";
    argv[argc++] = "0:v:0";
    argv[argc++] = "-an";
    argv[argc++] = "-sn";
    argv[argc++] = "-dn";
    argv[argc++] = "-vf";
    argv[argc++] = (char *)vf;
    argv[argc++] = "-pix_fmt";
    argv[argc++] = "rgb48le";
    argv[argc++] = "-f";
    argv[argc++] = "rawvideo";
    argv[argc++] = "pipe:1";
    argv[argc] = NULL;

    pid_t pid = fork();
    if (pid < 0) {
        close(in_p[0]); close(in_p[1]); close(out_p[0]); close(out_p[1]);
        if (errbuf && errsize) snprintf(errbuf, errsize, "fork failed");
        encoded_pipe_close(ep);
        return NULL;
    }
    if (pid == 0) {
        int devnull = open("/dev/null", O_WRONLY);
        if (devnull >= 0) { dup2(devnull, STDERR_FILENO); close(devnull); }
        dup2(in_p[0], STDIN_FILENO);
        dup2(out_p[1], STDOUT_FILENO);
        close(in_p[0]); close(in_p[1]); close(out_p[0]); close(out_p[1]);
        execv("/usr/bin/ffmpeg", argv);
        _exit(127);
    }
    close(in_p[0]);
    close(out_p[1]);
    ep->pid = pid;
    ep->in_fd = in_p[1];
    ep->out_fd = out_p[0];

    if (pthread_create(&ep->feed_thread, NULL, encoded_pipe_feeder, ep) != 0) {
        if (errbuf && errsize) snprintf(errbuf, errsize, "pthread_create failed");
        encoded_pipe_close(ep);
        return NULL;
    }
    ep->feed_started = true;
    return ep;
}

static void resize_rgb24_bilinear(
    const uint8_t *src, int sw, int sh,
    uint8_t *dst, int dw, int dh
) {
    if (sw == dw && sh == dh) {
        memcpy(dst, src, (size_t)sw * (size_t)sh * 3u);
        return;
    }
    const double sy_scale = (double)sh / (double)dh;
    const double sx_scale = (double)sw / (double)dw;
    for (int y = 0; y < dh; y++) {
        double fy = ((double)y + 0.5) * sy_scale - 0.5;
        if (fy < 0.0) fy = 0.0;
        if (fy > (double)(sh - 1)) fy = (double)(sh - 1);
        int y0 = (int)floor(fy);
        int y1 = (y0 + 1 < sh) ? (y0 + 1) : (sh - 1);
        double wy = fy - (double)y0;
        const uint8_t *r0 = src + (size_t)y0 * (size_t)sw * 3u;
        const uint8_t *r1 = src + (size_t)y1 * (size_t)sw * 3u;
        uint8_t *out = dst + (size_t)y * (size_t)dw * 3u;
        for (int x = 0; x < dw; x++) {
            double fx = ((double)x + 0.5) * sx_scale - 0.5;
            if (fx < 0.0) fx = 0.0;
            if (fx > (double)(sw - 1)) fx = (double)(sw - 1);
            int x0 = (int)floor(fx);
            int x1 = (x0 + 1 < sw) ? (x0 + 1) : (sw - 1);
            double wx = fx - (double)x0;
            for (int c = 0; c < 3; c++) {
                double top = r0[x0 * 3 + c] * (1.0 - wx) + r0[x1 * 3 + c] * wx;
                double bot = r1[x0 * 3 + c] * (1.0 - wx) + r1[x1 * 3 + c] * wx;
                double val = top * (1.0 - wy) + bot * wy + 0.5;
                if (val < 0.0) val = 0.0;
                if (val > 255.0) val = 255.0;
                out[x * 3 + c] = (uint8_t)val;
            }
        }
    }
}


typedef enum {
    FROZEN_2X4 = 0,
    FROZEN_1X2_SYM = 1,
    FROZEN_1X2_RGB = 2,
} frozen_layout_t;

static uint8_t *pack_frozen_cells(
    const uint8_t *payload,
    int cols,
    int rows,
    frozen_layout_t layout
) {
    size_t cell_bytes = (layout == FROZEN_2X4) ? 24u : (layout == FROZEN_1X2_SYM ? 8u : 6u);
    uint8_t *out = (uint8_t *)malloc((size_t)rows * (size_t)cols * cell_bytes);
    if (!out) return NULL;

    if (layout == FROZEN_2X4) {
        const size_t stride = (size_t)cols * 2u * 3u;
        for (int r = 0; r < rows; r++) {
            for (int c = 0; c < cols; c++) {
                uint8_t *dst = out + ((size_t)r * (size_t)cols + (size_t)c) * 24u;
                for (int dy = 0; dy < 4; dy++) {
                    const uint8_t *src = payload + (size_t)(r * 4 + dy) * stride + (size_t)c * 6u;
                    memcpy(dst + (size_t)dy * 6u, src, 6u);
                }
            }
        }
    } else {
        const size_t px_b = (layout == FROZEN_1X2_SYM) ? 4u : 3u;
        const size_t stride = (size_t)cols * px_b;
        for (int r = 0; r < rows; r++) {
            for (int c = 0; c < cols; c++) {
                uint8_t *dst = out + ((size_t)r * (size_t)cols + (size_t)c) * (px_b * 2u);
                memcpy(dst,        payload + (size_t)(r * 2)     * stride + (size_t)c * px_b, px_b);
                memcpy(dst + px_b, payload + (size_t)(r * 2 + 1) * stride + (size_t)c * px_b, px_b);
            }
        }
    }
    return out;
}

static bool crop_frozen_cells(
    const uint8_t *frozen,
    int frozen_cols,
    int r0,
    int c0,
    int view_rows,
    int view_cols,
    frozen_layout_t layout,
    uint8_t *out
) {
    if (layout == FROZEN_2X4) {
        const size_t out_stride = (size_t)view_cols * 6u;
        for (int r = 0; r < view_rows; r++) {
            for (int c = 0; c < view_cols; c++) {
                const uint8_t *cell = frozen + ((size_t)(r0 + r) * (size_t)frozen_cols + (size_t)(c0 + c)) * 24u;
                for (int dy = 0; dy < 4; dy++) {
                    memcpy(out + (size_t)(r * 4 + dy) * out_stride + (size_t)c * 6u,
                           cell + (size_t)dy * 6u, 6u);
                }
            }
        }
    } else {
        const size_t px_b = (layout == FROZEN_1X2_SYM) ? 4u : 3u;
        const size_t out_stride = (size_t)view_cols * px_b;
        for (int r = 0; r < view_rows; r++) {
            for (int c = 0; c < view_cols; c++) {
                const uint8_t *cell = frozen + ((size_t)(r0 + r) * (size_t)frozen_cols + (size_t)(c0 + c)) * (px_b * 2u);
                memcpy(out + (size_t)(r * 2)     * out_stride + (size_t)c * px_b, cell, px_b);
                memcpy(out + (size_t)(r * 2 + 1) * out_stride + (size_t)c * px_b, cell + px_b, px_b);
            }
        }
    }
    return true;
}


typedef struct {
    cli_args_t args;
    char resolved_path[4096];
    ld_video_info_t info;
    ld_term_t term;
    ld_caps_t caps;
    ld_input_parser_t parser;
    ld_encoder_t *encoder;


    bool is_pipe;
    bool is_raw_pipe;
    bool is_encoded_pipe;
    int pipe_fd;
    int tty_fd;
    uint8_t *peek_buf;
    size_t peek_len;
    uint8_t *pipe_in_buf;
    size_t pipe_in_cap;
    uint8_t *pipe_rgb_buf;
    size_t pipe_rgb_cap;
    int32_t pipe_gamma_lut[256];
    bool has_pipe_gamma_lut;
    int64_t pipe_max_frames;
    int64_t pipe_frames_read;
    encoded_pipe_t *enc_pipe;

    double fps;
    double period;
    bool native;
    bool use_zlib;
    bool no_cursor_move;
    bool full_height;
    bool flow_control;
    bool ui_ack;
    int bg_scale;
    int dot_radius_pct;
    int hdr_peak;
    float tone_hdr_peak;
    hdr_source_t resolved_hdr_src;
    uint32_t effects;
    bool merge;
    float gamma;

    int term_cols;
    int term_rows;
    int cols;
    int rows;
    int img_w;
    int img_h;


    ld_ffmpeg_source_t *ff;
    ld_tone_mapper_t *tm;
    double stream_start_pts;
    int64_t loop_max_frames;
    int64_t loop_frames_read;
    int64_t loop_pass_start;
    int loop_pass_index;


    audio_player_t audio;


    double hud_until;
    hud_kind_t hud_kind;
    double hud_last_draw;
    bool hud_was_visible;


    uint8_t *rgb_buf;
    size_t rgb_cap;
    uint8_t *hud_rgb;
    size_t hud_rgb_cap;
    uint8_t *sym_buf;
    size_t sym_cap;
    uint8_t *last_rgb;
    size_t last_rgb_cap;
    bool has_last_rgb;
    uint8_t *pending_rgb;
    size_t pending_rgb_cap;
    bool has_pending_rgb;
    uint8_t *crop_buf;
    size_t crop_cap;


    uint32_t base_ack;
    int in_flight;
    uint64_t frames_read;
    uint64_t frames_sent;
    uint64_t frames_dropped;
    uint64_t total_frames_played;

    bool has_started;
    double started;
    double segment_start_pts;
    double loop_start_pts;
    int64_t segment_frame_index;


    bool quit_requested;
    bool paused;
    bool still_holding;
    double paused_at;
    bool pending_pause_toggle;
    bool pending_resume;

    bool has_pending_seek;
    double pending_seek_target;
    double last_seek_input_at;
    int last_seek_dir;
    int seek_streak;

    bool resize_pending;
    double last_resize_at;


    bool magnifier_active;
    uint8_t *frozen_cells;
    int frozen_cols;
    int frozen_rows;
    int view_cols;
    int view_rows;
    double pan_cx;
    double pan_cy;
    bool has_last_crop;
    int last_crop_r0;
    int last_crop_c0;
    double pending_pan_dx;
    double pending_pan_dy;

    char err[512];
    bool had_error;
} player_t;

static bool grow_u8(uint8_t **buf, size_t *cap, size_t need) {
    if (need <= *cap) return true;
    uint8_t *p = (uint8_t *)realloc(*buf, need);
    if (!p) return false;
    *buf = p;
    *cap = need;
    return true;
}

static void player_trigger_hud(player_t *p, hud_kind_t kind) {
    p->hud_until = ld_monotonic_sec() + HUD_HOLD_SECONDS;
    p->hud_kind = kind;
    p->hud_last_draw = -1e18;
}

static float player_hud_alpha(const player_t *p, double now) {
    double rem = p->hud_until - now;
    if (rem <= 0.0) return 0.0f;
    if (rem >= HUD_FADE_SECONDS) return 1.0f;
    return (float)(rem / HUD_FADE_SECONDS);
}

static frozen_layout_t player_frozen_layout(const player_t *p) {
    if (mode_is_2x4_grid(p->args.mode)) return FROZEN_2X4;
    return p->native ? FROZEN_1X2_SYM : FROZEN_1X2_RGB;
}

static void player_close_stream(player_t *p) {
    if (p->ff) {
        ld_ffmpeg_close(p->ff);
        p->ff = NULL;
    }
    if (p->enc_pipe) {
        encoded_pipe_close(p->enc_pipe);
        p->enc_pipe = NULL;
    }
    if (p->tm) {
        ld_tone_mapper_destroy(p->tm);
        p->tm = NULL;
    }
}

static bool player_fit_grid(const player_t *p, int tc, int tr, int *oc, int *orows) {
    if (ld_calculate_grid(
            p->info.aspect, 1.0, tc, tr, p->args.columns,
            p->full_height, p->args.mode, oc, orows) != 0) {
        return false;
    }
    return ld_validate_grid(*oc, *orows, p->args.mode);
}

static double wrap_loop_pts(const player_t *p, double pts) {
    if (!p->info.has_duration || p->info.duration <= 0.0) {
        return pts > 0.0 ? pts : 0.0;
    }
    double dur = p->info.duration;
    if (pts < dur) {
        double m = fmod(pts, dur);
        return m < 0.0 ? m + dur : m;
    }
    double span = dur - p->loop_start_pts;
    if (span <= 0.0) {
        double m = fmod(pts, dur);
        return m < 0.0 ? m + dur : m;
    }
    double m = fmod(pts - dur, span);
    if (m < 0.0) m += span;
    return p->loop_start_pts + m;
}

static double current_pts(const player_t *p) {
    int64_t idx = p->segment_frame_index > 1 ? (p->segment_frame_index - 1) : 0;
    double pts = p->segment_start_pts + (double)idx * p->period;
    if (p->info.has_duration && p->info.duration > 0.0) {
        if (p->args.loop) return wrap_loop_pts(p, pts);
        double cap = p->info.duration - 0.05;
        if (cap < 0.0) cap = 0.0;
        if (pts < 0.0) pts = 0.0;
        if (pts > cap) pts = cap;
        return pts;
    }
    return pts > 0.0 ? pts : 0.0;
}

static double clamp_seek_target(const player_t *p, double target) {
    if (p->info.has_duration && p->info.duration > 0.0) {
        if (p->args.loop) return wrap_loop_pts(p, target);
        double cap = p->info.duration - 0.05;
        if (cap < 0.0) cap = 0.0;
        if (target < 0.0) target = 0.0;
        if (target > cap) target = cap;
        return target;
    }
    return target > 0.0 ? target : 0.0;
}

static double remaining_play_duration(const player_t *p) {
    if (p->args.duration <= 0.0) return 0.0;
    double played = (double)p->total_frames_played * p->period;
    double rem = p->args.duration - played;
    return rem > p->period ? rem : p->period;
}

static ld_ffmpeg_source_t *player_spawn_ffmpeg(
    player_t *p, int w, int h, double start_pts, double dur
) {
    if (p->resolved_hdr_src == HDR_SRC_PQ || p->resolved_hdr_src == HDR_SRC_HLG) {
        char vf[2048];
        if (build_hdr_tonemap_filter(
                w, h, p->fps, &p->info, p->resolved_hdr_src,
                p->tone_hdr_peak, vf, sizeof(vf)) != 0) {
            snprintf(p->err, sizeof(p->err), "failed to build HDR tone-map filter");
            return NULL;
        }
        return ld_ffmpeg_open_vf(
            p->resolved_path, w, h, start_pts, dur, vf, true, p->err, sizeof(p->err)
        );
    }
    return ld_ffmpeg_open(
        p->resolved_path, w, h, p->fps, start_pts, dur,
        &p->info, false, true, p->err, sizeof(p->err)
    );
}

static bool player_open_stream(player_t *p, double start_pts, int cols, int rows, double rem_dur) {
    player_close_stream(p);
    int w = mode_is_2x4_grid(p->args.mode) ? (2 * cols) : cols;
    int h = mode_is_2x4_grid(p->args.mode) ? (4 * rows) : (2 * rows);
    size_t rgb_bytes = (size_t)w * (size_t)h * 3u;
    size_t sym_bytes = (size_t)w * (size_t)h * 4u;

    if (!grow_u8(&p->rgb_buf, &p->rgb_cap, rgb_bytes) ||
        !grow_u8(&p->hud_rgb, &p->hud_rgb_cap, rgb_bytes) ||
        !grow_u8(&p->sym_buf, &p->sym_cap, sym_bytes) ||
        !grow_u8(&p->last_rgb, &p->last_rgb_cap, rgb_bytes) ||
        !grow_u8(&p->pending_rgb, &p->pending_rgb_cap, rgb_bytes)) {
        snprintf(p->err, sizeof(p->err), "out of memory allocating frame buffers");
        p->had_error = true;
        return false;
    }

    p->cols = cols;
    p->rows = rows;
    p->img_w = w;
    p->img_h = h;

    if (p->is_raw_pipe) {
        size_t bpp = (p->args.pipe_fmt == PIPE_FMT_RGB24) ? 3u
                     : (p->args.pipe_fmt == PIPE_FMT_RGBA ? 4u : 6u);
        size_t in_bytes = (size_t)p->args.pipe_w * (size_t)p->args.pipe_h * bpp;
        size_t src_rgb = (size_t)p->args.pipe_w * (size_t)p->args.pipe_h * 3u;
        if (!grow_u8(&p->pipe_in_buf, &p->pipe_in_cap, in_bytes) ||
            !grow_u8(&p->pipe_rgb_buf, &p->pipe_rgb_cap, src_rgb)) {
            snprintf(p->err, sizeof(p->err), "out of memory allocating pipe buffers");
            p->had_error = true;
            return false;
        }
        p->has_pipe_gamma_lut = p->args.has_gamma &&
                                ld_build_gamma_lut(p->args.gamma, p->pipe_gamma_lut);
        p->pipe_frames_read = 0;
        p->pipe_max_frames = -1;
        if (rem_dur > 0.0) {
            int64_t mf = (int64_t)ceil(rem_dur * p->fps - 1e-9);
            p->pipe_max_frames = mf > 1 ? mf : 1;
        }
        return true;
    }

    p->tm = ld_tone_mapper_create(w, h, p->gamma, p->fps, !p->args.has_gamma, p->merge);
    if (!p->tm) {
        snprintf(p->err, sizeof(p->err), "failed to initialize tone mapper");
        p->had_error = true;
        return false;
    }
    float white = (p->resolved_hdr_src == HDR_SRC_PQ || p->resolved_hdr_src == HDR_SRC_HLG)
                      ? 65535.0f
                      : ld_rgb48_white_level(w, h, &p->info);
    ld_tone_mapper_set_white(p->tm, white);

    if (p->is_encoded_pipe) {
        char vf[2048];
        int vrc;
        if (p->resolved_hdr_src == HDR_SRC_PQ || p->resolved_hdr_src == HDR_SRC_HLG) {
            vrc = build_hdr_tonemap_filter(
                w, h, p->fps, &p->info, p->resolved_hdr_src,
                p->tone_hdr_peak, vf, sizeof(vf)
            );
        } else {
            vrc = ld_build_video_filter(w, h, p->fps, &p->info, false, vf, sizeof(vf));
        }
        if (vrc != 0) {
            snprintf(p->err, sizeof(p->err), "failed to build pipe video filter");
            p->had_error = true;
            return false;
        }
        p->enc_pipe = encoded_pipe_open(
            p->pipe_fd, p->peek_buf, p->peek_len, w, h, rem_dur, vf, p->err, sizeof(p->err)
        );
        if (!p->enc_pipe) {
            p->had_error = true;
            return false;
        }
        return true;
    }

    p->stream_start_pts = start_pts;
    p->loop_frames_read = 0;
    p->loop_pass_start = 0;
    p->loop_pass_index = 0;
    p->loop_max_frames = -1;
    if (p->args.loop && rem_dur > 0.0) {
        int64_t mf = (int64_t)ceil(rem_dur * p->fps - 1e-9);
        p->loop_max_frames = mf > 1 ? mf : 1;
    }

    double ff_dur = p->args.loop ? 0.0 : rem_dur;
    p->ff = player_spawn_ffmpeg(p, w, h, start_pts, ff_dur);
    if (!p->ff) {
        p->had_error = true;
        return false;
    }
    p->loop_pass_index = 1;
    return true;
}

static void player_poll_input(player_t *p);

static int read_fd_exact_interruptible(player_t *p, int fd, uint8_t *dst, size_t need) {
    size_t off = 0;
    while (off < need) {
        if (g_interrupted || p->quit_requested) return 0;
        struct pollfd pfd = { .fd = fd, .events = POLLIN, .revents = 0 };
        int rc = poll(&pfd, 1, 20);
        if (rc < 0) {
            if (errno == EINTR) continue;
            snprintf(p->err, sizeof(p->err), "pipe read error: %s", strerror(errno));
            p->had_error = true;
            return -1;
        }
        if (rc == 0) {
            player_poll_input(p);
            continue;
        }
        ssize_t n = read(fd, dst + off, need - off);
        if (n > 0) {
            off += (size_t)n;
        } else if (n == 0) {
            if (off == 0) return 0;
            snprintf(p->err, sizeof(p->err), "pipe ended with a truncated frame");
            p->had_error = true;
            return -1;
        } else if (errno == EINTR || errno == EAGAIN) {
            continue;
        } else {
            snprintf(p->err, sizeof(p->err), "pipe read error: %s", strerror(errno));
            p->had_error = true;
            return -1;
        }
    }
    return 1;
}


static int player_read_next_rgb(player_t *p) {
    if (p->is_raw_pipe) {
        if (p->pipe_max_frames >= 0 && p->pipe_frames_read >= p->pipe_max_frames) {
            return 0;
        }
        size_t bpp = (p->args.pipe_fmt == PIPE_FMT_RGB24) ? 3u
                     : (p->args.pipe_fmt == PIPE_FMT_RGBA ? 4u : 6u);
        size_t in_bytes = (size_t)p->args.pipe_w * (size_t)p->args.pipe_h * bpp;
        int rc = read_fd_exact_interruptible(p, p->pipe_fd, p->pipe_in_buf, in_bytes);
        if (rc <= 0) return rc;
        p->pipe_frames_read++;

        size_t npx = (size_t)p->args.pipe_w * (size_t)p->args.pipe_h;
        const uint8_t *src_rgb = p->pipe_in_buf;
        if (p->args.pipe_fmt == PIPE_FMT_RGBA) {
            for (size_t i = 0; i < npx; i++) {
                p->pipe_rgb_buf[i * 3 + 0] = p->pipe_in_buf[i * 4 + 0];
                p->pipe_rgb_buf[i * 3 + 1] = p->pipe_in_buf[i * 4 + 1];
                p->pipe_rgb_buf[i * 3 + 2] = p->pipe_in_buf[i * 4 + 2];
            }
            src_rgb = p->pipe_rgb_buf;
        } else if (p->args.pipe_fmt == PIPE_FMT_RGB48LE) {
            for (size_t i = 0; i < npx * 3u; i++) {
                p->pipe_rgb_buf[i] = p->pipe_in_buf[i * 2u + 1u];
            }
            src_rgb = p->pipe_rgb_buf;
        }
        resize_rgb24_bilinear(src_rgb, p->args.pipe_w, p->args.pipe_h,
                              p->rgb_buf, p->img_w, p->img_h);
        if (p->has_pipe_gamma_lut) {
            ld_apply_gamma_u8_neon(p->rgb_buf, p->rgb_buf,
                                   (size_t)p->img_w * (size_t)p->img_h,
                                   p->pipe_gamma_lut);
        }
        return 1;
    }

    if (p->is_encoded_pipe) {
        if (!p->enc_pipe) return 0;
        int rc = read_fd_exact_interruptible(
            p, p->enc_pipe->out_fd, p->enc_pipe->frame_buf, p->enc_pipe->frame_bytes
        );
        if (rc <= 0) return rc;
        ld_tone_mapper_map(p->tm, (const uint16_t *)p->enc_pipe->frame_buf, p->rgb_buf);
        return 1;
    }

    if (p->args.loop && p->loop_max_frames >= 0 && p->loop_frames_read >= p->loop_max_frames) {
        return 0;
    }
    for (;;) {
        bool pending_wrap = false;
        if (!p->ff) {
            if (!p->args.loop) return 0;
            p->loop_pass_start = p->loop_frames_read;
            pending_wrap = (p->loop_pass_index > 0);
            double pass_start = !pending_wrap ? p->stream_start_pts : p->args.start;
            p->loop_pass_index++;
            p->ff = player_spawn_ffmpeg(p, p->img_w, p->img_h, pass_start, 0.0);
            if (!p->ff) {
                p->had_error = true;
                return -1;
            }
        }
        const uint8_t *raw48 = NULL;
        int rc = ld_ffmpeg_read_frame(p->ff, &raw48, p->err, sizeof(p->err));
        if (rc == 1 && raw48 != NULL) {
            ld_tone_mapper_map(p->tm, (const uint16_t *)raw48, p->rgb_buf);
            p->loop_frames_read++;
            if (pending_wrap) {
                audio_loop_restart(&p->audio, p->loop_start_pts,
                                   remaining_play_duration(p), ld_monotonic_sec());
            }
            return 1;
        }
        if (rc < 0) {
            p->had_error = true;
            return -1;
        }

        ld_ffmpeg_close(p->ff);
        p->ff = NULL;
        if (!p->args.loop || p->loop_frames_read == p->loop_pass_start) {
            return 0;
        }
    }
}

static bool player_in_magnifier(const player_t *p) {
    return p->paused && p->magnifier_active &&
           !p->pending_pause_toggle && !p->pending_resume;
}

static void player_queue_seek(player_t *p, int dir) {
    if (p->is_pipe || p->still_holding) return;
    double now = ld_monotonic_sec();
    if (dir == p->last_seek_dir && (now - p->last_seek_input_at) <= 0.85 + 1e-9) {
        p->seek_streak++;
    } else {
        p->seek_streak = 1;
        p->last_seek_dir = dir;
    }
    p->last_seek_input_at = now;
    double step = (p->seek_streak <= 2) ? 5.0 : (p->seek_streak <= 4 ? 15.0 : 30.0);
    double base = p->has_pending_seek ? p->pending_seek_target : current_pts(p);
    p->pending_seek_target = clamp_seek_target(p, base + (double)dir * step);
    p->has_pending_seek = true;
    player_trigger_hud(p, HUD_SEEK);
}

static void player_handle_event(player_t *p, const ld_input_event_t *ev, bool allow_interrupt) {
    if (ev->kind == LD_EV_UI_ACK) {
        if (p->ui_ack) {
            uint32_t serial = ev->ack_id - p->base_ack;
            if (serial > 0 && (uint64_t)serial <= p->frames_sent) {
                int rem = (int)(p->frames_sent - (uint64_t)serial);
                if (rem < p->in_flight) p->in_flight = rem;
            }
        }
        return;
    }
    if (ev->kind == LD_EV_DA1) {
        if (!p->ui_ack && p->in_flight > 0) {
            p->in_flight--;
        }
        return;
    }
    if (!allow_interrupt) return;

    if (ev->kind == LD_EV_SIGINT) {
        g_interrupted = 1;
        return;
    }
    if (ev->kind == LD_EV_KEY) {
        const char *k = ev->key;
        if (strcmp(k, "q") == 0 ||
            ((p->still_holding || p->is_pipe) && strcmp(k, "esc") == 0)) {
            p->quit_requested = true;
            return;
        }
        if (strcmp(k, "+") == 0 || strcmp(k, "=") == 0 || strcmp(k, "]") == 0) {
            audio_set_vol_delta(&p->audio, +10);
            player_trigger_hud(p, HUD_VOL);
            return;
        }
        if (strcmp(k, "-") == 0 || strcmp(k, "[") == 0) {
            audio_set_vol_delta(&p->audio, -10);
            player_trigger_hud(p, HUD_VOL);
            return;
        }
        if (strcmp(k, "m") == 0) {
            audio_toggle_mute(&p->audio);
            player_trigger_hud(p, p->audio.muted ? HUD_MUTE : HUD_VOL);
            return;
        }
        if (strcmp(k, "i") == 0) {
            player_trigger_hud(p, HUD_INFO);
            return;
        }
        if (strcmp(k, " ") == 0 || strcmp(k, "p") == 0 || strcmp(k, "k") == 0) {
            if (p->still_holding) {
                if (p->magnifier_active) p->pending_resume = true;
                return;
            }
            p->pending_pause_toggle = !p->pending_pause_toggle;
            return;
        }
        if (!p->still_holding && !p->is_pipe && strcmp(k, "j") == 0) { player_queue_seek(p, -1); return; }
        if (!p->still_holding && !p->is_pipe && strcmp(k, "l") == 0) { player_queue_seek(p, +1); return; }
        if (player_in_magnifier(p)) {
            int sx = p->view_cols / 4; if (sx < 1) sx = 1;
            int sy = p->view_rows / 4; if (sy < 1) sy = 1;
            if (strcmp(k, "left") == 0 || strcmp(k, "a") == 0) p->pending_pan_dx -= sx;
            else if (strcmp(k, "right") == 0 || strcmp(k, "d") == 0) p->pending_pan_dx += sx;
            else if (strcmp(k, "up") == 0 || strcmp(k, "w") == 0) p->pending_pan_dy -= sy;
            else if (strcmp(k, "down") == 0 || strcmp(k, "s") == 0) p->pending_pan_dy += sy;
            return;
        }
        if (!p->still_holding && !p->is_pipe) {
            if (strcmp(k, "left") == 0 || strcmp(k, "a") == 0) player_queue_seek(p, -1);
            else if (strcmp(k, "right") == 0 || strcmp(k, "d") == 0) player_queue_seek(p, +1);
        }
        return;
    }
    if (ev->kind == LD_EV_MOUSE && ev->mouse_pressed) {
        int btn = ev->mouse_btn;
        int col = ev->mouse_col;
        int row = ev->mouse_row;
        if (player_in_magnifier(p)) {
            int wy = p->view_rows / 5; if (wy < 1) wy = 1;
            if (btn == 64) { p->pending_pan_dy -= wy; return; }
            if (btn == 65) { p->pending_pan_dy += wy; return; }
            if (btn == 0) {
                int bx = (int)(p->term_cols * 0.22); if (bx < 1) bx = 1;
                int by = (int)(p->term_rows * 0.22); if (by < 1) by = 1;
                int sx = p->view_cols / 4; if (sx < 1) sx = 1;
                int sy = p->view_rows / 4; if (sy < 1) sy = 1;
                if (col <= bx) p->pending_pan_dx -= sx;
                else if (col > p->term_cols - bx) p->pending_pan_dx += sx;
                else if (row <= by) p->pending_pan_dy -= sy;
                else if (row > p->term_rows - by) p->pending_pan_dy += sy;
                else p->pending_resume = true;
            }
            return;
        }
        if (btn == 0 && !p->still_holding) {
            int left_edge = p->term_cols / 3;
            int right_edge = (p->term_cols * 2) / 3;
            if (!p->is_pipe && col <= left_edge) player_queue_seek(p, -1);
            else if (!p->is_pipe && col > right_edge) player_queue_seek(p, +1);
            else p->pending_pause_toggle = !p->pending_pause_toggle;
        }
    }
}

static void player_consume_bytes(player_t *p, const uint8_t *buf, size_t n, bool allow_interrupt) {
    ld_input_event_t evs[64];
    double now = ld_monotonic_sec();
    size_t off = 0;
    while (off < n) {
        if (p->parser.len == 1 && p->parser.buf[0] == 0x1Bu &&
            (buf[off] == 0x1Bu || buf[off] == 0x03u)) {
            p->parser.len = 0;
            ld_input_event_t esc_ev;
            memset(&esc_ev, 0, sizeof(esc_ev));
            esc_ev.kind = LD_EV_KEY;
            strcpy(esc_ev.key, "esc");
            player_handle_event(p, &esc_ev, allow_interrupt);
        }
        size_t end = off + 1;
        while (end < n) {
            if (buf[end - 1] == 0x1Bu && (buf[end] == 0x1Bu || buf[end] == 0x03u)) {
                break;
            }
            end++;
        }
        size_t cnt = ld_input_parser_feed(&p->parser, buf + off, end - off, now, evs, 64);
        for (size_t i = 0; i < cnt; i++) {
            player_handle_event(p, &evs[i], allow_interrupt);
        }
        off = end;
    }
}

static void player_flush_esc(player_t *p) {
    ld_input_event_t ev;
    if (ld_input_parser_flush_esc(&p->parser, ld_monotonic_sec(), &ev) > 0) {
        player_handle_event(p, &ev, true);
    }
}

static void player_check_sigwinch(player_t *p) {
    if (g_resized) {
        g_resized = 0;
        p->resize_pending = true;
        p->last_resize_at = ld_monotonic_sec();
    }
}

static void player_poll_input(player_t *p) {
    player_check_sigwinch(p);
    if (!p->flow_control && !p->term.interactive) return;
    uint8_t buf[4096];
    for (int i = 0; i < 64; i++) {
        ssize_t n = ld_term_read(&p->term, buf, sizeof(buf), 0.0);
        if (n <= 0) break;
        player_consume_bytes(p, buf, (size_t)n, true);
    }
    player_flush_esc(p);
}

static bool player_seek_due(const player_t *p, double now) {
    return p->has_pending_seek &&
           (now - p->last_seek_input_at) >= LD_DEFAULT_SEEK_DEBOUNCE - 1e-9;
}

static bool player_resize_due(const player_t *p, double now) {
    return p->args.alt_screen && p->resize_pending &&
           (now - p->last_resize_at) >= LD_DEFAULT_RESIZE_DEBOUNCE - 1e-9;
}

static bool player_has_immediate_action(const player_t *p) {
    double now = ld_monotonic_sec();
    return g_interrupted || p->quit_requested ||
           (p->frames_sent > 0 && (p->pending_pause_toggle || p->pending_resume)) ||
           p->pending_pan_dx != 0.0 || p->pending_pan_dy != 0.0 ||
           player_seek_due(p, now) || player_resize_due(p, now);
}

static double player_next_debounce_wait(const player_t *p, double max_wait) {
    double now = ld_monotonic_sec();
    double wait = max_wait;
    if (p->has_pending_seek) {
        double d = p->last_seek_input_at + LD_DEFAULT_SEEK_DEBOUNCE - now;
        if (d < 0.0) d = 0.0;
        if (d < wait) wait = d;
    }
    if (p->args.alt_screen && p->resize_pending) {
        double d = p->last_resize_at + LD_DEFAULT_RESIZE_DEBOUNCE - now;
        if (d < 0.0) d = 0.0;
        if (d < wait) wait = d;
    }
    return wait;
}

static void player_wait_until(player_t *p, double target) {
    uint8_t buf[4096];
    for (;;) {
        player_check_sigwinch(p);
        audio_pump(&p->audio, ld_monotonic_sec());
        if (player_has_immediate_action(p)) return;
        double rem = target - ld_monotonic_sec();
        if (rem <= 0.0) return;
        double step = player_next_debounce_wait(p, rem < 0.02 ? rem : 0.02);
        if (step <= 0.0) return;
        ssize_t n = ld_term_read(&p->term, buf, sizeof(buf), step);
        if (n > 0) player_consume_bytes(p, buf, (size_t)n, true);
        player_flush_esc(p);
    }
}

static bool player_wait_for_slot(player_t *p) {
    if (!p->flow_control) return true;
    uint8_t buf[4096];
    double deadline = ld_monotonic_sec() + LD_ACK_TIMEOUT_SECONDS;
    while (p->in_flight >= LD_MAX_IN_FLIGHT) {
        player_check_sigwinch(p);
        audio_pump(&p->audio, ld_monotonic_sec());
        if (g_interrupted || p->quit_requested) return false;
        double rem = deadline - ld_monotonic_sec();
        if (rem <= 0.0) {
            if (p->ui_ack) {
                char fence[64];
                int n = snprintf(fence, sizeof(fence), "\x1b_Lv=1,a=k,i=%u\x1b\\",
                                 (uint32_t)(p->base_ack + p->frames_sent));
                if (n > 0) (void)ld_write_all(p->term.out_fd, fence, (size_t)n);
            }
            deadline = ld_monotonic_sec() + LD_ACK_TIMEOUT_SECONDS;
            rem = LD_ACK_TIMEOUT_SECONDS;
        }
        if (p->term.input_eof) {
            snprintf(p->err, sizeof(p->err), "terminal input closed");
            p->had_error = true;
            return false;
        }
        ssize_t n = ld_term_read(&p->term, buf, sizeof(buf), rem < 0.02 ? rem : 0.02);
        if (n > 0) player_consume_bytes(p, buf, (size_t)n, true);
        player_flush_esc(p);
    }
    return true;
}

static bool player_send_encoded(player_t *p, const uint8_t *pkt, size_t pkt_len) {
    if (!player_wait_for_slot(p)) return false;
    if (g_interrupted || p->quit_requested) return false;

    if (p->flow_control) {
        char fence[64];
        size_t flen = 0;
        if (p->ui_ack) {
            int n = snprintf(fence, sizeof(fence), "\x1b_Lv=1,a=k,i=%u\x1b\\",
                             (uint32_t)(p->base_ack + p->frames_sent + 1));
            flen = n > 0 ? (size_t)n : 0;
        } else {
            memcpy(fence, "\x1b[c", 3);
            flen = 3;
        }
        struct iovec iov[2] = {
            { .iov_base = (void *)pkt, .iov_len = pkt_len },
            { .iov_base = fence, .iov_len = flen },
        };
        if (ld_writev_all(p->term.out_fd, iov, 2) != 0) {
            snprintf(p->err, sizeof(p->err), "terminal output closed");
            p->had_error = true;
            return false;
        }
        p->in_flight++;
    } else {
        if (ld_write_all(p->term.out_fd, pkt, pkt_len) != 0) {
            snprintf(p->err, sizeof(p->err), "terminal output closed");
            p->had_error = true;
            return false;
        }
    }
    p->frames_sent++;
    return true;
}

static bool player_encode_and_send_payload(
    player_t *p,
    const uint8_t *payload,
    size_t payload_len,
    int cols,
    int rows,
    bool first
) {
    const uint8_t *pkt = NULL;
    size_t pkt_len = 0;
    int rc;
    if (p->native || p->args.mode == LD_MODE_BRAILLE) {
        ld_frame_opts_t opts;
        memset(&opts, 0, sizeof(opts));
        opts.cols = cols;
        opts.rows = rows;
        opts.mode = p->args.mode;
        opts.first = first;
        opts.use_zlib = p->use_zlib;
        opts.block_id = 1;
        opts.no_cursor_move = p->args.alt_screen && p->no_cursor_move;
        opts.bg_scale = p->bg_scale;
        opts.dot_radius_pct = p->dot_radius_pct;
        opts.hdr_peak = p->hdr_peak;
        opts.effects = p->effects;
        opts.term_cols = p->term_cols;
        opts.term_rows = p->term_rows;
        opts.alt_screen = p->args.alt_screen;
        opts.emit_prefix = true;
        rc = (p->args.mode == LD_MODE_BRAILLE)
                 ? ld_encode_braille_frame(p->encoder, payload, payload_len, &opts, p->native, &pkt, &pkt_len)
                 : ld_encode_luma_frame(p->encoder, payload, payload_len, &opts, &pkt, &pkt_len);
    } else {
        rc = ld_encode_ansi_frame(
            p->encoder, payload, cols, rows, p->args.mode,
            p->term_cols, p->term_rows, p->args.alt_screen, first, &pkt, &pkt_len
        );
    }
    if (rc != 0 || !pkt) {
        snprintf(p->err, sizeof(p->err), "frame encoding failed");
        p->had_error = true;
        return false;
    }
    return player_send_encoded(p, pkt, pkt_len);
}

static bool player_encode_and_send_rgb(
    player_t *p,
    const uint8_t *rgb,
    int cols,
    int rows,
    bool first,
    bool allow_hud
) {
    int w = mode_is_2x4_grid(p->args.mode) ? (2 * cols) : cols;
    int h = mode_is_2x4_grid(p->args.mode) ? (4 * rows) : (2 * rows);
    size_t rgb_len = (size_t)w * (size_t)h * 3u;

    const uint8_t *src_rgb = rgb;
    if (allow_hud && !p->magnifier_active && w >= 48 && h >= 24) {
        double now = ld_monotonic_sec();
        float alpha = player_hud_alpha(p, now);
        if (alpha > 0.0f && grow_u8(&p->hud_rgb, &p->hud_rgb_cap, rgb_len)) {
            memcpy(p->hud_rgb, rgb, rgb_len);
            double hud_pts = p->has_pending_seek ? p->pending_seek_target : current_pts(p);
            hud_render_rgb(
                p->hud_rgb, w, h, alpha, hud_pts,
                p->info.has_duration, p->info.duration,
                p->paused, p->hud_kind,
                p->audio.volume, p->audio.muted, p->audio.enabled
            );
            src_rgb = p->hud_rgb;
            p->hud_last_draw = now;
            p->hud_was_visible = true;
        } else {
            p->hud_was_visible = false;
        }
    }

    if (p->native && !mode_is_2x4_grid(p->args.mode)) {
        size_t npx = (size_t)cols * (size_t)(rows * 2);
        ld_pack_symbols_neon(src_rgb, p->sym_buf, npx, p->args.mode);
        return player_encode_and_send_payload(p, p->sym_buf, npx * 4u, cols, rows, first);
    }
    return player_encode_and_send_payload(p, src_rgb, rgb_len, cols, rows, first);
}

static void player_redraw_paused_hud(player_t *p) {
    if (!p->paused || p->magnifier_active || !p->has_last_rgb) return;
    if (p->img_w < 48 || p->img_h < 24) return;
    double now = ld_monotonic_sec();
    float alpha = player_hud_alpha(p, now);
    if (alpha > 0.0f) {
        if ((now - p->hud_last_draw) < 0.05 - 1e-9) return;
        (void)player_encode_and_send_rgb(p, p->last_rgb, p->cols, p->rows, false, true);
    } else if (p->hud_was_visible) {
        p->hud_was_visible = false;
        (void)player_encode_and_send_rgb(p, p->last_rgb, p->cols, p->rows, false, false);
    }
}

static void player_pack_current_frozen(player_t *p) {
    free(p->frozen_cells);
    p->frozen_cells = NULL;
    if (!p->has_last_rgb) return;
    frozen_layout_t fl = player_frozen_layout(p);
    const uint8_t *src = p->last_rgb;
    if (fl == FROZEN_1X2_SYM) {
        size_t npx = (size_t)p->cols * (size_t)(p->rows * 2);
        ld_pack_symbols_neon(p->last_rgb, p->sym_buf, npx, p->args.mode);
        src = p->sym_buf;
    }
    p->frozen_cells = pack_frozen_cells(src, p->cols, p->rows, fl);
    p->frozen_cols = p->cols;
    p->frozen_rows = p->rows;
    p->view_cols = p->cols;
    p->view_rows = p->rows;
    p->pan_cx = (double)p->cols * 0.5;
    p->pan_cy = (double)p->rows * 0.5;
    p->has_last_crop = false;
}

static void player_send_frozen_crop(player_t *p, bool first) {
    if (!p->frozen_cells) return;
    double hw = (double)p->view_cols * 0.5;
    double hh = (double)p->view_rows * 0.5;
    if (p->pan_cx < hw) p->pan_cx = hw;
    if (p->pan_cx > p->frozen_cols - hw) p->pan_cx = p->frozen_cols - hw;
    if (p->pan_cy < hh) p->pan_cy = hh;
    if (p->pan_cy > p->frozen_rows - hh) p->pan_cy = p->frozen_rows - hh;

    int c0 = (int)floor(p->pan_cx - hw + 0.5);
    int r0 = (int)floor(p->pan_cy - hh + 0.5);
    if (c0 < 0) c0 = 0;
    if (c0 > p->frozen_cols - p->view_cols) c0 = p->frozen_cols - p->view_cols;
    if (r0 < 0) r0 = 0;
    if (r0 > p->frozen_rows - p->view_rows) r0 = p->frozen_rows - p->view_rows;

    if (!first && p->has_last_crop && p->last_crop_r0 == r0 && p->last_crop_c0 == c0) {
        return;
    }
    p->has_last_crop = true;
    p->last_crop_r0 = r0;
    p->last_crop_c0 = c0;

    frozen_layout_t fl = player_frozen_layout(p);
    size_t cell_bytes = (fl == FROZEN_2X4) ? 24u : (fl == FROZEN_1X2_SYM ? 8u : 6u);
    size_t need = (size_t)p->view_rows * (size_t)p->view_cols * cell_bytes;
    if (!grow_u8(&p->crop_buf, &p->crop_cap, need)) return;

    crop_frozen_cells(p->frozen_cells, p->frozen_cols, r0, c0, p->view_rows, p->view_cols, fl, p->crop_buf);
    (void)player_encode_and_send_payload(p, p->crop_buf, need, p->view_cols, p->view_rows, first);
}

static bool player_reopen_at(player_t *p, double target_pts, int cols, int rows, bool first_frame) {
    if (p->is_pipe) return false;
    if (!player_open_stream(p, target_pts, cols, rows, remaining_play_duration(p))) {
        return true;
    }
    int rc = player_read_next_rgb(p);
    if (rc <= 0) {
        return true;
    }
    p->frames_read++;
    p->segment_start_pts = target_pts;
    p->segment_frame_index = 1;
    double now = ld_monotonic_sec();
    p->started = now;
    p->has_started = true;
    if (p->paused) p->paused_at = now;

    size_t rgb_len = (size_t)p->img_w * (size_t)p->img_h * 3u;
    memcpy(p->last_rgb, p->rgb_buf, rgb_len);
    p->has_last_rgb = true;

    (void)player_encode_and_send_rgb(p, p->rgb_buf, cols, rows, first_frame, true);
    return false;
}

static bool player_resume(player_t *p, bool *reopened) {
    if (p->still_holding) {
        p->pending_pan_dx = 0.0;
        p->pending_pan_dy = 0.0;
        if (p->magnifier_active) {
            int fc = p->frozen_cols, fr = p->frozen_rows;
            (void)player_fit_grid(p, p->term_cols, p->term_rows, &fc, &fr);
            p->magnifier_active = false;
            p->has_last_crop = false;
            if (!p->is_pipe && (fc != p->frozen_cols || fr != p->frozen_rows)) {
                *reopened = true;
                bool eof = player_reopen_at(p, 0.0, fc, fr, true);
                if (!eof) player_pack_current_frozen(p);
                return eof;
            }
            p->view_cols = p->frozen_cols;
            p->view_rows = p->frozen_rows;
            p->cols = p->frozen_cols;
            p->rows = p->frozen_rows;
            player_send_frozen_crop(p, true);
        }
        return false;
    }
    double now = ld_monotonic_sec();
    double pause_dur = now - p->paused_at;
    p->paused = false;
    if (p->has_started) {
        p->started += pause_dur;
    }
    player_trigger_hud(p, HUD_PLAY);
    p->pending_pan_dx = 0.0;
    p->pending_pan_dy = 0.0;
    if (p->args.alt_screen && !p->is_pipe) {
        int fc = 1, fr = 1;
        if (player_fit_grid(p, p->term_cols, p->term_rows, &fc, &fr)) {
            bool needs_refit = p->magnifier_active || (fc != p->cols || fr != p->rows);
            p->magnifier_active = false;
            p->has_last_crop = false;
            if (needs_refit) {
                double pts = current_pts(p);
                *reopened = true;
                bool eof = player_reopen_at(p, pts, fc, fr, true);
                if (!eof) {
                    audio_seek(&p->audio, pts,
                               p->args.loop ? 0.0 : remaining_play_duration(p), p->started);
                    audio_resume(&p->audio, 0.0);
                }
                return eof;
            }
        }
    }
    p->magnifier_active = false;
    p->has_last_crop = false;
    audio_resume(&p->audio, pause_dur);
    return false;
}

static bool player_execute_seek(player_t *p, double target_pts) {
    if (p->is_pipe) return false;
    player_trigger_hud(p, HUD_SEEK);
    audio_flush_stop(&p->audio);
    if (p->paused && p->magnifier_active) {
        p->magnifier_active = false;
        p->has_last_crop = false;
        int fc = p->cols, fr = p->rows;
        (void)player_fit_grid(p, p->term_cols, p->term_rows, &fc, &fr);
        bool eof = player_reopen_at(p, target_pts, fc, fr, true);
        if (!eof) {
            audio_restart_at(&p->audio, target_pts,
                             p->args.loop ? 0.0 : remaining_play_duration(p), p->started);
            player_pack_current_frozen(p);
        }
        return eof;
    }
    bool eof = player_reopen_at(p, target_pts, p->cols, p->rows, p->frames_sent == 0);
    if (!eof) {
        audio_restart_at(&p->audio, target_pts,
                         p->args.loop ? 0.0 : remaining_play_duration(p), p->started);
        if (p->paused) {
            player_pack_current_frozen(p);
        }
    }
    return eof;
}

static bool player_handle_resize(player_t *p, bool *reopened) {
    p->resize_pending = false;
    if (!p->args.alt_screen) return false;
    int nc = 0, nr = 0;
    ld_term_winsize(&p->term, &nc, &nr, NULL, NULL);
    if (nc == p->term_cols && nr == p->term_rows) return false;
    p->term_cols = nc;
    p->term_rows = nr;

    int fc = p->cols, fr = p->rows;
    if (!player_fit_grid(p, nc, nr, &fc, &fr)) return false;

    if (!p->paused) {
        if (!p->is_pipe && (fc != p->cols || fr != p->rows)) {
            double pts = current_pts(p);
            audio_flush_stop(&p->audio);
            *reopened = true;
            bool eof = player_reopen_at(p, pts, fc, fr, true);
            if (!eof) {
                audio_restart_at(&p->audio, pts,
                                 p->args.loop ? 0.0 : remaining_play_duration(p), p->started);
            }
            return eof;
        }
        if (p->has_last_rgb) {
            (void)player_encode_and_send_rgb(p, p->last_rgb, p->cols, p->rows, true, false);
        }
        return false;
    }


    if (!p->frozen_cells && p->has_last_rgb) {
        player_pack_current_frozen(p);
    }
    if (!p->frozen_cells) return false;

    int max_vr = (p->native && p->no_cursor_move) ? nr : (nr > 1 ? nr - 1 : 1);
    if (nc < p->frozen_cols || nr < p->frozen_rows || max_vr < p->frozen_rows) {
        p->magnifier_active = true;
        p->view_cols = p->frozen_cols < nc ? p->frozen_cols : (nc > 1 ? nc : 1);
        p->view_rows = p->frozen_rows < max_vr ? p->frozen_rows : max_vr;
        p->cols = p->view_cols;
        p->rows = p->view_rows;
        p->has_last_crop = false;
        player_send_frozen_crop(p, true);
        return false;
    }
    if (!p->is_pipe && (fc > p->frozen_cols || fr > p->frozen_rows)) {
        p->magnifier_active = false;
        p->has_last_crop = false;
        double pts = p->still_holding ? 0.0 : current_pts(p);
        *reopened = true;
        bool eof = player_reopen_at(p, pts, fc, fr, true);
        if (!eof) {
            audio_seek(&p->audio, pts,
                       p->args.loop ? 0.0 : remaining_play_duration(p), p->started);
            player_pack_current_frozen(p);
        }
        return eof;
    }
    p->magnifier_active = false;
    p->view_cols = p->frozen_cols;
    p->view_rows = p->frozen_rows;
    p->cols = p->frozen_cols;
    p->rows = p->frozen_rows;
    p->has_last_crop = false;
    player_send_frozen_crop(p, true);
    return false;
}

static bool player_process_pending(player_t *p, bool allow_pause, bool *out_reopened) {
    *out_reopened = false;
    if (g_interrupted || p->quit_requested || p->had_error) return true;

    if (p->pending_resume) {
        p->pending_resume = false;
        p->pending_pause_toggle = false;
        if (p->paused) {
            bool ro = false;
            bool eof = player_resume(p, &ro);
            if (ro) *out_reopened = true;
            if (eof || g_interrupted || p->quit_requested || p->had_error) return true;
        }
    }
    if (allow_pause && p->pending_pause_toggle) {
        p->pending_pause_toggle = false;
        if (p->paused) {
            bool ro = false;
            bool eof = player_resume(p, &ro);
            if (ro) *out_reopened = true;
            if (eof || g_interrupted || p->quit_requested || p->had_error) return true;
        } else {
            p->paused = true;
            p->paused_at = ld_monotonic_sec();
            p->magnifier_active = false;
            p->has_last_crop = false;
            audio_pause(&p->audio);
            player_trigger_hud(p, HUD_PAUSE);
            player_pack_current_frozen(p);
        }
    }

    double now = ld_monotonic_sec();
    if (player_seek_due(p, now)) {
        double target = p->pending_seek_target;
        p->has_pending_seek = false;
        *out_reopened = true;
        bool eof = player_execute_seek(p, target);
        if (eof || g_interrupted || p->quit_requested || p->had_error) return true;
    }

    if (player_resize_due(p, ld_monotonic_sec())) {
        bool ro = false;
        bool eof = player_handle_resize(p, &ro);
        if (ro) *out_reopened = true;
        if (eof || g_interrupted || p->quit_requested || p->had_error) return true;
    }

    if (p->paused && p->magnifier_active &&
        (p->pending_pan_dx != 0.0 || p->pending_pan_dy != 0.0)) {
        p->pan_cx += p->pending_pan_dx;
        p->pan_cy += p->pending_pan_dy;
        p->pending_pan_dx = 0.0;
        p->pending_pan_dy = 0.0;
        player_send_frozen_crop(p, false);
        if (g_interrupted || p->quit_requested || p->had_error) return true;
    }
    return false;
}

static void player_play_loop(player_t *p) {
    int dropped = 0;
    uint8_t inbuf[4096];

    for (;;) {
        player_poll_input(p);
        bool reopened = false;
        if (player_process_pending(p, p->frames_sent > 0, &reopened)) return;
        if (reopened) {
            p->has_pending_rgb = false;
            dropped = 0;
            continue;
        }
        if (p->paused) {
            player_redraw_paused_hud(p);
            double wait = player_next_debounce_wait(p, 0.05);
            if (wait > 0.0) {
                if (p->term.input_eof) return;
                ssize_t n = ld_term_read(&p->term, inbuf, sizeof(inbuf), wait);
                if (n > 0) player_consume_bytes(p, inbuf, (size_t)n, true);
                player_flush_esc(p);
            }
            continue;
        }

        size_t rgb_bytes = (size_t)p->img_w * (size_t)p->img_h * 3u;
        if (p->has_pending_rgb) {
            memcpy(p->rgb_buf, p->pending_rgb, rgb_bytes);
            p->has_pending_rgb = false;
        } else {
            int rc = player_read_next_rgb(p);
            if (rc < 0) return;
            if (rc == 0) {
                if (p->has_pending_seek) {
                    double target = p->pending_seek_target;
                    p->has_pending_seek = false;
                    if (player_execute_seek(p, target)) return;
                    dropped = 0;
                    continue;
                }
                if (p->audio.opened && p->has_started && p->segment_frame_index > 0) {
                    double span = (double)p->segment_frame_index * p->period;
                    if (!p->args.loop && p->info.has_duration && p->info.duration > 0.0)
                        span = fmin(span, p->info.duration - p->segment_start_pts);
                    if (p->args.duration > 0.0)
                        span = fmin(span, p->args.duration - fmax(0.0,
                            (double)p->total_frames_played - (double)p->segment_frame_index) * p->period);
                    player_wait_until(p, p->started + span);
                    if (player_has_immediate_action(p) || p->has_pending_seek) continue;
                }
                if (p->args.alt_screen && p->term.interactive && p->frames_sent == 1 &&
                    !p->args.loop && p->args.duration <= 0.0 && p->has_last_rgb && !p->still_holding) {
                    p->still_holding = true;
                    p->paused = true;
                    p->paused_at = ld_monotonic_sec();
                    p->magnifier_active = false;
                    p->has_last_crop = false;
                    player_pack_current_frozen(p);
                    continue;
                }
                return;
            }
            p->frames_read++;
        }

        if (!p->has_started) {
            double now0 = ld_monotonic_sec();
            p->started = now0;
            p->has_started = true;
            if (p->audio.enabled && !p->audio.opened) {
                audio_open(&p->audio, p->segment_start_pts,
                           p->args.loop ? 0.0 : remaining_play_duration(p), now0);
            }
        }
        audio_pump(&p->audio, ld_monotonic_sec());

        double target = p->started + (double)p->segment_frame_index * p->period;
        bool first_in_segment = (p->segment_frame_index == 0);

        player_poll_input(p);
        player_wait_until(p, target);
        if (player_process_pending(p, p->frames_sent > 0, &reopened)) return;
        if (reopened) { dropped = 0; continue; }
        if (p->paused) {
            memcpy(p->pending_rgb, p->rgb_buf, rgb_bytes);
            p->has_pending_rgb = true;
            continue;
        }

        if (!player_wait_for_slot(p)) return;
        if (player_process_pending(p, p->frames_sent > 0, &reopened)) return;
        if (reopened) { dropped = 0; continue; }
        if (p->paused) {
            memcpy(p->pending_rgb, p->rgb_buf, rgb_bytes);
            p->has_pending_rgb = true;
            continue;
        }

        p->segment_frame_index++;
        double now = ld_monotonic_sec();
        bool audio_active = p->audio.enabled && p->audio.opened;
        if (audio_active) {
            if ((now - target) > 0.50) {
                p->started = now - (double)(p->segment_frame_index - 1) * p->period;
                audio_seek(&p->audio, current_pts(p),
                           p->args.loop ? 0.0 : remaining_play_duration(p), now);
            } else if (dropped >= 4 || (now - target) > 0.25) {

            } else if (!first_in_segment && (now - target) > p->period) {
                p->frames_dropped++;
                dropped++;
                continue;
            }
        } else {
            if (dropped >= 4 || (now - target) > 0.25) {
                p->started = now - (double)(p->segment_frame_index - 1) * p->period;
            } else if (!first_in_segment && (now - target) > p->period) {
                p->frames_dropped++;
                dropped++;
                continue;
            }
        }
        dropped = 0;

        if (!player_encode_and_send_rgb(p, p->rgb_buf, p->cols, p->rows, p->frames_sent == 0, true)) {
            return;
        }
        p->total_frames_played++;
        memcpy(p->last_rgb, p->rgb_buf, rgb_bytes);
        p->has_last_rgb = true;
        audio_pump(&p->audio, ld_monotonic_sec());
    }
}

static void player_drain_input(player_t *p) {
    if (!p->term.interactive) return;
    uint8_t buf[4096];
    double start = ld_monotonic_sec();
    for (;;) {
        bool pending = (p->in_flight > 0 || ld_input_parser_has_partial(&p->parser));
        double left = (pending ? 0.5 : LD_DRAIN_SECONDS) - (ld_monotonic_sec() - start);
        if (left <= 0.0 || p->term.input_eof) break;
        ssize_t n = ld_term_read(&p->term, buf, sizeof(buf), left < 0.05 ? left : 0.05);
        if (n > 0) player_consume_bytes(p, buf, (size_t)n, false);
    }
}

int main(int argc, char **argv) {
    player_t *p = (player_t *)calloc(1, sizeof(*p));
    if (!p) return 1;
    p->pipe_fd = STDIN_FILENO;
    p->tty_fd = -1;
    p->hud_until = -1e18;
    p->hud_last_draw = -1e18;

    int parse_rc = parse_cli(argc, argv, &p->args);
    if (parse_rc != 0) {
        free(p);
        return parse_rc > 0 ? 0 : 2;
    }


    struct sigaction sa_int, sa_winch;
    memset(&sa_int, 0, sizeof(sa_int));
    sa_int.sa_handler = on_interrupt_sig;
    sigaction(SIGINT, &sa_int, NULL);
    sigaction(SIGTERM, &sa_int, NULL);
    sigaction(SIGHUP, &sa_int, NULL);
    signal(SIGPIPE, SIG_IGN);

    p->is_raw_pipe = p->args.has_pipe;
    p->is_encoded_pipe = !p->is_raw_pipe && strcmp(p->args.video_path, "-") == 0;
    p->is_pipe = p->is_raw_pipe || p->is_encoded_pipe;

    if (p->is_raw_pipe) {
        p->info.width = p->args.pipe_w;
        p->info.height = p->args.pipe_h;
        p->info.fps = p->args.fps > 0.0 ? p->args.fps : 30.0;
        p->info.aspect = (double)p->args.pipe_w / (double)p->args.pipe_h;
        p->info.has_duration = false;
        p->info.has_audio = false;
    } else if (p->is_encoded_pipe) {
        p->peek_buf = (uint8_t *)malloc(PIPE_PEEK_MAX);
        if (!p->peek_buf) {
            fprintf(stderr, "luma-dotplay: out of memory\n");
            free(p);
            return 1;
        }
        p->peek_len = read_pipe_peek_fd(p->pipe_fd, p->peek_buf, PIPE_PEEK_MAX);
        if (p->peek_len == 0) {
            fprintf(stderr, "luma-dotplay: stdin pipe is empty\n");
            free(p->peek_buf);
            free(p);
            return 1;
        }
        if (!probe_video_from_buffer(p->peek_buf, p->peek_len, &p->info)) {
            p->info.width = 16;
            p->info.height = 9;
            p->info.fps = p->args.fps > 0.0 ? p->args.fps : 30.0;
            p->info.aspect = 16.0 / 9.0;
        }
        p->info.has_audio = false;
    } else {
        ld_resolve_video_path(p->args.video_path, p->resolved_path, sizeof(p->resolved_path));
        if (ld_probe_video(p->resolved_path, &p->info, p->err, sizeof(p->err)) != 0) {
            fprintf(stderr, "luma-dotplay: %s\n", p->err);
            free(p);
            return 1;
        }
    }

    p->fps = p->args.fps > 0.0 ? p->args.fps : (p->info.fps < 30.0 ? p->info.fps : 30.0);
    p->period = 1.0 / p->fps;
    p->segment_start_pts = p->is_pipe ? 0.0 : p->args.start;
    p->loop_start_pts = p->is_pipe ? 0.0 : p->args.start;
    p->last_seek_input_at = -1e18;
    p->last_resize_at = -1e18;

    int term_in_fd = STDIN_FILENO;
    if (p->is_pipe) {
        if (isatty(STDOUT_FILENO)) {
            p->tty_fd = open("/dev/tty", O_RDONLY | O_CLOEXEC);
        }
        term_in_fd = (p->tty_fd >= 0) ? p->tty_fd : -1;
    }
    ld_term_init(&p->term, term_in_fd, STDOUT_FILENO);
    if (p->is_pipe && p->tty_fd < 0) {
        p->term.interactive = false;
        p->term.input_eof = true;
    }

    ld_input_parser_init(&p->parser, false);
    p->encoder = ld_encoder_create();
    if (!p->encoder) {
        fprintf(stderr, "luma-dotplay: failed to initialize encoder\n");
        if (p->tty_fd >= 0) close(p->tty_fd);
        free(p->peek_buf);
        free(p);
        return 1;
    }

    bool mouse_enabled = false;
    bool auto_restore = false;
    bool session_entered = false;

    if (p->term.interactive && ld_term_enter_raw(&p->term) != 0) {
        fprintf(stderr, "luma-dotplay: failed to enter raw terminal mode\n");
        ld_encoder_destroy(p->encoder);
        if (p->tty_fd >= 0) close(p->tty_fd);
        free(p->peek_buf);
        free(p);
        return 1;
    }


    {
        char prefix[128];
        size_t plen = 0;
        if (p->args.alt_screen) {
            static const char ALT[] = "\x1b[?1049h\x1b[48;2;0;0;0m\x1b[2J\x1b[H\x1b[?25l";
            memcpy(prefix + plen, ALT, sizeof(ALT) - 1);
            plen += sizeof(ALT) - 1;
        } else {
            static const char HC[] = "\x1b[?25l";
            memcpy(prefix + plen, HC, sizeof(HC) - 1);
            plen += sizeof(HC) - 1;
        }
        if (p->term.interactive) {
            static const char M[] = "\x1b[?1000h\x1b[?1006h";
            memcpy(prefix + plen, M, sizeof(M) - 1);
            plen += sizeof(M) - 1;
            mouse_enabled = true;
        }
        (void)ld_write_all(p->term.out_fd, prefix, plen);
        session_entered = true;
    }

    if (!p->args.ansi && p->term.interactive) {
        p->caps = ld_probe_caps_raw(&p->term, 0.15);
    }

    if (p->args.landscape && p->term.interactive && (p->caps.orient || !p->caps.ok)) {
        auto_restore = !p->args.keep_landscape;
        ld_landscape_size(&p->term, LD_DEFAULT_LANDSCAPE_TIMEOUT, &p->term_cols, &p->term_rows);
    } else {
        ld_term_winsize(&p->term, &p->term_cols, &p->term_rows, NULL, NULL);
    }

    bool is_braille = (p->args.mode == LD_MODE_BRAILLE);
    uint32_t layout_bit = mode_is_2x4_grid(p->args.mode) ? LD_LAYOUT_2X4 : LD_LAYOUT_1X2;
    p->native = is_braille
                    ? (p->caps.ok && p->caps.text_ink)
                    : (p->caps.ok && p->caps.frame_update && ((p->caps.layouts & layout_bit) != 0));
    p->use_zlib = p->native && p->caps.zlib && !p->args.no_zlib;
    p->no_cursor_move = p->native && p->caps.no_cursor_move;
    p->full_height = p->args.alt_screen && p->no_cursor_move;
    p->flow_control = p->term.interactive;
    p->ui_ack = p->native && p->caps.ui_ack;
    p->base_ack = p->ui_ack ? (uint32_t)(ld_monotonic_ns() & 0x3FFFFFFFULL) : 0u;

    if (is_braille) {
        p->bg_scale = 0;
        p->dot_radius_pct = 0;
        p->hdr_peak = 0;
        p->tone_hdr_peak = 0.0f;
        p->merge = false;
        p->effects = 0u;
        p->gamma = p->args.has_gamma
                       ? p->args.gamma
                       : (p->native ? ld_base_gamma(&p->caps, true) : LD_CIRCLE_GAMMA);
    } else {
        bool ambient_bg = p->native && p->caps.ambient_bg;
        p->bg_scale = ambient_bg ? ld_encode_bg_scale(p->args.bg_tint) : 0;
        p->dot_radius_pct = (ambient_bg && p->args.mode == LD_MODE_2X4)
                                ? ld_encode_dot_radius_pct(p->args.dot_radius) : 0;
        bool styled = p->native && p->args.mode == LD_MODE_2X4;
        p->hdr_peak = (styled && p->caps.hdr) ? ld_encode_hdr_peak(p->args.hdr) : 0;
        p->tone_hdr_peak = (p->hdr_peak > 0 && p->args.hdr > 0.0f) ? p->args.hdr : 0.0f;
        p->merge = p->args.mix && styled && p->caps.effects;
        p->effects = (styled && p->caps.effects)
                         ? ((p->args.mix ? LD_EFFECT_MIX : 0u) |
                            (p->args.no_fade ? LD_EFFECT_NO_FADE : 0u) |
                            ((!p->args.square_dots && p->caps.round_dots) ? LD_EFFECT_ROUND : 0u) |
                            ((p->args.halftone && p->caps.halftone) ? LD_EFFECT_HALFTONE : 0u))
                         : 0u;
        if (p->args.has_gamma) {
            p->gamma = p->args.gamma;
        } else if (styled) {
            p->gamma = ld_base_gamma_for_radius(&p->caps, p->args.dot_radius, !p->args.square_dots);
        } else {
            p->gamma = LD_CIRCLE_GAMMA;
        }
    }
    p->resolved_hdr_src = resolve_hdr_source(&p->info, p->args.hdr_source);

    bool enable_audio = !p->is_pipe && !p->args.no_audio && p->caps.audio && p->info.has_audio;
    audio_init(&p->audio, p->term.out_fd, p->resolved_path, p->args.volume, enable_audio);

    int init_cols = 1, init_rows = 1;
    if (!player_fit_grid(p, p->term_cols, p->term_rows, &init_cols, &init_rows)) {
        snprintf(p->err, sizeof(p->err), "grid dimensions exceed protocol limits");
        p->had_error = true;
    } else if (!g_interrupted &&
               player_open_stream(p, p->is_pipe ? 0.0 : p->args.start,
                                  init_cols, init_rows, p->args.duration)) {
        if (p->args.alt_screen && p->term.interactive) {
            memset(&sa_winch, 0, sizeof(sa_winch));
            sa_winch.sa_handler = on_winch_sig;
            sigaction(SIGWINCH, &sa_winch, NULL);
        }
        player_play_loop(p);
    }

    audio_close(&p->audio);
    player_close_stream(p);

    if (session_entered) {
        player_drain_input(p);
        if (auto_restore) {
            (void)ld_orient(p->term.out_fd, "auto");
        }
        char suffix[128];
        size_t slen = 0;
        if (mouse_enabled) {
            static const char MOFF[] = "\x1b[?1006l\x1b[?1000l";
            memcpy(suffix + slen, MOFF, sizeof(MOFF) - 1);
            slen += sizeof(MOFF) - 1;
        }
        if (p->args.alt_screen) {
            static const char AOFF[] = "\x1b[0m\x1b[?1049l";
            memcpy(suffix + slen, AOFF, sizeof(AOFF) - 1);
            slen += sizeof(AOFF) - 1;
        }
        static const char SC[] = "\x1b[39m\x1b[?25h";
        memcpy(suffix + slen, SC, sizeof(SC) - 1);
        slen += sizeof(SC) - 1;
        (void)ld_write_all(p->term.out_fd, suffix, slen);
        ld_term_restore_raw(&p->term);
    }

    int exit_code = 0;
    if (g_interrupted) {
        exit_code = 130;
    } else if (p->had_error) {
        fprintf(stderr, "luma-dotplay: %s\n", p->err);
        exit_code = 1;
    }

    if (p->tty_fd >= 0) close(p->tty_fd);
    free(p->peek_buf);
    free(p->pipe_in_buf);
    free(p->pipe_rgb_buf);
    free(p->rgb_buf);
    free(p->hud_rgb);
    free(p->sym_buf);
    free(p->last_rgb);
    free(p->pending_rgb);
    free(p->crop_buf);
    free(p->frozen_cells);
    ld_encoder_destroy(p->encoder);
    free(p);
    return exit_code;
}
