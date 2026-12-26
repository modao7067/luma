#include "lumadots.h"

#include <arm_neon.h>
#include <dlfcn.h>
#include <errno.h>
#include <limits.h>
#include <math.h>
#include <png.h>
#include <pthread.h>
#include <sched.h>
#include <signal.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/mman.h>
#include <sys/stat.h>
#include <sys/wait.h>
#include <unistd.h>

#define NATIVE_LATTICE_COLS    171
#define DEFAULT_CELL_WH_RATIO  0.5
#define POW_LUT_SIZE           4096

static const double PI_D = 3.14159265358979323846;

typedef struct {
    int width;
    int height;
    uint8_t *rgb;
} rgb_image_t;

typedef struct {
    char *data;
    size_t len;
    size_t cap;
} strbuf_t;

static void sb_reserve(strbuf_t *sb, size_t extra) {
    if (sb->len + extra <= sb->cap) return;
    size_t ncap = sb->cap ? sb->cap * 2u : 65536u;
    while (ncap < sb->len + extra) ncap *= 2u;
    char *nd = realloc(sb->data, ncap);
    if (!nd) {
        fprintf(stderr, "neon-dotart: out of memory\n");
        exit(1);
    }
    sb->data = nd;
    sb->cap = ncap;
}

static inline void sb_append(strbuf_t *sb, const char *s, size_t n) {
    sb_reserve(sb, n);
    memcpy(sb->data + sb->len, s, n);
    sb->len += n;
}

static inline void sb_putc(strbuf_t *sb, char c) {
    sb_reserve(sb, 1);
    sb->data[sb->len++] = c;
}


static char u8_dec_str[256][4];
static uint8_t u8_dec_len[256];
static float pow068_lut[POW_LUT_SIZE + 1];

static void init_luts(void) {
    for (int i = 0; i < 256; i++) {
        int n = snprintf(u8_dec_str[i], sizeof(u8_dec_str[i]), "%d", i);
        u8_dec_len[i] = (uint8_t)n;
    }
    for (int i = 0; i <= POW_LUT_SIZE; i++) {
        double x = (double)i / (double)POW_LUT_SIZE;
        pow068_lut[i] = (float)(pow(x, 0.68) * 255.0);
    }
}

static inline float fast_pow068_255(float x) {
    if (x <= 0.0f) return 0.0f;
    if (x >= 1.0f) return 255.0f;
    float pos = x * (float)POW_LUT_SIZE;
    int idx = (int)pos;
    float frac = pos - (float)idx;
    return pow068_lut[idx] + frac * (pow068_lut[idx + 1] - pow068_lut[idx]);
}

static inline void sb_append_fg(strbuf_t *sb, uint8_t r, uint8_t g, uint8_t b) {
    sb_reserve(sb, 20);
    char *p = sb->data + sb->len;
    memcpy(p, "\x1b[38;2;", 7); p += 7;
    memcpy(p, u8_dec_str[r], u8_dec_len[r]); p += u8_dec_len[r];
    *p++ = ';';
    memcpy(p, u8_dec_str[g], u8_dec_len[g]); p += u8_dec_len[g];
    *p++ = ';';
    memcpy(p, u8_dec_str[b], u8_dec_len[b]); p += u8_dec_len[b];
    *p++ = 'm';
    sb->len = (size_t)(p - sb->data);
}


static inline uint32_t read_be32(const uint8_t *p) {
    return ((uint32_t)p[0] << 24) | ((uint32_t)p[1] << 16) |
           ((uint32_t)p[2] << 8)  | (uint32_t)p[3];
}


static void unfilter_sub_neon(const uint8_t *in, uint8_t *cur, size_t rowbytes, size_t bpp) {
    uint8x8_t a = vdup_n_u8(0);
    for (size_t i = 0; i < rowbytes; i += bpp) {
        uint8x8_t x = vreinterpret_u8_u32(vld1_dup_u32((const uint32_t *)(const void *)(in + i)));
        a = vadd_u8(x, a);
        vst1_lane_u32((uint32_t *)(void *)(cur + i), vreinterpret_u32_u8(a), 0);
    }
}

static void unfilter_avg_neon(const uint8_t *in, const uint8_t *prev, uint8_t *cur, size_t rowbytes, size_t bpp) {
    uint8x8_t a = vdup_n_u8(0);
    for (size_t i = 0; i < rowbytes; i += bpp) {
        uint8x8_t x = vreinterpret_u8_u32(vld1_dup_u32((const uint32_t *)(const void *)(in + i)));
        uint8x8_t b = vreinterpret_u8_u32(vld1_dup_u32((const uint32_t *)(const void *)(prev + i)));
        a = vadd_u8(x, vhadd_u8(a, b));
        vst1_lane_u32((uint32_t *)(void *)(cur + i), vreinterpret_u32_u8(a), 0);
    }
}

static void unfilter_paeth_neon(const uint8_t *in, const uint8_t *prev, uint8_t *cur, size_t rowbytes, size_t bpp) {
    int16x4_t a = vdup_n_s16(0);
    int16x4_t c = vdup_n_s16(0);
    const int16x4_t v_ff = vdup_n_s16(0xFF);
    for (size_t i = 0; i < rowbytes; i += bpp) {
        uint8x8_t x8 = vreinterpret_u8_u32(vld1_dup_u32((const uint32_t *)(const void *)(in + i)));
        uint8x8_t b8 = vreinterpret_u8_u32(vld1_dup_u32((const uint32_t *)(const void *)(prev + i)));
        int16x4_t x = vreinterpret_s16_u16(vget_low_u16(vmovl_u8(x8)));
        int16x4_t b = vreinterpret_s16_u16(vget_low_u16(vmovl_u8(b8)));


        int16x4_t dc_b = vsub_s16(b, c);
        int16x4_t pa = vabs_s16(dc_b);


        int16x4_t dc_a = vsub_s16(a, c);
        int16x4_t pb = vabs_s16(dc_a);
        int16x4_t pc = vabs_s16(vadd_s16(dc_b, dc_a));
        uint16x4_t a_le_b = vcle_s16(pa, pb);
        int16x4_t ab_val = vbsl_s16(a_le_b, a, b);
        int16x4_t ab_min = vmin_s16(pa, pb);
        int16x4_t pred = vbsl_s16(vcle_s16(ab_min, pc), ab_val, c);
        a = vand_s16(vadd_s16(x, pred), v_ff);
        c = b;


        uint8x8_t out8 = vmovn_u16(vcombine_u16(vreinterpret_u16_s16(a), vreinterpret_u16_s16(a)));
        vst1_lane_u32((uint32_t *)(void *)(cur + i), vreinterpret_u32_u8(out8), 0);
    }
}

