#if defined(SCALANATIVE_COMPILE_ALWAYS) || defined(__SCALANATIVE_POSIX_NET_IF)
#ifdef _WIN32
#include <winsock2.h>
#pragma comment(lib, "ws2_32.lib")
#include <netioapi.h>
#include <iphlpapi.h>
#pragma comment(lib, "iphlpapi.lib")
#else
#include <net/if.h>

#include <stddef.h>

#if defined(__COSMOPOLITAN__)
// Cosmopolitan has no if_nameindex(3) family. Built on getifaddrs(3), see
// platform/cosmopolitan.c in nativelib. The ioctls for indices are numbered 0
// on the OSes without them, on macOS the AF_LINK entries have the indices.
#define XNU_AF_LINK 18
#include <errno.h>
#include <ifaddrs.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/socket.h>
#include <unistd.h>

struct if_nameindex {
    unsigned int if_index;
    char *if_name;
};

static int interfaceIoctl(unsigned long request, struct ifreq *ifr) {
    if (request == 0) {
        errno = ENXIO;
        return -1;
    }
    int fd = socket(AF_INET, SOCK_DGRAM, 0);
    if (fd == -1)
        return -1;
    int status = ioctl(fd, request, ifr);
    int error = errno;
    close(fd);
    // as glibc does
    errno = (status == -1 && error == ENODEV) ? ENXIO : error;
    return status;
}

// The macOS entry of the interface with the name or, if NULL, the index
static int findLink(const char *name, unsigned int index, char *foundName) {
    struct ifaddrs *addrs;
    if (getifaddrs(&addrs) != 0)
        return 0;
    int found = 0;
    for (struct ifaddrs *it = addrs; it != NULL && !found; it = it->ifa_next) {
        if (it->ifa_addr == NULL || it->ifa_addr->sa_family != XNU_AF_LINK)
            continue;
        unsigned short linkIndex; // sdl_index
        memcpy(&linkIndex, (char *)it->ifa_addr + 2, sizeof(linkIndex));
        if (name != NULL ? strcmp(it->ifa_name, name) == 0
                         : linkIndex == index) {
            found = linkIndex;
            if (foundName != NULL)
                strcpy(foundName, it->ifa_name);
        }
    }
    freeifaddrs(addrs);
    if (!found)
        errno = ENXIO;
    return found;
}

unsigned int if_nametoindex(const char *ifname) {
    struct ifreq ifr = {0};
    if (strlen(ifname) >= IF_NAMESIZE) {
        errno = ENODEV;
        return 0;
    }
    if (SIOCGIFINDEX == 0)
        return findLink(ifname, 0, NULL);
    strcpy(ifr.ifr_name, ifname);
    if (interfaceIoctl(SIOCGIFINDEX, &ifr) != 0)
        return 0;
    return (unsigned int)ifr.ifr_ifindex;
}

char *if_indextoname(unsigned int ifindex, char *ifname) {
    struct ifreq ifr = {0};
    if (SIOCGIFNAME == 0)
        return findLink(NULL, ifindex, ifname) ? ifname : NULL;
    ifr.ifr_ifindex = (int)ifindex;
    if (interfaceIoctl(SIOCGIFNAME, &ifr) != 0)
        return NULL;
    memcpy(ifname, ifr.ifr_name, IF_NAMESIZE);
    ifname[IF_NAMESIZE - 1] = '\0';
    return ifname;
}

void if_freenameindex(struct if_nameindex *ptr) {
    if (ptr == NULL)
        return;
    for (struct if_nameindex *it = ptr; it->if_name != NULL; it++)
        free(it->if_name);
    free(ptr);
}

struct if_nameindex *if_nameindex(void) {
    struct ifaddrs *addrs;
    if (getifaddrs(&addrs) != 0)
        return NULL;
    size_t capacity = 1; // the terminator
    for (struct ifaddrs *it = addrs; it != NULL; it = it->ifa_next)
        capacity++;
    struct if_nameindex *res = calloc(capacity, sizeof(*res));
    size_t count = 0;
    for (struct ifaddrs *it = addrs; res != NULL && it != NULL;
         it = it->ifa_next) {
        size_t i = 0;
        while (i < count && strcmp(res[i].if_name, it->ifa_name) != 0)
            i++;
        if (i < count)
            continue; // another address of it
        char *name = strdup(it->ifa_name);
        if (name == NULL) {
            if_freenameindex(res);
            res = NULL;
            break;
        }
        res[count].if_name = name;
        res[count].if_index = if_nametoindex(name);
        count++;
    }
    freeifaddrs(addrs);
    if (res == NULL)
        errno = ENOBUFS;
    return res;
}

#else // no if_nameindex

struct scalanative_if_nameindex {
    unsigned int if_index;
    char *if_name;
};

#if !(defined __STDC_VERSION__) || (__STDC_VERSION__ < 201112L)
#ifndef SCALANATIVE_SUPPRESS_STRUCT_CHECK_WARNING
#warning "Size and order of C structures are not checked when -std < c11."
#endif
#else

// struct if_nameindex
_Static_assert(sizeof(struct scalanative_if_nameindex) <=
                   sizeof(struct if_nameindex),
               "Unexpected size: struct if_nameindex");

_Static_assert(offsetof(struct scalanative_if_nameindex, if_index) ==
                   offsetof(struct if_nameindex, if_index),
               "Unexpected offset: scalanative_if_nameindex.if_index");

_Static_assert(offsetof(struct scalanative_if_nameindex, if_name) ==
                   offsetof(struct if_nameindex, if_name),
               "Unexpected offset: scalanative_if_nameindex.if_name");

#endif // __STDC_VERSION__
#endif // !__COSMOPOLITAN__
#endif

// Symbolic constants

/* POSIX 2018 says:
 *   The <net/if.h> header shall define the following symbolic constant for
 *   the length of a buffer containing an interface name (including the
 *   terminating NULL character)
 *
 * Windows appears to define the constant without space for that NUL.
 * Be ultra-conservative and allocate one extra location. It is more
 * economical to do that than to spend time debugging strange Windows-only
 * buffer overrun defects.
 */
int scalanative_if_namesize() { return IF_NAMESIZE + 1; }
#endif
