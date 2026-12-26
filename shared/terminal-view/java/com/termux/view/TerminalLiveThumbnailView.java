package com.termux.view;

import android.content.Context;
import android.graphics.Canvas;
import android.os.Build;
import android.view.View;
import android.view.ViewTreeObserver;
import com.termux.terminal.TerminalEmulator;
import com.termux.terminal.TerminalRenderFrame;
import com.termux.terminal.TerminalSession;
import com.termux.terminal.TextStyle;
import java.lang.ref.WeakReference;
import java.util.ArrayList;

public final class TerminalLiveThumbnailView extends View {
    private static float sFontWidthRatio;
    private final TerminalSession mSession;
    private final int mPadPx;
    private final ArrayList<DotCommitToken> mDotCommitTokens = new ArrayList<>(8);
    private TerminalRenderer mRenderer;
    private int mSquareSize;
    private int mSurfaceWidth;
    private int mSurfaceHeight;
    private int mLastBgColor = 0xff111111;

    private static final class DotCommitToken implements Runnable {
        WeakReference<TerminalLiveThumbnailView> viewRef;
        TerminalRenderer renderer;
        long passSeq;
        boolean pending;

        @Override
        public void run() {
            WeakReference<TerminalLiveThumbnailView> ref = viewRef;
            TerminalRenderer target = renderer;
            long pass = passSeq;
            viewRef = null;
            renderer = null;
            passSeq = 0L;
            pending = false;
            TerminalLiveThumbnailView view = ref != null ? ref.get() : null;
            if (view != null && target != null && target == view.mRenderer) {
                target.onDotFrameCommitted(pass);
            }
        }
    }

    public TerminalLiveThumbnailView(Context context, TerminalSession session, int padPx) {
        super(context);
        mSession = session;
        mPadPx = padPx;
        setPivotX(0f);
        setPivotY(0f);
    }

    private static float fontWidthRatio() {
        if (sFontWidthRatio <= 0f) {
            TerminalRenderer probe = new TerminalRenderer(20, BundledTerminalFonts.typeface());
            sFontWidthRatio = Math.max(0.45f, probe.mFontWidth / 20f);
        }
        return sFontWidthRatio;
    }

    private void trackDotFrameCommit(long passSeq) {
        if (passSeq <= 0L || Build.VERSION.SDK_INT < Build.VERSION_CODES.Q || !isAttachedToWindow()) return;
        ViewTreeObserver observer = getViewTreeObserver();
        if (observer == null || !observer.isAlive()) return;
        DotCommitToken token = null;
        for (int i = 0, n = mDotCommitTokens.size(); i < n; i++) {
            DotCommitToken slot = mDotCommitTokens.get(i);
            if (!slot.pending) {
                token = slot;
                break;
            }
        }
        if (token == null) {
            token = new DotCommitToken();
            mDotCommitTokens.add(token);
        }
        token.viewRef = new WeakReference<>(this);
        token.renderer = mRenderer;
        token.passSeq = passSeq;
        token.pending = true;
        observer.registerFrameCommitCallback(token);
    }

    private void clearDotCommitTokens() {
        ViewTreeObserver observer = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q ? getViewTreeObserver() : null;
        boolean alive = observer != null && observer.isAlive();
        for (int i = 0, n = mDotCommitTokens.size(); i < n; i++) {
            DotCommitToken slot = mDotCommitTokens.get(i);
            if (slot.pending && alive && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                observer.unregisterFrameCommitCallback(slot);
            }
            slot.viewRef = null;
            slot.renderer = null;
            slot.passSeq = 0L;
            slot.pending = false;
        }
        if (mDotCommitTokens.size() > 8) {
            mDotCommitTokens.subList(8, mDotCommitTokens.size()).clear();
        }
    }

    public void setViewportSquareSize(int squareSize) {
        if (mSquareSize != squareSize) {
            mSquareSize = squareSize;
            requestLayout();
        }
    }

    public void requestRepaint() {
        TerminalEmulator emulator = mSession.getEmulator();
        if (emulator != null && !emulator.isEmulatorDisposed() && mSquareSize > 16) {
            ensureRenderer(mSquareSize, emulator.mColumns);
            int contentW = Math.max(1, (int) Math.ceil(emulator.mColumns * mRenderer.mFontWidth));
            int contentH = Math.max(1, mRenderer.mFontLineSpacingAndAscent + emulator.mRows * mRenderer.mFontLineSpacing);
            if (contentW != mSurfaceWidth || contentH != mSurfaceHeight) {
                requestLayout();
            } else {
                syncTransform(emulator, contentW, contentH);
            }
        }
        postInvalidateOnAnimation();
    }

    public void release() {
        clearDotCommitTokens();
        if (mRenderer != null) {
            mRenderer.clearRowCache();
            mRenderer = null;
        }
    }

