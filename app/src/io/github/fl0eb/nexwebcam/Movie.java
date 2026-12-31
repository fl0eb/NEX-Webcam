package io.github.fl0eb.nexwebcam;

/**
 * Switches the camera from the preview it gives to apps into its movie picture (1080p, 25 or 50 full
 * pictures per second, 30 with the 60 Hz setting), and back. This is the mode a recording uses, but no recorder is started and nothing is
 * written to the card. The messages are the ones Sony's own factory test program sends.
 * A camera restart undoes everything.
 */
final class Movie {
    /** Sony's camera control. */
    private static final int CONTROL = 0x30001;
    private static final int SCENE = 0x401D, FORMAT = 0x4000;
    private static final int PREVIEW = 0x3003, MOVIE_PREVIEW = 0x3000, MOVIE = 0x3001;
    /** Kind of movie: 0 = 1080 lines; then pictures: 0 = 50 per s, 1 = 50 half pictures, 2 = 25, 3 = 24 (60, 60, 30, 24 at 60 Hz). */
    private static final int LINES_1080 = 0, FULL_50 = 0, FULL_25 = 2;

    private Movie() {
    }

    /** Blocks for about a second. From the app's preview the camera only accepts the movie preview first. */
    static void on(boolean fast) throws Exception {
        send(5, SCENE, 0, 1);
        rate(fast);
    }

    /** While the movie picture is on: 25 (30) or 50 pictures per second. Blocks for about a second. */
    static void rate(boolean fast) throws Exception {
        mode(MOVIE_PREVIEW);
        Thread.sleep(700);
        send(5, FORMAT, LINES_1080, fast ? FULL_50 : FULL_25, 0);
        mode(MOVIE);
        Thread.sleep(300);
    }

    /** The way back is the same in reverse. Without it the camera does not start its own USB again. */
    static void off() throws Exception {
        mode(MOVIE_PREVIEW);
        Thread.sleep(700);
        send(5, SCENE, 0, 0);
        mode(PREVIEW);
        Thread.sleep(400);
    }

    private static void mode(int id) throws Exception {
        send(0, id, new int[12]);
    }

    /** Message: type, 0, id, 4 bytes for the answer, then the values, one byte each. */
    private static void send(int type, int id, int... values) throws Exception {
        byte[] m = new byte[8 + values.length];
        m[0] = (byte) type;
        m[2] = (byte) id;
        m[3] = (byte) (id >> 8);
        for (int i = 0; i < values.length; i++) m[8 + i] = (byte) values[i];
        int rc = Setup.send(CONTROL, m);
        if (rc != 0) throw new Exception("camera message " + Integer.toHexString(id) + ": " + rc);
    }
}
