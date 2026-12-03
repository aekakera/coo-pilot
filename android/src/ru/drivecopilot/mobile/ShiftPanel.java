package ru.drivecopilot.mobile;

import android.animation.ValueAnimator;
import android.content.Context;
import android.view.*;
import android.view.animation.DecelerateInterpolator;
import android.widget.*;

/** A detented panel beside the map. Only the detail area scrolls. */
final class ShiftPanel extends LinearLayout {
    static final int COLLAPSED = 0, MEDIUM = 1, EXPANDED = 2;
    final LinearLayout details, actions;
    private final DriverUi ui;
    private final TextView summary;
    private final LinearLayout handle;
    private static final int[] PANEL_LABELS = {
        R.string.driver_panel_collapsed, R.string.driver_panel_medium, R.string.driver_panel_expanded
    };

    private final ScrollView scroll;
    private final int slop;
    private int level, available, startHeight, contentHeight;
    private float down, downX;
    private boolean canExpand, canCollapse, dragging;
    private boolean driving;
    private boolean orderDetails;
    private boolean floating;
    private int parkedLevel;
    private VelocityTracker tracker;
    private ValueAnimator animation;

    ShiftPanel(Context context, DriverUi ui, int initialLevel) {
        super(context);
        this.ui = ui;
        level = Math.max(COLLAPSED,Math.min(EXPANDED,initialLevel));
        slop = ViewConfiguration.get(context).getScaledTouchSlop();
        setOrientation(VERTICAL);
        android.graphics.drawable.GradientDrawable surface = ui.shape(ui.surface, 0, false);
        float radius = ui.dp(24);
        surface.setCornerRadii(new float[]{radius, radius, radius, radius, 0, 0, 0, 0});
        setBackground(surface);
        handle = ui.column();
        handle.setGravity(Gravity.CENTER);
        View grip = new View(context);
        grip.setBackground(ui.shape(ui.muted,2,false));
        handle.addView(grip,new LayoutParams(ui.dp(36),ui.dp(4)));
        summary = ui.text("",14,ui.text,true);
        summary.setSingleLine();
        summary.setEllipsize(android.text.TextUtils.TruncateAt.END);
        handle.addView(summary);
        handle.setFocusable(true);
        handle.setOnClickListener(v -> settle(level==EXPANDED ? MEDIUM : level+1,true));
        addView(handle,new LayoutParams(-1,handleHeight(level)));
        scroll = new ScrollView(context);
        details = ui.column();
        details.setPadding(ui.dp(16),ui.dp(3),ui.dp(16),ui.dp(14));
        scroll.setVerticalScrollBarEnabled(true);
        scroll.addView(details);
        addView(scroll,new LayoutParams(-1,0,1));
        details.addOnLayoutChangeListener((v,l,t,r,b,ol,ot,oright,ob)->{
            int h=b-t;
            if(h==contentHeight) return;
            contentHeight=h;
            post(()->{if(!dragging && (animation==null || !animation.isRunning())) resize(heightAt(level));});
        });
        actions = ui.column();
        actions.setPadding(ui.dp(16),ui.dp(6),ui.dp(16),ui.dp(10));
        addView(actions,new LayoutParams(-1,-2));
        actions.addOnLayoutChangeListener((v,l,t,r,b,ol,ot,oright,ob)->{
            if (b-t!=ob-ot && !dragging && (animation==null || !animation.isRunning()))
                post(()->resize(heightAt(level)));
        });
    }

    int level() { return level; }

    void clearActions() {
        actions.removeAllViews();
    }

    void secondaryActions(View row) {
        ui.add(actions,row,6);
    }

    void floating(boolean inset) {
        if(floating==inset)return;
        floating=inset;
        if(inset)setBackground(ui.shape(ui.surface,22,true));
        else {
            android.graphics.drawable.GradientDrawable surface=ui.shape(ui.surface,0,false);
            float radius=ui.dp(24);
            surface.setCornerRadii(new float[]{radius,radius,radius,radius,0,0,0,0});
            setBackground(surface);
        }
        MarginLayoutParams size=(MarginLayoutParams)getLayoutParams();
        int side=ui.dp(inset?12:0);
        size.setMargins(side,ui.dp(inset?8:0),side,0);
        setLayoutParams(size);
    }
    void driving(boolean restricted) {
        if (driving == restricted) return;
        driving = restricted;
        if (restricted) parkedLevel = level;
        getChildAt(0).setEnabled(!restricted);
        getChildAt(0).setFocusable(!restricted);
        settle(restricted ? MEDIUM : parkedLevel, false);
    }

