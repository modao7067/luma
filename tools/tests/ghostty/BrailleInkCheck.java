package com.termux.view;

import android.graphics.ColorSpace;
import android.graphics.Paint;
import android.graphics.PorterDuff;
import android.graphics.RecordingCanvas;

import com.termux.terminal.TerminalBuffer;
import com.termux.terminal.TerminalRow;
import com.termux.terminal.TerminalSession;

import java.lang.reflect.Field;
import java.util.Arrays;
import java.util.Locale;
import java.util.Random;

final class BrailleInkCheck {

    private static final int COLS = 40;
    private static final int ROWS = 8;
    private static final int BACKGROUND = 0xff101418;
    private static final int[] DOT_MASKS = {1, 8, 2, 16, 4, 32, 64, 128};

    private BrailleInkCheck() {}

    static byte[] colors(int cols, int rows, long seed) {
        byte[] rgb = new byte[cols * rows * 24];
        Random random = new Random(seed);
        for (int i = 0; i < rgb.length; i++) rgb[i] = (byte) (24 + random.nextInt(232));
        return rgb;
    }

    static int color(byte[] rgb, int cols, int column, int row, int dot) {
        int at = ((row * 4 + dot / 2) * cols * 2 + column * 2 + dot % 2) * 3;
        return 0xff000000 | (rgb[at] & 0xff) << 16 | (rgb[at + 1] & 0xff) << 8 | rgb[at + 2] & 0xff;
    }

    static String ink(int cols, int rows, byte[] rgb, boolean compressed, int chunkBytes) {
        return RgbDotsCheck.encodeLumaPayload("p", 1, cols, rows, "2x4", rgb.length,
            compressed ? RgbDotsCheck.deflate(rgb) : rgb, compressed, chunkBytes, null);
    }

    static TerminalRow row(TerminalSession session, int row) {
        TerminalBuffer screen = session.getEmulator().getRenderFrame().screen;
        return screen.allocateFullLineIfNecessary(screen.externalToInternalRow(row));
    }

    static boolean painted(TerminalSession session, int row, int column, int width, byte[] rgb, int cols, int sourceRow) {
        TerminalRow line = row(session, row);
        int[] colors = line.getDotColors();
        if (colors == null) return false;
        for (int x = 0; x < width; x++) {
            int mask = line.mText[line.findStartOfColumn(column + x)] - 0x2800;
            for (int dot = 0; dot < 8; dot++) {
                int want = (mask & DOT_MASKS[dot]) == 0 ? 0 : color(rgb, cols, x, sourceRow, dot);
                if (colors[(column + x) * 8 + dot] != want) return false;
            }
        }
        return true;
    }

    static void run() throws Exception {
        verifyProtocol();
        verifyMovement();
        verifyText();
        verifyHistory();
        for (int textSize : new int[]{9, 14, 24, 31}) verifyDrawing(textSize);
        verifyStates();
        verifyUpdates();
        verifyEdgeBoundsAndColorSpace();
        benchmark();
    }

    private static TerminalSession session() {
        TerminalSession session = ViewViewportCheck.session(true);
        session.getEmulator().resize(COLS, ROWS, 12, 24);
        return session;
    }

    private static String rows(int count, int width) {
        StringBuilder text = new StringBuilder("\033[H\033[2J");
        for (int y = 0; y < count; y++) {
            text.append("\033[").append(y + 1).append(";1H");
            for (int x = 0; x < width; x++) text.append((char) (0x2801 + (y * width + x) % 255));
        }
        return text.append("\033[H").toString();
    }

