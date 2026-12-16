package net.droidlan;

import android.app.AlertDialog;
import android.content.*;
import android.graphics.Typeface;
import android.text.InputType;
import android.view.*;
import android.view.inputmethod.InputMethodManager;
import android.widget.*;
import java.util.Arrays;
import static net.droidlan.MainActivity.*;
import static net.droidlan.RouterConfig.*;

/** Local RouterOS setup using the same form values as the tunnel editor. */
public final class RouterWizard {
    private final MainActivity a;
    private final LinearLayout root;
    private final SharedPreferences prefs;
    private final String[] original;
    private final RouterConfig c=new RouterConfig();
    private final EditText[] fields=new EditText[CLIENT];
    private final int edge;
    private final boolean narrow,wide;
    private final Mode mode;
    private final int[] pages;
    private final String draftPrefix;
    private int step;
    private String returnedKey="";
    private ScrollView scroll;
    private LinearLayout body,left,right;
    private TextView warning;
    private static final String[] STEPS={"连接信息","WireGuard","VXLAN","生成 CLI"};

    RouterWizard(MainActivity activity,LinearLayout root,String[] draft,String publicKey){
        this(activity,root,draft,publicKey,"both");
    }
    public RouterWizard(MainActivity activity,LinearLayout root,String[] draft,String publicKey,String mode){
        this.mode=Mode.parse(mode);
        pages=this.mode==Mode.WG_ONLY ? new int[]{0,1,3} :
                this.mode==Mode.VX_ONLY ? new int[]{1,2,3} : new int[]{0,1,2,3};
        draftPrefix=RouterSettings.prefix(this.mode);
        a=activity;this.root=root;
        int width=a.getResources().getConfiguration().screenWidthDp;
        narrow=width<510;wide=width>=860;edge=narrow?16:26;
        original=draft.clone();
        prefs=a.wizardPrefs();
        c.clientKey=publicKey;
        restore();
    }
    private String source(){
        if(mode==Mode.VX_ONLY)return Arrays.toString(Arrays.copyOfRange(original,3,8));
        if(mode==Mode.WG_ONLY)return Arrays.toString(Arrays.copyOf(original,5))+":"+c.clientKey;
        return Arrays.toString(original)+":"+c.clientKey;
    }
    private void restore(){
        boolean resume=source().equals(prefs.getString(draftPrefix+"source",null));
        c.v=original.clone();
        c.existing=!c.v[1].isEmpty();
        RouterSettings.load(c,prefs,mode);
        step=0;returnedKey="";
        if(!resume)return;
        for(int i=0;i<CLIENT;i++)c.set(i,prefs.getString(draftPrefix+"draft"+i,c.value(i)));
        c.firewall=prefs.getBoolean(draftPrefix+"firewall",true);
        c.existing=prefs.getBoolean(draftPrefix+"existing",false);
        returnedKey=prefs.getString(draftPrefix+"returned","");
        step=prefs.getInt(draftPrefix+"step",0);
        if(step<0||step>=pages.length)step=0;
        if(step>0)try{check(pages[step-1]);}catch(Invalid bad){step=0;}
    }
    private void collect(){
        for(int i=0;i<fields.length;i++)if(fields[i]!=null){
            String s=fields[i].getText().toString().trim();
            if(i==1 && !c.existing)returnedKey=s;
            else c.set(i,s);
        }
    }
    void persist(){
        collect();
        SharedPreferences.Editor e=prefs.edit().putString(draftPrefix+"source",source()).putInt(draftPrefix+"step",step)
                .putBoolean(draftPrefix+"existing",c.existing).putBoolean(draftPrefix+"firewall",c.firewall).putString(draftPrefix+"returned",returnedKey);
        for(int i=0;i<CLIENT;i++)e.putString(draftPrefix+"draft"+i,c.value(i));
        e.apply();
    }
    private void forgetDraft(){
        SharedPreferences.Editor e=prefs.edit().remove(draftPrefix+"source").remove(draftPrefix+"step").remove(draftPrefix+"returned")
                .remove(draftPrefix+"existing").remove(draftPrefix+"firewall");
        for(int i=0;i<CLIENT;i++)e.remove(draftPrefix+"draft"+i);
        e.apply();
    }
    private void leave(){
        persist();a.closeRouter(null);
    }
    void back(){
        if(step==0)leave();
        else{collect();step--;render();}
    }
    private void reset(){
        new AlertDialog.Builder(a).setTitle("重新填写向导？")
            .setMessage("清除本次向导草稿，重新带入隧道配置。已保存的连接和本机密钥保持不变。")
            .setNegativeButton("取消",null).setPositiveButton("重新填写",(d,w)->{
                forgetDraft();restore();render();
            }).show();
    }
    private void check(int level){
        String previous=c.v[1];
        if(!c.existing)c.v[1]="";
        try{c.validate(level,mode);}finally{c.v[1]=previous;}
    }
    private void next(){
        collect();
        try{
            check(Math.min(2,pages[step]));
            if(step<pages.length-1){step++;render();persist();return;}
            if(mode!=Mode.VX_ONLY){
                if(!c.existing)c.v[1]=returnedKey;
                c.routerKey();
            }
            Profile saved=new Profile(a);
            if(mode!=Mode.VX_ONLY && !c.clientKey.equals(saved.publicKey())){
                a.toast("本机密钥已改变，请重新进入向导");return;
            }
            RouterSettings.save(prefs,c,mode,saved);
            if(mode==Mode.VX_ONLY)System.arraycopy(original,0,c.v,0,5);
            if(mode==Mode.WG_ONLY)System.arraycopy(original,5,c.v,5,3);
            forgetDraft();a.closeRouter(c.v.clone());
        }catch(Invalid bad){
            warning.setText(bad.getMessage());warning.setVisibility(View.VISIBLE);
            EditText e=bad.field<fields.length?fields[bad.field]:null;
            if(e!=null){
                e.requestFocus();e.setError(bad.getMessage());
                e.post(()->e.requestRectangleOnScreen(new android.graphics.Rect(0,0,e.getWidth(),e.getHeight())));
            }
        }
    }
    private void text(LinearLayout p,String s,int sz,int fg,boolean bold){
        a.block(p,a.text(s,sz,fg,bold));
    }
    private void hint(LinearLayout p,String s){
        a.gap(p,8);TextView label=a.text(s,13,a.ui.sub,false);label.setLineSpacing(a.dp(3),1);a.block(p,label);
    }
    private LinearLayout group(LinearLayout p,String icon,String title){
        LinearLayout panel=a.panel(),head=a.row();
        a.add(head,a.icon(icon,a.ui.action),22,22);a.gap(head,9);a.grow(head,a.text(title,17,a.ui.ink,true));
        a.block(panel,head);a.block(p,panel);a.gap(p,14);return panel;
    }
    private void field(LinearLayout p,int i,String title,String example){
        a.gap(p,15);text(p,title,14,a.ui.sub,true);a.gap(p,6);
        EditText e=new EditText(a);fields[i]=e;
        boolean number=i==2||i==5||i==6||i==7||i==PREFIX||i==PVID||i==LISTEN;
        e.setInputType(number?InputType.TYPE_CLASS_NUMBER:
                InputType.TYPE_CLASS_TEXT|InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS|InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD);
        e.setSingleLine();e.setTextSize(15);e.setTextColor(a.ui.ink);e.setHintTextColor(a.ui.sub);
        e.setHint(example);e.setContentDescription(title);
        e.setText(i==1&&!c.existing?returnedKey:c.value(i));
        e.setBackground(a.bg(a.ui.bg,12,a.ui.stroke));a.pad(e,12,8);
        e.setOnFocusChangeListener((v,on)->e.setBackground(a.bg(on?a.ui.surface:a.ui.bg,12,on?a.ui.action:a.ui.stroke)));
        a.add(p,e,FULL,49);
    }
    private void pair(LinearLayout p,int id1,String label1,String hint1,int id2,String label2,String hint2){
        if(narrow){field(p,id1,label1,hint1);field(p,id2,label2,hint2);return;}
        LinearLayout r=a.row(),l=a.column(),t=a.column();
        a.grow(r,l);a.gap(r,12);a.grow(r,t);
        field(l,id1,label1,hint1);field(t,id2,label2,hint2);a.block(p,r);
    }
    private void mode(LinearLayout p){
        LinearLayout r=a.row();a.gap(p,15);
        for(int i=0;i<2;i++){
            boolean reuse=i==1,chosen=c.existing==reuse;
            if(reuse)a.gap(r,9);
            TextView choice=a.button(reuse?"复用已有接口":"新建接口",chosen?a.ui.surface:a.ui.action,chosen?a.ui.action:a.ui.soft,()->{
                if(reuse!=c.existing){collect();c.existing=reuse;returnedKey="";render();}
            });
            choice.setSelected(chosen);a.grow(r,choice);
        }
        a.block(p,r);
    }
    private void endpoint(){
        LinearLayout host=group(left,"home","家庭路由器");
        hint(host,"填写平板从外网访问 MikroTik 时使用的地址。不要包含 http:// 或端口。");
        field(host,0,"公网 IPv4 或 DDNS 域名","例如 home.example.com");
        pair(host,2,"公网 UDP 端口","51820",LISTEN,"路由器监听端口（可选）","默认与公网相同");
        hint(host,"上级路由做了端口映射时，请填路由器实际监听端口。只需转发 WireGuard 的 UDP 端口。");
        LinearLayout client=group(right,"key","本机 · Android 平板");
        hint(client,"平板会主动发起握手，无需固定公网 IP。向导自动使用这台设备的公钥。");
        a.gap(client,12);
        TextView key=a.text(c.clientKey,14,a.ui.ink,false);key.setTypeface(Typeface.MONOSPACE);key.setTextIsSelectable(true);
        a.pad(key,12,12);key.setBackground(a.bg(a.ui.bg,10,0));a.block(client,key);
        a.gap(client,8);a.block(client,a.button("复制平板公钥",a.ui.action,a.ui.soft,()->a.copy("平板公钥",c.clientKey)));
        hint(client,"向导只生成 RouterOS 7 命令，无需提供路由器密码或任一端的私钥。");
        LinearLayout lookup=group(left,"logs","不确定路由器上的名称？");
        hint(lookup,"在 WinBox 的 Terminal 中粘贴查询命令，查看网桥、接口列表、现有 VXLAN 及 WireGuard 地址和公钥。查询不会更改配置。");
        a.gap(lookup,12);
        a.block(lookup,a.button("复制只读查询命令",a.ui.action,a.ui.soft,()->a.copy("只读查询命令",RouterConfig.INSPECT)));
    }
    private void wireguard(){
        LinearLayout wg=group(left,"wg","路由器上的 WireGuard");
        if(mode==Mode.VX_ONLY){
            hint(wg,"填写已有的 WireGuard 接口和两端地址。请确认平板 Peer 已启用，且其 Allowed Address 包含平板隧道 IP。");
            field(wg,WG,"已有接口名称","wg-droid");
        }else{
            mode(wg);
            hint(wg,c.existing?"已配置接口和隧道地址时使用。核对接口名、监听端口、地址及公钥。此模式会新增一个平板 Peer。":
                "RouterOS 会自动生成密钥。执行脚本后，将终端最后输出的路由器公钥粘回向导。");
            field(wg,WG,c.existing?"已有接口名称":"新接口名称","wg-droid");
            if(c.existing){
                field(wg,1,"路由器 WireGuard 公钥","粘贴 44 位公钥");
                a.gap(wg,10);
                a.block(wg,a.button("复制读取公钥的 CLI",a.ui.action,a.ui.soft,()->{
                    collect();
                    try{a.copy("读取公钥命令",c.showKey());}catch(Invalid bad){fields[WG].setError(bad.getMessage());}
                }));
            }
        }
        LinearLayout ip=group(right,"dhcp","隧道内部地址");
        hint(ip,"两端使用同一独立子网。请避开家庭 LAN 和外出时常用的网络。这里的地址不由 DHCP 分配。");
        pair(ip,3,"平板隧道 IP","10.10.0.2",4,"路由器隧道 IP","10.10.0.1");
        field(ip,PREFIX,"路由器前缀长度","例如 24");
        if(mode==Mode.VX_ONLY)hint(ip,"前缀长度填 1–30，与已有路由器接口地址一致。");
        else hint(ip,"填 1–30，不带斜杠。路由器上此 Peer 的 Allowed Address 自动限定为平板隧道 IP /32。");
        if(mode==Mode.WG_ONLY)firewall(group(left,"wg","WireGuard 防火墙"));
    }
    private void vxlan(){
        LinearLayout vx=group(left,"vx","二层隧道 · VXLAN");
        hint(vx,"路由器本地地址 "+c.v[4]+"，远端 VTEP "+c.v[3]+"。两个地址均来自 WireGuard。");
        field(vx,VX,"新 VXLAN 接口名","vx-droid");
        pair(vx,5,"VNI · 网络标识","100",6,"VXLAN UDP 端口","4789");
        field(vx,7,"平板 TAP MTU","1360");
        hint(vx,"VNI 在路由器上必须唯一。建议平板 MTU 1360，路由器 VXLAN 保持 1500，避免降低家庭网桥 MTU。");
        LinearLayout lan=group(right,"home","接入家庭网桥");
        pair(lan,BRIDGE,"已有 LAN 网桥名","bridge",PVID,"接入 PVID（可选）","普通网桥留空");
        hint(lan,"选择提供 DHCP 的网桥。启用 VLAN 过滤时，填目标接入 VLAN 的 PVID，并确认现有 VLAN 表和 DHCP 已配置。");
        firewall(lan);
    }
    private void firewall(LinearLayout lan){
        a.gap(lan,14);a.line(lan);a.gap(lan,12);
        LinearLayout r=a.row();a.grow(r,a.text("生成 input 放行规则",15,a.ui.ink,true));
        Switch sw=a.switchControl();sw.setContentDescription("生成 input 放行规则");sw.setChecked(c.firewall);
        r.addView(sw);a.block(lan,r);
        LinearLayout controls=a.column();a.block(lan,controls);
        if(mode!=Mode.VX_ONLY)field(controls,WAN,"外网接口列表名称","WAN");
        String traffic=mode==Mode.WG_ONLY?"外网 WireGuard":mode==Mode.VX_ONLY?"来自指定平板隧道 IP 的 VXLAN":"外网 WireGuard 和来自指定平板隧道 IP 的 VXLAN";
        if(mode==Mode.BOTH){
            hint(controls,"在现有 input 规则前放行外网 WireGuard 和隧道内指定平板的 VXLAN。请确认原防火墙拒绝公网 VXLAN。没有 input 规则或 WAN 列表时，脚本会停止，请先配置防火墙或关闭此项自行处理。");
        }else{
            hint(controls,"在已有 input 规则前放行"+traffic+"。");
        }
        controls.setVisibility(c.firewall?View.VISIBLE:View.GONE);
        TextView manual=a.text(mode==Mode.BOTH?"不改防火墙。请手动放行 WireGuard 入口与隧道内 VXLAN，并阻止公网直接访问 VXLAN。":
                "请手动确认 input 链已放行"+traffic+"。",13,a.ui.sub,false);
        manual.setVisibility(c.firewall?View.GONE:View.VISIBLE);a.block(lan,manual);
        sw.setOnCheckedChangeListener((b,on)->{
            c.firewall=on;controls.setVisibility(on?View.VISIBLE:View.GONE);manual.setVisibility(on?View.GONE:View.VISIBLE);
        });
    }
    private String cli(Mode part){
        String old=c.v[1];
        if(!c.existing)c.v[1]="";
        try{return c.script(part);}finally{c.v[1]=old;}
    }
    private void copyButton(LinearLayout panel,String label,String script){
        a.gap(panel,8);
        a.block(panel,a.button(label,a.ui.surface,a.ui.action,()->{persist();a.copy(label,script);}));
    }
    private void review(){
        String cli=cli(mode);
        LinearLayout summary=group(left,"check","确认配置");
        if(mode!=Mode.VX_ONLY)hint(summary,c.v[0]+":"+c.v[2]+"  →  "+c.wg+"  ·  监听 "+c.port());
        hint(summary,"平板 "+c.v[3]+"  →  路由器 "+c.v[4]+"/"+c.prefix);
        if(mode!=Mode.WG_ONLY)hint(summary,c.vx+"  ·  VNI "+c.v[5]+"  ·  UDP "+c.v[6]+"  →  "+c.bridge+
                (c.pvid.isEmpty()?"":"  ·  PVID "+c.pvid));
        if(mode==Mode.VX_ONLY)hint(summary,"复用 "+c.wg+" 和已配置的平板 Peer。两端 IP 仅用于脚本，平板只更新 VNI、VXLAN 端口和 TAP MTU。");
        else hint(summary,(c.existing?"复用 WireGuard，新增平板 Peer。":"新建 WireGuard 和平板 Peer。")+
                (c.firewall?(mode==Mode.BOTH?"在 input 链首新增两条放行规则。":"在 input 链首放行 WireGuard。"):"保留原防火墙。"));
        if(mode==Mode.BOTH){
            copyButton(summary,"复制完整 RouterOS CLI",cli);
            hint(summary,"也可分两次执行，先复制 WireGuard，再复制 VXLAN。");
        }
        if(mode!=Mode.VX_ONLY)copyButton(summary,"复制 WireGuard CLI",mode==Mode.BOTH?cli(Mode.WG_ONLY):cli);
        if(mode!=Mode.WG_ONLY)copyButton(summary,"复制 VXLAN CLI",mode==Mode.BOTH?cli(Mode.VX_ONLY):cli);
        hint(summary,"先备份路由器。将整段粘贴到 WinBox Terminal，建议开启 Safe Mode。脚本只供首次添加，出错后检查已添加的项目，不要重复粘贴。");
        if(mode!=Mode.VX_ONLY)reviewKey();
        LinearLayout code=group(right,"logs","RouterOS CLI 预览");
        a.gap(code,12);
        TextView script=a.text(cli,12,0xffd6e7ff,false);script.setTypeface(Typeface.MONOSPACE);
        script.setTextIsSelectable(true);script.setLineSpacing(a.dp(3),1);
        script.setBackground(a.bg(0xff12223e,12,0));a.pad(script,14,14);
        a.block(code,script);
    }
    private void reviewKey(){
        LinearLayout finish=group(wide?left:right,"key",c.existing?"确认路由器公钥":"回填路由器公钥");
        if(c.existing){
            hint(finish,"生成的脚本会核对已有公钥。执行成功后保存平板配置。");
            a.gap(finish,10);text(finish,c.v[1],13,a.ui.ink,false);
        }else{
            hint(finish,"执行成功后复制终端最后一行的公钥。可以先离开向导，稍后再回填。");
            field(finish,1,"路由器 WireGuard 公钥","粘贴 44 位公钥");
        }
        a.gap(finish,9);
        a.block(finish,a.button("复制读取公钥的 CLI",a.ui.action,a.ui.soft,()->a.copy("读取公钥命令",c.showKey())));
    }
    void render(){
        View focused=a.getCurrentFocus();
        if(focused!=null)a.getSystemService(InputMethodManager.class).hideSoftInputFromWindow(focused.getWindowToken(),0);
        root.removeAllViews();Arrays.fill(fields,null);
        LinearLayout top=a.row();a.pad(top,edge,0);
        String title=mode==Mode.BOTH?"MikroTik 配置向导":mode==Mode.WG_ONLY?"WireGuard 向导":"VXLAN 向导";
        a.grow(top,a.text(title,narrow?18:22,a.ui.ink,true));
        TextView close=a.text("稍后继续",14,a.ui.action,true);a.pad(close,6,12);a.click(close,this::leave);
        top.addView(close);a.add(root,top,FULL,narrow?60:72);
        LinearLayout track=a.row();a.pad(track,edge,0);
        for(int i=0;i<pages.length;i++){
            if(i>0)a.gap(track,6);
            LinearLayout item=a.column();
            View bar=new View(a);bar.setBackground(a.bg(i<=step?a.ui.action:a.ui.stroke,4,0));
            a.add(item,bar,FULL,4);a.gap(item,9);
            String label=mode==Mode.VX_ONLY&&i==0?"已有隧道":STEPS[pages[i]];
            TextView name=a.text((narrow?"":(i+1)+"  ")+label,narrow?12:14,i==step?a.ui.action:a.ui.sub,i==step);
            name.setGravity(Gravity.CENTER);a.block(item,name);a.grow(track,item);
        }
        a.block(root,track);a.gap(root,18);
        scroll=new ScrollView(a);body=a.column();a.pad(body,edge,0);scroll.addView(body);
        root.addView(scroll,a.lp(FULL,0,1));
        left=right=body;
        if(wide){
            LinearLayout columns=a.row();columns.setGravity(Gravity.TOP);a.block(body,columns);
            left=a.column();right=a.column();a.grow(columns,left);a.gap(columns,16);a.grow(columns,right);
        }
        if(pages[step]==0)endpoint();else if(pages[step]==1)wireguard();else if(pages[step]==2)vxlan();else review();
        warning=a.text("",13,a.ui.negative,true);warning.setVisibility(View.GONE);a.pad(warning,edge,8);a.block(root,warning);
        a.line(root);
        LinearLayout footer=a.row();footer.setBackgroundColor(a.ui.surface);a.pad(footer,edge,12);
        footer.addView(a.button(step==0?"返回配置":"上一步",a.ui.action,a.ui.soft,this::back));
        TextView reset=a.text("重填",14,a.ui.sub,true);reset.setGravity(Gravity.CENTER);a.pad(reset,0,12);
        a.click(reset,this::reset);a.grow(footer,reset);
        footer.addView(a.button(step==pages.length-1?"保存到平板":step==pages.length-2?"生成 CLI":"下一步",a.ui.surface,a.ui.action,this::next));
        a.block(root,footer);
    }
}
