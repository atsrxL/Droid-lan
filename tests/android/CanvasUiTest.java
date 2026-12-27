package net.droidlan;

import android.app.AlertDialog;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Rect;
import android.os.Looper;
import android.os.SystemClock;
import android.view.*;
import android.widget.*;
import java.io.FileOutputStream;
import java.time.Duration;
import org.junit.After;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;
import org.robolectric.shadows.ShadowAlertDialog;
import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;
import static net.droidlan.UiTestSupport.*;
import static net.droidlan.TunnelService.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk=35,qualifiers="w430dp-h932dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
public final class CanvasUiTest {
    @Test public void hotspotWavesPulseIndependentlyInsideTheHouse(){
        int[] frames={R.drawable.ap_idle,R.drawable.ap_down,R.drawable.ap_up,R.drawable.ap_connected};
        Bitmap bitmap=Bitmap.createBitmap(240,240,Bitmap.Config.ARGB_8888);
        try{
            for(int i=0;i<frames.length;i++){
                android.graphics.drawable.Drawable icon=RuntimeEnvironment.getApplication().getDrawable(frames[i]);
                bitmap.eraseColor(0);
                icon.setBounds(0,0,240,240);
                icon.draw(new Canvas(bitmap));
                assertEquals(255,bitmap.getPixel(20,140)>>>24); // house
                assertEquals(255,bitmap.getPixel(120,146)>>>24); // center
                assertEquals(255,bitmap.getPixel(152,146)>>>24); // inner wave
                int down=(i&TunnelRate.DOWN)!=0?255:71,up=(i&TunnelRate.UP)!=0?255:71;
                assertEquals(down,bitmap.getPixel(61,146)>>>24,2);
                assertEquals(down,bitmap.getPixel(76,189)>>>24,2);
                assertEquals(up,bitmap.getPixel(179,146)>>>24,2);
                assertEquals(up,bitmap.getPixel(164,103)>>>24,2);
                for(int y=212;y<240;y++)for(int x=0;x<240;x++)
                    assertEquals(0,bitmap.getPixel(x,y)>>>24);
            }
        }finally{bitmap.recycle();}
    }

