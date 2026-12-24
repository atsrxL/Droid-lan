package net.droidlan;

import android.app.AlertDialog;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.view.*;
import android.widget.*;
import static net.droidlan.MainActivity.*;

/** Surge iOS-style bottom sheet with grabber, hairline header, and crisp actions. */
final class Sheet {
    final AlertDialog dialog;
    final LinearLayout body;
    private final MainActivity a;
    private final Palette ui;

    Sheet(MainActivity activity,String title){
        a=activity;ui=a.ui;
        LinearLayout panel=a.column();
        int edge=a.tablet?22:16;
        LinearLayout grab=a.row();grab.setGravity(Gravity.CENTER);
        View handle=new View(a);handle.setBackground(a.bg(ui.stroke,2,0));
        a.add(grab,handle,36,4);a.add(panel,grab,FULL,18);
        LinearLayout head=a.row();head.setPadding(a.dp(edge),a.dp(2),a.dp(edge),a.dp(10));
        TextView heading=a.text(title,17,ui.ink,true);heading.setMaxLines(2);
        heading.setAccessibilityHeading(true);a.grow(head,heading);a.gap(head,8);
        TextView close=a.text("关闭",14,ui.action,true);
        close.setContentDescription("关闭");a.pad(close,6,6);
        head.addView(close);a.block(panel,head);
        a.line(panel);

        ScrollView scroll=new ScrollView(a){
            @Override protected void onMeasure(int width,int height){
                int max=(int)(a.getResources().getDisplayMetrics().heightPixels*.86)-a.dp(70);
                int available=MeasureSpec.getMode(height)==MeasureSpec.UNSPECIFIED?max:Math.min(max,MeasureSpec.getSize(height));
                super.onMeasure(width,MeasureSpec.makeMeasureSpec(Math.max(0,available),MeasureSpec.AT_MOST));
            }
        };
        scroll.setVerticalScrollBarEnabled(false);
        body=a.column();body.setPadding(a.dp(edge),a.dp(12),a.dp(edge),a.dp(20));
        scroll.addView(body);a.block(panel,scroll);
        dialog=new AlertDialog.Builder(a).setView(panel).create();
        dialog.setCanceledOnTouchOutside(true);
        a.click(close,dialog::dismiss);
        Window w=dialog.getWindow();
        GradientDrawable surface=a.bg(ui.bg,18,0);
        float r=a.dp(18);
        surface.setCornerRadii(new float[]{r,r,r,r,0,0,0,0});
        w.setBackgroundDrawable(surface);
        w.setGravity(Gravity.BOTTOM|Gravity.CENTER_HORIZONTAL);
        w.setDimAmount(ui.dark?.70f:.42f);
        w.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
        dialog.setOnShowListener(d->w.setLayout(Math.min(a.getResources().getDisplayMetrics().widthPixels,
            a.dp(a.tablet?620:540)),WindowManager.LayoutParams.WRAP_CONTENT));
    }
    void show(){dialog.show();}
    void paragraph(String s){
        TextView note=a.text(s,13,ui.sub,false);note.setLineSpacing(a.dp(3),1.1f);
        a.block(body,note);
    }
    TextView field(String title,String value){
        LinearLayout row=a.row();a.pad(row,0,6);
        a.add(row,a.text(title,13,ui.sub,false),a.sw<370?85:100,AUTO);
        TextView label=a.text(value==null||value.isEmpty()?"未获取":value,13,ui.ink,true);
        label.setTypeface(Typeface.MONOSPACE);
        label.setGravity(Gravity.END|Gravity.CENTER_VERTICAL);
        label.setTextIsSelectable(true);a.grow(row,label);a.block(body,row);
        return label;
    }
    void note(String icon,String text,int fg,int bg){
        LinearLayout banner=a.row();banner.setBackground(a.bg(bg,10,0));a.pad(banner,11,10);
        a.add(banner,a.icon(icon,fg),18,18);a.gap(banner,8);
        TextView message=a.text(text,12,fg,true);message.setLineSpacing(a.dp(2),1.06f);
        a.grow(banner,message);a.block(body,banner);a.gap(body,10);
    }
    TextView actions(String first,Runnable one,String last,Runnable two,boolean destructive){
        LinearLayout buttons=a.row();
        TextView l=a.button(first,ui.ink,ui.surface2,()->{dialog.dismiss();one.run();});
        TextView r=a.button(last,destructive?ui.negative:ui.surface,destructive?ui.negativeBg:ui.action,
                ()->{dialog.dismiss();two.run();});
        a.pad(l,6,8);a.pad(r,6,8);a.grow(buttons,l);a.gap(buttons,8);a.grow(buttons,r);
        a.gap(body,14);a.block(body,buttons);
        return l;
    }
}
