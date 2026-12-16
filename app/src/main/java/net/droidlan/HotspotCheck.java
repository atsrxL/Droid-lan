package net.droidlan;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;
import org.json.JSONObject;
import static net.droidlan.TunnelService.*;

/** A read-only su process, separate from the session and its stdin control pipe. */
final class HotspotCheck {
    private HotspotCheck(){}

    private static int liveGuard(){
        if(address.isEmpty()||hotspotReport.isEmpty())return 0;
        try{return new JSONObject(hotspotReport).optInt("Guard",0);}
        catch(org.json.JSONException invalid){return 0;}
    }
    static JSONObject read(MainActivity a,boolean clients){
        Process proc=null;
        try{
            proc=new ProcessBuilder("su","-c",
                "IFS= read -r dir || exit 1\nexec \"$dir/libdroute.so\" "+(clients?"--local-clients":"--hotspot-check")).start();
            try(OutputStream out=proc.getOutputStream()){
                out.write((a.getApplicationInfo().nativeLibraryDir+"\n"+liveGuard()+"\n").getBytes(StandardCharsets.UTF_8));
            }
            // The helper emits one bounded JSON line with fixed fields only.
            if(!proc.waitFor(12,TimeUnit.SECONDS)||proc.exitValue()!=0)return null;
            try(BufferedReader input=new BufferedReader(new InputStreamReader(proc.getInputStream(),StandardCharsets.UTF_8))){
                JSONObject result=new JSONObject(input.readLine());
                return input.readLine()==null?result:null;
            }
        }catch(InterruptedException interrupted){
            Thread.currentThread().interrupt();return null;
        }catch(IOException|org.json.JSONException|RuntimeException denied){
            return null;
        }finally{
            if(proc!=null&&proc.isAlive())proc.destroyForcibly();
        }
    }

    // A positive preflight can start setup, never turn on frame forwarding.
    static void inspect(MainActivity a,Runnable proceed){
        String selected=Profile.selected(a);
        Sheet sheet=a.sheet("热点桥接预检");
        sheet.note("pulse","正在只读检查热点和系统卸载…",a.ui.action,a.ui.soft);
        sheet.paragraph("无需先开启热点。需要 Root，不修改系统设置或当前连接。关闭此窗口会取消后续操作。");
        sheet.show();
        new Thread(()->{
            JSONObject result=read(a,false);
            a.runOnUiThread(()->{
                if(a.isDestroyed()||a.isFinishing()||!sheet.dialog.isShowing())return;
                if(!selected.equals(Profile.selected(a))){sheet.dialog.dismiss();return;}
                String status=result==null?"":result.optString("Status");
                boolean candidate="candidate".equals(status), waiting="waiting".equals(status);
                if(proceed!=null&&(candidate||waiting)){
                    sheet.dialog.dismiss();
                    if(LocalApService.session()!=null){a.toast("请先停止专用热点，再启用家庭桥接");return;}
                    proceed.run();
                    return;
                }
                sheet.body.removeAllViews();
                boolean blocked=!candidate&&!waiting;
                sheet.note(blocked?"wifi":"pulse",blocked?"暂不能桥接":waiting?"等待开启热点":"仍需连接时验证",
                    blocked?a.ui.caution:a.ui.action,blocked?a.ui.amber:a.ui.soft);
                if(result==null)sheet.paragraph("未取得检查结果。请核实 KernelSU 授权，确认原生组件可执行后再试。");
                else{
                    sheet.paragraph(result.optString("Reason","无法确认隔离条件"));
                    a.gap(sheet.body,8);
                    sheet.field("无线角色",result.optString("Radio"));
                    sheet.field("共享上行",result.optString("Uplink"));
                    sheet.field("硬件设置",result.optString("Hardware"));
                    sheet.field("硬件 HAL",result.optString("HAL"));
                    sheet.field("BPF 覆盖项",result.optString("Override"));
                    sheet.field("BPF 配置",result.optString("Config"));
                    sheet.field("BPF 协调器",result.optString("Coordinator"));
                    sheet.field("监控状态",result.optString("Polling"));
                    sheet.field("BPF 规则",result.optString("Rules"));
                    sheet.field("BPF 流量",result.optString("Bytes"));
                    sheet.field("接口过滤",result.optString("Hooks"));
                    a.gap(sheet.body,10);
                    sheet.paragraph("开发者选项中的网络共享硬件加速只控制硬件。软件 BPF 取决于系统共享模块。计数覆盖全系统，未增长也不能证明没有旁路。");
                    if(!hotspotReport.isEmpty())sheet.paragraph("已连接时，过滤器可能包含本会话的隔离规则。");
                }
                if(blocked)sheet.paragraph("当前连接和配置保持不变。如只需要手机隧道，请关闭本配置的热点桥接。");
                sheet.actions("关闭",()->{},"重新检查",()->inspect(a,proceed),false);
            });
        },"hotspot-check").start();
    }

    static void before(MainActivity a,Profile target,Runnable next){
        if(!target.hotspot){next.run();return;}
        inspect(a,next);
    }
}
