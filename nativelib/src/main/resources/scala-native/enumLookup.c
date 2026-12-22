#include <stddef.h>

/* Finds the values of an enum linked into the program, see
 * codegen.Generate.EnumLookupName. Granular builds only. */
static void *enumLookup = NULL;

/* Called by the program at startup, before any Scala code runs. */
void scalanative_register_enum_lookup(void *lookup) { enumLookup = lookup; }

void *scalanative_enum_lookup(void) { return enumLookup; }
