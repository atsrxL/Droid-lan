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
        TextView tag=a.text("实验预览",11,a.ui.caution,true);
        a.pad(tag,8,5);tag.setBackground(a.bg(a.ui.amber,8,0));title.addView(tag);
        title.setMinimumHeight(a.dp(44));a.block(parent,title);a.gap(parent,a.gapSize());
        local=new LocalApPanel(a,parent);

        LinearLayout box=a.panel(),head=a.row();
        a.add(head,a.icon("hotspot",a.ui.action),22,22);a.gap(head,9);
        a.grow(head,a.text("启用桥接",a.sectionTitle(),a.ui.ink,true));
        toggle=a.switchControl();toggle.setContentDescription("启用热点桥接");
        toggle.setOnClickListener(v->{
            toggle.setChecked(p.hotspot);
            LocalApService.Session session=LocalApService.session();
            if(p.hotspot||session!=null&&session.awaitingReady(p.id)){save(false);return;}
            if(session!=null){session.bridge(a,p.id);return;}
            a.confirm("允许热点接入家庭网络？",
                    "仅限隔离测试网。可信终端可与测试网设备互访。退出桥接后，系统热点可能恢复移动网络共享。"
                    +"\n\n请使用蜂窝上行和单频热点。先断开终端，等桥接就绪后再接入。",
                    "取消","允许并启用",()->{
                        if(LocalApService.session()!=null){a.toast("热点已变更，请重新确认");return;}
                        HotspotCheck.inspect(a,()->save(true));
                    });
        });
        head.addView(toggle);a.block(box,head);a.gap(box,10);
        state=a.text("",14,a.ui.sub,true);a.block(box,state);a.gap(box,5);
        info=a.text("",13,a.ui.sub,false);info.setLineSpacing(a.dp(2),1.1f);a.block(box,info);
        apply=a.button("应用并重连",a.ui.surface,a.ui.action,()->{
            LocalApService.Session session=LocalApService.session();
            if(session!=null&&(p.localBridge||session.awaitingReady(p.id)||canRetry(session)))
                session.bridge(a,p.id);
            else a.confirmApply();
        });
        release=a.button("结束隔离",a.ui.negative,a.ui.surface,a::confirmDisconnect);
        for(TextView button:new TextView[]{apply,release}){
            LinearLayout.LayoutParams lp=a.lp(MainActivity.FULL,MainActivity.AUTO,0);
            lp.topMargin=a.dp(12);box.addView(button,lp);
        }
        a.gap(box,14);a.line(box);a.gap(box,14);
        TextView diagnostic=a.button("热点桥接预检",a.ui.action,a.ui.soft,()->HotspotCheck.inspect(a,null));
        a.glyph(diagnostic,"check",a.ui.action,17,false);a.block(box,diagnostic);
        a.gap(box,8);
        a.block(box,a.text("启动专用热点会自动检查。这里可以单独查看诊断结果。",12,a.ui.sub,false));
        a.block(parent,box);a.gap(parent,a.gapSize());
        LinearLayout clients=a.panel();
        devices=a.text("",a.sectionTitle(),a.ui.ink,true);a.block(clients,devices);
        empty=a.text("",13,a.ui.sub,false);empty.setPadding(0,a.dp(10),0,0);a.block(clients,empty);
        rows=a.column();a.block(clients,rows);a.block(parent,clients);
        inspect=a.button("读取终端 · Root",a.ui.action,a.ui.soft,local::inspectClients);
        LinearLayout.LayoutParams lp=a.lp(MainActivity.FULL,MainActivity.AUTO,0);
        lp.topMargin=a.dp(10);clients.addView(inspect,lp);
    }

    private boolean systemBridge(){
        Profile eff=effective(p);
        return p.hotspot&&!p.localBridge||eff.hotspot&&!eff.localBridge
                ||!p.localBridge&&!eff.localBridge&&!hotspotReport.isEmpty();
    }
    private boolean canRetry(LocalApService.Session session){
        return session!=null&&session.active()&&!session.errorFor(p.id).isEmpty()&&!systemBridge();
    }
    private void save(boolean enable){
        if(a.isDestroyed()||!p.id.equals(Profile.selected(a)))return;
        if(!p.saveBridge(enable,false)){a.toast("热点设置保存失败");a.reloadProfile();return;}
        LocalApService.Session s=LocalApService.session();
        if(!enable&&s!=null&&p.id.equals(s.target))s.clearBridge();
        a.refresh();
        if(busy&&!checking&&!waiting&&transportChanged(a,p))a.confirmApply();
    }
    private String size(long n){return n<0?"未知":Formatter.formatShortFileSize(a,n);}
    static String title(JSONObject r){
        String s=r.optString("State");
        if("active".equals(s))return "已桥接 · "+r.optString("Detail");
        if("blocked".equals(s))return "已拒绝桥接";
        if("expired".equals(s))return "热点已变更 · 需要重连";
        if("isolated".equals(s))return "已停止桥接";
        if("ready".equals(s))return "等待终端申请地址 · "+r.optString("Detail");
        return "等待热点";
    }
    static boolean ready(String report){
        try{
            String state=new JSONObject(report).optString("State");
            return "ready".equals(state)||"active".equals(state);
        }catch(JSONException e){return false;}
    }
    static String summary(){
        if(hotspotReport.isEmpty())return "等待检查";
        try{return title(new JSONObject(hotspotReport));}
        catch(JSONException e){return "状态未知";}
    }
    void refresh(){
        LocalApService.Session session=LocalApService.session();
        String owner=LocalApService.ownerId();
        Profile eff=effective(p);
        boolean on=eff.hotspot&&(!address.isEmpty()||!hotspotReport.isEmpty());
        boolean systemBlocked=systemBridge();
        JSONObject data=new JSONObject();
        if(on&&!hotspotReport.isEmpty())try{data=new JSONObject(hotspotReport);}catch(JSONException ignored){}
        boolean staleOwner=on&&eff.localBridge&&(!boundTo(owner)||"expired".equals(data.optString("State")));
        boolean live=!staleOwner&&"active".equals(data.optString("State"));
        boolean ready=!staleOwner&&"ready".equals(data.optString("State"));
        boolean localEffective=on&&eff.localBridge;
        boolean localSaved=p.hotspot&&p.localBridge;
        boolean temporary=session!=null&&session.awaitingReady(p.id);
        boolean wanted=p.hotspot||temporary;
        boolean localMode=localSaved||temporary||localEffective&&boundTo(owner);
        local.refresh(systemBlocked,localMode,localEffective&&!address.isEmpty()&&(live||ready),staleOwner);
        boolean probing=session!=null&&session.pending;
        boolean refused=canRetry(session);
        boolean retry=refused||localSaved&&!owner.isEmpty()&&!busy;
        toggle.setChecked(wanted||probing);
        toggle.setEnabled(!probing&&(session==null||session.active())&&!checking&&!restarting&&(!busy||waiting||!address.isEmpty()));
        boolean pending=!address.isEmpty()&&(on!=wanted||(p.hotspot&&eff.localBridge!=p.localBridge)||staleOwner);
        apply.setText(retry?"重试桥接":"应用并重连");
        apply.setVisibility((retry||pending&&!(staleOwner&&localSaved&&owner.isEmpty()))&&!probing&&!restarting?View.VISIBLE:View.GONE);
        release.setVisibility(busy&&phase.startsWith("热点已隔离")?View.VISIBLE:View.GONE);
        String label;
        if(staleOwner){
            label=owner.isEmpty()?"专用热点已停止 · 转发已断开":"热点已变更 · 需要重连";
        }else if(on){
            String base=data.has("State")?title(data):"等待隔离检查";
            label=localEffective?"专用热点 · "+base:base;
        }else if(temporary){
            label="正在连接专用热点桥接";
        }else if(p.hotspot){
            label=localSaved?"已启用 · 专用热点模式（请先启动 Root 专用热点）":"已启用 · 连接前检查热点";
        }else{
            label=!owner.isEmpty()?"已关闭 · 可启用当前 Root 专用热点桥接":"已关闭";
        }
        if(pending&&!(staleOwner&&localSaved)){
            label=(on?label:"未桥接")+" · 重连后"+(p.hotspot?(p.localBridge?"启用专用桥接":"启用"):"关闭");
        }
        if(probing)label=owner.isEmpty()?"等待 Root 专用热点":"正在检查桥接条件";
        else if(retry)label="未桥接";
        else if(localSaved&&!owner.isEmpty()&&!on)label=waiting?"等待离开家庭网络":"正在连接专用热点桥接";
        state.setText(label);
        state.setTextColor(retry||pending||on&&!live||(localSaved&&owner.isEmpty())?a.ui.caution:live?a.ui.positive:a.ui.sub);
        String note="每台终端独立获取上游地址、网关和 DNS。手机分流设置只影响手机。";
        if(probing)note="正在自动检查，无需手动预检。";
        else if(refused)note="请解决上方提示的问题后重试。";
        else if(retry)note=!fault.isEmpty()?fault:a.atHome()?"已在家庭网络，使用蜂窝上行后重试。":"隧道尚未连接，请检查当前网络后重试。";
        else if(staleOwner&&localSaved){
            note=owner.isEmpty()?"请创建 Root 专用热点，启动时可自动桥接。":"请应用并重连，重新检查热点身份和隔离条件。";
        }else if(!on&&!wanted&&!owner.isEmpty()){
            note="打开开关可将当前 Root 专用热点接入隔离测试网。";
        }else if(on||wanted){
            if(on&&!live&&!ready&&data.has("Detail"))note=data.optString("Detail")+"\n"+note;
            if(localMode&&!pending&&!ready&&!live)note+="\n仅限隔离测试网，请在桥接就绪后接入终端。";
            if(systemBlocked&&!live&&!ready)note+="\n未桥接时，系统热点仍可能共享移动数据。";
            note+="\n仅支持 IPv4。大 UDP 包可能丢失，建议终端 MTU 1360 或更低。";
        }
        info.setText(note);
        JSONArray list=live||ready?data.optJSONArray("Clients"):null;
        boolean standalone=session!=null&&session.active()&&!probing&&!localMode&&!p.hotspot;
        inspect.setVisibility(standalone?View.VISIBLE:View.GONE);
        inspect.setEnabled(!local.reading);
        inspect.setText(local.reading?"正在读取…":local.inventory==null?"读取终端 · Root":"刷新终端 · Root");
        if(standalone)list=local.inventory==null?null:local.inventory.optJSONArray("Clients");
        int count=list==null?0:list.length();
        devices.setText(list!=null?"关联终端 · "+count:"关联终端");
        empty.setVisibility(count==0?View.VISIBLE:View.GONE);
        empty.setText(list!=null?"暂无关联终端。":standalone?
                (local.inventory==null?"按需读取当前终端和无线流量，仅在此页显示。":local.inventory.optString("Error","无法读取，请检查 Root 授权。")):
                staleOwner?"原专用热点已变更，重新桥接后可查看终端。":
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
