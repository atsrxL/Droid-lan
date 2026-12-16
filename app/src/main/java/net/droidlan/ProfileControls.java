package net.droidlan;

import android.app.*;
import android.content.*;
import android.net.Uri;
import android.text.*;
import android.view.View;
import android.widget.*;
import java.io.*;
import java.util.*;
import static net.droidlan.MainActivity.*;

/** Profile operations use the system document picker. Never expose a private key to the clipboard. */
final class ProfileControls {
    static final int OPEN=84,FULL=85,PLAIN=86;
    private MainActivity a;
    private boolean working;
    private AlertDialog active;
    private Runnable pending,reopen;
    private interface Job{String run() throws Exception;}

    void attach(MainActivity activity){
        a=activity;
        if(working)progress();
        if(pending!=null){Runnable callback=pending;pending=null;callback.run();}
    }
    void detach(){
        if(active!=null){
            if(active.isShowing()&&reopen!=null)pending=reopen;
            active.dismiss();
            active=null;reopen=null;
        }
        a=null;
    }
    private AlertDialog show(AlertDialog dialog,Runnable resume){
        active=dialog;reopen=resume;
        dialog.setOnDismissListener(ignored->{
            if(active==dialog){active=null;reopen=null;}
        });
        dialog.show();
        return dialog;
    }
    private void progress(){
        show(new AlertDialog.Builder(a).setTitle("正在处理配置").setMessage("正在校验并保存，请稍候。")
                .setCancelable(false).create(),null);
    }
    private void run(Job job,String failure){
        run(job,failure,result->{a.reloadProfile();a.toast(result);});
    }
    private void run(Job job,String failure,java.util.function.Consumer<String> success){
        if(working||TunnelService.busy){a.toast("请等待当前操作完成");return;}
        working=true;progress();
        android.os.Handler handler=new android.os.Handler(android.os.Looper.getMainLooper());
        new Thread(()->{
            String message;
            try{message=job.run();}
            catch(Exception ex){message=null;}
            final String result=message;
            handler.post(()->{
                working=false;
                Runnable done=()->{
                    if(active!=null)active.dismiss();
                    if(result==null){
                        show(new AlertDialog.Builder(a).setTitle("操作未完成").setMessage(failure)
                                .setPositiveButton("知道了",null).create(),null);
                    }else success.accept(result);
                };
                if(a==null)pending=done;else done.run();
            });
        },"profile-io").start();
    }
    void manage(){
        if(working)return;
        List<String> ids=Profile.ids(a);
        String active=Profile.selected(a);
        Profile current=new Profile(a);
        boolean locked=TunnelService.busy;
        Sheet sheet=a.sheet("切换配置");
        LinearLayout p=sheet.body;
        AlertDialog dialog=sheet.dialog;
        if(locked&&!TunnelService.checking)sheet.note("wg","选择其他配置后可应用并重连。当前配置的分流可直接修改。",a.ui.sub,a.ui.tint);
        for(String id:ids){
            Profile item=new Profile(a,id);
            boolean selected=id.equals(active);
            LinearLayout r=a.row(),desc=a.column();a.pad(r,13,12);
            r.setBackground(a.bg(selected?a.ui.soft:a.ui.surface,12,selected?0:a.ui.stroke));
            a.block(desc,a.text(item.name(),16,selected?a.ui.action:a.ui.ink,true));
            a.gap(desc,4);
            TextView summary=a.text((item.v[0].isEmpty()?"尚未填写入口":item.v[0])+"   ·   VNI "+item.v[5],13,a.ui.sub,false);
            summary.setSingleLine();summary.setEllipsize(TextUtils.TruncateAt.END);a.block(desc,summary);a.grow(r,desc);
            a.gap(r,6);r.addView(a.text(selected?"当前":"切换",14,a.ui.action,true));
            a.click(r,()->{
                dialog.dismiss();
                if(selected)return;
                if(TunnelService.restarting){a.toast("正在应用配置，请稍候");return;}
                if(!TunnelService.busy||TunnelService.checking){
                    Profile.publish(a,ids,id);a.reloadProfile();return;
                }

                Sheet confirm=a.sheet("切换到「"+item.name()+"」？");
                confirm.paragraph(TunnelService.waiting?"将取消上一个配置的离家恢复，按新配置重新判断家庭网络。":
                        "将释放当前 DHCP 地址，使用新配置重新连接。");
                confirm.field("本机隧道 IP",item.v[3]);confirm.field("VXLAN VNI",item.v[5]);
                confirm.field("公网分流",RoutingPanel.modeName(item));
                if(item.hotspot||TunnelService.effective(current).hotspot){
                    confirm.field("热点桥接",item.localBridge?"Root 专用热点 · 实验":item.hotspot?"系统共享 · 实验":"关闭");
                    confirm.paragraph(item.localBridge?"请先断开终端，待隔离测试网桥接就绪后再接入。":
                        TunnelService.effective(current).localBridge?"切换会停止本次桥接使用的专用热点。":"重连期间系统热点可能共享移动数据，请先断开热点终端。");
                }
                confirm.actions("取消",()->{},"应用并重连",()->{
                    if(TunnelService.busy&&!a.canApply(item))return;
                    HotspotCheck.before(a,item,()->{
                        if(!active.equals(Profile.selected(a))||TunnelService.restarting)return;
                        Profile.publish(a,ids,id);
                        if(TunnelService.busy&&!TunnelService.checking)a.service(TunnelService.RECONNECT);
                        a.reloadProfile();
                    });
                },false);
                confirm.show();
            });
            a.block(p,r);a.gap(p,9);
        }
        sheet.field("本机隧道 IP",current.v[3]);sheet.field("路由器隧道 IP",current.v[4]);
        sheet.field("VXLAN VNI",current.v[5]);
        sheet.actions("分流设置",()->a.navigate(3),"隧道配置",()->a.openSettings(),false);
        if(locked){show(dialog,null);return;}
        a.gap(p,16);a.line(p);a.gap(p,15);
        buttons(p,"新建配置",()->name(null,false),"复制当前",()->name(current,true),dialog);
        a.gap(p,8);
        buttons(p,"重命名",()->name(current,false),"删除当前",()->remove(current),dialog);
        a.gap(p,17);a.line(p);a.gap(p,14);
        a.block(p,a.text("备份与迁移",16,a.ui.ink,true));a.gap(p,6);
        a.block(p,a.text("导入会追加配置，重名时自动编号。切换后需手动连接。",13,a.ui.sub,false));a.gap(p,12);
        buttons(p,"导入配置",()->pick(OPEN),"导出全部",this::exportMenu,dialog);
        show(dialog,null);
    }
    private void buttons(LinearLayout p,String first,Runnable one,String last,Runnable two,AlertDialog owner){
        LinearLayout r=a.row();
        TextView l=a.button(first,a.ui.action,a.ui.soft,()->{owner.dismiss();one.run();});
        TextView t=a.button(last,last.startsWith("删除")?a.ui.negative:a.ui.action,a.ui.soft,()->{owner.dismiss();two.run();});
        a.pad(l,4,9);a.pad(t,4,9);a.grow(r,l);a.gap(r,10);a.grow(r,t);a.block(p,r);
    }
    private void name(Profile current,boolean copy){
        boolean rename=current!=null&&!copy;
        LinearLayout p=a.column();a.pad(p,22,12);
        EditText e=new EditText(a);e.setSingleLine();e.setHint("例如 家庭、工作室");
        e.setFilters(new InputFilter[]{new InputFilter.LengthFilter(40)});
        if(current!=null){e.setText(current.name()+(copy?" 副本":""));e.selectAll();}
        a.block(p,e);
        if(!rename){
            a.gap(p,10);a.block(p,a.text(copy?"副本沿用当前的密钥和 MAC，可用于同一 Peer 的其他 VNI。":"新配置会生成独立的 WireGuard 密钥和 TAP MAC。",14,a.ui.sub,false));
        }
        AlertDialog d=show(new AlertDialog.Builder(a).setTitle(rename?"重命名配置":copy?"复制配置":"新建配置")
                .setView(p).setNegativeButton("取消",null).setPositiveButton(rename?"保存":"创建并切换",null).create(),null);
        d.getButton(DialogInterface.BUTTON_POSITIVE).setOnClickListener(view->{
            String name=e.getText().toString().trim();
            if(!Profile.validName(name)){e.setError("请填写有效名称");return;}
            if(rename&&name.equals(current.name())){d.dismiss();return;}
            if(ProfileArchive.named(a,name)){e.setError("此名称已存在");return;}
            d.dismiss();
            Context app=a.getApplicationContext();
            run(()->{
                if(rename)current.name(name);else ProfileArchive.create(app,name,current);
                return rename?"名称已保存":"已切换到 "+name;
            },"无法保存配置，请检查剩余空间和本机密钥。");
        });
    }
    private void remove(Profile current){
        List<String> ids=Profile.ids(a);
        if(ids.size()==1){a.toast("请至少保留一套配置");return;}
        show(new AlertDialog.Builder(a).setTitle("删除「"+current.name()+"」？")
            .setMessage("本套配置、密钥和向导草稿将永久删除。请先确认已有备份。")
            .setNegativeButton("取消",null).setPositiveButton("删除",(d,w)->{
                if(TunnelService.busy)return;
                ids.remove(current.id);
                Profile.publish(a,ids,ids.get(0));current.erase(a);a.reloadProfile();
            }).create(),null);
    }
    void exportMenu(){
        show(new AlertDialog.Builder(a).setTitle("导出全部 "+Profile.ids(a).size()+" 套配置")
            .setItems(new String[]{"加密完整备份 · 含私钥、MAC、家庭 Wi-Fi 和向导草稿","普通 JSON · 不含私钥、MAC、家庭 Wi-Fi 和草稿"},
                    (d,i)->pick(i==0?FULL:PLAIN)).setNegativeButton("取消",null).create(),null);
    }
    void pick(int request){
        if(working||TunnelService.busy)return;
        Intent i=new Intent(request==OPEN?Intent.ACTION_OPEN_DOCUMENT:Intent.ACTION_CREATE_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType(request==OPEN?"*/*":request==FULL?"application/octet-stream":"application/json");
        if(request!=OPEN)i.putExtra(Intent.EXTRA_TITLE,request==FULL?"DroidLAN.dlan":"DroidLAN.json");
        try{a.startActivityForResult(i,request);}
        catch(ActivityNotFoundException e){a.toast("设备没有可用的文件选择器");}
    }
    void file(int request,Uri uri){
        if(working||TunnelService.busy||uri==null||!"content".equals(uri.getScheme()))return;
        if(request==OPEN){
            Context app=a.getApplicationContext();
            // Probe only the fixed header. The actual import rechecks the type and size.
            run(()->{
                try(InputStream in=app.getContentResolver().openInputStream(uri)){
                    if(in==null)throw new IOException();
                    byte[] start=new byte[8];new DataInputStream(in).readFully(start);
                    return BackupCodec.isEncrypted(start)?"full":"plain";
                }
            },"无法读取备份文件",type->{
                if(type.equals("full"))password(uri,true);
                else confirmJson(uri);
            });
        }else if(request==FULL)password(uri,false);
        else if(request==PLAIN)transfer(uri,false,null);
    }
    private void confirmJson(Uri uri){
        show(new AlertDialog.Builder(a).setTitle("导入普通 JSON？")
                .setMessage("保留原配置，追加导入项并切换到文件中选中的配置。每项将重新生成私钥和 MAC，需要更新对应路由器的 Peer。请只导入可信文件。")
                .setNegativeButton("取消",null).setPositiveButton("导入",(d,w)->transfer(uri,true,null)).create(),
                ()->confirmJson(uri));
    }
    private EditText pass(LinearLayout p,String hint){
        EditText e=new EditText(a);e.setHint(hint);e.setSingleLine();
        e.setInputType(InputType.TYPE_CLASS_TEXT|InputType.TYPE_TEXT_VARIATION_PASSWORD);
        e.setSaveEnabled(false);e.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        a.block(p,e);return e;
    }
    private void password(Uri uri,boolean importing){
        LinearLayout p=a.column();a.pad(p,22,12);
        a.block(p,a.text(importing?"追加导入所有配置和原密钥，自动切换到备份中的选中项。请只导入可信文件。":
                "备份包含所有私钥和向导草稿。请妥善保管密码，忘记后无法恢复。",14,a.ui.sub,false));
        a.gap(p,10);
        EditText first=pass(p,importing?"备份密码":"密码至少 8 个字符"),again=importing?null:pass(p,"再次输入密码");
        // Retain the selected document and action only. A new Activity gets empty fields.
        AlertDialog d=show(new AlertDialog.Builder(a).setTitle(importing?"恢复加密备份":"设置备份密码")
                .setView(p).setNegativeButton("取消",null).setPositiveButton(importing?"导入":"加密并保存",null).create(),
                ()->password(uri,importing));
        d.getButton(DialogInterface.BUTTON_POSITIVE).setOnClickListener(v->{
            if(first.length()<8){first.setError("至少 8 个字符");return;}
            if(again!=null&&!TextUtils.equals(first.getText(),again.getText())){again.setError("两次密码不同");return;}
            char[] secret=new char[first.length()];
            first.getText().getChars(0,secret.length,secret,0);
            first.setText("");if(again!=null)again.setText("");
            d.dismiss();transfer(uri,importing,secret);
        });
    }
    private static byte[] read(Context ctx,Uri uri)throws IOException{
        try(InputStream input=ctx.getContentResolver().openInputStream(uri)){
            if(input==null)throw new IOException();
            ByteArrayOutputStream bytes=new ByteArrayOutputStream();
            byte[] buf=new byte[8192];int n;
            while((n=input.read(buf))!=-1){
                if(bytes.size()+n>ProfileArchive.MAX_BYTES)throw new IOException();
                bytes.write(buf,0,n);
            }
            return bytes.toByteArray();
        }
    }
    private void transfer(Uri uri,boolean importing,char[] password){
        Context ctx=a.getApplicationContext();
        run(()->{
            byte[] data=null;
            try{
                if(importing){
                    data=read(ctx,uri);
                    int count=ProfileArchive.importProfiles(ctx,data,password);
                    return "已追加 "+count+" 套配置";
                }
                data=ProfileArchive.exportProfiles(ctx,password);
                try(OutputStream out=ctx.getContentResolver().openOutputStream(uri,"wt")){
                    if(out==null)throw new IOException();
                    out.write(data);out.flush();
                }
                return password==null?"全部配置已导出为 JSON":"加密备份已保存";
            }finally{
                if(password!=null)Arrays.fill(password,'\0');
                if(data!=null)Arrays.fill(data,(byte)0);
            }
        },importing?"请检查密码、文件格式和完整性。原有配置保持不变。":"无法保存备份，请检查存储位置、空间和本机密钥。");
    }
}
