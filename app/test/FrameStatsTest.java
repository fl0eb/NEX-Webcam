package io.github.fl0eb.nexwebcam;
public class FrameStatsTest {
    static void check(boolean b, String m) { if (!b) throw new AssertionError(m); }
    public static void main(String[] a) throws Exception {
        java.awt.image.BufferedImage im = new java.awt.image.BufferedImage(1024, 576, 1);
        FrameStats s = new FrameStats();
        for (int i = 0; i < 31; i++) {
            im.setRGB(i * 9, 8, 0xffffff);
            java.io.ByteArrayOutputStream o = new java.io.ByteArrayOutputStream();
            javax.imageio.ImageIO.write(im, "jpg", o);
            byte[] d = o.toByteArray();
            check(s.add(d, d.length, i * 40), "new frame");
            check(!s.add(d, d.length, i * 40 + 5), "repeat not counted");
        }
        check(s.width == 1024 && s.height == 576, "size " + s.width + "x" + s.height);
        check(s.frames == 31 && s.reads == 62, "count");
        check(Math.abs(s.fps() - 25) < 0.01, "fps " + s.fps());
        FrameStats bad = new FrameStats();
        for (int n = 0; n < 40; n++) { byte[] j = new byte[n]; new java.util.Random(n).nextBytes(j); if (n > 1) { j[0] = -1; j[1] = (byte) 0xd8; } bad.add(j, n, n); }
        check(new FrameStats().summary().startsWith("no frames"), "empty");
        java.io.File dir = java.io.File.createTempFile("nexwebcam", ""); dir.delete(); dir.mkdirs();
        TestLog l = new TestLog(new java.io.File(dir, "in.txt"));
        l.line("one"); l.line("two");
        check(new String(java.nio.file.Files.readAllBytes(new java.io.File(dir, "in.txt").toPath())).equals("one\ntwo\n"), "log");
        check(dir.list().length == 1, "nothing but the log is written");
        System.out.println("tests passed: " + s.summary());
    }
}
