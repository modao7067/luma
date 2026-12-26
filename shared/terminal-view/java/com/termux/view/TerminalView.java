package com.termux.view;

import android.annotation.SuppressLint;
import android.annotation.TargetApi;
import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Typeface;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.text.Editable;
import android.text.InputType;
import android.text.Selection;
import android.text.TextUtils;
import android.util.AttributeSet;
import android.util.SparseBooleanArray;
import android.util.SparseIntArray;
import android.view.ActionMode;
import android.view.HapticFeedbackConstants;
import android.view.InputDevice;
import android.view.KeyCharacterMap;
import android.view.KeyEvent;
import android.view.Menu;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewTreeObserver;
import android.view.accessibility.AccessibilityManager;
import android.view.autofill.AutofillManager;
import android.view.autofill.AutofillValue;
import android.view.inputmethod.BaseInputConnection;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputConnection;
import android.view.inputmethod.InputMethodManager;
import android.view.inputmethod.SurroundingText;
import android.widget.EdgeEffect;
import android.widget.OverScroller;

import androidx.annotation.Nullable;
import androidx.annotation.RequiresApi;

import com.termux.terminal.KeyHandler;
import com.termux.terminal.TerminalEmulator;
import com.termux.terminal.TerminalBuffer;
import com.termux.terminal.TerminalImage;
import com.termux.terminal.TerminalRenderFrame;
import com.termux.terminal.TerminalSession;
import com.termux.view.textselection.TextSelectionCursorController;

import io.github.modao7067.luma.ghostty.GhosttyKey;

import java.lang.ref.WeakReference;
import java.util.ArrayList;

/** View displaying and interacting with a {@link TerminalSession}. */
public final class TerminalView extends View {

    /** Log terminal view key and IME events. */
    private static boolean TERMINAL_VIEW_KEY_LOGGING_ENABLED = false;

    /** The currently displayed terminal session, whose emulator is {@link #mEmulator}. */
    public TerminalSession mTermSession;
    /** Our terminal emulator whose session is {@link #mTermSession}. */
    public TerminalEmulator mEmulator;

    public TerminalRenderer mRenderer;


    public TerminalViewClient mClient;
    private TerminalPreviewView mFilePreview;
    private CursorTrailView mCursorTrailView;
    private boolean mForceBlockCursor;
    public void setForceBlockCursor(boolean forceBlockCursor) {
        mForceBlockCursor = forceBlockCursor;
        if (mRenderer != null) mRenderer.setForceBlockCursor(forceBlockCursor);
        invalidate();
        if (mCursorTrailView != null && mCursorTrailView.isTrailEnabled()) {
            mCursorTrailView.resetTrail();
            mCursorTrailView.invalidate();
        }
    }
    public int getTextSize(){return mRenderer==null ? 20 : mRenderer.mTextSize;}
    public void warmSession(TerminalSession target) {
        if (target == null || target.getEmulator() != null || !target.isRunning() || mRenderer == null) return;
        int w = getWidth(), h = getHeight();
        if (w <= 0 || h <= 0) return;
        int cols = Math.max(4, (int) (w / mRenderer.mFontWidth));
        int rows = Math.max(4, (h - mRenderer.mFontLineSpacingAndAscent) / mRenderer.mFontLineSpacing);
        target.updateSize(cols, rows, mRenderer.mFontWidth, mRenderer.mFontLineSpacing);
    }
    public int[] getTerminalPalette(){return mEmulator.mColors.mCurrentColors.clone();}
    public void setCursorTrailView(CursorTrailView view) {
        if (mCursorTrailView == view) return;
        if (mCursorTrailView != null) {
            mCursorTrailView.setOnSettledListener(null);
        }
        mCursorTrailView = view;
        if (view != null) {
            view.setOnSettledListener(this::invalidate);
            view.resetTrail();
            syncCursorTrail();
        }
    }
    public void syncCursorTrail() {
        CursorTrailView trail = mCursorTrailView;
        if (trail == null) return;
        if (mEmulator == null || mEmulator.isEmulatorDisposed()) {
            trail.resetTrail();
            return;
        }
        if (!trail.isTrailEnabled()) return;
        syncCursorTrail(mEmulator.getRawRenderFrame(), false);
    }
    private void syncCursorTrail(TerminalRenderFrame frame, boolean inDraw) {
        CursorTrailView trail = mCursorTrailView;
        if (trail == null || !trail.isTrailEnabled()) return;
        if (mEmulator == null || mEmulator.isEmulatorDisposed() || mRenderer == null || getVisibility() != VISIBLE || frame == null) {
            trail.resetTrail(!inDraw);
            return;
        }
        int visibleRow = frame.nativeViewport ? frame.cursorRow : (frame.cursorRow - mTopRow);
        boolean inBounds = frame.cursorVisible
                && visibleRow >= 0 && visibleRow < frame.rows
                && frame.cursorColumn >= 0 && frame.cursorColumn < frame.columns;
        int startCol = frame.cursorColumn;
        int cellSpan = 1;
        if (inBounds && frame.screen != null) {
            com.termux.terminal.TerminalRow row = frame.screen.allocateFullLineIfNecessary(
                    frame.screen.externalToInternalRow(visibleRow));
            if (row != null && row.hasFrameGeometry()) {
                int width = row.frameColumnWidth(startCol);
                if (width == 0 && startCol > 0) {
                    int prevWidth = row.frameColumnWidth(startCol - 1);
                    if (prevWidth == 2) {
                        startCol -= 1;
                        cellSpan = 2;
                    }
                } else if (width == 2) {
                    cellSpan = 2;
                }
            }
        }
        float cellWidth = mRenderer.mFontWidth;
        int lineSpacing = mRenderer.mFontLineSpacing;
        int topOffset = mRenderer.mFontLineSpacingAndAscent;
        float left = startCol * cellWidth;
        float right = left + cellSpan * cellWidth;
        float bottom = topOffset + (visibleRow + 1) * lineSpacing;
        int effectiveCursorStyle = mForceBlockCursor
                ? TerminalEmulator.TERMINAL_CURSOR_STYLE_BLOCK
                : frame.cursorStyle;
        float cursorHeight = lineSpacing;
        if (effectiveCursorStyle == TerminalEmulator.TERMINAL_CURSOR_STYLE_UNDERLINE) {
            cursorHeight = lineSpacing / 4f;
        } else if (effectiveCursorStyle == TerminalEmulator.TERMINAL_CURSOR_STYLE_BAR) {
            right -= (right - left) * 3f / 4f;
        }
        float top = bottom - cursorHeight;
        int cursorColor = frame.palette[com.termux.terminal.TextStyle.COLOR_INDEX_CURSOR];
        int sessionToken = System.identityHashCode(mTermSession);
        trail.onCursorFrame(
                inBounds,
                left,
                top,
                right,
                bottom,
                cursorColor,
                frame.sourceTopRow,
                frame.totalRows,
                mEmulator.isAlternateBufferActive(),
                frame.rows,
                frame.columns,
                cellWidth,
                lineSpacing,
                sessionToken);
    }
    public void setFilePreview(TerminalPreviewView view){
        mFilePreview=view;resetScrollGesture();
        if(view!=null&&isSelectingText())stopTextSelectionMode();
        if(isAttachedToWindow())getContext().getSystemService(InputMethodManager.class).restartInput(this);
    }


    private TextSelectionCursorController mTextSelectionCursorController;

    private Handler mTerminalCursorBlinkerHandler;
    private TerminalCursorBlinkerRunnable mTerminalCursorBlinkerRunnable;
    private int mTerminalCursorBlinkerRate;
    public static final int TERMINAL_CURSOR_BLINK_RATE_MIN = 100;
    public static final int TERMINAL_CURSOR_BLINK_RATE_MAX = 2000;

    /** Coalesce screen-reader snapshots independently of terminal drawing. */
    private boolean mAccessibilityUpdatePending;
    private final Runnable mUpdateAccessibilityText = () -> {
        mAccessibilityUpdatePending = false;
        if (this.mAccessibilityEnabled && isShown() && getWindowVisibility() == VISIBLE)
            setContentDescription(getText());
    };

    /** The top row of text to display. Ranges from -activeTranscriptRows to 0. */
    int mTopRow;
    /** Native viewport follow intent: true until the user leaves the bottom. */
    private boolean mFollowBottom = true;
    private TerminalBuffer mObservedScreen;
    int[] mDefaultSelectors = new int[]{-1,-1,-1,-1};

    float mScaleFactor = 1.f;
    final GestureAndScaleRecognizer mGestureRecognizer;

    /** Keep track of where mouse touch event started which we report as mouse scroll. */
    private int mMouseScrollStartX = -1, mMouseScrollStartY = -1;
    /** Keep track of the time when a touch event leading to sending mouse scroll events started. */
    private long mMouseStartDownTime = -1;

    /** What was left in from scrolling movement. */
    float mScrollRemainder;

    /** If non-zero, this is the last unicode code point received if that was a combining character. */
    int mCombiningAccent;
    /** Physical presses encoded through the native key encoder, bound to one emulator instance. */
    private final SparseBooleanArray mEncodedPressed = new SparseBooleanArray();
    private final SparseIntArray mEncodedPressedKeys = new SparseIntArray();
    private final SparseIntArray mEncodedPressedMods = new SparseIntArray();
    private final SparseIntArray mEncodedPressedUnshifted = new SparseIntArray();
    private TerminalEmulator mEncodedPressedEmulator;
    private final SparseIntArray mRawTouchLastX = new SparseIntArray(8);
    private final SparseIntArray mRawTouchLastY = new SparseIntArray(8);
    private final StringBuilder mRawTouchBuf = new StringBuilder(256);
    private int mRawTouchLastW = 1;
    private int mRawTouchLastH = 1;
    private TerminalSession mRawTouchSession;

    /**
     * The current AutoFill type returned for {@link View#getAutofillType()} by {@link #getAutofillType()}.
     *
     * The default is {@link #AUTOFILL_TYPE_NONE} so that AutoFill UI, like toolbar above keyboard
     * is not shown automatically, like on Activity starts/View create. This value should be updated
     * to required value, like {@link #AUTOFILL_TYPE_TEXT} before calling
     * {@link AutofillManager#requestAutofill(View)} so that AutoFill UI shows. The updated value
     * set will automatically be restored to {@link #AUTOFILL_TYPE_NONE} in
     * {@link #autofill(AutofillValue)} so that AutoFill UI isn't shown anymore by calling
     * {@link #resetAutoFill()}.
     */
    @RequiresApi(api = Build.VERSION_CODES.O)
    private int mAutoFillType = AUTOFILL_TYPE_NONE;

    /**
     * The current AutoFill type returned for {@link View#getImportantForAutofill()} by
     * {@link #getImportantForAutofill()}.
     *
     * The default is {@link #IMPORTANT_FOR_AUTOFILL_NO} so that view is not considered important
     * for AutoFill. This value should be updated to required value, like
     * {@link #IMPORTANT_FOR_AUTOFILL_YES} before calling {@link AutofillManager#requestAutofill(View)}
     * so that Android and apps consider the view as important for AutoFill to process the request.
     * The updated value set will automatically be restored to {@link #IMPORTANT_FOR_AUTOFILL_NO} in
     * {@link #autofill(AutofillValue)} by calling {@link #resetAutoFill()}.
     */
    @RequiresApi(api = Build.VERSION_CODES.O)
    private int mAutoFillImportance = IMPORTANT_FOR_AUTOFILL_NO;

    /**
     * The current AutoFill hints returned for {@link View#getAutofillHints()} ()} by {@link #getAutofillHints()} ()}.
     *
     * The default is an empty `string[]`. This value should be updated to required value. The
     * updated value set will automatically be restored an empty `string[]` in
     * {@link #autofill(AutofillValue)} by calling {@link #resetAutoFill()}.
     */
    private String[] mAutoFillHints = new String[0];

    private boolean mAccessibilityEnabled;
    private String mLinkOnDown;
    private TerminalSession mLinkSession;
    private long mCliTapDownTime=Long.MIN_VALUE;
    private final OverScroller mScroller;
    private final EdgeEffect mTopGlow;
    private final EdgeEffect mBottomGlow;
    private final int mMinFlingVelocity;
    private final int mMaxFlingVelocity;
    private MotionEvent mFlingAnchorEvent;
    private int mLastFlingY;
    private float mFlingRemainder;
    private boolean mFlingActive;
    private boolean mCaughtFlingOnDown;

    @Override
    public void computeScroll() {
        if (!mFlingActive) return;
        if (mEmulator == null || mEmulator.isEmulatorDisposed() || mRenderer == null) {
            stopFling();
            return;
        }
        boolean more = mScroller.computeScrollOffset();
        int currY = mScroller.getCurrY();
        int dy = currY - mLastFlingY;
        mLastFlingY = currY;
        float totalDy = dy + mFlingRemainder;
        int lineSpacing = Math.max(1, mRenderer.mFontLineSpacing);
        int deltaRows = (int) (totalDy / lineSpacing);
        boolean normalBuffer = !mEmulator.isMouseTrackingActive() && !mEmulator.isAlternateBufferActive();
        if (!normalBuffer && Math.abs(deltaRows) > 4) {
            deltaRows = deltaRows > 0 ? 4 : -4;
            mFlingRemainder = 0f;
        } else {
            mFlingRemainder = totalDy - deltaRows * lineSpacing;
        }
        if (deltaRows != 0) {
            if (normalBuffer) {
                int before = mTopRow;
                int history = historyRows();
                doScroll(null, deltaRows);
                if ((deltaRows < 0 && mTopRow <= -history) || (deltaRows > 0 && mTopRow >= 0)) {
                    int velocity = Math.max(1, Math.round(mScroller.getCurrVelocity()));
                    if (deltaRows < 0 && before > -history) mTopGlow.onAbsorb(velocity);
                    else if (deltaRows > 0 && before < 0) mBottomGlow.onAbsorb(velocity);
                    stopFling();
                    postInvalidateOnAnimation();
                    return;
                }
            } else {
                if (mEmulator.isMouseTrackingActive() && mFlingAnchorEvent == null) {
                    stopFling();
                    return;
                }
                doScroll(mFlingAnchorEvent, deltaRows);
            }
        }
        if (more && !mScroller.isFinished()) {
            postInvalidateOnAnimation();
        } else {
            stopFling();
        }
    }

    /** The {@link KeyEvent} is generated from a virtual keyboard, like manually with the {@link KeyEvent#KeyEvent(int, int)} constructor. */
    public final static int KEY_EVENT_SOURCE_VIRTUAL_KEYBOARD = KeyCharacterMap.VIRTUAL_KEYBOARD; // -1

    /** The {@link KeyEvent} is generated from a non-physical device, like if 0 value is returned by {@link KeyEvent#getDeviceId()}. */
    public final static int KEY_EVENT_SOURCE_SOFT_KEYBOARD = 0;

    private static final String LOG_TAG = "TerminalView";

