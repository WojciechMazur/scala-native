#ifndef SCALANATIVE_THREAD_CONTEXT_H
#define SCALANATIVE_THREAD_CONTEXT_H

#include <stdatomic.h>
#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>
#include "gc/shared/ThreadUtil.h"

/* The state that the runtime keeps for each thread, in one struct: a Scala
 * function can resume on another thread after a continuation suspend, and
 * runtime code inlined into it must not keep the address of a thread-local of
 * the thread it started on (#5149).
 *
 * ThreadContext_current() is right everywhere. ThreadContext_ofScalaCaller()
 * is for functions that only Scala code calls: builds with
 * SCALANATIVE_THREAD_CONTEXT_REGISTER run Scala code with the address of the
 * context in a reserved register, which no frame saves. */

typedef void *JavaThread;
typedef void *NativeThread;

typedef struct ThreadInfo {
    // Currently available stack size, might be less the maxStackSize if the
    // memory was not yet commited
    size_t stackSize;
    // Equals to either stackSize passed from Scala on ThreadInfo.init or detect
    // system default soft limit for stack size for main thread
    size_t maxStackSize;
    void *stackTop;    // highest stack address
    void *stackBottom; // lowest stack address
    void *stackGuardPage;
    bool isMainThread;
    /* Is thread fully initialized and can start executing tasks */
    bool isInitialized;
    /* Set by the SO handler; thrown later from StackOverflowGuards_check so
     * exception unwind runs outside the signal/VEH context. */
    bool pendingStackOverflowException;
#ifndef _WIN32
    void *signalHandlerStack;
    size_t signalHandlerStackSize;
#endif
    /* Lowest address that is inaccessible together with stackGuardPage and
     * made accessible with it on a stack overflow; NULL when only that page
     * is. Set for the stacks of continuations. */
    void *stackGuardLow;
    /* The guard was made accessible by a stack overflow and not yet
     * protected again. Outlives pendingStackOverflowException. */
    bool stackGuardOpen;
#ifdef _WIN32
    /* Page armed below a pending stack overflow, see stackOverflowGuards.c. */
    void *lastResortGuard;
#endif
} ThreadInfo;

// See gc/shared/AllocationCounter.h
typedef struct AllocationCounter {
    atomic_uint_least64_t bytes;
    struct AllocationCounter *next;
    bool registered;
} AllocationCounter;

typedef struct ThreadContext {
    /* State of the thread in the garbage collector. First: the allocation
     * fast path reads it relative to the context register. */
    struct {
        struct MutatorThread *mutatorThread; // Immix, Commix
        void *cursor, *limit;                // none
        int executionState;                  // none, Boehm
        bool externalRegistered;             // none
    } gc;
    // nativeThreadTLS.h
    JavaThread currentThread;
    NativeThread currentNativeThread;
    ThreadInfo threadInfo;
    // externalThreads.c
    uintptr_t managedScopeDepth;
    // See ThreadContext_entryDepth
    uintptr_t entryDepth;
    AllocationCounter allocationCounter;
    // module_load.c
    struct InitializationContext *moduleInitialization;
    bool awaitingModuleInitialization;
    // delimcc_oneshot.c, delimcc_multishot.c
    struct ThreadState *continuations;
    struct Handler *volatile continuationHandlers;
    // eh.c
    struct HostException *hostExceptions;
} ThreadContext;

extern SN_ThreadLocal ThreadContext scalanative_threadContext;

#ifdef SCALANATIVE_THREAD_CONTEXT_REGISTER

#if defined(__aarch64__)
register ThreadContext *scalanative_threadContextRegister __asm__("x28");
#define SN_THREAD_CONTEXT_MOVE "mov x28, %0"
#else
#error "No thread context register on this target"
#endif

// The context of the calling thread, never inlined.
ThreadContext *scalanative_threadContext_ofThread(void);
#define ThreadContext_current() scalanative_threadContext_ofThread()

static inline __attribute__((always_inline)) ThreadContext *
ThreadContext_ofScalaCaller(void) {
#ifdef SCALANATIVE_THREAD_CONTEXT_CHECKS
    extern void scalanative_threadContext_check(ThreadContext *);
    scalanative_threadContext_check(scalanative_threadContextRegister);
#endif
    return scalanative_threadContextRegister;
}

/* Not an assignment to the register variable: clang before 20 at least saves
 * and restores a reserved callee-saved register around a function that
 * assigns it, which undoes the assignment. */
static inline __attribute__((always_inline)) void
ThreadContext_setRegister(ThreadContext *context) {
    __asm__ volatile(SN_THREAD_CONTEXT_MOVE : : "r"(context));
}

#define SN_THREAD_STATE_DEFINE(type, name)                                     \
    static SN_ThreadLocal type name##_threadState;                             \
    __attribute__((noinline)) static type *name##_ofThread(void) {             \
        /* Volatile: calls on both sides of a suspend must not be merged */    \
        type *volatile address = &name##_threadState;                          \
        return address;                                                        \
    }
#define SN_THREAD_STATE(name) (*name##_ofThread())

#else

#define ThreadContext_current() (&scalanative_threadContext)
#define ThreadContext_ofScalaCaller() ThreadContext_current()

#define SN_THREAD_STATE_DEFINE(type, name)                                     \
    static SN_ThreadLocal type name##_threadState
#define SN_THREAD_STATE(name) name##_threadState

#endif // SCALANATIVE_THREAD_CONTEXT_REGISTER

/* Counts the Scala functions on the stack that foreign code has called. Its
 * frames may restore the register they saved, so a continuation is not
 * suspended below one: it could resume on another thread. */
#define ThreadContext_entryDepth(context) ((context)->entryDepth)

#endif // SCALANATIVE_THREAD_CONTEXT_H
