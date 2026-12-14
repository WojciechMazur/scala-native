#ifndef NATIVE_THREAD_TLS_H
#define NATIVE_THREAD_TLS_H

#include <stddef.h>
#include <stdbool.h>
#include <stdint.h>
#include "gc/shared/ThreadUtil.h"
#include "threadContext.h"

#ifndef _WIN32
#define SCALANATIVE_THREAD_ALT_STACK
#endif

#define currentThreadInfo (ThreadContext_current()->threadInfo)

void scalanative_assignCurrentThread(JavaThread thread,
                                     NativeThread nativeThread);
JavaThread scalanative_currentThread();
/* The identifier the OS gives to the calling thread, as debuggers and system
 * tools show it; 0 where there is none. */
uint64_t scalanative_currentOSThreadId(void);
NativeThread scalanative_currentNativeThread();
ThreadInfo *scalanative_currentThreadInfo();
void scalanative_setupCurrentThreadInfo(void *stackBottom, int32_t stackSize,
                                        bool isMainThread);
/* Discover actual OS-thread bounds without modifying currentThreadInfo or
 * approximating unknown stacks. The caller may publish the result after
 * acquiring runtime ownership. Does not install guards or signal stacks. */
bool scalanative_detectExternalThreadStack(ThreadInfo *info);

size_t scalanative_mainThreadMaxStackSize();

#endif
