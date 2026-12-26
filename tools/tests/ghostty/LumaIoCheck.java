package com.termux.view;

import android.view.InputDevice;
import android.view.MotionEvent;
import android.view.View;

import androidx.annotation.NonNull;

import com.termux.terminal.TerminalEmulator;
import com.termux.terminal.TerminalSession;
import com.termux.terminal.TerminalSessionClient;

import io.github.modao7067.luma.ghostty.GhosttyNative;
import io.github.modao7067.luma.ghostty.GhosttyTerminalEmulator;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.List;
import java.util.zip.Deflater;

public final class LumaIoCheck {
    private static void check(boolean ok, String label) {
        RgbDotsCheck.check(ok, "LumaIo: " + label);
    }

    private static void feed(TerminalSession session, String text) {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        session.getEmulator().append(bytes, bytes.length);
    }

    private static byte[] ascii(String text) {
        return text.getBytes(StandardCharsets.US_ASCII);
    }

    private static byte[] deflate(byte[] raw) {
        Deflater deflater = new Deflater(1);
        deflater.setInput(raw);
        deflater.finish();
        ByteArrayOutputStream out = new ByteArrayOutputStream(raw.length + 64);
        byte[] buf = new byte[4096];
        while (!deflater.finished()) {
            int n = deflater.deflate(buf);
            if (n <= 0) throw new AssertionError("deflater stalled");
            out.write(buf, 0, n);
        }
        deflater.end();
        return out.toByteArray();
    }

    private static final class RecordingClient implements TerminalSessionClient {
        final List<Boolean> rawTouchEvents = new ArrayList<>();
        final List<int[]> hapticEvents = new ArrayList<>();
        final List<String> audioPackets = new ArrayList<>();
        final List<int[]> scaleEvents = new ArrayList<>();

        @Override public void onTextChanged(@NonNull TerminalSession changedSession) {}
        @Override public void onTitleChanged(@NonNull TerminalSession changedSession) {}
        @Override public void onSessionFinished(@NonNull TerminalSession finishedSession) {}
        @Override public void onCopyTextToClipboard(@NonNull TerminalSession session, String text) {}
        @Override public void onPasteTextFromClipboard(TerminalSession session) {}
        @Override public void onBell(@NonNull TerminalSession session) {}
        @Override public void onColorsChanged(@NonNull TerminalSession session) {}
        @Override public void onTerminalCursorStateChange(boolean state) {}
        @Override public void setTerminalShellPid(@NonNull TerminalSession session, int pid) {}
        @Override public Integer getTerminalCursorStyle() { return 0; }
        @Override public void logError(String tag, String message) {}
        @Override public void logWarn(String tag, String message) {}
        @Override public void logInfo(String tag, String message) {}
        @Override public void logDebug(String tag, String message) {}
        @Override public void logVerbose(String tag, String message) {}
        @Override public void logStackTraceWithMessage(String tag, String message, Exception e) {}
        @Override public void logStackTrace(String tag, Exception e) {}

        @Override
        public void onRawTouchModeChanged(@NonNull TerminalSession session, boolean active) {
            rawTouchEvents.add(active);
        }

        @Override
        public void onHapticRequest(@NonNull TerminalSession session, int durationMs, int strength, int preset) {
            hapticEvents.add(new int[]{durationMs, strength, preset});
        }

        @Override
        public void onAudioPacket(@NonNull TerminalSession session, byte[] packet) {
            audioPackets.add(new String(packet, StandardCharsets.US_ASCII));
        }

        @Override
        public void onScaleRequest(@NonNull TerminalSession session, int targetCols, int stepPixels) {
            scaleEvents.add(new int[]{targetCols, stepPixels});
        }
    }

    private static TerminalSession recordedSession(RecordingClient client) throws Exception {
        TerminalSession s = new TerminalSession(
            new ViewViewportCheck.Provider(), 1000, client, GhosttyTerminalEmulator::new);
        s.initializeEmulator(80, 24, 12, 24);
        ViewViewportCheck.setShellPid(s);
        return s;
    }

    static void verifyMediaResume(String fixtures) throws Exception {
        RecordingClient client = new RecordingClient();
        TerminalSession session = recordedSession(client);
        GhosttyTerminalEmulator emu = RgbDotsCheck.core(session);
        long handle = emu.adapter().handle();
        byte[] snapshot = Files.readAllBytes(Path.of(fixtures, "resume.ghostsnp"));
        long pipe = GhosttyNative.snapStreamCreate();
        check(GhosttyNative.snapStreamPush(pipe, snapshot, 0, snapshot.length) >= 0, "media snapshot pushed");
        client.audioPackets.clear();
        client.scaleEvents.clear();
        check(emu.applyServerSnapshotReady(pipe, 80, 24, 8, 15, 0, null, null, null,
            () -> GhosttyNative.snapStreamRelease(pipe)), "media ready");
        check(emu.isRawTouchActive() && client.hapticEvents.isEmpty(), "touch restored without haptic replay");
        check(client.scaleEvents.size() == 3
            && client.scaleEvents.get(0)[0] == 0 && client.scaleEvents.get(0)[1] == 0
            && client.scaleEvents.get(1)[0] == (120 | 0x10000) && client.scaleEvents.get(1)[1] == 0
            && client.scaleEvents.get(2)[0] == -1 && client.scaleEvents.get(2)[1] == 1,
            "temporary scale restored from snapshot with aligned cols and delta");
        client.scaleEvents.clear();
        check(client.audioPackets.equals(Arrays.asList("v=1,a=a,o=close,i=0",
            "v=1,a=a,o=open,i=1,r=48000,c=2,f=s16le,v=35", "v=1,a=a,o=pause,i=1")),
            "restored active audio configuration only: " + client.audioPackets);
        LumaAudioEngine audio = new LumaAudioEngine(FakeAudioSink::new);
        try {
            for (String packet : client.audioPackets) {
                audio.processPacket(session, ascii(packet));
            }
            feed(session, "\033_Lv=1,a=a,o=data,i=1;AQIDBA==\033\\");
            check(audio.processPacket(session, ascii(client.audioPackets.get(3)))
                && audio.queuedBytesForStream(session, 1) == 4, "restored stream accepts fresh PCM only");
        } finally {
            audio.shutdown();
        }
        feed(session, Files.readString(Path.of(fixtures, "resume-tail.bin")));
        byte[] next = RgbDotsCheck.makeVideoFrame(1, 1, "2x4", 17);
        feed(session, RgbDotsCheck.encodeLumaAction("f", 1, 1, 1, "2x4", next, true, 7));
        var step = GhosttyTerminalEmulator.class.getDeclaredMethod("stepSnapshotHydration");
        step.setAccessible(true);
        for (int i = 0; i < 100 && emu.isHydratingHistory(); i++) step.invoke(emu);
        check(!emu.isHydratingHistory(), "media hydration finished");
        long[] images = GhosttyNative.imagePlacements(handle);
        check(images[1] == 2, "split first frame produces exactly one new placement");
        byte[] expected = new byte[3840];
        Arrays.fill(expected, (byte) 51);
        boolean kept = false;
        boolean resumed = false;
        for (int i = 2; i < images.length; i += 16) {
            byte[] data = GhosttyNative.imageRawBytes(handle, (int) images[i]);
            kept |= Arrays.equals(data, next);
            resumed |= Arrays.equals(data, expected);
        }
        check(kept && resumed, "live update wins over pending pixels; partial placement resumes byte-exactly");
        feed(session, "\033[!p");
        check(!emu.isRawTouchActive(), "soft reset still clears restored touch");
        check(client.scaleEvents.size() == 1
            && client.scaleEvents.get(0)[0] == 0 && client.scaleEvents.get(0)[1] == 0,
            "soft reset clears restored temporary scale");
        session.disposeEmulator();
    }

