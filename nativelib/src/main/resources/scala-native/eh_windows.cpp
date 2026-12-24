// PROTOTYPE: Scala frames on MSVC targets use Itanium-style landing pads with
// scalanative_personality instead of __CxxFrameHandler3 funclets.
//  - scalanative_landInFirstHandler walks the unwind tables and jumps directly
//    into the first handler, when the first frame with a handler is Scala's.
//  - Otherwise the C++ ExceptionWrapper is thrown as before; the personality
//    recognizes it, so host C++ and __try frames keep their semantics.
#if defined(SCALANATIVE_USING_CPP_EXCEPTIONS) && defined(_MSC_VER) &&          \
    defined(_WIN64) && !defined(SCALANATIVE_WINDOWS_CXX_EH)

#define WIN32_LEAN_AND_MEAN
#include <windows.h>
#include <cstddef>
#include <cstdint>
#include <cstring>

extern "C" {
// In eh.cpp: the Scala exception of a C++ exception object, whose ownership
// is taken over from the C++ runtime
void *scalanative_ExceptionWrapper_release(void *wrapper);
// vcruntime: the EXCEPTION_RECORD handled on this thread, target of `throw;`
void **__current_exception(void);
EXCEPTION_DISPOSITION scalanative_personality(EXCEPTION_RECORD *, void *,
                                              CONTEXT *, DISPATCHER_CONTEXT *);
}

