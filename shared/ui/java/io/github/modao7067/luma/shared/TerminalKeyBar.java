package io.github.modao7067.luma.shared;

import android.content.Context;
import android.graphics.Color;
import android.os.SystemClock;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import com.termux.terminal.KeyHandler;
import com.termux.terminal.LumaLang;
import com.termux.terminal.TerminalBuffer;
import com.termux.terminal.TerminalEmulator;
import com.termux.terminal.TerminalRenderFrame;
import com.termux.terminal.TerminalRow;
import com.termux.terminal.TerminalSession;
import com.termux.terminal.TextStyle;
import com.termux.view.TerminalExtraKeysPrefs;
import com.termux.view.TerminalView;
import io.github.modao7067.luma.shared.keys.SpecialButton;
import io.github.modao7067.luma.shared.keys.SpecialButtonState;
import io.github.modao7067.luma.shared.keys.VirtualKeyButton;
import io.github.modao7067.luma.shared.keys.VirtualKeysConstants;
import io.github.modao7067.luma.shared.keys.VirtualKeysInfo;
import io.github.modao7067.luma.shared.keys.VirtualKeysView;
import java.util.ArrayList;
import java.util.List;

final class TerminalKeyBar {
    interface Host {
        TerminalView terminal();
        TerminalSession session();
        boolean previewShowing();
        void showWindows();
        void toggleKeyboard();
    }

    static final class ScreenSnapshot {
        final int rows;
        final int cols;
        final int cursorRow;
        final int cursorCol;
        final String[][] cells;
        final long[][] styles;
        final boolean[] lineWrap;
        final int[] palette;
        final boolean wrappedFromAbove;

        ScreenSnapshot(int rows, int cols, int cursorRow, int cursorCol, String[][] cells, boolean[] lineWrap) {
            this(rows, cols, cursorRow, cursorCol, cells, null, lineWrap, null, false);
        }

        ScreenSnapshot(int rows, int cols, int cursorRow, int cursorCol, String[][] cells,
                       long[][] styles, boolean[] lineWrap, int[] palette, boolean wrappedFromAbove) {
            this.rows = rows;
            this.cols = cols;
            this.cursorRow = cursorRow;
            this.cursorCol = cursorCol;
            this.cells = cells;
            this.styles = styles;
            this.lineWrap = lineWrap;
            this.palette = palette;
            this.wrappedFromAbove = wrappedFromAbove;
        }

        static ScreenSnapshot capture(TerminalEmulator emulator, boolean checkWrapAbove) {
            if (emulator == null || emulator.isEmulatorDisposed()) return null;
            TerminalRenderFrame frame = emulator.getRenderFrame();
            if (frame == null || frame.screen == null || frame.sourceTopRow != 0) return null;
            TerminalBuffer screen = frame.screen;
            int rows = frame.rows;
            int cols = frame.columns;
            if (rows <= 0 || cols <= 0) return null;
            String[][] cells = new String[rows][cols];
            long[][] styles = new long[rows][cols];
            boolean[] wraps = new boolean[rows];
            for (int r = 0; r < rows; r++) {
                TerminalRow row = screen.allocateFullLineIfNecessary(r);
                wraps[r] = screen.getLineWrap(r);
                int x = 0;
                while (x < cols) {
                    int w = row.frameColumnWidth(x);
                    if (w <= 0) {
                        cells[r][x] = "";
                        styles[r][x] = row.getStyle(x);
                        x++;
                        continue;
                    }
                    int next = Math.min(cols, x + w);
                    int start = row.frameColumnStart(x);
                    int end = next < cols ? row.frameColumnStart(next) : row.getSpaceUsed();
                    cells[r][x] = end > start ? new String(row.mText, start, end - start) : " ";
                    long cellStyle = row.getStyle(x);
                    styles[r][x] = cellStyle;
                    for (int k = x + 1; k < next; k++) {
                        cells[r][k] = "";
                        styles[r][k] = cellStyle;
                    }
                    x = next;
                }
            }
            boolean wrappedAbove = false;
            if (checkWrapAbove && emulator.getViewportHistoryRows() > 0) {
                String joined = emulator.getSelectedText(0, -1, cols - 1, 0);
                wrappedAbove = joined != null && !joined.contains("\n");
            }
            int[] pal = frame.palette != null ? frame.palette.clone() : null;
            return new ScreenSnapshot(rows, cols, frame.cursorRow, frame.cursorColumn, cells, styles, wraps, pal, wrappedAbove);
        }
    }

