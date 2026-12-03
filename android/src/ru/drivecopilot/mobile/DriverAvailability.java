package ru.drivecopilot.mobile;

import android.graphics.drawable.GradientDrawable;
import android.content.Context;
import android.view.Gravity;
import android.view.View;
import android.view.accessibility.AccessibilityNodeInfo;
import android.widget.LinearLayout;
import android.widget.RadioButton;
import android.widget.TextView;
import java.util.function.Consumer;

final class DriverAvailability extends LinearLayout {
    private static final int BUSY_COLOR=0xfff47c88;
    private final DriverUi ui;
    private final TextView busy, online;
    private final Consumer<Boolean> change;

    DriverAvailability(Context context,DriverUi ui,Consumer<Boolean> change) {
        super(context);
        this.ui=ui;
        this.change=change;
        setGravity(Gravity.CENTER_VERTICAL);
        setPadding(ui.dp(3),ui.dp(3),ui.dp(3),ui.dp(3));
        busy=segment(R.string.driver_status_busy);
        online=segment(R.string.driver_status_online);
        update(false,true);
    }

    private TextView segment(int title) {
        TextView item=ui.text(ui.msg(title),14,ui.text,true);
        item.setGravity(Gravity.CENTER);
        item.setMinimumHeight(ui.dp(48));
        item.setPadding(ui.dp(4),ui.dp(4),ui.dp(4),ui.dp(4));
        addView(item,new LayoutParams(0,-2,1));
        return item;
    }

    void update(boolean available,boolean interactive) {
        if(getBackground()==null || online.isSelected()!=available){
            GradientDrawable track=ui.shape(ui.surface,24,false);
            track.setStroke(ui.dp(1),available?ui.accentInk:BUSY_COLOR);
            setBackground(track);
            style(busy,false,!available,BUSY_COLOR);
            style(online,true,available,ui.accent);
        }
        busy.setEnabled(interactive);
        online.setEnabled(interactive);
    }

    private void style(TextView item,boolean available,boolean selected,int color) {
        item.setTextColor(selected?ui.accentText:ui.muted);
        item.setSelected(selected);
        ui.tappable(item,selected?color:ui.surface,21,false,()->change.accept(available));
        item.setAccessibilityDelegate(new View.AccessibilityDelegate() {
            @Override public void onInitializeAccessibilityNodeInfo(View view,AccessibilityNodeInfo info) {
                super.onInitializeAccessibilityNodeInfo(view,info);
                info.setClassName(RadioButton.class.getName());
                info.setCheckable(true);
                info.setChecked(view.isSelected());
            }
        });
    }
}
