package io.github.fl0eb.nexwebcam;
public class ExposureTest {
    static void check(boolean b, String m) { if (!b) throw new AssertionError(m); }
    static Exposure of(String s) { Exposure e = new Exposure(); e.ask(Exposure.parse(s)); return e; }
    public static void main(String[] a) {
        Exposure e = of("ev=0 con=3 iso=0 sat=3 shp=3 wb=5500 awb=1 lim=0 ae=2 exp=200 iris=560 ctl=1");
        check(e.scene().equals("shutter-speed") && e.shutter() == 0.02 && e.aperture() == 0 && e.iso() == 0, "automatic");
        check(!e.autoIso(25600) && e.iso() == 0, "no limit");
        e = of("ae=4 exp=100 iris=560 iso=4");
        check(e.scene().equals("shutter-speed") && e.shutter() == 0.01 && e.aperture() == 0 && e.iso() == 800, "shutter");
        e = of("ae=8 exp=100 iris=400 iso=0");
        check(e.scene().equals("manual-exposure") && e.shutter() == 0.02 && e.aperture() == 400, "aperture");
        e = of("ae=1 exp=80 iris=800 iso=9");
        check(e.scene().equals("manual-exposure") && e.shutter() == 0.008 && e.aperture() == 800 && e.iso() == 25600, "manual");
        e = of("ae=2 iso=0 lim=5");
        check(!e.autoIso(1600) && e.iso() == 0, "at the limit");
        check(e.autoIso(3200) && e.iso() == 1600, "held at the limit");
        check(!e.autoIso(3200), "only once");
        check(!e.autoAperture(350) && !e.autoAperture(400) && e.iso() == 1600, "still dark");
        check(e.autoAperture(500) && e.iso() == 0, "light again");
        check(e.autoIso(6400) && e.iso() == 1600, "dark again");
        e = of("ae=2 iso=3 lim=2");
        check(!e.autoIso(6400) && e.iso() == 400, "a fixed ISO ignores the limit");
        e = of("ae=2 iso=0 lim=0");
        check(!e.ask(Exposure.parse("ae=2 iso=0 lim=0 con=5")), "nothing about exposure changed");
        check(!e.autoIso(12800), "no limit yet");
        check(e.ask(Exposure.parse("ae=2 iso=0 lim=5")) && e.iso() == 1600, "a limit set later works at once");
        check(!e.ask(Exposure.parse("ae=2 iso=0 lim=5 con=1")) && e.iso() == 1600, "and stays");
        check(e.ask(Exposure.parse("ae=2 iso=0 lim=0")) && e.iso() == 0, "no limit again");
        e = of("ae=2");
        e.autoIso(3200);
        e.measured(220, 0.02);
        e.ask(Exposure.parse("ae=8 iris=180"));
        check(e.iso() == 1600 || e.iso() == 3200, "wider aperture " + e.iso());
        e.autoIso(100);
        e.ask(Exposure.parse("ae=8 iris=440"));
        check(e.iso() == 12800, "two stops smaller " + e.iso());
        e.ask(Exposure.parse("ae=1 iris=220 exp=400"));
        check(e.iso() == 1600, "twice the time " + e.iso());
        e.ask(Exposure.parse("ae=1 iris=2200 exp=3"));
        check(e.iso() == 25600, "highest " + e.iso());
        e.ask(Exposure.parse("ae=8 iris=440 lim=4"));
        check(e.iso() == 800, "the limit counts here too " + e.iso());
        e.ask(Exposure.parse("ae=2 iris=440 lim=0"));
        check(e.iso() == 0, "back to automatic");
        check(Exposure.shutterSteps(1 / 60.0, 1 / 50.0) == -1 && Exposure.shutterSteps(1 / 50.0, 1 / 100.0) == 3, "shutter steps");
        check(Exposure.apertureSteps(400, 560) == 3 && Exposure.apertureSteps(560, 350) == -4, "aperture steps");
        check(Exposure.parse("x a=b =1 iso=2\n").size() == 1, "bad words are skipped");
        System.out.println("exposure tests passed");
    }
}