namespace {

uint64_t readUleb(const uint8_t *&data) {
    uint64_t result = 0;
    int shift = 0;
    uint8_t byte;
    do {
        byte = *data++;
        result |= (uint64_t)(byte & 0x7f) << shift;
        shift += 7;
    } while (byte & 0x80);
    return result;
}

// The landing pad covering the call returning to ip, or 0. Scala landing pads
// are all catch-all, so the action table does not matter.
uintptr_t findLandingPad(const uint8_t *lsda, uintptr_t start, uintptr_t ip) {
    if (lsda == nullptr || lsda[0] != 0xff)
        return 0;
    uintptr_t offset = ip - 1 - start;
    uint8_t typeEncoding = lsda[1];
    lsda += 2;
    if (typeEncoding != 0xff)
        readUleb(lsda);
    if (*lsda++ != 0x01) // DW_EH_PE_uleb128
        return 0;
    uint64_t length = readUleb(lsda);
    const uint8_t *end = lsda + length;
    while (lsda < end) {
        uint64_t from = readUleb(lsda);
        uint64_t size = readUleb(lsda);
        uint64_t pad = readUleb(lsda);
        readUleb(lsda);
        if (offset < from)
            return 0;
        if (offset < from + size)
            return pad ? start + pad : 0;
    }
    return 0;
}

struct ThrowInfo {
    uint32_t attributes;
    int32_t destructor, forwardCompat, catchableTypes;
};
struct CatchableType {
    uint32_t properties;
    int32_t typeDescriptor;
};
struct TypeDescriptor {
    const void *vtable;
    void *spare;
    char name[1];
};

// The scalanative::ExceptionWrapper of an MSVC C++ exception, or null
void *wrapperOf(const EXCEPTION_RECORD *record) {
    constexpr DWORD cxxException = 0xE06D7363;
    if (record->ExceptionCode != cxxException || record->NumberParameters < 4)
        return nullptr;
    if (record->ExceptionInformation[2] == 0) { // rethrow
        record = (const EXCEPTION_RECORD *)*__current_exception();
        if (record == nullptr || record->ExceptionCode != cxxException ||
            record->NumberParameters < 4 ||
            record->ExceptionInformation[2] == 0)
            return nullptr;
    }
    const auto *info = (const ThrowInfo *)record->ExceptionInformation[2];
    uintptr_t base = record->ExceptionInformation[3];
    const auto *types = (const int32_t *)(base + info->catchableTypes);
    if (types[0] < 1)
        return nullptr;
    const auto *type = (const CatchableType *)(base + types[1]);
    const auto *descriptor =
        (const TypeDescriptor *)(base + type->typeDescriptor);
    if (strcmp(descriptor->name, ".?AVExceptionWrapper@scalanative@@") != 0)
        return nullptr;
    return (void *)record->ExceptionInformation[1];
}

#if defined(__x86_64__)
struct UnwindInfo {
    uint8_t versionAndFlags, prologSize, codeCount, frame;
    uint16_t codes[1];
};

[[noreturn]] void enterLandingPad(CONTEXT *ctx, void *exception) {
#define OFFSET(name, reg) [name] "i"(offsetof(CONTEXT, reg))
    __asm__ volatile("movaps %c[x6](%%rcx), %%xmm6\n"
                     "movaps %c[x7](%%rcx), %%xmm7\n"
                     "movaps %c[x8](%%rcx), %%xmm8\n"
                     "movaps %c[x9](%%rcx), %%xmm9\n"
                     "movaps %c[x10](%%rcx), %%xmm10\n"
                     "movaps %c[x11](%%rcx), %%xmm11\n"
                     "movaps %c[x12](%%rcx), %%xmm12\n"
                     "movaps %c[x13](%%rcx), %%xmm13\n"
                     "movaps %c[x14](%%rcx), %%xmm14\n"
                     "movaps %c[x15](%%rcx), %%xmm15\n"
                     "movq %c[rbx](%%rcx), %%rbx\n"
                     "movq %c[rbp](%%rcx), %%rbp\n"
                     "movq %c[rsi](%%rcx), %%rsi\n"
                     "movq %c[rdi](%%rcx), %%rdi\n"
                     "movq %c[r12](%%rcx), %%r12\n"
                     "movq %c[r13](%%rcx), %%r13\n"
                     "movq %c[r14](%%rcx), %%r14\n"
                     "movq %c[r15](%%rcx), %%r15\n"
                     "movq %c[rip](%%rcx), %%r8\n"
                     "movq %c[rsp](%%rcx), %%rsp\n"
                     "jmpq *%%r8\n"
                     :
                     : "c"(ctx), "a"(exception), "d"(1LL), OFFSET(x6, Xmm6),
                       OFFSET(x7, Xmm7), OFFSET(x8, Xmm8), OFFSET(x9, Xmm9),
                       OFFSET(x10, Xmm10), OFFSET(x11, Xmm11),
                       OFFSET(x12, Xmm12), OFFSET(x13, Xmm13),
                       OFFSET(x14, Xmm14), OFFSET(x15, Xmm15),
                       OFFSET(rbx, Rbx), OFFSET(rbp, Rbp), OFFSET(rsi, Rsi),
                       OFFSET(rdi, Rdi), OFFSET(r12, R12), OFFSET(r13, R13),
                       OFFSET(r14, R14), OFFSET(r15, R15), OFFSET(rip, Rip),
                       OFFSET(rsp, Rsp)
                     : "memory");
#undef OFFSET
    __builtin_unreachable();
}
#endif

} // namespace