    private static void verifyProtocol() {
        TerminalSession session = session();
        try {
            for (boolean compressed : new boolean[]{false, true}) {
                for (int chunk : new int[]{1 << 20, 999}) {
                    byte[] rgb = colors(COLS, ROWS, chunk + (compressed ? 1 : 0));
                    RgbDotsCheck.feed(session, rows(ROWS, COLS) + ink(COLS, ROWS, rgb, compressed, chunk));
                    boolean all = true;
                    for (int y = 0; y < ROWS; y++) all &= painted(session, y, 0, COLS, rgb, COLS, y);
                    RgbDotsCheck.check(all, "braille ink reaches every dot (zlib=" + compressed + " chunk=" + chunk + ")");
                }
            }
            RgbDotsCheck.check(session.getEmulator().getCursorRow() == 0 && session.getEmulator().getCursorCol() == 0,
                "braille ink leaves the cursor in place");

            byte[] wide = colors(COLS + 9, ROWS + 3, 5);
            RgbDotsCheck.feed(session, rows(ROWS, COLS) + "\033[3;4H" + ink(COLS + 9, ROWS + 3, wide, true, 1 << 20));
            boolean clipped = true;
            for (int y = 2; y < ROWS; y++) clipped &= painted(session, y, 3, COLS - 3, wide, COLS + 9, y - 2);
            RgbDotsCheck.check(clipped && row(session, 1).getDotColors() == null,
                "a block larger than the screen is clipped at its edges");

            RgbDotsCheck.feed(session, "\033[H\033[2JA\u28ff\u4e2d\u28ff \u28ffZ\r");
            byte[] mixed = colors(8, 1, 6);
            RgbDotsCheck.feed(session, ink(8, 1, mixed, false, 1 << 20));
            int[] found = row(session, 0).getDotColors();
            boolean onlyBraille = found != null;
            for (int x = 0; x < COLS && onlyBraille; x++) {
                boolean braille = x == 1 || x == 4 || x == 6;
                for (int dot = 0; dot < 8; dot++) {
                    onlyBraille &= found[x * 8 + dot] == (braille ? color(mixed, 8, x, 0, dot) : 0);
                }
            }
            RgbDotsCheck.check(onlyBraille, "ink only lands on braille cells");

            byte[] good = colors(COLS, 1, 7);
            RgbDotsCheck.feed(session, rows(1, COLS) + ink(COLS, 1, good, false, 1 << 20));
            byte[] other = colors(COLS, 1, 8);
            String valid = ink(COLS, 1, other, false, 1 << 20);
            for (String broken : new String[]{
                valid.replace("t=960", "t=961"), valid.replace("l=2x4", "l=1x2"), valid.replace("z=0", "z=1"),
                valid.replace("t=960", "t=960,C=1"), valid.replace("t=960", "t=960,e=1"), valid.replace("c=40", "c=0"),
                valid.replace("c=40", "c=41"), valid.replace(";", ";!"), valid.replace("n=0", "n=1"),
                ink(COLS, 1, other, false, 500).replace("n=1", "n=2")
            }) {
                RgbDotsCheck.feed(session, broken);
                RgbDotsCheck.check(painted(session, 0, 0, COLS, good, COLS, 0), "a malformed ink packet changes nothing");
            }
        } finally {
            session.disposeEmulator();
        }
    }

    private static void verifyMovement() {
        TerminalSession session = session();
        try {
            byte[] rgb = colors(COLS, 1, 21);
            RgbDotsCheck.feed(session, rows(1, COLS) + ink(COLS, 1, rgb, true, 1 << 20));
            for (int y = 1; y < 4; y++) RgbDotsCheck.feed(session, "\033[H\033[L");
            RgbDotsCheck.check(painted(session, 3, 0, COLS, rgb, COLS, 0), "ink moves with inserted lines");
            RgbDotsCheck.feed(session, "\033[H\033[2M");
            RgbDotsCheck.check(painted(session, 1, 0, COLS, rgb, COLS, 0), "ink moves with deleted lines");
            RgbDotsCheck.feed(session, "\033[2;1H\033[3@");
            RgbDotsCheck.check(painted(session, 1, 3, COLS - 3, rgb, COLS, 0), "ink moves with inserted characters");
            RgbDotsCheck.feed(session, "\033[2;10HX\033[2;20H\033[K");
            int[] colors = row(session, 1).getDotColors();
            boolean erased = true;
            for (int dot = 0; dot < 8; dot++) erased &= colors[9 * 8 + dot] == 0 && colors[25 * 8 + dot] == 0;
            erased &= BrailleInk.present(colors, 8) && BrailleInk.present(colors, 10) && BrailleInk.present(colors, 18);
            RgbDotsCheck.check(erased, "overwriting and erasing remove the ink of those cells only");
            RgbDotsCheck.feed(session, "\033[2;13H\u28ff");
            colors = row(session, 1).getDotColors();
            boolean plain = true;
            for (int dot = 0; dot < 8; dot++) plain &= colors[12 * 8 + dot] == 0;
            RgbDotsCheck.check(plain, "reprinting a braille character makes it plain again");
            RgbDotsCheck.feed(session, "\033[2J");
            RgbDotsCheck.check(row(session, 1).getDotColors() == null, "clearing the screen removes all ink");
        } finally {
            session.disposeEmulator();
        }
    }

