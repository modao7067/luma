package com.termux.view;

import android.graphics.Canvas;
import android.graphics.Bitmap;
import android.graphics.RectF;
import android.graphics.RenderNode;
import java.util.Arrays;
import android.graphics.Paint;
import android.graphics.PorterDuff;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.os.Build;
import android.util.LruCache;
import android.view.animation.AnimationUtils;
import android.graphics.text.PositionedGlyphs;

import com.termux.terminal.TerminalBuffer;
import com.termux.terminal.TerminalEmulator;
import com.termux.terminal.TerminalRenderFrame;
import com.termux.terminal.TerminalImage;
import com.termux.terminal.TerminalRow;
import com.termux.terminal.TextStyle;
import com.termux.terminal.WcWidth;
import java.util.Collections;
import java.util.List;

public final class TerminalRenderer {

    final int mTextSize;
    final Typeface mTypeface;
    private final Paint mTextPaint = new Paint();
    private static final int MULTI_RUN_CACHE_BUDGET = 256 * 1024;
    private static final int SINGLE_CP_CACHE_BUDGET = 256 * 1024;
    private final LruCache<String,BundledTerminalFonts.PreparedGlyphs> mShapedRuns =
        new LruCache<String,BundledTerminalFonts.PreparedGlyphs>(MULTI_RUN_CACHE_BUDGET){
            @Override protected int sizeOf(String key,BundledTerminalFonts.PreparedGlyphs value){return key.length()*2+value.bytes();}
        };
    private final SingleCodePointCache mSingleShapedRuns = new SingleCodePointCache();

    private static final class SingleCodePointCache {
        private static final int WAYS = 4;
        private static final int SETS = 512;
        private static final int SLOTS = SETS * WAYS;
        private static final int TABLE_OVERHEAD_BYTES = SLOTS * 8;
        private static final int ENTRY_KEY_OVERHEAD = 8;
        private final int[] keys = new int[SLOTS];
        private final BundledTerminalFonts.PreparedGlyphs[] values =
                new BundledTerminalFonts.PreparedGlyphs[SLOTS];
        private int usedBytes = TABLE_OVERHEAD_BYTES;
        private int clockHand;

        SingleCodePointCache() {
            Arrays.fill(keys, -1);
        }

        private static int setBase(int key) {
            int h = key * 0x9E3779B9;
            return ((h ^ (h >>> 16)) & (SETS - 1)) << 2;
        }

        BundledTerminalFonts.PreparedGlyphs get(int key) {
            final int base = setBase(key);
            for (int w = 0; w < WAYS; w++) {
                final int idx = base + w;
                if (keys[idx] == key) {
                    final BundledTerminalFonts.PreparedGlyphs found = values[idx];
                    if (w > 0) {
                        for (int k = idx; k > base; k--) {
                            keys[k] = keys[k - 1];
                            values[k] = values[k - 1];
                        }
                        keys[base] = key;
                        values[base] = found;
                    }
                    return found;
                }
            }
            return null;
        }

        private void dropSlot(int slot) {
            final BundledTerminalFonts.PreparedGlyphs old = values[slot];
            if (old == null) {
                keys[slot] = -1;
                return;
            }
            usedBytes -= ENTRY_KEY_OVERHEAD + old.bytes();
            keys[slot] = -1;
            values[slot] = null;
        }

        void put(int key, BundledTerminalFonts.PreparedGlyphs value) {
            final int base = setBase(key);
            final int entryBytes = ENTRY_KEY_OVERHEAD + value.bytes();
            if (entryBytes > SINGLE_CP_CACHE_BUDGET - TABLE_OVERHEAD_BYTES) return;
            for (int w = 0; w < WAYS; w++) {
                if (keys[base + w] == key) { dropSlot(base + w); break; }
            }
            dropSlot(base + WAYS - 1);
            while (usedBytes + entryBytes > SINGLE_CP_CACHE_BUDGET) {
                int victim = -1;
                for (int i = 0; i < SLOTS; i++) {
                    final int slot = clockHand;
                    clockHand = (clockHand + 1) & (SLOTS - 1);
                    if (slot >= base && slot < base + WAYS) continue;
                    if (values[slot] != null) { victim = slot; break; }
                }
                if (victim < 0) {
                    for (int w = WAYS - 1; w >= 1; w--) {
                        if (values[base + w] != null) { victim = base + w; break; }
                    }
                }
                if (victim < 0) return;
                dropSlot(victim);
            }
            for (int k = base + WAYS - 1; k > base; k--) {
                keys[k] = keys[k - 1];
                values[k] = values[k - 1];
            }
            keys[base] = key;
            values[base] = value;
            usedBytes += entryBytes;
        }

        int recomputeUsedBytes() {
            int total = TABLE_OVERHEAD_BYTES;
            for (int i = 0; i < SLOTS; i++) {
                if (values[i] != null) total += ENTRY_KEY_OVERHEAD + values[i].bytes();
            }
            return total;
        }

        int entryCount() {
            int total = 0;
            for (int i = 0; i < SLOTS; i++) if (values[i] != null) total++;
            return total;
        }
    }
    private final Paint mCellGraphicPaint = new Paint();
    private static final float HAN_GLYPH_SCALE = 1.12f;
    private static final int[] QUADRANT_MASKS = {4, 8, 1, 13, 9, 7, 11, 2, 6, 14};

    private RowFrame[] mRowFrames = new RowFrame[0];
    private final RenderNode mImageLayer0Node = new RenderNode("terminal images below");
    private final RenderNode mImageLayer2Node = new RenderNode("terminal images above");
    private int[] mCachedPalette;
    private int mCachedWidth, mCachedHeight;
    private boolean mCachedReverse;
    private boolean mCachedKittyUnderText;
    private long mCachedImageRevision = -1;
    private long mCachedImageLayerRevision = -1;
    private List<TerminalImage> mCachedImageLayerImages;
    private int mCachedImageLayerWidth, mCachedImageLayerHeight, mCachedImageLayerColumns;
    private float mCachedImageLayerBottom;
    private TerminalBuffer mCachedScreen;
    private final RectF mImageDestination = new RectF();
    static final int MAX_DOT_TEXTURE_SIZE = 4096;
    private static final long MAX_DOT_SHADER_CELLS = 262144L;

