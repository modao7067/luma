package com.termux.view;

import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioTrack;
import android.os.Build;
import android.util.Base64;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.termux.terminal.TerminalSession;
import com.termux.terminal.TerminalSessionClient;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.IdentityHashMap;
import java.util.zip.DataFormatException;
import java.util.zip.Inflater;

public final class LumaAudioEngine implements TerminalSessionClient.AudioController {
    public static final int MAX_PCM_BYTES = 65_536;
    public static final int MAX_PAYLOAD_BYTES = 90_000;
    public static final int MAX_STREAMS_PER_SESSION = 8;
    public static final int MAX_TOTAL_STREAMS = 16;

    private static final int OP_OPEN = 1;
    private static final int OP_DATA = 2;
    private static final int OP_PAUSE = 3;
    private static final int OP_RESUME = 4;
    private static final int OP_FLUSH = 5;
    private static final int OP_VOL = 6;
    private static final int OP_CLOSE = 7;

    public interface AudioTrackSink {
        void play();
        void pause();
        void flush();
        void stop();
        void release();
        void setVolume(float gain);
        int write(byte[] data, int offset, int length);
    }

    public interface AudioTrackFactory {
        @Nullable AudioTrackSink create(int sampleRate, int channels, int bufferSizeBytes);
    }

    private static final class StreamState {
        final TerminalSession session;
        final int streamId;
        final int sampleRate;
        final int channels;
        final int frameBytes;
        final int maxQueueBytes;
        final AudioTrackSink sink;
        final ArrayDeque<byte[]> queue = new ArrayDeque<>();
        int queuedBytes;
        int droppedChunks;
        float volume;
        boolean volumeDirty;
        boolean appPaused;
        boolean trackPlaying;
        boolean needsFlush;
        boolean closed;
        boolean writing;
        int pendingInterrupts;
        int interruptEpoch;
        int flushGeneration;

        StreamState(TerminalSession session, int streamId, int sampleRate, int channels, float volume, AudioTrackSink sink) {
            this.session = session;
            this.streamId = streamId;
            this.sampleRate = sampleRate;
            this.channels = channels;
            this.frameBytes = channels * 2;
            this.maxQueueBytes = Math.max(64, sampleRate * 3 / 10) * frameBytes;
            this.volume = volume;
            this.volumeDirty = true;
            this.sink = sink;
        }

        void clearQueue() {
            queue.clear();
            queuedBytes = 0;
        }
    }

    private final AudioTrackFactory factory;
    private final Object lock = new Object();
    private final IdentityHashMap<TerminalSession, ArrayList<StreamState>> bySession = new IdentityHashMap<>();
    private final ArrayList<StreamState> streamList = new ArrayList<>();
    private final ArrayDeque<StreamState> pendingRelease = new ArrayDeque<>();
    private TerminalSession foregroundSession;
    private boolean writerRunning;
    private boolean writerIdle;
    private boolean shutdown;
    private int roundRobin;
    private long totalDroppedChunks;

    public LumaAudioEngine() {
        this(new AndroidAudioTrackFactory());
    }

    public LumaAudioEngine(AudioTrackFactory factory) {
        this.factory = java.util.Objects.requireNonNull(factory);
    }

    @Override
    public void handlePacket(@NonNull TerminalSession session, @NonNull byte[] packet) {
        processPacket(session, packet);
    }

