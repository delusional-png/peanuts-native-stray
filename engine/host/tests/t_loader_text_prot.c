#include <assert.h>
#include <stdint.h>
#include <stdio.h>
#include <sys/mman.h>
#include <unistd.h>
#include "loader_text_prot.h"

int main(void) {
    uint64_t rx = 0, rwx = 0;

    // Small NRO (Star of Providence nro0: text_end=0x1000, data_off=0x2000) on 4 KiB pages:
    // only [0, 0x1000) is sealed r-xp, leaving .data at 0x2000 writable.
    loader_text_prot_plan(0x1000, 0x2000, 0x1000, &rx, &rwx);
    assert(rx == 0x1000 && rwx == 0);

    // Same small NRO on a 16 KiB-page host: the single 16 KiB page spans .text and .data,
    // so it must stay RWX rather than sealing .data read-only.
    loader_text_prot_plan(0x1000, 0x2000, 0x4000, &rx, &rwx);
    assert(rx == 0 && rwx == 0x4000);

    // Larger module with .text ending inside a 16 KiB page that also starts .data at 0x5000:
    // [0, 0x4000) is sealed r-xp, [0x4000, 0x8000) stays RWX.
    loader_text_prot_plan(0x4800, 0x5000, 0x4000, &rx, &rwx);
    assert(rx == 0x4000 && rwx == 0x4000);

    // Normal 16 KiB-separated module (all existing NSOs/large NROs): unchanged r-xp sealing.
    loader_text_prot_plan(0x100000, 0x120000, 0x1000, &rx, &rwx);
    assert(rx == 0x100000 && rwx == 0);
    loader_text_prot_plan(0x100000, 0x120000, 0x4000, &rx, &rwx);
    assert(rx == 0x100000 && rwx == 0);

    // Real OS-level check: map 0x8000 bytes, seal text for text_end=0x1000/data_off=0x2000,
    // and verify writing a relocation slot at +0x2000 succeeds without SEGV_ACCERR.
    uint64_t pg = (uint64_t)getpagesize();
    size_t len = pg > 0x8000 ? (size_t)(pg * 2) : 0x8000;
    uint8_t *base = mmap(NULL, len, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANON, -1, 0);
    assert(base != MAP_FAILED);
    loader_text_prot_plan(0x1000, 0x2000, pg, &rx, &rwx);
    if (rx) assert(mprotect(base, (size_t)rx, PROT_READ | PROT_EXEC) == 0);
    if (rwx) assert(mprotect(base + rx, (size_t)rwx, PROT_READ | PROT_WRITE | PROT_EXEC) == 0);
    volatile uint64_t *slot = (volatile uint64_t *)(base + 0x2000);
    *slot = 0x123456789abcdef0ull;
    assert(*slot == 0x123456789abcdef0ull);
    munmap(base, len);

    puts("t_loader_text_prot: ok");
    return 0;
}