    private final Paint mKittyPaint = new Paint(Paint.FILTER_BITMAP_FLAG);
    private final LumaRgbDotsRenderer mRgbDotsRenderer = new LumaRgbDotsRenderer();
    private LumaDotShader mDotShader;
    private BrailleDotLayer mBrailleLayer;
    private boolean mDotShaderFailed;
    private boolean mBrailleLayerFailed;
    private int mBrailleRow = -1;
    private int[] mRowDotColors;
    private boolean mDotFadeEnabled;
    private float mDisplayHeadroom = 1f;
    private boolean mDotHeadroomChanged;
    private long mDotPassSeq;
    private long mLastRenderedDotPass;
    private TerminalBuffer mLastDotsScreen;
    private List<TerminalImage> mLastDotsImages;
    private long mLastDotsRevision = -1;
    private boolean mForceBlockCursor;

    static boolean isDotShaderEligible(TerminalImage image) {
        return image != null
            && image.layout == TerminalImage.LAYOUT_DOTS_2X4
            && image.hasDotPixels()
            && image.gridCols > 0
            && image.gridRows > 0
            && image.gridCols <= MAX_DOT_TEXTURE_SIZE / 2
            && image.gridRows <= MAX_DOT_TEXTURE_SIZE / 4
            && (long) image.gridCols * image.gridRows <= MAX_DOT_SHADER_CELLS;
    }

    static boolean isHdrEligible(TerminalImage image) {
        return Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
            && isDotShaderEligible(image)
            && image.hdrPeak > 0
            && (image.z < Integer.MIN_VALUE / 2 || image.z >= 0);
    }

    private static boolean hasDotShaderImage(List<TerminalImage> images) {
        for (int i = 0, n = images.size(); i < n; i++) {
            TerminalImage image = images.get(i);
            if (isDotShaderEligible(image) && (image.z < Integer.MIN_VALUE / 2 || image.z >= 0)) {
                return true;
            }
        }
        return false;
    }

    public void setForceBlockCursor(boolean forceBlockCursor) {
        mForceBlockCursor = forceBlockCursor;
    }

    public boolean isForceBlockCursor() {
        return mForceBlockCursor;
    }

    void setDotFadeEnabled(boolean enabled) {
        mDotFadeEnabled = enabled;
        if (mDotShader != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) mDotShader.setFadeEnabled(enabled);
    }

    void setDisplayHeadroom(float headroom) {
        float sanitized = Float.isFinite(headroom) ? Math.max(1f, headroom) : 1f;
        if (mDisplayHeadroom == sanitized) return;
        mDisplayHeadroom = sanitized;
        mDotHeadroomChanged = true;
        if (mDotShader != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) mDotShader.setDisplayHeadroom(sanitized);
    }

    boolean isDotFading() {
        return mDotShader != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && mDotShader.isFading();
    }

    long consumeRenderedDotPass() {
        long pass = mLastRenderedDotPass;
        mLastRenderedDotPass = 0L;
        return pass;
    }

    void onDotFrameCommitted(long passSeq) {
        if (mDotShader != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            mDotShader.onFrameCommitted(passSeq);
        }
        mRgbDotsRenderer.onFrameCommitted(passSeq);
    }

    private LumaDotShader dotShader() {
        if (mDotShader == null && !mDotShaderFailed && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            try {
                mDotShader = new LumaDotShader();
                mDotShader.setFadeEnabled(mDotFadeEnabled);
                mDotShader.setDisplayHeadroom(mDisplayHeadroom);
            } catch (RuntimeException ignored) {
                mDotShader = null;
                mDotShaderFailed = true;
            }
        }
        return mDotShader;
    }