    public boolean processPacket(@Nullable TerminalSession session, @Nullable byte[] packet) {
        if (session == null || packet == null || packet.length < 11) return false;
        synchronized (lock) {
            if (shutdown) return false;
        }

        int semi = -1;
        for (int i = 0; i < packet.length; i++) {
            if (packet[i] == ';') {
                semi = i;
                break;
            }
        }
        int headerEnd = semi >= 0 ? semi : packet.length;
        if (headerEnd <= 0) return false;

        int op = 0;
        int streamId = -1;
        int rate = -1;
        int channels = -1;
        int volume = -1;
        int compressed = -1;
        boolean hasVersion = false;
        boolean hasAction = false;
        boolean hasFormat = false;

        int pos = 0;
        while (pos < headerEnd) {
            int comma = pos;
            while (comma < headerEnd && packet[comma] != ',') comma++;
            if (comma - pos < 3 || packet[pos + 1] != '=') return false;
            byte key = packet[pos];
            int valStart = pos + 2;
            int valLen = comma - valStart;
            if (valLen <= 0) return false;
            switch (key) {
                case 'v': {
                    if (!hasVersion && pos == 0) {
                        if (valLen != 1 || packet[valStart] != '1') return false;
                        hasVersion = true;
                    } else if (hasVersion && hasAction && volume < 0) {
                        int parsed = parseNonNegativeInt(packet, valStart, comma, 100);
                        if (parsed < 0) return false;
                        volume = parsed;
                    } else {
                        return false;
                    }
                    break;
                }
                case 'a': {
                    if (hasAction || valLen != 1 || packet[valStart] != 'a') return false;
                    hasAction = true;
                    break;
                }
                case 'o': {
                    if (op != 0) return false;
                    op = parseOp(packet, valStart, comma);
                    if (op == 0) return false;
                    break;
                }
                case 'i': {
                    if (streamId >= 0) return false;
                    streamId = parseNonNegativeInt(packet, valStart, comma, 65535);
                    if (streamId < 0) return false;
                    break;
                }
                case 'r': {
                    if (rate >= 0) return false;
                    rate = parseNonNegativeInt(packet, valStart, comma, 48000);
                    if (rate < 8000) return false;
                    break;
                }
                case 'c': {
                    if (channels >= 0) return false;
                    channels = parseNonNegativeInt(packet, valStart, comma, 2);
                    if (channels < 1) return false;
                    break;
                }
                case 'f': {
                    if (hasFormat || !equalsAscii(packet, valStart, comma, "s16le")) return false;
                    hasFormat = true;
                    break;
                }
                case 'z': {
                    if (compressed >= 0) return false;
                    compressed = parseNonNegativeInt(packet, valStart, comma, 1);
                    if (compressed < 0) return false;
                    break;
                }
                default:
                    return false;
            }
            pos = comma + 1;
            if (comma < headerEnd && pos >= headerEnd) return false;
        }

        if (!hasVersion || !hasAction || op == 0 || streamId < 0) return false;

        switch (op) {
            case OP_OPEN:
                if (semi >= 0 || streamId == 0 || rate < 8000 || channels < 1 || !hasFormat || compressed >= 0) {
                    return false;
                }
                return handleOpen(session, streamId, rate, channels, volume < 0 ? 100 : volume);
            case OP_DATA:
                if (semi < 0 || streamId == 0 || rate >= 0 || channels >= 0 || hasFormat || volume >= 0) {
                    return false;
                }
                return handleData(session, streamId, compressed == 1, packet, semi + 1, packet.length - (semi + 1));
            case OP_PAUSE:
                if (semi >= 0 || rate >= 0 || channels >= 0 || hasFormat || volume >= 0 || compressed >= 0) {
                    return false;
                }
                return handlePauseResume(session, streamId, true);
            case OP_RESUME:
                if (semi >= 0 || rate >= 0 || channels >= 0 || hasFormat || volume >= 0 || compressed >= 0) {
                    return false;
                }
                return handlePauseResume(session, streamId, false);
            case OP_FLUSH:
                if (semi >= 0 || rate >= 0 || channels >= 0 || hasFormat || volume >= 0 || compressed >= 0) {
                    return false;
                }
                return handleFlush(session, streamId);
            case OP_VOL:
                if (semi >= 0 || rate >= 0 || channels >= 0 || hasFormat || volume < 0 || compressed >= 0) {
                    return false;
                }
                return handleVolume(session, streamId, volume / 100f);
            case OP_CLOSE:
                if (semi >= 0 || rate >= 0 || channels >= 0 || hasFormat || volume >= 0 || compressed >= 0) {
                    return false;
                }
                return handleClose(session, streamId);
            default:
                return false;
        }
    }

