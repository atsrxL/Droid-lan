package net.droidlan;

import android.app.*;
import android.content.*;
import android.os.Handler;
import android.os.PowerManager;
import android.os.Looper;
import android.os.IBinder;
import android.os.SystemClock;
import android.os.CancellationSignal;
import java.io.*;
import java.text.SimpleDateFormat;
import java.util.*;

public final class TunnelService extends Service {
    private boolean repairing;
    EndpointResolver resolver=EndpointResolver::lookup;
    private volatile CancellationSignal dnsQuery;
    private boolean checkVpn;
    static final String CHECK="check", REPAIR="repair", START="start", STOP="stop";
    static final String WG_START="start-wg", VX_START="connect-vxlan", VX_STOP="disconnect-vxlan", RECONNECT="reconnect";
    static volatile boolean busy, checking, waiting, wgReady, changingLayer, restarting;
    static volatile boolean sharedIsolated;
    private static final String RELEASE_ISOLATION="release-isolation";
    private static volatile boolean autoRepairTried;
    static String activeWG="";
    private boolean onlyWG,phoneOnlyWG;
    // A retry belongs to this foreground session, never to a saved startup request.
    static boolean recoveringWG,recoveringFull;
    private int retryDelay;
    private boolean awayAttempt;
    static final int LOSS_ID=82;
    private void recovered(){
        awayAttempt=false;recoveringFull=false;recoveringWG=false;retryDelay=0;
        getSystemService(NotificationManager.class).cancel(LOSS_ID);
    }
    private void reportLoss(String detail,boolean retry){
        String message=detail+(retry?"。网络可用后将自动重试":"。请打开应用查看日志");
        log(message);
        NotificationManager manager=getSystemService(NotificationManager.class);
        try{
            if(!manager.areNotificationsEnabled())return;
            manager.createNotificationChannel(new NotificationChannel("disconnect","隧道中断",NotificationManager.IMPORTANCE_DEFAULT));
            PendingIntent open=PendingIntent.getActivity(this,0,new Intent(this,MainActivity.class)
                    .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),PendingIntent.FLAG_IMMUTABLE);
            manager.notify(LOSS_ID,new Notification.Builder(this,"disconnect")
                    .setSmallIcon(R.drawable.notify).setContentTitle(retry?"Droid LAN · 等待恢复":"Droid LAN · 连接中断")
                    .setContentText(message).setStyle(new Notification.BigTextStyle().bigText(message))
                    .setOnlyAlertOnce(true).setAutoCancel(true).setContentIntent(open).build());
        }catch(SecurityException denied){log("系统未授权断线通知");}
    }
    private boolean keepWG(){
        return onlyWG&&selected.prefs.getBoolean("keepWG",false);
    }
    static boolean wgOnly(){return wgReady&&!changingLayer&&!restarting&&address.isEmpty();}
    private static Profile active;
    private static String activeOwner="";
    private static String requestedOwner="";
    private String sharedProfile;
    private LocalApService.Session takeover;
    private Profile phone;
    private String phoneWG;
    static volatile String phase="", fault="", address="", subnet="", checkResult="";
    static volatile long rx,tx,last,since,rxRate,txRate;
    static final int RATE_SLOTS=16;
    static final long[] rxHistory=new long[RATE_SLOTS],txHistory=new long[RATE_SLOTS];
    static volatile int rateSamples;
    static synchronized void recordRate(long down,long up,boolean measured){
        if(!measured){
            rxRate=txRate=0;
            return;
        }
        rxRate=down;txRate=up;
        if(rateSamples<RATE_SLOTS){
            rxHistory[rateSamples]=down;
            txHistory[rateSamples]=up;
            rateSamples++;
        }else{
            System.arraycopy(rxHistory,1,rxHistory,0,RATE_SLOTS-1);
            System.arraycopy(txHistory,1,txHistory,0,RATE_SLOTS-1);
            rxHistory[RATE_SLOTS-1]=down;
            txHistory[RATE_SLOTS-1]=up;
        }
    }
    static synchronized void clearRates(){
        rxRate=txRate=0;rateSamples=0;
        Arrays.fill(rxHistory,0);Arrays.fill(txHistory,0);
    }
    static volatile String dns6="",ipv6="",dnsWarning="";
    static volatile LeaseInfo lease=LeaseInfo.EMPTY;
    static volatile String hotspotReport="";
    static volatile Runnable listener;
    static int finishedChecks;
    static final ArrayList<String> history=new ArrayList<>();
    private static int sessionNumber;
    private static final Handler main=new Handler(Looper.getMainLooper());
    private volatile boolean cancelled;
    private volatile Process child;
    private HomeWatch watch;
    private volatile String sentScope="-";
    private android.net.Network scopeNetwork;
    private Profile selected;
    private boolean running,pauseAfter;
    private final Runnable layerTimeout=()->{
        if(changingLayer&&!cancelled&&!sharedIsolated){
            reportLoss("切换隧道超时，正在断开并恢复原网络",false);
            cancel();
        }
    };
    private final Runnable networkChanged=this::reconcile;
    private final Runnable resume=this::resumeIfReady;
    private static final int ID=81;
    static final String CHANNEL="tunnel";
    static final String CLEANUP_PENDING="cleanupPending";
    static void update(){
        main.post(()->{
            PadMateSession.refresh();
            LanTile.refresh();SystemLink.refreshIcons();
            Runnable task=listener;if(task!=null)task.run();
        });
    }
    static synchronized void log(String message){
        history.add(new SimpleDateFormat("MM-dd HH:mm:ss",Locale.US).format(new Date())+"  "+message);
        if(history.size()>100) history.remove(0);
        update();
    }
    static synchronized String logs() {
        ArrayList<String> rows=new ArrayList<>(history);
        Collections.reverse(rows);
        return String.join("\n\n",rows);
    }
    static synchronized void clear(){ history.clear(); update(); }
    @Override public IBinder onBind(Intent intent){return null;}
    private Notification notification(String msg,String rates,int directions){
        PendingIntent open=PendingIntent.getActivity(this,0,new Intent(this,MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),PendingIntent.FLAG_IMMUTABLE);
        PendingIntent stop=PendingIntent.getService(this,1,new Intent(this,TunnelService.class)
                .setAction(STOP),PendingIntent.FLAG_IMMUTABLE);
        Notification.Builder builder=new Notification.Builder(this,CHANNEL)
                .setCategory(Notification.CATEGORY_SERVICE).setShowWhen(false)
                .setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
                .setOngoing(true).setOnlyAlertOnce(true).setContentIntent(open)
                .addAction(new Notification.Action.Builder(null,sharedIsolated?"查看隔离":waiting?"取消恢复":"断开",
                        sharedIsolated?open:stop).build());
        if(rates==null)return builder.setSmallIcon(R.drawable.notify)
                .setContentTitle("Droid LAN").setContentText(msg).build();
        return builder.setSmallIcon(TunnelRate.icon(directions,!LocalApService.ownerId().isEmpty()))
                .setContentTitle("Droid LAN · 隧道已连接").setContentText(rates)
                .setStyle(new Notification.BigTextStyle().bigText(rates+"\n隧道地址  "+address)).build();
    }
    void step(String msg){
        if(!cancelled)announce(msg);
    }
    private void announce(String msg){
        phase=msg; log(msg);
        getSystemService(NotificationManager.class).notify(ID,notification(msg,null,0));
    }
    private Runnable endPulse;
    private void clearPulse(){
        LocalApService.refreshSpeedIcon=null;
        if(endPulse!=null){
            main.removeCallbacks(endPulse);
            endPulse=null;
            SystemLink.traffic(0);
        }
    }
    private void showSpeed(Process session,TunnelRate meter,int activity,boolean changed){
        String rates=meter.text(),status=phase;
        main.post(()->{
            if(child!=session||cancelled||address.isEmpty()||!phase.equals(status))return;
            int directions=activity!=0&&getSystemService(PowerManager.class).isInteractive()?activity:0;
            if(!changed&&directions==0&&endPulse==null)return;
            if(endPulse!=null)main.removeCallbacks(endPulse);
            endPulse=null;
            SystemLink.traffic(directions);
            NotificationManager manager=getSystemService(NotificationManager.class);
            // A radio transition can happen between samples, even while the rate text
            // stays unchanged. Redraw the current frame without extending its pulse.
            Runnable redraw=()->{
                if(child==session&&!cancelled&&!address.isEmpty()&&phase.equals(status))
                    manager.notify(ID,notification(status,rates,endPulse==null?0:directions));
            };
            LocalApService.refreshSpeedIcon=redraw;
            if(directions!=0){
                endPulse=()->{
                    endPulse=null;
                    SystemLink.traffic(0);
                    redraw.run();
                };
                main.postDelayed(endPulse,400);
            }
            redraw.run();
        });
    }
    static String connectionProblem(Context context,Profile target){
        if(!target.valid()||target.publicKey().isEmpty())return "请先补全隧道配置。";
        if(Profile.ipv4(target.v[0])&&!target.usableEndpoint(target.v[0],Profile.network(target,context)))
            return "公网入口与 WireGuard 网段冲突。";
        return "";
    }
    // A system_server restart can kill the root shell without rebooting the
    // kernel. Repair before home detection or endpoint DNS can skip a start.
    static void repairIfInterrupted(Context context,Profile profile){
        if(busy||LocalApService.session()!=null)return;
        SharedPreferences state=Profile.index(context);
        if(!state.getBoolean(CLEANUP_PENDING,false)){
            // Older APKs had no marker. An old lease and a visible WG link
            // justify a check. Only the root supervisor can prove ownership.
            if(state.contains(CLEANUP_PENDING)||!profile.prefs.contains("lastSubnet"))return;
            try{
                if(java.net.NetworkInterface.getByName("dlwg0")==null)return;
            }catch(java.net.SocketException|SecurityException inaccessible){return;}
            state.edit().putBoolean(CLEANUP_PENDING,true).apply();
        }
        // A failed automatic repair must not trigger another Root prompt on
        // every Activity start. Manual repair and the next process still work.
        if(autoRepairTried)return;
        autoRepairTried=true;
        try{send(context,REPAIR);}
        catch(IllegalStateException|SecurityException blocked){
            log("无法启动自动清理，请在环境检测中清理隧道残留");
        }
    }
    static void send(Context context,String action){
        Intent i=new Intent(context,TunnelService.class).setAction(action);
        // START is always for the handset. Only an existing live bridge can
        // follow an edit to the same tunnel. New bridges originate in the AP UI.
        if(RECONNECT.equals(action)){
            Profile target=new Profile(context);
            if(localSelected(target))i.putExtra("apOwner",LocalApService.ownerId()).putExtra("apProfile",target.id);
            else if(active!=null&&active.id.equals(target.id)&&active.sharedBridge()&&target.sharedBridge())
                i.putExtra("sharedProfile",target.id);
        }
        if(START.equals(action)||WG_START.equals(action)||CHECK.equals(action)||REPAIR.equals(action))context.startForegroundService(i);
        else context.startService(i);
    }
    static void releaseIsolation(Context context){
        if(sharedIsolated)context.startService(new Intent(context,TunnelService.class)
                .setAction(STOP).putExtra(RELEASE_ISOLATION,true));
    }
    static final String KEEP_CHANGED="keep-wg-changed";
    static void applyShared(Context context,Profile target){
        context.startService(new Intent(context,TunnelService.class).setAction(RECONNECT)
                .putExtra("sharedProfile",target.id));
    }
    private void foreground(String status){
        NotificationManager manager=getSystemService(NotificationManager.class);
        manager.createNotificationChannel(new NotificationChannel(CHANNEL,"隧道状态",NotificationManager.IMPORTANCE_LOW));
        startForeground(ID,notification(status,null,0));
    }
    private void endTakeover(){
        if(takeover!=null&&takeover.padMate!=null)takeover.padMate.handover=null;
        if(takeover!=null&&takeover==LocalApService.session()&&takeover.pending)
            takeover.result("自动桥接已取消，请重新尝试。");
        takeover=null;phone=null;phoneWG=null;
    }
    private void settleTakeover(boolean ready){
        if(ready){endTakeover();return;}
        // The AP can be revoked while a leased but unverified VXLAN is still healthy.
        // Stop it first. The worker's cleanup result gates the one-shot phone restore.
        if(!running||cancelled||restarting||sharedIsolated)return;
        requestedOwner="";
        restarting=true;
        cancel();
        update();
    }
    @Override public int onStartCommand(Intent intent,int flags,int startId){
        SystemLink.attach(this);
        boolean release=intent!=null&&STOP.equals(intent.getAction())&&intent.getBooleanExtra(RELEASE_ISOLATION,false);
        if(release&&!sharedIsolated){
            if(!busy)stopSelfResult(startId);
            return START_NOT_STICKY;
        }
        if(sharedIsolated&&!release){
            log("热点仍在隔离，请先关闭系统热点并点击「结束隔离」");
            return START_NOT_STICKY;
        }
        if(intent==null||STOP.equals(intent.getAction())){
            String stopped=recoveringWG?"已取消 WireGuard 恢复":recoveringFull?"已取消完整隧道恢复":"已取消离家恢复";
            recovered();
            LocalApService.cancelPendingBridge();
            endTakeover();
            pauseAfter=false;restarting=false;
            if(running){cancel();announce("正在断开");}
            else{if(waiting)log(stopped);finishService();}
            return START_NOT_STICKY;
        }
        String action=intent.getAction();
        if(KEEP_CHANGED.equals(action)){
            if(!busy)stopSelfResult(startId);
            else if(recoveringWG&&!keepWG()){
                if(running)cancel();else finishService();
            }else if(wgOnly()&&!cancelled)announce(keepWG()?"WireGuard 已连接 · 后台保持":"WireGuard 已连接");
            return START_NOT_STICKY;
        }
        boolean start=START.equals(action)||WG_START.equals(action),replace=RECONNECT.equals(action);
        if(VX_START.equals(action)||VX_STOP.equals(action)){
            if(!busy)stopSelfResult(startId);
            else changeLayer(VX_START.equals(action));
            return START_NOT_STICKY;
        }
        if(!start&&!replace&&!CHECK.equals(action)&&!REPAIR.equals(action)){
            if(!busy)stopSelfResult(startId);
            return START_NOT_STICKY;
        }
        if(start&&!busy)foreground("准备连接");
        if(replace||start){
            String owner=intent.getStringExtra("apOwner");
            String target=intent.getStringExtra("apProfile");
            long ticket=intent.getLongExtra("apRequest",0);
            LocalApService.Session s=LocalApService.session();
            boolean auto=ticket!=0;
            boolean claimed=auto&&s!=null&&s.claim(ticket);
            Profile p=new Profile(this);
            String shared=intent.getStringExtra("sharedProfile");
            boolean valid=shared!=null?replace&&p.id.equals(shared)&&p.sharedBridge()&&s==null:
                    target==null||target.equals(p.id)&&LocalApService.ownerId().equals(owner)
                    &&(claimed&&!p.sharedBridge()||replace&&localSelected(p));
            if(!valid||!p.cellular&&(owner!=null||shared!=null||target!=null)
                    ||replace&&(changingLayer||restarting||cancelled&&(!pauseAfter||auto))
                    ||auto&&(!claimed||replace!=busy||checking
                    ||replace&&s.padMate!=null&&(active==null||transportChanged(this,p)))){
                if(claimed)s.result("连接条件已变化，请重试桥接。");
                log("专用热点或隧道配置已变化，已取消本次连接");
                if(!busy){
                    if(start)stopForeground(STOP_FOREGROUND_REMOVE);
                    stopSelfResult(startId);
                }
                return START_NOT_STICKY;
            }
            if(start&&busy)return START_NOT_STICKY;
            checkVpn=!(s!=null&&s.padMate!=null&&owner!=null)&&Profile.index(this).getBoolean(SystemLink.VPN,false);
            if(start){recovered();onlyWG=WG_START.equals(action);}
            endTakeover();
            requestedOwner=owner==null?"":owner;
            sharedProfile=shared;
            if(auto){
                takeover=s;
                // A cold start can wait for HomeWatch before launch installs a worker.
                // Only this reservation owns that wait. Launch or replacement detaches it.
                if(start&&s.padMate!=null)s.padMate.handover=ready->{
                    if(!ready&&takeover==s&&s.pending&&!running)finishService();
                };
                // Once its reservation has gone, a previous local bridge is a phone tunnel again.
                if(replace&&active!=null&&!bridging()&&active.id.equals(target)){
                    phone=active;phoneWG=activeWG;phoneOnlyWG=onlyWG;
                }
            }
        }
        if(replace){
            if(!busy)stopSelfResult(startId);
            else if(!checking)reconnect();
            return START_NOT_STICKY;
        }
        if(busy) return START_NOT_STICKY;
        repairing=REPAIR.equals(intent.getAction());
        checking=repairing||CHECK.equals(intent.getAction());
        cancelled=false;busy=true;waiting=false;pauseAfter=false;
        fault="";address="";subnet="";rx=tx=last=since=0;
        phase=repairing?"正在清理残留":checking?"正在检测环境":"准备连接";
        if(checking) checkResult="";
        if(checking)foreground(phase);
        log(phase);
        selected=new Profile(this);
        if(checking)launch();
        else{
            watch=HomeWatch.get(this);
            watch.listen(networkChanged);
            reconcile();
        }
        return START_NOT_STICKY;
    }
    // Keep the live tunnel separate from saved edits until they take effect.
    static Profile effective(Profile saved){
        return active==null?saved:active;
    }
    static boolean boundTo(String owner){
        return !owner.isEmpty()&&activeOwner.equals(owner);
    }
    static boolean usesOwner(String owner){
        return boundTo(owner)||!owner.isEmpty()&&owner.equals(requestedOwner);
    }
    static boolean localSelected(Profile p){
        LocalApService.Session s=LocalApService.session();
        return s!=null&&active!=null&&active.localBridge&&active.id.equals(p.id)
                &&boundTo(LocalApService.ownerId())&&(p.localBridge||s.awaitingReady(p.id)
                ||s.padMate!=null&&s.profileId.equals(p.id));
    }
    static boolean bridging(){
        return active!=null&&active.hotspot&&(!active.localBridge||boundTo(LocalApService.ownerId()));
    }
    static boolean transportChanged(Context ctx,Profile p){
        if(active==null)return false;
        boolean disabling=bridging()&&(active.localBridge?!localSelected(p):!p.sharedBridge());
        return disabling||modeChanged(ctx,active,activeWG,wgOnly(),p);
    }
    private static boolean modeChanged(Context ctx,Profile original,String network,boolean standalone,Profile p){
        // Routes belong to standalone WG. VXLAN edits are inactive until the next upgrade.
        return wgChanged(ctx,original,network,p)||(standalone?!original.wgRoutes.equals(p.wgRoutes)
                :!Arrays.equals(original.v,p.v));
    }
    static boolean wgChanged(Context ctx,Profile p){
        return wgChanged(ctx,active,activeWG,p);
    }
    private static boolean wgChanged(Context ctx,Profile original,String network,Profile p){
        if(!original.id.equals(p.id)||!network.equals(Profile.network(p,ctx)))return true;
        for(int i=0;i<5;i++)if(!original.v[i].equals(p.v[i]))return true;
        return false;
    }
    private void reconnect(){
        Profile target=new Profile(this);
        if(!(onlyWG&&requestedOwner.isEmpty()&&sharedProfile==null?target.validWG():target.valid())||target.publicKey().isEmpty()){
            endTakeover();log("配置不完整，无法应用");return;
        }
        recovered();
        if(sharedProfile!=null||!requestedOwner.isEmpty())onlyWG=false;
        if(!running){
            main.removeCallbacks(resume);
            waiting=false;selected=target;watch.refresh();return;
        }
        // An explicit reconnect can supersede a pending pause during cleanup.
        restarting=true;
        pauseAfter=false;
        announce("正在应用配置，重新连接");
        cancel();update();
    }
    private void clearLayers(){
        main.removeCallbacks(layerTimeout);
        wgReady=changingLayer=false;
        clearPulse();
    }
    private void changeLayer(boolean connect){
        Process session=child;
        if(session==null||!running||cancelled||checking||restarting||changingLayer||!wgReady||bridging()||sharedIsolated)return;
        if(connect ? !wgOnly() : address.isEmpty())return;
        Profile saved=new Profile(this);
        if(!connect&&active.localBridge){
            // The reservation is gone, but the root supervisor still owns a
            // bridge. Only a confirmed teardown can replace it with plain WG.
            if(!saved.validWG()||saved.publicKey().isEmpty()||wgChanged(this,saved)){
                log("请先应用 WireGuard 配置");return;
            }
            requestedOwner="";sharedProfile=null;onlyWG=true;
            reconnect();
            return;
        }
        if(connect){
            if(!saved.valid()||wgChanged(this,saved)||!Profile.validMac(saved.mac())){
                log("请先应用隧道配置");return;
            }
            System.arraycopy(saved.v,5,active.v,5,3);
        }
        String message;
        if(connect)message="VXLAN "+saved.vxArgs()+"\n";
        else{
            message="WG "+(saved.wgRoutes.isEmpty()?"-":Profile.routes(saved.wgRoutes))+"\n";
            active.wgRoutes=saved.wgRoutes;
        }
        changingLayer=true;fault="";
        announce(connect?"正在连接 VXLAN":"正在断开 VXLAN");
        main.postDelayed(layerTimeout,60000);
        new Thread(()->{
            if(child!=session||cancelled)return;
            try{
                OutputStream input=session.getOutputStream();
                synchronized(input){input.write(message.getBytes("US-ASCII"));input.flush();}
            }catch(IOException failure){
                main.post(()->{if(child==session&&!cancelled){reportLoss("无法切换隧道，正在断开",false);cancel();}});
            }
        },"tunnel-control").start();
    }
    private void wireGuardOnly(Process session,String problem){
        if(session!=child||cancelled)return;
        main.removeCallbacks(layerTimeout);
        boolean hadLease=since!=0;
        lease=LeaseInfo.EMPTY;address=subnet=dns6=ipv6=dnsWarning="";
        rx=tx=last=since=0;clearRates();
        onlyWG=true;wgReady=true;changingLayer=false;
        recovered();
        fault=problem;
        if(!problem.isEmpty())log(problem);
        announce(keepWG()?"WireGuard 已连接 · 后台保持":"WireGuard 已连接");
        if(hadLease)ResolverFlush.request(this,"已恢复原网络 DNS");
    }
    private void launch(){
        if(!checking){
            selected=new Profile(this);
            boolean restoring=false;
            if(takeover!=null){
                if(!selected.id.equals(takeover.target)||selected.hotspot&&!selected.localBridge
                        ||phone!=null&&takeover.padMate!=null&&modeChanged(this,phone,phoneWG,phoneOnlyWG,selected)){
                    log("隧道配置已切换，已取消自动桥接");finishService();return;
                }
                if(takeover==LocalApService.session()&&requestedOwner.equals(LocalApService.ownerId())){
                    selected.hotspot=selected.localBridge=true;
                }else if(phone!=null){
                    // Only a confirmed shutdown of this phone session may reach launch again.
                    selected=phone;onlyWG=phoneOnlyWG;restoring=true;requestedOwner="";
                    selected.hotspot=selected.localBridge=false;
                    log("专用热点已停止，恢复原手机隧道");
                }else{
                    log("专用热点已停止，已取消自动桥接");finishService();return;
                }
            }else{
                // Saved consent alone is never a request to operate a radio.
                boolean shared=selected.id.equals(sharedProfile)&&selected.sharedBridge()&&LocalApService.session()==null;
                selected.localBridge=!requestedOwner.isEmpty()&&requestedOwner.equals(LocalApService.ownerId());
                selected.hotspot=selected.localBridge||shared;
            }
            activeOwner=selected.localBridge?requestedOwner:"";
            active=selected;
            activeWG=restoring?phoneWG:Profile.network(selected,this);
            if(takeover!=null&&!restoring){
                // Commit the handover only when PadMate can actually receive a guarded AP and lease.
                if(phone!=null&&takeover.padMate!=null)takeover.padMate.handover=this::settleTakeover;
                takeover.launched();
                if(phone==null||takeover.padMate==null)endTakeover();
            }else endTakeover();
        }
        running=true;waiting=false;cancelled=false;pauseAfter=false;
        rx=tx=last=since=0;clearRates();
        if(!checking&&!phase.equals("准备连接"))step("准备连接");
        Profile cfg=selected;
        String wg=activeWG,owner=activeOwner;
        boolean standalone=onlyWG&&!checking;
        if(!checking){
            String mode=standalone?"仅 WireGuard":cfg.localBridge?"专用热点桥接":cfg.hotspot?"系统共享桥接":"本机完整隧道";
            log("会话 #"+(++sessionNumber)+" · "+mode);
        }
        scopeNetwork=watch==null?null:watch.uplinkNetwork();
        String scope=sentScope=watch==null?"-":watch.dnsScope;
        boolean vpn=checkVpn&&!checking&&!awayAttempt&&!recoveringWG&&!recoveringFull;
        checkVpn=false;
        new Thread(()->runTunnel(cfg,wg,owner,standalone,scope,"",vpn),"droid-lan").start();
    }
    private HomePolicy.Action decision(){
        return HomePolicy.decide(watch.state,running,waiting,selected.resumeAway,watch.internet);
    }
    private void syncDnsScope(){
        Process session=child;
        if(watch==null||session==null||!wgReady||cancelled)return;
        // Two different uplinks can both advertise fe80::1 on wlan0.
        android.net.Network network=watch.uplinkNetwork();
        if(sentScope.equals(watch.dnsScope)&&Objects.equals(scopeNetwork,network))return;
        scopeNetwork=network;
        String scope=sentScope=watch.dnsScope;
        new Thread(()->{
            OutputStream input=session.getOutputStream();
            synchronized(input){
                if(child!=session||cancelled||!scope.equals(sentScope))return;
                try{
                    input.write(("SCOPE "+scope+"\n").getBytes("US-ASCII"));
                    input.flush();
                }catch(IOException failure){
                    main.post(()->{if(child==session&&!cancelled)log("更新链路本地 DNS 失败，请重新连接");});
                }
            }
        },"dns-scope").start();
    }
    private void reconcile(){
        if(watch==null||!busy||checking||sharedIsolated||running&&cancelled)return;
        if(!selected.id.equals(Profile.selected(this)))return; // switching profiles
        syncDnsScope();
        selected.resumeAway=selected.prefs.getBoolean("resumeAway",false);
        if(recoveringWG&&waiting&&!keepWG()){finishService();return;}
        if(waiting&&!recoveringWG&&!recoveringFull&&!selected.resumeAway){log("已取消离家恢复");finishService();return;}
        HomePolicy.Action action=decision();
        if(action!=HomePolicy.Action.CONNECT)main.removeCallbacks(resume);
        switch(action){
            case CONNECT:
                if(waiting){
                    if(main.hasCallbacks(resume))break;
                    step(recoveringWG?"正在等待重连 WireGuard":recoveringFull?"正在等待重连完整隧道":"已离开家庭网络，准备恢复连接");
                    main.postDelayed(resume,retryDelay>0?retryDelay:1800);
                }else launch();
                break;
            case PAUSE:
            case BLOCK:
            case FINISH:
                boolean home=watch.state==HomeNetwork.State.HOME;
                if(home)recovered();
                pauseAfter=home&&selected.resumeAway;
                // The dashboard reads network warnings from the live watch. A previous
                // Wi-Fi conflict must not mask recovery or become a persistent fault.
                if(!home)log(HomeWatch.warning(watch.state));
                if(running){
                    cancel();announce(home?"已回家，正在断开隧道":"网段重叠，正在断开隧道");
                }else if(pauseAfter){
                    waiting=true;
                    if(!phase.equals("已在家庭网络，离家后恢复连接"))step("已在家庭网络，离家后恢复连接");
                }else{
                    if(home)log("已在家庭网络，使用 Wi-Fi 直连");
                    finishService();
                }
                break;
            case WAIT:
                if(running)break;
                String warning=HomeWatch.warning(watch.state);
                String message=!warning.isEmpty()?warning:waiting&&!watch.internet?"等待可用网络":"正在识别家庭 Wi-Fi";
                if(!message.equals(phase))step(message);
                break;
            case STAY:
                break;
        }
    }
    private void resumeIfReady(){
        if(waiting&&watch!=null&&selected.id.equals(Profile.selected(this))&&watch.settled()&&decision()==HomePolicy.Action.CONNECT){
            if(recoveringWG&&!keepWG()){finishService();return;}
            if(!recoveringWG&&!recoveringFull&&!selected.prefs.getBoolean("resumeAway",false)){finishService();return;}
            awayAttempt=!recoveringWG&&!recoveringFull;
            fault="";log("正在恢复隧道连接");launch();
        }
    }
    private void detachWatch(){
        main.removeCallbacks(resume);
        if(watch!=null){watch.remove(networkChanged);watch=null;}
    }
    private void finishService(){
        sharedIsolated=false;
        endTakeover();sharedProfile=null;
        if(waiting)getSystemService(NotificationManager.class).cancel(LOSS_ID);
        awayAttempt=false;recoveringFull=false;recoveringWG=false;retryDelay=0;
        if(checking)finishedChecks++;
        detachWatch();clearLayers();restarting=false;active=null;activeWG=activeOwner=requestedOwner="";
        lease=LeaseInfo.EMPTY;hotspotReport="";dns6=ipv6=dnsWarning="";
        address="";subnet="";phase="";busy=false;checking=false;waiting=false;clearRates();
        stopForeground(STOP_FOREGROUND_REMOVE);stopSelf();update();
    }
    static String asset(Context context,String name)throws IOException{
        try(InputStream in=context.getAssets().open(name); ByteArrayOutputStream b=new ByteArrayOutputStream()){
            int n; byte[] buf=new byte[4096];
            while((n=in.read(buf))!=-1) b.write(buf,0,n);
            return b.toString("UTF-8");
        }
    }
    private void cancel(){
        if(cancelled)return;
        cancelled=true;
        CancellationSignal query=dnsQuery;
        if(query!=null)query.cancel();
        clearLayers();
        Process p=child;
        if(!activeOwner.isEmpty()&&(!restarting||!activeOwner.equals(requestedOwner))){
            LocalApService.stopBound(activeOwner,()->{if(p!=null)RootPipe.disconnect(p);});
        }else if(p!=null)RootPipe.disconnect(p);
    }
    @Override public void onDestroy(){
        endTakeover();requestedOwner="";
        detachWatch();pauseAfter=false;restarting=false;cancel();super.onDestroy();
    }
    private void runTunnel(Profile config,String network,String owner,boolean standalone,String scope,
            String stale,boolean disconnectVpn){
        String error="无法启动 Root，请在 KernelSU 授权 Droid LAN";
        String cleanupError="";
        boolean completed=false,closed=false,started=false,recovered=false,repaired=false;
        boolean transientLoss=false,resolving=false,leased=false,reacquiring=false;
        boolean wasPending=false,noSession=false,stoppingRadio=false;
        boolean cached=false,handshake=false,timeout=false;
        String endpoint="";
        PowerManager.WakeLock setup=getSystemService(PowerManager.class)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK,"DroidLAN:setup");
        setup.setReferenceCounted(false);
        try{
            String args="",key="";
            if(!checking){
                if(!(standalone?config.validWG():config.valid())){fault="请先检查隧道配置";return;}
                boolean literal=Profile.ipv4(config.v[0]);
                if(literal&&!config.usableEndpoint(config.v[0],network)){fault="WireGuard 公网入口与隧道网段冲突";return;}
                error="无法解密本机密钥，请在配置中重新生成";
                key=config.secret();
                if(cancelled)return;
                if(disconnectVpn){
                    step("正在检查系统 VPN");
                    String result=SystemLink.disconnectVpn(this,()->cancelled);
                    if(cancelled)return;
                    if("DISCONNECTED".equals(result))log("系统 VPN 已断开");
                    else if(!"NONE".equals(result)){
                        fault="PROTECTED".equals(result)?"系统 VPN 始终开启或已锁定，未更改系统设置":
                                "无法确认系统 VPN 已断开，请手动断开或关闭自动断开选项";
                        return;
                    }
                }
                endpoint=literal?config.v[0]:stale.isEmpty()?config.cachedEndpoint(network):"";
                if(!literal&&!endpoint.isEmpty()){
                    cached=true;step("正在使用上次连接的路由器 IP");
                }else if(endpoint.isEmpty()){
                    step(stale.isEmpty()?"正在解析路由器地址":"上次的 IP 握手超时，正在重新解析域名");
                    error="无法解析端点，请检查地址和网络";
                    CancellationSignal query=dnsQuery=new CancellationSignal();
                    try{
                        if(cancelled)return;
                        resolving=true;
                        endpoint=resolver.resolve(config,network,stale,query);
                        resolving=false;
                    }finally{dnsQuery=null;}
                }
                if(cancelled)return;
                if(!config.usableEndpoint(endpoint,network)){fault="WireGuard 公网入口与隧道网段冲突";return;}
                args=config.args(endpoint,standalone)+" "+network;
                if(standalone&&!config.wgRoutes.isEmpty())args+=" "+Profile.routes(config.wgRoutes);
            }
            if(cancelled)return;
            step("等待 Root 授权");
            error="无法取得 Root，请在 KernelSU 授权 Droid LAN";
            String code=asset(this,"session.sh").replace("__HOOK__",asset(this,"lease.sh").trim());
            // No user data is interpolated into the root program.
            Process p=new ProcessBuilder("su","-c",code).redirectErrorStream(true).start();
            child=p;
            if(cancelled)return;
            main.postDelayed(()->{
                if(child==p && phase.equals("等待 Root 授权") && p.isAlive()){
                    fault="Root 授权超时，请检查 KernelSU";
                    new Thread(p::destroy,"root-timeout").start();
                }
            },30000);
            if(!checking)setup.acquire(60000L);
            OutputStream input=p.getOutputStream();
            String fields=getApplicationInfo().nativeLibraryDir+"\n"+(checking?"check":standalone?"start-wg":config.localBridge?
                    "start-bridge-local\n"+owner:config.hotspot?"start-bridge":"start")+"\n";
            if(repairing)fields=getApplicationInfo().nativeLibraryDir+"\nrepair\n"+config.mac()+"\n";
            if(!checking) fields+=args+"\n"+key+"\n";
            if(!checking&&!scope.equals("-"))fields+="SCOPE "+scope+"\n";
            // The worker must persist this before the supervisor can change
            // any interface, even if the app never reads the first reply.
            if(!checking){
                SharedPreferences state=Profile.index(this);
                wasPending=state.getBoolean(CLEANUP_PENDING,false);
                if(!state.edit().putBoolean(CLEANUP_PENDING,true).commit()){
                    fault="无法记录隧道清理状态，已取消连接";return;
                }
                if(!wasPending)autoRepairTried=false;
            }
            try{
                input.write(fields.getBytes("UTF-8"));
                input.flush();
            }catch(IOException closedPipe){
                // Early preflight failures may close stdin before the write.
                // Still drain stdout for NO_SESSION and the actionable error.
                try{input.close();}catch(IOException ignored){}
            }
            fields=null; key=null;
            TunnelRate meter=new TunnelRate();
            String previousHotspot="";
            try(BufferedReader in=new BufferedReader(new InputStreamReader(p.getInputStream()))){
                String line;
                while((line=in.readLine())!=null){
                    if(line.equals("CLOSED")){closed=true;input.close();break;}
                    if(line.startsWith("CLEANUP_ERROR ")){
                        cleanupError=line.substring(14);
                        log(cleanupError);
                        continue;
                    }
                    if(line.equals("NO_SESSION")){noSession=true;continue;}
                    if(line.equals("SESSION")||line.startsWith("LEASE ")){
                        if(!started)autoRepairTried=false;
                        started=true;
                    }
                    if(cancelled||sharedIsolated)continue;
                    if(line.equals("HOTSPOT_LOST")){
                        if(!owner.isEmpty()){
                            stoppingRadio=true;
                            hotspotReport="{\"State\":\"isolated\",\"Detail\":\"隧道中断，正在停止专用热点\"}";
                            step("隧道中断，正在停止专用热点");
                            main.post(()->{if(child==p)LocalApService.stopBound(owner,
                                    "隧道中断，已停止专用热点",()->RootPipe.disconnect(p));});
                            continue;
                        }
                        sharedIsolated=true;
                        hotspotReport="{\"State\":\"isolated\",\"Detail\":\"隧道中断，请关闭系统热点后结束隔离\"}";
                        String reason=fault;
                        if(!reason.isEmpty())log(reason);
                        main.post(()->{
                            if(child!=p||cancelled)return;
                            reportLoss("隧道中断，热点已隔离，请先关闭系统热点",false);
                            clearLayers();
                            ResolverFlush.request(this,"隧道已断开，热点暂停转发");
                        });
                        address="";subnet="";lease=LeaseInfo.EMPTY;
                        step("热点已隔离，请先关闭热点再结束隔离");
                        continue;
                    }
                    if(line.startsWith("HOTSPOT ")){
                        // Publish in pipe order, including HOTSPOT_LOST. Only persistence needs the main thread.
                        hotspotReport=line.substring(8);
                        String status=HotspotPanel.event(hotspotReport);
                        if(!status.equals(previousHotspot)){log("热点 · "+status);previousHotspot=status;}
                        if(!owner.isEmpty()&&HotspotPanel.ready(hotspotReport))main.post(()->{
                            LocalApService.Session s=LocalApService.session();
                            if(child==p&&!cancelled&&s!=null&&owner.equals(LocalApService.ownerId())
                                    &&(s.granting||!s.bridgeError.isEmpty())&&HotspotPanel.ready(hotspotReport))
                                s.confirmed(this,config.id);
                        });
                        update();
                        continue;
                    }
                    if(line.equals("WG_TIMEOUT")||line.equals("LINK_LOST"))transientLoss=true;
                    if(line.equals("WG_TIMEOUT")&&!cancelled){
                        timeout=true;config.forgetEndpoint(endpoint);
                    }
                    if(line.equals("WG_READY")){
                        handshake=true;
                        config.rememberEndpoint(endpoint);
                        if(standalone){
                            if(setup.isHeld())setup.release();
                            main.post(()->wireGuardOnly(p,""));
                        }else{
                            changingLayer=true;wgReady=true;update();
                        }
                        main.post(()->{if(child==p)syncDnsScope();});
                        continue;
                    }
                    if(line.equals("LAYER_REJECTED")){
                        main.post(()->{
                            if(child!=p||cancelled||sharedIsolated||!changingLayer||address.isEmpty())return;
                            main.removeCallbacks(layerTimeout);
                            changingLayer=false;
                            announce("热点桥接需要完整隧道，已保持当前连接");
                        });
                        continue;
                    }
                    if(line.equals("WG_ONLY")||line.startsWith("VX_ERROR ")){
                        leased=false;reacquiring=false;
                        String problem=line.equals("WG_ONLY")?"":line.substring(9);
                        meter=new TunnelRate();
                        main.post(()->wireGuardOnly(p,problem));
                        continue;
                    }
                    if(line.startsWith("LOG ")) log(line.substring(4));
                    if(line.startsWith("ERROR ")) fault=line.substring(6);
                    if(line.startsWith("STEP ")){error="隧道意外结束";step(line.substring(5));}
                    if(line.equals("RECOVERED"))recovered=true;
                    if(line.equals("REPAIRED"))repaired=true;
                    if(checking&&!repairing&&line.equals("CHECKED")){
                        checkResult="设备环境正常";completed=true;step(checkResult);
                    }
                    if(line.startsWith("DNS6 ")){dns6=line.substring(5);update();}
                    if(line.startsWith("IPV6 ")){ipv6=line.substring(5);update();}
                    if(line.startsWith("DNSWARN ")){
                        dnsWarning=line.equals("DNSWARN -")?"":line.substring(8);
                        if(!dnsWarning.isEmpty())log(dnsWarning);else update();
                    }
                    if(line.equals("DHCP_RETRY")){
                        // Keep leased=true for full-tunnel recovery if this attempt times out.
                        reacquiring=true;changingLayer=true;
                        previousHotspot="";
                        if(!owner.isEmpty()){
                            if(HotspotPanel.ready(hotspotReport))
                                hotspotReport="{\"State\":\"paused\",\"Detail\":\"等待手机重新取得地址并复核热点隔离\"}";
                            setup.acquire(65000L);
                        }
                        lease=LeaseInfo.EMPTY;address=subnet=dnsWarning="";
                        meter=new TunnelRate();clearRates();
                        step("DHCP 续租中断，正在重新申请地址");
                        continue;
                    }
                    if(line.startsWith("LEASE ")||line.startsWith("RENEW ")){
                        leased=true;
                        LeaseInfo latest=new LeaseInfo(line.split(" "));
                        lease=latest;address=latest.address;subnet=latest.subnet;
                        main.post(()->{
                            if(child==p&&!cancelled)ResolverFlush.request(this,"Droid LAN 已按当前租约刷新");
                        });
                        config.prefs.edit().putString("lastSubnet",subnet).apply();
                        if(cancelled)continue;
                        boolean renew=line.startsWith("RENEW ");
                        if(!renew)since=SystemClock.elapsedRealtime();
                        phase="已连接 · "+address;
                        log(phase);
                        showSpeed(p,meter,0,true);
                        if(renew){
                            if(reacquiring){
                                reacquiring=false;
                                changingLayer=false;
                                if(setup.isHeld())setup.release();
                            }
                            log("DHCP 租约已更新");
                            main.post(()->{if(child==p&&watch!=null&&!cancelled)watch.refresh();});
                            continue;
                        }
                        main.post(()->{
                            if(child!=p||watch==null||cancelled)return;
                            watch.refresh();
                            main.removeCallbacks(layerTimeout);
                            onlyWG=false;wgReady=true;changingLayer=false;
                            if(!cancelled)recovered();
                            update();
                        });
                        if(setup.isHeld()) setup.release();
                    }
                    if(line.startsWith("STATS ")){
                        String[] s=line.split(" ");
                        rx=Long.parseLong(s[1]);tx=Long.parseLong(s[2]);last=Long.parseLong(s[3]);update();
                        long received=s.length==6?Long.parseLong(s[4]):rx;
                        long sent=s.length==6?Long.parseLong(s[5]):tx;
                        boolean changed=meter.sample(SystemClock.elapsedRealtime(),received,sent);
                        if(changed||meter.measured())recordRate(meter.rxBps(),meter.txBps(),meter.measured());
                        if(changed||meter.activity()!=0)showSpeed(p,meter,meter.activity(),changed);
                    }
                }
            }
            int exit=p.waitFor();
            if(repairing&&repaired&&!cancelled&&fault.isEmpty()&&cleanupError.isEmpty()){
                if(closed&&exit==0){
                    checkResult="残留检查完成，隧道接口可用";completed=true;step(checkResult);
                }else fault="未确认残留已清理，请重试";
            }
        }catch(Exception ignored){
            // Do not log exceptions containing subprocess input or key material.
        }finally{
            if(setup.isHeld()) setup.release();
            Process p=child;
            if(p!=null){
                try{p.getOutputStream().close();}catch(IOException ignored){}
                try{if(!p.waitFor(4,java.util.concurrent.TimeUnit.SECONDS))p.destroy();}
                catch(InterruptedException e){p.destroy();}
            }
            child=null;
            if(!cancelled && !completed && fault.isEmpty())fault=error;
            if(cancelled)fault="";
            if(!fault.isEmpty())log(fault);
            if(!cleanupError.isEmpty())fault=cleanupError;
            else if(cancelled&&!closed&&started){
                fault="未确认旧连接已清理，请检查日志后重新连接";log(fault);
            }
            else if(!completed && fault.isEmpty())log("已断开");
            boolean confirmed=closed&&cleanupError.isEmpty()&&(checking?repairing&&completed:started);
            // EOF alone cannot establish that the shell left the kernel alone.
            boolean clean=confirmed||!checking&&noSession&&!started&&!wasPending&&cleanupError.isEmpty();
            if(clean){
                Profile.index(this).edit().putBoolean(CLEANUP_PENDING,false).commit();
                autoRepairTried=false;
            }
            boolean refresh=repairing&&completed&&recovered;
            boolean retryable=(transientLoss&&confirmed)||resolving;
            boolean hadLease=leased;
            boolean radioLoss=stoppingRadio;
            boolean retryDns=cached&&!handshake&&timeout&&confirmed;
            String failedIp=endpoint;
            main.post(()->{
                // Keep the original request and AP reservation through the single DNS retry.
                if(retryDns&&!cancelled&&!sharedIsolated&&watch!=null&&config.id.equals(Profile.selected(this))
                        &&(owner.isEmpty()||owner.equals(LocalApService.ownerId()))){
                    fault="";
                    scopeNetwork=watch.uplinkNetwork();
                    String currentScope=sentScope=watch.dnsScope;
                    new Thread(()->runTunnel(config,network,owner,standalone,currentScope,failedIp,false),"droid-lan").start();
                    return;
                }
                if(refresh)ResolverFlush.afterRepair(this);
                else if(confirmed&&retryable&&!cancelled)ResolverFlush.afterLoss(this);
                else if(hadLease)ResolverFlush.request(this,confirmed?"Droid LAN 已结束本次 DNS 会话":"未确认 Droid LAN 会话清理结果");
                running=false;lease=LeaseInfo.EMPTY;hotspotReport="";dns6=ipv6=dnsWarning="";address="";subnet="";
                LocalApService.Session s=LocalApService.session();
                boolean padMate=takeover!=null&&takeover.padMate!=null;
                boolean safe=clean||p==null&&!Profile.index(this).getBoolean(CLEANUP_PENDING,false);
                if(restarting&&padMate&&!safe){
                    restarting=false;
                    if(fault.isEmpty())fault="未确认旧连接已清理，请检查日志后重新连接";
                }
                boolean rollback=config.localBridge&&phone!=null&&padMate
                        &&!cancelled&&!restarting&&!sharedIsolated&&watch!=null&&safe
                        &&config.id.equals(Profile.selected(this));
                if(s!=null&&(s.awaitingReady(config.id)||s==takeover&&config.localBridge&&boundTo(LocalApService.ownerId()))){
                    s.clearBridge();
                    if(!restarting)s.result(fault.isEmpty()?"隧道未就绪，请重新尝试。":fault);
                }
                clearLayers();active=null;activeWG=activeOwner="";
                // A LEASE can precede EOF before the main thread sees the layer change.
                boolean full=hadLease||recoveringFull;
                boolean away=awayAttempt&&selected.prefs.getBoolean("resumeAway",false);
                boolean detached=config.localBridge&&!radioLoss&&!owner.equals(LocalApService.ownerId());
                boolean retry=retryable&&!cancelled&&watch!=null&&(!config.hotspot||detached)
                        &&(full||keepWG()||away)&&config.id.equals(Profile.selected(this));
                if(rollback){
                    // Re-enter the normal home/network checks. launch() consumes the backup once.
                    requestedOwner="";fault="";waiting=false;
                    selected=new Profile(this);
                    watch.refresh();
                    return;
                }
                if(!checking&&!fault.isEmpty()&&(!cancelled||!confirmed))
                    reportLoss(fault,retry);
                if(restarting&&fault.isEmpty()&&watch!=null){
                    restarting=false;cancelled=false;waiting=false;
                    selected=new Profile(this);
                    // Only the old worker's completed shutdown may start a replacement.
                    watch.refresh();
                }else if(retry){
                    if(detached)requestedOwner="";
                    recoveringFull=full;
                    if(full)onlyWG=false;
                    recoveringWG=!full&&keepWG();waiting=true;
                    retryDelay=retryDelay==0?3000:Math.min(60000,retryDelay*2);
                    reconcile();
                }else if(pauseAfter&&fault.isEmpty()&&watch!=null){
                    cancelled=false;waiting=true;pauseAfter=false;
                    reconcile();
                }else finishService();
            });
        }
    }
}
