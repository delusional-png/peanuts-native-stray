#ifndef DM_LOADER_TEXT_PROT_H
#define DM_LOADER_TEXT_PROT_H

#include <stdint.h>

// Split [0, text_end) into a read-only+exec prefix [0, *rx_end) and, only when
// the host page size forces a page to span both .text and .data (e.g. a small
// NRO with text_end=0x1000 and data_off=0x2000 on a 16 KiB-page host), a
// trailing shared page [*rx_end, *rx_end + *rwx_len) that stays writable so
// relocation and guest writes to .data do not fault with SEGV_ACCERR.
static inline void loader_text_prot_plan(uint64_t text_end, uint64_t data_off, uint64_t page_size,
                                         uint64_t *rx_end, uint64_t *rwx_len) {
    uint64_t pg = page_size ? page_size : 0x4000ull;
    uint64_t rx = (text_end + pg - 1) & ~(pg - 1);
    if (data_off && rx > data_off) {
        uint64_t split = data_off & ~(pg - 1);
        *rx_end = split;
        *rwx_len = rx - split;
        return;
    }
    *rx_end = rx;
    *rwx_len = 0;
}

#endif
