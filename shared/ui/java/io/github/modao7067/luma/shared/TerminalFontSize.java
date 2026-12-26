package io.github.modao7067.luma.shared;

final class TerminalFontSize {
    static final float DEFAULT = 11f;
    static final int ALIGN_DOT_PITCH_FLAG = 0x10000;
    private static final int MAX_PIXELS = 256;

    private TerminalFontSize() {}

    private static int minPixels(float density) {
        return Math.max(1, (int) (4f * density));
    }

    static float clamp(float size, float density) {
        if (!Float.isFinite(size) || size <= 0f) size = DEFAULT;
        return (float) Math.max(minPixels(density) / (double) density,
                Math.min(MAX_PIXELS / (double) density, size));
    }

    static float scale(float size, float factor, float density) {
        size = clamp(size, density);
        if (!Float.isFinite(factor) || factor <= 0f) return size;
        double scaled = size * (double) factor;
        return (float) Math.max(minPixels(density) / (double) density,
                Math.min(MAX_PIXELS / (double) density, scaled));
    }

    static int pixels(float size, float density) {
        return Math.max(minPixels(density), Math.min(MAX_PIXELS,
                Math.round(clamp(size, density) * density)));
    }

    static int stepPixels(int currentPx, int deltaPx, float density) {
        return Math.max(minPixels(density), Math.min(MAX_PIXELS, currentPx + deltaPx));
    }

    static int pixelsForColumns(int viewWidthPx, int targetCols, float density) {
        int minPx = minPixels(density);
        if (viewWidthPx <= 0 || targetCols <= 0 || targetCols == Integer.MAX_VALUE) return minPx;
        boolean alignDotPitch = (targetCols & ALIGN_DOT_PITCH_FLAG) != 0;
        int wantCols = targetCols & 0xFFFF;
        if (wantCols <= 0) return minPx;
        int bestAny = minPx;
        int bestAligned = 0;
        for (int px = minPx; px <= MAX_PIXELS; px++) {
            int lineSpacing = Math.max(2, Math.round(px * 1.25f));
            float colWidth = lineSpacing * 0.5f;
            int cols = (int) (viewWidthPx / colWidth);
            if (cols >= wantCols) {
                bestAny = px;
                if (alignDotPitch && (lineSpacing & 3) == 0) bestAligned = px;
            } else {
                break;
            }
        }
        return (alignDotPitch && bestAligned > 0) ? bestAligned : bestAny;
    }
}