static int load_png_fast_libdeflate(const char *path, rgb_image_t *out) {
    typedef void *(*alloc_fn)(void);
    typedef void (*free_fn)(void *);
    typedef int (*decomp_fn)(void *, const void *, size_t, void *, size_t, size_t *);

    static bool probed = false;
    static alloc_fn fn_alloc = NULL;
    static free_fn fn_free = NULL;
    static decomp_fn fn_decomp = NULL;
    if (!probed) {
        probed = true;
        void *h = dlopen("libdeflate.so.0", RTLD_LAZY | RTLD_LOCAL);
        if (h) {
            void *s1 = dlsym(h, "libdeflate_alloc_decompressor");
            void *s2 = dlsym(h, "libdeflate_free_decompressor");
            void *s3 = dlsym(h, "libdeflate_zlib_decompress");
            if (s1 && s2 && s3) {
                memcpy(&fn_alloc, &s1, sizeof(fn_alloc));
                memcpy(&fn_free, &s2, sizeof(fn_free));
                memcpy(&fn_decomp, &s3, sizeof(fn_decomp));
            } else {
                dlclose(h);
            }
        }
    }
    if (!fn_alloc || !fn_free || !fn_decomp) return -3;

    FILE *fp = fopen(path, "rb");
    if (!fp) return -1;
    struct stat st;
    if (fstat(fileno(fp), &st) != 0 || st.st_size < 33 || st.st_size > 128L * 1024L * 1024L) {
        fclose(fp);
        return -3;
    }
    size_t fsize = (size_t)st.st_size;
    uint8_t *filebuf = mmap(NULL, fsize, PROT_READ, MAP_PRIVATE, fileno(fp), 0);
    fclose(fp);
    if (filebuf == MAP_FAILED) return -3;

    if (png_sig_cmp(filebuf, 0, 8) != 0) {
        munmap(filebuf, fsize);
        return -2;
    }

    uint32_t w = 0, h = 0;
    uint8_t bd = 0, ct = 0, interlace = 0;
    bool have_ihdr = false;
    const uint8_t *single_idat = NULL;
    int idat_count = 0;
    size_t idat_total = 0;

    size_t pos = 8;
    while (pos + 12u <= fsize) {
        uint32_t clen = read_be32(filebuf + pos);
        const uint8_t *ctype = filebuf + pos + 4;
        if (pos + 12u + (size_t)clen > fsize) {
            munmap(filebuf, fsize); return -3;
        }
        const uint8_t *cdata = filebuf + pos + 8;
        if (memcmp(ctype, "IHDR", 4) == 0 && clen == 13) {
            w = read_be32(cdata);
            h = read_be32(cdata + 4);
            bd = cdata[8];
            ct = cdata[9];
            interlace = cdata[12];
            have_ihdr = true;
            if (bd != 8 || (ct != 2 && ct != 6) || interlace != 0 ||
                w == 0 || h == 0 || w > 32768 || h > 32768) {
                munmap(filebuf, fsize); return -3;
            }
        } else if (memcmp(ctype, "IDAT", 4) == 0) {
            if (idat_count == 0) {
                single_idat = cdata;
            }
            idat_count++;
            idat_total += clen;
        } else if (memcmp(ctype, "IEND", 4) == 0) {
            break;
        }
        pos += 12u + (size_t)clen;
    }

    if (!have_ihdr || idat_total == 0) { munmap(filebuf, fsize); return -3; }

    const uint8_t *idat_ptr = single_idat;
    uint8_t *idat_owned = NULL;
    if (idat_count > 1) {
        idat_owned = malloc(idat_total);
        if (!idat_owned) { munmap(filebuf, fsize); return -3; }
        size_t off = 0;
        pos = 8;
        while (pos + 12u <= fsize) {
            uint32_t clen = read_be32(filebuf + pos);
            if (memcmp(filebuf + pos + 4, "IDAT", 4) == 0) {
                memcpy(idat_owned + off, filebuf + pos + 8, clen);
                off += clen;
            } else if (memcmp(filebuf + pos + 4, "IEND", 4) == 0) {
                break;
            }
            pos += 12u + (size_t)clen;
        }
        idat_ptr = idat_owned;
    }

    size_t bpp = (ct == 6) ? 4u : 3u;
    size_t rowbytes = (size_t)w * bpp;
    size_t raw_size = (size_t)h * (rowbytes + 1u);
    uint8_t *raw = malloc(raw_size + 16u);
    if (!raw) { free(idat_owned); munmap(filebuf, fsize); return -3; }
    memset(raw + raw_size, 0, 16u);

    void *dec = fn_alloc();
    size_t actual = 0;
    int rc = dec ? fn_decomp(dec, idat_ptr, idat_total, raw, raw_size, &actual) : -1;
    if (dec) fn_free(dec);
    free(idat_owned);
    munmap(filebuf, fsize);

    if (rc != 0 || actual != raw_size) {
        free(raw);
        return -3;
    }


    uint8_t *zero_row = calloc(rowbytes + 16u, 1);
    if (!zero_row) { free(raw); return -3; }

    for (uint32_t y = 0; y < h; y++) {
        const uint8_t *src_line = raw + (size_t)y * (rowbytes + 1u);
        uint8_t ftype = src_line[0];
        const uint8_t *in = src_line + 1;
        uint8_t *cur = raw + (size_t)y * rowbytes;
        const uint8_t *prev = (y == 0) ? zero_row : (raw + (size_t)(y - 1) * rowbytes);

        if (ftype == 0) {
            memmove(cur, in, rowbytes);
        } else if (ftype == 1) {
            unfilter_sub_neon(in, cur, rowbytes, bpp);
        } else if (ftype == 2) {
            size_t i = 0;
            for (; i + 16 <= rowbytes; i += 16) {
                vst1q_u8(cur + i, vaddq_u8(vld1q_u8(in + i), vld1q_u8(prev + i)));
            }
            for (; i < rowbytes; i++) cur[i] = (uint8_t)(in[i] + prev[i]);
        } else if (ftype == 3) {
            unfilter_avg_neon(in, prev, cur, rowbytes, bpp);
        } else if (ftype == 4) {
            unfilter_paeth_neon(in, prev, cur, rowbytes, bpp);
        } else {
            free(zero_row); free(raw); return -3;
        }
    }

    free(zero_row);

    if (bpp == 3) {
        out->rgb = raw;
    } else {

        size_t npix = (size_t)w * (size_t)h;
        size_t i = 0;
        for (; i + 16 <= npix; i += 16) {
            uint8x16x4_t q = vld4q_u8(raw + i * 4u);
            uint8x16x3_t r3;
            r3.val[0] = q.val[0];
            r3.val[1] = q.val[1];
            r3.val[2] = q.val[2];
            vst3q_u8(raw + i * 3u, r3);
        }
        for (; i < npix; i++) {
            raw[i * 3u + 0] = raw[i * 4u + 0];
            raw[i * 3u + 1] = raw[i * 4u + 1];
            raw[i * 3u + 2] = raw[i * 4u + 2];
        }
        out->rgb = raw;
    }
    out->width = (int)w;
    out->height = (int)h;
    return 0;
}

static int load_png_file(const char *path, rgb_image_t *out) {
    int fast_rc = load_png_fast_libdeflate(path, out);
    if (fast_rc == 0 || fast_rc == -1 || fast_rc == -2) return fast_rc;

    FILE *fp = fopen(path, "rb");
    if (!fp) return -1;

    uint8_t sig[8];
    if (fread(sig, 1, 8, fp) != 8 || png_sig_cmp(sig, 0, 8) != 0) {
        fclose(fp);
        return -2;
    }

    png_structp png = png_create_read_struct(PNG_LIBPNG_VER_STRING, NULL, NULL, NULL);
    if (!png) { fclose(fp); return -1; }
    png_infop info = png_create_info_struct(png);
    if (!info) { png_destroy_read_struct(&png, NULL, NULL); fclose(fp); return -1; }

    uint8_t *rgb = NULL;
    png_bytep *rows = NULL;
    if (setjmp(png_jmpbuf(png))) {
        free(rows);
        free(rgb);
        png_destroy_read_struct(&png, &info, NULL);
        fclose(fp);
        return -1;
    }

    png_init_io(png, fp);
    png_set_sig_bytes(png, 8);
    png_read_info(png, info);

    png_uint_32 w = png_get_image_width(png, info);
    png_uint_32 h = png_get_image_height(png, info);
    int bit_depth = png_get_bit_depth(png, info);
    int color_type = png_get_color_type(png, info);

    if (w == 0 || h == 0 || w > 32768 || h > 32768) {
        png_error(png, "image dimensions out of range");
    }


    if (bit_depth == 16) png_set_strip_16(png);
    if (color_type == PNG_COLOR_TYPE_PALETTE) png_set_palette_to_rgb(png);
    if (color_type == PNG_COLOR_TYPE_GRAY && bit_depth < 8) png_set_expand_gray_1_2_4_to_8(png);
    if (color_type == PNG_COLOR_TYPE_GRAY || color_type == PNG_COLOR_TYPE_GRAY_ALPHA) {
        png_set_gray_to_rgb(png);
    }
    if (color_type & PNG_COLOR_MASK_ALPHA) png_set_strip_alpha(png);

    png_read_update_info(png, info);

    size_t rowbytes = png_get_rowbytes(png, info);
    if (rowbytes != (size_t)w * 3u) {
        png_error(png, "unexpected RGB rowbytes");
    }

    rgb = malloc((size_t)h * rowbytes);
    rows = malloc((size_t)h * sizeof(png_bytep));
    if (!rgb || !rows) png_error(png, "out of memory");

    for (png_uint_32 y = 0; y < h; y++) {
        rows[y] = rgb + (size_t)y * rowbytes;
    }

    png_read_image(png, rows);
    png_read_end(png, NULL);

    free(rows);
    png_destroy_read_struct(&png, &info, NULL);
    fclose(fp);

    out->width = (int)w;
    out->height = (int)h;
    out->rgb = rgb;
    return 0;
}

