package io.github.fl0eb.nexwebcam;

import android.content.Context;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.FileReader;
import java.io.InputStream;
import java.io.RandomAccessFile;

/** Loads the USB webcam driver and enlarges the preview buffer. RAM only: gone after a restart. */
final class Setup {
    private static final String[] FILES = { "setup.sh", "previewmem.ko", "usbg_uvc.ko" };
    private static final String[] USB_MODE = { "usbmode.sh", "usbmode.txt", "menu.txt", "poke.ko", "replug.sh", "replug.ko" };
    private static final int MENU_TEXT = 0x108e;   // Sony's number of the unused text "PC Remote"

    private static native int run(byte[] command);

    /** Sends one message to a part of the camera, see Movie and Encoder. */
    static native int send(int to, byte[] message);

    private Setup() {
    }

    /** Returns "ok" or what went wrong. Takes a second or two, so do not call it on the main thread. */
    static String load(Context c) {
        try {
            System.loadLibrary("webcamsetup");
            File dir = c.getFilesDir();
            for (String f : FILES) copy(c, f, new File(dir, f));
            new File("/data/local/tmp/nexwebcam.try").delete();   // opening the app lifts the safety stop of usbmode.sh
            File done = new File(dir, "setup.done");
            if (done.exists() && !done.delete()) return "cannot write to the app folder";
            String[] at = addresses("usb_gadgetcore_ioctl", "usb_otgcore_ioctl");
            if (at[0] == null || at[1] == null) return "unknown firmware, USB functions not found";
            int rc = run(("sh /android" + dir.getPath() + "/setup.sh " + at[0] + " " + at[1]).getBytes("US-ASCII"));
            if (rc != 0) return "root command failed: " + rc;
            for (int i = 0; i < 300; i++) {
                Thread.sleep(100);
                if (!done.exists()) continue;
                BufferedReader r = new BufferedReader(new FileReader(done));
                try {
                    String s = r.readLine();
                    return s == null ? "no answer" : s;
                } finally {
                    r.close();
                }
            }
            return "no answer from the setup";
        } catch (Throwable t) {
            return t.toString();
        }
    }

    /** Starts usbmode.sh as root and returns at once. The script writes usbmode.log. */
    static String usbMode(Context c) {
        try {
            System.loadLibrary("webcamsetup");
            File dir = c.getFilesDir();
            for (String f : USB_MODE) copy(c, f, new File(dir, f));
            int rc = run(("sh /android" + dir.getPath() + "/usbmode.sh").getBytes("US-ASCII"));
            if (rc != 0) return "root command failed: " + rc;
            String menu = patchMenu(dir);
            String at = addresses("otg_core_notify")[0];
            // Root commands run one after the other: this one starts when usbmode.sh is through.
            if (at != null) run(("sh /android" + dir.getPath() + "/replug.sh " + at).getBytes("US-ASCII"));
            return menu + ", cable check " + (at == null ? "not possible" : "started");
        } catch (Throwable t) {
            return t.toString();
        }
    }

    /** Waits for the copy of Sony's menu file from usbmode.sh and makes the changes listed in menu.txt. */
    private static String patchMenu(File dir) throws Exception {
        File todo = new File("/usbmode/menu.todo");
        for (int i = 0; !todo.exists(); i++) {
            if (i == 60) return "no menu file";
            Thread.sleep(100);
        }
        String text = "no text file";
        try {
            text = rename(new File("/usbmode/text.uxc"), "Webcam");
        } catch (Exception e) {
            text = e.toString();
        }
        RandomAccessFile menu = new RandomAccessFile(todo, "rw");
        BufferedReader list = new BufferedReader(new FileReader(new File(dir, "menu.txt")));
        try {
            list.readLine();   // checksums, for usbmode.sh
            for (String s = list.readLine(); s != null; s = list.readLine()) change(menu, s.split(" "));
        } finally {
            list.close();
            menu.close();
        }
        return text + (todo.renameTo(new File("/usbmode/menu.so")) ? ", menu changed" : ", cannot rename the menu file");
    }

    /** One line of menu.txt: "position HEX", "position zero LENGTH" or "position copy FROM LENGTH" (within the file). */
    static void change(RandomAccessFile file, String[] f) throws java.io.IOException {
        byte[] b;
        if (f[1].equals("zero")) {
            b = new byte[Integer.parseInt(f[2])];
        } else if (f[1].equals("copy")) {
            b = new byte[Integer.parseInt(f[3])];
            file.seek(Integer.parseInt(f[2]));
            file.readFully(b);
        } else {
            b = new byte[f[1].length() / 2];
            for (int i = 0; i < b.length; i++) b[i] = (byte) Integer.parseInt(f[1].substring(2 * i, 2 * i + 2), 16);
        }
        file.seek(Integer.parseInt(f[0]));
        file.write(b);
    }

