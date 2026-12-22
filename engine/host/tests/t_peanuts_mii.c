// MiiEdit library applet take-overs (hle_mii.c): AppendMii, ShowMiiEdit, CreateMii and StartAppletForCharInfoEditing
// looked up by their Switch mangled names in the real swforce table so a misspelled or missing symbol fails here.
// make GAME=<id> peanuts-mii (part of peanuts-host). No game files.
#include "../hle.h"
#undef HLE_FORCE_BIG
#define HLE_FORCE_BIG HLE_FORCE   // the big-stack entry is an arm64 stub; on the PC the test calls the implementations directly
#include "../hle_mii.c"
#include <assert.h>

extern const hle_force_ent __start_swforce[], __stop_swforce[];

uint64_t dm_entropy64(void) { return 0x123456789abcdef0ull; }

static int g_enter, g_leave;
static const char *g_applet_name;
void dm_applet_enter(const char *name) { g_enter++; g_applet_name = name; }
void dm_applet_leave(void) { g_leave++; }

static void *forced(const char *name) {
    for (const hle_force_ent *e = __start_swforce; e < __stop_swforce; e++)
        if (!strcmp(e->name, name)) return e->fn;
    return NULL;
}

int main(void) {
    Result (*append_fn)(int *) = (Result (*)(int *))forced("_ZN2nn3mii9AppendMiiEPi");
    Result (*show_fn)(void) = (Result (*)(void))forced("_ZN2nn3mii11ShowMiiEditEv");
    Result (*create_fn)(mii_charinfo *) = (Result (*)(mii_charinfo *))forced("_ZN2nn3mii9CreateMiiEPNS0_8CharInfoE");
    Result (*start_edit_fn)(void *, const void *) = (Result (*)(void *, const void *))forced(
        "_ZN2nn3mii29StartAppletForCharInfoEditingEPNS0_30AppletOutputForCharInfoEditingERKNS0_11AppletInputE");
    assert(append_fn && show_fn && create_fn && start_edit_fn);

    int idx = -1;
    assert(append_fn(&idx) == MII_RES_CANCELED);
    assert(g_enter == 1 && g_leave == 1 && !strcmp(g_applet_name, "Mii editor"));

    assert(show_fn() == RES_OK);
    assert(g_enter == 2 && g_leave == 2 && !strcmp(g_applet_name, "Mii editor"));

    mii_charinfo ch;
    memset(&ch, 0xaa, sizeof ch);
    assert(create_fn(&ch) == MII_RES_CANCELED);
    assert(g_enter == 3 && g_leave == 3 && !strcmp(g_applet_name, "Mii editor"));
    assert(create_fn(NULL) == MII_RES_CANCELED);
    assert(g_enter == 4 && g_leave == 4);

    uint8_t out[0x80], in[0x100];
    memset(out, 0x55, sizeof out);
    memset(in, 0, sizeof in);
    assert(start_edit_fn(out, in) == RES_OK);
    assert(g_enter == 5 && g_leave == 5 && !strcmp(g_applet_name, "Mii editor"));
    uint32_t res = 0;
    memcpy(&res, out, 4);
    assert(res == 1);   // AppletOutputForCharInfoEditing result: 1 = Cancel
    for (size_t i = 4; i < sizeof out; i++) assert(out[i] == 0);

    assert(start_edit_fn(NULL, NULL) == RES_OK);
    assert(g_enter == 6 && g_leave == 6);

    puts("t_peanuts_mii: OK");
    return 0;
}
