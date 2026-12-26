#include "lumadots.h"

#include <arm_neon.h>
#include <errno.h>
#include <math.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>


static const uint8_t BAYER8_RAW[8][8] = {
    { 0, 32,  8, 40,  2, 34, 10, 42},
    {48, 16, 56, 24, 50, 18, 58, 26},
    {12, 44,  4, 36, 14, 46,  6, 38},
    {60, 28, 52, 20, 62, 30, 54, 22},
    { 3, 35, 11, 43,  1, 33,  9, 41},
    {51, 19, 59, 27, 49, 17, 57, 25},
    {15, 47,  7, 39, 13, 45,  5, 37},
    {63, 31, 55, 23, 61, 29, 53, 21},
};

static float g_bayer_r[8][8] __attribute__((aligned(64)));
static float g_bayer_g[8][8] __attribute__((aligned(64)));
static float g_bayer_b[8][8] __attribute__((aligned(64)));
static uint8_t g_bin1024_to_64_ff00[1024];
static uint8_t g_bin1024_to_64_ffff[1024];
static bool g_tables_inited = false;

static void init_img_tables(void) {
    if (g_tables_inited) {
        return;
    }
    for (int y = 0; y < 8; y++) {
        for (int x = 0; x < 8; x++) {
            g_bayer_r[y][x] = ((float)BAYER8_RAW[y][x] + 0.5f) * (1.0f / 64.0f);
            g_bayer_g[y][x] = ((float)BAYER8_RAW[7 - y][x] + 0.5f) * (1.0f / 64.0f);
            g_bayer_b[y][x] = ((float)BAYER8_RAW[y][7 - x] + 0.5f) * (1.0f / 64.0f);
        }
    }
    for (int i = 0; i < 1024; i++) {

        int b64_0 = (i * 64 + 32) / 1020;
        if (b64_0 > 63) b64_0 = 63;
        g_bin1024_to_64_ff00[i] = (uint8_t)b64_0;

        int b64_1 = i >> 4;
        if (b64_1 > 63) b64_1 = 63;
        g_bin1024_to_64_ffff[i] = (uint8_t)b64_1;
    }
    g_tables_inited = true;
}


static inline float32x4_t vfast_log2q_f32(float32x4_t x) {

    const uint32x4_t xi = vaddq_u32(vreinterpretq_u32_f32(x), vdupq_n_u32(0x004AFB0Du));
    const int32x4_t exp_i = vsubq_s32(
        vreinterpretq_s32_u32(vshrq_n_u32(xi, 23)),
        vdupq_n_s32(127)
    );
    const float32x4_t exp_f = vcvtq_f32_s32(exp_i);
    const uint32x4_t mant_u = vaddq_u32(
        vandq_u32(xi, vdupq_n_u32(0x007FFFFFu)),
        vdupq_n_u32(0x3F3504F3u)
    );
    const float32x4_t f = vsubq_f32(vreinterpretq_f32_u32(mant_u), vdupq_n_f32(1.0f));
    const float32x4_t f2 = vmulq_f32(f, f);


    float32x4_t p01 = vfmaq_f32(vdupq_n_f32(1.44269605f), f, vdupq_n_f32(-0.72135814f));
    float32x4_t p23 = vfmaq_f32(vdupq_n_f32(0.48067614f), f, vdupq_n_f32(-0.35965643f));
    float32x4_t p45 = vfmaq_f32(vdupq_n_f32(0.29510991f), f, vdupq_n_f32(-0.26626509f));
    float32x4_t p = vfmaq_f32(p45, f2, vdupq_n_f32(0.17001604f));
    p = vfmaq_f32(p23, f2, p);
    p = vfmaq_f32(p01, f2, p);
    return vfmaq_f32(exp_f, f, p);
}

static inline float32x4_t vfast_exp2q_f32(float32x4_t x) {
    x = vmaxq_f32(x, vdupq_n_f32(-126.0f));
    x = vminq_f32(x, vdupq_n_f32(126.0f));
    const float32x4_t fi = vrndmq_f32(x);
    const float32x4_t f = vsubq_f32(x, fi);
    const float32x4_t f2 = vmulq_f32(f, f);

    float32x4_t e01 = vfmaq_f32(vdupq_n_f32(1.00000000f), f, vdupq_n_f32(0.69314718f));
    float32x4_t e23 = vfmaq_f32(vdupq_n_f32(0.24022651f), f, vdupq_n_f32(0.05550411f));
    float32x4_t e45 = vfmaq_f32(vdupq_n_f32(0.00961813f), f, vdupq_n_f32(0.00133336f));
    float32x4_t p = vfmaq_f32(e45, f2, vdupq_n_f32(0.00017071f));
    p = vfmaq_f32(e23, f2, p);
    p = vfmaq_f32(e01, f2, p);

    const int32x4_t scale_bits = vshlq_n_s32(
        vaddq_s32(vcvtq_s32_f32(fi), vdupq_n_s32(127)),
        23
    );
    return vmulq_f32(p, vreinterpretq_f32_s32(scale_bits));
}

static inline float32x4_t vfast_rcpq_f32(float32x4_t x) {
    float32x4_t r = vrecpeq_f32(x);
    r = vmulq_f32(r, vrecpsq_f32(x, r));
    r = vmulq_f32(r, vrecpsq_f32(x, r));
    return r;
}

static inline float32x4_t vfast_powq_f32(float32x4_t x, float32x4_t gamma) {
    const float32x4_t zero = vdupq_n_f32(0.0f);
    const uint32x4_t pos = vcgtq_f32(x, zero);
    const float32x4_t safe_x = vmaxq_f32(x, vdupq_n_f32(1e-30f));
    const float32x4_t res = vfast_exp2q_f32(vmulq_f32(gamma, vfast_log2q_f32(safe_x)));
    return vbslq_f32(pos, res, zero);
}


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
) {
    if (video_w <= 0.0 || video_h <= 0.0 || !out_cols || !out_rows) {
        return -1;
    }
    int cols = 1;
    int rows = 1;
    if (req_cols > 0) {
        cols = req_cols;
        rows = (int)(cols * video_h / (2.0 * video_w) + 0.5);
        if (rows < 1) rows = 1;
    } else {
        cols = term_cols > 1 ? term_cols : 1;
        int avail_rows = full_height ? (term_rows > 1 ? term_rows : 1)
                                     : (term_rows - 1 > 1 ? term_rows - 1 : 1);
        rows = (int)(cols * video_h / (2.0 * video_w) + 0.5);
        if (rows < 1) rows = 1;
        if (rows > avail_rows) {
            int fit_c = (int)(2.0 * avail_rows * video_w / video_h);
            if (fit_c < 1) fit_c = 1;
            if (fit_c < cols) cols = fit_c;
            rows = (int)(cols * video_h / (2.0 * video_w) + 0.5);
            if (rows < 1) rows = 1;
            if (rows > avail_rows) rows = avail_rows;
        }
    }
    if (cols > LD_MAX_DIMENSION || rows > LD_MAX_DIMENSION) {
        double sx = (double)LD_MAX_DIMENSION / (double)cols;
        double sy = (double)LD_MAX_DIMENSION / (double)rows;
        double scale = sx < sy ? sx : sy;
        cols = (int)(cols * scale);
        rows = (int)(rows * scale);
        if (cols < 1) cols = 1;
        if (cols > LD_MAX_DIMENSION) cols = LD_MAX_DIMENSION;
        if (rows < 1) rows = 1;
        if (rows > LD_MAX_DIMENSION) rows = LD_MAX_DIMENSION;
    }
    uint64_t bpc = (mode == LD_MODE_2X4 || mode == LD_MODE_BRAILLE) ? 24u : 8u;
    if (bpc * (uint64_t)cols * (uint64_t)rows > LD_MAX_RAW_BYTES) {
        double scale = sqrt((double)LD_MAX_RAW_BYTES / (double)(bpc * (uint64_t)cols * (uint64_t)rows));
        cols = (int)(cols * scale);
        rows = (int)(rows * scale);
        if (cols < 1) cols = 1;
        if (rows < 1) rows = 1;
        while (bpc * (uint64_t)cols * (uint64_t)rows > LD_MAX_RAW_BYTES) {
            if (cols >= rows && cols > 1) {
                cols--;
            } else if (rows > 1) {
                rows--;
            } else {
                break;
            }
        }
    }
    *out_cols = cols;
    *out_rows = rows;
    return 0;
}

bool ld_validate_grid(int cols, int rows, ld_mode_t mode) {
    if (cols < 1 || cols > LD_MAX_DIMENSION || rows < 1 || rows > LD_MAX_DIMENSION) {
        return false;
    }
    uint64_t bpc = (mode == LD_MODE_2X4 || mode == LD_MODE_BRAILLE) ? 24u : 8u;
    return bpc * (uint64_t)cols * (uint64_t)rows <= LD_MAX_RAW_BYTES;
}

int ld_encode_bg_scale(float bg_tint) {
    if (bg_tint < 0.0f) bg_tint = 0.0f;
    if (bg_tint > 0.25f) bg_tint = 0.25f;
    return (int)lrintf(bg_tint * 256.0f);
}

