package com.termux.view;

import android.content.pm.ActivityInfo;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.ColorSpace;
import android.graphics.HardwareBufferRenderer;
import android.graphics.HardwareRenderer;
import android.graphics.RecordingCanvas;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.RenderNode;
import android.hardware.HardwareBuffer;
import android.media.Image;
import android.media.ImageReader;
import android.util.Half;

import com.termux.terminal.DotPixels;
import com.termux.terminal.TerminalImage;
import com.termux.terminal.TerminalRenderFrame;
import com.termux.terminal.TerminalSession;

import io.github.modao7067.luma.ghostty.GhosttyTerminalEmulator;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

final class DotShaderCheck {

    private static final float CELL_W = 20f;
    private static final int CELL_H = 40;
    private static final int COLS = 8;
    private static final int ROWS = 4;
    private static final int WIDTH = (int) (COLS * CELL_W);
    private static final int HEIGHT = ROWS * CELL_H;

    private DotShaderCheck() {}

    static final class Target implements AutoCloseable {
        final int width;
        final int height;
        final boolean deep;
        final ColorSpace.Named colorSpace;
        final ImageReader reader;
        final HardwareRenderer renderer = new HardwareRenderer();
        final RenderNode node = new RenderNode("dot-shader-check");
        long vsync = System.nanoTime();

        Target(int width, int height, boolean deep) throws Exception {
            this(width, height, deep ? ColorSpace.Named.EXTENDED_SRGB : ColorSpace.Named.SRGB, deep);
        }

        Target(int width, int height, ColorSpace.Named colorSpace, boolean deep) throws Exception {
            this.width = width;
            this.height = height;
            this.deep = deep;
            this.colorSpace = colorSpace;
            reader = new ImageReader.Builder(width, height).setMaxImages(3)
                .setDefaultHardwareBufferFormat(deep ? HardwareBuffer.RGBA_FP16 : HardwareBuffer.RGBA_8888)
                .setUsage(HardwareBuffer.USAGE_GPU_SAMPLED_IMAGE | HardwareBuffer.USAGE_GPU_COLOR_OUTPUT
                    | HardwareBuffer.USAGE_CPU_READ_OFTEN)
                .build();
            node.setPosition(0, 0, width, height);
            renderer.setSurface(reader.getSurface());
            renderer.setOpaque(false);
            renderer.setContentRoot(node);
        }

        RecordingCanvas begin() {
            return node.beginRecording(width, height);
        }

        Image present() {
            node.endRecording();
            return presentNode(node);
        }

        Image presentNode(RenderNode targetNode) {
            renderer.setContentRoot(targetNode);
            int status = HardwareRenderer.SYNC_FRAME_DROPPED;
            for (int attempt = 0; attempt < 10 && (status & HardwareRenderer.SYNC_FRAME_DROPPED) != 0; attempt++) {
                if (attempt > 0) android.os.SystemClock.sleep(4);
                vsync = Math.max(System.nanoTime(), vsync + 1_000_000L);
                status = renderer.createRenderRequest().setVsyncTime(vsync).setWaitForPresent(true).syncAndDraw();
            }
            long deadline = System.nanoTime() + 500_000_000L;
            Image image = reader.acquireLatestImage();
            while (image == null && System.nanoTime() < deadline) {
                Thread.yield();
                image = reader.acquireLatestImage();
            }
            if (image == null) throw new AssertionError("dot shader frame missing, status " + status);
            renderer.setContentRoot(node);
            return image;
        }

        HardwareBuffer presentDeep(RenderNode targetNode) {
            HardwareBuffer buffer = HardwareBuffer.create(width, height,
                deep ? HardwareBuffer.RGBA_FP16 : HardwareBuffer.RGBA_8888, 1,
                HardwareBuffer.USAGE_GPU_SAMPLED_IMAGE | HardwareBuffer.USAGE_GPU_COLOR_OUTPUT);
            CountDownLatch done = new CountDownLatch(1);
            int[] status = {-1};
            try (HardwareBufferRenderer deepRenderer = new HardwareBufferRenderer(buffer)) {
                deepRenderer.setContentRoot(targetNode);
                deepRenderer.obtainRenderRequest().setColorSpace(ColorSpace.get(colorSpace))
                    .draw(Runnable::run, result -> {
                        result.getFence().awaitForever();
                        status[0] = result.getStatus();
                        done.countDown();
                    });
                if (!done.await(5, TimeUnit.SECONDS) || status[0] != HardwareBufferRenderer.RenderResult.SUCCESS) {
                    throw new AssertionError("wide range frame failed " + status[0]);
                }
            } catch (InterruptedException e) {
                throw new AssertionError(e);
            }
            return buffer;
        }

        float[] read() {
            if (deep) node.endRecording();
            return readNode(node, !deep);
        }

        float[] readRecordedNode(RenderNode targetNode) {
            return readNode(targetNode, !deep);
        }

        private float[] readNode(RenderNode targetNode, boolean useReader) {
            float[] result = new float[width * height * 4];
            Image image = useReader ? (targetNode == node ? present() : presentNode(targetNode)) : null;
            try (HardwareBuffer buffer = useReader ? image.getHardwareBuffer() : presentDeep(targetNode)) {
                Bitmap wrapped = Bitmap.wrapHardwareBuffer(buffer, ColorSpace.get(colorSpace));
                Bitmap copy = wrapped.copy(deep ? Bitmap.Config.RGBA_F16 : Bitmap.Config.ARGB_8888, false);
                ByteBuffer data = ByteBuffer.allocate(copy.getByteCount()).order(ByteOrder.nativeOrder());
                copy.copyPixelsToBuffer(data);
                for (int i = 0; i < result.length; i++) {
                    result[i] = deep ? Half.toFloat(data.getShort(i * 2)) * 255f : data.get(i) & 0xff;
                }
                wrapped.recycle();
                copy.recycle();
            } finally {
                if (image != null) image.close();
            }
            return result;
        }

        @Override
        public void close() {
            renderer.destroy();
            node.discardDisplayList();
            reader.close();
        }
    }

    private static final class FakeWindow {
        final Object token = new Object();
        boolean hdrAvailable = true;
        int colorMode = ActivityInfo.COLOR_MODE_DEFAULT;
        float desiredHeadroom = 0f;
        float ratio = 3.2f;
        Runnable listener;
        int registerCount;
        int unregisterCount;

        LumaHdrWindow.Host host() {
            return new LumaHdrWindow.Host() {
                @Override public Object windowToken() { return token; }
                @Override public boolean isHdrAvailable() { return hdrAvailable; }
                @Override public int getColorMode() { return colorMode; }
                @Override public void setColorMode(int mode) { colorMode = mode; }
                @Override public float getDesiredHdrHeadroom() { return desiredHeadroom; }
                @Override public void setDesiredHdrHeadroom(float headroom) { desiredHeadroom = headroom; }
                @Override public float getHdrSdrRatio() { return ratio; }
                @Override public void registerListener(Runnable l) { listener = l; registerCount++; }
                @Override public void unregisterListener(Runnable l) { if (listener == l) listener = null; unregisterCount++; }
                @Override public void rebindDisplayIfChanged(Runnable l) {}
            };
        }

        void fireRatio(float nextRatio) {
            ratio = nextRatio;
            if (listener != null) listener.run();
        }
    }

    private static TerminalImage image(byte[] data, int cols, int rows, long generation, int bg, int radius, int hdr, int effects) {
        return new TerminalImage(null, new Rect(0, 0, cols * 2, rows * 4), new RectF(0, 0, cols, rows), 0,
            TerminalImage.LAYOUT_DOTS_2X4, 1, generation, cols, rows, data, bg, radius, hdr, effects);
    }

    private static byte[] solid(int cols, int rows, int rgb) {
        byte[] data = new byte[cols * rows * 24];
        for (int p = 0; p < data.length; p += 3) {
            data[p] = (byte) (rgb >>> 16);
            data[p + 1] = (byte) (rgb >>> 8);
            data[p + 2] = (byte) rgb;
        }
        return data;
    }

    private static byte[] noise(int cols, int rows, long seed) {
        byte[] data = new byte[cols * rows * 24];
        new Random(seed).nextBytes(data);
        return data;
    }

    private static void set(byte[] data, int cols, int x, int y, int rgb) {
        int p = (y * cols * 2 + x) * 3;
        data[p] = (byte) (rgb >>> 16);
        data[p + 1] = (byte) (rgb >>> 8);
        data[p + 2] = (byte) rgb;
    }

    private static float[] render(Target target, LumaDotShader shader, TerminalImage image, long time) {
        return render(target, shader, image, CELL_W, CELL_H, time);
    }

    private static float[] render(Target target, LumaDotShader shader, TerminalImage image,
                                  float cellW, int cellH, long time) {
        RecordingCanvas canvas = target.begin();
        canvas.drawColor(Color.TRANSPARENT, android.graphics.PorterDuff.Mode.CLEAR);
        shader.beginPass();
        if (!shader.draw(canvas, image, cellW, cellH, 0f, time)) throw new AssertionError("shader declined image");
        shader.endPass();
        float[] pixels = target.read();
        shader.onFrameCommitted();
        return pixels;
    }

