package io.github.fl0eb.nexwebcam;

import java.io.File;
import java.io.FileOutputStream;

/** Writes each line to disk at once, so the last line survives a crash or battery pull. */
final class TestLog {
    private final File inside;

    TestLog(File inside) {
        this.inside = inside;
        // Start over before the log gets large.
        if (inside.length() > 100000) inside.delete();
    }

    synchronized void line(String s) {
        // Only inside the app: the webcam must not write to the memory card.
        append(inside, (s + "\n").getBytes());
    }

    static void save(File f, byte[] d) throws java.io.IOException {
        write(new FileOutputStream(f), d, d.length);
    }

    private static void append(File f, byte[] d) {
        try {
            write(new FileOutputStream(f, true), d, d.length);
        } catch (Throwable ignored) {
        }
    }

    private static void write(FileOutputStream out, byte[] d, int len) throws java.io.IOException {
        try {
            out.write(d, 0, len);
            out.getFD().sync();
        } finally {
            out.close();
        }
    }
}
