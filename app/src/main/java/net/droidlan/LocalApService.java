package net.droidlan;

import android.app.*;
import android.content.Context;
import android.content.Intent;
import android.net.wifi.*;
import android.os.*;
import android.util.SparseIntArray;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Arrays;

/** One explicitly requested, local-only AP per device. All transitions run on the main thread. */
public class LocalApService extends Service {
    static final String OPEN="net.droidlan.LOCAL_AP";
    private static final String CHANNEL="local-ap", STOP="stop-local-ap";
    private static final int ID=83;
    private static volatile Session current;
    private static long requestNumber;
    private static long pendingLoad;
    static String failure="";
    static Runnable listener;
    static Runnable refreshSpeedIcon;
    private Session owned;

    static final class Config {
        final String name,password;
        final int band;
        Config(String name,String password,int band){
            this.name=name;this.password=password;this.band=band;
        }
        String problem(){
            if(name.trim().isEmpty()||name.getBytes(StandardCharsets.UTF_8).length>32
                    ||!StandardCharsets.UTF_8.newEncoder().canEncode(name)||name.matches("(?s).*\\p{Cntrl}.*"))
                return "热点名称需要 1–32 个 UTF-8 字节，不能包含控制字符。";
            if(!password.matches("[ -~]{8,63}"))return "密码需要 8–63 个可打印的英文字符、数字或符号。";
            if(band!=SoftApConfiguration.BAND_2GHZ&&band!=SoftApConfiguration.BAND_5GHZ)return "请选择一个频段。";
            return "";
        }
        String bandLabel(){return band==SoftApConfiguration.BAND_2GHZ?"2.4 GHz":"5 GHz";}
        SoftApConfiguration radio(int security){
            SparseIntArray channels=new SparseIntArray(1);
            channels.put(band,0);
            return new SoftApConfiguration.Builder()
                    .setWifiSsid(WifiSsid.fromBytes(name.getBytes(StandardCharsets.UTF_8)))
                    .setPassphrase(password,security)
                    .setChannels(channels).build();
        }
        String radioProblem(SoftApConfiguration actual){
            if(actual==null)return "热点配置缺失";
            // X70 can enable SAE transition mode while keeping WPA2-PSK clients supported.
            int security=actual.getSecurityType();
            if(security!=SoftApConfiguration.SECURITY_TYPE_WPA2_PSK
                    &&security!=SoftApConfiguration.SECURITY_TYPE_WPA3_SAE_TRANSITION)return "加密方式不符";
            if(actual.isHiddenSsid())return "热点可见性不符";
            SparseIntArray channels=actual.getChannels();
            if(channels.size()!=1||channels.keyAt(0)!=band)return "热点频段不符";
            return "";
        }
        // Only the current reservation tells us which credentials Android actually enabled.
        static Config issued(WifiSsid ssid,String password,int band){
            if(ssid==null||password==null)return null;
            byte[] bytes=ssid.getBytes();
            String name=new String(bytes,StandardCharsets.UTF_8);
            if(!Arrays.equals(bytes,name.getBytes(StandardCharsets.UTF_8)))return null;
            Config actual=new Config(name,password,band);
            return actual.problem().isEmpty()?actual:null;
        }
        static Config random(){
            SecureRandom r=new SecureRandom();
            String chars="abcdefghijkmnpqrstuvwxyzABCDEFGHJKLMNPQRSTUVWXYZ23456789";
            StringBuilder key=new StringBuilder();
            for(int i=0;i<16;i++)key.append(chars.charAt(r.nextInt(chars.length())));
            return new Config("DroidLAN-"+(1000+r.nextInt(9000)),key.toString(),SoftApConfiguration.BAND_2GHZ);
        }
    }

    static Session session(){return current;}
    static String ownerId(){
        Session s=current;
        return s==null?"":s.owner;
    }
    static void changed(){
        PadMateSession.refresh();
        LanTile.refresh();
        SystemLink.refreshIcons();
        if(listener!=null)listener.run();
    }

