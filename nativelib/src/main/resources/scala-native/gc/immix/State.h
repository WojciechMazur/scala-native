#ifndef IMMIX_STATE_H
#define IMMIX_STATE_H

#include "Heap.h"
#include "shared/ThreadUtil.h"
#include "shared/ThreadContext.h"
#include "MutatorThread.h"
#include "immix_commix/GCRoots.h"
#include "stddef.h"

extern Heap heap;
extern Stack stack;
extern Stack weakRefStack;
extern BlockAllocator blockAllocator;
extern _Atomic(MutatorThreads) mutatorThreads;
extern SN_ThreadLocal MutatorThread *currentMutatorThread;
extern GC_Roots *customRoots;

/* The mutator thread of the caller, in functions that only Scala code calls:
 * read from the context register where there is one, see
 * shared/ThreadContext.h. */
#ifdef SCALANATIVE_THREAD_CONTEXT_REGISTER
#define MutatorThread_ofScalaCaller() ((MutatorThread *)ThreadContext_get())
#else
#define MutatorThread_ofScalaCaller() currentMutatorThread
#endif

#endif // IMMIX_STATE_H
