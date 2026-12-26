package com.termux.view;

import android.content.res.AssetManager;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.HardwareRenderer;
import android.graphics.PixelFormat;
import android.graphics.RecordingCanvas;
import android.graphics.RenderNode;
import android.graphics.Typeface;
import android.hardware.HardwareBuffer;
import android.media.Image;
import android.media.ImageReader;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import com.termux.terminal.TerminalImage;
import com.termux.terminal.TerminalRenderFrame;
import com.termux.terminal.TerminalSession;
import io.github.modao7067.luma.ghostty.GhosttyNative;
import io.github.modao7067.luma.ghostty.GhosttyTerminalEmulator;
import java.io.IOException;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.zip.Deflater;

public final class RgbDotsCheck {
    static int checks;
    static final int BG_DARK = 0xff0d1117;
    static final int FG_DARK = 0xffe6edf3;
    static final int BG_SLATE = 0xff3b5169;
    static final int FG_SLATE = 0xfff8fafc;
    static final int BG_LIGHT = 0xffe2e8f0;
    static final int FG_LIGHT = 0xff0f172a;

    static final int[] EIGHT_DOT_COLORS = {
        0xff2211, 0x22ee33, 0x1155ff, 0xffcc00,
        0xff33cc, 0x00ddff, 0xff7722, 0xa040ff
    };

    static final int[] EIGHT_SYM_COLORS = {
        0xff0000, 0x22ee44, 0x2288ff, 0xffcc11,
        0xff2266, 0x00ddee, 0xcc44ff, 0xff8822
    };

    static void check(boolean ok, String label) {
        if (!ok) throw new AssertionError("FAIL: " + label);
        checks++;
        System.out.println("PASS " + label);
    }

    static GhosttyTerminalEmulator core(TerminalSession session) {
        return (GhosttyTerminalEmulator) session.getEmulator();
    }

    static void feed(TerminalSession session, String text) {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        session.getEmulator().append(bytes, bytes.length);
    }

    static String encodeLumaApc(int id, int cols, int rows, String layout, byte[] raw, int chunkBytes) {
        StringBuilder sb = new StringBuilder();
        Base64.Encoder enc = Base64.getEncoder();
        int total = raw.length;
        int n = 0;
        for (int off = 0; off < total; off += chunkBytes) {
            int end = Math.min(total, off + chunkBytes);
            int m = end < total ? 1 : 0;
            String b64 = enc.encodeToString(Arrays.copyOfRange(raw, off, end));
            if (n == 0) {
                sb.append("\033_Lv=1,a=t,i=").append(id)
                    .append(",c=").append(cols).append(",r=").append(rows)
                    .append(",l=").append(layout).append(",n=0,t=").append(total)
                    .append(",m=").append(m).append(';').append(b64).append("\033\\");
            } else {
                sb.append("\033_Lv=1,a=t,i=").append(id)
                    .append(",n=").append(n).append(",m=").append(m)
                    .append(';').append(b64).append("\033\\");
            }
            n++;
        }
        return sb.toString();
    }

    static byte[] deflate(byte[] raw) {
        Deflater deflater = new Deflater(1);
        deflater.setInput(raw);
        deflater.finish();
        ByteArrayOutputStream out = new ByteArrayOutputStream(raw.length + 64);
        byte[] buffer = new byte[4096];
        while (!deflater.finished()) {
            int count = deflater.deflate(buffer);
            if (count <= 0) throw new AssertionError("deflater made no progress");
            out.write(buffer, 0, count);
        }
        deflater.end();
        return out.toByteArray();
    }

    static String encodeLumaPayload(String action, int id, int cols, int rows, String layout,
                                    int rawTotal, byte[] transmitted, boolean compressed, int chunkBytes, String cFlag) {
        StringBuilder sb = new StringBuilder();
        Base64.Encoder enc = Base64.getEncoder();
        int n = 0;
        for (int off = 0; off < transmitted.length; off += chunkBytes) {
            int end = Math.min(transmitted.length, off + chunkBytes);
            int m = end < transmitted.length ? 1 : 0;
            String b64 = enc.encodeToString(Arrays.copyOfRange(transmitted, off, end));
            if (n == 0) {
                sb.append("\033_Lv=1,a=").append(action).append(",i=").append(id)
                    .append(",c=").append(cols).append(",r=").append(rows)
                    .append(",l=").append(layout).append(",n=0,t=").append(rawTotal)
                    .append(",z=").append(compressed ? 1 : 0);
                if (cFlag != null) sb.append(",C=").append(cFlag);
                sb.append(",m=").append(m)
                    .append(';').append(b64).append("\033\\");
            } else {
                sb.append("\033_Lv=1,a=").append(action).append(",i=").append(id)
                    .append(",n=").append(n).append(",m=").append(m)
                    .append(';').append(b64).append("\033\\");
            }
            n++;
        }
        return sb.toString();
    }

    static String encodeLumaPayload(String action, int id, int cols, int rows, String layout,
                                    int rawTotal, byte[] transmitted, boolean compressed, int chunkBytes) {
        return encodeLumaPayload(action, id, cols, rows, layout, rawTotal, transmitted, compressed, chunkBytes, null);
    }

    static String encodeLumaAction(String action, int id, int cols, int rows, String layout,
                                   byte[] raw, boolean compressed, int chunkBytes, String cFlag) {
        return encodeLumaPayload(action, id, cols, rows, layout, raw.length,
            compressed ? deflate(raw) : raw, compressed, chunkBytes, cFlag);
    }

    static String encodeLumaAction(String action, int id, int cols, int rows, String layout,
                                   byte[] raw, boolean compressed, int chunkBytes) {
        return encodeLumaPayload(action, id, cols, rows, layout, raw.length,
            compressed ? deflate(raw) : raw, compressed, chunkBytes);
    }

    static byte[] makeVideoFrame(int cols, int rows, String layout, int frame) {
        if ("2x4".equals(layout)) {
            byte[] data = new byte[cols * rows * 24];
            for (int i = 0; i < data.length; i += 3) {
                int p = i / 3;
                data[i] = (byte) (frame * 23 + p * 3);
                data[i + 1] = (byte) (frame * 47 + p * 5);
                data[i + 2] = (byte) (frame * 71 + p * 7);
            }
            return data;
        }
        byte[] data = new byte[cols * rows * 8];
        for (int i = 0; i < data.length; i += 4) {
            int p = i / 4;
            data[i] = (byte) (p == 0 ? 4 : 1 + ((p + frame) % 7));
            data[i + 1] = (byte) (frame * 29 + p * 3);
            data[i + 2] = (byte) (frame * 43 + p * 5);
            data[i + 3] = (byte) (frame * 61 + p * 7);
        }
        return data;
    }

    static byte[] make8DotCell() {
        byte[] data = new byte[24];
        for (int i = 0; i < 8; i++) {
            int rgb = EIGHT_DOT_COLORS[i];
            data[i * 3] = (byte) ((rgb >>> 16) & 0xff);
            data[i * 3 + 1] = (byte) ((rgb >>> 8) & 0xff);
            data[i * 3 + 2] = (byte) (rgb & 0xff);
        }
        return data;
    }

    static byte[] make8SymbolStrip() {
        byte[] data = new byte[32];
        for (int i = 0; i < 8; i++) {
            int rgb = EIGHT_SYM_COLORS[i];
            data[i * 4] = (byte) i;
            data[i * 4 + 1] = (byte) ((rgb >>> 16) & 0xff);
            data[i * 4 + 2] = (byte) ((rgb >>> 8) & 0xff);
            data[i * 4 + 3] = (byte) (rgb & 0xff);
        }
        return data;
    }

    static byte[] makeTall2x4Pattern(int cols, int rows) {
        int dw = cols * 2;
        int dh = rows * 4;
        byte[] data = new byte[dw * dh * 3];
        for (int dy = 0; dy < dh; dy++) {
            int cellRow = dy / 4;
            int rBase = (cellRow * 19 + 40) & 0xff;
            int gBase = (255 - ((cellRow * 13) & 0xff));
            for (int dx = 0; dx < dw; dx++) {
                int p = (dy * dw + dx) * 3;
                boolean diag = ((dx + dy) % 17) == 0;
                data[p] = (byte) (diag ? 255 : rBase);
                data[p + 1] = (byte) (diag ? 240 : gBase);
                data[p + 2] = (byte) (diag ? 32 : ((dx * 7 + cellRow * 5 + 30) & 0xff));
            }
        }
        return data;
    }

