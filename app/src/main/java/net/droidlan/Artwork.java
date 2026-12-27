package net.droidlan;

import android.content.Context;
import android.graphics.*;
import android.view.View;
import android.graphics.drawable.Drawable;

/** Vector artwork for the dashboard and navigation, measured in density-independent units. */
final class Artwork extends View {
    private final Paint pen=new Paint(Paint.ANTI_ALIAS_FLAG);
    private String icon;
    void setIcon(String name){icon=name;invalidate();}
    private final int ink;
    Artwork(Context context,String name,int color){
        super(context);icon=name;ink=color;
        pen.setStrokeCap(Paint.Cap.ROUND);pen.setStrokeJoin(Paint.Join.ROUND);
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
    }
    private void stroke(int c,float w){
        pen.setColor(c);pen.setStyle(Paint.Style.STROKE);pen.setStrokeWidth(w);
    }
    private void fill(int c){pen.setColor(c);pen.setStyle(Paint.Style.FILL);}
    private void shape(Canvas c,float... pts){
        Path p=new Path(); p.moveTo(pts[0],pts[1]);
        for(int i=2;i<pts.length;i+=2)p.lineTo(pts[i],pts[i+1]);c.drawPath(p,pen);
    }
    // Share the same strokes between rail controls and compact text actions.
    Drawable glyph(int size){
        Drawable d=new Drawable(){
            @Override public void draw(Canvas canvas){
                int save=canvas.save();
                canvas.translate(getBounds().left,getBounds().top);
                drawIcon(canvas,getBounds().width(),getBounds().height());
                canvas.restoreToCount(save);
            }
            @Override public int getOpacity(){return PixelFormat.TRANSLUCENT;}
            @Override public void setAlpha(int a){pen.setAlpha(a);}
            @Override public void setColorFilter(ColorFilter cf){pen.setColorFilter(cf);}
        };
        d.setBounds(0,0,size,size);
        return d;
    }
    @Override protected void onDraw(Canvas c){drawIcon(c,getWidth(),getHeight());}
    private void drawIcon(Canvas c,float w,float h){
        c.scale(w/24,h/24);stroke(ink,1.8f);
        switch(icon){
            case "open":case "close":
                c.drawRoundRect(2.25f,3.5f,21.75f,20.5f,3.25f,3.25f,pen);
                shape(c,8.5f,4,8.5f,20);
                if(icon.equals("open"))shape(c,14,9,17,12,14,15);
                else shape(c,17,9,14,12,17,15);
                break;
            case "auto":
                c.drawCircle(12,12,9.25f,pen);fill(ink);c.drawArc(2.75f,2.75f,21.25f,21.25f,90,180,true,pen);break;
            case "sun":
                c.drawCircle(12,12,4.3f,pen);
                for(int i=0;i<8;i++){shape(c,12,1.5f,12,3.7f);c.rotate(45,12,12);}break;
            case "moon":
                Path moon=new Path();moon.moveTo(21,14);
                moon.cubicTo(20,19,14,23,8,20);moon.cubicTo(0,16,2,5,10,3);
                moon.cubicTo(8,10,14,16,21,14);c.drawPath(moon,pen);break;
            case "expand":shape(c,6,9,12,15,18,9);break;
            case "power":
                c.drawArc(3,3.5f,21,21.5f,-52,284,false,pen);shape(c,12,2,12,12);break;
            case "refresh":
                c.drawArc(3,3,21,21,190,145,false,pen);c.drawArc(3,3,21,21,10,145,false,pen);
                shape(c,20,3,20,9,14,9);shape(c,4,21,4,15,10,15);break;
            case "history":
                c.drawArc(3,3,21,21,179,315,false,pen);shape(c,2,6,2,12,8,12);shape(c,12,7,12,12,16,14);break;
            case "info":
                c.drawCircle(12,12,9,pen);shape(c,12,11,12,16);fill(ink);c.drawCircle(12,7.6f,1.2f,pen);break;
            case "network":
                fill(ink);c.drawCircle(12,10,2,pen);stroke(ink,1.7f);shape(c,9,21,12,11,15,21);
                for(int r:new int[]{6,10}){c.drawArc(12-r,10-r,12+r,10+r,138,84,false,pen);c.drawArc(12-r,10-r,12+r,10+r,-42,84,false,pen);}break;
            case "pulse":shape(c,2,12,6,12,9,4,14,20,17,12,22,12);break;
            case "trash":
                shape(c,3,6,21,6);shape(c,5,6,6,20,8,21,16,21,18,20,19,6);
                shape(c,9,5,10,3,14,3,15,5);shape(c,10,10,10,17);shape(c,14,10,14,17);break;
            case "start":
                fill(ink);
                Path play=new Path();
                play.moveTo(5,5);play.quadTo(5,1,8.5f,3);play.lineTo(20,10);
                play.quadTo(23,12,20,14);play.lineTo(8.5f,21);play.quadTo(5,23,5,19);
                play.close();c.drawPath(play,pen);break;
            case "stop":fill(ink);c.drawRoundRect(4,4,20,20,3,3,pen);break;
            case "play":shape(c,6,4,19,12,6,20,6,4);break;
            case "pause":stroke(ink,2.5f);shape(c,8,5,8,19);shape(c,16,5,16,19);break;
            case "x":shape(c,6,6,18,18);shape(c,18,6,6,18);break;
            case "phone":c.drawRoundRect(5,2,19,22,3,3,pen);shape(c,10,18,14,18);break;
            case "globe":
                c.drawCircle(12,12,9,pen);c.drawOval(8,3,16,21,pen);shape(c,3,12,21,12);break;
            case "gear":
                Path cog=new Path();
                for(int i=0;i<8;i++){
                    for(int j=0;j<4;j++){
                        double a=i*Math.PI/4+(j==0?-.30:j==1?-.17:j==2?.17:.30);
                        float radius=j==0||j==3?8:10.2f;
                        float x=12+radius*(float)Math.cos(a),y=12+radius*(float)Math.sin(a);
                        if(i==0&&j==0)cog.moveTo(x,y);else cog.lineTo(x,y);
                    }
                }
                cog.close();c.drawPath(cog,pen);c.drawCircle(12,12,3.4f,pen);break;
            case "back":shape(c,15,5,8,12,15,19);break;
            case "home":
                shape(c,3,10,12,3,21,10,21,19,19,21,5,21,3,19,3,10);shape(c,9,15,15,15);break;
            case "hotspot":
                for(int r=6;r<=10;r+=4){
                    c.drawArc(12-r,12-r,12+r,12+r,-48,96,false,pen);
                    c.drawArc(12-r,12-r,12+r,12+r,132,96,false,pen);
                }
                fill(ink);c.drawCircle(12,12,2.3f,pen);break;
            case "wifi":
                for(int i=0;i<3;i++){
                    float r=5+4*i;c.drawArc(12-r,19-r,12+r,19+r,225,90,false,pen);
                }
                fill(ink);c.drawCircle(12,19,1.55f,pen);break;
            case "settings":
                shape(c,3,7,7,7);shape(c,13,7,21,7);shape(c,3,17,12,17);shape(c,18,17,21,17);
                c.drawCircle(10,7,3,pen);c.drawCircle(15,17,3,pen);break;
            case "logs":
                c.drawRoundRect(4,3,20,21,3,3,pen);shape(c,8,8,16,8);shape(c,8,12,16,12);shape(c,8,16,13,16);break;
            case "check":
                shape(c,12,2,20,5,20,12,18,17,12,22,6,17,4,12,4,5,12,2);shape(c,8.5f,11.5f,11,14,15.8f,9);break;
            case "wg-layer":
                Path shield=new Path();shield.moveTo(12,2.5f);shield.lineTo(3.8f,5.7f);
                shield.lineTo(3.8f,11.3f);shield.cubicTo(3.8f,16.6f,7.4f,19.6f,12,21.6f);
                shield.cubicTo(16.6f,19.6f,20.2f,16.6f,20.2f,11.3f);shield.lineTo(20.2f,5.7f);shield.close();
                c.drawPath(shield,pen);c.drawCircle(12,10.6f,2.2f,pen);shape(c,12,13,12,16);break;
            case "wg":
            case "lock":
                c.drawRoundRect(4,10,20,21,3,3,pen);c.drawArc(7,3,17,16,180,180,false,pen);
                shape(c,12,14,12,17);break;
            case "vx":
                shape(c,2,7,12,2,22,7,12,12,2,7);shape(c,2,12,12,17,22,12);shape(c,2,17,12,22,22,17);break;
            case "dhcp":
                c.drawRoundRect(3,4,21,17,2,2,pen);shape(c,8,21,16,21);shape(c,12,17,12,21);shape(c,7,12,9,12);break;
            case "copy":
                c.drawRoundRect(8,8,21,21,2,2,pen);shape(c,15,5,15,3,4,3,3,4,3,15,5,15);break;
            case "down":shape(c,12,4,12,20);shape(c,6,14,12,20,18,14);break;
            case "up":shape(c,12,20,12,4);shape(c,6,10,12,4,18,10);break;
            case "time":c.drawCircle(12,12,9,pen);shape(c,12,7,12,12,16,14);break;
            case "right":shape(c,9,6,15,12,9,18);break;
            case "key":
                c.drawCircle(16.5f,7.5f,5,pen);shape(c,13,11,3,21,3,17,6,17,6,14,9,14);break;
        }
    }
}
