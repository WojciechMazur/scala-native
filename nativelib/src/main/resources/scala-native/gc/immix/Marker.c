#if defined(SCALANATIVE_GC_IMMIX)
#include "immix_commix/ObjectTracer.h"
#include <stdint.h>
#include <stdio.h>
#include <setjmp.h>
#include "Marker.h"
#include "immix_commix/Object.h"
#include "State.h"
#include "immix_commix/datastructures/Stack.h"
#include "immix_commix/headers/ObjectHeader.h"
#include "immix_commix/References.h"
#include "Block.h"
#include "shared/GCTypes.h"
#include <stdatomic.h>
#include "shared/ThreadUtil.h"
#include "stackOverflowGuards.h"

#ifdef _WIN32
// REPRO diagnostics: report stack scan ranges that are not plain readable
// memory of one reservation, before scanning them.
#include <stdatomic.h>
typedef LONG(NTAPI *ReproNtQueryInformationThread)(HANDLE, int, PVOID, ULONG,
                                                   PULONG);
typedef struct {
    LONG exitStatus;
    PVOID tebBaseAddress;
    PVOID clientIdProcess;
    PVOID clientIdThread;
    ULONG_PTR affinityMask;
    LONG priority;
    LONG basePriority;
} ReproThreadBasicInformation;

static atomic_int reproReports = 0;

static void Repro_teb(HANDLE thread, void **base, void **limit,
                      void **dealloc) {
    static ReproNtQueryInformationThread query = NULL;
    *base = *limit = *dealloc = NULL;
    if (query == NULL)
        query = (ReproNtQueryInformationThread)GetProcAddress(
            GetModuleHandleA("ntdll.dll"), "NtQueryInformationThread");
    ReproThreadBasicInformation info;
    if (query == NULL || thread == NULL ||
        query(thread, 0, &info, sizeof(info), NULL) != 0 ||
        info.tebBaseAddress == NULL)
        return;
    NT_TIB *tib = (NT_TIB *)info.tebBaseAddress;
    *base = tib->StackBase;
    *limit = tib->StackLimit;
    *dealloc = *(void **)((char *)tib + 0x1478);
}

static void Repro_write(const char *buffer, int n, size_t size) {
    DWORD written;
    if (n > 0)
        WriteFile(GetStdHandle(STD_ERROR_HANDLE), buffer,
                  (DWORD)(n < (int)size ? n : (int)size - 1), &written, NULL);
}