int ld_encode_dot_radius_pct(float dot_radius) {
    if (dot_radius < 0.20f) dot_radius = 0.20f;
    if (dot_radius > 0.50f) dot_radius = 0.50f;
    return (int)lrintf(dot_radius * 100.0f);
}

int ld_encode_hdr_peak(float peak) {
    if (!isfinite(peak) || peak <= 0.0f) {
        return 0;
    }
    if (peak < 1.2f) peak = 1.2f;
    if (peak > 8.0f) peak = 8.0f;
    return (int)lrintf(peak * 10.0f);
}

static float effect_gamma(const ld_caps_t *caps, bool round_dots) {
    return (round_dots && caps->round_dots) ? LD_ROUND_GAMMA : LD_SQUIRCLE_GAMMA;
}

float ld_base_gamma(const ld_caps_t *caps, bool round_dots) {
    return (caps && caps->effects) ? effect_gamma(caps, round_dots) : LD_CIRCLE_GAMMA;
}

float ld_base_gamma_for_radius(const ld_caps_t *caps, float dot_radius, bool round_dots) {
    if (!caps || !caps->effects) {
        return LD_CIRCLE_GAMMA;
    }
    if (dot_radius <= 0.0f || fabsf(dot_radius - LD_DEFAULT_DOT_RADIUS) <= 1e-4f) {
        return effect_gamma(caps, round_dots);
    }
    if (dot_radius < 0.20f) dot_radius = 0.20f;
    if (dot_radius > 0.50f) dot_radius = 0.50f;

    float ratio = dot_radius / LD_DEFAULT_DOT_RADIUS;
    float g = effect_gamma(caps, round_dots) * powf(ratio * ratio, 0.22f);
    if (g < 0.60f) g = 0.60f;
    if (g > 0.90f) g = 0.90f;
    return g;
}

static bool is_high_bitdepth_or_fullrange_pix_fmt(const char *fmt) {
    if (!fmt || !*fmt) return false;
    if (strncmp(fmt, "yuvj", 4) == 0) return true;
    static const char *const markers[] = {
        "10le", "10be", "12le", "12be", "14le", "14be", "16le", "16be",
        "rgb48", "bgr48", "rgba64", "bgra64", "p010", "p012", "p016", "p210", "p216", "p410", "p416"
    };
    for (size_t i = 0; i < sizeof(markers) / sizeof(markers[0]); i++) {
        if (strstr(fmt, markers[i]) != NULL) {
            return true;
        }
    }
    return false;
}

float ld_rgb48_white_level(int width, int height, const ld_video_info_t *info) {
    if (!info || info->width <= 0 || info->height <= 0 || width <= 0 || height <= 0) {
        return LD_SWSCALE_WHITE;
    }
    double rw = (double)info->width / (double)width;
    double rh = (double)info->height / (double)height;
    double ratio = rw < rh ? rw : rh;
    int cap = ((int64_t)width * (int64_t)height <= 60000) ? 3 : 2;
    int factor = (int)ratio;
    if (factor < 1) factor = 1;
    if (factor > cap) factor = cap;

    if (factor == 1 && is_high_bitdepth_or_fullrange_pix_fmt(info->pix_fmt)) {
        return 65535.0f;
    }
    return LD_SWSCALE_WHITE;
}

static bool parse_hdr_number(const char *s, float *out, char *errbuf, size_t errsize) {
    if (!s || !*s) {
        if (errbuf && errsize) snprintf(errbuf, errsize, "--hdr requires a number between 1.2 and 8");
        return false;
    }
    errno = 0;
    char *end = NULL;
    double val = strtod(s, &end);
    if (errno != 0 || end == s || *end != '\0' || !isfinite(val)) {
        if (errbuf && errsize) snprintf(errbuf, errsize, "invalid --hdr value: '%s' (must be a number)", s);
        return false;
    }
    if (val < 1.2 || val > 8.0) {
        if (errbuf && errsize) snprintf(errbuf, errsize, "invalid --hdr value: '%s' (must be between 1.2 and 8)", s);
        return false;
    }
    *out = (float)val;
    return true;
}

int ld_parse_hdr_arg(
    int argc,
    char **argv,
    int *idx,
    float *out_hdr,
    char *errbuf,
    size_t errsize
) {
    if (!argv || !idx || !out_hdr || *idx < 0 || *idx >= argc) {
        return -1;
    }
    const char *arg = argv[*idx];
    if (strncmp(arg, "--hdr=", 6) == 0) {
        return parse_hdr_number(arg + 6, out_hdr, errbuf, errsize) ? 0 : -1;
    }
    if (strcmp(arg, "--hdr") != 0) {
        return -1;
    }
    if (*idx + 1 < argc) {
        const char *next = argv[*idx + 1];

        if (next[0] != '-' && access(next, F_OK) != 0) {
            if (!parse_hdr_number(next, out_hdr, errbuf, errsize)) {
                return -1;
            }
            (*idx)++;
            return 0;
        }
    }
    *out_hdr = LD_DEFAULT_HDR_PEAK;
    return 0;
}


static bool is_rgb_pix_fmt(const char *fmt) {
    static const char *const prefixes[] = {
        "rgb", "bgr", "0rgb", "0bgr", "gbr", "argb", "abgr", "pal"
    };
    if (!fmt || !*fmt) return false;
    for (size_t i = 0; i < sizeof(prefixes) / sizeof(prefixes[0]); i++) {
        size_t len = strlen(prefixes[i]);
        if (strncmp(fmt, prefixes[i], len) == 0) {
            return true;
        }
    }
    return false;
}

static bool is_untagged_hd(const ld_video_info_t *info) {
    if (!info) return false;
    const char *cs = info->color_space;
    bool untagged = (cs[0] == '\0' || strcmp(cs, "unknown") == 0 ||
                     strcmp(cs, "unspecified") == 0 || strcmp(cs, "reserved") == 0);
    if (!untagged) return false;
    if (is_rgb_pix_fmt(info->pix_fmt)) return false;
    if (strncmp(info->pix_fmt, "gray", 4) == 0 || strncmp(info->pix_fmt, "yuvj", 4) == 0) {
        return false;
    }
    return info->width >= 1280 || info->height >= 720;
}

int ld_build_video_filter(
    int width,
    int height,
    double fps,
    const ld_video_info_t *info,
    bool cover,
    char *out,
    size_t out_size
) {
    static const char TO_LINEAR[] =
        "if(lte(val/65535\\,0.04045)\\,val/12.92\\,"
        "65535*pow((val/65535+0.055)/1.055\\,2.4))";
    static const char FROM_LINEAR[] =
        "if(lte(val/65535\\,0.0031308)\\,val*12.92\\,"
        "65535*(1.055*pow(val/65535\\,1/2.4)-0.055))";
    static const char FULL_CHROMA[] =
        "+full_chroma_int+full_chroma_inp+accurate_rnd";

    int factor = 1;
    bool shrinking = false;
    const char *matrix = "";
    if (info && info->width > 0 && info->height > 0) {
        double rw = (double)info->width / (double)width;
        double rh = (double)info->height / (double)height;
        double ratio = rw < rh ? rw : rh;
        shrinking = ratio >= 1.0;
        int cap = ((int64_t)width * (int64_t)height <= 60000) ? 3 : 2;
        factor = (int)ratio;
        if (factor < 1) factor = 1;
        if (factor > cap) factor = cap;
        if (is_untagged_hd(info)) {
            matrix = ":in_color_matrix=bt709";
        }
    }
    int inner_w = width * factor;
    int inner_h = height * factor;
    const char *kernel = shrinking ? "area" : "bicubic";
    const char *rgb_pre = (info && is_rgb_pix_fmt(info->pix_fmt)) ? ",format=gbrp16le" : "";
    const char *ar_flag = cover ? ":force_original_aspect_ratio=increase" : "";

    char crop_part[64];
    crop_part[0] = '\0';
    if (cover) {
        snprintf(crop_part, sizeof(crop_part), ",crop=%d:%d", inner_w, inner_h);
    }

    int written;
    if (factor > 1) {
        written = snprintf(
            out,
            out_size,
            "fps=%.12g%s,scale=%d:%d%s%s:flags=%s%s%s,"
            "format=gbrp16le,lutrgb=r='%s':g='%s':b='%s',"
            "scale=%d:%d:flags=area,"
            "format=gbrp16le,lutrgb=r='%s':g='%s':b='%s'",
            fps, rgb_pre, inner_w, inner_h, ar_flag, matrix, kernel, FULL_CHROMA, crop_part,
            TO_LINEAR, TO_LINEAR, TO_LINEAR,
            width, height,
            FROM_LINEAR, FROM_LINEAR, FROM_LINEAR
        );
    } else {
        written = snprintf(
            out,
            out_size,
            "fps=%.12g%s,scale=%d:%d%s%s:flags=%s%s%s",
            fps, rgb_pre, inner_w, inner_h, ar_flag, matrix, kernel, FULL_CHROMA, crop_part
        );
    }
    if (written < 0 || (size_t)written >= out_size) {
        return -1;
    }
    return 0;
}


