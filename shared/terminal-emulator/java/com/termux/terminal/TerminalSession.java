package com.termux.terminal;

import android.annotation.SuppressLint;
import android.os.Handler;
import android.os.Looper;
import android.os.Message;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;

import java.io.File;
import java.io.FileDescriptor;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * A terminal session, consisting of a process coupled to a terminal interface.
 * <p>
 * The subprocess will be executed by the constructor, and when the size is made known by a call to
 * {@link #updateSize(int, int, int, int)} terminal emulation will begin and threads will be spawned to handle the subprocess I/O.
 * All terminal emulation and callback methods will be performed on the main thread.
 * <p>
 * The child process may be exited forcefully by using the {@link #finishIfRunning()} method.
 * <p>
 * NOTE: The terminal session may outlive the EmulatorView, so be careful with callbacks!
 */
public final class TerminalSession extends TerminalOutput {

    private static final int MSG_NEW_INPUT = 1;
    private static final int MSG_PROCESS_EXITED = 4;
    public static final int COMMAND_NONE = 0, COMMAND_RUNNING = 1, COMMAND_SUCCESS = 2, COMMAND_FAILED = 3, COMMAND_BLOCKED = 4;
    public static final int STATUS_KIND_NONE = 0, STATUS_KIND_PERMISSION = 1, STATUS_KIND_QUESTION = 2, STATUS_KIND_AUTH = 3;
    private int mCommandState = COMMAND_NONE;
    private int mOsc133State = COMMAND_NONE;
    private boolean mProgramStatusActive;
    private int mProgramStatusKind = STATUS_KIND_NONE;
    private int mProgramStatusProgress = -1;
    private String mProgramStatusMessage = "";
    private String mProgramStatusApp = "";
    private String mFallbackTitle;
    private volatile boolean mEmulatorDisposed;

    public int getCommandState() { return mCommandState; }
    public int getProgramStatusKind() { return mProgramStatusKind; }
    public int getProgramStatusProgress() { return mProgramStatusProgress; }
    public String getProgramStatusMessage() { return mProgramStatusMessage; }
    public String getProgramStatusApp() { return mProgramStatusApp; }

    public void setFallbackTitle(String title) {
        String normalized = (title == null || title.isEmpty()) ? null : title;
        if (java.util.Objects.equals(mFallbackTitle, normalized)) return;
        mFallbackTitle = normalized;
        String live = mEmulator == null ? null : mEmulator.getTitle();
        if (live == null || live.isEmpty()) mClient.onTitleChanged(this);
    }

    public void restoreCommandState(int state) {
        if(state<COMMAND_NONE||state>COMMAND_BLOCKED)throw new IllegalArgumentException("Invalid command state");
        mCommandState=state;
        mOsc133State=state==COMMAND_BLOCKED?COMMAND_NONE:state;
        mProgramStatusActive=state==COMMAND_BLOCKED;
        mProgramStatusKind=STATUS_KIND_NONE;
        mProgramStatusProgress=-1;
        mProgramStatusMessage="";
        mProgramStatusApp="";
        mClient.onCommandStateChanged(this);
    }

    public void restoreSemanticState(int state, int kind, int progress, String message, String app) {
        int clampedState = (state < COMMAND_NONE || state > COMMAND_BLOCKED) ? COMMAND_NONE : state;
        int clampedKind = (kind < STATUS_KIND_NONE || kind > STATUS_KIND_AUTH) ? STATUS_KIND_NONE : kind;
        int clampedProgress = (progress < 0 || progress > 100) ? -1 : progress;
        String safeMsg = message == null ? "" : message;
        String safeApp = app == null ? "" : app;
        boolean hasRich = clampedState == COMMAND_BLOCKED || clampedKind != STATUS_KIND_NONE
            || clampedProgress >= 0 || !safeMsg.isEmpty() || !safeApp.isEmpty();
        boolean changed = clampedState != mCommandState || clampedKind != mProgramStatusKind
            || clampedProgress != mProgramStatusProgress || !safeMsg.equals(mProgramStatusMessage)
            || !safeApp.equals(mProgramStatusApp) || hasRich != mProgramStatusActive;
        mCommandState = clampedState;
        mProgramStatusActive = hasRich;
        if (!hasRich) mOsc133State = clampedState;
        mProgramStatusKind = clampedKind;
        mProgramStatusProgress = clampedProgress;
        mProgramStatusMessage = safeMsg;
        mProgramStatusApp = safeApp;
        if (changed) mClient.onCommandStateChanged(this);
    }

    @Override public void onOrientationRequest(int mode) {
        mClient.onOrientationRequest(this, mode);
    }

    @Override public void onRawTouchModeChanged(boolean active) {
        if (mClient != null) mClient.onRawTouchModeChanged(this, active);
    }

    @Override public void onHapticRequest(int durationMs, int strength, int preset) {
        if (mClient != null) mClient.onHapticRequest(this, durationMs, strength, preset);
    }

    @Override public void onAudioPacket(byte[] packet) {
        if (mClient != null) mClient.onAudioPacket(this, packet);
    }

    @Override public void onScaleRequest(int targetCols, int stepPixels) {
        if (mClient != null) mClient.onScaleRequest(this, targetCols, stepPixels);
    }

    @Override public void onImmersiveRequest(boolean portraitImmersive) {
        if (mClient != null) mClient.onImmersiveRequest(this, portraitImmersive);
    }

    @Override public void onCommandState(int exitStatus) {
        if (exitStatus >= 0 && mOsc133State != COMMAND_RUNNING && mCommandState != COMMAND_RUNNING) return;
        int state = exitStatus < 0 ? COMMAND_RUNNING : (exitStatus == 0 ? COMMAND_SUCCESS : COMMAND_FAILED);
        mOsc133State = state;
        if (!mProgramStatusActive && state != mCommandState) {
            mCommandState = state;
            mClient.onCommandStateChanged(this);
        }
    }

    @Override public void onProgramStatus(boolean active, int state, int kind, int progress, String message, String app) {
        if (!active) {
            boolean changed = mProgramStatusActive || mCommandState != mOsc133State
                || mProgramStatusKind != STATUS_KIND_NONE || mProgramStatusProgress != -1
                || !mProgramStatusMessage.isEmpty() || !mProgramStatusApp.isEmpty();
            mProgramStatusActive = false;
            mCommandState = mOsc133State;
            mProgramStatusKind = STATUS_KIND_NONE;
            mProgramStatusProgress = -1;
            mProgramStatusMessage = "";
            mProgramStatusApp = "";
            if (changed) mClient.onCommandStateChanged(this);
            return;
        }
        restoreSemanticState(state, kind, progress, message, app);
        mProgramStatusActive = true;
    }

    public final String mHandle = UUID.randomUUID().toString();

    TerminalEmulator mEmulator;
    private String mInitializationError;
    public String getInitializationError(){return mInitializationError;}

    /**
     * A queue written to from a separate thread when the process outputs, and read by main thread to process by
     * terminal emulator.
     */
    final ByteQueue mProcessToTerminalIOQueue = new ByteQueue(64 * 1024);
    /**
     * A queue written to from the main thread due to user interaction, and read by another thread which forwards by
     * writing to the {@link #mTerminalFileDescriptor}.
     */
    final ByteQueue mTerminalToProcessIOQueue = new ByteQueue(4096, 1024 * 1024);
    /** Buffer to write translate code points into utf8 before writing to mTerminalToProcessIOQueue */
    private final byte[] mUtf8InputBuffer = new byte[5];

    /** Callback which gets notified when a session finishes or changes title. */
    TerminalSessionClient mClient;

    /** The pid of the shell process. 0 if not started and -1 if finished running. */
    volatile int mShellPid;

    /** The exit status of the shell process. Only valid if ${@link #mShellPid} is -1. */
    int mShellExitStatus;

    /**
     * The file descriptor referencing the master half of a pseudo-terminal pair, resulting from calling
     * {@link JNI#createSubprocess(String, String, String[], String[], int[], int, int, int, int)}.
     */
    private int mTerminalFileDescriptor = -1;

    /** Set by the application for user identification of session, not by terminal. */
    public String mSessionName;

    final Handler mMainThreadHandler = new MainThreadHandler();
    private final AtomicBoolean mInputMessagePending=new AtomicBoolean();

    private final String mShellPath;
    private final String mCwd;
    private final String[] mArgs;
    private final String[] mEnv;
    private final Integer mTranscriptRows;


    private static final String LOG_TAG = "TerminalSession";

    @FunctionalInterface
    public interface ProcessTerminator {
        void terminate(int pid) throws ErrnoException;
    }

    private final ProcessTerminator mProcessTerminator;

    /** Metadata/lifetime only. Live terminal bytes use adopted PTY streams. */
    public interface PtyProvider {
        void start(TerminalSession session, int columns, int rows, int cellWidth, int cellHeight);
        void resize(int columns, int rows, int cellWidth, int cellHeight);
        void closeWindow();
        void detach();
        default boolean defersLocalResize() { return false; }
        default void onViewportScrollChanged(int scrollBackRows) {}
    }
    public interface ManagedTransport {
        boolean write(byte[] data, int offset, int count);
        void close();
    }
    private PtyProvider mPtyProvider;
    private int mPtyPixelWidth;

    public int getPtyPixelWidth() {
        return mPtyPixelWidth;
    }
    private TerminalEmulatorFactory mEmulatorFactory;
    private InputStream mExternalInput;
    private java.io.OutputStream mExternalOutput;
    private volatile ManagedTransport mManagedTransport;
    private volatile boolean mExternalDetached;

    public TerminalSession(PtyProvider provider, Integer transcriptRows, TerminalSessionClient client) {
        this(provider, transcriptRows, client, TerminalEmulatorFactory.nativeFactory());
    }

    /** Explicit native factory, also usable by isolated sessions without a local subprocess. */
    public TerminalSession(PtyProvider provider, Integer transcriptRows, TerminalSessionClient client,
                           TerminalEmulatorFactory factory) {
        this("", "", new String[0], new String[0], transcriptRows, client, pid -> {});
        mPtyProvider = java.util.Objects.requireNonNull(provider);
        mEmulatorFactory = java.util.Objects.requireNonNull(factory,"A native terminal factory is required");
    }

    /** Adopt direct PTY streams. No byte serialization, relay or local waitpid. */
    public void attachExternalPty(int pid, InputStream input, java.io.OutputStream output, Runnable release) {
        if (mPtyProvider == null || mExternalInput != null || mExternalDetached) throw new IllegalStateException("PTY cannot be adopted");
        mShellPid = pid;
        mExternalInput = input;
        mExternalOutput = output;
        mClient.setTerminalShellPid(this, pid);
        java.util.concurrent.atomic.AtomicInteger workers = new java.util.concurrent.atomic.AtomicInteger(2);
        Runnable finished = () -> { if (workers.decrementAndGet() == 0) release.run(); };
        new Thread(() -> {
            try {
                byte[] buffer = new byte[16384];
                int count;
                while ((count = input.read(buffer)) > 0) {
                    if (!mProcessToTerminalIOQueue.write(buffer, 0, count)) break;
                    if (mInputMessagePending.compareAndSet(false, true)) mMainThreadHandler.sendEmptyMessage(MSG_NEW_INPUT);
                }
            } catch (IOException ignored) {
            } finally {
                // Keep the incoming queue open until pending UI messages drain
                // its final bytes. Explicit frontend detach closes both queues.
                mTerminalToProcessIOQueue.close();
                try { input.close(); } catch (IOException ignored) {}
                finished.run();
            }
        }, "TermDirectReader[pid=" + pid + "]").start();
        new Thread(() -> {
            try {
                byte[] buffer = new byte[4096];
                int count;
                while ((count = mTerminalToProcessIOQueue.read(buffer, true)) > 0) output.write(buffer, 0, count);
            } catch (IOException ignored) {
            } finally {
                mTerminalToProcessIOQueue.close();
                try { output.close(); } catch (IOException ignored) {}
                finished.run();
            }
        }, "TermDirectWriter[pid=" + pid + "]").start();
        mClient.onSessionFinished(this);
    }

    public void externalProcessExited(int exitCode) {
        mShellPid = -1;
        mShellExitStatus = exitCode;
        mClient.onSessionFinished(this);
    }

    /** Detach this frontend only; the provider keeps the actual shell alive. */
    public void bindManagedTransport(int pid, ManagedTransport transport) {
        if (mPtyProvider == null || mExternalDetached) throw new IllegalStateException("Managed transport unavailable");
        ManagedTransport previous = mManagedTransport;
        mManagedTransport = transport;
        if (previous != null && previous != transport) previous.close();
        mShellPid = pid;
        mClient.setTerminalShellPid(this, pid);
        mClient.onSessionFinished(this);
    }

    public void deliverManagedBytes(byte[] data, int offset, int count) {
        if (mEmulatorDisposed || mEmulator == null || data == null || count <= 0) return;
        byte[] slice = (offset == 0 && count == data.length) ? data : java.util.Arrays.copyOfRange(data, offset, offset + count);
        mEmulator.append(slice, slice.length);
        mClient.onTextChanged(this);
    }

    public void applyManagedResize(int columns, int rows, int cellWidthPixels, int cellHeightPixels) {
        if (mEmulatorDisposed || mEmulator == null) return;
        mEmulator.resize(columns, rows, cellWidthPixels, cellHeightPixels);
        mClient.onTextChanged(this);
    }

    public void notifyViewportScroll(int topRow) {
        if (mPtyProvider != null) mPtyProvider.onViewportScrollChanged(topRow < 0 ? -topRow : 0);
    }

    public void detachExternalPty() {
        if (mPtyProvider == null || mExternalDetached) return;
        mExternalDetached = true;
        mShellPid = -1;
        ManagedTransport managed = mManagedTransport;
        mManagedTransport = null;
        if (managed != null) managed.close();
        mProcessToTerminalIOQueue.close();
        mTerminalToProcessIOQueue.close();
        try { if (mExternalInput != null) mExternalInput.close(); } catch (IOException ignored) {}
        try { if (mExternalOutput != null) mExternalOutput.close(); } catch (IOException ignored) {}
        disposeEmulator();
        mPtyProvider.detach();
    }

    /**
     * Release the session emulator on the owner thread. Wrong-thread calls are rejected before any
     * queue/message state changes so the owner can keep using the session. Idempotent.
     */
    public void disposeEmulator() {
        if (mEmulatorDisposed) return;
        if (mMainThreadHandler != null && Looper.myLooper() != mMainThreadHandler.getLooper())
            throw new IllegalStateException("disposeEmulator must run on the session owner thread");
        mEmulatorDisposed = true;
        mInputMessagePending.set(false);
        mProcessToTerminalIOQueue.close();
        mTerminalToProcessIOQueue.close();
        mMainThreadHandler.removeMessages(MSG_NEW_INPUT);
        if (mEmulator != null) mEmulator.dispose();
    }
    public boolean isEmulatorDisposed() { return mEmulatorDisposed; }

    public TerminalSession(String shellPath, String cwd, String[] args, String[] env, Integer transcriptRows, TerminalSessionClient client) {
        this(shellPath, cwd, args, env, transcriptRows, client, pid -> {
            if (pid > 0) Os.kill(pid, OsConstants.SIGQUIT);
        });
    }

    public TerminalSession(String shellPath, String cwd, String[] args, String[] env, Integer transcriptRows,
                           TerminalSessionClient client, ProcessTerminator processTerminator) {
        this(shellPath, cwd, args, env, transcriptRows, client, processTerminator, TerminalEmulatorFactory.nativeFactory());
    }

    public TerminalSession(String shellPath, String cwd, String[] args, String[] env, Integer transcriptRows,
                           TerminalSessionClient client, ProcessTerminator processTerminator,
                           TerminalEmulatorFactory factory) {
        this.mShellPath = shellPath;
        this.mCwd = cwd;
        this.mArgs = args;
        this.mEnv = env;
        this.mTranscriptRows = transcriptRows;
        this.mClient = client;
        this.mProcessTerminator = java.util.Objects.requireNonNull(processTerminator);
        this.mEmulatorFactory = java.util.Objects.requireNonNull(factory,"A native terminal factory is required");
    }

    /**
     * @param client The {@link TerminalSessionClient} interface implementation to allow
     *               for communication between {@link TerminalSession} and its client.
     */
    public void updateTerminalSessionClient(TerminalSessionClient client) {
        mClient = client;

        if (mEmulator != null)
            mEmulator.updateTerminalSessionClient(client);
    }

    /** Inform the attached pty of the new size and reflow or initialize the emulator. */
    public void updateSize(int columns, int rows, int cellWidthPixels, int cellHeightPixels) {
        updateSize(columns, rows, (float) cellWidthPixels, cellHeightPixels);
    }

    public void updateSize(int columns, int rows, float cellWidth, int cellHeightPixels) {
        int cellWidthPixels = Math.round(cellWidth);
        mPtyPixelWidth = Math.round(columns * cellWidth);
        if (mEmulator == null) {
            startEmulator(columns, rows, cellWidthPixels, cellHeightPixels);
        } else if (mPtyProvider != null) {
            if (!mPtyProvider.defersLocalResize()) mEmulator.resize(columns, rows, cellWidthPixels, cellHeightPixels);
            mPtyProvider.resize(columns, rows, cellWidthPixels, cellHeightPixels);
        } else {
            int fd = mTerminalFileDescriptor;
            if (fd >= 0) JNI.setPtyWindowPixels(fd, rows, columns, mPtyPixelWidth, cellHeightPixels);
            mEmulator.resize(columns, rows, cellWidthPixels, cellHeightPixels);
        }
    }

    /** The terminal title as set through escape sequences or null if none set. */
    public String getTitle() {
        String live = (mEmulator == null) ? null : mEmulator.getTitle();
        return (live != null && !live.isEmpty()) ? live : (mFallbackTitle != null ? mFallbackTitle : live);
    }

    /**
     * Set the terminal emulator's window size and start terminal emulation.
     *
     * @param columns The number of columns in the terminal window.
     * @param rows    The number of rows in the terminal window.
     */
    public void initializeEmulator(int columns, int rows, int cellWidthPixels, int cellHeightPixels) {
        mPtyPixelWidth = columns * cellWidthPixels;
        startEmulator(columns, rows, cellWidthPixels, cellHeightPixels);
    }

    private void startEmulator(int columns, int rows, int cellWidthPixels, int cellHeightPixels) {
        try {
            mEmulator=java.util.Objects.requireNonNull(mEmulatorFactory.create(this,columns,rows,cellWidthPixels,cellHeightPixels,mTranscriptRows,mClient));
            mInitializationError=null;
        } catch(RuntimeException | LinkageError failure){
            mInitializationError=LumaLang.tr("libghostty 初始化失败，切换窗口可重试：","libghostty initialization failed; switch windows to retry: ")+failure.getMessage();
            mClient.onEmulatorError(this,mInitializationError);return;
        }

        if (mPtyProvider != null) {
            mPtyProvider.start(this, columns, rows, cellWidthPixels, cellHeightPixels);
            return;
        }
        int[] processId = new int[1];
        int fd;
        try {
            fd = JNI.createSubprocessPixels(mShellPath, mCwd, mArgs, mEnv, processId, rows, columns, mPtyPixelWidth, cellHeightPixels);
        } catch (RuntimeException e) {
            mTerminalFileDescriptor = -1;
            mShellPid = -1;
            disposeEmulator();
            mEmulator = null;
            throw e;
        }
        if (fd < 0) {
            mTerminalFileDescriptor = -1;
            mShellPid = -1;
            disposeEmulator();
            mEmulator = null;
            throw new IllegalStateException("Unable to create PTY subprocess");
        }
        mTerminalFileDescriptor = fd;
        mShellPid = processId[0];
        mClient.setTerminalShellPid(this, mShellPid);

        final android.os.ParcelFileDescriptor readFd;
        final android.os.ParcelFileDescriptor writeFd;
        try {
            readFd = android.os.ParcelFileDescriptor.fromFd(mTerminalFileDescriptor);
            try { writeFd = android.os.ParcelFileDescriptor.fromFd(mTerminalFileDescriptor); }
            catch (IOException e) { readFd.close(); throw e; }
        } catch (IOException e) {
            int closeFd;
            synchronized (this) {
                closeFd = mTerminalFileDescriptor;
                mTerminalFileDescriptor = -1;
            }
            if (closeFd >= 0) JNI.close(closeFd);
            int pid = mShellPid;
            mShellPid = -1;
            if (pid > 0) {
                try { mProcessTerminator.terminate(pid); } catch (ErrnoException ignored) {}
            }
            disposeEmulator();
            mEmulator = null;
            throw new IllegalStateException("Unable to duplicate PTY", e);
        }

        new Thread("TermSessionInputReader[pid=" + mShellPid + "]") {
            @Override
            public void run() {
                try (InputStream termIn = new android.os.ParcelFileDescriptor.AutoCloseInputStream(readFd)) {
                    final byte[] buffer = new byte[16384];
                    while (true) {
                        int read = termIn.read(buffer);
                        if (read == -1) return;
                        if (!mProcessToTerminalIOQueue.write(buffer, 0, read)) return;
                        if(mInputMessagePending.compareAndSet(false,true))mMainThreadHandler.sendEmptyMessage(MSG_NEW_INPUT);
                    }
                } catch (Exception e) {
                    // Ignore, just shutting down.
                }
            }
        }.start();

        new Thread("TermSessionOutputWriter[pid=" + mShellPid + "]") {
            @Override
            public void run() {
                final byte[] buffer = new byte[4096];
                try (FileOutputStream termOut = new android.os.ParcelFileDescriptor.AutoCloseOutputStream(writeFd)) {
                    while (true) {
                        int bytesToWrite = mTerminalToProcessIOQueue.read(buffer, true);
                        if (bytesToWrite == -1) return;
                        termOut.write(buffer, 0, bytesToWrite);
                    }
                } catch (IOException e) {
                    // Ignore.
                } finally {
                    mTerminalToProcessIOQueue.close();
                }
            }
        }.start();

        new Thread("TermSessionWaiter[pid=" + mShellPid + "]") {
            @Override
            public void run() {
                int processExitCode = JNI.waitFor(mShellPid);
                mMainThreadHandler.sendMessage(mMainThreadHandler.obtainMessage(MSG_PROCESS_EXITED, processExitCode));
            }
        }.start();

    }

    @Override
    public boolean writeChecked(byte[] data, int offset, int count) {
        if (data == null || count <= 0 || mShellPid <= 0) return false;
        ManagedTransport managed = mManagedTransport;
        if (managed != null) return managed.write(data, offset, count);
        return mTerminalToProcessIOQueue.writeNonBlocking(data, offset, count);
    }

    /** Write data to the shell process. */
    @Override
    public void write(byte[] data, int offset, int count) {
        if (data == null || count <= 0 || mShellPid <= 0) return;
        if (!writeChecked(data, offset, count) && mClient != null) {
            mClient.onInputBufferFull(this, count);
        }
    }

    /** Write the Unicode code point to the terminal encoded in UTF-8. */
    public void writeCodePoint(boolean prependEscape, int codePoint) {
        if (codePoint > 1114111 || (codePoint >= 0xD800 && codePoint <= 0xDFFF)) {
            // 1114111 (= 2**16 + 1024**2 - 1) is the highest code point, [0xD800,0xDFFF] is the surrogate range.
            throw new IllegalArgumentException("Invalid code point: " + codePoint);
        }

        int bufferPosition = 0;
        if (prependEscape) mUtf8InputBuffer[bufferPosition++] = 27;

        if (codePoint <= /* 7 bits */0b1111111) {
            mUtf8InputBuffer[bufferPosition++] = (byte) codePoint;
        } else if (codePoint <= /* 11 bits */0b11111111111) {
            /* 110xxxxx leading byte with leading 5 bits */
            mUtf8InputBuffer[bufferPosition++] = (byte) (0b11000000 | (codePoint >> 6));
            /* 10xxxxxx continuation byte with following 6 bits */
            mUtf8InputBuffer[bufferPosition++] = (byte) (0b10000000 | (codePoint & 0b111111));
        } else if (codePoint <= /* 16 bits */0b1111111111111111) {
            /* 1110xxxx leading byte with leading 4 bits */
            mUtf8InputBuffer[bufferPosition++] = (byte) (0b11100000 | (codePoint >> 12));
            /* 10xxxxxx continuation byte with following 6 bits */
            mUtf8InputBuffer[bufferPosition++] = (byte) (0b10000000 | ((codePoint >> 6) & 0b111111));
            /* 10xxxxxx continuation byte with following 6 bits */
            mUtf8InputBuffer[bufferPosition++] = (byte) (0b10000000 | (codePoint & 0b111111));
        } else { /* We have checked codePoint <= 1114111 above, so we have max 21 bits = 0b111111111111111111111 */
            /* 11110xxx leading byte with leading 3 bits */
            mUtf8InputBuffer[bufferPosition++] = (byte) (0b11110000 | (codePoint >> 18));
            /* 10xxxxxx continuation byte with following 6 bits */
            mUtf8InputBuffer[bufferPosition++] = (byte) (0b10000000 | ((codePoint >> 12) & 0b111111));
            /* 10xxxxxx continuation byte with following 6 bits */
            mUtf8InputBuffer[bufferPosition++] = (byte) (0b10000000 | ((codePoint >> 6) & 0b111111));
            /* 10xxxxxx continuation byte with following 6 bits */
            mUtf8InputBuffer[bufferPosition++] = (byte) (0b10000000 | (codePoint & 0b111111));
        }
        write(mUtf8InputBuffer, 0, bufferPosition);
    }

    public TerminalEmulator getEmulator() {
        return mEmulator;
    }

    /** Route one physical/virtual key through the live native encoder. */
    public byte[] encodeKey(int key, int action, int mods, int consumedMods, byte[] utf8,
                            int unshiftedCodepoint, boolean composing) {
        TerminalEmulator emulator = mEmulator;
        return emulator == null ? null : emulator.encodeKey(key, action, mods, consumedMods, utf8,
            unshiftedCodepoint, composing);
    }

    public boolean isKeyboardProtocolActive() {
        TerminalEmulator emulator = mEmulator;
        return emulator != null && emulator.isKeyboardProtocolActive();
    }

    /** Notify the {@link #mClient} that the screen has changed. */
    @Override public void onScreenChanged() { notifyScreenUpdate(); }

    protected void notifyScreenUpdate() {
        if (mEmulatorDisposed) return;
        mClient.onTextChanged(this);
    }

    /** Reset state for terminal emulator state. */
    public void reset() {
        if (mEmulator == null) return;
        mEmulator.reset();
        notifyScreenUpdate();
    }

    /** Stop the session through its backend's existing termination policy. */
    public void finishIfRunning() {
        if (mPtyProvider != null) { mPtyProvider.closeWindow(); return; }
        if (mShellPid > 0) {
            try {
                // The default PRoot policy uses SIGQUIT so its tracee cleanup runs.
                mProcessTerminator.terminate(mShellPid);
            } catch (ErrnoException e) {
                Logger.logWarn(mClient, LOG_TAG, "Failed stopping terminal process: " + e.getMessage());
            }
        }
    }

    /** Cleanup resources when the process exits. */
    void cleanupResources(int exitStatus) {
        int fd;
        synchronized (this) {
            mShellPid = -1;
            mShellExitStatus = exitStatus;
            fd = mTerminalFileDescriptor;
            mTerminalFileDescriptor = -1;
        }

        // Stop the reader and writer threads, and close the I/O streams
        mTerminalToProcessIOQueue.close();
        mProcessToTerminalIOQueue.close();
        if (fd >= 0) JNI.close(fd);
    }

    @Override
    public void titleChanged(String oldTitle, String newTitle) {
        mClient.onTitleChanged(this);
    }

    public synchronized boolean isRunning() {
        return mShellPid != -1;
    }

    /** Only valid if not {@link #isRunning()}. */
    public synchronized int getExitStatus() {
        return mShellExitStatus;
    }

    @Override
    public void onCopyTextToClipboard(String text) {
        mClient.onCopyTextToClipboard(this, text);
    }

    @Override
    public void onPasteTextFromClipboard() {
        mClient.onPasteTextFromClipboard(this);
    }

    @Override
    public void onBell() {
        mClient.onBell(this);
    }

    @Override
    public void onColorsChanged() {
        mClient.onColorsChanged(this);
    }

    public int getPid() {
        return mShellPid;
    }

    /** Returns the shell's working directory or null if it was unavailable. */
    public String getCwd() {
        if (mEmulator != null && mEmulator.getWorkingDirectory() != null) {
            String raw = mEmulator.getWorkingDirectory();
            try { java.net.URI uri = java.net.URI.create(raw); if ("file".equals(uri.getScheme())) return uri.getPath(); }
            catch (IllegalArgumentException ignored) {}
            return raw;
        }
        if (mShellPid < 1) {
            return null;
        }
        try {
            final String cwdSymlink = String.format("/proc/%s/cwd/", mShellPid);
            String outputPath = new File(cwdSymlink).getCanonicalPath();
            String outputPathWithTrailingSlash = outputPath;
            if (!outputPath.endsWith("/")) {
                outputPathWithTrailingSlash += '/';
            }
            if (!cwdSymlink.equals(outputPathWithTrailingSlash)) {
                return outputPath;
            }
        } catch (IOException | SecurityException e) {
            Logger.logStackTraceWithMessage(mClient, LOG_TAG, "Error getting current directory", e);
        }
        return null;
    }

    @SuppressLint("HandlerLeak")
    class MainThreadHandler extends Handler {

        final byte[] mReceiveBuffer = new byte[64 * 1024];

        @Override
        public void handleMessage(Message msg) {
            if (mEmulatorDisposed) {
                // A closed NoRoot window still owns its PTY until waitpid reports exit.
                if (msg.what == MSG_PROCESS_EXITED) cleanupResources((Integer) msg.obj);
                return;
            }
            if(msg.what==MSG_NEW_INPUT)mInputMessagePending.set(false);
            int bytesRead = mProcessToTerminalIOQueue.read(mReceiveBuffer, false);
            if (bytesRead > 0) {
                mEmulator.append(mReceiveBuffer, bytesRead);
                notifyScreenUpdate();
            }

            if (msg.what == MSG_PROCESS_EXITED) {
                mCommandState = COMMAND_FAILED;
                int exitCode = (Integer) msg.obj;
                cleanupResources(exitCode);

                String exitDescription = "\r\n[Process completed";
                if (exitCode > 0) {
                    // Non-zero process exit.
                    exitDescription += " (code " + exitCode + ")";
                } else if (exitCode < 0) {
                    // Negated signal.
                    exitDescription += " (signal " + (-exitCode) + ")";
                }
                exitDescription += " - press Enter]";

                byte[] bytesToWrite = exitDescription.getBytes(StandardCharsets.UTF_8);
                mEmulator.append(bytesToWrite, bytesToWrite.length);
                notifyScreenUpdate();

                mClient.onSessionFinished(TerminalSession.this);
            }
        }

    }

}
