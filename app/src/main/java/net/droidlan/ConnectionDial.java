package net.droidlan;

import android.graphics.*;
import android.view.Gravity;
import android.view.MotionEvent;
import android.widget.*;
import static net.droidlan.MainActivity.*;

/** One circular target. The address and timer stay readable while the link is up. */
final class ConnectionDial extends LinearLayout {
    final TextView elapsed;
    private final Paint pen=new Paint(Paint.ANTI_ALIAS_FLAG);
    private final boolean online;
    private final int accent;
    private Shader face,glow;

    ConnectionDial(MainActivity a,boolean online,boolean connecting,String status,String ip,String action){
        super(a);
        this.online=online;
        accent=online?0xff00b69a:0xff287aff;
        setOrientation(VERTICAL);
        setGravity(Gravity.CENTER);
        setWillNotDraw(false);
        setFocusable(true);
        setOnClickListener(v->a.toggle());
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_YES);
        setContentDescription((online?status+"，"+ip:status)+"，"+action);
        setDescendantFocusability(FOCUS_BLOCK_DESCENDANTS);
        LinearLayout center=a.column();
        center.setGravity(Gravity.CENTER);
        center.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
        int size=a.tablet?266:a.sh<740?216:240;
        int width=Math.min(size,a.widthAvailable());
        if(online){
            a.add(center,a.icon("check",Color.WHITE),25,25);
            a.gap(center,4);
            a.add(center,line(a,status,13,false),FULL,20);
            TextView address=line(a,ip,22,true);
            address.setLetterSpacing(-.02f);
            a.add(center,address,FULL,32);
            LinearLayout timer=a.row();
            a.add(timer,line(a,"连接时长",11,false),48,21);
            a.gap(timer,5);
            elapsed=line(a,"00:00:00",13,false);
            elapsed.setTypeface(Typeface.MONOSPACE);
            a.add(timer,elapsed,66,21);
            a.add(center,timer,AUTO,21);
            a.gap(center,10);
        }else{
            elapsed=null;
            if(connecting){
                a.add(center,a.icon("pulse",Color.WHITE),46,46);
                a.add(center,line(a,status,16,true),FULL,26);
                a.gap(center,9);
            }else{
                a.add(center,a.icon("start",Color.WHITE),64,64);
                a.gap(center,7);
            }
        }
        boolean stop=connecting||online;
        TextView label=line(a,action,stop?13:16,true);
        if(stop){
            label.setBackground(a.bg(0x29ffffff,16,0x44ffffff));
            a.glyph(label,"stop",Color.WHITE,13,false);
            a.pad(label,12,0);
        }
        label.setOnClickListener(v->performClick());
        a.add(center,label,stop?108:FULL,stop?31:28);
        a.add(this,center,width-58,AUTO);
        setLayoutParams(a.lp(width,width,0));
    }

    private TextView line(MainActivity a,String value,int size,boolean bold){
        TextView text=a.text(value,size,Color.WHITE,bold);
        a.fit(text,10,size);
        text.setGravity(Gravity.CENTER);
        return text;
    }

    @Override public CharSequence getAccessibilityClassName(){return Button.class.getName();}

    @Override public boolean onInterceptTouchEvent(MotionEvent event){
        // Route the label and icon through the same pressed state as the rest of the dial.
        return true;
    }

    @Override public boolean onTouchEvent(MotionEvent event){
        if(event.getActionMasked()==MotionEvent.ACTION_DOWN){
            float r=getWidth()/2f,dx=event.getX()-r,dy=event.getY()-r;
            if(dx*dx+dy*dy>r*r)return false;
        }
        return super.onTouchEvent(event);
    }

    @Override protected void onSizeChanged(int w,int h,int oldW,int oldH){
        super.onSizeChanged(w,h,oldW,oldH);
        face=new LinearGradient(.3f*w,.1f*h,.72f*w,.9f*h,
                online?new int[]{0xff00ac99,0xff008d84,0xff007579}:
                       new int[]{0xff369aff,0xff1676fb,0xff2656df},null,Shader.TileMode.CLAMP);
        glow=new RadialGradient(.5f*w,.53f*h,.47f*w,
                (accent&0xffffff)|0x66000000,accent&0xffffff,Shader.TileMode.CLAMP);
    }

    @Override protected void onDraw(Canvas c){
        super.onDraw(c);
        float r=getWidth()/2f,unit=r/120f;
        pen.setShader(glow);pen.setAlpha(255);
        c.drawPaint(pen);
        c.save();
        c.translate(r,r);
        c.scale(unit,unit);
        pen.setShader(null);
        pen.setStyle(Paint.Style.STROKE);
        pen.setStrokeCap(Paint.Cap.ROUND);
        pen.setColor(accent);
        pen.setAlpha(50);
        pen.setStrokeWidth(1.5f);
        c.drawCircle(0,0,109,pen);
        for(int i=0;i<72;i++){
            boolean major=i%6==0;
            pen.setAlpha(major?158:66);
            pen.setStrokeWidth(major?2f:1.4f);
            c.drawLine(0,-114,0,major?-119:-116,pen);
            c.rotate(5);
        }
        pen.setAlpha(220);
        pen.setStrokeWidth(3);
        for(int i=0;i<4;i++)c.drawArc(-109,-109,109,109,55+90*i,online?70:30,false,pen);
        pen.setStyle(Paint.Style.FILL);
        c.restore();
        pen.setShader(face);pen.setAlpha(isPressed()?200:255);
        c.drawCircle(r,r,(isPressed()?98:101)*unit,pen);
    }
}
