package net.droidlan;

import android.view.*;
import android.widget.*;
import java.util.*;
import java.util.function.Consumer;
import static net.droidlan.MainActivity.*;
import static net.droidlan.TunnelService.*;

/** Profile-local policy editor. The connection editor has its own draft and save actions. */
final class RoutingPanel {
    private static final String[] IDS={"home","white","black","global"};
    private static final String[] LABELS={"仅家庭网络","白名单模式","黑名单模式","全局模式"};
    private static final String[] DNS_IDS={"follow","smart","home","local","custom"};
    private static final String[] DNS_LABELS={"跟随分流模式","智能 DNS","全部使用家庭 DNS","全部使用本地 DNS","自定义 DNS"};
    private static final String[] FOLLOW={
        "家庭内网域名用家庭 DNS，其他用本地 DNS。",
        "国内域名用本地 DNS，其他用家庭 DNS。",
        "GFWList 命中和家庭内网域名用家庭 DNS，其他用本地 DNS。",
        "所有普通查询使用家庭 DHCP 下发的 DNS，失败时不转用本地 DNS。"
    };
    private static final String[] NOTES={
        "公网使用当前网络，家庭网段走 VXLAN",
        "chnroutes2 中国大陆 IP 直连，其他公网 IPv4 走 VXLAN",
        "GFWList 命中的域名走 VXLAN，其他公网流量直连",
        "全部公网 IPv4 通过家庭网关"
    };
    private final MainActivity a;
    private final Profile p;
    private final LinearLayout live,info;
    private final TextView state,detail,retry,apply,wireguard;
    private final TextView selector,dnsStatus,dnsSelect,dnsAlert,flush,flushResult;
    private final TextView subnetLabel,notice,footer,update;
    private boolean updating;

