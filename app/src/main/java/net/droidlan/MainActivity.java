package net.droidlan;

import android.app.*;
import android.content.*;
import android.content.res.*;
import android.graphics.*;
import android.graphics.drawable.*;
import android.os.*;
import android.text.InputType;
import android.view.*;
import android.widget.*;
import java.util.*;
import static net.droidlan.TunnelService.*;

public final class MainActivity extends Activity {
    Palette ui;
    int sw,sh,edge,toolbarHeight,cardPad;
    boolean small,tablet,wide;
    private NavigationShell shell;
    private Dashboard dashboard;
    private LogPanel logsPanel;
    private AlertDialog sheet;
    private Sheet diagnostics;
    private int checkNumber;
    static final int FULL=-1,AUTO=-2;
    static final int HOTSPOT=5, WG_PAGE=6, VX_PAGE=7;
    private LayerPanel layers;
    private Profile profile;
    private RouterWizard wizard;
    private String wizardMode="both";
    private ProfileControls profiles;
    private boolean vxTab;
    private LinearLayout wgBody,vxBody;
    private TextView wgTab,vxTabButton;
    private LinearLayout root,body;
    private ScrollView scroll;
    private TextView diagnose,diagnoseSub,keyText,save,editorHint;
    private LinearLayout diagnoseRow,applyRow;
    private View applyLine;
    private final EditText[] inputs=new EditText[8];
    private HotspotPanel hotspot;
    HomePanel homePanel;
    private HomeWatch homeWatch;
    private int returnPage;
    private int page;
    private int lastLayer=WG_PAGE;
    private boolean creating;
    private final Runnable repaint=this::refresh;
    private final Runnable apChanged=()->{profile.readBridge();refresh();};

