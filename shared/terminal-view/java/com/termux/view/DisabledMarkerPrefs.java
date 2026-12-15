package com.termux.view;

import java.io.File;
import java.io.IOException;

final class DisabledMarkerPrefs {
    private DisabledMarkerPrefs() {}

    static boolean isEnabled(File filesDir, String markerName) {
        return filesDir == null || !new File(filesDir, markerName).isFile();
    }

    static void setEnabled(File filesDir, String markerName, boolean enabled) {
        if (filesDir == null) return;
        File marker = new File(filesDir, markerName);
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
}