    private static int selected(Profile p){return Math.max(0,Arrays.asList(IDS).indexOf(p.routeMode));}
    static String modeName(Profile p){return LABELS[selected(p)];}
    static String dnsLabel(Profile p){
        return DNS_LABELS[Math.max(0,Arrays.asList(DNS_IDS).indexOf(p.dnsMode))];
    }
    static String activeDns(Profile p){
        if("custom".equals(p.dnsMode))return (p.customViaHome?"自定义 · 家庭出口":"自定义 · 本地出口")+"\n"+p.customDns;
        if(!"follow".equals(p.dnsMode))return dnsLabel(p);
        return "跟随分流 · "+new String[]{"内网用家庭","国内用本地","名单内用家庭","全部用家庭"}[selected(p)];
    }
    static String ipv6Status(){
        String guard="limited".equals(ipv6)?"限制应用公网直连":"open".equals(ipv6)?"未限制公网直连":"限制状态待确认";
        return guard+"\n"+("1".equals(dns6)?"普通 DNS 已接管":"blocked".equals(dns6)?"普通 DNS 已阻止":"DNS 状态待确认");
    }
    private String dnsNote(int i){
        switch(i){
            case 0:return FOLLOW[selected(p)];
            case 1:return "解析前按域名判断。国内用本地 DNS，国外、未知和家庭内网域名用家庭 DNS。";
            case 2:return "通过 VXLAN 查询家庭 DHCP 下发的 DNS。失败时不转用本地 DNS。";
            case 3:return "通过当前 Wi-Fi 或移动网络查询，包括家庭内网域名。";
            default:return "指定一个 DNS 地址，并选择本地或家庭出口。";
        }
    }
    static String compactSummary(Profile p){
        String mode=new String[]{"公网直连","大陆 IP 直连","GFWList 走隧道","公网走隧道"}[selected(p)];
        List<String> flags=discovery(p);
        if(p.allLan)flags.add(0,"全部 LAN");
        return mode+" · "+(flags.isEmpty()?"本地发现":String.join("、",flags)+" 走隧道");
    }
    private static List<String> discovery(Profile p){
        List<String> names=new ArrayList<>();
        if(p.mdns)names.add("mDNS");if(p.ssdp)names.add("SSDP");
        if(p.broadcast)names.add("广播");if(p.multicast)names.add("其他多播");
        return names;
    }
    RoutingPanel(MainActivity a,Profile p,LinearLayout body,boolean wide){
        this.a=a;this.p=p;
        LinearLayout left=body,right=body;
        if(wide){
            LinearLayout pair=a.row();pair.setGravity(Gravity.TOP);
            left=a.column();right=a.column();a.grow(pair,left);a.gap(pair,16);a.grow(pair,right);a.block(body,pair);
        }
        live=a.column();
        info=a.column();LinearLayout top=a.row();
        a.pad(info,13,12);
        state=a.text("",14,a.ui.action,true);a.grow(top,state);a.gap(top,6);
        apply=a.text("应用",14,a.ui.action,true);a.pad(apply,6,9);a.click(apply,()->{
            if(transportChanged(a,p)||!applyError.isEmpty())a.confirmApply();
            else choose();
        });top.addView(apply);
        a.block(info,top);
        detail=a.text("",12,a.ui.sub,false);detail.setLineSpacing(a.dp(2),1.08f);a.block(info,detail);
        retry=a.button("重新应用",a.ui.surface,a.ui.action,()->a.service(RELOAD));
        LinearLayout.LayoutParams action=a.lp(FULL,AUTO,0);action.topMargin=a.dp(10);info.addView(retry,action);
        a.block(live,info);a.gap(live,a.gapSize());a.block(left,live);
        a.homePanel=new HomePanel(a,p,left);
        LinearLayout fixed=card(left,"固定路由","");
        LinearLayout routes=a.column();routes.setBackground(a.bg(a.ui.tint,13,0));
        a.pad(routes,a.sw<370?8:12,12);
        subnetLabel=locked(routes,"DHCP 网段","");
        a.gap(routes,11);wireguard=locked(routes,"WireGuard 网段",RouteRules.network(p,a));a.block(fixed,routes);
        a.gap(fixed,8);
        toggle(fixed,"代理全部 LAN","其他私有网段也通过家庭网关。",p.allLan,v->p.allLan=v);
        LinearLayout modes=a.panel(),header=a.row();
        a.grow(header,a.text("公网分流",a.sectionTitle(),a.ui.ink,true));
        selector=a.button(modeName(p),a.ui.neutral,a.ui.surface,this::choose);
        selector.setBackground(a.bg(a.ui.surface,12,a.ui.stroke));
        a.glyph(selector,"expand",a.ui.sub,15,true);a.pad(selector,11,6);
        selector.setContentDescription("选择公网分流模式");header.addView(selector);
        a.block(modes,header);a.gap(modes,7);
        notice=a.text("",13,a.ui.sub,false);notice.setLineSpacing(a.dp(2),1.1f);a.block(modes,notice);
        a.block(left,modes);a.gap(left,a.gapSize());
        LinearLayout dns=card(left,"DNS 策略","");
        dnsSelect=a.button("",a.ui.neutral,a.ui.surface,this::chooseDns);
        dnsSelect.setBackground(a.bg(a.ui.surface,12,a.ui.stroke));
        dnsSelect.setContentDescription("选择 DNS 策略");a.glyph(dnsSelect,"expand",a.ui.sub,15,true);
        a.block(dns,dnsSelect);a.gap(dns,9);
        dnsStatus=a.text("",13,a.ui.sub,false);dnsStatus.setLineSpacing(a.dp(2),1.1f);a.block(dns,dnsStatus);
        a.gap(dns,8);dnsAlert=a.text("",12,a.ui.sub,false);dnsAlert.setLineSpacing(a.dp(2),1.12f);a.block(dns,dnsAlert);
        a.gap(dns,12);flush=a.button("刷新 DNS 缓存",a.ui.action,a.ui.soft,this::flush);
        a.block(dns,flush);a.gap(dns,6);flushResult=a.text("",12,a.ui.sub,false);a.block(dns,flushResult);
        LinearLayout discovery=card(right,"局域网发现","选择通过隧道发送的发现流量。");
        toggle(discovery,"mDNS","",p.mdns,v->p.mdns=v);a.line(discovery);
        toggle(discovery,"SSDP","",p.ssdp,v->p.ssdp=v);a.line(discovery);
        toggle(discovery,"广播","",p.broadcast,v->p.broadcast=v);a.line(discovery);
        toggle(discovery,"其他多播","",p.multicast,v->p.multicast=v);
        LinearLayout rules=card(right,"公共规则","内置 chnroutes2 和 GFWList。更新后自动应用当前模式的规则。");
        footer=a.text("",13,a.ui.sub,false);a.block(rules,footer);a.gap(rules,12);
        update=a.button("更新规则",a.ui.action,a.ui.soft,this::updateRules);a.block(rules,update);
        refresh();
    }
    private LinearLayout card(LinearLayout section,String title,String note){
        LinearLayout box=a.panel();a.block(section,box);a.gap(section,a.gapSize());
        a.block(box,a.text(title,a.sectionTitle(),a.ui.ink,true));
        if(!note.isEmpty()){a.gap(box,6);a.block(box,a.text(note,13,a.ui.sub,false));}
        a.gap(box,note.isEmpty()?13:6);return box;
    }
    private TextView locked(LinearLayout box,String title,String value){
        LinearLayout row=a.row();
        a.add(row,a.icon("wg",a.ui.sub),15,15);a.gap(row,5);
        int font=a.sw<370?12:13;
        TextView name=a.text(title,font,a.ui.sub,false);a.fit(name,10,font);
        row.addView(name,a.lp(0,19,1));
        TextView label=a.text(value,font,a.ui.sub,true);label.setGravity(Gravity.END|Gravity.CENTER_VERTICAL);
        a.fit(label,10,font);row.addView(label,a.lp(0,19,1.18f));a.block(box,row);return label;
    }
    private LinearLayout desc(String title,String note){
        LinearLayout d=a.column();a.block(d,a.text(title,15,a.ui.ink,true));
        if(!note.isEmpty()){
            a.gap(d,4);
            TextView message=a.text(note,12,a.ui.sub,false);
            message.setLineSpacing(a.dp(2),1.1f);a.block(d,message);
        }
        return d;
    }
    private void choose(){
        Sheet sheet=a.sheet("公网分流");
        sheet.paragraph("仅处理 IPv4，WireGuard 公网入口始终直连。选择后自动保存，已连接时立即应用。");a.gap(sheet.body,12);
        for(int i=0;i<IDS.length;i++){
            final int n=i;
            boolean selected=i==selected(p);
            LinearLayout row=a.row();a.pad(row,12,13);
            row.setBackground(a.bg(selected?a.ui.soft:a.ui.surface,14,selected?0:a.ui.stroke));
            row.setSelected(selected);
            a.grow(row,desc(LABELS[i],NOTES[i]));
            if(selected){a.gap(row,9);a.add(row,a.icon("check",a.ui.action),22,22);}
            a.click(row,()->{
                sheet.dialog.dismiss();
                if(p.routeMode.equals(IDS[n]))return;
                p.routeMode=IDS[n];persist();
            });
            a.block(sheet.body,row);a.gap(sheet.body,9);
        }
        sheet.show();
    }
    private void chooseDns(){
        Sheet sheet=a.sheet("DNS 策略");
        sheet.paragraph("仅指定普通 DNS 查询的出口。公网分流模式独立生效。");a.gap(sheet.body,12);
        for(int i=0;i<DNS_IDS.length;i++){
            String id=DNS_IDS[i];
            boolean selected=p.dnsMode.equals(id);
            LinearLayout row=a.row();a.pad(row,12,12);
            row.setBackground(a.bg(selected?a.ui.soft:a.ui.surface,14,selected?0:a.ui.stroke));
            row.setSelected(selected);
            a.grow(row,desc(DNS_LABELS[i],dnsNote(i)));
            if(selected){a.gap(row,9);a.add(row,a.icon("check",a.ui.action),22,22);}
            a.click(row,()->{
                sheet.dialog.dismiss();
                if("custom".equals(id)){customDns();return;}
                if(!selected){p.dnsMode=id;persist();}
            });
            a.block(sheet.body,row);a.gap(sheet.body,9);
        }
        sheet.show();
    }
    private void customDns(){
        Sheet sheet=a.sheet("自定义 DNS");
        sheet.paragraph("填写一个 IP 地址，使用 UDP 或 TCP 53 端口。家庭出口仅支持 IPv4。");
        a.gap(sheet.body,14);
        EditText ip=new EditText(a);
        ip.setContentDescription("自定义 DNS 地址");
        ip.setSingleLine();ip.setInputType(android.text.InputType.TYPE_CLASS_TEXT|android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        ip.setTextColor(a.ui.ink);ip.setHintTextColor(a.ui.sub);ip.setHint("IPv4 或 IPv6 地址");ip.setText(p.customDns);
        ip.setTextSize(15);ip.setBackground(a.bg(a.ui.bg,12,a.ui.stroke));a.pad(ip,12,11);a.block(sheet.body,ip);
        a.gap(sheet.body,12);
        LinearLayout row=a.row();Switch via=a.switchControl();via.setChecked(p.customViaHome);
        via.setContentDescription("通过家庭网络查询");
        a.grow(row,desc("通过家庭网络查询","关闭时通过当前 Wi-Fi 或移动网络查询。"));
        a.gap(row,10);row.addView(via);a.click(row,via::toggle);a.block(sheet.body,row);
        a.gap(sheet.body,16);
        a.block(sheet.body,a.button("保存并应用",a.ui.surface,a.ui.action,()->{
            String address=ip.getText().toString().trim();
            if(!Profile.dnsAddress(address,via.isChecked())){
                ip.requestFocus();ip.setError(via.isChecked()?"家庭出口需要 IPv4 地址":"请输入有效的 IP 地址");return;
            }
            p.dnsMode="custom";p.customDns=address;p.customViaHome=via.isChecked();
            sheet.dialog.dismiss();persist();
        }));
        sheet.show();
    }
    private void flush(){
        if(!address.isEmpty())a.service(FLUSH);
        else ResolverFlush.request(a,"Droid LAN 当前没有隧道缓存");
    }
    private void toggle(LinearLayout panel,String title,String note,boolean enabled,Consumer<Boolean> setter){
        LinearLayout row=a.row();a.pad(row,0,5);a.grow(row,desc(title,note));a.gap(row,8);
        Switch sw=a.switchControl();sw.setContentDescription(title);sw.setChecked(enabled);row.addView(sw);
        sw.setOnCheckedChangeListener((b,on)->{setter.accept(on);persist();});
        a.click(row,sw::toggle);a.block(panel,row);
    }
    private void persist(){
        if(!p.id.equals(Profile.selected(a))){a.reloadProfile();return;}
        try{
            p.save();
            if(busy&&!checking&&!waiting)a.service(APPLY);
            refresh();
        }catch(IllegalStateException e){a.toast("无法保存分流设置");a.reloadProfile();}
    }
    void refresh(){
        String prior=p.prefs.getString("lastSubnet","");
        subnetLabel.setText(!subnet.isEmpty()?subnet:prior.isEmpty()?"连接后获取":"上次 "+prior);
        wireguard.setText(activeWG.isEmpty()?RouteRules.network(p,a):activeWG);
        selector.setText(modeName(p));
        notice.setText((applyError.isEmpty()?"":"分流未确认，查看页首详情。")+NOTES[selected(p)]+"。"+
                ("global".equals(p.routeMode)?"隧道仅支持 IPv4，全局模式会限制应用公网 IPv6 直连。":""));
        dnsSelect.setText(dnsLabel(p));
        int dnsIndex=Math.max(0,Arrays.asList(DNS_IDS).indexOf(p.dnsMode));
        String note="custom".equals(p.dnsMode)?activeDns(p):dnsNote(dnsIndex);
        if(!address.isEmpty())note+="\n当前生效 · "+(policyUnknown?"待确认":activeDns(effective(p)));
        dnsStatus.setText(note);
        String privacy=RouteRules.privateDns(a);
        dnsAlert.setText((dnsWarning.isEmpty()?"":dnsWarning+"\n")+privacy+" 应用自带的加密 DNS 也可能绕过普通 53 端口。");
        dnsAlert.setTextColor(!dnsWarning.isEmpty()||privacy.contains("已启用")?a.ui.caution:a.ui.sub);
        boolean canFlush=!ResolverFlush.pending&&!applying&&!restarting&&!policyUnknown&&applyError.isEmpty()&&(!busy||!address.isEmpty()||waiting);
        flush.setEnabled(canFlush);flush.setAlpha(canFlush?1f:.55f);
        flushResult.setText((ResolverFlush.result.isEmpty()?"尝试刷新 Droid LAN 和 Android 当前网络的 DNS 缓存。":ResolverFlush.result)
                +" 无法保证清除 Chrome 等应用的内部缓存。");
        live.setVisibility(busy&&!checking?View.VISIBLE:View.GONE);
        if(busy&&!checking){
            Profile current=effective(p);
            boolean pending=transportChanged(a,p),failed=!applyError.isEmpty();
            boolean changed=!current.samePolicy(p);
            boolean reconnectOnly=policyUnknown;
            state.setText(waiting?"已保存 · 恢复连接时应用":restarting?"正在重新连接…":
                    applying?"正在应用分流…":policyUnknown?"分流状态待确认":failed?"分流未应用":address.isEmpty()?"正在连接…":
                    changed?"分流待应用":"已生效 · "+modeName(current));
            String message=restarting?"等待旧连接清理完毕。":waiting?"可以继续修改分流和隧道参数。":failed?applyError:
                    applying||changed?"已选择"+modeName(p)+" · "+dnsLabel(p):"更改分流后自动应用，无需重连。";
            if(!restarting&&(changed||applying||failed)&&!address.isEmpty()&&!reconnectOnly)
                message+="。当前使用"+modeName(current)+" · "+dnsLabel(current)+"。";
            if(pending&&!restarting)message+=" 隧道参数已保存，需重连。";
            detail.setText(message);
            state.setTextColor(failed?a.ui.caution:a.ui.action);
            info.setBackground(a.bg(failed?a.ui.amber:a.ui.soft,15,0));
            apply.setText(failed?"应用并重连":pending?"应用":"切换");
            apply.setVisibility(restarting?View.GONE:View.VISIBLE);
            retry.setVisibility(!waiting&&!restarting&&!applying&&!reconnectOnly&&(failed||changed)?View.VISIBLE:View.GONE);
        }
        update.setEnabled(!updating);update.setText(updating?"正在更新…":"更新规则");
        footer.setText(RouteRules.status(a));
    }
    private void updateRules(){
        if(updating)return;
        updating=true;refresh();
        new Thread(()->{
            RouteRules.Update result=RouteRules.update(a.getApplicationContext());
            a.runOnUiThread(()->{
                updating=false;
                if(busy&&!checking&&!waiting&&!result.changed.isEmpty())
                    a.startService(new android.content.Intent(a,TunnelService.class).setAction(RULES_CHANGED)
                            .putStringArrayListExtra("modes",result.changed));
                if(!a.isDestroyed()){a.toast(result.message());refresh();}
            });
        },"routing-update").start();
    }
}
