package net.droidlan;

import android.graphics.Typeface;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.widget.*;
import java.util.ArrayList;
import java.util.Arrays;
import static net.droidlan.MainActivity.*;
import static net.droidlan.TunnelService.*;

/** Surge 02 unified layer screen: segmented switch between WireGuard and VXLAN + DHCP. */
final class LayerPanel {
    private final MainActivity a;
    private final LinearLayout body;
    private final Profile p;
    private final HomeWatch watch;
    private final Palette ui;
    private final boolean wg;
    private String rendered;
    private LeaseInfo displayed;

    LayerPanel(MainActivity a,LinearLayout body,Profile p,HomeWatch watch,boolean wg){
        this.a=a;this.body=body;this.p=p;this.watch=watch;this.wg=wg;ui=a.ui;
    }

    private void kvRow(LinearLayout card,boolean divider,String label,String value){
        if(divider)a.insetLine(card,14);
        LinearLayout row=a.row();a.pad(row,14,10);
        a.add(row,a.text(label,13,ui.sub,false),88,AUTO);
        TextView v=a.text(value.isEmpty()?"未配置":value,13,ui.ink,true);
        v.setTypeface(Typeface.MONOSPACE);
        v.setGravity(Gravity.END);v.setTextIsSelectable(true);
        a.grow(row,v);a.block(card,row);
    }

    private void footNote(String value){
        TextView t=a.text(value,12,ui.muted,false);
        t.setLineSpacing(a.dp(2),1.05f);
        a.pad(t,4,6);a.block(body,t);
    }

