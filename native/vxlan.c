/* Foreground Linux TAP <-> single-peer IPv4 VXLAN bridge. */
#define _GNU_SOURCE
#include <arpa/inet.h>
#include <errno.h>
#include <fcntl.h>
#include <net/if.h>
#include <net/if_arp.h>
#include <linux/if_tun.h>
#include <poll.h>
#include <signal.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/prctl.h>
#include <sys/signalfd.h>
#include <sys/socket.h>
#include <unistd.h>

enum { VX = 8, ETH = 14, TAGS = 8, MAX_UDP = 65507 };
struct config {
    const char *tap, *wg;
    struct in_addr local;
    struct sockaddr_in peer;
    unsigned vni, mtu;
    unsigned char mac[6];
};

static int number(const char *s, unsigned max, unsigned *out)
{
    unsigned n = 0;
    if (!*s) return 0;
    for (; *s; ++s) {
        if (*s < '0' || *s > '9') return 0;
        unsigned d = (unsigned)(*s - '0');
        if (n > (max - d) / 10) return 0;
        n = n * 10 + d;
    }
    *out = n;
    return 1;
}

static int hex(char c)
{
    if (c >= '0' && c <= '9') return c - '0';
    if (c >= 'a' && c <= 'f') return c - 'a' + 10;
    if (c >= 'A' && c <= 'F') return c - 'A' + 10;
    return -1;
}

static int mac_address(const char *s, unsigned char mac[6])
{
    if (strlen(s) != 17) return 0;
    unsigned any = 0;
    for (int i = 0; i < 6; ++i) {
        int a = hex(s[3*i]), b = hex(s[3*i+1]);
        if (a < 0 || b < 0 || (i < 5 && s[3*i+2] != ':')) return 0;
        mac[i] = (unsigned char)((a << 4) | b);
        any |= mac[i];
    }
    return any && !(mac[0] & 1);
}

static int ifname(const char *s)
{
    return *s && strlen(s) < IFNAMSIZ && !strpbrk(s, "/:% \t\r\n");
}

static int address(const char *s, struct in_addr *a)
{
    if (inet_pton(AF_INET, s, a) != 1) return 0;
    uint32_t ip = ntohl(a->s_addr);
    return ip && ip < 0xe0000000U;
}

static int parse(char **av, struct config *c)
{
    unsigned port;
    c->tap = av[1];
    c->wg = av[2];
    c->peer.sin_family = AF_INET;
    if (!ifname(c->tap) || !ifname(c->wg) || !strcmp(c->tap, c->wg) ||
        !address(av[3], &c->local) || !address(av[4], &c->peer.sin_addr) ||
        c->local.s_addr == c->peer.sin_addr.s_addr ||
        !number(av[5], 0xffffff, &c->vni) ||
        !number(av[6], 65535, &port) || !port ||
        !number(av[7], MAX_UDP - VX - ETH - TAGS, &c->mtu) || c->mtu < 68 ||
        !mac_address(av[8], c->mac)) return 0;
    c->peer.sin_port = htons((uint16_t)port);
    return 1;
}

static void header(unsigned char *p, unsigned vni)
{
    memset(p, 0, VX);
    p[0] = 8;
    p[4] = (unsigned char)(vni >> 16);
    p[5] = (unsigned char)(vni >> 8);
    p[6] = (unsigned char)vni;
}

/* RFC 7348 reserved bits are zero on transmit and ignored on receive. */
static int accepts(const unsigned char *p, size_t n, size_t limit,
                   const struct sockaddr_in *from, const struct config *c)
{
    if (n < VX + ETH || n > limit || from->sin_family != AF_INET ||
        from->sin_addr.s_addr != c->peer.sin_addr.s_addr) return 0;
    unsigned id = ((unsigned)p[4] << 16) | ((unsigned)p[5] << 8) | p[6];
    return (p[0] & 8) && id == c->vni;
}

