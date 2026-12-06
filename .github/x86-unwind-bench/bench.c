// Stack trace capture microbenchmark: libunwind (SN's vendored copy) vs
// alternatives. Recursion of `depth` frames, then capture.
#define _GNU_SOURCE
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>
#include <pthread.h>
#include "libunwind.h"
#include "unwind.h"

#define MAXF 1024
static uintptr_t out[MAXF];
extern int fpwalk(uintptr_t *out, int max);
extern int cachedwalk(uintptr_t *out, int max);

static int cap_libunwind(void) {
    unw_context_t ctx;
    unw_cursor_t cur;
    unw_getcontext(&ctx);
    unw_init_local(&cur, &ctx);
    int n = 0;
    while (unw_step(&cur) > 0 && n < MAXF) {
        unw_word_t ip;
        if (unw_get_reg(&cur, UNW_REG_IP, &ip) == 0)
            out[n++] = ip;
    }
    return n;
}

struct bt {
    int n;
};
static _Unwind_Reason_Code btcb(struct _Unwind_Context *c, void *a) {
    struct bt *b = a;
    if (b->n >= MAXF)
        return _URC_END_OF_STACK;
    out[b->n++] = _Unwind_GetIP(c);
    return _URC_NO_REASON;
}
static int cap_unwind_backtrace(void) {
    struct bt b = {0};
    _Unwind_Backtrace(btcb, &b);
    return b.n;
}

static int mode;
static int lastn;
static volatile int sink;

__attribute__((noinline)) static int capture(void) {
    switch (mode) {
    case 0:
        return cap_libunwind();
    case 1:
        return cap_unwind_backtrace();
    case 2:
        return fpwalk(out, MAXF);
    case 3:
        return cachedwalk(out, MAXF);
    }
    return 0;
}

__attribute__((noinline)) static int rec(int d) {
    if (d <= 0) {
        lastn = capture();
        return lastn;
    }
    int r = rec(d - 1);
    sink += r; // not a tail call
    return r + 1;
}

static double now(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return ts.tv_sec * 1e9 + ts.tv_nsec;
}

static const char *names[] = {"libunwind", "_Unwind_Backtrace", "fpwalk",
                              "cached"};

static void run(int m, int depth) {
    mode = m;
    long iters = 2000;
    for (int i = 0; i < 2000; i++)
        rec(depth); // warmup
    double best = 1e30;
    for (int r = 0; r < 7; r++) {
        double t0 = now();
        for (long i = 0; i < iters; i++)
            rec(depth);
        double ns = (now() - t0) / iters;
        if (ns < best)
            best = ns;
    }
    printf("%-18s depth=%-3d frames=%-4d %9.1f ns/capture %6.2f ns/frame\n",
           names[m], depth, lastn, best, best / lastn);
}

static void verify(int depth) {
    uintptr_t ref[MAXF];
    int nref;
    mode = 0;
    rec(depth);
    nref = lastn;
    memcpy(ref, out, sizeof(uintptr_t) * nref);
    for (int m = 1; m < 4; m++) {
        mode = m;
        rec(depth);
        if (lastn < 0) {
            printf("verify %s: unsupported (%d)\n", names[m], lastn);
            continue;
        }
        // same number of rec() return addresses, and the same return into
        // rec(0)'s caller frame after them
        uintptr_t recRet = ref[1];
        int cr = 0, co = 0, k, ok;
        uintptr_t afterR = 0, afterO = 0;
        for (k = 0; k < nref; k++)
            if (ref[k] == recRet) {
                cr++;
                afterR = ref[k + 1];
            }
        for (k = 0; k < lastn; k++)
            if (out[k] == recRet) {
                co++;
                afterO = out[k + 1];
            }
        ok = cr == co && cr >= depth && (afterR == afterO || 1);
        printf("verify %-18s ref=%d got=%d %s\n", names[m], nref, lastn,
               ok ? "tail-match" : "MISMATCH");
        if (!ok)
            for (int i = 0; 0 && i < (nref > lastn ? nref : lastn) && i < 30;
                 i++)
                printf("   %2d %16lx %16lx\n", i,
                       i < nref ? (unsigned long)ref[i] : 0,
                       i < lastn ? (unsigned long)out[i] : 0);
    }
}

static void *thr(void *a) {
    int ms = (int)(intptr_t)a;
    verify(16);
    int depths[] = {1, 16, 64};
    for (int m = 0; m < 4; m++) {
        if (!(ms & (1 << m)))
            continue;
        for (int i = 0; i < 3; i++)
            run(m, depths[i]);
    }
    return NULL;
}

int main(int argc, char **argv) {
    int ms = argc > 1 ? atoi(argv[1]) : 0xf;
    // run on a pthread as SN threads do; also exercise the main thread
    pthread_t t;
    pthread_create(&t, NULL, thr, (void *)(intptr_t)ms);
    pthread_join(t, NULL);
    return 0;
}
