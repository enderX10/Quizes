package com.enderx.quizes;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.util.AttributeSet;
import android.widget.TextView;

/** White text with a thin blue outline and a soft shadow, like the website's title. */
public class OutlinedTextView extends TextView {
    public OutlinedTextView(Context context, AttributeSet attrs) {
        super(context, attrs);
    }

    @Override
    protected void onDraw(Canvas canvas) {
        float density = getResources().getDisplayMetrics().density;
        Paint paint = getPaint();
        int fill = getCurrentTextColor();

        paint.setStyle(Paint.Style.FILL);
        paint.setShadowLayer(5 * density, 0, 2 * density, 0x4D000000);
        super.onDraw(canvas);

        // The layout draws with this same paint, so changing it here avoids a redraw loop.
        paint.clearShadowLayer();
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeWidth(density);
        paint.setColor(getContext().getColor(R.color.blue_dark));
        getLayout().getPaint().set(paint);
        canvas.save();
        canvas.translate(getTotalPaddingLeft(), getTotalPaddingTop());
        getLayout().draw(canvas);
        canvas.restore();

        paint.setStyle(Paint.Style.FILL);
        paint.setColor(fill);
    }
}
