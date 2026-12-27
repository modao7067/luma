#include "lumadots.h"

#include <arm_neon.h>
#include <ctype.h>
#ifndef LUMADOTS_NO_DLOPEN
#include <dlfcn.h>
#endif
#include <errno.h>
#include <fcntl.h>
#include <math.h>
#include <poll.h>
#include <pthread.h>
#include <signal.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <strings.h>
#include <sys/eventfd.h>
#include <sys/ioctl.h>
#include <sys/wait.h>
#include <time.h>
#include <unistd.h>
#ifndef LUMADOTS_NO_ZLIB
#include <zlib.h>
#endif


double ld_monotonic_sec(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (double)ts.tv_sec + (double)ts.tv_nsec * 1e-9;
}

uint64_t ld_monotonic_ns(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (uint64_t)ts.tv_sec * 1000000000ULL + (uint64_t)ts.tv_nsec;
}

static void sleep_sec(double sec) {
    if (sec <= 0.0) return;
    struct timespec ts;
    ts.tv_sec = (time_t)sec;
    ts.tv_nsec = (long)((sec - (double)ts.tv_sec) * 1e9);
    if (ts.tv_nsec < 0) ts.tv_nsec = 0;
    if (ts.tv_nsec >= 1000000000L) ts.tv_nsec = 999999999L;
    while (nanosleep(&ts, &ts) == -1 && errno == EINTR) {

    }
}

int ld_write_all(int fd, const void *buf, size_t len) {
    const uint8_t *p = (const uint8_t *)buf;
    size_t off = 0;
    while (off < len) {
        ssize_t n = write(fd, p + off, len - off);
        if (n < 0) {
            if (errno == EINTR) continue;
            if (errno == EAGAIN || errno == EWOULDBLOCK) {
                struct pollfd pfd = { .fd = fd, .events = POLLOUT, .revents = 0 };
                (void)poll(&pfd, 1, 100);
                continue;
            }
            return -1;
        }
        if (n == 0) {
            errno = EPIPE;
            return -1;
        }
        off += (size_t)n;
    }
    return 0;
}

int ld_writev_all(int fd, struct iovec *iov, int iovcnt) {
    int idx = 0;
    while (idx < iovcnt) {
        while (idx < iovcnt && iov[idx].iov_len == 0) {
            idx++;
        }
        if (idx >= iovcnt) break;
        ssize_t n = writev(fd, iov + idx, iovcnt - idx);
        if (n < 0) {
            if (errno == EINTR) continue;
            if (errno == EAGAIN || errno == EWOULDBLOCK) {
                struct pollfd pfd = { .fd = fd, .events = POLLOUT, .revents = 0 };
                (void)poll(&pfd, 1, 100);
                continue;
            }
            return -1;
        }
        if (n == 0) {
            errno = EPIPE;
            return -1;
        }
        size_t rem = (size_t)n;
        while (idx < iovcnt && rem > 0) {
            if (rem >= iov[idx].iov_len) {
                rem -= iov[idx].iov_len;
                iov[idx].iov_len = 0;
                idx++;
            } else {
                iov[idx].iov_base = (uint8_t *)iov[idx].iov_base + rem;
                iov[idx].iov_len -= rem;
                rem = 0;
            }
        }
    }
    return 0;
}


static const uint8_t B64_TABLE[65] __attribute__((aligned(64))) =
    "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";

size_t ld_base64_encode_neon(char *dst, const uint8_t *src, size_t len) {
    const uint8x16x4_t tbl = {{
        vld1q_u8(B64_TABLE + 0),
        vld1q_u8(B64_TABLE + 16),
        vld1q_u8(B64_TABLE + 32),
        vld1q_u8(B64_TABLE + 48),
    }};
    const uint8x16_t mask3f = vdupq_n_u8(0x3Fu);

    size_t si = 0;
    size_t di = 0;
    for (; si + 48 <= len; si += 48, di += 64) {
        uint8x16x3_t in = vld3q_u8(src + si);
        uint8x16_t b0 = in.val[0];
        uint8x16_t b1 = in.val[1];
        uint8x16_t b2 = in.val[2];

        uint8x16_t i0 = vshrq_n_u8(b0, 2);
        uint8x16_t i1 = vandq_u8(vorrq_u8(vshlq_n_u8(b0, 4), vshrq_n_u8(b1, 4)), mask3f);
        uint8x16_t i2 = vandq_u8(vorrq_u8(vshlq_n_u8(b1, 2), vshrq_n_u8(b2, 6)), mask3f);
        uint8x16_t i3 = vandq_u8(b2, mask3f);

        uint8x16x4_t out = {{
            vqtbl4q_u8(tbl, i0),
            vqtbl4q_u8(tbl, i1),
            vqtbl4q_u8(tbl, i2),
            vqtbl4q_u8(tbl, i3),
        }};
        vst4q_u8((uint8_t *)(dst + di), out);
    }

    for (; si + 3 <= len; si += 3, di += 4) {
        uint32_t v = ((uint32_t)src[si] << 16) | ((uint32_t)src[si + 1] << 8) | src[si + 2];
        dst[di + 0] = (char)B64_TABLE[(v >> 18) & 0x3Fu];
        dst[di + 1] = (char)B64_TABLE[(v >> 12) & 0x3Fu];
        dst[di + 2] = (char)B64_TABLE[(v >> 6)  & 0x3Fu];
        dst[di + 3] = (char)B64_TABLE[v & 0x3Fu];
    }

    size_t rem = len - si;
    if (rem == 1) {
        uint32_t v = (uint32_t)src[si];
        dst[di + 0] = (char)B64_TABLE[(v >> 2) & 0x3Fu];
        dst[di + 1] = (char)B64_TABLE[(v << 4) & 0x3Fu];
        dst[di + 2] = '=';
        dst[di + 3] = '=';
        di += 4;
    } else if (rem == 2) {
        uint32_t v = ((uint32_t)src[si] << 8) | src[si + 1];
        dst[di + 0] = (char)B64_TABLE[(v >> 10) & 0x3Fu];
        dst[di + 1] = (char)B64_TABLE[(v >> 4)  & 0x3Fu];
        dst[di + 2] = (char)B64_TABLE[(v << 2)  & 0x3Fu];
        dst[di + 3] = '=';
        di += 4;
    }
    return di;
}


static uint32_t g_fh_lit[288];
static uint32_t g_fh_len[259];
static uint32_t g_fh_dist_fast[1025];
static uint8_t  g_fh_dist_code[30];
static uint8_t  g_fh_dist_ebits[30];
static uint16_t g_fh_dist_base[30];
static pthread_once_t g_fh_once = PTHREAD_ONCE_INIT;

static uint16_t fh_rev_bits(uint16_t v, int n) {
    uint16_t r = 0;
    for (int i = 0; i < n; i++) {
        r = (uint16_t)((r << 1) | (v & 1u));
        v >>= 1;
    }
    return r;
}

static inline int fh_dist_slot(uint32_t d) {
    if (d <= 4u) return (int)(d - 1u);
    uint32_t dm1 = d - 1u;
    int msb = 31 - __builtin_clz(dm1);
    return (msb << 1) + (int)((dm1 >> (msb - 1)) & 1u);
}

static void init_fast_huff_tables(void) {
    for (int i = 0; i <= 143; i++)   g_fh_lit[i] = (uint32_t)fh_rev_bits((uint16_t)(0x30 + i), 8) | (8u << 16);
    for (int i = 144; i <= 255; i++) g_fh_lit[i] = (uint32_t)fh_rev_bits((uint16_t)(0x190 + (i - 144)), 9) | (9u << 16);
    for (int i = 256; i <= 279; i++) g_fh_lit[i] = (uint32_t)fh_rev_bits((uint16_t)(i - 256), 7) | (7u << 16);
    for (int i = 280; i <= 287; i++) g_fh_lit[i] = (uint32_t)fh_rev_bits((uint16_t)(0xC0 + (i - 280)), 8) | (8u << 16);

    static const uint16_t lbase[29] = {
        3,4,5,6,7,8,9,10,11,13,15,17,19,23,27,31,35,43,51,59,67,83,99,115,131,163,195,227,258
    };
    static const uint8_t lext[29] = {
        0,0,0,0,0,0,0,0,1,1,1,1,2,2,2,2,3,3,3,3,4,4,4,4,5,5,5,5,0
    };
    for (int s = 0; s < 29; s++) {
        int hi = (s == 28) ? 258 : (lbase[s + 1] - 1);
        uint32_t sym = (uint32_t)(257 + s);
        uint32_t code = g_fh_lit[sym] & 0xFFFFu;
        uint32_t cbits = g_fh_lit[sym] >> 16;
        for (int l = lbase[s]; l <= hi; l++) {
            uint32_t eval = (uint32_t)(l - lbase[s]);
            uint32_t comb = code | (eval << cbits);
            uint32_t tbits = cbits + lext[s];
            g_fh_len[l] = comb | (tbits << 16);
        }
    }

    static const uint16_t dbase[30] = {
        1,2,3,4,5,7,9,13,17,25,33,49,65,97,129,193,257,385,513,769,
        1025,1537,2049,3073,4097,6145,8193,12289,16385,24577
    };
    static const uint8_t dext[30] = {
        0,0,0,0,1,1,2,2,3,3,4,4,5,5,6,6,7,7,8,8,9,9,10,10,11,11,12,12,13,13
    };
    for (int d = 0; d < 30; d++) {
        g_fh_dist_code[d] = (uint8_t)fh_rev_bits((uint16_t)d, 5);
        g_fh_dist_ebits[d] = dext[d];
        g_fh_dist_base[d] = dbase[d];
    }
    for (uint32_t dist = 1; dist <= 1024; dist++) {
        int slot = fh_dist_slot(dist);
        uint32_t comb = (uint32_t)g_fh_dist_code[slot] | ((dist - g_fh_dist_base[slot]) << 5);
        uint32_t tbits = 5u + g_fh_dist_ebits[slot];
        g_fh_dist_fast[dist] = comb | (tbits << 24);
    }
}

static uint32_t adler32_neon(const uint8_t *data, size_t len) {
    uint32_t s1 = 1u, s2 = 0u;
    const uint32_t MOD = 65521u;
    static const uint8_t W_INIT[16] = {16,15,14,13,12,11,10,9,8,7,6,5,4,3,2,1};
    const uint8x16_t vw = vld1q_u8(W_INIT);
    const uint16x8_t vw_lo = vmovl_u8(vget_low_u8(vw));
    const uint16x8_t vw_hi = vmovl_u8(vget_high_u8(vw));

    while (len > 0) {
        size_t blk = len > 5552u ? 5552u : len;
        size_t i = 0;
        if (blk >= 16u) {
            uint32x4_t vs2_acc = vdupq_n_u32(0);
            uint32_t s1_block = 0;
            for (; i + 16u <= blk; i += 16u) {
                uint8x16_t b = vld1q_u8(data + i);
                s2 += (s1 + s1_block) * 16u;
                uint16x8_t lo = vmovl_u8(vget_low_u8(b));
                uint16x8_t hi = vmovl_u8(vget_high_u8(b));
                s1_block += vaddlvq_u16(vaddq_u16(lo, hi));
                vs2_acc = vmlal_u16(vs2_acc, vget_low_u16(lo), vget_low_u16(vw_lo));
                vs2_acc = vmlal_u16(vs2_acc, vget_high_u16(lo), vget_high_u16(vw_lo));
                vs2_acc = vmlal_u16(vs2_acc, vget_low_u16(hi), vget_low_u16(vw_hi));
                vs2_acc = vmlal_u16(vs2_acc, vget_high_u16(hi), vget_high_u16(vw_hi));
            }
            s1 += s1_block;
            s2 += vaddvq_u32(vs2_acc);
        }
        for (; i < blk; i++) {
            s1 += data[i];
            s2 += s1;
        }
        s1 %= MOD;
        s2 %= MOD;
        data += blk;
        len -= blk;
    }
    return (s2 << 16) | s1;
}

static size_t fast_zlib_compress_core(
    const uint8_t *src,
    size_t len,
    uint8_t *dst,
    size_t max_out,
    uint16_t ht[4096],
    bool compute_adler
) {
    if (max_out < 16u || len < 16u) return 0;
    memset(ht, 0, 4096u * sizeof(uint16_t));

    uint8_t *op = dst;
    uint8_t *olimit = dst + max_out - 12u;
    *op++ = 0x78u;
    *op++ = 0x01u;

    uint64_t bb = 0x03u;
    uint32_t bcnt = 3u;

    size_t i = 0;
    const size_t limit = len - 12u;
    size_t anchor = 0;
    uint32_t miss = 0;

    while (i < limit) {
        if (i - anchor >= 60000u) {
            anchor = i;
            memset(ht, 0, 4096u * sizeof(uint16_t));
        }
        uint32_t v;
        memcpy(&v, src + i, 4);
        size_t mpos = 0;
        size_t mlen = 0;


        uint32_t h = ((v * 2654435761u) >> 20) & 4095u;
        uint16_t prev_rel = ht[h];
        ht[h] = (uint16_t)(i - anchor);
        if (prev_rel != 0u || (anchor == 0u && i > 0u)) {
            size_t cand = anchor + prev_rel;
            if (cand < i && (i - cand) <= 32768u) {
                uint32_t cv;
                memcpy(&cv, src + cand, 4);
                if (cv == v) {
                    mpos = cand;
                    mlen = 4u;
                }
            }
        }
        if (mlen == 0u && i >= 3u) {
            uint32_t vp;
            memcpy(&vp, src + i - 3u, 4);
            if (((v ^ vp) & 0x00FFFFFFu) == 0u) {
                mpos = i - 3u;
                mlen = 3u;
            }
        }

        if (mlen > 0u) {
            miss = 0u;
            size_t max_l = len - i;
            if (max_l > 258u) max_l = 258u;
            const uint8_t *p1 = src + i;
            const uint8_t *p2 = src + mpos;
            while (mlen + 8u <= max_l) {
                uint64_t a, b;
                memcpy(&a, p1 + mlen, 8);
                memcpy(&b, p2 + mlen, 8);
                uint64_t diff = a ^ b;
                if (diff) {
                    mlen += (size_t)(__builtin_ctzll(diff) >> 3);
                    break;
                }
                mlen += 8u;
            }
            while (mlen < max_l && p1[mlen] == p2[mlen]) mlen++;

            uint32_t le = g_fh_len[mlen];
            bb |= (uint64_t)(le & 0xFFFFu) << bcnt;
            bcnt += (le >> 16);

            uint32_t dist = (uint32_t)(i - mpos);
            if (dist <= 1024u) {
                uint32_t de = g_fh_dist_fast[dist];
                bb |= (uint64_t)(de & 0x00FFFFFFu) << bcnt;
                bcnt += (de >> 24);
            } else {
                int ds = fh_dist_slot(dist);
                bb |= (uint64_t)g_fh_dist_code[ds] << bcnt;
                bcnt += 5u;
                bb |= (uint64_t)(dist - g_fh_dist_base[ds]) << bcnt;
                bcnt += g_fh_dist_ebits[ds];
            }
            if (bcnt >= 32u) {
                memcpy(op, &bb, 4);
                op += 4;
                bb >>= 32;
                bcnt -= 32u;
                if (op > olimit) return 0;
            }
            i += mlen;
        } else {

            size_t step = 1u + (size_t)(miss >> 5);
            if (step > 3u) step = 3u;
            if (i + step > limit) step = 1u;
            miss += (uint32_t)step;
            for (size_t k = 0; k < step; k++) {
                uint32_t e = g_fh_lit[src[i + k]];
                bb |= (uint64_t)(e & 0xFFFFu) << bcnt;
                bcnt += (e >> 16);
                if (bcnt >= 32u) {
                    memcpy(op, &bb, 4);
                    op += 4;
                    bb >>= 32;
                    bcnt -= 32u;
                    if (op > olimit) return 0;
                }
            }
            i += step;
        }
    }

    while (i < len) {
        uint32_t e = g_fh_lit[src[i++]];
        bb |= (uint64_t)(e & 0xFFFFu) << bcnt;
        bcnt += (e >> 16);
        if (bcnt >= 32u) {
            memcpy(op, &bb, 4);
            op += 4;
            bb >>= 32;
            bcnt -= 32u;
            if (op > olimit) return 0;
        }
    }


    bcnt += 7u;
    while (bcnt > 0u) {
        *op++ = (uint8_t)(bb & 0xFFu);
        bb >>= 8;
        bcnt = (bcnt >= 8u) ? (bcnt - 8u) : 0u;
    }
    if (op + 4u > dst + max_out) return 0;

    uint32_t adler = compute_adler ? adler32_neon(src, len) : 1u;
    *op++ = (uint8_t)(adler >> 24);
    *op++ = (uint8_t)(adler >> 16);
    *op++ = (uint8_t)(adler >> 8);
    *op++ = (uint8_t)(adler);
    return (size_t)(op - dst);
}


struct libdeflate_compressor;
typedef struct libdeflate_compressor *(*ldef_alloc_fn)(int level);
typedef void (*ldef_free_fn)(struct libdeflate_compressor *c);
typedef size_t (*ldef_zlib_comp_fn)(
    struct libdeflate_compressor *c,
    const void *in,
    size_t in_nbytes,
    void *out,
    size_t out_nbytes_avail
);
typedef size_t (*ldef_zlib_bound_fn)(struct libdeflate_compressor *c, size_t in_nbytes);

static pthread_once_t g_ldef_once = PTHREAD_ONCE_INIT;
static void *g_ldef_handle = NULL;
static ldef_alloc_fn g_ldef_alloc = NULL;
static ldef_free_fn g_ldef_free = NULL;
static ldef_zlib_comp_fn g_ldef_compress = NULL;
static ldef_zlib_bound_fn g_ldef_bound = NULL;

static void init_libdeflate(void) {
#ifdef LUMADOTS_NO_DLOPEN
    return;
#else
    if (getenv("LUMADOTS_NO_LIBDEFLATE") != NULL) {
        return;
    }
    void *h = dlopen("libdeflate.so.0", RTLD_LAZY | RTLD_LOCAL);
    if (!h) {
        return;
    }
    void *s_alloc = dlsym(h, "libdeflate_alloc_compressor");
    void *s_free  = dlsym(h, "libdeflate_free_compressor");
    void *s_comp  = dlsym(h, "libdeflate_zlib_compress");
    void *s_bound = dlsym(h, "libdeflate_zlib_compress_bound");
    if (!s_alloc || !s_free || !s_comp || !s_bound) {
        dlclose(h);
        return;
    }
    g_ldef_handle = h;
    memcpy(&g_ldef_alloc, &s_alloc, sizeof(g_ldef_alloc));
    memcpy(&g_ldef_free, &s_free, sizeof(g_ldef_free));
    memcpy(&g_ldef_compress, &s_comp, sizeof(g_ldef_compress));
    memcpy(&g_ldef_bound, &s_bound, sizeof(g_ldef_bound));
#endif
}

struct ld_encoder {
    struct libdeflate_compressor *ldef;
#ifndef LUMADOTS_NO_ZLIB
    z_stream zstr;
    bool zstr_ready;
#endif
    bool use_fast_zlib;

    uint16_t fh_ht[4096];
    uint8_t *comp_buf;
    size_t comp_cap;
    uint8_t *out_buf;
    size_t out_cap;
    ld_braille_state_t braille;
};

static bool ensure_buf(uint8_t **buf, size_t *cap, size_t need) {
    if (need <= *cap) {
        return true;
    }
    size_t next = (*cap == 0) ? 65536u : *cap;
    while (next < need) {
        next = next + (next >> 1) + 4096u;
    }
    uint8_t *p = (uint8_t *)realloc(*buf, next);
    if (!p) {
        return false;
    }
    *buf = p;
    *cap = next;
    return true;
}