    @Override protected void onCreate(Bundle state){
        ui=new Palette(this);
        setTheme(ui.dark?R.style.AppThemeDark:R.style.AppTheme);
        super.onCreate(state);
        getWindow().setBackgroundDrawable(new ColorDrawable(ui.bg));
        profile=new Profile(this);
        homeWatch=HomeWatch.get(this);
        Configuration config=getResources().getConfiguration();
        sw=config.screenWidthDp;sh=config.screenHeightDp;
        small=sw<390;tablet=sw>=600;wide=sw>=840;
        edge=tablet?24:sw<=340?12:16;
        cardPad=tablet?18:sw<=340?12:14;
        toolbarHeight=tablet?56:50;
        root=column();root.setBackgroundColor(ui.bg);
        root.setOnApplyWindowInsetsListener((v,in)->{
            Insets i=in.getInsets(WindowInsets.Type.systemBars()|WindowInsets.Type.displayCutout()|WindowInsets.Type.ime());
            int maxW=wide?900:tablet?720:620;
            int side=Math.max(0,(v.getWidth()-dp(maxW))/2);
            v.setPadding(side+i.left,i.top,side+i.right,i.bottom);return WindowInsets.CONSUMED;
        });
        setContentView(root);
        int bars=WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS|WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
        getWindow().getInsetsController().setSystemBarsAppearance(ui.dark?0:bars,bars);
        profiles=(ProfileControls)getLastNonConfigurationInstance();
        if(profiles==null)profiles=new ProfileControls();
        if(state!=null && !profile.id.equals(state.getString("profileId")))state=null;
        if(state!=null){
            page=state.getInt("page");returnPage=state.getInt("returnPage");
            vxTab=state.getBoolean("vxTab");lastLayer=state.getInt("lastLayer",WG_PAGE);
        }
        if(state==null&&LocalApService.OPEN.equals(getIntent().getAction()))page=HOTSPOT;
        show(page);
        if(state!=null&&page==3&&state.containsKey("pendingCheck"))checkSheet(state.getInt("pendingCheck"));
        if(state!=null&&scroll!=null&&state.getInt("scrollY")>0){
            ScrollView oldPage=scroll;
            int offset=state.getInt("scrollY");
            oldPage.post(()->oldPage.scrollTo(0,offset));
        }
        if(state!=null && page==1 && state.containsKey("draft")){
            String[] draft=state.getStringArray("draft");
            for(int i=0;i<8;i++) inputs[i].setText(draft[i]);
        }
        if(state!=null && state.getBoolean("wizard") && page==1)openRouter(state.getString("wizardMode","both"));
        profiles.attach(this);
        if(profile.publicKey().isEmpty())generate();
    }
    @Override public Object onRetainNonConfigurationInstance(){return profiles;}
    @Override protected void onDestroy(){
        if(sheet!=null)sheet.dismiss();
        if(homePanel!=null)homePanel.detach();profiles.detach();super.onDestroy();
    }
    @Override protected void onNewIntent(Intent intent){
        super.onNewIntent(intent);
        if(profile.cellular&&LocalApService.OPEN.equals(intent.getAction())){
            if(wizard!=null){wizard.persist();closeRouter(null);}
            navigate(HOTSPOT);
        }
    }
    @Override protected void onActivityResult(int request,int result,Intent data){
        super.onActivityResult(request,result,data);
        if(result==RESULT_OK&&data!=null&&request>=ProfileControls.OPEN&&request<=ProfileControls.PLAIN)
            profiles.file(request,data.getData());
    }
    void reloadProfile(){
        profile=new Profile(this);fault="";wizard=null;show(page);homeWatch.refresh();
    }
    SharedPreferences wizardPrefs(){return profile.wizard(this);}
    private void manage(Runnable action){
        if(busy){toast("请先断开当前连接");return;}
        if(creating){toast("请等待密钥生成完成");return;}
        if(page==1&&dirty()){toast("请先保存当前修改，再管理配置");return;}
        action.run();
    }
    @Override protected void onSaveInstanceState(Bundle state){
        super.onSaveInstanceState(state);state.putInt("page",page);
        state.putString("profileId",profile.id);state.putBoolean("vxTab",vxTab);
        state.putInt("returnPage",returnPage);state.putInt("lastLayer",lastLayer);
        state.putString("wizardMode",wizardMode);
        if(diagnostics!=null&&diagnostics.dialog.isShowing())state.putInt("pendingCheck",checkNumber);
        if(scroll!=null&&wizard==null)state.putInt("scrollY",scroll.getScrollY());
        if(page==1){
            if(wizard!=null){wizard.persist();state.putBoolean("wizard",true);}
            state.putStringArray("draft",draft());
        }
    }
    @Override protected void onStart(){
        super.onStart();listener=repaint;LocalApService.listener=apChanged;homeWatch.listen(repaint);
        TunnelService.repairIfInterrupted(this,profile);
        if(dashboard!=null&&!address.isEmpty())dashboard.checkNotificationSettings();
        apChanged.run();
    }
    @Override protected void onPause(){if(wizard!=null)wizard.persist();super.onPause();}
    @Override protected void onStop(){
        if(LocalApService.listener==apChanged)LocalApService.listener=null;
        homeWatch.remove(repaint);if(listener==repaint)listener=null;super.onStop();
    }
    @Override public void onBackPressed(){
        if(wizard!=null){wizard.back();return;}
        if(page!=0)navigate(page==1?returnPage:0);else super.onBackPressed();
    }
    void cycleTheme(){
        int next=ui.next();
        getSharedPreferences("display",0).edit().putInt(Palette.KEY,next).apply();
        toast(next==0?"自动 · 跟随系统":Palette.NAMES[next]+"模式");
        recreate();
    }
    void showProfiles(){
        if(creating){toast("请等待密钥生成完成");return;}
        if(page==1&&dirty()){toast("请先保存当前修改，再切换配置");return;}
        profiles.manage();
    }
    String profileName(){return profile.name();}
    int lastLayerPage(){return lastLayer;}
    HomeNetwork.State watchState(){return homeWatch.state;}
    int widthAvailable(){return Math.min(sw,wide?900:tablet?720:620)-edge*2;}
    int sectionTitle(){return tablet?16:15;}
    int gapSize(){return tablet?14:10;}
    void fit(TextView t,int min,int max){
        t.setSingleLine();t.setHorizontallyScrolling(false);t.setEllipsize(android.text.TextUtils.TruncateAt.END);
        t.setAutoSizeTextTypeUniformWithConfiguration(min,max,1,android.util.TypedValue.COMPLEX_UNIT_SP);
    }
    void glyph(TextView label,String name,int color,int size,boolean after){
        Drawable d=icon(name,color).glyph(dp(size));
        label.setCompoundDrawablePadding(dp(5));
        label.setCompoundDrawables(after?null:d,null,after?d:null,null);
    }
    Switch switchControl(){
        Switch toggle=new Switch(this);
        int[][] states={{android.R.attr.state_checked},{}};
        GradientDrawable track=bg(ui.tint,15,0);
        track.setSize(dp(46),dp(27));track.setPadding(dp(3),dp(3),dp(3),dp(3));
        GradientDrawable thumb=bg(0xffffffff,12,0);thumb.setSize(dp(21),dp(21));
        toggle.setTrackDrawable(track);toggle.setThumbDrawable(new InsetDrawable(thumb,0,dp(3),0,dp(3)));
        toggle.setTrackTintList(new ColorStateList(states,new int[]{
                ui.active,ui.pick(0xffd6d6dc,0xff3a3a3c)}));
        toggle.setThumbTintList(ColorStateList.valueOf(0xffffffff));
        toggle.setSwitchMinWidth(dp(46));toggle.setMinimumHeight(dp(40));toggle.setSplitTrack(false);
        return toggle;
    }
    int dp(int n){return Math.round(n*getResources().getDisplayMetrics().density);}
    LinearLayout column(){LinearLayout l=new LinearLayout(this);l.setOrientation(LinearLayout.VERTICAL);return l;}
    LinearLayout row(){LinearLayout l=new LinearLayout(this);l.setGravity(Gravity.CENTER_VERTICAL);return l;}
    LinearLayout.LayoutParams lp(int w,int h,float weight){
        return new LinearLayout.LayoutParams(w>0?dp(w):w,h>0?dp(h):h,weight);
    }
    void add(LinearLayout p,View v,int w,int h){p.addView(v,lp(w,h,0));}
    void grow(LinearLayout p,View v){p.addView(v,lp(0,AUTO,1));}
    void pad(View v,int x,int y){v.setPadding(dp(x),dp(y),dp(x),dp(y));}
    void gap(LinearLayout l,int n){add(l,new Space(this),n,n);}
    GradientDrawable bg(int color,int radius,int border){
        GradientDrawable d=new GradientDrawable();d.setColor(color);d.setCornerRadius(dp(radius));
        if(border!=0)d.setStroke(Math.max(1,dp(1)),border);return d;
    }
    void click(View v,Runnable run){
        v.setOnClickListener(x->run.run());v.setFocusable(true);
        v.setForeground(new RippleDrawable(ColorStateList.valueOf(ui.pick(0x18007aff,0x280a84ff)),null,bg(ui.surface,12,0)));
    }
    TextView text(String s,int size,int color,boolean bold){
        TextView t=new TextView(this);t.setText(s);t.setTextColor(color);t.setTextSize(size);
        t.setIncludeFontPadding(false);t.setGravity(Gravity.CENTER_VERTICAL);
        if(bold)t.setTypeface(Typeface.create(Typeface.SANS_SERIF,size>=16?700:600,false));
        return t;
    }
    TextView button(String s,int fg,int color,Runnable run){
        boolean solid=color==ui.action&&fg==ui.surface;
        TextView t=text(s,14,solid?0xffffffff:fg,true);t.setGravity(Gravity.CENTER);t.setMinHeight(dp(40));
        t.setBackground(bg(solid?ui.primary:color,10,0));pad(t,sw<370?10:14,7);click(t,run);return t;
    }
    TextView pillButton(String s,int fg,int color,Runnable run){
        boolean solid=color==ui.action&&fg==ui.surface;
        TextView t=text(s,13,solid?0xffffffff:fg,true);t.setGravity(Gravity.CENTER);t.setMinHeight(dp(34));
        t.setBackground(bg(solid?ui.primary:color,17,0));pad(t,14,6);click(t,run);return t;
    }
    TextView badge(String s,int fg,int bgColor){
        TextView t=text(s,11,fg,true);
        t.setBackground(bg(bgColor,6,0));
        pad(t,7,3);
        return t;
    }
    FrameLayout iconBadge(String iconName,int bgColor){
        FrameLayout tile=new FrameLayout(this);
        tile.setBackground(bg(bgColor,7,0));
        tile.addView(icon(iconName,0xffffffff),new FrameLayout.LayoutParams(dp(15),dp(15),Gravity.CENTER));
        return tile;
    }
    LinearLayout sectionHeader(LinearLayout parent,String title,String link,Runnable action){
        LinearLayout head=row();
        head.setPadding(dp(4),dp(12),dp(4),dp(6));
        grow(head,text(title,12,ui.muted,true));
        if(link!=null&&!link.isEmpty()){
            if(action!=null){
                TextView right=text(link,12,ui.action,true);
                glyph(right,"right",ui.action,12,true);pad(right,2,3);
                click(right,action);head.addView(right);
            }else{
                head.addView(text(link,12,ui.muted,false));
            }
        }
        block(parent,head);
        return head;
    }
    LinearLayout panel(){
        LinearLayout l=column();l.setBackground(bg(ui.surface,14,ui.stroke));pad(l,cardPad,13);return l;
    }
    LinearLayout groupCard(){
        LinearLayout l=column();l.setBackground(bg(ui.surface,14,ui.stroke));return l;
    }
    void line(LinearLayout p){View v=new View(this);v.setBackgroundColor(ui.line);add(p,v,FULL,1);}
    void insetLine(LinearLayout p,int startDp){
        View v=new View(this);v.setBackgroundColor(ui.line);
        LinearLayout.LayoutParams params=lp(FULL,1,0);params.setMarginStart(dp(startDp));
        p.addView(v,params);
    }
    void block(LinearLayout p,View v){add(p,v,FULL,AUTO);}
    Artwork icon(String n,int c){return new Artwork(this,n,c);}
    void openSettings(){if(page!=1)openConnection();}
    void openConnection(){
        if(page==1){navigate(returnPage);return;}
        if(page==WG_PAGE||page==VX_PAGE)vxTab=page==VX_PAGE;
        returnPage=page;show(1);
    }
    LinearLayout groupedRow(LinearLayout card,boolean divider,String iconName,int badgeColor,
            String titleText,String subText,View trailing,Runnable onClick){
        if(divider)insetLine(card,iconName==null?14:53);
        LinearLayout r=row();pad(r,14,11);
        if(iconName!=null){add(r,iconBadge(iconName,badgeColor),28,28);gap(r,11);}
        LinearLayout textCol=column();
        TextView titleView=text(titleText,14,ui.ink,true);
        if(onClick!=null)titleView.setOnClickListener(x->onClick.run());
        block(textCol,titleView);
        if(subText!=null&&!subText.isEmpty()){
            gap(textCol,2);
            TextView sub=text(subText,12,ui.sub,false);
            sub.setLineSpacing(dp(1),1.05f);
            block(textCol,sub);
        }
        grow(r,textCol);
        if(trailing!=null){gap(r,8);r.addView(trailing);}
        else if(onClick!=null){gap(r,6);add(r,icon("right",ui.muted),13,13);}
        if(onClick!=null)click(r,onClick);
        block(card,r);
        return r;
    }

