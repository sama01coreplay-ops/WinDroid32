// Takes the kernel's place in the app and speaks its session protocol: shows a test picture (red, green, blue and
// white quarters, and a black square where the finger is) and writes what the app sends to the log.
//
//   app/probe/build.sh screen && cd app && gradle installDebug -Pwindroid32.kernel=work/build/probe
//
// To measure what drawing costs the app (setprop log.tag.W10M.frames DEBUG), a program in files/start is taken as
//   frames <width> <height>     60 changes a second of that size, for 20 seconds
#define _GNU_SOURCE
#include <pthread.h>
#include <stddef.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <sys/socket.h>
#include <sys/syscall.h>
#include <sys/un.h>
#include <time.h>
#include <unistd.h>

enum { HEADER = 4096 };
static int width, height, stride;
static uint8_t* memory;

static void draw(int px, int py) {
    for (int y = 0; y < height; y++) {
        uint32_t* row = (uint32_t*)(memory + HEADER + (size_t)y * stride);
        for (int x = 0; x < width; x++) {
            uint32_t c = y < height / 2 ? x < width / 2 ? 0xFF0000 : 0x00FF00 : x < width / 2 ? 0x0000FF : 0xFFFFFF;
            row[x] = abs(x - px) < 60 && abs(y - py) < 60 ? 0 : c;
        }
    }
}

static void frame(int to, int w, int h) {
    width = w, height = h, stride = (w * 4 + 255) & ~255;  // not simply the width
    int fd = (int)syscall(SYS_memfd_create, "screen", 1);
    size_t size = HEADER + (size_t)stride * h;
    if (fd < 0 || ftruncate(fd, (off_t)size)) exit(1);
    memory = mmap(0, size, PROT_READ | PROT_WRITE, MAP_SHARED, fd, 0);
    draw(-1000, -1000);
    char line[100];
    struct iovec v = {line, (size_t)sprintf(line, "f %d %d %d %d\n", w, h, stride, HEADER)};
    union { struct cmsghdr h; char b[CMSG_SPACE(sizeof(int))]; } c = {0};
    struct msghdr m = {.msg_iov = &v, .msg_iovlen = 1, .msg_control = c.b, .msg_controllen = sizeof c.b};
    c.h.cmsg_level = SOL_SOCKET, c.h.cmsg_type = SCM_RIGHTS, c.h.cmsg_len = CMSG_LEN(sizeof(int));
    memcpy(CMSG_DATA(&c.h), &fd, sizeof fd);
    sendmsg(to, &m, 0);
    close(fd);
}

static struct { int to, w, h; } show;

// A bar goes down through the part that changes.
static void* frames(void* unused) {
    struct timespec next;
    clock_gettime(CLOCK_MONOTONIC, &next);
    for (int n = 0; n < 1200; n++) {
        int x = (width - show.w) / 2, y = (height - show.h) / 2, bar = n * 16 % show.h;
        for (int r = 0; r < show.h; r++) {
            uint32_t* row = (uint32_t*)(memory + HEADER + (size_t)(y + r) * stride);
            uint32_t c = r - bar >= 0 && r - bar < 100 ? 0xFF8000 : 0x004080;
            for (int i = 0; i < show.w; i++) row[x + i] = c;
        }
        dprintf(show.to, "d %d %d %d %d\n", x, y, show.w, show.h);
        next.tv_nsec += 16666667;
        if (next.tv_nsec >= 1000000000) next.tv_nsec -= 1000000000, next.tv_sec++;
        clock_nanosleep(CLOCK_MONOTONIC, TIMER_ABSTIME, &next, 0);
    }
    return unused;
}

int main(int argc, char** argv) {
    setvbuf(stdout, 0, _IOLBF, 0);
    struct sockaddr_un a = {.sun_family = AF_UNIX};
    for (int i = 1; i + 1 < argc; i++)
        if (!strcmp(argv[i], "--session")) strncpy(a.sun_path + 1, argv[i + 1], sizeof a.sun_path - 2);
    int s = socket(AF_UNIX, SOCK_STREAM, 0);
    if (bind(s, (struct sockaddr*)&a, (socklen_t)(offsetof(struct sockaddr_un, sun_path) + 1 + strlen(a.sun_path + 1))) || listen(s, 1)) return 1;
    for (;;) {
        FILE* f = fdopen(accept(s, 0, 0), "r");
        char line[1000];
        int x, y, b;
        while (f && fgets(line, sizeof line, f)) {
            fputs(line, stdout);
            if (sscanf(line, "z %d %d", &x, &y) == 2 && x > 0) frame(fileno(f), x, y);
            if (sscanf(line, "r\tframes %d %d", &x, &y) == 2 && x <= width && y <= height) {
                pthread_t t;
                show.to = fileno(f), show.w = x, show.h = y;
                pthread_create(&t, 0, frames, 0);
            }
            // A finger that comes down in the uppermost lines: Windows restarts.
            if (sscanf(line, "T %*d %*d %*d d %d %d", &x, &y) == 2 && y < 60) {
                dprintf(fileno(f), "x 1\n");
                return 0;
            }
            if ((sscanf(line, "m %d %d %d", &x, &y, &b) == 3 || sscanf(line, "T %*d %*d %*d %*c %d %d", &x, &y) == 2) && memory) {
                draw(x, y);
                dprintf(fileno(f), "d 0 0 %d %d\n", width, height);
            }
        }
        if (f) fclose(f);
    }
}