    private static float at(float[] pixels, int width, float x, float y, int channel) {
        return pixels[((int) y * width + (int) x) * 4 + channel];
    }

    private static float srgbToLinear(float c) {
        return c <= 0.04045f ? c / 12.92f : (float) Math.pow((c + 0.055f) / 1.055f, 2.4);
    }

    private static void check(boolean ok, String label) {
        RgbDotsCheck.check(ok, label);
    }

    static void run(String directory) throws Exception {
        saveSample(new File(directory, "dot-shader.png"));
        verifyPayloadDecoding();
        verifyNativePixels();
        verifyHdrWindowController();
        verifyHdrEligibility();
        try (Target target = new Target(WIDTH, HEIGHT, false)) {
            verifyExactCenters(target);
            verifyZeroCopyUpload(target);
            verifyShape(target);
        verifyHalftone(target);
            verifyGlow(target);
            verifyMerging(target);
            verifyFade(target);
            verifySequentialFrames(target);
            verifyBacklogSafety(target);
            verifySeveralImages(target);
        }
        try (Target target = new Target(WIDTH, HEIGHT, ColorSpace.Named.EXTENDED_SRGB, true)) {
            verifyHdr(target);
            verifyRenderNodeHdrPassthrough(target);
        }
        verifyMultiColorspaceConsistency();
        verifyCrossSeamAndSeamless();
        benchmarkParser(129, 36);
        benchmarkParser(258, 72);
        benchmark(129, 36, 9.2f, 18);
        benchmark(258, 72, 9.2f, 18);
    }

    private static void verifyPayloadDecoding() {
        TerminalSession session = ViewViewportCheck.session(true);
        GhosttyTerminalEmulator core = RgbDotsCheck.core(session);
        for (int round = 0; round < 60; round++) {
            int cols = 1 + round % 13, rows = 1 + round % 5;
            byte[] data = noise(cols, rows, round);
            RgbDotsCheck.feed(session, RgbDotsCheck.encodeLumaAction("t", 9, cols, rows, "2x4", data, round % 2 == 1,
                4 * (1 + round * 7)));
            if (RgbDotsCheck.findNativeImage(core.getRenderFrame(), TerminalImage.LAYOUT_DOTS_2X4, cols, rows, data) == null) {
                throw new AssertionError("payload round " + round + " decoded wrongly");
            }
        }
        byte[] kept = noise(4, 2, 500), rejected = noise(4, 2, 501);
        RgbDotsCheck.feed(session, RgbDotsCheck.encodeLumaAction("t", 9, 4, 2, "2x4", kept, false, 4096));
        String text = java.util.Base64.getEncoder().encodeToString(rejected);
        for (int position = 0; position < text.length(); position += 5) {
            for (char bad : new char[]{'=', '-', '_', ' ', '@', '[', '`', '{', ':', '.', '*'}) {
                StringBuilder broken = new StringBuilder(text);
                broken.setCharAt(position, bad);
                RgbDotsCheck.feed(session, "\033_Lv=1,a=f,i=9,c=4,r=2,l=2x4,n=0,t=" + rejected.length + ",m=0;"
                    + broken + "\033\\");
            }
        }
        check(RgbDotsCheck.findNativeImage(core.getRenderFrame(), TerminalImage.LAYOUT_DOTS_2X4, 4, 2, kept) != null,
            "payloads of every chunk size decode exactly and any foreign character rejects the frame");
        session.disposeEmulator();
    }

