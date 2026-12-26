package com.termux.view;

import android.content.res.AssetManager;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Typeface;
import android.os.Looper;
import android.view.MotionEvent;
import com.termux.terminal.TerminalSession;
import io.github.modao7067.luma.ghostty.GhosttyTerminalEmulator;
import java.io.FileOutputStream;
import java.util.Arrays;

public final class GridCheck {
    static void check(boolean ok, String label) {
        if (!ok) throw new AssertionError(label);
    }

    static void sample(int size, String out) throws Exception {
        TerminalSession session = ViewViewportCheck.session(true);
        TerminalView view = ViewViewportCheck.makeView(session);
        view.setTextSize(size);
        TerminalRenderer r = view.mRenderer;
        int height = Math.round(size * 1.25f);
        int cols = ViewViewportCheck.VW * 2 / height;
        check(r.mFontLineSpacing == height && r.mFontWidth * 2 == height, "square double cell");
        check(session.getEmulator().mColumns == cols && session.getPtyPixelWidth() == (cols * height + 1) / 2, "total width");
        check(session.getEmulator().getCellWidthPixels() == (height + 1) / 2, "engine cell width");
        TerminalSession warm = new TerminalSession(new ViewViewportCheck.Provider(), 1000,
            ViewViewportCheck.sessionClient(), GhosttyTerminalEmulator::new);
        view.warmSession(warm);
        check(warm.getPtyPixelWidth() == session.getPtyPixelWidth(), "warm session");
        warm.disposeEmulator();
        MotionEvent touch = MotionEvent.obtain(0, 0, MotionEvent.ACTION_DOWN, (cols - 0.5f) * r.mFontWidth,
            r.mFontLineSpacingAndAscent + height * 2, 0);
        check(Arrays.equals(view.getColumnAndRow(touch, true), new int[]{cols - 1, 2}), "last column hit testing");
        ViewViewportCheck.setShellPid(session);
        ViewViewportCheck.feed(session, "\033[?1000;1006;1016h");
        ViewViewportCheck.clickReplies(session);
        view.sendMouseEventCode(touch, com.termux.terminal.TerminalEmulator.MOUSE_LEFT_BUTTON, true);
        String report = ViewViewportCheck.clickReplies(session);
        check(report.equals("\033[<0;" + ((int) touch.getX() + 1) + ";" + (2 * height + 1) + "M"), "physical pixels: " + report);
        ViewViewportCheck.feed(session, "\033[?1000;1006;1016l");
        touch.recycle();
        String text = "\033[?25l\033[2J\033[H"
            + "0123456789012345678901234567890123456789\r\n"
            + "Aa ág ÅÁÉ Ångström A\u0301 gypq {}[]|_\r\n"
            + "终端网格 字形对齐 中文 ASCII 🌻 🚀\r\n"
            + "\033[4m链接下划线 gypq\033[0m  😀  ♥︎  ♠︎  ◆  ✦\r\n"
            + "\033[38;2;14;35;55;48;2;115;222;200m  main  \033[0;38;2;115;222;200;48;2;47;66;95m\033[37m  branch  \033[0;38;2;47;66;95m\033[0m\r\n"
            + "┌────┬────┐   ⣿⣿⣿⣿⣿⣿   ░▒▓█▀▄▌▐\r\n"
            + "│中文│ABCD│   ⣿⣿⣿⣿⣿⣿   ▓▒░███\r\n"
            + "└────┴────┘   ⣿⣿⣿⣿⣿⣿   ▄▀▄▀▄▀\r\n"
            + "\033[48;2;52;62;77m\033[2K\033[1m国鬱中 e\u0301g \033[3mitalic\033[0m\r\n"
            + "\033[?2027h👩‍💻  🇨🇳  ☀️  e\u0301\033[?2027l\r\n";
        ViewViewportCheck.feed(session, text);
        view.onScreenUpdated();
        int w = ViewViewportCheck.VW, h = ViewViewportCheck.VH;
        Bitmap b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(b);
        canvas.drawColor(Color.BLACK);
        view.draw(canvas);
        try (FileOutputStream file = new FileOutputStream(out + "/grid-" + size + ".png")) {
            b.compress(Bitmap.CompressFormat.PNG, 100, file);
        }
        byte[] gpu = ViewViewportCheck.hardware(view);
        check(ViewViewportCheck.nonBlack(gpu) > 100, "GPU content");
        check(Arrays.equals(gpu, ViewViewportCheck.hardware(view)), "stable hardware row cache");
        java.lang.reflect.Field runs = TerminalRenderer.class.getDeclaredField("mShapedRuns");
        runs.setAccessible(true);
        android.util.LruCache<?, ?> cache = (android.util.LruCache<?, ?>) runs.get(r);
        int digitCount = Math.min(cols, 40);
        String prefix = "0" + "0123456789".repeat(4).substring(0, digitCount);
        BundledTerminalFonts.PreparedGlyphs digits = null;
        for (java.util.Map.Entry<?, ?> entry : cache.snapshot().entrySet()) {
            if (entry.getKey().toString().startsWith(prefix))
                digits = (BundledTerminalFonts.PreparedGlyphs) entry.getValue();
        }
        check(digits != null && digits.ids.length >= digitCount && digits.positions[2 * (digitCount - 1)] == (digitCount - 1) * r.mFontWidth, "batched ASCII advance");
        System.out.println(size+"px "+r.mFontWidth+" x "+r.mFontLineSpacing+" cols="+session.getEmulator().mColumns);
        if (size == 16) {
            StringBuilder lines = new StringBuilder();
            for (int i = 0; i < 500; i++) lines.append(i).append(" : alpha beta 0123456789 中文  abcdefghijklmnopqrstuvwxyz\r\n");
            ViewViewportCheck.feed(session, lines.toString());
            view.onScreenUpdated();
            long[] timings = new long[150];
            for (int i = -50; i < timings.length; i++) {
                long start = System.nanoTime();
                view.setTopRow(-200-i);
                view.draw(canvas);
                if (i >= 0) timings[i] = System.nanoTime() - start;
            }
            check(session.getEmulator().getViewportTopRow() == -349, "viewport scrolled");
            byte[] scrolled = ViewViewportCheck.hardware(view);
            view.setTopRow(-350);
            check(!Arrays.equals(scrolled, ViewViewportCheck.hardware(view)), "GPU updates after scroll");
            view.setTopRow(-349);
            check(Arrays.equals(scrolled, ViewViewportCheck.hardware(view)), "GPU scroll restores identical content");
            Arrays.sort(timings);
            System.out.println("scroll software us median=" + timings[75]/1000 + " p95=" + timings[142]/1000);
        }
        ViewViewportCheck.feed(session, "\033[2J\033[H\033[48;2;52;62;77m \033[1m  \033[22m   \033[0m");
        view.setTopRow(0);
        view.onScreenUpdated();
        canvas.drawColor(Color.BLACK);
        view.draw(canvas);
        int band = r.mFontLineSpacingAndAscent + height / 2;
        for (int x = 0; x < Math.round(6 * r.mFontWidth); x++)
            check(b.getPixel(x, band) == 0xff343e4d, "background seam at " + x + ", " + band);
        check(b.getPixel(Math.round(6 * r.mFontWidth), band) == Color.BLACK, "background right edge");
        ViewViewportCheck.feed(session, "\033[2J\033[1;4H\033[?25h\033[2 q");
        view.onScreenUpdated();
        canvas.drawColor(Color.BLACK);
        r.render(session.getEmulator(), canvas, 0, 1, 1, 3, 3);
        int left = Math.round(3 * r.mFontWidth), right = Math.round(4 * r.mFontWidth);
        for (int y : new int[]{band, band + height}) {
            for (int x = left - 1; x <= right; x++) {
                boolean ink = b.getPixel(x, y) != Color.BLACK;
                check(ink == (x >= left && x < right), "cursor and selection geometry at " + x + ", " + y);
            }
        }
        b.recycle();
        session.disposeEmulator();
    }

    public static void main(String[] args) {
        try {
            Looper.prepareMainLooper();
            Typeface.class.getDeclaredMethod("loadPreinstalledSystemFontMap").invoke(null);
            AssetManager assets = AssetManager.class.getDeclaredConstructor().newInstance();
            AssetManager.class.getMethod("addAssetPath",String.class).invoke(assets,args[1]);
            BundledTerminalFonts.initialize(assets);
            GhosttyTerminalEmulator.loadLibrary(args[0]);
            ViewViewportCheck.context = ViewViewportCheck.headlessContext(args[3]);
            TerminalSession phone = ViewViewportCheck.session(true);
            TerminalView terminal = ViewViewportCheck.makeView(phone);
            terminal.setTextSize(20);
            io.github.modao7067.luma.root.PhoneChromeCheck.run(terminal, phone);
            phone.disposeEmulator();
            for (int size : new int[]{12, 16, 20, 22, 28, 32, 36}) sample(size, args[2]);
            System.exit(0);
        } catch (Throwable failure) {
            failure.printStackTrace();
            System.exit(1);
        }
    }
}
