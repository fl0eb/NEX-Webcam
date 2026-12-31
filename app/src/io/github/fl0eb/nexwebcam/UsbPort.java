package io.github.fl0eb.nexwebcam;

import android.os.SystemClock;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;

/**
 * Hands pictures to the usbg_uvc kernel driver. The driver only takes the USB port
 * while no Sony USB mode is running, so starting is retried once a second.
 */
final class UsbPort {
    private static final File DEVICE = new File("/uvcdev");
    private volatile RandomAccessFile port;
    private volatile boolean started;
    private String settings = "";
    /** H.264 offered to the computer: what the driver knows (null = not told yet), and what is wanted. */
    private Boolean offered;
    private volatile boolean h264;
    volatile String state = "USB driver not opened yet";

    /** Tries to start until it works, then reports the driver's counters. */
    void everySecond() {
        try {
            if (!connect()) return;
            String otg = otgState();
            boolean cable = otg.startsWith("01", 6);
            if (started && !cable) {
                command("UVC-");
                started = false;
            }
            if (offered == null || offered != h264) {
                // The computer only looks at the formats when the webcam appears.
                command("UVC-");
                started = false;
                command(h264 ? "UVCH" : "UVCJ");
                offered = h264;
                SystemClock.sleep(500);
            }
            if (!cable) {
                state = "USB waiting for the cable, otg " + otg;
                return;
            }
            if (!started) {
                command("UVC+");
                started = true;
            }
            state = "USB on: " + status();
        } catch (IOException e) {
            state = "USB waiting: " + e.getMessage() + ", otg " + otgState();
        }
    }

    /** Opens the driver. */
    synchronized boolean connect() throws IOException {
        if (port != null) return true;
        // "rw" would create a plain file if the driver is missing.
        if (!DEVICE.exists()) {
            state = "USB driver not loaded";
            return false;
        }
        port = new RandomAccessFile(DEVICE, "rw");
        return true;
    }

    /** H.264 and MJPEG, or only MJPEG. The webcam disappears for a moment and comes back with it. */
    void offer(boolean h264) {
        this.h264 = h264;
    }

    /** Tells the driver what was set on the camera, so the computer reads the right values. */
    void tell(String settings) {
        RandomAccessFile p = port;
        if (p == null) return;
        try {
            p.write(("UVC=" + settings.replace('=', ' ')).getBytes("US-ASCII"));
        } catch (IOException e) {
            state = "USB settings: " + e.getMessage();
        }
    }

    boolean open() {
        return port != null;
    }

    private synchronized String status() throws IOException {
        byte[] b = new byte[900];
        port.seek(0);
        int n = port.read(b);
        return n > 0 ? new String(b, 0, n, "US-ASCII").trim() : "?";
    }

    /** The settings line of the driver, for example "ev=0 con=3 iso=0 ... ctl=2", or null if nothing changed. */
    String newSettings() {
        if (port == null) return null;
        try {
            String s = status();
            int line = s.indexOf('\n');
            if (line < 0) return null;
            s = s.substring(line + 1);
            if (s.equals(settings)) return null;
            settings = s;
            return s;
        } catch (IOException e) {
            return null;
        }
    }

    /**
     * If the driver takes the pictures straight from the packer: how many so far, and how many KB. Otherwise null, then
     * the app has to fetch and send them.
     */
    long[] direct() {
        if (port == null) return null;
        try {
            String s = status();
            if (value(s, " direct=") != 1) return null;
            return new long[] { value(s, " packed="), value(s, " kb=") };
        } catch (Exception e) {
            return null;
        }
    }

    private static long value(String s, String name) {
        int a = s.indexOf(name);
        if (a < 0) return -1;
        a += name.length();
        int b = a;
        while (b < s.length() && Character.isDigit(s.charAt(b))) b++;
        return a == b ? -1 : Long.parseLong(s.substring(a, b));
    }

    /** For the small line on the camera screen. */
    String shortState() {
        if (!started) return state.indexOf("waiting for the cable") > 0 ? "Plug in the USB cable" : "USB not ready";
        return state.indexOf("streaming=1") > 0 ? "Webcam in use" : "Webcam ready";
    }

    /** Controller mode, connector, power on the cable (01 = yes), speed: for example "02 02 01 00". */
    private static String otgState() {
        try {
            BufferedReader r = new BufferedReader(new FileReader("/proc/usb_otg"));
            try {
                String s = r.readLine();
                return s == null ? "" : s;
            } finally {
                r.close();
            }
        } catch (IOException e) {
            return "?";
        }
    }

    /** The driver takes one whole picture per write. */
    void send(ByteBuffer jpeg) {
        if (!started) return;
        try {
            port.getChannel().write(jpeg);
        } catch (IOException e) {
            state = "USB write: " + e.getMessage();
        }
    }

    void close() {
        if (port == null) return;
        try {
            if (started) command("UVC-");
        } catch (IOException e) {
            state = "USB stop: " + e.getMessage();
        }
        try {
            port.close();
        } catch (IOException ignored) {
        }
        port = null;
        started = false;
        offered = null;
    }

    void command(String c) throws IOException {
        if (port == null) throw new IOException("USB driver not open");
        port.write(c.getBytes("US-ASCII"));
    }
}
