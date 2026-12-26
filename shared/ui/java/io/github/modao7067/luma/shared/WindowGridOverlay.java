package io.github.modao7067.luma.shared;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Color;
import android.graphics.Insets;
import android.graphics.Outline;
import android.graphics.RenderEffect;
import android.graphics.Shader;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewOutlineProvider;
import android.view.WindowInsets;
import android.view.animation.DecelerateInterpolator;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import com.termux.terminal.TerminalSession;
import com.termux.view.LumaHapticsPrefs;
import com.termux.view.TerminalLiveThumbnailView;
import com.termux.view.TerminalView;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;

final class WindowGridOverlay extends FrameLayout {
    interface Actions {
        void select(TerminalSession session);
        void create();
        void close(TerminalSession session);
        void rename(TerminalSession session);
        void reconnect(TerminalSession session);
        void retryBackend();
    }

    private final View blurTarget;
    private final Actions actions;
    private final LinearLayout rootCol;
    private final TextView countView;
    private final TextView retryChip;
    private final ScrollView scroll;
    private final LinearLayout gridRows;
    private final IdentityHashMap<TerminalSession, Tile> tiles = new IdentityHashMap<>();
    private final List<TerminalSession> shownSessions = new ArrayList<>();
    private TerminalSession shownCurrent;
    private int shownColumns;
    private static final int BLUR_STEPS = 12;
    private final RenderEffect[] blurSteps = new RenderEffect[BLUR_STEPS + 1];
    private float blurStepsMaxPx;
    private int lastBlurStep;
    private ValueAnimator animator;
    private boolean open;
    private boolean closing;
    private boolean activityActive = true;
    private Runnable onClosed;

