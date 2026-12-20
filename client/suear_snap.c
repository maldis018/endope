/*
 * suear_snap: grab JPEG frames from a Suear Wi-Fi ear endoscope.
 *
 * Protocol recovered from libWifiCamera.so in com.i4season.bkCamera 1.1.132
 * (see docs/protocol.md). Builds on Linux and Android (NDK).
 *
 * Usage: suear_snap [-i 192.168.1.1] [-n frames] [-o prefix] [-t seconds]
 *                   [-R dump] [-N] [-P seconds]
 *   -n 0 streams until the timeout. Battery level is printed to stdout
 *   whenever it changes (status push on UDP 10007).
 *
 * Capture and keepalive-test switches (see "Raw dump format" in
 * docs/protocol.md):
 *   -R path     write every UDP datagram sent or received to a raw dump file
 *               (parse it with tools/suear_dump.py). The file is complete up
 *               to the last whole record when the run is stopped by SIGINT,
 *               SIGTERM or SIGHUP. A failed open or write is an error and
 *               makes the exit status nonzero.
 *   -N          never re-send open video after a 2 s gap; log each gap start
 *               and end on stderr instead (tests whether it is a keepalive).
 *   -P seconds  print a progress line on stderr every N seconds: elapsed
 *               time, frames, dropped frames, status packets, and seconds
 *               since the last complete frame.
 */
#include <arpa/inet.h>
#include <errno.h>
#include <fcntl.h>
#include <math.h>
#include <netinet/in.h>
#include <poll.h>
#include <signal.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/time.h>
#include <time.h>
#include <unistd.h>

#define CMD_MAGIC 0xFFEEFFEEu
#define PORT_INFO 10005 /* proDevinfoGet, proLicGet, ... */
#define PORT_VIDEO 10006 /* proOpenVideo, proChangePort, ... */
#define CMD_DEVINFO 0x0001
#define CMD_OPEN_VIDEO 0x0004
#define CMD_STATUS 0x0009    /* pushed by the camera to PORT_STATUS */
#define CMD_LED 0x000a
#define CMD_EXPOSURE_GET 0x0010
#define CMD_EXPOSURE_SET 0x0011
#define CMD_PARAM_GET 0x0012
#define CMD_PARAM_SET 0x0013
#define PORT_STATUS 10007
#define MAX_FRAME (2 * 1024 * 1024)

static uint16_t g_seq;

/* Raw dump (-R). Format version 1, all integers little-endian:
 *   file header, 16 bytes: "SUEARDMP", u32 version = 1, u32 reserved = 0
 *   per datagram: u64 microseconds since start (CLOCK_MONOTONIC), u8 channel,
 *   u8 direction, u16 length, then the UDP payload exactly as on the wire. */
#define DUMP_MAGIC "SUEARDMP"
#define DUMP_VERSION 1
#define DUMP_RECORD_HEADER 12
enum { CH_PICTURE = 0, CH_STATUS = 1, CH_INFO = 2, CH_VIDEO = 3 };
enum { DIR_RECV = 0, DIR_SENT = 1 };

static int g_dump_fd = -1;
static int g_dump_failed;
static off_t g_dump_good_off; /* end of the last whole record written */
static uint64_t g_start_us;
static volatile sig_atomic_t g_stop; /* set by SIGINT, SIGTERM, SIGHUP while dumping */
static int g_status_packets;

static void put16(uint8_t *p, uint16_t v) { p[0] = v & 0xff; p[1] = v >> 8; }
static void put32(uint8_t *p, uint32_t v) { put16(p, v & 0xffff); put16(p + 2, v >> 16); }
static uint16_t get16(const uint8_t *p) { return p[0] | (p[1] << 8); }
static uint32_t get32(const uint8_t *p) { return get16(p) | ((uint32_t)get16(p + 2) << 16); }

static uint64_t mono_us(void)
{
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (uint64_t)ts.tv_sec * 1000000u + (uint64_t)ts.tv_nsec / 1000u;
}
static uint64_t elapsed_us(void) { return mono_us() - g_start_us; }