ld_encoder_t *ld_encoder_create(void) {
    pthread_once(&g_fh_once, init_fast_huff_tables);
    pthread_once(&g_ldef_once, init_libdeflate);
    ld_encoder_t *enc = (ld_encoder_t *)calloc(1, sizeof(*enc));
    if (!enc) {
        return NULL;
    }
    enc->use_fast_zlib = (getenv("LUMADOTS_NO_FAST_ZLIB") == NULL);
    if (g_ldef_alloc) {
        enc->ldef = g_ldef_alloc(1);
    }
#ifndef LUMADOTS_NO_ZLIB
    if (!enc->ldef) {
        if (deflateInit(&enc->zstr, 1) == Z_OK) {
            enc->zstr_ready = true;
        }
    }
#endif
    return enc;
}

void ld_braille_state_reset(ld_braille_state_t *st) {
    if (!st) return;
    if (st->masks && st->masks_len > 0) {
        memset(st->masks, 0, st->masks_len);
    }
    st->masks_len = 0;
}

void ld_braille_state_destroy(ld_braille_state_t *st) {
    if (!st) return;
    free(st->masks);
    free(st->ink_buf);
    memset(st, 0, sizeof(*st));
}

void ld_encoder_reset_braille(ld_encoder_t *enc) {
    if (!enc) return;
    ld_braille_state_reset(&enc->braille);
}

void ld_encoder_destroy(ld_encoder_t *enc) {
    if (!enc) return;
    if (enc->ldef && g_ldef_free) {
        g_ldef_free(enc->ldef);
    }
#ifndef LUMADOTS_NO_ZLIB
    if (enc->zstr_ready) {
        deflateEnd(&enc->zstr);
    }
#endif
    free(enc->comp_buf);
    free(enc->out_buf);
    ld_braille_state_destroy(&enc->braille);
    free(enc);
}

bool ld_encoder_has_libdeflate(const ld_encoder_t *enc) {
    return enc && enc->ldef != NULL;
}

static size_t compress_zlib_fast(ld_encoder_t *enc, const uint8_t *src, size_t src_len, size_t max_worth) {

    if (enc->use_fast_zlib && src_len >= 32768u && max_worth >= 64u) {
        uint8_t probe_out[1536];
        const size_t stripe = 1536u;
        const size_t stripe_lim = (stripe * 93u) / 100u;
        size_t offs[3] = {
            (src_len * 2u) / 10u,
            (src_len * 5u) / 10u,
            (src_len * 8u) / 10u,
        };
        bool any_compressible = false;
        for (int s = 0; s < 3; s++) {
            if (fast_zlib_compress_core(src + offs[s], stripe, probe_out, stripe_lim, enc->fh_ht, false) > 0u) {
                any_compressible = true;
                break;
            }
        }
        if (!any_compressible) {
            return 0;
        }
        if (!ensure_buf(&enc->comp_buf, &enc->comp_cap, max_worth + 64u)) {
            return 0;
        }
        return fast_zlib_compress_core(src, src_len, enc->comp_buf, max_worth, enc->fh_ht, true);
    }

    if (enc->ldef) {
        size_t bound = g_ldef_bound(enc->ldef, src_len);
        if (!ensure_buf(&enc->comp_buf, &enc->comp_cap, bound)) {
            return 0;
        }
        return g_ldef_compress(enc->ldef, src, src_len, enc->comp_buf, bound);
    }
#ifdef LUMADOTS_NO_ZLIB
    if (enc->use_fast_zlib && src_len >= 64u && max_worth >= 24u) {
        if (!ensure_buf(&enc->comp_buf, &enc->comp_cap, max_worth + 64u)) {
            return 0;
        }
        return fast_zlib_compress_core(src, src_len, enc->comp_buf, max_worth, enc->fh_ht, true);
    }
    return 0;
#else
    if (!enc->zstr_ready) {
        return 0;
    }
    uLong bound = deflateBound(&enc->zstr, (uLong)src_len);
    if (!ensure_buf(&enc->comp_buf, &enc->comp_cap, (size_t)bound + 64u)) {
        return 0;
    }
    if (deflateReset(&enc->zstr) != Z_OK) {
        return 0;
    }
    enc->zstr.next_in = (Bytef *)src;
    enc->zstr.avail_in = (uInt)src_len;
    enc->zstr.next_out = enc->comp_buf;
    enc->zstr.avail_out = (uInt)enc->comp_cap;
    int rc = deflate(&enc->zstr, Z_FINISH);
    if (rc != Z_STREAM_END) {
        return 0;
    }
    return (size_t)enc->zstr.total_out;
#endif
}

static inline char *append_u32(char *p, uint32_t v) {
    char tmp[16];
    int n = 0;
    do {
        tmp[n++] = (char)('0' + (v % 10u));
        v /= 10u;
    } while (v > 0);
    while (n > 0) {
        *p++ = tmp[--n];
    }
    return p;
}

static inline char *append_str(char *p, const char *s, size_t len) {
    memcpy(p, s, len);
    return p + len;
}

#define APPEND_LIT(p, lit) append_str((p), (lit), sizeof(lit) - 1u)


static int encode_frame_at(
    ld_encoder_t *enc,
    size_t start,
    char action,
    const uint8_t *payload,
    size_t payload_len,
    const ld_frame_opts_t *opts,
    size_t *out_len
) {
    if (!enc || !payload || !opts || !out_len) {
        return -1;
    }
    if (!ld_validate_grid(opts->cols, opts->rows, opts->mode)) {
        return -1;
    }
    const bool is_2x4 = (opts->mode == LD_MODE_2X4 || opts->mode == LD_MODE_BRAILLE);
    size_t expected = (size_t)(is_2x4 ? 24u : 8u) *
                      (size_t)opts->cols * (size_t)opts->rows;
    if (payload_len != expected) {
        return -1;
    }

    const uint8_t *send_src = payload;
    size_t send_len = payload_len;
    bool used_zlib = false;
    bool fallback_z0 = false;

    if (opts->use_zlib) {
        size_t max_worth = (size_t)floor((double)payload_len * LD_ZLIB_WORTH_RATIO);
        size_t comp_len = compress_zlib_fast(enc, payload, payload_len, max_worth);
        if (comp_len > 0 && comp_len <= max_worth) {
            send_src = enc->comp_buf;
            send_len = comp_len;
            used_zlib = true;
        } else {
            fallback_z0 = true;
        }
    }


    size_t num_chunks = (send_len + LD_APC_CHUNK_BYTES - 1u) / LD_APC_CHUNK_BYTES;
    if (num_chunks == 0) num_chunks = 1;
    size_t prefix_bound = 0;
    if (opts->emit_prefix && opts->first) {
        if (opts->alt_screen) {
            prefix_bound = 64u;
        } else if (opts->term_cols > 0) {
            prefix_bound = 64u + (size_t)opts->rows * ((size_t)opts->term_cols + 32u);
        }
    }
    size_t b64_bound = ((send_len + 2u) / 3u) * 4u + num_chunks * 4u;
    size_t total_bound = start + prefix_bound + b64_bound + num_chunks * 128u + 128u;
    if (!ensure_buf(&enc->out_buf, &enc->out_cap, total_bound)) {
        return -1;
    }

    char *p = (char *)enc->out_buf + start;


    if (opts->emit_prefix && opts->first) {
        if (opts->alt_screen) {
            int left_col = (opts->term_cols > opts->cols ? (opts->term_cols - opts->cols) / 2 : 0) + 1;
            int top_row = (opts->term_rows > opts->rows ? (opts->term_rows - opts->rows) / 2 : 0) + 1;
            p = APPEND_LIT(p, "\x1b[48;2;0;0;0m\x1b[2J\x1b[");
            p = append_u32(p, (uint32_t)top_row);
            *p++ = ';';
            p = append_u32(p, (uint32_t)left_col);
            *p++ = 'H';
        } else if (opts->term_cols > 0) {
            int left_pad = opts->term_cols > opts->cols ? (opts->term_cols - opts->cols) / 2 : 0;
            *p++ = '\r';
            for (int r = 0; r < opts->rows; r++) {
                p = APPEND_LIT(p, "\x1b[48;2;0;0;0m");
                memset(p, ' ', (size_t)opts->term_cols);
                p += opts->term_cols;
                p = APPEND_LIT(p, "\x1b[0m\r\n");
            }
            p = APPEND_LIT(p, "\x1b[");
            p = append_u32(p, (uint32_t)opts->rows);
            p = APPEND_LIT(p, "A\x1b[");
            p = append_u32(p, (uint32_t)(left_pad + 1));
            *p++ = 'G';
        }
    }

    const uint32_t block_id = opts->block_id ? opts->block_id : 1u;
    const char *layout = is_2x4 ? "2x4" : "1x2";
    uint32_t seq = 0;

    for (size_t off = 0; off < send_len; off += LD_APC_CHUNK_BYTES, seq++) {
        size_t chunk_len = send_len - off;
        if (chunk_len > LD_APC_CHUNK_BYTES) {
            chunk_len = LD_APC_CHUNK_BYTES;
        }
        int more = (off + chunk_len < send_len) ? 1 : 0;

        if (seq == 0) {
            p = APPEND_LIT(p, "\x1b_Lv=1,a=");
            *p++ = action;
            p = APPEND_LIT(p, ",i=");
            p = append_u32(p, block_id);
            p = APPEND_LIT(p, ",c=");
            p = append_u32(p, (uint32_t)opts->cols);
            p = APPEND_LIT(p, ",r=");
            p = append_u32(p, (uint32_t)opts->rows);
            p = APPEND_LIT(p, ",l=");
            p = append_str(p, layout, 3);
            p = APPEND_LIT(p, ",n=0,t=");
            p = append_u32(p, (uint32_t)payload_len);

            if (used_zlib) {
                p = APPEND_LIT(p, ",z=1");
            } else if (fallback_z0) {
                p = APPEND_LIT(p, ",z=0");
            }
            if (opts->first && opts->no_cursor_move) {
                p = APPEND_LIT(p, ",C=1");
            }
            if (opts->first) {
                if (opts->bg_scale > 0) {
                    int b = opts->bg_scale > 64 ? 64 : opts->bg_scale;
                    p = APPEND_LIT(p, ",b=");
                    p = append_u32(p, (uint32_t)b);
                }
                if (is_2x4 && opts->dot_radius_pct > 0) {
                    int d = opts->dot_radius_pct;
                    if (d < 20) d = 20;
                    if (d > 50) d = 50;
                    p = APPEND_LIT(p, ",d=");
                    p = append_u32(p, (uint32_t)d);
                }
                if (opts->hdr_peak > 0) {
                    p = APPEND_LIT(p, ",h=");
                    p = append_u32(p, (uint32_t)opts->hdr_peak);
                }
                if (opts->effects > 0) {
                    p = APPEND_LIT(p, ",e=");
                    p = append_u32(p, opts->effects);
                }
            } else if (opts->emit_style_on_update) {
                int b = opts->bg_scale < 0 ? 0 : (opts->bg_scale > 64 ? 64 : opts->bg_scale);
                int d = opts->dot_radius_pct;
                if (d < 20) d = 20;
                if (d > 50) d = 50;
                p = APPEND_LIT(p, ",b=");
                p = append_u32(p, (uint32_t)b);
                if (is_2x4) {
                    p = APPEND_LIT(p, ",d=");
                    p = append_u32(p, (uint32_t)d);
                }
                if (opts->emit_hdr_on_update) {
                    int h = opts->hdr_peak < 0 ? 0 : opts->hdr_peak;
                    p = APPEND_LIT(p, ",h=");
                    p = append_u32(p, (uint32_t)h);
                }
            }
            p = APPEND_LIT(p, ",m=");
            *p++ = more ? '1' : '0';
            *p++ = ';';
        } else {
            p = APPEND_LIT(p, "\x1b_Lv=1,a=");
            *p++ = action;
            p = APPEND_LIT(p, ",i=");
            p = append_u32(p, block_id);
            p = APPEND_LIT(p, ",n=");
            p = append_u32(p, seq);
            p = APPEND_LIT(p, ",m=");
            *p++ = more ? '1' : '0';
            *p++ = ';';
        }

        p += ld_base64_encode_neon(p, send_src + off, chunk_len);
        *p++ = '\x1b';
        *p++ = '\\';
    }

    *out_len = (size_t)(p - (char *)enc->out_buf);
    return 0;
}

int ld_encode_luma_frame(
    ld_encoder_t *enc,
    const uint8_t *payload,
    size_t payload_len,
    const ld_frame_opts_t *opts,
    const uint8_t **out_data,
    size_t *out_len
) {
    if (!opts || !out_data) {
        return -1;
    }
    int rc = encode_frame_at(enc, 0, opts->first ? 't' : 'f', payload, payload_len, opts, out_len);
    if (rc == 0) {
        *out_data = enc->out_buf;
    }
    return rc;
}


static const uint8_t BRAILLE_BITS[8] = {1u, 8u, 2u, 16u, 4u, 32u, 64u, 128u};
static const uint8_t BRAILLE_ROW_BIT_L[4] = {1u, 2u, 4u, 64u};
static const uint8_t BRAILLE_ROW_BIT_R[4] = {8u, 16u, 32u, 128u};


#define BRAILLE_ON  (12u * 256u)
#define BRAILLE_OFF (8u * 256u)

static inline uint8_t braille_mask_scalar(const uint8_t *cell, size_t stride, uint8_t previous) {
    uint8_t mask = 0;
    for (int dot = 0; dot < 8; dot++) {
        const uint8_t *px = cell + (size_t)(dot >> 1) * stride + (size_t)(dot & 1) * 3u;
        uint32_t light = 77u * px[0] + 150u * px[1] + 29u * px[2];
        if (light >= ((previous & BRAILLE_BITS[dot]) ? BRAILLE_OFF : BRAILLE_ON)) {
            mask |= BRAILLE_BITS[dot];
        }
    }
    return mask;
}

static inline char *append_braille(char *p, uint8_t mask) {
    *p++ = '\xe2';
    *p++ = (char)(0xa0u | (mask >> 6));
    *p++ = (char)(0x80u | (mask & 0x3fu));
    return p;
}

typedef struct {
    bool absolute;
    int top;
    int left;
    int row;
} braille_cursor_t;

static char *braille_goto(char *p, braille_cursor_t *cur, int row, int col) {
    p = APPEND_LIT(p, "\x1b[");
    if (cur->absolute) {
        p = append_u32(p, (uint32_t)(cur->top + row));
        *p++ = ';';
        p = append_u32(p, (uint32_t)(cur->left + col));
        *p++ = 'H';
        return p;
    }
    if (row != cur->row) {
        p = append_u32(p, (uint32_t)abs(row - cur->row));
        *p++ = row > cur->row ? 'B' : 'A';
        p = APPEND_LIT(p, "\x1b[");
        cur->row = row;
    }
    p = append_u32(p, (uint32_t)(cur->left + col));
    *p++ = 'G';
    return p;
}

static int encode_braille_ansi(
    ld_encoder_t *enc,
    const uint8_t *rgb,
    const ld_frame_opts_t *opts,
    size_t *out_len
) {
    const int cols = opts->cols, rows = opts->rows;
    const bool curtains = opts->term_cols > 0;
    const int left_pad = opts->term_cols > cols ? (opts->term_cols - cols) / 2 : 0;
    const int right_pad = opts->term_cols > cols + left_pad ? opts->term_cols - cols - left_pad : 0;
    const size_t stride = (size_t)cols * 6u;
    size_t bound = 64u + (size_t)rows * ((size_t)cols * 24u + (size_t)(left_pad + right_pad) + 32u);
    if (!ensure_buf(&enc->out_buf, &enc->out_cap, bound)) return -1;

    char *p = (char *)enc->out_buf;
    if (opts->alt_screen) {
        if (opts->first) p = APPEND_LIT(p, "\x1b[48;2;0;0;0m\x1b[2J");
        p = APPEND_LIT(p, "\x1b[");
        p = append_u32(p, (uint32_t)((opts->term_rows > rows ? (opts->term_rows - rows) / 2 : 0) + 1));
        p = APPEND_LIT(p, ";1H");
    } else if (opts->first) {
        *p++ = '\r';
    } else {
        p = APPEND_LIT(p, "\x1b[");
        p = append_u32(p, (uint32_t)rows);
        p = APPEND_LIT(p, "A\r");
    }

    const uint8x8_t v77 = vdup_n_u8(77u);
    const uint8x8_t v150 = vdup_n_u8(150u);
    const uint8x8_t v29 = vdup_n_u8(29u);
    const uint16x8_t v_on = vdupq_n_u16((uint16_t)BRAILLE_ON);
    const uint16x8_t v_off = vdupq_n_u16((uint16_t)BRAILLE_OFF);
    const uint8x16_t v_one = vdupq_n_u8(1u);

    for (int r = 0; r < rows; r++) {
        if (curtains) {
            p = APPEND_LIT(p, "\x1b[48;2;0;0;0m");
            if (left_pad > 0) {
                memset(p, ' ', (size_t)left_pad);
                p += left_pad;
            }
        }
        int previous = -1;
        uint8_t *held_row = enc->braille.masks + (size_t)r * (size_t)cols;
        const uint8_t *band = rgb + (size_t)r * 4u * stride;

        int c = 0;
        for (; c + 8 <= cols; c += 8) {
            uint8x8_t prev8 = vld1_u8(held_row + c);
            uint8x8_t mask8 = vdup_n_u8(0);
            uint16x8_t sum_r = vdupq_n_u16(0);
            uint16x8_t sum_g = vdupq_n_u16(0);
            uint16x8_t sum_b = vdupq_n_u16(0);
            uint16x8_t lit_cnt = vdupq_n_u16(0);

            for (int dy = 0; dy < 4; dy++) {
                const uint8_t *src = band + (size_t)dy * stride + (size_t)c * 6u;
                uint8x16x3_t px = vld3q_u8(src);

                uint16x8_t lum_lo = vmull_u8(vget_low_u8(px.val[0]), v77);
                lum_lo = vmlal_u8(lum_lo, vget_low_u8(px.val[1]), v150);
                lum_lo = vmlal_u8(lum_lo, vget_low_u8(px.val[2]), v29);
                uint16x8_t lum_hi = vmull_u8(vget_high_u8(px.val[0]), v77);
                lum_hi = vmlal_u8(lum_hi, vget_high_u8(px.val[1]), v150);
                lum_hi = vmlal_u8(lum_hi, vget_high_u8(px.val[2]), v29);

                uint16x8_t lum_L = vuzp1q_u16(lum_lo, lum_hi);
                uint16x8_t lum_R = vuzp2q_u16(lum_lo, lum_hi);

                uint16x8_t prev_L = vreinterpretq_u16_s16(
                    vmovl_s8(vreinterpret_s8_u8(vtst_u8(prev8, vdup_n_u8(BRAILLE_ROW_BIT_L[dy]))))
                );
                uint16x8_t prev_R = vreinterpretq_u16_s16(
                    vmovl_s8(vreinterpret_s8_u8(vtst_u8(prev8, vdup_n_u8(BRAILLE_ROW_BIT_R[dy]))))
                );
                uint8x8_t lit_L8 = vmovn_u16(vcgeq_u16(lum_L, vbslq_u16(prev_L, v_off, v_on)));
                uint8x8_t lit_R8 = vmovn_u16(vcgeq_u16(lum_R, vbslq_u16(prev_R, v_off, v_on)));

                mask8 = vorr_u8(mask8, vand_u8(lit_L8, vdup_n_u8(BRAILLE_ROW_BIT_L[dy])));
                mask8 = vorr_u8(mask8, vand_u8(lit_R8, vdup_n_u8(BRAILLE_ROW_BIT_R[dy])));

                uint8x16_t lit_px = vcombine_u8(vzip1_u8(lit_L8, lit_R8), vzip2_u8(lit_L8, lit_R8));
                sum_r = vpadalq_u8(sum_r, vandq_u8(px.val[0], lit_px));
                sum_g = vpadalq_u8(sum_g, vandq_u8(px.val[1], lit_px));
                sum_b = vpadalq_u8(sum_b, vandq_u8(px.val[2], lit_px));
                lit_cnt = vpadalq_u8(lit_cnt, vandq_u8(lit_px, v_one));
            }

            vst1_u8(held_row + c, mask8);
            uint8_t nm[8];
            uint16_t sr[8], sg[8], sb[8], lc[8];
            vst1_u8(nm, mask8);
            vst1q_u16(sr, sum_r);
            vst1q_u16(sg, sum_g);
            vst1q_u16(sb, sum_b);
            vst1q_u16(lc, lit_cnt);

            for (int k = 0; k < 8; k++) {
                uint8_t mask = nm[k];
                if (mask) {
                    uint32_t lit = lc[k];
                    uint32_t half = lit >> 1;
                    uint32_t cr = (sr[k] + half) / lit;
                    uint32_t cg = (sg[k] + half) / lit;
                    uint32_t cb = (sb[k] + half) / lit;
                    int key = (int)((cr << 16) | (cg << 8) | cb);
                    if (key != previous) {
                        p = APPEND_LIT(p, "\x1b[38;2;");
                        p = append_u32(p, cr);
                        *p++ = ';';
                        p = append_u32(p, cg);
                        *p++ = ';';
                        p = append_u32(p, cb);
                        *p++ = 'm';
                        previous = key;
                    }
                }
                p = append_braille(p, mask);
            }
        }
        for (; c < cols; c++) {
            const uint8_t *cell = band + (size_t)c * 6u;
            uint8_t mask = held_row[c] = braille_mask_scalar(cell, stride, held_row[c]);
            if (mask) {
                uint32_t sum[3] = {0, 0, 0}, lit = 0;
                for (int dot = 0; dot < 8; dot++) {
                    if (!(mask & BRAILLE_BITS[dot])) continue;
                    const uint8_t *px = cell + (size_t)(dot >> 1) * stride + (size_t)(dot & 1) * 3u;
                    sum[0] += px[0];
                    sum[1] += px[1];
                    sum[2] += px[2];
                    lit++;
                }
                for (int k = 0; k < 3; k++) sum[k] = (sum[k] + lit / 2u) / lit;
                int key = (int)((sum[0] << 16) | (sum[1] << 8) | sum[2]);
                if (key != previous) {
                    p = APPEND_LIT(p, "\x1b[38;2;");
                    p = append_u32(p, sum[0]);
                    *p++ = ';';
                    p = append_u32(p, sum[1]);
                    *p++ = ';';
                    p = append_u32(p, sum[2]);
                    *p++ = 'm';
                    previous = key;
                }
            }
            p = append_braille(p, mask);
        }
        if (curtains) {
            if (right_pad > 0) {
                memset(p, ' ', (size_t)right_pad);
                p += right_pad;
            }
            p = APPEND_LIT(p, "\x1b[0m");
        } else {
            p = APPEND_LIT(p, "\x1b[39m");
        }
        if (opts->alt_screen) {
            if (r + 1 < rows) p = APPEND_LIT(p, "\r\n");
        } else {
            *p++ = '\n';
        }
    }
    *out_len = (size_t)(p - (char *)enc->out_buf);
    return 0;
}

