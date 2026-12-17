#include "threadContext.h"

#ifdef SCALANATIVE_THREAD_CONTEXT_REGISTER
#include <stddef.h>
#include <stdio.h>
#include <stdlib.h>

// Of the Immix or Commix GC, the only ones with the register
extern SN_ThreadLocal struct MutatorThread *currentMutatorThread;

static SN_ThreadLocal uintptr_t entryDepth;

/* Not an assignment to the register variable: clang before 20 at least saves
 * and restores a reserved callee-saved register around a function that
 * assigns it, which undoes the assignment. */
static inline __attribute__((always_inline)) void
setRegister(struct MutatorThread *value) {
    __asm__ volatile("mov x28, %0" : : "r"(value));
}

__attribute__((noinline)) uintptr_t *
scalanative_threadContext_entryDepth(void) {
    // Volatile: calls on both sides of a suspend must not be merged
    uintptr_t *volatile address = &entryDepth;
    return address;
}

void scalanative_threadContext_check(struct MutatorThread *inRegister) {
    if (inRegister != currentMutatorThread) {
        fprintf(stderr, "Fatal error: the thread context register does not "
                        "hold the GC state of the current thread\n");
        abort();
    }
}

/* Token returned by `enter` when the caller already had the value of this
 * thread in the register: it is Scala code, or runtime code called from it.
 * The function may be suspended and resumed on another thread before it
 * returns, so `leave` must not bring that value back. The token is the
 * address of a private object, a value no caller can have in the register. */
static const char reloadOnLeaveTag;
#define RELOAD_ON_LEAVE ((size_t)&reloadOnLeaveTag)

/* Called first in a Scala function that is entered from C, with the result
 * passed to `leave` when it returns or throws. A thread the GC does not know
 * yet has NULL, which foreign callers can have too: kept as it is. */
size_t scalanative_threadContext_enter(void) {
    struct MutatorThread *caller = scalanative_threadContextRegister;
    struct MutatorThread *own = currentMutatorThread;
    setRegister(own);
    return own != NULL && caller == own ? RELOAD_ON_LEAVE : (size_t)caller;
}

void scalanative_threadContext_leave(size_t caller) {
    if (caller == RELOAD_ON_LEAVE)
        scalanative_threadContext_resync();
    else
        setRegister((struct MutatorThread *)caller);
}

__attribute__((noinline)) void scalanative_threadContext_resync(void) {
    setRegister(currentMutatorThread);
}

// The same for functions that code outside of the runtime can call
size_t scalanative_threadContext_enterForeign(void) {
    entryDepth++;
    return scalanative_threadContext_enter();
}

void scalanative_threadContext_leaveForeign(size_t caller) {
    entryDepth--;
    scalanative_threadContext_leave(caller);
}

#endif