    private static MotionEvent multiEvent(long downTime, long eventTime, int action,
                                          int[] ids, float[] xs, float[] ys) {
        int n = ids.length;
        MotionEvent.PointerProperties[] props = new MotionEvent.PointerProperties[n];
        MotionEvent.PointerCoords[] coords = new MotionEvent.PointerCoords[n];
        for (int i = 0; i < n; i++) {
            props[i] = new MotionEvent.PointerProperties();
            props[i].id = ids[i];
            props[i].toolType = MotionEvent.TOOL_TYPE_FINGER;
            coords[i] = new MotionEvent.PointerCoords();
            coords[i].x = xs[i];
            coords[i].y = ys[i];
            coords[i].pressure = 1f;
            coords[i].size = 1f;
        }
        return MotionEvent.obtain(downTime, eventTime, action, n, props, coords,
            0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0);
    }

    private static void verifyRawMultiTouch() throws Exception {
        RecordingClient client = new RecordingClient();
        TerminalSession s = recordedSession(client);
        TerminalView v = RgbDotsCheck.makeSizedView(s, 20, 400, 300);
        GhosttyTerminalEmulator emu = (GhosttyTerminalEmulator) s.getEmulator();
        long handle = emu.adapter().handle();

        check(!emu.isRawTouchActive() && !GhosttyNative.rawTouchActive(handle) && !v.isRawTouchActive(),
            "raw touch defaults to false");

        ViewViewportCheck.clickReplies(s);
        feed(s, "\033_Lv=1,a=m,e=2\033\\\033_Lv=1,a=m,e=1,x=1\033\\");
        check(!emu.isRawTouchActive() && client.rawTouchEvents.isEmpty() && ViewViewportCheck.clickReplies(s).isEmpty(),
            "invalid a=m packets ignored with no echo");

        feed(s, "\033_Lv=1,a=m,e=1\033\\");
        check(emu.isRawTouchActive() && GhosttyNative.rawTouchActive(handle) && v.isRawTouchActive()
            && client.rawTouchEvents.size() == 1 && client.rawTouchEvents.get(0)
            && ViewViewportCheck.clickReplies(s).isEmpty(),
            "a=m,e=1 enables raw touch and notifies client");

        int gridW = Math.max(1, Math.round(emu.mColumns * v.mRenderer.mFontWidth));
        int gridH = Math.max(1, emu.mRows * v.mRenderer.mFontLineSpacing);
        int topInset = v.mRenderer.mFontLineSpacingAndAscent;

        MotionEvent down0 = multiEvent(100, 100, MotionEvent.ACTION_DOWN,
            new int[]{0}, new float[]{50.4f}, new float[]{topInset + 40.9f});
        v.onTouchEvent(down0);
        down0.recycle();
        check(("\033_Lv=1,a=u,p=0,s=d,x=50,y=40,w=" + gridW + ",h=" + gridH + "\033\\")
            .equals(ViewViewportCheck.clickReplies(s)), "ACTION_DOWN emits exact a=u s=d");

        MotionEvent down1 = multiEvent(100, 108,
            MotionEvent.ACTION_POINTER_DOWN | (1 << MotionEvent.ACTION_POINTER_INDEX_SHIFT),
            new int[]{0, 1}, new float[]{50.4f, -12f}, new float[]{topInset + 40.9f, topInset + gridH + 50f});
        v.onTouchEvent(down1);
        down1.recycle();
        check(("\033_Lv=1,a=u,p=1,s=d,x=0,y=" + (gridH - 1) + ",w=" + gridW + ",h=" + gridH + "\033\\")
            .equals(ViewViewportCheck.clickReplies(s)), "ACTION_POINTER_DOWN clamps OOB coords and emits s=d");

        MotionEvent moveSame = multiEvent(100, 112, MotionEvent.ACTION_MOVE,
            new int[]{0, 1}, new float[]{50.8f, 0.2f}, new float[]{topInset + 40.1f, topInset + gridH + 10f});
        v.onTouchEvent(moveSame);
        moveSame.recycle();
        check(ViewViewportCheck.clickReplies(s).isEmpty(), "unchanged ACTION_MOVE coalesced with zero output");

        MotionEvent moveBoth = multiEvent(100, 116, MotionEvent.ACTION_MOVE,
            new int[]{0, 1}, new float[]{62.2f, 120.7f}, new float[]{topInset + 48.0f, topInset + 90.5f});
        v.onTouchEvent(moveBoth);
        moveBoth.recycle();
        String expectedBatch = "\033_Lv=1,a=u,p=0,s=m,x=62,y=48,w=" + gridW + ",h=" + gridH + "\033\\"
            + "\033_Lv=1,a=u,p=1,s=m,x=120,y=90,w=" + gridW + ",h=" + gridH + "\033\\";
        check(expectedBatch.equals(ViewViewportCheck.clickReplies(s)), "ACTION_MOVE batches both pointers in one write");

        MotionEvent moveOne = multiEvent(100, 120, MotionEvent.ACTION_MOVE,
            new int[]{0, 1}, new float[]{62.0f, 125.0f}, new float[]{topInset + 48.0f, topInset + 90.0f});
        v.onTouchEvent(moveOne);
        moveOne.recycle();
        check(("\033_Lv=1,a=u,p=1,s=m,x=125,y=90,w=" + gridW + ",h=" + gridH + "\033\\")
            .equals(ViewViewportCheck.clickReplies(s)), "ACTION_MOVE emits only changed pointer");

        MotionEvent up1 = multiEvent(100, 128,
            MotionEvent.ACTION_POINTER_UP | (1 << MotionEvent.ACTION_POINTER_INDEX_SHIFT),
            new int[]{0, 1}, new float[]{62.0f, 125.0f}, new float[]{topInset + 48.0f, topInset + 90.0f});
        v.onTouchEvent(up1);
        up1.recycle();
        check(("\033_Lv=1,a=u,p=1,s=u,x=125,y=90,w=" + gridW + ",h=" + gridH + "\033\\")
            .equals(ViewViewportCheck.clickReplies(s)), "ACTION_POINTER_UP emits s=u");

        MotionEvent up0 = multiEvent(100, 136, MotionEvent.ACTION_UP,
            new int[]{0}, new float[]{62.0f}, new float[]{topInset + 48.0f});
        v.onTouchEvent(up0);
        up0.recycle();
        check(("\033_Lv=1,a=u,p=0,s=u,x=62,y=48,w=" + gridW + ",h=" + gridH + "\033\\")
            .equals(ViewViewportCheck.clickReplies(s)), "ACTION_UP emits s=u");

        MotionEvent d0 = multiEvent(200, 200, MotionEvent.ACTION_DOWN,
            new int[]{2}, new float[]{10f}, new float[]{topInset + 10f});
        MotionEvent d1 = multiEvent(200, 204,
            MotionEvent.ACTION_POINTER_DOWN | (1 << MotionEvent.ACTION_POINTER_INDEX_SHIFT),
            new int[]{2, 5}, new float[]{10f, 20f}, new float[]{topInset + 10f, topInset + 20f});
        v.onTouchEvent(d0);
        v.onTouchEvent(d1);
        d0.recycle();
        d1.recycle();
        ViewViewportCheck.clickReplies(s);
        MotionEvent cancel = multiEvent(200, 208, MotionEvent.ACTION_CANCEL,
            new int[]{2, 5}, new float[]{11f, 21f}, new float[]{topInset + 12f, topInset + 22f});
        v.onTouchEvent(cancel);
        cancel.recycle();
        String cancelOut = ViewViewportCheck.clickReplies(s);
        check(cancelOut.contains("\033_Lv=1,a=u,p=2,s=c,x=11,y=12,w=" + gridW + ",h=" + gridH + "\033\\")
            && cancelOut.contains("\033_Lv=1,a=u,p=5,s=c,x=21,y=22,w=" + gridW + ",h=" + gridH + "\033\\"),
            "ACTION_CANCEL flushes s=c for all active pointers");

        MotionEvent activeDown = multiEvent(300, 300, MotionEvent.ACTION_DOWN,
            new int[]{3}, new float[]{30f}, new float[]{topInset + 30f});
        v.onTouchEvent(activeDown);
        activeDown.recycle();
        ViewViewportCheck.clickReplies(s);
        feed(s, "\033_Lv=1,a=m,e=0\033\\");
        v.onRawTouchModeChanged(false);
        String offCancel = ViewViewportCheck.clickReplies(s);
        check(!emu.isRawTouchActive() && offCancel.isEmpty(),
            "disabling raw touch clears local pointers without writing a=u garbage to shell");
        MotionEvent lateUp = multiEvent(300, 320, MotionEvent.ACTION_UP,
            new int[]{3}, new float[]{30f}, new float[]{topInset + 30f});
        v.onTouchEvent(lateUp);
        lateUp.recycle();
        check(ViewViewportCheck.clickReplies(s).isEmpty(),
            "ACTION_UP after raw touch disabled writes no a=u garbage to shell");

        feed(s, "\033_Lv=1,a=m,e=1\033\\");
        MotionEvent detachDown = multiEvent(400, 400, MotionEvent.ACTION_DOWN,
            new int[]{4}, new float[]{40f}, new float[]{topInset + 40f});
        v.onTouchEvent(detachDown);
        detachDown.recycle();
        ViewViewportCheck.clickReplies(s);
        v.onDetachedFromWindow();
        check(("\033_Lv=1,a=u,p=4,s=c,x=40,y=40,w=" + gridW + ",h=" + gridH + "\033\\")
            .equals(ViewViewportCheck.clickReplies(s)), "onDetachedFromWindow while active flushes s=c");

        MotionEvent switchDown = multiEvent(500, 500, MotionEvent.ACTION_DOWN,
            new int[]{7}, new float[]{70f}, new float[]{topInset + 70f});
        v.onTouchEvent(switchDown);
        switchDown.recycle();
        ViewViewportCheck.clickReplies(s);
        RecordingClient client2 = new RecordingClient();
        TerminalSession s2 = recordedSession(client2);
        v.attachSession(s2);
        check(("\033_Lv=1,a=u,p=7,s=c,x=70,y=70,w=" + gridW + ",h=" + gridH + "\033\\")
            .equals(ViewViewportCheck.clickReplies(s)), "attachSession switch flushes s=c to active previous session");

        client.rawTouchEvents.clear();
        client.audioPackets.clear();
        check(emu.applyVtCompatSnapshot(ascii("SNAP_OK"), 80, 24, 12, 24)
            && !emu.isRawTouchActive()
            && client.rawTouchEvents.contains(Boolean.FALSE)
            && client.audioPackets.contains("v=1,a=a,o=close,i=0"),
            "applyVtCompatSnapshot syncs raw touch and emits audio close-all");

        feed(s, "\033[?1049h\033_Lv=1,a=m,e=1\033\\");
        check(emu.isRawTouchActive() && GhosttyNative.rawTouchActive(handle),
            "raw touch activates inside alt-screen");
        client.rawTouchEvents.clear();
        feed(s, "\033[?1049l");
        check(!emu.isRawTouchActive() && !GhosttyNative.rawTouchActive(handle)
            && client.rawTouchEvents.contains(Boolean.FALSE),
            "exiting alt-screen resets raw touch and notifies client");

        feed(s, "\033_Lv=1,a=m,e=1\033\\");
        check(emu.isRawTouchActive() && GhosttyNative.rawTouchActive(handle),
            "raw touch reactivates before DECSTR");
        client.rawTouchEvents.clear();
        feed(s, "\033[!p");
        check(!emu.isRawTouchActive() && !GhosttyNative.rawTouchActive(handle)
            && client.rawTouchEvents.contains(Boolean.FALSE),
            "DECSTR soft reset clears raw touch and notifies client");

        feed(s, "\033_Lv=1,a=m,e=1\033\\");
        client.rawTouchEvents.clear();
        client.audioPackets.clear();
        emu.reset();
        check(!emu.isRawTouchActive() && !GhosttyNative.rawTouchActive(handle)
            && client.rawTouchEvents.contains(Boolean.FALSE)
            && client.audioPackets.contains("v=1,a=a,o=close,i=0"),
            "reset clears raw touch and emits synthetic audio close-all");

        feed(s, "\033_Lv=1,a=m,e=1\033\\");
        client.rawTouchEvents.clear();
        client.audioPackets.clear();
        s.disposeEmulator();
        check(!emu.isRawTouchActive()
            && client.rawTouchEvents.contains(Boolean.FALSE)
            && client.audioPackets.contains("v=1,a=a,o=close,i=0"),
            "dispose clears raw touch and emits synthetic audio close-all");

        feed(s2, "\033[?1000;1006h");
        ViewViewportCheck.clickReplies(s2);
        MotionEvent sgrDown = MotionEvent.obtain(600, 600, MotionEvent.ACTION_DOWN, 25f, topInset + 25f, 0);
        MotionEvent sgrUp = MotionEvent.obtain(600, 620, MotionEvent.ACTION_UP, 25f, topInset + 25f, 0);
        v.onTouchEvent(sgrDown);
        v.onTouchEvent(sgrUp);
        sgrDown.recycle();
        sgrUp.recycle();
        String sgrReply = ViewViewportCheck.clickReplies(s2);
        check(sgrReply.startsWith("\033[<0;") && sgrReply.contains("M\033[<0;"),
            "when raw touch is off, normal SGR mouse handling is unchanged");
        s2.disposeEmulator();
    }