    static TerminalView makeSizedView(TerminalSession s, int textSize, int vw, int vh) {
        TerminalView v = new TerminalView(ViewViewportCheck.context, null);
        v.setFocusable(true);
        v.setFocusableInTouchMode(true);
        v.setTerminalViewClient(ViewViewportCheck.viewClient());
        v.setTextSize(textSize);
        v.setTypeface(BundledTerminalFonts.typeface());
        v.measure(View.MeasureSpec.makeMeasureSpec(vw, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(vh, View.MeasureSpec.EXACTLY));
        v.layout(0, 0, vw, vh);
        check(v.attachSession(s), "attach sized view " + vw + "x" + vh + " @" + textSize + "px");
        return v;
    }

    static byte[] drawRgba(TerminalView view, int vw, int vh, int bgArgb) {
        Bitmap bm = Bitmap.createBitmap(vw, vh, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(bm);
        if (bgArgb != 0) canvas.drawColor(bgArgb);
        view.draw(canvas);
        ByteBuffer px = ByteBuffer.allocate(vw * vh * 4);
        bm.copyPixelsToBuffer(px);
        bm.recycle();
        return px.array();
    }

    static byte[] hardwareRgba(TerminalView view, int vw, int vh, int bgArgb) {
        try (ImageReader reader = ImageReader.newInstance(vw, vh, PixelFormat.RGBA_8888, 3,
                HardwareBuffer.USAGE_GPU_SAMPLED_IMAGE | HardwareBuffer.USAGE_GPU_COLOR_OUTPUT
                    | HardwareBuffer.USAGE_CPU_READ_OFTEN)) {
            HardwareRenderer renderer = new HardwareRenderer();
            RenderNode node = new RenderNode("rgb-dots-check");
            try {
                node.setPosition(0, 0, vw, vh);
                renderer.setSurface(reader.getSurface());
                renderer.setOpaque((bgArgb >>> 24) == 255);
                renderer.setContentRoot(node);
                RecordingCanvas canvas = node.beginRecording(vw, vh);
                if (bgArgb != 0) canvas.drawColor(bgArgb);
                view.draw(canvas);
                node.endRecording();
                renderer.createRenderRequest().setVsyncTime(System.nanoTime()).setWaitForPresent(true).syncAndDraw();
                try (Image image = reader.acquireLatestImage()) {
                    if (image == null) throw new AssertionError("GPU frame missing");
                    Image.Plane plane = image.getPlanes()[0];
                    ByteBuffer data = plane.getBuffer();
                    byte[] result = new byte[vw * vh * 4];
                    for (int y = 0; y < vh; y++) {
                        data.position(y * plane.getRowStride());
                        data.get(result, y * vw * 4, vw * 4);
                    }
                    return result;
                }
            } finally {
                renderer.destroy();
                node.discardDisplayList();
            }
        }
    }

    static int pixel(byte[] rgba, int vw, int x, int y) {
        int p = (y * vw + x) * 4;
        return ((rgba[p + 3] & 0xff) << 24)
            | ((rgba[p] & 0xff) << 16)
            | ((rgba[p + 1] & 0xff) << 8)
            | (rgba[p + 2] & 0xff);
    }

    static String hex(int argb) {
        return String.format(Locale.ROOT, "0x%08x", argb);
    }

    static void assertPixel(byte[] rgba, int vw, int x, int y, int expectedArgb, String label) {
        int actual = pixel(rgba, vw, x, y);
        if (actual != expectedArgb) {
            throw new AssertionError(label + " at (" + x + "," + y + ") expected=" + hex(expectedArgb) + " actual=" + hex(actual));
        }
    }

    static void verifyCapabilityProbe() throws Exception {
        TerminalSession s = ViewViewportCheck.session(true);
        ViewViewportCheck.setShellPid(s);
        long h = core(s).adapter().handle();
        ViewViewportCheck.clickReplies(s);
        feed(s, "\033_Lv=1,a=q\033\\");
        String text = ViewViewportCheck.clickReplies(s);
        check("\033_Lv=1,a=q,ok=1,l=2x4:1x2,f=1,z=1,o=1,k=1,C=1,b=1,h=1,e=1,r=1,y=1,p=1,T=1,H=1,A=1,S=1\033\\".equals(text), "a=q probe returns exact frame+zlib+C+b+h+e+r+y+p+T+H+A+S capability reply: " + text);

        byte[] replay = "\033_Lv=1,a=o,m=toggle\033\\\033_Lv=1,a=k,i=53\033\\".getBytes(StandardCharsets.UTF_8);
        GhosttyNative.applyVtCompatSnapshot(h, replay, true);
        check(Arrays.equals(GhosttyNative.takeEvents(h), new int[]{1, 0, 2, 0}), "snapshot replay has no orientation or fence effects");
        GhosttyNative.setSuppressPtyReplies(h, true);
        feed(s, "\033_Lv=1,a=q\033\\");
        String suppressed = ViewViewportCheck.clickReplies(s);
        check(suppressed.isEmpty(), "suppress_pty_replies silences a=q probe (I4)");
        feed(s, "\033_Lv=1,a=k,i=43\033\\");
        check("\033_Lv=1,a=k,i=43\033\\".equals(ViewViewportCheck.clickReplies(s)), "UI fence bypasses server reply suppression");
        for (int i = 0; i < 4; i++) {
            String mode = new String[]{"landscape","portrait","auto","toggle"}[i];
            byte[] cmd = ("\033_Lv=1,a=o,m=" + mode + "\033\\").getBytes(StandardCharsets.UTF_8);
            core(s).adapter().feed(cmd, 0, cmd.length);
            check(Arrays.equals(GhosttyNative.takeEvents(h), new int[]{8, i + 1}), "orientation " + mode);
        }
        for (String suffix : new String[]{"wrong","portrait;","auto,i=1"}) {
            byte[] cmd = ("\033_Lv=1,a=o,m=" + suffix + "\033\\X").getBytes(StandardCharsets.UTF_8);
            core(s).adapter().feed(cmd, 0, cmd.length);
            check(GhosttyNative.takeEvents(h).length == 0, "invalid orientation ignored");
        }
        GhosttyNative.setSuppressPtyReplies(h, false);
        s.disposeEmulator();
    }

    static void verify8DotAndTextPixels(TerminalView view, int vw, int vh, byte[] softRef, byte[] gpuRef,
                                        int bgArgb, int fgArgb, String themeLabel) {
        GhosttyTerminalEmulator emu = (GhosttyTerminalEmulator) view.getCurrentSession().getEmulator();
        GhosttyNative.applyAppearance(emu.adapter().handle(), fgArgb, bgArgb);
        view.onScreenUpdated();
        byte[] soft = drawRgba(view, vw, vh, bgArgb);
        byte[] gpu = hardwareRgba(view, vw, vh, bgArgb);

        float cellW = view.mRenderer.mFontWidth;
        int cellH = view.mRenderer.mFontLineSpacing;
        int topInset = view.mRenderer.mFontLineSpacingAndAscent;

        for (int dy = 0; dy < 4; dy++) {
            for (int dx = 0; dx < 2; dx++) {
                int cx = (int) Math.floor((dx == 0 ? 0.25f : 0.75f) * cellW);
                int cy = topInset + (int) Math.floor(((2 * dy + 1) / 8.0f) * cellH);
                int want = 0xff000000 | EIGHT_DOT_COLORS[dy * 2 + dx];
                assertPixel(soft, vw, cx, cy, want, themeLabel + " soft 2x4 dot[" + dx + "," + dy + "]");
                assertPixel(gpu, vw, cx, cy, want, themeLabel + " gpu 2x4 dot[" + dx + "," + dy + "]");
            }
        }
        int[][] gaps = {
            {0, topInset},
            {10, topInset + 10},
            {10, topInset + 20},
            {10, topInset + 30},
            {10, topInset + 5},
            {5, topInset + 10},
            {19, topInset + 39}
        };
        for (int[] g : gaps) {
            assertPixel(soft, vw, g[0], g[1], bgArgb, themeLabel + " soft 2x4 gap");
            assertPixel(gpu, vw, g[0], g[1], bgArgb, themeLabel + " gpu 2x4 gap");
        }
        if (softRef != null && gpuRef != null) {
            int x0 = Math.round(4 * cellW);
            int x1 = Math.round(6 * cellW);
            for (int y = topInset; y < topInset + cellH; y++) {
                for (int x = x0; x < x1; x++) {
                    assertPixel(soft, vw, x, y, pixel(softRef, vw, x, y), themeLabel + " soft plain text unchanged");
                    assertPixel(gpu, vw, x, y, pixel(gpuRef, vw, x, y), themeLabel + " gpu plain text unchanged");
                }
            }
        }
        check(true, "2x4 8-dot exact RGB + transparent gaps + plain text (" + themeLabel + ", soft+gpu)");
    }

    static void verifySingleCell2x4AndPlainText() {
        int vw = 400, vh = 200;
        TerminalSession baseSession = ViewViewportCheck.session(true);
        TerminalView baseView = makeSizedView(baseSession, 32, vw, vh);
        GhosttyNative.applyAppearance(core(baseSession).adapter().handle(), FG_DARK, BG_DARK);
        String plainChars = "\033[?25l\033[1;5H\033[38;2;240;180;60m⣿\033[38;2;240;60;110m♥\033[0m";
        feed(baseSession, plainChars);
        baseView.onScreenUpdated();
        byte[] softRef = drawRgba(baseView, vw, vh, BG_DARK);
        byte[] gpuRef = hardwareRgba(baseView, vw, vh, BG_DARK);
        baseSession.disposeEmulator();

        TerminalSession s = ViewViewportCheck.session(true);
        TerminalView v = makeSizedView(s, 32, vw, vh);
        byte[] dots = make8DotCell();
        feed(s, "\033[?25l" + encodeLumaApc(1, 1, 1, "2x4", dots, 3072) + plainChars);
        v.onScreenUpdated();
        TerminalRenderFrame f = core(s).getRenderFrame();
        check(f.images.size() == 1 && f.images.get(0).layout == TerminalImage.LAYOUT_DOTS_2X4
            && f.images.get(0).gridCols == 1 && f.images.get(0).gridRows == 1
            && Arrays.equals(f.images.get(0).readDotData(), dots), "2x4 frame metadata and unpremultiplied dotData match");

        verify8DotAndTextPixels(v, vw, vh, softRef, gpuRef, BG_DARK, FG_DARK, "dark-bg");
        verify8DotAndTextPixels(v, vw, vh, null, null, BG_SLATE, FG_SLATE, "slate-bg");
        verify8DotAndTextPixels(v, vw, vh, null, null, BG_LIGHT, FG_LIGHT, "light-bg");

        byte[] transparent = drawRgba(v, vw, vh, 0);
        int topInset = v.mRenderer.mFontLineSpacingAndAscent;
        assertPixel(transparent, vw, 10, topInset + 10, 0, "2x4 transparent canvas gap alpha=0");
        assertPixel(transparent, vw, 0, topInset, 0, "2x4 transparent canvas corner alpha=0");
        check(true, "2x4 gaps have alpha=0 on transparent canvas");
        s.disposeEmulator();

        TerminalSession s12 = ViewViewportCheck.session(true);
        TerminalView v12 = makeSizedView(s12, 12, 320, 120);
        GhosttyNative.applyAppearance(core(s12).adapter().handle(), FG_DARK, BG_DARK);
        feed(s12, "\033[?25lX" + encodeLumaApc(2, 1, 1, "2x4", dots, 3072));
        v12.onScreenUpdated();
        TerminalRenderFrame f12 = core(s12).getRenderFrame();
        check(f12.images.size() == 1 && Math.abs(f12.images.get(0).cells.left - 1.0f) < 0.01f,
            "12px fractional column offset left=1 (7.5px) anchored accurately");
        byte[] soft12 = drawRgba(v12, 320, 120, BG_DARK);
        byte[] gpu12 = hardwareRgba(v12, 320, 120, BG_DARK);
        int top12 = v12.mRenderer.mFontLineSpacingAndAscent;
        long dotDiffSum = 0;
        int dotDiffCount = 0;
        for (int y = top12; y < top12 + v12.mRenderer.mFontLineSpacing; y++) {
            for (int x = 7; x < 16; x++) {
                int p1 = pixel(soft12, 320, x, y);
                int p2 = pixel(gpu12, 320, x, y);
                dotDiffSum += Math.abs(((p1 >>> 16) & 255) - ((p2 >>> 16) & 255))
                    + Math.abs(((p1 >>> 8) & 255) - ((p2 >>> 8) & 255))
                    + Math.abs((p1 & 255) - (p2 & 255));
                dotDiffCount += 3;
            }
        }
        double meanDotDiff = dotDiffSum / (double) dotDiffCount;
        check(meanDotDiff <= 4.0, "12px half-pixel phase 2x4 dots keep soft and GPU placement aligned (meanDiff=" + meanDotDiff + ")");
        s12.disposeEmulator();
    }

    static void verify1x2SymbolsOnView(TerminalView v, int vw, int vh, int bgArgb, int fgArgb, String themeLabel) {
        GhosttyTerminalEmulator emu = (GhosttyTerminalEmulator) v.getCurrentSession().getEmulator();
        GhosttyNative.applyAppearance(emu.adapter().handle(), fgArgb, bgArgb);
        v.onScreenUpdated();
        byte[] soft = drawRgba(v, vw, vh, bgArgb);
        byte[] gpu = hardwareRgba(v, vw, vh, bgArgb);

        int cellW = Math.round(v.mRenderer.mFontWidth);
        int subH = v.mRenderer.mFontLineSpacing / 2;
        int topInset = v.mRenderer.mFontLineSpacingAndAscent;
        check(cellW == 20 && subH == 20, "1x2 subcell is exact 20x20 square at 32px");

        Set<String> signatures = new HashSet<>();
        for (int sy = 0; sy < 2; sy++) {
            for (int sx = 0; sx < 4; sx++) {
                int symId = sy * 4 + sx;
                int x0 = sx * cellW;
                int y0 = topInset + sy * subH;
                if (symId == 0) {
                    for (int y = y0; y < y0 + subH; y++) {
                        for (int x = x0; x < x0 + cellW; x++) {
                            assertPixel(soft, vw, x, y, bgArgb, themeLabel + " soft sym=0 empty");
                            assertPixel(gpu, vw, x, y, bgArgb, themeLabel + " gpu sym=0 empty");
                        }
                    }
                    continue;
                }
                int want = 0xff000000 | EIGHT_SYM_COLORS[symId];
                int cx = x0 + cellW / 2;
                int cy = y0 + subH / 2;
                assertPixel(soft, vw, cx, cy, want, themeLabel + " soft sym=" + symId + " center");
                assertPixel(gpu, vw, cx, cy, want, themeLabel + " gpu sym=" + symId + " center");

                int[][] corners = {{x0, y0}, {x0 + cellW - 1, y0}, {x0, y0 + subH - 1}, {x0 + cellW - 1, y0 + subH - 1}};
                for (int[] c : corners) {
                    assertPixel(soft, vw, c[0], c[1], bgArgb, themeLabel + " soft sym=" + symId + " corner gap");
                    assertPixel(gpu, vw, c[0], c[1], bgArgb, themeLabel + " gpu sym=" + symId + " corner gap");
                }
                StringBuilder mask = new StringBuilder();
                int lit = 0;
                for (int y = y0; y < y0 + subH; y++) {
                    for (int x = x0; x < x0 + cellW; x++) {
                        boolean on = pixel(soft, vw, x, y) != bgArgb;
                        mask.append(on ? '1' : '0');
                        if (on) lit++;
                    }
                }
                check(lit >= 4 && lit < cellW * subH - 20, themeLabel + " sym=" + symId + " bounded vector fill lit=" + lit);
                signatures.add(mask.toString());
            }
        }
        check(signatures.size() == 7, themeLabel + " all 7 non-empty symbols have distinct rendered shapes");
    }

    static void verify1x2Symbols() {
        int vw = 400, vh = 200;
        TerminalSession s = ViewViewportCheck.session(true);
        TerminalView v = makeSizedView(s, 32, vw, vh);
        byte[] strip = make8SymbolStrip();
        feed(s, "\033[?25l" + encodeLumaApc(10, 4, 1, "1x2", strip, 3072));
        v.onScreenUpdated();
        TerminalRenderFrame f = core(s).getRenderFrame();
        check(f.images.size() == 1 && f.images.get(0).layout == TerminalImage.LAYOUT_SYMBOLS_1X2
            && f.images.get(0).gridCols == 4 && f.images.get(0).gridRows == 1
            && Arrays.equals(f.images.get(0).readDotData(), strip), "1x2 frame metadata and unpremultiplied sym_id+RGB bytes match");

        verify1x2SymbolsOnView(v, vw, vh, BG_DARK, FG_DARK, "dark-bg");
        verify1x2SymbolsOnView(v, vw, vh, BG_SLATE, FG_SLATE, "slate-bg");
        verify1x2SymbolsOnView(v, vw, vh, BG_LIGHT, FG_LIGHT, "light-bg");

        byte[] transparent = drawRgba(v, vw, vh, 0);
        int topInset = v.mRenderer.mFontLineSpacingAndAscent;
        assertPixel(transparent, vw, 10, topInset + 10, 0, "1x2 sym=0 transparent alpha=0");
        assertPixel(transparent, vw, 20, topInset, 0, "1x2 sym=1 corner transparent alpha=0");
        check(true, "1x2 transparent canvas gaps alpha=0");
        s.disposeEmulator();
    }

    static void verifyMultiWidthHistoryAndResize() {
        int[] widths = {56, 90, 159};
        for (int cols : widths) {
            int imgRows = (cols == 159) ? 84 : 64;
            int cellH = 15;
            int topInset = cellH - Math.round(cellH * 0.8f);
            int vw = (int) Math.ceil(cols * 7.5f) + 2;
            int vh = topInset + 24 * cellH + 1;
            TerminalSession s = ViewViewportCheck.session(true);
            TerminalView v = makeSizedView(s, 12, vw, vh);
            GhosttyTerminalEmulator emu = core(s);
            check(emu.mColumns == cols && emu.mRows == 24, "configured exact viewport " + cols + "x24");

            byte[] tall = makeTall2x4Pattern(cols, imgRows);
            feed(s, "\033[?25l" + encodeLumaApc(1, cols, imgRows, "2x4", tall, 3072));
            v.onScreenUpdated();
            TerminalRenderFrame afterImg = emu.getRenderFrame();
            check(emu.getCursorCol() == 0 && emu.getCursorRow() == 23,
                "cols=" + cols + " r=" + imgRows + " cursor lands at row 23 col 0 (got row=" + emu.getCursorRow() + " col=" + emu.getCursorCol() + ")");
            check(afterImg.images.size() == 1
                && Math.abs(afterImg.images.get(0).cells.bottom - 23.0f) < 0.01f
                && Math.abs(afterImg.images.get(0).cells.top - (23 - imgRows)) < 0.01f,
                "cols=" + cols + " tall image anchored at top=" + (23 - imgRows) + " bottom=23");

            String prompt = "PROMPT_OK_" + cols;
            feed(s, prompt);
            v.onScreenUpdated();
            check(emu.getCursorCol() == prompt.length() && emu.getCursorRow() == 23,
                "cols=" + cols + " PROMPT_OK advances cursor on exact next row without extra blank row");
            String[] lines = emu.getViewportText(0).split("\n", -1);
            check(lines.length > 23 && lines[23].startsWith(prompt),
                "cols=" + cols + " row 23 displays PROMPT_OK cleanly: " + (lines.length > 23 ? lines[23] : "<missing>"));

            int partialTop = -(imgRows - 23) / 2;
            v.setTopRow(partialTop);
            v.onScreenUpdated();
            TerminalRenderFrame partialFrame = emu.getRenderFrame();
            check(partialFrame.images.size() == 1
                && partialFrame.images.get(0).cells.top < 0
                && partialFrame.images.get(0).cells.bottom > 0,
                "cols=" + cols + " partial scroll retains negative cells.top=" + partialFrame.images.get(0).cells.top);
            byte[] pSoft = drawRgba(v, vw, vh, BG_DARK);
            byte[] pGpu = hardwareRgba(v, vw, vh, BG_DARK);
            long pDiffSum = 0;
            for (int k = 0; k < pSoft.length; k++) pDiffSum += Math.abs((pSoft[k] & 255) - (pGpu[k] & 255));
            double pMeanDiff = pDiffSum / (double) pSoft.length;
            check(pMeanDiff <= 4.0, "cols=" + cols + " partial scroll soft vs GPU stay aligned (meanDiff=" + pMeanDiff + ")");

            int topOfImage = -(imgRows - 23);
            v.setTopRow(topOfImage);
            v.onScreenUpdated();
            TerminalRenderFrame topFrame = emu.getRenderFrame();
            check(topFrame.images.size() == 1
                && Math.abs(topFrame.images.get(0).cells.top) < 0.01f
                && Arrays.equals(topFrame.images.get(0).readDotData(), tall),
                "cols=" + cols + " scrolling to top recovers row 0 without truncation and exact dotData");

            v.setTopRow(0);
            StringBuilder pad = new StringBuilder("\r\n");
            for (int i = 0; i < 40; i++) pad.append("PAD_LINE_").append(i).append("\r\n");
            feed(s, pad.toString());
            v.onScreenUpdated();
            check(emu.getRenderFrame().images.isEmpty(), "cols=" + cols + " completely scrolled-off image absent from bottom frame");

            int hist = emu.getViewportHistoryRows();
            v.setTopRow(-hist);
            v.onScreenUpdated();
            TerminalRenderFrame restored = emu.getRenderFrame();
            check(restored.images.size() == 1
                && restored.images.get(0).gridCols == cols
                && restored.images.get(0).gridRows == imgRows
                && Arrays.equals(restored.images.get(0).readDotData(), tall),
                "cols=" + cols + " scrolling all the way back restores full tall image intact");

            v.setTopRow(0);
            byte[] secondSmall = make8DotCell();
            feed(s, encodeLumaApc(1, 1, 1, "2x4", secondSmall, 3072) + "SECOND_ID1_OK");
            v.onScreenUpdated();
            check(emu.getRenderFrame().images.size() == 1
                && Arrays.equals(emu.getRenderFrame().images.get(0).readDotData(), secondSmall),
                "cols=" + cols + " reusing transfer i=1 displays new image");
            v.setTopRow(-emu.getViewportHistoryRows());
            v.onScreenUpdated();
            check(emu.getRenderFrame().images.size() >= 1
                && Arrays.equals(emu.getRenderFrame().images.get(0).readDotData(), tall),
                "cols=" + cols + " reusing transfer i=1 does not overwrite earlier history image");

            int altCols = (cols == 159) ? 90 : 56;
            emu.resize(altCols, 30, 8, 15);
            emu.resize(cols, 24, 8, 15);
            v.setTopRow(-emu.getViewportHistoryRows());
            v.onScreenUpdated();
            TerminalRenderFrame afterResize = emu.getRenderFrame();
            check(afterResize.images.size() >= 1
                && afterResize.images.get(0).gridCols == cols
                && afterResize.images.get(0).gridRows == imgRows
                && Arrays.equals(afterResize.images.get(0).readDotData(), tall),
                "cols=" + cols + " column resize/rotation preserves anchored image data and geometry");
            drawRgba(v, vw, vh, BG_DARK);
            hardwareRgba(v, vw, vh, BG_DARK);
            s.disposeEmulator();
        }
    }

    static TerminalImage findNativeImage(TerminalRenderFrame frame, int layout, int cols, int rows, byte[] data) {
        for (TerminalImage image : frame.images) {
            if (image.isNativeGrid() && image.layout == layout && image.gridCols == cols
                    && image.gridRows == rows && Arrays.equals(image.readDotData(), data)) return image;
        }
        return null;
    }

    static void verifyFrameCenterPixels(TerminalView view, int vw, int vh, TerminalImage image,
                                        byte[] raw, byte[] soft, byte[] gpu) {
        float cellW = view.mRenderer.mFontWidth;
        int cellH = view.mRenderer.mFontLineSpacing;
        int ox = Math.round(image.cells.left * cellW);
        int oy = view.mRenderer.mFontLineSpacingAndAscent + Math.round(image.cells.top * cellH);
        int cx;
        int cy;
        int rgb;
        if (image.layout == TerminalImage.LAYOUT_DOTS_2X4) {
            cx = ox + (int) Math.floor(0.25f * cellW);
            cy = oy + (int) Math.floor(cellH / 8.0f);
            rgb = ((raw[0] & 0xff) << 16) | ((raw[1] & 0xff) << 8) | (raw[2] & 0xff);
        } else {
            cx = ox + Math.round(cellW) / 2;
            cy = oy + cellH / 4;
            rgb = ((raw[1] & 0xff) << 16) | ((raw[2] & 0xff) << 8) | (raw[3] & 0xff);
        }
        int want = 0xff000000 | rgb;
        assertPixel(soft, vw, cx, cy, want, "dynamic soft final frame exact RGB");
        assertPixel(gpu, vw, cx, cy, want, "dynamic GPU final frame exact RGB");
    }

    static void verifyDynamicFrameUpdates() {
        int vw = 400, vh = 520;
        TerminalSession s = ViewViewportCheck.session(true);
        TerminalView v = makeSizedView(s, 32, vw, vh);
        GhosttyNative.applyAppearance(core(s).adapter().handle(), FG_DARK, BG_DARK);
        byte[] oldDots = make8DotCell();
        byte[] oldSymbols = make8SymbolStrip();
        byte[] firstDots = makeVideoFrame(8, 4, "2x4", 0);
        byte[] firstSymbols = makeVideoFrame(8, 4, "1x2", 0);
        String initial = "\033[?25l"
            + encodeLumaApc(1, 1, 1, "2x4", oldDots, 3072)
            + encodeLumaAction("t", 1, 8, 4, "2x4", firstDots, true, 37)
            + encodeLumaAction("t", 2, 8, 4, "1x2", firstSymbols, false, 41)
            + encodeLumaApc(3, 4, 1, "1x2", oldSymbols, 3072);
        feed(s, initial);
        v.onScreenUpdated();
        int cursorRow = core(s).getCursorRow();
        int cursorCol = core(s).getCursorCol();
        int history = core(s).getViewportHistoryRows();
        long imageBytes = GhosttyNative.memoryUsage(core(s).adapter().handle())[4];
        byte[] finalDots = firstDots;
        byte[] finalSymbols = firstSymbols;
        for (int frame = 1; frame <= 60; frame++) {
            finalDots = makeVideoFrame(8, 4, "2x4", frame);
            finalSymbols = makeVideoFrame(8, 4, "1x2", frame);
            feed(s, encodeLumaAction("f", 1, 8, 4, "2x4", finalDots, (frame & 1) == 0, 43)
                + encodeLumaAction("f", 2, 8, 4, "1x2", finalSymbols, frame % 3 == 0, 47));
            if (core(s).getCursorRow() != cursorRow || core(s).getCursorCol() != cursorCol
                    || core(s).getViewportHistoryRows() != history) {
                throw new AssertionError("a=f moved cursor or grew history at frame " + frame);
            }
        }
        v.onScreenUpdated();
        TerminalRenderFrame result = core(s).getRenderFrame();
        TerminalImage dots = findNativeImage(result, TerminalImage.LAYOUT_DOTS_2X4, 8, 4, finalDots);
        TerminalImage symbols = findNativeImage(result, TerminalImage.LAYOUT_SYMBOLS_1X2, 8, 4, finalSymbols);
        check(dots != null && symbols != null, "60 a=f updates replace 2x4 and 1x2 data in place with z=0 and z=1");
        check(findNativeImage(result, TerminalImage.LAYOUT_DOTS_2X4, 1, 1, oldDots) != null
            && findNativeImage(result, TerminalImage.LAYOUT_SYMBOLS_1X2, 4, 1, oldSymbols) != null,
            "frame slots do not overwrite historical or neighboring static blocks");
        check(GhosttyNative.memoryUsage(core(s).adapter().handle())[4] == imageBytes,
            "60 frame pairs keep primary_image_bytes constant");
        byte[] soft = drawRgba(v, vw, vh, BG_DARK);
        byte[] gpu = hardwareRgba(v, vw, vh, BG_DARK);
        verifyFrameCenterPixels(v, vw, vh, dots, finalDots, soft, gpu);
        verifyFrameCenterPixels(v, vw, vh, symbols, finalSymbols, soft, gpu);
        check(true, "60th dynamic frames match exact software and GPU center pixels");
        s.disposeEmulator();
    }

    static void verifyLandscapeBands() throws Exception {
        int cols = 192, rows = 42, width = 2400, height = 1080;
        TerminalSession session = ViewViewportCheck.session(true);
        TerminalView view = makeSizedView(session, 20, width, height);
        Field field = TerminalRenderer.class.getDeclaredField("mRgbDotsRenderer");
        field.setAccessible(true);
        LumaRgbDotsRenderer renderer = (LumaRgbDotsRenderer) field.get(view.mRenderer);
        Bitmap output = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(output);
        int warm = 0;
        for (int frame = 0; frame <= 30; frame++) {
            byte[] data = makeVideoFrame(cols, rows, "2x4", frame);
            feed(session, encodeLumaAction(frame == 0 ? "t" : "f", 99, cols, rows, "2x4", data, false, 8192));
            view.onScreenUpdated();
            view.draw(canvas);
            if (frame == 3) warm = renderer.dynamicBitmapCreationCount();
            if (frame > 3 && renderer.dynamicBitmapCreationCount() != warm) throw new AssertionError("landscape cache thrash");
        }
        check(renderer.dynamicBandCount() >= 10 && warm == 3 * renderer.dynamicBandCount(), "landscape steady triple buffers: " + warm);
        output.recycle();
        session.disposeEmulator();
    }

    static void verifyDynamicMemoryAndBenchmark() throws Exception {
        int cols = 160, rows = 45;
        int cellH = 15;
        int topInset = cellH - Math.round(cellH * 0.8f);
        int vw = (int) Math.ceil(cols * 7.5f) + 2;
        int vh = topInset + 24 * cellH + 1;
        TerminalSession s = ViewViewportCheck.session(true);
        TerminalView v = makeSizedView(s, 12, vw, vh);
        GhosttyNative.applyAppearance(core(s).adapter().handle(), FG_DARK, BG_DARK);
        byte[] first = makeVideoFrame(cols, rows, "2x4", 0);
        byte[] staticDots = make8DotCell();
        feed(s, "\033[?25l" + encodeLumaAction("t", 20, cols, rows, "2x4", first, true, 8192)
            + encodeLumaApc(21, 1, 1, "2x4", staticDots, 3072));
        v.onScreenUpdated();
        drawRgba(v, vw, vh, BG_DARK);
        Field dotsField = TerminalRenderer.class.getDeclaredField("mRgbDotsRenderer");
        dotsField.setAccessible(true);
        LumaRgbDotsRenderer renderer = (LumaRgbDotsRenderer) dotsField.get(v.mRenderer);
        long imageBytes = GhosttyNative.memoryUsage(core(s).adapter().handle())[4];
        int warmupFrames = 6;
        int measuredFrames = 120;
        long[] timings = new long[measuredFrames];
        Bitmap output = Bitmap.createBitmap(vw, vh, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(output);
        int stableBitmapCreations = -1;
        int stableBandBytes = -1;
        for (int frame = 1; frame <= warmupFrames + measuredFrames; frame++) {
            byte[] raw = makeVideoFrame(cols, rows, "2x4", frame);
            feed(s, encodeLumaAction("f", 20, cols, rows, "2x4", raw, (frame & 1) == 0, 8192));
            v.onScreenUpdated();
            long start = System.nanoTime();
            canvas.drawColor(BG_DARK);
            v.draw(canvas);
            long elapsed = System.nanoTime() - start;
            if (frame > warmupFrames) timings[frame - warmupFrames - 1] = elapsed;
            long currentBytes = GhosttyNative.memoryUsage(core(s).adapter().handle())[4];
            if (currentBytes != imageBytes) {
                throw new AssertionError("dynamic image bytes grew at frame " + frame + ": " + currentBytes + " != " + imageBytes);
            }
            if (frame == 1) {
                stableBandBytes = renderer.cachedBandBytes();
                check(stableBandBytes > 0 && stableBandBytes < 1024 * 1024,
                    "dynamic conversion preserves only neighboring static band cache");
            } else if (renderer.cachedBandBytes() != stableBandBytes) {
                throw new AssertionError("dynamic frames polluted static band cache at frame " + frame);
            }
            if (frame == 3) stableBitmapCreations = renderer.dynamicBitmapCreationCount();
            if (frame > 3 && renderer.dynamicBitmapCreationCount() != stableBitmapCreations) {
                throw new AssertionError("steady playback allocated Bitmap at frame " + frame);
            }
        }
        output.recycle();
        long[] sorted = timings.clone();
        Arrays.sort(sorted);
        double medianMs = sorted[60] / 1e6;
        double p95Ms = sorted[113] / 1e6;
        System.out.println(String.format(Locale.ROOT,
            "BENCH VIDEO_2X4_160x45 softDrawMedMs=%.3f softDrawP95Ms=%.3f dynamicBitmaps=%d dynamicBands=%d staticBandBytes=%d imgBytes=%d",
            medianMs, p95Ms, renderer.dynamicBitmapCreationCount(), renderer.dynamicBandCount(),
            stableBandBytes, imageBytes));
        check(renderer.dynamicImageCount() == 1 && renderer.dynamicBandCount() > 0,
            "160x45 dynamic block uses bounded ping-pong renderer state");
        check(medianMs < 6.0 && p95Ms < 6.0, "160x45 dynamic draw median and P95 are below 6ms");
        byte[] finalRaw = makeVideoFrame(cols, rows, "2x4", warmupFrames + measuredFrames);
        TerminalRenderFrame finalFrame = core(s).getRenderFrame();
        check(findNativeImage(finalFrame, TerminalImage.LAYOUT_DOTS_2X4, cols, rows, finalRaw) != null
            && findNativeImage(finalFrame, TerminalImage.LAYOUT_DOTS_2X4, 1, 1, staticDots) != null,
            "126-frame memory run ends at exact final frame with static neighbor intact");
        byte[] soft = drawRgba(v, vw, vh, BG_DARK);
        byte[] gpu = hardwareRgba(v, vw, vh, BG_DARK);
        long diffSum = 0;
        for (int i = 0; i < soft.length; i++) diffSum += Math.abs((soft[i] & 0xff) - (gpu[i] & 0xff));
        double meanDiff = diffSum / (double) soft.length;
        check(meanDiff <= 4.0, "120-frame dynamic software and GPU final pixels stay aligned meanDiff=" + meanDiff);
        s.disposeEmulator();
    }

    static void verifyNoCursorMoveCenteredPlacement() throws Exception {
        int cols = 40;
        int cellH = 15;
        int topInset = cellH - Math.round(cellH * 0.8f);
        int vw = (int) Math.ceil(cols * 7.5f) + 2;
        int vh = topInset + 24 * cellH + 1;
        TerminalSession s = ViewViewportCheck.session(true);
        ViewViewportCheck.setShellPid(s);
        TerminalView v = makeSizedView(s, 12, vw, vh);
        GhosttyTerminalEmulator emu = core(s);
        long h = emu.adapter().handle();
        GhosttyNative.applyAppearance(h, FG_DARK, BG_DARK);
        check(emu.mColumns == 40 && emu.mRows == 24, "C=1 viewport exact 40x24");

        int imgCols = 20, imgRows = 22;
        byte[] frame0 = makeVideoFrame(imgCols, imgRows, "2x4", 1);
        byte[] frame1 = makeVideoFrame(imgCols, imgRows, "2x4", 2);
        byte[] frameBad = makeVideoFrame(imgCols, imgRows, "2x4", 3);
        byte[] singleCell = make8DotCell();

        feed(s, "\033[?1049h\033[?25l\033[3;11H");
        check(emu.isAlternateBufferActive() && emu.getCursorCol() == 10 && emu.getCursorRow() == 2,
            "C=1 alt screen cursor starts at (10,2)");

        feed(s, encodeLumaAction("t", 40, imgCols, imgRows, "2x4", frame0, true, 1024, "1"));
        v.onScreenUpdated();
        TerminalRenderFrame f0 = emu.getRenderFrame();
        check(f0.images.size() == 1, "C=1 multi-chunk transmit creates single placement");
        TerminalImage img0 = f0.images.get(0);
        check(Math.abs(img0.cells.left - 10.0f) < 0.01f && Math.abs(img0.cells.top - 2.0f) < 0.01f
            && Math.abs(img0.cells.right - 30.0f) < 0.01f && Math.abs(img0.cells.bottom - 24.0f) < 0.01f
            && Arrays.equals(img0.readDotData(), frame0),
            "C=1 centered placement sits at left=10 top=2 bottom=24 without scrolling");
        check(emu.getCursorCol() == 10 && emu.getCursorRow() == 2 && emu.getViewportHistoryRows() == 0,
            "C=1 keeps cursor at (10,2) with zero scroll when top+rows==terminalRows");

        feed(s, encodeLumaAction("f", 40, imgCols, imgRows, "2x4", frame1, true, 1024));
        v.onScreenUpdated();
        TerminalRenderFrame f1 = emu.getRenderFrame();
        TerminalImage img1 = findNativeImage(f1, TerminalImage.LAYOUT_DOTS_2X4, imgCols, imgRows, frame1);
        check(f1.images.size() == 1 && img1 != null
            && Math.abs(img1.cells.left - 10.0f) < 0.01f && Math.abs(img1.cells.top - 2.0f) < 0.01f
            && emu.getCursorCol() == 10 && emu.getCursorRow() == 2 && emu.getViewportHistoryRows() == 0,
            "a=f updates centered C=1 placement in place without cursor movement or scroll");
        byte[] soft = drawRgba(v, vw, vh, BG_DARK);
        byte[] gpu = hardwareRgba(v, vw, vh, BG_DARK);
        verifyFrameCenterPixels(v, vw, vh, img1, frame1, soft, gpu);

        feed(s, "\033[24;36H" + encodeLumaAction("t", 41, 1, 1, "2x4", singleCell, false, 3072, "1"));
        v.onScreenUpdated();
        TerminalRenderFrame fSingle = emu.getRenderFrame();
        TerminalImage bottomRight = findNativeImage(fSingle, TerminalImage.LAYOUT_DOTS_2X4, 1, 1, singleCell);
        TerminalImage centeredAfter = findNativeImage(fSingle, TerminalImage.LAYOUT_DOTS_2X4, imgCols, imgRows, frame1);
        check(bottomRight != null && Math.abs(bottomRight.cells.left - 35.0f) < 0.01f
            && Math.abs(bottomRight.cells.top - 23.0f) < 0.01f
            && centeredAfter != null && Math.abs(centeredAfter.cells.top - 2.0f) < 0.01f
            && emu.getCursorCol() == 35 && emu.getCursorRow() == 23,
            "single-chunk C=1 on bottom row places without scrolling earlier centered placement");

        long genBeforeReject = centeredAfter.generation;
        int imageCountBefore = fSingle.images.size();
        Base64.Encoder enc = Base64.getEncoder();
        String b12 = enc.encodeToString(new byte[12]);
        ViewViewportCheck.clickReplies(s);
        feed(s, encodeLumaAction("f", 40, imgCols, imgRows, "2x4", frameBad, false, 32768, "1"));
        feed(s, encodeLumaAction("t", 42, 1, 1, "2x4", singleCell, false, 3072, "2"));
        feed(s, "\033_Lv=1,a=t,i=43,c=1,r=1,l=2x4,n=0,t=24,m=1;" + b12 + "\033\\"
            + "\033_Lv=1,a=t,i=43,n=1,C=1,m=0;" + b12 + "\033\\");
        feed(s, "\033_Lv=1,a=q,C=1\033\\");
        feed(s, "\033_Lv=1,a=c,i=40,C=1\033\\");
        String rejectedQueryReply = ViewViewportCheck.clickReplies(s);
        byte[] badOk = "\033_Lv=1,a=o,m=landscape,C=1\033\\\033_Lv=1,a=k,i=55,C=1\033\\".getBytes(StandardCharsets.UTF_8);
        core(s).adapter().feed(badOk, 0, badOk.length);
        check(rejectedQueryReply.isEmpty() && GhosttyNative.takeEvents(h).length == 0,
            "C=1 rejected on a=q, a=o, and a=k without replies or events");
        feed(s, "\033[1;1HC1_ALIVE_OK");
        v.onScreenUpdated();
        TerminalRenderFrame afterReject = emu.getRenderFrame();
        TerminalImage unchanged = findNativeImage(afterReject, TerminalImage.LAYOUT_DOTS_2X4, imgCols, imgRows, frame1);
        check(afterReject.images.size() == imageCountBefore && unchanged != null
            && unchanged.generation == genBeforeReject
            && emu.getViewportText(0).contains("C1_ALIVE_OK"),
            "C=1 on a=f, C=2 on a=t, C=1 on seq>0, and C=1 on a=c are cleanly rejected");
        s.disposeEmulator();
    }

    static void verifyAmbientBacklightAndRadius() throws Exception {
        int vw = 400, vh = 200;
        TerminalSession s = ViewViewportCheck.session(true);
        ViewViewportCheck.setShellPid(s);
        TerminalView v = makeSizedView(s, 32, vw, vh);
        GhosttyTerminalEmulator emu = core(s);
        long h = emu.adapter().handle();
        GhosttyNative.applyAppearance(h, FG_DARK, BG_DARK);
        byte[] dots = make8DotCell();
        Base64.Encoder enc = Base64.getEncoder();
        String dotsB64 = enc.encodeToString(dots);

        feed(s, "\033[?25l\033_Lv=1,a=t,i=60,c=1,r=1,l=2x4,n=0,t=24,m=0,b=26,d=42;" + dotsB64 + "\033\\");
        v.onScreenUpdated();
        TerminalRenderFrame f = emu.getRenderFrame();
        TerminalImage img = findNativeImage(f, TerminalImage.LAYOUT_DOTS_2X4, 1, 1, dots);
        check(img != null && img.bgScale == 26 && img.dotRadiusPct == 42,
            "a=t b=26,d=42 populates TerminalImage bgScale=26 dotRadiusPct=42");

        int topInset = v.mRenderer.mFontLineSpacingAndAscent;
        int c0 = EIGHT_DOT_COLORS[0];
        int wantAmbient = 0xff000000
            | (((((c0 >>> 16) & 0xff) * 26) >>> 8) << 16)
            | (((((c0 >>> 8) & 0xff) * 26) >>> 8) << 8)
            | (((c0 & 0xff) * 26) >>> 8);
        byte[] trans = drawRgba(v, vw, vh, 0);
        byte[] soft = drawRgba(v, vw, vh, BG_DARK);
        byte[] gpu = hardwareRgba(v, vw, vh, BG_DARK);
        assertPixel(trans, vw, 0, topInset, wantAmbient, "b=26 transparent canvas corner ambient backlight");
        assertPixel(soft, vw, 0, topInset, wantAmbient, "b=26 soft corner ambient backlight");
        int gpuCorner = pixel(gpu, vw, 0, topInset);
        check((gpuCorner >>> 24) == 255 && ((gpuCorner >>> 16) & 255) >= ((wantAmbient >>> 16) & 255)
            && ((gpuCorner >>> 8) & 255) >= ((wantAmbient >>> 8) & 255) && (gpuCorner & 255) >= (wantAmbient & 255),
            "b=26 gpu corner keeps the ambient floor under the glow: " + hex(gpuCorner));

        int exactDotPx42 = 0;
        int wantDot0 = 0xff000000 | c0;
        for (int y = topInset; y < topInset + 10; y++) {
            for (int x = 0; x < 10; x++) {
                if (pixel(soft, vw, x, y) == wantDot0) exactDotPx42++;
            }
        }

        byte[] dots2 = makeVideoFrame(1, 1, "2x4", 5);
        feed(s, encodeLumaAction("f", 60, 1, 1, "2x4", dots2, true, 16));
        v.onScreenUpdated();
        TerminalImage afterKeep = findNativeImage(emu.getRenderFrame(), TerminalImage.LAYOUT_DOTS_2X4, 1, 1, dots2);
        check(afterKeep != null && afterKeep.bgScale == 26 && afterKeep.dotRadiusPct == 42,
            "a=f without b/d preserves bgScale=26 and dotRadiusPct=42");

        feed(s, "\033_Lv=1,a=f,i=60,c=1,r=1,l=2x4,n=0,t=24,m=0,b=0,d=24;" + dotsB64 + "\033\\");
        v.onScreenUpdated();
        TerminalImage afterUpdate = findNativeImage(emu.getRenderFrame(), TerminalImage.LAYOUT_DOTS_2X4, 1, 1, dots);
        check(afterUpdate != null && afterUpdate.bgScale == 0 && afterUpdate.dotRadiusPct == 24,
            "a=f with b=0,d=24 updates bgScale=0 and dotRadiusPct=24");
        byte[] transZero = drawRgba(v, vw, vh, 0);
        assertPixel(transZero, vw, 0, topInset, 0, "b=0 keeps gap corner transparent");
        byte[] soft24 = drawRgba(v, vw, vh, BG_DARK);
        int exactDotPx24 = 0;
        for (int y = topInset; y < topInset + 10; y++) {
            for (int x = 0; x < 10; x++) {
                if (pixel(soft24, vw, x, y) == wantDot0) exactDotPx24++;
            }
        }
        check(exactDotPx42 > exactDotPx24, "d=42 dot covers more full-RGB pixels than d=24 (" + exactDotPx42 + " > " + exactDotPx24 + ")");

        feed(s, "\033_Lv=1,a=f,i=60,c=1,r=1,l=2x4,n=0,t=24,m=0,h=40,e=3;" + dotsB64 + "\033\\");
        feed(s, encodeLumaAction("f", 60, 1, 1, "2x4", dots2, true, 16));
        TerminalImage styled = findNativeImage(emu.getRenderFrame(), TerminalImage.LAYOUT_DOTS_2X4, 1, 1, dots2);
        check(styled != null && styled.hdrPeak == 40 && styled.effects == 3
            && styled.bgScale == 0 && styled.dotRadiusPct == 24,
            "a=f h=40,e=3 updates HDR peak and effects, and the next plain a=f keeps them");
        feed(s, "\033_Lv=1,a=f,i=60,c=1,r=1,l=2x4,n=0,t=24,m=0,h=0,e=0;" + dotsB64 + "\033\\");
        TerminalImage plain = findNativeImage(emu.getRenderFrame(), TerminalImage.LAYOUT_DOTS_2X4, 1, 1, dots);
        check(plain != null && plain.hdrPeak == 0 && plain.effects == 0, "a=f h=0,e=0 clears HDR peak and effects");

        byte[] strip = make8SymbolStrip();
        String stripB64 = enc.encodeToString(strip);
        feed(s, "\033[3;1H\033_Lv=1,a=t,i=61,c=4,r=1,l=1x2,n=0,t=32,m=0,b=32;" + stripB64 + "\033\\");
        v.onScreenUpdated();
        TerminalImage symImg = findNativeImage(emu.getRenderFrame(), TerminalImage.LAYOUT_SYMBOLS_1X2, 4, 1, strip);
        check(symImg != null && symImg.bgScale == 32 && symImg.dotRadiusPct == 0,
            "1x2 a=t b=32 sets bgScale=32");
        int symY = topInset + 2 * v.mRenderer.mFontLineSpacing;
        int symX = Math.round(v.mRenderer.mFontWidth);
        int s1 = EIGHT_SYM_COLORS[1];
        int wantSymAmbient = 0xff000000
            | (((((s1 >>> 16) & 0xff) * 32) >>> 8) << 16)
            | (((((s1 >>> 8) & 0xff) * 32) >>> 8) << 8)
            | (((s1 & 0xff) * 32) >>> 8);
        byte[] symTrans = drawRgba(v, vw, vh, 0);
        assertPixel(symTrans, vw, symX, symY, wantSymAmbient, "1x2 b=32 subcell corner ambient backlight");

        int countBefore = emu.getRenderFrame().images.size();
        String b12 = enc.encodeToString(new byte[12]);
        ViewViewportCheck.clickReplies(s);
        feed(s, "\033_Lv=1,a=t,i=62,c=1,r=1,l=2x4,n=0,t=24,m=0,b=65;" + dotsB64 + "\033\\");
        feed(s, "\033_Lv=1,a=t,i=63,c=1,r=1,l=2x4,n=0,t=24,m=0,d=19;" + dotsB64 + "\033\\");
        feed(s, "\033_Lv=1,a=t,i=64,c=1,r=1,l=2x4,n=0,t=24,m=0,d=51;" + dotsB64 + "\033\\");
        feed(s, "\033_Lv=1,a=t,i=65,c=1,r=1,l=2x4,n=0,t=24,m=1;" + b12 + "\033\\"
            + "\033_Lv=1,a=t,i=65,n=1,b=10,m=0;" + b12 + "\033\\");
        for (String field : new String[]{"h=11", "h=81", "h=", "e=16", "e=x", "h=40,h=40", "e=1,e=1"}) {
            feed(s, "\033_Lv=1,a=t,i=66,c=1,r=1,l=2x4,n=0,t=24,m=0," + field + ";" + dotsB64 + "\033\\");
        }
        feed(s, "\033_Lv=1,a=t,i=67,c=1,r=1,l=2x4,n=0,t=24,m=1;" + b12 + "\033\\"
            + "\033_Lv=1,a=t,i=67,n=1,h=40,m=0;" + b12 + "\033\\");
        feed(s, "\033_Lv=1,a=q,h=40\033\\\033_Lv=1,a=q,e=1\033\\");
        feed(s, "\033_Lv=1,a=q,b=10\033\\");
        feed(s, "\033_Lv=1,a=c,i=60,d=30\033\\");
        check(ViewViewportCheck.clickReplies(s).isEmpty() && emu.getRenderFrame().images.size() == countBefore,
            "invalid b/d/h/e values and forbidden actions are rejected cleanly");
        feed(s, "\033_Lv=1,a=t,i=68,c=1,r=1,l=2x4,n=0,t=24,m=0,d=50;" + dotsB64 + "\033\\");
        boolean foundSeamless = false;
        for (TerminalImage im : emu.getRenderFrame().images) {
            if (im.dotRadiusPct == 50) { foundSeamless = true; break; }
        }
        check(foundSeamless, "d=50 seamless dot radius accepted cleanly");
        s.disposeEmulator();
    }

    static void verifyMalformedFrames() {
        TerminalSession s = ViewViewportCheck.session(true);
        GhosttyTerminalEmulator emu = core(s);
        byte[] dots = makeVideoFrame(1, 1, "2x4", 3);
        byte[] symbols = makeVideoFrame(1, 1, "1x2", 3);
        feed(s, encodeLumaApc(1, 1, 1, "2x4", dots, 3072)
            + encodeLumaApc(2, 1, 1, "1x2", symbols, 3072));
        TerminalRenderFrame initial = emu.getRenderFrame();
        feed(s, "\033_Ga=f,I=1,f=32,s=1,v=1,q=2;AAAAAA==\033\\\033_Ga=d,d=n,I=1,q=2\033\\");
        check(findNativeImage(emu.getRenderFrame(), TerminalImage.LAYOUT_DOTS_2X4, 1, 1, dots) != null,
            "Kitty I=1 frame and delete leave Luma slot 1 untouched");
        long dotsGeneration = findNativeImage(initial, TerminalImage.LAYOUT_DOTS_2X4, 1, 1, dots).generation;
        long symbolsGeneration = findNativeImage(initial, TerminalImage.LAYOUT_SYMBOLS_1X2, 1, 1, symbols).generation;
        int cursorRow = emu.getCursorRow();
        int cursorCol = emu.getCursorCol();
        int history = emu.getViewportHistoryRows();
        long imageBytes = GhosttyNative.memoryUsage(emu.adapter().handle())[4];
        byte[] compressed = deflate(dots);
        byte[] truncated = Arrays.copyOf(compressed, compressed.length - 2);
        byte[] trailing = Arrays.copyOf(compressed, compressed.length + 1);
        byte[] badSymbols = symbols.clone();
        badSymbols[0] = 9;
        String[] invalid = {
            encodeLumaAction("f", 99, 1, 1, "2x4", dots, false, 7),
            encodeLumaAction("f", 1, 2, 1, "2x4", makeVideoFrame(2, 1, "2x4", 4), true, 7),
            encodeLumaAction("f", 1, 1, 1, "1x2", symbols, false, 7),
            encodeLumaPayload("f", 1, 1, 1, "2x4", dots.length, truncated, true, 7),
            encodeLumaPayload("f", 1, 1, 1, "2x4", dots.length, deflate(new byte[12]), true, 7),
            encodeLumaPayload("f", 1, 1, 1, "2x4", dots.length, deflate(new byte[48]), true, 7),
            encodeLumaPayload("f", 1, 1, 1, "2x4", dots.length, trailing, true, 7),
            encodeLumaAction("f", 2, 1, 1, "1x2", badSymbols, true, 7)
        };
        for (String stream : invalid) feed(s, stream);
        feed(s, "VIDEO_ALIVE_OK");
        TerminalRenderFrame result = emu.getRenderFrame();
        TerminalImage dotsResult = findNativeImage(result, TerminalImage.LAYOUT_DOTS_2X4, 1, 1, dots);
        TerminalImage symbolsResult = findNativeImage(result, TerminalImage.LAYOUT_SYMBOLS_1X2, 1, 1, symbols);
        check(dotsResult != null && symbolsResult != null
            && dotsResult.generation == dotsGeneration && symbolsResult.generation == symbolsGeneration,
            "unknown slots, geometry mismatches, bad zlib lengths, trailing data and sym_id=9 are dropped");
        check(emu.getViewportText(0).contains("VIDEO_ALIVE_OK")
            && emu.getCursorRow() == cursorRow && emu.getCursorCol() == cursorCol + "VIDEO_ALIVE_OK".length()
            && emu.getViewportHistoryRows() == history,
            "malformed a=f never moves placement cursor and following shell text remains alive");
        check(GhosttyNative.memoryUsage(emu.adapter().handle())[4] == imageBytes,
            "malformed frame payloads do not leak image bytes");
        s.disposeEmulator();
    }

    static void verifyGhostsnpReconnect(String fixtureDir) throws Exception {
        Path snapPath = Path.of(fixtureDir, "rgbdots-snap2.ghostsnp");
        if (!Files.isRegularFile(snapPath)) {
            throw new AssertionError("Missing VTD ghostsnp fixture: " + snapPath);
        }
        byte[] snapBytes = Files.readAllBytes(snapPath);
        byte[] want2x4 = Files.readAllBytes(Path.of(fixtureDir, "want-2x4.bin"));
        byte[] want1x2 = Files.readAllBytes(Path.of(fixtureDir, "want-1x2.bin"));
        byte[] wantTall = Files.readAllBytes(Path.of(fixtureDir, "want-tall.bin"));
        byte[] wantVideo = Files.readAllBytes(Path.of(fixtureDir, "want-video.bin"));
        byte[] wantVideoNext = Files.readAllBytes(Path.of(fixtureDir, "want-video-next.bin"));
        check(snapBytes.length > 0, "loaded real luma-vtd reconnect GHOSTSNP (" + snapBytes.length + " bytes)");

        int vw = 640, vh = 400;
        TerminalSession s = ViewViewportCheck.session(true);
        TerminalView v = makeSizedView(s, 32, vw, vh);
        GhosttyTerminalEmulator emu = core(s);
        long pipe = GhosttyNative.snapStreamCreate();
        check(pipe != 0, "snapStreamCreate succeeded");
        int pushFlags = GhosttyNative.snapStreamPush(pipe, snapBytes, 0, snapBytes.length);
        check(pushFlags >= 0, "snapStreamPush flags=" + pushFlags + " hasNext=" + GhosttyNative.snapStreamHasNextStep(pipe));

        AtomicBoolean completed = new AtomicBoolean();
        AtomicBoolean dropped = new AtomicBoolean();
        AtomicBoolean decodeErr = new AtomicBoolean();
        boolean ok = emu.applyServerSnapshotReady(
            pipe, 80, 24, 8, 15, 0,
            () -> dropped.set(true),
            () -> completed.set(true),
            () -> decodeErr.set(true),
            () -> GhosttyNative.snapStreamRelease(pipe)
        );
        check(ok, "applyServerSnapshotReady accepted real luma-vtd RGB dots snapshot (hasNext=" + GhosttyNative.snapStreamHasNextStep(pipe) + ")");

        Method stepMethod = GhosttyTerminalEmulator.class.getDeclaredMethod("stepSnapshotHydration");
        stepMethod.setAccessible(true);
        int guard = 0;
        while (emu.isHydratingHistory() && !completed.get() && !dropped.get() && !decodeErr.get() && guard++ < 5000) {
            stepMethod.invoke(emu);
        }
        check(completed.get() && !dropped.get() && !decodeErr.get(),
            "GHOSTSNP hydration completed=" + completed.get() + " dropped=" + dropped.get()
                + " decodeErr=" + decodeErr.get() + " hydrating=" + emu.isHydratingHistory()
                + " guard=" + guard);

        v.onScreenUpdated();
        String bottomText = emu.getViewportText(0);
        check(bottomText.contains("PROMPT_VTD_OK"), "GHOSTSNP bottom viewport preserves PROMPT_VTD_OK");

        byte[] wantInk = Files.readAllBytes(Path.of(fixtureDir, "want-ink.bin"));
        boolean inkRestored = false;
        for (int row = 0; row < 24; row++) inkRestored |= BrailleInkCheck.painted(s, row, 29, 16, wantInk, 16, 0);
        check(inkRestored && bottomText.contains("\u28ff".repeat(16)), "GHOSTSNP reconnect restores colored braille dots");

        int hist = emu.getViewportHistoryRows();
        check(hist == 40, "GHOSTSNP preserved exact scrollback history rows=" + hist);

        boolean found2x4 = false, found1x2 = false, foundTall = false, foundVideo = false;
        int topRow2x4 = 0, topRow1x2 = 0;
        for (int top = 0; ; top -= 10) {
            int clamped = Math.max(-hist, top);
            v.setTopRow(clamped);
            v.onScreenUpdated();
            for (TerminalImage img : emu.getRenderFrame().images) {
                if (img.layout == TerminalImage.LAYOUT_DOTS_2X4 && img.gridCols == 1 && img.gridRows == 1
                        && Arrays.equals(img.readDotData(), want2x4)) {
                    found2x4 = true;
                    topRow2x4 = clamped;
                }
                if (img.layout == TerminalImage.LAYOUT_SYMBOLS_1X2 && img.gridCols == 4 && img.gridRows == 1
                        && Arrays.equals(img.readDotData(), want1x2)) {
                    found1x2 = true;
                    topRow1x2 = clamped;
                }
                if (img.layout == TerminalImage.LAYOUT_DOTS_2X4 && img.gridCols == 56 && img.gridRows == 60
                        && Arrays.equals(img.readDotData(), wantTall)) {
                    foundTall = true;
                }
                if (img.layout == TerminalImage.LAYOUT_DOTS_2X4 && img.gridCols == 1 && img.gridRows == 1
                        && Arrays.equals(img.readDotData(), wantVideo)) {
                    check(img.bgScale == 26 && img.dotRadiusPct == 42 && img.hdrPeak == 40 && img.effects == 15,
                        "GHOSTSNP reconnect restored bgScale=26 dotRadiusPct=42 hdrPeak=40 effects=15 on dynamic video slot");
                    foundVideo = true;
                }
            }
            if (clamped == -hist) break;
        }
        check(found2x4, "GHOSTSNP reconnect restored 2x4 8-color single cell losslessly");
        check(found1x2, "GHOSTSNP reconnect restored 1x2 8-symbol strip (sym_id 0..7 + RGB) losslessly");
        check(foundTall, "GHOSTSNP reconnect restored 56x60 tall 2x4 image losslessly");
        check(foundVideo, "GHOSTSNP attachGen=2 restores dynamic frame 10 instead of frame 1");

        feed(s, encodeLumaAction("f", 1, 1, 1, "2x4", wantVideoNext, false, 7));
        v.setTopRow(-hist);
        v.onScreenUpdated();
        check(findNativeImage(emu.getRenderFrame(), TerminalImage.LAYOUT_DOTS_2X4, 1, 1, want2x4) != null,
            "GHOSTSNP does not resurrect evicted slot 1 from history");
        feed(s, encodeLumaAction("f", 9, 1, 1, "2x4", wantVideoNext, true, 7));
        boolean foundNext = false;
        for (int top = 0; ; top -= 10) {
            int clamped = Math.max(-hist, top);
            v.setTopRow(clamped);
            v.onScreenUpdated();
            TerminalImage nextImg = findNativeImage(emu.getRenderFrame(), TerminalImage.LAYOUT_DOTS_2X4, 1, 1, wantVideoNext);
            if (nextImg != null) {
                check(nextImg.bgScale == 26 && nextImg.dotRadiusPct == 42 && nextImg.hdrPeak == 40 && nextImg.effects == 15,
                    "a=f after GHOSTSNP restore preserves restored bgScale=26 dotRadiusPct=42 hdrPeak=40 effects=15");
                foundNext = true;
                break;
            }
            if (clamped == -hist) break;
        }
        check(foundNext && emu.getViewportHistoryRows() == hist,
            "snapshot-restored slot metadata accepts frame 11 without new history");

        v.setTopRow(-hist);
        v.onScreenUpdated();
        int topInset = v.mRenderer.mFontLineSpacingAndAscent;
        float cellW = v.mRenderer.mFontWidth;
        int cellH = v.mRenderer.mFontLineSpacing;
        GhosttyNative.applyAppearance(emu.adapter().handle(), FG_DARK, BG_DARK);
        byte[] softRestored = drawRgba(v, vw, vh, BG_DARK);
        byte[] gpuRestored = hardwareRgba(v, vw, vh, BG_DARK);
        for (TerminalImage img : emu.getRenderFrame().images) {
            if (img.layout == TerminalImage.LAYOUT_DOTS_2X4 && img.gridCols == 1 && img.gridRows == 1 && img.cells.top >= 0) {
                int ox = Math.round(img.cells.left * cellW);
                int oy = topInset + Math.round(img.cells.top * cellH);
                for (int dy = 0; dy < 4; dy++) {
                    for (int dx = 0; dx < 2; dx++) {
                        int cx = ox + (int) Math.floor((dx == 0 ? 0.25f : 0.75f) * cellW);
                        int cy = oy + (int) Math.floor(((2 * dy + 1) / 8.0f) * cellH);
                        int want = 0xff000000 | EIGHT_DOT_COLORS[dy * 2 + dx];
                        assertPixel(softRestored, vw, cx, cy, want, "GHOSTSNP restored soft 2x4 dot");
                        assertPixel(gpuRestored, vw, cx, cy, want, "GHOSTSNP restored gpu 2x4 dot");
                    }
                }
            }
            if (img.layout == TerminalImage.LAYOUT_SYMBOLS_1X2 && img.gridCols == 4 && img.gridRows == 1 && img.cells.top >= 0) {
                int ox = Math.round(img.cells.left * cellW);
                int oy = topInset + Math.round(img.cells.top * cellH);
                int subH = cellH / 2;
                int cw = Math.round(cellW);
                for (int sy = 0; sy < 2; sy++) {
                    for (int sx = 0; sx < 4; sx++) {
                        int symId = sy * 4 + sx;
                        int cx = ox + sx * cw + cw / 2;
                        int cy = oy + sy * subH + subH / 2;
                        int want = symId == 0 ? BG_DARK : (0xff000000 | EIGHT_SYM_COLORS[symId]);
                        assertPixel(softRestored, vw, cx, cy, want, "GHOSTSNP restored soft 1x2 sym=" + symId);
                        assertPixel(gpuRestored, vw, cx, cy, want, "GHOSTSNP restored gpu 1x2 sym=" + symId);
                    }
                }
            }
        }
        check(true, "GHOSTSNP restored 2x4 and 1x2 blocks render with exact pixels on soft+GPU (top2x4=" + topRow2x4 + " top1x2=" + topRow1x2 + ")");
        s.disposeEmulator();
    }

    static void verifyMalformedAndLruEviction() {
        TerminalSession s = ViewViewportCheck.session(true);
        GhosttyTerminalEmulator emu = core(s);
        long h = emu.adapter().handle();
        Base64.Encoder enc = Base64.getEncoder();
        String b12 = enc.encodeToString(new byte[12]);

        String[][] badCases = {
            {"truncated", "\033_Lv=1,a=t,i=100,c=1,r=1,l=2x4,n=0,t=24,m=1;" + b12 + "\033\\"},
            {"out-of-order", "\033_Lv=1,a=t,i=101,c=1,r=1,l=2x4,n=0,t=24,m=1;" + b12 + "\033\\"
                + "\033_Lv=1,a=t,i=101,n=2,m=0;" + b12 + "\033\\"},
            {"mul-overflow", "\033_Lv=1,a=t,i=102,c=65535,r=65535,l=2x4,n=0,t=24,m=0;" + enc.encodeToString(new byte[24]) + "\033\\"},
            {"total-mismatch", "\033_Lv=1,a=t,i=103,c=1,r=1,l=2x4,n=0,t=99,m=0;" + enc.encodeToString(new byte[24]) + "\033\\"},
            {"decoded-mismatch", "\033_Lv=1,a=t,i=104,c=1,r=1,l=2x4,n=0,t=24,m=0;" + b12 + "\033\\"},
            {"over-4mb", "\033_Lv=1,a=t,i=105,c=500,r=400,l=2x4,n=0,t=4800000,m=0;" + b12 + "\033\\"},
            {"forbidden-key", "\033_Lv=1,a=t,i=106,c=1,r=1,l=2x4,n=0,t=24,m=0,f=/etc/passwd;" + enc.encodeToString(new byte[24]) + "\033\\"},
            {"bad-sym-id", "\033_Lv=1,a=t,i=107,c=1,r=1,l=1x2,n=0,t=8,m=0;"
                + enc.encodeToString(new byte[]{8, 10, 20, 30, 1, 40, 50, 60}) + "\033\\"},
            {"cancel-mid", "\033_Lv=1,a=t,i=108,c=1,r=1,l=2x4,n=0,t=24,m=1;" + b12 + "\033\\\033_Lv=1,a=c,i=108\033\\"
                + "\033_Lv=1,a=t,i=108,n=1,m=0;" + b12 + "\033\\"},
            {"ris-mid", "\033_Lv=1,a=t,i=109,c=1,r=1,l=2x4,n=0,t=24,m=1;" + b12 + "\033\\\033c"
                + "\033_Lv=1,a=t,i=109,n=1,m=0;" + b12 + "\033\\"}
        };

        for (String[] tc : badCases) {
            feed(s, "\033c" + tc[1] + "SHELL_ALIVE_" + tc[0] + "\r\n");
            TerminalRenderFrame rf = emu.getRenderFrame();
            String txt = emu.getViewportText(0);
            check(rf.images.isEmpty() && txt.contains("SHELL_ALIVE_" + tc[0]),
                "adversarial case rejected without swallowing shell text: " + tc[0]);
        }

        feed(s, "\033c");
        int bigCols = 400, bigRows = 340;
        byte[] bigRaw = new byte[bigCols * bigRows * 24];
        long memStart = GhosttyNative.memoryUsage(h)[4];
        long peakBytes = 0;
        for (int idx = 1; idx <= 20; idx++) {
            Arrays.fill(bigRaw, 0, 24, (byte) idx);
            feed(s, encodeLumaApc(200 + idx, bigCols, bigRows, "2x4", bigRaw, 32768));
            long cur = GhosttyNative.memoryUsage(h)[4];
            if (cur > peakBytes) peakBytes = cur;
        }
        feed(s, "AFTER_LRU_OK\r\n");
        long memAfterLru = GhosttyNative.memoryUsage(h)[4];
        TerminalRenderFrame lruFrame = emu.getRenderFrame();
        check(memAfterLru <= 48L * 1024L * 1024L && memAfterLru > 0 && peakBytes <= 48L * 1024L * 1024L,
            "62.2 MiB burst bounded by 48 MiB LRU (start=" + memStart + " peak=" + peakBytes + " after=" + memAfterLru + ")");
        check(emu.getViewportText(0).contains("AFTER_LRU_OK") && !lruFrame.images.isEmpty(),
            "newest image and shell output intact after 48 MiB LRU eviction");

        feed(s, "\033c");
        emu.getRenderFrame();
        long memAfterRis = GhosttyNative.memoryUsage(h)[4];
        check(memAfterRis == 0, "RIS releases all image memory (afterRis=" + memAfterRis + ")");
        s.disposeEmulator();
    }

    interface FrameStep {
        void prepare(int frame);
    }

    static long renderThreadCpuNanos() {
        long total = 0;
        File[] tasks = new File("/proc/self/task").listFiles();
        if (tasks == null) return 0;
        for (File task : tasks) {
            try {
                String name = new String(Files.readAllBytes(new File(task, "comm").toPath()), StandardCharsets.UTF_8).trim();
                if (!name.equals("RenderThread")) continue;
                String stat = new String(Files.readAllBytes(new File(task, "schedstat").toPath()), StandardCharsets.UTF_8);
                total += Long.parseLong(stat.substring(0, stat.indexOf(' ')));
            } catch (IOException ignored) {
                continue;
            }
        }
        return total;
    }

    static long[] benchGpuScroll(TerminalView view, int vw, int vh, int bgArgb, int baseTop, int warmup, int frames) {
        return benchGpuFrames("scroll", view, vw, vh, bgArgb, warmup, frames,
            i -> view.setTopRow(baseTop - Math.abs((i + warmup) % 80 - 40)));
    }

    static long[] benchGpuFrames(String label, TerminalView view, int vw, int vh, int bgArgb, int warmup, int frames,
                                 FrameStep step) {
        long[] timings = new long[frames];
        long[] prepare = new long[frames];
        long[] record = new long[frames];
        long[] present = new long[frames];
        long renderCpuStart = 0;
        int retries = 0;
        try (ImageReader reader = ImageReader.newInstance(vw, vh, PixelFormat.RGBA_8888, 3,
                HardwareBuffer.USAGE_GPU_SAMPLED_IMAGE | HardwareBuffer.USAGE_GPU_COLOR_OUTPUT
                    | HardwareBuffer.USAGE_CPU_READ_OFTEN)) {
            HardwareRenderer renderer = new HardwareRenderer();
            RenderNode node = new RenderNode("rgb-bench-gpu");
            try {
                node.setPosition(0, 0, vw, vh);
                renderer.setSurface(reader.getSurface());
                renderer.setOpaque(true);
                renderer.setContentRoot(node);
                long vsync = System.nanoTime();
                for (int i = -warmup; i < frames; i++) {
                    if (i == 0) renderCpuStart = renderThreadCpuNanos();
                    long t0 = System.nanoTime();
                    step.prepare(i);
                    long t1 = System.nanoTime();
                    RecordingCanvas canvas = node.beginRecording(vw, vh);
                    canvas.drawColor(bgArgb);
                    view.draw(canvas);
                    node.endRecording();
                    long t2 = System.nanoTime();
                    vsync = Math.max(System.nanoTime(), vsync + 2_100_000L);
                    int status = renderer.createRenderRequest().setVsyncTime(vsync).setWaitForPresent(true).syncAndDraw();
                    boolean dropped = (status & HardwareRenderer.SYNC_FRAME_DROPPED) != 0;
                    Image img = null;
                    long deadline = System.nanoTime() + 100_000_000L;
                    while (!dropped && img == null && System.nanoTime() < deadline) img = reader.acquireLatestImage();
                    if (img == null) {
                        android.os.SystemClock.sleep(4);
                        i--;
                        retries++;
                        if (retries > frames) throw new AssertionError("GPU benchmark stopped presenting frames");
                        continue;
                    }
                    img.getPlanes();
                    img.close();
                    if (i < 0) continue;
                    long t3 = System.nanoTime();
                    timings[i] = t3 - t0;
                    prepare[i] = t1 - t0;
                    record[i] = t2 - t1;
                    present[i] = t3 - t2;
                }
                long renderCpu = (renderThreadCpuNanos() - renderCpuStart) / frames;
                Arrays.sort(prepare);
                Arrays.sort(record);
                Arrays.sort(present);
                System.out.println(String.format(Locale.ROOT,
                    "BENCH SPLIT %s prepareMedMs=%.3f recordMedMs=%.3f presentMedMs=%.3f presentP95Ms=%.3f renderThreadCpuMs=%.3f droppedRetries=%d",
                    label, prepare[frames / 2] / 1e6, record[frames / 2] / 1e6, present[frames / 2] / 1e6,
                    present[frames * 95 / 100] / 1e6, renderCpu / 1e6, retries));
            } finally {
                renderer.destroy();
                node.discardDisplayList();
            }
        }
        Arrays.sort(timings);
        return timings;
    }

    static long[] benchSoftScroll(TerminalView view, int vw, int vh, int bgArgb, int baseTop, int warmup, int frames) {
        long[] timings = new long[frames];
        Bitmap bm = Bitmap.createBitmap(vw, vh, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(bm);
        for (int i = -warmup; i < frames; i++) {
            int row = baseTop - Math.abs((i + warmup) % 80 - 40);
            long t0 = System.nanoTime();
            view.setTopRow(row);
            canvas.drawColor(bgArgb);
            view.draw(canvas);
            if (i >= 0) timings[i] = System.nanoTime() - t0;
        }
        bm.recycle();
        Arrays.sort(timings);
        return timings;
    }

    static String colorBrailleFrame(int cols, int rows, int frame) {
        StringBuilder text = new StringBuilder("\033[H");
        for (int r = 0; r < rows; r++) {
            for (int c = 0; c < cols; c++) {
                int red = (r * 19 + frame * 31 + 40) & 0xff;
                int green = (c * 3 + r * 13 + frame * 17) & 0xff;
                int blue = (c * 7 + r * 5 + frame * 23 + 30) & 0xff;
                text.append("\033[38;2;").append(red).append(';').append(green).append(';').append(blue).append('m')
                    .append((char) (0x2800 + (((c * 37 + r * 91 + frame * 53) & 0xff) | 0x11)));
            }
            if (r + 1 < rows) text.append("\r\n");
        }
        return text.append("\033[0m").toString();
    }

    static void verifyPerformanceBenchmarks() throws Exception {
        int cols = 159, imgRows = 84;
        int cellH = 15;
        int topInset = cellH - Math.round(cellH * 0.8f);
        int vw = (int) Math.ceil(cols * 7.5f) + 2;
        int vh = topInset + 40 * cellH + 1;

        StringBuilder tailText = new StringBuilder();
        for (int i = 0; i < 200; i++) {
            tailText.append(String.format(Locale.ROOT, "SCROLL_TEXT_%03d alpha beta 0123456789 中文对齐\r\n", i));
        }

        byte[] nativeRaw = makeTall2x4Pattern(cols, imgRows);
        String nativeStream = encodeLumaApc(500, cols, imgRows, "2x4", nativeRaw, 3072);

        TerminalSession sNat = ViewViewportCheck.session(true);
        TerminalView vNat = makeSizedView(sNat, 12, vw, vh);
        GhosttyNative.applyAppearance(core(sNat).adapter().handle(), FG_DARK, BG_DARK);
        feed(sNat, "\033[?25l");
        long t0 = System.nanoTime();
        feed(sNat, nativeStream);
        vNat.onScreenUpdated();
        long tParsed = System.nanoTime();
        drawRgba(vNat, vw, vh, BG_DARK);
        long tFirstSoft = System.nanoTime();
        hardwareRgba(vNat, vw, vh, BG_DARK);
        long tFirstGpu = System.nanoTime();
        feed(sNat, tailText.toString());
        vNat.onScreenUpdated();
        int natBase = -Math.min(core(sNat).getViewportHistoryRows() - 40, 210);
        long[] natSoft = benchSoftScroll(vNat, vw, vh, BG_DARK, natBase, 50, 150);
        long[] natGpu = benchGpuScroll(vNat, vw, vh, BG_DARK, natBase, 50, 150);

        Field dotsField = TerminalRenderer.class.getDeclaredField("mRgbDotsRenderer");
        dotsField.setAccessible(true);
        LumaRgbDotsRenderer dotsRenderer = (LumaRgbDotsRenderer) dotsField.get(vNat.mRenderer);
        int bandCacheBytes = dotsRenderer.cachedBandBytes();
        long nativeImgBytes = GhosttyNative.memoryUsage(core(sNat).adapter().handle())[4];

        StringBuilder ansiBuilder = new StringBuilder();
        for (int r = 0; r < imgRows; r++) {
            for (int c = 0; c < cols; c++) {
                int rr = (r * 19 + 40) & 0xff;
                int gg = (255 - ((r * 13) & 0xff));
                int bb = (c * 7 + r * 5 + 30) & 0xff;
                ansiBuilder.append("\033[38;2;").append(rr).append(';').append(gg).append(';').append(bb).append("m⣿");
            }
            ansiBuilder.append("\033[0m\r\n");
        }
        String ansiStream = ansiBuilder.toString();

        TerminalSession sAnsi = ViewViewportCheck.session(true);
        TerminalView vAnsi = makeSizedView(sAnsi, 12, vw, vh);
        GhosttyNative.applyAppearance(core(sAnsi).adapter().handle(), FG_DARK, BG_DARK);
        feed(sAnsi, "\033[?25l");
        long a0 = System.nanoTime();
        feed(sAnsi, ansiStream);
        vAnsi.onScreenUpdated();
        long aParsed = System.nanoTime();
        drawRgba(vAnsi, vw, vh, BG_DARK);
        long aFirstSoft = System.nanoTime();
        hardwareRgba(vAnsi, vw, vh, BG_DARK);
        long aFirstGpu = System.nanoTime();
        feed(sAnsi, tailText.toString());
        vAnsi.onScreenUpdated();
        int ansiBase = -Math.min(core(sAnsi).getViewportHistoryRows() - 40, 210);
        long[] ansiSoft = benchSoftScroll(vAnsi, vw, vh, BG_DARK, ansiBase, 50, 150);
        long[] ansiGpu = benchGpuScroll(vAnsi, vw, vh, BG_DARK, ansiBase, 50, 150);

        System.out.println(String.format(Locale.ROOT,
            "BENCH NATIVE_2X4_159x84 feedMs=%.2f firstSoftMs=%.2f firstGpuMs=%.2f softScrollMedMs=%.3f softScrollP95Ms=%.3f gpuScrollMedMs=%.3f gpuScrollP95Ms=%.3f bandCacheKB=%d imgBytes=%d",
            (tParsed - t0) / 1e6, (tFirstSoft - tParsed) / 1e6, (tFirstGpu - tFirstSoft) / 1e6,
            natSoft[75] / 1e6, natSoft[142] / 1e6, natGpu[75] / 1e6, natGpu[142] / 1e6,
            bandCacheBytes / 1024, nativeImgBytes));
        System.out.println(String.format(Locale.ROOT,
            "BENCH ANSI_BRAILLE_159x84 feedMs=%.2f firstSoftMs=%.2f firstGpuMs=%.2f softScrollMedMs=%.3f softScrollP95Ms=%.3f gpuScrollMedMs=%.3f gpuScrollP95Ms=%.3f",
            (aParsed - a0) / 1e6, (aFirstSoft - aParsed) / 1e6, (aFirstGpu - aFirstSoft) / 1e6,
            ansiSoft[75] / 1e6, ansiSoft[142] / 1e6, ansiGpu[75] / 1e6, ansiGpu[142] / 1e6));

        byte[][] brailleFrames = new byte[8][];
        for (int i = 0; i < brailleFrames.length; i++) {
            brailleFrames[i] = colorBrailleFrame(cols, 40, i).getBytes(StandardCharsets.UTF_8);
        }
        feed(sAnsi, "\033[2J");
        vAnsi.setTopRow(0);
        long[] play = benchGpuFrames("play", vAnsi, vw, vh, BG_DARK, 30, 150, i -> {
            byte[] packet = brailleFrames[(i + 30) % brailleFrames.length];
            sAnsi.getEmulator().append(packet, packet.length);
            vAnsi.onScreenUpdated();
        });
        System.out.println(String.format(Locale.ROOT, "BENCH ANSI_BRAILLE_PLAY_159x40 packetKB=%d totalMedMs=%.3f totalP95Ms=%.3f",
            brailleFrames[0].length / 1024, play[75] / 1e6, play[142] / 1e6));

        check(bandCacheBytes <= 16 * 1024 * 1024, "band cache stays within 16 MiB budget");
        sNat.disposeEmulator();
        sAnsi.disposeEmulator();
    }

    public static void main(String[] args) {
        try {
            Looper.prepareMainLooper();
            Typeface.class.getDeclaredMethod("loadPreinstalledSystemFontMap").invoke(null);
            AssetManager assets = AssetManager.class.getDeclaredConstructor().newInstance();
            AssetManager.class.getMethod("addAssetPath", String.class).invoke(assets, args[1]);
            BundledTerminalFonts.initialize(assets);
            GhosttyTerminalEmulator.loadLibrary(args[0]);
            ViewViewportCheck.context = ViewViewportCheck.headlessContext(args[3]);

            verifyCapabilityProbe();
            LumaIoCheck.verifyMediaResume(args[4]);
            verifySingleCell2x4AndPlainText();
            verify1x2Symbols();
            verifyMultiWidthHistoryAndResize();
            verifyDynamicFrameUpdates();
            verifyNoCursorMoveCenteredPlacement();
            verifyAmbientBacklightAndRadius();
            DotShaderCheck.run(args[2]);
            BrailleDotCheck.run();
            BrailleInkCheck.run();
            verifyLandscapeBands();
            verifyDynamicMemoryAndBenchmark();
            verifyMalformedFrames();
            verifyGhostsnpReconnect(args[4]);
            verifyMalformedAndLruEviction();
            verifyPerformanceBenchmarks();
            LumaIoCheck.run();

            System.out.println("RGB DOTS CHECK OK checks=" + checks);
            System.exit(0);
        } catch (Throwable t) {
            t.printStackTrace();
            System.exit(1);
        }
    }
}