/*
 * Write all of buf to the dump. Any failure is reported once and stops the
 * run, and the file is cut back to its last whole record so it still parses.
 */
static int dump_write(const uint8_t *buf, size_t len)
{
    size_t off = 0;
    while (off < len) {
        ssize_t w = write(g_dump_fd, buf + off, len - off);
        if (w < 0 && errno == EINTR) continue;
        if (w <= 0) {
            fprintf(stderr, "raw dump: write failed: %s\n", w < 0 ? strerror(errno) : "short write");
            g_dump_failed = 1;
            g_stop = 1;
            if (ftruncate(g_dump_fd, g_dump_good_off) < 0) { /* best effort, e.g. not a regular file */ }
            return -1;
        }
        off += (size_t)w;
    }
    g_dump_good_off += (off_t)len;
    return 0;
}

static void dump_record(int channel, int dir, const uint8_t *data, int len)
{
    static uint8_t rec[DUMP_RECORD_HEADER + 0xffff];
    if (g_dump_fd < 0 || g_dump_failed || len < 0 || len > 0xffff) return;
    uint64_t t = elapsed_us();
    put32(rec, (uint32_t)(t & 0xffffffffu));
    put32(rec + 4, (uint32_t)(t >> 32));
    rec[8] = channel;
    rec[9] = dir;
    put16(rec + 10, len);
    memcpy(rec + DUMP_RECORD_HEADER, data, len);
    /* One write() per record, so a signal never leaves half a record behind. */
    dump_write(rec, DUMP_RECORD_HEADER + len);
}

static int dump_open(const char *path)
{
    g_dump_fd = open(path, O_WRONLY | O_CREAT | O_TRUNC, 0644);
    if (g_dump_fd < 0) {
        fprintf(stderr, "raw dump: can't open %s: %s\n", path, strerror(errno));
        return -1;
    }
    uint8_t hdr[16] = DUMP_MAGIC;
    put32(hdr + 8, DUMP_VERSION);
    put32(hdr + 12, 0);
    return dump_write(hdr, sizeof hdr);
}

/* Returns 0 if the dump (if any) was written and closed cleanly. */
static int dump_close(void)
{
    if (g_dump_fd < 0) return 0;
    int rc = g_dump_failed ? -1 : 0;
    if (close(g_dump_fd) < 0) {
        fprintf(stderr, "raw dump: close failed: %s\n", strerror(errno));
        rc = -1;
    }
    g_dump_fd = -1;
    return rc;
}

static void on_stop_signal(int sig)
{
    (void)sig;
    g_stop = 1;
}

static void hexdump(const char *label, const uint8_t *b, int n)
{
    fprintf(stderr, "%s (%d bytes):", label, n);
    for (int i = 0; i < n; i++)
        fprintf(stderr, "%s%02x", (i % 16) ? " " : "\n  ", b[i]);
    fputc('\n', stderr);
}

/*
 * Mirrors sendudpmsg (0x12f2a4): send to ip:port, wait for a reply whose
 * magic and seq match, retry up to `tries` times. Returns reply length.
 */
