package net.droidlan;

import android.graphics.*;
import android.net.wifi.SoftApConfiguration;
import android.os.Build;
import android.text.InputType;
import android.view.*;
import android.widget.*;
import com.google.zxing.*;
import com.google.zxing.common.BitMatrix;
import com.google.zxing.qrcode.QRCodeWriter;
import org.json.JSONObject;
import java.util.Collections;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.function.Consumer;
import static net.droidlan.LocalApService.Config;

/** Surge-styled dedicated Root hotspot card, creation sheet, and FLAG_SECURE QR dialog. */
final class LocalApPanel {
    private static final Executor settingsIO=Executors.newSingleThreadExecutor();
    private final MainActivity a;
    private final TextView state,detail,primary,share;
    private final View shareGap;
    private final boolean wifi;
    private LocalApService.Session displayed;
    private Sheet credentials;
    private boolean localBridge;
    JSONObject inventory;
    boolean reading;

    LocalApPanel(MainActivity activity,LinearLayout parent){
        a=activity;
        wifi=a.getPackageManager().hasSystemFeature(android.content.pm.PackageManager.FEATURE_WIFI);
        LinearLayout sec=a.row();sec.setPadding(a.dp(4),a.dp(2),a.dp(4),a.dp(6));
        a.grow(sec,a.text("专用热点 · Root",12,a.ui.muted,true));
        state=a.text("",11,a.ui.sub,true);a.pad(state,7,3);
        sec.addView(state);
        a.block(parent,sec);

        LinearLayout box=a.panel();
        LinearLayout head=a.row();
        a.add(head,a.iconBadge("wifi",a.ui.primary),28,28);a.gap(head,10);
        a.grow(head,a.text("专用热点",15,a.ui.ink,true));
        a.block(box,head);a.gap(box,8);
        detail=a.text("",12,a.ui.sub,false);
        detail.setLineSpacing(a.dp(2),1.08f);a.block(box,detail);a.gap(box,12);

        LinearLayout actions=a.row();
        primary=a.button("创建专用热点",a.ui.surface,a.ui.action,this::action);
        share=a.button("连接二维码",a.ui.action,a.ui.soft,this::share);
        shareGap=new Space(a);
        a.grow(actions,primary);a.add(actions,shareGap,8,8);a.grow(actions,share);
        a.block(box,actions);
        a.block(parent,box);
    }
    void refresh(boolean systemBridge,boolean localBridge,boolean bridgeReady,boolean ownerChanged){
        this.localBridge=localBridge;
        LocalApService.Session session=LocalApService.session();
        boolean pending=session!=null&&session.pending;
        boolean blocked=session!=null&&!session.errorFor(Profile.selected(a)).isEmpty();
        share.setEnabled(!pending&&!blocked&&(!localBridge||bridgeReady));
        share.setAlpha(share.isEnabled()?1f:.45f);
        if(!share.isEnabled()&&credentials!=null)credentials.dialog.dismiss();
        if(displayed!=session){
            if(credentials!=null)credentials.dialog.dismiss();
            displayed=session;inventory=null;reading=false;
        }
        boolean active=session!=null&&session.active();
        share.setVisibility(active?View.VISIBLE:View.GONE);
        shareGap.setVisibility(active?View.VISIBLE:View.GONE);
        boolean available=Build.VERSION.SDK_INT>=37&&wifi&&!systemBridge;
        primary.setEnabled(session!=null||available);
        primary.setAlpha(primary.isEnabled()?1f:.48f);
        primary.setText(active?"停止专用热点":session!=null?"取消启动":"创建专用热点");
        primary.setBackground(a.bg(session==null?a.ui.primary:a.ui.negativeBg,10,0));
        primary.setTextColor(session==null?Color.WHITE:a.ui.negative);
        state.setText(active?(pending?"检查中":"运行中"):session!=null?"启动中":"已关闭");
        state.setTextColor(active?(pending?a.ui.caution:a.ui.positive):a.ui.sub);
        state.setBackground(a.bg(active?(pending?a.ui.amber:a.ui.mint):a.ui.tint,6,0));
        String note;
        if(session!=null){
            note=session.config.name+"  ·  "+session.config.bandLabel()+(active?"  ·  "+session.securityLabel():"")
                    +"  ·  Root";
            if(active&&pending)note+="\n正在检查热点身份和隔离条件，请稍候。";
            else if(blocked)note+="\n未桥接 · "+session.bridgeError;
            else if(localBridge){
                if(bridgeReady)note+="\n桥接已就绪。已连接的终端请重连 Wi-Fi 获取新地址。";
                else if(ownerChanged)note+="\n正在等待重新连接，待隔离就绪后再扫码。";
                else note+="\n桥接尚未就绪，暂勿连接终端。";
            }else if(active)note+="\n仅本地通信。需要桥接时请使用下方开关。";
        }else if(Build.VERSION.SDK_INT<37)note="自定义名称和密码需要 Android 17 或更高版本。";
        else if(!wifi)note="此设备没有可用的 Wi-Fi 功能。";
        else if(systemBridge)note="请先停用家庭桥接并完成待应用的重连。";
        else note="连接手机隧道不会开启热点。通过 Root 启动专用热点时默认自动桥接，待就绪后再连接终端。";
        boolean failed=session==null&&!LocalApService.failure.isEmpty();
        detail.setText(failed?LocalApService.failure+"\n"+note:note);
        detail.setTextColor(failed||blocked?a.ui.caution:a.ui.sub);
    }
    private void action(){
        LocalApService.Session s=LocalApService.session();
        if(s==null){configure();return;}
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
        Sheet s=a.sheet("创建专用热点");
        s.dialog.getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        s.paragraph("正在读取本机配置…");
        s.show();
        settingsIO.execute(()->{
            try{
                LocalApSettings stored=LocalApSettings.load(LocalApSettings.prefs(a));
                a.runOnUiThread(()->form(s,stored,false));
            }catch(Exception unavailable){
                a.runOnUiThread(()->form(s,null,true));
            }
        });
    }
    private void form(Sheet s,LocalApSettings stored,boolean unreadable){
        if(!s.dialog.isShowing()||a.isDestroyed())return;
        s.body.removeAllViews();
        Config initial=stored==null?Config.random():stored.config;
        if(unreadable)s.note("info","无法解密上次配置，已临时生成新值。保存或启动后才会替换原记录。",a.ui.caution,a.ui.amber);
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
        a.grow(notice,a.text("启动时自动记住配置，仅在本机加密保存。",12,a.ui.sub,false));
        if(stored!=null||unreadable){
            TextView forget=a.button("忘记配置",a.ui.action,a.ui.soft,()->{
                actions.setVisibility(View.GONE);notice.setVisibility(View.GONE);
                settingsIO.execute(()->{
                    try{
                        LocalApSettings.forget(LocalApSettings.prefs(a));
                        a.runOnUiThread(()->{
                            if(!s.dialog.isShowing()||a.isDestroyed())return;
                            s.dialog.dismiss();configure();
                        });
                    }catch(java.io.IOException failure){
                        a.runOnUiThread(()->{
                            if(!s.dialog.isShowing()||a.isDestroyed())return;
                            actions.setVisibility(View.VISIBLE);notice.setVisibility(View.VISIBLE);
                            error.setTextColor(a.ui.negative);error.setText("未能忘记配置，请重试。");
                        });
                    }
                });
            });
            notice.addView(forget);
        }
        a.block(s.body,notice);
        a.block(s.body,error);
        Consumer<Boolean> submit=start->{
            Config chosen=new Config(name.getText().toString(),key.getText().toString(),
                    (int)bands.findViewById(bands.getCheckedRadioButtonId()).getTag());
            String reason=chosen.problem();
            if(!reason.isEmpty()){error.setText(reason);return;}
            LocalApSettings selected=new LocalApSettings(chosen,bridge.isChecked());
            actions.setVisibility(View.GONE);notice.setVisibility(View.GONE);
            error.setTextColor(a.ui.sub);error.setText("正在保存…");
            settingsIO.execute(()->{
                try{selected.save(LocalApSettings.prefs(a));}
                catch(Exception failure){
                    a.runOnUiThread(()->{
                        if(!s.dialog.isShowing()||a.isDestroyed())return;
                        if(start){
                            s.dialog.dismiss();a.toast("未能加密保存，本次临时使用");
                            LocalApService.request(a,chosen,selected.autoBridge);
                        }else{
                            error.setTextColor(a.ui.negative);error.setText("无法加密保存，请重试。");
                            actions.setVisibility(View.VISIBLE);notice.setVisibility(View.VISIBLE);
                        }
                    });
                    return;
                }
                a.runOnUiThread(()->{
                    if(a.isDestroyed()||!s.dialog.isShowing())return;
                    s.dialog.dismiss();
                    if(start)LocalApService.request(a,chosen,selected.autoBridge);
                    else a.toast("专用热点配置已保存");
                });
            });
        };
        a.grow(actions,a.button("仅保存",a.ui.action,a.ui.soft,()->submit.accept(false)));
        a.gap(actions,8);
        a.grow(actions,a.button("启动专用热点",a.ui.surface,a.ui.action,()->submit.accept(true)));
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
        if(session==null||!session.active())return;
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
    void inspectClients(){
        LocalApService.Session session=displayed;
        if(localBridge||reading||session==null||!session.active())return;
        reading=true;a.refresh();
        new Thread(()->{
            JSONObject snapshot=HotspotCheck.read(a,true);
            a.runOnUiThread(()->{
                if(a.isDestroyed()||session!=LocalApService.session())return;
                reading=false;inventory=snapshot!=null?snapshot:new JSONObject();a.refresh();
            });
        },"local-ap-clients").start();
    }
}
