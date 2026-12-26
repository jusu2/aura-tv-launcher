#include <android/bitmap.h>
#include <fcntl.h>
#include <jni.h>
#include <stdint.h>
#include <sys/statvfs.h>
#include <unistd.h>

/* Official NDK zero-copy Bitmap lock (RGBA_8888 only). Returns 1 on success, 0 on failure. */
int aura_bitmap_lock(
    JNIEnv *env,
    jobject bitmap,
    uint32_t *out_w,
    uint32_t *out_h,
    uint32_t *out_stride,
    void **out_pixels
) {
    if (!env || !bitmap || !out_w || !out_h || !out_stride || !out_pixels) return 0;
    AndroidBitmapInfo info;
    if (AndroidBitmap_getInfo(env, bitmap, &info) != ANDROID_BITMAP_RESULT_SUCCESS) return 0;
    if (info.format != ANDROID_BITMAP_FORMAT_RGBA_8888 || info.width == 0 || info.height == 0) return 0;
    void *addr = NULL;
    if (AndroidBitmap_lockPixels(env, bitmap, &addr) != ANDROID_BITMAP_RESULT_SUCCESS || !addr) return 0;
    *out_w = info.width;
    *out_h = info.height;
    *out_stride = info.stride;
    *out_pixels = addr;
    return 1;
}

void aura_bitmap_unlock(JNIEnv *env, jobject bitmap) {
    if (env && bitmap) {
        AndroidBitmap_unlockPixels(env, bitmap);
    }
}

void aura_set_long_region(JNIEnv *env, jlongArray arr, jsize len, const jlong *src) {
    if (!env || !arr || !src || len <= 0) return;
    if ((*env)->GetArrayLength(env, arr) < len) return;
    (*env)->SetLongArrayRegion(env, arr, 0, len, src);
}

void aura_set_int_region(JNIEnv *env, jintArray arr, jsize len, const jint *src) {
    if (!env || !arr || !src || len <= 0) return;
    if ((*env)->GetArrayLength(env, arr) < len) return;
    (*env)->SetIntArrayRegion(env, arr, 0, len, src);
}

const char *aura_get_utf_chars(JNIEnv *env, jstring s) {
    if (!env || !s) return NULL;
    return (*env)->GetStringUTFChars(env, s, NULL);
}

void aura_release_utf_chars(JNIEnv *env, jstring s, const char *chars) {
    if (env && s && chars) {
        (*env)->ReleaseStringUTFChars(env, s, chars);
    }
}

/* Raw POSIX zero-allocation read into caller's stack buffer. Returns byte count or -1. */
int aura_read_file_bytes(const char *path, uint8_t *buf, int cap) {
    if (!path || !buf || cap <= 0) return -1;
    int fd = open(path, O_RDONLY | O_CLOEXEC);
    if (fd < 0) return -1;
    int total = 0;
    while (total < cap) {
        ssize_t n = read(fd, buf + total, (size_t)(cap - total));
        if (n <= 0) break;
        total += (int)n;
    }
    close(fd);
    return total;
}

/* ABI-exact POSIX statvfs available bytes for both armeabi-v7a and arm64-v8a. */
int64_t aura_statvfs_avail_bytes(const char *path) {
    if (!path) return -1;
    struct statvfs st;
    if (statvfs(path, &st) != 0) return -1;
    uint64_t bsize = st.f_frsize ? (uint64_t)st.f_frsize : (uint64_t)st.f_bsize;
    return (int64_t)((uint64_t)st.f_bavail * bsize);
}
