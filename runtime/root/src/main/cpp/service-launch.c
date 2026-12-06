#define _GNU_SOURCE
#include <arpa/inet.h>
#include <ctype.h>
#include <errno.h>
#include <fcntl.h>
#include <limits.h>
#include <netinet/in.h>
#include <poll.h>
#include <signal.h>
#include <stdarg.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <strings.h>
#include <sys/file.h>
#include <sys/random.h>
#include <sys/resource.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <sys/types.h>
#include <sys/wait.h>
#include <sys/xattr.h>
#include <time.h>
#include <unistd.h>

#ifndef SYS_pidfd_open
#define SYS_pidfd_open 434
#endif
#ifndef SYS_pidfd_send_signal
#define SYS_pidfd_send_signal 424
#endif
#ifndef SYS_close_range
#define SYS_close_range 436
#endif

#define MAX_BUF_BYTES (2U * 1024U * 1024U)
#define MAX_STATE_BYTES (256U * 1024U)
#define MAX_CMDLINE_BYTES (64U * 1024U)
#define MAX_TEMPLATE_ARGS 256U
#define MAX_JSON_DEPTH 32

typedef struct {
    char *data;
    size_t len;
    size_t cap;
} buf_t;

typedef struct {
    char **items;
    size_t count;
} str_list_t;

typedef struct {
    bool has_pid;
    int64_t pid;
    char *stamp;
    char *url;
} saved_state_t;

static bool is_english(void) {
    const char *lang = getenv("LUMA_LANG");
    if (!lang || !lang[0]) return false;
    return (lang[0] == 'e' || lang[0] == 'E') && (lang[1] == 'n' || lang[1] == 'N');
}

static void die_msg(const char *msg) {
    fprintf(stderr, "%s\n", msg);
    exit(1);
}

static void die_bilingual(const char *en, const char *zh) {
    die_msg(is_english() ? en : zh);
}

static void die_name_bilingual(const char *name, const char *en_suffix, const char *zh_suffix) {
    fprintf(stderr, "%s%s\n", name, is_english() ? en_suffix : zh_suffix);
    exit(1);
}

static int64_t monotonic_ms(void) {
    struct timespec ts;
    if (clock_gettime(CLOCK_MONOTONIC, &ts) != 0) return 0;
    return (int64_t)ts.tv_sec * 1000 + (int64_t)(ts.tv_nsec / 1000000);
}

static void sleep_ms(int64_t ms) {
    if (ms <= 0) return;
    struct timespec req;
    req.tv_sec = ms / 1000;
    req.tv_nsec = (ms % 1000) * 1000000L;
    while (nanosleep(&req, &req) != 0 && errno == EINTR) {
    }
}

static void buf_free(buf_t *b) {
    free(b->data);
    b->data = NULL;
    b->len = 0;
    b->cap = 0;
}

static bool buf_reserve(buf_t *b, size_t extra) {
    if (extra > MAX_BUF_BYTES || b->len > MAX_BUF_BYTES - extra) return false;
    size_t need = b->len + extra + 1;
    if (need <= b->cap) return true;
    size_t ncap = b->cap ? b->cap : 64;
    while (ncap < need) {
        if (ncap > MAX_BUF_BYTES / 2) {
            ncap = need;
            break;
        }
        ncap *= 2;
    }
    if (ncap > MAX_BUF_BYTES + 1) ncap = MAX_BUF_BYTES + 1;
    if (ncap < need) return false;
    char *p = realloc(b->data, ncap);
    if (!p) return false;
    b->data = p;
    b->cap = ncap;
    return true;
}

static bool buf_push(buf_t *b, char c) {
    if (!buf_reserve(b, 1)) return false;
    b->data[b->len++] = c;
    b->data[b->len] = '\0';
    return true;
}

static bool buf_append(buf_t *b, const char *s, size_t n) {
    if (!buf_reserve(b, n)) return false;
    if (n > 0) memcpy(b->data + b->len, s, n);
    b->len += n;
    b->data[b->len] = '\0';
    return true;
}

static bool buf_append_str(buf_t *b, const char *s) {
    return buf_append(b, s, strlen(s));
}

static bool buf_append_json_str(buf_t *b, const char *s) {
    if (!buf_push(b, '"')) return false;
    for (const unsigned char *p = (const unsigned char *)s; *p; p++) {
        unsigned char c = *p;
        switch (c) {
            case '"': if (!buf_append(b, "\\\"", 2)) return false; break;
            case '\\': if (!buf_append(b, "\\\\", 2)) return false; break;
            case '\b': if (!buf_append(b, "\\b", 2)) return false; break;
            case '\f': if (!buf_append(b, "\\f", 2)) return false; break;
            case '\n': if (!buf_append(b, "\\n", 2)) return false; break;
            case '\r': if (!buf_append(b, "\\r", 2)) return false; break;
            case '\t': if (!buf_append(b, "\\t", 2)) return false; break;
            default:
                if (c < 0x20) {
                    char esc[7];
                    snprintf(esc, sizeof(esc), "\\u%04x", (unsigned int)c);
                    if (!buf_append(b, esc, 6)) return false;
                } else {
                    if (!buf_push(b, (char)c)) return false;
                }
                break;
        }
    }
    return buf_push(b, '"');
}

static bool buf_append_utf8(buf_t *b, uint32_t cp) {
    if (cp <= 0x7FU) {
        return buf_push(b, (char)cp);
    } else if (cp <= 0x7FFU) {
        char out[2] = {
            (char)(0xC0U | (cp >> 6)),
            (char)(0x80U | (cp & 0x3FU))
        };
        return buf_append(b, out, 2);
    } else if (cp <= 0xFFFFU) {
        char out[3] = {
            (char)(0xE0U | (cp >> 12)),
            (char)(0x80U | ((cp >> 6) & 0x3FU)),
            (char)(0x80U | (cp & 0x3FU))
        };
        return buf_append(b, out, 3);
    } else if (cp <= 0x10FFFFU) {
        char out[4] = {
            (char)(0xF0U | (cp >> 18)),
            (char)(0x80U | ((cp >> 12) & 0x3FU)),
            (char)(0x80U | ((cp >> 6) & 0x3FU)),
            (char)(0x80U | (cp & 0x3FU))
        };
        return buf_append(b, out, 4);
    }
    return false;
}

