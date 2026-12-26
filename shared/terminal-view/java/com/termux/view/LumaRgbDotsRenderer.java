package com.termux.view;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PorterDuff;
import android.util.LruCache;

import com.termux.terminal.TerminalImage;

import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;

final class LumaRgbDotsRenderer {

    private static final int DEFAULT_DOT_RADIUS_PCT = 34;
    private static final int MAX_TILE_WIDTH_PX = 2048;
    private static final int BAND_CACHE_BUDGET_BYTES = 16 * 1024 * 1024;
    private static final int DYNAMIC_BUDGET_BYTES = 64 * 1024 * 1024;
    private static final int PHASE_COUNT = 8;
    private static final int SYMBOL_SLOTS = TerminalImage.SYMBOL_STAR + 1;

    private final Paint mBlitPaint = new Paint();
    private final Paint mStampPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path mStampPath = new Path();

    private final LruCache<BandKey, Bitmap> mBandCache = new LruCache<BandKey, Bitmap>(BAND_CACHE_BUDGET_BYTES) {
        @Override
        protected int sizeOf(BandKey key, Bitmap value) {
            return Math.max(1, value.getAllocationByteCount());
        }
    };
    private final HashMap<Integer, Long> mLastGenerations = new HashMap<>();
    private final HashSet<Integer> mDynamicImageIds = new HashSet<>();
    private final LruCache<BandKey, DynamicBand> mDynamicBands =
        new LruCache<BandKey, DynamicBand>(DYNAMIC_BUDGET_BYTES) {
            @Override protected int sizeOf(BandKey key, DynamicBand band) {
                return band.reservation;
            }
        };
    private int mDynamicBitmapCreationCount;
    private long mPassSeq;
    private long mCommittedPass;
    private boolean mInPass;
    private boolean mDrewDynamicInPass;

    private int mStampCellWidthBits;
    private int mStampCellHeight;
    private int mStampDotRadiusPct = DEFAULT_DOT_RADIUS_PCT;
    private final AlphaStamp[] mDotStamps = new AlphaStamp[PHASE_COUNT * PHASE_COUNT];
    private final AlphaStamp[][] mSymbolStamps = new AlphaStamp[SYMBOL_SLOTS][];

    private int[] mScratchPixels;
    private Bitmap mStampBitmap;
    private Canvas mStampCanvas;
    private int[] mStampPixels;

    LumaRgbDotsRenderer() {
        mStampPaint.setStyle(Paint.Style.FILL);
        mStampPaint.setColor(Color.WHITE);
    }

    private static final class AlphaStamp {
        final int offsetX;
        final int offsetY;
        final int width;
        final int height;
        final byte[] alpha;

        AlphaStamp(int offsetX, int offsetY, int width, int height, byte[] alpha) {
            this.offsetX = offsetX;
            this.offsetY = offsetY;
            this.width = width;
            this.height = height;
            this.alpha = alpha;
        }
    }

    private static final class BandKey {
        final int imageId;
        final long generation;
        final int layout;
        final int gridCols;
        final int gridRows;
        final int bandRowStart;
        final int tileColStart;
        final int phaseX;
        final int phaseY;
        final int cellWidthBits;
        final int cellHeight;
        final int bgScale;
        final int dotRadiusPct;
        final int effects;
        final int hash;

        BandKey(int imageId, long generation, int layout, int gridCols, int gridRows,
                int bandRowStart, int tileColStart, int phaseX, int phaseY,
                int cellWidthBits, int cellHeight, int bgScale, int dotRadiusPct, int effects) {
            this.imageId = imageId;
            this.generation = generation;
            this.layout = layout;
            this.gridCols = gridCols;
            this.gridRows = gridRows;
            this.bandRowStart = bandRowStart;
            this.tileColStart = tileColStart;
            this.phaseX = phaseX;
            this.phaseY = phaseY;
            this.cellWidthBits = cellWidthBits;
            this.cellHeight = cellHeight;
            this.bgScale = bgScale;
            this.dotRadiusPct = dotRadiusPct;
            this.effects = effects;
            int h = imageId;
            h = 31 * h + Long.hashCode(generation);
            h = 31 * h + layout;
            h = 31 * h + gridCols;
            h = 31 * h + gridRows;
            h = 31 * h + bandRowStart;
            h = 31 * h + tileColStart;
            h = 31 * h + ((phaseX << 3) | phaseY);
            h = 31 * h + cellWidthBits;
            h = 31 * h + cellHeight;
            h = 31 * h + bgScale;
            h = 31 * h + dotRadiusPct;
            h = 31 * h + effects;
            this.hash = h;
        }

        @Override
        public int hashCode() {
            return hash;
        }

        @Override
        public boolean equals(Object obj) {
            if (this == obj) return true;
            if (!(obj instanceof BandKey)) return false;
            BandKey o = (BandKey) obj;
            return imageId == o.imageId
                && generation == o.generation
                && layout == o.layout
                && gridCols == o.gridCols
                && gridRows == o.gridRows
                && bandRowStart == o.bandRowStart
                && tileColStart == o.tileColStart
                && phaseX == o.phaseX
                && phaseY == o.phaseY
                && cellWidthBits == o.cellWidthBits
                && cellHeight == o.cellHeight
                && bgScale == o.bgScale
                && dotRadiusPct == o.dotRadiusPct
                && effects == o.effects;
        }
    }

