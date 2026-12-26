package com.termux.view;

import android.graphics.Canvas;
import android.graphics.ColorSpace;
import android.graphics.Paint;
import android.graphics.RecordingCanvas;

import com.termux.terminal.TerminalSession;

import java.lang.reflect.Field;
import java.util.Locale;

final class BrailleDotCheck {

    private static final int COLS = 64;
    private static final int ROWS = 8;
    private static final int BACKGROUND = 0xff101418;
    private static final int[][] DOT_BITS = {{0, 3}, {1, 4}, {2, 5}, {6, 7}};
    private static final int[] NO_SELECTION = {-1, -1, -1, -1};

    private BrailleDotCheck() {}

    private static final class Fixture implements AutoCloseable {
        final TerminalSession session = ViewViewportCheck.session(true);
        final TerminalView view;
        final int width;
        final int height;
        final DotShaderCheck.Target target;

        Fixture(int textSize, ColorSpace.Named colorSpace, boolean deep) throws Exception {
            TerminalRenderer metrics = new TerminalRenderer(textSize, BundledTerminalFonts.typeface());
            width = (int) Math.ceil(COLS * metrics.mFontWidth) + 1;
            height = metrics.mFontLineSpacingAndAscent + ROWS * metrics.mFontLineSpacing + 1;
            view = RgbDotsCheck.makeSizedView(session, textSize, width, height);
            RgbDotsCheck.check(session.getEmulator().mColumns == COLS && session.getEmulator().mRows == ROWS,
                "braille fixture grid " + session.getEmulator().mColumns + "x" + session.getEmulator().mRows);
            target = new DotShaderCheck.Target(width, height, colorSpace, deep);
            feed("\033[?25l\033]11;rgb:10/14/18\033\\");
        }

        void feed(String text) {
            RgbDotsCheck.feed(session, text);
            view.onScreenUpdated();
        }

        float[] gpu(TerminalRenderer renderer, int[] selection) {
            RecordingCanvas canvas = target.begin();
            canvas.drawColor(BACKGROUND);
            renderer.render(session.getEmulator().getRenderFrame(), canvas, 0,
                selection[0], selection[1], selection[2], selection[3]);
            return target.read();
        }

        float[] soft(int[] selection) {
            android.graphics.Bitmap bitmap = android.graphics.Bitmap.createBitmap(width, height,
                android.graphics.Bitmap.Config.ARGB_8888);
            Canvas canvas = new Canvas(bitmap);
            canvas.drawColor(BACKGROUND);
            new TerminalRenderer(view.mRenderer.mTextSize, view.mRenderer.mTypeface).render(
                session.getEmulator().getRenderFrame(), canvas, 0,
                selection[0], selection[1], selection[2], selection[3]);
            int[] argb = new int[width * height];
            bitmap.getPixels(argb, 0, width, 0, 0, width, height);
            float[] pixels = new float[argb.length * 4];
            for (int i = 0; i < argb.length; i++) {
                pixels[i * 4] = argb[i] >> 16 & 0xff;
                pixels[i * 4 + 1] = argb[i] >> 8 & 0xff;
                pixels[i * 4 + 2] = argb[i] & 0xff;
                pixels[i * 4 + 3] = argb[i] >>> 24;
            }
            return pixels;
        }

        float[] circles() {
            TerminalRenderer metrics = view.mRenderer;
            float stepX = metrics.mFontWidth / 2f;
            float stepY = metrics.mFontLineSpacing / 4f;
            float radius = Math.max(0.8f, Math.min(stepX, stepY) * 0.27f);
            Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
            RecordingCanvas canvas = target.begin();
            canvas.drawColor(BACKGROUND);
            for (int row = 0; row < ROWS; row++) {
                for (int col = 0; col < COLS; col++) {
                    paint.setColor(cellColor(row, col));
                    for (int y = 0; y < 4; y++) {
                        for (int x = 0; x < 2; x++) {
                            if ((cellMask(row, col) & 1 << DOT_BITS[y][x]) == 0) continue;
                            canvas.drawCircle(col * metrics.mFontWidth + (x + 0.5f) * stepX,
                                metrics.mFontLineSpacingAndAscent + row * metrics.mFontLineSpacing + (y + 0.5f) * stepY,
                                radius, paint);
                        }
                    }
                }
            }
            return target.read();
        }

        float[] exactCircles() {
            TerminalRenderer metrics = view.mRenderer;
            float stepX = metrics.mFontWidth / 2f;
            float stepY = metrics.mFontLineSpacing / 4f;
            float radius = Math.max(0.8f, Math.min(stepX, stepY) * 0.27f);
            float[] pixels = new float[width * height * 4];
            for (int i = 0; i < pixels.length; i++) pixels[i] = channel(BACKGROUND, i % 4);
            for (int dot = 0; dot < ROWS * COLS * 8; dot++) {
                int row = dot / 8 / COLS;
                int col = dot / 8 % COLS;
                int x = dot % 2;
                int y = dot / 2 % 4;
                if ((cellMask(row, col) & 1 << DOT_BITS[y][x]) == 0) continue;
                float centerX = col * metrics.mFontWidth + (x + 0.5f) * stepX;
                float centerY = metrics.mFontLineSpacingAndAscent + row * metrics.mFontLineSpacing + (y + 0.5f) * stepY;
                for (int py = (int) (centerY - radius); py <= (int) (centerY + radius); py++) {
                    for (int px = (int) (centerX - radius); px <= (int) (centerX + radius); px++) {
                        float share = areaInside(px - centerX, py - centerY, radius);
                        for (int c = 0; c < 3; c++) {
                            int p = (py * width + px) * 4 + c;
                            pixels[p] += (channel(cellColor(row, col), c) - pixels[p]) * share;
                        }
                    }
                }
            }
            return pixels;
        }

