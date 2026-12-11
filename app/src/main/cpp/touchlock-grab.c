/*
 * touchlock-grab — grab an evdev input device (EVIOCGRAB) for N seconds,
 * then release it. Built by CI with the Android NDK (static, arm64 + armv7a).
 *
 * Usage: touchlock-grab <device> <seconds> [status-file]
 *   <device>      e.g. /dev/input/event2  (the touchscreen node)
 *   <seconds>     how long to hold the grab (0 = hold until killed)
 *   [status-file] optional file that always carries the current state:
 *                 "GRABBED", "RELEASED", or "ERROR <reason>"
 *
 * Behaviour:
 *   - Opens the device O_RDONLY and issues EVIOCGRAB(1). While grabbed, the
 *     kernel delivers that device's events ONLY to this process, which
 *     reads and discards them. Physical touch therefore does nothing.
 *     Injected taps (InputManager / `input tap`) do NOT come from the
 *     physical device, so they keep working.
 *   - v1.0.3: O_RDONLY is REQUIRED, not O_RDWR. The helper runs as shell
 *     (uid 2000) via Shizuku; shell is in the input group so the node is
 *     openable, but SELinux lets shell only READ input devices — an
 *     O_RDWR open fails with EACCES ("Permission denied"), which is the
 *     v1.0.2 on-phone failure. EVIOCGRAB works on a read-only fd
 *     (evtest --grab also opens O_RDONLY).
 *   - Holds the grab for <seconds> (checked in 1-second steps on the
 *     monotonic clock), then EVIOCGRAB(0) and exits 0.
 *   - On SIGTERM / SIGINT it releases immediately and exits 0.
 *   - If the process is killed hard (SIGKILL) or dies, the kernel closes
 *     the fd and the grab is released automatically. The grab can never
 *     get stuck on its own.
 *
 * Exit codes: 0 released normally, 1 usage error, 2 cannot open device,
 *             3 grab ioctl failed.
 */

#define _GNU_SOURCE
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <fcntl.h>
#include <unistd.h>
#include <errno.h>
#include <signal.h>
#include <time.h>
#include <sys/ioctl.h>
#include <linux/input.h>

#ifndef EVIOCGRAB
#define EVIOCGRAB _IOW('E', 0x90, int)
#endif

static volatile sig_atomic_t stop_requested = 0;

static void on_signal(int sig) {
    (void)sig;
    stop_requested = 1;
}

static void write_status(const char *path, const char *text) {
    FILE *f;
    if (path == NULL) return;
    f = fopen(path, "w");
    if (f != NULL) {
        fputs(text, f);
        fclose(f);
    }
}

/* Drain any queued events (non-blocking) and throw them away, so the
 * kernel queue never fills up while the device is grabbed. */
static void drain_events(int fd) {
    unsigned char buf[256];
    int flags = fcntl(fd, F_GETFL, 0);
    if (flags < 0) return;
    (void)fcntl(fd, F_SETFL, flags | O_NONBLOCK);
    for (;;) {
        ssize_t n = read(fd, buf, sizeof(buf));
        if (n <= 0) break;
    }
    (void)fcntl(fd, F_SETFL, flags);
}

int main(int argc, char **argv) {
    const char *dev;
    const char *status_path = NULL;
    long seconds;
    int fd;
    int grab = 1;
    struct timespec start, now;
    char msg[256];

    if (argc < 3) {
        fprintf(stderr, "usage: %s <device> <seconds> [status-file]\n", argv[0]);
        return 1;
    }
    dev = argv[1];
    seconds = strtol(argv[2], NULL, 10);
    if (seconds < 0) seconds = 0;
    if (argc >= 4) status_path = argv[3];

    signal(SIGTERM, on_signal);
    signal(SIGINT, on_signal);

    fd = open(dev, O_RDONLY);
    if (fd < 0) {
        fprintf(stderr, "open %s failed: %s\n", dev, strerror(errno));
        (void)snprintf(msg, sizeof(msg), "ERROR open failed: %s\n", strerror(errno));
        write_status(status_path, msg);
        return 2;
    }

    if (ioctl(fd, EVIOCGRAB, &grab) != 0) {
        fprintf(stderr, "EVIOCGRAB %s failed: %s\n", dev, strerror(errno));
        (void)snprintf(msg, sizeof(msg), "ERROR grab failed: %s\n", strerror(errno));
        write_status(status_path, msg);
        close(fd);
        return 3;
    }

    printf("GRABBED %s\n", dev);
    fflush(stdout);
    write_status(status_path, "GRABBED\n");

    clock_gettime(CLOCK_MONOTONIC, &start);
    for (;;) {
        long elapsed;
        if (stop_requested) break;
        if (seconds > 0) {
            clock_gettime(CLOCK_MONOTONIC, &now);
            elapsed = (long)(now.tv_sec - start.tv_sec);
            if (elapsed >= seconds) break;
        }
        /* Sleep one second at a time so SIGTERM is noticed promptly
         * (sleep is interrupted by the signal handler). */
        sleep(1);
        drain_events(fd);
    }

    grab = 0;
    (void)ioctl(fd, EVIOCGRAB, &grab);
    printf("RELEASED %s\n", dev);
    fflush(stdout);
    write_status(status_path, "RELEASED\n");
    close(fd);
    return 0;
}