    private static final class FakeHapticsBackend implements LumaHapticsEngine.Backend {
        boolean enabled = true;
        boolean failVibrate;
        final List<String> log = new ArrayList<>();

        @Override public boolean isEnabled() { return enabled; }

        @Override
        public boolean vibrateOneShot(int durationMs, int amplitude) {
            if (failVibrate) return false;
            log.add("oneshot:" + durationMs + ":" + amplitude);
            return true;
        }

        @Override
        public boolean vibratePredefined(int preset, int fallbackDurationMs, int fallbackAmplitude) {
            if (failVibrate) return false;
            log.add("predef:" + preset + ":" + fallbackDurationMs + ":" + fallbackAmplitude);
            return true;
        }

        @Override
        public boolean vibrateDoubleClick(int amplitude) {
            if (failVibrate) return false;
            log.add("double:" + amplitude);
            return true;
        }

        @Override
        public boolean performFallback(View view, int preset) {
            log.add("fallback:" + preset);
            return true;
        }

        @Override
        public void cancel() {
            log.add("cancel");
        }
    }

    private static void verifyHaptics() throws Exception {
        RecordingClient client = new RecordingClient();
        TerminalSession s = recordedSession(client);
        ViewViewportCheck.clickReplies(s);

        feed(s, "\033_Lv=1,a=v,d=25,s=180,k=2\033\\");
        feed(s, "\033_Lv=1,a=v,d=10\033\\");
        feed(s, "\033_Lv=1,a=v,d=0\033\\");
        check(client.hapticEvents.size() == 3
            && Arrays.equals(client.hapticEvents.get(0), new int[]{25, 180, 2})
            && Arrays.equals(client.hapticEvents.get(1), new int[]{10, 128, 0})
            && Arrays.equals(client.hapticEvents.get(2), new int[]{0, 128, 0})
            && ViewViewportCheck.clickReplies(s).isEmpty(),
            "a=v dispatches exact d/s/k with defaults and zero PTY echo");

        client.hapticEvents.clear();
        feed(s, "\033_Lv=1,a=v,d=201\033\\\033_Lv=1,a=v,d=10,k=5\033\\\033_Lv=1,a=v,d=10,s=0\033\\\033_Lv=1,a=v,d=10,x=1\033\\");
        check(client.hapticEvents.isEmpty(), "invalid a=v packets are ignored");
        s.disposeEmulator();

        FakeHapticsBackend backend = new FakeHapticsBackend();
        final long[] now = {1000L};
        LumaHapticsEngine engine = new LumaHapticsEngine(backend, () -> now[0]);

        backend.enabled = false;
        check(!engine.trigger(null, 20, 150, 0) && backend.log.isEmpty(),
            "disabled haptics preference blocks pulses");
        backend.enabled = true;

        check(engine.trigger(null, 25, 180, LumaHapticsEngine.PRESET_CUSTOM), "preset 0 custom fires");
        now[0] += 10L;
        check(!engine.trigger(null, 25, 180, LumaHapticsEngine.PRESET_CUSTOM), "rate limit drops pulse <16ms");
        now[0] += 2L;
        check(engine.trigger(null, 0, 128, 0), "d=0 cancel bypasses 16ms rate limit");
        now[0] += 4L;
        check(engine.trigger(null, 15, 200, LumaHapticsEngine.PRESET_CLICK), "preset 1 click fires at >=16ms");
        now[0] += 20L;
        check(engine.trigger(null, 30, 200, LumaHapticsEngine.PRESET_HEAVY), "preset 2 heavy fires");
        now[0] += 20L;
        check(engine.trigger(null, 30, 200, LumaHapticsEngine.PRESET_DOUBLE), "preset 3 double fires");
        now[0] += 20L;
        check(engine.trigger(null, 8, 250, LumaHapticsEngine.PRESET_SOFT_PURR), "preset 4 soft purr fires");
        now[0] += 20L;
        check(engine.trigger(null, 50, 10, LumaHapticsEngine.PRESET_SOFT_PURR), "preset 4 soft purr clamps low amp");
        now[0] += 20L;
        backend.failVibrate = true;
        check(engine.trigger(null, 20, 128, LumaHapticsEngine.PRESET_CLICK), "vibrator failure falls back to view");

        List<String> expectedLog = Arrays.asList(
            "oneshot:25:180",
            "cancel",
            "predef:1:10:200",
            "predef:2:28:255",
            "double:200",
            "oneshot:20:110",
            "oneshot:50:30",
            "fallback:1"
        );
        check(expectedLog.equals(backend.log), "haptics engine log exact match: " + backend.log);
    }