    private static final int COMPACT_HEIGHT_DP = 46;
    private static final int LOOSE_HEIGHT_DP = 80;
    private static final long CLEAR_CAPTURE_TIMEOUT_MS = 600L;
    private static final String CTRL_PANEL =
        "[[{macro:'CTRL c',display:'^C'},{macro:'CTRL d',display:'^D'},{macro:'CTRL z',display:'^Z'},{macro:'CTRL l',display:'^L'},{macro:'CTRL r',display:'^R'}]]";

    private final Context context;
    private final Host host;
    private final VirtualKeysView view;
    private boolean compact;
    private boolean windowsLocked;
    private boolean cursorMayHaveSuffix = true;
    private TerminalSession clearUndoSession;
    private String clearUndoText;
    private TerminalSession pendingClearSession;
    private ScreenSnapshot pendingClearBefore;
    private boolean pendingAllowSuffix;
    private long pendingClearAt;
    private final Runnable expirePendingClear = this::cancelPendingClear;

    TerminalKeyBar(Context context, FrameLayout overlayHost, boolean windowsLocked, Host host) {
        this.context = context;
        this.host = host;
        this.windowsLocked = windowsLocked;
        view = new VirtualKeysView(context, null);
        view.setOverlayHost(overlayHost);
        view.setPadding(LumaUi.dp(context, 4), LumaUi.dp(context, 2), LumaUi.dp(context, 4), LumaUi.dp(context, 4));
        view.setBackgroundColor(0x0affffff);
        view.setButtonTextAllCaps(false);
        view.setButtonColors(LumaUi.TEXT_PRIMARY, LumaUi.ACCENT, Color.TRANSPARENT, 0x336da7ec);
        view.setButtonLegendColor(0xa0898781);
        view.setVirtualKeysViewClient(new VirtualKeysView.IVirtualKeysView() {
            public void onVirtualKeyButtonClick(View v, VirtualKeyButton info, Button b) { dispatch(info); }
            public boolean performVirtualKeyButtonHapticFeedback(View v, VirtualKeyButton i, Button b) { return false; }
        });
        reload();
    }

    VirtualKeysView view() { return view; }

    LinearLayout.LayoutParams layoutParams() { return new LinearLayout.LayoutParams(-1, height()); }

    void setWindowsLocked(boolean locked) {
        if (locked == windowsLocked) return;
        windowsLocked = locked;
        reload();
    }

    void syncPreference() {
        if (compact != TerminalExtraKeysPrefs.isCompact(context)) reload();
    }

    void toggleCompact() {
        TerminalExtraKeysPrefs.setCompact(context, !TerminalExtraKeysPrefs.isCompact(context));
        reload();
    }

    boolean isCompact() { return compact; }

    boolean readModifier(SpecialButton button) {
        return Boolean.TRUE.equals(view.readSpecialButton(button, true));
    }

    void resetModifiers() {
        for (SpecialButtonState state : view.getSpecialButtons().values()) {
            state.setIsLocked(false);
            state.setIsActive(false);
        }
    }

    void onSessionChanged() {
        clearUndoState();
        cursorMayHaveSuffix = true;
        view.cancelPendingPresses();
    }

    void onPaste() { clearUndoState(); }

    void onCodePointInput(int codePoint, boolean ctrl) {
        clearUndoState();
        if (ctrl || codePoint == 27) {
            cursorMayHaveSuffix = true;
        } else if (codePoint == '\r' || codePoint == '\n') {
            cursorMayHaveSuffix = false;
        }
    }

    void onKeyInput(int keyCode, boolean ctrlOrAlt) {
        if (!KeyEvent.isModifierKey(keyCode) && keyCode != KeyEvent.KEYCODE_BACK) clearUndoState();
        if (ctrlOrAlt || isNavigationKey(keyCode)) {
            cursorMayHaveSuffix = true;
        } else if (keyCode == KeyEvent.KEYCODE_ENTER || keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER) {
            cursorMayHaveSuffix = false;
        }
    }

    void onScreenUpdated(TerminalSession session) {
        if (pendingClearSession == null || session != pendingClearSession || session != host.session()) return;
        if (SystemClock.uptimeMillis() - pendingClearAt > CLEAR_CAPTURE_TIMEOUT_MS) {
            cancelPendingClear();
            return;
        }
        TerminalEmulator emulator = session.getEmulator();
        ScreenSnapshot after = ScreenSnapshot.capture(emulator, false);
        String cleared = extractClearedText(pendingClearBefore, after, pendingAllowSuffix);
        if (cleared == null) return;
        cancelPendingClear();
        cursorMayHaveSuffix = false;
        setClearUndo(session, cleared);
    }

