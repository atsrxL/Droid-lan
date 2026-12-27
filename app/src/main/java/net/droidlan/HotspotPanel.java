package net.droidlan;

import android.graphics.Typeface;
import android.view.View;
import android.widget.*;
import android.text.format.Formatter;
import org.json.*;
import static net.droidlan.TunnelService.*;

/** Surge 03 hotspot bridge panel: session-only radio status & strict isolation gates. */
final class HotspotPanel {
    private final MainActivity a;
    private final Profile p;
    final LocalApPanel local;
    private final Switch toggle;
    private final TextView state,info,devices,empty,apply,release,inspect;
    private final LinearLayout rows;
    private final HotspotCheck.Clients inventory=new HotspotCheck.Clients();
    private String rendered="";

    HotspotPanel(MainActivity activity,Profile profile,LinearLayout parent){
        a=activity;p=profile;
        local=new LocalApPanel(a,parent);

        a.sectionHeader(parent,"二层桥接控制",null,null);
        LinearLayout box=a.groupCard();

        LinearLayout head=a.row();a.pad(head,14,10);
        a.add(head,a.iconBadge("hotspot",a.ui.orange),28,28);a.gap(head,11);
        LinearLayout headText=a.column();
        a.block(headText,a.text("启用桥接",14,a.ui.ink,true));a.gap(headText,2);
        state=a.text("",12,a.ui.sub,true);a.block(headText,state);
        a.grow(head,headText);a.gap(head,8);

        toggle=a.switchControl();toggle.setContentDescription("启用热点桥接");
        toggle.setOnClickListener(v->{
            boolean enabled=p.sharedBridge()||localSelected(p);
            toggle.setChecked(enabled);
            LocalApService.Session session=LocalApService.session();
            if(enabled){save(false);return;}
            if(session!=null){session.bridge(a,p.id);return;}
            a.confirm("允许热点接入家庭网络？",
                    "仅限隔离测试网。可信终端可与测试网设备互访。退出桥接后，系统热点可能恢复移动网络共享。"
                    +"\n\n请使用蜂窝上行和单频热点。先断开终端，等桥接就绪后再接入。",
                    "取消","允许并启用",()->{
                        if(LocalApService.session()!=null){a.toast("热点已变更，请重新确认");return;}
                        HotspotCheck.inspect(a,()->save(true));
                    });
        });
        head.addView(toggle);a.block(box,head);

        info=a.text("",12,a.ui.sub,false);info.setLineSpacing(a.dp(2),1.08f);
        info.setPadding(a.dp(14),0,a.dp(14),a.dp(12));
        a.block(box,info);

        apply=a.button("应用并重连",a.ui.surface,a.ui.action,()->{
            LocalApService.Session session=LocalApService.session();
            if(session!=null&&(localSelected(p)||canRetry(session)))session.bridge(a,p.id);
            else a.confirmApply(p.sharedBridge());
        });
        release=a.button("结束隔离",a.ui.negative,a.ui.negativeBg,a::confirmDisconnect);
        for(TextView button:new TextView[]{apply,release}){
            LinearLayout.LayoutParams lp=a.lp(MainActivity.FULL,MainActivity.AUTO,0);
            lp.setMargins(a.dp(14),0,a.dp(14),a.dp(10));box.addView(button,lp);
        }

        a.insetLine(box,53);
        LinearLayout diagRow=a.row();a.pad(diagRow,14,11);
        a.add(diagRow,a.iconBadge("check",a.ui.primary),28,28);a.gap(diagRow,11);
        LinearLayout diagTxt=a.column();
        TextView diagTitle=a.text("热点桥接预检",14,a.ui.ink,true);
        diagTitle.setOnClickListener(x->HotspotCheck.inspect(a,null));
        a.block(diagTxt,diagTitle);a.gap(diagTxt,2);
        a.block(diagTxt,a.text("只读核验卸载、BPF 规则与接口过滤",12,a.ui.sub,false));
        a.grow(diagRow,diagTxt);a.gap(diagRow,6);
        a.add(diagRow,a.icon("right",a.ui.muted),12,12);
        a.click(diagRow,()->HotspotCheck.inspect(a,null));
        a.block(box,diagRow);
        a.block(parent,box);

        TextView foot=a.text("概览页的圆形按钮连接本机。点「启动桥接热点」可直接创建专用热点并桥接。",12,a.ui.muted,false);
        a.pad(foot,4,6);a.block(parent,foot);

        LinearLayout clientsHead=a.row();clientsHead.setPadding(a.dp(4),a.dp(10),a.dp(4),a.dp(6));
        devices=a.text("关联终端",12,a.ui.muted,true);a.grow(clientsHead,devices);
        a.block(parent,clientsHead);

        LinearLayout clients=a.groupCard();
        empty=a.text("",13,a.ui.sub,false);a.pad(empty,14,13);a.block(clients,empty);
        rows=a.column();a.block(clients,rows);
        inspect=a.button("读取终端 · Root",a.ui.action,a.ui.soft,()->inventory.inspect(a));
        LinearLayout.LayoutParams lp=a.lp(MainActivity.FULL,MainActivity.AUTO,0);
        lp.setMargins(a.dp(14),0,a.dp(14),a.dp(12));clients.addView(inspect,lp);
        a.block(parent,clients);
    }

