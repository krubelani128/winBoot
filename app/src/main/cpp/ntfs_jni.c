#include <jni.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#include "winboot_ntfs_core.h"

typedef struct JniIoBridge {
    JavaVM *jvm;
    JNIEnv *env;
    jobject callback;
    jmethodID read_mid;
    jmethodID write_mid;
    jmethodID log_mid;
    jbyteArray scratch_buf;
    int32_t scratch_cap;
    WinBootIoContext io;
} JniIoBridge;

typedef struct JniVolumeHandle {
    JniIoBridge *bridge;
    WinBootNtfsVolume *vol;
} JniVolumeHandle;

static char g_last_error[512] = "";

static void set_global_err(const char *msg) {
    snprintf(g_last_error, sizeof(g_last_error), "%s", msg ? msg : "NTFS error");
}

static int ensure_scratch(JniIoBridge *b, int32_t needed) {
    if (b->scratch_buf && b->scratch_cap >= needed) return 0;
    if (b->scratch_buf) {
        (*b->env)->DeleteGlobalRef(b->env, b->scratch_buf);
        b->scratch_buf = NULL;
        b->scratch_cap = 0;
    }
    int32_t alloc_sz = needed < (64 * 1024) ? (64 * 1024) : needed;
    jbyteArray local = (*b->env)->NewByteArray(b->env, alloc_sz);
    if (!local) return -1;
    b->scratch_buf = (jbyteArray)(*b->env)->NewGlobalRef(b->env, local);
    (*b->env)->DeleteLocalRef(b->env, local);
    if (!b->scratch_buf) return -1;
    b->scratch_cap = alloc_sz;
    return 0;
}

static int jni_read_blocks(void *user_ctx, int64_t lba, int32_t block_count, uint8_t *out_buf) {
    JniIoBridge *b = (JniIoBridge *)user_ctx;
    int32_t bytes = block_count * b->io.block_size;
    if (ensure_scratch(b, bytes) != 0) return -1;

    jint rc = (*b->env)->CallIntMethod(b->env, b->callback, b->read_mid, (jlong)lba, (jint)block_count, b->scratch_buf);
    if ((*b->env)->ExceptionCheck(b->env)) {
        (*b->env)->ExceptionClear(b->env);
        return -1;
    }
    if (rc != 0) return -1;

    (*b->env)->GetByteArrayRegion(b->env, b->scratch_buf, 0, bytes, (jbyte *)out_buf);
    return 0;
}

static int jni_write_blocks(void *user_ctx, int64_t lba, int32_t block_count, const uint8_t *in_buf) {
    JniIoBridge *b = (JniIoBridge *)user_ctx;
    int32_t bytes = block_count * b->io.block_size;
    if (ensure_scratch(b, bytes) != 0) return -1;

    (*b->env)->SetByteArrayRegion(b->env, b->scratch_buf, 0, bytes, (const jbyte *)in_buf);
    jint rc = (*b->env)->CallIntMethod(b->env, b->callback, b->write_mid, (jlong)lba, (jint)block_count, b->scratch_buf);
    if ((*b->env)->ExceptionCheck(b->env)) {
        (*b->env)->ExceptionClear(b->env);
        return -1;
    }
    return rc == 0 ? 0 : -1;
}

static void jni_log_msg(void *user_ctx, int level, const char *msg) {
    JniIoBridge *b = (JniIoBridge *)user_ctx;
    if (!b || !b->env || !b->log_mid || !msg) return;
    jstring jmsg = (*b->env)->NewStringUTF(b->env, msg);
    if (!jmsg) return;
    (*b->env)->CallVoidMethod(b->env, b->callback, b->log_mid, (jint)level, jmsg);
    if ((*b->env)->ExceptionCheck(b->env)) {
        (*b->env)->ExceptionClear(b->env);
    }
    (*b->env)->DeleteLocalRef(b->env, jmsg);
}