    private static final class FakeAudioSink implements LumaAudioEngine.AudioTrackSink {
        final int sampleRate;
        final int channels;
        final int bufferSizeBytes;
        final List<String> ops = Collections.synchronizedList(new ArrayList<>());
        final ByteArrayOutputStream written = new ByteArrayOutputStream();
        volatile boolean released;

        FakeAudioSink(int sampleRate, int channels, int bufferSizeBytes) {
            this.sampleRate = sampleRate;
            this.channels = channels;
            this.bufferSizeBytes = bufferSizeBytes;
        }

        @Override public void play() { ops.add("play"); }
        @Override public void pause() { ops.add("pause"); }
        @Override public void flush() { ops.add("flush"); }
        @Override public void stop() { ops.add("stop"); }
        @Override public void release() { released = true; ops.add("release"); }
        @Override public void setVolume(float gain) { ops.add("vol:" + Math.round(gain * 100f)); }

        @Override
        public int write(byte[] data, int offset, int length) {
            synchronized (written) {
                written.write(data, offset, length);
            }
            ops.add("write:" + length);
            return length;
        }

        byte[] writtenBytes() {
            synchronized (written) {
                return written.toByteArray();
            }
        }
    }

    private static void verifyAudioNativeAndEngine() throws Exception {
        RecordingClient client = new RecordingClient();
        TerminalSession s = recordedSession(client);
        ViewViewportCheck.clickReplies(s);

        byte[] samplePcm = new byte[160];
        for (int i = 0; i < samplePcm.length; i++) samplePcm[i] = (byte) (i * 7 + 3);
        String b64Raw = Base64.getEncoder().encodeToString(samplePcm);
        String b64Zlib = Base64.getEncoder().encodeToString(deflate(samplePcm));

        feed(s, "\033_Lv=1,a=a,o=open,i=1,r=48000,c=2,f=s16le,v=80\033\\"
            + "\033_Lv=1,a=a,o=data,i=1;" + b64Raw + "\033\\"
            + "\033_Lv=1,a=a,o=data,i=1,z=1;" + b64Zlib + "\033\\"
            + "\033_Lv=1,a=a,o=pause,i=1\033\\"
            + "\033_Lv=1,a=a,o=resume,i=1\033\\"
            + "\033_Lv=1,a=a,o=flush,i=1\033\\"
            + "\033_Lv=1,a=a,o=vol,i=1,v=45\033\\"
            + "\033_Lv=1,a=a,o=close,i=1\033\\");
        check(client.audioPackets.size() == 8
            && "v=1,a=a,o=open,i=1,r=48000,c=2,f=s16le,v=80".equals(client.audioPackets.get(0))
            && ("v=1,a=a,o=data,i=1;" + b64Raw).equals(client.audioPackets.get(1))
            && ("v=1,a=a,o=data,i=1,z=1;" + b64Zlib).equals(client.audioPackets.get(2))
            && "v=1,a=a,o=pause,i=1".equals(client.audioPackets.get(3))
            && "v=1,a=a,o=resume,i=1".equals(client.audioPackets.get(4))
            && "v=1,a=a,o=flush,i=1".equals(client.audioPackets.get(5))
            && "v=1,a=a,o=vol,i=1,v=45".equals(client.audioPackets.get(6))
            && "v=1,a=a,o=close,i=1".equals(client.audioPackets.get(7))
            && ViewViewportCheck.clickReplies(s).isEmpty(),
            "native a=a FIFO delivers all 8 audio ops in order with zero PTY echo");

        client.audioPackets.clear();
        feed(s, "\033_Lv=1,a=a,o=open,i=0,r=48000,c=2,f=s16le\033\\"
            + "\033_Lv=1,a=a,o=open,i=1,r=4000,c=2,f=s16le\033\\"
            + "\033_Lv=1,a=a,o=data,i=1;\033\\"
            + "\033_Lv=1,a=a,o=vol,i=1,v=101\033\\"
            + "\033_Lv=1,a=a,o=bogus,i=1\033\\");
        check(client.audioPackets.isEmpty(), "native parser rejects invalid a=a packets");

        StringBuilder burst = new StringBuilder();
        burst.append("\033_Lv=1,a=a,o=open,i=2,r=48000,c=2,f=s16le\033\\");
        for (int n = 0; n < 120; n++) {
            burst.append("\033_Lv=1,a=a,o=data,i=2;").append(b64Raw).append("\033\\");
        }
        burst.append("\033_Lv=1,a=a,o=flush,i=2\033\\\033_Lv=1,a=a,o=close,i=2\033\\");
        client.audioPackets.clear();
        feed(s, burst.toString());
        check(client.audioPackets.size() <= 96
            && client.audioPackets.contains("v=1,a=a,o=open,i=2,r=48000,c=2,f=s16le")
            && client.audioPackets.contains("v=1,a=a,o=flush,i=2")
            && client.audioPackets.contains("v=1,a=a,o=close,i=2"),
            "native audio FIFO overflow evicts o=data while preserving control packets");

        List<FakeAudioSink> createdSinks = Collections.synchronizedList(new ArrayList<>());
        LumaAudioEngine engine = new LumaAudioEngine((sr, ch, buf) -> {
            FakeAudioSink sink = new FakeAudioSink(sr, ch, buf);
            createdSinks.add(sink);
            return sink;
        });

        RecordingClient clientB = new RecordingClient();
        TerminalSession sB = recordedSession(clientB);
        engine.setForegroundSession(s);

        check(engine.processPacket(s, ascii("v=1,a=a,o=open,i=1,r=48000,c=2,f=s16le,v=80")), "engine open s/1");
        check(engine.processPacket(s, ascii("v=1,a=a,o=data,i=1;" + b64Raw)), "engine raw data");
        check(engine.processPacket(s, ascii("v=1,a=a,o=data,i=1,z=1;" + b64Zlib)), "engine zlib data");
        check(engine.awaitIdle(1000), "engine idle after open+data");
        FakeAudioSink sink1 = createdSinks.get(0);
        byte[] expectedDouble = new byte[samplePcm.length * 2];
        System.arraycopy(samplePcm, 0, expectedDouble, 0, samplePcm.length);
        System.arraycopy(samplePcm, 0, expectedDouble, samplePcm.length, samplePcm.length);
        check(sink1.sampleRate == 48000 && sink1.channels == 2
            && Arrays.equals(sink1.writtenBytes(), expectedDouble)
            && sink1.ops.contains("vol:80") && sink1.ops.contains("play"),
            "engine decoded raw + z=1 PCM with initial volume and play");

        check(engine.processPacket(s, ascii("v=1,a=a,o=vol,i=1,v=25")), "engine vol=25");
        check(engine.awaitIdle(1000) && sink1.ops.contains("vol:25"), "engine applied volume 25%");

        sink1.ops.clear();
        check(engine.processPacket(s, ascii("v=1,a=a,o=pause,i=1")), "engine pause");
        check(engine.awaitIdle(1000) && sink1.ops.contains("pause"), "engine paused AudioTrack");

        sink1.ops.clear();
        engine.setForegroundSession(null);
        check(engine.awaitIdle(1000), "engine idle on background");
        engine.setForegroundSession(s);
        check(engine.awaitIdle(1000) && !sink1.ops.contains("play"),
            "foreground return preserves appPaused=true");

        sink1.ops.clear();
        check(engine.processPacket(s, ascii("v=1,a=a,o=resume,i=1")), "engine resume");
        check(engine.awaitIdle(1000) && sink1.ops.contains("play"), "engine resumed playback");

        sink1.ops.clear();
        check(engine.processPacket(s, ascii("v=1,a=a,o=flush,i=1")), "engine flush");
        check(engine.awaitIdle(1000)
            && Arrays.asList("pause", "flush", "play").equals(sink1.ops),
            "o=flush executes pause -> flush -> play cleanly: " + sink1.ops);

        check(engine.processPacket(sB, ascii("v=1,a=a,o=open,i=1,r=24000,c=1,f=s16le,v=100")),
            "engine opens background session stream");
        check(engine.awaitIdle(1000), "engine idle after background open");
        FakeAudioSink sinkB = createdSinks.get(1);
        check(!sinkB.ops.contains("play"), "background session stream does not play while unfocused");

        byte[] oversized = new byte[49152];
        Arrays.fill(oversized, 34752, oversized.length, (byte) 31);
        check(engine.processPacket(sB, ascii("v=1,a=a,o=data,i=1;" + Base64.getEncoder().encodeToString(oversized)))
            && engine.queuedBytesForStream(sB, 1) == 14400, "one oversized packet retains only 300 ms at 24 kHz mono");
        engine.setForegroundSession(sB);
        check(engine.awaitIdle(1000) && Arrays.equals(sinkB.writtenBytes(), Arrays.copyOfRange(oversized, 34752, oversized.length)),
            "newest aligned samples survive trimming");
        engine.setForegroundSession(s);
        check(engine.awaitIdle(1000), "foreground restored after oversized packet");

        byte[] bigChunk = new byte[8000];
        String bigB64 = Base64.getEncoder().encodeToString(bigChunk);
        long dropsBefore = engine.totalDroppedChunks();
        for (int k = 0; k < 10; k++) {
            check(engine.processPacket(sB, ascii("v=1,a=a,o=data,i=1;" + bigB64)),
                "bounded ring accepts chunk " + k);
        }
        check(engine.totalDroppedChunks() > dropsBefore
            && engine.queuedBytesForStream(sB, 1) <= 16000,
            "ring overflow drops oldest chunks without blocking");

        sink1.ops.clear();
        sinkB.ops.clear();
        engine.setForegroundSession(sB);
        check(engine.awaitIdle(1000)
            && sink1.ops.contains("pause")
            && sinkB.ops.contains("play"),
            "switching foreground pauses old session and resumes new session");

        sink1.ops.clear();
        sinkB.ops.clear();
        engine.setForegroundSession(s);
        check(engine.awaitIdle(1000)
            && sinkB.ops.contains("pause")
            && sink1.ops.contains("play"),
            "switching back pauses sB and resumes s without losing appPaused");

        check(!engine.processPacket(s, ascii("v=1,a=a,o=data,i=99;" + b64Raw)), "unknown stream rejected");
        check(!engine.processPacket(s, ascii("v=1,a=a,o=data,i=1;!!!bad!!!")), "bad base64 rejected");
        check(!engine.processPacket(s, ascii("v=1,a=a,o=data,i=1,z=1;" + b64Raw)), "corrupt zlib rejected");
        check(!engine.processPacket(s, ascii("v=1,a=a,o=data,i=1;" + Base64.getEncoder().encodeToString(new byte[3]))),
            "frame-misaligned PCM rejected");
        byte[] zipBomb = deflate(new byte[LumaAudioEngine.MAX_PCM_BYTES + 128]);
        check(!engine.processPacket(s, ascii("v=1,a=a,o=data,i=1,z=1;" + Base64.getEncoder().encodeToString(zipBomb))),
            ">65536 zlib zip-bomb rejected");
        check(!engine.processPacket(s, ascii("v=1,a=a,o=close,i=1;AAAA")), "payload on control op rejected");

        check(engine.processPacket(s, ascii("v=1,a=a,o=open,i=2,r=48000,c=2,f=s16le")), "open second stream on s");
        check(engine.awaitIdle(1000) && engine.activeStreamCount() == 3, "3 active streams across 2 sessions");
        FakeAudioSink sink2 = createdSinks.get(2);
        check(engine.processPacket(s, ascii("v=1,a=a,o=close,i=0")), "o=close,i=0 closes all streams of session s");
        check(engine.awaitIdle(1000) && sink1.released && sink2.released && !sinkB.released
            && engine.activeStreamCount() == 1,
            "o=close,i=0 released both streams of s while keeping sB intact");

        engine.closeSession(sB);
        check(engine.awaitIdle(1000) && sinkB.released && engine.activeStreamCount() == 0,
            "closeSession releases all remaining streams for session");

        engine.shutdown();
        check(!engine.processPacket(s, ascii("v=1,a=a,o=open,i=1,r=48000,c=2,f=s16le")),
            "shutdown stops engine cleanly");

        verifyAudioInterruptResumeNoDeadlock(s, b64Raw, samplePcm);
        verifyAudioConcurrentInterruptRelease(s, b64Raw);

        s.disposeEmulator();
        sB.disposeEmulator();
    }

