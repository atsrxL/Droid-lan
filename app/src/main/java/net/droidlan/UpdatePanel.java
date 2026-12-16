package net.droidlan;

import android.content.Intent;
import android.net.Uri;
import android.provider.Settings;
import java.io.IOException;
import java.util.Locale;

/** Checks run only on demand. The system installer handles user consent. */
final class UpdatePanel {
    private final MainActivity a;
    private UpdatePanel(MainActivity activity){a=activity;}
    static void open(MainActivity a){new UpdatePanel(a).load(null,true);}
    private Sheet sheet(){
        Sheet s=a.sheet("应用更新");
        s.field("当前版本",AppUpdate.version(a));
        s.field("更新来源","atsrxL/Droid-lan · GitHub Releases");
        return s;
    }
    private void load(AppUpdate target,boolean resume){
        Sheet progress=sheet();
        progress.paragraph(target==null?"正在检查正式版和实验预览版…":"正在下载安装包并核对 SHA-256、包名、版本和签名…");
        progress.show();
        new Thread(()->{
            try{
                if(target!=null)target.download(a);
                AppUpdate cached=resume?AppUpdate.cached(a):null;
                AppUpdate result=cached==null?AppUpdate.check(a):cached;
                a.runOnUiThread(()->{
                    if(progress.dialog.isShowing())show(result,cached!=null);
                });
            }catch(IOException|RuntimeException failure){
                String reason=failure instanceof IOException&&failure.getCause()==null&&
                        failure.getClass()==IOException.class?failure.getMessage():"无法连接 GitHub 或读取安装包，请检查网络和存储空间。";
                a.runOnUiThread(()->{
                    if(!progress.dialog.isShowing())return;
                    Sheet error=sheet();error.note("info",reason,a.ui.caution,a.ui.amber);
                    error.actions("发布页面",this::releases,"重试",()->load(target,resume),false);
                    error.show();
                });
            }
        },"release-check").start();
    }
    private void show(AppUpdate apk,boolean cached){
        Sheet s=sheet();
        if(apk==null){
            s.note("check","未发现更高版本的安装包",a.ui.positive,a.ui.mint);
            s.actions("发布页面",this::releases,"完成",()->{},false);
        }else{
            s.field(cached?"已验证":"可用版本",apk.version);
            s.field("安装包",String.format(Locale.ROOT,"%.1f MiB",apk.size/1048576.0));
            if(!cached){
                s.paragraph("包含实验预览版。验证通过后仍需由你确认安装。");
                s.actions("发布说明",()->browse(AppUpdate.RELEASES+"/tag/v"+apk.version),"下载更新",()->load(apk,true),false);
            }else{
                s.note("check","安装包摘要、应用签名与版本校验通过",a.ui.positive,a.ui.mint);
                boolean busy=active();
                boolean allowed=a.getPackageManager().canRequestPackageInstalls();
                if(busy)s.paragraph("请先断开隧道、关闭专用热点并暂停请求记录，再点「检查更新」继续安装。已下载的安装包可以离线使用。");
                else if(!allowed)s.paragraph("请允许 Droid LAN 安装应用，然后返回并再次点击「检查更新」。");
                else s.paragraph("覆盖安装会关闭应用，已有配置会保留。");
                s.actions("检查新版",()->load(null,false),busy?"知道了":allowed?"安装更新":"授权安装",()->{
                    if(busy)return;
                    if(active()){a.toast("请先停止运行中的服务");return;}
                    if(!allowed)launch(new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,Uri.parse("package:"+a.getPackageName())));
                    else launch(new Intent(Intent.ACTION_VIEW).setDataAndType(UpdateProvider.APK,UpdateProvider.MIME)
                            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION));
                },false);
            }
        }
        s.show();
    }
    static boolean active(){
        return TunnelService.busy||LocalApService.session()!=null||TrafficService.state!=TrafficService.State.IDLE;
    }
    private void releases(){browse(AppUpdate.RELEASES);}
    private void browse(String url){launch(new Intent(Intent.ACTION_VIEW,Uri.parse(url)));}
    private void launch(Intent intent){
        try{a.startActivity(intent);}
        catch(android.content.ActivityNotFoundException|SecurityException unavailable){a.toast("系统无法打开此操作，请通过 GitHub Releases 手动更新");}
    }
}
