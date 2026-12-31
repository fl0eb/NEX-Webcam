package io.github.fl0eb.nexwebcam;

import android.hardware.Camera;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;
import android.view.SurfaceHolder;

import com.sony.scalar.hardware.CameraEx;
import com.sony.scalar.hardware.CameraSequence;
import com.sony.scalar.hardware.DeviceBuffer;
import com.sony.scalar.hardware.DeviceMemory;

import java.io.File;
import java.nio.ByteBuffer;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * The camera, the picture stream and the USB side. Every call to the camera happens on one thread ("camera"), one after
 * the other. Only fetching pictures runs beside it, and is locked out while the picture part is opened or closed.
 */
final class WebCamera {
    interface Screen {
        /** Something to show has changed. Called on the camera or USB thread. */
        void changed();
    }

    private static final int BUFFER = 1024 * 1024;
    /** Rate x1000 and compression: about 180 KB for each picture. Larger ones take longer to pack, too long for 50 pictures per second. */
    private static final int RATE = 60000, RATIO = 20, RATIO_50 = 40;

    final Settings settings;
    private final TestLog log;
    private final Screen screen;
    private final Handler h;
    private final HandlerThread thread;

    /** Only used on the camera thread. */
    private CameraEx camera;
    private boolean movie;
    private Reader reader;
    private UsbThread usbThread;
    private int openTries, stepTries, zoomAt = 100;
    private boolean focusing;
    private final Exposure exposure = new Exposure();

    /** Guards the picture part while pictures are fetched. */
    private final Object pictures = new Object();
    private CameraSequence sequence;
    private boolean encoding;

    volatile boolean wanted;
    /** For comparisons: the app preview instead of the movie picture. */
    volatile boolean preview;
    /** H.264 from the movie encoder instead of single JPEG pictures. */
    volatile boolean h264;
    volatile int lines = 1080, rate = 25, liveIso, liveAperture;
    volatile String status = "Starting", problem = "", liveShutter = "";
    volatile FrameStats stats = new FrameStats();
    final UsbPort usb = new UsbPort();
    volatile boolean test;

    WebCamera(Settings settings, TestLog log, Screen screen) {
        this.settings = settings;
        this.log = log;
        this.screen = screen;
        thread = new HandlerThread("camera");
        thread.start();
        h = new Handler(thread.getLooper());
    }

    // ---- called by the screen

    void start(final SurfaceHolder holder) {
        wanted = true;
        openTries = 0;
        h.post(new Runnable() {
            public void run() {
                open(holder);
            }
        });
    }

