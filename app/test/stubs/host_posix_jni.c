#include "android_system_Os.h"
#include <errno.h>
#include <fcntl.h>
#include <sys/stat.h>
#include <unistd.h>

JNIEXPORT jintArray JNICALL Java_android_system_Os_flags(JNIEnv *env, jclass cls) {
    (void)cls;
    jint flags[] = {O_RDONLY, O_NOFOLLOW, O_NONBLOCK, O_CLOEXEC, O_WRONLY, O_CREAT, O_EXCL};
    jintArray result = (*env)->NewIntArray(env, 7);
    if (result) (*env)->SetIntArrayRegion(env, result, 0, 7, flags);
    return result;
}

JNIEXPORT jint JNICALL Java_android_system_Os_stat0(JNIEnv *env, jclass cls, jstring path, jint fd, jlongArray fields) {
    (void)cls;
    struct stat st;
    if (path) {
        const char *s = (*env)->GetStringUTFChars(env, path, NULL);
        if (!s) return -ENOMEM;
        int err = lstat(s, &st) == 0 ? 0 : errno;
        (*env)->ReleaseStringUTFChars(env, path, s);
        if (err) return -err;
    } else if (fstat(fd, &st) < 0) return -errno;
    jlong values[] = {st.st_size, st.st_dev, st.st_ino, st.st_mtime};
    (*env)->SetLongArrayRegion(env, fields, 0, 4, values);
    return st.st_mode;
}

JNIEXPORT jint JNICALL Java_android_system_Os_open0(JNIEnv *env, jclass cls, jstring path, jint flags, jint mode) {
    (void)cls;
    const char *s = (*env)->GetStringUTFChars(env, path, NULL);
    if (!s) return -ENOMEM;
    int fd = open(s, flags, mode);
    if (fd < 0) fd = -errno;
    (*env)->ReleaseStringUTFChars(env, path, s);
    return fd;
}

JNIEXPORT jint JNICALL Java_android_system_Os_read0(JNIEnv *env, jclass cls, jint fd, jbyteArray buf, jint off, jint len) {
    (void)cls;
    jbyte *b = (*env)->GetByteArrayElements(env, buf, NULL);
    if (!b) return -ENOMEM;
    ssize_t n = read(fd, b + off, len);
    if (n < 0) n = -errno;
    (*env)->ReleaseByteArrayElements(env, buf, b, 0);
    return (jint)n;
}

JNIEXPORT jint JNICALL Java_android_system_Os_close0(JNIEnv *env, jclass cls, jint fd) {
    (void)env; (void)cls;
    return close(fd) == 0 ? 0 : -errno;
}
