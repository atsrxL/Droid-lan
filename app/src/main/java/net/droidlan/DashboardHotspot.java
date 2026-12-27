package net.droidlan;

import android.graphics.Typeface;
import android.text.format.Formatter;
import android.view.Gravity;
import android.widget.*;
import org.json.*;
import static net.droidlan.MainActivity.*;
import static net.droidlan.TunnelService.*;

/** Overview actions share the dedicated radio's ownership and stop semantics with Quick Settings. */
final class DashboardHotspot extends LinearLayout {
    private final MainActivity a;
    private final Profile p;
    private final Palette ui;
    private final TextView button;
    private final LinearLayout devices;
    private final HotspotCheck.Clients inventory=new HotspotCheck.Clients();
    private LocalApService.Session owner;
    private LanTile.Action action;
    private boolean manage;
    private String rendered,lastReport="";
    private JSONObject data;
    private ClientRow[] rows=new ClientRow[0];

    DashboardHotspot(MainActivity activity,Profile profile){
        super(activity);
        a=activity;p=profile;ui=a.ui;
        setOrientation(VERTICAL);setGravity(Gravity.CENTER_HORIZONTAL);
        a.gap(this,12);
        button=a.text("",14,ui.action,true);
        button.setMinHeight(a.dp(46));a.pad(button,22,6);
        button.setGravity(Gravity.CENTER);
        a.click(button,this::toggle);
        a.add(this,button,AUTO,AUTO);
        devices=a.column();
        a.block(this,devices);
    }

    private void toggle(){
        if(manage){a.navigate(HOTSPOT);return;}
        // Never turn a stale start tap into a stop (or stop a replacement radio).
        LanTile.State current=LanTile.state(a,true);
        if(action!=current.action||owner!=LocalApService.session()){a.refresh();return;}
        LanTile.perform(a,current);
    }

    void refresh(){
        owner=LocalApService.session();
        boolean bridge=bridging();
        manage=effective(p).sharedBridge()||p.sharedBridge();
        boolean standalone=owner!=null&&owner.active()&&!owner.pending&&!bridge&&!manage&&!usesOwner(LocalApService.ownerId());
        inventory.bind(standalone?owner:null);
        LanTile.State state=LanTile.state(a,true,p);
        action=state.action;
        boolean stopping=action==LanTile.Action.STOP_AP;
        boolean starting=LocalApService.loading()||owner!=null&&(owner.pending||!owner.active());
        boolean enabled=manage||action!=LanTile.Action.DISABLED;
        String label=manage?"管理共享桥接":!stopping?"启动桥接热点":starting?"取消启动":
                bridge?"停止桥接热点":"关闭专用热点";
        String error=owner==null?LocalApService.failure:owner.errorFor(p.id);
        String note=!error.isEmpty()?error:enabled?"":state.detail;
        String report=bridge?hotspotReport:"";
        boolean updated=!report.equals(lastReport);
        if(updated){
            lastReport=report;data=null;
            if(!report.isEmpty())try{data=new JSONObject(report);}catch(JSONException ignored){}
        }
        JSONArray clients=standalone&&inventory.data!=null?inventory.data.optJSONArray("Clients"):
                data!=null&&HotspotPanel.ready(data)?data.optJSONArray("Clients"):null;
        int count=clients==null?0:clients.length();
        String key=label+"|"+enabled+"|"+note+"|"+bridge+"|"+standalone+"|"+inventory.action()+"|"+count;
        if(key.equals(rendered)&&!updated)return;
        if(!key.equals(rendered)||count==0){
            rendered=key;
            int color=stopping?ui.negative:ui.action;
            button.setVisibility(bridge&&manage?GONE:VISIBLE);
            button.setText(label);button.setEnabled(enabled);
            button.setAlpha(enabled?1f:.55f);
            button.setTextColor(color);
            button.setBackground(a.bg(stopping?ui.negativeBg:ui.soft,24,0));
            a.glyph(button,"hotspot",color,20,false);
            devices.removeAllViews();
            rows=new ClientRow[count];
            if(!note.isEmpty()){
                TextView warning=a.text(note,12,error.isEmpty()?ui.sub:ui.caution,false);
                warning.setGravity(Gravity.CENTER);a.pad(warning,8,5);
                a.click(warning,()->a.navigate(HOTSPOT));
                a.block(devices,warning);
            }
            if(!bridge&&!standalone)return;
            header(standalone,clients);
            LinearLayout card=a.groupCard();
            if(count==0){
                String message=clients!=null?"暂无关联终端":standalone?inventory.data==null?
                        "可按需读取专用热点的终端和无线流量":inventory.data.optString("Error","请检查 Root 授权"):
                        report.isEmpty()?"正在检查热点桥接":HotspotPanel.event(report);
                TextView empty=a.text(message,13,ui.sub,false);
                a.pad(empty,14,12);a.block(card,empty);
            }
            for(int i=0;i<count;i++){
                if(i>0)a.insetLine(card,56);
                rows[i]=new ClientRow(card);
            }
            a.block(devices,card);
        }
        // Traffic counters change every report. Keep the controls and scroll position stable.
        for(int i=0;i<count;i++)rows[i].update(clients.optJSONObject(i));
    }

