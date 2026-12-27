package net.droidlan;

import android.graphics.*;
import android.net.wifi.SoftApConfiguration;
import android.os.Build;
import android.text.InputType;
import android.text.TextUtils;
import android.view.*;
import android.widget.*;
import com.google.zxing.*;
import com.google.zxing.common.BitMatrix;
import com.google.zxing.qrcode.QRCodeWriter;
import java.util.Collections;
import static net.droidlan.LocalApService.Config;

/** Surge-styled dedicated Root hotspot card, settings sheet, and FLAG_SECURE QR dialog. */
final class LocalApPanel {
    private final MainActivity a;
    private final TextView state,detail,primary,share,configSummary;
    private final View shareGap;
    private final boolean wifi;
    private LocalApService.Session displayed;
    private Sheet credentials;
    private boolean localBridge;
    private LocalApSettings savedSettings;
    private boolean summaryLoaded,summaryUnreadable,wasLoading;
    private int requestedRevision=-1,summarySerial;

    LocalApPanel(MainActivity activity,LinearLayout parent){
        a=activity;
        wifi=a.getPackageManager().hasSystemFeature(android.content.pm.PackageManager.FEATURE_WIFI);
        LinearLayout sec=a.row();sec.setPadding(a.dp(4),a.dp(2),a.dp(4),a.dp(6));
        a.grow(sec,a.text("专用热点 · Root",12,a.ui.muted,true));
        state=a.text("",11,a.ui.sub,true);a.pad(state,7,3);
        sec.addView(state);
        a.block(parent,sec);

        LinearLayout box=a.groupCard();
        LinearLayout top=a.column();
        top.setPadding(a.dp(a.cardPad),a.dp(13),a.dp(a.cardPad),a.dp(12));
        LinearLayout head=a.row();
        a.add(head,a.iconBadge("wifi",a.ui.primary),28,28);a.gap(head,10);
        a.grow(head,a.text("专用热点",15,a.ui.ink,true));
        a.block(top,head);a.gap(top,8);
        detail=a.text("",12,a.ui.sub,false);
        detail.setLineSpacing(a.dp(2),1.08f);a.block(top,detail);
        a.block(box,top);

        a.line(box);
        LinearLayout configRow=a.row();a.pad(configRow,14,11);
        a.add(configRow,a.iconBadge("settings",a.ui.indigo),28,28);a.gap(configRow,11);
        LinearLayout cfgText=a.column();
        TextView cfgTitle=a.text("热点配置",14,a.ui.ink,true);
        cfgTitle.setOnClickListener(x->configure());
        a.block(cfgText,cfgTitle);a.gap(cfgText,2);
        configSummary=a.text("正在读取热点配置…",12,a.ui.sub,false);
        configSummary.setMaxLines(2);
        configSummary.setEllipsize(TextUtils.TruncateAt.END);
        configSummary.setLineSpacing(a.dp(1),1.05f);
        a.block(cfgText,configSummary);
        a.grow(configRow,cfgText);a.gap(configRow,6);
        a.add(configRow,a.icon("right",a.ui.muted),12,12);
        a.click(configRow,this::configure);
        a.block(box,configRow);

        if(LocalApService.supported(a)){
            Switch allow=a.switchControl();
            allow.setContentDescription("允许 PadMate 调用");
            allow.setChecked(PadMateService.allowed(a));
            allow.setOnCheckedChangeListener((v,checked)->{
                boolean before=PadMateService.allowed(a);
                if(checked==before)return;
                allow.setChecked(before);
                if(before){
                    allow.setChecked(PadMateService.setAllowed(a,false));
                    return;
                }
                a.confirm("允许 PadMate 自动桥接？",
                        "同签名的 PadMate 服务端可在后台创建 Y700 专属热点，通过当前配置接入隔离测试网。"
                        +"手机隧道可能重连，停止热点后手机保持连接。关闭授权会停止本次专属热点。",
                        "取消","允许",()->{
                            allow.setChecked(PadMateService.setAllowed(a,true));
                            if(!allow.isChecked())a.toast("无法保存 PadMate 授权");
                        });
            });
            a.groupedRow(box,true,"hotspot",a.ui.teal,"允许 PadMate 调用",
                    "为 Y700 临时创建桥接热点，使用独立名称和密码。",allow,allow::performClick);
        }
        a.line(box);
        LinearLayout actions=a.row();
        actions.setPadding(a.dp(a.cardPad),a.dp(12),a.dp(a.cardPad),a.dp(13));
        primary=a.button("创建专用热点",a.ui.surface,a.ui.action,this::action);
        share=a.button("连接二维码",a.ui.action,a.ui.soft,this::share);
        shareGap=new Space(a);
        a.grow(actions,primary);a.add(actions,shareGap,8,8);a.grow(actions,share);
        a.block(box,actions);
        a.block(parent,box);
        reloadSummary();
    }
    private void reloadSummary(){
        int rev=LocalApSettings.revision();
        int ticket=++summarySerial;
        requestedRevision=rev;
        LocalApSettings.loadAsync(a,result->{
            if(a.isDestroyed()||ticket!=summarySerial)return;
            summaryLoaded=true;
            savedSettings=result.settings;
            summaryUnreadable=result.unreadable;
            renderSummary();
        });
    }
    private void renderSummary(){
        if(!summaryLoaded){
            configSummary.setText("正在读取热点配置…");
            configSummary.setTextColor(a.ui.sub);
        }else if(summaryUnreadable){
            configSummary.setText("无法解密上次配置 · 点此重新保存或忘记");
            configSummary.setTextColor(a.ui.caution);
        }else if(savedSettings==null){
            configSummary.setText("尚未配置 · 首次创建自动生成（2.4 GHz · 自动桥接）");
            configSummary.setTextColor(a.ui.sub);
        }else{
            configSummary.setText(savedSettings.config.name+"  ·  "+savedSettings.config.bandLabel()
                    +"  ·  "+(savedSettings.autoBridge?"自动桥接":"仅本地"));
            configSummary.setTextColor(a.ui.sub);
        }
    }
    void refresh(boolean systemBridge,boolean localBridge,boolean bridgeReady,boolean ownerChanged){
        this.localBridge=localBridge;
        LocalApService.Session session=LocalApService.session();
        boolean loading=LocalApService.loading();
        if(wasLoading&&!loading||requestedRevision!=LocalApSettings.revision())reloadSummary();
        wasLoading=loading;
        boolean pending=session!=null&&session.pending;
        boolean blocked=session!=null&&!session.errorFor(Profile.selected(a)).isEmpty();
        boolean padMate=session!=null&&session.padMate!=null;
        share.setEnabled(!padMate&&!pending&&!blocked&&(!localBridge||bridgeReady));
        share.setAlpha(share.isEnabled()?1f:.45f);
        if(!share.isEnabled()&&credentials!=null)credentials.dialog.dismiss();
        if(displayed!=session){
            if(credentials!=null)credentials.dialog.dismiss();
            displayed=session;
        }
        boolean active=session!=null&&session.active();
        share.setVisibility(active&&!padMate?View.VISIBLE:View.GONE);
        shareGap.setVisibility(active&&!padMate?View.VISIBLE:View.GONE);
        boolean available=Build.VERSION.SDK_INT>=37&&wifi&&!systemBridge;
        primary.setEnabled(!loading&&(session!=null||available));
        primary.setAlpha(primary.isEnabled()?1f:.48f);
        primary.setText(active?"停止专用热点":session!=null?"取消启动":loading?"正在读取配置…":"创建专用热点");
        primary.setBackground(a.bg(session==null?a.ui.primary:a.ui.negativeBg,10,0));
        primary.setTextColor(session==null?Color.WHITE:a.ui.negative);
        state.setText(active?(pending?"检查中":"运行中"):session!=null?"启动中":loading?"读取中":"已关闭");
        state.setTextColor(active?(pending?a.ui.caution:a.ui.positive):loading?a.ui.action:a.ui.sub);
        state.setBackground(a.bg(active?(pending?a.ui.amber:a.ui.mint):loading?a.ui.soft:a.ui.tint,6,0));
        renderSummary();
        String note;
        if(session!=null){
            note=session.config.name+"  ·  "+session.config.bandLabel()+(active?"  ·  "+session.securityLabel():"")
                    +"  ·  Root";
            if(padMate)note+="\nPadMate · Y700 专属 · "+(bridgeReady?"已就绪，由 PadMate 通知平板连接。":"正在等待桥接就绪。");
            else if(active&&pending)note+="\n正在检查热点身份和隔离条件，请稍候。";
            else if(blocked)note+="\n未桥接 · "+session.bridgeError;
            else if(localBridge){
                if(bridgeReady)note+="\n桥接已就绪。已连接的终端请重连 Wi-Fi 获取新地址。";
                else if(ownerChanged)note+="\n正在等待重新连接，待隔离就绪后再扫码。";
                else note+="\n桥接尚未就绪，暂勿连接终端。";
            }else if(active)note+="\n仅本地通信。需要桥接时请使用下方开关。";
        }else if(loading)note="正在读取本机热点配置，随后直接启动专用热点。";
        else if(Build.VERSION.SDK_INT<37)note="自定义名称和密码需要 Android 17 或更高版本。";
        else if(!wifi)note="此设备没有可用的 Wi-Fi 功能。";
        else if(systemBridge)note="请先停用家庭桥接并完成待应用的重连。";
        else note="点「创建专用热点」将按上方配置直接启动，首次使用自动生成随机配置并默认自动桥接。";
        boolean failed=session==null&&!loading&&!LocalApService.failure.isEmpty();
        detail.setText(failed?LocalApService.failure+"\n"+note:note);
        detail.setTextColor(failed||blocked?a.ui.caution:a.ui.sub);
    }
    void action(){
        if(LocalApService.loading())return;
        LocalApService.Session s=LocalApService.session();
        if(s==null){LocalApService.quickStart(a,false);return;}
        if(!s.active()){LocalApService.stop(a);return;}
        String message=localBridge
                ?"终端会断开，手机隧道保持连接。"
                :"已连接的终端将断开。手机的家庭隧道保持原状。";
        a.confirm("停止专用热点？",message,"取消","停止热点",()->{
            if(s==LocalApService.session())LocalApService.stop(a);
        });
    }
    private EditText input(Sheet sheet,String label,String text,boolean password){
        a.gap(sheet.body,10);a.block(sheet.body,a.text(label,12,a.ui.sub,true));a.gap(sheet.body,5);
        EditText field=new EditText(a);
        field.setInputType(InputType.TYPE_CLASS_TEXT|(password?InputType.TYPE_TEXT_VARIATION_PASSWORD:InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS));
        field.setSingleLine();field.setTextSize(14);field.setTextColor(a.ui.ink);field.setContentDescription("输入"+label);
        if(password)field.setTransformationMethod(android.text.method.PasswordTransformationMethod.getInstance());
        field.setSaveEnabled(false);field.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS);
        field.setImeOptions(android.view.inputmethod.EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING);
        field.setBackground(a.bg(a.ui.surface,9,a.ui.stroke));a.pad(field,11,9);field.setText(text);
        a.block(sheet.body,field);return field;
    }
    void configure(){
        Sheet s=a.sheet("热点配置");
        s.dialog.getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        s.paragraph("正在读取本机配置…");
        s.show();
        int ticket=++summarySerial;
        LocalApSettings.loadAsync(a,result->{
            if(a.isDestroyed())return;
            if(ticket==summarySerial){
                summaryLoaded=true;
                savedSettings=result.settings;
                summaryUnreadable=result.unreadable;
                requestedRevision=LocalApSettings.revision();
                renderSummary();
            }
            form(s,result.settings,result.unreadable);
        });
    }
    private void form(Sheet s,LocalApSettings stored,boolean unreadable){
        if(!s.dialog.isShowing()||a.isDestroyed())return;
        s.body.removeAllViews();
        Config initial=stored==null?Config.random():stored.config;
        if(unreadable)s.note("info","无法解密上次配置，已临时生成新值。保存或忘记前不会覆盖原记录。",a.ui.caution,a.ui.amber);
        CheckBox bridge=new CheckBox(a);bridge.setText("启动后自动桥接");
        bridge.setChecked(stored==null||stored.autoBridge);bridge.setTextColor(a.ui.ink);a.block(s.body,bridge);
        TextView note=a.text("",12,a.ui.sub,false);a.block(s.body,note);
        Runnable hint=()->note.setText(bridge.isChecked()
                ?"仅使用 Root。检查通过后自动连接，已连接的隧道会重连一次。仅限隔离测试网，就绪后再接入终端。"
                :"仅使用 Root。只开本地热点，手机隧道保持原状。");
        bridge.setOnCheckedChangeListener((button,checked)->hint.run());hint.run();
        EditText name=input(s,"热点名称",initial.name,false);
        EditText key=input(s,"热点密码",initial.password,true);
        s.dialog.getWindow().clearFlags(WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM);
        CheckBox visible=new CheckBox(a);visible.setText("显示密码");visible.setTextColor(a.ui.sub);
        visible.setOnCheckedChangeListener((b,v)->{
            key.setTransformationMethod(v?null:android.text.method.PasswordTransformationMethod.getInstance());
            key.setSelection(key.length());
        });
        a.block(s.body,visible);a.gap(s.body,6);
        a.block(s.body,a.text("频段",12,a.ui.sub,true));a.gap(s.body,4);
        RadioGroup bands=new RadioGroup(a);bands.setOrientation(RadioGroup.HORIZONTAL);
        for(int band:new int[]{SoftApConfiguration.BAND_2GHZ,SoftApConfiguration.BAND_5GHZ}){
            RadioButton radio=new RadioButton(a);radio.setId(View.generateViewId());radio.setTag(band);
            radio.setText(band==SoftApConfiguration.BAND_2GHZ?"2.4 GHz":"5 GHz");radio.setTextColor(a.ui.ink);
            bands.addView(radio,new RadioGroup.LayoutParams(0,a.dp(40),1));
            if(band==initial.band)bands.check(radio.getId());
        }
        a.block(s.body,bands);
        TextView error=a.text("",12,a.ui.negative,false);
        LinearLayout actions=a.row(),notice=a.row();
        a.grow(notice,a.text("仅在本机加密保存，点击「创建专用热点」时直接使用。",12,a.ui.sub,false));
        if(stored!=null||unreadable){
            TextView forget=a.button("忘记配置",a.ui.action,a.ui.soft,()->{
                actions.setVisibility(View.GONE);notice.setVisibility(View.GONE);
                LocalApSettings.forgetAsync(a,failure->{
                    if(!s.dialog.isShowing()||a.isDestroyed())return;
                    if(failure!=null){
                        actions.setVisibility(View.VISIBLE);notice.setVisibility(View.VISIBLE);
                        error.setTextColor(a.ui.negative);error.setText("未能忘记配置，请重试。");
                        return;
                    }
                    summarySerial++;
                    summaryLoaded=true;savedSettings=null;summaryUnreadable=false;
                    requestedRevision=LocalApSettings.revision();
                    if(LocalApService.session()==null&&!LocalApService.loading())LocalApService.failure="";
                    renderSummary();a.refresh();
                    s.dialog.dismiss();configure();
                });
            });
            notice.addView(forget);
        }
        a.block(s.body,notice);
        a.block(s.body,error);
        Runnable save=()->{
            Config chosen=new Config(name.getText().toString(),key.getText().toString(),
                    (int)bands.findViewById(bands.getCheckedRadioButtonId()).getTag());
            String reason=chosen.problem();
            if(!reason.isEmpty()){error.setTextColor(a.ui.negative);error.setText(reason);return;}
            LocalApSettings selected=new LocalApSettings(chosen,bridge.isChecked());
            actions.setVisibility(View.GONE);notice.setVisibility(View.GONE);
            error.setTextColor(a.ui.sub);error.setText("正在保存…");
            selected.saveAsync(a,failure->{
                if(!s.dialog.isShowing()||a.isDestroyed())return;
                if(failure!=null){
                    error.setTextColor(a.ui.negative);error.setText("无法加密保存，请重试。");
                    actions.setVisibility(View.VISIBLE);notice.setVisibility(View.VISIBLE);
                    return;
                }
                summarySerial++;
                summaryLoaded=true;savedSettings=selected;summaryUnreadable=false;
                requestedRevision=LocalApSettings.revision();
                if(LocalApService.session()==null&&!LocalApService.loading())LocalApService.failure="";
                s.dialog.dismiss();
                renderSummary();a.refresh();
                a.toast("专用热点配置已保存");
            });
        };
        a.grow(actions,a.button("取消",a.ui.action,a.ui.soft,s.dialog::dismiss));
        a.gap(actions,8);
        a.grow(actions,a.button("保存配置",a.ui.surface,a.ui.action,save));
        a.gap(s.body,8);a.block(s.body,actions);
        s.dialog.setOnDismissListener(d->{key.setText("");s.body.removeAllViews();});
    }
    private static String escape(String s){
        StringBuilder out=new StringBuilder();
        for(char ch:s.toCharArray()){
            if("\\;,:\"".indexOf(ch)>=0)out.append('\\');
            out.append(ch);
        }
        return out.toString();
    }
    static BitMatrix code(Config c)throws WriterException{
        String wifi="WIFI:T:WPA;S:"+escape(c.name)+";P:"+escape(c.password)+";;";
        return new QRCodeWriter().encode(wifi,BarcodeFormat.QR_CODE,640,640,
                Collections.singletonMap(EncodeHintType.CHARACTER_SET,"UTF-8"));
    }
    private void share(){
        LocalApService.Session session=LocalApService.session();
        if(session==null||session.padMate!=null||!session.active())return;
        Config c=session.config;
        Sheet s=credentials=a.sheet("连接专用热点");
        s.dialog.getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        if(localBridge)s.note("check","仅向隔离测试网的可信终端分享。已连接的终端请重连 Wi-Fi 续租。",a.ui.positive,a.ui.mint);
        try{
            BitMatrix bits=code(c);
            int n=bits.getWidth();
            Bitmap qr=Bitmap.createBitmap(n,n,Bitmap.Config.RGB_565);
            int[] line=new int[n];
            for(int y=0;y<n;y++){
                for(int x=0;x<n;x++)line[x]=bits.get(x,y)?Color.BLACK:Color.WHITE;
                qr.setPixels(line,0,n,0,y,n,1);
            }
            ImageView tile=new ImageView(a);tile.setImageBitmap(qr);tile.setContentDescription("Wi-Fi 连接二维码");
            tile.setScaleType(ImageView.ScaleType.FIT_CENTER);
            a.add(s.body,tile,MainActivity.FULL,Math.min(240,a.sw-56));
        }catch(WriterException e){s.paragraph("二维码生成失败，请手动输入以下信息。");}
        s.field("热点名称",c.name);s.field("密码",c.password);s.field("频段",c.bandLabel());
        s.field("加密方式",session.securityLabel());
        s.paragraph("二维码含本次热点密码，请只向可信设备展示。");
        s.dialog.setOnDismissListener(d->{s.body.removeAllViews();if(credentials==s)credentials=null;});
        s.show();
    }
}