static void json_skip_ws(const char **p) {
    while (**p == ' ' || **p == '\t' || **p == '\r' || **p == '\n') (*p)++;
}

static int hex_val(char c) {
    if (c >= '0' && c <= '9') return c - '0';
    if (c >= 'a' && c <= 'f') return 10 + (c - 'a');
    if (c >= 'A' && c <= 'F') return 10 + (c - 'A');
    return -1;
}

static bool parse_hex4(const char **p, uint32_t *out) {
    uint32_t v = 0;
    for (int i = 0; i < 4; i++) {
        int d = hex_val((*p)[i]);
        if (d < 0) return false;
        v = (v << 4) | (uint32_t)d;
    }
    *p += 4;
    *out = v;
    return true;
}

static bool json_parse_string(const char **p, bool forbid_nul, char **out) {
    if (**p != '"') return false;
    (*p)++;
    buf_t b = {0};
    if (!buf_reserve(&b, 16)) return false;
    b.data[0] = '\0';
    while (**p && **p != '"') {
        unsigned char c = (unsigned char)**p;
        if (c < 0x20) {
            buf_free(&b);
            return false;
        }
        if (c != '\\') {
            if (!buf_push(&b, (char)c)) {
                buf_free(&b);
                return false;
            }
            (*p)++;
            continue;
        }
        (*p)++;
        char esc = **p;
        if (!esc) {
            buf_free(&b);
            return false;
        }
        (*p)++;
        switch (esc) {
            case '"': if (!buf_push(&b, '"')) { buf_free(&b); return false; } break;
            case '\\': if (!buf_push(&b, '\\')) { buf_free(&b); return false; } break;
            case '/': if (!buf_push(&b, '/')) { buf_free(&b); return false; } break;
            case 'b': if (!buf_push(&b, '\b')) { buf_free(&b); return false; } break;
            case 'f': if (!buf_push(&b, '\f')) { buf_free(&b); return false; } break;
            case 'n': if (!buf_push(&b, '\n')) { buf_free(&b); return false; } break;
            case 'r': if (!buf_push(&b, '\r')) { buf_free(&b); return false; } break;
            case 't': if (!buf_push(&b, '\t')) { buf_free(&b); return false; } break;
            case 'u': {
                uint32_t cp = 0;
                if (!parse_hex4(p, &cp)) {
                    buf_free(&b);
                    return false;
                }
                if (cp >= 0xD800U && cp <= 0xDBFFU) {
                    if ((*p)[0] != '\\' || (*p)[1] != 'u') {
                        buf_free(&b);
                        return false;
                    }
                    *p += 2;
                    uint32_t lo = 0;
                    if (!parse_hex4(p, &lo) || lo < 0xDC00U || lo > 0xDFFFU) {
                        buf_free(&b);
                        return false;
                    }
                    cp = 0x10000U + (((cp - 0xD800U) << 10) | (lo - 0xDC00U));
                } else if (cp >= 0xDC00U && cp <= 0xDFFFU) {
                    buf_free(&b);
                    return false;
                }
                if (forbid_nul && cp == 0) {
                    buf_free(&b);
                    return false;
                }
                if (!buf_append_utf8(&b, cp)) {
                    buf_free(&b);
                    return false;
                }
                break;
            }
            default:
                buf_free(&b);
                return false;
        }
    }
    if (**p != '"') {
        buf_free(&b);
        return false;
    }
    (*p)++;
    if (out) {
        *out = b.data;
    } else {
        buf_free(&b);
    }
    return true;
}

static bool json_skip_value(const char **p, int depth) {
    if (depth > MAX_JSON_DEPTH) return false;
    json_skip_ws(p);
    char c = **p;
    if (c == '"') {
        return json_parse_string(p, false, NULL);
    }
    if (c == '{') {
        (*p)++;
        json_skip_ws(p);
        if (**p == '}') {
            (*p)++;
            return true;
        }
        while (true) {
            json_skip_ws(p);
            if (!json_parse_string(p, false, NULL)) return false;
            json_skip_ws(p);
            if (**p != ':') return false;
            (*p)++;
            if (!json_skip_value(p, depth + 1)) return false;
            json_skip_ws(p);
            if (**p == ',') {
                (*p)++;
                continue;
            }
            if (**p == '}') {
                (*p)++;
                return true;
            }
            return false;
        }
    }
    if (c == '[') {
        (*p)++;
        json_skip_ws(p);
        if (**p == ']') {
            (*p)++;
            return true;
        }
        while (true) {
            if (!json_skip_value(p, depth + 1)) return false;
            json_skip_ws(p);
            if (**p == ',') {
                (*p)++;
                continue;
            }
            if (**p == ']') {
                (*p)++;
                return true;
            }
            return false;
        }
    }
    if (strncmp(*p, "true", 4) == 0) {
        *p += 4;
        return true;
    }
    if (strncmp(*p, "false", 5) == 0) {
        *p += 5;
        return true;
    }
    if (strncmp(*p, "null", 4) == 0) {
        *p += 4;
        return true;
    }
    if (c == '-' || (c >= '0' && c <= '9')) {
        if (**p == '-') (*p)++;
        if (**p == '0') {
            (*p)++;
        } else if (**p >= '1' && **p <= '9') {
            while (**p >= '0' && **p <= '9') (*p)++;
        } else {
            return false;
        }
        if (**p == '.') {
            (*p)++;
            if (!(**p >= '0' && **p <= '9')) return false;
            while (**p >= '0' && **p <= '9') (*p)++;
        }
        if (**p == 'e' || **p == 'E') {
            (*p)++;
            if (**p == '+' || **p == '-') (*p)++;
            if (!(**p >= '0' && **p <= '9')) return false;
            while (**p >= '0' && **p <= '9') (*p)++;
        }
        return true;
    }
    return false;
}

