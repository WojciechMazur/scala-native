#ifndef _WIN32
// For the registers in ucontext.h
#if defined(__APPLE__) && !defined(_XOPEN_SOURCE)
#define _XOPEN_SOURCE 700
#elif defined(__linux__) && !defined(_GNU_SOURCE)
#define _GNU_SOURCE
#endif
#include "SignalDiagnostics.h"
#include "StackTrace.h"
#include "string_constants.h"
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#ifndef __OpenBSD__ // declares ucontext_t in signal.h
#include <ucontext.h>
#endif
#include <unistd.h>

extern uint64_t scalanative_currentOSThreadId(void);

static bool faultRegisters(const ucontext_t *uc, uintptr_t *pc, uintptr_t *sp) {
    if (uc == NULL)
        return false;
#if defined(__APPLE__) && defined(__aarch64__)
    *pc = uc->uc_mcontext->__ss.__pc;
    *sp = uc->uc_mcontext->__ss.__sp;
#elif defined(__APPLE__) && defined(__x86_64__)
    *pc = uc->uc_mcontext->__ss.__rip;
    *sp = uc->uc_mcontext->__ss.__rsp;
#elif defined(__linux__) && defined(__aarch64__)
    *pc = uc->uc_mcontext.pc;
    *sp = uc->uc_mcontext.sp;
#elif defined(__linux__) && defined(__x86_64__)
    *pc = uc->uc_mcontext.gregs[REG_RIP];
    *sp = uc->uc_mcontext.gregs[REG_RSP];
#else
    return false;
#endif
    return true;
}

static bool isSentByProcess(const siginfo_t *info) {
#ifdef SI_TKILL
    if (info->si_code == SI_TKILL)
        return true;
#endif
    return info->si_code == SI_USER || info->si_code == SI_QUEUE;
}

void scalanative_endWithSignal(int sig, const siginfo_t *info, void *context) {
    // Written at once: no stdio lock, lines of other threads do not mix in
    char line[256];
    int length = snprintf(line, sizeof(line),
                          "%s Unhandled signal %d, code=%d, pid=%d, tid=%llu",
                          SN_ERROR_PREFIX, sig, info->si_code, (int)getpid(),
                          (unsigned long long)scalanative_currentOSThreadId());
    // The sender and the address share memory in siginfo_t
    if (!isSentByProcess(info))
        length += snprintf(line + length, sizeof(line) - length, ", si_addr=%p",
                           info->si_addr);
    else if (info->si_pid != 0) // OpenBSD does not fill in the sender
        length += snprintf(line + length, sizeof(line) - length,
                           ", sender pid=%d, sender uid=%u", (int)info->si_pid,
                           (unsigned)info->si_uid);
    uintptr_t pc, sp;
    if (faultRegisters(context, &pc, &sp))
        length += snprintf(line + length, sizeof(line) - length,
                           ", pc=%p, sp=%p", (void *)pc, (void *)sp);
    line[length++] = '\n';
    ssize_t written = write(STDERR_FILENO, line, length);
    (void)written;

    StackTrace_PrintStackTrace();
    // Not before the trace: other threads may still hit GC safepoint traps
    signal(sig, SIG_DFL);
    raise(sig);
}
#endif
