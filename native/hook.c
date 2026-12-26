#define _GNU_SOURCE
#include <dlfcn.h>
#include <errno.h>
#include <fcntl.h>
#include <netinet/in.h>
#include <pthread.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <sys/socket.h>
#include <sys/time.h>
#include <sys/uio.h>
#include <sys/un.h>
#include <unistd.h>

static int (*real_accept)(int, struct sockaddr *, socklen_t *) = NULL;
static ssize_t (*real_recv)(int, void *, size_t, int) = NULL;
static ssize_t (*real_send)(int, const void *, size_t, int) = NULL;
static ssize_t (*real_read)(int, void *, size_t) = NULL;
static ssize_t (*real_write)(int, const void *, size_t) = NULL;
static ssize_t (*real_writev)(int, const struct iovec *, int) = NULL;
static int (*real_close)(int) = NULL;

static pthread_mutex_t g_lock = PTHREAD_MUTEX_INITIALIZER;
static uint8_t g_tracked_fd[1024];
static uint8_t g_expect_info_resp[1024];
static uint8_t g_expect_setup1_resp[1024];
static uint8_t g_expect_setup111_resp[1024];
static uint8_t g_expect_suggestui_resp[1024];
static int g_suggestui_cseq[1024];
static uint8_t g_allow_dual[1024];
static int g_stream111_started = 0;

/* Key derivation & AES-CTR state for stream 111 using jmcs internal functions */
#define OFF_DERIVE_SCREEN 0x002822a0u
#define OFF_AES_CTR_INIT  0x00286f3du
#define OFF_AES_CTR_UPD   0x00286f65u

typedef int (*fn_derive_screen_t)(const void *master, size_t master_len,
                                  uint64_t stream_id, uint8_t *out_key, uint8_t *out_iv);
typedef int (*fn_aes_init_t)(void *ctx, const uint8_t *key, const uint8_t *iv);
typedef int (*fn_aes_upd_t)(void *ctx, const uint8_t *in, size_t len, uint8_t *out);

static uintptr_t g_jmcs_base = 0;
static uint8_t g_orig_derive_bytes[8];
static int g_orig_saved = 0;
static int g_derive_hooked = 0;
static volatile uint64_t g_s111_stream_id = 0;
static volatile int g_s111_id_ready = 0;
static uint8_t g_master_key[32];
static size_t g_master_len = 0;
static volatile int g_master_ready = 0;

static pthread_mutex_t g_viewer_lock = PTHREAD_MUTEX_INITIALIZER;
static int g_viewer_fd = -1;
static int g_mc_fd = -1;
static int g_viewer_started = 0;
static int g_is_jmcs = 0;
static uint8_t g_sps_pps[512];
static size_t g_sps_pps_len = 0;
#define GOP_BUF_SIZE (512 * 1024)
static uint8_t g_gop_buf[GOP_BUF_SIZE];
static size_t g_gop_len = 0;
static uint32_t g_gop_offsets[512];
static uint32_t g_gop_sizes[512];
static int g_gop_count = 0;

static const uint8_t kEmptyDictBplist[42] = {
    0x62,0x70,0x6c,0x69,0x73,0x74,0x30,0x30,0xd0,0x08,0x00,0x00,0x00,0x00,0x00,0x00,
    0x01,0x01,0x00,0x00,0x00,0x00,0x00,0x00,0x00,0x01,0x00,0x00,0x00,0x00,0x00,0x00,
    0x00,0x00,0x00,0x00,0x00,0x00,0x00,0x00,0x00,0x09
};

static uintptr_t find_jmcs_base(void) {
    if (g_jmcs_base) return g_jmcs_base;
    int fd = open("/proc/self/maps", O_RDONLY);
    if (fd < 0) return 0;
    char buf[4096];
    ssize_t n = real_read(fd, buf, sizeof(buf) - 1);
    real_close(fd);
    if (n <= 0) return 0;
    buf[n] = '\0';
    char *line = buf;
    while (line && *line) {
        char *eol = strchr(line, '\n');
        if (eol) *eol = '\0';
        if (strstr(line, "r-xp") && strstr(line, "jmcs")) {
            g_jmcs_base = (uintptr_t)strtoul(line, NULL, 16);
            break;
        }
        line = eol ? (eol + 1) : NULL;
    }
    return g_jmcs_base;
}

static const uint8_t kSetup1Template[124] = {
    0x62,0x70,0x6c,0x69,0x73,0x74,0x30,0x30,0xd3,0x01,0x02,0x03,0x04,0x07,0x08,0x5f,
    0x10,0x0f,0x65,0x6e,0x61,0x62,0x6c,0x65,0x64,0x46,0x65,0x61,0x74,0x75,0x72,0x65,
    0x73,0x59,0x65,0x76,0x65,0x6e,0x74,0x50,0x6f,0x72,0x74,0x5a,0x74,0x69,0x6d,0x69,
    0x6e,0x67,0x50,0x6f,0x72,0x74,0xa2,0x05,0x06,0x59,0x61,0x6c,0x74,0x53,0x63,0x72,
    0x65,0x65,0x6e,0x59,0x76,0x69,0x65,0x77,0x41,0x72,0x65,0x61,0x73,0x11,0xc3,0x51,
    0x11,0xc3,0x52,0x08,0x0f,0x21,0x2b,0x36,0x39,0x43,0x4d,0x50,0x00,0x00,0x00,0x00,
    0x00,0x00,0x01,0x01,0x00,0x00,0x00,0x00,0x00,0x00,0x00,0x09,0x00,0x00,0x00,0x00,
    0x00,0x00,0x00,0x00,0x00,0x00,0x00,0x00,0x00,0x00,0x00,0x53
};