static bool json_parse_strict_int64(const char **p, int64_t *out) {
    const char *start = *p;
    bool neg = false;
    if (**p == '-') {
        neg = true;
        (*p)++;
    }
    if (**p == '0') {
        (*p)++;
        if (**p >= '0' && **p <= '9') {
            *p = start;
            return false;
        }
    } else if (**p >= '1' && **p <= '9') {
        while (**p >= '0' && **p <= '9') (*p)++;
    } else {
        *p = start;
        return false;
    }
    if (**p == '.' || **p == 'e' || **p == 'E') {
        *p = start;
        return false;
    }
    char numbuf[32];
    size_t n = (size_t)(*p - start);
    if (n == 0 || n >= sizeof(numbuf)) {
        *p = start;
        return false;
    }
    memcpy(numbuf, start, n);
    numbuf[n] = '\0';
    errno = 0;
    char *endptr = NULL;
    long long val = strtoll(numbuf, &endptr, 10);
    if (errno != 0 || !endptr || *endptr != '\0') {
        *p = start;
        return false;
    }
    (void)neg;
    *out = (int64_t)val;
    return true;
}

static void str_list_free(str_list_t *list) {
    if (!list) return;
    for (size_t i = 0; i < list->count; i++) free(list->items[i]);
    free(list->items);
    list->items = NULL;
    list->count = 0;
}

static bool json_parse_str_array(const char *text, str_list_t *out) {
    out->items = NULL;
    out->count = 0;
    const char *p = text;
    json_skip_ws(&p);
    if (*p != '[') return false;
    p++;
    json_skip_ws(&p);
    if (*p == ']') return false;
    size_t cap = 8;
    out->items = calloc(cap, sizeof(char *));
    if (!out->items) return false;
    while (true) {
        json_skip_ws(&p);
        char *item = NULL;
        if (!json_parse_string(&p, true, &item)) {
            str_list_free(out);
            return false;
        }
        if (out->count >= MAX_TEMPLATE_ARGS) {
            free(item);
            str_list_free(out);
            return false;
        }
        if (out->count == cap) {
            cap *= 2;
            char **next = realloc(out->items, cap * sizeof(char *));
            if (!next) {
                free(item);
                str_list_free(out);
                return false;
            }
            out->items = next;
        }
        out->items[out->count++] = item;
        json_skip_ws(&p);
        if (*p == ',') {
            p++;
            continue;
        }
        if (*p == ']') {
            p++;
            break;
        }
        str_list_free(out);
        return false;
    }
    json_skip_ws(&p);
    if (*p != '\0') {
        str_list_free(out);
        return false;
    }
    return true;
}

static void saved_state_free(saved_state_t *st) {
    free(st->stamp);
    free(st->url);
    st->stamp = NULL;
    st->url = NULL;
    st->has_pid = false;
    st->pid = 0;
}

static void json_parse_state(const char *text, saved_state_t *st) {
    memset(st, 0, sizeof(*st));
    const char *p = text;
    json_skip_ws(&p);
    if (*p != '{') return;
    p++;
    json_skip_ws(&p);
    if (*p == '}') return;
    while (true) {
        json_skip_ws(&p);
        char *key = NULL;
        if (!json_parse_string(&p, true, &key)) {
            saved_state_free(st);
            return;
        }
        json_skip_ws(&p);
        if (*p != ':') {
            free(key);
            saved_state_free(st);
            return;
        }
        p++;
        json_skip_ws(&p);
        bool ok = true;
        if (strcmp(key, "pid") == 0) {
            int64_t val = 0;
            if (json_parse_strict_int64(&p, &val)) {
                st->has_pid = true;
                st->pid = val;
            } else {
                st->has_pid = false;
                st->pid = 0;
                ok = json_skip_value(&p, 1);
            }
        } else if (strcmp(key, "stamp") == 0) {
            free(st->stamp);
            st->stamp = NULL;
            if (*p == '"') {
                ok = json_parse_string(&p, true, &st->stamp);
            } else {
                ok = json_skip_value(&p, 1);
            }
        } else if (strcmp(key, "url") == 0) {
            free(st->url);
            st->url = NULL;
            if (*p == '"') {
                ok = json_parse_string(&p, true, &st->url);
            } else {
                ok = json_skip_value(&p, 1);
            }
        } else {
            ok = json_skip_value(&p, 1);
        }
        free(key);
        if (!ok) {
            saved_state_free(st);
            return;
        }
        json_skip_ws(&p);
        if (*p == ',') {
            p++;
            continue;
        }
        if (*p == '}') {
            p++;
            break;
        }
        saved_state_free(st);
        return;
    }
    json_skip_ws(&p);
    if (*p != '\0') {
        saved_state_free(st);
    }
}

static int open_reg(const char *path, int flags, mode_t mode) {
    int fd = open(path, flags | O_NOFOLLOW | O_CLOEXEC, mode);
    if (fd < 0) return -1;
    struct stat st;
    if (fstat(fd, &st) != 0 || !S_ISREG(st.st_mode)) {
        int err = errno ? errno : EINVAL;
        close(fd);
        errno = err;
        return -1;
    }
    return fd;
}

static bool read_fd_all(int fd, size_t max_bytes, char **out_buf, size_t *out_len) {
    size_t cap = 4096;
    if (cap > max_bytes + 1) cap = max_bytes + 1;
    char *buf = malloc(cap);
    if (!buf) return false;
    size_t len = 0;
    while (true) {
        if (len >= max_bytes) {
            free(buf);
            return false;
        }
        if (len + 1 >= cap) {
            size_t ncap = cap * 2;
            if (ncap > max_bytes + 1) ncap = max_bytes + 1;
            char *next = realloc(buf, ncap);
            if (!next) {
                free(buf);
                return false;
            }
            buf = next;
            cap = ncap;
        }
        ssize_t n = read(fd, buf + len, cap - len - 1);
        if (n < 0) {
            if (errno == EINTR) continue;
            free(buf);
            return false;
        }
        if (n == 0) break;
        len += (size_t)n;
    }
    buf[len] = '\0';
    *out_buf = buf;
    if (out_len) *out_len = len;
    return true;
}