static void Repro_checkScan(MutatorThread *thread, word_t **stackTop,
                            word_t **initialBottom, word_t **scanBottom,
                            StackScanRange *ranges, int nRanges) {
    for (int i = 0; i < nRanges; i++) {
        char *from = (char *)ranges[i].from;
        char *to = (char *)ranges[i].to;
        if (from >= to)
            continue;
        MEMORY_BASIC_INFORMATION first;
        if (VirtualQuery(from, &first, sizeof(first)) == 0)
            continue;
        char *bad = NULL;
        MEMORY_BASIC_INFORMATION badInfo;
        for (char *p = from; p < to;) {
            MEMORY_BASIC_INFORMATION mbi;
            if (VirtualQuery(p, &mbi, sizeof(mbi)) == 0) {
                bad = p;
                memset(&badInfo, 0, sizeof(badInfo));
                break;
            }
            DWORD prot = mbi.Protect & 0xff;
            if (mbi.State != MEM_COMMIT || (mbi.Protect & PAGE_GUARD) ||
                prot == PAGE_NOACCESS || prot == 0 ||
                mbi.AllocationBase != first.AllocationBase) {
                bad = p;
                badInfo = mbi;
                break;
            }
            p = (char *)mbi.BaseAddress + mbi.RegionSize;
        }
        if (bad == NULL)
            continue;
        if (atomic_fetch_add(&reproReports, 1) >= 20)
            return;
        ThreadInfo *ti = thread->threadInfo;
        void *tebBase, *tebLimit, *tebDealloc;
        Repro_teb(thread->threadHandle, &tebBase, &tebLimit, &tebDealloc);
        char buffer[1024];
        int n = snprintf(
            buffer, sizeof(buffer),
            "[REPRO SCAN] mutator=%p tid=%lu state=%d inHost=%d "
            "savedTop=%p stackTop=%p initialBottom=%p scanBottom=%p "
            "range[%d/%d]=%p..%p size=%llu "
            "ti=%p ti.top=%p ti.bottom=%p ti.size=%llu ti.max=%llu "
            "ti.guard=%p ti.guardLow=%p ti.guardOpen=%d ti.main=%d "
            "teb.base=%p teb.limit=%p teb.dealloc=%p "
            "range.alloc=%p bad=%p bad.base=%p bad.size=%llu bad.alloc=%p "
            "bad.state=%lx bad.protect=%lx gc.tid=%lu\n",
            (void *)thread, (unsigned long)GetThreadId(thread->threadHandle),
            (int)atomic_load(&thread->state), (int)atomic_load(&thread->inHost),
            (void *)atomic_load(&thread->stackTop), (void *)stackTop,
            (void *)initialBottom, (void *)scanBottom, i, nRanges, from, to,
            (unsigned long long)(to - from), (void *)ti,
            ti ? ti->stackTop : NULL, ti ? ti->stackBottom : NULL,
            ti ? (unsigned long long)ti->stackSize : 0ULL,
            ti ? (unsigned long long)ti->maxStackSize : 0ULL,
            ti ? ti->stackGuardPage : NULL, ti ? ti->stackGuardLow : NULL,
            ti ? (int)ti->stackGuardOpen : -1, ti ? (int)ti->isMainThread : -1,
            tebBase, tebLimit, tebDealloc, first.AllocationBase, bad,
            badInfo.BaseAddress, (unsigned long long)badInfo.RegionSize,
            badInfo.AllocationBase, (unsigned long)badInfo.State,
            (unsigned long)badInfo.Protect,
            (unsigned long)GetCurrentThreadId());
        Repro_write(buffer, n, sizeof(buffer));
    }
}
#endif

static inline void Marker_markLockWords(Heap *heap, Stack *stack,
                                        Object *object);
static void Marker_markRange(Heap *heap, Stack *stack, word_t **from,
                             word_t **to, const size_t stride);

void Marker_markObject(Heap *heap, Stack *stack, Bytemap *bytemap,
                       Object *object, ObjectMeta *objectMeta) {
    assert(ObjectMeta_IsAllocated(objectMeta));
    assert(object->rtti != NULL);

    Marker_markLockWords(heap, stack, object);
    // Cleared after marking unless something else marks the referent
    if (UNLIKELY(References_deferReferent(Object_ReferenceKind(object))))
        Stack_Push(&weakRefStack, object);

    assert(Object_Size(object) != 0);
    Object_Mark(heap, object, objectMeta);
    Stack_Push(stack, object);
}

static inline void Marker_markField(Heap *heap, Stack *stack, Field_t field) {
    if (Heap_IsWordInHeap(heap, field)) {
        ObjectMeta *fieldMeta = Bytemap_Get(heap->bytemap, field);
        if (ObjectMeta_IsAllocated(fieldMeta)) {
            Object *object = (Object *)field;
            Marker_markObject(heap, stack, heap->bytemap, object, fieldMeta);
        }
    }
}

/* If compiling with enabled lock words check if object monitor is inflated and
 * can be marked. Otherwise, in singlethreaded mode this funciton is no-op
 */
static inline void Marker_markLockWords(Heap *heap, Stack *stack,
                                        Object *object) {
#ifdef USES_LOCKWORD
    if (object != NULL) {
        Field_t rttiLock = object->rtti->rt.lockWord;
        if (Field_isInflatedLock(rttiLock)) {
            Marker_markField(heap, stack, Field_allignedLockRef(rttiLock));
        }

        Field_t objectLock = object->lockWord;
        if (Field_isInflatedLock(objectLock)) {
            Field_t field = Field_allignedLockRef(objectLock);
            Marker_markField(heap, stack, field);
        }
    }
#endif
}