void ld_u8_to_f32_neon(const uint8_t *src, float *dst, size_t count) {
    size_t i = 0;
    for (; i + 16 <= count; i += 16) {
        uint8x16_t v = vld1q_u8(src + i);
        uint16x8_t lo16 = vmovl_u8(vget_low_u8(v));
        uint16x8_t hi16 = vmovl_u8(vget_high_u8(v));
        vst1q_f32(dst + i + 0,  vcvtq_f32_u32(vmovl_u16(vget_low_u16(lo16))));
        vst1q_f32(dst + i + 4,  vcvtq_f32_u32(vmovl_u16(vget_high_u16(lo16))));
        vst1q_f32(dst + i + 8,  vcvtq_f32_u32(vmovl_u16(vget_low_u16(hi16))));
        vst1q_f32(dst + i + 12, vcvtq_f32_u32(vmovl_u16(vget_high_u16(hi16))));
    }
    for (; i < count; i++) {
        dst[i] = (float)src[i];
    }
}

bool ld_build_gamma_lut(float gamma, int32_t lut[256]) {
    if (!lut || fabsf(gamma - 1.0f) <= 1e-4f) {
        return false;
    }
    lut[0] = 0;
    for (int m = 1; m < 256; m++) {
        double m_out = 255.0 * pow((double)m / 255.0, (double)gamma);
        lut[m] = (int32_t)llround((m_out / (double)m) * 4096.0);
    }
    return true;
}

void ld_apply_gamma_u8_neon(
    const uint8_t *src,
    uint8_t *dst,
    size_t num_pixels,
    const int32_t lut[256]
) {
    if (!lut) {
        if (src != dst) {
            memcpy(dst, src, num_pixels * 3);
        }
        return;
    }
    size_t i = 0;
    const int32x4_t v2048 = vdupq_n_s32(2048);
    const int32x4_t v255 = vdupq_n_s32(255);
    const int32x4_t vzero = vdupq_n_s32(0);
    for (; i + 8 <= num_pixels; i += 8) {
        uint8x8x3_t rgb = vld3_u8(src + i * 3);
        uint8x8_t mc = vmax_u8(vmax_u8(rgb.val[0], rgb.val[1]), rgb.val[2]);
        uint8_t m_arr[8];
        vst1_u8(m_arr, mc);
        int32_t mult_arr[8] = {
            lut[m_arr[0]], lut[m_arr[1]], lut[m_arr[2]], lut[m_arr[3]],
            lut[m_arr[4]], lut[m_arr[5]], lut[m_arr[6]], lut[m_arr[7]],
        };
        int32x4_t mult_lo = vld1q_s32(mult_arr + 0);
        int32x4_t mult_hi = vld1q_s32(mult_arr + 4);

        uint8x8x3_t out;
        for (int c = 0; c < 3; c++) {
            uint16x8_t u16 = vmovl_u8(rgb.val[c]);
            int32x4_t lo = vreinterpretq_s32_u32(vmovl_u16(vget_low_u16(u16)));
            int32x4_t hi = vreinterpretq_s32_u32(vmovl_u16(vget_high_u16(u16)));
            lo = vshrq_n_s32(vaddq_s32(vmulq_s32(lo, mult_lo), v2048), 12);
            hi = vshrq_n_s32(vaddq_s32(vmulq_s32(hi, mult_hi), v2048), 12);
            lo = vminq_s32(vmaxq_s32(lo, vzero), v255);
            hi = vminq_s32(vmaxq_s32(hi, vzero), v255);
            uint16x8_t p16 = vcombine_u16(
                vmovn_u32(vreinterpretq_u32_s32(lo)),
                vmovn_u32(vreinterpretq_u32_s32(hi))
            );
            out.val[c] = vmovn_u16(p16);
        }
        vst3_u8(dst + i * 3, out);
    }
    for (; i < num_pixels; i++) {
        uint8_t r = src[i * 3 + 0];
        uint8_t g = src[i * 3 + 1];
        uint8_t b = src[i * 3 + 2];
        uint8_t mc = r > g ? r : g;
        if (b > mc) mc = b;
        int32_t m = lut[mc];
        int32_t rr = (r * m + 2048) >> 12;
        int32_t gg = (g * m + 2048) >> 12;
        int32_t bb = (b * m + 2048) >> 12;
        dst[i * 3 + 0] = (uint8_t)(rr > 255 ? 255 : (rr < 0 ? 0 : rr));
        dst[i * 3 + 1] = (uint8_t)(gg > 255 ? 255 : (gg < 0 ? 0 : gg));
        dst[i * 3 + 2] = (uint8_t)(bb > 255 ? 255 : (bb < 0 ? 0 : bb));
    }
}

void ld_pack_symbols_neon(
    const uint8_t *rgb,
    uint8_t *dst_sym_rgb,
    size_t num_pixels,
    ld_mode_t mode
) {
    const float32x4_t wr = vdupq_n_f32(0.299f);
    const float32x4_t wg = vdupq_n_f32(0.587f);
    const float32x4_t wb = vdupq_n_f32(0.114f);
    size_t i = 0;

    if (mode == LD_MODE_HEART) {
        const float32x4_t t0 = vdupq_n_f32(10.0f);
        const float32x4_t t1 = vdupq_n_f32(17.0f);
        const float32x4_t t2 = vdupq_n_f32(42.0f);
        const float32x4_t t3 = vdupq_n_f32(75.0f);
        const float32x4_t t4 = vdupq_n_f32(217.0f);
        for (; i + 16 <= num_pixels; i += 16) {
            uint8x16x3_t in = vld3q_u8(rgb + i * 3);
            uint16x8_t r0 = vmovl_u8(vget_low_u8(in.val[0]));
            uint16x8_t r1 = vmovl_u8(vget_high_u8(in.val[0]));
            uint16x8_t g0 = vmovl_u8(vget_low_u8(in.val[1]));
            uint16x8_t g1 = vmovl_u8(vget_high_u8(in.val[1]));
            uint16x8_t b0 = vmovl_u8(vget_low_u8(in.val[2]));
            uint16x8_t b1 = vmovl_u8(vget_high_u8(in.val[2]));

            uint32x4_t s[4];
            uint16x4_t rs[4] = { vget_low_u16(r0), vget_high_u16(r0), vget_low_u16(r1), vget_high_u16(r1) };
            uint16x4_t gs[4] = { vget_low_u16(g0), vget_high_u16(g0), vget_low_u16(g1), vget_high_u16(g1) };
            uint16x4_t bs[4] = { vget_low_u16(b0), vget_high_u16(b0), vget_low_u16(b1), vget_high_u16(b1) };
            for (int k = 0; k < 4; k++) {
                float32x4_t rf = vcvtq_f32_u32(vmovl_u16(rs[k]));
                float32x4_t gf = vcvtq_f32_u32(vmovl_u16(gs[k]));
                float32x4_t bf = vcvtq_f32_u32(vmovl_u16(bs[k]));
                float32x4_t lum = vfmaq_f32(vfmaq_f32(vmulq_f32(rf, wr), gf, wg), bf, wb);

                uint32x4_t sym = vdupq_n_u32(0);
                sym = vsubq_u32(sym, vcgeq_f32(lum, t0));
                sym = vsubq_u32(sym, vcgeq_f32(lum, t1));
                sym = vsubq_u32(sym, vcgeq_f32(lum, t2));
                sym = vsubq_u32(sym, vcgeq_f32(lum, t3));
                sym = vsubq_u32(sym, vcgeq_f32(lum, t4));
                s[k] = sym;
            }
            uint16x8_t sym0 = vcombine_u16(vmovn_u32(s[0]), vmovn_u32(s[1]));
            uint16x8_t sym1 = vcombine_u16(vmovn_u32(s[2]), vmovn_u32(s[3]));
            uint8x16x4_t out = {{
                vcombine_u8(vmovn_u16(sym0), vmovn_u16(sym1)),
                in.val[0],
                in.val[1],
                in.val[2],
            }};
            vst4q_u8(dst_sym_rgb + i * 4, out);
        }
        for (; i < num_pixels; i++) {
            float lum = rgb[i * 3] * 0.299f + rgb[i * 3 + 1] * 0.587f + rgb[i * 3 + 2] * 0.114f;
            uint8_t sym = 5;
            if (lum < 10.0f) sym = 0;
            else if (lum < 17.0f) sym = 1;
            else if (lum < 42.0f) sym = 2;
            else if (lum < 75.0f) sym = 3;
            else if (lum < 217.0f) sym = 4;
            dst_sym_rgb[i * 4 + 0] = sym;
            dst_sym_rgb[i * 4 + 1] = rgb[i * 3 + 0];
            dst_sym_rgb[i * 4 + 2] = rgb[i * 3 + 1];
            dst_sym_rgb[i * 4 + 3] = rgb[i * 3 + 2];
        }
    } else {

        const float32x4_t t0 = vdupq_n_f32(10.0f);
        const float32x4_t t1 = vdupq_n_f32(48.0f);
        const float32x4_t t2 = vdupq_n_f32(128.0f);
        const float32x4_t t3 = vdupq_n_f32(224.0f);
        for (; i + 16 <= num_pixels; i += 16) {
            uint8x16x3_t in = vld3q_u8(rgb + i * 3);
            uint16x8_t r0 = vmovl_u8(vget_low_u8(in.val[0]));
            uint16x8_t r1 = vmovl_u8(vget_high_u8(in.val[0]));
            uint16x8_t g0 = vmovl_u8(vget_low_u8(in.val[1]));
            uint16x8_t g1 = vmovl_u8(vget_high_u8(in.val[1]));
            uint16x8_t b0 = vmovl_u8(vget_low_u8(in.val[2]));
            uint16x8_t b1 = vmovl_u8(vget_high_u8(in.val[2]));

            uint32x4_t s[4];
            uint16x4_t rs[4] = { vget_low_u16(r0), vget_high_u16(r0), vget_low_u16(r1), vget_high_u16(r1) };
            uint16x4_t gs[4] = { vget_low_u16(g0), vget_high_u16(g0), vget_low_u16(g1), vget_high_u16(g1) };
            uint16x4_t bs[4] = { vget_low_u16(b0), vget_high_u16(b0), vget_low_u16(b1), vget_high_u16(b1) };
            for (int k = 0; k < 4; k++) {
                float32x4_t rf = vcvtq_f32_u32(vmovl_u16(rs[k]));
                float32x4_t gf = vcvtq_f32_u32(vmovl_u16(gs[k]));
                float32x4_t bf = vcvtq_f32_u32(vmovl_u16(bs[k]));
                float32x4_t lum = vfmaq_f32(vfmaq_f32(vmulq_f32(rf, wr), gf, wg), bf, wb);
                uint32x4_t sym = vdupq_n_u32(0);
                sym = vsubq_u32(sym, vcgeq_f32(lum, t0));
                sym = vsubq_u32(sym, vcgeq_f32(lum, t1));
                sym = vsubq_u32(sym, vshlq_n_u32(vcgeq_f32(lum, t2), 2));
                sym = vsubq_u32(sym, vcgeq_f32(lum, t3));
                s[k] = sym;
            }
            uint16x8_t sym0 = vcombine_u16(vmovn_u32(s[0]), vmovn_u32(s[1]));
            uint16x8_t sym1 = vcombine_u16(vmovn_u32(s[2]), vmovn_u32(s[3]));
            uint8x16x4_t out = {{
                vcombine_u8(vmovn_u16(sym0), vmovn_u16(sym1)),
                in.val[0],
                in.val[1],
                in.val[2],
            }};
            vst4q_u8(dst_sym_rgb + i * 4, out);
        }
        for (; i < num_pixels; i++) {
            float lum = rgb[i * 3] * 0.299f + rgb[i * 3 + 1] * 0.587f + rgb[i * 3 + 2] * 0.114f;
            uint8_t sym = 7;
            if (lum < 10.0f) sym = 0;
            else if (lum < 48.0f) sym = 1;
            else if (lum < 128.0f) sym = 2;
            else if (lum < 224.0f) sym = 6;
            dst_sym_rgb[i * 4 + 0] = sym;
            dst_sym_rgb[i * 4 + 1] = rgb[i * 3 + 0];
            dst_sym_rgb[i * 4 + 2] = rgb[i * 3 + 1];
            dst_sym_rgb[i * 4 + 3] = rgb[i * 3 + 2];
        }
    }
}

