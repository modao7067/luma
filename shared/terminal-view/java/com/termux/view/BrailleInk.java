package com.termux.view;

import android.graphics.Canvas;
import android.graphics.Paint;

final class BrailleInk {

    static final int DOTS_PER_CELL = 8;
    private static final int[] DOT_MASKS = {1, 8, 2, 16, 4, 32, 64, 128};

    private BrailleInk() {}

    static float radius(float cellWidth, float cellHeight) {
        return Math.max(0.8f, Math.min(cellWidth / 2f, cellHeight / 4f) * 0.46f);
    }

    static boolean hasColumn(int[] dotColors, int column) {
        return dotColors != null && column >= 0 && ((long) column + 1L) * DOTS_PER_CELL <= dotColors.length;
    }

    static boolean present(int[] dotColors, int column) {
        if (!hasColumn(dotColors, column)) return false;
        int base = column * DOTS_PER_CELL;
        for (int dot = base; dot < base + DOTS_PER_CELL; dot++) if (dotColors[dot] != 0) return true;
        return false;
    }

    static void draw(Canvas canvas, Paint paint, int codePoint, int[] dotColors, int column, boolean dim,
                        float left, float top, float cellWidth, float cellHeight) {
        if (!hasColumn(dotColors, column)) return;
        float radius = radius(cellWidth, cellHeight);
        paint.setStyle(Paint.Style.FILL);
        paint.setAntiAlias(true);
        int base = column * DOTS_PER_CELL;
        for (int dot = 0; dot < DOTS_PER_CELL; dot++) {
            if ((codePoint - 0x2800 & DOT_MASKS[dot]) == 0) continue;
            paint.setColor(color(dotColors[base + dot], dim));
            canvas.drawCircle(left + (dot % 2 + 0.5f) * cellWidth / 2f, top + (dot / 2 + 0.5f) * cellHeight / 4f, radius, paint);
        }
    }

    static int color(int color, boolean dim) {
        if (!dim) return color;
        return 0xff000000 | (color >> 16 & 0xff) * 2 / 3 << 16 | (color >> 8 & 0xff) * 2 / 3 << 8 | (color & 0xff) * 2 / 3;
    }
}
