package ru.drivecopilot.mobile;

import android.animation.ObjectAnimator;
import android.animation.StateListAnimator;
import android.animation.ValueAnimator;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.res.ColorStateList;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.os.Build;
import android.view.Gravity;
import android.view.View;
import android.view.WindowInsets;
import android.view.animation.DecelerateInterpolator;
import android.widget.LinearLayout;
import android.widget.ImageView;
import android.widget.TextView;

final class DriverUi {
    static final int MATCH = LinearLayout.LayoutParams.MATCH_PARENT;
    static final int WRAP = LinearLayout.LayoutParams.WRAP_CONTENT;
    private final Context context;
    private final Typeface regular, medium, display;
    final DriverLocale language;
    final int background, surface, raised, text, muted, border, accent, accentText, accentInk, soft, danger;

    DriverUi(Context context, boolean dark) {
        this(context, dark, false);
    }

    static String theme(SharedPreferences preferences) {
        return preferences.getString("theme", preferences.getBoolean("dark", true) ? "dark" : "light");
    }

    static WindowInsets applySafeInsets(View view, WindowInsets insets) {
        if (Build.VERSION.SDK_INT >= 35) {
            android.graphics.Insets safe=insets.getInsets(
                WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout() | WindowInsets.Type.ime());
            view.setPadding(safe.left,safe.top,safe.right,safe.bottom);
        } else {
            view.setPadding(insets.getSystemWindowInsetLeft(),insets.getSystemWindowInsetTop(),
                insets.getSystemWindowInsetRight(),insets.getSystemWindowInsetBottom());
        }
        return insets;
    }

    DriverUi(Context context, boolean dark, boolean night) {
        this.context = context;
        language = new DriverLocale(context);
        background = night ? 0xff191e24 : dark ? 0xff373c46 : 0xfff4f5f7;
        surface = night ? 0xff222830 : dark ? 0xff2f343d : Color.WHITE;
        raised = night ? 0xff303840 : dark ? 0xff454b57 : 0xffedf0f3;
        text = night ? 0xffe6ecef : dark ? Color.WHITE : 0xff1e1e1e;
        muted = night ? 0xffb3bec6 : dark ? 0xffc5cad3 : 0xff505864;
        border = night ? 0xff404a54 : dark ? 0xff545c6a : 0xffd2d8df;
        accent = night ? 0xffa5d965 : 0xff96ea28;
        accentText = 0xff1e1e1e;
        accentInk = dark ? accent : 0xff146414;
        soft = night ? 0xff354330 : dark ? 0xff3c4935 : 0xffe7f6d6;
        danger = dark ? 0xffffc0af : 0xff8f2b17;
        regular = onest(450);
        medium = onest(570);
        display = onest(510);
    }

    private Typeface onest(int weight) {
        Typeface font = new Typeface.Builder(context.getAssets(), "Onest.ttf")
                .setFontVariationSettings("'wght' " + weight).build();
        return font != null ? font : Typeface.create(weight >= 570 ? "sans-serif-medium" : "sans-serif", Typeface.NORMAL);
    }

    Typeface regularFont() { return regular; }
    String msg(int id, Object... args) { return language.get(id, args); }

    void styleInput(android.widget.EditText field) {
        language.configure(field);
        field.setTextSize(17);
        field.setTypeface(regular);
        field.setTextColor(text);
        field.setHintTextColor(muted);
        field.setMinHeight(dp(52));
        field.setPadding(dp(14),dp(10),dp(14),dp(10));
        android.graphics.drawable.StateListDrawable states = new android.graphics.drawable.StateListDrawable();
        GradientDrawable focused = shape(surface,10,false);
        focused.setStroke(dp(2), accentInk);
        states.addState(new int[]{android.R.attr.state_focused},focused);
        states.addState(new int[0],shape(raised,10,true));
        field.setBackground(states);
    }

