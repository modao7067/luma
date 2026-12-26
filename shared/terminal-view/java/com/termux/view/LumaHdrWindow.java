package com.termux.view;

import android.app.Activity;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.pm.ActivityInfo;
import android.os.Build;
import android.view.Display;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;

import androidx.annotation.RequiresApi;

import java.lang.ref.WeakReference;
import java.util.WeakHashMap;
import java.util.function.Consumer;

@RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
final class LumaHdrWindow {

    interface Host {
        Object windowToken();
        boolean isHdrAvailable();
        int getColorMode();
        void setColorMode(int colorMode);
        float getDesiredHdrHeadroom();
        void setDesiredHdrHeadroom(float headroom);
        float getHdrSdrRatio();
        void registerListener(Runnable listener);
        void unregisterListener(Runnable listener);
        void rebindDisplayIfChanged(Runnable listener);

        default Object displayToken() {
            return null;
        }

        default boolean hasActiveListener() {
            return true;
        }

        default void setHdrState(int colorMode, float headroom) {
            if (colorMode == ActivityInfo.COLOR_MODE_HDR) {
                setDesiredHdrHeadroom(headroom);
                setColorMode(colorMode);
            } else {
                setColorMode(colorMode);
                setDesiredHdrHeadroom(headroom);
            }
        }

        default void clearBoundWindow() {
        }
    }

    private static final class ViewHost implements Host {
        private final WeakReference<View> mViewRef;
        private WeakReference<Window> mBoundWindowRef;
        private WeakReference<Display> mBoundDisplayRef;
        private WeakReference<Display> mFailedDisplayRef;
        private Consumer<Display> mDisplayConsumer;

        ViewHost(View view) {
            mViewRef = new WeakReference<>(view);
        }

        private View currentView() {
            return mViewRef.get();
        }

        private Display currentDisplay() {
            View view = currentView();
            return view != null ? view.getDisplay() : null;
        }

        private Window currentWindow() {
            View view = currentView();
            if (view == null) return null;
            Activity activity = findActivity(view.getContext());
            return activity != null ? activity.getWindow() : null;
        }

        private Window targetWindow() {
            Window window = currentWindow();
            if (window != null) {
                mBoundWindowRef = new WeakReference<>(window);
                return window;
            }
            return mBoundWindowRef != null ? mBoundWindowRef.get() : null;
        }

        private static Consumer<Display> createDisplayConsumer(Runnable listener) {
            return ignored -> listener.run();
        }

        @Override
        public Object windowToken() {
            return currentWindow();
        }

        @Override
        public Object displayToken() {
            return currentDisplay();
        }

        @Override
        public boolean isHdrAvailable() {
            Window window = currentWindow();
            Display display = currentDisplay();
            return window != null && display != null && display.isHdrSdrRatioAvailable();
        }

        @Override
        public boolean hasActiveListener() {
            Display display = currentDisplay();
            if (display == null) return false;
            if (mDisplayConsumer != null && mBoundDisplayRef != null && mBoundDisplayRef.get() == display) {
                return true;
            }
            return mFailedDisplayRef != null && mFailedDisplayRef.get() == display;
        }

        @Override
        public int getColorMode() {
            Window window = targetWindow();
            return window != null ? window.getColorMode() : ActivityInfo.COLOR_MODE_DEFAULT;
        }

        @Override
        public void setColorMode(int colorMode) {
            Window window = targetWindow();
            if (window != null) window.setColorMode(colorMode);
        }

        @Override
        public float getDesiredHdrHeadroom() {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.VANILLA_ICE_CREAM) return 0f;
            Window window = targetWindow();
            return window != null ? window.getDesiredHdrHeadroom() : 0f;
        }