        float centerDifference(float[] a, float[] b) {
            TerminalRenderer metrics = view.mRenderer;
            float worst = 0f;
            for (int row = 0; row < ROWS; row++) {
                for (int dot = 0; dot < COLS * 8; dot++) {
                    int col = dot / 8;
                    int px = (int) ((col + (dot % 2 + 0.5f) / 2f) * metrics.mFontWidth);
                    int py = (int) (metrics.mFontLineSpacingAndAscent
                        + (row + (dot / 2 % 4 + 0.5f) / 4f) * metrics.mFontLineSpacing);
                    for (int c = 0; c < 3; c++) {
                        int p = (py * width + px) * 4 + c;
                        worst = Math.max(worst, Math.abs(a[p] - b[p]));
                    }
                }
            }
            return worst;
        }

        @Override
        public void close() {
            target.close();
            view.mRenderer.clearRowCache();
            session.disposeEmulator();
        }
    }

    static float areaInside(float left, float top, float radius) {
        int inside = 0;
        for (int sample = 0; sample < 256; sample++) {
            float dx = left + (sample % 16 + 0.5f) / 16f;
            float dy = top + (sample / 16 + 0.5f) / 16f;
            if (dx * dx + dy * dy <= radius * radius) inside++;
        }
        return inside / 256f;
    }

    private static int channel(int argb, int index) {
        return argb >>> (index == 3 ? 24 : 16 - index * 8) & 0xff;
    }

    private static int cellMask(int row, int col) {
        return (row * COLS + col) & 0xff;
    }

    private static int cellColor(int row, int col) {
        return 0xff000000 | (40 + row * 23) << 16 | (30 + col * 3) << 8 | (255 - row * 11 - col * 2);
    }

    private static String color(int rgb) {
        return "\033[38;2;" + (rgb >> 16 & 0xff) + ";" + (rgb >> 8 & 0xff) + ";" + (rgb & 0xff) + "m";
    }

    private static String allPatterns() {
        StringBuilder text = new StringBuilder("\033[H");
        for (int row = 0; row < ROWS; row++) {
            text.append("\033[").append(row + 1).append(";1H");
            for (int col = 0; col < COLS; col++) {
                text.append(color(cellColor(row, col))).append((char) (0x2800 + cellMask(row, col)));
            }
        }
        return text.append("\033[0m").toString();
    }

    private static String line(int row, char glyph, int count) {
        return "\033[" + (row + 1) + ";1H" + String.valueOf(glyph).repeat(count);
    }

    private static TerminalRenderer renderer(Fixture fixture) {
        return new TerminalRenderer(fixture.view.mRenderer.mTextSize, fixture.view.mRenderer.mTypeface);
    }

    private static int batchedCells(TerminalRenderer renderer) throws Exception {
        Field layerField = TerminalRenderer.class.getDeclaredField("mBrailleLayer");
        layerField.setAccessible(true);
        Object layer = layerField.get(renderer);
        if (layer == null) return 0;
        Field rows = BrailleDotLayer.class.getDeclaredField("mRowCells");
        rows.setAccessible(true);
        int total = 0;
        for (int count : (int[]) rows.get(layer)) total += count;
        return total;
    }

    private static float worst(float[] a, float[] b) {
        float worst = 0f;
        for (int i = 0; i < a.length; i++) worst = Math.max(worst, Math.abs(a[i] - b[i]));
        return worst;
    }

    private static float mean(float[] a, float[] b) {
        double sum = 0;
        for (int i = 0; i < a.length; i++) sum += Math.abs(a[i] - b[i]);
        return (float) (sum / a.length);
    }

    static void run() throws Exception {
        for (int textSize : new int[]{9, 12, 17, 24, 31}) verifyGeometry(textSize);
        verifyWideColor(ColorSpace.Named.DISPLAY_P3);
        verifyWideColor(ColorSpace.Named.EXTENDED_SRGB);
        verifyWideColor(ColorSpace.Named.LINEAR_EXTENDED_SRGB);
        verifyTextAttributes();
        verifyUpdates();
    }