static bool write_all(int fd, const char *data, size_t len) {
    size_t off = 0;
    while (off < len) {
        ssize_t n = write(fd, data + off, len - off);
        if (n < 0) {
            if (errno == EINTR) continue;
            return false;
        }
        off += (size_t)n;
    }
    return true;
}

static bool read_stamp(pid_t pid, char *out, size_t out_cap) {
    if (pid <= 0) return false;
    char path[64];
    snprintf(path, sizeof(path), "/proc/%ld/stat", (long)pid);
    int fd = open(path, O_RDONLY | O_CLOEXEC);
    if (fd < 0) return false;
    char *data = NULL;
    size_t len = 0;
    bool ok = read_fd_all(fd, 8192, &data, &len);
    close(fd);
    if (!ok || !data || len < 4) {
        free(data);
        return false;
    }
    const char *after = NULL;
    for (size_t i = len - 1; i >= 1; i--) {
        if (data[i - 1] == ')' && data[i] == ' ') {
            after = data + i + 1;
            break;
        }
    }
    if (!after) {
        free(data);
        return false;
    }
    const char *p = after;
    int field = 0;
    bool found = false;
    while (*p) {
        while (*p && isspace((unsigned char)*p)) p++;
        if (!*p) break;
        const char *tok = p;
        while (*p && !isspace((unsigned char)*p)) p++;
        size_t tlen = (size_t)(p - tok);
        if (field == 0) {
            if (tlen != 1 || tok[0] == 'Z' || tok[0] == 'X') {
                free(data);
                return false;
            }
        } else if (field == 19) {
            if (tlen == 0 || tlen >= out_cap) {
                free(data);
                return false;
            }
            memcpy(out, tok, tlen);
            out[tlen] = '\0';
            found = true;
            break;
        }
        field++;
    }
    free(data);
    return found;
}

static bool is_all_digits(const char *s) {
    if (!s || !s[0]) return false;
    for (const char *p = s; *p; p++) {
        if (*p < '0' || *p > '9') return false;
    }
    return true;
}

static int parse_loopback_http_port(const char *url) {
    if (!url) return 0;
    static const char prefix[] = "http://127.0.0.1:";
    size_t plen = sizeof(prefix) - 1;
    if (strncmp(url, prefix, plen) != 0) return 0;
    const char *p = url + plen;
    if (*p < '0' || *p > '9') return 0;
    long port = 0;
    int digits = 0;
    while (*p >= '0' && *p <= '9') {
        port = port * 10 + (*p - '0');
        p++;
        digits++;
        if (digits > 5 || port > 65535) return 0;
    }
    if (*p != '\0' && *p != '/' && *p != '?' && *p != '#') return 0;
    if (port < 1 || port > 65535) return 0;
    return (int)port;
}

static bool probed(int port, const char *probe, const char *name, int timeout_ms) {
    if (port < 1 || port > 65535) return false;
    int64_t deadline = monotonic_ms() + timeout_ms;
    int fd = socket(AF_INET, SOCK_STREAM | SOCK_NONBLOCK | SOCK_CLOEXEC, 0);
    if (fd < 0) return false;
    struct sockaddr_in addr;
    memset(&addr, 0, sizeof(addr));
    addr.sin_family = AF_INET;
    addr.sin_port = htons((uint16_t)port);
    addr.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
    int rc = connect(fd, (struct sockaddr *)&addr, sizeof(addr));
    if (rc < 0) {
        if (errno != EINPROGRESS) {
            close(fd);
            return false;
        }
        while (true) {
            int64_t rem = deadline - monotonic_ms();
            if (rem <= 0) {
                close(fd);
                return false;
            }
            struct pollfd pfd = { .fd = fd, .events = POLLOUT, .revents = 0 };
            int pr = poll(&pfd, 1, (int)rem);
            if (pr < 0) {
                if (errno == EINTR) continue;
                close(fd);
                return false;
            }
            if (pr == 0) {
                close(fd);
                return false;
            }
            int so_err = 0;
            socklen_t so_len = sizeof(so_err);
            if (getsockopt(fd, SOL_SOCKET, SO_ERROR, &so_err, &so_len) != 0 || so_err != 0) {
                close(fd);
                return false;
            }
            break;
        }
    }
    buf_t req = {0};
    if (!buf_append_str(&req, "GET ") ||
        !buf_append_str(&req, probe) ||
        !buf_append_str(&req, " HTTP/1.1\r\nHost: 127.0.0.1\r\nConnection: close\r\n\r\n")) {
        buf_free(&req);
        close(fd);
        return false;
    }
    size_t sent = 0;
    while (sent < req.len) {
        int64_t rem = deadline - monotonic_ms();
        if (rem <= 0) {
            buf_free(&req);
            close(fd);
            return false;
        }
        struct pollfd pfd = { .fd = fd, .events = POLLOUT, .revents = 0 };
        int pr = poll(&pfd, 1, (int)rem);
        if (pr < 0) {
            if (errno == EINTR) continue;
            buf_free(&req);
            close(fd);
            return false;
        }
        if (pr == 0) {
            buf_free(&req);
            close(fd);
            return false;
        }
        ssize_t n = send(fd, req.data + sent, req.len - sent, MSG_NOSIGNAL);
        if (n < 0) {
            if (errno == EINTR || errno == EAGAIN || errno == EWOULDBLOCK) continue;
            buf_free(&req);
            close(fd);
            return false;
        }
        sent += (size_t)n;
    }
    buf_free(&req);
    char resp[256];
    size_t rlen = 0;
    while (rlen < sizeof(resp) - 1) {
        int64_t rem = deadline - monotonic_ms();
        if (rem <= 0) break;
        struct pollfd pfd = { .fd = fd, .events = POLLIN, .revents = 0 };
        int pr = poll(&pfd, 1, (int)rem);
        if (pr < 0) {
            if (errno == EINTR) continue;
            break;
        }
        if (pr == 0) break;
        ssize_t n = recv(fd, resp + rlen, sizeof(resp) - 1 - rlen, 0);
        if (n < 0) {
            if (errno == EINTR || errno == EAGAIN || errno == EWOULDBLOCK) continue;
            break;
        }
        if (n == 0) break;
        rlen += (size_t)n;
        resp[rlen] = '\0';
        if (memchr(resp, '\n', rlen) != NULL) break;
    }
    close(fd);
    if (rlen < 10 || strncmp(resp, "HTTP/", 5) != 0) return false;
    resp[rlen] = '\0';
    const char *sp = strchr(resp, ' ');
    if (!sp) return false;
    while (*sp == ' ') sp++;
    if (sp[0] < '0' || sp[0] > '9' || sp[1] < '0' || sp[1] > '9' || sp[2] < '0' || sp[2] > '9') return false;
    if (sp[3] != ' ' && sp[3] != '\r' && sp[3] != '\n' && sp[3] != '\0') return false;
    int code = (sp[0] - '0') * 100 + (sp[1] - '0') * 10 + (sp[2] - '0');
    return code == 200 || (code == 401 && strcmp(name, "codex") != 0);
}

