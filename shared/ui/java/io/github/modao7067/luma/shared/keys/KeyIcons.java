package io.github.modao7067.luma.shared.keys;

import android.content.res.ColorStateList;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorFilter;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.drawable.Drawable;

final class KeyIcons extends Drawable {
    static final int NONE = 0;
    static final int KEYBOARD = 1;
    static final int DPAD = 2;
    static final int SIDEBAR = 3;
    static final int UP = 4;
    static final int DOWN = 5;
    static final int LEFT = 6;
    static final int RIGHT = 7;
    static final int BACKSPACE = 8;
    static final int CLEAR = 9;
    static final int SPACE = 10;
    static final int ENTER = 11;
    static final int PASTE = 12;
    static final int UNDO = 13;

    static final float STROKE_DP = 1.6f;

    private final int kind;
    private final float unit;
    private final float stroke;
    private final boolean halo;
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path path = new Path();
    private final RectF arc = new RectF();
    private ColorStateList tint;
    private int currentColor = Color.WHITE;
    private int alpha = 255;

    KeyIcons(int kind, float unit, float density, ColorStateList tint, boolean halo) {
        this.kind = kind;
        this.unit = unit;
        this.stroke = STROKE_DP * density;
        this.halo = halo;
        this.tint = tint;
        paint.setStrokeCap(Paint.Cap.ROUND);
        paint.setStrokeJoin(Paint.Join.ROUND);
        if (tint != null) {
            currentColor = tint.getDefaultColor();
        }
    }

    @Override
    public void setTintList(ColorStateList tintList) {
        tint = tintList;
        if (tint != null) {
            currentColor = tint.getColorForState(getState(), tint.getDefaultColor());
            invalidateSelf();
        }
    }

    @Override
    public boolean isStateful() {
        return tint != null && tint.isStateful();
    }

    @Override
    protected boolean onStateChange(int[] state) {
        if (tint == null) return false;
        int next = tint.getColorForState(state, tint.getDefaultColor());
        if (next != currentColor) {
            currentColor = next;
            invalidateSelf();
            return true;
        }
        return false;
    }

    @Override
    public int getIntrinsicWidth() {
        return Math.max(1, Math.round(22f * unit));
    }

    @Override
    public int getIntrinsicHeight() {
        return Math.max(1, Math.round(22f * unit));
    }

    @Override
    public void setAlpha(int value) {
        if (alpha != value) {
            alpha = value;
            invalidateSelf();
        }
    }

    @Override
    public void setColorFilter(ColorFilter colorFilter) {
        paint.setColorFilter(colorFilter);
        invalidateSelf();
    }

    @Override
    @SuppressWarnings("deprecation")
    public int getOpacity() {
        return PixelFormat.TRANSLUCENT;
    }

    @Override
    public void draw(Canvas canvas) {
        if (kind == NONE) return;
        Rect b = getBounds();
        float cx = b.exactCenterX();
        float cy = b.exactCenterY();
        int fgAlpha = Math.round(Color.alpha(currentColor) * (alpha / 255f));
        if (fgAlpha <= 0) return;
        if (halo) {
            int haloAlpha = Math.round(0xb0 * (fgAlpha / 255f));
            int haloColor = (haloAlpha << 24) | 0x000b0b0b;
            renderKind(canvas, cx, cy, unit, haloColor, stroke + 2.1f * unit, stroke * 0.53f + 0.75f * unit);
        }
        int fgColor = (currentColor & 0x00ffffff) | (fgAlpha << 24);
        renderKind(canvas, cx, cy, unit, fgColor, stroke, stroke * 0.53f);
    }

