package io.github.modao7067.luma.root;

import android.content.Context;
import android.content.ContextWrapper;
import android.content.SharedPreferences;
import android.content.res.Configuration;
import android.graphics.Insets;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.widget.LinearLayout;
import com.termux.terminal.TerminalSession;
import com.termux.view.TerminalView;
import io.github.modao7067.luma.root.keys.VirtualKeysView;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;

public final class PhoneChromeCheck {
    private static void check(boolean condition, String label) {
        if (!condition) throw new AssertionError(label);
    }

    private static void size(View view) {
        view.measure(View.MeasureSpec.makeMeasureSpec(2772, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(1272, View.MeasureSpec.EXACTLY));
        view.layout(0, 0, 2772, 1272);
    }

    public static void run(TerminalView terminal, TerminalSession session) throws Exception {
        Configuration config = new Configuration();
        config.orientation = Configuration.ORIENTATION_LANDSCAPE;
        for (int sw : new int[]{0, 411, 599, 600, 800}) {
            config.smallestScreenWidthDp = sw;
            boolean phone = sw > 0 && sw < 600;
            check(LumaUi.phoneFullscreen(config, false, false) == phone, "orientation eligibility");
            check(LumaUi.isPhoneImmersiveLandscape(config, false, false) == phone, "landscape " + sw);
            check(!LumaUi.isPhoneImmersiveLandscape(config, true, false)
                && !LumaUi.phoneFullscreen(config, false, true), "PC/multiwindow");
        }
        config.smallestScreenWidthDp = 411;
        for (int type : new int[]{Configuration.UI_MODE_TYPE_TELEVISION, Configuration.UI_MODE_TYPE_CAR, Configuration.UI_MODE_TYPE_DESK}) {
            config.uiMode = type;
            check(!LumaUi.phoneFullscreen(config, false, false), "excluded UI mode");
        }
        config.uiMode = Configuration.UI_MODE_TYPE_NORMAL;
        config.orientation = Configuration.ORIENTATION_PORTRAIT;
        check(!LumaUi.isPhoneImmersiveLandscape(config, false, false), "portrait");
        Context context = new ContextWrapper(terminal.getContext()) {
            @Override public SharedPreferences getSharedPreferences(String name, int mode) {
                return (SharedPreferences) Proxy.newProxyInstance(getClassLoader(), new Class[]{SharedPreferences.class},
                    (p, m, args) -> args[1]);
            }
            @Override public ClassLoader getClassLoader() { return PhoneChromeCheck.class.getClassLoader(); }
        };
        LinearLayout content = new LinearLayout(context);
        content.setOrientation(LinearLayout.VERTICAL);
        View header = new View(context);
        VirtualKeysView keys = new VirtualKeysView(context, null);
        content.addView(header, -1, 70);
        content.addView(terminal, new LinearLayout.LayoutParams(-1, 0, 1));
        content.addView(keys, -1, 160);
        Method create = keys.getClass().getDeclaredMethod("arrowPad");
        create.setAccessible(true);
        Object pad = create.invoke(keys);
        LinearLayout panel = new LinearLayout(context);
        for (String name : new String[]{"open", "panel"}) {
            Field f = pad.getClass().getDeclaredField(name);
            f.setAccessible(true);
            f.set(pad, name.equals("open") ? Boolean.TRUE : panel);
        }
        WindowManager.LayoutParams attrs = new WindowManager.LayoutParams();
        attrs.softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE;
        LumaUi.PhoneChrome chrome = new LumaUi.PhoneChrome(attrs, content, header, keys, () -> {});
        WindowInsets normal = new WindowInsets.Builder().setInsets(WindowInsets.Type.systemBars(), Insets.of(5, 48, 8, 30)).build();
        WindowInsets ime = new WindowInsets.Builder(normal).setInsets(WindowInsets.Type.ime(), Insets.of(0, 0, 0, 520))
            .setVisible(WindowInsets.Type.ime(), true).build();
        chrome.update(true, attrs);
        check((attrs.softInputMode & WindowManager.LayoutParams.SOFT_INPUT_MASK_ADJUST) == WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING, "adjust nothing");
        check(header.getVisibility() == View.GONE && keys.getVisibility() == View.GONE && panel.getVisibility() == View.GONE
            && !keys.dismissOverlays(), "suppression");
        int[] back = {0};
        for (WindowInsets insets : new WindowInsets[]{normal, ime, normal}) {
            content.dispatchApplyWindowInsets(insets);
            size(content);
            check(content.getPaddingLeft() + content.getPaddingTop() + content.getPaddingRight() + content.getPaddingBottom() == 0, "zero padding");
            check(terminal.getHeight() == 1272 && session.getEmulator().mRows == 50, "stable PTY rows " + session.getEmulator().mRows);
            check(chrome.handleKeyboardBack(insets, () -> back[0]++, () -> back[0]--), "back consumed");
            check(back[0] == (insets == ime ? 0 : 1), "back action");
        }
        chrome.update(false, attrs);
        content.dispatchApplyWindowInsets(ime);
        check(header.getVisibility() == View.VISIBLE && keys.getVisibility() == View.VISIBLE && panel.getVisibility() == View.VISIBLE
            && keys.dismissOverlays(), "restore pad and header");
        check(!chrome.handleKeyboardBack(normal, () -> {}, () -> {}) && content.getPaddingBottom() == 520
            && attrs.softInputMode == WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE, "restore portrait");
        System.out.println("PASS phone chrome, tablet/multiwindow exclusion, D-Pad, Back and 520px IME with 1272px/50 rows");
    }
}
