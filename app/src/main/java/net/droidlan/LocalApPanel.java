package net.droidlan;

import android.Manifest;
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
import static net.droidlan.LocalApService.Config;

/** Root keeps the requested credentials. The system-managed path is opt-in. */
final class LocalApPanel {
    static final int NEARBY=84;
    private final MainActivity a;
    private final TextView state,detail,primary,share;
    private final boolean wifi;
    private LocalApService.Session displayed;
    private Config pending;
    private Sheet credentials;
    private boolean localBridge;
    JSONObject inventory;
    boolean reading;

    LocalApPanel(MainActivity activity,LinearLayout parent){
        a=activity;
        wifi=a.getPackageManager().hasSystemFeature(android.content.pm.PackageManager.FEATURE_WIFI);
        LinearLayout box=a.panel(),header=a.row();
        a.add(header,a.icon("wifi",a.ui.action),22,22);a.gap(header,9);
        a.grow(header,a.text("专用热点",a.sectionTitle(),a.ui.ink,true));
        state=a.text("",13,a.ui.sub,true);header.addView(state);
        a.block(box,header);a.gap(box,9);
        detail=a.text("",13,a.ui.sub,false);
        detail.setLineSpacing(a.dp(2),1.08f);a.block(box,detail);a.gap(box,12);
        primary=a.button("创建专用热点",a.ui.surface,a.ui.action,this::action);
        a.block(box,primary);
        share=a.button("连接二维码",a.ui.action,a.ui.soft,this::share);
        LinearLayout.LayoutParams lp=a.lp(MainActivity.FULL,MainActivity.AUTO,0);
        lp.topMargin=a.dp(8);box.addView(share,lp);
        a.block(parent,box);a.gap(parent,a.gapSize());
    }
    void refresh(boolean systemBridge,boolean localBridge,boolean bridgeReady,boolean ownerChanged){
        this.localBridge=localBridge;
        share.setEnabled(!localBridge||bridgeReady);
        if(!share.isEnabled()&&credentials!=null)credentials.dialog.dismiss();
        LocalApService.Session session=LocalApService.session();
        if(displayed!=session){
            if(credentials!=null)credentials.dialog.dismiss();
            displayed=session;inventory=null;reading=false;
        }
        boolean active=session!=null&&session.active();
        share.setVisibility(active?View.VISIBLE:View.GONE);
        boolean available=Build.VERSION.SDK_INT>=37&&wifi&&!systemBridge;
        primary.setEnabled(session!=null||available);
        primary.setAlpha(primary.isEnabled()?1f:.5f);
        primary.setText(active?"停止专用热点":session!=null?"取消启动":"创建专用热点");
        primary.setBackground(a.bg(session==null?a.ui.primary:a.ui.negativeBg,13,0));
        primary.setTextColor(session==null?Color.WHITE:a.ui.negative);
        state.setText(active?"运行中":session!=null?"启动中":"已关闭");
        state.setTextColor(active?a.ui.positive:a.ui.sub);
        String note;
        if(session!=null){
            note=session.config.name+"  ·  "+session.config.bandLabel()+(active?"  ·  "+session.securityLabel():"")
                    +(session.root?"  ·  Root":"  ·  系统");
            if(localBridge&&session.root){
                if(bridgeReady)note+="\n桥接已就绪。已连接的终端请重连 Wi-Fi 获取新地址。";
                else if(ownerChanged)note+="\n请重新确认热点，待隔离就绪后再扫码。";
                else note+="\n桥接尚未就绪，暂勿连接终端。";
            }else if(!localBridge&&session.root&&active){
                note+="\n仅本地通信。需要桥接时请使用下方开关。";
            }else{
                note+="\n仅本地通信，未接入家庭网络，不共享移动数据。";
            }
            if(!session.changedFields().isEmpty())
                note+="\n系统已重新分配"+session.changedFields()+"，请使用「连接二维码」里的实际信息。";
        }else if(Build.VERSION.SDK_INT<37)note="自定义名称和密码需要 Android 17 或更高版本。";
        else if(!wifi)note="此设备没有可用的 Wi-Fi 功能。";
        else if(systemBridge)note="请先停用家庭桥接并完成待应用的重连。";
        else if(localBridge)note="请用 Root 创建专用热点，再确认并应用重连。";
        else note="默认使用 Root 指定名称和密码。启动后可单独使用，也可在隔离测试网启用桥接。";
        boolean failed=session==null&&!LocalApService.failure.isEmpty();
        detail.setText(failed?LocalApService.failure+"\n"+note:note);
        detail.setTextColor(failed?a.ui.caution:a.ui.sub);
    }
    private void action(){
        LocalApService.Session s=LocalApService.session();
        if(s==null){configure();return;}
        if(!s.active()){LocalApService.stop(a);return;}
        String message=localBridge
                ?"终端会断开，手机隧道保持连接。重新创建热点后需要再次确认桥接。"
                :"已连接的终端将断开。手机的家庭隧道保持原状。";
        a.confirm("停止专用热点？",message,"取消","停止热点",()->{
            if(s==LocalApService.session())LocalApService.stop(a);
        });
    }
    private EditText input(Sheet sheet,String label,String text,boolean password){
        a.gap(sheet.body,12);a.block(sheet.body,a.text(label,13,a.ui.sub,true));a.gap(sheet.body,6);
        EditText field=new EditText(a);
        field.setInputType(InputType.TYPE_CLASS_TEXT|(password?InputType.TYPE_TEXT_VARIATION_PASSWORD:InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS));
        field.setSingleLine();field.setTextSize(15);field.setTextColor(a.ui.ink);field.setContentDescription("输入"+label);
        // setSingleLine installs a single-line transformation, including on password inputs.
        if(password)field.setTransformationMethod(android.text.method.PasswordTransformationMethod.getInstance());
        field.setSaveEnabled(false);field.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS);
        field.setImeOptions(android.view.inputmethod.EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING);
        field.setBackground(a.bg(a.ui.tint,13,0));a.pad(field,12,11);field.setText(text);
        a.block(sheet.body,field);return field;
    }
    void configure(){
        Config initial=Config.random();
        Sheet s=a.sheet("创建专用热点");
        s.dialog.getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        CheckBox root=new CheckBox(a);root.setText("使用 Root 指定名称和密码");
        root.setChecked(true);root.setEnabled(!localBridge);root.setTextColor(a.ui.ink);a.block(s.body,root);
        TextView note=a.text("",13,a.ui.sub,false);a.block(s.body,note);
        Runnable hint=()->note.setText(localBridge
                ?"当前配置已启用专用热点桥接，仅支持 Root 专用热点。启动后请先确认并应用重连，待隔离就绪后再接入终端。"
                :root.isChecked()
                ?"仅本地通信。请允许 Root 授权。若系统改写名称或密码，热点将停止。"
                :"系统模式需要附近设备权限，可能重新分配名称和密码。请以连接二维码为准。");
        root.setOnCheckedChangeListener((button,checked)->hint.run());hint.run();
        EditText name=input(s,"热点名称",initial.name,false);
        EditText key=input(s,"热点密码",initial.password,true);
        CheckBox visible=new CheckBox(a);visible.setText("显示密码");visible.setTextColor(a.ui.sub);
        visible.setOnCheckedChangeListener((b,v)->{
            key.setTransformationMethod(v?null:android.text.method.PasswordTransformationMethod.getInstance());
            key.setSelection(key.length());
        });
        a.block(s.body,visible);a.gap(s.body,6);
        a.block(s.body,a.text("频段",13,a.ui.sub,true));a.gap(s.body,6);
        RadioGroup bands=new RadioGroup(a);bands.setOrientation(RadioGroup.HORIZONTAL);
        for(int band:new int[]{SoftApConfiguration.BAND_2GHZ,SoftApConfiguration.BAND_5GHZ}){
            RadioButton radio=new RadioButton(a);radio.setId(View.generateViewId());radio.setTag(band);
            radio.setText(band==SoftApConfiguration.BAND_2GHZ?"2.4 GHz":"5 GHz");radio.setTextColor(a.ui.ink);
            bands.addView(radio,new RadioGroup.LayoutParams(0,a.dp(44),1));
        }
        bands.check(bands.getChildAt(0).getId());a.block(s.body,bands);
        TextView error=a.text("",13,a.ui.negative,false);a.block(s.body,error);
        a.block(s.body,a.button("启动专用热点",a.ui.surface,a.ui.action,()->{
            Config chosen=new Config(name.getText().toString(),key.getText().toString(),
                    (int)bands.findViewById(bands.getCheckedRadioButtonId()).getTag());
            String reason=chosen.problem();
            if(!reason.isEmpty()){error.setText(reason);return;}
            s.dialog.dismiss();
            if(localBridge||root.isChecked())LocalApService.request(a,chosen,true);
            else if(a.checkSelfPermission(Manifest.permission.NEARBY_WIFI_DEVICES)!=0){
                pending=chosen;
                a.requestPermissions(new String[]{Manifest.permission.NEARBY_WIFI_DEVICES},NEARBY);
            }else LocalApService.request(a,chosen,false);
        }));
        s.dialog.setOnDismissListener(d->{key.setText("");s.body.removeAllViews();});
        s.show();
    }
    void permissionResult(int[] results){
        Config requested=pending;pending=null;
        if(results.length==0||results[0]!=0){a.toast("未授权附近设备，专用热点未启动");return;}
        if(requested==null){a.toast("请重新确认热点参数");return;}
        LocalApService.request(a,requested,false);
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
            a.add(s.body,tile,MainActivity.FULL,Math.min(256,a.sw-56));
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