static int command(const char *ip, int port, uint16_t cmd, const uint8_t *payload,
                   int payload_len, uint16_t len_field, uint8_t *reply, int tries)
{
    uint8_t req[64] = {0};
    int fd = socket(AF_INET, SOCK_DGRAM, 0);
    if (fd < 0) { perror("socket"); return -1; }
    struct timeval tv = {.tv_sec = 0, .tv_usec = 100000};
    setsockopt(fd, SOL_SOCKET, SO_RCVTIMEO, &tv, sizeof tv);

    struct sockaddr_in to = {.sin_family = AF_INET, .sin_port = htons(port)};
    inet_pton(AF_INET, ip, &to.sin_addr);

    uint16_t seq = g_seq++;
    put32(req, CMD_MAGIC);
    put16(req + 4, seq);
    put16(req + 6, cmd);
    req[8] = 0x01;         /* always 1 in requests */
    req[9] = 0x00;         /* status byte, nonzero in a reply means error */
    put16(req + 10, len_field);
    memcpy(req + 12, payload, payload_len);
    int req_len = 12 + payload_len;

    int channel = port == PORT_INFO ? CH_INFO : CH_VIDEO;
    for (int i = 0; i < tries && !g_stop; i++) {
        if (sendto(fd, req, req_len, 0, (struct sockaddr *)&to, sizeof to) < 0) {
            perror("sendto");
            break;
        }
        dump_record(channel, DIR_SENT, req, req_len);
        int n = recvfrom(fd, reply, 4096, 0, NULL, NULL);
        if (n >= 0) dump_record(channel, DIR_RECV, reply, n);
        if (n >= 12 && get32(reply) == CMD_MAGIC && get16(reply + 4) == seq) {
            close(fd);
            if (get16(reply + 6) != cmd)
                fprintf(stderr, "warning: reply cmd 0x%04x != 0x%04x\n", get16(reply + 6), cmd);
            if (reply[9] != 0)
                fprintf(stderr, "warning: reply status byte = %u\n", reply[9]);
            return n;
        }
    }
    close(fd);
    return -1;
}

static int bind_udp(uint16_t port, uint16_t *bound)
{
    int fd = socket(AF_INET, SOCK_DGRAM, 0);
    if (fd < 0) { perror("socket"); return -1; }
    int one = 1;
    setsockopt(fd, SOL_SOCKET, SO_REUSEADDR, &one, sizeof one);
    int rcvbuf = 4 * 1024 * 1024;
    setsockopt(fd, SOL_SOCKET, SO_RCVBUF, &rcvbuf, sizeof rcvbuf);
    struct sockaddr_in a = {.sin_family = AF_INET, .sin_port = htons(port)};
    if (bind(fd, (struct sockaddr *)&a, sizeof a) < 0) { perror("bind"); close(fd); return -1; }
    socklen_t l = sizeof a;
    getsockname(fd, (struct sockaddr *)&a, &l);
    *bound = ntohs(a.sin_port);
    return fd;
}

/*
 * Status push from the camera, received on UDP 10007 by pro_recv_handle3
 * (thread at 0x127d08). Command header with cmd 9; payload byte 0 is the
 * subtype: 1 = status (0x12f9c0), 2 = status + button events (0x12fb48),
 * 3 = device discovery. Payload bytes 1-2 are a u16:
 *   bit 0 charging, bits 1-7 battery level, bit 8 sensor ok, bits 9+ low-power-off.
 * If request byte 8 is nonzero the app echoes the 12-byte header back with
 * byte 8 and the length cleared (an ack), so we do the same.
 */
static int g_last_batt = -1, g_last_chg = -1, g_verbose;
static FILE *g_info; /* battery/accel lines: stdout, or stderr when streaming */

static void handle_status(int sfd)
{
    uint8_t b[4096];
    struct sockaddr_in from;
    socklen_t fl = sizeof from;
    int n = recvfrom(sfd, b, sizeof b, 0, (struct sockaddr *)&from, &fl);
    if (n >= 0) dump_record(CH_STATUS, DIR_RECV, b, n);
    static int dumped;
    if (n > 0 && (g_verbose || dumped < 3)) { hexdump("status packet", b, n < 48 ? n : 48); dumped++; }
    if (n < 12 || get32(b) != CMD_MAGIC || get16(b + 6) != CMD_STATUS)
        return;
    g_status_packets++;
    if (b[8] != 0) {
        b[8] = 0;
        put16(b + 10, 0);
        sendto(sfd, b, 12, 0, (struct sockaddr *)&from, fl);
        dump_record(CH_STATUS, DIR_SENT, b, 12);
    }
    if (n < 15) return;
    int sub = b[12];
    if (sub != 1 && sub != 2) return;
    uint16_t v = get16(b + 13);
    int batt = v >> 1 & 0x7f, chg = v & 1;
    if (batt != g_last_batt || chg != g_last_chg) {
        fprintf(g_info, "battery %d%%%s (sensor %s, low-power-off %d, subtype %d)\n", batt,
               chg ? " charging" : "", (v >> 8 & 1) ? "ok" : "not ok", v >> 9, sub);
        fflush(g_info);
        g_last_batt = batt;
        g_last_chg = chg;
    }
}

