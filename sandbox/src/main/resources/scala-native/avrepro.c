// Repro probe: a hardware exception taken with little committed stack left
// below RSP, on a virtual thread stack (one PAGE_GUARD page) vs a platform
// thread stack (guard region sized by SetThreadStackGuarantee).
#ifdef _WIN32
#define WIN32_LEAN_AND_MEAN
#include <windows.h>
#include <malloc.h>
#include <stdint.h>
#include <stdio.h>

static volatile char *faultPage;
static volatile LONG handled;

static LONG WINAPI probeHandler(EXCEPTION_POINTERS *ex) {
    EXCEPTION_RECORD *r = ex->ExceptionRecord;
    if (r->ExceptionCode == EXCEPTION_ACCESS_VIOLATION &&
        (char *)r->ExceptionInformation[1] == (char *)faultPage) {
        DWORD old;
        VirtualProtect((void *)faultPage, 4096, PAGE_READWRITE, &old);
        InterlockedIncrement(&handled);
        return EXCEPTION_CONTINUE_EXECUTION;
    }
    return EXCEPTION_CONTINUE_SEARCH;
}

int avrepro_install(void) {
    faultPage =
        VirtualAlloc(NULL, 4096, MEM_RESERVE | MEM_COMMIT, PAGE_NOACCESS);
    if (faultPage == NULL)
        return 0;
    return AddVectoredExceptionHandler(1, probeHandler) != NULL;
}

void avrepro_info(void) {
    DWORD64 features = GetEnabledXStateFeatures();
    DWORD length = 0;
    InitializeContext2(NULL, CONTEXT_ALL | CONTEXT_XSTATE, NULL, &length,
                       features);
    printf("avrepro: XState features=0x%llx, CONTEXT_ALL|XSTATE length=%lu\n",
           (unsigned long long)features, (unsigned long)length);
    fflush(stdout);
}

__attribute__((noinline)) static intptr_t touch(char *limit) {
    char here;
    intptr_t headroom = (intptr_t)(&here - limit);
    DWORD old;
    VirtualProtect((void *)faultPage, 4096, PAGE_NOACCESS, &old);
    (void)*faultPage; // faults, the handler re-enables the page
    return headroom;
}

// Moves RSP to about StackLimit + delta, then takes a fault.
// Returns the headroom between the faulting frame and StackLimit,
// or -1 when the stack is already below that point.
__attribute__((noinline)) intptr_t avrepro_probe(int delta) {
    NT_TIB *tib = (NT_TIB *)NtCurrentTeb();
    char *limit = (char *)tib->StackLimit;
    char here;
    intptr_t n = (intptr_t)(&here - limit) - delta - 256;
    if (n <= 0)
        return -1;
    volatile char *space = alloca((size_t)n);
    space[0] = 0; // keep the allocation
    return touch(limit);
}

int avrepro_handled(void) { return (int)handled; }
#else
#include <stdint.h>
int avrepro_install(void) { return 0; }
void avrepro_info(void) {}
intptr_t avrepro_probe(int delta) {
    (void)delta;
    return -1;
}
int avrepro_handled(void) { return 0; }
#endif

// Control crash: an unhandled read of an unmapped address.
int avrepro_wild_read(void) {
    volatile int *p = (volatile int *)(uintptr_t)0x10;
    return *p;
}
