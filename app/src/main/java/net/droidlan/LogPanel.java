package net.droidlan;

import android.graphics.Typeface;
import android.view.Gravity;
import android.view.View;
import android.widget.*;
import static net.droidlan.MainActivity.*;

/** Surge request-inspector style in-memory event log timeline. */
final class LogPanel {
    private final MainActivity a;
    private final Palette ui;
    private final LinearLayout timeline;
    private final TextView clear,copy,count;
    private String last;

    LogPanel(MainActivity activity,LinearLayout body){
        a=activity;ui=a.ui;
        LinearLayout bar=a.row();bar.setPadding(a.dp(4),a.dp(2),a.dp(4),a.dp(8));
        a.grow(bar,a.text("本次运行 · 全部会话",12,ui.muted,true));
        count=a.text("0 / 100",11,ui.muted,false);count.setTypeface(Typeface.MONOSPACE);
        bar.addView(count);a.gap(bar,10);
        copy=a.text("复制",13,ui.action,true);a.pad(copy,6,4);
        a.click(copy,()->a.copy("运行日志",TunnelService.logs()));
        clear=a.text("清空",13,ui.negative,true);a.pad(clear,6,4);
        a.click(clear,()->a.confirm("清空日志？","将清除本次运行的日志，已保存的配置会保留。","取消","清空日志",TunnelService::clear));
        bar.addView(copy);a.gap(bar,4);bar.addView(clear);
        a.block(body,bar);

        LinearLayout card=a.groupCard();
        timeline=a.column();a.block(card,timeline);
        a.block(body,card);
        TextView note=a.text("仅在内存中保留最近 100 条，不记录私钥或热点密码。",12,ui.muted,false);
        a.pad(note,4,8);a.block(body,note);
    }

    void refresh(){
        String log=TunnelService.logs();
        if(log.equals(last))return;
        last=log;timeline.removeAllViews();
        boolean empty=log.isEmpty();
        copy.setEnabled(!empty);clear.setEnabled(!empty);
        copy.setAlpha(empty?.4f:1f);clear.setAlpha(empty?.4f:1f);
        if(empty){
            count.setText("0 / 100");
            TextView note=a.text("暂无日志",13,ui.sub,false);
            note.setGravity(Gravity.CENTER);a.pad(note,0,38);a.block(timeline,note);return;
        }
        String[] entries=log.split("\\n\\n");
        count.setText(entries.length+" / 100");
        boolean first=true;
        for(String entry:entries){
            if(!first)a.insetLine(timeline,14);
            LinearLayout row=a.row();row.setGravity(Gravity.TOP);a.pad(row,13,10);
            int dotColor=entry.contains("失败")||entry.contains("超时")||entry.contains("冲突")||entry.contains("重叠")?ui.orange:
                    first||entry.contains("已连接")||entry.contains("握手")||entry.contains("正常")?ui.active:ui.primary;
            View dot=new View(a);dot.setBackground(a.bg(dotColor,4,0));
            LinearLayout.LayoutParams mark=a.lp(7,7,0);mark.topMargin=a.dp(5);row.addView(dot,mark);a.gap(row,8);
            int cut=entry.indexOf("  ");
            if(cut>0){
                TextView time=a.text(entry.substring(0,cut).replace(' ','\n'),11,ui.muted,false);
                time.setTypeface(Typeface.MONOSPACE);a.add(row,time,56,MainActivity.AUTO);
                a.gap(row,6);
            }
            TextView message=a.text(cut>0?entry.substring(cut+2):entry,13,ui.ink,false);
            message.setLineSpacing(a.dp(2),1.05f);message.setTextIsSelectable(true);
            a.grow(row,message);a.block(timeline,row);first=false;
        }
    }
}
