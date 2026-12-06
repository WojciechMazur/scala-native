#define _GNU_SOURCE
#include <stdint.h>
#include <pthread.h>
// Generic frame pointer walk, bounds = [current fp, stack end)
static __thread uintptr_t stackHi;
static uintptr_t stack_hi(void) {
    if (!stackHi) {
#ifdef __APPLE__
        stackHi = (uintptr_t)pthread_get_stackaddr_np(pthread_self());
#else
        pthread_attr_t a;
        void *lo;
        size_t sz;
        pthread_getattr_np(pthread_self(), &a);
        pthread_attr_getstack(&a, &lo, &sz);
        pthread_attr_destroy(&a);
        stackHi = (uintptr_t)lo + sz;
#endif
    }
    return stackHi;
}
__attribute__((noinline)) int fpwalk(uintptr_t *out, int max) {
#if !defined(__x86_64__) && !defined(__aarch64__)
    return -1;
#endif
    uintptr_t *rec = __builtin_frame_address(0);
    uintptr_t hi = stack_hi();
    int n = 0;
    for (;;) {
        uintptr_t next = rec[0];
        if (next == 0)
            break;
        if (next <= (uintptr_t)rec || (next & 7) || next > hi - 16)
            break;
        rec = (uintptr_t *)next;
        uintptr_t pc = rec[1];
        if (pc == 0 || n == max)
            break;
        out[n++] = pc;
    }
    return n;
}