void ld_dither_f32_to_u8_neon(
    const float *rgb_f32,
    uint8_t *dst_u8,
    int width,
    int height,
    float gamma
) {
    init_img_tables();
    const bool apply_gamma = fabsf(gamma - 1.0f) > 1e-4f;
    const float32x4_t vzero = vdupq_n_f32(0.0f);
    const float32x4_t v255 = vdupq_n_f32(255.0f);
    const float32x4_t inv255 = vdupq_n_f32(1.0f / 255.0f);
    const float32x4_t veps = vdupq_n_f32(1e-3f);
    const float32x4_t vg_m1 = vdupq_n_f32(gamma - 1.0f);

    for (int y = 0; y < height; y++) {
        const int by = y & 7;
        const float32x4_t br0 = vld1q_f32(&g_bayer_r[by][0]);
        const float32x4_t br1 = vld1q_f32(&g_bayer_r[by][4]);
        const float32x4_t bg0 = vld1q_f32(&g_bayer_g[by][0]);
        const float32x4_t bg1 = vld1q_f32(&g_bayer_g[by][4]);
        const float32x4_t bb0 = vld1q_f32(&g_bayer_b[by][0]);
        const float32x4_t bb1 = vld1q_f32(&g_bayer_b[by][4]);

        const float *row_in = rgb_f32 + (size_t)y * (size_t)width * 3u;
        uint8_t *row_out = dst_u8 + (size_t)y * (size_t)width * 3u;

        int x = 0;
        for (; x + 8 <= width; x += 8) {
            float32x4x3_t p0 = vld3q_f32(row_in + (size_t)x * 3u);
            float32x4x3_t p1 = vld3q_f32(row_in + (size_t)(x + 4) * 3u);

            float32x4_t r0 = vminq_f32(vmaxq_f32(p0.val[0], vzero), v255);
            float32x4_t g0 = vminq_f32(vmaxq_f32(p0.val[1], vzero), v255);
            float32x4_t b0 = vminq_f32(vmaxq_f32(p0.val[2], vzero), v255);

            float32x4_t r1 = vminq_f32(vmaxq_f32(p1.val[0], vzero), v255);
            float32x4_t g1 = vminq_f32(vmaxq_f32(p1.val[1], vzero), v255);
            float32x4_t b1 = vminq_f32(vmaxq_f32(p1.val[2], vzero), v255);

            if (apply_gamma) {
                float32x4_t pk0 = vmaxq_f32(vmaxq_f32(r0, g0), vmaxq_f32(b0, veps));
                float32x4_t s0 = vfast_powq_f32(vmulq_f32(pk0, inv255), vg_m1);
                r0 = vmulq_f32(r0, s0);
                g0 = vmulq_f32(g0, s0);
                b0 = vmulq_f32(b0, s0);

                float32x4_t pk1 = vmaxq_f32(vmaxq_f32(r1, g1), vmaxq_f32(b1, veps));
                float32x4_t s1 = vfast_powq_f32(vmulq_f32(pk1, inv255), vg_m1);
                r1 = vmulq_f32(r1, s1);
                g1 = vmulq_f32(g1, s1);
                b1 = vmulq_f32(b1, s1);
            }

            r0 = vminq_f32(vmaxq_f32(vaddq_f32(r0, br0), vzero), v255);
            g0 = vminq_f32(vmaxq_f32(vaddq_f32(g0, bg0), vzero), v255);
            b0 = vminq_f32(vmaxq_f32(vaddq_f32(b0, bb0), vzero), v255);
            r1 = vminq_f32(vmaxq_f32(vaddq_f32(r1, br1), vzero), v255);
            g1 = vminq_f32(vmaxq_f32(vaddq_f32(g1, bg1), vzero), v255);
            b1 = vminq_f32(vmaxq_f32(vaddq_f32(b1, bb1), vzero), v255);

            uint16x8_t ru = vcombine_u16(vmovn_u32(vcvtq_u32_f32(r0)), vmovn_u32(vcvtq_u32_f32(r1)));
            uint16x8_t gu = vcombine_u16(vmovn_u32(vcvtq_u32_f32(g0)), vmovn_u32(vcvtq_u32_f32(g1)));
            uint16x8_t bu = vcombine_u16(vmovn_u32(vcvtq_u32_f32(b0)), vmovn_u32(vcvtq_u32_f32(b1)));
            uint8x8x3_t out = {{ vmovn_u16(ru), vmovn_u16(gu), vmovn_u16(bu) }};
            vst3_u8(row_out + (size_t)x * 3u, out);
        }
        for (; x < width; x++) {
            float r = row_in[x * 3 + 0];
            float g = row_in[x * 3 + 1];
            float b = row_in[x * 3 + 2];
            r = r < 0.0f ? 0.0f : (r > 255.0f ? 255.0f : r);
            g = g < 0.0f ? 0.0f : (g > 255.0f ? 255.0f : g);
            b = b < 0.0f ? 0.0f : (b > 255.0f ? 255.0f : b);
            if (apply_gamma) {
                float pk = r > g ? r : g;
                if (b > pk) pk = b;
                if (pk < 1e-3f) pk = 1e-3f;
                float sc = powf(pk * (1.0f / 255.0f), gamma - 1.0f);
                r *= sc;
                g *= sc;
                b *= sc;
            }
            int bx = x & 7;
            float rr = floorf(r + g_bayer_r[by][bx]);
            float gg = floorf(g + g_bayer_g[by][bx]);
            float bb = floorf(b + g_bayer_b[by][bx]);
            row_out[x * 3 + 0] = (uint8_t)(rr < 0.0f ? 0.0f : (rr > 255.0f ? 255.0f : rr));
            row_out[x * 3 + 1] = (uint8_t)(gg < 0.0f ? 0.0f : (gg > 255.0f ? 255.0f : gg));
            row_out[x * 3 + 2] = (uint8_t)(bb < 0.0f ? 0.0f : (bb > 255.0f ? 255.0f : bb));
        }
    }
}


