#include <stddef.h>
#include "gc/shared/ThreadContext.h"

/* Calls emitted in Scala functions that are entered from C, see
 * gc/shared/ThreadContext.h. */

#ifdef SCALANATIVE_THREAD_CONTEXT_REGISTER
// Token returned by `enter` when the caller already had the context of this
// thread in the register: it is Scala code, or runtime code called from it.
// The function may be suspended and resumed on another thread before it
// returns, so `leave` must not bring that value back. The token is the address
// of a private object, a value no caller can have in the register.
static const char reloadOnLeaveTag;
#define RELOAD_ON_LEAVE ((size_t)&reloadOnLeaveTag)

size_t scalanative_threadContext_enter(void) {
    void *caller = ThreadContext_get();
    void *context = scalanative_GC_threadContext();
    ThreadContext_set(context);
    if (context != NULL && caller == context)
        return RELOAD_ON_LEAVE;
    return (size_t)caller;
}

void scalanative_threadContext_leave(size_t caller) {
    if (caller == RELOAD_ON_LEAVE)
        ThreadContext_reload();
    else
        ThreadContext_set((void *)caller);
}
#else
size_t scalanative_threadContext_enter(void) { return 0; }
void scalanative_threadContext_leave(size_t caller) { (void)caller; }
#endif