static int load_image_any(const char *path, rgb_image_t *out) {
    char resolved[PATH_MAX];
    ld_resolve_video_path(path, resolved, sizeof(resolved));

    int rc = load_png_file(resolved, out);
    if (rc == 0) return 0;
    if (rc == -1) {
        fprintf(stderr, "neon-dotart: failed to read '%s': %s\n", resolved, strerror(errno));
        return -1;
    }


    ld_video_info_t vi;
    char err[256];
    if (ld_probe_video(resolved, &vi, err, sizeof(err)) != 0 || vi.width < 1 || vi.height < 1) {
        fprintf(stderr, "neon-dotart: failed to decode '%s': %s\n", resolved, err);
        return -1;
    }

    int pfd[2];
    if (pipe(pfd) != 0) {
        fprintf(stderr, "neon-dotart: pipe failed: %s\n", strerror(errno));
        return -1;
    }
    pid_t pid = fork();
    if (pid < 0) {
        close(pfd[0]);
        close(pfd[1]);
        return -1;
    }
    if (pid == 0) {
        close(pfd[0]);
        dup2(pfd[1], STDOUT_FILENO);
        close(pfd[1]);
        FILE *devnull = fopen("/dev/null", "wb");
        if (devnull) {
            dup2(fileno(devnull), STDIN_FILENO);
            dup2(fileno(devnull), STDERR_FILENO);
            fclose(devnull);
        }
        char *const args[] = {
            "/usr/bin/ffmpeg", "-nostdin", "-v", "error",
            "-i", resolved, "-frames:v", "1",
            "-pix_fmt", "rgb24", "-f", "rawvideo", "pipe:1", NULL
        };
        execv(args[0], args);
        _exit(127);
    }
    close(pfd[1]);

    size_t bytes = (size_t)vi.width * (size_t)vi.height * 3u;
    uint8_t *rgb = malloc(bytes);
    if (!rgb) {
        close(pfd[0]);
        waitpid(pid, NULL, 0);
        return -1;
    }
    size_t got = 0;
    while (got < bytes) {
        ssize_t n = read(pfd[0], rgb + got, bytes - got);
        if (n < 0) {
            if (errno == EINTR) continue;
            break;
        }
        if (n == 0) break;
        got += (size_t)n;
    }
    close(pfd[0]);
    int status = 0;
    waitpid(pid, &status, 0);

    if (got != bytes) {
        free(rgb);
        fprintf(stderr, "neon-dotart: no frame decoded from '%s'\n", resolved);
        return -1;
    }
    out->rgb = rgb;
    out->width = vi.width;
    out->height = vi.height;
    return 0;
}


typedef struct {
    int *start;
    int *len;
    int16_t *weights;
    int stride;
} lanczos_lut_t;

static inline double sinc_d(double x) {
    if (fabs(x) < 1e-12) return 1.0;
    double px = PI_D * x;
    return sin(px) / px;
}

static inline double lanczos3_d(double x) {
    if (x <= -3.0 || x >= 3.0) return 0.0;
    return sinc_d(x) * sinc_d(x / 3.0);
}

static lanczos_lut_t build_lanczos3_lut(int src_n, int dst_n) {
    double scale = (double)src_n / (double)dst_n;
    double fscale = (scale > 1.0) ? (1.0 / scale) : 1.0;
    double support = (scale > 1.0) ? (3.0 * scale) : 3.0;
    int max_taps = (int)ceil(support) * 2 + 2;
    int stride = (max_taps + 7) & ~7;

    lanczos_lut_t lut;
    lut.start = malloc((size_t)dst_n * sizeof(int));
    lut.len = malloc((size_t)dst_n * sizeof(int));
    lut.weights = calloc((size_t)dst_n * (size_t)stride, sizeof(int16_t));
    lut.stride = stride;

    double *wtmp = malloc((size_t)stride * sizeof(double));
    for (int i = 0; i < dst_n; i++) {
        double center = ((double)i + 0.5) * scale;
        int xmin = (int)floor(center - support);
        int xmax = (int)ceil(center + support);
        if (xmin < 0) xmin = 0;
        if (xmax > src_n) xmax = src_n;
        if (xmin >= xmax) {
            xmin = (int)center;
            if (xmin >= src_n) xmin = src_n - 1;
            if (xmin < 0) xmin = 0;
            xmax = xmin + 1;
        }
        int klen = xmax - xmin;
        if (klen > stride) klen = stride;

        double wsum = 0.0;
        for (int k = 0; k < klen; k++) {
            double u = ((double)(xmin + k) + 0.5 - center) * fscale;
            double w = lanczos3_d(u);
            wtmp[k] = w;
            wsum += w;
        }
        int16_t *wptr = lut.weights + (size_t)i * (size_t)stride;
        if (fabs(wsum) > 1e-12) {
            int qsum = 0;
            double inv = 16384.0 / wsum;
            for (int k = 0; k < klen; k++) {
                int q = (int)llrint(wtmp[k] * inv);
                wptr[k] = (int16_t)q;
                qsum += q;
            }
            wptr[klen / 2] = (int16_t)(wptr[klen / 2] + (16384 - qsum));
        } else {
            wptr[0] = 16384;
            klen = 1;
        }
        lut.start[i] = xmin;
        lut.len[i] = klen;
    }
    free(wtmp);
    return lut;
}

static void free_lanczos_lut(lanczos_lut_t *lut) {
    free(lut->start);
    free(lut->len);
    free(lut->weights);
}

static inline uint8_t clamp_u8_rint(float v) {
    if (v <= 0.0f) return 0u;
    if (v >= 255.0f) return 255u;
    return (uint8_t)(int)rintf(v);
}

static int available_worker_threads(void) {
    cpu_set_t set;
    CPU_ZERO(&set);
    if (sched_getaffinity(0, sizeof(set), &set) == 0) {
        int n = CPU_COUNT(&set);
        if (n <= 1) return 1;
        return (n > 4) ? 4 : n;
    }
    return 1;
}

typedef struct {
    const uint8_t *src_rgb;
    int sw;
    int dst_w;
    int y0;
    int y1;
    const lanczos_lut_t *hlut;
    int16_t *tmp;
} horiz_task_t;

static void *lanczos_horiz_worker(void *arg) {
    const horiz_task_t *t = (const horiz_task_t *)arg;
    const int sw = t->sw;
    const int dst_w = t->dst_w;
    const lanczos_lut_t *hlut = t->hlut;
    const size_t row_elems = (size_t)dst_w * 3u;

    int16_t *row_r = malloc(((size_t)sw + 16u) * sizeof(int16_t));
    int16_t *row_g = malloc(((size_t)sw + 16u) * sizeof(int16_t));
    int16_t *row_b = malloc(((size_t)sw + 16u) * sizeof(int16_t));
    memset(row_r + sw, 0, 16u * sizeof(int16_t));
    memset(row_g + sw, 0, 16u * sizeof(int16_t));
    memset(row_b + sw, 0, 16u * sizeof(int16_t));

    for (int y = t->y0; y < t->y1; y++) {
        const uint8_t *srow = t->src_rgb + (size_t)y * (size_t)sw * 3u;
        int sx = 0;
        for (; sx + 16 <= sw; sx += 16) {
            uint8x16x3_t p = vld3q_u8(srow + (size_t)sx * 3u);
            vst1q_s16(row_r + sx,     vreinterpretq_s16_u16(vmovl_u8(vget_low_u8(p.val[0]))));
            vst1q_s16(row_r + sx + 8, vreinterpretq_s16_u16(vmovl_u8(vget_high_u8(p.val[0]))));
            vst1q_s16(row_g + sx,     vreinterpretq_s16_u16(vmovl_u8(vget_low_u8(p.val[1]))));
            vst1q_s16(row_g + sx + 8, vreinterpretq_s16_u16(vmovl_u8(vget_high_u8(p.val[1]))));
            vst1q_s16(row_b + sx,     vreinterpretq_s16_u16(vmovl_u8(vget_low_u8(p.val[2]))));
            vst1q_s16(row_b + sx + 8, vreinterpretq_s16_u16(vmovl_u8(vget_high_u8(p.val[2]))));
        }
        for (; sx < sw; sx++) {
            row_r[sx] = (int16_t)srow[(size_t)sx * 3u + 0];
            row_g[sx] = (int16_t)srow[(size_t)sx * 3u + 1];
            row_b[sx] = (int16_t)srow[(size_t)sx * 3u + 2];
        }

        int16_t *trow = t->tmp + (size_t)y * row_elems;
        for (int dx = 0; dx < dst_w; dx++) {
            int x0 = hlut->start[dx];
            int klen = hlut->len[dx];
            const int16_t *w = hlut->weights + (size_t)dx * (size_t)hlut->stride;

            int32x4_t ar0 = vdupq_n_s32(0), ar1 = vdupq_n_s32(0);
            int32x4_t ag0 = vdupq_n_s32(0), ag1 = vdupq_n_s32(0);
            int32x4_t ab0 = vdupq_n_s32(0), ab1 = vdupq_n_s32(0);
            for (int k = 0; k < klen; k += 8) {
                int16x8_t vw = vld1q_s16(w + k);
                int16x8_t vr = vld1q_s16(row_r + x0 + k);
                int16x8_t vg = vld1q_s16(row_g + x0 + k);
                int16x8_t vb = vld1q_s16(row_b + x0 + k);
                ar0 = vmlal_s16(ar0, vget_low_s16(vr), vget_low_s16(vw));
                ar1 = vmlal_high_s16(ar1, vr, vw);
                ag0 = vmlal_s16(ag0, vget_low_s16(vg), vget_low_s16(vw));
                ag1 = vmlal_high_s16(ag1, vg, vw);
                ab0 = vmlal_s16(ab0, vget_low_s16(vb), vget_low_s16(vw));
                ab1 = vmlal_high_s16(ab1, vb, vw);
            }
            int32_t sr = vaddvq_s32(vaddq_s32(ar0, ar1));
            int32_t sg = vaddvq_s32(vaddq_s32(ag0, ag1));
            int32_t sb = vaddvq_s32(vaddq_s32(ab0, ab1));
            trow[(size_t)dx * 3u + 0] = (int16_t)((sr + 512) >> 10);
            trow[(size_t)dx * 3u + 1] = (int16_t)((sg + 512) >> 10);
            trow[(size_t)dx * 3u + 2] = (int16_t)((sb + 512) >> 10);
        }
    }

    free(row_r);
    free(row_g);
    free(row_b);
    return NULL;
}