    /** Finds the text in the copy of Sony's text file, whatever the language, and leaves "position old new" for usbmode.sh. */
    private static String rename(File f, String name) throws Exception {
        byte[] b = new byte[(int) f.length()], to = name.getBytes("UTF-8");
        RandomAccessFile file = new RandomAccessFile(f, "r");
        try {
            file.readFully(b);
        } finally {
            file.close();
        }
        int at = findText(b, MENU_TEXT), n = 0;
        if (at < 0) return "text not found";
        while (b[at + n] != 0) n++;
        if (n < to.length) return "text too long";
        StringBuilder old = new StringBuilder(), now = new StringBuilder();
        for (int i = 0; i < n; i++) {
            old.append(String.format("%02x", b[at + i]));
            now.append(String.format("%02x", i < to.length ? to[i] : 0));
        }
        FileOutputStream out = new FileOutputStream(new File(f.getParentFile(), "text.new"));
        try {
            out.write((at + " " + old + " " + now + "\n").getBytes("US-ASCII"));
        } finally {
            out.close();
        }
        return "text at " + at;
    }

    /** A text is stored as its number, 0x1e00 and the letters. Returns where the letters start, -1 if not exactly one fits. */
    static int findText(byte[] b, int number) {
        int found = -1;
        for (int i = 0; i + 8 <= b.length; i += 4) {
            if ((b[i] & 255) != (number & 255) || (b[i + 1] & 255) != number >> 8 || b[i + 2] != 0 || b[i + 3] != 0x1e) continue;
            if (found >= 0) return -1;
            found = i + 4;
        }
        return found;
    }

    /** Way back for maintenance: stores Mass Storage as the USB setting. */
    static int massStorage() throws Exception {
        return run("bk.elf w 0107001f 02; bk.elf s".getBytes("US-ASCII"));
    }

    /** The frequency the camera was started with (its PAL or NTSC setting), noted by setup.sh. */
    static int hertz() {
        try {
            BufferedReader r = new BufferedReader(new FileReader("/webcam.hz"));
            try {
                return "60".equals(r.readLine()) ? 60 : 50;
            } finally {
                r.close();
            }
        } catch (java.io.IOException e) {
            return 50;
        }
    }

    /** Stores Sony's PAL (50) or NTSC (60) setting. The camera reads it when it starts. */
    static int store(int hertz) throws Exception {
        return run(("bk.elf w 010704fd 0" + (hertz == 60 ? 1 : 0) + "; bk.elf s").getBytes("US-ASCII"));
    }

    /** Presses and releases PLAY with Sony's own key test program. */
    static int play() throws Exception {
        String key = "/usr/bin/sndcmd.elf --sync 0x7a018c d:2 d:503 d:0 d:";
        return run((key + "1 d:0; sleep 0; " + key + "0 d:0").getBytes("US-ASCII"));
    }

    /** Looks up kernel functions. The same with grep on the camera's shell takes 8 seconds. */
    private static String[] addresses(String... names) throws Exception {
        String[] found = new String[names.length];
        byte[][] want = new byte[names.length][];
        for (int i = 0; i < names.length; i++) want[i] = (" t " + names[i]).getBytes("US-ASCII");
        FileInputStream in = new FileInputStream("/proc/kallsyms");
        try {
            byte[] b = new byte[65536], line = new byte[512];
            int len = 0;
            for (int n = in.read(b); n > 0; n = in.read(b)) {
                for (int i = 0; i < n; i++) {
                    byte c = b[i];
                    if (c != '\n') {
                        if (len < line.length) line[len++] = c;
                        continue;
                    }
                    for (int w = 0; w < want.length; w++) if (len == 8 + want[w].length && line[len - 1] == want[w][want[w].length - 1] && ends(line, want[w])) found[w] = new String(line, 0, 8, "US-ASCII");
                    len = 0;
                }
            }
        } finally {
            in.close();
        }
        return found;
    }

    private static boolean ends(byte[] line, byte[] w) {
        for (int i = 0; i < w.length; i++) if (line[8 + i] != w[i]) return false;
        return true;
    }

    private static void copy(Context c, String name, File to) throws Exception {
        InputStream in = c.getAssets().open(name);
        try {
            FileOutputStream out = new FileOutputStream(to);
            try {
                byte[] b = new byte[8192];
                for (int n = in.read(b); n > 0; n = in.read(b)) out.write(b, 0, n);
            } finally {
                out.close();
            }
        } finally {
            in.close();
        }
    }
}
