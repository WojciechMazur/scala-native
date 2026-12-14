#if defined(SCALANATIVE_GC_IMMIX)

#include "State.h"

Heap heap = {};
Stack stack = {};
Stack weakRefStack = {};
BlockAllocator blockAllocator = {};
_Atomic(MutatorThreads) mutatorThreads = NULL;
SN_ThreadLocal MutatorThread *currentMutatorThread = NULL;

#ifdef SCALANATIVE_THREAD_CONTEXT_REGISTER
// Never inlined: a caller resumed on another thread must not keep the address
// of the thread-local.
NOINLINE void *scalanative_GC_threadContext(void) {
    return currentMutatorThread;
}
#endif
GC_Roots *customRoots = NULL;

// For tests: whether `object` is what the allocator of the current thread
// handed out last. Reads the thread-local in its own frame, so it is right
// also where a caller would not be (#5149).
NOINLINE bool scalanative_GC_isLastAllocationOfCurrentThread(void *object) {
    MutatorThread *thread = currentMutatorThread;
    if (thread == NULL)
        return false;
    uintptr_t cursor = (uintptr_t)thread->allocator.cursor;
    return cursor > (uintptr_t)object && cursor - (uintptr_t)object <= 128;
}

#endif