static int selftest(void)
{
    struct config c = { .vni = 0x123456 };
    c.peer.sin_family = AF_INET;
    c.peer.sin_addr.s_addr = htonl(0xc0000201U);
    c.peer.sin_port = htons(4789);
    struct sockaddr_in from = c.peer;
    from.sin_port = htons(54321);
    unsigned char pkt[VX + ETH] = {0};
    const unsigned char expected[VX] = {8, 0, 0, 0, 0x12, 0x34, 0x56, 0};
    pkt[VX] = 0xaa;
    header(pkt, c.vni);
    size_t n = sizeof(pkt);
    if (memcmp(pkt, expected, VX) || pkt[VX] != 0xaa ||
        !accepts(pkt, n, n, &from, &c) || accepts(pkt, n-1, n, &from, &c) ||
        accepts(pkt, n, n-1, &from, &c)) return 0;
    from.sin_addr.s_addr ^= htonl(1);
    if (accepts(pkt, n, n, &from, &c)) return 0;
    from.sin_addr = c.peer.sin_addr;
    pkt[5] ^= 1;
    if (accepts(pkt, n, n, &from, &c)) return 0;
    pkt[5] ^= 1;
    pkt[0] = 0;
    return !accepts(pkt, n, n, &from, &c);
}

static int termination_fd(void)
{
    sigset_t mask;
    sigemptyset(&mask);
    sigaddset(&mask, SIGTERM);
    sigaddset(&mask, SIGINT);
    sigaddset(&mask, SIGHUP);
    sigaddset(&mask, SIGQUIT);
    if (sigprocmask(SIG_BLOCK, &mask, NULL) < 0) return -1;
    pid_t parent = getppid();
    if (prctl(PR_SET_PDEATHSIG, SIGTERM) < 0) return -1;
    if (getppid() != parent && raise(SIGTERM) != 0) return -1;
    return signalfd(-1, &mask, SFD_NONBLOCK | SFD_CLOEXEC);
}

static int configure_tap(int tap, int sock, const struct config *c)
{
    struct ifreq req = {0};
    strcpy(req.ifr_name, c->tap);
    req.ifr_flags = IFF_TAP | IFF_NO_PI | IFF_TUN_EXCL;
    if (ioctl(tap, TUNSETIFF, &req) < 0) return -1;
    req.ifr_mtu = (int)c->mtu;
    if (ioctl(sock, SIOCSIFMTU, &req) < 0) return -1;
    memset(&req.ifr_hwaddr, 0, sizeof(req.ifr_hwaddr));
    req.ifr_hwaddr.sa_family = ARPHRD_ETHER;
    memcpy(req.ifr_hwaddr.sa_data, c->mac, 6);
    if (ioctl(sock, SIOCSIFHWADDR, &req) < 0 ||
        ioctl(sock, SIOCGIFFLAGS, &req) < 0) return -1;
    req.ifr_flags |= IFF_UP;
    return ioctl(sock, SIOCSIFFLAGS, &req);
}

/* UDP path errors may be asynchronous. Lose a datagram, keep the bridge. */
static int path_error(int e)
{
    return e == ENOBUFS || e == EMSGSIZE || e == ECONNREFUSED ||
           e == EHOSTUNREACH || e == ENETUNREACH || e == ENETDOWN ||
           e == EHOSTDOWN;
}

static int retry(int e)
{
    return e == EAGAIN || e == EWOULDBLOCK || e == EINTR;
}

