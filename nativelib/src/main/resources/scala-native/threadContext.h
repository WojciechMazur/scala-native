#ifndef SCALANATIVE_THREAD_CONTEXT_H
#define SCALANATIVE_THREAD_CONTEXT_H

#include <stdint.h>
#include "gc/shared/ThreadUtil.h"

/* Builds with SCALANATIVE_THREAD_CONTEXT_REGISTER run Scala code with the
 * GC's state of the thread, its MutatorThread, in a reserved register that no
 * frame saves. Allocation inlined into Scala code reads it there instead of a
 * thread-local, whose address a function could keep after a continuation
 * resumed it on another thread (#5149). Other runtime state stays in
 * thread-locals: generated code never inlines C into Scala code, and a
 * continuation is not suspended below a C frame, see entryDepth. A C function
 * that Scala code calls must not return the address of a thread-local without
 * a memory access: LLVM would merge its calls across a suspend. */
struct MutatorThread;

#ifdef SCALANATIVE_THREAD_CONTEXT_REGISTER
#if defined(__aarch64__)
register struct MutatorThread *scalanative_threadContextRegister __asm__("x28");
#else
#error "No thread context register on this target"
#endif

// In functions that only Scala code calls
#ifdef SCALANATIVE_THREAD_CONTEXT_CHECKS
void scalanative_threadContext_check(struct MutatorThread *);
#define ThreadContext_mutatorOfScalaCaller(threadLocal)                        \
    (scalanative_threadContext_check(scalanative_threadContextRegister),       \
     scalanative_threadContextRegister)
#else
#define ThreadContext_mutatorOfScalaCaller(threadLocal)                        \
    scalanative_threadContextRegister
#endif

/* Loads the register after the GC registered the thread. Only for code that
 * Scala code calls: the caller of a foreign frame keeps its own value. */
void scalanative_threadContext_resync(void);

/* Scala functions on the stack that foreign code called. Their callers may
 * restore the register they saved, so a continuation is not suspended below
 * one: it could resume on another thread. Never inlined. */
uintptr_t *scalanative_threadContext_entryDepth(void);
#else
#define ThreadContext_mutatorOfScalaCaller(threadLocal) (threadLocal)
#define scalanative_threadContext_resync()
#endif // SCALANATIVE_THREAD_CONTEXT_REGISTER

#endif // SCALANATIVE_THREAD_CONTEXT_H