    static String extractClearedText(ScreenSnapshot before, ScreenSnapshot after) {
        return extractClearedText(before, after, true);
    }

    static String extractClearedText(ScreenSnapshot before, ScreenSnapshot after, boolean allowSuffixAfterCursor) {
        if (before == null || after == null) return null;
        if (before.rows != after.rows || before.cols != after.cols || before.rows <= 0 || before.cols <= 0) return null;
        if (before.cursorRow < 0 || before.cursorRow >= before.rows || before.cursorCol < 0 || before.cursorCol > before.cols) return null;
        if (after.cursorRow < 0 || after.cursorRow >= before.rows || after.cursorCol < 0 || after.cursorCol > before.cols) return null;
        if (after.cursorRow > before.cursorRow) return null;
        if (after.cursorRow == before.cursorRow && after.cursorCol > before.cursorCol) return null;

        int startRow = after.cursorRow;
        int startCol = Math.min(after.cursorCol, before.cols);
        if (startRow == 0 && before.wrappedFromAbove) return null;
        if (startRow == 0 && startCol == 0) return null;

        int endRow = startRow;
        while (endRow + 1 < before.rows && before.lineWrap[endRow]) endRow++;
        if (startRow == 0 && endRow > 0 && endRow == before.rows - 1) return null;
        if (before.cursorRow > endRow) return null;

        for (int r = 0; r < startRow; r++) {
            if (!rowsIdentical(before, after, r)) return null;
        }
        for (int c = 0; c < startCol; c++) {
            if (!before.cells[startRow][c].equals(after.cells[startRow][c])) return null;
        }
        for (int r = endRow + 1; r < before.rows; r++) {
            if (!rowsIdentical(before, after, r)) return null;
        }
        for (int r = startRow + 1; r <= endRow; r++) {
            if (after.lineWrap[r - 1] || !rowBlank(after, r)) return null;
        }

        List<String> texts = new ArrayList<>();
        List<Long> cellStyles = before.styles != null ? new ArrayList<>() : null;
        int cursorIndex = -1;
        boolean anyChanged = false;

        for (int r = startRow; r <= endRow; r++) {
            int fromCol = r == startRow ? startCol : 0;
            int keepEnd;
            if (r < endRow) {
                if (before.cols > 1 && " ".equals(before.cells[r][before.cols - 1])
                    && !before.cells[r + 1][0].isEmpty() && before.cells[r + 1][1].isEmpty()) {
                    return null;
                }
                if (before.lineWrap[r] != after.lineWrap[r]) anyChanged = true;
                for (int c = fromCol; c < before.cols; c++) {
                    if (!before.cells[r][c].equals(after.cells[r][c])) anyChanged = true;
                }
                keepEnd = before.cols;
            } else {
                int toCol = before.cols;
                while (toCol > fromCol && before.cells[r][toCol - 1].equals(after.cells[r][toCol - 1])) {
                    toCol--;
                }
                int lastNonSpace = fromCol;
                for (int c = fromCol; c < toCol; c++) {
                    if (!before.cells[r][c].equals(after.cells[r][c])) anyChanged = true;
                    String cell = before.cells[r][c];
                    if (!cell.isEmpty() && !" ".equals(cell)) lastNonSpace = c + 1;
                }
                keepEnd = lastNonSpace;
                if (r == before.cursorRow && before.cursorCol > keepEnd) {
                    int limit = Math.min(before.cols, before.cursorCol);
                    boolean allSpacesToCursor = true;
                    for (int c = keepEnd; c < limit; c++) {
                        String cell = before.cells[r][c];
                        if (!cell.isEmpty() && !" ".equals(cell)) {
                            allSpacesToCursor = false;
                            break;
                        }
                    }
                    if (allSpacesToCursor) keepEnd = limit;
                }
            }
            for (int c = fromCol; c < keepEnd; c++) {
                if (r == before.cursorRow && c == before.cursorCol && cursorIndex < 0) cursorIndex = texts.size();
                texts.add(before.cells[r][c]);
                if (cellStyles != null) cellStyles.add(before.styles[r][c]);
            }
            if (r == before.cursorRow && before.cursorCol >= keepEnd && cursorIndex < 0) cursorIndex = texts.size();
        }

        if (!anyChanged || texts.isEmpty()) return null;
        if (cursorIndex < 0) cursorIndex = 0;

        int finalEnd = texts.size();
        boolean hasNonSpaceAfterCursor = false;
        for (int i = cursorIndex; i < texts.size(); i++) {
            if (!isBlankCell(texts.get(i))) {
                hasNonSpaceAfterCursor = true;
                break;
            }
        }

        if (hasNonSpaceAfterCursor) {
            if (cellStyles == null) return null;
            int firstGhost = -1;
            int lastNormalAfterCursor = -1;
            boolean normalAfterGhost = false;
            for (int i = cursorIndex; i < texts.size(); i++) {
                String cell = texts.get(i);
                if (isBlankCell(cell)) continue;
                boolean ghost = isGhostStyle(cellStyles.get(i), before.palette);
                if (ghost) {
                    if (firstGhost < 0) firstGhost = i;
                } else {
                    if (firstGhost >= 0) {
                        normalAfterGhost = true;
                        break;
                    }
                    lastNormalAfterCursor = i;
                }
            }
            if (firstGhost >= 0) {
                if (normalAfterGhost) return null;
                boolean hasNormalBeforeGhost = lastNormalAfterCursor >= 0;
                if (hasNormalBeforeGhost && !allowSuffixAfterCursor) return null;
                if ((hasNormalBeforeGhost || allowSuffixAfterCursor) && "#".equals(texts.get(firstGhost))) return null;
                finalEnd = hasNormalBeforeGhost ? lastNormalAfterCursor + 1 : cursorIndex;
            } else if (!allowSuffixAfterCursor) {
                return null;
            }
        }

        StringBuilder out = new StringBuilder();
        for (int i = 0; i < finalEnd; i++) out.append(texts.get(i));
        String text = out.toString().replace("\r", "").replace("\n", "");
        return text.isEmpty() ? null : text;
    }

