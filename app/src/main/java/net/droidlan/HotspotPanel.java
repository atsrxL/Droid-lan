package net.droidlan;

import android.view.View;
import android.widget.*;
import android.text.format.Formatter;
import org.json.*;
import static net.droidlan.TunnelService.*;

/** Session-only radio status. Client identities never enter preferences, logs or backups. */
final class HotspotPanel {
    private final MainActivity a;
    private final Profile p;
    final LocalApPanel local;
    private final Switch toggle;
    private final TextView state,info,devices,empty,apply,release,inspect;
    private final LinearLayout rows;
    private String rendered="";

    HotspotPanel(MainActivity activity,Profile profile,LinearLayout parent){
        a=activity;p=profile;
        LinearLayout title=a.row();
        a.grow(title,a.text("热点桥接",a.sw<370?21:24,a.ui.ink,true));
        TextView tag=a.text("实验",11,a.ui.caution,true);
        a.pad(tag,8,5);tag.setBackground(a.bg(a.ui.amber,8,0));title.addView(tag);
        title.setMinimumHeight(a.dp(44));a.block(parent,title);a.gap(parent,a.gapSize());
        local=new LocalApPanel(a,parent);

        LinearLayout box=a.panel(),head=a.row();
        a.add(head,a.icon("hotspot",a.ui.action),22,22);a.gap(head,9);
        a.grow(head,a.text("启用桥接",a.sectionTitle(),a.ui.ink,true));
        toggle=a.switchControl();toggle.setContentDescription("启用热点桥接");
        toggle.setOnClickListener(v->{
            toggle.setChecked(p.hotspot);
            if(p.hotspot)save(false);
            else a.confirm("允许热点接入家庭网络？",
                "只在隔离测试网使用。热点内所有已授权终端都可直接访问家庭设备，家庭设备也可主动访问终端。请仅允许可信终端连接。\n\n使用蜂窝上行和单频热点。接桥会阻止系统热点分配地址。终端可能需要重新连接 Wi-Fi。退出后会恢复系统热点，可能使用移动流量。",
                "取消","允许并启用",()->HotspotCheck.inspect(a,()->save(true)));
        });
        head.addView(toggle);a.block(box,head);a.gap(box,10);
        state=a.text("",14,a.ui.sub,true);a.block(box,state);a.gap(box,5);
        info=a.text("",13,a.ui.sub,false);info.setLineSpacing(a.dp(2),1.1f);a.block(box,info);
        apply=a.button("应用并重连",a.ui.surface,a.ui.action,a::confirmApply);
        release=a.button("结束隔离",a.ui.negative,a.ui.surface,a::confirmDisconnect);
        for(TextView button:new TextView[]{apply,release}){
            LinearLayout.LayoutParams lp=a.lp(MainActivity.FULL,MainActivity.AUTO,0);
            lp.topMargin=a.dp(12);box.addView(button,lp);
        }
        a.gap(box,14);a.line(box);a.gap(box,14);
        TextView diagnostic=a.button("热点桥接预检",a.ui.action,a.ui.soft,()->HotspotCheck.inspect(a,null));
        a.glyph(diagnostic,"check",a.ui.action,17,false);a.block(box,diagnostic);
        a.gap(box,8);
        a.block(box,a.text("预检只读取状态，无需开热点或断开隧道。",12,a.ui.sub,false));
        a.block(parent,box);a.gap(parent,a.gapSize());
        LinearLayout clients=a.panel();
        devices=a.text("",a.sectionTitle(),a.ui.ink,true);a.block(clients,devices);
        empty=a.text("",13,a.ui.sub,false);empty.setPadding(0,a.dp(10),0,0);a.block(clients,empty);
        rows=a.column();a.block(clients,rows);a.block(parent,clients);
        inspect=a.button("读取终端 · Root",a.ui.action,a.ui.soft,local::inspectClients);
        LinearLayout.LayoutParams lp=a.lp(MainActivity.FULL,MainActivity.AUTO,0);
        lp.topMargin=a.dp(10);clients.addView(inspect,lp);
    }