    private static final class BlockingAudioSink implements LumaAudioEngine.AudioTrackSink {
        final Object monitor = new Object();
        final List<String> ops = Collections.synchronizedList(new ArrayList<>());
        boolean playing;
        boolean pausedWhileWriting;
        boolean writeEntered;
        boolean blockFirstWrite = true;
        final ByteArrayOutputStream written = new ByteArrayOutputStream();

        @Override
        public void play() {
            synchronized (monitor) {
                playing = true;
                ops.add("play");
                monitor.notifyAll();
            }
        }

        @Override
        public void pause() {
            synchronized (monitor) {
                playing = false;
                if (writeEntered) pausedWhileWriting = true;
                ops.add("pause");
                monitor.notifyAll();
            }
        }

        @Override public void flush() { ops.add("flush"); }
        @Override public void stop() { synchronized (monitor) { playing = false; ops.add("stop"); monitor.notifyAll(); } }
        @Override public void release() { ops.add("release"); }
        @Override public void setVolume(float gain) { ops.add("vol"); }

        @Override
        public int write(byte[] data, int offset, int length) {
            synchronized (monitor) {
                if (!playing) {
                    throw new AssertionError("write() called while AudioTrack is paused");
                }
                if (blockFirstWrite) {
                    blockFirstWrite = false;
                    writeEntered = true;
                    monitor.notifyAll();
                    long deadline = System.nanoTime() + 1_000_000_000L;
                    while (playing && System.nanoTime() < deadline) {
                        try { monitor.wait(20L); } catch (InterruptedException ignored) {}
                    }
                    writeEntered = false;
                    return 0;
                }
            }
            synchronized (written) {
                written.write(data, offset, length);
            }
            return length;
        }