#define TM_SETTLE_SECONDS     0.7
#define TM_CUT_EMD            0.12f
#define TM_HARD_CUT_EMD       0.28f
#define TM_FLASH_REVERT_EMD   0.08f
#define TM_PENDING_MATCH_EMD  0.10f
#define FM_ENTER              7.0f
#define FM_LEAVE              11.0f

struct ld_tone_mapper {
    int width;
    int height;
    float base_gamma;
    float white_level;
    uint16_t white_u16;
    float follow;
    bool adaptive;
    bool merge;

    bool has_curve;
    float black;
    float gain;
    float gamma;

    bool has_cdf;
    float cdf64[64];


    bool has_pending_cut;
    float pending_cdf64[64];
    bool has_pre_hard_cut;
    float pre_hard_cdf64[64];
    float pre_hard_black;
    float pre_hard_gain;
    float pre_hard_gamma;


    uint32_t hist0[1024];
    uint32_t hist1[1024];


    float *pre_strip_rgb;
    uint8_t *merged2;
    uint8_t *merged4;
    float *strip_hi;
    float *strip_lo;
    float *strip_mean;
};

static void *aligned_alloc64(size_t bytes) {
    void *ptr = NULL;
    if (bytes == 0) bytes = 64;
    if (posix_memalign(&ptr, 64, bytes) != 0) {
        return NULL;
    }
    return ptr;
}

ld_tone_mapper_t *ld_tone_mapper_create(
    int width,
    int height,
    float gamma,
    double fps,
    bool adaptive,
    bool merge
) {
    init_img_tables();
    if (width <= 0 || height <= 0) {
        return NULL;
    }
    ld_tone_mapper_t *tm = (ld_tone_mapper_t *)calloc(1, sizeof(*tm));
    if (!tm) {
        return NULL;
    }
    tm->width = width;
    tm->height = height;
    tm->base_gamma = gamma;
    tm->white_level = LD_SWSCALE_WHITE;
    tm->white_u16 = 0xFF00u;
    double safe_fps = fps > 0.0 ? fps : 30.0;
    tm->follow = (float)(1.0 - exp(-1.0 / (safe_fps * TM_SETTLE_SECONDS)));
    tm->adaptive = adaptive;
    tm->merge = merge;

    if (merge) {
        size_t pre_floats = 2u * (size_t)width * 3u;
        int w2 = width / 2;
        int h2 = height / 2;
        int w4 = width / 4;
        int h4 = height / 4;
        tm->pre_strip_rgb = (float *)aligned_alloc64(pre_floats * sizeof(float));
        tm->merged2 = (uint8_t *)calloc((size_t)(w2 * h2 > 0 ? w2 * h2 : 1), 1);
        tm->merged4 = (uint8_t *)calloc((size_t)(w4 * h4 > 0 ? w4 * h4 : 1), 1);
        size_t strip_floats = (size_t)(w2 > 0 ? w2 : 1) * 2u * 3u;
        tm->strip_hi = (float *)aligned_alloc64(strip_floats * sizeof(float));
        tm->strip_lo = (float *)aligned_alloc64(strip_floats * sizeof(float));
        tm->strip_mean = (float *)aligned_alloc64(strip_floats * sizeof(float));
        if (!tm->pre_strip_rgb || !tm->merged2 || !tm->merged4 ||
            !tm->strip_hi || !tm->strip_lo || !tm->strip_mean) {
            ld_tone_mapper_destroy(tm);
            return NULL;
        }
    }
    return tm;
}

void ld_tone_mapper_destroy(ld_tone_mapper_t *tm) {
    if (!tm) return;
    free(tm->pre_strip_rgb);
    free(tm->merged2);
    free(tm->merged4);
    free(tm->strip_hi);
    free(tm->strip_lo);
    free(tm->strip_mean);
    free(tm);
}

void ld_tone_mapper_reset(ld_tone_mapper_t *tm) {
    if (!tm) return;
    tm->has_curve = false;
    tm->has_cdf = false;
    tm->has_pending_cut = false;
    tm->has_pre_hard_cut = false;
    if (tm->merge) {
        int w2 = tm->width / 2, h2 = tm->height / 2;
        int w4 = tm->width / 4, h4 = tm->height / 4;
        if (w2 > 0 && h2 > 0) memset(tm->merged2, 0, (size_t)w2 * (size_t)h2);
        if (w4 > 0 && h4 > 0) memset(tm->merged4, 0, (size_t)w4 * (size_t)h4);
    }
}

void ld_tone_mapper_set_white(ld_tone_mapper_t *tm, float white_level) {
    if (!tm) return;
    if (white_level >= 65400.0f) {
        tm->white_level = 65535.0f;
        tm->white_u16 = 0xFFFFu;
    } else {
        tm->white_level = LD_SWSCALE_WHITE;
        tm->white_u16 = 0xFF00u;
    }
}

static inline float cdf_emd_neon(const float a[64], const float b[64]) {
    float32x4_t acc = vdupq_n_f32(0.0f);
    for (int k = 0; k < 64; k += 4) {
        acc = vaddq_f32(acc, vabdq_f32(vld1q_f32(a + k), vld1q_f32(b + k)));
    }
    return vaddvq_f32(acc) * (1.0f / 64.0f);
}