void Marker_markConservative(Heap *heap, Stack *stack, word_t *address) {
    assert(Heap_IsWordInHeap(heap, address));
    Object *object = Object_GetUnmarkedObject(heap, address);
    Bytemap *bytemap = heap->bytemap;
    if (object != NULL) {
        ObjectMeta *objectMeta = Bytemap_Get(bytemap, (word_t *)object);
        if (ObjectMeta_IsAllocated(objectMeta)) {
            Marker_markObject(heap, stack, bytemap, object, objectMeta);
        }
    }
}

// What the callbacks of shared/GCHooks.h scan into.
typedef struct ScanContext {
    Heap *heap;
    Stack *stack;
} ScanContext;

static void Marker_scanRange(void *ctx, void *low, void *high) {
    ScanContext *context = ctx;
    Marker_markRange(context->heap, context->stack, (word_t **)low,
                     (word_t **)high, sizeof(word_t));
}

void Marker_Mark(Heap *heap, Stack *stack) {
    Bytemap *bytemap = heap->bytemap;
    while (!Stack_IsEmpty(stack)) {
        Object *object = Stack_Pop(stack);
        const Rtti *rtti = object->rtti;
        if (Object_IsArray(object)) {
            ArrayHeader *arrayHeader = (ArrayHeader *)object;
            if (Rtti_ArrayScan(rtti) == RTTI_ARRAY_SCAN_REFERENCES) {
                const size_t length = arrayHeader->length;
                word_t **fields = (word_t **)(arrayHeader + 1);
                for (int i = 0; i < length; i++) {
                    Marker_markField(heap, stack, fields[i]);
                }
            } else if (Rtti_ArrayScan(rtti) == RTTI_ARRAY_SCAN_CONSERVATIVE) {
                int8_t *start = (int8_t *)(arrayHeader + 1);
                size_t bytesLength = BlobArray_ScannableLimit(arrayHeader);
                size_t wordsLength =
                    (bytesLength + sizeof(word_t) - 1) / sizeof(word_t);
                int8_t *end = start + wordsLength * sizeof(word_t);
                Marker_markRange(heap, stack, (word_t **)start, (word_t **)end,
                                 sizeof(word_t));
            }
            // non-object arrays do not contain pointers
        } else {
            int32_t *refFieldOffsets = object->rtti->refFieldOffsets;
            int i = 0;
            for (; refFieldOffsets[i] != LAST_FIELD_OFFSET; i++) {
                size_t fieldOffset = (size_t)refFieldOffsets[i];
                Field_t *fieldRef = (Field_t *)((int8_t *)object + fieldOffset);
                Marker_markField(heap, stack, *fieldRef);
            }
            // Raw pointer fields that may point into the heap
            for (i++; refFieldOffsets[i] != LAST_FIELD_OFFSET; i++) {
                word_t *rawPtr =
                    *(word_t **)((int8_t *)object + refFieldOffsets[i]);
                if (Heap_IsWordInHeap(heap, rawPtr)) {
                    Marker_markConservative(heap, stack, rawPtr);
                }
            }
            if (UNLIKELY(References_markSoftReferent(Rtti_ReferenceKind(rtti))))
                Marker_markField(heap, stack, References_softReferent(object));
            if (UNLIKELY(Rtti_HasFlag(rtti, RTTI_FLAG_HAS_OBJECT_TRACER))) {
                // Not set before the first owner registers it
                GC_ObjectTracerFn *trace = atomic_load(&ObjectTracer_trace);
                if (trace != NULL) {
                    ScanContext context = {heap, stack};
                    trace((void **)object->fields, Marker_scanRange, &context);
                }
            }
        }
    }
}

NO_SANITIZE static void Marker_markRange(Heap *heap, Stack *stack,
                                         word_t **from, word_t **to,
                                         const size_t stride) {
    assert(from != NULL);
    assert(to != NULL);
    if (from > to) {
        word_t **tmp = from;
        from = to;
        to = tmp;
    }
    // Align start address
    const intptr_t alignmentMask = ~(sizeof(word_t) - 1);
    ubyte_t *alignedFrom = (ubyte_t *)((intptr_t)from & alignmentMask);
    ubyte_t *alignedTo = (ubyte_t *)((intptr_t)to & alignmentMask);
    if (alignedFrom >= alignedTo) {
        return; // No range to scan
    }
    for (ubyte_t *current = alignedFrom; current < alignedTo;
         current += stride) {
        word_t *addr = *(word_t **)current;
        if (Heap_IsWordInHeap(heap, addr)) {
            Marker_markConservative(heap, stack, addr);
        }
    }
}