        boolean awaitWriteEntered(long timeoutMs) {
            long deadline = System.nanoTime() + timeoutMs * 1_000_000L;
            synchronized (monitor) {
                while (!writeEntered && System.nanoTime() < deadline) {
                    try { monitor.wait(10L); } catch (InterruptedException ignored) {}
                }
                return writeEntered;
            }
        }

        byte[] writtenBytes() {
            synchronized (written) {
                return written.toByteArray();
            }
        }
    }

    private static void verifyAudioInterruptResumeNoDeadlock(TerminalSession s, String b64Raw, byte[] samplePcm) {
        final BlockingAudioSink[] holder = new BlockingAudioSink[1];
        LumaAudioEngine engine = new LumaAudioEngine((sr, ch, buf) -> {
            holder[0] = new BlockingAudioSink();
            return holder[0];
        });
        engine.setForegroundSession(s);
        check(engine.processPacket(s, ascii("v=1,a=a,o=open,i=1,r=48000,c=2,f=s16le")),
            "interrupt-resume test open");
        check(engine.processPacket(s, ascii("v=1,a=a,o=data,i=1;" + b64Raw)),
            "interrupt-resume test data");
        check(holder[0] != null && holder[0].awaitWriteEntered(1000),
            "writer entered blocking write()");
        check(engine.processPacket(s, ascii("v=1,a=a,o=pause,i=1")),
            "pause interrupts blocked write()");
        check(engine.processPacket(s, ascii("v=1,a=a,o=resume,i=1")),
            "immediate resume after interrupt");
        check(engine.awaitIdle(1000)
            && holder[0].pausedWhileWriting
            && Arrays.equals(holder[0].writtenBytes(), samplePcm),
            "immediate pause->resume after interrupt calls play() before write() without deadlock");
        engine.shutdown();
    }