        @Override
        public void setDesiredHdrHeadroom(float headroom) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.VANILLA_ICE_CREAM) return;
            Window window = targetWindow();
            if (window != null) {
                window.setDesiredHdrHeadroom(sanitizeDesiredHeadroom(headroom));
            }
        }

        @Override
        public void setHdrState(int colorMode, float headroom) {
            Window window = targetWindow();
            if (window == null) return;
            WindowManager.LayoutParams attrs = window.getAttributes();
            if (attrs != null) {
                WindowManager.LayoutParams copy = new WindowManager.LayoutParams();
                copy.copyFrom(attrs);
                copy.setColorMode(colorMode);
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) {
                    copy.setDesiredHdrHeadroom(sanitizeDesiredHeadroom(headroom));
                }
                window.setAttributes(copy);
            } else {
                Host.super.setHdrState(colorMode, headroom);
            }
        }

        @Override
        public float getHdrSdrRatio() {
            Display display = currentDisplay();
            if (display == null && mBoundDisplayRef != null) display = mBoundDisplayRef.get();
            if (display == null || !display.isHdrSdrRatioAvailable()) return 1f;
            return display.getHdrSdrRatio();
        }

        @Override
        public void registerListener(Runnable listener) {
            unregisterListener(listener);
            View view = currentView();
            if (view == null) return;
            Display display = view.getDisplay();
            if (display == null || !display.isHdrSdrRatioAvailable()) return;
            Consumer<Display> consumer = createDisplayConsumer(listener);
            try {
                display.registerHdrSdrRatioChangedListener(view.getContext().getMainExecutor(), consumer);
                mBoundDisplayRef = new WeakReference<>(display);
                mFailedDisplayRef = null;
                mDisplayConsumer = consumer;
            } catch (RuntimeException ignored) {
                mFailedDisplayRef = new WeakReference<>(display);
            }
        }

        @Override
        public void unregisterListener(Runnable listener) {
            Display display = mBoundDisplayRef != null ? mBoundDisplayRef.get() : null;
            Consumer<Display> consumer = mDisplayConsumer;
            mBoundDisplayRef = null;
            mFailedDisplayRef = null;
            mDisplayConsumer = null;
            if (display != null && consumer != null) {
                try {
                    display.unregisterHdrSdrRatioChangedListener(consumer);
                } catch (RuntimeException ignored) {
                }
            }
        }

        @Override
        public void rebindDisplayIfChanged(Runnable listener) {
            Display display = currentDisplay();
            if (display == null || !display.isHdrSdrRatioAvailable()) {
                unregisterListener(listener);
                return;
            }
            Display bound = mBoundDisplayRef != null ? mBoundDisplayRef.get() : null;
            if (display == bound && mDisplayConsumer != null) {
                return;
            }
            registerListener(listener);
        }

        @Override
        public void clearBoundWindow() {
            mBoundWindowRef = null;
        }
    }

    private static final class WindowState {
        final WeakReference<Object> tokenRef;
        final int originalColorMode;
        final float originalDesiredHeadroom;
        final WeakHashMap<LumaHdrWindow, Integer> activePeaks = new WeakHashMap<>();
        final Runnable onRatioChanged = this::broadcastHeadroom;
        WeakReference<LumaHdrWindow> listenerOwnerRef;
        int maxPeak;

        WindowState(Object token, int originalColorMode, float originalDesiredHeadroom) {
            this.tokenRef = new WeakReference<>(token);
            this.originalColorMode = originalColorMode;
            this.originalDesiredHeadroom = originalDesiredHeadroom;
        }

        boolean matchesToken(Object token) {
            return token != null && tokenRef.get() == token;
        }

        boolean isListenerOwner(LumaHdrWindow client) {
            return listenerOwnerRef != null && listenerOwnerRef.get() == client;
        }

        private LumaHdrWindow firstActiveClient() {
            for (LumaHdrWindow client : activePeaks.keySet()) {
                if (client != null) return client;
            }
            return null;
        }

        private int computeMaxPeak() {
            int nextMax = 0;
            for (Integer value : activePeaks.values()) {
                if (value != null && value > nextMax) nextMax = value;
            }
            return nextMax;
        }

        void ensureListenerOwner(LumaHdrWindow fallback) {
            LumaHdrWindow owner = listenerOwnerRef != null ? listenerOwnerRef.get() : null;
            if (owner != null) return;
            listenerOwnerRef = new WeakReference<>(fallback);
            if (fallback.mHost.isHdrAvailable()) {
                fallback.mHost.registerListener(onRatioChanged);
            }
        }

        void attach(LumaHdrWindow client, int peak) {
            activePeaks.put(client, peak);
            LumaHdrWindow owner = listenerOwnerRef != null ? listenerOwnerRef.get() : null;
            if (owner == null) {
                listenerOwnerRef = new WeakReference<>(client);
                int nextMax = computeMaxPeak();
                maxPeak = nextMax;
                float headroom = nextMax > 0 ? sanitizeDesiredHeadroom(nextMax * 0.1f) : originalDesiredHeadroom;
                client.mHost.setHdrState(ActivityInfo.COLOR_MODE_HDR, headroom);
                if (client.mHost.isHdrAvailable()) {
                    client.mHost.registerListener(onRatioChanged);
                }
                return;
            }
            updateDesiredHeadroom();
        }

        void updatePeak(LumaHdrWindow client, int peak) {
            activePeaks.put(client, peak);
            updateDesiredHeadroom();
        }

        void detach(LumaHdrWindow client) {
            if (activePeaks.remove(client) == null) return;
            LumaHdrWindow owner = listenerOwnerRef != null ? listenerOwnerRef.get() : null;
            LumaHdrWindow nextOwner = firstActiveClient();
            if (nextOwner == null) {
                Host host = owner != null ? owner.mHost : client.mHost;
                host.unregisterListener(onRatioChanged);
                host.setHdrState(originalColorMode, originalDesiredHeadroom);
                host.clearBoundWindow();
                if (host != client.mHost) client.mHost.clearBoundWindow();
                listenerOwnerRef = null;
                maxPeak = 0;
                Object token = tokenRef.get();
                if (token != null) sWindows.remove(token);
                return;
            }
            if (owner == client || owner == null) {
                if (owner == client) {
                    client.mHost.unregisterListener(onRatioChanged);
                }
                listenerOwnerRef = new WeakReference<>(nextOwner);
                if (nextOwner.mHost.isHdrAvailable()) {
                    nextOwner.mHost.registerListener(onRatioChanged);
                }
            }
            client.mHost.clearBoundWindow();
            updateDesiredHeadroom();
        }

        void updateDesiredHeadroom() {
            int nextMax = computeMaxPeak();
            LumaHdrWindow owner = listenerOwnerRef != null ? listenerOwnerRef.get() : null;
            if (owner == null) {
                owner = firstActiveClient();
                if (owner == null) return;
                listenerOwnerRef = new WeakReference<>(owner);
                if (owner.mHost.isHdrAvailable()) {
                    owner.mHost.registerListener(onRatioChanged);
                }
            }
            if (nextMax == maxPeak) return;
            maxPeak = nextMax;
            owner.mHost.setDesiredHdrHeadroom(nextMax > 0 ? sanitizeDesiredHeadroom(nextMax * 0.1f) : originalDesiredHeadroom);
        }

        void broadcastHeadroom() {
            LumaHdrWindow owner = listenerOwnerRef != null ? listenerOwnerRef.get() : null;
            if (owner == null) return;
            float ratio = owner.mHost.isHdrAvailable() ? sanitizeHeadroom(owner.mHost.getHdrSdrRatio()) : 1f;
            for (LumaHdrWindow client : activePeaks.keySet()) {
                if (client != null) client.publish(ratio);
            }
        }
    }

    private static final WeakHashMap<Object, WindowState> sWindows = new WeakHashMap<>();

    private final Host mHost;
    private final Consumer<Float> mHeadroom;
    private WindowState mState;
    private int mPeak;
    private float mPublishedHeadroom = 1f;
    private WeakReference<Object> mBoundDisplayRef;
    private WeakReference<Object> mUnavailableTokenRef;
    private WeakReference<Object> mUnavailableDisplayRef;

    LumaHdrWindow(View view, Consumer<Float> headroom) {
        this(new ViewHost(view), headroom);
    }

    LumaHdrWindow(Host host, Consumer<Float> headroom) {
        mHost = host;
        mHeadroom = headroom;
    }

    void request(int peak) {
        int target = peak > 0 ? peak : 0;
        if (target == 0) {
            release();
            return;
        }
        Object token = mHost.windowToken();
        Object display = mHost.displayToken();
        if (token == null || !mHost.isHdrAvailable()) {
            if (mState != null) release();
            if (token != null && display != null) {
                mUnavailableTokenRef = new WeakReference<>(token);
                mUnavailableDisplayRef = new WeakReference<>(display);
            } else {
                mUnavailableTokenRef = null;
                mUnavailableDisplayRef = null;
            }
            return;
        }
        if (mState != null && !mState.matchesToken(token)) {
            release();
        }
        mUnavailableTokenRef = null;
        mUnavailableDisplayRef = null;
        if (mState == null) {
            WindowState state = sWindows.get(token);
            if (state == null) {
                state = new WindowState(token, mHost.getColorMode(), mHost.getDesiredHdrHeadroom());
                sWindows.put(token, state);
            }
            mState = state;
            mPeak = target;
            mBoundDisplayRef = display != null ? new WeakReference<>(display) : null;
            state.attach(this, target);
        } else {
            if (target != mPeak) {
                mPeak = target;
                mState.updatePeak(this, target);
            }
            mBoundDisplayRef = display != null ? new WeakReference<>(display) : null;
            mState.ensureListenerOwner(this);
            if (mState.isListenerOwner(this)) {
                mHost.rebindDisplayIfChanged(mState.onRatioChanged);
            }
        }
        publish(mHost.getHdrSdrRatio());
    }

    boolean isSatisfied(int peak) {
        int target = peak > 0 ? peak : 0;
        if (target == 0) {
            return mState == null && mPeak == 0;
        }
        if (mState != null) {
            return mPeak == target && isCurrentBindingValid();
        }
        Object unavailableToken = mUnavailableTokenRef != null ? mUnavailableTokenRef.get() : null;
        Object unavailableDisplay = mUnavailableDisplayRef != null ? mUnavailableDisplayRef.get() : null;
        if (unavailableToken == null || unavailableDisplay == null) {
            return false;
        }
        return mHost.windowToken() == unavailableToken
                && mHost.displayToken() == unavailableDisplay
                && !mHost.isHdrAvailable();
    }

    private boolean isCurrentBindingValid() {
        if (mState == null) return false;
        Object token = mHost.windowToken();
        if (!mState.matchesToken(token) || !mHost.isHdrAvailable()) {
            return false;
        }
        Object display = mHost.displayToken();
        Object boundDisplay = mBoundDisplayRef != null ? mBoundDisplayRef.get() : null;
        if (display != boundDisplay) {
            return false;
        }
        return !mState.isListenerOwner(this) || mHost.hasActiveListener();
    }

    int activePeak() {
        return mState != null ? mPeak : 0;
    }

    static int activeWindowCount() {
        return sWindows.size();
    }

    private void release() {
        mBoundDisplayRef = null;
        mUnavailableTokenRef = null;
        mUnavailableDisplayRef = null;
        if (mState != null) {
            WindowState state = mState;
            mState = null;
            mPeak = 0;
            state.detach(this);
        } else {
            mPeak = 0;
            mHost.clearBoundWindow();
        }
        publish(1f);
    }

    private void publish(float ratio) {
        float sanitized = sanitizeHeadroom(ratio);
        if (sanitized == mPublishedHeadroom) return;
        mPublishedHeadroom = sanitized;
        mHeadroom.accept(sanitized);
    }

    private static float sanitizeHeadroom(float ratio) {
        return Float.isFinite(ratio) ? Math.max(1f, ratio) : 1f;
    }

    private static float sanitizeDesiredHeadroom(float headroom) {
        if (!(headroom > 0f) || !Float.isFinite(headroom)) return 0f;
        return Math.min(10000f, Math.max(1f, headroom));
    }

    private static Activity findActivity(Context context) {
        while (context instanceof ContextWrapper) {
            if (context instanceof Activity) return (Activity) context;
            context = ((ContextWrapper) context).getBaseContext();
        }
        return null;
    }
}
