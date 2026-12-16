package net.droidlan;

import android.app.AlertDialog;
import android.graphics.drawable.GradientDrawable;
import android.view.*;
import android.widget.*;
import static net.droidlan.MainActivity.*;

/** A dismissible bottom sheet, with scrollable content and a fixed title and close control. */
final class Sheet {
    final AlertDialog dialog;
    final LinearLayout body;
    private final MainActivity a;
    private final Palette ui;

    Sheet(MainActivity activity,String title){
        a=activity;ui=a.ui;
        LinearLayout panel=a.column();
        int edge=a.tablet?30:a.sw<370?17:22;
        LinearLayout grab=a.row();grab.setGravity(Gravity.CENTER);
        View handle=new View(a);handle.setBackground(a.bg(ui.pick(0xffd7deea,0xff52637d),3,0));
        a.add(grab,handle,41,4);a.add(panel,grab,FULL,24);
        LinearLayout head=a.row();a.pad(head,edge,0);
        TextView heading=a.text(title,21,ui.ink,true);heading.setMaxLines(2);
        heading.setAccessibilityHeading(true);a.grow(head,heading);a.gap(head,8);
        FrameLayout close=new FrameLayout(a);
        close.setContentDescription("关闭");close.setBackground(a.bg(ui.bg,22,0));
        close.addView(a.icon("x",ui.sub),new FrameLayout.LayoutParams(a.dp(22),a.dp(22),Gravity.CENTER));
        a.add(head,close,40,40);a.block(panel,head);
        ScrollView scroll=new ScrollView(a){
            @Override protected void onMeasure(int width,int height){
                int max=(int)(a.getResources().getDisplayMetrics().heightPixels*.90)-a.dp(78);
                int available=MeasureSpec.getMode(height)==MeasureSpec.UNSPECIFIED?max:Math.min(max,MeasureSpec.getSize(height));
                super.onMeasure(width,MeasureSpec.makeMeasureSpec(Math.max(0,available),MeasureSpec.AT_MOST));
            }
        };
        scroll.setVerticalScrollBarEnabled(false);
        body=a.column();body.setPadding(a.dp(edge),a.dp(14),a.dp(edge),a.dp(26));
        scroll.addView(body);a.block(panel,scroll);
        dialog=new AlertDialog.Builder(a).setView(panel).create();
        dialog.setCanceledOnTouchOutside(true);
        a.click(close,dialog::dismiss);
        Window w=dialog.getWindow();
        GradientDrawable surface=a.bg(ui.surface,27,0);
        float r=a.dp(27);
        surface.setCornerRadii(new float[]{r,r,r,r,0,0,0,0});
        w.setBackgroundDrawable(surface);
        w.setGravity(Gravity.BOTTOM|Gravity.CENTER_HORIZONTAL);
        w.setDimAmount(ui.dark?.70f:.39f);
        w.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
        dialog.setOnShowListener(d->w.setLayout(Math.min(a.getResources().getDisplayMetrics().widthPixels,
            a.dp(a.tablet?740:620)),WindowManager.LayoutParams.WRAP_CONTENT));
    }
    void show(){dialog.show();}
    void paragraph(String s){
        TextView note=a.text(s,14,ui.sub,false);note.setLineSpacing(a.dp(3),1.13f);
        a.block(body,note);
    }
    TextView field(String title,String value){
        LinearLayout row=a.row();a.pad(row,0,7);
        a.add(row,a.text(title,13,ui.sub,false),a.sw<370?85:102,AUTO);
        TextView label=a.text(value==null||value.isEmpty()?"未获取":value,14,ui.ink,true);
        label.setGravity(Gravity.END|Gravity.CENTER_VERTICAL);
        label.setTextIsSelectable(true);a.grow(row,label);a.block(body,row);
        return label;
    }
    void note(String icon,String text,int fg,int bg){
        LinearLayout banner=a.row();banner.setBackground(a.bg(bg,15,0));a.pad(banner,12,13);
        a.add(banner,a.icon(icon,fg),20,20);a.gap(banner,9);
        TextView message=a.text(text,13,fg,true);message.setLineSpacing(a.dp(3),1);
        a.grow(banner,message);a.block(body,banner);a.gap(body,10);
    }
    TextView actions(String first,Runnable one,String last,Runnable two,boolean destructive){
        LinearLayout buttons=a.row();
        TextView l=a.button(first,ui.neutral,ui.tint,()->{dialog.dismiss();one.run();});
        TextView r=a.button(last,destructive?ui.negative:ui.surface,destructive?ui.negativeBg:ui.action,
                ()->{dialog.dismiss();two.run();});
        a.pad(l,5,9);a.pad(r,5,9);a.grow(buttons,l);a.gap(buttons,10);a.grow(buttons,r);
        a.gap(body,18);a.block(body,buttons);
        return l;
    }
}
