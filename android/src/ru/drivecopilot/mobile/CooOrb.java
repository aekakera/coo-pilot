package ru.drivecopilot.mobile;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.os.SystemClock;
import android.view.View;

/** Voice state indicator. The microphone control lives in the composer. */
final class CooOrb extends View {
    enum Mode { IDLE, LISTENING, THINKING, SPEAKING }

    private final Paint ink = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final DriverUi ui;
    private final boolean dark;
    private Mode mode = Mode.IDLE;
    private volatile float level;
    private long started;

    CooOrb(Context context, DriverUi ui) {
        super(context);
        this.ui = ui;
        dark = ui.text != 0xff1e1e1e;
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
    }

    void mode(Mode value) {
        if (mode == value) return;
        mode = value;
        started = SystemClock.uptimeMillis();
        level = 0;
        invalidate();
    }

    void voiceLevel(double value) { level = (float) Math.min(1, value * 4); }

    @Override protected void onDraw(Canvas canvas) {
        float radius=Math.min(getWidth(),getHeight())*.40f;
        if (radius < ui.dp(12)) return;
        float x=getWidth()/2f, y=getHeight()/2f;
        boolean active = mode != Mode.IDLE;
        boolean animate = active && ValueAnimator.areAnimatorsEnabled();
        int icon=active?ui.accentText:ui.accentInk;
        canvas.save();
        canvas.translate(x, y);
        ink.setStyle(Paint.Style.FILL);
        if(active){
            ink.setColor(ui.accent);
            canvas.drawCircle(0,0,radius,ink);
        }
        ink.setStyle(Paint.Style.STROKE);
        ink.setStrokeCap(Paint.Cap.ROUND);
        ink.setStrokeWidth(Math.max(1,ui.dp(1)));
        if(!active){
            ink.setColor((ui.accentInk & 0x00ffffff) | (dark?0x35000000:0x23000000));
            canvas.drawCircle(0,0,radius,ink);
            canvas.drawCircle(0,0,radius+ui.dp(5),ink);
        }
        ink.setColor(icon);
        ink.setStrokeWidth(ui.dp(2));
        float scale=active?radius*.66f:Math.min(radius*.52f,ui.dp(15));
        if (mode == Mode.SPEAKING || mode == Mode.THINKING) {
            double elapsed = animate ? (SystemClock.uptimeMillis() - started) / 160.0 : 0;
            for (int i = -2; i <= 2; i++) {
                float height = scale * (.19f + .27f * (float) Math.abs(Math.sin(elapsed + i))
                        + (mode == Mode.SPEAKING ? level * .26f : 0));
                canvas.drawLine(i * scale * .24f, -height, i * scale * .24f, height, ink);
            }
        } else if (ui.language.isSakha()) {
            canvas.drawRoundRect(-scale * .62f, -scale * .43f, scale * .62f, scale * .42f,
                    scale * .25f, scale * .25f, ink);
            canvas.drawLine(-scale * .42f, scale * .38f, -scale * .60f, scale * .62f, ink);
        } else {
            canvas.drawRoundRect(-scale * .30f, -scale * .75f, scale * .30f, scale * .13f,
                    scale * .29f, scale * .29f, ink);
            canvas.drawArc(-scale * .52f, -scale * .45f, scale * .52f, scale * .35f, 0, 180, false, ink);
            canvas.drawLine(0, scale * .36f, 0, scale * .62f, ink);
            canvas.drawLine(-scale * .30f, scale * .62f, scale * .30f, scale * .62f, ink);
        }
        canvas.restore();
        if (animate && isShown()) postInvalidateDelayed(32);
    }
}
