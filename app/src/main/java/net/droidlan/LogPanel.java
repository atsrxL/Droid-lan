package net.droidlan;

import android.graphics.Typeface;
import android.view.Gravity;
import android.view.View;
import android.widget.*;
import static net.droidlan.MainActivity.*;

/** Only redraw the timeline when the tunnel's in-memory log actually changes. */
final class LogPanel {
    private final MainActivity a;
    private final Palette ui;
    private final LinearLayout timeline;
    private final TextView clear,copy;
    private String last;
    LogPanel(MainActivity activity,LinearLayout body){
        a=activity;ui=a.ui;
        LinearLayout header=a.row();
        a.grow(header,a.text("运行日志",a.sw<370?20:24,ui.ink,true));
        copy=a.button("复制",ui.action,ui.soft,()->a.copy("运行日志",TunnelService.logs()));
        clear=a.button("清空",ui.sub,ui.surface,()->a.confirm("清空日志？","将清除本次运行的日志，分流查询记录和已保存的配置会保留。","取消","清空日志",TunnelService::clear));
        a.pad(copy,10,6);a.pad(clear,10,6);
        header.addView(copy);a.gap(header,7);header.addView(clear);a.block(body,header);a.gap(body,a.gapSize());
        LinearLayout card=a.panel(),title=a.row();
        a.grow(title,a.text("本次会话",a.sectionTitle(),ui.ink,true));
        TextView profile=a.text(a.profileName(),12,ui.sub,true);
        profile.setMaxWidth(a.dp(Math.min(230,a.widthAvailable()/2)));
        profile.setSingleLine();profile.setEllipsize(android.text.TextUtils.TruncateAt.END);
        profile.setBackground(a.bg(ui.tint,9,0));a.pad(profile,9,6);title.addView(profile);
        a.block(card,title);a.gap(card,5);timeline=a.column();a.block(card,timeline);
        a.block(body,card);a.gap(body,12);
        a.block(body,a.text("仅在内存中保留最近 100 条。环境检测需要 Root 权限。",12,ui.sub,false));
    }
    void refresh(){
        String log=TunnelService.logs();
        if(log.equals(last))return;
        last=log;timeline.removeAllViews();
        boolean empty=log.isEmpty();
        copy.setEnabled(!empty);clear.setEnabled(!empty);
        copy.setAlpha(empty?.5f:1f);clear.setAlpha(empty?.5f:1f);
        if(empty){
            TextView note=a.text("暂无日志",14,ui.sub,false);
            note.setGravity(Gravity.CENTER);a.pad(note,0,46);a.block(timeline,note);return;
        }
        boolean first=true;
        for(String entry:log.split("\\n\\n")){
            if(!first)a.line(timeline);
            LinearLayout row=a.row();row.setGravity(Gravity.TOP);a.pad(row,0,15);
            View dot=new View(a);dot.setBackground(a.bg(first?ui.positive:ui.primary,9,0));
            LinearLayout.LayoutParams mark=a.lp(7,7,0);mark.topMargin=a.dp(6);row.addView(dot,mark);a.gap(row,9);
            int cut=entry.indexOf("  ");
            if(cut>0){
                TextView time=a.text(entry.substring(0,cut),12,ui.sub,false);
                time.setTypeface(Typeface.MONOSPACE);a.add(row,time,61,20);
                a.gap(row,7);
            }
            TextView message=a.text(cut>0?entry.substring(cut+2):entry,13,ui.ink,true);
            message.setLineSpacing(a.dp(3),1);message.setTextIsSelectable(true);
            a.grow(row,message);a.block(timeline,row);first=false;
        }
    }
}
