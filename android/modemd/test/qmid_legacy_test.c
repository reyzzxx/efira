/*
 * qmid_legacy_test.c: the QMI helper's own modem layer (efira-qmid.c, not the fake of qmid_test.c) on a 4.x kernel that
 * has no QRTR: the socket falls back to the older IPC router (AF_MSM_IPC), a service is found by the router's lookup
 * ioctl and a message goes to a node and a port in the router's address. Also that a phone with QRTR keeps using it and
 * that only a missing QRTR, not any refusal, makes the helper change over. Runs on the computer:
 *   cc -Wall -I android/modemd/test/host -o /tmp/qmid_legacy_test android/modemd/test/qmid_legacy_test.c && /tmp/qmid_legacy_test
 */
#define _GNU_SOURCE
#include <assert.h>
#include <errno.h>
#include <poll.h>
#include <signal.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/socket.h>
#include <sys/types.h>
#include <sys/un.h>
#include <time.h>
#include <unistd.h>
#include <linux/qrtr.h>
#ifndef SOCK_CLOEXEC
#define SOCK_CLOEXEC 0
#endif

/* The helper's socket calls go to the test's fakes. */
static int made_up_socket(int family, int type, int protocol);
static int made_up_ioctl(int fd, unsigned long request, void *argument);
static ssize_t made_up_sendto(int fd, const void *bytes, size_t n, int flags, const struct sockaddr *to, socklen_t size);
#define socket made_up_socket
#define ioctl made_up_ioctl
#define sendto made_up_sendto
#define main helper_main
#include "../efira-qmid.c"
#undef socket
#undef ioctl
#undef sendto
#undef main

/* The kernel's side of the router lookup: the servers it lists for a service, and the request it was given. */
static struct { uint32_t node, port, service, instance; } router_lists[8];
static int listed_n;
static uint32_t asked_service;
static unsigned long asked_request;
static int qrtr_errno; /* 0: QRTR sockets open; else the error they give */
static int families[16], made;
static struct sockaddr_msm sent_to;
static socklen_t sent_size;
static int sent_family;

static int made_up_socket(int family, int type, int protocol) {
    assert((type & SOCK_DGRAM) && protocol == 0);
    families[made++] = family;
    if (family == AF_QIPCRTR && qrtr_errno) {
        errno = qrtr_errno;
        return -1;
    }
    assert(family == AF_QIPCRTR || family == AF_MSM_IPC);
    return 100 + made;
}

static int made_up_ioctl(int fd, unsigned long request, void *argument) {
    (void)fd;
    asked_request = request;
    struct { uint32_t service, instance; int room, found; uint32_t mask; struct { uint32_t node, port, service, instance; } srv[8]; } *a = argument;
    asked_service = a->service;
    a->found = listed_n;
    for (int i = 0; i < listed_n && i < a->room; i++) {
        a->srv[i].node = router_lists[i].node;
        a->srv[i].port = router_lists[i].port;
        a->srv[i].service = router_lists[i].service;
        a->srv[i].instance = router_lists[i].instance;
    }
    return 0;
}

static ssize_t made_up_sendto(int fd, const void *bytes, size_t n, int flags, const struct sockaddr *to, socklen_t size) {
    (void)fd, (void)bytes, (void)flags;
    sent_family = to->sa_family;
    sent_size = size;
    memset(&sent_to, 0, sizeof sent_to);
    memcpy(&sent_to, to, size < sizeof sent_to ? size : sizeof sent_to);
    return (ssize_t)n;
}

static void router_has(int n, uint32_t node, uint32_t port, uint32_t instance) {
    router_lists[n].node = node;
    router_lists[n].port = port;
    router_lists[n].service = NAS;
    router_lists[n].instance = instance;
    listed_n = n + 1;
}

int main(void) {
    struct sockaddr_qrtr where;

    /* A phone with QRTR keeps it, and so does one that refuses QRTR for any other reason than not having it. */
    int fd = modem_socket();
    assert(fd > 0 && !legacy && families[0] == AF_QIPCRTR && made == 1);
    modem_close(fd);
    qrtr_errno = EPERM;
    assert(modem_socket() < 0 && !legacy && made == 2 && errno == EPERM);

    /* A kernel without QRTR: the router's socket instead, for this and every socket after (QRTR is not asked again). */
    qrtr_errno = EAFNOSUPPORT;
    fd = modem_socket();
    assert(fd > 0 && legacy && families[2] == AF_QIPCRTR && families[3] == AF_MSM_IPC && made == 4);
    modem_close(fd);
    qrtr_errno = 0;
    fd = modem_socket();
    assert(fd > 0 && families[4] == AF_MSM_IPC && made == 5);
    modem_close(fd);

    /* The kernel's own layout: the router's address is 20 bytes. */
    assert(sizeof(struct sockaddr_msm) == 20 && offsetof(struct sockaddr_msm, id) == 4);

    /* The phone's own modem (an instance below 0x100) wins over another modem's, wherever it is listed. */
    router_has(0, 0, 90, 0x101);
    router_has(1, 0, 64, 0x1);
    memset(&where, 0xff, sizeof where);
    assert(find_service(NAS, &where) && asked_service == NAS);
    assert(asked_request == _IOWR(0xC3, 2, uint32_t[5]));
    assert(where.sq_family == AF_QIPCRTR && where.sq_node == 0 && where.sq_port == 64);

    /* Without one of its own, the first listed. */
    listed_n = 0;
    router_has(0, 5, 2, 0x801);
    router_has(1, 5, 9, 0x901);
    assert(find_service(NAS, &where) && where.sq_node == 5 && where.sq_port == 2);

    /* A server without a port is no server; nothing listed is none. */
    listed_n = 0;
    router_has(0, 0, 0, 0x1);
    assert(!find_service(NAS, &where));
    listed_n = 0;
    assert(!find_service(NAS, &where));

    /* A message goes to the node and port found, in the router's address (MSM_IPC_ADDR_ID: a node and a port). */
    where.sq_node = 0;
    where.sq_port = 64;
    uint8_t message[HEADER] = { 0 };
    assert(modem_send(7, message, sizeof message, &where) == (ssize_t)sizeof message);
    assert(sent_family == AF_MSM_IPC && sent_size == sizeof(struct sockaddr_msm));
    assert(sent_to.id.type == MSM_IPC_ADDR_ID && sent_to.id.node == 0 && sent_to.id.port == 64);

    /* The helper itself has no own address on the router: nothing to read, nothing asked. */
    struct sockaddr_qrtr self;
    memset(&self, 0xff, sizeof self);
    assert(modem_self(7, &self) == 0 && self.sq_node == 0 && self.sq_port == 0);

    puts("qmid_legacy_test: ok");
    return 0;
}