    private static void verifyNativePixels() {
        int cols = 9, rows = 5, width = cols * 2, height = rows * 4;
        byte[] data = noise(cols, rows, 7);
        int flat = 0x4080c0;
        for (int y = 4; y < 8; y++) for (int x = 4; x < 8; x++) set(data, cols, x, y, flat);
        for (int y = 2; y < 4; y++) for (int x = 10; x < 12; x++) set(data, cols, x, y, flat);
        Bitmap dots = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
        Bitmap sizes = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
        Bitmap glow = Bitmap.createBitmap((width + 3) / 4, (height + 3) / 4, Bitmap.Config.ARGB_8888);
        float brightness = DotPixels.upload(data, width, height, dots, sizes, glow);
        boolean exact = true;
        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) {
                int p = (y * width + x) * 3;
                int want = 0xff000000 | (data[p] & 255) << 16 | (data[p + 1] & 255) << 8 | (data[p + 2] & 255);
                int size = x >= 4 && x < 8 && y >= 4 && y < 8 ? 255 : x >= 10 && x < 12 && y >= 2 && y < 4 ? 128 : 0;
                exact &= dots.getPixel(x, y) == want && Color.red(sizes.getPixel(x, y)) == size;
            }
        }
        check(exact && brightness > 0.1f && brightness < 0.6f, "native upload keeps every color and finds 2x2 and 4x4 flat blocks");

        float brightnessOnly = DotPixels.upload(data, width, height, dots, null, null, true);
        check(Math.abs(brightnessOnly - brightness) < 0.05f && brightnessOnly > 0.1f && brightnessOnly < 0.6f,
            "brightness-only upload matches glow brightness without glow bitmap: " + brightnessOnly);

        DotPixels.upload(solid(cols, rows, 0x808080), width, height, dots, null, glow);
        int around = glow.getPixel(2, 2);
        check(Math.abs(Color.red(around) - 128) <= 1, "native glow of a flat field equals the field: " + Integer.toHexString(around));

        Bitmap black = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
        Bitmap out = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
        Bitmap inPlace = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
        DotPixels.upload(solid(cols, rows, 0), width, height, black, null, null);
        DotPixels.upload(solid(cols, rows, 0x808080), width, height, inPlace, null, null);
        boolean blended = DotPixels.blend(black, dots, out, 64);
        boolean aliased = DotPixels.blend(black, inPlace, inPlace, 64);
        check(blended && aliased && Math.abs(Color.green(out.getPixel(3, 3)) - 32) <= 1
            && Color.alpha(out.getPixel(3, 3)) == 255
            && out.getPixel(3, 3) == inPlace.getPixel(3, 3),
            "native blend mixes a quarter of the next frame safely out-of-place and in-place");
        check(DotPixels.upload(new byte[3], width, height, dots, null, null) < 0f
            && DotPixels.upload(data, width, height, black, glow, null) < 0f
            && !DotPixels.blend(glow, dots, out, 64), "native pixel calls reject mismatched sizes");
    }

    private static void verifyZeroCopyUpload(Target target) {
        TerminalSession session = ViewViewportCheck.session(true);
        GhosttyTerminalEmulator core = RgbDotsCheck.core(session);
        byte[] data = noise(COLS, ROWS, 77);
        RgbDotsCheck.feed(session, RgbDotsCheck.encodeLumaAction("t", 12, COLS, ROWS, "2x4", data, true, 3072));
        TerminalRenderFrame frame = core.getRenderFrame();
        check(frame.images.size() == 1, "zero-copy capture produces single native 2x4 image");
        TerminalImage captured = frame.images.get(0);
        check(captured.dotData == null && captured.nativeGeneration != 0L && captured.hasDotPixels(),
            "zero-copy 2x4 image avoids Java byte[] allocation during capture");
        LumaDotShader shader = new LumaDotShader();
        float[] pixels = render(target, shader, captured, 1000);
        for (int y = 0; y < ROWS * 4; y++) {
            for (int x = 0; x < COLS * 2; x++) {
                for (int c = 0; c < 3; c++) {
                    float actual = at(pixels, WIDTH, x * 10 + 5, y * 10 + 5, c);
                    int want = data[(y * COLS * 2 + x) * 3 + c] & 255;
                    if (actual != want) {
                        throw new AssertionError("zero-copy dot center " + x + "," + y + " " + actual + "!=" + want);
                    }
                }
            }
        }
        TerminalImage superseded = new TerminalImage(null, new Rect(0, 0, COLS * 2, ROWS * 4),
            new RectF(0, 0, COLS, ROWS), 0, TerminalImage.LAYOUT_DOTS_2X4, captured.imageId,
            captured.generation + 99999L, COLS, ROWS, null, 0, 0, 0, 0, captured.generation + 99999L);
        float[] held = render(target, shader, superseded, 1016);
        check(at(held, WIDTH, 5, 5, 0) == (data[0] & 255) && shader.playbackCount() == 1,
            "superseded native generation holds previous GPU frame instead of flashing or tearing down playback");
        session.disposeEmulator();
    }

    private static void verifyHdrWindowController() {
        FakeWindow window = new FakeWindow();
        window.colorMode = ActivityInfo.COLOR_MODE_WIDE_COLOR_GAMUT;
        window.hdrAvailable = false;
        float[] headroomA = {1f};
        float[] headroomB = {1f};
        LumaHdrWindow winA = new LumaHdrWindow(window.host(), ratio -> headroomA[0] = ratio);
        LumaHdrWindow winB = new LumaHdrWindow(window.host(), ratio -> headroomB[0] = ratio);

        winA.request(40);
        check(window.colorMode == ActivityInfo.COLOR_MODE_WIDE_COLOR_GAMUT
            && winA.activePeak() == 0 && !winA.isSatisfied(40)
            && LumaHdrWindow.activeWindowCount() == 0,
            "transient HDR acquire failure does not poison peak or window mode (§9.3)");

        window.hdrAvailable = true;
        winA.request(40);
        check(window.colorMode == ActivityInfo.COLOR_MODE_HDR
            && Math.abs(window.desiredHeadroom - 4.0f) < 0.01f
            && winA.isSatisfied(40)
            && Math.abs(headroomA[0] - 3.2f) < 0.01f
            && LumaHdrWindow.activeWindowCount() == 1,
            "same HDR peak retries cleanly once display becomes ready (§9.3)");

        winB.request(25);
        check(window.colorMode == ActivityInfo.COLOR_MODE_HDR
            && Math.abs(window.desiredHeadroom - 4.0f) < 0.01f
            && Math.abs(headroomB[0] - 3.2f) < 0.01f,
            "second view on same window keeps higher max peak without overwriting original colorMode (§9.4)");

        winB.request(60);
        check(Math.abs(window.desiredHeadroom - 6.0f) < 0.01f,
            "window HDR headroom upgrades to max across active views (§9.4)");

        window.fireRatio(2.1f);
        check(Math.abs(headroomA[0] - 2.1f) < 0.01f && Math.abs(headroomB[0] - 2.1f) < 0.01f,
            "display ratio updates broadcast to every active view on the window");

        winA.request(0);
        check(window.colorMode == ActivityInfo.COLOR_MODE_HDR
            && Math.abs(window.desiredHeadroom - 6.0f) < 0.01f
            && Math.abs(headroomA[0] - 1.0f) < 0.01f
            && LumaHdrWindow.activeWindowCount() == 1,
            "releasing first view keeps window HDR active for remaining view and transfers listener (§9.4)");

        window.fireRatio(3.6f);
        check(Math.abs(headroomA[0] - 1.0f) < 0.01f && Math.abs(headroomB[0] - 3.6f) < 0.01f,
            "transferred listener delivers ratio changes only to remaining active view");

        winB.request(0);
        check(window.colorMode == ActivityInfo.COLOR_MODE_WIDE_COLOR_GAMUT
            && window.desiredHeadroom == 0f
            && Math.abs(headroomB[0] - 1.0f) < 0.01f
            && LumaHdrWindow.activeWindowCount() == 0
            && window.listener == null,
            "releasing last view restores original non-HDR colorMode and unregisters listener (§9.4)");
    }

    private static void verifyHdrEligibility() {
        byte[] sample2x4 = solid(2, 2, 0xffffff);
        byte[] sample1x2 = new byte[2 * 2 * 8];
        TerminalImage gpuNormal = new TerminalImage(null, new Rect(0, 0, 4, 8), new RectF(0, 0, 2, 2), 0,
            TerminalImage.LAYOUT_DOTS_2X4, 1, 1, 2, 2, sample2x4, 26, 46, 40, 0);
        TerminalImage gpuBgLayer0 = new TerminalImage(null, new Rect(0, 0, 4, 8), new RectF(0, 0, 2, 2), Integer.MIN_VALUE,
            TerminalImage.LAYOUT_DOTS_2X4, 2, 2, 2, 2, sample2x4, 26, 46, 35, 0);
        TerminalImage underText = new TerminalImage(null, new Rect(0, 0, 4, 8), new RectF(0, 0, 2, 2), -1,
            TerminalImage.LAYOUT_DOTS_2X4, 3, 3, 2, 2, sample2x4, 26, 46, 50, 0);
        TerminalImage sym1x2 = new TerminalImage(null, new Rect(0, 0, 2, 4), new RectF(0, 0, 2, 2), 0,
            TerminalImage.LAYOUT_SYMBOLS_1X2, 4, 4, 2, 2, sample1x2, 26, 0, 60, 0);
        TerminalImage kittyBitmap = new TerminalImage(null, new Rect(0, 0, 4, 4), new RectF(0, 0, 2, 2), 0,
            TerminalImage.LAYOUT_BITMAP, 5, 5, 0, 0, null, 0, 0, 70, 0);
        TerminalImage tooWide = new TerminalImage(null, new Rect(0, 0, 4098, 8), new RectF(0, 0, 2049, 2), 0,
            TerminalImage.LAYOUT_DOTS_2X4, 6, 6, 2049, 2, sample2x4, 26, 46, 80, 0);
        TerminalImage tooTall = new TerminalImage(null, new Rect(0, 0, 4, 4100), new RectF(0, 0, 2, 1025), 0,
            TerminalImage.LAYOUT_DOTS_2X4, 7, 7, 2, 1025, sample2x4, 26, 46, 80, 0);
        TerminalImage tooManyCells = new TerminalImage(null, new Rect(0, 0, 2048, 2048), new RectF(0, 0, 1024, 512), 0,
            TerminalImage.LAYOUT_DOTS_2X4, 10, 10, 1024, 512, sample2x4, 26, 46, 80, 0);
        TerminalImage missingPixels = new TerminalImage(null, new Rect(0, 0, 4, 8), new RectF(0, 0, 2, 2), 0,
            TerminalImage.LAYOUT_DOTS_2X4, 8, 8, 2, 2, null, 26, 46, 40, 0);
        TerminalImage zeroCopy = new TerminalImage(null, new Rect(0, 0, 4, 8), new RectF(0, 0, 2, 2), 0,
            TerminalImage.LAYOUT_DOTS_2X4, 9, 9, 2, 2, null, 26, 46, 45, 0, 9L);

        TerminalRenderFrame base = new TerminalRenderFrame(null, 4, 8, 0, 0, false, 0, false, new int[0]);
        check(TerminalView.hdrPeak(base.withImages(Collections.singletonList(gpuNormal), 1)) == 40
            && TerminalView.hdrPeak(base.withImages(Collections.singletonList(gpuBgLayer0), 2)) == 35
            && TerminalView.hdrPeak(base.withImages(Collections.singletonList(zeroCopy), 3)) == 45,
            "hdrPeak accepts GPU-eligible 2x4 layer 0/2 and zero-copy native images (§9.6)");
        check(TerminalView.hdrPeak(base.withImages(Collections.singletonList(underText), 4)) == 0
            && TerminalView.hdrPeak(base.withImages(Collections.singletonList(sym1x2), 5)) == 0
            && TerminalView.hdrPeak(base.withImages(Collections.singletonList(kittyBitmap), 6)) == 0
            && TerminalView.hdrPeak(base.withImages(Collections.singletonList(tooWide), 7)) == 0
            && TerminalView.hdrPeak(base.withImages(Collections.singletonList(tooTall), 8)) == 0
            && TerminalView.hdrPeak(base.withImages(Collections.singletonList(tooManyCells), 11)) == 0
            && TerminalView.hdrPeak(base.withImages(Collections.singletonList(missingPixels), 9)) == 0,
            "hdrPeak filters out 1x2, under-text, bitmap, oversized, and dataless images (§9.6)");
        List<TerminalImage> mixed = Arrays.asList(sym1x2, underText, tooWide, gpuBgLayer0, gpuNormal);
        check(TerminalView.hdrPeak(base.withImages(mixed, 10)) == 40,
            "hdrPeak selects max only among GPU-HDR-eligible images (§9.6)");
    }

    private static void verifyExactCenters(Target target) {
        byte[] data = noise(COLS, ROWS, 11);
        for (int bg : new int[]{0, 26}) {
            float[] pixels = render(target, new LumaDotShader(), image(data, COLS, ROWS, 1, bg, bg > 0 ? 46 : 0, 0, 0), 1000);
            for (int y = 0; y < ROWS * 4; y++) {
                for (int x = 0; x < COLS * 2; x++) {
                    for (int c = 0; c < 3; c++) {
                        float actual = at(pixels, WIDTH, x * 10 + 5, y * 10 + 5, c);
                        int want = data[(y * COLS * 2 + x) * 3 + c] & 255;
                        if (actual != want) throw new AssertionError("dot center " + x + "," + y + " bg=" + bg + " " + actual + "!=" + want);
                    }
                }
            }
        }
        check(true, "GPU dot centers keep exact RGB with and without glow");
    }

    private static double coverage(float[] pixels, int x0, int y0, int size) {
        double total = 0;
        for (int y = y0; y < y0 + size; y++) for (int x = x0; x < x0 + size; x++) total += at(pixels, WIDTH, x, y, 3) / 255.0;
        return total / (size * size);
    }

    private static void verifyShape(Target target) {
        byte[] white = solid(COLS, ROWS, 0xffffff);
        double round = coverage(render(target, new LumaDotShader(), image(white, COLS, ROWS, 1, 0, 0, 0, 0), 1000), 20, 20, 10);
        double square = coverage(render(target, new LumaDotShader(), image(white, COLS, ROWS, 1, 0, 46, 0, 0), 1000), 20, 20, 10);
        check(Math.abs(round - Math.PI * 0.34 * 0.34) < 0.03, "plain dots stay round with radius .34: " + round);
        check(Math.abs(square - 0.927 * 0.92 * 0.92) < 0.04, "styled dots are rounded squares: " + square);
        double styledRound = coverage(render(target, new LumaDotShader(), image(white, COLS, ROWS, 1, 0, 46, 0, TerminalImage.EFFECT_ROUND), 1000), 20, 20, 10);
        check(Math.abs(styledRound - Math.PI * 0.46 * 0.46) < 0.03, "e=4 draws styled dots as circles: " + styledRound);
        LumaDotShader toggled = new LumaDotShader();
        toggled.setFadeEnabled(true);
        double first = coverage(render(target, toggled, image(white, COLS, ROWS, 1, 0, 46, 0, 0), 1000), 20, 20, 10);
        double second = coverage(render(target, toggled, image(white, COLS, ROWS, 2, 0, 46, 0, TerminalImage.EFFECT_ROUND), 1033), 20, 20, 10);
        double third = coverage(render(target, toggled, image(white, COLS, ROWS, 3, 0, 46, 0, 0), 1066), 20, 20, 10);
        check(first == square && second == styledRound && third == square, "dot shape switches live in both directions");
    }

    private static void verifyHalftone(Target target) {
        int both = TerminalImage.EFFECT_ROUND | TerminalImage.EFFECT_HALFTONE;
        for (int glow : new int[]{0, 26}) {
            double lastCover = 0;
            double lastLight = 0;
            for (int level : new int[]{0x20, 0x48, 0x78, 0xa0, 0xff}) {
                byte[] flat = solid(COLS, ROWS, level * 0x010101);
                float[] even = render(target, new LumaDotShader(), image(flat, COLS, ROWS, 1, glow, 46, 0, TerminalImage.EFFECT_ROUND), 1000);
                float[] sized = render(target, new LumaDotShader(), image(flat, COLS, ROWS, 1, glow, 46, 0, both), 1000);
                double evenLight = linearLight(even, 20, 20, 10);
                double sizedLight = linearLight(sized, 20, 20, 10);
                double slack = glow == 0 ? 0.1 : 0.35;
                check(sizedLight > evenLight * 0.9 - 0.002 && sizedLight < evenLight * (1 + slack) + 0.002 && sizedLight > lastLight,
                    "halftone keeps the light of level " + level + " glow " + glow + ": " + evenLight + " " + sizedLight);
                lastLight = sizedLight;
                if (glow != 0) continue;
                double cover = coverage(sized, 20, 20, 10);
                check(cover >= lastCover - 0.01, "brighter halftone dots never shrink: " + lastCover + " " + cover);
                lastCover = cover;
                if (level == 0x20) check(cover < coverage(even, 20, 20, 10) * 0.45, "dark halftone dots are clearly smaller: " + cover);
                if (level == 0xff) check(Arrays.equals(even, sized), "bright halftone dots equal plain round dots");
            }
        }
        LumaDotShader toggled = new LumaDotShader();
        toggled.setFadeEnabled(true);
        byte[] dim = solid(COLS, ROWS, 0x303030);
        float[] before = render(target, toggled, image(dim, COLS, ROWS, 1, 0, 46, 0, TerminalImage.EFFECT_ROUND), 1000);
        double small = coverage(render(target, toggled, image(dim, COLS, ROWS, 2, 0, 46, 0, both), 1033), 20, 20, 10);
        float[] after = render(target, toggled, image(dim, COLS, ROWS, 3, 0, 46, 0, TerminalImage.EFFECT_ROUND), 1066);
        check(small < coverage(before, 20, 20, 10) * 0.6 && Arrays.equals(before, after), "halftone switches live in both directions");
    }

    private static double linearLight(float[] pixels, int x0, int y0, int size) {
        double total = 0;
        for (int y = y0; y < y0 + size; y++) for (int x = x0; x < x0 + size; x++) {
            double v = at(pixels, WIDTH, x, y, 0) / 255.0;
            total += v <= 0.04045 ? v / 12.92 : Math.pow((v + 0.055) / 1.055, 2.4);
        }
        return total / (size * size);
    }

    private static void verifyGlow(Target target) {
        byte[] data = solid(COLS, ROWS, 0);
        for (int y = 4; y < 12; y++) for (int x = 6; x < 10; x++) set(data, COLS, x, y, 0xffffff);
        float[] glowing = render(target, new LumaDotShader(), image(data, COLS, ROWS, 1, 26, 40, 0, 0), 1000);
        float inside = at(glowing, WIDTH, 80, 80, 0);
        float near = at(glowing, WIDTH, 55, 80, 0);
        float far = at(glowing, WIDTH, 5, 80, 0);
        check(inside > 60 && near < inside && far < 34, "light leaks between dots and falls off: " + inside + " " + near + " " + far);
        check(at(glowing, WIDTH, 0, 0, 3) == 255, "a backlit block is opaque");
    }

    private static void verifyMerging(Target target) {
        byte[] data = noise(COLS, ROWS, 3);
        for (int y = 4; y < 8; y++) for (int x = 4; x < 8; x++) set(data, COLS, x, y, 0xffffff);
        float[] merged = render(target, new LumaDotShader(), image(data, COLS, ROWS, 1, 0, 40, 0, TerminalImage.EFFECT_MERGE_FLAT), 1000);
        float[] split = render(target, new LumaDotShader(), image(data, COLS, ROWS, 1, 0, 40, 0, 0), 1000);
        check(at(merged, WIDTH, 60, 60, 3) == 255 && at(split, WIDTH, 60, 60, 3) == 0,
            "a flat 4x4 block becomes one big dot only when merging is on");
        check(at(merged, WIDTH, 40, 40, 3) == 0 && at(merged, WIDTH, 42, 60, 3) == 255,
            "a merged dot keeps the normal gap and rounded corners");
        float before = at(split, WIDTH, 25, 25, 1);
        check(at(merged, WIDTH, 25, 25, 1) == before, "neighboring detail keeps small dots");
    }

    private static void verifyFade(Target target) {
        LumaDotShader shader = new LumaDotShader();
        shader.setFadeEnabled(true);
        byte[] black = solid(COLS, ROWS, 0), white = solid(COLS, ROWS, 0xffffff);
        render(target, shader, image(black, COLS, ROWS, 1, 26, 46, 0, 0), 1000);
        check(!shader.isFading(), "the first frame appears at once");
        float start = at(render(target, shader, image(white, COLS, ROWS, 2, 26, 46, 0, 0), 1040), WIDTH, 25, 25, 0);
        boolean fading = shader.isFading();
        float middle = at(render(target, shader, image(white, COLS, ROWS, 2, 26, 46, 0, 0), 1048), WIDTH, 25, 25, 0);
        float end = at(render(target, shader, image(white, COLS, ROWS, 2, 26, 46, 0, 0), 1070), WIDTH, 25, 25, 0);
        check(fading && start > 20 && start < middle && middle < 255 && end == 255 && !shader.isFading(),
            "a new frame blends in and settles: " + start + " " + middle + " " + end);

        render(target, shader, image(black, COLS, ROWS, 3, 26, 46, 0, 0), 1080);
        float partial = at(render(target, shader, image(black, COLS, ROWS, 3, 26, 46, 0, 0), 1088), WIDTH, 25, 25, 0);
        float interrupted = at(render(target, shader, image(white, COLS, ROWS, 4, 26, 46, 0, 0), 1088), WIDTH, 25, 25, 0);
        check(partial > 0 && partial < 255 && interrupted > partial, "a frame arriving mid-blend continues from the shown color");

        float late = at(render(target, shader, image(black, COLS, ROWS, 5, 26, 46, 0, 0), 2000), WIDTH, 25, 25, 0);
        check(late == 0 && !shader.isFading(), "a frame after a pause appears at once");
        render(target, shader, image(black, COLS, ROWS, 6, 26, 46, 0, TerminalImage.EFFECT_NO_FADE), 2030);
        float direct = at(render(target, shader, image(white, COLS, ROWS, 7, 26, 46, 0, TerminalImage.EFFECT_NO_FADE), 2060), WIDTH, 25, 25, 0);
        check(direct == 255 && !shader.isFading(), "e=2 switches frames without blending");

        shader.retain(Collections.emptyList());
        check(shader.playbackCount() == 0, "removed images release their textures");
    }

    private static void verifySequentialFrames(Target target) {
        LumaDotShader shader = new LumaDotShader();
        shader.setFadeEnabled(true);
        for (int frame = 0; frame < 40; frame++) {
            byte[] data = noise(COLS, ROWS, 100 + frame);
            TerminalImage image = image(data, COLS, ROWS, frame + 1, 26, 46, 0, frame % 3);
            render(target, shader, image, 5000 + frame * 40L);
            float[] pixels = render(target, shader, image, 5000 + frame * 40L + 30);
            for (int i = 0; i < COLS * 2 * ROWS * 4; i++) {
                int x = i % (COLS * 2), y = i / (COLS * 2);
                float actual = at(pixels, WIDTH, x * 10 + 5, y * 10 + 5, 1);
                if (actual != (data[i * 3 + 1] & 255)) throw new AssertionError("reused texture kept old pixels at frame " + frame);
            }
        }
        check(shader.totalTextureAllocations() <= 8,
            "40 committed frames reuse bounded texture pool without leaks (allocs=" + shader.totalTextureAllocations() + ")");
    }

    private static void verifyBacklogSafety(Target target) {
        int poolCap = 10;
        LumaDotShader shader = new LumaDotShader();
        shader.setFadeEnabled(false);
        RenderNode[] queued = new RenderNode[poolCap];
        byte[][] payloads = new byte[poolCap][];
        for (int f = 0; f < poolCap; f++) {
            payloads[f] = noise(COLS, ROWS, 1000 + f);
            RenderNode rn = new RenderNode("backlog-" + f);
            rn.setPosition(0, 0, WIDTH, HEIGHT);
            RecordingCanvas canvas = rn.beginRecording(WIDTH, HEIGHT);
            canvas.drawColor(Color.TRANSPARENT, android.graphics.PorterDuff.Mode.CLEAR);
            shader.beginPass();
            if (!shader.draw(canvas, image(payloads[f], COLS, ROWS, f + 1, 26, 46, 0, TerminalImage.EFFECT_MERGE_FLAT),
                    CELL_W, CELL_H, 0f, 1000 + f * 16L)) {
                throw new AssertionError("backlog shader declined frame " + f);
            }
            shader.endPass();
            rn.endRecording();
            queued[f] = rn;
        }
        for (int extra = 0; extra < 2; extra++) {
            RenderNode rn = new RenderNode("backlog-overflow-" + extra);
            rn.setPosition(0, 0, WIDTH, HEIGHT);
            RecordingCanvas canvas = rn.beginRecording(WIDTH, HEIGHT);
            shader.beginPass();
            boolean drew = shader.draw(canvas, image(noise(COLS, ROWS, 2000 + extra), COLS, ROWS,
                poolCap + extra + 1, 26, 46, 0, TerminalImage.EFFECT_MERGE_FLAT),
                CELL_W, CELL_H, 0f, 1000 + (poolCap + extra) * 16L);
            shader.endPass();
            rn.endRecording();
            rn.discardDisplayList();
            check(!drew, "uncommitted backlog past pool cap declines cleanly for CPU fallback (extra=" + extra + ")");
        }
        check(shader.totalTextureAllocations() == poolCap,
            "backlog pool cap bounds total allocations to " + poolCap + " (got " + shader.totalTextureAllocations() + ")");
        for (int f = 0; f < poolCap; f++) {
            float[] pixels = target.readRecordedNode(queued[f]);
            for (int y = 0; y < ROWS * 4; y++) {
                for (int x = 0; x < COLS * 2; x++) {
                    int p = (y * COLS * 2 + x) * 3;
                    float actual = at(pixels, WIDTH, x * 10 + 5, y * 10 + 5, 0);
                    int want = payloads[f][p] & 255;
                    if (actual != want) {
                        throw new AssertionError("backlog frame " + f + " overwritten at " + x + "," + y + " " + actual + "!=" + want);
                    }
                }
            }
            queued[f].discardDisplayList();
        }
        shader.onFrameCommitted();
        byte[] recovered = noise(COLS, ROWS, 3000);
        float[] afterCommit = render(target, shader,
            image(recovered, COLS, ROWS, poolCap + 5, 26, 46, 0, TerminalImage.EFFECT_MERGE_FLAT), 2000);
        check(at(afterCommit, WIDTH, 5, 5, 0) == (recovered[0] & 255)
            && shader.totalTextureAllocations() == poolCap,
            "after frame commit capped pool resumes GPU rendering without extra allocations");

        LumaDotShader fadeShader = new LumaDotShader();
        fadeShader.setFadeEnabled(true);
        RenderNode[] fadeNodes = new RenderNode[10];
        int[] ramp = new int[10];
        for (int f = 0; f < 10; f++) {
            int val = f * 25 + 10;
            ramp[f] = val;
            byte[] frameData = solid(COLS, ROWS, (val << 16) | (val << 8) | val);
            RenderNode rn = new RenderNode("fade-backlog-" + f);
            rn.setPosition(0, 0, WIDTH, HEIGHT);
            RecordingCanvas canvas = rn.beginRecording(WIDTH, HEIGHT);
            canvas.drawColor(Color.TRANSPARENT, android.graphics.PorterDuff.Mode.CLEAR);
            fadeShader.beginPass();
            if (!fadeShader.draw(canvas, image(frameData, COLS, ROWS, f + 1, 26, 46, 0, TerminalImage.EFFECT_MERGE_FLAT),
                    CELL_W, CELL_H, 0f, 5000 + f * 16L)) {
                throw new AssertionError("fade backlog declined frame " + f);
            }
            fadeShader.endPass();
            rn.endRecording();
            fadeNodes[f] = rn;
        }
        float prevCenter = -1f;
        float prevGap = -1f;
        for (int f = 0; f < 10; f++) {
            float[] pixels = target.readRecordedNode(fadeNodes[f]);
            float center = at(pixels, WIDTH, 25, 25, 0);
            float gap = at(pixels, WIDTH, 20, 20, 0);
            if (f == 0 && center != ramp[0]) {
                throw new AssertionError("mid-fade backlog frame 0 corrupted: " + center + "!=" + ramp[0]);
            }
            if (f > 0 && (center <= prevCenter || gap < prevGap)) {
                throw new AssertionError("mid-fade backlog non-monotonic at frame " + f + " center=" + center + " prev=" + prevCenter + " gap=" + gap + " prevGap=" + prevGap);
            }
            prevCenter = center;
            prevGap = gap;
            fadeNodes[f].discardDisplayList();
        }
        check(true, "capped 10-frame backlog and 10-frame mid-fade blend backlog keep every queued RenderNode uncorrupted (§9.2)");
    }

    private static void verifySeveralImages(Target target) {
        LumaDotShader shader = new LumaDotShader();
        byte[] left = noise(4, ROWS, 900), right = noise(4, ROWS, 901);
        RecordingCanvas canvas = target.begin();
        canvas.drawColor(Color.TRANSPARENT, android.graphics.PorterDuff.Mode.CLEAR);
        shader.beginPass();
        for (int side = 0; side < 2; side++) {
            TerminalImage image = new TerminalImage(null, new Rect(0, 0, 8, ROWS * 4),
                new RectF(side * 4, 0, side * 4 + 4, ROWS), 0, TerminalImage.LAYOUT_DOTS_2X4, 10 + side, 1, 4, ROWS,
                side == 0 ? left : right, side == 0 ? 26 : 0, side == 0 ? 46 : 0, 0, side == 0 ? 1 : 0);
            if (!shader.draw(canvas, image, CELL_W, CELL_H, 0f, 1000)) throw new AssertionError("shader declined image");
        }
        shader.endPass();
        float[] pixels = target.read();
        shader.onFrameCommitted();
        for (int i = 0; i < 16 * ROWS * 4; i++) {
            int x = i % 16, y = i / 16;
            byte[] data = x < 8 ? left : right;
            float actual = at(pixels, WIDTH, x * 10 + 5, y * 10 + 5, 2);
            if (actual != (data[(y * 8 + x % 8) * 3 + 2] & 255)) throw new AssertionError("image mixed up at " + x + "," + y);
        }
        check(at(pixels, WIDTH, 0, 0, 3) == 255 && at(pixels, WIDTH, 80, 0, 3) == 0 && shader.playbackCount() == 2,
            "two blocks in one frame keep their own pixels and styles");
    }

    private static void verifyHdr(Target target) {
        byte[] data = solid(COLS, ROWS, 0x202020);
        for (int y = 4; y < 8; y++) for (int x = 4; x < 8; x++) set(data, COLS, x, y, 0xffffff);
        set(data, COLS, 10, 6, 0xff0000);
        set(data, COLS, 12, 6, 0x0000ff);
        TerminalImage image = image(data, COLS, ROWS, 1, 26, 46, 40, 0);
        LumaDotShader shader = new LumaDotShader();
        float[] standard = render(target, shader, image, 1000);
        shader.setDisplayHeadroom(3f);
        float[] boosted = render(target, shader, image, 1000);
        float[] disabled = render(target, shader, image(data, COLS, ROWS, 2, 26, 46, 0, 0), 2000);
        float white = at(boosted, WIDTH, 55, 55, 0) / 255f;
        float dark = at(boosted, WIDTH, 125, 125, 0) / 255f;
        float whiteCellGap = at(boosted, WIDTH, 60, 60, 0) / 255f;
        float redPrimary = at(boosted, WIDTH, 105, 65, 0) / 255f;
        float redGreenLeak = at(boosted, WIDTH, 105, 65, 1) / 255f;
        float bluePrimary = at(boosted, WIDTH, 125, 65, 2) / 255f;
        check(Math.abs(at(standard, WIDTH, 55, 55, 0) - 255f) < 1.5f, "without display headroom HDR dots match SDR");
        check(white > 1.4f && white < 1.75f, "highlights exceed normal white on an HDR surface: " + white);
        check(Math.abs(dark - 32 / 255f) < 0.02f, "HDR keeps dark dots dark: " + dark);
        check(whiteCellGap < 0.72f, "HDR gap around white dot does not receive 3x dot boost cliff: " + whiteCellGap);
        check(redPrimary > 1.05f && redGreenLeak < 0.01f && bluePrimary > 1.04f,
            "HDR boosts saturated primaries cleanly without hue drift: R=" + redPrimary + " B=" + bluePrimary);
        check(Math.abs(at(disabled, WIDTH, 55, 55, 0) - 255f) < 1.5f, "h=0 never exceeds normal white");

        byte[] darkScene = solid(COLS, ROWS, 0x101010);
        set(darkScene, COLS, 2, 2, 0xffffff);
        byte[] brightScene = solid(COLS, ROWS, 0xf0f0f0);
        set(brightScene, COLS, 2, 2, 0xffffff);
        float darkNoGlowWhite = at(render(target, shader, image(darkScene, COLS, ROWS, 3, 0, 46, 40, 0), 3000), WIDTH, 25, 25, 0) / 255f;
        float brightNoGlowWhite = at(render(target, shader, image(brightScene, COLS, ROWS, 4, 0, 46, 40, 0), 4000), WIDTH, 25, 25, 0) / 255f;
        check(darkNoGlowWhite > 1.5f && brightNoGlowWhite > 1.05f && darkNoGlowWhite > brightNoGlowWhite + 0.2f,
            "b=0 h=40 computes scene brightness without glow bitmap (dark=" + darkNoGlowWhite + " bright=" + brightNoGlowWhite + ")");
    }

    private static void verifyRenderNodeHdrPassthrough(Target target) {
        TerminalSession session = ViewViewportCheck.session(true);
        TerminalView view = RgbDotsCheck.makeSizedView(session, 32, WIDTH, HEIGHT);
        view.mRenderer.setDisplayHeadroom(3f);
        byte[] data = solid(4, 2, 0x202020);
        for (int y = 0; y < 4; y++) for (int x = 0; x < 4; x++) set(data, 4, x, y, 0xffffff);
        String payload = RgbDotsCheck.encodeLumaAction("t", 70, 4, 2, "2x4", data, false, 3072);
        int semi = payload.indexOf(';');
        String hdrPayload = payload.substring(0, semi) + ",b=26,d=46,h=40" + payload.substring(semi);
        RgbDotsCheck.feed(session, "\033[?25l" + hdrPayload);
        view.onScreenUpdated();
        RecordingCanvas canvas = target.begin();
        canvas.drawColor(Color.BLACK);
        view.draw(canvas);
        float[] pixels = target.read();
        int topInset = view.mRenderer.mFontLineSpacingAndAscent;
        float cellW = view.mRenderer.mFontWidth;
        int cellH = view.mRenderer.mFontLineSpacing;
        int cx = (int) Math.floor(0.25f * cellW);
        int cy = topInset + (int) Math.floor(cellH / 8.0f);
        float hdrWhite = at(pixels, WIDTH, cx, cy, 0) / 255f;
        check(hdrWhite > 1.4f && hdrWhite < 1.75f,
            "TerminalRenderer RenderNode preserves >1.0 HDR shader outputs without 8-bit clamping: " + hdrWhite);
        session.disposeEmulator();
    }

    private static void verifyMultiColorspaceConsistency() throws Exception {
        byte[] data = solid(COLS, ROWS, 0x202020);
        for (int y = 4; y < 8; y++) for (int x = 4; x < 8; x++) set(data, COLS, x, y, 0xffffff);
        set(data, COLS, 2, 2, 0xff0000);
        TerminalImage sdrGlow = image(data, COLS, ROWS, 1, 26, 46, 0, 0);
        TerminalImage hdrGlow = image(data, COLS, ROWS, 2, 26, 46, 40, 0);

        float extSdrGapLinear;
        try (Target ext = new Target(WIDTH, HEIGHT, ColorSpace.Named.EXTENDED_SRGB, true)) {
            float[] extPixels = render(ext, new LumaDotShader(), sdrGlow, 1000);
            extSdrGapLinear = srgbToLinear(at(extPixels, WIDTH, 40, 40, 0) / 255f);
        }

        try (Target lin = new Target(WIDTH, HEIGHT, ColorSpace.Named.LINEAR_EXTENDED_SRGB, true)) {
            LumaDotShader shader = new LumaDotShader();
            float[] linSdr = render(lin, shader, sdrGlow, 1000);
            float linSdrGap = at(linSdr, WIDTH, 40, 40, 0) / 255f;
            float linSdrWhite = at(linSdr, WIDTH, 55, 55, 0) / 255f;
            shader.setDisplayHeadroom(3f);
            float[] linHdr = render(lin, shader, hdrGlow, 2000);
            float linHdrWhite = at(linHdr, WIDTH, 55, 55, 0) / 255f;
            float linHdrDark = at(linHdr, WIDTH, 125, 125, 0) / 255f;
            check(Math.abs(linSdrWhite - 1.0f) < 0.02f && Math.abs(linSdrGap - extSdrGapLinear) < 0.025f,
                "LINEAR_EXTENDED_SRGB gap matches EXTENDED_SRGB linear luminance (linGap=" + linSdrGap + " extLinGap=" + extSdrGapLinear + ")");
            check(linHdrWhite > 2.4f && linHdrWhite < 3.1f && linHdrDark < 0.025f,
                "LINEAR_EXTENDED_SRGB preserves ~3x HDR white and dark dots (white=" + linHdrWhite + " dark=" + linHdrDark + ")");
        }

        try (Target p3 = new Target(WIDTH, HEIGHT, ColorSpace.Named.DISPLAY_P3, true)) {
            float[] p3NoGlow = render(p3, new LumaDotShader(), image(data, COLS, ROWS, 3, 0, 46, 0, 0), 1000);
            float r = at(p3NoGlow, WIDTH, 25, 25, 0) / 255f;
            float g = at(p3NoGlow, WIDTH, 25, 25, 1) / 255f;
            float b = at(p3NoGlow, WIDTH, 25, 25, 2) / 255f;
            check(r > 0.88f && r < 0.96f && g > 0.15f && g < 0.26f && b > 0.08f && b < 0.18f,
                "DISPLAY_P3 surface color-manages sRGB pure red accurately (R=" + r + " G=" + g + " B=" + b + ")");
        }

        byte[] greenData = solid(COLS, ROWS, 0x00ff00);
        try (Target adobe = new Target(WIDTH, HEIGHT, ColorSpace.Named.ADOBE_RGB, true)) {
            float[] adobeDots = render(adobe, new LumaDotShader(), image(greenData, COLS, ROWS, 4, 0, 46, 0, 0), 1000);
            float r = at(adobeDots, WIDTH, 25, 25, 0) / 255f;
            float g = at(adobeDots, WIDTH, 25, 25, 1) / 255f;
            float b = at(adobeDots, WIDTH, 25, 25, 2) / 255f;
            check(r > 0.50f && r < 0.63f && g > 0.96f && b > 0.18f && b < 0.29f,
                "srgbProbe rejects ADOBE_RGB on non-crossing dot path (R=" + r + " G=" + g + " B=" + b + ")");
            float[] adobeSeamless = render(adobe, new LumaDotShader(), image(greenData, COLS, ROWS, 5, 0, 50, 0, 0), 1000);
            float sr = at(adobeSeamless, WIDTH, 25, 25, 0) / 255f;
            float sg = at(adobeSeamless, WIDTH, 25, 25, 1) / 255f;
            float sb = at(adobeSeamless, WIDTH, 25, 25, 2) / 255f;
            check(sr > 0.50f && sr < 0.63f && sg > 0.96f && sb > 0.18f && sb < 0.29f,
                "srgbProbe rejects ADOBE_RGB on seamless path (R=" + sr + " G=" + sg + " B=" + sb + ")");
        }

        int crossCols = 6;
        int crossRows = 3;
        int wNonInt = (int) (crossCols * 10.5f);
        int hNonInt = crossRows * 21;
        byte[] spot = solid(crossCols, crossRows, 0x000000);
        for (int dy = 1; dy <= 2; dy++) {
            for (int dx = 1; dx <= 2; dx++) set(spot, crossCols, dx, dy, 0x808080);
        }
        for (int dy = 5; dy <= 6; dy++) {
            for (int dx = 5; dx <= 6; dx++) set(spot, crossCols, dx, dy, 0xff0000);
        }
        byte[] solidGray = solid(crossCols, crossRows, 0x808080);
        byte[] solidRed = solid(crossCols, crossRows, 0xff0000);

        try (Target linCross = new Target(wNonInt, hNonInt, ColorSpace.Named.LINEAR_EXTENDED_SRGB, true)) {
            LumaDotShader shader = new LumaDotShader();
            float[] spotCross = render(linCross, shader, image(spot, crossCols, crossRows, 1, 26, 48, 0, TerminalImage.EFFECT_NO_FADE), 10.5f, 21, 1000);
            float[] spotInterior = render(linCross, shader, image(spot, crossCols, crossRows, 2, 26, 40, 0, TerminalImage.EFFECT_NO_FADE), 10.5f, 21, 1020);
            float cLum = linearSrgbLum(spotCross, wNonInt, 10, 10);
            float iLum = linearSrgbLum(spotInterior, wNonInt, 10, 10);
            check(cLum > 0.003f && Math.abs(cLum - iLum) < 0.0005f,
                "5.25px d=48 b=26 LINEAR_EXTENDED_SRGB crossing gap matches interior luminance (cross=" + cLum + " interior=" + iLum + ")");

            float[] grayCross = render(linCross, shader, image(solidGray, crossCols, crossRows, 3, 26, 48, 0, TerminalImage.EFFECT_NO_FADE), 10.5f, 21, 1040);
            float[] grayInterior = render(linCross, shader, image(solidGray, crossCols, crossRows, 4, 26, 40, 0, TerminalImage.EFFECT_NO_FADE), 10.5f, 21, 1060);
            float gcLum = linearSrgbLum(grayCross, wNonInt, 31, 31);
            float giLum = linearSrgbLum(grayInterior, wNonInt, 31, 31);
            check(gcLum > 0.03f && Math.abs(gcLum - giLum) < 0.0005f,
                "5.25px d=48 b=26 LINEAR_EXTENDED_SRGB solid crossing gap matches interior (cross=" + gcLum + " interior=" + giLum + ")");
        }

        try (Target p3Cross = new Target(wNonInt, hNonInt, ColorSpace.Named.DISPLAY_P3, true)) {
            LumaDotShader shader = new LumaDotShader();
            float[] spotCross = render(p3Cross, shader, image(spot, crossCols, crossRows, 1, 26, 48, 0, TerminalImage.EFFECT_NO_FADE), 10.5f, 21, 1000);
            float[] spotInterior = render(p3Cross, shader, image(spot, crossCols, crossRows, 2, 26, 40, 0, TerminalImage.EFFECT_NO_FADE), 10.5f, 21, 1020);
            float cLum = displayP3Lum(spotCross, wNonInt, 31, 31);
            float iLum = displayP3Lum(spotInterior, wNonInt, 31, 31);
            float maxChDiff = maxChannelDiff(spotCross, spotInterior, wNonInt, 31, 31);
            check(cLum > 0.002f && Math.abs(cLum - iLum) < 0.0003f && maxChDiff < 0.004f,
                "5.25px d=48 b=26 DISPLAY_P3 crossing gap matches interior luminance (cross=" + cLum
                    + " interior=" + iLum + " maxChDiff=" + maxChDiff + ")");

            float[] redCross = render(p3Cross, shader, image(solidRed, crossCols, crossRows, 3, 26, 48, 0, TerminalImage.EFFECT_NO_FADE), 10.5f, 21, 1040);
            float[] redInterior = render(p3Cross, shader, image(solidRed, crossCols, crossRows, 4, 26, 40, 0, TerminalImage.EFFECT_NO_FADE), 10.5f, 21, 1060);
            float rcLum = displayP3Lum(redCross, wNonInt, 31, 31);
            float riLum = displayP3Lum(redInterior, wNonInt, 31, 31);
            float redChDiff = maxChannelDiff(redCross, redInterior, wNonInt, 31, 31);
            check(rcLum > 0.03f && Math.abs(rcLum - riLum) < 0.0003f && redChDiff < 0.004f,
                "5.25px d=48 b=26 DISPLAY_P3 solid crossing gap matches interior (cross=" + rcLum
                    + " interior=" + riLum + " maxChDiff=" + redChDiff + ")");
        }
    }

    private static float linearSrgbLum(float[] pixels, int width, int x, int y) {
        float r = at(pixels, width, x, y, 0) / 255f;
        float g = at(pixels, width, x, y, 1) / 255f;
        float b = at(pixels, width, x, y, 2) / 255f;
        return 0.2126f * r + 0.7152f * g + 0.0722f * b;
    }

    private static float displayP3Lum(float[] pixels, int width, int x, int y) {
        float r = srgbToLinear(at(pixels, width, x, y, 0) / 255f);
        float g = srgbToLinear(at(pixels, width, x, y, 1) / 255f);
        float b = srgbToLinear(at(pixels, width, x, y, 2) / 255f);
        return 0.2289746f * r + 0.6917385f * g + 0.0792869f * b;
    }

    private static float maxChannelDiff(float[] a, float[] b, int width, int x, int y) {
        float diff = 0f;
        for (int c = 0; c < 3; c++) {
            diff = Math.max(diff, Math.abs(at(a, width, x, y, c) - at(b, width, x, y, c)) / 255f);
        }
        return diff;
    }

    private static double median(long[] samples) {
        Arrays.sort(samples);
        return samples[samples.length / 2] / 1e6;
    }

    private static double p95(long[] samples) {
        return samples[samples.length * 95 / 100] / 1e6;
    }

    private static byte[] grainyFrame(int cols, int rows, int frame) {
        byte[] data = new byte[cols * rows * 24];
        int width = cols * 2;
        Random random = new Random(frame);
        for (int p = 0; p < data.length; p++) {
            int pixel = p / 3, x = pixel % width, y = pixel / width;
            double wave = Math.sin((x + frame) * 0.05 + p % 3) * 60 + Math.cos(y * 0.07 - frame * 0.1) * 50;
            data[p] = (byte) Math.max(0, Math.min(255, (int) (120 + wave + random.nextGaussian() * 5)));
        }
        return data;
    }

    private static void benchmarkParser(int cols, int rows) {
        TerminalSession session = ViewViewportCheck.session(true);
        GhosttyTerminalEmulator core = RgbDotsCheck.core(session);
        byte[] data = grainyFrame(cols, rows, 1);
        StringBuilder line = new StringBuilder("BENCH DOT_PARSER_" + cols * 2 + "x" + rows * 4);
        for (boolean compressed : new boolean[]{false, true}) {
            RgbDotsCheck.feed(session, RgbDotsCheck.encodeLumaAction("t", 5, cols, rows, "2x4", data, compressed, 3072));
            byte[] packet = RgbDotsCheck.encodeLumaAction("f", 5, cols, rows, "2x4", data, compressed, 3072)
                .getBytes(java.nio.charset.StandardCharsets.US_ASCII);
            long[] times = new long[600];
            for (int i = 0; i < times.length; i++) {
                long start = System.nanoTime();
                core.append(packet, packet.length);
                times[i] = System.nanoTime() - start;
            }
            line.append(String.format(Locale.ROOT, " %s=%.3fms/%dKB", compressed ? "zlib" : "raw", Arrays.stream(times).min().getAsLong() / 1e6, packet.length / 1024));
        }
        session.disposeEmulator();
        System.out.println(line);
    }

    private static void benchmark(int cols, int rows, float cellW, int cellH) throws Exception {
        int width = cols * 2, height = rows * 4, count = 150, warmup = 30;
        TerminalSession session = ViewViewportCheck.session(true);
        RgbDotsCheck.makeSizedView(session, 12, (int) Math.ceil(cols * 7.5f) + 2, (rows + 1) * 15 + 4);
        GhosttyTerminalEmulator core = RgbDotsCheck.core(session);
        Bitmap dots = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
        Bitmap next = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
        Bitmap sizes = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
        Bitmap glow = Bitmap.createBitmap((width + 3) / 4, (height + 3) / 4, Bitmap.Config.ARGB_8888);
        int packetBytes = 0;
        long[] parse = new long[count], capture = new long[count], upload = new long[count];
        long[] blend = new long[count], record = new long[count], present = new long[count];
        long[] empty = new long[count], settled = new long[count];
        try (Target target = new Target((int) Math.ceil(cols * cellW), rows * cellH, false)) {
            LumaDotShader shader = new LumaDotShader();
            shader.setFadeEnabled(true);
            LumaDotShader steady = new LumaDotShader();
            for (int i = -warmup; i < count; i++) {
                byte[] data = grainyFrame(cols, rows, i + warmup);
                String action = RgbDotsCheck.encodeLumaAction(i == -warmup ? "t" : "f", 5, cols, rows, "2x4", data, true, 3072);
                if (i == -warmup) {
                    int semi = action.indexOf(';');
                    action = action.substring(0, semi) + ",b=26,d=46,e=1" + action.substring(semi);
                }
                byte[] packet = action.getBytes(java.nio.charset.StandardCharsets.US_ASCII);
                packetBytes = packet.length;
                long t0 = System.nanoTime();
                core.append(packet, packet.length);
                long t1 = System.nanoTime();
                TerminalRenderFrame frame = core.getRenderFrame();
                long t2 = System.nanoTime();
                TerminalImage nativeImg = frame.images.get(0);
                DotPixels.uploadNative(nativeImg.nativeGeneration, width, height, dots, sizes, glow, true);
                long t3 = System.nanoTime();
                DotPixels.blend(dots, next, next, 100);
                long t4 = System.nanoTime();
                RecordingCanvas canvas = target.begin();
                shader.beginPass();
                shader.draw(canvas, nativeImg, cellW, cellH, 0f, 1000 + (i + warmup) * 16L);
                shader.endPass();
                long t5 = System.nanoTime();
                target.present().close();
                shader.onFrameCommitted();
                long t6 = System.nanoTime();
                target.begin().drawColor(Color.BLACK);
                long t7 = System.nanoTime();
                target.present().close();
                long t8 = System.nanoTime();
                RecordingCanvas still = target.begin();
                steady.beginPass();
                steady.draw(still, nativeImg, cellW, cellH, 0f, 1000);
                steady.endPass();
                long t9 = System.nanoTime();
                target.present().close();
                steady.onFrameCommitted();
                long t10 = System.nanoTime();
                if (i < 0) continue;
                empty[i] = t8 - t7;
                settled[i] = t10 - t9;
                parse[i] = t1 - t0;
                capture[i] = t2 - t1;
                upload[i] = t3 - t2;
                blend[i] = t4 - t3;
                record[i] = t5 - t4;
                present[i] = t6 - t5;
            }
        }
        session.disposeEmulator();
        System.out.println(String.format(Locale.ROOT,
            "BENCH DOT_ENGINE_%dx%d packetKB=%d parseMs=%.3f captureMs=%.3f uploadMs=%.3f blendMs=%.3f recordMs=%.3f gpuMs=%.3f gpuSettledMs=%.3f gpuEmptyMs=%.3f | p95 parse=%.3f record=%.3f gpu=%.3f",
            width, height, packetBytes / 1024, median(parse), median(capture), median(upload), median(blend), median(record), median(present), median(settled), median(empty),
            p95(parse), p95(record), p95(present)));
        check(median(record) < 2.0, "recording a blended " + width + "x" + height + " frame stays under 2ms on the UI thread");
    }

    private static void verifyCrossSeamAndSeamless() throws Exception {
        int cols = 6, rows = 3;
        byte[] red = solid(cols, rows, 0xff0000);
        int wNonInt = (int) (cols * 10.5f);
        int hNonInt = rows * 21;
        try (Target target = new Target(wNonInt, hNonInt, false)) {
            LumaDotShader shader = new LumaDotShader();
            RecordingCanvas canvas = target.begin();
            canvas.drawColor(Color.BLACK);
            shader.beginPass();
            check(shader.draw(canvas, image(red, cols, rows, 1, 0, 48, 0, TerminalImage.EFFECT_NO_FADE),
                10.5f, 21, 0f, 1000), "5.25px d=48 shader draws");
            shader.endPass();
            float[] px48 = target.read();
            shader.onFrameCommitted();

            int sampleY = 23;
            float minR = 255f;
            for (int x = 2; x < wNonInt - 2; x++) {
                minR = Math.min(minR, at(px48, wNonInt, x, sampleY, 0));
            }
            check(minR >= 195f, "5.25px d=48 cross-seam AA prevents 3x dark beating (minR=" + minR + ")");

            float[] seamLoss = new float[4];
            int[][] spans = {{4, 6}, {9, 11}, {14, 16}, {19, 22}};
            for (int s = 0; s < 4; s++) {
                float loss = 0f;
                for (int x = spans[s][0]; x <= spans[s][1]; x++) {
                    loss += 255f - at(px48, wNonInt, x, sampleY, 0);
                }
                seamLoss[s] = loss;
            }
            float lo = Math.min(Math.min(seamLoss[0], seamLoss[1]), Math.min(seamLoss[2], seamLoss[3]));
            float hi = Math.max(Math.max(seamLoss[0], seamLoss[1]), Math.max(seamLoss[2], seamLoss[3]));
            check(hi - lo <= 6f && lo >= 48f && hi <= 60f,
                "5.25px d=48 conserves gap energy across all 4 phases: " + Arrays.toString(seamLoss));

            RecordingCanvas c50 = target.begin();
            c50.drawColor(Color.BLACK);
            shader.beginPass();
            check(shader.draw(c50, image(red, cols, rows, 2, 0, 50, 0, TerminalImage.EFFECT_NO_FADE),
                10.5f, 21, 0f, 1020), "5.25px d=50 seamless draws");
            shader.endPass();
            float[] px50 = target.read();
            shader.onFrameCommitted();
            float minSeamless = 255f;
            for (int y = 1; y < hNonInt - 1; y++) {
                for (int x = 1; x < wNonInt - 1; x++) {
                    minSeamless = Math.min(minSeamless, at(px50, wNonInt, x, y, 0));
                }
            }
            check(minSeamless >= 254.5f, "5.25px d=50 seamless solid field has zero dark gridlines (minR=" + minSeamless + ")");

            byte[] stripes = new byte[cols * rows * 24];
            for (int y = 0; y < rows * 4; y++) {
                for (int x = 0; x < cols * 2; x++) {
                    set(stripes, cols, x, y, (x & 1) == 0 ? 0xffffff : 0x000000);
                }
            }
            RecordingCanvas cEdge = target.begin();
            cEdge.drawColor(Color.BLACK);
            shader.beginPass();
            shader.draw(cEdge, image(stripes, cols, rows, 3, 0, 50, 0, TerminalImage.EFFECT_NO_FADE),
                10.5f, 21, 0f, 1040);
            shader.endPass();
            float[] pxEdge = target.read();
            shader.onFrameCommitted();
            float midEdge = at(pxEdge, wNonInt, 10, sampleY, 0);
            check(midEdge >= 180f && midEdge <= 194f,
                "5.25px d=50 blends 50/50 white-black seam in linear light (~187, got " + midEdge + ")");
        }

        int wInt = cols * 10;
        int hInt = rows * 20;
        try (Target target = new Target(wInt, hInt, false)) {
            LumaDotShader shader = new LumaDotShader();
            RecordingCanvas canvas = target.begin();
            canvas.drawColor(Color.BLACK);
            shader.beginPass();
            shader.draw(canvas, image(red, cols, rows, 1, 0, 48, 0, TerminalImage.EFFECT_NO_FADE),
                10f, 20, 0f, 1000);
            shader.endPass();
            float[] pxInt = target.read();
            shader.onFrameCommitted();
            float maxDrift = 0f;
            for (int d = 1; d < cols * 2 - 1; d++) {
                for (int o = 0; o < 5; o++) {
                    maxDrift = Math.max(maxDrift,
                        Math.abs(at(pxInt, wInt, d * 5 + o, 22, 0) - at(pxInt, wInt, 5 + o, 22, 0)));
                }
            }
            check(maxDrift <= 0.5f, "5.00px integer pitch d=48 has zero period-to-period seam drift (maxDrift=" + maxDrift + ")");
        }
    }

    private static void saveSample(File file) throws Exception {
        int cols = 36, rows = 10;
        byte[] data = new byte[cols * rows * 24];
        for (int y = 0; y < rows * 4; y++) {
            for (int x = 0; x < cols * 2; x++) {
                double distance = Math.hypot(x - 50, y - 18);
                int warm = (int) Math.max(0, 255 - distance * 9);
                boolean sky = distance >= 28;
                int block = (x / 4 + y / 4) * 6;
                set(data, cols, x, y, sky ? (20 + block / 4) << 16 | (30 + block / 3) << 8 | (70 + block)
                    : warm << 16 | (int) (warm * 0.7) << 8 | (int) Math.max(40, warm * 0.35));
            }
        }
        float cellW = 35f;
        int cellH = 70, width = (int) (cols * cellW), height = rows * cellH;
        try (Target target = new Target(width, height * 2, false)) {
            RecordingCanvas canvas = target.begin();
            canvas.drawColor(Color.BLACK);
            LumaDotShader shader = new LumaDotShader();
            shader.draw(canvas, image(data, cols, rows, 1, 26, 46, 0, 0), cellW, cellH, 0f, 1000);
            LumaDotShader merged = new LumaDotShader();
            merged.draw(canvas, image(data, cols, rows, 1, 26, 46, 0, 1), cellW, cellH, height, 1000);
            float[] pixels = target.read();
            int[] argb = new int[width * height * 2];
            for (int i = 0; i < argb.length; i++) {
                argb[i] = Color.rgb((int) pixels[i * 4], (int) pixels[i * 4 + 1], (int) pixels[i * 4 + 2]);
            }
            Bitmap bitmap = Bitmap.createBitmap(argb, width, height * 2, Bitmap.Config.ARGB_8888);
            try (FileOutputStream stream = new FileOutputStream(file)) {
                bitmap.compress(Bitmap.CompressFormat.PNG, 100, stream);
            }
        }
    }
}