    void refresh(){
        boolean full=!address.isEmpty(),only=wgOnly(),pending=transportChanged(a,p);
        String k=phase+"|"+fault+"|"+address+"|"+busy+"|"+waiting+"|"+wgReady+"|"+changingLayer+
                "|"+restarting+"|"+watch.state+"|"+watch.dnsScope+"|"+p.keepWG+"|"+p.wgRoutes+"|"+pending+"|"+dnsWarning+"|"+ipv6+"|"+bridging();
        if(k.equals(rendered)&&lease==displayed)return;
        rendered=k;displayed=lease;body.removeAllViews();

        // Top Surge 2-way Segmented Layer Switcher + Edit shortcut
        LinearLayout topRow=a.row();
        LinearLayout seg=a.row();seg.setBackground(a.bg(ui.surface2,10,0));a.pad(seg,3,3);
        TextView wgSeg=a.text("WireGuard",13,wg?ui.ink:ui.sub,true);
        wgSeg.setGravity(Gravity.CENTER);wgSeg.setMinHeight(a.dp(30));
        if(wg)wgSeg.setBackground(a.bg(ui.surface,8,0));
        a.click(wgSeg,()->a.navigate(WG_PAGE));

        TextView vxSeg=a.text("VXLAN + DHCP",13,wg?ui.sub:ui.ink,true);
        vxSeg.setGravity(Gravity.CENTER);vxSeg.setMinHeight(a.dp(30));
        if(!wg)vxSeg.setBackground(a.bg(ui.surface,8,0));
        a.click(vxSeg,()->a.navigate(VX_PAGE));

        a.grow(seg,wgSeg);a.gap(seg,3);a.grow(seg,vxSeg);
        a.grow(topRow,seg);a.gap(topRow,8);
        TextView edit=a.text("编辑配置",13,ui.action,true);a.pad(edit,4,6);
        a.click(edit,a::openConnection);
        topRow.addView(edit);
        a.block(body,topRow);a.gap(body,10);

        if(busy&&pending&&!checking&&!changingLayer&&!restarting&&!waiting&&!sharedIsolated){
            LinearLayout banner=a.row();banner.setBackground(a.bg(ui.amber,10,0));a.pad(banner,11,9);
            a.grow(banner,a.text("已保存配置修改，应用并重连后生效。",12,ui.caution,true));
            a.gap(banner,8);
            TextView apply=a.text("应用并重连",12,ui.caution,true);
            apply.setBackground(a.bg(ui.surface,7,0));a.pad(apply,9,5);
            a.click(apply,a::confirmApply);banner.addView(apply);
            a.block(body,banner);a.gap(body,10);
        }

        // Surge Master Status Card for this layer
        boolean on=wg?wgReady:full;
        String warning=HomeWatch.warning(watch.state);
        boolean blocked=!busy&&(a.atHome()||!warning.isEmpty());
        boolean locked=checking||changingLayer||restarting;
        String state=sharedIsolated?"热点已隔离":waiting?"等待恢复":on?"已连接":busy&&!only&&!full?"连接中":"未连接";
        String eyebrow=blocked?(a.atHome()?"已在家庭网络":warning):waiting||locked||busy&&!only&&!full?phase:
                wg?(full?"WireGuard · 已承载 VXLAN":only?(p.keepWG?"仅 WireGuard · 后台保持":"仅 WireGuard"):"外层加密隧道"):
                full?"VXLAN + DHCP · dltap0":only?"WireGuard 已就绪 · 可复用":"未连接 · 将同时连接 WireGuard";
        String detail=wg?(effective(p).validWG()?effective(p).v[3]+" → "+effective(p).v[4]:"请先配置 WireGuard"):
                full?address:"连接后通过家庭 DHCP 接管 IPv4";

        LinearLayout card=a.panel();
        LinearLayout top=a.row();
        LinearLayout info=a.column();
        LinearLayout cap=a.row();
        int dotColor=on?(wg&&only?ui.teal:ui.active):waiting?ui.teal:ui.muted;
        View dot=new View(a);dot.setBackground(a.bg(dotColor,4,0));
        a.add(cap,dot,8,8);a.gap(cap,6);
        TextView ey=a.text(eyebrow,12,ui.sub,true);a.fit(ey,10,12);
        a.grow(cap,ey);a.block(info,cap);a.gap(info,3);
        a.block(info,a.text(state,19,ui.ink,true));a.gap(info,2);
        TextView sub=a.text(detail,12,ui.sub,false);sub.setTypeface(Typeface.MONOSPACE);
        a.block(info,sub);
        a.grow(top,info);a.gap(top,10);

        boolean cancel=busy&&!checking&&!restarting&&(waiting||!wgReady||changingLayer&&!full);
        int btnFg=cancel||on?ui.negative:ui.surface;
        int btnBg=cancel||on?ui.negativeBg:ui.action;
        TextView power=a.pillButton(sharedIsolated?"结束隔离":cancel?"取消":on?"断开":"连接",btnFg,btnBg,()->{
            if(sharedIsolated)a.confirmDisconnect();
            else if(cancel)a.service(STOP);
            else if(wg)a.toggleWg();
            else if(!busy)a.requestStart();
            else a.toggleVx();
        });
        power.setEnabled(cancel||!blocked&&!locked&&(wg||!bridging())&&(!busy||only||full));
        power.setAlpha(power.isEnabled()?1f:.42f);
        top.addView(power);
        a.block(card,top);

        if(!fault.isEmpty()&&!waiting){
            a.gap(card,9);
            TextView err=a.text(fault,12,ui.negative,true);
            err.setBackground(a.bg(ui.negativeBg,8,0));a.pad(err,10,7);a.block(card,err);
        }
        if(!wg&&bridging()){
            a.gap(card,9);
            TextView lock=a.text("热点正在使用完整隧道，请先停止桥接。",12,ui.caution,true);
            lock.setBackground(a.bg(ui.amber,8,0));a.pad(lock,10,7);a.block(card,lock);
        }
        a.block(body,card);

        if(wg)wireguard(full,only);else vxlan(full);
    }