static uint8_t *resize_lanczos3_rgb(const rgb_image_t *src, int dst_w, int dst_h) {
    const int sw = src->width;
    const int sh = src->height;
    uint8_t *dst = malloc((size_t)dst_w * (size_t)dst_h * 3u);

    if (sw == dst_w && sh == dst_h) {
        memcpy(dst, src->rgb, (size_t)dst_w * (size_t)dst_h * 3u);
        return dst;
    }

    lanczos_lut_t hlut = build_lanczos3_lut(sw, dst_w);
    lanczos_lut_t vlut = build_lanczos3_lut(sh, dst_h);


    size_t row_elems = (size_t)dst_w * 3u;
    int16_t *tmp = malloc((size_t)sh * row_elems * sizeof(int16_t));

    int nthreads = (sh >= 256 && (size_t)sw * (size_t)sh >= 131072u) ? available_worker_threads() : 1;
    if (nthreads <= 1) {
        horiz_task_t task = { src->rgb, sw, dst_w, 0, sh, &hlut, tmp };
        lanczos_horiz_worker(&task);
    } else {
        pthread_t th[4];
        horiz_task_t tasks[4];
        for (int t = 0; t < nthreads; t++) {
            tasks[t].src_rgb = src->rgb;
            tasks[t].sw = sw;
            tasks[t].dst_w = dst_w;
            tasks[t].y0 = (sh * t) / nthreads;
            tasks[t].y1 = (sh * (t + 1)) / nthreads;
            tasks[t].hlut = &hlut;
            tasks[t].tmp = tmp;
        }
        for (int t = 1; t < nthreads; t++) {
            pthread_create(&th[t], NULL, lanczos_horiz_worker, &tasks[t]);
        }
        lanczos_horiz_worker(&tasks[0]);
        for (int t = 1; t < nthreads; t++) {
            pthread_join(th[t], NULL);
        }
    }


    int32_t *acc_row = malloc((row_elems + 16u) * sizeof(int32_t));
    const int32x4_t v_round = vdupq_n_s32(1 << 17);

    for (int dy = 0; dy < dst_h; dy++) {
        int y0 = vlut.start[dy];
        int klen = vlut.len[dy];
        const int16_t *w = vlut.weights + (size_t)dy * (size_t)vlut.stride;
        size_t z = 0;
        for (; z + 4 <= row_elems; z += 4) vst1q_s32(acc_row + z, v_round);
        for (; z < row_elems; z++) acc_row[z] = (1 << 17);

        for (int k = 0; k < klen; k++) {
            int16_t wk = w[k];
            const int16_t *srow = tmp + (size_t)(y0 + k) * row_elems;
            size_t i = 0;
            for (; i + 16 <= row_elems; i += 16) {
                int16x8_t s0 = vld1q_s16(srow + i);
                int16x8_t s1 = vld1q_s16(srow + i + 8);
                vst1q_s32(acc_row + i + 0,  vmlal_n_s16(vld1q_s32(acc_row + i + 0),  vget_low_s16(s0),  wk));
                vst1q_s32(acc_row + i + 4,  vmlal_n_s16(vld1q_s32(acc_row + i + 4),  vget_high_s16(s0), wk));
                vst1q_s32(acc_row + i + 8,  vmlal_n_s16(vld1q_s32(acc_row + i + 8),  vget_low_s16(s1),  wk));
                vst1q_s32(acc_row + i + 12, vmlal_n_s16(vld1q_s32(acc_row + i + 12), vget_high_s16(s1), wk));
            }
            for (; i + 8 <= row_elems; i += 8) {
                int16x8_t s0 = vld1q_s16(srow + i);
                vst1q_s32(acc_row + i + 0, vmlal_n_s16(vld1q_s32(acc_row + i + 0), vget_low_s16(s0),  wk));
                vst1q_s32(acc_row + i + 4, vmlal_n_s16(vld1q_s32(acc_row + i + 4), vget_high_s16(s0), wk));
            }
            for (; i < row_elems; i++) {
                acc_row[i] += (int32_t)srow[i] * (int32_t)wk;
            }
        }

        uint8_t *drow = dst + (size_t)dy * row_elems;
        size_t i = 0;
        for (; i + 8 <= row_elems; i += 8) {
            int32x4_t a0 = vshrq_n_s32(vld1q_s32(acc_row + i), 18);
            int32x4_t a1 = vshrq_n_s32(vld1q_s32(acc_row + i + 4), 18);
            uint16x8_t u16 = vcombine_u16(vqmovun_s32(a0), vqmovun_s32(a1));
            vst1_u8(drow + i, vqmovn_u16(u16));
        }
        for (; i < row_elems; i++) {
            int32_t v = acc_row[i] >> 18;
            drow[i] = (v <= 0) ? 0u : ((v >= 255) ? 255u : (uint8_t)v);
        }
    }

    free(acc_row);
    free(tmp);
    free_lanczos_lut(&hlut);
    free_lanczos_lut(&vlut);
    return dst;
}