    private static void verifyText() {
        TerminalSession session = session();
        try {
            RgbDotsCheck.feed(session, "\033[H\033[2Jab\u28ff\u2847\u28b8cd e\u0301\u4e2d\r");
            String plain = session.getEmulator().getSelectedText(0, 0, COLS - 1, 0);
            String view = session.getEmulator().getViewportText(0);
            RgbDotsCheck.feed(session, ink(12, 1, colors(12, 1, 31), true, 1 << 20));
            RgbDotsCheck.check(row(session, 0).getDotColors() != null, "mixed text row is inked");
            RgbDotsCheck.check(plain.startsWith("ab\u28ff\u2847\u28b8cd e\u0301\u4e2d")
                && plain.equals(session.getEmulator().getSelectedText(0, 0, COLS - 1, 0)), "copied text carries no ink data");
            RgbDotsCheck.check(view.equals(session.getEmulator().getViewportText(0)), "viewport text carries no ink data");
            TerminalRow line = row(session, 0);
            String drawn = new String(line.mText, 0, line.getSpaceUsed());
            RgbDotsCheck.check(drawn.startsWith("ab\u28ff\u2847\u28b8cd e\u0301\u4e2d"), "row text carries no ink data");
            RgbDotsCheck.feed(session, "\033[1;4H\u0301Q");
            RgbDotsCheck.check(new String(row(session, 0).mText).startsWith("ab\u28ff\u0301Q") && row(session, 0).getDotColors()[16] != 0,
                "a combining mark joins an inked cell without losing the ink");
        } finally {
            session.disposeEmulator();
        }
    }

    private static void verifyHistory() {
        TerminalSession session = session();
        try {
            byte[] rgb = colors(30, 1, 41);
            RgbDotsCheck.feed(session, "\033[H\033[2J" + "\u28ff".repeat(30) + "\r" + ink(30, 1, rgb, true, 1 << 20));
            RgbDotsCheck.feed(session, "\r\n".repeat(ROWS + 20));
            int history = session.getEmulator().getViewportHistoryRows();
            session.getEmulator().setViewportTopRow(-history);
            RgbDotsCheck.check(history > 0 && painted(session, 0, 0, 30, rgb, 30, 0), "ink survives in scrollback");
            session.getEmulator().resize(20, ROWS, 12, 24);
            session.getEmulator().setViewportTopRow(-session.getEmulator().getViewportHistoryRows());
            byte[] tail = new byte[10 * 24];
            for (int line = 0; line < 4; line++) System.arraycopy(rgb, line * 180 + 120, tail, line * 60, 60);
            RgbDotsCheck.check(painted(session, 0, 0, 20, rgb, 30, 0) && painted(session, 1, 0, 10, tail, 10, 0),
                "ink follows its characters when the window gets narrower");
            session.getEmulator().resize(COLS, ROWS, 12, 24);
            session.getEmulator().setViewportTopRow(-session.getEmulator().getViewportHistoryRows());
            RgbDotsCheck.check(painted(session, 0, 0, 30, rgb, 30, 0), "ink is intact after widening again");
            session.getEmulator().scrollViewportBottom();
            RgbDotsCheck.feed(session, "\033[?1049h" + rows(2, COLS) + ink(COLS, 2, colors(COLS, 2, 42), true, 1 << 20));
            RgbDotsCheck.check(row(session, 1).getDotColors() != null, "ink works on the alternate screen");
            RgbDotsCheck.feed(session, "\033[?1049l");
            session.getEmulator().setViewportTopRow(-session.getEmulator().getViewportHistoryRows());
            RgbDotsCheck.check(painted(session, 0, 0, 30, rgb, 30, 0), "the main screen keeps its ink");
        } finally {
            session.disposeEmulator();
        }
    }

