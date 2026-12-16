#include "threadContext.h"
#include <stdio.h>
#include <stdlib.h>

SN_ThreadLocal ThreadContext scalanative_threadContext = {0};

#ifdef SCALANATIVE_THREAD_CONTEXT_REGISTER

__attribute__((noinline)) ThreadContext *
scalanative_threadContext_ofThread(void) {
    // Volatile: calls on both sides of a suspend must not be merged
    ThreadContext *volatile context = &scalanative_threadContext;
    return context;
}

void scalanative_threadContext_check(struct MutatorThread *inRegister) {
    if (inRegister != scalanative_threadContext_ofThread()->gc.mutatorThread) {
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
static inline size_t enterWith(ThreadContext *context) {
    struct MutatorThread *caller = scalanative_threadContextRegister;
    struct MutatorThread *own = context->gc.mutatorThread;
    ThreadContext_setRegister(own);
    return own != NULL && caller == own ? RELOAD_ON_LEAVE : (size_t)caller;
}

size_t scalanative_threadContext_enter(void) {
    return enterWith(scalanative_threadContext_ofThread());
}

void scalanative_threadContext_leave(size_t caller) {
    if (caller == RELOAD_ON_LEAVE)
        scalanative_threadContext_resync();
    else
        ThreadContext_setRegister((struct MutatorThread *)caller);
}

__attribute__((noinline)) void scalanative_threadContext_resync(void) {
    ThreadContext_setRegister(
        scalanative_threadContext_ofThread()->gc.mutatorThread);
}

/* The same for functions that code outside of the runtime can call, see
 * ThreadContext.entryDepth. */
size_t scalanative_threadContext_enterForeign(void) {
    ThreadContext *context = scalanative_threadContext_ofThread();
    context->entryDepth++;
    return enterWith(context);
}

void scalanative_threadContext_leaveForeign(size_t caller) {
    scalanative_threadContext_ofThread()->entryDepth--;
    scalanative_threadContext_leave(caller);
}

#endif