static void unsharp_mask_rgb(
    const uint8_t *src,
    uint8_t *dst,
    int w,
    int h,
    float radius,
    int percent,
    int threshold
) {
    int half = (int)ceilf(radius * 3.0f);
    if (half < 1) half = 1;
    if (half > 32) half = 32;
    int ksize = 2 * half + 1;
    float kernel[65];
    double wsum = 0.0;
    double inv_2s2 = 1.0 / (2.0 * (double)radius * (double)radius);
    for (int i = -half; i <= half; i++) {
        double g = exp(-(double)(i * i) * inv_2s2);
        kernel[i + half] = (float)g;
        wsum += g;
    }
    for (int i = 0; i < ksize; i++) kernel[i] = (float)((double)kernel[i] / wsum);

    size_t row_f32 = (size_t)w * 3u;
    float *hblur = malloc((size_t)h * row_f32 * sizeof(float));
    float *padded = malloc(((size_t)w + (size_t)(2 * half)) * 3u * sizeof(float));


    for (int y = 0; y < h; y++) {
        const uint8_t *srow = src + (size_t)y * row_f32;
        for (int x = 0; x < half; x++) {
            padded[(size_t)x * 3u + 0] = (float)srow[0];
            padded[(size_t)x * 3u + 1] = (float)srow[1];
            padded[(size_t)x * 3u + 2] = (float)srow[2];
        }
        ld_u8_to_f32_neon(srow, padded + (size_t)half * 3u, row_f32);
        const uint8_t *last = srow + (size_t)(w - 1) * 3u;
        for (int x = 0; x < half; x++) {
            float *p = padded + (size_t)(half + w + x) * 3u;
            p[0] = (float)last[0];
            p[1] = (float)last[1];
            p[2] = (float)last[2];
        }

        float *hout = hblur + (size_t)y * row_f32;
        memset(hout, 0, row_f32 * sizeof(float));
        for (int k = 0; k < ksize; k++) {
            float wk = kernel[k];
            const float *p = padded + (size_t)k * 3u;
            size_t i = 0;
            for (; i + 12 <= row_f32; i += 12) {
                vst1q_f32(hout + i + 0, vfmaq_n_f32(vld1q_f32(hout + i + 0), vld1q_f32(p + i + 0), wk));
                vst1q_f32(hout + i + 4, vfmaq_n_f32(vld1q_f32(hout + i + 4), vld1q_f32(p + i + 4), wk));
                vst1q_f32(hout + i + 8, vfmaq_n_f32(vld1q_f32(hout + i + 8), vld1q_f32(p + i + 8), wk));
            }
            for (; i < row_f32; i++) hout[i] += p[i] * wk;
        }
    }


    float *vblur = malloc((row_f32 + 16u) * sizeof(float));
    const float scale = (float)percent / 100.0f;
    const float thresh = (float)threshold;

    for (int y = 0; y < h; y++) {
        memset(vblur, 0, row_f32 * sizeof(float));
        for (int k = -half; k <= half; k++) {
            int sy = y + k;
            if (sy < 0) sy = 0;
            else if (sy >= h) sy = h - 1;
            float wk = kernel[k + half];
            const float *hr = hblur + (size_t)sy * row_f32;
            size_t i = 0;
            for (; i + 12 <= row_f32; i += 12) {
                vst1q_f32(vblur + i + 0, vfmaq_n_f32(vld1q_f32(vblur + i + 0), vld1q_f32(hr + i + 0), wk));
                vst1q_f32(vblur + i + 4, vfmaq_n_f32(vld1q_f32(vblur + i + 4), vld1q_f32(hr + i + 4), wk));
                vst1q_f32(vblur + i + 8, vfmaq_n_f32(vld1q_f32(vblur + i + 8), vld1q_f32(hr + i + 8), wk));
            }
            for (; i < row_f32; i++) vblur[i] += hr[i] * wk;
        }

        const uint8_t *srow = src + (size_t)y * row_f32;
        uint8_t *drow = dst + (size_t)y * row_f32;
        const float32x4_t v_zero = vdupq_n_f32(0.0f);
        const float32x4_t v_255  = vdupq_n_f32(255.0f);
        const float32x4_t v_thr  = vdupq_n_f32(thresh);
        size_t i = 0;
        for (; i + 8 <= row_f32; i += 8) {
            uint16x8_t u16 = vmovl_u8(vld1_u8(srow + i));
            float32x4_t o0 = vcvtq_f32_u32(vmovl_u16(vget_low_u16(u16)));
            float32x4_t o1 = vcvtq_f32_u32(vmovl_u16(vget_high_u16(u16)));
            float32x4_t d0 = vsubq_f32(o0, vld1q_f32(vblur + i));
            float32x4_t d1 = vsubq_f32(o1, vld1q_f32(vblur + i + 4));
            uint32x4_t m0 = vcgeq_f32(vabsq_f32(d0), v_thr);
            uint32x4_t m1 = vcgeq_f32(vabsq_f32(d1), v_thr);
            float32x4_t s0 = vminq_f32(vmaxq_f32(vfmaq_n_f32(o0, d0, scale), v_zero), v_255);
            float32x4_t s1 = vminq_f32(vmaxq_f32(vfmaq_n_f32(o1, d1, scale), v_zero), v_255);
            float32x4_t r0 = vbslq_f32(m0, s0, o0);
            float32x4_t r1 = vbslq_f32(m1, s1, o1);
            uint16x4_t n0 = vmovn_u32(vcvtnq_u32_f32(r0));
            uint16x4_t n1 = vmovn_u32(vcvtnq_u32_f32(r1));
            vst1_u8(drow + i, vmovn_u16(vcombine_u16(n0, n1)));
        }
        for (; i < row_f32; i++) {
            float orig = (float)srow[i];
            float diff = orig - vblur[i];
            if (fabsf(diff) >= thresh) {
                drow[i] = clamp_u8_rint(orig + diff * scale);
            } else {
                drow[i] = srow[i];
            }
        }
    }

    free(vblur);
    free(padded);
    free(hblur);
}


#define CAS_F(a, b) do { float _lo = fminf((a), (b)); float _hi = fmaxf((a), (b)); (a) = _lo; (b) = _hi; } while (0)

static inline float percentile80_of_8(float v[8]) {

    CAS_F(v[0], v[1]); CAS_F(v[2], v[3]); CAS_F(v[4], v[5]); CAS_F(v[6], v[7]);
    CAS_F(v[0], v[2]); CAS_F(v[1], v[3]); CAS_F(v[4], v[6]); CAS_F(v[5], v[7]);
    CAS_F(v[1], v[2]); CAS_F(v[5], v[6]);
    CAS_F(v[0], v[4]); CAS_F(v[3], v[7]);
    CAS_F(v[1], v[5]); CAS_F(v[2], v[6]);
    CAS_F(v[1], v[4]); CAS_F(v[3], v[6]);
    CAS_F(v[2], v[4]); CAS_F(v[3], v[5]);
    CAS_F(v[3], v[4]);

    return 0.4f * v[5] + 0.6f * v[6];
}


static int calc_rows(int cols, int img_w, int img_h, double cell_wh) {
    int rows = (int)llrint((double)cols * ((double)img_h / (double)img_w) * cell_wh);
    return (rows < 4) ? 4 : rows;
}

static uint8_t *render_braille_native(const rgb_image_t *clean, int cols, double cell_wh, int *out_rows) {
    int rows = calc_rows(cols, clean->width, clean->height, cell_wh);
    int w_dots = cols * 2;
    int h_dots = rows * 4;
    size_t npix = (size_t)w_dots * (size_t)h_dots;

    uint8_t *im_sub = resize_lanczos3_rgb(clean, w_dots, h_dots);
    uint8_t *im_fine = malloc(npix * 3u);
    uint8_t *im_sharp = malloc(npix * 3u);
    unsharp_mask_rgb(im_sub, im_fine, w_dots, h_dots, 1.3f, 195, 1);
    unsharp_mask_rgb(im_fine, im_sharp, w_dots, h_dots, 3.5f, 78, 2);

    uint8_t *out = malloc(npix * 3u);
    const float inv222 = 1.0f / 222.0f;

    for (size_t i = 0; i < npix; i++) {
        size_t o = i * 3u;
        float r = 0.45f * (float)im_sub[o + 0] + 0.55f * (float)im_sharp[o + 0];
        float g = 0.45f * (float)im_sub[o + 1] + 0.55f * (float)im_sharp[o + 1];
        float b = 0.45f * (float)im_sub[o + 2] + 0.55f * (float)im_sharp[o + 2];

        float lum = 0.299f * r + 0.587f * g + 0.114f * b;
        float rs = lum + (r - lum) * 1.65f;
        float gs = lum + (g - lum) * 1.65f;
        float bs = lum + (b - lum) * 1.65f;

        out[o + 0] = clamp_u8_rint(fast_pow068_255((rs - 7.0f) * inv222));
        out[o + 1] = clamp_u8_rint(fast_pow068_255((gs - 7.0f) * inv222));
        out[o + 2] = clamp_u8_rint(fast_pow068_255((bs - 7.0f) * inv222));
    }

    free(im_sub);
    free(im_fine);
    free(im_sharp);
    *out_rows = rows;
    return out;
}

