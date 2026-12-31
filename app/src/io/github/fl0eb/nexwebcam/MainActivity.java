package io.github.fl0eb.nexwebcam;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;
import android.os.Handler;
import android.view.KeyEvent;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.widget.FrameLayout;

import com.sony.scalar.hardware.avio.DisplayManager;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;

/**
 * The screen of the webcam: a settings overview over the picture, the settings list and a troubleshooting page.
 * Opening the app is all it takes to start the webcam; see WebCamera for the camera itself.
 */
public class MainActivity extends Activity implements SurfaceHolder.Callback, WebCamera.Screen {
    private static final String HDMI = "DEVICE_ID_HDMI";
    private static final int SCAN_ENTER = 232, SCAN_MENU = 514, SCAN_UP = 103, SCAN_DOWN = 108, SCAN_LEFT = 105, SCAN_RIGHT = 106;
    private static final int SCAN_PLAY = 207, SCAN_FOCUS = 516;
    /** The two dials. */
    private static final int DIAL_1_RIGHT = 525, DIAL_1_LEFT = 526, DIAL_2_RIGHT = 528, DIAL_2_LEFT = 529;
    /** Seconds until HDMI shows the plain picture, and until a forgotten list closes. */
    private static final int PLAIN_AFTER = 8, LIST_CLOSES = 60;
    /** Survives switching off, unlike the app's own folder. */
    private static final File SAVED = new File("/data/local/tmp/webcam.settings");

    /** Keys Sony's own menu keeps for itself, so the camera does not leave the app when they are pressed. */
    private static final String[] KEEP = {
        "KEY_LANC", "KEY_EVF", "KEY_MENU", "KEY_AFMF", "KEY_FN", "KEY_SK1", "KEY_SK2",
        "KEY_S1_1", "KEY_S1_2", "KEY_S2", "KEY_MOVREC" };
    /** The same, plus plugging in USB. Sony's installer sends this while it must not be interrupted. */
    private static final String[] KEEP_USB = {
        "KEY_LANC", "KEY_EVF", "KEY_MENU", "KEY_AFMF", "KEY_FN", "KEY_SK1", "KEY_SK2",
        "KEY_S1_1", "KEY_S1_2", "KEY_S2", "KEY_MOVREC", "KEY_USB_CONNECT", "KEY_USB" };

    private static final int OVERVIEW = 0, LIST = 1, TROUBLE = 2;
    private static final int SIZE_ROW = Settings.ITEMS.length, HERTZ_ROW = SIZE_ROW + 1, RESET_ROW = SIZE_ROW + 2, TROUBLE_ROW = SIZE_ROW + 3, EXIT_ROW = SIZE_ROW + 4;
    private static final int RESTART_ROW = 0, SOURCE_ROW = 1, STORAGE_ROW = 2;

    private final Handler handler = new Handler();
    private final Settings settings = new Settings();
    private TestLog log;
    private WebCamera camera;
    private Overlay overlay;
    private SurfaceHolder holder;
    private boolean resumed, running;
    /** The picture buffer can only be enlarged while the camera is closed, so opening it waits for the setup. */
    private boolean ready;
    private String setup = "", saved = "", waiting = "", version = "?";
    private int page = OVERVIEW, selected, troubleSelected;
    /** Row whose second press is awaited. */
    private int sure = -1;
    private String note = "";
    /** 50 or 60 Hz: what the camera runs with, and what it will use from the next start. */
    private int hertz = 50, nextHertz = 50;

    private DisplayManager display;
    private Method graphics;
    private boolean hidden;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        log = new TestLog(new File(getFilesDir(), "log.txt"));
        try {
            version = getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
        } catch (Exception ignored) {
        }
        FrameLayout root = new FrameLayout(this);
        SurfaceView surface = new SurfaceView(this);
        surface.getHolder().setType(SurfaceHolder.SURFACE_TYPE_PUSH_BUFFERS);
        surface.getHolder().addCallback(this);
        root.addView(surface);
        overlay = new Overlay(this);
        root.addView(overlay);
        setContentView(root);

