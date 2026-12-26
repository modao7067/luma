package io.github.modao7067.luma.shared;

import android.app.Activity;
import android.content.pm.ActivityInfo;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.app.Dialog;
import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Insets;
import android.graphics.Typeface;
import android.graphics.drawable.ClipDrawable;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.LayerDrawable;
import android.graphics.drawable.RippleDrawable;
import android.os.Build;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import io.github.modao7067.luma.shared.keys.VirtualKeysView;
import android.view.WindowManager;
import android.view.animation.DecelerateInterpolator;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.TextView;

final class LumaUi {
    static boolean isPhoneHandset(Configuration config, boolean pc) {
        if (config == null || config.smallestScreenWidthDp <= 0 || config.smallestScreenWidthDp >= 600) return false;
        int type = config.uiMode & Configuration.UI_MODE_TYPE_MASK;
        return type != Configuration.UI_MODE_TYPE_TELEVISION && type != Configuration.UI_MODE_TYPE_DESK
            && type != Configuration.UI_MODE_TYPE_CAR && !pc;
    }

    static boolean phoneFullscreen(Configuration config, boolean pc, boolean multiWindow) {
        return !multiWindow && isPhoneHandset(config, pc);
    }

    static boolean isPhoneImmersiveLandscape(Configuration config, boolean pc, boolean multiWindow) {
        return phoneFullscreen(config, pc, multiWindow) && config.orientation == Configuration.ORIENTATION_LANDSCAPE;
    }

