package io.github.modao7067.luma.shared.keys;

import android.annotation.SuppressLint;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Rect;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.InsetDrawable;
import android.graphics.drawable.RippleDrawable;
import android.graphics.drawable.StateListDrawable;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.GridLayout;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import com.termux.view.LumaHapticsPrefs;

final class ArrowPad {
    interface Sender {
        void send(View view, VirtualKeyButton key);
    }

    private static final String PREFS_NAME = "luma_virtual_keys";
    private static final String PREF_CUSTOM = "arrow_pad_custom";
    private static final String PREF_DX_DP = "arrow_pad_dx_dp";
    private static final String PREF_DY_DP = "arrow_pad_dy_dp";

    private static final String LAYOUT =
        "[[{macro:'CTRL e CTRL u',display:'clear'},'UP','BKSP'],['LEFT','SPACE','RIGHT'],['DOWN','ENTER']]";
    private static final int[][] POSITIONS = {{0, 0}, {0, 1}, {0, 2}, {1, 0}, {1, 1}, {1, 2}, {2, 1}, {2, 2}};
    private static final int[] ICONS = {KeyIcons.CLEAR, KeyIcons.UP, KeyIcons.BACKSPACE, KeyIcons.LEFT,
        KeyIcons.SPACE, KeyIcons.RIGHT, KeyIcons.DOWN, KeyIcons.ENTER};
    private static final boolean[] ACTIONS = {true, false, true, false, true, false, false, true};
    private static final boolean[] REPEATS = {false, true, true, true, true, true, true, false};

    private final VirtualKeysView bar;
    private final Sender sender;
    private final Runnable onStateChanged;
    private final int repeatTimeout;
    private final int repeatDelay;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Rect tmpRect = new Rect();
    private final Rect barRect = new Rect();

    private FrameLayout attachedHost;
    private LinearLayout panel;
    private VirtualKeyButton[] keys;
    private int iconColor = 0xfff0efec;
    private int activeColor = 0xff6da7ec;
    private int panelWidth;
    private int panelHeight;
    private boolean open;
    private boolean suppressed;

    void setOverlaysSuppressed(boolean value) {
        if (suppressed == value) return;
        suppressed = value;
        if (value) stopRepeat();
        if (panel != null && open) {
            panel.setVisibility(value ? View.GONE : View.VISIBLE);
            if (!value) {
                panel.bringToFront();
                panel.post(this::updatePosition);
            }
        }
        if (onStateChanged != null) onStateChanged.run();
    }
    private Runnable repeating;
    private boolean customOffset;
    private float offsetXDp;
    private float offsetYDp;

    private final View.OnLayoutChangeListener layoutFollower = (v, l, t, r, b, ol, ot, or, ob) -> {
        if (isShowing()) updatePosition();
    };

    ArrowPad(VirtualKeysView bar, Sender sender, Runnable onStateChanged, int repeatTimeout, int repeatDelay) {
        this.bar = bar;
        this.sender = sender;
        this.onStateChanged = onStateChanged;
        this.repeatTimeout = repeatTimeout;
        this.repeatDelay = repeatDelay;
        SharedPreferences prefs = bar.getContext().getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        this.customOffset = prefs.getBoolean(PREF_CUSTOM, false);
        this.offsetXDp = prefs.getFloat(PREF_DX_DP, 0f);
        this.offsetYDp = prefs.getFloat(PREF_DY_DP, 0f);
    }

    void setColors(int normalIconColor, int accentColor) {
        iconColor = normalIconColor;
        activeColor = accentColor;
    }

    boolean isShowing() {
        return !suppressed && open && panel != null && panel.getVisibility() == View.VISIBLE;
    }

    void toggle(FrameLayout host, View anchorButton) {
        if (suppressed) return;
        if (isShowing()) {
            dismiss();
        } else {
            show(host, anchorButton);
        }
    }

    void stopRepeat() {
        if (repeating != null) {
            handler.removeCallbacks(repeating);
            repeating = null;
        }
    }

    boolean dismiss() {
        stopRepeat();
        boolean wasOpen = open;
        open = false;
        if (panel != null) {
            panel.setVisibility(View.GONE);
        }
        if (wasOpen && onStateChanged != null) {
            onStateChanged.run();
        }
        return wasOpen;
    }

    void destroy() {
        dismiss();
        detachFromHost();
        panel = null;
    }