    private static final class ConcurrentInterruptSink implements LumaAudioEngine.AudioTrackSink {
        final Object monitor = new Object();
        boolean playing;
        boolean writeEntered;
        boolean firstPauseEntered;
        boolean allowFirstPauseExit;
        int activePauses;
        int totalPauses;
        boolean released;
        boolean releaseRacedWithPause;

        @Override
        public void play() {
            synchronized (monitor) {
                playing = true;
                monitor.notifyAll();
            }
        }

        @Override
        public void pause() {
            boolean hold;
            synchronized (monitor) {
                if (released) releaseRacedWithPause = true;
                activePauses++;
                totalPauses++;
                hold = !firstPauseEntered && writeEntered;
                if (hold) {
                    firstPauseEntered = true;
                }
                playing = false;
                monitor.notifyAll();
            }
            if (hold) {
                long deadline = System.nanoTime() + 1_000_000_000L;
                synchronized (monitor) {
                    while (!allowFirstPauseExit && System.nanoTime() < deadline) {
                        try { monitor.wait(10L); } catch (InterruptedException ignored) {}
                    }
                    if (released) releaseRacedWithPause = true;
                }
            }
            synchronized (monitor) {
                activePauses--;
                monitor.notifyAll();
            }
        }

        @Override public void flush() {}
        @Override public void stop() { synchronized (monitor) { playing = false; monitor.notifyAll(); } }

        @Override
        public void release() {
            synchronized (monitor) {
                if (activePauses > 0) releaseRacedWithPause = true;
                released = true;
                monitor.notifyAll();
            }
        }

        @Override public void setVolume(float gain) {}

        @Override
        public int write(byte[] data, int offset, int length) {
            synchronized (monitor) {
                writeEntered = true;
                monitor.notifyAll();
                long deadline = System.nanoTime() + 1_000_000_000L;
                while (totalPauses < 2 && System.nanoTime() < deadline) {
                    try { monitor.wait(10L); } catch (InterruptedException ignored) {}
                }
                writeEntered = false;
                return 0;
            }
        }

        boolean awaitFlag(boolean checkFirstPause, long timeoutMs) {
            long deadline = System.nanoTime() + timeoutMs * 1_000_000L;
            synchronized (monitor) {
                while (!(checkFirstPause ? firstPauseEntered : writeEntered) && System.nanoTime() < deadline) {
                    try { monitor.wait(10L); } catch (InterruptedException ignored) {}
                }
                return checkFirstPause ? firstPauseEntered : writeEntered;
            }
        }
    }

