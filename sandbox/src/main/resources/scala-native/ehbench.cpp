#include <exception>
#ifdef _WIN32
#define WIN32_LEAN_AND_MEAN
#include <windows.h>
typedef void (*Callback)(int);
static int destroyed = 0;
static int finallies = 0;
struct Counter {
    ~Counter() { destroyed++; }
};
extern "C" {
void ehb_through_c(Callback f, int i) {
    f(i);
    finallies += 0;
}
void ehb_through_destructor(Callback f, int i) {
    Counter c;
    f(i);
}
int ehb_destructors() { return destroyed; }
void ehb_rethrow(Callback f, int i) {
    try {
        f(i);
    } catch (...) {
        throw;
    }
}
int ehb_catch_all(Callback f, int i) {
    try {
        f(i);
    } catch (...) {
        return 1;
    }
    return 0;
}
int ehb_seh_except(Callback f, int i) {
    __try {
        f(i);
    } __except (EXCEPTION_EXECUTE_HANDLER) {
        return 1;
    }
    return 0;
}
void ehb_seh_finally(Callback f, int i) {
    __try {
        f(i);
    } __finally {
        finallies++;
    }
}
int ehb_finallies() { return finallies; }
int ehb_uncaught() { return std::uncaught_exceptions(); }
void ehb_throw_int() { throw 42; }
int ehb_cxx_through_scala(Callback f) {
    try {
        f(0);
    } catch (int i) {
        return i;
    }
    return 0;
}
}
#endif
