/* NetBSD: process records and signals of a child that is still in exec. */
#include "process_info.c"
#include <pthread.h>
#include <signal.h>
#include <spawn.h>
#include <sys/wait.h>
#include <time.h>
extern char **environ;
static double now(void) {
    struct timespec t;
    clock_gettime(CLOCK_MONOTONIC, &t);
    return t.tv_sec + t.tv_nsec / 1e9;
}
static pid_t spawn_sleep(void) {
    char *argv[] = {"sleep", "60", NULL};
    pid_t pid;
    if (posix_spawn(&pid, "/bin/sleep", NULL, NULL, argv, environ) != 0) {
        perror("spawn");
        exit(1);
    }
    return pid;
}
static int raw(pid_t pid, struct kinfo_proc2 *kp) {
    int mib[6];
    size_t size = sizeof(*kp);
    return sysctl(mib, kinfo_mib(mib, pid), kp, &size, NULL, 0) == 0 &&
           size >= sizeof(*kp);
}
/* seconds until reaped, or -1 */
static double reap(pid_t pid, double timeout) {
    double t0 = now();
    int st;
    while (now() - t0 < timeout) {
        if (waitpid(pid, &st, WNOHANG) == pid)
            return now() - t0;
        usleep(200);
    }
    return -1;
}
__attribute__((unused)) static void signals(int sig) {
    int delays[] = {0, 50, 200, 1000, 5000, 50000};
    for (int d = 0; d < 6; d++) {
        int n = 150, lost = 0, invalid = 0, killfail = 0;
        for (int i = 0; i < n; i++) {
            pid_t pid = spawn_sleep();
            struct kinfo_proc2 kp;
            if (delays[d])
                usleep(delays[d]);
            if (raw(pid, &kp) && !kp.p_uvalid)
                invalid++;
            if (kill(pid, sig) != 0)
                killfail++;
            if (reap(pid, 0.5) < 0) {
                if (lost++ < 3 && raw(pid, &kp))
                    printf("  survivor %d stat=%d real=%d wmesg=%.8s "
                           "siglist=%08x mask=%08x ignore=%08x\n",
                           pid, kp.p_stat, kp.p_realstat, kp.p_wmesg,
                           kp.p_siglist.__bits[0], kp.p_sigmask.__bits[0],
                           kp.p_sigignore.__bits[0]);
                kill(pid, SIGKILL);
                if (reap(pid, 0.5) < 0)
                    printf("  second kill lost too: %d\n", pid);
            }
        }
        printf("signal %d after %d us: %d spawned, %d without start time, "
               "%d kill errors, %d survived\n",
               sig, delays[d], n, invalid, killfail, lost);
        fflush(stdout);
    }
}
static volatile int stop;
static void *spawner(void *arg) {
    while (!stop) {
        pid_t pid = spawn_sleep();
        usleep(300);
        kill(pid, SIGKILL);
        int st;
        waitpid(pid, &st, 0);
    }
    return arg;
}
__attribute__((unused)) static void listing(void) {
    pthread_t t;
    int lists = 0, repeated = 0, wrong_raw = 0, wrong_fixed = 0, unknown = 0;
    pthread_create(&t, NULL, spawner, NULL);
    double t0 = now();
    while (now() - t0 < 15) {
        int mib[6], count;
        size_t size;
        struct kinfo_proc2 *kp =
            (struct kinfo_proc2 *)sysctl_alloc(mib, kinfo_mib(mib, -1), &size);
        size_t n = size / sizeof(*kp);
        for (size_t i = 1; i < n; i++)
            if (kp[i].p_ustart_sec == kp[i - 1].p_ustart_sec &&
                kp[i].p_ustart_usec == kp[i - 1].p_ustart_usec) {
                struct kinfo_proc2 one;
                repeated++;
                if (raw(kp[i].p_pid, &one) &&
                    (!one.p_uvalid ||
                     one.p_ustart_sec != kp[i].p_ustart_sec ||
                     one.p_ustart_usec != kp[i].p_ustart_usec))
                    wrong_raw++;
            }
        free(kp);
        sn_process_stat *l = scalanative_process_list(&count);
        for (int i = 0; i < count; i++) {
            sn_process_stat s;
            if (l[i].startMillis == -1)
                unknown++;
            else if (scalanative_process_stat((int)l[i].pid, &s, 0) == 0 &&
                     s.startMillis != -1 && s.startMillis != l[i].startMillis)
                wrong_fixed++;
        }
        free(l);
        lists++;
    }
    stop = 1;
    pthread_join(t, NULL);
    printf("listing: %d lists, %d repeated starts, %d of them wrong; "
           "javalib list: %d wrong, %d unknown\n",
           lists, repeated, wrong_raw, wrong_fixed, unknown);
}
/* The fix: await before each kill, for a child and a grandchild */
static void fixed(int sig) {
    int n = 1000, lost = 0;
    double worst = 0, total = 0;
    for (int i = 0; i < n; i++) {
        pid_t pid = spawn_sleep();
        double t0 = now();
        scalanative_process_await_exec(pid);
        double d = now() - t0;
        total += d;
        if (d > worst)
            worst = d;
        kill(pid, sig);
        if (reap(pid, 0.5) < 0) {
            lost++;
            kill(pid, SIGKILL);
            reap(pid, 0.5);
        }
    }
    printf("fixed child, signal %d: %d of %d survived, wait avg %.1f ms, "
           "max %.1f ms\n",
           sig, lost, n, total / n * 1000, worst * 1000);
    lost = 0;
    int lost_unfixed = 0;
    n = 300;
    for (int i = 0; i < 2 * n; i++) {
        FILE *f = popen("sleep 60 >/dev/null & echo $!; wait", "r");
        int pid = 0;
        if (fscanf(f, "%d", &pid) != 1)
            exit(2);
        if (i % 2)
            scalanative_process_await_exec(pid);
        kill(pid, sig);
        double t0 = now();
        while (kill(pid, 0) == 0 && now() - t0 < 0.5)
            usleep(200);
        if (kill(pid, 0) == 0) {
            if (i % 2) lost++; else lost_unfixed++;
            kill(pid, SIGKILL);
        }
        pclose(f);
    }
    printf("grandchild, signal %d: survived %d of %d unfixed, %d of %d fixed\n",
           sig, lost_unfixed, n, lost, n);
    fflush(stdout);
}
int main(void) {
    fixed(SIGKILL);
    fixed(SIGTERM);
    return 0;
}