    private void prepareBrailleRow(int row, int rows, int columns, char[] text, int length) {
        mBrailleRow = -1;
        if (mBrailleLayerFailed || Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return;
        if (columns <= 0 || rows <= 0 || columns > MAX_DOT_TEXTURE_SIZE
                || (long) rows * BrailleDotLayer.PLAIN_PLANES > MAX_DOT_TEXTURE_SIZE) {
            if (mBrailleLayer != null) mBrailleLayer.clear();
            return;
        }
        boolean dense = BrailleDotLayer.hasDenseRow(text, length);
        if (mBrailleLayer == null) {
            if (!dense) return;
            if (mRowDotColors != null && (long) rows * BrailleDotLayer.MAX_PLANES > MAX_DOT_TEXTURE_SIZE) return;
            try {
                mBrailleLayer = new BrailleDotLayer();
            } catch (RuntimeException ignored) {
                mBrailleLayer = null;
                mBrailleLayerFailed = true;
                return;
            }
        }
        if (!mBrailleLayer.resize(columns, rows)) return;
        mBrailleLayer.clearRow(row);
        if (dense && (mRowDotColors == null || (long) rows * BrailleDotLayer.MAX_PLANES <= MAX_DOT_TEXTURE_SIZE)) {
            mBrailleRow = row;
        }
    }

    private void clearDotBands() {
        mRgbDotsRenderer.clearBandsIfNonEmpty();
        if (mDotShader != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) mDotShader.clear();
    }

    private static final class RowFrame {
        final RenderNode node = new RenderNode("terminal row");
        TerminalRow row;
        long revision = -1;
        int columns = -1, cursor, selectionStart, selectionEnd, cursorShape;
        boolean matches(TerminalRow row, int columns, int cursor, int start, int end, int shape) {
            return this.row == row && this.revision == row.getRevision() && this.columns == columns
                    && this.cursor == cursor && selectionStart == start && selectionEnd == end
                    && cursorShape == shape && node.hasDisplayList();
        }
        void remember(TerminalRow row, int columns, int cursor, int start, int end, int shape) {
            this.row = row;
            this.revision = row.getRevision();
            this.columns = columns;
            this.cursor = cursor; selectionStart = start; selectionEnd = end; cursorShape = shape;
        }
        void discard() { row = null; revision = -1; columns = -1; node.discardDisplayList(); }
    }

    void clearRowCache() {
        for (RowFrame frame : mRowFrames) frame.discard();
        mRowFrames = new RowFrame[0];
        mImageLayer0Node.discardDisplayList();
        mImageLayer2Node.discardDisplayList();
        mRgbDotsRenderer.clear();
        if (mDotShader != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) mDotShader.clear();
        if (mBrailleLayer != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) mBrailleLayer.clear();
        mLastRenderedDotPass = 0L;
        mLastDotsScreen = null;
        mLastDotsImages = null;
        mLastDotsRevision = -1;
        mCachedImageLayerRevision = -1;
        mCachedImageLayerImages = null;
        mCachedKittyUnderText = false;
        mCachedPalette = null;
        mCachedScreen = null;
    }

    final float mFontWidth;
    final int mFontLineSpacing;
    private final int mFontAscent;
    final int mFontLineSpacingAndAscent;

    public TerminalRenderer(int textSize, Typeface typeface) {
        mTextSize = textSize;
        mTypeface = typeface;

        mTextPaint.setTypeface(typeface);
        mTextPaint.setAntiAlias(true);
        mTextPaint.setTextSize(textSize);
        mTextPaint.setFontFeatureSettings(BundledTerminalFonts.FEATURE_SETTINGS);
        mTextPaint.setSubpixelText(true);
        mFontLineSpacing = Math.max(2, Math.round(textSize * 1.25f));
        mFontAscent = -Math.round(mFontLineSpacing * 0.8f);
        mFontLineSpacingAndAscent = mFontLineSpacing + mFontAscent;
        mFontWidth = mFontLineSpacing * 0.5f;
    }

    public final void render(TerminalEmulator mEmulator, Canvas canvas, int topRow,
                             int selectionY1, int selectionY2, int selectionX1, int selectionX2) {
        render(mEmulator.getRenderFrame(), canvas, topRow,
            selectionY1, selectionY2, selectionX1, selectionX2);
    }

    public final void render(TerminalRenderFrame renderFrame, Canvas canvas, int topRow,
                             int selectionY1, int selectionY2, int selectionX1, int selectionX2) {
        if (renderFrame.nativeViewport) {
            int origin = renderFrame.sourceTopRow;
            if (selectionX1 >= 0 && selectionX2 >= 0) { selectionY1 -= origin; selectionY2 -= origin; }
            topRow = 0;
        }
        final boolean reverseVideo = renderFrame.reverseVideo;
        final int rows = renderFrame.rows;
        final int endRow = topRow + rows;
        final int columns = renderFrame.columns;
        final int cursorCol = renderFrame.cursorColumn;
        final int cursorRow = renderFrame.cursorRow;
        final boolean cursorVisible = renderFrame.cursorVisible;
        final TerminalBuffer screen = renderFrame.screen;
        final int[] palette = renderFrame.palette;
        final int cursorShape = mForceBlockCursor
                ? TerminalEmulator.TERMINAL_CURSOR_STYLE_BLOCK
                : renderFrame.cursorStyle;
        final float graphicsBottom=Math.min(canvas.getHeight(),mFontLineSpacingAndAscent+rows*mFontLineSpacing);
        final List<TerminalImage> images = renderFrame.images;
        final int imageCount = images.size();
        boolean kittyUnderText = false;
        for (int i = 0; i < imageCount; i++) {
            TerminalImage image = images.get(i);
            if (image.z < 0 && image.z >= Integer.MIN_VALUE / 2) {
                kittyUnderText = true;
                break;
            }
        }
        final long imageRevision = renderFrame.imageRevision;
        if (mLastDotsScreen != screen) {
            clearDotBands();
            mLastDotsScreen = screen;
            mLastDotsImages = null;
            mLastDotsRevision = -1;
        }
        if (imageCount == 0) {
            clearDotBands();
            mLastDotsImages = images;
            mLastDotsRevision = imageRevision;
        } else if (mLastDotsImages != images || mLastDotsRevision != imageRevision) {
            mRgbDotsRenderer.retainActiveImages(images);
            if (mDotShader != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) mDotShader.retain(images);
            mLastDotsImages = images;
            mLastDotsRevision = imageRevision;
        }

        if (reverseVideo)
            canvas.drawColor(palette[TextStyle.COLOR_INDEX_FOREGROUND], PorterDuff.Mode.SRC);

        final Canvas target = canvas;
        final boolean cacheRows = canvas.isHardwareAccelerated();
        mLastRenderedDotPass = 0L;
        boolean rgbPassActive = false;
        long activeDotPass = 0L;
        if (cacheRows) {
            if (mRowFrames.length != rows) {
                for (RowFrame frame : mRowFrames) frame.discard();
                mRowFrames = new RowFrame[rows];
                for (int i = 0; i < mRowFrames.length; i++) mRowFrames[i] = new RowFrame();
            }
            final boolean underTextImagesChanged = (kittyUnderText || mCachedKittyUnderText)
                    && mCachedImageRevision != imageRevision;
            if (mCachedWidth != canvas.getWidth() || mCachedHeight != canvas.getHeight()
                    || mCachedReverse != reverseVideo || !Arrays.equals(mCachedPalette, palette)
                    || mCachedScreen != screen || underTextImagesChanged) {
                for (RowFrame frame : mRowFrames) frame.discard();
                mCachedWidth = canvas.getWidth(); mCachedHeight = canvas.getHeight();
                mCachedReverse = reverseVideo; mCachedPalette = palette.clone();
                mCachedScreen = screen;
            }
            mCachedKittyUnderText = kittyUnderText;
            mCachedImageRevision = imageRevision;
            if (mCachedImageLayerRevision != imageRevision
                    || isDotFading()
                    || mDotHeadroomChanged
                    || mCachedImageLayerImages != images
                    || mCachedImageLayerWidth != target.getWidth()
                    || mCachedImageLayerHeight != target.getHeight()
                    || mCachedImageLayerColumns != columns
                    || mCachedImageLayerBottom != graphicsBottom
                    || (imageCount > 0 && (!mImageLayer0Node.hasDisplayList() || !mImageLayer2Node.hasDisplayList()))) {
                mImageLayer0Node.discardDisplayList();
                mImageLayer2Node.discardDisplayList();
                mDotHeadroomChanged = false;
                LumaDotShader shader = (imageCount > 0 && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
                    && hasDotShaderImage(images)) ? dotShader() : mDotShader;
                if (shader != null || imageCount > 0) {
                    activeDotPass = ++mDotPassSeq;
                }
                if (shader != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    shader.beginPass(activeDotPass);
                }
                if (imageCount > 0) {
                    mRgbDotsRenderer.beginPass(activeDotPass);
                    rgbPassActive = true;
                    final int w = target.getWidth(), h = target.getHeight();
                    mImageLayer0Node.setPosition(0, 0, w, h);
                    Canvas c0 = mImageLayer0Node.beginRecording(w, h);
                    drawNativeImages(c0, images, 0, 0, graphicsBottom, columns);
                    mImageLayer0Node.endRecording();
                    mImageLayer2Node.setPosition(0, 0, w, h);
                    Canvas c2 = mImageLayer2Node.beginRecording(w, h);
                    drawNativeImages(c2, images, 2, 0, graphicsBottom, columns);
                    mImageLayer2Node.endRecording();
                }
                if (shader != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    shader.endPass();
                    if (mDotShader != null && shader.drewInLastPass()) mLastRenderedDotPass = shader.lastPassSeq();
                }
                mCachedImageLayerRevision = imageRevision;
                mCachedImageLayerImages = images;
                mCachedImageLayerWidth = target.getWidth();
                mCachedImageLayerHeight = target.getHeight();
                mCachedImageLayerColumns = columns;
                mCachedImageLayerBottom = graphicsBottom;
            } else if (imageCount > 0) {
                boolean hasShader = mDotShader != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
                    && mDotShader.playbackCount() > 0;
                boolean hasRgbDynamic = mRgbDotsRenderer.hasDynamicBands() || kittyUnderText;
                if (hasShader || hasRgbDynamic) {
                    activeDotPass = ++mDotPassSeq;
                    if (hasShader && mDotShader.touchActivePass(activeDotPass)) {
                        mLastRenderedDotPass = activeDotPass;
                    }
                    if (hasRgbDynamic) {
                        mRgbDotsRenderer.beginPass(activeDotPass);
                        rgbPassActive = true;
                        if (mRgbDotsRenderer.touchActivePass(activeDotPass)) {
                            mLastRenderedDotPass = activeDotPass;
                        }
                    }
                }
            }
            if (imageCount > 0) target.drawRenderNode(mImageLayer0Node);
        } else {
            drawNativeImages(canvas, images, 0, 0, graphicsBottom, columns);
        }
        float heightOffset = mFontLineSpacingAndAscent;
        for (int row = topRow; row < endRow; row++) {
            heightOffset += mFontLineSpacing;

            final int cursorX = (row == cursorRow && cursorVisible) ? cursorCol : -1;
            int selx1 = -1, selx2 = -1;
            if (row >= selectionY1 && row <= selectionY2) {
                if (row == selectionY1) selx1 = selectionX1;
                selx2 = (row == selectionY2) ? selectionX2 : columns;
            }

            TerminalRow lineObject = screen.allocateFullLineIfNecessary(screen.externalToInternalRow(row));
            final char[] line = lineObject.mText;
            mRowDotColors = lineObject.getDotColors();
            final int charsUsedInLine = lineObject.getSpaceUsed();
            RowFrame frame = cacheRows ? mRowFrames[row - topRow] : null;
            if (frame != null) {
                if (frame.matches(lineObject, columns, cursorX, selx1, selx2, cursorShape)) {
                    target.drawRenderNode(frame.node);
                    continue;
                }
                frame.node.setPosition(0, 0, mCachedWidth, mCachedHeight);
                canvas = frame.node.beginRecording(mCachedWidth, mCachedHeight);
                prepareBrailleRow(row - topRow, rows, columns, line, charsUsedInLine);
            }

            final boolean separateBackground = kittyUnderText
                || needsSeparateBackground(lineObject, columns, palette[TextStyle.COLOR_INDEX_BACKGROUND], reverseVideo, selx1, selx2, cursorX);
            for (int pass = 0; pass < (separateBackground ? 2 : 1); pass++) {
                final boolean paintBackground = !separateBackground || pass == 0;
                final boolean paintText = !separateBackground || pass == 1;
                long lastRunStyle = 0;
                boolean lastRunInsideCursor = false;
                boolean lastRunInsideSelection = false;
                int lastRunStartColumn = -1;
                int lastRunStartIndex = 0;
                boolean lastRunIsolated = false;
                int currentCharIndex = 0;

                final boolean nativeGeometry = lineObject.hasFrameGeometry();
                if (nativeGeometry) currentCharIndex = lineObject.frameColumnStart(0);
                for (int column = 0; column < columns; ) {
                    final int frameWidth = nativeGeometry ? lineObject.frameColumnWidth(column) : 1;
                    if (nativeGeometry && frameWidth == 0) { column++; continue; }
                    if (nativeGeometry) currentCharIndex = lineObject.frameColumnStart(column);
                    final boolean frameBlank = nativeGeometry && currentCharIndex >= charsUsedInLine;
                    final char charAtIndex = frameBlank ? ' ' : line[currentCharIndex];
                    final boolean charIsHighsurrogate = Character.isHighSurrogate(charAtIndex);
                    int frameNextStart = -1;
                    if (nativeGeometry) {
                        int nextColumn = column + frameWidth;
                        frameNextStart = nextColumn < columns ? lineObject.frameColumnStart(nextColumn) : charsUsedInLine;
                    }
                    final int charsForCodePoint = nativeGeometry
                        ? Math.max(1, frameNextStart - currentCharIndex)
                        : (charIsHighsurrogate ? 2 : 1);
                    final int codePoint = frameBlank ? ' '
                        : (charIsHighsurrogate ? Character.toCodePoint(charAtIndex, line[currentCharIndex + 1]) : charAtIndex);
                    final long style = lineObject.getStyle(column);
                    final int codePointWcWidth = nativeGeometry ? frameWidth : WcWidth.width(codePoint);
                    final boolean insideCursor = (cursorX == column || (codePointWcWidth == 2 && cursorX == column + 1));
                    final boolean insideSelection = nativeGeometry
                        ? (column + frameWidth - 1 >= selx1 && column <= selx2)
                        : (column >= selx1 && column <= selx2);
                    final boolean isolated = codePoint >= 127 || charsForCodePoint != 1 || codePointWcWidth != 1;

                    if (style != lastRunStyle || insideCursor != lastRunInsideCursor || insideSelection != lastRunInsideSelection || isolated || lastRunIsolated) {
                        if (lastRunStartColumn >= 0 && column != lastRunStartColumn) {
                            final int columnWidthSinceLastRun = column - lastRunStartColumn;
                            final int charsSinceLastRun = currentCharIndex - lastRunStartIndex;
                            int cursorColor = lastRunInsideCursor ? palette[TextStyle.COLOR_INDEX_CURSOR] : 0;
                            boolean invertCursorTextColor = false;
                            if (lastRunInsideCursor && cursorShape == TerminalEmulator.TERMINAL_CURSOR_STYLE_BLOCK) {
                                invertCursorTextColor = true;
                            }
                            drawTextRun(canvas, line, palette, heightOffset, lastRunStartColumn, columnWidthSinceLastRun,
                                lastRunStartIndex, charsSinceLastRun,
                                cursorColor, cursorShape, lastRunStyle, reverseVideo || invertCursorTextColor || lastRunInsideSelection, paintBackground, paintText);
                        }
                        lastRunStyle = style;
                        lastRunInsideCursor = insideCursor;
                        lastRunInsideSelection = insideSelection;
                        lastRunStartColumn = column;
                        lastRunStartIndex = currentCharIndex;
                        lastRunIsolated = isolated;
                    }
                    column += codePointWcWidth;
                    if (nativeGeometry) {
                        currentCharIndex = column < columns ? lineObject.frameColumnStart(column) : charsUsedInLine;
                        continue;
                    }
                    currentCharIndex += charsForCodePoint;
                    while (currentCharIndex < charsUsedInLine && WcWidth.width(line, currentCharIndex) <= 0) {
                        currentCharIndex += Character.isHighSurrogate(line[currentCharIndex]) ? 2 : 1;
                    }
                }

                final int columnWidthSinceLastRun = columns - lastRunStartColumn;
                final int charsSinceLastRun = currentCharIndex - lastRunStartIndex;
                int cursorColor = lastRunInsideCursor ? palette[TextStyle.COLOR_INDEX_CURSOR] : 0;
                boolean invertCursorTextColor = false;
                if (lastRunInsideCursor && cursorShape == TerminalEmulator.TERMINAL_CURSOR_STYLE_BLOCK) {
                    invertCursorTextColor = true;
                }
                if (lastRunStartColumn >= 0 && columnWidthSinceLastRun > 0) drawTextRun(canvas, line, palette, heightOffset, lastRunStartColumn, columnWidthSinceLastRun, lastRunStartIndex, charsSinceLastRun,
                    cursorColor, cursorShape, lastRunStyle, reverseVideo || invertCursorTextColor || lastRunInsideSelection, paintBackground, paintText);
                if (kittyUnderText && pass == 0) {

                    drawNativeImages(canvas, renderFrame.images, 1, heightOffset - mFontLineSpacing, heightOffset, columns);
                }
            }
            if (frame != null) {
                frame.node.endRecording();
                mBrailleRow = -1;
                frame.remember(lineObject, columns, cursorX, selx1, selx2, cursorShape);
                canvas = target;
                target.drawRenderNode(frame.node);
            }
        }

        if (cacheRows) {
            if (rgbPassActive) {
                mRgbDotsRenderer.endPass();
                if (mRgbDotsRenderer.drewDynamicInLastPass()) {
                    mLastRenderedDotPass = mRgbDotsRenderer.lastPassSeq();
                } else if (kittyUnderText && mRgbDotsRenderer.touchActivePass(activeDotPass)) {
                    mLastRenderedDotPass = activeDotPass;
                }
            }
            if (mBrailleLayer != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                try {
                    mBrailleLayer.draw(target, mFontWidth, mFontLineSpacing, mFontLineSpacingAndAscent);
                } catch (RuntimeException ignored) {
                    mBrailleLayer = null;
                    mBrailleLayerFailed = true;
                }
            }
            if (!renderFrame.images.isEmpty()) target.drawRenderNode(mImageLayer2Node);
        } else {
            drawNativeImages(target, renderFrame.images, 2, 0, graphicsBottom, columns);
        }
    }

    private void drawNativeImages(Canvas canvas, List<TerminalImage> images, int layer, float top, float bottom, int columns) {
        final int count = images.size();
        if (count == 0) return;
        final float clipTop = Math.max(top, mFontLineSpacingAndAscent);
        if (bottom <= clipTop) return;
        int save = canvas.save();
        canvas.clipRect(0, clipTop, columns * mFontWidth, bottom);
        for (int i = 0; i < count; i++) {
            TerminalImage image = images.get(i);
            int imageLayer = image.z < Integer.MIN_VALUE / 2 ? 0 : image.z < 0 ? 1 : 2;
            if (imageLayer != layer) continue;
            if (image.isNativeGrid()) {
                if (layer != 1 && canvas.isHardwareAccelerated()
                        && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
                        && isDotShaderEligible(image)) {
                    LumaDotShader shader = dotShader();
                    if (shader != null) {
                        try {
                            if (shader.draw(canvas, image, mFontWidth, mFontLineSpacing,
                                    mFontLineSpacingAndAscent, AnimationUtils.currentAnimationTimeMillis())) continue;
                        } catch (RuntimeException ignored) {
                            mDotShader = null;
                            mDotShaderFailed = true;
                        }
                    }
                }
                TerminalImage cpuImage = image.withMaterializedDotData();
                if (cpuImage != null) {
                    mRgbDotsRenderer.draw(canvas, cpuImage, mFontWidth, mFontLineSpacing,
                        mFontLineSpacingAndAscent, clipTop, bottom, columns);
                }
                continue;
            }
            if (image.bitmap == null) continue;
            mImageDestination.set(image.cells.left*mFontWidth,
                mFontLineSpacingAndAscent+image.cells.top*mFontLineSpacing,
                image.cells.right*mFontWidth,mFontLineSpacingAndAscent+image.cells.bottom*mFontLineSpacing);
            canvas.drawBitmap(image.bitmap, image.source, mImageDestination, mKittyPaint);
        }
        canvas.restoreToCount(save);
    }

    private static boolean needsSeparateBackground(TerminalRow row, int columns, int defaultBg,
                                                   boolean reverseVideo, int selx1, int selx2, int cursorX) {
        boolean hasPaintedBg = reverseVideo || selx1 >= 0 || cursorX >= 0;
        boolean hasItalic = false;
        for (int column = 0; column < columns; column++) {
            final long style = row.getStyle(column);
            final int effect = TextStyle.decodeEffect(style);
            if ((effect & TextStyle.CHARACTER_ATTRIBUTE_ITALIC) != 0) {
                hasItalic = true;
            }
            if (!hasPaintedBg) {
                int backColor = TextStyle.decodeBackColor(style);
                boolean inverse = (effect & TextStyle.CHARACTER_ATTRIBUTE_INVERSE) != 0;
                if (inverse || (backColor != TextStyle.COLOR_INDEX_BACKGROUND && backColor != defaultBg)) {
                    hasPaintedBg = true;
                }
            }
            if (hasPaintedBg && hasItalic) return true;
        }
        if (!hasPaintedBg) return false;
        final int used = row.getSpaceUsed();
        final char[] text = row.mText;
        for (int i = 0; i < used; i++) {
            if (text[i] >= 127) return true;
        }
        return false;
    }

    private void drawTextRun(Canvas canvas, char[] text, int[] palette, float y, int startColumn, int runWidthColumns,
                             int startCharIndex, int runWidthChars, int cursor, int cursorStyle,
                             long textStyle, boolean reverseVideo, boolean paintBackground, boolean paintText) {
        int foreColor = TextStyle.decodeForeColor(textStyle);
        final int effect = TextStyle.decodeEffect(textStyle);
        int backColor = TextStyle.decodeBackColor(textStyle);
        final boolean bold = (effect & (TextStyle.CHARACTER_ATTRIBUTE_BOLD | TextStyle.CHARACTER_ATTRIBUTE_BLINK)) != 0;
        final boolean underline = (effect & TextStyle.CHARACTER_ATTRIBUTE_UNDERLINE) != 0;
        final boolean italic = (effect & TextStyle.CHARACTER_ATTRIBUTE_ITALIC) != 0;
        final boolean strikeThrough = (effect & TextStyle.CHARACTER_ATTRIBUTE_STRIKETHROUGH) != 0;
        final boolean dim = (effect & TextStyle.CHARACTER_ATTRIBUTE_DIM) != 0;

        if ((foreColor & 0xff000000) != 0xff000000) {
            if (bold && foreColor >= 0 && foreColor < 8) foreColor += 8;
            foreColor = palette[foreColor];
        }

        if ((backColor & 0xff000000) != 0xff000000) {
            backColor = palette[backColor];
        }

        final boolean reverseVideoHere = reverseVideo ^ (effect & (TextStyle.CHARACTER_ATTRIBUTE_INVERSE)) != 0;
        if (reverseVideoHere) {
            int tmp = foreColor;
            foreColor = backColor;
            backColor = tmp;
        }

        float left = startColumn * mFontWidth;
        float right = (startColumn + runWidthColumns) * mFontWidth;
        final float cellRight = right;

        float cellTop = y - mFontLineSpacingAndAscent + mFontAscent;
        float cellBottom = y;

        if (paintBackground && backColor != palette[TextStyle.COLOR_INDEX_BACKGROUND]) {
            mTextPaint.setColor(backColor);
            canvas.drawRect(Math.round(left), cellTop, Math.round(right), cellBottom, mTextPaint);
        }

        if (paintBackground && cursor != 0) {
            mTextPaint.setColor(cursor);
            float cursorHeight = mFontLineSpacingAndAscent - mFontAscent;
            if (cursorStyle == TerminalEmulator.TERMINAL_CURSOR_STYLE_UNDERLINE) cursorHeight /= 4.;
            else if (cursorStyle == TerminalEmulator.TERMINAL_CURSOR_STYLE_BAR) right -= ((right - left) * 3) / 4.;
            canvas.drawRect(Math.round(left), y - cursorHeight, Math.max(Math.round(left) + 1, Math.round(right)), y, mTextPaint);
        }

        if (paintText && runWidthChars > 0 && startCharIndex < text.length
                && (effect & TextStyle.CHARACTER_ATTRIBUTE_INVISIBLE) == 0) {
            if (dim) {
                int red = (0xFF & (foreColor >> 16));
                int green = (0xFF & (foreColor >> 8));
                int blue = (0xFF & foreColor);
                red = red * 2 / 3;
                green = green * 2 / 3;
                blue = blue * 2 / 3;
                foreColor = 0xFF000000 + (red << 16) + (green << 8) + blue;
            }

            int codePoint = Character.codePointAt(text, startCharIndex, Math.min(text.length, startCharIndex + runWidthChars));
            Paint textPaint = mTextPaint;
            textPaint.setFakeBoldText(bold);
            textPaint.setTextSkewX(italic ? -0.35f : 0.f);
            textPaint.setColor(foreColor);
            if(!underline && !strikeThrough){
                boolean spaces=true;for(int i=startCharIndex;i<startCharIndex+runWidthChars;i++)if(text[i]!=' '){spaces=false;break;}
                if(spaces)return;
            }
            if (runWidthChars == Character.charCount(codePoint) && isCellGraphic(codePoint)) {
                final boolean inked = isBraille(codePoint) && BrailleInk.present(mRowDotColors, startColumn);
                if (mBrailleRow >= 0 && runWidthColumns == 1 && isBraille(codePoint)
                        && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    if (!inked) {
                        mBrailleLayer.put(mBrailleRow, startColumn, codePoint, foreColor);
                    } else if (!mBrailleLayer.putInk(mBrailleRow, startColumn, codePoint, mRowDotColors, dim)) {
                        BrailleInk.draw(canvas, mCellGraphicPaint, codePoint, mRowDotColors, startColumn, dim,
                            left, cellTop, cellRight - left, cellBottom - cellTop);
                    }
                } else if (inked) {
                    BrailleInk.draw(canvas, mCellGraphicPaint, codePoint, mRowDotColors, startColumn, dim,
                        left, cellTop, cellRight - left, cellBottom - cellTop);
                } else {
                    drawCellGraphic(canvas, codePoint, left, cellTop, cellRight, cellBottom, foreColor);
                }
            } else {
                boolean ascii = codePoint < 127 && runWidthChars == runWidthColumns;
                BundledTerminalFonts.PreparedGlyphs prepared;
                if (runWidthChars == Character.charCount(codePoint)) {
                    final int singleKey = (((bold ? 1 : 0) | (italic ? 2 : 0)) << 21) | codePoint;
                    prepared = mSingleShapedRuns.get(singleKey);
                    if (prepared == null) {
                        prepared = new BundledTerminalFonts.PreparedGlyphs(BundledTerminalFonts.shape(text, startCharIndex, runWidthChars, textPaint));
                        mSingleShapedRuns.put(singleKey, prepared);
                    }
                } else {
                    String shapeKey=(bold?(italic?"3":"1"):(italic?"2":"0"))+new String(text,startCharIndex,runWidthChars);
                    prepared=mShapedRuns.get(shapeKey);
                    if(prepared==null){
                        prepared=new BundledTerminalFonts.PreparedGlyphs(BundledTerminalFonts.shape(text,startCharIndex,runWidthChars,textPaint));
                        if (ascii && prepared.ids.length == runWidthChars) {
                            for (int i = 0; i < runWidthChars; i++) prepared.positions[2 * i] = i * mFontWidth;
                        }
                        mShapedRuns.put(shapeKey,prepared);
                    }
                }
                PositionedGlyphs glyphs=prepared.glyphs;
                float advance = glyphs.getAdvance();
                float width = cellRight - left;
                boolean gridRun = ascii && glyphs.glyphCount() == runWidthChars;
                boolean boxDrawing = codePoint >= 0x2500 && codePoint <= 0x257f;
                boolean powerline = codePoint >= 0xe0b0 && codePoint <= 0xe0b7;
                float scaleX = advance > 0 && !gridRun ? Math.min(1.f, width / advance) : 1.f;
                float scaleY = scaleX;
                float baseline = y - mFontLineSpacingAndAscent;
                if (boxDrawing || powerline) {
                    left = Math.round(left);
                    width = Math.round(cellRight) - left;
                }
                if (boxDrawing && advance > 0) {
                    scaleX = width / advance;
                    scaleY = mFontLineSpacing / (1.32f * mTextSize);
                    baseline = cellTop + mFontLineSpacing * (1.02f / 1.32f);
                } else if (!gridRun && advance > 0) {
                    if (prepared.inkBounds == null) {
                        prepared.inkBounds = new Rect();
                        textPaint.getTextBounds(text, startCharIndex, runWidthChars, prepared.inkBounds);
                    }
                    Rect bounds = prepared.inkBounds;
                    if (powerline || codePoint == 0x23be || codePoint == 0x23bf) {
                        scaleX = width / advance;
                        if (bounds.height() > 0) {
                            scaleY = mFontLineSpacing / (float) bounds.height();
                            baseline = cellTop - bounds.top * scaleY;
                        }
                    } else {
                        if (isHanCharacter(codePoint) && runWidthColumns == 2) {
                            float halfAdvance = advance / 2.f;
                            float radius = Math.max(halfAdvance - bounds.left, bounds.right - halfAdvance);
                            scaleX = Math.min(HAN_GLYPH_SCALE, radius > 0 ? width / (2.f * radius) : width / advance);
                        }
                        if (bounds.height() > 0) scaleX = Math.min(scaleX, mFontLineSpacing / (float) bounds.height());
                        scaleY = scaleX;
                        baseline = Math.max(cellTop - bounds.top * scaleY, Math.min(baseline, cellBottom - bounds.bottom * scaleY));
                    }
                }
                float drawLeft = left + (gridRun ? mFontWidth - advance / runWidthChars : width - advance * scaleX) * 0.5f;
                canvas.save();
                if (boxDrawing || powerline) canvas.clipRect(left, cellTop, Math.round(cellRight), cellBottom);
                canvas.translate(drawLeft, baseline);
                canvas.scale(scaleX, scaleY);
                prepared.draw(canvas,textPaint);
                canvas.restore();
            }
            if (underline || strikeThrough) {
                float stroke = Math.max(1.f, mTextSize / 16.f);
                float baseline = y - mFontLineSpacingAndAscent;
                float line = cellBottom - stroke;
                if (underline) canvas.drawRect(Math.round(left), line, Math.round(cellRight), cellBottom, textPaint);
                float strike = baseline - mTextSize * 0.3f;
                if (strikeThrough) canvas.drawRect(Math.round(left), strike, Math.round(cellRight), strike + stroke, textPaint);
            }
        }
    }

    private static boolean isCellGraphic(int codePoint) {
        return (codePoint >= 0x2580 && codePoint <= 0x259f)
            || isBraille(codePoint)
            || codePoint == 0x25a0
            || codePoint == 0x25cf || codePoint == 0x25cb || codePoint == 0x2022;
    }

    private static boolean isBraille(int codePoint) {
        return codePoint >= 0x2800 && codePoint <= 0x28ff;
    }

    private static boolean isHanCharacter(int codePoint) {
        return (codePoint >= 0x3400 && codePoint <= 0x4dbf)
            || (codePoint >= 0x4e00 && codePoint <= 0x9fff)
            || (codePoint >= 0xf900 && codePoint <= 0xfaff)
            || (codePoint >= 0x20000 && codePoint <= 0x2fa1f)
            || (codePoint >= 0x30000 && codePoint <= 0x3347f);
    }

    private void drawCellGraphic(Canvas canvas, int codePoint, float left, float top,
                                 float right, float bottom, int color) {
        Paint paint = mCellGraphicPaint;
        paint.setColor(color);
        paint.setStyle(Paint.Style.FILL);
        paint.setAntiAlias(false);
        float width = right - left, height = bottom - top;
        float snappedLeft = Math.round(left);
        float snappedRight = Math.round(right);
        float snappedWidth = Math.max(1.f, snappedRight - snappedLeft);
        if (isBraille(codePoint)) {
            int mask = codePoint - 0x2800;
            if (mask == 0) return;
            paint.setAntiAlias(true);
            float stepX = width / 2.f;
            float stepY = height / 4.f;
            float radius = Math.max(0.8f, Math.min(stepX, stepY) * 0.27f);
            for (int bit = 0; bit < 8; bit++) {
                if ((mask & (1 << bit)) == 0) continue;
                int col = (bit == 3 || bit == 4 || bit == 5 || bit == 7) ? 1 : 0;
                int row = (bit == 6 || bit == 7) ? 3 : (bit % 3);
                float cx = left + (col + 0.5f) * stepX;
                float cy = top + (row + 0.5f) * stepY;
                canvas.drawCircle(cx, cy, radius, paint);
            }
            return;
        }
        if (codePoint == 0x25a0) {
            float squareH = Math.max(1.f, Math.min(mFontWidth, height * 0.55f));
            float barTop = Math.round((top + bottom - squareH) / 2.f);
            float barBottom = barTop + Math.max(1.f, Math.round(squareH));
            canvas.drawRect(snappedLeft, barTop, snappedRight, barBottom, paint);
        } else if (codePoint == 0x2580) {
            canvas.drawRect(snappedLeft, top, snappedRight, top + height / 2.f, paint);
        } else if (codePoint >= 0x2581 && codePoint <= 0x2588) {
            canvas.drawRect(snappedLeft, bottom - height * (codePoint - 0x2580) / 8.f, snappedRight, bottom, paint);
        } else if (codePoint >= 0x2589 && codePoint <= 0x258f) {
            canvas.drawRect(snappedLeft, top, snappedLeft + snappedWidth * (0x2590 - codePoint) / 8.f, bottom, paint);
        } else if (codePoint == 0x2590) {
            canvas.drawRect(snappedLeft + snappedWidth / 2.f, top, snappedRight, bottom, paint);
        } else if (codePoint >= 0x2591 && codePoint <= 0x2593) {
            paint.setAlpha(Math.round(android.graphics.Color.alpha(color) * (codePoint - 0x2590) / 4.f));
            canvas.drawRect(snappedLeft, top, snappedRight, bottom, paint);
        } else if (codePoint == 0x2594) {
            canvas.drawRect(snappedLeft, top, snappedRight, top + height / 8.f, paint);
        } else if (codePoint == 0x2595) {
            canvas.drawRect(snappedRight - snappedWidth / 8.f, top, snappedRight, bottom, paint);
        } else if (codePoint >= 0x2596 && codePoint <= 0x259f) {
            int mask = QUADRANT_MASKS[codePoint - 0x2596];
            float midX = Math.round((snappedLeft + snappedRight) / 2.f), midY = top + height / 2.f;
            if ((mask & 1) != 0) canvas.drawRect(snappedLeft, top, midX, midY, paint);
            if ((mask & 2) != 0) canvas.drawRect(midX, top, snappedRight, midY, paint);
            if ((mask & 4) != 0) canvas.drawRect(snappedLeft, midY, midX, bottom, paint);
            if ((mask & 8) != 0) canvas.drawRect(midX, midY, snappedRight, bottom, paint);
        } else {
            float diameter = Math.min(width * (codePoint == 0x2022 ? 0.4f : 0.72f), mTextSize * 0.6f);
            paint.setAntiAlias(true);
            if (codePoint == 0x25cb) {
                paint.setStyle(Paint.Style.STROKE);
                paint.setStrokeWidth(Math.max(1.f, mTextSize / 18.f));
                diameter = Math.max(0, diameter - paint.getStrokeWidth());
            }
            canvas.drawCircle((left + right) / 2.f, (top + bottom) / 2.f, diameter / 2.f, paint);
        }
    }

    public float getFontWidth() {
        return mFontWidth;
    }

    public int getFontLineSpacing() {
        return mFontLineSpacing;
    }
}