    private void detachFromHost() {
        bar.removeOnLayoutChangeListener(layoutFollower);
        if (attachedHost != null) {
            attachedHost.removeOnLayoutChangeListener(layoutFollower);
            if (panel != null && panel.getParent() == attachedHost) {
                attachedHost.removeView(panel);
            }
            attachedHost = null;
        }
    }

    private View anchorTarget;

    private void show(FrameLayout host, View anchorButton) {
        if (suppressed) return;
        if (host == null) return;
        anchorTarget = anchorButton != null ? anchorButton : bar;
        ensurePanel(host.getContext());
        if (panel == null) return;
        if (attachedHost != host) {
            detachFromHost();
            attachedHost = host;
            host.addView(panel, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP | Gravity.START));
            host.addOnLayoutChangeListener(layoutFollower);
            bar.addOnLayoutChangeListener(layoutFollower);
        } else {
            panel.bringToFront();
        }
        open = true;
        panel.setVisibility(View.VISIBLE);
        updatePosition();
        if (onStateChanged != null) {
            onStateChanged.run();
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private void ensurePanel(Context context) {
        if (panel != null) return;
        if (keys == null) {
            try {
                VirtualKeyButton[][] matrix = new VirtualKeysInfo(LAYOUT, "arrows-only", VirtualKeysConstants.CONTROL_CHARS_ALIASES).getMatrix();
                keys = new VirtualKeyButton[]{matrix[0][0], matrix[0][1], matrix[0][2], matrix[1][0], matrix[1][1], matrix[1][2], matrix[2][0], matrix[2][1]};
            } catch (org.json.JSONException e) {
                return;
            }
        }
        float density = context.getResources().getDisplayMetrics().density;
        int strokePx = Math.max(1, Math.round(0.7f * density));
        int cell = Math.round(42f * density);
        int halfGap = Math.max(1, Math.round(1.75f * density));
        int padH = Math.round(4f * density);
        int padTop = Math.round(2f * density);
        int padBottom = Math.round(4f * density);
        int handleH = Math.round(14f * density);

        LinearLayout root = new LinearLayout(context);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setGravity(Gravity.CENTER_HORIZONTAL);
        root.setPadding(padH, padTop, padH, padBottom);
        root.setElevation(8f * density);
        GradientDrawable frameBg = new GradientDrawable();
        frameBg.setShape(GradientDrawable.RECTANGLE);
        frameBg.setCornerRadius(15f * density);
        frameBg.setColor(0x8210100f);
        frameBg.setStroke(strokePx, 0x45ffffff);
        root.setBackground(frameBg);

        int gridWidth = (cell + halfGap * 2) * 3;
        int gridHeight = (cell + halfGap * 2) * 3;

        View handleBar = new View(context);
        int pillW = Math.round(28f * density);
        int pillH = Math.max(2, Math.round(3f * density));
        GradientDrawable pill = new GradientDrawable();
        pill.setShape(GradientDrawable.RECTANGLE);
        pill.setCornerRadius(pillH / 2f);
        pill.setColor(0x78ffffff);
        int insetX = Math.max(0, (gridWidth - pillW) / 2);
        int insetY = Math.max(0, (handleH - pillH) / 2);
        handleBar.setBackground(new InsetDrawable(pill, insetX, insetY, insetX, insetY));
        View.OnTouchListener dragListener = createDragListener(context, density);
        handleBar.setOnTouchListener(dragListener);
        root.addView(handleBar, new LinearLayout.LayoutParams(gridWidth, handleH));

        GridLayout grid = new GridLayout(context);
        grid.setRowCount(3);
        grid.setColumnCount(3);

        ColorStateList keyTint = new ColorStateList(
            new int[][]{{android.R.attr.state_pressed}, new int[0]},
            new int[]{activeColor, iconColor}
        );

        for (int i = 0; i < keys.length; i++) {
            final VirtualKeyButton keyInfo = keys[i];
            final boolean repeats = REPEATS[i];
            ImageButton btn = new ImageButton(context);
            btn.setScaleType(ImageView.ScaleType.CENTER);
            btn.setPadding(0, 0, 0, 0);
            btn.setFocusable(false);
            btn.setFocusableInTouchMode(false);
            btn.setBackground(createGhostKeyDrawable(ACTIONS[i], density, strokePx));
            btn.setImageDrawable(new KeyIcons(ICONS[i], 0.76f * density, density, keyTint, true));
            btn.setContentDescription(keyInfo.getDisplay());
            btn.setOnTouchListener((v, ev) -> {
                switch (ev.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        v.drawableHotspotChanged(ev.getX(), ev.getY());
                        v.setPressed(true);
                        try { LumaHapticsPrefs.performIfEnabled(v, HapticFeedbackConstants.KEYBOARD_TAP); } catch (Exception ignored) {}
                        sender.send(v, keyInfo);
                        stopRepeat();
                        if (repeats) {
                            repeating = new Runnable() {
                                @Override
                                public void run() {
                                    if (!v.isAttachedToWindow() || !isShowing()) return;
                                    sender.send(v, keyInfo);
                                    handler.postDelayed(this, repeatDelay);
                                }
                            };
                            handler.postDelayed(repeating, repeatTimeout);
                        }
                        return true;
                    case MotionEvent.ACTION_UP:
                    case MotionEvent.ACTION_CANCEL:
                        v.setPressed(false);
                        stopRepeat();
                        return true;
                    default:
                        return true;
                }
            });
            GridLayout.LayoutParams lp = new GridLayout.LayoutParams(
                GridLayout.spec(POSITIONS[i][0]),
                GridLayout.spec(POSITIONS[i][1])
            );
            lp.width = cell;
            lp.height = cell;
            lp.setMargins(halfGap, halfGap, halfGap, halfGap);
            grid.addView(btn, lp);
        }

        View cornerDrag = new View(context);
        cornerDrag.setOnTouchListener(dragListener);
        GridLayout.LayoutParams cornerLp = new GridLayout.LayoutParams(GridLayout.spec(2), GridLayout.spec(0));
        cornerLp.width = cell;
        cornerLp.height = cell;
        cornerLp.setMargins(halfGap, halfGap, halfGap, halfGap);
        grid.addView(cornerDrag, cornerLp);

        root.addView(grid, new LinearLayout.LayoutParams(gridWidth, gridHeight));
        panelWidth = gridWidth + padH * 2;
        panelHeight = handleH + gridHeight + padTop + padBottom;
        panel = root;
    }

    private static Drawable createGhostKeyDrawable(boolean actionKey, float density, int strokePx) {
        float radius = 11.5f * density;
        GradientDrawable pressed = new GradientDrawable();
        pressed.setShape(GradientDrawable.RECTANGLE);
        pressed.setCornerRadius(radius);
        pressed.setColor(0x666da7ec);
        pressed.setStroke(strokePx, 0x996da7ec);

        GradientDrawable idle = new GradientDrawable();
        idle.setShape(GradientDrawable.RECTANGLE);
        idle.setCornerRadius(radius);
        idle.setColor(actionKey ? 0x2b1c1c1b : 0x42282826);
        idle.setStroke(strokePx, actionKey ? 0x3dffffff : 0x4affffff);

        StateListDrawable states = new StateListDrawable();
        states.addState(new int[]{android.R.attr.state_pressed}, pressed);
        states.addState(new int[0], idle);

        GradientDrawable mask = new GradientDrawable();
        mask.setShape(GradientDrawable.RECTANGLE);
        mask.setCornerRadius(radius);
        mask.setColor(Color.WHITE);
        return new RippleDrawable(ColorStateList.valueOf(0x33ffffff), states, mask);
    }

    private View.OnTouchListener createDragListener(Context context, float density) {
        final int slop = ViewConfiguration.get(context).getScaledTouchSlop();
        final int doubleTapMs = ViewConfiguration.getDoubleTapTimeout();
        return new View.OnTouchListener() {
            private float downRawX;
            private float downRawY;
            private float startTx;
            private float startTy;
            private boolean dragging;
            private long lastTapUp;

            @Override
            public boolean onTouch(View v, MotionEvent ev) {
                if (suppressed || panel == null || attachedHost == null) return false;
                switch (ev.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        downRawX = ev.getRawX();
                        downRawY = ev.getRawY();
                        startTx = panel.getTranslationX();
                        startTy = panel.getTranslationY();
                        dragging = false;
                        v.getParent().requestDisallowInterceptTouchEvent(true);
                        return true;
                    case MotionEvent.ACTION_MOVE: {
                        float dx = ev.getRawX() - downRawX;
                        float dy = ev.getRawY() - downRawY;
                        if (!dragging && Math.hypot(dx, dy) > slop * 0.6f) {
                            dragging = true;
                        }
                        if (dragging) {
                            float[] bounds = computeBounds(density);
                            float nx = clamp(startTx + dx, bounds[0], bounds[1]);
                            float ny = clamp(startTy + dy, bounds[2], bounds[3]);
                            panel.setTranslationX(nx);
                            panel.setTranslationY(ny);
                        }
                        return true;
                    }
                    case MotionEvent.ACTION_UP:
                    case MotionEvent.ACTION_CANCEL:
                        if (dragging) {
                            float[] def = computeDefaultAnchor(density);
                            customOffset = true;
                            offsetXDp = (panel.getTranslationX() - def[0]) / density;
                            offsetYDp = (panel.getTranslationY() - def[1]) / density;
                            persistOffset(context);
                        } else if (ev.getActionMasked() == MotionEvent.ACTION_UP) {
                            long now = SystemClock.uptimeMillis();
                            if (now - lastTapUp <= doubleTapMs) {
                                lastTapUp = 0L;
                                customOffset = false;
                                offsetXDp = 0f;
                                offsetYDp = 0f;
                                persistOffset(context);
                                updatePosition();
                                try { LumaHapticsPrefs.performIfEnabled(v, HapticFeedbackConstants.KEYBOARD_TAP); } catch (Exception ignored) {}
                            } else {
                                lastTapUp = now;
                            }
                        }
                        return true;
                    default:
                        return true;
                }
            }
        };
    }

    private void persistOffset(Context context) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(PREF_CUSTOM, customOffset)
            .putFloat(PREF_DX_DP, offsetXDp)
            .putFloat(PREF_DY_DP, offsetYDp)
            .apply();
    }