    private void configurationPage(){
        sectionHeader(body,"当前配置 · "+profile.name(),null,null);
        LinearLayout cfgCard=groupCard();
        groupedRow(cfgCard,false,"settings",ui.primary,"编辑配置","WireGuard · VXLAN · 本机密钥与 CLI",null,this::openConnection);
        groupedRow(cfgCard,true,"vx",ui.indigo,"MikroTik 配置向导","生成 RouterOS 7 只读查询与写入 CLI 脚本",null,()->{
            openConnection();openRouter("both");
        });
        applyLine=new View(this);applyLine.setBackgroundColor(ui.line);
        LinearLayout.LayoutParams alp=lp(FULL,1,0);alp.setMarginStart(dp(53));cfgCard.addView(applyLine,alp);
        applyRow=groupedRow(cfgCard,false,"refresh",ui.orange,"应用并重连","已保存的新隧道参数待重连后生效",
                badge("待应用",ui.caution,ui.amber),this::confirmApply);
        block(body,cfgCard);

        sectionHeader(body,"家庭网络",null,null);
        homePanel=new HomePanel(this,profile,body);
        SystemLink.settings(this,body);

        sectionHeader(body,"诊断与版本",null,null);
        LinearLayout maint=groupCard();
        Runnable runDiag=()->{
            if(busy){toast("请先断开当前连接");return;}
            checkSheet(finishedChecks);service(CHECK);
        };
        diagnose=text("环境检测",14,ui.ink,true);
        diagnose.setOnClickListener(x->runDiag.run());
        diagnoseSub=text("检查 Root、WireGuard、TAP 与清理隧道残留",12,ui.sub,false);
        diagnoseRow=row();pad(diagnoseRow,14,11);
        add(diagnoseRow,iconBadge("pulse",ui.teal),28,28);gap(diagnoseRow,11);
        LinearLayout diagText=column();block(diagText,diagnose);gap(diagText,2);block(diagText,diagnoseSub);
        grow(diagnoseRow,diagText);gap(diagnoseRow,6);add(diagnoseRow,icon("right",ui.muted),13,13);
        click(diagnoseRow,runDiag);
        block(maint,diagnoseRow);

        groupedRow(maint,true,"refresh",ui.muted,"检查更新","Droid LAN "+AppUpdate.version(this),null,()->UpdatePanel.open(this));
        block(body,maint);
    }

