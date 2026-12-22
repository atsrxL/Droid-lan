package net.droidlan;

import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.graphics.*;
import android.graphics.drawable.*;
import android.os.SystemClock;
import android.net.ConnectivityManager;
import android.net.LinkProperties;
import android.provider.Settings;
import android.text.*;
import android.text.style.RelativeSizeSpan;
import android.view.*;
import android.widget.*;
import java.util.Locale;
import static net.droidlan.MainActivity.*;
import static net.droidlan.TunnelService.*;

/** The connection dashboard is driven solely by the selected profile and live session. */
final class Dashboard {
    private final MainActivity a;
    private final LinearLayout body;
    private final Palette ui;
    private final Profile p;
    private final HomeWatch watch;
    private final TextView[] readings=new TextView[3];
    private final boolean small,narrow,tablet,shortScreen;
    private final int gap,tileSize;
    private String rendered;
    private HomeNetwork observed;
    private LeaseInfo displayed;
    private Intent notificationSettings;
    private boolean home,conflict,up,valid,encrypted;
    private final String[] names={"WireGuard","VXLAN","DHCP"};
    private final String[] icons={"wg","vx","dhcp"};

    Dashboard(MainActivity activity,LinearLayout body,Profile profile,HomeWatch network){
        a=activity;this.body=body;p=profile;watch=network;ui=a.ui;
        small=a.small;narrow=a.sw<370;tablet=a.tablet;shortScreen=a.sh<790;
        tileSize=tablet?46:shortScreen?35:39;gap=a.gapSize();
    }

