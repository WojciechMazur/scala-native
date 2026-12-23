#include <errno.h>
#include <stdint.h>
int __real_ulock_wait(uint32_t, void *, uint64_t, uint32_t);
int __wrap_ulock_wait(uint32_t op, void *addr, uint64_t value, uint32_t micros) {
  return __real_ulock_wait(op, addr, value, micros ? micros : 1);
}
