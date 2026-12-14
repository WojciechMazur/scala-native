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

void scalanative_threadContext_check(ThreadContext *inRegister) {
    if (inRegister != scalanative_threadContext_ofThread()) {
        fprintf(stderr, "Fatal error: the thread context register does not "
                        "hold the context of the current thread\n");
        abort();
    }
}

/* Token returned by `enter` when the caller already had the context of this
 * thread in the register: it is Scala code, or runtime code called from it.
 * The function may be suspended and resumed on another thread before it
 * returns, so `leave` must not bring that value back. The token is the
 * address of a private object, a value no caller can have in the register. */
static const char reloadOnLeaveTag;
#define RELOAD_ON_LEAVE ((size_t)&reloadOnLeaveTag)

/* Called first in a Scala function that is entered from C, with the result
 * passed to `leave` when it returns or throws. */
size_t scalanative_threadContext_enter(void) {
    ThreadContext *caller = scalanative_threadContextRegister;
    ThreadContext *context = scalanative_threadContext_ofThread();
    ThreadContext_setRegister(context);
    return caller == context ? RELOAD_ON_LEAVE : (size_t)caller;
}

void scalanative_threadContext_leave(size_t caller) {
    if (caller == RELOAD_ON_LEAVE)
        ThreadContext_setRegister(scalanative_threadContext_ofThread());
    else
        ThreadContext_setRegister((ThreadContext *)caller);
}

/* The same for functions that code outside of the runtime can call, see
 * ThreadContext_entryDepth. */
size_t scalanative_threadContext_enterForeign(void) {
    scalanative_threadContext_ofThread()->entryDepth++;
    return scalanative_threadContext_enter();
}

void scalanative_threadContext_leaveForeign(size_t caller) {
    scalanative_threadContext_ofThread()->entryDepth--;
    scalanative_threadContext_leave(caller);
}

#endif
