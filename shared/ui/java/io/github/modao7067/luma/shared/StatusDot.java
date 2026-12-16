package io.github.modao7067.luma.shared;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.Gravity;
import android.view.View;
import android.widget.TextView;
import com.termux.terminal.TerminalSession;

final class StatusDot extends TextView {
    private final Handler handler = new Handler(Looper.getMainLooper());
    private int state = -1;
    private boolean pulsePosted;
    private boolean bright = true;
    private boolean activityActive = true;
    private long pulseUntil;
    private static final long OUTPUT_PULSE_MS = 1200;
    private final Runnable pulse = new Runnable() {
        @Override public void run() {
            pulsePosted = false;
            if (!canBlink()) { showFilled(true); return; }
            showFilled(!bright);
            schedulePulse();
        }
    };

    StatusDot(Context context) {
        super(context);
        setGravity(Gravity.CENTER);
        setTextSize(10f);
        setText("●");
        setState(TerminalSession.COMMAND_NONE);
    }

    private static final int COMMAND_BLOCKED = 4;
    private static final int STATUS_KIND_PERMISSION = 1;
    private static final int STATUS_KIND_QUESTION = 2;
    private static final int STATUS_KIND_AUTH = 3;
    private static final int COLOR_BLOCKED = 0xffd97757;

    void setCompact(boolean compact) {
        setTextSize(compact ? 7.5f : 10f);
    }

    void showSession(TerminalSession session) {
        int next = session == null ? TerminalSession.COMMAND_NONE
            : session.getPid() < 0 ? TerminalSession.COMMAND_FAILED : session.getCommandState();
        setState(next, 0, "");
    }

    void showSession(TerminalSession session, int blockedKind, String detail) {
        int next = session == null ? TerminalSession.COMMAND_NONE
            : session.getPid() < 0 ? TerminalSession.COMMAND_FAILED : session.getCommandState();
        setState(next, blockedKind, detail == null ? "" : detail);
    }

    void setActivityActive(boolean active) { activityActive = active; updateBlink(); }

    void onOutput(TerminalSession session) {
        showSession(session);
        if (state == TerminalSession.COMMAND_RUNNING && canShowActivity()) {
            pulseUntil = SystemClock.uptimeMillis() + OUTPUT_PULSE_MS;
            updateBlink();
        }
    }

    private void setState(int value) {
        setState(value, 0, "");
    }

    private void setState(int value, int blockedKind, String detail) {
        boolean changed = state != value;
        if (!changed) {
            updateDescription(value, blockedKind, detail);
            updateBlink();
            return;
        }
        state = value;
        pulseUntil = (value == COMMAND_BLOCKED && canShowActivity())
            ? (SystemClock.uptimeMillis() + OUTPUT_PULSE_MS) : 0;
        setVisibility(value == TerminalSession.COMMAND_NONE ? View.GONE : View.VISIBLE);
        setTextColor(value == COMMAND_BLOCKED ? COLOR_BLOCKED
            : value == TerminalSession.COMMAND_RUNNING ? 0xffffffff
            : value == TerminalSession.COMMAND_SUCCESS ? 0xff9fdf91 : 0xffff7777);
        updateDescription(value, blockedKind, detail);
        updateBlink();
    }

    private void updateDescription(int value, int blockedKind, String detail) {
        String base;
        if (value == COMMAND_BLOCKED) {
            if (blockedKind == STATUS_KIND_PERMISSION)
                base = com.termux.terminal.LumaLang.tr("等待审批", "Approval required");
            else if (blockedKind == STATUS_KIND_QUESTION)
                base = com.termux.terminal.LumaLang.tr("等待回答", "Question waiting");
            else if (blockedKind == STATUS_KIND_AUTH)
                base = com.termux.terminal.LumaLang.tr("需要登录", "Authentication required");
            else
                base = com.termux.terminal.LumaLang.tr("等待用户输入", "Waiting for user input");
        } else if (value == TerminalSession.COMMAND_RUNNING) {
            base = com.termux.terminal.LumaLang.tr("命令运行中", "Command running");
        } else if (value == TerminalSession.COMMAND_SUCCESS) {
            base = com.termux.terminal.LumaLang.tr("命令成功完成", "Command succeeded");
        } else if (value == TerminalSession.COMMAND_FAILED) {
            base = com.termux.terminal.LumaLang.tr("命令失败或会话已结束", "Command failed or session ended");
        } else {
            base = com.termux.terminal.LumaLang.tr("尚未运行命令", "No command run yet");
        }
        setContentDescription(detail == null || detail.isEmpty() ? base : (base + ": " + detail));
    }

    private void showFilled(boolean filled) {
        if (bright == filled) return;
        bright = filled;
        setText(filled ? "●" : "○");
    }

    private boolean canShowActivity() {
        return activityActive && isAttachedToWindow()
            && isShown() && getWindowVisibility() == VISIBLE && hasWindowFocus();
    }

    private boolean canBlink() {
        return (state == TerminalSession.COMMAND_RUNNING || state == COMMAND_BLOCKED)
            && canShowActivity() && SystemClock.uptimeMillis() < pulseUntil;
    }

    private void schedulePulse() {
        if (!pulsePosted && canBlink()) {
            pulsePosted = true;
            handler.postDelayed(pulse, Math.min(600, Math.max(1, pulseUntil - SystemClock.uptimeMillis())));
        }
    }

    private void updateBlink() {
        if (handler == null || pulse == null) return;
        if (canBlink()) schedulePulse();
        else { handler.removeCallbacks(pulse); pulsePosted = false; pulseUntil = 0; showFilled(true); }
    }

    @Override protected void onAttachedToWindow() { super.onAttachedToWindow(); updateBlink(); }
    @Override protected void onDetachedFromWindow() {
        handler.removeCallbacks(pulse); pulsePosted = false; pulseUntil = 0; showFilled(true);
        super.onDetachedFromWindow();
    }
    @Override protected void onVisibilityChanged(View changed, int visibility) { super.onVisibilityChanged(changed, visibility); updateBlink(); }
    @Override protected void onWindowVisibilityChanged(int visibility) { super.onWindowVisibilityChanged(visibility); updateBlink(); }
    @Override public void onWindowFocusChanged(boolean focused) { super.onWindowFocusChanged(focused); updateBlink(); }
}
