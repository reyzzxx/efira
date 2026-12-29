/*
 * sdm_read_test.c: a damaged stretch in a Samsung .sdm log (read/efira-sdmread.c, read_parts): the records behind it are
 * read, however long it is. Runs on the computer:
 *   cc -w -D_GNU_SOURCE -I android/modemd/test/host -o /tmp/sdm_read_test android/modemd/test/sdm_read_test.c -lm && /tmp/sdm_read_test
 */
#define SDM_READ_TEST
#include "../read/efira-sdmread.c"

static int failures;
static long frames_seen, last_time;

static void seen(const uint8_t *frame, int n, long long wall, long long offset) {
    frames_seen++;
    last_time = (long)(frame[11] | frame[12] << 8 | frame[13] << 16);
}

/* Record [number]: 17 bytes of head and [payload] more. */
static void write_record(FILE *f, long number, int payload) {
    uint8_t r[2 + 17 + 4096];
    int len = 17 + payload;
    memset(r, 0x55, sizeof r);
    r[0] = len & 0xff; r[1] = len >> 8;
    r[2] = 0x39; r[3] = 0x7f;
    r[4] = r[5] = r[6] = r[7] = r[8] = r[9] = 0;
    r[10] = r[11] = 0;                                              /* seq */
    r[12] = 0xa0; r[13] = 2; r[14] = 1;                             /* direction, group, command */
    r[15] = number & 0xff; r[16] = number >> 8; r[17] = number >> 16; r[18] = 0;
    fwrite(r, 1, (size_t)len + 2, f);
}

/* A log of [before] records, [damage] bytes of rubbish and [after] records. */
static void check(long before, long damage, long after, int payload) {
    char path[] = "/tmp/sdm_read_test_XXXXXX";
    FILE *f = fdopen(mkstemp(path), "wb");
    for (long k = 0; k < before; k++) write_record(f, k, payload);
    for (long k = 0; k < damage; k++) fputc((int)((k * 2654435761u) >> 13) & 0x7e, f);
    for (long k = 0; k < after; k++) write_record(f, before + k, payload);
    long long size = ftell(f);
    fclose(f);
    parts[0] = (Part){1, path, size};
    nparts = 1;
    frames_seen = 0;
    last_time = -1;
    read_parts(seen);
    remove(path);
    int ok = frames_seen == before + after && last_time == before + after - 1;
    printf("%s %ld records, %ld bytes damaged, %ld records: %ld read\n", ok ? "ok  " : "FAIL", before, damage, after, frames_seen);
    if (!ok) failures++;
}

int main(void) {
    check(1000, 0, 1000, 100);
    check(1000, 500, 1000, 100);
    /* About as far as sdm_start() looks, and farther. */
    check(1000, 65530, 1000, 100);
    check(1000, 65536, 1000, 100);
    check(1000, 65540, 1000, 100);
    check(1000, 70000, 50000, 100);
    check(1000, 200000, 50000, 100);
    /* More than the reader's buffer. */
    check(1000, 3000000, 50000, 100);
    /* The damage and all behind it within one read. */
    check(10, 200000, 10, 4000);
    check(5000, 100000, 3, 100);
    /* From the first byte on. */
    check(0, 65535, 10, 100);
    check(0, 65536, 10, 100);
    check(0, 70000, 1, 100);
    check(0, 262157, 10, 100);
    check(0, 3000000, 50000, 100);
    printf(failures ? "%d failed\n" : "all ok\n", failures);
    return failures != 0;
}