static JniIoBridge *create_bridge(
    JNIEnv *env,
    jobject callback,
    jlong part_start_lba,
    jlong sector_count,
    jint block_size,
    jboolean read_only
) {
    JniIoBridge *b = (JniIoBridge *)calloc(1, sizeof(JniIoBridge));
    if (!b) return NULL;
    (*env)->GetJavaVM(env, &b->jvm);
    b->env = env;
    b->callback = (*env)->NewGlobalRef(env, callback);

    jclass cls = (*env)->GetObjectClass(env, callback);
    b->read_mid = (*env)->GetMethodID(env, cls, "readBlocks", "(JI[B)I");
    b->write_mid = (*env)->GetMethodID(env, cls, "writeBlocks", "(JI[B)I");
    b->log_mid = (*env)->GetMethodID(env, cls, "onLog", "(ILjava/lang/String;)V");
    (*env)->DeleteLocalRef(env, cls);

    if (!b->read_mid || !b->write_mid) {
        set_global_err("Missing readBlocks/writeBlocks methods on NTFS callback object.");
        (*env)->DeleteGlobalRef(env, b->callback);
        free(b);
        return NULL;
    }

    if (wb_io_init(&b->io, part_start_lba, sector_count, block_size, read_only ? 1 : 0,
                   jni_read_blocks, jni_write_blocks, jni_log_msg, b) != 0) {
        set_global_err("Failed to initialize NTFS block I/O buffers.");
        (*env)->DeleteGlobalRef(env, b->callback);
        free(b);
        return NULL;
    }
    return b;
}

static void destroy_bridge(JNIEnv *env, JniIoBridge *b) {
    if (!b) return;
    wb_io_destroy(&b->io);
    if (b->scratch_buf) {
        (*env)->DeleteGlobalRef(env, b->scratch_buf);
        b->scratch_buf = NULL;
    }
    if (b->callback) {
        (*env)->DeleteGlobalRef(env, b->callback);
        b->callback = NULL;
    }
    free(b);
}

JNIEXPORT jint JNICALL
Java_com_winboot_usb_fs_NtfsNative_nativeFormat(
    JNIEnv *env, jclass clazz,
    jobject callback,
    jlong part_start_lba,
    jlong sector_count,
    jint block_size,
    jstring volume_label,
    jint cluster_size
) {
    (void)clazz;
    JniIoBridge *b = create_bridge(env, callback, part_start_lba, sector_count, block_size, JNI_FALSE);
    if (!b) return -1;

    const char *label = volume_label ? (*env)->GetStringUTFChars(env, volume_label, NULL) : "WINBOOT";
    int rc = wb_ntfs_format(&b->io, label, cluster_size);
    if (volume_label && label) {
        (*env)->ReleaseStringUTFChars(env, volume_label, label);
    }
    if (rc != 0) {
        set_global_err(b->io.last_error[0] ? b->io.last_error : "mkntfs format failed.");
    }
    destroy_bridge(env, b);
    return (jint)rc;
}

JNIEXPORT jlong JNICALL
Java_com_winboot_usb_fs_NtfsNative_nativeOpen(
    JNIEnv *env, jclass clazz,
    jobject callback,
    jlong part_start_lba,
    jlong sector_count,
    jint block_size,
    jboolean read_only
) {
    (void)clazz;
    JniIoBridge *b = create_bridge(env, callback, part_start_lba, sector_count, block_size, read_only);
    if (!b) return 0L;

    char err[512] = "";
    WinBootNtfsVolume *vol = wb_ntfs_open(&b->io, read_only ? 1 : 0, err, (int)sizeof(err));
    if (!vol) {
        set_global_err(err[0] ? err : "Failed to mount NTFS volume.");
        destroy_bridge(env, b);
        return 0L;
    }

    JniVolumeHandle *h = (JniVolumeHandle *)calloc(1, sizeof(JniVolumeHandle));
    if (!h) {
        wb_ntfs_close(vol);
        destroy_bridge(env, b);
        return 0L;
    }
    h->bridge = b;
    h->vol = vol;
    return (jlong)(intptr_t)h;
}

JNIEXPORT jint JNICALL
Java_com_winboot_usb_fs_NtfsNative_nativeMkdir(JNIEnv *env, jclass clazz, jlong handle, jstring rel_path) {
    (void)clazz;
    JniVolumeHandle *h = (JniVolumeHandle *)(intptr_t)handle;
    if (!h || !rel_path) return -1;
    h->bridge->env = env;
    const char *path = (*env)->GetStringUTFChars(env, rel_path, NULL);
    int rc = wb_ntfs_mkdir(h->vol, path);
    (*env)->ReleaseStringUTFChars(env, rel_path, path);
    return (jint)rc;
}

