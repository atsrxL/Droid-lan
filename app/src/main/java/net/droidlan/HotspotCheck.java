package net.droidlan;

import android.content.Context;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;
import org.json.JSONObject;
import static net.droidlan.TunnelService.*;

/** A read-only su process, separate from the session and its stdin control pipe. */
final class HotspotCheck {
    private static final String CMD_CLIENTS="IFS= read -r dir || exit 1\nexec \"$dir/libdroute.so\" --local-clients";
    private static final String CMD_SHARED="IFS= read -r dir || exit 1\nexec \"$dir/libdroute.so\" --hotspot-check";
    private static final String CMD_LOCAL="IFS= read -r dir || exit 1\nexec \"$dir/libdroute.so\" --hotspot-check-local";

    private HotspotCheck(){}

    /** A manual, page-local snapshot. Discard even a late reply when the radio or mode changes. */
    static final class Clients {
        private LocalApService.Session session;
        private int revision;
        boolean reading;
        JSONObject data;

        void bind(LocalApService.Session standalone){
            if(session==standalone)return;
            session=standalone;revision++;
            reading=false;data=null;
        }
        String action(){
            return reading?"正在读取…":data==null?"读取终端 · Root":"刷新终端 · Root";
        }
        void inspect(MainActivity a){
            if(reading||session==null||session!=LocalApService.session()||!session.active()||
                    session.pending||usesOwner(LocalApService.ownerId()))return;
            int request=revision;
            reading=true;a.refresh();
            new Thread(()->{
                JSONObject result=read(a,true);
                a.runOnUiThread(()->{
                    if(a.isDestroyed()||request!=revision||session!=LocalApService.session())return;
                    reading=false;data=result==null?new JSONObject():result;
                    a.refresh();
                });
            },"local-ap-clients").start();
        }
    }