int ld_encode_braille_frame(
    ld_encoder_t *enc,
    const uint8_t *rgb,
    size_t rgb_len,
    const ld_frame_opts_t *opts,
    bool ink,
    const uint8_t **out_data,
    size_t *out_len
) {
    if (!enc || !rgb || !opts || !out_data || !out_len ||
        !ld_validate_grid(opts->cols, opts->rows, LD_MODE_2X4)) {
        return -1;
    }
    const int cols = opts->cols, rows = opts->rows;
    const size_t cells = (size_t)cols * (size_t)rows;
    if (rgb_len != cells * 24u || !ensure_buf(&enc->braille.masks, &enc->braille.masks_cap, cells)) {
        return -1;
    }
    const bool first = opts->first || enc->braille.masks_len != cells;
    if (first) {
        memset(enc->braille.masks, 0, cells);
        enc->braille.masks_len = cells;
    }
    if (!ink) {
        int rc = encode_braille_ansi(enc, rgb, opts, out_len);
        if (rc == 0) *out_data = enc->out_buf;
        return rc;
    }

    const int term_cols = opts->term_cols > 0 ? opts->term_cols : 0;
    size_t bound = 512u + (size_t)rows * (size_t)(term_cols + 64) +
                   cells * 3u + (cells / 8u + (size_t)rows) * 32u;
    if (!ensure_buf(&enc->out_buf, &enc->out_cap, bound) ||
        !ensure_buf(&enc->braille.ink_buf, &enc->braille.ink_cap, rgb_len)) {
        return -1;
    }
    char *p = (char *)enc->out_buf;
    braille_cursor_t cur = {
        .absolute = opts->alt_screen,
        .top = (opts->term_rows > rows ? (opts->term_rows - rows) / 2 : 0) + 1,
        .left = (term_cols > cols ? (term_cols - cols) / 2 : 0) + 1,
        .row = rows,
    };
    if (opts->first) {
        if (opts->alt_screen) {
            p = APPEND_LIT(p, "\x1b[48;2;0;0;0m\x1b[2J");
        } else {
            *p++ = '\r';
            for (int r = 0; r < rows; r++) {
                p = APPEND_LIT(p, "\x1b[48;2;0;0;0m");
                if (term_cols > 0) {
                    memset(p, ' ', (size_t)term_cols);
                    p += term_cols;
                }
                p = APPEND_LIT(p, "\x1b[0m\r\n");
            }
        }
    }

    const size_t stride = (size_t)cols * 6u;
    const uint8x8_t v77 = vdup_n_u8(77u);
    const uint8x8_t v150 = vdup_n_u8(150u);
    const uint8x8_t v29 = vdup_n_u8(29u);
    const uint16x8_t v_on = vdupq_n_u16((uint16_t)BRAILLE_ON);
    const uint16x8_t v_off = vdupq_n_u16((uint16_t)BRAILLE_OFF);

    bool printing = false;
    for (int r = 0; r < rows; r++) {
        uint8_t *held = enc->braille.masks + (size_t)r * (size_t)cols;
        const uint8_t *src_band = rgb + (size_t)r * 4u * stride;
        uint8_t *dst_band = enc->braille.ink_buf + (size_t)r * 4u * stride;
        int next = 0;
        bool open = false;

        int c = 0;
        for (; c + 8 <= cols; c += 8) {
            uint8x8_t prev8 = vld1_u8(held + c);
            uint8x8_t mask8 = vdup_n_u8(0);
            for (int dy = 0; dy < 4; dy++) {
                const uint8_t *src = src_band + (size_t)dy * stride + (size_t)c * 6u;
                uint8_t *dst = dst_band + (size_t)dy * stride + (size_t)c * 6u;
                uint8x16x3_t px = vld3q_u8(src);

                uint16x8_t lum_lo = vmull_u8(vget_low_u8(px.val[0]), v77);
                lum_lo = vmlal_u8(lum_lo, vget_low_u8(px.val[1]), v150);
                lum_lo = vmlal_u8(lum_lo, vget_low_u8(px.val[2]), v29);
                uint16x8_t lum_hi = vmull_u8(vget_high_u8(px.val[0]), v77);
                lum_hi = vmlal_u8(lum_hi, vget_high_u8(px.val[1]), v150);
                lum_hi = vmlal_u8(lum_hi, vget_high_u8(px.val[2]), v29);

                uint16x8_t lum_L = vuzp1q_u16(lum_lo, lum_hi);
                uint16x8_t lum_R = vuzp2q_u16(lum_lo, lum_hi);

                uint16x8_t prev_L = vreinterpretq_u16_s16(
                    vmovl_s8(vreinterpret_s8_u8(vtst_u8(prev8, vdup_n_u8(BRAILLE_ROW_BIT_L[dy]))))
                );
                uint16x8_t prev_R = vreinterpretq_u16_s16(
                    vmovl_s8(vreinterpret_s8_u8(vtst_u8(prev8, vdup_n_u8(BRAILLE_ROW_BIT_R[dy]))))
                );
                uint8x8_t lit_L8 = vmovn_u16(vcgeq_u16(lum_L, vbslq_u16(prev_L, v_off, v_on)));
                uint8x8_t lit_R8 = vmovn_u16(vcgeq_u16(lum_R, vbslq_u16(prev_R, v_off, v_on)));

                mask8 = vorr_u8(mask8, vand_u8(lit_L8, vdup_n_u8(BRAILLE_ROW_BIT_L[dy])));
                mask8 = vorr_u8(mask8, vand_u8(lit_R8, vdup_n_u8(BRAILLE_ROW_BIT_R[dy])));

                uint8x16_t lit_px = vcombine_u8(vzip1_u8(lit_L8, lit_R8), vzip2_u8(lit_L8, lit_R8));
                uint8x16x3_t ink_px = {{
                    vandq_u8(px.val[0], lit_px),
                    vandq_u8(px.val[1], lit_px),
                    vandq_u8(px.val[2], lit_px),
                }};
                vst3q_u8(dst, ink_px);
            }
            uint64_t diff64 = vget_lane_u64(vreinterpret_u64_u8(veor_u8(mask8, prev8)), 0);
            if (!first && diff64 == 0ULL) {
                continue;
            }
            uint8_t nm[8];
            vst1_u8(nm, mask8);
            for (int k = 0; k < 8; k++) {
                int cc = c + k;
                uint8_t mask = nm[k];
                if (mask == held[cc] && !first) continue;
                held[cc] = mask;
                if (!printing) {
                    printing = true;
                    p = APPEND_LIT(p, "\x1b[?2026h\x1b[48;2;0;0;0m");
                }
                if (open && cc - next < 8) {
                    while (next < cc) p = append_braille(p, held[next++]);
                } else {
                    p = braille_goto(p, &cur, r, cc);
                    open = true;
                }
                p = append_braille(p, mask);
                next = cc + 1;
            }
        }
        for (; c < cols; c++) {
            const uint8_t *cell = src_band + (size_t)c * 6u;
            uint8_t *paint = dst_band + (size_t)c * 6u;
            uint8_t mask = braille_mask_scalar(cell, stride, held[c]);
            for (int dot = 0; dot < 8; dot++) {
                size_t at = (size_t)(dot >> 1) * stride + (size_t)(dot & 1) * 3u;
                bool lit = (mask & BRAILLE_BITS[dot]) != 0;
                paint[at] = lit ? cell[at] : 0;
                paint[at + 1] = lit ? cell[at + 1] : 0;
                paint[at + 2] = lit ? cell[at + 2] : 0;
            }
            if (mask == held[c] && !first) continue;
            held[c] = mask;
            if (!printing) {
                printing = true;
                p = APPEND_LIT(p, "\x1b[?2026h\x1b[48;2;0;0;0m");
            }
            if (open && c - next < 8) {
                while (next < c) p = append_braille(p, held[next++]);
            } else {
                p = braille_goto(p, &cur, r, c);
                open = true;
            }
            p = append_braille(p, mask);
            next = c + 1;
        }
    }
    if (printing) p = APPEND_LIT(p, "\x1b[49m");
    p = braille_goto(p, &cur, 0, 0);

    ld_frame_opts_t packet;
    memset(&packet, 0, sizeof(packet));
    packet.cols = cols;
    packet.rows = rows;
    packet.mode = LD_MODE_2X4;
    packet.use_zlib = opts->use_zlib;
    packet.block_id = opts->block_id;
    size_t len = 0;
    if (encode_frame_at(enc, (size_t)(p - (char *)enc->out_buf), 'p', enc->braille.ink_buf, rgb_len, &packet, &len) != 0 ||
        !ensure_buf(&enc->out_buf, &enc->out_cap, len + 64u)) {
        return -1;
    }
    p = (char *)enc->out_buf + len;
    if (printing) p = APPEND_LIT(p, "\x1b[?2026l");
    if (!opts->alt_screen) {
        p = APPEND_LIT(p, "\x1b[");
        p = append_u32(p, (uint32_t)rows);
        p = APPEND_LIT(p, "B\r");
    }
    *out_data = enc->out_buf;
    *out_len = (size_t)(p - (char *)enc->out_buf);
    return 0;
}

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
) {
    ld_frame_opts_t opts;
    memset(&opts, 0, sizeof(opts));
    opts.cols = cols;
    opts.rows = rows;
    opts.mode = is_2x4 ? LD_MODE_2X4 : LD_MODE_HEART;
    opts.first = true;
    opts.use_zlib = false;
    opts.block_id = block_id ? block_id : 1u;
    return ld_encode_luma_frame(enc, payload, payload_len, &opts, out_data, out_len);
}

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
) {
    if (!enc || !rgb || !out_data || !out_len || cols < 1 || rows < 1) {
        return -1;
    }
    const bool use_curtains = term_cols > 0;
    const int left_pad = (use_curtains && term_cols > cols) ? (term_cols - cols) / 2 : 0;
    const int right_pad = (use_curtains && term_cols > cols + left_pad) ? (term_cols - cols - left_pad) : 0;


    size_t bound = 64u + (size_t)rows * ((size_t)cols * 24u + (size_t)(left_pad + right_pad) + 32u);
    if (!ensure_buf(&enc->out_buf, &enc->out_cap, bound)) {
        return -1;
    }

    char *p = (char *)enc->out_buf;
    if (alt_screen) {
        int top_row = (term_rows > rows ? (term_rows - rows) / 2 : 0) + 1;
        if (first) {
            p = APPEND_LIT(p, "\x1b[48;2;0;0;0m\x1b[2J");
        }
        p = APPEND_LIT(p, "\x1b[");
        p = append_u32(p, (uint32_t)top_row);
        p = APPEND_LIT(p, ";1H");
    } else if (first) {
        *p++ = '\r';
    } else {
        p = APPEND_LIT(p, "\x1b[");
        p = append_u32(p, (uint32_t)rows);
        p = APPEND_LIT(p, "A\r");
    }

    const bool is_2x4 = (mode == LD_MODE_2X4 || mode == LD_MODE_BRAILLE);
    const int sub_w = is_2x4 ? 2 : 1;
    const int sub_h = is_2x4 ? 4 : 2;
    const int img_w = cols * sub_w;

    for (int r = 0; r < rows; r++) {
        if (use_curtains) {
            p = APPEND_LIT(p, "\x1b[48;2;0;0;0m");
            if (left_pad > 0) {
                memset(p, ' ', (size_t)left_pad);
                p += left_pad;
            }
        }
        int prev_color = -1;
        for (int c = 0; c < cols; c++) {
            uint32_t sr = 0, sg = 0, sb = 0;
            for (int dy = 0; dy < sub_h; dy++) {
                const uint8_t *row_ptr = rgb + ((size_t)(r * sub_h + dy) * (size_t)img_w + (size_t)(c * sub_w)) * 3u;
                for (int dx = 0; dx < sub_w; dx++) {
                    sr += row_ptr[dx * 3 + 0];
                    sg += row_ptr[dx * 3 + 1];
                    sb += row_ptr[dx * 3 + 2];
                }
            }
            uint32_t rr, gg, bb;
            if (is_2x4) {

                rr = (sr + 4u - ((sr & 8u) == 0 && (sr & 7u) == 4u ? 1u : 0u)) >> 3;
                gg = (sg + 4u - ((sg & 8u) == 0 && (sg & 7u) == 4u ? 1u : 0u)) >> 3;
                bb = (sb + 4u - ((sb & 8u) == 0 && (sb & 7u) == 4u ? 1u : 0u)) >> 3;
            } else {
                rr = (sr + ((sr & 2u) ? 1u : 0u)) >> 1;
                gg = (sg + ((sg & 2u) ? 1u : 0u)) >> 1;
                bb = (sb + ((sb & 2u) ? 1u : 0u)) >> 1;
            }
            int key = (int)((rr << 16) | (gg << 8) | bb);
            if (key != prev_color) {
                p = APPEND_LIT(p, "\x1b[38;2;");
                p = append_u32(p, rr);
                *p++ = ';';
                p = append_u32(p, gg);
                *p++ = ';';
                p = append_u32(p, bb);
                *p++ = 'm';
                prev_color = key;
            }

            *p++ = '\xe2';
            *p++ = '\xa3';
            *p++ = '\xbf';
        }
        if (use_curtains) {
            if (right_pad > 0) {
                memset(p, ' ', (size_t)right_pad);
                p += right_pad;
            }
            p = APPEND_LIT(p, "\x1b[0m");
        } else {
            p = APPEND_LIT(p, "\x1b[39m");
        }
        if (alt_screen) {
            if (r + 1 < rows) {
                *p++ = '\r';
                *p++ = '\n';
            }
        } else {
            *p++ = '\n';
        }
    }

    *out_data = enc->out_buf;
    *out_len = (size_t)(p - (char *)enc->out_buf);
    return 0;
}


int ld_term_init(ld_term_t *t, int in_fd, int out_fd) {
    if (!t) return -1;
    memset(t, 0, sizeof(*t));
    t->in_fd = in_fd;
    t->out_fd = out_fd;
    t->interactive = (isatty(in_fd) == 1) && (isatty(out_fd) == 1);
    return 0;
}

int ld_term_enter_raw(ld_term_t *t) {
    if (!t || t->raw_active || !isatty(t->in_fd)) {
        return 0;
    }
    if (tcgetattr(t->in_fd, &t->orig_termios) != 0) {
        return -1;
    }
    struct termios raw = t->orig_termios;
    raw.c_iflag &= (tcflag_t)~(IXON | IXOFF);
    raw.c_lflag &= (tcflag_t)~(ECHO | ECHONL | ICANON | IEXTEN);
    raw.c_cc[VMIN] = 0;
    raw.c_cc[VTIME] = 0;
    if (tcsetattr(t->in_fd, TCSANOW, &raw) != 0) {
        return -1;
    }
    t->raw_active = true;
    return 0;
}

void ld_term_restore_raw(ld_term_t *t) {
    if (!t || !t->raw_active) {
        return;
    }
    t->raw_active = false;
    (void)tcsetattr(t->in_fd, TCSANOW, &t->orig_termios);
}

ssize_t ld_term_read(ld_term_t *t, uint8_t *buf, size_t size, double timeout_sec) {
    if (!t || !buf || size == 0) {
        return 0;
    }
    if (t->input_eof) {
        if (timeout_sec > 0.0) {
            sleep_sec(timeout_sec);
        }
        return 0;
    }
    double deadline = ld_monotonic_sec() + (timeout_sec > 0.0 ? timeout_sec : 0.0);
    for (;;) {
        double rem = deadline - ld_monotonic_sec();
        int ms = 0;
        if (timeout_sec > 0.0) {
            if (rem <= 0.0) {
                ms = 0;
            } else {
                ms = (int)ceil(rem * 1000.0);
                if (ms < 1) ms = 1;
            }
        }
        struct pollfd pfd = { .fd = t->in_fd, .events = POLLIN, .revents = 0 };
        int rc = poll(&pfd, 1, ms);
        if (rc < 0) {
            if (errno == EINTR) {
                if (ld_monotonic_sec() >= deadline) return 0;
                continue;
            }
            return -1;
        }
        if (rc == 0) {
            return 0;
        }
        if (pfd.revents & (POLLIN | POLLHUP | POLLERR)) {
            ssize_t n = read(t->in_fd, buf, size);
            if (n < 0) {
                if (errno == EINTR) continue;
                if (errno == EAGAIN || errno == EWOULDBLOCK) return 0;
                return -1;
            }
            if (n == 0) {
                t->input_eof = true;
            }
            return n;
        }
        return 0;
    }
}

