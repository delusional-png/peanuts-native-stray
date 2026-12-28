// Host fallback for movie::SetAllocator (hle_movie.c): wraps the game's allocate / free / reallocate callbacks so
// that when the game's dedicated movie heap runs out of memory (for example with multiple concurrent video decoders
// and 16 video output slots), allocations and reallocations spill seamlessly into host memory instead of returning
// NULL and crashing inside NintendoSDK_movie's MPEG4Extractor / android::MetaData (-ENOMEM -> editItemLocation(-12)).
// Pure C helper so engine/host/tests/t_movie_alloc.c can unit-test the exact production code.
#pragma once
#include <pthread.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>

typedef void *(*md_alloc_fn)(size_t size, size_t alignment, void *user);
typedef void (*md_free_fn)(void *addr, void *user);
typedef void *(*md_realloc_fn)(void *addr, size_t size, void *user);
typedef void (*md_alloc_log_fn)(const char *op, void *in_ptr, size_t size, size_t align, void *out_ptr, size_t copied, uint64_t live_fallback);

typedef struct {
    void *ptr;       // NULL = empty, (void *)1 = tombstone
    size_t size;
    uint8_t host;    // 1 = allocated from host fallback, 0 = allocated from game's movie pool
} md_ma_ent;

typedef struct {
    pthread_mutex_t mu;
    md_alloc_fn orig_alloc;
    md_free_fn orig_free;
    md_realloc_fn orig_realloc;
    md_alloc_log_fn log_cb;
    md_ma_ent *tab;
    size_t cap, used, tomb;
    uint64_t fallback_live, fallback_total;
    int log_count;
} md_ma_state;

#define MD_MA_TOMB ((void *)(uintptr_t)1)

static inline size_t md_ma_hash(const void *p) {
    uint64_t x = (uint64_t)(uintptr_t)p;
    x ^= x >> 33;
    x *= 0xff51afd7ed558ccdULL;
    x ^= x >> 33;
    return (size_t)x;
}

static inline size_t md_ma_norm_align(size_t a) {
    size_t r = 16;
    if (a <= r) return r;
    if (a > (1u << 20)) a = (1u << 20);
    while (r < a) r <<= 1;
    return r;
}

static inline void *md_ma_host_alloc(size_t size, size_t align) {
    size_t n = size ? size : 1;
    size_t a = md_ma_norm_align(align);
    void *p = NULL;
    if (posix_memalign(&p, a, n) != 0) return NULL;
    return p;
}

static inline int md_ma_rehash_locked(md_ma_state *s, size_t new_cap) {
    md_ma_ent *nt = (md_ma_ent *)calloc(new_cap, sizeof *nt);
    if (!nt) return 0;
    size_t mask = new_cap - 1;
    for (size_t i = 0; i < s->cap; i++) {
        void *p = s->tab[i].ptr;
        if (!p || p == MD_MA_TOMB) continue;
        size_t idx = md_ma_hash(p) & mask;
        while (nt[idx].ptr) idx = (idx + 1) & mask;
        nt[idx] = s->tab[i];
    }
    free(s->tab);
    s->tab = nt;
    s->cap = new_cap;
    s->tomb = 0;
    return 1;
}

static inline void md_ma_put(md_ma_state *s, void *ptr, size_t size, uint8_t host) {
    if (!ptr || ptr == MD_MA_TOMB) return;
    pthread_mutex_lock(&s->mu);
    if (!s->cap) {
        if (!md_ma_rehash_locked(s, 1024)) { pthread_mutex_unlock(&s->mu); return; }
    } else if ((s->used + s->tomb + 1) * 2 >= s->cap) {
        size_t nc = (s->used * 4 >= s->cap) ? s->cap * 2 : s->cap;
        md_ma_rehash_locked(s, nc);
    }
    size_t mask = s->cap - 1;
    size_t idx = md_ma_hash(ptr) & mask;
    size_t first_tomb = (size_t)-1;
    for (;;) {
        void *k = s->tab[idx].ptr;
        if (!k) {
            size_t dst = first_tomb != (size_t)-1 ? first_tomb : idx;
            if (first_tomb != (size_t)-1) s->tomb--;
            s->tab[dst] = (md_ma_ent){ .ptr = ptr, .size = size, .host = host };
            s->used++;
            if (host) { s->fallback_live++; s->fallback_total++; }
            break;
        }
        if (k == ptr) {
            if (s->tab[idx].host != host) {
                if (host) { s->fallback_live++; s->fallback_total++; }
                else if (s->fallback_live) s->fallback_live--;
            }
            s->tab[idx].size = size;
            s->tab[idx].host = host;
            break;
        }
        if (k == MD_MA_TOMB && first_tomb == (size_t)-1) first_tomb = idx;
        idx = (idx + 1) & mask;
    }
    pthread_mutex_unlock(&s->mu);
}

static inline int md_ma_get(md_ma_state *s, void *ptr, size_t *out_size, uint8_t *out_host) {
    if (!ptr || ptr == MD_MA_TOMB) return 0;
    pthread_mutex_lock(&s->mu);
    int found = 0;
    if (s->cap) {
        size_t mask = s->cap - 1;
        size_t idx = md_ma_hash(ptr) & mask;
        for (size_t n = 0; n < s->cap; n++) {
            void *k = s->tab[idx].ptr;
            if (!k) break;
            if (k == ptr) {
                if (out_size) *out_size = s->tab[idx].size;
                if (out_host) *out_host = s->tab[idx].host;
                found = 1;
                break;
            }
            idx = (idx + 1) & mask;
        }
    }
    pthread_mutex_unlock(&s->mu);
    return found;
}