    public TerminalView(Context context, AttributeSet attributes) { // NO_UCD (unused code)
        super(context, attributes);
        mScroller = new OverScroller(context);
        mTopGlow = new EdgeEffect(context);
        mBottomGlow = new EdgeEffect(context);
        ViewConfiguration vc = ViewConfiguration.get(context);
        mMinFlingVelocity = vc.getScaledMinimumFlingVelocity();
        mMaxFlingVelocity = vc.getScaledMaximumFlingVelocity();
        mGestureRecognizer = new GestureAndScaleRecognizer(context, new GestureAndScaleRecognizer.Listener() {

            boolean scrolledWithFinger;

            @Override
            public boolean onUp(MotionEvent event) {
                mScrollRemainder = 0.0f;
                releaseEdgeGlows();
                if (mCaughtFlingOnDown) {
                    scrolledWithFinger = false;
                    return true;
                }
                if (mEmulator != null && mEmulator.isMouseTrackingActive() && !event.isFromSource(InputDevice.SOURCE_MOUSE) && !isSelectingText() && !scrolledWithFinger) {
                    // A real link tap belongs to the preview, including in mouse-mode TUIs.
                    // The confirmed tap callback will open it; do not also click the CLI.
                    String link=getLinkAt(event);
                    if(link!=null&&link.equals(mLinkOnDown)&&mTermSession==mLinkSession)return true;
                    // The CLI may close an overlay before Android confirms this tap. Never
                    // resolve its newly exposed background as a second, unrelated link click.
                    mCliTapDownTime=event.getDownTime();
                    // Quick event processing when mouse tracking is active - do not wait for check of double tapping
                    // for zooming.
                    sendMouseEventCode(event, TerminalEmulator.MOUSE_LEFT_BUTTON, true);
                    sendMouseEventCode(event, TerminalEmulator.MOUSE_LEFT_BUTTON, false);
                    return true;
                }
                scrolledWithFinger = false;
                return false;
            }

            @Override
            public boolean onSingleTapUp(MotionEvent event) {
                if (mCaughtFlingOnDown) {
                    mCaughtFlingOnDown = false;
                    return true;
                }
                if (mEmulator == null) return true;

                if (isSelectingText()) {
                    stopTextSelectionMode();
                    return true;
                }
                if(event.getDownTime()==mCliTapDownTime)return true;
                String link=getLinkAt(event);
                if(link!=null&&link.equals(mLinkOnDown)&&mTermSession==mLinkSession&&mClient.onLinkTap(link))return true;
                requestFocus();
                mClient.onSingleTapUp(event);
                return true;
            }

            @Override
            public boolean onScroll(MotionEvent e, float distanceX, float distanceY) {
                if (mEmulator == null || mRenderer == null) return true;
                if (mEmulator.isMouseTrackingActive() && e.isFromSource(InputDevice.SOURCE_MOUSE)) {
                    // If moving with mouse pointer while pressing button, report that instead of scroll.
                    // This means that we never report moving with button press-events for touch input,
                    // since we cannot just start sending these events without a starting press event,
                    // which we do not do for touch input, only mouse in onTouchEvent().
                    sendMouseEventCode(e, TerminalEmulator.MOUSE_LEFT_BUTTON_MOVED, true);
                } else {
                    scrolledWithFinger = true;
                    boolean normalTouchScroll = !mEmulator.isMouseTrackingActive()
                            && !mEmulator.isAlternateBufferActive()
                            && !e.isFromSource(InputDevice.SOURCE_MOUSE)
                            && e.getPointerCount() == 1
                            && !isSelectingText()
                            && !mGestureRecognizer.isInProgress();
                    if (normalTouchScroll) {
                        float w = Math.max(1f, getWidth()), h = Math.max(1f, getHeight());
                        if (distanceY > 0f && mTopGlow.getDistance() > 0f) {
                            float consumed = -h * mTopGlow.onPullDistance(-distanceY / h, e.getX() / w);
                            distanceY -= consumed;
                            invalidate();
                        } else if (distanceY < 0f && mBottomGlow.getDistance() > 0f) {
                            float consumed = h * mBottomGlow.onPullDistance(distanceY / h, 1f - e.getX() / w);
                            distanceY -= consumed;
                            invalidate();
                        }
                        int history = historyRows();
                        if (mTopRow <= -history && distanceY < 0f) {
                            mTopGlow.onPullDistance(-distanceY / h, e.getX() / w);
                            mScrollRemainder = 0f;
                            invalidate();
                            return true;
                        }
                        if (mTopRow >= 0 && distanceY > 0f) {
                            mBottomGlow.onPullDistance(distanceY / h, 1f - e.getX() / w);
                            mScrollRemainder = 0f;
                            invalidate();
                            return true;
                        }
                    }
                    distanceY += mScrollRemainder;
                    int lineSpacing = Math.max(1, mRenderer.mFontLineSpacing);
                    int deltaRows = (int) (distanceY / lineSpacing);
                    mScrollRemainder = distanceY - deltaRows * lineSpacing;
                    doScroll(e, deltaRows);
                }
                return true;
            }

            @Override
            public boolean onScale(float focusX, float focusY, float scale) {
                if (mEmulator == null || isSelectingText()) return true;
                stopFling();
                releaseEdgeGlows();
                mScaleFactor *= scale;
                mScaleFactor = mClient.onScale(mScaleFactor);
                return true;
            }

            @Override
            public boolean onFling(final MotionEvent e2, float velocityX, float velocityY) {
                if (mEmulator == null || mRenderer == null || isSelectingText() || mGestureRecognizer.isInProgress()) return true;
                if (e2 != null && e2.isFromSource(InputDevice.SOURCE_MOUSE)) return true;
                if (Math.abs(velocityY) < mMinFlingVelocity || Math.abs(velocityY) < Math.abs(velocityX)) return true;
                float clampedVy = Math.max(-mMaxFlingVelocity, Math.min(mMaxFlingVelocity, velocityY));
                int scrollVy = -Math.round(clampedVy);
                boolean normalBuffer = !mEmulator.isMouseTrackingActive() && !mEmulator.isAlternateBufferActive();
                if (normalBuffer) {
                    int history = historyRows();
                    if ((scrollVy < 0 && mTopRow <= -history) || (scrollVy > 0 && mTopRow >= 0)) return true;
                    mScroller.setFriction(ViewConfiguration.getScrollFriction());
                } else {
                    mScroller.setFriction(ViewConfiguration.getScrollFriction() * 1.45f);
                }
                float carry = mScrollRemainder;
                stopFling();
                if (e2 != null) mFlingAnchorEvent = MotionEvent.obtain(e2);
                mLastFlingY = 0;
                mFlingRemainder = carry;
                mScrollRemainder = 0f;
                int bound = Integer.MAX_VALUE / 4;
                mScroller.fling(0, 0, 0, scrollVy, 0, 0, -bound, bound);
                mFlingActive = true;
                postInvalidateOnAnimation();
                return true;
            }

            @Override
            public boolean onDown(float x, float y) {
                boolean wasFlinging = mFlingActive && !mScroller.isFinished();
                stopFling();
                mCaughtFlingOnDown = wasFlinging;
                scrolledWithFinger = false;
                mMouseStartDownTime = -1;
                mLinkOnDown = wasFlinging ? null : getLinkAt(x, y);
                mLinkSession = mTermSession;
                mScrollRemainder = 0f;
                return false;
            }

            @Override
            public boolean onDoubleTap(MotionEvent event) {
                // Do not treat is as a single confirmed tap - it may be followed by zoom.
                return false;
            }

            @Override
            public void onLongPress(MotionEvent event) {
                if (mGestureRecognizer.isInProgress()) return;
                if (mClient.onLongPress(event)) return;
                if (!isSelectingText()) {
                    LumaHapticsPrefs.performIfEnabled(TerminalView.this, HapticFeedbackConstants.LONG_PRESS);
                    startTextSelectionMode(event);
                }
            }
        });
        updateAccessibilityState();
    }

    public void updateAccessibilityState() {
        AccessibilityManager manager = getContext().getSystemService(AccessibilityManager.class);
        boolean enabled = TerminalAccessibility.needsTerminalText(manager);
        if (mAccessibilityEnabled && !enabled) setContentDescription(null);
        mAccessibilityEnabled = enabled;
    }


    /**
     * @param client The {@link TerminalViewClient} interface implementation to allow
     *                           for communication between {@link TerminalView} and its client.
     */
    public void setTerminalViewClient(TerminalViewClient client) {
        this.mClient = client;
    }

    /**
     * Sets whether terminal view key logging is enabled or not.
     *
     * @param value The boolean value that defines the state.
     */
    public void setIsTerminalViewKeyLoggingEnabled(boolean value) {
        TERMINAL_VIEW_KEY_LOGGING_ENABLED = value;
    }



    /**
     * Attach a {@link TerminalSession} to this view.
     *
     * @param session The {@link TerminalSession} this view will be displaying.
     */
    public boolean attachSession(TerminalSession session) {
        if (session == mTermSession) return false;
        if (session != null && session.isEmulatorDisposed()) return false;
        cancelActiveRawTouches(isRawTouchActive());
        resetScrollGesture();
        mTopRow = 0;
        mFollowBottom = true;
        mObservedScreen = null;

        if (mTextSelectionCursorController != null && isSelectingText()) stopTextSelectionMode();
        if (mEmulator != null) mEmulator.setRenderingActive(false);
        mTermSession = session;
        mEmulator = null;
        mCombiningAccent = 0;
        clearEncodedPresses();
        mEncodedPressedEmulator = null;

        updateSize();

        if (mEmulator != null) mEmulator.setRenderingActive(true);
        // Wait with enabling the scrollbar until we have a terminal to get scroll position from.
        setVerticalScrollBarEnabled(true);

        return true;
    }

