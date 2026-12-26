package com.termux.terminal;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

/**
 * The interface for communication between {@link TerminalSession} and its client. It is used to
 * send callbacks to the client when {@link TerminalSession} changes or for sending other
 * back data to the client like logs.
 */
public interface TerminalSessionClient {

    void onTextChanged(@NonNull TerminalSession changedSession);

    default void onEmulatorError(TerminalSession session,String message){logError("TerminalSession",message);}

    default void onInputBufferFull(@NonNull TerminalSession session, int rejectedBytes) {
        logWarn("TerminalSession", "Input buffer full; rejected " + rejectedBytes + " bytes");
    }

    void onTitleChanged(@NonNull TerminalSession changedSession);

    interface AudioController {
        void handlePacket(@NonNull TerminalSession session, @NonNull byte[] packet);
        void setForegroundSession(@Nullable TerminalSession session);
        void closeSession(@NonNull TerminalSession session);
        void shutdown();
    }

    default void onOrientationRequest(@NonNull TerminalSession session, int mode) {}

    default void onRawTouchModeChanged(@NonNull TerminalSession session, boolean active) {}

    default void onHapticRequest(@NonNull TerminalSession session, int durationMs, int strength, int preset) {}

    default void onAudioPacket(@NonNull TerminalSession session, byte[] packet) {}

    default void onScaleRequest(@NonNull TerminalSession session, int targetCols, int stepPixels) {}

    default void onImmersiveRequest(@NonNull TerminalSession session, boolean portraitImmersive) {}

    default void onCommandStateChanged(@NonNull TerminalSession session) {}

    void onSessionFinished(@NonNull TerminalSession finishedSession);

    void onCopyTextToClipboard(@NonNull TerminalSession session, String text);

    void onPasteTextFromClipboard(@Nullable TerminalSession session);

    void onBell(@NonNull TerminalSession session);

    void onColorsChanged(@NonNull TerminalSession session);

    void onTerminalCursorStateChange(boolean state);

    void setTerminalShellPid(@NonNull TerminalSession session, int pid);



    Integer getTerminalCursorStyle();



    void logError(String tag, String message);

    void logWarn(String tag, String message);

    void logInfo(String tag, String message);

    void logDebug(String tag, String message);

    void logVerbose(String tag, String message);

    void logStackTraceWithMessage(String tag, String message, Exception e);

    void logStackTrace(String tag, Exception e);

}