static bool healthy(int port, const char *probe, const char *name) {
    int64_t deadline = monotonic_ms() + 3000;
    while (true) {
        int64_t rem = deadline - monotonic_ms();
        int64_t budget = rem > 200 ? rem : 200;
        int timeout = (int)(budget < 1500 ? budget : 1500);
        if (probed(port, probe, name, timeout)) return true;
        if (monotonic_ms() >= deadline) return false;
        sleep_ms(50);
    }
}

static bool owned_opencode(const char *base_norm, pid_t pid, int port) {
    char path[64];
    snprintf(path, sizeof(path), "/proc/%ld/cmdline", (long)pid);
    int fd = open(path, O_RDONLY | O_CLOEXEC);
    if (fd < 0) return false;
    char *data = NULL;
    size_t len = 0;
    bool ok = read_fd_all(fd, MAX_CMDLINE_BYTES, &data, &len);
    close(fd);
    if (!ok || !data || len == 0) {
        free(data);
        return false;
    }
    while (len > 0 && data[len - 1] == '\0') len--;
    if (len == 0) {
        free(data);
        return false;
    }
    size_t cap = 16;
    size_t nargs = 0;
    const char **args = malloc(cap * sizeof(const char *));
    if (!args) {
        free(data);
        return false;
    }
    size_t pos = 0;
    while (pos <= len) {
        if (nargs == cap) {
            cap *= 2;
            const char **next = realloc(args, cap * sizeof(const char *));
            if (!next) {
                free(args);
                free(data);
                return false;
            }
            args = next;
        }
        args[nargs++] = data + pos;
        const char *nul = memchr(data + pos, '\0', len - pos);
        if (!nul) break;
        pos = (size_t)(nul - data) + 1;
    }
    char port_str[16];
    snprintf(port_str, sizeof(port_str), "%d", port);
    buf_t launcher = {0};
    if (!buf_append_str(&launcher, base_norm) ||
        !(strcmp(base_norm, "/") == 0 ? buf_append_str(&launcher, "opencode-launch.py") : buf_append_str(&launcher, "/opencode-launch.py"))) {
        buf_free(&launcher);
        free(args);
        free(data);
        return false;
    }
    bool match = false;
    if (nargs >= 6 &&
        strcmp(args[nargs - 5], "serve") == 0 &&
        strcmp(args[nargs - 4], "--hostname") == 0 &&
        strcmp(args[nargs - 3], "127.0.0.1") == 0 &&
        strcmp(args[nargs - 2], "--port") == 0 &&
        strcmp(args[nargs - 1], port_str) == 0) {
        for (size_t i = 0; i < nargs - 5; i++) {
            if (strcasestr(args[i], "opencode") != NULL) {
                match = true;
                break;
            }
        }
    }
    if (!match) {
        bool has_launcher = false;
        bool has_port = false;
        for (size_t i = 0; i < nargs; i++) {
            if (!has_launcher && strstr(args[i], launcher.data) != NULL) has_launcher = true;
            if (!has_port && strstr(args[i], port_str) != NULL) has_port = true;
        }
        match = has_launcher && has_port;
    }
    buf_free(&launcher);
    free(args);
    free(data);
    return match;
}

static bool poll_pidfd(int pidfd, int timeout_ms) {
    int64_t deadline = monotonic_ms() + timeout_ms;
    while (true) {
        int64_t rem = timeout_ms == 0 ? 0 : (deadline - monotonic_ms());
        if (rem < 0) rem = 0;
        struct pollfd pfd = { .fd = pidfd, .events = POLLIN, .revents = 0 };
        int pr = poll(&pfd, 1, (int)rem);
        if (pr < 0) {
            if (errno == EINTR) continue;
            return false;
        }
        if (pr > 0) return true;
        if (timeout_ms == 0 || monotonic_ms() >= deadline) return false;
    }
}

static void signal_owned(int pidfd, pid_t pid, int sig) {
    pid_t pgid = getpgid(pid);
    if (pgid == pid) {
        (void)killpg(pid, sig);
    }
    (void)syscall(SYS_pidfd_send_signal, pidfd, sig, NULL, 0U);
}