    /** Waits until the camera is really closed. Returns false if it hangs. */
    boolean stop(int seconds) {
        wanted = false;
        final CountDownLatch done = new CountDownLatch(1);
        h.post(new Runnable() {
            public void run() {
                close();
                done.countDown();
            }
        });
        try {
            return done.await(seconds, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            return false;
        }
    }

    void quit() {
        thread.quit();
    }

    /** Settings were changed on the camera. */
    void changed() {
        h.removeCallbacks(apply);
        h.postDelayed(apply, 150);
    }

    void focus(final boolean pressed) {
        h.post(new Runnable() {
            public void run() {
                halfPress(pressed);
            }
        });
    }

    /**
     * Starts the picture part again. The camera itself stays open and USB stays connected: a camera that was closed a
     * moment ago cannot start its live view, and trying a few times locks up the whole camera until the power is cut.
     */
    void restart() {
        h.post(new Runnable() {
            public void run() {
                if (camera == null) return;
                log.line("restart, " + (preview ? "live view" : "movie"));
                problem = "";
                say("Restarting");
                synchronized (pictures) {
                    closePictures();
                    try {
                        if (movie) Movie.off();
                        movie = false;
                        startMovie();
                    } catch (Throwable t) {
                        problem = "" + cause(t);
                        log.line("restart: " + cause(t));
                    }
                }
                stats = new FrameStats();
                applyAll(true);
                say("Running");
            }
        });
    }

    // ---- open and close

    private void open(final SurfaceHolder holder) {
        if (camera != null || !wanted) return;
        problem = "";
        say("Starting");
        try {
            camera = CameraEx.open(0, null);
            Camera c = camera.getNormalCamera();
            c.setPreviewDisplay(holder);
            c.startPreview();
            Camera.Parameters p = c.getParameters();
            p.set("image-aspect", "16:9");
            // Sony switches picture effects and digital zoom off while RAW is chosen. No photo is ever taken here.
            p.set("storage-fmt", "jpeg");
            p.set("drive-mode", "single");
            c.setParameters(p);
            listen();
            boolean offer = settings.get("vid") == 1;
            usb.offer(offer);
            // What the driver starts with, so that nothing has to be changed once the computer is there.
            h264 = offer && !preview && usb.connect();
            lines = 1080;
            rate = Setup.hertz() / (h264 ? 1 : 2);
            synchronized (pictures) {
                startMovie();
            }
            exposure.ask(settings.all());
            applyAll(true);
            stats = new FrameStats();
            reader = new Reader();
            reader.start();
            usbThread = new UsbThread();
            usbThread.start();
            openTries = 0;
            say("Running");
        } catch (Throwable t) {
            log.line("open: " + cause(t));
            problem = "" + cause(t);
            close();
            // Only a few careful tries, see restart().
            if (++openTries < 3) {
                say("Camera is busy, trying again");
                h.postDelayed(new Runnable() {
                    public void run() {
                        open(holder);
                    }
                }, 3000);
            } else {
                say("Camera did not start: switch it off and on");
            }
        }
        screen.changed();
    }

    private void close() {
        h.removeCallbacks(apply);
        h.removeCallbacks(steps);
        h.removeCallbacks(unstick);
        h.removeCallbacks(release);
        Reader r = reader;
        reader = null;
        UsbThread u = usbThread;
        usbThread = null;
        if (r != null) r.running = false;
        if (u != null) u.running = false;
        // Both only wait for short things. Closing the camera under a running reader is what must never happen.
        if (r != null) join(r);
        if (u != null) join(u);
        synchronized (pictures) {
            if (encoding) closePictures();
        }
        usb.close();
        if (movie) {
            try {
                Movie.off();
                log.line("movie picture off");
            } catch (Throwable t) {
                log.line("movie picture off: " + cause(t));
            }
            movie = false;
        }
        synchronized (pictures) {
            closePictures();
        }
        if (camera != null) {
            try {
                camera.getNormalCamera().cancelAutoFocus();
            } catch (Throwable ignored) {
            }
            try {
                camera.getNormalCamera().stopPreview();
            } catch (Throwable ignored) {
            }
            try {
                camera.release();
            } catch (Throwable t) {
                log.line("release: " + cause(t));
            }
            camera = null;
            log.line("camera closed, " + stats.summary());
        }
        focusing = false;
        say("Stopped");
    }

    private void join(Thread t) {
        while (t.isAlive()) {
            try {
                t.join();
            } catch (InterruptedException ignored) {
            }
        }
    }

    /** The movie picture and the picture part. The sequence has to be there before the movie picture, the encoder needs it. */
    private void startMovie() throws Exception {
        if (preview || !h264) openSequence();
        if (preview) return;
        Movie.on(fast());
        movie = true;
        log.line("movie picture on");
        if (h264) openPictures();
    }

    private void openPictures() throws Exception {
        if (h264 && movie) {
            encoding = true;
            Encoder.start(usb);
            log.line("encoder on");
        } else {
            openSequence();
        }
    }

    private void closePictures() {
        if (encoding) try {
            encoding = false;
            Encoder.stop(usb);
            log.line("encoder off");
        } catch (Throwable t) {
            log.line("encoder off: " + cause(t));
        }
        closeSequence();
    }

    private void openSequence() {
        sequence = CameraSequence.open(camera);
        CameraSequence.Options o = new CameraSequence.Options();
        o.setOption("PREVIEW_FRAME_RATE", RATE);
        o.setOption("PREVIEW_FRAME_WIDTH", lines * 16 / 9);
        o.setOption("PREVIEW_FRAME_HEIGHT", lines);
        o.setOption("JPEG_COMPRESS_RATE_DENOM", fast() ? RATIO_50 : RATIO);
        sequence.startPreviewSequence(o);
    }

    private void closeSequence() {
        if (sequence == null) return;
        try {
            sequence.stopPreviewSequence();
        } catch (Throwable t) {
            log.line("stop: " + t);
        }
        try {
            sequence.release();
        } catch (Throwable t) {
            log.line("release: " + t);
        }
        sequence = null;
    }

    /** The camera only makes as many pictures as are sent. */
    private boolean fast() {
        return rate > 30;
    }

    /** Restarts only the picture part, USB stays connected. */
    private void reopenPictures(int height, int perSecond, boolean stream, String why) {
        if (camera == null) return;
        log.line("picture " + height + "p" + perSecond + (stream ? " H.264: " : ": ") + why);
        synchronized (pictures) {
            closePictures();
            h264 = stream;
            lines = height;
            boolean was = fast();
            rate = perSecond;
            if (movie && was != fast()) try {
                Movie.rate(fast());
            } catch (Throwable t) {
                problem = "" + cause(t);
                log.line("picture rate: " + cause(t));
            }
            try {
                openPictures();
            } catch (Throwable t) {
                problem = "" + cause(t);
                log.line("picture: " + cause(t));
            }
        }
    }

    private void say(String s) {
        status = s;
        screen.changed();
    }

    static Throwable cause(Throwable t) {
        return t.getCause() == null ? t : t.getCause();
    }

    // ---- settings

    private void listen() {
        camera.setAutoISOSensitivityListener(new CameraEx.AutoISOSensitivityListener() {
            public void onChanged(int iso, CameraEx c) {
                liveIso = iso;
                screen.changed();
                if (exposure.autoIso(iso)) setIso("held, the automatic wanted " + iso);
            }
        });
        camera.setApertureChangeListener(new CameraEx.ApertureChangeListener() {
            public void onApertureChange(CameraEx.ApertureInfo info, CameraEx c) {
                liveAperture = info.currentAperture;
                screen.changed();
                if (exposure.autoAperture(info.currentAperture)) setIso("free again");
                exposure.measured(info.currentAperture, exposure.shutter());
            }
        });
        camera.setShutterSpeedChangeListener(new CameraEx.ShutterSpeedChangeListener() {
            public void onShutterSpeedChange(CameraEx.ShutterSpeedInfo i, CameraEx c) {
                liveShutter = i.currentShutterSpeed_n + "/" + i.currentShutterSpeed_d;
                screen.changed();
            }
        });
    }

    private final Runnable apply = new Runnable() {
        public void run() {
            usb.tell(settings.toString());
            applyAll(false);
        }
    };

    /** Brings the camera to the present settings. */
    private void applyAll(boolean first) {
        if (camera == null) return;
        usb.offer(settings.get("vid") == 1);
        boolean exposureChanged = exposure.ask(settings.all()) || first;
        try {
            Camera c = camera.getNormalCamera();
            Camera.Parameters p = c.getParameters();
            p.set("exposure-compensation", settings.get("ev"));
            p.set("contrast", settings.get("con") - 3);
            p.set("saturation", settings.get("sat") - 3);
            p.set("sharpness", settings.get("shp") - 3);
            if (settings.get("awb") == 1) {
                p.set("whitebalance", "auto");
            } else {
                p.set("whitebalance", "color-temp");
                p.set("color-temperture-white-balance", settings.get("wb") / 100 * 100);
            }
            p.set("color-mode", Settings.STYLES[settings.get("sty")]);
            p.set("picture-effect", Settings.EFFECTS[settings.get("eff")]);
            p.set("metering-mode", Settings.METERS[settings.get("met")]);
            p.set("focus-area-type", Settings.AREAS[settings.get("area")]);
            p.set("face-detection-mode", Settings.FACES[settings.get("face")]);
            p.set("focus-mode", settings.get("af") == 1 ? "auto" : "manual");
            p.set("af-mode", "af-c");
            p.set("precision-zoom", "true");
            if (exposureChanged) {
                p.set("scene-mode", exposure.scene());
                p.set("iso-sensitivity", exposure.iso());
            }
            c.setParameters(p);
        } catch (Throwable t) {
            log.line("settings: " + cause(t));
            problem = "Settings: " + cause(t);
        }
        int zoom = settings.get("zoom");
        if (first) zoomAt = 100;
        if (zoom != zoomAt) try {
            camera.setDigitalZoom(zoom);
            zoomAt = zoom;
        } catch (Throwable t) {
            log.line("zoom: " + cause(t));
        }
        if (exposureChanged) {
            h.removeCallbacks(steps);
            stepTries = 0;
            h.postDelayed(steps, first ? 300 : 500);
        }
        log.line("settings " + settings);
        screen.changed();
    }

    private void setIso(String why) {
        if (camera == null) return;
        try {
            Camera c = camera.getNormalCamera();
            Camera.Parameters p = c.getParameters();
            p.set("iso-sensitivity", exposure.iso());
            c.setParameters(p);
            log.line("ISO " + exposure.iso() + ", " + why);
        } catch (Throwable t) {
            log.line("iso: " + cause(t));
        }
    }

    /** Shutter speed and aperture can only be moved in steps, so step towards the wish and look again. */
    private final Runnable steps = new Runnable() {
        public void run() {
            if (camera == null) return;
            try {
                Camera.Parameters p = camera.getNormalCamera().getParameters();
                double now = Double.parseDouble(p.get("shutter-speed-nume")) / Double.parseDouble(p.get("shutter-speed-deno"));
                int time = Exposure.shutterSteps(now, exposure.shutter()), hole = 0;
                String f = p.get("aperture");
                liveShutter = p.get("shutter-speed-nume") + "/" + p.get("shutter-speed-deno");
                if (f != null) liveAperture = Integer.parseInt(f);
                screen.changed();
                if (exposure.aperture() != 0 && liveAperture > 0) hole = Exposure.apertureSteps(liveAperture, exposure.aperture());
                log.line(exposure + ": shutter " + liveShutter + " " + time + " steps, aperture " + f + " " + hole + " steps");
                if (time == 0 && f != null) exposure.measured(liveAperture, now);
                // A lens cannot open wider than it is built, so stop after a few tries.
                if (time == 0 && hole == 0 || ++stepTries > 4) return;
                if (time != 0) camera.adjustShutterSpeed(time);
                if (hole != 0) camera.adjustAperture(hole);
                h.postDelayed(this, 500);
            } catch (Throwable t) {
                log.line("steps: " + cause(t));
            }
        }
    };

    // ---- shutter button, half pressed

    private final Runnable unstick = new Runnable() {
        public void run() {
            focusing = false;
        }
    };

    private void halfPress(boolean pressed) {
        if (camera == null) return;
        try {
            Camera c = camera.getNormalCamera();
            boolean hold = settings.get("af") == 0;
            if (!pressed) {
                h.removeCallbacks(unstick);
                focusing = false;
                c.cancelAutoFocus();
                if (hold) focusMode("manual", "af-c");
                return;
            }
            if (focusing) return;
            focusing = true;
            h.postDelayed(unstick, 4000);
            if (hold) focusMode("auto", "af-s");
            c.autoFocus(null);
        } catch (Throwable t) {
            log.line("focus: " + cause(t));
        }
    }

    /** As if the shutter button was half pressed for a moment. */
    private final Runnable focusOnce = new Runnable() {
        public void run() {
            halfPress(true);
            h.removeCallbacks(release);
            h.postDelayed(release, 2000);
        }
    };
    private final Runnable release = new Runnable() {
        public void run() {
            halfPress(false);
        }
    };

    private void focusMode(String mode, String kind) {
        Camera c = camera.getNormalCamera();
        Camera.Parameters p = c.getParameters();
        p.set("focus-mode", mode);
        p.set("af-mode", kind);
        c.setParameters(p);
    }

    // ---- pictures

    private final class Reader extends Thread {
        volatile boolean running = true;
        private static final int PIECE = 1024;
        /** Pieces of the picture, enough to tell it from the previous one without copying all of it. */
        private final byte[] sample = new byte[3 * PIECE];
        private int bad, errors;

        Reader() {
            super("pictures");
        }

        @Override
        public void run() {
            // Picking up a picture late means losing it.
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_DISPLAY);
            ByteBuffer direct = ByteBuffer.allocateDirect(BUFFER);
            long lastFresh = SystemClock.elapsedRealtime();
            while (running) {
                long now = SystemClock.elapsedRealtime();
                boolean fresh = false;
                // Usually the driver takes the pictures by itself. Then this only counts them.
                long[] counters = usb.direct();
                if (counters != null) fresh = stats.count(counters[0], counters[1], lines * 16 / 9, lines, now);
                else try {
                    synchronized (pictures) {
                        fresh = running && sequence != null && read(direct, now);
                    }
                } catch (Throwable t) {
                    if (errors++ < 5) log.line("picture: " + cause(t));
                    problem = "Picture: " + cause(t);
                }
                if (fresh) lastFresh = now;
                else if (now - lastFresh > 5000) {
                    lastFresh = now + 5000;
                    h.post(new Runnable() {
                        public void run() {
                            if (reader == Reader.this) reopenPictures(lines, rate, h264, "no new picture for 5 s");
                        }
                    });
                }
                // The next picture cannot be there sooner; asking for it costs a copy of the old one.
                SystemClock.sleep(counters != null ? 1000 : fresh ? Math.max(1, 30 - (SystemClock.elapsedRealtime() - now)) : 3);
            }
        }

        /** Returns true if a new picture arrived. */
        private boolean read(ByteBuffer direct, long now) {
            DeviceMemory[] list = sequence.getPreviewSequenceFrames(1);
            if (list == null) return false;
            boolean fresh = false;
            try {
                if (list.length > 0 && list[0] instanceof DeviceBuffer) {
                    DeviceBuffer b = (DeviceBuffer) list[0];
                    int size = b.getSize();
                    if (size <= 0 || size > BUFFER) {
                        // Seen once right after the switch to the movie picture: garbage instead of a size. Skip that picture.
                        if (bad++ < 5) log.line("picture of " + size + " bytes skipped");
                        return false;
                    }
                    direct.clear();
                    int got = b.read(direct);
                    if (got > 0 && got <= BUFFER) {
                        int n = Math.min(got, PIECE);
                        for (int i = 0; i < 3; i++) {
                            direct.position((got - n) / 2 * i);
                            direct.get(sample, i * n, n);
                        }
                        fresh = stats.add(sample, 3 * n, got, now);
                        direct.position(0);
                        direct.limit(got);
                        if (fresh) usb.send(direct);
                    }
                }
            } finally {
                for (DeviceMemory m : list) if (m != null) m.release();
            }
            return fresh;
        }
    }

