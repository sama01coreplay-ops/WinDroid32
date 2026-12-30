// Takes the kernel's place in the app and writes to the log (its output) what Android's sandbox allows there.
// The emulator has neither SELinux nor the apps' seccomp filter: only a real phone gives real answers.
//
//   app/probe/build.sh && cd app && gradle installDebug -Pwindroid32.kernel=work/build/probe
//
// Then start the app and press Log. With a file named "children" in the app's files directory it also
// starts 40 children and tells when some of them are killed.
#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <sched.h>
#include <sys/uio.h>
#include <linux/futex.h>
#include <signal.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <sys/prctl.h>
#include <sys/ptrace.h>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <sys/wait.h>
#include <sys/xattr.h>
#include <time.h>
#include <unistd.h>

static const uint32_t kReturn7[] = {0x528000E0, 0xD65F03C0};  // mov w0, #7; ret
static char g_path[512];

static int run(void* p) {
    __builtin___clear_cache((char*)p, (char*)p + sizeof kReturn7);
    return ((int (*)(void))p)() == 7 ? 0 : -1;
}

static int data_file(int flags) {
    int fd = open(g_path, O_RDWR | O_CREAT | O_TRUNC, 0700);
    if (fd < 0) return -1;
    char page[8192] = {0};
    memcpy(page, kReturn7, sizeof kReturn7);
    if (!(flags & 1) && write(fd, page, sizeof page) != sizeof page) return -1;
    return fd;
}