static uint8_t *render_heart_native(const rgb_image_t *clean, int cols, double cell_wh, int *out_rows) {
    int rows = calc_rows(cols, clean->width, clean->height, cell_wh);
    int sub_rows = rows * 2;
    size_t npix = (size_t)cols * (size_t)sub_rows;

    uint8_t *im_sub = resize_lanczos3_rgb(clean, cols, sub_rows);
    uint8_t *im_fine = malloc(npix * 3u);
    uint8_t *im_sharp = malloc(npix * 3u);
    unsharp_mask_rgb(im_sub, im_fine, cols, sub_rows, 1.2f, 185, 1);
    unsharp_mask_rgb(im_fine, im_sharp, cols, sub_rows, 3.0f, 70, 2);

    uint8_t *out = malloc(npix * 4u);
    const float inv_lum_span = 1.0f / (0.68f - 0.042f);
    const float inv235 = 1.0f / 235.0f;

    for (size_t i = 0; i < npix; i++) {
        size_t o = i * 3u;
        float rs = (float)im_sharp[o + 0];
        float gs = (float)im_sharp[o + 1];
        float bs = (float)im_sharp[o + 2];

        float lum = (0.299f * rs + 0.587f * gs + 0.114f * bs) / 255.0f;
        float ln = (lum - 0.042f) * inv_lum_span;
        if (ln < 0.0f) ln = 0.0f;
        else if (ln > 1.0f) ln = 1.0f;

        uint8_t sym = 5u;
        if (ln < 0.065f) sym = 1u;
        else if (ln < 0.165f) sym = 2u;
        else if (ln < 0.295f) sym = 3u;
        else if (ln < 0.855f) sym = 4u;

        float r = 0.5f * ((float)im_sub[o + 0] + rs);
        float g = 0.5f * ((float)im_sub[o + 1] + gs);
        float b = 0.5f * ((float)im_sub[o + 2] + bs);
        float fl = 0.299f * r + 0.587f * g + 0.114f * b;

        float gr = fast_pow068_255((fl + (r - fl) * 1.60f) * inv235);
        float gg = fast_pow068_255((fl + (g - fl) * 1.60f) * inv235);
        float gb = fast_pow068_255((fl + (b - fl) * 1.60f) * inv235);
        if (gr < 28.0f) gr = 28.0f;
        if (gg < 28.0f) gg = 28.0f;
        if (gb < 28.0f) gb = 28.0f;

        out[i * 4u + 0] = sym;
        out[i * 4u + 1] = clamp_u8_rint(gr);
        out[i * 4u + 2] = clamp_u8_rint(gg);
        out[i * 4u + 3] = clamp_u8_rint(gb);
    }

    free(im_sub);
    free(im_fine);
    free(im_sharp);
    *out_rows = rows;
    return out;
}

static strbuf_t render_mono_braille(const rgb_image_t *clean, int cols, double cell_wh) {
    static const uint8_t braille_bits[4][2] = {
        { 0x01, 0x08 },
        { 0x02, 0x10 },
        { 0x04, 0x20 },
        { 0x40, 0x80 },
    };

    int rows = calc_rows(cols, clean->width, clean->height, cell_wh);
    int w_dots = cols * 2;
    int h_dots = rows * 4;
    size_t npix = (size_t)w_dots * (size_t)h_dots;

    uint8_t *im_sub = resize_lanczos3_rgb(clean, w_dots, h_dots);
    uint8_t *im_fine = malloc(npix * 3u);
    uint8_t *im_sharp = malloc(npix * 3u);
    unsharp_mask_rgb(im_sub, im_fine, w_dots, h_dots, 1.3f, 195, 1);
    unsharp_mask_rgb(im_fine, im_sharp, w_dots, h_dots, 3.5f, 78, 2);

    float *buf = malloc(npix * sizeof(float));
    uint8_t *dots = calloc(npix, 1);
    const float inv_span = 1.0f / (0.68f - 0.088f);

    for (size_t i = 0; i < npix; i++) {
        size_t o = i * 3u;
        float lum = (0.299f * (float)im_sharp[o + 0] +
                     0.587f * (float)im_sharp[o + 1] +
                     0.114f * (float)im_sharp[o + 2]) / 255.0f;
        float x = (lum - 0.088f) * inv_span;
        if (x < 0.0f) x = 0.0f;
        else if (x > 1.0f) x = 1.0f;
        x = powf(x, 1.12f);
        float xc = 0.88f * x + 0.12f * (3.0f * x * x - 2.0f * x * x * x);
        if (xc < 0.0f) xc = 0.0f;
        else if (xc > 0.94f) xc = 0.94f;
        buf[i] = xc;
    }


    for (int y = 0; y < h_dots; y++) {
        for (int x = 0; x < w_dots; x++) {
            size_t idx = (size_t)y * (size_t)w_dots + (size_t)x;
            float oldv = buf[idx];
            float newv = (oldv >= 0.5f) ? 1.0f : 0.0f;
            dots[idx] = (newv > 0.5f) ? 1u : 0u;
            float err = (oldv - newv) * 0.125f;
            if (x + 1 < w_dots) buf[idx + 1] += err;
            if (x + 2 < w_dots) buf[idx + 2] += err;
            if (y + 1 < h_dots) {
                size_t n1 = idx + (size_t)w_dots;
                if (x > 0) buf[n1 - 1] += err;
                buf[n1] += err;
                if (x + 1 < w_dots) buf[n1 + 1] += err;
            }
            if (y + 2 < h_dots) {
                buf[idx + (size_t)w_dots * 2u] += err;
            }
        }
    }

    strbuf_t sb = { 0 };
    sb_reserve(&sb, (size_t)rows * ((size_t)cols * 3u + 1u) + 16u);
    for (int r = 0; r < rows; r++) {
        for (int c = 0; c < cols; c++) {
            uint32_t mask = 0;
            for (int dy = 0; dy < 4; dy++) {
                const uint8_t *drow = dots + (size_t)(r * 4 + dy) * (size_t)w_dots + (size_t)(c * 2);
                if (drow[0]) mask |= braille_bits[dy][0];
                if (drow[1]) mask |= braille_bits[dy][1];
            }
            uint32_t cp = 0x2800u | mask;
            char u8[3] = {
                (char)(0xE0u | ((cp >> 12) & 0x0Fu)),
                (char)(0x80u | ((cp >> 6) & 0x3Fu)),
                (char)(0x80u | (cp & 0x3Fu)),
            };
            sb_append(&sb, u8, 3);
        }
        sb_putc(&sb, '\n');
    }

    free(dots);
    free(buf);
    free(im_sub);
    free(im_fine);
    free(im_sharp);
    return sb;
}

static strbuf_t render_braille_ansi(const rgb_image_t *clean, int cols, double cell_wh) {
    int rows = calc_rows(cols, clean->width, clean->height, cell_wh);
    int w_dots = cols * 2;
    int h_dots = rows * 4;
    size_t sub_pix = (size_t)w_dots * (size_t)h_dots;
    size_t cell_pix = (size_t)cols * (size_t)rows;

    uint8_t *im_sub = resize_lanczos3_rgb(clean, w_dots, h_dots);
    uint8_t *sub_fine = malloc(sub_pix * 3u);
    uint8_t *sub_sharp = malloc(sub_pix * 3u);
    unsharp_mask_rgb(im_sub, sub_fine, w_dots, h_dots, 1.3f, 195, 1);
    unsharp_mask_rgb(sub_fine, sub_sharp, w_dots, h_dots, 3.5f, 78, 2);

    uint8_t *im_cell = resize_lanczos3_rgb(clean, cols, rows);
    uint8_t *cell_fine = malloc(cell_pix * 3u);
    uint8_t *cell_sharp = malloc(cell_pix * 3u);
    unsharp_mask_rgb(im_cell, cell_fine, cols, rows, 1.2f, 190, 1);
    unsharp_mask_rgb(cell_fine, cell_sharp, cols, rows, 3.0f, 75, 2);

    strbuf_t sb = { 0 };
    sb_reserve(&sb, cell_pix * 24u + (size_t)rows * 8u);
    const float inv222 = 1.0f / 222.0f;

    for (int r = 0; r < rows; r++) {
        bool has_last = false;
        uint8_t lr = 0, lg = 0, lb = 0;
        for (int c = 0; c < cols; c++) {
            float sr[8], sg[8], sbv[8];
            int k = 0;
            for (int dy = 0; dy < 4; dy++) {
                const uint8_t *p = sub_sharp + ((size_t)(r * 4 + dy) * (size_t)w_dots + (size_t)(c * 2)) * 3u;
                sr[k] = (float)p[0]; sg[k] = (float)p[1]; sbv[k] = (float)p[2]; k++;
                sr[k] = (float)p[3]; sg[k] = (float)p[4]; sbv[k] = (float)p[5]; k++;
            }
            float pr = percentile80_of_8(sr);
            float pg = percentile80_of_8(sg);
            float pb = percentile80_of_8(sbv);

            size_t co = ((size_t)r * (size_t)cols + (size_t)c) * 3u;
            float fr = 0.40f * (float)im_cell[co + 0] + 0.35f * (float)cell_sharp[co + 0] + 0.25f * pr;
            float fg = 0.40f * (float)im_cell[co + 1] + 0.35f * (float)cell_sharp[co + 1] + 0.25f * pg;
            float fb = 0.40f * (float)im_cell[co + 2] + 0.35f * (float)cell_sharp[co + 2] + 0.25f * pb;

            float fl = 0.299f * fr + 0.587f * fg + 0.114f * fb;
            float gr = fast_pow068_255(((fl + (fr - fl) * 1.65f) - 7.0f) * inv222);
            float gg = fast_pow068_255(((fl + (fg - fl) * 1.65f) - 7.0f) * inv222);
            float gb = fast_pow068_255(((fl + (fb - fl) * 1.65f) - 7.0f) * inv222);

            float mx = fmaxf(gr, fmaxf(gg, gb));
            if (mx < 6.0f) {
                sb_append(&sb, "\xe2\xa0\x80", 3);
            } else {
                uint8_t ur = (uint8_t)(int)fminf(fmaxf(gr, 16.0f), 255.0f);
                uint8_t ug = (uint8_t)(int)fminf(fmaxf(gg, 16.0f), 255.0f);
                uint8_t ub = (uint8_t)(int)fminf(fmaxf(gb, 16.0f), 255.0f);
                if (!has_last || ur != lr || ug != lg || ub != lb) {
                    sb_append_fg(&sb, ur, ug, ub);
                    lr = ur; lg = ug; lb = ub;
                    has_last = true;
                }
                sb_append(&sb, "\xe2\xa3\xbf", 3);
            }
        }
        if (has_last) sb_append(&sb, "\x1b[0m", 4);
        sb_putc(&sb, '\n');
    }

    free(im_sub);
    free(sub_fine);
    free(sub_sharp);
    free(im_cell);
    free(cell_fine);
    free(cell_sharp);
    return sb;
}