static const uint8_t kSetup111Template[85] = {
    0x62,0x70,0x6c,0x69,0x73,0x74,0x30,0x30,0xd1,0x01,0x02,0x57,0x73,0x74,0x72,0x65,
    0x61,0x6d,0x73,0xa1,0x03,0xd2,0x04,0x05,0x06,0x07,0x58,0x64,0x61,0x74,0x61,0x50,
    0x6f,0x72,0x74,0x54,0x74,0x79,0x70,0x65,0x11,0xc3,0xbf,0x10,0x6f,0x08,0x0b,0x13,
    0x15,0x1a,0x23,0x28,0x2b,0x00,0x00,0x00,0x00,0x00,0x00,0x01,0x01,0x00,0x00,0x00,
    0x00,0x00,0x00,0x00,0x08,0x00,0x00,0x00,0x00,0x00,0x00,0x00,0x00,0x00,0x00,0x00,
    0x00,0x00,0x00,0x00,0x2d
};

static void resolve_syms(void) {
    if (!real_accept) real_accept = dlsym(RTLD_NEXT, "accept");
    if (!real_recv) real_recv = dlsym(RTLD_NEXT, "recv");
    if (!real_send) real_send = dlsym(RTLD_NEXT, "send");
    if (!real_read) real_read = dlsym(RTLD_NEXT, "read");
    if (!real_write) real_write = dlsym(RTLD_NEXT, "write");
    if (!real_writev) real_writev = dlsym(RTLD_NEXT, "writev");
    if (!real_close) real_close = dlsym(RTLD_NEXT, "close");
}

static void log_raw(const char *buf, size_t len) {
    int fd = open("/data/local/tmp/cp_p2.log", O_WRONLY | O_CREAT | O_APPEND, 0666);
    if (fd >= 0) {
        real_write(fd, buf, len);
        real_close(fd);
    }
}

static void log_str(const char *s) {
    log_raw(s, strlen(s));
}

static void log_packet(const char *dir, int sfd, const uint8_t *data, size_t len) {
    (void)dir;
    (void)sfd;
    (void)data;
    (void)len;
}

static void dump_file(const char *path, const uint8_t *data, size_t len) {
    int fd = open(path, O_WRONLY | O_CREAT | O_TRUNC, 0666);
    if (fd >= 0) {
        real_write(fd, data, len);
        real_close(fd);
    }
}

static int read_override_file(const char *path, uint8_t *dst, size_t max_len) {
    int fd = open(path, O_RDONLY);
    if (fd < 0) return -1;
    ssize_t r = real_read(fd, dst, max_len);
    real_close(fd);
    return (r > 0) ? (int)r : -1;
}

static int mem_find(const uint8_t *hay, size_t hlen, const char *needle) {
    size_t nlen = strlen(needle);
    if (hlen < nlen) return 0;
    for (size_t i = 0; i + nlen <= hlen; i++) {
        if (memcmp(hay + i, needle, nlen) == 0) return 1;
    }
    return 0;
}

static int my_derive_hook(const void *master, size_t master_len,
                          uint64_t stream_id, uint8_t *out_key, uint8_t *out_iv) {
    /* Restore original 8 bytes so we can call original directly */
    uintptr_t addr = g_jmcs_base + OFF_DERIVE_SCREEN;
    uint8_t *target = (uint8_t *)addr;
    memcpy(target, g_orig_derive_bytes, 8);
    __builtin___clear_cache((char *)target, (char *)(target + 8));

    if (master && master_len > 0 && master_len <= sizeof(g_master_key)) {
        memcpy(g_master_key, master, master_len);
        g_master_len = master_len;
        g_master_ready = 1;
        log_str("[cp_p2] captured AirPlay master key!\n");
    }

    fn_derive_screen_t orig = (fn_derive_screen_t)(uintptr_t)(addr | 1u);
    return orig(master, master_len, stream_id, out_key, out_iv);
}

static void install_derive_hook(void) {
    if (g_derive_hooked) return;
    g_derive_hooked = 1;
    uintptr_t base = find_jmcs_base();
    if (!base) {
        log_str("[cp_p2] find_jmcs_base failed\n");
        return;
    }
    uintptr_t addr = base + OFF_DERIVE_SCREEN;
    uintptr_t page = addr & ~0xfffu;
    if (mprotect((void *)page, 4096, PROT_READ | PROT_WRITE | PROT_EXEC) != 0) {
        log_str("[cp_p2] mprotect failed\n");
        return;
    }
    uint8_t *target = (uint8_t *)addr;
    if (!g_orig_saved) {
        memcpy(g_orig_derive_bytes, target, 8);
        g_orig_saved = 1;
    }
    /* Thumb-2: ldr.w pc, [pc, #0] -> 0xf8df 0xf000 (little-endian: df f8 00 f0) */
    target[0] = 0xdf;
    target[1] = 0xf8;
    target[2] = 0x00;
    target[3] = 0xf0;
    uint32_t fn_addr = (uint32_t)(uintptr_t)my_derive_hook;
    memcpy(target + 4, &fn_addr, 4);
    __builtin___clear_cache((char *)target, (char *)(target + 8));
    char msg[96];
    int n = snprintf(msg, sizeof(msg), "[cp_p2] hooked derive at 0x%x (base=0x%x)\n",
                     (unsigned)addr, (unsigned)base);
    if (n > 0) log_raw(msg, (size_t)n);
}

static int read_exact(int fd, uint8_t *buf, size_t n) {
    size_t got = 0;
    while (got < n) {
        ssize_t r = real_read(fd, buf + got, n - got);
        if (r <= 0) return -1;
        got += (size_t)r;
    }
    return 0;
}

static int send_all(int fd, const uint8_t *data, size_t len) {
    size_t off = 0;
    while (off < len) {
        ssize_t w = real_send(fd, data + off, len - off, MSG_NOSIGNAL);
        if (w <= 0) return -1;
        off += (size_t)w;
    }
    return 0;
}

static void viewer_send(const uint8_t *data, size_t len) {
    pthread_mutex_lock(&g_viewer_lock);
    if (g_viewer_fd >= 0 && send_all(g_viewer_fd, data, len) < 0) {
        real_close(g_viewer_fd);
        g_viewer_fd = -1;
    }
    pthread_mutex_unlock(&g_viewer_lock);
}