/*
 * Accelerometer packed into the u32 at video header +6 when flags bit 0 is
 * set (decoded by getangleyz inside newcamera_wait, 0x12a9ac):
 *   z = bits 0-8, z negative = bit 9; y = bits 10-18, sign bit 19;
 *   x = bits 20-28, sign bit 29. About 64 counts per g, judging by samples.
 * The app derives a roll angle from it and rotates the picture.
 */
static void print_accel(uint32_t v)
{
    int z = v & 0x1ff, y = v >> 10 & 0x1ff, x = v >> 20 & 0x1ff;
    if (v >> 9 & 1) z = -z;
    if (v >> 19 & 1) y = -y;
    if (v >> 29 & 1) x = -x;
    double roll = atan2(y, z) * 180.0 / M_PI;
    fprintf(g_info, "accel x=%4d y=%4d z=%4d |a|=%5.1f roll(y,z)=%7.1f\n", x, y, z,
           sqrt((double)x * x + y * y + z * z), roll);
    fflush(stdout);
}

/*
 * LED (cmd 0x0a on 10005, cProLedSet 0x12ce80). 3-byte payload:
 *   [0] low nibble = LED id (1 = camera LED), high nibble = op (0 get, 1 set)
 *   [1] status: 0 off, 1 on, 2 blink, 3 breathe
 *   [2] brightness value (the app only sends 100 or 0)
 * The reply payload has the same 3-byte layout.
 */
static int led_cmd(const char *ip, uint8_t b0, uint8_t status, uint8_t value)
{
    uint8_t p[3] = {b0, status, value}, reply[4096];
    int n = command(ip, PORT_INFO, CMD_LED, p, 3, 3, reply, 20);
    if (n < 15) { fprintf(stderr, "led: no/short reply\n"); return -1; }
    printf("led: status=%u value=%u (reply byte0 0x%02x, status byte %u)\n", reply[13], reply[14],
           reply[12], reply[9]);
    return reply[9] ? -1 : 0;
}
static int led_get(const char *ip) { return led_cmd(ip, 0x01, 0, 0); }
static int led_set(const char *ip, int value)
{
    return led_cmd(ip, 0x11, value > 0 ? 1 : 0, value > 100 ? 100 : value);
}

/*
 * Exposure (get 0x10 / set 0x11 on 10005). 12-byte struct, fields per the
 * JNI wrapper (0x11fb50): i32 exposure_auto, i32 unknown (left unset by the
 * app), i32 exposure_absolute.
 */
static int exposure_get(const char *ip, int32_t out[3])
{
    uint8_t reply[4096];
    int n = command(ip, PORT_INFO, CMD_EXPOSURE_GET, NULL, 0, 0, reply, 5);
    if (n < 0) { fprintf(stderr, "exposure get: no reply\n"); return -1; }
    if (reply[9] || get16(reply + 10) != 12) {
        fprintf(stderr, "exposure get: status %u, len %u\n", reply[9], get16(reply + 10));
        hexdump("exposure reply", reply, n);
        return -1;
    }
    int32_t v[3];
    for (int i = 0; i < 3; i++) v[i] = (int32_t)get32(reply + 12 + 4 * i);
    printf("exposure: auto=%d unknown=%d absolute=%d\n", v[0], v[1], v[2]);
    if (out) memcpy(out, v, sizeof v);
    return 0;
}
static int exposure_set(const char *ip, int a, int abs_value)
{
    uint8_t p[12] = {0}, reply[4096];
    put32(p, a);
    put32(p + 8, abs_value);
    int n = command(ip, PORT_INFO, CMD_EXPOSURE_SET, p, 12, 0, reply, 5);
    if (n < 0) { fprintf(stderr, "exposure set: no reply\n"); return -1; }
    printf("exposure set: status %u\n", reply[9]);
    return reply[9] ? -1 : 0;
}

