# -*- coding: utf-8 -*-
"""
Frame-accurate location of the 360 feed freeze.

The recorder log stamps "[SIGNAL] frozen" only after N identical frames have
been seen, so the logged speed is always higher than the speed at which the
upstream source actually stopped. This script finds the real onset from the
pixels instead: it measures the inter-frame difference of the *scene area*
only, masking out both OSD layers (they keep changing while the scene is dead),
and reports the onset / recovery instants in seconds.

Usage:
    python sig_onset.py <video> [--dump]
"""
import subprocess, sys, os
import numpy as np
import imageio_ffmpeg

exe = imageio_ffmpeg.get_ffmpeg_exe()
FPS = 5
W, H = 320, 180

# 1280x720 layout -> 320x180 (scale x0.25)
OSD_INFO = (225, 5, 315, 30)      # x0..x1, y0..y1  right-top speed box
OSD_LOST = (75, 62, 245, 105)     # centre NO SIGNAL plate

MAD_FROZEN = 1.2                  # below this the scene is considered static
MIN_RUN = 5                       # >=5 samples (1.0 s) to count as a real freeze


def scene_mad(path):
    p = subprocess.Popen(
        [exe, '-v', 'error', '-i', path, '-vf', 'fps=%d,scale=%d:%d' % (FPS, W, H),
         '-pix_fmt', 'gray', '-f', 'rawvideo', '-'],
        stdout=subprocess.PIPE)
    fs = W * H
    prev = None
    out = []
    while True:
        b = p.stdout.read(fs)
        if len(b) < fs:
            break
        f = np.frombuffer(b, dtype=np.uint8).reshape(H, W).astype(np.int16)
        if prev is not None:
            d = np.abs(f - prev)
            d[OSD_INFO[1]:OSD_INFO[3], OSD_INFO[0]:OSD_INFO[2]] = 0
            d[OSD_LOST[1]:OSD_LOST[3], OSD_LOST[0]:OSD_LOST[2]] = 0
            out.append(float(d.mean()))
        prev = f
    p.stdout.close()
    p.wait()
    return np.array(out)


def runs(mad, thr=MAD_FROZEN, minrun=MIN_RUN):
    on = mad < thr
    res = []
    st = None
    for i, v in enumerate(on):
        if v and st is None:
            st = i
        elif not v and st is not None:
            if i - st >= minrun:
                res.append((st / FPS, i / FPS))
            st = None
    if st is not None and len(on) - st >= minrun:
        res.append((st / FPS, len(on) / FPS))
    return res


def crop_strip(path, times, out_prefix, scale=2):
    """Save the right-top OSD box at the given times so the speed can be read."""
    saved = []
    for t in times:
        o = '%s_%06.1f.png' % (out_prefix, t)
        subprocess.run([exe, '-v', 'error', '-y', '-ss', '%.2f' % t, '-i', path,
                        '-frames:v', '1', '-vf', 'crop=360:100:900:20,scale=%d:%d' % (360 * scale, 100 * scale),
                        o], check=False)
        if os.path.exists(o):
            saved.append((t, o))
    return saved


if __name__ == '__main__':
    path = sys.argv[1]
    mad = scene_mad(path)
    print('=== %s  %d samples (%.1fs) ===' % (os.path.basename(path), len(mad), len(mad) / FPS))
    print('MAD  p05=%.2f p50=%.2f p90=%.2f  min=%.2f' % (
        np.percentile(mad, 5), np.percentile(mad, 50), np.percentile(mad, 90), mad.min()))
    rr = runs(mad)
    print('冻结段 %d 个:' % len(rr))
    for a, b in rr:
        ia, ib = int(a * FPS) - 1, int(b * FPS) - 1
        pre = mad[max(0, ia - 10):ia]
        print('   %7.2fs ~ %7.2fs  (%5.2fs)   进入前MAD均%.2f' % (
            a, b, b - a, pre.mean() if len(pre) else float('nan')))
    if '--dump' in sys.argv:
        pre = os.path.splitext(path)[0] + '_osd'
        times = []
        for a, b in rr:
            times += [max(0, a - 2), max(0, a - 1), a, a + 1,
                      max(0, b - 1), b, b + 1, b + 2]
        crop_strip(path, sorted(set(times)), pre)
        print('OSD crops ->', pre + '_*.png')
