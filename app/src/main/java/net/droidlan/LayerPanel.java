package net.droidlan;

import android.graphics.*;
import android.graphics.drawable.GradientDrawable;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.widget.*;
import java.util.ArrayList;
import java.util.Arrays;
import static net.droidlan.MainActivity.*;
import static net.droidlan.TunnelService.*;

/** Each layer has its own controls, but both observe the same foreground session. */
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
    private LinearLayout panel(){
        a.gap(body,a.gapSize());LinearLayout box=a.panel();
        if(a.tablet)a.pad(box,a.cardPad,20);
        a.block(body,box);return box;
    }
    private void title(LinearLayout box,String name,String tag,boolean on){
        LinearLayout row=a.row();a.grow(row,a.text(name,a.sectionTitle(),ui.ink,true));
        TextView state=a.text(tag,12,on?ui.positive:ui.sub,true);
        state.setBackground(a.bg(on?ui.mint:ui.tint,12,0));a.pad(state,9,5);
        a.gap(row,5);row.addView(state);a.block(box,row);
    }
    private void note(LinearLayout box,String value){
        a.gap(box,8);TextView t=a.text(value,13,ui.sub,false);t.setLineSpacing(a.dp(2),1);
        a.block(box,t);
    }
    private void field(LinearLayout box,String label,String value){
        a.gap(box,a.tablet?16:11);LinearLayout row=a.row();
        a.add(row,a.text(label,14,ui.sub,false),a.sw<370?70:90,AUTO);
        TextView v=a.text(value.isEmpty()?"未配置":value,14,ui.ink,true);
        if(label.equals("公网入口")&&value.length()<25)a.fit(v,10,14);
        v.setGravity(Gravity.END);v.setTextIsSelectable(true);
        a.grow(row,v);a.block(box,row);
    }
    private void link(boolean toWG,String detail){
        LinearLayout row=a.row();a.add(row,a.icon(toWG?"wg-layer":"vx",toWG?ui.positive:ui.action),24,24);a.gap(row,12);
        LinearLayout info=a.column();a.block(info,a.text(toWG?"WireGuard":"VXLAN + DHCP",16,ui.ink,true));
        a.gap(info,3);a.block(info,a.text(detail,13,ui.sub,false));a.grow(row,info);
        a.add(row,a.icon("right",ui.sub),20,20);LinearLayout box=panel();a.block(box,row);
        a.click(box,()->a.navigate(toWG?WG_PAGE:VX_PAGE));
    }
    private LinearLayout banner(boolean on){
        LinearLayout card=new LinearLayout(a){
            final Paint stroke=new Paint(Paint.ANTI_ALIAS_FLAG);
            final Path wave=new Path();
            @Override protected void onDraw(Canvas canvas){
                super.onDraw(canvas);
                int save=canvas.save();
                float scale=getHeight()/120f;
                canvas.translate(getWidth()-278*scale,0);
                canvas.scale(scale,scale);
                canvas.clipRect(0,0,278,120);
                stroke.setStyle(Paint.Style.STROKE);stroke.setStrokeWidth(1.1f);
                stroke.setColor(a.small?0x25b4eaff:0x41b4eaff);
                for(int n=0;n<10;n++){
                    wave.reset();wave.moveTo(-30+7*n,126);
                    wave.quadTo(94,13+8*n,156,55+4*n);
                    wave.quadTo(218,97,291,-25+8*n);
                    canvas.drawPath(wave,stroke);
                }
                canvas.restoreToCount(save);
            }
        };
        int[] stops=!on?new int[]{0xff3c5679,0xff22395c}:wg?
                new int[]{0xff217675,0xff164368}:new int[]{0xff353eab,0xff192e72};
        GradientDrawable bg=new GradientDrawable(GradientDrawable.Orientation.TL_BR,stops);
        bg.setCornerRadius(a.dp(22));card.setBackground(bg);card.setClipToOutline(true);card.setWillNotDraw(false);
        card.setOrientation(LinearLayout.VERTICAL);card.setGravity(Gravity.CENTER_VERTICAL);
        card.setMinimumHeight(a.dp(a.tablet?128:a.sh<790?86:104));a.pad(card,a.cardPad,15);
        a.gap(body,a.gapSize());a.block(body,card);return card;
    }
    void refresh(){
        boolean full=!address.isEmpty(),only=wgOnly(),pending=transportChanged(a,p);
        String k=phase+"|"+fault+"|"+address+"|"+busy+"|"+waiting+"|"+wgReady+"|"+changingLayer+
                "|"+restarting+"|"+watch.state+"|"+watch.dnsScope+"|"+p.keepWG+"|"+p.wgRoutes+"|"+pending+"|"+dnsWarning+"|"+ipv6+"|"+bridging();
        if(k.equals(rendered)&&lease==displayed)return;
        rendered=k;displayed=lease;body.removeAllViews();
        LinearLayout head=a.row();
        TextView heading=a.text(wg?"WireGuard":"VXLAN + DHCP",a.tablet?26:22,ui.ink,true);
        a.fit(heading,14,a.tablet?26:22);a.grow(head,heading);
        TextView edit=a.button("编辑配置",ui.action,ui.bg,a::openConnection);
        if(a.small)a.pad(edit,4,6);head.addView(edit);a.block(body,head);

        boolean on=wg?wgReady:full;
        String warning=HomeWatch.warning(watch.state);
        boolean blocked=!busy&&(a.atHome()||!warning.isEmpty());
        boolean locked=checking||changingLayer||restarting;
        String state=waiting?"等待恢复":on?"已连接":busy&&!only&&!full?"连接中":"未连接";
        String detail=blocked?(a.atHome()?"已在家庭网络":warning):waiting||locked||busy&&!only&&!full?phase:
                wg?(full?"已承载 VXLAN":only?"仅 WireGuard · "+effective(p).v[3]:"先建立加密隧道"):
                full?address:only?"WireGuard 已就绪":"将同时连接 WireGuard";
        LinearLayout banner=banner(on);
        LinearLayout row=a.row();
        if(a.widthAvailable()>=300){
            int size=a.tablet?62:44;
            Artwork emblem=a.icon(wg?"wg-layer":"vx",0xfff3feff);
            FrameLayout tile=new FrameLayout(a);tile.setBackground(a.bg(0x15ffffff,a.tablet?20:15,0x45ffffff));
            int glyph=a.dp(a.tablet?34:26);
            tile.addView(emblem,new FrameLayout.LayoutParams(glyph,glyph,Gravity.CENTER));
            a.add(row,tile,size,size);a.gap(row,a.tablet?18:11);
        }
        LinearLayout status=a.column(),headline=a.row();
        View dot=new View(a);dot.setBackground(a.bg(on?0xff66f3c4:0xffb8cadf,4,0));
        a.add(headline,dot,7,7);a.gap(headline,9);
        a.grow(headline,a.text(state,a.tablet?23:17,Color.WHITE,true));a.block(status,headline);
        a.gap(status,5);a.block(status,a.text(detail,a.tablet?15:13,0xffedf7ff,false));a.grow(row,status);a.gap(row,8);
        boolean cancel=busy&&!checking&&!restarting&&(waiting||!wgReady||changingLayer&&!full);
        TextView power=a.button(cancel?"取消":on?"断开":"连接",wg?0xff155661:0xff203881,0xfff5f9ff,()->{
            if(cancel)a.service(STOP);
            else if(wg)a.toggleWg();
            else if(!busy)a.requestStart();
            else a.toggleVx();
        });
        if(a.tablet)a.pad(power,22,14);
        power.setEnabled(cancel||!blocked&&!locked&&(wg||!bridging())&&(!busy||only||full));
        power.setAlpha(power.isEnabled()?1:.45f);row.addView(power);a.block(banner,row);
        if(!fault.isEmpty()&&!waiting){a.gap(banner,8);a.block(banner,a.text(fault,13,0xffffd8bd,false));}
        if(!wg&&bridging()){a.gap(banner,8);a.block(banner,a.text("热点正在使用完整隧道，请先停止桥接。",13,Color.WHITE,false));}
        if(busy&&pending&&!locked&&!waiting){
            a.gap(body,10);a.block(body,a.button("应用并重连",ui.surface,ui.action,a::confirmApply));
        }
        if(wg)wireguard(full,only);else vxlan(full);
    }
    private void wireguard(boolean full,boolean only){
        LinearLayout keep=panel(),row=a.row();
        a.add(row,a.icon("history",ui.action),22,22);a.gap(row,10);
        a.grow(row,a.text("后台保持在线",16,ui.ink,true));
        Switch toggle=a.switchControl();toggle.setContentDescription("后台保持 WireGuard 在线");
        toggle.setChecked(p.keepWG);row.addView(toggle);a.block(keep,row);
        note(keep,"单独连接 WG 时，握手超时后自动重试。手动断开即停止。");
        toggle.setOnClickListener(v->{
            if(!p.saveWGOptions(toggle.isChecked(),p.wgRoutes)){
                toggle.setChecked(p.keepWG);a.toast("未能保存后台设置");return;
            }
            if(wgOnly()||recoveringWG)a.service(KEEP_CHANGED);
            refresh();
        });
        a.click(keep,toggle::performClick);
        LinearLayout params=panel();title(params,"隧道参数",wgReady?"已握手":"未握手",wgReady);
        Profile running=effective(p);
        field(params,"本机地址",running.v[3]);field(params,"对端地址",running.v[4]);
        field(params,"公网入口",running.v[0].isEmpty()?"":running.v[0]+":"+running.v[2]);

        ArrayList<String> list=new ArrayList<>();
        if(!p.wgRoutes.isEmpty())list.addAll(Arrays.asList(p.wgRoutes.split(",")));
        LinearLayout box=panel();title(box,"通过 WG 访问的网段",list.size()+" 个",only&&!list.isEmpty());
        note(box,full?"完整连接期间暂停。断开 VXLAN 后自动恢复。":
                only&&!running.wgRoutes.equals(p.wgRoutes)?"已保存，应用并重连后生效。":
                "仅单独连接 WG 时生效，其他流量和 DNS 沿用当前网络。");
        for(int i=0;i<list.size();i++){
            int at=i;String cidr=list.get(i);
            a.gap(box,7);a.line(box);LinearLayout item=a.row();
            TextView value=a.text(cidr,15,ui.ink,true);a.fit(value,11,15);
            value.setContentDescription("编辑 "+cidr);a.grow(item,value);
            a.click(item,()->edit(list,at));
            TextView remove=a.button("移除",ui.negative,ui.surface,()->
                    a.confirm("移除网段？",cidr,"取消","移除",()->{list.remove(at);save(list);}));
            remove.setContentDescription("移除 "+cidr);a.pad(remove,6,6);item.addView(remove);a.block(box,item);
        }
        a.gap(box,10);a.block(box,a.button("＋ 添加 IP 网段",ui.action,ui.soft,()->edit(list,-1)));
        note(box,"可添加单个 IPv4 或 CIDR。对端需允许转发并具备回程路由。");
        link(false,full?"家庭网关已接管 IPv4":"获取家庭租约并接管 IPv4");
    }
    private void edit(ArrayList<String> list,int at){
        Sheet form=a.sheet(at<0?"添加 IP 网段":"编辑 IP 网段");
        form.paragraph("例如 10.60.0.0/16 或 192.168.88.5。单个地址自动使用 /32。");
        EditText input=new EditText(a);input.setHint("IPv4 地址或 CIDR");input.setSingleLine();
        input.setInputType(InputType.TYPE_CLASS_TEXT|InputType.TYPE_TEXT_VARIATION_URI);
        input.setTextColor(ui.ink);input.setHintTextColor(ui.sub);
        if(at>=0)input.setText(list.get(at));
        a.gap(form.body,12);a.block(form.body,input);
        TextView error=a.text("",13,ui.negative,false);error.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        a.block(form.body,error);
        Runnable submit=()->{
            String raw=input.getText().toString().trim();
            if(raw.isEmpty()||raw.contains(",")){error.setText("请填写一个地址或网段");return;}
            ArrayList<String> copy=new ArrayList<>(list);
            if(at<0)copy.add(raw);else copy.set(at,raw);
            try{save(copy);form.dialog.dismiss();}
            catch(IllegalArgumentException invalid){error.setText(invalid.getMessage());}
        };
        a.gap(form.body,12);a.block(form.body,a.button("保存网段",ui.surface,ui.action,submit));
        form.show();
    }
    private void save(ArrayList<String> list){
        if(!p.saveWGOptions(p.keepWG,String.join(",",list))){rendered=null;a.toast("保存网段失败");}
        refresh();
    }
    private void vxlan(boolean full){
        link(true,wgReady?effective(p).v[3]+" → "+effective(p).v[4]:"未连接 · 查看 WG 设置");
        LinearLayout params=panel();title(params,"VXLAN 参数",full?"转发中":"待连接",full);
        Profile running=full?effective(p):p;
        field(params,"VNI",running.v[5]);field(params,"UDP 端口",running.v[6]);field(params,"TAP MTU",running.v[7]);
        LinearLayout details=panel();title(details,"DHCP 租约",full?"已获取":"未获取",full);
        if(full){
            LeaseInfo info=lease;
            field(details,"家庭 IP",info.address);field(details,"子网掩码",info.mask);
            field(details,"默认网关",info.gateway);field(details,"DHCP DNS",info.dns);
            field(details,"公网 IPv6","limited".equals(ipv6)?"已限制直连":"待确认");
            if(!dnsWarning.isEmpty())note(details,dnsWarning);
        }else note(details,"获取租约后显示 IP 地址、子网掩码、网关和 DNS。");
        if(full&&!"-".equals(watch.dnsScope)){
            a.gap(details,14);a.block(details,a.button("链路本地 DNS · 查看日志",ui.action,ui.soft,()->a.navigate(2)));
        }
        note(details,"完整连接时，全部 IPv4 使用家庭网络，暂停 WG 指定网段。");
        note(body,"单独断开 VXLAN 会保留 WG 并恢复指定网段。");
    }
}