    // ---- cable and settings from the computer

    private final class UsbThread extends Thread {
        volatile boolean running = true;
        private Integer focusSlider;

        UsbThread() {
            super("usb");
        }

        @Override
        public void run() {
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND);
            boolean told = false;
            String was = "";
            for (int i = 0; running; i++) {
                try {
                    if (i % 4 == 0) {
                        usb.everySecond();
                        String now = usb.shortState();
                        if (!now.equals(was) || i % 480 == 0) log.line(now + ", " + stats.summary() + "\n" + usb.state);
                        was = now;
                        screen.changed();
                    }
                    // The driver starts with its own values: give it ours before listening to it.
                    if (!told && usb.open()) {
                        usb.tell(settings.toString());
                        told = true;
                    }
                    String line = told ? usb.newSettings() : null;
                    if (line != null) fromComputer(Exposure.parse(line));
                    if (test) command();
                } catch (Throwable t) {
                    log.line("usb: " + t);
                }
                SystemClock.sleep(250);
            }
        }

        private void fromComputer(final Map<String, Integer> v) {
            Integer t = v.get("test");
            test = t != null && t == 1;
            final Integer size = v.get("size"), perSecond = v.get("rate"), stream = v.get("h264");
            if (size != null && perSecond != null && stream != null && (size != lines || perSecond != rate || h264 != (stream == 1))) h.post(new Runnable() {
                public void run() {
                    if (usbThread == UsbThread.this) reopenPictures(size, perSecond, stream == 1, "chosen by the computer");
                }
            });
            if (wayBack(v)) {
                try {
                    log.line("USB setting back to Mass Storage: " + Setup.massStorage());
                } catch (Throwable e) {
                    log.line("USB setting: " + e);
                }
                return;
            }
            // There is no way to move the lens to a place (Sony's function for it hangs), so touching the computer's
            // focus slider focuses once.
            Integer slider = v.get("foc");
            if (slider != null) {
                if (focusSlider != null && !slider.equals(focusSlider)) h.post(focusOnce);
                focusSlider = slider;
            }
            if (!settings.take(v)) return;
            h.post(new Runnable() {
                public void run() {
                    applyAll(false);
                }
            });
        }
    }

    /** Values nobody picks together by hand: the computer asks for Mass Storage as the USB setting. See README. */
    static boolean wayBack(Map<String, Integer> v) {
        return is(v, "awb", 0) && is(v, "wb", 9100) && is(v, "con", 0) && is(v, "sat", 6) && is(v, "shp", 0);
    }

    private static boolean is(Map<String, Integer> v, String name, int value) {
        Integer i = v.get(name);
        return i != null && i == value;
    }

    // ---- test builds only: commands from a file

    File commands;

    private void command() throws Exception {
        if (commands == null || !commands.exists()) return;
        java.io.BufferedReader r = new java.io.BufferedReader(new java.io.FileReader(commands));
        try {
            for (String l = r.readLine(); l != null; l = r.readLine()) {
                final String s = l.trim();
                if (s.length() > 0) h.post(new Runnable() {
                    public void run() {
                        command(s);
                    }
                });
            }
        } finally {
            r.close();
            commands.delete();
        }
    }

    private void command(String l) {
        log.line("> " + l);
        try {
            String[] w = l.split(" +");
            Camera c = camera.getNormalCamera();
            Camera.Parameters p = c.getParameters();
            if (w[0].equals("dump")) {
                log.line("PARAMS " + p.flatten());
            } else if (w[0].equals("get")) {
                log.line(w[1] + " = " + p.get(w[1]));
            } else if (w[0].equals("set")) {
                for (int i = 1; i < w.length; i++) {
                    int e = w[i].indexOf('=');
                    p.set(w[i].substring(0, e), w[i].substring(e + 1));
                }
                c.setParameters(p);
            } else if (w[0].equals("zoom")) {
                camera.setDigitalZoom(Integer.parseInt(w[1]));
            } else if (w[0].equals("focus")) {
                focusOnce.run();
            } else if (w[0].equals("face")) {
                if (w[1].equals("0")) camera.stopFaceDetection();
                else camera.startFaceDetection(Integer.parseInt(w[1]));
            } else {
                log.line("unknown command");
            }
        } catch (Throwable t) {
            log.line(l + " failed: " + cause(t));
        }
    }
}
