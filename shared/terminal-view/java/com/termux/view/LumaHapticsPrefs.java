package com.termux.view;

import android.content.Context;
import android.view.View;

import java.io.File;
import java.io.IOException;

public final class LumaHapticsPrefs {
    private static final String DISABLED_MARKER = "luma-haptics.disabled";

    public interface Performer {
        boolean perform(int feedbackConstant);
    }

    private LumaHapticsPrefs() {}

    public static boolean isEnabled(Context context) {
        return context == null || isEnabled(context.getFilesDir());
    }

    public static boolean isEnabled(File filesDir) {
        return filesDir == null || !markerFile(filesDir).isFile();
    }

    public static void setEnabled(Context context, boolean enabled) {
        if (context == null) return;
        setEnabled(context.getFilesDir(), enabled);
    }

    public static void setEnabled(File filesDir, boolean enabled) {
        if (filesDir == null) return;
        File marker = markerFile(filesDir);
        if (enabled) {
            if (marker.exists()) {
                marker.delete();
            }
            return;
        }
        if (!marker.exists()) {
            try {
                File parent = marker.getParentFile();
                if (parent != null && !parent.exists()) {
                    parent.mkdirs();
                }
                marker.createNewFile();
            } catch (IOException ignored) {
            }
        }
    }

    public static boolean performIfEnabled(View view, int feedbackConstant) {
        if (view == null) return false;
        Context context = view.getContext();
        File filesDir = context == null ? null : context.getFilesDir();
        return performIfEnabled(filesDir, feedbackConstant, view::performHapticFeedback);
    }

    public static boolean performIfEnabled(File filesDir, int feedbackConstant, Performer performer) {
        if (performer == null || !isEnabled(filesDir)) return false;
        return performer.perform(feedbackConstant);
    }

    private static File markerFile(File filesDir) {
        return new File(filesDir, DISABLED_MARKER);
    }
}
