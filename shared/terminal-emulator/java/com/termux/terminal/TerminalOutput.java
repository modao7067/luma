package com.termux.terminal;

import java.nio.charset.StandardCharsets;

/** A client which receives callbacks from events triggered by feeding input to a {@link TerminalEmulator}. */
public abstract class TerminalOutput {

    /** Write a string using the UTF-8 encoding to the terminal client. */
    public final void write(String data) {
        if (data == null) return;
        byte[] bytes = data.getBytes(StandardCharsets.UTF_8);
        write(bytes, 0, bytes.length);
    }

    /** Write bytes to the terminal client. */
    public abstract void write(byte[] data, int offset, int count);

    public boolean writeChecked(byte[] data, int offset, int count) {
        write(data, offset, count);
        return true;
    }

    /** Notify the terminal client that the terminal title has changed. */
    public abstract void titleChanged(String oldTitle, String newTitle);

    /** Shell integration events: -1 starts a top-level command, otherwise its exit status. */
    public void onOrientationRequest(int mode) {}

    public void onCommandState(int exitStatus) {}

    public void onProgramStatus(boolean active, int state, int kind, int progress, String message, String app) {}

    public void onRawTouchModeChanged(boolean active) {}

    public void onHapticRequest(int durationMs, int strength, int preset) {}

    public void onAudioPacket(byte[] packet) {}

    public void onScaleRequest(int targetCols, int stepPixels) {}

    public void onImmersiveRequest(boolean portraitImmersive) {}

    /** Notify the terminal client that text should be copied to clipboard. */
    public abstract void onCopyTextToClipboard(String text);

    /** Notify the terminal client that text should be pasted from clipboard. */
    public abstract void onPasteTextFromClipboard();

    /** Notify the terminal client that a bell character (ASCII 7, bell, BEL, \a, ^G)) has been received. */
    public abstract void onBell();

    public abstract void onColorsChanged();

    /** Engine timers can publish a newly committed frame without receiving more PTY bytes. */
    public void onScreenChanged() {}

}