    @Override
    public InputConnection onCreateInputConnection(EditorInfo outAttrs) {
        // Ensure that inputType is only set if TerminalView is selected view with the keyboard and
        // an alternate view is not selected, like an EditText. This is necessary if an activity is
        // initially started with the alternate view or if activity is returned to from another app
        // and the alternate view was the one selected the last time.
        if (mClient.isTerminalViewSelected()) {
            int mode = mClient.getInputMode();
            switch (mode) {
                case 1: // TYPE_NULL - Strict Terminal
                    // Using InputType.NULL is the most correct input type and avoids issues with other hacks.
                    // Previous keyboard issues:
                    // https://github.com/termux/termux-packages/issues/25
                    // https://github.com/termux/termux-app/issues/87
                    // https://github.com/termux/termux-app/issues/126
                    // https://github.com/termux/termux-app/issues/137 (japanese chars and TYPE_NULL).
                    outAttrs.inputType = InputType.TYPE_NULL;
                    break;
                case 2: // VISIBLE_PASSWORD - Legacy Workaround
                    // Some keyboards do not reset internal state on TYPE_NULL (Samsung stock keyboards).
                    // https://github.com/termux/termux-app/issues/686
                    // WARNING: Gboard treats "visible password" as ASCII-only, disabling CJK composition.
                    outAttrs.inputType = InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS;
                    break;
                default: // 0 = DEFAULT (Recommended)
                    // TYPE_CLASS_TEXT signals a text field so all IMEs trigger properly.
                    // TYPE_TEXT_FLAG_NO_SUGGESTIONS disables autocomplete without blocking CJK composition.
                    outAttrs.inputType = InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_FILTER
                        | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS;
                    break;
            }
        } else {
            // Corresponds to android:inputType="text"
            outAttrs.inputType =  InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_NORMAL;
        }

        // Note that IME_ACTION_NONE cannot be used as that makes it impossible to input newlines using the on-screen
        // keyboard on Android TV (see https://github.com/termux/termux-app/issues/221).
        outAttrs.imeOptions = EditorInfo.IME_FLAG_NO_FULLSCREEN | EditorInfo.IME_FLAG_NO_EXTRACT_UI
            | EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING;
        final boolean virtualBeforeCursor = mClient.isTerminalViewSelected() && mClient.getInputMode() != 1;
        if (virtualBeforeCursor) {
            outAttrs.initialSelStart = 1024;
            outAttrs.initialSelEnd = 1024;
            if (Build.VERSION.SDK_INT >= 30) {
                outAttrs.setInitialSurroundingSubText(" ", 1023);
            }
        } else {
            outAttrs.initialSelStart = outAttrs.initialSelEnd = 0;
        }

        return new BaseInputConnection(this, true) {

            private int composingDeleteKey = -1;
            private int virtualCursor = 1024;

            private void syncVirtualSelection() {
                if (!virtualBeforeCursor || mFilePreview != null || getEditable().length() != 0) return;
                virtualCursor = (virtualCursor == 1024) ? 1023 : 1024;
                notifyImeVirtualSelection(virtualCursor);
            }

            @Override public CharSequence getTextBeforeCursor(int n, int flags) {
                if (virtualBeforeCursor && mFilePreview == null && getEditable().length() == 0) {
                    return n > 0 ? " " : "";
                }
                return super.getTextBeforeCursor(n, flags);
            }

            @Override public CharSequence getTextAfterCursor(int n, int flags) {
                if (virtualBeforeCursor && mFilePreview == null && getEditable().length() == 0) {
                    return "";
                }
                return super.getTextAfterCursor(n, flags);
            }

            @Override public SurroundingText getSurroundingText(int beforeLength, int afterLength, int flags) {
                if (virtualBeforeCursor && mFilePreview == null && getEditable().length() == 0) {
                    if (beforeLength > 0) {
                        return new SurroundingText(" ", 1, 1, virtualCursor - 1);
                    }
                    return new SurroundingText("", 0, 0, virtualCursor);
                }
                return super.getSurroundingText(beforeLength, afterLength, flags);
            }

            @Override public boolean sendKeyEvent(KeyEvent event) {
                if(mFilePreview!=null){if(event.getAction()==KeyEvent.ACTION_DOWN)mFilePreview.key(event.getKeyCode());return true;}
                int key = event.getKeyCode();
                boolean deleting = key == KeyEvent.KEYCODE_DEL || key == KeyEvent.KEYCODE_FORWARD_DEL;
                Editable content = getEditable();
                if (deleting && event.getAction() == KeyEvent.ACTION_UP && key == composingDeleteKey) {
                    composingDeleteKey = -1;
                    return true;
                }
                if (deleting && content.length() > 0) {
                    if (event.getAction() == KeyEvent.ACTION_DOWN) {
                        composingDeleteKey = key;
                        int cursor = Selection.getSelectionEnd(content);
                        if (cursor < 0) cursor = content.length();
                        if (key == KeyEvent.KEYCODE_DEL && cursor > 0) {
                            content.delete(Character.offsetByCodePoints(content, cursor, -1), cursor);
                        } else if (key == KeyEvent.KEYCODE_FORWARD_DEL && cursor < content.length()) {
                            content.delete(cursor, Character.offsetByCodePoints(content, cursor, 1));
                        }
                    }
                    return true;
                }
                boolean handled = super.sendKeyEvent(event);
                if (deleting && event.getAction() == KeyEvent.ACTION_UP) {
                    syncVirtualSelection();
                }
                return handled;
            }

            @Override
            public boolean setComposingText(CharSequence text,int cursor){
                return mFilePreview!=null || super.setComposingText(text,cursor);
            }

            @Override
            public boolean finishComposingText() {
                if (TERMINAL_VIEW_KEY_LOGGING_ENABLED) mClient.logInfo(LOG_TAG, "IME: finishComposingText()");
                super.finishComposingText();

                getEditable().clear();
                syncVirtualSelection();
                return true;
            }

            @Override
            public boolean commitText(CharSequence text, int newCursorPosition) {
                if(mFilePreview!=null)return true;
                if (TERMINAL_VIEW_KEY_LOGGING_ENABLED) {
                    mClient.logInfo(LOG_TAG, "IME: commitText(\"" + text + "\", " + newCursorPosition + ")");
                }
                String committed = text.toString();
                super.commitText(committed, newCursorPosition);
                if (mEmulator != null) sendTextToTerminal(committed);
                getEditable().clear();
                syncVirtualSelection();
                return true;
            }

            @Override
            public boolean performContextMenuAction(int id) {
                if (mFilePreview != null) return true;
                if (id == android.R.id.paste || id == android.R.id.pasteAsPlainText) {
                    getEditable().clear();
                    pasteFromClipboard();
                    syncVirtualSelection();
                    return true;
                }
                return super.performContextMenuAction(id);
            }

            @TargetApi(34)
            @Override
            public boolean replaceText(int start, int end, CharSequence text, int newCursorPosition,
                                       android.view.inputmethod.TextAttribute textAttribute) {
                if (mFilePreview != null) return true;
                int lo = Math.max(0, Math.min(start, end));
                int hi = Math.max(0, Math.max(start, end));
                if (getEditable().length() == 0 && hi > lo) {
                    int anchor = virtualBeforeCursor ? virtualCursor : 0;
                    int before = Math.max(0, Math.min(anchor - lo, hi - lo));
                    int after = Math.max(0, hi - Math.max(lo, anchor));
                    if (before > 0 || after > 0) deleteSurroundingText(before, after);
                }
                getEditable().clear();
                if (text != null && text.length() > 0 && mEmulator != null) {
                    sendTextToTerminal(text.toString());
                }
                syncVirtualSelection();
                return true;
            }

            @Override
            public boolean deleteSurroundingText(int leftLength, int rightLength) {
                if(mFilePreview!=null)return true;
                if (TERMINAL_VIEW_KEY_LOGGING_ENABLED) {
                    mClient.logInfo(LOG_TAG, "IME: deleteSurroundingText(" + leftLength + ", " + rightLength + ")");
                }
                if (getEditable().length() != 0) return super.deleteSurroundingText(leftLength, rightLength);
                int clampedLeft = Math.max(0, Math.min(leftLength, 128));
                int clampedRight = Math.max(0, Math.min(rightLength, 128));
                KeyEvent deleteDown = new KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DEL);
                KeyEvent deleteUp = new KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_DEL);
                for (int i = 0; i < clampedLeft; i++) {
                    super.sendKeyEvent(deleteDown);
                    super.sendKeyEvent(deleteUp);
                }
                KeyEvent forwardDown = new KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_FORWARD_DEL);
                KeyEvent forwardUp = new KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_FORWARD_DEL);
                for (int i = 0; i < clampedRight; i++) {
                    super.sendKeyEvent(forwardDown);
                    super.sendKeyEvent(forwardUp);
                }
                syncVirtualSelection();
                return true;
            }

            @Override public boolean deleteSurroundingTextInCodePoints(int beforeLength, int afterLength) {
                if (getEditable().length() != 0) {
                    return super.deleteSurroundingTextInCodePoints(beforeLength, afterLength);
                }
                return deleteSurroundingText(beforeLength, afterLength);
            }

            void sendTextToTerminal(CharSequence text) {
                stopTextSelectionMode();
                final int textLengthInChars = text.length();
                if (textLengthInChars == 0) return;
                final boolean virtualCtrl = mClient.readControlKey();
                final boolean virtualAlt = mClient.readAltKey();
                final boolean shiftHeld = mClient.readShiftKey();
                for (int i = 0; i < textLengthInChars; i++) {
                    char firstChar = text.charAt(i);
                    int codePoint;
                    if (Character.isHighSurrogate(firstChar)) {
                        if (++i < textLengthInChars) {
                            codePoint = Character.toCodePoint(firstChar, text.charAt(i));
                        } else {
                            codePoint = TerminalEmulator.UNICODE_REPLACEMENT_CHAR;
                        }
                    } else {
                        codePoint = firstChar;
                    }

                    if (codePoint == '\n' || codePoint == '\r') {
                        sendCommittedEnterOrTab(true, virtualCtrl, virtualAlt, shiftHeld);
                        continue;
                    }
                    if (codePoint == '\t') {
                        sendCommittedEnterOrTab(false, virtualCtrl, virtualAlt, shiftHeld);
                        continue;
                    }

                    if (shiftHeld)
                        codePoint = Character.toUpperCase(codePoint);

                    boolean ctrlHeld = virtualCtrl;
                    if (codePoint <= 31 && codePoint != 27) {
                        ctrlHeld = true;
                        switch (codePoint) {
                            case 31:
                                codePoint = '_';
                                break;
                            case 30:
                                codePoint = '^';
                                break;
                            case 29:
                                codePoint = ']';
                                break;
                            case 28:
                                codePoint = '\\';
                                break;
                            default:
                                codePoint += 96;
                                break;
                        }
                    }

                    inputCodePointResolved(KEY_EVENT_SOURCE_SOFT_KEYBOARD, codePoint, ctrlHeld, virtualAlt, shiftHeld);
                }
            }

        };
    }

    @Override
    protected int computeVerticalScrollRange() {
        return mEmulator == null ? 1 : mEmulator.getViewportTotalRows();
    }

    private void notifyImeVirtualSelection(int position) {
        if (!isAttachedToWindow()) return;
        InputMethodManager imm = getContext().getSystemService(InputMethodManager.class);
        if (imm != null) {
            imm.updateSelection(this, position, position, -1, -1);
        }
    }

    @Override
    protected int computeVerticalScrollExtent() {
        return mEmulator == null ? 1 : mEmulator.mRows;
    }

    @Override
    protected int computeVerticalScrollOffset() {
        return mEmulator == null ? 1 : mEmulator.getViewportTotalRows() + mTopRow - mEmulator.mRows;
    }

    public void onScreenUpdated() {
        onScreenUpdated(false);
    }

    public void onScreenUpdated(boolean skipScrolling) {
        if (mEmulator == null || mEmulator.isEmulatorDisposed()) return;

        onScreenUpdatedInternal(skipScrolling);
        if(getVisibility()!=VISIBLE || getWindowVisibility()!=VISIBLE)return;

        syncCursorTrail();
        invalidate();
        if (mCursorTrailView != null && mCursorTrailView.isTrailEnabled()) {
            mCursorTrailView.invalidate();
        }
        if (mAccessibilityEnabled && !mAccessibilityUpdatePending) {
            mAccessibilityUpdatePending = true;
            postOnAnimation(mUpdateAccessibilityText);
        }
    }

    /** Process scroll logic without triggering invalidation. */
    private void onScreenUpdatedInternal(boolean skipScrolling) {
        if (mRawTouchLastX.size() > 0 && !isRawTouchActive()) {
            cancelActiveRawTouches(false);
        }
        if (mEmulator.usesNativeViewport()) {
            if (mEmulator.hasPendingViewportRestore()) {
                mFollowBottom = false;
            }
            if (mEmulator.consumeViewportRestored()) {
                int history = mEmulator.getViewportHistoryRows();
                mTopRow = Math.max(-history, Math.min(0, mEmulator.getViewportTopRow()));
                mFollowBottom = mTopRow == 0;
            }
            // The native engine owns the viewport anchor. While the user is at the bottom, follow new
            // output even if the engine kept an absolute top-row offset from an empty/short screen.
            if (mFollowBottom && !mEmulator.isAlternateBufferActive()) {
                mEmulator.scrollViewportBottom();
                mTopRow = 0;
                if (mTextSelectionCursorController != null && isSelectingText()) {
                    mTextSelectionCursorController.clampToHistory(-mEmulator.getViewportHistoryRows());
                }
            } else {
                int history = mEmulator.getViewportHistoryRows();
                mTopRow = Math.max(-history, Math.min(0, mEmulator.getViewportTopRow()));
                if (mTextSelectionCursorController != null)
                    mTextSelectionCursorController.clampToHistory(-history);
            }
            mScrollRemainder = 0;
            mEmulator.clearScrollCounter();
            return;
        }
        TerminalBuffer screen = mEmulator.getScreen();
        if (screen != mObservedScreen) {
            mObservedScreen = screen;
            mTopRow = 0;
            mScrollRemainder = 0;
            resetScrollGesture();
        }
        int rowsInHistory = mEmulator.getScreen().getActiveTranscriptRows();
        if (mTopRow < -rowsInHistory) mTopRow = -rowsInHistory;

        if (isSelectingText() || mEmulator.isAutoScrollDisabled() || mTopRow < 0) {

            // Do not scroll when selecting text.
            int rowShift = mEmulator.getScrollCounter();
            if (-mTopRow + rowShift > rowsInHistory) {
                // .. unless we're hitting the end of history transcript, in which
                // case we abort text selection and scroll to end.
                if (isSelectingText())
                    stopTextSelectionMode();

                if (mEmulator.isAutoScrollDisabled() || mTopRow < 0) {
                    mTopRow = -rowsInHistory;
                    skipScrolling = true;
                }
            } else {
                skipScrolling = true;
                mTopRow -= rowShift;
                decrementYTextSelectionCursors(rowShift);
            }
        }

        if (!skipScrolling && mTopRow != 0) {
            // Scroll down if not already there.
            if (mTopRow < -3) {
                // Awaken scroll bars only if scrolling a noticeable amount
                // - we do not want visible scroll bars during normal typing
                // of one row at a time.
                awakenScrollBars();
            }
            mTopRow = 0;
        }

        mEmulator.clearScrollCounter();
    }

    /** This must be called by the hosting activity in {@link Activity#onContextMenuClosed(Menu)}
     * when context menu for the {@link TerminalView} is started by
     * {@link TextSelectionCursorController#ACTION_MORE} is closed. */
    public void onContextMenuClosed(Menu menu) {
        // Unset the stored text since it shouldn't be used anymore and should be cleared from memory
        unsetStoredSelectedText();
    }

    /**
     * Sets the text size, which in turn sets the number of rows and columns.
     *
     * @param textSize the new font size, in physical pixels.
     */
    private static final long HDR_RELEASE_DELAY_MS = 350L;
    private Typeface mTypeface;
    private LumaHdrWindow mHdrWindow;
    private float mDisplayHeadroom = 1f;
    private int mPendingHdrPeak;
    private boolean mHdrPostScheduled;
    private boolean mHdrReleaseDelayed;
    private boolean mHdrSuppressed;
    private final Runnable mApplyHdrPeak = () -> {
        mHdrPostScheduled = false;
        mHdrReleaseDelayed = false;
        requestHdr(mPendingHdrPeak);
    };
    private final ArrayList<DotCommitToken> mDotCommitTokens = new ArrayList<>(8);

    private static final class DotCommitToken implements Runnable {
        WeakReference<TerminalView> viewRef;
        TerminalRenderer renderer;
        long passSeq;
        boolean pending;

        @Override
        public void run() {
            WeakReference<TerminalView> ref = viewRef;
            TerminalRenderer target = renderer;
            long pass = passSeq;
            viewRef = null;
            renderer = null;
            passSeq = 0L;
            pending = false;
            TerminalView view = ref != null ? ref.get() : null;
            if (view != null && target != null && target == view.mRenderer) {
                target.onDotFrameCommitted(pass);
            }
        }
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

    private void configureRenderer() {
        mRenderer.setForceBlockCursor(mForceBlockCursor);
        mRenderer.setDotFadeEnabled(true);
        mRenderer.setDisplayHeadroom(mDisplayHeadroom);
    }

    private void scheduleHdr(int peak) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return;
        int target = (peak > 0 && !mHdrSuppressed && isAttachedToWindow() && hasWindowFocus()) ? peak : 0;
        if (target == 0) {
            if (mHdrWindow == null && !mHdrPostScheduled) return;
            if (mPendingHdrPeak == 0 && (mHdrPostScheduled || (mHdrWindow != null && mHdrWindow.isSatisfied(0)))) {
                return;
            }
            mPendingHdrPeak = 0;
            if (mHdrPostScheduled && !mHdrReleaseDelayed) {
                removeCallbacks(mApplyHdrPeak);
                mHdrPostScheduled = false;
            }
            if (mHdrWindow == null || mHdrWindow.activePeak() == 0) {
                if (mHdrWindow != null && !mHdrPostScheduled) {
                    mHdrPostScheduled = true;
                    mHdrReleaseDelayed = false;
                    post(mApplyHdrPeak);
                }
                return;
            }
            if (!mHdrPostScheduled) {
                mHdrPostScheduled = true;
                mHdrReleaseDelayed = true;
                postDelayed(mApplyHdrPeak, HDR_RELEASE_DELAY_MS);
            }
            return;
        }
        if (target == mPendingHdrPeak
                && (mHdrPostScheduled || (mHdrWindow != null && mHdrWindow.isSatisfied(target)))) {
            return;
        }
        mPendingHdrPeak = target;
        if (mHdrPostScheduled && mHdrReleaseDelayed) {
            removeCallbacks(mApplyHdrPeak);
            mHdrPostScheduled = false;
            mHdrReleaseDelayed = false;
        }
        if (mHdrWindow != null && mHdrWindow.isSatisfied(target)) {
            return;
        }
        if (!mHdrPostScheduled) {
            mHdrPostScheduled = true;
            mHdrReleaseDelayed = false;
            post(mApplyHdrPeak);
        }
    }

    public void setHdrSuppressed(boolean suppressed) {
        if (mHdrSuppressed == suppressed) return;
        mHdrSuppressed = suppressed;
        if (suppressed) {
            releaseHdrNow();
        } else if (mEmulator != null && !mEmulator.isEmulatorDisposed() && isShown()) {
            invalidate();
        }
    }

    public void releaseHdrNow() {
        removeCallbacks(mApplyHdrPeak);
        mHdrPostScheduled = false;
        mHdrReleaseDelayed = false;
        mPendingHdrPeak = 0;
        requestHdr(0);
    }

    private void requestHdr(int peak) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return;
        int target = (peak > 0 && !mHdrSuppressed && isAttachedToWindow() && hasWindowFocus()) ? peak : 0;
        if (mHdrWindow == null) {
            if (target <= 0) return;
            mHdrWindow = new LumaHdrWindow(this, headroom -> {
                if (mDisplayHeadroom == headroom) return;
                mDisplayHeadroom = headroom;
                if (mRenderer != null) mRenderer.setDisplayHeadroom(headroom);
                invalidate();
            });
        }
        mHdrWindow.request(target);
    }

    static int hdrPeak(TerminalRenderFrame frame) {
        if (frame == null || frame.images == null) return 0;
        int peak = 0;
        for (int i = 0, n = frame.images.size(); i < n; i++) {
            TerminalImage image = frame.images.get(i);
            if (TerminalRenderer.isHdrEligible(image) && image.hdrPeak > peak) {
                peak = image.hdrPeak;
            }
        }
        return peak;
    }

    public void setTextSize(int textSize) {
        if(mRenderer!=null && mRenderer.mTextSize==textSize)return;
        resetScrollGesture();
        Typeface face = mRenderer != null ? mRenderer.mTypeface : (mTypeface != null ? mTypeface : BundledTerminalFonts.typeface());
        clearDotCommitTokens();
        if (mRenderer != null) mRenderer.clearRowCache();
        mRenderer = new TerminalRenderer(textSize, face);
        configureRenderer();
        updateSize();
    }

    public void setTypeface(Typeface newTypeface) {
        Typeface resolved = newTypeface != null ? newTypeface : BundledTerminalFonts.typeface();
        mTypeface = resolved;
        resetScrollGesture();
        int textSize = mRenderer != null ? mRenderer.mTextSize : 20;
        clearDotCommitTokens();
        if (mRenderer != null) mRenderer.clearRowCache();
        mRenderer = new TerminalRenderer(textSize, resolved);
        configureRenderer();
        updateSize();
        invalidate();
    }

    @Override
    public boolean onCheckIsTextEditor() {
        return true;
    }

    @Override
    public boolean isOpaque() {
        return false;
    }

    /**
     * Get the zero indexed column and row of the terminal view for the
     * position of the event.
     *
     * @param event The event with the position to get the column and row for.
     * @param relativeToScroll If true the column number will take the scroll
     * position into account. E.g. if scrolled 3 lines up and the event
     * position is in the top left, column will be -3 if relativeToScroll is
     * true and 0 if relativeToScroll is false.
     * @return Array with the column and row.
     */
    /** Standard OSC 8 destination bound to the visible character under the finger. */
    public int getFilePreviewColumns(){return mRenderer==null ? 80 : TerminalPreviewScreen.contentColumns(getWidth(),mRenderer);}
    public String getLinkAt(MotionEvent event){
        return getLinkAt(event.getX(),event.getY());
    }
    private String getLinkAt(float x,float y){
        if(mEmulator==null||mEmulator.isEmulatorDisposed()||mRenderer==null||x<0||y<0||x>=getWidth()||y>=getHeight())return null;
        int column=(int)(x/mRenderer.mFontWidth);
        int row=(int)((y-mRenderer.mFontLineSpacingAndAscent)/mRenderer.mFontLineSpacing)+mTopRow;
        String link=mEmulator.getViewportLink(column,row);
        return com.termux.terminal.TerminalLinks.isOpenable(link) ? link : null;
    }

    public int[] getColumnAndRow(MotionEvent event, boolean relativeToScroll) {
        int column = (int) (event.getX() / mRenderer.mFontWidth);
        int row = (int) ((event.getY() - mRenderer.mFontLineSpacingAndAscent) / mRenderer.mFontLineSpacing);
        if (relativeToScroll) {
            row += mTopRow;
        }
        return new int[] { column, row };
    }

    static final int MAX_PASTE_CHARS = 262_144;

    static CharSequence readClipboardItem(Context context, ClipData.Item item) {
        if (item == null) return null;
        CharSequence text = item.getText();
        if (text != null) {
            if (text.length() == 0 || text.length() > MAX_PASTE_CHARS) return null;
            return text;
        }
        android.net.Uri uri = item.getUri();
        if (uri != null) {
            try (android.content.res.AssetFileDescriptor afd =
                     context.getContentResolver().openTypedAssetFileDescriptor(uri, "text/*", null)) {
                if (afd == null) return null;
                long length = afd.getLength();
                if (length > (long) MAX_PASTE_CHARS * 4L) return null;
                try (java.io.InputStream in = afd.createInputStream()) {
                    return in == null ? null : readBoundedText(in, MAX_PASTE_CHARS);
                }
            } catch (java.io.FileNotFoundException e) {
                String scheme = uri.getScheme();
                if ("content".equals(scheme) || "android.resource".equals(scheme) || "file".equals(scheme)) {
                    return null;
                }
                String uriText = uri.toString();
                return uriText.length() <= MAX_PASTE_CHARS ? uriText : null;
            } catch (java.io.IOException | RuntimeException e) {
                return null;
            }
        }
        android.content.Intent intent = item.getIntent();
        if (intent != null) {
            String uriText = intent.toUri(android.content.Intent.URI_INTENT_SCHEME);
            return uriText.length() <= MAX_PASTE_CHARS ? uriText : null;
        }
        return null;
    }

    static String readBoundedText(java.io.InputStream in, int maxChars) throws java.io.IOException {
        try (java.io.Reader reader = new java.io.InputStreamReader(in, java.nio.charset.StandardCharsets.UTF_8)) {
            StringBuilder out = new StringBuilder();
            char[] buf = new char[4096];
            int n;
            while ((n = reader.read(buf)) != -1) {
                if (out.length() + n > maxChars) return null;
                out.append(buf, 0, n);
            }
            return out.length() == 0 ? null : out.toString();
        }
    }

    public void pasteFromClipboard() {
        if (mEmulator == null || mTermSession == null) return;
        ClipboardManager clipboard = (ClipboardManager) getContext().getSystemService(Context.CLIPBOARD_SERVICE);
        if (clipboard == null || !clipboard.hasPrimaryClip()) return;
        ClipData clip = clipboard.getPrimaryClip();
        if (clip == null || clip.getItemCount() == 0) return;
        CharSequence text = readClipboardItem(getContext(), clip.getItemAt(0));
        if (TextUtils.isEmpty(text)) return;
        if (mClient == null || !mClient.onPasteFromClipboard(text)) {
            mEmulator.paste(text.toString());
        }
    }

    /** Send a single mouse event code to the terminal. */
    void sendMouseEventCode(MotionEvent e, int button, boolean pressed) {
        boolean pixels = mEmulator.isMouseTrackingPixelMode();
        int x, y;
        if (pixels) {
            int pixelWidth = Math.round(mEmulator.mColumns * mRenderer.mFontWidth);
            x = Math.min(pixelWidth, (int) Math.floor(e.getX()) + 1);
            y = (int) Math.floor(e.getY() - mRenderer.mFontLineSpacingAndAscent) + 1;
        } else {
            int[] columnAndRow = getColumnAndRow(e, false);
            x = columnAndRow[0] + 1; y = columnAndRow[1] + 1;
        }
        // Keep a finger scroll anchored to its initial target. Real mouse-wheel events
        // must use their current pointer, not reuse a downTime=0 anchor indefinitely.
        if (pressed && !e.isFromSource(InputDevice.SOURCE_MOUSE)
                && (button == TerminalEmulator.MOUSE_WHEELDOWN_BUTTON || button == TerminalEmulator.MOUSE_WHEELUP_BUTTON)) {
            if (mMouseStartDownTime == e.getDownTime()) {
                x = mMouseScrollStartX; y = mMouseScrollStartY;
            } else {
                mMouseStartDownTime = e.getDownTime();
                mMouseScrollStartX = x; mMouseScrollStartY = y;
            }
        }
        if (pixels) mEmulator.sendMouseEventPixels(button, x, y, pressed);
        else mEmulator.sendMouseEvent(button, x, y, pressed);
    }

    private int historyRows() {
        if (mEmulator == null) return 0;
        return mEmulator.usesNativeViewport()
            ? mEmulator.getViewportHistoryRows()
            : mEmulator.getScreen().getActiveTranscriptRows();
    }

    private void stopFling() {
        mFlingActive = false;
        mFlingRemainder = 0f;
        if (!mScroller.isFinished()) mScroller.forceFinished(true);
        if (mFlingAnchorEvent != null) {
            mFlingAnchorEvent.recycle();
            mFlingAnchorEvent = null;
        }
    }

    private void releaseEdgeGlows() {
        mTopGlow.onRelease();
        mBottomGlow.onRelease();
        if (!mTopGlow.isFinished() || !mBottomGlow.isFinished()) {
            postInvalidateOnAnimation();
        }
    }

    private void finishEdgeGlows() {
        mTopGlow.finish();
        mBottomGlow.finish();
    }

    private void resetScrollGesture() {
        stopFling();
        finishEdgeGlows();
        mCaughtFlingOnDown = false;
        mScrollRemainder = 0f;
        if (mGestureRecognizer != null) mGestureRecognizer.resetScrollVelocity();
    }

    /** Perform a scroll, either from dragging the screen or by scrolling a mouse wheel. */
    void doScroll(MotionEvent event, int rowsDown) {
        if (rowsDown == 0) return;
        if (!mEmulator.isMouseTrackingActive() && !mEmulator.isAlternateBufferActive()) {
            if (mEmulator.usesNativeViewport()) {
                int history = mEmulator.getViewportHistoryRows();
                int newTopRow = (int) Math.min(0L, Math.max(-(long) history, (long) mTopRow + rowsDown));
                if (newTopRow != mTopRow) {
                    mEmulator.setViewportTopRow(newTopRow);
                    mTopRow = Math.max(-mEmulator.getViewportHistoryRows(),
                        Math.min(0, mEmulator.getViewportTopRow()));
                    mFollowBottom = mTopRow == 0;
                    if (mTermSession != null) mTermSession.notifyViewportScroll(mTopRow);
                    syncCursorTrail();
                    if (!awakenScrollBars()) invalidate();
                    if (mCursorTrailView != null && mCursorTrailView.isTrailEnabled()) mCursorTrailView.invalidate();
                }
                return;
            }
            int newTopRow = (int) Math.min(0L,
                    Math.max(-(long) mEmulator.getScreen().getActiveTranscriptRows(), (long) mTopRow + rowsDown));
            if (newTopRow != mTopRow) {
                mTopRow = newTopRow;
                syncCursorTrail();
                if (!awakenScrollBars()) invalidate();
                if (mCursorTrailView != null && mCursorTrailView.isTrailEnabled()) mCursorTrailView.invalidate();
            }
            return;
        }
        boolean up = rowsDown < 0;
        int amount = Math.abs(rowsDown);
        for (int i = 0; i < amount; i++) {
            if (mEmulator.isMouseTrackingActive()) {
                sendMouseEventCode(event, up ? TerminalEmulator.MOUSE_WHEELUP_BUTTON : TerminalEmulator.MOUSE_WHEELDOWN_BUTTON, true);
            } else if (mEmulator.isAlternateBufferActive()) {
                // Send up and down key events for scrolling, which is what some terminals do to make scroll work in
                // e.g. less, which shifts to the alt screen without mouse handling.
                handleKeyCode(up ? KeyEvent.KEYCODE_DPAD_UP : KeyEvent.KEYCODE_DPAD_DOWN, 0, true);
            }
        }
    }

    /** Overriding {@link View#onGenericMotionEvent(MotionEvent)}. */
    @Override
    public boolean onGenericMotionEvent(MotionEvent event) {
        if (mEmulator != null && mEmulator.isMouseTrackingAnyEventActive()
                && event.getAction() == MotionEvent.ACTION_HOVER_MOVE) {
            sendMouseEventCode(event, TerminalEmulator.MOUSE_NO_BUTTON_MOVED, true);
            return true;
        }
        if (mEmulator != null && event.isFromSource(InputDevice.SOURCE_MOUSE) && event.getAction() == MotionEvent.ACTION_SCROLL) {
            // Handle mouse wheel scrolling.
            boolean up = event.getAxisValue(MotionEvent.AXIS_VSCROLL) > 0.0f;
            doScroll(event, up ? -3 : 3);
            return true;
        }
        return false;
    }

    public boolean isRawTouchActive() {
        return mEmulator != null
            && !mEmulator.isEmulatorDisposed()
            && (mTermSession == null || mTermSession.isRunning())
            && mEmulator.isRawTouchActive();
    }

    public void onRawTouchModeChanged(boolean active) {
        if (!active) {
            cancelActiveRawTouches(false);
        } else {
            resetScrollGesture();
            if (isSelectingText()) stopTextSelectionMode();
        }
    }

    private static int clampRawTouchCoord(float value, int limit) {
        int clampedLimit = Math.max(1, limit);
        int px = (int) Math.floor(value);
        if (px < 0) return 0;
        if (px >= clampedLimit) return clampedLimit - 1;
        return px;
    }

    private static void appendRawTouchApc(StringBuilder sb, int id, char state, int x, int y, int w, int h) {
        sb.append("\033_Lv=1,a=u,p=").append(id)
            .append(",s=").append(state)
            .append(",x=").append(x)
            .append(",y=").append(y)
            .append(",w=").append(w)
            .append(",h=").append(h)
            .append("\033\\");
    }

    private static void writeRawTouch(TerminalSession target, StringBuilder sb) {
        if (target == null || sb.length() == 0 || target.isEmulatorDisposed()) return;
        byte[] bytes = sb.toString().getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        target.write(bytes, 0, bytes.length);
    }

    private void cancelActiveRawTouches(boolean sendApc) {
        int count = mRawTouchLastX.size();
        if (count == 0) {
            mRawTouchSession = null;
            return;
        }
        TerminalSession target = mRawTouchSession != null ? mRawTouchSession : mTermSession;
        int w = Math.max(1, mRawTouchLastW);
        int h = Math.max(1, mRawTouchLastH);
        if (sendApc) {
            mRawTouchBuf.setLength(0);
            for (int i = 0; i < count; i++) {
                int id = mRawTouchLastX.keyAt(i);
                int x = mRawTouchLastX.valueAt(i);
                int y = mRawTouchLastY.get(id, 0);
                appendRawTouchApc(mRawTouchBuf, id, 'c', x, y, w, h);
            }
        }
        mRawTouchLastX.clear();
        mRawTouchLastY.clear();
        mRawTouchSession = null;
        android.view.ViewParent parent = getParent();
        if (parent != null) parent.requestDisallowInterceptTouchEvent(false);
        if (sendApc) writeRawTouch(target, mRawTouchBuf);
    }

    private void handleRawTouchEvent(MotionEvent event) {
        int gridW = mRenderer != null
            ? Math.max(1, Math.round(mEmulator.mColumns * mRenderer.mFontWidth))
            : Math.max(1, mEmulator.mColumns * Math.max(1, mEmulator.getCellWidthPixels()));
        int gridH = mRenderer != null
            ? Math.max(1, mEmulator.mRows * mRenderer.mFontLineSpacing)
            : Math.max(1, mEmulator.mRows * Math.max(1, mEmulator.getCellHeightPixels()));
        int topInset = mRenderer != null ? mRenderer.mFontLineSpacingAndAscent : 0;
        int actionMasked = event.getActionMasked();
        android.view.ViewParent parent = getParent();

        switch (actionMasked) {
            case MotionEvent.ACTION_DOWN: {
                if (mRawTouchLastX.size() > 0) cancelActiveRawTouches(true);
                resetScrollGesture();
                if (isSelectingText()) stopTextSelectionMode();
                if (parent != null) parent.requestDisallowInterceptTouchEvent(true);
                mRawTouchLastW = gridW;
                mRawTouchLastH = gridH;
                mRawTouchSession = mTermSession;
                int idx = event.getActionIndex();
                int id = event.getPointerId(idx);
                int px = clampRawTouchCoord(event.getX(idx), gridW);
                int py = clampRawTouchCoord(event.getY(idx) - topInset, gridH);
                mRawTouchLastX.put(id, px);
                mRawTouchLastY.put(id, py);
                mRawTouchBuf.setLength(0);
                appendRawTouchApc(mRawTouchBuf, id, 'd', px, py, gridW, gridH);
                writeRawTouch(mTermSession, mRawTouchBuf);
                break;
            }
            case MotionEvent.ACTION_POINTER_DOWN: {
                if (parent != null) parent.requestDisallowInterceptTouchEvent(true);
                mRawTouchLastW = gridW;
                mRawTouchLastH = gridH;
                mRawTouchSession = mTermSession;
                int idx = event.getActionIndex();
                int id = event.getPointerId(idx);
                int px = clampRawTouchCoord(event.getX(idx), gridW);
                int py = clampRawTouchCoord(event.getY(idx) - topInset, gridH);
                mRawTouchLastX.put(id, px);
                mRawTouchLastY.put(id, py);
                mRawTouchBuf.setLength(0);
                appendRawTouchApc(mRawTouchBuf, id, 'd', px, py, gridW, gridH);
                writeRawTouch(mTermSession, mRawTouchBuf);
                break;
            }
            case MotionEvent.ACTION_MOVE: {
                mRawTouchLastW = gridW;
                mRawTouchLastH = gridH;
                mRawTouchSession = mTermSession;
                mRawTouchBuf.setLength(0);
                for (int i = 0, count = event.getPointerCount(); i < count; i++) {
                    int id = event.getPointerId(i);
                    int px = clampRawTouchCoord(event.getX(i), gridW);
                    int py = clampRawTouchCoord(event.getY(i) - topInset, gridH);
                    int keyIdx = mRawTouchLastX.indexOfKey(id);
                    if (keyIdx < 0) {
                        mRawTouchLastX.put(id, px);
                        mRawTouchLastY.put(id, py);
                        appendRawTouchApc(mRawTouchBuf, id, 'd', px, py, gridW, gridH);
                    } else {
                        int prevX = mRawTouchLastX.valueAt(keyIdx);
                        int prevY = mRawTouchLastY.get(id, Integer.MIN_VALUE);
                        if (px != prevX || py != prevY) {
                            mRawTouchLastX.setValueAt(keyIdx, px);
                            mRawTouchLastY.put(id, py);
                            appendRawTouchApc(mRawTouchBuf, id, 'm', px, py, gridW, gridH);
                        }
                    }
                }
                if (mRawTouchBuf.length() > 0) writeRawTouch(mTermSession, mRawTouchBuf);
                break;
            }
            case MotionEvent.ACTION_POINTER_UP:
            case MotionEvent.ACTION_UP: {
                mRawTouchLastW = gridW;
                mRawTouchLastH = gridH;
                int idx = event.getActionIndex();
                int id = event.getPointerId(idx);
                int px = clampRawTouchCoord(event.getX(idx), gridW);
                int py = clampRawTouchCoord(event.getY(idx) - topInset, gridH);
                mRawTouchLastX.delete(id);
                mRawTouchLastY.delete(id);
                mRawTouchBuf.setLength(0);
                appendRawTouchApc(mRawTouchBuf, id, 'u', px, py, gridW, gridH);
                if (actionMasked == MotionEvent.ACTION_UP && mRawTouchLastX.size() > 0) {
                    for (int i = 0, rem = mRawTouchLastX.size(); i < rem; i++) {
                        int remId = mRawTouchLastX.keyAt(i);
                        appendRawTouchApc(mRawTouchBuf, remId, 'c',
                            mRawTouchLastX.valueAt(i), mRawTouchLastY.get(remId, 0), gridW, gridH);
                    }
                    mRawTouchLastX.clear();
                    mRawTouchLastY.clear();
                }
                if (mRawTouchLastX.size() == 0) {
                    mRawTouchSession = null;
                    if (parent != null) parent.requestDisallowInterceptTouchEvent(false);
                }
                writeRawTouch(mTermSession, mRawTouchBuf);
                break;
            }
            case MotionEvent.ACTION_CANCEL: {
                mRawTouchLastW = gridW;
                mRawTouchLastH = gridH;
                for (int i = 0, count = event.getPointerCount(); i < count; i++) {
                    int id = event.getPointerId(i);
                    if (mRawTouchLastX.indexOfKey(id) >= 0) {
                        mRawTouchLastX.put(id, clampRawTouchCoord(event.getX(i), gridW));
                        mRawTouchLastY.put(id, clampRawTouchCoord(event.getY(i) - topInset, gridH));
                    }
                }
                cancelActiveRawTouches(true);
                break;
            }
            default:
                break;
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    @Override
    @TargetApi(23)
    public boolean onTouchEvent(MotionEvent event) {
        if (event.getActionMasked() == MotionEvent.ACTION_DOWN && mEmulator != null) mEmulator.onUserInteraction();
        if (mEmulator == null) return true;
        if (isRawTouchActive()) {
            handleRawTouchEvent(event);
            return true;
        } else if (mRawTouchLastX.size() > 0) {
            cancelActiveRawTouches(false);
        }
        final int action = event.getAction();

        if (isSelectingText()) {
            updateFloatingToolbarVisibility(event);
            mGestureRecognizer.onTouchEvent(event);
            return true;
        } else if (event.isFromSource(InputDevice.SOURCE_MOUSE)) {
            if (event.isButtonPressed(MotionEvent.BUTTON_SECONDARY)) {
                if (action == MotionEvent.ACTION_DOWN) showContextMenu();
                return true;
            } else if (event.isButtonPressed(MotionEvent.BUTTON_TERTIARY)) {
                if (action == MotionEvent.ACTION_DOWN) pasteFromClipboard();
            } else if (mEmulator.isMouseTrackingActive()) { // BUTTON_PRIMARY.
                mCliTapDownTime=event.getDownTime();
                switch (event.getAction()) {
                    case MotionEvent.ACTION_DOWN:
                    case MotionEvent.ACTION_UP:
                        sendMouseEventCode(event, TerminalEmulator.MOUSE_LEFT_BUTTON, event.getAction() == MotionEvent.ACTION_DOWN);
                        break;
                    case MotionEvent.ACTION_MOVE:
                        sendMouseEventCode(event, TerminalEmulator.MOUSE_LEFT_BUTTON_MOVED, true);
                        break;
                }
            }
        }

        final int actionMasked = event.getActionMasked();
        if (actionMasked == MotionEvent.ACTION_POINTER_DOWN) {
            stopFling();
            releaseEdgeGlows();
        }
        mGestureRecognizer.onTouchEvent(event);
        if (actionMasked == MotionEvent.ACTION_UP || actionMasked == MotionEvent.ACTION_CANCEL) {
            releaseEdgeGlows();
            if (actionMasked == MotionEvent.ACTION_CANCEL) mCaughtFlingOnDown = false;
        }
        return true;
    }

    @Override
    public boolean onKeyPreIme(int keyCode, KeyEvent event) {
        if (TERMINAL_VIEW_KEY_LOGGING_ENABLED)
            mClient.logInfo(LOG_TAG, "onKeyPreIme(keyCode=" + keyCode + ", event=" + event + ")");
        if (keyCode == KeyEvent.KEYCODE_BACK) {
            cancelRequestAutoFill();
            if (isSelectingText()) {
                stopTextSelectionMode();
                return true;
            } else if (mClient.shouldBackButtonBeMappedToEscape()) {
                // Intercept back button to treat it as escape:
                switch (event.getAction()) {
                    case KeyEvent.ACTION_DOWN:
                        return onKeyDown(keyCode, event);
                    case KeyEvent.ACTION_UP:
                        return onKeyUp(keyCode, event);
                }
            }
        } else if (mClient.shouldUseCtrlSpaceWorkaround() &&
                   keyCode == KeyEvent.KEYCODE_SPACE && event.isCtrlPressed()) {
            /* ctrl+space does not work on some ROMs without this workaround.
               However, this breaks it on devices where it works out of the box. */
            return onKeyDown(keyCode, event);
        }
        return super.onKeyPreIme(keyCode, event);
    }

    /**
     * Key presses in software keyboards will generally NOT trigger this listener, although some
     * may elect to do so in some situations. Do not rely on this to catch software key presses.
     * Gboard calls this when shouldEnforceCharBasedInput() is disabled (InputType.TYPE_NULL) instead
     * of calling commitText(), with deviceId=-1. However, Hacker's Keyboard, OpenBoard, LG Keyboard
     * call commitText().
     *
     * This function may also be called directly without android calling it, like by
     * `TerminalExtraKeys` which generates a KeyEvent manually which uses {@link KeyCharacterMap#VIRTUAL_KEYBOARD}
     * as the device (deviceId=-1), as does Gboard. That would normally use mappings defined in
     * `/system/usr/keychars/Virtual.kcm`. You can run `dumpsys input` to find the `KeyCharacterMapFile`
     * used by virtual keyboard or hardware keyboard. Note that virtual keyboard device is not the
     * same as software keyboard, like Gboard, etc. Its a fake device used for generating events and
     * for testing.
     *
     * We handle shift key in `commitText()` to convert codepoint to uppercase case there with a
     * call to {@link Character#toUpperCase(int)}, but here we instead rely on getUnicodeChar() for
     * conversion of keyCode, for both hardware keyboard shift key (via effectiveMetaState) and
     * `mClient.readShiftKey()`, based on value in kcm files.
     * This may result in different behaviour depending on keyboard and android kcm files set for the
     * InputDevice for the event passed to this function. This will likely be an issue for non-english
     * languages since `Virtual.kcm` in english only by default or at least in AOSP. For both hardware
     * shift key (via effectiveMetaState) and `mClient.readShiftKey()`, `getUnicodeChar()` is used
     * for shift specific behaviour which usually is to uppercase.
     *
     * For fn key on hardware keyboard, android checks kcm files for hardware keyboards, which is
     * `Generic.kcm` by default, unless a vendor specific one is defined. The event passed will have
     * {@link KeyEvent#META_FUNCTION_ON} set. If the kcm file only defines a single character or unicode
     * code point `\\uxxxx`, then only one event is passed with that value. However, if kcm defines
     * a `fallback` key for fn or others, like `key DPAD_UP { ... fn: fallback PAGE_UP }`, then
     * android will first pass an event with original key `DPAD_UP` and {@link KeyEvent#META_FUNCTION_ON}
     * set. But this function will not consume it and android will pass another event with `PAGE_UP`
     * and {@link KeyEvent#META_FUNCTION_ON} not set, which will be consumed.
     *
     * Now there are some other issues as well, firstly ctrl and alt flags are not passed to
     * `getUnicodeChar()`, so modified key values in kcm are not used. Secondly, if the kcm file
     * for other modifiers like shift or fn define a non-alphabet, like { fn: '\u0015' } to act as
     * DPAD_LEFT, the `getUnicodeChar()` will correctly return `21` as the code point but action will
     * not happen because the `handleKeyCode()` function that transforms DPAD_LEFT to `\033[D`
     * escape sequence for the terminal to perform the left action would not be called since its
     * called before `getUnicodeChar()` and terminal will instead get `21 0x15 Negative Acknowledgement`.
     * The solution to such issues is calling `getUnicodeChar()` before the call to `handleKeyCode()`
     * if user has defined a custom kcm file, like done in POC mentioned in #2237. Note that
     * Hacker's Keyboard calls `commitText()` so don't test fn/shift with it for this function.
     * https://github.com/termux/termux-app/pull/2237
     * https://github.com/agnostic-apollo/termux-app/blob/terminal-code-point-custom-mapping/terminal-view/src/main/java/com/termux/view/TerminalView.java
     *
     * Key Character Map (kcm) and Key Layout (kl) files info:
     * https://source.android.com/devices/input/key-character-map-files
     * https://source.android.com/devices/input/key-layout-files
     * https://source.android.com/devices/input/keyboard-devices
     * AOSP kcm and kl files:
     * https://cs.android.com/android/platform/superproject/+/android-11.0.0_r40:frameworks/base/data/keyboards
     * https://cs.android.com/android/platform/superproject/+/android-11.0.0_r40:frameworks/base/packages/InputDevices/res/raw
     *
     * KeyCodes:
     * https://cs.android.com/android/platform/superproject/+/android-11.0.0_r40:frameworks/base/core/java/android/view/KeyEvent.java
     * https://cs.android.com/android/platform/superproject/+/master:frameworks/native/include/android/keycodes.h
     *
     * `dumpsys input`:
     * https://cs.android.com/android/platform/superproject/+/android-11.0.0_r40:frameworks/native/services/inputflinger/reader/EventHub.cpp;l=1917
     *
     * Loading of keymap:
     * https://cs.android.com/android/platform/superproject/+/android-11.0.0_r40:frameworks/native/services/inputflinger/reader/EventHub.cpp;l=1644
     * https://cs.android.com/android/platform/superproject/+/android-11.0.0_r40:frameworks/native/libs/input/Keyboard.cpp;l=41
     * https://cs.android.com/android/platform/superproject/+/android-11.0.0_r40:frameworks/native/libs/input/InputDevice.cpp
     * OVERLAY keymaps for hardware keyboards may be combined as well:
     * https://cs.android.com/android/platform/superproject/+/android-11.0.0_r40:frameworks/native/libs/input/KeyCharacterMap.cpp;l=165
     * https://cs.android.com/android/platform/superproject/+/android-11.0.0_r40:frameworks/native/libs/input/KeyCharacterMap.cpp;l=831
     *
     * Parse kcm file:
     * https://cs.android.com/android/platform/superproject/+/android-11.0.0_r40:frameworks/native/libs/input/KeyCharacterMap.cpp;l=727
     * Parse key value:
     * https://cs.android.com/android/platform/superproject/+/android-11.0.0_r40:frameworks/native/libs/input/KeyCharacterMap.cpp;l=981
     *
     * `KeyEvent.getUnicodeChar()`
     * https://cs.android.com/android/platform/superproject/+/android-11.0.0_r40:frameworks/base/core/java/android/view/KeyEvent.java;l=2716
     * https://cs.android.com/android/platform/superproject/+/master:frameworks/base/core/java/android/view/KeyCharacterMap.java;l=368
     * https://cs.android.com/android/platform/superproject/+/android-11.0.0_r40:frameworks/base/core/jni/android_view_KeyCharacterMap.cpp;l=117
     * https://cs.android.com/android/platform/superproject/+/android-11.0.0_r40:frameworks/native/libs/input/KeyCharacterMap.cpp;l=231
     *
     * Keyboard layouts advertised by applications, like for hardware keyboards via #ACTION_QUERY_KEYBOARD_LAYOUTS
     * Config is stored in `/data/system/input-manager-state.xml`
     * https://github.com/ris58h/custom-keyboard-layout
     * Loading from apps:
     * https://cs.android.com/android/platform/superproject/+/master:frameworks/base/services/core/java/com/android/server/input/InputManagerService.java;l=1221
     * Set:
     * https://cs.android.com/android/platform/superproject/+/android-11.0.0_r40:frameworks/base/core/java/android/hardware/input/InputManager.java;l=89
     * https://cs.android.com/android/platform/superproject/+/android-11.0.0_r40:frameworks/base/core/java/android/hardware/input/InputManager.java;l=543
     * https://cs.android.com/android/platform/superproject/+/android-11.0.0_r40:packages/apps/Settings/src/com/android/settings/inputmethod/KeyboardLayoutDialogFragment.java;l=167
     * https://cs.android.com/android/platform/superproject/+/master:frameworks/base/services/core/java/com/android/server/input/InputManagerService.java;l=1385
     * https://cs.android.com/android/platform/superproject/+/master:frameworks/base/services/core/java/com/android/server/input/PersistentDataStore.java
     * Get overlay keyboard layout
     * https://cs.android.com/android/platform/superproject/+/master:frameworks/base/services/core/java/com/android/server/input/InputManagerService.java;l=2158
     * https://cs.android.com/android/platform/superproject/+/android-11.0.0_r40:frameworks/base/services/core/jni/com_android_server_input_InputManagerService.cpp;l=616
     */
    /** Null = encoder unavailable/rejected; empty = handled with no output (never legacy fallback). */
    private byte[] encodeKeyEvent(int key,int action,int mods,int consumedMods,byte[] utf8,
                                  int unshiftedCodepoint,boolean composing){
        if(mTermSession==null||mEmulator==null)return null;
        if(action==GhosttyKey.ACTION_PRESS&&mEncodedPressedEmulator!=mEmulator){
            clearEncodedPresses();mEncodedPressedEmulator=mEmulator;
        }
        return mTermSession.encodeKey(key,action,mods,consumedMods,utf8,unshiftedCodepoint,composing);
    }
    private void clearEncodedPresses(){
        mEncodedPressed.clear();mEncodedPressedKeys.clear();
        mEncodedPressedMods.clear();mEncodedPressedUnshifted.clear();
    }

    private static byte[] utf8(int codePoint){
        if(codePoint<0||codePoint>0x10ffff||(codePoint>=0xd800&&codePoint<=0xdfff))return null;
        return new String(Character.toChars(codePoint)).getBytes(java.nio.charset.StandardCharsets.UTF_8);
    }

    private boolean writeEncoded(byte[] bytes){
        if(bytes==null)return false;
        if(bytes.length>0)mTermSession.write(bytes,0,bytes.length);
        return true;
    }

    @Override
    public boolean onKeyMultiple(int keyCode, int repeatCount, KeyEvent event) {
        if (mFilePreview != null) {
            return mFilePreview.key(keyCode);
        }
        if (mEmulator == null) return true;
        if (keyCode == KeyEvent.KEYCODE_UNKNOWN) {
            String chars = event.getCharacters();
            if (chars != null && !chars.isEmpty() && mTermSession != null) {
                scrollToBottom();
                mTermSession.write(chars);
            }
            return true;
        }
        int clamped = Math.max(1, Math.min(repeatCount, 128));
        long now = event.getEventTime();
        for (int i = 0; i < clamped; i++) {
            KeyEvent down = new KeyEvent(
                    now,
                    now,
                    KeyEvent.ACTION_DOWN,
                    keyCode,
                    i,
                    event.getMetaState(),
                    event.getDeviceId(),
                    event.getScanCode(),
                    event.getFlags(),
                    event.getSource());
            onKeyDown(keyCode, down);
        }
        return true;
    }

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        if(mFilePreview!=null){if(event.isSystem()&&keyCode!=KeyEvent.KEYCODE_BACK)return super.onKeyDown(keyCode,event);return mFilePreview.key(keyCode);}
        if (TERMINAL_VIEW_KEY_LOGGING_ENABLED)
            mClient.logInfo(LOG_TAG, "onKeyDown(keyCode=" + keyCode + ", isSystem()=" + event.isSystem() + ", event=" + event + ")");
        if (mEmulator == null) return true;
        if (isSelectingText()) {
            stopTextSelectionMode();
        }

        if (mClient.onKeyDown(keyCode, event, mTermSession)) {
            invalidate();
            return true;
        } else if (event.isSystem() && (!mClient.shouldBackButtonBeMappedToEscape() || keyCode != KeyEvent.KEYCODE_BACK)) {
            return super.onKeyDown(keyCode, event);
        } else if (event.getAction() == KeyEvent.ACTION_MULTIPLE && keyCode == KeyEvent.KEYCODE_UNKNOWN) {
            mTermSession.write(event.getCharacters());
            return true;
        }

        final int metaState = event.getMetaState();
        final boolean virtualControlDown = mClient.readControlKey();
        final boolean virtualAltDown = mClient.readAltKey();
        final boolean virtualShiftDown = mClient.readShiftKey();
        final boolean controlDown = event.isCtrlPressed() || virtualControlDown;
        final boolean leftAltDown = (metaState & KeyEvent.META_ALT_LEFT_ON) != 0 || virtualAltDown;
        final boolean shiftDown = event.isShiftPressed() || virtualShiftDown;
        final boolean rightAltDownFromEvent = (metaState & KeyEvent.META_ALT_RIGHT_ON) != 0;

        int keyMod = 0;
        if (controlDown) keyMod |= KeyHandler.KEYMOD_CTRL;
        if (event.isAltPressed() || leftAltDown) keyMod |= KeyHandler.KEYMOD_ALT;
        if (shiftDown) keyMod |= KeyHandler.KEYMOD_SHIFT;
        if (event.isNumLockOn()) keyMod |= KeyHandler.KEYMOD_NUM_LOCK;
        if (!event.isFunctionPressed() && handleKeyCodeAction(keyCode, keyMod)) return true;

        int bitsToClear = KeyEvent.META_CTRL_MASK;
        if (!rightAltDownFromEvent) {
            bitsToClear |= KeyEvent.META_ALT_ON | KeyEvent.META_ALT_LEFT_ON;
        }
        int effectiveMetaState = event.getMetaState() & ~bitsToClear;

        if (shiftDown) effectiveMetaState |= KeyEvent.META_SHIFT_ON | KeyEvent.META_SHIFT_LEFT_ON;
        if (mClient.readFnKey()) effectiveMetaState |= KeyEvent.META_FUNCTION_ON;

        int result = event.getUnicodeChar(effectiveMetaState);
        if (TERMINAL_VIEW_KEY_LOGGING_ENABLED)
            mClient.logInfo(LOG_TAG, "KeyEvent#getUnicodeChar(" + effectiveMetaState + ") returned: " + result);

        final int oldCombiningAccent = mCombiningAccent;
        int encoded = result;
        if ((result & KeyCharacterMap.COMBINING_ACCENT) != 0) {
            if (mCombiningAccent != 0)
                inputCodePointResolved(event.getDeviceId(), mCombiningAccent, controlDown, leftAltDown, false);
            mCombiningAccent = result & KeyCharacterMap.COMBINING_ACCENT_MASK;
            invalidate();
            return true;
        }
        boolean compositionResolved = false;
        if (mCombiningAccent != 0 && result > 0) {
            int combinedChar = KeyCharacterMap.getDeadChar(mCombiningAccent, result);
            if (combinedChar > 0) { encoded = combinedChar; compositionResolved = true; }
            mCombiningAccent = 0;
        }
        if (compositionResolved) {
            inputCodePointResolved(event.getDeviceId(), encoded, controlDown, leftAltDown, virtualShiftDown);
            if (mCombiningAccent != oldCombiningAccent) invalidate();
            return true;
        }
        final int ghostKey = event.isFunctionPressed() ? AndroidKeyMap.UNKNOWN : AndroidKeyMap.keyForCode(keyCode);
        final boolean protocolActive = mEmulator != null && mEmulator.isKeyboardProtocolActive();
        if (mTermSession != null && mEmulator != null) {
            boolean textKey;
            int encodedKey;
            if (ghostKey != AndroidKeyMap.UNKNOWN) {
                encodedKey = ghostKey;
                textKey = AndroidKeyMap.producesText(ghostKey, encoded);
            } else {
                byte[] unknownText = encoded >= 32 && encoded != 0x7f ? utf8(encoded) : null;
                if (unknownText == null) {
                    textKey = false; encodedKey = AndroidKeyMap.UNKNOWN;
                    // A protocol-active terminal must not send an unmapped physical key through the
                    // legacy/raw path. Fn keeps returning false so Android can deliver its fallback.
                    if (protocolActive && !event.isFunctionPressed()) return true;
                } else {
                    encodedKey = GhosttyKey.UNIDENTIFIED;
                    textKey = true;
                }
            }
            if (ghostKey != AndroidKeyMap.UNKNOWN || (textKey && protocolActive)) {
                if (textKey && mClient.onCodePoint(encoded, controlDown, mTermSession)) {
                    if (mCombiningAccent != oldCombiningAccent) invalidate();
                    return true;
                }
                boolean altMod = leftAltDown || (event.isAltPressed() && !rightAltDownFromEvent);
                int mods = AndroidKeyMap.mods(shiftDown, controlDown, altMod, event.isMetaPressed(),
                    event.isCapsLockOn(), event.isNumLockOn(), metaState);
                int unshifted = event.getUnicodeChar(0);
                if (unshifted <= 0) unshifted = encoded;
                int consumed = shiftDown && unshifted != encoded ? GhosttyKey.MOD_SHIFT : 0;
                byte[] text = textKey ? utf8(encoded) : null;
                int action = event.getRepeatCount() > 0 ? GhosttyKey.ACTION_REPEAT : GhosttyKey.ACTION_PRESS;
                byte[] encodedBytes = encodeKeyEvent(encodedKey, action, mods, consumed, text, unshifted, false);
                if (encodedBytes != null) {
                    if (action == GhosttyKey.ACTION_PRESS && event.getDeviceId() > 0) {
                        mEncodedPressed.put(keyCode, true);
                        mEncodedPressedKeys.put(keyCode, encodedKey);
                        mEncodedPressedMods.put(keyCode, mods);
                        mEncodedPressedUnshifted.put(keyCode, unshifted);
                    }
                    if (encodedBytes.length > 0) {
                        scrollToBottom();
                        writeEncoded(encodedBytes);
                    }
                    if (mCombiningAccent != oldCombiningAccent) invalidate();
                    return true;
                }
                // A protocol-active terminal must never fall back to legacy escape bytes for a
                // mapped or text-producing unmapped physical key.
                if (protocolActive) return true;
            }
        }

        // https://github.com/termux/termux-app/issues/731
        if (!event.isFunctionPressed() && handleKeyCode(keyCode, keyMod)) {
            if (TERMINAL_VIEW_KEY_LOGGING_ENABLED) mClient.logInfo(LOG_TAG, "handleKeyCode() took key event");
            return true;
        }

        if (encoded <= 0) {
            return false;
        }
        inputCodePointResolved(event.getDeviceId(), encoded, controlDown, leftAltDown, shiftDown);

        if (mCombiningAccent != oldCombiningAccent) invalidate();

        return true;
    }

    private void sendCommittedEnterOrTab(boolean isEnter, boolean controlDown, boolean altDown, boolean shiftDown) {
        if (mTermSession == null) return;
        if (mClient.onCodePoint(isEnter ? '\r' : '\t', controlDown, mTermSession)) return;
        if (mEmulator != null) mEmulator.setCursorBlinkState(true);
        if (mTermSession.isKeyboardProtocolActive()) {
            int mods = AndroidKeyMap.mods(shiftDown, controlDown, altDown, false, false, false, 0);
            int key = isEnter ? GhosttyKey.ENTER : GhosttyKey.TAB;
            byte[] encoded = encodeKeyEvent(key, GhosttyKey.ACTION_PRESS, mods, 0, null, 0, false);
            if (encoded != null) {
                scrollToBottom();
                writeEncoded(encoded);
            }
            return;
        }
        scrollToBottom();
        if (isEnter) {
            mTermSession.writeCodePoint(altDown, '\r');
        } else if (shiftDown && !controlDown && !altDown) {
            byte[] backTab = "\033[Z".getBytes(java.nio.charset.StandardCharsets.UTF_8);
            mTermSession.write(backTab, 0, backTab.length);
        } else {
            mTermSession.writeCodePoint(altDown, '\t');
        }
    }

    public void inputCodePoint(int eventSource, int codePoint, boolean controlDownFromEvent, boolean leftAltDownFromEvent) {
        final boolean virtualCtrl = mClient.readControlKey();
        final boolean virtualAlt = mClient.readAltKey();
        final boolean virtualShift = mClient.readShiftKey();
        inputCodePointResolved(eventSource, codePoint,
            controlDownFromEvent || virtualCtrl,
            leftAltDownFromEvent || virtualAlt,
            virtualShift);
    }

    private void inputCodePointResolved(int eventSource, int codePoint, boolean controlDown,
                                        boolean altDown, boolean shiftDownFromClient) {
        if (TERMINAL_VIEW_KEY_LOGGING_ENABLED) {
            mClient.logInfo(LOG_TAG, "inputCodePoint(eventSource=" + eventSource + ", codePoint=" + codePoint + ", controlDown=" + controlDown + ", altDown="
                + altDown + ")");
        }

        if (mTermSession == null) return;

        if (mEmulator != null)
            mEmulator.setCursorBlinkState(true);

        if (mClient.onCodePoint(codePoint, controlDown, mTermSession)) return;

        byte[] textBytes = codePoint >= 32 && codePoint != 0x7f ? utf8(codePoint) : null;
        if (textBytes != null && (controlDown || altDown || shiftDownFromClient)
                && mTermSession.isKeyboardProtocolActive()) {
            int mods = AndroidKeyMap.mods(shiftDownFromClient, controlDown, altDown, false, false, false, 0);
            byte[] encoded = mTermSession.encodeKey(GhosttyKey.UNIDENTIFIED, GhosttyKey.ACTION_PRESS,
                mods, 0, textBytes, codePoint, false);
            if (encoded != null) {
                scrollToBottom();
                if (encoded.length > 0) mTermSession.write(encoded, 0, encoded.length);
                return;
            }
            return;
        }

        if (controlDown) {
            if (codePoint >= 'a' && codePoint <= 'z') {
                codePoint = codePoint - 'a' + 1;
            } else if (codePoint >= 'A' && codePoint <= 'Z') {
                codePoint = codePoint - 'A' + 1;
            } else if (codePoint == ' ' || codePoint == '2') {
                codePoint = 0;
            } else if (codePoint == '[' || codePoint == '3') {
                codePoint = 27; // ^[ (Esc)
            } else if (codePoint == '\\' || codePoint == '4') {
                codePoint = 28;
            } else if (codePoint == ']' || codePoint == '5') {
                codePoint = 29;
            } else if (codePoint == '^' || codePoint == '6') {
                codePoint = 30; // control-^
            } else if (codePoint == '_' || codePoint == '7' || codePoint == '/') {
                // "Ctrl-/ sends 0x1f which is equivalent of Ctrl-_ since the days of VT102"
                // - http://apple.stackexchange.com/questions/24261/how-do-i-send-c-that-is-control-slash-to-the-terminal
                codePoint = 31;
            } else if (codePoint == '8') {
                codePoint = 127; // DEL
            }
        }

        if (codePoint > -1) {
            scrollToBottom();
            // If not virtual or soft keyboard.
            if (eventSource > KEY_EVENT_SOURCE_SOFT_KEYBOARD) {
                // Work around bluetooth keyboards sending funny unicode characters instead
                // of the more normal ones from ASCII that terminal programs expect - the
                // desire to input the original characters should be low.
                switch (codePoint) {
                    case 0x02DC: // SMALL TILDE.
                        codePoint = 0x007E; // TILDE (~).
                        break;
                    case 0x02CB: // MODIFIER LETTER GRAVE ACCENT.
                        codePoint = 0x0060; // GRAVE ACCENT (`).
                        break;
                    case 0x02C6: // MODIFIER LETTER CIRCUMFLEX ACCENT.
                        codePoint = 0x005E; // CIRCUMFLEX ACCENT (^).
                        break;
                }
            }

            // If left alt, send escape before the code point to make e.g. Alt+B and Alt+F work in readline:
            mTermSession.writeCodePoint(altDown, codePoint);
        }
    }

    /** Input the specified keyCode if applicable and return if the input was consumed. */
    public boolean handleKeyCode(int keyCode, int keyMod) {
        return handleKeyCode(keyCode, keyMod, false);
    }

    /** Scroll-generated arrow keys must not cancel their own inertial gesture. */
    private boolean handleKeyCode(int keyCode, int keyMod, boolean fromScroll) {
        // Ensure cursor is shown when a key is pressed down like long hold on (arrow) keys
        if (mEmulator != null)
            mEmulator.setCursorBlinkState(true);

        if (handleKeyCodeAction(keyCode, keyMod))
            return true;

        int mapped = AndroidKeyMap.keyForCode(keyCode);
        if (mapped != AndroidKeyMap.UNKNOWN && mTermSession != null) {
            boolean isSpace = keyCode == KeyEvent.KEYCODE_SPACE;
            byte[] text = isSpace && (keyMod & KeyHandler.KEYMOD_CTRL) == 0 ? new byte[]{' '} : null;
            int unshifted = isSpace ? ' ' : 0;
            byte[] encoded = mTermSession.encodeKey(mapped, GhosttyKey.ACTION_PRESS,
                AndroidKeyMap.modsFromKeyHandler(keyMod), 0, text, unshifted, false);
            if (encoded != null) {
                if (encoded.length > 0 && !fromScroll) scrollToBottom();
                writeEncoded(encoded);
                return true;
            }
            if (mEmulator != null && mEmulator.isKeyboardProtocolActive()) return true;
        }
        if (mEmulator != null && mEmulator.isKeyboardProtocolActive()) return false;

        TerminalEmulator term = mTermSession.getEmulator();
        String code = KeyHandler.getCode(keyCode, keyMod, term.isCursorKeysApplicationMode(), term.isKeypadApplicationMode());
        if (code == null) {
            if (keyCode == KeyEvent.KEYCODE_SPACE) {
                if (!fromScroll) scrollToBottom();
                mTermSession.writeCodePoint((keyMod & KeyHandler.KEYMOD_ALT) != 0, ' ');
                return true;
            }
            return false;
        }
        if (!fromScroll) scrollToBottom();
        mTermSession.write(code);
        return true;
    }

    public boolean handleKeyCodeAction(int keyCode, int keyMod) {
        boolean shiftDown = (keyMod & KeyHandler.KEYMOD_SHIFT) != 0;

        switch (keyCode) {
            case KeyEvent.KEYCODE_PAGE_UP:
            case KeyEvent.KEYCODE_PAGE_DOWN:
                // shift+page_up and shift+page_down should scroll scrollback history instead of
                // scrolling command history or changing pages
                if (shiftDown) {
                    long time = SystemClock.uptimeMillis();
                    MotionEvent motionEvent = MotionEvent.obtain(time, time, MotionEvent.ACTION_DOWN, 0, 0, 0);
                    doScroll(motionEvent, keyCode == KeyEvent.KEYCODE_PAGE_UP ? -mEmulator.mRows : mEmulator.mRows);
                    motionEvent.recycle();
                    return true;
                }
        }

       return false;
    }

    /**
     * Called when a key is released in the view.
     *
     * @param keyCode The keycode of the key which was released.
     * @param event   A {@link KeyEvent} describing the event.
     * @return Whether the event was handled.
     */
    @Override
    public boolean onKeyUp(int keyCode, KeyEvent event) {
        if (TERMINAL_VIEW_KEY_LOGGING_ENABLED)
            mClient.logInfo(LOG_TAG, "onKeyUp(keyCode=" + keyCode + ", event=" + event + ")");

        // Do not return for KEYCODE_BACK and send it to the client since user may be trying
        // to exit the activity.
        if (mEmulator == null && keyCode != KeyEvent.KEYCODE_BACK) return true;

        if (mClient.onKeyUp(keyCode, event)) {
            invalidate();
            return true;
        } else if (event.isSystem()) {
            // Let system key events through.
            return super.onKeyUp(keyCode, event);
        }

        // Only release a press that this view actually encoded on this emulator. IME/virtual input
        // never enters this set, so it cannot synthesize a kitty release stream.
        if (mEncodedPressedEmulator != mEmulator || mEmulator == null || mTermSession == null) {
            clearEncodedPresses();
            mEncodedPressedEmulator = null;
        } else if (mEncodedPressed.get(keyCode, false)) {
            mEncodedPressed.delete(keyCode);
            int encodedKey = mEncodedPressedKeys.get(keyCode, AndroidKeyMap.UNKNOWN);
            int encodedMods = mEncodedPressedMods.get(keyCode, 0);
            int encodedUnshifted = mEncodedPressedUnshifted.get(keyCode, 0);
            mEncodedPressedKeys.delete(keyCode);
            mEncodedPressedMods.delete(keyCode);
            mEncodedPressedUnshifted.delete(keyCode);
            if (encodedKey != AndroidKeyMap.UNKNOWN) {
                byte[] encoded = mTermSession.encodeKey(encodedKey, GhosttyKey.ACTION_RELEASE, encodedMods, 0,
                    null, encodedUnshifted, false);
                if (encoded != null && encoded.length > 0)
                    mTermSession.write(encoded, 0, encoded.length);
            }
        }

        return true;
    }

    /**
     * This is called during layout when the size of this view has changed. If you were just added to the view
     * hierarchy, you're called with the old values of 0.
     */
    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        resetScrollGesture();
        updateSize();
    }

    /** Check if the terminal size in rows and columns should be updated. */
    public void updateSize() {
        int oldTopRow = mTopRow;
        int viewWidth = getWidth();
        int viewHeight = getHeight();
        if (viewWidth == 0 || viewHeight == 0 || mTermSession == null) return;

        // Set to 80 and 24 if you want to enable vttest.
        int newColumns = Math.max(4, (int) (viewWidth / mRenderer.mFontWidth));
        int newRows = Math.max(4, (viewHeight - mRenderer.mFontLineSpacingAndAscent) / mRenderer.mFontLineSpacing);

        if (mEmulator == null || (newColumns != mEmulator.mColumns || newRows != mEmulator.mRows)
                || Math.round(mRenderer.getFontWidth()) != mEmulator.getCellWidthPixels()
                || mRenderer.getFontLineSpacing() != mEmulator.getCellHeightPixels()) {
            boolean emulatorWasNull = (mEmulator == null);
            mTermSession.updateSize(newColumns, newRows, mRenderer.getFontWidth(), mRenderer.getFontLineSpacing());
            mEmulator = mTermSession.getEmulator();
            if(mEmulator==null)return;
            mObservedScreen = mEmulator.getScreen();
            mClient.onEmulatorSet();

            // Update mTerminalCursorBlinkerRunnable inner class mEmulator on session change
            if (mTerminalCursorBlinkerRunnable != null)
                mTerminalCursorBlinkerRunnable.setEmulator(mEmulator);

            if (mEmulator != null && mEmulator.usesNativeViewport()) {
                if (mEmulator.hasPendingViewportRestore()) {
                    int history = mEmulator.getViewportHistoryRows();
                    mTopRow = Math.max(-history, Math.min(0, mEmulator.getViewportTopRow()));
                    mFollowBottom = false;
                } else if (emulatorWasNull) {
                    int history = mEmulator.getViewportHistoryRows();
                    mTopRow = Math.max(-history, Math.min(0, mEmulator.getViewportTopRow()));
                    mFollowBottom = mTopRow == 0;
                } else {
                    mEmulator.setViewportTopRow(oldTopRow);
                    int history = mEmulator.getViewportHistoryRows();
                    mTopRow = Math.max(-history, Math.min(0, mEmulator.getViewportTopRow()));
                }
            } else {
                mTopRow = 0;
            }
            scrollTo(0, 0);
            syncCursorTrail();
            invalidate();
        }
    }

    @Override protected void onFocusChanged(boolean focused, int direction, android.graphics.Rect previous) {
        super.onFocusChanged(focused, direction, previous);
        if (mEmulator != null && !mEmulator.isEmulatorDisposed()) mEmulator.sendFocusEvent(focused);
    }

    @Override
    public void onWindowFocusChanged(boolean hasWindowFocus) {
        super.onWindowFocusChanged(hasWindowFocus);
        if (!hasWindowFocus) {
            releaseHdrNow();
        } else if (!mHdrSuppressed && mEmulator != null && !mEmulator.isEmulatorDisposed() && isShown()) {
            invalidate();
        }
    }

    @Override
    protected void onDraw(Canvas canvas) {
        boolean hwCanvas = canvas.isHardwareAccelerated();
        if (mEmulator == null || mEmulator.isEmulatorDisposed() || mRenderer == null) {
            canvas.drawColor(0XFF000000);
            if (hwCanvas && mCursorTrailView != null) mCursorTrailView.resetTrail(false);
            if (hwCanvas || !isHardwareAccelerated()) scheduleHdr(0);
        } else {
            int[] sel = mDefaultSelectors;
            if (mTextSelectionCursorController != null) {
                mTextSelectionCursorController.getSelectors(sel);
            }

            if (hwCanvas && mCursorTrailView != null && mCursorTrailView.isTrailEnabled()) {
                syncCursorTrail(mEmulator.getRawRenderFrame(), true);
            }
            TerminalRenderFrame renderFrame = mEmulator.getRenderFrame();
            if (hwCanvas
                    && mCursorTrailView != null
                    && mCursorTrailView.shouldSuppressStaticCursor()
                    && renderFrame.cursorVisible) {
                renderFrame = renderFrame.withCursorVisible(false);
            }
            mRenderer.render(renderFrame, canvas, mTopRow, sel[0], sel[1], sel[2], sel[3]);
            drawEdgeGlows(canvas);
            if (hwCanvas) {
                trackDotFrameCommit(mRenderer.consumeRenderedDotPass());
                if (mRenderer.isDotFading()) postInvalidateOnAnimation();
                scheduleHdr(isAttachedToWindow() ? hdrPeak(renderFrame) : 0);
            } else if (!isHardwareAccelerated()) {
                scheduleHdr(0);
            }

            renderTextSelection();
        }
    }

    private void drawEdgeGlows(Canvas canvas) {
        int w = getWidth(), h = getHeight();
        if (w <= 0 || h <= 0) return;
        boolean needsInvalidate = false;
        if (!mTopGlow.isFinished()) {
            int restore = canvas.save();
            mTopGlow.setSize(w, h);
            if (mTopGlow.draw(canvas)) needsInvalidate = true;
            canvas.restoreToCount(restore);
        }
        if (!mBottomGlow.isFinished()) {
            int restore = canvas.save();
            canvas.translate(-w, h);
            canvas.rotate(180f, w, 0f);
            mBottomGlow.setSize(w, h);
            if (mBottomGlow.draw(canvas)) needsInvalidate = true;
            canvas.restoreToCount(restore);
        }
        if (needsInvalidate) postInvalidateOnAnimation();
    }

    public TerminalSession getCurrentSession() {
        return mTermSession;
    }

    private CharSequence getText() {
        if (mEmulator == null || mEmulator.isEmulatorDisposed()) return "";
        if (mEmulator.usesNativeViewport()) return mEmulator.getViewportText(mTopRow);
        return mEmulator.getScreen().getSelectedText(0, mTopRow, mEmulator.mColumns, mTopRow + mEmulator.mRows);
    }

    public int getCursorX(float x) {
        return (int) (x / mRenderer.mFontWidth);
    }

    public int getCursorY(float y) {
        return (int) (((y - 40) / mRenderer.mFontLineSpacing) + mTopRow);
    }

    public int getPointX(int cx) {
        if (cx > mEmulator.mColumns) {
            cx = mEmulator.mColumns;
        }
        return Math.round(cx * mRenderer.mFontWidth);
    }

    public int getPointY(int cy) {
        return Math.round((cy - mTopRow) * mRenderer.mFontLineSpacing);
    }

    public int getTopRow() {
        return mTopRow;
    }

    public void scrollToBottom() {
        if (mEmulator != null) mEmulator.onUserInteraction();
        resetScrollGesture();
        if (mEmulator != null && mEmulator.usesNativeViewport()) {
            mEmulator.scrollViewportBottom();
            mTopRow = Math.max(-mEmulator.getViewportHistoryRows(), Math.min(0, mEmulator.getViewportTopRow()));
            mFollowBottom = true;
            mScrollRemainder = 0;
            if (mTermSession != null) mTermSession.notifyViewportScroll(mTopRow);
            syncCursorTrail();
            invalidate();
            if (mCursorTrailView != null && mCursorTrailView.isTrailEnabled()) mCursorTrailView.invalidate();
            return;
        }
        if (mTopRow == 0) { mFollowBottom = true; return; }
        mTopRow = 0;
        mFollowBottom = true;
        mScrollRemainder = 0;
        if (mTermSession != null) mTermSession.notifyViewportScroll(0);
        syncCursorTrail();
        invalidate();
        if (mCursorTrailView != null && mCursorTrailView.isTrailEnabled()) mCursorTrailView.invalidate();
    }

    public void setTopRow(int mTopRow) {
        resetScrollGesture();
        if (mEmulator != null && mEmulator.usesNativeViewport()) {
            mEmulator.setViewportTopRow(mTopRow);
            int history = mEmulator.getViewportHistoryRows();
            this.mTopRow = Math.max(-history, Math.min(0, mEmulator.getViewportTopRow()));
            mFollowBottom = this.mTopRow == 0;
        } else {
            this.mTopRow = mTopRow;
            mFollowBottom = mTopRow == 0;
        }
        if (mTermSession != null) mTermSession.notifyViewportScroll(this.mTopRow);
    }



    /**
     * Define functions required for AutoFill API
     */
    @RequiresApi(api = Build.VERSION_CODES.O)
    @Override
    public void autofill(AutofillValue value) {
        if (value.isText()) {
            mTermSession.write(value.getTextValue().toString());
        }

        resetAutoFill();
    }

    @RequiresApi(api = Build.VERSION_CODES.O)
    @Override
    public int getAutofillType() {
        return mAutoFillType;
    }

    @RequiresApi(api = Build.VERSION_CODES.O)
    @Override
    public String[] getAutofillHints() {
        return mAutoFillHints;
    }

    @RequiresApi(api = Build.VERSION_CODES.O)
    @Override
    public AutofillValue getAutofillValue() {
        return AutofillValue.forText("");
    }

    @RequiresApi(api = Build.VERSION_CODES.O)
    @Override
    public int getImportantForAutofill() {
        return mAutoFillImportance;
    }

    @RequiresApi(api = Build.VERSION_CODES.O)
    private synchronized void resetAutoFill() {
        // Restore none type so that AutoFill UI isn't shown anymore.
        mAutoFillType = AUTOFILL_TYPE_NONE;
        mAutoFillImportance = IMPORTANT_FOR_AUTOFILL_NO;
        mAutoFillHints = new String[0];
    }

    public AutofillManager getAutoFillManagerService() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return null;

        try {
            Context context = getContext();
            if (context == null) return null;
            return context.getSystemService(AutofillManager.class);
        } catch (Exception e) {
            mClient.logStackTraceWithMessage(LOG_TAG, "Failed to get AutofillManager service", e);
            return null;
        }
    }

    public boolean isAutoFillEnabled() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return false;

        try {
            AutofillManager autofillManager = getAutoFillManagerService();
            return autofillManager != null && autofillManager.isEnabled();
        } catch (Exception e) {
            mClient.logStackTraceWithMessage(LOG_TAG, "Failed to check if Autofill is enabled", e);
            return false;
        }
    }

    public synchronized void requestAutoFillUsername() {
        requestAutoFill(
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.O ? new String[]{View.AUTOFILL_HINT_USERNAME} :
                null);
    }

    public synchronized void requestAutoFillPassword() {
        requestAutoFill(
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.O ? new String[]{View.AUTOFILL_HINT_PASSWORD} :
            null);
    }

    public synchronized void requestAutoFill(String[] autoFillHints) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return;
        if (autoFillHints == null || autoFillHints.length < 1) return;

        try {
            AutofillManager autofillManager = getAutoFillManagerService();
            if (autofillManager != null && autofillManager.isEnabled()) {
                // Update type that will be returned by `getAutofillType()` so that AutoFill UI is shown.
                mAutoFillType = AUTOFILL_TYPE_TEXT;
                // Update importance that will be returned by `getImportantForAutofill()` so that
                // AutoFill considers the view as important.
                mAutoFillImportance = IMPORTANT_FOR_AUTOFILL_YES;
                // Update hints that will be returned by `getAutofillHints()` for which to show AutoFill UI.
                mAutoFillHints = autoFillHints;
                autofillManager.requestAutofill(this);
            }
        } catch (Exception e) {
            mClient.logStackTraceWithMessage(LOG_TAG, "Failed to request Autofill", e);
        }
    }

    public synchronized void cancelRequestAutoFill() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return;
        if (mAutoFillType == AUTOFILL_TYPE_NONE) return;

        try {
            AutofillManager autofillManager = getAutoFillManagerService();
            if (autofillManager != null && autofillManager.isEnabled()) {
                resetAutoFill();
                autofillManager.cancel();
            }
        } catch (Exception e) {
            mClient.logStackTraceWithMessage(LOG_TAG, "Failed to cancel Autofill request", e);
        }
    }





    /**
     * Set terminal cursor blinker rate. It must be between {@link #TERMINAL_CURSOR_BLINK_RATE_MIN}
     * and {@link #TERMINAL_CURSOR_BLINK_RATE_MAX}, otherwise it will be disabled.
     *
     * The {@link #setTerminalCursorBlinkerState(boolean, boolean)} must be called after this
     * for changes to take effect if not disabling.
     *
     * @param blinkRate The value to set.
     * @return Returns {@code true} if setting blinker rate was successfully set, otherwise [@code false}.
     */
    public synchronized boolean setTerminalCursorBlinkerRate(int blinkRate) {
        boolean result;

        // If cursor blinking rate is not valid
        if (blinkRate != 0 && (blinkRate < TERMINAL_CURSOR_BLINK_RATE_MIN || blinkRate > TERMINAL_CURSOR_BLINK_RATE_MAX)) {
            mClient.logError(LOG_TAG, "The cursor blink rate must be in between " + TERMINAL_CURSOR_BLINK_RATE_MIN + "-" + TERMINAL_CURSOR_BLINK_RATE_MAX + ": " + blinkRate);
            mTerminalCursorBlinkerRate = 0;
            result = false;
        } else {
            mClient.logVerbose(LOG_TAG, "Setting cursor blinker rate to " + blinkRate);
            mTerminalCursorBlinkerRate = blinkRate;
            result = true;
        }

        if (mTerminalCursorBlinkerRate == 0) {
            mClient.logVerbose(LOG_TAG, "Cursor blinker disabled");
            stopTerminalCursorBlinker();
        }

        return result;
    }

    /**
     * Sets whether cursor blinker should be started or stopped. Cursor blinker will only be
     * started if {@link #mTerminalCursorBlinkerRate} does not equal 0 and is between
     * {@link #TERMINAL_CURSOR_BLINK_RATE_MIN} and {@link #TERMINAL_CURSOR_BLINK_RATE_MAX}.
     *
     * This should be called when the view holding this activity is resumed or stopped so that
     * cursor blinker does not run when activity is not visible. If you call this on onResume()
     * to start cursor blinking, then ensure that {@link #mEmulator} is set, otherwise wait for the
     * {@link TerminalViewClient#onEmulatorSet()} event after calling {@link #attachSession(TerminalSession)}
     * for the first session added in the activity since blinking will not start if {@link #mEmulator}
     * is not set, like if activity is started again after exiting it with double back press. Do not
     * call this directly after {@link #attachSession(TerminalSession)} since {@link #updateSize()}
     * may return without setting {@link #mEmulator} since width/height may be 0. Its called again in
     * {@link #onSizeChanged(int, int, int, int)}. Calling on onResume() if emulator is already set
     * is necessary, since onEmulatorSet() may not be called after activity is started after device
     * display timeout with double tap and not power button.
     *
     * It should also be called on the
     * {@link com.termux.terminal.TerminalSessionClient#onTerminalCursorStateChange(boolean)}
     * callback when cursor is enabled or disabled so that blinker is disabled if cursor is not
     * to be shown. It should also be checked if activity is visible if blinker is to be started
     * before calling this.
     *
     * It should also be called after terminal is reset with {@link TerminalSession#reset()} in case
     * cursor blinker was disabled before reset due to call to
     * {@link com.termux.terminal.TerminalSessionClient#onTerminalCursorStateChange(boolean)}.
     *
     * How cursor blinker starting works is by registering a {@link Runnable} with the looper of
     * the main thread of the app which when run, toggles the cursor blinking state and re-registers
     * itself to be called with the delay set by {@link #mTerminalCursorBlinkerRate}. When cursor
     * blinking needs to be disabled, we just cancel any callbacks registered. We don't run our own
     * "thread" and let the thread for the main looper do the work for us, whose usage is also
     * required to update the UI, since it also handles other calls to update the UI as well based
     * on a queue.
     *
     * Note that when moving cursor in text editors like nano, the cursor state is quickly
     * toggled `-> off -> on`, which would call this very quickly sequentially. So that if cursor
     * is moved 2 or more times quickly, like long hold on arrow keys, it would trigger
     * `-> off -> on -> off -> on -> ...`, and the "on" callback at index 2 is automatically
     * cancelled by next "off" callback at index 3 before getting a chance to be run. For this case
     * we log only if {@link #TERMINAL_VIEW_KEY_LOGGING_ENABLED} is enabled, otherwise would clutter
     * the log. We don't start the blinking with a delay to immediately show cursor in case it was
     * previously not visible.
     *
     * @param start If cursor blinker should be started or stopped.
     * @param startOnlyIfCursorEnabled If set to {@code true}, then it will also be checked if the
     *                                 cursor is even enabled by {@link TerminalEmulator} before
     *                                 starting the cursor blinker.
     */
    public synchronized void setTerminalCursorBlinkerState(boolean start, boolean startOnlyIfCursorEnabled) {
        // Stop any existing cursor blinker callbacks
        stopTerminalCursorBlinker();

        if (mEmulator == null) return;

        mEmulator.setCursorBlinkingEnabled(false);

        if (start) {
            // If cursor blinker is not enabled or is not valid
            if (mTerminalCursorBlinkerRate < TERMINAL_CURSOR_BLINK_RATE_MIN || mTerminalCursorBlinkerRate > TERMINAL_CURSOR_BLINK_RATE_MAX)
                return;
            // If cursor blinder is to be started only if cursor is enabled
            else if (startOnlyIfCursorEnabled && ! mEmulator.isCursorEnabled()) {
                if (TERMINAL_VIEW_KEY_LOGGING_ENABLED)
                    mClient.logVerbose(LOG_TAG, "Ignoring call to start cursor blinker since cursor is not enabled");
                return;
            }

            // Start cursor blinker runnable
            if (TERMINAL_VIEW_KEY_LOGGING_ENABLED)
                mClient.logVerbose(LOG_TAG, "Starting cursor blinker with the blink rate " + mTerminalCursorBlinkerRate);
            if (mTerminalCursorBlinkerHandler == null)
                mTerminalCursorBlinkerHandler = new Handler(Looper.getMainLooper());
            mTerminalCursorBlinkerRunnable = new TerminalCursorBlinkerRunnable(mEmulator, mTerminalCursorBlinkerRate);
            mEmulator.setCursorBlinkingEnabled(true);
            mTerminalCursorBlinkerRunnable.run();
        }
    }

    /**
     * Cancel the terminal cursor blinker callbacks
     */
    private void stopTerminalCursorBlinker() {
        if (mTerminalCursorBlinkerHandler != null && mTerminalCursorBlinkerRunnable != null) {
            if (TERMINAL_VIEW_KEY_LOGGING_ENABLED)
                mClient.logVerbose(LOG_TAG, "Stopping cursor blinker");
            mTerminalCursorBlinkerHandler.removeCallbacks(mTerminalCursorBlinkerRunnable);
        }
    }

    private class TerminalCursorBlinkerRunnable implements Runnable {

        private TerminalEmulator mEmulator;
        private final int mBlinkRate;

        // Initialize with false so that initial blink state is visible after toggling
        boolean mCursorVisible = false;

        public TerminalCursorBlinkerRunnable(TerminalEmulator emulator, int blinkRate) {
            mEmulator = emulator;
            mBlinkRate = blinkRate;
        }

        public void setEmulator(TerminalEmulator emulator) {
            mEmulator = emulator;
        }

        public void run() {
            try {
                if (mEmulator != null) {
                    // Toggle the blink state and then invalidate() the view so
                    // that onDraw() is called, which then calls TerminalRenderer.render()
                    // which checks with TerminalEmulator.shouldCursorBeVisible() to decide whether
                    // to draw the cursor or not
                    mCursorVisible = !mCursorVisible;
                    //mClient.logVerbose(LOG_TAG, "Toggling cursor blink state to " + mCursorVisible);
                    mEmulator.setCursorBlinkState(mCursorVisible);
                    invalidate();
                }
            } finally {
                // Recall the Runnable after mBlinkRate milliseconds to toggle the blink state
                mTerminalCursorBlinkerHandler.postDelayed(this, mBlinkRate);
            }
        }
    }



    /**
     * Define functions required for text selection and its handles.
     */
    TextSelectionCursorController getTextSelectionCursorController() {
        if (mTextSelectionCursorController == null) {
            mTextSelectionCursorController = new TextSelectionCursorController(this);

            final ViewTreeObserver observer = getViewTreeObserver();
            if (observer != null) {
                observer.addOnTouchModeChangeListener(mTextSelectionCursorController);
            }
        }

        return mTextSelectionCursorController;
    }

    private void showTextSelectionCursors(MotionEvent event) {
        getTextSelectionCursorController().show(event);
    }

    private boolean hideTextSelectionCursors() {
        return mTextSelectionCursorController != null && mTextSelectionCursorController.hide();
    }

    private void renderTextSelection() {
        if (mTextSelectionCursorController != null)
            mTextSelectionCursorController.render();
    }

    public boolean isSelectingText() {
        if (mTextSelectionCursorController != null) {
            return mTextSelectionCursorController.isActive();
        } else {
            return false;
        }
    }

    /** Get the currently selected text if selecting. */
    public String getSelectedText() {
        if (isSelectingText() && mTextSelectionCursorController != null)
            return mTextSelectionCursorController.getSelectedText();
        else
            return null;
    }

    /** Get the selected text stored before "MORE" button was pressed on the context menu. */
    @Nullable
    public String getStoredSelectedText() {
        return mTextSelectionCursorController != null ? mTextSelectionCursorController.getStoredSelectedText() : null;
    }

    /** Unset the selected text stored before "MORE" button was pressed on the context menu. */
    public void unsetStoredSelectedText() {
        if (mTextSelectionCursorController != null) mTextSelectionCursorController.unsetStoredSelectedText();
    }

    private ActionMode getTextSelectionActionMode() {
        if (mTextSelectionCursorController != null) {
            return mTextSelectionCursorController.getActionMode();
        } else {
            return null;
        }
    }

    public void startTextSelectionMode(MotionEvent event) {
        resetScrollGesture();
        if (!requestFocus()) {
            return;
        }

        showTextSelectionCursors(event);
        mClient.copyModeChanged(isSelectingText());

        invalidate();
    }

    public void stopTextSelectionMode() {
        if (hideTextSelectionCursors()) {
            if (mClient != null) mClient.copyModeChanged(isSelectingText());
            invalidate();
        }
    }

    private void decrementYTextSelectionCursors(int decrement) {
        if (mTextSelectionCursorController != null) {
            mTextSelectionCursorController.decrementYTextSelectionCursors(decrement);
        }
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        if (mRenderer != null) mRenderer.clearRowCache();

        if (mTextSelectionCursorController != null) {
            getViewTreeObserver().addOnTouchModeChangeListener(mTextSelectionCursorController);
        }
    }

    @Override
    protected void onWindowVisibilityChanged(int visibility) {
        super.onWindowVisibilityChanged(visibility);
        if (mEmulator != null) mEmulator.setRenderingActive(visibility == VISIBLE);
        if (visibility != VISIBLE) {
            clearDotCommitTokens();
            cancelActiveRawTouches(isRawTouchActive());
            releaseHdrNow();
            resetScrollGesture();
            stopTerminalCursorBlinker();
            removeCallbacks(mUpdateAccessibilityText);
            mAccessibilityUpdatePending = false;
        }
        if (mRenderer != null) mRenderer.clearRowCache();
    }

    @Override
    protected void onVisibilityChanged(View changedView, int visibility) {
        super.onVisibilityChanged(changedView, visibility);
        if (visibility != VISIBLE) {
            clearDotCommitTokens();
            cancelActiveRawTouches(isRawTouchActive());
            releaseHdrNow();
            resetScrollGesture();
            if (mRenderer != null) mRenderer.clearRowCache();
        }
    }

    @Override
    protected void onDetachedFromWindow() {
        clearDotCommitTokens();
        cancelActiveRawTouches(isRawTouchActive());
        if (mEmulator != null) mEmulator.setRenderingActive(false);
        resetScrollGesture();
        stopTerminalCursorBlinker();
        releaseHdrNow();
        super.onDetachedFromWindow();
        if (mRenderer != null) mRenderer.clearRowCache();
        removeCallbacks(mUpdateAccessibilityText);
        mAccessibilityUpdatePending = false;

        if (mTextSelectionCursorController != null) {
            stopTextSelectionMode();

            getViewTreeObserver().removeOnTouchModeChangeListener(mTextSelectionCursorController);
            mTextSelectionCursorController.onDetached();
        }
    }



    /**
     * Define functions required for long hold toolbar.
     */
    private final Runnable mShowFloatingToolbar = new Runnable() {
        @RequiresApi(api = Build.VERSION_CODES.M)
        @Override
        public void run() {
            if (getTextSelectionActionMode() != null) {
                getTextSelectionActionMode().hide(0);  // hide off.
            }
        }
    };

    @RequiresApi(api = Build.VERSION_CODES.M)
    private void showFloatingToolbar() {
        if (getTextSelectionActionMode() != null) {
            int delay = ViewConfiguration.getDoubleTapTimeout();
            postDelayed(mShowFloatingToolbar, delay);
        }
    }

    @RequiresApi(api = Build.VERSION_CODES.M)
    void hideFloatingToolbar() {
        if (getTextSelectionActionMode() != null) {
            removeCallbacks(mShowFloatingToolbar);
            getTextSelectionActionMode().hide(-1);
        }
    }

    public void updateFloatingToolbarVisibility(MotionEvent event) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && getTextSelectionActionMode() != null) {
            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_MOVE:
                    hideFloatingToolbar();
                    break;
                case MotionEvent.ACTION_UP:  // fall through
                case MotionEvent.ACTION_CANCEL:
                    showFloatingToolbar();
            }
        }
    }

}