static bool query_fd_winsize(int fd, int *cols, int *rows, int *xp, int *yp) {
    if (fd < 0 || !isatty(fd)) {
        return false;
    }
    struct winsize ws;
    memset(&ws, 0, sizeof(ws));
    if (ioctl(fd, TIOCGWINSZ, &ws) == 0 && ws.ws_col > 0 && ws.ws_row > 0) {
        if (cols) *cols = ws.ws_col;
        if (rows) *rows = ws.ws_row;
        if (xp) *xp = ws.ws_xpixel;
        if (yp) *yp = ws.ws_ypixel;
        return true;
    }
    return false;
}

void ld_term_winsize(const ld_term_t *t, int *cols, int *rows, int *xpixel, int *ypixel) {
    if (t) {
        if (query_fd_winsize(t->out_fd, cols, rows, xpixel, ypixel)) return;
        if (query_fd_winsize(t->in_fd, cols, rows, xpixel, ypixel)) return;
    }
    const char *ec = getenv("COLUMNS");
    const char *er = getenv("LINES");
    int c = (ec && atoi(ec) > 0) ? atoi(ec) : 80;
    int r = (er && atoi(er) > 0) ? atoi(er) : 24;
    if (cols) *cols = c;
    if (rows) *rows = r;
    if (xpixel) *xpixel = 0;
    if (ypixel) *ypixel = 0;
}

bool ld_query_tty_winsize(int *cols, int *rows, int *xpixel, int *ypixel) {
    int fds[3] = { STDOUT_FILENO, STDIN_FILENO, STDERR_FILENO };
    for (int i = 0; i < 3; i++) {
        if (query_fd_winsize(fds[i], cols, rows, xpixel, ypixel)) {
            return true;
        }
    }
    if (cols) *cols = 80;
    if (rows) *rows = 24;
    if (xpixel) *xpixel = 0;
    if (ypixel) *ypixel = 0;
    return false;
}


static ssize_t find_da1(const uint8_t *data, size_t len) {
    for (size_t i = 0; i < len; i++) {
        size_t j = 0;
        if (data[i] == 0x1Bu && i + 1 < len && data[i + 1] == '[') {
            j = i + 2;
        } else if (data[i] == 0x9Bu) {
            j = i + 1;
        } else {
            continue;
        }
        if (j < len && data[j] == '?') {
            j++;
        }
        while (j < len && ((data[j] >= '0' && data[j] <= '9') || data[j] == ';')) {
            j++;
        }
        if (j < len && data[j] == 'c') {
            return (ssize_t)i;
        }
    }
    return -1;
}

ld_caps_t ld_parse_probe_reply(const uint8_t *data, size_t len) {
    ld_caps_t caps;
    memset(&caps, 0, sizeof(caps));
    if (!data || len == 0) {
        return caps;
    }
    ssize_t sentinel = find_da1(data, len);
    size_t head_len = (sentinel >= 0) ? (size_t)sentinel : len;

    size_t pos = 0;
    while (pos + 3 < head_len) {
        if (data[pos] == 0x1Bu && data[pos + 1] == '_' && data[pos + 2] == 'L') {
            size_t body_start = pos + 3;
            size_t end = body_start;
            bool found_st = false;
            while (end + 1 < head_len) {
                if (data[end] == 0x07u) {
                    break;
                }
                if (data[end] == 0x1Bu) {
                    if (data[end + 1] == '\\') {
                        found_st = true;
                    }
                    break;
                }
                end++;
            }
            if (!found_st) {
                pos = end + 1;
                continue;
            }

            bool has_v1 = false, has_aq = false, has_ok1 = false;
            ld_caps_t candidate;
            memset(&candidate, 0, sizeof(candidate));

            size_t p = body_start;
            while (p < end) {
                size_t comma = p;
                while (comma < end && data[comma] != ',') comma++;
                size_t eq = p;
                while (eq < comma && data[eq] != '=') eq++;
                if (eq < comma) {
                    const char *k = (const char *)(data + p);
                    size_t klen = eq - p;
                    const char *v = (const char *)(data + eq + 1);
                    size_t vlen = comma - (eq + 1);
                    if (klen == 1) {
                        switch (k[0]) {
                        case 'v': has_v1 = (vlen == 1 && v[0] == '1'); break;
                        case 'a': has_aq = (vlen == 1 && v[0] == 'q'); break;
                        case 'f': candidate.frame_update = (vlen == 1 && v[0] == '1'); break;
                        case 'z': candidate.zlib = (vlen == 1 && v[0] == '1'); break;
                        case 'o': candidate.orient = (vlen == 1 && v[0] == '1'); break;
                        case 'k': candidate.ui_ack = (vlen == 1 && v[0] == '1'); break;
                        case 'C': candidate.no_cursor_move = (vlen == 1 && v[0] == '1'); break;
                        case 'b': candidate.ambient_bg = (vlen == 1 && v[0] == '1'); break;
                        case 'h': candidate.hdr = (vlen == 1 && v[0] == '1'); break;
                        case 'e': candidate.effects = (vlen == 1 && v[0] == '1'); break;
                        case 'r': candidate.round_dots = (vlen == 1 && v[0] == '1'); break;
                        case 'y': candidate.halftone = (vlen == 1 && v[0] == '1'); break;
                        case 'p': candidate.text_ink = (vlen == 1 && v[0] == '1'); break;
                        case 'T': candidate.raw_touch = (vlen == 1 && v[0] == '1'); break;
                        case 'H': candidate.haptics = (vlen == 1 && v[0] == '1'); break;
                        case 'A': candidate.audio = (vlen == 1 && v[0] == '1'); break;
                        case 'S': candidate.term_scale = (vlen == 1 && v[0] == '1'); break;
                        case 'l': {
                            size_t tp = 0;
                            while (tp < vlen) {
                                size_t col = tp;
                                while (col < vlen && v[col] != ':') col++;
                                size_t tlen = col - tp;
                                if (tlen == 3 && memcmp(v + tp, "2x4", 3) == 0) {
                                    candidate.layouts |= LD_LAYOUT_2X4;
                                } else if (tlen == 3 && memcmp(v + tp, "1x2", 3) == 0) {
                                    candidate.layouts |= LD_LAYOUT_1X2;
                                }
                                tp = col + 1;
                            }
                            break;
                        }
                        default: break;
                        }
                    } else if (klen == 2 && k[0] == 'o' && k[1] == 'k') {
                        has_ok1 = (vlen == 1 && v[0] == '1');
                    }
                }
                p = comma + 1;
            }
            if (has_v1 && has_aq && has_ok1) {
                candidate.ok = true;
                return candidate;
            }
            pos = end + 2;
        } else {
            pos++;
        }
    }
    return caps;
}

ld_caps_t ld_probe_caps_raw(ld_term_t *t, double timeout_sec) {
    ld_caps_t empty;
    memset(&empty, 0, sizeof(empty));
    if (!t) return empty;
    static const char APC_QUERY[] = "\x1b_Lv=1,a=q\x1b\\\x1b[c";
    if (ld_write_all(t->out_fd, APC_QUERY, sizeof(APC_QUERY) - 1) != 0) {
        return empty;
    }
    uint8_t buf[65536];
    size_t len = 0;
    double deadline = ld_monotonic_sec() + (timeout_sec > 0.0 ? timeout_sec : 0.15);
    while (len < sizeof(buf)) {
        double rem = deadline - ld_monotonic_sec();
        if (rem <= 0.0) break;
        size_t chunk_cap = sizeof(buf) - len;
        if (chunk_cap > 4096u) chunk_cap = 4096u;
        ssize_t n = ld_term_read(t, buf + len, chunk_cap, rem);
        if (n <= 0) break;
        len += (size_t)n;
        if (find_da1(buf, len) >= 0) {
            return ld_parse_probe_reply(buf, len);
        }
    }
    return empty;
}

ld_caps_t ld_probe_caps_fd(int in_fd, int out_fd, double timeout_sec, bool check_mux_env) {
    ld_caps_t empty;
    memset(&empty, 0, sizeof(empty));
    if (!isatty(in_fd) || !isatty(out_fd)) {
        return empty;
    }
    if (check_mux_env) {
        if (getenv("TMUX") || getenv("STY") || getenv("ZELLIJ") || getenv("ZELLIJ_SESSION_NAME")) {
            return empty;
        }
        const char *term = getenv("TERM");
        if (term && (strcmp(term, "dumb") == 0 || strncmp(term, "tmux", 4) == 0 ||
                     strncmp(term, "screen", 6) == 0)) {
            return empty;
        }
        pid_t pgrp = tcgetpgrp(in_fd);
        if (pgrp > 0 && pgrp != getpgrp()) {
            return empty;
        }
    }
    ld_term_t t;
    ld_term_init(&t, in_fd, out_fd);
    if (ld_term_enter_raw(&t) != 0) {
        return empty;
    }
    ld_caps_t caps = ld_probe_caps_raw(&t, timeout_sec);
    ld_term_restore_raw(&t);
    return caps;
}

int ld_orient(int out_fd, const char *mode) {
    char buf[64];
    int n = snprintf(buf, sizeof(buf), "\x1b_Lv=1,a=o,m=%s\x1b\\", mode ? mode : "auto");
    if (n <= 0 || (size_t)n >= sizeof(buf)) return -1;
    return ld_write_all(out_fd, buf, (size_t)n);
}

void ld_landscape_size(ld_term_t *t, double timeout_sec, int *out_cols, int *out_rows) {
    int bc = 80, br = 24, bxp = 0, byp = 0;
    ld_term_winsize(t, &bc, &br, &bxp, &byp);
    (void)ld_orient(t->out_fd, "landscape");

    double now = ld_monotonic_sec();
    double until = now + (timeout_sec > 0.0 ? timeout_sec : 0.0);
    int lc = bc, lr = br, lxp = bxp, lyp = byp;
    double since = now;
    const double stable_sec = 0.06;
    const double poll_int = 0.015;

    for (;;) {
        now = ld_monotonic_sec();
        if (now >= until) break;
        double rem = until - now;
        sleep_sec(rem < poll_int ? rem : poll_int);
        now = ld_monotonic_sec();
        int sc = 0, sr = 0, sxp = 0, syp = 0;
        ld_term_winsize(t, &sc, &sr, &sxp, &syp);
        if (sc != lc || sr != lr || sxp != lxp || syp != lyp) {
            lc = sc; lr = sr; lxp = sxp; lyp = syp;
            since = now;
        }
        bool changed = (sc != bc || sr != br || sxp != bxp || syp != byp);
        bool is_land = (sc > 2 * sr) || (sxp > 0 && syp > 0 && sxp > syp);
        if (changed && is_land && (now - since) >= stable_sec - 1e-9) {
            break;
        }
    }
    if (out_cols) *out_cols = lc;
    if (out_rows) *out_rows = lr;
}

int ld_raw_touch_mode(int out_fd, bool enable) {
    if (out_fd < 0) return -1;
    if (enable) {
        static const char SEQ[] = "\x1b_Lv=1,a=m,e=1\x1b\\";
        return ld_write_all(out_fd, SEQ, sizeof(SEQ) - 1u);
    }
    static const char SEQ[] = "\x1b_Lv=1,a=m,e=0\x1b\\";
    return ld_write_all(out_fd, SEQ, sizeof(SEQ) - 1u);
}

int ld_term_scale_cols_aligned(int out_fd, int cols, bool align_pitch) {
    if (out_fd < 0) return -1;
    if (cols <= 0) {
        static const char SEQ[] = "\x1b_Lv=1,a=s,c=0\x1b\\";
        return ld_write_all(out_fd, SEQ, sizeof(SEQ) - 1u);
    }
    if (cols < 16) cols = 16;
    if (cols > 400) cols = 400;
    char buf[48];
    int n = align_pitch
        ? snprintf(buf, sizeof(buf), "\x1b_Lv=1,a=s,c=%d,p=1\x1b\\", cols)
        : snprintf(buf, sizeof(buf), "\x1b_Lv=1,a=s,c=%d\x1b\\", cols);
    if (n <= 0 || (size_t)n >= sizeof(buf)) return -1;
    return ld_write_all(out_fd, buf, (size_t)n);
}

int ld_term_scale_cols(int out_fd, int cols) {
    return ld_term_scale_cols_aligned(out_fd, cols, false);
}

int ld_term_scale_max(int out_fd) {
    if (out_fd < 0) return -1;
    static const char SEQ[] = "\x1b_Lv=1,a=s,c=max\x1b\\";
    return ld_write_all(out_fd, SEQ, sizeof(SEQ) - 1u);
}

int ld_term_scale_step(int out_fd, int delta) {
    if (out_fd < 0 || delta == 0) return -1;
    if (delta < -16) delta = -16;
    if (delta > 16) delta = 16;
    char buf[48];
    int n = snprintf(buf, sizeof(buf), "\x1b_Lv=1,a=s,d=%d\x1b\\", delta);
    if (n <= 0 || (size_t)n >= sizeof(buf)) return -1;
    return ld_write_all(out_fd, buf, (size_t)n);
}

int ld_haptic(int out_fd, int duration_ms, int strength, int preset) {
    if (out_fd < 0) return -1;
    if (duration_ms < 0) duration_ms = 0;
    if (duration_ms > 200) duration_ms = 200;
    if (strength < 1) strength = 1;
    if (strength > 255) strength = 255;
    if (preset < 0) preset = 0;
    if (preset > 4) preset = 4;
    char buf[64];
    int n = snprintf(buf, sizeof(buf), "\x1b_Lv=1,a=v,d=%d,s=%d,k=%d\x1b\\", duration_ms, strength, preset);
    if (n <= 0 || (size_t)n >= sizeof(buf)) return -1;
    return ld_write_all(out_fd, buf, (size_t)n);
}

int ld_audio_open(int out_fd, uint16_t stream_id, int sample_rate, int channels, int vol) {
    if (out_fd < 0 || stream_id == 0) return -1;
    if (sample_rate < 8000 || sample_rate > 48000) return -1;
    if (channels != 1 && channels != 2) return -1;
    if (vol < 0) vol = 0;
    if (vol > 100) vol = 100;
    char buf[96];
    int n = snprintf(
        buf, sizeof(buf),
        "\x1b_Lv=1,a=a,o=open,i=%u,r=%d,c=%d,f=s16le,v=%d\x1b\\",
        (unsigned)stream_id, sample_rate, channels, vol
    );
    if (n <= 0 || (size_t)n >= sizeof(buf)) return -1;
    return ld_write_all(out_fd, buf, (size_t)n);
}

int ld_audio_data(int out_fd, uint16_t stream_id, const uint8_t *pcm, size_t pcm_len, bool compress) {
    if (out_fd < 0 || stream_id == 0) return -1;
    if (pcm_len == 0) return 0;
    if (!pcm) return -1;

    if (compress) {
        pthread_once(&g_fh_once, init_fast_huff_tables);
    }

    char stack_pkt[16384];
    uint8_t stack_comp[12288];
    uint8_t *heap_pkt = NULL;
    uint8_t *heap_comp = NULL;
    int rc = 0;

    for (size_t off = 0; off < pcm_len; off += LD_AUDIO_CHUNK_BYTES) {
        size_t chunk_len = pcm_len - off;
        if (chunk_len > LD_AUDIO_CHUNK_BYTES) {
            chunk_len = LD_AUDIO_CHUNK_BYTES;
        }
        const uint8_t *send_src = pcm + off;
        size_t send_len = chunk_len;
        bool used_zlib = false;

        if (compress && chunk_len >= 64u) {
            size_t max_worth = (size_t)floor((double)chunk_len * LD_ZLIB_WORTH_RATIO);
            if (max_worth >= 24u) {
                uint8_t *cbuf = stack_comp;
                size_t ccap = sizeof(stack_comp);
                if (max_worth + 64u > ccap) {
                    if (!heap_comp) {
                        heap_comp = (uint8_t *)malloc(LD_AUDIO_CHUNK_BYTES + 64u);
                    }
                    if (heap_comp) {
                        cbuf = heap_comp;
                        ccap = LD_AUDIO_CHUNK_BYTES + 64u;
                    } else {
                        cbuf = NULL;
                    }
                }
                if (cbuf && max_worth <= ccap) {
                    uint16_t ht[4096];
                    size_t clen = fast_zlib_compress_core(send_src, chunk_len, cbuf, max_worth, ht, true);
                    if (clen > 0 && clen <= max_worth) {
                        send_src = cbuf;
                        send_len = clen;
                        used_zlib = true;
                    }
                }
            }
        }

        size_t b64_len = ((send_len + 2u) / 3u) * 4u;
        size_t need = 64u + b64_len;
        char *pkt = stack_pkt;
        if (need > sizeof(stack_pkt)) {
            if (!heap_pkt) {
                heap_pkt = (uint8_t *)malloc(64u + ((LD_AUDIO_CHUNK_BYTES + 2u) / 3u) * 4u);
                if (!heap_pkt) {
                    rc = -1;
                    break;
                }
            }
            pkt = (char *)heap_pkt;
        }

        char *p = APPEND_LIT(pkt, "\x1b_Lv=1,a=a,o=data,i=");
        p = append_u32(p, (uint32_t)stream_id);
        if (used_zlib) {
            p = APPEND_LIT(p, ",z=1");
        }
        *p++ = ';';
        p += ld_base64_encode_neon(p, send_src, send_len);
        *p++ = '\x1b';
        *p++ = '\\';

        if (ld_write_all(out_fd, pkt, (size_t)(p - pkt)) != 0) {
            rc = -1;
            break;
        }
    }

    free(heap_pkt);
    free(heap_comp);
    return rc;
}

int ld_audio_ctrl(int out_fd, uint16_t stream_id, const char *op, int vol) {
    if (out_fd < 0 || !op) return -1;
    char buf[96];
    int n = 0;
    if (strcmp(op, "pause") == 0 || strcmp(op, "resume") == 0 || strcmp(op, "flush") == 0) {
        if (stream_id == 0) return -1;
        n = snprintf(buf, sizeof(buf), "\x1b_Lv=1,a=a,o=%s,i=%u\x1b\\", op, (unsigned)stream_id);
    } else if (strcmp(op, "close") == 0) {
        n = snprintf(buf, sizeof(buf), "\x1b_Lv=1,a=a,o=close,i=%u\x1b\\", (unsigned)stream_id);
    } else if (strcmp(op, "vol") == 0) {
        if (stream_id == 0) return -1;
        if (vol < 0) vol = 0;
        if (vol > 100) vol = 100;
        n = snprintf(buf, sizeof(buf), "\x1b_Lv=1,a=a,o=vol,i=%u,v=%d\x1b\\", (unsigned)stream_id, vol);
    } else {
        return -1;
    }
    if (n <= 0 || (size_t)n >= sizeof(buf)) return -1;
    return ld_write_all(out_fd, buf, (size_t)n);
}


void ld_input_parser_init(ld_input_parser_t *p, bool toy_mode) {
    if (!p) return;
    memset(p, 0, sizeof(*p));
    p->last_input_sec = -1e18;
    p->toy_mode = toy_mode;
}

bool ld_input_parser_has_partial(const ld_input_parser_t *p) {
    return p && p->len > 0;
}