    private boolean systemBridge(){
        Profile eff=effective(p);
        return p.sharedBridge()||eff.sharedBridge()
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
        if(busy&&!checking&&!waiting&&(enable||transportChanged(a,p)))a.confirmApply(enable);
    }
    private String size(long n){return n<0?"未知":Formatter.formatShortFileSize(a,n);}
    static String title(JSONObject r){
        String s=r.optString("State");
        if("active".equals(s))return "已桥接 · "+r.optString("Detail");
        if("blocked".equals(s))return "已拒绝桥接";
        if("expired".equals(s))return "热点已变更 · 需要重连";
        if("isolated".equals(s))return "已停止桥接";
        if("paused".equals(s))return "已暂停转发";
        if("ready".equals(s))return (r.optBoolean("Verifying")?"等待终端响应验证 · ":"等待终端申请地址 · ")+r.optString("Detail");
        return "等待热点";
    }
    static String event(String report){
        try{
            JSONObject data=new JSONObject(report);
            String state=data.optString("State");
            if("blocked".equals(state)||"expired".equals(state)||"isolated".equals(state))
                return title(data)+" · "+data.optString("Detail");
            return title(data);
        }catch(JSONException ignored){return "状态未知";}
    }
    static boolean ready(String report){
        try{return ready(new JSONObject(report));}
        catch(JSONException e){return false;}
    }
    static boolean ready(JSONObject data){
        String state=data.optString("State");
        return "ready".equals(state)||"active".equals(state);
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
        boolean dedicated=localSelected(p);
        boolean wanted=p.sharedBridge()||dedicated;
        boolean localMode=dedicated||localEffective&&boundTo(owner);
        local.refresh(systemBlocked,localMode,localEffective&&!address.isEmpty()&&(live||ready),staleOwner);
        boolean probing=session!=null&&session.pending;
        boolean refused=canRetry(session);
        boolean retry=refused;
        toggle.setChecked(wanted||probing);
        boolean padMate=session!=null&&session.padMate!=null;
        toggle.setEnabled(!padMate&&!probing&&(session==null||session.active())&&!checking&&!restarting&&(!busy||waiting||!address.isEmpty()));
        boolean pending=!address.isEmpty()&&(bridging()!=wanted||staleOwner&&dedicated);
        apply.setText(retry?"重试桥接":"应用并重连");
        apply.setVisibility(!padMate&&(retry||pending)&&!probing&&!restarting?View.VISIBLE:View.GONE);
        release.setVisibility(sharedIsolated?View.VISIBLE:View.GONE);
        String label;
        if(staleOwner){
            label=dedicated?"热点已变更 · 需要重连":"专用桥接已停止 · 手机隧道保持连接";
        }else if(on){
            String base=data.has("State")?title(data):"等待隔离检查";
            label=localEffective?"专用热点 · "+base:base;
        }else if(dedicated){
            label="正在连接专用热点桥接";
        }else if(p.sharedBridge()){
            label="已保存系统共享桥接 · 连接后可在此应用";
        }else{
            label=!owner.isEmpty()?"已关闭 · 可启用当前 Root 专用热点桥接":"已关闭";
        }
        if(pending&&!staleOwner)label=(on?label:"未桥接")+" · 重连后"+(wanted?"启用":"关闭");
        if(probing)label=owner.isEmpty()?"等待 Root 专用热点":"正在检查桥接条件";
        else if(retry)label="未桥接";
        state.setText(label);
        state.setTextColor(retry||pending||on&&!live?a.ui.caution:live?a.ui.positive:a.ui.sub);
        String note="每台终端独立获取上游地址、网关和 DNS。手机保留自己的地址。";
        if(probing)note="正在自动检查，无需手动预检。";
        else if(refused)note="请解决上方提示的问题后重试。";
        else if(staleOwner){
            note=dedicated?"请应用并重连，重新检查热点身份和隔离条件。":"可单独使用手机隧道。需要桥接时，请在上方启动专用热点。";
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
        boolean standalone=session!=null&&session.active()&&!probing&&!localMode&&!wanted&&!usesOwner(owner);
        inventory.bind(standalone?session:null);
        inspect.setVisibility(standalone?View.VISIBLE:View.GONE);
        inspect.setEnabled(!inventory.reading);
        inspect.setText(inventory.action());
        if(standalone)list=inventory.data==null?null:inventory.data.optJSONArray("Clients");
        int count=list==null?0:list.length();
        devices.setText(list!=null?"关联终端 · "+count:"关联终端");
        empty.setVisibility(count==0?View.VISIBLE:View.GONE);
        empty.setText(list!=null?"暂无关联终端。":standalone?
                (inventory.data==null?"按需读取当前终端和无线流量，仅在此页显示。":inventory.data.optString("Error","无法读取，请检查 Root 授权。")):
                staleOwner?"原专用热点已变更，重新桥接后可查看终端。":
                "桥接后可查看终端 IP、MAC 和转发流量。");
        String key=list==null?"":(standalone?"local":"bridge")+list;
        if(rendered.equals(key))return;
        rendered=key;rows.removeAllViews();
        for(int i=0;i<count;i++){
            JSONObject c=list.optJSONObject(i);if(c==null)continue;
            String ip=c.optString("IP","");
            if(i>0)a.insetLine(rows,14);
            LinearLayout item=a.column();a.pad(item,14,10);
            TextView ipView=a.text(ip.isEmpty()?"IP 未确认":ip,14,a.ui.ink,true);
            ipView.setTypeface(Typeface.MONOSPACE);a.block(item,ipView);a.gap(item,2);
            TextView macView=a.text("MAC  "+c.optString("MAC","未知"),12,a.ui.sub,false);
            macView.setTypeface(Typeface.MONOSPACE);a.block(item,macView);a.gap(item,2);
            TextView traffic=a.text((standalone?"无线流量":"已转发")+"   ↑ "+size(c.optLong("Up",-1))+"    ↓ "+size(c.optLong("Down",-1)),12,a.ui.sub,false);
            traffic.setTypeface(Typeface.MONOSPACE);a.block(item,traffic);
            a.block(rows,item);
        }
    }
}
