package net.droidlan;

import android.app.AlertDialog;
import android.app.Notification;
import android.app.NotificationManager;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.Looper;
import android.view.View;
import android.widget.EditText;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Arrays;
import java.util.function.BooleanSupplier;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.android.controller.ServiceController;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowAlertDialog;
import org.robolectric.util.ReflectionHelpers;
import net.droidlan.ipc.PadMateProtocol;
import static net.droidlan.UiTestSupport.*;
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
    private final java.util.List<Path> signals=new java.util.ArrayList<>();

    @Before public void cellularDevice(){dataHardware(true);}
    private void signal(String name,String value)throws Exception{
        Path path=fixture(name);
        signals.add(path);
        Files.writeString(path,value);
    }
    private void hold(String event)throws Exception{signal("hold-"+event,"");}
    private void release(String event)throws Exception{Files.delete(fixture("hold-"+event));}

    private void waitFor(BooleanSupplier test)throws Exception{
        for(int i=0;i<300;i++){
            shadowOf(Looper.getMainLooper()).idle();
            if(test.getAsBoolean())return;
            Thread.sleep(20);
        }
        fail("timeout: "+phase+" "+fault+" "+logs());
    }
    private void call(String action){service.get().onStartCommand(new Intent(action),0,++seq);}
    private void deliver(String expected){
        Intent event=shadowOf(a.getApplication()).getNextStartedService();
        assertNotNull("not sent: "+expected,event);
        assertEquals(expected,event.getAction());
        service.get().onStartCommand(event,0,++seq);
    }
    private void prepare(int host)throws Exception{
        clear();
        Context ctx=RuntimeEnvironment.getApplication();
        p=new Profile(ctx);p.generate();
        p.v[0]="203.0.113."+host;
        byte[] key=new byte[32];key[0]=55;p.v[1]=Profile.b64(key);p.save();
        ui=Robolectric.buildActivity(MainActivity.class).setup();a=ui.get();
        a.getPreferences(0).edit().putBoolean("asked",true).commit();
        service=Robolectric.buildService(TunnelService.class).create();
    }
    private boolean connected(){
        return wgReady&&!changingLayer&&!restarting&&!address.isEmpty();
    }
    @Test public void endpointCacheOnlyAfterHandshakeAndPerHost()throws Exception{
        prepare(22);p.v[0]="home.example";p.save();
        String network=Profile.network(p,a);
        java.util.concurrent.atomic.AtomicInteger lookups=new java.util.concurrent.atomic.AtomicInteger();
        service.get().resolver=(name,net,stale,cancel)->{lookups.incrementAndGet();return "203.0.113.22";};
        hold("handshake");call(START);waitFor(()->logs().contains("fixture 203.0.113.22"));
        assertEquals("",p.cachedEndpoint(network));
        release("handshake");waitFor(this::connected);
        assertEquals("203.0.113.22",p.cachedEndpoint(network));
        call(STOP);waitFor(()->!busy);
        call(START);waitFor(this::connected);
        assertEquals(1,lookups.get());
        call(STOP);waitFor(()->!busy);
        p.v[0]="elsewhere.example";p.save();assertEquals("",p.cachedEndpoint(network));
        p.v[0]="home.example";p.save();assertEquals("",p.cachedEndpoint(network));
        p.rememberEndpoint(p.v[3]);assertEquals("",p.cachedEndpoint(network));
    }
    @Test public void staleEndpointRetriesOnceAfterClosedWithoutDisconnectingVpnAgain()throws Exception{
        prepare(22);p.v[0]="home.example";p.save();p.rememberEndpoint("203.0.113.42");
        signal("stale","");signal("vpn","DISCONNECTED\n");signal("vpn-calls","");
        Profile.index(a).edit().putBoolean(SystemLink.VPN,true).apply();
        java.util.concurrent.atomic.AtomicInteger lookups=new java.util.concurrent.atomic.AtomicInteger();
        service.get().resolver=(config,net,stale,cancel)->{
            lookups.incrementAndGet();
            return EndpointResolver.choose(Arrays.asList(java.net.InetAddress.getByName("10.10.0.2"),
                    java.net.InetAddress.getByName("203.0.113.42"),java.net.InetAddress.getByName("203.0.113.22")),config,net,stale);
        };
        call(START);waitFor(this::connected);
        assertEquals(1,lookups.get());assertEquals(1,Files.readAllLines(fixture("vpn-calls")).size());
        assertTrue(logs().contains("系统 VPN 已断开"));
        assertTrue(logs().contains("fixture 203.0.113.42"));
        assertEquals(2,logs().split("fixture ",-1).length-1);
        assertEquals("203.0.113.22",p.cachedEndpoint(Profile.network(p,a)));
        assertEquals("",fault);assertNull(lossNotice());
    }
    @Test public void unconfirmedShutdownNeverLaunchesDnsReplacement()throws Exception{
        prepare(22);p.v[0]="home.example";p.save();p.rememberEndpoint("203.0.113.42");
        signal("stale","");signal("unclean","");
        service.get().resolver=(name,net,stale,cancel)->"203.0.113.22";
        call(START);waitFor(()->!busy);
        assertEquals("",p.cachedEndpoint(Profile.network(p,a)));
        assertEquals(1,logs().split("fixture ",-1).length-1);
        assertTrue(Profile.index(a).getBoolean(CLEANUP_PENDING,false));
    }
    @Test public void staleEndpointDoesNotLoopWhenDnsStillReturnsSameIp()throws Exception{
        prepare(22);p.v[0]="home.example";p.save();p.rememberEndpoint("203.0.113.42");
        signal("stale","");
        service.get().resolver=(name,net,stale,cancel)->"203.0.113.42";
        call(START);waitFor(()->!busy);
        assertEquals(2,logs().split("fixture ",-1).length-1);
        assertEquals("",p.cachedEndpoint(Profile.network(p,a)));
    }
    @Test public void optInVpnHonorsProtectedVpnAndSkipsChecks()throws Exception{
        prepare(22);signal("vpn","PROTECTED\n");signal("vpn-calls","");
        a.show(3);tap(a,"连接时断开系统 VPN");
        assertTrue(Profile.index(a).getBoolean(SystemLink.VPN,false));
        call(CHECK);waitFor(()->!busy);
        assertEquals(0,Files.size(fixture("vpn-calls")));
        call(START);waitFor(()->!busy);
        assertTrue(fault.contains("始终开启"));assertFalse(logs().contains("fixture "));
        assertEquals(1,Files.readAllLines(fixture("vpn-calls")).size());
    }
    @Test public void phoneTileControlsTunnelAndStatusFollowsLease()throws Exception{
        prepare(22);signal("vpn-calls","");signal("icons","");
        assertEquals(LanTile.Action.CONNECT,LanTile.state(a,false).action);
        LanTile.toggle(a,false);deliver(START);waitFor(this::connected);
        waitFor(()->fixture("icons").toFile().length()>0);
        assertEquals("1",Files.readString(fixture("icons")).trim());
        assertEquals(0,Files.size(fixture("vpn-calls")));
        assertEquals(1,SystemLink.flags());
        assertEquals(LanTile.Action.STOP_ALL,LanTile.state(a,false).action);
        LanTile.toggle(a,false);deliver(STOP);waitFor(()->!busy);
        assertEquals(0,SystemLink.flags());
        call(WG_START);waitFor(TunnelService::wgOnly);
        assertEquals(LanTile.Action.UPGRADE,LanTile.state(a,false).action);
        LanTile.toggle(a,false);deliver(VX_START);waitFor(this::connected);
    }
    @Test public void combinedTileStopsOnlyRadioAndKeepsPhoneLease()throws Exception{
        prepare(22);rootAp(false);
        assertEquals(2,SystemLink.flags());assertEquals(LanTile.Action.BRIDGE,LanTile.state(a,true).action);
        assertEquals(R.drawable.ap_idle,shadowOf(a.getSystemService(NotificationManager.class))
                .getNotification(83).getSmallIcon().getResId());
        LanTile.toggle(a,true);
        waitFor(()->shadowOf(a.getApplication()).peekNextStartedService()!=null);
        deliver(START);waitFor(()->connected()&&HotspotPanel.ready(hotspotReport));
        assertEquals(3,SystemLink.flags());assertEquals(LanTile.Action.STOP_AP,LanTile.state(a,true).action);
        assertEquals(R.drawable.ap_idle,tunnelNotification().getSmallIcon().getResId());
        LeaseInfo before=lease;
        long started=since;
        LanTile.toggle(a,true);
        shadowOf(Looper.getMainLooper()).idle();
        assertNull(LocalApService.session());assertFalse(bridging());
        assertNull(shadowOf(a.getApplication()).peekNextStartedService());
        assertTrue(busy&&connected());assertSame(before,lease);
        assertEquals(before.address,address);assertEquals(started,since);
        assertEquals(R.drawable.tunnel_idle,tunnelNotification().getSmallIcon().getResId());
        assertEquals(1,SystemLink.flags());assertEquals(1,logs().split("fixture ",-1).length-1);
        assertEquals(LanTile.Action.STOP_ALL,LanTile.state(a,false).action);
        LanTile.toggle(a,false);deliver(STOP);waitFor(()->!busy);
        assertEquals(0,SystemLink.flags());
    }
    @Test public void combinedTileStopDuringDhcpRetryLetsPhoneRenew()throws Exception{
        hold("ap-loss");hold("ap-lease");
        connectDedicated(22);
        long started=since;
        release("ap-loss");waitFor(()->phase.contains("重新申请地址"));
        assertEquals(LanTile.Action.STOP_AP,LanTile.state(a,true).action);
        LanTile.toggle(a,true);
        assertNull(LocalApService.session());assertTrue(busy&&wgReady);
        assertNull(shadowOf(a.getApplication()).peekNextStartedService());
        release("ap-lease");waitFor(this::connected);
        assertEquals("192.168.123.211/24",address);
        assertFalse(bridging());assertEquals(started,since);assertEquals(1,SystemLink.flags());
        assertNull(lossNotice());
    }
    @Test public void quickStartSupportsCancellationAndOneTimeBridgeOverride()throws Exception{
        prepare(22);
        new LocalApSettings(new LocalApService.Config("Demo","12345678",1),false).save(LocalApSettings.prefs(a));
        LocalApService.loadAndStart(a.getApplicationContext(),true);
        assertEquals(LanTile.Action.STOP_AP,LanTile.state(a,true).action);
        LanTile.toggle(a,true);assertFalse(LocalApService.loading());
        LocalApService.loadAndStart(a.getApplicationContext(),true);
        waitFor(()->LocalApService.session()!=null);
        LocalApService.Session session=LocalApService.session();
        assertEquals("Demo",session.config.name);
        assertTrue(session.pending);assertFalse(LocalApSettings.load(LocalApSettings.prefs(a)).autoBridge);
        assertNotNull(shadowOf(a.getApplication()).getNextStartedService());
        assertNull(shadowOf(a.getApplication()).getNextStartedService());
        session.started("WPA2","1234:56789");session.result("桥接失败");
        assertEquals(LanTile.Action.STOP_AP,LanTile.state(a,true).action);
        LanTile.toggle(a,true);assertNull(LocalApService.session());
        LocalApService.loadAndStart(a.getApplicationContext(),false);
        waitFor(()->LocalApService.session()!=null);
        assertFalse(LocalApService.session().pending);
    }
    private void start(int host)throws Exception{
        prepare(host);
        call(START);
        if(host==94){waitFor(()->phase.contains("正在获取 DHCP 地址"));return;}
        waitFor(this::connected);
        a.show(3);
    }
    private void expectStart(boolean onlyWG)throws Exception{
        String dir="/data/app/net.droidlan/lib/arm64";
        service.get().getApplicationInfo().nativeLibraryDir=dir;
        p.v[2]="51900";p.v[3]="10.76.12.2";p.v[4]="10.76.12.1";
        p.v[5]="1072";p.v[6]="4790";p.v[7]="1320";
        p.wizard(a).edit().putString("saved11","28").commit();
        p.save();a.reloadProfile();
        String wg="10.76.12.2 10.76.12.1 "+p.v[0]+" 51900 "+p.v[1];
        String vx="1072 4790 1320 "+p.mac();
        signal("expect-start",dir+"\n"+(onlyWG?"start-wg":"start")+"\n"+wg
                +(onlyWG?"":" "+vx)+" 10.76.12.0/28\n");
        signal("expect-vx","VXLAN "+vx);
    }
    private void press(String label,String action){
        a.refresh();
        tap(a,label);
        deliver(action);
    }
    private void awaitFull()throws Exception{
        waitFor(this::connected);
        assertTrue(busy);assertFalse(wgOnly());assertEquals("",fault);
        assertEquals("192.168.123.210/24",address);assertEquals(address,lease.address);
        assertEquals("192.168.123.0/24",subnet);
        a.refresh();view(a,"192.168.123.254");view(a,"255.255.255.0");
        view(a,"已握手");view(a,"已分配");view(a,"已限制公网直连");
        view(a,"断开 WG");view(a,"断开 VXLAN");
    }
    private void awaitWG()throws Exception{
        waitFor(TunnelService::wgOnly);
        assertTrue(busy&&wgReady);assertFalse(changingLayer);
        assertSame(LeaseInfo.EMPTY,lease);assertEquals("",address);assertEquals("",subnet);
        a.refresh();view(a,"断开 WG");view(a,"WG 已连接");view(a,"当前网络直连");view(a,"已握手");
        assertTrue(view(a,"连接 VXLAN").isEnabled());
        assertNull(find(a.getWindow().getDecorView(),"192.168.123.254"));
    }
    @Test public void oneTapWaitsForHandshakeAndLeaseThenDisconnects()throws Exception{
        dataHardware(false);
        prepare(22);expectStart(false);
        assertNull(find(a.getWindow().getDecorView(),"热点桥接"));
        assertFalse(view(a,"连接 WG").isEnabled()==false);
        assertTrue(view(a,"完整隧道").isEnabled());
        hold("handshake");hold("lease");
        press("连接家庭网络",START);
        waitFor(()->phase.contains("正在建立 WireGuard"));
        assertFalse(wgReady);assertSame(LeaseInfo.EMPTY,lease);
        a.refresh();assertFalse(view(a,"完整隧道").isEnabled());
        call(VX_START);
        release("handshake");
        waitFor(()->wgReady&&phase.contains("正在获取 DHCP 地址"));
        assertTrue(changingLayer);assertFalse(wgOnly());
        assertTrue(address.isEmpty());assertSame(LeaseInfo.EMPTY,lease);
        a.refresh();view(a,"已握手");view(a,"请求中");
        assertFalse(view(a,"连接 VXLAN").isEnabled());
        release("lease");awaitFull();
        assertFalse(logs().contains("layer VXLAN"));
        assertFalse(logs().contains(p.secret()));
        view(a,"断开连接").performClick();sheet("断开连接");deliver(STOP);
        waitFor(()->!busy);a.refresh();
        assertFalse(wgReady||changingLayer);assertSame(LeaseInfo.EMPTY,lease);
        assertTrue(view(a,"连接 WG").isEnabled());assertTrue(view(a,"完整隧道").isEnabled());
        assertNull(tunnelNotification());
    }
    @Test public void separatePagesSaveAndRestoreNetworks()throws Exception{
        prepare(22);
        tap(a,"WireGuard");tap(a,"后台保持 WireGuard 在线");
        tap(a,"＋ 添加 IP 网段");
        View dialog=ShadowAlertDialog.getLatestAlertDialog().getWindow().getDecorView();
        EditText ip=(EditText)find(dialog,EditText.class);
        ip.setText("0.0.0.0/0");sheet("保存网段");assertTrue(hasSheet("保存网段"));
        ip.setText("10.60.0.0/16");sheet("保存网段");
        assertTrue(new Profile(a).keepWG);assertEquals("10.60.0.0/16",new Profile(a).wgRoutes);
        press("连接",WG_START);waitFor(TunnelService::wgOnly);
        assertTrue(logs().contains("wg ranges 10.60.0.0/16"));
        tap(a,"VXLAN + DHCP");press("连接",VX_START);waitFor(this::connected);
        a.refresh();view(a,"192.168.123.254");view(a,"DHCP 租约");
        tap(a,"WireGuard");tap(a,"＋ 添加 IP 网段");
        dialog=ShadowAlertDialog.getLatestAlertDialog().getWindow().getDecorView();
        ((EditText)find(dialog,EditText.class)).setText("172.16.1.3");sheet("保存网段");
        assertFalse(transportChanged(a,new Profile(a)));
        tap(a,"VXLAN + DHCP");press("断开",VX_STOP);waitFor(TunnelService::wgOnly);
        assertTrue(logs().contains("restored WG 10.60.0.0/16,172.16.1.3/32"));
        assertFalse(transportChanged(a,new Profile(a)));
        tap(a,"WireGuard");tap(a,"移除 172.16.1.3/32");sheet("移除");
        assertTrue(transportChanged(a,new Profile(a)));
        tap(a,"VXLAN + DHCP");press("连接",VX_START);waitFor(this::connected);
        tap(a,"WireGuard");tap(a,"移除 10.60.0.0/16");sheet("移除");
        call(VX_STOP);waitFor(TunnelService::wgOnly);
        assertTrue(logs().contains("restored WG -"));assertEquals("",effective(p).wgRoutes);
        call(STOP);waitFor(()->!busy);
    }
    private Notification lossNotice(){
        return shadowOf(a.getSystemService(NotificationManager.class)).getNotification(LOSS_ID);
    }
    @Test public void shortLeaseRecoveryKeepsTunnelAndClearsStaleAddress()throws Exception{
        hold("rebind");hold("rebound");start(22);
        long started=since;
        release("rebind");waitFor(()->phase.contains("重新申请地址"));
        assertTrue(busy&&wgReady&&changingLayer);
        assertFalse(wgOnly()||waiting);
        assertTrue(address.isEmpty());assertSame(LeaseInfo.EMPTY,lease);
        assertNull(lossNotice());
        release("rebound");waitFor(this::connected);
        assertEquals("192.168.123.211/24",address);
        assertEquals(started,since);assertNull(lossNotice());
        assertEquals(1,logs().split("fixture ",-1).length-1);
        call(STOP);waitFor(()->!busy);
    }
    @Test public void lostFullTunnelRetriesDespiteRepeatedCallbacks()throws Exception{
        hold("linkloss");start(22);
        assertFalse(p.resumeAway);
        HomeWatch watch=HomeWatch.get(a);watch.internet=true;
        release("linkloss");waitFor(()->waiting);
        assertNotNull(lossNotice());
        java.lang.reflect.Method publish=HomeWatch.class.getDeclaredMethod("publish",HomeNetwork.State.class);
        publish.setAccessible(true);
        for(int i=0;i<5;i++){
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(500));
            publish.invoke(watch,HomeNetwork.State.AWAY);
        }
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1));
        waitFor(this::connected);
        assertNull(lossNotice());
        assertEquals(2,logs().split("fixture ",-1).length-1);
        call(STOP);waitFor(()->!busy);assertNull(lossNotice());
    }
    @Test public void awayRecoverySurvivesFirstHandshakeTimeout()throws Exception{
        prepare(22);p.resumeAway=true;p.save();
        HomeWatch watch=HomeWatch.get(a);watch.state=HomeNetwork.State.HOME;watch.internet=true;
        call(START);assertTrue(waiting);
        hold("timeout");
        java.lang.reflect.Method publish=HomeWatch.class.getDeclaredMethod("publish",HomeNetwork.State.class);
        publish.setAccessible(true);publish.invoke(watch,HomeNetwork.State.AWAY);
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(2));
        waitFor(()->wgReady);
        release("timeout");waitFor(()->waiting);assertNotNull(lossNotice());
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(4));
        waitFor(this::connected);assertNull(lossNotice());
        call(STOP);waitFor(()->!busy);
    }
    @Test public void lostWGWithoutConfirmedCleanupAlertsButDoesNotRestart()throws Exception{
        prepare(22);p.saveWGOptions(true,"");hold("linkloss");signal("unconfirmed","");
        call(WG_START);waitFor(TunnelService::wgOnly);
        HomeWatch.get(a).internet=true;release("linkloss");waitFor(()->!busy);
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMinutes(2));
        assertNotNull(lossNotice());assertNull(tunnelNotification());
        assertTrue(Profile.index(a).getBoolean(CLEANUP_PENDING,false));
        assertEquals(1,logs().split("fixture ",-1).length-1);
    }
    @Test public void keepOnlineInterfaceLossWaitsForInternetAndCanBeCancelled()throws Exception{
        prepare(22);p.saveWGOptions(true,"");hold("linkloss");
        call(WG_START);waitFor(TunnelService::wgOnly);
        HomeWatch.get(a).internet=false;release("linkloss");waitFor(()->waiting);
        assertNotNull(lossNotice());assertTrue(recoveringWG);
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(15));
        call(STOP);assertNull(lossNotice());assertFalse(busy);
        assertEquals(1,logs().split("fixture ",-1).length-1);
    }
    @Test public void keepOnlineRetriesOnlyStandaloneAndHonoursStop()throws Exception{
        prepare(22);p.saveWGOptions(true,"");hold("timeout");
        call(WG_START);waitFor(TunnelService::wgOnly);
        HomeWatch.get(a).internet=true;release("timeout");waitFor(()->recoveringWG&&waiting);
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(4));
        waitFor(TunnelService::wgOnly);
        assertEquals(2,logs().split("fixture ",-1).length-1);
        call(STOP);waitFor(()->!busy);
        hold("timeout");call(WG_START);waitFor(TunnelService::wgOnly);
        release("timeout");waitFor(()->recoveringWG&&waiting);
        call(STOP);shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMinutes(2));
        assertFalse(busy||recoveringWG||wgReady);
        hold("timeout");call(START);waitFor(()->wgReady);
        release("timeout");waitFor(()->!busy);
        assertFalse(recoveringWG);
    }
    @Test public void manualLayersWaitForAcknowledgementsAndReuseWireGuard()throws Exception{
        prepare(22);expectStart(true);
        press("连接 WG",WG_START);awaitWG();
        assertFalse(logs().contains("正在获取 DHCP 地址"));
        assertFalse(p.prefs.contains("lastSubnet"));
        ui.recreate();a=ui.get();awaitWG();
        hold("lease");
        press("连接 VXLAN",VX_START);
        waitFor(()->phase.contains("正在获取 DHCP 地址"));
        assertTrue(changingLayer);assertTrue(wgReady);assertFalse(wgOnly());
        assertTrue(address.isEmpty());assertSame(LeaseInfo.EMPTY,lease);
        a.refresh();assertFalse(view(a,"断开 WG").isEnabled());assertFalse(view(a,"连接 VXLAN").isEnabled());
        call(VX_START);call(VX_STOP);
        release("lease");awaitFull();
        assertEquals(subnet,p.prefs.getString("lastSubnet",""));
        hold("downgrade");
        press("断开 VXLAN",VX_STOP);
        waitFor(()->logs().contains("layer WG"));
        assertTrue(changingLayer);assertFalse(wgOnly());assertFalse(address.isEmpty());
        a.refresh();assertFalse(view(a,"断开 VXLAN").isEnabled());
        call(VX_STOP);
        release("downgrade");awaitWG();
        assertEquals("",fault);assertEquals(0,since);
        assertEquals(1,logs().split("layer WG",-1).length-1);
        assertEquals(1,logs().split("layer VXLAN",-1).length-1);
        assertEquals(1,logs().split("fixture ",-1).length-1);
        assertFalse(logs().contains(p.secret()));
        view(a,"断开 WG").performClick();
        sheet("断开连接");
        deliver(STOP);waitFor(()->!busy);
        assertFalse(wgReady||changingLayer);assertNull(tunnelNotification());
    }
    @Test public void failedUpgradeKeepsWireGuardForRetry()throws Exception{
        prepare(22);expectStart(true);
        press("连接 WG",WG_START);awaitWG();
        signal("reject-vx","");
        press("连接 VXLAN",VX_START);
        waitFor(()->fault.contains("测试 DHCP 超时"));awaitWG();
        assertFalse(p.prefs.contains("lastSubnet"));
        Files.delete(fixture("reject-vx"));
        press("连接家庭网络",VX_START);awaitFull();
        assertEquals(2,logs().split("layer VXLAN",-1).length-1);
        assertEquals(1,logs().split("fixture ",-1).length-1);
    }
    @Test public void wireGuardDoesNotRequireVxlanAndUpgradeUsesSavedValues()throws Exception{
        prepare(22);expectStart(true);
        p.v[5]="";p.save();a.reloadProfile();
        assertTrue(p.validWG());assertFalse(p.valid());
        press("连接 WG",WG_START);
        waitFor(TunnelService::wgOnly);
        call(VX_START);assertFalse(changingLayer);assertTrue(wgOnly());
        p.v[5]="317";p.v[6]="4788";p.v[7]="1300";p.save();a.reloadProfile();
        signal("expect-vx","VXLAN 317 4788 1300 "+p.mac());
        press("连接 VXLAN",VX_START);awaitFull();
        assertEquals("317",effective(p).v[5]);
        assertEquals(1,logs().split("fixture ",-1).length-1);
    }
    @Test public void stopDuringUpgradeIgnoresLateLease()throws Exception{
        prepare(22);call(WG_START);awaitWG();
        hold("lease");call(VX_START);
        waitFor(()->phase.contains("正在获取 DHCP 地址"));
        call(STOP);release("lease");
        waitFor(()->!busy);
        assertFalse(wgReady||changingLayer);assertSame(LeaseInfo.EMPTY,lease);
        assertTrue(address.isEmpty());assertFalse(p.prefs.contains("lastSubnet"));
        assertNull(tunnelNotification());
    }
    @Test public void unacknowledgedDowngradeStopsTheSession()throws Exception{
        start(22);hold("downgrade");call(VX_STOP);
        waitFor(()->logs().contains("layer WG"));
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(61));
        assertTrue(logs().contains("切换隧道超时"));
        release("downgrade");waitFor(()->!busy);
        assertFalse(wgReady||changingLayer);assertSame(LeaseInfo.EMPTY,lease);
        assertTrue(address.isEmpty());assertNull(tunnelNotification());
    }
    @Test public void renewalReplacesLeaseDetailsWithoutRestarting()throws Exception{
        hold("renew");start(95);a.show(0);
        long connected=since;
        view(a,"192.168.123.254");view(a,"198.18.0.2\n192.168.123.20");
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(2));
        release("renew");waitFor(()->lease.gateway.equals("192.168.123.253"));
        a.refresh();view(a,"192.168.123.253");view(a,"未提供");
        assertNull(find(a.getWindow().getDecorView(),"198.18.0.2\n192.168.123.20"));
        assertEquals(connected,since);assertTrue(wgReady&&!wgOnly());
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
    @Test public void arrowsUseEachFreshDeltaEvenAtConstantSpeed(){
        TunnelRate meter=new TunnelRate();
        meter.sample(0,100,200);
        assertEquals(0,meter.activity());
        meter.sample(1000,5100,200);
        assertEquals(R.drawable.tunnel_down,TunnelRate.icon(meter.activity(),false));
        assertFalse(meter.sample(1200,5500,200));
        assertEquals(0,meter.activity());
        assertFalse(meter.sample(2000,10100,200));
        assertEquals(TunnelRate.DOWN,meter.activity());
        meter.sample(3000,10100,5200);
        assertEquals(R.drawable.tunnel_up,TunnelRate.icon(meter.activity(),false));
        meter.sample(4000,15100,10200);
        assertEquals(R.drawable.tunnel_connected,TunnelRate.icon(meter.activity(),false));
        meter.sample(5000,15100,10200);
        assertEquals(R.drawable.tunnel_idle,TunnelRate.icon(meter.activity(),false));
        meter.sample(6000,1,1);
        assertEquals(0,meter.activity());
    }
    private int arrows(long elapsed,long received,long sent){
        TunnelRate meter=new TunnelRate();
        meter.sample(0,0,0);
        meter.sample(elapsed,received,sent);
        return meter.activity();
    }
    @Test public void arrowsFilterBackgroundTrafficBeforeRoundingAndKeepRawRates(){
        assertEquals(0,arrows(1000,3999,3999));
        assertEquals(0,arrows(2000,7999,50));
        assertEquals(TunnelRate.DOWN,arrows(2000,8000,7999));
        assertEquals(TunnelRate.UP,arrows(1000,3999,4000));
        assertEquals(TunnelRate.DOWN|TunnelRate.UP,arrows(1500,6000,6000));
        TunnelRate meter=new TunnelRate();
        meter.sample(0,0,0);
        meter.sample(1000,3458,42);
        assertEquals(0,meter.activity());
        assertEquals(3458,meter.rxBps());assertEquals(42,meter.txBps());
        assertEquals("↓ 下载 3.5 KB/s    ↑ 上传 42 B/s",meter.text());
    }
    @Test public void arrowsSuppressReverseTrafficAtFourToOneInEitherDirection(){
        assertEquals(TunnelRate.DOWN,arrows(1000,43855,6360));
        assertEquals(TunnelRate.UP,arrows(1000,6360,43855));
        assertEquals(TunnelRate.DOWN,arrows(1000,16000,4000));
        assertEquals(TunnelRate.UP,arrows(1000,4000,16000));
        assertEquals(TunnelRate.DOWN|TunnelRate.UP,arrows(1000,15999,4000));
        assertEquals(TunnelRate.DOWN|TunnelRate.UP,arrows(1000,4000,15999));
    }
    private Notification tunnelNotification(){
        return shadowOf(a.getSystemService(NotificationManager.class)).getNotification(81);
    }
    @Test public void notificationTracksTransportEvenWithUiStopped()throws Exception{
        hold("stats");hold("idle");
        start(87);waitFor(()->rx==111&&logs().contains("first sample"));
        shadowOf(Looper.getMainLooper()).idle();
        Notification n=tunnelNotification();
        assertEquals(R.drawable.tunnel_idle,n.getSmallIcon().getResId());
        assertEquals("tunnel",n.getChannelId());
        assertTrue((n.flags&Notification.FLAG_ONGOING_EVENT)!=0);
        assertTrue((n.flags&Notification.FLAG_ONLY_ALERT_ONCE)!=0);
        assertEquals("断开",n.actions[0].title);
        assertTrue(n.extras.getString(Notification.EXTRA_BIG_TEXT).contains(address));
        ui.pause().stop();
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(2));
        release("stats");
        waitFor(()->rx==112&&tunnelNotification().extras.getString(Notification.EXTRA_TEXT).contains("MB/s"));
        n=tunnelNotification();
        assertEquals(R.drawable.tunnel_down,n.getSmallIcon().getResId());
        assertEquals("↓ 下载 2.0 MB/s    ↑ 上传 250 KB/s",n.extras.getString(Notification.EXTRA_TEXT));
        assertEquals(223,tx);
        assertFalse(logs().contains("MB/s"));
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1));
        assertEquals(R.drawable.tunnel_idle,tunnelNotification().getSmallIcon().getResId());
        release("idle");
        waitFor(()->tunnelNotification().extras.getString(Notification.EXTRA_TEXT).equals("↓ 下载 0 B/s    ↑ 上传 0 B/s"));
        call(STOP);waitFor(()->!busy);
        assertNull(tunnelNotification());
        ui.restart().start().resume();
        call(START);waitFor(()->rx==111&&tunnelNotification().extras.getString(Notification.EXTRA_TEXT).contains("测量"));
    }
    private boolean sawFrame(String frame){
        try{return ("\n"+Files.readString(fixture("icons"))).endsWith("\n"+frame+"\n");}
        catch(java.io.IOException e){return false;}
    }
    @Test public void hotspotReplacesTheLeaseIconInEveryTrafficFrame(){
        assertEquals(0,RootSystem.statusIcon(0));
        assertEquals(R.drawable.ap_idle,RootSystem.statusIcon(2));
        assertEquals(0,RootSystem.statusIcon(2|(TunnelRate.UP<<2))); // No lease, no pulse.
        int[] phone={R.drawable.tunnel_idle,R.drawable.tunnel_down,R.drawable.tunnel_up,R.drawable.tunnel_connected};
        int[] hotspot={R.drawable.ap_idle,R.drawable.ap_down,R.drawable.ap_up,R.drawable.ap_connected};
        for(int traffic=0;traffic<4;traffic++){
            assertEquals(phone[traffic],RootSystem.statusIcon(1|(traffic<<2)));
            assertEquals(hotspot[traffic],RootSystem.statusIcon(3|(traffic<<2)));
        }
    }
    @Test public void radioSwitchReusesTheCurrentPulseAndItsDeadline()throws Exception{
        signal("icons","");hold("down");hold("up");hold("screen");hold("both");
        start(86);waitFor(()->rx==111&&sawFrame("1"));
        // Keep Activity animations from advancing the simulated clock during the pulse.
        ui.pause().stop();
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1));
        release("down");waitFor(()->sawFrame("5"));
        assertEquals(R.drawable.tunnel_down,tunnelNotification().getSmallIcon().getResId());
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(200));
        rootAp(false);waitFor(()->sawFrame("7"));
        assertEquals(R.drawable.ap_down,tunnelNotification().getSmallIcon().getResId());
        assertEquals("断开",tunnelNotification().actions[0].title);
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(210));
        waitFor(()->sawFrame("3"));
        assertEquals(R.drawable.ap_idle,tunnelNotification().getSmallIcon().getResId());
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(590));
        release("up");waitFor(()->sawFrame("11"));
        assertEquals(R.drawable.ap_up,tunnelNotification().getSmallIcon().getResId());
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1));
        waitFor(()->sawFrame("3"));
        android.os.PowerManager power=a.getSystemService(android.os.PowerManager.class);
        shadowOf(power).setIsInteractive(false);
        release("screen");waitFor(()->rx==114&&rxRate==txRate&&rxRate>0);
        shadowOf(Looper.getMainLooper()).idle();
        assertEquals(R.drawable.ap_idle,tunnelNotification().getSmallIcon().getResId());
        shadowOf(power).setIsInteractive(true);
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1));
        release("both");waitFor(()->sawFrame("15"));
        assertEquals(R.drawable.ap_connected,tunnelNotification().getSmallIcon().getResId());
        LocalApService.stop(a);waitFor(()->sawFrame("13"));
        assertEquals(R.drawable.tunnel_connected,tunnelNotification().getSmallIcon().getResId());
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(410));
        waitFor(()->sawFrame("1"));
        assertEquals(R.drawable.tunnel_idle,tunnelNotification().getSmallIcon().getResId());
        call(STOP);waitFor(()->!busy);
        assertNull(LocalApService.refreshSpeedIcon);
        assertNull(tunnelNotification());
    }
    @Test public void trafficPulsesRootAndNotificationWithoutRevivingStoppedTunnel()throws Exception{
        signal("icons","");hold("down");hold("up");hold("screen");hold("both");
        start(86);waitFor(()->rx==111&&sawFrame("1"));
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1));
        release("down");waitFor(()->sawFrame("5"));
        assertEquals(R.drawable.tunnel_down,tunnelNotification().getSmallIcon().getResId());
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(410));
        waitFor(()->sawFrame("1"));
        assertEquals(R.drawable.tunnel_idle,tunnelNotification().getSmallIcon().getResId());
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(590));
        release("up");waitFor(()->sawFrame("9"));
        assertEquals(R.drawable.tunnel_up,tunnelNotification().getSmallIcon().getResId());
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1));
        waitFor(()->sawFrame("1"));
        android.os.PowerManager power=a.getSystemService(android.os.PowerManager.class);
        shadowOf(power).setIsInteractive(false);
        String beforeScreen=Files.readString(fixture("icons"));
        // Elapsed time includes work queued on the Android test clock.
        release("screen");waitFor(()->rx==114&&rxRate>0&&rxRate==txRate&&
                tunnelNotification().extras.getString(Notification.EXTRA_TEXT).contains(TunnelRate.formatBps(rxRate)));
        assertEquals(R.drawable.tunnel_idle,tunnelNotification().getSmallIcon().getResId());
        assertEquals(beforeScreen,Files.readString(fixture("icons")));
        shadowOf(power).setIsInteractive(true);
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1));
        release("both");waitFor(()->sawFrame("13"));
        assertEquals(R.drawable.tunnel_connected,tunnelNotification().getSmallIcon().getResId());
        call(STOP);waitFor(()->!busy);
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1));
        assertNull(tunnelNotification());assertEquals(0,SystemLink.flags());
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
        waitFor(()->waiting||!busy||connected()&&effective(p).id.equals(other.id));
        assertFalse("profile lost during cleanup",waiting);
        assertEquals(other.id,effective(p).id);
    }

    @Test public void cleanupConfirmationBeforeLease()throws Exception{
        start(94);
        assertTrue(address.isEmpty());
        call(STOP);waitFor(()->!busy);
        assertTrue(fault,fault.contains("未确认旧连接"));
        assertEquals(1,logs().split("fixture ",-1).length-1);
    }

    @After public void end()throws Exception{
        for(Path path:signals)Files.deleteIfExists(path);
        if(service!=null){
            if(busy){
                if(sharedIsolated){releaseIsolation(a);deliver(STOP);}
                else call(STOP);
                waitFor(()->!busy);
            }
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
    @Test public void x70PreflightBlocksWithoutDisconnectOrPermission()throws Exception{
        start(22);
        view(a,"热点桥接").performClick();
        Path file=fixture("probe");
        String before=address;
        try{
            org.json.JSONObject x70=new org.json.JSONObject().put("Status","blocked").put("Config","开启").put("Coordinator","开启")
                .put("Radio","当前没有 SoftAP").put("HAL","当前未启动").put("Reason","BPF 配置开启");
            Files.write(file,x70.toString().getBytes("UTF-8"));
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
            waitFor(()->connected()&&logs().contains("fixture 203.0.113.25"));
            assertEquals(other.id,Profile.selected(a));
            assertFalse(effective(other).hotspot);
            assertFalse(transportChanged(a,other));
            view(a,"热点桥接").performClick();
            view(a,"应用并重连").performClick();sheet("应用并重连");
            waitFor(()->hasSheet("暂不能桥接"));
            Files.write(file,new byte[0]);
            sheet("重新检查");waitFor(()->hasSheet("暂不能桥接"));
            assertFalse(hasSheet("当前未启动"));sheet("关闭");
            assertEquals(before,address);assertTrue(busy);assertFalse(restarting);
            assertNull(shadowOf(a.getApplication()).peekNextStartedService());
            assertTrue(new Profile(a).sharedBridge());
            assertFalse(logs().contains("BPF 配置开启"));
        }finally{Files.deleteIfExists(file);}
    }

    private Path fixture(String name){
        return Path.of(System.getenv("DROIDLAN_TEST_SSID_FILE")+"."+name);
    }
    private void rootAp(boolean auto)throws Exception{
        Files.deleteIfExists(fixture("local-count"));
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
        assertEquals(1,Files.readAllLines(fixture("local-count")).size());
        assertFalse(new Profile(a).localBridge);
        assertFalse(view(a,"连接二维码").isEnabled());
    }
    private String attachPadMate(String owner)throws Exception{
        String id=java.util.UUID.randomUUID().toString();
        PadMateService.setAllowed(a,true);
        shadowOf(a.getPackageManager()).setSystemFeature(android.content.pm.PackageManager.FEATURE_WIFI,true);
        int sdk=Build.VERSION.SDK_INT;
        try{
            ReflectionHelpers.setStaticField(Build.VERSION.class,"SDK_INT",37);
            PadMateProtocol.Result r=PadMateSession.handle(a,PadMateProtocol.REQUEST,id,0,PadMateProtocol.listener(()->{}));
            assertEquals(r.error,PadMateProtocol.PENDING,r.state);
        }finally{ReflectionHelpers.setStaticField(Build.VERSION.class,"SDK_INT",sdk);}
        assertNotNull(shadowOf(a.getApplication()).getNextStartedService());
        LocalApService.Session s=LocalApService.session();
        s.started("WPA2",owner);
        s.bridge(a,p.id);
        waitFor(()->shadowOf(a.getApplication()).peekNextStartedService()!=null);
        deliver(busy?RECONNECT:START);
        return id;
    }
    @Test public void cancelledPadMateColdStartReleasesHomeWaitAndAcceptsNextRequest()throws Exception{
        prepare(22);
        p.home=new HomeNetwork("Home","192.168.123.0/24");
        p.homeEnabled=p.resumeAway=true;p.save();
        HomeWatch watch=HomeWatch.get(a);watch.internet=true;
        for(boolean expire:new boolean[]{false,true}){
            watch.state=HomeNetwork.State.HOME;
            String id=attachPadMate("1234:56789");
            assertTrue(busy&&waiting);
            if(expire){
                shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(61));
                assertEquals(PadMateProtocol.FAILED,PadMateSession.handle(a,PadMateProtocol.STATUS,id,0,null).state);
            }else assertEquals(PadMateProtocol.IDLE,PadMateSession.handle(a,PadMateProtocol.STOP,id,0,null).state);
            assertNull(LocalApService.session());assertFalse(busy);assertFalse(waiting);
        }
    }
    @Test public void padMateColdStartAfterLaunchKeepsConnectedPhone()throws Exception{
        prepare(22);
        String id=attachPadMate("1234:56789");
        waitFor(()->connected()&&bridging()&&!LocalApService.session().granting);
        assertEquals(PadMateProtocol.IDLE,PadMateSession.handle(a,PadMateProtocol.STOP,id,0,null).state);
        assertTrue(connected());assertFalse(bridging());
    }
    @Test public void failedPadMateBeforeLeaseRestoresPhoneOnce()throws Exception{
        start(22);signal("bridge-fail","");
        String id=attachPadMate("1234:56789");
        waitFor(()->connected()&&logs().contains("恢复原手机隧道"));
        assertNull(LocalApService.session());assertFalse(effective(p).hotspot);
        assertEquals(PadMateProtocol.FAILED,PadMateSession.handle(a,PadMateProtocol.STATUS,id,0,null).state);
        assertNull(lossNotice());
    }
    @Test public void failedPadMateRestoresWgOnly()throws Exception{
        prepare(22);call(WG_START);awaitWG();
        signal("bridge-fail","");attachPadMate("1234:56789");
        waitFor(()->wgOnly()&&logs().contains("恢复原手机隧道"));
        assertFalse(effective(p).hotspot);assertNull(LocalApService.session());
    }
    @Test public void unusedWgRouteEditsDoNotAbortFullPhoneTakeover()throws Exception{
        start(22);
        assertTrue(p.saveWGOptions(false,"172.19.0.0/16"));
        assertFalse(transportChanged(a,new Profile(a)));
        attachPadMate("1234:56789");
        waitFor(()->connected()&&bridging()&&!LocalApService.session().granting);
        LocalApService.stop(a);
        assertTrue(connected());assertFalse(bridging());
        assertEquals("172.19.0.0/16",new Profile(a).wgRoutes);
    }
    @Test public void repeatedUnverifiedBridgeStopsReturnToWgDespiteVxlanEdits()throws Exception{
        prepare(91);call(WG_START);awaitWG();
        p.v[5]="317";p.v[6]="4788";p.v[7]="1300";p.save();
        assertFalse(transportChanged(a,new Profile(a)));
        for(String owner:new String[]{"1234:56789","2234:77789"}){
            if(owner.startsWith("2"))signal("second-owner","");
            String id=attachPadMate(owner);
            waitFor(()->connected()&&bridging()&&hotspotReport.contains("blocked"));
            assertEquals("317",effective(p).v[5]);
            assertEquals(PadMateProtocol.IDLE,PadMateSession.handle(a,PadMateProtocol.STOP,id,0,null).state);
            waitFor(TunnelService::wgOnly);
            assertNull(LocalApService.session());assertFalse(effective(p).hotspot);
            assertEquals("317",new Profile(a).v[5]);
        }
        assertEquals(2,logs().split("恢复原手机隧道",-1).length-1);
    }
    @Test public void timedOutUnverifiedBridgeRestoresWgOnly()throws Exception{
        prepare(91);call(WG_START);awaitWG();
        String id=attachPadMate("1234:56789");
        waitFor(()->connected()&&bridging()&&hotspotReport.contains("blocked"));
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(61));
        waitFor(TunnelService::wgOnly);
        assertEquals(PadMateProtocol.FAILED,PadMateSession.handle(a,PadMateProtocol.STATUS,id,0,null).state);
        assertNull(LocalApService.session());assertFalse(effective(p).hotspot);
    }
    @Test public void cancellingSecondPadMateDuringReconnectRestoresDetachedPhone()throws Exception{
        start(22);attachPadMate("1234:56789");
        waitFor(()->connected()&&bridging()&&!LocalApService.session().granting);
        LocalApService.stop(a);
        assertFalse(bridging());assertTrue(effective(p).hotspot);
        signal("second-owner","");
        attachPadMate("2234:77789");LocalApService.stop(a);
        waitFor(()->connected()&&logs().contains("恢复原手机隧道"));
        assertFalse(effective(p).hotspot);
    }
    @Test public void unconfirmedPadMateCleanupCannotRestartPhone()throws Exception{
        start(22);signal("bridge-fail","");signal("unclean","");
        attachPadMate("1234:56789");waitFor(()->!busy);
        assertFalse(logs().contains("恢复原手机隧道"));
        assertTrue(Profile.index(a).getBoolean(CLEANUP_PENDING,false));
    }
    @Test public void explicitTunnelStopCancelsPadMateRollback()throws Exception{
        start(22);signal("bridge-fail","");hold("bridge-fail");
        attachPadMate("1234:56789");waitFor(()->bridging()&&wgReady);
        call(STOP);release("bridge-fail");waitFor(()->!busy);
        assertFalse(logs().contains("恢复原手机隧道"));
    }
    @Test public void padMateLossAfterReadyReturnsFailureWithoutRollback()throws Exception{
        hold("loss");start(92);String id=attachPadMate("1234:56789");
        waitFor(()->connected()&&bridging()&&!LocalApService.session().granting);
        release("loss");waitFor(()->!busy);
        assertFalse(logs().contains("恢复原手机隧道"));
        assertEquals(PadMateProtocol.FAILED,PadMateSession.handle(a,PadMateProtocol.STATUS,id,0,null).state);
    }
    private void connectDedicated(int endpoint)throws Exception{
        start(endpoint);
        view(a,"热点桥接").performClick();
        rootAp(true);
        awaitBridge();
        assertFalse(effective(p).localBridge);
        deliver(RECONNECT);
        waitFor(()->connected()&&hotspotReport.contains("root-test")&&new Profile(a).localBridge);
        a.refresh();view(a,"192.168.123.66");
        assertTrue(view(a,"连接二维码").isEnabled());
        assertTrue(effective(p).localBridge);
        assertTrue(new Profile(a).localBridge);
        assertTrue(localSelected(new Profile(a)));
        assertFalse(logs().contains("1234:56789"));
    }
    @Test public void dedicatedLeaseLossKeepsReservationAndWaitsForNewRadioCheck()throws Exception{
        hold("ap-loss");hold("ap-lease");hold("ap-verified");
        connectDedicated(22);
        String owner=LocalApService.ownerId();
        long started=since;
        release("ap-loss");waitFor(()->phase.contains("重新申请地址"));
        assertTrue(busy&&wgReady&&changingLayer&&address.isEmpty());
        assertTrue(boundTo(owner));assertNull(lossNotice());
        a.refresh();assertFalse(view(a,"连接二维码").isEnabled());
        assertEquals("已暂停转发",HotspotPanel.summary());
        release("ap-lease");waitFor(this::connected);
        assertEquals("192.168.123.211/24",address);
        a.refresh();assertFalse(view(a,"连接二维码").isEnabled());
        release("ap-verified");waitFor(()->HotspotPanel.ready(hotspotReport));
        a.refresh();assertTrue(view(a,"连接二维码").isEnabled());
        assertEquals(started,since);assertEquals(owner,LocalApService.ownerId());
        assertNull(lossNotice());
    }
    @Test public void dedicatedAutoConnectsFromIdleAfterRotation()throws Exception{
        start(22);call(STOP);waitFor(()->!busy);
        view(a,"热点桥接").performClick();
        rootAp(true);
        ui.recreate();a=ui.get();
        awaitBridge();deliver(START);
        waitFor(()->hotspotReport.contains("root-test")&&connected()&&new Profile(a).localBridge);
        assertTrue(boundTo(LocalApService.ownerId()));
        assertNull(shadowOf(a.getApplication()).peekNextStartedService());
        assertTrue(((android.widget.Switch)view(a,"启用热点桥接")).isChecked());
    }
    @Test public void localOnlySkipsProbeAndCanEnableOnce()throws Exception{
        start(22);view(a,"热点桥接").performClick();
        p.saveBridge(true,true);
        rootAp(false);
        assertFalse(new Profile(a).hotspot);
        assertFalse(Files.exists(fixture("local-count")));
        assertNull(shadowOf(a.getApplication()).peekNextStartedService());
        assertTrue(view(a,"连接二维码").isEnabled());
        view(a,"启用热点桥接").performClick();
        awaitBridge();deliver(RECONNECT);
        waitFor(()->connected()&&hotspotReport.contains("root-test")&&new Profile(a).localBridge);
    }
    @Test public void rejectedAutoBridgeKeepsLeaseAndCanRetry()throws Exception{
        start(22);view(a,"热点桥接").performClick();
        String original=address;
        Path probe=fixture("local-probe");
        try{
            Files.write(probe,new org.json.JSONObject().put("Status","waiting")
                    .put("Reason","接口尚未就绪").toString().getBytes("UTF-8"));
            rootAp(true);
            waitFor(()->!LocalApService.session().pending);
            assertEquals("接口尚未就绪",LocalApService.session().bridgeError);
            assertFalse(view(a,"连接二维码").isEnabled());
            assertEquals(original,address);assertFalse(new Profile(a).hotspot);
            assertNull(shadowOf(a.getApplication()).peekNextStartedService());
        }finally{Files.deleteIfExists(probe);}
        Files.deleteIfExists(fixture("local-count"));
        view(a,"重试桥接").performClick();
        awaitBridge();deliver(RECONNECT);
        waitFor(()->connected()&&hotspotReport.contains("root-test")&&new Profile(a).localBridge);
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
        Profile updated=new Profile(a);
        assertTrue(effective(p).localBridge);
        LocalApService.stop(a);
        assertFalse(localSelected(updated));
        assertFalse(transportChanged(a,updated));
        assertEquals(lease,address);
        assertTrue(busy);
        a.service(RECONNECT);deliver(RECONNECT);
        waitFor(this::connected);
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
        view(a,"热点桥接").performClick();
        assertFalse(((android.widget.Switch)view(a,"启用热点桥接")).isChecked());
        assertFalse(view(a,"应用并重连").isShown());
    }
    @Test public void stoppedDedicatedApCanSwitchToOnlyWG()throws Exception{
        connectDedicated(22);
        LocalApService.stop(a);
        a.toggleVx();deliver(VX_STOP);
        waitFor(TunnelService::wgOnly);
        assertFalse(effective(p).hotspot);
        assertTrue(logs().contains("start-wg"));
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(61));
        assertTrue(busy&&wgOnly());assertNull(lossNotice());
        call(VX_START);waitFor(this::connected);
        assertFalse(bridging());assertNull(LocalApService.session());
    }
    @Test public void stoppedDedicatedApCanRecoverPhoneAlone()throws Exception{
        hold("detached-loss");connectDedicated(22);
        LocalApService.stop(a);
        HomeWatch.get(a).internet=true;
        release("detached-loss");waitFor(()->waiting);
        assertTrue(recoveringFull);
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(4));
        waitFor(this::connected);
        assertFalse(effective(p).hotspot);assertNull(LocalApService.session());
        assertNull(lossNotice());assertEquals("",fault);
    }
    @Test public void rejectedLayerChangeDoesNotKillFullTunnel()throws Exception{
        start(22);
        String leased=address;
        signal("reject-layer","");
        call(VX_STOP);waitFor(()->!changingLayer&&logs().contains("已保持当前连接"));
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(61));
        assertTrue(connected());assertEquals(leased,address);assertNull(lossNotice());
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
        waitFor(()->connected()&&hotspotReport.contains("root-test")&&new Profile(a).localBridge);
        assertTrue(boundTo(LocalApService.ownerId()));
        a.refresh();view(a,"192.168.123.66");
        view(a,"启用热点桥接").performClick();sheet("应用并重连");deliver(RECONNECT);
        waitFor(this::connected);
        assertNull(LocalApService.session());assertFalse(effective(p).hotspot);
    }
    @Test public void dedicatedLossReleasesOwnerBeforeUnquarantine()throws Exception{
        hold("loss");connectDedicated(92);
        release("loss");waitFor(()->!busy);
        assertNull(LocalApService.session());
        assertTrue(hotspotReport.isEmpty());
        assertTrue(fault.contains("租约失效"));
    }

    @Test public void hotspotLossNeedsExplicitRelease()throws Exception{
        hold("loss");start(92);
        view(a,"热点桥接").performClick();
        view(a,"启用热点桥接").performClick();sheet("允许并启用");waitFor(()->hasSheet("应用并重连"));
        sheet("应用并重连");waitFor(()->shadowOf(a.getApplication()).peekNextStartedService()!=null);deliver(RECONNECT);
        waitFor(()->connected()&&hotspotReport.contains("ap-test"));
        release("loss");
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
        view(a,"家庭网络识别");
        assertFalse(effective(p).hotspot);assertFalse(transportChanged(a,new Profile(a)));
        view(a,"热点桥接").performClick();
        view(a,"应用并重连").performClick();sheet("应用并重连");waitFor(()->shadowOf(a.getApplication()).peekNextStartedService()!=null);deliver(RECONNECT);
        waitFor(()->connected()&&hotspotReport.contains("ap-test"));
        a.refresh();view(a,"已桥接 · ap-test");view(a,"关联终端 · 2");view(a,"192.168.123.56");view(a,"IP 未确认");
        assertFalse(view(a,"应用并重连").isShown());
        view(a,"已转发   ↑ "+android.text.format.Formatter.formatShortFileSize(a,128)
                +"    ↓ "+android.text.format.Formatter.formatShortFileSize(a,256));
        assertFalse(logs().contains("02:77:02:00:00:01"));
        a.show(0);assertFalse(view(a,"断开 VXLAN").isEnabled());
        call(VX_STOP);assertTrue(connected());assertTrue(bridging());
        a.show(MainActivity.HOTSPOT);
        hotspotReport="{\"State\":\"blocked\",\"Detail\":\"BPF 未关闭\"}";
        a.refresh();view(a,"已拒绝桥接");
        assertNull(find(a.getWindow().getDecorView(),"192.168.123.56"));
        call(STOP);waitFor(()->!busy);assertTrue(hotspotReport.isEmpty());
        assertTrue(new Profile(a).hotspot);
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
        view(a,"配置").performClick();
        assertEquals("100",effective(p).v[5]);
        assertTrue(view(a,"应用并重连").isShown());
        view(a,"应用并重连").performClick();sheet("应用并重连");deliver(RECONNECT);
        waitFor(()->logs().contains("fixture 203.0.113.76 205 start")&&connected());
        assertEquals("",fault);assertFalse(transportChanged(a,new Profile(a)));
        assertEquals("205",effective(p).v[5]);assertEquals(2,logs().split("fixture ",-1).length-1);
    }
    @Test public void switchProfileAndStopDuringReconnect()throws Exception{
        start(22);
        Profile other=Profile.fresh(a);other.generate();other.name("工作室");
        other.v[0]="203.0.113.25";other.v[1]=p.v[1];other.v[5]="71";other.save();
        Profile.publish(a,Arrays.asList(p.id,other.id),p.id);
        a.showProfiles();sheet("工作室");sheet("应用并重连");deliver(RECONNECT);
        waitFor(()->logs().contains("fixture 203.0.113.25 71 start")&&connected());
        assertEquals(other.id,Profile.selected(a));assertEquals(other.id,effective(p).id);
        call(RECONNECT);call(STOP);
        waitFor(()->!busy);assertEquals(2,logs().split("fixture ",-1).length-1);
        call(VX_START);call(VX_STOP);call(RECONNECT);assertFalse(busy);
    }
    @Test public void interruptedCleanupPreventsReconnect()throws Exception{
        start(96);call(RECONNECT);waitFor(()->!busy);
        assertTrue(fault.contains("未确认旧连接"));assertEquals(1,logs().split("fixture ",-1).length-1);
    }
    @Test public void foregroundRepairsInterruptedSessionWithoutResolvingOrReconnecting()throws Exception{
        start(96);
        assertTrue(Profile.index(a).getBoolean(CLEANUP_PENDING,false));
        ui.recreate();a=ui.get();
        assertNull(shadowOf(a.getApplication()).peekNextStartedService());
        call(STOP);waitFor(()->!busy);
        assertTrue(Profile.index(a).getBoolean(CLEANUP_PENDING,false));
        p.v[0]="unresolvable.invalid";p.save();
        signal("repair","RECOVERED\nREPAIRED\nCLOSED\n");
        ui.recreate();a=ui.get();
        deliver(REPAIR);waitFor(()->!busy&&logs().contains("已清理中断会话的网络规则"));
        assertEquals("",fault);assertFalse(waiting||wgReady);
        assertFalse(Profile.index(a).getBoolean(CLEANUP_PENDING,true));
        assertEquals(1,logs().split("fixture ",-1).length-1);
        ui.recreate();a=ui.get();
        assertNull(shadowOf(a.getApplication()).peekNextStartedService());
    }
    @Test public void repairMustConfirmCleanupBeforeClearingPendingState()throws Exception{
        start(97);call(STOP);waitFor(()->!busy);
        assertTrue(Profile.index(a).getBoolean(CLEANUP_PENDING,false));
        signal("repair","RECOVERED\nREPAIRED\n");
        ui.recreate();a=ui.get();
        deliver(REPAIR);waitFor(()->!busy);
        assertTrue(fault,fault.contains("未确认残留"));
        assertTrue(checkResult.isEmpty());
        assertTrue(Profile.index(a).getBoolean(CLEANUP_PENDING,false));
        signal("repair","RECOVERED\nREPAIRED\nCLEANUP_ERROR 清理失败\nCLOSED\n");
        call(REPAIR);waitFor(()->!busy);
        assertEquals("清理失败",fault);assertTrue(checkResult.isEmpty());
        assertTrue(Profile.index(a).getBoolean(CLEANUP_PENDING,false));
        signal("repair","REPAIRED\nCLOSED\n");
        call(REPAIR);waitFor(()->!busy);
        assertEquals("",fault);assertFalse(Profile.index(a).getBoolean(CLEANUP_PENDING,true));
        assertFalse(logs().contains("已清理中断会话的网络规则"));
    }
    @Test public void cleanupErrorPreventsOverlap()throws Exception{
        start(97);call(RECONNECT);waitFor(()->!busy);
        assertEquals("旧隧道未清理",fault);assertEquals(1,logs().split("fixture ",-1).length-1);
    }
    @Test public void healthyConnectionSupersedesPreviousProbeFailure()throws Exception{
        start(22);call(STOP);waitFor(()->!busy);
        p.saveBridge(true,true);
        view(a,"热点桥接").performClick();
        Path probe=fixture("local-probe");
        try{
            Files.write(probe,new org.json.JSONObject().put("Status","blocked")
                    .put("Reason","临时故障").toString().getBytes("UTF-8"));
            rootAp(true);waitFor(()->!LocalApService.session().pending);
            assertEquals("临时故障",LocalApService.session().bridgeError);
        }finally{Files.deleteIfExists(probe);}
        startPhoneFromHome();
        view(a,"热点桥接").performClick();
        assertFalse(view(a,"连接二维码").isEnabled());
        view(a,"重试桥接").performClick();
        waitFor(()->shadowOf(a.getApplication()).peekNextStartedService()!=null);
        deliver(RECONNECT);
        waitFor(()->connected()&&hotspotReport.contains("root-test")&&new Profile(a).localBridge);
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
        waitFor(()->!busy||connected());
        assertTrue("phone lost after AP stopped: "+fault,busy&&!effective(p).hotspot);
        assertEquals("203.0.113.22",effective(p).v[0]);
        assertEquals("203.0.113.23",new Profile(a).v[0]);
    }
    @Test public void retryCannotReplaceOtherSharedPreference()throws Exception{
        start(22);call(STOP);waitFor(()->!busy);
        Profile other=Profile.fresh(a);other.generate();other.v[0]="203.0.113.25";other.v[1]=p.v[1];other.hotspot=true;other.save();
        Profile.publish(a,Arrays.asList(p.id,other.id),p.id);
        view(a,"热点桥接").performClick();
        Path probe=fixture("local-probe");
        try{
            Files.write(probe,new org.json.JSONObject().put("Status","blocked")
                    .put("Reason","接口尚未就绪").toString().getBytes("UTF-8"));
            rootAp(true);
            waitFor(()->!LocalApService.session().pending);
        }finally{Files.deleteIfExists(probe);}
        Profile.publish(a,Arrays.asList(p.id,other.id),other.id);a.reloadProfile();
        LocalApService.session().bridge(a,other.id);
        waitFor(()->!LocalApService.session().pending);
        assertFalse("retry replaced shared mode",new Profile(a).localBridge);
    }
    @Test public void stoppingRadioCancelsRunningProbe()throws Exception{
        start(22);view(a,"热点桥接").performClick();
        Path block=fixture("local-hang"),pid=fixture("local-pid");
        try{
            Files.createFile(block);
            rootAp(true);waitFor(()->Files.exists(pid)&&pid.toFile().length()>0);
            long process=Long.parseLong(Files.readString(pid).trim());
            LocalApService.stop(a);
            for(int i=0;i<50&&java.lang.ProcessHandle.of(process).isPresent();i++)Thread.sleep(20);
            assertFalse("probe survived reservation",java.lang.ProcessHandle.of(process).isPresent());
            assertNull(shadowOf(a.getApplication()).peekNextStartedService());
        }finally{
            Files.deleteIfExists(block);Files.deleteIfExists(pid);
        }
    }
    @Test public void failedRetryCannotOverrideDisablingDedicatedBridge()throws Exception{
        connectDedicated(22);
        hotspotReport="{\"State\":\"expired\",\"Detail\":\"预约过期\"}";a.refresh();
        Path probe=fixture("local-probe");
        try{
            Files.write(probe,new org.json.JSONObject().put("Status","blocked")
                    .put("Reason","接口不可用").toString().getBytes("UTF-8"));
            view(a,"应用并重连").performClick();
            waitFor(()->!LocalApService.session().bridgeError.isEmpty());
        }finally{Files.deleteIfExists(probe);}
        view(a,"启用热点桥接").performClick();sheet("稍后应用");
        assertFalse(new Profile(a).hotspot);
        assertNull("disable must not offer a retry that re-enables bridging",find(a.getWindow().getDecorView(),"重试桥接"));
        view(a,"应用并重连").performClick();sheet("应用并重连");deliver(RECONNECT);
        waitFor(this::connected);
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
        waitFor(()->connected()&&hotspotReport.contains("root-test")&&new Profile(a).localBridge);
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
        waitFor(()->connected()&&hotspotReport.contains("blocked"));
        assertFalse(new Profile(a).hotspot);
        assertFalse(view(a,"连接二维码").isEnabled());
        assertFalse(address.isEmpty());
    }
    @Test public void noQrBeforeDedicatedLeaseAndIsolation()throws Exception{
        start(22);view(a,"热点桥接").performClick();
        Path hold=fixture("hold-lease");
        try{
            Files.createFile(hold);
            rootAp(true);awaitBridge();deliver(RECONNECT);
            waitFor(()->!restarting&&changingLayer&&phase.contains("正在获取 DHCP 地址"));
            a.refresh();
            assertTrue(address.isEmpty());
            assertFalse(new Profile(a).hotspot);
            assertFalse(transportChanged(a,new Profile(a)));
            assertFalse(view(a,"连接二维码").isEnabled());
        }finally{Files.deleteIfExists(hold);}
        waitFor(()->new Profile(a).localBridge&&!address.isEmpty());
        assertTrue(view(a,"连接二维码").isEnabled());
    }
    @Test public void rejectedCleanupDoesNotRestorePhone()throws Exception{
        start(97);view(a,"热点桥接").performClick();
        rootAp(true);awaitBridge();deliver(RECONNECT);
        LocalApService.stop(a);
        waitFor(()->!busy);
        assertTrue(fault.contains("旧隧道未清理"));
        assertFalse(new Profile(a).hotspot);
    }
    @Test public void stoppedColdCommandCannotConsumeNewRetry()throws Exception{
        start(22);call(STOP);waitFor(()->!busy);
        view(a,"热点桥接").performClick();
        rootAp(true);awaitBridge();
        Intent old=shadowOf(a.getApplication()).getNextStartedService();
        call(STOP);
        Files.deleteIfExists(fixture("local-count"));
        view(a,"重试桥接").performClick();awaitBridge();
        service.get().onStartCommand(old,0,++seq);
        assertFalse(busy);
        assertTrue(LocalApService.session().pending);
        deliver(START);
        waitFor(()->new Profile(a).localBridge);
    }
    @Test public void expiredBeforeFirstReadyRetriesSameReservation()throws Exception{
        start(22);view(a,"热点桥接").performClick();
        Path expired=fixture("expire-before-ready");
        try{
            Files.createFile(expired);
            rootAp(true);awaitBridge();deliver(RECONNECT);
            waitFor(()->connected()&&hotspotReport.contains("expired"));
            a.refresh();
            assertFalse(new Profile(a).hotspot);
            assertFalse(view(a,"连接二维码").isEnabled());
        }finally{Files.deleteIfExists(expired);}
        String owner=LocalApService.ownerId();
        Files.deleteIfExists(fixture("local-count"));
        view(a,"应用并重连").performClick();
        assertFalse(hasSheet("应用并重连"));
        awaitBridge();deliver(RECONNECT);
        waitFor(()->connected()&&new Profile(a).localBridge&&hotspotReport.contains("root-test"));
        assertTrue(boundTo(owner));
    }
    @Test public void retryUsesRecreatedLocalReservationAfterFailedProbe()throws Exception{
        connectDedicated(22);LocalApService.stop(a);radio.destroy();radio=null;
        Path second=fixture("second-owner"),probe=fixture("local-probe");
        try{
            Files.createFile(second);
            rootAp(false);
            assertFalse(new Profile(a).hotspot);
            assertFalse(boundTo(LocalApService.ownerId()));
            Files.write(probe,new org.json.JSONObject().put("Status","blocked")
                    .put("Reason","测试阻塞").toString().getBytes("UTF-8"));
            view(a,"启用热点桥接").performClick();
            waitFor(()->!LocalApService.session().bridgeError.isEmpty());
            Files.delete(probe);
            Files.delete(fixture("local-count"));
            view(a,"重试桥接").performClick();
            assertFalse(hasSheet("应用并重连"));
            awaitBridge();deliver(RECONNECT);
            waitFor(()->connected()&&new Profile(a).localBridge&&hotspotReport.contains("root-test"));
            assertTrue(boundTo("2234:77789"));
        }finally{
            Files.deleteIfExists(probe);
            Files.deleteIfExists(second);
        }
    }
    private void startPhoneFromHome()throws Exception{
        a.show(0);view(a,"连接家庭网络").performClick();
        Intent start=shadowOf(a.getApplication()).getNextStartedService();
        assertNotNull("phone connection must not wait for a hotspot",start);
        assertEquals(START,start.getAction());
        assertNull(start.getExtras());
        service.get().onStartCommand(start,0,++seq);
        waitFor(this::connected);
        assertFalse(effective(p).hotspot);
        assertTrue(hotspotReport.isEmpty());
        assertFalse(transportChanged(a,new Profile(a)));
        assertNull(shadowOf(a.getApplication()).peekNextStartedService());
        a.refresh();
    }
    @Test public void rememberedDedicatedDoesNotRequireAnApOnColdStart()throws Exception{
        start(22);call(STOP);waitFor(()->!busy);
        assertTrue(p.saveBridge(true,true));a.reloadProfile();
        Files.deleteIfExists(fixture("local-count"));
        startPhoneFromHome();
        assertNull(LocalApService.session());
        assertFalse(Files.exists(fixture("local-count")));
        assertTrue(new Profile(a).localBridge);
        view(a,"热点桥接").performClick();
        assertFalse(((android.widget.Switch)view(a,"启用热点桥接")).isChecked());
        rootAp(true);
        waitFor(()->shadowOf(a.getApplication()).peekNextStartedService()!=null);
        deliver(RECONNECT);
        waitFor(()->connected()&&hotspotReport.contains("root-test"));
        assertTrue(boundTo(LocalApService.ownerId()));
    }
    @Test public void coldStartIgnoresBlockedSharedHotspot()throws Exception{
        start(22);call(STOP);waitFor(()->!busy);
        p.saveBridge(true,false);a.reloadProfile();
        Path blocker=fixture("probe");
        try{
            Files.write(blocker,new org.json.JSONObject().put("Status","blocked").toString().getBytes("UTF-8"));
            startPhoneFromHome();
            assertNull(LocalApService.session());
            assertTrue(new Profile(a).sharedBridge());
        }finally{Files.deleteIfExists(blocker);}
    }
    @Test public void localOnlyRadioStaysLocalWhenPhoneConnects()throws Exception{
        start(22);call(STOP);waitFor(()->!busy);
        rootAp(false);String owner=LocalApService.ownerId();
        startPhoneFromHome();
        assertEquals(owner,LocalApService.ownerId());
        assertFalse(boundTo(owner));
        assertFalse(Files.exists(fixture("local-count")));
    }
    @Test public void switchingToOldDedicatedProfileDoesNotRequestRadio()throws Exception{
        start(22);
        Profile other=Profile.fresh(a);other.generate();other.name("旧专用配置");
        other.v[0]="203.0.113.25";other.v[1]=p.v[1];other.hotspot=other.localBridge=true;other.save();
        Profile.publish(a,Arrays.asList(p.id,other.id),p.id);
        a.showProfiles();sheet("旧专用配置");sheet("应用并重连");deliver(RECONNECT);
        waitFor(()->connected()&&logs().contains("fixture 203.0.113.25"));
        assertFalse(effective(other).hotspot);
        assertNull(LocalApService.session());
        assertFalse(transportChanged(a,other));
    }
    private boolean hasText(View v,String text){
        if(v instanceof android.widget.TextView&&((android.widget.TextView)v).getText().toString().contains(text))return true;
        if(v instanceof android.view.ViewGroup){
            android.view.ViewGroup group=(android.view.ViewGroup)v;
            for(int i=0;i<group.getChildCount();i++)if(hasText(group.getChildAt(i),text))return true;
        }
        return false;
    }
    @Test public void dedicatedExpiredSurvivesDhcpRetryAndKeepsReconnect()throws Exception{
        hold("ap-terminal");hold("ap-loss");hold("ap-lease");
        signal("ap-terminal","HOTSPOT {\"State\":\"expired\",\"Detail\":\"专用热点接口已变化或无法核实，请重新连接\"}\n");
        connectDedicated(22);
        String owner=LocalApService.ownerId();
        long started=since;
        release("ap-terminal");
        waitFor(()->hotspotReport.contains("\"expired\""));
        a.refresh();
        assertFalse(view(a,"连接二维码").isEnabled());
        assertTrue(view(a,"应用并重连").isShown());
        release("ap-loss");
        waitFor(()->phase.contains("重新申请地址"));
        assertTrue(busy&&wgReady&&changingLayer&&address.isEmpty());
        assertTrue(boundTo(owner));assertNull(lossNotice());
        assertTrue(hotspotReport.contains("\"expired\""));
        assertFalse(HotspotPanel.ready(hotspotReport));
        a.refresh();assertFalse(view(a,"连接二维码").isEnabled());
        release("ap-lease");
        waitFor(this::connected);
        assertEquals("192.168.123.211/24",address);
        assertEquals(started,since);assertEquals(owner,LocalApService.ownerId());
        assertTrue(boundTo(owner));assertNull(lossNotice());
        assertTrue(hotspotReport.contains("\"expired\""));
        assertFalse(hotspotReport.contains("\"paused\""));
        assertEquals("热点已变更 · 需要重连",HotspotPanel.summary());
        a.refresh();
        view(a,"热点已变更 · 需要重连");
        assertFalse(view(a,"连接二维码").isEnabled());
        assertNull(find(a.getWindow().getDecorView(),"192.168.123.66"));
        assertTrue(view(a,"应用并重连").isShown());
        Files.delete(fixture("ap-terminal"));
        Files.deleteIfExists(fixture("local-count"));
        view(a,"应用并重连").performClick();
        waitFor(()->shadowOf(a.getApplication()).peekNextStartedService()!=null);
        deliver(RECONNECT);
        waitFor(()->connected()&&hotspotReport.contains("root-test")&&new Profile(a).localBridge);
        assertTrue(boundTo(owner));
        a.refresh();assertTrue(view(a,"连接二维码").isEnabled());
    }
    @Test public void dedicatedIsolatedSurvivesDhcpRetry()throws Exception{
        hold("ap-terminal");hold("ap-loss");hold("ap-lease");
        signal("ap-terminal","HOTSPOT {\"State\":\"isolated\",\"Detail\":\"无法完整撤销热点隔离，请断开隧道后检查接口\"}\n");
        connectDedicated(22);
        String owner=LocalApService.ownerId();
        long started=since;
        release("ap-terminal");
        waitFor(()->hotspotReport.contains("\"isolated\""));
        a.refresh();
        view(a,"专用热点 · 已停止桥接");
        assertFalse(view(a,"连接二维码").isEnabled());
        release("ap-loss");
        waitFor(()->phase.contains("重新申请地址"));
        assertTrue(busy&&wgReady&&changingLayer&&address.isEmpty());
        assertTrue(boundTo(owner));assertNull(lossNotice());
        assertTrue(hotspotReport.contains("\"isolated\""));
        assertFalse(HotspotPanel.ready(hotspotReport));
        a.refresh();assertFalse(view(a,"连接二维码").isEnabled());
        release("ap-lease");
        waitFor(this::connected);
        assertEquals("192.168.123.211/24",address);
        assertEquals(started,since);assertEquals(owner,LocalApService.ownerId());
        assertTrue(boundTo(owner));assertNull(lossNotice());
        assertTrue(hotspotReport.contains("\"isolated\""));
        assertTrue(hotspotReport.contains("无法完整撤销热点隔离"));
        assertFalse(hotspotReport.contains("\"paused\""));
        assertEquals("已停止桥接",HotspotPanel.summary());
        a.refresh();
        view(a,"专用热点 · 已停止桥接");
        assertTrue(hasText(a.getWindow().getDecorView(),"无法完整撤销热点隔离"));
        assertFalse(view(a,"连接二维码").isEnabled());
        assertNull(find(a.getWindow().getDecorView(),"192.168.123.66"));
        assertFalse(view(a,"应用并重连").isShown());
    }
    @Test public void preSessionNoSessionClearsFreshPendingFlag()throws Exception{
        prepare(22);
        assertFalse(Profile.index(a).getBoolean(CLEANUP_PENDING,false));
        signal("pre-session","NO_SESSION\nERROR 未找到带 udhcpc 的 BusyBox\n");
        call(START);waitFor(()->!busy);
        assertTrue(fault,fault.contains("BusyBox"));
        assertFalse(Profile.index(a).getBoolean(CLEANUP_PENDING,true));
        ui.recreate();a=ui.get();
        assertNull(shadowOf(a.getApplication()).peekNextStartedService());
    }
    @Test public void preSessionNoSessionKeepsExistingPendingFlag()throws Exception{
        start(96);call(STOP);waitFor(()->!busy);
        assertTrue(Profile.index(a).getBoolean(CLEANUP_PENDING,false));
        signal("pre-session","NO_SESSION\nERROR 接口 dlwg0 已占用\n");
        call(START);waitFor(()->!busy);
        assertTrue(fault,fault.contains("dlwg0"));
        assertTrue(Profile.index(a).getBoolean(CLEANUP_PENDING,false));
        Files.delete(fixture("pre-session"));
        signal("repair","REPAIRED\nCLOSED\n");
        ui.recreate();a=ui.get();
        deliver(REPAIR);waitFor(()->!busy);
        assertFalse(Profile.index(a).getBoolean(CLEANUP_PENDING,true));
    }
    @Test public void unexpectedPreSessionExitKeepsPendingAndAutoRepairsOnce()throws Exception{
        prepare(22);
        assertFalse(Profile.index(a).getBoolean(CLEANUP_PENDING,false));
        signal("pre-session","");
        call(START);waitFor(()->!busy);
        assertTrue(Profile.index(a).getBoolean(CLEANUP_PENDING,false));
        Files.delete(fixture("pre-session"));
        signal("repair","ERROR 未取得 Root\n");
        ui.recreate();a=ui.get();
        deliver(REPAIR);waitFor(()->!busy);
        assertTrue(Profile.index(a).getBoolean(CLEANUP_PENDING,false));
        ui.recreate();a=ui.get();
        assertNull(shadowOf(a.getApplication()).peekNextStartedService());
        ui.pause().stop();ui.restart().start().resume();
        assertNull(shadowOf(a.getApplication()).peekNextStartedService());
        assertTrue(Profile.index(a).getBoolean(CLEANUP_PENDING,false));
        signal("repair","REPAIRED\nCLOSED\n");
        a.show(3);
        view(a,"环境检测").performClick();
        deliver(CHECK);
        waitFor(()->!busy&&hasSheet("清理隧道残留"));
        sheet("清理隧道残留");
        deliver(REPAIR);
        waitFor(()->!busy);
        assertEquals("",fault);
        assertFalse(Profile.index(a).getBoolean(CLEANUP_PENDING,true));
    }
    @Test public void sharedHotspotQuarantineIgnoresNetworkChangesReconnectAndProfileSwitch()throws Exception{
        hold("loss");start(92);
        Profile saved=new Profile(a);
        saved.home=new HomeNetwork("Home","192.168.123.0/24");
        saved.homeEnabled=saved.resumeAway=true;saved.save();
        Profile other=Profile.fresh(a);other.generate();other.name("工作室");
        other.v[0]="203.0.113.25";other.v[1]=p.v[1];other.save();
        Profile.publish(a,Arrays.asList(p.id,other.id),p.id);
        a.reloadProfile();
        view(a,"热点桥接").performClick();
        view(a,"启用热点桥接").performClick();sheet("允许并启用");waitFor(()->hasSheet("应用并重连"));
        sheet("应用并重连");waitFor(()->shadowOf(a.getApplication()).peekNextStartedService()!=null);deliver(RECONNECT);
        waitFor(()->connected()&&hotspotReport.contains("ap-test"));
        int starts=logs().split("fixture ",-1).length-1;
        release("loss");
        waitFor(()->sharedIsolated&&phase.startsWith("热点已隔离")&&address.isEmpty()&&hotspotReport.contains("isolated"));
        shadowOf(Looper.getMainLooper()).idle();
        assertEquals("查看隔离",tunnelNotification().actions[0].title);

        java.lang.reflect.Method publish=HomeWatch.class.getDeclaredMethod("publish",HomeNetwork.State.class);
        publish.setAccessible(true);
        HomeWatch watch=HomeWatch.get(a);
        for(HomeNetwork.State event:new HomeNetwork.State[]{
                HomeNetwork.State.CONFLICT,HomeNetwork.State.UNKNOWN,HomeNetwork.State.HOME}){
            publish.invoke(watch,event);
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(300));
            Thread.sleep(100);shadowOf(Looper.getMainLooper()).idle();
            assertTrue(busy&&!waiting&&!restarting);
            assertTrue(phase.startsWith("热点已隔离")&&hotspotReport.contains("isolated")&&address.isEmpty());
        }
        Profile updated=new Profile(a);updated.resumeAway=false;updated.save();
        publish.invoke(watch,HomeNetwork.State.HOME);
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(300));
        Thread.sleep(100);shadowOf(Looper.getMainLooper()).idle();
        assertTrue(busy&&!waiting&&!restarting);
        assertTrue(phase.startsWith("热点已隔离")&&hotspotReport.contains("isolated")&&address.isEmpty());

        publish.invoke(watch,HomeNetwork.State.AWAY);
        call(STOP); // A stale notification or cancel action cannot release quarantine.
        call(RECONNECT);
        service.get().onStartCommand(new Intent(RECONNECT).putExtra("sharedProfile",p.id),0,++seq);
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(300));
        Thread.sleep(100);shadowOf(Looper.getMainLooper()).idle();
        assertTrue(busy&&!restarting);
        assertTrue(phase.startsWith("热点已隔离")&&hotspotReport.contains("isolated")&&address.isEmpty());
        assertEquals(starts,logs().split("fixture ",-1).length-1);

        a.showProfiles();
        sheet("工作室");
        assertFalse("profile switch confirmation opened during quarantine",hasSheet("应用并重连"));
        assertEquals(p.id,Profile.selected(a));
        assertNull(shadowOf(a.getApplication()).peekNextStartedService());
        assertTrue(sharedIsolated&&busy&&!restarting&&phase.startsWith("热点已隔离")&&hotspotReport.contains("isolated"));

        a.refresh();
        view(a,"结束隔离").performClick();sheet("继续隔离");
        assertTrue(sharedIsolated&&busy&&phase.startsWith("热点已隔离"));
        view(a,"结束隔离").performClick();sheet("结束隔离");
        deliver(STOP);
        waitFor(()->!busy);
        assertFalse(sharedIsolated);
        assertTrue(hotspotReport.isEmpty());
        assertEquals(starts,logs().split("fixture ",-1).length-1);
    }
    private boolean hasVisibleText(View v,String text){
        if(!v.isShown())return false;
        if(v instanceof android.widget.TextView&&((android.widget.TextView)v).getText().toString().contains(text))return true;
        if(v instanceof android.view.ViewGroup){
            android.view.ViewGroup group=(android.view.ViewGroup)v;
            for(int i=0;i<group.getChildCount();i++)if(hasVisibleText(group.getChildAt(i),text))return true;
        }
        return false;
    }
    @Test public void dashboardShowsHotspotClientsRefreshesIpAndStopsApOnly()throws Exception{
        connectDedicated(22);
        String leaseAddress=address;
        a.show(0);
        shadowOf(Looper.getMainLooper()).idle();
        assertTrue(hasVisibleText(a.getWindow().getDecorView(),"热点终端"));
        assertTrue(hasVisibleText(a.getWindow().getDecorView(),"192.168.123.66"));
        assertTrue(view(a,"停止桥接热点").isShown());
        assertNull(find(a.getWindow().getDecorView(),"启动桥接热点"));

        // Same client count with an updated IP must re-render the dashboard client list.
        hotspotReport="{\"State\":\"active\",\"Guard\":4711,\"Detail\":\"root-test\","
                +"\"Clients\":[{\"MAC\":\"02:77:02:00:00:03\",\"IP\":\"192.168.123.88\",\"Up\":512,\"Down\":1024}]}";
        a.refresh();
        assertTrue(hasVisibleText(a.getWindow().getDecorView(),"热点终端"));
        assertTrue(hasVisibleText(a.getWindow().getDecorView(),"192.168.123.88"));
        assertFalse("stale client IP remained after refresh",hasText(a.getWindow().getDecorView(),"192.168.123.66"));

        View stopBtn=view(a,"停止桥接热点");
        while(!stopBtn.isClickable()&&stopBtn.getParent() instanceof View)stopBtn=(View)stopBtn.getParent();
        assertTrue(stopBtn.isClickable()&&stopBtn.isEnabled());
        assertTrue(stopBtn.performClick());
        shadowOf(Looper.getMainLooper()).idle();
        AlertDialog confirm=ShadowAlertDialog.getLatestAlertDialog();
        assertTrue("stopping bridged hotspot from dashboard must not ask for confirmation",
                confirm==null||!confirm.isShowing());
        assertNull(LocalApService.session());
        assertFalse(bridging());
        assertTrue(connected());
        assertEquals(leaseAddress,address);
        assertEquals(leaseAddress,lease.address);
        assertNull(shadowOf(a.getApplication()).peekNextStartedService());

        a.refresh();
        assertFalse("hotspot client section remained after stopping AP",
                hasText(a.getWindow().getDecorView(),"热点终端"));
        assertFalse("stale client IP remained after stopping AP",
                hasText(a.getWindow().getDecorView(),"192.168.123.88"));
        assertFalse(hasText(a.getWindow().getDecorView(),"192.168.123.66"));
        assertNull(find(a.getWindow().getDecorView(),"停止桥接热点"));
        assertEquals(LanTile.Action.DISABLED,LanTile.state(a,true).action);
        View startBtn=view(a,"启动桥接热点");
        assertTrue(startBtn.isShown());
        while(!startBtn.isClickable()&&startBtn.getParent() instanceof View)startBtn=(View)startBtn.getParent();
        assertFalse("API 35 must not allow starting a new dedicated AP",startBtn.isEnabled());
        call(STOP);waitFor(()->!busy);
    }
}