    private static final class DynamicBand {
        final Bitmap[] bitmaps = new Bitmap[3];
        final long[] lastDrawnPass = new long[3];
        final int reservation;

        DynamicBand(int width, int height) {
            reservation = Math.max(1, (int) Math.min(Integer.MAX_VALUE, (long) width * height * 4 * bitmaps.length));
        }

        int width;
        int height;
        long generation;
        int lastDrawnSlot = -1;
        int nextWriteSlot;
        boolean rendered;
    }

    void beginPass(long passSeq) {
        mInPass = true;
        mPassSeq = Math.max(mPassSeq + 1L, passSeq);
        mDrewDynamicInPass = false;
    }

    void endPass() {
        mInPass = false;
    }

    long lastPassSeq() {
        return mPassSeq;
    }

    boolean drewDynamicInLastPass() {
        return mDrewDynamicInPass;
    }

    boolean hasDynamicBands() {
        return mDynamicBands.size() > 0;
    }

    boolean touchActivePass(long passSeq) {
        if (mDynamicBands.size() == 0) return false;
        mPassSeq = Math.max(mPassSeq + 1L, passSeq);
        boolean touched = false;
        for (DynamicBand band : mDynamicBands.snapshot().values()) {
            if (band.rendered && band.lastDrawnSlot >= 0) {
                band.lastDrawnPass[band.lastDrawnSlot] = mPassSeq;
                touched = true;
            }
        }
        return touched;
    }

    void onFrameCommitted(long passSeq) {
        if (passSeq > mCommittedPass) mCommittedPass = passSeq;
    }

    void clearBandsIfNonEmpty() {
        if (mBandCache.size() > 0) {
            mBandCache.evictAll();
        }
        mDynamicBands.evictAll();
        mDynamicImageIds.clear();
        mLastGenerations.clear();
        mScratchPixels = null;
        mDrewDynamicInPass = false;
        mInPass = false;
    }

    void retainActiveImages(List<TerminalImage> images) {
        if (images == null || images.isEmpty()) {
            clearBandsIfNonEmpty();
            return;
        }
        final int imageCount = images.size();
        if (mBandCache.size() > 0) {
            for (BandKey key : mBandCache.snapshot().keySet()) {
                boolean alive = false;
                for (int i = 0; i < imageCount; i++) {
                    TerminalImage img = images.get(i);
                    if (img.isNativeGrid()
                            && img.imageId == key.imageId
                            && img.generation == key.generation
                            && img.layout == key.layout
                            && img.gridCols == key.gridCols
                            && img.gridRows == key.gridRows
                            && normalizeBgScale(img.bgScale) == key.bgScale
                            && normalizeDotRadiusPct(img.dotRadiusPct) == key.dotRadiusPct
                            && img.effects == key.effects) {
                        alive = true;
                        break;
                    }
                }
                if (!alive) {
                    mBandCache.remove(key);
                }
            }
        }
        for (Iterator<Integer> iterator = mDynamicImageIds.iterator(); iterator.hasNext();) {
            int id = iterator.next();
            if (!containsActiveImage(images, imageCount, id)) {
                iterator.remove();
                for (BandKey key : mDynamicBands.snapshot().keySet()) {
                    if (key.imageId == id) mDynamicBands.remove(key);
                }
            }
        }
        for (Iterator<Integer> iterator = mLastGenerations.keySet().iterator(); iterator.hasNext();) {
            if (!containsActiveImage(images, imageCount, iterator.next())) {
                iterator.remove();
            }
        }
        if (mBandCache.size() == 0 && mDynamicBands.size() == 0) {
            mScratchPixels = null;
        }
    }

    private static boolean containsActiveImage(List<TerminalImage> images, int imageCount, int imageId) {
        for (int i = 0; i < imageCount; i++) {
            TerminalImage image = images.get(i);
            if (image.isNativeGrid() && image.imageId == imageId) return true;
        }
        return false;
    }

    private void evictStaticBands(int imageId) {
        for (BandKey key : mBandCache.snapshot().keySet()) {
            if (key.imageId == imageId) {
                mBandCache.remove(key);
            }
        }
        if (mBandCache.size() == 0 && mDynamicBands.size() == 0) {
            mScratchPixels = null;
        }
    }

    void clear() {
        clearBandsIfNonEmpty();
        clearStampCaches();
        if (mStampBitmap != null) {
            mStampBitmap.recycle();
            mStampBitmap = null;
        }
        mStampCanvas = null;
        mStampPixels = null;
    }

    private static int normalizeBgScale(int bgScale) {
        return Math.max(0, Math.min(64, bgScale));
    }

    private static int normalizeDotRadiusPct(int dotRadiusPct) {
        return (dotRadiusPct >= 20 && dotRadiusPct <= 50) ? dotRadiusPct : DEFAULT_DOT_RADIUS_PCT;
    }

    private void clearStampCaches() {
        Arrays.fill(mDotStamps, null);
        Arrays.fill(mSymbolStamps, null);
    }

