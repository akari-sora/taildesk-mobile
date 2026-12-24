/* udprelay UDP_PORT TCP_PORT   (on the phone) UDP packets of one client <-> length-prefixed over TCP to 127.0.0.1 (adb reverse) */
#include <arpa/inet.h>
#include <netinet/tcp.h>
#include <poll.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <unistd.h>
static int readn(int s, unsigned char *b, int n) { int g = 0; while (g < n) { int r = read(s, b + g, n - g); if (r <= 0) return 0; g += r; } return 1; }
int main(int c, char **v) {
    int u = socket(AF_INET, SOCK_DGRAM, 0), t = socket(AF_INET, SOCK_STREAM, 0), on = 1, big = 4 << 20;
    struct sockaddr_in a = {.sin_family = AF_INET, .sin_port = htons(atoi(v[1]))}, d = {.sin_family = AF_INET, .sin_port = htons(atoi(v[2]))}, peer;
    socklen_t pl = sizeof peer; int have = 0;
    inet_pton(AF_INET, "127.0.0.1", &d.sin_addr);
    setsockopt(u, SOL_SOCKET, SO_RCVBUF, &big, sizeof big); setsockopt(u, SOL_SOCKET, SO_SNDBUF, &big, sizeof big);
    if (bind(u, (void *)&a, sizeof a)) { perror("bind"); return 1; }
    if (connect(t, (void *)&d, sizeof d)) { perror("connect"); return 1; }
    setsockopt(t, IPPROTO_TCP, TCP_NODELAY, &on, sizeof on);
    static unsigned char b[70000]; struct pollfd p[2] = {{u, POLLIN, 0}, {t, POLLIN, 0}};
    printf("ready\n"); fflush(stdout);
    for (;;) {
        poll(p, 2, -1);
        if (p[0].revents) { pl = sizeof peer; int n = recvfrom(u, b + 2, 65000, 0, (void *)&peer, &pl);
            if (n > 0) { have = 1; b[0] = n >> 8; b[1] = n; if (write(t, b, n + 2) != n + 2) return 2; } }
        if (p[1].revents) { if (!readn(t, b, 2)) return 3; int n = b[0] << 8 | b[1]; if (!readn(t, b, n)) return 3; if (have) sendto(u, b, n, 0, (void *)&peer, pl); }
    }
}