static void push_ev(
    ld_input_event_t *out,
    size_t *count,
    size_t max_events,
    const ld_input_event_t *ev
) {
    if (*count < max_events) {
        out[*count] = *ev;
        (*count)++;
    }
}

static bool arrow_name(uint8_t final, char out[LD_KEY_LEN]) {
    switch (final) {
    case 'A': strcpy(out, "up"); return true;
    case 'B': strcpy(out, "down"); return true;
    case 'C': strcpy(out, "right"); return true;
    case 'D': strcpy(out, "left"); return true;
    default: return false;
    }
}

static bool parse_ack_body(const uint8_t *body, size_t len, uint32_t *out_id) {

    static const char PFX[] = "Lv=1,a=k,i=";
    const size_t pfx_len = sizeof(PFX) - 1;
    if (len <= pfx_len || len > pfx_len + 10) {
        return false;
    }
    if (memcmp(body, PFX, pfx_len) != 0) {
        return false;
    }
    uint64_t val = 0;
    for (size_t i = pfx_len; i < len; i++) {
        if (body[i] < '0' || body[i] > '9') return false;
        val = val * 10u + (uint64_t)(body[i] - '0');
    }
    if (val > 0xFFFFFFFFULL) return false;
    *out_id = (uint32_t)val;
    return true;
}

static bool parse_sgr_mouse_params(
    const uint8_t *params,
    size_t len,
    int *btn,
    int *col,
    int *row
) {
    if (len < 6 || params[0] != '<') return false;
    int nums[3] = {0, 0, 0};
    int idx = 0;
    bool has_digit = false;
    for (size_t i = 1; i < len; i++) {
        uint8_t c = params[i];
        if (c >= '0' && c <= '9') {
            if (nums[idx] > 1000000) return false;
            nums[idx] = nums[idx] * 10 + (c - '0');
            has_digit = true;
        } else if (c == ';') {
            if (!has_digit || idx >= 2) return false;
            idx++;
            has_digit = false;
        } else {
            return false;
        }
    }
    if (idx != 2 || !has_digit) return false;
    *btn = nums[0];
    *col = nums[1];
    *row = nums[2];
    return true;
}

static bool is_da1_params(const uint8_t *params, size_t len) {
    size_t i = 0;
    if (i < len && params[i] == '?') i++;
    for (; i < len; i++) {
        if (!((params[i] >= '0' && params[i] <= '9') || params[i] == ';')) {
            return false;
        }
    }
    return true;
}

static size_t parse_csi(
    const uint8_t *buf,
    size_t start,
    size_t n,
    bool *complete,
    ld_input_event_t *out,
    size_t *count,
    size_t max_events
) {
    size_t j = start;
    while (j < n && buf[j] >= 0x30u && buf[j] <= 0x3Fu) j++;
    while (j < n && buf[j] >= 0x20u && buf[j] <= 0x2Fu) j++;
    if (j >= n) {
        *complete = false;
        return start;
    }
    *complete = true;
    uint8_t final = buf[j];
    if (final < 0x40u || final > 0x7Eu) {
        return j;
    }
    const uint8_t *params = buf + start;
    size_t plen = j - start;
    if ((final == 'M' || final == 'm') && plen > 0 && params[0] == '<') {
        int btn = 0, col = 0, row = 0;
        if (parse_sgr_mouse_params(params, plen, &btn, &col, &row)) {
            ld_input_event_t ev;
            memset(&ev, 0, sizeof(ev));
            ev.kind = LD_EV_MOUSE;
            ev.mouse_btn = btn;
            ev.mouse_col = col;
            ev.mouse_row = row;
            ev.mouse_pressed = (final == 'M');
            push_ev(out, count, max_events, &ev);
        }
    } else if (final == 'c' && is_da1_params(params, plen)) {
        ld_input_event_t ev;
        memset(&ev, 0, sizeof(ev));
        ev.kind = LD_EV_DA1;
        push_ev(out, count, max_events, &ev);
    } else if (plen == 0) {
        ld_input_event_t ev;
        memset(&ev, 0, sizeof(ev));
        if (arrow_name(final, ev.key)) {
            ev.kind = LD_EV_KEY;
            push_ev(out, count, max_events, &ev);
        }
    }
    return j + 1;
}

static bool parse_strict_float(const uint8_t *s, size_t len, float *out) {
    if (len == 0 || len >= 32) return false;
    char tmp[32];
    memcpy(tmp, s, len);
    tmp[len] = '\0';
    char *end = NULL;
    errno = 0;
    float v = strtof(tmp, &end);
    if (errno != 0 || end == tmp || *end != '\0' || !isfinite(v)) {
        return false;
    }
    *out = v;
    return true;
}

static bool parse_strict_nonneg_int(const uint8_t *s, size_t len, int *out) {
    if (len == 0 || len > 10) return false;
    uint64_t val = 0;
    for (size_t i = 0; i < len; i++) {
        if (s[i] < '0' || s[i] > '9') return false;
        val = val * 10u + (uint64_t)(s[i] - '0');
        if (val > 0x7FFFFFFFULL) return false;
    }
    *out = (int)val;
    return true;
}

static bool parse_touch_body(const uint8_t *body, size_t len, ld_input_event_t *ev) {

    if (len < 20 || body[0] != 'L') return false;
    bool has_v = false, has_a = false, has_p = false, has_s = false;
    bool has_x = false, has_y = false, has_w = false, has_h = false;
    int pid = 0;
    ld_touch_state_t state = LD_TOUCH_DOWN;
    float tx = 0.0f, ty = 0.0f, tw = 0.0f, th = 0.0f;

    size_t pos = 1;
    while (pos < len) {
        size_t comma = pos;
        while (comma < len && body[comma] != ',') comma++;
        size_t eq = pos;
        while (eq < comma && body[eq] != '=') eq++;
        if (eq == pos || eq >= comma) return false;
        size_t klen = eq - pos;
        const uint8_t *v = body + eq + 1;
        size_t vlen = comma - (eq + 1);
        if (vlen == 0) return false;
        if (klen == 1) {
            switch (body[pos]) {
            case 'v':
                if (has_v || vlen != 1 || v[0] != '1') return false;
                has_v = true;
                break;
            case 'a':
                if (has_a || vlen != 1 || v[0] != 'u') return false;
                has_a = true;
                break;
            case 'p':
                if (has_p || !parse_strict_nonneg_int(v, vlen, &pid)) return false;
                has_p = true;
                break;
            case 's':
                if (has_s || vlen != 1) return false;
                if (v[0] == 'd') state = LD_TOUCH_DOWN;
                else if (v[0] == 'm') state = LD_TOUCH_MOVE;
                else if (v[0] == 'u') state = LD_TOUCH_UP;
                else if (v[0] == 'c') state = LD_TOUCH_CANCEL;
                else return false;
                has_s = true;
                break;
            case 'x':
                if (has_x || !parse_strict_float(v, vlen, &tx)) return false;
                has_x = true;
                break;
            case 'y':
                if (has_y || !parse_strict_float(v, vlen, &ty)) return false;
                has_y = true;
                break;
            case 'w':
                if (has_w || !parse_strict_float(v, vlen, &tw) || tw <= 0.0f) return false;
                has_w = true;
                break;
            case 'h':
                if (has_h || !parse_strict_float(v, vlen, &th) || th <= 0.0f) return false;
                has_h = true;
                break;
            default:
                break;
            }
        }
        pos = comma + 1;
    }
    if (!(has_v && has_a && has_p && has_s && has_x && has_y && has_w && has_h)) {
        return false;
    }
    memset(ev, 0, sizeof(*ev));
    ev->kind = LD_EV_TOUCH;
    ev->touch_id = pid;
    ev->touch_state = state;
    ev->touch_x = tx;
    ev->touch_y = ty;
    ev->touch_w = tw;
    ev->touch_h = th;
    return true;
}

static bool is_player_single_key(char c) {
    switch (c) {
    case 'q': case ' ': case 'p': case 'k': case 'j':
    case 'l': case 'w': case 'a': case 's': case 'd':
    case '+': case '=': case '-': case '[': case ']':
    case 'm': case 'i':
        return true;
    default:
        return false;
    }
}

size_t ld_input_parser_feed(
    ld_input_parser_t *p,
    const uint8_t *data,
    size_t data_len,
    double now_sec,
    ld_input_event_t *out_events,
    size_t max_events
) {
    if (!p) return 0;
    if (data && data_len > 0) {
        if (p->len + data_len > sizeof(p->buf)) {

            if (data_len >= sizeof(p->buf)) {
                p->len = 0;
                data += (data_len - sizeof(p->buf));
                data_len = sizeof(p->buf);
            } else {
                size_t drop = (p->len + data_len) - sizeof(p->buf);
                memmove(p->buf, p->buf + drop, p->len - drop);
                p->len -= drop;
            }
        }
        memcpy(p->buf + p->len, data, data_len);
        p->len += data_len;
        p->last_input_sec = now_sec;
    }

    size_t count = 0;
    size_t i = 0;
    const size_t n = p->len;
    const uint8_t *buf = p->buf;

    while (i < n && count < max_events) {
        uint8_t b = buf[i];
        if (b == 0x1Bu) {
            if (i + 1 >= n) break;
            uint8_t nxt = buf[i + 1];
            if (nxt == '_') {

                size_t esc = i + 2;
                while (esc < n && buf[esc] != 0x1Bu && buf[esc] != 0x07u) esc++;
                if (esc >= n) {
                    if (n - i > 4096u) { i += 2; continue; }
                    break;
                }
                if (buf[esc] == 0x07u) {
                    i = esc + 1;
                    continue;
                }
                if (esc + 1 >= n) break;
                if (buf[esc + 1] == '\\') {
                    uint32_t ack_id = 0;
                    ld_input_event_t ev;
                    if (parse_ack_body(buf + i + 2, esc - (i + 2), &ack_id)) {
                        memset(&ev, 0, sizeof(ev));
                        ev.kind = LD_EV_UI_ACK;
                        ev.ack_id = ack_id;
                        push_ev(out_events, &count, max_events, &ev);
                    } else if (parse_touch_body(buf + i + 2, esc - (i + 2), &ev)) {
                        push_ev(out_events, &count, max_events, &ev);
                    }
                    i = esc + 2;
                    continue;
                }
                i = esc;
                continue;
            }
            if (nxt == '[') {
                bool complete = false;
                size_t next_i = parse_csi(buf, i + 2, n, &complete, out_events, &count, max_events);
                if (!complete) {
                    if (n - i > 256u) { i += 2; continue; }
                    break;
                }
                i = next_i;
                continue;
            }
            if (nxt == 'O') {
                if (i + 2 >= n) break;
                ld_input_event_t ev;
                memset(&ev, 0, sizeof(ev));
                if (arrow_name(buf[i + 2], ev.key)) {
                    ev.kind = LD_EV_KEY;
                    push_ev(out_events, &count, max_events, &ev);
                }
                i += 3;
                continue;
            }
            if (p->toy_mode) {

                ld_input_event_t ev;
                memset(&ev, 0, sizeof(ev));
                ev.kind = LD_EV_KEY;
                strcpy(ev.key, "esc");
                push_ev(out_events, &count, max_events, &ev);
                i += 1;
                continue;
            }
            if (nxt == 0x03u || nxt == 0x1Bu) {
                i += 1;
            } else {
                i += 2;
            }
            continue;
        }
        if (b == 0x9Bu && !p->toy_mode) {
            bool complete = false;
            size_t next_i = parse_csi(buf, i + 1, n, &complete, out_events, &count, max_events);
            if (!complete) {
                if (n - i > 256u) { i += 1; continue; }
                break;
            }
            i = next_i;
            continue;
        }
        if (b == 0x03u) {
            ld_input_event_t ev;
            memset(&ev, 0, sizeof(ev));
            ev.kind = LD_EV_SIGINT;
            push_ev(out_events, &count, max_events, &ev);
            i += 1;
            continue;
        }
        if (p->toy_mode) {
            ld_input_event_t ev;
            memset(&ev, 0, sizeof(ev));
            ev.kind = LD_EV_KEY;
            if (b == '\r' || b == '\n') {
                strcpy(ev.key, "enter");
                push_ev(out_events, &count, max_events, &ev);
            } else if (b == '\t') {
                strcpy(ev.key, "tab");
                push_ev(out_events, &count, max_events, &ev);
            } else if (b == 0x7Fu) {
                strcpy(ev.key, "backspace");
                push_ev(out_events, &count, max_events, &ev);
            } else if (b >= 0x20u && b <= 0x7Eu) {
                ev.key[0] = (char)b;
                ev.key[1] = '\0';
                push_ev(out_events, &count, max_events, &ev);
            } else if (b >= 0xC2u && b <= 0xF4u) {

                size_t ulen = (b < 0xE0u) ? 2 : (b < 0xF0u ? 3 : 4);
                if (i + ulen <= n) {
                    memcpy(ev.key, buf + i, ulen);
                    ev.key[ulen] = '\0';
                    push_ev(out_events, &count, max_events, &ev);
                    i += ulen;
                    continue;
                }
                break;
            }
            i += 1;
        } else {
            if (b >= 0x20u && b <= 0x7Eu) {
                char c = (char)tolower((unsigned char)b);
                if (is_player_single_key(c)) {
                    ld_input_event_t ev;
                    memset(&ev, 0, sizeof(ev));
                    ev.kind = LD_EV_KEY;
                    ev.key[0] = c;
                    ev.key[1] = '\0';
                    push_ev(out_events, &count, max_events, &ev);
                }
            }
            i += 1;
        }
    }

    if (i > 0) {
        if (i < p->len) {
            memmove(p->buf, p->buf + i, p->len - i);
        }
        p->len -= i;
    }
    return count;
}

size_t ld_input_parser_flush_esc(
    ld_input_parser_t *p,
    double now_sec,
    ld_input_event_t *out_event
) {
    if (!p || !out_event) return 0;
    if (p->len == 1 && p->buf[0] == 0x1Bu &&
        (now_sec - p->last_input_sec) >= LD_ESCAPE_KEY_SECONDS) {
        p->len = 0;
        memset(out_event, 0, sizeof(*out_event));
        out_event->kind = LD_EV_KEY;
        strcpy(out_event->key, "esc");
        return 1;
    }
    return 0;
}


void ld_resolve_video_path(const char *path, char *out, size_t out_size) {
    if (!path || !out || out_size == 0) return;
    if (access(path, F_OK) == 0) {
        snprintf(out, out_size, "%s", path);
        return;
    }
    if (strncmp(path, "/sdcard/", 8) == 0) {
        char cand[4096];
        snprintf(cand, sizeof(cand), "/proc/1/root/storage/emulated/0/%s", path + 8);
        if (access(cand, F_OK) == 0) {
            snprintf(out, out_size, "%s", cand);
            return;
        }
    }
    if (strncmp(path, "/storage/", 9) == 0) {
        char cand[4096];
        snprintf(cand, sizeof(cand), "/proc/1/root%s", path);
        if (access(cand, F_OK) == 0) {
            snprintf(out, out_size, "%s", cand);
            return;
        }
    }
    snprintf(out, out_size, "%s", path);
}

