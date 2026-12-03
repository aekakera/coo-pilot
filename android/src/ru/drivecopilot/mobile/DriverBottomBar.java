package ru.drivecopilot.mobile;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.view.Gravity;
import android.view.View;
import android.view.animation.AccelerateDecelerateInterpolator;
import android.widget.LinearLayout;

final class DriverBottomBar extends LinearLayout {
    private final Paint indicator=new Paint(Paint.ANTI_ALIAS_FLAG);
    private final float radius;
    private float position;
    private ValueAnimator transition;

    DriverBottomBar(Context context,DriverUi ui,int initial){
        super(context);
        setGravity(Gravity.CENTER_VERTICAL);
        setWillNotDraw(false);
        setBaselineAligned(false);
        indicator.setColor(ui.soft);
        radius=ui.dp(16);
        position=initial;
    }

    void move(int from,int to){
        if(transition!=null)transition.cancel();
        if(from==to || !ValueAnimator.areAnimatorsEnabled()){
            position=to;
            invalidate();
            return;
        }
        position=from;
        transition=ValueAnimator.ofFloat(from,to);
        transition.setDuration(230);
        transition.setInterpolator(new AccelerateDecelerateInterpolator());
        transition.addUpdateListener(animation->{position=(float)animation.getAnimatedValue();invalidate();});
        transition.start();
    }

    @Override protected void onDraw(Canvas canvas){
        super.onDraw(canvas);
        if(getChildCount()==0)return;
        int index=Math.min((int)position,getChildCount()-1);
        View a=getChildAt(index), b=getChildAt(Math.min(index+1,getChildCount()-1));
        float progress=position-index;
        float left=a.getLeft()+(b.getLeft()-a.getLeft())*progress;
        float right=a.getRight()+(b.getRight()-a.getRight())*progress;
        canvas.drawRoundRect(left,getPaddingTop(),right,getHeight()-getPaddingBottom(),radius,radius,indicator);
    }

    @Override protected void onDetachedFromWindow(){
        if(transition!=null)transition.cancel();
        super.onDetachedFromWindow();
    }
}