static void mc_send_packet(uint8_t flags, const uint8_t *data, size_t len) {
    if (len == 0) return;
    uint8_t hdr[5];
    uint32_t l = (uint32_t)len;
    hdr[0] = (uint8_t)(l >> 24);
    hdr[1] = (uint8_t)(l >> 16);
    hdr[2] = (uint8_t)(l >> 8);
    hdr[3] = (uint8_t)l;
    hdr[4] = flags;
    pthread_mutex_lock(&g_viewer_lock);
    if (g_mc_fd >= 0) {
        if (send_all(g_mc_fd, hdr, 5) < 0 || send_all(g_mc_fd, data, len) < 0) {
            real_close(g_mc_fd);
            g_mc_fd = -1;
        }
    }
    pthread_mutex_unlock(&g_viewer_lock);
}

static void gop_append_nalu(const uint8_t *nalu_with_sc, size_t len, int is_idr) {
    pthread_mutex_lock(&g_viewer_lock);
    if (is_idr) {
        g_gop_len = 0;
        g_gop_count = 0;
    } else if (g_gop_count == 0) {
        pthread_mutex_unlock(&g_viewer_lock);
        return;
    }
    if (g_gop_count < 512 && g_gop_len + len <= GOP_BUF_SIZE) {
        g_gop_offsets[g_gop_count] = (uint32_t)g_gop_len;
        g_gop_sizes[g_gop_count] = (uint32_t)len;
        memcpy(g_gop_buf + g_gop_len, nalu_with_sc, len);
        g_gop_len += len;
        g_gop_count++;
    }
    pthread_mutex_unlock(&g_viewer_lock);
}

static void mc_send_gop_locked(int fd) {
    for (int i = 0; i < g_gop_count; i++) {
        uint32_t off = g_gop_offsets[i];
        uint32_t sz = g_gop_sizes[i];
        uint8_t hdr[5] = {
            (uint8_t)(sz >> 24), (uint8_t)(sz >> 16),
            (uint8_t)(sz >> 8), (uint8_t)sz, 0
        };
        if (send_all(fd, hdr, 5) < 0 || send_all(fd, g_gop_buf + off, sz) < 0) break;
    }
}

static void set_snd_timeout(int fd, int sec) {
    struct timeval tv;
    tv.tv_sec = sec;
    tv.tv_usec = 0;
    setsockopt(fd, SOL_SOCKET, SO_SNDTIMEO, &tv, sizeof(tv));
}

static void *mc_thread(void *arg) {
    (void)arg;
    int s = socket(AF_INET6, SOCK_STREAM, 0);
    if (s < 0) return NULL;
    int opt = 1;
    setsockopt(s, SOL_SOCKET, SO_REUSEADDR, &opt, sizeof(opt));
    int v6only = 0;
    setsockopt(s, IPPROTO_IPV6, IPV6_V6ONLY, &v6only, sizeof(v6only));

    struct sockaddr_in6 addr;
    memset(&addr, 0, sizeof(addr));
    addr.sin6_family = AF_INET6;
    addr.sin6_port = htons(50113);
    addr.sin6_addr = in6addr_any;

    if (bind(s, (struct sockaddr *)&addr, sizeof(addr)) < 0 || listen(s, 2) < 0) {
        real_close(s);
        return NULL;
    }
    log_str("[cp_p2] mc_viewer listening on [::]:50113\n");

    for (;;) {
        int c = real_accept(s, NULL, NULL);
        if (c < 0) continue;
        set_snd_timeout(c, 2);
        pthread_mutex_lock(&g_viewer_lock);
        if (g_mc_fd >= 0) real_close(g_mc_fd);
        g_mc_fd = c;
        if (g_sps_pps_len > 0) {
            uint8_t hdr[5] = {
                (uint8_t)(g_sps_pps_len >> 24), (uint8_t)(g_sps_pps_len >> 16),
                (uint8_t)(g_sps_pps_len >> 8), (uint8_t)g_sps_pps_len, 1
            };
            send_all(g_mc_fd, hdr, 5);
            send_all(g_mc_fd, g_sps_pps, g_sps_pps_len);
        }
        if (g_gop_count > 0) mc_send_gop_locked(g_mc_fd);
        pthread_mutex_unlock(&g_viewer_lock);
        log_str("[cp_p2] mc_viewer connected!\n");
    }
    return NULL;
}

static void *mc_unix_thread(void *arg) {
    (void)arg;
    int s = socket(AF_UNIX, SOCK_STREAM, 0);
    if (s < 0) return NULL;
    struct sockaddr_un addr;
    memset(&addr, 0, sizeof(addr));
    addr.sun_family = AF_UNIX;
    const char *name = "cp_s111";
    size_t nlen = strlen(name);
    addr.sun_path[0] = '\0';
    memcpy(addr.sun_path + 1, name, nlen);
    socklen_t alen = (socklen_t)(offsetof(struct sockaddr_un, sun_path) + 1 + nlen);

    if (bind(s, (struct sockaddr *)&addr, alen) < 0 || listen(s, 2) < 0) {
        real_close(s);
        return NULL;
    }
    log_str("[cp_p2] mc_unix listening on @cp_s111\n");

    for (;;) {
        int c = real_accept(s, NULL, NULL);
        if (c < 0) continue;
        set_snd_timeout(c, 2);
        pthread_mutex_lock(&g_viewer_lock);
        if (g_mc_fd >= 0) real_close(g_mc_fd);
        g_mc_fd = c;
        if (g_sps_pps_len > 0) {
            uint8_t hdr[5] = {
                (uint8_t)(g_sps_pps_len >> 24), (uint8_t)(g_sps_pps_len >> 16),
                (uint8_t)(g_sps_pps_len >> 8), (uint8_t)g_sps_pps_len, 1
            };
            send_all(g_mc_fd, hdr, 5);
            send_all(g_mc_fd, g_sps_pps, g_sps_pps_len);
        }
        if (g_gop_count > 0) mc_send_gop_locked(g_mc_fd);
        pthread_mutex_unlock(&g_viewer_lock);
        log_str("[cp_p2] mc_unix connected!\n");
    }
    return NULL;
}

