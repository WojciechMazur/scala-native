#ifndef COMMIX_THREAD_UTIL_H
#define COMMIX_THREAD_UTIL_H

#include "shared/GCTypes.h"
#include <stdbool.h>

#ifdef _WIN32
#define WIN32_LEAN_AND_MEAN
#include <windows.h>
#else
#include <pthread.h>
#include <semaphore.h>
#include <sched.h>
#include <unistd.h>
#include <fcntl.h>
#endif

#ifndef SCALANATIVE_MULTITHREADING_ENABLED
#define SN_ThreadLocal
#else
#if __STDC_VERSION__ >= 201112L
// TODO Use tls_model hints when building application, but not when creating
// library #define TLS_MODEL_ATTR __attribute__((tls_model("local-exec")))
#define SN_ThreadLocal _Thread_local
#elif defined(_MSC_VER)
#define SN_ThreadLocal __declspec(thread)
#elif defined(__GNUC__) || defined(__clang__)
#define SN_ThreadLocal __thread
#else
#error Unable to create thread local storage
#endif
#endif // SCALANATIVE_MULTITHREADING_ENABLED

/* Thread-locals of the runtime.
 *
 * A Scala function may be resumed on another thread after a continuation
 * suspend, while LLVM computes the address of a thread-local only once per
 * function. C code inlined into such a function by LTO would keep using the
 * thread-local of the thread the function started on (#5149). In these builds
 * the address is taken in a function that is never inlined; other builds
 * access the variable directly.
 *
 *   SN_THREAD_LOCAL_DECLARE(int, depth);          // in a header, if shared
 *   SN_THREAD_LOCAL_DEFINE_AS(SN_ThreadLocal, static, int, depth, 0);
 *   #define depth SN_THREAD_LOCAL(depth)           // then used as a variable
 */
#ifdef SCALANATIVE_THREAD_LOCALS_OUT_OF_LINE
#define SN_THREAD_LOCAL_DECLARE(type, name) type *name##_threadLocal(void)
// Volatile: calls on both sides of a suspend must not be merged
#define SN_THREAD_LOCAL_DEFINE_AS(threadLocal, linkage, type, name, ...)       \
    static threadLocal type name##_storage = __VA_ARGS__;                      \
    linkage __attribute__((noinline)) type *name##_threadLocal(void) {         \
        type *volatile address = &name##_storage;                              \
        return address;                                                        \
    }
#define SN_THREAD_LOCAL(name) (*name##_threadLocal())
#else
#define SN_THREAD_LOCAL_DECLARE(type, name)                                    \
    extern SN_ThreadLocal type name##_storage
#define SN_THREAD_LOCAL_DEFINE_AS(threadLocal, linkage, type, name, ...)       \
    linkage threadLocal type name##_storage = __VA_ARGS__
#define SN_THREAD_LOCAL(name) name##_storage
#endif

typedef void *(*routine_fn)(void *);
#ifdef _WIN32
typedef HANDLE thread_t;
typedef DWORD thread_id;
typedef HANDLE mutex_t;
typedef HANDLE semaphore_t;
typedef SRWLOCK rwlock_t;
typedef int pid_t;
#else
typedef pthread_t thread_t;
typedef pthread_t thread_id;
typedef pthread_mutex_t mutex_t;
typedef pthread_rwlock_t rwlock_t;
typedef sem_t *semaphore_t;
#endif

bool thread_create(thread_t *ref, routine_fn routine, void *data);
thread_id thread_getid();
bool thread_equals(thread_id l, thread_id r);
void thread_yield();

pid_t process_getid();

bool mutex_init(mutex_t *ref);
bool mutex_lock(mutex_t *ref);
bool mutex_tryLock(mutex_t *ref);
bool mutex_unlock(mutex_t *ref);

bool semaphore_open(semaphore_t *ref, char *name, unsigned int initValue);
bool semaphore_wait(semaphore_t ref);
bool semaphore_unlock(semaphore_t ref);

bool rwlock_init(rwlock_t *ref);
bool rwlock_lockRead(rwlock_t *ref);
bool rwlock_tryLockRead(rwlock_t *ref);
bool rwlock_lockWrite(rwlock_t *ref);
bool rwlock_unlockRead(rwlock_t *ref);
bool rwlock_unlockWrite(rwlock_t *ref);

#endif // COMMIX_THREAD_UTIL_H