    @Override
    protected void onWindowVisibilityChanged(int visibility) {
        super.onWindowVisibilityChanged(visibility);
        if (visibility != VISIBLE) {
            clearDotCommitTokens();
            if (mRenderer != null) mRenderer.clearRowCache();
        }
    }

    @Override
    protected void onVisibilityChanged(View changedView, int visibility) {
        super.onVisibilityChanged(changedView, visibility);
        if (visibility != VISIBLE) {
            clearDotCommitTokens();
            if (mRenderer != null) mRenderer.clearRowCache();
        }
    }

    @Override
    protected void onDetachedFromWindow() {
        clearDotCommitTokens();
        if (mRenderer != null) mRenderer.clearRowCache();
        super.onDetachedFromWindow();
    }

    @Override
    protected void onMeasure(int widthSpec, int heightSpec) {
        int squareSize = mSquareSize > 0 ? mSquareSize : MeasureSpec.getSize(widthSpec);
        mSquareSize = squareSize;
        int targetWidth = Math.max(1, squareSize);
        int targetHeight = Math.max(1, squareSize);
        TerminalEmulator emulator = mSession.getEmulator();
        if (squareSize > 16 && emulator != null && !emulator.isEmulatorDisposed()) {
            ensureRenderer(squareSize, emulator.mColumns);
            targetWidth = Math.max(1, (int) Math.ceil(emulator.mColumns * mRenderer.mFontWidth));
            targetHeight = Math.max(1, mRenderer.mFontLineSpacingAndAscent + emulator.mRows * mRenderer.mFontLineSpacing);
            syncTransform(emulator, targetWidth, targetHeight);
        }
        mSurfaceWidth = targetWidth;
        mSurfaceHeight = targetHeight;
        setMeasuredDimension(targetWidth, targetHeight);
    }

    private void syncTransform(TerminalEmulator emulator, int rawW, int rawH) {
        float innerSize = Math.max(16f, mSquareSize - mPadPx * 2f);
        float scale = innerSize / Math.max(1f, rawW);
        if (Math.abs(getScaleX() - scale) > 0.001f) {
            setScaleX(scale);
            setScaleY(scale);
        }
        if (Math.abs(getTranslationX() - mPadPx) > 0.5f) {
            setTranslationX(mPadPx);
        }
        float scaledH = rawH * scale;
        float scrollY = 0f;
        if (!emulator.isAlternateBufferActive() && scaledH > innerSize) {
            float cursorBottom = (mRenderer.mFontLineSpacingAndAscent + (emulator.getCursorRow() + 1.5f) * mRenderer.mFontLineSpacing) * scale;
            scrollY = Math.max(0f, Math.min(scaledH - innerSize, cursorBottom - innerSize));
        }
        float targetTy = mPadPx - scrollY;
        if (Math.abs(getTranslationY() - targetTy) > 0.5f) {
            setTranslationY(targetTy);
        }
        int bg = (emulator.isReverseVideo()
            ? emulator.mColors.mCurrentColors[TextStyle.COLOR_INDEX_FOREGROUND]
            : emulator.mColors.mCurrentColors[TextStyle.COLOR_INDEX_BACKGROUND]) | 0xff000000;
        if (bg != mLastBgColor) {
            mLastBgColor = bg;
            if (getParent() instanceof View) {
                ((View) getParent()).setBackgroundColor(bg);
            }
        }
    }

    private void ensureRenderer(int squareSize, int columns) {
        int innerW = Math.max(16, squareSize - mPadPx * 2);
        int cols = Math.max(4, columns);
        int textSize = Math.max(6, Math.min(36, (int) Math.ceil(innerW / (cols * fontWidthRatio()))));
        if (mRenderer == null || mRenderer.mTextSize != textSize) {
            clearDotCommitTokens();
            if (mRenderer != null) mRenderer.clearRowCache();
            mRenderer = new TerminalRenderer(textSize, BundledTerminalFonts.typeface());
        }
    }

    @Override
    protected void onDraw(Canvas canvas) {
        TerminalEmulator emulator = mSession.getEmulator();
        if (emulator == null || emulator.isEmulatorDisposed() || mSquareSize <= 16) {
            canvas.drawColor(mLastBgColor);
            return;
        }
        ensureRenderer(mSquareSize, emulator.mColumns);
        TerminalRenderFrame frame = emulator.getRenderFrame();
        int bg = (frame.reverseVideo ? frame.palette[TextStyle.COLOR_INDEX_FOREGROUND] : frame.palette[TextStyle.COLOR_INDEX_BACKGROUND]) | 0xff000000;
        canvas.drawColor(bg);
        mRenderer.render(frame, canvas, 0, -1, -1, -1, -1);
        if (canvas.isHardwareAccelerated()) {
            trackDotFrameCommit(mRenderer.consumeRenderedDotPass());
            if (mRenderer.isDotFading()) postInvalidateOnAnimation();
        }
    }
}
