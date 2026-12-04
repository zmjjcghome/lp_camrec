package com.shf.camrec;

import java.io.FileDescriptor;

/**
 * Minimal JNI bridge for the zero-copy path.
 *
 * <p>Java's FileChannel.map() stats the fd before mapping and rejects regions
 * larger than the file size; ION/dma-buf fds report size 0, so it cannot be
 * used here. These three calls do exactly what xp_capture itself does: mmap
 * the shared buffer, copy the active rows, then munmap on stop.
 */
final class IonMapper {

    static {
        System.loadLibrary("camrec_shm");
    }

    /**
     * mmap an ION/dma-buf fd with MAP_SHARED.
     *
     * @return base address, or -1 when mmap failed
     */
    static native long mapFd(FileDescriptor fd, long size);

    /** munmap an address returned by {@link #mapFd(FileDescriptor, long)}. */
    static native void unmap(long address, long size);

    /**
     * Copy {@code rows} rows from mapped memory into a Java byte array.
     *
     * @return 0 on success, -1 on a bad address/array
     */
    static native int copyRows(long address, byte[] dst,
                               int rows, int srcStride, int dstStride, int rowBytes);

    private IonMapper() {
    }
}
