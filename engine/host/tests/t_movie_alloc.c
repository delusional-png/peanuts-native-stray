// Unit tests for engine/host/movie_alloc_fallback.h (Outlast 1 movie::SetAllocator OOM fallback).
#include <assert.h>
#include <pthread.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include "movie_alloc_fallback.h"

// Simulated tiny fixed-capacity game movie pool (4 KB) that starts returning NULL when full.
static uint8_t g_pool[4096];
static size_t g_pool_used = 0;
static int g_pool_frees = 0;
static int g_force_realloc_oom = 0;
static int g_log_hits = 0;

static void *fake_alloc(size_t size, size_t align, void *user) {
    (void)user;
    if (align < 8) align = 8;
    size_t off = (g_pool_used + align - 1) & ~(align - 1);
    if (off + size > sizeof(g_pool)) return NULL;
    g_pool_used = off + size;
    return g_pool + off;
}

static void fake_free(void *ptr, void *user) {
    (void)user;
    if (!ptr) return;
    assert((uint8_t *)ptr >= g_pool && (uint8_t *)ptr < g_pool + sizeof(g_pool));
    g_pool_frees++;
}

static void *fake_realloc(void *ptr, size_t size, void *user) {
    (void)user;
    if (g_force_realloc_oom) return NULL;
    void *np = fake_alloc(size, 16, user);
    if (!np) return NULL;
    if (ptr) memcpy(np, ptr, size < 64 ? size : 64);
    return np;
}

static void test_log(const char *op, void *in_ptr, size_t size, size_t align, void *out_ptr, size_t copied, uint64_t live) {
    (void)op; (void)in_ptr; (void)size; (void)align; (void)out_ptr; (void)copied; (void)live;
    g_log_hits++;
}

typedef struct { md_ma_state *st; int tid; } worker_arg;
static void *mt_worker(void *arg) {
    worker_arg *wa = (worker_arg *)arg;
    for (int i = 0; i < 400; i++) {
        size_t sz = (size_t)(32 + ((i * 17 + wa->tid * 13) % 512));
        uint8_t *p = (uint8_t *)md_ma_alloc(wa->st, sz, 32, NULL);
        assert(p != NULL);
        assert(((uintptr_t)p & 31) == 0);
        memset(p, (uint8_t)(wa->tid + i), sz);
        uint8_t *q = (uint8_t *)md_ma_realloc(wa->st, p, sz + 128, NULL);
        assert(q != NULL);
        assert(q[0] == (uint8_t)(wa->tid + i));
        assert(q[sz - 1] == (uint8_t)(wa->tid + i));
        md_ma_free(wa->st, q, NULL);
    }
    return NULL;
}

int main(void) {
    md_ma_state st = { .mu = PTHREAD_MUTEX_INITIALIZER };
    md_ma_init(&st, fake_alloc, fake_free, fake_realloc, test_log);

    // 1. Normal pool allocation succeeds and is tracked as game-owned.
    uint8_t *a = (uint8_t *)md_ma_alloc(&st, 256, 16, NULL);
    assert(a >= g_pool && a < g_pool + sizeof(g_pool));
    for (int i = 0; i < 256; i++) a[i] = (uint8_t)(i ^ 0x5a);
    assert(st.fallback_live == 0);

    // 2. Realloc OOM (the exact Outlast 1 MPEG4Extractor avcC crash path):
    //    migrates block to host memory, preserves all 256 bytes, and frees old pool block.
    g_force_realloc_oom = 1;
    int frees_before = g_pool_frees;
    uint8_t *a2 = (uint8_t *)md_ma_realloc(&st, a, 0x1c0, NULL);
    assert(a2 != NULL);
    assert(a2 < g_pool || a2 >= g_pool + sizeof(g_pool));
    for (int i = 0; i < 256; i++) assert(a2[i] == (uint8_t)(i ^ 0x5a));
    assert(g_pool_frees == frees_before + 1);
    assert(st.fallback_live == 1);
    assert(g_log_hits >= 1);

    // 3. Realloc of a host-fallback block grows cleanly and preserves bytes.
    uint8_t *a3 = (uint8_t *)md_ma_realloc(&st, a2, 1024, NULL);
    assert(a3 != NULL);
    for (int i = 0; i < 256; i++) assert(a3[i] == (uint8_t)(i ^ 0x5a));
    assert(st.fallback_live == 1);

    // 4. Free of a host-fallback block does NOT call game's fake_free (which asserts pool bounds).
    int frees_now = g_pool_frees;
    md_ma_free(&st, a3, NULL);
    assert(g_pool_frees == frees_now);
    assert(st.fallback_live == 0);

    // 5. Alloc OOM fallback with alignment (e.g. 64-byte alignment) when pool is exhausted.
    void *big = md_ma_alloc(&st, 8192, 64, NULL);
    assert(big != NULL);
    assert(((uintptr_t)big & 63) == 0);
    assert(st.fallback_live == 1);
    md_ma_free(&st, big, NULL);
    assert(st.fallback_live == 0);

    // 6. Unknown pointer realloc OOM fallback returns valid zeroed host buffer without crashing.
    uint8_t dummy_static[16] = {1, 2, 3};
    uint8_t *u = (uint8_t *)md_ma_realloc(&st, dummy_static, 0x1c0, NULL);
    assert(u != NULL);
    assert(u[0] == 0 && u[0x1bf] == 0);
    md_ma_free(&st, u, NULL);
    assert(st.fallback_live == 0);

    // 7. Hash table growth + tombstone rehash + multi-threaded stress (4 threads x 400 cycles).
    md_ma_init(&st, NULL, NULL, NULL, NULL);   // pure host fallback stress
    pthread_t th[4];
    worker_arg wa[4];
    for (int t = 0; t < 4; t++) {
        wa[t] = (worker_arg){ &st, t };
        assert(pthread_create(&th[t], NULL, mt_worker, &wa[t]) == 0);
    }
    for (int t = 0; t < 4; t++) pthread_join(th[t], NULL);
    assert(st.fallback_live == 0);
    assert(st.used == 0);

    md_ma_destroy(&st);
    printf("t_movie_alloc: all 7 checks passed (fallback_total=%llu)\n", (unsigned long long)st.fallback_total);
    return 0;
}