    private boolean handleOpen(TerminalSession session, int streamId, int sampleRate, int channels, int volumePct) {
        int bufferSize = computeBufferSizeBytes(sampleRate, channels);
        AudioTrackSink sink = factory.create(sampleRate, channels, bufferSize);
        if (sink == null) return false;

        StreamState replaced = null;
        boolean needInterruptReplaced = false;
        synchronized (lock) {
            if (shutdown) {
                try { sink.release(); } catch (RuntimeException ignored) {}
                return false;
            }
            ArrayList<StreamState> sessionStreams = bySession.get(session);
            if (sessionStreams != null) {
                for (int i = 0; i < sessionStreams.size(); i++) {
                    StreamState existing = sessionStreams.get(i);
                    if (existing.streamId == streamId) {
                        replaced = existing;
                        sessionStreams.remove(i);
                        streamList.remove(existing);
                        existing.closed = true;
                        existing.clearQueue();
                        needInterruptReplaced = existing.writing;
                        if (needInterruptReplaced) {
                            existing.pendingInterrupts++;
                            existing.interruptEpoch++;
                        }
                        pendingRelease.addLast(existing);
                        break;
                    }
                }
            }
            if (replaced == null) {
                int sessionCount = sessionStreams == null ? 0 : sessionStreams.size();
                if (sessionCount >= MAX_STREAMS_PER_SESSION || streamList.size() >= MAX_TOTAL_STREAMS) {
                    try { sink.release(); } catch (RuntimeException ignored) {}
                    return false;
                }
            }
            if (sessionStreams == null) {
                sessionStreams = new ArrayList<>(2);
                bySession.put(session, sessionStreams);
            }
            StreamState created = new StreamState(session, streamId, sampleRate, channels, volumePct / 100f, sink);
            sessionStreams.add(created);
            streamList.add(created);
            ensureWriterLocked();
            lock.notifyAll();
        }
        if (needInterruptReplaced && replaced != null) {
            interruptSink(replaced);
        }
        return true;
    }

    private boolean handleData(TerminalSession session, int streamId, boolean compressed,
                               byte[] packet, int payloadOffset, int payloadLen) {
        if (payloadLen <= 0 || payloadLen > MAX_PAYLOAD_BYTES || !isValidBase64(packet, payloadOffset, payloadLen)) {
            return false;
        }
        int frameBytes;
        synchronized (lock) {
            StreamState target = findStreamLocked(session, streamId);
            if (target == null || target.closed) return false;
            frameBytes = target.frameBytes;
        }

        byte[] decoded;
        try {
            decoded = Base64.decode(packet, payloadOffset, payloadLen, Base64.DEFAULT);
        } catch (IllegalArgumentException e) {
            return false;
        }
        if (decoded == null || decoded.length == 0) return false;

        byte[] pcm;
        if (compressed) {
            pcm = inflateBounded(decoded, MAX_PCM_BYTES);
            if (pcm == null) return false;
        } else {
            if (decoded.length > MAX_PCM_BYTES) return false;
            pcm = decoded;
        }

        if (pcm.length == 0 || (pcm.length % frameBytes) != 0) return false;

        synchronized (lock) {
            StreamState target = findStreamLocked(session, streamId);
            if (target == null || target.closed) return false;
            if (pcm.length > target.maxQueueBytes) {
                pcm = Arrays.copyOfRange(pcm, pcm.length - target.maxQueueBytes, pcm.length);
                target.droppedChunks++;
                totalDroppedChunks++;
            }
            while (!target.queue.isEmpty() && target.queuedBytes + pcm.length > target.maxQueueBytes) {
                byte[] dropped = target.queue.pollFirst();
                if (dropped != null) {
                    target.queuedBytes -= dropped.length;
                    target.droppedChunks++;
                    totalDroppedChunks++;
                }
            }
            target.queue.addLast(pcm);
            target.queuedBytes += pcm.length;
            lock.notifyAll();
        }
        return true;
    }

    private boolean handlePauseResume(TerminalSession session, int streamId, boolean paused) {
        ArrayList<StreamState> toInterrupt = null;
        synchronized (lock) {
            ArrayList<StreamState> list = bySession.get(session);
            if (list == null || list.isEmpty()) return false;
            boolean matched = false;
            for (int i = 0; i < list.size(); i++) {
                StreamState s = list.get(i);
                if (streamId == 0 || s.streamId == streamId) {
                    matched = true;
                    s.appPaused = paused;
                    if (paused && s.writing) {
                        s.pendingInterrupts++;
                        s.interruptEpoch++;
                        if (toInterrupt == null) toInterrupt = new ArrayList<>(2);
                        toInterrupt.add(s);
                    }
                }
            }
            if (!matched) return false;
            lock.notifyAll();
        }
        interruptSinks(toInterrupt);
        return true;
    }