/*
 * Image parameters (get 0x12 / set 0x13 on 10005). 40 bytes: ten i32 in the
 * order the JNI wrapper (0x1201ec) packs them.
 */
static const char *const k_params[10] = {
    "brightness", "contrast", "hue", "saturation", "sharpness",
    "gamma", "auto_white_balance", "white_balance_temperature", "backlight_compensation", "gain"};

static int params_get(const char *ip, int32_t out[10])
{
    uint8_t reply[4096];
    int n = command(ip, PORT_INFO, CMD_PARAM_GET, NULL, 0, 0, reply, 5);
    if (n < 0) { fprintf(stderr, "parameter get: no reply\n"); return -1; }
    if (reply[9] || get16(reply + 10) != 40) {
        fprintf(stderr, "parameter get: status %u, len %u\n", reply[9], get16(reply + 10));
        hexdump("parameter reply", reply, n);
        return -1;
    }
    for (int i = 0; i < 10; i++) {
        int32_t v = (int32_t)get32(reply + 12 + 4 * i);
        printf("param %s=%d\n", k_params[i], v);
        if (out) out[i] = v;
    }
    return 0;
}
static int params_set(const char *ip, const char *spec)
{
    int32_t v[10];
    if (params_get(ip, v) < 0) return -1; /* start from current values */
    char buf[256], *save = NULL;
    snprintf(buf, sizeof buf, "%s", spec);
    for (char *tok = strtok_r(buf, ",", &save); tok; tok = strtok_r(NULL, ",", &save)) {
        char *eq = strchr(tok, '=');
        if (!eq) { fprintf(stderr, "bad parameter %s\n", tok); return -1; }
        *eq = 0;
        int i = 0;
        while (i < 10 && strcmp(k_params[i], tok) != 0) i++;
        if (i == 10) { fprintf(stderr, "unknown parameter %s\n", tok); return -1; }
        v[i] = atoi(eq + 1);
    }
    uint8_t p[40], reply[4096];
    for (int i = 0; i < 10; i++) put32(p + 4 * i, v[i]);
    int n = command(ip, PORT_INFO, CMD_PARAM_SET, p, 40, 0, reply, 5);
    if (n < 0) { fprintf(stderr, "parameter set: no reply\n"); return -1; }
    printf("parameter set: status %u\n", reply[9]);
    return reply[9] ? -1 : 0;
}

static int open_video(const char *ip, uint16_t pic_port, int have_aux, uint16_t aux_port)
{
    uint8_t payload[8] = {0};
    uint8_t reply[4096];
    put16(payload, pic_port);
    uint16_t len_field = 2;
    if (have_aux) { put16(payload + 2, aux_port); len_field = 4; }
    /*
     * proOpenVideo sends 16 bytes when the device IP is 192.168.1.1, and
     * 20 bytes (adding a u32 session value from time()) with len_field 8
     * otherwise. Match that.
     */
    int plen = 4;
    if (strcmp(ip, "192.168.1.1") != 0) {
        put32(payload + 4, (uint32_t)time(NULL));
        plen = 8;
        len_field = 8;
    }
    int n = command(ip, PORT_VIDEO, CMD_OPEN_VIDEO, payload, plen, len_field, reply, 20);
    if (n < 0) { fprintf(stderr, "open video: no reply\n"); return -1; }
    hexdump("open video reply", reply, n);
    return reply[9] == 0 ? 0 : -1;
}