static void tone_mapper_measure(ld_tone_mapper_t *tm, const uint16_t *rgb48le) {
    const size_t n = (size_t)tm->width * (size_t)tm->height;
    const uint16_t max_u16 = tm->white_u16;
    const int max_bin = (int)(max_u16 >> 6);
    const uint8_t *bin_map = (max_u16 == 0xFFFFu) ? g_bin1024_to_64_ffff : g_bin1024_to_64_ff00;

    memset(tm->hist0, 0, (size_t)(max_bin + 1) * sizeof(uint32_t));
    memset(tm->hist1, 0, (size_t)(max_bin + 1) * sizeof(uint32_t));

    const uint16x8_t vmax_w = vdupq_n_u16(max_u16);

    const uint16x4_t wr = vdup_n_u16(13933u);
    const uint16x4_t wg = vdup_n_u16(46871u);
    const uint16x4_t wb = vdup_n_u16(4732u);
    const uint32x4_t vhalf = vdupq_n_u32(32768u);

    uint64_t sum_y = 0;
    size_t i = 0;
    for (; i + 8 <= n; i += 8) {
        uint16x8x3_t p = vld3q_u16(rgb48le + i * 3u);
        uint16x8_t r = vminq_u16(p.val[0], vmax_w);
        uint16x8_t g = vminq_u16(p.val[1], vmax_w);
        uint16x8_t b = vminq_u16(p.val[2], vmax_w);

        uint32x4_t ylo = vmlal_u16(vmlal_u16(vmlal_u16(vhalf, vget_low_u16(r), wr),
                                             vget_low_u16(g), wg),
                                   vget_low_u16(b), wb);
        uint32x4_t yhi = vmlal_u16(vmlal_u16(vmlal_u16(vhalf, vget_high_u16(r), wr),
                                             vget_high_u16(g), wg),
                                   vget_high_u16(b), wb);
        uint16x8_t y16 = vcombine_u16(vshrn_n_u32(ylo, 16), vshrn_n_u32(yhi, 16));
        sum_y += (uint64_t)vaddlvq_u16(y16);

        uint16x8_t bins = vshrq_n_u16(y16, 6);
        uint16_t b_idx[8];
        vst1q_u16(b_idx, bins);
        tm->hist0[b_idx[0]]++;
        tm->hist1[b_idx[1]]++;
        tm->hist0[b_idx[2]]++;
        tm->hist1[b_idx[3]]++;
        tm->hist0[b_idx[4]]++;
        tm->hist1[b_idx[5]]++;
        tm->hist0[b_idx[6]]++;
        tm->hist1[b_idx[7]]++;
    }
    for (; i < n; i++) {
        uint32_t r = rgb48le[i * 3u + 0]; if (r > max_u16) r = max_u16;
        uint32_t g = rgb48le[i * 3u + 1]; if (g > max_u16) g = max_u16;
        uint32_t b = rgb48le[i * 3u + 2]; if (b > max_u16) b = max_u16;
        uint32_t y16 = (r * 13933u + g * 46871u + b * 4732u + 32768u) >> 16;
        sum_y += y16;
        tm->hist0[y16 >> 6]++;
    }

    float cur_hist64[64];
    memset(cur_hist64, 0, sizeof(cur_hist64));
    const float inv_n = 1.0f / (float)n;
    const float inv_max_bin = 1.0f / (float)max_bin;
    const double target_lo = 0.005 * (double)(n - 1);
    const double target_hi = 0.997 * (double)(n - 1);
    uint64_t cum = 0;
    bool got_lo = false;
    bool got_hi = false;
    float low = 0.0f;
    float high = 1.0f;

    for (int b = 0; b <= max_bin; b++) {
        uint32_t c = tm->hist0[b] + tm->hist1[b];
        if (c == 0) continue;
        cur_hist64[bin_map[b]] += (float)c * inv_n;
        uint64_t next_cum = cum + c;
        if (!got_lo && (double)next_cum > target_lo) {
            low = (float)b * inv_max_bin;
            got_lo = true;
        }
        if (!got_hi && (double)next_cum > target_hi) {
            high = (float)b * inv_max_bin;
            got_hi = true;
        }
        cum = next_cum;
    }


    float cur_cdf64[64];
    float acc = 0.0f;
    for (int k = 0; k < 64; k++) {
        acc += cur_hist64[k];
        cur_cdf64[k] = acc;
    }

    float black = 0.7f * (low < 0.05f ? low : 0.05f);
    float denom = high - black;
    if (denom < 1e-3f) denom = 1e-3f;
    float g_hi = 0.97f / denom;
    if (g_hi > 1.35f) g_hi = 1.35f;
    float g_min = 1.0f / (1.0f - black);
    float gain = g_min > g_hi ? g_min : g_hi;

    float mean_y = (float)((double)sum_y / ((double)n * (double)tm->white_level));
    float middle = (mean_y - black) * gain;
    if (middle < 0.0f) middle = 0.0f;
    if (middle > 1.0f) middle = 1.0f;

    float dark = (0.32f - middle) / 0.24f;
    if (dark < 0.0f) dark = 0.0f;
    if (dark > 1.0f) dark = 1.0f;

    float bright = (middle - 0.55f) / 0.25f;
    if (bright < 0.0f) bright = 0.0f;
    if (bright > 1.0f) bright = 1.0f;

    float gamma_t = tm->base_gamma * (1.0f - 0.18f * dark + 0.10f * bright);

    if (!tm->has_cdf || !tm->has_curve) {
        tm->black = black;
        tm->gain = gain;
        tm->gamma = gamma_t;
        tm->has_curve = true;
        memcpy(tm->cdf64, cur_cdf64, sizeof(cur_cdf64));
        tm->has_cdf = true;
        tm->has_pending_cut = false;
        tm->has_pre_hard_cut = false;
        return;
    }


    if (tm->has_pre_hard_cut) {
        float revert_emd = cdf_emd_neon(cur_cdf64, tm->pre_hard_cdf64);
        tm->has_pre_hard_cut = false;
        if (revert_emd <= TM_FLASH_REVERT_EMD) {
            tm->black = tm->pre_hard_black + (black - tm->pre_hard_black) * tm->follow;
            tm->gain  = tm->pre_hard_gain  + (gain  - tm->pre_hard_gain)  * tm->follow;
            tm->gamma = tm->pre_hard_gamma + (gamma_t - tm->pre_hard_gamma) * tm->follow;
            memcpy(tm->cdf64, cur_cdf64, sizeof(cur_cdf64));
            tm->has_pending_cut = false;
            return;
        }
    }

    float emd = cdf_emd_neon(cur_cdf64, tm->cdf64);
    if (emd > TM_HARD_CUT_EMD) {

        memcpy(tm->pre_hard_cdf64, tm->cdf64, sizeof(cur_cdf64));
        tm->pre_hard_black = tm->black;
        tm->pre_hard_gain = tm->gain;
        tm->pre_hard_gamma = tm->gamma;
        tm->has_pre_hard_cut = true;
        tm->has_pending_cut = false;
        tm->black = black;
        tm->gain = gain;
        tm->gamma = gamma_t;
        memcpy(tm->cdf64, cur_cdf64, sizeof(cur_cdf64));
    } else if (tm->has_pending_cut) {

        float match_pending = cdf_emd_neon(cur_cdf64, tm->pending_cdf64);
        tm->has_pending_cut = false;
        if (emd > TM_CUT_EMD && match_pending <= TM_PENDING_MATCH_EMD) {
            tm->black = black;
            tm->gain = gain;
            tm->gamma = gamma_t;
        } else {
            tm->black += (black - tm->black) * tm->follow;
            tm->gain  += (gain  - tm->gain)  * tm->follow;
            tm->gamma += (gamma_t - tm->gamma) * tm->follow;
        }
        memcpy(tm->cdf64, cur_cdf64, sizeof(cur_cdf64));
    } else if (emd > TM_CUT_EMD) {

        memcpy(tm->pending_cdf64, cur_cdf64, sizeof(cur_cdf64));
        tm->has_pending_cut = true;
    } else {

        tm->black += (black - tm->black) * tm->follow;
        tm->gain  += (gain  - tm->gain)  * tm->follow;
        tm->gamma += (gamma_t - tm->gamma) * tm->follow;
        memcpy(tm->cdf64, cur_cdf64, sizeof(cur_cdf64));
    }
}

static inline uint8_t bayer_clamp_u8(float v, float bias) {
    float q = floorf(v + bias);
    if (q < 0.0f) return 0;
    if (q > 255.0f) return 255;
    return (uint8_t)q;
}

static inline void fill_block_rgb(
    uint8_t *out,
    int width,
    int x0,
    int y0,
    int size,
    uint8_t r,
    uint8_t g,
    uint8_t b
) {
    for (int dy = 0; dy < size; dy++) {
        uint8_t *row = out + ((size_t)(y0 + dy) * (size_t)width + (size_t)x0) * 3u;
        for (int dx = 0; dx < size; dx++) {
            row[dx * 3 + 0] = r;
            row[dx * 3 + 1] = g;
            row[dx * 3 + 2] = b;
        }
    }
}