    private void renderKind(Canvas canvas, float cx, float cy, float u, int color, float strokeWidth, float dotRadius) {
        paint.setColor(color);
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeWidth(strokeWidth);
        path.rewind();
        switch (kind) {
            case KEYBOARD: {
                canvas.drawRoundRect(cx - 9f * u, cy - 6.5f * u, cx + 9f * u, cy + 6.5f * u, 2.8f * u, 2.8f * u, paint);
                paint.setStyle(Paint.Style.FILL);
                float[] cols = {-5f, -1.7f, 1.7f, 5f};
                float[] rows = {-2.7f, 0.2f};
                for (float row : rows) {
                    for (float col : cols) {
                        canvas.drawCircle(cx + col * u, cy + row * u, dotRadius, paint);
                    }
                }
                paint.setStyle(Paint.Style.STROKE);
                canvas.drawLine(cx - 3.6f * u, cy + 3.5f * u, cx + 3.6f * u, cy + 3.5f * u, paint);
                break;
            }
            case DPAD: {
                float r = 2.35f * u, d = 5.3f * u;
                canvas.drawCircle(cx, cy - d, r, paint);
                canvas.drawCircle(cx, cy + d, r, paint);
                canvas.drawCircle(cx - d, cy, r, paint);
                canvas.drawCircle(cx + d, cy, r, paint);
                break;
            }
            case SIDEBAR: {
                float g = 1.4f * u, s = 5.4f * u, r = 1.5f * u;
                canvas.drawRoundRect(cx - g - s, cy - g - s, cx - g, cy - g, r, r, paint);
                canvas.drawRoundRect(cx + g, cy - g - s, cx + g + s, cy - g, r, r, paint);
                canvas.drawRoundRect(cx - g - s, cy + g, cx - g, cy + g + s, r, r, paint);
                canvas.drawRoundRect(cx + g, cy + g, cx + g + s, cy + g + s, r, r, paint);
                break;
            }
            case PASTE: {
                canvas.drawRoundRect(cx - 3.2f * u, cy - 8.2f * u, cx + 3.2f * u, cy - 4.8f * u, 1.3f * u, 1.3f * u, paint);
                float l = cx - 6.6f * u, r = cx + 6.6f * u, t = cy - 6.5f * u, b = cy + 8.2f * u, rad = 2.2f * u;
                path.moveTo(cx - 3.2f * u, t);
                path.lineTo(l + rad, t);
                arc.set(l, t, l + rad * 2, t + rad * 2);
                path.arcTo(arc, 270f, -90f, false);
                path.lineTo(l, b - rad);
                arc.set(l, b - rad * 2, l + rad * 2, b);
                path.arcTo(arc, 180f, -90f, false);
                path.lineTo(r - rad, b);
                arc.set(r - rad * 2, b - rad * 2, r, b);
                path.arcTo(arc, 90f, -90f, false);
                path.lineTo(r, t + rad);
                arc.set(r - rad * 2, t, r, t + rad * 2);
                path.arcTo(arc, 0f, -90f, false);
                path.lineTo(cx + 3.2f * u, t);
                canvas.drawPath(path, paint);
                break;
            }
            case UP: chevron(canvas, cx, cy, 0, u); break;
            case DOWN: chevron(canvas, cx, cy, 1, u); break;
            case LEFT: chevron(canvas, cx, cy, 2, u); break;
            case RIGHT: chevron(canvas, cx, cy, 3, u); break;
            case BACKSPACE: {
                path.moveTo(cx - 8.8f * u, cy);
                path.lineTo(cx - 4.2f * u, cy - 6.2f * u);
                path.lineTo(cx + 8.5f * u, cy - 6.2f * u);
                path.lineTo(cx + 8.5f * u, cy + 6.2f * u);
                path.lineTo(cx - 4.2f * u, cy + 6.2f * u);
                path.close();
                canvas.drawPath(path, paint);
                canvas.drawLine(cx - 0.3f * u, cy - 2.6f * u, cx + 4.9f * u, cy + 2.6f * u, paint);
                canvas.drawLine(cx + 4.9f * u, cy - 2.6f * u, cx - 0.3f * u, cy + 2.6f * u, paint);
                break;
            }
            case CLEAR: {
                canvas.drawLine(cx, cy - 9.2f * u, cx, cy - 3.6f * u, paint);
                path.moveTo(cx - 5.2f * u, cy - 3.6f * u);
                path.lineTo(cx + 5.2f * u, cy - 3.6f * u);
                path.lineTo(cx + 7.6f * u, cy + 8.2f * u);
                path.lineTo(cx - 7.6f * u, cy + 8.2f * u);
                path.close();
                canvas.drawPath(path, paint);
                canvas.drawLine(cx - 5.9f * u, cy + 0.4f * u, cx + 5.9f * u, cy + 0.4f * u, paint);
                canvas.drawLine(cx - 2.3f * u, cy + 4.2f * u, cx - 2.8f * u, cy + 8.2f * u, paint);
                canvas.drawLine(cx + 2.3f * u, cy + 4.2f * u, cx + 2.8f * u, cy + 8.2f * u, paint);
                break;
            }
            case UNDO: {
                float y0 = -0.25f * u;
                path.moveTo(cx - 3.5f * u, cy - 6f * u + y0);
                path.lineTo(cx - 7f * u, cy - 2.5f * u + y0);
                path.lineTo(cx - 3.5f * u, cy + 1f * u + y0);
                canvas.drawPath(path, paint);
                path.rewind();
                path.moveTo(cx - 7f * u, cy - 2.5f * u + y0);
                path.lineTo(cx + 2.5f * u, cy - 2.5f * u + y0);
                arc.set(cx - 2f * u, cy - 2.5f * u + y0, cx + 7f * u, cy + 6.5f * u + y0);
                path.arcTo(arc, 270f, 180f, false);
                path.lineTo(cx - 2.5f * u, cy + 6.5f * u + y0);
                canvas.drawPath(path, paint);
                break;
            }
            case SPACE: {
                path.moveTo(cx - 8.2f * u, cy - 0.8f * u);
                path.lineTo(cx - 8.2f * u, cy + 3.6f * u);
                path.lineTo(cx + 8.2f * u, cy + 3.6f * u);
                path.lineTo(cx + 8.2f * u, cy - 0.8f * u);
                canvas.drawPath(path, paint);
                break;
            }
            case ENTER: {
                path.moveTo(cx + 7.2f * u, cy - 6.2f * u);
                path.lineTo(cx + 7.2f * u, cy + 1.8f * u);
                path.lineTo(cx - 7.2f * u, cy + 1.8f * u);
                canvas.drawPath(path, paint);
                path.rewind();
                path.moveTo(cx - 3.2f * u, cy - 2.2f * u);
                path.lineTo(cx - 7.2f * u, cy + 1.8f * u);
                path.lineTo(cx - 3.2f * u, cy + 5.8f * u);
                canvas.drawPath(path, paint);
                break;
            }
            default:
                break;
        }
    }

    private void chevron(Canvas canvas, float x, float y, int dir, float u) {
        float s = 6f * u, h = 3.4f * u;
        switch (dir) {
            case 0: path.moveTo(x - s, y + h); path.lineTo(x, y - h); path.lineTo(x + s, y + h); break;
            case 1: path.moveTo(x - s, y - h); path.lineTo(x, y + h); path.lineTo(x + s, y - h); break;
            case 2: path.moveTo(x + h, y - s); path.lineTo(x - h, y); path.lineTo(x + h, y + s); break;
            default: path.moveTo(x - h, y - s); path.lineTo(x + h, y); path.lineTo(x - h, y + s); break;
        }
        canvas.drawPath(path, paint);
    }
}
