package net.droidlan;

import android.app.AlertDialog;
import android.content.Context;
import android.content.Intent;
import android.os.Looper;
import android.net.*;
import android.view.*;
import android.widget.*;
import java.lang.reflect.Method;
import java.net.InetAddress;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.Collections;
import java.time.Duration;
import java.util.function.BooleanSupplier;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.android.controller.ServiceController;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.*;
import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;
import static net.droidlan.TunnelService.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk=35,qualifiers="w412dp-h900dp-mdpi")
public final class HomeUiTest {
    private static View find(View v,String label){
        if(label.contentEquals(v.getContentDescription()==null?"":v.getContentDescription())
                ||v instanceof TextView&&label.contentEquals(((TextView)v).getText()))return v;
        if(v instanceof ViewGroup){
            ViewGroup g=(ViewGroup)v;
            for(int i=0;i<g.getChildCount();i++){
                View r=find(g.getChildAt(i),label);
                if(r!=null)return r;
            }
        }
        return null;
    }
    private static View row(MainActivity a,String label){
        View v=find(a.getWindow().getDecorView(),label);
        assertNotNull("missing "+label,v);
        return v;
    }
    private static Profile setup(){
        Context app=RuntimeEnvironment.getApplication();
        Profile p=new Profile(app);
        p.prefs.edit().putString("public","test-public").commit();
        p.home=new HomeNetwork("Test Wi-Fi","192.168.123.0/24");
        p.homeEnabled=true;p.resumeAway=true;p.save();return p;
    }
    @Test public void dashboardAndSwitches(){
        setup();
        try(ActivityController<MainActivity> c=Robolectric.buildActivity(MainActivity.class).setup()){
            MainActivity a=c.get();
            HomeWatch watch=HomeWatch.get(a);
            watch.state=HomeNetwork.State.HOME;watch.address="192.168.123.65";a.refresh();
            row(a,"已跳过");row(a,"192.168.123.65");
            row(a,"已在家庭网络");row(a,"识别详情").performClick();
            AlertDialog sheet=ShadowAlertDialog.getLatestAlertDialog();
            assertTrue(sheet.isShowing());
            find(sheet.getWindow().getDecorView(),"管理家庭网络").performClick();
            row(a,"已在家庭网络");row(a,"离家自动恢复");
            View toggle=((ViewGroup)row(a,"家庭网络识别").getParent()).getChildAt(3);
            assertTrue(toggle instanceof Switch);
            toggle.performClick();
            Profile updated=new Profile(a);
            assertFalse(updated.homeEnabled);assertFalse(updated.resumeAway);
            assertNotNull(updated.home);
            toggle.performClick();assertTrue(new Profile(a).homeEnabled);
            a.show(0);watch.state=HomeNetwork.State.CONFLICT;a.refresh();
            row(a,"网段重叠");row(a,"网络对比");row(a,"重新检测");row(a,"切换网络");
        }
    }
    private static void change(HomeWatch watch,HomeNetwork.State state,boolean online)throws Exception{
        watch.internet=online;
        Method publish=HomeWatch.class.getDeclaredMethod("publish",HomeNetwork.State.class);
        publish.setAccessible(true);
        publish.invoke(watch,state);
    }
    private static void await(BooleanSupplier done)throws Exception{
        for(int i=0;i<250;i++){
            shadowOf(Looper.getMainLooper()).idle();
            if(done.getAsBoolean())return;
            Thread.sleep(20);
        }
        fail("timeout "+phase+" "+fault+" "+logs());
    }
    private static void ssid(String name)throws Exception{
        Files.writeString(Paths.get(System.getenv("DROIDLAN_TEST_SSID_FILE")),name);
    }
    @org.junit.Before public void resetSsid()throws Exception{ssid("Test Wi-Fi");}
    private static LinkProperties wifi(String device)throws Exception{
        LinkProperties lp=new LinkProperties();
        lp.setInterfaceName(device);
        LinkAddress address=LinkAddress.class.getConstructor(String.class).newInstance("192.168.123.65/24");
        lp.setLinkAddresses(Collections.singletonList(address));
        return lp;
    }
    private static Network addWifi(ShadowConnectivityManager cm,String dev)throws Exception{
        Network n=ShadowNetwork.newInstance(95);
        cm.addNetwork(n,ShadowNetworkInfo.newInstance(NetworkInfo.DetailedState.CONNECTED,
                ConnectivityManager.TYPE_WIFI,0,true,true));
        NetworkCapabilities caps=ShadowNetworkCapabilities.newInstance();
        shadowOf(caps).addTransportType(NetworkCapabilities.TRANSPORT_WIFI);
        shadowOf(caps).addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN);
        cm.setNetworkCapabilities(n,caps);cm.setLinkProperties(n,wifi(dev));
        for(ConnectivityManager.NetworkCallback cb:cm.getNetworkCallbacks())cb.onAvailable(n);
        return n;
    }
    private static void removeWifi(ShadowConnectivityManager cm,Network n){
        cm.removeNetwork(n);
        for(ConnectivityManager.NetworkCallback cb:cm.getNetworkCallbacks())cb.onLost(n);
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1));
    }
    @Test public void enrollWithoutGatewayThenRoamAndChangeSsid()throws Exception{
        Context app=RuntimeEnvironment.getApplication();
        Profile p=new Profile(app);p.prefs.edit().putString("public","test-public").apply();
        ShadowConnectivityManager cm=shadowOf(app.getSystemService(ConnectivityManager.class));
        Network n=addWifi(cm,"wlan0");
        try(ActivityController<MainActivity> c=Robolectric.buildActivity(MainActivity.class).setup()){
            MainActivity a=c.get();a.show(3);
            HomeWatch watch=HomeWatch.get(a);
            assertEquals("192.168.123.65",watch.address);
            row(a,"记住当前 Wi-Fi").performClick();
            await(()->ShadowAlertDialog.getLatestAlertDialog()!=null);
            AlertDialog prompt=ShadowAlertDialog.getLatestAlertDialog();
            View accept=find(prompt.getWindow().getDecorView(),"记住并启用");
            assertNotNull(accept);
            for(String removed:new String[]{"网关地址","网关 MAC","接入点"})
                assertNull(find(prompt.getWindow().getDecorView(),removed));
            accept.performClick();
            await(()->watch.state==HomeNetwork.State.HOME);
            assertTrue(new Profile(a).homeEnabled);row(a,"已在家庭网络");
            HomeNetwork before=watch.observed;
            java.util.List<HomeNetwork.State> changes=new java.util.ArrayList<>();
            Runnable record=()->changes.add(watch.state);
            watch.listen(record);
            LinkProperties roaming=wifi("wlan1");
            roaming.addRoute(RouteInfo.class.getConstructor(InetAddress.class).newInstance(InetAddress.getByName("192.168.123.254")));
            cm.setLinkProperties(n,roaming);
            for(ConnectivityManager.NetworkCallback cb:cm.getNetworkCallbacks()){
                cb.onLinkPropertiesChanged(n,roaming);
                cb.onCapabilitiesChanged(n,a.getSystemService(ConnectivityManager.class).getNetworkCapabilities(n));
            }
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1));
            await(()->watch.observed!=before&&watch.state==HomeNetwork.State.HOME);
            watch.remove(record);
            assertEquals(Collections.singletonList(HomeNetwork.State.HOME),changes);
            assertEquals("Test Wi-Fi",watch.observed.ssid);
            // Android can keep the same network ID, address and routes when changing networks.
            ssid("Guest");
            for(ConnectivityManager.NetworkCallback cb:cm.getNetworkCallbacks())
                cb.onCapabilitiesChanged(n,a.getSystemService(ConnectivityManager.class).getNetworkCapabilities(n));
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1));
            await(()->watch.state==HomeNetwork.State.CONFLICT);
            assertEquals("Guest",watch.observed.ssid);
            a.show(0);row(a,"网段重叠");
            removeWifi(cm,n);
            assertEquals(HomeNetwork.State.AWAY,watch.state);
        }
    }
    @Test public void preflightAndExplicitSchedule()throws Exception{
        Profile p=setup();
        p.resumeAway=false;p.save();
        ServiceController<TunnelService> controller=Robolectric.buildService(TunnelService.class).create();
        TunnelService service=controller.get();
        HomeWatch watch=HomeWatch.get(service);
        Runnable screen=()->{};
        watch.listen(screen);
        try{
            change(watch,HomeNetwork.State.HOME,true);
            service.onStartCommand(new Intent(START),0,1);
            assertFalse(busy||waiting);assertEquals("",fault);
            change(watch,HomeNetwork.State.UNKNOWN,true);
            service.onStartCommand(new Intent(START),0,2);
            assertFalse(busy||waiting);assertTrue(logs().contains("无法核实"));assertEquals("",fault);
            change(watch,HomeNetwork.State.CONFLICT,true);
            service.onStartCommand(new Intent(START),0,3);
            assertFalse(busy||waiting);assertTrue(logs().contains("网段重叠"));assertEquals("",fault);
            p.resumeAway=true;p.save();
            change(watch,HomeNetwork.State.HOME,true);
            service.onStartCommand(new Intent(START),0,4);
            assertTrue(busy&&waiting);assertEquals("",address);assertEquals("",fault);
            service.onStartCommand(new Intent(STOP),0,5);
            change(watch,HomeNetwork.State.AWAY,true);
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(3));
            assertFalse(busy||waiting);assertEquals("",address);
        }finally{
            watch.remove(screen);controller.destroy();
        }
    }
    private static void readyProfile()throws Exception{
        Profile p=setup();p.generate();
        p.v[0]="203.0.113.22";
        byte[] key=new byte[32];key[0]=55;p.v[1]=Profile.b64(key);p.save();
    }
    @Test public void liveConflictClearsWhenWifiChanges()throws Exception{
        readyProfile();
        try(ActivityController<MainActivity> ui=Robolectric.buildActivity(MainActivity.class).setup()){
            MainActivity a=ui.get();
            ServiceController<TunnelService> controller=Robolectric.buildService(TunnelService.class).create();
            TunnelService service=controller.get();
            HomeWatch watch=HomeWatch.get(a);
            ShadowConnectivityManager cm=shadowOf(a.getApplication().getSystemService(ConnectivityManager.class));
            try{
                service.onStartCommand(new Intent(START),0,1);
                await(()->phase.startsWith("已连接"));
                ssid("Guest");
                Network foreign=addWifi(cm,"wlan1");
                shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1));
                await(()->watch.state==HomeNetwork.State.CONFLICT&&!busy);
                shadowOf(Looper.getMainLooper()).idle();
                row(a,"网段重叠");row(a,"网络对比");row(a,"重新检测");row(a,"切换网络");
                removeWifi(cm,foreign);
                shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(3));
                row(a,"未连接");row(a,"连接家庭网络");
                assertFalse(waiting||busy);
                assertEquals("",fault);assertTrue(logs().contains("网段重叠"));
            }finally{
                service.onStartCommand(new Intent(STOP),0,2);
                controller.destroy();
            }
        }
    }
    @Test public void returnHomeResumeAndCancel()throws Exception{
        readyProfile();
        ServiceController<TunnelService> controller=Robolectric.buildService(TunnelService.class).create();
        TunnelService service=controller.get();
        HomeWatch watch=HomeWatch.get(service);
        Runnable screen=()->{};
        watch.listen(screen);
        try{
            change(watch,HomeNetwork.State.AWAY,true);
            service.onStartCommand(new Intent(START),0,1);
            await(()->phase.startsWith("已连接"));
            shadowOf(Looper.getMainLooper()).idle();
            change(watch,HomeNetwork.State.HOME,true);
            await(()->waiting&&address.isEmpty());
            assertTrue(busy);
            Profile edit=new Profile(service);
            edit.v[5]="317";edit.routeMode="global";edit.save();
            service.onStartCommand(new Intent(APPLY),0,1);
            assertTrue(waiting);assertFalse(applying);
            change(watch,HomeNetwork.State.AWAY,false);
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(3));
            assertTrue(waiting);
            change(watch,HomeNetwork.State.CONFLICT,true);
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(3));
            assertTrue(waiting);
            change(watch,HomeNetwork.State.AWAY,true);
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(900));
            change(watch,HomeNetwork.State.HOME,true);
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(2));
            assertTrue(waiting);
            change(watch,HomeNetwork.State.AWAY,true);
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(2));
            await(()->!waiting&&!address.isEmpty());
            assertEquals("317",effective(edit).v[5]);assertEquals("global",effective(edit).routeMode);
            change(watch,HomeNetwork.State.HOME,true);
            await(()->waiting&&address.isEmpty());
            change(watch,HomeNetwork.State.AWAY,true);
            service.onStartCommand(new Intent(STOP),0,2);
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(3));
            assertFalse(busy||waiting);assertEquals("",address);
        }finally{
            service.onStartCommand(new Intent(STOP),0,3);
            watch.remove(screen);controller.destroy();
        }
    }
    @Test public void turningOffAutoResumeWhileWaiting()throws Exception{
        readyProfile();
        ServiceController<TunnelService> controller=Robolectric.buildService(TunnelService.class).create();
        try(ActivityController<MainActivity> ui=Robolectric.buildActivity(MainActivity.class).setup()){
            MainActivity a=ui.get();TunnelService svc=controller.get();
            HomeWatch watch=HomeWatch.get(a);
            change(watch,HomeNetwork.State.HOME,true);
            svc.onStartCommand(new Intent(START),0,1);assertTrue(waiting);
            a.show(3);ViewGroup row=(ViewGroup)row(a,"离家自动恢复").getParent().getParent();
            Switch auto=(Switch)row.getChildAt(row.getChildCount()-1);
            assertTrue(auto.isEnabled());auto.performClick();
            assertFalse(new Profile(a).resumeAway);
            assertFalse(busy||waiting);assertEquals("",address);
            change(watch,HomeNetwork.State.AWAY,true);
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(3));assertFalse(busy);
        }finally{controller.destroy();}
    }
    private static EditText password(View v){
        if(v instanceof EditText)return (EditText)v;
        if(v instanceof ViewGroup)for(int i=0;i<((ViewGroup)v).getChildCount();i++){
            EditText e=password(((ViewGroup)v).getChildAt(i));
            if(e!=null)return e;
        }
        return null;
    }
    @Test @Config(qualifiers="w1024dp-h750dp-land-mdpi")
    public void passwordAfterRotation(){
        setup();
        try(ActivityController<MainActivity> c=Robolectric.buildActivity(MainActivity.class).setup()){
            MainActivity a=c.get();a.show(3);
            row(a,"家庭网络识别");
            a.onActivityResult(ProfileControls.FULL,android.app.Activity.RESULT_OK,
                    new Intent().setData(Uri.parse("content://example/test.dlan")));
            AlertDialog first=ShadowAlertDialog.getLatestAlertDialog();
            password(first.getWindow().getDecorView()).setText("test-only");
            c.recreate();
            AlertDialog next=ShadowAlertDialog.getLatestAlertDialog();
            assertNotSame(first,next);assertFalse(first.isShowing());assertTrue(next.isShowing());
            assertEquals(0,password(next.getWindow().getDecorView()).length());
            next.cancel();
        }
    }
}
