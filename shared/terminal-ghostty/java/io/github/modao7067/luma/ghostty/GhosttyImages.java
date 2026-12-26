package io.github.modao7067.luma.ghostty;

import android.graphics.Bitmap;
import android.graphics.Rect;
import android.graphics.RectF;
import com.termux.terminal.TerminalImage;
import java.util.*;

final class GhosttyImages {
    private static final int STRIDE = 16;

    private static final class Cached {
        final long generation;
        final int layout;
        final Bitmap bitmap;
        final byte[] dotData;
        final long nativeGeneration;
        final int gridCols;
        final int gridRows;
        final int bgScale;
        final int dotRadiusPct;
        final int hdrPeak;
        final int effects;

        Cached(long generation, int layout, Bitmap bitmap, byte[] dotData, long nativeGeneration,
               int gridCols, int gridRows, int bgScale, int dotRadiusPct, int hdrPeak, int effects) {
            this.generation = generation;
            this.layout = layout;
            this.bitmap = bitmap;
            this.dotData = dotData;
            this.nativeGeneration = nativeGeneration;
            this.gridCols = gridCols;
            this.gridRows = gridRows;
            this.bgScale = bgScale;
            this.dotRadiusPct = dotRadiusPct;
            this.hdrPeak = hdrPeak;
            this.effects = effects;
        }
    }

    private final Map<Integer, Cached> cache = new HashMap<>();
    private final Set<Integer> usedIds = new HashSet<>();
    private long[] lastGeometry;
    private List<TerminalImage> lastResult = Collections.emptyList();
    private int lastCellWidth, lastCellHeight;
    long revision;