static bool parse_fraction_pos(const char *s, char sep, double *out) {
    if (!s || !*s || strcmp(s, "N/A") == 0 || strcmp(s, "0/0") == 0) {
        return false;
    }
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

static void strip_quotes(char *s) {
    size_t len = strlen(s);
    while (len > 0 && (s[len - 1] == '\n' || s[len - 1] == '\r')) {
        s[--len] = '\0';
    }
    if (len >= 2 && s[0] == '"' && s[len - 1] == '"') {
        memmove(s, s + 1, len - 2);
        s[len - 2] = '\0';
    }
}

int ld_probe_video(const char *path, ld_video_info_t *out, char *errbuf, size_t errsize) {
    if (!path || !out) return -1;
    memset(out, 0, sizeof(*out));

    int out_pipe[2], err_pipe[2];
    if (pipe2(out_pipe, O_CLOEXEC) != 0) {
        if (errbuf && errsize) snprintf(errbuf, errsize, "pipe failed: %s", strerror(errno));
        return -1;
    }
    if (pipe2(err_pipe, O_CLOEXEC) != 0) {
        close(out_pipe[0]); close(out_pipe[1]);
        if (errbuf && errsize) snprintf(errbuf, errsize, "pipe failed: %s", strerror(errno));
        return -1;
    }

    pid_t pid = fork();
    if (pid < 0) {
        close(out_pipe[0]); close(out_pipe[1]);
        close(err_pipe[0]); close(err_pipe[1]);
        if (errbuf && errsize) snprintf(errbuf, errsize, "fork failed: %s", strerror(errno));
        return -1;
    }
    if (pid == 0) {
        int devnull = open("/dev/null", O_RDONLY);
        if (devnull >= 0) { dup2(devnull, STDIN_FILENO); close(devnull); }
        dup2(out_pipe[1], STDOUT_FILENO);
        dup2(err_pipe[1], STDERR_FILENO);
        close(out_pipe[0]); close(out_pipe[1]);
        close(err_pipe[0]); close(err_pipe[1]);
        char *const argv[] = {
            "/usr/bin/ffprobe", "-v", "error",
            "-show_entries",
            "stream=index,codec_type,width,height,pix_fmt,color_space,color_transfer,"
            "color_primaries,avg_frame_rate,r_frame_rate,duration,"
            "sample_aspect_ratio,display_aspect_ratio,sample_rate,channels"
            ":stream_tags=rotate:stream_side_data=rotation:format=duration",
            "-of", "flat", "-i", (char *)path, NULL
        };
        execv("/usr/bin/ffprobe", argv);
        _exit(127);
    }

    close(out_pipe[1]);
    close(err_pipe[1]);

    char *obuf = (char *)malloc(65536u);
    if (!obuf) {
        close(out_pipe[0]);
        close(err_pipe[0]);
        int st = 0;
        while (waitpid(pid, &st, 0) < 0 && errno == EINTR) {}
        if (errbuf && errsize) snprintf(errbuf, errsize, "out of memory");
        return -1;
    }
    size_t olen = 0;
    const size_t ocap = 65536u;
    char ebuf[4096];
    size_t elen = 0;

    struct pollfd pfds[2] = {
        { .fd = out_pipe[0], .events = POLLIN, .revents = 0 },
        { .fd = err_pipe[0], .events = POLLIN, .revents = 0 },
    };
    int open_cnt = 2;
    while (open_cnt > 0) {
        int rc = poll(pfds, 2, -1);
        if (rc < 0) {
            if (errno == EINTR) continue;
            break;
        }
        for (int k = 0; k < 2; k++) {
            if (pfds[k].fd < 0) continue;
            if (pfds[k].revents & (POLLIN | POLLHUP | POLLERR)) {
                char tmp[1024];
                ssize_t n = read(pfds[k].fd, tmp, sizeof(tmp));
                if (n <= 0) {
                    close(pfds[k].fd);
                    pfds[k].fd = -1;
                    open_cnt--;
                } else if (k == 0) {
                    size_t avail = ocap - 1u - olen;
                    size_t copy = (size_t)n < avail ? (size_t)n : avail;
                    memcpy(obuf + olen, tmp, copy);
                    olen += copy;
                } else {
                    size_t avail = sizeof(ebuf) - 1u - elen;
                    size_t copy = (size_t)n < avail ? (size_t)n : avail;
                    memcpy(ebuf + elen, tmp, copy);
                    elen += copy;
                }
            }
        }
    }
    if (pfds[0].fd >= 0) close(pfds[0].fd);
    if (pfds[1].fd >= 0) close(pfds[1].fd);
    obuf[olen] = '\0';
    ebuf[elen] = '\0';

    int status = 0;
    while (waitpid(pid, &status, 0) < 0 && errno == EINTR) {}
    if (!WIFEXITED(status) || WEXITSTATUS(status) != 0) {
        free(obuf);
        while (elen > 0 && (ebuf[elen - 1] == '\n' || ebuf[elen - 1] == '\r')) ebuf[--elen] = '\0';
        if (errbuf && errsize) {
            snprintf(errbuf, errsize, "%s", elen > 0 ? ebuf : "ffprobe failed");
        }
        return -1;
    }


    int v_idx = -1;
    int a_idx = -1;
    {
        const char *p = obuf;
        while (*p) {
            const char *nl = strchr(p, '\n');
            size_t llen = nl ? (size_t)(nl - p) : strlen(p);
            while (llen > 0 && p[llen - 1] == '\r') llen--;
            static const char SPFX[] = "streams.stream.";
            const size_t spfx_len = sizeof(SPFX) - 1u;
            if (llen > spfx_len && memcmp(p, SPFX, spfx_len) == 0) {
                const char *q = p + spfx_len;
                const char *end = p + llen;
                int sidx = 0;
                bool has_dig = false;
                while (q < end && *q >= '0' && *q <= '9') {
                    sidx = sidx * 10 + (*q - '0');
                    has_dig = true;
                    q++;
                }
                if (has_dig && q < end && *q == '.') {
                    q++;
                    size_t rem = (size_t)(end - q);
                    if (v_idx < 0 && rem == 18u && memcmp(q, "codec_type=\"video\"", 18u) == 0) {
                        v_idx = sidx;
                    } else if (a_idx < 0 && rem == 18u && memcmp(q, "codec_type=\"audio\"", 18u) == 0) {
                        a_idx = sidx;
                    }
                }
            }
            p = nl ? (nl + 1) : (p + llen);
            if (!nl) break;
        }
    }

    if (v_idx < 0) {
        free(obuf);
        if (errbuf && errsize) snprintf(errbuf, errsize, "video stream not found or invalid dimensions");
        return -1;
    }

    char vpfx[48], apfx[48];
    size_t vpfx_len = (size_t)snprintf(vpfx, sizeof(vpfx), "streams.stream.%d.", v_idx);
    size_t apfx_len = 0;
    if (a_idx >= 0) {
        apfx_len = (size_t)snprintf(apfx, sizeof(apfx), "streams.stream.%d.", a_idx);
        out->has_audio = true;
    }

    double avg_fps = 0.0, r_fps = 0.0;
    bool has_avg_fps = false, has_r_fps = false;
    double dar = 0.0, sar = 1.0;
    bool has_dar = false;
    double stream_dur = -1.0, fmt_dur = -1.0;
    double rot_deg = 0.0;
    bool has_rot = false;
    bool has_side_rot = false;

    char *line = obuf;
    while (line && *line) {
        char *nl = strchr(line, '\n');
        if (nl) *nl = '\0';
        char *eq = strchr(line, '=');
        if (eq) {
            *eq = '\0';
            char *val = eq + 1;
            strip_quotes(val);
            if (strncmp(line, vpfx, vpfx_len) == 0) {
                const char *sub = line + vpfx_len;
                if (strcmp(sub, "width") == 0) {
                    out->width = atoi(val);
                } else if (strcmp(sub, "height") == 0) {
                    out->height = atoi(val);
                } else if (strcmp(sub, "pix_fmt") == 0) {
                    snprintf(out->pix_fmt, sizeof(out->pix_fmt), "%s", val);
                } else if (strcmp(sub, "color_space") == 0) {
                    snprintf(out->color_space, sizeof(out->color_space), "%s", val);
                } else if (strcmp(sub, "color_transfer") == 0) {
                    snprintf(out->color_transfer, sizeof(out->color_transfer), "%s", val);
                } else if (strcmp(sub, "color_primaries") == 0) {
                    snprintf(out->color_primaries, sizeof(out->color_primaries), "%s", val);
                } else if (strcmp(sub, "avg_frame_rate") == 0) {
                    has_avg_fps = parse_fraction_pos(val, '/', &avg_fps);
                } else if (strcmp(sub, "r_frame_rate") == 0) {
                    has_r_fps = parse_fraction_pos(val, '/', &r_fps);
                } else if (strcmp(sub, "display_aspect_ratio") == 0) {
                    has_dar = parse_fraction_pos(val, ':', &dar);
                } else if (strcmp(sub, "sample_aspect_ratio") == 0) {
                    double s = 0.0;
                    if (parse_fraction_pos(val, ':', &s)) sar = s;
                } else if (strcmp(sub, "duration") == 0) {
                    char *e = NULL;
                    double d = strtod(val, &e);
                    if (e != val && *e == '\0' && isfinite(d) && d >= 0.0) stream_dur = d;
                } else if (strcasecmp(sub, "tags.rotate") == 0) {
                    if (!has_side_rot) {
                        char *e = NULL;
                        double r = strtod(val, &e);
                        if (e != val && *e == '\0' && isfinite(r)) {
                            rot_deg = r;
                            has_rot = true;
                        }
                    }
                } else if (strncmp(sub, "side_data_list.side_data.", 25) == 0) {
                    size_t slen = strlen(sub);
                    if (slen > 9u && strcmp(sub + slen - 9u, ".rotation") == 0) {
                        char *e = NULL;
                        double r = strtod(val, &e);
                        if (e != val && *e == '\0' && isfinite(r)) {
                            rot_deg = r;
                            has_rot = true;
                            has_side_rot = true;
                        }
                    }
                }
            } else if (a_idx >= 0 && strncmp(line, apfx, apfx_len) == 0) {
                const char *sub = line + apfx_len;
                if (strcmp(sub, "sample_rate") == 0) {
                    out->audio_rate = atoi(val);
                } else if (strcmp(sub, "channels") == 0) {
                    out->audio_channels = atoi(val);
                }
            } else if (strcmp(line, "format.duration") == 0) {
                char *e = NULL;
                double d = strtod(val, &e);
                if (e != val && *e == '\0' && isfinite(d) && d >= 0.0) fmt_dur = d;
            }
        }
        line = nl ? (nl + 1) : NULL;
    }

    free(obuf);

    if (out->width <= 0 || out->height <= 0) {
        if (errbuf && errsize) snprintf(errbuf, errsize, "video stream not found or invalid dimensions");
        return -1;
    }

    int rot = 0;
    if (has_rot) {
        int r = (int)llround(rot_deg) % 360;
        if (r < 0) r += 360;
        rot = ((r + 45) / 90 * 90) % 360;
    }
    out->rotation = rot;
    double base_aspect = has_dar ? dar : ((double)out->width * sar / (double)out->height);
    if (rot == 90 || rot == 270) {
        int tmp = out->width;
        out->width = out->height;
        out->height = tmp;
        out->aspect = base_aspect > 0.0 ? (1.0 / base_aspect) : ((double)out->width / (double)out->height);
    } else {
        out->aspect = base_aspect;
    }

    out->fps = has_avg_fps ? avg_fps : (has_r_fps ? r_fps : 30.0);
    if (stream_dur >= 0.0) {
        out->duration = stream_dur;
        out->has_duration = true;
    } else if (fmt_dur >= 0.0) {
        out->duration = fmt_dur;
        out->has_duration = true;
    }
    return 0;
}


#define FF_RING_SLOTS 4

struct ld_ffmpeg_source {
    pid_t pid;
    int stdout_fd;
    int stderr_fd;
    int cancel_fd;
    size_t frame_bytes;

    uint8_t *slots[FF_RING_SLOTS];
    pthread_mutex_t mu;
    pthread_cond_t cond_ready;
    pthread_cond_t cond_space;
    pthread_t thread;
    bool thread_started;

    uint64_t head;
    uint64_t tail;
    bool has_borrowed;
    bool cancel;
    bool eof;
    bool failed;
    char err[512];
    char stderr_tail[4096];
    size_t stderr_len;
};

static void append_stderr_tail(ld_ffmpeg_source_t *s, const char *data, size_t n) {
    if (n >= sizeof(s->stderr_tail) - 1) {
        memcpy(s->stderr_tail, data + (n - (sizeof(s->stderr_tail) - 1)), sizeof(s->stderr_tail) - 1);
        s->stderr_len = sizeof(s->stderr_tail) - 1;
        s->stderr_tail[s->stderr_len] = '\0';
        return;
    }
    if (s->stderr_len + n > sizeof(s->stderr_tail) - 1) {
        size_t drop = s->stderr_len + n - (sizeof(s->stderr_tail) - 1);
        memmove(s->stderr_tail, s->stderr_tail + drop, s->stderr_len - drop);
        s->stderr_len -= drop;
    }
    memcpy(s->stderr_tail + s->stderr_len, data, n);
    s->stderr_len += n;
    s->stderr_tail[s->stderr_len] = '\0';
}

static void *ffmpeg_reader_main(void *arg) {
    ld_ffmpeg_source_t *s = (ld_ffmpeg_source_t *)arg;
    bool out_open = true;
    bool err_open = true;
    uint8_t *cur_slot = NULL;
    size_t cur_off = 0;

    for (;;) {

        if (out_open && cur_slot == NULL) {
            pthread_mutex_lock(&s->mu);
            while (!s->cancel && (s->tail - s->head) >= (FF_RING_SLOTS - 1)) {
                pthread_cond_wait(&s->cond_space, &s->mu);
            }
            if (s->cancel) {
                pthread_mutex_unlock(&s->mu);
                break;
            }
            cur_slot = s->slots[s->tail % FF_RING_SLOTS];
            cur_off = 0;
            pthread_mutex_unlock(&s->mu);
        }

        if (!out_open && !err_open) {
            break;
        }

        struct pollfd pfds[3];
        pfds[0].fd = s->cancel_fd;
        pfds[0].events = POLLIN;
        pfds[0].revents = 0;
        pfds[1].fd = out_open ? s->stdout_fd : -1;
        pfds[1].events = POLLIN;
        pfds[1].revents = 0;
        pfds[2].fd = err_open ? s->stderr_fd : -1;
        pfds[2].events = POLLIN;
        pfds[2].revents = 0;

        int rc = poll(pfds, 3, -1);
        if (rc < 0) {
            if (errno == EINTR) continue;
            break;
        }
        if (pfds[0].revents & POLLIN) {
            break;
        }

        if (err_open && (pfds[2].revents & (POLLIN | POLLHUP | POLLERR))) {
            char tmp[1024];
            for (;;) {
                ssize_t n = read(s->stderr_fd, tmp, sizeof(tmp));
                if (n > 0) {
                    append_stderr_tail(s, tmp, (size_t)n);
                } else if (n == 0) {
                    err_open = false;
                    break;
                } else if (errno == EAGAIN || errno == EWOULDBLOCK) {
                    break;
                } else if (errno == EINTR) {
                    continue;
                } else {
                    err_open = false;
                    break;
                }
            }
        }

        if (out_open && (pfds[1].revents & (POLLIN | POLLHUP | POLLERR))) {
            for (;;) {
                ssize_t n = read(s->stdout_fd, cur_slot + cur_off, s->frame_bytes - cur_off);
                if (n > 0) {
                    cur_off += (size_t)n;
                    if (cur_off == s->frame_bytes) {
                        pthread_mutex_lock(&s->mu);
                        s->tail++;
                        pthread_cond_signal(&s->cond_ready);
                        if (s->cancel || (s->tail - s->head) >= (FF_RING_SLOTS - 1)) {
                            cur_slot = NULL;
                            pthread_mutex_unlock(&s->mu);
                            break;
                        }
                        cur_slot = s->slots[s->tail % FF_RING_SLOTS];
                        cur_off = 0;
                        pthread_mutex_unlock(&s->mu);
                    }
                } else if (n == 0) {
                    out_open = false;
                    if (cur_off > 0) {
                        pthread_mutex_lock(&s->mu);
                        s->failed = true;
                        snprintf(s->err, sizeof(s->err), "ffmpeg ended with a truncated RGB frame");
                        pthread_cond_signal(&s->cond_ready);
                        pthread_mutex_unlock(&s->mu);
                    }
                    break;
                } else if (errno == EAGAIN || errno == EWOULDBLOCK) {
                    break;
                } else if (errno == EINTR) {
                    continue;
                } else {
                    out_open = false;
                    pthread_mutex_lock(&s->mu);
                    s->failed = true;
                    snprintf(s->err, sizeof(s->err), "ffmpeg read error: %s", strerror(errno));
                    pthread_cond_signal(&s->cond_ready);
                    pthread_mutex_unlock(&s->mu);
                    break;
                }
            }
        }
    }


    pthread_mutex_lock(&s->mu);
    bool cancelled = s->cancel;
    bool already_failed = s->failed;
    pthread_mutex_unlock(&s->mu);

    if (!cancelled && !already_failed) {
        int status = 0;
        double deadline = ld_monotonic_sec() + 2.0;
        bool exited = false;
        while (ld_monotonic_sec() < deadline) {
            pid_t w = waitpid(s->pid, &status, WNOHANG);
            if (w == s->pid) {
                exited = true;
                s->pid = -1;
                break;
            }
            if (w < 0 && errno != EINTR) {
                exited = true;
                s->pid = -1;
                break;
            }
            sleep_sec(0.005);
        }
        pthread_mutex_lock(&s->mu);
        if (!exited) {
            s->failed = true;
            snprintf(s->err, sizeof(s->err), "ffmpeg did not exit after closing its video stream");
        } else if (!WIFEXITED(status) || WEXITSTATUS(status) != 0) {
            s->failed = true;
            while (s->stderr_len > 0 &&
                   (s->stderr_tail[s->stderr_len - 1] == '\n' ||
                    s->stderr_tail[s->stderr_len - 1] == '\r')) {
                s->stderr_tail[--s->stderr_len] = '\0';
            }
            if (s->stderr_len > 0) {
                snprintf(s->err, sizeof(s->err), "%s", s->stderr_tail);
            } else {
                snprintf(s->err, sizeof(s->err), "ffmpeg exited with status %d",
                         WIFEXITED(status) ? WEXITSTATUS(status) : -1);
            }
        } else {
            s->eof = true;
        }
        pthread_cond_signal(&s->cond_ready);
        pthread_mutex_unlock(&s->mu);
    } else {
        pthread_mutex_lock(&s->mu);
        s->eof = true;
        pthread_cond_signal(&s->cond_ready);
        pthread_mutex_unlock(&s->mu);
    }
    return NULL;
}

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
) {
    if (!path || width <= 0 || height <= 0 || !vf || !*vf) {
        if (errbuf && errsize) snprintf(errbuf, errsize, "invalid ffmpeg parameters");
        return NULL;
    }

    ld_ffmpeg_source_t *s = (ld_ffmpeg_source_t *)calloc(1, sizeof(*s));
    if (!s) return NULL;
    s->pid = -1;
    s->stdout_fd = -1;
    s->stderr_fd = -1;
    s->cancel_fd = -1;
    s->frame_bytes = (size_t)width * (size_t)height * (deep_rgb48 ? 6u : 3u);

    pthread_mutex_init(&s->mu, NULL);
    pthread_cond_init(&s->cond_ready, NULL);
    pthread_cond_init(&s->cond_space, NULL);

    for (int i = 0; i < FF_RING_SLOTS; i++) {
        void *p = NULL;
        if (posix_memalign(&p, 64, s->frame_bytes) != 0) {
            if (errbuf && errsize) snprintf(errbuf, errsize, "out of memory allocating frame slots");
            ld_ffmpeg_close(s);
            return NULL;
        }
        s->slots[i] = (uint8_t *)p;
    }

    s->cancel_fd = eventfd(0, EFD_NONBLOCK | EFD_CLOEXEC);
    if (s->cancel_fd < 0) {
        if (errbuf && errsize) snprintf(errbuf, errsize, "eventfd failed: %s", strerror(errno));
        ld_ffmpeg_close(s);
        return NULL;
    }

    int out_pipe[2], err_pipe[2];
    if (pipe2(out_pipe, O_CLOEXEC) != 0) {
        if (errbuf && errsize) snprintf(errbuf, errsize, "pipe failed: %s", strerror(errno));
        ld_ffmpeg_close(s);
        return NULL;
    }
    if (pipe2(err_pipe, O_CLOEXEC) != 0) {
        close(out_pipe[0]); close(out_pipe[1]);
        if (errbuf && errsize) snprintf(errbuf, errsize, "pipe failed: %s", strerror(errno));
        ld_ffmpeg_close(s);
        return NULL;
    }


    if (fcntl(out_pipe[0], F_SETPIPE_SZ, 1024 * 1024) < 0) {
        (void)fcntl(out_pipe[0], F_SETPIPE_SZ, 512 * 1024);
    }

    bool from_stdin = (strcmp(path, "-") == 0 || strcmp(path, "pipe:0") == 0);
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
    argv[argc++] = (char *)path;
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
    argv[argc++] = deep_rgb48 ? "rgb48le" : "rgb24";
    argv[argc++] = "-f";
    argv[argc++] = "rawvideo";
    argv[argc++] = "pipe:1";
    argv[argc] = NULL;

    pid_t pid = fork();
    if (pid < 0) {
        close(out_pipe[0]); close(out_pipe[1]);
        close(err_pipe[0]); close(err_pipe[1]);
        if (errbuf && errsize) snprintf(errbuf, errsize, "fork failed: %s", strerror(errno));
        ld_ffmpeg_close(s);
        return NULL;
    }
    if (pid == 0) {
        if (!from_stdin) {
            int devnull = open("/dev/null", O_RDONLY);
            if (devnull >= 0) { dup2(devnull, STDIN_FILENO); close(devnull); }
        }
        dup2(out_pipe[1], STDOUT_FILENO);
        dup2(err_pipe[1], STDERR_FILENO);
        close(out_pipe[0]); close(out_pipe[1]);
        close(err_pipe[0]); close(err_pipe[1]);
        execv("/usr/bin/ffmpeg", argv);
        _exit(127);
    }

    close(out_pipe[1]);
    close(err_pipe[1]);
    s->pid = pid;
    s->stdout_fd = out_pipe[0];
    s->stderr_fd = err_pipe[0];

    int fl = fcntl(s->stdout_fd, F_GETFL, 0);
    if (fl >= 0) (void)fcntl(s->stdout_fd, F_SETFL, fl | O_NONBLOCK);
    fl = fcntl(s->stderr_fd, F_GETFL, 0);
    if (fl >= 0) (void)fcntl(s->stderr_fd, F_SETFL, fl | O_NONBLOCK);

    if (pthread_create(&s->thread, NULL, ffmpeg_reader_main, s) != 0) {
        if (errbuf && errsize) snprintf(errbuf, errsize, "pthread_create failed");
        ld_ffmpeg_close(s);
        return NULL;
    }
    s->thread_started = true;
    return s;
}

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
) {
    if (!path || width <= 0 || height <= 0 || fps <= 0.0) {
        if (errbuf && errsize) snprintf(errbuf, errsize, "invalid ffmpeg parameters");
        return NULL;
    }
    char vf[2048];
    if (ld_build_video_filter(width, height, fps, info, cover, vf, sizeof(vf)) != 0) {
        if (errbuf && errsize) snprintf(errbuf, errsize, "failed to build video filter");
        return NULL;
    }
    return ld_ffmpeg_open_vf(path, width, height, start_sec, duration_sec, vf, deep_rgb48, errbuf, errsize);
}