static inline int md_ma_take(md_ma_state *s, void *ptr, size_t *out_size, uint8_t *out_host) {
    if (!ptr || ptr == MD_MA_TOMB) return 0;
    pthread_mutex_lock(&s->mu);
    int found = 0;
    if (s->cap) {
        size_t mask = s->cap - 1;
        size_t idx = md_ma_hash(ptr) & mask;
        for (size_t n = 0; n < s->cap; n++) {
            void *k = s->tab[idx].ptr;
            if (!k) break;
            if (k == ptr) {
                if (out_size) *out_size = s->tab[idx].size;
                if (out_host) *out_host = s->tab[idx].host;
                if (s->tab[idx].host && s->fallback_live) s->fallback_live--;
                s->tab[idx].ptr = MD_MA_TOMB;
                s->tab[idx].size = 0;
                s->tab[idx].host = 0;
                s->used--;
                s->tomb++;
                found = 1;
                break;
            }
            idx = (idx + 1) & mask;
        }
    }
    pthread_mutex_unlock(&s->mu);
    return found;
}

static inline void md_ma_init(md_ma_state *s, md_alloc_fn a, md_free_fn f, md_realloc_fn r, md_alloc_log_fn log_cb) {
    pthread_mutex_lock(&s->mu);
    s->orig_alloc = a;
    s->orig_free = f;
    s->orig_realloc = r;
    s->log_cb = log_cb;
    pthread_mutex_unlock(&s->mu);
}

static inline void md_ma_destroy(md_ma_state *s) {
    pthread_mutex_lock(&s->mu);
    free(s->tab);
    s->tab = NULL;
    s->cap = s->used = s->tomb = 0;
    s->fallback_live = 0;
    pthread_mutex_unlock(&s->mu);
}

__attribute__((noinline))
static void md_ma_log_cold(md_ma_state *s, const char *op, void *in_ptr, size_t size, size_t align, void *out_ptr, size_t copied) {
    pthread_mutex_lock(&s->mu);
    int n = ++s->log_count;
    uint64_t live = s->fallback_live;
    md_alloc_log_fn cb = s->log_cb;
    pthread_mutex_unlock(&s->mu);
    if (cb && (n <= 8 || !(n & (n - 1)))) cb(op, in_ptr, size, align, out_ptr, copied, live);
}

static inline void *md_ma_alloc(md_ma_state *s, size_t size, size_t align, void *user) {
    md_alloc_fn fn = s->orig_alloc;
    void *p = fn ? fn(size, align, user) : NULL;
    if (p) {
        md_ma_put(s, p, size, 0);
        return p;
    }
    if (!size) return NULL;
    void *h = md_ma_host_alloc(size, align);
    if (h) {
        md_ma_put(s, h, size, 1);
        md_ma_log_cold(s, "alloc", NULL, size, align, h, 0);
    }
    return h;
}

static inline void md_ma_free(md_ma_state *s, void *ptr, void *user) {
    if (!ptr) return;
    uint8_t host = 0;
    if (md_ma_take(s, ptr, NULL, &host) && host) {
        free(ptr);
        return;
    }
    md_free_fn fn = s->orig_free;
    if (fn) fn(ptr, user);
}

static inline void *md_ma_realloc(md_ma_state *s, void *ptr, size_t size, void *user) {
    if (!ptr) return md_ma_alloc(s, size, 16, user);
    if (!size) { md_ma_free(s, ptr, user); return NULL; }
    size_t old_size = 0;
    uint8_t host = 0;
    int known = md_ma_get(s, ptr, &old_size, &host);
    if (known && host) {
        void *nh = md_ma_host_alloc(size, 16);
        if (!nh) return NULL;
        size_t copy_n = old_size < size ? old_size : size;
        if (copy_n) memcpy(nh, ptr, copy_n);
        md_ma_take(s, ptr, NULL, NULL);
        free(ptr);
        md_ma_put(s, nh, size, 1);
        return nh;
    }
    md_realloc_fn fn = s->orig_realloc;
    void *p = fn ? fn(ptr, size, user) : NULL;
    if (p) {
        if (p != ptr) md_ma_take(s, ptr, NULL, NULL);
        md_ma_put(s, p, size, 0);
        return p;
    }
    // Game's movie realloc returned NULL (OOM in its dedicated pool): migrate block to host memory.
    void *h = md_ma_host_alloc(size, 16);
    if (!h) return NULL;
    size_t copy_n = 0;
    if (known) {
        copy_n = old_size < size ? old_size : size;
        if (copy_n) memcpy(h, ptr, copy_n);
        md_ma_take(s, ptr, NULL, NULL);
        md_free_fn ffn = s->orig_free;
        if (ffn) ffn(ptr, user);
    } else {
        memset(h, 0, size);
    }
    md_ma_put(s, h, size, 1);
    md_ma_log_cold(s, "realloc", ptr, size, 16, h, copy_n);
    return h;
}