    private static boolean rowsIdentical(ScreenSnapshot a, ScreenSnapshot b, int r) {
        if (a.lineWrap[r] != b.lineWrap[r]) return false;
        for (int c = 0; c < a.cols; c++) {
            if (!a.cells[r][c].equals(b.cells[r][c])) return false;
        }
        return true;
    }

    private static boolean rowBlank(ScreenSnapshot s, int r) {
        for (int c = 0; c < s.cols; c++) {
            if (!isBlankCell(s.cells[r][c])) return false;
        }
        return true;
    }

    private static boolean isBlankCell(String cell) {
        return cell.isEmpty() || " ".equals(cell);
    }

    static boolean isGhostStyle(long style, int[] palette) {
        if ((TextStyle.decodeEffect(style) & TextStyle.CHARACTER_ATTRIBUTE_DIM) != 0) return true;
        int fore = TextStyle.decodeForeColor(style);
        if (fore == TextStyle.COLOR_INDEX_FOREGROUND) return false;
        if ((fore & 0xff000000) == 0) {
            return fore == 8 || (fore >= 236 && fore <= 249);
        }
        if (palette != null && palette.length > 8 && (fore & 0xffffff) == (palette[8] & 0xffffff)) return true;
        int r = (fore >>> 16) & 0xff;
        int g = (fore >>> 8) & 0xff;
        int b = fore & 0xff;
        int chroma = Math.max(r, Math.max(g, b)) - Math.min(r, Math.min(g, b));
        if (chroma > 36) return false;
        int fg = palette != null && palette.length > 256 ? palette[256] : 0xffe4eaf5;
        int bg = palette != null && palette.length > 257 ? palette[257] : 0xff171d2b;
        int fgContrast = Math.abs(luminance(fg) - luminance(bg));
        int cellContrast = Math.abs(luminance(fore) - luminance(bg));
        return fgContrast > 0 && cellContrast * 100 < fgContrast * 72;
    }

    private static int luminance(int rgb) {
        int r = (rgb >>> 16) & 0xff;
        int g = (rgb >>> 8) & 0xff;
        int b = rgb & 0xff;
        return (299 * r + 587 * g + 114 * b) / 1000;
    }

