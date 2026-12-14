#if defined(SCALANATIVE_GC_COMMIX)

#include "State.h"

Heap heap = {};
BlockAllocator blockAllocator = {};
_Atomic(MutatorThreads) mutatorThreads = NULL;
atomic_int_fast32_t mutatorThreadsCount = 0;
GC_Roots *customRoots = NULL;

#endif