    private static final class Fixture implements AutoCloseable {
        final TerminalSession session = ViewViewportCheck.session(true);
        final TerminalView view;
        final int width;
        final int height;
        final DotShaderCheck.Target target;

        Fixture(int textSize) throws Exception {
            TerminalRenderer metrics = new TerminalRenderer(textSize, BundledTerminalFonts.typeface());
            width = (int) Math.ceil(COLS * metrics.mFontWidth) + 1;
            height = metrics.mFontLineSpacingAndAscent + ROWS * metrics.mFontLineSpacing + 1;
            view = RgbDotsCheck.makeSizedView(session, textSize, width, height);
            target = new DotShaderCheck.Target(width, height, ColorSpace.Named.SRGB, false);
            feed("\033[?25l\033]11;rgb:10/14/18\033\\");
        }

        void feed(String text) {
            RgbDotsCheck.feed(session, text);
            view.onScreenUpdated();
        }

        TerminalRenderer renderer() {
            return new TerminalRenderer(view.mRenderer.mTextSize, view.mRenderer.mTypeface);
        }

        float[] gpu(TerminalRenderer renderer, int[] selection) {
            RecordingCanvas canvas = target.begin();
            canvas.drawColor(BACKGROUND);
            renderer.render(session.getEmulator().getRenderFrame(), canvas, 0,
                selection[0], selection[1], selection[2], selection[3]);
            return target.read();
        }

        float[] circles(byte[] rgb, int rows) {
            TerminalRenderer metrics = view.mRenderer;
            float stepX = metrics.mFontWidth / 2f;
            float stepY = metrics.mFontLineSpacing / 4f;
            Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
            RecordingCanvas canvas = target.begin();
            canvas.drawColor(BACKGROUND);
            for (int row = 0; row < rows; row++) {
                TerminalRow line = row(session, row);
                for (int col = 0; col < COLS; col++) {
                    int mask = line.mText[line.findStartOfColumn(col)] - 0x2800;
                    for (int dot = 0; dot < 8; dot++) {
                        if ((mask & DOT_MASKS[dot]) == 0) continue;
                        paint.setColor(color(rgb, COLS, col, row, dot));
                        canvas.drawCircle(col * metrics.mFontWidth + (dot % 2 + 0.5f) * stepX,
                            metrics.mFontLineSpacingAndAscent + row * metrics.mFontLineSpacing + (dot / 2 + 0.5f) * stepY,
                            Math.max(0.8f, Math.min(stepX, stepY) * 0.46f), paint);
                    }
                }
            }
            return target.read();
        }

        float[] exact(byte[] rgb, int rows) {
            TerminalRenderer metrics = view.mRenderer;
            float stepX = metrics.mFontWidth / 2f;
            float stepY = metrics.mFontLineSpacing / 4f;
            float radius = Math.max(0.8f, Math.min(stepX, stepY) * 0.46f);
            float[] pixels = new float[width * height * 4];
            for (int i = 0; i < pixels.length; i++) pixels[i] = i % 4 == 3 ? 255 : BACKGROUND >> 16 - i % 4 * 8 & 0xff;
            for (int i = 0; i < rows * COLS * 8; i++) {
                int row = i / 8 / COLS;
                int col = i / 8 % COLS;
                int dot = i % 8;
                TerminalRow line = row(session, row);
                if ((line.mText[line.findStartOfColumn(col)] - 0x2800 & DOT_MASKS[dot]) == 0) continue;
                float centerX = col * metrics.mFontWidth + (dot % 2 + 0.5f) * stepX;
                float centerY = metrics.mFontLineSpacingAndAscent + row * metrics.mFontLineSpacing + (dot / 2 + 0.5f) * stepY;
                for (int y = (int) (centerY - radius); y <= (int) (centerY + radius); y++) {
                    for (int x = (int) (centerX - radius); x <= (int) (centerX + radius); x++) {
                        float share = BrailleDotCheck.areaInside(x - centerX, y - centerY, radius);
                        for (int c = 0; c < 3; c++) {
                            pixels[(y * width + x) * 4 + c] += share
                                * ((color(rgb, COLS, col, row, dot) >> 16 - c * 8 & 0xff) - (BACKGROUND >> 16 - c * 8 & 0xff));
                        }
                    }
                }
            }
            return pixels;
        }