    /** An in-app alternative when the active Android keyboard lacks the Sakha letters. */
    View addSakhaKeys(LinearLayout parent, android.widget.EditText field) {
        if (!language.isSakha()) return null;
        final String[] lower = {"ҕ", "ҥ", "ө", "һ", "ү"};
        LinearLayout keys = row();
        TextView[] letters = new TextView[lower.length];
        boolean[] upper = {false};
        for (int i = 0; i < lower.length; i++) {
            final int index = i;
            TextView key = button(lower[i], false, () -> {
                int begin = Math.max(0, Math.min(field.getSelectionStart(), field.getSelectionEnd()));
                int end = Math.max(0, Math.max(field.getSelectionStart(), field.getSelectionEnd()));
                String letter = upper[0] ? lower[index].toUpperCase(java.util.Locale.ROOT) : lower[index];
                field.getText().replace(begin, end, letter);
                field.requestFocus();
            });
            key.setPadding(0, dp(4), 0, dp(4));
            keys.addView(key, new LinearLayout.LayoutParams(0, -2, 1));
            letters[i] = key;
        }
        TextView shift = button("⇧", false, () -> {
            upper[0] = !upper[0];
            for (int i = 0; i < letters.length; i++)
                letters[i].setText(upper[0] ? lower[i].toUpperCase(java.util.Locale.ROOT) : lower[i]);
        });
        shift.setContentDescription(msg(R.string.driver_keyboard_case));
        shift.setPadding(0, dp(4), 0, dp(4));
        keys.addView(shift, new LinearLayout.LayoutParams(0, -2, 1));
        add(parent, keys, 4);
        return keys;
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
        view.setTextLocale(language.locale);
        view.setTextColor(color);
        view.setTextSize(size);
        view.setIncludeFontPadding(false);
        view.setTypeface(bold ? (size >= 22 ? display : medium) : regular);
        if (size >= 25) view.setLetterSpacing(-.028f);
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
        int ripple = (color == accent ? accentText : text) & 0x00ffffff;
        view.setBackground(new RippleDrawable(ColorStateList.valueOf(0x23000000 | ripple),
                shape(color, radius, outline), shape(Color.WHITE, radius, false)));
        view.setOnClickListener(v -> action.run());
        view.setFocusable(true);
        if (ValueAnimator.areAnimatorsEnabled()) {
            StateListAnimator tap = new StateListAnimator();
            tap.addState(new int[]{android.R.attr.state_pressed}, ObjectAnimator.ofFloat(view, View.SCALE_X, .97f).setDuration(95));
            tap.addState(new int[0], ObjectAnimator.ofFloat(view, View.SCALE_X, 1f).setDuration(155));
            view.setStateListAnimator(tap);
        }
        view.setAccessibilityDelegate(new View.AccessibilityDelegate() {
            @Override public void onInitializeAccessibilityNodeInfo(View host, android.view.accessibility.AccessibilityNodeInfo info) {
                super.onInitializeAccessibilityNodeInfo(host, info);
                info.setClassName(android.widget.Button.class.getName());
            }
        });
    }

    void enter(View view) {
        if (!ValueAnimator.areAnimatorsEnabled()) return;
        view.animate().cancel();
        view.setAlpha(.6f);
        view.setTranslationY(dp(7));
        view.animate().alpha(1).translationY(0).setDuration(220)
                .setInterpolator(new DecelerateInterpolator()).start();
    }

    TextView button(String value, boolean primary, Runnable action) {
        TextView button = text(value, 16, primary ? accentText : text, true);
        button.setPadding(dp(12), dp(7), dp(12), dp(7));
        button.setMinimumHeight(dp(50));
        button.setGravity(Gravity.CENTER);
        tappable(button, primary ? accent : raised, 13, !primary, action);
        return button;
    }

    View iconButton(String symbol, String description, Runnable action) {
        return iconButton(symbol, description, action, false);
    }

    View iconButton(String symbol, String description, Runnable action, boolean round) {
        LinearLayout wrap = row();
        wrap.setGravity(Gravity.CENTER);
        wrap.setMinimumWidth(dp(48));
        wrap.setMinimumHeight(dp(48));
        wrap.setContentDescription(description);
        wrap.addView(icon(symbol, text), new LinearLayout.LayoutParams(dp(23), dp(23)));
        tappable(wrap, round ? soft : raised, round ? 24 : 14, !round, action);
        return wrap;
    }

    LinearLayout card(int color) {
        LinearLayout card = column();
        card.setBackground(shape(color,20,true));
        pad(card,16);
        return card;
    }

    TextView badge(String value, boolean active) {
        TextView badge = text(value,12,active ? accentInk : muted,true);
        badge.setPadding(dp(9),dp(6),dp(9),dp(6));
        badge.setBackground(shape(active ? soft : raised,10,false));
        return badge;
    }

