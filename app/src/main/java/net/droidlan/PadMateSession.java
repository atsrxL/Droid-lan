package net.droidlan;

import android.content.Context;
import android.net.wifi.SoftApConfiguration;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.RemoteException;
import android.os.SystemClock;
import java.security.SecureRandom;
import java.util.LinkedHashMap;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import net.droidlan.ipc.PadMateProtocol;
import static net.droidlan.ipc.PadMateProtocol.*;

/** State is confined to the main thread and scoped to one in-memory radio reservation. */
final class PadMateSession {
    private static final Handler main=new Handler(Looper.getMainLooper());
    private static final Result idle=new Result(IDLE,""),pending=new Result(PENDING,"");
    // No credentials or listeners survive release. A retry of a completed request must not start a new radio.
    private static final LinkedHashMap<String,Result> ended=new LinkedHashMap<>();
    private static PadMateSession releasing;
    private Thread closingRadio;
    private String releaseCause;
    java.util.function.Consumer<Boolean> handover;
    private final String id;
    private final Context app;
    private IBinder listener;
    private IBinder.DeathRecipient death;
    private boolean ready;
    private int clients=-1;
    private long lastLeft;
    private final Runnable timeout=()->fail("PadMate 桥接等待超时");
    private final Runnable abandoned=()->fail("PadMate 已断开，已释放专属热点");

    private PadMateSession(Context app,String id){this.app=app;this.id=id;}

    static LocalApService.Config generate(int band){
        SecureRandom random=new SecureRandom();
        String symbols="abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789";
        StringBuilder text=new StringBuilder();
        for(int i=0;i<26;i++)text.append(symbols.charAt(random.nextInt(symbols.length())));
        return new LocalApService.Config("PadMate-Y700"+text.substring(0,6),text.substring(6),
                band==0?SoftApConfiguration.BAND_2GHZ:band);
    }
    private static Result failure(String reason){return new Result(FAILED,reason);}
    private static Result remember(String id,Result result){
        if(ended.size()>=32)ended.remove(ended.keySet().iterator().next());
        ended.put(id,result);
        return result;
    }
    static Result handle(Context app,int op,String id,int band,IBinder listener){
        if(releasing!=null)releasing.checkRelease();
        if(releasing!=null&&releasing.id.equals(id))return new Result(STOPPING,"");
        if(ended.containsKey(id))return ended.get(id);
        LocalApService.Session s=LocalApService.session();
        if(s!=null&&s.padMate!=null&&s.padMate.id.equals(id)){
            if(op==STOP||!PadMateService.allowed(app)){
                s.finish("");
                return releasing==null?idle:new Result(STOPPING,"");
            }
            s.padMate.observe(listener);
            return s.padMate.snapshot(s);
        }
        if(op!=REQUEST)return op==STOP?remember(id,idle):idle;
        String issue=startProblem(app);
        if(!issue.isEmpty())return remember(id,failure(issue));
        PadMateSession request=new PadMateSession(app,id);
        LocalApService.enqueue(app,generate(band),true,request);
        s=LocalApService.session();
        if(s==null||s.padMate!=request){
            String error=LocalApService.failure;
            return remember(id,failure(error.isEmpty()?"无法创建专属热点":error));
        }
        request.observe(listener);
        main.postDelayed(request.timeout,60000);
        return pending;
    }
    private static String startProblem(Context app){
        if(!PadMateService.allowed(app))return "请在 Droid LAN 热点页打开「允许 PadMate 调用」";
        if(!LocalApService.supported(app))return "需要支持蜂窝和 Wi-Fi 的 Android 17 手机";
        if(LocalApService.session()!=null||LocalApService.loading()||releasing!=null)return "已有专用热点或正在切换";
        Profile profile=new Profile(app);
        if(profile.sharedBridge()||TunnelService.effective(profile).sharedBridge()||TunnelService.sharedIsolated)
            return "系统共享桥接正在使用或隔离中";
        if(TunnelService.checking||TunnelService.restarting||TunnelService.waiting||TunnelService.changingLayer
                ||TunnelService.busy&&!TunnelService.wgOnly()&&TunnelService.address.isEmpty())
            return "请等待手机隧道切换完成";
        if(TunnelService.busy&&TunnelService.transportChanged(app,profile))return "请先应用手机隧道配置";
        return TunnelService.connectionProblem(app,profile);
    }

