#include <stddef.h>
#include "gc/shared/ThreadContext.h"

/* Calls emitted in Scala functions that are entered from C, see
 * gc/shared/ThreadContext.h. */

#ifdef SCALANATIVE_THREAD_CONTEXT_REGISTER
size_t scalanative_threadContext_enter(void) {
    size_t caller = (size_t)ThreadContext_get();
    ThreadContext_reload();
    return caller;
}

void scalanative_threadContext_leave(size_t caller) {
    ThreadContext_set((void *)caller);
}
#else
size_t scalanative_threadContext_enter(void) { return 0; }
void scalanative_threadContext_leave(size_t caller) { (void)caller; }
#endif
