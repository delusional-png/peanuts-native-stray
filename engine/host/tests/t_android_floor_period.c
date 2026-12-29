#include <assert.h>
#include <stdio.h>
#include "../../gfx/vk_android/vka_floor_period.h"

int main(void) {
    // 1. Explicit DM_VK_GPU_FLOOR_PERIOD override always wins (even over cap/min/cur)
    assert(vka_floor_period_select(33.3, 16666667ll, 16666667ll, 500u, 16666667ll) == 33300000ll);
    assert(vka_floor_period_select(16.7, 33333333ll, 33333333ll, 500u, 33333333ll) == 16700000ll);

    // 2. Startup before any sustained period observed defaults to 60 fps (16.67 ms)
    assert(vka_floor_period_select(0.0, 0, 0, 0, 0) == VKA_FLOOR_PERIOD_60_NS);

    // 3. Steady 60 fps and 120 fps games stay at their exact period
    assert(vka_floor_period_select(0.0, 16666667ll, 16666667ll, 300u, 0) == 16666667ll);
    assert(vka_floor_period_select(0.0, 8333333ll, 8333333ll, 300u, 0) == 8333333ll);

    // 4. Native 30 fps game (never asked for 60 fps) targets 33.33 ms instead of clamping to 16.67 ms
    assert(vka_floor_period_select(0.0, 33333333ll, 33333333ll, 60u, 0) == 33333333ll);
    assert(vka_floor_period_select(0.0, 33272000ll, 33272000ll, 60u, 0) == 33272000ll);

    // 5. 30 fps game with 60 fps boot/logo screen (e.g. Atelier Ryza 3 DX):
    //    holds 16.67 ms during brief transition (<180 presents), then relaxes to 33.33 ms once sustained
    assert(vka_floor_period_select(0.0, 16666667ll, 33333333ll, 179u, 0) == 16666667ll);
    assert(vka_floor_period_select(0.0, 16666667ll, 33333333ll, 180u, 0) == 33333333ll);

    // 6. Dynamic 30<->20 fps game (e.g. DKB dropping to interval 3 = 50 ms):
    //    NEVER relaxes to 50 ms — stays capped at 33.33 ms so the GPU stays boosted to step back up to 30 fps
    assert(vka_floor_period_select(0.0, 33333333ll, 50000000ll, 500u, 0) == VKA_FLOOR_PERIOD_30_NS);
    assert(vka_floor_period_select(0.0, 16666667ll, 50000000ll, 500u, 0) == VKA_FLOOR_PERIOD_30_NS);
    assert(vka_floor_period_select(0.0, 50000000ll, 50000000ll, 500u, 0) == VKA_FLOOR_PERIOD_30_NS);

    // 7. Active frame cap clamps upward
    assert(vka_floor_period_select(0.0, 16666667ll, 16666667ll, 300u, 33333333ll) == 33333333ll);

    printf("t_android_floor_period: PASS\n");
    return 0;
}
