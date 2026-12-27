package net.droidlan;

import android.app.AlertDialog;
import android.app.Notification;
import android.app.NotificationManager;
import android.content.Context;
import android.content.Intent;
import android.net.ConnectivityManager;
import android.net.LinkProperties;
import android.os.Looper;
import android.view.View;
import android.widget.EditText;
import java.net.*;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.function.BooleanSupplier;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.android.controller.ServiceController;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowAlertDialog;
import static net.droidlan.UiTestSupport.*;
import static net.droidlan.TunnelService.*;
import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

/** Run only in tests/tunnel.sh --android. All keys and network interfaces are disposable. */
@RunWith(RobolectricTestRunner.class)
@Config(sdk=35,qualifiers="w412dp-h900dp-mdpi")
public class TunnelLiveTest {
    private MainActivity a;
    private TunnelService session;
    private int seq;

    private void until(BooleanSupplier done)throws Exception{
        for(int i=0;i<500;i++){
            shadowOf(Looper.getMainLooper()).idle();
            if(done.getAsBoolean())return;
            if(!fault.isEmpty())break;
            Thread.sleep(25);
        }
        fail(phase+" "+fault+" "+logs());
    }
    private void deliver(String action){
        Intent intent=shadowOf(a.getApplication()).getNextStartedService();
        assertNotNull(action,intent);assertEquals(action,intent.getAction());
        session.onStartCommand(intent,0,++seq);
    }
    private void sheet(String label){
        AlertDialog panel=ShadowAlertDialog.getLatestAlertDialog();
        View v=find(panel.getWindow().getDecorView(),label);
        assertNotNull(label,v);
        while(!v.isClickable()&&v.getParent() instanceof View)v=(View)v.getParent();
        assertTrue(v.performClick());
    }
    private void checkDns(String name,String expected)throws Exception{
        checkDns("probe",name,expected);
    }
    private void checkDns(String kind,String name,String expected)throws Exception{
        Process probe=new ProcessBuilder("setpriv","--reuid=nobody","--regid=nogroup","--clear-groups",
                "python3","-",kind,name,expected).redirectErrorStream(true).start();
        try(java.io.OutputStream out=probe.getOutputStream()){
            Files.copy(Path.of(System.getenv("BASE"),"tests","dns_fixture.py"),out);
        }
        assertTrue(probe.waitFor(12,java.util.concurrent.TimeUnit.SECONDS));
        assertEquals(new String(probe.getInputStream().readAllBytes()),0,probe.exitValue());
    }
    private void press(String label,String action){
        a.refresh();
        View button=view(a,label);
        assertTrue(label,button.isEnabled());
        assertTrue(button.performClick());deliver(action);
    }
    private void checkPath(String destination,String expected)throws Exception{
        Process ip=new ProcessBuilder("ip","-4","route","get",destination).redirectErrorStream(true).start();
        assertEquals(0,ip.waitFor());
        String result=new String(ip.getInputStream().readAllBytes());
        assertTrue(result,result.contains("dev "+expected+" "));
    }
    private Profile configure(String host)throws Exception{
        assertNotNull(System.getenv("DROIDLAN_TEST_NS"));
        Context ctx=RuntimeEnvironment.getApplication();
        Path test=Path.of(System.getenv("TEST_DIR"));
        Profile p=new Profile(ctx);
        p.install(Profile.decode(Files.readString(test.resolve("client.key")).trim()),"02:16:44:56:67:88",null);
        p.v[0]=host;p.v[1]=Files.readString(test.resolve("home.pub")).trim();p.v[2]="12121";
        p.v[3]="10.20.20.210";p.v[4]="10.20.20.1";p.v[5]="210";p.wgRoutes="172.19.0.0/16,10.55.0.10/32";p.save();
        p.wizard(ctx).edit().putString("saved11","24").commit();
        return p;
    }
    @Test public void realHandshakeTimeoutReplacesStaleEndpoint()throws Exception{
        Profile profile=configure("router.test");
        profile.rememberEndpoint("198.51.100.99");
        ServiceController<TunnelService> control=Robolectric.buildService(TunnelService.class).create();
        session=control.get();
        session.getApplicationInfo().nativeLibraryDir=System.getenv("BIN");
        java.util.concurrent.atomic.AtomicInteger queries=new java.util.concurrent.atomic.AtomicInteger();
        session.resolver=(config,network,stale,cancel)->{
            if(!"198.51.100.99".equals(stale)||NetworkInterface.getByName("dlwg0")!=null)
                throw new IllegalStateException("unexpected lookup before old WG cleanup");
            queries.incrementAndGet();
            return "198.51.100.1";
        };
        try(ActivityController<MainActivity> activity=Robolectric.buildActivity(MainActivity.class).setup()){
            a=activity.get();
            a.getPreferences(0).edit().putBoolean("asked",true).commit();
            press("连接家庭网络",START);
            until(()->phase.contains("等待 WireGuard 握手"));
            assertEquals(0,queries.get());
            assertNotNull(NetworkInterface.getByName("dlwg0"));
            // Exercise the production shell timeout without changing the clock or WG.
            long start=System.nanoTime();
            while(busy&&queries.get()==0&&System.nanoTime()-start<35_000_000_000L){
                shadowOf(Looper.getMainLooper()).idle();Thread.sleep(50);
            }
            assertEquals(logs(),1,queries.get());
            assertTrue(System.nanoTime()-start>21_000_000_000L);
            until(()->!address.isEmpty()&&!changingLayer);
            assertTrue(address.startsWith("192.168.125."));
            assertEquals("198.51.100.1",profile.cachedEndpoint(Profile.network(profile,a)));
            session.onStartCommand(new Intent(STOP),0,++seq);until(()->!busy);
            press("连接家庭网络",START);
            until(()->!address.isEmpty()&&!changingLayer);
            assertEquals(1,queries.get());
            session.onStartCommand(new Intent(STOP),0,++seq);until(()->!busy);
            assertNull(NetworkInterface.getByName("dlwg0"));
        }finally{
            if(busy)session.onStartCommand(new Intent(STOP),0,++seq);
            control.destroy();
        }
    }
    @Test public void tapToConnectAndChangeLayers()throws Exception{
        Context ctx=RuntimeEnvironment.getApplication();
        configure("198.51.100.1");
        ConnectivityManager cm=ctx.getSystemService(ConnectivityManager.class);
        LinkProperties lp=new LinkProperties();
        lp.setInterfaceName("wan0");
        lp.setDnsServers(java.util.Arrays.asList(InetAddress.getByName("192.0.2.53"),InetAddress.getByName("fe80::53")));
        shadowOf(cm).setLinkProperties(cm.getActiveNetwork(),lp);
        ServiceController<TunnelService> control=Robolectric.buildService(TunnelService.class).create();
        session=control.get();
        session.getApplicationInfo().nativeLibraryDir=System.getenv("BIN");
        try(ActivityController<MainActivity> activity=Robolectric.buildActivity(MainActivity.class).setup()){
            a=activity.get();
            a.getPreferences(0).edit().putBoolean("asked",true).commit();
            press("连接家庭网络",START);
            until(()->!address.isEmpty()&&!changingLayer);
            until(()->logs().contains("已接管链路本地 DNS"));
            String lease=address;
            assertTrue(lease.startsWith("192.168.125."));
            NotificationManager notifications=a.getSystemService(NotificationManager.class);
            until(()->rx>0&&tx>0&&shadowOf(notifications).getNotification(81)!=null);
            assertEquals(R.drawable.tunnel_idle,shadowOf(notifications).getNotification(81).getSmallIcon().getResId());
            // The network runs in real time while the Android test clock is paused.
            Process ping=new ProcessBuilder("busybox","ping","-I","dltap0","-c","1","-W","2","-s","1000","192.168.125.1").start();
            assertEquals(0,ping.waitFor());
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(1));
            until(()->{
                String rates=shadowOf(notifications).getNotification(81).extras.getString(Notification.EXTRA_TEXT);
                return rates.matches("↓ 下载 [1-9].*B/s +↑ 上传 [1-9].*B/s");
            });
            // The small request/reply updates the rates but should leave both arrows dim.
            assertEquals(R.drawable.tunnel_idle,shadowOf(notifications).getNotification(81).getSmallIcon().getResId());
            Process burst=new ProcessBuilder("busybox","ping","-I","dltap0","-c","12","-i","0.02","-W","2",
                    "-s","1000","192.168.125.1").start();
            assertEquals(0,burst.waitFor());
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(1));
            until(()->rxRate>=4000&&txRate>=4000&&
                    shadowOf(notifications).getNotification(81).getSmallIcon().getResId()==R.drawable.tunnel_connected);
            assertEquals(R.drawable.tunnel_connected,shadowOf(notifications).getNotification(81).getSmallIcon().getResId());
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(450));
            assertEquals(R.drawable.tunnel_idle,shadowOf(notifications).getNotification(81).getSmallIcon().getResId());
            assertEquals("198.18.0.2",TunnelService.lease.dns);
            assertEquals("255.255.255.0",TunnelService.lease.mask);
            assertEquals("192.168.125.1",TunnelService.lease.gateway);
            a.refresh();view(a,"198.18.0.2");view(a,"192.168.125.1");view(a,"255.255.255.0");
            int wg=NetworkInterface.getByName("dlwg0").getIndex();
            checkPath("93.184.216.34","dltap0");
            checkPath("172.19.5.6","dltap0");checkPath("10.55.0.10","dltap0");
            checkDns("household.test","93.184.216.34");
            checkDns("www.youtube.com","198.18.1.58");
            checkDns("scope","www.youtube.com","198.18.1.58");
            LinkProperties withoutScope=new LinkProperties();
            withoutScope.setInterfaceName("wan0");
            withoutScope.setDnsServers(Collections.singletonList(InetAddress.getByName("192.0.2.53")));
            shadowOf(cm).setLinkProperties(cm.getActiveNetwork(),withoutScope);
            HomeWatch.get(a).refresh();
            until(()->logs().contains("已清除链路本地 DNS"));
            shadowOf(cm).setLinkProperties(cm.getActiveNetwork(),lp);
            HomeWatch.get(a).refresh();
            until(()->logs().indexOf("已接管链路本地 DNS")<logs().indexOf("已清除链路本地 DNS"));
            checkDns("scope","www.youtube.com","198.18.1.58");
            assertEquals("limited",ipv6);
            press("断开 VXLAN",VX_STOP);
            until(TunnelService::wgOnly);
            assertNull(NetworkInterface.getByName("dltap0"));
            assertSame(LeaseInfo.EMPTY,TunnelService.lease);
            checkPath("93.184.216.34","wan0");
            checkPath("172.19.5.6","dlwg0");checkPath("10.55.0.10","dlwg0");
            checkPath("10.55.0.11","wan0");
            checkDns("physical.test","93.184.216.35");
            press("连接 VXLAN",VX_START);
            until(()->!address.isEmpty()&&!changingLayer);
            assertEquals(wg,NetworkInterface.getByName("dlwg0").getIndex());
            checkDns("scope","www.youtube.com","198.18.1.58");
            checkPath("93.184.216.34","dltap0");
            checkPath("172.19.5.6","dltap0");checkPath("10.55.0.10","dltap0");
            int link=NetworkInterface.getByName("dltap0").getIndex();
            a.openConnection();view(a,"VXLAN").performClick();
            ((EditText)view(a,"1360")).setText("1320");
            view(a,"应用").performClick();sheet("稍后应用");
            assertEquals(1360,NetworkInterface.getByName("dltap0").getMTU());
            a.show(3);view(a,"应用并重连").performClick();sheet("应用并重连");deliver(RECONNECT);
            until(()->phase.startsWith("已连接")&&!restarting);
            assertNotEquals(link,NetworkInterface.getByName("dltap0").getIndex());
            assertEquals(1320,NetworkInterface.getByName("dltap0").getMTU());
            session.onStartCommand(new Intent(STOP),0,++seq);until(()->!busy);
            a.show(0);press("连接 WG",WG_START);
            until(TunnelService::wgOnly);
            assertNull(NetworkInterface.getByName("dltap0"));
            checkPath("93.184.216.34","wan0");
            checkPath("172.19.5.6","dlwg0");checkPath("10.55.0.10","dlwg0");
            checkPath("10.55.0.11","wan0");
            int standalone=NetworkInterface.getByName("dlwg0").getIndex();
            press("连接家庭网络",VX_START);
            until(()->!address.isEmpty()&&!changingLayer);
            assertEquals(standalone,NetworkInterface.getByName("dlwg0").getIndex());
            checkPath("93.184.216.34","dltap0");
            checkPath("172.19.5.6","dltap0");checkPath("10.55.0.10","dltap0");
            view(a,"断开连接").performClick();sheet("断开连接");deliver(STOP);
            until(()->!busy);
            checkPath("172.19.5.6","wan0");checkPath("10.55.0.10","wan0");
            assertNull(shadowOf(notifications).getNotification(81));
            assertEquals("",fault);assertNull(NetworkInterface.getByName("dlwg0"));
            assertTrue(ipv6.isEmpty()&&dns6.isEmpty()&&dnsWarning.isEmpty());
            assertSame(LeaseInfo.EMPTY,TunnelService.lease);
        }finally{
            if(busy)session.onStartCommand(new Intent(STOP),0,++seq);
            control.destroy();
        }
    }
}