static void *viewer_thread(void *arg) {
    (void)arg;
    int s = socket(AF_INET6, SOCK_STREAM, 0);
    if (s < 0) return NULL;
    int opt = 1;
    setsockopt(s, SOL_SOCKET, SO_REUSEADDR, &opt, sizeof(opt));
    int v6only = 0;
    setsockopt(s, IPPROTO_IPV6, IPV6_V6ONLY, &v6only, sizeof(v6only));

    struct sockaddr_in6 addr;
    memset(&addr, 0, sizeof(addr));
    addr.sin6_family = AF_INET6;
    addr.sin6_port = htons(50112);
    addr.sin6_addr = in6addr_any;

    if (bind(s, (struct sockaddr *)&addr, sizeof(addr)) < 0 || listen(s, 2) < 0) {
        real_close(s);
        return NULL;
    }
    log_str("[cp_p2] viewer listening on [::]:50112\n");

    for (;;) {
        int c = real_accept(s, NULL, NULL);
        if (c < 0) continue;
        set_snd_timeout(c, 2);
        pthread_mutex_lock(&g_viewer_lock);
        if (g_viewer_fd >= 0) real_close(g_viewer_fd);
        g_viewer_fd = c;
        if (g_sps_pps_len > 0) {
            real_send(g_viewer_fd, g_sps_pps, g_sps_pps_len, MSG_NOSIGNAL);
        }
        if (g_gop_len > 0) {
            real_send(g_viewer_fd, g_gop_buf, g_gop_len, MSG_NOSIGNAL);
        }
        pthread_mutex_unlock(&g_viewer_lock);
        log_str("[cp_p2] viewer connected!\n");
    }
    return NULL;
}

static void write_annexb_avcc_config(int out_fd, const uint8_t *avcc, size_t len, size_t *saved) {
    /* avcC: [0]=1, [1..3]=profile/compat/level, [4]=lenMinus1, [5]=numSPS & 0x1f */
    if (len < 8) return;
    static const uint8_t sc[4] = {0, 0, 0, 1};
    size_t pos = 5;
    uint8_t num_sps = avcc[pos++] & 0x1f;
    size_t sp_off = 0;
    for (uint8_t i = 0; i < num_sps && pos + 2 <= len; i++) {
        uint16_t slen = ((uint16_t)avcc[pos] << 8) | avcc[pos + 1];
        pos += 2;
        if (pos + slen <= len) {
            if (out_fd >= 0) {
                real_write(out_fd, sc, 4);
                real_write(out_fd, avcc + pos, slen);
                *saved += 4 + slen;
            }
            if (sp_off + 4 + slen <= sizeof(g_sps_pps)) {
                memcpy(g_sps_pps + sp_off, sc, 4);
                memcpy(g_sps_pps + sp_off + 4, avcc + pos, slen);
                sp_off += 4 + slen;
            }
        }
        pos += slen;
    }
    if (pos < len) {
        uint8_t num_pps = avcc[pos++];
        for (uint8_t i = 0; i < num_pps && pos + 2 <= len; i++) {
            uint16_t plen = ((uint16_t)avcc[pos] << 8) | avcc[pos + 1];
            pos += 2;
            if (pos + plen <= len) {
                if (out_fd >= 0) {
                    real_write(out_fd, sc, 4);
                    real_write(out_fd, avcc + pos, plen);
                    *saved += 4 + plen;
                }
                if (sp_off + 4 + plen <= sizeof(g_sps_pps)) {
                    memcpy(g_sps_pps + sp_off, sc, 4);
                    memcpy(g_sps_pps + sp_off + 4, avcc + pos, plen);
                    sp_off += 4 + plen;
                }
            }
            pos += plen;
        }
    }
    pthread_mutex_lock(&g_viewer_lock);
    g_sps_pps_len = sp_off;
    if (g_viewer_fd >= 0 && g_sps_pps_len > 0) {
        real_send(g_viewer_fd, g_sps_pps, g_sps_pps_len, MSG_NOSIGNAL);
    }
    pthread_mutex_unlock(&g_viewer_lock);
    if (sp_off > 0) {
        mc_send_packet(1, g_sps_pps, sp_off);
    }
}

static void write_annexb_frame(int out_fd, const uint8_t *data, size_t len, size_t *saved) {
    static const uint8_t sc[4] = {0, 0, 0, 1};
    size_t pos = 0;
    while (pos + 4 <= len) {
        uint32_t nlen = ((uint32_t)data[pos] << 24) | ((uint32_t)data[pos + 1] << 16) |
                        ((uint32_t)data[pos + 2] << 8) | data[pos + 3];
        pos += 4;
        if (nlen == 0 || pos + nlen > len) break;
        if (out_fd >= 0 && *saved < 524288) {
            real_write(out_fd, sc, 4);
            real_write(out_fd, data + pos, nlen);
            *saved += 4 + nlen;
        }
        viewer_send(sc, 4);
        viewer_send(data + pos, nlen);
        if (4 + nlen <= 131072) {
            static uint8_t pkt[131072];
            memcpy(pkt, sc, 4);
            memcpy(pkt + 4, data + pos, nlen);
            gop_append_nalu(pkt, 4 + nlen, (data[pos] & 0x1f) == 5);
            mc_send_packet(0, pkt, 4 + nlen);
        }
        pos += nlen;
    }
}

static int g_stream111_gen = 0;
static int g_active_ctrl_fd = -1;

