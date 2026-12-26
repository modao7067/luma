package com.termux.view;

import android.graphics.Bitmap;
import android.graphics.BitmapShader;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RenderNode;
import android.graphics.RuntimeShader;
import android.graphics.Shader;
import android.os.Build;

import androidx.annotation.RequiresApi;

import java.util.Arrays;

@RequiresApi(Build.VERSION_CODES.TIRAMISU)
final class BrailleDotLayer {

    static final int MIN_CELLS_PER_ROW = 16;
    static final int PLAIN_PLANES = 2;
    static final int MAX_PLANES = PLAIN_PLANES + BrailleInk.DOTS_PER_CELL;
    private static final int MAX_TEXTURE_SIZE = TerminalRenderer.MAX_DOT_TEXTURE_SIZE;
    private static final int NIBBLE_TO_BYTE = 17;
    private static final int INK_PLANES = BrailleInk.DOTS_PER_CELL;

    private static final String SOURCE = """
        uniform shader cells;
        uniform float2 origin;
        uniform float2 pitch;
        uniform float2 invPitch;
        uniform float2 gridMax;
        uniform float dotLimit;
        uniform float inkLimit;
        layout(color) uniform half4 srgbProbe;

        half3 srgbToLinear(half3 c) {
            half3 x = max(c, half3(0.0));
            half3 lo = x * half(1.0 / 12.92);
            half3 hi = pow((x + half(0.055)) * half(1.0 / 1.055), half3(2.4));
            return mix(lo, hi, step(half3(0.04045), x));
        }

        half4 main(float2 position) {
            float2 local = (position - origin) * invPitch;
            float2 limit = (gridMax + 1.0) * float2(2.0, 4.0);
            if (local.x < 0.0 || local.y < 0.0 || local.x >= limit.x || local.y >= limit.y) {
                return half4(0.0);
            }
            float2 cell = clamp(floor(local * float2(0.5, 0.25)), float2(0.0), gridMax);
            float2 spot = clamp(floor(local - cell * float2(2.0, 4.0)), float2(0.0), float2(1.0, 3.0));
            half3 columns = cells.eval(cell + float2(0.5, gridMax.y + 1.5)).rgb;
            float rows = floor(float(spot.x < 0.5 ? columns.x : columns.y) * 15.0 + 0.5);
            float shift = spot.y < 1.5 ? (spot.y < 0.5 ? 1.0 : 0.5) : (spot.y < 2.5 ? 0.25 : 0.125);
            if (fract(floor(rows * shift) * 0.5) < 0.25) return half4(0.0);

            bool inked = columns.z > half(0.5);
            half fill = half(clamp((inked ? inkLimit : dotLimit) - length((fract(local) - 0.5) * pitch), 0.0, 1.0));
            float plane = inked ? (gridMax.y + 1.0) * (2.0 + spot.y * 2.0 + spot.x) : 0.0;
            half3 color = cells.eval(cell + float2(0.5, plane + 0.5)).rgb;
            if (all(lessThan(abs(srgbProbe.rgb - half3(64.0 / 255.0, 192.0 / 255.0, 32.0 / 255.0)), half3(0.004)))) {
                return half4(color * fill, fill);
            }
            return half4(fromLinearSrgb(srgbToLinear(color)) * fill, fill);
        }
        """;

    private final RuntimeShader mShader = new RuntimeShader(SOURCE);
    private final Paint mPaint = new Paint();
    private final RenderNode mNode = new RenderNode("terminal braille dots");
    private int mColumns;
    private int mRows;
    private int[] mCells = new int[0];
    private int[] mRowCells = new int[0];
    private boolean[] mRowHasInk = new boolean[0];
    private int mInkedRowCount;
    private int mPlanes = PLAIN_PLANES;
    private boolean mDirty;
    private int mNodeWidth;
    private int mNodeHeight;

    BrailleDotLayer() {
        mShader.setColorUniform("srgbProbe", 0xFF40C020);
        mPaint.setShader(mShader);
    }

    static boolean hasDenseRow(char[] text, int length) {
        if (length < MIN_CELLS_PER_ROW) return false;
        int count = 0;
        for (int i = 0; i < length; i++) {
            if (text[i] >= 0x2800 && text[i] <= 0x28ff && ++count >= MIN_CELLS_PER_ROW) return true;
        }
        return false;
    }

    static float dotRadius(float cellWidth, float cellHeight) {
        return Math.max(0.8f, Math.min(cellWidth / 2f, cellHeight / 4f) * 0.27f);
    }

    boolean resize(int columns, int rows) {
        if (columns <= 0 || rows <= 0 || columns > MAX_TEXTURE_SIZE
                || (long) rows * PLAIN_PLANES > MAX_TEXTURE_SIZE) {
            clear();
            return false;
        }
        if (mColumns == columns && mRows == rows) return true;
        int[] cells;
        try {
            cells = new int[columns * rows * PLAIN_PLANES];
        } catch (OutOfMemoryError ignored) {
            clear();
            return false;
        }
        Arrays.fill(cells, 0xff000000);
        mColumns = columns;
        mRows = rows;
        mPlanes = PLAIN_PLANES;
        mCells = cells;
        mRowCells = new int[rows];
        mRowHasInk = new boolean[rows];
        mInkedRowCount = 0;
        mDirty = true;
        return true;
    }

