#pragma once
#include <android/log.h>
#include <stdatomic.h>
#include <stdbool.h>

#define LOG(...) __android_log_print(ANDROID_LOG_INFO, "OronixLab", __VA_ARGS__)
enum { SIDE = 256, WINDOWS = 2, ROUNDS = 3, STREAM = 120 };

struct exercise {
    int fd, index;
    bool dma;
    atomic_int result;
};

extern const char *lab_path;
void lab_wake(void);
void *lab_client(void *data);
