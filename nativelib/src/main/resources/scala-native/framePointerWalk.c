#ifdef SCALANATIVE_FRAME_POINTERS

#if !defined(__aarch64__) && !defined(__x86_64__)
#error "Frame pointer walk supports aarch64 and x86_64 only"
#endif

#if defined(__x86_64__) && !defined(__APPLE__)
// Foreign code may not keep frame pointers, see handOffToLibunwind
#define SCALANATIVE_FRAME_POINTER_HANDOFF 1
#ifndef _GNU_SOURCE
#define _GNU_SOURCE
#endif
#include <link.h>
#include "platform/posix/libunwind/libunwind.h"
#endif

#include <stddef.h>
#include <stdint.h>
#include "gc/shared/ThreadUtil.h"
#include "nativeThreadTLS.h"
#include "stackOverflowGuards.h"

/*
 * Stack trace capture by walking frame records {caller's frame pointer,
 * return address}.
 *
 * The walk stays on the stack described by ThreadInfo, the coroutine stack on
 * a virtual thread: each record must be above the previous one and below the
 * stack bottom. A null frame pointer or return address ends it, as at the C
 * thread entry and the coroutine entry in delimcc/switch.S. Any other record,
 * e.g. on a signal stack, returns -1 and the caller uses libunwind.
 */

#define MAX_FRAMES 1024 // StackTrace.MaxFrames

// The caller copies the first `count` entries out
static SN_ThreadLocal uintptr_t frames[MAX_FRAMES];

static inline uintptr_t stripPointerAuthentication(uintptr_t pc) {
#if defined(__aarch64__)
    // Return addresses can be signed (distribution glibc, macOS libsystem).
    // xpaclri is a hint: a no-op on cores without pointer authentication.
    register uintptr_t x30 __asm__("x30") = pc;
    __asm__("hint #7" : "+r"(x30)); // xpaclri
    return x30;
#else
    return pc;
#endif
}

#ifdef SCALANATIVE_FRAME_POINTER_HANDOFF
/* x86_64 Linux: system libraries are usually built without frame pointers.
 * A frame of such a function leaves rbp holding whatever it was used for, so
 * past its return address the frame records cannot be trusted. Frames are
 * walked while their return address is in the executable segments of our own
 * image, all of it compiled with frame pointers; at the first one outside,
 * libunwind continues from that frame. */
static uintptr_t ownTextStart, ownTextEnd;

static void ownImageAnchor(void) {}

static int findOwnText(struct dl_phdr_info *info, size_t size, void *data) {
    uintptr_t anchor = (uintptr_t)&ownImageAnchor;
    for (int i = 0; i < info->dlpi_phnum; i++) {
        const ElfW(Phdr) *ph = &info->dlpi_phdr[i];
        if (ph->p_type != PT_LOAD || !(ph->p_flags & PF_X))
            continue;
        uintptr_t start = info->dlpi_addr + ph->p_vaddr;
        uintptr_t end = start + ph->p_memsz;
        if (anchor >= start && anchor < end) {
            ownTextEnd = end;
            __atomic_store_n(&ownTextStart, start, __ATOMIC_RELEASE);
            return 1;
        }
    }
    return 0;
}

static inline int isOwnCode(uintptr_t pc) {
    uintptr_t start = __atomic_load_n(&ownTextStart, __ATOMIC_ACQUIRE);
    if (start == 0) {
        dl_iterate_phdr(findOwnText, NULL);
        start = __atomic_load_n(&ownTextStart, __ATOMIC_ACQUIRE);
    }
    return pc >= start && pc < ownTextEnd;
}

/* The frames below the thread's first own frame (glibc's thread start or
 * __libc_start_main) do not change while the thread lives: they are unwound
 * once and copied afterwards. Only a tail without own frames is kept, which
 * leaves callbacks through foreign code, e.g. qsort, to libunwind. */
#define MAX_TAIL 16
static SN_ThreadLocal uintptr_t *tailRecord, tailPc, tailCallerFp;
static SN_ThreadLocal int tailCount;
static SN_ThreadLocal uintptr_t tail[MAX_TAIL];

/* Continues with libunwind from the frame whose return address `pc` is stored
 * in `record`. Returns the new count, or -1 when libunwind cannot start. */
static __attribute__((noinline)) int
handOffToLibunwind(uintptr_t *record, uintptr_t pc, int count) {
    if (record == tailRecord && pc == tailPc && record[0] == tailCallerFp) {
        for (int i = 0; i < tailCount && count < MAX_FRAMES; i++)
            frames[count++] = tail[i];
        return count;
    }
    unw_context_t context;
    unw_cursor_t cursor;
    if (unw_getcontext(&context) < 0 || unw_init_local(&cursor, &context) < 0)
        return -1;
    // The caller's state on return: its stack pointer is just above the
    // record, rbp is the one the callee saved. Other callee-saved registers
    // are not known, CFI of the remaining frames rarely needs them.
    unw_set_reg(&cursor, UNW_X86_64_RSP, (unw_word_t)(record + 2));
    unw_set_reg(&cursor, UNW_X86_64_RBP, (unw_word_t)record[0]);
    // pc - 1: the call, as unw_step looks up return addresses
    if (unw_set_reg(&cursor, UNW_REG_IP, (unw_word_t)(pc - 1)) < 0)
        return -1;
    int start = count, foreignOnly = 1, ended = 0;
    while (count < MAX_FRAMES) {
        if (unw_step(&cursor) <= 0) {
            ended = 1;
            break;
        }
        unw_word_t ip;
        if (unw_get_reg(&cursor, UNW_REG_IP, &ip) == 0) {
            frames[count++] = ip;
            if (isOwnCode(ip))
                foreignOnly = 0;
        }
    }
    if (ended && foreignOnly && count - start <= MAX_TAIL) {
        tailCount = count - start;
        for (int i = 0; i < tailCount; i++)
            tail[i] = frames[start + i];
        tailPc = pc;
        tailCallerFp = record[0];
        tailRecord = record;
    }
    return count;
}
#endif

/* Stores the return addresses above the caller in a buffer of the thread
 * and points `out` to it. Returns their count, or -1 if the records cannot be
 * trusted. Never inlined: the record it skips first is its own. */
__attribute__((noinline)) int scalanative_frame_pointer_walk(uintptr_t **out) {
    uintptr_t *record = __builtin_frame_address(0);
    if (!isOnThreadStack(&currentThreadInfo, record))
        return -1;
    uintptr_t bottom = (uintptr_t)currentThreadInfo.stackBottom;

    int count = 0;
    for (;;) {
        uintptr_t next = record[0];
        if (next == 0)
            break;
        if (next <= (uintptr_t)record || (next & (sizeof(uintptr_t) - 1)) ||
            next > bottom - 2 * sizeof(uintptr_t))
            return -1;
        record = (uintptr_t *)next;
        uintptr_t pc = stripPointerAuthentication(record[1]);
        if (pc == 0 || count == MAX_FRAMES)
            break;
        frames[count++] = pc;
#ifdef SCALANATIVE_FRAME_POINTER_HANDOFF
        if (!isOwnCode(pc)) {
            count = handOffToLibunwind(record, pc, count);
            if (count < 0)
                return -1;
            break;
        }
#endif
    }
    *out = frames;
    return count;
}

#else

#include <stdint.h>

// Frame pointers are not kept, see Config.keepsFramePointers
int scalanative_frame_pointer_walk(uintptr_t **out) { return -1; }

#endif