    private static boolean isNavigationKey(int keyCode) {
        switch (keyCode) {
            case KeyEvent.KEYCODE_DPAD_LEFT:
            case KeyEvent.KEYCODE_DPAD_RIGHT:
            case KeyEvent.KEYCODE_DPAD_UP:
            case KeyEvent.KEYCODE_DPAD_DOWN:
            case KeyEvent.KEYCODE_MOVE_HOME:
            case KeyEvent.KEYCODE_MOVE_END:
            case KeyEvent.KEYCODE_PAGE_UP:
            case KeyEvent.KEYCODE_PAGE_DOWN:
            case KeyEvent.KEYCODE_ESCAPE:
                return true;
            default:
                return false;
        }
    }

    private int height() { return LumaUi.dp(context, compact ? COMPACT_HEIGHT_DP : LOOSE_HEIGHT_DP); }

    private void reload() {
        compact = TerminalExtraKeysPrefs.isCompact(context);
        cancelPendingClear();
        clearUndoSession = null;
        clearUndoText = null;
        try {
            view.reload(new VirtualKeysInfo(compact ? compactLayout() : looseLayout(), "arrows-only", VirtualKeysConstants.CONTROL_CHARS_ALIASES));
            view.setHoldPanel(SpecialButton.CTRL, new VirtualKeysInfo(CTRL_PANEL, "arrows-only", VirtualKeysConstants.CONTROL_CHARS_ALIASES).getMatrix()[0]);
        } catch (org.json.JSONException e) {
            throw new IllegalStateException(e);
        }
        if (!compact) view.setKeyEnabled("SIDEBAR", !windowsLocked);
        ViewGroup.LayoutParams lp = view.getLayoutParams();
        int height = height();
        if (lp != null && lp.height != height) {
            lp.height = height;
            view.setLayoutParams(lp);
        }
    }

    private String compactLayout() {
        return "[[{key:'ESC',display:'Esc',popup:'`'},{key:'CTRL',display:'Ctrl'},{key:'TAB',display:'Tab',popup:{key:'BACKTAB',display:'⇤'}},{key:'ALT',display:'Alt'},"
            + key("DPAD", "方向键", "Arrow keys")
            + (windowsLocked ? "" : key("SIDEBAR", "窗口列表", "Windows"))
            + key("PASTE", "粘贴", "Paste")
            + "{key:'KEYBOARD',display:'" + LumaLang.tr("键盘", "Keyboard") + "'}]]";
    }

    private String looseLayout() {
        return "[[{key:'ESC',display:'Esc',popup:'`'},{key:'/',popup:'~'},{key:'-',popup:'|'},"
            + key("CLEAR", "全清", "Clear line")
            + key("SPACE", "空格", "Space")
            + key("UP", "上", "Up")
            + key("ENTER", "回车", "Enter")
            + "{key:'KEYBOARD',display:'" + LumaLang.tr("键盘", "Keyboard") + "'}],"
            + "[{key:'TAB',display:'Tab',popup:{key:'BACKTAB',display:'⇤'}},{key:'CTRL',display:'Ctrl'},{key:'ALT',display:'Alt'},{key:'SHIFT',display:'Shift'},"
            + key("LEFT", "左", "Left")
            + key("DOWN", "下", "Down")
            + key("RIGHT", "右", "Right")
            + "{key:'SIDEBAR',display:'" + LumaLang.tr("窗口列表", "Windows") + "'}]]";
    }

    private static String key(String key, String zh, String en) {
        return "{key:'" + key + "',display:'" + LumaLang.tr(zh, en) + "'},";
    }

    private void cancelPendingClear() {
        view.removeCallbacks(expirePendingClear);
        pendingClearSession = null;
        pendingClearBefore = null;
        pendingAllowSuffix = false;
        pendingClearAt = 0L;
    }

    private void clearUndoState() {
        cancelPendingClear();
        setClearUndo(null, null);
    }

    private void setClearUndo(TerminalSession session, String text) {
        boolean wasArmed = clearUndoSession != null && clearUndoText != null;
        boolean armed = session != null && text != null && !text.isEmpty();
        clearUndoSession = armed ? session : null;
        clearUndoText = armed ? text : null;
        if (compact || wasArmed == armed) return;
        view.setKeyIcon("CLEAR", armed ? "UNDO" : "CLEAR", armed ? LumaLang.tr("撤回全清", "Undo clear") : LumaLang.tr("全清", "Clear line"));
    }

