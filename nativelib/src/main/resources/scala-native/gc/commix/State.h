#ifndef IMMIX_STATE_H
#define IMMIX_STATE_H

#include "Heap.h"
#include "BlockAllocator.h"
#include "shared/ThreadUtil.h"
#include "MutatorThread.h"
#include "immix_commix/GCRoots.h"

extern Heap heap;
extern BlockAllocator blockAllocator;
extern _Atomic(MutatorThreads) mutatorThreads;
extern atomic_int_fast32_t mutatorThreadsCount;
#define currentMutatorThread (ThreadContext_current()->gc.mutatorThread)
/* In functions that only Scala code calls, see threadContext.h. */
#define MutatorThread_ofScalaCaller()                                          \
    (ThreadContext_ofScalaCaller()->gc.mutatorThread)
extern GC_Roots *customRoots;

#endif // IMMIX_STATE_H