static void *stream111_client_thread(void *arg) {
    int c = (int)(intptr_t)arg;
    int my_gen = g_stream111_gen;
    log_str("[cp_p2] stream111 client connected!\n");
    pthread_mutex_lock(&g_viewer_lock);
    g_gop_len = 0;
    g_gop_count = 0;
    pthread_mutex_unlock(&g_viewer_lock);

    int h264_fd = open("/data/local/tmp/cp_stream111_dec.h264", O_WRONLY | O_CREAT | O_TRUNC, 0666);
    size_t saved = 0;
    uint8_t aes_ctx[512];
    int aes_ready = 0;
    uint8_t hdr[128];
    uint8_t *payload = malloc(1024 * 1024);
    int logged_dec = 0;

    struct timeval tv = {3, 0};
    setsockopt(c, SOL_SOCKET, SO_RCVTIMEO, &tv, sizeof(tv));

    while (payload && g_stream111_gen == my_gen) {
        if (read_exact(c, hdr, 128) < 0) {
            if (g_stream111_gen != my_gen) break;
            continue;
        }
        uint32_t plen = (uint32_t)hdr[0] | ((uint32_t)hdr[1] << 8) |
                        ((uint32_t)hdr[2] << 16) | ((uint32_t)hdr[3] << 24);
        uint8_t opcode = hdr[4];
        if (plen > 1024 * 1024) break;
        if (plen > 0 && read_exact(c, payload, plen) < 0) break;

        if (opcode == 0x01) {
            log_str("[cp_p2] s111 got AVCC config!\n");
            pthread_mutex_lock(&g_viewer_lock);
            g_gop_len = 0;
            g_gop_count = 0;
            pthread_mutex_unlock(&g_viewer_lock);
            write_annexb_avcc_config(h264_fd, payload, plen, &saved);
        } else if (opcode == 0x00 && plen > 0) {
            if (!aes_ready) {
                for (int w = 0; w < 1500 && !g_master_ready && g_stream111_gen == my_gen; w++) usleep(20000);
                if (g_master_ready && g_s111_id_ready && g_jmcs_base) {
                    uint8_t k16[16], iv16[16];
                    fn_derive_screen_t fn = (fn_derive_screen_t)(uintptr_t)((g_jmcs_base + OFF_DERIVE_SCREEN) | 1u);
                    fn(g_master_key, g_master_len, g_s111_stream_id, k16, iv16);
                    fn_aes_init_t ainit = (fn_aes_init_t)(uintptr_t)(g_jmcs_base + OFF_AES_CTR_INIT);
                    ainit(aes_ctx, k16, iv16);
                    aes_ready = 1;
                    log_str("[cp_p2] s111 AES-CTR key derived!\n");
                }
            }
            if (aes_ready) {
                fn_aes_upd_t aupd = (fn_aes_upd_t)(uintptr_t)(g_jmcs_base + OFF_AES_CTR_UPD);
                aupd(aes_ctx, payload, plen, payload);
                if (!logged_dec) {
                    logged_dec = 1;
                    char msg[128];
                    int n = snprintf(msg, sizeof(msg),
                                     "[cp_p2] s111 dec frame0 len=%u first8=%02x%02x%02x%02x %02x%02x%02x%02x\n",
                                     (unsigned)plen, payload[0], payload[1], payload[2], payload[3],
                                     payload[4], payload[5], payload[6], payload[7]);
                    if (n > 0) log_raw(msg, (size_t)n);
                }
                write_annexb_frame(h264_fd, payload, plen, &saved);
            }
        }
    }
    free(payload);
    if (h264_fd >= 0) real_close(h264_fd);
    real_close(c);
    pthread_mutex_lock(&g_viewer_lock);
    if (g_stream111_gen == my_gen) {
        if (g_mc_fd >= 0) { real_close(g_mc_fd); g_mc_fd = -1; }
        if (g_viewer_fd >= 0) { real_close(g_viewer_fd); g_viewer_fd = -1; }
        g_sps_pps_len = 0;
        g_gop_len = 0;
        g_gop_count = 0;
    }
    pthread_mutex_unlock(&g_viewer_lock);
    log_str("[cp_p2] stream111 client disconnected\n");
    return NULL;
}

static void *stream111_thread(void *arg) {
    (void)arg;
    int s = socket(AF_INET6, SOCK_STREAM, 0);
    if (s < 0) {
        log_str("[cp_p2] stream111 socket() failed\n");
        return NULL;
    }
    int opt = 1;
    setsockopt(s, SOL_SOCKET, SO_REUSEADDR, &opt, sizeof(opt));
    int v6only = 0;
    setsockopt(s, IPPROTO_IPV6, IPV6_V6ONLY, &v6only, sizeof(v6only));

    struct sockaddr_in6 addr;
    memset(&addr, 0, sizeof(addr));
    addr.sin6_family = AF_INET6;
    addr.sin6_port = htons(50111);
    addr.sin6_addr = in6addr_any;

    if (bind(s, (struct sockaddr *)&addr, sizeof(addr)) < 0 || listen(s, 4) < 0) {
        log_str("[cp_p2] stream111 bind/listen failed\n");
        real_close(s);
        return NULL;
    }
    log_str("[cp_p2] stream111 listening on [::]:50111\n");

    for (;;) {
        int c = real_accept(s, NULL, NULL);
        if (c < 0) continue;
        g_stream111_gen++;
        pthread_t cth;
        if (pthread_create(&cth, NULL, stream111_client_thread, (void *)(intptr_t)c) == 0) {
            pthread_detach(cth);
        } else {
            real_close(c);
        }
    }
    return NULL;
}

static void ensure_stream111_listener(void) {
    pthread_mutex_lock(&g_lock);
    if (!g_stream111_started) {
        g_stream111_started = 1;
        pthread_t th;
        if (pthread_create(&th, NULL, stream111_thread, NULL) == 0) {
            pthread_detach(th);
        }
    }
    if (!g_viewer_started) {
        g_viewer_started = 1;
        pthread_t vth, mth, uth;
        if (pthread_create(&vth, NULL, viewer_thread, NULL) == 0) {
            pthread_detach(vth);
        }
        if (pthread_create(&mth, NULL, mc_thread, NULL) == 0) {
            pthread_detach(mth);
        }
        if (pthread_create(&uth, NULL, mc_unix_thread, NULL) == 0) {
            pthread_detach(uth);
        }
    }
    pthread_mutex_unlock(&g_lock);
}