        int center(float[] pixels, int row, int column, int dot) {
            TerminalRenderer metrics = view.mRenderer;
            int x = (int) ((column + (dot % 2 + 0.5f) / 2f) * metrics.mFontWidth);
            int y = (int) (metrics.mFontLineSpacingAndAscent + (row + (dot / 2 + 0.5f) / 4f) * metrics.mFontLineSpacing);
            int p = (y * width + x) * 4;
            return 0xff000000 | Math.round(pixels[p]) << 16 | Math.round(pixels[p + 1]) << 8 | Math.round(pixels[p + 2]);
        }

        @Override
        public void close() {
            target.close();
            view.mRenderer.clearRowCache();
            session.disposeEmulator();
        }
    }

    private static final int[] NO_SELECTION = {-1, -1, -1, -1};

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

    private static boolean near(int a, int b, int slack) {
        for (int shift = 0; shift <= 16; shift += 8) if (Math.abs((a >> shift & 0xff) - (b >> shift & 0xff)) > slack) return false;
        return true;
    }

    private static void verifyDrawing(int textSize) throws Exception {
        try (Fixture fixture = new Fixture(textSize)) {
            byte[] rgb = colors(COLS, ROWS, textSize);
            fixture.feed(rows(ROWS, COLS) + ink(COLS, ROWS, rgb, true, 1 << 20));
            float[] drawn = fixture.gpu(fixture.renderer(), NO_SELECTION);
            float[] exact = fixture.exact(rgb, ROWS);
            float[] platform = fixture.circles(rgb, ROWS);
            RgbDotsCheck.check(worst(drawn, exact) <= worst(platform, exact) && mean(drawn, exact) <= mean(platform, exact) * 1.1f, String.format(Locale.ROOT,
                "inked braille draws one whole round dot per color @%dpx (worst=%.1f mean=%.3f platformWorst=%.1f platformMean=%.3f)",
                textSize, worst(drawn, exact), mean(drawn, exact), worst(platform, exact), mean(platform, exact)));
        }
    }

    private static void verifyStates() throws Exception {
        try (Fixture fixture = new Fixture(24)) {
            byte[] rgb = colors(COLS, 1, 71);
            int[][] places = {{0, COLS}, {2, BrailleDotLayer.MIN_CELLS_PER_ROW - 1}};
            String text = "\033[H\033[2J";
            for (int[] place : places) {
                text += "\033[" + (place[0] + 1) + ";1H" + "\u28ff".repeat(place[1]) + "\r" + ink(COLS, 1, rgb, true, 1 << 20);
            }
            fixture.feed(text);
            for (int[] place : places) {
                boolean plain = true;
                boolean selected = true;
                float[] pixels = fixture.gpu(fixture.renderer(), NO_SELECTION);
                float[] chosen = fixture.gpu(fixture.renderer(), new int[]{place[0], place[0], 0, COLS - 1});
                for (int column = 0; column < place[1]; column++) {
                    for (int dot = 0; dot < 8; dot++) {
                        int want = color(rgb, COLS, column, 0, dot);
                        plain &= near(fixture.center(pixels, place[0], column, dot), want, 2);
                        selected &= near(fixture.center(chosen, place[0], column, dot), want, 2);
                    }
                }
                RgbDotsCheck.check(plain && selected, "inked braille keeps its colors, selected or not (cells=" + place[1] + ")");
            }
            fixture.feed("\033[H\033[2J\033[2m" + "\u28ff".repeat(COLS) + "\r\033[0m" + ink(COLS, 1, rgb, true, 1 << 20));
            float[] pixels = fixture.gpu(fixture.renderer(), NO_SELECTION);
            boolean dimmed = true;
            for (int dot = 0; dot < 8; dot++) {
                int want = color(rgb, COLS, 5, 0, dot);
                dimmed &= near(fixture.center(pixels, 0, 5, dot),
                    (want >> 16 & 0xff) * 2 / 3 << 16 | (want >> 8 & 0xff) * 2 / 3 << 8 | (want & 0xff) * 2 / 3, 2);
            }
            RgbDotsCheck.check(dimmed, "faint text dims its ink");
            fixture.feed("\033[H\033[2J\033[8m" + "\u28ff".repeat(COLS) + "\r\033[0m" + ink(COLS, 1, rgb, true, 1 << 20));
            pixels = fixture.gpu(fixture.renderer(), NO_SELECTION);
            RgbDotsCheck.check(near(fixture.center(pixels, 0, 5, 3), BACKGROUND, 1), "invisible text hides its ink");
        }
    }

