package com.termux.view;

import android.content.Context;

public final class TerminalExtraKeysPrefs {
    private static final String COMPACT_MARKER = "terminal-extra-keys-loose.disabled";

    private TerminalExtraKeysPrefs() {}

    public static boolean isCompact(Context context) {
        return !DisabledMarkerPrefs.isEnabled(context.getFilesDir(), COMPACT_MARKER);
    }

    public static void setCompact(Context context, boolean compact) {
        DisabledMarkerPrefs.setEnabled(context.getFilesDir(), COMPACT_MARKER, !compact);
    }
}
