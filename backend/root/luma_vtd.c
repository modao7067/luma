// SPDX-License-Identifier: GPL-3.0-only
#define _GNU_SOURCE
#include <ctype.h>
#include <dirent.h>
#include <errno.h>
#include <fcntl.h>
#include <pty.h>
#include <signal.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/epoll.h>
#include <sys/ioctl.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/timerfd.h>
#include <sys/un.h>
#include <sys/wait.h>
#include <termios.h>
#include <time.h>
#include <unistd.h>
#include <ghostty/vt.h>

#ifndef LUMA_VTD_ABI_ID
#define LUMA_VTD_ABI_ID "58deb5fb9250-dev"
#endif

#define VTD_PROTO_VERSION 4
#define MAX_WINDOWS 16
#define MAX_CLIENTS 64
#define MAX_FRAME_IN (256u * 1024u + 64u)
#define CLIENT_OUT_CAP_LIVE (4u * 1024u * 1024u)
#define CLIENT_OUT_CAP_SNAP (32u * 1024u * 1024u)
#define PTY_OUT_CAP (512u * 1024u)
#define SNAP_CHUNK_MAX (65536u)
#define SCROLLBACK_BYTES_PER_WIN (8u * 1024u * 1024u)
#define SCROLLBACK_LINES_PER_WIN 10000u
#define GLOBAL_RESIDENT_CAP_BYTES (128ULL * 1024ULL * 1024ULL)
#define CONTINUATION_MAX_BYTES (64u * 1024u)
#define IDLE_COMPRESS_MS 10000ULL
#define IDLE_EXIT_MS 5000ULL
#define MAX_PTY_READ_PER_TICK (128u * 1024u)

#define FRAME_HELLO 0x01
#define FRAME_HELLO_OK 0x02
#define FRAME_CREATE 0x03
#define FRAME_ATTACH 0x04
#define FRAME_ATTACH_META 0x05
#define FRAME_SNAP_CHUNK 0x06
#define FRAME_SNAP_END 0x07
#define FRAME_STREAM_EVT 0x08
#define FRAME_INPUT 0x09
#define FRAME_RESIZE_REQ 0x0A
#define FRAME_APPEARANCE_REQ 0x0B
#define FRAME_RESNAP_REQUIRED 0x0C
#define FRAME_SCROLL_REQ 0x0D
#define FRAME_CREATED 0x0F
#define FRAME_ERROR 0x10
#define FRAME_RENAME 0x11
#define FRAME_INSPECT 0x12
#define FRAME_INFO 0x13
#define FRAME_CLOSE 0x14
#define FRAME_CLOSED 0x15
#define FRAME_EXIT_EVT 0x16
#define FRAME_STATE_EVT 0x17

#define MAX_STATUS_RECS 64
#define RESNAP_TIMEOUT_MS 5000ULL
#define PTY_PAUSE_MAX_MS 2000ULL

#define EVT_BYTES 1
#define EVT_RESIZE_APPLIED 2
#define EVT_APPEARANCE_APPLIED 3
#define EVT_EXIT 4

int luma_open_frame_file(const uint8_t *path, size_t len) {
    (void)path;
    (void)len;
    return -1;
}

static uint64_t now_ms(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (uint64_t)ts.tv_sec * 1000ULL + (uint64_t)(ts.tv_nsec / 1000000ULL);
}

static void put_u16le(uint8_t *p, uint16_t v) {
    p[0] = (uint8_t)(v & 0xffu);
    p[1] = (uint8_t)((v >> 8) & 0xffu);
}

static void put_u32le(uint8_t *p, uint32_t v) {
    p[0] = (uint8_t)(v & 0xffu);
    p[1] = (uint8_t)((v >> 8) & 0xffu);
    p[2] = (uint8_t)((v >> 16) & 0xffu);
    p[3] = (uint8_t)((v >> 24) & 0xffu);
}

static void put_u64le(uint8_t *p, uint64_t v) {
    for (int i = 0; i < 8; i++) p[i] = (uint8_t)((v >> (i * 8)) & 0xffu);
}

static uint16_t get_u16le(const uint8_t *p) {
    return (uint16_t)p[0] | ((uint16_t)p[1] << 8);
}

static uint32_t get_u32le(const uint8_t *p) {
    return (uint32_t)p[0] | ((uint32_t)p[1] << 8) |
           ((uint32_t)p[2] << 16) | ((uint32_t)p[3] << 24);
}

static bool ct_equal(const char *a, const char *b) {
    size_t la = strlen(a), lb = strlen(b);
    if (la != lb) return false;
    uint8_t diff = 0;
    for (size_t i = 0; i < la; i++) diff |= (uint8_t)(a[i] ^ b[i]);
    return diff == 0;
}

typedef struct {
    uint8_t *data;
    size_t len;
    size_t cap;
} ByteBuf;

static bool bb_reserve(ByteBuf *b, size_t extra) {
    if (extra > SIZE_MAX - b->len) return false;
    size_t need = b->len + extra;
    if (need <= b->cap) return true;
    size_t ncap = b->cap ? b->cap : 4096u;
    while (ncap < need) {
        if (ncap > SIZE_MAX / 2u) { ncap = need; break; }
        ncap *= 2u;
    }
    uint8_t *grown = (uint8_t *)realloc(b->data, ncap);
    if (!grown) return false;
    b->data = grown;
    b->cap = ncap;
    return true;
}

static bool bb_append(ByteBuf *b, const void *src, size_t n) {
    if (n == 0) return true;
    if (!bb_reserve(b, n)) return false;
    memcpy(b->data + b->len, src, n);
    b->len += n;
    return true;
}

static void bb_consume(ByteBuf *b, size_t n) {
    if (n >= b->len) {
        b->len = 0;
        if (b->cap > 256u * 1024u) {
            free(b->data);
            b->data = NULL;
            b->cap = 0;
        }
        return;
    }
    memmove(b->data, b->data + n, b->len - n);
    b->len -= n;
}

static void bb_free(ByteBuf *b) {
    free(b->data);
    b->data = NULL;
    b->len = b->cap = 0;
}

static bool jb_puts(ByteBuf *b, const char *s) {
    return bb_append(b, s, strlen(s));
}

static bool jb_escape_bytes(ByteBuf *b, const uint8_t *s, size_t n) {
    if (!jb_puts(b, "\"")) return false;
    for (size_t i = 0; i < n; i++) {
        uint8_t ch = s[i];
        char esc[8];
        if (ch == '"') { if (!jb_puts(b, "\\\"")) return false; }
        else if (ch == '\\') { if (!jb_puts(b, "\\\\")) return false; }
        else if (ch == '\n') { if (!jb_puts(b, "\\n")) return false; }
        else if (ch == '\r') { if (!jb_puts(b, "\\r")) return false; }
        else if (ch == '\t') { if (!jb_puts(b, "\\t")) return false; }
        else if (ch < 0x20) {
            snprintf(esc, sizeof(esc), "\\u%04x", (unsigned)ch);
            if (!jb_puts(b, esc)) return false;
        } else {
            if (!bb_append(b, &ch, 1)) return false;
        }
    }
    return jb_puts(b, "\"");
}

static bool jb_escape(ByteBuf *b, const char *s) {
    if (!s) s = "";
    return jb_escape_bytes(b, (const uint8_t *)s, strlen(s));
}

static bool jb_i64(ByteBuf *b, int64_t v) {
    char tmp[32];
    int n = snprintf(tmp, sizeof(tmp), "%lld", (long long)v);
    return n > 0 && bb_append(b, tmp, (size_t)n);
}

static bool jb_u64(ByteBuf *b, uint64_t v) {
    char tmp[32];
    int n = snprintf(tmp, sizeof(tmp), "%llu", (unsigned long long)v);
    return n > 0 && bb_append(b, tmp, (size_t)n);
}

static const char *json_skip_ws(const char *p, const char *end) {
    while (p < end && (*p == ' ' || *p == '\t' || *p == '\r' || *p == '\n')) p++;
    return p;
}

static const char *json_skip_value(const char *p, const char *end);

static const char *json_parse_string(const char *p, const char *end, ByteBuf *out) {
    if (p >= end || *p != '"') return NULL;
    p++;
    while (p < end) {
        char c = *p++;
        if (c == '"') return p;
        if (c == '\\') {
            if (p >= end) return NULL;
            char e = *p++;
            uint8_t ch = 0;
            if (e == '"' || e == '\\' || e == '/') ch = (uint8_t)e;
            else if (e == 'b') ch = '\b';
            else if (e == 'f') ch = '\f';
            else if (e == 'n') ch = '\n';
            else if (e == 'r') ch = '\r';
            else if (e == 't') ch = '\t';
            else if (e == 'u') {
                if (end - p < 4) return NULL;
                unsigned cp = 0;
                for (int i = 0; i < 4; i++) {
                    char h = p[i];
                    unsigned d;
                    if (h >= '0' && h <= '9') d = (unsigned)(h - '0');
                    else if (h >= 'a' && h <= 'f') d = (unsigned)(h - 'a' + 10);
                    else if (h >= 'A' && h <= 'F') d = (unsigned)(h - 'A' + 10);
                    else return NULL;
                    cp = (cp << 4) | d;
                }
                p += 4;
                if (cp >= 0xD800 && cp <= 0xDBFF && end - p >= 6 && p[0] == '\\' && p[1] == 'u') {
                    unsigned lo = 0;
                    bool ok = true;
                    for (int i = 0; i < 4; i++) {
                        char h = p[2 + i];
                        unsigned d;
                        if (h >= '0' && h <= '9') d = (unsigned)(h - '0');
                        else if (h >= 'a' && h <= 'f') d = (unsigned)(h - 'a' + 10);
                        else if (h >= 'A' && h <= 'F') d = (unsigned)(h - 'A' + 10);
                        else { ok = false; break; }
                        lo = (lo << 4) | d;
                    }
                    if (ok && lo >= 0xDC00 && lo <= 0xDFFF) {
                        cp = 0x10000u + (((cp - 0xD800u) << 10) | (lo - 0xDC00u));
                        p += 6;
                    }
                }
                if (out) {
                    uint8_t utf[4];
                    size_t un = 0;
                    if (cp < 0x80) { utf[0] = (uint8_t)cp; un = 1; }
                    else if (cp < 0x800) {
                        utf[0] = (uint8_t)(0xC0 | (cp >> 6));
                        utf[1] = (uint8_t)(0x80 | (cp & 0x3F));
                        un = 2;
                    } else if (cp < 0x10000) {
                        utf[0] = (uint8_t)(0xE0 | (cp >> 12));
                        utf[1] = (uint8_t)(0x80 | ((cp >> 6) & 0x3F));
                        utf[2] = (uint8_t)(0x80 | (cp & 0x3F));
                        un = 3;
                    } else {
                        utf[0] = (uint8_t)(0xF0 | (cp >> 18));
                        utf[1] = (uint8_t)(0x80 | ((cp >> 12) & 0x3F));
                        utf[2] = (uint8_t)(0x80 | ((cp >> 6) & 0x3F));
                        utf[3] = (uint8_t)(0x80 | (cp & 0x3F));
                        un = 4;
                    }
                    if (!bb_append(out, utf, un)) return NULL;
                }
                continue;
            } else {
                return NULL;
            }
            if (out && !bb_append(out, &ch, 1)) return NULL;
        } else {
            if (out && !bb_append(out, &c, 1)) return NULL;
        }
    }
    return NULL;
}

static const char *json_skip_value(const char *p, const char *end) {
    p = json_skip_ws(p, end);
    if (p >= end) return NULL;
    if (*p == '"') return json_parse_string(p, end, NULL);
    if (*p == '{') {
        p++;
        p = json_skip_ws(p, end);
        if (p < end && *p == '}') return p + 1;
        while (p < end) {
            p = json_skip_ws(p, end);
            p = json_parse_string(p, end, NULL);
            if (!p) return NULL;
            p = json_skip_ws(p, end);
            if (p >= end || *p != ':') return NULL;
            p = json_skip_value(p + 1, end);
            if (!p) return NULL;
            p = json_skip_ws(p, end);
            if (p < end && *p == ',') { p++; continue; }
            if (p < end && *p == '}') return p + 1;
            return NULL;
        }
        return NULL;
    }
    if (*p == '[') {
        p++;
        p = json_skip_ws(p, end);
        if (p < end && *p == ']') return p + 1;
        while (p < end) {
            p = json_skip_value(p, end);
            if (!p) return NULL;
            p = json_skip_ws(p, end);
            if (p < end && *p == ',') { p++; continue; }
            if (p < end && *p == ']') return p + 1;
            return NULL;
        }
        return NULL;
    }
    while (p < end && *p != ',' && *p != '}' && *p != ']' &&
           *p != ' ' && *p != '\t' && *p != '\r' && *p != '\n') p++;
    return p;
}

static const char *json_find_field(const char *obj, size_t len, const char *key, size_t *out_len) {
    const char *p = obj, *end = obj + len;
    p = json_skip_ws(p, end);
    if (p >= end || *p != '{') return NULL;
    p++;
    p = json_skip_ws(p, end);
    if (p < end && *p == '}') return NULL;
    ByteBuf kbuf = {0};
    while (p < end) {
        p = json_skip_ws(p, end);
        kbuf.len = 0;
        p = json_parse_string(p, end, &kbuf);
        if (!p) { bb_free(&kbuf); return NULL; }
        p = json_skip_ws(p, end);
        if (p >= end || *p != ':') { bb_free(&kbuf); return NULL; }
        const char *val_start = json_skip_ws(p + 1, end);
        const char *val_end = json_skip_value(val_start, end);
        if (!val_end) { bb_free(&kbuf); return NULL; }
        if (kbuf.len == strlen(key) && memcmp(kbuf.data, key, kbuf.len) == 0) {
            bb_free(&kbuf);
            if (out_len) *out_len = (size_t)(val_end - val_start);
            return val_start;
        }
        p = json_skip_ws(val_end, end);
        if (p < end && *p == ',') { p++; continue; }
        break;
    }
    bb_free(&kbuf);
    return NULL;
}

