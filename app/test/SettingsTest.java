package io.github.fl0eb.nexwebcam;
public class SettingsTest {
    static void check(boolean b, String m) { if (!b) throw new AssertionError(m); }
    public static void main(String[] a) {
        for (Settings.Item i : Settings.ITEMS) {
            check(i.values.length == i.texts.length, i.name + " " + i.values.length + " " + i.texts.length);
            check(i.values[i.index(i.normal)] == i.normal || i.name.equals("wb"), i.name + " normal");
        }
        Settings s = new Settings();
        check(!s.take(Exposure.parse(s.toString())), "same");
        check(s.take(Exposure.parse("ev=3 junk=4 zoom=9999 ae=5")) && s.get("ev") == 3 && s.get("zoom") == 100 && s.get("ae") == 2, "take");
        check(s.text("ev").equals("+1.0"), s.text("ev"));
        check(s.move("exp", 1) && s.get("exp") == 167 && s.text("exp").equals("1/60"), "shutter");
        s.take(Exposure.parse("exp=190"));
        check(s.text("exp").equals("1/50"), "nearest");
        for (int i = 0; i < 50; i++) s.move("iris", 5);
        check(s.text("iris").equals("F22") && !s.move("iris", 1), "end of the list");
        check(s.move("ae", -1) && s.get("ae") == 1 && s.move("ae", 1) && s.get("ae") == 2, "goes round");
        check(s.move("zoom", 5) && s.text("zoom").equals("1.5x"), s.text("zoom"));
        check(Settings.stop(180).equals("F1.8") && Settings.stop(1100).equals("F11"), "stops");
        check(Settings.EFFECTS.length == Settings.item("eff").values.length && Settings.STYLES.length == Settings.item("sty").values.length, "camera names");
        System.out.println("settings tests passed");
    }
}
