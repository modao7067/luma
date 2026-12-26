package com.termux.view;

import android.content.Context;
import android.os.Build;
import android.os.SystemClock;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.os.VibratorManager;
import android.view.HapticFeedbackConstants;
import android.view.View;

public final class LumaHapticsEngine {
    public static final int PRESET_CUSTOM = 0;
    public static final int PRESET_CLICK = 1;
    public static final int PRESET_HEAVY = 2;
    public static final int PRESET_DOUBLE = 3;
    public static final int PRESET_SOFT_PURR = 4;
    public static final long MIN_PULSE_GAP_MS = 16L;

    public interface Clock {
        long uptimeMillis();
    }

    public interface Backend {
        boolean isEnabled();
        boolean vibrateOneShot(int durationMs, int amplitude);
        boolean vibratePredefined(int preset, int fallbackDurationMs, int fallbackAmplitude);
        boolean vibrateDoubleClick(int amplitude);
        boolean performFallback(View view, int preset);
        void cancel();
    }

    private final Backend backend;
    private final Clock clock;
    private long lastPulseMs = Long.MIN_VALUE;

    public LumaHapticsEngine(Context context) {
        this(new AndroidBackend(context == null ? null : context.getApplicationContext()), SystemClock::uptimeMillis);
    }

    public LumaHapticsEngine(Backend backend, Clock clock) {
        this.backend = java.util.Objects.requireNonNull(backend);
        this.clock = clock == null ? SystemClock::uptimeMillis : clock;
    }

    public boolean trigger(View view, int durationMs, int strength, int preset) {
        if (durationMs <= 0) {
            backend.cancel();
            return true;
        }
        if (!backend.isEnabled()) {
            return false;
        }
        long now = clock.uptimeMillis();
        if (lastPulseMs != Long.MIN_VALUE && now - lastPulseMs < MIN_PULSE_GAP_MS) {
            return false;
        }
        lastPulseMs = now;

        int clampedDuration = Math.max(1, Math.min(200, durationMs));
        int clampedStrength = Math.max(1, Math.min(255, strength <= 0 ? 128 : strength));
        int clampedPreset = (preset < PRESET_CUSTOM || preset > PRESET_SOFT_PURR) ? PRESET_CUSTOM : preset;

        boolean fired;
        switch (clampedPreset) {
            case PRESET_CLICK:
                fired = backend.vibratePredefined(PRESET_CLICK, 10, Math.max(160, clampedStrength));
                break;
            case PRESET_HEAVY:
                fired = backend.vibratePredefined(PRESET_HEAVY, 28, 255);
                break;
            case PRESET_DOUBLE:
                fired = backend.vibrateDoubleClick(Math.max(160, clampedStrength));
                break;
            case PRESET_SOFT_PURR: {
                int purrDuration = Math.max(20, Math.min(200, clampedDuration));
                int purrAmplitude = Math.max(30, Math.min(110, clampedStrength));
                fired = backend.vibrateOneShot(purrDuration, purrAmplitude);
                break;
            }
            default:
                fired = backend.vibrateOneShot(clampedDuration, clampedStrength);
                break;
        }
        if (!fired) {
            return backend.performFallback(view, clampedPreset);
        }
        return true;
    }

    public void cancel() {
        backend.cancel();
    }

    private static final class AndroidBackend implements Backend {
        private final Context context;
        private Vibrator vibrator;
        private boolean vibratorResolved;

        AndroidBackend(Context context) {
            this.context = context;
        }

        private Vibrator resolveVibrator() {
            if (vibratorResolved) return vibrator;
            vibratorResolved = true;
            if (context == null) return null;
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    VibratorManager manager = context.getSystemService(VibratorManager.class);
                    if (manager != null) {
                        Vibrator candidate = manager.getDefaultVibrator();
                        if (candidate != null && candidate.hasVibrator()) {
                            vibrator = candidate;
                            return vibrator;
                        }
                    }
                }
                Vibrator candidate = context.getSystemService(Vibrator.class);
                if (candidate != null && candidate.hasVibrator()) {
                    vibrator = candidate;
                }
            } catch (RuntimeException ignored) {
                vibrator = null;
            }
            return vibrator;
        }

        private static int resolveAmplitude(Vibrator v, int amplitude) {
            return v.hasAmplitudeControl()
                ? Math.max(1, Math.min(255, amplitude))
                : VibrationEffect.DEFAULT_AMPLITUDE;
        }

        @Override
        public boolean isEnabled() {
            return LumaHapticsPrefs.isEnabled(context);
        }

        @Override
        public boolean vibrateOneShot(int durationMs, int amplitude) {
            Vibrator v = resolveVibrator();
            if (v == null) return false;
            try {
                v.vibrate(VibrationEffect.createOneShot(durationMs, resolveAmplitude(v, amplitude)));
                return true;
            } catch (RuntimeException ignored) {
                return false;
            }
        }

        @Override
        public boolean vibratePredefined(int preset, int fallbackDurationMs, int fallbackAmplitude) {
            Vibrator v = resolveVibrator();
            if (v == null) return false;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                int effectId = preset == PRESET_HEAVY
                    ? VibrationEffect.EFFECT_HEAVY_CLICK
                    : VibrationEffect.EFFECT_CLICK;
                try {
                    v.vibrate(VibrationEffect.createPredefined(effectId));
                    return true;
                } catch (RuntimeException ignored) {
                }
            }
            return vibrateOneShot(fallbackDurationMs, fallbackAmplitude);
        }

        @Override
        public boolean vibrateDoubleClick(int amplitude) {
            Vibrator v = resolveVibrator();
            if (v == null) return false;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                try {
                    v.vibrate(VibrationEffect.createPredefined(VibrationEffect.EFFECT_DOUBLE_CLICK));
                    return true;
                } catch (RuntimeException ignored) {
                }
            }
            try {
                long[] timings = new long[]{0L, 14L, 36L, 18L};
                if (v.hasAmplitudeControl()) {
                    int amp = Math.max(1, Math.min(255, amplitude));
                    v.vibrate(VibrationEffect.createWaveform(timings, new int[]{0, amp, 0, amp}, -1));
                } else {
                    v.vibrate(VibrationEffect.createWaveform(timings, -1));
                }
                return true;
            } catch (RuntimeException ignored) {
                return false;
            }
        }

        @Override
        public boolean performFallback(View view, int preset) {
            if (view == null) return false;
            int constant;
            switch (preset) {
                case PRESET_CLICK:
                    constant = HapticFeedbackConstants.KEYBOARD_TAP;
                    break;
                case PRESET_HEAVY:
                    constant = HapticFeedbackConstants.LONG_PRESS;
                    break;
                case PRESET_DOUBLE:
                    constant = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R
                        ? HapticFeedbackConstants.CONFIRM
                        : HapticFeedbackConstants.LONG_PRESS;
                    break;
                default:
                    constant = HapticFeedbackConstants.CLOCK_TICK;
                    break;
            }
            try {
                return view.performHapticFeedback(constant);
            } catch (RuntimeException ignored) {
                return false;
            }
        }

        @Override
        public void cancel() {
            Vibrator v = resolveVibrator();
            if (v == null) return;
            try {
                v.cancel();
            } catch (RuntimeException ignored) {
            }
        }
    }
}
