#ifndef SCALANATIVE_SIGNAL_DIAGNOSTICS_H
#define SCALANATIVE_SIGNAL_DIAGNOSTICS_H
#ifndef _WIN32
#include <signal.h>

// Reports a signal nothing else handles, with the arguments of its handler. The
// process ends with the signal once that handler returns.
void scalanative_endWithSignal(int sig, const siginfo_t *info, void *context);
#endif
#endif