    private boolean handleFlush(TerminalSession session, int streamId) {
        ArrayList<StreamState> toInterrupt = null;
        synchronized (lock) {
            ArrayList<StreamState> list = bySession.get(session);
            if (list == null || list.isEmpty()) return false;
            boolean matched = false;
            for (int i = 0; i < list.size(); i++) {
                StreamState s = list.get(i);
                if (streamId == 0 || s.streamId == streamId) {
                    matched = true;
                    s.clearQueue();
                    s.flushGeneration++;
                    s.needsFlush = true;
                    if (s.writing) {
                        s.pendingInterrupts++;
                        s.interruptEpoch++;
                        if (toInterrupt == null) toInterrupt = new ArrayList<>(2);
                        toInterrupt.add(s);
                    }
                }
            }
            if (!matched) return false;
            lock.notifyAll();
        }
        interruptSinks(toInterrupt);
        return true;
    }

    private boolean handleVolume(TerminalSession session, int streamId, float gain) {
        float clamped = Math.max(0f, Math.min(1f, gain));
        synchronized (lock) {
            ArrayList<StreamState> list = bySession.get(session);
            if (list == null || list.isEmpty()) return false;
            boolean matched = false;
            for (int i = 0; i < list.size(); i++) {
                StreamState s = list.get(i);
                if (streamId == 0 || s.streamId == streamId) {
                    matched = true;
                    s.volume = clamped;
                    s.volumeDirty = true;
                }
            }
            if (!matched) return false;
            lock.notifyAll();
        }
        return true;
    }

    private boolean handleClose(TerminalSession session, int streamId) {
        if (streamId == 0) {
            closeSession(session);
            return true;
        }
        StreamState removed = null;
        boolean needInterrupt = false;
        boolean directRelease = false;
        synchronized (lock) {
            ArrayList<StreamState> list = bySession.get(session);
            if (list == null || list.isEmpty()) return false;
            for (int i = 0; i < list.size(); i++) {
                StreamState s = list.get(i);
                if (s.streamId == streamId) {
                    removed = s;
                    list.remove(i);
                    if (list.isEmpty()) bySession.remove(session);
                    streamList.remove(s);
                    s.closed = true;
                    s.clearQueue();
                    if (writerRunning) {
                        needInterrupt = s.writing;
                        if (needInterrupt) {
                            s.pendingInterrupts++;
                            s.interruptEpoch++;
                        }
                        pendingRelease.addLast(s);
                        lock.notifyAll();
                    } else {
                        directRelease = true;
                    }
                    break;
                }
            }
        }
        if (removed == null) return false;
        if (directRelease) {
            releaseSinkDirect(removed.sink);
        } else if (needInterrupt) {
            interruptSink(removed);
        }
        return true;
    }

    @Override
    public void setForegroundSession(@Nullable TerminalSession session) {
        ArrayList<StreamState> toInterrupt = null;
        synchronized (lock) {
            if (foregroundSession == session) return;
            foregroundSession = session;
            for (int i = 0; i < streamList.size(); i++) {
                StreamState s = streamList.get(i);
                if (s.session != session && s.writing) {
                    s.pendingInterrupts++;
                    s.interruptEpoch++;
                    if (toInterrupt == null) toInterrupt = new ArrayList<>(2);
                    toInterrupt.add(s);
                }
            }
            lock.notifyAll();
        }
        interruptSinks(toInterrupt);
    }

    @Override
    public void closeSession(@NonNull TerminalSession session) {
        ArrayList<StreamState> toInterrupt = null;
        ArrayList<StreamState> directRelease = null;
        synchronized (lock) {
            ArrayList<StreamState> list = bySession.remove(session);
            if (list == null || list.isEmpty()) return;
            for (int i = 0; i < list.size(); i++) {
                StreamState s = list.get(i);
                streamList.remove(s);
                s.closed = true;
                s.clearQueue();
                if (writerRunning) {
                    if (s.writing) {
                        s.pendingInterrupts++;
                        s.interruptEpoch++;
                        if (toInterrupt == null) toInterrupt = new ArrayList<>(2);
                        toInterrupt.add(s);
                    }
                    pendingRelease.addLast(s);
                } else {
                    if (directRelease == null) directRelease = new ArrayList<>(list.size());
                    directRelease.add(s);
                }
            }
            lock.notifyAll();
        }
        if (directRelease != null) {
            for (int i = 0; i < directRelease.size(); i++) {
                releaseSinkDirect(directRelease.get(i).sink);
            }
        }
        interruptSinks(toInterrupt);
    }

