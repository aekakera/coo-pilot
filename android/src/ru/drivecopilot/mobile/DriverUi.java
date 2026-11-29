package ru.drivecopilot.mobile;

import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.view.Gravity;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;

final class DriverUi {
    static final int MATCH = LinearLayout.LayoutParams.MATCH_PARENT;
    static final int WRAP = LinearLayout.LayoutParams.WRAP_CONTENT;
    private final Context context;
    final int background, surface, text, muted, border, accent, accentText, soft, danger;

    DriverUi(Context context, boolean dark) {
        this.context = context;
        background = dark ? 0xff121615 : 0xfff7f8f6;
        surface = dark ? 0xff1d2420 : Color.WHITE;
        text = dark ? 0xfff7faf6 : 0xff191e19;
        muted = dark ? 0xffb7c3b7 : 0xff515b54;
        border = dark ? 0xff374139 : 0xffdde3dc;
        accent = dark ? 0xffb3ed58 : 0xff9be628;
        accentText = 0xff19240c;
        soft = dark ? 0xff2b4727 : 0xffe9f6d9;
        danger = dark ? 0xffffb0b0 : 0xff963735;
    }

    int dp(float value) { return Math.round(value * context.getResources().getDisplayMetrics().density); }

    LinearLayout column() {
        LinearLayout result = new LinearLayout(context);
        result.setOrientation(LinearLayout.VERTICAL);
        return result;
    }

    LinearLayout row() {
        LinearLayout result = new LinearLayout(context);
        result.setGravity(Gravity.CENTER_VERTICAL);
        return result;
    }

    TextView text(String value, float size, int color, boolean bold) {
        TextView view = new TextView(context);
        view.setText(value);
        view.setTextColor(color);
        view.setTextSize(size);
        view.setIncludeFontPadding(false);
        view.setTypeface(Typeface.create(bold ? "sans-serif-medium" : "sans-serif", Typeface.NORMAL));
        return view;
    }

    GradientDrawable shape(int color, int radius, boolean outline) {
        GradientDrawable drawable = new GradientDrawable();
        drawable.setColor(color);
        drawable.setCornerRadius(dp(radius));
        if (outline) drawable.setStroke(dp(1), border);
        return drawable;
    }

    void tappable(View view, int color, int radius, boolean outline, Runnable action) {
        int ripple = (Color.alpha(color) == 0 ? text : accentText) & 0x00ffffff;
        view.setBackground(new RippleDrawable(ColorStateList.valueOf(0x23000000 | ripple),
                shape(color, radius, outline), shape(Color.WHITE, radius, false)));
        view.setOnClickListener(v -> action.run());
        view.setFocusable(true);
        view.setAccessibilityDelegate(new View.AccessibilityDelegate() {
            @Override public void onInitializeAccessibilityNodeInfo(View host, android.view.accessibility.AccessibilityNodeInfo info) {
                super.onInitializeAccessibilityNodeInfo(host, info);
                info.setClassName(android.widget.Button.class.getName());
            }
        });
    }

    TextView button(String value, boolean primary, Runnable action) {
        TextView button = text(value, 16, primary ? accentText : text, true);
        button.setPadding(dp(12), dp(7), dp(12), dp(7));
        button.setMinimumHeight(dp(50));
        button.setGravity(Gravity.CENTER);
        tappable(button, primary ? accent : surface, 12, !primary, action);
        return button;
    }

    View iconButton(String symbol, String description, Runnable action) {
        LinearLayout wrap = row();
        wrap.setGravity(Gravity.CENTER);
        wrap.setMinimumWidth(dp(48));
        wrap.setMinimumHeight(dp(48));
        wrap.setContentDescription(description);
        wrap.addView(icon(symbol, text), new LinearLayout.LayoutParams(dp(23), dp(23)));
        tappable(wrap, surface, 12, false, action);
        return wrap;
    }

    View icon(String symbol, int color) {
        View v = new Mark(context, symbol, color);
        v.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        return v;
    }

    void pad(View v, int all) { v.setPadding(dp(all), dp(all), dp(all), dp(all)); }

    void add(LinearLayout to, View v, int top) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(MATCH, WRAP);
        lp.topMargin = dp(top);
        to.addView(v, lp);
    }

    void separator(LinearLayout to, int top) {
        View line = new View(context);
        line.setBackgroundColor(border);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(MATCH, dp(1));
        lp.topMargin = dp(top);
        to.addView(line, lp);
    }

    private static final class Mark extends View {
        private final String symbol;
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);

        Mark(Context context, String symbol, int color) {
            super(context);
            this.symbol = symbol;
            paint.setColor(color);
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(1.75f);
            paint.setStrokeCap(Paint.Cap.ROUND);
            paint.setStrokeJoin(Paint.Join.ROUND);
        }

        @Override protected void onDraw(Canvas canvas) {
            canvas.save();
            float size = Math.min(getWidth(), getHeight());
            canvas.translate((getWidth() - size) / 2, (getHeight() - size) / 2);
            canvas.scale(size / 24, size / 24);
            switch (symbol) {
                case "list":
                case "menu":
                    for (int y = 6; y <= 18; y += 6) canvas.drawLine(4, y, 20, y, paint);
                    break;
                case "map":
                    draw(canvas, 3, 6, 9, 3, 15, 6, 21, 3, 21, 18, 15, 21, 9, 18, 3, 21, 3, 6);
                    canvas.drawLine(9, 3, 9, 18, paint); canvas.drawLine(15, 6, 15, 21, paint);
                    break;
                case "mic":
                    canvas.drawRoundRect(9, 3, 15, 14, 3, 3, paint);
                    canvas.drawArc(5, 5, 19, 18, 0, 180, false, paint);
                    draw(canvas, 12, 18, 12, 21); draw(canvas, 9, 21, 15, 21);
                    break;
                case "bell":
                    canvas.drawArc(7, 3, 17, 13, 180, 180, false, paint);
                    draw(canvas, 7, 8, 7, 14, 5, 17, 19, 17, 17, 14, 17, 8);
                    canvas.drawLine(10, 20, 14, 20, paint);
                    break;
                case "clock":
                    canvas.drawCircle(12, 12, 9, paint);
                    draw(canvas, 12, 7, 12, 12, 16, 14);
                    break;
                case "back":
                    draw(canvas, 14, 5, 7, 12, 14, 19);
                    break;
                case "next":
                    draw(canvas, 9, 5, 16, 12, 9, 19);
                    break;
                case "settings":
                    draw(canvas, 4, 6, 20, 6); draw(canvas, 4, 12, 20, 12); draw(canvas, 4, 18, 20, 18);
                    draw(canvas, 8, 3, 8, 9); draw(canvas, 15, 9, 15, 15); draw(canvas, 10, 15, 10, 21);
                    break;
                case "wave":
                    for (int i = 0; i < 5; i++) {
                        int h = 7 - Math.abs(i - 2) * 2;
                        canvas.drawLine(4 + i * 4, 12 - h, 4 + i * 4, 12 + h, paint);
                    }
                    break;
                case "close":
                    draw(canvas, 6, 6, 18, 18); draw(canvas, 18, 6, 6, 18);
                    break;
                default:
                    draw(canvas, 5, 12, 10, 17, 19, 7);
            }
            canvas.restore();
        }

        private void draw(Canvas canvas, float... points) {
            Path line = new Path();
            line.moveTo(points[0], points[1]);
            for (int i = 2; i < points.length; i += 2) line.lineTo(points[i], points[i + 1]);
            canvas.drawPath(line, paint);
        }
    }
}