    private float[] computeBounds(float density) {
        int hostW = attachedHost.getWidth();
        int hostH = attachedHost.getHeight();
        int margin = Math.round(4f * density);
        int minTop = Math.round(34f * density);
        int barTop = hostH - Math.round(50f * density);
        if (bar.isAttachedToWindow() && isDescendant(attachedHost, bar)) {
            barRect.set(0, 0, bar.getWidth(), bar.getHeight());
            attachedHost.offsetDescendantRectToMyCoords(bar, barRect);
            barTop = barRect.top;
            if (bar.getParent() instanceof View) {
                minTop = Math.max(minTop, ((View) bar.getParent()).getPaddingTop() + Math.round(32f * density));
            }
        }
        float minX = margin;
        float maxX = Math.max(minX, hostW - panelWidth - margin);
        float minY = Math.max(margin, minTop);
        float maxY = Math.max(minY, barTop - panelHeight - margin);
        return new float[]{minX, maxX, minY, maxY};
    }

    private float[] computeDefaultAnchor(float density) {
        float[] bounds = computeBounds(density);
        float defX = (attachedHost.getWidth() - panelWidth) / 2f;
        if (anchorTarget != null && anchorTarget.isAttachedToWindow() && isDescendant(attachedHost, anchorTarget)) {
            tmpRect.set(0, 0, anchorTarget.getWidth(), anchorTarget.getHeight());
            attachedHost.offsetDescendantRectToMyCoords(anchorTarget, tmpRect);
            defX = tmpRect.exactCenterX() - panelWidth / 2f;
        }
        float defY = bounds[3];
        return new float[]{clamp(defX, bounds[0], bounds[1]), defY};
    }

    private void updatePosition() {
        if (suppressed || panel == null || attachedHost == null || attachedHost.getWidth() <= 0 || attachedHost.getHeight() <= 0) return;
        float density = panel.getResources().getDisplayMetrics().density;
        float[] bounds = computeBounds(density);
        float[] def = computeDefaultAnchor(density);
        float targetX = customOffset ? def[0] + offsetXDp * density : def[0];
        float targetY = customOffset ? def[1] + offsetYDp * density : def[1];
        panel.setTranslationX(clamp(targetX, bounds[0], bounds[1]));
        panel.setTranslationY(clamp(targetY, bounds[2], bounds[3]));
    }

    private static boolean isDescendant(ViewGroup parent, View child) {
        android.view.ViewParent cur = child.getParent();
        while (cur != null) {
            if (cur == parent) return true;
            cur = cur.getParent();
        }
        return false;
    }

    private static float clamp(float value, float min, float max) {
        return Math.max(min, Math.min(max, value));
    }
}