    private void wireguard(boolean full,boolean only){
        a.sectionHeader(body,"连接保持",null,null);
        LinearLayout keepCard=a.groupCard();
        LinearLayout row=a.row();a.pad(row,14,10);
        LinearLayout txt=a.column();
        a.block(txt,a.text("后台保持在线",14,ui.ink,true));a.gap(txt,2);
        a.block(txt,a.text("单独连接 WG 时，意外断线后自动重试",12,ui.sub,false));
        a.grow(row,txt);a.gap(row,8);
        Switch toggle=a.switchControl();toggle.setContentDescription("后台保持 WireGuard 在线");
        toggle.setChecked(p.keepWG);row.addView(toggle);
        a.block(keepCard,row);
        toggle.setOnClickListener(v->{
            if(!p.saveWGOptions(toggle.isChecked(),p.wgRoutes)){
                toggle.setChecked(p.keepWG);a.toast("未能保存后台设置");return;
            }
            if(wgOnly()||recoveringWG)a.service(KEEP_CHANGED);
            refresh();
        });
        a.click(keepCard,toggle::performClick);
        a.block(body,keepCard);
        footNote("手动断开、取消恢复或关闭此开关会停止自动重试。");

        a.sectionHeader(body,"隧道参数",wgReady?"已握手":"未握手",null);
        LinearLayout params=a.groupCard();
        Profile running=effective(p);
        kvRow(params,false,"本机地址",running.v[3]);
        kvRow(params,true,"对端地址",running.v[4]);
        kvRow(params,true,"公网入口",running.v[0].isEmpty()?"":running.v[0]+":"+running.v[2]);
        a.block(body,params);

        ArrayList<String> list=new ArrayList<>();
        if(!p.wgRoutes.isEmpty())list.addAll(Arrays.asList(p.wgRoutes.split(",")));
        a.sectionHeader(body,"通过 WG 访问的网段",list.size()+" / 64",null);
        LinearLayout box=a.groupCard();
        for(int i=0;i<list.size();i++){
            if(i>0)a.insetLine(box,14);
            int at=i;String cidr=list.get(i);
            LinearLayout item=a.row();a.pad(item,14,9);
            TextView value=a.text(cidr,14,ui.ink,true);
            value.setTypeface(Typeface.MONOSPACE);
            value.setContentDescription("编辑 "+cidr);a.grow(item,value);
            a.click(item,()->edit(list,at));
            TextView remove=a.text("移除",12,ui.negative,true);
            remove.setBackground(a.bg(ui.negativeBg,7,0));a.pad(remove,9,5);
            remove.setContentDescription("移除 "+cidr);
            a.click(remove,()->a.confirm("移除网段？",cidr,"取消","移除",()->{list.remove(at);save(list);}));
            item.addView(remove);a.block(box,item);
        }
        if(!list.isEmpty())a.line(box);
        TextView addBtn=a.text("＋ 添加 IP 网段",14,ui.action,true);
        addBtn.setGravity(Gravity.CENTER);a.pad(addBtn,14,12);
        a.click(addBtn,()->edit(list,-1));
        a.block(box,addBtn);
        a.block(body,box);
        footNote(full?"完整连接期间暂停。断开 VXLAN 后自动恢复最新列表。":
                only&&!running.wgRoutes.equals(p.wgRoutes)?"已保存，应用并重连后生效。":
                "仅单独连接 WG 时生效，其他流量和 DNS 沿用当前网络。对端需允许转发并具备回程路由。");
    }

    private void edit(ArrayList<String> list,int at){
        Sheet form=a.sheet(at<0?"添加 IP 网段":"编辑 IP 网段");
        form.paragraph("例如 10.60.0.0/16 或 192.168.88.5。单个地址自动使用 /32。");
        EditText input=new EditText(a);input.setHint("IPv4 地址或 CIDR");input.setSingleLine();
        input.setInputType(InputType.TYPE_CLASS_TEXT|InputType.TYPE_TEXT_VARIATION_URI);
        input.setTextColor(ui.ink);input.setHintTextColor(ui.muted);
        input.setBackground(a.bg(ui.bg,9,ui.stroke));a.pad(input,11,9);
        if(at>=0)input.setText(list.get(at));
        a.gap(form.body,10);a.add(form.body,input,FULL,44);
        TextView error=a.text("",12,ui.negative,false);error.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        a.gap(form.body,6);a.block(form.body,error);
        Runnable submit=()->{
            String raw=input.getText().toString().trim();
            if(raw.isEmpty()||raw.contains(",")){error.setText("请填写一个地址或网段");return;}
            ArrayList<String> copy=new ArrayList<>(list);
            if(at<0)copy.add(raw);else copy.set(at,raw);
            try{save(copy);form.dialog.dismiss();}
            catch(IllegalArgumentException invalid){error.setText(invalid.getMessage());}
        };
        a.gap(form.body,10);a.block(form.body,a.button("保存网段",ui.surface,ui.action,submit));
        form.show();
    }

