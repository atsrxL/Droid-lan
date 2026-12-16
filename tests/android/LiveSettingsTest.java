package net.droidlan;

import android.app.AlertDialog;
import android.app.Notification;
import android.app.NotificationManager;
import android.content.Context;
import android.content.Intent;
import android.os.Looper;
import android.view.View;
import android.widget.EditText;
import java.time.Duration;
import java.util.Arrays;
import java.util.function.BooleanSupplier;
import org.junit.After;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.android.controller.ServiceController;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowAlertDialog;
import static net.droidlan.TrafficUiTest.*;
import static net.droidlan.TunnelService.*;
import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

/** Exercise actual Activity commands, the foreground service and the fake-su pipe. */
@RunWith(RobolectricTestRunner.class)
@Config(sdk=35,qualifiers="w412dp-h900dp-mdpi")
public final class LiveSettingsTest {
    private ActivityController<MainActivity> ui;
    private ServiceController<TunnelService> service;
    private ServiceController<LocalApService> radio;
    private Profile p;
    private MainActivity a;
    private int seq;

    private void waitFor(BooleanSupplier test)throws Exception{
        for(int i=0;i<300;i++){
            shadowOf(Looper.getMainLooper()).idle();
            if(test.getAsBoolean())return;
            Thread.sleep(20);
        }
        fail("timeout: "+phase+" "+fault+" "+applyError+" "+logs());
    }
    private void call(String action){service.get().onStartCommand(new Intent(action),0,++seq);}
    private void deliver(String expected){
        Intent event=shadowOf(a.getApplication()).getNextStartedService();
        assertNotNull("not sent: "+expected,event);
        assertEquals(expected,event.getAction());
        service.get().onStartCommand(event,0,++seq);
    }
    private void start(int host)throws Exception{
        clear();
        Context ctx=RuntimeEnvironment.getApplication();
        p=new Profile(ctx);p.generate();
        p.v[0]="203.0.113."+host;
        byte[] key=new byte[32];key[0]=55;p.v[1]=Profile.b64(key);p.save();
        ui=Robolectric.buildActivity(MainActivity.class).setup();a=ui.get();
        service=Robolectric.buildService(TunnelService.class).create();
        call(START);
        if(host==94){waitFor(()->phase.contains("正在获取 DHCP 地址"));return;}
        waitFor(()->phase.startsWith("已连接"));
        a.show(3);
    }
    @Test public void rateUsesElapsedTimeAndResetsOnCounterChange(){
        TunnelRate meter=new TunnelRate();
        assertFalse(meter.sample(0,30000,200));
        assertFalse(meter.sample(250,36000,400));
        assertTrue(meter.sample(2000,3030000,600));
        assertEquals("↓ 下载 1.5 MB/s    ↑ 上传 200 B/s",meter.text());
        assertTrue(meter.sample(3000,3030000,600));
        assertEquals("↓ 下载 0 B/s    ↑ 上传 0 B/s",meter.text());
        assertFalse(meter.sample(4000,3030000,600));
        assertTrue(meter.sample(5000,4,3));
        assertTrue(meter.text().contains("测量"));
        assertTrue(meter.sample(6000,1004,2000000003L));
        assertEquals("↓ 下载 1.0 KB/s    ↑ 上传 2.0 GB/s",meter.text());
    }
    private Notification tunnelNotification(){
        return shadowOf(a.getSystemService(NotificationManager.class)).getNotification(81);
    }
    @Test public void notificationTracksTransportEvenWithUiStopped()throws Exception{
        start(87);waitFor(()->rx==111);
        Notification n=tunnelNotification();
        assertEquals(R.drawable.tunnel_connected,n.getSmallIcon().getResId());
        assertEquals("tunnel",n.getChannelId());
        assertTrue((n.flags&Notification.FLAG_ONGOING_EVENT)!=0);
        assertTrue((n.flags&Notification.FLAG_ONLY_ALERT_ONCE)!=0);
        assertEquals("断开",n.actions[0].title);
        assertTrue(n.extras.getString(Notification.EXTRA_BIG_TEXT).contains(address));
        ui.pause().stop();
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(2));
        call(RELOAD);
        waitFor(()->!applying&&rx==112&&tunnelNotification().extras.getString(Notification.EXTRA_TEXT).contains("MB/s"));
        n=tunnelNotification();
        assertEquals("↓ 下载 2.0 MB/s    ↑ 上传 250 KB/s",n.extras.getString(Notification.EXTRA_TEXT));
        assertEquals(223,tx);
        assertFalse(logs().contains("MB/s"));
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1));
        call(RELOAD);
        waitFor(()->!applying&&tunnelNotification().extras.getString(Notification.EXTRA_TEXT).contains("0 B/s"));
        call(STOP);waitFor(()->!busy);
        assertNull(tunnelNotification());
        ui.restart().start().resume();
        call(START);waitFor(()->rx==111);
        assertTrue(tunnelNotification().extras.getString(Notification.EXTRA_TEXT).contains("测量"));
    }
    @Test public void hiddenNotificationsLinkToAppSettings()throws Exception{
        start(22);
        shadowOf(a.getSystemService(NotificationManager.class)).setNotificationsEnabled(false);
        a.show(0);
        view(a,"状态栏图标不可见 · 设置隧道通知 ›").performClick();
        Intent intent=shadowOf(a).getNextStartedActivity();
        assertEquals(android.provider.Settings.ACTION_APP_NOTIFICATION_SETTINGS,intent.getAction());
        assertEquals("net.droidlan",intent.getStringExtra(android.provider.Settings.EXTRA_APP_PACKAGE));
        assertTrue(busy);
    }
    @Test public void networkChangePreservesRejectedDraft()throws Exception{
        start(99);
        toggle("代理全部 LAN");waitFor(()->!applying);
        assertFalse(effective(p).allLan);
        String rejection=applyError;assertFalse(rejection.isEmpty());
        Context ctx=RuntimeEnvironment.getApplication();
        android.net.ConnectivityManager cm=ctx.getSystemService(android.net.ConnectivityManager.class);
        android.net.LinkProperties prop=new android.net.LinkProperties();
        prop.setInterfaceName("rmnet_data3");
        prop.setDnsServers(java.util.Collections.singletonList(java.net.InetAddress.getByName("192.0.2.58")));
        shadowOf(cm).setLinkProperties(cm.getActiveNetwork(),prop);
        HomeWatch.get(ctx).refresh();
        waitFor(()->!applying&&logs().split("command ",-1).length>=3);
        assertTrue(new Profile(a).allLan);
        assertFalse("network refresh silently reapplied a rejected edit",effective(p).allLan);
        assertEquals(rejection,applyError);
        assertTrue(logs().contains("upstream 192.0.2.58 rmnet_data3"));
    }

    @Test public void applyProfileDuringHomePause()throws Exception{
        start(22);
        p.home=new HomeNetwork("Home","192.168.123.0/24");
        p.homeEnabled=p.resumeAway=true;p.save();
        Profile other=Profile.fresh(a);other.generate();other.name("工作室");
        other.v[0]="203.0.113.25";other.v[1]=p.v[1];other.save();
        Profile.publish(a,Arrays.asList(p.id,other.id),p.id);
        a.showProfiles();sheet("工作室");
        java.lang.reflect.Method publish=HomeWatch.class.getDeclaredMethod("publish",HomeNetwork.State.class);
        publish.setAccessible(true);publish.invoke(HomeWatch.get(a),HomeNetwork.State.HOME);
        assertTrue(phase.contains("正在断开"));
        sheet("应用并重连");deliver(RECONNECT);
        waitFor(()->waiting||phase.startsWith("已连接")||!busy);
        assertFalse("profile lost during cleanup",waiting);
        assertEquals(other.id,effective(p).id);
    }

    @Test public void cleanupConfirmationBeforeLease()throws Exception{
        start(94);
        assertTrue(address.isEmpty());
        call(RECONNECT);
        waitFor(()->!busy||logs().split("fixture ",-1).length>2);
        assertTrue(fault,fault.contains("未确认旧连接"));
        assertEquals(1,logs().split("fixture ",-1).length-1);
    }

    @Test public void changedListsAndRetry()throws Exception{
        start(22);select("黑名单模式");waitFor(()->!applying);
        Context ctx=RuntimeEnvironment.getApplication();
        byte[] bundled=TunnelService.asset(ctx,RouteRules.GFW).getBytes("UTF-8");
        assertFalse(RouteRules.install(ctx,RouteRules.GFW,bundled));
        clear();
        call(RELOAD);waitFor(()->!applying);
        assertTrue(logs().contains("dns-applied follow - keep"));
        clear();
        Intent changed=new Intent(RULES_CHANGED).putStringArrayListExtra("modes",new java.util.ArrayList<>(Arrays.asList("white")));
        service.get().onStartCommand(changed,0,++seq);
        assertFalse(applying);
        changed.putStringArrayListExtra("modes",new java.util.ArrayList<>(Arrays.asList("black")));
        service.get().onStartCommand(changed,0,++seq);
        waitFor(()->!applying);
        assertTrue(logs().contains("dns-applied follow - keep"));
        assertEquals(1,logs().split("command ",-1).length-1);
    }
    @Test public void pendingEditAlsoAppliesNewList()throws Exception{
        start(22);select("黑名单模式");waitFor(()->!applying);
        clear();
        // Main looper is paused. Hold the first acknowledgement until both events are queued.
        toggle("mDNS");toggle("SSDP");
        Intent changed=new Intent(RULES_CHANGED).putStringArrayListExtra("modes",new java.util.ArrayList<>(Arrays.asList("black")));
        service.get().onStartCommand(changed,0,++seq);
        waitFor(()->!applying);
        assertTrue(effective(p).mdns&&effective(p).ssdp);
        assertEquals(logs(),2,logs().split("command ",-1).length-1);
        assertFalse(logs(),logs().contains("dns-applied follow - fresh"));
    }
    @After public void end()throws Exception{
        if(service!=null){
            if(busy){call(STOP);waitFor(()->!busy);}
            service.destroy();
        }
        if(radio!=null)radio.destroy();
        if(ui!=null){LocalApService.stop(a);ui.close();}
        clear();
    }
    private boolean hasSheet(String label){
        AlertDialog d=ShadowAlertDialog.getLatestAlertDialog();
        return d!=null&&d.isShowing()&&find(d.getWindow().getDecorView(),label)!=null;
    }
    private void sheet(String label){
        AlertDialog d=ShadowAlertDialog.getLatestAlertDialog();
        assertTrue(d.isShowing());
        View v=find(d.getWindow().getDecorView(),label);
        assertNotNull(label,v);
        while(!v.isClickable()&&v.getParent() instanceof View)v=(View)v.getParent();
        assertTrue(v.performClick());
    }
    private void select(String label){
        view(a,"选择公网分流模式").performClick();sheet(label);deliver(APPLY);
    }
    private void toggle(String label){
        View t=view(a,label);
        while(!t.isClickable()&&t.getParent() instanceof View)t=(View)t.getParent();
        assertTrue(t.isEnabled());assertTrue(t.performClick());deliver(APPLY);
    }

    @Test public void x70PreflightBlocksWithoutDisconnectOrPermission()throws Exception{
        start(22);
        view(a,"热点桥接").performClick();
        java.nio.file.Path file=java.nio.file.Paths.get(System.getenv("DROIDLAN_TEST_SSID_FILE")+".probe");
        String before=address;
        try{
            org.json.JSONObject x70=new org.json.JSONObject().put("Status","blocked").put("Config","开启").put("Coordinator","开启")
                .put("Radio","当前没有 SoftAP").put("HAL","当前未启动").put("Reason","BPF 配置开启");
            java.nio.file.Files.write(file,x70.toString().getBytes("UTF-8"));
            view(a,"热点桥接预检").performClick();
            waitFor(()->hasSheet("当前未启动")&&hasSheet("BPF 配置开启"));
            sheet("关闭");
            view(a,"启用热点桥接").performClick();sheet("允许并启用");
            waitFor(()->hasSheet("暂不能桥接"));sheet("关闭");
            assertFalse(new Profile(a).hotspot);
            Profile other=Profile.fresh(a);other.generate();other.name("工作室");
            other.v[0]="203.0.113.25";other.v[1]=p.v[1];other.hotspot=true;other.save();
            Profile.publish(a,Arrays.asList(p.id,other.id),p.id);
            a.showProfiles();sheet("工作室");sheet("应用并重连");
            // Even a profile with shared-hotspot consent is a phone-only switch.
            deliver(RECONNECT);
            waitFor(()->!restarting&&logs().contains("fixture 203.0.113.25")&&!address.isEmpty());
            assertEquals(other.id,Profile.selected(a));
            assertFalse(effective(other).hotspot);
            assertFalse(transportChanged(a,other));
            view(a,"热点桥接").performClick();
            view(a,"应用并重连").performClick();sheet("应用并重连");
            waitFor(()->hasSheet("暂不能桥接"));
            java.nio.file.Files.write(file,new byte[0]);
            sheet("重新检查");waitFor(()->hasSheet("暂不能桥接"));
            assertFalse(hasSheet("当前未启动"));sheet("关闭");
            assertEquals(before,address);assertTrue(busy);assertFalse(restarting);
            assertNull(shadowOf(a.getApplication()).peekNextStartedService());
            assertTrue(new Profile(a).sharedBridge());
            assertFalse(logs().contains("BPF 配置开启"));
        }finally{java.nio.file.Files.deleteIfExists(file);}
    }

    private java.nio.file.Path fixture(String name){
        return java.nio.file.Paths.get(System.getenv("DROIDLAN_TEST_SSID_FILE")+"."+name);
    }
    private void rootAp(boolean auto)throws Exception{
        java.nio.file.Files.deleteIfExists(fixture("local-count"));
        LocalApService.enqueue(a,new LocalApService.Config("  test$;屋  ","  \\a$; b!  ",2),auto);
        Intent request=shadowOf(a.getApplication()).getNextStartedService();
        assertNotNull(request);assertNull(request.getExtras());
        radio=Robolectric.buildService(LocalApService.class).create();
        radio.get().onStartCommand(request,0,1);
        waitFor(()->!LocalApService.ownerId().isEmpty());
    }
    private void awaitBridge()throws Exception{
        waitFor(()->shadowOf(a.getApplication()).peekNextStartedService()!=null);
        AlertDialog dialog=ShadowAlertDialog.getLatestAlertDialog();
        assertTrue(dialog==null||!dialog.isShowing());
        assertEquals(1,java.nio.file.Files.readAllLines(fixture("local-count")).size());
        assertFalse(new Profile(a).localBridge);
        assertFalse(view(a,"连接二维码").isEnabled());
    }
    private void connectDedicated(int endpoint)throws Exception{
        start(endpoint);
        view(a,"热点桥接").performClick();
        rootAp(true);
        awaitBridge();
        assertFalse(effective(p).localBridge);
        deliver(RECONNECT);
        waitFor(()->!restarting&&hotspotReport.contains("root-test")&&!address.isEmpty()&&new Profile(a).localBridge);
        a.refresh();view(a,"192.168.123.66");
        assertTrue(view(a,"连接二维码").isEnabled());
        assertTrue(effective(p).localBridge);
        assertTrue(new Profile(a).localBridge);
        assertTrue(localSelected(new Profile(a)));
        assertFalse(logs().contains("1234:56789"));
    }
    @Test public void dedicatedAutoConnectsFromIdleAfterRotation()throws Exception{
        start(22);call(STOP);waitFor(()->!busy);
        view(a,"热点桥接").performClick();
        rootAp(true);
        ui.recreate();a=ui.get();
        awaitBridge();deliver(START);
        waitFor(()->hotspotReport.contains("root-test")&&!address.isEmpty()&&new Profile(a).localBridge);
        assertTrue(boundTo(LocalApService.ownerId()));
        assertNull(shadowOf(a.getApplication()).peekNextStartedService());
        assertTrue(((android.widget.Switch)view(a,"启用热点桥接")).isChecked());
    }
    @Test public void localOnlySkipsProbeAndCanEnableOnce()throws Exception{
        start(22);view(a,"热点桥接").performClick();
        p.saveBridge(true,true);
        rootAp(false);
        assertFalse(new Profile(a).hotspot);
        assertFalse(java.nio.file.Files.exists(fixture("local-count")));
        assertNull(shadowOf(a.getApplication()).peekNextStartedService());
        assertTrue(view(a,"连接二维码").isEnabled());
        view(a,"启用热点桥接").performClick();
        awaitBridge();deliver(RECONNECT);
        waitFor(()->!restarting&&hotspotReport.contains("root-test")&&!address.isEmpty()&&new Profile(a).localBridge);
    }
    @Test public void rejectedAutoBridgeKeepsLeaseAndCanRetry()throws Exception{
        start(22);view(a,"热点桥接").performClick();
        String original=address;
        java.nio.file.Path probe=fixture("local-probe");
        try{
            java.nio.file.Files.write(probe,new org.json.JSONObject().put("Status","waiting")
                    .put("Reason","接口尚未就绪").toString().getBytes("UTF-8"));
            rootAp(true);
            waitFor(()->!LocalApService.session().pending);
            assertEquals("接口尚未就绪",LocalApService.session().bridgeError);
            assertFalse(view(a,"连接二维码").isEnabled());
            assertEquals(original,address);assertFalse(new Profile(a).hotspot);
            assertNull(shadowOf(a.getApplication()).peekNextStartedService());
        }finally{java.nio.file.Files.deleteIfExists(probe);}
        java.nio.file.Files.deleteIfExists(fixture("local-count"));
        view(a,"重试桥接").performClick();
        awaitBridge();deliver(RECONNECT);
        waitFor(()->!restarting&&hotspotReport.contains("root-test")&&new Profile(a).localBridge);
    }
    @Test public void switchingProfilesDuringProbeDoesNotGrantNewProfile()throws Exception{
        start(22);
        Profile other=Profile.fresh(a);other.generate();
        other.v[0]="203.0.113.25";other.v[1]=p.v[1];other.save();
        LocalApService.enqueue(a,new LocalApService.Config("Demo","12345678",1),true);
        shadowOf(a.getApplication()).getNextStartedService();
        LocalApService.Session session=LocalApService.session();
        session.started("WPA2","1234:56789");session.bridge(a,p.id);
        Profile.publish(a,Arrays.asList(p.id,other.id),other.id);
        waitFor(()->!session.pending);
        assertTrue(session.bridgeError.contains("配置已切换"));
        assertFalse(new Profile(a).hotspot);assertFalse(new Profile(a,p.id).hotspot);
        assertNull(shadowOf(a.getApplication()).peekNextStartedService());
        assertEquals(p.id,effective(other).id);
    }
    @Test public void stoppingRadioBeforeDispatchPreservesPhone()throws Exception{
        start(22);view(a,"热点桥接").performClick();
        String original=address;
        rootAp(true);awaitBridge();
        LocalApService.stop(a);
        deliver(RECONNECT);
        assertFalse(restarting);assertFalse(effective(p).hotspot);
        assertEquals(original,address);
        assertTrue(logs().contains("已取消本次连接"));
    }
    @Test public void pendingProbeCannotRestartStoppedTunnel()throws Exception{
        start(22);
        LocalApService.enqueue(a,new LocalApService.Config("Demo","12345678",1),true);
        shadowOf(a.getApplication()).getNextStartedService();
        LocalApService.Session session=LocalApService.session();
        session.started("WPA2","1234:56789");session.bridge(a,p.id);
        call(STOP);waitFor(()->!busy);
        assertFalse(session.pending);assertFalse(new Profile(a).hotspot);
        assertNull(shadowOf(a.getApplication()).peekNextStartedService());
    }
    @Test public void dedicatedSwitchKeepsPhoneAndReleasesReservation()throws Exception{
        connectDedicated(22);
        String lease=address;
        Profile updated=new Profile(a);updated.routeMode="black";updated.save();
        call(APPLY);waitFor(()->!applying);
        assertEquals("black",effective(p).routeMode);
        assertTrue(effective(p).localBridge);
        LocalApService.stop(a);
        assertFalse(localSelected(updated));
        assertFalse(transportChanged(a,updated));
        assertEquals(lease,address);
        assertTrue(busy);
        a.service(RECONNECT);deliver(RECONNECT);
        waitFor(()->!restarting&&!address.isEmpty());
        assertFalse(effective(updated).hotspot);
        assertNull(LocalApService.session());
        call(STOP);waitFor(()->!busy);
    }
    @Test public void dedicatedStopsOnDisconnect()throws Exception{
        connectDedicated(22);
        call(STOP);waitFor(()->!busy);
        assertNull(LocalApService.session());assertTrue(hotspotReport.isEmpty());
        assertTrue(new Profile(a).localBridge);
        startPhoneFromHome();
        assertNull(LocalApService.session());
        assertFalse(((android.widget.Switch)view(a,"启用热点桥接")).isChecked());
        assertFalse(view(a,"应用并重连").isShown());
    }
    @Test public void dedicatedRadioRebuildRequiresRecheck()throws Exception{
        connectDedicated(22);
        view(a,"连接二维码").performClick();
        AlertDialog qr=ShadowAlertDialog.getLatestAlertDialog();
        assertTrue(qr.isShowing());
        hotspotReport="{\"State\":\"expired\",\"Detail\":\"专用热点接口已变化\"}";
        a.refresh();
        assertFalse(qr.isShowing());
        assertFalse(view(a,"连接二维码").isEnabled());
        assertNull(find(a.getWindow().getDecorView(),"192.168.123.66"));
        view(a,"应用并重连").performClick();
        waitFor(()->shadowOf(a.getApplication()).peekNextStartedService()!=null);
        deliver(RECONNECT);
        waitFor(()->!restarting&&hotspotReport.contains("root-test")&&!address.isEmpty()&&new Profile(a).localBridge);
        assertTrue(boundTo(LocalApService.ownerId()));
        a.refresh();view(a,"192.168.123.66");
        view(a,"启用热点桥接").performClick();sheet("应用并重连");deliver(RECONNECT);
        waitFor(()->!restarting&&!address.isEmpty());
        assertNull(LocalApService.session());assertFalse(effective(p).hotspot);
    }
    @Test public void dedicatedLossReleasesOwnerBeforeUnquarantine()throws Exception{
        connectDedicated(92);
        call(RELOAD);waitFor(()->!busy);
        assertNull(LocalApService.session());
        assertTrue(hotspotReport.isEmpty());
        assertTrue(fault.contains("租约失效"));
    }

    @Test public void hotspotLossNeedsExplicitRelease()throws Exception{
        start(92);
        view(a,"热点桥接").performClick();
        view(a,"启用热点桥接").performClick();sheet("允许并启用");waitFor(()->hasSheet("应用并重连"));
        sheet("应用并重连");waitFor(()->shadowOf(a.getApplication()).peekNextStartedService()!=null);deliver(RECONNECT);
        waitFor(()->!restarting&&hotspotReport.contains("ap-test")&&!address.isEmpty());
        call(RELOAD);
        // Hold the looper while the reader receives active immediately followed by loss.
        for(int i=0;i<300&&!phase.startsWith("热点已隔离");i++)Thread.sleep(10);
        assertTrue(phase.startsWith("热点已隔离"));
        shadowOf(Looper.getMainLooper()).idle();
        assertTrue(address.isEmpty()&&hotspotReport.contains("isolated"));
        assertTrue(busy);assertFalse(hotspotReport.contains("02:77:02:00:00:01"));
        a.refresh();view(a,"结束隔离").performClick();sheet("继续隔离");assertTrue(busy);
        view(a,"结束隔离").performClick();sheet("结束隔离");deliver(STOP);waitFor(()->!busy);
        assertTrue(hotspotReport.isEmpty());
    }

    @Test public void hotspotConsentReconnectAndPrivacy()throws Exception{
        start(22);
        assertNull(find(a.getWindow().getDecorView(),"启用热点桥接"));
        view(a,"热点桥接").performClick();
        assertFalse(new Profile(a).hotspot);
        view(a,"启用热点桥接").performClick();sheet("取消");
        assertFalse(new Profile(a).hotspot);
        view(a,"启用热点桥接").performClick();sheet("允许并启用");waitFor(()->hasSheet("应用并重连"));
        sheet("稍后应用");
        assertTrue(new Profile(a).hotspot);assertFalse(effective(p).hotspot);
        assertTrue(view(a,"应用并重连").isShown());
        view(a,"配置").performClick();
        select("黑名单模式");waitFor(()->!applying);
        assertFalse(effective(p).hotspot);assertFalse(transportChanged(a,new Profile(a)));
        view(a,"热点桥接").performClick();
        view(a,"应用并重连").performClick();sheet("应用并重连");waitFor(()->shadowOf(a.getApplication()).peekNextStartedService()!=null);deliver(RECONNECT);
        waitFor(()->!restarting&&hotspotReport.contains("ap-test")&&!address.isEmpty());
        a.refresh();view(a,"已桥接 · ap-test");view(a,"关联终端 · 2");view(a,"192.168.123.56");view(a,"IP 未确认");
        assertFalse(view(a,"应用并重连").isShown());
        assertFalse(logs().contains("02:77:02:00:00:01"));
        hotspotReport="{\"State\":\"blocked\",\"Detail\":\"BPF 未关闭\"}";
        a.refresh();view(a,"已拒绝桥接");
        assertNull(find(a.getWindow().getDecorView(),"192.168.123.56"));
        call(STOP);waitFor(()->!busy);assertTrue(hotspotReport.isEmpty());
        assertTrue(new Profile(a).hotspot);
    }

    @Test public void livePolicyCoalescesAndPreservesLease()throws Exception{
        start(22);
        long original=since;String cidr=address;
        view(a,"切换").performClick();sheet("全局模式");deliver(APPLY);
        assertTrue(applying);assertEquals("home",effective(p).routeMode);
        toggle("代理全部 LAN");toggle("mDNS");toggle("SSDP");toggle("广播");toggle("其他多播");
        select("白名单模式");
        waitFor(()->!applying);
        assertEquals("",applyError);assertEquals("white 1 1 1 1 1",effective(p).routingArgs());
        assertEquals(effective(p).routingArgs(),new Profile(a).routingArgs());
        assertEquals(2,logs().split("command ",-1).length-1);
        assertEquals(1,logs().split("fixture ",-1).length-1);
        assertEquals(original,since);assertEquals(cidr,address);
        a.show(0);view(a,"白名单模式");a.show(4);view(a,"分流配置，白名单模式");
        call(RELOAD);waitFor(()->!applying);assertEquals(3,logs().split("command ",-1).length-1);
    }
    @Test public void rejectionKeepsDisplayedModeThenRetry()throws Exception{
        start(99);select("全局模式");waitFor(()->!applying);
        assertEquals("测试规则安装失败",applyError);assertFalse(address.isEmpty());
        assertEquals("global",new Profile(a).routeMode);assertEquals("home",effective(p).routeMode);
        a.show(4);view(a,"分流配置，仅家庭网络");a.show(0);view(a,"仅家庭网络");
        a.show(3);view(a,"重新应用").performClick();deliver(RELOAD);
        waitFor(()->!applying);assertEquals("",applyError);
        assertEquals("global",effective(p).routeMode);assertTrue(busy);
        select("黑名单模式");waitFor(()->!applying);
        // A missing IPv4 resolver no longer prevents IPv6-capable DNS policies.
        assertEquals("",applyError);assertEquals("black",effective(p).routeMode);
        select("全局模式");waitFor(()->!applying);assertEquals("",applyError);
    }
    @Test public void independentDnsChoicesAndCacheRefresh()throws Exception{
        start(22);assertEquals("follow",effective(p).dnsMode);
        select("全局模式");waitFor(()->!applying);
        a.show(0);view(a,"192.168.123.254");view(a,"255.255.255.0");
        view(a,"198.18.0.2\n192.168.123.20");view(a,"跟随分流 · 全部用家庭");
        view(a,"限制应用公网直连\n普通 DNS 已接管");a.show(3);
        for(String[] pick:new String[][]{{"智能 DNS","smart"},{"全部使用家庭 DNS","home"},{"全部使用本地 DNS","local"},{"跟随分流模式","follow"}}){
            view(a,"选择 DNS 策略").performClick();sheet(pick[0]);deliver(APPLY);
            waitFor(()->!applying);
            assertEquals("global",effective(p).routeMode);
            assertEquals(pick[1],effective(p).dnsMode);assertEquals(pick[1],new Profile(a).dnsMode);
            assertTrue(logs().contains("dns-applied "+pick[1]+" - fresh"));
        }
        view(a,"选择 DNS 策略").performClick();sheet("自定义 DNS");
        AlertDialog dialog=ShadowAlertDialog.getLatestAlertDialog();
        EditText field=(EditText)find(dialog.getWindow().getDecorView(),"自定义 DNS 地址");
        field.setText("invalid.test");sheet("保存并应用");assertTrue(dialog.isShowing());assertNotNull(field.getError());
        sheet("通过家庭网络查询");
        field.setText("198.18.0.2");sheet("保存并应用");deliver(APPLY);
        waitFor(()->!applying&&!ResolverFlush.pending);
        assertEquals("custom",effective(p).dnsMode);assertTrue(effective(p).customViaHome);
        assertTrue(logs().contains("dns-applied custom-home 198.18.0.2 fresh"));
        long original=since;a.refresh();view(a,"刷新 DNS 缓存").performClick();deliver(FLUSH);
        waitFor(()->!applying&&!ResolverFlush.pending);
        assertTrue(ResolverFlush.result.contains("Droid LAN 已刷新"));
        assertFalse(ResolverFlush.result.contains("Android 已确认"));
        assertEquals(original,since);assertFalse(address.isEmpty());
        assertTrue(ResolverFlush.validId("102"));assertFalse(ResolverFlush.validId("1;id"));assertFalse(ResolverFlush.validId("65536"));
        call(STOP);waitFor(()->!busy);
        assertSame(LeaseInfo.EMPTY,lease);assertTrue(dnsWarning.isEmpty()&&ipv6.isEmpty());
        a.show(0);assertNull(find(a.getWindow().getDecorView(),"192.168.123.254"));
    }
    @Test public void privateDnsAndIpv6UplinkAreReported()throws Exception{
        Context ctx=RuntimeEnvironment.getApplication();
        android.net.ConnectivityManager cm=ctx.getSystemService(android.net.ConnectivityManager.class);
        android.net.LinkProperties prop=new android.net.LinkProperties();
        prop.setInterfaceName("rmnet_data3");
        prop.setDnsServers(java.util.Collections.singletonList(java.net.InetAddress.getByName("2001:db8:2::53")));
        prop.getClass().getMethod("setUsePrivateDns",boolean.class).invoke(prop,true);
        shadowOf(cm).setLinkProperties(cm.getActiveNetwork(),prop);
        assertTrue(RouteRules.privateDns(ctx).contains("系统私人 DNS 已启用"));
        Profile target=new Profile(ctx);target.dnsMode="local";
        String fields=RouteRules.resolver(ctx,target);
        assertTrue(fields.contains(":")&&fields.endsWith(" rmnet_data3 local -"));
        target.dnsMode="custom";target.customDns="fe80::2";
        assertTrue(RouteRules.resolver(ctx,target).endsWith(" custom fe80::2%rmnet_data3"));
        prop.setDnsServers(java.util.Arrays.asList(java.net.InetAddress.getByName("2001:db8:2::53"),java.net.InetAddress.getByName("192.0.2.5")));
        shadowOf(cm).setLinkProperties(cm.getActiveNetwork(),prop);
        assertTrue(RouteRules.resolver(ctx,target).startsWith("192.0.2.5 rmnet_data3 "));
    }
    @Test public void renewClearsOldDnsAndDisplaysFailure()throws Exception{
        start(95);select("全局模式");waitFor(()->!applying);
        a.show(0);view(a,"192.168.123.253");view(a,"未提供");
        view(a,"家庭 DHCP 未提供可用 DNS，家庭查询将失败");
        view(a,"限制应用公网直连\n普通 DNS 已阻止");
        assertNull(find(a.getWindow().getDecorView(),"198.18.0.2\n192.168.123.20"));
        assertEquals("global",effective(p).routeMode);
    }
    @Test public void stagedEditsThenSingleReconnect()throws Exception{
        start(22);a.openConnection();
        EditText entry=(EditText)view(a,EditText.class);
        assertTrue(entry.isEnabled());entry.setText("203.0.113.76");
        view(a,"VXLAN").performClick();
        EditText vni=(EditText)find(a.getWindow().getDecorView(),p.v[5]);
        assertTrue(vni.isEnabled());vni.setText("205");
        view(a,"应用").performClick();sheet("稍后应用");
        assertTrue(transportChanged(a,new Profile(a)));assertEquals("100",effective(p).v[5]);
        assertEquals("205",new Profile(a).v[5]);a.show(0);view(a,"VNI 100  ·  UDP 4789");
        a.show(3);select("全局模式");waitFor(()->!applying);
        assertEquals("100",effective(p).v[5]);
        view(a,"应用").performClick();sheet("应用并重连");deliver(RECONNECT);
        waitFor(()->logs().contains("fixture 203.0.113.76 205 global")&&phase.startsWith("已连接"));
        assertEquals("",fault);assertFalse(transportChanged(a,new Profile(a)));
        assertEquals("205",effective(p).v[5]);assertEquals(2,logs().split("fixture ",-1).length-1);
    }
    @Test public void switchProfileAndStopDuringReconnect()throws Exception{
        start(22);
        Profile other=Profile.fresh(a);other.generate();other.name("工作室");
        other.v[0]="203.0.113.25";other.v[1]=p.v[1];other.v[5]="71";other.routeMode="white";other.save();
        Profile.publish(a,Arrays.asList(p.id,other.id),p.id);
        a.showProfiles();sheet("工作室");sheet("应用并重连");deliver(RECONNECT);
        waitFor(()->logs().contains("fixture 203.0.113.25 71 white")&&phase.startsWith("已连接"));
        assertEquals(other.id,Profile.selected(a));assertEquals(other.id,effective(p).id);
        call(RECONNECT);call(STOP);
        waitFor(()->!busy);assertEquals(2,logs().split("fixture ",-1).length-1);
        call(APPLY);call(RECONNECT);assertFalse(busy);
    }
    @Test public void interruptedCleanupPreventsReconnect()throws Exception{
        start(96);call(RECONNECT);waitFor(()->!busy);
        assertTrue(fault.contains("未确认旧连接"));assertEquals(1,logs().split("fixture ",-1).length-1);
    }
    @Test public void changesDuringStartupUseLatestChoice()throws Exception{
        start(22);
        call(RECONNECT);waitFor(()->!restarting);
        p.routeMode="global";p.mdns=true;p.save();call(APPLY);
        waitFor(()->!applying&&phase.startsWith("已连接"));
        assertEquals("global 0 1 0 0 0",effective(p).routingArgs());
        assertEquals("",applyError);assertEquals(2,logs().split("fixture ",-1).length-1);
    }
    @Test public void cleanupErrorPreventsOverlap()throws Exception{
        start(97);call(RECONNECT);waitFor(()->!busy);
        assertEquals("旧规则未清理",fault);assertEquals(1,logs().split("fixture ",-1).length-1);
    }
    @Test public void missingAckDoesNotClaimSuccess()throws Exception{
        start(98);select("全局模式");waitFor(()->logs().contains("command global"));
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(32));
        assertTrue(policyUnknown);assertFalse(applying);assertTrue(busy);
        assertEquals("home",effective(p).routeMode);assertTrue(view(a,"应用并重连").isShown());
        assertFalse(view(a,"重新应用").isShown());
        a.show(4);view(a,"分流配置，待确认");
        a.show(0);view(a,"分流状态待确认");
    }
    @Test public void healthyConnectionSupersedesPreviousProbeFailure()throws Exception{
        start(22);call(STOP);waitFor(()->!busy);
        p.saveBridge(true,true);
        view(a,"热点桥接").performClick();
        java.nio.file.Path probe=fixture("local-probe");
        try{
            java.nio.file.Files.write(probe,new org.json.JSONObject().put("Status","blocked")
                    .put("Reason","临时故障").toString().getBytes("UTF-8"));
            rootAp(true);waitFor(()->!LocalApService.session().pending);
            assertEquals("临时故障",LocalApService.session().bridgeError);
        }finally{java.nio.file.Files.deleteIfExists(probe);}
        startPhoneFromHome();
        assertFalse(view(a,"连接二维码").isEnabled());
        view(a,"重试桥接").performClick();
        waitFor(()->shadowOf(a.getApplication()).peekNextStartedService()!=null);
        deliver(RECONNECT);
        waitFor(()->!restarting&&hotspotReport.contains("root-test")&&!address.isEmpty()&&new Profile(a).localBridge);
        a.refresh();view(a,"192.168.123.66");
        assertTrue("confirmed bridge still has a disabled QR",view(a,"连接二维码").isEnabled());
    }
    @Test public void stoppedAutoStartMustNotArmPhoneProfile()throws Exception{
        start(22);view(a,"热点桥接").performClick();
        rootAp(true);awaitBridge();
        LocalApService.stop(a);deliver(RECONNECT);
        assertFalse("aborted request left the phone profile dependent on AP",new Profile(a).hotspot);
    }

    @Test public void userStopWinsOverDispatchedReconnection()throws Exception{
        start(22);view(a,"热点桥接").performClick();
        rootAp(true);awaitBridge();
        call(STOP);
        deliver(RECONNECT);
        assertFalse("late bridge command overrode STOP",restarting);
        waitFor(()->!busy);
    }
    @Test public void losingRadioWhileReplacingPhoneShouldKeepPhone()throws Exception{
        start(22);view(a,"热点桥接").performClick();
        Profile draft=new Profile(a);draft.v[0]="203.0.113.23";draft.save();
        rootAp(true);awaitBridge();deliver(RECONNECT);
        assertTrue(restarting);
        LocalApService.stop(a);
        waitFor(()->!busy||!restarting&&!address.isEmpty());
        assertTrue("phone lost after AP stopped: "+fault,busy&&!effective(p).hotspot);
        assertEquals("203.0.113.22",effective(p).v[0]);
        assertEquals("203.0.113.23",new Profile(a).v[0]);
    }
    @Test public void retryCannotReplaceOtherSharedPreference()throws Exception{
        start(22);call(STOP);waitFor(()->!busy);
        Profile other=Profile.fresh(a);other.generate();other.v[0]="203.0.113.25";other.v[1]=p.v[1];other.hotspot=true;other.save();
        Profile.publish(a,Arrays.asList(p.id,other.id),p.id);
        view(a,"热点桥接").performClick();
        java.nio.file.Path probe=fixture("local-probe");
        try{
            java.nio.file.Files.write(probe,new org.json.JSONObject().put("Status","blocked")
                    .put("Reason","接口尚未就绪").toString().getBytes("UTF-8"));
            rootAp(true);
            waitFor(()->!LocalApService.session().pending);
        }finally{java.nio.file.Files.deleteIfExists(probe);}
        Profile.publish(a,Arrays.asList(p.id,other.id),other.id);a.reloadProfile();
        LocalApService.session().bridge(a,other.id);
        waitFor(()->!LocalApService.session().pending);
        assertFalse("retry replaced shared mode",new Profile(a).localBridge);
    }
    @Test public void stoppingRadioCancelsRunningProbe()throws Exception{
        start(22);view(a,"热点桥接").performClick();
        java.nio.file.Path block=fixture("local-hang"),pid=fixture("local-pid");
        try{
            java.nio.file.Files.createFile(block);
            rootAp(true);waitFor(()->java.nio.file.Files.exists(pid)&&pid.toFile().length()>0);
            long process=Long.parseLong(java.nio.file.Files.readString(pid).trim());
            LocalApService.stop(a);
            for(int i=0;i<50&&java.lang.ProcessHandle.of(process).isPresent();i++)Thread.sleep(20);
            assertFalse("probe survived reservation",java.lang.ProcessHandle.of(process).isPresent());
            assertNull(shadowOf(a.getApplication()).peekNextStartedService());
        }finally{
            java.nio.file.Files.deleteIfExists(block);java.nio.file.Files.deleteIfExists(pid);
        }
    }
    @Test public void failedRetryCannotOverrideDisablingDedicatedBridge()throws Exception{
        connectDedicated(22);
        hotspotReport="{\"State\":\"expired\",\"Detail\":\"预约过期\"}";a.refresh();
        java.nio.file.Path probe=fixture("local-probe");
        try{
            java.nio.file.Files.write(probe,new org.json.JSONObject().put("Status","blocked")
                    .put("Reason","接口不可用").toString().getBytes("UTF-8"));
            view(a,"应用并重连").performClick();
            waitFor(()->!LocalApService.session().bridgeError.isEmpty());
        }finally{java.nio.file.Files.deleteIfExists(probe);}
        view(a,"启用热点桥接").performClick();sheet("稍后应用");
        assertFalse(new Profile(a).hotspot);
        assertNull("disable must not offer a retry that re-enables bridging",find(a.getWindow().getDecorView(),"重试桥接"));
        view(a,"应用并重连").performClick();sheet("应用并重连");deliver(RECONNECT);
        waitFor(()->!restarting&&!address.isEmpty());
        assertFalse(effective(p).hotspot);
    }
    @Test public void staleDedicatedBridgeIsNotCellularSharing()throws Exception{
        connectDedicated(22);LocalApService.stop(a);radio.destroy();radio=null;
        rootAp(false);LocalApService.session().started("WPA2","2234:77789");a.refresh();
        assertTrue(view(a,"连接二维码").isEnabled());
        assertFalse("stale dedicated bridge warns of system sharing",hasCellularWarning(a.getWindow().getDecorView()));
    }
    private boolean hasCellularWarning(View v){
        if(v instanceof android.widget.TextView&&((android.widget.TextView)v).getText().toString().contains("系统热点仍可能共享"))return true;
        if(v instanceof android.view.ViewGroup){
            android.view.ViewGroup group=(android.view.ViewGroup)v;
            for(int i=0;i<group.getChildCount();i++)if(hasCellularWarning(group.getChildAt(i)))return true;
        }
        return false;
    }
    @Test public void rejectedColdBridgeHonorsForegroundContract(){
        service=Robolectric.buildService(TunnelService.class).create();
        Context context=RuntimeEnvironment.getApplication();
        service.get().onStartCommand(new Intent(START).putExtra("apOwner","1234:56789")
                .putExtra("apProfile",Profile.selected(context)),0,++seq);
        assertFalse(busy);
        assertTrue(shadowOf(service.get()).isStoppedBySelf());
        assertEquals(81,shadowOf(service.get()).getLastForegroundNotificationId());
    }
    @Test public void cancelledColdRadioHonorsForegroundContract(){
        Context context=RuntimeEnvironment.getApplication();
        LocalApService.enqueue(context,new LocalApService.Config("Demo","12345678",1),true);
        Intent request=shadowOf(RuntimeEnvironment.getApplication()).getNextStartedService();
        LocalApService.stop(context);
        radio=Robolectric.buildService(LocalApService.class).create();
        radio.get().onStartCommand(request,0,1);
        assertNull(LocalApService.session());
        assertTrue(shadowOf(radio.get()).isStoppedBySelf());
        assertEquals(83,shadowOf(radio.get()).getLastForegroundNotificationId());
    }
    @Test public void taskSwipeDuringTakeoverKeepsReservation()throws Exception{
        start(22);view(a,"热点桥接").performClick();
        rootAp(true);awaitBridge();deliver(RECONNECT);
        radio.get().onTaskRemoved(null);
        assertFalse(LocalApService.ownerId().isEmpty());
        waitFor(()->!restarting&&hotspotReport.contains("root-test")&&new Profile(a).localBridge);
    }
    @Test public void explicitStopPreventsPhoneRecovery()throws Exception{
        start(22);view(a,"热点桥接").performClick();
        rootAp(true);awaitBridge();deliver(RECONNECT);
        LocalApService.stop(a);call(STOP);
        waitFor(()->!busy);
        assertFalse(restarting);assertFalse(new Profile(a).hotspot);
    }
    @Test public void refusedBridgeNeverPersists()throws Exception{
        start(91);view(a,"热点桥接").performClick();
        rootAp(true);awaitBridge();deliver(RECONNECT);
        waitFor(()->!restarting&&hotspotReport.contains("blocked"));
        assertFalse(new Profile(a).hotspot);
        assertFalse(view(a,"连接二维码").isEnabled());
        assertFalse(address.isEmpty());
    }
    @Test public void noQrBeforeDedicatedLeaseAndIsolation()throws Exception{
        start(22);view(a,"热点桥接").performClick();
        java.nio.file.Path hold=fixture("hold-lease");
        try{
            java.nio.file.Files.createFile(hold);
            rootAp(true);awaitBridge();deliver(RECONNECT);
            waitFor(()->!restarting&&phase.contains("正在获取 DHCP 地址"));
            a.refresh();
            assertTrue(address.isEmpty());
            assertFalse(new Profile(a).hotspot);
            assertFalse(transportChanged(a,new Profile(a)));
            assertFalse(view(a,"连接二维码").isEnabled());
        }finally{java.nio.file.Files.deleteIfExists(hold);}
        waitFor(()->new Profile(a).localBridge&&!address.isEmpty());
        assertTrue(view(a,"连接二维码").isEnabled());
    }
    @Test public void rejectedCleanupDoesNotRestorePhone()throws Exception{
        start(97);view(a,"热点桥接").performClick();
        rootAp(true);awaitBridge();deliver(RECONNECT);
        LocalApService.stop(a);
        waitFor(()->!busy);
        assertTrue(fault.contains("旧规则未清理"));
        assertFalse(new Profile(a).hotspot);
    }
    @Test public void stoppedColdCommandCannotConsumeNewRetry()throws Exception{
        start(22);call(STOP);waitFor(()->!busy);
        view(a,"热点桥接").performClick();
        rootAp(true);awaitBridge();
        Intent old=shadowOf(a.getApplication()).getNextStartedService();
        call(STOP);
        java.nio.file.Files.deleteIfExists(fixture("local-count"));
        view(a,"重试桥接").performClick();awaitBridge();
        service.get().onStartCommand(old,0,++seq);
        assertFalse(busy);
        assertTrue(LocalApService.session().pending);
        deliver(START);
        waitFor(()->new Profile(a).localBridge);
    }
    @Test public void expiredBeforeFirstReadyRetriesSameReservation()throws Exception{
        start(22);view(a,"热点桥接").performClick();
        java.nio.file.Path expired=fixture("expire-before-ready");
        try{
            java.nio.file.Files.createFile(expired);
            rootAp(true);awaitBridge();deliver(RECONNECT);
            waitFor(()->!restarting&&hotspotReport.contains("expired"));
            a.refresh();
            assertFalse(new Profile(a).hotspot);
            assertFalse(view(a,"连接二维码").isEnabled());
        }finally{java.nio.file.Files.deleteIfExists(expired);}
        String owner=LocalApService.ownerId();
        java.nio.file.Files.deleteIfExists(fixture("local-count"));
        view(a,"应用并重连").performClick();
        assertFalse(hasSheet("应用并重连"));
        awaitBridge();deliver(RECONNECT);
        waitFor(()->!restarting&&new Profile(a).localBridge&&hotspotReport.contains("root-test"));
        assertTrue(boundTo(owner));
    }
    @Test public void retryUsesRecreatedLocalReservationAfterFailedProbe()throws Exception{
        connectDedicated(22);LocalApService.stop(a);radio.destroy();radio=null;
        java.nio.file.Path second=fixture("second-owner"),probe=fixture("local-probe");
        try{
            java.nio.file.Files.createFile(second);
            rootAp(false);
            assertFalse(new Profile(a).hotspot);
            assertFalse(boundTo(LocalApService.ownerId()));
            java.nio.file.Files.write(probe,new org.json.JSONObject().put("Status","blocked")
                    .put("Reason","测试阻塞").toString().getBytes("UTF-8"));
            view(a,"启用热点桥接").performClick();
            waitFor(()->!LocalApService.session().bridgeError.isEmpty());
            java.nio.file.Files.delete(probe);
            java.nio.file.Files.delete(fixture("local-count"));
            view(a,"重试桥接").performClick();
            assertFalse(hasSheet("应用并重连"));
            awaitBridge();deliver(RECONNECT);
            waitFor(()->!restarting&&new Profile(a).localBridge&&hotspotReport.contains("root-test"));
            assertTrue(boundTo("2234:77789"));
        }finally{
            java.nio.file.Files.deleteIfExists(probe);
            java.nio.file.Files.deleteIfExists(second);
        }
    }
    private void startPhoneFromHome()throws Exception{
        a.getPreferences(0).edit().putBoolean("asked",true).commit();
        a.requestStart();
        Intent start=shadowOf(a.getApplication()).getNextStartedService();
        assertNotNull("phone connection must not wait for a hotspot",start);
        assertEquals(START,start.getAction());
        assertNull(start.getExtras());
        service.get().onStartCommand(start,0,++seq);
        waitFor(()->!address.isEmpty()&&phase.startsWith("已连接"));
        assertFalse(effective(p).hotspot);
        assertTrue(hotspotReport.isEmpty());
        assertFalse(transportChanged(a,new Profile(a)));
        assertNull(shadowOf(a.getApplication()).peekNextStartedService());
        a.refresh();
    }
    @Test public void rememberedDedicatedDoesNotRequireAnApOnColdStart()throws Exception{
        start(22);call(STOP);waitFor(()->!busy);
        assertTrue(p.saveBridge(true,true));a.reloadProfile();
        java.nio.file.Files.deleteIfExists(fixture("local-count"));
        startPhoneFromHome();
        assertNull(LocalApService.session());
        assertFalse(java.nio.file.Files.exists(fixture("local-count")));
        assertTrue(new Profile(a).localBridge);
        view(a,"热点桥接").performClick();
        assertFalse(((android.widget.Switch)view(a,"启用热点桥接")).isChecked());
        rootAp(true);
        waitFor(()->shadowOf(a.getApplication()).peekNextStartedService()!=null);
        deliver(RECONNECT);
        waitFor(()->!restarting&&hotspotReport.contains("root-test"));
        assertTrue(boundTo(LocalApService.ownerId()));
    }
    @Test public void coldStartIgnoresBlockedSharedHotspot()throws Exception{
        start(22);call(STOP);waitFor(()->!busy);
        p.saveBridge(true,false);a.reloadProfile();
        java.nio.file.Path blocker=fixture("probe");
        try{
            java.nio.file.Files.write(blocker,new org.json.JSONObject().put("Status","blocked").toString().getBytes("UTF-8"));
            startPhoneFromHome();
            assertNull(LocalApService.session());
            assertTrue(new Profile(a).sharedBridge());
        }finally{java.nio.file.Files.deleteIfExists(blocker);}
    }
    @Test public void localOnlyRadioStaysLocalWhenPhoneConnects()throws Exception{
        start(22);call(STOP);waitFor(()->!busy);
        rootAp(false);String owner=LocalApService.ownerId();
        startPhoneFromHome();
        assertEquals(owner,LocalApService.ownerId());
        assertFalse(boundTo(owner));
        assertFalse(java.nio.file.Files.exists(fixture("local-count")));
    }
    @Test public void switchingToOldDedicatedProfileDoesNotRequestRadio()throws Exception{
        start(22);
        Profile other=Profile.fresh(a);other.generate();other.name("旧专用配置");
        other.v[0]="203.0.113.25";other.v[1]=p.v[1];other.hotspot=other.localBridge=true;other.save();
        Profile.publish(a,Arrays.asList(p.id,other.id),p.id);
        a.showProfiles();sheet("旧专用配置");sheet("应用并重连");deliver(RECONNECT);
        waitFor(()->!restarting&&logs().contains("fixture 203.0.113.25")&&!address.isEmpty());
        assertFalse(effective(other).hotspot);
        assertNull(LocalApService.session());
        assertFalse(transportChanged(a,other));
    }
}