    WindowGridOverlay(Context context, View blurTarget, Actions actions) {
        super(context);
        this.blurTarget = blurTarget;
        this.actions = actions;
        setVisibility(View.GONE);
        setAlpha(0f);
        setBackgroundColor(0x720b0b0b);
        setFocusable(true);
        setFocusableInTouchMode(true);
        setDescendantFocusability(FOCUS_AFTER_DESCENDANTS);
        setClickable(true);
        setOnClickListener(v -> hide(null));

        rootCol = new LinearLayout(context);
        rootCol.setOrientation(LinearLayout.VERTICAL);
        addView(rootCol, new LayoutParams(-1, -1));

        scroll = new ScrollView(context);
        scroll.setVerticalScrollBarEnabled(false);
        scroll.setOverScrollMode(View.OVER_SCROLL_NEVER);
        scroll.setVerticalFadingEdgeEnabled(true);
        scroll.setFadingEdgeLength(dp(44));
        scroll.setClipToPadding(true);

        gridRows = new LinearLayout(context);
        gridRows.setOrientation(LinearLayout.VERTICAL);
        gridRows.setPadding(dp(16), dp(18), dp(16), dp(22));
        gridRows.setOnClickListener(v -> hide(null));
        scroll.addView(gridRows, new LayoutParams(-1, -2));
        rootCol.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1f));

        LinearLayout bottomBar = new LinearLayout(context);
        bottomBar.setOrientation(LinearLayout.HORIZONTAL);
        bottomBar.setGravity(Gravity.CENTER_VERTICAL);
        bottomBar.setPadding(dp(16), dp(4), dp(16), dp(8));
        bottomBar.setOnClickListener(v -> {});

        ImageButton newBtn = barIconButton(new ToolbarIcon(ToolbarIcon.Kind.PLUS));
        newBtn.setContentDescription(com.termux.terminal.LumaLang.tr("新建窗口", "New window"));
        newBtn.setOnClickListener(v -> actions.create());
        bottomBar.addView(newBtn);

        LinearLayout centerGroup = new LinearLayout(context);
        centerGroup.setOrientation(LinearLayout.HORIZONTAL);
        centerGroup.setGravity(Gravity.CENTER);

        countView = new TextView(context);
        countView.setTextColor(LumaUi.TEXT_PRIMARY);
        countView.setTextSize(13.5f);
        countView.setTypeface(LumaUi.MEDIUM);
        countView.setGravity(Gravity.CENTER);
        countView.setIncludeFontPadding(false);
        countView.setMinimumWidth(dp(44));
        countView.setPadding(dp(12), 0, dp(12), 0);
        countView.setBackground(keycapSurface(dp(10)));
        countView.setOnClickListener(v -> hide(null));
        centerGroup.addView(countView, new LinearLayout.LayoutParams(-2, dp(39)));

        retryChip = new TextView(context);
        retryChip.setText(com.termux.terminal.LumaLang.tr("未连接 · 重试", "Offline · Retry"));
        retryChip.setTextColor(LumaUi.DANGER);
        retryChip.setTextSize(12f);
        retryChip.setTypeface(LumaUi.MEDIUM);
        retryChip.setGravity(Gravity.CENTER);
        retryChip.setIncludeFontPadding(false);
        retryChip.setPadding(dp(12), 0, dp(12), 0);
        retryChip.setBackground(LumaUi.rippleSurface(LumaUi.DANGER_SURFACE, 0x24ffffff, dp(10), keyStrokePx(), 0x40f87171));
        retryChip.setVisibility(View.GONE);
        retryChip.setOnClickListener(v -> actions.retryBackend());
        LinearLayout.LayoutParams retryLp = new LinearLayout.LayoutParams(-2, dp(39));
        retryLp.leftMargin = dp(8);
        centerGroup.addView(retryChip, retryLp);

        bottomBar.addView(centerGroup, new LinearLayout.LayoutParams(0, dp(42), 1f));

        ImageButton backBtn = barIconButton(new ToolbarIcon(ToolbarIcon.Kind.BACK));
        backBtn.setContentDescription(com.termux.terminal.LumaLang.tr("返回当前窗口", "Back to current window"));
        backBtn.setOnClickListener(v -> hide(null));
        bottomBar.addView(backBtn);

        rootCol.addView(bottomBar, new LinearLayout.LayoutParams(-1, -2));

        setOnApplyWindowInsetsListener((v, insets) -> {
            Insets bars = insets.getInsets(WindowInsets.Type.systemBars());
            rootCol.setPadding(bars.left, bars.top, bars.right, bars.bottom);
            return insets;
        });
    }

    boolean isShowing() { return open && !closing; }

    boolean isActive() { return open; }

    void setOnClosed(Runnable value) { onClosed = value; }

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        if (!open || event.isSystem()) return super.dispatchKeyEvent(event);
        if (event.getKeyCode() == KeyEvent.KEYCODE_BACK) return super.dispatchKeyEvent(event);
        if (event.getKeyCode() == KeyEvent.KEYCODE_ESCAPE) {
            if (event.getAction() == KeyEvent.ACTION_UP) hide(null);
            return true;
        }
        return true;
    }

    void setActivityActive(boolean active) {
        activityActive = active;
        for (Tile tile : tiles.values()) tile.dot.setActivityActive(active && open);
    }

    void show(List<TerminalSession> windows, TerminalSession current, boolean backendConnected) {
        boolean wasOpen = open && !closing;
        open = true;
        closing = false;
        blurTarget.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
        blurTarget.clearFocus();
        setTerminalHdrSuppressed(blurTarget, true);
        setVisibility(View.VISIBLE);
        bringToFront();
        requestFocus();
        update(windows, current, backendConnected);
        if (!wasOpen) {
            gridRows.setScaleX(0.93f);
            gridRows.setScaleY(0.93f);
        }
        animateTo(1f, 210L, null);
    }

    void hide(Runnable after) {
        if (!open || closing) {
            if (after != null) after.run();
            return;
        }
        closing = true;
        animateTo(0f, 175L, () -> {
            open = false;
            closing = false;
            clearBlur();
            blurTarget.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_AUTO);
            setTerminalHdrSuppressed(blurTarget, false);
            gridRows.setScaleX(1f);
            gridRows.setScaleY(1f);
            setVisibility(View.GONE);
            releaseTiles();
            if (after != null) after.run();
            else if (onClosed != null) onClosed.run();
        });
    }

    void dismissImmediate() {
        if (animator != null) { animator.cancel(); animator = null; }
        open = false;
        closing = false;
        clearBlur();
        blurTarget.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_AUTO);
        setTerminalHdrSuppressed(blurTarget, false);
        setAlpha(0f);
        setVisibility(View.GONE);
        releaseTiles();
    }

    @Override
    protected void onDetachedFromWindow() {
        if (animator != null) { animator.cancel(); animator = null; }
        open = false;
        closing = false;
        clearBlur();
        blurTarget.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_AUTO);
        setTerminalHdrSuppressed(blurTarget, false);
        releaseTiles();
        super.onDetachedFromWindow();
    }

    private static void setTerminalHdrSuppressed(View view, boolean suppressed) {
        if (view instanceof TerminalView) {
            TerminalView tv = (TerminalView) view;
            tv.setHdrSuppressed(suppressed);
            if (suppressed) tv.releaseHdrNow();
            return;
        }
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0, n = group.getChildCount(); i < n; i++) {
                setTerminalHdrSuppressed(group.getChildAt(i), suppressed);
            }
        }
    }

    private void clearBlur() {
        lastBlurStep = 0;
        blurTarget.setRenderEffect(null);
    }

    private void applyBlurFraction(float fraction, float maxBlurPx) {
        int step = Math.max(0, Math.min(BLUR_STEPS, Math.round(fraction * BLUR_STEPS)));
        if (step == 0 || !Float.isFinite(maxBlurPx) || maxBlurPx < 0.01f) {
            if (lastBlurStep != 0) clearBlur();
            return;
        }
        if (Math.abs(blurStepsMaxPx - maxBlurPx) > 0.5f) {
            blurStepsMaxPx = maxBlurPx;
            java.util.Arrays.fill(blurSteps, null);
        }
        if (step == lastBlurStep) return;
        lastBlurStep = step;
        RenderEffect effect = blurSteps[step];
        if (effect == null) {
            float r = Math.max(0.01f, (maxBlurPx * step) / BLUR_STEPS);
            effect = RenderEffect.createBlurEffect(r, r, Shader.TileMode.CLAMP);
            blurSteps[step] = effect;
        }
        blurTarget.setRenderEffect(effect);
    }

    void onSessionOutput(TerminalSession session) {
        if (!open) return;
        Tile tile = tiles.get(session);
        if (tile != null) tile.onOutput(session);
    }

    void update(List<TerminalSession> windows, TerminalSession current, boolean backendConnected) {
        if (!open) return;
        countView.setText(String.valueOf(windows.size()));
        retryChip.setVisibility(backendConnected ? View.GONE : View.VISIBLE);
        int cols = columnCount();
        if (!windows.equals(shownSessions) || cols != shownColumns) {
            rebuild(windows, current, cols);
        } else {
            shownCurrent = current;
            for (Tile tile : tiles.values()) tile.refresh(tile.session == current, activityActive);
        }
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        if (open && w != oldw && !shownSessions.isEmpty()) {
            int cols = columnCount();
            if (cols != shownColumns) {
                List<TerminalSession> copy = new ArrayList<>(shownSessions);
                rebuild(copy, shownCurrent, cols);
            }
        }
    }

    private int columnCount() {
        float widthDp = getResources().getDisplayMetrics().widthPixels / getResources().getDisplayMetrics().density;
        return widthDp >= 600f ? 3 : 2;
    }

    private void animateTo(float target, long duration, Runnable end) {
        if (animator != null) animator.cancel();
        float start = getAlpha();
        float maxBlur = dp(22);
        ValueAnimator va = ValueAnimator.ofFloat(start, target);
        va.setDuration(duration);
        va.setInterpolator(new DecelerateInterpolator(1.6f));
        va.addUpdateListener(a -> {
            float f = (float) a.getAnimatedValue();
            setAlpha(f);
            float scale = 0.94f + 0.06f * f;
            gridRows.setScaleX(scale);
            gridRows.setScaleY(scale);
            applyBlurFraction(f, maxBlur);
        });
        if (end != null) {
            va.addListener(new AnimatorListenerAdapter() {
                private boolean canceled;
                @Override public void onAnimationCancel(Animator animation) { canceled = true; }
                @Override public void onAnimationEnd(Animator animation) { if (!canceled) end.run(); }
            });
        }
        animator = va;
        va.start();
    }

    private void rebuild(List<TerminalSession> windows, TerminalSession current, int cols) {
        releaseTiles();
        shownSessions.addAll(windows);
        shownCurrent = current;
        shownColumns = cols;
        int gap = dp(14);
        Tile selectedTile = null;
        for (int i = 0; i < windows.size(); i += cols) {
            LinearLayout row = new LinearLayout(getContext());
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setBaselineAligned(false);
            if (i > 0) {
                LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(-1, -2);
                rowLp.topMargin = dp(16);
                gridRows.addView(row, rowLp);
            } else {
                gridRows.addView(row, new LinearLayout.LayoutParams(-1, -2));
            }
            for (int c = 0; c < cols; c++) {
                int index = i + c;
                LinearLayout.LayoutParams cellLp = new LinearLayout.LayoutParams(0, -2, 1f);
                if (c > 0) cellLp.leftMargin = gap;
                if (index < windows.size()) {
                    TerminalSession session = windows.get(index);
                    Tile tile = new Tile(getContext(), session, session == current);
                    tiles.put(session, tile);
                    row.addView(tile, cellLp);
                    if (session == current) selectedTile = tile;
                } else {
                    View spacer = new View(getContext());
                    spacer.setClickable(false);
                    row.addView(spacer, cellLp);
                }
            }
        }
        if (selectedTile != null) {
            Tile target = selectedTile;
            scroll.post(() -> {
                View row = (View) target.getParent();
                if (row == null) return;
                int top = row.getTop() - dp(12), bottom = row.getBottom() + dp(12);
                int sy = scroll.getScrollY(), sh = scroll.getHeight();
                if (top < sy) scroll.scrollTo(0, Math.max(0, top));
                else if (bottom > sy + sh) scroll.scrollTo(0, bottom - sh);
            });
        }
    }

    private void releaseTiles() {
        for (Tile tile : tiles.values()) tile.release();
        tiles.clear();
        shownSessions.clear();
        gridRows.removeAllViews();
    }

    private int keyStrokePx() {
        return Math.max(1, Math.round(0.7f * getResources().getDisplayMetrics().density));
    }

    private android.graphics.drawable.Drawable keycapSurface(float radiusPx) {
        return LumaUi.rippleSurface(0x1cffffff, 0x2affffff, radiusPx, keyStrokePx(), 0x26ffffff);
    }

    private ImageButton barIconButton(ToolbarIcon icon) {
        ImageButton btn = new ImageButton(getContext());
        btn.setImageDrawable(icon);
        btn.setScaleType(ImageView.ScaleType.FIT_CENTER);
        int padH = dp(11), padV = dp(8.5f);
        btn.setPadding(padH, padV, padH, padV);
        btn.setLayoutParams(new LinearLayout.LayoutParams(dp(44), dp(39)));
        btn.setBackground(keycapSurface(dp(10)));
        return btn;
    }

    private int dp(float value) { return LumaUi.dp(getContext(), value); }

    private final class Tile extends LinearLayout {
        final TerminalSession session;
        final StatusDot dot;
        private final SquareFrame square;
        private final TerminalLiveThumbnailView surface;
        private final TextView endedBadge;
        private final TextView statusPill;
        private final TextView nameView;
        private final float radius;
        private Boolean appliedCurrentStyle;
        private int appliedPillState = -1;

        Tile(Context context, TerminalSession session, boolean isCurrent) {
            super(context);
            this.session = session;
            this.radius = dp(18);
            setOrientation(VERTICAL);
            setGravity(Gravity.CENTER_HORIZONTAL);

            square = new SquareFrame(context);
            square.setOutlineProvider(new ViewOutlineProvider() {
                @Override public void getOutline(View view, Outline outline) {
                    outline.setRoundRect(0, 0, view.getWidth(), view.getHeight(), radius);
                }
            });
            square.setClipToOutline(true);
            square.setBackgroundColor(0xff111111);

            surface = new TerminalLiveThumbnailView(context, session, dp(6));
            square.setThumbnail(surface);
            square.addView(surface, new FrameLayout.LayoutParams(-2, -2, Gravity.TOP | Gravity.START));

            endedBadge = new TextView(context);
            endedBadge.setText(com.termux.terminal.LumaLang.tr("已结束 · 点击重连", "Ended · Tap to reconnect"));
            endedBadge.setTextColor(LumaUi.TEXT_PRIMARY);
            endedBadge.setTextSize(11.5f);
            endedBadge.setTypeface(LumaUi.MEDIUM);
            endedBadge.setGravity(Gravity.CENTER);
            endedBadge.setPadding(dp(10), dp(5), dp(10), dp(5));
            endedBadge.setBackground(LumaUi.roundedRect(0xb81a1a19, dp(10), keyStrokePx(), 0x26ffffff));
            square.addView(endedBadge, new FrameLayout.LayoutParams(-2, -2, Gravity.CENTER));

            statusPill = new TextView(context);
            statusPill.setTextColor(LumaUi.TEXT_PRIMARY);
            statusPill.setTextSize(10.5f);
            statusPill.setTypeface(LumaUi.MEDIUM);
            statusPill.setSingleLine(true);
            statusPill.setIncludeFontPadding(false);
            statusPill.setEllipsize(TextUtils.TruncateAt.END);
            statusPill.setPadding(dp(8), dp(4), dp(8), dp(4));
            statusPill.setVisibility(View.GONE);
            FrameLayout.LayoutParams pillLp = new FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM | Gravity.START);
            pillLp.setMargins(dp(7), 0, dp(7), dp(7));
            square.addView(statusPill, pillLp);

            ImageButton closeBtn = new ImageButton(context);
            closeBtn.setImageDrawable(new ToolbarIcon(ToolbarIcon.Kind.CLOSE));
            closeBtn.setScaleType(ImageView.ScaleType.FIT_CENTER);
            int pad = dp(6.5f);
            closeBtn.setPadding(pad, pad, pad, pad);
            closeBtn.setBackground(LumaUi.rippleSurface(0x7a141413, 0x2affffff, dp(8), keyStrokePx(), 0x26ffffff));
            closeBtn.setContentDescription(com.termux.terminal.LumaLang.tr("关闭窗口", "Close window"));
            closeBtn.setOnClickListener(v -> actions.close(session));
            FrameLayout.LayoutParams closeLp = new FrameLayout.LayoutParams(dp(26), dp(26), Gravity.TOP | Gravity.END);
            closeLp.setMargins(0, dp(7), dp(7), 0);
            square.addView(closeBtn, closeLp);

            View.OnClickListener openClick = v -> {
                if (!session.isRunning()) {
                    hide(() -> actions.reconnect(session));
                } else {
                    hide(() -> actions.select(session));
                }
            };
            View.OnLongClickListener renameLongClick = v -> {
                LumaHapticsPrefs.performIfEnabled(v, HapticFeedbackConstants.LONG_PRESS);
                actions.rename(session);
                return true;
            };
            square.setOnClickListener(openClick);
            square.setOnLongClickListener(renameLongClick);
            addView(square, new LayoutParams(-1, -2));

            nameView = new TextView(context);
            nameView.setTextSize(12.5f);
            nameView.setTypeface(LumaUi.MEDIUM);
            nameView.setSingleLine(true);
            nameView.setIncludeFontPadding(false);
            nameView.setEllipsize(TextUtils.TruncateAt.END);

            dot = new StatusDot(context);
            LinearLayout labelRow = LumaUi.windowNameRow(context, nameView, dot);
            labelRow.setPadding(dp(4), dp(7), dp(4), dp(2));
            labelRow.setOnClickListener(openClick);
            labelRow.setOnLongClickListener(renameLongClick);
            addView(labelRow, new LayoutParams(-2, -2));

            refresh(isCurrent, activityActive);
        }

        void onOutput(TerminalSession target) {
            dot.onOutput(target);
            surface.requestRepaint();
        }

        void refresh(boolean isCurrent, boolean active) {
            boolean running = session.isRunning();
            nameView.setText(TerminalHeader.label(session));
            nameView.setTextColor(isCurrent ? LumaUi.ACCENT : running ? LumaUi.TEXT_PRIMARY : LumaUi.TEXT_MUTED);
            dot.setActivityActive(active && open);
            dot.showSession(session, session.getProgramStatusKind(), session.getProgramStatusMessage());
            endedBadge.setVisibility(running ? View.GONE : View.VISIBLE);
            surface.setAlpha(running ? 1f : 0.48f);
            refreshStatusPill(running);
            if (appliedCurrentStyle == null || appliedCurrentStyle != isCurrent) {
                appliedCurrentStyle = isCurrent;
                int stroke = isCurrent ? dp(1.8f) : keyStrokePx();
                int strokeColor = isCurrent ? LumaUi.ACCENT : 0x26ffffff;
                square.setForeground(LumaUi.rippleSurface(Color.TRANSPARENT, 0x20ffffff, radius, stroke, strokeColor));
            }
            surface.requestRepaint();
        }

        private void refreshStatusPill(boolean running) {
            if (!running) {
                statusPill.setVisibility(View.GONE);
                return;
            }
            int cmd = session.getCommandState();
            int kind = session.getProgramStatusKind();
            int progress = session.getProgramStatusProgress();
            String msg = session.getProgramStatusMessage();
            String text = formatStatusPill(cmd, kind, progress, msg);
            if (text == null) {
                statusPill.setVisibility(View.GONE);
                return;
            }
            statusPill.setText(text);
            statusPill.setVisibility(View.VISIBLE);
            if (appliedPillState != cmd) {
                appliedPillState = cmd;
                int fill = cmd == TerminalSession.COMMAND_BLOCKED ? 0xd9261712
                    : cmd == TerminalSession.COMMAND_FAILED ? 0xd4221313 : 0xc8141413;
                int border = cmd == TerminalSession.COMMAND_BLOCKED ? 0x99d97757
                    : cmd == TerminalSession.COMMAND_SUCCESS ? 0x669fdf91
                    : cmd == TerminalSession.COMMAND_FAILED ? 0x77f87171 : 0x33ffffff;
                int fg = cmd == TerminalSession.COMMAND_BLOCKED ? LumaUi.BRAND_ACTIVE
                    : cmd == TerminalSession.COMMAND_FAILED ? LumaUi.DANGER : LumaUi.TEXT_PRIMARY;
                statusPill.setTextColor(fg);
                statusPill.setBackground(LumaUi.roundedRect(fill, dp(8), keyStrokePx(), border));
            }
        }

        private String formatStatusPill(int cmd, int kind, int progress, String msg) {
            String clean = msg == null ? "" : msg.trim();
            if (cmd == TerminalSession.COMMAND_BLOCKED) {
                String prefix = kind == TerminalSession.STATUS_KIND_PERMISSION
                    ? com.termux.terminal.LumaLang.tr("审批", "Approve")
                    : kind == TerminalSession.STATUS_KIND_QUESTION
                        ? com.termux.terminal.LumaLang.tr("提问", "Question")
                        : kind == TerminalSession.STATUS_KIND_AUTH
                            ? com.termux.terminal.LumaLang.tr("登录", "Auth")
                            : com.termux.terminal.LumaLang.tr("待确认", "Waiting");
                return clean.isEmpty() ? prefix : (prefix + " · " + clean);
            }
            if (cmd == TerminalSession.COMMAND_RUNNING && progress >= 0) {
                String pct = progress + "%";
                return clean.isEmpty() ? pct : (pct + " · " + clean);
            }
            return clean.isEmpty() ? null : clean;
        }

        void release() {
            dot.setActivityActive(false);
            surface.release();
        }
    }

    private static final class SquareFrame extends FrameLayout {
        private TerminalLiveThumbnailView thumbnail;
        SquareFrame(Context context) { super(context); }
        void setThumbnail(TerminalLiveThumbnailView view) { thumbnail = view; }
        @Override protected void onMeasure(int widthSpec, int heightSpec) {
            int size = MeasureSpec.getSize(widthSpec);
            if (thumbnail != null) thumbnail.setViewportSquareSize(size);
            int exact = MeasureSpec.makeMeasureSpec(size, MeasureSpec.EXACTLY);
            super.onMeasure(exact, exact);
            if (thumbnail != null) {
                int unspec = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED);
                thumbnail.measure(unspec, unspec);
            }
        }
    }
}
