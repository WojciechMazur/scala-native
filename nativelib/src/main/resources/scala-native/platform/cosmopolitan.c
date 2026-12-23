#if defined(__COSMOPOLITAN__)
// Fixes of Cosmopolitan's libc, linked with -Wl,--wrap=<symbol>, see LLVM.scala
#define _COSMO_SOURCE
#include <libc/dce.h>

#include <errno.h>
#include <ifaddrs.h>
#include <net/if.h>
#include <netinet/in.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/types.h>

// Waits on macOS. Cosmopolitan passes 0 microseconds for an expired deadline,
// which the kernel takes as no timeout: timed waits would never end.
int __real_ulock_wait(uint32_t op, void *addr, uint64_t value, uint32_t micros);
int __wrap_ulock_wait(uint32_t op, void *addr, uint64_t value,
                      uint32_t micros) {
    return __real_ulock_wait(op, addr, value, micros ? micros : 1);
}

// getifaddrs lists IPv4 addresses only. Add the IPv6 ones, and on macOS an
// entry of each interface with its index and hardware address.

// freeifaddrs releases each entry with a single free
typedef struct Entry {
    struct ifaddrs ifa;
    char name[IF_NAMESIZE];
    union {
        struct sockaddr_in6 in6;
        unsigned char link[64]; // struct sockaddr_dl of macOS
    } addr;
    struct sockaddr_in6 netmask;
} Entry;

static Entry *addEntry(struct ifaddrs ***tail, const char *name,
                       size_t nameLength, unsigned int flags) {
    Entry *entry = calloc(1, sizeof(Entry));
    if (entry == NULL)
        return NULL;
    if (nameLength >= IF_NAMESIZE)
        nameLength = IF_NAMESIZE - 1;
    memcpy(entry->name, name, nameLength);
    entry->ifa.ifa_name = entry->name;
    entry->ifa.ifa_flags = flags;
    entry->ifa.ifa_addr = (struct sockaddr *)&entry->addr;
    **tail = &entry->ifa;
    *tail = &entry->ifa.ifa_next;
    return entry;
}

static void setInet6(Entry *entry, const void *addr, uint32_t scope) {
    entry->addr.in6.sin6_family = AF_INET6;
    memcpy(&entry->addr.in6.sin6_addr, addr, 16);
    entry->addr.in6.sin6_scope_id = scope;
    entry->netmask.sin6_family = AF_INET6;
    entry->ifa.ifa_netmask = (struct sockaddr *)&entry->netmask;
}

static unsigned int flagsOf(struct ifaddrs *addrs, const char *name) {
    for (; addrs != NULL; addrs = addrs->ifa_next)
        if (strcmp(addrs->ifa_name, name) == 0)
            return addrs->ifa_flags;
    return IFF_UP;
}

static int addLinuxInet6(struct ifaddrs *addrs, struct ifaddrs **tail) {
    FILE *file = fopen("/proc/net/if_inet6", "r");
    if (file == NULL)
        return 0; // no IPv6
    char hex[33], name[IF_NAMESIZE];
    unsigned int index, prefix, scope;
    int status = 0;
    while (status == 0 && fscanf(file, "%32s %x %x %x %*x %15s", hex, &index,
                                 &prefix, &scope, name) == 5) {
        unsigned char addr[16];
        for (int i = 0; i < 16; i++) {
            char digits[3] = {hex[2 * i], hex[2 * i + 1], 0};
            addr[i] = (unsigned char)strtoul(digits, NULL, 16);
        }
        Entry *entry =
            addEntry(&tail, name, strlen(name), flagsOf(addrs, name));
        if (entry == NULL) {
            status = -1;
            break;
        }
        // Only link-local addresses (0x20) have a scope, as in glibc
        setInet6(entry, addr, scope == 0x20 ? index : 0);
        unsigned char *mask = (unsigned char *)&entry->netmask.sin6_addr;
        for (unsigned int i = 0; i < prefix && i < 128; i++)
            mask[i / 8] |= (unsigned char)(0x80 >> (i % 8));
    }
    fclose(file);
    return status;
}

// See route(4) of macOS for the messages. A socket address there starts with
// one byte of length and one of family.
enum {
    XNU_CTL_NET = 4,
    XNU_PF_ROUTE = 17,
    XNU_NET_RT_IFLIST = 3,
    XNU_RTM_NEWADDR = 0xc,
    XNU_RTM_IFINFO = 0xe,
    XNU_IF_MSGHDR_SIZE = 112,
    XNU_IFA_MSGHDR_SIZE = 20,
    XNU_RTAX_NETMASK = 2,
    XNU_RTAX_IFA = 5,
    XNU_RTAX_MAX = 8,
    XNU_AF_LINK = 18,
    XNU_AF_INET6 = 30
};

