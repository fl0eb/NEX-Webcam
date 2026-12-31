package io.github.fl0eb.nexwebcam;

import java.util.zip.CRC32;

/** Counts live view frames. No Android or Sony classes, so it can be tested on a computer. */
final class FrameStats {
    private final CRC32 crc = new CRC32();
    private long last = -1;
    private long firstMs = -1, lastMs = -1;
    private long bytes, maxGap;
    int reads, frames, width, height, minSize = Integer.MAX_VALUE, maxSize;

    /** Returns true if this picture differs from the previous one. */
    boolean add(byte[] d, int len, long nowMs) {
        return add(d, len, len, nowMs);
    }

    /** The same, looking only at n bytes sampled from the picture. They must begin with its header. */
    boolean add(byte[] d, int n, int len, long nowMs) {
        reads++;
        crc.reset();
        crc.update(d, 0, n);
        long now = crc.getValue() << 20 ^ len;
        if (now == last) return false;
        last = now;
        if (firstMs < 0) firstMs = nowMs;
        else maxGap = Math.max(maxGap, nowMs - lastMs);
        lastMs = nowMs;
        times[frames % times.length] = nowMs;
        frames++;
        bytes += len;
        minSize = Math.min(minSize, len);
        maxSize = Math.max(maxSize, len);
        if (width == 0) readSize(d, n);
        return true;
    }

    private long countedPictures = -1, countedKb;

    /** Pictures the driver takes by itself: its counters so far. Returns true if there were new ones. */
    boolean count(long pictures, long kb, int w, int h, long nowMs) {
        width = w;
        height = h;
        if (countedPictures < 0 || pictures < countedPictures) {
            countedPictures = pictures;
            countedKb = kb;
            firstMs = lastMs = nowMs;
            return false;
        }
        int n = (int) (pictures - countedPictures);
        if (n == 0) return false;
        int size = (int) ((kb - countedKb) * 1024 / n);
        recent = (int) Math.round(n * 1000.0 / Math.max(1, nowMs - lastMs));
        countedPictures = pictures;
        countedKb = kb;
        reads += n;
        frames += n;
        bytes += (long) size * n;
        minSize = Math.min(minSize, size);
        maxSize = Math.max(maxSize, size);
        lastMs = nowMs;
        return true;
    }

    private int recent = -1;
    private final long[] times = new long[50];

    /** Pictures per second over the last 50 pictures. */
    int recent() {
        if (recent >= 0) return recent;
        long to = lastMs, from = times[frames % times.length];
        int n = times.length;
        if (frames <= n) {
            from = firstMs;
            n = frames;
        }
        return n < 2 || to == from ? 0 : (int) Math.round((n - 1) * 1000.0 / (to - from));
    }

    double fps() {
        return frames < 2 || lastMs == firstMs ? 0 : (frames - 1) * 1000.0 / (lastMs - firstMs);
    }

    /** Reads the real picture size from the JPEG header. */
    private void readSize(byte[] d, int len) {
        if (len < 4 || (d[0] & 255) != 0xff || (d[1] & 255) != 0xd8) return;
        int i = 2;
        while (i + 9 <= len) {
            if ((d[i] & 255) != 0xff) return;
            int m = d[i + 1] & 255;
            if (m == 0xff) { i++; continue; }
            if (m >= 0xc0 && m <= 0xcf && m != 0xc4 && m != 0xc8 && m != 0xcc) {
                height = (d[i + 5] & 255) << 8 | d[i + 6] & 255;
                width = (d[i + 7] & 255) << 8 | d[i + 8] & 255;
                return;
            }
            i += 2 + ((d[i + 2] & 255) << 8 | d[i + 3] & 255);
        }
    }

    String summary() {
        if (frames == 0) return "no frames (reads " + reads + ")";
        return width + "x" + height + ", " + Math.round(fps() * 10) / 10.0 + " fps, "
                + frames + " frames, " + bytes / frames / 1024 + " KB avg (" + minSize / 1024 + "-"
                + maxSize / 1024 + ")" + (recent >= 0 ? "" : ", longest gap " + maxGap + " ms");
    }
}