    static void revoke(){
        LocalApService.Session s=LocalApService.session();
        if(s!=null&&s.padMate!=null)s.finish("");
    }
    private void fail(String reason){
        LocalApService.Session s=LocalApService.session();
        if(s!=null&&s.padMate==this)s.finish(reason);
    }
    static void detached(){
        LocalApService.Session s=LocalApService.session();
        if(s!=null&&s.padMate!=null)s.padMate.disconnected();
    }
    private void disconnected(){
        forgetListener();
        main.removeCallbacks(abandoned);
        main.postDelayed(abandoned,45000);
    }
    private void forgetListener(){
        if(listener!=null&&death!=null){
            try{listener.unlinkToDeath(death,0);}catch(java.util.NoSuchElementException ignored){}
        }
        listener=null;death=null;
    }
    private void observe(IBinder next){
        if(listener==next)return;
        forgetListener();
        main.removeCallbacks(abandoned);
        listener=next;
        death=()->main.post(()->{if(listener==next)disconnected();});
        try{next.linkToDeath(death,0);}catch(RemoteException gone){disconnected();}
    }
    private void signal(){
        if(listener!=null)try{PadMateProtocol.changed(listener);}catch(RemoteException gone){disconnected();}
    }

    // Never infer ownership from the SSID, a generic "hotspot on" bit, or a previous tunnel's report.
    private Result snapshot(LocalApService.Session s){
        if(!s.profileId.equals(Profile.selected(app))){
            fail("隧道配置已切换");
            return terminal();
        }
        if(!s.bridgeError.isEmpty()){
            fail(s.bridgeError);
            return terminal();
        }
        Profile live=TunnelService.effective(null);
        boolean bound=live!=null&&s.active()&&s.profileId.equals(live.id)&&TunnelService.localSelected(live);
        if(!bound||s.pending||s.granting||TunnelService.address.isEmpty()||TunnelService.restarting
                ||TunnelService.changingLayer||TunnelService.sharedIsolated)return pending;
        try{
            JSONObject report=new JSONObject(TunnelService.hotspotReport);
            if(!HotspotPanel.ready(report)||report.optInt("Guard",0)<=0||!report.has("Clients"))return pending;
            JSONArray associated=report.optJSONArray("Clients");
            if(associated==null&&!report.isNull("Clients"))return pending;
            int count=associated==null?0:associated.length();
            if(clients>0&&count==0)lastLeft=SystemClock.elapsedRealtime();
            return new Result(READY,"",count,report.optLong("ApBytes",-1),lastLeft,
                    s.config.name,s.config.password,"WPA2/WPA3".equals(s.securityLabel())?3:1);
        }catch(JSONException invalid){return pending;}
    }
    private Result terminal(){return releasing==this?new Result(STOPPING,""):ended.get(id);}
    static void refresh(){
        LocalApService.Session s=LocalApService.session();
        if(s==null||s.padMate==null)return;
        PadMateSession request=s.padMate;
        Result result=request.snapshot(s);
        if(s!=LocalApService.session())return;
        boolean live=result.state==READY;
        boolean changed=request.ready!=live||live&&((request.clients>0)!=(result.clients>0));
        if(request.ready!=live){
            main.removeCallbacks(request.timeout);
            if(!live)main.postDelayed(request.timeout,75000);
        }
        request.ready=live;
        request.clients=result.clients;
        if(live)request.settleHandover(true);
        if(changed)request.signal();
    }
    private void settleHandover(boolean ready){
        java.util.function.Consumer<Boolean> callback=handover;
        handover=null;
        if(callback!=null)callback.accept(ready);
    }
    void ended(String cause,Thread radio){
        settleHandover(false);
        main.removeCallbacks(timeout);
        main.removeCallbacks(abandoned);
        releaseCause=cause;
        closingRadio=radio;
        releasing=this;
        if(checkRelease())return;
        new Thread(()->{
            try{radio.join(10000);}catch(InterruptedException e){Thread.currentThread().interrupt();}
            main.post(()->{if(!checkRelease())forgetListener();});
        },"padmate-release").start();
    }
    // A late radio exit is observed on the next IPC. A timeout cannot prove release.
    private boolean checkRelease(){
        if(releasing!=this)return true;
        if(closingRadio!=null&&closingRadio.isAlive())return false;
        releasing=null;
        closingRadio=null;
        remember(id,releaseCause.isEmpty()?idle:failure(releaseCause));
        signal();
        forgetListener();
        main.removeCallbacks(abandoned);
        return true;
    }
}
