package com.shf.camrec;

import android.media.MediaCodec;
import android.media.MediaFormat;
import android.media.MediaMuxer;
import android.os.Bundle;

import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;

/**
 * One long-lived H.264 encoder feeding a sequence of MP4 segments.
 *
 * The encoder is never restarted: switching segments only swaps the MediaMuxer,
 * and the switch is deferred to the next sync frame so every file starts with a
 * clean key frame instead of one second of garbage.
 */
public final class Encoder {

    private static final int COLOR_NV12 = 21; // COLOR_FormatYUV420SemiPlanar

    private final MediaCodec enc;
    private final MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();

    private MediaMuxer mux;
    private MediaFormat outFmt;
    private int track = -1;
    private File current;
    private File justClosed;

    private boolean pendingSwitch;
    private File pendingNext;

    public Encoder(int bitrate, int fps) throws IOException {
        MediaFormat fmt = MediaFormat.createVideoFormat("video/avc",
                Recorder.DST_W, Recorder.DST_H);
        fmt.setInteger(MediaFormat.KEY_COLOR_FORMAT, COLOR_NV12);
        fmt.setInteger(MediaFormat.KEY_BIT_RATE, bitrate);
        fmt.setInteger(MediaFormat.KEY_FRAME_RATE, fps);
        fmt.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1);
        enc = MediaCodec.createEncoderByType("video/avc");
        enc.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
        enc.start();
    }

    public String codecName() {
        return enc.getName();
    }

    public void openSegment(File f) throws IOException {
        if (f.exists() && !f.delete()) throw new IOException("cannot delete " + f);
        current = f;
        mux = new MediaMuxer(f.getAbsolutePath(),
                MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
        track = -1;
        if (outFmt != null) {
            track = mux.addTrack(outFmt);
            mux.start();
        }
    }

    /** Asks for a key frame and flips to {@code next} as soon as one comes out. */
    public void requestSwitch(File next) {
        pendingNext = next;
        pendingSwitch = true;
        try {
            Bundle b = new Bundle();
            b.putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0);
            enc.setParameters(b);
        } catch (Throwable ignore) {
        }
    }

    public void feed(byte[] nv12, long ptsUs) {
        int idx = enc.dequeueInputBuffer(20000);
        if (idx >= 0) {
            ByteBuffer ib = enc.getInputBuffer(idx);
            if (ib != null) {
                ib.clear();
                ib.put(nv12, 0, nv12.length);
                enc.queueInputBuffer(idx, 0, nv12.length, ptsUs, 0);
            }
        }
        drain();
    }

    private void drain() {
        while (true) {
            int oi;
            try {
                oi = enc.dequeueOutputBuffer(info, 0);
            } catch (Throwable t) {
                return;
            }
            if (oi == MediaCodec.INFO_TRY_AGAIN_LATER) return;
            if (oi == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                outFmt = enc.getOutputFormat();
                if (mux != null && track < 0) {
                    track = mux.addTrack(outFmt);
                    mux.start();
                }
                continue;
            }
            if (oi < 0) continue;

            boolean key = (info.flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0;
            if (pendingSwitch && key && mux != null) {
                closeMux();
                try {
                    openSegment(pendingNext);
                } catch (IOException e) {
                    mux = null;
                }
                pendingSwitch = false;
                pendingNext = null;
            }

            if (mux != null && track >= 0 && info.size > 0) {
                ByteBuffer ob = enc.getOutputBuffer(oi);
                if (ob != null) {
                    ob.position(info.offset);
                    ob.limit(info.offset + info.size);
                    try {
                        mux.writeSampleData(track, ob, info);
                    } catch (Throwable ignore) {
                    }
                }
            }
            try {
                enc.releaseOutputBuffer(oi, false);
            } catch (Throwable ignore) {
            }
        }
    }

    /** Flushes the tail of the stream into the muxer and closes it. */
    public void finish() {
        try {
            int idx = enc.dequeueInputBuffer(50000);
            if (idx >= 0) {
                enc.queueInputBuffer(idx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
            }
            long deadline = System.currentTimeMillis() + 2000;
            while (System.currentTimeMillis() < deadline) {
                int oi = enc.dequeueOutputBuffer(info, 20);
                if (oi == MediaCodec.INFO_TRY_AGAIN_LATER) continue;
                if (oi == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    outFmt = enc.getOutputFormat();
                    if (mux != null && track < 0) {
                        track = mux.addTrack(outFmt);
                        mux.start();
                    }
                    continue;
                }
                if (oi < 0) continue;
                if (mux != null && track >= 0 && info.size > 0) {
                    ByteBuffer ob = enc.getOutputBuffer(oi);
                    if (ob != null) {
                        ob.position(info.offset);
                        ob.limit(info.offset + info.size);
                        try {
                            mux.writeSampleData(track, ob, info);
                        } catch (Throwable ignore) {
                        }
                    }
                }
                boolean eos = (info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
                try {
                    enc.releaseOutputBuffer(oi, false);
                } catch (Throwable ignore) {
                }
                if (eos) break;
            }
        } catch (Throwable ignore) {
        }
        closeMux();
    }

    private void closeMux() {
        if (mux != null) {
            try {
                mux.stop();
            } catch (Throwable ignore) {
            }
            try {
                mux.release();
            } catch (Throwable ignore) {
            }
            mux = null;
            track = -1;
            if (current != null) justClosed = current;
        }
    }

    /** Returns the segment that was just finalised, once. */
    public File takeClosed() {
        File f = justClosed;
        justClosed = null;
        return f;
    }

    public void release() {
        try {
            enc.stop();
        } catch (Throwable ignore) {
        }
        try {
            enc.release();
        } catch (Throwable ignore) {
        }
    }
}