int ld_ffmpeg_read_frame(
    ld_ffmpeg_source_t *src,
    const uint8_t **out_ptr,
    char *errbuf,
    size_t errsize
) {
    if (!src || !out_ptr) return -1;
    pthread_mutex_lock(&src->mu);

    if (src->has_borrowed) {
        src->has_borrowed = false;
        pthread_cond_signal(&src->cond_space);
    }
    while (src->tail == src->head && !src->eof && !src->failed) {
        pthread_cond_wait(&src->cond_ready, &src->mu);
    }
    if (src->tail > src->head) {
        uint64_t idx = src->head % FF_RING_SLOTS;
        src->head++;
        src->has_borrowed = true;
        *out_ptr = src->slots[idx];
        pthread_cond_signal(&src->cond_space);
        pthread_mutex_unlock(&src->mu);
        return 1;
    }
    bool failed = src->failed;
    if (failed && errbuf && errsize) {
        snprintf(errbuf, errsize, "%s", src->err[0] ? src->err : "ffmpeg failed");
    }
    pthread_mutex_unlock(&src->mu);
    *out_ptr = NULL;
    return failed ? -1 : 0;
}

size_t ld_ffmpeg_frame_bytes(const ld_ffmpeg_source_t *src) {
    return src ? src->frame_bytes : 0;
}

void ld_ffmpeg_close(ld_ffmpeg_source_t *src) {
    if (!src) return;

    pthread_mutex_lock(&src->mu);
    src->cancel = true;
    pthread_cond_broadcast(&src->cond_space);
    pthread_cond_broadcast(&src->cond_ready);
    pthread_mutex_unlock(&src->mu);

    if (src->cancel_fd >= 0) {
        uint64_t one = 1;
        ssize_t ignored = write(src->cancel_fd, &one, sizeof(one));
        (void)ignored;
    }

    if (src->thread_started) {
        pthread_join(src->thread, NULL);
        src->thread_started = false;
    }

    if (src->pid > 0) {
        int status = 0;
        if (waitpid(src->pid, &status, WNOHANG) == 0) {
            (void)kill(src->pid, SIGTERM);
            double deadline = ld_monotonic_sec() + 0.25;
            bool reaped = false;
            while (ld_monotonic_sec() < deadline) {
                if (waitpid(src->pid, &status, WNOHANG) == src->pid) {
                    reaped = true;
                    break;
                }
                sleep_sec(0.005);
            }
            if (!reaped) {
                (void)kill(src->pid, SIGKILL);
                while (waitpid(src->pid, &status, 0) < 0 && errno == EINTR) {}
            }
        }
        src->pid = -1;
    }

    if (src->stdout_fd >= 0) close(src->stdout_fd);
    if (src->stderr_fd >= 0) close(src->stderr_fd);
    if (src->cancel_fd >= 0) close(src->cancel_fd);
    for (int i = 0; i < FF_RING_SLOTS; i++) {
        free(src->slots[i]);
    }
    pthread_cond_destroy(&src->cond_ready);
    pthread_cond_destroy(&src->cond_space);
    pthread_mutex_destroy(&src->mu);
    free(src);
}


struct ld_movie {
    char path[4096];
    double fps;
    ld_video_info_t info;
    int width;
    int height;
    ld_ffmpeg_source_t *source;
    uint8_t *image;
    size_t image_cap;
    bool has_image;
    bool still;
    int64_t position;
    int64_t shown;
    double origin;
};

ld_movie_t *ld_movie_open_err(const char *path, double fps, char *errbuf, size_t errsize) {
    if (!path) return NULL;
    ld_movie_t *m = (ld_movie_t *)calloc(1, sizeof(*m));
    if (!m) return NULL;
    ld_resolve_video_path(path, m->path, sizeof(m->path));
    m->fps = fps > 0.0 ? fps : 30.0;
    if (ld_probe_video(m->path, &m->info, errbuf, errsize) != 0) {
        free(m);
        return NULL;
    }
    return m;
}

ld_movie_t *ld_movie_open(const char *path, double fps) {
    char err[256];
    ld_movie_t *m = ld_movie_open_err(path, fps, err, sizeof(err));
    if (!m) {
        fprintf(stderr, "lumadots: failed to open '%s': %s\n", path ? path : "", err);
    }
    return m;
}

static bool movie_reopen(ld_movie_t *m, double start_sec) {
    if (m->source) {
        ld_ffmpeg_close(m->source);
        m->source = NULL;
    }
    m->source = ld_ffmpeg_open(
        m->path, m->width, m->height, m->fps, start_sec, 0.0,
        &m->info, true, false, NULL, 0
    );
    return m->source != NULL;
}

static bool movie_advance(ld_movie_t *m) {
    size_t bytes = (size_t)m->width * (size_t)m->height * 3u;
    if (!ensure_buf(&m->image, &m->image_cap, bytes)) {
        return false;
    }
    for (int restarted = 0; restarted < 2; restarted++) {
        if (!m->source) return false;
        const uint8_t *frame = NULL;
        int rc = ld_ffmpeg_read_frame(m->source, &frame, NULL, 0);
        if (rc == 1 && frame != NULL) {
            memcpy(m->image, frame, bytes);
            m->has_image = true;
            m->position++;
            return true;
        }
        if (rc == 0 && m->position == 1 && m->has_image) {
            m->still = true;
            ld_ffmpeg_close(m->source);
            m->source = NULL;
            return true;
        }
        if (restarted == 0) {
            m->position = 0;
            if (!movie_reopen(m, 0.0)) return false;
        }
    }
    return false;
}

const uint8_t *ld_movie_read(ld_movie_t *m, int width, int height, double t) {
    if (!m || width <= 0 || height <= 0) return NULL;
    if (m->width != width || m->height != height) {
        m->width = width;
        m->height = height;
        m->has_image = false;
        int64_t start = m->still ? 0 : m->position;
        m->still = false;
        m->position = start;
        if (!movie_reopen(m, (double)start / m->fps) || !movie_advance(m)) {
            return NULL;
        }
        m->shown = 0;
        m->origin = t;
    } else if (!m->still) {
        int64_t behind = (int64_t)floor((t - m->origin) * m->fps + 1e-6) - m->shown;
        if (behind > 4) {
            behind = 1;
            m->shown = 0;
            m->origin = t - 1.0 / m->fps;
        }
        for (int64_t i = 0; i < behind; i++) {
            if (!movie_advance(m)) return NULL;
            m->shown++;
            if (m->still) break;
        }
    }
    return m->has_image ? m->image : NULL;
}

void ld_movie_close(ld_movie_t *m) {
    if (!m) return;
    if (m->source) {
        ld_ffmpeg_close(m->source);
        m->source = NULL;
    }
    free(m->image);
    free(m);
}


static bool screen_resize(ld_screen_t *s, int width, int height) {
    size_t need = (size_t)width * (size_t)height * 3u;
    if (need > s->px_cap_floats) {
        free(s->px);
        void *p = NULL;
        size_t alloc_f = need < 64u ? 64u : need;
        if (posix_memalign(&p, 64, alloc_f * sizeof(float)) != 0) {
            s->px = NULL;
            s->px_cap_floats = 0;
            return false;
        }
        s->px = (float *)p;
        s->px_cap_floats = alloc_f;
    }
    memset(s->px, 0, need * sizeof(float));
    s->width = width;
    s->height = height;
    s->resized = true;
    return true;
}

bool ld_screen_has_key(const ld_screen_t *s, const char *key) {
    if (!s || !key) return false;
    for (size_t i = 0; i < s->key_count; i++) {
        if (strcmp(s->keys[i], key) == 0) return true;
    }
    return false;
}

bool ld_screen_has_tap(const ld_screen_t *s) {
    if (!s) return false;
    for (size_t i = 0; i < s->finger_count; i++) {
        if (s->fingers[i].down) return true;
    }
    return false;
}

bool ld_screen_has_release(const ld_screen_t *s) {
    if (!s) return false;
    for (size_t i = 0; i < s->finger_count; i++) {
        if (s->fingers[i].up) return true;
    }
    return false;
}

void ld_screen_haptic(ld_screen_t *s, int duration_ms, int strength, int preset) {
    if (!s || !s->_haptic_ready || !s->caps.haptics || s->_out_fd < 0) {
        return;
    }
    if (duration_ms > 0) {
        double now = ld_monotonic_sec();
        if (s->_last_haptic_sec > -1e17 && (now - s->_last_haptic_sec) < 0.016) {
            return;
        }
        s->_last_haptic_sec = now;
    }
    (void)ld_haptic(s->_out_fd, duration_ms, strength, preset);
}

void ld_screen_quit(ld_screen_t *s) {
    if (s) s->running = false;
}

void ld_screen_clear(ld_screen_t *s, float r, float g, float b) {
    if (!s || !s->px) return;
    size_t n = (size_t)s->width * (size_t)s->height;
    float32x4x3_t c = {{ vdupq_n_f32(r), vdupq_n_f32(g), vdupq_n_f32(b) }};
    size_t i = 0;
    for (; i + 4 <= n; i += 4) {
        vst3q_f32(s->px + i * 3u, c);
    }
    for (; i < n; i++) {
        s->px[i * 3 + 0] = r;
        s->px[i * 3 + 1] = g;
        s->px[i * 3 + 2] = b;
    }
}

void ld_screen_fade(ld_screen_t *s, float keep) {
    if (!s || !s->px) return;
    size_t n = (size_t)s->width * (size_t)s->height * 3u;
    float32x4_t vk = vdupq_n_f32(keep);
    size_t i = 0;
    for (; i + 16 <= n; i += 16) {
        vst1q_f32(s->px + i + 0,  vmulq_f32(vld1q_f32(s->px + i + 0),  vk));
        vst1q_f32(s->px + i + 4,  vmulq_f32(vld1q_f32(s->px + i + 4),  vk));
        vst1q_f32(s->px + i + 8,  vmulq_f32(vld1q_f32(s->px + i + 8),  vk));
        vst1q_f32(s->px + i + 12, vmulq_f32(vld1q_f32(s->px + i + 12), vk));
    }
    for (; i < n; i++) {
        s->px[i] *= keep;
    }
}

void ld_screen_dot(ld_screen_t *s, float x, float y, float r, float g, float b) {
    if (!s || !s->px) return;
    int col = (int)floorf(x);
    int row = (int)floorf(y);
    if (col >= 0 && col < s->width && row >= 0 && row < s->height) {
        float *p = s->px + ((size_t)row * (size_t)s->width + (size_t)col) * 3u;
        p[0] = r; p[1] = g; p[2] = b;
    }
}

void ld_screen_circle(ld_screen_t *s, float x, float y, float radius, float r, float g, float b) {
    if (!s || !s->px) return;
    float reach = radius + 1.0f;
    int left = (int)floorf(x - reach);   if (left < 0) left = 0;
    int right = (int)ceilf(x + reach);   if (right > s->width) right = s->width;
    int top = (int)floorf(y - reach);    if (top < 0) top = 0;
    int bottom = (int)ceilf(y + reach);  if (bottom > s->height) bottom = s->height;
    for (int py = top; py < bottom; py++) {
        float dy = (float)py + 0.5f - y;
        float *row = s->px + (size_t)py * (size_t)s->width * 3u;
        for (int px = left; px < right; px++) {
            float dx = (float)px + 0.5f - x;
            float cov = radius + 0.5f - hypotf(dx, dy);
            if (cov <= 0.0f) continue;
            if (cov > 1.0f) cov = 1.0f;
            float *p = row + (size_t)px * 3u;
            p[0] += (r - p[0]) * cov;
            p[1] += (g - p[1]) * cov;
            p[2] += (b - p[2]) * cov;
        }
    }
}

void ld_screen_line(
    ld_screen_t *s,
    float x0, float y0, float x1, float y1,
    float r, float g, float b, float width
) {
    if (!s || !s->px) return;
    float reach = width * 0.5f + 1.0f;
    int left = (int)floorf(fminf(x0, x1) - reach);   if (left < 0) left = 0;
    int right = (int)ceilf(fmaxf(x0, x1) + reach);   if (right > s->width) right = s->width;
    int top = (int)floorf(fminf(y0, y1) - reach);    if (top < 0) top = 0;
    int bottom = (int)ceilf(fmaxf(y0, y1) + reach);  if (bottom > s->height) bottom = s->height;
    float dx = x1 - x0;
    float dy = y1 - y0;
    float len2 = dx * dx + dy * dy;
    for (int py = top; py < bottom; py++) {
        float y = (float)py + 0.5f;
        float *row = s->px + (size_t)py * (size_t)s->width * 3u;
        for (int px = left; px < right; px++) {
            float x = (float)px + 0.5f;
            float along = 0.0f;
            if (len2 > 0.0f) {
                along = ((x - x0) * dx + (y - y0) * dy) / len2;
                if (along < 0.0f) along = 0.0f;
                if (along > 1.0f) along = 1.0f;
            }
            float dist = hypotf(x - x0 - along * dx, y - y0 - along * dy);
            float cov = width * 0.5f + 0.5f - dist;
            if (cov <= 0.0f) continue;
            if (cov > 1.0f) cov = 1.0f;
            float *p = row + (size_t)px * 3u;
            p[0] += (r - p[0]) * cov;
            p[1] += (g - p[1]) * cov;
            p[2] += (b - p[2]) * cov;
        }
    }
}

void ld_screen_light(ld_screen_t *s, float x, float y, float radius, float r, float g, float b) {
    if (!s || !s->px || radius <= 0.0f) return;
    int left = (int)floorf(x - radius);   if (left < 0) left = 0;
    int right = (int)ceilf(x + radius);   if (right > s->width) right = s->width;
    int top = (int)floorf(y - radius);    if (top < 0) top = 0;
    int bottom = (int)ceilf(y + radius);  if (bottom > s->height) bottom = s->height;
    float inv_r = 1.0f / radius;
    for (int py = top; py < bottom; py++) {
        float dy = (float)py + 0.5f - y;
        float *row = s->px + (size_t)py * (size_t)s->width * 3u;
        for (int px = left; px < right; px++) {
            float dx = (float)px + 0.5f - x;
            float fall = 1.0f - hypotf(dx, dy) * inv_r;
            if (fall <= 0.0f) continue;
            fall *= fall;
            float *p = row + (size_t)px * 3u;
            p[0] += fall * r;
            p[1] += fall * g;
            p[2] += fall * b;
        }
    }
}

static volatile sig_atomic_t g_toy_interrupted = 0;
static void toy_sig_handler(int sig) {
    (void)sig;
    g_toy_interrupted = 1;
}

typedef struct {
    ld_term_t term;
    ld_caps_t caps;
    ld_input_parser_t parser;
    ld_encoder_t *encoder;
    ld_screen_t screen;

    double period;
    float gamma;
    bool native;
    bool ui_ack;
    bool pixel_mouse;
    uint32_t serial;
    uint32_t sent;
    int in_flight;

    int win_c, win_r, win_xp, win_yp;
    double winsize_at;
    int grid_c, grid_r;
    int off_x, off_y;
    bool first;
    int last_bg, last_dr, last_hdr;
    uint32_t effects;
    int sub_x, sub_y;
    uint8_t *symbol_buf;
    size_t symbol_cap;
    uint8_t *packed_buf;
    size_t packed_cap;

    int next_finger_id;
    int active_finger_idx;
    bool finger_is_touch[LD_MAX_FINGERS];

    const char *const *quit_keys;
    size_t quit_key_count;

    uint8_t *rgb_buf;
    size_t rgb_cap;
} toy_app_t;

static void toy_grid_for_win(const toy_app_t *a, int *out_c, int *out_r) {
    int c = a->win_c;
    int r = a->win_r;
    if (!(a->native && a->caps.no_cursor_move)) {
        r -= 1;
    }
    if (r < 1) r = 1;
    ld_calculate_grid((double)c, (double)(r * 2), c, r, 0, true, a->screen.mode, out_c, out_r);
}

static void toy_setup_grid(toy_app_t *a) {
    int c = 1, r = 1;
    toy_grid_for_win(a, &c, &r);
    a->grid_c = c;
    a->grid_r = r;
    a->off_x = (a->win_c > c) ? (a->win_c - c) / 2 : 0;
    a->off_y = (a->win_r > r) ? (a->win_r - r) / 2 : 0;
    a->first = true;
    (void)screen_resize(&a->screen, c * a->sub_x, r * a->sub_y);
    const size_t dots = (size_t)a->screen.width * (size_t)a->screen.height;
    (void)ensure_buf(&a->rgb_buf, &a->rgb_cap, dots * 3u);
    if (a->screen.mode != LD_MODE_2X4 && ensure_buf(&a->symbol_buf, &a->symbol_cap, dots) &&
        ensure_buf(&a->packed_buf, &a->packed_cap, dots * 4u)) {
        a->screen.symbols = a->symbol_buf;
        memset(a->symbol_buf, LD_SYMBOL_AUTO, dots);
    } else {
        a->screen.symbols = NULL;
    }
}

static bool toy_is_quit_key(const toy_app_t *a, const char *key) {
    for (size_t i = 0; i < a->quit_key_count; i++) {
        if (strcmp(a->quit_keys[i], key) == 0) return true;
    }
    return false;
}

static void toy_locate_mouse(const toy_app_t *a, int col, int row, float *ox, float *oy) {
    float cw = 1.0f, ch = 1.0f;
    if (a->pixel_mouse && a->win_c > 0 && a->win_r > 0) {
        cw = (float)a->win_xp / (float)a->win_c;
        ch = (float)a->win_yp / (float)a->win_r;
        if (cw < 1.0f) cw = 1.0f;
        if (ch < 1.0f) ch = 1.0f;
    }
    float x = (((float)col - 0.5f) / cw - (float)a->off_x) * (float)a->sub_x;
    float y = (((float)row - 0.5f) / ch - (float)a->off_y) * (float)a->sub_y;
    float max_x = (float)a->screen.width - 0.5f;
    float max_y = (float)a->screen.height - 0.5f;
    if (x < 0.0f) x = 0.0f;
    if (x > max_x) x = max_x;
    if (y < 0.0f) y = 0.0f;
    if (y > max_y) y = max_y;
    *ox = x;
    *oy = y;
}

static void toy_locate_touch(
    const toy_app_t *a,
    float px, float py,
    float w, float h,
    float *ox, float *oy
) {
    float nx = (w > 0.0f) ? (px / w) : 0.0f;
    float ny = (h > 0.0f) ? (py / h) : 0.0f;
    float cell_x = nx * (float)a->win_c;
    float cell_y = ny * (float)a->win_r;
    float x = (cell_x - (float)a->off_x) * (float)a->sub_x;
    float y = (cell_y - (float)a->off_y) * (float)a->sub_y;
    float max_x = (float)a->screen.width - 0.5f;
    float max_y = (float)a->screen.height - 0.5f;
    if (x < 0.0f) x = 0.0f;
    if (x > max_x) x = max_x;
    if (y < 0.0f) y = 0.0f;
    if (y > max_y) y = max_y;
    *ox = x;
    *oy = y;
}

static int toy_find_active_touch(const toy_app_t *a, int touch_id) {
    for (size_t i = 0; i < a->screen.finger_count; i++) {
        if (a->finger_is_touch[i] &&
            a->screen.fingers[i].id == touch_id &&
            !a->screen.fingers[i].up) {
            return (int)i;
        }
    }
    return -1;
}

