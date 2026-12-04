/*
 * camrec_shm - mmap/copy helpers for the xp_capture --socket ION buffers.
 *
 * Java's FileChannel.map() fstats the fd and refuses a region larger than the
 * file size; ION/dma-buf fds report size 0. These calls do exactly what
 * xp_capture itself does: mmap(MAP_SHARED), memcpy the active rows, munmap.
 */
#include <jni.h>
#include <stdint.h>
#include <string.h>
#include <sys/mman.h>
#include <unistd.h>

static int fd_of(JNIEnv *env, jobject fdObj) {
    jclass cls = (*env)->FindClass(env, "java/io/FileDescriptor");
    if (cls == NULL) return -1;
    jfieldID fid = (*env)->GetFieldID(env, cls, "descriptor", "I");
    if (fid == NULL) {
        /* Some builds name the int field "fd"; clear the pending exception. */
        (*env)->ExceptionClear(env);
        fid = (*env)->GetFieldID(env, cls, "fd", "I");
    }
    if (fid == NULL) return -1;
    return (*env)->GetIntField(env, fdObj, fid);
}

JNIEXPORT jlong JNICALL
Java_com_shf_camrec_IonMapper_mapFd(JNIEnv *env, jclass clazz, jobject fdObj, jlong size) {
    (void) clazz;
    int fd = fd_of(env, fdObj);
    if (fd < 0 || size <= 0) return -1;

    void *p = mmap(NULL, (size_t) size, PROT_READ, MAP_SHARED, fd, 0);
    if (p == MAP_FAILED) {
        /* Some ION heaps require a writable mapping even for reads. */
        p = mmap(NULL, (size_t) size, PROT_READ | PROT_WRITE, MAP_SHARED, fd, 0);
    }
    if (p == MAP_FAILED) return -1;
    return (jlong) (uintptr_t) p;
}

JNIEXPORT void JNICALL
Java_com_shf_camrec_IonMapper_unmap(JNIEnv *env, jclass clazz, jlong address, jlong size) {
    (void) env;
    (void) clazz;
    if (address > 0 && size > 0) {
        munmap((void *) (uintptr_t) address, (size_t) size);
    }
}

JNIEXPORT jint JNICALL
Java_com_shf_camrec_IonMapper_copyRows(JNIEnv *env, jclass clazz, jlong address,
                                       jbyteArray dst, jint rows, jint srcStride,
                                       jint dstStride, jint rowBytes) {
    (void) clazz;
    if (address <= 0 || dst == NULL || rows <= 0
            || rowBytes <= 0 || srcStride < rowBytes || dstStride < rowBytes) {
        return -1;
    }

    jbyte *d = (*env)->GetPrimitiveArrayCritical(env, dst, NULL);
    if (d == NULL) return -1;

    const uint8_t *s = (const uint8_t *) (uintptr_t) address;
    for (jint y = 0; y < rows; y++) {
        memcpy(d + (size_t) y * dstStride,
               s + (size_t) y * srcStride,
               (size_t) rowBytes);
    }
    (*env)->ReleasePrimitiveArrayCritical(env, dst, d, 0);
    return 0;
}