    void draw(Canvas canvas, TerminalImage image, float cellWidth, int cellHeight,
              int topInset, float clipTop, float clipBottom, int viewportColumns) {
        if (image == null || !image.isNativeGrid() || image.dotData == null) return;
        final int gridCols = image.gridCols;
        final int gridRows = image.gridRows;
        if (gridCols <= 0 || gridRows <= 0 || cellWidth <= 0f || cellHeight <= 0) return;

        final int layout = image.layout;
        final long expectedBytes;
        if (layout == TerminalImage.LAYOUT_DOTS_2X4) {
            expectedBytes = (long) gridCols * (long) gridRows * 24L;
        } else if (layout == TerminalImage.LAYOUT_SYMBOLS_1X2) {
            expectedBytes = (long) gridCols * (long) gridRows * 8L;
        } else {
            return;
        }
        if (image.dotData.length < expectedBytes) return;

        final Long previousGeneration = mLastGenerations.get(image.imageId);
        boolean dynamic = mDynamicImageIds.contains(image.imageId);
        if (!dynamic && previousGeneration != null
                && previousGeneration.longValue() != image.generation) {
            evictStaticBands(image.imageId);
            mDynamicImageIds.add(image.imageId);
            dynamic = true;
        }
        mLastGenerations.put(image.imageId, image.generation);

        final float clipRight = viewportColumns * cellWidth;
        if (clipBottom <= clipTop || clipRight <= 0f) return;

        final float originX = image.cells.left * cellWidth;
        final float originY = topInset + image.cells.top * cellHeight;

        final int firstRow = Math.max(0, (int) Math.floor((clipTop - originY) / cellHeight));
        final int endRow = Math.min(gridRows, (int) Math.ceil((clipBottom - originY) / cellHeight));
        if (firstRow >= endRow) return;

        final int firstCol = Math.max(0, (int) Math.floor(-originX / cellWidth));
        final int endCol = Math.min(gridCols, (int) Math.ceil((clipRight - originX) / cellWidth));
        if (firstCol >= endCol) return;

        final int bgScale = normalizeBgScale(image.bgScale);
        final int effRadiusPct = normalizeDotRadiusPct(image.dotRadiusPct);
        final float dotRadiusRatio = effRadiusPct * 0.01f;

        final int cellWidthBits = Float.floatToIntBits(cellWidth);
        if (mStampCellWidthBits != cellWidthBits || mStampCellHeight != cellHeight) {
            clearStampCaches();
            mStampCellWidthBits = cellWidthBits;
            mStampCellHeight = cellHeight;
            mStampDotRadiusPct = effRadiusPct;
        } else if (mStampDotRadiusPct != effRadiusPct) {
            Arrays.fill(mDotStamps, null);
            mStampDotRadiusPct = effRadiusPct;
        }

        final int bandRows = bandRowsFor(cellHeight);
        final int tileCols = tileColsFor(cellWidth);
        final int startBand = (firstRow / bandRows) * bandRows;
        final int startTile = (firstCol / tileCols) * tileCols;

        final boolean hardware = canvas.isHardwareAccelerated();
        final long currentPass = hardware ? (mInPass ? mPassSeq : ++mPassSeq) : 0L;

        for (int bandRow = startBand; bandRow < endRow; bandRow += bandRows) {
            final int rowCount = Math.min(bandRows, gridRows - bandRow);
            final double bandOriginY = (double) originY + (double) bandRow * cellHeight;
            final long eighthY = Math.round(bandOriginY * 8.0);
            final int drawY = (int) Math.floorDiv(eighthY, 8L);
            final int phaseY = Math.floorMod(eighthY, 8);
            final float fracY = phaseY * 0.125f;

            for (int tileCol = startTile; tileCol < endCol; tileCol += tileCols) {
                final int colCount = Math.min(tileCols, gridCols - tileCol);
                final double tileOriginX = (double) originX + (double) tileCol * cellWidth;
                final long eighthX = Math.round(tileOriginX * 8.0);
                final int drawX = (int) Math.floorDiv(eighthX, 8L);
                final int phaseX = Math.floorMod(eighthX, 8);
                final float fracX = phaseX * 0.125f;

                Bitmap band;
                if (dynamic) {
                    BandKey key = new BandKey(image.imageId, 0,
                        layout, gridCols, gridRows, bandRow, tileCol,
                        phaseX, phaseY, cellWidthBits, cellHeight, bgScale, effRadiusPct, image.effects);
                    DynamicBand dynamicBand = mDynamicBands.get(key);
                    if (dynamicBand == null) {
                        dynamicBand = new DynamicBand((int) Math.ceil(fracX + colCount * cellWidth),
                            (int) Math.ceil(fracY + rowCount * cellHeight));
                        mDynamicBands.put(key, dynamicBand);
                    }
                    band = rasterizeDynamicBand(
                        dynamicBand, image, layout, gridCols, bandRow, rowCount, tileCol, colCount,
                        fracX, fracY, cellWidth, cellHeight, bgScale, dotRadiusRatio, hardware, currentPass);
                } else {
                    BandKey key = new BandKey(
                        image.imageId, image.generation, layout, gridCols, gridRows,
                        bandRow, tileCol, phaseX, phaseY, cellWidthBits, cellHeight, bgScale, effRadiusPct,
                        image.effects);
                    band = mBandCache.get(key);
                    if (band == null) {
                        band = rasterizeBand(
                            image, layout, gridCols, bandRow, rowCount, tileCol, colCount,
                            fracX, fracY, cellWidth, cellHeight, bgScale, dotRadiusRatio);
                        if (band != null) {
                            mBandCache.put(key, band);
                        }
                    }
                }
                if (band == null) continue;
                canvas.drawBitmap(band, drawX, drawY, mBlitPaint);
            }
        }
    }

