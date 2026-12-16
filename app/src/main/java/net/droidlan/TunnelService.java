package net.droidlan;

import android.app.*;
import android.content.*;
import android.os.Handler;
import android.os.PowerManager;
import android.os.Looper;
import android.os.IBinder;
import android.os.SystemClock;
import java.io.*;
import java.text.SimpleDateFormat;
import java.util.*;

public final class TunnelService extends Service {
    private boolean repairing;
    static final String CHECK="check", REPAIR="repair", START="start", STOP="stop";
    static final String APPLY="apply", RELOAD="reload", RULES_CHANGED="rules-changed", RECONNECT="reconnect",FLUSH="flush";
    static volatile boolean busy, checking, waiting;
    static boolean applying,restarting,policyUnknown;
    static String applyError="",activeWG="";
    private static Profile active;
    private static String activeOwner="";
    private static String requestedOwner="";
    private String sharedProfile;
    private LocalApService.Session takeover;
    private Profile phone;
    private String phoneWG;
    static volatile String phase="", fault="", address="", subnet="", checkResult="";
    static volatile long rx,tx,last,since;
    static volatile String dns6="",ipv6="",dnsWarning="";
    static volatile LeaseInfo lease=LeaseInfo.EMPTY;
    static volatile String hotspotReport="";
    private String upstream="";
    static volatile Runnable listener;
    static int finishedChecks;
    static final ArrayList<String> history=new ArrayList<>();
    private static final Handler main=new Handler(Looper.getMainLooper());
    private volatile boolean cancelled;
    private volatile Process child;
    private HomeWatch watch;
    private Profile selected;
    private boolean running,pauseAfter,queued,reload,manualFlush,resetCache;
    // A refresh arriving during APPLY may concern the old policy, its replacement, or both.
    private boolean refreshActive,refreshInFlight;
    private String retainedError="";
    private Profile inFlight;
    private final Runnable applyTimeout=this::policyStalled;
    private final Runnable networkChanged=this::reconcile;
    private final Runnable resume=this::resumeIfReady;
    private static final int ID=81;
    static final String CHANNEL="tunnel";
    static void update(){
        main.post(()->{ Runnable task=listener; if(task!=null) task.run(); });
    }
    static synchronized void log(String message){
        history.add(new SimpleDateFormat("HH:mm:ss",Locale.US).format(new Date())+"  "+message);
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
    private Notification notification(String msg,String rates){
        PendingIntent open=PendingIntent.getActivity(this,0,new Intent(this,MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),PendingIntent.FLAG_IMMUTABLE);
        PendingIntent stop=PendingIntent.getService(this,1,new Intent(this,TunnelService.class)
                .setAction(STOP),PendingIntent.FLAG_IMMUTABLE);
        Notification.Builder builder=new Notification.Builder(this,CHANNEL)
                .setCategory(Notification.CATEGORY_SERVICE).setShowWhen(false)
                .setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
                .setOngoing(true).setOnlyAlertOnce(true).setContentIntent(open)
                .addAction(new Notification.Action.Builder(null,waiting?"取消恢复":"断开",stop).build());
        if(rates==null)return builder.setSmallIcon(R.drawable.notify)
                .setContentTitle("Droid LAN").setContentText(msg).build();
        return builder.setSmallIcon(R.drawable.tunnel_connected)
                .setContentTitle("Droid LAN · 隧道已连接").setContentText(rates)
                .setStyle(new Notification.BigTextStyle().bigText(rates+"\n隧道地址  "+address)).build();
    }
    void step(String msg){
        if(!cancelled)announce(msg);
    }
    private void announce(String msg){
        phase=msg; log(msg);
        getSystemService(NotificationManager.class).notify(ID,notification(msg,null));
    }
    private void showSpeed(Process session,TunnelRate meter){
        String rates=meter.text(),status=phase;
        main.post(()->{
            if(child!=session||cancelled||address.isEmpty()||!phase.equals(status))return;
            getSystemService(NotificationManager.class).notify(ID,notification(status,rates));
        });
    }
    static String connectionProblem(Context context,Profile target){
        if(!target.valid()||target.publicKey().isEmpty())return "请先补全隧道配置。";
        try{RouteRules.resolver(context,target);}
        catch(IOException missing){return missing.getMessage();}
        if(Profile.ipv4(target.v[0])&&RouteRules.contains(RouteRules.network(target,context),target.v[0]))
            return "公网入口与 WireGuard 网段冲突。";
        return "";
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
        if(START.equals(action)||CHECK.equals(action)||REPAIR.equals(action))context.startForegroundService(i);
        else context.startService(i);
    }
    static void applyShared(Context context,Profile target){
        context.startService(new Intent(context,TunnelService.class).setAction(RECONNECT)
                .putExtra("sharedProfile",target.id));
    }
    private void foreground(String status){
        NotificationManager manager=getSystemService(NotificationManager.class);
        manager.createNotificationChannel(new NotificationChannel(CHANNEL,"隧道状态",NotificationManager.IMPORTANCE_LOW));
        startForeground(ID,notification(status,null));
    }
    private void endTakeover(){
        if(takeover!=null&&takeover==LocalApService.session()&&takeover.pending)
            takeover.result("自动桥接已取消，请重新尝试。");
        takeover=null;phone=null;phoneWG=null;
    }
    @Override public int onStartCommand(Intent intent,int flags,int startId){
        if(intent==null||STOP.equals(intent.getAction())){
            LocalApService.cancelPendingBridge();
            endTakeover();
            pauseAfter=false;restarting=false;
            if(running){cancel();announce("正在断开");}
            else{if(waiting)log("已取消离家恢复");finishService();}
            return START_NOT_STICKY;
        }
        String action=intent.getAction();
        boolean start=START.equals(action),replace=RECONNECT.equals(action);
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
            if(!valid||auto&&(!claimed||replace!=busy||checking||restarting||replace&&cancelled)){
                if(claimed)s.result("连接条件已变化，请重试桥接。");
                log("专用热点或隧道配置已变化，已取消本次连接");
                if(!busy){
                    if(start)stopForeground(STOP_FOREGROUND_REMOVE);
                    stopSelfResult(startId);
                }
                return START_NOT_STICKY;
            }
            if(start&&busy)return START_NOT_STICKY;
            endTakeover();
            requestedOwner=owner==null?"":owner;
            sharedProfile=shared;
            if(auto){
                takeover=s;
                if(replace&&active!=null&&!active.hotspot&&active.id.equals(target)){
                    phone=active;phoneWG=activeWG;
                }
            }
        }
        if(RULES_CHANGED.equals(action)){
            if(!busy)stopSelfResult(startId);
            else if(running&&!checking&&!cancelled){
                List<String> modes=intent.getStringArrayListExtra("modes");
                refreshActive|=modes.contains(active.routeMode);
                refreshInFlight|=inFlight!=null&&modes.contains(inFlight.routeMode);
                sendPolicy();
            }
            return START_NOT_STICKY;
        }
        if(FLUSH.equals(action)){
            if(!busy)stopSelfResult(startId);
            else if(running&&!cancelled&&!address.isEmpty()&&!applying&&!policyUnknown&&applyError.isEmpty()){
                manualFlush=true;sendPolicy();
            }
            return START_NOT_STICKY;
        }
        if(APPLY.equals(action)||RELOAD.equals(action)||RECONNECT.equals(action)){
            // An edit that races a disconnect must never start a new session.
            if(!busy)stopSelfResult(startId);
            else if(!checking){
                if(RECONNECT.equals(action))reconnect();
                else queuePolicy(RELOAD.equals(action));
            }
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
    // The service keeps the last acknowledged snapshot separate from saved preferences.
    // A route change may arrive while an un-applied transport draft is already saved.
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
                &&boundTo(LocalApService.ownerId())&&(p.localBridge||s.awaitingReady(p.id));
    }
    static boolean bridging(){
        return active!=null&&active.hotspot&&(!active.localBridge||boundTo(LocalApService.ownerId()));
    }
    static boolean transportChanged(Context ctx,Profile p){
        if(active==null)return false;
        boolean disabling=bridging()&&(active.localBridge?!localSelected(p):!p.sharedBridge());
        return disabling||!active.id.equals(p.id)||!Arrays.equals(active.v,p.v)
                ||!activeWG.equals(RouteRules.network(p,ctx));
    }
    private void reconnect(){
        Profile target=new Profile(this);
        if(!target.valid()||target.publicKey().isEmpty()){
            endTakeover();log("配置不完整，无法应用");return;
        }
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
    private void clearPolicyUpdate(){
        main.removeCallbacks(applyTimeout);
        queued=reload=applying=policyUnknown=manualFlush=resetCache=false;
        inFlight=null;applyError=retainedError="";
        refreshActive=refreshInFlight=false;
    }
    private void queuePolicy(boolean force){
        if(!running||cancelled)return;
        reload|=force;
        queued=true;
        if(inFlight!=null)return;
        applyError="";applying=true;update();
        if(!address.isEmpty())sendPolicy();
    }
    private void sendPolicy(){
        if(cancelled||child==null||inFlight!=null||address.isEmpty())return;
        // Maintenance uses the last acknowledgement, even when preferences contain
        // a rejected edit. Settle any queued edit before choosing a refresh target.
        boolean edit=queued;
        queued=false;
        Profile candidate=edit?new Profile(this,selected.id):active;
        if(edit&&!reload&&candidate.samePolicy(active)){
            edit=false;
            applying=false;applyError="";
        }
        if(!edit&&!manualFlush&&!refreshActive){update();return;}
        Profile next=edit?candidate:active;
        boolean clear=manualFlush||!next.sameDns(active)||!next.routeMode.equals(active.routeMode);
        resetCache=clear||refreshActive;
        // An edit reads both the current rules and upstream. On rejection the old
        // policy still needs its pending refresh. Go compares bytes and DNS paths.
        if(!edit)refreshActive=false;
        String freshness=clear?"fresh":"keep";
        reload=false;
        retainedError=edit?"":applyError;
        applying=true;inFlight=next;
        update();
        Process process=child;
        main.postDelayed(applyTimeout,30000);
        // Only one command may be outstanding. The reader keeps processing stats and STOP.
        new Thread(()->{
            String resolver;
            try{resolver=RouteRules.resolver(this,next);}
            catch(IOException ex){main.post(()->policyResult(next,ex.getMessage()));return;}
            String rules;
            try{rules=RouteRules.payload(this,next.routeMode);}
            catch(IOException ex){main.post(()->policyResult(next,"无法载入分流规则"));return;}
            if(cancelled||child!=process)return;
            try{
                OutputStream out=process.getOutputStream();
                out.write(("APPLY "+next.routingArgs()+" "+resolver+" "+freshness+"\n"+rules).getBytes("US-ASCII"));
                out.flush();
            }catch(IOException ex){
                // A partial frame cannot safely be retried on this pipe.
                main.post(()->{if(inFlight==next)policyStalled();});
            }
        },"route-apply").start();
    }
    private void policyStalled(){
        if(inFlight==null||cancelled)return;
        applying=false;policyUnknown=true;
        applyError="未收到分流确认，请应用并重连";
        if(manualFlush)ResolverFlush.result="刷新失败，未收到隧道确认。";
        log(applyError);
    }
    private void policyResult(Profile request,String message){
        if(request==null||inFlight!=request||cancelled)return;
        main.removeCallbacks(applyTimeout);
        inFlight=null;applying=policyUnknown=false;
        applyError=message.isEmpty()?retainedError:message;
        retainedError="";
        if(message.isEmpty()){
            System.arraycopy(selected.v,0,request.v,0,selected.v.length);
            request.hotspot=selected.hotspot;
            request.localBridge=selected.localBridge;
            active=request;
            refreshActive=refreshInFlight;
            if(resetCache)ResolverFlush.request(this,"Droid LAN 已刷新 DNS 状态");
            if(!manualFlush)log("分流已应用 · "+RoutingPanel.modeName(active)+" · "+RoutingPanel.dnsLabel(active));
        }else{
            if(manualFlush)ResolverFlush.result="未刷新 Droid LAN 缓存，"+message;
            log("分流未应用，保留原规则 · "+message);
        }
        manualFlush=resetCache=refreshInFlight=false;
        sendPolicy();
    }
    private void launch(){
        if(!checking){
            selected=new Profile(this);
            boolean restoring=false;
            if(takeover!=null){
                if(!selected.id.equals(takeover.target)||selected.hotspot&&!selected.localBridge){
                    log("隧道配置已切换，已取消自动桥接");finishService();return;
                }
                if(takeover==LocalApService.session()&&requestedOwner.equals(LocalApService.ownerId())){
                    selected.hotspot=selected.localBridge=true;
                }else if(phone!=null){
                    // Only a confirmed shutdown of this phone session may reach launch again.
                    selected=phone;restoring=true;requestedOwner="";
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
            activeWG=restoring?phoneWG:RouteRules.network(selected,this);
            if(takeover!=null&&!restoring)takeover.launched();
            endTakeover();
            upstream=watch.upstream;
        }
        running=true;waiting=false;cancelled=false;pauseAfter=false;
        rx=tx=last=since=0;
        if(!checking&&!phase.equals("准备连接"))step("准备连接");
        Profile cfg=selected;
        String wg=activeWG,owner=activeOwner;
        new Thread(()->runTunnel(cfg,wg,owner),"droid-lan").start();
    }
    private HomePolicy.Action decision(){
        return HomePolicy.decide(watch.state,running,waiting,selected.resumeAway,watch.internet);
    }
    private void reconcile(){
        if(watch==null||!busy||checking||running&&cancelled)return;
        if(!selected.id.equals(Profile.selected(this)))return; // switching profiles
        selected.resumeAway=selected.prefs.getBoolean("resumeAway",false);
        if(waiting&&!selected.resumeAway){log("已取消离家恢复");finishService();return;}
        main.removeCallbacks(resume);
        switch(decision()){
            case CONNECT:
                if(waiting){
                    step("已离开家庭网络，准备恢复连接");
                    main.postDelayed(resume,1800);
                }else launch();
                break;
            case PAUSE:
            case BLOCK:
            case FINISH:
                boolean home=watch.state==HomeNetwork.State.HOME;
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
                if(!upstream.equals(watch.upstream)){
                    upstream=watch.upstream;
                    refreshActive|=active.usesLocalDns();
                    refreshInFlight|=inFlight!=null&&inFlight.usesLocalDns();
                    sendPolicy();
                }
                break;
        }
    }
    private void resumeIfReady(){
        if(waiting&&watch!=null&&selected.id.equals(Profile.selected(this))&&watch.settled()&&decision()==HomePolicy.Action.CONNECT){
            log("正在恢复隧道连接");launch();
        }
    }
    private void detachWatch(){
        main.removeCallbacks(resume);
        if(watch!=null){watch.remove(networkChanged);watch=null;}
    }
    private void finishService(){
        endTakeover();sharedProfile=null;
        if(checking)finishedChecks++;
        detachWatch();clearPolicyUpdate();restarting=false;active=null;activeWG=activeOwner=requestedOwner="";
        lease=LeaseInfo.EMPTY;hotspotReport="";dns6=ipv6=dnsWarning="";
        address="";subnet="";phase="";busy=false;checking=false;waiting=false;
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
        Process p=child;
        if(!activeOwner.isEmpty()&&(!restarting||!activeOwner.equals(requestedOwner))){
            LocalApService.stopBound(activeOwner,()->{if(p!=null)RootPipe.disconnect(p);});
        }else if(p!=null)RootPipe.disconnect(p);
    }
    @Override public void onDestroy(){
        endTakeover();requestedOwner="";
        detachWatch();pauseAfter=false;restarting=false;clearPolicyUpdate();cancel();super.onDestroy();
    }
    private void runTunnel(Profile config,String network,String owner){
        String error="无法启动 Root，请在 KernelSU 授权 Droid LAN";
        String cleanupError="";
        boolean completed=false,closed=false,started=false;
        PowerManager.WakeLock setup=getSystemService(PowerManager.class)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK,"DroidLAN:setup");
        setup.setReferenceCounted(false);
        try{
            String args="",key="",rules="";
            if(!checking){
                if(!config.valid()){fault="请先检查隧道配置";return;}
                step("正在解析路由器地址");
                error="无法解析端点，请检查地址和网络";
                String endpoint=config.endpoint();
                if(RouteRules.contains(network,endpoint)){fault="WireGuard 公网入口与隧道网段冲突";return;}
                String resolver;
                try{resolver=RouteRules.resolver(this,config);}
                catch(IOException ex){fault=ex.getMessage();return;}
                args=config.args(endpoint)+" "+network+" "+resolver;
                error="无法读取分流规则，请在配置页更新";
                rules=RouteRules.payload(this,config.routeMode);
                error="无法解密本机密钥，请在配置中重新生成";
                key=config.secret();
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
            String fields=getApplicationInfo().nativeLibraryDir+"\n"+(checking?"check":config.localBridge?
                    "start-bridge-local\n"+owner:config.hotspot?"start-bridge":"start")+"\n";
            if(repairing)fields=getApplicationInfo().nativeLibraryDir+"\nrepair\n"+config.mac()+"\n";
            if(!checking) fields+=args+"\n"+key+"\n";
            input.write(fields.getBytes("UTF-8"));
            input.flush();
            fields=null; key=null;
            TunnelRate meter=new TunnelRate();
            try(BufferedReader in=new BufferedReader(new InputStreamReader(p.getInputStream()))){
                String line;
                while((line=in.readLine())!=null){
                    if(line.equals("CLOSED")){closed=true;input.close();break;}
                    if(line.startsWith("CLEANUP_ERROR ")){
                        cleanupError=line.substring(14);
                        log(cleanupError);
                        continue;
                    }
                    if(line.equals("SESSION")||line.startsWith("LEASE "))started=true;
                    if(cancelled)continue;
                    if(line.equals("HOTSPOT_LOST")){
                        if(!owner.isEmpty()){
                            hotspotReport="{\"State\":\"isolated\",\"Detail\":\"隧道中断，正在停止专用热点\"}";
                            step("隧道中断，正在停止专用热点");
                            main.post(()->{if(child==p)LocalApService.stopBound(owner,()->RootPipe.disconnect(p));});
                            continue;
                        }
                        hotspotReport="{\"State\":\"isolated\",\"Detail\":\"隧道中断，请关闭系统热点后结束隔离\"}";
                        String reason=fault;
                        if(!reason.isEmpty())log(reason);
                        main.post(()->{
                            if(child!=p)return;
                            clearPolicyUpdate();
                            ResolverFlush.request(this,"隧道已断开，热点暂停转发");
                        });
                        address="";subnet="";lease=LeaseInfo.EMPTY;
                        step("热点已隔离，请先关闭热点再结束隔离");
                        continue;
                    }
                    if(line.startsWith("HOTSPOT ")){
                        // Publish in pipe order, including HOTSPOT_LOST. Only persistence needs the main thread.
                        hotspotReport=line.substring(8);
                        if(!owner.isEmpty()&&HotspotPanel.ready(hotspotReport))main.post(()->{
                            LocalApService.Session s=LocalApService.session();
                            if(child==p&&!cancelled&&s!=null&&owner.equals(LocalApService.ownerId())
                                    &&(s.granting||!s.bridgeError.isEmpty())&&HotspotPanel.ready(hotspotReport))
                                s.confirmed(this,config.id);
                        });
                        update();
                        continue;
                    }
                    if(line.equals("APPLIED")||line.startsWith("REJECT ")){
                        String problem=line.equals("APPLIED")?"":line.substring(7);
                        main.post(()->{if(child==p)policyResult(inFlight,problem);});
                        continue;
                    }
                    if(line.equals("RULES")){
                        step("正在载入分流规则");
                        input.write(rules.getBytes("US-ASCII"));
                        input.flush();
                        rules="";
                        continue;
                    }
                    if(line.startsWith("LOG ")) log(line.substring(4));
                    if(line.startsWith("ERROR ")) fault=line.substring(6);
                    if(line.startsWith("STEP ")){error="隧道意外结束";step(line.substring(5));}
                    if(line.equals("REPAIRED")){
                        checkResult="残留检查完成，隧道接口可用";completed=true;step(checkResult);
                    }
                    if(line.equals("CHECKED")){
                        checkResult="设备环境正常";completed=true;step(checkResult);
                    }
                    if(line.startsWith("DNS6 ")){dns6=line.substring(5);update();}
                    if(line.startsWith("IPV6 ")){ipv6=line.substring(5);update();}
                    if(line.startsWith("DNSWARN ")){
                        dnsWarning=line.equals("DNSWARN -")?"":line.substring(8);
                        if(!dnsWarning.isEmpty())log(dnsWarning);else update();
                    }
                    if(line.startsWith("LEASE ")||line.startsWith("RENEW ")){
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
                        showSpeed(p,meter);
                        if(renew){
                            log("DHCP 租约已更新");
                            main.post(()->{if(child==p&&watch!=null&&!cancelled)watch.refresh();});
                            continue;
                        }
                        main.post(()->{
                            if(child!=p||watch==null||cancelled)return;
                            watch.refresh();
                            sendPolicy();
                        });
                        if(setup.isHeld()) setup.release();
                    }
                    if(line.startsWith("STATS ")){
                        String[] s=line.split(" ");
                        rx=Long.parseLong(s[1]);tx=Long.parseLong(s[2]);last=Long.parseLong(s[3]);update();
                        long received=s.length==6?Long.parseLong(s[4]):rx;
                        long sent=s.length==6?Long.parseLong(s[5]):tx;
                        if(meter.sample(SystemClock.elapsedRealtime(),received,sent))showSpeed(p,meter);
                    }
                }
            }
            p.waitFor();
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
            boolean confirmed=closed;
            main.post(()->{
                if(!address.isEmpty())ResolverFlush.request(this,confirmed?"Droid LAN 已结束本次 DNS 会话":"未确认 Droid LAN 会话清理结果");
                running=false;lease=LeaseInfo.EMPTY;hotspotReport="";dns6=ipv6=dnsWarning="";address="";subnet="";
                LocalApService.Session s=LocalApService.session();
                if(s!=null&&s.awaitingReady(config.id)){
                    s.clearBridge();
                    if(!restarting)s.result(fault.isEmpty()?"隧道未就绪，请重新尝试。":fault);
                }
                clearPolicyUpdate();active=null;activeWG=activeOwner="";
                if(restarting&&fault.isEmpty()&&watch!=null){
                    restarting=false;cancelled=false;waiting=false;
                    selected=new Profile(this);
                    // Only the old worker's completed shutdown may start a replacement.
                    watch.refresh();
                }else if(pauseAfter&&fault.isEmpty()&&watch!=null){
                    cancelled=false;waiting=true;pauseAfter=false;
                    reconcile();
                }else finishService();
            });
        }
    }
}
