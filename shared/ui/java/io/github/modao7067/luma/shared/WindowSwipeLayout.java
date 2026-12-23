package io.github.modao7067.luma.shared;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.content.Context;
import android.view.InputDevice;
import android.view.MotionEvent;
import android.view.VelocityTracker;
import android.view.ViewConfiguration;
import android.view.animation.DecelerateInterpolator;
import android.widget.FrameLayout;

final class WindowSwipeLayout extends FrameLayout {
    interface Listener {
        boolean canSwipe();
        boolean hasNeighbor(int direction);
        void swipe(int direction);
    }

    private final int touchSlop;
    private final float flingVelocity;
    private Listener listener;
    private VelocityTracker velocity;
    private float downX;
    private float downY;
    private boolean tracking;
    private boolean dragging;
    private boolean animating;

    WindowSwipeLayout(Context context) {
        super(context);
        ViewConfiguration vc = ViewConfiguration.get(context);
        touchSlop = vc.getScaledTouchSlop();
        flingVelocity = Math.max(vc.getScaledMinimumFlingVelocity() * 4f, 650f * context.getResources().getDisplayMetrics().density);
    }

    void setListener(Listener value) {
        listener = value;
    }

    @Override
    protected void onDetachedFromWindow() {
        recycle();
        animate().setListener(null).cancel();
        setTranslationX(0f);
        setAlpha(1f);
        tracking = false;
        dragging = false;
        animating = false;
        super.onDetachedFromWindow();
    }

    @Override
    public boolean onInterceptTouchEvent(MotionEvent event) {
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                downX = event.getX();
                downY = event.getY();
                boolean isMouse = event.isFromSource(InputDevice.SOURCE_MOUSE)
                    || event.getToolType(0) == MotionEvent.TOOL_TYPE_MOUSE;
                tracking = !animating && !isMouse && listener != null && event.getPointerCount() == 1 && listener.canSwipe();
                dragging = false;
                if (tracking) {
                    recycle();
                    velocity = VelocityTracker.obtain();
                    velocity.addMovement(event);
                }
                return false;
            case MotionEvent.ACTION_MOVE:
                if (!tracking) return false;
                if (event.getPointerCount() > 1) {
                    tracking = false;
                    recycle();
                    return false;
                }
                velocity.addMovement(event);
                float dx = event.getX() - downX;
                float dy = event.getY() - downY;
                if (Math.abs(dx) > touchSlop * 2 && Math.abs(dx) > Math.abs(dy) * 2.2f) {
                    dragging = true;
                    downX = event.getX() - Math.signum(dx) * touchSlop;
                    getParent().requestDisallowInterceptTouchEvent(true);
                    return true;
                }
                if (Math.abs(dy) > touchSlop * 2) {
                    tracking = false;
                    recycle();
                }
                return false;
            case MotionEvent.ACTION_POINTER_DOWN:
                tracking = false;
                recycle();
                return false;
            default:
                if (!dragging) {
                    tracking = false;
                    recycle();
                }
                return dragging;
        }
    }

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        if (!dragging) return super.onTouchEvent(event);
        if (velocity != null) velocity.addMovement(event);
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_MOVE: {
                float dx = event.getX() - downX;
                int direction = dx < 0 ? 1 : -1;
                float offset = listener.hasNeighbor(direction) ? dx * 0.45f : dx * 0.12f;
                animate().setListener(null).cancel();
                setTranslationX(offset);
                setAlpha(1f);
                return true;
            }
            case MotionEvent.ACTION_UP: {
                float dx = event.getX() - downX;
                float vx = 0f;
                if (velocity != null) {
                    velocity.computeCurrentVelocity(1000);
                    vx = velocity.getXVelocity();
                }
                int direction = dx < 0 ? 1 : -1;
                boolean far = Math.abs(dx) > getWidth() * 0.22f || (Math.abs(vx) > flingVelocity && Math.signum(vx) == Math.signum(dx));
                finishDrag(far && listener.hasNeighbor(direction) ? direction : 0);
                return true;
            }
            case MotionEvent.ACTION_CANCEL:
                finishDrag(0);
                return true;
            default:
                return true;
        }
    }

    private void finishDrag(int direction) {
        dragging = false;
        tracking = false;
        recycle();
        if (direction == 0) {
            settle(0f, 1f, 160L, null);
            return;
        }
        animating = true;
        float out = -direction * getWidth() * 0.18f;
        settle(out, 0f, 110L, () -> {
            listener.swipe(direction);
            setTranslationX(-out);
            setAlpha(0f);
            settle(0f, 1f, 170L, () -> animating = false);
        });
    }

    private void settle(float targetX, float targetAlpha, long duration, Runnable end) {
        animate().setListener(null).cancel();
        animate()
            .translationX(targetX)
            .alpha(targetAlpha)
            .setDuration(duration)
            .setInterpolator(new DecelerateInterpolator(1.4f))
            .setListener(new AnimatorListenerAdapter() {
                private boolean canceled;
                @Override
                public void onAnimationCancel(Animator animation) {
                    canceled = true;
                    animating = false;
                }
                @Override
                public void onAnimationEnd(Animator animation) {
                    animate().setListener(null);
                    if (!canceled && end != null) {
                        end.run();
                    }
                }
            })
            .start();
    }

    private void recycle() {
        if (velocity != null) {
            velocity.recycle();
            velocity = null;
        }
    }
}