        // A crash while the graphics are off must not leave them off.
        final Thread.UncaughtExceptionHandler old = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler(new Thread.UncaughtExceptionHandler() {
            public void uncaughtException(Thread t, Throwable e) {
                log.line("CRASH " + t.getName() + " " + android.util.Log.getStackTraceString(e));
                graphicsOn();
                if (old != null) old.uncaughtException(t, e);
            }
        });
        log.line("--- app " + version + " started");
        load();
        camera = new WebCamera(settings, log, this);
        camera.commands = new File(getFilesDir(), "cmd");
        new Thread("setup") {
            public void run() {
                final String result = Setup.load(MainActivity.this);
                handler.post(new Runnable() {
                    public void run() {
                        ready = true;
                        setup = result;
                        hertz = nextHertz = Setup.hertz();
                        log.line("setup: " + result);
                        startCamera();
                        update.run();
                    }
                });
            }
        }.start();
    }

    @Override
    protected void onResume() {
        super.onResume();
        resumed = true;
        page = OVERVIEW;
        log.line("app in front");
        keepKeys(KEEP_USB);
        autoPowerOff(false);
        try {
            display = new DisplayManager();
            graphics = DisplayManager.class.getDeclaredMethod("nativeControlGraphicsOutput", String[].class, String[].class);
            graphics.setAccessible(true);
        } catch (Throwable t) {
            graphics = null;
            log.line("HDMI graphics control not available: " + t);
        }
        startCamera();
        update.run();
        touched();
    }

    @Override
    protected void onPause() {
        log.line("app pushed to the back");
        resumed = false;
        handler.removeCallbacks(quiet);
        handler.removeCallbacks(update);
        save.run();
        keepKeys(KEEP);
        autoPowerOff(true);
        graphicsOn();
        stopCamera();
        try {
            if (display != null) display.finish();
        } catch (Throwable ignored) {
        }
        display = null;
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        camera.quit();
        super.onDestroy();
    }

    private void startCamera() {
        if (running || !ready || holder == null || !resumed) return;
        running = true;
        camera.start(holder);
    }

    private void stopCamera() {
        if (!running) return;
        running = false;
        if (camera.stop(15)) return;
        // Never touch a camera that hangs from a second place. Ending the program frees it.
        log.line("camera does not answer, ending the app");
        android.os.Process.killProcess(android.os.Process.myPid());
    }

    public void surfaceCreated(SurfaceHolder h) {
        holder = h;
        startCamera();
    }

    public void surfaceChanged(SurfaceHolder h, int format, int width, int height) {
    }

    public void surfaceDestroyed(SurfaceHolder h) {
        stopCamera();
        holder = null;
    }

    /** Automatic power off would end the webcam. */
    private void autoPowerOff(boolean on) {
        try {
            sendBroadcast(new Intent("com.android.server.DAConnectionManagerService.apo")
                    .putExtra("apo_info", on ? "APO/NORMAL" : "APO/NO"));
        } catch (Throwable t) {
            log.line("power off setting: " + t);
        }
    }

    /** Tells the camera which keys this app keeps. PLAY and power are never kept, so there is a way out. */
    private void keepKeys(String[] keys) {
        try {
            sendBroadcast(new Intent("com.android.server.DAConnectionManagerService.AppInfoReceive")
                    .putExtra("large_category", "").putExtra("small_category", "")
                    .putExtra("package_name", getPackageName()).putExtra("class_name", getClass().getName())
                    .putExtra("pkey", keys));
        } catch (Throwable t) {
            log.line("could not keep keys: " + t);
        }
    }

    // ---- saved settings

    private void load() {
        try {
            BufferedReader r = new BufferedReader(new FileReader(SAVED));
            try {
                String s = r.readLine();
                if (s != null) settings.take(Exposure.parse(s));
            } finally {
                r.close();
            }
        } catch (java.io.IOException ignored) {
            // nothing saved yet
        }
        saved = settings.toString();
    }

    private final Runnable save = new Runnable() {
        public void run() {
            handler.removeCallbacks(this);
            String now = settings.toString();
            if (now.equals(saved)) return;
            try {
                File f = new File(SAVED.getPath() + ".new");
                TestLog.save(f, (now + "\n").getBytes("US-ASCII"));
                // After switching off, the file belongs to the system and no longer to this app.
                f.setReadable(true, false);
                f.setWritable(true, false);
                if (!f.renameTo(SAVED)) log.line("cannot save the settings");
            } catch (Throwable t) {
                log.line("cannot save the settings: " + t);
            }
            saved = now;
        }
    };

    // ---- HDMI: the plain picture unless somebody uses the keys

    private void touched() {
        handler.removeCallbacks(quiet);
        handler.postDelayed(quiet, (page == OVERVIEW ? PLAIN_AFTER : LIST_CLOSES) * 1000);
    }

    private final Runnable quiet = new Runnable() {
        public void run() {
            if (!resumed) return;
            if (page != OVERVIEW) {
                page = OVERVIEW;
                update.run();
                touched();
                return;
            }
            if (hidden || graphics == null || display == null) return;
            try {
                if (!HDMI.equals(display.getActiveDevice())) {
                    handler.postDelayed(this, 5000);
                    return;
                }
                hidden = true;
                graphics.invoke(display, new String[0], new String[] { HDMI });
            } catch (Throwable t) {
                log.line("HDMI: " + WebCamera.cause(t));
                graphicsOn();
            }
        }
    };

    private void graphicsOn() {
        if (!hidden) return;
        hidden = false;
        update.run();
        try {
            graphics.invoke(display, new String[] { HDMI }, new String[0]);
        } catch (Throwable t) {
            log.line("HDMI graphics: " + WebCamera.cause(t));
        }
        try {
            display.controlGraphicsOutputAll(true);
        } catch (Throwable t) {
            log.line("HDMI graphics: " + WebCamera.cause(t));
        }
    }

    // ---- what is shown

    /** The camera reports changes many times a second, the screen follows a few times. */
    public void changed() {
        if (pending) return;
        pending = true;
        handler.postDelayed(update, 250);
    }

    private volatile boolean pending;

    private final Runnable update = new Runnable() {
        public void run() {
            handler.removeCallbacks(this);
            pending = false;
            // Written once, a few seconds after the last change.
            String now = settings.toString();
            if (!now.equals(waiting)) {
                waiting = now;
                handler.removeCallbacks(save);
                handler.postDelayed(save, 4000);
            }
            // Nobody sees it on HDMI then.
            if (hidden) return;
            if (page == OVERVIEW) overview();
            else if (page == LIST) list();
            else trouble();
            overlay.refresh();
        }
    };

    private String[] cell(String label, String name) {
        return new String[] { label, settings.text(name), settings.get(name) == Settings.item(name).normal ? "" : "1" };
    }

    private boolean byHand(int mode) {
        int ae = settings.get("ae");
        return ae == Exposure.MANUAL || ae == mode;
    }

    private String shutter() {
        if (byHand(Exposure.SHUTTER)) return settings.text("exp");
        return camera.liveShutter.length() == 0 ? "1/50" : camera.liveShutter;
    }

    private String aperture() {
        int f = camera.liveAperture;
        return byHand(Exposure.APERTURE) && f <= 0 ? settings.text("iris") : f <= 0 ? "F--" : Settings.stop(f);
    }

    private String iso() {
        return settings.get("iso") != 0 ? settings.text("iso") : camera.liveIso > 0 ? "" + camera.liveIso : "Auto";
    }

    private void overview() {
        overlay.rows = null;
        String s = !ready ? "Starting" : camera.status.equals("Running") ? camera.usb.shortState() : camera.status;
        overlay.left = s;
        overlay.right = camera.lines + "p   " + camera.stats.recent() + " pictures/s" + (camera.h264 ? " H.264" : "");
        overlay.warning = setup.length() > 0 && !setup.equals("ok") ? "Setup: " + setup : camera.problem;
        boolean follow = settings.get("af") == 1;
        overlay.small = new String[][] {
            { "Focus", follow ? "AF-C" : "Hold", follow ? "" : "1" },
            cell("Area", "area"), cell("Face", "face"), cell("Zoom", "zoom"), cell("Style", "sty"), cell("Effect", "eff"),
            { "White bal.", settings.get("awb") == 1 ? "AWB" : settings.text("wb"), settings.get("awb") == 1 ? "" : "1" } };
        overlay.large = new String[][] {
            { "Shutter", shutter(), byHand(Exposure.SHUTTER) ? "1" : "" },
            { "Aperture", aperture(), byHand(Exposure.APERTURE) ? "1" : "" },
            cell("Exposure comp.", "ev"),
            { settings.get("iso") == 0 ? "ISO auto" : "ISO", iso(), settings.get("iso") == 0 ? "" : "1" } };
        overlay.hint = "CENTRE or MENU: settings     shutter button half: focus     orange: set by hand";
    }

    private void list() {
        List<Overlay.Row> r = new ArrayList<Overlay.Row>();
        for (Settings.Item i : Settings.ITEMS) {
            String v = i.text(settings.get(i.name));
            if (i.name.equals("exp") && !byHand(Exposure.SHUTTER)) v = "Auto (" + shutter() + ")";
            if (i.name.equals("iris") && !byHand(Exposure.APERTURE)) v = "Auto (" + aperture() + ")";
            if (i.name.equals("wb") && settings.get("awb") == 1) v = "Auto";
            r.add(new Overlay.Row(i.label, v, true));
        }
        r.add(new Overlay.Row("Picture size", camera.lines + "p, " + camera.rate + (camera.h264 ? " pictures/s, H.264" : " pictures/s") + " (chosen by the computer)", false));
        r.add(new Overlay.Row(sure == HERTZ_ROW ? "Press again for " + rates(110 - nextHertz) : "Offered to the computer",
                sure == HERTZ_ROW ? "" : hertz == nextHertz ? rates(hertz) : rates(nextHertz) + ": switch the camera off and on", false));
        r.add(new Overlay.Row(sure == RESET_ROW ? "Press again to reset all settings" : "Reset all settings", "", false));
        r.add(new Overlay.Row("Troubleshooting", "", false));
        r.add(new Overlay.Row("Leave the webcam (same as PLAY)", "", false));
        overlay.rows = r.toArray(new Overlay.Row[r.size()]);
        overlay.title = "Webcam settings";
        overlay.selected = selected;
        overlay.hint = "UP/DOWN: pick     LEFT/RIGHT: change     MENU: back";
    }

    private String rates(int hertz) {
        if (settings.get("vid") == 1) return hertz == 60 ? "60 pictures/s, MJPEG 30 (60 Hz)" : "50 pictures/s, MJPEG 25 and 50 (50 Hz)";
        return hertz == 60 ? "30 pictures/s (60 Hz)" : "25 and 50 pictures/s (50 Hz)";
    }

    private void trouble() {
        List<Overlay.Row> r = new ArrayList<Overlay.Row>();
        r.add(new Overlay.Row("Restart the webcam", "", false));
        r.add(new Overlay.Row("Picture source", camera.preview ? "Live view (test)" : "Movie", true));
        r.add(new Overlay.Row(sure == STORAGE_ROW ? "Press again: Mass Storage from the next start" : "USB setting back to Mass Storage", "", false));
        r.add(new Overlay.Row("App", version + (note.length() == 0 ? "" : ", " + note), false));
        r.add(new Overlay.Row("Setup", setup, false));
        r.add(new Overlay.Row("Camera", camera.status, false));
        r.add(new Overlay.Row("Pictures", camera.stats.summary(), false));
        String usb = camera.usb.state;
        int end = usb.indexOf('\n');
        r.add(new Overlay.Row("USB", end < 0 ? usb : usb.substring(0, end).replaceAll(" (reg|drop|queue|start|qrc|cstat|flush|halt|size|direct|early|lost|kb|bad)=[-0-9]+", ""), false));
        r.add(new Overlay.Row("Last problem", camera.problem.length() == 0 ? "none" : camera.problem, false));
        overlay.rows = r.toArray(new Overlay.Row[r.size()]);
        overlay.title = "Troubleshooting";
        overlay.selected = troubleSelected;
        overlay.hint = "UP/DOWN: pick     CENTRE: do it     MENU: back";
    }

    // ---- keys

    /** Back to the normal camera as if PLAY was pressed. In Sony's application list the camera would ignore the cable. */
    private void leave() {
        try {
            if (Setup.play() == 0) return;
        } catch (Throwable t) {
            log.line("leave: " + t);
        }
        finish();
        startActivity(new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME).setFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
    }

    private void pick(int by) {
        sure = -1;
        int n = overlay.rows == null ? 1 : overlay.rows.length;
        if (page == LIST) selected = (selected + by + n) % n;
        else troubleSelected = (troubleSelected + by + n) % n;
    }

    private void change(int by) {
        sure = -1;
        if (page == TROUBLE) {
            if (troubleSelected == SOURCE_ROW) {
                camera.preview = !camera.preview;
                camera.restart();
            }
            return;
        }
        if (selected >= SIZE_ROW) return;
        String name = Settings.ITEMS[selected].name;
        // Changing a value the camera picks by itself takes it into your hand, starting from the present one.
        int ae = settings.get("ae");
        if (name.equals("exp") && !byHand(Exposure.SHUTTER)) set("ae", ae == Exposure.APERTURE ? Exposure.MANUAL : Exposure.SHUTTER);
        else if (name.equals("iris") && !byHand(Exposure.APERTURE)) {
            if (camera.liveAperture > 0) set("iris", camera.liveAperture);
            set("ae", ae == Exposure.SHUTTER ? Exposure.MANUAL : Exposure.APERTURE);
        } else if (name.equals("wb") && settings.get("awb") == 1) set("awb", 0);
        settings.move(name, by);
        camera.changed();
    }

    private void set(String name, int value) {
        settings.take(java.util.Collections.singletonMap(name, value));
    }

    private void press() {
        if (page == OVERVIEW) {
            page = LIST;
        } else if (page == LIST) {
            if (selected < SIZE_ROW) change(1);
            else if (selected == RESET_ROW) {
                if (sure == RESET_ROW) {
                    settings.reset();
                    camera.changed();
                    sure = -1;
                } else sure = RESET_ROW;
            } else if (selected == HERTZ_ROW) {
                if (sure == HERTZ_ROW) {
                    try {
                        if (Setup.store(110 - nextHertz) == 0) nextHertz = 110 - nextHertz;
                        else camera.problem = "Could not store it";
                    } catch (Throwable t) {
                        camera.problem = "" + t;
                    }
                    sure = -1;
                } else sure = HERTZ_ROW;
            } else if (selected == TROUBLE_ROW) {
                page = TROUBLE;
                troubleSelected = 0;
            } else if (selected == EXIT_ROW) leave();
        } else if (troubleSelected == RESTART_ROW) {
            camera.restart();
            page = OVERVIEW;
        } else if (troubleSelected == SOURCE_ROW) change(1);
        else if (troubleSelected == STORAGE_ROW) {
            if (sure == STORAGE_ROW) {
                sure = -1;
                try {
                    note = Setup.massStorage() == 0 ? "Mass Storage stored" : "could not store it";
                } catch (Throwable t) {
                    note = "" + t;
                }
            } else sure = STORAGE_ROW;
        }
    }

    private boolean isExit(int code, int scan) {
        return scan == SCAN_PLAY || code == KeyEvent.KEYCODE_POWER || code == KeyEvent.KEYCODE_HOME;
    }

    @Override
    public boolean onKeyDown(int code, KeyEvent e) {
        int scan = e.getScanCode();
        boolean first = e.getRepeatCount() == 0;
        if (first) log.line("key " + code + " scan " + scan);
        if (isExit(code, scan)) return super.onKeyDown(code, e);
        if (scan == SCAN_FOCUS) {
            if (first) camera.focus(true);
            return true;
        }
        boolean up = scan == SCAN_UP || code == KeyEvent.KEYCODE_DPAD_UP, down = scan == SCAN_DOWN || code == KeyEvent.KEYCODE_DPAD_DOWN;
        boolean left = scan == SCAN_LEFT || code == KeyEvent.KEYCODE_DPAD_LEFT, right = scan == SCAN_RIGHT || code == KeyEvent.KEYCODE_DPAD_RIGHT;
        boolean enter = scan == SCAN_ENTER || code == KeyEvent.KEYCODE_DPAD_CENTER || code == KeyEvent.KEYCODE_ENTER;
        boolean menu = scan == SCAN_MENU || code == KeyEvent.KEYCODE_MENU;
        boolean dial = scan == DIAL_1_LEFT || scan == DIAL_1_RIGHT || scan == DIAL_2_LEFT || scan == DIAL_2_RIGHT;
        // Everything else (full shutter press, movie button, Fn) does nothing: a webcam takes no photos.
        if (!(up || down || left || right || enter || menu || dial)) return true;
        touched();
        boolean plain = hidden;
        graphicsOn();
        // On HDMI the first press only brings the text back.
        if (plain && page == OVERVIEW && !menu && !enter) {
            changed();
            return true;
        }
        if (menu) {
            if (first) page = page == TROUBLE ? LIST : page == LIST ? OVERVIEW : LIST;
            sure = -1;
        } else if (enter) {
            if (first) press();
        } else if (page == OVERVIEW) {
            page = LIST;
        } else {
            // Held down, a long list moves faster.
            int by = e.getRepeatCount() > 20 ? 5 : 1;
            if (up || scan == DIAL_2_LEFT) pick(-1);
            else if (down || scan == DIAL_2_RIGHT) pick(1);
            else change(right || scan == DIAL_1_RIGHT ? by : -by);
        }
        touched();
        update.run();
        return true;
    }

    @Override
    public boolean onKeyUp(int code, KeyEvent e) {
        if (isExit(code, e.getScanCode())) return super.onKeyUp(code, e);
        if (e.getScanCode() == SCAN_FOCUS) camera.focus(false);
        return true;
    }
}