static strbuf_t render_heart_ansi(const rgb_image_t *clean, int cols, double cell_wh) {
    static const char *const sym_utf8[5] = {
        "\xc2\xb7",
        "\xe2\x80\xa2",
        "\xe2\x96\xbe",
        "\xe2\x99\xa5",
        "+",
    };
    static const size_t sym_len[5] = { 2, 3, 3, 3, 1 };

    int rows = calc_rows(cols, clean->width, clean->height, cell_wh);
    size_t npix = (size_t)cols * (size_t)rows;

    uint8_t *im_sub = resize_lanczos3_rgb(clean, cols, rows);
    uint8_t *im_fine = malloc(npix * 3u);
    uint8_t *im_sharp = malloc(npix * 3u);
    unsharp_mask_rgb(im_sub, im_fine, cols, rows, 1.2f, 185, 1);
    unsharp_mask_rgb(im_fine, im_sharp, cols, rows, 3.0f, 70, 2);

    strbuf_t sb = { 0 };
    sb_reserve(&sb, npix * 24u + (size_t)rows * 8u);
    const float inv_lum_span = 1.0f / (0.68f - 0.042f);
    const float inv235 = 1.0f / 235.0f;

    for (int r = 0; r < rows; r++) {
        bool has_last = false;
        uint8_t lr = 0, lg = 0, lb = 0;
        for (int c = 0; c < cols; c++) {
            size_t o = ((size_t)r * (size_t)cols + (size_t)c) * 3u;
            float rs = (float)im_sharp[o + 0];
            float gs = (float)im_sharp[o + 1];
            float bs = (float)im_sharp[o + 2];

            float lum = (0.299f * rs + 0.587f * gs + 0.114f * bs) / 255.0f;
            float ln = (lum - 0.042f) * inv_lum_span;
            if (ln < 0.0f) ln = 0.0f;
            else if (ln > 1.0f) ln = 1.0f;

            int si = 4;
            if (ln < 0.065f) si = 0;
            else if (ln < 0.165f) si = 1;
            else if (ln < 0.295f) si = 2;
            else if (ln < 0.855f) si = 3;

            float fr = 0.5f * ((float)im_sub[o + 0] + rs);
            float fg = 0.5f * ((float)im_sub[o + 1] + gs);
            float fb = 0.5f * ((float)im_sub[o + 2] + bs);
            float fl = 0.299f * fr + 0.587f * fg + 0.114f * fb;

            float gr = fast_pow068_255((fl + (fr - fl) * 1.60f) * inv235);
            float gg = fast_pow068_255((fl + (fg - fl) * 1.60f) * inv235);
            float gb = fast_pow068_255((fl + (fb - fl) * 1.60f) * inv235);

            uint8_t ur = (uint8_t)(int)fminf(fmaxf(gr, 28.0f), 255.0f);
            uint8_t ug = (uint8_t)(int)fminf(fmaxf(gg, 28.0f), 255.0f);
            uint8_t ub = (uint8_t)(int)fminf(fmaxf(gb, 28.0f), 255.0f);
            if (!has_last || ur != lr || ug != lg || ub != lb) {
                sb_append_fg(&sb, ur, ug, ub);
                lr = ur; lg = ug; lb = ub;
                has_last = true;
            }
            sb_append(&sb, sym_utf8[si], sym_len[si]);
        }
        if (has_last) sb_append(&sb, "\x1b[0m", 4);
        sb_putc(&sb, '\n');
    }

    free(im_sub);
    free(im_fine);
    free(im_sharp);
    return sb;
}


static void query_tty_geometry(int *out_cols, int *out_rows, double *out_cell_wh) {
    bool stdout_tty = isatty(STDOUT_FILENO) != 0;
    const int fds[3] = { STDOUT_FILENO, STDIN_FILENO, STDERR_FILENO };
    for (int i = 0; i < 3; i++) {
        if (!isatty(fds[i])) continue;
        struct winsize ws;
        memset(&ws, 0, sizeof(ws));
        if (ioctl(fds[i], TIOCGWINSZ, &ws) == 0 && ws.ws_col > 0 && ws.ws_row > 0) {
            *out_cols = ws.ws_col;
            *out_rows = ws.ws_row;
            if (stdout_tty && fds[i] == STDOUT_FILENO && ws.ws_xpixel > 0 && ws.ws_ypixel > 0) {
                double cw = (double)ws.ws_xpixel / (double)ws.ws_col;
                double ch = (double)ws.ws_ypixel / (double)ws.ws_row;
                double ratio = cw / ch;
                if (ratio < 0.25) ratio = 0.25;
                if (ratio > 0.85) ratio = 0.85;
                *out_cell_wh = ratio;
            } else {
                *out_cell_wh = DEFAULT_CELL_WH_RATIO;
            }
            return;
        }
    }
    const char *env_cols = getenv("COLUMNS");
    int cols = (env_cols && atoi(env_cols) > 0) ? atoi(env_cols) : NATIVE_LATTICE_COLS;
    *out_cols = cols;
    *out_rows = 76;
    *out_cell_wh = DEFAULT_CELL_WH_RATIO;
}

static void resolve_default_image(char *buf, size_t size) {
    char exe[PATH_MAX];
    ssize_t n = readlink("/proc/self/exe", exe, sizeof(exe) - 1);
    if (n > 0) {
        exe[n] = '\0';
        char *slash = strrchr(exe, '/');
        if (slash) {
            *slash = '\0';
            snprintf(buf, size, "%s/neon_clean.png", exe);
            if (access(buf, R_OK) == 0) return;
        }
    }
    buf[0] = 0;
}

static int aurora(rgb_image_t *image) {
    image->width = 768;
    image->height = 512;
    image->rgb = malloc((size_t)image->width * image->height * 3);
    if (!image->rgb) return -1;
    uint8_t *pixel = image->rgb;
    for (int y = 0; y < image->height; y++) {
        for (int x = 0; x < image->width; x++) {
            double band = y - 248 - 80 * sin(x / 130.) - 32 * cos(x / 55.);
            double glow = exp(-fabs(band) / 55.);
            double wave = (1 + sin(x / 74. + y / 90.)) / 2;
            *pixel++ = (uint8_t)((22 + 205 * wave) * glow + 4);
            *pixel++ = (uint8_t)((226 - 148 * wave) * glow + 5);
            *pixel++ = (uint8_t)(246 * glow + 9);
        }
    }
    return 0;
}