    private static int liveGuard(){
        if(address.isEmpty()||hotspotReport.isEmpty())return 0;
        try{return new JSONObject(hotspotReport).optInt("Guard",0);}
        catch(org.json.JSONException invalid){return 0;}
    }
    static JSONObject read(MainActivity a,boolean clients){
        return read(a,clients,clients?"":LocalApService.ownerId());
    }
    private static JSONObject read(Context a,boolean clients,String owner){
        if(!Profile.hasCellular(a))return null;
        Process proc=null;
        try{
            boolean local=!clients&&!owner.isEmpty();
            String cmd=clients?CMD_CLIENTS:local?CMD_LOCAL:CMD_SHARED;
            // A newly created AP must not borrow the previous reservation's filter token.
            int guard=local&&!boundTo(owner)?0:liveGuard();
            String payload=a.getApplicationInfo().nativeLibraryDir+"\n"+guard+(local?" "+owner:"")+"\n";
            proc=new ProcessBuilder("su","-c",cmd).start();
            try(OutputStream out=proc.getOutputStream()){
                out.write(payload.getBytes(StandardCharsets.UTF_8));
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

    static String localProblem(Context context,String owner){
        JSONObject result=read(context,false,owner);
        if(result==null)return "未取得检查结果，请检查 Root 授权。";
        if("candidate".equals(result.optString("Status")))return "";
        String reason=result.optString("Reason");
        return reason.isEmpty()?"无法确认当前热点的隔离条件。":reason;
    }

    private static void refuse(MainActivity a,String reason,Runnable retry){
        Sheet sheet=a.sheet("热点桥接预检");
        sheet.note("wifi","暂不能桥接",a.ui.caution,a.ui.amber);
        sheet.paragraph(reason);
        sheet.paragraph("预检仅用于桥接。你仍可在首页单独连接手机隧道。");
        sheet.actions("关闭",()->{},"重新检查",retry,false);
        sheet.show();
    }

    private static void runCheck(MainActivity a,boolean local,String expectedOwner,Runnable proceed,Runnable retry){
        String selected=Profile.selected(a);
        Sheet sheet=a.sheet("热点桥接预检");
        sheet.note("pulse",local?"正在只读检查Root 专用热点和隔离条件…":"正在只读检查热点和系统卸载…",a.ui.action,a.ui.soft);
        sheet.paragraph(local
            ?"将核验当前 Root 专用热点身份、卸载状态和接口过滤。仅用于隔离测试 VLAN，不修改系统设置或当前连接。关闭此窗口会取消后续操作。"
            :"无需先开启热点。需要 Root，不修改系统设置或当前连接。关闭此窗口会取消后续操作。");
        sheet.show();
        new Thread(()->{
            JSONObject result=read(a,false,local?expectedOwner:"");
            a.runOnUiThread(()->{
                if(a.isDestroyed()||a.isFinishing()||!sheet.dialog.isShowing())return;
                if(!selected.equals(Profile.selected(a))){sheet.dialog.dismiss();return;}
                String currentOwner=LocalApService.ownerId();
                boolean ownerOk=local?expectedOwner.equals(currentOwner):LocalApService.session()==null;
                String status=result==null?"":result.optString("Status");
                boolean candidate="candidate".equals(status);
                boolean waiting=!local&&"waiting".equals(status);
                if(proceed!=null&&ownerOk&&(candidate||waiting)){
                    sheet.dialog.dismiss();
                    proceed.run();
                    return;
                }
                sheet.body.removeAllViews();
                boolean blocked=!ownerOk||(!candidate&&!waiting);
                sheet.note(blocked?"wifi":"pulse",blocked?"暂不能桥接":waiting?"等待开启热点":"仍需连接时验证",
                    blocked?a.ui.caution:a.ui.action,blocked?a.ui.amber:a.ui.soft);
                if(!ownerOk){
                    sheet.paragraph(local
                        ?"检查期间专用热点已变更，请确认后重新检查。"
                        :"检测到正在运行的专用热点，系统共享热点桥接不会自动切换模式。请先停止专用热点后再试。");
                }else if(result==null){
                    sheet.paragraph("未取得检查结果。请核实 KernelSU 授权，确认原生组件可执行后再试。");
                }else{
                    sheet.paragraph(local&&"waiting".equals(status)
                        ?"自有专用热点模式必须确认当前热点满足隔离条件，不能等待开启。请核实专用热点已运行且状态稳定后重试。"
                        :result.optString("Reason","无法确认隔离条件"));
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
                    if(local)sheet.paragraph("仅限隔离测试网。请等桥接就绪后再连接终端。");
                    sheet.paragraph("开发者选项中的网络共享硬件加速只控制硬件。软件 BPF 取决于系统共享模块。计数覆盖全系统，未增长也不能证明没有旁路。");
                    if(!hotspotReport.isEmpty())sheet.paragraph("已连接时，过滤器可能包含本会话的隔离规则。");
                }
                if(blocked)sheet.paragraph("预检仅用于桥接。你仍可在首页单独连接手机隧道。");
                sheet.actions("关闭",()->{},"重新检查",retry,false);
            });
        },"hotspot-check").start();
    }

    // Once a user selects a mode, a retry cannot silently switch to the other one.
    private static void inspectMode(MainActivity a,boolean local,Runnable proceed){
        LocalApService.Session session=LocalApService.session();
        String owner=LocalApService.ownerId();
        Runnable retry=()->inspectMode(a,local,proceed);
        if(local&&owner.isEmpty()){
            refuse(a,session==null?"请先创建 Root 专用热点，再检查桥接。":"请等待 Root 专用热点启动后再试。",retry);
        }else if(!local&&session!=null){
            refuse(a,"当前配置使用系统共享热点。请先停止专用热点，或关闭桥接后重新启用专用模式。",retry);
        }else{
            runCheck(a,local,owner,proceed,retry);
        }
    }

    static void inspect(MainActivity a,Runnable proceed){
        inspectMode(a,LocalApService.session()!=null,proceed);
    }

    static void checkShared(MainActivity a,Runnable next){
        inspectMode(a,false,next);
    }
}
