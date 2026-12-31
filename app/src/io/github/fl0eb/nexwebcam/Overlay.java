package io.github.fl0eb.nexwebcam;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.view.View;

/** Draws the settings overview, the settings list and the troubleshooting page over the picture. */
final class Overlay extends View {
    /** One line of a list: label left, value right. */
    static final class Row {
        final String label, value;
        final boolean change;

        Row(String label, String value, boolean change) {
            this.label = label;
            this.value = value;
            this.change = change;
        }
    }

    private static final int WHITE = 0xffffffff, GREY = 0xffb8b8b8, ORANGE = 0xffff9a1f, SHADE = 0x90000000, PANEL = 0xc0000000;
    private static final int VISIBLE = 9;

    private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);

    /** Overview: label, value, "1" if set by hand. */
    String[][] small = {}, large = {};
    String left = "", right = "", warning = "";
    /** The list, or null for the overview. */
    Row[] rows;
    String title = "", hint = "";
    int selected;
    private String drawnTop = "", drawnBottom = "", drawnList = "";

    Overlay(Context c) {
        super(c);
    }

    /** Draws again only what looks different: drawing takes time away from the pictures. */
    void refresh() {
        int w = getWidth(), h = getHeight();
        StringBuilder top = new StringBuilder(), bottom = new StringBuilder(), list = new StringBuilder();
        if (rows == null) {
            top.append(left).append('|').append(right).append('|').append(warning);
            for (String[][] cells : new String[][][] { small, large }) {
                for (String[] c : cells) for (String t : c) bottom.append(t).append('|');
            }
            bottom.append(hint);
        } else {
            list.append(title).append(selected).append(hint);
            for (Row r : rows) list.append('|').append(r.label).append('|').append(r.value);
        }
        String t = top.toString(), b = bottom.toString(), l = list.toString();
        if (!l.equals(drawnList)) invalidate();
        else {
            if (!t.equals(drawnTop)) invalidate(0, 0, w, h * 80 / 480);
            if (!b.equals(drawnBottom)) invalidate(0, h - h * 122 / 480 - 1, w, h);
        }
        drawnTop = t;
        drawnBottom = b;
        drawnList = l;
    }

    @Override
    protected void onDraw(Canvas c) {
        float w = getWidth(), h = getHeight(), u = h / 480f;
        // The camera shows 640x480 points on a 16:9 screen.
        p.setTextScaleX(w / h < 1.5f ? 0.8f : 1);
        if (rows == null) overview(c, w, h, u);
        else list(c, w, h, u);
    }

    private void text(Canvas c, String s, float x, float y, float size, int color, Paint.Align align, boolean bold) {
        p.setTextSize(size);
        p.setTextAlign(align);
        p.setTypeface(bold ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
        p.setColor(color);
        c.drawText(s, x, y, p);
    }

    /** Text that is made smaller until it fits. */
    private void fit(Canvas c, String s, float x, float y, float size, float room, int color, Paint.Align align, boolean bold) {
        p.setTypeface(bold ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
        p.setTextSize(size);
        float is = p.measureText(s);
        text(c, s, x, y, is > room ? size * room / is : size, color, align, bold);
    }

    private void overview(Canvas c, float w, float h, float u) {
        p.setColor(SHADE);
        c.drawRect(0, 0, w, 40 * u, p);
        text(c, left, 14 * u, 27 * u, 19 * u, WHITE, Paint.Align.LEFT, true);
        text(c, right, w - 14 * u, 27 * u, 19 * u, WHITE, Paint.Align.RIGHT, false);
        if (warning.length() > 0) fit(c, warning, w / 2, 66 * u, 17 * u, w - 28 * u, ORANGE, Paint.Align.CENTER, false);
        float top = h - 122 * u;
        p.setColor(SHADE);
        c.drawRect(0, top, w, h, p);
        cells(c, small, w, top + 18 * u, top + 41 * u, 12 * u, 18 * u, u);
        cells(c, large, w, top + 65 * u, top + 97 * u, 12 * u, 28 * u, u);
        text(c, hint, w / 2, h - 7 * u, 12 * u, GREY, Paint.Align.CENTER, false);
    }

    private void cells(Canvas c, String[][] list, float w, float label, float value, float small, float large, float u) {
        float room = w / Math.max(1, list.length);
        for (int i = 0; i < list.length; i++) {
            float x = room * (i + 0.5f);
            fit(c, list[i][0], x, label, small, room - 6 * u, GREY, Paint.Align.CENTER, false);
            fit(c, list[i][1], x, value, large, room - 8 * u, list[i][2].length() > 0 ? ORANGE : WHITE, Paint.Align.CENTER, true);
        }
    }

    private void list(Canvas c, float w, float h, float u) {
        float x = 40 * u, right = w - 40 * u, line = 40 * u, y = 56 * u;
        p.setColor(PANEL);
        c.drawRect(0, 0, w, h, p);
        text(c, title, x, 36 * u, 22 * u, WHITE, Paint.Align.LEFT, true);
        text(c, selected + 1 + "/" + rows.length, right, 36 * u, 16 * u, GREY, Paint.Align.RIGHT, false);
        int first = Math.max(0, Math.min(selected - VISIBLE / 2, rows.length - VISIBLE));
        for (int i = first; i < rows.length && i < first + VISIBLE; i++, y += line) {
            Row r = rows[i];
            boolean on = i == selected;
            if (on) {
                p.setColor(ORANGE);
                c.drawRect(x - 14 * u, y + 2 * u, right + 14 * u, y + line - 2 * u, p);
            }
            int color = on ? 0xff000000 : WHITE;
            fit(c, r.label, x, y + 27 * u, 20 * u, r.value.length() == 0 ? right - x : (right - x) * 0.5f, color, Paint.Align.LEFT, on);
            String v = on && r.change ? "\u25c4  " + r.value + "  \u25ba" : r.value;
            fit(c, v, right, y + 27 * u, 20 * u, (right - x) * (r.label.length() > 14 ? 0.55f : 0.72f), color, Paint.Align.RIGHT, on);
        }
        text(c, hint, w / 2, h - 12 * u, 14 * u, GREY, Paint.Align.CENTER, false);
    }
}