    void refresh(){
        up=!address.isEmpty();home=a.atHome();
        conflict=(!busy||waiting)&&!HomeWatch.warning(watch.state).isEmpty();
        valid=p.valid();
        ConnectivityManager cm=a.getSystemService(ConnectivityManager.class);
        LinkProperties link=up?cm.getLinkProperties(cm.getActiveNetwork()):null;
        encrypted=link!=null&&link.isPrivateDnsActive();
        String key=watch.state+"|"+watch.address+"|"+watch.network+"|"+busy+"|"+checking+"|"+waiting
                +"|"+address+"|"+phase+"|"+fault+"|"+valid+"|"+p.publicKey().isEmpty()
                +"|"+wgReady+"|"+changingLayer+"|"+restarting+"|"+ipv6+"|"+dns6+"|"+dnsWarning+"|"+encrypted
                +"|"+transportChanged(a,p)+"|"+(bridging()?HotspotPanel.summary():"");
        // Elapsed time and byte counters change every second. Preserve focus and scroll position.
        if(!key.equals(rendered)||observed!=watch.observed||displayed!=lease){
            if(up&&displayed!=lease)checkNotificationSettings();
            displayed=lease;
            rendered=key;observed=watch.observed;body.removeAllViews();
            hero();
            if(!home&&!conflict&&!waiting)layerActions();
            a.gap(body,gap);
            if(home)resumeCard();
            else if(conflict)conflictReason();
            else if(waiting)waitingCard();
            else metrics();
            if(up&&notificationSettings!=null){
                a.gap(body,gap);
                TextView tip=a.button("状态栏图标不可见 · 设置隧道通知 ›",ui.caution,ui.amber,()->{
                    try{a.startActivity(notificationSettings);}
                    catch(ActivityNotFoundException missing){a.toast("请在系统设置中允许 Droid LAN 通知");}
                });
                a.block(body,tip);
            }
            a.gap(body,gap);
            if(conflict)comparison();else path();
            if(home||conflict){a.gap(body,gap);summary();}
            if(!checking&&!changingLayer&&!restarting&&transportChanged(a,p)){
                a.gap(body,gap);
                a.block(body,a.button("应用新配置并重连",ui.action,ui.soft,a::confirmApply));
            }
            if(!fault.isEmpty()){
                a.gap(body,10);TextView tip=a.text(fault+"  ›",13,ui.negative,true);
                a.pad(tip,12,10);tip.setBackground(a.bg(ui.negativeBg,13,0));a.click(tip,()->a.navigate(2));
                a.block(body,tip);
            }
        }
        if(!home&&!conflict&&!waiting){
            long seconds=Math.max(0,(SystemClock.elapsedRealtime()-since)/1000);
            readings[0].setText(up?String.format(Locale.US,"%02d:%02d:%02d",seconds/3600,seconds/60%60,seconds%60):"—");
            readings[1].setText(up?bytes(rx):"—");readings[2].setText(up?bytes(tx):"—");
        }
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
        if(i<s.length())shown.setSpan(new RelativeSizeSpan(.72f),i,s.length(),Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        return shown;
    }
    private void hero(){
        boolean offline=!wgReady&&!up&&!home&&!conflict;
        int start,end,ink=0xffffffff,sub=0xffedf3ff,fg=0xff174ebb,bg=ui.pick(0xffffffff,0xffe4edff);
        int image,signal=0xff60f7ca;
        String mode,status,detail,label,icon;
        if(home){
            start=0xff2f69dc;end=0xff153b99;image=R.drawable.scene_home;
            mode="Wi-Fi 直连";status="已在家庭网络";detail=watch.address;label="识别详情";icon="check";
        }else if(conflict){
            start=ui.pick(0xffffe3af,0xff513317);end=ui.pick(0xfffff3db,0xff34261b);image=R.drawable.scene_overlap;
            ink=ui.pick(0xff552e12,0xfffff0d3);sub=ui.pick(0xff8f5016,0xffffd197);
            signal=ui.pick(0xffd76304,0xffffab51);fg=ui.pick(0xffffffff,0xff432105);bg=ui.pick(0xff753d11,0xffffbf75);
            mode="隧道未连接";status="网段重叠";detail=watch.network;label="重新检测";icon="refresh";
        }else if(wgOnly()){
            start=0xff267477;end=0xff174c69;image=R.drawable.scene_away;
            mode="WireGuard";status="WG 已连接";detail=effective(p).wgRoutes.isEmpty()?"当前网络直连":effective(p).wgRoutes.split(",").length+" 个网段走 WG";
            label="连接家庭网络";icon=null;
        }else if(up){
            start=0xff3b40b3;end=0xff15275e;fg=0xff203881;image=R.drawable.scene_away;
            mode="WireGuard + VXLAN";status=restarting?"正在重连":changingLayer?"正在断开 VXLAN":"隧道已连接";detail=address.split("/")[0];
            label=restarting?"取消":"断开连接";icon="power";
        }else{
            start=ui.pick(0xff1f355d,0xff253b58);end=ui.pick(0xff4b678f,0xff1d2d46);image=R.drawable.scene_away;
            signal=0xffc3d8ea;fg=0xff1d3e73;
            mode=busy&&!waiting?"WireGuard + VXLAN":"隧道未连接";
            status=waiting?"等待恢复":busy?(checking?"检测中":"连接中"):!fault.isEmpty()?"连接未就绪":"未连接";
            detail=busy?phase:!fault.isEmpty()?"查看运行日志":valid?"当前网络直连":"配置隧道后连接";
            label=waiting?"取消恢复":busy?"取消":!valid?"配置隧道":p.publicKey().isEmpty()?"生成密钥":"连接家庭网络";
            if(busy&&phase.startsWith("热点已隔离")){status="热点已隔离";detail="请先关闭系统热点";label="结束隔离";}
            icon=null;
        }
        LinearLayout hero=a.row();
        int left=tablet?21:!small?16:narrow?6:8,right=tablet?30:!small?20:narrow?9:a.sw<=410?11:13;
        hero.setPadding(a.dp(left),a.dp(8),a.dp(right),a.dp(8));
        GradientDrawable gradient=new GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT,new int[]{start,end});
        gradient.setCornerRadius(a.dp(22));
        if(conflict)gradient.setStroke(a.dp(1),ui.pick(0xfff2ddbb,0xff63401f));
        hero.setBackground(gradient);
        hero.setMinimumHeight(a.dp(tablet?148:shortScreen?98:a.sh<914?110:122));
        ImageView illustration=new ImageView(a);illustration.setImageResource(image);
        if(offline){
            ColorMatrix muted=new ColorMatrix();muted.setSaturation(.22f);
            illustration.setColorFilter(new ColorMatrixColorFilter(muted));illustration.setAlpha(.76f);
        }
        int art=tablet?112:!small?88:a.sw<=340?34:Math.round(a.sw*(narrow?.12f:a.sw<=410?.14f:.15f));
        a.add(hero,illustration,art,art);
        a.gap(hero,tablet?24:small?(narrow?5:7):16);
        LinearLayout words=a.column(),caption=a.row();
        View dot=new View(a);dot.setBackground(a.bg(signal,5,0));a.gap(caption,2);a.add(caption,dot,6,6);a.gap(caption,6);
        int modeSize=tablet?15:!small?14:narrow?10:a.sw<=410?11:12;
        TextView type=a.text(mode,modeSize,sub,true);a.fit(type,9,modeSize);
        caption.addView(type,a.lp(0,tablet?24:18,1));a.block(words,caption);
        int size=tablet?30:!small?26:Math.min(23,Math.round(a.sw*.051f));
        TextView title=a.text(status,size,ink,true);title.setLetterSpacing(-.02f);a.fit(title,13,size);
        title.setAccessibilityHeading(true);a.add(words,title,FULL,Math.round(size*1.46f));
        int detailSize=tablet?18:!small?16:a.sw<=340?12:a.sw<=410?13:14;
        TextView value=a.text(detail,detailSize,sub,false);
        if(offline&&busy){value.setMaxLines(2);value.setEllipsize(TextUtils.TruncateAt.END);a.block(words,value);}
        else{a.fit(value,10,detailSize);a.add(words,value,FULL,tablet?27:21);}
        a.grow(hero,words);a.gap(hero,small?6:10);
        TextView button=a.button(label,fg,bg,a::toggle);
        int actionSize=tablet?16:!small?14:narrow?12:13;
        boolean hasIcon=icon!=null&&a.sw>410;
        if(hasIcon)a.glyph(button,icon,fg,tablet?20:17,false);
        button.setTextSize(actionSize);
        int measured=(int)Math.ceil(button.getPaint().measureText(label)/a.getResources().getDisplayMetrics().density);
        int width=Math.min(Math.round(a.widthAvailable()*.45f),measured+(hasIcon?(tablet?26:22):0)+(tablet?42:small?(narrow?16:22):28));
        a.pad(button,hasIcon?(tablet?17:9):4,5);a.fit(button,11,actionSize);
        button.setMinHeight(a.dp(tablet?50:44));a.add(hero,button,width,tablet?50:44);
        a.block(body,hero);
    }
    private void layerActions(){
        LinearLayout controls=a.row();
        boolean idle=!changingLayer&&!checking&&!restarting;
        TextView wg=layerButton(wgReady||up?"断开 WG":"连接 WG",idle&&(!busy||up||wgOnly()),a::toggleWg);
        TextView vx=layerButton(up?"断开 VXLAN":"连接 VXLAN",idle&&!bridging()&&(up||wgOnly()),a::toggleVx);
        a.grow(controls,wg);a.gap(controls,8);a.grow(controls,vx);
        a.gap(body,8);a.block(body,controls);
    }
    private TextView layerButton(String name,boolean enabled,Runnable action){
        TextView button=a.button(name,ui.action,ui.surface,action);
        button.setBackground(a.bg(ui.surface,13,ui.stroke));a.pad(button,4,5);
        a.fit(button,11,tablet?15:13);
        button.setEnabled(enabled);button.setAlpha(enabled?1f:.5f);
        return button;
    }
    private void card(View section,int min,float weight){
        section.setMinimumHeight(a.dp(min));
        body.addView(section,a.lp(FULL,AUTO,weight));
    }
    private int stripHeight(){return tablet?90:shortScreen?64:a.sh<914?68:78;}
    private FrameLayout tile(String name,int color,int bg,boolean round){
        FrameLayout item=new FrameLayout(a);
        item.setBackground(a.bg(bg,round?30:13,0));
        int icon=a.dp(tablet?25:21);
        item.addView(a.icon(name,color),new FrameLayout.LayoutParams(icon,icon,Gravity.CENTER));
        return item;
    }
    private LinearLayout strip(String icon,String label,String note,boolean warn){
        LinearLayout row=a.row();
        int color=warn?ui.caution:ui.positive;
        int border=warn?ui.pick(0xfff4e4c7,0xff513d2b):ui.pick(0xffd0eae4,0xff254841);
        row.setBackground(a.bg(warn?ui.amber:ui.mint,19,border));a.pad(row,tablet?24:small?12:15,shortScreen?6:10);
        if(!narrow||warn){
            int d=narrow?32:tileSize;
            a.add(row,tile(icon,color,warn?ui.pick(0xffffe8c5,0xff573820):ui.pick(0xffcae9e2,0xff224f49),true),d,d);
            a.gap(row,tablet?16:small?9:12);
        }
        LinearLayout text=a.column();
        int heading=warn?ui.pick(0xff713909,0xffffce92):ui.pick(0xff075e52,ui.positive);
        TextView title=a.text(label,tablet?17:narrow?13:15,heading,true);
        a.block(text,title);a.gap(text,4);
        TextView description=a.text(note,tablet?14:12,warn?ui.pick(0xff805739,0xffe0bf9c):ui.pick(0xff366c69,0xffadd1d1),false);
        description.setLineSpacing(a.dp(2),1f);
        a.block(text,description);a.grow(row,text);
        card(row,stripHeight(),.34f);return row;
    }
    private void resumeCard(){
        boolean can=p.resumeAway&&valid;
        String label=waiting?"离家后自动恢复":!p.resumeAway?"离家自动恢复已关闭":can?"本次离家未安排连接":"尚未配置隧道";
        String note=waiting?"网络可用后重新连接隧道":!p.resumeAway?"离家后可手动连接隧道":can?"可安排下一次离家连接":"保存隧道设置后可用";
        LinearLayout row=strip("history",label,note,false);
        a.gap(row,9);
        TextView button=a.button(waiting?"取消恢复":can?"离家时连接":"去配置",ui.positive,ui.surface,()->{
            if(waiting)a.service(STOP);else if(can)a.requestStart();else if(!valid)a.openConnection();else a.navigate(3);
        });
        a.pad(button,tablet?16:9,6);button.setMinHeight(a.dp(tablet?44:40));button.setTextSize(tablet?14:13);
        row.addView(button);
    }
    private void waitingCard(){
        strip("history",recoveringWG?"后台保持在线":"离家恢复已安排",recoveringWG?"网络可用后自动重试 WireGuard。":"网络可用后会自动恢复隧道连接。",false);
    }
    private void metrics(){
        LinearLayout stats=a.row();stats.setBackground(a.bg(ui.surface,22,ui.stroke));a.pad(stats,2,shortScreen?4:10);
        String[] titles={"连接时长","接收","发送"},symbols={"time","down","up"};
        for(int i=0;i<3;i++){
            if(i>0){View bar=new View(a);bar.setBackgroundColor(ui.stroke);a.add(stats,bar,1,tablet?54:42);}
            LinearLayout item=a.column();item.setGravity(Gravity.CENTER);
            LinearLayout label=a.row();a.add(label,a.icon(symbols[i],i==1?ui.positive:ui.action),15,15);a.gap(label,4);
            int labelSize=tablet?14:narrow?11:12;
            TextView name=a.text(titles[i],labelSize,ui.sub,false);a.fit(name,10,labelSize);
            label.addView(name,a.lp(AUTO,tablet?23:18,0));
            a.add(item,label,AUTO,AUTO);a.gap(item,shortScreen?2:4);
            int size=tablet?23:a.sw<=340?15:a.sw<=410?16:18;
            readings[i]=a.text("—",size,up?ui.ink:ui.sub,true);readings[i].setGravity(Gravity.CENTER);
            a.fit(readings[i],11,size);a.add(item,readings[i],FULL,tablet?30:24);
            stats.addView(item,a.lp(0,AUTO,i==0?1.06f:1f));
        }
        card(stats,stripHeight(),.34f);
    }
    private LinearLayout section(String title,String link,Runnable action){
        LinearLayout box=a.panel(),header=a.row();
        a.pad(box,a.cardPad,tablet?16:shortScreen?8:a.sh<914?11:15);
        a.grow(header,a.text(title,a.sectionTitle(),ui.ink,true));
        if(action!=null){
            TextView edit=a.text(link,tablet?15:13,ui.action,true);
            a.glyph(edit,"right",ui.action,14,true);a.pad(edit,1,6);
            a.click(edit,action);header.addView(edit);
        }
        a.block(box,header);a.gap(box,3);
        return box;
    }
    private int pathHeight(){return tablet?266:shortScreen?199:a.sh<914?202:226;}
    private void path(){
        LinearLayout box=section("连接路径","编辑配置",a::openConnection);
        LinearLayout steps=new LinearLayout(a){
            private final Paint pen=new Paint(Paint.ANTI_ALIAS_FLAG);
            {
                setOrientation(VERTICAL);setWillNotDraw(false);
                pen.setColor(ui.pick(0xffb8c9ea,0xff475f89));pen.setStrokeWidth(a.dp(1));
                pen.setPathEffect(new DashPathEffect(new float[]{a.dp(3),a.dp(3)},0));
            }
            @Override protected void onDraw(Canvas canvas){
                float x=a.dp(tileSize)*.5f;
                canvas.drawLine(x,getHeight()/6f,x,getHeight()*5/6f,pen);
            }
        };
        boolean ready=up||changingLayer&&phase.contains("DHCP");
        Profile running=effective(p),vx=wgOnly()?p:running;
        String lease=watch.address;
        int slash=watch.network.indexOf('/');
        if(slash>=0)lease+=watch.network.substring(slash);
        for(int i=0;i<names.length;i++){
            int between=tablet?16:narrow?8:small?10:13;
            if(i>0){
                View line=new View(a);line.setBackgroundColor(ui.line);
                LinearLayout.LayoutParams rule=a.lp(FULL,1,0);rule.setMarginStart(a.dp(tileSize+between));
                steps.addView(line,rule);
            }
            LinearLayout stage=a.row(),desc=a.column();a.pad(stage,0,shortScreen?5:7);
            a.add(stage,tile(icons[i],ui.action,ui.soft,false),tileSize,tileSize);a.gap(stage,between);
            TextView name=a.text(names[i],tablet?17:16,ui.ink,true);
            a.fit(name,12,tablet?17:16);a.add(desc,name,FULL,tablet?24:21);a.gap(desc,2);
            String info=i==0?(home?"使用本地 Wi-Fi":running.validWG()?running.v[3]:"填写隧道配置"):
                    i==1?(home?"无需建立二层隧道":"VNI "+vx.v[5]+"  ·  UDP "+vx.v[6]):
                    home?lease:up?address:"连接后获取家庭 IP 地址";
            int font=tablet?14:narrow?11:a.sw<=410?12:13;
            TextView value=a.text(info,font,ui.sub,false);
            if(info.matches("[0-9./]+")){
                a.fit(value,10,font);a.add(desc,value,FULL,tablet?22:18);
            }else{value.setMaxLines(2);value.setEllipsize(TextUtils.TruncateAt.END);a.block(desc,value);}
            a.grow(stage,desc);a.gap(stage,4);
            boolean done=home?i==2:up||i==0&&wgReady||i==1&&ready;
            String state=home?(i==2?"本地分配":"已跳过"):done?(i==2?"已分配":i==1?"转发中":"已握手"):
                    busy&&!checking&&!waiting&&!wgOnly()?(i==0||i==1&&wgReady?"连接中":i==2&&ready?"请求中":"等待"):
                    i==0&&!p.validWG()?"待配置":"待连接";
            TextView badge=a.text(state,tablet?14:narrow?11:12,done?ui.positive:ui.sub,true);
            a.pad(badge,tablet?11:narrow?6:a.sw<=410?8:10,6);
            badge.setBackground(a.bg(done?ui.mint:ui.tint,9,0));stage.addView(badge);
            int target=i==0?WG_PAGE:VX_PAGE;
            a.click(stage,()->a.navigate(target));
            steps.addView(stage,a.lp(FULL,AUTO,1));
        }
        box.addView(steps,a.lp(FULL,AUTO,1));
        if(up){
            a.line(box);a.gap(box,shortScreen?5:9);
            leaseRow(box,"子网掩码",displayed.mask);
            leaseRow(box,"家庭网关",displayed.gateway);
            leaseRow(box,"DHCP DNS",displayed.dns);
            leaseRow(box,"IPv6","limited".equals(ipv6)?"已限制公网直连":"open".equals(ipv6)?"未限制公网直连":"限制状态待确认");
            if("blocked".equals(dns6))leaseRow(box,"IPv6 DNS","已阻止直连");
            if(bridging())leaseRow(box,"热点桥接",HotspotPanel.summary());
            if(encrypted||!dnsWarning.isEmpty()){
                String warning=dnsWarning;
                if(encrypted)warning+=(warning.isEmpty()?"":"\n")+"系统私人 DNS 已启用，可能跳过 DHCP 下发的 DNS。";
                a.gap(box,6);TextView alert=a.text(warning,13,ui.caution,true);
                a.pad(alert,10,9);alert.setBackground(a.bg(ui.amber,12,0));a.block(box,alert);
            }
        }
        card(box,pathHeight(),1);
    }
    private void leaseRow(LinearLayout box,String name,String value){
        LinearLayout entry=a.row();
        a.pad(entry,narrow?0:4,shortScreen?3:4);
        int size=tablet?15:narrow?12:13;
        TextView label=a.text(name,size,ui.sub,false);
        a.add(entry,label,narrow?70:90,AUTO);
        TextView number=a.text(value,size,ui.ink,true);
        number.setGravity(Gravity.END);number.setTextIsSelectable(true);
        number.setLineSpacing(a.dp(2),1);
        a.grow(entry,number);a.block(box,entry);
    }
    private void summary(){
        LinearLayout box=section(conflict?"恢复连接":"家庭网络识别",
                conflict?(waiting?"取消恢复":""):"管理",conflict?(waiting?()->a.service(STOP):null):()->a.navigate(3));
        String title,description,icon;
        if(conflict){title="切换网络";description=p.cellular?"使用移动数据或选择其他 Wi-Fi":"请选择其他 Wi-Fi";icon="network";}
        else{title=p.home.ssid;description="家庭网段 "+p.home.network;icon="wifi";}
        LinearLayout row=a.row(),text=a.column();a.pad(row,0,5);
        a.add(row,tile(icon,ui.action,ui.soft,false),tileSize,tileSize);
        a.gap(row,tablet?16:small?10:13);
        TextView name=a.text(title,tablet?17:15,ui.ink,true);
        name.setSingleLine();name.setEllipsize(TextUtils.TruncateAt.END);a.block(text,name);
        a.gap(text,4);
        TextView note=a.text(description,tablet?14:narrow?11:12,ui.sub,false);
        note.setLineSpacing(a.dp(2),1);a.block(text,note);a.grow(row,text);a.gap(row,5);
        if(home){
            TextView match=a.text("已匹配",tablet?14:narrow?11:13,ui.positive,true);
            a.glyph(match,"check",ui.positive,16,false);row.addView(match);
        }else a.add(row,a.icon("right",ui.sub),17,17);
        a.click(row,()->{if(conflict)internetPanel();else identify();});
        box.addView(row,a.lp(FULL,AUTO,1));
        card(box,tablet?128:shortScreen?92:a.sh<914?99:116,.51f);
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
        if(p.home==null)return "请切换到其他网络再连接。";
        if(!savedNet().equals(watch.network))return "两个网络的地址范围重叠，已暂停连接。";
        if(observed==null)return "无法核实当前 Wi-Fi 身份，已暂停连接。";
        return "Wi-Fi 名称不同，已暂停连接。";
    }
    private void conflictReason(){
        String title=p.home==null?"与上次 DHCP 网段重叠":savedNet().equals(watch.network)?
                "当前 Wi-Fi 与家中网段相同":"当前 Wi-Fi 与家中网段重叠";
        strip("info",title,reason(),true);
    }
    private void comparison(){
        LinearLayout box=section("网络对比","识别详情",this::identify);
        HomeNetwork saved=p.home;
        String[][] lines={
            {"","当前 Wi-Fi",saved!=null?"家庭 Wi-Fi":"上次 DHCP"},
            {"网络名称",observed==null?"":observed.ssid,saved==null?"":saved.ssid},
            {"网段",watch.network,savedNet()}
        };
        int diff=saved==null||!watch.network.equals(savedNet())?2:1;
        for(int i=0;i<lines.length;i++){
            LinearLayout row=a.row();a.pad(row,4,5);
            if(i==diff)row.setBackground(a.bg(ui.amber,9,0));
            if(i>0&&i!=diff&&i!=diff+1)a.line(box);
            for(int j=0;j<3;j++){
                int color=i==diff&&j!=2?ui.caution:i==0||j==0?ui.sub:ui.ink;
                int font=tablet?15:!small?13:narrow?11:12;
                String value=lines[i][j];
                TextView field=a.text(value.isEmpty()&&i!=0?"—":value,font,color,i==diff||j!=0);
                a.fit(field,9,font);
                if(j>0)a.gap(row,3);
                row.addView(field,a.lp(0,tablet?27:21,j==0?(narrow?.71f:.65f):1.16f));
            }
            box.addView(row,a.lp(FULL,AUTO,1));
        }
        card(box,pathHeight(),1);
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
