package net.droidlan;

import android.app.AlertDialog;
import android.graphics.Typeface;
import android.text.TextUtils;
import android.view.*;
import android.widget.*;
import static net.droidlan.MainActivity.*;
import static net.droidlan.TunnelService.*;

/** Surge inset grouped controls for Home Wi-Fi identity and away auto-resume. */
final class HomePanel {
    private final MainActivity a;
    private final Palette ui;
    private final Profile p;
    private final HomeWatch watch;
    private final LinearLayout saved,lock;
    private final TextView status,remember,forget,hint,retry;
    private final Switch enabled,resume;
    private boolean reading;
    private AlertDialog dialog;
    private HomeNetwork shown;
    void detach(){if(dialog!=null)dialog.dismiss();}

    HomePanel(MainActivity activity,Profile profile,LinearLayout parent){
        a=activity;ui=a.ui;p=profile;watch=HomeWatch.get(a);
        LinearLayout box=a.groupCard();

        // Keep head children as [icon, gap, title("家庭网络识别"), Switch] for accessibility & tests.
        LinearLayout head=a.row();a.pad(head,14,10);
        a.add(head,a.iconBadge("wifi",ui.active),28,28);a.gap(head,11);
        a.grow(head,a.text("家庭网络识别",14,ui.ink,true));
        enabled=toggle("家庭网络识别",this::enable);head.addView(enabled);
        a.block(box,head);

        saved=a.column();saved.setBackground(a.bg(ui.bg,10,0));a.pad(saved,12,10);
        LinearLayout.LayoutParams sp=a.lp(FULL,AUTO,0);sp.setMargins(a.dp(14),0,a.dp(14),a.dp(10));
        box.addView(saved,sp);
        status=a.text("",11,ui.sub,true);a.pad(status,7,3);

        LinearLayout actions=a.row();actions.setPadding(a.dp(14),0,a.dp(14),a.dp(12));
        remember=a.button("",ui.action,ui.soft,this::capture);remember.setMinHeight(a.dp(36));remember.setTextSize(13);
        forget=a.button("忘记",ui.negative,ui.negativeBg,this::forget);forget.setMinHeight(a.dp(36));forget.setTextSize(13);
        a.pad(remember,8,6);a.pad(forget,14,6);
        a.grow(actions,remember);a.gap(actions,8);actions.addView(forget);
        a.block(box,actions);

        a.insetLine(box,14);
        LinearLayout bottom=a.row(),desc=a.column();a.pad(bottom,14,10);
        a.block(desc,a.text("离家自动恢复",14,ui.ink,true));a.gap(desc,2);
        a.block(desc,a.text("手动断开后，本次离家不再恢复。",12,ui.sub,false));
        a.grow(bottom,desc);a.gap(bottom,8);
        resume=toggle("离家自动恢复",()->{
            p.resumeAway=!p.resumeAway;save();
        });bottom.addView(resume);a.block(box,bottom);

        lock=a.row();lock.setBackground(a.bg(ui.amber,10,0));a.pad(lock,11,8);
        a.add(lock,a.icon("wg",ui.caution),15,15);a.gap(lock,7);
        hint=a.text("",12,ui.caution,true);a.grow(lock,hint);
        retry=a.text("",12,ui.action,true);retry.setBackground(a.bg(ui.surface,7,0));a.pad(retry,9,5);
        a.click(retry,()->{
            if(waiting)a.service(STOP);
            else if(wgOnly())a.confirmDisconnect();
            else if(busy&&!checking)a.toggle();
            else watch.refresh();
        });
        lock.addView(retry);
        LinearLayout.LayoutParams lp=a.lp(FULL,AUTO,0);lp.setMargins(a.dp(14),0,a.dp(14),a.dp(12));
        box.addView(lock,lp);

        a.block(parent,box);refresh();
    }
    private Switch toggle(String label,Runnable action){
        Switch s=a.switchControl();
        s.setContentDescription(label);
        s.setOnClickListener(v->{if(current())action.run();refresh();});
        return s;
    }
    private void enable(){
        if(p.home==null){capture();return;}
        p.homeEnabled=!p.homeEnabled;
        if(!p.homeEnabled)p.resumeAway=false;
        save();
    }
    private void save(){
        if(!current())return;
        try{p.save();}
        catch(IllegalStateException e){a.toast("无法保存家庭 Wi-Fi");a.reloadProfile();return;}
        if(!busy)fault="";watch.refresh();refresh();
    }
    private boolean current(){
        return !a.isDestroyed()&&!a.isFinishing()&&a.homePanel==this&&p.id.equals(Profile.selected(a));
    }
    private void forget(){
        a.confirm("忘记家庭 Wi-Fi？","仅清除本配置记住的网络，并关闭自动识别和恢复。隧道参数会保留。","取消","忘记此网络",()->{
            if(!current())return;
            p.home=null;p.homeEnabled=p.resumeAway=false;save();
        });
    }
    private void capture(){
        if(!current()||reading)return;
        if(watch.address.isEmpty()){a.toast("请先连接家里的 Wi-Fi，并等待分配 IPv4 地址");return;}
        reading=true;refresh();
        watch.capture(wifi->{
            reading=false;
            if(!current())return;
            refresh();
            Sheet sheet=a.sheet(wifi==null?"未能识别当前 Wi-Fi":"设为家庭 Wi-Fi？");
            dialog=sheet.dialog;
            if(wifi==null){
                sheet.paragraph("请确认已连接家庭 Wi-Fi，已获取私有 IPv4 地址，并已向 Droid LAN 授予 Root 以读取 Wi-Fi 名称。");
                sheet.actions("取消",()->{},"重试",this::capture,false);
            }else{
                String last=p.prefs.getString("lastSubnet","");
                if(!last.isEmpty()&&!last.equals(wifi.network))sheet.note("info","与上次隧道网段 "+last+" 不同，请核对。",ui.caution,ui.amber);
                sheet.paragraph("Wi-Fi 名称（SSID）和网段都相同时，会自动断开隧道，使用 Wi-Fi 直连。同名同网段的多个 AP 可直接漫游。");
                a.gap(sheet.body,10);
                sheet.field("Wi-Fi 名称",wifi.ssid);sheet.field("家庭网段",wifi.network);
                sheet.actions("取消",()->{},"记住并启用",()->{
                    if(!current())return;
                    p.home=wifi;p.homeEnabled=true;save();
                },false);
            }
            sheet.show();
        });
    }
    private void field(String k,String v){
        a.gap(saved,6);
        LinearLayout row=a.row();a.grow(row,a.text(k,12,ui.sub,false));
        TextView val=a.text(v,12,ui.ink,true);val.setTypeface(Typeface.MONOSPACE);
        row.addView(val);a.block(saved,row);
    }
    private void identity(){
        if(shown==p.home&&saved.getChildCount()>0)return;
        shown=p.home;
        if(status.getParent()!=null)((ViewGroup)status.getParent()).removeView(status);
        saved.removeAllViews();
        if(shown==null){
            a.block(saved,a.text("尚未设置家庭网络",13,ui.ink,true));a.gap(saved,4);
            TextView help=a.text("在家连接 Wi-Fi 后记住当前网络。仅记录 Wi-Fi 名称（SSID）和 IPv4 网段，支持多 AP 漫游。读取名称需要 Root，记录仅随加密备份导出。",12,ui.sub,false);
            help.setLineSpacing(a.dp(2),1.05f);a.block(saved,help);return;
        }
        LinearLayout label=a.row();
        TextView name=a.text(shown.ssid,14,ui.ink,true);name.setSingleLine();name.setEllipsize(TextUtils.TruncateAt.END);
        a.grow(label,name);a.gap(label,6);label.addView(status);a.block(saved,label);
        field("家庭网段",shown.network);
    }
    void refresh(){
        boolean editable=!reading;
        enabled.setChecked(p.homeEnabled);enabled.setEnabled(editable);
        resume.setChecked(p.resumeAway);resume.setEnabled(editable&&p.homeEnabled);
        remember.setEnabled(editable);remember.setAlpha(editable?1f:.5f);
        remember.setText(reading?"正在读取 Wi-Fi…":p.home==null?"记住当前 Wi-Fi":"重新记住当前 Wi-Fi");
        forget.setVisibility(p.home==null?View.GONE:View.VISIBLE);forget.setEnabled(editable);forget.setAlpha(editable?1f:.5f);
        identity();
        boolean warning=!HomeWatch.warning(watch.state).isEmpty();
        boolean home=watch.state==HomeNetwork.State.HOME;
        String label=!p.homeEnabled?"识别已关闭":home?"已在家庭网络":warning?"网段重叠":
                watch.state==HomeNetwork.State.CHECKING?"正在识别…":"当前在外";
        status.setText(label);status.setTextColor(home?ui.positive:warning?ui.caution:ui.sub);
        status.setBackground(a.bg(home?ui.mint:warning?ui.amber:ui.tint,6,0));
        lock.setVisibility(checking||waiting||watch.state==HomeNetwork.State.UNKNOWN?View.VISIBLE:View.GONE);
        hint.setText(waiting?(recoveringFull?"等待恢复完整隧道":recoveringWG?"等待恢复 WireGuard":"已安排本次离家恢复"):checking?"正在检测环境":"未能核实家庭 Wi-Fi");
        retry.setText(waiting?"取消恢复":busy?(address.isEmpty()&&!wgOnly()?"取消":"断开连接"):"重新检测");
        retry.setVisibility(checking?View.GONE:View.VISIBLE);
    }
}