JNIEXPORT jlong JNICALL
Java_com_winboot_usb_fs_NtfsNative_nativeCreateFile(JNIEnv *env, jclass clazz, jlong handle, jstring rel_path) {
    (void)clazz;
    JniVolumeHandle *h = (JniVolumeHandle *)(intptr_t)handle;
    if (!h || !rel_path) return 0L;
    h->bridge->env = env;
    const char *path = (*env)->GetStringUTFChars(env, rel_path, NULL);
    WinBootNtfsFile *f = wb_ntfs_create_file(h->vol, path);
    (*env)->ReleaseStringUTFChars(env, rel_path, path);
    return (jlong)(intptr_t)f;
}

JNIEXPORT jlong JNICALL
Java_com_winboot_usb_fs_NtfsNative_nativeWriteFile(
    JNIEnv *env, jclass clazz,
    jlong vol_handle,
    jlong file_handle,
    jbyteArray buffer,
    jint offset,
    jint length
) {
    (void)clazz;
    JniVolumeHandle *h = (JniVolumeHandle *)(intptr_t)vol_handle;
    WinBootNtfsFile *f = (WinBootNtfsFile *)(intptr_t)file_handle;
    if (!h || !f || !buffer || length < 0 || offset < 0) return -1L;
    if (length == 0) return 0L;

    h->bridge->env = env;
    jbyte *ptr = (*env)->GetByteArrayElements(env, buffer, NULL);
    if (!ptr) return -1L;
    int64_t written = wb_ntfs_write_file(f, (const uint8_t *)(ptr + offset), (int64_t)length);
    (*env)->ReleaseByteArrayElements(env, buffer, ptr, JNI_ABORT);
    return (jlong)written;
}

JNIEXPORT jint JNICALL
Java_com_winboot_usb_fs_NtfsNative_nativeCloseFile(JNIEnv *env, jclass clazz, jlong vol_handle, jlong file_handle) {
    (void)clazz;
    JniVolumeHandle *h = (JniVolumeHandle *)(intptr_t)vol_handle;
    WinBootNtfsFile *f = (WinBootNtfsFile *)(intptr_t)file_handle;
    if (h) h->bridge->env = env;
    return (jint)wb_ntfs_close_file(f);
}

JNIEXPORT jlong JNICALL
Java_com_winboot_usb_fs_NtfsNative_nativeStatFile(JNIEnv *env, jclass clazz, jlong handle, jstring rel_path) {
    (void)clazz;
    JniVolumeHandle *h = (JniVolumeHandle *)(intptr_t)handle;
    if (!h || !rel_path) return -1L;
    h->bridge->env = env;
    const char *path = (*env)->GetStringUTFChars(env, rel_path, NULL);
    int64_t sz = wb_ntfs_stat_file(h->vol, path);
    (*env)->ReleaseStringUTFChars(env, rel_path, path);
    return (jlong)sz;
}

JNIEXPORT jlong JNICALL
Java_com_winboot_usb_fs_NtfsNative_nativeGetUsedBytes(JNIEnv *env, jclass clazz, jlong handle) {
    (void)clazz;
    JniVolumeHandle *h = (JniVolumeHandle *)(intptr_t)handle;
    if (!h) return -1L;
    h->bridge->env = env;
    return (jlong)wb_ntfs_get_used_bytes(h->vol);
}

JNIEXPORT jstring JNICALL
Java_com_winboot_usb_fs_NtfsNative_nativeGetLastError(JNIEnv *env, jclass clazz, jlong handle) {
    (void)clazz;
    JniVolumeHandle *h = (JniVolumeHandle *)(intptr_t)handle;
    const char *msg = h ? wb_ntfs_last_error(h->vol) : g_last_error;
    return (*env)->NewStringUTF(env, msg ? msg : "NTFS error");
}

JNIEXPORT jstring JNICALL
Java_com_winboot_usb_fs_NtfsNative_nativeGetGlobalError(JNIEnv *env, jclass clazz) {
    (void)clazz;
    return (*env)->NewStringUTF(env, g_last_error);
}

JNIEXPORT jint JNICALL
Java_com_winboot_usb_fs_NtfsNative_nativeClose(JNIEnv *env, jclass clazz, jlong handle) {
    (void)clazz;
    JniVolumeHandle *h = (JniVolumeHandle *)(intptr_t)handle;
    if (!h) return 0;
    h->bridge->env = env;
    int rc = wb_ntfs_close(h->vol);
    if (rc != 0) {
        set_global_err(h->bridge->io.last_error);
    }
    destroy_bridge(env, h->bridge);
    free(h);
    return (jint)rc;
}
