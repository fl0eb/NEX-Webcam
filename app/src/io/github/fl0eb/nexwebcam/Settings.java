package io.github.fl0eb.nexwebcam;

import java.util.HashMap;
import java.util.Map;

/**
 * Everything that can be set, on the camera display or in the computer's webcam dialog. The names and numbers are the
 * ones of the USB driver, so both sides change the same thing. No Android in here, so it can be tested.
 */
final class Settings {
    static final class Item {
        final String name, label;
        final int[] values;
        final String[] texts;
        final int normal;

        Item(String name, String label, int normal, int[] values, String... texts) {
            this.name = name;
            this.label = label;
            this.normal = normal;
            this.values = values;
            this.texts = texts;
        }

        /** Place of the nearest value: the computer may choose something in between. */
        int index(int value) {
            int best = 0;
            for (int i = 1; i < values.length; i++) if (Math.abs(values[i] - value) < Math.abs(values[best] - value)) best = i;
            return best;
        }

        String text(int value) {
            return texts[index(value)];
        }
    }

    /** For setParameters, in the order of the values. */
    static final String[] STYLES = { "standard", "vivid", "portrait", "landscape", "sunset", "mono" };
    static final String[] EFFECTS = { "off", "toy-camera", "pop-color", "posterization", "retro-photo", "soft-high-key", "part-color", "rough-mono", "richtone-mono" };
    static final String[] METERS = { "multi", "center-weighted", "center-spot" };
    static final String[] AREAS = { "multi", "center" };
    static final String[] FACES = { "off", "auto" };

    private static final int[] TIMES = { 400, 333, 250, 200, 167, 125, 100, 80, 63, 50, 40, 31, 25, 20, 16, 13, 10, 8, 6, 5, 4, 3 };
    private static final String[] TIME_TEXTS = { "1/25", "1/30", "1/40", "1/50", "1/60", "1/80", "1/100", "1/125", "1/160", "1/200", "1/250",
        "1/320", "1/400", "1/500", "1/640", "1/800", "1/1000", "1/1250", "1/1600", "1/2000", "1/2500", "1/3200" };
    private static final int[] STOPS = { 100, 110, 120, 140, 160, 180, 200, 220, 250, 280, 320, 350, 400, 450, 500, 560, 630, 710, 800, 900, 1000, 1100, 1300, 1400, 1600, 1800, 2000, 2200 };

    static final Item[] ITEMS = {
        new Item("ae", "Exposure", 2, new int[] { 2, 4, 8, 1 }, "Auto", "Shutter by hand", "Aperture by hand", "Manual"),
        new Item("exp", "Shutter speed", 200, TIMES, TIME_TEXTS),
        new Item("iris", "Aperture", 560, STOPS, stops()),
        new Item("ev", "Exposure comp.", 0, range(-9, 9, 1), thirds()),
        new Item("iso", "ISO", 0, range(0, 9, 1), isos("Auto")),
        new Item("met", "Metering", 0, range(0, 2, 1), "Multi", "Centre-weighted", "Spot"),
        new Item("lim", "Highest auto ISO", 0, range(0, 9, 1), isos("No limit")),
        new Item("af", "Autofocus", 1, new int[] { 1, 0 }, "Continuous", "Hold (button focuses)"),
        new Item("area", "Focus area", 0, range(0, 1, 1), "Multi", "Centre"),
        new Item("face", "Face detection", 0, range(0, 1, 1), "Off", "On"),
        new Item("zoom", "Digital zoom", 100, range(100, 400, 10), numbers(100, 400, 10, 100, "x")),
        new Item("awb", "White balance", 1, new int[] { 1, 0 }, "Auto", "By hand"),
        new Item("wb", "Colour temperature", 5500, range(2500, 9900, 100), numbers(2500, 9900, 100, 1, " K")),
        new Item("sty", "Creative style", 0, range(0, 5, 1), "Standard", "Vivid", "Portrait", "Landscape", "Sunset", "B/W"),
        new Item("eff", "Picture effect", 0, range(0, 8, 1), "Off", "Toy camera", "Pop colour", "Posterization", "Retro", "Soft high-key", "Only red", "Strong B/W", "Rich-tone B/W"),
        new Item("con", "Contrast", 3, range(0, 6, 1), signs()),
        new Item("sat", "Saturation", 3, range(0, 6, 1), signs()),
        new Item("shp", "Sharpness", 3, range(0, 6, 1), signs()),
        new Item("vid", "Video format", 0, range(0, 1, 1), "MJPEG", "H.264, MJPEG if asked for"),
    };