extern "C" {

/* Returns when the first frame with a handler is not a Scala one, or there is
 * none: the caller then throws a C++ exception. */
__attribute__((noinline)) void
scalanative_landInFirstHandler(void *exception) {
#if defined(__x86_64__)
    // With shadow stacks only the system can drop frames
    uint64_t shadowStack = 0;
    __asm__ volatile("rdsspq %0" : "+r"(shadowStack));
    if (shadowStack != 0)
        return;
    CONTEXT ctx;
    UNWIND_HISTORY_TABLE history;
    history.Count = 0;
    history.Search = 0;
    history.LowAddress = (DWORD64)-1;
    history.HighAddress = 0;
    RtlCaptureContext(&ctx);
    while (ctx.Rip != 0) {
        DWORD64 base;
        PRUNTIME_FUNCTION fn = RtlLookupFunctionEntry(ctx.Rip, &base, &history);
        if (fn == nullptr) { // leaf
            ctx.Rip = *(DWORD64 *)ctx.Rsp;
            ctx.Rsp += 8;
            continue;
        }
        const RUNTIME_FUNCTION *primary = fn;
        const UnwindInfo *info;
        const uint16_t *afterCodes;
        while (true) {
            info = (const UnwindInfo *)(base + primary->UnwindData);
            if ((info->versionAndFlags & 7) > 2)
                return;
            afterCodes = info->codes + ((info->codeCount + 1) & ~1);
            if (!((info->versionAndFlags >> 3) & UNW_FLAG_CHAININFO))
                break;
            primary = (const RUNTIME_FUNCTION *)afterCodes;
        }
        if ((info->versionAndFlags >> 3) & UNW_FLAG_EHANDLER) {
            const uint32_t *handler = (const uint32_t *)afterCodes;
            if (base + *handler != (DWORD64)&scalanative_personality)
                return;
            uintptr_t pad =
                findLandingPad((const uint8_t *)(handler + 1),
                               base + primary->BeginAddress, ctx.Rip);
            if (pad != 0) {
                ctx.Rip = pad;
                enterLandingPad(&ctx, exception);
            }
        }
        PVOID data;
        DWORD64 frame;
        RtlVirtualUnwind(UNW_FLAG_NHANDLER, base, ctx.Rip, fn, &ctx, &data,
                         &frame, nullptr);
    }
#elif defined(__aarch64__)
    CONTEXT ctx, caller;
    UNWIND_HISTORY_TABLE history;
    memset(&history, 0, sizeof(history));
    history.LowAddress = (DWORD64)-1;
    RtlCaptureContext(&ctx);
    while (ctx.Pc != 0) {
        DWORD64 base;
        DWORD64 pc = ctx.Pc;
        PRUNTIME_FUNCTION fn = RtlLookupFunctionEntry(pc - 4, &base, &history);
        if (fn == nullptr) {
            if (ctx.Lr == pc)
                return;
            ctx.Pc = ctx.Lr;
            continue;
        }
        PVOID data = nullptr;
        DWORD64 frame;
        caller = ctx;
        PEXCEPTION_ROUTINE handler =
            RtlVirtualUnwind(UNW_FLAG_EHANDLER, base, pc, fn, &caller, &data,
                             &frame, nullptr);
        if (handler != nullptr) {
            if ((void *)handler != (void *)&scalanative_personality)
                return;
            uintptr_t pad = findLandingPad((const uint8_t *)data,
                                           base + fn->BeginAddress, pc);
            if (pad != 0) {
                ctx.Pc = pad;
                ctx.X0 = (DWORD64)exception;
                ctx.X1 = 1;
                RtlRestoreContext(&ctx, nullptr);
                __builtin_unreachable();
            }
        }
        ctx = caller;
    }
#endif
}

/* Only called by the system: for a Scala exception thrown as a C++ one through
 * host frames, and for any other SEH exception, which passes through. */
EXCEPTION_DISPOSITION
scalanative_personality(EXCEPTION_RECORD *record, void *frame, CONTEXT *,
                        DISPATCHER_CONTEXT *dispatcher) {
    if (record->ExceptionFlags & EXCEPTION_UNWIND)
        return ExceptionContinueSearch;
    void *wrapper = wrapperOf(record);
    if (wrapper == nullptr)
        return ExceptionContinueSearch;
    DWORD64 base = dispatcher->ImageBase;
    const RUNTIME_FUNCTION *fn = dispatcher->FunctionEntry;
#if defined(__x86_64__)
    while (true) {
        const auto *info = (const UnwindInfo *)(base + fn->UnwindData);
        if (!((info->versionAndFlags >> 3) & UNW_FLAG_CHAININFO))
            break;
        fn = (const RUNTIME_FUNCTION *)(info->codes +
                                        ((info->codeCount + 1) & ~1));
    }
#endif
    uintptr_t pad =
        findLandingPad((const uint8_t *)dispatcher->HandlerData,
                       base + fn->BeginAddress, dispatcher->ControlPc);
    if (pad == 0)
        return ExceptionContinueSearch;
    void *exception = scalanative_ExceptionWrapper_release(wrapper);
    RtlUnwindEx(frame, (PVOID)pad, record, exception,
                dispatcher->ContextRecord, dispatcher->HistoryTable);
    __builtin_unreachable();
}
}
#endif
