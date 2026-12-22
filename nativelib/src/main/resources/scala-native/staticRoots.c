#include "staticRoots.h"
#include "gc/shared/ScalaNativeGC.h"
#include <stdatomic.h>
#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>
#include <stdlib.h>

/* Images register before main, from constructors, and later when loaded
 * with dlopen. Registered images are never removed, unit libraries are not
 * unloaded.
 */
#define SN_MAX_IMAGES 256

static _Atomic(const SNImageSections *) images[SN_MAX_IMAGES];
static atomic_size_t imagesCount;
static atomic_bool staticRootsRegistered;

static void registerSection(const SNStaticSection *section) {
    if (section->start != section->end)
        scalanative_GC_add_roots(section->start, section->end);
}

static bool containsObject(const SNStaticSection *section, void *object) {
    uintptr_t address = (uintptr_t)object;
    return address >= (uintptr_t)section->start &&
           address < (uintptr_t)section->end;
}

void scalanative_register_image(const SNImageSections *image) {
    size_t index = atomic_fetch_add(&imagesCount, 1);
    if (index >= SN_MAX_IMAGES)
        abort();
    atomic_store(&images[index], image);
    if (atomic_load(&staticRootsRegistered))
        registerSection(&image->globals);
}

size_t scalanative_images_count(void) {
    scalanative_register_current_image();
    size_t count = atomic_load(&imagesCount);
    return count < SN_MAX_IMAGES ? count : SN_MAX_IMAGES;
}

const SNImageSections *scalanative_image_at(size_t index) {
    return atomic_load(&images[index]);
}

/* Cache used by runtime.ArrayClassCache. Not a GC root: its entries are classes
 * in static storage, which are never collected.
 */
#define ARRAY_CLASS_CACHE_SIZE 256
static void *arrayClassCache[ARRAY_CLASS_CACHE_SIZE];
void **scalanative_array_class_cache = arrayClassCache;

/* Array classes created at runtime, see runtime.ArrayClasses. The pool is in
 * static storage, within reach of compact class references. It is a GC root
 * because the names of the classes are on the heap.
 */
#define RUNTIME_CLASS_POOL_MIN 4096
#define RUNTIME_CLASS_POOL_MAX 65536
#define RUNTIME_CLASS_POOL_BYTES_PER_CLASS 8
#define RUNTIME_CLASS_ALIGNMENT 16

static _Alignas(
    RUNTIME_CLASS_ALIGNMENT) char runtimeClassPool[RUNTIME_CLASS_POOL_MAX];
static _Atomic(size_t) runtimeClassPoolUsed;
// Set when the runtime starts: images loaded later do not extend the GC root
static size_t runtimeClassPoolSize;

SN_SECTION_LOCAL size_t scalanative_runtime_class_pool_size(void) {
    return runtimeClassPoolSize;
}

static size_t computeRuntimeClassPoolSize(void) {
    size_t count = 0;
    size_t images = scalanative_images_count();
    for (size_t i = 0; i < images; i++) {
        const SNImageSections *image = scalanative_image_at(i);
        if (image != NULL)
            count += ((uintptr_t)image->classlist.end -
                      (uintptr_t)image->classlist.start) /
                     sizeof(void *);
    }
    size_t size = count * RUNTIME_CLASS_POOL_BYTES_PER_CLASS;
    if (size < RUNTIME_CLASS_POOL_MIN)
        return RUNTIME_CLASS_POOL_MIN;
    if (size > RUNTIME_CLASS_POOL_MAX)
        return RUNTIME_CLASS_POOL_MAX;
    return size & ~(size_t)(RUNTIME_CLASS_ALIGNMENT - 1);
}

SN_SECTION_LOCAL void *scalanative_alloc_runtime_class(size_t size) {
    size_t aligned = (size + RUNTIME_CLASS_ALIGNMENT - 1) &
                     ~(size_t)(RUNTIME_CLASS_ALIGNMENT - 1);
    size_t limit = scalanative_runtime_class_pool_size();
    size_t used = atomic_load(&runtimeClassPoolUsed);
    do {
        if (aligned > limit - used)
            return NULL;
    } while (!atomic_compare_exchange_weak(&runtimeClassPoolUsed, &used,
                                           used + aligned));
    return runtimeClassPool + used;
}

SN_SECTION_LOCAL void *scalanative_runtime_class_pool(void) {
    return runtimeClassPool;
}

SN_SECTION_LOCAL size_t scalanative_runtime_class_pool_used(void) {
    return atomic_load(&runtimeClassPoolUsed);
}

/* Lock words hold no reference, so static objects need no roots of their
 * own: the monitor table keeps their monitors. */
void scalanative_register_static_roots(void) {
    scalanative_register_current_image();
    atomic_store(&staticRootsRegistered, true);
    size_t count = scalanative_images_count();
    for (size_t i = 0; i < count; i++) {
        // Concurrently registered images register their own roots
        const SNImageSections *image = scalanative_image_at(i);
        if (image != NULL)
            registerSection(&image->globals);
    }
    runtimeClassPoolSize = computeRuntimeClassPoolSize();
    scalanative_GC_add_roots(runtimeClassPool,
                             runtimeClassPool + runtimeClassPoolSize);
}

SN_SECTION_LOCAL bool scalanative_is_static_object(void *object) {
    const SNStaticSection pool = {runtimeClassPool,
                                  runtimeClassPool + RUNTIME_CLASS_POOL_MAX};
    if (containsObject(&pool, object))
        return true;
    size_t count = scalanative_images_count();
    for (size_t i = 0; i < count; i++) {
        const SNImageSections *image = scalanative_image_at(i);
        if (image != NULL && (containsObject(&image->classinfo, object) ||
                              containsObject(&image->strings, object) ||
                              containsObject(&image->globals, object)))
            return true;
    }
    return false;
}