NO_SANITIZE void Marker_markProgramStack(MutatorThread *thread, Heap *heap,
                                         Stack *stack) {
    if (atomic_load_explicit(&thread->inHost, memory_order_acquire))
        return;
    word_t **stackBottom = thread->stackBottom;
#ifdef _WIN32
    word_t **reproInitialBottom = stackBottom;
#endif
    word_t **stackTop = NULL;
    do {
        // Can spuriously fail, very rare, yet deadly
        stackTop = MutatorThread_getStackTop(thread, false);
    } while (stackTop == NULL);
    stackBottom = (word_t **)threadStackScanBottom(thread->threadInfo, stackTop,
                                                   stackBottom);
#ifdef SCALANATIVE_THREAD_ALT_STACK
    // Keep the captured SP until stack bounds are known.
    if (thread->threadInfo != NULL && thread->threadInfo->stackTop != NULL &&
        thread->threadInfo->stackBottom != NULL &&
        (isOnSignalHandlerStack(thread->threadInfo, stackTop) ||
         !isOnThreadStack(thread->threadInfo, stackTop))) {
        void *stackScanLimit = threadStackScanableLimit(thread->threadInfo);
        // Host stacks may lack a Scala guard.
        stackTop =
            (word_t **)(stackScanLimit != NULL ? stackScanLimit
                                               : thread->threadInfo->stackTop);
        if (thread->threadInfo->signalHandlerStack != NULL) {
            // Signal stacks can retain managed references.
            word_t **signalHandlerStack =
                (word_t **)thread->threadInfo->signalHandlerStack;
            Marker_markRange(
                heap, stack, signalHandlerStack,
                (word_t **)((char *)signalHandlerStack +
                            thread->threadInfo->signalHandlerStackSize),
                sizeof(word_t));
        }
    }
#endif
    StackScanRange ranges[2];
    int nRanges = threadStackScanableRanges(stackTop, stackBottom,
                                            thread->threadInfo, ranges);
#ifdef _WIN32
    Repro_checkScan(thread, stackTop, reproInitialBottom, stackBottom, ranges,
                    nRanges);
#endif
    for (int i = 0; i < nRanges; i++)
        Marker_markRange(heap, stack, (word_t **)ranges[i].from,
                         (word_t **)ranges[i].to, sizeof(word_t));

    // Mark registers buffer
    size_t registerBufferStride =
#if defined(CAPTURE_SETJMP)
        // Pointers in jmp_bufr might be non word-size aligned
        sizeof(uint32_t);
#else
        sizeof(word_t);
#endif
    Marker_markRange(heap, stack, (word_t **)&thread->registersBuffer,
                     (word_t **)(&thread->registersBuffer + 1),
                     registerBufferStride);
}

void Marker_markCustomRoots(Heap *heap, Stack *stack, GC_Roots *roots) {
    mutex_lock(&roots->modificationLock);
    for (GC_Root *it = roots->head; it != NULL; it = it->next) {
        Marker_markRange(heap, stack, (word_t **)it->range.address_low,
                         (word_t **)it->range.address_high, sizeof(word_t));
    }
    mutex_unlock(&roots->modificationLock);
}

void Marker_MarkRoots(Heap *heap, Stack *stack) {
    atomic_thread_fence(memory_order_seq_cst);

    MutatorThreadNode *head = mutatorThreads;
    MutatorThreads_foreach(mutatorThreads, node) {
        MutatorThread *thread = node->value;
        Marker_markProgramStack(thread, heap, stack);
    }
    Marker_markCustomRoots(heap, stack, customRoots);
    ScanContext context = {heap, stack};
    GCHooks_scanDynamicRoots(Marker_scanRange, &context);
    Marker_Mark(heap, stack);
}

#endif
