#ifndef SCALANATIVE_THREAD_CONTEXT_H
#define SCALANATIVE_THREAD_CONTEXT_H

/* The context of the current thread, kept in a reserved register.
 *
 * Builds that define SCALANATIVE_THREAD_CONTEXT_REGISTER reserve one register
 * in generated code and in the runtime (-ffixed-<register>). While Scala code
 * runs, it holds what the GC returns from scalanative_GC_threadContext for the
 * thread, so the allocation fast path addresses the allocator of the thread
 * relative to the register. Unlike the address of a thread-local, the
 * optimizer cannot keep it across a continuation suspend that resumes on
 * another thread (#5149): the register is read at every use, and the resume
 * reloads it.
 *
 * The register is callee-saved in the C ABI: code that does not know about it
 * preserves it across calls, but may hold its own values in it while it calls
 * back. It is therefore meaningful only in functions called, directly or
 * through the runtime, from Scala code:
 *  - a Scala function entered from C loads it and restores the value of its
 *    caller when it returns (scalanative_threadContext_enter / _leave);
 *  - code that can run on behalf of foreign code (signal handlers, thread
 *    start and exit, attaching of external threads) uses the thread-local.
 */
#ifdef SCALANATIVE_THREAD_CONTEXT_REGISTER

#if defined(__aarch64__)
register void *scalanative_threadContextRegister __asm__("x28");
#define SN_THREAD_CONTEXT_MOVE "mov x28, %0"
#elif defined(__x86_64__)
register void *scalanative_threadContextRegister __asm__("r15");
#define SN_THREAD_CONTEXT_MOVE "movq %0, %%r15"
#else
#error "No thread context register on this target"
#endif

#define ThreadContext_get() scalanative_threadContextRegister

// Not an assignment to the register variable: LLVM before 19 saves and
// restores a reserved callee-saved register around a function that assigns
// it, which undoes the assignment.
static inline __attribute__((always_inline)) void ThreadContext_set(void *ctx) {
    __asm__ volatile(SN_THREAD_CONTEXT_MOVE : : "r"(ctx));
}

// The context of the current thread as the GC knows it, NULL if it has none.
void *scalanative_GC_threadContext(void);

// After a switch to a stack that may have last run on another thread.
static inline __attribute__((always_inline)) void ThreadContext_reload(void) {
    ThreadContext_set(scalanative_GC_threadContext());
}

#else
#define ThreadContext_reload() ((void)0)
#endif // SCALANATIVE_THREAD_CONTEXT_REGISTER

#endif // SCALANATIVE_THREAD_CONTEXT_H