static uint64_t parse_stream_id_from_bplist(const uint8_t *bp, size_t len) {
    for (size_t i = 0; i + 13 < len; i++) {
        if (memcmp(bp + i, "uuid", 4) == 0 && bp[i + 4] == 0x13) {
            uint64_t v = 0;
            for (int k = 0; k < 8; k++) v = (v << 8) | bp[i + 5 + k];
            return v;
        }
    }
    const char *u = "0b60dd42-8596-4d5d-bf4f-42feeef1ea4e";
    for (size_t i = 0; i + 36 < len; i++) {
        if (memcmp(bp + i, u, 36) == 0) {
            size_t end = (i + 36 + 16 < len) ? (i + 36 + 16) : (len - 9);
            for (size_t j = i + 36; j <= end && j + 8 < len; j++) {
                if (bp[j] == 0x13) {
                    uint64_t v = 0;
                    for (int k = 0; k < 8; k++) v = (v << 8) | bp[j + 1 + k];
                    return v;
                }
            }
        }
    }
    return 0;
}

static void patch_live_hid_uuids(const uint8_t *orig, size_t orig_len, uint8_t *ovr, size_t ovr_len) {
    static const char *const kPlaceholders[3] = {
        "fb77efe3-9dc1-4744-94d3-8071c8d6711d",
        "2ab11530-c340-4de5-b667-25a7580b44b7",
        "4dc534e3-a846-4ab5-a307-9cd0aa04a4ca"
    };
    static const char *kDisp0 = "e5f7a68d-7b0f-4305-984b-974f677a150b";
    int found = 0;
    for (size_t i = 0; i + 39 <= orig_len && found < 3; i++) {
        if (orig[i] == 0x5f && orig[i + 1] == 0x10 && orig[i + 2] == 0x24) {
            const uint8_t *u = orig + i + 3;
            if (u[8] == '-' && u[13] == '-' && u[18] == '-' && u[23] == '-' &&
                memcmp(u, kDisp0, 36) != 0) {
                for (size_t j = 0; j + 36 <= ovr_len; j++) {
                    if (memcmp(ovr + j, kPlaceholders[found], 36) == 0) {
                        memcpy(ovr + j, u, 36);
                        break;
                    }
                }
                found++;
                i += 38;
            }
        }
    }
}

static ssize_t send_with_new_body(int sockfd, const uint8_t *orig_pkt, size_t orig_len,
                                  size_t body_off, const uint8_t *new_body, size_t new_body_len,
                                  int is_send, int flags) {
    char new_hdr[2048];
    if (body_off >= sizeof(new_hdr)) return -1;

    const char *cl = NULL;
    for (size_t j = 0; j + 15 < body_off; j++) {
        if (strncasecmp((const char *)orig_pkt + j, "Content-Length:", 15) == 0) {
            cl = (const char *)orig_pkt + j;
            break;
        }
    }
    if (!cl) return -1;

    size_t prefix = (size_t)(cl - (const char *)orig_pkt);
    const char *eol = strstr(cl, "\r\n");
    if (!eol || (size_t)(eol - (const char *)orig_pkt) >= body_off) return -1;

    size_t suffix_off = (size_t)(eol - (const char *)orig_pkt);
    size_t suffix_len = body_off - suffix_off;
    int hl = snprintf(new_hdr, sizeof(new_hdr), "%.*sContent-Length: %u%.*s",
                      (int)prefix, (const char *)orig_pkt,
                      (unsigned)new_body_len,
                      (int)suffix_len, (const char *)orig_pkt + suffix_off);
    if (hl <= 0 || (size_t)hl + new_body_len >= 20480) return -1;

    uint8_t combined[20480];
    memcpy(combined, new_hdr, (size_t)hl);
    memcpy(combined + hl, new_body, new_body_len);
    ssize_t sent = is_send
        ? real_send(sockfd, combined, (size_t)hl + new_body_len, flags)
        : real_write(sockfd, combined, (size_t)hl + new_body_len);
    return (sent > 0) ? (ssize_t)orig_len : sent;
}

static void handle_rx(int sockfd, const char *tag, const uint8_t *p, size_t r) {
    log_packet(tag, sockfd, p, r);
    if (r >= 9 && memcmp(p, "GET /info", 9) == 0) {
        pthread_mutex_lock(&g_lock);
        g_expect_info_resp[sockfd] = 1;
        pthread_mutex_unlock(&g_lock);
    } else if (r >= 6 && memcmp(p, "SETUP ", 6) == 0) {
        if (mem_find(p, r, "updateSessionRequest")) {
            g_derive_hooked = 0;
            g_master_ready = 0;
            install_derive_hook();
            pthread_mutex_lock(&g_lock);
            g_allow_dual[sockfd] = 1;
            g_expect_setup1_resp[sockfd] = 1;
            pthread_mutex_unlock(&g_lock);
        } else if (g_allow_dual[sockfd] && mem_find(p, r, "0b60dd42-8596-4d5d-bf4f-42feeef1ea4e")) {
            g_active_ctrl_fd = sockfd;
            ensure_stream111_listener();
            for (size_t i = 0; i + 8 <= r; i++) {
                if (memcmp(p + i, "bplist00", 8) == 0) {
                    dump_file("/data/local/tmp/cp_setup111.bin", p + i, r - i);
                    g_s111_stream_id = parse_stream_id_from_bplist(p + i, r - i);
                    g_s111_id_ready = 1;
                    break;
                }
            }
            pthread_mutex_lock(&g_lock);
            g_expect_setup111_resp[sockfd] = 1;
            pthread_mutex_unlock(&g_lock);
        } else if (mem_find(p, r, "e5f7a68d-7b0f-4305-984b-974f677a150b")) {
            for (size_t i = 0; i + 8 <= r; i++) {
                if (memcmp(p + i, "bplist00", 8) == 0) {
                    dump_file("/data/local/tmp/cp_setup110.bin", p + i, r - i);
                    break;
                }
            }
        }
    } else if (r >= 13 && memcmp(p, "POST /command", 13) == 0 && mem_find(p, r, "suggestUI")) {
        int cseq = -1;
        for (size_t i = 0; i + 6 < r; i++) {
            if (strncasecmp((const char *)p + i, "CSeq:", 5) == 0) {
                cseq = atoi((const char *)p + i + 5);
                break;
            }
        }
        pthread_mutex_lock(&g_lock);
        g_expect_suggestui_resp[sockfd] = 1;
        g_suggestui_cseq[sockfd] = cseq;
        pthread_mutex_unlock(&g_lock);
    }
}

