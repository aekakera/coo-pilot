package ru.drivecopilot.mobile;

import android.content.Context;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;
import java.util.EnumMap;
import java.util.function.Consumer;
import org.json.JSONObject;

final class DriverOrderFeed extends LinearLayout {
    enum Category {
        ALL(R.string.driver_filter_all,""), CITY(R.string.driver_filter_city,"city"),
        COURIER(R.string.driver_filter_courier,"courier"), CORPORATE(R.string.driver_filter_corporate,"corporate");

        final int label;
        final String key;
        Category(int label,String key){this.label=label;this.key=key;}

        boolean matches(JSONObject order) {
            return this==ALL || key.equalsIgnoreCase(order.optString("category","city"));
        }
    }

    private final DriverUi ui;
    private final LinearLayout content;
    private final LinearLayout filterBar;
    private final EnumMap<Category,TextView> filters=new EnumMap<>(Category.class);
    private final Consumer<Category> select;
    private boolean stacked;
    private Category selected;
    private Runnable rebuildOrder;
    private TextView age;

    DriverOrderFeed(Context context,DriverUi ui,Category initial,Consumer<Category> select){
        super(context);
        this.ui=ui;
        this.select=select;
        android.content.res.Configuration config=getResources().getConfiguration();
        stacked=config.fontScale>=1.25f || (config.screenWidthDp>0 && config.screenWidthDp<320);
        setOrientation(VERTICAL);
        filterBar=ui.column();
        addView(filterBar);
        content=ui.column();
        ui.add(this,content,12);
        selected=initial;
        buildFilters();
    }

    private void buildFilters(){
        filterBar.removeAllViews();
        filters.clear();
        LinearLayout row=null;
        for(Category category:Category.values()){
            boolean newRow=category==Category.ALL || (stacked && category==Category.COURIER);
            if(newRow){
                row=ui.row();
                row.setBaselineAligned(false);
                ui.add(filterBar,row,category==Category.ALL?0:6);
            }
            TextView filter=ui.text(ui.msg(category.label),13,ui.text,true);
            filter.setGravity(Gravity.CENTER);
            filter.setMinimumHeight(ui.dp(48));
            filter.setPadding(ui.dp(3),ui.dp(4),ui.dp(3),ui.dp(4));
            LayoutParams width=new LayoutParams(0,-2,!stacked&&category==Category.CORPORATE?1.25f:1);
            if(!newRow)width.setMarginStart(ui.dp(6));
            row.addView(filter,width);
            filters.put(category,filter);
        }
        highlight(selected);
    }

    void highlight(Category selected){
        this.selected=selected;
        filters.forEach((category,filter)->{
            boolean active=category==selected;
            filter.setTextColor(active?ui.accentText:ui.text);
            filter.setSelected(active);
            ui.tappable(filter,active?ui.accent:ui.raised,16,false,()->select.accept(category));
        });
    }

    void show(View view){
        age=null;
        rebuildOrder=null;
        content.removeAllViews();
        content.addView(view);
    }

