#ifndef VKA_FLOOR_PERIOD_H
#define VKA_FLOOR_PERIOD_H

#include <stdint.h>

// Target period (ns) for the adaptive GPU clock floor (vka_dev.c vka_floor_period_ns).
//
// Previously vka_floor_period_ns() clamped every session to <= 16.67 ms (60 fps) even for native
// 30 fps games (or games that only ran interval 1 on boot/logo screens and then played at interval 2).
// On host-DCVS Adreno kernels (where the KGSL constraint is binary: governor vs. highest clock),
// chasing 16.67 ms during smooth 30 fps gameplay permanently pinned the GPU at 100% max clock,
// driving high SoC temperatures and CPU thermal throttling.
//
// Rules:
// 1. Explicit DM_VK_GPU_FLOOR_PERIOD (4..200 ms) always wins.
// 2. Otherwise start from the game's shortest sustained period (min_ns), capped at 33.33 ms (30 fps)
//    (or 16.67 ms before any sustained period is observed).
// 3. If the game previously asked for a shorter period (e.g. 16.67 ms on logos/menus) and then asks
//    for a slower sustained period (e.g. 33.33 ms gameplay) for >= 180 consecutive presents (6 s at
//    30 fps), relax the target to cur_ns capped at 33.33 ms. Never relax to 50 ms (20 fps), so
//    dynamic 30<->20 fps games still boost at 20 fps to step back up to 30 fps.
// 4. An active frame cap (cap_ns) always clamps the period upward.
enum {
    VKA_FLOOR_PERIOD_60_NS = 16666667ll,
    VKA_FLOOR_PERIOD_30_NS = 33333333ll,
    VKA_FLOOR_SUSTAINED_RUN = 180u,
};

static inline int64_t vka_floor_period_select(
    double explicit_ms,
    int64_t min_ns,
    int64_t cur_ns,
    uint32_t cur_run,
    int64_t cap_ns
) {
    if (explicit_ms >= 4.0 && explicit_ms <= 200.0) return (int64_t)(explicit_ms * 1e6 + 0.5);
    int64_t base;
    if (min_ns >= 4000000ll && min_ns <= VKA_FLOOR_PERIOD_30_NS) base = min_ns;
    else if (min_ns > VKA_FLOOR_PERIOD_30_NS) base = VKA_FLOOR_PERIOD_30_NS;
    else base = VKA_FLOOR_PERIOD_60_NS;
    if (cur_run >= VKA_FLOOR_SUSTAINED_RUN && cur_ns > base) {
        int64_t relaxed = cur_ns < VKA_FLOOR_PERIOD_30_NS ? cur_ns : VKA_FLOOR_PERIOD_30_NS;
        if (relaxed > base) base = relaxed;
    }
    if (cap_ns > base) base = cap_ns;
    return base;
}

#endif
