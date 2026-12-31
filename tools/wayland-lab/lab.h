#pragma once
#include <android/log.h>
#include <stdatomic.h>
#include <stdbool.h>

#ifdef PILOT_CLIENT
#include <stdio.h>
#define LOG(...) do { printf(__VA_ARGS__); putchar('\n'); } while (0)
#else
#define LOG(...) __android_log_print(ANDROID_LOG_INFO, "OronixLab", __VA_ARGS__)
#endif
enum { SIDE = 256, WINDOWS = 2, ROUNDS = 3, STREAM = 120 };

struct exercise {
    int fd, index;
    bool dma, external;
    atomic_int result;
};

extern const char *shm_path;
void lab_wake(void);
void *lab_client(void *data);