    View tab(String title, String symbol, boolean current, Runnable action) {
        LinearLayout item = column();
        item.setGravity(Gravity.CENTER);
        item.setMinimumHeight(dp(52));
        item.setPadding(dp(2),dp(4),dp(2),dp(4));
        int color=current ? accentInk : muted;
        item.addView(icon(symbol,color),new LinearLayout.LayoutParams(dp(20),dp(20)));
        TextView label=text(title,12,color,true);
        label.setGravity(Gravity.CENTER);
        label.setMaxLines(1);
        int nominal=Math.round(label.getTextSize());
        label.setAutoSizeTextTypeUniformWithConfiguration(Math.max(1,nominal*2/3),nominal,1,
                android.util.TypedValue.COMPLEX_UNIT_PX);
        label.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        add(item,label,3);
        item.setContentDescription(title);
        item.setSelected(current);
        tappable(item,Color.TRANSPARENT,16,false,action);
        return item;
    }

    View actionRow(String label, String supporting, String symbol, Runnable action) {
        LinearLayout item=row();
        item.setMinimumHeight(dp(56));
        item.setPadding(dp(12),dp(10),dp(12),dp(10));
        item.addView(icon(symbol,accentInk),new LinearLayout.LayoutParams(dp(22),dp(22)));
        LinearLayout copy=column();
        copy.setPadding(dp(12),0,dp(8),0);
        copy.addView(text(label,16,text,true));
        if(supporting!=null && !supporting.isEmpty())add(copy,text(supporting,13,muted,false),4);
        copy.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
        item.addView(copy,new LinearLayout.LayoutParams(0,-2,1));
        item.addView(icon("next",muted),new LinearLayout.LayoutParams(dp(16),dp(16)));
        item.setContentDescription(supporting==null || supporting.isEmpty()?label:label+". "+supporting);
        tappable(item,surface,16,true,action);
        return item;
    }

    View icon(String symbol, int color) {
        int glyph;
        switch (symbol) {
            case "car": glyph = R.drawable.icon_car; break;
            case "chat": glyph = R.drawable.icon_chat; break;
            case "wave": glyph = R.drawable.icon_wave; break;
            case "chart": glyph = R.drawable.icon_chart; break;
            case "bell": glyph = R.drawable.icon_bell; break;
            case "more": glyph = R.drawable.icon_more; break;
            case "up": glyph = R.drawable.icon_up; break;
            case "mic": glyph = R.drawable.icon_mic; break;
            case "settings": glyph = R.drawable.icon_settings; break;
            case "pin": glyph = R.drawable.icon_pin; break;
            case "person": glyph = R.drawable.icon_person; break;
            case "history": glyph = R.drawable.icon_history; break;
            default: glyph = 0;
        }
        View v;
        if (glyph != 0) {
            ImageView image = new ImageView(context);
            image.setImageResource(glyph);
            image.setImageTintList(ColorStateList.valueOf(color));
            v = image;
        } else {
            v = new Mark(context, symbol, color);
        }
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
                    canvas.drawRoundRect(4, 5, 20, 19, 2, 2, paint);
                    draw(canvas, 8, 10, 16, 10);
                    draw(canvas, 8, 14, 13, 14);
                    break;
                case "menu":
                    for (int y = 6; y <= 18; y += 6) canvas.drawLine(4, y, 20, y, paint);
                    break;
                case "map":
                    draw(canvas, 3, 6, 9, 3, 15, 6, 21, 3, 21, 18, 15, 21, 9, 18, 3, 21, 3, 6);
                    canvas.drawLine(9, 3, 9, 18, paint); canvas.drawLine(15, 6, 15, 21, paint);
                    break;
                case "clock":
                    canvas.drawCircle(12, 12, 9, paint);
                    draw(canvas, 12, 7, 12, 12, 16, 14);
                    break;
                case "send":
                    draw(canvas, 3, 4, 21, 12, 3, 20, 7, 12, 3, 4);
                    draw(canvas, 7, 12, 20, 12);
                    break;
                case "stop":
                    canvas.drawRoundRect(6, 6, 18, 18, 2, 2, paint);
                    break;
                case "speaker":
                    draw(canvas, 3, 9, 7, 9, 12, 5, 12, 19, 7, 15, 3, 15, 3, 9);
                    canvas.drawArc(9, 7, 19, 17, -48, 96, false, paint);
                    canvas.drawArc(7, 4, 23, 20, -48, 96, false, paint);
                    break;
                case "back":
                    draw(canvas, 14, 5, 7, 12, 14, 19);
                    break;
                case "next":
                    draw(canvas, 9, 5, 16, 12, 9, 19);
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