    private static int bandRowsFor(int cellHeight) {
        if (cellHeight <= 24) return 16;
        if (cellHeight <= 48) return 8;
        return 4;
    }

    private static int tileColsFor(float cellWidth) {
        return Math.max(1, (int) (MAX_TILE_WIDTH_PX / Math.max(1f, cellWidth)));
    }

    private Bitmap rasterizeBand(TerminalImage image, int layout, int gridCols,
                                 int bandRowStart, int bandRowCount,
                                 int tileColStart, int tileColCount,
                                 float fracX, float fracY,
                                 float cellWidth, int cellHeight,
                                 int bgScale, float dotRadiusRatio) {
        final int bandWidth = Math.max(1, (int) Math.ceil(fracX + tileColCount * cellWidth));
        final int bandHeight = Math.max(1, (int) Math.ceil(fracY + bandRowCount * cellHeight));
        final long pixelCountLong = (long) bandWidth * (long) bandHeight;
        if (pixelCountLong <= 0 || pixelCountLong > (BAND_CACHE_BUDGET_BYTES / 4L)) return null;
        final int pixelCount = (int) pixelCountLong;

        int[] pixels = mScratchPixels;
        if (pixels == null || pixels.length < pixelCount) {
            try {
                pixels = new int[pixelCount];
            } catch (OutOfMemoryError ignored) {
                return null;
            }
            mScratchPixels = pixels;
        } else {
            Arrays.fill(pixels, 0, pixelCount, 0);
        }

        rasterizeBandContent(
            pixels, bandWidth, bandHeight, image, layout, gridCols,
            bandRowStart, bandRowCount, tileColStart, tileColCount,
            fracX, fracY, cellWidth, cellHeight, bgScale, dotRadiusRatio);

        Bitmap bitmap;
        try {
            bitmap = Bitmap.createBitmap(bandWidth, bandHeight, Bitmap.Config.ARGB_8888);
        } catch (OutOfMemoryError ignored) {
            return null;
        }
        bitmap.setPixels(pixels, 0, bandWidth, 0, 0, bandWidth, bandHeight);
        bitmap.prepareToDraw();
        return bitmap;
    }

    private Bitmap rasterizeDynamicBand(DynamicBand band, TerminalImage image, int layout, int gridCols,
                                        int bandRowStart, int bandRowCount,
                                        int tileColStart, int tileColCount,
                                        float fracX, float fracY,
                                        float cellWidth, int cellHeight,
                                        int bgScale, float dotRadiusRatio,
                                        boolean hardware, long currentPass) {
        final int bandWidth = Math.max(1, (int) Math.ceil(fracX + tileColCount * cellWidth));
        final int bandHeight = Math.max(1, (int) Math.ceil(fracY + bandRowCount * cellHeight));
        final long pixelCountLong = (long) bandWidth * (long) bandHeight;
        if (pixelCountLong <= 0 || pixelCountLong > (BAND_CACHE_BUDGET_BYTES / 4L)) return null;
        final int pixelCount = (int) pixelCountLong;
        if (band.rendered && band.generation == image.generation
                && band.width == bandWidth && band.height == bandHeight) {
            if (hardware && band.lastDrawnSlot >= 0) {
                band.lastDrawnPass[band.lastDrawnSlot] = currentPass;
                mDrewDynamicInPass = true;
            }
            return band.bitmaps[band.lastDrawnSlot];
        }

        if (mScratchPixels == null || mScratchPixels.length < pixelCount) {
            try {
                mScratchPixels = new int[pixelCount];
            } catch (OutOfMemoryError ignored) {
                return null;
            }
        }

        int writeSlot = -1;
        if (!hardware) {
            writeSlot = band.nextWriteSlot;
        } else {
            for (int step = 0; step < band.bitmaps.length; step++) {
                int slot = (band.nextWriteSlot + step) % band.bitmaps.length;
                if (band.bitmaps[slot] == null || band.lastDrawnPass[slot] <= mCommittedPass) {
                    writeSlot = slot;
                    break;
                }
            }
        }

        Arrays.fill(mScratchPixels, 0, pixelCount, 0);
        rasterizeBandContent(
            mScratchPixels, bandWidth, bandHeight, image, layout, gridCols,
            bandRowStart, bandRowCount, tileColStart, tileColCount,
            fracX, fracY, cellWidth, cellHeight, bgScale, dotRadiusRatio);

        if (writeSlot < 0) {
            Bitmap transientBitmap;
            try {
                transientBitmap = Bitmap.createBitmap(bandWidth, bandHeight, Bitmap.Config.ARGB_8888);
            } catch (OutOfMemoryError ignored) {
                return band.rendered && band.lastDrawnSlot >= 0 ? band.bitmaps[band.lastDrawnSlot] : null;
            }
            transientBitmap.setPixels(mScratchPixels, 0, bandWidth, 0, 0, bandWidth, bandHeight);
            return transientBitmap;
        }

        Bitmap bitmap = band.bitmaps[writeSlot];
        if (bitmap == null || bitmap.getWidth() != bandWidth || bitmap.getHeight() != bandHeight) {
            try {
                bitmap = Bitmap.createBitmap(bandWidth, bandHeight, Bitmap.Config.ARGB_8888);
            } catch (OutOfMemoryError ignored) {
                return null;
            }
            band.bitmaps[writeSlot] = bitmap;
            mDynamicBitmapCreationCount++;
        }
        bitmap.setPixels(mScratchPixels, 0, bandWidth, 0, 0, bandWidth, bandHeight);
        band.width = bandWidth;
        band.height = bandHeight;
        band.generation = image.generation;
        band.lastDrawnSlot = writeSlot;
        band.lastDrawnPass[writeSlot] = hardware ? currentPass : 0L;
        band.nextWriteSlot = (writeSlot + 1) % band.bitmaps.length;
        band.rendered = true;
        if (hardware) mDrewDynamicInPass = true;
        return bitmap;
    }

