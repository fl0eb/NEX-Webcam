package io.github.fl0eb.nexwebcam;

import java.util.HashMap;
import java.util.Map;

/** Works out what to set on the camera for the exposure the computer asked for. No Android in here, so it can be tested. */
final class Exposure {
    /** Values of the standard webcam exposure mode. */
    static final int MANUAL = 1, AUTO = 2, SHUTTER = 4, APERTURE = 8;
    /** 1/50 s: steady 25 pictures per second and no flicker from lamps on 50 Hz mains. */
    static final double NORMAL = 1 / 50.0;

    private int mode = AUTO, iso, limit;
    private double shutter = NORMAL;
    private int iris = 560;
    /** ISO the automatic was held at because it wanted more, 0 while it is free. */
    private int held;
    private int widest = Integer.MAX_VALUE;
    /** Last ISO the automatic reported. It only reports changes, so a limit set later needs this. */
    private int last;
    /** ISO that would be right at f/1 and 1 s, measured while the camera picked everything itself. 0 = not known. */
    private double need;

    /** Reads "ev=0 con=3 iso=0 ..."; anything that is not name=number is skipped. */
    static Map<String, Integer> parse(String line) {
        Map<String, Integer> v = new HashMap<String, Integer>();
        for (String w : line.trim().split("\\s+")) {
            int e = w.indexOf('=');
            if (e < 1) continue;
            try {
                v.put(w.substring(0, e), Integer.valueOf(w.substring(e + 1)));
            } catch (NumberFormatException ignored) {
            }
        }
        return v;
    }

    /** The webcam dialog counts ISO in steps: 0 = automatic or no limit, 1 = 100, 2 = 200 ... 9 = 25600. */
    static int isoOf(int step) {
        return step <= 0 ? 0 : 100 << Math.min(step, 9) - 1;
    }

    /** Takes the wishes over. Returns true if anything here changed, so the camera is left alone otherwise. */
    boolean ask(Map<String, Integer> v) {
        String was = this.toString();
        mode = get(v, "ae", AUTO);
        iso = isoOf(get(v, "iso", 0));
        limit = isoOf(get(v, "lim", 0));
        shutter = get(v, "exp", 200) / 10000.0;
        iris = get(v, "iris", 560);
        held = iso == 0 && limit != 0 && last > limit ? limit : 0;
        return !was.equals(this.toString());
    }

    @Override
    public String toString() {
        return scene() + " " + shutter() + " " + aperture() + " ISO " + iso() + " limit " + limit;
    }

    private static int get(Map<String, Integer> v, String name, int other) {
        Integer i = v.get(name);
        return i == null ? other : i;
    }

    /**
     * The camera's own mode. Its aperture priority would pick slow shutter speeds and drop pictures, so an aperture
     * set by hand keeps 1/50 s and the ISO does the work.
     */
    String scene() {
        return mode == AUTO || mode == SHUTTER ? "shutter-speed" : "manual-exposure";
    }

    double shutter() {
        return mode == MANUAL || mode == SHUTTER ? shutter : NORMAL;
    }

    /** Aperture to set, f-number x100, or 0 when the camera picks it. */
    int aperture() {
        return mode == MANUAL || mode == APERTURE ? iris : 0;
    }

    /**
     * ISO to set, 0 = automatic. The camera has no automatic ISO once the aperture is set by hand (it falls back to
     * ISO 100), so then the last measurement of the automatic is used. It does not follow the light until the next change.
     */
    int iso() {
        if (iso != 0) return iso;
        if (aperture() == 0) return held;
        if (need == 0) return 0;
        double wish = need * (iris / 100.0) * (iris / 100.0) / shutter();
        int step = (int) Math.round(Math.log(wish / 100) / Math.log(2)) + 1;
        int value = isoOf(Math.max(1, Math.min(9, step)));
        return limit != 0 ? Math.min(value, limit) : value;
    }

    /** The camera's present aperture (f-number x100) and shutter time, to learn how bright it is. */
    void measured(int aperture, double time) {
        if (aperture() != 0 || iso() != 0 || last == 0 || aperture <= 0 || time <= 0) return;
        need = last * time / (aperture / 100.0 * (aperture / 100.0));
    }

    /** The automatic now uses this ISO. Returns true if iso() changed. */
    boolean autoIso(int now) {
        if (iso != 0 || held != 0 || now <= 0 || aperture() != 0) return false;
        last = now;
        if (limit == 0 || now <= limit) return false;
        held = limit;
        return true;
    }

    /**
     * The camera now uses this aperture (f-number x100). While the ISO is held in the dark the aperture is wide open;
     * once it closes by a stop there is light enough to let the automatic go again. Returns true if iso() changed.
     */
    boolean autoAperture(int now) {
        if (held == 0 || aperture() != 0 || now <= 0) return false;
        widest = Math.min(widest, now);
        if (now < widest * 1.4) return false;
        held = 0;
        last = 0;
        widest = Integer.MAX_VALUE;
        return true;
    }

    /** Third-stop clicks from one shutter speed (seconds) to another; positive is shorter. */
    static int shutterSteps(double from, double to) {
        return (int) Math.round(Math.log(from / to) / Math.log(2) * 3);
    }

    /** Third-stop clicks from one f-number to another; positive closes the aperture. */
    static int apertureSteps(int from, int to) {
        return (int) Math.round(Math.log((double) to / from) / Math.log(2) * 6);
    }
}
