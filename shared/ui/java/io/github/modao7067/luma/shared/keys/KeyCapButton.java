package io.github.modao7067.luma.shared.keys;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.util.TypedValue;
import android.widget.Button;

import androidx.annotation.NonNull;

final class KeyCapButton extends Button {
    private final Paint legendPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private String legend;
    private Drawable iconDrawable;

    KeyCapButton(Context context) {
        super(context, null, android.R.attr.buttonBarButtonStyle);
        legendPaint.setTextAlign(Paint.Align.RIGHT);
        legendPaint.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        legendPaint.setTextSize(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 9.5f, getResources().getDisplayMetrics()));
    }

    void setLegend(String value, int color) {
        legend = value == null || value.isEmpty() ? null : value;
        legendPaint.setColor(color);
        invalidate();
    }

    void setIconDrawable(Drawable drawable) {
        if (iconDrawable != null) {
            iconDrawable.setCallback(null);
        }
        iconDrawable = drawable;
        if (drawable != null) {
            drawable.setCallback(this);
            drawable.setState(getDrawableState());
            setText("");
        }
        invalidate();
    }

    @Override
    protected void drawableStateChanged() {
        super.drawableStateChanged();
        if (iconDrawable != null && iconDrawable.isStateful() && iconDrawable.setState(getDrawableState())) {
            invalidate();
        }
    }

    @Override
    protected boolean verifyDrawable(@NonNull Drawable who) {
        return who == iconDrawable || super.verifyDrawable(who);
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        if (iconDrawable != null) {
            int iw = iconDrawable.getIntrinsicWidth();
            int ih = iconDrawable.getIntrinsicHeight();
            int left = (getWidth() - iw) / 2;
            int top = (getHeight() - ih) / 2;
            iconDrawable.setBounds(left, top, left + iw, top + ih);
            iconDrawable.draw(canvas);
        }
        if (legend != null) {
            float density = getResources().getDisplayMetrics().density;
            float x = getWidth() - 7.5f * density;
            float y = 4f * density - legendPaint.ascent();
            canvas.drawText(legend, x, y, legendPaint);
        }
    }
}