    static boolean loading(){return pendingLoad!=0;}
    static boolean supported(Context context){
        return Build.VERSION.SDK_INT>=37&&Profile.hasCellular(context)
                &&context.getPackageManager().hasSystemFeature(android.content.pm.PackageManager.FEATURE_WIFI);
    }
    static void quickStart(Context context,boolean forceBridge){
        if(loading()||current!=null)return;
        Context app=context.getApplicationContext();
        if(!supported(app)){failure="专用热点需要支持蜂窝网络和 Wi-Fi 的 Android 17 设备。";changed();return;}
        loadAndStart(app,forceBridge);
    }
    static void loadAndStart(Context app,boolean forceBridge){
        if(loading()||current!=null)return;
        Profile p=new Profile(app);
        if(p.sharedBridge()||TunnelService.effective(p).sharedBridge()||TunnelService.sharedIsolated){
            failure="请先停用系统共享桥接并完成重连。";changed();return;
        }
        long ticket=pendingLoad=++requestNumber;
        failure="";changed();
        LocalApSettings.loadForStart(app,stored->{
            if(pendingLoad!=ticket)return;
            pendingLoad=0;
            if(stored==null)failure="无法读取或保存专用热点，请检查热点配置。";
            else if(!p.id.equals(Profile.selected(app)))failure="隧道配置已切换，请重新启动热点。";
            else if(current==null){
                enqueue(app,stored.config,forceBridge||stored.autoBridge);
                if(current!=null)current.fromTile=forceBridge;
            }
            changed();
            if(current==null&&!failure.isEmpty())android.widget.Toast.makeText(app,failure,android.widget.Toast.LENGTH_LONG).show();
        });
    }

    // Credentials never enter an Intent, a Bundle, a log, a notification or profile storage.
    static void enqueue(Context context,Config config,boolean autoBridge){
        enqueue(context,config,autoBridge,null);
    }
    static void enqueue(Context context,Config config,boolean autoBridge,PadMateSession padMate){
        if(!Profile.hasCellular(context)||current!=null)return;
        pendingLoad=0;
        if(!config.problem().isEmpty()){failure=config.problem();changed();return;}
        Profile p=new Profile(context);
        Profile live=TunnelService.effective(p);
        if(p.hotspot&&!p.localBridge||live.hotspot&&!live.localBridge){
            failure="请先停用家庭桥接并完成待应用的重连。";changed();return;
        }
        failure="";current=new Session(config,p.id,autoBridge);
        current.padMate=padMate;
        try{
            if(context.startForegroundService(new Intent(context,LocalApService.class))==null){
                current=null;failure="未能启动专用热点服务。";
            }
        }catch(RuntimeException unavailable){
            current=null;failure="无法启动专用热点服务，请在应用前台重试。";
        }
        changed();
    }

    static void stop(Context context){
        if(loading()){pendingLoad=0;changed();}
        Session session=current;
        if(session==null)return;
        // A queued foreground start still needs to run onStartCommand before stopping.
        session.finish("");
    }

    static void cancelPendingBridge(){
        Session s=current;
        if(s!=null&&s.pending){
            s.cancelProbe();
            s.result("已取消自动桥接。");
        }
    }