    private void save(boolean enable){
        if(a.isDestroyed()||!p.id.equals(Profile.selected(a)))return;
        p.hotspot=enable;
        try{p.save();}catch(IllegalStateException e){a.toast("热点设置保存失败");a.reloadProfile();return;}
        a.refresh();
        if(busy&&!checking&&!waiting&&transportChanged(a,p))a.confirmApply();
    }
    private String size(long n){return n<0?"未知":Formatter.formatShortFileSize(a,n);}
    static String title(JSONObject r){
        String s=r.optString("State");
        if("active".equals(s))return "已桥接 · "+r.optString("Detail");
        if("blocked".equals(s))return "已拒绝桥接";
        if("isolated".equals(s))return "已停止桥接";
        if("ready".equals(s))return "等待终端申请地址 · "+r.optString("Detail");
        return "等待热点";
    }
    static String summary(){
        if(hotspotReport.isEmpty())return "等待检查";
        try{return title(new JSONObject(hotspotReport));}
        catch(JSONException e){return "状态未知";}
    }
    void refresh(){
        local.refresh(p.hotspot||effective(p).hotspot||!hotspotReport.isEmpty());
        LocalApService.Session session=LocalApService.session();
        toggle.setChecked(p.hotspot);
        toggle.setEnabled((session==null||p.hotspot)&&!checking&&!restarting&&(!busy||waiting||!address.isEmpty()));
        boolean on=effective(p).hotspot&&(!address.isEmpty()||!hotspotReport.isEmpty());
        boolean pending=!address.isEmpty()&&on!=p.hotspot;
        apply.setVisibility(pending&&!restarting?View.VISIBLE:View.GONE);
        release.setVisibility(busy&&phase.startsWith("热点已隔离")?View.VISIBLE:View.GONE);
        JSONObject data=new JSONObject();
        if(on&&!hotspotReport.isEmpty())try{data=new JSONObject(hotspotReport);}catch(JSONException ignored){}
        boolean live="active".equals(data.optString("State"));
        boolean ready="ready".equals(data.optString("State"));
        String label=on?(data.has("State")?title(data):"等待隔离检查"):p.hotspot?"已启用 · 连接前检查热点":"已关闭";
        if(pending)label=(on?label:"未桥接")+" · 重连后"+(p.hotspot?"启用":"关闭");
        state.setText(label);state.setTextColor(pending||on&&!live?a.ui.caution:live?a.ui.positive:a.ui.sub);
        String note="每台终端独立获取家庭 DHCP 租约，使用家庭网关和 DNS。手机的分流设置只影响手机。";
        if(on||p.hotspot){
            if(on&&!live&&!ready&&data.has("Detail"))note=data.optString("Detail")+"\n"+note;
            note+="\n仅支持 IPv4。终端请重新获取地址。大 UDP 包可能丢失，建议终端 MTU 1360 或更低。";
            if(on&&!live&&!ready)note+=" 未桥接时请勿假设系统热点已停止共享流量。";
        }
        info.setText(session==null?note:"专用热点与家庭桥接分开运行。当前热点由系统分配地址，尚未验证桥接隔离。");
        JSONArray list=live||ready?data.optJSONArray("Clients"):null;
        boolean standalone=session!=null&&session.active();
        inspect.setVisibility(standalone?View.VISIBLE:View.GONE);
        inspect.setEnabled(!local.reading);
        inspect.setText(local.reading?"正在读取…":local.inventory==null?"读取终端 · Root":"刷新终端 · Root");
        if(standalone)list=local.inventory==null?null:local.inventory.optJSONArray("Clients");
        int count=list==null?0:list.length();
        devices.setText(list!=null?"关联终端 · "+count:"关联终端");
        empty.setVisibility(count==0?View.VISIBLE:View.GONE);
        empty.setText(list!=null?"暂无关联终端。":standalone?
                (local.inventory==null?"按需读取当前终端和无线流量，仅在此页显示。":local.inventory.optString("Error","无法读取，请检查 Root 授权。")):
                "桥接后可查看终端 IP、MAC 和转发流量。");
        String key=list==null?"":(standalone?"local":"bridge")+list;
        if(rendered.equals(key))return;
        rendered=key;rows.removeAllViews();
        for(int i=0;i<count;i++){
            JSONObject c=list.optJSONObject(i);if(c==null)continue;
            String ip=c.optString("IP","");
            a.gap(rows,10);a.line(rows);a.gap(rows,10);
            a.block(rows,a.text(ip.isEmpty()?"IP 未确认":ip,14,a.ui.ink,true));
            a.block(rows,a.text("MAC  "+c.optString("MAC","未知"),13,a.ui.sub,false));
            a.block(rows,a.text((standalone?"无线流量":"已转发")+"   ↑ "+size(c.optLong("Up",-1))+"    ↓ "+size(c.optLong("Down",-1)),12,a.ui.sub,false));
        }
    }
}
