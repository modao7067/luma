package com.termux.view;

import android.content.Context;

public final class TerminalCursorTrailPrefs {
    private static final String DISABLED_MARKER = "terminal-cursor-trail.disabled";

    private TerminalCursorTrailPrefs() {}

    public static boolean isEnabled(Context context) {
        return DisabledMarkerPrefs.isEnabled(context.getFilesDir(), DISABLED_MARKER);
    }

    public static void setEnabled(Context context, boolean enabled) {
        DisabledMarkerPrefs.setEnabled(context.getFilesDir(), DISABLED_MARKER, enabled);
    }
}
