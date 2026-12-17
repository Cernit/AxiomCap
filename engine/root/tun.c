// Short-lived helper. Only the app holds the non-persistent TUN after sendmsg.
#define _GNU_SOURCE
#include <fcntl.h>
#include <linux/if.h>
#include <linux/if_tun.h>
#include <stddef.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/socket.h>
#include <sys/un.h>
#include <unistd.h>

int main(int argc, char **argv) {
    if (argc != 4 || getuid() != 0) return 1;
    char *end;
    long uid = strtol(argv[1], &end, 10);
    if (*end || uid <= 0 || uid > 0x7fffffff) return 1;
    const char *name = argv[2], *iface = argv[3];
    struct sockaddr_un addr = {.sun_family = AF_UNIX};
    size_t len = strlen(name);
    if (!len || len >= sizeof(addr.sun_path) ||
        strncmp(iface, "acudp", 5) || strlen(iface) >= IFNAMSIZ) return 1;
    memcpy(addr.sun_path + 1, name, len);
    int sock = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
    if (sock < 0 || connect(sock, (struct sockaddr *)&addr,
                           offsetof(struct sockaddr_un, sun_path) + 1 + len)) return 1;
    struct ucred peer;
    socklen_t size = sizeof(peer);
    if (getsockopt(sock, SOL_SOCKET, SO_PEERCRED, &peer, &size) ||
        size != sizeof(peer) || peer.uid != (uid_t)uid) return 1;

    int tun = open("/dev/tun", O_RDWR | O_NONBLOCK | O_CLOEXEC);
    if (tun < 0) tun = open("/dev/net/tun", O_RDWR | O_NONBLOCK | O_CLOEXEC);
    struct ifreq req = {.ifr_flags = IFF_TUN | IFF_NO_PI | IFF_TUN_EXCL};
    strlcpy(req.ifr_name, iface, sizeof(req.ifr_name));
    if (tun < 0 || ioctl(tun, TUNSETIFF, &req)) return 1;

    char data = 'T';
    struct iovec iov = {.iov_base = &data, .iov_len = 1};
    union { struct cmsghdr header; char buf[CMSG_SPACE(sizeof(tun))]; } control = {0};
    struct msghdr msg = {.msg_iov = &iov, .msg_iovlen = 1,
                         .msg_control = control.buf, .msg_controllen = sizeof(control.buf)};
    struct cmsghdr *cmsg = CMSG_FIRSTHDR(&msg);
    cmsg->cmsg_level = SOL_SOCKET;
    cmsg->cmsg_type = SCM_RIGHTS;
    cmsg->cmsg_len = CMSG_LEN(sizeof(tun));
    memcpy(CMSG_DATA(cmsg), &tun, sizeof(tun));
    return sendmsg(sock, &msg, MSG_NOSIGNAL) == 1 ? 0 : 1;
}