    private void rasterizeBandContent(int[] pixels, int bandWidth, int bandHeight,
                                      TerminalImage image, int layout, int gridCols,
                                      int bandRowStart, int bandRowCount,
                                      int tileColStart, int tileColCount,
                                      float fracX, float fracY,
                                      float cellWidth, int cellHeight,
                                      int bgScale, float dotRadiusRatio) {
        if (layout == TerminalImage.LAYOUT_DOTS_2X4) {
            rasterizeDots2x4(
                pixels, bandWidth, bandHeight, image.dotData, gridCols,
                bandRowStart, bandRowCount, tileColStart, tileColCount,
                fracX, fracY, cellWidth, cellHeight, bgScale, dotRadiusRatio, image.effects);
        } else {
            rasterizeSymbols1x2(
                pixels, bandWidth, bandHeight, image.dotData, gridCols,
                bandRowStart, bandRowCount, tileColStart, tileColCount,
                fracX, fracY, cellWidth, cellHeight, bgScale);
        }
    }

    private void rasterizeDots2x4(int[] pixels, int bufW, int bufH, byte[] data, int gridCols,
                                  int bandRowStart, int bandRowCount,
                                  int tileColStart, int tileColCount,
                                  float fracX, float fracY,
                                  float cellWidth, int cellHeight,
                                  int bgScale, float dotRadiusRatio, int effects) {
        final int dotsWidth = gridCols * 2;
        final float stepX = cellWidth * 0.5f;
        final float stepY = cellHeight * 0.25f;
        final float radius = Math.max(0.8f, Math.min(stepX, stepY) * dotRadiusRatio);

        final int dyStart = bandRowStart * 4;
        final int dyCount = bandRowCount * 4;
        final int dxStart = tileColStart * 2;
        final int dxCount = tileColCount * 2;

        final boolean seamlessSquare = dotRadiusRatio >= 0.495f
            && (effects & (TerminalImage.EFFECT_ROUND | TerminalImage.EFFECT_MERGE_FLAT
                | TerminalImage.EFFECT_HALFTONE)) == 0;
        if (seamlessSquare) {
            for (int localDy = 0; localDy < dyCount; localDy++) {
                final int y0 = Math.max(0, Math.round(fracY + localDy * stepY));
                final int y1 = Math.min(bufH, Math.round(fracY + (localDy + 1) * stepY));
                if (y0 >= y1) continue;
                final int dy = dyStart + localDy;
                final int rowByteBase = (dy * dotsWidth + dxStart) * 3;
                for (int localDx = 0; localDx < dxCount; localDx++) {
                    final int x0 = Math.max(0, Math.round(fracX + localDx * stepX));
                    final int x1 = Math.min(bufW, Math.round(fracX + (localDx + 1) * stepX));
                    if (x0 >= x1) continue;
                    final int off = rowByteBase + localDx * 3;
                    final int color = 0xFF000000
                        | ((data[off] & 0xFF) << 16)
                        | ((data[off + 1] & 0xFF) << 8)
                        | (data[off + 2] & 0xFF);
                    for (int py = y0; py < y1; py++) {
                        Arrays.fill(pixels, py * bufW + x0, py * bufW + x1, color);
                    }
                }
            }
            return;
        }

        if (bgScale > 0) {
            for (int localDy = 0; localDy < dyCount; localDy++) {
                final int y0 = Math.max(0, Math.round(fracY + localDy * stepY));
                final int y1 = Math.min(bufH, Math.round(fracY + (localDy + 1) * stepY));
                if (y0 >= y1) continue;
                final int dy = dyStart + localDy;
                final int rowByteBase = (dy * dotsWidth + dxStart) * 3;
                for (int localDx = 0; localDx < dxCount; localDx++) {
                    final int x0 = Math.max(0, Math.round(fracX + localDx * stepX));
                    final int x1 = Math.min(bufW, Math.round(fracX + (localDx + 1) * stepX));
                    if (x0 >= x1) continue;
                    final int off = rowByteBase + localDx * 3;
                    final int bgColor = 0xFF000000
                        | ((((data[off] & 0xFF) * bgScale) >>> 8) << 16)
                        | ((((data[off + 1] & 0xFF) * bgScale) >>> 8) << 8)
                        | (((data[off + 2] & 0xFF) * bgScale) >>> 8);
                    for (int py = y0; py < y1; py++) {
                        Arrays.fill(pixels, py * bufW + x0, py * bufW + x1, bgColor);
                    }
                }
            }
        }

        for (int localDy = 0; localDy < dyCount; localDy++) {
            final int dy = dyStart + localDy;
            final double cy = (double) fracY + (localDy + 0.5) * stepY;
            final long eighthY = Math.round(cy * 8.0);
            final int baseY = (int) Math.floorDiv(eighthY, 8L);
            final int phaseY = Math.floorMod(eighthY, 8);
            final int rowByteBase = (dy * dotsWidth + dxStart) * 3;

            for (int localDx = 0; localDx < dxCount; localDx++) {
                final int off = rowByteBase + localDx * 3;
                final int rgb = ((data[off] & 0xFF) << 16)
                    | ((data[off + 1] & 0xFF) << 8)
                    | (data[off + 2] & 0xFF);
                final double cx = (double) fracX + (localDx + 0.5) * stepX;
                final long eighthX = Math.round(cx * 8.0);
                final int baseX = (int) Math.floorDiv(eighthX, 8L);
                final int phaseX = Math.floorMod(eighthX, 8);

                final AlphaStamp stamp = getDotStamp(phaseX, phaseY, radius);
                if (stamp != null) {
                    blitStamp(pixels, bufW, bufH, baseX, baseY, stamp, rgb);
                }
            }
        }
    }