static void flat_merger_process_pair_row(ld_tone_mapper_t *tm, int by, uint8_t *out) {
    const int width = tm->width;
    const int height = tm->height;
    const int w2 = width / 2;
    const int h2 = height / 2;
    if (w2 <= 0 || by >= h2) {
        return;
    }
    const int w4 = w2 / 2;
    const int h4 = h2 / 2;
    const float32x4_t vquarter = vdupq_n_f32(0.25f);
    const float32x4_t venter = vdupq_n_f32(FM_ENTER);
    const float32x4_t vleave = vdupq_n_f32(FM_LEAVE);

    const int slot = by & 1;
    float *hi_row = tm->strip_hi + (size_t)slot * (size_t)w2 * 3u;
    float *lo_row = tm->strip_lo + (size_t)slot * (size_t)w2 * 3u;
    float *mn_row = tm->strip_mean + (size_t)slot * (size_t)w2 * 3u;
    uint8_t *m2_row = tm->merged2 + (size_t)by * (size_t)w2;

    const float *r0 = tm->pre_strip_rgb;
    const float *r1 = tm->pre_strip_rgb + (size_t)width * 3u;

    int bx = 0;
    for (; bx + 4 <= w2; bx += 4) {
        float32x4x3_t a0 = vld3q_f32(r0 + (size_t)(bx * 2) * 3u);
        float32x4x3_t a1 = vld3q_f32(r0 + (size_t)(bx * 2 + 4) * 3u);
        float32x4x3_t b0 = vld3q_f32(r1 + (size_t)(bx * 2) * 3u);
        float32x4x3_t b1 = vld3q_f32(r1 + (size_t)(bx * 2 + 4) * 3u);

        float32x4x3_t hi_v, lo_v, mn_v;
        float32x4_t spread = vdupq_n_f32(0.0f);
        for (int c = 0; c < 3; c++) {
            float32x4_t vh0 = vmaxq_f32(a0.val[c], b0.val[c]);
            float32x4_t vh1 = vmaxq_f32(a1.val[c], b1.val[c]);
            float32x4_t vl0 = vminq_f32(a0.val[c], b0.val[c]);
            float32x4_t vl1 = vminq_f32(a1.val[c], b1.val[c]);
            float32x4_t vs0 = vaddq_f32(a0.val[c], b0.val[c]);
            float32x4_t vs1 = vaddq_f32(a1.val[c], b1.val[c]);
            float32x4_t hh = vmaxq_f32(vuzp1q_f32(vh0, vh1), vuzp2q_f32(vh0, vh1));
            float32x4_t ll = vminq_f32(vuzp1q_f32(vl0, vl1), vuzp2q_f32(vl0, vl1));
            float32x4_t mm = vmulq_f32(vaddq_f32(vuzp1q_f32(vs0, vs1), vuzp2q_f32(vs0, vs1)), vquarter);
            hi_v.val[c] = hh;
            lo_v.val[c] = ll;
            mn_v.val[c] = mm;
            spread = vmaxq_f32(spread, vsubq_f32(hh, ll));
        }
        vst3q_f32(hi_row + (size_t)bx * 3u, hi_v);
        vst3q_f32(lo_row + (size_t)bx * 3u, lo_v);
        vst3q_f32(mn_row + (size_t)bx * 3u, mn_v);

        uint32_t prev_mask_arr[4] = {
            m2_row[bx + 0] ? 0xFFFFFFFFu : 0u,
            m2_row[bx + 1] ? 0xFFFFFFFFu : 0u,
            m2_row[bx + 2] ? 0xFFFFFFFFu : 0u,
            m2_row[bx + 3] ? 0xFFFFFFFFu : 0u,
        };
        float32x4_t lim = vbslq_f32(vld1q_u32(prev_mask_arr), vleave, venter);
        uint32x4_t flat = vcleq_f32(spread, lim);
        uint32_t flat_arr[4];
        vst1q_u32(flat_arr, flat);
        uint32_t any_flat = flat_arr[0] | flat_arr[1] | flat_arr[2] | flat_arr[3];
        m2_row[bx + 0] = (uint8_t)(flat_arr[0] != 0);
        m2_row[bx + 1] = (uint8_t)(flat_arr[1] != 0);
        m2_row[bx + 2] = (uint8_t)(flat_arr[2] != 0);
        m2_row[bx + 3] = (uint8_t)(flat_arr[3] != 0);

        if (any_flat) {
            const int by8 = by & 7;
            for (int k = 0; k < 4; k++) {
                if (flat_arr[k]) {
                    const int bx_k = bx + k;
                    const int bx8 = bx_k & 7;
                    const float *m = mn_row + (size_t)bx_k * 3u;
                    fill_block_rgb(
                        out, width, bx_k * 2, by * 2, 2,
                        bayer_clamp_u8(m[0], g_bayer_r[by8][bx8]),
                        bayer_clamp_u8(m[1], g_bayer_g[by8][bx8]),
                        bayer_clamp_u8(m[2], g_bayer_b[by8][bx8])
                    );
                }
            }
        }
    }
    for (; bx < w2; bx++) {
        float spread = 0.0f;
        float mean_c[3];
        for (int c = 0; c < 3; c++) {
            float p00 = r0[(bx * 2) * 3 + c];
            float p01 = r0[(bx * 2 + 1) * 3 + c];
            float p10 = r1[(bx * 2) * 3 + c];
            float p11 = r1[(bx * 2 + 1) * 3 + c];
            float hi = fmaxf(fmaxf(p00, p01), fmaxf(p10, p11));
            float lo = fminf(fminf(p00, p01), fminf(p10, p11));
            float mn = (p00 + p01 + p10 + p11) * 0.25f;
            hi_row[bx * 3 + c] = hi;
            lo_row[bx * 3 + c] = lo;
            mn_row[bx * 3 + c] = mn;
            mean_c[c] = mn;
            if (hi - lo > spread) spread = hi - lo;
        }
        float lim = m2_row[bx] ? FM_LEAVE : FM_ENTER;
        bool flat = (spread <= lim);
        m2_row[bx] = (uint8_t)flat;
        if (flat) {
            const int by8 = by & 7;
            const int bx8 = bx & 7;
            fill_block_rgb(
                out, width, bx * 2, by * 2, 2,
                bayer_clamp_u8(mean_c[0], g_bayer_r[by8][bx8]),
                bayer_clamp_u8(mean_c[1], g_bayer_g[by8][bx8]),
                bayer_clamp_u8(mean_c[2], g_bayer_b[by8][bx8])
            );
        }
    }


    if (slot == 1 && w4 > 0 && (by / 2) < h4) {
        const int by4 = by / 2;
        const int by4_8 = by4 & 7;
        const float *hi0 = tm->strip_hi;
        const float *hi1 = tm->strip_hi + (size_t)w2 * 3u;
        const float *lo0 = tm->strip_lo;
        const float *lo1 = tm->strip_lo + (size_t)w2 * 3u;
        const float *mn0 = tm->strip_mean;
        const float *mn1 = tm->strip_mean + (size_t)w2 * 3u;
        uint8_t *m4_row = tm->merged4 + (size_t)by4 * (size_t)w4;

        int bx4 = 0;
        for (; bx4 + 4 <= w4; bx4 += 4) {
            const size_t off2 = (size_t)(bx4 * 2) * 3u;
            float32x4x3_t h0a = vld3q_f32(hi0 + off2);
            float32x4x3_t h0b = vld3q_f32(hi0 + off2 + 12u);
            float32x4x3_t h1a = vld3q_f32(hi1 + off2);
            float32x4x3_t h1b = vld3q_f32(hi1 + off2 + 12u);

            float32x4x3_t l0a = vld3q_f32(lo0 + off2);
            float32x4x3_t l0b = vld3q_f32(lo0 + off2 + 12u);
            float32x4x3_t l1a = vld3q_f32(lo1 + off2);
            float32x4x3_t l1b = vld3q_f32(lo1 + off2 + 12u);

            float32x4x3_t m0a = vld3q_f32(mn0 + off2);
            float32x4x3_t m0b = vld3q_f32(mn0 + off2 + 12u);
            float32x4x3_t m1a = vld3q_f32(mn1 + off2);
            float32x4x3_t m1b = vld3q_f32(mn1 + off2 + 12u);

            float32x4_t spread = vdupq_n_f32(0.0f);
            float mean_arr[3][4];
            for (int c = 0; c < 3; c++) {
                float32x4_t vha = vmaxq_f32(h0a.val[c], h1a.val[c]);
                float32x4_t vhb = vmaxq_f32(h0b.val[c], h1b.val[c]);
                float32x4_t vla = vminq_f32(l0a.val[c], l1a.val[c]);
                float32x4_t vlb = vminq_f32(l0b.val[c], l1b.val[c]);
                float32x4_t vma = vaddq_f32(m0a.val[c], m1a.val[c]);
                float32x4_t vmb = vaddq_f32(m0b.val[c], m1b.val[c]);

                float32x4_t hh = vmaxq_f32(vuzp1q_f32(vha, vhb), vuzp2q_f32(vha, vhb));
                float32x4_t ll = vminq_f32(vuzp1q_f32(vla, vlb), vuzp2q_f32(vla, vlb));
                float32x4_t mm = vmulq_f32(vaddq_f32(vuzp1q_f32(vma, vmb), vuzp2q_f32(vma, vmb)), vquarter);
                spread = vmaxq_f32(spread, vsubq_f32(hh, ll));
                vst1q_f32(mean_arr[c], mm);
            }
            uint32_t prev_m[4] = {
                m4_row[bx4 + 0] ? 0xFFFFFFFFu : 0u,
                m4_row[bx4 + 1] ? 0xFFFFFFFFu : 0u,
                m4_row[bx4 + 2] ? 0xFFFFFFFFu : 0u,
                m4_row[bx4 + 3] ? 0xFFFFFFFFu : 0u,
            };
            float32x4_t lim = vbslq_f32(vld1q_u32(prev_m), vleave, venter);
            uint32_t flat_arr[4];
            vst1q_u32(flat_arr, vcleq_f32(spread, lim));
            uint32_t any_f = flat_arr[0] | flat_arr[1] | flat_arr[2] | flat_arr[3];
            m4_row[bx4 + 0] = (uint8_t)(flat_arr[0] != 0);
            m4_row[bx4 + 1] = (uint8_t)(flat_arr[1] != 0);
            m4_row[bx4 + 2] = (uint8_t)(flat_arr[2] != 0);
            m4_row[bx4 + 3] = (uint8_t)(flat_arr[3] != 0);
            if (any_f) {
                for (int k = 0; k < 4; k++) {
                    if (flat_arr[k]) {
                        int b4x = bx4 + k;
                        int bx4_8 = b4x & 7;
                        fill_block_rgb(
                            out, width, b4x * 4, by4 * 4, 4,
                            bayer_clamp_u8(mean_arr[0][k], g_bayer_r[by4_8][bx4_8]),
                            bayer_clamp_u8(mean_arr[1][k], g_bayer_g[by4_8][bx4_8]),
                            bayer_clamp_u8(mean_arr[2][k], g_bayer_b[by4_8][bx4_8])
                        );
                    }
                }
            }
        }
        for (; bx4 < w4; bx4++) {
            const int b2 = bx4 * 2;
            float spread = 0.0f;
            float mean_c[3];
            for (int c = 0; c < 3; c++) {
                float h = fmaxf(
                    fmaxf(hi0[b2 * 3 + c], hi0[(b2 + 1) * 3 + c]),
                    fmaxf(hi1[b2 * 3 + c], hi1[(b2 + 1) * 3 + c])
                );
                float l = fminf(
                    fminf(lo0[b2 * 3 + c], lo0[(b2 + 1) * 3 + c]),
                    fminf(lo1[b2 * 3 + c], lo1[(b2 + 1) * 3 + c])
                );
                mean_c[c] = (mn0[b2 * 3 + c] + mn0[(b2 + 1) * 3 + c] +
                             mn1[b2 * 3 + c] + mn1[(b2 + 1) * 3 + c]) * 0.25f;
                if (h - l > spread) spread = h - l;
            }
            float lim = m4_row[bx4] ? FM_LEAVE : FM_ENTER;
            bool flat = (spread <= lim);
            m4_row[bx4] = (uint8_t)flat;
            if (flat) {
                const int bx4_8 = bx4 & 7;
                fill_block_rgb(
                    out, width, bx4 * 4, by4 * 4, 4,
                    bayer_clamp_u8(mean_c[0], g_bayer_r[by4_8][bx4_8]),
                    bayer_clamp_u8(mean_c[1], g_bayer_g[by4_8][bx4_8]),
                    bayer_clamp_u8(mean_c[2], g_bayer_b[by4_8][bx4_8])
                );
            }
        }
    }
}

