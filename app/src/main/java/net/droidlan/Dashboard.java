package net.droidlan;

import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.net.ConnectivityManager;
import android.net.LinkProperties;
import android.os.SystemClock;
import android.provider.Settings;
import android.text.*;
import android.text.style.RelativeSizeSpan;
import android.view.*;
import android.widget.*;
import java.util.Locale;
import static net.droidlan.MainActivity.*;
import static net.droidlan.TunnelService.*;

/** Live tunnel controls, bridge clients and network details. */
final class Dashboard {
    private final MainActivity a;
    private final LinearLayout body;
    private final Palette ui;
    private final Profile p;
    private final HomeWatch watch;
    private TextView elapsed,received,sent,speedDown,speedUp;
    private SparklineView sparkline;
    private DashboardHotspot hotspot;
    private String rendered;
    private HomeNetwork observed;
    private LeaseInfo displayed;
    private Intent notificationSettings;
    private boolean home,conflict,up,valid,encrypted;
    private final String[] names={"WireGuard","VXLAN","DHCP"};
    private final String[] icons={"wg-layer","vx","dhcp"};

    Dashboard(MainActivity activity,LinearLayout body,Profile profile,HomeWatch network){
        a=activity;this.body=body;p=profile;watch=network;ui=a.ui;
    }

    void refresh(){
        up=!address.isEmpty();home=!sharedIsolated&&a.atHome();
        conflict=(!busy||waiting)&&!HomeWatch.warning(watch.state).isEmpty();
        valid=p.valid();
        ConnectivityManager cm=a.getSystemService(ConnectivityManager.class);
        LinkProperties link=up?cm.getLinkProperties(cm.getActiveNetwork()):null;
        encrypted=link!=null&&link.isPrivateDnsActive();
        boolean showDial=!home&&!conflict&&!waiting&&!sharedIsolated;
        String key=watch.state+"|"+watch.address+"|"+watch.network+"|"+busy+"|"+checking+"|"+waiting
                +"|"+address+"|"+phase+"|"+fault+"|"+valid+"|"+p.publicKey().isEmpty()
                +"|"+wgReady+"|"+changingLayer+"|"+restarting+"|"+ipv6+"|"+dns6+"|"+dnsWarning+"|"+encrypted
                +"|"+transportChanged(a,p)+"|"+bridging()+"|"+sharedIsolated+"|"+wgOnly()+"|"+p.keepWG+"|"+p.wgRoutes;
        if(!key.equals(rendered)||observed!=watch.observed||displayed!=lease){
            if(up&&displayed!=lease)checkNotificationSettings();
            displayed=lease;
            rendered=key;observed=watch.observed;body.removeAllViews();
            sparkline=null;speedDown=null;speedUp=null;

            hotspot=null;
            if(showDial){
                dial();
                if(p.cellular){
                    hotspot=new DashboardHotspot(a,p);
                    a.block(body,hotspot);
                }
            }else notice();
            alerts();
            if(up&&notificationSettings!=null){
                a.gap(body,10);
                TextView tip=a.button("状态栏图标不可见 · 设置隧道通知 ›",ui.caution,ui.amber,()->{
                    try{a.startActivity(notificationSettings);}
                    catch(ActivityNotFoundException missing){a.toast("请在系统设置中允许 Droid LAN 通知");}
                });
                a.block(body,tip);
            }
            if(conflict){
                comparison();
                summary();
            }else{
                path();
                if(showDial)sparklineCard();
                if(up)egress();
                if(home)summary();
            }
        }
        if(hotspot!=null)hotspot.refresh();
        if(showDial){
            long seconds=Math.max(0,(SystemClock.elapsedRealtime()-since)/1000);
            if(elapsed!=null)setIfChanged(elapsed,String.format(Locale.US,"%02d:%02d:%02d",seconds/3600,seconds/60%60,seconds%60));
            setIfChanged(received,up?bytes(rx):"—");
            setIfChanged(sent,up?bytes(tx):"—");
            if(speedDown!=null){
                setIfChanged(speedDown,up?"↓ "+TunnelRate.formatBps(rxRate):wgOnly()?"↓ 0 B/s":"↓ —");
                setIfChanged(speedUp,up?"↑ "+TunnelRate.formatBps(txRate):wgOnly()?"↑ 0 B/s":"↑ —");
            }
            if(sparkline!=null)sparkline.update(up);
        }
    }