    private void rasterizeSymbols1x2(int[] pixels, int bufW, int bufH, byte[] data, int gridCols,
                                     int bandRowStart, int bandRowCount,
                                     int tileColStart, int tileColCount,
                                     float fracX, float fracY,
                                     float cellWidth, int cellHeight,
                                     int bgScale) {
        final float subW = cellWidth;
        final float subH = cellHeight * 0.5f;
        final float subSize = Math.min(subW, subH);

        final int syStart = bandRowStart * 2;
        final int syCount = bandRowCount * 2;

        if (bgScale > 0) {
            for (int localSy = 0; localSy < syCount; localSy++) {
                final int y0 = Math.max(0, Math.round(fracY + localSy * subH));
                final int y1 = Math.min(bufH, Math.round(fracY + (localSy + 1) * subH));
                if (y0 >= y1) continue;
                final int sy = syStart + localSy;
                final int rowByteBase = (sy * gridCols + tileColStart) * 4;
                for (int localSx = 0; localSx < tileColCount; localSx++) {
                    final int x0 = Math.max(0, Math.round(fracX + localSx * subW));
                    final int x1 = Math.min(bufW, Math.round(fracX + (localSx + 1) * subW));
                    if (x0 >= x1) continue;
                    final int off = rowByteBase + localSx * 4;
                    final int bgColor = 0xFF000000
                        | ((((data[off + 1] & 0xFF) * bgScale) >>> 8) << 16)
                        | ((((data[off + 2] & 0xFF) * bgScale) >>> 8) << 8)
                        | (((data[off + 3] & 0xFF) * bgScale) >>> 8);
                    for (int py = y0; py < y1; py++) {
                        Arrays.fill(pixels, py * bufW + x0, py * bufW + x1, bgColor);
                    }
                }
            }
        }

        for (int localSy = 0; localSy < syCount; localSy++) {
            final int sy = syStart + localSy;
            final double cy = (double) fracY + (localSy + 0.5) * subH;
            final long eighthY = Math.round(cy * 8.0);
            final int baseY = (int) Math.floorDiv(eighthY, 8L);
            final int phaseY = Math.floorMod(eighthY, 8);
            final int rowByteBase = (sy * gridCols + tileColStart) * 4;

            for (int localSx = 0; localSx < tileColCount; localSx++) {
                final int off = rowByteBase + localSx * 4;
                final int symId = data[off] & 0xFF;
                if (symId <= TerminalImage.SYMBOL_EMPTY || symId > TerminalImage.SYMBOL_STAR) {
                    continue;
                }
                final int rgb = ((data[off + 1] & 0xFF) << 16)
                    | ((data[off + 2] & 0xFF) << 8)
                    | (data[off + 3] & 0xFF);
                final double cx = (double) fracX + (localSx + 0.5) * subW;
                final long eighthX = Math.round(cx * 8.0);
                final int baseX = (int) Math.floorDiv(eighthX, 8L);
                final int phaseX = Math.floorMod(eighthX, 8);

                final AlphaStamp stamp = getSymbolStamp(symId, phaseX, phaseY, subSize);
                if (stamp != null) {
                    blitStamp(pixels, bufW, bufH, baseX, baseY, stamp, rgb);
                }
            }
        }
    }

