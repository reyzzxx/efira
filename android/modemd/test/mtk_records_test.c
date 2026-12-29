/*
 * mtk_records_test.c: the records the MediaTek helper keeps for the app's next question (efira-mtkd.c, "records"): the
 * rank among many CQI reports, and each SIM's own engineering message. Runs on the computer:
 *   cc -w -D_GNU_SOURCE -I android/modemd/test/host -o /tmp/mtk_records_test android/modemd/test/mtk_records_test.c -ldl -lutil -lpthread && /tmp/mtk_records_test
 */
#include <sys/socket.h>
#include <sys/xattr.h>
#ifdef __APPLE__
/* macOS getxattr takes two more arguments than Linux's. */
#define getxattr(path, name, value, size) getxattr(path, name, value, size, 0, 0)
#define SOCK_CLOEXEC 0
#define SO_PEERCRED 0
struct ucred { int pid, uid, gid; };
#define accept4(a, b, c, d) accept(a, b, c)
#endif
#define main helper_main
#include "../efira-mtkd.c"
#undef main

static int failures;
static void check(int ok, const char *what) { printf("%s %s\n", ok ? "ok  " : "FAIL", what); if (!ok) failures++; }

/* An L1 record (type 0x11) of a stack, with [mark] in its body. */
static void l1(uint16_t code, int stack, uint8_t mark) {
    uint8_t p[40] = {0x11, sizeof p};
    p[4] = (uint8_t)(stack << 4);
    wr16le(p + 6, code);
    p[20] = mark;
    on_record_kept(p, sizeof p);
}

/* An engineering message (type 0x13) of a stack. */
static void message(uint16_t number, int stack, uint8_t mark) {
    uint8_t p[100] = {0x13, sizeof p};
    p[4] = (uint8_t)(stack << 4);
    wr32le(p + 20, number);
    p[60] = mark;
    on_record_kept(p, sizeof p);
}

/* How many records of the answer to [line] have [mark] at byte [at]. */
static int told(const char *line, int at, uint8_t mark) {
    Out o = {0};
    char hex[3];
    int n = 0;
    snprintf(hex, sizeof hex, "%02x", mark);
    records_json(&o, line, mono_ms(), 0, 0);
    for (const char *p = o.p; (p = strstr(p, "\"hex\":\"")) != NULL; ) {
        p += 7;
        if (!strncmp(p + 2 * at, hex, 2)) n++;
    }
    free(o.p);
    return n;
}

static void forget(void) {
    for (int i = 0; i < rec_count; i++) {
        free(recs[i].data);
        for (int k = 0; k < HIST_MAX; k++) free(recs[i].hist[k]);
    }
    rec_count = 0;
    memset(recs, 0, sizeof recs);
}

int main(void) {
    const char *reports = "{\"cmd\":\"records\",\"codes\":[28691]}"; /* 0x7013 */
    /* Three carriers' CQIs in one second, after a rank. */
    l1(0x7013, 1, 0xEE);
    for (int k = 0; k < 75; k++) l1(0x7013, 1, 0x11);
    check(told(reports, 20, 0xEE) == 1, "the rank is still among the reports after a second of CQIs");
    check(told(reports, 20, 0x11) == 75, "and so are they");

    /* The other SIM's reports take none of these places. */
    forget();
    l1(0x7001, 1, 0xA1);
    for (int k = 0; k < 40; k++) l1(0x7001, 2, 0xB2);
    const char *serving = "{\"cmd\":\"records\",\"codes\":[28673]}"; /* 0x7001 */
    check(told(serving, 20, 0xA1) == 1, "a SIM's measurement stays beside the other SIM's");
    check(told(serving, 20, 0xB2) == 16, "sixteen of a stack");

    /* Both SIMs register between two questions. */
    forget();
    message(763, 1, 0xA1);
    message(763, 2, 0xB2);
    const char *em = "{\"cmd\":\"records\",\"codes\":[763]}";
    check(told(em, 60, 0xA1) == 1 && told(em, 60, 0xB2) == 1, "one engineering message each");
    message(763, 1, 0xC3);
    check(told(em, 60, 0xA1) == 0 && told(em, 60, 0xC3) == 1 && told(em, 60, 0xB2) == 1, "the last of each");
    forget();
    printf(failures ? "%d failed\n" : "all ok\n", failures);
    return failures != 0;
}