    static final class Session {
        final Config config;
        final String profileId;
        PadMateSession padMate;
        private RootApClient client;
        private Runnable ended;
        private String securityLabel="";
        private volatile String owner="";
        private Thread worker,probe;
        boolean pending,granting,fromTile;
        private long ticket;
        String target;
        String bridgeError="";
        Session(Config config,String profileId,boolean autoBridge){
            this.config=config;this.profileId=target=profileId;pending=autoBridge;
        }
        boolean active(){return !owner.isEmpty();}
        String securityLabel(){return securityLabel;}
        void startRoot(String apk,Runnable ready){
            client=new RootApClient(apk,config,(label,id)->{
                if(this!=current)return;
                started(label,id);
                ready.run();
            },this::finish);
            worker=new Thread(client,"root-ap");
            worker.start();
        }
        void started(String label,String id){
            if(this!=current)return;
            securityLabel=label;
            owner=id;
            if(refreshSpeedIcon!=null)refreshSpeedIcon.run();
        }
        String errorFor(String profile){
            return target.equals(profile)?bridgeError:"";
        }
        private void cancelProbe(){
            Thread old=probe;
            probe=null;
            if(old!=null)old.interrupt();
        }
        void result(String error){
            pending=false;ticket=0;
            bridgeError=error;
            changed();
        }
        boolean claim(long id){
            if(ticket==0||ticket!=id)return false;
            ticket=0;
            return true;
        }
        void launched(){
            granting=true;
            result("");
        }
        void clearBridge(){
            granting=false;
            bridgeError="";
        }
        boolean awaitingReady(String profile){
            return granting&&target.equals(profile)&&TunnelService.boundTo(owner);
        }
        void confirmed(Context app,String profile){
            if(!target.equals(profile)||!profile.equals(Profile.selected(app)))return;
            Profile p=new Profile(app);
            if(padMate==null&&granting&&!p.localBridge&&!p.saveBridge(true,true)){
                TunnelService.log("桥接已就绪，未能保存开关，本次连接仍有效");
                android.widget.Toast.makeText(app,"桥接已就绪，未能保存开关",android.widget.Toast.LENGTH_LONG).show();
            }
            clearBridge();
            changed();
        }
        // One read-only probe per request. The native session still verifies the
        // reservation and both directions of isolation before admitting clients.
        void bridge(Context context,String target){
            if(this!=current||!active()||probe!=null||ticket!=0)return;
            if(padMate!=null&&!profileId.equals(target)){finish("隧道配置已切换");return;}
            this.target=target;
            Context app=context.getApplicationContext();
            if(!target.equals(Profile.selected(app))){result("隧道配置已切换，请重新启用桥接。");return;}
            pending=true;bridgeError="";changed();
            String token=owner;
            Handler main=new Handler(Looper.getMainLooper());
            probe=new Thread(()->{
                Thread request=Thread.currentThread();
                String issue=HotspotCheck.localProblem(app,token);
                main.post(()->{
                    if(current!=this||probe!=request||!token.equals(owner))return;
                    probe=null;
                    if(!issue.isEmpty()){result(issue);return;}
                    applyBridge(app,target);
                });
            },"local-ap-bridge");
            probe.start();
        }
        private void applyBridge(Context app,String target){
            Profile p=new Profile(app);
            if(!p.id.equals(target)){result("隧道配置已切换，请重新启用桥接。");return;}
            String invalid=TunnelService.connectionProblem(app,p);
            if(!invalid.isEmpty()){result(invalid);return;}
            boolean reconnect=TunnelService.busy;
            if(TunnelService.checking||TunnelService.restarting||
                    reconnect&&!TunnelService.waiting&&TunnelService.address.isEmpty()&&!TunnelService.wgOnly()){
                result("隧道正在切换，请稍后重试。");return;
            }
            Profile live=TunnelService.effective(p);
            if(p.hotspot&&!p.localBridge||live.hotspot&&!live.localBridge){
                result("请先停用系统共享桥接并完成重连。");return;
            }
            ticket=++requestNumber;
            try{
                Intent command=new Intent(app,TunnelService.class)
                        .setAction(reconnect?TunnelService.RECONNECT:TunnelService.START)
                        .putExtra("apOwner",owner).putExtra("apProfile",target).putExtra("apRequest",ticket);
                if((reconnect?app.startService(command):app.startForegroundService(command))==null)
                    result("未能启动隧道，请重新尝试。");
            }catch(RuntimeException unavailable){
                result("无法启动隧道，请在应用前台重试。");
            }
        }
        void finish(String cause){
            if(this!=current)return;
            cancelProbe();
            boolean wasActive=active();
            owner="";current=null;failure=cause;
            if(client!=null)client.stop();
            if(padMate!=null)padMate.ended(cause,worker);
            if(ended!=null)ended.run();
            changed();
            if(wasActive&&refreshSpeedIcon!=null)refreshSpeedIcon.run();
        }
    }

    // Release only the Binder reservation used by this tunnel. Keep the native
    // quarantine until the owner pipe has closed, without blocking the UI.
    static void stopBound(String id,Runnable done){
        stopBound(id,"",done);
    }
    static void stopBound(String id,String reason,Runnable done){
        Session s=current;
        if(s==null||id.isEmpty()||!s.owner.equals(id)){done.run();return;}
        // TunnelService is already unwinding this worker. Do not start a second disconnect.
        if(s.padMate!=null)s.padMate.handover=null;
        s.finish(reason);
        new Thread(()->{
            try{if(s.worker!=null)s.worker.join(4000);}catch(InterruptedException e){Thread.currentThread().interrupt();}
            done.run();
        },"ap-release").start();
    }