static void toy_handle_event(
    toy_app_t *a,
    const ld_input_event_t *ev,
    bool allow_input,
    double now_sec
) {
    if (ev->kind == LD_EV_UI_ACK) {
        if (a->ui_ack) {
            uint32_t done = ev->ack_id - a->serial;
            if (done > 0 && done <= a->sent) {
                int rem = (int)(a->sent - done);
                if (rem < a->in_flight) a->in_flight = rem;
            }
        }
        return;
    }
    if (ev->kind == LD_EV_DA1) {
        if (!a->ui_ack && a->in_flight > 0) {
            a->in_flight--;
        }
        return;
    }
    if (!allow_input) return;

    if (ev->kind == LD_EV_SIGINT) {
        g_toy_interrupted = 1;
        a->screen.running = false;
        return;
    }
    if (ev->kind == LD_EV_KEY) {
        if (toy_is_quit_key(a, ev->key)) {
            a->screen.running = false;
        }
        if (a->screen.key_count < LD_MAX_KEYS) {
            snprintf(a->screen.keys[a->screen.key_count], LD_KEY_LEN, "%s", ev->key);
            a->screen.key_count++;
        }
        return;
    }
    if (ev->kind == LD_EV_TOUCH) {
        float x = 0.0f, y = 0.0f;
        toy_locate_touch(a, ev->touch_x, ev->touch_y, ev->touch_w, ev->touch_h, &x, &y);
        int idx = toy_find_active_touch(a, ev->touch_id);
        if (ev->touch_state == LD_TOUCH_DOWN) {
            if (idx >= 0) {
                a->screen.fingers[idx].up = true;
            }
            if (a->screen.finger_count < LD_MAX_FINGERS) {
                size_t ni = a->screen.finger_count++;
                ld_finger_t *f = &a->screen.fingers[ni];
                memset(f, 0, sizeof(*f));
                f->id = ev->touch_id;
                f->x = x;
                f->y = y;
                f->prev_x = x;
                f->prev_y = y;
                f->down_time = now_sec;
                f->down = true;
                f->up = false;
                f->cancelled = false;
                a->finger_is_touch[ni] = true;
            }
        } else if (ev->touch_state == LD_TOUCH_MOVE) {
            if (idx >= 0) {
                a->screen.fingers[idx].x = x;
                a->screen.fingers[idx].y = y;
            } else if (a->screen.finger_count < LD_MAX_FINGERS) {
                size_t ni = a->screen.finger_count++;
                ld_finger_t *f = &a->screen.fingers[ni];
                memset(f, 0, sizeof(*f));
                f->id = ev->touch_id;
                f->x = x;
                f->y = y;
                f->prev_x = x;
                f->prev_y = y;
                f->down_time = now_sec;
                f->down = true;
                f->up = false;
                f->cancelled = false;
                a->finger_is_touch[ni] = true;
            }
        } else if (ev->touch_state == LD_TOUCH_UP || ev->touch_state == LD_TOUCH_CANCEL) {
            if (idx >= 0) {
                ld_finger_t *f = &a->screen.fingers[idx];
                f->x = x;
                f->y = y;
                f->up = true;
                f->cancelled = (ev->touch_state == LD_TOUCH_CANCEL);
            }
        }
        return;
    }
    if (ev->kind == LD_EV_MOUSE) {
        int btn = ev->mouse_btn;
        if (btn & 64) {
            if ((btn & 3) < 2) {
                a->screen.scroll += (btn & 1) ? 1 : -1;
            }
            return;
        }
        float x = 0.0f, y = 0.0f;
        toy_locate_mouse(a, ev->mouse_col, ev->mouse_row, &x, &y);
        if (!ev->mouse_pressed) {
            if (a->active_finger_idx >= 0 && (size_t)a->active_finger_idx < a->screen.finger_count) {
                a->screen.fingers[a->active_finger_idx].x = x;
                a->screen.fingers[a->active_finger_idx].y = y;
                a->screen.fingers[a->active_finger_idx].up = true;
            }
            a->active_finger_idx = -1;
        } else if (btn & 32) {
            if (a->active_finger_idx >= 0 && (size_t)a->active_finger_idx < a->screen.finger_count) {
                a->screen.fingers[a->active_finger_idx].x = x;
                a->screen.fingers[a->active_finger_idx].y = y;
            }
        } else if ((btn & 3) == 0) {
            if (a->active_finger_idx >= 0 && (size_t)a->active_finger_idx < a->screen.finger_count) {
                a->screen.fingers[a->active_finger_idx].up = true;
            }
            if (a->screen.finger_count < LD_MAX_FINGERS) {
                size_t idx = a->screen.finger_count++;
                ld_finger_t *f = &a->screen.fingers[idx];
                memset(f, 0, sizeof(*f));
                f->id = a->next_finger_id++;
                f->x = x;
                f->y = y;
                f->prev_x = x;
                f->prev_y = y;
                f->down_time = now_sec;
                f->down = true;
                f->up = false;
                f->cancelled = false;
                a->finger_is_touch[idx] = false;
                a->active_finger_idx = (int)idx;
            }
        }
    }
}

static void toy_pump(toy_app_t *a, double timeout_sec, bool allow_input) {
    uint8_t buf[4096];
    ld_input_event_t evs[64];
    for (int iter = 0; iter < 64; iter++) {
        ssize_t n = ld_term_read(&a->term, buf, sizeof(buf), timeout_sec);
        if (n <= 0) break;
        double now = ld_monotonic_sec();
        size_t cnt = ld_input_parser_feed(&a->parser, buf, (size_t)n, now, evs, 64);
        for (size_t k = 0; k < cnt; k++) {
            toy_handle_event(a, &evs[k], allow_input, now);
        }
        timeout_sec = 0.0;
    }
    if (allow_input) {
        double now = ld_monotonic_sec();
        ld_input_event_t esc_ev;
        if (ld_input_parser_flush_esc(&a->parser, now, &esc_ev) > 0) {
            toy_handle_event(a, &esc_ev, true, now);
        }
    }
}

static size_t format_fence(bool ui_ack, uint32_t serial, uint32_t sent, char buf[64]) {
    if (ui_ack) {
        int n = snprintf(buf, 64, "\x1b_Lv=1,a=k,i=%u\x1b\\", serial + sent);
        return n > 0 ? (size_t)n : 0;
    }
    memcpy(buf, "\x1b[c", 3);
    return 3;
}

static void toy_send_frame(toy_app_t *a) {
    ld_dither_f32_to_u8_neon(
        a->screen.px, a->rgb_buf, a->screen.width, a->screen.height, a->gamma
    );

    const uint8_t *pkt = NULL;
    size_t pkt_len = 0;
    int rc = 0;

    if (!a->native) {
        rc = ld_encode_ansi_frame(
            a->encoder, a->rgb_buf, a->grid_c, a->grid_r, a->screen.mode,
            a->win_c, a->win_r, true, a->first, &pkt, &pkt_len
        );
    } else {
        int bg = 0, dr = 0, hdr = 0;
        if (a->caps.ambient_bg) {
            bg = ld_encode_bg_scale(a->screen.glow);
            dr = ld_encode_dot_radius_pct(a->screen.dot_radius);
            hdr = (a->caps.hdr && a->screen.mode == LD_MODE_2X4) ? ld_encode_hdr_peak(a->screen.hdr) : 0;
        }
        bool style_changed = !a->first && a->caps.ambient_bg &&
                             (bg != a->last_bg || dr != a->last_dr || hdr != a->last_hdr);
        ld_frame_opts_t opts;
        memset(&opts, 0, sizeof(opts));
        opts.cols = a->grid_c;
        opts.rows = a->grid_r;
        opts.mode = a->screen.mode;
        opts.first = a->first;
        opts.use_zlib = a->caps.zlib;
        opts.block_id = 1;
        opts.no_cursor_move = a->caps.no_cursor_move;
        opts.bg_scale = bg;
        opts.dot_radius_pct = dr;
        opts.hdr_peak = hdr;
        opts.emit_style_on_update = style_changed;
        opts.effects = a->effects;
        opts.emit_hdr_on_update = a->caps.hdr;
        opts.term_cols = a->win_c;
        opts.term_rows = a->win_r;
        opts.alt_screen = true;
        opts.emit_prefix = true;

        const size_t dots = (size_t)a->screen.width * (size_t)a->screen.height;
        const uint8_t *payload = a->rgb_buf;
        size_t payload_len = dots * 3u;
        if (a->screen.mode != LD_MODE_2X4) {
            if (!a->screen.symbols) return;
            ld_pack_symbols_neon(a->rgb_buf, a->packed_buf, dots, a->screen.mode);
            for (size_t i = 0; i < dots; i++) {
                if (a->screen.symbols[i] <= LD_SYMBOL_STAR) a->packed_buf[i * 4u] = a->screen.symbols[i];
            }
            payload = a->packed_buf;
            payload_len = dots * 4u;
        }

        rc = ld_encode_luma_frame(
            a->encoder, payload, payload_len,
            &opts, &pkt, &pkt_len
        );
        a->last_bg = bg;
        a->last_dr = dr;
        a->last_hdr = hdr;
    }
    a->first = false;
    if (rc != 0 || !pkt) return;

    a->sent++;
    a->in_flight++;
    char fence[64];
    size_t fence_len = format_fence(a->ui_ack, a->serial, a->sent, fence);
    struct iovec iov[2] = {
        { .iov_base = (void *)pkt, .iov_len = pkt_len },
        { .iov_base = fence, .iov_len = fence_len },
    };
    if (ld_writev_all(a->term.out_fd, iov, 2) != 0) {
        a->screen.running = false;
    }
}

int ld_run(ld_draw_fn draw, void *userdata, const ld_run_opts_t *in_opts) {
    if (!draw) return -1;
    ld_run_opts_t opts = in_opts ? *in_opts : ld_run_opts_default();
    if (opts.fps <= 0.0) opts.fps = 30.0;
    if (opts.glow < 0.0f) opts.glow = LD_DEFAULT_BG_TINT;
    if (opts.dot_radius <= 0.0f) opts.dot_radius = LD_DEFAULT_DOT_RADIUS;

    static const char *const DEFAULT_QUIT[2] = { "q", "esc" };

    toy_app_t *a = (toy_app_t *)calloc(1, sizeof(*a));
    if (!a) return -1;
    ld_term_init(&a->term, STDIN_FILENO, STDOUT_FILENO);
    if (!a->term.interactive) {
        fprintf(stderr, "lumadots needs an interactive terminal\n");
        free(a);
        return -1;
    }

    g_toy_interrupted = 0;
    struct sigaction sa, old_int, old_term, old_hup;
    memset(&sa, 0, sizeof(sa));
    sa.sa_handler = toy_sig_handler;
    sigaction(SIGINT, &sa, &old_int);
    sigaction(SIGTERM, &sa, &old_term);
    sigaction(SIGHUP, &sa, &old_hup);

    a->encoder = ld_encoder_create();
    if (!a->encoder) {
        free(a);
        return -1;
    }
    ld_input_parser_init(&a->parser, true);
    a->active_finger_idx = -1;
    a->winsize_at = -1e18;
    a->period = 1.0 / opts.fps;
    a->quit_keys = opts.quit_keys ? opts.quit_keys : DEFAULT_QUIT;
    a->quit_key_count = opts.quit_keys ? opts.quit_key_count : 2u;

    bool auto_restore = false;
    bool mouse_base_on = false;
    bool mouse_ext_on = false;
    bool raw_touch_on = false;

    if (ld_term_enter_raw(&a->term) != 0) {
        ld_encoder_destroy(a->encoder);
        free(a);
        return -1;
    }

    static const char ENTER_SEQ[] = "\x1b[?1049h\x1b[48;2;0;0;0m\x1b[2J\x1b[H\x1b[?25l\x1b[?1000h\x1b[?1006h";
    (void)ld_write_all(a->term.out_fd, ENTER_SEQ, sizeof(ENTER_SEQ) - 1);
    mouse_base_on = true;

    a->caps = ld_probe_caps_raw(&a->term, 0.15);
    if (opts.landscape && (a->caps.orient || !a->caps.ok)) {
        auto_restore = true;
        int lc = 0, lr = 0;
        ld_landscape_size(&a->term, LD_DEFAULT_LANDSCAPE_TIMEOUT, &lc, &lr);
    }

    a->native = a->caps.ok && a->caps.frame_update && ((a->caps.layouts & (opts.mode == LD_MODE_2X4 ? LD_LAYOUT_2X4 : LD_LAYOUT_1X2)) != 0);
    a->ui_ack = a->native && a->caps.ui_ack;
    a->serial = a->ui_ack ? (uint32_t)(ld_monotonic_ns() & 0x3FFFFFFFULL) : 0u;
    a->gamma = (isnan(opts.gamma) || opts.gamma <= 0.0f)
                   ? (opts.mode == LD_MODE_2X4 ? ld_base_gamma(&a->caps, opts.round_dots) : LD_CIRCLE_GAMMA)
                   : opts.gamma;

    ld_term_winsize(&a->term, &a->win_c, &a->win_r, &a->win_xp, &a->win_yp);
    a->pixel_mouse = a->caps.ok && a->win_xp > 0 && a->win_yp > 0;

    a->screen.glow = opts.glow;
    a->screen.dot_radius = opts.dot_radius;
    a->screen.hdr = opts.hdr;
    a->screen.caps = a->caps;
    a->screen._out_fd = a->term.out_fd;
    a->screen._haptic_ready = true;
    a->screen._last_haptic_sec = -1e18;
    a->effects = opts.mode != LD_MODE_2X4 ? 0u
        : ((opts.round_dots && a->caps.round_dots ? LD_EFFECT_ROUND : 0u) |
           (opts.halftone && a->caps.halftone ? LD_EFFECT_HALFTONE : 0u) |
           (opts.no_fade && a->caps.effects ? LD_EFFECT_NO_FADE : 0u));
    a->screen.mode = opts.mode;
    a->sub_x = opts.mode == LD_MODE_2X4 ? LD_DOTS_X : 1;
    a->sub_y = opts.mode == LD_MODE_2X4 ? LD_DOTS_Y : 2;
    a->screen.running = true;
    toy_setup_grid(a);

    if (a->pixel_mouse) {
        static const char MON[] = "\x1b[?1002h\x1b[?1016h";
        (void)ld_write_all(a->term.out_fd, MON, sizeof(MON) - 1);
    } else {
        static const char MON[] = "\x1b[?1002h";
        (void)ld_write_all(a->term.out_fd, MON, sizeof(MON) - 1);
    }
    mouse_ext_on = true;
    if (a->caps.raw_touch) {
        (void)ld_raw_touch_mode(a->term.out_fd, true);
        raw_touch_on = true;
        a->screen.raw_touch = true;
    }

    double previous = ld_monotonic_sec() - a->period;
    double due = ld_monotonic_sec();
    double stalled_at = -1.0;
    double t_acc = 0.0;

    while (a->screen.running && !g_toy_interrupted) {
        double now = ld_monotonic_sec();
        if (a->in_flight >= LD_MAX_IN_FLIGHT) {
            if (stalled_at < 0.0) {
                stalled_at = now;
            } else if (now - stalled_at >= LD_ACK_TIMEOUT_SECONDS) {
                stalled_at = now;
                char fence[64];
                size_t flen = format_fence(a->ui_ack, a->serial, a->sent, fence);
                (void)ld_write_all(a->term.out_fd, fence, flen);
            }
            toy_pump(a, 0.05, true);
            if (a->term.input_eof) break;
            continue;
        }
        stalled_at = -1.0;
        double wait = due - now;
        if (wait < 0.0) wait = 0.0;
        if (wait > 0.05) wait = 0.05;
        toy_pump(a, wait, true);
        if (a->term.input_eof || !a->screen.running || g_toy_interrupted) break;

        now = ld_monotonic_sec();
        if (now < due) continue;
        due = (now - due < a->period) ? (due + a->period) : (now + a->period);


        int nc = 0, nr = 0, nxp = 0, nyp = 0;
        ld_term_winsize(&a->term, &nc, &nr, &nxp, &nyp);
        if (nc != a->win_c || nr != a->win_r || nxp != a->win_xp || nyp != a->win_yp) {
            a->win_c = nc; a->win_r = nr; a->win_xp = nxp; a->win_yp = nyp;
            a->winsize_at = now;
        } else if (a->winsize_at > -1e17 && (now - a->winsize_at) >= LD_DEFAULT_RESIZE_DEBOUNCE) {
            a->winsize_at = -1e18;
            for (size_t i = 0; i < a->screen.finger_count; i++) {
                a->screen.fingers[i].up = true;
            }
            a->active_finger_idx = -1;
            toy_setup_grid(a);
        }

        double dt = now - previous;
        if (dt < 1e-3) dt = 1e-3;
        if (dt > LD_MAX_STEP_SECONDS) dt = LD_MAX_STEP_SECONDS;
        a->screen.dt = dt;
        previous = now;
        t_acc += dt;

        for (size_t i = 0; i < a->screen.finger_count; i++) {
            ld_finger_t *f = &a->screen.fingers[i];
            f->dx = f->x - f->prev_x;
            f->dy = f->y - f->prev_y;
            double age = now - f->down_time;
            f->age = age > 0.0 ? (float)age : 0.0f;
        }

        draw(&a->screen, t_acc, userdata);
        if (!a->screen.running || g_toy_interrupted) break;

        toy_send_frame(a);
        if (a->screen.symbols) {
            memset(a->screen.symbols, LD_SYMBOL_AUTO, (size_t)a->screen.width * (size_t)a->screen.height);
        }
        a->screen.frame++;
        a->screen.resized = false;
        a->screen.key_count = 0;
        a->screen.scroll = 0;


        size_t widx = 0;
        int new_active = -1;
        for (size_t i = 0; i < a->screen.finger_count; i++) {
            if (!a->screen.fingers[i].up) {
                ld_finger_t f = a->screen.fingers[i];
                f.down = false;
                f.prev_x = f.x;
                f.prev_y = f.y;
                f.dx = 0.0f;
                f.dy = 0.0f;
                if ((int)i == a->active_finger_idx) {
                    new_active = (int)widx;
                }
                a->screen.fingers[widx] = f;
                a->finger_is_touch[widx] = a->finger_is_touch[i];
                widx++;
            }
        }
        a->screen.finger_count = widx;
        a->active_finger_idx = new_active;
    }


    if (raw_touch_on || a->caps.raw_touch) {
        (void)ld_raw_touch_mode(a->term.out_fd, false);
    }
    if (mouse_ext_on) {
        if (a->pixel_mouse) {
            static const char MOFF[] = "\x1b[?1016l\x1b[?1002l";
            (void)ld_write_all(a->term.out_fd, MOFF, sizeof(MOFF) - 1);
        } else {
            static const char MOFF[] = "\x1b[?1002l";
            (void)ld_write_all(a->term.out_fd, MOFF, sizeof(MOFF) - 1);
        }
    }

    double drain_start = ld_monotonic_sec();
    for (;;) {
        bool pending = (a->in_flight > 0 || ld_input_parser_has_partial(&a->parser));
        double left = (pending ? 0.5 : LD_DRAIN_SECONDS) - (ld_monotonic_sec() - drain_start);
        if (left <= 0.0 || a->term.input_eof) break;
        toy_pump(a, left < 0.05 ? left : 0.05, false);
    }

    if (auto_restore) {
        (void)ld_orient(a->term.out_fd, "auto");
    }
    if (mouse_base_on) {
        static const char EXIT_SEQ[] = "\x1b[?1006l\x1b[?1000l\x1b[0m\x1b[?1049l\x1b[39m\x1b[?25h";
        (void)ld_write_all(a->term.out_fd, EXIT_SEQ, sizeof(EXIT_SEQ) - 1);
    }
    ld_term_restore_raw(&a->term);

    sigaction(SIGINT, &old_int, NULL);
    sigaction(SIGTERM, &old_term, NULL);
    sigaction(SIGHUP, &old_hup, NULL);

    free(a->screen.px);
    free(a->rgb_buf);
    free(a->symbol_buf);
    free(a->packed_buf);
    ld_encoder_destroy(a->encoder);
    free(a);
    return 0;
}