    private void checkSheet(int completed){
        checkNumber=completed;
        diagnostics=sheet("环境检测");
        diagnostics.note("pulse","正在等待设备自检结果…",ui.action,ui.soft);
        diagnostics.paragraph("检测需要 Root 权限。可以先关闭此窗口，随后在日志中查看结果。");
        diagnostics.show();
        checkProgress();
    }
    private void checkProgress(){
        if(diagnostics==null||!diagnostics.dialog.isShowing()||finishedChecks==checkNumber)return;
        Sheet result=diagnostics;diagnostics=null;result.body.removeAllViews();
        if(!checkResult.isEmpty()&&fault.isEmpty()){
            result.note("check",checkResult,ui.positive,ui.mint);
            if(checkResult.startsWith("残留")){
                result.actions("查看日志",()->navigate(2),"完成",()->{},false);
                return;
            }
            result.field("Root 权限","已授权");
            result.field("WireGuard","模块可用");
            result.field("TUN/TAP","设备节点存在");
            result.field("DHCP 客户端","udhcpc 可用");
            result.field("原生组件","自检通过");
        }else{
            result.note("info",fault.isEmpty()?"检测已取消":fault,ui.caution,ui.amber);
        }
        gap(result.body,12);
        block(result.body,button("清理隧道残留",ui.action,ui.soft,()->{
            if(busy){toast("请先断开当前连接");return;}
            checkSheet(finishedChecks);service(REPAIR);
        }));
        result.paragraph("仅清理可确认归属的异常退出残留。");
        result.actions("查看日志",()->navigate(2),"完成",()->{},false);
    }
    void show(int tab){
        if(tab==4||tab==HOTSPOT&&!profile.cellular)tab=0;
        if(tab==WG_PAGE||tab==VX_PAGE)lastLayer=tab;
        if(homePanel!=null)homePanel.detach();
        if(sheet!=null){sheet.dismiss();sheet=null;}
        page=tab;layers=null;root.removeAllViews();
        diagnostics=null;keyText=null;diagnose=null;diagnoseSub=null;diagnoseRow=null;applyRow=null;applyLine=null;
        hotspot=null;homePanel=null;dashboard=null;logsPanel=null;
        shell=new NavigationShell(this,tab);
        add(root,shell,FULL,FULL);
        scroll=new ScrollView(this);scroll.setVerticalScrollBarEnabled(false);
        scroll.setFillViewport(true);
        body=column();
        body.setPadding(dp(edge),dp(10),dp(edge),dp(18));
        scroll.addView(body,new ScrollView.LayoutParams(FULL,AUTO));shell.content(scroll);
        if(tab==0)dashboard=new Dashboard(this,body,profile,homeWatch);
        else if(tab==WG_PAGE||tab==VX_PAGE)layers=new LayerPanel(this,body,profile,homeWatch,tab==WG_PAGE);
        else if(tab==1)settings();
        else if(tab==3)configurationPage();
        else if(tab==HOTSPOT)hotspot=new HotspotPanel(this,profile,body);
        else logsPanel=new LogPanel(this,body);
        refresh();
    }
    void navigate(int to){
        if(page==to){scroll.smoothScrollTo(0,0);return;}
        if(page==1&&dirty()){
            confirm("配置还没保存","离开后会丢失本次修改。","继续编辑","放弃修改",()->show(to));return;
        }
        show(to);
    }
    void pairing(){
        if(profile.publicKey().isEmpty()){toast("请先生成本机密钥");return;}
        String[] v=profile.v;
        String settings="WireGuard\n平板公钥\n"+profile.publicKey()+
                "\n\n平板 Allowed Address    "+v[3]+"/32"+
                "\n路由器隧道地址    "+v[4]+
                "\n\nVXLAN\n本地地址    "+v[4]+"\n远端 VTEP    "+v[3]+
                "\nVNI    "+v[5]+"     UDP    "+v[6]+"\n平板 MAC    "+profile.mac()+
                "\n\n将 VXLAN 接口加入提供 DHCP 的家庭网桥。只允许隧道内对端访问 VXLAN。";
        new AlertDialog.Builder(this).setTitle(profile.valid()?"路由器端参数":"路由器端参数 · 示例地址")
            .setMessage(settings).setNegativeButton("关闭",null)
            .setPositiveButton("复制参数",(d,w)->copy("路由器参数",settings)).show();
    }
    void identity(LinearLayout p,boolean editable){
        LinearLayout box=panel(),head=row();
        add(head,iconBadge("key",ui.primary),24,24);gap(head,8);grow(head,text("本机公钥",15,ui.ink,true));
        TextView copyBtn=text("复制",13,ui.action,true);pad(copyBtn,6,4);
        click(copyBtn,()->copy("本机公钥",profile.publicKey()));head.addView(copyBtn);block(box,head);
        gap(box,8);keyText=text("",12,ui.ink,false);keyText.setTypeface(Typeface.MONOSPACE);
        keyText.setTextIsSelectable(true);block(box,keyText);
        gap(box,8);block(box,text("将此公钥添加到家里路由器的 WireGuard 对等端。",12,ui.sub,false));
        if(editable){
            gap(box,8);block(box,text("TAP MAC   "+profile.mac(),12,ui.sub,false));
            gap(box,10);block(box,button("重新生成密钥",ui.negative,ui.negativeBg,this::confirmGenerate));
        }
        block(p,box);
    }
    void confirmGenerate(){
        if(busy||creating){toast("当前无法更换密钥");return;}
        confirm("更换本机密钥？","旧私钥将被覆盖，路由器也需要更新对等端公钥。","取消","更换",()->generate(true));
    }
    void generate(){generate(false);}
    void generate(boolean replace){
        creating=true;
        final Profile target=profile;
        new Thread(()->{
            try{if(replace)target.generate();else target.ensureIdentity();log("已生成本机密钥，私钥已加密保存");}
            catch(Exception ex){log("密钥生成失败 · "+ex.getClass().getSimpleName());}
            runOnUiThread(()->{creating=false;refresh();});
        }).start();
    }
    void field(LinearLayout p,int i){
        gap(p,11);block(p,text(Profile.labels[i],12,ui.sub,true));gap(p,5);
        EditText e=new EditText(this);inputs[i]=e;e.setTextSize(14);e.setTextColor(ui.ink);e.setHintTextColor(ui.muted);
        e.setSingleLine();e.setInputType(i==0||i==1||i==3||i==4?
            InputType.TYPE_CLASS_TEXT|InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS|InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD:InputType.TYPE_CLASS_NUMBER);
        e.setHint(i==0?"例如 home.example.com":i==1?"粘贴路由器的 WireGuard 公钥":Profile.defaults[i]);
        e.setText(profile.v[i]);e.setBackground(bg(ui.bg,9,ui.stroke));pad(e,11,8);
        e.setOnFocusChangeListener((v,active)->e.setBackground(bg(active?ui.surface:ui.bg,9,active?ui.action:ui.stroke)));
        add(p,e,FULL,44);
    }
    void pair(LinearLayout p,int a,int b){
        if(widthAvailable()<330){field(p,a);field(p,b);return;}
        LinearLayout r=row(),l=column(),t=column();grow(r,l);gap(r,10);grow(r,t);field(l,a);field(t,b);block(p,r);
    }
    private void routerButtons(LinearLayout panel,RouterConfig.Mode mode){
        boolean vx=mode==RouterConfig.Mode.VX_ONLY;
        String name=vx?"VXLAN":"WireGuard";
        gap(panel,12);
        block(panel,button("复制 "+name+" CLI",ui.surface,ui.action,()->copyRouterCli(mode,name)));
        gap(panel,8);
        block(panel,button(name+" 配置向导与 CLI",ui.action,ui.soft,()->openRouter(vx?"vx":"wg")));
    }
    private void copyRouterCli(RouterConfig.Mode mode,String name){
        if(!profile.id.equals(Profile.selected(this))){reloadProfile();return;}
        boolean vx=mode==RouterConfig.Mode.VX_ONLY;
        if(!vx&&creating){toast("请等待本机密钥生成完成");return;}
        String[] current=draft();
        for(int i=vx?3:0;i<(vx?8:5);i++){
            if(!current[i].equals(profile.v[i])){
                toast("请先保存 "+(i<5?"WireGuard":"VXLAN")+" 的修改，再复制 CLI");
                return;
            }
        }
        try{
            String script=RouterSettings.script(profile,wizardPrefs(),mode);
            copy(name+" CLI",script);
        }catch(RouterConfig.Invalid invalid){
            toast(invalid.getMessage());
        }
    }
    void openRouter(){openRouter("both");}
    void openRouter(String mode){
        if(creating||profile.publicKey().isEmpty()){toast("请先生成本机密钥");return;}
        wizardMode=mode;wizard=new RouterWizard(this,root,draft(),profile.publicKey(),mode);
        wizard.render();
    }
    void closeRouter(String[] applied){
        String[] fields=applied==null?draft():applied;
        wizard=null;
        show(1);
        for(int i=0;i<fields.length;i++)inputs[i].setText(fields[i]);
        if(applied!=null)save(wizardMode);
    }
    private void selectSection(boolean vx){
        vxTab=vx;wgBody.setVisibility(vx?View.GONE:View.VISIBLE);vxBody.setVisibility(vx?View.VISIBLE:View.GONE);
        wgTab.setBackground(vx?null:bg(ui.surface,8,0));wgTab.setTextColor(vx?ui.sub:ui.ink);
        vxTabButton.setBackground(vx?bg(ui.surface,8,0):null);vxTabButton.setTextColor(vx?ui.ink:ui.sub);
        wgTab.setSelected(!vx);vxTabButton.setSelected(vx);
        editorState();
    }
    private boolean live(){return busy&&!checking&&!waiting;}
    private void editorState(){
        boolean online=live();
        save.setText(online?"应用":vxTab?"保存 VXLAN":"保存 WireGuard");
        editorHint.setVisibility(online?View.VISIBLE:View.GONE);
        if(online){
            boolean pending=transportChanged(this,profile);
            editorHint.setText(restarting?"正在重新连接…":pending?"已保存。点「应用」重新连接。":
                    "两页一起应用，可选择稍后重连。");
            editorHint.setTextColor(pending?ui.caution:ui.sub);
            editorHint.setBackground(bg(pending?ui.amber:ui.tint,10,0));
        }
    }
    void settings(){
        LinearLayout title=row();TextView back=text("返回",15,ui.action,true);
        glyph(back,"back",ui.action,16,false);pad(back,0,6);click(back,()->navigate(returnPage));grow(title,back);
        save=pillButton("保存配置",ui.surface,ui.action,()->save(live()?"both":vxTab?"vx":"wg"));
        title.addView(save);block(body,title);gap(body,10);

        // Surge segmented bar
        LinearLayout tabs=row();
        tabs.setBackground(bg(ui.surface2,10,0));pad(tabs,3,3);
        wgTab=text("WireGuard",13,ui.ink,true);wgTab.setGravity(Gravity.CENTER);wgTab.setMinHeight(dp(32));
        vxTabButton=text("VXLAN",13,ui.sub,true);vxTabButton.setGravity(Gravity.CENTER);vxTabButton.setMinHeight(dp(32));
        click(wgTab,()->selectSection(false));click(vxTabButton,()->selectSection(true));
        grow(tabs,wgTab);gap(tabs,3);grow(tabs,vxTabButton);block(body,tabs);gap(body,12);

        editorHint=text("",12,ui.sub,false);pad(editorHint,12,9);
        LinearLayout.LayoutParams hint=lp(FULL,AUTO,0);hint.bottomMargin=dp(10);body.addView(editorHint,hint);
        wgBody=column();vxBody=column();block(body,wgBody);block(body,vxBody);

        LinearLayout wg=panel();block(wg,text("WireGuard 加密隧道",16,ui.ink,true));
        field(wg,0);field(wg,2);field(wg,1);pair(wg,3,4);
        routerButtons(wg,RouterConfig.Mode.WG_ONLY);
        LinearLayout wgExtra=column();identity(wgExtra,true);
        section(wgBody,wg,wgExtra);

        LinearLayout vx=panel();block(vx,text("VXLAN 二层隧道",16,ui.ink,true));
        pair(vx,5,6);field(vx,7);gap(vx,10);
        block(vx,text("两端的 VNI 和 VXLAN 端口需一致。TAP MTU 建议 1360。",12,ui.sub,false));
        routerButtons(vx,RouterConfig.Mode.VX_ONLY);
        LinearLayout scope=panel();block(scope,text("连接顺序与路由",15,ui.ink,true));gap(scope,8);
        block(scope,text("WireGuard → VXLAN → DHCP。获取地址后通过家庭网关上网。",13,ui.sub,false));
        gap(scope,10);block(scope,text("TAP MAC   "+profile.mac(),12,ui.sub,false));
        section(vxBody,vx,scope);selectSection(vxTab);

        LinearLayout tools=groupCard();
        groupedRow(tools,false,"vx",ui.indigo,"MikroTik 完整向导","一起配置两段隧道，生成 RouterOS CLI",null,this::openRouter);
        groupedRow(tools,true,"logs",ui.primary,"查看路由器端参数","复制手动配置所需的公钥、IP、VNI 与 MAC",null,this::pairing);
        groupedRow(tools,true,"copy",ui.purple,"导入配置","支持加密 .dlan 或普通 .json",null,()->manage(()->profiles.pick(ProfileControls.OPEN)));
        groupedRow(tools,true,"up",ui.teal,"导出全部","导出全部配置为加密备份或 JSON",null,()->manage(profiles::exportMenu));
        block(body,tools);
    }
    private void section(LinearLayout parent,LinearLayout form,LinearLayout extra){
        if(wide){
            LinearLayout columns=row();columns.setGravity(Gravity.TOP);block(parent,columns);
            grow(columns,form);gap(columns,14);grow(columns,extra);
        }else{block(parent,form);gap(parent,12);block(parent,extra);}
        gap(parent,12);
    }
    String[] draft(){
        String[] fields=new String[8];for(int i=0;i<8;i++)fields[i]=inputs[i].getText().toString().trim();return fields;
    }
    boolean dirty(){return !Arrays.equals(draft(),profile.v);}
    void save(String mode){
        if(restarting){toast("正在应用配置，请稍候");return;}
        if(!profile.id.equals(Profile.selected(this))){reloadProfile();return;}
        Profile p=new Profile(this);String[] values=draft();
        boolean wg=!mode.equals("vx"),vx=!mode.equals("wg");
        if(wg)System.arraycopy(values,0,p.v,0,5);
        if(vx)System.arraycopy(values,5,p.v,5,3);
        for(int i:new int[]{0,2,1,3,4,5,6,7}){
            if(i<5?!wg:!vx)continue;
            String message=p.error(i);
            if(message!=null){selectSection(i>=5);inputs[i].requestFocus();inputs[i].setError(message);toast(message);return;}
        }
        if(wg)RouterSettings.preserveTarget(wizardPrefs(),profile);
        try{p.save();}catch(IllegalStateException error){toast("配置保存失败");return;}
        profile=p;if(!busy)fault="";
        editorState();
        String what=wg&&vx?"隧道":wg?"WireGuard":"VXLAN";
        log(profile.name()+" · "+what+" 配置已保存");
        if(dirty()){
            selectSection(wg);
            toast(what+" 已保存，另一页还有未保存的修改");return;
        }
        if(live()){
            if(transportChanged(this,p))confirmApply();
            else toast("配置已保存，当前连接无需重连");
            return;
        }
        toast(what+" 配置已保存");
        if(wg&&vx)show(0);
        else if(!wg&&!p.valid())selectSection(false);
    }
    boolean canApply(Profile target){
        if(sharedIsolated){toast("请先关闭系统热点并结束隔离");return false;}
        String problem=TunnelService.connectionProblem(this,target);
        if(problem.isEmpty())return true;
        toast(problem);return false;
    }
    void confirmApply(){confirmApply(false);}
    void confirmApply(boolean enableShared){
        if(sharedIsolated){toast("请先关闭系统热点并结束隔离");return;}
        Sheet dialog=sheet("应用隧道配置？");
        dialog.paragraph(wgOnly()&&!enableShared?"应用后仅重新连接 WireGuard，指定网段经 WG，其他流量沿用当前网络。":
                "立即应用会短暂断网，重新建立 WireGuard、VXLAN 并获取 DHCP 地址。稍后应用可保留当前连接。");
        if(localSelected(profile))dialog.paragraph("请先断开专用热点终端。重连时系统可能临时分配本地地址，待桥接就绪后再让终端接入隔离测试网。");
        else if(bridging()&&effective(profile).localBridge)dialog.paragraph("应用时会停止本次桥接使用的专用热点。");
        else if(enableShared||bridging())dialog.paragraph("重连期间热点可能恢复移动网络共享。请先断开热点终端，待桥接通过检查后再接入。");
        dialog.actions("稍后应用",()->{},"应用并重连",()->{
            Profile target=new Profile(this);
            if(!live()||restarting)return;
            if(wgOnly()&&!enableShared){
                if(!target.validWG()||target.publicKey().isEmpty()){toast("请先补全 WireGuard 配置");return;}
            }else if(!canApply(target))return;
            if(enableShared&&target.sharedBridge()){
                HotspotCheck.checkShared(this,()->{
                    if(live()&&!restarting)TunnelService.applyShared(this,target);
                });
            }else service(RECONNECT);
        },false);
        dialog.show();
    }
    void copy(String name,String s){
        if(s.isEmpty()){toast("暂无可复制内容");return;}
        getSystemService(ClipboardManager.class).setPrimaryClip(ClipData.newPlainText(name,s));toast("已复制"+name);
    }
    void toast(String s){Toast.makeText(this,s,Toast.LENGTH_SHORT).show();}
    void service(String action){TunnelService.send(this,action);}
    void toggle(){
        if(sharedIsolated){confirmDisconnect();return;}
        if(atHome()){dashboard.identify();return;}
        if((!busy||waiting)&&!HomeWatch.warning(homeWatch.state).isEmpty()){homeWatch.refresh();return;}
        if(wgOnly()){toggleVx();return;}
        if(busy){
            if(!address.isEmpty()&&!restarting)confirmDisconnect();
            else service(STOP);
            return;
        }
        requestStart();
    }
    void toggleWg(){
        if(busy){
            if(!changingLayer&&!restarting&&(wgOnly()||!address.isEmpty()))confirmDisconnect();
        }else if(!atHome()&&HomeWatch.warning(homeWatch.state).isEmpty())requestStart(true);
    }
    void toggleVx(){
        if(changingLayer||restarting||bridging())return;
        if(wgOnly()){
            if(!profile.valid()){openConnection();return;}
            if(wgChanged(this,profile)){confirmApply();return;}
            service(VX_START);
        }else if(!address.isEmpty())service(VX_STOP);
    }
    void confirmDisconnect(){
        if(sharedIsolated){
            confirm("结束热点隔离？","请先关闭系统热点。解除隔离后，仍连接的终端可能通过手机使用移动数据。","继续隔离","结束隔离",()->releaseIsolation(this));
            return;
        }
        confirm("断开连接？",(wgOnly()?"将断开 WireGuard。":"将释放家庭 DHCP 地址，断开 VXLAN 和 WireGuard 并恢复原网络。")+"手动断开后，本次离家不再自动恢复。"+(!bridging()?"":effective(profile).localBridge?" 将停止本次桥接使用的专用热点。":" 热点将恢复系统共享，可能消耗移动流量。"),"保持连接","断开连接",()->{if(sharedIsolated)confirmDisconnect();else if(busy)service(STOP);});
    }
    void confirm(String title,String message,String cancel,String ok,Runnable yes){
        Sheet modal=sheet(title);
        modal.paragraph(message);modal.actions(cancel,()->{},ok,yes,true);modal.show();
    }
    Sheet sheet(String title){
        if(sheet!=null)sheet.dismiss();
        Sheet panel=new Sheet(this,title);
        sheet=panel.dialog;
        return panel;
    }
    void requestStart(){requestStart(false);}
    private void requestStart(boolean standalone){
        if(!(standalone?profile.validWG():profile.valid())){openConnection();return;}
        if(profile.publicKey().isEmpty()){if(!creating)generate();return;}
        if(Build.VERSION.SDK_INT>=33&&checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS)!=0
                && !getPreferences(0).getBoolean("asked",false)){
            getPreferences(0).edit().putBoolean("asked",true).apply();
            requestPermissions(new String[]{android.Manifest.permission.POST_NOTIFICATIONS},standalone?18:17);return;
        }
        if(!busy)service(standalone?WG_START:START);
    }
    boolean atHome(){
        return profile.homeEnabled&&homeWatch.state==HomeNetwork.State.HOME&&(!busy||waiting);
    }
    @Override public void onRequestPermissionsResult(int code,String[] perms,int[] results){
        super.onRequestPermissionsResult(code,perms,results);
        if((code==17||code==18)&&!busy)service(code==18?WG_START:START);
    }
    void refresh(){
        if(isDestroyed()||wizard!=null)return;
        if(shell!=null)shell.syncStatus();
        if(layers!=null){layers.refresh();return;}
        if(page==HOTSPOT){hotspot.refresh();return;}
        if(page==3){
            diagnoseRow.setEnabled(!busy);diagnoseRow.setAlpha(busy?.48f:1f);
            diagnose.setEnabled(!busy);
            diagnose.setText(checking?"检测中":"环境检测");
            diagnoseSub.setText(busy?"请先断开当前连接再执行检测或清理":"检查 Root、WireGuard、TAP 与清理隧道残留");
            checkProgress();homePanel.refresh();
            int applyVis=live()&&!restarting&&!changingLayer&&transportChanged(this,profile)?View.VISIBLE:View.GONE;
            applyRow.setVisibility(applyVis);applyLine.setVisibility(applyVis);
            return;
        }
        if(page==2){logsPanel.refresh();return;}
        if(page==0){dashboard.refresh();return;}
        keyText.setText(!profile.publicKey().isEmpty()?profile.publicKey():creating?"正在生成密钥…":"尚无密钥，请在配置中重新生成");
        if(page==1)editorState();
    }
}