    private final Map<String, Integer> now = new HashMap<String, Integer>();

    Settings() {
        reset();
    }

    static Item item(String name) {
        for (Item i : ITEMS) if (i.name.equals(name)) return i;
        throw new IllegalArgumentException(name);
    }

    synchronized void reset() {
        for (Item i : ITEMS) now.put(i.name, i.normal);
    }

    synchronized int get(String name) {
        return now.get(name);
    }

    String text(String name) {
        return item(name).text(get(name));
    }

    /** Takes over the known names from "ev=0 con=3 ...". Returns true if something changed. */
    synchronized boolean take(Map<String, Integer> v) {
        boolean changed = false;
        for (Item i : ITEMS) {
            Integer n = v.get(i.name);
            if (n == null || n.equals(now.get(i.name))) continue;
            // Out of range only if the saved file is damaged: exposure times and apertures in between are fine.
            int a = i.values[0], b = i.values[i.values.length - 1];
            if (!i.name.equals("ae") && (n < Math.min(a, b) || n > Math.max(a, b))) continue;
            if (i.name.equals("ae") && n != i.values[i.index(n)]) continue;
            now.put(i.name, n);
            changed = true;
        }
        return changed;
    }

    /** Moves a setting by some places. Returns false at the end of the list. */
    synchronized boolean move(String name, int by) {
        Item i = item(name);
        int at = i.index(now.get(name)), to = Math.max(0, Math.min(i.values.length - 1, at + by));
        // Short lists go round.
        if (i.values.length <= 9 && !name.equals("con") && !name.equals("sat") && !name.equals("shp")) to = ((at + by) % i.values.length + i.values.length) % i.values.length;
        if (i.values[to] == now.get(name)) return false;
        now.put(name, i.values[to]);
        return true;
    }

    /** "ev=0 con=3 ...": for the file and for Exposure. */
    @Override
    public synchronized String toString() {
        StringBuilder s = new StringBuilder();
        for (Item i : ITEMS) s.append(s.length() == 0 ? "" : " ").append(i.name).append('=').append(now.get(i.name));
        return s.toString();
    }

    synchronized Map<String, Integer> all() {
        return new HashMap<String, Integer>(now);
    }

    private static int[] range(int from, int to, int step) {
        int[] r = new int[(to - from) / step + 1];
        for (int i = 0; i < r.length; i++) r[i] = from + i * step;
        return r;
    }

    private static String[] numbers(int from, int to, int step, int by, String unit) {
        int[] v = range(from, to, step);
        String[] s = new String[v.length];
        for (int i = 0; i < s.length; i++) s[i] = (by == 1 ? "" + v[i] : v[i] / by + "." + v[i] % by * 10 / by) + unit;
        return s;
    }

    /** f-number x100, for example 180: "F1.8", 1100: "F11". */
    static String stop(int f) {
        return "F" + (f >= 1000 ? "" + (f + 50) / 100 : f / 100 + "." + f % 100 / 10);
    }

    private static String[] stops() {
        String[] s = new String[STOPS.length];
        for (int i = 0; i < s.length; i++) s[i] = stop(STOPS[i]);
        return s;
    }

    private static String[] thirds() {
        String[] s = new String[19];
        String[] part = { ".0", ".3", ".7" };
        for (int i = 0; i < s.length; i++) s[i] = (i < 9 ? "-" : i > 9 ? "+" : "\u00b1") + Math.abs(i - 9) / 3 + part[Math.abs(i - 9) % 3];
        return s;
    }

    private static String[] isos(String zero) {
        String[] s = new String[10];
        s[0] = zero;
        for (int i = 1; i < s.length; i++) s[i] = "" + Exposure.isoOf(i);
        return s;
    }

    private static String[] signs() {
        return new String[] { "-3", "-2", "-1", "0", "+1", "+2", "+3" };
    }
}