    private static void verifyAudioConcurrentInterruptRelease(TerminalSession s, String b64Raw) throws Exception {
        final ConcurrentInterruptSink[] holder = new ConcurrentInterruptSink[1];
        LumaAudioEngine engine = new LumaAudioEngine((sr, ch, buf) -> {
            holder[0] = new ConcurrentInterruptSink();
            return holder[0];
        });
        engine.setForegroundSession(s);
        check(engine.processPacket(s, ascii("v=1,a=a,o=open,i=1,r=48000,c=2,f=s16le")),
            "concurrent interrupt-release open");
        check(engine.processPacket(s, ascii("v=1,a=a,o=data,i=1;" + b64Raw)),
            "concurrent interrupt-release data");
        check(holder[0] != null && holder[0].awaitFlag(false, 1000),
            "concurrent interrupt-release entered write()");

        Thread bgThread = new Thread(() -> engine.setForegroundSession(null), "AudioInterruptRaceTest");
        bgThread.start();
        check(holder[0].awaitFlag(true, 1000), "first interrupt paused inside sink.pause()");

        check(engine.processPacket(s, ascii("v=1,a=a,o=close,i=1")),
            "concurrent close runs while first interrupt still inside sink.pause()");
        Thread.sleep(30L);
        check(!holder[0].released && !holder[0].releaseRacedWithPause && holder[0].totalPauses == 2,
            "pendingInterrupts refcount blocks release() until both concurrent pause() calls finish");

        synchronized (holder[0].monitor) {
            holder[0].allowFirstPauseExit = true;
            holder[0].monitor.notifyAll();
        }
        bgThread.join(1000L);
        check(engine.awaitIdle(1000) && holder[0].released && !holder[0].releaseRacedWithPause,
            "release() executes cleanly after all concurrent interrupts exit with zero race");
        engine.shutdown();
    }

    private static void verifyTempScale() throws Exception {
        RecordingClient client = new RecordingClient();
        TerminalSession session = recordedSession(client);
        try {
            feed(session, "\033_Lv=1,a=s,c=120\033\\");
            check(client.scaleEvents.size() == 1
                && client.scaleEvents.get(0)[0] == 120
                && client.scaleEvents.get(0)[1] == 0,
                "a=s,c=120 emits targetCols=120");
            client.scaleEvents.clear();

            feed(session, "\033_Lv=1,a=s,c=120,p=1\033\\");
            check(client.scaleEvents.size() == 1
                && client.scaleEvents.get(0)[0] == (120 | 0x10000)
                && client.scaleEvents.get(0)[1] == 0,
                "a=s,c=120,p=1 sets integer dot-pitch align bit");
            client.scaleEvents.clear();

            feed(session, "\033_Lv=1,a=s,p=1,c=168\033\\");
            check(client.scaleEvents.size() == 1
                && client.scaleEvents.get(0)[0] == (168 | 0x10000)
                && client.scaleEvents.get(0)[1] == 0,
                "a=s,p=1,c=168 supports reversed token order");
            client.scaleEvents.clear();

            feed(session, "\033_Lv=1,a=s,c=max\033\\");
            check(client.scaleEvents.size() == 1
                && client.scaleEvents.get(0)[0] == Integer.MAX_VALUE
                && client.scaleEvents.get(0)[1] == 0,
                "a=s,c=max emits Integer.MAX_VALUE");
            client.scaleEvents.clear();

            feed(session, "\033_Lv=1,a=s,d=1\033\\\033_Lv=1,a=s,d=2\033\\");
            check(client.scaleEvents.size() == 1
                && client.scaleEvents.get(0)[0] == -1
                && client.scaleEvents.get(0)[1] == 3,
                "batched a=s,d accumulates delta in one feed");
            client.scaleEvents.clear();

            feed(session, "\033_Lv=1,a=s,d=-2\033\\");
            check(client.scaleEvents.size() == 1
                && client.scaleEvents.get(0)[0] == -1
                && client.scaleEvents.get(0)[1] == -2,
                "a=s,d=-2 emits negative step");
            client.scaleEvents.clear();

            feed(session, "\033_Lv=1,a=s,c=15\033\\\033_Lv=1,a=s,c=401\033\\\033_Lv=1,a=s,d=0\033\\\033_Lv=1,a=s,d=17\033\\\033_Lv=1,a=s,r=0\033\\\033_Lv=1,a=s,c=120,p=2\033\\\033_Lv=1,a=s,c=max,p=1\033\\\033_Lv=1,a=s,c=0,p=1\033\\\033_Lv=1,a=s,d=1,p=1\033\\");
            check(client.scaleEvents.isEmpty(), "invalid a=s packets and external r=0 ignored");

            feed(session, "\033[?1049h\033_Lv=1,a=s,c=120\033\\");
            client.scaleEvents.clear();
            feed(session, "\033[?1049l");
            check(client.scaleEvents.size() == 1
                && client.scaleEvents.get(0)[0] == 0
                && client.scaleEvents.get(0)[1] == 0,
                "alt-screen exit auto-restores temporary scale");
            client.scaleEvents.clear();

            feed(session, "\033_Lv=1,a=s,c=120\033\\");
            client.scaleEvents.clear();
            feed(session, "\033[!p");
            check(client.scaleEvents.size() == 1
                && client.scaleEvents.get(0)[0] == 0
                && client.scaleEvents.get(0)[1] == 0,
                "DECSTR auto-restores temporary scale");
            client.scaleEvents.clear();

            feed(session, "\033_Lv=1,a=s,c=120\033\\");
            client.scaleEvents.clear();
            feed(session, "\033_Lv=1,a=s,c=0\033\\");
            check(client.scaleEvents.size() == 1
                && client.scaleEvents.get(0)[0] == 0
                && client.scaleEvents.get(0)[1] == 0,
                "a=s,c=0 explicitly restores temporary scale");
            client.scaleEvents.clear();

            feed(session, "\033[?1049h\033[?1049l\033[!p");
            check(client.scaleEvents.isEmpty(), "no spurious scale restore when scale inactive");
        } finally {
            session.getEmulator().dispose();
        }
    }

    public static void run() throws Exception {
        verifyRawMultiTouch();
        verifyHaptics();
        verifyAudioNativeAndEngine();
        verifyTempScale();
    }
}