    private void dispatch(VirtualKeyButton info) {
        String key = info.getKey();
        TerminalView terminal = host.terminal();
        if ("KEYBOARD".equals(key)) { host.toggleKeyboard(); return; }
        if ("SIDEBAR".equals(key)) { host.showWindows(); return; }
        if (terminal == null) return;
        if ("PASTE".equals(key)) {
            terminal.pasteFromClipboard();
            terminal.requestFocus();
            return;
        }
        TerminalSession session = host.session();
        if (session == null || session.getEmulator() == null) return;
        if (host.previewShowing()) {
            Integer previewCode = VirtualKeysConstants.PRIMARY_KEY_CODES_FOR_STRINGS.get(key);
            if (previewCode != null) terminal.onKeyDown(previewCode, new KeyEvent(KeyEvent.ACTION_DOWN, previewCode));
            return;
        }
        if ("CLEAR".equals(key)) {
            if (clearUndoSession == session && clearUndoText != null) {
                String restore = clearUndoText;
                clearUndoState();
                TerminalEmulator emulator = session.getEmulator();
                emulator.scrollViewportBottom();
                emulator.paste(restore);
            } else {
                boolean allowSuffix = cursorMayHaveSuffix;
                TerminalEmulator emulator = session.getEmulator();
                emulator.scrollViewportBottom();
                ScreenSnapshot before = ScreenSnapshot.capture(emulator, true);
                sendMacro(terminal, "CTRL e CTRL u");
                if (before != null) {
                    cancelPendingClear();
                    pendingClearSession = session;
                    pendingClearBefore = before;
                    pendingAllowSuffix = allowSuffix;
                    pendingClearAt = SystemClock.uptimeMillis();
                    view.postDelayed(expirePendingClear, CLEAR_CAPTURE_TIMEOUT_MS);
                }
            }
            terminal.requestFocus();
            return;
        }
        clearUndoState();
        if (info.isMacro()) {
            cursorMayHaveSuffix = true;
            sendMacro(terminal, key);
            terminal.requestFocus();
            return;
        }
        Integer code = key.equals("BACKTAB") ? Integer.valueOf(KeyEvent.KEYCODE_TAB)
            : VirtualKeysConstants.PRIMARY_KEY_CODES_FOR_STRINGS.get(key);
        if (code != null) {
            int mods = key.equals("BACKTAB") ? KeyHandler.KEYMOD_SHIFT : 0;
            if (readModifier(SpecialButton.CTRL)) mods |= KeyHandler.KEYMOD_CTRL;
            if (readModifier(SpecialButton.ALT)) mods |= KeyHandler.KEYMOD_ALT;
            if (readModifier(SpecialButton.SHIFT)) mods |= KeyHandler.KEYMOD_SHIFT;
            if ((mods & (KeyHandler.KEYMOD_CTRL | KeyHandler.KEYMOD_ALT)) != 0 || isNavigationKey(code)) {
                cursorMayHaveSuffix = true;
            } else if (code == KeyEvent.KEYCODE_ENTER) {
                cursorMayHaveSuffix = false;
            }
            terminal.handleKeyCode(code, mods);
        } else {
            key.codePoints().forEach(cp -> terminal.inputCodePoint(TerminalView.KEY_EVENT_SOURCE_VIRTUAL_KEYBOARD, cp, false, false));
        }
        terminal.requestFocus();
    }

    private static void sendMacro(TerminalView terminal, String macro) {
        boolean ctrl = false, alt = false, shift = false;
        for (String token : macro.split(" ")) {
            if (token.isEmpty()) continue;
            if ("CTRL".equals(token)) { ctrl = true; continue; }
            if ("ALT".equals(token)) { alt = true; continue; }
            if ("SHIFT".equals(token)) { shift = true; continue; }
            Integer code = "BACKTAB".equals(token) ? Integer.valueOf(KeyEvent.KEYCODE_TAB)
                : VirtualKeysConstants.PRIMARY_KEY_CODES_FOR_STRINGS.get(token);
            if (code != null) {
                int mods = "BACKTAB".equals(token) || shift ? KeyHandler.KEYMOD_SHIFT : 0;
                if (ctrl) mods |= KeyHandler.KEYMOD_CTRL;
                if (alt) mods |= KeyHandler.KEYMOD_ALT;
                terminal.handleKeyCode(code, mods);
            } else {
                boolean c = ctrl, a = alt;
                token.codePoints().forEach(cp -> terminal.inputCodePoint(TerminalView.KEY_EVENT_SOURCE_VIRTUAL_KEYBOARD, cp, c, a));
            }
            ctrl = false; alt = false; shift = false;
        }
    }
}
