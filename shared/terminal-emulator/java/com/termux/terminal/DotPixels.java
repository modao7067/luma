package com.termux.terminal;

import android.graphics.Bitmap;
import io.github.modao7067.luma.ghostty.GhosttyNative;

public final class DotPixels {

    private static volatile boolean sLoaded;

    static {
        try {
            ensureLoaded();
        } catch (UnsatisfiedLinkError ignored) {
        }
    }

    private DotPixels() {}

    private static void ensureLoaded() {
        if (sLoaded) return;
        synchronized (DotPixels.class) {
            if (sLoaded) return;
            try {
                GhosttyNative.loadLibrary();
                sLoaded = true;
            } catch (UnsatisfiedLinkError e) {
                try {
                    GhosttyNative.ping();
                    sLoaded = true;
                } catch (UnsatisfiedLinkError ignored) {
                    throw e;
                }
            }
        }
    }

    public static float upload(byte[] data, int width, int height, Bitmap dots, Bitmap sizes, Bitmap glow) {
        ensureLoaded();
        return uploadBytes(data, width, height, dots, sizes, glow, glow != null);
    }

    public static float upload(byte[] data, int width, int height, Bitmap dots, Bitmap sizes, Bitmap glow,
                               boolean needBrightness) {
        ensureLoaded();
        return uploadBytes(data, width, height, dots, sizes, glow, needBrightness);
    }

    private static native float uploadBytes(byte[] data, int width, int height, Bitmap dots, Bitmap sizes, Bitmap glow,
                                            boolean needBrightness);

    public static native float uploadNative(long generation, int width, int height, Bitmap dots, Bitmap sizes, Bitmap glow,
                                            boolean needBrightness);

    public static native byte[] readNative(long generation, int expectedLength);

    public static native boolean blend(Bitmap from, Bitmap to, Bitmap out, int weight);
}