    @Override public void onTaskRemoved(Intent rootIntent){
        if(owned!=null&&!TunnelService.usesOwner(owned.owner))owned.finish("");
    }

    private final Handler handler=new Handler(Looper.getMainLooper());
    private final Runnable timeout=()->{
        if(owned!=null&&!owned.active())owned.finish("等待系统启动热点超时，请检查 Wi-Fi 状态后重试。");
    };
    private void foreground(String status){
        NotificationManager manager=getSystemService(NotificationManager.class);
        manager.createNotificationChannel(new NotificationChannel(CHANNEL,"专用热点",NotificationManager.IMPORTANCE_LOW));
        PendingIntent open=PendingIntent.getActivity(this,ID,new Intent(this,MainActivity.class)
                .setAction(OPEN).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),PendingIntent.FLAG_IMMUTABLE);
        PendingIntent stop=PendingIntent.getService(this,ID,new Intent(this,LocalApService.class)
                .setAction(STOP),PendingIntent.FLAG_IMMUTABLE);
        startForeground(ID,new Notification.Builder(this,CHANNEL)
                .setSmallIcon(owned!=null&&owned.active()?R.drawable.ap_idle:R.drawable.notify).setContentTitle("Droid LAN · 专用热点")
                .setContentText(status).setContentIntent(open).setOngoing(true).setOnlyAlertOnce(true)
                .addAction(new Notification.Action.Builder(null,"停止热点",stop).build()).build());
    }
    @Override public IBinder onBind(Intent intent){return null;}
    @Override public int onStartCommand(Intent intent,int flags,int id){
        SystemLink.attach(this);
        if(!Profile.hasCellular(this)||current==null||intent==null||STOP.equals(intent.getAction())){
            if(current==null&&intent!=null&&!STOP.equals(intent.getAction())){
                foreground("已取消创建专用热点");
                stopForeground(STOP_FOREGROUND_REMOVE);
            }
            if(current!=null)current.finish("");
            stopSelfResult(id);
            return START_NOT_STICKY;
        }
        if(owned==current)return START_NOT_STICKY;
        final Session s=owned=current;
        s.ended=()->{handler.removeCallbacks(timeout);stopForeground(STOP_FOREGROUND_REMOVE);stopSelf();};
        try{
            foreground("正在通过 Root 创建专用热点");
            handler.postDelayed(timeout,30000);
            startRadio(s,()->{
                handler.removeCallbacks(timeout);
                foreground("Root 专用热点已启动 · 点击查看桥接状态");
                if(s.pending)s.bridge(this,s.profileId);
                else{
                    Profile p=new Profile(this);
                    if(s.bridgeError.isEmpty()&&s.profileId.equals(p.id)&&p.localBridge&&!p.saveBridge(false,false))
                        s.result("热点设置保存失败。");
                    else changed();
                }
            });
        }catch(SecurityException denied){s.finish("系统拒绝启动，请检查 Root 授权及热点限制。");}
        catch(RuntimeException refused){s.finish("系统无法创建专用热点，请检查是否有其他热点正在运行。");}
        return START_NOT_STICKY;
    }

    static String reason(int code){
        switch(code){
            case WifiManager.LocalOnlyHotspotCallback.ERROR_NO_CHANNEL:return "所选频段没有可用信道，请更换频段后重试。";
            case WifiManager.LocalOnlyHotspotCallback.ERROR_INCOMPATIBLE_MODE:return "当前无线模式冲突。请检查系统热点，关闭其他热点后再试。";
            case WifiManager.LocalOnlyHotspotCallback.ERROR_TETHERING_DISALLOWED:return "设备策略禁止启动热点。";
            default:return "系统未能创建专用热点（"+code+"），请检查其他热点是否占用无线接口。";
        }
    }

    void startRadio(Session s,Runnable ready){
        s.startRoot(getApplicationInfo().sourceDir,ready);
    }

    @Override public void onDestroy(){
        handler.removeCallbacks(timeout);
        if(owned!=null){owned.ended=null;owned.finish("");owned=null;}
        super.onDestroy();
    }
}