    void clearRow(int row) {
        if (row < 0 || row >= mRows || mRowCells[row] == 0) return;
        int colors = row * mColumns;
        int masks = (mRows + row) * mColumns;
        Arrays.fill(mCells, colors, colors + mColumns, 0xff000000);
        Arrays.fill(mCells, masks, masks + mColumns, 0xff000000);
        mRowCells[row] = 0;
        if (mRowHasInk[row]) {
            mRowHasInk[row] = false;
            mInkedRowCount--;
        }
        mDirty = true;
    }

    void put(int row, int column, int codePoint, int color) {
        int mask = codePoint - 0x2800;
        if (mask <= 0 || mask > 0xff || row < 0 || row >= mRows || column < 0 || column >= mColumns) return;
        int left = (mask & 7) | (mask >> 3 & 8);
        int right = (mask >> 3 & 7) | (mask >> 4 & 8);
        mCells[row * mColumns + column] = 0xff000000 | color;
        mCells[(mRows + row) * mColumns + column] =
            0xff000000 | left * NIBBLE_TO_BYTE << 16 | right * NIBBLE_TO_BYTE << 8;
        mRowCells[row]++;
        mDirty = true;
    }

    boolean putInk(int row, int column, int codePoint, int[] dotColors, boolean dim) {
        int mask = codePoint - 0x2800;
        if (mask == 0) return true;
        if (mask < 0 || mask > 0xff || row < 0 || row >= mRows || column < 0 || column >= mColumns) return false;
        if (!BrailleInk.hasColumn(dotColors, column)) return false;
        if ((long) mRows * MAX_PLANES > MAX_TEXTURE_SIZE) return false;
        int plane = mColumns * mRows;
        if (mPlanes == PLAIN_PLANES) {
            int[] expanded;
            try {
                expanded = Arrays.copyOf(mCells, plane * MAX_PLANES);
            } catch (OutOfMemoryError ignored) {
                return false;
            }
            mCells = expanded;
            mPlanes = MAX_PLANES;
        }
        put(row, column, codePoint, 0);
        int at = row * mColumns + column;
        mCells[plane + at] |= 0xff;
        for (int dot = 0; dot < INK_PLANES; dot++) {
            mCells[plane * (PLAIN_PLANES + dot) + at] =
                0xff000000 | BrailleInk.color(dotColors[column * INK_PLANES + dot], dim);
        }
        if (!mRowHasInk[row]) {
            mRowHasInk[row] = true;
            mInkedRowCount++;
        }
        return true;
    }

    void draw(Canvas canvas, float cellWidth, int cellHeight, float topInset) {
        int width = canvas.getWidth();
        int height = canvas.getHeight();
        if (mDirty || mNodeWidth != width || mNodeHeight != height || !mNode.hasDisplayList()) {
            record(width, height, cellWidth, cellHeight, topInset);
        }
        if (mNode.hasDisplayList()) canvas.drawRenderNode(mNode);
    }

    void clear() {
        mColumns = 0;
        mRows = 0;
        mCells = new int[0];
        mRowCells = new int[0];
        mRowHasInk = new boolean[0];
        mInkedRowCount = 0;
        mPlanes = PLAIN_PLANES;
        mDirty = false;
        mNode.discardDisplayList();
    }

    private void record(int width, int height, float cellWidth, int cellHeight, float topInset) {
        mDirty = false;
        mNodeWidth = width;
        mNodeHeight = height;
        if (mInkedRowCount == 0 && mPlanes != PLAIN_PLANES) {
            mPlanes = PLAIN_PLANES;
            int plainSize = mColumns * mRows * PLAIN_PLANES;
            if (mCells.length > plainSize) {
                try {
                    mCells = Arrays.copyOf(mCells, plainSize);
                } catch (OutOfMemoryError ignored) {
                }
            }
        }
        int first = 0;
        int last = mRows - 1;
        while (first <= last && mRowCells[first] == 0) first++;
        while (last >= first && mRowCells[last] == 0) last--;
        if (first > last || width <= 0 || height <= 0
                || !Float.isFinite(cellWidth) || cellWidth <= 0f || cellHeight <= 0
                || mColumns <= 0 || mRows <= 0
                || mColumns > MAX_TEXTURE_SIZE
                || (long) mRows * mPlanes > MAX_TEXTURE_SIZE) {
            mNode.discardDisplayList();
            return;
        }
        Bitmap bitmap;
        try {
            bitmap = Bitmap.createBitmap(mCells, mColumns, mRows * mPlanes, Bitmap.Config.ARGB_8888);
        } catch (OutOfMemoryError ignored) {
            mNode.discardDisplayList();
            return;
        }
        BitmapShader cells = new BitmapShader(bitmap, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP);
        cells.setFilterMode(BitmapShader.FILTER_MODE_NEAREST);
        float pitchX = cellWidth / 2f;
        float pitchY = cellHeight / 4f;
        mShader.setInputBuffer("cells", cells);
        mShader.setFloatUniform("origin", 0f, topInset);
        mShader.setFloatUniform("pitch", pitchX, pitchY);
        mShader.setFloatUniform("invPitch", 1f / pitchX, 1f / pitchY);
        mShader.setFloatUniform("gridMax", mColumns - 1f, mRows - 1f);
        mShader.setFloatUniform("dotLimit", dotRadius(cellWidth, cellHeight) + 0.5f);
        mShader.setFloatUniform("inkLimit", BrailleInk.radius(cellWidth, cellHeight) + 0.5f);
        mNode.setPosition(0, 0, width, height);
        Canvas canvas = mNode.beginRecording(width, height);
        canvas.drawRect(0f, topInset + first * cellHeight,
            mColumns * cellWidth, topInset + (last + 1) * cellHeight, mPaint);
        mNode.endRecording();
    }
}