    private Profile setup(int appearance){
        dataHardware(true);
        Context app=RuntimeEnvironment.getApplication();
        app.getSharedPreferences("display",0).edit().clear().putInt(Palette.KEY,appearance).commit();
        Profile p=new Profile(app);
        p.prefs.edit().putString("public","test-public").putString("lastSubnet","192.168.123.0/24").commit();
        p.v[0]="home.example.org";
        byte[] key=new byte[32];key[0]=55;p.v[1]=Profile.b64(key);
        p.v[3]="10.20.20.210";p.v[4]="10.20.20.1";p.v[5]="210";
        p.home=new HomeNetwork("Home Wi-Fi","192.168.123.0/24");
        p.homeEnabled=true;p.resumeAway=true;p.keepWG=true;p.wgRoutes="10.60.0.0/16,172.18.8.0/24";p.save();
        return p;
    }
    private static void setActive(Profile value){
        try{
            java.lang.reflect.Field field=TunnelService.class.getDeclaredField("active");
            field.setAccessible(true);
            field.set(null,value);
        }catch(ReflectiveOperationException e){throw new AssertionError(e);}
    }
    private static void seedRates(){
        clearRates();
        long[][] samples={
            {640000,110000},{920000,145000},{1380000,210000},{1150000,185000},
            {1840000,290000},{2420000,360000},{2150000,310000},{1720000,260000},
            {2680000,405000},{3240000,490000},{2950000,430000},{2310000,340000},
            {2580000,375000},{3100000,465000},{2620000,390000},{2800000,418000}
        };
        for(long[] pair:samples)recordRate(pair[0],pair[1],true);
    }
    private static TextView findVisibleText(View root,String needle){
        if(!root.isShown())return null;
        if(root instanceof TextView&&((TextView)root).getText().toString().contains(needle))return (TextView)root;
        if(root instanceof ViewGroup){
            ViewGroup group=(ViewGroup)root;
            for(int i=0;i<group.getChildCount();i++){
                TextView hit=findVisibleText(group.getChildAt(i),needle);
                if(hit!=null)return hit;
            }
        }
        return null;
    }
    private static TextView requireVisibleText(MainActivity a,String needle){
        TextView v=findVisibleText(a.getWindow().getDecorView(),needle);
        assertNotNull("missing visible "+needle,v);
        assertTrue(needle+" has zero bounds",v.getWidth()>0&&v.getHeight()>0);
        return v;
    }
    private static void assertSeparate(View first,View second){
        int[] p1=new int[2],p2=new int[2];
        first.getLocationOnScreen(p1);second.getLocationOnScreen(p2);
        Rect r1=new Rect(p1[0],p1[1],p1[0]+first.getWidth(),p1[1]+first.getHeight());
        Rect r2=new Rect(p2[0],p2[1],p2[0]+second.getWidth(),p2[1]+second.getHeight());
        assertFalse("views overlap: "+r1+" vs "+r2,Rect.intersects(r1,r2));
    }
    private void bridgeScene(MainActivity a,String id)throws Exception{
        Profile bridged=new Profile(a);
        boolean oldHotspot=bridged.hotspot,oldLocal=bridged.localBridge;
        try{
            assertTrue(bridged.saveBridge(true,false));
            setActive(bridged);
            activeWG=Profile.network(bridged,a);
            hotspotReport="{\"State\":\"active\",\"Detail\":\"wlan0\",\"Clients\":["
                    +"{\"MAC\":\"02:77:02:00:00:01\",\"IP\":\"192.168.123.56\",\"Up\":1840000,\"Down\":14200000},"
                    +"{\"MAC\":\"02:77:02:00:00:02\",\"IP\":\"192.168.123.57\",\"Up\":420000,\"Down\":3650000}]}";
            assertNotNull(LocalApService.listener);
            LocalApService.listener.run();
            assertTrue(bridging());
            assertFalse(transportChanged(a,new Profile(a)));
            ((ScrollView)view(a,ScrollView.class)).scrollTo(0,0);
            picture(a.getWindow(),id);
            assertNull("unexpected pending-apply banner in "+id,
                    findVisibleText(a.getWindow().getDecorView(),"隧道配置已修改"));
            assertNull("unexpected pending-apply action in "+id,
                    findVisibleText(a.getWindow().getDecorView(),"应用新配置并重连"));
            TextView heading=requireVisibleText(a,"热点终端");
            TextView firstClient=requireVisibleText(a,"192.168.123.56");
            TextView secondClient=requireVisibleText(a,"192.168.123.57");
            assertNotSame(heading,firstClient);
            assertNotSame(firstClient,secondClient);
            assertSeparate(heading,firstClient);
            assertSeparate(firstClient,secondClient);
        }finally{
            setActive(null);activeWG="";hotspotReport="";
            bridged.saveBridge(oldHotspot,oldLocal);
            if(LocalApService.listener!=null)LocalApService.listener.run();
            else a.refresh();
        }
        assertFalse(bridging());
        assertEquals(oldHotspot,new Profile(a).hotspot);
        assertNull(findVisibleText(a.getWindow().getDecorView(),"热点终端"));
    }
    @After public void end(){
        setActive(null);activeWG="";hotspotReport="";
        lease=LeaseInfo.EMPTY;wgReady=changingLayer=false;ipv6="";
        busy=waiting=checking=false;address=subnet=fault=phase="";rx=tx=since=0;clearRates();history.clear();
    }
    private void settle(){
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(300));
    }
    private void picture(Window window,String id)throws Exception{
        settle();
        View screen=window.getDecorView();
        assertTrue(id,screen.getWidth()>0&&screen.getHeight()>0);
        Bitmap bitmap=Bitmap.createBitmap(screen.getWidth(),screen.getHeight(),Bitmap.Config.ARGB_8888);
        screen.draw(new Canvas(bitmap));
        try(FileOutputStream out=new FileOutputStream("build/ui-"+id+".png")){
            assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG,100,out));
        }
        bitmap.recycle();
    }
    private void labelFits(MainActivity a,String label){
        TextView v=(TextView)view(a,label);
        assertTrue(label+" is hidden",v.isShown()&&v.getHeight()>0&&v.getWidth()>0);
        assertEquals(label,0,v.getLayout().getEllipsisCount(0));
        assertEquals(label,1,v.getLineCount());
    }
    private void scenes(String size,int appearance)throws Exception{
        Profile profile=setup(appearance);
        try(ActivityController<MainActivity> ui=Robolectric.buildActivity(MainActivity.class).setup()){
            MainActivity a=ui.get();
            HomeWatch w=HomeWatch.get(a);
            picture(a.getWindow(),size+"-offline");
            view(a,ConnectionDial.class);
            labelFits(a,"连接家庭网络");
            assertTrue(control(a.getWindow().getDecorView(),"连接家庭网络").isEnabled());
            labelFits(a,"断开直连");labelFits(a,"仅 WG");labelFits(a,"完整隧道");
            assertTrue(view(a,"连接 WG").isEnabled());assertTrue(view(a,"完整隧道").isEnabled());
            view(a,SparklineView.class);

            w.address="192.168.123.65";w.network="192.168.123.0/24";w.observed=profile.home;
            w.state=HomeNetwork.State.HOME;busy=waiting=true;a.refresh();
            picture(a.getWindow(),size+"-home");
            for(String label:new String[]{"已在家庭网络","识别详情","192.168.123.65","Droid LAN"})labelFits(a,label);
            view(a,"取消恢复");

            w.state=HomeNetwork.State.AWAY;waiting=false;wgReady=true;
            phase="WireGuard 已连接";a.refresh();
            picture(a.getWindow(),size+"-wg");
            assertTrue(view(a,"断开 WG").isEnabled());
            assertTrue(view(a,"连接 VXLAN").isEnabled());

            control(a.getWindow().getDecorView(),"WireGuard").performClick();
            picture(a.getWindow(),size+"-wg-page");
            labelFits(a,"后台保持在线");view(a,"＋ 添加 IP 网段");

            a.show(0);
            address="192.168.123.210/24";subnet="192.168.123.0/24";since=SystemClock.elapsedRealtime()-2538000;
            lease=new LeaseInfo(new String[]{"LEASE",address,subnet,"192.168.123.254","198.18.0.2,192.168.123.2","255.255.255.0"});
            phase="已连接 · "+address;ipv6="limited";
            rx=86400000;tx=12800000;
            seedRates();
            a.refresh();
            picture(a.getWindow(),size+"-away");
            view(a,ConnectionDial.class);
            assertTrue(control(a.getWindow().getDecorView(),"断开连接").isEnabled());
            for(String label:new String[]{"隧道已连接","断开连接","192.168.123.210","WireGuard + VXLAN","断开直连","仅 WG","完整隧道"})labelFits(a,label);
            for(String value:new String[]{"子网掩码","家庭网关","DHCP DNS","192.168.123.254","255.255.255.0","连接时长","接收","发送","00:42:18"})labelFits(a,value);
            labelFits(a,String.format(java.util.Locale.getDefault(),"%.1f MB",86.4));
            labelFits(a,String.format(java.util.Locale.getDefault(),"%.1f MB",12.8));
            TextView servers=(TextView)view(a,"198.18.0.2\n192.168.123.2");
            assertEquals(2,servers.getLineCount());
            int[] wgPos=new int[2],vxPos=new int[2],dhcpPos=new int[2];
            view(a,"WireGuard").getLocationOnScreen(wgPos);
            view(a,"VXLAN").getLocationOnScreen(vxPos);
            view(a,"DHCP").getLocationOnScreen(dhcpPos);
            assertTrue("path stages should align horizontally",wgPos[0]<vxPos[0]&&vxPos[0]<dhcpPos[0]);
            assertTrue(control(a.getWindow().getDecorView(),"VXLAN").isEnabled());
            assertTrue(control(a.getWindow().getDecorView(),"DHCP").isEnabled());
            ((ScrollView)view(a,ScrollView.class)).fullScroll(View.FOCUS_DOWN);
            picture(a.getWindow(),size+"-lease");

            bridgeScene(a,size+"-bridge");

            control(a.getWindow().getDecorView(),"DHCP").performClick();
            picture(a.getWindow(),size+"-vx-page");
            labelFits(a,"DHCP 租约");view(a,"192.168.123.254");

            a.show(3);picture(a.getWindow(),size+"-live");
            assertFalse(view(a,"环境检测").isEnabled());
            view(a,"家庭网络识别");view(a,"检查更新");

            a.openConnection();picture(a.getWindow(),size+"-live-editor");
            labelFits(a,"应用");assertTrue(view(a,EditText.class).isEnabled());

            a.show(0);address=subnet=phase=ipv6="";busy=wgReady=false;lease=LeaseInfo.EMPTY;clearRates();
            w.state=HomeNetwork.State.CONFLICT;
            w.observed=new HomeNetwork("Cafe Guest","192.168.123.0/24");a.refresh();
            picture(a.getWindow(),size+"-overlap");labelFits(a,"重新检测");view(a,"Wi-Fi 名称不同，已暂停连接。");
            view(a,"识别详情").performClick();
            AlertDialog detail=ShadowAlertDialog.getLatestAlertDialog();
            assertTrue(detail.isShowing());picture(detail.getWindow(),size+"-detail");detail.dismiss();

            view(a,"配置").performClick();picture(a.getWindow(),size+"-config");
            assertNull(find(a.getWindow().getDecorView(),"热点桥接预检"));

            view(a,"热点桥接").performClick();picture(a.getWindow(),size+"-hotspot");
            for(String label:new String[]{"热点桥接","启用桥接","热点桥接预检","关联终端"})labelFits(a,label);
            assertFalse(((Switch)view(a,"启用热点桥接")).isChecked());
            new LocalApPanel(a,a.column()).configure();
            AlertDialog create=ShadowAlertDialog.getLatestAlertDialog();
            LocalApTest.loadedForm();
            picture(create.getWindow(),size+"-local-ap-form");create.dismiss();
            LocalApService.enqueue(a,new LocalApService.Config("DroidLAN-Demo","local-test-only",1),false);
            LocalApService.Session local=LocalApService.session();
            try{
                local.started("WPA2/WPA3","1234:56789");a.refresh();
                picture(a.getWindow(),size+"-local-ap");
                for(String label:new String[]{"专用热点","停止专用热点","连接二维码","读取终端 · Root"})labelFits(a,label);
                assertTrue(view(a,"启用热点桥接").isEnabled());
            }finally{local.finish("");}

            view(a,"配置").performClick();
            view(a,"编辑配置").performClick();picture(a.getWindow(),size+"-editor");
            view(a,"VXLAN").performClick();picture(a.getWindow(),size+"-vx");
            view(a,"返回").performClick();

            view(a,"日志").performClick();
            log("WireGuard 握手成功");log("VXLAN 已就绪，VNI 210");log("DHCP 分配了 192.168.123.210/24");
            picture(a.getWindow(),size+"-logs");

            view(a,"切换配置，家庭网络").performClick();
            AlertDialog chooser=ShadowAlertDialog.getLatestAlertDialog();
            assertTrue(chooser.isShowing());picture(chooser.getWindow(),size+"-profiles");chooser.dismiss();
            assertFalse(busy);
        }
    }
    @Test public void phone()throws Exception{scenes("phone",0);}
    @Test public void phoneDarkConnected()throws Exception{
        setup(2);
        try(ActivityController<MainActivity> ui=Robolectric.buildActivity(MainActivity.class).setup()){
            MainActivity a=ui.get();
            assertTrue(a.ui.dark);
            busy=wgReady=true;
            address="192.168.123.210/24";subnet="192.168.123.0/24";since=SystemClock.elapsedRealtime()-2538000;
            lease=new LeaseInfo(new String[]{"LEASE",address,subnet,"192.168.123.254","198.18.0.2,192.168.123.2","255.255.255.0"});
            phase="已连接 · "+address;ipv6="limited";
            rx=86400000;tx=12800000;
            seedRates();
            a.refresh();
            picture(a.getWindow(),"phone-dark-away");
            view(a,ConnectionDial.class);
            labelFits(a,"断开连接");

            bridgeScene(a,"phone-dark-bridge");
        }
    }
    @Test @Config(qualifiers="w320dp-h680dp-mdpi")
    public void narrow()throws Exception{scenes("small",2);}
    @Test @Config(qualifiers="w834dp-h1194dp-mdpi")
    public void tablet()throws Exception{scenes("tablet",1);}

    @Test public void hotspotNavigationSurvivesRecreation(){
        setup(0);
        try(ActivityController<MainActivity> controller=Robolectric.buildActivity(MainActivity.class).setup()){
            MainActivity a=controller.get();
            view(a,"热点桥接").performClick();settle();
            view(a,"热点桥接预检");
            a.openConnection();view(a,"隧道配置");
            a.onBackPressed();view(a,"热点桥接预检");
            controller.recreate();a=controller.get();
            view(a,"热点桥接预检");a.onBackPressed();
            view(a,"连接路径");
            assertNull(find(a.getWindow().getDecorView(),"启用热点桥接"));
            assertFalse(busy);assertFalse(new Profile(a).hotspot);
        }
    }

    @Test @Config(qualifiers="w412dp-h900dp-night-mdpi")
    public void themeNavigationAndDraft(){
        setup(0);
        try(ActivityController<MainActivity> controller=Robolectric.buildActivity(MainActivity.class).setup()){
            MainActivity a=controller.get();assertTrue(a.ui.dark);
            view(a,"配置").performClick();settle();
            view(a,"编辑配置").performClick();settle();
            EditText entry=(EditText)view(a,EditText.class);entry.setText("draft.example.org");
            view(a,"外观自动，切换为浅色").performClick();
            assertEquals(1,a.getSharedPreferences("display",0).getInt(Palette.KEY,-1));
            controller.recreate();a=controller.get();assertFalse(a.ui.dark);
            assertEquals("draft.example.org",a.draft()[0]);
            view(a,"外观浅色，切换为深色").performClick();controller.recreate();a=controller.get();
            assertTrue(a.ui.dark);assertEquals("draft.example.org",a.draft()[0]);
            view(a,"VXLAN").performClick();
            ((EditText)view(a,"210")).setText("998");
            view(a,"外观深色，切换为自动").performClick();controller.recreate();a=controller.get();
            assertEquals(0,a.ui.mode);assertTrue(a.ui.dark);
            assertTrue(view(a,"VXLAN").isSelected());
            assertEquals("998",a.draft()[5]);assertEquals("draft.example.org",a.draft()[0]);
            assertEquals("210",new Profile(a).v[5]);
        }
    }

    private static View control(View root,String label){
        View v=find(root,label);
        assertNotNull("missing control "+label,v);
        while(!v.isClickable()&&v.getParent() instanceof View)v=(View)v.getParent();
        assertTrue("not clickable "+label,v.isClickable());return v;
    }

    @Test public void bottomTabsAndUnsavedEdit()throws Exception{
        setup(0);
        try(ActivityController<MainActivity> ui=Robolectric.buildActivity(MainActivity.class).setup()){
            MainActivity a=ui.get();settle();
            view(a,"隧道分层").performClick();settle();
            view(a,"WireGuard");view(a,"VXLAN + DHCP");
            view(a,"VXLAN + DHCP").performClick();settle();
            view(a,"DHCP 租约");
            view(a,"配置").performClick();settle();
            view(a,"环境检测");view(a,"家庭网络识别");view(a,"检查更新");
            assertFalse(busy);
            view(a,"编辑配置").performClick();((EditText)view(a,EditText.class)).setText("edit.example");
            view(a,"返回").performClick();
            AlertDialog confirm=ShadowAlertDialog.getLatestAlertDialog();
            control(confirm.getWindow().getDecorView(),"继续编辑").performClick();
            assertEquals("edit.example",a.draft()[0]);
            assertEquals("home.example.org",new Profile(a).v[0]);
        }
    }

    @Test @Config(qualifiers="w360dp-h780dp-mdpi")
    public void largerType()throws Exception{
        setup(1);
        RuntimeEnvironment.setFontScale(1.25f);
        try(ActivityController<MainActivity> ui=Robolectric.buildActivity(MainActivity.class).setup()){
            MainActivity a=ui.get();picture(a.getWindow(),"large-type");
            labelFits(a,"连接家庭网络");labelFits(a,"Droid LAN");
            labelFits(a,"断开直连");labelFits(a,"仅 WG");labelFits(a,"完整隧道");
            view(a,"配置").performClick();picture(a.getWindow(),"large-type-config");
            view(a,"家庭网络识别");view(a,"检查更新");
        }finally{RuntimeEnvironment.setFontScale(1f);}
    }

    @Test public void deviceCheckSheet()throws Exception{
        setup(2);
        org.robolectric.android.controller.ServiceController<TunnelService> service=Robolectric.buildService(TunnelService.class).create();
        try(ActivityController<MainActivity> ui=Robolectric.buildActivity(MainActivity.class).setup()){
            MainActivity a=ui.get();view(a,"配置").performClick();view(a,"环境检测").performClick();
            AlertDialog d=ShadowAlertDialog.getLatestAlertDialog();assertTrue(d.isShowing());
            assertNull(find(d.getWindow().getDecorView(),"设备环境正常"));
            service.get().onStartCommand(new android.content.Intent(CHECK),0,1);
            for(int i=0;i<100&&busy;i++){settle();Thread.sleep(20);}
            assertFalse(busy);settle();
            assertNotNull(find(d.getWindow().getDecorView(),"设备环境正常"));
            picture(d.getWindow(),"diagnostics");
            view(a,"检查更新");
            control(d.getWindow().getDecorView(),"清理隧道残留").performClick();
            d=ShadowAlertDialog.getLatestAlertDialog();
            service.get().onStartCommand(new android.content.Intent(REPAIR),0,2);
            for(int i=0;i<100&&busy;i++){settle();Thread.sleep(20);}
            assertFalse(busy);settle();
            assertNotNull(find(d.getWindow().getDecorView(),"残留检查完成，隧道接口可用"));
            control(d.getWindow().getDecorView(),"查看日志").performClick();
            view(a,"运行日志");
        }finally{service.destroy();}
    }

    @Test @Config(qualifiers="w488dp-h1085dp-mdpi")
    public void profileSwitchAndConnectedConfirmation()throws Exception{
        Profile home=setup(0);
        Context context=RuntimeEnvironment.getApplication();
        Profile office=Profile.fresh(context);office.name("工作室 · 东区与西区的局域网");
        office.prefs.edit().putString("public","studio-test").commit();
        office.v[0]="test.example.org";office.v[1]=home.v[1];office.v[5]="211";office.save();
        Profile.publish(context,java.util.Arrays.asList(home.id,office.id),home.id);
        try(ActivityController<MainActivity> ui=Robolectric.buildActivity(MainActivity.class).setup()){
            MainActivity a=ui.get();
            view(a,"切换配置，家庭网络").performClick();
            AlertDialog chooser=ShadowAlertDialog.getLatestAlertDialog();
            control(chooser.getWindow().getDecorView(),office.name()).performClick();settle();
            assertEquals(office.id,Profile.selected(a));
            view(a,"切换配置，"+office.name());
            view(a,"VNI 211  ·  UDP 4789");labelFits(a,"Droid LAN");
            picture(a.getWindow(),"x70-profile");assertFalse(busy);
            busy=wgReady=true;address="192.168.123.5/24";a.refresh();
            view(a,"切换配置，"+office.name()).performClick();
            AlertDialog online=ShadowAlertDialog.getLatestAlertDialog();
            assertNull(find(online.getWindow().getDecorView(),"删除当前"));
            control(online.getWindow().getDecorView(),home.name()).performClick();
            AlertDialog confirm=ShadowAlertDialog.getLatestAlertDialog();
            assertNotNull(find(confirm.getWindow().getDecorView(),"应用并重连"));
            picture(confirm.getWindow(),"x70-switch-confirm");
            control(confirm.getWindow().getDecorView(),"取消").performClick();
            assertEquals(office.id,Profile.selected(a));view(a,"断开连接").performClick();
            AlertDialog disconnect=ShadowAlertDialog.getLatestAlertDialog();
            control(disconnect.getWindow().getDecorView(),"保持连接").performClick();
            assertTrue(busy);assertEquals(office.id,Profile.selected(a));
        }
    }

    @Test @Config(qualifiers="w1040dp-h720dp-land-mdpi")
    public void wideTabletConfigRendersCleanly()throws Exception{
        setup(2);
        try(ActivityController<MainActivity> ui=Robolectric.buildActivity(MainActivity.class).setup()){
            MainActivity a=ui.get();settle();
            view(a,"配置").performClick();settle();
            view(a,"家庭网络识别");
            picture(a.getWindow(),"wide-config");
        }
    }
}