static int forward(int tap, int udp, int stop, const struct config *c)
{
    unsigned char out[MAX_UDP + 1], in[MAX_UDP];
    size_t outlen = 0, inlen = 0;
    const size_t tx_limit = VX + ETH + TAGS + c->mtu;
    /* The LAN bridge can send full Ethernet frames even with a smaller TAP MTU. */
    const size_t rx_limit = VX + ETH + TAGS + (c->mtu < 1500 ? 1500 : c->mtu);
    header(out, c->vni);
    for (;;) {
        /* One pending frame in each direction bounds memory under backpressure. */
        struct pollfd fds[] = {
            {stop, POLLIN, 0},
            {tap, (!outlen ? POLLIN : 0) | (inlen ? POLLOUT : 0), 0},
            {udp, (!inlen ? POLLIN : 0) | (outlen ? POLLOUT : 0), 0}
        };
        if (poll(fds, 3, -1) < 0) {
            if (errno == EINTR) continue;
            return -1;
        }
        if (fds[0].revents & POLLIN) return 0;
        if (fds[0].revents || (fds[1].revents & (POLLHUP | POLLERR | POLLNVAL)) ||
            (fds[2].revents & (POLLHUP | POLLNVAL))) {
            errno = EIO;
            return -1;
        }
        if (fds[2].revents & POLLERR) {
            int e = 0;
            socklen_t len = sizeof(e);
            if (getsockopt(udp, SOL_SOCKET, SO_ERROR, &e, &len) < 0) return -1;
            if (e && !path_error(e)) { errno = e; return -1; }
        }
        if (fds[1].revents & POLLIN) {
            /* Extra byte detects truncation even though TAP lacks MSG_TRUNC. */
            ssize_t n = read(tap, out + VX, tx_limit - VX + 1);
            if (n < 0 && !retry(errno)) return -1;
            if (n == 0) { errno = ENODEV; return -1; }
            if (n >= ETH && (size_t)n <= tx_limit - VX) outlen = VX + (size_t)n;
        }
        if (fds[2].revents & POLLOUT) {
            ssize_t n = sendto(udp, out, outlen, 0,
                               (const struct sockaddr *)&c->peer, sizeof(c->peer));
            if (n < 0 && !retry(errno) && !path_error(errno)) return -1;
            if (n >= 0 && (size_t)n != outlen) { errno = EIO; return -1; }
            if (n >= 0 || !retry(errno)) outlen = 0;
        }
        if (fds[2].revents & POLLIN) {
            struct sockaddr_in from = {0};
            socklen_t len = sizeof(from);
            ssize_t n = recvfrom(udp, in, rx_limit, MSG_TRUNC,
                                 (struct sockaddr *)&from, &len);
            if (n < 0 && !retry(errno) && !path_error(errno)) return -1;
            if (n >= 0 && len == sizeof(from) &&
                accepts(in, (size_t)n, rx_limit, &from, c)) inlen = (size_t)n - VX;
        }
        if (fds[1].revents & POLLOUT) {
            ssize_t n = write(tap, in + VX, inlen);
            if (n < 0 && !retry(errno) && errno != ENOBUFS) return -1;
            if (n >= 0 && (size_t)n != inlen) { errno = EIO; return -1; }
            if (n >= 0 || !retry(errno)) inlen = 0;
        }
    }
}

int main(int argc, char **argv)
{
    if (argc == 2 && !strcmp(argv[1], "--selftest")) {
        if (selftest()) { puts("OK"); return 0; }
        fputs("selftest failed\n", stderr);
        return 1;
    }
    struct config c = {0};
    if (argc != 9 || !parse(argv, &c)) {
        fputs("Usage: vxlan TAPNAME WGNAME LOCAL_IPV4 PEER_IPV4 VNI PORT MTU MAC\n", stderr);
        return 2;
    }

    int stop = -1, udp = -1, tap = -1, status = 1;
    const char *stage = "signal setup";
    stop = termination_fd();
    if (stop < 0) goto done;
    stage = "UDP socket";
    udp = socket(AF_INET, SOCK_DGRAM | SOCK_NONBLOCK | SOCK_CLOEXEC, 0);
    if (udp < 0) goto done;
    /* Permit IPv4 fragmentation when encapsulation exceeds the WG path MTU. */
    int pmtu = IP_PMTUDISC_DONT;
    stage = "UDP fragmentation";
    if (setsockopt(udp, IPPROTO_IP, IP_MTU_DISCOVER, &pmtu, sizeof(pmtu)) < 0)
        goto done;
    stage = "bind WG device";
    if (setsockopt(udp, SOL_SOCKET, SO_BINDTODEVICE, c.wg,
                   (socklen_t)strlen(c.wg) + 1) < 0) goto done;
    struct sockaddr_in local = {
        .sin_family = AF_INET, .sin_addr = c.local, .sin_port = c.peer.sin_port
    };
    stage = "bind local UDP";
    if (bind(udp, (struct sockaddr *)&local, sizeof(local)) < 0) goto done;
    stage = "open tun";
    int flags = O_RDWR | O_NONBLOCK | O_CLOEXEC;
    tap = open("/dev/tun", flags);
    if (tap < 0 && errno == ENOENT) tap = open("/dev/net/tun", flags);
    if (tap < 0) goto done;
    stage = "configure TAP";
    if (configure_tap(tap, udp, &c) < 0) goto done;
    stage = "write READY";
    ssize_t n;
    do { n = write(STDOUT_FILENO, "READY\n", 6); } while (n < 0 && errno == EINTR);
    if (n != 6) { if (n >= 0) errno = EIO; goto done; }
    stage = "forward";
    if (forward(tap, udp, stop, &c) == 0) status = 0;
done:
    if (status) perror(stage);
    if (tap >= 0) close(tap); /* Last fd removes this nonpersistent TAP. */
    if (udp >= 0) close(udp);
    if (stop >= 0) close(stop);
    return status;
}