void ld_tone_mapper_map(
    ld_tone_mapper_t *tm,
    const uint16_t *rgb48le,
    uint8_t *out_rgb24
) {
    if (!tm || !rgb48le || !out_rgb24) {
        return;
    }
    float black = 0.0f;
    float gain = 1.0f;
    float gamma = tm->base_gamma;
    if (tm->adaptive) {
        tone_mapper_measure(tm, rgb48le);
        black = tm->black;
        gain = tm->gain;
        gamma = tm->gamma;
    }

    const bool identity_curve = (black == 0.0f && gain == 1.0f && fabsf(gamma - 1.0f) <= 1e-6f);
    const int width = tm->width;
    const int height = tm->height;
    const bool save_pre = tm->merge;

    const uint16_t max_u16 = tm->white_u16;
    const float inv_w_s = 1.0f / tm->white_level;
    const float id_scale_s = 255.0f / tm->white_level;
    const uint16x8_t vmax_w = vdupq_n_u16(max_u16);
    const float32x4_t vinv_w = vdupq_n_f32(inv_w_s);
    const float32x4_t vid_scale = vdupq_n_f32(id_scale_s);
    const float32x4_t vzero = vdupq_n_f32(0.0f);
    const float32x4_t vone = vdupq_n_f32(1.0f);
    const float32x4_t v255 = vdupq_n_f32(255.0f);
    const float32x4_t veps = vdupq_n_f32(1e-6f);
    const float32x4_t vblack = vdupq_n_f32(black);
    const float32x4_t vgain = vdupq_n_f32(gain);
    const float32x4_t vgamma = vdupq_n_f32(gamma);

    for (int y = 0; y < height; y++) {
        const int by = y & 7;
        const float32x4_t br0 = vld1q_f32(&g_bayer_r[by][0]);
        const float32x4_t br1 = vld1q_f32(&g_bayer_r[by][4]);
        const float32x4_t bg0 = vld1q_f32(&g_bayer_g[by][0]);
        const float32x4_t bg1 = vld1q_f32(&g_bayer_g[by][4]);
        const float32x4_t bb0 = vld1q_f32(&g_bayer_b[by][0]);
        const float32x4_t bb1 = vld1q_f32(&g_bayer_b[by][4]);

        const uint16_t *row_in = rgb48le + (size_t)y * (size_t)width * 3u;
        uint8_t *row_out = out_rgb24 + (size_t)y * (size_t)width * 3u;
        float *row_pre = save_pre ? (tm->pre_strip_rgb + (size_t)(y & 1) * (size_t)width * 3u) : NULL;

        int x = 0;
        for (; x + 8 <= width; x += 8) {
            uint16x8x3_t p = vld3q_u16(row_in + (size_t)x * 3u);
            uint16x8_t ru16 = vminq_u16(p.val[0], vmax_w);
            uint16x8_t gu16 = vminq_u16(p.val[1], vmax_w);
            uint16x8_t bu16 = vminq_u16(p.val[2], vmax_w);

            float32x4_t r0, g0, b0, r1, g1, b1;
            if (identity_curve) {
                r0 = vmulq_f32(vcvtq_f32_u32(vmovl_u16(vget_low_u16(ru16))), vid_scale);
                g0 = vmulq_f32(vcvtq_f32_u32(vmovl_u16(vget_low_u16(gu16))), vid_scale);
                b0 = vmulq_f32(vcvtq_f32_u32(vmovl_u16(vget_low_u16(bu16))), vid_scale);
                r1 = vmulq_f32(vcvtq_f32_u32(vmovl_u16(vget_high_u16(ru16))), vid_scale);
                g1 = vmulq_f32(vcvtq_f32_u32(vmovl_u16(vget_high_u16(gu16))), vid_scale);
                b1 = vmulq_f32(vcvtq_f32_u32(vmovl_u16(vget_high_u16(bu16))), vid_scale);
            } else {
                r0 = vmulq_f32(vcvtq_f32_u32(vmovl_u16(vget_low_u16(ru16))), vinv_w);
                g0 = vmulq_f32(vcvtq_f32_u32(vmovl_u16(vget_low_u16(gu16))), vinv_w);
                b0 = vmulq_f32(vcvtq_f32_u32(vmovl_u16(vget_low_u16(bu16))), vinv_w);
                float32x4_t pk0 = vmaxq_f32(vmaxq_f32(r0, g0), vmaxq_f32(b0, veps));
                float32x4_t t0 = vminq_f32(vmulq_f32(vmaxq_f32(vsubq_f32(pk0, vblack), vzero), vgain), vone);
                float32x4_t sc0 = vmulq_f32(vmulq_f32(vfast_powq_f32(t0, vgamma), vfast_rcpq_f32(pk0)), v255);
                r0 = vmulq_f32(r0, sc0);
                g0 = vmulq_f32(g0, sc0);
                b0 = vmulq_f32(b0, sc0);

                r1 = vmulq_f32(vcvtq_f32_u32(vmovl_u16(vget_high_u16(ru16))), vinv_w);
                g1 = vmulq_f32(vcvtq_f32_u32(vmovl_u16(vget_high_u16(gu16))), vinv_w);
                b1 = vmulq_f32(vcvtq_f32_u32(vmovl_u16(vget_high_u16(bu16))), vinv_w);
                float32x4_t pk1 = vmaxq_f32(vmaxq_f32(r1, g1), vmaxq_f32(b1, veps));
                float32x4_t t1 = vminq_f32(vmulq_f32(vmaxq_f32(vsubq_f32(pk1, vblack), vzero), vgain), vone);
                float32x4_t sc1 = vmulq_f32(vmulq_f32(vfast_powq_f32(t1, vgamma), vfast_rcpq_f32(pk1)), v255);
                r1 = vmulq_f32(r1, sc1);
                g1 = vmulq_f32(g1, sc1);
                b1 = vmulq_f32(b1, sc1);
            }

            if (save_pre) {
                float32x4x3_t s0 = {{ r0, g0, b0 }};
                float32x4x3_t s1 = {{ r1, g1, b1 }};
                vst3q_f32(row_pre + (size_t)x * 3u, s0);
                vst3q_f32(row_pre + (size_t)(x + 4) * 3u, s1);
            }

            r0 = vminq_f32(vmaxq_f32(vaddq_f32(r0, br0), vzero), v255);
            g0 = vminq_f32(vmaxq_f32(vaddq_f32(g0, bg0), vzero), v255);
            b0 = vminq_f32(vmaxq_f32(vaddq_f32(b0, bb0), vzero), v255);
            r1 = vminq_f32(vmaxq_f32(vaddq_f32(r1, br1), vzero), v255);
            g1 = vminq_f32(vmaxq_f32(vaddq_f32(g1, bg1), vzero), v255);
            b1 = vminq_f32(vmaxq_f32(vaddq_f32(b1, bb1), vzero), v255);

            uint16x8_t ro = vcombine_u16(vmovn_u32(vcvtq_u32_f32(r0)), vmovn_u32(vcvtq_u32_f32(r1)));
            uint16x8_t go = vcombine_u16(vmovn_u32(vcvtq_u32_f32(g0)), vmovn_u32(vcvtq_u32_f32(g1)));
            uint16x8_t bo = vcombine_u16(vmovn_u32(vcvtq_u32_f32(b0)), vmovn_u32(vcvtq_u32_f32(b1)));
            uint8x8x3_t out = {{ vmovn_u16(ro), vmovn_u16(go), vmovn_u16(bo) }};
            vst3_u8(row_out + (size_t)x * 3u, out);
        }

        for (; x < width; x++) {
            uint16_t ru = row_in[x * 3 + 0]; if (ru > max_u16) ru = max_u16;
            uint16_t gu = row_in[x * 3 + 1]; if (gu > max_u16) gu = max_u16;
            uint16_t bu = row_in[x * 3 + 2]; if (bu > max_u16) bu = max_u16;
            float r, g, b;
            if (identity_curve) {
                r = (float)ru * id_scale_s;
                g = (float)gu * id_scale_s;
                b = (float)bu * id_scale_s;
            } else {
                r = (float)ru * inv_w_s;
                g = (float)gu * inv_w_s;
                b = (float)bu * inv_w_s;
                float pk = r > g ? r : g;
                if (b > pk) pk = b;
                if (pk < 1e-6f) pk = 1e-6f;
                float t = (pk - black) * gain;
                if (t < 0.0f) t = 0.0f;
                if (t > 1.0f) t = 1.0f;
                float sc = (powf(t, gamma) / pk) * 255.0f;
                r *= sc;
                g *= sc;
                b *= sc;
            }
            if (save_pre) {
                row_pre[x * 3 + 0] = r;
                row_pre[x * 3 + 1] = g;
                row_pre[x * 3 + 2] = b;
            }
            int bx = x & 7;
            float rr = floorf(r + g_bayer_r[by][bx]);
            float gg = floorf(g + g_bayer_g[by][bx]);
            float bb = floorf(b + g_bayer_b[by][bx]);
            row_out[x * 3 + 0] = (uint8_t)(rr < 0.0f ? 0.0f : (rr > 255.0f ? 255.0f : rr));
            row_out[x * 3 + 1] = (uint8_t)(gg < 0.0f ? 0.0f : (gg > 255.0f ? 255.0f : gg));
            row_out[x * 3 + 2] = (uint8_t)(bb < 0.0f ? 0.0f : (bb > 255.0f ? 255.0f : bb));
        }

        if (save_pre && (y & 1) == 1) {
            flat_merger_process_pair_row(tm, y >> 1, out_rgb24);
        }
    }
}
