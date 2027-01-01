/* A slot changes cells between two stats answers. Build in android/modemd:
 * cc -D_GNU_SOURCE -w -I test/host -o /tmp/mixed_readings_test test/mixed_readings_test.c -lm */
#include <assert.h>
#define main helper_main
#include "../efira-diagd.c"
#undef main

static void lte_change(void) {
    struct lte_carrier *c = &S->lte[0];
    struct lte_meas m = { .cell = { 1300, 43 }, .have = 1 << LTE_RSRP };
    m.v[LTE_RSRP] = -110;
    b193_keep(c, &m);
    c->win.blocks = c->win.ul_blocks = 1;
    c->win.bytes_passed = c->win.ul_bytes = 100000;
    c->win.pusch = c->win.pusch_repeats = 1;
    mean_add(&c->win.rbs, 95);
    mean_add(&c->win.level_rx[LTE_SINR][0], 4);

    m.cell.pci = 256;
    m.v[LTE_RSRP] = -84;
    b193_keep(c, &m);
    assert(!c->win.rbs.n && !c->win.level_rx[LTE_SINR][0].n);
    m.v[LTE_RSRP] = -80;
    b193_keep(c, &m);
    assert(c->win.level[LTE_RSRP].n == 2 && c->win.level[LTE_RSRP].sum == -164);
    c->win.blocks = c->win.ul_blocks = c->win.pusch = 1;
    c->win.bytes_passed = c->win.ul_bytes = 50000;

    /* A filtered report can change the channel without changing the PCI. */
    lte_measured_cell(c, (struct cell){ 6400, 256 });
    assert(!c->win.blocks && !c->win.level[LTE_RSRP].n);
    assert(c->previous.blocks == 2 && c->previous.bytes_passed == 150000);
}

static void nr_change(void) {
    const int32_t *layout = LAYOUT(B97F, VER(3, 1));
    const uint8_t head[40] = { 0 };
    const struct b97f_layer layer = { .head = head, .carrier = 1, .serving_ssb = 255 };
    struct nr_carrier *c = &S->nr[1];
    struct cell old = { 641760, 689 }, next = { 154570, 713 };
    b97f_serving(layout, &layer, old, -115, -14, 0, NULL, 0);
    c->win.dl = (struct nr_downlink){ .cell = old, .blocks = 2, .bytes_passed = 100000, .rbs = { 400, 2 } };
    c->win.ul_blocks = 1;
    c->win.ul_bytes = 40000;
    c->win.ul_repeat_bytes = 10000;
    mean_add(&c->win.level[NR_SINR], -4);
    b97f_serving(layout, &layer, next, -88, -9, 0, NULL, 0);
    assert(c->win.level[NR_RSRP].n == 1 && c->win.level[NR_RSRP].sum == -88);
    assert(!c->win.level[NR_SINR].n && !c->win.dl.rbs.n && !c->win.ul_blocks);

    /* On the way back B887 has already identified the destination. */
    c->win.dl = (struct nr_downlink){ .cell = old, .blocks = 1, .bytes_passed = 25000 };
    b97f_serving(layout, &layer, old, -102, -12, 0, NULL, 0);
    assert(c->win.dl.blocks == 1 && c->win.dl.bytes_passed == 25000);
    assert(c->win.level[NR_RSRP].n == 1 && c->win.level[NR_RSRP].sum == -102);
}

int main(void) {
    lte_change();
    nr_change();
    char text[1024] = { 0 };
    struct out o = { text, sizeof text, 0 };
    put_layers(&o, 1000);
    assert(strstr(text, "\"lte\":[1.200,0.600,"));
    assert(strstr(text, "\"nr\":[1.000,0.240,"));
    window_restart(now_ms());
    assert(!S->lte[0].previous.blocks && !S->nr_previous.blocks);
    assert(!S->nr[1].win.dl.blocks && S->nr[1].seen.cell.pci == 689);
    return 0;
}