    private void header(boolean standalone,JSONArray clients){
        LinearLayout head=a.row();a.pad(head,4,6);
        head.addView(a.text("热点终端",12,ui.sub,true));
        if(clients!=null){
            a.gap(head,6);head.addView(a.badge(clients.length()+" 台",ui.action,ui.soft));
        }
        a.grow(head,new Space(a));
        TextView link=a.text(standalone?inventory.action():"管理热点",12,ui.action,true);
        a.pad(link,2,6);a.glyph(link,"right",ui.action,12,true);
        a.click(link,()->{if(standalone)inventory.inspect(a);else a.navigate(HOTSPOT);});
        link.setEnabled(!inventory.reading);
        head.addView(link);
        a.block(devices,head);
    }

    private final class ClientRow {
        final TextView ip=a.text("",14,ui.ink,true);
        final TextView mac=a.text("",11,ui.sub,false);
        final TextView down,up;
        ClientRow(LinearLayout card){
            LinearLayout row=a.row();a.pad(row,14,10);
            FrameLayout icon=new FrameLayout(a);icon.setBackground(a.bg(ui.soft,18,0));
            icon.addView(a.icon("phone",ui.action),new FrameLayout.LayoutParams(a.dp(19),a.dp(19),Gravity.CENTER));
            a.add(row,icon,34,34);a.gap(row,10);
            LinearLayout identity=a.column();
            a.fit(ip,10,14);a.block(identity,ip);a.gap(identity,2);
            mac.setTypeface(Typeface.MONOSPACE);a.fit(mac,9,11);
            a.block(identity,mac);a.grow(row,identity);a.gap(row,5);
            LinearLayout traffic=a.column();
            down=total(traffic,"down",ui.positive);
            up=total(traffic,"up",ui.action);
            row.addView(traffic);a.block(card,row);
        }
        TextView total(LinearLayout parent,String icon,int color){
            TextView text=a.text("",12,ui.sub,false);
            text.setGravity(Gravity.END|Gravity.CENTER_VERTICAL);
            a.glyph(text,icon,color,14,false);
            a.fit(text,9,12);a.add(parent,text,72,18);
            return text;
        }
        void update(JSONObject client){
            if(client==null)client=new JSONObject();
            String address=client.optString("IP","");
            ip.setText(address.isEmpty()?"IP 未确认":address);
            mac.setText(client.optString("MAC","未知"));
            updateTotal(down,"下载",client.optLong("Down",-1));
            updateTotal(up,"上传",client.optLong("Up",-1));
        }
        void updateTotal(TextView text,String direction,long bytes){
            String value=bytes<0?"—":Formatter.formatShortFileSize(a,bytes);
            text.setText(value);
            text.setContentDescription(direction+" "+value);
        }
    }
}