static bool json_get_str(const char *obj, size_t len, const char *key, ByteBuf *out) {
    size_t vlen = 0;
    const char *v = json_find_field(obj, len, key, &vlen);
    if (!v || vlen < 2 || *v != '"') return false;
    out->len = 0;
    if (!json_parse_string(v, v + vlen, out)) return false;
    uint8_t zero = 0;
    if (!bb_append(out, &zero, 1)) return false;
    out->len--;
    return true;
}

static bool json_get_i64(const char *obj, size_t len, const char *key, int64_t *out) {
    size_t vlen = 0;
    const char *v = json_find_field(obj, len, key, &vlen);
    if (!v || vlen == 0) return false;
    char tmp[64];
    if (vlen >= sizeof(tmp)) return false;
    memcpy(tmp, v, vlen);
    tmp[vlen] = '\0';
    char *ep = NULL;
    errno = 0;
    long long val = strtoll(tmp, &ep, 10);
    if (errno != 0 || ep == tmp || *ep != '\0') return false;
    *out = (int64_t)val;
    return true;
}

static bool json_get_bool(const char *obj, size_t len, const char *key, bool *out) {
    size_t vlen = 0;
    const char *v = json_find_field(obj, len, key, &vlen);
    if (!v) return false;
    if (vlen == 4 && memcmp(v, "true", 4) == 0) { *out = true; return true; }
    if (vlen == 5 && memcmp(v, "false", 5) == 0) { *out = false; return true; }
    return false;
}

static size_t json_get_i32_array(const char *obj, size_t len, const char *key, int32_t *out, size_t max_n) {
    size_t vlen = 0;
    const char *v = json_find_field(obj, len, key, &vlen);
    if (!v || vlen < 2 || *v != '[') return 0;
    const char *p = v + 1, *end = v + vlen - 1;
    size_t count = 0;
    while (p < end && count < max_n) {
        p = json_skip_ws(p, end);
        if (p >= end) break;
        char *ep = NULL;
        long val = strtol(p, &ep, 10);
        if (ep == p) break;
        out[count++] = (int32_t)val;
        p = json_skip_ws(ep, end);
        if (p < end && *p == ',') p++;
    }
    return count;
}

typedef struct VtdServer VtdServer;
typedef struct VtdWindow VtdWindow;
typedef struct VtdClient VtdClient;

typedef struct {
    pid_t pid;
    uint64_t start_time;
} ProcIdent;

typedef struct {
    char id[129];
    char app[65];
    char title[129];
    char msg[193];
    GhosttyProgramStatusState state;
    GhosttyProgramStatusKind kind;
    int8_t progress;
    uint64_t seq;
} VtdStatusRec;

struct VtdWindow {
    char id[33];
    char name[129];
    int pty_fd;
    pid_t child_pid;
    bool running;
    int exit_code;
    uint16_t cols, rows, cell_w, cell_h, pixel_width;
    int osc133_state;
    int cmd_state;
    int status_kind;
    int status_progress;
    char status_app[65];
    char status_msg[193];
    VtdStatusRec status_recs[MAX_STATUS_RECS];
    size_t status_rec_count;
    uint64_t status_seq;
    bool state_dirty;
    uint64_t last_state_hash;
    bool scrollback_tightened;
    bool dark_scheme;
    uint32_t fg_rgb;
    uint32_t bg_rgb;
    GhosttyTerminal vt;
    uint64_t next_seq;
    ByteBuf pty_out;
    bool pty_in_epoll;
    bool pty_epoll_out;
    bool pty_paused;
    uint64_t pty_pause_deadline_ms;
    uint64_t last_activity;
    uint64_t compress_due_ms;
    uint64_t last_touch_ms;
    bool closing;
    bool close_killed;
    uint64_t close_due_ms;
    uint64_t close_deadline_ms;
    int close_req_id;
    VtdClient *close_requester;
    ProcIdent *close_procs;
    size_t close_proc_count;
    VtdClient *attached;
    VtdServer *srv;
};

struct VtdClient {
    int fd;
    bool auth;
    bool is_attach;
    bool epoll_out;
    bool live;
    bool sending_snap;
    bool ui_ack;
    uint32_t attach_gen;
    uint64_t resnap_deadline_ms;
    VtdWindow *window;
    ByteBuf in_buf;
    ByteBuf out_buf;
    size_t out_off;
    VtdServer *srv;
};

struct VtdServer {
    int epoll_fd;
    int listen_fd;
    int timer_fd;
    int wake_r;
    int wake_w;
    uid_t allowed_uid;
    char token[128];
    char lang[8];
    uint64_t mem_cap_bytes;
    size_t live_out_cap;
    uint64_t idle_compress_ms;
    VtdWindow *windows[MAX_WINDOWS];
    size_t window_count;
    VtdClient *clients[MAX_CLIENTS];
    size_t client_count;
    uint64_t idle_since_ms;
    uint64_t armed_deadline_ms;
    bool stop;
};

static int g_wake_w = -1;

static void on_sigchld(int sig) {
    (void)sig;
    int saved = errno;
    uint8_t b = 1;
    if (g_wake_w >= 0) {
        ssize_t ignored = write(g_wake_w, &b, 1);
        (void)ignored;
    }
    errno = saved;
}