    @Override
    public void shutdown() {
        ArrayList<StreamState> toInterrupt = null;
        ArrayList<StreamState> directRelease = null;
        synchronized (lock) {
            shutdown = true;
            foregroundSession = null;
            for (int i = 0; i < streamList.size(); i++) {
                StreamState s = streamList.get(i);
                s.closed = true;
                s.clearQueue();
                if (writerRunning) {
                    if (s.writing) {
                        s.pendingInterrupts++;
                        s.interruptEpoch++;
                        if (toInterrupt == null) toInterrupt = new ArrayList<>(2);
                        toInterrupt.add(s);
                    }
                    pendingRelease.addLast(s);
                } else {
                    if (directRelease == null) directRelease = new ArrayList<>(streamList.size());
                    directRelease.add(s);
                }
            }
            streamList.clear();
            bySession.clear();
            if (!writerRunning && !pendingRelease.isEmpty()) {
                if (directRelease == null) directRelease = new ArrayList<>(pendingRelease.size());
                while (!pendingRelease.isEmpty()) directRelease.add(pendingRelease.removeFirst());
            }
            lock.notifyAll();
        }
        interruptSinks(toInterrupt);
        if (directRelease != null) {
            for (int i = 0; i < directRelease.size(); i++) {
                releaseSinkDirect(directRelease.get(i).sink);
            }
        }
        long deadline = System.nanoTime() + 500_000_000L;
        synchronized (lock) {
            while (writerRunning) {
                long remainingMs = (deadline - System.nanoTime()) / 1_000_000L;
                if (remainingMs <= 0L) break;
                try {
                    lock.wait(remainingMs);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }
    }

    public boolean awaitIdle(long timeoutMs) {
        long deadline = System.nanoTime() + Math.max(1L, timeoutMs) * 1_000_000L;
        synchronized (lock) {
            while (writerRunning && (!writerIdle || hasPendingWorkLocked())) {
                long remainingMs = (deadline - System.nanoTime()) / 1_000_000L;
                if (remainingMs <= 0L) return false;
                try {
                    lock.wait(remainingMs);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return false;
                }
            }
            return true;
        }
    }

    public int activeStreamCount() {
        synchronized (lock) {
            return streamList.size();
        }
    }

    public long totalDroppedChunks() {
        synchronized (lock) {
            return totalDroppedChunks;
        }
    }

    public int queuedBytesForStream(TerminalSession session, int streamId) {
        synchronized (lock) {
            StreamState s = findStreamLocked(session, streamId);
            return s == null ? 0 : s.queuedBytes;
        }
    }

    private boolean hasPendingWorkLocked() {
        if (!pendingRelease.isEmpty()) return true;
        for (int i = 0; i < streamList.size(); i++) {
            StreamState s = streamList.get(i);
            if (s.pendingInterrupts > 0) return true;
            boolean shouldPlay = !s.closed && !s.appPaused && s.session == foregroundSession;
            if (s.volumeDirty || s.needsFlush || s.trackPlaying != shouldPlay) return true;
            if (!s.closed && s.trackPlaying && !s.queue.isEmpty()) return true;
        }
        return false;
    }

    private StreamState findStreamLocked(TerminalSession session, int streamId) {
        ArrayList<StreamState> list = bySession.get(session);
        if (list == null) return null;
        for (int i = 0; i < list.size(); i++) {
            StreamState s = list.get(i);
            if (s.streamId == streamId) return s;
        }
        return null;
    }

    private void ensureWriterLocked() {
        if (writerRunning || shutdown) return;
        writerRunning = true;
        writerIdle = false;
        Thread t = new Thread(this::runWriter, "LumaAudioWriter");
        t.setDaemon(true);
        t.start();
    }

    private void interruptSink(StreamState state) {
        try {
            state.sink.pause();
        } catch (RuntimeException ignored) {
        } finally {
            synchronized (lock) {
                state.trackPlaying = false;
                if (state.pendingInterrupts > 0) state.pendingInterrupts--;
                lock.notifyAll();
            }
        }
    }

    private void interruptSinks(@Nullable ArrayList<StreamState> list) {
        if (list == null) return;
        for (int i = 0; i < list.size(); i++) {
            interruptSink(list.get(i));
        }
    }

    private static void releaseSinkDirect(AudioTrackSink sink) {
        try { sink.stop(); } catch (RuntimeException ignored) {}
        try { sink.flush(); } catch (RuntimeException ignored) {}
        try { sink.release(); } catch (RuntimeException ignored) {}
    }

    private void requeueUnwrittenLocked(StreamState s, byte[] chunk, int offset) {
        int available = s.maxQueueBytes - s.queuedBytes;
        int keep = Math.min(available, chunk.length - offset);
        keep -= keep % s.frameBytes;
        if (keep < chunk.length - offset) {
            s.droppedChunks++;
            totalDroppedChunks++;
        }
        if (keep == 0) return;
        s.queue.addFirst(keep == chunk.length ? chunk : Arrays.copyOfRange(chunk, chunk.length - keep, chunk.length));
        s.queuedBytes += keep;
    }

    private void runWriter() {
        while (true) {
            StreamState releaseTarget = null;
            StreamState controlTarget = null;
            boolean doSetVol = false;
            float targetVol = 1f;
            boolean doFlush = false;
            boolean doPlay = false;
            boolean doPause = false;
            StreamState writeTarget = null;
            byte[] chunk = null;
            int chunkGen = 0;
            int chunkInterruptEpoch = 0;

            synchronized (lock) {
                while (true) {
                    if (!pendingRelease.isEmpty()) {
                        StreamState candidate = pollReadyReleaseLocked();
                        if (candidate != null) {
                            releaseTarget = candidate;
                            break;
                        }
                    }

                    for (int i = 0, n = streamList.size(); i < n; i++) {
                        StreamState s = streamList.get(i);
                        if (s.pendingInterrupts > 0) continue;
                        boolean shouldPlay = !s.closed && !s.appPaused && s.session == foregroundSession;
                        if (s.volumeDirty || s.needsFlush || s.trackPlaying != shouldPlay) {
                            controlTarget = s;
                            doSetVol = s.volumeDirty;
                            targetVol = s.volume;
                            s.volumeDirty = false;
                            doFlush = s.needsFlush;
                            s.needsFlush = false;
                            doPlay = shouldPlay && (!s.trackPlaying || doFlush);
                            doPause = !shouldPlay && s.trackPlaying && !doFlush;
                            s.trackPlaying = shouldPlay;
                            s.writing = true;
                            break;
                        }
                    }
                    if (controlTarget != null) break;

                    int count = streamList.size();
                    if (count > 0) {
                        for (int step = 0; step < count; step++) {
                            int idx = (roundRobin + step) % count;
                            StreamState s = streamList.get(idx);
                            if (!s.closed && s.pendingInterrupts == 0 && s.trackPlaying && !s.queue.isEmpty()) {
                                writeTarget = s;
                                chunk = s.queue.pollFirst();
                                s.queuedBytes -= chunk.length;
                                chunkGen = s.flushGeneration;
                                chunkInterruptEpoch = s.interruptEpoch;
                                s.writing = true;
                                roundRobin = (idx + 1) % count;
                                break;
                            }
                        }
                    }
                    if (writeTarget != null) break;

                    if (shutdown && pendingRelease.isEmpty()) {
                        writerRunning = false;
                        writerIdle = true;
                        lock.notifyAll();
                        return;
                    }

                    if (!hasPendingWorkLocked()) {
                        writerIdle = true;
                        lock.notifyAll();
                    }
                    try {
                        lock.wait();
                    } catch (InterruptedException ignored) {
                    }
                    writerIdle = false;
                }
            }

            if (releaseTarget != null) {
                releaseSinkDirect(releaseTarget.sink);
                continue;
            }

            if (controlTarget != null) {
                try {
                    if (doSetVol) controlTarget.sink.setVolume(targetVol);
                    if (doFlush) {
                        controlTarget.sink.pause();
                        controlTarget.sink.flush();
                        if (doPlay) controlTarget.sink.play();
                    } else if (doPause) {
                        controlTarget.sink.pause();
                    } else if (doPlay) {
                        controlTarget.sink.play();
                    }
                } catch (RuntimeException ignored) {
                } finally {
                    synchronized (lock) {
                        controlTarget.writing = false;
                        lock.notifyAll();
                    }
                }
                continue;
            }

            if (writeTarget != null && chunk != null) {
                try {
                    int offset = 0;
                    while (offset < chunk.length) {
                        synchronized (lock) {
                            if (writeTarget.closed || writeTarget.flushGeneration != chunkGen
                                    || writeTarget.needsFlush || !writeTarget.trackPlaying
                                    || writeTarget.interruptEpoch != chunkInterruptEpoch
                                    || writeTarget.appPaused
                                    || writeTarget.session != foregroundSession) {
                                if (!writeTarget.closed && writeTarget.flushGeneration == chunkGen
                                        && !writeTarget.needsFlush && offset < chunk.length) {
                                    requeueUnwrittenLocked(writeTarget, chunk, offset);
                                }
                                break;
                            }
                        }
                        int written = writeTarget.sink.write(chunk, offset, chunk.length - offset);
                        if (written <= 0) {
                            if (written == 0) {
                                synchronized (lock) {
                                    if (!writeTarget.closed && writeTarget.flushGeneration == chunkGen
                                            && !writeTarget.needsFlush
                                            && (!writeTarget.trackPlaying
                                                || writeTarget.interruptEpoch != chunkInterruptEpoch
                                                || writeTarget.appPaused
                                                || writeTarget.session != foregroundSession)) {
                                        requeueUnwrittenLocked(writeTarget, chunk, offset);
                                    }
                                }
                            }
                            break;
                        }
                        offset += written;
                    }
                } catch (RuntimeException ignored) {
                } finally {
                    synchronized (lock) {
                        writeTarget.writing = false;
                        lock.notifyAll();
                    }
                }
            }
        }
    }

    private StreamState pollReadyReleaseLocked() {
        int n = pendingRelease.size();
        for (int i = 0; i < n; i++) {
            StreamState s = pendingRelease.removeFirst();
            if (s.pendingInterrupts == 0) return s;
            pendingRelease.addLast(s);
        }
        return null;
    }

    static int computeBufferSizeBytes(int sampleRate, int channels) {
        int frameBytes = channels * 2;
        int channelMask = channels == 1 ? AudioFormat.CHANNEL_OUT_MONO : AudioFormat.CHANNEL_OUT_STEREO;
        int minBuf;
        try {
            minBuf = AudioTrack.getMinBufferSize(sampleRate, channelMask, AudioFormat.ENCODING_PCM_16BIT);
        } catch (RuntimeException ignored) {
            minBuf = 0;
        }
        if (minBuf <= 0) {
            minBuf = (sampleRate * frameBytes * 40) / 1000;
        }
        int target80ms = (sampleRate * frameBytes * 80) / 1000;
        int size = Math.max(minBuf * 2, target80ms);
        return ((size + frameBytes - 1) / frameBytes) * frameBytes;
    }

    private static int parseOp(byte[] data, int start, int end) {
        if (equalsAscii(data, start, end, "open")) return OP_OPEN;
        if (equalsAscii(data, start, end, "data")) return OP_DATA;
        if (equalsAscii(data, start, end, "pause")) return OP_PAUSE;
        if (equalsAscii(data, start, end, "resume")) return OP_RESUME;
        if (equalsAscii(data, start, end, "flush")) return OP_FLUSH;
        if (equalsAscii(data, start, end, "vol")) return OP_VOL;
        if (equalsAscii(data, start, end, "close")) return OP_CLOSE;
        return 0;
    }

    private static boolean equalsAscii(byte[] data, int start, int end, String literal) {
        int len = literal.length();
        if (end - start != len) return false;
        for (int i = 0; i < len; i++) {
            if ((data[start + i] & 0xff) != literal.charAt(i)) return false;
        }
        return true;
    }

    private static int parseNonNegativeInt(byte[] data, int start, int end, int maxValue) {
        if (start >= end || end - start > 9) return -1;
        int value = 0;
        for (int i = start; i < end; i++) {
            int digit = data[i] - '0';
            if (digit < 0 || digit > 9) return -1;
            value = value * 10 + digit;
            if (value > maxValue) return -1;
        }
        return value;
    }

    private static boolean isValidBase64(byte[] data, int offset, int length) {
        if (length <= 0 || (length & 3) != 0) return false;
        int end = offset + length;
        int pad = 0;
        if (data[end - 1] == '=') {
            pad = 1;
            if (length >= 2 && data[end - 2] == '=') pad = 2;
        }
        int bodyEnd = end - pad;
        for (int i = offset; i < bodyEnd; i++) {
            int c = data[i] & 0xff;
            boolean ok = (c >= 'A' && c <= 'Z')
                || (c >= 'a' && c <= 'z')
                || (c >= '0' && c <= '9')
                || c == '+'
                || c == '/';
            if (!ok) return false;
        }
        return true;
    }

    private static byte[] inflateBounded(byte[] compressed, int maxBytes) {
        Inflater inflater = new Inflater();
        try {
            inflater.setInput(compressed);
            byte[] out = new byte[maxBytes + 1];
            int total = 0;
            while (!inflater.finished()) {
                int count = inflater.inflate(out, total, out.length - total);
                if (count > 0) {
                    total += count;
                    if (total > maxBytes) return null;
                    continue;
                }
                if (inflater.needsDictionary() || inflater.needsInput()) return null;
            }
            if (inflater.getRemaining() != 0 || total <= 0) return null;
            return Arrays.copyOf(out, total);
        } catch (DataFormatException e) {
            return null;
        } finally {
            inflater.end();
        }
    }

    private static final class AndroidAudioTrackFactory implements AudioTrackFactory {
        @Override
        @Nullable
        public AudioTrackSink create(int sampleRate, int channels, int bufferSizeBytes) {
            int channelMask = channels == 1 ? AudioFormat.CHANNEL_OUT_MONO : AudioFormat.CHANNEL_OUT_STEREO;
            AudioTrack track = buildTrack(sampleRate, channelMask, bufferSizeBytes, true);
            if (track == null) {
                track = buildTrack(sampleRate, channelMask, bufferSizeBytes, false);
            }
            return track == null ? null : new AndroidAudioTrackSink(track);
        }

        private static AudioTrack buildTrack(int sampleRate, int channelMask, int bufferSizeBytes, boolean lowLatency) {
            try {
                AudioAttributes attrs = new AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build();
                AudioFormat format = new AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(sampleRate)
                    .setChannelMask(channelMask)
                    .build();
                AudioTrack.Builder builder = new AudioTrack.Builder()
                    .setAudioAttributes(attrs)
                    .setAudioFormat(format)
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .setBufferSizeInBytes(bufferSizeBytes);
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    builder.setPerformanceMode(lowLatency
                        ? AudioTrack.PERFORMANCE_MODE_LOW_LATENCY
                        : AudioTrack.PERFORMANCE_MODE_NONE);
                }
                AudioTrack track = builder.build();
                if (track.getState() != AudioTrack.STATE_INITIALIZED) {
                    track.release();
                    return null;
                }
                return track;
            } catch (RuntimeException ignored) {
                return null;
            }
        }
    }

    private static final class AndroidAudioTrackSink implements AudioTrackSink {
        private final AudioTrack track;

        AndroidAudioTrackSink(AudioTrack track) {
            this.track = track;
        }

        @Override
        public void play() {
            try { track.play(); } catch (RuntimeException ignored) {}
        }

        @Override
        public void pause() {
            try { track.pause(); } catch (RuntimeException ignored) {}
        }

        @Override
        public void flush() {
            try { track.flush(); } catch (RuntimeException ignored) {}
        }

        @Override
        public void stop() {
            try { track.stop(); } catch (RuntimeException ignored) {}
        }

        @Override
        public void release() {
            try { track.release(); } catch (RuntimeException ignored) {}
        }

        @Override
        public void setVolume(float gain) {
            try { track.setVolume(gain); } catch (RuntimeException ignored) {}
        }

        @Override
        public int write(byte[] data, int offset, int length) {
            try {
                return track.write(data, offset, length, AudioTrack.WRITE_BLOCKING);
            } catch (RuntimeException ignored) {
                return -1;
            }
        }
    }
}