static void print_usage(FILE *out) {
    fprintf(out,
        "Usage: neon-dotart [OPTIONS]\n"
        "Render images as high-resolution dot art.\n\n"
        "Options:\n"
        "  -m, --mode {braille,heart,mono}  Render mode (default: braille)\n"
        "  --mono                           Pure Unicode monochrome braille\n"
        "  -w, --cols, --width N            Output width in terminal columns\n"
        "  -n, --native                     Use a fixed width (171 cols)\n"
        "  -a, --cell-aspect RATIO          Override cell width/height ratio\n"
        "  -i, --image PATH                 Source image path\n"
        "  --ansi                           Force legacy 24-bit ANSI output\n"
        "  --force-native                   Force Luma native RGB APC stream output\n"
        "  -h, --help                       Show this help\n");
}

int main(int argc, char **argv) {
    signal(SIGPIPE, SIG_IGN);
    init_luts();

    const char *mode_str = "braille";
    bool mono_flag = false;
    int req_cols = -1;
    bool native_width = false;
    double cell_aspect = 0.0;
    const char *image_path = NULL;
    bool force_ansi = false;
    bool force_native = false;

    for (int i = 1; i < argc; i++) {
        const char *arg = argv[i];
        if (strcmp(arg, "-h") == 0 || strcmp(arg, "--help") == 0) {
            print_usage(stdout);
            return 0;
        } else if (strcmp(arg, "-m") == 0 || strcmp(arg, "--mode") == 0 || strncmp(arg, "--mode=", 7) == 0) {
            const char *val = (arg[0] == '-' && arg[1] == '-' && arg[6] == '=')
                              ? (arg + 7)
                              : ((i + 1 < argc) ? argv[++i] : NULL);
            if (!val || (strcmp(val, "braille") != 0 && strcmp(val, "heart") != 0 && strcmp(val, "mono") != 0)) {
                fprintf(stderr, "neon-dotart: --mode must be braille, heart, or mono\n");
                return 2;
            }
            mode_str = val;
        } else if (strcmp(arg, "--mono") == 0) {
            mono_flag = true;
        } else if (strcmp(arg, "-w") == 0 || strcmp(arg, "--cols") == 0 || strcmp(arg, "--width") == 0 ||
                   strncmp(arg, "--cols=", 7) == 0 || strncmp(arg, "--width=", 8) == 0) {
            const char *val = NULL;
            if (strncmp(arg, "--cols=", 7) == 0) val = arg + 7;
            else if (strncmp(arg, "--width=", 8) == 0) val = arg + 8;
            else if (i + 1 < argc) val = argv[++i];
            if (!val || !*val) {
                fprintf(stderr, "neon-dotart: --cols requires an integer\n");
                return 2;
            }
            char *end = NULL;
            long v = strtol(val, &end, 10);
            if (!end || *end != '\0' || v < 1 || v > INT_MAX) {
                fprintf(stderr, "neon-dotart: Output width must be >= 1 column\n");
                return 2;
            }
            req_cols = (int)v;
        } else if (strcmp(arg, "-n") == 0 || strcmp(arg, "--native") == 0) {
            native_width = true;
        } else if (strcmp(arg, "-a") == 0 || strcmp(arg, "--cell-aspect") == 0 || strncmp(arg, "--cell-aspect=", 14) == 0) {
            const char *val = (strncmp(arg, "--cell-aspect=", 14) == 0)
                              ? (arg + 14)
                              : ((i + 1 < argc) ? argv[++i] : NULL);
            if (!val || !*val) {
                fprintf(stderr, "neon-dotart: --cell-aspect requires a float\n");
                return 2;
            }
            char *end = NULL;
            cell_aspect = strtod(val, &end);
            if (!end || *end != '\0' || !isfinite(cell_aspect)) {
                fprintf(stderr, "neon-dotart: invalid --cell-aspect '%s'\n", val);
                return 2;
            }
        } else if (strcmp(arg, "-i") == 0 || strcmp(arg, "--image") == 0 || strncmp(arg, "--image=", 8) == 0) {
            const char *val = (strncmp(arg, "--image=", 8) == 0)
                              ? (arg + 8)
                              : ((i + 1 < argc) ? argv[++i] : NULL);
            if (!val || !*val) {
                fprintf(stderr, "neon-dotart: --image requires a path\n");
                return 2;
            }
            image_path = val;
        } else if (strcmp(arg, "--ansi") == 0) {
            force_ansi = true;
        } else if (strcmp(arg, "--force-native") == 0) {
            force_native = true;
        } else {
            fprintf(stderr, "neon-dotart: unrecognized option '%s'\n", arg);
            return 2;
        }
    }

    if (force_ansi && force_native) {
        fprintf(stderr, "neon-dotart: --ansi and --force-native are mutually exclusive\n");
        return 2;
    }

    const char *mode = mono_flag ? "mono" : mode_str;
    if (strcmp(mode, "mono") == 0 && force_native) {
        fprintf(stderr, "neon-dotart: --mono / -m mono cannot be combined with --force-native\n");
        return 2;
    }

    char default_img[PATH_MAX];
    if (!image_path) {
        resolve_default_image(default_img, sizeof(default_img));
        image_path = *default_img ? default_img : NULL;
    }

    rgb_image_t clean = { 0 };
    if ((image_path ? load_image_any(image_path, &clean) : aurora(&clean)) != 0) {
        return 1;
    }

    int tty_cols = 0, tty_rows = 0;
    double tty_cell_wh = DEFAULT_CELL_WH_RATIO;
    query_tty_geometry(&tty_cols, &tty_rows, &tty_cell_wh);

    int cols;
    if (native_width) cols = NATIVE_LATTICE_COLS;
    else if (req_cols > 0) cols = req_cols;
    else cols = (tty_cols - 1 > 28) ? (tty_cols - 1) : 28;

    double cell_wh = (cell_aspect > 0.0) ? cell_aspect : tty_cell_wh;

    if (strcmp(mode, "mono") == 0) {
        strbuf_t out = render_mono_braille(&clean, cols, cell_wh);
        ld_write_all(STDOUT_FILENO, out.data, out.len);
        free(out.data);
        free(clean.rgb);
        return 0;
    }

    bool is_2x4 = (strcmp(mode, "braille") == 0);
    int rows = calc_rows(cols, clean.width, clean.height, cell_wh);
    uint64_t bpc = is_2x4 ? 24u : 8u;
    bool fits_native = (cols >= 1 && cols <= LD_MAX_DIMENSION &&
                        rows >= 1 && rows <= LD_MAX_DIMENSION &&
                        bpc * (uint64_t)cols * (uint64_t)rows <= (uint64_t)LD_MAX_RAW_BYTES);

    bool use_native = false;
    if (!force_ansi) {
        if (force_native) {
            if (!fits_native) {
                fprintf(stderr, "neon-dotart: Grid %dx%d (%s) exceeds Luma native APC protocol limits\n",
                        cols, rows, is_2x4 ? "2x4" : "1x2");
                free(clean.rgb);
                return 2;
            }
            use_native = true;
        } else if (fits_native) {
            ld_caps_t caps = ld_probe_caps_fd(STDIN_FILENO, STDOUT_FILENO, 0.15, true);
            uint32_t need = is_2x4 ? LD_LAYOUT_2X4 : LD_LAYOUT_1X2;
            if (caps.ok && (caps.layouts & need) != 0) {
                use_native = true;
            }
        }
    }

    if (use_native) {
        int out_rows = 0;
        uint8_t *payload = is_2x4
            ? render_braille_native(&clean, cols, cell_wh, &out_rows)
            : render_heart_native(&clean, cols, cell_wh, &out_rows);
        size_t payload_len = (size_t)(is_2x4 ? 24 : 8) * (size_t)cols * (size_t)out_rows;

        ld_encoder_t *enc = ld_encoder_create();
        const uint8_t *stream = NULL;
        size_t stream_len = 0;
        int rc = ld_encode_apc_raw(enc, payload, payload_len, cols, out_rows, is_2x4, 1u, &stream, &stream_len);
        if (rc == 0 && stream && stream_len > 0) {
            ld_write_all(STDOUT_FILENO, stream, stream_len);
        }
        ld_encoder_destroy(enc);
        free(payload);
        free(clean.rgb);
        return (rc == 0) ? 0 : 1;
    }

    strbuf_t out = is_2x4
        ? render_braille_ansi(&clean, cols, cell_wh)
        : render_heart_ansi(&clean, cols, cell_wh);
    ld_write_all(STDOUT_FILENO, out.data, out.len);
    free(out.data);
    free(clean.rgb);
    return 0;
}