static int anonymous_rwx(void) {
    void* p = mmap(0, 4096, PROT_READ | PROT_WRITE | PROT_EXEC, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
    if (p == MAP_FAILED) return -1;
    memcpy(p, kReturn7, sizeof kReturn7);
    return run(p);
}
static int file_exec(void) {
    int fd = data_file(0);
    void* p = mmap(0, 4096, PROT_READ | PROT_EXEC, MAP_PRIVATE, fd, 0);
    close(fd);
    return p == MAP_FAILED ? -1 : run(p);
}
static int file_exec_changed(void) {
    int fd = data_file(0);
    char* p = mmap(0, 4096, PROT_READ | PROT_WRITE, MAP_PRIVATE, fd, 0);
    close(fd);
    if (p == MAP_FAILED) return -1;
    p[100] = 1;
    return mprotect(p, 4096, PROT_READ | PROT_EXEC) ? -1 : run(p);
}
static int file_replaced_by_anonymous(void) {
    int fd = data_file(0);
    void* p = mmap(0, 8192, PROT_READ | PROT_EXEC, MAP_PRIVATE, fd, 0);
    close(fd);
    if (p == MAP_FAILED) return -1;
    void* q = mmap(p, 4096, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS | MAP_FIXED, -1, 0);
    if (q != p) return -1;
    memcpy(q, kReturn7, sizeof kReturn7);
    return mprotect(q, 4096, PROT_READ | PROT_EXEC) ? -1 : run(q);
}
static int memfd_two_views(void) {
    int fd = (int)syscall(SYS_memfd_create, "probe", MFD_CLOEXEC);
    if (fd < 0 || ftruncate(fd, 4096)) return -1;
    void* w = mmap(0, 4096, PROT_READ | PROT_WRITE, MAP_SHARED, fd, 0);
    void* x = mmap(0, 4096, PROT_READ | PROT_EXEC, MAP_SHARED, fd, 0);
    if (w == MAP_FAILED || x == MAP_FAILED) return -1;
    memcpy(w, kReturn7, sizeof kReturn7);
    return run(x);
}
static int exec_from_data(void) {
    int in = open("/system/bin/toybox", O_RDONLY), out = data_file(1);
    if (in < 0 || out < 0) return -1;
    char b[65536];
    for (ssize_t n; (n = read(in, b, sizeof b)) > 0;)
        if (write(out, b, (size_t)n) != n) return -1;
    close(in);
    close(out);
    execl(g_path, "true", (char*)0);
    return -1;
}
static int fixed(uintptr_t at) {
    void* p = mmap((void*)at, 4096, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS | MAP_FIXED_NOREPLACE, -1, 0);
    return p == (void*)at ? 0 : -1;
}
static int low_64k(void) { return fixed(0x10000); }
static int shared_data(void) { return fixed(0x7FFE0000); }
static int bits_47(void) { return fixed(0x7FF600000000); }
static int bits_39(void) { return fixed(0x7000000000); }
static int syscall_dispatch(void) { return prctl(59 /* PR_SET_SYSCALL_USER_DISPATCH */, 0, 0, 0, 0); }
static int trace_child(void) {
    pid_t c = fork();
    if (c == 0) {
        ptrace(PTRACE_TRACEME, 0, 0, 0);
        raise(SIGSTOP);
        _exit(0);
    }
    int st;
    waitpid(c, &st, 0);
    int ok = WIFSTOPPED(st) && ptrace(PTRACE_CONT, c, 0, 0) == 0;
    waitpid(c, &st, 0);
    return ok ? 0 : -1;
}
static int read_child(void) {
    static volatile int there = 7;
    int here = 0, p[2];
    if (pipe(p)) return -1;
    pid_t c = fork();
    if (c == 0) {
        there = 8;
        (void)!write(p[1], "x", 1);
        pause();
        _exit(0);
    }
    char b;
    (void)!read(p[0], &b, 1);
    struct iovec l = {&here, 4}, r = {(void*)&there, 4};
    long n = syscall(SYS_process_vm_readv, c, &l, 1, &r, 1, 0);
    int e = errno;
    kill(c, SIGKILL);
    waitpid(c, 0, 0);
    errno = e;
    return n == 4 && here == 8 ? 0 : -1;
}
static int shared_futex(void) {
    static int f = 0;
    struct timespec t = {0, 1000000};
    return syscall(SYS_futex, &f, FUTEX_WAIT_BITSET, 0, &t, 0, ~0u) == -1 && errno == ETIMEDOUT ? 0 : -1;
}
static int futex_waitv(void) { return syscall(449, 0, 0, 0, 0, 0) == -1 && errno != EINVAL ? -1 : 0; }
static int attribute(void) {
    uint32_t v = 6;
    close(data_file(0));
    return setxattr(g_path, "user.nt.attributes", &v, 4, 0);
}
static int fault_descriptor(void) { return (int)syscall(SYS_userfaultfd, O_CLOEXEC | 1); }
static int unshare_user(void) { return unshare(0x10000000); }

static void check(const char* what, int (*f)(void)) {
    int p[2];
    if (pipe(p)) return;
    fflush(stdout);
    pid_t c = fork();
    if (c == 0) {
        fcntl(p[1], F_SETFD, FD_CLOEXEC);
        errno = 0;
        int r = f();
        int e = r < 0 ? errno ? errno : -1 : 0;
        (void)!write(p[1], &e, sizeof e);
        _exit(0);
    }
    close(p[1]);
    int e = 0, st;
    ssize_t n = read(p[0], &e, sizeof e);
    close(p[0]);
    waitpid(c, &st, 0);
    if (WIFSIGNALED(st)) printf("%-52s killed: %s\n", what, strsignal(WTERMSIG(st)));
    else printf("%-52s %s\n", what, n <= 0 || e == 0 ? "ok" : e < 0 ? "wrong result" : strerror(e));
}

static void show(const char* path, const char* only) {
    FILE* f = fopen(path, "r");
    char l[512];
    while (f && fgets(l, sizeof l, f))
        if (!only || strstr(l, only)) printf("%s: %s%s", path, l, strchr(l, '\n') ? "" : "\n");
    if (f) fclose(f);
    else printf("%s: %s\n", path, strerror(errno));
}

static void children(void) {
    enum { N = 40 };
    pid_t c[N];
    printf("\n%d children:\n", N);
    fflush(stdout);
    for (int i = 0; i < N; i++)
        if ((c[i] = fork()) == 0) {
            prctl(PR_SET_PDEATHSIG, SIGKILL);
            for (;;) pause();
        }
    time_t t0 = time(0);
    for (int left = N; left > 0;) {
        int st;
        pid_t p = waitpid(-1, &st, 0);
        if (p < 0) break;
        printf("%4lds child %d ended: %s, %d left\n", (long)(time(0) - t0), p, WIFSIGNALED(st) ? strsignal(WTERMSIG(st)) : "exit", --left);
        fflush(stdout);
    }
}

int main(void) {
    snprintf(g_path, sizeof g_path, "%s/probe.bin", getenv("TMPDIR") ? getenv("TMPDIR") : ".");
    printf("page size %ld, uid %d\n", sysconf(_SC_PAGESIZE), getuid());
    show("/proc/self/attr/current", 0);
    show("/proc/self/status", "Seccomp");
    show("/proc/self/cgroup", 0);
    check("anonymous memory, writable and executable", anonymous_rwx);
    check("code from a file of the app (execute)", file_exec);
    check("the same after a change (execmod)", file_exec_changed);
    check("one page of it replaced by anonymous memory", file_replaced_by_anonymous);
    check("memfd, one view to write and one to execute", memfd_two_views);
    check("execve() of a file of the app", exec_from_data);
    check("memory at 0x10000", low_64k);
    check("memory at 0x7FFE0000", shared_data);
    check("memory at 0x7000000000 (39 bits)", bits_39);
    check("memory at 0x7FF600000000 (47 bits)", bits_47);
    check("prctl(PR_SET_SYSCALL_USER_DISPATCH)", syscall_dispatch);
    check("ptrace of a child", trace_child);
    check("process_vm_readv of a child", read_child);
    check("futex, FUTEX_WAIT_BITSET", shared_futex);
    check("futex_waitv", futex_waitv);
    check("setxattr user.*", attribute);
    check("userfaultfd", fault_descriptor);
    check("unshare(CLONE_NEWUSER)", unshare_user);
    unlink(g_path);
    if (access("children", F_OK) == 0) children();
    fflush(stdout);
    sleep(600);
    return 0;
}