    List<TerminalImage> capture(long handle, int cellWidth, int cellHeight) {
        long[] raw = GhosttyNative.imagePlacements(handle);
        if (raw == null || raw.length < 2) return empty();
        long count = raw[1];
        if (count < 0 || 2L + count * STRIDE > raw.length) return empty();
        if (cellWidth == lastCellWidth && cellHeight == lastCellHeight && Arrays.equals(lastGeometry, raw)) {
            return lastResult;
        }
        boolean geometryChanged = !Arrays.equals(lastGeometry, raw);
        lastCellWidth = cellWidth;
        lastCellHeight = cellHeight;
        int itemCount = (int) count;
        List<TerminalImage> result = new ArrayList<>(itemCount);
        usedIds.clear();
        boolean complete = true;
        float cw = Math.max(1, cellWidth), ch = Math.max(1, cellHeight);
        for (int i = 0; i < itemCount; i++) {
            int p = 2 + i * STRIDE, id = (int) raw[p];
            long generation = raw[p + 13];
            Cached image = cache.get(id);
            if (image == null || image.generation != generation) {
                long width = raw[p + 14], height = raw[p + 15];
                int packed = GhosttyNative.imageLayout(handle, id);
                if (packed < 0) {
                    complete = false;
                    continue;
                }
                int layout = packed & 0x0F;
                int effects = (packed >>> 4) & 0x0F;
                int bgScale = (packed >>> 8) & 0xFF;
                int dotRadiusPct = (packed >>> 16) & 0xFF;
                int hdrPeak = packed >>> 24;
                if (layout == TerminalImage.LAYOUT_BITMAP) {
                    if (width <= 0 || height <= 0 || width > 4L * 1024 * 1024 / height) {
                        complete = false;
                        continue;
                    }
                    Bitmap bitmap;
                    try {
                        bitmap = Bitmap.createBitmap((int) width, (int) height, Bitmap.Config.ARGB_8888);
                    } catch (OutOfMemoryError ignored) {
                        complete = false;
                        continue;
                    }
                    if (!GhosttyNative.copyImage(handle, id, bitmap)) {
                        bitmap.recycle();
                        complete = false;
                        continue;
                    }
                    bitmap.prepareToDraw();
                    image = new Cached(generation, TerminalImage.LAYOUT_BITMAP, bitmap, null, 0L, 0, 0, 0, 0, 0, 0);
                    cache.put(id, image);
                } else if (layout == TerminalImage.LAYOUT_DOTS_2X4) {
                    if (width < 2 || height < 4 || width > 4096 || height > 4096
                            || (width & 1L) != 0 || (height & 3L) != 0 || generation == 0L) {
                        complete = false;
                        continue;
                    }
                    int gridCols = (int) (width / 2L);
                    int gridRows = (int) (height / 4L);
                    long expectedBytes = 24L * gridCols * gridRows;
                    if (expectedBytes <= 0L || expectedBytes > 4L * 1024 * 1024) {
                        complete = false;
                        continue;
                    }
                    image = new Cached(generation, layout, null, null, generation, gridCols, gridRows,
                        bgScale, dotRadiusPct, hdrPeak, effects);
                    cache.put(id, image);
                } else if (layout == TerminalImage.LAYOUT_SYMBOLS_1X2) {
                    if (width < 1 || height < 2 || (height & 1L) != 0) {
                        complete = false;
                        continue;
                    }
                    int gridCols = (int) width;
                    int gridRows = (int) (height / 2L);
                    long expectedBytes = 8L * gridCols * gridRows;
                    byte[] rawBytes = GhosttyNative.imageRawBytes(handle, id);
                    if (rawBytes == null || rawBytes.length != expectedBytes) {
                        complete = false;
                        continue;
                    }
                    image = new Cached(generation, layout, null, rawBytes, 0L, gridCols, gridRows,
                        bgScale, dotRadiusPct, hdrPeak, effects);
                    cache.put(id, image);
                } else {
                    complete = false;
                    continue;
                }
            }
            usedIds.add(id);
            Rect source = new Rect((int) raw[p + 9], (int) raw[p + 10],
                (int) (raw[p + 9] + raw[p + 11]), (int) (raw[p + 10] + raw[p + 12]));
            RectF cells;
            if (image.layout == TerminalImage.LAYOUT_BITMAP) {
                float left = raw[p + 3] + raw[p + 5] / cw;
                float top = raw[p + 4] + raw[p + 6] / ch;
                cells = new RectF(left, top, left + raw[p + 7] / cw, top + raw[p + 8] / ch);
            } else if (image.layout == TerminalImage.LAYOUT_DOTS_2X4) {
                float left = raw[p + 3];
                float top = raw[p + 4];
                cells = new RectF(left, top, left + raw[p + 11] / 2f, top + raw[p + 12] / 4f);
            } else {
                float left = raw[p + 3];
                float top = raw[p + 4];
                cells = new RectF(left, top, left + (float) raw[p + 11], top + raw[p + 12] / 2f);
            }
            result.add(new TerminalImage(image.bitmap, source, cells, (int) raw[p + 2],
                image.layout, id, generation, image.gridCols, image.gridRows, image.dotData,
                image.bgScale, image.dotRadiusPct, image.hdrPeak, image.effects, image.nativeGeneration));
        }
        if (!cache.isEmpty()) {
            if (itemCount != 1 || cache.size() != 1 || usedIds.size() != 1 || !cache.containsKey((int) raw[2])) {
                cache.keySet().retainAll(usedIds);
            }
        }
        if (result.size() > 1) {
            result.sort(Comparator.comparingInt(image -> image.z));
        }
        lastResult = Collections.unmodifiableList(result);
        if (complete) {
            if (geometryChanged) {
                lastGeometry = raw;
                revision++;
            }
        } else {
            lastGeometry = null;
            revision++;
        }
        return lastResult;
    }

    List<TerminalImage> empty() {
        if (!cache.isEmpty() || (lastGeometry != null && lastGeometry.length > 2)) {
            cache.clear();
            lastGeometry = new long[]{0, 0};
            lastResult = Collections.emptyList();
            revision++;
        }
        return Collections.emptyList();
    }

    void clear() {
        cache.clear();
        lastGeometry = null;
        lastResult = Collections.emptyList();
        revision++;
    }
}