static int addXnuEntries(struct ifaddrs **tail) {
    int mib[6] = {XNU_CTL_NET, XNU_PF_ROUTE, 0, 0, XNU_NET_RT_IFLIST, 0};
    size_t size = 0;
    if (sysctl(mib, 6, NULL, &size, NULL, 0) != 0)
        return -1;
    size += size / 4; // may grow in the meantime
    unsigned char *buffer = malloc(size);
    if (buffer == NULL)
        return -1;
    int status = sysctl(mib, 6, buffer, &size, NULL, 0);
    unsigned char *end = buffer + size;
    char name[IF_NAMESIZE] = {0};
    unsigned int flags = 0;
    uint16_t length;
    for (unsigned char *msg = buffer; status == 0 && msg + 4 <= end;
         msg += length) {
        memcpy(&length, msg, sizeof(length));
        if (length < 4 || msg + length > end)
            break;
        if (msg[3] == XNU_RTM_IFINFO && length > XNU_IF_MSGHDR_SIZE + 8) {
            unsigned char *link = msg + XNU_IF_MSGHDR_SIZE;
            size_t nameLength = link[5];
            if (link[1] != XNU_AF_LINK || nameLength >= IF_NAMESIZE)
                continue;
            memcpy(&flags, msg + 8, sizeof(flags));
            memset(name, 0, sizeof(name));
            memcpy(name, link + 8, nameLength);
            Entry *entry = addEntry(&tail, name, nameLength, flags);
            if (entry == NULL) {
                status = -1;
                break;
            }
            size_t linkSize = link[0];
            if (linkSize > sizeof(entry->addr.link))
                linkSize = sizeof(entry->addr.link);
            memcpy(entry->addr.link, link, linkSize);
            // The family of a Cosmopolitan sockaddr takes both bytes
            entry->addr.in6.sin6_family = XNU_AF_LINK;
        } else if (msg[3] == XNU_RTM_NEWADDR && length > XNU_IFA_MSGHDR_SIZE) {
            uint32_t present;
            uint16_t index;
            memcpy(&present, msg + 4, sizeof(present));
            memcpy(&index, msg + 12, sizeof(index));
            unsigned char *addrs[XNU_RTAX_MAX] = {0};
            unsigned char *it = msg + XNU_IFA_MSGHDR_SIZE;
            for (int i = 0; i < XNU_RTAX_MAX && it < msg + length; i++) {
                if (!(present & (1u << i)))
                    continue;
                addrs[i] = it;
                it += it[0] == 0 ? 4 : (it[0] + 3) & ~3;
            }
            unsigned char *addr = addrs[XNU_RTAX_IFA];
            unsigned char *mask = addrs[XNU_RTAX_NETMASK];
            if (addr == NULL || addr[1] != XNU_AF_INET6 || addr[0] < 24)
                continue;
            Entry *entry = addEntry(&tail, name, strlen(name), flags);
            if (entry == NULL) {
                status = -1;
                break;
            }
            // The kernel keeps the scope of link-local addresses inside them
            int linkLocal = addr[8] == 0xfe && (addr[9] & 0xc0) == 0x80;
            if (linkLocal)
                addr[10] = addr[11] = 0;
            setInet6(entry, addr + 8, linkLocal ? index : 0);
            // Without the trailing zeros
            if (mask != NULL && mask[0] > 8)
                memcpy(&entry->netmask.sin6_addr, mask + 8,
                       mask[0] < 24 ? mask[0] - 8 : 16);
        }
    }
    free(buffer);
    return status;
}

int __real_getifaddrs(struct ifaddrs **out);
int __wrap_getifaddrs(struct ifaddrs **out) {
    if (__real_getifaddrs(out) != 0)
        return -1;
    struct ifaddrs **tail = out;
    while (*tail != NULL)
        tail = &(*tail)->ifa_next;
    int status = 0;
    if (IsLinux())
        status = addLinuxInet6(*out, tail);
    else if (IsXnu())
        status = addXnuEntries(tail);
    if (status != 0) {
        int error = errno;
        freeifaddrs(*out);
        *out = NULL;
        errno = error;
    }
    return status;
}
#endif // __COSMOPOLITAN__
