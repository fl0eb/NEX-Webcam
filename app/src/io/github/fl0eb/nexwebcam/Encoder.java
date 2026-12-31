package io.github.fl0eb.nexwebcam;

/**
 * Runs the camera's own movie encoder without a recording: H.264, 1080 lines, 50 or 60 pictures per second. The
 * messages are the ones the camera sends itself when a recording starts, only the recorder and the card stay out of it.
 * The video lands in memory, where the USB driver picks it up (see h264.c). Only works while the movie picture with all
 * pictures is on (Movie.on(true)).
 */
final class Encoder {
    private static final int SENSOR = 0x50004, EFFECTS = 0x5a0048, ENCODER = 0x5700f9, SOUND = 0x58003f;
    /** Whom the camera believes to be talking to, and who gets the answers: its own movie control. */
    private static final int MOVIE = 0x550122;
    /** The parameters, prepared by the driver. */
    private static final int OPEN = 0x94a00000, START = 0x94a01000;
    private static final int COMMAND = 0x2012003, LINES_1080 = 1080 << 16 | 1920;

    private Encoder() {
    }

    /** Blocks for about a second. */
    static void start(UsbPort usb) throws Exception {
        usb.command("UVCp");
        // The way of the pictures: sensor, effects, encoder.
        send(SENSOR, 0x11000, 0x20028, 0, 2, 1, SENSOR, 0, 1, 2, EFFECTS);
        send(EFFECTS, 0x11000, 0x20028, 0, 2, 2, EFFECTS, 0, 1, 0, ENCODER);
        // Without sound it would never finish. The sound is thrown away.
        send(SOUND, 0x11000, 0x20028, 2, 2, 0, SOUND, 2, 1, 0, ENCODER);
        send(SOUND, 0x1022004, 0x1000c, 2);
        send(ENCODER, 0x1012003, 0x1000c, 2);
        send(ENCODER, 0x1022003, 0x1000c, 0);
        send(ENCODER, 0x1032003, 0x10010, LINES_1080, 0x10000);
        Thread.sleep(200);
        // The encoder waits for this clock although nobody wants the sound.
        send(SOUND, 0x1252004, 0x1000c, 1);
        send(ENCODER, COMMAND, 0x2c, 0x52, OPEN, 0x40, 2, 0x3020, 1, 1, 0x210, 0);
        Thread.sleep(500);
        usb.command("UVCr");
        send(ENCODER, COMMAND, 0x2c, 0x10052, START, 0x80, 2, 0x3020, 1, 0xa8, 0x210, 0);
    }

    /** Blocks for about two seconds. */
    static void stop(UsbPort usb) throws Exception {
        send(ENCODER, COMMAND, 0x2c, 0x30052, 0, 0, 2, 0x3020, 1, 0, 0x210, 0);
        // It finishes its group of pictures first, up to 0.7 s. Closed too early it would leave the JPEG chip slow.
        Thread.sleep(1200);
        send(ENCODER, COMMAND, 0x2c, 0x40000, 0, 0, 0, 0x20, 1, 0, 0x210, 0);
        Thread.sleep(400);
        usb.command("UVCs");
        send(SOUND, 0x1252004, 0x1000c, 0);
        send(SOUND, 0x1022004, 0x1000c, 0);
        send(SOUND, 0x21000, 0x20014, 2, 2, 0);
        send(SENSOR, 0x21000, 0x20014, 0, 2, 1);
        send(EFFECTS, 0x21000, 0x20014, 0, 1, 2);
        send(EFFECTS, 0x21000, 0x20014, 0, 2, 2);
        send(ENCODER, 0x21000, 0x20014, 0, 1, 0);
    }

    private static void send(int to, int... values) throws Exception {
        byte[] m = new byte[20 + 4 * values.length];
        put(m, 0, MOVIE);
        put(m, 1, 0xa0a0a0a0);
        put(m, 2, m.length << 16 | 1);
        put(m, 3, 0x14);
        put(m, 4, m.length);
        for (int i = 0; i < values.length; i++) put(m, 5 + i, values[i]);
        int rc = Setup.send(to, m);
        if (rc != 0) throw new Exception("encoder message " + Integer.toHexString(values[0]) + ": " + rc);
        Thread.sleep(50);
    }

    private static void put(byte[] m, int word, int value) {
        for (int i = 0; i < 4; i++) m[4 * word + i] = (byte) (value >> 8 * i);
    }
}