    static void requestOrientation(Activity activity, int mode) {
        Configuration config = activity.getResources().getConfiguration();
        if (!phoneFullscreen(config, activity.getPackageManager().hasSystemFeature(PackageManager.FEATURE_PC), activity.isInMultiWindowMode())) return;
        if (mode == 4) mode = config.orientation == Configuration.ORIENTATION_LANDSCAPE ? 2 : 1;
        if (mode == 1) activity.setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_USER_LANDSCAPE);
        if (mode == 2) activity.setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_USER_PORTRAIT);
        if (mode == 3) activity.setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED);
    }

    static final class PhoneChrome {
        private final View content;
        private final View header;
        private final VirtualKeysView keys;
        private final Runnable syncKeys;
        private final int originalCutout;
        private final int originalInput;
        private boolean immersive;
        private boolean imeVisible;

        PhoneChrome(WindowManager.LayoutParams initial, View content, View header, VirtualKeysView keys, Runnable syncKeys) {
            this.content = content;
            this.header = header;
            this.keys = keys;
            this.syncKeys = syncKeys;
            originalCutout = initial.layoutInDisplayCutoutMode;
            originalInput = initial.softInputMode;
            content.setOnApplyWindowInsetsListener((v, insets) -> {
                boolean visible = insets.isVisible(WindowInsets.Type.ime());
                if (immersive) {
                    v.setPadding(0, 0, 0, 0);
                    if (imeVisible && !visible) hideBars(v.getWindowInsetsController());
                } else {
                    Insets bars = insets.getInsets(WindowInsets.Type.systemBars());
                    Insets ime = insets.getInsets(WindowInsets.Type.ime());
                    v.setPadding(bars.left, bars.top, bars.right, Math.max(bars.bottom, ime.bottom));
                }
                imeVisible = visible;
                return insets;
            });
        }

        boolean active() { return immersive; }

        boolean handleKeyboardBack(WindowInsets insets, Runnable show, Runnable hide) {
            if (insets != null && insets.isVisible(WindowInsets.Type.ime())) hide.run();
            else if (immersive) show.run();
            else return false;
            return true;
        }

        private void hideBars(WindowInsetsController c) {
            if (c == null) return;
            c.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
            c.hide(WindowInsets.Type.systemBars());
        }

        boolean update(boolean next, WindowManager.LayoutParams attrs) {
            if (immersive == next) return false;
            immersive = next;
            attrs.layoutInDisplayCutoutMode = next ? WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS : originalCutout;
            attrs.softInputMode = next ? WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN
                | WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING : originalInput;
            header.setVisibility(next ? View.GONE : View.VISIBLE);
            keys.setOverlaysSuppressed(next);
            keys.setVisibility(next ? View.GONE : View.VISIBLE);
            if (next) content.setPadding(0, 0, 0, 0);
            else syncKeys.run();
            return true;
        }

        void sync(Activity activity, Configuration config) {
            Window w = activity.getWindow();
            WindowManager.LayoutParams attrs = w.getAttributes();
            boolean pc = activity.getPackageManager().hasSystemFeature(PackageManager.FEATURE_PC);
            boolean changed = update(isPhoneImmersiveLandscape(config, pc, activity.isInMultiWindowMode()), attrs);
            if (changed) w.setAttributes(attrs);
            WindowInsetsController c = w.getInsetsController();
            if (immersive) hideBars(c);
            else if (changed && c != null) {
                c.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_DEFAULT);
                c.show(WindowInsets.Type.systemBars());
            }
            if (changed) content.requestApplyInsets();
        }
    }

    static final int BG_BASE = 0xff0b0b0b;
    static final int BG_SURFACE = 0xf51a1a19;
    static final int BG_CARD = 0x0dffffff;
    static final int BG_CARD_ACTIVE = 0x1f6da7ec;
    static final int STROKE_SUBTLE = 0x1affffff;
    static final int STROKE_ACCENT = 0x596da7ec;
    static final int TEXT_PRIMARY = 0xfff0efec;
    static final int TEXT_SECONDARY = 0xffc3c2b7;
    static final int TEXT_MUTED = 0xff898781;
    static final int ACCENT = 0xff6da7ec;
    static final int ACCENT_SURFACE = 0x1f6da7ec;
    static final int BRAND = 0xffc6613f;
    static final int BRAND_ACTIVE = 0xffd97757;
    static final int SUCCESS = 0xff34d399;
    static final int DANGER = 0xfff87171;
    static final int DANGER_SURFACE = 0x1fef4444;
    static final int WARN = 0xffeed49f;
    static final int WARN_SURFACE = 0x24eed49f;
    static final int ICON = 0xffc3c2b7;
    static final float RADIUS_SHEET = 24f;
    static final float RADIUS_CONTROL = 14f;
    static final float RADIUS_CHIP = 10f;
    static final Typeface MEDIUM = Typeface.create("sans-serif-medium", Typeface.NORMAL);

    static int dp(Context c, float n) {
        return Math.round(n * c.getResources().getDisplayMetrics().density);
    }

    static GradientDrawable roundedRect(int fillColor, float radiusPx, int strokeWidthPx, int strokeColor) {
        GradientDrawable d = new GradientDrawable();
        d.setShape(GradientDrawable.RECTANGLE);
        d.setCornerRadius(radiusPx);
        d.setColor(fillColor);
        if (strokeWidthPx > 0) {
            d.setStroke(strokeWidthPx, strokeColor);
        }
        return d;
    }

    static Drawable rippleSurface(int fillColor, int rippleColor, float radiusPx, int strokeWidthPx, int strokeColor) {
        GradientDrawable content = roundedRect(fillColor, radiusPx, strokeWidthPx, strokeColor);
        GradientDrawable mask = roundedRect(Color.WHITE, radiusPx, 0, 0);
        return new RippleDrawable(ColorStateList.valueOf(rippleColor), content, mask);
    }

    static final class Sheet {
        final Dialog dialog;
        final LinearLayout body;
        private final LinearLayout card;
        private final boolean sideDrawer;
        private boolean dismissible = true;

        Sheet(Activity activity, String titleText, String subtitleText) {
            this(activity, titleText, subtitleText, null, null, false);
        }

        static Sheet side(Activity activity, String titleText, String subtitleText, String badgeText, View footer) {
            return new Sheet(activity, titleText, subtitleText, badgeText, footer, true);
        }

        private Sheet(Activity activity, String titleText, String subtitleText, String badgeText, View footer, boolean sideDrawer) {
            this.sideDrawer = sideDrawer;
            dialog = new Dialog(activity);
            dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
            dialog.setCanceledOnTouchOutside(true);

            final int slop = ViewConfiguration.get(activity).getScaledTouchSlop();
            FrameLayout overlay = new FrameLayout(activity) {
                private float downX, downY;
                private boolean tracking;
                @Override public boolean onInterceptTouchEvent(MotionEvent ev) {
                    if (!sideDrawer || !dismissible) return super.onInterceptTouchEvent(ev);
                    switch (ev.getActionMasked()) {
                        case MotionEvent.ACTION_DOWN:
                            downX = ev.getX(); downY = ev.getY(); tracking = true;
                            return false;
                        case MotionEvent.ACTION_MOVE:
                            if (!tracking) return false;
                            float dx = ev.getX() - downX, dy = ev.getY() - downY;
                            if (dx < -slop * 2 && Math.abs(dx) > Math.abs(dy) * 1.6f) return true;
                            if (Math.abs(dy) > slop * 2) tracking = false;
                            return false;
                        default:
                            tracking = false;
                            return false;
                    }
                }
                @Override public boolean onTouchEvent(MotionEvent ev) {
                    if (sideDrawer && dismissible && ev.getActionMasked() == MotionEvent.ACTION_UP && ev.getX() - downX < -dp(activity, 36)) {
                        dismiss();
                        return true;
                    }
                    return super.onTouchEvent(ev);
                }
            };
            overlay.setLayoutParams(new ViewGroup.LayoutParams(-1, -1));
            if (!sideDrawer) overlay.setPadding(dp(activity, 12), dp(activity, 24), dp(activity, 12), dp(activity, 12));
            overlay.setOnClickListener(v -> { if (dismissible) dismiss(); });

            card = new LinearLayout(activity);
            card.setOrientation(LinearLayout.VERTICAL);
            card.setClickable(true);
            if (sideDrawer) {
                float r = dp(activity, 22);
                GradientDrawable bg = new GradientDrawable();
                bg.setShape(GradientDrawable.RECTANGLE);
                bg.setCornerRadii(new float[]{0f, 0f, r, r, r, r, 0f, 0f});
                bg.setColor(0xf7161615);
                bg.setStroke(Math.max(1, dp(activity, 0.6f)), STROKE_SUBTLE);
                card.setBackground(bg);
                card.setPadding(dp(activity, 14), dp(activity, 18), dp(activity, 14), dp(activity, 14));
                card.setOnApplyWindowInsetsListener((v, insets) -> {
                    Insets bars = insets.getInsets(WindowInsets.Type.systemBars());
                    v.setPadding(Math.max(dp(activity, 14), bars.left + dp(activity, 10)), bars.top + dp(activity, 14), dp(activity, 14), bars.bottom + dp(activity, 14));
                    return insets;
                });
                card.setElevation(dp(activity, 20));
            } else {
                card.setBackground(roundedRect(BG_SURFACE, dp(activity, RADIUS_SHEET), Math.max(1, dp(activity, 0.6f)), STROKE_SUBTLE));
                card.setPadding(dp(activity, 18), dp(activity, 10), dp(activity, 18), dp(activity, 18));
                card.setElevation(dp(activity, 16));
                View handle = new View(activity);
                handle.setBackground(roundedRect(0x2effffff, dp(activity, 2), 0, 0));
                LinearLayout.LayoutParams handleLp = new LinearLayout.LayoutParams(dp(activity, 36), dp(activity, 4));
                handleLp.gravity = Gravity.CENTER_HORIZONTAL;
                handleLp.bottomMargin = dp(activity, 14);
                card.addView(handle, handleLp);
            }

            if (titleText != null && !titleText.isEmpty()) {
                LinearLayout headerRow = new LinearLayout(activity);
                headerRow.setOrientation(LinearLayout.HORIZONTAL);
                headerRow.setGravity(Gravity.CENTER_VERTICAL);
                if (sideDrawer) headerRow.setPadding(dp(activity, 4), 0, dp(activity, 4), 0);
                TextView title = new TextView(activity);
                title.setText(titleText);
                title.setTextColor(TEXT_PRIMARY);
                title.setTextSize(sideDrawer ? 16.5f : 17f);
                title.setTypeface(MEDIUM);
                headerRow.addView(title, new LinearLayout.LayoutParams(0, -2, 1f));
                if (badgeText != null && !badgeText.isEmpty()) {
                    headerRow.addView(badge(activity, badgeText, TEXT_MUTED, 0x12ffffff), new LinearLayout.LayoutParams(-2, -2));
                }
                card.addView(headerRow, new LinearLayout.LayoutParams(-1, -2));
            }

            if (subtitleText != null && !subtitleText.isEmpty()) {
                TextView sub = new TextView(activity);
                sub.setText(subtitleText);
                sub.setTextColor(TEXT_MUTED);
                sub.setTextSize(sideDrawer ? 12.5f : 13f);
                sub.setLineSpacing(0f, 1.15f);
                sub.setPadding(sideDrawer ? dp(activity, 4) : 0, dp(activity, 4), sideDrawer ? dp(activity, 4) : 0, 0);
                card.addView(sub, new LinearLayout.LayoutParams(-1, -2));
            }

            ScrollView scroll = new ScrollView(activity);
            scroll.setVerticalScrollBarEnabled(false);
            scroll.setOverScrollMode(View.OVER_SCROLL_NEVER);
            LinearLayout.LayoutParams scrollLp = sideDrawer
                ? new LinearLayout.LayoutParams(-1, 0, 1f)
                : new LinearLayout.LayoutParams(-1, -2);
            scrollLp.topMargin = dp(activity, sideDrawer ? 12 : 14);

            body = new LinearLayout(activity);
            body.setOrientation(LinearLayout.VERTICAL);
            scroll.addView(body, new FrameLayout.LayoutParams(-1, -2));
            card.addView(scroll, scrollLp);

            if (footer != null) {
                LinearLayout.LayoutParams footerLp = new LinearLayout.LayoutParams(-1, -2);
                footerLp.topMargin = dp(activity, 12);
                card.addView(footer, footerLp);
            }

            int drawerWidth = Math.min(dp(activity, 300), Math.round(activity.getResources().getDisplayMetrics().widthPixels * 0.78f));
            FrameLayout.LayoutParams cardLp = sideDrawer
                ? new FrameLayout.LayoutParams(drawerWidth, -1, Gravity.START)
                : new FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM);
            overlay.addView(card, cardLp);
            dialog.setContentView(overlay);

            Window window = dialog.getWindow();
            if (window != null) {
                window.setBackgroundDrawableResource(android.R.color.transparent);
                window.setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT);
                window.setGravity(sideDrawer ? Gravity.START : Gravity.BOTTOM);
                window.setDimAmount(sideDrawer ? 0.48f : 0.5f);
                window.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
                window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
                if (sideDrawer) {
                    window.setDecorFitsSystemWindows(false);
                    window.setStatusBarColor(Color.TRANSPARENT);
                    window.setNavigationBarColor(Color.TRANSPARENT);
                }
                if (Build.VERSION.SDK_INT >= 31) {
                    try {
                        window.addFlags(WindowManager.LayoutParams.FLAG_BLUR_BEHIND);
                        WindowManager.LayoutParams attrs = window.getAttributes();
                        attrs.setBlurBehindRadius(dp(activity, 18));
                        window.setAttributes(attrs);
                    } catch (Throwable ignored) {}
                }
            }
        }

        void show() {
            if (sideDrawer) {
                card.setTranslationX(-dp(card.getContext(), 72));
                card.setAlpha(0f);
                dialog.show();
                card.animate()
                    .translationX(0f)
                    .alpha(1f)
                    .setDuration(200L)
                    .setInterpolator(new DecelerateInterpolator(1.7f))
                    .start();
                return;
            }
            card.setTranslationY(dp(card.getContext(), 42));
            card.setAlpha(0f);
            dialog.show();
            card.animate()
                .translationY(0f)
                .alpha(1f)
                .setDuration(210L)
                .setInterpolator(new DecelerateInterpolator(1.6f))
                .start();
        }

        void setDismissible(boolean allowed) {
            dismissible = allowed;
            dialog.setCancelable(allowed);
            dialog.setCanceledOnTouchOutside(allowed);
        }

        void dismiss() {
            if (dialog.isShowing()) {
                dialog.dismiss();
            }
        }
    }

    static TextView primaryButton(Context c, String label, View.OnClickListener onClick) {
        TextView btn = new TextView(c);
        btn.setText(label);
        btn.setTextColor(0xffffffff);
        btn.setTextSize(15f);
        btn.setTypeface(MEDIUM);
        btn.setGravity(Gravity.CENTER);
        btn.setPadding(dp(c, 18), dp(c, 13), dp(c, 18), dp(c, 13));
        btn.setBackground(rippleSurface(BRAND, 0x33ffffff, dp(c, RADIUS_CONTROL), 0, 0));
        if (onClick != null) btn.setOnClickListener(onClick);
        return btn;
    }

    static TextView secondaryButton(Context c, String label, View.OnClickListener onClick) {
        TextView btn = new TextView(c);
        btn.setText(label);
        btn.setTextColor(TEXT_PRIMARY);
        btn.setTextSize(15f);
        btn.setTypeface(MEDIUM);
        btn.setGravity(Gravity.CENTER);
        btn.setPadding(dp(c, 18), dp(c, 13), dp(c, 18), dp(c, 13));
        btn.setBackground(rippleSurface(0x14ffffff, 0x22ffffff, dp(c, RADIUS_CONTROL), 0, 0));
        if (onClick != null) btn.setOnClickListener(onClick);
        return btn;
    }

    static TextView dangerButton(Context c, String label, View.OnClickListener onClick) {
        TextView btn = new TextView(c);
        btn.setText(label);
        btn.setTextColor(DANGER);
        btn.setTextSize(15f);
        btn.setTypeface(MEDIUM);
        btn.setGravity(Gravity.CENTER);
        btn.setPadding(dp(c, 18), dp(c, 13), dp(c, 18), dp(c, 13));
        btn.setBackground(rippleSurface(DANGER_SURFACE, 0x33ef4444, dp(c, RADIUS_CONTROL), 0, 0));
        if (onClick != null) btn.setOnClickListener(onClick);
        return btn;
    }

    static TextView chipButton(Context c, String label, boolean accent, View.OnClickListener onClick) {
        TextView chip = new TextView(c);
        chip.setText(label);
        chip.setTextColor(accent ? ACCENT : TEXT_SECONDARY);
        chip.setTextSize(13f);
        chip.setTypeface(MEDIUM);
        chip.setGravity(Gravity.CENTER);
        chip.setPadding(dp(c, 12), dp(c, 6), dp(c, 12), dp(c, 6));
        chip.setBackground(rippleSurface(
            accent ? ACCENT_SURFACE : 0x0fffffff,
            0x22ffffff,
            dp(c, RADIUS_CHIP),
            0,
            0
        ));
        if (onClick != null) chip.setOnClickListener(onClick);
        return chip;
    }

    static TextView badge(Context c, String text, int fgColor, int bgColor) {
        TextView b = new TextView(c);
        b.setText(text);
        b.setTextColor(fgColor);
        b.setTextSize(12f);
        b.setTypeface(MEDIUM);
        b.setPadding(dp(c, 9), dp(c, 3), dp(c, 9), dp(c, 3));
        b.setBackground(roundedRect(bgColor, dp(c, 8), 0, 0));
        return b;
    }

    static LinearLayout menuRow(Context c, String titleText, String subtitleText, String rightBadge, boolean highlightBadge, View.OnClickListener onClick) {
        LinearLayout row = new LinearLayout(c);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(c, 16), dp(c, 14), dp(c, 16), dp(c, 14));
        row.setBackground(rippleSurface(BG_CARD, 0x1affffff, dp(c, RADIUS_CONTROL), 0, 0));

        LinearLayout textCol = new LinearLayout(c);
        textCol.setOrientation(LinearLayout.VERTICAL);
        TextView title = new TextView(c);
        title.setText(titleText);
        title.setTextColor(TEXT_PRIMARY);
        title.setTextSize(15.5f);
        textCol.addView(title);

        if (subtitleText != null && !subtitleText.isEmpty()) {
            TextView sub = new TextView(c);
            sub.setText(subtitleText);
            sub.setTextColor(TEXT_MUTED);
            sub.setTextSize(12.5f);
            sub.setPadding(0, dp(c, 2), 0, 0);
            textCol.addView(sub);
        }
        row.addView(textCol, new LinearLayout.LayoutParams(0, -2, 1f));

        if (rightBadge != null && !rightBadge.isEmpty()) {
            TextView b = badge(
                c,
                rightBadge,
                highlightBadge ? ACCENT : TEXT_MUTED,
                highlightBadge ? ACCENT_SURFACE : 0x0fffffff
            );
            row.addView(b, new LinearLayout.LayoutParams(-2, -2));
        }

        if (onClick != null) row.setOnClickListener(onClick);
        return row;
    }

    static EditText inputField(Context c, String initialText, String hint) {
        EditText input = new EditText(c);
        input.setSingleLine(true);
        input.setTextColor(TEXT_PRIMARY);
        input.setHintTextColor(TEXT_MUTED);
        if (hint != null) input.setHint(hint);
        if (initialText != null) {
            input.setText(initialText);
            input.setSelection(initialText.length());
        }
        input.setTextSize(15.5f);
        input.setPadding(dp(c, 16), dp(c, 13), dp(c, 16), dp(c, 13));
        input.setBackground(roundedRect(0x0fffffff, dp(c, RADIUS_CONTROL), Math.max(1, dp(c, 1)), STROKE_ACCENT));
        return input;
    }

    interface IntChange {
        void onChanged(int value);
    }

    static LinearLayout windowNameRow(Context c, TextView name, View dot) {
        LinearLayout row = new LinearLayout(c) {
            @Override protected void onMeasure(int widthSpec, int heightSpec) {
                int maxName = Integer.MAX_VALUE;
                if (MeasureSpec.getMode(widthSpec) != MeasureSpec.UNSPECIFIED) {
                    maxName = MeasureSpec.getSize(widthSpec) - getPaddingLeft() - getPaddingRight();
                    for (int i = 1; i < getChildCount(); i++) {
                        View child = getChildAt(i);
                        if (child.getVisibility() == View.GONE) continue;
                        measureChildWithMargins(child, widthSpec, 0, heightSpec, 0);
                        LinearLayout.LayoutParams lp = (LinearLayout.LayoutParams) child.getLayoutParams();
                        maxName -= child.getMeasuredWidth() + lp.leftMargin + lp.rightMargin;
                    }
                }
                maxName = Math.max(0, maxName);
                if (name.getMaxWidth() != maxName) name.setMaxWidth(maxName);
                super.onMeasure(widthSpec, heightSpec);
            }
        };
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.addView(name, new LinearLayout.LayoutParams(-2, -2));
        row.addView(dot, new LinearLayout.LayoutParams(dp(c, 18), dp(c, 20)));
        return row;
    }

    static View sliderCard(Context c, String labelText, String unit, int min, int max, int current, IntChange onChange) {
        LinearLayout card = new LinearLayout(c);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(c, 16), dp(c, 13), dp(c, 16), dp(c, 13));
        card.setBackground(roundedRect(BG_CARD, dp(c, RADIUS_CONTROL), 0, 0));

        LinearLayout header = new LinearLayout(c);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);

        TextView title = new TextView(c);
        title.setText(labelText);
        title.setTextColor(TEXT_PRIMARY);
        title.setTextSize(14.5f);
        header.addView(title, new LinearLayout.LayoutParams(0, -2, 1f));

        TextView valBadge = badge(c, current + (unit == null ? "" : unit), ACCENT, ACCENT_SURFACE);
        header.addView(valBadge, new LinearLayout.LayoutParams(-2, -2));
        card.addView(header, new LinearLayout.LayoutParams(-1, -2));

        SeekBar bar = new SeekBar(c);
        bar.setMin(min);
        bar.setMax(max);
        bar.setSplitTrack(false);
        final int thumbSize = dp(c, 18);
        final int thumbRadius = thumbSize / 2;
        final int trackHeight = dp(c, 3);
        bar.setPadding(thumbRadius, dp(c, 10), thumbRadius, dp(c, 2));

        GradientDrawable bgTrack = roundedRect(0x1fffffff, trackHeight / 2f, 0, 0);
        bgTrack.setSize(-1, trackHeight);
        GradientDrawable fgTrack = roundedRect(ACCENT, trackHeight / 2f, 0, 0);
        fgTrack.setSize(-1, trackHeight);
        ClipDrawable clip = new ClipDrawable(fgTrack, Gravity.START, ClipDrawable.HORIZONTAL);
        LayerDrawable track = new LayerDrawable(new Drawable[]{bgTrack, new ColorDrawable(Color.TRANSPARENT), clip});
        track.setId(0, android.R.id.background);
        track.setId(1, android.R.id.secondaryProgress);
        track.setId(2, android.R.id.progress);
        for (int i = 0; i < 3; i++) {
            track.setLayerHeight(i, trackHeight);
            track.setLayerGravity(i, Gravity.CENTER_VERTICAL | Gravity.FILL_HORIZONTAL);
        }
        bar.setProgressTintList(ColorStateList.valueOf(ACCENT));
        bar.setProgressBackgroundTintList(null);
        bar.setSecondaryProgressTintList(null);
        bar.setProgressDrawable(track);
        bar.setProgress(Math.max(min, Math.min(max, current)));

        GradientDrawable thumb = new GradientDrawable();
        thumb.setShape(GradientDrawable.OVAL);
        thumb.setSize(thumbSize, thumbSize);
        thumb.setColor(Color.WHITE);
        bar.setThumb(thumb);
        bar.setThumbTintList(ColorStateList.valueOf(Color.WHITE));
        bar.setThumbOffset(thumbRadius);

        bar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar s, int v, boolean fromUser) {
                valBadge.setText(v + (unit == null ? "" : unit));
                if (fromUser && onChange != null) onChange.onChanged(v);
            }
            @Override public void onStartTrackingTouch(SeekBar s) {}
            @Override public void onStopTrackingTouch(SeekBar s) {}
        });

        card.addView(bar, new LinearLayout.LayoutParams(-1, -2));
        return card;
    }

    static LinearLayout buttonRow(Context c, View left, View right) {
        LinearLayout row = new LinearLayout(c);
        row.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams lp1 = new LinearLayout.LayoutParams(0, -2, 1f);
        lp1.rightMargin = dp(c, 6);
        LinearLayout.LayoutParams lp2 = new LinearLayout.LayoutParams(0, -2, 1f);
        lp2.leftMargin = dp(c, 6);
        row.addView(left, lp1);
        row.addView(right, lp2);
        return row;
    }

    static LinearLayout.LayoutParams vSpace(Context c, float topDp) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.topMargin = dp(c, topDp);
        return lp;
    }
}