    private static void setIfChanged(TextView view,CharSequence value){
        if(!TextUtils.equals(view.getText(),value))view.setText(value);
    }

    void checkNotificationSettings(){
        NotificationManager manager=a.getSystemService(NotificationManager.class);
        notificationSettings=null;
        if(!manager.areNotificationsEnabled()){
            notificationSettings=new Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS);
        }else{
            NotificationChannel channel=manager.getNotificationChannel(CHANNEL);
            if(channel!=null&&channel.getImportance()<NotificationManager.IMPORTANCE_LOW)
                notificationSettings=new Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS)
                        .putExtra(Settings.EXTRA_CHANNEL_ID,CHANNEL);
        }
        if(notificationSettings!=null)notificationSettings.putExtra(Settings.EXTRA_APP_PACKAGE,a.getPackageName());
        rendered=null;
    }

    private CharSequence bytes(long count){
        int unit=0;
        double amount=count;
        while(amount>=1000&&unit<4){unit++;amount/=1000;}
        String s=String.format(Locale.getDefault(),unit==0||amount>=100?"%.0f %s":"%.1f %s",
                amount,new String[]{"B","KB","MB","GB","TB"}[unit]);
        SpannableString shown=new SpannableString(s);
        int i=0;
        while(i<s.length()&&!Character.isLetter(s.charAt(i)))i++;
        if(i<s.length())shown.setSpan(new RelativeSizeSpan(.74f),i,s.length(),Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        return shown;
    }

    private void dial(){
        modeSegmented(body);
        a.gap(body,a.sh<740?10:16);
        Profile live=effective(p);
        boolean wg=wgOnly(),connecting=busy&&!up&&!wg;
        String status=up?(restarting?"正在重连":changingLayer?"正在断开 VXLAN":"隧道已连接"):
                wg?"WG 已连接":connecting?(checking?"检测中":"连接中"):"未连接";
        String label=up&&!restarting?"断开连接":connecting||restarting?"取消":
                !valid?"配置隧道":p.publicKey().isEmpty()?"生成密钥":"连接家庭网络";
        String ip=up?address.split("/")[0]:"";
        ConnectionDial dial=new ConnectionDial(a,up,connecting,status,ip,label);
        elapsed=dial.elapsed;
        LinearLayout.LayoutParams params=(LinearLayout.LayoutParams)dial.getLayoutParams();
        params.gravity=Gravity.CENTER_HORIZONTAL;
        body.addView(dial);
        a.gap(body,7);

        LinearLayout line=a.row();line.setGravity(Gravity.CENTER);
        View dot=new View(a);
        dot.setBackground(a.bg(up?ui.active:wg?ui.teal:connecting?ui.primary:ui.muted,4,0));
        a.add(line,dot,7,7);a.gap(line,6);
        String mode=up?"WireGuard + VXLAN":connecting?phase:
                !wg&&!fault.isEmpty()?"连接未就绪":status;
        TextView caption=a.text(mode,12,ui.sub,true);
        caption.setMaxLines(2);caption.setEllipsize(TextUtils.TruncateAt.END);
        line.addView(caption);
        if(!connecting){
            String extra=up?(live.v[0].isEmpty()?"":live.v[0]+":"+live.v[2]):
                    wg&&!live.wgRoutes.isEmpty()?live.wgRoutes.split(",").length+" 个网段走 WG":
                    valid?"当前网络直连":"配置隧道后连接";
            if(!extra.isEmpty()){
                a.gap(line,6);
                TextView detail=a.text(extra,12,ui.sub,false);
                detail.setSingleLine();detail.setEllipsize(TextUtils.TruncateAt.END);
                line.addView(detail);
            }
        }
        a.block(body,line);
    }

    private void notice(){
        boolean isolated=sharedIsolated;
        int border=conflict?ui.orange:isolated?ui.negative:home?ui.primary:ui.stroke;
        LinearLayout card=a.column();
        card.setBackground(a.bg(ui.surface,14,border));
        a.pad(card,a.cardPad,13);

        int dotColor=home?ui.primary:conflict?ui.orange:isolated?ui.negative:ui.teal;
        String mode,status,detail,label;
        int btnFg,btnBg;
        if(home){
            mode="Wi-Fi 直连"+(p.home!=null?" · "+p.home.ssid:"");status="已在家庭网络";
            detail=watch.address;
            label="识别详情";btnFg=ui.action;btnBg=ui.soft;
        }else if(conflict){
            mode="隧道未连接 · 已阻止冲突连接";status="网段重叠";
            detail=watch.network;
            label="重新检测";btnFg=ui.caution;btnBg=ui.amber;
        }else if(isolated){
            mode="系统共享桥接 · 安全隔离中";status="热点已隔离";
            detail="请先关闭系统热点";
            label="结束隔离";btnFg=0xffffffff;btnBg=ui.negative;
        }else{
            mode=recoveringWG?"后台保持在线 · 自动重试":recoveringFull?"完整隧道 · 自动重试":"离家自动恢复已安排";
            status="等待恢复";
            detail=phase.isEmpty()?"网络可用后自动恢复隧道":phase;
            label="取消恢复";btnFg=ui.negative;btnBg=ui.negativeBg;
        }

        LinearLayout top=a.row();
        LinearLayout info=a.column();
        LinearLayout eyebrow=a.row();
        View dot=new View(a);dot.setBackground(a.bg(dotColor,4,0));
        a.add(eyebrow,dot,8,8);a.gap(eyebrow,6);
        TextView modeView=a.text(mode,12,ui.sub,true);a.fit(modeView,10,12);
        a.grow(eyebrow,modeView);a.block(info,eyebrow);a.gap(info,3);

        TextView titleView=a.text(status,a.tablet?22:19,ui.ink,true);
        titleView.setLetterSpacing(-.02f);titleView.setAccessibilityHeading(true);
        a.fit(titleView,14,a.tablet?22:19);
        a.block(info,titleView);a.gap(info,3);

        TextView detailView=a.text(detail,12,ui.sub,false);
        if(home||conflict)detailView.setTypeface(Typeface.MONOSPACE);
        detailView.setMaxLines(2);detailView.setEllipsize(TextUtils.TruncateAt.END);
        a.block(info,detailView);

        a.grow(top,info);a.gap(top,10);
        TextView actionBtn=a.pillButton(label,btnFg,btnBg,a::toggle);
        a.fit(actionBtn,11,13);
        actionBtn.setMinimumWidth(a.dp(74));
        top.addView(actionBtn);
        a.block(card,top);

        if(home){
            a.gap(card,10);
            homeResumeBanner(card);
        }else if(conflict){
            a.gap(card,10);
            inlineBanner(card,reason(),ui.caution,ui.amber,null,null);
        }else if(waiting){
            a.gap(card,10);
            inlineBanner(card,recoveringWG?"网络可用后将自动重试 WireGuard。":"网络可用且无冲突后会自动恢复隧道连接。",ui.action,ui.soft,null,null);
        }else if(isolated){
            a.gap(card,10);
            inlineBanner(card,"为防止终端静默使用移动数据，系统热点转发已被隔离。请先关闭系统热点再结束隔离。",ui.negative,ui.negativeBg,null,null);
        }

        a.block(body,card);
    }

    private void alerts(){
        if(!checking&&!changingLayer&&!restarting&&transportChanged(a,p)){
            a.gap(body,10);
            inlineBanner(body,"隧道配置已修改，重连后生效","应用新配置并重连",ui.action,ui.soft,a::confirmApply);
        }

        if(!fault.isEmpty()){
            a.gap(body,10);
            LinearLayout err=a.row();err.setBackground(a.bg(ui.negativeBg,10,0));a.pad(err,11,9);
            TextView tip=a.text(fault+"  ›",12,ui.negative,true);
            a.grow(err,tip);a.click(err,()->a.navigate(2));
            a.block(body,err);
        }
    }

    private void modeSegmented(LinearLayout parent){
        boolean idle=!changingLayer&&!checking&&!restarting;
        boolean lockedWg=up&&bridging();
        LinearLayout track=a.row();
        track.setBackground(a.bg(ui.pick(0xffe3e5ec,ui.surface2),12,0));
        a.pad(track,3,3);

        int activeIdx=up?2:wgOnly()?1:0;

        // 0: 断开直连
        boolean offEnabled=idle&&(!busy||up||wgOnly());
        TextView segOff=segItem("断开直连",activeIdx==0,offEnabled,false,
                (wgReady||up)?"断开 WG":"断开直连",()->{
            if(up||wgOnly())a.toggleWg();
        });

        // 1: 仅 WireGuard (connect WG if offline; downgrade VXLAN->WG if full; locked during bridging)
        boolean wgEnabled=idle&&!lockedWg&&(!busy||up||wgOnly());
        String wgDesc=!busy?"连接 WG":up?"断开 VXLAN":"仅 WG";
        TextView segWg=segItem("仅 WG",activeIdx==1,wgEnabled,lockedWg,wgDesc,()->{
            if(lockedWg){a.toast("热点正在使用完整隧道，请先停止桥接");return;}
            if(!busy)a.toggleWg();
            else if(up)a.toggleVx();
        });

        // 2: 完整隧道 (start full if offline; upgrade WG->VXLAN if WG-only)
        boolean fullEnabled=idle&&(!busy||wgOnly()||up);
        String fullDesc=(wgReady&&!up)?"连接 VXLAN":"完整隧道";
        TextView segFull=segItem("完整隧道",activeIdx==2,fullEnabled,false,fullDesc,()->{
            if(!busy)a.requestStart();
            else if(wgOnly())a.toggleVx();
        });

        a.grow(track,segOff);a.gap(track,2);a.grow(track,segWg);a.gap(track,2);a.grow(track,segFull);
        a.block(parent,track);
    }

    private TextView segItem(String label,boolean selected,boolean enabled,boolean locked,String desc,Runnable action){
        TextView t=a.text(label,12,selected?ui.ink:ui.sub,true);
        t.setGravity(Gravity.CENTER);t.setMinHeight(a.dp(32));
        t.setContentDescription(desc);
        a.fit(t,10,12);
        if(selected)t.setBackground(a.bg(ui.surface,8,0));
        if(locked)a.glyph(t,"lock",ui.muted,11,false);
        a.pad(t,6,4);
        t.setEnabled(enabled);
        t.setAlpha(enabled?1f:.45f);
        a.click(t,action);
        return t;
    }

    private void inlineBanner(LinearLayout parent,String message,int fg,int bgColor,String ctaLabel,Runnable cta){
        inlineBanner(parent,message,ctaLabel,fg,bgColor,cta);
    }

    private void inlineBanner(LinearLayout parent,String message,String ctaLabel,int fg,int bgColor,Runnable cta){
        LinearLayout row=a.row();row.setBackground(a.bg(bgColor,10,0));a.pad(row,11,9);
        TextView text=a.text(message,12,fg,true);text.setLineSpacing(a.dp(2),1.05f);
        a.grow(row,text);
        if(ctaLabel!=null&&cta!=null){
            a.gap(row,8);
            TextView btn=a.text(ctaLabel,12,fg,true);
            btn.setBackground(a.bg(ui.surface,7,0));a.pad(btn,9,5);
            a.click(btn,cta);row.addView(btn);
        }
        a.block(parent,row);
    }

    private void homeResumeBanner(LinearLayout parent){
        boolean can=p.resumeAway&&valid;
        String text=waiting?"离家后自动恢复 · 网络可用后重连":
                !p.resumeAway?"离家自动恢复已关闭":
                can?"离家自动恢复已开启 · 可安排下次离家连接":"尚未配置隧道";
        String btn=waiting?"取消恢复":can?"离家时连接":"去配置";
        inlineBanner(parent,text,btn,ui.positive,ui.mint,()->{
            if(waiting)a.service(STOP);else if(can)a.requestStart();else if(!valid)a.openConnection();else a.navigate(3);
        });
    }

    private void sparklineCard(){
        a.gap(body,10);
        LinearLayout card=a.panel();
        LinearLayout head=a.row();
        a.grow(head,a.text("实时隧道速率",12,ui.muted,true));
        speedDown=a.text("↓ —",12,ui.positive,true);speedDown.setTypeface(Typeface.MONOSPACE);
        speedUp=a.text("↑ —",12,ui.action,true);speedUp.setTypeface(Typeface.MONOSPACE);
        head.addView(speedDown);a.gap(head,10);head.addView(speedUp);
        a.block(card,head);a.gap(card,8);

        sparkline=new SparklineView(a,ui);
        a.add(card,sparkline,FULL,48);
        a.gap(card,8);a.line(card);a.gap(card,8);

        LinearLayout stats=a.row();
        received=stat(stats,"接收");
        sent=stat(stats,"发送");
        a.block(card,stats);
        a.block(body,card);
    }

    private TextView stat(LinearLayout stats,String title){
        LinearLayout cell=a.column();
        a.block(cell,a.text(title,11,ui.muted,false));a.gap(cell,2);
        TextView value=a.text("—",14,up?ui.ink:ui.sub,true);
        value.setTypeface(Typeface.MONOSPACE);a.fit(value,10,14);
        a.block(cell,value);a.grow(stats,cell);
        return value;
    }

    private void path(){
        a.sectionHeader(body,"连接路径","编辑配置",a::openConnection);
        boolean ready=up||changingLayer&&phase.contains("DHCP");
        Profile running=effective(p),vx=wgOnly()?p:running;
        int[] colors={ui.teal,ui.indigo,ui.primary};
        String vni="VNI "+vx.v[5];
        if(a.widthAvailable()>=350&&vx.v[5].length()<=5)vni+="  ·  UDP "+vx.v[6];
        String[] info={home?"本地 Wi-Fi":running.validWG()?running.v[3]:"填写隧道配置",
                home?"无需隧道":vni,home?watch.address:up?address.split("/")[0]:"家庭 IPv4"};
        LinearLayout card=new PathRow(a,!home&&(wgReady||up),!home&&ready);
        card.setBackground(a.bg(ui.surface,16,ui.stroke));
        a.pad(card,6,12);
        for(int i=0;i<names.length;i++){
            int target=i==0?WG_PAGE:VX_PAGE;
            LinearLayout stage=a.column();
            stage.setGravity(Gravity.CENTER);
            a.add(stage,a.iconBadge(icons[i],home&&i<2?ui.muted:colors[i]),32,32);
            a.gap(stage,5);
            TextView name=a.text(names[i],14,ui.ink,true);
            name.setGravity(Gravity.CENTER);a.fit(name,10,14);
            name.setOnClickListener(x->a.navigate(target));
            a.add(stage,name,FULL,20);
            TextView detail=a.text(info[i],11,ui.sub,false);
            detail.setGravity(Gravity.CENTER);a.fit(detail,9,11);
            a.add(stage,detail,FULL,17);
            a.gap(stage,4);
            boolean done=home?i==2:up||i==0&&wgReady||i==1&&ready;
            String state=home?(i==2?"本地分配":"已跳过"):done?(i==2?"已分配":i==1?"转发中":"已握手"):
                    busy&&!checking&&!waiting&&!wgOnly()?(i==0||i==1&&wgReady?"连接中":i==2&&ready?"请求中":"等待"):
                    i==0&&!p.validWG()?"待配置":"待连接";
            a.add(stage,a.badge(state,done?ui.positive:ui.sub,done?ui.mint:ui.tint),AUTO,AUTO);
            a.click(stage,()->a.navigate(target));
            a.grow(card,stage);
        }
        a.block(body,card);
    }

    /** Anchor the arrows to the badge centers, even in narrow or split windows. */
    private static final class PathRow extends LinearLayout {
        private final Paint pen=new Paint(Paint.ANTI_ALIAS_FLAG);
        private final int[] links;
        private final float unit;
        PathRow(MainActivity a,boolean first,boolean second){
            super(a);
            setLayoutDirection(LAYOUT_DIRECTION_LTR);
            setWillNotDraw(false);
            int idle=a.ui.pick(0xffb5bdca,0xff60636e);
            links=new int[]{first?a.ui.teal:idle,second?a.ui.teal:idle};
            unit=a.getResources().getDisplayMetrics().density;
            pen.setStrokeWidth(1.65f*unit);
            pen.setStrokeCap(Paint.Cap.ROUND);
        }
        @Override protected void onDraw(Canvas c){
            super.onDraw(c);
            for(int i=0;i<links.length;i++){
                View left=getChildAt(i),right=getChildAt(i+1);
                float x=left.getLeft()+left.getWidth()/2f+26*unit;
                float end=right.getLeft()+right.getWidth()/2f-26*unit;
                float y=left.getTop()+16*unit;
                pen.setColor(links[i]);
                c.drawLine(x,y,end,y,pen);
                c.drawLine(end-5*unit,y-4*unit,end,y,pen);
                c.drawLine(end-5*unit,y+4*unit,end,y,pen);
            }
        }
    }

    private void egress(){
        a.sectionHeader(body,"出口与策略","全部 IPv4 经家庭网关",null);
        LinearLayout card=a.groupCard();
        kvRow(card,false,"子网掩码",displayed.mask,false);
        kvRow(card,true,"家庭网关",displayed.gateway,false);
        kvRow(card,true,"DHCP DNS",displayed.dns,true);
        kvRow(card,true,"IPv6","limited".equals(ipv6)?"已限制公网直连":"open".equals(ipv6)?"未限制公网直连":"限制状态待确认",false);
        if("blocked".equals(dns6))kvRow(card,true,"IPv6 DNS","已阻止直连",false);
        if(encrypted||!dnsWarning.isEmpty()){
            String warning=dnsWarning;
            if(encrypted)warning+=(warning.isEmpty()?"":"\n")+"系统私人 DNS 已启用，可能跳过 DHCP 下发的 DNS。";
            a.insetLine(card,14);
            LinearLayout warnBox=a.column();a.pad(warnBox,12,10);
            inlineBanner(warnBox,warning,ui.caution,ui.amber,null,null);
            a.block(card,warnBox);
        }
        a.block(body,card);
    }

    private void kvRow(LinearLayout card,boolean divider,String name,String value,boolean multiLine){
        if(divider)a.insetLine(card,14);
        LinearLayout entry=a.row();a.pad(entry,14,10);
        TextView label=a.text(name,13,ui.sub,false);
        a.add(entry,label,88,AUTO);
        TextView number=a.text(value,13,ui.ink,true);
        number.setTypeface(Typeface.MONOSPACE);
        number.setGravity(Gravity.END);number.setTextIsSelectable(true);
        if(!multiLine){number.setSingleLine();number.setEllipsize(TextUtils.TruncateAt.END);}
        else number.setLineSpacing(a.dp(2),1.05f);
        a.grow(entry,number);a.block(card,entry);
    }

    private void summary(){
        a.sectionHeader(body,conflict?"恢复连接":"家庭网络识别",
                conflict?(waiting?"取消恢复":""):"管理",
                conflict?(waiting?()->a.service(STOP):null):()->a.navigate(3));
        LinearLayout card=a.groupCard();
        LinearLayout row=a.row();a.pad(row,14,11);
        a.add(row,a.iconBadge(conflict?"network":"wifi",ui.primary),28,28);
        a.gap(row,11);
        LinearLayout text=a.column();
        String title=conflict?"切换网络":p.home.ssid;
        String desc=conflict?(p.cellular?"使用移动数据或选择其他 Wi-Fi":"请选择其他 Wi-Fi"):"家庭网段 "+p.home.network;
        TextView name=a.text(title,14,ui.ink,true);
        name.setSingleLine();name.setEllipsize(TextUtils.TruncateAt.END);a.block(text,name);
        a.gap(text,2);
        a.block(text,a.text(desc,12,ui.sub,false));
        a.grow(row,text);a.gap(row,6);
        if(home)row.addView(a.badge("已匹配",ui.positive,ui.mint));
        else a.add(row,a.icon("right",ui.muted),13,13);
        a.click(row,()->{if(conflict)internetPanel();else identify();});
        a.block(card,row);
        a.block(body,card);
    }

    private void internetPanel(){
        try{a.startActivity(new Intent(Settings.Panel.ACTION_INTERNET_CONNECTIVITY));}
        catch(ActivityNotFoundException missing){
            try{a.startActivity(new Intent(Settings.ACTION_WIFI_SETTINGS));}
            catch(ActivityNotFoundException unsupported){a.toast("请在系统设置中切换网络");}
        }
    }

    private String savedNet(){
        return p.home!=null?p.home.network:p.prefs.getString("lastSubnet","");
    }

    private String reason(){
        if(p.home==null)return "与上次 DHCP 网段重叠，请切换到其他网络再连接。";
        if(!savedNet().equals(watch.network))return "两个网络的地址范围重叠，已暂停连接。";
        if(observed==null)return "无法核实当前 Wi-Fi 身份，已暂停连接。";
        return "Wi-Fi 名称不同，已暂停连接。";
    }

    private void comparison(){
        a.sectionHeader(body,"网络对比","识别详情",this::identify);
        LinearLayout card=a.groupCard();
        HomeNetwork saved=p.home;
        String[][] lines={
            {"字段","当前 Wi-Fi",saved!=null?"家庭 Wi-Fi":"上次 DHCP"},
            {"网络名称",observed==null?"":observed.ssid,saved==null?"":saved.ssid},
            {"网段",watch.network,savedNet()}
        };
        int diff=saved==null||!watch.network.equals(savedNet())?2:1;
        for(int i=0;i<lines.length;i++){
            if(i>0)a.line(card);
            LinearLayout row=a.row();a.pad(row,12,9);
            if(i==diff)row.setBackgroundColor(ui.amber);
            for(int j=0;j<3;j++){
                int color=i==diff&&j!=2?ui.caution:i==0||j==0?ui.sub:ui.ink;
                String value=lines[i][j];
                TextView field=a.text(value.isEmpty()&&i!=0?"—":value,12,color,i==diff||j!=0);
                if(i>0&&j>0)field.setTypeface(Typeface.MONOSPACE);
                a.fit(field,9,12);
                if(j>0)a.gap(row,6);
                row.addView(field,a.lp(0,20,j==0?.62f:1.18f));
            }
            a.block(card,row);
        }
        a.block(body,card);
    }

    void identify(){
        Sheet dialog=a.sheet("识别详情");
        dialog.note(home?"check":"info",home?"Wi-Fi 名称和 IPv4 网段匹配":reason(),
                home?ui.positive:ui.caution,home?ui.mint:ui.amber);
        dialog.field("当前 Wi-Fi",observed==null?"":observed.ssid);
        dialog.field("IPv4 网段",watch.network);
        if(!home&&p.home!=null){
            a.gap(dialog.body,8);a.line(dialog.body);a.gap(dialog.body,8);
            dialog.field("家庭 Wi-Fi",p.home.ssid);dialog.field("家庭网段",p.home.network);
        }
        a.gap(dialog.body,10);
        dialog.paragraph("Wi-Fi 名称（SSID）和网段（含前缀长度）都相同就视为在家。切换 AP 无需重新记住网络。");
        dialog.actions("管理家庭网络",()->a.navigate(3),"完成",()->{},false);
        dialog.show();
    }
}
