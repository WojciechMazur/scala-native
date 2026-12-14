#ifndef IMMIX_STATE_H
#define IMMIX_STATE_H

#include "Heap.h"
#include "shared/ThreadUtil.h"
#include "threadContext.h"
#include "MutatorThread.h"
#include "immix_commix/GCRoots.h"
#include "stddef.h"

extern Heap heap;
extern Stack stack;
extern Stack weakRefStack;
extern BlockAllocator blockAllocator;
extern _Atomic(MutatorThreads) mutatorThreads;
#define currentMutatorThread (ThreadContext_current()->gc.mutatorThread)
extern GC_Roots *customRoots;

/* In functions that only Scala code calls, see threadContext.h. */
#define MutatorThread_ofScalaCaller()                                          \
    (ThreadContext_ofScalaCaller()->gc.mutatorThread)

#endif // IMMIX_STATE_H