    private AlphaStamp getDotStamp(int phaseX, int phaseY, float radius) {
        final int idx = (phaseY << 3) | phaseX;
        AlphaStamp stamp = mDotStamps[idx];
        if (stamp != null) return stamp;

        final int extent = (int) Math.ceil(radius) + 2;
        final int dim = extent * 2 + 1;
        ensureStampScratch(dim);
        mStampCanvas.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR);
        mStampCanvas.drawCircle(extent + phaseX * 0.125f, extent + phaseY * 0.125f, radius, mStampPaint);
        stamp = extractAlphaStamp(dim, extent);
        mDotStamps[idx] = stamp;
        return stamp;
    }

    private AlphaStamp getSymbolStamp(int symId, int phaseX, int phaseY, float subSize) {
        AlphaStamp[] table = mSymbolStamps[symId];
        if (table == null) {
            table = new AlphaStamp[PHASE_COUNT * PHASE_COUNT];
            mSymbolStamps[symId] = table;
        }
        final int idx = (phaseY << 3) | phaseX;
        AlphaStamp stamp = table[idx];
        if (stamp != null) return stamp;

        final float h = subSize * 0.5f;
        final int extent = (int) Math.ceil(h) + 2;
        final int dim = extent * 2 + 1;
        ensureStampScratch(dim);
        mStampCanvas.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR);

        final float cx = extent + phaseX * 0.125f;
        final float cy = extent + phaseY * 0.125f;
        drawSymbolShape(mStampCanvas, symId, cx, cy, subSize, h);

        stamp = extractAlphaStamp(dim, extent);
        table[idx] = stamp;
        return stamp;
    }

    private void drawSymbolShape(Canvas canvas, int symId, float cx, float cy, float subSize, float h) {
        final Path path = mStampPath;
        switch (symId) {
            case TerminalImage.SYMBOL_SMALL_DOT: {
                float r = Math.max(0.95f, subSize * 0.17f);
                canvas.drawCircle(cx, cy, r, mStampPaint);
                break;
            }
            case TerminalImage.SYMBOL_MEDIUM_DOT: {
                float r = Math.max(1.35f, subSize * 0.26f);
                canvas.drawCircle(cx, cy, r, mStampPaint);
                break;
            }
            case TerminalImage.SYMBOL_TRIANGLE_DOWN: {
                path.rewind();
                path.moveTo(cx - 0.78f * h, cy - 0.56f * h);
                path.lineTo(cx + 0.78f * h, cy - 0.56f * h);
                path.lineTo(cx, cy + 0.76f * h);
                path.close();
                canvas.drawPath(path, mStampPaint);
                break;
            }
            case TerminalImage.SYMBOL_HEART: {
                path.rewind();
                path.moveTo(cx, cy - 0.38f * h);
                path.cubicTo(
                    cx + 0.14f * h, cy - 1.00f * h,
                    cx + 0.86f * h, cy - 1.00f * h,
                    cx + 0.86f * h, cy - 0.22f * h);
                path.cubicTo(
                    cx + 0.86f * h, cy + 0.26f * h,
                    cx + 0.36f * h, cy + 0.58f * h,
                    cx, cy + 0.82f * h);
                path.cubicTo(
                    cx - 0.36f * h, cy + 0.58f * h,
                    cx - 0.86f * h, cy + 0.26f * h,
                    cx - 0.86f * h, cy - 0.22f * h);
                path.cubicTo(
                    cx - 0.86f * h, cy - 1.00f * h,
                    cx - 0.14f * h, cy - 1.00f * h,
                    cx, cy - 0.38f * h);
                path.close();
                canvas.drawPath(path, mStampPaint);
                break;
            }
            case TerminalImage.SYMBOL_PLUS: {
                float arm = 0.84f * h;
                float halfThick = Math.min(arm, Math.max(0.95f, 0.30f * h));
                path.rewind();
                path.moveTo(cx - halfThick, cy - arm);
                path.lineTo(cx + halfThick, cy - arm);
                path.lineTo(cx + halfThick, cy - halfThick);
                path.lineTo(cx + arm, cy - halfThick);
                path.lineTo(cx + arm, cy + halfThick);
                path.lineTo(cx + halfThick, cy + halfThick);
                path.lineTo(cx + halfThick, cy + arm);
                path.lineTo(cx - halfThick, cy + arm);
                path.lineTo(cx - halfThick, cy + halfThick);
                path.lineTo(cx - arm, cy + halfThick);
                path.lineTo(cx - arm, cy - halfThick);
                path.lineTo(cx - halfThick, cy - halfThick);
                path.close();
                canvas.drawPath(path, mStampPaint);
                break;
            }
            case TerminalImage.SYMBOL_DIAMOND: {
                path.rewind();
                path.moveTo(cx, cy - 0.84f * h);
                path.lineTo(cx + 0.78f * h, cy);
                path.lineTo(cx, cy + 0.84f * h);
                path.lineTo(cx - 0.78f * h, cy);
                path.close();
                canvas.drawPath(path, mStampPaint);
                break;
            }
            case TerminalImage.SYMBOL_STAR: {
                float tip = 0.86f * h;
                float ctrl = 0.16f * h;
                path.rewind();
                path.moveTo(cx, cy - tip);
                path.quadTo(cx + ctrl, cy - ctrl, cx + tip, cy);
                path.quadTo(cx + ctrl, cy + ctrl, cx, cy + tip);
                path.quadTo(cx - ctrl, cy + ctrl, cx - tip, cy);
                path.quadTo(cx - ctrl, cy - ctrl, cx, cy - tip);
                path.close();
                canvas.drawPath(path, mStampPaint);
                break;
            }
            default:
                break;
        }
    }

    private void ensureStampScratch(int dim) {
        if (mStampBitmap == null || mStampBitmap.getWidth() < dim || mStampBitmap.getHeight() < dim) {
            if (mStampBitmap != null) {
                mStampBitmap.recycle();
            }
            int alloc = Math.max(dim, 32);
            mStampBitmap = Bitmap.createBitmap(alloc, alloc, Bitmap.Config.ARGB_8888);
            mStampCanvas = new Canvas(mStampBitmap);
        }
        int needed = dim * dim;
        if (mStampPixels == null || mStampPixels.length < needed) {
            mStampPixels = new int[needed];
        }
    }

    private AlphaStamp extractAlphaStamp(int dim, int extent) {
        mStampBitmap.getPixels(mStampPixels, 0, dim, 0, 0, dim, dim);
        int minX = dim, minY = dim, maxX = -1, maxY = -1;
        for (int y = 0; y < dim; y++) {
            int row = y * dim;
            for (int x = 0; x < dim; x++) {
                if ((mStampPixels[row + x] >>> 24) != 0) {
                    if (x < minX) minX = x;
                    if (x > maxX) maxX = x;
                    if (y < minY) minY = y;
                    if (y > maxY) maxY = y;
                }
            }
        }
        if (maxX < minX) return null;
        int w = maxX - minX + 1;
        int h = maxY - minY + 1;
        byte[] alpha = new byte[w * h];
        for (int y = 0; y < h; y++) {
            int srcRow = (minY + y) * dim + minX;
            int dstRow = y * w;
            for (int x = 0; x < w; x++) {
                alpha[dstRow + x] = (byte) (mStampPixels[srcRow + x] >>> 24);
            }
        }
        return new AlphaStamp(minX - extent, minY - extent, w, h, alpha);
    }

    private static void blitStamp(int[] pixels, int bufW, int bufH,
                                  int baseX, int baseY, AlphaStamp stamp, int rgb) {
        final int dstX0 = baseX + stamp.offsetX;
        final int dstY0 = baseY + stamp.offsetY;
        final int sw = stamp.width;
        final int sh = stamp.height;
        final byte[] alpha = stamp.alpha;

        final int yStart = dstY0 < 0 ? -dstY0 : 0;
        final int yEnd = (dstY0 + sh > bufH) ? (bufH - dstY0) : sh;
        final int xStart = dstX0 < 0 ? -dstX0 : 0;
        final int xEnd = (dstX0 + sw > bufW) ? (bufW - dstX0) : sw;
        if (yStart >= yEnd || xStart >= xEnd) return;

        final int opaqueColor = 0xFF000000 | rgb;
        for (int sy = yStart; sy < yEnd; sy++) {
            final int dstRow = (dstY0 + sy) * bufW + dstX0;
            final int srcRow = sy * sw;
            for (int sx = xStart; sx < xEnd; sx++) {
                final int a = alpha[srcRow + sx] & 0xFF;
                if (a == 0) continue;
                final int p = dstRow + sx;
                if (a == 255) {
                    pixels[p] = opaqueColor;
                } else {
                    final int dst = pixels[p];
                    if (dst == 0) {
                        pixels[p] = (a << 24) | rgb;
                    } else {
                        pixels[p] = blendSrcOver(dst, rgb, a);
                    }
                }
            }
        }
    }

    private static int blendSrcOver(int dst, int srcRgb, int sa) {
        final int da = dst >>> 24;
        if (da == 0) return (sa << 24) | srcRgb;
        final int invSa = 255 - sa;
        final int daScaled = (da * invSa + 127) / 255;
        final int outA = sa + daScaled;
        if (outA <= 0) return 0;
        final int sr = (srcRgb >>> 16) & 0xFF;
        final int sg = (srcRgb >>> 8) & 0xFF;
        final int sb = srcRgb & 0xFF;
        final int dr = (dst >>> 16) & 0xFF;
        final int dg = (dst >>> 8) & 0xFF;
        final int db = dst & 0xFF;
        final int half = outA >>> 1;
        final int r = (sr * sa + dr * daScaled + half) / outA;
        final int g = (sg * sa + dg * daScaled + half) / outA;
        final int b = (sb * sa + db * daScaled + half) / outA;
        return (Math.min(255, outA) << 24)
            | (Math.min(255, r) << 16)
            | (Math.min(255, g) << 8)
            | Math.min(255, b);
    }

    int cachedBandBytes() {
        return mBandCache.size();
    }

    int dynamicBitmapCreationCount() {
        return mDynamicBitmapCreationCount;
    }

    int dynamicBandCount() {
        return mDynamicBands.snapshot().size();
    }

    int dynamicImageCount() {
        return mDynamicImageIds.size();
    }

    int trackedGenerationCount() {
        return mLastGenerations.size();
    }
}