static ssize_t handle_tx_override(int sockfd, const char *tag, const uint8_t *p, size_t len, int is_send, int flags) {
    log_packet(tag, sockfd, p, len);

    if (g_expect_setup1_resp[sockfd]) {
        for (size_t i = 0; i + 8 <= len; i++) {
            if (memcmp(p + i, "bplist00", 8) == 0) {
                const uint8_t *bp = p + i;
                size_t bplen = len - i;
                if (access("/data/local/tmp/cp_info_override.bin", R_OK) == 0 && bplen >= 50) {
                    size_t pos = 0;
                    for (size_t k = 0; k + 10 < bplen; k++) {
                        if (memcmp(bp + k, "timingPort", 10) == 0) { pos = k + 10; break; }
                    }
                    if (pos > 0 && pos + 6 <= bplen && bp[pos] == 0x11 && bp[pos + 3] == 0x11) {
                        uint8_t patched[124];
                        memcpy(patched, kSetup1Template, sizeof(patched));
                        patched[78] = bp[pos + 1];
                        patched[79] = bp[pos + 2];
                        patched[81] = bp[pos + 4];
                        patched[82] = bp[pos + 5];
                        ssize_t res = send_with_new_body(sockfd, p, len, i, patched, sizeof(patched), is_send, flags);
                        if (res >= 0) {
                            log_str("[cp_p2] OVERRODE SETUP1 with enabledFeatures=[altScreen]!\n");
                            pthread_mutex_lock(&g_lock);
                            g_expect_setup1_resp[sockfd] = 0;
                            pthread_mutex_unlock(&g_lock);
                            return res;
                        }
                    }
                }
                pthread_mutex_lock(&g_lock);
                g_expect_setup1_resp[sockfd] = 0;
                pthread_mutex_unlock(&g_lock);
                break;
            }
        }
    }

    if (g_expect_suggestui_resp[sockfd]) {
        int cseq = g_suggestui_cseq[sockfd];
        pthread_mutex_lock(&g_lock);
        g_expect_suggestui_resp[sockfd] = 0;
        pthread_mutex_unlock(&g_lock);
        if (mem_find(p, len, "422")) {
            char hdr[256];
            int hl = snprintf(hdr, sizeof(hdr),
                              "RTSP/1.0 200 OK\r\nContent-Length: 42\r\n"
                              "Content-Type: application/x-apple-binary-plist\r\n"
                              "Server: AirTunes/210.81\r\nCSeq: %d\r\n\r\n", cseq);
            if (hl > 0 && (size_t)hl + 42 < 512) {
                uint8_t out[512];
                memcpy(out, hdr, (size_t)hl);
                memcpy(out + hl, kEmptyDictBplist, 42);
                ssize_t sent = is_send
                    ? real_send(sockfd, out, (size_t)hl + 42, flags)
                    : real_write(sockfd, out, (size_t)hl + 42);
                log_str("[cp_p2] OVERRODE suggestUI 422 -> 200 OK!\n");
                return (sent > 0) ? (ssize_t)len : sent;
            }
        }
    }

    if (g_expect_setup111_resp[sockfd]) {
        for (size_t i = 0; i + 8 <= len; i++) {
            if (memcmp(p + i, "bplist00", 8) == 0) {
                ssize_t res = send_with_new_body(sockfd, p, len, i,
                                                 kSetup111Template, sizeof(kSetup111Template),
                                                 is_send, flags);
                pthread_mutex_lock(&g_lock);
                g_expect_setup111_resp[sockfd] = 0;
                pthread_mutex_unlock(&g_lock);
                if (res >= 0) {
                    log_str("[cp_p2] OVERRODE SETUP111 with dataPort=50111!\n");
                    return res;
                }
                break;
            }
        }
    }

    if (!g_expect_info_resp[sockfd]) return -1;

    for (size_t i = 0; i + 8 <= len; i++) {
        if (memcmp(p + i, "bplist00", 8) == 0) {
            dump_file("/data/local/tmp/cp_info_orig.bin", p + i, len - i);
            log_str("[cp_p2] dumped /info bplist to cp_info_orig.bin\n");

            static uint8_t ovr[16384];
            int ovr_len = g_allow_dual[sockfd]
                ? read_override_file("/data/local/tmp/cp_info_override.bin", ovr, sizeof(ovr))
                : -1;
            if (ovr_len > 8 && memcmp(ovr, "bplist00", 8) == 0) {
                patch_live_hid_uuids(p + i, len - i, ovr, (size_t)ovr_len);
                ssize_t res = send_with_new_body(sockfd, p, len, i, ovr, (size_t)ovr_len, is_send, flags);
                if (res >= 0) {
                    log_str("[cp_p2] OVERRODE /info response!\n");
                    pthread_mutex_lock(&g_lock);
                    g_expect_info_resp[sockfd] = 0;
                    pthread_mutex_unlock(&g_lock);
                    return res;
                }
            }
            pthread_mutex_lock(&g_lock);
            g_expect_info_resp[sockfd] = 0;
            pthread_mutex_unlock(&g_lock);
            break;
        }
    }
    return -1;
}