    private void save(ArrayList<String> list){
        if(!p.saveWGOptions(p.keepWG,String.join(",",list))){rendered=null;a.toast("保存网段失败");}
        refresh();
    }

    private void vxlan(boolean full){
        a.sectionHeader(body,"下层依赖",null,null);
        LinearLayout depCard=a.groupCard();
        LinearLayout dep=a.row();a.pad(dep,14,11);
        a.add(dep,a.iconBadge("wg-layer",ui.teal),28,28);a.gap(dep,11);
        LinearLayout depInfo=a.column();
        a.block(depInfo,a.text("WireGuard 外层链路",14,ui.ink,true));a.gap(depInfo,2);
        TextView depSub=a.text(wgReady?effective(p).v[3]+" → "+effective(p).v[4]:"未连接 · 查看 WG 设置",12,ui.sub,false);
        depSub.setTypeface(Typeface.MONOSPACE);a.block(depInfo,depSub);
        a.grow(dep,depInfo);a.gap(dep,6);
        dep.addView(a.badge(wgReady?"已握手":"未连接",wgReady?ui.teal:ui.sub,wgReady?ui.tealBg:ui.tint));
        a.gap(dep,5);a.add(dep,a.icon("right",ui.muted),12,12);
        a.click(dep,()->a.navigate(WG_PAGE));
        a.block(depCard,dep);a.block(body,depCard);

        a.sectionHeader(body,"VXLAN 参数",full?"转发中":"待连接",null);
        LinearLayout params=a.groupCard();
        Profile running=full?effective(p):p;
        kvRow(params,false,"VNI",running.v[5]);
        kvRow(params,true,"UDP 端口",running.v[6]);
        kvRow(params,true,"TAP MTU",running.v[7]);
        a.block(body,params);

        a.sectionHeader(body,"DHCP 租约",full?"已获取":"未获取",null);
        LinearLayout details=a.groupCard();
        if(full){
            LeaseInfo info=lease;
            kvRow(details,false,"家庭 IP",info.address);
            kvRow(details,true,"子网掩码",info.mask);
            kvRow(details,true,"默认网关",info.gateway);
            kvRow(details,true,"DHCP DNS",info.dns);
            kvRow(details,true,"公网 IPv6","limited".equals(ipv6)?"已限制直连":"待确认");
            if(!dnsWarning.isEmpty()){
                a.insetLine(details,14);
                TextView w=a.text(dnsWarning,12,ui.caution,true);a.pad(w,14,9);a.block(details,w);
            }
            if(!"-".equals(watch.dnsScope)){
                a.insetLine(details,14);
                LinearLayout ll=a.row();a.pad(ll,14,11);
                a.grow(ll,a.text("链路本地 DNS · 查看日志",13,ui.action,true));
                a.add(ll,a.icon("right",ui.action),12,12);
                a.click(ll,()->a.navigate(2));
                a.block(details,ll);
            }
        }else{
            TextView empty=a.text("获取租约后显示家庭 IP、子网掩码、网关和 DNS。",13,ui.sub,false);
            a.pad(empty,14,13);a.block(details,empty);
        }
        a.block(body,details);
        footNote("完整连接时全部 IPv4 使用家庭网络，暂停 WG 指定网段。单独断开 VXLAN 会保留 WG 并恢复指定网段。");
    }
}
