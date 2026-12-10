/*
 * suear_snap: grab JPEG frames from a Suear Wi-Fi ear endoscope.
 *
 * Protocol recovered from libWifiCamera.so in com.i4season.bkCamera 1.1.132
 * (see docs/protocol.md). Builds on Linux and Android (NDK).
 *
 * Usage: suear_snap [-i 192.168.1.1] [-n frames] [-o prefix] [-t seconds]
 */
#include <arpa/inet.h>
#include <errno.h>
#include <netinet/in.h>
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
#define MAX_FRAME (2 * 1024 * 1024)

static uint16_t g_seq;

static void put16(uint8_t *p, uint16_t v) { p[0] = v & 0xff; p[1] = v >> 8; }
static void put32(uint8_t *p, uint32_t v) { put16(p, v & 0xffff); put16(p + 2, v >> 16); }
static uint16_t get16(const uint8_t *p) { return p[0] | (p[1] << 8); }
static uint32_t get32(const uint8_t *p) { return get16(p) | ((uint32_t)get16(p + 2) << 16); }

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

    for (int i = 0; i < tries; i++) {
        if (sendto(fd, req, req_len, 0, (struct sockaddr *)&to, sizeof to) < 0) {
            perror("sendto");
            break;
        }
        int n = recvfrom(fd, reply, 4096, 0, NULL, NULL);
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

int main(int argc, char **argv)
{
    const char *ip = "192.168.1.1";
    const char *prefix = "frame";
    int want = 1, timeout_s = 15, opt;
    while ((opt = getopt(argc, argv, "i:n:o:t:")) != -1) {
        switch (opt) {
        case 'i': ip = optarg; break;
        case 'n': want = atoi(optarg); break;
        case 'o': prefix = optarg; break;
        case 't': timeout_s = atoi(optarg); break;
        default:
            fprintf(stderr, "usage: %s [-i ip] [-n frames] [-o prefix] [-t seconds]\n", argv[0]);
            return 2;
        }
    }
    srand(time(NULL));
    g_seq = rand() & 0xffff;

    /* 1. Device info (cmd 1 on 10005). Reply payload is 0x80 bytes. */
    uint8_t reply[4096];
    int n = command(ip, PORT_INFO, CMD_DEVINFO, NULL, 0, 0, reply, 20);
    if (n < 0) {
        fprintf(stderr, "device info: no reply from %s:%d (are you on the Suear Wi-Fi?)\n", ip, PORT_INFO);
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

    /* 3. Open video (cmd 4 on 10006). */
    if (open_video(ip, pic_port, have_aux, aux_port) < 0)
        fprintf(stderr, "open video reported an error; listening anyway\n");

    /* 4. Reassemble fragments into JPEGs. */
    struct timeval tv = {.tv_sec = 2, .tv_usec = 0};
    setsockopt(fd, SOL_SOCKET, SO_RCVTIMEO, &tv, sizeof tv);
    uint8_t *frame = malloc(MAX_FRAME);
    uint8_t pkt[4096];
    int flen = 0, frags = 0, cur_fid = -1, last_seq = -1, saved = 0, dumped = 0;
    time_t start = time(NULL);

    while (saved < want && time(NULL) - start < timeout_s) {
        int r = recvfrom(fd, pkt, sizeof pkt, 0, NULL, NULL);
        if (r < 0) {
            if (errno == EAGAIN || errno == EWOULDBLOCK) {
                fprintf(stderr, "no video for 2s, re-sending open video\n");
                open_video(ip, pic_port, have_aux, aux_port);
                continue;
            }
            perror("recvfrom");
            break;
        }
        if (dumped < 3) { hexdump("video packet head", pkt, r < 48 ? r : 48); dumped++; }
        if (r < 16) continue;
        int type = pkt[0];
        int hdr = type == 1 ? 16 : type == 6 ? 28 : -1;
        if (hdr < 0 || r < hdr) continue; /* 2 = ?, 5 = pcm audio */
        int seq = pkt[1], fid = pkt[2], last = pkt[3], count = pkt[4];

        if (fid != cur_fid || (uint8_t)(last_seq + 1) != seq) {
            /* New frame, or a gap. Start over only on a frame's first piece. */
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
                FILE *f = fopen(name, "wb");
                if (!f) { perror(name); break; }
                fwrite(frame, 1, flen, f);
                fclose(f);
                fprintf(stderr, "saved %s: %d bytes, %d fragments, %dx%d, type %d\n",
                        name, flen, frags, w, h, type);
                saved++;
            } else {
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
    fprintf(stderr, "%d frame(s) saved\n", saved);
    return saved ? 0 : 1;
}