static int run(int argc, char **argv)
{
    const char *ip = "192.168.1.1";
    const char *prefix = "frame";
    int want = 1, timeout_s = 15, opt, show_accel = 0, control_only = 0, stream = 0;
    g_info = stdout;
    int led = -1, exp_auto = -1, exp_abs = -1;
    const char *param_set = NULL, *dump_path = NULL;
    int no_resend = 0, progress_s = 0;
    while ((opt = getopt(argc, argv, "i:n:o:t:avSFL:e:gp:R:NP:")) != -1) {
        switch (opt) {
        case 'i': ip = optarg; break;
        case 'n': want = atoi(optarg); break;
        case 'o': prefix = optarg; break;
        case 't': timeout_s = atoi(optarg); break;
        case 'a': show_accel = 1; break;
        case 'v': g_verbose = 1; break;
        case 'S': stream = 1; want = 0; timeout_s = 1 << 30; break;
        case 'F': stream = 2; want = 0; timeout_s = 1 << 30; break;
        case 'L': led = atoi(optarg); control_only = 1; break;
        case 'e':
            if (sscanf(optarg, "%d,%d", &exp_auto, &exp_abs) != 2) { fprintf(stderr, "-e auto,abs\n"); return 2; }
            control_only = 1;
            break;
        case 'g': control_only = 1; break;
        case 'p': param_set = optarg; control_only = 1; break;
        case 'R': dump_path = optarg; break;
        case 'N': no_resend = 1; break;
        case 'P':
            progress_s = atoi(optarg);
            if (progress_s <= 0) { fprintf(stderr, "-P needs a positive number of seconds\n"); return 2; }
            break;
        default:
            fprintf(stderr,
                    "usage: %s [-i ip] [-n frames] [-o prefix] [-t seconds] [-a] [-v] [-S]\n"
                    "       -S streams MJPEG to stdout, -F framed with accelerometer (status on stderr)\n"
                    "       -R path   write every datagram sent or received to a raw dump (docs/protocol.md)\n"
                    "       -N        never re-send open video after a 2 s gap, log the gaps instead\n"
                    "       -P secs   print a progress line on stderr every N seconds\n"
                    "       %s -g                 read LED, exposure, image parameters\n"
                    "       %s -L 0..100          LED brightness (0 = off)\n"
                    "       %s -e auto,absolute   exposure\n"
                    "       %s -p name=value[,..] image parameter(s)\n",
                    argv[0], argv[0], argv[0], argv[0], argv[0]);
            return 2;
        }
    }
    if (stream) g_info = stderr;
    srand(time(NULL));
    g_seq = rand() & 0xffff;
    g_start_us = mono_us();
    if (dump_path) {
        if (dump_open(dump_path) < 0) return 1;
        /* No SA_RESTART: a signal must interrupt poll, recvfrom and write. */
        struct sigaction sa = {.sa_handler = on_stop_signal};
        sigemptyset(&sa.sa_mask);
        sigaction(SIGINT, &sa, NULL);
        sigaction(SIGTERM, &sa, NULL);
        sigaction(SIGHUP, &sa, NULL);
    }

    if (control_only) {
        int rc = 0;
        if (led >= 0) rc |= led_set(ip, led);
        if (exp_auto >= 0) rc |= exposure_set(ip, exp_auto, exp_abs);
        if (param_set) rc |= params_set(ip, param_set);
        rc |= led_get(ip) | exposure_get(ip, NULL) | params_get(ip, NULL);
        return rc ? 1 : 0;
    }

    /* 1. Device info (cmd 1 on 10005). Reply payload is 0x80 bytes. */
    uint8_t reply[4096];
    int n = command(ip, PORT_INFO, CMD_DEVINFO, NULL, 0, 0, reply, 20);
    if (n < 0) {
        if (g_stop) fprintf(stderr, "stopped by signal before the camera answered\n");
        else fprintf(stderr, "device info: no reply from %s:%d (are you on the Suear Wi-Fi?)\n", ip, PORT_INFO);
        return 1;
    }
    hexdump("device info reply", reply, n);
    /* Byte 0x7c of the info payload, bit 5, makes the app send a 2nd port. */
    int have_aux = n >= 12 + 0x7d && (reply[12 + 0x7c] >> 5 & 1);

    /* 2. Bind the picture port (ephemeral, like the app) and maybe aux port. */
    uint16_t pic_port = 0, aux_port = 0;
    int fd = bind_udp(0, &pic_port);
    if (fd < 0) return 1;
    int aux_fd = -1;
    if (have_aux && (aux_fd = bind_udp(0, &aux_port)) < 0) return 1;
    fprintf(stderr, "picture port %u%s\n", pic_port, have_aux ? " (+aux port)" : "");
    uint16_t status_port = 0;
    int status_fd = bind_udp(PORT_STATUS, &status_port);
    if (status_fd < 0)
        fprintf(stderr, "warning: can't bind status port %d, no battery info\n", PORT_STATUS);

    /* 3. Open video (cmd 4 on 10006). */
    if (open_video(ip, pic_port, have_aux, aux_port) < 0)
        fprintf(stderr, "open video reported an error; listening anyway\n");

    /* 4. Reassemble fragments into JPEGs, and watch for status on 10007. */
    uint8_t *frame = malloc(MAX_FRAME);
    uint8_t pkt[4096];
    int flen = 0, frags = 0, cur_fid = -1, last_seq = -1, saved = 0, dumped = 0;
    time_t start = time(NULL);
    struct pollfd pfd[2] = {{.fd = fd, .events = POLLIN}, {.fd = status_fd, .events = POLLIN}};

    /*
     * Gap and progress bookkeeping. idle_ms counts how long poll has been
     * quiet on both sockets (the 2 s re-send rule). last_pic_us is the last
     * picture datagram, last_frame_us the last complete frame, both in
     * elapsed_us() time. dropped counts frames that never completed,
     * including ones abandoned when the next frame id arrived first.
     */
    int idle_ms = 0, dropped = 0, in_gap = 0;
    uint64_t gap_start_us = 0, last_pic_us = elapsed_us(), last_frame_us = last_pic_us, next_progress_us = 0;
    if (progress_s) next_progress_us = (uint64_t)progress_s * 1000000u;
    /* Wake more often than 2 s when something has to react quickly. */
    int poll_ms = (dump_path || progress_s || no_resend) ? 500 : 2000;

    /* want == 0: no frame limit, run until the timeout (useful for status). */
    while ((want == 0 || saved < want) && time(NULL) - start < timeout_s && !g_stop) {
        int pr = poll(pfd, status_fd >= 0 ? 2 : 1, poll_ms);
        if (pr < 0 && errno == EINTR) continue;
        if (pr < 0) { perror("poll"); break; }
        if (progress_s && elapsed_us() >= next_progress_us) {
            fprintf(stderr, "progress: %.1fs, %d frames, %d dropped, %d status packets, %.1fs since last frame\n",
                    elapsed_us() / 1e6, saved, dropped, g_status_packets,
                    (elapsed_us() - last_frame_us) / 1e6);
            next_progress_us += (uint64_t)progress_s * 1000000u;
        }
        if (no_resend && !in_gap && elapsed_us() - last_pic_us >= 2000000u) {
            in_gap = 1;
            gap_start_us = last_pic_us;
            fprintf(stderr, "video gap started at %.3fs (noticed at %.3fs)\n", gap_start_us / 1e6,
                    elapsed_us() / 1e6);
        }
        if (pr == 0) {
            idle_ms += poll_ms;
            if (idle_ms >= 2000) {
                idle_ms = 0;
                if (no_resend) continue; /* -N: keepalive test, stay quiet on the wire */
                fprintf(stderr, "no video for 2s, re-sending open video\n");
                open_video(ip, pic_port, have_aux, aux_port);
            }
            continue;
        }
        idle_ms = 0;
        if (status_fd >= 0 && (pfd[1].revents & POLLIN))
            handle_status(status_fd);
        if (!(pfd[0].revents & POLLIN))
            continue;
        int r = recvfrom(fd, pkt, sizeof pkt, 0, NULL, NULL);
        if (r < 0 && errno == EINTR) continue;
        if (r < 0) { perror("recvfrom"); break; }
        dump_record(CH_PICTURE, DIR_RECV, pkt, r);
        last_pic_us = elapsed_us();
        if (in_gap) {
            in_gap = 0;
            fprintf(stderr, "video gap ended at %.3fs, lasted %.3fs\n", last_pic_us / 1e6,
                    (last_pic_us - gap_start_us) / 1e6);
        }
        if (dumped < 3) { hexdump("video packet head", pkt, r < 48 ? r : 48); dumped++; }
        static int last_flags = -1;
        if (g_verbose && r >= 16 && pkt[5] != last_flags) {
            fprintf(stderr, "video flags byte 5: 0x%02x -> 0x%02x\n", last_flags & 0xff, pkt[5]);
            last_flags = pkt[5];
        }
        if (show_accel && r >= 16 && pkt[3] && (pkt[5] & 1))
            print_accel(get32(pkt + 6));
        if (r < 16) continue;
        int type = pkt[0];
        int hdr = type == 1 ? 16 : type == 6 ? 28 : -1;
        if (hdr < 0 || r < hdr) continue; /* 2 = ?, 5 = pcm audio */
        int seq = pkt[1], fid = pkt[2], last = pkt[3], count = pkt[4];

        if (fid != cur_fid || (uint8_t)(last_seq + 1) != seq) {
            /* New frame, or a gap. Start over only on a frame's first piece. */
            if (fid != cur_fid && frags > 0) dropped++; /* previous frame never got its last fragment */
            flen = 0;
            frags = 0;
            cur_fid = fid;
        }
        last_seq = seq;
        if (flen + r - hdr > MAX_FRAME) { flen = 0; frags = 0; continue; }
        memcpy(frame + flen, pkt + hdr, r - hdr);
        flen += r - hdr;
        frags++;

        if (last) {
            int w = (int16_t)get16(pkt + 12), h = (int16_t)get16(pkt + 14);
            if (frags == count && flen > 4 && frame[0] == 0xFF && frame[1] == 0xD8) {
                char name[512];
                snprintf(name, sizeof name, "%s_%03d.jpg", prefix, saved);
                if (stream) {
                    /*
                     * -S: MJPEG on stdout (concatenated JPEGs, e.g. for ffplay -f mjpeg -).
                     * -F: each JPEG is preceded by a 16-byte header:
                     *   "SUEF", u32 JPEG length, u32 raw accelerometer word from the
                     *   last fragment (see print_accel), u8 flags (bit 0 = accel
                     *   valid), 3 zero bytes. All little-endian.
                     */
                    if (stream == 2) {
                        uint8_t fh[16] = {'S', 'U', 'E', 'F'};
                        put32(fh + 4, flen);
                        put32(fh + 8, get32(pkt + 6));
                        fh[12] = pkt[5] & 1;
                        if (fwrite(fh, 1, sizeof fh, stdout) != sizeof fh)
                            break;
                    }
                    if (fwrite(frame, 1, flen, stdout) != (size_t)flen || fflush(stdout) != 0)
                        break; /* viewer closed */
                    saved++;
                } else {
                    FILE *f = fopen(name, "wb");
                    if (!f) { perror(name); break; }
                    fwrite(frame, 1, flen, f);
                    fclose(f);
                    fprintf(stderr, "saved %s: %d bytes, %d fragments, %dx%d, type %d\n",
                            name, flen, frags, w, h, type);
                    saved++;
                }
                last_frame_us = elapsed_us();
            } else {
                dropped++;
                fprintf(stderr, "dropped frame %d: %d/%d fragments, starts %02x %02x\n",
                        fid, frags, count, flen ? frame[0] : 0, flen > 1 ? frame[1] : 0);
            }
            flen = 0;
            frags = 0;
            cur_fid = -1;
        }
    }
    free(frame);
    close(fd);
    if (aux_fd >= 0) close(aux_fd);
    if (status_fd >= 0) close(status_fd);
    if (g_stop) fprintf(stderr, "stopped by signal\n");
    fprintf(stderr, "%d frame(s) saved\n", saved);
    return saved ? 0 : 1;
}

int main(int argc, char **argv)
{
    int rc = run(argc, argv);
    if (dump_close() < 0) return 1; /* a capture with write errors is a failure */
    return rc;
}