__attribute__((constructor))
static void init_hook(void) {
    resolve_syms();
    char exe[256];
    ssize_t elen = readlink("/proc/self/exe", exe, sizeof(exe) - 1);
    if (elen > 0) {
        exe[elen] = '\0';
        const char *base = strrchr(exe, '/');
        base = base ? (base + 1) : exe;
        if (strcmp(base, "jmcs") == 0 || strcmp(base, "jmcs.real") == 0) {
            g_is_jmcs = 1;
            unsetenv("LD_PRELOAD");
        }
    }
    if (g_is_jmcs) {
        char msg[96];
        int n = snprintf(msg, sizeof(msg), "[cp_p2] loaded pid=%d\n", (int)getpid());
        if (n > 0) log_raw(msg, (size_t)n);
    }
}

int accept(int sockfd, struct sockaddr *addr, socklen_t *addrlen) {
    resolve_syms();
    int cfd = real_accept(sockfd, addr, addrlen);
    if (!g_is_jmcs) return cfd;
    if (cfd >= 0 && cfd < 1024) {
        struct sockaddr_storage ss;
        socklen_t sl = sizeof(ss);
        if (getsockname(sockfd, (struct sockaddr *)&ss, &sl) == 0) {
            uint16_t port = ntohs(((struct sockaddr_in *)&ss)->sin_port);
            if (port == 5000 || port == 7000) {
                pthread_mutex_lock(&g_lock);
                g_tracked_fd[cfd] = 1;
                g_expect_info_resp[cfd] = 0;
                g_expect_setup1_resp[cfd] = 0;
                g_expect_setup111_resp[cfd] = 0;
                g_allow_dual[cfd] = 0;
                pthread_mutex_unlock(&g_lock);
                char msg[96];
                int n = snprintf(msg, sizeof(msg), "[cp_p2] accept port=%u cfd=%d\n",
                                 (unsigned)port, cfd);
                if (n > 0) log_raw(msg, (size_t)n);
            }
        }
    }
    return cfd;
}

int close(int fd) {
    resolve_syms();
    if (g_is_jmcs && fd >= 0 && fd < 1024) {
        int was_tracked = 0;
        pthread_mutex_lock(&g_lock);
        was_tracked = g_tracked_fd[fd];
        g_tracked_fd[fd] = 0;
        g_expect_info_resp[fd] = 0;
        g_expect_setup1_resp[fd] = 0;
        g_expect_setup111_resp[fd] = 0;
        g_expect_suggestui_resp[fd] = 0;
        g_allow_dual[fd] = 0;
        pthread_mutex_unlock(&g_lock);
        if (was_tracked && fd == g_active_ctrl_fd) {
            g_active_ctrl_fd = -1;
            g_stream111_gen++;
            g_s111_id_ready = 0;
            g_s111_stream_id = 0;
            g_master_ready = 0;
            g_master_len = 0;
            pthread_mutex_lock(&g_viewer_lock);
            if (g_mc_fd >= 0) { real_close(g_mc_fd); g_mc_fd = -1; }
            if (g_viewer_fd >= 0) { real_close(g_viewer_fd); g_viewer_fd = -1; }
            g_sps_pps_len = 0;
            g_gop_len = 0;
            g_gop_count = 0;
            pthread_mutex_unlock(&g_viewer_lock);
            log_str("[cp_p2] control socket closed -> reset stream111\n");
        }
    }
    return real_close(fd);
}

ssize_t recv(int sockfd, void *buf, size_t len, int flags) {
    resolve_syms();
    ssize_t r = real_recv(sockfd, buf, len, flags);
    if (g_is_jmcs && r > 0 && sockfd >= 0 && sockfd < 1024 && g_tracked_fd[sockfd]) {
        handle_rx(sockfd, "RECV", (const uint8_t *)buf, (size_t)r);
    }
    return r;
}

ssize_t read(int fd, void *buf, size_t count) {
    resolve_syms();
    ssize_t r = real_read(fd, buf, count);
    if (g_is_jmcs && r > 0 && fd >= 0 && fd < 1024 && g_tracked_fd[fd]) {
        handle_rx(fd, "READ", (const uint8_t *)buf, (size_t)r);
    }
    return r;
}

ssize_t send(int sockfd, const void *buf, size_t len, int flags) {
    resolve_syms();
    if (g_is_jmcs && len > 0 && sockfd >= 0 && sockfd < 1024 && g_tracked_fd[sockfd]) {
        ssize_t ovr = handle_tx_override(sockfd, "SEND", (const uint8_t *)buf, len, 1, flags);
        if (ovr >= 0) return ovr;
    }
    return real_send(sockfd, buf, len, flags);
}

ssize_t write(int fd, const void *buf, size_t count) {
    resolve_syms();
    if (g_is_jmcs && count > 0 && fd >= 0 && fd < 1024 && g_tracked_fd[fd]) {
        ssize_t ovr = handle_tx_override(fd, "WRITE", (const uint8_t *)buf, count, 0, 0);
        if (ovr >= 0) return ovr;
    }
    return real_write(fd, buf, count);
}

ssize_t writev(int fd, const struct iovec *iov, int iovcnt) {
    resolve_syms();
    if (g_is_jmcs && iovcnt > 0 && fd >= 0 && fd < 1024 && g_tracked_fd[fd]) {
        size_t total = 0;
        for (int i = 0; i < iovcnt; i++) total += iov[i].iov_len;
        if (total > 0 && total < 20480) {
            uint8_t flat[20480];
            size_t off = 0;
            for (int i = 0; i < iovcnt; i++) {
                memcpy(flat + off, iov[i].iov_base, iov[i].iov_len);
                off += iov[i].iov_len;
            }
            ssize_t ovr = handle_tx_override(fd, "WRITEV", flat, total, 0, 0);
            if (ovr >= 0) return ovr;
        } else if (total > 0) {
            log_packet("WRITEV_PART0", fd, (const uint8_t *)iov[0].iov_base, iov[0].iov_len);
        }
    }
    return real_writev(fd, iov, iovcnt);
}
