package com.shf.camrec;

/**
 * Common interface for the two cam1 consumers:
 *
 * <ul>
 *   <li>{@link Capture} - xp_capture --record &lt;FIFO&gt; (legacy fallback)</li>
 *   <li>{@link ZeroCopyCapture} - xp_capture --socket (ION fds, no FIFO)</li>
 * </ul>
 */
interface FrameSource {

    /** Null when no complete frame arrived within {@code timeoutMs}. */
    byte[] nextFrame(long timeoutMs);

    /** Give a frame acquired from {@link #nextFrame(long)} back to the pool. */
    void recycle(byte[] frame);

    /** True when the source cannot deliver more frames and should be rebuilt. */
    boolean isDead();

    /** Release process / socket / mappings. Safe to call from any thread. */
    void stop();

    /**
     * True when frames are the 1280x720 packed UYVY crop (row stride 2560),
     * which is what the zero-copy path hands to the recorder.
     */
    boolean isCompact();
}