    private static void verifyUpdates() throws Exception {
        try (Fixture fixture = new Fixture(17)) {
            TerminalRenderer cached = fixture.renderer();
            String[] steps = {
                rows(ROWS, COLS),
                ink(COLS, ROWS, colors(COLS, ROWS, 81), true, 1 << 20),
                ink(COLS, ROWS, colors(COLS, ROWS, 82), true, 1 << 20),
                "\033[4;1H" + ink(COLS, 1, colors(COLS, 1, 83), true, 1 << 20),
                "\033[5;1H" + "\u28ff".repeat(COLS),
                "\033[6;1H\033[K", "\033[8;1H\r\n\r\n", "\033[2J", rows(ROWS, COLS)
            };
            for (int i = 0; i < steps.length; i++) {
                fixture.feed(steps[i]);
                RgbDotsCheck.check(worst(fixture.gpu(cached, NO_SELECTION), fixture.gpu(fixture.renderer(), NO_SELECTION)) == 0f,
                    "partial ink update " + i + " equals a full redraw");
            }
            byte[] rgb = colors(COLS, ROWS, 84);
            RgbDotsCheck.feed(fixture.session, "\033[H" + ink(COLS, ROWS, rgb, false, 1 << 20));
            long revision = row(fixture.session, 2).getRevision();
            RgbDotsCheck.feed(fixture.session, ink(COLS, ROWS, rgb, false, 1 << 20));
            RgbDotsCheck.check(row(fixture.session, 2).getRevision() == revision, "sending the same ink again redraws nothing");
        }
    }

