package com.termux.terminal;

import android.graphics.Bitmap;
import android.graphics.Rect;
import android.graphics.RectF;

public final class TerminalImage {
    public static final int LAYOUT_BITMAP = 0;
    public static final int LAYOUT_DOTS_2X4 = 1;
    public static final int LAYOUT_SYMBOLS_1X2 = 2;

    public static final int EFFECT_MERGE_FLAT = 1;
    public static final int EFFECT_NO_FADE = 2;
    public static final int EFFECT_ROUND = 4;
    public static final int EFFECT_HALFTONE = 8;

    public static final int SYMBOL_EMPTY = 0;
    public static final int SYMBOL_SMALL_DOT = 1;
    public static final int SYMBOL_MEDIUM_DOT = 2;
    public static final int SYMBOL_TRIANGLE_DOWN = 3;
    public static final int SYMBOL_HEART = 4;
    public static final int SYMBOL_PLUS = 5;
    public static final int SYMBOL_DIAMOND = 6;
    public static final int SYMBOL_STAR = 7;

    public final Bitmap bitmap;
    public final Rect source;
    public final RectF cells;
    public final int z;
    public final int layout;
    public final int imageId;
    public final long generation;
    public final int gridCols;
    public final int gridRows;
    public final byte[] dotData;
    public final int bgScale;
    public final int dotRadiusPct;
    public final int hdrPeak;
    public final int effects;
    public final long nativeGeneration;
    private byte[] materializedDotData;
    private TerminalImage materializedCopy;

    public TerminalImage(Bitmap bitmap, Rect source, RectF cells, int z) {
        this(bitmap, source, cells, z, LAYOUT_BITMAP, 0, 0L, 0, 0, null, 0, 0, 0, 0, 0L);
    }

    public TerminalImage(Bitmap bitmap, Rect source, RectF cells, int z,
                         int layout, int imageId, long generation,
                         int gridCols, int gridRows, byte[] dotData) {
        this(bitmap, source, cells, z, layout, imageId, generation, gridCols, gridRows, dotData, 0, 0, 0, 0, 0L);
    }

    public TerminalImage(Bitmap bitmap, Rect source, RectF cells, int z,
                         int layout, int imageId, long generation,
                         int gridCols, int gridRows, byte[] dotData,
                         int bgScale, int dotRadiusPct, int hdrPeak, int effects) {
        this(bitmap, source, cells, z, layout, imageId, generation, gridCols, gridRows, dotData,
            bgScale, dotRadiusPct, hdrPeak, effects, 0L);
    }

    public TerminalImage(Bitmap bitmap, Rect source, RectF cells, int z,
                         int layout, int imageId, long generation,
                         int gridCols, int gridRows, byte[] dotData,
                         int bgScale, int dotRadiusPct, int hdrPeak, int effects,
                         long nativeGeneration) {
        this.bitmap = bitmap;
        this.source = new Rect(source);
        this.cells = new RectF(cells);
        this.z = z;
        this.layout = layout;
        this.imageId = imageId;
        this.generation = generation;
        this.gridCols = gridCols;
        this.gridRows = gridRows;
        this.dotData = dotData;
        this.bgScale = bgScale;
        this.dotRadiusPct = dotRadiusPct;
        this.hdrPeak = hdrPeak;
        this.effects = effects;
        this.nativeGeneration = nativeGeneration;
    }

    public boolean isNativeGrid() {
        return layout != LAYOUT_BITMAP;
    }

    public boolean hasDotPixels() {
        return dotData != null || nativeGeneration != 0L;
    }

    private int expectedDotBytes() {
        if (gridCols <= 0 || gridRows <= 0) return 0;
        long bytes;
        if (layout == LAYOUT_DOTS_2X4) {
            bytes = 24L * gridCols * gridRows;
        } else if (layout == LAYOUT_SYMBOLS_1X2) {
            bytes = 8L * gridCols * gridRows;
        } else {
            return 0;
        }
        return bytes > 0L && bytes <= 4L * 1024 * 1024 ? (int) bytes : 0;
    }

    public byte[] readDotData() {
        if (dotData != null) return dotData;
        byte[] cached = materializedDotData;
        if (cached != null) return cached;
        if (nativeGeneration == 0L) return null;
        int expected = expectedDotBytes();
        if (expected <= 0) return null;
        byte[] copy = DotPixels.readNative(nativeGeneration, expected);
        if (copy != null) materializedDotData = copy;
        return copy;
    }

    public TerminalImage withMaterializedDotData() {
        if (dotData != null) return this;
        TerminalImage cached = materializedCopy;
        if (cached != null) return cached;
        byte[] data = readDotData();
        if (data == null) return null;
        TerminalImage copy = new TerminalImage(bitmap, source, cells, z, layout, imageId, generation,
            gridCols, gridRows, data, bgScale, dotRadiusPct, hdrPeak, effects, nativeGeneration);
        materializedCopy = copy;
        return copy;
    }
}