    void showOrder(JSONObject order,String pickupDistance,long receivedAt,Runnable open,Consumer<View> menu){
        LinearLayout card=ui.column();
        LinearLayout line=ui.row();
        if(!stacked)line.setGravity(Gravity.TOP);
        card.addView(line);
        show(card);
        rebuildOrder=()->showOrder(order,pickupDistance,receivedAt,open,menu);
        card.setPadding(ui.dp(12),ui.dp(12),ui.dp(12),ui.dp(7));
        ui.tappable(card,ui.surface,18,true,open);

        String passenger=order.optString("passenger").trim();
        LinearLayout person=stacked?ui.row():ui.column();
        if(!stacked)person.setGravity(Gravity.CENTER_HORIZONTAL);
        LinearLayout passengerInfo=ui.column();
        if(passenger.isEmpty()){
            View icon=ui.icon("person",ui.accentInk);
            icon.setBackground(ui.shape(ui.soft,20,false));
            ui.pad(icon,10);
            person.addView(icon,new LayoutParams(ui.dp(42),ui.dp(42)));
        }else{
            String initial=passenger.substring(0,passenger.offsetByCodePoints(0,1)).toUpperCase(ui.language.locale);
            TextView avatar=ui.text(initial,18,ui.accentText,true);
            avatar.setBackground(ui.shape(0xff9fdef2,21,false));
            avatar.setGravity(Gravity.CENTER);
            avatar.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
            person.addView(avatar,new LayoutParams(ui.dp(42),ui.dp(42)));
            TextView name=ui.text(passenger,stacked?14:11,ui.text,true);
            if(!stacked){
                name.setGravity(Gravity.CENTER);
                name.setMaxLines(1);
                name.setEllipsize(TextUtils.TruncateAt.END);
            }
            ui.add(passengerInfo,name,stacked?0:5);
        }
        double rating=order.optDouble("passengerRating");
        if(Double.isFinite(rating)&&rating>=1&&rating<=5){
            String score=String.format(ui.language.locale,"★ %.1f",rating);
            TextView stars=ui.text(score,11,ui.accentInk,true);
            if(!stacked)stars.setGravity(Gravity.CENTER);
            ui.add(passengerInfo,stars,3);
        }
        age=ui.text("",10,ui.muted,false);
        if(!stacked)age.setGravity(Gravity.CENTER);
        ui.add(passengerInfo,age,4);
        updateAge(receivedAt);
        LayoutParams infoSize=stacked?new LayoutParams(0,-2,1):new LayoutParams(-1,-2);
        if(stacked)infoSize.setMarginStart(ui.dp(10));
        person.addView(passengerInfo,infoSize);
        line.addView(person,stacked?new LayoutParams(0,-2,1):new LayoutParams(ui.dp(62),-2));

        LinearLayout trip=ui.column();
        LayoutParams tripWidth=new LayoutParams(0,-2,1);
        if(stacked)ui.add(card,trip,10);
        else{
            tripWidth.setMarginStart(ui.dp(8));
            line.addView(trip,tripWidth);
        }
        trip.addView(ui.text(order.optString("pickup"),17,ui.text,true));
        ui.add(trip,ui.text(order.optString("dropoff"),15,ui.text,false),6);
        LinearLayout priceLine=ui.row();
        priceLine.setBaselineAligned(false);
        TextView fare=ui.text(order.optLong("fare")+" ₽",19,ui.accentInk,true);
        fare.setFontFeatureSettings("tnum");
        priceLine.addView(fare);
        String payment=ui.language.payment(order.optString("payment"));
        if(!payment.isEmpty()){
            TextView badge=ui.text(payment,12,ui.muted,true);
            badge.setBackground(ui.shape(ui.raised,8,false));
            badge.setPadding(ui.dp(7),ui.dp(4),ui.dp(7),ui.dp(4));
            LayoutParams badgeSize=new LayoutParams(-2,-2);
            badgeSize.setMarginStart(ui.dp(7));
            priceLine.addView(badge,badgeSize);
            priceLine.addOnLayoutChangeListener((row,left,top,right,bottom,oldLeft,oldTop,oldRight,oldBottom)->{
                float wanted=fare.getPaint().measureText(fare.getText().toString())+badge.getPaint().measureText(payment)+ui.dp(21);
                boolean wrap=right-left<wanted;
                int target=wrap?VERTICAL:HORIZONTAL;
                if(priceLine.getOrientation()==target)return;
                priceLine.setOrientation(target);
                badgeSize.setMarginStart(wrap?0:ui.dp(7));
                badgeSize.topMargin=wrap?ui.dp(4):0;
                badge.setLayoutParams(badgeSize);
                priceLine.requestLayout();
            });
        }
        ui.add(trip,priceLine,8);
        if(pickupDistance!=null)
            ui.add(trip,ui.text(ui.msg(R.string.driver_feed_pickup_distance,pickupDistance),12,ui.muted,false),4);
        View more=ui.iconButton("more",ui.msg(R.string.driver_feed_order_actions),()->{});
        more.setOnClickListener(menu::accept);
        line.addView(more,new LayoutParams(ui.dp(48),ui.dp(48)));
    }

    @Override protected void onSizeChanged(int width,int height,int previousWidth,int previousHeight){
        super.onSizeChanged(width,height,previousWidth,previousHeight);
        boolean narrow=getResources().getConfiguration().fontScale>=1.25f || width<ui.dp(304);
        if(width<=0 || stacked==narrow)return;
        stacked=narrow;
        post(()->{
            buildFilters();
            if(rebuildOrder!=null)rebuildOrder.run();
        });
    }

    void updateAge(long receivedAt){
        if(age==null || receivedAt<=0)return;
        long minutes=Math.max(0,System.currentTimeMillis()-receivedAt)/60_000;
        String label=minutes==0?ui.msg(R.string.driver_feed_just_now)
            :minutes<60?ui.msg(R.string.driver_feed_minutes_ago,minutes)
            :android.text.format.DateFormat.getTimeFormat(getContext()).format(new java.util.Date(receivedAt));
        if(!label.contentEquals(age.getText()))age.setText(label);
    }
}