    private static void verifyEdgeBoundsAndColorSpace() throws Exception {
        int cols = 4;
        int rows = 2;
        float cellW = 16f;
        int cellH = 32;
        int pad = 16;
        int width = (int) (cols * cellW) + pad * 2;
        int height = rows * cellH + pad * 2;
        BrailleDotLayer layer = new BrailleDotLayer();
        RgbDotsCheck.check(layer.resize(cols, rows), "braille layer resizes for edge test");
        int[] darkInk = new int[cols * BrailleInk.DOTS_PER_CELL];
        Arrays.fill(darkInk, 0xff04080c);
        for (int r = 0; r < rows; r++) {
            for (int c = 0; c < cols; c++) {
                RgbDotsCheck.check(layer.putInk(r, c, 0x28ff, darkInk, false), "putInk succeeds for edge cell");
            }
        }
        try (DotShaderCheck.Target target = new DotShaderCheck.Target(width, height, ColorSpace.Named.SRGB, false)) {
            RecordingCanvas warm = target.begin();
            warm.drawColor(0, PorterDuff.Mode.CLEAR);
            layer.draw(warm, cellW, cellH, pad);
            target.read();

            Field paintField = BrailleDotLayer.class.getDeclaredField("mPaint");
            paintField.setAccessible(true);
            Paint shaderPaint = (Paint) paintField.get(layer);

            RecordingCanvas canvas = target.begin();
            canvas.drawColor(0, PorterDuff.Mode.CLEAR);
            canvas.translate(pad, 0f);
            canvas.drawRect(-pad, 0f, cols * cellW + pad, height, shaderPaint);
            float[] pixels = target.read();

            float maxOutAlpha = 0f;
            float maxInChannel = 0f;
            for (int y = 0; y < height; y++) {
                for (int x = 0; x < width; x++) {
                    int p = (y * width + x) * 4;
                    boolean inside = x >= pad && x < pad + (int) (cols * cellW)
                        && y >= pad && y < pad + rows * cellH;
                    if (!inside) {
                        maxOutAlpha = Math.max(maxOutAlpha, pixels[p + 3]);
                    } else {
                        maxInChannel = Math.max(maxInChannel,
                            Math.max(pixels[p], Math.max(pixels[p + 1], pixels[p + 2])));
                    }
                }
            }
            RgbDotsCheck.check(maxOutAlpha == 0f && maxInChannel <= 16f,
                "braille shader edge pixels stay transparent and never leak bitmask plane colors (outA="
                    + maxOutAlpha + " inMax=" + maxInChannel + ")");

            for (int r = 0; r < rows; r++) layer.clearRow(r);
            RecordingCanvas cleared = target.begin();
            cleared.drawColor(0, PorterDuff.Mode.CLEAR);
            layer.draw(cleared, cellW, cellH, pad);
            target.read();
        }
        Field planesField = BrailleDotLayer.class.getDeclaredField("mPlanes");
        planesField.setAccessible(true);
        RgbDotsCheck.check(planesField.getInt(layer) == BrailleDotLayer.PLAIN_PLANES,
            "braille layer shrinks planes back to 2 when no rows remain inked");

        layer.put(0, 0, 0x28ff, 0xff00ff00);
        try (DotShaderCheck.Target adobe = new DotShaderCheck.Target(width, height, ColorSpace.Named.ADOBE_RGB, true)) {
            RecordingCanvas canvas = adobe.begin();
            canvas.drawColor(0xff000000);
            layer.draw(canvas, cellW, cellH, 0f);
            float[] pixels = adobe.read();
            int p = (4 * width + 4) * 4;
            float r = pixels[p] / 255f;
            float g = pixels[p + 1] / 255f;
            float b = pixels[p + 2] / 255f;
            RgbDotsCheck.check(r > 0.50f && r < 0.63f && g > 0.96f && b > 0.18f && b < 0.29f,
                "braille shader srgbProbe rejects ADOBE_RGB (R=" + r + " G=" + g + " B=" + b + ")");
        }

        RgbDotsCheck.check(!BrailleInk.present(darkInk, -1) && !BrailleInk.present(darkInk, cols),
            "BrailleInk guards negative and out-of-bounds columns");
    }

    private static void benchmark() {
        for (boolean reprint : new boolean[]{false, true}) benchmark(reprint);
    }

    private static void benchmark(boolean reprint) {
        for (int[] grid : new int[][]{{159, 40}, {318, 80}}) {
            TerminalSession session = ViewViewportCheck.session(true);
            try {
                int cols = grid[0];
                int rows = grid[1];
                session.getEmulator().resize(cols, rows, 4, 8);
                RgbDotsCheck.feed(session, rows(rows, cols));
                double[] feeds = new double[40];
                double[] captures = new double[40];
                double firstFeed = 0;
                for (int i = -20; i < feeds.length; i++) {
                    byte[] packet = ((reprint ? rows(rows, cols).replace("\033[2J", "") : "")
                        + ink(cols, rows, colors(cols, rows, i), true, 1 << 24)).getBytes(java.nio.charset.StandardCharsets.UTF_8);
                    long start = System.nanoTime();
                    session.getEmulator().append(packet, packet.length);
                    long fed = System.nanoTime();
                    session.getEmulator().getRenderFrame();
                    long captured = System.nanoTime();
                    if (i == -20) firstFeed = (fed - start) / 1e6;
                    if (i < 0) continue;
                    feeds[i] = (fed - start) / 1e6;
                    captures[i] = (captured - fed) / 1e6;
                }
                Arrays.sort(feeds);
                Arrays.sort(captures);
                System.out.printf(Locale.ROOT, "BENCH BRAILLE_%s_%dx%d firstFeedMs=%.3f feedMs=%.3f captureMs=%.3f | p95 feed=%.3f capture=%.3f%n",
                    reprint ? "REPRINT" : "INK", cols, rows, firstFeed, feeds[20], captures[20], feeds[38], captures[38]);
            } finally {
                session.disposeEmulator();
            }
        }
    }
}