static bool is_valid_win_id(const char *s) {
    if (strlen(s) != 32) return false;
    for (int i = 0; i < 32; i++) {
        char c = s[i];
        if (!((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f'))) return false;
    }
    return true;
}

static bool valid_dims(int64_t cols, int64_t rows, int64_t cw, int64_t ch) {
    if (cols < 4 || cols > 1000 || rows < 2 || rows > 1000) return false;
    if (cw < 0 || cw > 4096 || ch < 0 || ch > 4096) return false;
    if (cols * cw > 65535 || rows * ch > 65535) return false;
    return true;
}

static void epoll_update(VtdServer *s, int fd, uint32_t events, void *ptr) {
    struct epoll_event ev;
    ev.events = events;
    ev.data.ptr = ptr;
    epoll_ctl(s->epoll_fd, EPOLL_CTL_MOD, fd, &ev);
}

static size_t client_out_pending(const VtdClient *c) {
    return c->out_buf.len - c->out_off;
}

static void client_out_compact(VtdClient *c, size_t extra) {
    if (c->out_off == 0) return;
    size_t remain = c->out_buf.len - c->out_off;
    if (remain == 0) {
        c->out_buf.len = 0;
        c->out_off = 0;
        if (c->out_buf.cap > 2u * 1024u * 1024u) {
            free(c->out_buf.data);
            c->out_buf.data = NULL;
            c->out_buf.cap = 0;
        }
        return;
    }
    if (extra <= c->out_buf.cap - c->out_buf.len) return;
    memmove(c->out_buf.data, c->out_buf.data + c->out_off, remain);
    c->out_buf.len = remain;
    c->out_off = 0;
}

static void client_update_epoll(VtdClient *c) {
    if (c->fd < 0) return;
    bool want_out = client_out_pending(c) > 0;
    if (want_out == c->epoll_out) return;
    c->epoll_out = want_out;
    epoll_update(c->srv, c->fd, EPOLLIN | (want_out ? EPOLLOUT : 0), c);
}

static void rearm_timer(VtdServer *s);

static void window_update_pty_epoll(VtdWindow *w) {
    if (w->pty_fd < 0) {
        w->pty_paused = false;
        w->pty_pause_deadline_ms = 0;
        return;
    }
    bool want_out = w->pty_out.len > 0;
    size_t high = w->srv->live_out_cap / 2 - 64;
    if (high > 1536 * 1024) high = 1536 * 1024;
    VtdClient *c = w->attached;
    bool paused = c && c->live && c->ui_ack && client_out_pending(c) >= (w->pty_paused ? high / 3 : high);
    uint32_t events = (paused ? 0 : EPOLLIN) | (want_out ? EPOLLOUT : 0);
    if (events == 0) {
        if (w->pty_in_epoll) {
            epoll_ctl(w->srv->epoll_fd, EPOLL_CTL_DEL, w->pty_fd, NULL);
            w->pty_in_epoll = false;
        }
    } else if (!w->pty_in_epoll) {
        struct epoll_event ev;
        ev.events = events;
        ev.data.ptr = w;
        if (epoll_ctl(w->srv->epoll_fd, EPOLL_CTL_ADD, w->pty_fd, &ev) == 0) {
            w->pty_in_epoll = true;
        }
    } else if (want_out != w->pty_epoll_out || paused != w->pty_paused) {
        epoll_update(w->srv, w->pty_fd, events, w);
    }
    bool was_paused = w->pty_paused;
    w->pty_paused = paused;
    w->pty_epoll_out = want_out;
    if (paused) {
        if (!was_paused || w->pty_pause_deadline_ms == 0) {
            w->pty_pause_deadline_ms = now_ms() + PTY_PAUSE_MAX_MS;
            rearm_timer(w->srv);
        }
    } else {
        w->pty_pause_deadline_ms = 0;
    }
}

static bool window_queue_pty_write(VtdWindow *w, const uint8_t *data, size_t len) {
    if (len == 0) return true;
    if (w->pty_fd < 0) return false;
    if (w->pty_out.len > PTY_OUT_CAP || len > PTY_OUT_CAP - w->pty_out.len) return false;
    if (w->pty_out.len == 0) {
        size_t off = 0;
        while (off < len) {
            ssize_t n = write(w->pty_fd, data + off, len - off);
            if (n > 0) off += (size_t)n;
            else if (n < 0 && errno == EINTR) continue;
            else if (n < 0 && (errno == EAGAIN || errno == EWOULDBLOCK)) break;
            else return false;
        }
        if (off == len) return true;
        data += off;
        len -= off;
    }
    if (!bb_append(&w->pty_out, data, len)) return false;
    window_update_pty_epoll(w);
    return true;
}

static void window_flush_pty_write(VtdWindow *w) {
    if (w->pty_fd < 0 || w->pty_out.len == 0) return;
    size_t off = 0;
    while (off < w->pty_out.len) {
        ssize_t n = write(w->pty_fd, w->pty_out.data + off, w->pty_out.len - off);
        if (n > 0) off += (size_t)n;
        else if (n < 0 && errno == EINTR) continue;
        else if (n < 0 && (errno == EAGAIN || errno == EWOULDBLOCK)) break;
        else { w->pty_out.len = 0; break; }
    }
    if (off > 0) bb_consume(&w->pty_out, off);
    window_update_pty_epoll(w);
}

static void disconnect_client(VtdServer *s, VtdClient *c);

static bool client_is_alive(const VtdServer *s, const VtdClient *c) {
    if (!s || !c) return false;
    for (size_t i = 0; i < s->client_count; i++) {
        if (s->clients[i] == c) return true;
    }
    return false;
}

static bool client_enqueue_frame(VtdClient *c, uint8_t type, uint8_t flags,
                                 const void *payload, size_t len) {
    if (c->fd < 0) return false;
    size_t cap = c->sending_snap ? CLIENT_OUT_CAP_SNAP : c->srv->live_out_cap;
    size_t pending = client_out_pending(c);
    if (len > cap || 6u + len > cap - pending) return false;
    client_out_compact(c, 6u + len);
    uint8_t hdr[6];
    hdr[0] = type;
    hdr[1] = flags;
    put_u32le(hdr + 2, (uint32_t)len);
    size_t prev_len = c->out_buf.len;
    if (!bb_append(&c->out_buf, hdr, 6u)) return false;
    if (len > 0 && !bb_append(&c->out_buf, payload, len)) {
        c->out_buf.len = prev_len;
        return false;
    }
    client_update_epoll(c);
    return true;
}

static uint64_t window_scroll_back(VtdWindow *w) {
    if (!w || !w->vt) return 0;
    GhosttyTerminalScreen scr = GHOSTTY_TERMINAL_SCREEN_PRIMARY;
    if (ghostty_terminal_get(w->vt, GHOSTTY_TERMINAL_DATA_ACTIVE_SCREEN, &scr) != GHOSTTY_SUCCESS ||
        scr != GHOSTTY_TERMINAL_SCREEN_PRIMARY) {
        return 0;
    }
    bool vp_active = true;
    if (ghostty_terminal_get(w->vt, GHOSTTY_TERMINAL_DATA_VIEWPORT_ACTIVE, &vp_active) != GHOSTTY_SUCCESS ||
        vp_active) {
        return 0;
    }
    GhosttyTerminalScrollbar sb = {0};
    if (ghostty_terminal_get(w->vt, GHOSTTY_TERMINAL_DATA_SCROLLBAR, &sb) != GHOSTTY_SUCCESS) return 0;
    uint64_t hist = sb.total > sb.len ? (sb.total - sb.len) : 0;
    return hist > sb.offset ? (hist - sb.offset) : 0;
}

static void apply_scroll_window(VtdWindow *w, uint32_t scroll_back) {
    if (!w || !w->vt) return;
    GhosttyTerminalScrollViewport sv;
    memset(&sv, 0, sizeof(sv));
    if (scroll_back == 0) {
        sv.tag = GHOSTTY_TERMINAL_SCROLL_VIEWPORT_BOTTOM;
    } else {
        GhosttyTerminalScrollbar sb = {0};
        if (ghostty_terminal_get(w->vt, GHOSTTY_TERMINAL_DATA_SCROLLBAR, &sb) != GHOSTTY_SUCCESS) return;
        uint64_t hist = sb.total > sb.len ? (sb.total - sb.len) : 0;
        sv.tag = GHOSTTY_TERMINAL_SCROLL_VIEWPORT_ROW;
        sv.value.row = (size_t)(hist > scroll_back ? (hist - scroll_back) : 0);
    }
    ghostty_terminal_scroll_viewport(w->vt, sv);
    w->last_touch_ms = now_ms();
}

static void sanitize_utf8_text(const uint8_t *src, size_t src_len, char *dst, size_t dst_cap) {
    if (dst_cap == 0) return;
    size_t out = 0;
    size_t i = 0;
    bool prev_space = true;
    while (i < src_len && out + 1 < dst_cap) {
        uint8_t b = src[i];
        if (b < 0x80) {
            i++;
            if (b == '\r' || b == '\n' || b == '\t' || b == ' ') {
                if (!prev_space && out + 1 < dst_cap) {
                    dst[out++] = ' ';
                    prev_space = true;
                }
            } else if (b >= 0x20 && b != 0x7f) {
                dst[out++] = (char)b;
                prev_space = false;
            }
            continue;
        }
        size_t clen = 0;
        uint32_t cp = 0;
        if ((b & 0xe0) == 0xc0 && i + 1 < src_len && (src[i + 1] & 0xc0) == 0x80) {
            clen = 2;
            cp = ((uint32_t)(b & 0x1f) << 6) | (uint32_t)(src[i + 1] & 0x3f);
            if (cp < 0x80) { i++; continue; }
        } else if ((b & 0xf0) == 0xe0 && i + 2 < src_len &&
                   (src[i + 1] & 0xc0) == 0x80 && (src[i + 2] & 0xc0) == 0x80) {
            clen = 3;
            cp = ((uint32_t)(b & 0x0f) << 12) | ((uint32_t)(src[i + 1] & 0x3f) << 6) |
                 (uint32_t)(src[i + 2] & 0x3f);
            if (cp < 0x800 || (cp >= 0xd800 && cp <= 0xdfff)) { i++; continue; }
        } else if ((b & 0xf8) == 0xf0 && i + 3 < src_len &&
                   (src[i + 1] & 0xc0) == 0x80 && (src[i + 2] & 0xc0) == 0x80 &&
                   (src[i + 3] & 0xc0) == 0x80) {
            clen = 4;
            cp = ((uint32_t)(b & 0x07) << 18) | ((uint32_t)(src[i + 1] & 0x3f) << 12) |
                 ((uint32_t)(src[i + 2] & 0x3f) << 6) | (uint32_t)(src[i + 3] & 0x3f);
            if (cp < 0x10000 || cp > 0x10ffff) { i++; continue; }
        } else {
            i++;
            continue;
        }
        bool invisible = (cp >= 0x0080 && cp <= 0x009f) || cp == 0x061c ||
                         cp == 0x200e || cp == 0x200f || cp == 0xfeff ||
                         (cp >= 0x202a && cp <= 0x202e) || (cp >= 0x2066 && cp <= 0x2069);
        if (!invisible) {
            if (out + clen >= dst_cap) break;
            memcpy(dst + out, src + i, clen);
            out += clen;
            prev_space = false;
        }
        i += clen;
    }
    while (out > 0 && dst[out - 1] == ' ') out--;
    dst[out] = '\0';
}

static uint64_t fnv1a_step(uint64_t h, const void *data, size_t len) {
    const uint8_t *p = (const uint8_t *)data;
    for (size_t i = 0; i < len; i++) {
        h ^= p[i];
        h *= 1099511628211ULL;
    }
    return h;
}

static const char *vtd_resolve_app(const VtdWindow *w, const VtdStatusRec *rec) {
    if (rec->app[0]) return rec->app;
    char probe[129];
    snprintf(probe, sizeof(probe), "%s", rec->id);
    while (probe[0]) {
        char *slash = strrchr(probe, '/');
        if (slash) *slash = '\0';
        else probe[0] = '\0';
        for (size_t i = 0; i < w->status_rec_count; i++) {
            if (strcmp(w->status_recs[i].id, probe) == 0 && w->status_recs[i].app[0]) {
                return w->status_recs[i].app;
            }
        }
    }
    return "";
}

static int status_priority(GhosttyProgramStatusState st) {
    switch (st) {
        case GHOSTTY_PROGRAM_STATUS_STATE_BLOCKED: return 5;
        case GHOSTTY_PROGRAM_STATUS_STATE_ERROR: return 4;
        case GHOSTTY_PROGRAM_STATUS_STATE_WORKING: return 3;
        case GHOSTTY_PROGRAM_STATUS_STATE_DONE: return 2;
        case GHOSTTY_PROGRAM_STATUS_STATE_IDLE: return 1;
        default: return 0;
    }
}

static void vtd_recompute_semantic(VtdWindow *w) {
    const VtdStatusRec *best = NULL;
    int best_prio = 0;
    for (size_t i = 0; i < w->status_rec_count; i++) {
        int p = status_priority(w->status_recs[i].state);
        if (p > best_prio || (p == best_prio && best && w->status_recs[i].seq > best->seq)) {
            best = &w->status_recs[i];
            best_prio = p;
        }
    }
    if (!best) {
        w->cmd_state = w->osc133_state;
        w->status_kind = 0;
        w->status_progress = -1;
        w->status_app[0] = '\0';
        w->status_msg[0] = '\0';
        return;
    }
    const char *resolved_app = vtd_resolve_app(w, best);
    const char *text = best->msg[0] ? best->msg : best->title;
    snprintf(w->status_app, sizeof(w->status_app), "%s", resolved_app);
    w->status_kind = 0;
    w->status_progress = -1;
    switch (best->state) {
        case GHOSTTY_PROGRAM_STATUS_STATE_BLOCKED:
            w->cmd_state = 4;
            w->status_kind = (int)best->kind;
            w->status_progress = (int)best->progress;
            snprintf(w->status_msg, sizeof(w->status_msg), "%s", text);
            break;
        case GHOSTTY_PROGRAM_STATUS_STATE_ERROR:
            w->cmd_state = 3;
            snprintf(w->status_msg, sizeof(w->status_msg), "%s", text);
            break;
        case GHOSTTY_PROGRAM_STATUS_STATE_WORKING:
            w->cmd_state = 1;
            w->status_progress = (int)best->progress;
            snprintf(w->status_msg, sizeof(w->status_msg), "%s", text);
            break;
        case GHOSTTY_PROGRAM_STATUS_STATE_DONE:
            w->cmd_state = 2;
            snprintf(w->status_msg, sizeof(w->status_msg), "%s", text);
            break;
        default:
            w->cmd_state = 0;
            w->status_msg[0] = '\0';
            break;
    }
}

static void vtd_clear_status_prefix(VtdWindow *w, const char *id) {
    if (!id || !id[0]) {
        w->status_rec_count = 0;
        return;
    }
    size_t id_len = strlen(id);
    size_t dst = 0;
    for (size_t i = 0; i < w->status_rec_count; i++) {
        const char *rid = w->status_recs[i].id;
        bool drop = strcmp(rid, id) == 0 ||
                    (strncmp(rid, id, id_len) == 0 && rid[id_len] == '/');
        if (!drop) {
            if (dst != i) w->status_recs[dst] = w->status_recs[i];
            dst++;
        }
    }
    w->status_rec_count = dst;
}

static void vtd_clear_transient_status(VtdWindow *w) {
    size_t dst = 0;
    for (size_t i = 0; i < w->status_rec_count; i++) {
        GhosttyProgramStatusState st = w->status_recs[i].state;
        bool keep = (st == GHOSTTY_PROGRAM_STATUS_STATE_DONE ||
                     st == GHOSTTY_PROGRAM_STATUS_STATE_ERROR);
        if (keep) {
            if (dst != i) w->status_recs[dst] = w->status_recs[i];
            dst++;
        }
    }
    w->status_rec_count = dst;
}

static uint64_t compute_window_state_hash(VtdWindow *w, GhosttyString title, GhosttyString pwd) {
    uint64_t h = 14695981039346656037ULL;
    int32_t scalars[4] = { w->cmd_state, w->status_kind, w->status_progress, w->running ? 1 : 0 };
    h = fnv1a_step(h, scalars, sizeof(scalars));
    h = fnv1a_step(h, w->status_app, strlen(w->status_app) + 1);
    h = fnv1a_step(h, w->status_msg, strlen(w->status_msg) + 1);
    if (title.ptr && title.len) h = fnv1a_step(h, title.ptr, title.len);
    h = fnv1a_step(h, "\x1e", 1);
    if (pwd.ptr && pwd.len) h = fnv1a_step(h, pwd.ptr, pwd.len);
    return h;
}

static void client_send_error_code(VtdClient *c, int req_id, const char *id,
                                   const char *code, const char *msg) {
    ByteBuf b = {0};
    jb_puts(&b, "{");
    if (req_id != 0) { jb_puts(&b, "\"request\":"); jb_i64(&b, req_id); jb_puts(&b, ","); }
    if (id && id[0]) { jb_puts(&b, "\"id\":"); jb_escape(&b, id); jb_puts(&b, ","); }
    if (code && code[0]) { jb_puts(&b, "\"code\":"); jb_escape(&b, code); jb_puts(&b, ","); }
    jb_puts(&b, "\"message\":"); jb_escape(&b, msg);
    jb_puts(&b, "}");
    client_enqueue_frame(c, FRAME_ERROR, 0, b.data, b.len);
    bb_free(&b);
}

static void client_send_error(VtdClient *c, int req_id, const char *id, const char *msg) {
    client_send_error_code(c, req_id, id, NULL, msg);
}

static void jb_window_info(ByteBuf *b, VtdWindow *w) {
    GhosttyString title = {0}, pwd = {0};
    if (w->vt) {
        ghostty_terminal_get(w->vt, GHOSTTY_TERMINAL_DATA_TITLE, &title);
        ghostty_terminal_get(w->vt, GHOSTTY_TERMINAL_DATA_PWD, &pwd);
    }
    jb_puts(b, "{\"id\":"); jb_escape(b, w->id);
    jb_puts(b, ",\"name\":"); jb_escape(b, w->name);
    jb_puts(b, ",\"pid\":"); jb_i64(b, (int64_t)w->child_pid);
    jb_puts(b, ",\"running\":"); jb_puts(b, w->running ? "true" : "false");
    jb_puts(b, ",\"exit\":"); jb_i64(b, w->exit_code);
    jb_puts(b, ",\"cols\":"); jb_u64(b, w->cols);
    jb_puts(b, ",\"rows\":"); jb_u64(b, w->rows);
    jb_puts(b, ",\"cw\":"); jb_u64(b, w->cell_w);
    jb_puts(b, ",\"ch\":"); jb_u64(b, w->cell_h);
    jb_puts(b, ",\"cmdState\":"); jb_i64(b, w->cmd_state);
    jb_puts(b, ",\"statusKind\":"); jb_i64(b, w->status_kind);
    jb_puts(b, ",\"statusProgress\":"); jb_i64(b, w->status_progress);
    jb_puts(b, ",\"statusMsg\":"); jb_escape(b, w->status_msg);
    jb_puts(b, ",\"statusApp\":"); jb_escape(b, w->status_app);
    jb_puts(b, ",\"scrollBack\":"); jb_u64(b, window_scroll_back(w));
    jb_puts(b, ",\"title\":"); jb_escape_bytes(b, title.ptr, title.len);
    jb_puts(b, ",\"pwd\":"); jb_escape_bytes(b, pwd.ptr, pwd.len);
    jb_puts(b, "}");
}

static void broadcast_control(VtdServer *s, uint8_t type, const void *payload, size_t len) {
    for (size_t i = 0; i < s->client_count; ) {
        VtdClient *c = s->clients[i];
        if (c->auth && !c->is_attach) {
            if (!client_enqueue_frame(c, type, 0, payload, len)) {
                disconnect_client(s, c);
                continue;
            }
        }
        i++;
    }
}

static void flush_window_state_evt(VtdWindow *w) {
    if (!w->state_dirty) return;
    w->state_dirty = false;
    GhosttyString title = {0}, pwd = {0};
    if (w->vt) {
        ghostty_terminal_get(w->vt, GHOSTTY_TERMINAL_DATA_TITLE, &title);
        ghostty_terminal_get(w->vt, GHOSTTY_TERMINAL_DATA_PWD, &pwd);
    }
    uint64_t h = compute_window_state_hash(w, title, pwd);
    if (h == w->last_state_hash) return;
    w->last_state_hash = h;
    ByteBuf ev = {0};
    jb_puts(&ev, "{\"id\":"); jb_escape(&ev, w->id);
    jb_puts(&ev, ",\"cmdState\":"); jb_i64(&ev, w->cmd_state);
    jb_puts(&ev, ",\"statusKind\":"); jb_i64(&ev, w->status_kind);
    jb_puts(&ev, ",\"statusProgress\":"); jb_i64(&ev, w->status_progress);
    jb_puts(&ev, ",\"statusMsg\":"); jb_escape(&ev, w->status_msg);
    jb_puts(&ev, ",\"statusApp\":"); jb_escape(&ev, w->status_app);
    jb_puts(&ev, ",\"title\":"); jb_escape_bytes(&ev, title.ptr, title.len);
    jb_puts(&ev, ",\"pwd\":"); jb_escape_bytes(&ev, pwd.ptr, pwd.len);
    jb_puts(&ev, "}");
    broadcast_control(w->srv, FRAME_STATE_EVT, ev.data, ev.len);
    bb_free(&ev);
}

static void client_require_slow_resnap(VtdWindow *w, VtdClient *c) {
    if (!c || c->fd < 0) return;
    ByteBuf r = {0};
    jb_puts(&r, "{\"id\":"); jb_escape(&r, w->id);
    jb_puts(&r, ",\"attachGen\":"); jb_u64(&r, c->attach_gen);
    jb_puts(&r, ",\"reason\":\"slow_client\"}");
    c->live = false;
    w->pty_pause_deadline_ms = 0;
    window_update_pty_epoll(w);
    c->resnap_deadline_ms = now_ms() + RESNAP_TIMEOUT_MS;
    c->sending_snap = true;
    bool sent = client_enqueue_frame(c, FRAME_RESNAP_REQUIRED, 0, r.data, r.len);
    c->sending_snap = false;
    bb_free(&r);
    if (!sent) disconnect_client(w->srv, c);
    else rearm_timer(w->srv);
}

static void emit_stream_event(VtdWindow *w, uint64_t start_seq, uint8_t kind,
                              const void *body, size_t body_len) {
    VtdClient *c = w->attached;
    if (!c || !c->live || c->fd < 0) return;
    size_t total = 4u + 8u + 1u + body_len;
    size_t pending = client_out_pending(c);
    if (6u + total > w->srv->live_out_cap || pending > w->srv->live_out_cap - (6u + total)) {
        client_require_slow_resnap(w, c);
        return;
    }
    client_out_compact(c, 6u + total);
    uint8_t hdr[6 + 13];
    hdr[0] = FRAME_STREAM_EVT;
    hdr[1] = 0;
    put_u32le(hdr + 2, (uint32_t)total);
    put_u32le(hdr + 6, c->attach_gen);
    put_u64le(hdr + 10, start_seq);
    hdr[18] = kind;
    if (!bb_append(&c->out_buf, hdr, sizeof(hdr)) ||
        (body_len > 0 && !bb_append(&c->out_buf, body, body_len))) {
        disconnect_client(w->srv, c);
        return;
    }
    client_update_epoll(c);
}

static bool vtd_is_legacy_cap_key(const uint8_t *key, size_t key_len) {
    if (key_len == 1) {
        return key[0] == 'v' || key[0] == 'a' || key[0] == 'l' ||
               key[0] == 'f' || key[0] == 'z';
    }
    return key_len == 2 && key[0] == 'o' && key[1] == 'k';
}

static bool vtd_filter_legacy_caps(const uint8_t *data, size_t len,
                                   uint8_t *out, size_t out_cap, size_t *out_len) {
    if (len < 5 || out_cap < 5) return false;
    if (memcmp(data, "\033_L", 3) != 0 || memcmp(data + len - 2, "\033\\", 2) != 0) return false;
    const uint8_t *p = data + 3;
    const uint8_t *end = data + len - 2;
    if (p >= end || memchr(p, ';', (size_t)(end - p)) != NULL) return false;

    memcpy(out, "\033_L", 3);
    size_t pos = 3;
    bool has_v1 = false, has_aq = false, has_ok1 = false, first = true;

    while (p < end) {
        const uint8_t *comma = memchr(p, ',', (size_t)(end - p));
        if (comma && comma + 1 == end) return false;
        const uint8_t *tok_end = comma ? comma : end;
        const uint8_t *eq = memchr(p, '=', (size_t)(tok_end - p));
        if (!eq || eq == p || eq + 1 >= tok_end) return false;
        size_t key_len = (size_t)(eq - p);
        const uint8_t *val = eq + 1;
        size_t val_len = (size_t)(tok_end - val);

        if (key_len == 1 && p[0] == 'v' && val_len == 1 && val[0] == '1') has_v1 = true;
        else if (key_len == 1 && p[0] == 'a' && val_len == 1 && val[0] == 'q') has_aq = true;
        else if (key_len == 2 && p[0] == 'o' && p[1] == 'k' && val_len == 1 && val[0] == '1') has_ok1 = true;

        if (vtd_is_legacy_cap_key(p, key_len)) {
            size_t tok_len = (size_t)(tok_end - p);
            size_t need = (first ? 0u : 1u) + tok_len;
            if (pos + need + 2u > out_cap) return false;
            if (!first) out[pos++] = ',';
            memcpy(out + pos, p, tok_len);
            pos += tok_len;
            first = false;
        }
        p = comma ? comma + 1 : end;
    }
    if (!has_v1 || !has_aq || !has_ok1) return false;
    if (pos + 2u > out_cap) return false;
    out[pos++] = '\033';
    out[pos++] = '\\';
    *out_len = pos;
    return true;
}

static void vtd_on_write_pty(GhosttyTerminal terminal, void *userdata,
                             const uint8_t *data, size_t len) {
    (void)terminal;
    VtdWindow *w = (VtdWindow *)userdata;
    if (len >= 8 && (memcmp(data, "v=1,a=o,", 8) == 0 || memcmp(data, "v=1,a=k,", 8) == 0 ||
                     memcmp(data, "v=1,a=m,", 8) == 0 || memcmp(data, "v=1,a=v,", 8) == 0 ||
                     memcmp(data, "v=1,a=a,", 8) == 0 || memcmp(data, "v=1,a=s,", 8) == 0)) return;
    if ((!w->attached || !w->attached->live || !w->attached->ui_ack) &&
        len >= 5 && memcmp(data, "\033_L", 3) == 0) {
        uint8_t stack_buf[256];
        size_t cap = len <= sizeof(stack_buf) ? sizeof(stack_buf) : len;
        uint8_t *buf = len <= sizeof(stack_buf) ? stack_buf : (uint8_t *)malloc(cap);
        if (buf) {
            size_t filtered_len = 0;
            bool matched = vtd_filter_legacy_caps(data, len, buf, cap, &filtered_len);
            if (matched) {
                window_queue_pty_write(w, buf, filtered_len);
                if (buf != stack_buf) free(buf);
                return;
            }
            if (buf != stack_buf) free(buf);
        }
    }
    window_queue_pty_write(w, data, len);
}

static bool vtd_on_size_report(GhosttyTerminal terminal, void *userdata,
                               GhosttySizeReportSize *out) {
    (void)terminal;
    VtdWindow *w = (VtdWindow *)userdata;
    if (!out || w->cols < 1 || w->rows < 1) return false;
    out->columns = w->cols;
    out->rows = w->rows;
    out->cell_width = w->cell_w ? w->cell_w : 16;
    out->cell_height = w->cell_h ? w->cell_h : 32;
    return true;
}

static bool vtd_on_color_scheme(GhosttyTerminal terminal, void *userdata,
                                GhosttyColorScheme *out) {
    (void)terminal;
    VtdWindow *w = (VtdWindow *)userdata;
    if (!out) return false;
    *out = w->dark_scheme ? GHOSTTY_COLOR_SCHEME_DARK : GHOSTTY_COLOR_SCHEME_LIGHT;
    return true;
}

static void vtd_on_semantic_prompt(GhosttyTerminal terminal, void *userdata,
                                   const GhosttyTerminalSemanticPrompt *ev) {
    (void)terminal;
    VtdWindow *w = (VtdWindow *)userdata;
    if (!ev) return;
    if (ev->kind == GHOSTTY_SEMANTIC_PROMPT_OUTPUT_START) {
        w->osc133_state = 1;
    } else if (ev->kind == GHOSTTY_SEMANTIC_PROMPT_COMMAND_END) {
        if (w->osc133_state == 1 || ev->has_exit_code) {
            w->osc133_state = (ev->has_exit_code && ev->exit_code != 0) ? 3 : 2;
        }
    } else if (ev->kind == GHOSTTY_SEMANTIC_PROMPT_PROMPT_START) {
        vtd_clear_transient_status(w);
        if (w->osc133_state == 1) w->osc133_state = 0;
    }
    vtd_recompute_semantic(w);
    w->state_dirty = true;
}

static void vtd_on_program_status(GhosttyTerminal terminal, void *userdata,
                                  const GhosttyTerminalProgramStatus *report) {
    (void)terminal;
    VtdWindow *w = (VtdWindow *)userdata;
    if (!w || !report) return;
    char id[129];
    sanitize_utf8_text(report->id.ptr, report->id.len, id, sizeof(id));
    if (report->state == GHOSTTY_PROGRAM_STATUS_STATE_CLEAR) {
        vtd_clear_status_prefix(w, id);
        vtd_recompute_semantic(w);
        w->state_dirty = true;
        return;
    }
    size_t idx = w->status_rec_count;
    for (size_t i = 0; i < w->status_rec_count; i++) {
        if (strcmp(w->status_recs[i].id, id) == 0) {
            idx = i;
            break;
        }
    }
    if (idx == w->status_rec_count) {
        if (w->status_rec_count < MAX_STATUS_RECS) {
            w->status_rec_count++;
        } else {
            idx = 0;
            for (size_t i = 1; i < w->status_rec_count; i++) {
                if (w->status_recs[i].seq < w->status_recs[idx].seq) idx = i;
            }
        }
    }
    VtdStatusRec *rec = &w->status_recs[idx];
    memset(rec, 0, sizeof(*rec));
    snprintf(rec->id, sizeof(rec->id), "%s", id);
    sanitize_utf8_text(report->app.ptr, report->app.len, rec->app, sizeof(rec->app));
    sanitize_utf8_text(report->title.ptr, report->title.len, rec->title, sizeof(rec->title));
    sanitize_utf8_text(report->message.ptr, report->message.len, rec->msg, sizeof(rec->msg));
    rec->state = report->state;
    rec->kind = report->kind;
    rec->progress = report->progress;
    rec->seq = ++w->status_seq;
    vtd_recompute_semantic(w);
    w->state_dirty = true;
}

static void vtd_on_title_changed(GhosttyTerminal terminal, void *userdata) {
    (void)terminal;
    VtdWindow *w = (VtdWindow *)userdata;
    if (w) w->state_dirty = true;
}

static void vtd_on_pwd_changed(GhosttyTerminal terminal, void *userdata) {
    (void)terminal;
    VtdWindow *w = (VtdWindow *)userdata;
    if (w) w->state_dirty = true;
}

static void vtd_on_reset(GhosttyTerminal terminal, void *userdata) {
    (void)terminal;
    VtdWindow *w = (VtdWindow *)userdata;
    if (!w) return;
    w->status_rec_count = 0;
    w->osc133_state = 0;
    vtd_recompute_semantic(w);
    w->state_dirty = true;
}

static void apply_appearance_json(VtdWindow *w, const char *obj, size_t len, bool emit_evt) {
    if (!w->vt || !obj || len == 0) return;
    bool changed = false;
    int32_t pal[256];
    size_t pn = json_get_i32_array(obj, len, "palette", pal, 256);
    if (pn == 256) {
        GhosttyColorRgb rgb[256];
        for (int i = 0; i < 256; i++) {
            rgb[i].r = (uint8_t)((pal[i] >> 16) & 0xff);
            rgb[i].g = (uint8_t)((pal[i] >> 8) & 0xff);
            rgb[i].b = (uint8_t)(pal[i] & 0xff);
        }
        ghostty_terminal_set(w->vt, GHOSTTY_TERMINAL_OPT_COLOR_PALETTE, rgb);
        changed = true;
    }
    int64_t fg = 0, bg = 0;
    if (json_get_i64(obj, len, "fg", &fg)) {
        w->fg_rgb = (uint32_t)(fg & 0xffffff);
        GhosttyColorRgb c = { (uint8_t)((w->fg_rgb >> 16) & 0xff),
                              (uint8_t)((w->fg_rgb >> 8) & 0xff),
                              (uint8_t)(w->fg_rgb & 0xff) };
        ghostty_terminal_set(w->vt, GHOSTTY_TERMINAL_OPT_COLOR_FOREGROUND, &c);
        changed = true;
    }
    if (json_get_i64(obj, len, "bg", &bg)) {
        w->bg_rgb = (uint32_t)(bg & 0xffffff);
        GhosttyColorRgb c = { (uint8_t)((w->bg_rgb >> 16) & 0xff),
                              (uint8_t)((w->bg_rgb >> 8) & 0xff),
                              (uint8_t)(w->bg_rgb & 0xff) };
        ghostty_terminal_set(w->vt, GHOSTTY_TERMINAL_OPT_COLOR_BACKGROUND, &c);
        changed = true;
    }
    bool dark = false;
    if (json_get_bool(obj, len, "dark", &dark)) {
        w->dark_scheme = dark;
        changed = true;
    }
    if (changed && emit_evt) {
        uint64_t start_seq = w->next_seq++;
        uint8_t body[9];
        put_u32le(body, w->fg_rgb);
        put_u32le(body + 4, w->bg_rgb);
        body[8] = w->dark_scheme ? 1 : 0;
        emit_stream_event(w, start_seq, EVT_APPEARANCE_APPLIED, body, sizeof(body));
    }
}

static bool init_window_vt(VtdWindow *w) {
    if (ghostty_terminal_new(NULL, &w->vt, w->cols, w->rows) != GHOSTTY_SUCCESS) return false;
    ghostty_terminal_resize(w->vt, w->cols, w->rows,
                            w->cell_w ? w->cell_w : 1, w->cell_h ? w->cell_h : 1);
    ghostty_terminal_set(w->vt, GHOSTTY_TERMINAL_OPT_USERDATA, w);
    ghostty_terminal_set(w->vt, GHOSTTY_TERMINAL_OPT_WRITE_PTY, (const void *)vtd_on_write_pty);
    ghostty_terminal_set(w->vt, GHOSTTY_TERMINAL_OPT_SIZE, (const void *)vtd_on_size_report);
    ghostty_terminal_set(w->vt, GHOSTTY_TERMINAL_OPT_COLOR_SCHEME, (const void *)vtd_on_color_scheme);
    ghostty_terminal_set(w->vt, GHOSTTY_TERMINAL_OPT_SEMANTIC_PROMPT, (const void *)vtd_on_semantic_prompt);
    ghostty_terminal_set(w->vt, GHOSTTY_TERMINAL_OPT_PROGRAM_STATUS, (const void *)vtd_on_program_status);
    ghostty_terminal_set(w->vt, GHOSTTY_TERMINAL_OPT_TITLE_CHANGED, (const void *)vtd_on_title_changed);
    ghostty_terminal_set(w->vt, GHOSTTY_TERMINAL_OPT_PWD_CHANGED, (const void *)vtd_on_pwd_changed);
    ghostty_terminal_set(w->vt, GHOSTTY_TERMINAL_OPT_RESET, (const void *)vtd_on_reset);
    GhosttyString terminfo = { .ptr = (const uint8_t *)"xterm-256color", .len = 14 };
    ghostty_terminal_set(w->vt, GHOSTTY_TERMINAL_OPT_TERMINFO_NAME, &terminfo);
    const size_t cont = CONTINUATION_MAX_BYTES;
    ghostty_terminal_set(w->vt, GHOSTTY_TERMINAL_OPT_CONTINUATION_MAX_BYTES, &cont);
    const size_t sb_bytes = SCROLLBACK_BYTES_PER_WIN;
    const size_t sb_lines = SCROLLBACK_LINES_PER_WIN;
    ghostty_terminal_set(w->vt, GHOSTTY_TERMINAL_OPT_SCROLLBACK_MAX_BYTES, &sb_bytes);
    ghostty_terminal_set(w->vt, GHOSTTY_TERMINAL_OPT_SCROLLBACK_MAX_LINES, &sb_lines);
    bool disable = false;
    ghostty_terminal_set(w->vt, GHOSTTY_TERMINAL_OPT_KITTY_IMAGE_MEDIUM_FILE, &disable);
    ghostty_terminal_set(w->vt, GHOSTTY_TERMINAL_OPT_KITTY_IMAGE_MEDIUM_SHARED_MEM, &disable);
    ghostty_terminal_set(w->vt, GHOSTTY_TERMINAL_OPT_KITTY_IMAGE_MEDIUM_TEMP_FILE, NULL);
    w->dark_scheme = true;
    w->fg_rgb = 0xffffffu;
    w->bg_rgb = 0x000000u;
    w->status_progress = -1;
    ghostty_terminal_compression_activity(w->vt, &w->last_activity);
    GhosttyString empty = {0};
    w->last_state_hash = compute_window_state_hash(w, empty, empty);
    return true;
}

static uint64_t total_resident_bytes(VtdServer *s) {
    uint64_t total = 0;
    for (size_t i = 0; i < s->window_count; i++) {
        GhosttyTerminalMemoryUsage mu = { .size = sizeof(mu) };
        if (s->windows[i]->vt &&
            ghostty_terminal_get(s->windows[i]->vt, GHOSTTY_TERMINAL_DATA_MEMORY_USAGE, &mu) == GHOSTTY_SUCCESS) {
            total += mu.primary_resident_bytes + mu.alternate_resident_bytes;
        }
    }
    return total;
}

static void enforce_global_memory_budget(VtdServer *s) {
    uint64_t total = total_resident_bytes(s);
    if (total <= s->mem_cap_bytes) {
        if (total < (s->mem_cap_bytes * 3ULL) / 4ULL) {
            const size_t normal = SCROLLBACK_BYTES_PER_WIN;
            for (size_t i = 0; i < s->window_count; i++) {
                VtdWindow *w = s->windows[i];
                if (w->scrollback_tightened && w->attached && w->vt) {
                    ghostty_terminal_set(w->vt, GHOSTTY_TERMINAL_OPT_SCROLLBACK_MAX_BYTES, &normal);
                    w->scrollback_tightened = false;
                }
            }
        }
        return;
    }
    size_t order[MAX_WINDOWS];
    size_t n = s->window_count;
    for (size_t i = 0; i < n; i++) order[i] = i;
    for (size_t i = 1; i < n; i++) {
        size_t key = order[i];
        VtdWindow *wk = s->windows[key];
        size_t j = i;
        while (j > 0) {
            VtdWindow *wp = s->windows[order[j - 1]];
            bool key_earlier = (!wk->attached && wp->attached) ||
                               ((!wk->attached == !wp->attached) && wk->last_touch_ms < wp->last_touch_ms);
            if (!key_earlier) break;
            order[j] = order[j - 1];
            j--;
        }
        order[j] = key;
    }
    for (size_t i = 0; i < n && total > s->mem_cap_bytes; i++) {
        VtdWindow *w = s->windows[order[i]];
        if (!w->vt) continue;
        GhosttyTerminalCompressionResult res;
        ghostty_terminal_compress(w->vt, GHOSTTY_TERMINAL_COMPRESSION_MODE_FULL, &res);
        w->compress_due_ms = 0;
        total = total_resident_bytes(s);
    }
    static const size_t tiers[3] = {
        2u * 1024u * 1024u,
        512u * 1024u,
        128u * 1024u,
    };
    for (size_t t = 0; t < 3 && total > s->mem_cap_bytes; t++) {
        size_t cap = tiers[t];
        for (size_t i = 0; i < n && total > s->mem_cap_bytes; i++) {
            VtdWindow *w = s->windows[order[i]];
            if (!w->vt) continue;
            GhosttyTerminalMemoryUsage mu = { .size = sizeof(mu) };
            if (ghostty_terminal_get(w->vt, GHOSTTY_TERMINAL_DATA_MEMORY_USAGE, &mu) == GHOSTTY_SUCCESS &&
                mu.primary_resident_bytes > cap) {
                ghostty_terminal_set(w->vt, GHOSTTY_TERMINAL_OPT_SCROLLBACK_MAX_BYTES, &cap);
                w->scrollback_tightened = true;
                GhosttyTerminalCompressionResult res;
                ghostty_terminal_compress(w->vt, GHOSTTY_TERMINAL_COMPRESSION_MODE_FULL, &res);
                w->compress_due_ms = 0;
                total = total_resident_bytes(s);
            }
        }
    }
}

static uint16_t pty_width(uint16_t cols, uint16_t cw, int64_t pixels) {
    int32_t full = cols * cw;
    return pixels > 0 && pixels == full - cols / 2
        ? (uint16_t)pixels : (uint16_t)full;
}

static void apply_resize_window(VtdWindow *w, uint16_t cols, uint16_t rows,
                                uint16_t cw, uint16_t ch, int64_t pixels, bool emit_evt) {
    uint16_t pixel_width = pty_width(cols, cw, pixels);
    if (pixel_width == w->pixel_width && cols == w->cols && rows == w->rows && cw == w->cell_w && ch == w->cell_h) return;
    if (w->pty_fd >= 0) {
        struct winsize ws;
        ws.ws_row = rows;
        ws.ws_col = cols;
        ws.ws_xpixel = pixel_width;
        ws.ws_ypixel = (unsigned short)(rows * ch);
        ioctl(w->pty_fd, TIOCSWINSZ, &ws);
    }
    if (w->vt) {
        ghostty_terminal_resize(w->vt, cols, rows, cw ? cw : 1, ch ? ch : 1);
    }
    w->cols = cols;
    w->rows = rows;
    w->cell_w = cw;
    w->cell_h = ch;
    w->pixel_width = pixel_width;
    w->last_touch_ms = now_ms();
    if (emit_evt) {
        uint64_t start_seq = w->next_seq++;
        uint8_t body[8];
        put_u16le(body, cols);
        put_u16le(body + 2, rows);
        put_u16le(body + 4, cw);
        put_u16le(body + 6, ch);
        emit_stream_event(w, start_seq, EVT_RESIZE_APPLIED, body, sizeof(body));
    }
}

static VtdWindow *find_window(VtdServer *s, const char *id) {
    for (size_t i = 0; i < s->window_count; i++) {
        if (strcmp(s->windows[i]->id, id) == 0) return s->windows[i];
    }
    return NULL;
}

static void destroy_window(VtdServer *s, VtdWindow *w) {
    if (w->attached) {
        w->attached->window = NULL;
        w->attached->live = false;
        w->attached = NULL;
    }
    if (w->pty_fd >= 0) {
        if (w->pty_in_epoll) {
            epoll_ctl(s->epoll_fd, EPOLL_CTL_DEL, w->pty_fd, NULL);
            w->pty_in_epoll = false;
        }
        close(w->pty_fd);
        w->pty_fd = -1;
    }
    if (w->vt) {
        ghostty_terminal_free(w->vt);
        w->vt = NULL;
    }
    bb_free(&w->pty_out);
    free(w->close_procs);
    for (size_t i = 0; i < s->window_count; i++) {
        if (s->windows[i] == w) {
            if (i + 1 < s->window_count) {
                memmove(&s->windows[i], &s->windows[i + 1],
                        (s->window_count - i - 1) * sizeof(s->windows[0]));
            }
            s->window_count--;
            break;
        }
    }
    free(w);
}

static bool read_proc_stat(pid_t pid, pid_t *out_sid, uint64_t *out_start, char *out_state) {
    char path[64], buf[1024];
    snprintf(path, sizeof(path), "/proc/%d/stat", (int)pid);
    int fd = open(path, O_RDONLY | O_CLOEXEC);
    if (fd < 0) return false;
    ssize_t n = read(fd, buf, sizeof(buf) - 1);
    close(fd);
    if (n <= 0) return false;
    buf[n] = '\0';
    char *rp = strrchr(buf, ')');
    if (!rp || rp[1] != ' ' || !rp[2]) return false;
    if (out_state) *out_state = rp[2];
    char *p = rp + 2;
    int field = 0;
    pid_t sid = -1;
    uint64_t st = 0;
    while (*p) {
        while (*p == ' ') p++;
        if (!*p) break;
        char *sp = strchr(p, ' ');
        if (field == 3) sid = (pid_t)strtol(p, NULL, 10);
        else if (field == 19) { st = (uint64_t)strtoull(p, NULL, 10); break; }
        if (!sp) break;
        p = sp + 1;
        field++;
    }
    if (out_sid) *out_sid = sid;
    if (out_start) *out_start = st;
    return field >= 19;
}

static void collect_owned_procs(VtdWindow *w) {
    DIR *d = opendir("/proc");
    if (!d) return;
    pid_t self = getpid();
    struct dirent *ent;
    while ((ent = readdir(d)) != NULL) {
        if (!isdigit((unsigned char)ent->d_name[0])) continue;
        pid_t pid = (pid_t)strtol(ent->d_name, NULL, 10);
        if (pid <= 1 || pid == self) continue;
        pid_t sid = -1;
        uint64_t st = 0;
        if (!read_proc_stat(pid, &sid, &st, NULL) || sid != w->child_pid) continue;
        bool exists = false;
        for (size_t i = 0; i < w->close_proc_count; i++) {
            if (w->close_procs[i].pid == pid && w->close_procs[i].start_time == st) {
                exists = true;
                break;
            }
        }
        if (!exists) {
            ProcIdent *grown = (ProcIdent *)realloc(w->close_procs, (w->close_proc_count + 1) * sizeof(ProcIdent));
            if (grown) {
                w->close_procs = grown;
                w->close_procs[w->close_proc_count].pid = pid;
                w->close_procs[w->close_proc_count].start_time = st;
                w->close_proc_count++;
            }
        }
    }
    closedir(d);
}

static bool signal_owned_procs(VtdWindow *w, int sig) {
    bool refused = false;
    for (size_t i = 0; i < w->close_proc_count; i++) {
        pid_t pid = w->close_procs[i].pid;
        uint64_t st = 0;
        if (pid > 1 && read_proc_stat(pid, NULL, &st, NULL) && st == w->close_procs[i].start_time) {
            if (kill(pid, sig) != 0 && errno == EPERM) refused = true;
        }
    }
    return !refused;
}

static bool owned_procs_running(VtdWindow *w) {
    for (size_t i = 0; i < w->close_proc_count; i++) {
        uint64_t st = 0;
        char state = 'Z';
        if (read_proc_stat(w->close_procs[i].pid, NULL, &st, &state) &&
            st == w->close_procs[i].start_time && state != 'Z' && state != 'X') {
            return true;
        }
    }
    return false;
}

static void rearm_timer(VtdServer *s) {
    uint64_t now = now_ms();
    uint64_t earliest = 0;
    if (s->window_count == 0 && s->client_count == 0) {
        earliest = s->idle_since_ms + IDLE_EXIT_MS;
    }
    for (size_t i = 0; i < s->window_count; i++) {
        VtdWindow *w = s->windows[i];
        if (w->closing && w->close_due_ms > 0 && (earliest == 0 || w->close_due_ms < earliest)) {
            earliest = w->close_due_ms;
        }
        if (w->compress_due_ms > 0 && (earliest == 0 || w->compress_due_ms < earliest)) {
            earliest = w->compress_due_ms;
        }
        if (w->pty_paused && w->pty_pause_deadline_ms > 0 &&
            (earliest == 0 || w->pty_pause_deadline_ms < earliest)) {
            earliest = w->pty_pause_deadline_ms;
        }
    }
    for (size_t i = 0; i < s->client_count; i++) {
        VtdClient *c = s->clients[i];
        if (c->resnap_deadline_ms > 0 && (earliest == 0 || c->resnap_deadline_ms < earliest)) {
            earliest = c->resnap_deadline_ms;
        }
    }
    if (earliest == s->armed_deadline_ms && (earliest == 0 || earliest > now)) {
        return;
    }
    s->armed_deadline_ms = earliest;
    struct itimerspec its;
    memset(&its, 0, sizeof(its));
    if (earliest > 0) {
        uint64_t delta = earliest > now ? (earliest - now) : 1ULL;
        its.it_value.tv_sec = (time_t)(delta / 1000ULL);
        its.it_value.tv_nsec = (long)((delta % 1000ULL) * 1000000ULL);
    }
    timerfd_settime(s->timer_fd, 0, &its, NULL);
}

static void handle_timers(VtdServer *s) {
    uint64_t expirations = 0;
    ssize_t ignored = read(s->timer_fd, &expirations, sizeof(expirations));
    (void)ignored;
    s->armed_deadline_ms = 0;
    uint64_t now = now_ms();
    if (s->window_count == 0 && s->client_count == 0 && now >= s->idle_since_ms + IDLE_EXIT_MS) {
        s->stop = true;
        return;
    }
    for (size_t i = 0; i < s->window_count; ) {
        VtdWindow *w = s->windows[i];
        if (w->compress_due_ms > 0 && now >= w->compress_due_ms) {
            w->compress_due_ms = 0;
            if (w->vt) {
                GhosttyTerminalCompressionResult res;
                ghostty_terminal_compress(w->vt, GHOSTTY_TERMINAL_COMPRESSION_MODE_FULL, &res);
            }
            enforce_global_memory_budget(s);
        }
        if (w->pty_paused && w->pty_pause_deadline_ms > 0 && now >= w->pty_pause_deadline_ms) {
            w->pty_pause_deadline_ms = 0;
            if (w->attached && w->attached->live) {
                client_require_slow_resnap(w, w->attached);
            } else {
                window_update_pty_epoll(w);
            }
        }
        if (w->closing && now >= w->close_due_ms) {
            collect_owned_procs(w);
            if (!w->close_killed) {
                if (!signal_owned_procs(w, SIGKILL)) {
                    w->closing = false;
                    if (w->close_requester) {
                        client_send_error(w->close_requester, w->close_req_id, w->id,
                                          "Unable to terminate processes in window; window kept");
                    }
                    i++;
                    continue;
                }
                w->close_killed = true;
                w->close_due_ms = now + 50ULL;
                w->close_deadline_ms = now + 2000ULL;
                i++;
                continue;
            }
            if (owned_procs_running(w)) {
                if (now < w->close_deadline_ms) {
                    w->close_due_ms = now + 50ULL;
                    i++;
                    continue;
                }
                w->closing = false;
                if (w->close_requester) {
                    client_send_error(w->close_requester, w->close_req_id, w->id,
                                      "Processes still exiting; window kept, retry shortly");
                }
                i++;
                continue;
            }
            ByteBuf msg = {0};
            jb_puts(&msg, "{\"request\":"); jb_i64(&msg, w->close_req_id);
            jb_puts(&msg, ",\"id\":"); jb_escape(&msg, w->id);
            jb_puts(&msg, "}");
            destroy_window(s, w);
            broadcast_control(s, FRAME_CLOSED, msg.data, msg.len);
            bb_free(&msg);
            continue;
        }
        i++;
    }
    for (size_t i = 0; i < s->client_count; ) {
        VtdClient *c = s->clients[i];
        if (c->resnap_deadline_ms > 0 && now >= c->resnap_deadline_ms) {
            disconnect_client(s, c);
            continue;
        }
        i++;
    }
    if (s->window_count == 0 && s->client_count == 0) {
        s->idle_since_ms = now;
    }
    rearm_timer(s);
}

static void reap_children(VtdServer *s) {
    while (true) {
        int status = 0;
        pid_t pid = waitpid(-1, &status, WNOHANG);
        if (pid <= 0) break;
        int code = WIFEXITED(status) ? WEXITSTATUS(status) : (WIFSIGNALED(status) ? (128 + WTERMSIG(status)) : -1);
        for (size_t i = 0; i < s->window_count; i++) {
            VtdWindow *w = s->windows[i];
            if (w->child_pid == pid && w->running) {
                w->running = false;
                w->exit_code = code;
                vtd_clear_transient_status(w);
                vtd_recompute_semantic(w);
                w->state_dirty = true;
                flush_window_state_evt(w);
                uint64_t start_seq = w->next_seq++;
                uint8_t body[4];
                put_u32le(body, (uint32_t)code);
                emit_stream_event(w, start_seq, EVT_EXIT, body, sizeof(body));
                ByteBuf ev = {0};
                jb_puts(&ev, "{\"id\":"); jb_escape(&ev, w->id);
                jb_puts(&ev, ",\"exit\":"); jb_i64(&ev, code);
                jb_puts(&ev, "}");
                broadcast_control(s, FRAME_EXIT_EVT, ev.data, ev.len);
                bb_free(&ev);
                break;
            }
        }
    }
}

static void handle_pty_readable(VtdServer *s, VtdWindow *w) {
    uint8_t buf[32768];
    size_t total_read = 0;
    while (!w->pty_paused && total_read < MAX_PTY_READ_PER_TICK && w->pty_fd >= 0) {
        ssize_t n = read(w->pty_fd, buf, sizeof(buf));
        if (n > 0) {
            total_read += (size_t)n;
            uint64_t start_seq = w->next_seq;
            w->next_seq += (uint64_t)n;
            w->last_touch_ms = now_ms();
            if (w->vt) {
                ghostty_terminal_vt_write(w->vt, buf, (size_t)n);
                uint64_t act = 0;
                ghostty_terminal_compression_activity(w->vt, &act);
                if (act != w->last_activity) {
                    w->last_activity = act;
                    w->compress_due_ms = w->last_touch_ms + s->idle_compress_ms;
                }
            }
            emit_stream_event(w, start_seq, EVT_BYTES, buf, (size_t)n);
            window_update_pty_epoll(w);
            if ((size_t)n < sizeof(buf)) break;
        } else if (n == 0) {
            if (w->pty_in_epoll) {
                epoll_ctl(s->epoll_fd, EPOLL_CTL_DEL, w->pty_fd, NULL);
                w->pty_in_epoll = false;
            }
            close(w->pty_fd);
            w->pty_fd = -1;
            w->pty_out.len = 0;
            w->pty_epoll_out = false;
            w->pty_paused = false;
            w->pty_pause_deadline_ms = 0;
            break;
        } else {
            if (errno == EINTR) continue;
            if (errno == EAGAIN || errno == EWOULDBLOCK) break;
            if (w->pty_in_epoll) {
                epoll_ctl(s->epoll_fd, EPOLL_CTL_DEL, w->pty_fd, NULL);
                w->pty_in_epoll = false;
            }
            close(w->pty_fd);
            w->pty_fd = -1;
            w->pty_out.len = 0;
            w->pty_epoll_out = false;
            w->pty_paused = false;
            w->pty_pause_deadline_ms = 0;
            break;
        }
    }
    if (total_read > 0) {
        flush_window_state_evt(w);
        enforce_global_memory_budget(s);
        rearm_timer(s);
    }
}

static bool send_attach_snapshot(VtdClient *c, VtdWindow *w, uint32_t attach_gen,
                                 const char *compat_mode) {
    bool use_vt_compat = compat_mode && strcmp(compat_mode, "vt_formatter") == 0;
    uint64_t snapshot_next = w->next_seq;
    uint8_t *snap = NULL;
    size_t snap_len = 0;
    const char *mode_name = use_vt_compat ? "vt_formatter" : "ghostsnp";

    if (!use_vt_compat) {
        GhosttyResult rc = ghostty_snapshot_encode_alloc(w->vt, NULL, &snap, &snap_len);
        if (rc != GHOSTTY_SUCCESS) {
            client_send_error(c, 0, w->id, "Snapshot encode failed");
            return false;
        }
    } else {
        GhosttyFormatter fmt = NULL;
        if (ghostty_formatter_terminal_new(NULL, &fmt, w->vt) != GHOSTTY_SUCCESS) {
            client_send_error(c, 0, w->id, "Compat formatter init failed");
            return false;
        }
        GhosttyFormatterFormat emit = GHOSTTY_FORMATTER_FORMAT_VT;
        bool b_false = false;
        GhosttyFormatterExtras extras = GHOSTTY_FORMATTER_EXTRAS_ALL;
        if (ghostty_formatter_set(fmt, GHOSTTY_FORMATTER_OPT_EMIT, &emit) != GHOSTTY_SUCCESS ||
            ghostty_formatter_set(fmt, GHOSTTY_FORMATTER_OPT_UNWRAP, &b_false) != GHOSTTY_SUCCESS ||
            ghostty_formatter_set(fmt, GHOSTTY_FORMATTER_OPT_TRIM, &b_false) != GHOSTTY_SUCCESS ||
            ghostty_formatter_set(fmt, GHOSTTY_FORMATTER_OPT_EXTRAS, &extras) != GHOSTTY_SUCCESS) {
            ghostty_formatter_free(fmt);
            client_send_error(c, 0, w->id, "Compat formatter opt failed");
            return false;
        }
        GhosttyResult rc = ghostty_formatter_format_alloc(fmt, NULL, &snap, &snap_len);
        ghostty_formatter_free(fmt);
        if (rc != GHOSTTY_SUCCESS) {
            client_send_error(c, 0, w->id, "Compat formatter encode failed");
            return false;
        }
    }

    GhosttyString title = {0}, pwd = {0};
    ghostty_terminal_get(w->vt, GHOSTTY_TERMINAL_DATA_TITLE, &title);
    ghostty_terminal_get(w->vt, GHOSTTY_TERMINAL_DATA_PWD, &pwd);

    ByteBuf meta = {0};
    jb_puts(&meta, "{\"id\":"); jb_escape(&meta, w->id);
    jb_puts(&meta, ",\"attachGen\":"); jb_u64(&meta, attach_gen);
    jb_puts(&meta, ",\"pid\":"); jb_i64(&meta, (int64_t)w->child_pid);
    jb_puts(&meta, ",\"running\":"); jb_puts(&meta, w->running ? "true" : "false");
    jb_puts(&meta, ",\"exit\":"); jb_i64(&meta, w->exit_code);
    jb_puts(&meta, ",\"cols\":"); jb_u64(&meta, w->cols);
    jb_puts(&meta, ",\"rows\":"); jb_u64(&meta, w->rows);
    jb_puts(&meta, ",\"cw\":"); jb_u64(&meta, w->cell_w);
    jb_puts(&meta, ",\"ch\":"); jb_u64(&meta, w->cell_h);
    jb_puts(&meta, ",\"cmdState\":"); jb_i64(&meta, w->cmd_state);
    jb_puts(&meta, ",\"statusKind\":"); jb_i64(&meta, w->status_kind);
    jb_puts(&meta, ",\"statusProgress\":"); jb_i64(&meta, w->status_progress);
    jb_puts(&meta, ",\"statusMsg\":"); jb_escape(&meta, w->status_msg);
    jb_puts(&meta, ",\"statusApp\":"); jb_escape(&meta, w->status_app);
    jb_puts(&meta, ",\"scrollBack\":"); jb_u64(&meta, window_scroll_back(w));
    if (c->ui_ack) jb_puts(&meta, ",\"uiAck\":1");
    jb_puts(&meta, ",\"snapshotNext\":"); jb_u64(&meta, snapshot_next);
    jb_puts(&meta, ",\"snapMode\":"); jb_escape(&meta, mode_name);
    jb_puts(&meta, ",\"title\":"); jb_escape_bytes(&meta, title.ptr, title.len);
    jb_puts(&meta, ",\"pwd\":"); jb_escape_bytes(&meta, pwd.ptr, pwd.len);
    jb_puts(&meta, "}");

    c->sending_snap = true;
    bool ok = client_enqueue_frame(c, FRAME_ATTACH_META, 0, meta.data, meta.len);
    bb_free(&meta);

    size_t off = 0;
    while (ok && off < snap_len) {
        size_t chunk = snap_len - off;
        if (chunk > SNAP_CHUNK_MAX) chunk = SNAP_CHUNK_MAX;
        ok = client_enqueue_frame(c, FRAME_SNAP_CHUNK, 0, snap + off, chunk);
        off += chunk;
    }
    if (ok) ok = client_enqueue_frame(c, FRAME_SNAP_END, 0, NULL, 0);
    c->sending_snap = false;
    ghostty_free(NULL, snap, snap_len);

    if (!ok) return false;

    if (w->attached && w->attached != c) {
        VtdClient *old = w->attached;
        old->window = NULL;
        old->live = false;
        disconnect_client(w->srv, old);
    }
    w->attached = c;
    c->window = w;
    c->attach_gen = attach_gen;
    c->live = true;
    window_update_pty_epoll(w);

    if (use_vt_compat && w->pty_fd >= 0) {
        GhosttyTerminalScreen scr = GHOSTTY_TERMINAL_SCREEN_PRIMARY;
        if (ghostty_terminal_get(w->vt, GHOSTTY_TERMINAL_DATA_ACTIVE_SCREEN, &scr) == GHOSTTY_SUCCESS &&
            scr == GHOSTTY_TERMINAL_SCREEN_ALTERNATE) {
            pid_t fg = tcgetpgrp(w->pty_fd);
            if (fg > 1 && getsid(fg) == w->child_pid) kill(-fg, SIGWINCH);
        }
    }
    return true;
}

static bool env_has_value(const char *name) {
    const char *v = getenv(name);
    return v && v[0] != '\0';
}

static VtdWindow *create_window(VtdServer *s, const char *id, const char *name,
                                const char *script, uint16_t cols, uint16_t rows,
                                uint16_t cw, uint16_t ch, int64_t pixels, const char *app_json, size_t app_len) {
    uint16_t pixel_width = pty_width(cols, cw, pixels);
    int master_fd = -1;
    struct winsize ws;
    ws.ws_row = rows;
    ws.ws_col = cols;
    ws.ws_xpixel = pixel_width;
    ws.ws_ypixel = (unsigned short)(rows * ch);
    pid_t pid = forkpty(&master_fd, NULL, NULL, &ws);
    if (pid < 0) return NULL;
    if (pid == 0) {
        sigset_t empty;
        sigemptyset(&empty);
        sigprocmask(SIG_SETMASK, &empty, NULL);
        for (int sig = 1; sig < NSIG; sig++) {
            if (sig != SIGKILL && sig != SIGSTOP) signal(sig, SIG_DFL);
        }
        long maxfd = sysconf(_SC_OPEN_MAX);
        if (maxfd < 256 || maxfd > 65536) maxfd = 4096;
        for (int fd = 3; fd < (int)maxfd; fd++) close(fd);
        struct termios tios;
        if (tcgetattr(0, &tios) == 0 && (tios.c_iflag & IUTF8) == 0) {
            tios.c_iflag |= IUTF8;
            tcsetattr(0, TCSANOW, &tios);
        }
        setenv("TERM", "xterm-256color", 1);
        setenv("COLORTERM", "truecolor", 1);
        setenv("LUMA_ROOT_WINDOW", id, 1);
        setenv("LUMA_LANG", s->lang, 1);
        if (!env_has_value("LC_ALL") && !env_has_value("LC_CTYPE") && !env_has_value("LANG")) {
            setenv("LANG", "C.UTF-8", 1);
        }
        unsetenv("TMUX");
        execl("/bin/bash", "bash", "-c", script, (char *)NULL);
        _exit(127);
    }
    int fl = fcntl(master_fd, F_GETFL, 0);
    fcntl(master_fd, F_SETFL, fl | O_NONBLOCK);
    fcntl(master_fd, F_SETFD, FD_CLOEXEC);

    VtdWindow *w = (VtdWindow *)calloc(1, sizeof(VtdWindow));
    if (!w) { close(master_fd); kill(pid, SIGKILL); return NULL; }
    snprintf(w->id, sizeof(w->id), "%s", id);
    snprintf(w->name, sizeof(w->name), "%s", name && name[0] ? name : "Window");
    w->pty_fd = master_fd;
    w->child_pid = pid;
    w->running = true;
    w->cols = cols;
    w->rows = rows;
    w->cell_w = cw;
    w->cell_h = ch;
    w->pixel_width = pixel_width;
    w->last_touch_ms = now_ms();
    w->srv = s;
    if (!init_window_vt(w)) {
        close(master_fd);
        kill(pid, SIGKILL);
        free(w);
        return NULL;
    }
    if (app_json && app_len > 0) apply_appearance_json(w, app_json, app_len, false);

    struct epoll_event ev;
    ev.events = EPOLLIN;
    ev.data.ptr = w;
    if (epoll_ctl(s->epoll_fd, EPOLL_CTL_ADD, master_fd, &ev) != 0) {
        ghostty_terminal_free(w->vt);
        close(master_fd);
        kill(pid, SIGKILL);
        free(w);
        return NULL;
    }
    w->pty_in_epoll = true;
    s->windows[s->window_count++] = w;
    return w;
}

static bool handle_frame(VtdServer *s, VtdClient *c, uint8_t type, const uint8_t *payload, size_t len) {
    const char *js = (const char *)payload;
    if (!c->auth) {
        if (type != FRAME_HELLO) { disconnect_client(s, c); return false; }
        ByteBuf tok = {0}, role = {0}, abi = {0}, lang = {0};
        if (!json_get_str(js, len, "token", &tok) || !ct_equal((const char *)tok.data, s->token)) {
            bb_free(&tok);
            disconnect_client(s, c);
            return false;
        }
        if (json_get_str(js, len, "lang", &lang) &&
            (strcmp((const char *)lang.data, "zh") == 0 || strcmp((const char *)lang.data, "en") == 0)) {
            snprintf(s->lang, sizeof(s->lang), "%s", (const char *)lang.data);
        }
        bool is_att = json_get_str(js, len, "role", &role) && strcmp((const char *)role.data, "attach") == 0;
        bool abi_match = json_get_str(js, len, "abiId", &abi) &&
                         strcmp((const char *)abi.data, LUMA_VTD_ABI_ID) == 0;
        c->auth = true;
        c->is_attach = is_att;

        ByteBuf resp = {0};
        jb_puts(&resp, "{\"proto\":"); jb_i64(&resp, VTD_PROTO_VERSION);
        jb_puts(&resp, ",\"abiId\":"); jb_escape(&resp, LUMA_VTD_ABI_ID);
        jb_puts(&resp, ",\"abiMatch\":"); jb_puts(&resp, abi_match ? "true" : "false");
        jb_puts(&resp, ",\"compatModes\":[\"vt_formatter\"]");
        jb_puts(&resp, ",\"maxFrameIn\":"); jb_i64(&resp, (int64_t)MAX_FRAME_IN);
        jb_puts(&resp, ",\"serverPid\":"); jb_i64(&resp, (int64_t)getpid());
        jb_puts(&resp, ",\"windows\":[");
        for (size_t i = 0; i < s->window_count; i++) {
            if (i > 0) jb_puts(&resp, ",");
            jb_window_info(&resp, s->windows[i]);
        }
        jb_puts(&resp, "]}");
        bool queued = client_enqueue_frame(c, FRAME_HELLO_OK, 0, resp.data, resp.len);
        bb_free(&resp); bb_free(&tok); bb_free(&role); bb_free(&abi); bb_free(&lang);
        if (!queued) {
            disconnect_client(s, c);
            return false;
        }
        return true;
    }

    if (c->is_attach) {
        if (type == FRAME_ATTACH) {
            ByteBuf id = {0}, compat = {0};
            int64_t gen = 1, cols = 0, rows = 0, cw = 0, ch = 0;
            if (!json_get_str(js, len, "id", &id)) {
                client_send_error(c, 0, "", "Missing window ID");
                bb_free(&id);
                return true;
            }
            VtdWindow *w = find_window(s, (const char *)id.data);
            if (!w) {
                client_send_error(c, 0, (const char *)id.data,
                                  "Window no longer exists (backend restarted or window closed)");
                bb_free(&id);
                return true;
            }
            int64_t ui_ack = 0;
            json_get_i64(js, len, "uiAck", &ui_ack);
            c->ui_ack = ui_ack == 1;
            json_get_i64(js, len, "attachGen", &gen);
            json_get_i64(js, len, "cols", &cols);
            json_get_i64(js, len, "rows", &rows);
            json_get_i64(js, len, "cw", &cw);
            json_get_i64(js, len, "ch", &ch);
            size_t app_len = 0;
            const char *app_obj = json_find_field(js, len, "appearance", &app_len);
            if (app_obj && app_len > 0) apply_appearance_json(w, app_obj, app_len, false);
            int64_t pixels = 0;
            json_get_i64(js, len, "pixelWidth", &pixels);
            if (valid_dims(cols, rows, cw, ch)) {
                apply_resize_window(w, (uint16_t)cols, (uint16_t)rows,
                                    (uint16_t)cw, (uint16_t)ch, pixels, false);
            }
            const char *cm = json_get_str(js, len, "compatMode", &compat) ? (const char *)compat.data : NULL;
            bool ok = send_attach_snapshot(c, w, (uint32_t)gen, cm);
            bb_free(&id); bb_free(&compat);
            if (!ok) {
                disconnect_client(s, c);
                return false;
            }
            return client_is_alive(s, c);
        }
        if (type == FRAME_INPUT) {
            if (!c->window || !c->live || len < 4) return true;
            uint32_t gen = get_u32le(payload);
            if (gen != c->attach_gen) return true;
            if (!window_queue_pty_write(c->window, payload + 4, len - 4)) {
                client_send_error_code(c, 0, c->window->id, "input_rejected",
                                       strcmp(s->lang, "zh") == 0
                                           ? "终端输入缓冲区已满，本次输入未写入"
                                           : "Terminal input buffer full; input was not written");
            }
            return client_is_alive(s, c);
        }
        if (type == FRAME_RESIZE_REQ) {
            if (!c->window || !c->live || len < 12) return true;
            uint32_t gen = get_u32le(payload);
            if (gen != c->attach_gen) return true;
            uint16_t cols = get_u16le(payload + 4);
            uint16_t rows = get_u16le(payload + 6);
            uint16_t cw = get_u16le(payload + 8);
            uint16_t ch = get_u16le(payload + 10);
            if (valid_dims(cols, rows, cw, ch)) {
                apply_resize_window(c->window, cols, rows, cw, ch, len >= 14 ? get_u16le(payload + 12) : 0, true);
            }
            return client_is_alive(s, c);
        }
        if (type == FRAME_APPEARANCE_REQ) {
            if (!c->window || !c->live) return true;
            apply_appearance_json(c->window, js, len, true);
            return client_is_alive(s, c);
        }
        if (type == FRAME_SCROLL_REQ) {
            if (!c->window || !c->live || len < 8) return true;
            uint32_t gen = get_u32le(payload);
            if (gen != c->attach_gen) return true;
            uint32_t sb = get_u32le(payload + 4);
            apply_scroll_window(c->window, sb);
            return true;
        }
        return true;
    }

    int64_t req_id = 0;
    json_get_i64(js, len, "request", &req_id);

    if (type == FRAME_CREATE) {
        ByteBuf id = {0}, name = {0}, script = {0};
        int32_t sz[4] = { 80, 24, 0, 0 };
        size_t sn = json_get_i32_array(js, len, "size", sz, 4);
        if (!json_get_str(js, len, "id", &id) || !is_valid_win_id((const char *)id.data) ||
            find_window(s, (const char *)id.data) || s->window_count >= MAX_WINDOWS) {
            client_send_error(c, (int)req_id, id.data ? (const char *)id.data : "",
                              "Window exists or window limit reached");
            bb_free(&id);
            return true;
        }
        if (!json_get_str(js, len, "script", &script) || script.len > 32u * 1024u) {
            client_send_error(c, (int)req_id, (const char *)id.data, "Invalid startup script");
            bb_free(&id); bb_free(&script);
            return true;
        }
        if (sn != 4) { sz[0] = 80; sz[1] = 24; sz[2] = 0; sz[3] = 0; }
        if (!valid_dims(sz[0], sz[1], sz[2], sz[3])) {
            client_send_error(c, (int)req_id, (const char *)id.data, "Invalid terminal dimensions");
            bb_free(&id); bb_free(&script);
            return true;
        }
        json_get_str(js, len, "name", &name);
        size_t app_len = 0;
        const char *app_obj = json_find_field(js, len, "appearance", &app_len);
        int64_t pixels = 0;
        json_get_i64(js, len, "pixelWidth", &pixels);
        VtdWindow *w = create_window(s, (const char *)id.data,
                                     name.data ? (const char *)name.data : "Window",
                                     (const char *)script.data,
                                     (uint16_t)sz[0], (uint16_t)sz[1],
                                     (uint16_t)sz[2], (uint16_t)sz[3], pixels,
                                     app_obj, app_len);
        bool queued = true;
        if (!w) {
            client_send_error(c, (int)req_id, (const char *)id.data, "Failed to fork PTY window");
        } else {
            ByteBuf out = {0};
            jb_puts(&out, "{\"request\":"); jb_i64(&out, req_id);
            jb_puts(&out, ",\"id\":"); jb_escape(&out, w->id);
            jb_puts(&out, ",\"window\":"); jb_window_info(&out, w);
            jb_puts(&out, "}");
            queued = client_enqueue_frame(c, FRAME_CREATED, 0, out.data, out.len);
            bb_free(&out);
        }
        bb_free(&id); bb_free(&name); bb_free(&script);
        if (!queued) {
            disconnect_client(s, c);
            return false;
        }
        return true;
    }

    ByteBuf id = {0};
    if (!json_get_str(js, len, "id", &id)) {
        client_send_error(c, (int)req_id, "", "Missing window ID");
        bb_free(&id);
        return true;
    }
    VtdWindow *w = find_window(s, (const char *)id.data);
    if (!w) {
        client_send_error(c, (int)req_id, (const char *)id.data,
                          "Window no longer exists (backend restarted or window closed)");
        bb_free(&id);
        return true;
    }

    if (type == FRAME_RENAME) {
        ByteBuf name = {0};
        if (json_get_str(js, len, "name", &name)) {
            snprintf(w->name, sizeof(w->name), "%s", (const char *)name.data);
        }
        bb_free(&name);
    } else if (type == FRAME_INSPECT) {
        ByteBuf out = {0};
        jb_puts(&out, "{\"id\":"); jb_escape(&out, w->id);
        jb_puts(&out, ",\"window\":"); jb_window_info(&out, w);
        jb_puts(&out, "}");
        bool queued = client_enqueue_frame(c, FRAME_INFO, 0, out.data, out.len);
        bb_free(&out);
        if (!queued) {
            bb_free(&id);
            disconnect_client(s, c);
            return false;
        }
    } else if (type == FRAME_CLOSE) {
        if (w->closing) {
            w->close_requester = c;
            w->close_req_id = (int)req_id;
        } else {
            free(w->close_procs);
            w->close_procs = NULL;
            w->close_proc_count = 0;
            collect_owned_procs(w);
            if (!signal_owned_procs(w, SIGTERM)) {
                client_send_error(c, (int)req_id, w->id,
                                  "Unable to terminate processes in window; window kept");
            } else {
                w->closing = true;
                w->close_killed = false;
                w->close_req_id = (int)req_id;
                w->close_requester = c;
                w->close_due_ms = now_ms() + 500ULL;
                w->close_deadline_ms = 0;
                rearm_timer(s);
            }
        }
    }
    bb_free(&id);
    return client_is_alive(s, c);
}

static void disconnect_client(VtdServer *s, VtdClient *c) {
    if (c->fd < 0) return;
    epoll_ctl(s->epoll_fd, EPOLL_CTL_DEL, c->fd, NULL);
    close(c->fd);
    c->fd = -1;
    if (c->window && c->window->attached == c) {
        c->window->attached = NULL;
        window_update_pty_epoll(c->window);
    }
    for (size_t i = 0; i < s->window_count; i++) {
        if (s->windows[i]->close_requester == c) s->windows[i]->close_requester = NULL;
    }
    for (size_t i = 0; i < s->client_count; i++) {
        if (s->clients[i] == c) {
            s->clients[i] = s->clients[--s->client_count];
            break;
        }
    }
    bb_free(&c->in_buf);
    bb_free(&c->out_buf);
    free(c);
    if (s->window_count == 0 && s->client_count == 0) {
        s->idle_since_ms = now_ms();
        rearm_timer(s);
    }
}

static void handle_client_io(VtdServer *s, VtdClient *c, uint32_t events) {
    if (events & EPOLLOUT) {
        while (c->out_off < c->out_buf.len) {
            ssize_t n = send(c->fd, c->out_buf.data + c->out_off, c->out_buf.len - c->out_off, MSG_NOSIGNAL);
            if (n > 0) c->out_off += (size_t)n;
            else if (n < 0 && errno == EINTR) continue;
            else if (n < 0 && (errno == EAGAIN || errno == EWOULDBLOCK)) break;
            else { disconnect_client(s, c); return; }
        }
        if (c->out_off >= c->out_buf.len) {
            client_out_compact(c, 0);
        }
        client_update_epoll(c);
        if (c->window) window_update_pty_epoll(c->window);
    }
    if (events & (EPOLLIN | EPOLLHUP | EPOLLERR)) {
        uint8_t buf[32768];
        while (true) {
            ssize_t n = recv(c->fd, buf, sizeof(buf), 0);
            if (n > 0) {
                if (c->in_buf.len + (size_t)n > MAX_FRAME_IN + 6u + sizeof(buf)) {
                    disconnect_client(s, c);
                    return;
                }
                if (!bb_append(&c->in_buf, buf, (size_t)n)) {
                    disconnect_client(s, c);
                    return;
                }
                while (c->in_buf.len >= 6u) {
                    uint8_t type = c->in_buf.data[0];
                    uint32_t plen = get_u32le(c->in_buf.data + 2);
                    if (plen > MAX_FRAME_IN) { disconnect_client(s, c); return; }
                    if (c->in_buf.len < 6u + (size_t)plen) break;
                    uint8_t stack_copy[4096];
                    uint8_t *copy = NULL;
                    if (plen > 0) {
                        copy = plen < sizeof(stack_copy) ? stack_copy : (uint8_t *)malloc((size_t)plen + 1u);
                        if (!copy) { disconnect_client(s, c); return; }
                        memcpy(copy, c->in_buf.data + 6u, (size_t)plen);
                        copy[plen] = 0;
                    }
                    bb_consume(&c->in_buf, 6u + (size_t)plen);
                    bool alive = handle_frame(s, c, type, copy, (size_t)plen);
                    if (copy != stack_copy) free(copy);
                    if (!alive || !client_is_alive(s, c)) return;
                }
            } else if (n == 0) {
                disconnect_client(s, c);
                return;
            } else {
                if (errno == EINTR) continue;
                if (errno == EAGAIN || errno == EWOULDBLOCK) break;
                disconnect_client(s, c);
                return;
            }
        }
    }
}

static void accept_client(VtdServer *s) {
    while (true) {
        int fd = accept4(s->listen_fd, NULL, NULL, SOCK_NONBLOCK | SOCK_CLOEXEC);
        if (fd < 0) {
            if (errno == EINTR) continue;
            break;
        }
        struct ucred cred;
        socklen_t clen = sizeof(cred);
        if (getsockopt(fd, SOL_SOCKET, SO_PEERCRED, &cred, &clen) != 0 ||
            (cred.uid != 0 && cred.uid != s->allowed_uid) ||
            s->client_count >= MAX_CLIENTS) {
            close(fd);
            continue;
        }
        VtdClient *c = (VtdClient *)calloc(1, sizeof(VtdClient));
        if (!c) { close(fd); continue; }
        c->fd = fd;
        c->srv = s;
        struct epoll_event ev;
        ev.events = EPOLLIN;
        ev.data.ptr = c;
        if (epoll_ctl(s->epoll_fd, EPOLL_CTL_ADD, fd, &ev) != 0) {
            close(fd);
            free(c);
            continue;
        }
        s->clients[s->client_count++] = c;
    }
}

static bool read_token_file(const char *path, char *out, size_t cap) {
    int fd = open(path, O_RDONLY | O_CLOEXEC);
    if (fd < 0) return false;
    ssize_t n = read(fd, out, cap - 1);
    close(fd);
    if (n <= 0) return false;
    out[n] = '\0';
    while (n > 0 && (out[n - 1] == '\n' || out[n - 1] == '\r' || out[n - 1] == ' ')) {
        out[--n] = '\0';
    }
    if (n != 64) return false;
    for (ssize_t i = 0; i < n; i++) {
        char c = out[i];
        if (!((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f'))) return false;
    }
    return true;
}

static int bind_abstract_socket(const char *name) {
    size_t nlen = strlen(name);
    if (nlen == 0 || nlen >= sizeof(((struct sockaddr_un *)0)->sun_path) - 1) return -1;
    int fd = socket(AF_UNIX, SOCK_STREAM | SOCK_NONBLOCK | SOCK_CLOEXEC, 0);
    if (fd < 0) return -1;
    struct sockaddr_un addr;
    memset(&addr, 0, sizeof(addr));
    addr.sun_family = AF_UNIX;
    addr.sun_path[0] = '\0';
    memcpy(addr.sun_path + 1, name, nlen);
    socklen_t alen = (socklen_t)(offsetof(struct sockaddr_un, sun_path) + 1 + nlen);
    if (bind(fd, (struct sockaddr *)&addr, alen) != 0 || listen(fd, 16) != 0) {
        int saved = errno;
        close(fd);
        errno = saved;
        return -1;
    }
    return fd;
}

static int daemonize_and_notify(int *ready_pipe_w) {
    int pfd[2];
    if (pipe2(pfd, O_CLOEXEC) != 0) return -1;
    pid_t pid = fork();
    if (pid < 0) { close(pfd[0]); close(pfd[1]); return -1; }
    if (pid > 0) {
        close(pfd[1]);
        uint8_t status = 1;
        ssize_t n = read(pfd[0], &status, 1);
        close(pfd[0]);
        _exit(n == 1 && status == 0 ? 0 : 1);
    }
    close(pfd[0]);
    setsid();
    pid_t pid2 = fork();
    if (pid2 < 0) { close(pfd[1]); _exit(1); }
    if (pid2 > 0) { close(pfd[1]); _exit(0); }
    int nullfd = open("/dev/null", O_RDWR);
    if (nullfd >= 0) {
        dup2(nullfd, 0);
        dup2(nullfd, 1);
        dup2(nullfd, 2);
        if (nullfd > 2) close(nullfd);
    }
    *ready_pipe_w = pfd[1];
    return 0;
}

int main(int argc, char **argv) {
    const char *sock_name = NULL;
    const char *token_file = NULL;
    long uid_arg = -1;
    long mem_cap_mb = 128;
    long live_out_kb = 4096;
    long idle_compress_ms = (long)IDLE_COMPRESS_MS;
    bool daemonize = false;
    for (int i = 1; i < argc; i++) {
        if (strcmp(argv[i], "--daemonize") == 0) daemonize = true;
        else if (strcmp(argv[i], "--socket") == 0 && i + 1 < argc) sock_name = argv[++i];
        else if (strcmp(argv[i], "--token-file") == 0 && i + 1 < argc) token_file = argv[++i];
        else if (strcmp(argv[i], "--uid") == 0 && i + 1 < argc) uid_arg = strtol(argv[++i], NULL, 10);
        else if (strcmp(argv[i], "--mem-cap-mb") == 0 && i + 1 < argc) mem_cap_mb = strtol(argv[++i], NULL, 10);
        else if (strcmp(argv[i], "--live-out-cap-kb") == 0 && i + 1 < argc) live_out_kb = strtol(argv[++i], NULL, 10);
        else if (strcmp(argv[i], "--idle-compress-ms") == 0 && i + 1 < argc) idle_compress_ms = strtol(argv[++i], NULL, 10);
        else if (strcmp(argv[i], "--abi") == 0) { printf("%s\n", LUMA_VTD_ABI_ID); return 0; }
    }
    if (!sock_name || !token_file || uid_arg < 0) {
        fprintf(stderr, "Usage: luma-vtd [--daemonize] --socket NAME --uid UID --token-file PATH\n");
        return 2;
    }

    VtdServer srv;
    memset(&srv, 0, sizeof(srv));
    srv.allowed_uid = (uid_t)uid_arg;
    if (mem_cap_mb < 4) mem_cap_mb = 4;
    if (mem_cap_mb > 512) mem_cap_mb = 512;
    srv.mem_cap_bytes = (uint64_t)mem_cap_mb * 1024ULL * 1024ULL;
    if (live_out_kb < 64) live_out_kb = 64;
    if (live_out_kb > 16384) live_out_kb = 16384;
    srv.live_out_cap = (size_t)live_out_kb * 1024u;
    if (idle_compress_ms < 50) idle_compress_ms = 50;
    if (idle_compress_ms > 60000) idle_compress_ms = 60000;
    srv.idle_compress_ms = (uint64_t)idle_compress_ms;
    const char *env_lang = getenv("LUMA_LANG");
    snprintf(srv.lang, sizeof(srv.lang), "%s",
             (env_lang && strncmp(env_lang, "en", 2) == 0) ? "en" : "zh");
    if (!read_token_file(token_file, srv.token, sizeof(srv.token))) {
        fprintf(stderr, "Invalid token file\n");
        return 1;
    }

    int ready_w = -1;
    if (daemonize && daemonize_and_notify(&ready_w) != 0) return 1;

    signal(SIGPIPE, SIG_IGN);
    srv.listen_fd = bind_abstract_socket(sock_name);
    if (srv.listen_fd < 0) {
        if (errno == EADDRINUSE && ready_w >= 0) {
            uint8_t ok = 0;
            ssize_t ignored = write(ready_w, &ok, 1);
            (void)ignored;
            close(ready_w);
            return 0;
        }
        if (ready_w >= 0) close(ready_w);
        return 1;
    }

    srv.epoll_fd = epoll_create1(EPOLL_CLOEXEC);
    srv.timer_fd = timerfd_create(CLOCK_MONOTONIC, TFD_NONBLOCK | TFD_CLOEXEC);
    int wpipe[2];
    if (srv.epoll_fd < 0 || srv.timer_fd < 0 || pipe2(wpipe, O_NONBLOCK | O_CLOEXEC) != 0) {
        if (ready_w >= 0) close(ready_w);
        return 1;
    }
    srv.wake_r = wpipe[0];
    srv.wake_w = wpipe[1];
    g_wake_w = srv.wake_w;
    signal(SIGCHLD, on_sigchld);

    static int TAG_LISTEN = 1, TAG_TIMER = 2, TAG_SIGNAL = 3;
    struct epoll_event ev;
    ev.events = EPOLLIN; ev.data.ptr = &TAG_LISTEN;
    epoll_ctl(srv.epoll_fd, EPOLL_CTL_ADD, srv.listen_fd, &ev);
    ev.events = EPOLLIN; ev.data.ptr = &TAG_TIMER;
    epoll_ctl(srv.epoll_fd, EPOLL_CTL_ADD, srv.timer_fd, &ev);
    ev.events = EPOLLIN; ev.data.ptr = &TAG_SIGNAL;
    epoll_ctl(srv.epoll_fd, EPOLL_CTL_ADD, srv.wake_r, &ev);

    srv.idle_since_ms = now_ms();
    rearm_timer(&srv);

    if (ready_w >= 0) {
        uint8_t ok = 0;
        ssize_t ignored = write(ready_w, &ok, 1);
        (void)ignored;
        close(ready_w);
    }

    struct epoll_event events[32];
    while (!srv.stop) {
        int nfds = epoll_wait(srv.epoll_fd, events, 32, -1);
        if (nfds < 0) {
            if (errno == EINTR) continue;
            break;
        }
        for (int i = 0; i < nfds; i++) {
            void *p = events[i].data.ptr;
            if (p == &TAG_LISTEN) {
                accept_client(&srv);
            } else if (p == &TAG_TIMER) {
                handle_timers(&srv);
            } else if (p == &TAG_SIGNAL) {
                uint8_t drain[256];
                while (read(srv.wake_r, drain, sizeof(drain)) > 0) {}
                reap_children(&srv);
            } else {
                bool is_win = false;
                for (size_t wi = 0; wi < srv.window_count; wi++) {
                    if (srv.windows[wi] == p) {
                        is_win = true;
                        VtdWindow *w = (VtdWindow *)p;
                        if (events[i].events & (EPOLLOUT | EPOLLHUP | EPOLLERR)) {
                            window_flush_pty_write(w);
                            if ((events[i].events & (EPOLLHUP | EPOLLERR)) && w->pty_out.len > 0) {
                                w->pty_out.len = 0;
                                window_update_pty_epoll(w);
                            }
                        }
                        if (events[i].events & (EPOLLIN | EPOLLHUP | EPOLLERR)) handle_pty_readable(&srv, w);
                        break;
                    }
                }
                if (!is_win) {
                    for (size_t ci = 0; ci < srv.client_count; ci++) {
                        if (srv.clients[ci] == p) {
                            handle_client_io(&srv, (VtdClient *)p, events[i].events);
                            break;
                        }
                    }
                }
            }
        }
    }

    while (srv.client_count > 0) disconnect_client(&srv, srv.clients[0]);
    while (srv.window_count > 0) destroy_window(&srv, srv.windows[0]);
    close(srv.wake_r);
    close(srv.wake_w);
    close(srv.timer_fd);
    close(srv.listen_fd);
    close(srv.epoll_fd);
    return 0;
}