    private static void verifyGeometry(int textSize) throws Exception {
        try (Fixture fixture = new Fixture(textSize, ColorSpace.Named.SRGB, false)) {
            fixture.feed(allPatterns());
            TerminalRenderer renderer = renderer(fixture);
            float[] exact = fixture.exactCircles();
            float[] batched = fixture.gpu(renderer, NO_SELECTION);
            float[] platform = fixture.circles();
            RgbDotsCheck.check(batchedCells(renderer) == COLS * ROWS - 2,
                "every non-blank braille pattern is batched @" + textSize + "px");
            RgbDotsCheck.check(worst(batched, exact) <= 24f && mean(batched, exact) < mean(platform, exact),
                String.format(Locale.ROOT,
                    "all 256 patterns match exact circle area @%dpx (worst=%.1f mean=%.3f platformWorst=%.1f platformMean=%.3f)",
                    textSize, worst(batched, exact), mean(batched, exact), worst(platform, exact), mean(platform, exact)));
        }
    }

    private static void verifyWideColor(ColorSpace.Named space) throws Exception {
        try (Fixture fixture = new Fixture(24, space, true)) {
            fixture.feed(allPatterns());
            float difference = fixture.centerDifference(fixture.gpu(renderer(fixture), NO_SELECTION), fixture.circles());
            RgbDotsCheck.check(difference <= 1.5f, "batched braille colors match platform paint in " + space + " (worst=" + difference + ")");
        }
    }

    private static void verifyTextAttributes() throws Exception {
        String tint = color(0xe07030);
        String[][] cases = {
            {"dim", tint + "\033[2m"}, {"inverse", tint + "\033[7m"}, {"bold palette", "\033[1;31m"},
            {"background", tint + "\033[48;2;20;90;160m"}, {"underline", tint + "\033[4m"},
            {"invisible", tint + "\033[8m"}, {"italic", tint + "\033[3m"}
        };
        try (Fixture fixture = new Fixture(24, ColorSpace.Named.SRGB, false)) {
            for (String[] entry : cases) {
                fixture.feed("\033[0m\033[2J" + entry[1] + line(1, '\u28ff', 20) + line(3, '\u2895', 40)
                    + line(5, '\u280b', 3) + "\033[0m" + line(6, '\u28f0', 30));
                assertCenters(fixture, NO_SELECTION, entry[0]);
            }
            fixture.feed("\033[0m\033[2J" + tint + line(1, '\u28ff', 40) + "\033[2;10H\033[?25h\033[2 q");
            assertCenters(fixture, NO_SELECTION, "block cursor");
            fixture.feed("\033[?25l");
            assertCenters(fixture, new int[]{1, 1, 5, 25}, "selection");
            fixture.feed("\033[?5h");
            assertCenters(fixture, NO_SELECTION, "reverse screen");
            fixture.feed("\033[?5l\033[0m\033[2J" + line(2, '\u28ff', BrailleDotLayer.MIN_CELLS_PER_ROW - 1));
            TerminalRenderer sparse = renderer(fixture);
            fixture.gpu(sparse, NO_SELECTION);
            RgbDotsCheck.check(batchedCells(sparse) == 0, "a short braille run stays on the row display list");
            fixture.feed("\033[2J" + line(2, '\u28ff', BrailleDotLayer.MIN_CELLS_PER_ROW - 1) + "\u28ff");
            fixture.gpu(sparse, NO_SELECTION);
            RgbDotsCheck.check(batchedCells(sparse) == BrailleDotLayer.MIN_CELLS_PER_ROW, "a dense braille row is batched");
        }
    }

    private static void assertCenters(Fixture fixture, int[] selection, String label) throws Exception {
        TerminalRenderer renderer = renderer(fixture);
        float difference = fixture.centerDifference(fixture.gpu(renderer, selection), fixture.soft(selection));
        RgbDotsCheck.check(difference <= 1f, "batched braille keeps " + label + " colors (worst=" + difference + ")");
    }

    private static void verifyUpdates() throws Exception {
        try (Fixture fixture = new Fixture(17, ColorSpace.Named.SRGB, false)) {
            TerminalRenderer cached = renderer(fixture);
            String[] steps = {
                allPatterns(),
                "\033[3;1H" + color(0x33dd55) + "\u28ff".repeat(COLS),
                "\033[4;1H\033[2K",
                "\033[5;1Hplain text row" + "\033[K",
                "\033[6;1H\033[K" + color(0xffffff) + "\u2847\u28b8",
                "\033[8;1H\r\n" + color(0x5566ff) + "\u28db".repeat(COLS),
                "\033[2J",
                allPatterns()
            };
            for (int i = 0; i < steps.length; i++) {
                fixture.feed(steps[i] + "\033[0m");
                float[] reused = fixture.gpu(cached, NO_SELECTION);
                float[] fresh = fixture.gpu(renderer(fixture), NO_SELECTION);
                RgbDotsCheck.check(worst(reused, fresh) == 0f, "partial braille update " + i + " equals a full redraw");
            }
            fixture.gpu(cached, NO_SELECTION);
            cached.clearRowCache();
            RgbDotsCheck.check(batchedCells(cached) == 0, "clearing the row cache releases braille cells");
            RgbDotsCheck.check(worst(fixture.gpu(cached, NO_SELECTION), fixture.gpu(renderer(fixture), NO_SELECTION)) == 0f,
                "braille redraws after its cache is released");
        }
    }
}