static void retire_opencode(const char *base_norm, const saved_state_t *prev, int prev_port) {
    if (!prev->has_pid || prev->pid < 2 || prev->pid > INT_MAX ||
        (pid_t)prev->pid == getpid() || !prev->stamp || !is_all_digits(prev->stamp) || prev_port <= 0) {
        die_bilingual(
            "Could not verify old OpenCode service process identity; not stopped automatically",
            "无法确认旧 OpenCode 服务进程身份；未自动停止"
        );
    }
    pid_t pid = (pid_t)prev->pid;
    int pidfd = (int)syscall(SYS_pidfd_open, pid, 0U);
    if (pidfd < 0) {
        if (errno == ESRCH) return;
        if (errno == ENOSYS) {
            die_bilingual(
                "System does not support pidfd to safely stop stalled OpenCode service",
                "系统不支持 pidfd 安全停止卡死的 OpenCode 服务"
            );
        }
        die_msg(strerror(errno));
    }
    if (poll_pidfd(pidfd, 0)) {
        close(pidfd);
        return;
    }
    char cur_stamp[64];
    if (!read_stamp(pid, cur_stamp, sizeof(cur_stamp)) ||
        strcmp(cur_stamp, prev->stamp) != 0 ||
        !owned_opencode(base_norm, pid, prev_port)) {
        close(pidfd);
        die_bilingual(
            "OpenCode service process identity changed; not stopped automatically",
            "OpenCode 服务进程身份已变化；未自动停止"
        );
    }
    signal_owned(pidfd, pid, SIGTERM);
    if (poll_pidfd(pidfd, 1500)) {
        close(pidfd);
        return;
    }
    signal_owned(pidfd, pid, SIGKILL);
    if (!poll_pidfd(pidfd, 1500)) {
        close(pidfd);
        die_bilingual(
            "Stalled OpenCode service has not exited yet; try again shortly",
            "卡死的 OpenCode 服务未能退出，请稍后重试"
        );
    }
    close(pidfd);
}

static bool random_hex6(char out[13]) {
    unsigned char raw[6];
    size_t got = 0;
    bool use_urandom = false;
    while (got < sizeof(raw)) {
        ssize_t n = getrandom(raw + got, sizeof(raw) - got, 0);
        if (n < 0) {
            if (errno == EINTR) continue;
            if (errno == ENOSYS) {
                use_urandom = true;
                break;
            }
            return false;
        }
        got += (size_t)n;
    }
    if (use_urandom) {
        int fd = open("/dev/urandom", O_RDONLY | O_CLOEXEC);
        if (fd < 0) return false;
        got = 0;
        while (got < sizeof(raw)) {
            ssize_t n = read(fd, raw + got, sizeof(raw) - got);
            if (n < 0) {
                if (errno == EINTR) continue;
                close(fd);
                return false;
            }
            if (n == 0) {
                close(fd);
                return false;
            }
            got += (size_t)n;
        }
        close(fd);
    }
    static const char digits[] = "0123456789abcdef";
    for (size_t i = 0; i < sizeof(raw); i++) {
        out[i * 2] = digits[raw[i] >> 4];
        out[i * 2 + 1] = digits[raw[i] & 0x0F];
    }
    out[12] = '\0';
    return true;
}

static bool save_state(const char *state_path, const struct stat *owner, const char *json_payload, size_t payload_len) {
    char hex[13];
    if (!random_hex6(hex)) return false;
    buf_t temp = {0};
    char suffix[64];
    snprintf(suffix, sizeof(suffix), ".%ld.%s.tmp", (long)getpid(), hex);
    if (!buf_append_str(&temp, state_path) || !buf_append_str(&temp, suffix)) {
        buf_free(&temp);
        return false;
    }
    int fd = open(temp.data, O_WRONLY | O_CREAT | O_EXCL | O_NOFOLLOW | O_CLOEXEC, 0600);
    if (fd < 0) {
        buf_free(&temp);
        return false;
    }
    bool ok = false;
    if (fchmod(fd, 0600) != 0) goto cleanup;
    if (fchown(fd, owner->st_uid, owner->st_gid) != 0) goto cleanup;
    ssize_t xlen = lgetxattr(state_path, "security.selinux", NULL, 0);
    if (xlen < 0) {
        if (errno != ENODATA && errno != ENOTSUP && errno != EOPNOTSUPP) goto cleanup;
    } else if (xlen > 0 && xlen <= 65536) {
        char *xbuf = malloc((size_t)xlen);
        if (!xbuf) goto cleanup;
        ssize_t got = lgetxattr(state_path, "security.selinux", xbuf, (size_t)xlen);
        if (got < 0) {
            int e = errno;
            free(xbuf);
            if (e != ENODATA && e != ENOTSUP && e != EOPNOTSUPP) goto cleanup;
        } else {
            int sret = fsetxattr(fd, "security.selinux", xbuf, (size_t)got, 0);
            free(xbuf);
            if (sret != 0) goto cleanup;
        }
    }
    if (!write_all(fd, json_payload, payload_len)) goto cleanup;
    if (close(fd) != 0) {
        fd = -1;
        goto cleanup;
    }
    fd = -1;
    if (rename(temp.data, state_path) != 0) goto cleanup;
    ok = true;
cleanup:
    if (fd >= 0) close(fd);
    if (!ok) unlink(temp.data);
    buf_free(&temp);
    return ok;
}

static bool buf_append_sh_quote(buf_t *b, const char *s) {
    if (!buf_push(b, '\'')) return false;
    for (const char *p = s; *p; p++) {
        if (*p == '\'') {
            if (!buf_append(b, "'\"'\"'", 5)) return false;
        } else {
            if (!buf_push(b, *p)) return false;
        }
    }
    return buf_push(b, '\'');
}

static char *normalize_path_trim(const char *raw) {
    size_t n = strlen(raw);
    while (n > 1 && raw[n - 1] == '/') n--;
    char *out = malloc(n + 1);
    if (!out) return NULL;
    memcpy(out, raw, n);
    out[n] = '\0';
    return out;
}

static char *parent_dir(const char *path) {
    size_t n = strlen(path);
    while (n > 1 && path[n - 1] == '/') n--;
    if (n == 1 && path[0] == '/') return strdup("/");
    size_t i = n;
    while (i > 0 && path[i - 1] != '/') i--;
    if (i == 0) return strdup(".");
    while (i > 1 && path[i - 1] == '/') i--;
    char *out = malloc(i + 1);
    if (!out) return NULL;
    memcpy(out, path, i);
    out[i] = '\0';
    return out;
}

static char *join_path(const char *dir, const char *leaf) {
    buf_t b = {0};
    if (!buf_append_str(&b, dir)) return NULL;
    if (strcmp(dir, "/") != 0) {
        if (!buf_push(&b, '/')) {
            buf_free(&b);
            return NULL;
        }
    }
    if (!buf_append_str(&b, leaf)) {
        buf_free(&b);
        return NULL;
    }
    return b.data;
}

