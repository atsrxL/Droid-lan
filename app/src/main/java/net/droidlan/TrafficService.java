package net.droidlan;

import android.app.*;
import android.content.Intent;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import java.io.*;
import java.nio.charset.StandardCharsets;
import org.json.JSONException;

/** An explicit, independent diagnostic session. Never starts with the tunnel. */
public final class TrafficService extends Service {
    static final String OPEN="net.droidlan.SHOW_REQUESTS",START="observe",STOP="pause",CLEAR="forget";
    enum State {IDLE, STARTING, RUNNING, STOPPING}
    static State state=State.IDLE;
    static String failure="";
    static final TrafficHistory history=new TrafficHistory();
    static volatile Runnable listener;
    private static final Handler main=new Handler(Looper.getMainLooper());
    private static final int ID=82;
    private static final String CHANNEL="network-requests";
    private static final Runnable notifyPanel=()->{
        Runnable refresh=listener;
        if(refresh!=null)refresh.run();
    };
    private static void changed(){
        if(listener!=null&&!main.hasCallbacks(notifyPanel))main.postDelayed(notifyPanel,300);
    }

    // Forget only live IP-to-name associations. A policy change does not
    // opt into monitoring or destroy the user's existing diagnostic history.
    private static volatile Process observer;
    static void resetAssociations(){
        Process p=observer;
        if(p==null||state!=State.RUNNING)return;
        new Thread(()->{
            try{OutputStream out=p.getOutputStream();out.write('d');out.flush();}
            catch(IOException ignored){} // An exiting observer discards its maps.
        },"traffic-dns-reset").start();
    }
    private volatile boolean cancelled;
    private volatile Process child;
    private volatile boolean clearing;
    private boolean destroyed;
    private final Runnable timeout=()->{
        if(state==State.STARTING){
            failure="等待 Root 授权超时，请在 KernelSU 中检查授权。";
            pause();
        }
    };

    private Notification notification(String description){
        PendingIntent open=PendingIntent.getActivity(this,ID,new Intent(this,MainActivity.class)
            .setAction(OPEN).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),PendingIntent.FLAG_IMMUTABLE);
        PendingIntent pause=PendingIntent.getService(this,ID,new Intent(this,TrafficService.class)
            .setAction(STOP),PendingIntent.FLAG_IMMUTABLE);
        return new Notification.Builder(this,CHANNEL)
            .setContentTitle("Droid LAN · 分流查询").setContentText(description)
            .setContentIntent(open).setOngoing(true).setOnlyAlertOnce(true)
            .setVisibility(Notification.VISIBILITY_PRIVATE).setSmallIcon(R.drawable.notify)
            .addAction(new Notification.Action.Builder(null,"暂停记录",pause).build()).build();
    }
    @Override public IBinder onBind(Intent intent){return null;}
    @Override public int onStartCommand(Intent intent,int flags,int startId){
        String command=intent==null?STOP:intent.getAction();
        if(STOP.equals(command)){
            if(state!=State.IDLE)pause();else stopSelf();
        }else if(CLEAR.equals(command)){
            Process p=child;
            // Discard queued events until the helper has also forgotten its DNS cache.
            // A pause racing with clear must never bring the old rows back.
            synchronized(history){
                clearing=state==State.RUNNING&&p!=null;
                history.clear();
            }
            notifyPanel.run();
            if(state==State.RUNNING&&p!=null){
                new Thread(()->{
                    try{
                        OutputStream ctl=p.getOutputStream();
                        ctl.write('c');
                        ctl.flush(); // CLEARED acknowledges deletion of the native DNS cache too.
                    }catch(IOException ex){
                        main.post(()->{
                            if(child==p){
                                failure="清空记录时读取中断，已暂停。";
                                pause();
                            }
                        });
                    }
                },"traffic-clear").start();
            }else if(state==State.IDLE)stopSelf();
        }else if(START.equals(command)&&state==State.IDLE){
            NotificationManager manager=getSystemService(NotificationManager.class);
            manager.createNotificationChannel(new NotificationChannel(CHANNEL,"分流查询",NotificationManager.IMPORTANCE_LOW));
            startForeground(ID,notification("正在等待 Root 授权"));
            state=State.STARTING;failure="";cancelled=false;clearing=false;
            main.postDelayed(timeout,30000);
            notifyPanel.run();
            new Thread(this::observe,"traffic-reader").start();
        }
        return START_NOT_STICKY;
    }

    private void ready(){
        if(cancelled||destroyed)return;
        main.removeCallbacks(timeout);
        state=State.RUNNING;observer=child;
        startForeground(ID,notification("正在记录本机网络请求，点此查看出口"));
        notifyPanel.run();
    }
    private void pause(){
        if(cancelled)return;
        cancelled=true;
        state=State.STOPPING;
        main.removeCallbacks(timeout);
        Process p=child;
        if(p!=null)RootPipe.disconnect(p);
        notifyPanel.run();
    }
    private void finished(String error){
        if(destroyed)return;
        main.removeCallbacks(timeout);
        if(!cancelled)failure=error;
        state=State.IDLE;
        stopForeground(STOP_FOREGROUND_REMOVE);
        stopSelf();
        changed();
    }
    @Override public void onDestroy(){
        destroyed=true;
        if(state!=State.IDLE)pause();
        state=State.IDLE;
        changed();
        super.onDestroy();
    }

    private void observe(){
        String problem="无法启动记录，请确认已授予 Droid LAN Root 权限。";
        Process p=null;
        try{
            // The shell reads a fixed application path as data, never any profile or search input.
            p=new ProcessBuilder("su","-c","IFS= read -r dir || exit 1\nexec \"$dir/libdroute.so\" --observe")
                .redirectErrorStream(true).start();
            child=p;
            if(cancelled)return;
            OutputStream in=p.getOutputStream();
            in.write((getApplicationInfo().nativeLibraryDir+"\n").getBytes(StandardCharsets.UTF_8));
            in.flush();
            boolean live=false;
            try(BufferedReader reader=new BufferedReader(new InputStreamReader(p.getInputStream(),StandardCharsets.UTF_8))){
                String line;
                while(!cancelled&&(line=reader.readLine())!=null){
                    if(cancelled)break;
                    if("READY".equals(line)){
                        live=true;
                        problem="请求记录已中断，可重新开始。";
                        main.post(this::ready);
                    }else if(live&&"CLEARED".equals(line)){
                        clearing=false;
                    }else if(live&&line.startsWith("{")){
                        TrafficHistory.Record record=new TrafficHistory.Record(line);
                        synchronized(history){
                            if(clearing||cancelled)continue;
                            history.add(record);
                        }
                        changed();
                    }else if(line.startsWith("packet socket:")||line.startsWith("packet filter:")){
                        problem="系统不允许读取网络接口，请检查 Root 授权和内核支持。";
                    }
                }
            }
        }catch(IOException|JSONException ignored){
            // Do not send destinations, DNS names or raw subprocess errors to logs.
        }finally{
            if(observer==p)observer=null;
            child=null;
            if(p!=null&&p.isAlive()&&!cancelled)RootPipe.disconnect(p);
            if(p!=null&&cancelled&&p.isAlive())p.destroy();
            String error=problem;
            main.post(()->finished(error));
        }
    }
}
