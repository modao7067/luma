package io.github.modao7067.luma.shared.keys;

import android.annotation.SuppressLint;
import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.os.Handler;
import android.os.Looper;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.InsetDrawable;
import android.graphics.drawable.RippleDrawable;
import android.graphics.drawable.StateListDrawable;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.LayoutInflater;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.view.ViewParent;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.GridLayout;
import android.widget.LinearLayout;

import android.util.AttributeSet;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import com.termux.view.LumaHapticsPrefs;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * A {@link View} showing extra keys (such as Escape, Ctrl, Alt) not normally available on an Android soft
 * keyboards.
 *
 * To use it, add following to a layout file and import it in your activity layout file or inflate
 * it with a {@link androidx.viewpager.widget.ViewPager}.:
 * {@code
 * <?xml version="1.0" encoding="utf-8"?>
 * <com.termux.shared.terminal.io.extrakeys.VirtualKeysView xmlns:android="http://schemas.android.com/apk/res/android"
 *     android:id="@+id/extra_keys"
 *     style="?android:attr/buttonBarStyle"
 *     android:layout_width="match_parent"
 *     android:layout_height="match_parent"
 *     android:layout_alignParentBottom="true"
 *     android:orientation="horizontal" />
 * }
 *
 * Then in your activity, get its reference by a call to {@link android.app.Activity#findViewById(int)}
 * or {@link LayoutInflater#inflate(int, ViewGroup)} if using {@link androidx.viewpager.widget.ViewPager}.
 * Then call {@link #setVirtualKeysViewClient(IVirtualKeysView)} and pass it the implementation of
 * {@link IVirtualKeysView} so that you can receive callbacks. You can also override other values set
 * in {@link VirtualKeysView#VirtualKeysView(Context, AttributeSet)} by calling the respective functions.
 * If you extend {@link VirtualKeysView}, you can also set them in the constructor, but do call super().
 *
 * After this you will have to make a call to {@link VirtualKeysView#reload(VirtualKeysInfo) and pass
 * it the {@link VirtualKeysInfo} to load and display the extra keys. Read its class javadocs for more
 * info on how to create it.
 *
 * Termux app defines the view in res/layout/view_terminal_toolbar_extra_keys and
 * inflates it in TerminalToolbarViewPager.instantiateItem() and sets the {@link VirtualKeysView} client
 * and calls {@link VirtualKeysView#reload(VirtualKeysInfo).
 * The {@link VirtualKeysInfo} is created by TermuxAppSharedProperties.setVirtualKeys().
 * Then its got and the view height is adjusted in TermuxActivity.setTerminalToolbarHeight().
 * The client used is TermuxTerminalVirtualKeys, which extends
 * {TerminalVirtualKeys} to handle Termux app specific logic and
 * leave the rest to the super class.
 */
public final class VirtualKeysView extends GridLayout {

  /** Defines the default value for {@link #mButtonTextColor}. */
  public static final int DEFAULT_BUTTON_TEXT_COLOR = 0xFFFFFFFF;
  /** Defines the default value for {@link #mButtonActiveTextColor}. */
  public static final int DEFAULT_BUTTON_ACTIVE_TEXT_COLOR = 0xFFf44336;
  /** Defines the default value for {@link #mButtonBackgroundColor}. */
  public static final int DEFAULT_BUTTON_BACKGROUND_COLOR = 0x00000000;
  /** Defines the default value for {@link #mButtonActiveBackgroundColor}. */
  public static final int DEFAULT_BUTTON_ACTIVE_BACKGROUND_COLOR = 0xFF7F7F7F;
  /** Defines the minimum allowed duration in milliseconds for {@link #mLongPressTimeout}. */
  public static final int MIN_LONG_PRESS_DURATION = 200;
  /** Defines the maximum allowed duration in milliseconds for {@link #mLongPressTimeout}. */
  public static final int MAX_LONG_PRESS_DURATION = 3000;
  /** Defines the fallback duration in milliseconds for {@link #mLongPressTimeout}. */
  public static final int FALLBACK_LONG_PRESS_DURATION = 400;
  /** Defines the minimum allowed duration in milliseconds for {@link #mLongPressRepeatDelay}. */
  public static final int MIN_LONG_PRESS__REPEAT_DELAY = 5;
  /** Defines the maximum allowed duration in milliseconds for {@link #mLongPressRepeatDelay}. */
  public static final int MAX_LONG_PRESS__REPEAT_DELAY = 2000;
  /** Defines the default duration in milliseconds for {@link #mLongPressRepeatDelay}. */
  public static final int DEFAULT_LONG_PRESS_REPEAT_DELAY = 80;
  /**
   * The implementation of the {@link IVirtualKeysView} that acts as a client for the {@link
   * VirtualKeysView}.
   */
  private IVirtualKeysView mVirtualKeysViewClient;
  /**
   * The map for the {@link SpecialButton} and their {@link SpecialButtonState}. Defaults to the one
   * returned by {@link #getDefaultSpecialButtons(VirtualKeysView)}.
   */
  private Map<SpecialButton, SpecialButtonState> mSpecialButtons;
  /**
   * The keys for the {@link SpecialButton} added to {@link #mSpecialButtons}. This is automatically
   * set when the call to {@link #setSpecialButtons(Map)} is made.
   */
  private Set<String> mSpecialButtonsKeys;
  /**
   * The list of keys for which auto repeat of key should be triggered if its extra keys button is
   * long pressed. This is done by calling {@link IVirtualKeysView#onVirtualKeyButtonClick(View,
   * VirtualKeyButton, Button)} every {@link #mLongPressRepeatDelay} seconds after {@link
   * #mLongPressTimeout} has passed. The default keys are defined by {@link
   * VirtualKeysConstants#PRIMARY_REPETITIVE_KEYS}.
   */
  private List<String> mRepetitiveKeys;
  /** The text color for the extra keys button. Defaults to {@link #DEFAULT_BUTTON_TEXT_COLOR}. */
  private int mButtonTextColor;
  /**
   * The text color for the extra keys button when its active. Defaults to {@link
   * #DEFAULT_BUTTON_ACTIVE_TEXT_COLOR}.
   */
  private int mButtonActiveTextColor;
  /**
   * The background color for the extra keys button. Defaults to {@link
   * #DEFAULT_BUTTON_BACKGROUND_COLOR}.
   */
  private int mButtonBackgroundColor;
  /**
   * The background color for the extra keys button when its active. Defaults to {@link
   * #DEFAULT_BUTTON_ACTIVE_BACKGROUND_COLOR}.
   */
  private int mButtonActiveBackgroundColor;
  private int mButtonLegendColor = 0x80ffffff;
  private static final long DOUBLE_TAP_LOCK_MS = 400;
  private static final Typeface KEY_TYPEFACE = Typeface.create("sans-serif-medium", Typeface.NORMAL);
  /** Defines whether text for the extra keys button should be all capitalized automatically. */
  private boolean mButtonTextAllCaps = true;
  /**
   * Defines the duration in milliseconds before a press turns into a long press. The default
   * duration used is the one returned by a call to {@link ViewConfiguration#getLongPressTimeout()}
   * which will return the system defined duration which can be changed in accessibility settings.
   * The duration must be in between {@link #MIN_LONG_PRESS_DURATION} and {@link
   * #MAX_LONG_PRESS_DURATION}, otherwise {@link #FALLBACK_LONG_PRESS_DURATION} is used.
   */
  private int mLongPressTimeout;
  /**
   * Defines the duration in milliseconds for the delay between trigger of each repeat of {@link
   * #mRepetitiveKeys}. The default value is defined by {@link #DEFAULT_LONG_PRESS_REPEAT_DELAY}.
   * The duration must be in between {@link #MIN_LONG_PRESS__REPEAT_DELAY} and {@link
   * #MAX_LONG_PRESS__REPEAT_DELAY}, otherwise {@link #DEFAULT_LONG_PRESS_REPEAT_DELAY} is used.
   */
  private int mLongPressRepeatDelay;
  /**
   * The popup window shown if {@link VirtualKeyButton#getPopup()} returns a {@code non-null} value
   * and a swipe up action is done on an extra key.
   */
  private View mPopupView;

  private final Handler mKeyHandler = new Handler(Looper.getMainLooper());
  private final Map<View, KeyPress> mKeyPresses = new HashMap<>();
  private View mRepeatingView;

  private static final class KeyPress {
    View view;
    VirtualKeyButton info;
    Runnable repeat;
    Runnable hold;
    boolean repeated;
    boolean longHeld;
  }

  public VirtualKeysView(Context context, AttributeSet attrs) {
    super(context, attrs);

    setRepetitiveKeys(VirtualKeysConstants.PRIMARY_REPETITIVE_KEYS);
    setSpecialButtons(getDefaultSpecialButtons(this));
    setButtonColors(
        DEFAULT_BUTTON_TEXT_COLOR,
        DEFAULT_BUTTON_ACTIVE_TEXT_COLOR,
        DEFAULT_BUTTON_BACKGROUND_COLOR,
        DEFAULT_BUTTON_ACTIVE_BACKGROUND_COLOR);
    setLongPressTimeout(ViewConfiguration.getLongPressTimeout());
    setLongPressRepeatDelay(DEFAULT_LONG_PRESS_REPEAT_DELAY);
  }

  /**
   * Set the {@link VirtualKeysView} button colors.
   *
   * @param buttonTextColor The value for {@link #mButtonTextColor}.
   * @param buttonActiveTextColor The value for {@link #mButtonActiveTextColor}.
   * @param buttonBackgroundColor The value for {@link #mButtonBackgroundColor}.
   * @param buttonActiveBackgroundColor The value for {@link #mButtonActiveBackgroundColor}.
   */
  public void setButtonColors(
      int buttonTextColor,
      int buttonActiveTextColor,
      int buttonBackgroundColor,
      int buttonActiveBackgroundColor) {
    mButtonTextColor = buttonTextColor;
    mButtonActiveTextColor = buttonActiveTextColor;
    mButtonBackgroundColor = buttonBackgroundColor;
    mButtonActiveBackgroundColor = buttonActiveBackgroundColor;
  }

  public void setButtonLegendColor(int color) {
    mButtonLegendColor = color;
  }

  /** Get the default map that can be used for {@link #mSpecialButtons}. */
  @NonNull
  public Map<SpecialButton, SpecialButtonState> getDefaultSpecialButtons(
      VirtualKeysView extraKeysView) {
    return new HashMap<SpecialButton, SpecialButtonState>() {
      {
        put(SpecialButton.CTRL, new SpecialButtonState(extraKeysView));
        put(SpecialButton.ALT, new SpecialButtonState(extraKeysView));
        put(SpecialButton.SHIFT, new SpecialButtonState(extraKeysView));
        put(SpecialButton.FN, new SpecialButtonState(extraKeysView));
      }
    };
  }

  /** Get {@link #mVirtualKeysViewClient}. */
  public IVirtualKeysView getVirtualKeysViewClient() {
    return mVirtualKeysViewClient;
  }

  /** Set {@link #mVirtualKeysViewClient}. */
  public void setVirtualKeysViewClient(IVirtualKeysView extraKeysViewClient) {
    mVirtualKeysViewClient = extraKeysViewClient;
  }

  /** Get {@link #mRepetitiveKeys}. */
  public List<String> getRepetitiveKeys() {
    if (mRepetitiveKeys == null) return null;
    return mRepetitiveKeys.stream().map(String::new).collect(Collectors.toList());
  }

  /** Set {@link #mRepetitiveKeys}. Must not be {@code null}. */
  public void setRepetitiveKeys(@NonNull List<String> repetitiveKeys) {
    mRepetitiveKeys = repetitiveKeys;
  }

  /** Get {@link #mSpecialButtons}. */
  public Map<SpecialButton, SpecialButtonState> getSpecialButtons() {
    if (mSpecialButtons == null) return null;
    return mSpecialButtons.entrySet().stream()
        .collect(Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue));
  }

  /** Set {@link #mSpecialButtonsKeys}. Must not be {@code null}. */
  public void setSpecialButtons(@NonNull Map<SpecialButton, SpecialButtonState> specialButtons) {
    mSpecialButtons = specialButtons;
    mSpecialButtonsKeys =
        this.mSpecialButtons.keySet().stream()
            .map(SpecialButton::getKey)
            .collect(Collectors.toSet());
  }

  /** Get {@link #mSpecialButtonsKeys}. */
  public Set<String> getSpecialButtonsKeys() {
    if (mSpecialButtonsKeys == null) return null;
    return mSpecialButtonsKeys.stream().map(String::new).collect(Collectors.toSet());
  }

  /** Get {@link #mButtonTextColor}. */
  public int getButtonTextColor() {
    return mButtonTextColor;
  }

  /** Set {@link #mButtonTextColor}. */
  public void setButtonTextColor(int buttonTextColor) {
    mButtonTextColor = buttonTextColor;
  }

  /** Get {@link #mButtonActiveTextColor}. */
  public int getButtonActiveTextColor() {
    return mButtonActiveTextColor;
  }

  /** Set {@link #mButtonActiveTextColor}. */
  public void setButtonActiveTextColor(int buttonActiveTextColor) {
    mButtonActiveTextColor = buttonActiveTextColor;
  }

  /** Get {@link #mButtonBackgroundColor}. */
  public int getButtonBackgroundColor() {
    return mButtonBackgroundColor;
  }

  /** Set {@link #mButtonBackgroundColor}. */
  public void setButtonBackgroundColor(int buttonBackgroundColor) {
    mButtonBackgroundColor = buttonBackgroundColor;
  }

  /** Get {@link #mButtonActiveBackgroundColor}. */
  public int getButtonActiveBackgroundColor() {
    return mButtonActiveBackgroundColor;
  }

  /** Set {@link #mButtonActiveBackgroundColor}. */
  public void setButtonActiveBackgroundColor(int buttonActiveBackgroundColor) {
    mButtonActiveBackgroundColor = buttonActiveBackgroundColor;
  }

  /** Set {@link #mButtonTextAllCaps}. */
  public void setButtonTextAllCaps(boolean buttonTextAllCaps) {
    mButtonTextAllCaps = buttonTextAllCaps;
  }

  /** Get {@link #mLongPressTimeout}. */
  public int getLongPressTimeout() {
    return mLongPressTimeout;
  }

  /** Set {@link #mLongPressTimeout}. */
  public void setLongPressTimeout(int longPressDuration) {
    if (longPressDuration >= MIN_LONG_PRESS_DURATION
        && longPressDuration <= MAX_LONG_PRESS_DURATION) {
      mLongPressTimeout = longPressDuration;
    } else {
      mLongPressTimeout = FALLBACK_LONG_PRESS_DURATION;
    }
  }

  /** Get {@link #mLongPressRepeatDelay}. */
  public int getLongPressRepeatDelay() {
    return mLongPressRepeatDelay;
  }

  /** Set {@link #mLongPressRepeatDelay}. */
  public void setLongPressRepeatDelay(int longPressRepeatDelay) {
    if (longPressRepeatDelay >= MIN_LONG_PRESS__REPEAT_DELAY
        && longPressRepeatDelay <= MAX_LONG_PRESS__REPEAT_DELAY) {
      mLongPressRepeatDelay = longPressRepeatDelay;
    } else {
      mLongPressRepeatDelay = DEFAULT_LONG_PRESS_REPEAT_DELAY;
    }
  }

  /**
   * Reload this instance of {@link VirtualKeysView} with the info passed in {@code extraKeysInfo}.
   *
   * @param extraKeysInfo The {@link VirtualKeysInfo} that defines the necessary info for the extra
   *     keys.
   */
  @SuppressLint("ClickableViewAccessibility")
  public void reload(VirtualKeysInfo extraKeysInfo) {
    if (extraKeysInfo == null) return;
    cancelPendingPresses();

    dismissOverlays();
    dismissPopup();
    mPadButton = null;
    mKeyButtons.clear();
    for (SpecialButtonState state : mSpecialButtons.values()) {
      state.buttons = new ArrayList<>();
      state.setIsCreated(false);
    }

    removeAllViews();

    VirtualKeyButton[][] buttons = extraKeysInfo.getMatrix();
    boolean singleRow = buttons.length == 1;
    float density = getResources().getDisplayMetrics().density;
    ColorStateList textColors = createButtonTextColors();

    setRowCount(buttons.length);
    setColumnCount(maximumLength(buttons));

    for (int row = 0; row < buttons.length; row++) {
      for (int col = 0; col < buttons[row].length; col++) {
        final VirtualKeyButton buttonInfo = buttons[row][col];
        final boolean isDpad = "DPAD".equals(buttonInfo.getKey());

        Button button;
        if (isSpecialButton(buttonInfo)) {
          button = createSpecialButton(buttonInfo.getKey(), true);
          if (button == null) return;
        } else {
          button = new KeyCapButton(getContext());
          if (!singleRow && buttonInfo.getPopup() != null) {
            ((KeyCapButton) button).setLegend(buttonInfo.getPopup().getDisplay(), mButtonLegendColor);
          }
        }

        button.setText(buttonInfo.getDisplay());
        button.setTextColor(textColors);
        button.setAllCaps(mButtonTextAllCaps);
        button.setPadding(0, 0, 0, 0);
        button.setBackground(createButtonBackgroundDrawable(density, singleRow));
        button.setFocusable(false);
        button.setFocusableInTouchMode(false);
        float textSize = singleRow ? 13.5f : (buttonInfo.getDisplay().length() > 2 ? 12.5f : 15f);
        button.setTextSize(textSize);
        button.setTypeface(KEY_TYPEFACE);
        button.setLetterSpacing(!singleRow && buttonInfo.getDisplay().length() > 2 ? 0.02f : 0f);
        button.setStateListAnimator(null);
        int icon = iconFor(buttonInfo.getKey());
        if (icon != KeyIcons.NONE && button instanceof KeyCapButton) {
          ((KeyCapButton) button).setIconDrawable(new KeyIcons(icon, 0.95f * density, density, textColors, false));
          button.setContentDescription(buttonInfo.getDisplay());
        }
        mKeyButtons.put(buttonInfo.getKey(), button);
        if (isSpecialButton(buttonInfo)) {
          SpecialButtonState state = mSpecialButtons.get(SpecialButton.valueOf(buttonInfo.getKey()));
          if (state != null) {
            button.setActivated(state.isLocked);
            button.setSelected(state.isActive || state.isHeld);
          }
        }
        if (isDpad) {
          mPadButton = button;
          button.setSelected(mArrowPad != null && mArrowPad.isShowing());
        }
        button.setOnClickListener(
            view -> {
              performVirtualKeyButtonHapticFeedback(view, buttonInfo, button);
              onAnyVirtualKeyButtonClick(view, buttonInfo, button);
            });

        button.setOnTouchListener(
            (view, event) -> {
              switch (event.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                  view.drawableHotspotChanged(event.getX(), event.getY());
                  view.setPressed(true);
                  if (isDpad) {
                    performVirtualKeyButtonHapticFeedback(view, buttonInfo, button);
                    dismissHoldPanel();
                    arrowPad().toggle(resolveOverlayHost(), view);
                    return true;
                  }
                  beginPress(view, buttonInfo, button);
                  return true;

                case MotionEvent.ACTION_MOVE:
                  if (isDpad) return true;
                  if (buttonInfo.getPopup() != null) {
                    if (mPopupView == null && event.getY() < 0) {
                      cancelCallbacks(mKeyPresses.get(view));
                      view.setPressed(false);
                      showPopup(view, buttonInfo.getPopup());
                    }
                    if (mPopupView != null && event.getY() > 0) {
                      view.setPressed(true);
                      dismissPopup();
                    }
                  }
                  return true;

                case MotionEvent.ACTION_CANCEL:
                  view.setPressed(false);
                  if (!isDpad) finishPress(view, buttonInfo, button, false);
                  return true;

                case MotionEvent.ACTION_UP:
                  view.setPressed(false);
                  if (!isDpad) finishPress(view, buttonInfo, button, true);
                  return true;

                default:
                  return true;
              }
            });

        LayoutParams param = new GridLayout.LayoutParams();
        param.width = 0;
        param.height = 0;
        param.setMargins(0, 0, 0, 0);
        param.columnSpec = GridLayout.spec(col, GridLayout.FILL, 1.f);
        param.rowSpec = GridLayout.spec(row, GridLayout.FILL, 1.f);
        button.setLayoutParams(param);

        addView(button);
      }
    }

    for (SpecialButtonState state : mSpecialButtons.values()) {
      if (!state.isCreated) {
        state.isHeld = false;
        state.usedWhileHeld = false;
        state.setIsLocked(false);
        state.setIsActive(false);
      } else {
        state.setIsLocked(state.isLocked);
      }
    }
  }

  private static int iconFor(String key) {
    switch (key) {
      case "KEYBOARD": return KeyIcons.KEYBOARD;
      case "DPAD": return KeyIcons.DPAD;
      case "SIDEBAR": return KeyIcons.SIDEBAR;
      case "PASTE": return KeyIcons.PASTE;
      case "CLEAR": return KeyIcons.CLEAR;
      case "UNDO": return KeyIcons.UNDO;
      case "SPACE": return KeyIcons.SPACE;
      case "ENTER": return KeyIcons.ENTER;
      case "UP": return KeyIcons.UP;
      case "DOWN": return KeyIcons.DOWN;
      case "LEFT": return KeyIcons.LEFT;
      case "RIGHT": return KeyIcons.RIGHT;
      default: return KeyIcons.NONE;
    }
  }

  private final Map<String, Button> mKeyButtons = new HashMap<>();

  public void setKeyEnabled(String key, boolean enabled) {
    Button button = mKeyButtons.get(key);
    if (button != null) button.setEnabled(enabled);
  }

  public void setKeyIcon(String key, String iconKey, String description) {
    Button button = mKeyButtons.get(key);
    int icon = iconFor(iconKey);
    if (!(button instanceof KeyCapButton) || icon == KeyIcons.NONE) return;
    float density = getResources().getDisplayMetrics().density;
    ((KeyCapButton) button).setIconDrawable(new KeyIcons(icon, 0.95f * density, density, createButtonTextColors(), false));
    button.setContentDescription(description);
  }

  private ArrowPad mArrowPad;
  private boolean mOverlaysSuppressed;

  public void setOverlaysSuppressed(boolean value) {
    if (mOverlaysSuppressed == value) return;
    mOverlaysSuppressed = value;
    if (value) {
      cancelPendingPresses();
      dismissHoldPanel();
    }
    if (mArrowPad != null) mArrowPad.setOverlaysSuppressed(value);
  }
  private FrameLayout mOverlayHost;
  private View mPadButton;
  private final Rect mTmpOverlayRect = new Rect();

  public void setOverlayHost(@Nullable FrameLayout host) {
    mOverlayHost = host;
  }

  @Nullable
  private FrameLayout resolveOverlayHost() {
    if (mOverlayHost != null && mOverlayHost.isAttachedToWindow()) return mOverlayHost;
    View root = getRootView();
    if (root != null) {
      View content = root.findViewById(android.R.id.content);
      if (content instanceof FrameLayout) return (FrameLayout) content;
    }
    ViewParent cur = getParent();
    FrameLayout best = null;
    while (cur instanceof View) {
      if (cur instanceof FrameLayout) best = (FrameLayout) cur;
      cur = cur.getParent();
    }
    return best;
  }

  private ArrowPad arrowPad() {
    if (mArrowPad == null) {
      mArrowPad = new ArrowPad(this, (view, key) -> onVirtualKeyButtonClick(view, key, null), this::syncPadButton, mLongPressTimeout, mLongPressRepeatDelay);
      mArrowPad.setOverlaysSuppressed(mOverlaysSuppressed);
      mArrowPad.setColors(mButtonTextColor, mButtonActiveTextColor);
    }
    return mArrowPad;
  }

  public void dismissArrowPad() {
    if (mArrowPad != null) mArrowPad.dismiss();
    syncPadButton();
  }

  public boolean dismissOverlays() {
    boolean closed = false;
    if (mHoldPanelView != null) {
      dismissHoldPanel();
      closed = true;
    }
    if (!mOverlaysSuppressed && mArrowPad != null && mArrowPad.dismiss()) {
      closed = true;
    }
    return closed;
  }

  private void syncPadButton() {
    if (mPadButton != null) {
      mPadButton.setSelected(mArrowPad != null && mArrowPad.isShowing());
    }
  }

  private boolean handleLocalKey(VirtualKeyButton buttonInfo) {
    if ("DPAD".equals(buttonInfo.getKey())) {
      dismissHoldPanel();
      arrowPad().toggle(resolveOverlayHost(), mPadButton);
      return true;
    }
    return false;
  }

  private final Map<SpecialButton, VirtualKeyButton[]> mHoldPanels = new HashMap<>();
  private View mHoldScrim;
  private View mHoldPanelView;

  public void setHoldPanel(SpecialButton button, VirtualKeyButton[] keys) {
    if (keys == null || keys.length == 0) mHoldPanels.remove(button);
    else mHoldPanels.put(button, keys);
  }

  @SuppressLint("ClickableViewAccessibility")
  private void showHoldPanel(VirtualKeyButton[] keys) {
    dismissArrowPad();
    dismissHoldPanel();
    FrameLayout host = resolveOverlayHost();
    if (host == null || host.getWidth() <= 0 || host.getHeight() <= 0) return;
    float density = getResources().getDisplayMetrics().density;
    int strokePx = Math.max(1, Math.round(0.7f * density));
    float baseRadius = 13f * density;

    View scrim = new View(getContext());
    scrim.setOnTouchListener((v, ev) -> {
      if (ev.getActionMasked() == MotionEvent.ACTION_DOWN) {
        dismissHoldPanel();
      }
      return false;
    });
    host.addView(scrim, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

    LinearLayout row = new LinearLayout(getContext());
    row.setOrientation(LinearLayout.HORIZONTAL);
    row.setElevation(6f * density);
    GradientDrawable rowBg = new GradientDrawable();
    rowBg.setShape(GradientDrawable.RECTANGLE);
    rowBg.setCornerRadius(baseRadius);
    rowBg.setColor(0x8c121211);
    rowBg.setStroke(strokePx, 0x45ffffff);
    row.setBackground(rowBg);
    int padH = Math.round(2f * density);
    int padV = Math.round(1.5f * density);
    row.setPadding(padH, padV, padH, padV);

    int cols = Math.max(1, getColumnCount());
    int innerBarW = Math.max(cols, getWidth() - getPaddingLeft() - getPaddingRight());
    int slotW = Math.max(Math.round(36f * density), Math.round((float) innerBarW / cols));
    int slotH = Math.max(Math.round(38f * density), (getHeight() - getPaddingTop() - getPaddingBottom()) / Math.max(1, getRowCount()));
    ColorStateList holdTextColors = new ColorStateList(
        new int[][]{{android.R.attr.state_pressed}, new int[0]},
        new int[]{mButtonActiveTextColor, mButtonTextColor}
    );

    for (VirtualKeyButton info : keys) {
      KeyCapButton key = new KeyCapButton(getContext());
      key.setText(info.getDisplay());
      key.setAllCaps(false);
      key.setTextColor(holdTextColors);
      key.setTypeface(KEY_TYPEFACE);
      key.setTextSize(13.5f);
      key.setShadowLayer(2.5f * density, 0f, 0f, 0xd80b0b0b);
      key.setPadding(0, 0, 0, 0);
      key.setMinWidth(0);
      key.setMinimumWidth(0);
      key.setMinHeight(0);
      key.setMinimumHeight(0);
      key.setStateListAnimator(null);
      key.setFocusable(false);
      key.setBackground(createGhostHoldKeyDrawable(density, strokePx));
      key.setOnClickListener(view -> {
        try { LumaHapticsPrefs.performIfEnabled(view, HapticFeedbackConstants.KEYBOARD_TAP); } catch (Exception ignored) {}
        dismissHoldPanel();
        onVirtualKeyButtonClick(view, info, key);
      });
      row.addView(key, new LinearLayout.LayoutParams(slotW, slotH));
    }
    int maxPanelWidth = getWidth() - Math.round(8f * density);
    int width = Math.min(maxPanelWidth, keys.length * slotW + padH * 2);
    int height = slotH + padV * 2;
    mTmpOverlayRect.set(0, 0, getWidth(), getHeight());
    host.offsetDescendantRectToMyCoords(this, mTmpOverlayRect);
    int x = Math.max(Math.round(2f * density), mTmpOverlayRect.left + getPaddingLeft() - padH);
    int y = Math.max(Math.round(34f * density), mTmpOverlayRect.top - height - Math.round(5f * density));
    row.setTranslationX(x);
    row.setTranslationY(y);
    host.addView(row, new FrameLayout.LayoutParams(width, height, Gravity.TOP | Gravity.START));
    mHoldScrim = scrim;
    mHoldPanelView = row;
  }

  private void dismissHoldPanel() {
    if (mHoldScrim != null) {
      if (mHoldScrim.getParent() instanceof ViewGroup) {
        ((ViewGroup) mHoldScrim.getParent()).removeView(mHoldScrim);
      }
      mHoldScrim = null;
    }
    if (mHoldPanelView != null) {
      if (mHoldPanelView.getParent() instanceof ViewGroup) {
        ((ViewGroup) mHoldPanelView.getParent()).removeView(mHoldPanelView);
      }
      mHoldPanelView = null;
    }
  }

  public void applySpecialButtonBackground(View view, boolean active, boolean locked) {
    view.setActivated(locked);
    view.setSelected(active);
  }

  private ColorStateList createButtonTextColors() {
    return new ColorStateList(
        new int[][]{
            {-android.R.attr.state_enabled},
            {android.R.attr.state_activated},
            {android.R.attr.state_selected},
            {android.R.attr.state_pressed},
            new int[0]
        },
        new int[]{
            (mButtonTextColor & 0x00ffffff) | 0x47000000,
            0xff0b0b0b,
            mButtonActiveTextColor,
            mButtonTextColor,
            mButtonTextColor
        }
    );
  }

  private Drawable createButtonBackgroundDrawable(float density, boolean singleRow) {
    boolean borderless = Color.alpha(mButtonBackgroundColor) == 0;
    int insetH = Math.round((borderless ? 1.5f : 2.5f) * density);
    int insetV = Math.round((borderless ? 2f : (singleRow ? 3.5f : 3f)) * density);
    float radius = (borderless ? 8f : (singleRow ? 10f : 9f)) * density;
    int strokePx = borderless ? 1 : Math.max(1, Math.round(0.7f * density));

    GradientDrawable locked = new GradientDrawable();
    locked.setShape(GradientDrawable.RECTANGLE);
    locked.setCornerRadius(radius);
    locked.setColor(mButtonActiveTextColor);

    GradientDrawable selected = new GradientDrawable();
    selected.setShape(GradientDrawable.RECTANGLE);
    selected.setCornerRadius(radius);
    selected.setColor(mButtonActiveBackgroundColor);
    selected.setStroke(strokePx, borderless ? 0x4d6da7ec : 0x596da7ec);

    GradientDrawable pressed = new GradientDrawable();
    pressed.setShape(GradientDrawable.RECTANGLE);
    pressed.setCornerRadius(radius);
    pressed.setColor(borderless ? 0x1effffff : 0x2cffffff);
    if (!borderless) {
      pressed.setStroke(strokePx, 0x40ffffff);
    }

    GradientDrawable idle = new GradientDrawable();
    idle.setShape(GradientDrawable.RECTANGLE);
    idle.setCornerRadius(radius);
    idle.setColor(mButtonBackgroundColor);
    if (!borderless) {
      idle.setStroke(strokePx, 0x26ffffff);
    }

    StateListDrawable states = new StateListDrawable();
    states.addState(new int[]{android.R.attr.state_activated}, locked);
    states.addState(new int[]{android.R.attr.state_selected}, selected);
    states.addState(new int[]{android.R.attr.state_pressed}, pressed);
    states.addState(new int[0], idle);

    GradientDrawable mask = new GradientDrawable();
    mask.setShape(GradientDrawable.RECTANGLE);
    mask.setCornerRadius(radius);
    mask.setColor(Color.WHITE);

    RippleDrawable ripple = new RippleDrawable(ColorStateList.valueOf(borderless ? 0x22ffffff : 0x24ffffff), states, mask);
    return new InsetDrawable(ripple, insetH, insetV, insetH, insetV);
  }

  private static Drawable createGhostHoldKeyDrawable(float density, int strokePx) {
    int insetH = Math.round(2f * density);
    int insetV = Math.round(2.5f * density);
    float radius = 9.5f * density;

    GradientDrawable pressed = new GradientDrawable();
    pressed.setShape(GradientDrawable.RECTANGLE);
    pressed.setCornerRadius(radius);
    pressed.setColor(0x576da7ec);
    pressed.setStroke(strokePx, 0x8c6da7ec);

    GradientDrawable idle = new GradientDrawable();
    idle.setShape(GradientDrawable.RECTANGLE);
    idle.setCornerRadius(radius);
    idle.setColor(0x24ffffff);
    idle.setStroke(strokePx, 0x38ffffff);

    StateListDrawable states = new StateListDrawable();
    states.addState(new int[]{android.R.attr.state_pressed}, pressed);
    states.addState(new int[0], idle);

    GradientDrawable mask = new GradientDrawable();
    mask.setShape(GradientDrawable.RECTANGLE);
    mask.setCornerRadius(radius);
    mask.setColor(Color.WHITE);

    RippleDrawable ripple = new RippleDrawable(ColorStateList.valueOf(0x26ffffff), states, mask);
    return new InsetDrawable(ripple, insetH, insetV, insetH, insetV);
  }

  private void performVirtualKeyButtonHapticFeedback(
      View view, VirtualKeyButton buttonInfo, Button button) {
    if (!LumaHapticsPrefs.isEnabled(getContext())) return;
    if (mVirtualKeysViewClient != null) {
      if (mVirtualKeysViewClient.performVirtualKeyButtonHapticFeedback(view, buttonInfo, button))
        return;
    }
    try {
      LumaHapticsPrefs.performIfEnabled(button, HapticFeedbackConstants.KEYBOARD_TAP);
    } catch (Exception ignored) {}
  }

  private void onAnyVirtualKeyButtonClick(
      View view, @NonNull VirtualKeyButton buttonInfo, Button button) {
    if (isSpecialButton(buttonInfo)) {
      SpecialButtonState state = mSpecialButtons.get(SpecialButton.valueOf(buttonInfo.getKey()));
      if (state == null) return;

      long now = android.os.SystemClock.uptimeMillis();
      boolean doubleTap = state.isActive && !state.isLocked && now - state.lastTapAt < DOUBLE_TAP_LOCK_MS;
      state.lastTapAt = doubleTap ? 0 : now;
      if (doubleTap) {
        state.setIsLocked(true);
        return;
      }
      // Toggle active state and disable lock state if new state is not active
      state.setIsActive(!state.isActive);
      if (!state.isActive) state.setIsLocked(false);
    } else {
      if (handleLocalKey(buttonInfo)) return;
      onVirtualKeyButtonClick(view, buttonInfo, button);
    }
  }

  private void onVirtualKeyButtonClick(View view, VirtualKeyButton buttonInfo, Button button) {
    if (mVirtualKeysViewClient != null)
      mVirtualKeysViewClient.onVirtualKeyButtonClick(view, buttonInfo, button);
  }

  private void beginPress(View view, VirtualKeyButton info, Button button) {
    cancelCallbacks(mKeyPresses.remove(view));
    KeyPress press = new KeyPress();
    press.view = view;
    press.info = info;
    mKeyPresses.put(view, press);
    if (isSpecialButton(info)) {
      SpecialButtonState state = mSpecialButtons.get(SpecialButton.valueOf(info.getKey()));
      if (state == null) return;
      state.usedWhileHeld = false;
      state.setHeld(true);
      press.hold = () -> {
        if (mKeyPresses.get(view) != press) return;
        press.longHeld = true;
        if (state.usedWhileHeld) return; // A held chord is not a request to latch the modifier.
        VirtualKeyButton[] panel = mHoldPanels.get(SpecialButton.valueOf(info.getKey()));
        if (panel != null) {
          if (!state.isLocked) state.setHeld(false);
          try { LumaHapticsPrefs.performIfEnabled(button, HapticFeedbackConstants.LONG_PRESS); } catch (Exception ignored) {}
          showHoldPanel(panel);
          return;
        }
        boolean locked = !state.isLocked;
        state.setIsActive(locked);
        state.setIsLocked(locked);
        try { LumaHapticsPrefs.performIfEnabled(button, HapticFeedbackConstants.LONG_PRESS); } catch (Exception ignored) {}
      };
      mKeyHandler.postDelayed(press.hold, mLongPressTimeout);
    } else if (mRepetitiveKeys.contains(info.getKey())) {
      // Modifiers have independent holds; pressing/releasing one never cancels an arrow repeat.
      if (mRepeatingView != null) cancelCallbacks(mKeyPresses.get(mRepeatingView));
      mRepeatingView = view;
      press.repeat = new Runnable() {
        public void run() {
          if (mKeyPresses.get(view) != press || !hasWindowFocus() || getWindowVisibility() != VISIBLE) return;
          press.repeated = true;
          onVirtualKeyButtonClick(view, info, button);
          mKeyHandler.postDelayed(this, mLongPressRepeatDelay);
        }
      };
      mKeyHandler.postDelayed(press.repeat, mLongPressTimeout);
    }
  }

  private void cancelCallbacks(KeyPress press) {
    if (press == null) return;
    if (press.repeat != null) mKeyHandler.removeCallbacks(press.repeat);
    if (press.hold != null) mKeyHandler.removeCallbacks(press.hold);
  }

  private void finishPress(View view, VirtualKeyButton info, Button button, boolean click) {
    KeyPress press = mKeyPresses.remove(view);
    cancelCallbacks(press);
    if (mRepeatingView == view) mRepeatingView = null;
    if (isSpecialButton(info)) {
      SpecialButtonState state = mSpecialButtons.get(SpecialButton.valueOf(info.getKey()));
      if (state != null) {
        boolean used = state.usedWhileHeld;
        state.isHeld = false;
        if (used && !state.isLocked) state.isActive = false;
        if (click && press != null && !press.longHeld && !used) view.performClick();
        state.setHeld(false);
      }
    } else if (click && press != null && (!press.repeated || mPopupView != null)) {
      if (mPopupView != null) {
        dismissPopup();
        if (info.getPopup() != null) onAnyVirtualKeyButtonClick(view, info.getPopup(), button);
      } else view.performClick();
    }
  }

  public void cancelPendingPresses() {
    if (mKeyPresses == null) return;
    for (KeyPress press : mKeyPresses.values()) {
      cancelCallbacks(press);
      press.view.setPressed(false);
    }
    mKeyPresses.clear();
    mRepeatingView = null;
    if (mSpecialButtons != null) for (SpecialButtonState state : mSpecialButtons.values()) {
      if (state.usedWhileHeld && !state.isLocked) state.setIsActive(false);
      state.setHeld(false);
    }
    dismissPopup();
    dismissHoldPanel();
    if (mArrowPad != null) mArrowPad.stopRepeat();
  }

  @Override protected void onDetachedFromWindow() {
    cancelPendingPresses();
    if (mArrowPad != null) {
      mArrowPad.destroy();
      mArrowPad = null;
    }
    super.onDetachedFromWindow();
  }

  @Override public void onWindowFocusChanged(boolean focused) {
    super.onWindowFocusChanged(focused);
    if (!focused) cancelPendingPresses();
  }

  @Override protected void onWindowVisibilityChanged(int visibility) {
    super.onWindowVisibilityChanged(visibility);
    if (visibility != VISIBLE) cancelPendingPresses();
  }

  void showPopup(View view, VirtualKeyButton extraButton) {
    dismissPopup();
    FrameLayout host = resolveOverlayHost();
    if (host == null) return;
    int width = view.getMeasuredWidth();
    int height = view.getMeasuredHeight();
    if (width <= 0 || height <= 0) return;
    Button button;
    if (isSpecialButton(extraButton)) {
      button = createSpecialButton(extraButton.getKey(), false);
      if (button == null) return;
    } else {
      button = new Button(getContext(), null, android.R.attr.buttonBarButtonStyle);
    }
    float density = getResources().getDisplayMetrics().density;
    button.setText(extraButton.getDisplay());
    button.setAllCaps(mButtonTextAllCaps);
    button.setPadding(0, 0, 0, 0);
    button.setFocusable(false);
    button.setFocusableInTouchMode(false);
    button.setClickable(false);
    button.setTextSize(15f);
    button.setTypeface(KEY_TYPEFACE);
    button.setStateListAnimator(null);
    button.setTextColor(mButtonActiveTextColor);
    button.setShadowLayer(2.5f * density, 0f, 0f, 0xd80b0b0b);
    button.setMinHeight(0);
    button.setMinWidth(0);
    button.setMinimumWidth(0);
    button.setMinimumHeight(0);
    int strokePx = Math.max(1, Math.round(0.7f * density));
    button.setElevation(6f * density);
    GradientDrawable bg = new GradientDrawable();
    bg.setShape(GradientDrawable.RECTANGLE);
    bg.setCornerRadius(10f * density);
    bg.setColor(0xa6161615);
    bg.setStroke(strokePx, 0x8c6da7ec);
    button.setBackground(bg);
    mTmpOverlayRect.set(0, 0, width, height);
    host.offsetDescendantRectToMyCoords(view, mTmpOverlayRect);
    int x = Math.max(0, Math.min(host.getWidth() - width, mTmpOverlayRect.left));
    int y = Math.max(Math.round(4f * density), mTmpOverlayRect.top - height - Math.round(4f * density));
    button.setTranslationX(x);
    button.setTranslationY(y);
    host.addView(button, new FrameLayout.LayoutParams(width, height, Gravity.TOP | Gravity.START));
    mPopupView = button;
  }

  private void dismissPopup() {
    if (mPopupView == null) return;
    if (mPopupView.getParent() instanceof ViewGroup) {
      ((ViewGroup) mPopupView.getParent()).removeView(mPopupView);
    }
    mPopupView = null;
  }

  /** Check whether a {@link VirtualKeyButton} is a {@link SpecialButton}. */
  public boolean isSpecialButton(VirtualKeyButton button) {
    return mSpecialButtonsKeys.contains(button.getKey());
  }

  private Button createSpecialButton(String buttonKey, boolean needUpdate) {
    SpecialButtonState state = mSpecialButtons.get(SpecialButton.valueOf(buttonKey));
    if (state == null) return null;
    state.setIsCreated(true);
    Button button = new Button(getContext(), null, android.R.attr.buttonBarButtonStyle);
    button.setTextColor(state.isActive ? mButtonActiveTextColor : mButtonTextColor);
    if (needUpdate) {
      state.buttons.add(button);
    }
    return button;
  }

  /** General util function to compute the longest column length in a matrix. */
  static int maximumLength(Object[][] matrix) {
    int m = 0;
    for (Object[] row : matrix) m = Math.max(m, row.length);
    return m;
  }

  /**
   * Read whether {@link SpecialButton} registered in {@link #mSpecialButtons} is active or not.
   *
   * @param specialButton The {@link SpecialButton} to read.
   * @param autoSetInActive Set to {@code true} if {@link SpecialButtonState#isActive} should be set
   *     {@code false} if button is not locked.
   * @return Returns {@code null} if button does not exist in {@link #mSpecialButtons}. If button
   *     exists, then returns {@code true} if the button is created in {@link VirtualKeysView} and
   *     is active, otherwise {@code false}.
   */
  @Nullable
  public Boolean readSpecialButton(SpecialButton specialButton, boolean autoSetInActive) {
    SpecialButtonState state = mSpecialButtons.get(specialButton);
    if (state == null) return null;

    return state.consume(autoSetInActive);
  }

  /** The client for the {@link VirtualKeysView}. */
  public interface IVirtualKeysView {

    /**
     * This is called by {@link VirtualKeysView} when a button is clicked. This is also called for
     * {@link #mRepetitiveKeys} and {@link VirtualKeyButton} that have a popup set. However, this is
     * not called for {@link #mSpecialButtons}, whose state can instead be read via a call to {@link
     * #readSpecialButton(SpecialButton, boolean)}.
     *
     * @param view The view that was clicked.
     * @param buttonInfo The {@link VirtualKeyButton} for the button that was clicked. The button
     *     may be a {@link VirtualKeyButton#KEY_MACRO} set which can be checked with a call to
     *     {@link VirtualKeyButton#isMacro()}.
     * @param button The {@link Button} that was clicked.
     */
    void onVirtualKeyButtonClick(View view, VirtualKeyButton buttonInfo, Button button);

    /**
     * This is called by {@link VirtualKeysView} when a button is clicked so that the client can
     * perform any hepatic feedback. This is only called in the {@link Button.OnClickListener} and
     * not for every repeat. Its also called for {@link #mSpecialButtons}.
     *
     * @param view The view that was clicked.
     * @param buttonInfo The {@link VirtualKeyButton} for the button that was clicked.
     * @param button The {@link Button} that was clicked.
     * @return Return {@code true} if the client handled the feedback, otherwise {@code false} so
     *     that {@link VirtualKeysView#performVirtualKeyButtonHapticFeedback(View, VirtualKeyButton,
     *     Button)} can handle it depending on system settings.
     */
    boolean performVirtualKeyButtonHapticFeedback(
        View view, VirtualKeyButton buttonInfo, Button button);
  }
}