static char *replace_all(const char *src, const char *needle, const char *repl) {
    size_t nlen = strlen(needle);
    size_t rlen = strlen(repl);
    buf_t b = {0};
    if (!buf_reserve(&b, strlen(src) + 16)) return NULL;
    b.data[0] = '\0';
    const char *p = src;
    while (*p) {
        const char *hit = strstr(p, needle);
        if (!hit) {
            if (!buf_append_str(&b, p)) {
                buf_free(&b);
                return NULL;
            }
            break;
        }
        if (!buf_append(&b, p, (size_t)(hit - p)) || !buf_append(&b, repl, rlen)) {
            buf_free(&b);
            return NULL;
        }
        p = hit + nlen;
    }
    return b.data;
}

static int allocate_loopback_port(void) {
    int fd = socket(AF_INET, SOCK_STREAM | SOCK_CLOEXEC, 0);
    if (fd < 0) return -1;
    struct sockaddr_in addr;
    memset(&addr, 0, sizeof(addr));
    addr.sin_family = AF_INET;
    addr.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
    addr.sin_port = 0;
    if (bind(fd, (struct sockaddr *)&addr, sizeof(addr)) != 0) {
        close(fd);
        return -1;
    }
    socklen_t len = sizeof(addr);
    if (getsockname(fd, (struct sockaddr *)&addr, &len) != 0) {
        close(fd);
        return -1;
    }
    int port = ntohs(addr.sin_port);
    close(fd);
    return port;
}

static void close_fds_above_stderr(void) {
    if (syscall(SYS_close_range, 3U, ~0U, 0U) == 0) return;
    long maxfd = sysconf(_SC_OPEN_MAX);
    if (maxfd < 0 || maxfd > 4096) maxfd = 4096;
    for (int fd = 3; fd < (int)maxfd; fd++) {
        close(fd);
    }
}

static void print_url_json_and_exit(const char *url) {
    buf_t out = {0};
    if (!buf_append_str(&out, "{\"url\": ") || !buf_append_json_str(&out, url) || !buf_append_str(&out, "}\n")) {
        buf_free(&out);
        die_msg("out of memory");
    }
    fwrite(out.data, 1, out.len, stdout);
    fflush(stdout);
    buf_free(&out);
    exit(0);
}

