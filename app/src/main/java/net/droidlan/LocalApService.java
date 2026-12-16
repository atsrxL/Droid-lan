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
    static String failure="";
    static Runnable listener;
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
    static void changed(){if(listener!=null)listener.run();}

    // Credentials never enter an Intent, a Bundle, a log, a notification or profile storage.
    static void request(Context context,Config config,boolean root){
        if(Build.VERSION.SDK_INT<37){failure="自定义专用热点需要 Android 17 或更高版本。";changed();return;}
        enqueue(context,config,root);
    }
    static void enqueue(Context context,Config config,boolean root){
        if(current!=null)return;
        if(!config.problem().isEmpty()){failure=config.problem();changed();return;}
        Profile p=new Profile(context);
        Profile live=TunnelService.effective(p);
        if(p.hotspot&&(!root||!p.localBridge)||live.hotspot&&(!root||!live.localBridge)){
            failure="请先停用家庭桥接并完成待应用的重连。";changed();return;
        }
        failure="";current=new Session(config,root);
        try{
            context.startForegroundService(new Intent(context,LocalApService.class));
        }catch(RuntimeException unavailable){
            current=null;failure="无法启动专用热点服务，请在应用前台重试。";
        }
        changed();
    }

    static void stop(Context context){
        Session session=current;
        if(session==null)return;
        session.finish("");
        context.stopService(new Intent(context,LocalApService.class));
    }

    // A cancelled request can still receive onStarted. Its reservation must be
    // closed without disturbing a subsequent request or the system's hotspot.
    static final class Session {
        Config config;
        final boolean root;
        private Runnable close;
        private Runnable ended;
        private String securityLabel="";
        private volatile String owner="";
        private Thread worker;
        private String changedFields="";
        Session(Config config,boolean root){this.config=config;this.root=root;}
        boolean active(){return close!=null&&!securityLabel.isEmpty();}
        String securityLabel(){return securityLabel;}
        String changedFields(){return changedFields;}
        void startRoot(String apk,Runnable ready){
            RootApClient client=new RootApClient(apk,config,(label,id)->{
                if(this!=current)return;
                securityLabel=label;
                owner=id;
                ready.run();
                changed();
            },this::finish);
            close=client::stop;
            worker=new Thread(client,"root-ap");
            worker.start();
        }
        void started(Runnable release,SoftApConfiguration actual){
            if(this!=current){release.run();return;}
            String mismatch=config.radioProblem(actual);
            Config issued=mismatch.isEmpty()?Config.issued(actual.getWifiSsid(),actual.getPassphrase(),config.band):null;
            close=release;
            if(!mismatch.isEmpty()){finish("系统返回的"+mismatch+"，已停止。");return;}
            if(issued==null){finish("无法读取有效的热点名称或密码，已停止。");return;}
            boolean nameChanged=!config.name.equals(issued.name);
            boolean passwordChanged=!config.password.equals(issued.password);
            if(nameChanged||passwordChanged)changedFields=nameChanged?(passwordChanged?"名称和密码":"名称"):"密码";
            config=issued;
            securityLabel=actual.getSecurityType()==SoftApConfiguration.SECURITY_TYPE_WPA3_SAE_TRANSITION
                    ?"WPA2/WPA3":"WPA2";
            changed();
        }
        void finish(String cause){
            if(this!=current)return;
            owner="";current=null;failure=cause;
            Runnable release=close;close=null;
            if(release!=null)release.run();
            if(ended!=null)ended.run();
            changed();
        }
    }

    // Release only the Binder reservation used by this tunnel. Keep the native
    // quarantine until the owner pipe has closed, without blocking the UI.
    static void stopBound(String id,Runnable done){
        Session s=current;
        if(s==null||id.isEmpty()||!s.owner.equals(id)){done.run();return;}
        s.finish("");
        new Thread(()->{
            try{s.worker.join(4000);}catch(InterruptedException e){Thread.currentThread().interrupt();}
            done.run();
        },"ap-release").start();
    }

    @Override public void onTaskRemoved(Intent rootIntent){
        if(owned!=null&&!TunnelService.boundTo(owned.owner))owned.finish("");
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
                .setSmallIcon(R.drawable.notify).setContentTitle("Droid LAN · 专用热点")
                .setContentText(status).setContentIntent(open).setOngoing(true).setOnlyAlertOnce(true)
                .addAction(new Notification.Action.Builder(null,"停止热点",stop).build()).build());
    }
    @Override public IBinder onBind(Intent intent){return null;}
    @Override public int onStartCommand(Intent intent,int flags,int id){
        if(current==null||intent==null||STOP.equals(intent.getAction())){
            if(current!=null)current.finish("");
            stopSelfResult(id);
            return START_NOT_STICKY;
        }
        if(owned==current)return START_NOT_STICKY;
        final Session s=owned=current;
        s.ended=()->{handler.removeCallbacks(timeout);stopForeground(STOP_FOREGROUND_REMOVE);stopSelf();};
        try{
            foreground(s.root?"正在通过 Root 创建专用热点":"正在请求仅本地热点");
            handler.postDelayed(timeout,30000);
            startRadio(s,()->{
                handler.removeCallbacks(timeout);
                foreground("仅本地连接 · 点击查看连接二维码");
            });
        }catch(SecurityException denied){s.finish("系统拒绝启动，请检查附近设备权限及热点限制。");}
        catch(IllegalArgumentException invalid){s.finish("系统不接受当前热点参数，请检查名称、密码和频段。");}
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
        if(s.root){s.startRoot(getApplicationInfo().sourceDir,ready);return;}
        SoftApConfiguration request=s.config.radio(SoftApConfiguration.SECURITY_TYPE_WPA2_PSK);
        getSystemService(WifiManager.class).startLocalOnlyHotspotWithConfiguration(
                request,getMainExecutor(),new WifiManager.LocalOnlyHotspotCallback(){
            @Override public void onFailed(int code){s.finish(reason(code));}
            @Override public void onStopped(){s.finish("系统已停止专用热点。");}
            @Override public void onStarted(WifiManager.LocalOnlyHotspotReservation reservation){
                Runnable release=()->{
                    try{reservation.close();}
                    catch(RuntimeException e){if(current==null)failure="未能确认释放热点，请检查系统 Wi-Fi 状态。";}
                };
                if(current!=s){release.run();return;}
                try{
                    s.started(release,reservation.getSoftApConfiguration());
                    if(s.active())ready.run();
                }catch(RuntimeException e){
                    if(!s.active())release.run();
                    s.finish("无法核对系统返回的热点参数，已取消启动。");
                }
            }
        });
    }

    @Override public void onDestroy(){
        handler.removeCallbacks(timeout);
        if(owned!=null){owned.ended=null;owned.finish("");owned=null;}
        super.onDestroy();
    }
}
