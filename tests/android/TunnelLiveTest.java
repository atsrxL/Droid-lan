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
import static net.droidlan.TrafficUiTest.*;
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
            if(!fault.isEmpty()||!applyError.isEmpty()||!TrafficService.failure.isEmpty())break;
            Thread.sleep(25);
        }
        fail(phase+" "+fault+" "+applyError+" "+TrafficService.failure+" "+logs());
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
    private void choose(String mode)throws Exception{
        view(a,"切换").performClick();sheet(mode);deliver(APPLY);
        until(()->!applying&&applyError.isEmpty());a.refresh();
        view(a,"已生效 · "+mode);
    }
    private void checkPath(String ip,int port,String iface)throws Exception{
        try(DatagramSocket client=new DatagramSocket()){
            byte[] data={12,34};
            client.send(new DatagramPacket(data,data.length,InetAddress.getByName(ip),port));
        }
        until(()->{
            for(TrafficHistory.Record e:TrafficService.history.find(ip,TrafficHistory.Path.ALL,true).rows)
                if(e.port==port)return iface.equals(e.device);
            return false;
        });
    }
    private void checkDns(String name,String expected,String server,String device)throws Exception{
        Process probe=new ProcessBuilder("setpriv","--reuid=nobody","--regid=nogroup","--clear-groups",
                "python3","-","probe",name,expected).redirectErrorStream(true).start();
        try(java.io.OutputStream out=probe.getOutputStream()){
            Files.copy(Path.of(System.getenv("BASE"),"tests","dns_fixture.py"),out);
        }
        assertTrue(probe.waitFor(12,java.util.concurrent.TimeUnit.SECONDS));
        assertEquals(new String(probe.getInputStream().readAllBytes()),0,probe.exitValue());
        until(()->{
            boolean tcp=false,udp=false;
            for(TrafficHistory.Record e:TrafficService.history.find(name,TrafficHistory.Path.DNS,false).rows){
                if(e.ip.equals(server)&&e.device.equals(device)&&e.ips().equals(expected)){
                    if(e.protocol.equals("TCP"))tcp=true;
                    if(e.protocol.equals("UDP"))udp=true;
                }
            }
            return tcp&&udp;
        });
    }
    private void dns(String label)throws Exception{
        view(a,"选择 DNS 策略").performClick();sheet(label);deliver(APPLY);
        until(()->!applying&&!ResolverFlush.pending);a.refresh();
    }
    @Test public void tapToApply()throws Exception{
        assertNotNull(System.getenv("DROIDLAN_TEST_NS"));
        Context ctx=RuntimeEnvironment.getApplication();
        Path test=Path.of(System.getenv("TEST_DIR"));
        Profile p=new Profile(ctx);
        p.install(Profile.decode(Files.readString(test.resolve("client.key")).trim()),"02:16:44:56:67:88",null);
        p.v[0]="198.51.100.1";p.v[1]=Files.readString(test.resolve("home.pub")).trim();p.v[2]="12121";
        p.v[3]="10.20.20.210";p.v[4]="10.20.20.1";p.v[5]="210";p.save();
        p.wizard(ctx).edit().putString("saved11","24").commit();
        ConnectivityManager cm=ctx.getSystemService(ConnectivityManager.class);
        LinkProperties lp=new LinkProperties();
        lp.setInterfaceName("wan0");
        lp.setDnsServers(Collections.singletonList(InetAddress.getByName("192.0.2.53")));
        shadowOf(cm).setLinkProperties(cm.getActiveNetwork(),lp);
        ServiceController<TunnelService> control=Robolectric.buildService(TunnelService.class).create();
        session=control.get();
        ServiceController<TrafficService> observer=Robolectric.buildService(TrafficService.class).create();
        TrafficService traffic=observer.get();
        session.getApplicationInfo().nativeLibraryDir=System.getenv("BIN");
        traffic.getApplicationInfo().nativeLibraryDir=System.getenv("BIN");
        try(ActivityController<MainActivity> activity=Robolectric.buildActivity(MainActivity.class).setup()){
            a=activity.get();
            session.onStartCommand(new Intent(START),0,++seq);
            until(()->phase.startsWith("已连接"));
            String lease=address;
            assertTrue(lease.startsWith("192.168.125."));
            NotificationManager notifications=a.getSystemService(NotificationManager.class);
            until(()->rx>0&&tx>0&&shadowOf(notifications).getNotification(81)!=null);
            assertEquals(R.drawable.tunnel_connected,shadowOf(notifications).getNotification(81).getSmallIcon().getResId());
            // The network runs in real time while the Android test clock is paused.
            Process ping=new ProcessBuilder("busybox","ping","-I","dltap0","-c","1","-W","2","-s","1000","192.168.125.1").start();
            assertEquals(0,ping.waitFor());
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(1));
            until(()->{
                String rates=shadowOf(notifications).getNotification(81).extras.getString(Notification.EXTRA_TEXT);
                return rates.matches("↓ 下载 [1-9].*B/s +↑ 上传 [1-9].*B/s");
            });
            assertEquals("198.18.0.2",TunnelService.lease.dns);
            assertEquals("255.255.255.0",TunnelService.lease.mask);
            assertEquals("192.168.125.1",TunnelService.lease.gateway);
            a.refresh();view(a,"198.18.0.2");view(a,"192.168.125.1");view(a,"255.255.255.0");
            int link=NetworkInterface.getByName("dltap0").getIndex();
            long started=since;
            traffic.onStartCommand(new Intent(TrafficService.START),0,1);
            until(()->TrafficService.state==TrafficService.State.RUNNING);
            a.show(3);
            checkPath("93.184.216.34",50501,"wan0");
            choose("全局模式");checkPath("93.184.216.34",50502,"dltap0");
            checkDns("www.baidu.com","93.184.216.34","198.18.0.2","dltap0");
            checkDns("www.youtube.com","198.18.1.58","198.18.0.2","dltap0");
            checkPath("198.18.1.58",50507,"dltap0");
            assertEquals("limited",ipv6);assertEquals("1",dns6);
            dns("智能 DNS");
            checkDns("www.baidu.com","93.184.216.35","192.0.2.53","wan0");
            checkDns("new.unknown.test","93.184.216.34","198.18.0.2","dltap0");
            checkPath("114.114.114.114",50508,"dltap0");
            view(a,"刷新 DNS 缓存").performClick();deliver(FLUSH);
            until(()->!applying&&!ResolverFlush.pending);
            assertTrue(ResolverFlush.result.contains("Droid LAN 已刷新"));
            assertFalse(ResolverFlush.result.contains("Android 已确认"));
            dns("跟随分流模式");
            choose("白名单模式");assertEquals("open",ipv6);checkPath("114.114.114.114",50503,"wan0");
            checkPath("93.184.216.34",50504,"dltap0");
            choose("黑名单模式");checkPath("93.184.216.34",50505,"wan0");
            choose("仅家庭网络");
            View toggle=view(a,"代理全部 LAN");
            while(!toggle.isClickable())toggle=(View)toggle.getParent();
            toggle.performClick();deliver(APPLY);
            until(()->!applying&&applyError.isEmpty());
            checkPath("172.19.5.6",50506,"dltap0");
            assertEquals(lease,address);assertEquals(started,since);
            assertEquals(link,NetworkInterface.getByName("dltap0").getIndex());
            traffic.onStartCommand(new Intent(TrafficService.STOP),0,2);
            until(()->TrafficService.state==TrafficService.State.IDLE);
            a.openConnection();view(a,"VXLAN").performClick();
            ((EditText)view(a,"1360")).setText("1320");
            view(a,"应用").performClick();sheet("稍后应用");
            assertEquals(1360,NetworkInterface.getByName("dltap0").getMTU());
            a.show(3);view(a,"应用").performClick();sheet("应用并重连");deliver(RECONNECT);
            until(()->phase.startsWith("已连接")&&!restarting);
            assertNotEquals(link,NetworkInterface.getByName("dltap0").getIndex());
            assertEquals(1320,NetworkInterface.getByName("dltap0").getMTU());
            session.onStartCommand(new Intent(STOP),0,++seq);until(()->!busy);
            assertNull(shadowOf(notifications).getNotification(81));
            assertEquals("",fault);assertNull(NetworkInterface.getByName("dlwg0"));
            assertTrue(ipv6.isEmpty()&&dns6.isEmpty()&&dnsWarning.isEmpty());
            assertSame(LeaseInfo.EMPTY,TunnelService.lease);
        }finally{
            if(busy)session.onStartCommand(new Intent(STOP),0,++seq);
            control.destroy();observer.destroy();
        }
    }
}