int main(int argc, char **argv) {
    signal(SIGPIPE, SIG_IGN);
    if (argc != 5) die_msg("usage: service-launch <base> <name> <probe> <template_json>");
    const char *raw_base = argv[1];
    const char *name = argv[2];
    const char *probe = argv[3];
    const char *template_json = argv[4];
    if (!raw_base[0] || !name[0] || strchr(name, '/') != NULL ||
        strcmp(name, ".") == 0 || strcmp(name, "..") == 0) {
        die_msg("invalid service arguments");
    }
    if (probe[0] != '/') die_msg("invalid probe path");
    for (const char *p = probe; *p; p++) {
        if ((unsigned char)*p <= 0x20 || *p == '\r' || *p == '\n') die_msg("invalid probe path");
    }
    str_list_t tmpl = {0};
    if (!json_parse_str_array(template_json, &tmpl)) {
        die_msg("invalid template json");
    }
    char *base_norm = normalize_path_trim(raw_base);
    if (!base_norm) die_msg("out of memory");

    buf_t leaf = {0};
    if (!buf_append_str(&leaf, name) || !buf_append_str(&leaf, ".json")) die_msg("out of memory");
    char *state_path = join_path(base_norm, leaf.data);
    leaf.len = 0;
    if (!buf_append_str(&leaf, name) || !buf_append_str(&leaf, ".lock")) die_msg("out of memory");
    char *lock_path = join_path(base_norm, leaf.data);
    leaf.len = 0;
    if (!buf_append_str(&leaf, name) || !buf_append_str(&leaf, ".log")) die_msg("out of memory");
    char *log_path = join_path(base_norm, leaf.data);
    buf_free(&leaf);
    if (!state_path || !lock_path || !log_path) die_msg("out of memory");

    struct stat owner;
    if (lstat(state_path, &owner) != 0) die_msg(strerror(errno));
    if (!S_ISREG(owner.st_mode)) die_msg("non-regular state");

    int lock_fd = open_reg(lock_path, O_RDWR | O_CREAT, 0600);
    if (lock_fd < 0) die_msg(strerror(errno));
    while (flock(lock_fd, LOCK_EX) != 0) {
        if (errno != EINTR) die_msg(strerror(errno));
    }

    if (lstat(state_path, &owner) != 0) die_msg(strerror(errno));
    if (!S_ISREG(owner.st_mode)) die_msg("non-regular state");

    saved_state_t prev = {0};
    int sf = open_reg(state_path, O_RDONLY, 0600);
    if (sf < 0) {
        if (errno == ELOOP || errno == EINVAL) die_msg("non-regular state");
    } else {
        char *raw_state = NULL;
        size_t raw_len = 0;
        if (read_fd_all(sf, MAX_STATE_BYTES, &raw_state, &raw_len) && raw_state) {
            json_parse_state(raw_state, &prev);
            free(raw_state);
        }
        close(sf);
    }

    if (prev.stamp && prev.stamp[0] && prev.has_pid && prev.pid > 0 && prev.pid <= INT_MAX) {
        char cur_stamp[64];
        if (read_stamp((pid_t)prev.pid, cur_stamp, sizeof(cur_stamp)) &&
            strcmp(cur_stamp, prev.stamp) == 0) {
            if (strcmp(name, "opencode") != 0) {
                if (prev.url && prev.url[0]) {
                    print_url_json_and_exit(prev.url);
                }
            } else {
                int prev_port = parse_loopback_http_port(prev.url);
                if (prev_port > 0 && healthy(prev_port, probe, name)) {
                    print_url_json_and_exit(prev.url);
                }
                retire_opencode(base_norm, &prev, prev_port);
            }
        }
    }
    saved_state_free(&prev);

    int port = allocate_loopback_port();
    if (port <= 0) die_msg("failed to allocate loopback port");
    char port_str[16];
    snprintf(port_str, sizeof(port_str), "%d", port);
    char url[64];
    snprintf(url, sizeof(url), "%s://127.0.0.1:%d", strcmp(name, "codex") == 0 ? "ws" : "http", port);

    char *p1 = parent_dir(base_norm);
    char *runtime = p1 ? parent_dir(p1) : NULL;
    free(p1);
    char *runtime_bin = runtime ? join_path(runtime, "bin") : NULL;
    char *browser_root = join_path(base_norm, "browser");
    char *browser_skill = join_path(base_norm, "skills/luma-browser/SKILL.md");
    free(runtime);
    if (!runtime_bin || !browser_root || !browser_skill) die_msg("out of memory");

    buf_t shell = {0};
    bool ok = buf_append_str(&shell, "export PATH=") &&
              buf_append_sh_quote(&shell, runtime_bin) &&
              buf_append_str(&shell, ":\"$PATH\":\"$HOME/.local/bin\":\"$HOME/.kimi-code/bin\":\"$HOME/.opencode/bin\":\"$HOME/.grok/bin\":\"$HOME/.qoder/bin\":\"$HOME/.codebuddy/bin\":\"$HOME/.cargo/bin\":\"$HOME/.bun/bin\"; export LUMA_BROWSER_ROOT=") &&
              buf_append_sh_quote(&shell, browser_root) &&
              buf_append_str(&shell, "; export LUMA_BROWSER_SKILL=") &&
              buf_append_sh_quote(&shell, browser_skill) &&
              buf_append_str(&shell, "; exec");
    free(runtime_bin);
    free(browser_root);
    free(browser_skill);
    if (!ok) die_msg("out of memory");

    for (size_t i = 0; i < tmpl.count; i++) {
        char *step1 = replace_all(tmpl.items[i], "{port}", port_str);
        char *step2 = step1 ? replace_all(step1, "{url}", url) : NULL;
        free(step1);
        if (!step2 || !buf_push(&shell, ' ') || !buf_append_sh_quote(&shell, step2)) {
            free(step2);
            die_msg("out of memory");
        }
        free(step2);
    }

    int log_fd = open_reg(log_path, O_WRONLY | O_APPEND | O_CREAT, 0600);
    if (log_fd < 0) die_msg(strerror(errno));

    pid_t child = fork();
    if (child < 0) {
        close(log_fd);
        die_msg(strerror(errno));
    }
    if (child == 0) {
        signal(SIGPIPE, SIG_DFL);
        (void)setsid();
        if (chdir("/workspace") != 0 && errno != ENOENT) _exit(126);
        int devnull = open("/dev/null", O_RDONLY);
        if (devnull < 0) _exit(126);
        if (dup2(devnull, STDIN_FILENO) < 0) _exit(126);
        if (dup2(log_fd, STDOUT_FILENO) < 0) _exit(126);
        if (dup2(log_fd, STDERR_FILENO) < 0) _exit(126);
        close_fds_above_stderr();
        char *bash_argv[] = { "/bin/bash", "--login", "-c", shell.data, NULL };
        execv("/bin/bash", bash_argv);
        _exit(127);
    }
    close(log_fd);
    buf_free(&shell);

    char child_stamp[64];
    bool has_child_stamp = read_stamp(child, child_stamp, sizeof(child_stamp));
    buf_t state_json = {0};
    char pid_part[64];
    snprintf(pid_part, sizeof(pid_part), "{\"pid\": %ld, \"stamp\": ", (long)child);
    ok = buf_append_str(&state_json, pid_part);
    if (ok) {
        ok = has_child_stamp ? buf_append_json_str(&state_json, child_stamp) : buf_append_str(&state_json, "null");
    }
    if (ok) ok = buf_append_str(&state_json, ", \"url\": ") && buf_append_json_str(&state_json, url) && buf_append_str(&state_json, ", \"template\": [");
    for (size_t i = 0; ok && i < tmpl.count; i++) {
        if (i > 0) ok = buf_append_str(&state_json, ", ");
        if (ok) ok = buf_append_json_str(&state_json, tmpl.items[i]);
    }
    if (ok) ok = buf_append_str(&state_json, "]}");
    if (!ok || !save_state(state_path, &owner, state_json.data, state_json.len)) {
        int saved_err = errno;
        (void)kill(child, SIGTERM);
        int64_t kill_deadline = monotonic_ms() + 5000;
        int wst = 0;
        while (monotonic_ms() < kill_deadline) {
            pid_t w = waitpid(child, &wst, WNOHANG);
            if (w == child || (w < 0 && errno == ECHILD)) break;
            sleep_ms(25);
        }
        if (waitpid(child, &wst, WNOHANG) == 0) {
            (void)kill(child, SIGKILL);
            (void)waitpid(child, &wst, 0);
        }
        buf_free(&state_json);
        die_msg(saved_err ? strerror(saved_err) : "failed to save service state");
    }
    buf_free(&state_json);
    str_list_free(&tmpl);

    static const int64_t ramp_ms[] = { 15, 25, 50, 100 };
    size_t step = 0;
    int64_t deadline = monotonic_ms() + 24000;
    while (monotonic_ms() < deadline) {
        int wst = 0;
        pid_t w = waitpid(child, &wst, WNOHANG);
        if (w == child) {
            die_name_bilingual(
                name,
                " failed to start; verify in Root terminal that the CLI is installed, compatible, and signed in",
                " 启动失败；请在 Root 普通终端确认该 CLI 已安装、版本兼容且已登录"
            );
        }
        if (probed(port, probe, name, 400)) {
            print_url_json_and_exit(url);
        }
        int64_t rem = deadline - monotonic_ms();
        if (rem <= 0) break;
        int64_t wait_for = ramp_ms[step];
        if (step + 1 < sizeof(ramp_ms) / sizeof(ramp_ms[0])) step++;
        if (wait_for > rem) wait_for = rem;
        sleep_ms(wait_for);
    }

    die_name_bilingual(
        name,
        " service is still starting; reconnect shortly (input will not be resent)",
        " 服务仍在启动，请稍后重连；不会重发会话输入"
    );
    return 1;
}