    void summarize(String text) {
        if (!text.contentEquals(summary.getText())) summary.setText(text);
    }
    void viewport(int height) {
        if (height<=0 || height==available) return;
        available=height;
        settle(level,false);
    }
    void orderDetails(boolean shown) {
        if (orderDetails == shown) return;
        orderDetails = shown;
        settle(level,false);
    }
    private int heightAt(int index) {
        int base=handleHeight(COLLAPSED)+Math.max(ui.dp(66),actions.getMeasuredHeight());
        int mapReserve=Math.min(ui.dp(orderDetails ? 146 : 212),available/3);
        int max=Math.max(base,available-mapReserve);
        if (index==COLLAPSED) return base;
        int needed=contentHeight>0 ? contentHeight+handleHeight(index)+Math.max(ui.dp(56),actions.getMeasuredHeight()) : ui.dp(330);
        int expanded=Math.max(base,Math.min(max,needed));
        if (index==EXPANDED) return expanded;
        return Math.max(base, Math.min(expanded, Math.min(ui.dp(390), available * 3 / 5)));
    }

    private int handleHeight(int index) { return ui.dp(index==COLLAPSED ? 48 : orderDetails ? 22 : 30); }
    private void resize(int h) {
        ViewGroup.LayoutParams lp=getLayoutParams();
        if (lp!=null && lp.height!=h) { lp.height=h; setLayoutParams(lp); }
    }
    void settle(int target, boolean animate) {
        int goal=heightAt(target);
        level=target;

        ViewGroup.LayoutParams handleSize=handle.getLayoutParams();
        int nextHeight=handleHeight(target);
        if(handleSize.height!=nextHeight){
            handleSize.height=nextHeight;
            handle.setLayoutParams(handleSize);
        }
        summary.setVisibility(target==COLLAPSED ? VISIBLE : GONE);
        summary.setGravity(Gravity.CENTER);
        if(target==COLLAPSED) scroll.scrollTo(0,0);
        getChildAt(0).setContentDescription(driving ? null : ui.msg(PANEL_LABELS[target]));
        if (animation!=null) animation.cancel();
        if (!animate || !ValueAnimator.areAnimatorsEnabled() || getHeight()==goal) { resize(goal); return; }
        animation=ValueAnimator.ofInt(getHeight(),goal);
        animation.setInterpolator(new DecelerateInterpolator());
        animation.setDuration(190);
        animation.addUpdateListener(v->resize((Integer)v.getAnimatedValue()));
        animation.addListener(new android.animation.AnimatorListenerAdapter(){
            @Override public void onAnimationEnd(android.animation.Animator animator){ if(animator==animation && !dragging)resize(heightAt(level)); }
        });
        animation.start();
    }
    void exploreMap() { if (level!=COLLAPSED) settle(COLLAPSED,true); }

    @Override public boolean onInterceptTouchEvent(MotionEvent e) {
        if (driving) return false;
        switch(e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                down=e.getRawY(); downX=e.getRawX(); startHeight=getHeight(); dragging=false;
                boolean handle=e.getY()<=getChildAt(0).getHeight();
                boolean content=e.getY()<actions.getTop();
                canExpand=handle || (content && level!=EXPANDED);
                canCollapse=handle || (content && !scroll.canScrollVertically(-1));
                if (tracker!=null) tracker.recycle();
                tracker=VelocityTracker.obtain(); tracker.addMovement(e);
                break;
            case MotionEvent.ACTION_MOVE:
                float delta=e.getRawY()-down;
                if (Math.abs(delta)>slop && Math.abs(delta)>Math.abs(e.getRawX()-downX)
                    && ((delta<0 && canExpand) || (delta>0 && canCollapse))) {
                    if (animation!=null) animation.cancel();
                    dragging=true; return true;
                }
                break;
        }
        return false;
    }
    @Override public boolean onTouchEvent(MotionEvent e) {
        if(!dragging) return super.onTouchEvent(e);
        if(tracker!=null) tracker.addMovement(e);
        int h=Math.max(heightAt(COLLAPSED),Math.min(heightAt(EXPANDED),startHeight+Math.round(down-e.getRawY())));
        if(e.getActionMasked()==MotionEvent.ACTION_MOVE) resize(h);
        if(e.getActionMasked()==MotionEvent.ACTION_UP || e.getActionMasked()==MotionEvent.ACTION_CANCEL) {
            float velocity=0;
            if(tracker!=null){tracker.computeCurrentVelocity(1000);velocity=tracker.getYVelocity();tracker.recycle();tracker=null;}
            int next=MEDIUM;
            if(h<(heightAt(COLLAPSED)+heightAt(MEDIUM))/2) next=COLLAPSED;
            if(h>(heightAt(EXPANDED)+heightAt(MEDIUM))/2) next=EXPANDED;
            if(Math.abs(velocity)>ui.dp(450)) next=velocity<0 ? (h>=heightAt(MEDIUM)?EXPANDED:MEDIUM) : (h<=heightAt(MEDIUM)?COLLAPSED:MEDIUM);
            dragging=false;settle(next,true);
        }
        return true;
    }
    @Override protected void onDetachedFromWindow(){
        if(animation!=null)animation.cancel();
        if(tracker!=null){tracker.recycle();tracker=null;}
        super.onDetachedFromWindow();
    }
}
